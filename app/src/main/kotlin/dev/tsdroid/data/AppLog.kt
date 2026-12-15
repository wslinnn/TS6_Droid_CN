package dev.tsdroid.data

import android.os.Process
import android.util.Log
import androidx.compose.runtime.mutableStateListOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Log feed for the in-app log viewer (设置 → 更多 → 日志).
 *
 * Two sources, shown as one list:
 *
 *  - the ring buffer below, mirroring every call routed through this object
 *    (diagnostic classes import it aliased as `Log`, so their existing
 *    [Log.i]/[Log.d]/[Log.w]/[Log.e] call sites keep logging to logcat AND
 *    capture here unchanged) — debuggable builds only;
 *  - the process's own logcat, read on demand by [refresh]. That is where
 *    the native library's output is: `libtslib_jni` logs from Rust, and
 *    audio problems are usually diagnosed exactly there. It is the only
 *    source in release builds, where the ring buffer is off.
 *
 * Reading logcat is explicit — the viewer calls [refresh] when it opens and
 * when the user asks — so nothing runs in the background. Android only
 * exposes log entries of the calling UID, so `logcat -d` inside the app
 * returns our own process; lines are still filtered by PID because logcat
 * can include a little system noise.
 */
object AppLog {

    private const val TAG = "AppLog"

    /** Upper bound on what the viewer keeps, so a chatty session cannot grow without limit. */
    private const val MAX_LINES = 2000

    /** How many raw logcat lines to pull before filtering to our own PID. */
    private const val LOGCAT_TAIL = 4000

    /** Upper bound on one logcat run, for reading and for the process to end. */
    private const val LOGCAT_TIMEOUT_MS = 5_000L

    /** Snapshot-able line list — Compose observable for the viewer. */
    val lines = mutableStateListOf<String>()

    /** Set once at app start; mirrors the debuggable gate that used to hide the viewer. */
    @Volatile
    var captureEnabled: Boolean = false
        private set

    /** True when the last [refresh] could not read logcat — a device that forbids it shows the ring buffer alone. */
    @Volatile
    var logcatReadFailed: Boolean = false
        private set

    /** What the ring buffer captured since this process started, in order. */
    private class RingLine(val sequence: Long, val text: String)
    private val ring = ArrayDeque<RingLine>()
    private val ringLock = Any()
    private var nextSequence = 0L

    fun initCapture(debuggable: Boolean) {
        captureEnabled = debuggable
    }

    private val timeFormat = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    fun clear() {
        // A refresh under way reads what was there before the clear; it must not put it back
        generation.incrementAndGet()
        synchronized(ringLock) { ring.clear() }
        synchronized(lines) { lines.clear() }
        logcatReadFailed = false
    }

    fun i(tag: String, msg: String) = log("I", tag, msg, null)
    fun d(tag: String, msg: String) = log("D", tag, msg, null)
    fun w(tag: String, msg: String, tr: Throwable? = null) = log("W", tag, msg, tr)
    fun e(tag: String, msg: String, tr: Throwable? = null) = log("E", tag, msg, tr)

    private fun log(level: String, tag: String, msg: String, tr: Throwable?) {
        when (level) {
            "I" -> Log.i(tag, msg, tr)
            "D" -> Log.d(tag, msg, tr)
            "W" -> Log.w(tag, msg, tr)
            else -> Log.e(tag, msg, tr)
        }
        if (!captureEnabled) return
        // SimpleDateFormat is not thread-safe and log() runs on any thread
        val timestamp = synchronized(timeFormat) { timeFormat.format(Date()) }
        val line = buildString {
            append(timestamp)
            append(' ').append(level).append('/').append(tag).append(": ").append(msg)
            if (tr != null) {
                append('\n').append(Log.getStackTraceString(tr).trimEnd())
            }
        }
        synchronized(ringLock) {
            ring.addLast(RingLine(nextSequence++, line))
            while (ring.size > MAX_LINES) ring.removeFirst()
        }
        synchronized(lines) {
            lines.add(line)
            while (lines.size > MAX_LINES) lines.removeAt(0)
        }
    }

