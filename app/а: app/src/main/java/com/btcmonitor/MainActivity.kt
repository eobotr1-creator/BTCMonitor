
package com.btcmonitor

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.graphics.Color
import android.view.Gravity
import android.widget.*
import android.os.Build
import android.content.pm.PackageManager
import okhttp3.*
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit

class MainActivity : Activity() {

    private lateinit var price: TextView
    private lateinit var change: TextView
    private lateinit var status: TextView

    private val handler = Handler(Looper.getMainLooper())

    @Volatile
    private var currentPrice = "Загрузка..."

    @Volatile
    private var currentPercent = "0.00"

    private var socket: WebSocket? = null
    private var destroyed = false

    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .build()

    private val preferences by lazy {
        getSharedPreferences("btc_settings", MODE_PRIVATE)
    }

    private val reconnectTask = object : Runnable {
        override fun run() {
            if (!destroyed) connect()
        }
    }

    private val displayTask = object : Runnable {
        override fun run() {
            if (destroyed) return
            updateDisplay()
            handler.postDelayed(this, 1000)
        }
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(30), dp(24), dp(30))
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
            setPadding(0, dp(40), 0, dp(20))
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
            setPadding(0, dp(20), 0, dp(20))
        }

        val notificationTitle = TextView(this).apply {
            text = "УВЕДОМЛЕНИЯ О КУРСЕ"
            textSize = 18f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, dp(25), 0, dp(10))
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
            text = "ОБНОВИТЬ КУРС"
            setOnClickListener {
                fetchLatestPrice()
            }
        }

        layout.addView(refresh)

        val scrollView = ScrollView(this)
        scrollView.addView(layout)
        setContentView(scrollView)

        listOf(5, 15, 30, 60).forEach { minutes ->
            if (preferences.getBoolean("notify_$minutes", false)) {
                AlarmScheduler.schedule(this, minutes)
            }
        }

        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(
                    android.Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(
                    arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
                    100
                )
            }
        }

        handler.post(displayTask)

        connect()
        fetchLatestPrice()
    }

    private fun updateDisplay() {

        price.text = if (currentPrice == "Загрузка...") {
            currentPrice
        } else {
            "\$$currentPrice"
        }

        val percent = currentPercent.toDoubleOrNull() ?: 0.0

        change.text = String.format(
            Locale.US,
            "%+.2f%% за 24 часа",
            percent
        )

        change.setTextColor(
            if (percent >= 0) Color.GREEN else Color.RED
        )
    }

    private fun fetchLatestPrice() {

        val request = Request.Builder()
            .url(
                "https://api.binance.com/api/v3/ticker/24hr?symbol=BTCUSDT"
            )
            .build()

        client.newCall(request).enqueue(object : Callback {

            override fun onFailure(call: Call, e: java.io.IOException) {
                if (destroyed) return
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    if (!it.isSuccessful) return

                    try {
                        val data = JSONObject(it.body?.string() ?: return)

                        currentPrice = data.getString("lastPrice")
                        currentPercent = data.getString("priceChangePercent")

                        handler.post {
                            if (!destroyed) updateDisplay()
                        }

                    } catch (_: Exception) {
                    }
                }
            }
        })
    }

    private fun connect() {

        handler.removeCallbacks(reconnectTask)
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
                    response: Response
                ) {
                    handler.post {
                        if (!destroyed) {
                            status.text = "Подключено к Binance • Онлайн"
                        }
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

                        handler.post {
                            if (!destroyed) updateDisplay()
                        }

                    } catch (_: Exception) {
                    }
                }

                override fun onFailure(
                    webSocket: WebSocket,
                    t: Throwable,
                    response: Response?
                ) {
                    handler.post {
                        if (!destroyed) {
                            status.text = "Нет соединения. Повторное подключение..."
                            handler.removeCallbacks(reconnectTask)
                            handler.postDelayed(reconnectTask, 5000)
                        }
                    }
                }

                override fun onClosed(
                    webSocket: WebSocket,
                    code: Int,
                    reason: String
                ) {
                    handler.post {
                        if (!destroyed) {
                            status.text = "Соединение закрыто. Переподключение..."
                            handler.removeCallbacks(reconnectTask)
                            handler.postDelayed(reconnectTask, 5000)
                        }
                    }
                }
            }
        )
    }

    override fun onDestroy() {
        destroyed = true

        handler.removeCallbacks(displayTask)
        handler.removeCallbacks(reconnectTask)

        socket?.cancel()
        client.dispatcher.executorService.shutdown()

        super.onDestroy()
    }
}
