package com.cryptobot.app.rescue

import kotlin.math.abs

/**
 * R92 «Спасатель» §6: сценарная матрица S0–S6 — генерация планов с ценами,
 * объёмами и суммами; ранжирование по ожидаемому результату × эмпирическая
 * вероятность − штраф за прирост риска. Усреднение — только при строгом
 * наборе условий; сценарий без итогового стопа не предлагается. Чистая JVM.
 */
object RescuePlanner {

    const val AVG_MAX_LEVERAGE = 5.0      // усреднение только при плече ≤ 5×
    const val AVG_LEVEL_ATR4H = 1.5       // сильный уровень в пределах 1.5×ATR(4h) (внутренний порог детекции, не биржевой уровень — R237)
    const val RISK_CAP_EQUITY = 0.015     // макс. убыток сценария усреднения — 1.5% эквити
    const val FLIP_CONSENSUS = 0.6        // разворот: консенсус 1h против позиции ≥ 0.6
    const val HEDGE_PROB_MIN = 0.35       // замок: P(возврат к входу за 72ч) ≥ 35%

    data class Context(
        val equity: Double,
        val freeMargin: Double,
        val hedgeMode: Boolean,
        val atr4hAbs: Double,
    )

    fun build(inp: RescueAnalyzer.Input, s: RescueAnalyzer.Slice, ctx: Context): List<RescueScenario> {
        val out = mutableListOf<RescueScenario>()
        val dir = if (inp.isLong) 1.0 else -1.0
        val px = inp.mark
        // просадка в ×ATR относительно стороны позиции: отрицательное значение = позиция в убытке
        val drawdownAtr = if (s.atr1hAbs > 0) (px - inp.entry) * dir / s.atr1hAbs else 0.0
        val underwater = drawdownAtr < 0
        val lossNow = -inp.uPnl                       // >0 — текущий убыток
        val margin = if (inp.leverage > 0) inp.qty * px / inp.leverage else 0.0
        val probBe = s.probBreakeven72
        val tTp1 = s.targets.firstOrNull { it.label == "TP1" }
        val tp1Price = tTp1?.price ?: (px + dir * 1.48 * s.atr1hAbs)   // R233: ПЕРЕД круглым 1.5
        // стоп-план: ближайший сильный уровень за ценой −/+ 0.36×ATR (R233); не дальше риска 2% эквити
        val ownLevel = if (inp.isLong) s.supports.firstOrNull()?.first else s.resistances.firstOrNull()?.first
        val slPlan = when {
            ownLevel != null -> ownLevel - dir * 0.36 * s.atr1hAbs   // R233: буфер стопа ЗА круглым 0.3
            else -> px - dir * 1.2 * s.atr1hAbs
        }
        val slRiskUsdt = inp.qty * abs(px - slPlan)
        val riskCap2pct = 0.02 * ctx.equity
        val slCapped = if (ctx.equity > 0 && slRiskUsdt > riskCap2pct)
            px - dir * (riskCap2pct / inp.qty)
        else slPlan
        val keyBroken = underwater && ownLevel != null &&
            ((inp.isLong && px < ownLevel) || (!inp.isLong && px > ownLevel))

        // ---------- S1 «Держать по плану» ----------
        run {
            val ok = s.phs >= 50 && drawdownAtr >= -2.0 && !keyBroken
            val needStop = inp.exchangeSl <= 0 ||
                abs(px - inp.exchangeSl) > abs(px - slCapped) * 1.5
            val ev = if (tTp1 != null) (tTp1.prob * inp.qty * abs(tp1Price - px)) -
                (1.0 - tTp1.prob) * inp.qty * abs(px - slCapped) else null
            out += RescueScenario(
                code = "S1", title = "Держать по плану",
                summary = if (ok) "Здоровье ${s.phs} ≥ 50, просадка ${RescueAnalyzer.fmt2(drawdownAtr)}×ATR в пределах нормы, структура не сломана"
                    else "Не предложен: здоровье ${s.phs} < 50 или структура сломана",
                steps = if (ok) listOf(
                    "Биржевой SL ${RescueAnalyzer.fmtPx(slCapped)} (риск ${RescueAnalyzer.fmt2(inp.qty * abs(px - slCapped))} USDT)" +
                        if (needStop) " — установить/подтянуть" else " — действующий достаточен",
                    "TP1 ${RescueAnalyzer.fmtPx(tp1Price)} по уровню",
                    "P(TP1 ≤72ч) = ${pct(tTp1?.prob ?: 0.0)} (n=${tTp1?.n ?: 0}), медиана ~${(tTp1?.medianHours ?: 0.0).toInt()} ч",
                ) else emptyList(),
                expectedUsdt = ev,
                probText = "P(безубыток ≤72ч) = ${pct(probBe)}",
                warn = null,
                action = if (ok && needStop) RescueAction.SetProtection(slCapped, tp1Price,
                    listOf("SL ${RescueAnalyzer.fmtPx(slCapped)} (было: " +
                        (if (inp.exchangeSl > 0) RescueAnalyzer.fmtPx(inp.exchangeSl) else "нет") + ")",
                        "TP ${RescueAnalyzer.fmtPx(tp1Price)}",
                        "Риск при стопе: ${RescueAnalyzer.fmt2(inp.qty * abs(px - slCapped))} USDT"))
                else null,
                rank = if (ok) (ev ?: 0.0) * (tTp1?.prob ?: 0.5) else Double.NEGATIVE_INFINITY,
            )
        }

        // ---------- S2 «Усреднение» ----------
        run {
            val level = ownLevel
            val levelDistAtr4 = if (level != null && ctx.atr4hAbs > 0) abs(px - level) / ctx.atr4hAbs else Double.MAX_VALUE
            val fundingOk = !(kotlin.math.sign(inp.fundingRate) == dir && abs(inp.fundingRate) >= 0.0001)
            val addQty = inp.qty                                  // вариант 1× по умолчанию
            val addNotional = addQty * (level ?: px)
            val addMargin = if (inp.leverage > 0) addNotional / inp.leverage else addNotional
            val gates = listOfNotNull(
                if (inp.regime != com.cryptobot.app.indicators.ActaRegime.Regime.RANGE &&
                    inp.regime != com.cryptobot.app.indicators.ActaRegime.Regime.CHOP)
                    "режим не RANGE/CHOP (усреднение против тренда запрещено)" else null,
                if (level == null || levelDistAtr4 > AVG_LEVEL_ATR4H) "сильного уровня в пределах ${AVG_LEVEL_ATR4H}×ATR(4h) нет" else null,
                if ((s.supports.firstOrNull()?.second ?: 0) < 2 && (s.resistances.firstOrNull()?.second ?: 0) < 2)
                    "уровень слабый (< 2 касаний)" else null,
                if (!fundingOk) "фандинг против позиции" else null,
                if (inp.leverage > AVG_MAX_LEVERAGE) "плечо ${RescueAnalyzer.fmt2(inp.leverage)} > ${AVG_MAX_LEVERAGE.toInt()}×" else null,
                if (ctx.freeMargin < 2 * addMargin) "свободной маржи < 2× добавки" else null,
                if (!underwater) "позиция не в просадке — усреднять нечего" else null,
            )
            if (gates.isEmpty() && level != null) {
                val newQty = inp.qty + addQty
                val newAvg = (inp.qty * inp.entry + addQty * level) / newQty
                val slAfter = level - dir * 0.3 * ctx.atr4hAbs
                val maxLoss = newQty * abs(newAvg - slAfter)
                if (maxLoss <= RISK_CAP_EQUITY * ctx.equity) {
                    val ev = probBe * (newQty * abs(level - newAvg)) - (1.0 - probBe) * maxLoss
                    out += RescueScenario(
                        code = "S2", title = "Усреднение у уровня",
                        summary = "Все условия соблюдены: режим ${inp.regime.ru}, сильный уровень ${RescueAnalyzer.fmtPx(level)} " +
                            "в ${RescueAnalyzer.fmt2(levelDistAtr4)}×ATR(4h), плечо ${RescueAnalyzer.fmt2(inp.leverage)}×",
                        steps = listOf(
                            "Лимит-ордер +${RescueAnalyzer.fmt3(addQty)} по ${RescueAnalyzer.fmtPx(level)} (номинал ${RescueAnalyzer.fmt2(addNotional)} USDT, маржа ~${RescueAnalyzer.fmt2(addMargin)})",
                            "Новый средний вход: ${RescueAnalyzer.fmtPx(newAvg)}",
                            "Стоп всей позиции за уровнем: ${RescueAnalyzer.fmtPx(slAfter)} → макс. убыток ${RescueAnalyzer.fmt2(maxLoss)} USDT (≤ ${(RISK_CAP_EQUITY * 100).toInt()}% эквити)",
                            "P(выход в ноль ≤72ч) = ${pct(probBe)} эмпирически",
                        ),
                        expectedUsdt = ev,
                        probText = "P(безубыток ≤72ч) = ${pct(probBe)}",
                        warn = "Усреднение удваивает и риск: при сломе уровня убыток придёт по двойному объёму",
                        action = RescueAction.Average(addQty, level, slAfter,
                            listOf("Лимит BUY/SELL ${RescueAnalyzer.fmt3(addQty)} по ${RescueAnalyzer.fmtPx(level)}",
                                "Стоп всей позиции: ${RescueAnalyzer.fmtPx(slAfter)}",
                                "Макс. убыток при стопе: ${RescueAnalyzer.fmt2(maxLoss)} USDT")),
                        rank = ev * probBe - maxLoss * 0.3,   // штраф за прирост риска
                    )
                } else {
                    out += RescueScenario("S2", "Усреднение у уровня",
                        "Не предложено: макс. убыток при стопе ${RescueAnalyzer.fmt2(maxLoss)} USDT > ${(RISK_CAP_EQUITY * 100).toInt()}% эквити",
                        emptyList(), null, "", null, null, Double.NEGATIVE_INFINITY)
                }
            } else {
                out += RescueScenario("S2", "Усреднение у уровня",
                    "Не предложено: " + gates.joinToString("; "), emptyList(), null, "", null, null,
                    Double.NEGATIVE_INFINITY)
            }
        }

        // ---------- S3 «Сокращение» ----------
        run {
            val liqClose = s.liqDistAtr in 0.01..2.5
            val marginTight = ctx.equity > 0 && ctx.freeMargin / ctx.equity < 0.1
            val ok = s.phs in 30..55 && underwater && (liqClose || marginTight || keyBroken ||
                (s.phs < 45))
            if (ok) {
                val closeQty = inp.qty * 0.5
                val lockedLoss = lossNow * 0.5
                val freed = if (inp.leverage > 0) closeQty * px / inp.leverage else 0.0
                val restQty = inp.qty - closeQty
                val ev = -lockedLoss + tTp1!!.prob * restQty * abs(tp1Price - px) -
                    (1.0 - tTp1.prob) * restQty * abs(px - s.breakevenNet) * 0.5
                out += RescueScenario(
                    code = "S3", title = "Сокращение 50%",
                    summary = "Здоровье ${s.phs} (тревожно), " +
                        (if (liqClose) "ликвидация в ${RescueAnalyzer.fmt2(s.liqDistAtr)}×ATR" else "структура сомнительная") +
                        " — зафиксировать половину убытка, остатку дать шанс без риска ликвидации",
                    steps = listOf(
                        "Закрыть ${RescueAnalyzer.fmt3(closeQty)} тейкером сейчас → фиксируется убыток ${RescueAnalyzer.fmt2(lockedLoss)} USDT",
                        "Высвобождается маржа ~${RescueAnalyzer.fmt2(freed)} USDT, давление на счёт падает",
                        "На остаток ${RescueAnalyzer.fmt3(restQty)}: SL в безубыток нетто ${RescueAnalyzer.fmtPx(s.breakevenNet)}, TP1 ${RescueAnalyzer.fmtPx(tp1Price)}",
                        "P(TP1 ≤72ч) = ${pct(tTp1.prob)} (n=${tTp1.n})",
                    ),
                    expectedUsdt = ev,
                    probText = "P(остаток к TP1 ≤72ч) = ${pct(tTp1.prob)}",
                    warn = null,
                    action = RescueAction.Reduce(closeQty, 50, s.breakevenNet, tp1Price,
                        listOf("Закрыть ${RescueAnalyzer.fmt3(closeQty)} тейкером (убыток ~${RescueAnalyzer.fmt2(lockedLoss)} USDT)",
                            "Остаток ${RescueAnalyzer.fmt3(restQty)}: SL ${RescueAnalyzer.fmtPx(s.breakevenNet)} (безубыток нетто)",
                            "TP остатка: ${RescueAnalyzer.fmtPx(tp1Price)}")),
                    rank = ev,
                )
            } else {
                out += RescueScenario("S3", "Сокращение",
                    "Не предложено: здоровье ${s.phs} вне 30–55 или нет угрозы марже/ликвидации",
                    emptyList(), null, "", null, null, Double.NEGATIVE_INFINITY)
            }
        }

        // ---------- S4 «Замок» (хедж) ----------
        run {
            val ok = s.phs < 40 && probBe >= HEDGE_PROB_MIN && ctx.hedgeMode && underwater
            if (ok) {
                val cost = 2.0 * inp.qty * px * inp.takerFee + abs(inp.fundingRate) * inp.qty * px * 3
                out += RescueScenario(
                    code = "S4", title = "Замок (хедж)",
                    summary = "Здоровье ${s.phs} < 40, но P(возврат к входу ≤72ч) = ${pct(probBe)} ≥ ${pct(HEDGE_PROB_MIN)} — " +
                        "заморозить ПнЛ и купить время",
                    steps = listOf(
                        "Рыночный ордер ${RescueAnalyzer.fmt3(inp.qty)} в противоположную сторону — ПнЛ заморожен",
                        "Стоимость замка: ~${RescueAnalyzer.fmt2(cost)} USDT (двойные комиссии + фандинг обеих ног)",
                        "Триггер раскрытия: консенсус 15m ≥ +0.5 в вашу сторону или касание ${RescueAnalyzer.fmtPx(tp1Price)} — закрыть встречную ногу",
                    ),
                    expectedUsdt = inp.uPnl - cost,
                    probText = "P(возврат ≤72ч) = ${pct(probBe)}",
                    warn = "Замок НЕ уменьшает убыток — он покупает время и стоит комиссии",
                    action = RescueAction.Hedge(inp.qty,
                        listOf("Рыночный ордер ${RescueAnalyzer.fmt3(inp.qty)} " +
                            (if (inp.isLong) "SELL" else "BUY") + " (встречная нога)",
                            "Стоимость: ~${RescueAnalyzer.fmt2(cost)} USDT")),
                    rank = probBe * abs(inp.uPnl) * 0.5 - cost,   // замок выкупает время ценой комиссии
                )
            } else {
                val why = when {
                    !ctx.hedgeMode -> "аккаунт не в хедж-режиме"
                    probBe < HEDGE_PROB_MIN -> "P(возврат ≤72ч) = ${pct(probBe)} < ${pct(HEDGE_PROB_MIN)}"
                    else -> "здоровье ${s.phs} ≥ 40 — замок не нужен"
                }
                out += RescueScenario("S4", "Замок (хедж)", "Не предложен: $why",
                    emptyList(), null, "", null, null, Double.NEGATIVE_INFINITY)
            }
        }

        // ---------- S5 «Принять и закрыть» ----------
        run {
            val liqNow = s.liqDistAtr in 0.01..1.0
            val ok = s.phs < 30 || keyBroken || liqNow || (underwater && probBe < 0.15)
            if (ok) {
                val worse = lossNow + inp.qty * 1.5 * s.atr1hAbs   // 25-перцентиль движения против
                val liqLoss = if (inp.liqPrice > 0) margin else 0.0
                val why = when {
                    liqNow -> "до ликвидации ${RescueAnalyzer.fmt2(s.liqDistAtr)}×ATR ≤ 1"
                    keyBroken -> "ключевой уровень сломан"
                    probBe < 0.15 && underwater -> "P(безубыток ≤72ч) = ${pct(probBe)} < 15%"
                    else -> "здоровье ${s.phs} < 30 — все факторы против позиции"
                }
                out += RescueScenario(
                    code = "S5", title = "Принять и закрыть",
                    summary = why,
                    steps = listOf(
                        "Закрыть ${RescueAnalyzer.fmt3(inp.qty)} тейкером сейчас",
                        "Убыток сейчас: ${RescueAnalyzer.fmt2(lossNow)} USDT vs ожидаемый при худшем сценарии ~${RescueAnalyzer.fmt2(worse)} USDT" +
                            (if (liqLoss > 0) " vs потеря маржи при ликвидации ~${RescueAnalyzer.fmt2(liqLoss)} USDT" else ""),
                        "Иногда лучший спасатель — вытащить из воды то, что осталось",
                    ),
                    expectedUsdt = inp.uPnl,
                    probText = "исход немедленный и точный",
                    warn = null,
                    action = RescueAction.CloseAll(inp.qty,
                        listOf("Закрыть ${RescueAnalyzer.fmt3(inp.qty)} тейкером",
                            "Фиксируемый результат: ${RescueAnalyzer.fmtSigned2(inp.uPnl)} USDT")),
                    rank = (s.targets.lastOrNull()?.prob ?: 0.5) * (worse - lossNow) * 0.5,   // премия за избежание худшего, взвешенная его вероятностью
                )
            } else {
                out += RescueScenario("S5", "Принять и закрыть",
                    "Не предложено: здоровье ${s.phs} ≥ 30, уровни целы, ликвидация далеко",
                    emptyList(), null, "", null, null, Double.NEGATIVE_INFINITY)
            }
        }

        // ---------- S6 «Разворот» ----------
        run {
            val consAgainst = inp.consensus1h?.let { (it > 0) != (dir > 0) && abs(it) >= FLIP_CONSENSUS } ?: false
            val trendAgainst = (inp.regime == com.cryptobot.app.indicators.ActaRegime.Regime.TREND_UP && dir < 0) ||
                (inp.regime == com.cryptobot.app.indicators.ActaRegime.Regime.TREND_DOWN && dir > 0)
            val ok = s.phs < 25 && consAgainst && trendAgainst
            if (ok) {
                val flipRisk = 0.01 * ctx.equity
                val flipStopPct = 1.56 * s.atr1hAbs / px   // R233: стоп ЗА круглым 1.5×ATR
                val flipNotional = if (flipStopPct > 0) flipRisk / flipStopPct else 0.0
                val flipQty = flipNotional / px
                out += RescueScenario(
                    code = "S6", title = "Разворот (flip)",
                    summary = "Все факторы против позиции (здоровье ${s.phs} < 25), консенсус 1h " +
                        "${RescueAnalyzer.fmtSigned2(inp.consensus1h ?: 0.0)} против + режим ${inp.regime.ru}",
                    steps = listOf(
                        "Закрыть ${RescueAnalyzer.fmt3(inp.qty)} тейкером (результат ${RescueAnalyzer.fmtSigned2(inp.uPnl)} USDT)",
                        "Открыть встречную ${RescueAnalyzer.fmt3(flipQty)} (риск ≤ 1% эквити = ${RescueAnalyzer.fmt2(flipRisk)} USDT)",
                        "Стоп новой позиции: 1.56×ATR (R233) = ${RescueAnalyzer.fmtPx(px - dir * 1.56 * s.atr1hAbs)}",
                    ),
                    expectedUsdt = null,
                    probText = "только как предложение — решение за вами",
                    warn = "Разворот — редкий и рискованный сценарий: двойное подтверждение обязательно",
                    action = RescueAction.Flip(inp.qty, flipQty, px - dir * 1.56 * s.atr1hAbs,
                        listOf("1) Закрыть ${RescueAnalyzer.fmt3(inp.qty)} тейкером",
                            "2) Открыть встречную ${RescueAnalyzer.fmt3(flipQty)} рынком",
                            "3) Стоп новой: ${RescueAnalyzer.fmtPx(px - dir * 1.56 * s.atr1hAbs)} (риск ~${RescueAnalyzer.fmt2(flipRisk)} USDT)")),
                    rank = 0.0,
                )
            } else {
                out += RescueScenario("S6", "Разворот (flip)",
                    "Не предложен: нужны здоровье < 25 + консенсус 1h ≥ $FLIP_CONSENSUS против + тренд против",
                    emptyList(), null, "", null, null, Double.NEGATIVE_INFINITY)
            }
        }

        // ---------- S0 «Ничего не делать» — всегда ----------
        run {
            val tGuard = s.targets.lastOrNull()
            val pGuard = tGuard?.prob ?: 0.5
            val tTp1 = s.targets.firstOrNull()
            val guardLoss = inp.qty * abs(inp.mark - (tGuard?.price ?: inp.mark))
            val recovery = if (inp.uPnl < 0) abs(inp.uPnl)
            else inp.qty * abs((tTp1?.price ?: inp.mark) - inp.mark)
            out += RescueScenario(
                code = "S0", title = "Ничего не делать",
                summary = "Решение «ждать» тоже должно быть информированным",
                steps = listOf(
                    "Позиция остаётся как есть (ПнЛ ${RescueAnalyzer.fmtSigned2(inp.uPnl)} USDT)",
                    if (inp.exchangeSl > 0) "Биржевой стоп есть: ${RescueAnalyzer.fmtPx(inp.exchangeSl)}"
                        else "⚠ Биржевого стопа НЕТ — беззащитная маржа ${RescueAnalyzer.fmt2(margin)} USDT",
                    "P(граница/ликвидация раньше цели, ≤168ч) = ${pct(pGuard)}" +
                        (if (tGuard != null && tGuard.medianHours > 0)
                            ", типично за ~${tGuard.medianHours.toInt()} ч" else ""),
                    "P(безубыток ≤72ч) = ${pct(probBe)}",
                ),
                expectedUsdt = inp.uPnl,
                probText = "базовый сценарий ожидания",
                warn = if (inp.exchangeSl <= 0) "Без стопа ожидание — это ставка на ликвидацию" else null,
                action = null,
                // ожидаемая БУДУЩАЯ дельта: шанс отыгрыша минус шанс ухудшения к страховочной границе
                rank = probBe * recovery - pGuard * guardLoss,
            )
        }

        // рекомендация — максимальный ранг среди предложенных (с действием или S0)
        val candidates = out.filter { it.rank > Double.NEGATIVE_INFINITY }
        val best = candidates.maxByOrNull { it.rank }
        return out.map { it.copy(recommended = it.code == best?.code) }
            .sortedWith(compareByDescending { it.recommended })
    }

    private fun pct(p: Double): String = "${(p * 100).toInt()}%"
}
