package com.cryptobot.app.engine

import kotlin.math.floor
import kotlin.math.round

/** Фиксированная двусторонняя сетка из bybit_hedge_grid.py: L_k=P0*(1+k*step). */
object Ihg3Grid {
    const val DEFAULT_LEVELS = 8
    const val LOCK_LEVEL = 10_000
    const val MIN_STEP_PCT = 0.3
    const val MAX_LOSS_FRAC = 0.50
    const val BREACH_EXTRA_STEPS = 0.5
    const val LOCK_ARM = 0.005
    const val LOCK_RELEASE = 0.003
    const val LOCK_MIN_PROFIT = 0.0010

    fun roundDown(value: Double, quantum: Double): Double =
        if (quantum <= 0) value else floor(value / quantum + 1e-9) * quantum

    fun roundPrice(value: Double, tick: Double): Double =
        if (tick <= 0) value else round(value / tick) * tick

    fun level(anchor: Double, stepPct: Double, k: Int, tick: Double): Double =
        roundPrice(anchor * (1.0 + k * stepPct / 100.0), tick)

    fun boundary(anchor: Double, stepPct: Double, levels: Int, upper: Boolean): Double =
        anchor * (1.0 + (if (upper) 1 else -1) * (levels + BREACH_EXTRA_STEPS) * stepPct / 100.0)

    data class Sizing(
        val qty: Double,
        val maxBoundaryLoss: Double,
        val block: String = "",
    )

    /** Прямая маржа ноги необязательна: 0 сохраняет прежний sizing существующих конфигураций. */
    fun sizing(anchor: Double, config: Ihg3Config, rules: Ihg3Rules): Sizing {
        if (anchor <= 0 || config.paperEquityUsdt <= 0 || config.leverage < 1)
            return Sizing(0.0, 0.0, "SESSION: невалидные цена, маржа или плечо")
        val n = config.levels
        val legMargin = config.marginPerLegUsdt.takeIf { it > 0 } ?: (config.paperEquityUsdt / (2.0 * n))
        if (legMargin <= 0) return Sizing(0.0, 0.0, "SESSION: невалидная маржа ноги")
        val lotUsdt = legMargin * config.leverage
        val qty = roundDown(lotUsdt / anchor, rules.qtyStep)
        if (qty < rules.minQty || qty * anchor < rules.minNotional)
            return Sizing(qty, 0.0, "SESSION: нога ниже minQty/minNotional; увеличь маржу ноги или плечо")
        val loss = maxBoundaryLoss(anchor, qty, config.levels, config.gridStepPct)
        if (loss > MAX_LOSS_FRAC * config.paperEquityUsdt)
            return Sizing(qty, loss, "SESSION: плавающий минус на границе ${"%.2f".format(loss)} USDT > 50% маржи")
        return Sizing(qty, loss)
    }

    fun maxBoundaryLoss(anchor: Double, qty: Double, levels: Int, stepPct: Double): Double =
        qty * anchor * stepPct / 100.0 * levels * (levels - 1) / 2.0

    /** Только одна следующая нога вперёд на каждую сторону. levelIndex=0 → L±1. */
    fun entry(
        botId: String,
        cycleId: String,
        side: Ihg3Side,
        levelIndex: Int,
        anchor: Double,
        stepPct: Double,
        qty: Double,
        nowMs: Long,
        rules: Ihg3Rules,
    ): Ihg3Leg? {
        val sign = if (side == Ihg3Side.SHORT) 1 else -1
        val limit = level(anchor, stepPct, sign * (levelIndex + 1), rules.tickSize)
        val tp = level(anchor, stepPct, sign * levelIndex, rules.tickSize)
        if (limit <= 0 || tp <= 0 || qty <= 0) return null
        val id = "$botId-$cycleId-${side.name}-G${levelIndex + 1}-$nowMs"
        return Ihg3Leg(
            id = id, cycleId = cycleId, side = side, level = levelIndex,
            generation = cycleId.toLongOrNull()?.toInt() ?: 0, qty = qty,
            limitPrice = limit, tpPrice = tp, status = Ihg3LegStatus.PLACED,
            createdMs = nowMs, clientOrderId = id.take(36),
            riskUsdt = maxBoundaryLoss(anchor, qty, levelIndex + 2, stepPct),
        )
    }

    fun lockExit(entry: Double, side: Ihg3Side, tick: Double): Double {
        val dir = if (side == Ihg3Side.LONG) 1 else -1
        return roundPrice(entry * (1.0 + dir * LOCK_MIN_PROFIT), tick)
    }

    fun economicRoundNet(side: Ihg3Side, entry: Double, tp: Double, qty: Double): Double {
        val gross = if (side == Ihg3Side.LONG) (tp - entry) * qty else (entry - tp) * qty
        return gross - entry * qty * IHG3_MAKER - tp * qty * IHG3_MAKER
    }
}
