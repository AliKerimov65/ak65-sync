package com.cryptobot.app.engine

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

/** Собственный детерминированный аналитик IHG. Только чтение и предложение конфигурации. */
data class Ihg3Advice(
    val summary: String,
    val market: String,
    val warnings: List<String>,
    val suggestions: List<String>,
    val proposedConfig: Ihg3Config,
    val riskLong: Double,
    val riskShort: Double,
    val budgetLong: Double,
    val budgetShort: Double,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("source", "LOCAL_DETERMINISTIC")
        put("summary", summary); put("market", market)
        put("warnings", JSONArray(warnings)); put("suggestions", JSONArray(suggestions))
        put("proposedConfig", ihg3ConfigToJson(proposedConfig))
        put("riskLong", riskLong); put("riskShort", riskShort)
        put("budgetLong", budgetLong); put("budgetShort", budgetShort)
        put("executionAllowed", false)
    }
}

object Ihg3Advisor {
    fun analyze(config: Ihg3Config, state: Ihg3State, snapshot: Ihg3Snapshot?): Ihg3Advice {
        val cfg = config.normalized()
        val rules = snapshot?.rules ?: Ihg3Rules()
        val band = snapshot?.candles15m?.let { IhgFloatingGrid.band(it, cfg.bandAtrMult) }
        val lower = band?.lower ?: state.anchorL
        val upper = band?.upper ?: state.anchorS
        val atr = band?.atr ?: state.bandAtr
        val disasterL = if (lower > 0 && atr > 0) lower - cfg.breakoutAtrMult * atr else state.disasterL
        val disasterS = if (upper > 0 && atr > 0) upper + cfg.breakoutAtrMult * atr else state.disasterS
        val price = snapshot?.price?.takeIf { it > 0 } ?: state.lastPrice
        val plan = if (lower > 0 && upper > lower && disasterL > 0 && disasterS > 0)
            Ihg3Risk.plan(cfg, lower, upper, disasterL, disasterS, price, rules) else null
        val warnings = mutableListOf<String>()
        val suggestions = mutableListOf<String>()
        val requestedMargin = cfg.marginPerLegUsdt.takeIf { it > 0 }
            ?: cfg.paperEquityUsdt / (2.0 * cfg.levels.coerceAtLeast(1))
        val adversePct = if (price > 0 && cfg.baseQtyPerLeg > 0)
            cfg.maxLossUsdt / (cfg.baseQtyPerLeg * price) * 100.0
        else cfg.maxLossUsdt / (requestedMargin * cfg.leverage) * 100.0
        if (adversePct < 1.0) warnings += "Одна нога исчерпывает maxLoss движением примерно ${"%.3f".format(adversePct)}% без полного набора уровней; частые защитные остановки ожидаемы."
        if (state.legs.any { it.openPosition }) warnings += "Есть открытая корзина: предложенные параметры относятся только к следующей сессии на flat."
        if (plan == null) {
            warnings += "Недостаточно данных EMA20/ATR14 или диапазон повреждён: числовой предрасчёт новой сетки недоступен."
        } else {
            if (maxOf(plan.budgetLong, plan.budgetShort) > cfg.maxLossUsdt)
                warnings += "Полная заявленная сетка не вписывается в maxLoss: LONG ${"%.2f".format(plan.budgetLong)}, SHORT ${"%.2f".format(plan.budgetShort)} USDT worst-case."
            if (plan.allowedLong.isEmpty() && plan.allowedShort.isEmpty())
                warnings += "При текущих minQty/minNotional и maxLoss допустимых уровней нет; входы должны остаться запрещены."
            if (!cfg.autoRiskSizing && (plan.allowedLong.size < cfg.levels || plan.allowedShort.size < cfg.levels))
                suggestions += "В ручном режиме останутся только ближайшие уровни. AUTO-RISK вместо этого пропорционально уменьшит ногу."
            suggestions += "Оценка AUTO-RISK: маржа ноги ${"%.2f".format(plan.legMargin)} USDT" +
                if (cfg.baseQtyPerLeg > 0) ", базовый объём ${"%.8f".format(plan.baseQty)}." else "."
        }
        if (cfg.followMode != "FLAT_ONLY") suggestions += "Для Follow выбран FLAT_ONLY: перенос диапазона без открытых позиций и без платного закрытия убыточных ног."
        if (!cfg.trailingExit) suggestions += "Trailing можно включить только после проверки на SIM: фиксированный TP заменяется активацией на соседнем уровне и выходом по откату ${cfg.trailingPct}%."
        if (cfg.reinvest) suggestions += "Reinvest увеличивает только следующий размер из положительного PnL корзины; AUTO-RISK по-прежнему ограничивает его maxLoss."
        suggestions += "Перед любым LIVE нужна отдельная положительная SIM-эпоха; этот анализ не доказывает прибыльность."

        val proposed = cfg.copy(
            autoRiskSizing = true,
            followMode = "FLAT_ONLY",
            marginPerLegUsdt = if (cfg.baseQtyPerLeg <= 0 && plan != null && plan.legMargin > 0) plan.legMargin else cfg.marginPerLegUsdt,
            baseQtyPerLeg = if (cfg.baseQtyPerLeg > 0 && plan != null && plan.baseQty > 0) plan.baseQty else cfg.baseQtyPerLeg,
        ).normalized()
        val market = when {
            band == null -> "Рынок: ожидание достаточного числа закрытых 15m-свечей; режим не классифицируется."
            price <= 0 -> "Диапазон рассчитан, но свежая цена отсутствует."
            else -> {
                val position = (price - band.lower) / (band.upper - band.lower)
                val regime = when {
                    position < 0.0 || position > 1.0 -> "цена вне диапазона; сетка должна ждать подтверждения"
                    position in 0.35..0.65 -> "цена в центральной части диапазона"
                    else -> "цена ближе к границе диапазона"
                }
                "EMA20 ${"%.4f".format(band.center)}, ATR14 ${"%.4f".format(band.atr)}; $regime."
            }
        }
        val summary = if (plan == null) "Конфигурация не допускается к запуску: сначала нужен валидный диапазон и предрасчёт риска."
            else "Предрасчёт выполнен: после AUTO-RISK worst-case LONG ${"%.2f".format(plan.riskLong)} / SHORT ${"%.2f".format(plan.riskShort)} USDT при maxLoss ${cfg.maxLossUsdt}."
        return Ihg3Advice(summary, market, warnings.distinct(), suggestions.distinct(), proposed,
            plan?.riskLong ?: 0.0, plan?.riskShort ?: 0.0, plan?.budgetLong ?: 0.0, plan?.budgetShort ?: 0.0)
    }
}
