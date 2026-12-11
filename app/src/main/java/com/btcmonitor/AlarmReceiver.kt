
package com.btcmonitor

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit

class AlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val minutes = intent.getIntExtra(
            AlarmScheduler.EXTRA_MINUTES,
            0
        )

        if (minutes <= 0) return

        val pendingResult = goAsync()

        Thread {
            try {
                val prefs = context.getSharedPreferences(
                    "btc_settings",
                    Context.MODE_PRIVATE
                )

                val symbol = prefs.getString(
                    "selected_symbol",
                    "BTCUSDT"
                ) ?: "BTCUSDT"

                if (!symbol.matches(Regex("[A-Z0-9]{5,15}"))) {
                    return@Thread
                }

                val pairName = when (symbol) {
                    "BTCUSDT" -> "BTC/USDT"
                    "ETHUSDT" -> "ETH/USDT"
                    "BNBUSDT" -> "BNB/USDT"
                    "SOLUSDT" -> "SOL/USDT"
                    "XRPUSDT" -> "XRP/USDT"
                    "DOGEUSDT" -> "DOGE/USDT"
                    "ADAUSDT" -> "ADA/USDT"
                    "LTCUSDT" -> "LTC/USDT"
                    else -> symbol
                }

                val client = OkHttpClient.Builder()
                    .callTimeout(15, TimeUnit.SECONDS)
                    .build()

                val request = Request.Builder()
                    .url(
                        "https://api.binance.com/api/v3/ticker/price?symbol=$symbol"
                    )
                    .build()

                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@use

                    val json = JSONObject(
                        response.body?.string() ?: return@use
                    )

                    val price = json.getString("price").toDouble()

                    val currentSymbol = prefs.getString(
                        "selected_symbol",
                        "BTCUSDT"
                    ) ?: "BTCUSDT"

                    if (currentSymbol == symbol) {
                        showNotification(
                            context,
                            minutes,
                            pairName,
                            price
                        )
                    }
                }

            } catch (_: Exception) {
                // При ошибке сети уведомление пропускается.
            } finally {
                val prefs = context.getSharedPreferences(
                    "btc_settings",
                    Context.MODE_PRIVATE
                )

                if (prefs.getBoolean("notify_$minutes", false)) {
                    AlarmScheduler.schedule(context, minutes)
                }

                pendingResult.finish()
            }
        }.start()
    }

    private fun showNotification(
        context: Context,
        minutes: Int,
        pairName: String,
        price: Double
    ) {
        val prefs = context.getSharedPreferences(
            "btc_settings",
            Context.MODE_PRIVATE
        )

        val soundEnabled = prefs.getBoolean(
            "sound_enabled",
            true
        )

        val channelId = if (soundEnabled) {
            CHANNEL_SOUND
        } else {
            CHANNEL_SILENT
        }

        createChannels(context)

        val openApp = PendingIntent.getActivity(
            context,
            100,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
        )

        val formattedPrice = String.format(
            Locale.US,
            "%,.2f",
            price
        )

        val notification = NotificationCompat.Builder(
            context,
            channelId
        )
            .setSmallIcon(android.R.drawable.stat_notify_sync_noanim)
            .setContentTitle("BTC Monitor")
            .setContentText("$pairName: \$${formattedPrice}")
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText(
                        "Текущий курс $pairName: \$${formattedPrice}\n" +
                            "Интервал: $minutes мин."
                    )
            )
            .setContentIntent(openApp)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setSound(
                RingtoneManager.getDefaultUri(
                    RingtoneManager.TYPE_NOTIFICATION
                )
            )
            .build()

        try {
            NotificationManagerCompat
                .from(context)
                .notify(minutes, notification)
        } catch (_: SecurityException) {
            // Нет разрешения на уведомления.
        }
    }

    private fun createChannels(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(
                Context.NOTIFICATION_SERVICE
            ) as NotificationManager

            val soundChannel = NotificationChannel(
                CHANNEL_SOUND,
                "Уведомления с звуком",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description =
                    "Уведомления о курсе выбранной пары со звуком"

                setSound(
                    RingtoneManager.getDefaultUri(
                        RingtoneManager.TYPE_NOTIFICATION
                    ),
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                enableVibration(true)
                lockscreenVisibility =
                    android.app.Notification.VISIBILITY_PUBLIC
            }

            val silentChannel = NotificationChannel(
                CHANNEL_SILENT,
                "Уведомления без звука",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description =
                    "Уведомления о курсе выбранной пары без звука"

                setSound(null, null)
                enableVibration(false)
            }

            manager.createNotificationChannel(soundChannel)
            manager.createNotificationChannel(silentChannel)
        }
    }

    companion object {
        private const val CHANNEL_SOUND = "btc_price_sound_v2"
        private const val CHANNEL_SILENT = "btc_price_silent_v2"
    }
}
