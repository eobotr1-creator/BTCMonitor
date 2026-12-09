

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
import kotlin.math.max
import kotlin.math.min

class MainActivity : Activity() {

    private lateinit var priceView: TextView
    private lateinit var changeView: TextView
    private lateinit var statusView: TextView
    private lateinit var chartView: CandleChartView
    private lateinit var levelsView: TextView
    private lateinit var settingsPanel: LinearLayout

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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val dark = Color.rgb(8, 15, 25)
        val panelColor = Color.rgb(18, 30, 45)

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
            setPadding(dp(16), dp(12), dp(16), dp(22))
            setBackgroundColor(dark)
        }

        // Верхняя строка BTC/USDT и настройки.

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val bitcoinIcon = TextView(this).apply {
            text = "₿"
            textSize = 34f
            setTextColor(Color.rgb(247, 147, 26))
            gravity = Gravity.CENTER
        }

        val title = TextView(this).apply {
            text = "BTC/USDT"
            textSize = 23f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), 0, 0, 0)
        }

        val gear = TextView(this).apply {
            text = "⚙"
            textSize = 29f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(4), dp(4), dp(4))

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
            LinearLayout.LayoutParams(dp(42), dp(48))
        )

        header.addView(
            title,
            LinearLayout.LayoutParams(0, dp(48), 1f)
        )

        header.addView(
            gear,
            LinearLayout.LayoutParams(dp(48), dp(48))
        )

        // Текущая цена.

        priceView = TextView(this).apply {
            text = "Загрузка курса..."
            textSize = 42f
            setTextColor(Color.rgb(255, 190, 50))
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(3))
        }

        changeView = TextView(this).apply {
            textSize = 18f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, dp(2), 0, dp(4))
        }

        statusView = TextView(this).apply {
            text = "Подключение к Binance..."
            textSize = 13f
            setTextColor(Color.LTGRAY)
            gravity = Gravity.CENTER
            setPadding(0, dp(5), 0, dp(9))
        }

        // Панель настроек уведомлений.

        settingsPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setBackgroundColor(panelColor)
            visibility = View.GONE
        }

        val notificationTitle = TextView(this).apply {
            text = "НАСТРОЙКИ УВЕДОМЛЕНИЙ"
            textSize = 16f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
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

        // График со свечами и объёмом.

        chartView = CandleChartView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(290)
            )
        }

        // Нижняя таблица уровней.

        levelsView = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(dp(2), dp(10), dp(2), dp(8))
            text = "BINANCE — SUPPORT / RESISTANCE\n" +
                "5м       S1 —          S2 —          R1 —          R2 —\n" +
                "15м      S1 —          S2 —          R1 —          R2 —\n" +
                "1ч       S1 —          S2 —          R1 —          R2 —"
        }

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

        val originalLeft = dp(16)
        val originalTop = dp(12)
        val originalRight = dp(16)
        val originalBottom = dp(22)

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
                    // Остаётся менее точное расписание.
                }
            }
        }
    }

    // Загрузка текущей цены и изменения за 24 часа.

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

    // Загрузка 480 трёхминутных свечей — примерно 24 часа.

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
                // Сохраняем последние загруженные свечи.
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
                        // Не заменяем график некорректными данными.
                    }
                }
            }
        })
    }

    // Обновление текущей свечи по последней цене.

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

    // Загрузка уровней Binance для 5м, 15м и 1ч.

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

    // Поиск локальных минимумов и максимумов.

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

    // Отображение всех трёх таймфреймов.
    // Уровни 5м дополнительно передаются на график.

    private fun showSupportResistance(
        results: Map<String, PriceLevels>
    ) {
        handler.post {
            if (destroyed || !::levelsView.isInitialized) {
                return@post
            }

            val green = Color.rgb(0, 220, 130)
            val red = Color.rgb(255, 75, 85)
            val white = Color.WHITE
            val display = SpannableStringBuilder()

            fun append(
                text: String,
                color: Int
            ) {
                val start = display.length
                display.append(text)
                val end = display.length

                display.setSpan(
                    ForegroundColorSpan(color),
                    start,
                    end,
                    SpannableStringBuilder.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }

            append(
                "BINANCE — SUPPORT / RESISTANCE\n",
                white
            )

            fun addInterval(
                label: String,
                interval: String
            ) {
                val levels = results[interval] ?: PriceLevels()

                append("$label   ", white)

                append("S1 ${formatPrice(levels.s1)}   ", green)
                append("S2 ${formatPrice(levels.s2)}   ", green)
                append("R1 ${formatPrice(levels.r1)}   ", red)
                append("R2 ${formatPrice(levels.r2)}", red)

                if (interval != "1h") {
                    display.append("\n")
                }
            }

            addInterval("5м", "5m")
            addInterval("15м", "15m")
            addInterval("1ч", "1h")

            levelsView.text = display

            val fiveMinute = results["5m"] ?: PriceLevels()

            chartView.setLevels(
                fiveMinute.s1,
                fiveMinute.s2,
                fiveMinute.r1,
                fiveMinute.r2
            )
        }
    }

    // Подключение к потоку Binance WebSocket.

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
                        // Игнорируем некорректные сообщения.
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
                Color.rgb(255, 75, 85)
            }
        )

        changeView.text = String.format(
            Locale.US,
            "%+.2f%% за 24 часа",
            currentPercent
        )

        changeView.setTextColor(
            if (currentPercent >= 0) {
                Color.rgb(0, 220, 130)
            } else {
                Color.rgb(255, 75, 85)
            }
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

// Модель свечи Binance.

private data class Candle(
    val time: Long,
    val open: Double,
    val high: Double,
    val low: Double,
    val close: Double,
    val volume: Double
)

// Модель уровней поддержки и сопротивления.

private data class PriceLevels(
    val s1: Double? = null,
    val s2: Double? = null,
    val r1: Double? = null,
    val r2: Double? = null
)

// Кастомный график свечей, объёма и уровней.

private class CandleChartView(
    context: android.content.Context
) : View(context) {

    private val density = resources.displayMetrics.density

    private fun dp(value: Float): Float = value * density

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(48, 65, 84)
        strokeWidth = dp(1f)
        style = Paint.Style.STROKE
    }

    private val greenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(0, 210, 125)
        strokeWidth = dp(1.5f)
        style = Paint.Style.STROKE
    }

    private val redPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(255, 65, 75)
        strokeWidth = dp(1.5f)
        style = Paint.Style.STROKE
    }

    private val volumeGreenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(0, 150, 95)
        style = Paint.Style.FILL
    }

    private val volumeRedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(160, 45, 55)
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

        canvas.drawColor(Color.rgb(8, 15, 25))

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

        // Область цены и область объёма.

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

        // Горизонтальная сетка.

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

        // Разделитель области объёма.

        canvas.drawLine(
            left,
            volumeTop,
            right,
            volumeTop,
            gridPaint
        )

        // Максимальный объём для масштабирования столбиков.

        val maxVolume = shown.maxOfOrNull { it.volume }
            ?.coerceAtLeast(0.000001)
            ?: 1.0

        // Рисование объёмных столбиков.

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

        // Уровни поддержки и сопротивления.
        // Слева — квадратный маркер, справа — цена.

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

        val supportGreen = Color.rgb(0, 190, 110)
        val supportDarkGreen = Color.rgb(0, 115, 70)
        val resistanceRed = Color.rgb(255, 75, 85)
        val resistanceDarkRed = Color.rgb(165, 40, 55)

        drawLevel(support1, supportGreen)
        drawLevel(support2, supportDarkGreen)
        drawLevel(resistance1, resistanceRed)
        drawLevel(resistance2, resistanceDarkRed)

        // Свечи.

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

        // Цена над самой высокой зелёной свечой
        // и под самой низкой красной свечой.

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
