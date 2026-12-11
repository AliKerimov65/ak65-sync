package com.cryptobot.app.engine

import kotlin.math.max

// ═══════════════ R35: расчёт ноги IHG для экрана создания ═══════════════
// Чистые JVM-функции без Android/сети. (Вид уровней решётки для графика убран
// R126: график карточки рисует только живые позиции биржи и ближайшие ордера.)

/**
 * Панель расчёта размера ноги при создании бота (всё «на пальцах», чтобы
 * настройка была профессиональной: нога видна и как маржа, и как позиция
 * с учётом плеча, и как ожидаемый нетто-результат круга).
 */
data class IhgLegPlan(
    val marginUsdt: Double,          // маржа одной ноги
    val notionalUsdt: Double,        // номинал позиции ноги (маржа × плечо)
    val grossPerRoundUsdt: Double,   // брутто круга: номинал × g
    val feesPerRoundUsdt: Double,    // комиссии круга: 2 × номинал × maker
    val netPerRoundUsdt: Double,     // нетто круга (брутто − комиссии)
    val netPctEquity: Double,        // нетто круга, % эквити
    val fullWindowLegs: Int,         // ног в пике конвейера (2 × W, R175)
    val fullWindowMarginUsdt: Double,// суммарная маржа пика конвейера
    val fullWindowMarginPct: Double, // она же, % эквити
    val minNotionalOk: Boolean,      // номинал ≥ минимума Bybit (5 USDT)
    val marginCapOk: Boolean,        // маржа пика ≤ лимита символа (ТЗ 20%)
)

/**
 * Расчёт панели ноги. [equity] — эквити (реальный или виртуальный), [gPct] —
 * действующий шаг в %, [windowLevels] — пик ног конвейера на сторону (W, R175),
 * [symbolMarginPct] — лимит маржи символа из ТЗ (20%). equity ≤ 0 → план с
 * нулями и minNotionalOk=false.
 */
fun ihgLegPlan(
    equity: Double,
    autoLegSizing: Boolean,
    legEquityPct: Double,
    legMarginUsdt: Double,
    leverage: Int,
    gPct: Double,
    windowLevels: Int,
    makerFee: Double,
    symbolMarginPct: Double = 20.0,
    fundingRate8h: Double = 0.0,   // R102: funding монеты (доля/8ч) — учитывается в нетто круга
): IhgLegPlan {
    if (equity <= 0) return IhgLegPlan(0.0, 0.0, 0.0, 0.0, 0.0, 0.0,
        2 * windowLevels, 0.0, 0.0, minNotionalOk = false, marginCapOk = false)
    val margin = if (autoLegSizing) equity * legEquityPct / 100.0 else legMarginUsdt
    val lev = max(1, leverage)
    val notional = margin * lev
    val gross = notional * gPct / 100.0
    val fees = 2.0 * notional * makerFee + kotlin.math.abs(fundingRate8h) * notional
    val net = gross - fees
    val fullLegs = 2 * windowLevels
    val fullMargin = margin * fullLegs
    val fullPct = fullMargin / equity * 100.0
    return IhgLegPlan(
        marginUsdt = margin,
        notionalUsdt = notional,
        grossPerRoundUsdt = gross,
        feesPerRoundUsdt = fees,
        netPerRoundUsdt = net,
        netPctEquity = net / equity * 100.0,
        fullWindowLegs = fullLegs,
        fullWindowMarginUsdt = fullMargin,
        fullWindowMarginPct = fullPct,
        minNotionalOk = notional >= Ihg2Engine.MIN_ORDER_NOTIONAL,
        marginCapOk = fullPct <= symbolMarginPct + 1e-9,
    )
}

// ---------------- R37: автонастройка под целевую доходность сделки ----------------

/** R187: собственных потолков плеча НЕТ (R39/R43 AUTO_LEVERAGE_SAFE_CAP и
 *  R168/R180 Ц5 кап 20x упразднены указанием пользователя) — предел подбора
 *  = фактический максимум Bybit инструмента (параметр maxLeverage). */

