package com.cryptobot.app.engine

import com.cryptobot.app.data.ScannerOrder
import com.cryptobot.app.data.ScannerOrderStatus
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Риск-движок сканера блоков (R71, ТЗ «антиманипуляция», 31.08.2026; R86: + Блок 3 «Разворотный скальпер»).
 * Полная замена доктрины R16–R70: пивотные стопы, эскалация окон
 * подтверждения, моментум-стопы, усреднение и автонаблюдение-тяга целей
 * УДАЛЕНЫ (§6.6 «повторный свип — действий нет», §7.6).
 *
 *  R91 (профессиональный аудит AlgoTrading):
 *   - лестница TP1/TP2/TP3 МОНОТОННА по ходу позиции — санитация в
 *     planFromSignal ([sanitizeLadder]): нарушение вида «TP3 ниже TP2»
 *     чинится на уровне плана, а не живёт в ордере;
 *   - ступень TP3 — у ВСЕХ блоков (ранее только Б1): достижение TP3 закрывает
 *     позицию ПОЛНОСТЬЮ, без иных условий (раннер Б3 20% получил свою цель
 *     3.5R и перестал «висеть» на трейле после отработанного TP3);
 *   - кулдауны риск-гейтов (после стопа / после двух стопов подряд) —
 *     НЕЗАВИСИМЫЕ по блокам: фильтруются закрытиями СВОЕГО блока, значения —
 *     собственные настройки блока (стратегии блоков расходятся, взаимного
 *     подавления быть не должно);
 *   - защита стопов — тренд-гард R135 (TrendForecast, сильный флип против
 *     позиции → стоп туже; только туже, цели не двигаются). R284: магнит
 *     тейков R95 упразднён — профили выходов фиксированы замером R283.
 *
 *  Блок 1 «Антиманипуляция» (§5.3/§5.4/§6.6, R76):
 *   - SL модели = экстремум выноса ∓ max(p50 монеты, 0.3×ATR1h) — R76: уже
 *     буфер → R:R до TP1 проходит норму ≥1.5; исполняется по ЗАКРЫТИЮ 1H за
 *     ним (провал модели) — тиковый прокол стопа игнорируется («действий нет»);
 *   - R208 (ОТМЕНА R117 у Б1): биржевая стоп-страховка на 1.3× дистанции за
 *     модельным SL — защита от офлайна/катастрофического фитиля (худший случай
 *     ≈1.3R вместо ликвидации); модельный выход по закрытию бара — первичный.
 *     У Б2/Б3 доктрина R117 жива — стоп один, модельный;
 *   - лестница устава R377: TP1 = 1R (50%) / TP2 = противоположный пул без зажима
 *     (50%, раннер), TP3 упразднён; геометрия-гейт RR до пула ≥ 1.5;
 *   - после TP1 стоп → БЕЗУБЫТОК+комиссии — R76/R377; раннер закрывается пулом.
 *
 *  Блок 2 «Скальпер» (§7.4/§7.5): узкий стоп исполняется немедленно (тик),
 *  S1: трал после +0.3% дистанцией 0.15%; S2: фикс 50% на TP, остаток
 *  Б/У+трал; S3: без трала.
 *
 *  R76: тайм-стопы позиций Б1 УДАЛЕНЫ (4ч→50%/8ч→выход); у Б2/Б3 тайм-стоп
 *  возвращён R136 (до TP1: цель не дала +30% дистанции — выход маркетом).
 *
 *  Гейты (§8.2, R93): макс позиций B1/B2/B3 — РЕГУЛИРУЕМЫЕ настройки (R76,
 *  дефолты 3/5/2). R93: суточные ограничения УДАЛЕНЫ по всем блокам — лимиты
 *  сетапов/день (S1 ≤2, S2/S3 ≤1), дневной стоп блока −2R, дневной стоп
 *  системы −2% и ручной дневной стоп в USDT больше не применяются; блоки
 *  полностью независимы, общим остаётся только портфельный лимит экспозиции.
 */
object ScannerRisk {

    // ---------- лестница TP (пользовательский оверрайд долей ТЗ) ----------
    const val TP1_FRAC = 0.40
    const val TP2_FRAC = 0.35
    const val TP3_FRAC = 0.25

    // ---------- общие пределы ----------
    // R93: общий кап SL_MAX_PCT (R73) удалён вместе с настройкой.
    // R118: блочные стратегические капы (slCapPct) тоже удалены по аудиту —
    // остаётся только анти-абсурдный потолок.
    const val SL_MAX_PCT_MANUAL = 50.0   // жёсткий потолок дистанции стопа (защита от абсурда)
    const val LIQ_BUFFER = 0.9           // ликвидация обязана быть за худшим уровнем (модельный SL / страховка)
    const val B1_INS_STOP_DIST_MULT = 1.3 // R208 (RC+1): биржевая страховка Б1 — 1.3× дистанции модельного стопа
    const val B1_LIQ_DIST_MULT = 1.5      // R208 (RC+1): плечо Б1 считается так, что ликвидация ЗА страховкой (1.5×)
    const val EV_TP1_FEE_MULT = 3.5      // TP1 ≥ 3.5× комиссий круга
    const val DOUBLE_TAP_SEC = 10        // анти-двойной-тап по символу
    // R89 (В-13): мёртвая константа RISK_ON_MARGIN_DEF удалена (legacy, использований нет).

