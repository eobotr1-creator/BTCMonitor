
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
import android.graphics.Typeface
import android.graphics.RectF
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
import kotlin.math.max
import kotlin.math.min

class MainActivity : Activity() {

    private lateinit var priceView: TextView
    private lateinit var changeView: TextView
    private lateinit var statusView: TextView
    private lateinit var chartView: CandleChartView
    private lateinit var settingsPanel: LinearLayout
    private lateinit var levelsContainer: LinearLayout

    private val handler = Handler(Looper.getMainLooper())

    @Volatile
    private var currentPrice = 0.0

    @Volatile
    private var currentPercent = 0.0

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

    private fun formatPrice(value: Double?): String {
        return value?.let {
            String.format(Locale.US, "%,.2f", it)
        } ?: "—"
    }

    private fun makeText(
        text: String,
        size: Float,
        color: Int,
        bold: Boolean = false
    ): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = size
            setTextColor(color)
            gravity = Gravity.CENTER
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val black = Color.BLACK
        val panelColor = Color.rgb(18, 18, 18)
        val green = Color.rgb(0, 220, 130)
        val red = Color.rgb(255, 65, 75)
        val orange = Color.rgb(247, 147, 26)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = black
        window.navigationBarColor = black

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
            setPadding(dp(10), dp(8), dp(10), dp(12))
            setBackgroundColor(black)
        }

        // ШАПКА

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val bitcoinIcon = makeText(
            "₿", 36f, orange, true
        )

        val title = TextView(this).apply {
            text = "BTC/USDT"
            textSize = 24f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), 0, 0, 0)
        }

        val gear = makeText("⚙", 29f, Color.WHITE).apply {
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
            bitcoinIcon,
            LinearLayout.LayoutParams(dp(46), dp(48))
        )

        header.addView(
            title,
            LinearLayout.LayoutParams(0, dp(48), 1f)
        )

        header.addView(
            gear,
            LinearLayout.LayoutParams(dp(45), dp(48))
        )

        // ТЕКУЩАЯ ЦЕНА

        priceView = TextView(this).apply {
            text = "Загрузка..."
            textSize = 39f
            setTextColor(green)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, dp(3), 0, dp(5))
        }

        // Служебные поля оставлены для работы Binance.
        // На главном экране они не отображаются.

        changeView = makeText("", 14f, Color.WHITE)
        statusView = makeText(
            "Подключение к Binance...",
            12f,
            Color.LTGRAY
        )

        // НАСТРОЙКИ

        settingsPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setBackgroundColor(panelColor)
            visibility = View.GONE
        }

        val notificationTitle = makeText(
            "НАСТРОЙКИ УВЕДОМЛЕНИЙ",
            16f,
            Color.WHITE,
            true
        ).apply {
            setPadding(0, dp(8), 0, dp(12))
        }

        settingsPanel.addView(notificationTitle)

        listOf(5, 15, 30, 60).forEach { minutes ->

            val toggle = Switch(this).apply {
                text = "Уведомления каждые $minutes минут"
                textSize = 14f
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
            textSize = 14f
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

        // ГРАФИК

        chartView = CandleChartView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(390)
            )
        }

        // БЛОК УРОВНЕЙ

        levelsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(black)
            setPadding(dp(4), dp(7), dp(4), dp(4))
        }

        val levelsTitle = makeText(
            "BINANCE  •  SUPPORT / RESISTANCE",
            13f,
            Color.LTGRAY,
            true
        ).apply {
            setPadding(0, dp(4), 0, dp(8))
        }

        levelsContainer.addView(levelsTitle)

        val columns = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        val supportColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }

        val resistanceColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }

        columns.addView(
            supportColumn,
            LinearLayout.LayoutParams(0, dp(86), 1f)
        )

        columns.addView(
            resistanceColumn,
            LinearLayout.LayoutParams(0, dp(86), 1f)
        )

        val s1View = makeText(
            "S1   —",
            17f,
            green,
            true
        )

        val s2View = makeText(
            "S2   —",
            17f,
            green,
            true
        )

        val r1View = makeText(
            "R1   —",
            17f,
            red,
            true
        )

        val r2View = makeText(
            "R2   —",
            17f,
            red,
            true
        )

        supportColumn.addView(
            s1View,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(38)
            )
        )

        supportColumn.addView(
            s2View,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(38)
            )
        )

        resistanceColumn.addView(
            r1View,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(38)
            )
        )

        resistanceColumn.addView(
            r2View,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(38)
            )
        )

        levelsContainer.addView(columns)

        // Скрытые значения для сохранения всех таймфреймов.
        val additionalLevels = makeText(
            "15м   S1 —   S2 —   R1 —   R2 —     1ч   S1 —   S2 —   R1 —   R2 —",
            10f,
            Color.GRAY
        )

        levelsContainer.addView(additionalLevels)

        // Сохраняем ссылки на основные значения.
        support1Text = s1View
        support2Text = s2View
        resistance1Text = r1View
        resistance2Text = r2View
        additionalLevelsText = additionalLevels

        root.addView(header)
        root.addView(settingsPanel)
        root.addView(priceView)
        root.addView(chartView)
        root.addView(levelsContainer)

        val scroll = ScrollView(this).apply {
            setBackgroundColor(black)
            isFillViewport = true
            addView(root)
        }

        val originalLeft = dp(10)
        val originalTop = dp(8)
        val originalRight = dp(10)
        val originalBottom = dp(12)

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

    private lateinit var support1Text: TextView
    private lateinit var support2Text: TextView
    private lateinit var resistance1Text: TextView
    private lateinit var resistance2Text: TextView
    private lateinit var additionalLevelsText: TextView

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
                }
            }
        }
    }

    // ТЕКУЩАЯ ЦЕНА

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
                            "Нет связи. Ожидание обновления..."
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
                    }
                }
            }
        })
    }

    // СВЕЧИ BINANCE

    private fun fetchCandles() {
        val request = Request.Builder()
            .url(
                "https://api.binance.com/api/v3/klines" +
                    "?symbol=BTCUSDT&interval=3m&limit=480"
            )
            .build()

        client.newCall(request).enqueue(object : okhttp3.Callback {

            override fun onFailure(
                call: okhttp3.Call,
                e: java.io.IOException
            ) {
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
                                    time = row.getLong(0),
                                    open = row.getString(1).toDouble(),
                                    high = row.getString(2).toDouble(),
                                    low = row.getString(3).toDouble(),
                                    close = row.getString(4).toDouble(),
                                    volume = row.getString(5).toDouble()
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
                    }
                }
            }
        })
    }

    private fun updateLiveCandle() {
        if (currentPrice <= 0.0 || candles.isEmpty()) return

        val price = currentPrice

        val bucket =
            (System.currentTimeMillis() / 180_000L) * 180_000L

        val last = candles.last()

        when {
            last.time == bucket -> {
                candles[candles.lastIndex] = Candle(
                    time = last.time,
                    open = last.open,
                    high = max(last.high, price),
                    low = min(last.low, price),
                    close = price,
                    volume = last.volume
                )
            }

            last.time < bucket -> {
                candles.add(
                    Candle(
                        time = bucket,
                        open = price,
                        high = price,
                        low = price,
                        close = price,
                        volume = 0.0
                    )
                )
            }

            else -> return
        }

        while (candles.size > 480) {
            candles.removeAt(0)
        }

        chartView.setCandles(candles.toList())
        updatePriceViews()
    }

    // УРОВНИ ПОДДЕРЖКИ И СОПРОТИВЛЕНИЯ

    private fun fetchSupportResistance() {
        val intervals = listOf("5m", "15m", "1h")
        val results = mutableMapOf<String, PriceLevels>()
        val lock = Any()

        intervals.forEach { interval ->

            val request = Request.Builder()
                .url(
                    "https://api.binance.com/api/v3/klines" +
                        "?symbol=BTCUSDT&interval=$interval&limit=500"
                )
                .build()

            client.newCall(request).enqueue(object : okhttp3.Callback {

                override fun onFailure(
                    call: okhttp3.Call,
                    e: java.io.IOException
                ) {
                    synchronized(lock) {
                        results[interval] = PriceLevels()

                        if (results.size == intervals.size) {
                            showSupportResistance(results.toMap())
                        }
                    }
                }

                override fun onResponse(
                    call: okhttp3.Call,
                    response: Response
                ) {
                    response.use {
                        try {
                            if (!it.isSuccessful) {
                                synchronized(lock) {
                                    results[interval] = PriceLevels()

                                    if (results.size == intervals.size) {
                                        showSupportResistance(results.toMap())
                                    }
                                }
                                return
                            }

                            val array = JSONArray(
                                it.body?.string() ?: ""
                            )

                            val data = mutableListOf<Candle>()

                            for (i in 0 until array.length()) {
                                val row = array.getJSONArray(i)

                                data.add(
                                    Candle(
                                        time = row.getLong(0),
                                        open = row.getString(1).toDouble(),
                                        high = row.getString(2).toDouble(),
                                        low = row.getString(3).toDouble(),
                                        close = row.getString(4).toDouble(),
                                        volume = row.getString(5).toDouble()
                                    )
                                )
                            }

                            val result = calculateLevels(data)

                            synchronized(lock) {
                                results[interval] = result

                                if (results.size == intervals.size) {
                                    showSupportResistance(results.toMap())
                                }
                            }

                        } catch (_: Exception) {
                            synchronized(lock) {
                                results[interval] = PriceLevels()

                                if (results.size == intervals.size) {
                                    showSupportResistance(results.toMap())
                                }
                            }
                        }
                    }
                }
            })
        }
    }

    private fun calculateLevels(data: List<Candle>): PriceLevels {
        if (data.size < 10) return PriceLevels()

        val price = currentPrice.takeIf { it > 0.0 }
            ?: data.last().close

        val lows = mutableListOf<Double>()
        val highs = mutableListOf<Double>()

        for (i in 2 until data.size - 2) {
            val candle = data[i]

            if (
                candle.low < data[i - 1].low &&
                candle.low < data[i - 2].low &&
                candle.low <= data[i + 1].low &&
                candle.low <= data[i + 2].low
            ) {
                lows.add(candle.low)
            }

            if (
                candle.high > data[i - 1].high &&
                candle.high > data[i - 2].high &&
                candle.high >= data[i + 1].high &&
                candle.high >= data[i + 2].high
            ) {
                highs.add(candle.high)
            }
        }

        fun nearest(
            values: List<Double>,
            below: Boolean
        ): List<Double> {

            val sorted = values
                .filter {
                    if (below) it < price else it > price
                }
                .sortedBy { abs(it - price) }

            val result = mutableListOf<Double>()

            for (value in sorted) {
                if (
                    result.none {
                        abs(it - value) / value < 0.0015
                    }
                ) {
                    result.add(value)
                }

                if (result.size == 2) break
            }

            return result
        }

        val supports = nearest(lows, true)
        val resistances = nearest(highs, false)

        return PriceLevels(
            s1 = supports.getOrNull(0),
            s2 = supports.getOrNull(1),
            r1 = resistances.getOrNull(0),
            r2 = resistances.getOrNull(1)
        )
    }

    private fun showSupportResistance(
        results: Map<String, PriceLevels>
    ) {
        handler.post {
            if (destroyed || !::levelsContainer.isInitialized) {
                return@post
            }

            val fiveMinute = results["5m"] ?: PriceLevels()

            support1Text.text =
                "S1   ${formatPrice(fiveMinute.s1)}"

            support2Text.text =
                "S2   ${formatPrice(fiveMinute.s2)}"

            resistance1Text.text =
                "R1   ${formatPrice(fiveMinute.r1)}"

            resistance2Text.text =
                "R2   ${formatPrice(fiveMinute.r2)}"

            fun formatInterval(
                label: String,
                levels: PriceLevels
            ): String {
                return "$label  S1 ${formatPrice(levels.s1)}  " +
                    "S2 ${formatPrice(levels.s2)}  " +
                    "R1 ${formatPrice(levels.r1)}  " +
                    "R2 ${formatPrice(levels.r2)}"
            }

            additionalLevelsText.text =
                formatInterval(
                    "15м",
                    results["15m"] ?: PriceLevels()
                ) + "\n" +
                formatInterval(
                    "1ч",
                    results["1h"] ?: PriceLevels()
                )

            chartView.setLevels(
                fiveMinute.s1,
                fiveMinute.s2,
                fiveMinute.r1,
                fiveMinute.r2
            )
        }
    }

    // BINANCE WEBSOCKET

    private fun connectToBinance() {
        if (destroyed) return

        socket?.cancel()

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
                            statusView.text =
                                "Подключено к Binance • Онлайн"
                        }
                    }
                }

                override fun onMessage(
                    webSocket: WebSocket,
                    text: String
                ) {
                    try {
                        val data = JSONObject(text)

                        currentPrice = data.getDouble("c")
                        currentPercent = data.getDouble("P")

                        handler.post {
                            if (!destroyed) {
                                updatePriceViews()
                                updateLiveCandle()
                            }
                        }
                    } catch (_: Exception) {
                    }
                }

                override fun onFailure(
                    webSocket: WebSocket,
                    t: Throwable,
                    response: Response?
                ) {
                    scheduleReconnect()
                }

                override fun onClosed(
                    webSocket: WebSocket,
                    code: Int,
                    reason: String
                ) {
                    scheduleReconnect()
                }
            }
        )
    }

    private fun scheduleReconnect() {
        handler.post {
            if (!destroyed) {
                statusView.text =
                    "Связь потеряна. Переподключение..."

                handler.removeCallbacks(reconnectTask)
                handler.postDelayed(reconnectTask, 5_000)
            }
        }
    }

    private fun updatePriceViews() {
        if (!::priceView.isInitialized) return

        priceView.text =
            String.format(Locale.US, "$%,.2f", currentPrice)

        val candleDirection = candles.lastOrNull()?.let {
            currentPrice >= it.open
        } ?: (currentPercent >= 0.0)

        priceView.setTextColor(
            if (candleDirection) {
                Color.rgb(0, 220, 130)
            } else {
                Color.rgb(255, 65, 75)
            }
        )

        changeView.text = String.format(
            Locale.US,
            "%+.2f%% за 24 часа",
            currentPercent
        )
    }

    override fun onDestroy() {
        destroyed = true

        handler.removeCallbacks(reconnectTask)
        handler.removeCallbacks(chartRefreshTask)
        handler.removeCallbacks(liveCandleTask)
        handler.removeCallbacks(supportRefreshTask)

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

// МОДЕЛЬ СВЕЧИ

private data class Candle(
    val time: Long,
    val open: Double,
    val high: Double,
    val low: Double,
    val close: Double,
    val volume: Double
)

// МОДЕЛЬ УРОВНЕЙ

private data class PriceLevels(
    val s1: Double? = null,
    val s2: Double? = null,
    val r1: Double? = null,
    val r2: Double? = null
)

// ГРАФИК

private class CandleChartView(
    context: android.content.Context
) : View(context) {

    private val density = resources.displayMetrics.density

    private fun dp(value: Float): Float = value * density

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(45, 45, 45)
        strokeWidth = dp(1f)
        style = Paint.Style.STROKE
    }

    private val greenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(0, 220, 130)
        strokeWidth = dp(1.5f)
        style = Paint.Style.STROKE
    }

    private val redPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(255, 65, 75)
        strokeWidth = dp(1.5f)
        style = Paint.Style.STROKE
    }

    private val volumeGreenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(0, 145, 90)
        style = Paint.Style.FILL
    }

    private val volumeRedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(150, 40, 50)
        style = Paint.Style.FILL
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = dp(10f)
    }

    private val priceLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        textSize = dp(10f)
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }

    private val priceLabelBackgroundPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }

    private val levelLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = dp(1.2f)
        style = Paint.Style.STROKE
    }

    private val levelMarkerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val levelPricePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = dp(9f)
        textAlign = Paint.Align.RIGHT
        typeface = Typeface.DEFAULT_BOLD
    }

    private var values: List<Candle> = emptyList()

    private var support1: Double? = null
    private var support2: Double? = null
    private var resistance1: Double? = null
    private var resistance2: Double? = null

    private var visibleCount = 480
    private var offsetFromLatest = 0f

    fun setLevels(
        s1: Double?,
        s2: Double?,
        r1: Double?,
        r2: Double?
    ) {
        support1 = s1
        support2 = s2
        resistance1 = r1
        resistance2 = r2
        invalidate()
    }

    fun setCandles(data: List<Candle>) {
        values = data.toList()

        offsetFromLatest = offsetFromLatest.coerceAtMost(
            (values.size - 1).coerceAtLeast(0).toFloat()
        )

        invalidate()
    }

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {

            override fun onScale(
                detector: ScaleGestureDetector
            ): Boolean {

                visibleCount = (
                    visibleCount / detector.scaleFactor
                ).toInt().coerceIn(20, 480)

                invalidate()
                return true
            }
        }
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {

            override fun onDown(e: MotionEvent): Boolean {
                return true
            }

            override fun onScroll(
                e1: MotionEvent?,
                e2: MotionEvent,
                distanceX: Float,
                distanceY: Float
            ): Boolean {

                val plotWidth = width.toFloat() - dp(100f)
                val candleStep =
                    plotWidth / visibleCount.coerceAtLeast(1)

                if (candleStep > 0f) {
                    offsetFromLatest += distanceX / candleStep
                }

                offsetFromLatest = offsetFromLatest.coerceIn(
                    0f,
                    (values.size - 1).coerceAtLeast(0).toFloat()
                )

                invalidate()
                return true
            }
        }
    )

    override fun onTouchEvent(event: MotionEvent): Boolean {
        parent?.requestDisallowInterceptTouchEvent(true)

        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)

        if (
            event.action == MotionEvent.ACTION_UP ||
            event.action == MotionEvent.ACTION_CANCEL
        ) {
            performClick()
        }

        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        canvas.drawColor(Color.BLACK)

        val left = dp(12f)
        val top = dp(10f)
        val right = width - dp(82f)
        val bottom = height - dp(8f)

        if (right <= left || bottom <= top) return

        if (values.isEmpty()) {
            canvas.drawText(
                "Загрузка свечей Binance...",
                left + dp(10f),
                height / 2f,
                textPaint
            )
            return
        }

        val endIndex = (
            values.size - offsetFromLatest.toInt()
        ).coerceIn(1, values.size)

        val startIndex = (
            endIndex - visibleCount
        ).coerceAtLeast(0)

        val shown = values.subList(startIndex, endIndex)

        if (shown.isEmpty()) return

        val volumeHeight = dp(42f)
        val volumeTop = bottom - volumeHeight
        val priceBottom = volumeTop - dp(9f)

        if (priceBottom <= top) return

        val minPrice = shown.minOf { it.low }
        val maxPrice = shown.maxOf { it.high }
        val spread = (maxPrice - minPrice).coerceAtLeast(1.0)

        val candleWidth = (
            (right - left) / shown.size * 0.62f
        ).coerceAtLeast(dp(2f))

        fun y(price: Double): Float {
            return priceBottom -
                ((price - minPrice) / spread).toFloat() *
                (priceBottom - top)
        }

        // СЕТКА

        for (i in 0..4) {
            val gridY = top +
                (priceBottom - top) * i / 4f

            canvas.drawLine(
                left,
                gridY,
                right,
                gridY,
                gridPaint
            )
        }

        canvas.drawLine(
            left,
            volumeTop,
            right,
            volumeTop,
            gridPaint
        )

        // ОБЪЁМЫ

        val maxVolume = shown.maxOfOrNull { it.volume }
            ?.coerceAtLeast(0.000001)
            ?: 1.0

        shown.forEachIndexed { index, candle ->

            val x = left +
                (index + 0.5f) *
                (right - left) / shown.size

            val barHeight = (
                candle.volume / maxVolume
            ).toFloat() * (volumeHeight - dp(5f))

            val paint = if (candle.close >= candle.open) {
                volumeGreenPaint
            } else {
                volumeRedPaint
            }

            canvas.drawRect(
                x - candleWidth / 2f,
                bottom - barHeight,
                x + candleWidth / 2f,
                bottom,
                paint
            )
        }

        // ЛИНИИ УРОВНЕЙ

        fun drawLevel(
            value: Double?,
            color: Int
        ) {
            if (
                value == null ||
                value < minPrice ||
                value > maxPrice
            ) return

            val levelY = y(value)

            levelLinePaint.color = color
            levelMarkerPaint.color = color
            levelPricePaint.color = color

            canvas.drawLine(
                left + dp(9f),
                levelY,
                right,
                levelY,
                levelLinePaint
            )

            val markerSize = dp(6f)

            canvas.drawRect(
                left,
                levelY - markerSize / 2f,
                left + markerSize,
                levelY + markerSize / 2f,
                levelMarkerPaint
            )

            val label = String.format(
                Locale.US,
                "%,.2f",
                value
            )

            val labelY = (
                levelY - dp(3f)
            ).coerceIn(
                top + levelPricePaint.textSize,
                priceBottom - dp(2f)
            )

            canvas.drawText(
                label,
                width - dp(5f),
                labelY,
                levelPricePaint
            )
        }

        drawLevel(
            support1,
            Color.rgb(0, 220, 130)
        )

        drawLevel(
            support2,
            Color.rgb(0, 115, 70)
        )

        drawLevel(
            resistance1,
            Color.rgb(255, 65, 75)
        )

        drawLevel(
            resistance2,
            Color.rgb(165, 40, 55)
        )

        // СВЕЧИ

        shown.forEachIndexed { index, candle ->

            val x = left +
                (index + 0.5f) *
                (right - left) / shown.size

            val paint = if (candle.close >= candle.open) {
                greenPaint
            } else {
                redPaint
            }

            canvas.drawLine(
                x,
                y(candle.high),
                x,
                y(candle.low),
                paint
            )

            val openY = y(candle.open)
            val closeY = y(candle.close)

            val rectTop = min(openY, closeY)
            val rectBottom = max(openY, closeY)
                .coerceAtLeast(rectTop + dp(2f))

            val fill = Paint(paint).apply {
                style = Paint.Style.FILL
            }

            canvas.drawRect(
                x - candleWidth / 2f,
                rectTop,
                x + candleWidth / 2f,
                rectBottom,
                fill
            )
        }

        // ЦЕНА НАД ВЫСОКОЙ ЗЕЛЁНОЙ СВЕЧОЙ
        // И ПОД САМОЙ НИЗКОЙ КРАСНОЙ

        val highestGreenIndex = shown.indices
            .filter {
                shown[it].close >= shown[it].open
            }
            .maxByOrNull {
                shown[it].high
            }

        val lowestRedIndex = shown.indices
            .filter {
                shown[it].close < shown[it].open
            }
            .minByOrNull {
                shown[it].low
            }

        fun drawPriceLabel(
            index: Int,
            price: Double,
            above: Boolean
        ) {
            val x = left +
                (index + 0.5f) *
                (right - left) / shown.size

            val label = String.format(
                Locale.US,
                "%.2f",
                price
            )

            val textWidth = priceLabelPaint.measureText(label)
            val horizontalPadding = dp(5f)
            val verticalPadding = dp(3f)
            val textHeight = priceLabelPaint.textSize
            val halfWidth = textWidth / 2f + horizontalPadding

            if (right - left < halfWidth * 2f) return

            val labelX = x.coerceIn(
                left + halfWidth,
                right - halfWidth
            )

            val centerY = if (above) {
                (y(price) - textHeight * 0.75f - verticalPadding)
                    .coerceAtLeast(
                        top + textHeight + verticalPadding * 2f
                    )
            } else {
                (y(price) + textHeight * 1.5f + verticalPadding)
                    .coerceAtMost(priceBottom - verticalPadding)
            }

            val rect = RectF(
                labelX - halfWidth,
                centerY - textHeight - verticalPadding,
                labelX + halfWidth,
                centerY + verticalPadding
            )

            canvas.drawRoundRect(
                rect,
                dp(4f),
                dp(4f),
                priceLabelBackgroundPaint
            )

            canvas.drawText(
                label,
                rect.centerX(),
                rect.bottom - verticalPadding,
                priceLabelPaint
            )
        }

        highestGreenIndex?.let { index ->
            drawPriceLabel(
                index,
                shown[index].high,
                true
            )
        }

        lowestRedIndex?.let { index ->
            drawPriceLabel(
                index,
                shown[index].low,
                false
            )
        }
    }
}
