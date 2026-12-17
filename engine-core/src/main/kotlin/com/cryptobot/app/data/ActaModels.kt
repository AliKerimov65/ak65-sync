package com.cryptobot.app.data

import com.cryptobot.app.indicators.ActaRegime

/**
 * АЦТА — конфигурация бота (спецификация «Адаптивный циклический торговый
 * алгоритм» v1.0). Одна пара = один независимый циклический движок;
 * направление одно (прямой хедж — запрещённый анти-паттерн, §2.1).
 * Плеча в конфиге нет сознательно (§6): размер позиции — следствие риска
 * на цикл и ATR-стопа; эффективное плечо ограничено 10x сверху.
 */
data class ActaConfig(
    val id: String,
    val symbol: String,
    val riskPct: Double = 0.0075,       // риск на цикл, доля депозита [0.005; 0.01] (§5 guardrails)
    val rangeModuleOn: Boolean = false, // RANGE-модуль (§4.3) — по умолчанию выключен
    val paperMode: Boolean = true,
    val targetPnlUsdt: Double? = null,
    val plan: ActaTradePlan? = null,
)

fun actaConfigToJson(c: ActaConfig): org.json.JSONObject = org.json.JSONObject().apply {
    put("id", c.id); put("symbol", c.symbol); put("riskPct", c.riskPct)
    put("rangeModuleOn", c.rangeModuleOn); put("paperMode", c.paperMode)
    put("targetPnlUsdt", c.targetPnlUsdt ?: 0.0)
    c.plan?.let { put("plan", it.toJson()) }
}

fun actaConfigFromJson(o: org.json.JSONObject): ActaConfig = ActaConfig(
    id = o.getString("id"), symbol = o.getString("symbol"),
    riskPct = o.optDouble("riskPct", 0.0075).coerceIn(0.005, 0.01),
    rangeModuleOn = o.optBoolean("rangeModuleOn"), paperMode = o.optBoolean("paperMode", true),
    targetPnlUsdt = o.optDouble("targetPnlUsdt").takeIf { it > 0 },
    plan = ActaTradePlan.fromJson(o.optJSONObject("plan")),
)

/** Открытая/сопровождаемая позиция АЦТА (одна на движок). */
data class ActaPosition(
    val side: Side,
    val qty: Double,                  // оставшийся объём (после TP1 — половина)
    val qty0: Double,                 // исходный объём (для учёта и частичной фиксации)
    val entry: Double,
    val openTime: Long,
    val entryBarTs: Long,             // startTime бара входа (счёт баров удержания)
    val atrPctEntry: Double,          // ATR% на входе — масштаб всех расстояний
    val atrAbsEntry: Double,
    val stopPct: Double,              // стоп от входа, %
    val tp1Pct: Double,               // цель TP1 (50% объёма), %
    val targetPct: Double,            // цель остатка (информационно; выход — трейлинг)
    val trailPct: Double,             // trailMult × ATR%
    val peak: Double = 0.0,           // лучшая цена с входа (в сторону прибыли)
    val peakPct: Double = 0.0,        // лучший брутто-ПнЛ %
    val tp1Done: Boolean = false,     // 50% зафиксировано, стоп → безубыток+комиссии
    val module: String = "TREND",     // TREND / BREAKOUT / RANGE
    val regime: String = "",
    val score: Double = 0.0,
    val entryMaker: Boolean = true,   // вход был maker (post-only)
    val feesPaid: Double = 0.0,       // накопленные комиссии позиции (paper — расчётные)
    val cycleId: String = "",
) {
    val isOpen: Boolean get() = qty > 0.0 && entry > 0.0
}

/** Ожидающий maker-ордер входа (post-only лимит, живёт ≤2 баров — §4.1). */
data class ActaPending(
    val side: Side,
    val limitPrice: Double,
    val qty: Double,
    val placedBarTs: Long,            // бар выставления; истекает через 2 бара
    val placedMs: Long,
    val orderId: String = "",         // live: реальный orderId для отмены/сверки
    val stopPct: Double = 0.0,
    val tp1Pct: Double = 0.0,
    val targetPct: Double = 0.0,
    val atrPctEntry: Double = 0.0,
    val atrAbsEntry: Double = 0.0,
    val module: String = "TREND",
    val regime: String = "",
    val score: Double = 0.0,
    val cycleId: String = "",
    val taker: Boolean = false,       // R85 (Б4): эскалация — вход тейкером (market) после 2 подряд NO_FILL
    val orderLinkId: String = "",
    val executedQty: Double = 0.0,
)

/** LEARN (§2): телеметрия одного цикла — и сделок, и отказов. */
data class ActaCycleRec(
    val cycleId: String,
    val tsOpen: Long,
    val tsClose: Long,
    val action: String,               // DEAL / VETO_REGIME / VETO_COOLDOWN / VETO_PORTFOLIO /
                                      // NO_SIGNAL / NO_TRADE / FEES_GT_EDGE / NO_FILL / HALT_DAY
    val regime: String = "",
    val score: Double = 0.0,
    val module: String = "",
    val exitType: String = "",        // tp1+trail / trail / stop / veto / time_stop / ""
    val holdBars: Int = 0,
    val pnlGross: Double = 0.0,
    val fees: Double = 0.0,
    val funding: Double = 0.0,
    val pnlNet: Double = 0.0,
    val peakPct: Double = 0.0,        // для адаптации trailMult (§5)
    val atrPctEntry: Double = 0.0,
    val makerEntry: Boolean = true,
    val note: String = "",            // причина отказа/диагностика (для журнала и UI)
    val trusted: Boolean = true,       // false: legacy/неполная атрибуция — не обучать и не менять риск
)

