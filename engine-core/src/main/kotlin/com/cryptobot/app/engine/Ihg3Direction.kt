package com.cryptobot.app.engine

import com.cryptobot.app.data.Candle
import kotlin.math.abs

/** Общие рыночные функции ядра; старого голосования close/EMA20 здесь больше нет. */
object Ihg3DirectionEngine {
    fun closed(candles: List<Candle>, intervalMs: Long, nowMs: Long): List<Candle> =
        candles.filter { it.startTime + intervalMs <= nowMs }

    fun atr(candles: List<Candle>, period: Int = 14): Double {
        if (candles.size < 2) return 0.0
        val trs = candles.drop(1).mapIndexed { i, c ->
            val prev = candles[i].close
            maxOf(c.high - c.low, abs(c.high - prev), abs(c.low - prev))
        }
        return trs.takeLast(period).average()
    }
}
