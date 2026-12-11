
package com.btcmonitor

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build

object AlarmScheduler {

    fun schedule(context: Context, minutes: Int) {
        val alarmManager =
            context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

        val alarmIntent = createPendingIntent(context, minutes)
        val triggerAt = System.currentTimeMillis() + minutes * 60_000L

        // Если Android 12+ не разрешает точные будильники,
        // используем разрешённый неточный вариант.
        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            !alarmManager.canScheduleExactAlarms()
        ) {
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                triggerAt,
                alarmIntent
            )
            return
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                alarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerAt,
                    alarmIntent
                )
            } else {
                alarmManager.setExact(
                    AlarmManager.RTC_WAKEUP,
                    triggerAt,
                    alarmIntent
                )
            }
        } catch (_: SecurityException) {
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                triggerAt,
                alarmIntent
            )
        }
    }

    fun cancel(context: Context, minutes: Int) {
        val alarmManager =
            context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

        val alarmIntent = createPendingIntent(context, minutes)

        alarmManager.cancel(alarmIntent)
        alarmIntent.cancel()
    }

    private fun createPendingIntent(
        context: Context,
        minutes: Int
    ): PendingIntent {

        val intent = Intent(context, AlarmReceiver::class.java).apply {
            action = "com.btcmonitor.PRICE_ALARM_$minutes"
            data = Uri.parse("btcmonitor://alarm/$minutes")
            putExtra(EXTRA_MINUTES, minutes)
        }

        return PendingIntent.getBroadcast(
            context,
            minutes,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
        )
    }

    const val EXTRA_MINUTES = "notification_interval_minutes"
}
