
package com.btcmonitor

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.net.Uri
import android.os.Build
import android.provider.Settings
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject
import kotlin.concurrent.thread

object AlarmScheduler {

    fun schedule(context: Context, minutes: Int) {

        val alarmManager =
            context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

        val intent = Intent(context, AlarmReceiver::class.java).apply {
            putExtra("minutes", minutes)
        }

        val pendingIntent = PendingIntent.getBroadcast(
            context,
            minutes,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val triggerTime =
            System.currentTimeMillis() + minutes * 60 * 1000L

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                !alarmManager.canScheduleExactAlarms()
            ) {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerTime,
                    pendingIntent
                )
            } else {
                alarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerTime,
                    pendingIntent
                )
            }
        } catch (_: SecurityException) {
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                triggerTime,
                pendingIntent
            )
        }
    }

    fun cancel(context: Context, minutes: Int) {

        val intent = Intent(context, AlarmReceiver::class.java)

        val pendingIntent = PendingIntent.getBroadcast(
            context,
            minutes,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val alarmManager =
            context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

        alarmManager.cancel(pendingIntent)
        pendingIntent.cancel()
    }
}

class AlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {

        val minutes = intent.getIntExtra("minutes", 5)

        // Планируем следующее уведомление.
        AlarmScheduler.schedule(context, minutes)

        val asyncResult = goAsync()

        thread {
            try {
                val connection = URL(
                    "https://api.binance.com/api/v3/ticker/24hr?symbol=BTCUSDT"
                ).openConnection() as HttpURLConnection

                connection.connectTimeout = 15000
                connection.readTimeout = 15000

                try {
                    val response = connection.inputStream.bufferedReader().use {
                        it.readText()
                    }

                    val data = JSONObject(response)

                    showNotification(
                        context,
                        minutes,
                        data.getString("lastPrice"),
                        data.getString("priceChangePercent")
                    )

                } finally {
                    connection.disconnect()
                }

            } catch (_: Exception) {

            } finally {
                asyncResult.finish()
            }
        }
    }

    private fun showNotification(
        context: Context,
        minutes: Int,
        price: String,
        percent: String
    ) {

        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(
                android.Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val manager =
            context.getSystemService(Context.NOTIFICATION_SERVICE)
                as NotificationManager

        val soundEnabled = context.getSharedPreferences(
            "btc_settings",
            Context.MODE_PRIVATE
        ).getBoolean("sound_enabled", true)

        val channelId = if (soundEnabled) {
            "btc_alerts_sound_v3"
        } else {
            "btc_alerts_silent_v3"
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {

            if (manager.getNotificationChannel(channelId) == null) {

                val channel = NotificationChannel(
                    channelId,
                    if (soundEnabled) "BTC Monitor со звуком"
                    else "BTC Monitor без звука",
                    NotificationManager.IMPORTANCE_HIGH
                )

                if (soundEnabled) {
                    channel.setSound(
                        Settings.System.DEFAULT_NOTIFICATION_URI,
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                            .build()
                    )
                } else {
                    channel.setSound(null, null)
                }

                manager.createNotificationChannel(channel)
            }
        }

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, channelId)
        } else {
            Notification.Builder(context).apply {
                if (soundEnabled) {
                    setSound(Settings.System.DEFAULT_NOTIFICATION_URI)
                }
            }
        }

        val notification = builder
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("BTC/USDT — $price USDT")
            .setContentText(
                "$percent% за 24 часа • Каждые $minutes мин."
            )
            .setAutoCancel(true)
            .setPriority(Notification.PRIORITY_HIGH)
            .build()

        manager.notify(minutes, notification)
    }
}

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {

        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return

        val preferences = context.getSharedPreferences(
            "btc_settings",
            Context.MODE_PRIVATE
        )

        listOf(5, 15, 30, 60).forEach { minutes ->

            if (preferences.getBoolean("notify_$minutes", false)) {
                AlarmScheduler.schedule(context, minutes)
            }
        }
    }
}
