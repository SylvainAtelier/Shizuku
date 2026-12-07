package moe.shizuku.manager.starter

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.ShizukuSettings.LaunchMethod
import rikka.shizuku.Shizuku

/**
 * Restarts an adb-started server after it dies. Such a server lives in adbd's cgroup,
 * so init kills it together with adbd whenever adbd restarts (adb tcpip, debugging toggled...).
 */
class WatchdogService : Service() {

    companion object {

        private const val TAG = "ShizukuWatchdog"
        private const val CHANNEL_ID = "watchdog"
        private const val NOTIFICATION_ID = 3

        // Waits for adbd to come back before each attempt
        private val RETRY_DELAYS_MS = longArrayOf(3_000, 5_000, 10_000, 20_000, 30_000, 60_000, 120_000, 300_000)
        private const val BINDER_WAIT_MS = 5_000L

        fun isEnabled(): Boolean {
            return ShizukuSettings.isWatchdogEnabled()
                    && ShizukuSettings.getLastLaunchMode() == LaunchMethod.ADB
        }

        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, WatchdogService::class.java))
            } catch (e: Throwable) {
                Log.w(TAG, "Can't start watchdog", e)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, WatchdogService::class.java))
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var restartJob: Job? = null

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        Log.i(TAG, "Server died")
        scheduleRestart()
    }

    override fun onCreate() {
        super.onCreate()

        NotificationManagerCompat.from(this).createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_MIN)
                .setName(getString(R.string.notification_channel_watchdog))
                .setShowBadge(false)
                .build()
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_system_icon)
            .setContentTitle(getString(R.string.notification_watchdog_title))
            .setOngoing(true)
            .setSilent(true)
            .build()
        try {
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, notification,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
            )
        } catch (e: Throwable) {
            Log.e(TAG, "startForeground failed", e)
        }

        Shizuku.addBinderDeadListener(binderDeadListener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!isEnabled()) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!Shizuku.pingBinder()) scheduleRestart()
        return START_STICKY
    }

    override fun onDestroy() {
        Shizuku.removeBinderDeadListener(binderDeadListener)
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun scheduleRestart() {
        if (restartJob?.isActive == true) return
        restartJob = scope.launch {
            for (delayMs in RETRY_DELAYS_MS) {
                delay(delayMs)
                if (Shizuku.pingBinder()) return@launch
                if (!isEnabled()) return@launch

                Log.i(TAG, "Restarting server")
                if (AdbStarter.start(this@WatchdogService)) {
                    // Server sends its binder to the manager on start
                    delay(BINDER_WAIT_MS)
                    if (Shizuku.pingBinder()) return@launch
                }
            }
            Log.w(TAG, "Gave up restarting server")
        }
    }
}