    // ---------- Решение 1 архитектурного аудита 01.12.2026 (vc355) ----------
    // Отмена доктрины R200 «NONSTOP» и фундамента R110 (приказ Ali 05.12.2026):
    // у КАЖДОЙ ноги ОБЯЗАТЕЛЕН максимальный срок жизни — жёсткий дедлайн
    // возраста позиции ОТ ФИЛА (workingSinceMs), безусловный выход маркетом
    // к дедлайну, даже если стоп уже в безубытке и трал жив. Раньше дедлайны
    // были только до TP1 (Б2 R136, Б3 R86) и в профиле Б4 (R284/R288): после
    // частичного фикса ноги Б1/Б2/Б3 могли жить бесконечно — это и был
    // фундаментальный дефект «нога выходит ТОЛЬКО в плюс».
    // Потолки — измеренные горизонты профилей (R283/R284, §5, §7, §2.5),
    // кратно щедрее любого легального цикла блока.
    const val B1_MAX_LEG_AGE_MIN = 24 * 60   // Б1: идея на часы (§5) — суточный потолок
    const val B2_MAX_LEG_AGE_MIN = 6 * 60    // Б2: скальп (§7, горизонт 5–60 мин) — 6 ч
    const val B3_MAX_LEG_AGE_MIN = 12 * 60   // Б3: импульсный пробой (§2.5) — 12 ч
    // Б4: бэкстоп на случай потери дедлайнов (legacy-ордер без timeStopMs);
    // легальный цикл Б4 = бокс профиля 60–90 мин + раннер-бокс 300 мин ≈ 6.5 ч,
    // так что 24 ч пересечь не может — срабатывает только на патологию.
    const val B4_MAX_LEG_AGE_MIN = 24 * 60
    // Решение 1: выключенный пользователем раннер-бокс Б4 (0) больше НЕ
    // оставляет раннер после TP1 без дедлайна — фолбэк 5 ч.
    const val B4_RUNNER_BOX_FALLBACK_MIN = 300

    /** Максимальный возраст ноги от фила, мс. */
    fun maxLegAgeMs(block: String): Long = when (block) {
        "B1" -> B1_MAX_LEG_AGE_MIN * 60_000L
        "B2" -> B2_MAX_LEG_AGE_MIN * 60_000L
        "B3" -> B3_MAX_LEG_AGE_MIN * 60_000L
        "B4" -> B4_MAX_LEG_AGE_MIN * 60_000L
        else -> 0L
    }

    // ---------- Блок 1 ----------
    const val B1_TRAIL_1H_BUF_ATR = 0.1  // трал раннера: за лоём/хаем 1H с буфером 0.1×ATR1h
    const val B3_TRAIL_MIN_DIST_ATR = 0.4 // R86: мин. дистанция пивот-трала раннера Б3 (ATR ТФ, §2.5)
    const val B1_MAX_POSITIONS = 3       // §8.2 дефолт (R76: регулируется настройкой)

    // ---------- Блок 2 ----------
    const val B2_MAX_POSITIONS = 5       // §8.2 дефолт (R76: регулируется настройкой)
    const val B3_MAX_POSITIONS = 2       // R86: §8.2 Б3 дефолт (регулируется настройкой)
    // R281 «ИГНИЦИЯ»: трал измеренного контура Б2 — плечо +0.25%, дистанция 0.08% от пика
    const val IGNITION_TRAIL_ARM_PCT = 0.25
    const val IGNITION_TRAIL_DIST_PCT = 0.08
    // legacy S1_TRAIL (старый контур Б2, закрыт вердиктом R279) — только дожитие старых ордеров
    const val S1_TRAIL_ARM_PCT = 0.3     // трал S1 после +0.3%
    const val S1_TRAIL_DIST_PCT = 0.15   // дистанция трала S1
    const val S2_TRAIL_DIST_PCT = 0.3    // дистанция трала раннера S2
    // ---- R212: защита скальпа Б2 от микро-стопов и чёрна (журнал 21.09) ----
    const val B2_SL_TICK_BUFFER_PCT = 0.05  // F4: тик-стоп с буфером max(0.05%, 0.1×ATR ТФ)
    const val B2_CLOSE_COOLDOWN_MIN = 5     // F6: пауза после ЛЮБОГО закрытия по символу
    const val B2_EXPIRE_COOLDOWN_MIN = 10   // F6: пауза после снятия неисполненного лимита
    const val B2_MAX_ENTRIES_PER_2H = 3     // F6: кап входов на символ за окно 2ч
    const val B2_CHURN_WINDOW_MS = 2L * 3_600_000L

    // ---------- R95: TP3 — скользящий стоп-ордер для ВСЕХ блоков ----------
    // Доктрина R95 (запрос пользователя): трал по лоям 1H после TP2 УДАЛЁН;
    // касание TP3 не закрывает позицию, а АКТИВИРУЕТ скользящий стоп-ордер —
    // стоп следует за ценой (экстремум − дистанция) и закрывает раннер
    // по лучшей цене на откате. Режим trailMode = "TP3_TRAIL" (Б1 и Б3;
    // новые сигналы TwoBlockEngine). LOWS_1H/R3_TRAIL оставлены для
    // дожатия legacy-ордеров, созданных до R95.
    const val B1_TP3_TRAIL_PCT = 0.30    // Б1: дистанция трала не ближе 0.30% к экстремуму…
    const val B1_TP3_TRAIL_ATR = 1.06    // …и не ближе 1.06×ATR(1H) (берётся максимум; R233: скользящий стоп ЗА круглым 1.0)
    const val B3_TP3_TRAIL_PCT = 0.25    // Б3: не ближе 0.25%…
    const val B3_TP3_TRAIL_ATR = 0.75    // …и не ближе 0.75×ATR(рабочего ТФ)
    // R93: суточные лимиты сетапов (S1/S2/S3_MAX_PER_DAY) и дневные стопы
    // (BLOCK_DAILY_STOP_R, SYSTEM_DAILY_STOP_PCT) УДАЛЕНЫ — блоки торгуют
    // самостоятельно, без суточных ограничений и взаимных пауз.

    // ---------- R91: монотонность лестницы и автокоррекция TP ----------
    const val LADDER_MIN_GAP_ATR = 0.1   // мин. зазор между ступенями: max(0.1×ATR, 0.05% входа)
    const val LADDER_MIN_GAP_PCT = 0.05
    // ======================================================================
    //  R91: МОНОТОННОСТЬ ЛЕСТНИЦЫ TP1 → TP2 → TP3
    // ======================================================================

    data class SanitizedLadder(
        val tp1: Double, val tp2: Double, val tp3: Double,
        val repaired: Boolean,
    )

