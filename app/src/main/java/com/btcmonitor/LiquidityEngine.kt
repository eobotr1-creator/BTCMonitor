
package com.btcmonitor

import kotlin.math.abs
import kotlin.math.max

/**
 * Расчёт уровней ликвидности по стаканам нескольких бирж.
 *
 * На вход поступают реальные заявки bid/ask.
 * Близкие ценовые уровни объединяются в кластеры.
 * Самые значимые кластеры ниже и выше цены становятся S1-S3 и R1-R3.
 */
internal object LiquidityEngine {

    data class OrderLevel(
        val price: Double,
        val amount: Double
    )

    data class OrderBook(
        val exchange: String,
        val bids: List<OrderLevel>,
        val asks: List<OrderLevel>,
        val receivedAt: Long = System.currentTimeMillis()
    )

    data class Levels(
        val s1: Double? = null,
        val s2: Double? = null,
        val s3: Double? = null,
        val r1: Double? = null,
        val r2: Double? = null,
        val r3: Double? = null
    )

    private data class WeightedLevel(
        val price: Double,
        val value: Double,
        val weight: Double
    )

    private data class Cluster(
        val price: Double,
        val score: Double,
        val totalValue: Double
    )

    private const val MAX_BOOK_AGE_MS = 15_000L
    private const val CLUSTER_DISTANCE = 0.0007
    private const val MIN_DISTANCE_FROM_PRICE = 0.0003
    private const val MAX_DISTANCE_FROM_PRICE = 0.08

    private val exchangeWeights = mapOf(
        "BINANCE_SPOT" to 1.00,
        "BINANCE_FUTURES" to 1.15,
        "BYBIT_SPOT" to 0.90,
        "BYBIT_FUTURES" to 1.05,
        "OKX_SPOT" to 0.90
    )

    fun calculate(
        currentPrice: Double,
        books: List<OrderBook>,
        now: Long = System.currentTimeMillis()
    ): Levels {
        if (currentPrice <= 0.0) return Levels()

        val freshBooks = books.filter {
            now - it.receivedAt in 0..MAX_BOOK_AGE_MS
        }

        if (freshBooks.isEmpty()) return Levels()

        val bids = mutableListOf<WeightedLevel>()
        val asks = mutableListOf<WeightedLevel>()

        for (book in freshBooks) {
            val exchangeWeight =
                exchangeWeights[book.exchange] ?: 0.75

            book.bids.forEach { level ->
                if (
                    level.price > 0.0 &&
                    level.amount > 0.0 &&
                    level.price < currentPrice
                ) {
                    bids.add(
                        WeightedLevel(
                            price = level.price,
                            value = level.price * level.amount,
                            weight = exchangeWeight
                        )
                    )
                }
            }

            book.asks.forEach { level ->
                if (
                    level.price > 0.0 &&
                    level.amount > 0.0 &&
                    level.price > currentPrice
                ) {
                    asks.add(
                        WeightedLevel(
                            price = level.price,
                            value = level.price * level.amount,
                            weight = exchangeWeight
                        )
                    )
                }
            }
        }

        val supportClusters = buildClusters(
            bids,
            currentPrice,
            below = true
        )

        val resistanceClusters = buildClusters(
            asks,
            currentPrice,
            below = false
        )

        val supports = selectLevels(
            supportClusters,
            currentPrice,
            below = true
        )

        val resistances = selectLevels(
            resistanceClusters,
            currentPrice,
            below = false
        )

        return Levels(
            s1 = supports.getOrNull(0),
            s2 = supports.getOrNull(1),
            s3 = supports.getOrNull(2),
            r1 = resistances.getOrNull(0),
            r2 = resistances.getOrNull(1),
            r3 = resistances.getOrNull(2)
        )
    }

    private fun buildClusters(
        source: List<WeightedLevel>,
        currentPrice: Double,
        below: Boolean
    ): List<Cluster> {
        val filtered = source
            .filter {
                val distance =
                    abs(it.price - currentPrice) / currentPrice

                distance in MIN_DISTANCE_FROM_PRICE..MAX_DISTANCE_FROM_PRICE
            }
            .sortedBy { it.price }

        if (filtered.isEmpty()) return emptyList()

        val groups = mutableListOf<MutableList<WeightedLevel>>()
        var currentGroup = mutableListOf<WeightedLevel>()

        for (level in filtered) {
            if (currentGroup.isEmpty()) {
                currentGroup.add(level)
                continue
            }

            val previous = currentGroup.last()
            val distance =
                abs(level.price - previous.price) / currentPrice

            if (distance <= CLUSTER_DISTANCE) {
                currentGroup.add(level)
            } else {
                groups.add(currentGroup)
                currentGroup = mutableListOf(level)
            }
        }

        if (currentGroup.isNotEmpty()) {
            groups.add(currentGroup)
        }

        return groups.mapNotNull { group ->
            val totalWeight = group.sumOf {
                it.value * it.weight
            }

            val totalAmount = group.sumOf {
                it.value
            }

            if (totalWeight <= 0.0) {
                null
            } else {
                val weightedPrice = group.sumOf {
                    it.price * it.value * it.weight
                } / totalWeight

                val distance =
                    abs(currentPrice - weightedPrice) / currentPrice

                // Более близкие к цене кластеры получают небольшой бонус.
                val distanceFactor =
                    1.0 / (1.0 + distance * 8.0)

                Cluster(
                    price = weightedPrice,
                    score = totalWeight * distanceFactor,
                    totalValue = totalAmount
                )
            }
        }.filter {
            if (below) it.price < currentPrice
            else it.price > currentPrice
        }
    }

    private fun selectLevels(
        clusters: List<Cluster>,
        currentPrice: Double,
        below: Boolean
    ): List<Double> {
        if (clusters.isEmpty()) return emptyList()

        val selected = mutableListOf<Cluster>()

        val remaining = clusters
            .sortedByDescending { it.score }
            .toMutableList()

        while (remaining.isNotEmpty() && selected.size < 3) {
            val candidate = remaining.removeAt(0)

            val tooClose = selected.any {
                abs(it.price - candidate.price) / currentPrice < 0.0015
            }

            if (!tooClose) {
                selected.add(candidate)
            }
        }

        return selected
            .sortedBy {
                if (below) -it.price else it.price
            }
            .map { it.price }
    }
}
