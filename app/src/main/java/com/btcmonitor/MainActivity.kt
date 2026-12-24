package com.btcmonitor

import android.app.Activity
import android.app.AlertDialog
import android.app.AlarmManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.GestureDetector
import android.view.View
import android.view.animation.AlphaAnimation
import android.view.animation.Animation
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import okhttp3.*
import android.text.Html
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min

class MainActivity : Activity() {

    private lateinit var priceView: TextView
    private lateinit var settingsPanel: LinearLayout
    private lateinit var actionPanel: LinearLayout
    private lateinit var chartView: CandleChartView
    private var confirmationLampView: TextView? = null
    private var confirmationLampMode = -1
    private var confirmationStatusText = "Ожидание закрытых часовых свечей"
    private var upsideConfirmation: UpsideConfirmation? = null
    private lateinit var coinIcon: TextView
    private lateinit var titleView: TextView
    private lateinit var selectedPairView: TextView
    private lateinit var s1View: TextView
    private lateinit var s2View: TextView
    private lateinit var s3View: TextView
    private lateinit var r1View: TextView
    private lateinit var r2View: TextView
    private lateinit var r3View: TextView
    private val strengthBars = mutableMapOf<String, ProgressBar>()
    private val strengthLabels = mutableMapOf<String, TextView>()

    private var activePanel = ""
    private var soundNameView: TextView? = null

    // Оригинальный LiquidityMapperFast работает в локальном WebView.
    private var liquidityWebView: WebView? = null
    // Отдельный WebView для таблицы FullSwing, которая появляется после выполнения JavaScript.
    private var fullSwingWebView: WebView? = null
    @Volatile private var liquidityPageReady = false
    @Volatile private var liquidityStarted = false
    private var liquidityErrorShown = false
    @Volatile private var liquidityFeedDiagnostics = "Ожидание данных стаканов"
    @Volatile private var liquidityVenueDiagnostics = "Статус бирж: ожидание"

    private val handler = Handler(Looper.getMainLooper())

