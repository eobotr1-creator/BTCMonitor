
package com.btcmonitor

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.ContextCompat

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return

        val preferences = context.getSharedPreferences(
            "btc_settings",
            Context.MODE_PRIVATE
        )

        // Восстанавливаем периодические уведомления.
        listOf(5, 15, 30, 60).forEach { minutes ->
            if (preferences.getBoolean("notify_$minutes", false)) {
                AlarmScheduler.schedule(context, minutes)
            }
        }

        // Restore the background monitor after reboot. Price alerts remain optional.
        val monitorEnabled = preferences.getBoolean(
            PriceAlertService.PREF_MONITOR_ENABLED,
            true
        )
        val alertEnabled = preferences.getBoolean(PriceAlertService.PREF_ENABLED, false)
        if (monitorEnabled || alertEnabled) {
            try {
                val serviceIntent = Intent(context, PriceAlertService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ContextCompat.startForegroundService(context, serviceIntent)
                } else {
                    context.startService(serviceIntent)
                }
            } catch (_: Exception) {
                // Android may defer service startup; it will retry when the app opens.
            }
        }
    }
}
