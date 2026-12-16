package dev.claudelinux

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

/**
 * Foreground service so Android doesn't kill the Linux session when the app is backgrounded.
 * It also holds a CPU wake lock and a Wi-Fi lock (idea from WanXiang) so a long install, build or
 * model request keeps running and keeps its connection with the screen off.
 */
class KeepAliveService : Service() {
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("keep", "Terminal sessions", NotificationManager.IMPORTANCE_LOW))
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, "keep")
            .setContentTitle("Claude Code is running")
            .setContentText("Tap to return to your terminal")
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(1, n)
        acquireLocks()
        return START_NOT_STICKY
    }

    /** Both locks are best effort: a refusal must never stop the session. The wake lock times out so it can never be held forever. */
    private fun acquireLocks() {
        try {
            if (wake?.isHeld != true) {
                wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "claudecode:session").apply {
                    setReferenceCounted(false)
                    acquire(12L * 60 * 60 * 1000)
                }
            }
        } catch (_: Exception) {}
        try {
            if (wifi?.isHeld != true) {
                @Suppress("DEPRECATION")
                wifi = applicationContext.getSystemService(WifiManager::class.java)
                    .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "claudecode:wifi").apply {
                        setReferenceCounted(false)
                        acquire()
                    }
            }
        } catch (_: Exception) {}
    }

    private fun releaseLocks() {
        try { wake?.takeIf { it.isHeld }?.release() } catch (_: Exception) {}
        try { wifi?.takeIf { it.isHeld }?.release() } catch (_: Exception) {}
        wake = null; wifi = null
    }

    override fun onDestroy() {
        releaseLocks()
        super.onDestroy()
    }
}