    /**
     * R91: лестница целей СТРОГО монотонна по ходу позиции. Нарушенные
     * ступени (наблюдавшееся «TP3 ниже TP2») чинятся здесь — на уровне
     * плана и почасовой коррекции, — а не живут в ордере: ступень,
     * оказавшаяся не дальше предыдущей + зазор (max(0.1×ATR, 0.05% входа)),
     * поднимается до prev + зазор. 0 означает «ступени нет» и пропускается.
     */
    fun sanitizeLadder(isLong: Boolean, entry: Double,
                       tp1: Double, tp2: Double, tp3: Double,
                       atr1h: Double): SanitizedLadder {
        val dir = if (isLong) 1.0 else -1.0
        if (entry <= 0) return SanitizedLadder(tp1, tp2, tp3, false)
        val gap = maxOf(entry * LADDER_MIN_GAP_PCT / 100.0, atr1h * LADDER_MIN_GAP_ATR)
        var repaired = false
        var r1 = tp1
        if (r1 > 0 && (r1 - entry) * dir < gap) { repaired = true; r1 = entry + dir * gap }
        fun ahead(prev: Double, v: Double): Double {
            if (v <= 0) return v
            if ((v - prev) * dir >= gap) return v
            repaired = true
            return prev + dir * gap
        }
        val r2 = if (tp2 > 0) ahead(if (r1 > 0) r1 else entry, tp2) else 0.0
        val r3 = if (tp3 > 0)
            ahead(if (r2 > 0) r2 else if (r1 > 0) r1 else entry, tp3) else 0.0
        return SanitizedLadder(r1, r2, r3, repaired)
    }

    // ======================================================================
    //  R208 (RC+3, R137): блок R91 «почасовая автокоррекция TP» (tightenTps +
    //  TpTightenResult) УДАЛЁН как мёртвый код — живых вызовов не было: его
    //  заменил тренд-гард R135 (ScannerOrderEngine.trendGuardSweep;
    //  R284: магнит TP упразднён). Находка N-1 аудита Б1.
    // ======================================================================

    // ======================================================================
    //  ПЛАН ОРДЕРА ИЗ СИГНАЛА ТЗ
    // ======================================================================

    data class RiskPlan(
        val entryPrice: Double,
        val slPrice: Double, val slPct: Double,
        val tp1Price: Double, val tp2Price: Double, val tp3Price: Double,
        val postTp1Stop: Double,
        val leverage: Int,
        val qty: Double,
        val marginUsdt: Double,
        val riskUsdt: Double,        // фактический риск после усечений
        val liqPrice: Double,
        val rrTp1: Double,
        val reasons: List<String>,
    )

