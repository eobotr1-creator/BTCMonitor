package com.btcmonitor

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager

/**
 * Keeps BTC Monitor's application process responsive while its Activity is
 * in the background or the screen is locked. The existing MainActivity
 * refresh cycle remains the single source of truth for market calculations.
 */
class MarketAnalysisService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null

    private val renewWakeLock = object : Runnable {
        override fun run() {
            try {
                val lock = wakeLock
                if (lock != null && !lock.isHeld) {
                    lock.acquire(WAKE_LOCK_TIMEOUT_MS)
                } else if (lock != null) {
                    // Re-acquire with a timeout to avoid an unbounded lock.
                    lock.release()
                    lock.acquire(WAKE_LOCK_TIMEOUT_MS)
                }
            } catch (_: Exception) {
            }
            handler.postDelayed(this, WAKE_LOCK_RENEW_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification())

        try {
            val powerManager = getSystemService(POWER_SERVICE) as PowerManager
            wakeLock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "BTCMonitor:MarketAnalysis"
            ).apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_TIMEOUT_MS)
            }
        } catch (_: Exception) {
        }

        handler.postDelayed(renewWakeLock, WAKE_LOCK_RENEW_MS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Фоновый мониторинг BTC",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Поддержание обновления рыночных данных при заблокированном экране"
                setShowBadge(false)
            }
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .setContentTitle("BTC Monitor")
            .setContentText("Фоновый мониторинг и обновление данных активно")
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        try {
            wakeLock?.let {
                if (it.isHeld) it.release()
            }
        } catch (_: Exception) {
        }
        wakeLock = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL_ID = "btc_market_background_v1"
        private const val NOTIFICATION_ID = 7340
        private const val WAKE_LOCK_TIMEOUT_MS = 10L * 60L * 1000L
        private const val WAKE_LOCK_RENEW_MS = 9L * 60L * 1000L
    }
}
