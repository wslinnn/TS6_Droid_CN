package dev.tsdroid.data

import android.os.Process
import android.util.Log
import androidx.compose.runtime.mutableStateListOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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
     */
    suspend fun refresh() {
        val logcat = readOwnLogcat()
        if (logcat == null) {
            logcatReadFailed = true
            return
        }
        logcatReadFailed = false
        withContext(Dispatchers.Main) {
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

    private suspend fun readOwnLogcat(): List<LogcatEntry>? = withContext(Dispatchers.IO) {
        try {
            val pid = Process.myPid()
            val process = ProcessBuilder(
                "logcat",
                "-d",
                "-v",
                "threadtime",
                "-t",
                LOGCAT_TAIL.toString(),
            ).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().use { it.readLines() }
            process.waitFor()
            LogcatFeed.parse(output, pid)
        } catch (t: Throwable) {
            // A device that forbids reading logcat simply shows the ring alone
            Log.w(TAG, "Could not read this process's logcat", t)
            null
        }
    }
}
