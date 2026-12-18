package com.cryptobot.app.research

import com.cryptobot.app.data.Candle

class ReplayHistory(
    val candles1m: List<Candle>,
    val funding: List<FundingPoint>,
) {
    val candles5m = aggregateClosed(candles1m, 300_000L)
    val candles15m = aggregateClosed(candles1m, 900_000L)
    val candles1h = aggregateClosed(candles1m, 3_600_000L)
    val candles4h = aggregateClosed(candles1m, 14_400_000L)
    private val turnoverPrefix = DoubleArray(candles1m.size + 1).also { prefix ->
        candles1m.forEachIndexed { i, c -> prefix[i + 1] = prefix[i] + c.volume * c.close }
    }

    fun turnover24h(index: Int): Double {
        val from = (index - 1440).coerceAtLeast(0)
        return turnoverPrefix[index + 1] - turnoverPrefix[from]
    }
}

data class ReplayFrame(
    val nowMs: Long,
    val bar: Candle,
    val candles1m: List<Candle>,
    val candles5m: List<Candle>,
    val candles15m: List<Candle>,
    val candles1h: List<Candle>,
    val candles4h: List<Candle>,
    val turnover24h: Double,
    val fundingRate: Double,
    val nextFundingMs: Long,
)

class ReplayCursor(private val history: ReplayHistory) {
    private var i5 = 0
    private var i15 = 0
    private var i1h = 0
    private var i4h = 0
    private var fundingIndex = 0

    fun frame(index: Int): ReplayFrame {
        val bar = history.candles1m[index]
        val now = bar.startTime + 60_000L
        fun advance(current: Int, bars: List<Candle>): Int {
            var i = current
            while (i < bars.size && bars[i].startTime <= bar.startTime) i++
            return i
        }
        i5 = advance(i5, history.candles5m)
        i15 = advance(i15, history.candles15m)
        i1h = advance(i1h, history.candles1h)
        i4h = advance(i4h, history.candles4h)
        while (fundingIndex < history.funding.size && history.funding[fundingIndex].atMs < now) fundingIndex++
        val nextFunding = history.funding.getOrNull(fundingIndex)
        return ReplayFrame(
            nowMs = now, bar = bar,
            candles1m = history.candles1m.subList(0, index + 1).takeLast(200),
            candles5m = history.candles5m.subList(0, i5).takeLast(200),
            candles15m = history.candles15m.subList(0, i15).takeLast(240),
            candles1h = history.candles1h.subList(0, i1h).takeLast(240),
            candles4h = history.candles4h.subList(0, i4h).takeLast(240),
            turnover24h = history.turnover24h(index),
            fundingRate = nextFunding?.rate ?: 0.0,
            nextFundingMs = nextFunding?.atMs ?: 0L,
        )
    }
}