/** R85 (Б1, инструкция «Анализ АЦТА» §2): EV-гейт —
 *  0: вето (эдж < 1× издержек — круг заведомо убыточен);
 *  1: мягкий режим низкой волатильности, половинный размер (1× ≤ эдж < 1.5×);
 *  2: полный размер (эдж ≥ 1.5× издержек).
 *  Прежний множитель 2× отменён: при ATR 5m < ~0.11% он запирал весь спокойный
 *  рынок (перманентное FEES_GT_EDGE часами). */
fun actaEvGate(edgePct: Double, costPct: Double): Int = when {
    edgePct < costPct -> 0
    edgePct < 1.5 * costPct -> 1
    else -> 2
}

/** Адаптированные параметры пары (§5; рамки зашиты в движке). */
data class ActaParams(
    val trailMult: Double = 1.48,     // ∈ [1.06; 3.0] ×ATR (R235: дефолт перед магнитом 1.5, как TP1 — R233; тесный трейл разрешён тюнеру)
    val thrIn: Double = 0.45,         // ∈ [0.45; 0.65]; R85 (Б3): 0.5 → 0.45 — порог был завышен относительно спецификации
    val riskPct: Double = 0.0075,     // ∈ [0.005; 0.01]
)

/** Состояние движка для UI и персистентности. */
data class ActaState(
    val id: String,
    val status: String = "IDLE",      // IDLE / RUNNING / STOPPED
    val regime: String = "",
    val regimeBars: Int = 0,          // сколько баров режим держится
    val message: String = "",
    val lastPrice: Double = 0.0,
    val lastTick: Long = 0L,
    val pos: ActaPosition? = null,
    val pending: ActaPending? = null,
    val closePending: ActaClosePending? = null,
    val plan: ActaTradePlan? = null,
    val ledger: ActaCycleLedger? = null,
    // --- учёт ---
    val realizedNet: Double = 0.0,    // нетто после комиссий и funding
    val realizedGross: Double = 0.0,
    val feesTotal: Double = 0.0,
    val fundingTotal: Double = 0.0,
    val grossProfitPos: Double = 0.0, // сумма положительных нетто (для доли комиссий)
    val grossWinSum: Double = 0.0,    // накопительный валовый плюс DEAL-записей (PF, не зависит от журнала)
    val grossLossSum: Double = 0.0,   // накопительный валовый минус DEAL-записей (положительное число)
    val deals: Int = 0,
    val wins: Int = 0,
    val stops: Int = 0,
    val makerEntries: Int = 0,
    val takerEntries: Int = 0,
    // --- антидребезг / kill-switches (§5г, §2 COOLDOWN) ---
    val cooldownUntilBar: Long = 0L,  // входы запрещены до бара с startTime >
    val quarantineUntil: Long = 0L,   // карантин 4 ч (R85; EV<0 на 20 циклах, автосброс при смене режима)
    val stopsStreak: Int = 0,
    val dayDeals: Int = 0,
    // R90: дневной контекст для карточки главной («за сутки»). Действителен,
    // пока dayStamp == nowMs / 86_400_000 — иначе UI трактует «сутки» как 0.
    val dayStamp: Long = 0L,          // текущие сутки (nowMs / 86_400_000)
    val dayStartNet: Double = 0.0,    // realizedNet на начало суток
    val dayWins: Int = 0,             // прибыльные сделки за сутки
    val haltDay: Boolean = false,
    val makerOnlyMode: Boolean = false, // доля комиссий >20% валового плюса
    val lastReject: String = "",      // R85 (Б6): последний код+причина отказа — в статус карточки
    val blocksText: String = "",      // R85 (Б5): активные блокировки со счётчиками/таймерами (строка от движка)
    // --- комиссии/эквити ---
    val takerFeePct: Double = 0.055,
    val makerFeePct: Double = 0.02,
    val feeRatesLive: Boolean = false,
    val equityUsdt: Double = 0.0,
    // --- адаптация ---
    val params: ActaParams = ActaParams(),
    val cyclesSinceAdapt: Int = 0,
    val lastAdaptNote: String = "",
    // --- телеметрия (последние 60 циклов, новые первыми) ---
    val cycles: List<ActaCycleRec> = emptyList(),
    // --- портфельный уровень ---
    val portfolioHalt: Boolean = false,
    val portfolioOpen: Int = 0,
    val chartCandles: List<Candle> = emptyList(),
    // ── R307: свежесть и аномалии (рантайм-диагностика, не персистится) ──
    val freshVeto: String = "",     // активное вето свежести каналов (иначе "")
    val anomalyText: String = "",   // флаги радара аномалий последнего решения
) {
    /** PF нетто из накопительных счётчиков DEAL (P1-5): не зависит от вытеснения
     *  журнала вето-спамом и включает частичные фиксации TP1. */
    val profitFactor: Double
        get() = if (grossLossSum > 0) grossWinSum / grossLossSum
            else if (grossWinSum > 0) 99.0 else 0.0
    val feeShare: Double
        get() = if (grossProfitPos > 0) feesTotal / grossProfitPos else 0.0
    val makerShare: Double
        get() = (makerEntries + takerEntries).let { if (it > 0) makerEntries.toDouble() / it else 1.0 }
}
