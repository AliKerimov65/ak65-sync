package com.cryptobot.app.engine

import kotlin.math.floor
import kotlin.math.max

/** BOUNDED GRID 3+1: три mean-reversion ноги и жёсткая внешняя граница. */
object Ihg3Grid {
    const val GRID_LEVELS = 3
    const val BREAKOUT_BUFFER_STEPS = 0.5
    const val WORST_LOSS_STEPS = 4.5

    fun cycleCostRate(): Double =
        IHG3_MAKER + IHG3_TAKER + SimFillModel.TAKER_SLIPPAGE_PCT / 100.0

    fun step(anchor: Double, atr: Double, config: Ihg3Config, spread: Double = 0.0): Double = max(
        atr * config.stepAtrMult,
        max(anchor * 4.0 * cycleCostRate(), spread * 4.0),
    )

    fun roundDown(value: Double, quantum: Double): Double =
        if (quantum <= 0) value else floor(value / quantum + 1e-9) * quantum

    /** Размер одинаковой grid-ноги: 70% общего R остаётся сетке, 30% резервируется runner. */
    fun qty(anchor: Double, step: Double, equity: Double, config: Ihg3Config, rules: Ihg3Rules): Double {
        if (anchor <= 0 || step <= 0 || equity <= 0) return 0.0
        val gridRisk = equity * config.campaignRiskPct / 100.0 * (1.0 - config.runnerRiskShare)
        val lossPerUnit = WORST_LOSS_STEPS * step + GRID_LEVELS * anchor * cycleCostRate()
        return roundDown(gridRisk / lossPerUnit, rules.qtyStep)
    }

    fun maxPlannedLoss(anchor: Double, step: Double, qty: Double): Double =
        qty * (WORST_LOSS_STEPS * step + GRID_LEVELS * anchor * cycleCostRate())

    fun disaster(side: Ihg3Side, anchor: Double, step: Double): Double {
        val distance = (GRID_LEVELS + BREAKOUT_BUFFER_STEPS) * step
        return if (side == Ihg3Side.LONG) anchor - distance else anchor + distance
    }

    fun plan(
        botId: String,
        cycleId: String,
        side: Ihg3Side,
        anchor: Double,
        step: Double,
        qty: Double,
        generation: Long,
        nowMs: Long,
        rules: Ihg3Rules,
    ): List<Ihg3Leg> {
        if (anchor <= 0 || step <= 0 || qty <= 0) return emptyList()
        val legRisk = maxPlannedLoss(anchor, step, qty) / GRID_LEVELS
        return (0 until GRID_LEVELS).mapNotNull { level ->
            val rawEntry = if (side == Ihg3Side.LONG) anchor - step * (level + 1)
                else anchor + step * (level + 1)
            val rawTp = if (side == Ihg3Side.LONG) anchor - step * level else anchor + step * level
            val entry = roundDown(rawEntry, rules.tickSize)
            val tp = roundDown(rawTp, rules.tickSize)
            if (entry <= 0 || tp <= 0 || qty * entry < rules.minNotional) return@mapNotNull null
            val id = "$botId-$cycleId-${side.name}-GRID-$level-$generation"
            Ihg3Leg(
                id = id, cycleId = cycleId, side = side, level = level, generation = generation.toInt(),
                qty = qty, limitPrice = entry, tpPrice = tp, status = Ihg3LegStatus.PLACED,
                createdMs = nowMs, clientOrderId = id.take(36), riskUsdt = legRisk,
            )
        }
    }

    fun economicRoundNet(side: Ihg3Side, entry: Double, tp: Double, qty: Double): Double {
        val gross = if (side == Ihg3Side.LONG) (tp - entry) * qty else (entry - tp) * qty
        return gross - entry * qty * IHG3_MAKER - tp * qty * IHG3_MAKER
    }
}