    // All heavy parsing and market-structure confirmation run away from Android's UI thread.
    private val dataExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "BTCMonitor-data").apply { isDaemon = true }
    }
    // Book snapshots are state snapshots, so only the newest pending one needs processing.
    private val pendingLiquidityBook = AtomicReference<String?>(null)
    private val liquidityBookTaskScheduled = AtomicBoolean(false)
    private val pendingLiquidityMarketData = ConcurrentHashMap<String, String>()
    private val liquidityMarketTaskScheduled = AtomicBoolean(false)

    private fun enqueueLatestLiquidityBook(json: String) {
        pendingLiquidityBook.set(json)
        scheduleLiquidityBookDrain()
    }

    private fun scheduleLiquidityBookDrain() {
        if (!liquidityBookTaskScheduled.compareAndSet(false, true)) return
        dataExecutor.execute {
            try {
                while (!destroyed && selectedSymbol == "BTCUSDT") {
                    val latest = pendingLiquidityBook.getAndSet(null) ?: break
                    parseLiquidityData(latest)
                }
            } finally {
                liquidityBookTaskScheduled.set(false)
                if (pendingLiquidityBook.get() != null && !destroyed) {
                    scheduleLiquidityBookDrain()
                }
            }
        }
    }

    // Market messages are state snapshots. Keep the newest payload per stream type
    // instead of allowing a slow device to accumulate an unbounded queue.
    private fun enqueueLatestLiquidityMarketData(json: String) {
        val type = try { JSONObject(json).optString("type", "unknown") }
            catch (_: Exception) { "unknown" }
        pendingLiquidityMarketData[type] = json
        scheduleLiquidityMarketDrain()
    }

    private fun scheduleLiquidityMarketDrain() {
        if (!liquidityMarketTaskScheduled.compareAndSet(false, true)) return
        dataExecutor.execute {
            try {
                while (!destroyed && selectedSymbol == "BTCUSDT") {
                    val batch = pendingLiquidityMarketData.entries.toList()
                    if (batch.isEmpty()) break
                    batch.forEach { entry ->
                        if (pendingLiquidityMarketData.remove(entry.key, entry.value)) {
                            parseLiquidityMarketData(entry.value)
                        }
                    }
                }
            } finally {
                liquidityMarketTaskScheduled.set(false)
                if (pendingLiquidityMarketData.isNotEmpty() && !destroyed) {
                    scheduleLiquidityMarketDrain()
                }
            }
        }
    }

    @Volatile private var currentPrice = 0.0
    @Volatile private var currentPercent = 0.0
    @Volatile private var selectedSymbol = "BTCUSDT"

    private var socket: WebSocket? = null
    private var destroyed = false

    @Volatile private var connectionGeneration = 0

    private val candles = mutableListOf<Candle>()
    private val levelCandles = mutableListOf<Candle>()
    private val timeframeCandles = ConcurrentHashMap<String, List<Candle>>()
    @Volatile private var timeframeRequestGeneration = 0
    private val requiredLevelTimeframes = setOf("1m", "5m", "15m", "1h", "4h", "1d", "1w", "1M")
    private val levelStrengths = ConcurrentHashMap<String, Int>()

    // Последний набор уровней и свежий снимок объединённых стаканов.
    @Volatile private var activePriceLevels = PriceLevels()
    @Volatile private var frozenPriceLevelsAt = 0L
    @Volatile private var latestBidBands: List<LiquidityBand> = emptyList()
    @Volatile private var latestAskBands: List<LiquidityBand> = emptyList()
    @Volatile private var latestLiquidityUpdateAt = 0L
    @Volatile private var latestLiquidityFlowBuyUsd = 0.0
    @Volatile private var latestLiquidityFlowSellUsd = 0.0
    @Volatile private var latestLiquidityFlowAt = 0L
    @Volatile private var latestLiquidityPrintBuyUsd = 0.0
    @Volatile private var latestLiquidityPrintSellUsd = 0.0
    @Volatile private var latestLiquidityAbsorptionBuyUsd = 0.0
    @Volatile private var latestLiquidityAbsorptionSellUsd = 0.0
    @Volatile private var latestLiquidityOiByVenue = mutableMapOf<String, Double>()
    @Volatile private var latestLiquidityLiquidationLongUsd = 0.0
    @Volatile private var latestLiquidityLiquidationShortUsd = 0.0
    @Volatile private var latestLiquidityMarketDataAt = 0L
    private val liquidityBandFirstSeen = ConcurrentHashMap<String, Long>()

    private var lastProbabilityCalculationAt = 0L
    @Volatile private var lastCoinLoreFetchAt = 0L
    @Volatile private var coinLoreFetchInProgress = false
    @Volatile private var coinLoreStatus = "Ожидание внешней аналитики CoinLore"
    @Volatile private var coinLoreUpdatedAt = "—"
    @Volatile private var fullSwingFetchInProgress = false
    @Volatile private var lastFullSwingFetchAt = 0L
    @Volatile private var fullSwingStatus = "Ожидание FullSwing AI"
    @Volatile private var fullSwingUpdatedAt = "—"
    @Volatile private var coinLorePriceLevels = PriceLevels()
    @Volatile private var fullSwingPriceLevels = PriceLevels()
    private val crossExchangeCandles = ConcurrentHashMap<String, ConcurrentHashMap<String, List<Candle>>>()
    @Volatile private var crossExchangeStatus = "Ожидание Bybit и OKX"
    private val forecastPercentViews = mutableMapOf<String, MutableList<TextView>>()
    private val forecastBarViews = mutableMapOf<String, MutableList<ProbabilityBarView>>()
    private val forecastHorizons = listOf("15 мин", "1 час", "4 часа", "24 часа", "48 часов")
    // Каждый горизонт использует собственный набор свечей Binance:
    // 1m -> 15m; 5m -> 1h; 15m -> 4h; 1h -> 24h и 48h.
    private val forecastTimeframes = listOf("1m", "5m", "15m", "1h", "1h")
    private val forecastBarsAhead = listOf(15, 12, 16, 24, 48)
    private val forecastTimeframeMillis = listOf(
        60_000L, 5L * 60_000L, 15L * 60_000L, 60L * 60_000L, 60L * 60_000L
    )

    // Persistent forecast journal and horizon-specific outcome calibration.
    // v3 stores conditional confirmed-break continuation outcomes only.
    // Keep it separate from v2 so old break-vs-bounce labels cannot contaminate learning.
    private val forecastLearningKey = "forecast_learning_v3"
    // v2 learns level touch AND confirmed break; v1 touch-only outcomes are incompatible.
    private val reachLearningKey = "forecast_reach_learning_v2"
    private val forecastRecordThrottle = ConcurrentHashMap<String, Long>()
    private val forecastHorizonMillis = listOf(
        15L * 60_000L, 60L * 60_000L, 4L * 60L * 60_000L,
        24L * 60L * 60_000L, 48L * 60L * 60_000L
    )

    private val green = Color.rgb(0, 235, 90)
    private val red = Color.rgb(255, 35, 45)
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

    private data class CoinOption(
        val symbol: String,
        val title: String,
        val logo: String,
        val color: Int
    )

    private val coinOptions = listOf(
        CoinOption("BTCUSDT", "BTC/USDT", "₿", Color.rgb(247, 147, 26)),
        CoinOption("ETHUSDT", "ETH/USDT", "◇", Color.rgb(98, 126, 234)),
        CoinOption("BNBUSDT", "BNB/USDT", "◈", Color.rgb(243, 186, 47)),
        CoinOption("SOLUSDT", "SOL/USDT", "◎", Color.rgb(153, 69, 255)),
        CoinOption("XRPUSDT", "XRP/USDT", "X", Color.rgb(35, 130, 190)),
        CoinOption("DOGEUSDT", "DOGE/USDT", "Ð", Color.rgb(194, 166, 65)),
        CoinOption("ADAUSDT", "ADA/USDT", "₳", Color.rgb(0, 82, 255)),
        CoinOption("LTCUSDT", "LTC/USDT", "Ł", Color.rgb(170, 170, 170))
    )

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun formatPrice(value: Double?): String =
        value?.let { String.format(Locale.US, "%,.2f", it) } ?: "—"

    private fun currentCoin(): CoinOption =
        coinOptions.firstOrNull { it.symbol == selectedSymbol } ?: coinOptions[0]

    private fun makeText(
        text: String,
        size: Float,
        color: Int,
        bold: Boolean = false
    ) = TextView(this).apply {
        this.text = text
        textSize = size
        setTextColor(color)
        gravity = Gravity.CENTER
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun setLevelText(
        view: TextView,
        name: String,
        value: Double?,
        labelColor: Int,
        zoneLow: Double? = null,
        zoneHigh: Double? = null
    ) {
        val label = name
        // Для каждого уровня показываем одну опорную цену, найденную алгоритмом
        // по реальному свечному экстремуму или подтверждённому кластеру ликвидности.
        // Границы зоны zoneLow/zoneHigh не выводим, чтобы не создавать видимость
        // двух разных уровней и не путать диапазон с ценой самого уровня.
        val price = formatPrice(value)
        val fullText = "$label\n$price"
        val styled = SpannableString(fullText)
        val priceStart = label.length + 1

        styled.setSpan(
            ForegroundColorSpan(labelColor),
            0,
            label.length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )

        styled.setSpan(
            ForegroundColorSpan(white),
            priceStart,
            fullText.length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        styled.setSpan(
            RelativeSizeSpan(0.5f),
            priceStart,
            fullText.length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )

        view.text = styled
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        selectedSymbol = preferences.getString(
            "selected_symbol",
            "BTCUSDT"
        ) ?: "BTCUSDT"

        if (coinOptions.none { it.symbol == selectedSymbol }) {
            selectedSymbol = "BTCUSDT"
        }
        activePriceLevels = loadFrozenPriceLevels() ?: PriceLevels()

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
            setBackgroundColor(black)
            setPadding(dp(2), dp(5), dp(2), dp(5))
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        coinIcon = TextView(this).apply {
            textSize = 33.6f
            setTextColor(white)
            gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT_BOLD
        }

        val titleColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, 0, 0)
        }

        titleView = TextView(this).apply {
            textSize = 19.2f
            setTextColor(white)
            typeface = Typeface.DEFAULT_BOLD
            setSingleLine(true)
        }

        priceView = TextView(this).apply {
            text = "Загрузка..."
            textSize = 24f
            setTextColor(green)
            typeface = Typeface.DEFAULT_BOLD
            setSingleLine(true)
        }

        val pairRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            setOnClickListener {
                if (activePanel == "pair") {
                    closeActionPanel()
                } else {
                    settingsPanel.visibility = View.GONE
                    showCurrencyPicker()
                }
            }
        }

        selectedPairView = TextView(this).apply {
            textSize = 10.4f
            setTextColor(white)
            setSingleLine(true)
            typeface = Typeface.DEFAULT_BOLD
        }

        val pairArrow = TextView(this).apply {
            text = "▾"
            textSize = 14.4f
            setTextColor(Color.rgb(190, 130, 255))
            gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(5), 0, dp(5), 0)
        }

        pairRow.addView(selectedPairView)
        pairRow.addView(pairArrow)

        titleColumn.addView(titleView)
        titleColumn.addView(priceView)
        titleColumn.addView(pairRow)

        // Кнопки справа: внешний вид сохранён.
        val rightButtons = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }

        val gear = TextView(this).apply {
            text = "⚙"
            textSize = 23.2f
            setTextColor(white)
            gravity = Gravity.CENTER

            setOnClickListener {
                closeActionPanel()

                settingsPanel.visibility =
                    if (settingsPanel.visibility == View.VISIBLE) {
                        View.GONE
                    } else {
                        View.VISIBLE
                    }
            }
        }

        val bell = TextView(this).apply {
            text = "🔔"
            textSize = 18.4f
            setTextColor(Color.rgb(230, 180, 55))
            gravity = Gravity.CENTER

            setOnClickListener {
                settingsPanel.visibility = View.GONE

                if (activePanel == "alert") {
                    closeActionPanel()
                } else {
                    showPriceAlertDialog()
                }
            }
        }

        rightButtons.addView(
            gear,
            LinearLayout.LayoutParams(dp(34), dp(34))
        )

        rightButtons.addView(
            bell,
            LinearLayout.LayoutParams(dp(34), dp(28))
        )

        header.addView(
            coinIcon,
            LinearLayout.LayoutParams(dp(53), dp(53))
        )

        header.addView(
            titleColumn,
            LinearLayout.LayoutParams(0, dp(86), 1f)
        )

        header.addView(
            rightButtons,
            LinearLayout.LayoutParams(dp(34), dp(67))
        )

        updateCurrencyHeader()

        // МЕНЮ ШЕСТЕРЁНКИ. ОСТАВЛЕНО БЕЗ ИЗМЕНЕНИЙ.
        settingsPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setBackgroundColor(Color.rgb(18, 18, 18))
            visibility = View.GONE
        }

        settingsPanel.addView(
            makeText("НАСТРОЙКИ УВЕДОМЛЕНИЙ", 15f, white, true)
        )

        listOf(5, 15, 30, 60).forEach { minutes ->
            val toggle = Switch(this).apply {
                text = "Каждые $minutes минут"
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

        // Дополнительная панель для колокольчика и валютной пары.
        // Панель шестерёнки остаётся отдельной.
        actionPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setBackgroundColor(Color.rgb(18, 18, 18))
            visibility = View.GONE
        }

        chartView = CandleChartView(this)
        // Смещаем весь визуальный блок вниз на 5 мм (около 19 dp).
        // Нижний свободный участок уменьшается на ту же величину.
        // Смещение убрано: верхняя рамка графика начинается сразу под выбором пары.
        // Сжимаем график на 5% сверху, сохраняя нижнюю границу на прежнем месте.
        chartView.post {
            chartView.pivotY = chartView.height.toFloat()
            chartView.scaleY = 0.95f
        }

        // R — вероятность роста, S — вероятность снижения на каждом горизонте.
        val levelsPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.TOP
            clipChildren = false
            clipToPadding = false
            setBackgroundColor(black)
            setPadding(0, 0, 0, dp(2))
        }
        // Индикатор закрепления и диагностика находятся между графиком и таблицей.
        val sourceInfoRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(0, 0, dp(4), 0)
        }
        val confirmationLamp = TextView(this).apply {
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.rgb(135, 135, 135))
                setStroke(dp(1), Color.rgb(90, 90, 90))
            }
            contentDescription = "Нет подтверждённого сигнала роста"
            isFocusable = true
            isClickable = true
            setOnClickListener { showLevelSourcesDialog() }
        }
        confirmationLampView = confirmationLamp
        sourceInfoRow.addView(confirmationLamp, LinearLayout.LayoutParams(dp(24), dp(24)))
        sourceInfoRow.addView(View(this), LinearLayout.LayoutParams(dp(8), dp(1)))
        val sourceInfoButton = TextView(this).apply {
            text = "i"
            textSize = 13f
            setTextColor(white)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.TRANSPARENT)
                setStroke(dp(1), Color.WHITE)
            }
            isClickable = true
            isFocusable = true
            contentDescription = "Источники и подтверждения ценовых уровней"
            setOnClickListener { showLevelSourcesDialog() }
        }
        sourceInfoRow.addView(sourceInfoButton, LinearLayout.LayoutParams(dp(24), dp(24)))

        fun makeLevelRow(
            name: String,
            labelColor: Int,
            firstScenarioColor: Int,
            secondScenarioColor: Int
        ): Pair<LinearLayout, TextView> {
            // Название и цена занимают отдельную левую колонку.
            // Справа пять равных колонок прогноза: процент, полоса, горизонт.
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                clipChildren = false
                clipToPadding = false
                setPadding(0, 0, 0, 0)
            }

            val label = TextView(this).apply {
                text = name
                textSize = 16.6f
                setTextColor(labelColor)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                setSingleLine(false)
                includeFontPadding = false
                setPadding(0, 0, 0, 0)
            }
            // Названия уровней прижаты к левому краю; цена остаётся в отдельной
            // колонке и не перекрывается. Освобождённая ширина отдана прогнозным полосам.
            row.addView(label, LinearLayout.LayoutParams(dp(48), dp(40)))

            val columns = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                clipChildren = false
                clipToPadding = false
            }
            val percentages = mutableListOf<TextView>()
            val bars = mutableListOf<ProbabilityBarView>()

            forecastHorizons.forEach { horizon ->
                val column = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    clipChildren = false
                    clipToPadding = false
                    setPadding(0, 0, 0, 0)
                }

                val percent = TextView(this).apply {
                    text = "—"
                    textSize = 9.5f
                    setTextColor(Color.LTGRAY)
                    gravity = Gravity.CENTER
                    setSingleLine(true)
                    includeFontPadding = false
                    // Чуть приподнимаем значения, чтобы они не касались полоски.
                    translationY = -dp(4).toFloat()
                }

                val bar = ProbabilityBarView(
                    this,
                    firstScenarioColor,
                    secondScenarioColor
                )

                val time = TextView(this).apply {
                    text = horizon
                    textSize = 8.5f
                    setTextColor(Color.rgb(175, 175, 175))
                    gravity = Gravity.CENTER
                    setSingleLine(true)
                    includeFontPadding = false
                }

                column.addView(percent, LinearLayout.LayoutParams(-1, dp(11)))
                column.addView(
                    bar,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        dp(5)
                    ).apply {
                        topMargin = dp(1)
                        bottomMargin = dp(1)
                    }
                )
                column.addView(time, LinearLayout.LayoutParams(-1, dp(11)))
                columns.addView(
                    column,
                    LinearLayout.LayoutParams(0, dp(28), 1f)
                )
                percentages.add(percent)
                bars.add(bar)
            }

            row.addView(
                columns,
                LinearLayout.LayoutParams(0, dp(40), 1f).apply {
                    marginStart = dp(0)
                }
            )
            forecastPercentViews[name] = percentages
            forecastBarViews[name] = bars
            return row to label
        }

        forecastPercentViews.clear()
        forecastBarViews.clear()
        val r1Item = makeLevelRow("R1", red, green, red); r1View = r1Item.second
        val r2Item = makeLevelRow("R2", red, green, red); r2View = r2Item.second
        val r3Item = makeLevelRow("R3", red, green, red); r3View = r3Item.second
        val s1Item = makeLevelRow("S1", green, red, green); s1View = s1Item.second
        val s2Item = makeLevelRow("S2", green, red, green); s2View = s2Item.second
        val s3Item = makeLevelRow("S3", green, red, green); s3View = s3Item.second

        listOf(r1Item, r2Item, r3Item, s1Item, s2Item, s3Item).forEachIndexed { index, item ->
            // Равномерный зазор 4dp между всеми соседними строками:
            // R1–R2, R2–R3, R3–S1, S1–S2 и S2–S3.
            val rowParams = LinearLayout.LayoutParams(-1, dp(40))
            if (index < 5) {
                rowParams.bottomMargin = dp(4)
            }
            levelsPanel.addView(item.first, rowParams)
        }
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

        root.addView(
            actionPanel,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        // Минимальный зазор под выбором валютной пары.
        // Освободившееся место переносится вниз, поэтому график и таблица
        // поднимаются единым блоком без увеличения высоты графика.
        root.addView(
            View(this),
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(4)
            )
        )

        root.addView(
            chartView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                0.95f
            )
        )

        root.addView(
            sourceInfoRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(34)
            )
        )

        root.addView(
            levelsPanel,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(276)
            )
        )

        // Таблица расширена вниз за счёт нижнего пустого пространства.
        // Верх графика, шапка и отступ над графиком остаются на прежнем месте.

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
        if (hasAnyPriceLevel(activePriceLevels)) {
            showSupportResistance(activePriceLevels)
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

        // Keep the existing market refresh cycle alive while the Activity is
        // minimized or the screen is locked.
        try {
            ContextCompat.startForegroundService(
                this,
                Intent(this, MarketAnalysisService::class.java)
            )
        } catch (_: Exception) {
            // Android may temporarily restrict foreground-service startup.
        }

        if (
            preferences.getBoolean(
                PriceAlertService.PREF_ENABLED,
                false
            )
        ) {
            startPriceAlertService()
        }

        initLiquidityWebView(root)

        fetchLatestPrice()
        fetchCandles()
        fetchCoinLoreLevels(force = true)
        fetchFullSwingLevels(force = true)
        connectToBinance()

        handler.postDelayed(chartRefreshTask, 60_000)
        handler.postDelayed(liveCandleTask, 2_000)
        handler.postDelayed(confirmationCheckTask, 5_000)
    }

    private fun closeActionPanel() {
        if (::actionPanel.isInitialized) {
            actionPanel.visibility = View.GONE
            actionPanel.removeAllViews()
        }

        activePanel = ""
        soundNameView = null
    }

    private fun prepareActionPanel(
        panelName: String,
        title: String
    ) {
        actionPanel.removeAllViews()
        activePanel = panelName
        actionPanel.visibility = View.VISIBLE

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val titleView = makeText(title, 15f, white, true).apply {
            gravity = Gravity.CENTER_VERTICAL
        }

        val closeButton = TextView(this).apply {
            text = "✕"
            textSize = 21f
            setTextColor(Color.rgb(190, 130, 255))
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(4), dp(4), dp(4))

            setOnClickListener {
                closeActionPanel()
            }
        }

        header.addView(
            titleView,
            LinearLayout.LayoutParams(0, dp(42), 1f)
        )

        header.addView(
            closeButton,
            LinearLayout.LayoutParams(dp(42), dp(42))
        )

        actionPanel.addView(header)
    }

    private fun addPanelLabel(text: String) {
        val label = TextView(this).apply {
            this.text = text
            textSize = 13f
            setTextColor(Color.LTGRAY)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(7), 0, dp(3))
        }

        actionPanel.addView(label)
    }

    private fun makePanelButton(text: String): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = 14f
            setTextColor(white)
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(10), dp(10), dp(10))

            background = GradientDrawable().apply {
                setColor(Color.rgb(38, 38, 43))
                cornerRadius = dp(7).toFloat()
                setStroke(dp(1), Color.rgb(75, 75, 85))
            }
        }
    }

    private fun showPriceAlertDialog() {
        val savedSymbol = preferences.getString(
            PriceAlertService.PREF_SYMBOL,
            selectedSymbol
        ) ?: selectedSymbol

        val selectedIndex = coinOptions
            .indexOfFirst { it.symbol == savedSymbol }
            .coerceAtLeast(0)

        prepareActionPanel(
            "alert",
            "ЦЕНОВОЕ ОПОВЕЩЕНИЕ"
        )

        addPanelLabel("Валютная пара")

        val spinner = Spinner(this)

        val adapter = object : ArrayAdapter<String>(
            this,
            android.R.layout.simple_spinner_item,
            coinOptions.map { it.title }
        ) {
            override fun getView(
                position: Int,
                convertView: View?,
                parent: android.view.ViewGroup
            ): View {
                return TextView(this@MainActivity).apply {
                    text = getItem(position)
                    textSize = 15f
                    setTextColor(white)
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                }
            }

            override fun getDropDownView(
                position: Int,
                convertView: View?,
                parent: android.view.ViewGroup
            ): View {
                return TextView(this@MainActivity).apply {
                    text = getItem(position)
                    textSize = 15f
                    setTextColor(white)
                    setBackgroundColor(Color.rgb(28, 28, 32))
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(12), dp(12), dp(12))
                }
            }
        }

        adapter.setDropDownViewResource(
            android.R.layout.simple_spinner_dropdown_item
        )

        spinner.adapter = adapter
        spinner.setSelection(selectedIndex)

        actionPanel.addView(
            spinner,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(44)
            )
        )

        addPanelLabel("Целевая цена (USDT)")

        val targetInput = EditText(this).apply {
            hint = "Например, 95000"
            setHintTextColor(Color.GRAY)
            setTextColor(white)
            textSize = 16f

            inputType =
                android.text.InputType.TYPE_CLASS_NUMBER or
                android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL

            setSingleLine(true)

            setPadding(dp(10), dp(5), dp(10), dp(5))

            background = GradientDrawable().apply {
                setColor(Color.rgb(35, 35, 40))
                cornerRadius = dp(7).toFloat()
                setStroke(dp(1), Color.rgb(75, 75, 85))
            }

            setText(
                preferences.getString(
                    PriceAlertService.PREF_TARGET,
                    ""
                )
            )
        }

        actionPanel.addView(
            targetInput,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(46)
            )
        )

        val soundSwitch = Switch(this).apply {
            text = "Звук ценового оповещения"
            textSize = 14f
            setTextColor(white)

            isChecked = preferences.getBoolean(
                PriceAlertService.PREF_SOUND,
                true
            )
        }

        actionPanel.addView(soundSwitch)

        addPanelLabel("Системный звук уведомления")

        val soundButton = makePanelButton(
            "Выбрать звук Android"
        )

        soundNameView = TextView(this).apply {
            text = getSelectedSoundTitle()
            textSize = 12f
            setTextColor(Color.LTGRAY)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(3), dp(3), 0, dp(3))
        }

        soundButton.setOnClickListener {
            openSystemSoundPicker()
        }

        actionPanel.addView(
            soundButton,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(42)
            )
        )

        actionPanel.addView(
            soundNameView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(30)
            )
        )

        val savedVolume = preferences.getInt(
            PriceAlertService.PREF_VOLUME,
            90
        ).coerceIn(0, 100)

        val volumeLabel = TextView(this).apply {
            text = "Громкость сигнала: $savedVolume%"
            setTextColor(white)
            textSize = 13f
            setPadding(0, dp(7), 0, dp(2))
        }

        actionPanel.addView(volumeLabel)

        val volumeSeekBar = SeekBar(this).apply {
            max = 100
            progress = savedVolume
        }

        actionPanel.addView(
            volumeSeekBar,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(42)
            )
        )

        volumeSeekBar.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(
                    seekBar: SeekBar?,
                    progress: Int,
                    fromUser: Boolean
                ) {
                    volumeLabel.text =
                        "Громкость сигнала: $progress%"
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) {}

                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            }
        )

        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(3))
        }

        val cancelButton = makePanelButton("Отмена")
        val saveButton = makePanelButton("Сохранить")

        cancelButton.setOnClickListener {
            closeActionPanel()
        }

        saveButton.setOnClickListener {
            val symbol = coinOptions[
                spinner.selectedItemPosition.coerceIn(
                    0,
                    coinOptions.lastIndex
                )
            ].symbol

            val target = targetInput.text
                .toString()
                .trim()
                .replace(',', '.')
                .toDoubleOrNull()

            if (
                target == null ||
                !target.isFinite() ||
                target <= 0.0
            ) {
                targetInput.error =
                    "Введите корректную цену больше нуля"
                targetInput.requestFocus()
                return@setOnClickListener
            }

            preferences.edit()
                .putString(
                    PriceAlertService.PREF_SYMBOL,
                    symbol
                )
                .putString(
                    PriceAlertService.PREF_TARGET,
                    target.toString()
                )
                .putBoolean(
                    PriceAlertService.PREF_SOUND,
                    soundSwitch.isChecked
                )
                .putInt(
                    PriceAlertService.PREF_VOLUME,
                    volumeSeekBar.progress.coerceIn(0, 100)
                )
                .putBoolean(
                    PriceAlertService.PREF_ENABLED,
                    true
                )
                .apply()

            closeActionPanel()
            startPriceAlertService()

            Toast.makeText(
                this,
                "Ценовое оповещение сохранено",
                Toast.LENGTH_SHORT
            ).show()
        }

        buttons.addView(
            cancelButton,
            LinearLayout.LayoutParams(0, dp(42), 1f).apply {
                marginEnd = dp(6)
            }
        )

        buttons.addView(
            saveButton,
            LinearLayout.LayoutParams(0, dp(42), 1f).apply {
                marginStart = dp(6)
            }
        )

        actionPanel.addView(buttons)
    }

    private fun getSelectedSoundUri(): Uri? {
        val saved = preferences.getString(
            PriceAlertService.PREF_SOUND_URI,
            null
        )

        if (saved == "silent") return null

        if (saved.isNullOrBlank()) {
            return RingtoneManager.getDefaultUri(
                RingtoneManager.TYPE_NOTIFICATION
            )
        }

        return try {
            Uri.parse(saved)
        } catch (_: Exception) {
            RingtoneManager.getDefaultUri(
                RingtoneManager.TYPE_NOTIFICATION
            )
        }
    }

    private fun getSelectedSoundTitle(): String {
        val saved = preferences.getString(
            PriceAlertService.PREF_SOUND_URI,
            null
        )

        if (saved == "silent") return "Без звука"

        val uri = getSelectedSoundUri()
            ?: return "Без звука"

        return try {
            RingtoneManager.getRingtone(this, uri)
                ?.getTitle(this)
                ?: "Системный звук уведомления"
        } catch (_: Exception) {
            "Системный звук уведомления"
        }
    }

    private fun openSystemSoundPicker() {
        val intent = Intent(
            RingtoneManager.ACTION_RINGTONE_PICKER
        ).apply {
            putExtra(
                RingtoneManager.EXTRA_RINGTONE_TYPE,
                RingtoneManager.TYPE_NOTIFICATION
            )

            putExtra(
                RingtoneManager.EXTRA_RINGTONE_TITLE,
                "Выберите звук ценового оповещения"
            )

            putExtra(
                RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT,
                true
            )

            putExtra(
                RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT,
                true
            )

            putExtra(
                RingtoneManager.EXTRA_RINGTONE_EXISTING_URI,
                getSelectedSoundUri()
            )
        }

        try {
            startActivityForResult(
                intent,
                REQUEST_RINGTONE
            )
        } catch (_: Exception) {
            Toast.makeText(
                this,
                "Не удалось открыть выбор системного звука",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(
        requestCode: Int,
        resultCode: Int,
        data: Intent?
    ) {
        super.onActivityResult(requestCode, resultCode, data)

        if (
            requestCode == REQUEST_RINGTONE &&
            resultCode == RESULT_OK
        ) {
            val uri: Uri? = data?.getParcelableExtra(
                RingtoneManager.EXTRA_RINGTONE_PICKED_URI
            )

            preferences.edit()
                .putString(
                    PriceAlertService.PREF_SOUND_URI,
                    uri?.toString() ?: "silent"
                )
                .apply()

            soundNameView?.text = getSelectedSoundTitle()
        }
    }

    private fun showCurrencyPicker() {
        prepareActionPanel(
            "pair",
            "ВЫБЕРИТЕ КРИПТОВАЛЮТНУЮ ПАРУ"
        )

        coinOptions.forEach { coin ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isClickable = true
                isFocusable = true

                setPadding(dp(8), dp(5), dp(8), dp(5))

                background = GradientDrawable().apply {
                    setColor(Color.rgb(28, 28, 32))
                    cornerRadius = dp(7).toFloat()
                }
            }

            val logo = TextView(this).apply {
                text = coin.logo
                textSize = 20f
                setTextColor(white)
                gravity = Gravity.CENTER
                typeface = Typeface.DEFAULT_BOLD

                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(coin.color)
                }
            }

            val name = TextView(this).apply {
                text = coin.title
                textSize = 15f
                setTextColor(white)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), 0, 0, 0)
            }

            val selectedMark = TextView(this).apply {
                text = if (coin.symbol == selectedSymbol) "✓" else ""
                textSize = 20f
                setTextColor(Color.rgb(190, 130, 255))
                gravity = Gravity.CENTER
            }

            row.addView(
                logo,
                LinearLayout.LayoutParams(dp(36), dp(36))
            )

            row.addView(
                name,
                LinearLayout.LayoutParams(0, dp(42), 1f)
            )

            row.addView(
                selectedMark,
                LinearLayout.LayoutParams(dp(35), dp(42))
            )

            row.setOnClickListener {
                val newSymbol = coin.symbol
                closeActionPanel()

                if (newSymbol != selectedSymbol) {
                    changeCurrency(newSymbol)
                }
            }

            val rowParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(46)
            )

            rowParams.bottomMargin = dp(4)

            actionPanel.addView(row, rowParams)
        }
    }

    private fun startPriceAlertService() {
        val intent = Intent(
            this,
            PriceAlertService::class.java
        )

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.startForegroundService(
                    this,
                    intent
                )
            } else {
                startService(intent)
            }
        } catch (_: Exception) {
            // Повторный запуск возможен при следующем открытии приложения.
        }
    }

    private fun updateCurrencyHeader() {
        if (!::coinIcon.isInitialized) return

        val coin = currentCoin()

        titleView.text = coin.title
        selectedPairView.text = coin.title
        coinIcon.text = coin.logo

        coinIcon.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(coin.color)
        }
    }

    private fun changeCurrency(newSymbol: String) {
        if (coinOptions.none { it.symbol == newSymbol }) return

        selectedSymbol = newSymbol

        preferences.edit()
            .putString("selected_symbol", newSymbol)
            .apply()

        connectionGeneration++

        socket?.cancel()
        socket = null

        handler.removeCallbacks(reconnectTask)

        currentPrice = 0.0
        currentPercent = 0.0
        candles.clear()

        updateCurrencyHeader()

        priceView.text = "Загрузка..."
        priceView.setTextColor(white)

        chartView.setCandles(emptyList())
        chartView.setLevels(
            null, null, null,
            null, null, null
        )

        setLevelText(s1View, "S1", null, green)
        setLevelText(s2View, "S2", null, green)
        setLevelText(s3View, "S3", null, green)

        setLevelText(r1View, "R1", null, red)
        setLevelText(r2View, "R2", null, red)
        setLevelText(r3View, "R3", null, red)
        levelStrengths.clear()
        activePriceLevels = if (newSymbol == "BTCUSDT") {
            loadFrozenPriceLevels() ?: PriceLevels()
        } else {
            PriceLevels()
        }
        if (hasAnyPriceLevel(activePriceLevels)) {
            showSupportResistance(activePriceLevels)
        }
        externalPriceLevels = PriceLevels()
        coinLorePriceLevels = PriceLevels()
        fullSwingPriceLevels = PriceLevels()
        lastCoinLoreFetchAt = 0L
        lastFullSwingFetchAt = 0L
        latestBidBands = emptyList()
        latestAskBands = emptyList()
        latestLiquidityUpdateAt = 0L
        lastProbabilityCalculationAt = 0L
        strengthBars.values.forEach { it.progress = 0 }
        strengthLabels.values.forEach { it.text = "—" }

        fetchLatestPrice()
        fetchCandles()
        fetchCoinLoreLevels(force = true)
        fetchFullSwingLevels(force = true)
        startLiquidityEngineIfNeeded()
        connectToBinance()
    }

    private val chartRefreshTask = object : Runnable {
        override fun run() {
            if (!destroyed) {
                fetchCandles()
                fetchCoinLoreLevels()
                fetchFullSwingLevels()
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
            val manager =
                getSystemService(ALARM_SERVICE) as AlarmManager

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

    private fun fetchLatestPrice() {
        val symbol = selectedSymbol

        val request = Request.Builder()
            .url(
                "https://api.binance.com/api/v3/ticker/24hr?symbol=$symbol"
            )
            .build()

        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(
                call: Call,
                e: java.io.IOException
            ) {}

            override fun onResponse(
                call: Call,
                response: Response
            ) {
                response.use {
                    if (!it.isSuccessful) return

                    try {
                        val data = JSONObject(
                            it.body?.string() ?: return
                        )

                        val price = data.getDouble("lastPrice")
                        val percent = data.getDouble("priceChangePercent")

                        handler.post {
                            if (
                                !destroyed &&
                                selectedSymbol == symbol
                            ) {
                                currentPrice = price
                                currentPercent = percent
                                updatePriceViews()
                                rebuildExternalPriceLevels()
                            }
                        }
                    } catch (_: Exception) {
                    }
                }
            }
        })
    }

    /**
     * Независимая история Binance для краткосрочных и глобальных уровней.
     * 1d до 1000 свечей (≈2,7 года), 1w до 520 свечей (≈10 лет).
     * История графика приложения остаётся отдельной.
     */
    private fun fetchLevelCandles() {
        if (selectedSymbol != "BTCUSDT") {
            timeframeRequestGeneration++
            levelCandles.clear()
            timeframeCandles.clear()
            crossExchangeCandles.clear()
            return
        }

        val symbol = selectedSymbol
        val generation = ++timeframeRequestGeneration
        // Начинаем новый согласованный набор без смеси новых и устаревших свечей.
        timeframeCandles.clear()
        levelCandles.clear()
        crossExchangeCandles.clear()
        fetchCrossExchangeCandles(symbol)

        // Загружаем полный набор историй для единого расчёта рыночной структуры.
        // Ни один конкретный таймфрейм не закреплён за S1/S2/S3 или R1/R2/R3.
        // Binance ограничивает один запрос 1000 свечами.
        val frames = listOf(
            "1m" to 1000,
            "5m" to 1000,
            "15m" to 1000,
            "1h" to 1000,
            "4h" to 1000,
            "1d" to 1000,
            "1w" to 520,
            "1M" to 120
        )

        frames.forEach { (interval, limit) ->
            val request = Request.Builder()
                .url("https://api.binance.com/api/v3/klines?symbol=$symbol&interval=$interval&limit=$limit")
                .build()

            client.newCall(request).enqueue(object : Callback {
                override fun onFailure(call: Call, e: java.io.IOException) {
                    // Не публикуем расчёт по неполному набору таймфреймов.
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use {
                        if (!it.isSuccessful) return
                        try {
                            val array = JSONArray(it.body?.string() ?: return)
                            val loaded = mutableListOf<Candle>()

                            fun appendRows(rows: JSONArray) {
                                for (i in 0 until rows.length()) {
                                    val row = rows.getJSONArray(i)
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
                            }

                            appendRows(array)

                            // Расширяем дневную историю примерно до пяти лет:
                            // Binance отдаёт не более 1000 свечей за один запрос.
                            if (interval == "1d") {
                                while (loaded.size < 1825 && loaded.isNotEmpty()) {
                                    val oldestTime = loaded.minOf { candle -> candle.time }
                                    val olderRequest = Request.Builder()
                                        .url("https://api.binance.com/api/v3/klines?symbol=$symbol&interval=1d&limit=1000&endTime=${oldestTime - 1L}")
                                        .build()
                                    val olderResponse = client.newCall(olderRequest).execute()
                                    val olderRows = try {
                                        if (!olderResponse.isSuccessful) JSONArray()
                                        else JSONArray(olderResponse.body?.string() ?: "[]")
                                    } finally {
                                        olderResponse.close()
                                    }
                                    if (olderRows.length() == 0) break
                                    val previousSize = loaded.size
                                    appendRows(olderRows)
                                    if (loaded.size == previousSize) break
                                }
                            }

                            handler.post {
                                if (
                                    !destroyed &&
                                    selectedSymbol == symbol &&
                                    generation == timeframeRequestGeneration &&
                                    loaded.size >= 7
                                ) {
                                    timeframeCandles[interval] = loaded.distinctBy { candle -> candle.time }.sortedBy { candle -> candle.time }.takeLast(if (interval == "1d") 1825 else loaded.size)
                                    if (interval == "15m") {
                                        levelCandles.addAll(loaded)
                                    }
                                }
                            }
                        } catch (_: Exception) {
                            // Ошибка одного ТФ блокирует только обновление уровней,
                            // но не основной график и не поток текущей цены.
                        }
                    }
                }
            })
        }
    }


    private fun fetchCrossExchangeCandles(symbol: String) {
        val feeds = listOf(
            Triple("Bybit", "https://api.bybit.com/v5/market/kline?category=spot&symbol=$symbol&interval=", listOf("60", "240", "D", "W")),
            Triple("OKX", "https://www.okx.com/api/v5/market/history-candles?instId=BTC-USDT&bar=", listOf("1H", "4H", "1D", "1W"))
        )
        val total = feeds.sumOf { it.third.size }
        val failed = java.util.concurrent.atomic.AtomicInteger(0)
        val completed = java.util.concurrent.atomic.AtomicInteger(0)
        feeds.forEach { (venue, prefix, intervals) ->
            intervals.forEach { interval ->
                val url = if (venue == "Bybit") prefix + interval + "&limit=200" else prefix + interval + "&limit=200"
                val request = Request.Builder().url(url).header("User-Agent", "BTCMonitor/2.3").build()
                client.newCall(request).enqueue(object : Callback {
                    override fun onFailure(call: Call, e: java.io.IOException) {
                        failed.incrementAndGet()
                        if (completed.incrementAndGet() == total) crossExchangeStatus =
                            "Bybit/OKX: " + (total - failed.get()) + "/" + total + " наборов"
                    }
                    override fun onResponse(call: Call, response: Response) {
                        try {
                            response.use {
                                if (!it.isSuccessful) {
                                    failed.incrementAndGet()
                                    return
                                }
                                val root = JSONObject(it.body?.string() ?: return)
                                val rows = if (venue == "Bybit") root.optJSONObject("result")?.optJSONArray("list")
                                    else root.optJSONArray("data")
                                if (rows == null) {
                                    failed.incrementAndGet()
                                    return
                                }
                                val loaded = mutableListOf<Candle>()
                                for (i in 0 until rows.length()) {
                                    val row = rows.optJSONArray(i) ?: continue
                                    if (row.length() < 6) continue
                                    loaded.add(Candle(
                                        row.getString(0).toLong(),
                                        row.getString(1).toDouble(),
                                        row.getString(2).toDouble(),
                                        row.getString(3).toDouble(),
                                        row.getString(4).toDouble(),
                                        row.getString(5).toDouble()
                                    ))
                                }
                                if (loaded.size >= 20) {
                                    val frame = when (interval) {
                                        "60", "1H" -> "1h"
                                        "240", "4H" -> "4h"
                                        "D", "1D" -> "1d"
                                        else -> "1w"
                                    }
                                    handler.post {
                                        if (!destroyed && selectedSymbol == symbol) {
                                            crossExchangeCandles.getOrPut(venue) { ConcurrentHashMap() }[frame] =
                                                loaded.sortedBy { candle -> candle.time }
                                        }
                                    }
                                } else failed.incrementAndGet()
                            }
                        } catch (_: Exception) {
                            failed.incrementAndGet()
                        } finally {
                            if (completed.incrementAndGet() == total) {
                                crossExchangeStatus = "Bybit/OKX: " + (total - failed.get()) + "/" + total + " наборов"
                            }
                        }
                    }
                })
            }
        }
    }

    private data class MethodConfirmation(val matches: Int, val details: String)

    // Full Swing: подтверждённые экстремумы с двумя свечами слева и справа.
    private fun findFullSwingConfirmations(level: Double, isSupport: Boolean): MethodConfirmation {
        var matches = 0
        val details = mutableListOf<String>()
        crossExchangeCandles.forEach { (venue, frames) ->
            listOf("1h", "4h", "1d", "1w").forEach frameLoop@ { frame ->
                val history = frames[frame] ?: return@frameLoop
                if (history.size < 5) return@frameLoop
                var found = 0
                for (i in 2 until history.size - 2) {
                    val c = history[i]
                    val swing = if (isSupport)
                        c.low <= history[i - 1].low && c.low <= history[i - 2].low &&
                            c.low < history[i + 1].low && c.low < history[i + 2].low
                    else
                        c.high >= history[i - 1].high && c.high >= history[i - 2].high &&
                            c.high > history[i + 1].high && c.high > history[i + 2].high
                    val point = if (isSupport) c.low else c.high
                    if (swing && kotlin.math.abs(point - level) / level <= 0.004) found++
                }
                if (found > 0) {
                    matches++
                    details.add("$venue $frame: $found swing")
                }
            }
        }
        return MethodConfirmation(matches, details.joinToString("; "))
    }

    // Classic floor pivots рассчитываются по предыдущей закрытой свече.
    private fun findClassicPivotConfirmations(level: Double, isSupport: Boolean): MethodConfirmation {
        var matches = 0
        val details = mutableListOf<String>()
        crossExchangeCandles.forEach { (venue, frames) ->
            listOf("1d", "1w").forEach frameLoop@ { frame ->
                val history = frames[frame] ?: return@frameLoop
                if (history.size < 2) return@frameLoop
                val p = history[history.lastIndex - 1]
                val pp = (p.high + p.low + p.close) / 3.0
                val range = p.high - p.low
                val levels = if (isSupport)
                    listOf(2.0 * pp - p.high, pp - range, p.low - 2.0 * (p.high - pp))
                else
                    listOf(2.0 * pp - p.low, pp + range, p.high + 2.0 * (pp - p.low))
                val nearest = levels.minByOrNull { kotlin.math.abs(it - level) } ?: return@frameLoop
                if (kotlin.math.abs(nearest - level) / level <= 0.004) {
                    matches++
                    details.add("$venue $frame: " + formatPrice(nearest))
                }
            }
        }
        return MethodConfirmation(matches, details.joinToString("; "))
    }

    private data class UpsideConfirmation(
        val level: Double,
        val levelName: String,
        val source: String,
        val signalTime: Long
    )

    // Режимы: 0 — нейтральный; 1/2 — зелёный постоянно/мигает;
    // 3/4 — красный постоянно/мигает.
    private var lampBandKey = ""
    private var lampBandStartedAt = 0L
    private var lampPinnedSide = 0
    private var lampPinnedLevel = 0.0
    private var lampPinnedName = ""
    private var lampPinnedSymbol = ""
    private var lampStateRestored = false
    private val lampPriceSamples = mutableListOf<Pair<Long, Double>>()

    // Keep confirmation anchored to the exact price that was first broken.
    private fun persistLampBreakState() {
        val editor = preferences.edit()
        if (lampPinnedSide == 0 || lampPinnedLevel <= 0.0) {
            editor.remove("lamp_break_side_v1").remove("lamp_break_level_v1")
                .remove("lamp_break_name_v1").remove("lamp_break_symbol_v1")
                .remove("lamp_break_started_v1").remove("lamp_break_samples_v1")
        } else {
            val samples = JSONArray()
            lampPriceSamples.forEach { (time, value) ->
                samples.put(JSONArray().put(time).put(value))
            }
            editor.putInt("lamp_break_side_v1", lampPinnedSide)
                .putString("lamp_break_level_v1", lampPinnedLevel.toString())
                .putString("lamp_break_name_v1", lampPinnedName)
                .putString("lamp_break_symbol_v1", lampPinnedSymbol)
                .putLong("lamp_break_started_v1", lampBandStartedAt)
                .putString("lamp_break_samples_v1", samples.toString())
        }
        editor.apply()
    }

    private fun restoreLampBreakState() {
        if (lampStateRestored) return
        lampStateRestored = true
        val savedSymbol = preferences.getString("lamp_break_symbol_v1", "") ?: ""
        val savedSide = preferences.getInt("lamp_break_side_v1", 0)
        val savedLevel = (preferences.getString("lamp_break_level_v1", "0") ?: "0").toDoubleOrNull() ?: 0.0
        if (savedSymbol != selectedSymbol || savedSide == 0 || savedLevel <= 0.0) {
            lampPinnedSide = 0
            lampPinnedLevel = 0.0
            lampPinnedName = ""
            lampPinnedSymbol = ""
            lampBandStartedAt = 0L
            lampPriceSamples.clear()
            persistLampBreakState()
            return
        }
        lampPinnedSide = savedSide
        lampPinnedLevel = savedLevel
        lampPinnedName = preferences.getString("lamp_break_name_v1", "") ?: ""
        lampPinnedSymbol = savedSymbol
        lampBandStartedAt = preferences.getLong("lamp_break_started_v1", 0L)
        lampBandKey = if (savedSide > 0) "UP:" + lampPinnedName else "DOWN:" + lampPinnedName
        lampPriceSamples.clear()
        val savedSamples = runCatching {
            JSONArray(preferences.getString("lamp_break_samples_v1", "[]") ?: "[]")
        }.getOrNull()
        if (savedSamples != null) {
            for (i in 0 until savedSamples.length()) {
                val pair = savedSamples.optJSONArray(i) ?: continue
                val time = pair.optLong(0, 0L)
                val value = pair.optDouble(1, 0.0)
                if (time > 0L && value > 0.0) lampPriceSamples.add(time to value)
            }
        }
    }

    private fun setConfirmationLamp(mode: Int, status: String) {
        confirmationStatusText = status
        val lamp = confirmationLampView ?: return
        if (confirmationLampMode == mode) {
            lamp.contentDescription = status
            return
        }
        confirmationLampMode = mode
        lamp.clearAnimation()
        val color = when (mode) {
            1, 2 -> Color.rgb(0, 235, 90)
            3, 4 -> Color.rgb(255, 45, 45)
            else -> Color.rgb(135, 135, 135)
        }
        val stroke = when (mode) {
            1, 2 -> Color.rgb(0, 150, 55)
            3, 4 -> Color.rgb(160, 20, 20)
            else -> Color.rgb(90, 90, 90)
        }
        lamp.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
            setStroke(dp(1), stroke)
        }
        lamp.contentDescription = status
        if (mode == 2 || mode == 4) {
            lamp.startAnimation(AlphaAnimation(0.20f, 1f).apply {
                duration = 650
                repeatMode = Animation.REVERSE
                repeatCount = Animation.INFINITE
            })
        }
    }

    // Закрепление оценивается адаптивно по волатильности и серии реальных
    // 15-секундных наблюдений. Часовые уровни здесь только читаются, не меняются.
    private fun evaluateUpsideConfirmation() {
        if (selectedSymbol != "BTCUSDT") {
            lampPinnedSide = 0
            lampPinnedLevel = 0.0
            lampPinnedName = ""
            lampPinnedSymbol = ""
            lampBandKey = ""
            lampBandStartedAt = 0L
            lampPriceSamples.clear()
            lampStateRestored = true
            persistLampBreakState()
            setConfirmationLamp(0, "Сигнал доступен только для BTC/USDT")
            return
        }

        val price = currentPrice
        val levels = activePriceLevels
        if (price <= 0.0 || !hasAnyPriceLevel(levels)) {
            setConfirmationLamp(0, "Ожидание текущей цены и уровней S1–S3/R1–R3")
            return
        }

        restoreLampBreakState()
        val now = System.currentTimeMillis()
        val oneMinute = timeframeCandles["1m"]
            ?.filter { it.time + 60_000L <= now }
            ?.sortedBy { it.time }
            ?.takeLast(20) ?: emptyList()
        val recentOneMinute = oneMinute.takeLast(14)
        val trueRanges = recentOneMinute.mapIndexed { index, candle ->
            val previousClose = if (index == 0) candle.open else recentOneMinute[index - 1].close
            max(candle.high - candle.low, max(
                kotlin.math.abs(candle.high - previousClose),
                kotlin.math.abs(candle.low - previousClose)
            ))
        }
        val atr = (trueRanges.average().takeIf { it.isFinite() && it > 0.0 }
            ?: price * 0.0008).coerceAtLeast(price * 0.00015)
        val atrPercent = atr / price
        val holdMillis = when {
            atrPercent < 0.00045 -> 5L * 60_000L
            atrPercent < 0.00100 -> 8L * 60_000L
            else -> 12L * 60_000L
        }
        val buffer = max(atr * 0.12, price * 0.00015)

        // A refreshed external level cannot replace the original breakout price.
        if (lampPinnedSide != 0 && lampPinnedLevel > 0.0) {
            val returnedInside = if (lampPinnedSide > 0) price <= lampPinnedLevel - buffer
                else price >= lampPinnedLevel + buffer
            if (returnedInside) {
                lampPinnedSide = 0
                lampPinnedLevel = 0.0
                lampPinnedName = ""
                lampPinnedSymbol = ""
                lampBandKey = ""
                lampBandStartedAt = 0L
                lampPriceSamples.clear()
                persistLampBreakState()
            }
        }

        // Only a genuine return across the pinned level clears the tracked event.
        if (lampPinnedSide == 0) {
            val rLevels = listOf("R1" to levels.r1, "R2" to levels.r2, "R3" to levels.r3)
                .mapNotNull { (name, value) -> value?.let { name to it } }
                .sortedBy { it.second }
            val sLevels = listOf("S1" to levels.s1, "S2" to levels.s2, "S3" to levels.s3)
                .mapNotNull { (name, value) -> value?.let { name to it } }
                .sortedByDescending { it.second }
            val upBand = rLevels.lastOrNull { price > it.second }
            val downBand = sLevels.lastOrNull { price < it.second }
            val selected = if (upBand != null && (downBand == null ||
                    kotlin.math.abs(price - upBand.second) <= kotlin.math.abs(price - downBand.second))) {
                1 to upBand
            } else if (downBand != null) {
                -1 to downBand
            } else null

            if (selected == null) {
                lampBandKey = ""
                lampBandStartedAt = 0L
                lampPriceSamples.clear()
                persistLampBreakState()
                setConfirmationLamp(0, "Цена находится между ближайшими уровнями поддержки и сопротивления")
                return
            }
            lampPinnedSide = selected.first
            lampPinnedName = selected.second.first
            lampPinnedLevel = selected.second.second
            lampPinnedSymbol = selectedSymbol
            lampBandKey = if (lampPinnedSide > 0) "UP:" + lampPinnedName else "DOWN:" + lampPinnedName
            lampBandStartedAt = now
            lampPriceSamples.clear()
        }

        lampPriceSamples.add(now to price)
        lampPriceSamples.removeAll { now - it.first > 15L * 60_000L }
        val sampleCount = lampPriceSamples.size
        val elapsed = now - lampBandStartedAt
        val requiredSamples = (holdMillis / 15_000L * 0.75).toInt().coerceAtLeast(8)
        val threshold = if (lampPinnedSide > 0) lampPinnedLevel + buffer else lampPinnedLevel - buffer
        val beyondSamples = lampPriceSamples.count { (_, samplePrice) ->
            if (lampPinnedSide > 0) samplePrice > threshold else samplePrice < threshold
        }
        val stableRatio = if (sampleCount == 0) 0.0 else beyondSamples.toDouble() / sampleCount

        val firstPart = lampPriceSamples.take((sampleCount / 3).coerceAtLeast(1))
        val lastPart = lampPriceSamples.takeLast((sampleCount / 3).coerceAtLeast(1))
        val firstAverage = firstPart.map { it.second }.average()
        val lastAverage = lastPart.map { it.second }.average()
        val directionalMove = if (lampPinnedSide > 0) lastAverage - firstAverage
            else firstAverage - lastAverage
        val momentumConfirmed = directionalMove >= max(atr * 0.08, price * 0.00008)

        val recentWindow = lampPriceSamples.filter { now - it.first <= holdMillis * 2L / 3L }
        val latestStillBeyond = if (lampPinnedSide > 0) price > threshold else price < threshold
        val pullbackOk = if (lampPinnedSide > 0) {
            val recentHigh = recentWindow.maxOfOrNull { it.second } ?: price
            price >= recentHigh - atr * 0.65
        } else {
            val recentLow = recentWindow.minOfOrNull { it.second } ?: price
            price <= recentLow + atr * 0.65
        }

        val confirmed = elapsed >= holdMillis &&
            sampleCount >= requiredSamples &&
            stableRatio >= 0.80 &&
            latestStillBeyond &&
            momentumConfirmed &&
            pullbackOk

        val holdMinutes = holdMillis / 60_000L
        val rangeText = if (lampPinnedSide > 0) "выше " + lampPinnedName else "ниже " + lampPinnedName
        val directionText = if (lampPinnedSide > 0) "роста" else "снижения"
        val status = if (confirmed) {
            "Закрепление $rangeText подтверждено: удержание 80%+, импульс $directionText; окно $holdMinutes мин"
        } else {
            "Пробой $rangeText; проверка закрепления $holdMinutes мин, удержание " +
                (stableRatio * 100).toInt() + "%"
        }
        persistLampBreakState()
        setConfirmationLamp(
            when {
                lampPinnedSide > 0 && confirmed -> 2
                lampPinnedSide > 0 -> 1
                confirmed -> 4
                else -> 3
            },
            status
        )
    }

    private val confirmationCheckTask = object : Runnable {
        override fun run() {
            if (!destroyed) {
                evaluateUpsideConfirmation()
                evaluatePendingForecasts()
                // Уровни остаются замороженными на час, но вероятности
                // пересчитываются по новой цене и свежим данным каждые 15 секунд.
                if (::s1View.isInitialized && hasAnyPriceLevel(activePriceLevels)) {
                    showSupportResistance(activePriceLevels)
                }
                handler.postDelayed(this, 15_000L)
            }
        }
    }

    private fun fetchCandles() {
        fetchLevelCandles()
        val symbol = selectedSymbol

        // Binance отдаёт максимум 1000 свечей за запрос.
        // Загружаем три последовательных участка истории для 7 суток (2016 свечей по 5m).
        val request = Request.Builder()
            .url(
                "https://api.binance.com/api/v3/klines?symbol=$symbol&interval=5m&limit=1000"
            )
            .build()

        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(
                call: Call,
                e: java.io.IOException
            ) {}

            override fun onResponse(
                call: Call,
                response: Response
            ) {
                try {
                    val loaded = mutableListOf<Candle>()

                    fun appendRows(array: JSONArray) {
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
                    }

                    response.use {
                        if (!it.isSuccessful) return
                        appendRows(JSONArray(it.body?.string() ?: return))
                    }

                    // Догружаем более старые свечи, пока не наберём 2016.
                    while (loaded.size < 2016 && loaded.isNotEmpty()) {
                        val oldestTime = loaded.minOf { candle -> candle.time }
                        val olderRequest = Request.Builder()
                            .url(
                                "https://api.binance.com/api/v3/klines?symbol=$symbol&interval=5m&limit=1000&endTime=${oldestTime - 1L}"
                            )
                            .build()

                        val olderResponse = client.newCall(olderRequest).execute()
                        val olderRows = try {
                            if (!olderResponse.isSuccessful) JSONArray()
                            else JSONArray(olderResponse.body?.string() ?: "[]")
                        } finally {
                            olderResponse.close()
                        }

                        if (olderRows.length() == 0) break
                        val previousSize = loaded.size
                        appendRows(olderRows)
                        if (loaded.size == previousSize) break
                    }

                    val ordered = loaded
                        .distinctBy { candle -> candle.time }
                        .sortedBy { candle -> candle.time }
                        .takeLast(2016)

                    handler.post {
                        if (
                            !destroyed &&
                            selectedSymbol == symbol &&
                            ordered.isNotEmpty()
                        ) {
                            candles.clear()
                            candles.addAll(ordered)
                            chartView.setCandles(candles.toList())
                            updateLiveCandle()
                        }
                    }
                } catch (_: Exception) {
                }
            }
        })
    }

    private fun updateLiveCandle() {
        if (currentPrice <= 0.0 || candles.isEmpty()) return

        val bucket =
            (System.currentTimeMillis() / 300_000L) * 300_000L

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

        while (candles.size > 2016) {
            candles.removeAt(0)
        }

        chartView.setCandles(candles.toList())
        updatePriceViews()
    }

    private data class LiquidityBand(
        val low: Double,
        val high: Double,
        val usd: Double,
        val venue: String = "unknown",
        val timestamp: Long = 0L,
        val coarse: Boolean = false,
        val step: Double? = null,
        val epoch: Long? = null,
        val ageMs: Long = 0L
    )

    private data class LiquidityCluster(
        var low: Double,
        var high: Double,
        var weightedEdge: Double,
        var totalUsd: Double,
        val venues: MutableSet<String> = mutableSetOf(),
        var oldestTimestamp: Long = Long.MAX_VALUE
    )

    /**
     * Загружает собранный оригинальный LiquidityMapperFast из assets.
     * WebView остаётся прикреплённым к Activity (1x1, прозрачный),
     * поскольку скрытый через GONE WebView может приостанавливать JS.
     */
    private fun initLiquidityWebView(root: LinearLayout) {
        if (liquidityWebView != null || destroyed) return

        val webView = WebView(this).apply {
            alpha = 0f
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            isFocusable = false
            isFocusableInTouchMode = false
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            settings.allowContentAccess = false
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    super.onPageFinished(view, url)
                    if (destroyed) return
                    liquidityPageReady = true
                    startLiquidityEngineIfNeeded()
                }
            }
            addJavascriptInterface(object {
                @JavascriptInterface
                fun onLiquidityLevels(json: String) {
                    if (!destroyed && selectedSymbol == "BTCUSDT") {
                        enqueueLatestLiquidityBook(json)
                    }
                }

                @JavascriptInterface
                fun onLiquidityMarketData(json: String) {
                    if (!destroyed && selectedSymbol == "BTCUSDT") {
                        enqueueLatestLiquidityMarketData(json)
                    }
                }

                @JavascriptInterface
                fun onLiquidityStarted(json: String) {
                    handler.post {
                        liquidityStarted = true
                        liquidityErrorShown = false
                    }
                }

                @JavascriptInterface
                fun onLiquidityStatus(json: String) {
                    try {
                        val rows = JSONArray(json)
                        val summary = (0 until rows.length()).mapNotNull { i ->
                            val row = rows.optJSONObject(i) ?: return@mapNotNull null
                            val name = row.optString("name", row.optString("id"))
                            val state = row.optString("state", "unknown")
                            val detail = row.optString("detail")
                            "$name: $state" + if (detail.isNotBlank()) " ($detail)" else ""
                        }
                        liquidityVenueDiagnostics = "Статус бирж: " +
                            if (summary.isEmpty()) "нет статусов" else summary.joinToString("; ")
                    } catch (_: Exception) {
                        liquidityVenueDiagnostics = "Статус бирж: ошибка чтения"
                    }
                }

                @JavascriptInterface
                fun onLiquidityError(json: String) {
                    handler.post {
                        liquidityStarted = false
                        if (!liquidityErrorShown && !destroyed) {
                            liquidityErrorShown = true
                            val message = try {
                                JSONObject(json).optString(
                                    "message",
                                    "Ошибка LiquidityMapperFast"
                                )
                            } catch (_: Exception) {
                                "Ошибка LiquidityMapperFast"
                            }
                            Toast.makeText(
                                this@MainActivity,
                                message,
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
            }, "BTCMonitorBridge")
        }

        liquidityWebView = webView
        root.addView(
            webView,
            LinearLayout.LayoutParams(dp(1), dp(1))
        )

        val html = """
            <!doctype html>
            <html>
            <head><meta charset="utf-8"></head>
            <body>
              <script src="liquidity-mapper.js"></script>
              <script src="liquidity-bridge.js"></script>
            </body>
            </html>
        """.trimIndent()

        webView.loadDataWithBaseURL(
            "file:///android_asset/",
            html,
            "text/html",
            "UTF-8",
            null
        )
    }

    private fun startLiquidityEngineIfNeeded() {
        val webView = liquidityWebView ?: return
        if (!liquidityPageReady || destroyed) return

        if (selectedSymbol != "BTCUSDT") {
            stopLiquidityEngine()
            showSupportResistance(PriceLevels())
            return
        }

        if (liquidityStarted) return
        webView.evaluateJavascript(
            "window.startLiquidityMapper('BTC');",
            null
        )
        liquidityStarted = true
    }

    private fun stopLiquidityEngine() {
        val webView = liquidityWebView
        if (webView != null && liquidityPageReady) {
            webView.evaluateJavascript(
                "if (window.stopLiquidityMapper) window.stopLiquidityMapper();",
                null
            )
        }
        liquidityStarted = false
    }

    /**
     * Пересчитывает комбинированные уровни один раз за 15-минутный интервал.
     * В течение интервала S1-S3 и R1-R3 остаются зафиксированными и не
     * перемещаются вслед за текущей ценой.
     */
    /**
     * Гибридный расчёт уровней:
     * 1) технические swing high/low из 15m свечей за ~48 часов;
     * 2) реальные кластеры ликвидности из объединённых стаканов LiquidityMapperFast;
     * 3) объединение близких ценовых зон и повышение оценки при совпадении источников.
     */
    /**
     * Принимает дополнительные потоки оригинального LiquidityMapperFast:
     * крупные сделки, taker flow, ленту, поглощение, ликвидации и OI.
     * Храним только компактные агрегаты для подтверждения уровней.
     */
    private fun parseLiquidityMarketData(json: String) {
        try {
            val root = JSONObject(json)
            if (root.optString("coin") != "BTC") return
            val payload = root.opt("payload")
            val type = root.optString("type")
            val now = System.currentTimeMillis()

            when (type) {
                "flow" -> {
                    val rows = payload as? JSONArray ?: return
                    var buy = 0.0
                    var sell = 0.0
                    for (i in 0 until rows.length()) {
                        val row = rows.optJSONArray(i) ?: continue
                        val buyUsd = row.optDouble(2, 0.0)
                        val sellUsd = row.optDouble(3, 0.0)
                        if (buyUsd.isFinite() && buyUsd > 0.0) buy += buyUsd
                        if (sellUsd.isFinite() && sellUsd > 0.0) sell += sellUsd
                    }
                    latestLiquidityFlowBuyUsd = buy
                    latestLiquidityFlowSellUsd = sell
                    latestLiquidityFlowAt = now
                }
                "prints" -> {
                    val rows = payload as? JSONArray ?: return
                    var buy = 0.0
                    var sell = 0.0
                    for (i in 0 until rows.length()) {
                        val row = rows.optJSONObject(i) ?: continue
                        val usd = row.optDouble("usd", 0.0)
                        if (!usd.isFinite() || usd <= 0.0) continue
                        if (row.optString("side") == "buy") buy += usd else sell += usd
                    }
                    latestLiquidityPrintBuyUsd = buy
                    latestLiquidityPrintSellUsd = sell
                }
                "liquidations" -> {
                    val rows = payload as? JSONArray ?: return
                    var longs = 0.0
                    var shorts = 0.0
                    for (i in 0 until rows.length()) {
                        val row = rows.optJSONObject(i) ?: continue
                        val usd = row.optDouble("usd", 0.0)
                        if (!usd.isFinite() || usd <= 0.0) continue
                        if (row.optString("side") == "long") longs += usd else shorts += usd
                    }
                    latestLiquidityLiquidationLongUsd = longs
                    latestLiquidityLiquidationShortUsd = shorts
                }
                "absorption" -> {
                    val obj = payload as? JSONObject ?: return
                    val groups = obj.optJSONArray("groups") ?: JSONArray()
                    var buy = 0.0
                    var sell = 0.0
                    for (i in 0 until groups.length()) {
                        val group = groups.optJSONObject(i) ?: continue
                        val steps = group.optJSONArray("steps") ?: continue
                        var amount = 0.0
                        for (j in 0 until steps.length()) {
                            val step = steps.optJSONArray(j) ?: continue
                            amount += step.optDouble(1, 0.0).coerceAtLeast(0.0)
                        }
                        if (group.optString("side") == "buy") buy += amount else sell += amount
                    }
                    latestLiquidityAbsorptionBuyUsd = buy
                    latestLiquidityAbsorptionSellUsd = sell
                }
                "oi" -> {
                    val obj = payload as? JSONObject ?: return
                    val instrument = obj.optString("instrumentId")
                    val venue = instrument.substringBefore(":").lowercase(Locale.US)
                    val reading = obj.optJSONObject("reading") ?: return
                    val base = reading.optDouble("base", Double.NaN)
                    if (venue.isNotBlank() && base.isFinite() && base > 0.0) {
                        latestLiquidityOiByVenue[venue] = base
                    }
                }
                "tape" -> {
                    // TapeBatch — компактная лента завершённых рыночных ордеров.
                    // Используем её как резервный источник объёма, если prints пусты.
                    val obj = payload as? JSONObject ?: return
                    val values = obj.optJSONArray("usd") ?: return
                    var total = 0.0
                    for (i in 0 until values.length()) {
                        val usd = values.optDouble(i, 0.0)
                        if (usd.isFinite() && usd > 0.0) total += usd
                    }
                    if (total > 0.0 && latestLiquidityPrintBuyUsd + latestLiquidityPrintSellUsd <= 0.0) {
                        latestLiquidityPrintBuyUsd = total * 0.5
                        latestLiquidityPrintSellUsd = total * 0.5
                    }
                }
            }
            latestLiquidityMarketDataAt = now
            applyExternalLevelConfirmations()
        } catch (_: Exception) {
            // Не допускаем, чтобы повреждённый поток остановил график или стакан.
        }
    }

    private fun parseLiquidityData(json: String) {
        val price = currentPrice
        if (price <= 0.0 || selectedSymbol != "BTCUSDT") return

        try {
            val root = JSONObject(json)
            if (root.optString("coin") != "BTC") return
            val books = root.optJSONArray("books") ?: run {
                liquidityFeedDiagnostics = "Данные стаканов: поле books отсутствует"
                return
            }

            val bids = mutableListOf<LiquidityBand>()
            val asks = mutableListOf<LiquidityBand>()
            var rawBidLevels = 0
            var rawAskLevels = 0
            var acceptedBidLevels = 0
            var acceptedAskLevels = 0

            fun readSide(
                side: JSONObject?,
                destination: MutableList<LiquidityBand>,
                isBid: Boolean,
                currentVenue: String,
                currentTimestamp: Long,
                currentCoarse: Boolean,
                currentStep: Double?,
                currentEpoch: Long?
            ) {
                if (side == null) return
                val lows = side.optJSONArray("lo") ?: return
                val highs = side.optJSONArray("hi") ?: return
                val usdValues = side.optJSONArray("usd") ?: return
                val count = minOf(lows.length(), highs.length(), usdValues.length())
                if (isBid) rawBidLevels += count else rawAskLevels += count

                for (i in 0 until count) {
                    val low = lows.optDouble(i, Double.NaN)
                    val high = highs.optDouble(i, Double.NaN)
                    val usd = usdValues.optDouble(i, Double.NaN)
                    if (
                        !low.isFinite() || !high.isFinite() || !usd.isFinite() ||
                        low <= 0.0 || high <= 0.0 || usd <= 0.0 || high < low
                    ) continue

                    if (isBid && high < price) {
                        val bandKey = currentVenue + "|" + (if (isBid) "B" else "A") + "|" + (((low + high) / 2.0 / 50.0).toLong())
                        val firstSeen = liquidityBandFirstSeen.putIfAbsent(bandKey, System.currentTimeMillis())
                            ?: liquidityBandFirstSeen[bandKey] ?: System.currentTimeMillis()
                        destination.add(LiquidityBand(low, high, usd, venue = currentVenue, timestamp = currentTimestamp, coarse = currentCoarse, step = currentStep, epoch = currentEpoch, ageMs = (System.currentTimeMillis() - firstSeen).coerceAtLeast(0L)))
                        acceptedBidLevels++
                    } else if (!isBid && low > price) {
                        destination.add(LiquidityBand(low, high, usd, venue = currentVenue, timestamp = currentTimestamp, coarse = currentCoarse, step = currentStep, epoch = currentEpoch))
                        acceptedAskLevels++
                    }
                }
            }

            for (i in 0 until books.length()) {
                val book = books.optJSONObject(i) ?: continue
                val venue = book.optString("venue", "unknown")
                val timestamp = book.optLong("timestamp", 0L)
                val coarse = book.optBoolean("coarse", false)
                val step = book.optDouble("step", Double.NaN).takeIf { it.isFinite() && it > 0.0 }
                val epoch = book.optLong("epoch", 0L).takeIf { it > 0L }
                readSide(book.optJSONObject("bids"), bids, true, venue, timestamp, coarse, step, epoch)
                readSide(book.optJSONObject("asks"), asks, false, venue, timestamp, coarse, step, epoch)
            }

            liquidityFeedDiagnostics =
                "Поток стаканов: книг ${books.length()} | BUY уровней $rawBidLevels (ниже цены: $acceptedBidLevels) | " +
                "SELL уровней $rawAskLevels (выше цены: $acceptedAskLevels)"

            // Обновляем реальный стакан при каждом сообщении движка.
            // Уровни пересчитываются по актуальным доступным подтверждениям с защитой от частого запуска.
            latestBidBands = bids.toList()
            latestAskBands = asks.toList()
            latestLiquidityUpdateAt = System.currentTimeMillis()
            val activeBandKeys = (bids.map { it.venue + "|B|" + (((it.low + it.high) / 2.0 / 50.0).toLong()) } +
                asks.map { it.venue + "|A|" + (((it.low + it.high) / 2.0 / 50.0).toLong()) }).toSet()
            liquidityBandFirstSeen.keys.removeAll { it !in activeBandKeys }
            if (liquidityBandFirstSeen.size > 6000) liquidityBandFirstSeen.clear()

            val loadedFrames = timeframeCandles.keys.intersect(requiredLevelTimeframes).size
            // Недоступность отдельного периода не блокирует расчёт по остальной истории.
            liquidityFeedDiagnostics =
                "История для уровней: доступно $loadedFrames/8 периодов; расчёт объединяет все загруженные данные"

            applyExternalLevelConfirmations()
        } catch (_: Exception) {
            // Ошибка отдельного обновления не должна останавливать график.
        }
    }


    private data class CoinLoreLevel(
        val name: String,
        val price: Double,
        val timeframe: String,
        val strength: String,
        val touches: Int
    )

    /**
     * Получает опубликованные уровни CoinLore. Само приложение не подменяет
     * их собственными ценовыми целями: свечи Binance и стаканы служат только
     * дополнительной проверкой совпадения.
     */
    private fun fetchCoinLoreLevels(force: Boolean = false) {
        if (destroyed || selectedSymbol != "BTCUSDT") return
        val now = System.currentTimeMillis()
        if (coinLoreFetchInProgress) return
        if (!force && now - lastCoinLoreFetchAt < 15 * 60 * 1000L) return
        coinLoreFetchInProgress = true

        val request = Request.Builder()
            .url("https://www.coinlore.com/coin/bitcoin/technical-analysis")
            .header("User-Agent", "BTCMonitor/2.2 (Android)")
            .build()

        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: java.io.IOException) {
                coinLoreFetchInProgress = false
                coinLoreStatus = "CoinLore недоступен: " + (e.message ?: "ошибка сети")
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    response.use {
                        if (!it.isSuccessful) {
                            coinLoreStatus = "CoinLore: HTTP " + it.code
                            return
                        }
                        val html = it.body?.string() ?: return
                        val normalizedHtml = html
                            .replace(Regex("(?i)</t[dh]>"), " ")
                            .replace(Regex("(?i)</tr>"), " ")
                        @Suppress("DEPRECATION")
                        val pageText = (if (Build.VERSION.SDK_INT >= 24) {
                            Html.fromHtml(normalizedHtml, Html.FROM_HTML_MODE_LEGACY)
                        } else {
                            Html.fromHtml(normalizedHtml)
                        }).toString().replace(Regex("\\s+"), " ")
                        val referencePrice = currentPrice.takeIf { it > 0.0 } ?: run {
                            Regex("""\$([0-9,]+(?:\.[0-9]+)?)\s+[+-]?[0-9.]+%\s+24h""")
                                .find(pageText)?.groupValues?.get(1)?.replace(",", "")?.toDoubleOrNull() ?: 0.0
                        }
                        val parsed = parseCoinLoreLevels(pageText, referencePrice)
                        coinLorePriceLevels = parsed
                        handler.post {
                            if (!destroyed && selectedSymbol == "BTCUSDT") {
                                coinLoreUpdatedAt = parsed.updatedAt
                                coinLoreStatus = when {
                                    parsed.s1 != null || parsed.r1 != null ->
                                        "CoinLore: получены свежие уровни; устаревшие периоды исключены"
                                    parsed.sourceDiagnostics.contains("УСТАРЕЛ") ->
                                        "CoinLore: все найденные уровни устарели и исключены"
                                    else -> "CoinLore: свежие уровни не найдены"
                                }
                                lastCoinLoreFetchAt = System.currentTimeMillis()
                                rebuildExternalPriceLevels()
                            }
                        }
                    }
                } catch (e: Exception) {
                    coinLoreStatus = "Ошибка чтения CoinLore: " + (e.message ?: "неизвестная ошибка")
                } finally {
                    coinLoreFetchInProgress = false
                    rebuildExternalPriceLevels()
                }
            }
        })
    }

    @Volatile private var externalPriceLevels = PriceLevels()

    private fun parseCoinLoreTimestamp(raw: String): Long? {
        val value = raw.trim()
            .replace(Regex("""\s+(UTC|GMT)$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s*\(.*?\)\s*$"""), "")
            .trim()
        val patterns = listOf(
            "EEEE, MMMM d, yyyy", "EEE, MMMM d, yyyy",
            "EEEE MMMM d, yyyy", "EEE MMMM d, yyyy",
            "MMMM d, yyyy h:mm a", "MMM d, yyyy h:mm a",
            "d MMMM yyyy", "d MMM yyyy",
            "MMMM d, yyyy, HH:mm", "MMM d, yyyy, HH:mm",
            "MMMM d, yyyy HH:mm", "MMM d, yyyy HH:mm",
            "MMMM d, yyyy", "MMM d, yyyy",
            "yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd HH:mm"
        )
        for (pattern in patterns) {
            try {
                val format = SimpleDateFormat(pattern, Locale.US).apply {
                    isLenient = false
                    timeZone = TimeZone.getTimeZone("UTC")
                }
                val parsed = format.parse(value)
                if (parsed != null) return parsed.time
            } catch (_: Exception) { }
        }
        return null
    }

    private fun parseCoinLoreLevels(pageText: String, price: Double): PriceLevels {
        if (price <= 0.0) return PriceLevels()
        val frames = listOf("Hourly", "4-Hour", "Daily", "Weekly")
        val freshnessLimits = mapOf(
            "Hourly" to 2L * 60 * 60 * 1000,
            "4-Hour" to 8L * 60 * 60 * 1000,
            "Daily" to 36L * 60 * 60 * 1000,
            "Weekly" to 9L * 24 * 60 * 60 * 1000
        )
        val candidates = mutableListOf<CoinLoreLevel>()
        val frameDiagnostics = mutableListOf<String>()
        val frameDates = mutableMapOf<String, String>()
        var newestTimestamp = 0L
        var updatedAt = "Дата обновления не подтверждена"
        val rowPattern = Regex(
            """([SR][123])\s+\$([0-9,]+(?:\.[0-9]+)?)\s+([+-]?[0-9]+(?:\.[0-9]+)?%)\s+(Weak|Medium|Strong)\s+(\d+)"""
        )

        for (frame in frames) {
            val heading = "Bitcoin Support & Resistance Levels (" + frame + ")"
            val start = pageText.indexOf(heading, ignoreCase = true)
            if (start < 0) continue
            val endNearest = pageText.indexOf("Nearest levels:", start, ignoreCase = true)
            val endNextFrame = frames.asSequence()
                .filter { it != frame }
                .map { pageText.indexOf("Bitcoin Support & Resistance Levels (" + it + ")", start + heading.length, true) }
                .filter { it > start }
                .minOrNull() ?: -1
            val stampStart = if (endNearest >= 0) {
                pageText.indexOf("Levels as of", endNearest, ignoreCase = true)
            } else -1
            val end = when {
                stampStart >= 0 -> minOf(pageText.length, stampStart + 150)
                endNearest >= 0 -> minOf(pageText.length, endNearest + 120)
                endNextFrame > start -> endNextFrame
                else -> minOf(pageText.length, start + 1800)
            }
            val section = pageText.substring(start, end)

            val timeMatch = Regex("""Levels as of (.*?)(?:\s*·|\s+Nearest levels:|$)""", RegexOption.IGNORE_CASE)
                .find(section)
            val frameDate = timeMatch?.groupValues?.get(1)?.trim()
            val timestamp = frameDate?.let { parseCoinLoreTimestamp(it) }
            val now = System.currentTimeMillis()
            val maxAge = freshnessLimits[frame] ?: 0L
            val isFresh = timestamp != null &&
                timestamp <= now + 15 * 60 * 1000L &&
                now - timestamp <= maxAge
            if (timestamp != null && timestamp <= now + 15 * 60 * 1000L) {
                frameDates[frame] = frameDate ?: ""
                if (timestamp > newestTimestamp) {
                    newestTimestamp = timestamp
                    updatedAt = frameDate ?: updatedAt
                }
            }
            frameDiagnostics.add(
                frame + ": " + when {
                    timestamp == null -> "ДАТА НЕ РАСПОЗНАНА — исключён"
                    timestamp > now + 15 * 60 * 1000L -> "дата из будущего — исключён"
                    !isFresh -> "УСТАРЕЛ (" + frameDate + ") — исключён"
                    else -> "актуален (" + frameDate + ")"
                }
            )
            if (!isFresh) continue

            rowPattern.findAll(section).forEach { match ->
                val name = match.groupValues[1]
                val value = match.groupValues[2].replace(",", "").toDoubleOrNull() ?: return@forEach
                val strength = match.groupValues[4]
                val touches = match.groupValues[5].toIntOrNull() ?: 0
                if (!value.isFinite() || value <= 0.0) return@forEach
                val isSupport = name.startsWith("S")
                if ((isSupport && value < price) || (!isSupport && value > price)) {
                    candidates.add(CoinLoreLevel(name, value, frame, strength, touches))
                }
            }
        }

        data class Cluster(val items: MutableList<CoinLoreLevel>) {
            val minPrice: Double get() = items.minOf { it.price }
            val maxPrice: Double get() = items.maxOf { it.price }
            val weightedPrice: Double
                get() {
                    val weights = items.map { item ->
                        val strengthWeight = when (item.strength) {
                            "Strong" -> 2.0
                            "Medium" -> 1.4
                            else -> 1.0
                        }
                        val frameWeight = when (item.timeframe) {
                            "Hourly" -> 1.0
                            "4-Hour" -> 1.4
                            "Daily" -> 1.8
                            else -> 2.2
                        }
                        strengthWeight * frameWeight * (1.0 + kotlin.math.ln(1.0 + item.touches))
                    }
                    return items.mapIndexed { index, item -> item.price * weights[index] }.sum() /
                        weights.sum().coerceAtLeast(0.0001)
                }
        }

        fun makeClusters(side: List<CoinLoreLevel>): List<Cluster> {
            val result = mutableListOf<Cluster>()
            for (item in side.sortedBy { it.price }) {
                val last = result.lastOrNull()
                val threshold = item.price * 0.004
                if (last != null && item.price - last.maxPrice <= threshold) {
                    last.items.add(item)
                } else {
                    result.add(Cluster(mutableListOf(item)))
                }
            }
            return result
        }

        fun makeEvidence(cluster: Cluster): LevelEvidence {
            val details = cluster.items
                .groupBy { it.timeframe }
                .entries
                .sortedBy { frames.indexOf(it.key) }
                .joinToString("; ") { entry ->
                    entry.key + ": " + entry.value.joinToString(", ") { item ->
                        item.name + " " + formatPrice(item.price) +
                            " (" + item.strength + ", касаний " + item.touches + ")"
                    }
                }
            val strength = cluster.items.maxByOrNull {
                when (it.strength) {
                    "Strong" -> 3
                    "Medium" -> 2
                    else -> 1
                }
            }?.strength ?: "—"
            return LevelEvidence(
                sources = listOf("CoinLore"),
                details = details,
                strength = strength,
                touches = cluster.items.maxOfOrNull { it.touches } ?: 0,
                updatedAt = cluster.items.mapNotNull { frameDates[it.timeframe] }
                    .distinct().joinToString("; ").ifBlank { "Дата не подтверждена" }
            )
        }

        val supportClusters = makeClusters(candidates.filter { it.name.startsWith("S") })
            .filter { it.weightedPrice < price }
            .sortedByDescending { it.weightedPrice }
        val resistanceClusters = makeClusters(candidates.filter { it.name.startsWith("R") })
            .filter { it.weightedPrice > price }
            .sortedBy { it.weightedPrice }

        fun selected(clusters: List<Cluster>, index: Int): Pair<Double?, Pair<Double?, Double?>?> {
            val cluster = clusters.getOrNull(index) ?: return null to null
            val pad = cluster.weightedPrice * 0.001
            return cluster.weightedPrice to
                ((cluster.minPrice - pad).coerceAtLeast(0.0) to (cluster.maxPrice + pad))
        }

        // Keep the full distance profile from all fresh timeframes:
        // nearest, middle-distance and farthest real clusters.
        // This prevents three nearby hourly levels from crowding out weekly levels.
        fun selectDepthClusters(clusters: List<Cluster>): List<Cluster> {
            if (clusters.isEmpty()) return emptyList()
            val indexes = listOf(0, (clusters.size - 1) / 2, clusters.lastIndex).distinct()
            return indexes.map { clusters[it] }
        }
        val selectedSupports = selectDepthClusters(supportClusters)
        val selectedResistances = selectDepthClusters(resistanceClusters)
        val supports = (0..2).map { selected(selectedSupports, it) }
        val resistances = (0..2).map { selected(selectedResistances, it) }
        val evidence = mutableMapOf<String, LevelEvidence>()
        (0..2).forEach { index ->
            selectedSupports.getOrNull(index)?.let { evidence["S" + (index + 1)] = makeEvidence(it) }
            selectedResistances.getOrNull(index)?.let { evidence["R" + (index + 1)] = makeEvidence(it) }
        }

        return PriceLevels(
            s1 = supports[0].first, s2 = supports[1].first, s3 = supports[2].first,
            r1 = resistances[0].first, r2 = resistances[1].first, r3 = resistances[2].first,
            s1Low = supports[0].second?.first, s1High = supports[0].second?.second,
            s2Low = supports[1].second?.first, s2High = supports[1].second?.second,
            s3Low = supports[2].second?.first, s3High = supports[2].second?.second,
            r1Low = resistances[0].second?.first, r1High = resistances[0].second?.second,
            r2Low = resistances[1].second?.first, r2High = resistances[1].second?.second,
            r3Low = resistances[2].second?.first, r3High = resistances[2].second?.second,
            evidence = evidence,
            updatedAt = updatedAt,
            sourceDiagnostics = frameDiagnostics.joinToString("\n")
        )
    }


    private fun fetchFullSwingLevels(force: Boolean = false) {
        if (destroyed || selectedSymbol != "BTCUSDT") return
        val now = System.currentTimeMillis()
        if (fullSwingFetchInProgress || (!force && now - lastFullSwingFetchAt < 60L * 60L * 1000L)) return
        fullSwingFetchInProgress = true
        val request = Request.Builder().url("https://www.fullswing.ai/levels/bitcoin")
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 16; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36")
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("Cache-Control", "no-cache")
            .header("Referer", "https://www.fullswing.ai/")
            .build()
        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: java.io.IOException) {
                handler.post {
                    if (!destroyed) {
                        fullSwingStatus = "FullSwing: HTTP не получил таблицу; пробую браузерный режим"
                        startFullSwingWebViewFallback()
                    } else {
                        fullSwingFetchInProgress = false
                    }
                }
            }

            override fun onResponse(call: Call, response: Response) {
                var webViewFallbackStarted = false
                try {
                    response.use {
                        if (!it.isSuccessful) {
                            handler.post {
                                if (!destroyed) {
                                    fullSwingStatus = "FullSwing: HTTP " + it.code + "; пробую браузерный режим"
                                    startFullSwingWebViewFallback()
                                } else fullSwingFetchInProgress = false
                            }
                            webViewFallbackStarted = true
                            return
                        }
                        val html = it.body?.string().orEmpty()
                        val normalized = html
                            .replace(Regex("(?i)</t[dh]>"), " | ")
                            .replace(Regex("(?i)</tr>"), "\n")
                            .replace(Regex("(?i)</h[1-6]>"), "\n")
                            .replace("&dollar;", "$")
                            .replace("&#36;", "$")
                            .replace("\\u0024", "$")
                            .replace("\\u003c", "<")
                            .replace("\\u003e", ">")
                        @Suppress("DEPRECATION")
                        val renderedText = (if (Build.VERSION.SDK_INT >= 24)
                            Html.fromHtml(normalized, Html.FROM_HTML_MODE_LEGACY)
                        else Html.fromHtml(normalized)).toString()
                        val pageText = (if (Regex("""(Daily|Weekly|Monthly)\\s+(?:from\\s+)?\\d{4}-\\d{2}""", RegexOption.IGNORE_CASE)
                                .containsMatchIn(renderedText)) renderedText else normalized)
                            .replace(Regex("\\s+"), " ")
                        val referencePrice = currentPrice.takeIf { it > 0.0 } ?:
                            Regex("Price at update\\s*\\$([0-9,]+)", RegexOption.IGNORE_CASE)
                                .find(pageText)?.groupValues?.get(1)?.replace(",", "")?.toDoubleOrNull() ?: 0.0
                        val parsed = parseFullSwingLevels(pageText, referencePrice)
                        if (!hasAnyPriceLevel(parsed)) {
                            webViewFallbackStarted = true
                            handler.post {
                                if (!destroyed && selectedSymbol == "BTCUSDT") {
                                    fullSwingStatus = "FullSwing: сервер отдал оболочку страницы; загружаю таблицу через JavaScript"
                                    startFullSwingWebViewFallback()
                                } else fullSwingFetchInProgress = false
                            }
                        } else {
                            handler.post { finishFullSwingFetch(parsed, null) }
                        }
                    }
                } catch (e: Exception) {
                    handler.post {
                        if (!destroyed) {
                            fullSwingStatus = "FullSwing: ошибка HTML; пробую браузерный режим"
                            startFullSwingWebViewFallback()
                        } else fullSwingFetchInProgress = false
                    }
                    webViewFallbackStarted = true
                } finally {
                    if (!webViewFallbackStarted) {
                        handler.post {
                            if (fullSwingFetchInProgress && fullSwingWebView == null) {
                                fullSwingFetchInProgress = false
                                lastFullSwingFetchAt = System.currentTimeMillis()
                                rebuildExternalPriceLevels()
                            }
                        }
                    }
                }
            }
        })
    }

    // Получает уже отрисованный текст страницы. OkHttp видит только HTML-оболочку,
    // поэтому для этой страницы нужен настоящий JS-движок Android WebView.
    private fun startFullSwingWebViewFallback() {
        if (destroyed || selectedSymbol != "BTCUSDT") {
            fullSwingFetchInProgress = false
            return
        }
        fullSwingWebView?.let {
            try { it.stopLoading(); it.destroy() } catch (_: Exception) {}
        }
        val webView = WebView(this)
        fullSwingWebView = webView
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.settings.loadsImagesAutomatically = false
        webView.settings.blockNetworkImage = true
        webView.settings.allowFileAccess = false
        webView.settings.allowContentAccess = false
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String) {
                super.onPageFinished(view, url)
                if (view !== fullSwingWebView || destroyed) return
                pollFullSwingWebView(view, 0)
            }
        }
        webView.loadUrl("https://www.fullswing.ai/levels/bitcoin")
    }

    private fun pollFullSwingWebView(view: WebView, attempt: Int) {
        if (destroyed || view !== fullSwingWebView) return
        view.evaluateJavascript("(function(){return document.body ? document.body.innerText : '';})()") { encoded ->
            if (destroyed || view !== fullSwingWebView) return@evaluateJavascript
            val pageText = try {
                JSONArray("[" + encoded + "]").optString(0, "")
            } catch (_: Exception) { "" }
            val hasAllPeriods =
                Regex("""Daily\s+(?:from\s+)?\d{4}-\d{2}""", RegexOption.IGNORE_CASE).containsMatchIn(pageText) &&
                Regex("""Weekly\s+(?:from\s+)?\d{4}-\d{2}""", RegexOption.IGNORE_CASE).containsMatchIn(pageText) &&
                Regex("""Monthly\s+(?:from\s+)?\d{4}-\d{2}""", RegexOption.IGNORE_CASE).containsMatchIn(pageText)
            if (hasAllPeriods) {
                val parsed = parseFullSwingLevels(pageText.replace(Regex("\\s+"), " "), currentPrice)
                if (hasAnyPriceLevel(parsed)) {
                    finishFullSwingFetch(parsed, null)
                    return@evaluateJavascript
                }
            }
            if (attempt < 30) {
                handler.postDelayed({ pollFullSwingWebView(view, attempt + 1) }, 500L)
            } else {
                val reason = if (pageText.isBlank()) "WebView не получил текст страницы"
                    else "таблица не распознана; символов=" + pageText.length +
                        "; Daily=" + pageText.contains("Daily", true) +
                        "; Weekly=" + pageText.contains("Weekly", true) +
                        "; Monthly=" + pageText.contains("Monthly", true) +
                        "; начало=" + pageText.take(180) +
                        "; конец=" + pageText.takeLast(260)
                finishFullSwingFetch(null, "FullSwing DEBUG: " + reason)
            }
        }
    }

    private fun finishFullSwingFetch(parsed: PriceLevels?, error: String?) {
        handler.post {
            if (destroyed) return@post
            if (parsed != null && hasAnyPriceLevel(parsed)) {
                fullSwingPriceLevels = parsed
                fullSwingUpdatedAt = parsed.updatedAt.ifBlank { "—" }
                fullSwingStatus = "FullSwing: дневные/недельные/месячные уровни получены"
            } else if (!error.isNullOrBlank()) {
                fullSwingStatus = error
            }
            lastFullSwingFetchAt = System.currentTimeMillis()
            fullSwingFetchInProgress = false
            fullSwingWebView?.let {
                try { it.stopLoading(); it.destroy() } catch (_: Exception) {}
            }
            fullSwingWebView = null
            rebuildExternalPriceLevels()
        }
    }

    private fun parseFullSwingLevels(pageText: String, price: Double): PriceLevels {
        if (price <= 0.0) return PriceLevels(sourceDiagnostics = "FullSwing DEBUG: текущая цена недоступна")
        val dateMatch = Regex(
            """Updated\s+((?:(?:Monday|Tuesday|Wednesday|Thursday|Friday|Saturday|Sunday),?\s+)?(?:[A-Za-z]+\s+\d{1,2},?\s+\d{4}|\d{1,2}\s+[A-Za-z]+\s+\d{4}))""",
            RegexOption.IGNORE_CASE
        ).find(pageText)
        val updatedAt = dateMatch?.groupValues?.get(1) ?: ""
        val timestamp = updatedAt.takeIf { it.isNotBlank() }?.let { parseCoinLoreTimestamp(it) }
        val now = System.currentTimeMillis()
        if (timestamp == null)
            return PriceLevels(updatedAt = updatedAt, sourceDiagnostics = "FullSwing DEBUG: дата Updated не найдена/не распознана; текст: " + pageText.take(180))
        if (timestamp > now + 15L * 60_000L || now - timestamp > 48L * 60L * 60L * 1000L)
            return PriceLevels(updatedAt = updatedAt, sourceDiagnostics = "FullSwing DEBUG: дата устарела: " + updatedAt)
        data class Candidate(val value: Double, val frame: String, val label: String)
        val candidates = mutableListOf<Candidate>()
        // FullSwing may render the pivot table as separate HTML cells. Do not
        // depend on whitespace or on the percentage being attached to the Pivot cell.
        // Locate each tier row, then read its five dollar-denominated pivot values.
        // FullSwing's table can be flattened differently depending on the
        // server response. Accept optional "from" while requiring a tier + date.
        val tierMatches = Regex(
            """(Daily|Weekly|Monthly)\s+(?:from\s+)?(\d{4}-\d{2}(?:-\d{2})?)""",
            RegexOption.IGNORE_CASE
        ).findAll(pageText).toList()
        if (tierMatches.isEmpty())
            return PriceLevels(updatedAt = updatedAt, sourceDiagnostics =
                "FullSwing DEBUG: таблица Daily/Weekly/Monthly не найдена в HTML/JSON; дата=" +
                    updatedAt + "; получено символов=" + pageText.length +
                    "; фрагмент: " + pageText.take(320))
        val labels = listOf("S2", "S1", "Pivot", "R1", "R2")
        tierMatches.forEachIndexed { index, tier ->
            val rowStart = tier.range.last + 1
            val rowEnd = tierMatches.getOrNull(index + 1)?.range?.first ?: pageText.length
            val rowText = pageText.substring(rowStart, rowEnd)
            val values = Regex("""\$\s*([0-9][0-9,]*(?:\.[0-9]+)?)""")
                .findAll(rowText)
                .mapNotNull { it.groupValues[1].replace(",", "").toDoubleOrNull() }
                .filter { it.isFinite() && it > 0.0 }
                .toList()
            if (values.size >= 5) {
                for (i in 0..4) {
                    val value = values[i]
                    if (value != price)
                        candidates.add(Candidate(value, tier.groupValues[1] + " from " + tier.groupValues[2], labels[i]))
                }
            }
        }
        fun selectPeriodTiers(input: List<Candidate>, support: Boolean): List<Candidate> {
            val ordered = if (support) input.sortedByDescending { it.value } else input.sortedBy { it.value }
            val chosen = mutableListOf<Candidate>()
            for (period in listOf("Daily", "Weekly", "Monthly")) {
                val next = ordered.firstOrNull { it !in chosen && it.frame.startsWith(period, ignoreCase = true) }
                if (next != null) chosen.add(next)
            }
            // Если источник не дал отдельный период, берём следующий реальный уровень,
            // но никогда не дублируем уже выбранную цену.
            for (candidate in ordered) {
                if (chosen.size >= 3) break
                if (chosen.none { abs(it.value - candidate.value) < 0.000001 }) chosen.add(candidate)
            }
            // The source may list Daily/Weekly/Monthly in any price order.
            // Sort by actual distance from spot so S1/R1 are always nearest.
            return if (support) chosen.take(3).sortedByDescending { it.value }
                else chosen.take(3).sortedBy { it.value }
        }
        val supports = selectPeriodTiers(candidates.filter { it.value < price }, true)
        val resistances = selectPeriodTiers(candidates.filter { it.value > price }, false)
        if (candidates.isEmpty())
            return PriceLevels(updatedAt = updatedAt, sourceDiagnostics = "FullSwing DEBUG: строки найдены (" + tierMatches.size + "), но долларовые значения не извлечены; текст: " + pageText.take(260))
        if (supports.isEmpty() && resistances.isEmpty())
            return PriceLevels(updatedAt = updatedAt, sourceDiagnostics = "FullSwing DEBUG: найдено значений=" + candidates.size + ", но все вне цены " + formatPrice(price))
        val evidence = mutableMapOf<String, LevelEvidence>()
        fun add(name: String, c: Candidate) {
            evidence[name] = LevelEvidence(
                sources = listOf("FullSwing AI"),
                details = c.frame + " " + c.label + ": " + formatPrice(c.value) + "; закрытые свечи источника.",
                strength = if (c.frame.startsWith("Weekly", true) || c.frame.startsWith("Monthly", true)) "Strong" else "Medium",
                updatedAt = updatedAt
            )
        }
        supports.forEachIndexed { i, c -> add("S" + (i + 1), c) }
        resistances.forEachIndexed { i, c -> add("R" + (i + 1), c) }
        return PriceLevels(s1=supports.getOrNull(0)?.value,s2=supports.getOrNull(1)?.value,s3=supports.getOrNull(2)?.value,
            r1=resistances.getOrNull(0)?.value,r2=resistances.getOrNull(1)?.value,r3=resistances.getOrNull(2)?.value,
            evidence=evidence,updatedAt=updatedAt,sourceDiagnostics="FullSwing: актуальные дневные/недельные/месячные Pivot Points")
    }

    private fun rebuildExternalPriceLevels() {
        if (selectedSymbol != "BTCUSDT" || currentPrice <= 0.0) return
        if (coinLoreFetchInProgress || fullSwingFetchInProgress) return
        val price = currentPrice
        data class Candidate(val value: Double,val low: Double?,val high: Double?,val evidence: LevelEvidence,val source: String)
        val supports = mutableListOf<Candidate>()
        val resistances = mutableListOf<Candidate>()
        fun collect(p: PriceLevels, source: String) {
            listOf(Triple("S1",p.s1,p.s1Low to p.s1High),Triple("S2",p.s2,p.s2Low to p.s2High),
                Triple("S3",p.s3,p.s3Low to p.s3High),Triple("R1",p.r1,p.r1Low to p.r1High),
                Triple("R2",p.r2,p.r2Low to p.r2High),Triple("R3",p.r3,p.r3Low to p.r3High)).forEach { (name,v,bounds) ->
                if (v == null || !v.isFinite() || v <= 0.0 || v == price) return@forEach
                val ev = p.evidence[name] ?: LevelEvidence(sources=listOf(source),details=source+" "+name+" "+formatPrice(v),strength="Medium",updatedAt=p.updatedAt)
                val c = Candidate(v,bounds.first,bounds.second,ev,source)
                if (v < price) supports.add(c) else resistances.add(c)
            }
        }
        collect(coinLorePriceLevels,"CoinLore"); collect(fullSwingPriceLevels,"FullSwing AI")
        data class Cluster(val items: MutableList<Candidate>) {
            val value: Double get() {
                val w=items.map { (when(it.evidence.strength){"Strong"->2.0;"Medium"->1.4;else->1.0}) * if(it.source=="FullSwing AI") 1.2 else 1.0 }
                return items.mapIndexed { i,c -> c.value*w[i] }.sum()/w.sum().coerceAtLeast(0.001)
            }
            val low: Double get()=(items.mapNotNull{it.low}+items.map{it.value}).minOrNull()!!
            val high: Double get()=(items.mapNotNull{it.high}+items.map{it.value}).maxOrNull()!!
            val evidence: LevelEvidence get() {
                val src=items.flatMap{it.evidence.sources}.distinct()
                return LevelEvidence(sources=src,details=items.joinToString("\\n"){it.evidence.details},
                    strength=if(src.size>=2||items.any{it.evidence.strength=="Strong"})"Strong" else items.first().evidence.strength,
                    touches=items.sumOf{it.evidence.touches}.coerceAtMost(30),
                    updatedAt=items.map{it.evidence.updatedAt}.filter{it.isNotBlank()}.distinct().joinToString("; "))
            }
        }
        fun makeClusters(input:List<Candidate>,descending:Boolean):List<Cluster>{
            val sorted=if(descending)input.sortedByDescending{it.value}else input.sortedBy{it.value}
            val out=mutableListOf<Cluster>()
            sorted.forEach { c ->
                val last=out.lastOrNull()
                if(last!=null && abs(c.value-last.value)/last.value.coerceAtLeast(1.0)<=0.0040) last.items.add(c)
                else out.add(Cluster(mutableListOf(c)))
            }
            return out
        }
        // Select by distance, not by the source's S1/S2/S3 label or timeframe.
        // S1/R1 = nearest; S2/R2 = middle-distance; S3/R3 = farthest available.
        // Candidate prices remain weighted averages of independent sources inside each cluster.
        fun chooseDistanceTiers(input: List<Cluster>, descending: Boolean): List<Cluster> {
            val ordered = if (descending) input.sortedByDescending { it.value } else input.sortedBy { it.value }
            if (ordered.isEmpty()) return emptyList()
            val indexes = listOf(0, (ordered.size - 1) / 2, ordered.lastIndex).distinct()
            return indexes.map { ordered[it] }
        }
        val s=chooseDistanceTiers(makeClusters(supports,true),true)
        val r=chooseDistanceTiers(makeClusters(resistances,false),false)
        val v=mutableMapOf<String,Double?>(); val lo=mutableMapOf<String,Double?>(); val hi=mutableMapOf<String,Double?>()
        val ev=mutableMapOf<String,LevelEvidence>()
        fun put(n:String,c:Cluster?){if(c!=null){v[n]=c.value;lo[n]=c.low;hi[n]=c.high;ev[n]=c.evidence}}
        s.forEachIndexed{i,c->put("S"+(i+1),c)};r.forEachIndexed{i,c->put("R"+(i+1),c)}
        externalPriceLevels=PriceLevels(s1=v["S1"],s2=v["S2"],s3=v["S3"],r1=v["R1"],r2=v["R2"],r3=v["R3"],
            s1Low=lo["S1"],s1High=hi["S1"],s2Low=lo["S2"],s2High=hi["S2"],s3Low=lo["S3"],s3High=hi["S3"],
            r1Low=lo["R1"],r1High=hi["R1"],r2Low=lo["R2"],r2High=hi["R2"],r3Low=lo["R3"],r3High=hi["R3"],
            evidence=ev,updatedAt=listOf(coinLorePriceLevels.updatedAt,fullSwingPriceLevels.updatedAt).filter{it.isNotBlank()}.distinct().joinToString(" / "),
            sourceDiagnostics=listOf(coinLorePriceLevels.sourceDiagnostics,fullSwingPriceLevels.sourceDiagnostics).filter{it.isNotBlank()}.joinToString("\\n"))
        dataExecutor.execute { if(!destroyed&&selectedSymbol=="BTCUSDT") applyExternalLevelConfirmations() }
    }

    /**
     * Внешняя аналитика задаёт все шесть исходных уровней.
     * Биржевые свечи и Pivot Points могут только уточнить цену рядом
     * с внешним ориентиром; самостоятельно создавать S1-S3/R1-R3 им нельзя.
     * Публикация выполняется не чаще одного раза в час.
     */
    private fun applyExternalLevelConfirmations() {
        if (destroyed || selectedSymbol != "BTCUSDT") return
        val now = System.currentTimeMillis()
        val hourMs = 60L * 60L * 1000L
        val old = activePriceLevels
        if (hasAnyPriceLevel(old) && frozenPriceLevelsAt > 0L &&
            now - frozenPriceLevelsAt < hourMs) return

        val base = externalPriceLevels
        val price = currentPrice
        if (price <= 0.0 || !hasAnyPriceLevel(base)) return

        data class MarketPoint(
            val price: Double,
            val support: Boolean,
            val source: String,
            val frame: String,
            val detail: String,
            val weight: Double
        )
        val marketPoints = mutableListOf<MarketPoint>()

        fun addMarket(value: Double, source: String, frame: String, detail: String, weight: Double) {
            if (!value.isFinite() || value <= 0.0) return
            val support = value < price
            if (value == price) return
            marketPoints.add(MarketPoint(value, support, source, frame, detail, weight.coerceAtLeast(0.1)))
        }

        val timeframeWeights = mapOf(
            "1m" to 0.25, "5m" to 0.4, "15m" to 0.7, "1h" to 1.0,
            "4h" to 1.5, "1d" to 2.0, "1w" to 2.7, "1M" to 3.2
        )
        fun collectSwings(source: String, frame: String, bars: List<Candle>) {
            if (bars.size < 5) return
            val weight = timeframeWeights[frame] ?: 1.0
            for (i in 2 until bars.size - 2) {
                val candle = bars[i]
                val isLow = candle.low <= bars[i - 1].low &&
                    candle.low <= bars[i - 2].low &&
                    candle.low < bars[i + 1].low &&
                    candle.low < bars[i + 2].low
                val isHigh = candle.high >= bars[i - 1].high &&
                    candle.high >= bars[i - 2].high &&
                    candle.high > bars[i + 1].high &&
                    candle.high > bars[i + 2].high
                if (isLow) addMarket(candle.low, source, frame, "Swing 2+2", weight)
                if (isHigh) addMarket(candle.high, source, frame, "Swing 2+2", weight)
            }
        }
        timeframeCandles.toMap().forEach { (frame, bars) ->
            collectSwings("Binance", frame, bars)
        }
        crossExchangeCandles.toMap().forEach { (venue, frames) ->
            frames.toMap().forEach { (frame, bars) ->
                collectSwings(venue, frame, bars)
            }
        }

        // Pivot Points предыдущих закрытых дневных/недельных свечей —
        // только подтверждение и уточнение уже опубликованного внешнего уровня.
        fun collectPivots(source: String, frame: String, bars: List<Candle>) {
            if (bars.size < 2) return
            val previous = bars[bars.lastIndex - 1]
            val pivot = (previous.high + previous.low + previous.close) / 3.0
            val range = previous.high - previous.low
            val supports = listOf(
                2.0 * pivot - previous.high,
                pivot - range,
                previous.low - 2.0 * (previous.high - pivot)
            )
            val resistances = listOf(
                2.0 * pivot - previous.low,
                pivot + range,
                previous.high + 2.0 * (pivot - previous.low)
            )
            supports.forEachIndexed { index, value ->
                addMarket(value, "$source Pivot Points", frame, "Floor S${index + 1}", if (frame == "1w") 3.2 else 2.4)
            }
            resistances.forEachIndexed { index, value ->
                addMarket(value, "$source Pivot Points", frame, "Floor R${index + 1}", if (frame == "1w") 3.2 else 2.4)
            }
        }
        timeframeCandles.toMap().forEach { (frame, bars) ->
            if (frame == "1d" || frame == "1w") collectPivots("Binance", frame, bars)
        }
        crossExchangeCandles.toMap().forEach { (venue, frames) ->
            listOf("1d", "1w").forEach { frame ->
                frames[frame]?.let { collectPivots(venue, frame, it) }
            }
        }

        val values = mutableMapOf<String, Double?>()
        val zones = mutableMapOf<String, Pair<Double?, Double?>>()
        val evidence = mutableMapOf<String, LevelEvidence>()
        levelStrengths.clear()

        fun externalValue(name: String): Double? = when (name) {
            "S1" -> base.s1; "S2" -> base.s2; "S3" -> base.s3
            "R1" -> base.r1; "R2" -> base.r2; else -> base.r3
        }
        fun externalZone(name: String): Pair<Double?, Double?> = when (name) {
            "S1" -> base.s1Low to base.s1High
            "S2" -> base.s2Low to base.s2High
            "S3" -> base.s3Low to base.s3High
            "R1" -> base.r1Low to base.r1High
            "R2" -> base.r2Low to base.r2High
            else -> base.r3Low to base.r3High
        }

        val matchTolerance = 0.006 // допустимое совпадение с внешней зоной, не расстояние между уровнями
        for (name in listOf("S1", "S2", "S3", "R1", "R2", "R3")) {
            val anchor = externalValue(name)
            val previousValue = when (name) {
                "S1" -> old.s1; "S2" -> old.s2; "S3" -> old.s3
                "R1" -> old.r1; "R2" -> old.r2; else -> old.r3
            }
            // При отсутствии свежего внешнего значения не придумываем замену:
            // сохраняем уже опубликованную отметку.
            if (anchor == null || !anchor.isFinite() || anchor <= 0.0) {
                values[name] = previousValue
                val oldZone = when (name) {
                    "S1" -> old.s1Low to old.s1High; "S2" -> old.s2Low to old.s2High
                    "S3" -> old.s3Low to old.s3High; "R1" -> old.r1Low to old.r1High
                    "R2" -> old.r2Low to old.r2High; else -> old.r3Low to old.r3High
                }
                zones[name] = oldZone
                evidence[name] = old.evidence[name] ?: LevelEvidence()
                if (previousValue != null) levelStrengths[name] = 50
                continue
            }

            val isSupport = name.startsWith("S")
            val matching = marketPoints.filter { point ->
                point.support == isSupport &&
                    abs(point.price - anchor) / anchor <= matchTolerance
            }
            val externalEvidence = base.evidence[name] ?: LevelEvidence()
            val externalWeight = when (externalEvidence.strength) {
                "Strong" -> 5.0
                "Medium" -> 3.5
                else -> 2.5
            } + externalEvidence.touches.coerceAtMost(10) * 0.2

            val rawMarketWeight = matching.sumOf { it.weight }
            val appliedMarketWeight = rawMarketWeight.coerceAtMost(externalWeight)
            val marketAverage = if (rawMarketWeight > 0.0) {
                matching.sumOf { it.price * it.weight } / rawMarketWeight
            } else anchor
            // Даже при большом количестве свечных совпадений внешний ориентир
            // сохраняет не менее половины веса итоговой цены.
            val refinedPrice = if (matching.isEmpty()) anchor else
                (anchor * externalWeight + marketAverage * appliedMarketWeight) /
                    (externalWeight + appliedMarketWeight).coerceAtLeast(0.001)

            val externalBounds = externalZone(name)
            val allPrices = matching.map { it.price } + listOfNotNull(externalBounds.first, anchor, externalBounds.second)
            val low = allPrices.minOrNull()
            val high = allPrices.maxOrNull()
            values[name] = refinedPrice
            zones[name] = low to high

            val marketSources = matching.map { it.source }.distinct()
            val sourceList = (externalEvidence.sources.ifEmpty { listOf("Внешний источник") } + marketSources).distinct()
            val marketDetails = matching.groupBy { it.source + " " + it.frame }
                .entries.joinToString("\n") { entry ->
                    entry.key + ": " + entry.value.joinToString("; ") {
                        it.detail + " (" + formatPrice(it.price) + ")"
                    }
                }
            val details = buildString {
                append(externalEvidence.details.ifBlank { "Внешний аналитический уровень" })
                if (marketDetails.isNotBlank()) {
                    append("\nБиржевая проверка и уточнение:\n").append(marketDetails)
                } else {
                    append("\nСовпадающая рыночная зона не найдена; сохранена внешняя цена без сдвига.")
                }
            }
            evidence[name] = LevelEvidence(
                sources = sourceList,
                details = details,
                strength = when {
                    marketSources.size >= 3 -> "Strong"
                    marketSources.size >= 1 -> "Medium"
                    else -> externalEvidence.strength.ifBlank { "Weak" }
                },
                touches = externalEvidence.touches,
                updatedAt = externalEvidence.updatedAt.ifBlank { base.updatedAt }
            )
            levelStrengths[name] = (42 + marketSources.size * 10 +
                matching.size.coerceAtMost(8) * 2 +
                externalEvidence.touches.coerceAtMost(8)).coerceIn(35, 95)
        }

        // Ликвидность стакана подтверждает/ослабляет доверие, но не перемещает цену уровня.
        for (name in listOf("S1", "S2", "S3", "R1", "R2", "R3")) {
            val zone = zones[name] ?: continue
            val low = zone.first ?: continue
            val high = zone.second ?: continue
            val support = name.startsWith("S")
            val bands = if (support) latestBidBands else latestAskBands
            val matchingBands = bands.filter { it.high >= low && it.low <= high }
            if (matchingBands.isNotEmpty()) {
                val venues = matchingBands.map { it.venue }.distinct().size
                val persistence = matchingBands.maxOfOrNull { it.ageMs } ?: 0L
                val bonus = ((venues - 1).coerceAtLeast(0) * 2 +
                    (persistence / 30_000L).coerceIn(0L, 3L).toInt()).coerceAtMost(8)
                levelStrengths[name] = ((levelStrengths[name] ?: 50) + bonus).coerceAtMost(99)
                val oldEvidence = evidence[name] ?: LevelEvidence()
                evidence[name] = oldEvidence.copy(
                    sources = (oldEvidence.sources + "LiquidityMapper (подтверждение стаканом)").distinct(),
                    details = oldEvidence.details +
                        "\nСтакан: подтверждение на биржах $venues; устойчивость ${persistence / 1000L} сек. Цена уровня стаканом не изменялась."
                )
            }
        }

        val updated = PriceLevels(
            s1 = values["S1"], s2 = values["S2"], s3 = values["S3"],
            r1 = values["R1"], r2 = values["R2"], r3 = values["R3"],
            s1Low = zones["S1"]?.first, s1High = zones["S1"]?.second,
            s2Low = zones["S2"]?.first, s2High = zones["S2"]?.second,
            s3Low = zones["S3"]?.first, s3High = zones["S3"]?.second,
            r1Low = zones["R1"]?.first, r1High = zones["R1"]?.second,
            r2Low = zones["R2"]?.first, r2High = zones["R2"]?.second,
            r3Low = zones["R3"]?.first, r3High = zones["R3"]?.second,
            evidence = evidence,
            updatedAt = base.updatedAt,
            sourceDiagnostics = buildString {
                append(base.sourceDiagnostics)
                append("\nМодель уровней: внешние значения CoinLore — исходные ориентиры.")
                append("\nБиржевые свечи и Pivot Points только уточняют внешнюю цену при совпадении в пределах 0,6%; самостоятельные уровни из них не создаются.")
                append("\nФиксация: публикация раз в 60 минут; между публикациями уровни неподвижны.")
                append("\nВыбор глубины: S1/R1 — ближайшие; S2/R2 — средние; S3/R3 — самые дальние доступные внешние зоны.") 
                append("\nПроцентных ограничений расстояния между S1/S2/S3 и R1/R2/R3 нет.")
                append("\nРыночных совпадений: ").append(marketPoints.size)
                append("; другие биржи: ").append(crossExchangeStatus)
                append("\nСтакан: bid/ask зон ").append(latestBidBands.size).append("/").append(latestAskBands.size)
                append("\nВыбранные внешние уровни: ")
                append(listOf("S1", "S2", "S3", "R1", "R2", "R3").joinToString("; ") {
                    it + " " + formatPrice(values[it]) +
                        (if (values[it] != null && externalValue(it) != null &&
                            abs(values[it]!! - externalValue(it)!!) > 0.01) " (уточнён рынком)" else "")
                })
            }
        )

        if (!hasAnyPriceLevel(updated)) return
        // Единственная точка публикации и фиксации новых уровней.
        frozenPriceLevelsAt = now
        activePriceLevels = updated
        saveFrozenPriceLevels(updated)
        handler.post {
            if (!destroyed && selectedSymbol == "BTCUSDT") {
                showSupportResistance(updated)
            }
        }
    }

    /**
     * Сохраняет уже опубликованные уровни между запусками приложения.
     * Смена цены сама по себе не изменяет эти значения.
     */
    private fun loadFrozenPriceLevels(): PriceLevels? {
        frozenPriceLevelsAt = 0L
        if (selectedSymbol != "BTCUSDT") return null
        val raw = preferences.getString("frozen_btc_levels_v2", null) ?: return null
        return try {
            val obj = JSONObject(raw)
            fun number(key: String): Double? {
                val value = obj.optDouble(key, Double.NaN)
                return value.takeIf { it.isFinite() && it > 0.0 }
            }
            frozenPriceLevelsAt = obj.optLong("frozenAt", 0L).takeIf { it > 0L } ?: System.currentTimeMillis()
            val savedEvidence = obj.optJSONObject("evidence")
            val restoredEvidence = mutableMapOf<String, LevelEvidence>()
            listOf("S1", "S2", "S3", "R1", "R2", "R3").forEach { name ->
                val item = savedEvidence?.optJSONObject(name) ?: return@forEach
                val sourceArray = item.optJSONArray("sources") ?: JSONArray()
                val sources = (0 until sourceArray.length()).mapNotNull { index ->
                    sourceArray.optString(index).takeIf { it.isNotBlank() }
                }
                restoredEvidence[name] = LevelEvidence(
                    sources = sources,
                    details = item.optString("details", ""),
                    strength = item.optString("strength", "—"),
                    touches = item.optInt("touches", 0),
                    updatedAt = item.optString("updatedAt", "")
                )
            }
            val restored = PriceLevels(
                s1 = number("s1"), s2 = number("s2"), s3 = number("s3"),
                r1 = number("r1"), r2 = number("r2"), r3 = number("r3"),
                s1Low = number("s1Low"), s1High = number("s1High"),
                s2Low = number("s2Low"), s2High = number("s2High"),
                s3Low = number("s3Low"), s3High = number("s3High"),
                r1Low = number("r1Low"), r1High = number("r1High"),
                r2Low = number("r2Low"), r2High = number("r2High"),
                r3Low = number("r3Low"), r3High = number("r3High"),
                evidence = restoredEvidence,
                updatedAt = obj.optString("updatedAt", ""),
                sourceDiagnostics = "Восстановлены сохранённые уровни и данные подтверждений; фиксация действует до следующего часового пересчёта."
            )
            // Однократно мигрируем старое сохранение без отметки времени.
            saveFrozenPriceLevels(restored)
            restored
        } catch (_: Exception) {
            null
        }
    }

    private fun saveFrozenPriceLevels(levels: PriceLevels) {
        if (selectedSymbol != "BTCUSDT" || !hasAnyPriceLevel(levels)) return
        try {
            val obj = JSONObject()
            fun putNumber(key: String, value: Double?) {
                obj.put(key, if (value != null && value.isFinite() && value > 0.0) value else JSONObject.NULL)
            }
            putNumber("s1", levels.s1); putNumber("s2", levels.s2); putNumber("s3", levels.s3)
            putNumber("r1", levels.r1); putNumber("r2", levels.r2); putNumber("r3", levels.r3)
            putNumber("s1Low", levels.s1Low); putNumber("s1High", levels.s1High)
            putNumber("s2Low", levels.s2Low); putNumber("s2High", levels.s2High)
            putNumber("s3Low", levels.s3Low); putNumber("s3High", levels.s3High)
            putNumber("r1Low", levels.r1Low); putNumber("r1High", levels.r1High)
            putNumber("r2Low", levels.r2Low); putNumber("r2High", levels.r2High)
            putNumber("r3Low", levels.r3Low); putNumber("r3High", levels.r3High)
            obj.put("updatedAt", levels.updatedAt)
            obj.put("frozenAt", frozenPriceLevelsAt.takeIf { it > 0L } ?: System.currentTimeMillis())
            val evidenceJson = JSONObject()
            levels.evidence.forEach { (name, item) ->
                val itemJson = JSONObject()
                itemJson.put("sources", JSONArray(item.sources))
                itemJson.put("details", item.details)
                itemJson.put("strength", item.strength)
                itemJson.put("touches", item.touches)
                itemJson.put("updatedAt", item.updatedAt)
                evidenceJson.put(name, itemJson)
            }
            obj.put("evidence", evidenceJson)
            preferences.edit().putString("frozen_btc_levels_v2", obj.toString()).apply()
        } catch (_: Exception) {
        }
    }

    private fun hasAnyPriceLevel(levels: PriceLevels): Boolean =
        levels.s1 != null || levels.s2 != null || levels.s3 != null ||
            levels.r1 != null || levels.r2 != null || levels.r3 != null

    private fun showLevelSourcesDialog() {
        val levels = activePriceLevels
        val names = listOf("R1", "R2", "R3", "S1", "S2", "S3")
        val builder = StringBuilder()
        builder.append("Внешние аналитические источники: CoinLore + FullSwing AI.\n")
        builder.append("Выбор: ближайшие реальные зоны; совпадения объединяются в пределах 0,25%, фиксированного шага между уровнями нет.\n")
        builder.append("Правило публикации: уровни фиксируются на 60 минут; цена и новые свечи не двигают их внутри часа.\n")
        builder.append("Последняя распознанная дата CoinLore: ")
            .append(levels.updatedAt.ifBlank { coinLoreUpdatedAt })
            .append("\n")
        builder.append("Свежесть по периодам (проверка перед расчётом):\n")
            .append(levels.sourceDiagnostics.ifBlank { "Проверка ещё не выполнена" })
            .append("\n")
        builder.append("Состояние: ").append(coinLoreStatus).append("\n")
        builder.append("FullSwing: ").append(fullSwingStatus).append("; обновление: ").append(fullSwingUpdatedAt).append("\n")
        builder.append("Биржи стаканов: ").append(liquidityVenueDiagnostics).append("\n")
        builder.append("История свечей: Binance + ").append(crossExchangeStatus).append("\n")
        builder.append("Сигнал закрепления 1H/4H: ").append(confirmationStatusText).append("\n")
        builder.append("\n").append(forecastLearningDiagnostics()).append("\n\n")
        builder.append("Методы подтверждения: Full Swing (свинги 2+2), Classic Pivot Points (по предыдущим закрытым дневным/недельным свечам).\n\n")

        names.forEach { name ->
            val value = when (name) {
                "R1" -> levels.r1
                "R2" -> levels.r2
                "R3" -> levels.r3
                "S1" -> levels.s1
                "S2" -> levels.s2
                else -> levels.s3
            }
            val item = levels.evidence[name]
            builder.append(name).append(": ").append(formatPrice(value)).append("\n")
            if (value == null) {
                builder.append("Нет рассчитанной цены уровня\n\n")
            } else if (item == null || (item.sources.isEmpty() && item.details.isBlank())) {
                builder.append("Данные подтверждения отсутствуют в старом сохранении. Ожидается повторная проверка CoinLore, FullSwing и рыночной структуры.\n\n")
            } else {
                builder.append("Подтверждений: ").append(item.sources.size).append("\n")
                if (item.sources.isNotEmpty()) {
                    builder.append("Источники: ").append(item.sources.joinToString(", ")).append("\n")
                    builder.append("Сила уровня: ").append(item.strength)
                        .append("; касаний: ").append(item.touches).append("\n")
                    builder.append(item.details).append("\n\n")
                } else {
                    builder.append(item.details).append("\n\n")
                }
            }
        }
        builder.append(
            "CoinLore и FullSwing AI дают внешние ориентиры. Binance, Bybit и OKX подтверждают их рыночной структурой. Стакан влияет на оценку подтверждения, но не перемещает цену. Новые уровни публикуются только при часовом обновлении."
        )

        val content = TextView(this).apply {
            text = builder.toString()
            textSize = 13f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.rgb(18, 18, 18))
            setPadding(dp(18), dp(8), dp(18), dp(8))
            // Позволяет выделять и копировать диагностику и уровни долгим нажатием.
            setTextIsSelectable(true)
            isLongClickable = true
            linksClickable = true
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Источники ценовых уровней")
            .setView(android.widget.ScrollView(this).apply {
                setBackgroundColor(Color.rgb(18, 18, 18))
                addView(content)
            })
            .setPositiveButton("Закрыть", null)
            .create()
        dialog.setOnShowListener {
            dialog.window?.setBackgroundDrawableResource(android.R.color.black)
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(Color.rgb(0, 190, 160))
        }
        dialog.show()
    }


    private fun readForecastJournal(): JSONArray = try {
        JSONArray(preferences.getString(forecastLearningKey, "[]") ?: "[]")
    } catch (_: Exception) { JSONArray() }

    // Keep every unfinished forecast until its full horizon can be evaluated.
    // Retain the newest 5,000 completed records for stable long-term calibration.
    private fun trimLearningJournal(journal: JSONArray): JSONArray {
        val completedIndices = (0 until journal.length()).filter { index ->
            journal.optJSONObject(index)?.optBoolean("evaluated", false) == true
        }
        val firstCompletedToKeep = completedIndices
            .dropLast(5_000)
            .lastOrNull()?.plus(1) ?: 0
        val trimmed = JSONArray()
        for (i in 0 until journal.length()) {
            val item = journal.optJSONObject(i) ?: continue
            if (!item.optBoolean("evaluated", false) || i >= firstCompletedToKeep) {
                trimmed.put(item)
            }
        }
        return trimmed
    }

    private fun saveForecastJournal(journal: JSONArray) {
        preferences.edit()
            .putString(forecastLearningKey, trimLearningJournal(journal).toString())
            .apply()
    }

    private fun evaluatePendingForecasts() {
        synchronized(ForecastJournalLock) {
            val journal = readForecastJournal()
            if (journal.length() == 0) return
            val now = System.currentTimeMillis()
            var changed = false
            for (i in 0 until journal.length()) {
                val item = journal.optJSONObject(i) ?: continue
                if (item.optBoolean("evaluated", false) || item.optString("symbol") != selectedSymbol) continue
                val horizonIndex = item.optInt("horizonIndex", -1)
                val timeframe = forecastTimeframes.getOrNull(horizonIndex) ?: continue
                val intervalMillis = forecastTimeframeMillis.getOrNull(horizonIndex) ?: continue
                val createdAt = item.optLong("createdAt", 0L)
                val expiryAt = item.optLong("expiryAt", Long.MAX_VALUE)
                if (createdAt <= 0L || now < expiryAt) continue
                val low = item.optDouble("zoneLow", item.optDouble("level", 0.0))
                val high = item.optDouble("zoneHigh", item.optDouble("level", 0.0))
                if (low <= 0.0 || high < low) continue
                val history = timeframeCandles[timeframe]?.toList()?.sortedBy { it.time } ?: continue
                val deadlineBar = history.firstOrNull {
                    it.time >= createdAt && it.time + intervalMillis >= expiryAt &&
                        it.time + intervalMillis <= now
                } ?: continue
                val cutoff = deadlineBar.time + intervalMillis
                val window = history.filter {
                    it.time >= createdAt && it.time + intervalMillis <= cutoff &&
                        it.time + intervalMillis <= now
                }
                if (window.isEmpty()) continue

                val support = item.optBoolean("support", false)
                val breakBoundary = if (support) low * 0.9985 else high * 1.0015
                val continuationBoundary = if (support) low * 0.9955 else high * 1.0045
                val reentryBoundary = if (support) low * 1.0005 else high * 0.9995
                var confirmationIndex = -1
                for (j in 0 until window.lastIndex) {
                    val firstCloseBeyond = if (support) window[j].close <= breakBoundary
                        else window[j].close >= breakBoundary
                    val secondCloseBeyond = if (support) window[j + 1].close <= breakBoundary
                        else window[j + 1].close >= breakBoundary
                    if (firstCloseBeyond && secondCloseBeyond) {
                        confirmationIndex = j + 1
                        break
                    }
                }

                var outcome: Boolean? = null
                var outcomeReason = "no_confirmed_break"
                if (confirmationIndex >= 0) {
                    outcome = false
                    outcomeReason = "confirmed_break_no_follow_through"
                    for (j in confirmationIndex + 1 until window.size) {
                        val continued = if (support) window[j].low <= continuationBoundary
                            else window[j].high >= continuationBoundary
                        val reentered = if (support) window[j].close >= reentryBoundary
                            else window[j].close <= reentryBoundary
                        if (continued) {
                            outcome = true
                            outcomeReason = "confirmed_break_continued"
                            break
                        }
                        if (reentered) {
                            outcome = false
                            outcomeReason = "confirmed_break_failed_reentry"
                            break
                        }
                    }
                }

                item.put("evaluated", true)
                item.put("evaluatedAt", now)
                item.put("outcomeBreak", outcome ?: JSONObject.NULL)
                item.put("outcomeReason", outcomeReason)
                item.put("outcomePrice", window.last().close)
                item.put("evaluationMethod", "two_closed_candles_then_continuation")
                changed = true
            }
            if (changed) saveForecastJournal(journal)
        }
    }

    // Independent calibration for each exact level (S1/S2/S3/R1/R2/R3)
    // and forecast horizon. Neutral outcomes are excluded from the sample.
    private fun calibratedProbability(raw: Double, horizonIndex: Int, levelName: String): Double {
        val journal = readForecastJournal()
        var count = 0
        var residualSum = 0.0
        val support = levelName.startsWith("S")
        for (i in 0 until journal.length()) {
            val item = journal.optJSONObject(i) ?: continue
            if (!item.optBoolean("evaluated", false) ||
                item.optString("symbol") != selectedSymbol ||
                item.optInt("horizonIndex", -1) != horizonIndex ||
                item.optString("name") != levelName ||
                item.optBoolean("support", false) != support ||
                item.isNull("outcomeBreak")) continue
            val predicted = item.optDouble("probability", Double.NaN)
            if (!predicted.isFinite()) continue
            residualSum += (if (item.optBoolean("outcomeBreak")) 100.0 else 0.0) - predicted
            count++
        }
        if (count < 8) return raw.coerceIn(1.0, 99.0)
        val confidence = count.toDouble() / (count + 20.0)
        val correction = ((residualSum / count) * confidence).coerceIn(-12.0, 12.0)
        return (raw + correction).coerceIn(1.0, 99.0)
    }

    private fun recordForecast(
        name: String, horizonIndex: Int, support: Boolean, level: Double,
        zoneLow: Double?, zoneHigh: Double?, probability: Double
    ) {
        if (currentPrice <= 0.0 || !probability.isFinite()) return
        val now = System.currentTimeMillis()
        val horizon = forecastHorizonMillis.getOrNull(horizonIndex) ?: return
        val key = "$selectedSymbol:$name:$horizonIndex"
        val low = zoneLow?.takeIf { it > 0.0 } ?: level
        val high = zoneHigh?.takeIf { it >= low } ?: level

        // Persist the latest valid forecast template. The foreground service
        // uses this snapshot to keep collecting independent samples after the
        // Activity has been destroyed.
        synchronized(ForecastJournalLock) {
            val snapshots = try {
                JSONObject(preferences.getString("forecast_latest_snapshot_v1", "{}") ?: "{}")
            } catch (_: Exception) { JSONObject() }
            val previous = snapshots.optJSONObject(key)
            snapshots.put(key, JSONObject().apply {
                put("symbol", selectedSymbol)
                put("name", name)
                put("horizonIndex", horizonIndex)
                put("support", support)
                put("level", level)
                put("zoneLow", low)
                put("zoneHigh", high)
                put("sourcePrice", currentPrice)
                put("probability", probability)
                put("updatedAt", now)
                put("lastRecordedAt", previous?.optLong("lastRecordedAt", 0L) ?: 0L)
            })
            preferences.edit().putString("forecast_latest_snapshot_v1", snapshots.toString()).apply()

            val throttle = (horizon / 3L).coerceAtLeast(5L * 60_000L)
            val lastRecordedAt = previous?.optLong("lastRecordedAt", 0L) ?: 0L
            if (now - lastRecordedAt < throttle) return
            forecastRecordThrottle[key] = now
            snapshots.optJSONObject(key)?.put("lastRecordedAt", now)
            preferences.edit().putString("forecast_latest_snapshot_v1", snapshots.toString()).apply()

            val journal = readForecastJournal()
            journal.put(JSONObject().apply {
                put("symbol", selectedSymbol)
                put("name", name)
                put("horizonIndex", horizonIndex)
                put("support", support)
                put("level", level)
                put("zoneLow", low)
                put("zoneHigh", high)
                put("sourcePrice", currentPrice)
                put("probability", probability)
                put("createdAt", now)
                put("expiryAt", now + horizon)
                put("evaluated", false)
            })
            saveForecastJournal(journal)
        }
    }

    // Отдельная калибровка вероятности достижения. Не смешивается с журналом
    // пробоя/отскока: отсутствие касания — неудача только для reach-прогноза.
    private fun calibratedReachProbability(raw: Double, horizonIndex: Int, levelName: String): Double {
        val journal = try {
            JSONArray(preferences.getString(reachLearningKey, "[]") ?: "[]")
        } catch (_: Exception) { JSONArray() }
        var count = 0
        var residual = 0.0
        for (i in 0 until journal.length()) {
            val item = journal.optJSONObject(i) ?: continue
            if (!item.optBoolean("evaluated", false) ||
                item.optString("symbol") != selectedSymbol ||
                item.optInt("horizonIndex", -1) != horizonIndex ||
                item.optString("name") != levelName ||
                item.optString("evaluationMethod") != "zone_touch_only_breakout_recorded_separately" ||
                item.isNull("outcomeReached")) continue
            val predicted = item.optDouble("probability", Double.NaN)
            if (!predicted.isFinite()) continue
            residual += (if (item.optBoolean("outcomeReached")) 100.0 else 0.0) - predicted
            count++
        }
        if (count < 8) return raw.coerceIn(1.0, 99.0)
        val confidence = count.toDouble() / (count + 20.0)
        val correction = ((residual / count) * confidence).coerceIn(-12.0, 12.0)
        return (raw + correction).coerceIn(1.0, 99.0)
    }

    private fun recordReachForecast(
        name: String, horizonIndex: Int, support: Boolean, level: Double,
        zoneLow: Double?, zoneHigh: Double?, probability: Double
    ) {
        if (currentPrice <= 0.0 || !probability.isFinite()) return
        synchronized(ForecastJournalLock) {
            val now = System.currentTimeMillis()
            val horizon = forecastHorizonMillis.getOrNull(horizonIndex) ?: return
            val key = "$selectedSymbol:$name:$horizonIndex"
            val snapshots = try {
                JSONObject(preferences.getString("forecast_reach_latest_v1", "{}") ?: "{}")
            } catch (_: Exception) { JSONObject() }
            val previous = snapshots.optJSONObject(key)
            val last = previous?.optLong("lastRecordedAt", 0L) ?: 0L
            val low = zoneLow?.takeIf { it > 0.0 } ?: level
            val high = zoneHigh?.takeIf { it >= low } ?: level
            snapshots.put(key, JSONObject().apply {
                put("symbol", selectedSymbol); put("name", name)
                put("horizonIndex", horizonIndex); put("support", support)
                put("level", level); put("zoneLow", low); put("zoneHigh", high)
                put("sourcePrice", currentPrice); put("probability", probability)
                put("updatedAt", now); put("lastRecordedAt", last)
            })
            preferences.edit().putString("forecast_reach_latest_v1", snapshots.toString()).apply()
            val throttle = (horizon / 3L).coerceAtLeast(5L * 60_000L)
            if (now - last < throttle) return
            snapshots.optJSONObject(key)?.put("lastRecordedAt", now)
            preferences.edit().putString("forecast_reach_latest_v1", snapshots.toString()).apply()
            val journal = try {
                JSONArray(preferences.getString(reachLearningKey, "[]") ?: "[]")
            } catch (_: Exception) { JSONArray() }
            journal.put(JSONObject().apply {
                put("symbol", selectedSymbol); put("name", name)
                put("horizonIndex", horizonIndex); put("support", support)
                put("level", level); put("zoneLow", low); put("zoneHigh", high)
                put("sourcePrice", currentPrice); put("probability", probability)
                put("createdAt", now); put("expiryAt", now + horizon)
                put("evaluated", false)
            })
            preferences.edit()
                .putString(reachLearningKey, trimLearningJournal(journal).toString())
                .apply()
        }
    }

    private fun forecastLearningDiagnostics(): String {
        val journal = readForecastJournal()
        val lines = mutableListOf<String>()
        val levelNames = listOf("S1", "S2", "S3", "R1", "R2", "R3")
        forecastHorizons.forEachIndexed { index, horizonLabel ->
            lines += "— $horizonLabel —"
            levelNames.forEach { levelName ->
                var total = 0
                var correct = 0
                var neutral = 0
                var noThreshold = 0
                var ambiguous = 0
                var legacyNeutral = 0
                for (i in 0 until journal.length()) {
                    val item = journal.optJSONObject(i) ?: continue
                    if (item.optString("symbol") != selectedSymbol ||
                        item.optInt("horizonIndex", -1) != index ||
                        item.optString("name") != levelName ||
                        !item.optBoolean("evaluated", false)) continue
                    if (item.isNull("outcomeBreak")) {
                        neutral++
                        when (item.optString("outcomeReason", "legacy_unknown")) {
                            "no_threshold_reached" -> noThreshold++
                            "ambiguous_same_candle" -> ambiguous++
                            else -> legacyNeutral++
                        }
                        continue
                    }
                    total++
                    val predictedBreak = item.optDouble("probability", 50.0) >= 50.0
                    if (predictedBreak == item.optBoolean("outcomeBreak")) correct++
                }
                val accuracy = if (total > 0) "точность " + (correct * 100 / total) + "%"
                    else "точность —"
                val learningStatus = if (total >= 8) "коррекция активна"
                    else "до коррекции " + (8 - total)
                lines += "$levelName: проверено $total, $accuracy, нейтральных $neutral " +
                    "(без касания $noThreshold, неоднозначных $ambiguous, старых $legacyNeutral), $learningStatus"
            }
        }
        // Separate validation for the second number (zone reach probability).
        val reachJournal = try {
            JSONArray(preferences.getString(reachLearningKey, "[]") ?: "[]")
        } catch (_: Exception) { JSONArray() }
        lines += "Второе число — достижение зоны (отдельный журнал):"
        forecastHorizons.forEachIndexed { index, horizonLabel ->
            var reachCount = 0
            var reachCorrect = 0
            var reachNeutral = 0
            levelNames.forEach { levelName ->
                for (i in 0 until reachJournal.length()) {
                    val item = reachJournal.optJSONObject(i) ?: continue
                    if (item.optString("symbol") != selectedSymbol ||
                        item.optInt("horizonIndex", -1) != index ||
                        item.optString("name") != levelName ||
                        !item.optBoolean("evaluated", false) ||
                        item.optString("evaluationMethod") != "zone_touch_only_breakout_recorded_separately") continue
                    if (item.isNull("outcomeReached")) {
                        reachNeutral++
                        continue
                    }
                    reachCount++
                    val predictedReached = item.optDouble("probability", 50.0) >= 50.0
                    if (predictedReached == item.optBoolean("outcomeReached")) reachCorrect++
                }
            }
            val accuracy = if (reachCount > 0) "${reachCorrect * 100 / reachCount}%"
                else "—"
            lines += "$horizonLabel: проверено $reachCount, точность $accuracy, нейтральных $reachNeutral, " +
                (if (reachCount >= 8) "коррекция активна" else "до коррекции ${8 - reachCount}")
        }
        val reachPendingByHorizon = forecastHorizons.indices.map { horizonIndex ->
            val count = (0 until reachJournal.length()).count { i ->
                val item = reachJournal.optJSONObject(i)
                item != null && item.optString("symbol") == selectedSymbol &&
                    item.optInt("horizonIndex", -1) == horizonIndex &&
                    !item.optBoolean("evaluated", false)
            }
            "${forecastHorizons[horizonIndex]}: $count"
        }
        val pending = (0 until journal.length()).count { i ->
            val item = journal.optJSONObject(i)
            item != null && item.optString("symbol") == selectedSymbol &&
                !item.optBoolean("evaluated", false)
        }
        val pendingByHorizon = forecastHorizons.indices.map { horizonIndex ->
            val count = (0 until journal.length()).count { i ->
                val item = journal.optJSONObject(i)
                item != null && item.optString("symbol") == selectedSymbol &&
                    item.optInt("horizonIndex", -1) == horizonIndex &&
                    !item.optBoolean("evaluated", false)
            }
            "${forecastHorizons[horizonIndex]}: $count"
        }
        val backgroundLastCycle = preferences.getLong("forecast_background_last_cycle", 0L)
        val backgroundStatus = if (
            backgroundLastCycle > 0L &&
            System.currentTimeMillis() - backgroundLastCycle < 3L * 60L * 1000L
        ) "РАБОТАЕТ" else "нет свежего подтверждения"
        val backgroundTime = if (backgroundLastCycle > 0L) {
            SimpleDateFormat("dd.MM HH:mm:ss", Locale.getDefault())
                .format(Date(backgroundLastCycle))
        } else "ещё не запускалась"
        return "Фоновая служба обучения: $backgroundStatus (последний цикл: $backgroundTime).\n" +
            "Самопроверка прогнозов (журнал хранится на телефоне):\n" +
            lines.joinToString("\n") + "\nОжидают проверки: " + pending + ".\n" +
            "Ожидают по горизонтам: " + pendingByHorizon.joinToString(", ") + ".\n" +
            "Второе число — достижение зоны; ожидают по горизонтам: " +
            reachPendingByHorizon.joinToString(", ") + ".\n" +
            "Коррекция независимая для каждого из 6 уровней на каждом из 5 горизонтов; " +
            "включается после 8 завершённых не нейтральных событий."
    }

    private fun calculateOrderBookBreakPressure(
        level: Double,
        isSupport: Boolean,
        price: Double
    ): Double? {
        // Стакан старше 30 секунд не считаем текущим подтверждением.
        if (System.currentTimeMillis() - latestLiquidityUpdateAt > 30_000L) return null

        // Для S анализируем BUY-ликвидность, удерживающую поддержку.
        // Для R анализируем SELL-ликвидность, удерживающую сопротивление.
        val bands = if (isSupport) latestBidBands else latestAskBands
        if (bands.isEmpty()) return null

        val levelTolerance = 0.0015
        val wallUsd = bands.asSequence()
            .filter {
                it.high >= level * (1.0 - levelTolerance) &&
                    it.low <= level * (1.0 + levelTolerance)
            }
            .sumOf { it.usd }

        // Ликвидность на пути к уровню также поглощает рыночные заявки.
        val corridorLow = min(level, price)
        val corridorHigh = max(level, price)
        val pathUsd = bands.asSequence()
            .filter {
                it.high >= corridorLow && it.low <= corridorHigh &&
                    abs(((it.low + it.high) / 2.0) - level) / level > levelTolerance
            }
            .sumOf { it.usd }

        val totalRelevantUsd = wallUsd + pathUsd
        if (totalRelevantUsd <= 0.0) return null

        val nearbyLow = price * 0.92
        val nearbyHigh = price * 1.08
        val nearbyDepthUsd = bands.asSequence()
            .filter { it.high >= nearbyLow && it.low <= nearbyHigh }
            .sumOf { it.usd }
            .coerceAtLeast(totalRelevantUsd)

        val wallShare = wallUsd / totalRelevantUsd
        val depthStrength = (totalRelevantUsd / nearbyDepthUsd).coerceIn(0.0, 1.0)
        val absorption = (wallShare * 0.65 + depthStrength * 0.35).coerceIn(0.0, 1.0)

        // 0 — сильное поглощение заявками, 1 — слабая защита уровня.
        return (1.0 - absorption).coerceIn(0.0, 1.0)
    }

    // Вероятность ДОСТИЖЕНИЯ зоны считается отдельно от условного пробоя.
    // Основа — доля исторических окон того же таймфрейма, в которых зона была
    // достигнута за соответствующий горизонт; текущая дистанция и волатильность
    // корректируют перенос исторической частоты на текущую рыночную ситуацию.
    private fun calculateReachProbability(
        levelPrice: Double?,
        isSupport: Boolean,
        horizonIndex: Int,
        levelStrength: Int?,
        zoneLow: Double?,
        zoneHigh: Double?
    ): Double? {
        val level = levelPrice?.takeIf { it.isFinite() && it > 0.0 } ?: return null
        val price = currentPrice.takeIf { it > 0.0 } ?: return null
        val timeframe = forecastTimeframes.getOrNull(horizonIndex) ?: return null
        val interval = forecastTimeframeMillis.getOrNull(horizonIndex) ?: return null
        val barsAhead = forecastBarsAhead.getOrNull(horizonIndex) ?: return null
        val now = System.currentTimeMillis()
        val history = timeframeCandles[timeframe]?.toList()
            ?.filter { it.time + interval <= now } ?: return null
        if (history.size <= barsAhead + 30) return null

        val low = zoneLow?.takeIf { it > 0.0 } ?: level
        val high = zoneHigh?.takeIf { it >= low } ?: level
        // The second number predicts only whether price reaches the zone.
        // A later confirmed break belongs to the separate first-number model.
        var reached = 0
        var samples = 0
        val breakBoundary = if (isSupport) low * 0.9985 else high * 1.0015
        val stride = max(1, barsAhead / 5)
        var i = 2
        while (i + barsAhead < history.size) {
            val future = history.subList(i + 1, i + barsAhead + 1)
            val didReach = future.any { it.low <= high && it.high >= low }
            var didConfirmBreak = false
            if (didReach) {
                for (j in 0 until future.lastIndex) {
                    val first = if (isSupport) future[j].close <= breakBoundary
                        else future[j].close >= breakBoundary
                    val second = if (isSupport) future[j + 1].close <= breakBoundary
                        else future[j + 1].close >= breakBoundary
                    if (first && second) {
                        didConfirmBreak = true
                        break
                    }
                }
            }
            if (didReach) reached++
            samples++
            i += stride
        }
        if (samples < 5) return null
        val historicalRate = reached.toDouble() / samples.toDouble() * 100.0

        val volatilityBars = history.takeLast(min(30, history.size))
        val volatility = volatilityBars.zipWithNext().mapNotNull { (a, b) ->
            if (a.close > 0.0) abs(b.close - a.close) / a.close else null
        }.average().takeIf { it.isFinite() && it > 0.0 } ?: return null
        val distance = when {
            price in low..high -> 0.0
            price < low -> (low - price) / level
            else -> (price - high) / level
        }
        val scale = (volatility * kotlin.math.sqrt(barsAhead.toDouble()) * 2.5)
            .coerceAtLeast(0.001)
        val proximity = kotlin.math.exp(-distance / scale).coerceIn(0.05, 1.0)
        val sampleConfidence = samples.toDouble() / (samples + 20.0)
        val neutralPrior = 50.0
        val empirical = neutralPrior * (1.0 - sampleConfidence) +
            historicalRate * sampleConfidence
        val strengthAdjustment = (((levelStrength ?: 50) - 50) * 0.08).coerceIn(-4.0, 4.0)
        val adjusted = 50.0 + (empirical - 50.0 + strengthAdjustment) * proximity
        // Entering/touching the zone is not itself a 99% breakout forecast.
        // Keep the value empirical and calibrated even when current price is in the zone.
        return adjusted.coerceIn(1.0, 99.0)
    }

    private fun calculateDirectionalProbability(
        levelPrice: Double?,
        isSupport: Boolean,
        horizonIndex: Int,
        levelStrength: Int?,
        zoneLow: Double? = null,
        zoneHigh: Double? = null
    ): Double? {
        val level = levelPrice?.takeIf { it.isFinite() && it > 0.0 } ?: return null
        val price = currentPrice.takeIf { it > 0.0 } ?: return null
        val timeframe = forecastTimeframes.getOrNull(horizonIndex) ?: return null
        val intervalMillis = forecastTimeframeMillis.getOrNull(horizonIndex) ?: return null
        val now = System.currentTimeMillis()
        // Только полностью закрытые свечи участвуют в исторической выборке.
        val history = timeframeCandles[timeframe]?.toList()
            ?.filter { it.time + intervalMillis <= now } ?: return null
        val barsAhead = forecastBarsAhead.getOrNull(horizonIndex) ?: return null
        if (history.size <= barsAhead + 30) return null

        val effectiveLow = zoneLow?.takeIf { it > 0.0 } ?: level
        val effectiveHigh = zoneHigh?.takeIf { it >= effectiveLow } ?: level
        val zoneWidth = (effectiveHigh - effectiveLow) / level
        val touchTolerance = max(0.0015, zoneWidth * 0.15)
        val breakBoundary = if (isSupport) effectiveLow * 0.9985 else effectiveHigh * 1.0015
        val continuationBoundary = if (isSupport) effectiveLow * 0.9955 else effectiveHigh * 1.0045
        val reentryBoundary = if (isSupport) effectiveLow * 1.0005 else effectiveHigh * 0.9995

        // Историческая частота считается УСЛОВНО: только среди касаний,
        // после которых две закрытые свечи подряд подтвердили выход за уровень.
        // Успех — дальнейшее движение на 0,30% от границы пробоя до возврата.
        var weightedContinuations = 0.0
        var totalWeight = 0.0
        var samples = 0
        val averageVolume = history.map { it.volume }.filter { it > 0.0 }.average()
            .takeIf { it.isFinite() && it > 0.0 } ?: 1.0
        val stride = max(1, barsAhead / 6)
        var i = 2
        while (i + barsAhead + 1 < history.size) {
            val touch = history[i]
            val touched = touch.low <= effectiveHigh * (1.0 + touchTolerance) &&
                touch.high >= effectiveLow * (1.0 - touchTolerance)
            if (!touched) {
                i += stride
                continue
            }

            var confirmationIndex = -1
            val lastSearch = min(history.lastIndex - 1, i + barsAhead)
            for (j in i + 1..lastSearch) {
                val first = if (isSupport) history[j].close <= breakBoundary
                    else history[j].close >= breakBoundary
                val second = if (isSupport) history[j + 1].close <= breakBoundary
                    else history[j + 1].close >= breakBoundary
                if (first && second) {
                    confirmationIndex = j + 1
                    break
                }
            }
            if (confirmationIndex >= 0) {
                var outcome = false
                for (j in confirmationIndex + 1..min(history.lastIndex, i + barsAhead)) {
                    val continued = if (isSupport) history[j].low <= continuationBoundary
                        else history[j].high >= continuationBoundary
                    val reentered = if (isSupport) history[j].close >= reentryBoundary
                        else history[j].close <= reentryBoundary
                    if (continued) {
                        outcome = true
                        break
                    }
                    if (reentered) break
                }
                val volumeWeight = if (touch.volume > 0.0 && averageVolume > 0.0)
                    (touch.volume / averageVolume).coerceIn(0.5, 2.5) else 1.0
                val recencyWeight = (0.5 + 0.5 * i.toDouble() / history.lastIndex).coerceIn(0.5, 1.0)
                val weight = volumeWeight * recencyWeight
                if (outcome) weightedContinuations += weight
                totalWeight += weight
                samples++
            }
            i += stride
        }

        val historicalRate = if (samples > 0 && totalWeight > 0.0)
            weightedContinuations / totalWeight * 100.0 else 50.0
        val sampleConfidence = samples.toDouble() / (samples + 12.0)
        val strengthPrior = (50.0 - ((levelStrength ?: 50) - 50) * 0.08).coerceIn(44.0, 56.0)
        var probability = strengthPrior * (1.0 - sampleConfidence) +
            historicalRate * sampleConfidence

        // Дополнительные публичные фьючерсные данные Binance Futures.
        // Учитываем только свежий снимок; устаревшие значения не влияют на прогноз.
        val marketSignals = try {
            JSONObject(preferences.getString("directional_market_signals_v1", "{}") ?: "{}")
        } catch (_: Exception) { JSONObject() }
        val signalAge = now - marketSignals.optLong("updatedAt", 0L)
        if (signalAge in 0..180_000L) {
            val oiChangePct = marketSignals.optDouble("oiChangePct", 0.0)
            val fundingRate = marketSignals.optDouble("fundingRate", 0.0)
            val takerRatio = marketSignals.optDouble("takerBuySellRatio", 1.0)
            val direction = if (isSupport) -1.0 else 1.0 // S: вниз; R: вверх
            val takerDirection = (((takerRatio - 1.0) / 0.25).coerceIn(-1.0, 1.0)) * direction
            probability += takerDirection * 3.5

            // Рост OI вместе с агрессивным потоком подтверждает направленное движение;
            // падение OI ослабляет такой сигнал.
            val oiConfirmation = when {
                oiChangePct >= 0.05 -> takerDirection * 2.0
                oiChangePct <= -0.05 -> -takerDirection * 1.0
                else -> 0.0
            }
            probability += oiConfirmation

            // Перекошенный funding трактуется контр-трендово:
            // положительный funding повышает риск long-squeeze, отрицательный — short-squeeze.
            val fundingDirection = if (isSupport) fundingRate else -fundingRate
            probability += (fundingDirection / 0.0005).coerceIn(-1.0, 1.0) * 2.0
        }

        // Стакан — дополнительное подтверждение только для ближайших горизонтов.
        if (horizonIndex <= 1) {
            val bookPressure = calculateOrderBookBreakPressure(level, isSupport, price)
            if (bookPressure != null) {
                val bookEstimate = 50.0 + (bookPressure - 0.5) * 40.0
                val weight = if (horizonIndex == 0) 0.20 else 0.10
                probability = probability * (1.0 - weight) + bookEstimate * weight
            }
        }

        // Текущий импульс имеет небольшой вес и не заменяет статистику пробоев.
        val momentumBars = when (horizonIndex) {
            0 -> 5
            1 -> 6
            2 -> 4
            3 -> 3
            else -> 6
        }
        if (history.size > momentumBars) {
            val reference = history[history.lastIndex - momentumBars].close
            val latest = history.last().close
            if (reference > 0.0 && latest > 0.0) {
                val move = (latest - reference) / reference
                val directionalMove = if (isSupport) -move else move
                probability += (directionalMove / 0.01).coerceIn(-1.0, 1.0) * 1.5
            }
        }

        // Согласие независимых площадок — слабый дополнительный фактор.
        if (horizonIndex >= 2) {
            val venueSignals = crossExchangeCandles.entries.mapNotNull { (_, frames) ->
                val series = frames["1h"]?.filter { it.time + 60L * 60_000L <= now }
                    ?: return@mapNotNull null
                if (series.size < 5) return@mapNotNull null
                val last = series.last()
                if (now - (last.time + 60L * 60_000L) > 3L * 60L * 60_000L) return@mapNotNull null
                val reference = series[series.lastIndex - 4].close
                if (reference <= 0.0 || last.close <= 0.0) return@mapNotNull null
                val move = (last.close - reference) / reference
                if (abs(move) < 0.0002) 0.0 else if (move > 0.0) 1.0 else -1.0
            }
            if (venueSignals.isNotEmpty()) {
                val direction = if (isSupport) -1.0 else 1.0
                probability += venueSignals.average() * direction *
                    min(2.5, venueSignals.size * 1.25)
            }
        }

        // Намеренно отсутствует поправка по расстоянию текущей цены до уровня:
        // она заставляла прогноз следовать за текущим курсом.
        return probability.coerceIn(1.0, 99.0)
    }

    private fun showSupportResistance(
        levels: PriceLevels
    ) {
        if (destroyed || !::s1View.isInitialized) return
        activePriceLevels = levels
        lastProbabilityCalculationAt = System.currentTimeMillis()
        evaluatePendingForecasts()

        setLevelText(s1View, "S1", levels.s1, green, levels.s1Low, levels.s1High)
        setLevelText(s2View, "S2", levels.s2, green, levels.s2Low, levels.s2High)
        setLevelText(s3View, "S3", levels.s3, green, levels.s3Low, levels.s3High)
        setLevelText(r1View, "R1", levels.r1, red, levels.r1Low, levels.r1High)
        setLevelText(r2View, "R2", levels.r2, red, levels.r2Low, levels.r2High)
        setLevelText(r3View, "R3", levels.r3, red, levels.r3Low, levels.r3High)

        val levelPrices = mapOf(
            "S1" to levels.s1, "S2" to levels.s2, "S3" to levels.s3,
            "R1" to levels.r1, "R2" to levels.r2, "R3" to levels.r3
        )
        val levelIsSupport = mapOf(
            "S1" to true, "S2" to true, "S3" to true,
            "R1" to false, "R2" to false, "R3" to false
        )
        for ((name, levelPrice) in levelPrices) {
            val support = levelIsSupport[name] ?: continue
            val percentages = forecastPercentViews[name] ?: continue
            val bars = forecastBarViews[name] ?: continue
            for (index in forecastHorizons.indices) {
                val zone = when (name) {
                    "S1" -> levels.s1Low to levels.s1High
                    "S2" -> levels.s2Low to levels.s2High
                    "S3" -> levels.s3Low to levels.s3High
                    "R1" -> levels.r1Low to levels.r1High
                    "R2" -> levels.r2Low to levels.r2High
                    else -> levels.r3Low to levels.r3High
                }
                val rawProbability = calculateDirectionalProbability(
                    levelPrice, support, index, levelStrengths[name], zone.first, zone.second
                )
                val probability = rawProbability?.let { calibratedProbability(it, index, name) }
                val rawReachProbability = calculateReachProbability(
                    levelPrice, support, index, levelStrengths[name], zone.first, zone.second
                )
                val reachProbability = rawReachProbability?.let {
                    calibratedReachProbability(it, index, name)
                }
                if (reachProbability != null && levelPrice != null) {
                    recordReachForecast(name, index, support, levelPrice, zone.first, zone.second, reachProbability)
                }
                if (probability != null && levelPrice != null) {
                    recordForecast(name, index, support, levelPrice, zone.first, zone.second, probability)
                }
                percentages.getOrNull(index)?.apply {
                    text = if (probability != null && reachProbability != null) {
                        "${probability.toInt()} / ${reachProbability.toInt()}"
                    } else "— / —"
                    setTextColor(
                        if (probability == null) Color.LTGRAY
                        else if (support) red else green
                    )
                }
                bars.getOrNull(index)?.setProbability(probability?.toFloat())
            }
        }

        chartView.setLevels(
            levels.s1,
            levels.s2,
            levels.s3,
            levels.r1,
            levels.r2,
            levels.r3
        )
    }

    private fun connectToBinance() {
        if (destroyed) return

        socket?.cancel()

        val symbol = selectedSymbol.lowercase(Locale.US)
        val generation = ++connectionGeneration

        val request = Request.Builder()
            .url(
                "wss://stream.binance.com:9443/ws/${symbol}@ticker"
            )
            .build()

        socket = client.newWebSocket(
            request,
            object : WebSocketListener() {

                override fun onOpen(
                    webSocket: WebSocket,
                    response: Response
                ) {}

                override fun onMessage(
                    webSocket: WebSocket,
                    text: String
                ) {
                    if (generation != connectionGeneration) return

                    try {
                        val data = JSONObject(text)
                        val price = data.getDouble("c")
                        val percent = data.getDouble("P")

                        handler.post {
                            if (
                                !destroyed &&
                                generation == connectionGeneration &&
                                selectedSymbol.equals(
                                    symbol,
                                    ignoreCase = true
                                )
                            ) {
                                currentPrice = price
                                currentPercent = percent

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
                    if (generation == connectionGeneration) {
                        scheduleReconnect()
                    }
                }

                override fun onClosed(
                    webSocket: WebSocket,
                    code: Int,
                    reason: String
                ) {
                    if (generation == connectionGeneration) {
                        scheduleReconnect()
                    }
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
        if (!::priceView.isInitialized || currentPrice <= 0.0) {
            return
        }

        priceView.text = String.format(
            Locale.US,
            "%,.2f",
            currentPrice
        )

        val isGreen = candles.lastOrNull()?.let {
            currentPrice >= it.open
        } ?: (currentPercent >= 0.0)

        priceView.setTextColor(
            if (isGreen) green else red
        )
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (
            (::actionPanel.isInitialized &&
                actionPanel.visibility == View.VISIBLE) ||
            (::settingsPanel.isInitialized &&
                settingsPanel.visibility == View.VISIBLE)
        ) {
            closeActionPanel()
            settingsPanel.visibility = View.GONE
        } else {
            super.onBackPressed()
        }
    }

    override fun onDestroy() {
        destroyed = true
        connectionGeneration++

        handler.removeCallbacks(reconnectTask)
        handler.removeCallbacks(chartRefreshTask)
        handler.removeCallbacks(liveCandleTask)

        stopLiquidityEngine()
        fullSwingWebView?.apply {
            stopLoading()
            (parent as? android.view.ViewGroup)?.removeView(this)
            destroy()
        }
        fullSwingWebView = null
        liquidityWebView?.apply {
            stopLoading()
            removeJavascriptInterface("BTCMonitorBridge")
            (parent as? android.view.ViewGroup)?.removeView(this)
            destroy()
        }
        liquidityWebView = null

        socket?.cancel()

        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
        pendingLiquidityBook.set(null)
        pendingLiquidityMarketData.clear()
        dataExecutor.shutdownNow()

        super.onDestroy()
    }

    companion object {
        private const val REQUEST_NOTIFICATIONS = 100
        private const val REQUEST_RINGTONE = 101
    }
}

private data class Candle(
    val time: Long,
    val open: Double,
    val high: Double,
    val low: Double,
    val close: Double,
    val volume: Double
)

private data class LevelEvidence(
    val sources: List<String> = emptyList(),
    val details: String = "",
    val strength: String = "—",
    val touches: Int = 0,
    val updatedAt: String = ""
)

private data class PriceLevels(
    val s1: Double? = null, val s2: Double? = null, val s3: Double? = null,
    val r1: Double? = null, val r2: Double? = null, val r3: Double? = null,
    val s1Low: Double? = null, val s1High: Double? = null,
    val s2Low: Double? = null, val s2High: Double? = null,
    val s3Low: Double? = null, val s3High: Double? = null,
    val r1Low: Double? = null, val r1High: Double? = null,
    val r2Low: Double? = null, val r2High: Double? = null,
    val r3Low: Double? = null, val r3High: Double? = null,
    val evidence: Map<String, LevelEvidence> = emptyMap(),
    val updatedAt: String = "",
    val sourceDiagnostics: String = ""
)

private class ProbabilityBarView(
    context: android.content.Context,
    // Для R: firstColor = зелёный, secondColor = красный.
    // Для S: firstColor = красный, secondColor = зелёный.
    private val firstColor: Int,
    private val secondColor: Int
) : View(context) {

    private val firstPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = firstColor
        style = Paint.Style.FILL
    }
    private val secondPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = secondColor
        style = Paint.Style.FILL
    }
    private val neutralPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(65, 65, 65)
        style = Paint.Style.FILL
    }
    private val clipPath = Path()

    // null означает, что проверенной статистики пока недостаточно.
    private var probability: Float? = null

    fun setProbability(value: Float?) {
        probability = value?.coerceIn(0f, 100f)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return

        // Скругляем только внешние края всей полоски.
        // Внутри всегда два чистых сплошных цвета без градиента.
        val bounds = RectF(0f, 0f, width.toFloat(), height.toFloat())
        clipPath.reset()
        clipPath.addRoundRect(
            bounds,
            height / 2f,
            height / 2f,
            Path.Direction.CW
        )

        val saveCount = canvas.save()
        canvas.clipPath(clipPath)

        // Отсутствие расчёта не должно выглядеть как реальная вероятность 50/50.
        if (probability == null) {
            canvas.drawRoundRect(bounds, height / 2f, height / 2f, neutralPaint)
            canvas.restoreToCount(saveCount)
            return
        }

        // R: зелёный означает пробой вверх; S: красный означает пробой вниз.
        val value = probability!!
        val splitX = width * value / 100f

        if (splitX > 0f) {
            canvas.drawRect(0f, 0f, splitX, height.toFloat(), firstPaint)
        }
        if (splitX < width) {
            canvas.drawRect(
                splitX,
                0f,
                width.toFloat(),
                height.toFloat(),
                secondPaint
            )
        }

        canvas.restoreToCount(saveCount)
    }
}

private class CandleChartView(
    context: android.content.Context
) : View(context) {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(47, 47, 55)
        strokeWidth = dp(0.8f)
        style = Paint.Style.STROKE
    }

    private val minorGridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(27, 27, 33)
        strokeWidth = dp(0.55f)
        style = Paint.Style.STROKE
    }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(255, 153, 0)
        strokeWidth = dp(2f)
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

    private val axisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = dp(13f)
        typeface = Typeface.DEFAULT
    }

    private val timePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = dp(12f)
        textAlign = Paint.Align.CENTER
    }

    private val tagPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val tagTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = dp(11.5f)
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }

    private var values: List<Candle> = emptyList()

    private var support1: Double? = null
    private var support2: Double? = null
    private var support3: Double? = null

    private var resistance1: Double? = null
    private var resistance2: Double? = null
    private var resistance3: Double? = null

    // 15 свечей — максимальное приближение; 2016 свечей по 5 минут — ровно 7 суток.
    private var visibleCount = 40f
    private var offsetFromLatest = 0f
    private val minVisibleCount = 15f
    private val maxVisibleCount = 2016f
    // Левая граница свечного поля выровнена по началу первой белой цены под R1.
    // Правая граница остаётся без изменений.
    private val plotLeftInset = 20f
    private val rightCandleGap = 38f

    private fun nicePriceStep(rawStep: Double): Double {
        val safeStep = rawStep.coerceAtLeast(0.01)
        val magnitude = Math.pow(10.0, floor(log10(safeStep)))
        val normalized = safeStep / magnitude
        val nice = when {
            normalized <= 1.0 -> 1.0
            normalized <= 2.0 -> 2.0
            normalized <= 5.0 -> 5.0
            else -> 10.0
        }
        return nice * magnitude
    }

    private fun minimumPriceStep(price: Double): Double = when {
        price >= 10_000.0 -> 100.0
        price >= 1_000.0 -> 10.0
        price >= 100.0 -> 1.0
        price >= 10.0 -> 0.1
        else -> 0.01
    }

    fun setLevels(
        s1: Double?,
        s2: Double?,
        s3: Double?,
        r1: Double?,
        r2: Double?,
        r3: Double?
    ) {
        support1 = s1
        support2 = s2
        support3 = s3

        resistance1 = r1
        resistance2 = r2
        resistance3 = r3

        invalidate()
    }

    fun setCandles(data: List<Candle>) {
        values = data.toList()

        val maxOffset = (values.size.toFloat() - visibleCount).coerceAtLeast(0f)
        offsetFromLatest = offsetFromLatest.coerceIn(0f, maxOffset)

        invalidate()
    }

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(
                detector: ScaleGestureDetector
            ): Boolean {
                if (values.isEmpty()) return false

                val plotLeft = dp(plotLeftInset)
                val plotRight = width - dp(54f) - dp(rightCandleGap)
                val plotWidth = plotRight - plotLeft
                if (plotWidth <= 0f) return false

                val oldVisible = visibleCount.coerceAtMost(values.size.toFloat())
                val newVisible = (visibleCount / detector.scaleFactor)
                    .coerceIn(minVisibleCount, maxVisibleCount)
                    .coerceAtMost(values.size.toFloat().coerceAtLeast(minVisibleCount))

                if (abs(newVisible - visibleCount) < 0.01f) return true

                // Сохраняем ту же свечу под точкой между пальцами.
                val focusRatio = (
                    (detector.focusX - plotLeft) / plotWidth
                ).coerceIn(0f, 1f)

                val oldEnd = values.size.toFloat() - offsetFromLatest
                val oldStart = (oldEnd - oldVisible).coerceAtLeast(0f)
                val anchorIndex = oldStart + focusRatio * oldVisible

                var newStart = anchorIndex - focusRatio * newVisible
                val maxStart = (values.size.toFloat() - newVisible).coerceAtLeast(0f)
                newStart = newStart.coerceIn(0f, maxStart)

                visibleCount = newVisible
                offsetFromLatest = (
                    values.size.toFloat() - (newStart + newVisible)
                ).coerceIn(0f, maxStart)

                invalidate()
                return true
            }
        }
    ).apply {
        isQuickScaleEnabled = false
    }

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
                if (scaleDetector.isInProgress) return true

                val plotWidth =
                    width - dp(plotLeftInset) - dp(54f) - dp(rightCandleGap)

                val step = plotWidth / visibleCount.coerceAtLeast(1f)

                if (step > 0f) {
                    offsetFromLatest += distanceX / step
                }

                val maxOffset =
                    (values.size.toFloat() - visibleCount).coerceAtLeast(0f)
                offsetFromLatest = offsetFromLatest.coerceIn(0f, maxOffset)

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

        // Нижняя часть графика обрезается сразу под нижней ценовой подписью.
        // Виртуальная высота сохраняет прежний масштаб свечей и ценовой шкалы.
        val renderHeight = height.toFloat()
        val left = dp(plotLeftInset)
        val top = dp(8f)
        val right = width - dp(54f)
        val bottom = renderHeight - dp(35f)

        if (right <= left || bottom <= top) return

        if (values.isEmpty()) {
            canvas.drawText(
                "Загрузка свечей Binance...",
                left + dp(10f),
                renderHeight / 2f,
                axisPaint
            )
            return
        }

        val endFloat = (values.size.toFloat() - offsetFromLatest)
            .coerceIn(1f, values.size.toFloat())
        val effectiveVisible = visibleCount.coerceAtMost(values.size.toFloat())
        val startFloat = (endFloat - effectiveVisible).coerceAtLeast(0f)
        val startIndex = floor(startFloat).toInt().coerceIn(0, values.lastIndex)
        val endIndex = ceil(endFloat).toInt()
            .coerceIn(startIndex + 1, values.size)

        val shown = values.subList(startIndex, endIndex)

        if (shown.isEmpty()) return

        // Свечи заполняют всю внутреннюю площадь жёлтой рамки.
        val plotTop = top + dp(2f)
        val priceBottom = bottom - dp(2f)

        val minPrice = shown.minOf { it.low }
        val maxPrice = shown.maxOf { it.high }

        val spread = (maxPrice - minPrice).coerceAtLeast(1.0)
        val padding = spread * 0.09

        val chartMin = minPrice - padding
        val chartMax = maxPrice + padding
        val totalSpread = chartMax - chartMin

        fun y(price: Double): Float {
            return priceBottom -
                ((price - chartMin) / totalSpread).toFloat() *
                (priceBottom - plotTop)
        }

        // Сохраняем прежний свободный отступ справа от последней свечи.
        val plotWidth = right - left - dp(rightCandleGap)

        if (plotWidth <= 0f) return

        val candleStep = plotWidth / effectiveVisible.coerceAtLeast(1f)
        val candleWidth = (candleStep * 0.62f).coerceAtLeast(dp(0.8f))

        // При сильном приближении BTC: основные отметки через 100 USDT,
        // промежуточные линии — через 50 USDT. На дальнем масштабе шаг растёт.
        val rawMajorStep = totalSpread / 6.0
        val majorStep = max(
            nicePriceStep(rawMajorStep),
            minimumPriceStep(chartMax)
        )
        val minorStep = majorStep / 2.0

        var minorIndex = floor(chartMin / minorStep).toLong()
        val lastMinorIndex = ceil(chartMax / minorStep).toLong()
        var gridCount = 0

        while (minorIndex <= lastMinorIndex && gridCount < 80) {
            val priceAtLine = minorIndex.toDouble() * minorStep
            val gridY = y(priceAtLine)
            val isMajor = minorIndex % 2L == 0L

            if (gridY >= plotTop && gridY <= priceBottom) {
                canvas.drawLine(
                    left,
                    gridY,
                    right,
                    gridY,
                    if (isMajor) gridPaint else minorGridPaint
                )

                if (isMajor) {
                    canvas.drawText(
                        String.format(Locale.US, "%,.0f", priceAtLine),
                        right + dp(8f),
                        gridY + dp(4f),
                        axisPaint
                    )
                }
            }

            minorIndex++
            gridCount++
        }

        // Вертикальные деления образуют ровные прямоугольные клетки.
        for (i in 1..5) {
            val gridX = left + plotWidth * i / 6f
            canvas.drawLine(
                gridX,
                plotTop,
                gridX,
                priceBottom,
                minorGridPaint
            )
        }

        canvas.drawLine(left, top, right, top, borderPaint)
        canvas.drawLine(left, top, left, bottom, borderPaint)
        canvas.drawLine(right, top, right, bottom, borderPaint)
        canvas.drawLine(left, bottom, right, bottom, borderPaint)


        fun drawLevel(
            value: Double?,
            name: String,
            color: Int
        ) {
            if (
                value == null ||
                value < chartMin ||
                value > chartMax
            ) {
                return
            }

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

            val labelWidth = dp(30f)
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
                dp(3f),
                dp(3f),
                tagPaint
            )

            canvas.drawText(
                name,
                labelRect.centerX(),
                labelRect.centerY() + dp(3.5f),
                tagTextPaint
            )

            val priceText = String.format(
                Locale.US,
                "%,.0f",
                value
            )

            val tagWidth = dp(48f)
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
                priceRect.centerY() + dp(3.5f),
                tagTextPaint
            )
        }

        drawLevel(support1, "S1", Color.rgb(0, 105, 40))
        drawLevel(support2, "S2", Color.rgb(0, 105, 40))
        drawLevel(support3, "S3", Color.rgb(0, 105, 40))

        drawLevel(resistance1, "R1", Color.rgb(125, 15, 30))
        drawLevel(resistance2, "R2", Color.rgb(125, 15, 30))
        drawLevel(resistance3, "R3", Color.rgb(125, 15, 30))

        shown.forEachIndexed { index, candle ->
            val absoluteIndex = startIndex + index
            val x = left +
                (absoluteIndex + 0.5f - startFloat) * candleStep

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
            val rectBottom = max(
                openY,
                closeY
            ).coerceAtLeast(rectTop + dp(2f))

            canvas.drawRect(
                x - candleWidth / 2f,
                rectTop,
                x + candleWidth / 2f,
                rectBottom,
                fill
            )
        }

        val formatter = SimpleDateFormat(
            "HH:mm",
            Locale.US
        )

        for (i in 0..3) {
            val targetIndex = (
                startFloat + effectiveVisible * i / 3f
            ).toInt().coerceIn(startIndex, endIndex - 1)

            val candle = values[targetIndex]

            val x = left +
                (targetIndex + 0.5f - startFloat) * candleStep

            canvas.drawText(
                formatter.format(Date(candle.time)),
                x,
                bottom + dp(20f),
                timePaint
            )
        }
    }
}

