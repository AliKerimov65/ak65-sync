package com.cryptobot.app.engine

import kotlin.math.ceil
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

    data class Sizing(
        val qty: Double,
        val riskQty: Double,
        val targetQty: Double,
        val gridRiskBudget: Double,
        val requiredGridRisk: Double,
        val requiredCampaignRiskPct: Double,
    ) {
        val targetFitsRisk: Boolean get() = requiredGridRisk <= gridRiskBudget + 1e-9
    }

    fun roundUp(value: Double, quantum: Double): Double =
        if (quantum <= 0) value else ceil(value / quantum - 1e-9) * quantum

    /**
     * Равный объём трёх ног. В target-режиме берём худший чистый TP на единицу среди
     * всех LONG/SHORT уровней после округления цен, поэтому каждая нога достигает цели.
     */
    fun sizing(anchor: Double, step: Double, equity: Double, config: Ihg3Config, rules: Ihg3Rules): Sizing {
        if (anchor <= 0 || step <= 0 || equity <= 0)
            return Sizing(0.0, 0.0, 0.0, 0.0, 0.0, 0.0)
        val gridRisk = equity * config.campaignRiskPct / 100.0 * (1.0 - config.runnerRiskShare)
        val lossPerUnit = WORST_LOSS_STEPS * step + GRID_LEVELS * anchor * cycleCostRate()
        val riskQty = roundDown(gridRisk / lossPerUnit, rules.qtyStep)
        var targetQty = 0.0
        if (config.gridTargetNetTpUsdt > 0) {
            var worstUnitNet = Double.POSITIVE_INFINITY
            Ihg3Side.entries.forEach { side ->
                for (level in 0 until GRID_LEVELS) {
                    val rawEntry = if (side == Ihg3Side.LONG) anchor - step * (level + 1)
                        else anchor + step * (level + 1)
                    val rawTp = if (side == Ihg3Side.LONG) anchor - step * level
                        else anchor + step * level
                    val entry = roundDown(rawEntry, rules.tickSize)
                    val tp = roundDown(rawTp, rules.tickSize)
                    if (entry <= 0 || tp <= 0) return Sizing(0.0, riskQty, 0.0, gridRisk,
                        Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY)
                    worstUnitNet = minOf(worstUnitNet, economicRoundNet(side, entry, tp, 1.0))
                }
            }
            if (worstUnitNet > 0 && worstUnitNet.isFinite())
                targetQty = roundUp(config.gridTargetNetTpUsdt / worstUnitNet, rules.qtyStep)
        }
        val qty = if (config.gridTargetNetTpUsdt > 0) targetQty else riskQty
        val requiredRisk = if (qty > 0) maxPlannedLoss(anchor, step, qty) else Double.POSITIVE_INFINITY
        val requiredCampaignPct = requiredRisk / (equity * (1.0 - config.runnerRiskShare)) * 100.0
        return Sizing(qty, riskQty, targetQty, gridRisk, requiredRisk, requiredCampaignPct)
    }

    /** Совместимость replay и старых вызовов; новый цикл использует sizing() с явным отказом. */
    fun qty(anchor: Double, step: Double, equity: Double, config: Ihg3Config, rules: Ihg3Rules): Double =
        sizing(anchor, step, equity, config, rules).qty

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
