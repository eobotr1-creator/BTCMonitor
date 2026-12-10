
package com.btcmonitor

import android.app.Activity
import android.app.AlarmManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.GestureDetector
import android.view.View
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import okhttp3.*
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class MainActivity : Activity() {

    private lateinit var priceView: TextView
    private lateinit var settingsPanel: LinearLayout
    private lateinit var chartView: CandleChartView

    private lateinit var s1View: TextView
    private lateinit var s2View: TextView
    private lateinit var r1View: TextView
    private lateinit var r2View: TextView

    private val handler = Handler(Looper.getMainLooper())

    @Volatile
    private var currentPrice = 0.0

    @Volatile
    private var currentPercent = 0.0

    private var socket: WebSocket? = null
    private var destroyed = false

    private val candles = mutableListOf<Candle>()

    private val green = Color.rgb(0, 235, 90)
    private val red = Color.rgb(255, 35, 45)
    private val orange = Color.rgb(255, 153, 0)
    private val black = Color.BLACK
    private val white = Color.WHITE

    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val preferences by lazy {
        getSharedPreferences("btc_settings", MODE_PRIVATE)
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

    private fun setLevelText(
        view: TextView,
        name: String,
        value: Double?,
        labelColor: Int
    ) {
        val label = "$name   "
        val price = formatPrice(value)
        val fullText = label + price
        val styled = SpannableString(fullText)

        styled.setSpan(
            ForegroundColorSpan(labelColor),
            0,
            label.length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )

        styled.setSpan(
            ForegroundColorSpan(white),
            label.length,
            fullText.length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )

        view.text = styled
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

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

        // ГЛАВНЫЙ ЭКРАН

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(black)
            setPadding(dp(9), dp(5), dp(9), dp(5))
        }

        // ШАПКА

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val bitcoinIcon = TextView(this).apply {
            text = "₿"
            textSize = 59f
            setTextColor(white)
            gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT_BOLD
            setBackground(
                android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(orange)
                }
            )
        }

        val titleColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, 0, 0)
        }

        val title = TextView(this).apply {
            text = "BTC/USDT"
            textSize = 25f
            setTextColor(white)
            typeface = Typeface.DEFAULT_BOLD
        }

        priceView = TextView(this).apply {
            text = "Загрузка..."
            textSize = 32f
            setTextColor(green)
            typeface = Typeface.DEFAULT_BOLD
            setSingleLine(true)
        }

        titleColumn.addView(title)
        titleColumn.addView(priceView)

        val gear = TextView(this).apply {
            text = "⚙"
            textSize = 30f
            setTextColor(white)
            gravity = Gravity.CENTER
            setOnClickListener {
                settingsPanel.visibility =
                    if (settingsPanel.visibility == View.VISIBLE)
                        View.GONE
                    else
                        View.VISIBLE
            }
        }

        header.addView(
            bitcoinIcon,
            LinearLayout.LayoutParams(dp(78), dp(78))
        )

        header.addView(
            titleColumn,
            LinearLayout.LayoutParams(0, dp(84), 1f)
        )

        header.addView(
            gear,
            LinearLayout.LayoutParams(dp(42), dp(78))
        )

        // НАСТРОЙКИ УВЕДОМЛЕНИЙ

        settingsPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setBackgroundColor(Color.rgb(18, 18, 18))
            visibility = View.GONE
        }

        settingsPanel.addView(
            makeText(
                "НАСТРОЙКИ УВЕДОМЛЕНИЙ",
                15f,
                white,
                true
            )
        )

        listOf(5, 15, 30, 60).forEach { minutes ->

            val toggle = Switch(this).apply {
                text = "Уведомления каждые $minutes минут"
                textSize = 14f
                setTextColor(white)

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
            setTextColor(white)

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

        chartView = CandleChartView(this)

        // НИЖНЯЯ ТАБЛИЦА УРОВНЕЙ

        val levelsPanel = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(black)
            setPadding(dp(3), dp(2), dp(3), dp(2))
        }

        val leftLevels = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }

        val rightLevels = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }

        fun levelRow(
            name: String,
            color: Int,
            initial: String
        ): TextView {
            return TextView(this).apply {
                text = "$name   $initial"
                textSize = 16.5f
                setTextColor(color)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER_VERTICAL
                setSingleLine(true)
                setPadding(dp(5), 0, dp(2), 0)
            }
        }

        s1View = levelRow("S1", green, "—")
        s2View = levelRow("S2", green, "—")
        r1View = levelRow("R1", red, "—")
        r2View = levelRow("R2", red, "—")

        leftLevels.addView(
            s1View,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(36)
            )
        )

        leftLevels.addView(
            s2View,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(36)
            )
        )

        rightLevels.addView(
            r1View,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(36)
            )
        )

        rightLevels.addView(
            r2View,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(36)
            )
        )

        val separator = View(this).apply {
            setBackgroundColor(Color.rgb(130, 130, 145))
        }

        levelsPanel.addView(
            leftLevels,
            LinearLayout.LayoutParams(0, dp(74), 1f)
        )

        levelsPanel.addView(
            separator,
            LinearLayout.LayoutParams(dp(1), dp(72))
        )

        levelsPanel.addView(
            rightLevels,
            LinearLayout.LayoutParams(0, dp(74), 1f)
        )

        // РАСПОЛОЖЕНИЕ ЭЛЕМЕНТОВ

        root.addView(
            header,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(88)
            )
        )

        root.addView(
            settingsPanel,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        // ГРАФИК УМЕНЬШЕН ПО ВЫСОТЕ НА 20%

        root.addView(
            chartView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                0.8f
            )
        )

        // ТАБЛИЦА СРАЗУ ПОД ГРАФИКОМ

        root.addView(
            levelsPanel,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(78)
            )
        )

        // ОСТАВШЕЕСЯ ПРОСТРАНСТВО ВНИЗУ

        root.addView(
            View(this),
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                0.2f
            )
        )

        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars()
            )

            view.setPadding(
                dp(9),
                bars.top + dp(5),
                dp(9),
                bars.bottom + dp(5)
            )

            insets
        }

        setContentView(root)

        if (
            Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(
                android.Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
                100
            )
        }

        scheduleEnabledNotifications()

        fetchLatestPrice()
        fetchCandles()
        fetchSupportResistance()
        connectToBinance()

        handler.postDelayed(chartRefreshTask, 60_000)
        handler.postDelayed(liveCandleTask, 2_000)
        handler.postDelayed(supportRefreshTask, 60_000)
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

    private val reconnectTask = Runnable {
        if (!destroyed) connectToBinance()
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
            val manager = getSystemService(ALARM_SERVICE) as AlarmManager

            if (!manager.canScheduleExactAlarms()) {
                try {
                    startActivity(
                        Intent(
                            Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM
                        ).apply {
                            data = Uri.parse("package:$packageName")
                        }
                    )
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

        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: java.io.IOException) {}

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    if (!it.isSuccessful) return

                    try {
                        val data = JSONObject(it.body?.string() ?: return)
                        currentPrice = data.getDouble("lastPrice")
                        currentPercent = data.getDouble("priceChangePercent")

                        handler.post {
                            if (!destroyed) updatePriceViews()
                        }
                    } catch (_: Exception) {
                    }
                }
            }
        })
    }

    // СВЕЧИ 15 МИНУТ

    private fun fetchCandles() {
        val request = Request.Builder()
            .url(
                "https://api.binance.com/api/v3/klines" +
                    "?symbol=BTCUSDT&interval=15m&limit=100"
            )
            .build()

        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: java.io.IOException) {}

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    if (!it.isSuccessful) return

                    try {
                        val array = JSONArray(it.body?.string() ?: return)
                        val loaded = mutableListOf<Candle>()

                        for (i in 0 until array.length()) {
                            val row = array.getJSONArray(i)

                            loaded.add(
                                Candle(
                                    row.getLong(0),
                                    row.getString(1).toDouble(),
                                    row.getString(2).toDouble(),
                                    row.getString(3).toDouble(),
                                    row.getString(4).toDouble(),
                                    row.getString(5).toDouble()
                                )
                            )
                        }

                        handler.post {
                            if (!destroyed && loaded.isNotEmpty()) {
                                candles.clear()
                                candles.addAll(loaded)
                                chartView.setCandles(candles.toList())
                                updateLiveCandle()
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

        val bucket =
            (System.currentTimeMillis() / 900_000L) * 900_000L

        val last = candles.last()
        val price = currentPrice

        when {
            last.time == bucket -> {
                candles[candles.lastIndex] = last.copy(
                    high = max(last.high, price),
                    low = min(last.low, price),
                    close = price
                )
            }

            last.time < bucket -> {
                candles.add(
                    Candle(
                        bucket,
                        price,
                        price,
                        price,
                        price,
                        0.0
                    )
                )
            }

            else -> return
        }

        while (candles.size > 100) {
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

            client.newCall(request).enqueue(object : Callback {
                override fun onFailure(call: Call, e: java.io.IOException) {
                    synchronized(lock) {
                        results[interval] = PriceLevels()
                        if (results.size == intervals.size) {
                            showSupportResistance(results.toMap())
                        }
                    }
                }

                override fun onResponse(call: Call, response: Response) {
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

                            val array = JSONArray(it.body?.string() ?: "")
                            val data = mutableListOf<Candle>()

                            for (i in 0 until array.length()) {
                                val row = array.getJSONArray(i)
                                data.add(
                                    Candle(
                                        row.getLong(0),
                                        row.getString(1).toDouble(),
                                        row.getString(2).toDouble(),
                                        row.getString(3).toDouble(),
                                        row.getString(4).toDouble(),
                                        row.getString(5).toDouble()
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
            ) lows.add(candle.low)

            if (
                candle.high > data[i - 1].high &&
                candle.high > data[i - 2].high &&
                candle.high >= data[i + 1].high &&
                candle.high >= data[i + 2].high
            ) highs.add(candle.high)
        }

        fun nearest(values: List<Double>, below: Boolean): List<Double> {
            val sorted = values
                .filter { if (below) it < price else it > price }
                .sortedBy { abs(it - price) }

            val result = mutableListOf<Double>()

            for (value in sorted) {
                if (result.none { abs(it - value) / value < 0.0015 }) {
                    result.add(value)
                }
                if (result.size == 2) break
            }

            return result
        }

        val supports = nearest(lows, true)
        val resistances = nearest(highs, false)

        return PriceLevels(
            supports.getOrNull(0),
            supports.getOrNull(1),
            resistances.getOrNull(0),
            resistances.getOrNull(1)
        )
    }

    private fun showSupportResistance(results: Map<String, PriceLevels>) {
        handler.post {
            if (destroyed || !::s1View.isInitialized) return@post

            val levels = results["5m"] ?: PriceLevels()

            setLevelText(s1View, "S1", levels.s1, green)
            setLevelText(s2View, "S2", levels.s2, green)
            setLevelText(r1View, "R1", levels.r1, red)
            setLevelText(r2View, "R2", levels.r2, red)

            chartView.setLevels(
                levels.s1,
                levels.s2,
                levels.r1,
                levels.r2
            )
        }
    }

    // WEBSOCKET BINANCE

    private fun connectToBinance() {
        if (destroyed) return

        socket?.cancel()

        val request = Request.Builder()
            .url("wss://stream.binance.com:9443/ws/btcusdt@ticker")
            .build()

        socket = client.newWebSocket(
            request,
            object : WebSocketListener() {

                override fun onOpen(webSocket: WebSocket, response: Response) {}

                override fun onMessage(webSocket: WebSocket, text: String) {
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
                handler.removeCallbacks(reconnectTask)
                handler.postDelayed(reconnectTask, 5_000)
            }
        }
    }

    private fun updatePriceViews() {
        if (!::priceView.isInitialized || currentPrice <= 0.0) return

        priceView.text = String.format(
            Locale.US,
            "%,.2f",
            currentPrice
        )

        val isGreen = candles.lastOrNull()?.let {
            currentPrice >= it.open
        } ?: (currentPercent >= 0.0)

        priceView.setTextColor(if (isGreen) green else red)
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

// МОДЕЛИ

private data class Candle(
    val time: Long,
    val open: Double,
    val high: Double,
    val low: Double,
    val close: Double,
    val volume: Double
)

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
    private fun dp(v: Float) = v * density

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(80, 80, 90)
        strokeWidth = dp(0.8f)
        style = Paint.Style.STROKE
    }

    // ОРАНЖЕВАЯ РАМКА КАК ЗНАЧОК BITCOIN

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(255, 153, 0)
        strokeWidth = dp(2.0f)
        style = Paint.Style.STROKE
    }

    private val greenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(0, 235, 90)
        strokeWidth = dp(1.4f)
        style = Paint.Style.STROKE
    }

    private val redPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(255, 40, 45)
        strokeWidth = dp(1.4f)
        style = Paint.Style.STROKE
    }

    private val greenFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(0, 235, 90)
        style = Paint.Style.FILL
    }

    private val redFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(255, 40, 45)
        style = Paint.Style.FILL
    }

    private val volumeGreen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(0, 220, 85)
        style = Paint.Style.FILL
    }

    private val volumeRed = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(230, 45, 45)
        style = Paint.Style.FILL
    }

    private val axisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = dp(13f)
        typeface = Typeface.DEFAULT
    }

    private val levelTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = dp(12f)
        typeface = Typeface.DEFAULT_BOLD
    }

    private val timePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = dp(12f)
        textAlign = Paint.Align.CENTER
    }

    private val tagPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    // РАЗМЕРЫ ШРИФТОВ НЕ ИЗМЕНЕНЫ

    private val tagTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = dp(12f)
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }

    private var values: List<Candle> = emptyList()

    private var support1: Double? = null
    private var support2: Double? = null
    private var resistance1: Double? = null
    private var resistance2: Double? = null

    private var visibleCount = 40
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
        offsetFromLatest = offsetFromLatest.coerceIn(
            0f,
            (values.size - 1).coerceAtLeast(0).toFloat()
        )
        invalidate()
    }

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                visibleCount = (
                    visibleCount / detector.scaleFactor
                ).toInt().coerceIn(15, 100)

                invalidate()
                return true
            }
        }
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {

            override fun onDown(e: MotionEvent): Boolean = true

            override fun onScroll(
                e1: MotionEvent?,
                e2: MotionEvent,
                distanceX: Float,
                distanceY: Float
            ): Boolean {
                val plotWidth = width - dp(88f)
                val step = plotWidth / visibleCount.coerceAtLeast(1)

                if (step > 0f) {
                    offsetFromLatest += distanceX / step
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

        val left = dp(5f)
        val top = dp(8f)
        val right = width - dp(78f)

        // ОБЛАСТЬ ГРАФИКА

        val bottom = height - dp(35f)

        if (right <= left || bottom <= top) return

        if (values.isEmpty()) {
            canvas.drawText(
                "Загрузка свечей Binance...",
                left + dp(10f),
                height / 2f,
                axisPaint
            )
            return
        }

        val endIndex = (
            values.size - offsetFromLatest.toInt()
        ).coerceIn(1, values.size)

        val startIndex = (endIndex - visibleCount).coerceAtLeast(0)
        val shown = values.subList(startIndex, endIndex)

        if (shown.isEmpty()) return

        val volumeHeight = dp(76f)
        val volumeTop = bottom - volumeHeight
        val priceBottom = volumeTop - dp(10f)

        val minPrice = shown.minOf { it.low }
        val maxPrice = shown.maxOf { it.high }
        val rawSpread = maxPrice - minPrice

        val spread = rawSpread.coerceAtLeast(1.0)
        val padding = spread * 0.09
        val chartMin = minPrice - padding
        val chartMax = maxPrice + padding
        val totalSpread = chartMax - chartMin

        fun y(price: Double): Float {
            return priceBottom -
                ((price - chartMin) / totalSpread).toFloat() *
                (priceBottom - top)
        }

        val plotWidth = right - left

        val candleWidth = (
            plotWidth / shown.size * 0.62f
        ).coerceAtLeast(dp(2f))

        // СЕТКА И ЦЕНЫ СПРАВА

        for (i in 0..4) {
            val gridY = top +
                (priceBottom - top) * i / 4f

            canvas.drawLine(left, gridY, right, gridY, gridPaint)

            val priceAtLine = chartMax -
                totalSpread * i / 4.0

            val axisText = String.format(
                Locale.US,
                "%,.0f",
                priceAtLine
            )

            canvas.drawText(
                axisText,
                right + dp(8f),
                gridY + dp(5f),
                axisPaint
            )
        }

        // ВСЕ ЧЕТЫРЕ СТОРОНЫ РАМКИ ОРАНЖЕВЫЕ

        canvas.drawLine(left, top, right, top, borderPaint)
        canvas.drawLine(left, top, left, bottom, borderPaint)
        canvas.drawLine(right, top, right, bottom, borderPaint)
        canvas.drawLine(left, bottom, right, bottom, borderPaint)

        // ОБЪЁМЫ

        canvas.drawLine(
            left,
            volumeTop,
            right,
            volumeTop,
            gridPaint
        )

        val maxVolume = shown.maxOfOrNull { it.volume }
            ?.coerceAtLeast(0.000001) ?: 1.0

        shown.forEachIndexed { index, candle ->
            val x = left + (index + 0.5f) * plotWidth / shown.size

            val barHeight = (
                candle.volume / maxVolume
            ).toFloat() * (volumeHeight - dp(5f))

            val paint = if (candle.close >= candle.open) {
                volumeGreen
            } else {
                volumeRed
            }

            canvas.drawRect(
                x - candleWidth / 2f,
                bottom - barHeight,
                x + candleWidth / 2f,
                bottom,
                paint
            )
        }

        // ЛИНИИ S1 / S2 / R1 / R2

        fun drawLevel(
            value: Double?,
            name: String,
            color: Int
        ) {
            if (
                value == null ||
                value < chartMin ||
                value > chartMax
            ) return

            val levelY = y(value)

            val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                this.color = color
                strokeWidth = dp(2.2f)
                style = Paint.Style.STROKE
            }

            canvas.drawLine(
                left,
                levelY,
                right,
                levelY,
                linePaint
            )

            // ЛЕВЫЕ ПРЯМОУГОЛЬНИКИ НЕМНОГО УМЕНЬШЕНЫ
            // ШРИФТ НЕ ИЗМЕНЁН

            val labelWidth = dp(31f)
            val labelHeight = dp(19f)

            tagPaint.color = color

            val labelRect = RectF(
                left + dp(5f),
                levelY - labelHeight / 2f,
                left + dp(5f) + labelWidth,
                levelY + labelHeight / 2f
            )

            canvas.drawRoundRect(
                labelRect,
                dp(4f),
                dp(4f),
                tagPaint
            )

            canvas.drawText(
                name,
                labelRect.centerX(),
                labelRect.centerY() + dp(4f),
                tagTextPaint
            )

            // ПРАВЫЕ ЦЕННИКИ НЕМНОГО УМЕНЬШЕНЫ
            // ШРИФТ НЕ ИЗМЕНЁН

            val priceText = String.format(
                Locale.US,
                "%,.2f",
                value
            )

            val tagWidth = dp(72f)
            val tagHeight = dp(19f)

            val priceRect = RectF(
                right + dp(3f),
                levelY - tagHeight / 2f,
                right + dp(3f) + tagWidth,
                levelY + tagHeight / 2f
            )

            canvas.drawRoundRect(
                priceRect,
                dp(4f),
                dp(4f),
                tagPaint
            )

            canvas.drawText(
                priceText,
                priceRect.centerX(),
                priceRect.centerY() + dp(4f),
                tagTextPaint
            )
        }

        // ЦВЕТА УРОВНЕЙ

        // S1 И S2 — БОРДОВЫЕ

        drawLevel(support1, "S1", Color.rgb(125, 15, 30))
        drawLevel(support2, "S2", Color.rgb(125, 15, 30))

        // R1 И R2 — ЗЕЛЁНЫЕ

        drawLevel(resistance1, "R1", Color.rgb(0, 105, 40))
        drawLevel(resistance2, "R2", Color.rgb(0, 105, 40))

        // СВЕЧИ

        shown.forEachIndexed { index, candle ->

            val x = left + (index + 0.5f) * plotWidth / shown.size

            val isGreen = candle.close >= candle.open

            val stroke = if (isGreen) greenPaint else redPaint
            val fill = if (isGreen) greenFill else redFill

            canvas.drawLine(
                x,
                y(candle.high),
                x,
                y(candle.low),
                stroke
            )

            val openY = y(candle.open)
            val closeY = y(candle.close)

            val rectTop = min(openY, closeY)
            val rectBottom = max(openY, closeY)
                .coerceAtLeast(rectTop + dp(2f))

            canvas.drawRect(
                x - candleWidth / 2f,
                rectTop,
                x + candleWidth / 2f,
                rectBottom,
                fill
            )
        }

        // ВРЕМЕННЫЕ МЕТКИ

        val formatter = SimpleDateFormat("HH:mm", Locale.US)

        for (i in 0..3) {
            val index = (i * (shown.size - 1) / 3)
                .coerceIn(0, shown.lastIndex)

            val candle = shown[index]
            val x = left + (index + 0.5f) * plotWidth / shown.size

            canvas.drawText(
                formatter.format(Date(candle.time)),
                x,
                bottom + dp(20f),
                timePaint
            )
        }
    }
}
