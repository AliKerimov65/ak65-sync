package com.cryptobot.app.engine

import com.cryptobot.app.data.Candle
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max

/** Детерминированный предрасчёт фиксированной GCX-style сетки без торговых команд. */
object Ihg3Gcx {
    data class Candidate(
        val config: Ihg3Config,
        val band: IhgFloatingGrid.Band,
        val plan: Ihg3Risk.Plan,
        val preview: Preview,
    )

    data class Preview(
        val lowerPrice: Double,
        val upperPrice: Double,
        val atr: Double,
        val mode: String,
        val levels: Int,
        val initialOrders: Int,
        val initialQty: Double,
        val initialNotionalUsdt: Double,
        val initialMarginUsdt: Double,
        val minCycleNetUsdt: Double,
        val riskLongUsdt: Double,
        val riskShortUsdt: Double,
        val valid: Boolean,
        val reason: String,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("lowerPrice", lowerPrice); put("upperPrice", upperPrice); put("atr", atr)
            put("mode", mode); put("levels", levels); put("initialOrders", initialOrders)
            put("initialQty", initialQty); put("initialNotionalUsdt", initialNotionalUsdt)
            put("initialMarginUsdt", initialMarginUsdt); put("minCycleNetUsdt", minCycleNetUsdt)
            put("riskLongUsdt", riskLongUsdt); put("riskShortUsdt", riskShortUsdt)
            put("valid", valid); put("reason", reason)
        }
    }

    /** Диапазон по фактическим экстремумам закрытых 15m, а не прогноз направления по индикатору. */
    fun band(candles: List<Candle>, price: Double, bufferAtrMult: Double): IhgFloatingGrid.Band? {
        if (price <= 0 || candles.size < 34) return null
        val window = candles.takeLast(64)
        val tr = window.mapIndexed { i, c ->
            val previous = if (i == 0) c.close else window[i - 1].close
            maxOf(c.high - c.low, abs(c.high - previous), abs(c.low - previous))
        }
        val atr = tr.takeLast(14).average()
        if (atr <= 0 || !atr.isFinite()) return null
        val buffer = atr * bufferAtrMult.coerceIn(0.1, 5.0)
        val lower = minOf(window.minOf { it.low }, price) - buffer
        val upper = maxOf(window.maxOf { it.high }, price) + buffer
        if (lower <= 0 || upper <= lower) return null
        return IhgFloatingGrid.Band((lower + upper) / 2.0, atr, lower, upper)
    }

    fun cycleNet(side: Ihg3Side, entry: Double, tp: Double, qty: Double, initialTaker: Boolean): Double {
        if (entry <= 0 || tp <= 0 || qty <= 0) return Double.NEGATIVE_INFINITY
        val exit = SimFillModel.takerFill(side == Ihg3Side.SHORT, tp).price
        val gross = (if (side == Ihg3Side.LONG) exit - entry else entry - exit) * qty
        val entryRate = if (initialTaker) IHG3_TAKER else IHG3_MAKER
        return gross - entry * qty * entryRate - exit * qty * IHG3_TAKER
    }

    fun candidate(
        source: Ihg3Config,
        mode: String,
        band: IhgFloatingGrid.Band,
        price: Double,
        rules: Ihg3Rules,
    ): Candidate {
        val cfg = source.copy(gridStyle = "GCX", gridMode = mode, followMode = "OFF").normalized()
        val disasterL = band.lower - cfg.breakoutAtrMult * band.atr
        val disasterS = band.upper + cfg.breakoutAtrMult * band.atr
        val plan = Ihg3Risk.plan(cfg, band.lower, band.upper, disasterL, disasterS, price, rules)
        val levels = Ihg3Risk.levels(cfg, band.lower, band.upper)
        val sides = when (mode) {
            "LONG" -> setOf(Ihg3Side.LONG)
            "SHORT" -> setOf(Ihg3Side.SHORT)
            else -> Ihg3Side.entries.toSet()
        }
        var initialOrders = 0
        var initialQty = 0.0
        var initialNotional = 0.0
        var minNet = Double.POSITIVE_INFINITY
        var validLevels = 0
        sides.forEach { side ->
            val allowed = if (side == Ihg3Side.LONG) plan.allowedLong else plan.allowedShort
            allowed.forEach { index ->
                if (index !in levels.indices) return@forEach
                val tpIndex = if (side == Ihg3Side.LONG) index + 1 else index - 1
                if (tpIndex !in levels.indices) return@forEach
                val entry = levels[index]
                val qty = if (plan.baseQty > 0) Ihg3Grid.roundDown(plan.baseQty, rules.qtyStep)
                    else Ihg3Grid.roundDown(plan.legMargin * cfg.leverage / entry, rules.qtyStep)
                val initial = (side == Ihg3Side.LONG && entry >= price) || (side == Ihg3Side.SHORT && entry <= price)
                val actualEntry = if (initial) SimFillModel.takerFill(side == Ihg3Side.LONG, price).price else entry
                val net = cycleNet(side, actualEntry, levels[tpIndex], qty, initial)
                if (qty >= rules.minQty && entry * qty >= rules.minNotional && net > 0) validLevels++
                minNet = minOf(minNet, net)
                if (initial) {
                    initialOrders++
                    initialQty += qty
                    initialNotional += actualEntry * qty
                }
            }
        }
        if (minNet == Double.POSITIVE_INFINITY) minNet = 0.0
        val risk = when (mode) {
            "LONG" -> plan.riskLong
            "SHORT" -> plan.riskShort
            else -> max(plan.riskLong, plan.riskShort)
        }
        val inside = price in band.lower..band.upper
        val valid = inside && validLevels > 0 && minNet > 0 && risk <= cfg.maxLossUsdt + 1e-9
        val reason = when {
            !inside -> "GCX WAIT: цена вне фиксированного диапазона; новые входы запрещены"
            validLevels == 0 -> "Нет уровней, проходящих minQty/minNotional с положительным нетто"
            minNet <= 0 -> "Шаг слишком плотный: издержки делают PnL уровня неположительным"
            risk > cfg.maxLossUsdt -> "Worst-case ${"%.2f".format(risk)} USDT превышает maxLoss ${cfg.maxLossUsdt}"
            else -> "Диапазон, нетто уровня и worst-case валидны; стартовых taker-ордеров: $initialOrders"
        }
        return Candidate(cfg, band, plan, Preview(
            band.lower, band.upper, band.atr, mode, cfg.levels, initialOrders, initialQty,
            initialNotional, initialNotional / cfg.leverage, minNet, plan.riskLong, plan.riskShort, valid, reason))
    }

    /** Ближайшее к запрошенному N, для которого каждый допустимый уровень имеет положительное нетто. */
    fun autoCandidate(
        source: Ihg3Config,
        mode: String,
        band: IhgFloatingGrid.Band,
        price: Double,
        rules: Ihg3Rules,
    ): Candidate? {
        val requested = source.levels.coerceIn(2, 20)
        return (2..20).map { candidate(source.copy(levels = it), mode, band, price, rules) }
            .filter { it.preview.valid }
            .minWithOrNull(compareBy<Candidate> { abs(it.config.levels - requested) }
                .thenByDescending { it.preview.minCycleNetUsdt })
    }
}
