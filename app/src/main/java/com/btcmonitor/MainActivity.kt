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
                dp(260)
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

    private fun updateLiveCandle() {
        if (currentPrice <= 0.0 || candles.isEmpty()) return

        val price = currentPrice
        val bucket =
            (System.currentTimeMillis() / 180_000L) * 180_000L

        val last = candles.last()

        when {
            last.time == bucket -> {
                candles[candles.lastIndex] = Candle(
                    last.time,
                    last.open,
                    maxOf(last.high, price),
                    minOf(last.low, price),
                    price
                )
            }

            last.time < bucket -> {
                candles.add(
                    Candle(bucket, price, price, price, price)
                )
            }

            else -> return
        }

        while (candles.size > 480) {
            candles.removeAt(0)
        }

        chartView.setCandles(candles.toList())
    }

    // Загрузка уровней отдельно для каждого таймфрейма Binance.

    private fun fetchSupportResistance() {
        val intervals = listOf("5m", "15m", "1h")
        val results = mutableMapOf<String, String>()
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
                        results[interval] = "Ошибка загрузки"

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
                                    results[interval] = "Нет данных"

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
                                        row.getLong(0),
                                        row.getString(1).toDouble(),
                                        row.getString(2).toDouble(),
                                        row.getString(3).toDouble(),
                                        row.getString(4).toDouble()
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
                                results[interval] = "Ошибка данных"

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

    // Поиск локальных минимумов и максимумов,
    // затем выбор ближайших уровней к текущей цене.

    private fun calculateLevels(data: List<Candle>): String {
        if (data.size < 10) return "Недостаточно данных"

        val price = currentPrice.takeIf { it > 0.0 }
            ?: data.last().close

        val lows = mutableListOf<Double>()
        val highs = mutableListOf<Double>()

        for (i in 2 until data.size - 2) {
            val c = data[i]

            if (
                c.low < data[i - 1].low &&
                c.low < data[i - 2].low &&
                c.low <= data[i + 1].low &&
                c.low <= data[i + 2].low
            ) {
                lows.add(c.low)
            }

            if (
                c.high > data[i - 1].high &&
                c.high > data[i - 2].high &&
                c.high >= data[i + 1].high &&
                c.high >= data[i + 2].high
            ) {
                highs.add(c.high)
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

        fun fmt(value: Double?): String {
            return value?.let {
                String.format(Locale.US, "%,.2f", it)
            } ?: "—"
        }

        val supports = nearest(lows, true)
        val resistances = nearest(highs, false)

        return "S1 ${fmt(supports.getOrNull(0))}  " +
            "S2 ${fmt(supports.getOrNull(1))}  |  " +
            "R1 ${fmt(resistances.getOrNull(0))}  " +
            "R2 ${fmt(resistances.getOrNull(1))}"
    }

    private fun showSupportResistance(
        results: Map<String, String>
    ) {
        handler.post {
            if (destroyed || !::levelsView.isInitialized) {
                return@post
            }

            val display = SpannableStringBuilder()

            fun appendColored(
                value: String,
                color: Int
            ) {
                val start = display.length
                display.append(value)
                val end = display.length

                display.setSpan(
                    ForegroundColorSpan(color),
                    start,
                    end,
                    SpannableStringBuilder.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }

            val green = Color.rgb(0, 220, 130)
            val red = Color.rgb(255, 75, 85)

            appendColored(
                "BINANCE — SUPPORT / RESISTANCE",
                Color.WHITE
            )

            fun appendInterval(
                label: String,
                interval: String
            ) {
                val raw = results[interval] ?: "—"
                val parts = raw.split("|", limit = 2)

                val support = parts.getOrNull(0)?.trim() ?: "—"
                val resistance = parts.getOrNull(1)?.trim() ?: "R1 — R2 —"

                display.append("\n")
                appendColored("$label:  ", Color.WHITE)
                appendColored(support, green)

                display.append("\n")
                appendColored("     ", Color.WHITE)
                appendColored(resistance, red)
            }

            appendInterval("5м", "5m")
            appendInterval("15м", "15m")
            appendInterval("1ч", "1h")

            levelsView.text = display

            val fiveMinute = results["5m"] ?: ""

            fun extractLevel(name: String): Double? {
                val match = Regex(
                    name + "\\s+([0-9,]+\\.?[0-9]*)"
                ).find(fiveMinute) ?: return null

                return match.groupValues[1]
                    .replace(",", "")
                    .toDoubleOrNull()
            }

            chartView.setLevels(
                extractLevel("S1"),
                extractLevel("S2"),
                extractLevel("R1"),
                extractLevel("R2")
            )
        }
    }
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
                            if (!destroyed) updatePriceViews()
                        }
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
        priceView.text =
            String.format(Locale.US, "$%,.2f", currentPrice)

        val candleDirection = candles.lastOrNull()?.let {
            currentPrice >= it.open
        } ?: (currentPercent >= 0.0)

        priceView.setTextColor(
            if (candleDirection) Color.rgb(0, 220, 130)
            else Color.rgb(255, 75, 85)
        )

        changeView.text =
            String.format(
                Locale.US,
                "%+.2f%% за 24 часа",
                currentPercent
            )

        changeView.setTextColor(
            if (currentPercent >= 0) Color.GREEN else Color.RED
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

private data class Candle(
    val time: Long,
    val open: Double,
    val high: Double,
    val low: Double,
    val close: Double
)

private class CandleChartView(
    context: android.content.Context
) : View(context) {

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(48, 65, 84)
        strokeWidth = 1f
        style = Paint.Style.STROKE
    }

    private val greenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(0, 210, 125)
        strokeWidth = 2f
        style = Paint.Style.STROKE
    }

    private val redPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(255, 65, 75)
        strokeWidth = 2f
        style = Paint.Style.STROKE
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 11f * resources.displayMetrics.scaledDensity
    }

    private val priceLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        textSize = 10f * resources.displayMetrics.scaledDensity
        textAlign = Paint.Align.CENTER
        typeface = android.graphics.Typeface.create(
            android.graphics.Typeface.DEFAULT,
            android.graphics.Typeface.BOLD
        )
    }

    private val priceLabelBackgroundPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }

    private val levelLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 1.8f
        style = Paint.Style.STROKE
    }

    private val levelTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 10f * resources.displayMetrics.scaledDensity
        typeface = android.graphics.Typeface.DEFAULT_BOLD
    }

    private var values: List<Candle> = emptyList()

    private var support1: Double? = null
    private var support2: Double? = null
    private var resistance1: Double? = null
    private var resistance2: Double? = null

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

    private var visibleCount = 480
    private var offsetFromLatest = 0f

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

                val candleStep =
                    width.toFloat() / visibleCount.coerceAtLeast(1)

                if (candleStep > 0f) {
                    offsetFromLatest += distanceX / candleStep
                }

                invalidate()
                return true
            }
        }
    )

    fun setCandles(data: List<Candle>) {
        values = data.toList()

        offsetFromLatest = offsetFromLatest.coerceAtMost(
            (values.size - 1).coerceAtLeast(0).toFloat()
        )

        invalidate()
    }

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

        canvas.drawColor(Color.rgb(8, 15, 25))

        val left = 12f
        val top = 12f
        val right = width - 12f
        val bottom = height - 28f

        if (right <= left || bottom <= top) return

        for (i in 0..4) {
            val y = top + (bottom - top) * i / 4f
            canvas.drawLine(left, y, right, y, gridPaint)
        }

        if (values.isEmpty()) {
            canvas.drawText(
                "Загрузка свечей Binance...",
                left + 12f,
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

        val minPrice = shown.minOf { it.low }
        val maxPrice = shown.maxOf { it.high }
        val spread = (maxPrice - minPrice).coerceAtLeast(1.0)

        val candleWidth =
            ((right - left) / shown.size * 0.62f).coerceAtLeast(2f)

        fun y(price: Double): Float {
            return bottom -
                ((price - minPrice) / spread).toFloat() *
                (bottom - top)
        }

        fun drawLevel(
            value: Double?,
            lineColor: Int,
            label: String,
            labelColor: Int,
            above: Boolean
        ) {
            if (
                value == null ||
                value < minPrice ||
                value > maxPrice
            ) return

            val levelY = y(value)
            levelLinePaint.color = lineColor

            canvas.drawLine(
                left,
                levelY,
                right,
                levelY,
                levelLinePaint
            )

            val labelY = if (above) {
                (levelY - 7f).coerceAtLeast(top + levelTextPaint.textSize)
            } else {
                (levelY + levelTextPaint.textSize + 7f)
                    .coerceAtMost(bottom - 3f)
            }

            levelTextPaint.color = labelColor
            canvas.drawText(
                label,
                left + 5f,
                labelY,
                levelTextPaint
            )

            textPaint.color = Color.WHITE
            textPaint.textSize = levelTextPaint.textSize
            canvas.drawText(
                String.format(Locale.US, "%.2f", value),
                left + 31f,
                labelY,
                textPaint
            )
        }

        val darkGreen = Color.rgb(0, 100, 48)
        val darkMaroon = Color.rgb(105, 20, 38)
        val supportLabelGreen = Color.rgb(0, 220, 130)
        val resistanceLabelRed = Color.rgb(255, 75, 85)

        drawLevel(support1, darkGreen, "S1", supportLabelGreen, true)
        drawLevel(support2, darkMaroon, "S2", supportLabelGreen, false)
        drawLevel(resistance2, darkMaroon, "R2", resistanceLabelRed, true)
        drawLevel(resistance1, darkGreen, "R1", resistanceLabelRed, false)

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

            val rectTop = minOf(openY, closeY)
            val rectBottom = maxOf(openY, closeY)
                .coerceAtLeast(rectTop + 2f)

            val fill = Paint(paint).apply {
                style = Paint.Style.FILL
            }

            canvas.drawRect(
                x - candleWidth / 2,
                rectTop,
                x + candleWidth / 2,
                rectBottom,
                fill
            )
        }

        val highestGreenIndex = shown.indices
            .filter { shown[it].close >= shown[it].open }
            .maxByOrNull { shown[it].high }

        val lowestRedIndex = shown.indices
            .filter { shown[it].close < shown[it].open }
            .minByOrNull { shown[it].low }

        fun drawPriceLabel(
            index: Int,
            price: Double,
            above: Boolean
        ) {
            val x = left +
                (index + 0.5f) *
                (right - left) / shown.size

            val label = String.format(Locale.US, "%.2f", price)
            val textWidth = priceLabelPaint.measureText(label)
            val horizontalPadding = 5f
            val verticalPadding = 3f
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
                    .coerceAtMost(bottom - verticalPadding)
            }

            val rect = android.graphics.RectF(
                labelX - halfWidth,
                centerY - textHeight - verticalPadding,
                labelX + halfWidth,
                centerY + verticalPadding
            )

            canvas.drawRoundRect(
                rect,
                4f,
                4f,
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
            drawPriceLabel(index, shown[index].high, true)
        }

        lowestRedIndex?.let { index ->
            drawPriceLabel(index, shown[index].low, false)
        }

        // Подпись таймфрейма убрана для увеличения графика.
    }
}
