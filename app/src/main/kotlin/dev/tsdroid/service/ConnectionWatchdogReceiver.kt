package dev.tsdroid.service

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.tsdroid.data.AppLog as Log
import dev.tsdroid.data.SessionSnapshotStore
import dev.tsdroid.data.SettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * One recovery path for every event that may find a session waiting to be
 * rebuilt: the watchdog alarm, a boot, an app update, and the exact-alarm
 * permission being granted after wake-ups went unanswered.
 *
 * The receiver does not connect anything itself. It reads the snapshot and
 * the switch, decides by [KeepAlivePolicy.decide], and where the answer is
 * "resume" it starts the service, which does the connecting.
 */
class ConnectionWatchdogReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            KeepAliveScheduler.ACTION_KEEP_ALIVE,
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED,
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            ACTION_QUICKBOOT_POWERON,
            ACTION_HTC_QUICKBOOT_POWERON,
            -> KeepAliveScheduler.delivered()
            else -> return
        }
        val app = context.applicationContext
        val store = SessionSnapshotStore(app) { message, error -> Log.w(TAG, message, error) }
        if (!store.exists()) return

        // The alarm is one-shot. A slow preference read or a start the system
        // refuses must leave another chance to resume the session
        KeepAliveScheduler.schedule(app, KeepAlivePolicy.MAX_RETRY_MS)
        val result = goAsync()
        CoroutineScope(Dispatchers.Main.immediate).launch {
            try {
                val enabled = SettingsStore(app).keepAlive.first()
                val stats = KeepAliveStats.open(app)
                val attempts = stats.resumeAttempts()
                val fresh = KeepAlivePolicy.isFresh(stats.lastHeartbeatAt, System.currentTimeMillis())
                val busy = TsConnectionService.instance?.isSessionBusy == true
                when (KeepAlivePolicy.decide(enabled, store.exists() && fresh, busy, attempts)) {
                    KeepAlivePolicy.Action.CANCEL -> {
                        // Switched off, or a session from another day: what is left on disk goes
                        store.clear()
                        KeepAliveScheduler.cancel(app)
                    }
                    KeepAlivePolicy.Action.REARM ->
                        KeepAliveScheduler.schedule(app, KeepAlivePolicy.HEARTBEAT_INTERVAL_MS)
                    KeepAlivePolicy.Action.EXHAUSTED -> {
                        Log.w(TAG, "Resume budget exhausted after $attempts attempts")
                        store.clear()
                        KeepAliveScheduler.cancel(app)
                    }
                    KeepAlivePolicy.Action.RESUME -> {
                        KeepAliveScheduler.schedule(app, KeepAlivePolicy.retryDelayMs(attempts))
                        // A start the system accepts spends its attempt in the
                        // service; a refused one never gets there
                        if (!TsConnectionService.requestResume(app)) stats.recordResumeAttempt()
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Recovery check failed; the next alarm is already armed", e)
            } finally {
                result.finish()
            }
        }
    }

    private companion object {
        const val TAG = "KeepAliveWatchdog"

        /** Sent instead of BOOT_COMPLETED on some devices. */
        const val ACTION_QUICKBOOT_POWERON = "android.intent.action.QUICKBOOT_POWERON"
        const val ACTION_HTC_QUICKBOOT_POWERON = "com.htc.intent.action.QUICKBOOT_POWERON"
    }
}