/**
 * Фоновая служба ценового оповещения.
 * Сохраняет отслеживание цены при закрытом приложении.
 */
class PriceAlertService : android.app.Service() {

    private val serviceHandler = Handler(Looper.getMainLooper())

    private var alertSocket: WebSocket? = null
    private var reconnectRunnable: Runnable? = null

    private var previousPrice = 0.0
    private var activeSymbol = ""

    private val activeRingtones = mutableListOf<Ringtone>()
    private var soundWakeLock: PowerManager.WakeLock? = null

    private val httpClient = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val prefs by lazy {
        getSharedPreferences("btc_settings", MODE_PRIVATE)
    }

    override fun onCreate() {
        super.onCreate()

        createNotificationChannel()

        startForeground(
            NOTIFICATION_ID,
            buildNotification("Ожидание данных Binance")
        )
    }

    /**
     * Samsung может завершить приложение при выборе «Закрыть всё».
     * Если задача приложения удалена, ставим одноразовый alarm,
     * который поднимет foreground-службу снова.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)

        if (prefs.getBoolean(PREF_ENABLED, false)) {
            scheduleRestartAfterTaskRemoval()
        }
    }

    private fun scheduleRestartAfterTaskRemoval() {
        try {
            val alarmManager = getSystemService(ALARM_SERVICE) as android.app.AlarmManager
            val restartIntent = Intent(this, PriceAlertRestartReceiver::class.java).apply {
                action = ACTION_RESTART_PRICE_ALERT
            }
            val pendingIntent = android.app.PendingIntent.getBroadcast(
                this,
                RESTART_REQUEST_CODE,
                restartIntent,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        android.app.PendingIntent.FLAG_IMMUTABLE
                    } else {
                        0
                    }
            )

            val triggerAt = System.currentTimeMillis() + 60_000L

            if (
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                alarmManager.canScheduleExactAlarms()
            ) {
                alarmManager.setExactAndAllowWhileIdle(
                    android.app.AlarmManager.RTC_WAKEUP,
                    triggerAt,
                    pendingIntent
                )
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                alarmManager.setAndAllowWhileIdle(
                    android.app.AlarmManager.RTC_WAKEUP,
                    triggerAt,
                    pendingIntent
                )
            } else {
                alarmManager.set(
                    android.app.AlarmManager.RTC_WAKEUP,
                    triggerAt,
                    pendingIntent
                )
            }
        } catch (_: Exception) {
            // START_STICKY остаётся дополнительным механизмом восстановления.
        }
    }

    private fun cancelScheduledRestart() {
        try {
            val restartIntent = Intent(this, PriceAlertRestartReceiver::class.java).apply {
                action = ACTION_RESTART_PRICE_ALERT
            }
            val pendingIntent = android.app.PendingIntent.getBroadcast(
                this,
                RESTART_REQUEST_CODE,
                restartIntent,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        android.app.PendingIntent.FLAG_IMMUTABLE
                    } else {
                        0
                    }
            )
            (getSystemService(ALARM_SERVICE) as android.app.AlarmManager)
                .cancel(pendingIntent)
            pendingIntent.cancel()
        } catch (_: Exception) {
        }
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {
        cancelScheduledRestart()

        if (!prefs.getBoolean(PREF_ENABLED, false)) {
            stopSelf()
            return START_NOT_STICKY
        }

        val symbol = prefs.getString(
            PREF_SYMBOL,
            "BTCUSDT"
        ) ?: "BTCUSDT"

        val target = prefs.getString(
            PREF_TARGET,
            ""
        )?.toDoubleOrNull() ?: 0.0

        if (
            target <= 0.0 ||
            !symbol.matches(Regex("[A-Z0-9]{5,15}"))
        ) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (
            symbol != activeSymbol ||
            alertSocket == null
        ) {
            activeSymbol = symbol
            previousPrice = 0.0
            connect(symbol)
        }

        return START_STICKY
    }

    private fun connect(symbol: String) {
        alertSocket?.cancel()

        reconnectRunnable?.let {
            serviceHandler.removeCallbacks(it)
        }

        val request = Request.Builder()
            .url(
                "wss://stream.binance.com:9443/ws/" +
                    "${symbol.lowercase(Locale.US)}@ticker"
            )
            .build()

        alertSocket = httpClient.newWebSocket(
            request,
            object : WebSocketListener() {

                override fun onMessage(
                    webSocket: WebSocket,
                    text: String
                ) {
                    try {
                        val price = JSONObject(text)
                            .getString("c")
                            .toDouble()

                        val target = prefs.getString(
                            PREF_TARGET,
                            ""
                        )?.toDoubleOrNull() ?: return

                        if (
                            previousPrice > 0.0 &&
                            (
                                (previousPrice < target && price >= target) ||
                                (previousPrice > target && price <= target)
                            )
                        ) {
                            onTargetCrossed(
                                symbol,
                                price,
                                target
                            )
                        }

                        previousPrice = price
                    } catch (_: Exception) {
                    }
                }

                override fun onFailure(
                    webSocket: WebSocket,
                    t: Throwable,
                    response: Response?
                ) {
                    scheduleReconnect(symbol)
                }

                override fun onClosed(
                    webSocket: WebSocket,
                    code: Int,
                    reason: String
                ) {
                    scheduleReconnect(symbol)
                }
            }
        )
    }

    private fun scheduleReconnect(symbol: String) {
        serviceHandler.post {
            reconnectRunnable?.let {
                serviceHandler.removeCallbacks(it)
            }

            reconnectRunnable = Runnable {
                if (
                    prefs.getBoolean(PREF_ENABLED, false) &&
                    activeSymbol == symbol
                ) {
                    connect(symbol)
                }
            }

            serviceHandler.postDelayed(
                reconnectRunnable!!,
                5_000
            )
        }
    }

    private fun onTargetCrossed(
        symbol: String,
        price: Double,
        target: Double
    ) {
        val coinName = symbol.removeSuffix("USDT") + "/USDT"

        val notificationManager =
            getSystemService(NOTIFICATION_SERVICE)
                as android.app.NotificationManager

        notificationManager.notify(
            ALERT_NOTIFICATION_ID,
            buildAlertNotification(
                "$coinName пересёк уровень ${format(target)}. Сейчас: ${format(price)}"
            )
        )

        if (prefs.getBoolean(PREF_SOUND, true)) {
            playThreeSystemSounds()
        }
    }

    /**
     * Воспроизводит выбранный системный звук три раза.
     * Начало каждого сигнала отделено одной секундой.
     */
    private fun playThreeSystemSounds() {
        val volume = prefs.getInt(
            PREF_VOLUME,
            90
        ).coerceIn(0, 100)

        if (volume <= 0) return

        val savedUri = prefs.getString(
            PREF_SOUND_URI,
            null
        )

        // Пользователь выбрал режим «Без звука».
        if (savedUri == "silent") return

        val soundUri = try {
            if (savedUri.isNullOrBlank()) {
                RingtoneManager.getDefaultUri(
                    RingtoneManager.TYPE_NOTIFICATION
                )
            } else {
                Uri.parse(savedUri)
            }
        } catch (_: Exception) {
            RingtoneManager.getDefaultUri(
                RingtoneManager.TYPE_NOTIFICATION
            )
        } ?: return

        // Коротко удерживаем CPU активным, пока звучат три сигнала,
        // чтобы экран блокировки и Doze не прерывали воспроизведение.
        try {
            val powerManager = getSystemService(POWER_SERVICE) as PowerManager
            if (soundWakeLock?.isHeld == true) {
                soundWakeLock?.release()
            }
            soundWakeLock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "$packageName:priceAlertSound"
            ).apply {
                setReferenceCounted(false)
                acquire(4_000L)
            }
        } catch (_: Exception) {
        }

