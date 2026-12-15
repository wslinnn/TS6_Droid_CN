package dev.tsdroid.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import dev.tsdroid.data.AppLog as Log

/**
 * The alarm behind the keep-alive watchdog.
 *
 * A live session holds a foreground service, which is normally enough — but
 * a system's battery saver, or the cleaner behind the recents screen, kills
 * the whole process anyway, and nothing in the app gets a chance to notice.
 * An alarm survives that: it belongs to AlarmManager, not to this process,
 * so it is the one thing left that can start the service again.
 *
 * Exact alarms are exempt from the restriction on starting a foreground
 * service from the background, so one is used where the platform allows it;
 * otherwise an inexact wake-up does, later rather than never.
 */
object KeepAliveScheduler {

    private const val TAG = "KeepAliveScheduler"

    /** Action of the alarm; also what [ConnectionWatchdogReceiver] listens for. */
    const val ACTION_KEEP_ALIVE = "com.wslinnn.ts6mobile.KEEP_ALIVE_CHECK"

    private const val REQUEST_CODE = 7301

    /**
     * When the alarm this process last armed is due, on the elapsed clock;
     * 0 when none is pending. A hint for this process only — after a restart
     * the first request always arms one.
     */
    private var dueAt = 0L

    /** The alarm has fired: nothing of ours is pending anymore. */
    @Synchronized
    fun delivered() {
        dueAt = 0L
    }

    /** Arms the alarm [delayMs] from now, unless an earlier one is already pending. */
    @Synchronized
    fun schedule(context: Context, delayMs: Long) {
        val now = SystemClock.elapsedRealtime()
        val at = now + delayMs.coerceAtLeast(0L)
        if (!KeepAlivePolicy.shouldSchedule(now, dueAt, at)) return
        val manager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pending = pendingIntent(context)
        try {
            if (canScheduleExactAlarms(manager)) {
                manager.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pending)
            } else {
                manager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pending)
            }
            dueAt = at
        } catch (e: SecurityException) {
            // Revoked between the check and the call, or a build that says yes and means no
            Log.w(TAG, "Exact alarm refused; falling back to an inexact wake-up", e)
            try {
                manager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pending)
                dueAt = at
            } catch (e2: Exception) {
                Log.w(TAG, "Inexact wake-up refused as well", e2)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not arm the keep-alive alarm", e)
        }
    }

    @Synchronized
    fun cancel(context: Context) {
        dueAt = 0L
        val manager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val existing = existingPendingIntent(context) ?: return
        try {
            manager.cancel(existing)
        } catch (e: Exception) {
            Log.w(TAG, "Could not cancel the keep-alive alarm", e)
        }
        existing.cancel()
    }

    private fun canScheduleExactAlarms(manager: AlarmManager): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return try {
            manager.canScheduleExactAlarms()
        } catch (_: Exception) {
            false
        }
    }

    private fun alarmIntent(context: Context) =
        Intent(context.applicationContext, ConnectionWatchdogReceiver::class.java).setAction(ACTION_KEEP_ALIVE)

    private fun existingPendingIntent(context: Context): PendingIntent? = PendingIntent.getBroadcast(
        context.applicationContext,
        REQUEST_CODE,
        alarmIntent(context),
        PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun pendingIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context.applicationContext,
        REQUEST_CODE,
        alarmIntent(context),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
}
