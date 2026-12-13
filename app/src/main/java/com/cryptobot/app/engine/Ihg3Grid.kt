package com.cryptobot.app.engine

import kotlin.math.floor
import kotlin.math.max

/** Чистая геометрия грида: никаких ручек состояния, сети и wall-clock. */
object Ihg3Grid {
    fun step(anchor: Double, atr: Double, config: Ihg3Config): Double = max(
        atr * config.stepAtrMult,
        anchor * 4.0 * (IHG3_MAKER + IHG3_TAKER + SimFillModel.TAKER_SLIPPAGE_PCT / 100.0),
    )

    fun roundDown(value: Double, quantum: Double): Double =
        if (quantum <= 0) value else floor(value / quantum + 1e-9) * quantum

    fun plan(
        botId: String,
        cycleId: String,
        side: Ihg3Side,
        anchor: Double,
        atr: Double,
        equity: Double,
        generation: Long,
        nowMs: Long,
        config: Ihg3Config,
        rules: Ihg3Rules,
    ): List<Ihg3Leg> {
        if (anchor <= 0 || atr <= 0 || equity <= 0) return emptyList()
        val step = step(anchor, atr, config)
        return (0 until config.levels).mapNotNull { level ->
            val rawPrice = if (side == Ihg3Side.LONG) anchor - step * (level + 1)
                else anchor + step * (level + 1)
            val price = roundDown(rawPrice, rules.tickSize)
            if (price <= 0) return@mapNotNull null
            val rawQty = equity * config.legEquityPct / 100.0 * config.leverage / price
            val qty = roundDown(rawQty, rules.qtyStep)
            if (qty < rules.minQty || qty * price < rules.minNotional) return@mapNotNull null
            val tp = roundDown(if (side == Ihg3Side.LONG) price + step else price - step, rules.tickSize)
            if (tp <= 0) return@mapNotNull null
            val id = "$botId-$cycleId-${side.name}-$level-$generation"
            Ihg3Leg(
                id = id, cycleId = cycleId, side = side, level = level, generation = generation.toInt(),
                qty = qty, limitPrice = price, tpPrice = tp, status = Ihg3LegStatus.PLACED,
                createdMs = nowMs, clientOrderId = id.take(36),
            )
        }
    }

    fun disaster(side: Ihg3Side, legs: List<Ihg3Leg>, atr: Double, config: Ihg3Config): Double {
        val last = legs.maxByOrNull { it.level }?.limitPrice ?: return 0.0
        return if (side == Ihg3Side.LONG) last - atr * config.stopAtrMult
            else last + atr * config.stopAtrMult
    }

    fun nearestDistanceAtr(side: Ihg3Side, legs: List<Ihg3Leg>, price: Double, atr: Double): Double? {
        if (atr <= 0) return null
        return legs.filter { it.side == side && it.activeEntry }
            .minOfOrNull { kotlin.math.abs(it.limitPrice - price) / atr }
    }

    fun mustReanchor(legs: List<Ihg3Leg>, price: Double, atr: Double): Boolean {
        if (legs.any { it.openPosition }) return false
        val d = nearestDistanceAtr(legs.firstOrNull()?.side ?: return false, legs, price, atr) ?: return false
        return d > 2.0
    }

    fun economicRoundNet(side: Ihg3Side, entry: Double, tp: Double, qty: Double): Double {
        val gross = if (side == Ihg3Side.LONG) (tp - entry) * qty else (entry - tp) * qty
        return gross - entry * qty * IHG3_MAKER - tp * qty * IHG3_MAKER
    }
}