/**
 * План автонастройки мастера создания IHG-бота под цель «нетто с круга
 * ≥ target USDT». Шаг решётки НЕ увеличивается (частота сделок сохраняется) —
 * цель достигается подбором номинала ноги, плеча, маржи и (в симуляции)
 * виртуального эквити.
 */
data class IhgTargetPlan(
    val targetNetUsdt: Double,       // цель нетто с круга, USDT
    val edgePct: Double,             // чистый край круга: g − 2×maker, % номинала
    val notionalUsdt: Double,        // требуемый номинал ноги, USDT
    val leverage: Int,               // подобранное плечо
    val legMarginUsdt: Double,       // маржа ноги = номинал / плечо
    val equityUsdt: Double,          // эквити (исходный или поднятый до требуемого)
    val equityBumped: Boolean,       // эквити увеличен автонастройкой (только симуляция)
    val fullWindowMarginUsdt: Double,// маржа пика конвейера (2W ног, R175)
    val fullWindowMarginPct: Double, // она же, % эквити (≤ лимита ТЗ)
    val netPerRoundUsdt: Double,     // фактический нетто круга при подобранных параметрах
    val requiredEquityUsdt: Double,  // мин. эквити под лимит маржи при этом плече
    val feasible: Boolean,           // цель достижима без увеличения шага
    val note: String,                // пояснение для панели (RU)
)

/**
 * Автонастройка под доходность сделки. Логика:
 *  1. Чистый край круга edge = g − 2×maker. edge ≤ 0 → цель недостижима без
 *     увеличения шага (шаг не трогаем — отказ).
 *  2. Номинал ноги = target / edge.
 *  3. Плечо: минимальное (не ниже текущего), при котором маржа пика конвейера
 *     (2W ног) укладывается в лимит символа (ТЗ 20% эквити). Плечо поднимаем
 *     только при необходимости и не выше максимума Bybit [maxLeverage] (R187:
 *     собственный потолок упразднён — потолок задаёт биржа по конкретной монете).
 *  4. Если даже на потолочном плече эквити мал: симуляция — эквити поднимается
 *     до требуемого (equityBumped), live — отказ с указанием нужной суммы.
 * [equity] ≤ 0 трактуется как «неизвестен» (live до старта) — проверка лимита
 * маржи откладывается на движок, плечо остаётся текущим.
 */
