package com.btcmonitor

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * Восстанавливает ценовое оповещение после закрытия списка приложений Samsung.
 */
class PriceAlertRestartReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != PriceAlertService.ACTION_RESTART_PRICE_ALERT) return

        val prefs = context.getSharedPreferences("btc_settings", Context.MODE_PRIVATE)
        val monitorEnabled = prefs.getBoolean(PriceAlertService.PREF_MONITOR_ENABLED, true)
        val alertEnabled = prefs.getBoolean(PriceAlertService.PREF_ENABLED, false)
        if (!monitorEnabled && !alertEnabled) return

        if (alertEnabled) {
            val target = prefs.getString(PriceAlertService.PREF_TARGET, "")
                ?.toDoubleOrNull() ?: return
            val symbol = prefs.getString(PriceAlertService.PREF_SYMBOL, "BTCUSDT")
                ?: "BTCUSDT"
            if (target <= 0.0 || !symbol.matches(Regex("[A-Z0-9]{5,15}"))) return
        }

        try {
            val serviceIntent = Intent(context, PriceAlertService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.startForegroundService(context, serviceIntent)
            } else {
                context.startService(serviceIntent)
            }
        } catch (_: Exception) {
            // START_STICKY остаётся дополнительным механизмом восстановления.
        }
    }
}