    /**
     * План ордера из сигнала ТЗ. Размер — от РИСКА (riskPct капитала блока),
     * плечо — от модельного стопа (ликвидация за ним с буфером; R117 —
     * страховочный «насильственный» уровень удалён, стоп один).
     * Возвращает null с причиной в лог при невозможности (слишком широкий
     * стоп, минимальный объём/нотиона, комиссионный порог TP1).
     */
    fun planFromSignal(
        isLong: Boolean,
        entry: Double,
        sl: Double,
        tp1: Double, tp2: Double, tp3: Double,
        atr1h: Double,
        equityUsdt: Double,
        blockCapitalUsdt: Double,
        riskPct: Double,
        maxLeverage: Int,
        makerFee: Double, takerFee: Double,
        qtyStep: Double, minQty: Double, minNotional: Double,
        marginCapFrac: Double = 0.5,
        maxSlPct: Double = SL_MAX_PCT_MANUAL,   // R118: только анти-абсурдный потолок 50% (стратегические капы блоков удалены)
        liqDistMult: Double = 1.0,  // R208: Б1 = B1_LIQ_DIST_MULT (ликвидация за страховкой)
        onReject: (String) -> Unit = {},
    ): RiskPlan? {
        val dir = if (isLong) 1.0 else -1.0
        val reasons = mutableListOf<String>()
        if (entry <= 0 || sl <= 0) { onReject("нулевые цены в плане"); return null }
        // стороны: для лонга sl < entry < tp1
        if ((sl - entry) * dir >= 0) { onReject("стоп не за входом"); return null }
        if (tp1 > 0 && (tp1 - entry) * dir <= 0) { onReject("TP1 не впереди входа"); return null }

        // R91: монотонность лестницы — обязательное свойство плана (ранее
        // «TP3 ниже TP2» доходило до ордера: гард был только в билдерах
        // сигналов Б1/Б3, на уровне плана валидации не было)
        val ladder = sanitizeLadder(isLong, entry, tp1, tp2, tp3, atr1h)
        val tp1E = ladder.tp1; val tp2E = ladder.tp2; val tp3E = ladder.tp3
        if (ladder.repaired)
            reasons += "лестница TP приведена к монотонной (R91): TP1→TP2→TP3 " +
                "по ходу позиции, зазор ≥ max(0.1×ATR1h, 0.05%)"

        val slDist = abs(entry - sl)
        val slPct = slDist / entry * 100.0
        if (slPct > maxSlPct) {
            onReject("дистанция стопа ${"%.2f".format(slPct)}% > анти-абсурдного потолка ${"%.1f".format(maxSlPct)}% — сигнал отклонён")
            return null
        }
        // R208: сайзинг риска — от МОДЕЛЬНОГО стопа (страховка Б1 1.3× — аварийный
        // уровень, плановый риск сделки она не увеличивает). У Б1 выход по
        // закрытию рабочего ТФ (§6.6) может исполниться глубже тика — это
        // семантика стратегии, учитывается её гейтами.
        val slDistEff = slDist

        // комиссионный порог TP1 (§приёмки: экономика ступени обязана покрывать круг)
        val feeRoundPct = (makerFee + takerFee) * 100.0
        val tp1Pct = abs(tp1E - entry) / entry * 100.0
        if (tp1Pct < EV_TP1_FEE_MULT * feeRoundPct) {
            onReject("TP1 ${"%.2f".format(tp1Pct)}% < ${EV_TP1_FEE_MULT}× комиссий круга (${"%.3f".format(feeRoundPct)}%)")
            return null
        }

        // размер от риска: qty = R / эффективная дистанция стопа (R89: худший уровень)
        val capital = if (blockCapitalUsdt > 0) blockCapitalUsdt else equityUsdt
        var riskUsdt = capital * riskPct / 100.0
        if (riskUsdt <= 0) {
            // R360 «ЧЕСТНЫЙ НОЛЬ»: гейт обязан различать ПРИЧИНУ нулевого
            // бюджета — иначе «устройство без API-ключей» и «riskPct = 0»
            // выглядят одинаково и диагностика превращается в гадание.
            onReject(
                if (capital <= 0.0)
                    "капитал = 0: баланс не прочитан (нет API-ключа или сбой сети); " +
                    "в SIM задайте SIM-капитал в настройках сканера"
                else if (riskPct <= 0.0)
                    "нулевой риск на сделку (riskPct = 0) — проверьте настройки блока/контура"
                else
                    "нулевой риск-бюджет (капитал блока)"
            )
            return null
        }
        var qty = riskUsdt / slDistEff

        // плечо от модельного стопа × liqDistMult: ликвидация (~100/lev %)
        // обязана остаться за худшим уровнем с буфером LIQ_BUFFER.
        // R208: у Б1 худший уровень — биржевая страховка (1.3× дистанции
        // стопа) → множитель 1.5 ставит ликвидацию за ней с запасом ~15%.
        val levByLiq = floor(LIQ_BUFFER * 100.0 / (slPct * liqDistMult)).toInt()
        val leverage = levByLiq.coerceIn(1, max(1, maxLeverage))
        if (levByLiq < 1) { onReject("стоп модели ${"%.2f".format(slPct)}% — плечо недопустимо"); return null }

        // кап маржи блока
        var margin = qty * entry / leverage
        val marginCap = capital * marginCapFrac
        if (margin > marginCap) {
            qty = marginCap * leverage / entry
            margin = marginCap
            riskUsdt = qty * slDistEff   // R89 (В-2): риск считается от худшего уровня
            reasons += "размер усечён лимитом маржи блока (${fmtUsdt(marginCap)} USDT)"
        }

        // шаг/минимумы биржи
        if (qtyStep > 0) qty = floor(qty / qtyStep + 1e-9) * qtyStep
        if (qty < minQty || qty * entry < minNotional) {
            onReject("объём ${fmtQty(qty)} ниже минимума биржи (minQty $minQty, minNotional $minNotional)")
            return null
        }

        val liqPrice = entry * (1.0 - dir * LIQ_BUFFER / leverage)
        val rr = if (slDist > 0) (tp1E - entry) * dir / slDist else 0.0
        reasons += "риск ${fmtUsdt(riskUsdt)} USDT (${"%.2f".format(riskPct)}% капитала блока), плечо ${leverage}× (ликвидация за стопом модели)"

        // А6 (аудит v4.86): безубыток обязан покрывать круг комиссий остатка,
        // иначе каждая сделка «TP1 → откат» несёт скрытый минус ~0.075% нотионала.
        // beStop не пересекает TP1: дистанция TP1 ≥ 3.5× круга комиссий (гейт
        // EV_TP1_FEE_MULT выше), а смещение безубытка — лишь 1.1× круга.
        val beOffset = entry * (makerFee + takerFee) * 1.1   // +10% запас на спред
        val beStop = entry + dir * beOffset
        // R76: после TP1 стоп → БЕЗУБЫТОК (вход + круг комиссий остатка, А6)
        return RiskPlan(entry, sl, slPct, tp1E, tp2E, tp3E,
            postTp1Stop = beStop,
            leverage = leverage, qty = qty, marginUsdt = margin,
            riskUsdt = riskUsdt, liqPrice = liqPrice, rrTp1 = rr, reasons = reasons)
    }

    // ======================================================================
    //  ЛЕСТНИЦА TP/SL (новая доктрина R71)
    // ======================================================================

    enum class LadderEvent {
        NONE, TP1, TP2, TP3, TRAIL_CLOSE,
        SL,              // стоп модели: Б2/Б3 — тиковый (R117: страховка удалена)
        SL_MODEL_FAIL,   // B1: закрытие 1H глубже SL модели — провал модели (§6.6)
        LIQUIDATED,
    }

    data class LadderState(
        val tpStage: Int = 0,
        val closedFraction: Double = 0.0,
        val beMoved: Boolean = false,       // стоп перенесён после TP1
        val curSlPrice: Double,             // текущий стоп состояния
        val trailExtreme: Double = 0.0,
        val trailArmed: Boolean = false,
        val liq: Boolean = false,
    )

    data class LadderCtx(
        val isLong: Boolean,
        val entry: Double,
        val qty: Double,
        val isB1: Boolean,
        val tp1: Double, val tp2: Double, val tp3: Double,
        val tp1Frac: Double, val tp2Frac: Double, val tp3Frac: Double,
        val slPrice: Double,
        val postTp1Stop: Double,
        val liqPrice: Double = 0.0,
        val atr1h: Double = 0.0,
        val trailMode: String = "NONE",     // NONE | IGNITION (R281) | S2_RUNNER | TP3_TRAIL (R95) | legacy: S1_TRAIL | LOWS_1H | R3_TRAIL
        val trailAnchor1h: Double? = null,  // последний закрытый лой/хай 1H (трал B1)
        val modelFailClose1h: Boolean = false, // закрытие 1H глубже SL (§6.6)
        // ---- R86: Блок 3 «Разворотный скальпер» ----
        val isB3: Boolean = false,
        val trailAnchorTf: Double? = null,  // последний пивот рабочего ТФ (трал раннера Б3)
        val atrTf: Double = 0.0,            // ATR рабочего ТФ (мин. дистанция трала Б3)
        // ---- R288 (П6): Блок 4 «Лимитник» — паритет paper с REAL ----
        val isB4: Boolean = false,
    )

    data class LadderTick(
        val event: LadderEvent,
        val fillFraction: Double = 0.0,   // доля ИСХОДНОГО qty к закрытию
        val fillPrice: Double = 0.0,
        val closeOrder: Boolean = false,
        val newState: LadderState,
        val hardStop: Boolean = false,    // выход по решению контура (провал модели §6.6)
        val note: String = "",
    )