fun ihgAutoTargetPlan(
    targetNetUsdt: Double,
    equity: Double,
    equityFixed: Boolean,
    gPct: Double,
    windowLevels: Int,
    makerFee: Double,
    currentLeverage: Int,
    maxLeverage: Int,
    symbolMarginPct: Double = 20.0,
    fundingRate8h: Double = 0.0,   // R102: текущая ставка funding (доля за 8ч) —
                                   // консервативно вычитается из края круга как
                                   // потенциальное списание одного начисления
): IhgTargetPlan {
    val feeDragPct = 2.0 * makerFee * 100.0
    val fundingDragPct = kotlin.math.abs(fundingRate8h) * 100.0
    val edgePct = gPct - feeDragPct - fundingDragPct
    val legs = 2 * windowLevels
    // R187: потолок плеча — только максимум Bybit по инструменту (кап 20x упразднён)
    val cur = currentLeverage.coerceAtLeast(1)
    val maxL = max(cur, maxLeverage.coerceAtLeast(1))
    fun plan(lev: Int, eq: Double, bumped: Boolean, ok: Boolean, note: String): IhgTargetPlan {
        val notional = if (edgePct > 0) targetNetUsdt / (edgePct / 100.0) else 0.0
        val margin = notional / lev
        val fullMargin = margin * legs
        val reqEq = fullMargin * 100.0 / symbolMarginPct
        return IhgTargetPlan(
            targetNetUsdt = targetNetUsdt, edgePct = edgePct,
            notionalUsdt = notional, leverage = lev, legMarginUsdt = margin,
            equityUsdt = eq, equityBumped = bumped,
            fullWindowMarginUsdt = fullMargin,
            fullWindowMarginPct = if (eq > 0) fullMargin / eq * 100.0 else 0.0,
            netPerRoundUsdt = notional * edgePct / 100.0,
            requiredEquityUsdt = reqEq, feasible = ok, note = note)
    }
    if (targetNetUsdt <= 0) return plan(cur, equity, false, false,
        "Цель не задана — автонастройка выключена")
    if (edgePct <= 0) return plan(cur, equity, false, false,
        "Шаг g=${"%.3f".format(gPct)}% не покрывает издержки круга " +
        "${"%.3f".format(feeDragPct + fundingDragPct)}% (комиссии " +
        "${"%.3f".format(feeDragPct)}% + funding ${"%.3f".format(fundingDragPct)}%) — " +
        "без увеличения шага цель недостижима")
    val notional = targetNetUsdt / (edgePct / 100.0)
    if (notional < Ihg2Engine.MIN_ORDER_NOTIONAL) return plan(cur, equity, false, false,
        "Требуемый номинал ${"%.2f".format(notional)} USDT ниже минимума Bybit " +
        "${Ihg2Engine.MIN_ORDER_NOTIONAL} USDT")
    if (equity <= 0) return plan(cur, equity, false, true,
        "Live: эквити UTA станет известен при старте — лимит маржи проверит движок; " +
        "номинал ноги и плечо подобраны")
    // Плечо: минимальное ≥ текущего, укладывающее пик ног в лимит маржи
    val levNeed = kotlin.math.ceil(
        legs * notional * 100.0 / (equity * symbolMarginPct) - 1e-9).toInt()
    if (levNeed <= maxL) {
        val lev = max(cur, levNeed)
        return plan(lev, equity, false, true,
            if (lev > cur) "Плечо поднято ${cur}x → ${lev}x: пик из $legs ног " +
                "уложено в лимит маржи ${symbolMarginPct.toInt()}% эквити"
            else "Текущего плеча ${cur}x достаточно: пик из $legs ног " +
                "в пределах лимита маржи ${symbolMarginPct.toInt()}% эквити")
    }
    // Эквити мал даже для максимального плеча
    val reqEq = legs * (notional / maxL) * 100.0 / symbolMarginPct
    if (equityFixed) return plan(maxL, equity, false, false,
        "Даже на плече ${maxL}x для цели ${"%.0f".format(targetNetUsdt)} USDT " +
        "нужен эквити ≥ ${"%.0f".format(reqEq)} USDT (текущий ${"%.0f".format(equity)}). " +
        "Пополните UTA, сократите пик ног W или снизьте цель — шаг не увеличиваем")
    return plan(maxL, reqEq, true, true,
        "Эквити симуляции поднят до ${"%.0f".format(reqEq)} USDT: плечо ${maxL}x, " +
        "пик из $legs ног уложен в лимит маржи ${symbolMarginPct.toInt()}%")
}

// ---------------- R102: тренд-вердикт и авто-геометрия мастера создания ----------------

/**
 * R102: вердикт о текущем тренде по данным встроенного сканера IHG (единственный
 * источник рыночных данных бота, R101). Логика зеркалит движок (§5.4):
 * тренд-режим = ADX(трендовый ТФ) > 25 ИЛИ ADX(быстрый ТФ) > 25; направление —
 * по ±DI (при активном быстром ТФ приоритет быстрого, старший запаздывает после
 * разворота); §5.4.4: конфликт направления DI с положением цены относительно
 * EMA200 делает тренд ненадёжным (R188: финальное решение всегда за конвейером).
 */