    /**
     * Re-reads this process's logcat tail and rebuilds the shown list from it
     * and the ring buffer. Safe to call from any dispatcher: the process
     * spawn happens on IO; the list itself is rebuilt on the main thread.
     *
     * A [clear] or a newer refresh while this one reads makes it drop its
     * result: the log that was cleared must not come back with the next
     * logcat tail, and only the newest read is shown.
     */
    suspend fun refresh() {
        val startedAs = generation.incrementAndGet()
        val logcat = readOwnLogcat()
        if (generation.get() != startedAs) return
        if (logcat == null) {
            logcatReadFailed = true
            return
        }
        logcatReadFailed = false
        withContext(Dispatchers.Main) {
            if (generation.get() != startedAs) return@withContext
            val snapshot: List<RingLine>
            val capturedBefore: Long
            synchronized(ringLock) {
                snapshot = ring.toList()
                capturedBefore = nextSequence
            }
            val merged = LogcatFeed.merge(snapshot.map { it.text }, logcat).takeLast(MAX_LINES)
            synchronized(lines) {
                lines.clear()
                lines.addAll(merged)
                // Anything captured while the tail was being read and merged
                // is newer than the snapshot: keep it at the end
                synchronized(ringLock) {
                    for (entry in ring) {
                        if (entry.sequence >= capturedBefore) lines.add(entry.text)
                    }
                }
                while (lines.size > MAX_LINES) lines.removeAt(0)
            }
        }
    }

    /** Bumped by every [clear] and every [refresh]; a result that comes back after a bump belongs to a log that is gone. */
    private val generation = AtomicInteger()

    private suspend fun readOwnLogcat(): List<LogcatEntry>? = withContext(Dispatchers.IO) {
        val process = try {
            ProcessBuilder(
                "logcat",
                "-d",
                "-v",
                "threadtime",
                "-t",
                LOGCAT_TAIL.toString(),
            ).redirectErrorStream(true).start()
        } catch (t: Throwable) {
            // A device without a logcat binary at all
            Log.w(TAG, "Could not start logcat", t)
            return@withContext null
        }
        // A run that never ends is cut off: destroying the process closes its output
        val cutoff = coroutineScope { launch { delay(LOGCAT_TIMEOUT_MS); process.destroy() } }
        try {
            val output = process.inputStream.bufferedReader().use { it.readLines() }
            val finished = process.waitFor(LOGCAT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            val entries = LogcatFeed.parse(output, Process.myPid())
            when {
                !finished -> {
                    process.destroy()
                    Log.w(TAG, "logcat did not finish within ${LOGCAT_TIMEOUT_MS}ms")
                    null
                }
                !logcatReadSucceeded(process.exitValue(), entries.size) -> {
                    Log.w(TAG, "logcat ended with ${process.exitValue()} and nothing of this process: ${output.firstOrNull()}")
                    null
                }
                else -> entries
            }
        } catch (t: Throwable) {
            // A device that forbids reading logcat simply shows the ring alone
            Log.w(TAG, "Could not read this process's logcat", t)
            null
        } finally {
            cutoff.cancel()
        }
    }
}

/**
 * Whether one `logcat -d` run may be shown as this process's log.
 *
 * A run that ended well is trusted even when it found nothing of ours — a
 * process that has not logged yet, or one whose lines aged out of the tail.
 * One that ended badly is trusted only if it did bring lines of this process
 * anyway: some ROMs print a complaint and exit non-zero while reading fine.
 * Anything else is a device that will not let its log be read, and the user
 * gets to know rather than an empty page.
 */
internal fun logcatReadSucceeded(exitCode: Int, ownLines: Int): Boolean = exitCode == 0 || ownLines > 0
