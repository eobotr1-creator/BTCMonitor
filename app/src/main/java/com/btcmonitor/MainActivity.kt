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
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.text.SpannableStringBuilder
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.GestureDetector
import android.view.View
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
import org.json.JSONArray
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs

class MainActivity : Activity() {

    private lateinit var priceView: TextView
    private lateinit var changeView: TextView
    private lateinit var statusView: TextView
    private lateinit var chartView: CandleChartView
    private lateinit var levelsView: TextView
    private lateinit var settingsPanel: LinearLayout

    private val handler = Handler(Looper.getMainLooper())

    @Volatile private var currentPrice = 0.0
    @Volatile private var currentPercent = 0.0

    private var socket: WebSocket? = null
    private var destroyed = false
    private val candles = mutableListOf<Candle>()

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

    private val chartRefreshTask = object : Runnable {
        override fun run() {
            if (!destroyed) {
                fetchCandles()
                handler.postDelayed(this, 60_000)
            }
        }
    }

    private val liveCandleTask = object : Runnable {
        override fun run() {
            if (!destroyed) {
                updateLiveCandle()
                handler.postDelayed(this, 2_000)
            }
        }
    }

    private val supportRefreshTask = object : Runnable {
        override fun run() {
            if (!destroyed) {
                fetchSupportResistance()
                handler.postDelayed(this, 60_000)
            }
        }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val dark = Color.rgb(8, 15, 25)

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
            setPadding(dp(18), dp(12), dp(18), dp(24))
            setBackgroundColor(dark)
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val title = TextView(this).apply {
            text = "₿ BTC MONITOR"
            textSize = 25f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER_VERTICAL
        }

        val gear = TextView(this).apply {
            text = "⚙️"
            textSize = 27f
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(5), dp(5), dp(5))
            setOnClickListener {
                settingsPanel.visibility =
                    if (settingsPanel.visibility == View.VISIBLE) {
                        View.GONE
                    } else {
                        View.VISIBLE
                    }
            }
        }

        header.addView(
            title,
            LinearLayout.LayoutParams(0, dp(48), 1f)
        )

        header.addView(
            gear,
            LinearLayout.LayoutParams(dp(52), dp(48))
        )

