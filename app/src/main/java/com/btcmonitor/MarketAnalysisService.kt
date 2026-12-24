package com.btcmonitor

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Independent forecast-learning engine.
 *
 * It does not depend on MainActivity, its WebViews, chart, or UI handlers.
 * It reads the last fresh level/probability snapshots written by the Activity,
 * continues creating forecast samples, evaluates expired samples against
 * closed Binance candles, and persists per-level/per-horizon calibration.
 */
internal object ForecastJournalLock

class MarketAnalysisService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .build()

    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile private var working = false

    private val cycle = object : Runnable {
        override fun run() {
            if (working) return
            working = true
            worker.execute {
                try {
                    runLearningCycle()
                } catch (_: Exception) {
                    // The next scheduled cycle retries network and journal work.
                } finally {
                    working = false
                    mainHandler.postDelayed(this, CYCLE_INTERVAL_MS)
                }
            }
        }
    }

    private val renewWakeLock = object : Runnable {
        override fun run() {
            try {
                wakeLock?.let { lock ->
                    if (lock.isHeld) lock.release()
                    lock.acquire(WAKE_LOCK_TIMEOUT_MS)
                }
            } catch (_: Exception) {
            }
            mainHandler.postDelayed(this, WAKE_LOCK_RENEW_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification())
        try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "BTCMonitor:ForecastLearning"
            ).apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_TIMEOUT_MS)
            }
        } catch (_: Exception) {
        }
        mainHandler.postDelayed(renewWakeLock, WAKE_LOCK_RENEW_MS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!working) mainHandler.removeCallbacks(cycle)
        mainHandler.post(cycle)
        return START_STICKY
    }

    private fun runLearningCycle() {
        val prefs = getSharedPreferences("btc_settings", MODE_PRIVATE)
        val symbol = prefs.getString("selected_symbol", "BTCUSDT") ?: "BTCUSDT"
        if (!symbol.matches(Regex("[A-Z0-9]{5,15}"))) return

        val ticker = fetchJson(
            "https://api.binance.com/api/v3/ticker/price?symbol=$symbol"
        ) ?: return
        val currentPrice = ticker.optString("price").toDoubleOrNull() ?: return
        if (currentPrice <= 0.0) return

        val now = System.currentTimeMillis()
        fetchDirectionalMarketSignals(prefs, symbol, now)
        collectBackgroundForecasts(prefs, symbol, currentPrice, now)
        collectBackgroundReachForecasts(prefs, symbol, currentPrice, now)

        val histories = mutableMapOf<String, List<LearningCandle>>()
        for (frame in TIMEFRAMES) {
            val rows = fetchArray(
                "https://api.binance.com/api/v3/klines?symbol=$symbol&interval=$frame&limit=1000"
            ) ?: continue
            val parsed = parseCandles(rows)
            if (parsed.isNotEmpty()) histories[frame] = parsed
        }
        evaluateExpiredForecasts(prefs, symbol, histories, now)
        evaluateExpiredReachForecasts(prefs, symbol, histories, now)
        updateCalibration(prefs, symbol, now)
        prefs.edit()
            .putLong("forecast_background_last_cycle", now)
            .putString("forecast_background_status", "active")
            .apply()
    }

    // Public Binance USD-M futures sentiment feeds. Kept in preferences so
    // the foreground Activity and background learner use the same timestamped data.
    private fun fetchDirectionalMarketSignals(
        prefs: android.content.SharedPreferences,
        symbol: String,
        now: Long
    ) {
        val oiRows = fetchArray(
            "https://fapi.binance.com/futures/data/openInterestHist?symbol=$symbol&period=5m&limit=12"
        )
        val takerRows = fetchArray(
            "https://fapi.binance.com/futures/data/takerlongshortRatio?symbol=$symbol&period=5m&limit=12"
        )
        val premium = fetchJson(
            "https://fapi.binance.com/fapi/v1/premiumIndex?symbol=$symbol"
        )

        val oiValues = (0 until (oiRows?.length() ?: 0)).mapNotNull { index ->
            oiRows?.optJSONObject(index)?.optString("sumOpenInterest")?.toDoubleOrNull()
                ?.takeIf { it.isFinite() && it > 0.0 }
        }
        val oiChangePct = if (oiValues.size >= 2 && oiValues.first() > 0.0) {
            (oiValues.last() / oiValues.first() - 1.0) * 100.0
        } else null

        val takerValues = (0 until (takerRows?.length() ?: 0)).mapNotNull { index ->
            takerRows?.optJSONObject(index)?.optString("buySellRatio")?.toDoubleOrNull()
                ?.takeIf { it.isFinite() && it > 0.0 }
        }
        val takerRatio = takerValues.takeLast(6).takeIf { it.isNotEmpty() }?.average()
        val fundingRate = premium?.optString("lastFundingRate")?.toDoubleOrNull()
            ?.takeIf { it.isFinite() }

        // Do not replace valid recent data with an empty or failed API response.
        if (oiChangePct == null && takerRatio == null && fundingRate == null) return
        val snapshot = JSONObject().apply {
            put("updatedAt", now)
            oiChangePct?.let { put("oiChangePct", it) }
            takerRatio?.let { put("takerBuySellRatio", it) }
            fundingRate?.let { put("fundingRate", it) }
            put("source", "binance_usdm_futures")
        }
        prefs.edit().putString("directional_market_signals_v1", snapshot.toString()).apply()
    }

    private fun collectBackgroundForecasts(
        prefs: android.content.SharedPreferences,
        symbol: String,
        currentPrice: Double,
        now: Long
    ) {
        synchronized(ForecastJournalLock) {
            val snapshots = try {
                JSONObject(prefs.getString(SNAPSHOT_KEY, "{}") ?: "{}")
            } catch (_: Exception) { JSONObject() }
            val journal = readJournal(prefs)
            var journalChanged = false
            var snapshotsChanged = false

            val keys = snapshots.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val snapshot = snapshots.optJSONObject(key) ?: continue
                if (snapshot.optString("symbol") != symbol) continue

                val updatedAt = snapshot.optLong("updatedAt", 0L)
                // Do not manufacture forecasts from stale levels/probabilities.
                if (updatedAt <= 0L || now - updatedAt > SNAPSHOT_MAX_AGE_MS) continue

                val name = snapshot.optString("name")
                val horizonIndex = snapshot.optInt("horizonIndex", -1)
                if (name !in LEVEL_NAMES || horizonIndex !in 0..4) continue
                val horizon = HORIZONS[horizonIndex]
                val hasPendingSameForecast = (0 until journal.length()).any { index ->
                    val item = journal.optJSONObject(index) ?: return@any false
                    !item.optBoolean("evaluated", false) &&
                        item.optString("symbol") == symbol &&
                        item.optString("name") == name &&
                        item.optInt("horizonIndex", -1) == horizonIndex
                }
                if (hasPendingSameForecast) continue
                val lastRecordedAt = snapshot.optLong("lastRecordedAt", 0L)
                if (now - lastRecordedAt < horizon) continue

                val level = snapshot.optDouble("level", 0.0)
                val low = snapshot.optDouble("zoneLow", level)
                val high = snapshot.optDouble("zoneHigh", level)
                val probability = snapshot.optDouble("probability", Double.NaN)
                if (level <= 0.0 || low <= 0.0 || high < low ||
                    !probability.isFinite() || probability !in 0.0..100.0) continue

                journal.put(JSONObject().apply {
                    put("symbol", symbol)
                    put("name", name)
                    put("horizonIndex", horizonIndex)
                    put("support", name.startsWith("S"))
                    put("level", level)
                    put("zoneLow", low)
                    put("zoneHigh", high)
                    put("sourcePrice", currentPrice)
                    put("probability", probability)
                    put("createdAt", now)
                    put("expiryAt", now + horizon)
                    put("evaluated", false)
                    put("recordedBy", "background_service")
                })
                snapshot.put("lastRecordedAt", now)
                snapshotsChanged = true
                journalChanged = true
            }

            if (journalChanged) saveJournal(prefs, journal)
            if (snapshotsChanged) {
                prefs.edit().putString(SNAPSHOT_KEY, snapshots.toString()).apply()
            }
        }
    }

    // Separate collector for probability-of-reaching forecasts. It intentionally
    // writes to its own journal and never changes the breakout/bounce journal.
    private fun collectBackgroundReachForecasts(
        prefs: android.content.SharedPreferences,
        symbol: String,
        currentPrice: Double,
        now: Long
    ) {
        synchronized(ForecastJournalLock) {
            val snapshots = try {
                JSONObject(prefs.getString(REACH_SNAPSHOT_KEY, "{}") ?: "{}")
            } catch (_: Exception) { JSONObject() }
            val journal = readReachJournal(prefs)
            var changed = false
            val keys = snapshots.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val snapshot = snapshots.optJSONObject(key) ?: continue
                if (snapshot.optString("symbol") != symbol) continue
                val updatedAt = snapshot.optLong("updatedAt", 0L)
                if (updatedAt <= 0L || now - updatedAt > SNAPSHOT_MAX_AGE_MS) continue
                val name = snapshot.optString("name")
                val index = snapshot.optInt("horizonIndex", -1)
                if (name !in LEVEL_NAMES || index !in 0..4) continue
                val horizon = HORIZONS[index]
                val throttle = (horizon / 3L).coerceAtLeast(MIN_RECORD_INTERVAL_MS)
                val last = snapshot.optLong("lastRecordedAt", 0L)
                if (now - last < throttle) continue
                val level = snapshot.optDouble("level", 0.0)
                val low = snapshot.optDouble("zoneLow", level)
                val high = snapshot.optDouble("zoneHigh", level)
                val probability = snapshot.optDouble("probability", Double.NaN)
                if (level <= 0.0 || low <= 0.0 || high < low ||
                    !probability.isFinite() || probability !in 0.0..100.0) continue
                journal.put(JSONObject().apply {
                    put("symbol", symbol); put("name", name); put("horizonIndex", index)
                    put("level", level); put("zoneLow", low); put("zoneHigh", high)
                    put("probability", probability); put("createdAt", now)
                    put("expiryAt", now + horizon); put("evaluated", false)
                    put("recordedBy", "background_service")
                })
                snapshot.put("lastRecordedAt", now)
                changed = true
            }
            if (changed) {
                saveReachJournal(prefs, journal)
                prefs.edit().putString(REACH_SNAPSHOT_KEY, snapshots.toString()).apply()
            }
        }
    }

    private fun evaluateExpiredReachForecasts(
        prefs: android.content.SharedPreferences,
        symbol: String,
        histories: Map<String, List<LearningCandle>>,
        now: Long
    ) {
        synchronized(ForecastJournalLock) {
            val journal = readReachJournal(prefs)
            var changed = false
            for (i in 0 until journal.length()) {
                val item = journal.optJSONObject(i) ?: continue
                if (item.optBoolean("evaluated", false) ||
                    item.optString("symbol") != symbol) continue
                val index = item.optInt("horizonIndex", -1)
                if (index !in 0..4) continue
                val createdAt = item.optLong("createdAt", 0L)
                val expiryAt = item.optLong("expiryAt", Long.MAX_VALUE)
                if (createdAt <= 0L || now < expiryAt) continue
                val low = item.optDouble("zoneLow", item.optDouble("level", 0.0))
                val high = item.optDouble("zoneHigh", item.optDouble("level", 0.0))
                if (low <= 0.0 || high < low) continue
                val interval = FORECAST_INTERVALS[index]
                val history = histories[FORECAST_TIMEFRAMES[index]]?.sortedBy { it.time } ?: continue
                val deadline = history.firstOrNull {
                    it.time >= createdAt && it.time + interval >= expiryAt &&
                        it.time + interval <= now
                } ?: continue
                val cutoff = deadline.time + interval
                val window = history.filter {
                    it.time >= createdAt && it.time + interval <= cutoff &&
                        it.time + interval <= now
                }
                if (window.isEmpty()) continue
                // A success requires a zone touch followed by two consecutive
                // closed candles confirming a break beyond the far edge of the zone.
                val support = item.optBoolean("support", false)
                val touchedIndex = window.indexOfFirst { it.low <= high && it.high >= low }
                var confirmedBreak = false
                if (touchedIndex >= 0) {
                    val boundary = if (support) low * 0.9985 else high * 1.0015
                    for (j in touchedIndex until window.lastIndex) {
                        val first = if (support) window[j].close <= boundary
                            else window[j].close >= boundary
                        val second = if (support) window[j + 1].close <= boundary
                            else window[j + 1].close >= boundary
                        if (first && second) {
                            confirmedBreak = true
                            break
                        }
                    }
                }
                item.put("evaluated", true)
                item.put("evaluatedAt", now)
                item.put("outcomeReached", touchedIndex >= 0 && confirmedBreak)
                item.put("outcomeTouched", touchedIndex >= 0)
                item.put("outcomeConfirmedBreak", confirmedBreak)
                item.put("outcomeReason", when {
                    touchedIndex < 0 -> "zone_not_reached"
                    confirmedBreak -> "zone_reached_and_break_confirmed"
                    else -> "zone_reached_no_confirmed_break"
                })
                item.put("evaluationMethod", "zone_touch_then_two_closed_candles_break")
                changed = true
            }
            if (changed) saveReachJournal(prefs, journal)
        }
    }

    private fun readReachJournal(prefs: android.content.SharedPreferences): JSONArray =
        try { JSONArray(prefs.getString(REACH_JOURNAL_KEY, "[]") ?: "[]") }
        catch (_: Exception) { JSONArray() }

    private fun saveReachJournal(
        prefs: android.content.SharedPreferences,
        journal: JSONArray
    ) {
        prefs.edit()
            .putString(REACH_JOURNAL_KEY, trimJournalPreservingPending(journal).toString())
            .apply()
    }

    private fun evaluateExpiredForecasts(
        prefs: android.content.SharedPreferences,
        symbol: String,
        histories: Map<String, List<LearningCandle>>,
        now: Long
    ) {
        synchronized(ForecastJournalLock) {
            val journal = readJournal(prefs)
            var changed = false
            for (i in 0 until journal.length()) {
                val item = journal.optJSONObject(i) ?: continue
                if (item.optBoolean("evaluated", false) || item.optString("symbol") != symbol) continue
                val index = item.optInt("horizonIndex", -1)
                if (index !in 0..4) continue
                val interval = FORECAST_INTERVALS[index]
                val createdAt = item.optLong("createdAt", 0L)
                val expiryAt = item.optLong("expiryAt", Long.MAX_VALUE)
                if (createdAt <= 0L || now < expiryAt) continue
                val low = item.optDouble("zoneLow", item.optDouble("level", 0.0))
                val high = item.optDouble("zoneHigh", item.optDouble("level", 0.0))
                if (low <= 0.0 || high < low) continue
                val history = histories[FORECAST_TIMEFRAMES[index]]?.sortedBy { it.time } ?: continue
                val deadline = history.firstOrNull {
                    it.time >= createdAt && it.time + interval >= expiryAt && it.time + interval <= now
                } ?: continue
                val cutoff = deadline.time + interval
                val window = history.filter {
                    it.time >= createdAt && it.time + interval <= cutoff && it.time + interval <= now
                }
                if (window.isEmpty()) continue

                val support = item.optBoolean("support", false)
                val breakBoundary = if (support) low * 0.9985 else high * 1.0015
                val continuationBoundary = if (support) low * 0.9955 else high * 1.0045
                val reentryBoundary = if (support) low * 1.0005 else high * 0.9995
                var confirmationIndex = -1
                for (j in 0 until window.lastIndex) {
                    val first = if (support) window[j].close <= breakBoundary
                        else window[j].close >= breakBoundary
                    val second = if (support) window[j + 1].close <= breakBoundary
                        else window[j + 1].close >= breakBoundary
                    if (first && second) {
                        confirmationIndex = j + 1
                        break
                    }
                }

                var outcome: Boolean? = null
                var reason = "no_confirmed_break"
                if (confirmationIndex >= 0) {
                    outcome = false
                    reason = "confirmed_break_no_follow_through"
                    for (j in confirmationIndex + 1 until window.size) {
                        val continued = if (support) window[j].low <= continuationBoundary
                            else window[j].high >= continuationBoundary
                        val reentered = if (support) window[j].close >= reentryBoundary
                            else window[j].close <= reentryBoundary
                        if (continued && reentered) {
                            outcome = null
                            reason = "ambiguous_same_candle"
                            break
                        }
                        if (continued) {
                            outcome = true
                            reason = "confirmed_break_continued"
                            break
                        }
                        if (reentered) {
                            outcome = false
                            reason = "confirmed_break_failed_reentry"
                            break
                        }
                    }
                }

                item.put("evaluated", true)
                item.put("evaluatedAt", now)
                item.put("outcomeBreak", outcome ?: JSONObject.NULL)
                item.put("outcomeReason", reason)
                item.put("outcomePrice", window.last().close)
                item.put("evaluationMethod", "two_closed_candles_then_continuation")
                item.put("evaluatedBy", "background_service")
                changed = true
            }
            if (changed) saveJournal(prefs, journal)
        }
    }

    private fun updateCalibration(
        prefs: android.content.SharedPreferences,
        symbol: String,
        now: Long
    ) {
        synchronized(ForecastJournalLock) {
            val journal = readJournal(prefs)
            val calibration = JSONObject()
            for (horizonIndex in 0..4) {
                for (name in LEVEL_NAMES) {
                    var count = 0
                    var residualSum = 0.0
                    for (i in 0 until journal.length()) {
                        val item = journal.optJSONObject(i) ?: continue
                        if (!item.optBoolean("evaluated", false) ||
                            item.optString("symbol") != symbol ||
                            item.optInt("horizonIndex", -1) != horizonIndex ||
                            item.optString("name") != name ||
                            item.isNull("outcomeBreak")) continue
                        val predicted = item.optDouble("probability", Double.NaN)
                        if (!predicted.isFinite()) continue
                        residualSum +=
                            (if (item.optBoolean("outcomeBreak")) 100.0 else 0.0) - predicted
                        count++
                    }
                    val correction = if (count < MIN_CALIBRATION_SAMPLES) 0.0 else {
                        val confidence = count.toDouble() / (count + 40.0)
                        ((residualSum / count) * confidence).coerceIn(-8.0, 8.0)
                    }
                    calibration.put("$symbol:$name:$horizonIndex", JSONObject().apply {
                        put("count", count)
                        put("correction", correction)
                        put("active", count >= MIN_CALIBRATION_SAMPLES)
                        put("updatedAt", now)
                    })
                }
            }
            prefs.edit().putString(CALIBRATION_KEY, calibration.toString()).apply()
        }
    }

    private fun readJournal(prefs: android.content.SharedPreferences): JSONArray =
        try {
            JSONArray(prefs.getString(JOURNAL_KEY, "[]") ?: "[]")
        } catch (_: Exception) { JSONArray() }

    // Never discard pending forecasts: 24h/48h records must survive
    // until their deadline candle is available. Keep the newest 5,000
    // completed records so calibration does not appear to reset.
    private fun trimJournalPreservingPending(journal: JSONArray): JSONArray {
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

    private fun saveJournal(
        prefs: android.content.SharedPreferences,
        journal: JSONArray
    ) {
        prefs.edit()
            .putString(JOURNAL_KEY, trimJournalPreservingPending(journal).toString())
            .apply()
    }

    private fun fetchJson(url: String): JSONObject? {
        val request = Request.Builder().url(url).get().build()
        return try {
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) null
                else JSONObject(response.body?.string() ?: return null)
            }
        } catch (_: Exception) { null }
    }

    private fun fetchArray(url: String): JSONArray? {
        val request = Request.Builder().url(url).get().build()
        return try {
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) null
                else JSONArray(response.body?.string() ?: return null)
            }
        } catch (_: Exception) { null }
    }

    private fun parseCandles(rows: JSONArray): List<LearningCandle> {
        val result = ArrayList<LearningCandle>(rows.length())
        for (i in 0 until rows.length()) {
            try {
                val row = rows.getJSONArray(i)
                result.add(
                    LearningCandle(
                        time = row.getLong(0),
                        high = row.getString(2).toDouble(),
                        low = row.getString(3).toDouble(),
                        close = row.getString(4).toDouble()
                    )
                )
            } catch (_: Exception) {
            }
        }
        return result
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Фоновое обучение BTC",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Сбор прогнозов, проверка результатов и калибровка вероятностей"
                setShowBadge(false)
            }
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .setContentTitle("BTC Monitor — фоновое обучение")
            .setContentText("Сбор прогнозов, проверка и калибровка активны")
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        wakeLock = null
        worker.shutdownNow()
        http.dispatcher.cancelAll()
        http.connectionPool.evictAll()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private data class LearningCandle(
        val time: Long,
        val high: Double,
        val low: Double,
        val close: Double
    )

    companion object {
        private const val CHANNEL_ID = "btc_market_background_v1"
        private const val NOTIFICATION_ID = 7340
        private const val JOURNAL_KEY = "forecast_learning_v4"
        private const val SNAPSHOT_KEY = "forecast_latest_snapshot_v1"
        private const val REACH_JOURNAL_KEY = "forecast_reach_learning_v2"
        private const val REACH_SNAPSHOT_KEY = "forecast_reach_latest_v1"
        private const val CALIBRATION_KEY = "forecast_calibration_v2"
        private const val MAX_JOURNAL_ITEMS = 5_000
        private const val MIN_CALIBRATION_SAMPLES = 30
        private const val CYCLE_INTERVAL_MS = 60_000L
        private const val SNAPSHOT_MAX_AGE_MS = 2L * 60L * 60L * 1000L
        private const val MIN_RECORD_INTERVAL_MS = 5L * 60L * 1000L
        private const val WAKE_LOCK_TIMEOUT_MS = 10L * 60L * 1000L
        private const val WAKE_LOCK_RENEW_MS = 9L * 60L * 1000L

        private val LEVEL_NAMES = listOf("S1", "S2", "S3", "R1", "R2", "R3")
        private val HORIZONS = listOf(
            15L * 60_000L, 60L * 60_000L, 4L * 60L * 60_000L,
            24L * 60L * 60_000L, 48L * 60L * 60_000L
        )
        private val FORECAST_TIMEFRAMES = listOf("1m", "5m", "15m", "1h", "1h")
        private val FORECAST_INTERVALS = listOf(
            60_000L, 5L * 60_000L, 15L * 60_000L, 60L * 60_000L, 60L * 60_000L
        )
        private val TIMEFRAMES = listOf("1m", "5m", "15m", "1h")
    }
}
