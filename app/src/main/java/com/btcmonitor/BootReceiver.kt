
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

        // Восстанавливаем независимую службу сбора прогнозов,
        // проверки исходов и калибровки после перезагрузки телефона.
        try {
            val analysisIntent = Intent(context, MarketAnalysisService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.startForegroundService(context, analysisIntent)
            } else {
                context.startService(analysisIntent)
            }
        } catch (_: Exception) {
            // Android может ограничить запуск; START_STICKY и следующий запуск
            // приложения восстановят службу при первой разрешённой возможности.
        }

        // Восстанавливаем периодические уведомления.
        listOf(5, 15, 30, 60).forEach { minutes ->
            if (preferences.getBoolean("notify_$minutes", false)) {
                AlarmScheduler.schedule(context, minutes)
            }
        }

        // Восстанавливаем ценовое оповещение.
        if (preferences.getBoolean(PriceAlertService.PREF_ENABLED, false)) {

            val target = preferences.getString(
                PriceAlertService.PREF_TARGET,
                ""
            )?.toDoubleOrNull()

            val symbol = preferences.getString(
                PriceAlertService.PREF_SYMBOL,
                "BTCUSDT"
            ) ?: "BTCUSDT"

            if (
                target != null &&
                target > 0.0 &&
                symbol.matches(Regex("[A-Z0-9]{5,15}"))
            ) {
                try {
                    val serviceIntent = Intent(
                        context,
                        PriceAlertService::class.java
                    )

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        ContextCompat.startForegroundService(
                            context,
                            serviceIntent
                        )
                    } else {
                        context.startService(serviceIntent)
                    }

                } catch (_: Exception) {
                    // Запуск может быть ограничен Android.
                    // Служба повторно запустится при открытии приложения.
                }
            }
        }
    }
}
