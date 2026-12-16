package com.cryptobot.app.engine

import com.cryptobot.app.data.Candle
import kotlin.math.abs

/** Единственный предиктивный закон: согласие закрытых баров 1h и 4h относительно EMA20. */
object Ihg3DirectionEngine {
    fun ema(values: List<Double>, period: Int = 20): Double {
        if (values.isEmpty()) return 0.0
        val k = 2.0 / (period + 1.0)
        return values.drop(1).fold(values.first()) { e, v -> v * k + e * (1.0 - k) }
    }

    fun closed(candles: List<Candle>, intervalMs: Long, nowMs: Long): List<Candle> =
        candles.filter { it.startTime + intervalMs <= nowMs }

    fun vote(candles: List<Candle>): Ihg3Direction {
        if (candles.size < 21) return Ihg3Direction.MIXED
        val last = candles.last()
        val ema20 = ema(candles.map { it.close })
        return when {
            last.close > ema20 -> Ihg3Direction.LONG
            last.close < ema20 -> Ihg3Direction.SHORT
            else -> Ihg3Direction.MIXED
        }
    }

    fun resolve(candles1h: List<Candle>, candles4h: List<Candle>, nowMs: Long): Ihg3Direction {
        val h = vote(closed(candles1h, 3_600_000L, nowMs))
        val h4 = vote(closed(candles4h, 14_400_000L, nowMs))
        return if (h == h4) h else Ihg3Direction.MIXED
    }

    fun atr(candles: List<Candle>, period: Int = 14): Double {
        if (candles.size < 2) return 0.0
        val trs = candles.drop(1).mapIndexed { i, c ->
            val prev = candles[i].close
            maxOf(c.high - c.low, abs(c.high - prev), abs(c.low - prev))
        }
        return trs.takeLast(period).average()
    }
}