    /**
     * Тик цены по лестнице. Приоритет: ликвидация → провал модели (1H) →
     * стоп модели (тик, Б2/Б3) → ступени TP (по достижении, без
     * иных условий — R91) → трал. Для B1 тиковый прокол модельного SL НЕ
     * закрывает позицию (§6.6: повторный свип — действий нет; выход — по
     * закрытию 1H за стопом). R91: ступень TP3 — у всех блоков и закрывает
     * позицию полностью.
     */
    fun ladderTick(price: Double, st: LadderState, ctx: LadderCtx): LadderTick {
        val dir = if (ctx.isLong) 1.0 else -1.0
        fun beyond(a: Double, b: Double) = (a - b) * dir > 0   // a дальше b по ходу позиции
        fun behind(a: Double, b: Double) = (a - b) * dir < 0

        // 1) ликвидация (paper-симуляция)
        if (ctx.liqPrice > 0 && behind(price, ctx.liqPrice))
            return LadderTick(LadderEvent.LIQUIDATED, 1.0 - st.closedFraction, price, true, st, note = "ликвидация")

        // R117: ветка «насильственного» биржевого стопа УДАЛЕНА вместе со
        // страховкой — стоп у блока один, модельный (ниже по лестнице).

        // 3) провал модели §6.6 (только B1): закрытие 1H глубже SL
        if (ctx.isB1 && ctx.modelFailClose1h)
            return LadderTick(LadderEvent.SL_MODEL_FAIL, 1.0 - st.closedFraction, price, true, st,
                hardStop = true, note = "закрытие 1H глубже экстремума − буфер")

        // 4) узкий стоп Блока 2 — немедленно по тику; после армирования этот
        // уровень ЯВЛЯЕТСЯ трал-стопом (S1 0.15% / S2 Б/У+0.3%) → TRAIL_CLOSE,
        // иначе статистика запишет прибыльный трал как стоп-аут
        // R212 (F4): буфер шума у тикового стопа Б2 — max(0.05% от цены стопа,
        // 0.1×ATR ТФ): голый тик резал скальпы спредом/шумом (стопы за 4–37 с,
        // журнал 21.09). Срабатывание — только за стопом + буфер.
        val slTickBuf = maxOf(st.curSlPrice * B2_SL_TICK_BUFFER_PCT / 100.0, 0.1 * ctx.atrTf)
        // R288 (П6): у Б4 до TP1 тиковый стоп ПОДАВЛЁН — его стоп-модель
        // «закрытие 5m за экстремумом свипа» (замер R283: фитиль = охота,
        // игнорируется); голый тик выбивал бумажные лимитники шумом, которого
        // в измеренном механизме нет. После TP1 стоп — безубыток, тик честен.
        if (!ctx.isB1 && !(ctx.isB4 && st.tpStage == 0) &&
            behind(price, st.curSlPrice - dir * slTickBuf))
            return LadderTick(
                if (st.trailArmed) LadderEvent.TRAIL_CLOSE else LadderEvent.SL,
                1.0 - st.closedFraction, price, true, st,
                note = if (st.trailArmed) "трейлинг-стоп (${ctx.trailMode})"
                else "узкий стоп скальпера")

        // 5) армирование трала скальпера Б2 (R281: IGNITION +0.25%; legacy S1_TRAIL +0.3%)
        var work = st
        val b2TrailArmPct = when (ctx.trailMode) {
            "IGNITION" -> IGNITION_TRAIL_ARM_PCT
            "S1_TRAIL" -> S1_TRAIL_ARM_PCT   // legacy
            else -> 0.0
        }
        if (!ctx.isB1 && b2TrailArmPct > 0.0 && !work.trailArmed &&
            beyond(price, ctx.entry * (1.0 + dir * b2TrailArmPct / 100.0)))
            work = work.copy(trailArmed = true,
                trailExtreme = max(price, st.trailExtreme.takeIf { it > 0 } ?: price))

        // 6) ступени лестницы
        val remaining = 1.0 - work.closedFraction
        when (work.tpStage) {
            0 -> if (ctx.tp1 > 0 && beyond(price, ctx.tp1)) {
                val frac = min(ctx.tp1Frac, remaining)
                return if (ctx.isB1) {
                    LadderTick(LadderEvent.TP1, frac, ctx.tp1, closeOrder = frac >= remaining - 1e-9,
                        newState = work.copy(tpStage = 1, closedFraction = work.closedFraction + frac,
                            beMoved = true, curSlPrice = ctx.postTp1Stop,
                            trailExtreme = price),
                        note = "TP1 (1R, фронтран R135) — 50%; стоп → безубыток+комиссии (устав R377)")
                } else if (ctx.isB3) {
                    // Б3: фикс 50% на TP1 (1.5R), стоп → безубыток. R95: для
                    // TP3_TRAIL трал здесь НЕ вооружается — раннер под защитой
                    // безубытка ждёт TP3, где включится скользящий стоп-ордер;
                    // пивот-трал ТФ (R3_TRAIL) — только у legacy-ордеров.
                    val legacyPivot = ctx.trailMode == "R3_TRAIL"
                    LadderTick(LadderEvent.TP1, frac, ctx.tp1, closeOrder = false,
                        newState = work.copy(tpStage = 1, closedFraction = work.closedFraction + frac,
                            beMoved = true, curSlPrice = ctx.entry,
                            trailArmed = legacyPivot || work.trailArmed,
                            trailExtreme = if (legacyPivot) price else work.trailExtreme),
                        note = if (legacyPivot)
                            "Б3: фикс 50% на TP1, стоп → безубыток + трал по пивотам ТФ"
                        else "Б3: фикс 50% на TP1, стоп → безубыток; " +
                            "раннер ждёт TP3 — скользящий стоп-ордер (R95)")
                } else if (ctx.isB4) {
                    // R288 (П6): Б4 — фикс доли профиля на TP1, стоп →
                    // безубыток (вход + комиссии, R110: нога выходит только в
                    // плюс); раннер к TP2 под раннер-боксом (П7, движок)
                    LadderTick(LadderEvent.TP1, frac, ctx.tp1,
                        closeOrder = frac >= remaining - 1e-9,
                        newState = work.copy(tpStage = 1,
                            closedFraction = work.closedFraction + frac,
                            beMoved = true,
                            curSlPrice = if (ctx.postTp1Stop > 0) ctx.postTp1Stop else ctx.entry,
                            trailExtreme = price),
                        note = "Б4: фикс доли профиля на TP1, стоп → безубыток; " +
                            "раннер в боксе (R288)")
                } else if (ctx.trailMode == "S2_RUNNER") {
                    // S2: фикс 50%, остаток Б/У + трал
                    LadderTick(LadderEvent.TP1, frac, ctx.tp1, closeOrder = false,
                        newState = work.copy(tpStage = 1, closedFraction = work.closedFraction + frac,
                            beMoved = true, curSlPrice = ctx.entry,
                            trailArmed = true, trailExtreme = price),
                        note = "S2: фикс 50%, остаток Б/У + трал")
                } else {
                    // S1/S3: полная фиксация на TP
                    LadderTick(LadderEvent.TP1, remaining, ctx.tp1, closeOrder = true,
                        newState = work.copy(tpStage = 1, closedFraction = 1.0),
                        note = "скальп: полная фиксация TP")
                }
            }
            // R288 (П6): Б4 допущен к TP2 — у профиля ДЕФ раннер 50% (R283)
            1 -> if ((ctx.isB1 || ctx.isB3 || ctx.isB4) && ctx.tp2 > 0 && beyond(price, ctx.tp2)) {
                val frac = min(ctx.tp2Frac, remaining)
                // R95: трал по лоям 1H после TP2 УДАЛЁН. Для TP3_TRAIL трал не
                // вооружается — раннер на безубытке ждёт TP3 (скользящий стоп).
                // Вооружение сохранено только для legacy-режимов (LOWS_1H/R3_TRAIL).
                val legacyArm = ctx.trailMode == "LOWS_1H" || ctx.trailMode == "R3_TRAIL"
                return LadderTick(LadderEvent.TP2, frac, ctx.tp2,
                    closeOrder = frac >= remaining - 1e-9,
                    newState = work.copy(tpStage = 2, closedFraction = work.closedFraction + frac,
                        trailArmed = legacyArm || work.trailArmed,
                        trailExtreme = if (legacyArm) price else work.trailExtreme),
                    note = if (ctx.isB1) "TP2 — противоположный пул: раннер 50% закрыт, сделка завершена (устав R377)"
                    else if (ctx.trailMode == "TP3_TRAIL") {
                        if (ctx.isB3) "TP2 — 30%; раннер 20% ждёт TP3 — скользящий стоп-ордер (R95)"
                        else "TP2 — 35%; раннеру трал по лоям 1H"
                    } else if (ctx.isB4) "TP2 — цель раннера Б4, закрытие остатка (замер R283)"
                    else if (ctx.isB3) "TP2 — 30%; раннер 20% на пивот-трале ТФ (§2.5 Б3)"
                    else "TP2 — 35%; раннеру трал по лоям 1H")
            }
            else -> {
                // R91: TP3 — ФИНАЛЬНАЯ ступень ВСЕХ блоков. R95: для режима
                // TP3_TRAIL касание TP3 позицию НЕ закрывает — оно АКТИВИРУЕТ
                // скользящий стоп-ордер: стоп следует за ценой (экстремум −
                // дистанция, секция трала ниже) и закрывает раннер по лучшей
                // цене на откате. Доля на ступени = 0 (ничего не фиксируется),
                // tpStage → 3 (статистика TP3 засчитывается по ступени).
                if (ctx.tp3 > 0 && beyond(price, ctx.tp3)) {
                    if (ctx.trailMode == "TP3_TRAIL") {
                        // однократно: уже вооружённый трал ведёт секция ниже
                        if (!work.trailArmed)
                            return LadderTick(LadderEvent.TP3, 0.0, ctx.tp3, closeOrder = false,
                                newState = work.copy(tpStage = 3,
                                    trailArmed = true, trailExtreme = price),
                                note = "TP3 достигнут — скользящий стоп-ордер активирован: " +
                                    "следование за ценой, закрытие по лучшей цене (R95)")
                    } else {
                        return LadderTick(LadderEvent.TP3, remaining, ctx.tp3, closeOrder = true,
                            newState = work.copy(tpStage = 3, closedFraction = 1.0),
                            note = if (ctx.isB3) "TP3 — цель раннера, закрытие остатка (§2.5 Б3, R91)"
                            else "TP3 — противоположный пул ликвидности")
                    }
                }
            }
        }

        // 7) трал
        if (work.trailArmed) {
            val extreme = if (work.trailExtreme > 0)
                (if (ctx.isLong) max(work.trailExtreme, price) else min(work.trailExtreme, price))
            else price
            var curSl = work.curSlPrice
            when (ctx.trailMode) {
                "LOWS_1H" -> {
                    val anchor = ctx.trailAnchor1h
                    if (anchor != null && anchor > 0 && ctx.atr1h > 0) {
                        val cand = anchor - dir * B1_TRAIL_1H_BUF_ATR * ctx.atr1h
                        curSl = if (ctx.isLong) max(curSl, cand) else min(curSl, cand)
                    }
                }
                "R3_TRAIL" -> {
                    // R86: раннер Б3 — стоп за последним пивотом рабочего ТФ,
                    // но не ближе 0.4×ATR(ТФ) к цене (не душим раннер, §2.5)
                    val anchor = ctx.trailAnchorTf
                    if (anchor != null && anchor > 0 && ctx.atrTf > 0 &&
                        (price - anchor) * dir >= B3_TRAIL_MIN_DIST_ATR * ctx.atrTf)
                        curSl = if (ctx.isLong) max(curSl, anchor) else min(curSl, anchor)
                }
                "TP3_TRAIL" -> {
                    // R95: скользящий стоп-ордер после касания TP3 — следование
                    // за ценой, закрытие по лучшей цене. Дистанция от экстремума:
                    // Б1 — max(0.30%, 1.0×ATR1h), Б3 — max(0.25%, 0.75×ATR ТФ);
                    // стоп никогда не слабее текущего (подтяг только туже,
                    // безубыток после TP1 сохраняется как пол).
                    val distPct = if (ctx.isB1) B1_TP3_TRAIL_PCT else B3_TP3_TRAIL_PCT
                    val atrPart = if (ctx.isB1) B1_TP3_TRAIL_ATR * ctx.atr1h
                    else B3_TP3_TRAIL_ATR * ctx.atrTf
                    val dist = maxOf(distPct / 100.0 * extreme, atrPart)
                    if (dist > 0) {
                        val trailStop = extreme - dir * dist
                        curSl = if (curSl > 0) {
                            if (ctx.isLong) max(curSl, trailStop) else min(curSl, trailStop)
                        } else trailStop
                    }
                }
                "IGNITION", "S1_TRAIL", "S2_RUNNER" -> {
                    val distPct = when (ctx.trailMode) {
                        "IGNITION" -> IGNITION_TRAIL_DIST_PCT
                        "S1_TRAIL" -> S1_TRAIL_DIST_PCT   // legacy
                        else -> S2_TRAIL_DIST_PCT
                    }
                    val trailStop = extreme * (1.0 - dir * distPct / 100.0)
                    curSl = if (curSl > 0) {
                        if (ctx.isLong) max(curSl, trailStop) else min(curSl, trailStop)
                    } else trailStop
                }
            }
            val newWork = work.copy(trailExtreme = extreme, curSlPrice = curSl)
            if (curSl > 0 && behind(price, curSl))
                return LadderTick(LadderEvent.TRAIL_CLOSE, 1.0 - newWork.closedFraction,
                    curSl, closeOrder = true, newState = newWork, note = "трейлинг-стоп (${ctx.trailMode})")
            if (newWork != work) return LadderTick(LadderEvent.NONE, newState = newWork)
        }
        if (work != st) return LadderTick(LadderEvent.NONE, newState = work)
        return LadderTick(LadderEvent.NONE, newState = st)
    }


