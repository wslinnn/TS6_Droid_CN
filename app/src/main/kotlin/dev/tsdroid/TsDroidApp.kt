package dev.tsdroid

import android.app.ActivityManager
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import dev.tsdroid.data.SessionSnapshotStore
import dev.tsdroid.han.R
import dev.tsdroid.service.KeepAlivePolicy
import dev.tsdroid.service.KeepAliveStats
import dev.tsdroid.service.TsConnectionService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File

class TsDroidApp : Application() {

    companion object {
        const val CHANNEL_ID_CONNECTION = "ts_connection"
        const val CHANNEL_ID_POKE = "ts_poke"

        /** Activities currently started — pokes only notify when none exist. */
        private var startedActivities = 0
        val isAppForeground: Boolean get() = startedActivities > 0
    }

    override fun onCreate() {
        // Crash trap installed FIRST. Loading the native library is precisely
        // the step that fails on an ABI/.so mismatch, and it used to run in
        // the companion initializer — before this handler existed — so the one
        // crash worth diagnosing ("JNI version mismatch") never produced a
        // last_crash.txt. Now the failure lands in the file and is rethrown.
        installCrashHandler()
        System.loadLibrary("tslib_jni")

        super.onCreate()
        // In-app log ring mirrors the debuggable gate that also hides the
        // viewer entry — release builds skip per-line capture entirely
        dev.tsdroid.data.AppLog.initCapture(
            (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0,
        )
        createNotificationChannels()
        notePreviousProcessEnd()
        registerActivityLifecycleCallbacks(object : android.app.Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: android.app.Activity) {
                startedActivities++
                // Back on screen: a session rebuilt in the background gets
                // back what only the foreground is allowed
                TsConnectionService.instance?.onAppForeground()
            }

            override fun onActivityStopped(activity: android.app.Activity) {
                startedActivities = (startedActivities - 1).coerceAtLeast(0)
                // Back to the background (a rotation is not): the floating
                // window belongs on screen now, if it is enabled
                if (startedActivities == 0 && !activity.isChangingConfigurations) {
                    TsConnectionService.instance?.onAppBackground()
                }
            }

            override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: Bundle?) {}
            override fun onActivityResumed(activity: android.app.Activity) {}
            override fun onActivityPaused(activity: android.app.Activity) {}
            override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: android.app.Activity) {}
        })
    }

    /**
     * 崩溃陷阱：未捕获异常的堆栈写入 filesDir/last_crash.txt，下次启动在
     * 界面上展示并可一键复制（无 adb 环境时也能拿到闪退原因）。
     */
    private fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                File(filesDir, "last_crash.txt").writeText(
                    buildString {
                        appendLine("thread=${thread.name}")
                        appendLine(Log.getStackTraceString(throwable))
                    },
                )
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    /**
     * Keep-alive bookkeeping, off the main thread. If a session was supposed
     * to be running when this process started, the one before it was ended
     * by the system rather than by the user; the system's own account of
     * why goes into the in-app log next to ours.
     */
    private fun notePreviousProcessEnd() {
        CoroutineScope(Dispatchers.IO).launch {
            runCatching {
                val stats = KeepAliveStats.open(this@TsDroidApp)
                val snapshotExists = SessionSnapshotStore(this@TsDroidApp).exists()
                stats.beginProcess(snapshotExists = snapshotExists)
                if (snapshotExists && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val last = getSystemService(ActivityManager::class.java)
                        .getHistoricalProcessExitReasons(packageName, 0, 1).firstOrNull()
                    if (last != null) {
                        dev.tsdroid.data.AppLog.i(
                            "KeepAlive",
                            "Previous process ended with a session live: " +
                                "reason=${KeepAlivePolicy.exitReasonName(last.reason)}, status=${last.status}, " +
                                "importance=${last.importance}, at=${last.timestamp}",
                        )
                    }
                }
            }.onFailure { dev.tsdroid.data.AppLog.w("TsDroidApp", "Keep-alive bookkeeping failed", it) }
        }
    }

    private fun createNotificationChannels() {
        val manager = getSystemService(NotificationManager::class.java)

        val connection = NotificationChannel(
            CHANNEL_ID_CONNECTION,
            getString(R.string.channel_connection),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.channel_connection_desc)
        }
        manager.createNotificationChannel(connection)

        // Own channel so the user can mute pokes (or DND rules apply to them)
        // independently of the permanent connection notification; HIGH makes
        // them heads-up like they deserve as a social attention signal
        val poke = NotificationChannel(
            CHANNEL_ID_POKE,
            getString(R.string.channel_poke),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = getString(R.string.channel_poke_desc)
        }
        manager.createNotificationChannel(poke)
    }
}
