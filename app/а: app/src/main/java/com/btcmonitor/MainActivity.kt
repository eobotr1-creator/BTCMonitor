
package com.btcmonitor

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.graphics.Color
import android.view.Gravity
import android.widget.*
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class MainActivity : Activity() {

    private lateinit var price: TextView
    private lateinit var change: TextView
    private lateinit var status: TextView

    private val handler = Handler(Looper.getMainLooper())

    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private var socket: WebSocket? = null
    private var currentPrice = "Загрузка..."
    private var currentPercent = "0.00"

    private val preferences by lazy {
        getSharedPreferences("btc_settings", MODE_PRIVATE)
    }

    private val displayTask = object : Runnable {
        override fun run() {
            price.text = if (currentPrice == "Загрузка...") {
                currentPrice
            } else {
                "\$$currentPrice"
            }

            val percent = currentPercent.toDoubleOrNull() ?: 0.0

            change.text = String.format(
                "%+.2f%% за 24 часа",
                percent
            )

            change.setTextColor(
                if (percent >= 0) Color.GREEN else Color.RED
            )

            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(24, 30, 24, 30)
            setBackgroundColor(Color.rgb(15, 20, 30))
        }

        val title = TextView(this).apply {
            text = "₿ BTC MONITOR"
            textSize = 30f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }

        price = TextView(this).apply {
            text = "Загрузка курса..."
            textSize = 34f
            setTextColor(Color.rgb(255, 190, 50))
            gravity = Gravity.CENTER
            setPadding(0, 40, 0, 20)
        }

        change = TextView(this).apply {
            textSize = 20f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }

        status = TextView(this).apply {
            text = "Подключение к Binance..."
            textSize = 14f
            setTextColor(Color.LTGRAY)
            gravity = Gravity.CENTER
            setPadding(0, 20, 0, 20)
        }

        val notificationTitle = TextView(this).apply {
            text = "УВЕДОМЛЕНИЯ О КУРСЕ"
            textSize = 18f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, 25, 0, 10)
        }

        layout.addView(title)
        layout.addView(price)
        layout.addView(change)
        layout.addView(status)
        layout.addView(notificationTitle)

        listOf(5, 15, 30, 60).forEach { minutes ->

            val notificationSwitch = Switch(this).apply {
                text = "Уведомления каждые $minutes минут"
                textSize = 16f
                setTextColor(Color.WHITE)

                isChecked = preferences.getBoolean(
                    "notify_$minutes",
                    false
                )

                setOnCheckedChangeListener { _, checked ->

                    preferences.edit()
                        .putBoolean("notify_$minutes", checked)
                        .apply()

                    if (checked) {
                        AlarmScheduler.schedule(this@MainActivity, minutes)
                    } else {
                        AlarmScheduler.cancel(this@MainActivity, minutes)
                    }
                }
            }

            layout.addView(notificationSwitch)
        }

        val soundSwitch = Switch(this).apply {
            text = "Звук уведомлений"
            textSize = 16f
            setTextColor(Color.WHITE)

            isChecked = preferences.getBoolean(
                "sound_enabled",
                true
            )

            setOnCheckedChangeListener { _, checked ->
                preferences.edit()
                    .putBoolean("sound_enabled", checked)
                    .apply()
            }
        }

        layout.addView(soundSwitch)

        val refresh = Button(this).apply {
            text = "ПОДКЛЮЧИТЬ ЗАНОВО"
            setOnClickListener { connect() }
        }

        layout.addView(refresh)

        setContentView(layout)

        // Восстанавливаем включённые уведомления
        listOf(5, 15, 30, 60).forEach { minutes ->
            if (preferences.getBoolean("notify_$minutes", false)) {
                AlarmScheduler.schedule(this, minutes)
            }
        }

        // Запрашиваем разрешение на уведомления
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(
                    android.Manifest.permission.POST_NOTIFICATIONS
                ) != android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(
                    arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
                    100
                )
            }
        }

        // Проверяем разрешение на точные будильники
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            val alarmManager = getSystemService(
                android.app.AlarmManager::class.java
            )

            if (!alarmManager.canScheduleExactAlarms()) {
                val intent = android.content.Intent(
                    android.provider.Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM
                )

                intent.data = android.net.Uri.parse(
                    "package:$packageName"
                )

                startActivity(intent)
            }
        }

        handler.post(displayTask)
        connect()
    }

    private fun connect() {
        socket?.cancel()

        status.text = "Подключение к Binance..."

        val request = Request.Builder()
            .url("wss://stream.binance.com:9443/ws/btcusdt@ticker")
            .build()

        socket = client.newWebSocket(
            request,
            object : WebSocketListener() {

                override fun onOpen(
                    webSocket: WebSocket,
                    response: okhttp3.Response
                ) {
                    runOnUiThread {
                        status.text = "Подключено к Binance"
                    }
                }

                override fun onMessage(
                    webSocket: WebSocket,
                    text: String
                ) {
                    try {
                        val data = JSONObject(text)
                        currentPrice = data.getString("c")
                        currentPercent = data.getString("P")
                    } catch (_: Exception) {
                    }
                }

                override fun onFailure(
                    webSocket: WebSocket,
                    t: Throwable,
                    response: okhttp3.Response?
                ) {
                    runOnUiThread {
                        status.text = "Нет соединения. Нажми подключить заново."
                    }
                }
            }
        )
    }

    override fun onDestroy() {
        handler.removeCallbacks(displayTask)
        socket?.close(1000, "App closed")
        client.dispatcher.executorService.shutdown()
        super.onDestroy()
    }
}
