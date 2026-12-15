package dev.tsdroid.data

/**
 * One entry parsed from this process's logcat output (`logcat -d -v threadtime`).
 */
internal data class LogcatEntry(
    /** `MM-dd HH:mm:ss.SSS`, the same stamp the ring buffer writes. */
    val timestamp: String,
    val level: Char,
    val tag: String,
    val message: String,
)

/**
 * Parsing and merging for the in-app log viewer's second source.
 *
 * The ring buffer in [AppLog] only holds what was logged through it, and in
 * release builds it is off altogether. Logcat holds everything the process
 * wrote — including the native library's own lines — so the viewer reads it
 * on demand and shows it next to the ring buffer's lines.
 *
 * Pure: the platform call that fetches the text lives in [AppLog].
 */
internal object LogcatFeed {

    // `12-15 09:49:00.123  1234  5678 I TAG     : message`
    private val header = Regex("""^(\d{2}-\d{2}) (\d{2}:\d{2}:\d{2}\.\d{3})\s+(\d+)\s+(\d+)\s+([VDIWEFAS])(.*)$""")

    private const val TIMESTAMP_LENGTH = 18

    /**
     * Parses the output of `logcat -v threadtime` and keeps the entries of
     * [pid]. Lines without a header — the continuation lines of a multi-line
     * message, such as a stack trace — belong to the entry before them.
     */
    fun parse(output: List<String>, pid: Int): List<LogcatEntry> {
        val entries = ArrayList<LogcatEntry>()
        var currentPid = -1
        var currentTimestamp = ""
        var currentLevel = 'I'
        var currentTag = ""
        var currentMessage: StringBuilder? = null

        fun finish() {
            val message = currentMessage ?: return
            if (currentPid == pid) {
                entries.add(LogcatEntry(currentTimestamp, currentLevel, currentTag, message.toString().trimEnd()))
            }
            currentMessage = null
        }

        for (line in output) {
            if (line.isEmpty()) continue
            // `--------- beginning of main` and the like separate buffers; they are not messages
            if (line.startsWith("---------")) continue
            val match = header.matchEntire(line)
            if (match != null) {
                finish()
                val rest = match.groupValues[6]
                val separator = rest.indexOf(": ")
                val tag: String
                val message: String
                if (separator >= 0) {
                    tag = rest.substring(0, separator).trim()
                    message = rest.substring(separator + 2)
                } else {
                    // A header without the `: ` the format puts after the tag:
                    // keep what is there rather than drop the line
                    tag = rest.trim()
                    message = ""
                }
                currentPid = match.groupValues[3].toIntOrNull() ?: -1
                currentTimestamp = match.groupValues[1] + " " + match.groupValues[2]
                currentLevel = match.groupValues[5][0]
                currentTag = tag
                currentMessage = StringBuilder(message)
            } else {
                val message = currentMessage ?: continue
                if (message.isNotEmpty()) message.append('\n')
                message.append(line)
            }
        }
        finish()
        return entries
    }

    /** How the viewer renders an entry: the same shape the ring buffer writes its lines in. */
    fun render(entry: LogcatEntry): String =
        "${entry.timestamp} ${entry.level}/${entry.tag}: ${entry.message}"

    /** A viewer line without its timestamp: the part two sources can be compared by. */
    fun bodyOf(line: String): String =
        if (line.length > TIMESTAMP_LENGTH + 1) line.substring(TIMESTAMP_LENGTH + 1) else ""

    /**
     * Merges the ring buffer's [ring] lines with [logcat] entries, in time
     * order. A logcat entry that the ring already holds — same level, tag and
     * text — is dropped as many times as the ring holds it, so in a debug
     * build (where the ring mirrors every line) nothing shows up twice.
     */
    fun merge(ring: List<String>, logcat: List<LogcatEntry>): List<String> {
        val stillInRing = HashMap<String, Int>()
        for (line in ring) {
            val body = bodyOf(line)
            stillInRing[body] = (stillInRing[body] ?: 0) + 1
        }
        val merged = ArrayList<String>(ring.size + logcat.size)
        merged.addAll(ring)
        for (entry in logcat) {
            val line = render(entry)
            val body = bodyOf(line)
            val left = stillInRing[body] ?: 0
            if (left > 0) {
                stillInRing[body] = left - 1
                continue
            }
            merged.add(line)
        }
        return merged.sortedBy { timeKeyOf(it) }
    }

    /** The timestamp as a number that sorts in time order within a year. */
    private fun timeKeyOf(line: String): Long {
        if (line.length < TIMESTAMP_LENGTH) return 0L
        val t = line
        val month = t.substring(0, 2).toIntOrNull() ?: return 0L
        val day = t.substring(3, 5).toIntOrNull() ?: return 0L
        val hour = t.substring(6, 8).toIntOrNull() ?: return 0L
        val minute = t.substring(9, 11).toIntOrNull() ?: return 0L
        val second = t.substring(12, 14).toIntOrNull() ?: return 0L
        val millis = t.substring(15, 18).toIntOrNull() ?: return 0L
        return (((((month * 32L + day) * 24 + hour) * 60 + minute) * 60 + second) * 1000L) + millis
    }
}