        priceView = TextView(this).apply {
            text = "Загрузка курса..."
            textSize = 42f
            setTextColor(Color.rgb(255, 190, 50))
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, dp(8))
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
            setPadding(0, dp(12), 0, dp(12))
        }

        levelsView = TextView(this).apply {
            text =
                "BINANCE — SUPPORT / RESISTANCE\n" +
                "5м:  S1 —   S2 —\n" +
                "     R1 —   R2 —\n" +
                "15м: S1 —   S2 —\n" +
                "     R1 —   R2 —\n" +
                "1ч:  S1 —   S2 —\n" +
                "     R1 —   R2 —"

            textSize = 15f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(0, dp(8), 0, dp(10))
        }

        chartView = CandleChartView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(440)
            )
        }

        settingsPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setBackgroundColor(Color.rgb(18, 30, 45))
            visibility = View.GONE
        }

        val notificationTitle = TextView(this).apply {
            text = "НАСТРОЙКИ УВЕДОМЛЕНИЙ"
            textSize = 17f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(12))
        }

        settingsPanel.addView(notificationTitle)

        listOf(5, 15, 30, 60).forEach { minutes ->

            val toggle = Switch(this).apply {
                text = "Уведомления каждые $minutes минут"
                textSize = 15f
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
                        AlarmScheduler.schedule(
                            this@MainActivity,
                            minutes
                        )
                        requestExactAlarmAccessIfNeeded()
                    } else {
                        AlarmScheduler.cancel(
                            this@MainActivity,
                            minutes
                        )
                    }
                }
            }

            settingsPanel.addView(toggle)
        }

        val soundToggle = Switch(this).apply {
            text = "Звук уведомлений"
            textSize = 15f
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

        settingsPanel.addView(soundToggle)

        root.addView(header)
        root.addView(settingsPanel)
        root.addView(priceView)
        root.addView(changeView)
        root.addView(statusView)
        root.addView(chartView)
        root.addView(levelsView)

        val scroll = ScrollView(this).apply {
            setBackgroundColor(dark)
            isFillViewport = true
            addView(root)
        }

        val originalLeft = dp(18)
        val originalTop = dp(12)
        val originalRight = dp(18)
        val originalBottom = dp(24)

        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars()
            )

            view.setPadding(
                originalLeft,
                originalTop + bars.top + dp(42),
                originalRight,
                originalBottom + bars.bottom
            )

            insets
        }

        setContentView(scroll)

        // Автоматически подгоняем только высоту графика.
        root.viewTreeObserver.addOnGlobalLayoutListener {
            val viewportHeight = scroll.height

            if (viewportHeight > 0) {
                var otherHeight = 0

                for (i in 0 until root.childCount) {
                    val child = root.getChildAt(i)

                    if (
                        child !== chartView &&
                        child.visibility != View.GONE
                    ) {
                        val lp =
                            child.layoutParams as LinearLayout.LayoutParams

                        otherHeight += child.measuredHeight
                        otherHeight += lp.topMargin + lp.bottomMargin
                    }
                }

                val availableHeight = (
                    viewportHeight -
                    root.paddingTop -
                    root.paddingBottom -
                    otherHeight
                ).coerceAtLeast(dp(80))

                val params =
                    chartView.layoutParams as LinearLayout.LayoutParams

                if (params.height != availableHeight) {
                    params.height = availableHeight
                    chartView.layoutParams = params
                }
            }
        }

        if (
            Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(
                android.Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
                REQUEST_NOTIFICATIONS
            )
        }

        scheduleEnabledNotifications()
        fetchLatestPrice()
        fetchCandles()
        fetchSupportResistance()

        handler.postDelayed(chartRefreshTask, 60_000)
        handler.postDelayed(liveCandleTask, 2_000)
        handler.postDelayed(supportRefreshTask, 60_000)

        connectToBinance()
    }

    override fun onResume() {
        super.onResume()
        if (::priceView.isInitialized) {
            scheduleEnabledNotifications()
        }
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
            val alarmManager =
                getSystemService(ALARM_SERVICE) as AlarmManager

            if (!alarmManager.canScheduleExactAlarms()) {
                try {
                    val intent = Intent(
                        Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM
                    ).apply {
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
            .url(
                "https://api.binance.com/api/v3/ticker/24hr?symbol=BTCUSDT"
            )
            .build()

        client.newCall(request).enqueue(object : okhttp3.Callback {

            override fun onFailure(
                call: okhttp3.Call,
                e: java.io.IOException
            ) {
                handler.post {
                    if (!destroyed) {
                        statusView.text =
                            "Нет связи. Повторите обновление."
                    }
                }
            }

            override fun onResponse(
                call: okhttp3.Call,
                response: Response
            ) {
                response.use {
                    if (!it.isSuccessful) return

                    try {
                        val data = JSONObject(
                            it.body?.string() ?: return
                        )

                        currentPrice = data.getDouble("lastPrice")
                        currentPercent =
                            data.getDouble("priceChangePercent")

                        handler.post {
                            if (!destroyed) updatePriceViews()
                        }
                    } catch (_: Exception) {
                        handler.post {
                            if (!destroyed) {
                                statusView.text =
                                    "Ошибка чтения данных Binance."
                            }
                        }
                    }
                }
            }
        })
    }

    private fun fetchCandles() {
        val request = Request.Builder()
            .url(
                "https://api.binance.com/api/v3/klines?symbol=BTCUSDT&interval=3m&limit=480"
            )
            .build()

        client.newCall(request).enqueue(object : okhttp3.Callback {

            override fun onFailure(
                call: okhttp3.Call,
                e: java.io.IOException
            ) {
                // Сохраняем последние свечи.
            }

            override fun onResponse(
                call: okhttp3.Call,
                response: Response
            ) {
                response.use {
                    if (!it.isSuccessful) return

                    try {
                        val array = JSONArray(
                            it.body?.string() ?: return
                        )

                        val loaded = mutableListOf<Candle>()

                        for (i in 0 until array.length()) {
                            val row = array.getJSONArray(i)

                            loaded.add(
                                Candle(
                                    row.getLong(0),
                                    row.getString(1).toDouble(),
                                    row.getString(2).toDouble(),
                                    row.getString(3).toDouble(),
                                    row.getString(4).toDouble()
                                )
                            )
                        }

                        handler.post {
                            if (!destroyed && loaded.isNotEmpty()) {
                                candles.clear()
                                candles.addAll(loaded.takeLast(480))
                                updateLiveCandle()
                                chartView.setCandles(candles.toList())
                            }
                        }
                    } catch (_: Exception) {
                        // Не заменяем график некорректными данными.
                    }
                }
            }
        })
    }
