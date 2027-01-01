package com.cryptobot.app.engine

import org.json.JSONArray
import org.json.JSONObject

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
    val regimeMode: String = "NEUTRAL",
    val regimeReason: String = "",
    val entriesAllowed: Boolean = false,
    val proposalValid: Boolean = false,
    val changes: List<String> = emptyList(),
    val gcx: Ihg3Gcx.Preview? = null,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("source", "LOCAL_DETERMINISTIC")
        put("summary", summary); put("market", market)
        put("warnings", JSONArray(warnings)); put("suggestions", JSONArray(suggestions))
        put("proposedConfig", ihg3ConfigToJson(proposedConfig))
        put("riskLong", riskLong); put("riskShort", riskShort)
        put("budgetLong", budgetLong); put("budgetShort", budgetShort)
        put("regimeMode", regimeMode); put("regimeReason", regimeReason)
        put("entriesAllowed", entriesAllowed); put("proposalValid", proposalValid)
        put("changes", JSONArray(changes))
        gcx?.let { put("gcx", it.toJson()) }
        put("executionAllowed", false)
    }
}

object Ihg3Advisor {
    fun analyze(config: Ihg3Config, state: Ihg3State, snapshot: Ihg3Snapshot?): Ihg3Advice {
        val cfg = config.normalized()
        if (cfg.gridStyle == "GCX") return analyzeGcx(cfg, state, snapshot)
        val rules = snapshot?.rules ?: Ihg3Rules()
        val nowMs = snapshot?.priceAtMs ?: state.lastPriceMs
        val closed15m = snapshot?.candles15m?.filter { it.startTime + 900_000L <= nowMs }.orEmpty()
        val closed1h = snapshot?.candles1h?.filter { it.startTime + 3_600_000L <= nowMs }.orEmpty()
        val closed4h = snapshot?.candles4h?.filter { it.startTime + 14_400_000L <= nowMs }.orEmpty()
        val price = snapshot?.price?.takeIf { it > 0 } ?: state.lastPrice
        val band = IhgFloatingGrid.band(closed15m, cfg.bandAtrMult)
        val auto = IhgAutoDirection.decide(closed1h, closed4h, nowMs, band, price)
        val lower = band?.lower ?: state.anchorL
        val upper = band?.upper ?: state.anchorS
        val atr = band?.atr ?: state.bandAtr
        val disasterL = if (lower > 0 && atr > 0) lower - cfg.breakoutAtrMult * atr else state.disasterL
        val disasterS = if (upper > 0 && atr > 0) upper + cfg.breakoutAtrMult * atr else state.disasterS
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
        if (!auto.entriesAllowed) warnings += auto.reason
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
        suggestions += "AUTO использует только закрытые 1H/4H и подтверждение двумя 1H; при нехватке данных новые входы запрещены."
        suggestions += "Перед любым LIVE нужна отдельная положительная SIM-эпоха; этот анализ не доказывает прибыльность."

        val proposed = cfg.copy(
            directionAuto = true,
            gridMode = auto.targetMode,
            autoRiskSizing = true,
            followMode = "FLAT_ONLY",
            marginPerLegUsdt = if (cfg.baseQtyPerLeg <= 0 && plan != null && plan.legMargin > 0) plan.legMargin else cfg.marginPerLegUsdt,
            baseQtyPerLeg = if (cfg.baseQtyPerLeg > 0 && plan != null && plan.baseQty > 0) plan.baseQty else cfg.baseQtyPerLeg,
        ).normalized()
        val changes = buildList {
            if (cfg.directionAuto != proposed.directionAuto) add("AUTO-направление: ${cfg.directionAuto} → ${proposed.directionAuto}")
            if (cfg.gridMode != proposed.gridMode) add("Стартовый режим: ${cfg.gridMode} → ${proposed.gridMode}")
            if (cfg.autoRiskSizing != proposed.autoRiskSizing) add("AUTO-RISK: ${cfg.autoRiskSizing} → ${proposed.autoRiskSizing}")
            if (cfg.followMode != proposed.followMode) add("Follow: ${cfg.followMode} → ${proposed.followMode}")
            if (cfg.marginPerLegUsdt != proposed.marginPerLegUsdt)
                add("Маржа ноги: ${"%.8f".format(cfg.marginPerLegUsdt)} → ${"%.8f".format(proposed.marginPerLegUsdt)} USDT")
            if (cfg.baseQtyPerLeg != proposed.baseQtyPerLeg)
                add("Base qty: ${"%.8f".format(cfg.baseQtyPerLeg)} → ${"%.8f".format(proposed.baseQtyPerLeg)}")
            if (isEmpty()) add("Числовые параметры сохранены; подтвержден текущий риск-план")
        }
        val market = when {
            band == null -> "Рынок: ожидание достаточного числа закрытых 15m-свечей; диапазон не классифицируется."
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
        val sideHasLevels = plan != null && when (auto.targetMode) {
            "LONG" -> plan.allowedLong.isNotEmpty()
            "SHORT" -> plan.allowedShort.isNotEmpty()
            else -> plan.allowedLong.isNotEmpty() || plan.allowedShort.isNotEmpty()
        }
        val proposalValid = auto.entriesAllowed && sideHasLevels
        val summary = if (!proposalValid) "Проект сохранён только для просмотра: сейчас AUTO WAIT или нет допустимого риск-плана; новые входы не разрешены."
            else "Проект готов к ручному сохранению: AUTO ${auto.targetMode}, worst-case LONG ${"%.2f".format(plan?.riskLong ?: 0.0)} / SHORT ${"%.2f".format(plan?.riskShort ?: 0.0)} USDT при maxLoss ${cfg.maxLossUsdt}."
        return Ihg3Advice(summary, market, warnings.distinct(), suggestions.distinct(), proposed,
            plan?.riskLong ?: 0.0, plan?.riskShort ?: 0.0, plan?.budgetLong ?: 0.0, plan?.budgetShort ?: 0.0,
            auto.targetMode, auto.reason, auto.entriesAllowed, proposalValid, changes)
    }

    private fun analyzeGcx(config: Ihg3Config, state: Ihg3State, snapshot: Ihg3Snapshot?): Ihg3Advice {
        val rules = snapshot?.rules ?: Ihg3Rules()
        val nowMs = snapshot?.priceAtMs ?: state.lastPriceMs
        val price = snapshot?.price?.takeIf { it > 0 } ?: state.lastPrice
        val closed15m = snapshot?.candles15m?.filter { it.startTime + 900_000L <= nowMs }.orEmpty()
        val closed1h = snapshot?.candles1h?.filter { it.startTime + 3_600_000L <= nowMs }.orEmpty()
        val closed4h = snapshot?.candles4h?.filter { it.startTime + 14_400_000L <= nowMs }.orEmpty()
        val band = Ihg3Gcx.band(closed15m, price, config.bandAtrMult)
        val auto = IhgAutoDirection.decide(closed1h, closed4h, nowMs, band, price)
        val mode = if (config.directionAuto) auto.targetMode else config.gridMode
        val candidate = band?.let { Ihg3Gcx.autoCandidate(config, mode, it, price, rules) }
        val fallback = band?.let { Ihg3Gcx.candidate(config, mode, it, price, rules) }
        val selected = candidate ?: fallback
        val preview = selected?.preview
        val warnings = mutableListOf<String>()
        val suggestions = mutableListOf<String>()
        if (band == null) warnings += "Нужны закрытые 15m и свежая цена: фактический диапазон GCX пока не рассчитан."
        if (state.legs.any { it.openPosition }) warnings += "Открытая корзина не изменяется: проект относится только к следующей сессии после естественного flat."
        if (config.directionAuto && !auto.entriesAllowed) warnings += auto.reason
        if (preview != null && !preview.valid) warnings += preview.reason
        if (candidate == null && fallback != null)
            warnings += "Ни одно N 2–20 не прошло одновременно нетто уровня, minQty/minNotional и maxLoss; запуск должен быть запрещён."
        suggestions += "Диапазон фиксируется по экстремумам последних закрытых 15m с ATR-буфером; recenter и delta-hedge отсутствуют."
        suggestions += "LONG/SHORT создают стартовую позицию только из marketable уровней с taker-комиссией и проскальзыванием; Neutral не создаёт её."
        suggestions += "N выбирается ближайшим к запрошенному среди вариантов с положительным нетто каждого допустимого уровня после издержек."
        suggestions += "Перед любым LIVE нужна отдельная положительная SIM-эпоха; этот предрасчёт не доказывает прибыльность."

        val proposed = (selected?.config ?: config).copy(
            gridStyle = "GCX", gridMode = mode, autoRiskSizing = true, followMode = "OFF", trailingExit = false,
            marginPerLegUsdt = if (config.baseQtyPerLeg <= 0 && selected != null) selected.plan.legMargin else config.marginPerLegUsdt,
            baseQtyPerLeg = if (config.baseQtyPerLeg > 0 && selected != null) selected.plan.baseQty else config.baseQtyPerLeg,
            stopAbovePrice = if (mode != "LONG" && selected != null)
                selected.band.upper + config.breakoutAtrMult * selected.band.atr else config.stopAbovePrice,
            stopBelowPrice = if (mode != "SHORT" && selected != null)
                selected.band.lower - config.breakoutAtrMult * selected.band.atr else config.stopBelowPrice,
            stopInNeutral = mode == "NEUTRAL",
        ).normalized()
        val changes = buildList {
            if (config.gridStyle != proposed.gridStyle) add("Механика: ${config.gridStyle} → GCX FIXED GRID без hedge")
            if (config.gridMode != proposed.gridMode) add("Стартовый режим: ${config.gridMode} → ${proposed.gridMode}")
            if (config.levels != proposed.levels) add("Число интервалов: ${config.levels} → ${proposed.levels}")
            if (config.marginPerLegUsdt != proposed.marginPerLegUsdt)
                add("Маржа ноги: ${"%.8f".format(config.marginPerLegUsdt)} → ${"%.8f".format(proposed.marginPerLegUsdt)} USDT")
            if (config.baseQtyPerLeg != proposed.baseQtyPerLeg)
                add("Base qty: ${"%.8f".format(config.baseQtyPerLeg)} → ${"%.8f".format(proposed.baseQtyPerLeg)}")
            if (config.stopAbovePrice != proposed.stopAbovePrice)
                add("Stop Above: ${"%.8f".format(config.stopAbovePrice)} → ${"%.8f".format(proposed.stopAbovePrice)}")
            if (config.stopBelowPrice != proposed.stopBelowPrice)
                add("Stop Below: ${"%.8f".format(config.stopBelowPrice)} → ${"%.8f".format(proposed.stopBelowPrice)}")
            if (config.followMode != proposed.followMode) add("Диапазон: ${config.followMode} → FIXED/OFF")
            if (isEmpty()) add("Числовые параметры подтверждены без повышения риска")
        }
        val entriesAllowed = preview?.valid == true && (!config.directionAuto || auto.entriesAllowed)
        val reason = if (config.directionAuto) auto.reason
            else "GCX: направление задано вручную; автонастройка рассчитывает диапазон и экономику, а не прогнозирует рынок"
        val summary = if (entriesAllowed && preview != null)
            "Проект GCX ${preview.mode}: N=${preview.levels}, стартовых ордеров ${preview.initialOrders}, " +
                "минимальный нетто уровня ${"%.4f".format(preview.minCycleNetUsdt)} USDT; сохранение только вручную."
            else "Запуск не разрешён: нет валидного GCX-предрасчёта. Проект доступен только для просмотра и ручного исправления."
        val market = if (preview == null) "Фактический диапазон недоступен."
            else "L=${"%.8f".format(preview.lowerPrice)}, U=${"%.8f".format(preview.upperPrice)}, ATR14=${"%.8f".format(preview.atr)}; цена ${price}."
        return Ihg3Advice(summary, market, warnings.distinct(), suggestions.distinct(), proposed,
            preview?.riskLongUsdt ?: 0.0, preview?.riskShortUsdt ?: 0.0,
            selected?.plan?.budgetLong ?: 0.0, selected?.plan?.budgetShort ?: 0.0,
            mode, reason, entriesAllowed, entriesAllowed, changes, preview)
    }
}
