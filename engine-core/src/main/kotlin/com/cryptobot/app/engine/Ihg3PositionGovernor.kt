package com.cryptobot.app.engine

import com.cryptobot.app.data.Candle
import kotlin.math.abs

/** Направление кампаний отделено от защитной инвалидации уже открытого риска. */
object Ihg3PositionGovernor {
    fun resolve(snapshot: Ihg3Snapshot, nowMs: Long): Ihg3Governor {
        return when (Ihg3DirectionEngine.resolve(snapshot.candles1h, snapshot.candles4h, nowMs)) {
            Ihg3Direction.LONG -> Ihg3Governor.TREND_LONG
            Ihg3Direction.SHORT -> Ihg3Governor.TREND_SHORT
            Ihg3Direction.MIXED -> {
                val closed = Ihg3DirectionEngine.closed(snapshot.candles15m, 900_000L, nowMs)
                // vc417 (п.2): RANGE подтверждается сжатой структурой 15м ИЛИ разнобоем
                // голосов 1H vs 15м — чёткие противоположные голоса на вложенных ТФ признак
                // пилы/боковика, а не скрытого тренда; это смягчает стазис двусторонним гридом.
                val h1 = Ihg3DirectionEngine.vote(Ihg3DirectionEngine.closed(snapshot.candles1h, 3_600_000L, nowMs))
                val m15 = Ihg3DirectionEngine.vote(closed)
                val rangeByVote = h1 != Ihg3Direction.MIXED && m15 != Ihg3Direction.MIXED && h1 != m15
                if (rangeConfirmed(closed) || rangeByVote) Ihg3Governor.RANGE_CONFIRMED
                else Ihg3Governor.TRANSITION
            }
        }
    }

    /** RANGE требует измеримой сжатой структуры; MIXED сам по себе его не доказывает. */
    fun rangeConfirmed(candles: List<Candle>): Boolean {
        if (candles.size < 21) return false
        val window = candles.takeLast(20)
        val atr = Ihg3DirectionEngine.atr(candles)
        if (atr <= 0) return false
        val ema = Ihg3DirectionEngine.ema(candles.map { it.close })
        val high = window.maxOf { it.high }
        val low = window.minOf { it.low }
        val travel = abs(window.last().close - window.first().close)
        return high - low <= 6.0 * atr && travel <= 2.0 * atr && abs(window.last().close - ema) <= 1.5 * atr
    }

    fun allows(governor: Ihg3Governor, side: Ihg3Side): Boolean = when (governor) {
        Ihg3Governor.TREND_LONG -> side == Ihg3Side.LONG
        Ihg3Governor.TREND_SHORT -> side == Ihg3Side.SHORT
        Ihg3Governor.RANGE_CONFIRMED -> true
        Ihg3Governor.TRANSITION -> false
    }

    fun invalidates(governor: Ihg3Governor, side: Ihg3Side): Boolean =
        (governor == Ihg3Governor.TREND_LONG && side == Ihg3Side.SHORT) ||
            (governor == Ihg3Governor.TREND_SHORT && side == Ihg3Side.LONG)
}
