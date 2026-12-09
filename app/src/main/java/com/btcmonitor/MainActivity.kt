
package com.btcmonitor

import android.app.Activity
import android.app.AlarmManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.graphics.Color
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit

class MainActivity : Activity() {

    private lateinit var priceView: TextView
    private lateinit var changeView: TextView
    private lateinit var statusView: TextView

    private val handler = Handler(Looper.getMainLooper())

    @Volatile private var currentPrice = 0.0
    @Volatile private var currentPercent = 0.0

    private var socket: WebSocket? = null
    private var destroyed = false

    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val preferences by lazy {
        getSharedPreferences("btc_settings", MODE_PRIVATE)
    }

    private val reconnectTask = Runnable {
        if (!destroyed) connectToBinance()
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val dark = Color.rgb(15, 20, 30)

        // Тёмный фон системных областей и содержимого.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT

        if (Build.VERSION.SDK_INT >= 29) {
            window.isNavigationBarContrastEnforced = false
            window.isStatusBarContrastEnforced = false
        }

        WindowCompat.getInsetsController(
            window,
            window.decorView
        ).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(22), dp(28), dp(22), dp(28))
            setBackgroundColor(dark)
        }

        val title = TextView(this).apply {
            text = "₿ BTC MONITOR"
            textSize = 29f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }

        priceView = TextView(this).apply {
            text = "Загрузка курса..."
            textSize = 34f
            setTextColor(Color.rgb(255, 190, 50))
            gravity = Gravity.CENTER
            setPadding(0, dp(34), 0, dp(12))
        }

        changeView = TextView(this).apply {
            textSize = 19f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }

        statusView = TextView(this).apply {
            text = "Подключение к Binance..."
            textSize = 14f
            setTextColor(Color.LTGRAY)
            gravity = Gravity.CENTER
            setPadding(0, dp(18), 0, dp(18))
        }

        val notificationTitle = TextView(this).apply {
            text = "УВЕДОМЛЕНИЯ О КУРСЕ"
            textSize = 18f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, dp(22), 0, dp(12))
        }

        root.addView(title)
        root.addView(priceView)
        root.addView(changeView)
        root.addView(statusView)
        root.addView(notificationTitle)

        listOf(5, 15, 30, 60).forEach { minutes ->
            val toggle = Switch(this).apply {
                text = "Уведомления каждые $minutes минут"
                textSize = 16f
                setTextColor(Color.WHITE)
                isChecked = preferences.getBoolean("notify_$minutes", false)

                setOnCheckedChangeListener { _, checked ->
                    preferences.edit().putBoolean("notify_$minutes", checked).apply()
                    if (checked) {
                        AlarmScheduler.schedule(this@MainActivity, minutes)
                        requestExactAlarmAccessIfNeeded()
                    } else {
                        AlarmScheduler.cancel(this@MainActivity, minutes)
                    }
                }
            }
            root.addView(toggle)
        }

        val soundToggle = Switch(this).apply {
            text = "Звук уведомлений"
            textSize = 16f
            setTextColor(Color.WHITE)
            isChecked = preferences.getBoolean("sound_enabled", true)
            setOnCheckedChangeListener { _, checked ->
                preferences.edit().putBoolean("sound_enabled", checked).apply()
            }
        }
        root.addView(soundToggle)

        val refreshButton = Button(this).apply {
            text = "ОБНОВИТЬ КУРС"
            setOnClickListener { fetchLatestPrice() }
        }
        root.addView(refreshButton)

        val scroll = ScrollView(this).apply {
            setBackgroundColor(dark)
            isFillViewport = true
            addView(root)
        }

        // Отступы для содержимого, фон при этом остаётся на весь экран.
        val originalLeft = dp(22)
        val originalTop = dp(28)
        val originalRight = dp(22)
        val originalBottom = dp(28)

        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars()
            )
            view.setPadding(
                originalLeft,
                originalTop + bars.top,
                originalRight,
                originalBottom + bars.bottom
            )
            insets
        }

        setContentView(scroll)

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
                REQUEST_NOTIFICATIONS
            )
        }

        scheduleEnabledNotifications()
        fetchLatestPrice()
        connectToBinance()
    }

    override fun onResume() {
        super.onResume()
        if (::priceView.isInitialized) scheduleEnabledNotifications()
    }

    private fun scheduleEnabledNotifications() {
        listOf(5, 15, 30, 60).forEach { minutes ->
            if (preferences.getBoolean("notify_$minutes", false)) {
                AlarmScheduler.schedule(this, minutes)
            }
        }
    }

    private fun requestExactAlarmAccessIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val alarmManager = getSystemService(ALARM_SERVICE) as AlarmManager
            if (!alarmManager.canScheduleExactAlarms()) {
                try {
                    val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    startActivity(intent)
                } catch (_: Exception) {
                    // Используется менее точное расписание.
                }
            }
        }
    }

    private fun fetchLatestPrice() {
        val request = Request.Builder()
            .url("https://api.binance.com/api/v3/ticker/24hr?symbol=BTCUSDT")
            .build()

        client.newCall(request).enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                handler.post {
                    if (!destroyed) statusView.text = "Нет связи. Повторите обновление."
                }
            }

            override fun onResponse(call: okhttp3.Call, response: Response) {
                response.use {
                    if (!it.isSuccessful) return
                    try {
                        val data = JSONObject(it.body?.string() ?: return)
                        currentPrice = data.getDouble("lastPrice")
                        currentPercent = data.getDouble("priceChangePercent")
                        handler.post { if (!destroyed) updatePriceViews() }
                    } catch (_: Exception) {
                        handler.post {
                            if (!destroyed) statusView.text =
                                "Не удалось прочитать данные Binance."
                        }
                    }
                }
            }
        })
    }

    private fun connectToBinance() {
        if (destroyed) return
        socket?.cancel()

        val request = Request.Builder()
            .url("wss://stream.binance.com:9443/ws/btcusdt@ticker")
            .build()

        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                handler.post {
                    if (!destroyed) statusView.text = "Подключено к Binance • Онлайн"
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val data = JSONObject(text)
                    currentPrice = data.getDouble("c")
                    currentPercent = data.getDouble("P")
                    handler.post { if (!destroyed) updatePriceViews() }
                } catch (_: Exception) {
                    // Игнорируем некорректные данные.
                }
            }

            override fun onFailure(
                webSocket: WebSocket,
                t: Throwable,
                response: Response?
            ) {
                scheduleReconnect()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                scheduleReconnect()
            }
        })
    }

    private fun scheduleReconnect() {
        handler.post {
            if (!destroyed) {
                statusView.text = "Связь потеряна. Переподключение..."
                handler.removeCallbacks(reconnectTask)
                handler.postDelayed(reconnectTask, 5_000)
            }
        }
    }

    private fun updatePriceViews() {
        priceView.text = String.format(Locale.US, "$%,.2f", currentPrice)
        changeView.text =
            String.format(Locale.US, "%+.2f%% за 24 часа", currentPercent)
        changeView.setTextColor(if (currentPercent >= 0) Color.GREEN else Color.RED)
    }

    override fun onDestroy() {
        destroyed = true
        handler.removeCallbacks(reconnectTask)
        socket?.cancel()
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
        super.onDestroy()
    }

    companion object {
        private const val REQUEST_NOTIFICATIONS = 100
    }
}