data class IhgTrendVerdict(
    val trendOn: Boolean,          // тренд-режим активен (ADX > 25 на любом из двух ТФ)
    val dir: Int,                  // +1 восходящий / −1 нисходящий / 0 флэт или ненадёжный
    val adxTrend: Double,          // ADX трендового ТФ
    val adxFast: Double,           // ADX быстрого ТФ
    val emaConflict: Boolean,      // §5.4.4: EMA200 против направления DI
    val recommendedSideMode: Int,  // 0 = без ограничения (полная автономия), 1 = лонг, 2 = шорт
    val reason: String,            // пояснение для UI (RU)
)

fun ihgTrendVerdict(
    adxTrend: Double, plusDiTrend: Double, minusDiTrend: Double,
    adxFast: Double, plusDiFast: Double, minusDiFast: Double,
    ema200: Double, price: Double,
): IhgTrendVerdict {
    val trendOn = adxTrend > 25.0 || adxFast > 25.0
    if (!trendOn) return IhgTrendVerdict(false, 0, adxTrend, adxFast, false, 0,
        "ADX ${"%.0f".format(adxTrend)}/${"%.0f".format(adxFast)} ≤ 25 — выраженного " +
        "тренда нет — конвейер добывает обе стороны (R188)")
    // Направление: быстрый ТФ в приоритете при его активности (как в движке)
    val dir = when {
        adxFast > 25.0 && plusDiFast != minusDiFast -> if (plusDiFast > minusDiFast) 1 else -1
        adxTrend > 25.0 && plusDiTrend != minusDiTrend -> if (plusDiTrend > minusDiTrend) 1 else -1
        else -> 0
    }
    if (dir == 0) return IhgTrendVerdict(true, 0, adxTrend, adxFast, false, 0,
        "ADX ${"%.0f".format(adxTrend)}/${"%.0f".format(adxFast)} > 25, но +DI/−DI " +
        "равны — направление не определено: конвейер добывает обе стороны (R188)")
    // §5.4.4: EMA200-фильтр надёжности направления
    val emaConflict = ema200 > 0 && price > 0 &&
        ((dir > 0 && price < ema200) || (dir < 0 && price > ema200))
    if (emaConflict) return IhgTrendVerdict(true, 0, adxTrend, adxFast, true, 0,
        "ADX ${"%.0f".format(adxTrend)}/${"%.0f".format(adxFast)} > 25, но цена по " +
        "другую сторону EMA200, чем показывает DI (§5.4.4) — тренд ненадёжен: конвейер взвешивает стороны советом сонара (R188)")
    val dirTxt = if (dir > 0) "восходящий" else "нисходящий"
    return IhgTrendVerdict(true, dir, adxTrend, adxFast, false, if (dir > 0) 1 else 2,
        "Тренд $dirTxt (ADX ${"%.0f".format(adxTrend)}/${"%.0f".format(adxFast)} > 25, " +
        "${if (dir > 0) "+DI > −DI" else "−DI > +DI"}): рекомендуется режим " +
        (if (dir > 0) "ЛОНГ — циклы только в лонг (R175: конвейер)"
         else "ШОРТ — циклы только в шорт (R175: конвейер)") +
        "; при режиме «обе стороны» рекомендация информационная — совет сонара взвешивает размеры (R188)")
}

/**
 * R175: авто-k шага по текущей волатильности ATR(быстрый ТФ)/цена в коридоре
 * ТЗ §5.2. Окна и асимметрия сторон упразднены вместе с решёткой (R175) —
 * мастеру нужен только k.
 */
fun ihgAutoStepK(atrFrac: Double): Double {
    // R138: таблица k снижена — шаг ≈ 0.35–0.9×ATR(быстрый ТФ); прежняя
    // (0.5–1.2) с полом 0.4% прибивала шаг к полу — заливов не было
    return when {
        atrFrac <= 0.0 -> 0.5
        atrFrac < 0.0015 -> 0.35   // тихий рынок: плотный шаг, ловим мелкий шум
        atrFrac < 0.004 -> 0.5     // типичный альт: шаг ≈ ½ бара
        atrFrac < 0.008 -> 0.7     // шумный рынок
        else -> 0.9                // высоковолатильные
    }
}