    // ======================================================================
    //  ГЕЙТЫ ВХОДА (§8.2 + локи/кулдауны)
    // ======================================================================

    /** Начало текущих UTC-суток. */
    fun utcDayStart(now: Long): Long = now - now.mod(86_400_000L)

    /**
     * null — вход разрешён; строка — причина запрета.
     * R93: суточные ограничения УДАЛЕНЫ по всем блокам (бывшие пункты:
     * ручной дневной стоп USDT, лимиты сетапов/день S1≤2/S2,S3≤1, дневной
     * стоп блока −2R, дневной стоп системы −2%). Осталось 6 независимых
     * гейтов: лок символа (физика Bybit one-way), анти-двойной-тап,
     * кулдауны СВОЕГО блока, портфельный лимит экспозиции, лимит позиций
     * СВОЕГО блока.
     */
    fun guardCheck(
        symbol: String,
        isLong: Boolean,
        margin: Double,
        now: Long,
        active: List<ScannerOrder>,
        closed: List<ScannerOrder>,
        equityUsdt: Double,
        cooldownMin: Int,
        doubleLossCooldownMin: Int,
        exposureCapPct: Double,
        // R286: при едином контуре (R284) пер-блочные кулдауны и лимиты
        // позиций НЕ применяются — их роль несут карантин ячеек
        // маршрутизатора и слоты K диспетчера капитала
        contourOn: Boolean = false,
        block: String = "B1",
        setupId: String = "L1",
        maxPosB1: Int = B1_MAX_POSITIONS,   // R76: регулируемые лимиты позиций
        maxPosB2: Int = B2_MAX_POSITIONS,
        maxPosB3: Int = B3_MAX_POSITIONS,   // R86: лимит позиций Блока 3
    ): String? {
        // 1. Лок символа: уже есть активный ордер по этой монете
        val sameSym = active.filter { it.symbol == symbol }
        if (sameSym.isNotEmpty())
            return "по $symbol уже есть активный ордер (#${sameSym.first().id})"

        // 2. Анти-двойной-тап: последний ордер символа создан < 10 с назад
        val lastAny = (active + closed).filter { it.symbol == symbol }
            .maxByOrNull { it.createdAt }
        if (lastAny != null && now - lastAny.createdAt < DOUBLE_TAP_SEC * 1000L)
            return "анти-двойной-тап ${DOUBLE_TAP_SEC}с по $symbol"

        // R91: имя блока — для сообщений независимых риск-гейтов
        val blockRuName = when (block) { "B1" -> "Блока 1"; "B2" -> "Блока 2"; else -> "Блока 3" }

        // 3-4. Пер-блочные кулдауны — ТОЛЬКО вне контура (легаси-режим R91).
        // Под контуром паузы после стопов заменяет карантин ячеек роутера.
        // Записи без метки блока (legacy) учитываются в любом блоке.
        val blockClosed = closed.filter { it.symbol == symbol && (it.block == block || it.block.isBlank()) }
        if (!contourOn) {
        val lastTwo = blockClosed.sortedByDescending { it.closedAt }.take(2)
        if (lastTwo.size == 2 && lastTwo.all { it.status == ScannerOrderStatus.CLOSED_SL } &&
            now - lastTwo.first().closedAt < doubleLossCooldownMin * 60_000L)
            return "два стопа подряд по $symbol — пауза ${doubleLossCooldownMin}м ($blockRuName)"

        // 4. Кулдаун после любого стопа по символу (R91: в пределах своего блока)
        val lastSl = blockClosed.filter { it.status == ScannerOrderStatus.CLOSED_SL }
            .maxByOrNull { it.closedAt }
        if (lastSl != null && now - lastSl.closedAt < cooldownMin * 60_000L)
            return "кулдаун ${cooldownMin}м после стопа по $symbol ($blockRuName)"
        }

        // 4б. R212 (F6): античёрн Б2 по символу. Журнал 21.09: VIRTUAL×5,
        // GALA×5, LINK×4 за ~2ч — цикл «филл 1–3 с → стоп <1 мин → новый
        // сигнал → новый лимит». CLOSED_EXPIRED паузы не давал вовсе,
        // троттлинг был per-signalId (переэмиссия = новый id).
        if (block == "B2") {
            val lastAnyClose = blockClosed.maxByOrNull { it.closedAt }
            if (lastAnyClose != null && now - lastAnyClose.closedAt < B2_CLOSE_COOLDOWN_MIN * 60_000L)
                return "античёрн: пауза ${B2_CLOSE_COOLDOWN_MIN}м после закрытия по $symbol ($blockRuName, R212)"
            val lastExpired = blockClosed.filter { it.status == ScannerOrderStatus.CLOSED_EXPIRED }
                .maxByOrNull { it.closedAt }
            if (lastExpired != null && now - lastExpired.closedAt < B2_EXPIRE_COOLDOWN_MIN * 60_000L)
                return "античёрн: пауза ${B2_EXPIRE_COOLDOWN_MIN}м после снятия лимита по $symbol ($blockRuName, R212)"
            val entries2h = blockClosed.count { now - it.createdAt < B2_CHURN_WINDOW_MS } +
                active.count { it.symbol == symbol }
            if (entries2h >= B2_MAX_ENTRIES_PER_2H)
                return "античёрн: уже $entries2h входов по $symbol за 2ч — кап $B2_MAX_ENTRIES_PER_2H ($blockRuName, R212)"
        }

        // 5. Лимит суммарной экспозиции (маржа), % от эквити — портфельный
        // предохранитель, единственный общий гейт трёх независимых блоков (R93)
        if (exposureCapPct > 0 && equityUsdt > 0) {
            val used = active.sumOf { it.marginUsdt }
            val cap = equityUsdt * exposureCapPct / 100.0
            if (used + margin > cap)
                return "экспозиция ${fmtUsdt(used + margin)} USDT > лимит " +
                    "${fmtUsdt(cap)} USDT (${fmtPct(exposureCapPct)} эквити)"
        }

        // 6. Макс позиций СВОЕГО блока — ТОЛЬКО вне контура (§8.2 легаси);
        // под контуром параллелизм ограничивают слоты K CapitalDispatcher
        if (!contourOn) {
        // R86: строгое сравнение блока (ранее block != "B2" относило Б3 к Б1)
        val maxPos = when (block) { "B1" -> maxPosB1; "B2" -> maxPosB2; else -> maxPosB3 }
        val blockActive = active.count { it.block == block }
        if (blockActive >= maxPos)
            return "лимит позиций $blockRuName: $maxPos (настройка §8.2)"
        }

        // R93: бывшие пункты 8/9/10 (лимиты сетапов суток S1≤2/S2,S3≤1,
        // дневной стоп блока −2R, дневной стоп системы −2%) УДАЛЕНЫ —
        // суточных ограничений по блокам больше нет.
        return null
    }

