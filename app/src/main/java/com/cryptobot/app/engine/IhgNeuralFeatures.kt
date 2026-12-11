package com.cryptobot.app.engine

import kotlin.math.abs
import kotlin.math.ln

/** Признаки решения. Будущие свечи и итог кампании сюда не попадают. */
object IhgNeuralFeatures {
    private fun clip(v: Double, lo: Double = -20.0, hi: Double = 20.0): Float =
        (if (v.isFinite()) v else 0.0).coerceIn(lo, hi).toFloat()

    @JvmStatic
    fun snapshot(st: Ihg2State, symbol: String, decision: Ihg2EntryDecision, nowMs: Long): IhgFeatureSnapshot {
        val candles = (if (st.fastCandles.isNotEmpty()) st.fastCandles else st.chartCandles)
            .filter { it.startTime <= nowMs && it.close > 0.0 && it.high >= it.low }
            .takeLast(IhgNeuralSpec.TIMES)
        val equity = st.netEquity().coerceAtLeast(1.0)
        val sideSign = if (decision.side == IhgLegSide.LONG) 1.0 else -1.0
        val setupSign = if (decision.setup == Ihg2EntryCore.HEDGE_SETUP) -1.0 else 1.0
        val atr = st.atrPct.coerceAtLeast(0.0001)
        val atrUsdt = (abs(st.lastPrice) * atr / 100.0).coerceAtLeast(1e-9)
        val entryDist = sideSign * (st.lastPrice - decision.limitPrice) / atrUsdt
        val targetDist = sideSign * (decision.target - decision.limitPrice) / atrUsdt
        val campaignAgeH = if (st.campaignStartMs > 0L)
            (nowMs - st.campaignStartMs).coerceAtLeast(0L) / 3_600_000.0 else 0.0
        val sideFloat = if (decision.side == IhgLegSide.LONG) st.floatL else st.floatS
        val out = FloatArray(IhgNeuralSpec.FEATURES * IhgNeuralSpec.TIMES)
        for (t in 0 until IhgNeuralSpec.TIMES) {
            val candleIndex = t - (IhgNeuralSpec.TIMES - candles.size)
            val c = candles.getOrNull(candleIndex)
            val prev = candles.getOrNull(candleIndex - 1)?.close
                ?: candles.getOrNull(candleIndex)?.open ?: 0.0
            val ret = if (c != null && prev > 0.0) ln(c.close / prev) * 100.0 else 0.0
            val range = if (c != null) (c.high - c.low) / c.close * 100.0 else 0.0
            val position = if (c != null && c.high > c.low)
                (2.0 * (c.close - c.low) / (c.high - c.low) - 1.0) else 0.0
            val prevVol = candles.getOrNull(candleIndex - 1)?.volume ?: 0.0
            val volChange = if (c != null && c.volume > 0.0 && prevVol > 0.0)
                ln(c.volume / prevVol) else 0.0
            fun put(f: Int, value: Double) {
                out[f * IhgNeuralSpec.TIMES + t] = clip(value)
            }
            put(0, ret); put(1, range); put(2, position); put(3, volChange)
            put(4, st.trendDir.toDouble()); put(5, st.adx / 50.0)
            put(6, st.fundingRate8h * 1000.0); put(7, sideSign); put(8, setupSign)
            put(9, st.qtyL * st.lastPrice / equity); put(10, st.qtyS * st.lastPrice / equity)
            put(11, st.campaignNet() / equity); put(12, sideFloat / equity)
            put(13, entryDist); put(14, targetDist); put(15, campaignAgeH / 24.0)
        }
        // Свежесть определяется по фактическому market timestamp, а не по началу
        // текущего минутного бара. Будущий или отсутствующий timestamp не принимаем.
        val endMs = st.lastPriceMs.takeIf { it > 0L && it <= nowMs }
            ?: candles.maxOfOrNull { it.startTime } ?: 0L
        return IhgFeatureSnapshot(
            id = "fs:${st.id}:${decision.decisionId}", botId = st.id,
            symbol = symbol,
            side = decision.side, setup = decision.setup,
            createdMs = nowMs, candlesEndMs = endMs, equity = equity,
            candleCount = candles.size, values = out,
        )
    }

    /** Синтетический снимок только для golden/replay-тестов, не для торгового контура. */
    internal fun testSnapshot(values: FloatArray, createdMs: Long = 1_000L): IhgFeatureSnapshot {
        require(values.size == IhgNeuralSpec.FEATURES * IhgNeuralSpec.TIMES)
        return IhgFeatureSnapshot("test", "test", "TEST", IhgLegSide.LONG, "TEST",
            createdMs, 0L, 1000.0, IhgNeuralSpec.TIMES, values)
    }
}

internal fun ihgFeatureDistance(a: IhgFeatureSnapshot, b: IhgFeatureSnapshot): Double {
    var sum = 0.0
    for (i in 0 until minOf(a.values.size, b.values.size)) {
        val d = a.values[i] - b.values[i]; sum += d * d
    }
    return kotlin.math.sqrt(sum)
}