        for (number in 0..2) {
            serviceHandler.postDelayed({
                playOneSystemSound(soundUri, volume)
            }, number * 1_000L)
        }
    }

    private fun playOneSystemSound(
        uri: Uri,
        volume: Int
    ) {
        if (volume <= 0) return

        try {
            val ringtone = RingtoneManager.getRingtone(
                this,
                uri
            ) ?: return

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                ringtone.volume = volume / 100f
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                ringtone.audioAttributes =
                    AudioAttributes.Builder()
                        .setUsage(
                            AudioAttributes.USAGE_NOTIFICATION
                        )
                        .setContentType(
                            AudioAttributes.CONTENT_TYPE_SONIFICATION
                        )
                        .build()
            }

            activeRingtones.add(ringtone)

            ringtone.play()

            // Останавливаем проигрывание, если звук длиннее секунды.
            serviceHandler.postDelayed({
                try {
                    if (ringtone.isPlaying) {
                        ringtone.stop()
                    }
                } catch (_: Exception) {
                }

                activeRingtones.remove(ringtone)
            }, 900L)

        } catch (_: Exception) {
        }
    }

    private fun format(value: Double): String =
        String.format(Locale.US, "%,.2f", value)

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NOTIFICATION_SERVICE)
                as android.app.NotificationManager

            // Тихий постоянный канал foreground-службы.
            val serviceChannel = android.app.NotificationChannel(
                CHANNEL_ID,
                "Работа BTC Monitor в фоне",
                android.app.NotificationManager.IMPORTANCE_LOW
            ).apply {
                description =
                    "Показывает, что BTC Monitor продолжает отслеживать цену"
                setSound(null, null)
                enableVibration(false)
            }

            // Отдельный канал событий пересечения цены.
            // Сам звук воспроизводится три раза настройкой ценового оповещения.
            val alertChannel = android.app.NotificationChannel(
                ALERT_CHANNEL_ID,
                "Срабатывание ценового оповещения",
                android.app.NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description =
                    "Показывает пересечение заданной цены на экране блокировки"
                setSound(null, null)
                enableVibration(false)
                lockscreenVisibility =
                    android.app.Notification.VISIBILITY_PUBLIC
            }

            manager.createNotificationChannel(serviceChannel)
            manager.createNotificationChannel(alertChannel)
        }
    }

    private fun buildAlertNotification(
        message: String
    ): android.app.Notification {
        val builder =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                android.app.Notification.Builder(
                    this,
                    ALERT_CHANNEL_ID
                )
            } else {
                @Suppress("DEPRECATION")
                android.app.Notification.Builder(this)
            }

        return builder
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("BTC Monitor — ценовое оповещение")
            .setContentText(message)
            .setAutoCancel(true)
            .setCategory(android.app.Notification.CATEGORY_ALARM)
            .build()
    }

    private fun buildNotification(
        message: String
    ): android.app.Notification {
        val builder =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                android.app.Notification.Builder(
                    this,
                    CHANNEL_ID
                )
            } else {
                @Suppress("DEPRECATION")
                android.app.Notification.Builder(this)
            }

        return builder
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(
                "BTC Monitor — ценовое оповещение"
            )
            .setContentText(message)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        reconnectRunnable?.let {
            serviceHandler.removeCallbacks(it)
        }

        serviceHandler.removeCallbacksAndMessages(null)

        activeRingtones.forEach {
            try {
                if (it.isPlaying) it.stop()
            } catch (_: Exception) {
            }
        }

        activeRingtones.clear()

        alertSocket?.cancel()

        httpClient.dispatcher.cancelAll()
        httpClient.connectionPool.evictAll()
        httpClient.dispatcher.executorService.shutdown()

        super.onDestroy()
    }

    override fun onBind(intent: Intent?) = null

    companion object {
        const val ACTION_RESTART_PRICE_ALERT =
            "com.btcmonitor.action.RESTART_PRICE_ALERT"
        private const val RESTART_REQUEST_CODE = 7301

        const val PREF_ENABLED = "price_alert_enabled"
        const val PREF_SYMBOL = "price_alert_symbol"
        const val PREF_TARGET = "price_alert_target"
        const val PREF_SOUND = "price_alert_sound"
        const val PREF_VOLUME = "price_alert_volume"
        const val PREF_SOUND_URI = "price_alert_sound_uri"

        private const val CHANNEL_ID = "btc_price_service_channel_v2"
        private const val ALERT_CHANNEL_ID = "btc_price_event_channel_v2"
        private const val NOTIFICATION_ID = 7314
        private const val ALERT_NOTIFICATION_ID = 7315
    }
}