    // ======================================================================
    //  ОЦЕНКА РЕАЛИСТИЧНОСТИ ЦЕЛЕЙ (для карточки ордера)
    // ======================================================================

    enum class TpReach { HIGH, MEDIUM, LOW }

    data class TpFeasibility(
        val tp1: TpReach, val tp2: TpReach, val tp3: TpReach,
        val score: Int, val note: String,
    )

    /**
     * Оценка реальности достижения TP1–TP3 ДО входа: ожидаемый ход за окно
     * ≈ ATR1h × √(баров) к дистанции цели. ≥2.5 → HIGH, ≥1.2 → MEDIUM.
     */
    fun tpFeasibility(
        isLong: Boolean, entry: Double,
        tp1: Double, tp2: Double, tp3: Double,
        atr1hAbs: Double?, horizonMin: Int,
    ): TpFeasibility {
        val dir = if (isLong) 1.0 else -1.0
        fun reachOf(tp: Double): TpReach {
            val dist = (tp - entry) * dir
            if (dist <= 0 || entry <= 0 || tp <= 0) return TpReach.LOW
            if (atr1hAbs == null || atr1hAbs <= 0) return TpReach.MEDIUM
            val bars = (horizonMin / 60.0).coerceAtLeast(1.0)
            val expected = atr1hAbs * kotlin.math.sqrt(bars)
            val r = expected / dist
            return if (r >= 2.5) TpReach.HIGH else if (r >= 1.2) TpReach.MEDIUM else TpReach.LOW
        }
        val r1 = reachOf(tp1); val r2 = reachOf(tp2); val r3 = reachOf(tp3)
        fun pts(r: TpReach) = when (r) {
            TpReach.HIGH -> 100; TpReach.MEDIUM -> 55; TpReach.LOW -> 15 }
        fun ru(r: TpReach) = when (r) {
            TpReach.HIGH -> "высокая"; TpReach.MEDIUM -> "средняя"; TpReach.LOW -> "низкая" }
        // R380: TP3 может быть упразднён уставом блока (Б1, R377: tp3 = 0) —
        // ступень без цели не оцениваем и в скор/текст не включаем
        if (tp3 <= 0) {
            val score2 = (0.625 * pts(r1) + 0.375 * pts(r2)).toInt()
            return TpFeasibility(r1, r2, r3, score2,
                "TP1 ${ru(r1)} · TP2 ${ru(r2)}")
        }
        val score = (0.5 * pts(r1) + 0.3 * pts(r2) + 0.2 * pts(r3)).toInt()
        return TpFeasibility(r1, r2, r3, score,
            "TP1 ${ru(r1)} · TP2 ${ru(r2)} · TP3 ${ru(r3)}")
    }

    // ======================================================================
    //  ФОРМАТИРОВАНИЕ
    // ======================================================================

    fun fmtPct(v: Double): String =
        String.format(java.util.Locale.US, "%.2f%%", v)

    fun fmtPrice(v: Double): String =
        String.format(java.util.Locale.US, "%.6g", v)

    fun fmtUsdt(v: Double): String =
        String.format(java.util.Locale.US, "%.1f", v)

    fun fmtQty(v: Double): String =
        java.math.BigDecimal(v).setScale(6, java.math.RoundingMode.DOWN)
            .stripTrailingZeros().toPlainString()
}
