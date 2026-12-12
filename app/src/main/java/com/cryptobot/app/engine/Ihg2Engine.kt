package com.cryptobot.app.engine

import com.cryptobot.app.data.Candle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * IHG-2 — ЯДРО (R301 «ПОЛНЫЙ ЗАПУСК», 7.12.72/vc321). Единственный движок
 * вкладки «Боты»: СИМ (бумажное исполнение на зеркале портфеля) или LIVE
 * (боевые PostOnly-ордера через менеджер). Теней нет и не будет.
 *
 * Доктрина:
 *  - входы: контр-импульсный грид лимитов обеих сторон от якоря стороны,
 *    шаг = clamp(stepK × ATR% × brainStepMul, gMin, gMax); якорь подтягивается
 *    к цене только пока корзина стороны пуста (бег за ценой с ногами запрещён);
 *  - режимы (R305, гистерезис по ADX): ФЛЭТ — решётка добывает обе стороны;
 *    ТРЕНД-ВВЕРХ/ВНИЗ — только ПРО-ТРЕНД сторона (те же лимитные ноги на
 *    откатах, мейкером), контр-тренд входы сняты режимом; предохранитель:
 *    плавающий минус про-тренд корзины глубже TREND_FLOAT_STOP_PCT% эквити —
 *    входы стоят (разворот не доливаем); R304: этап C «ТРЕНД-РАЙДЕР» удалён
 *    навсегда — его функцию наследует тренд-режим решётки под управлением
 *    нейросети (нога/шаг/тейк/паузы), тейкер-погони за ценой больше нет;
 *  - выход корзины: единый TP стороны от средней, дистанция = max(шаг,
 *    3 × круговая maker-комиссия) × brainTpMul; экономический пол (×1.0 мозга)
 *    НЕПРИКОСНОВЕНЕН — нейросеть может только увеличивать дистанцию;
 *  - R364: ножницы/замок/таяние УДАЛЕНЫ из ядра и снимка целиком (пара
 *    замка больше не устойчивое состояние — R359 банкает каждый свинг
 *    порознь, котёл не наполняется и не жжёт резерв);
 *  - нейросеть Ihg2Brain управляет шагом/тейком/ногой/паузами через
 *    Ihg2Cmd — ядро применяет команды сквозь жёсткие клампы конфига;
 *  - LIVE: ядро НЕ ходит на биржу — отдаёт Ihg2Action менеджеру и принимает
 *    филлы через onLiveFill (дедуп по execId); персист через exportState;
 *  - движок детерминирован: всё время приходит параметрами, wall-clock не
 *    используется (юнит-тесты).
 */
class Ihg2Engine(
    var config: IhgConfig,
    private val onEvent: (String) -> Unit = {},
) {
    companion object {
        const val FUNDING_PERIOD_MS = 8 * 3_600_000L
        // Аудит 01.12.2026 (Решение 4): пол = 4× круговая (maker+taker) — раньше
        // 3× двойной maker занижал реальные издержки (выход часто тейкером);
        // VIP0: 4×(0.0002+0.00055) = 0.30% против прежних 0.12%.
        const val MIN_EDGE_MULT = 4.0
        const val CYCLE_RING = 50
        const val EVENT_RING = 30
        const val TP_REQUOTE_DRIFT = 0.001         // LIVE: реквот единого TP при дрейфе >0.10%
        const val TP_REQUOTE_QTY = 0.001           // R317-Б: …и при расхождении ОБЪЁМА >0.1%
        const val MIN_ORDER_NOTIONAL = 5.0         // минимальный номинал ордера Bybit, USDT
        const val CANDLE_RING = 180           // R310-В1: глубина кольца свечей 1м
        const val TRAP_GUARD_TTL_MS = 10 * 60_000L  // R310-Б: жизнь крыши без освежения
        // R315-А: жизнь аренды паузы без продления мозгом (как крыша радара):
        // блокировка не живёт дольше lease без свежей команды — защёлки нет
        const val PAUSE_LEASE_MS = 10 * 60_000L
        // ── R316-В: REDUCE — контролируемое сокращение безнадёжной корзины ──
        const val REDUCE_FRACTION = 0.25           // доля сокращения за шаг
        const val REDUCE_COOLDOWN_MS = 2 * 3_600_000L   // не чаще раза в 2 часа на сторону
        const val REDUCE_MAX_PER_CYCLE = 3         // не более 3 сокращений за жизнь корзины
        const val TREND_SLOTS_BOOST = 2            // R306: +слотов про-тренд стороне в тренд-режиме (усреднение)
        const val TREND_REANCHOR_STEPS = 2.0       // R306: подтяжка якоря при противоходе ≥ 2 шагов сетки
        const val TREND_PULL_LOG_GAP_MS = 300_000L // R306: лог подтяжки якоря не чаще 5 минут
        const val DOSE_COOLDOWN_MS = 30 * 60_000L
        const val REVERSAL_WINDOW_MS = 10 * 60_000L   // R313: окно разворота после свипа+возврата
        const val STRUCT_MARK_RING = 12               // R313: кольцо меток структуры на графике // R312-Д: одна доза на сторону не чаще 30 минут
        const val LADDER_FRESH_MS = 45_000L       // R312-А: лестница мозга свежа 45 с (такт 5 с)
    }

    // ── внутреннее состояние (снимок собирается в emit) ──
    private val legs = mutableListOf<Ihg2Leg>()
    /** R305: ядро рождается ОСТАНОВЛЕННЫМ и оживает только activate() после
     *  полной сборки в менеджере (восстановление снимка + мозг). Урок гонки
     *  масс-старта vc324 (47.68): цикл цен и персист не должны видеть
     *  недособранное ядро — иначе пустое состояние затирает живой снимок. */
    @Volatile var running = false; private set
    private var stopped = false
    private var realizedPnl = 0.0
    private var fundingPaid = 0.0
    private var feesPaidTotal = 0.0     // комиссии за жизнь ядра
    private var mirrorEquity = 0.0
    private var mirrorAvailable = 0.0
    private var lastPrice = 0.0
    private var adx = 0.0
    private var atrPct = 0.0
    private var trendDir = 0
    private var regime = Ihg2Regime.UNCERTAIN
    private var trendBrakeOn = false
    private var trendBrakeSide: IhgLegSide? = null   // R315-В: за какую корзину держим предохранитель
    private var trendPulls = 0              // R306: счётчик подтяжек якоря (транзит в состояние/снимок)
    private var lastTrendPullLogMs = 0L
    // R310-В1: кольцо свечей 1м контура — глаза нейросети и график карточки
    private val candles1m = ArrayDeque<Candle>()
    // R310-Б: крыша/пол якоря от радара-ловушек (TTL, освежается тактом нейросети)
    private var trapCapL = 0.0
    private var trapFloorS = 0.0
    private var trapGuardMs = 0L
    // R310-Г: дозы усреднения по сторонам за текущую корзину (анти-мартингейл)
    private var dosesL = 0
    private var dosesS = 0
    // R312-Д: метка последней дозы стороны (кулдаун; персист ldl/lds)
    private var lastDoseMsL = 0L
    private var lastDoseMsS = 0L
    // R313: структурная согласованность (водитель режима; персист sc)
    private var structConf = 0
    // R313: окно разворота после свипа+возврата (персист rvl/rvtl, rvs/rvts)
    private var revLLevel = 0.0
    private var revLUntilMs = 0L
    private var revSLevel = 0.0
    private var revSUntilMs = 0L
    // R313: метки структуры для графика "ms|KIND|price" (кольцо 12; персист se)
    private val structMarks = ArrayDeque<String>()
    // R314: учёт исходов сигналов структуры (кредитное присвоение; персист os/op/oam)
    val outcomes = Ihg2Outcomes.Book()
    private var outLastAuditMs = 0L
    // R340: единственный входной контракт — полные свежие решения мозга.
    private var brainDecisionsL = listOf<Ihg2EntryDecision>()
    private var brainDecisionsS = listOf<Ihg2EntryDecision>()
    private var activeCampaignPlan: Ihg2CampaignPlan? = null
    private var campaignPhase = Ihg2CampaignPhase.PROTECT
    private var campaignNextAction = "жду первый план мозга"
    // R370 П6а: растёт на каждой обработке SetCampaignPlan — мозг по росту
    // видит вердикт ядра/TCN о своём плане (принят/отозван).
    private var campaignPlanVer = 0L
    private var brainDecisionsMsL = 0L
    private var brainDecisionsMsS = 0L
    private var brainEntryWhyL = ""
    private var brainEntryWhyS = ""
    // R373 устав §1: метка последнего ТЕЙКЕР-фила (пролома) стороны —
    // добор этой стороны на паузе SCISSORS_DWELL_MS (устав·Г7 ножницы)
    private var lastTakerFillMsL = 0L
    private var lastTakerFillMsS = 0L
    // R373 устав §2: троттл сторожа кровотечения одновременного хеджа
    private var lastBleedWarnMs = 0L
    private var fundingRate8h = 0.0
    private var nextFundingMs = 0L
    private var anchorL = 0.0
    private var anchorS = 0.0
    private var tpL = 0.0
    private var tpS = 0.0
    // R319 «СЛОН»: ручной тейк сторон (приоритет над авторесчётом, обе стороны)
    // и щит ручного контура S7 (стоп новых входов и авто-разводов этой монеты)
    private var manualTpL = 0.0
    private var manualTpS = 0.0
    private var s7Shield = false
    // Тейк безубытка, ожидающий филла выстрела S7 (рантайм): ставится строго
    // ПОСЛЕ исполнения добора — старая корзина не получает чужую цель ни на тик
    private var pendingS7TpL = 0.0
    private var pendingS7TpS = 0.0
    private var tpLinkL = ""
    private var tpLinkS = ""
    private var tpOrderIdL = ""
    private var tpOrderIdS = ""
    private var cycleIdL = 0L
    private var cycleIdS = 0L
    private var cOpenMsL = 0L
    private var cOpenMsS = 0L
    private var cFeesL = 0.0
    private var cFeesS = 0.0
    private var cFundingL = 0.0
    private var cFundingS = 0.0
    private var cMaxMinusL = 0.0
    private var cMaxMinusS = 0.0
    private var cyclesClosedL = 0
    private var cyclesWonL = 0
    private var cyclesWonS = 0
    // суточные накопители результативности (карточка «Боты»; скользят по UTC-суткам)
    private var dayKeyUtc = -1L
    private var dayPnl = 0.0
    private var dayDeals = 0
    private var dayWins = 0
    private var cyclesClosedS = 0
    private var cyclesNetL = 0.0
    private var cyclesNetS = 0.0
    private val cycles = ArrayDeque<Ihg2CycleRecord>()
    private var lastFundingWindowTs = 0L
    // ── нейросеть (действующие множители; клампы при применении) ──
    private var brainStepMul = 1.0
    private var brainTpMul = 1.0
    private var brainLegMulL = 1.0
    private var brainLegMulS = 1.0
    private var brainPausedL = false
    // R315-А: аренды пауз (0 — нет); продлеваются тактом мозга, истекают сами
    private var brainPauseLUntilMs = 0L
    private var brainPauseSUntilMs = 0L
    private var brainPausedS = false
    // ── R316 «ВЫХОД ИЗ ЯМЫ» ──
    private var exitModeL = false        // А. тейк зависшей стороны у экономического пола
    private var exitModeS = false
    private var htfDir = 0               // Г. направление структуры старшего ТФ
    private var lastReduceMsL = 0L       // В. REDUCE: кулдаун и счёт за жизнь корзины
    private var lastReduceMsS = 0L
    private var reduceCountL = 0
    private var reduceCountS = 0
    // ── R317-А: портфельный купол (кормит менеджер каждый такт, чистая
    // функция дефицита — без защёлок; TTL не нужен: такт 5 с, молчание
    // менеджера невозможно без остановки самого контура) ──
    private var domeLevel = 0
    private var domeDir = 0
    // R318 «ПАРА»: восстановленный контур замка и антифоссил.
    private var atrDayFrac = 0.0
    private var fossilL = false
    private var fossilS = false
    private var lastAmortMsL = 0L
    private var lastAmortMsS = 0L
    private var amortCountL = 0
    private var amortCountS = 0
    private var amortUsdtL = 0.0
    private var amortUsdtS = 0.0
    private var fossilsBornL = 0
    private var fossilsBornS = 0
    private var reentryBlockUntilL = 0L
    private var reentryBlockUntilS = 0L
    private var reentryBlockDirL = 0
    private var reentryBlockDirS = 0
    // R340: закрытые сканером бары, нетто-эквити и exactly-once инвалидация LIVE.
    private var fastCandles = listOf<Candle>()
    private var htfCandles = listOf<Candle>()
    private var dayEquityAnchor = 0.0
    private var dayAnchorBase = 0.0     // R414: база эквити, на которой поставлен якорь дня
    private var netEquityAnchor = 0.0
    private var netEquityPeak = 0.0
    private var invalidationLinkL = ""
    private var invalidationLinkS = ""
    private var closeLinkL = ""
    private var closeLinkS = ""
    private var closeQtyL = 0.0
    private var closeQtyS = 0.0
    private var brainNote = ""
    private var brainActs = 0
    private var seq = 0L
    private var startMs = 0L
    private val events = ArrayDeque<String>()
    // LIVE: очередь действий к менеджеру и дедуп исполнений
    private val pendingActions = mutableListOf<Ihg2Action>()
    private val seenExecIds = LinkedHashSet<String>()
    // R346: единая кампания от первой ноги до полного выхода обеих сторон.
    // R367: recovery-автомат удалён; S7-телеметрия (legDir/liqDist/stableMs)
    // удалена вместе с ним — ручной контур R319 судит человек, без гейтов.
    private var lastPriceMs = 0L
    private var campaignId = 0L
    private var campaignSeq = 0L
    private var campaignStartMs = 0L
    private var campaignRealized0 = 0.0
    private var lastCampaignNet = 0.0
    private var cycleRecordSeq = 0L

    private val _state = MutableStateFlow(Ihg2State(id = config.id, equity0 = config.equity0,
        liveMode = config.liveMode,
        simEquityOverrideUsdt = if (config.paperMode) config.simEquityOverrideUsdt else 0.0))
    val state: StateFlow<Ihg2State> = _state

    init { emit() }

    /** Нетто кампании при полном выходе обеих ног по одной цене. */
    fun campaignNetAt(price: Double, exitFeeRate: Double = IhgDoctrine.TAKER_FEE): Double {
        if (campaignId <= 0L || price <= 0.0) return 0.0
        val f = legs.filter { it.status == Ihg2LegStatus.FILLED }
        val gross = f.sumOf {
            val dir = if (it.side == IhgLegSide.LONG) 1.0 else -1.0
            dir * (price - it.fillPrice) * it.qty
        }
        val feesIn = f.sumOf { it.feesEntry }
        val feesOut = f.sumOf { it.qty * price * exitFeeRate }
        return realizedPnl - campaignRealized0 + gross - feesIn - feesOut + cFundingL + cFundingS
    }

    private fun ensureCampaign(nowMs: Long) {
        if (campaignId > 0L) return
        campaignId = ++campaignSeq
        campaignStartMs = nowMs
        campaignRealized0 = realizedPnl
        lastCampaignNet = 0.0
    }

    private fun finishCampaignIfFlat() {
        if (campaignId <= 0L || legs.any { it.status == Ihg2LegStatus.FILLED }) return
        if (lastPrice > 0.0) lastCampaignNet = campaignNetAt(lastPrice)
        campaignId = 0L; campaignStartMs = 0L; campaignRealized0 = 0.0
    }

    // ── публичный контур ──

    /** Контекст рынка: ADX/ATR быстрого ТФ, направление тренда (DI), фандинг. */
    fun updateContext(adx: Double, atrPct: Double, fundingRate8h: Double, nextFundingMs: Long,
                      trendDir: Int = 0, structConf: Int = -1, htfDir: Int = 0,
                      atrDayFrac: Double = 0.0,
                      fastCandles: List<Candle> = emptyList(),
                      htfCandles: List<Candle> = emptyList()) {
        if (adx > 0) this.adx = adx
        if (atrPct > 0) this.atrPct = atrPct
        if (atrDayFrac > 0) this.atrDayFrac = atrDayFrac
        this.fastCandles = fastCandles
        this.htfCandles = htfCandles
        this.trendDir = trendDir.coerceIn(-1, 1)
        // R316-Г: структура старшего ТФ — водитель гейта первой ноги
        this.htfDir = htfDir.coerceIn(-1, 1)
        // R313: согласованность структуры — водитель режима. Дефолт для старых
        // вызовов (тесты, прайминг): направление есть — считаем подтверждённым
        this.structConf = if (structConf >= 0) structConf.coerceAtMost(4)
        else if (trendDir != 0) 2 else 0
        this.fundingRate8h = fundingRate8h
        if (nextFundingMs > 0) this.nextFundingMs = nextFundingMs
    }

    /** Зеркало портфеля (СИМ: эквити/свободная маржа Bybit; LIVE: баланс кошелька). */
    fun setMirror(equity: Double, available: Double) {
        if (equity > 0) mirrorEquity = equity
        if (available >= 0) mirrorAvailable = available
    }

    /** R310-В1: заливка кольца свечей 1м из контура (менеджер, публичный kline).
     *  Идемпотентно по startTime; ядро, радар и график карточки видят одни свечи. */
    fun setCandles1m(list: List<Candle>) {
        if (list.isEmpty()) return
        val last = candles1m.lastOrNull()?.startTime ?: 0L
        var added = false
        for (c in list) {
            if (c.startTime <= last) continue
            candles1m.addLast(c); added = true
        }
        if (!added && candles1m.isNotEmpty()) {
            // тот же набор: хвост может перерисоваться (текущий незакрытый бар)
            val tail = list.lastOrNull() ?: return
            if (candles1m.last().startTime == tail.startTime) candles1m[candles1m.size - 1] = tail
        }
        while (candles1m.size > CANDLE_RING) candles1m.removeFirst()
        emit()
    }

    /** R310-Б: крыша якоря ЛОНГ / пол якоря ШОРТ от радара-ловушек.
     *  0/0 — чисто, страж снят. Освежается каждый такт нейросети. */
    fun setTrapGuard(capL: Double, floorS: Double, nowMs: Long) {
        trapCapL = capL; trapFloorS = floorS
        if (capL > 0 || floorS > 0) trapGuardMs = nowMs
    }

    /** R317-А: портфельный купол — менеджер пересчитывает каждый такт и
     *  доставляет сюда уровень и направление перегруза. Чистый вход для
     *  мозга (§8 читает из состояния); эмит — с ближайшим тиком цены. */
    fun setDome(level: Int, dir: Int) {
        domeLevel = level.coerceIn(0, 3)
        domeDir = dir.coerceIn(-1, 1)
    }

    private fun trapGuardFresh(nowMs: Long): Boolean =
        trapGuardMs > 0 && nowMs - trapGuardMs <= TRAP_GUARD_TTL_MS

    /** R313: СВИП + ВОЗВРАТ — структурный сигнал разворота. Открывает стороне
     *  окно 10 минут: гейт режима пропускает её, якорь встаёт к уровню возврата,
     *  страж ловушки на окно уступает (возврат и есть «отбой» манипуляции).
     *  side = ЛОНГ для сноса лоу с возвратом, ШОРТ — зеркально. */
    fun onSweepReclaim(side: IhgLegSide, reclaimPrice: Double, sweptLevel: Double, nowMs: Long,
                       spike: Boolean = false, vwapDeep: Boolean = false) {
        if (reclaimPrice <= 0) return
        val kind = if (side == IhgLegSide.LONG) "SWEEP_L" else "SWEEP_S"
        // метка факта сигнала рисуется ВСЕГДА, даже если класс под вето (честность графика)
        addStructMark(nowMs, kind, if (sweptLevel > 0) sweptLevel else reclaimPrice)
        // R314: байесовское вето класса — окно НЕ открываем, решение и исход не регистрируем
        if (!outcomes.verdict(kind, spike, vwapDeep)) {
            onEvent("📉 ${config.symbol}: окно разворота ПРОПУЩЕНО — байесовское вето класса «" +
                "${Ihg2Outcomes.classRu(kind, spike, vwapDeep)}» (исходы ${outcomes.hint(kind)})")
            emit()
            return
        }
        if (side == IhgLegSide.LONG) { revLLevel = reclaimPrice; revLUntilMs = nowMs + REVERSAL_WINDOW_MS }
        else { revSLevel = reclaimPrice; revSUntilMs = nowMs + REVERSAL_WINDOW_MS }
        // R314: досье решения — исход резолвится по follow-through в шагах сетки
        val learn = mutableListOf<String>()
        outcomes.register(kind, if (side == IhgLegSide.LONG) 1 else -1, reclaimPrice, stepG(), nowMs, spike, vwapDeep, learn)
        learn.forEach { onEvent(it) }
        val hint = outcomes.hint(kind)
        onEvent("🔱 ${config.symbol}: свип ${fmtP(sweptLevel)} + возврат ${fmtP(reclaimPrice)} — " +
            "окно разворота ${REVERSAL_WINDOW_MS / 60_000} мин, сторона " +
            "${if (side == IhgLegSide.LONG) "ЛОНГ" else "ШОРТ"} вооружена" +
            (if (hint.isNotEmpty()) " (исходы класса $hint)" else ""))
        emit()
    }

    /** R314: досье сигнала структуры без торгового решения (CHoCH — только измерение, вето в v1 не применяется). */
    fun registerStructSignal(kind: String, dir: Int, level: Double, spike: Boolean, vwapDeep: Boolean, nowMs: Long) {
        if (level <= 0 || dir == 0) return
        val learn = mutableListOf<String>()
        outcomes.register(kind, dir, level, stepG(), nowMs, spike, vwapDeep, learn)
        if (learn.isNotEmpty()) { learn.forEach { onEvent(it) }; emit() }
    }

    /** R314: часовой самоаудит исходов (строка для журнала). */
    fun auditOutcomes(): String = outcomes.auditText(config.symbol)

    /** R314: отметка проведённого аудита (персист oam). */
    fun markOutcomesAudited(nowMs: Long) { outLastAuditMs = nowMs; emit() }

    /** R313: метка структуры на график (CHoCH/свип), кольцо 12, персист. */
    fun addStructMark(ms: Long, kind: String, price: Double) {
        structMarks.addFirst("$ms|$kind|${"%.8g".format(price)}")
        while (structMarks.size > STRUCT_MARK_RING) structMarks.removeLast()
    }

    private fun reversalActive(side: IhgLegSide, nowMs: Long): Boolean =
        if (side == IhgLegSide.LONG) revLUntilMs > nowMs else revSUntilMs > nowMs

    /** R310-Г: ДОЗА усреднения зависшей стороны — исполнение.
     *  Мозг решил «когда», менеджер посчитал «сколько» (Ihg2Dose + PIM-гейт).
     *  СИМ: синтетическое исполнение по текущей цене с тейкер-комиссией.
     *  LIVE: рыночная заявка через канал действий (fill придёт в onLiveFill).
     *  После доливания: средняя/TP пересчитываются штатно, якорь = цена. */
    /** R340: новые автономные дозы запрещены. Старые корзины и уже исполненные
     *  legacy-ноги сохраняются; S7 остаётся отдельным ручным контуром. */
    fun applyDose(side: IhgLegSide, qty: Double, price: Double, nowMs: Long, note: String): Boolean = false

    /** R318: амортизация исполняется только по команде мозга и повторно
     *  проверяет фоссил, благоприятное окно, кулдаун и предел ломтиков. */
    fun amortizeFossil(side: IhgLegSide, price: Double, nowMs: Long, note: String): Boolean {
        if (stopped || price <= 0 || s7Shield) return false
        val f = filled(side)
        if (f.isEmpty() || hasPendingClose(side)) return false
        val fossil = if (side == IhgLegSide.LONG) fossilL else fossilS
        if (!fossil) return false
        val last = if (side == IhgLegSide.LONG) lastAmortMsL else lastAmortMsS
        if (last > 0 && nowMs - last < Ihg2Policy.AMORT_COOLDOWN_MS) return false
        val cnt = if (side == IhgLegSide.LONG) amortCountL else amortCountS
        if (cnt >= Ihg2Policy.AMORT_MAX_PER_CYCLE) return false
        val atr1hAbs = atrPct / 100.0 * price
        val win = candles1m.takeLast(Ihg2Policy.AMORT_BARS)
        if (win.size < 10) return false
        val hi = win.maxOf { it.high }; val lo = win.minOf { it.low }
        if (!Ihg2Policy.amortizeWindow(side == IhgLegSide.LONG, price, hi, lo, atr1hAbs)) return false
        val total = f.sumOf { it.qty }
        var qtyCut = total * Ihg2Policy.AMORT_FRACTION
        if (qtyCut * price < MIN_ORDER_NOTIONAL) qtyCut = MIN_ORDER_NOTIONAL / price
        if (qtyCut >= total * 0.999 || (total - qtyCut) * price < MIN_ORDER_NOTIONAL) qtyCut = total
        if (side == IhgLegSide.LONG) { lastAmortMsL = nowMs; amortCountL++ }
        else { lastAmortMsS = nowMs; amortCountS++ }
        if (config.liveMode) {
            val oid = if (side == IhgLegSide.LONG) tpOrderIdL else tpOrderIdS
            if (oid.isNotEmpty())
                pendingActions += Ihg2Action.CancelOid(oid, "амортизация: реквот TP под новый объём")
            if (side == IhgLegSide.LONG) { tpLinkL = ""; tpOrderIdL = "" }
            else { tpLinkS = ""; tpOrderIdS = "" }
            val linkId = "I2-${if (side == IhgLegSide.LONG) "L" else "S"}${++seq}-A"
            enqueueClose(side, qtyCut, linkId, note)
        } else {
            // R368: тейкер-выход с проскальзыванием (единый закон SimFillModel);
            // выход ЛОНГА — sell-тейкер: сторона ордера обратна корзине
            val exitPx = SimFillModel.takerFill(side != IhgLegSide.LONG, price).price
            val before = realizedPnl
            reduceBasketByQty(side, qtyCut, exitPx, IhgDoctrine.TAKER_FEE, nowMs, note)
            val dn = realizedPnl - before
            if (side == IhgLegSide.LONG) amortUsdtL += dn else amortUsdtS += dn
        }
        val msg = "⛏ ${config.symbol}: амортизация ${if (side == IhgLegSide.LONG) "ЛОНГ" else "ШОРТ"} " +
            "−${"%.1f".format(qtyCut / total * 100)}% по ${fmtP(price)} — $note"
        log(msg); onEvent(msg)
        emit()
        return true
    }

    /** R316-В: REDUCE — контролируемое сокращение зависшей корзины по решению
     *  PIM-ветви (безнадёжна + ликвидация близко). Доля за шаг, кулдаун и
     *  счёт на цикл — рельсы антимартингейла в обратную сторону. СИМ:
     *  реализация немедленно по цене тика; LIVE: рыночное сокращение через
     *  менеджер (linkId -R), учёт по факту филла биржи. */
    fun applyReduce(side: IhgLegSide, frac: Double, price: Double, nowMs: Long, note: String): Boolean {
        if (stopped || frac <= 0.0 || frac > 0.5 || price <= 0) return false
        val f = filled(side)
        if (f.isEmpty() || hasPendingClose(side)) return false
        val total = f.sumOf { it.qty }
        val qtyCut = total * frac
        // минимумы биржи: и срез, и остаток обязаны быть выше пыли
        if (qtyCut * price < MIN_ORDER_NOTIONAL) return false
        if ((total - qtyCut) * price < MIN_ORDER_NOTIONAL) return false
        val last = if (side == IhgLegSide.LONG) lastReduceMsL else lastReduceMsS
        if (last > 0 && nowMs - last < REDUCE_COOLDOWN_MS) return false
        val cnt = if (side == IhgLegSide.LONG) reduceCountL else reduceCountS
        if (cnt >= REDUCE_MAX_PER_CYCLE) return false
        if (side == IhgLegSide.LONG) { lastReduceMsL = nowMs; reduceCountL++ }
        else { lastReduceMsS = nowMs; reduceCountS++ }
        if (config.liveMode) {
            // TP под старый объём больше не соответствует корзине: снимаем,
            // maintainTpsLive перевыставит свежий по факту учёта среза
            val oid = if (side == IhgLegSide.LONG) tpOrderIdL else tpOrderIdS
            if (oid.isNotEmpty())
                pendingActions += Ihg2Action.CancelOid(oid, "REDUCE: реквот TP под новый объём")
            if (side == IhgLegSide.LONG) { tpLinkL = ""; tpOrderIdL = "" }
            else { tpLinkS = ""; tpOrderIdS = "" }
            val linkId = "I2-${if (side == IhgLegSide.LONG) "L" else "S"}${++seq}-R"
            enqueueClose(side, qtyCut, linkId, note)
        } else {
            // R368: тейкер-выход с проскальзыванием (единый закон SimFillModel);
            // сторона ордера обратна корзине (выход ЛОНГА — sell-тейкер)
            val exitPx = SimFillModel.takerFill(side != IhgLegSide.LONG, price).price
            reduceBasketByQty(side, qtyCut, exitPx, IhgDoctrine.TAKER_FEE, nowMs, note)
        }
        emit()
        return true
    }

    /** R316-В: пропорциональное сокращение корзины на qtyCut по цене выхода:
     *  нетто среза честно реализуется в банк (минус не скрывается), ноги
     *  масштабируются pro-rata (средняя не двигается), доли комиссий и
     *  фандинга уходят вместе со срезанной частью. */
    private fun reduceBasketByQty(side: IhgLegSide, qtyCut: Double, exitPrice: Double,
                                  exitFeeRate: Double, nowMs: Long, why: String) {
        val f = filled(side)
        if (f.isEmpty() || qtyCut <= 0 || exitPrice <= 0) return
        val total = f.sumOf { it.qty }
        if (qtyCut >= total * 0.999) {   // срез всего остатка = закрытие корзины
            closeBasketAt(side, exitPrice, exitFeeRate, nowMs, why)
            return
        }
        val share = qtyCut / total
        val dir = if (side == IhgLegSide.LONG) 1.0 else -1.0
        val gross = f.sumOf { dir * (exitPrice - it.fillPrice) * it.qty * share }
        val feesIn = f.sumOf { it.feesEntry * share }
        val feesExit = qtyCut * exitPrice * exitFeeRate
        val fundingCut = (if (side == IhgLegSide.LONG) cFundingL else cFundingS) * share
        val net = gross - feesIn - feesExit + fundingCut
        realizedPnl += net
        feesPaidTotal += feesIn + feesExit
        dayRoll(nowMs); dayPnl += net; dayDeals++; if (net > 0) dayWins++
        for (leg in f) { leg.qty *= (1.0 - share); leg.feesEntry *= (1.0 - share) }
        legs.removeAll { it.status == Ihg2LegStatus.FILLED && it.qty * exitPrice < 0.5 }
        if (side == IhgLegSide.LONG) { cFundingL *= (1.0 - share); cFeesL *= (1.0 - share) }
        else { cFundingS *= (1.0 - share); cFeesS *= (1.0 - share) }
        retargetTp(side)
        val sideTxt = if (side == IhgLegSide.LONG) "ЛОНГ" else "ШОРТ"
        log("🪓 ${config.symbol}: REDUCE $sideTxt −${"%.1f".format(share * 100)}%: реализовано " +
            "${"%.2f".format(net)} USDT, остаток ${fmtQ(total - qtyCut)} — $why")
        onEvent("🪓 ${config.symbol}: REDUCE $sideTxt −${"%.1f".format(share * 100)}% (${"%.2f".format(net)} USDT) — $why")
        emit()
    }

    fun onPrice(price: Double, nowMs: Long) {
        if (price <= 0) return
        if (startMs == 0L) startMs = nowMs
        lastPrice = price
        lastPriceMs = nowMs
        paperFunding(price, nowMs)
        // R314: досье исходов тикают ВСЕГДА (даже на паузе — рынок не ждёт)
        if (outcomes.pending.isNotEmpty()) {
            val learnEvents = mutableListOf<String>()
            val resolved = outcomes.onPrice(price, nowMs, learnEvents)
            if (resolved || learnEvents.isNotEmpty()) { learnEvents.forEach { onEvent(it) }; emit() }
        }
        dayRoll(nowMs)
        if (running) {
            // Режим приходит только командой мозга; механического updateRegime нет.
            expirePauseLease(IhgLegSide.LONG, nowMs)
            expirePauseLease(IhgLegSide.SHORT, nowMs)
            updateTrendBrake(price)
            updateBleedWatch(nowMs)
            enforceInvalidations(price, nowMs)
            if (config.liveMode) {
                maintainGridsLive(price, nowMs)
                maintainTpsLive(price)
            } else {
                // Касание исполняет только живой APPROVED-план; сверка после него
                // не может снять ордер раньше филла. Протухший план matchEntries не пустит.
                matchEntries(price, nowMs)
                maintainGrids(price, nowMs)
                matchTakeProfits(price, nowMs)
            }
        }
        trackCyclePain(price)
        trackFossils(price)
        emit()
    }

    /** R363: атрибуция исходов по авторам решений. Агрегат по закрытым циклам
     *  кольца: author → (победы, поражения, суммарный нетто). "legacy" — циклы
     *  без автора (ручные/усыновлённые ноги, снимки до R363). Вычисляется из
     *  cycles на лету — отдельного персистируемого состояния не требует. */
    fun authorStats(): Map<String, Triple<Int, Int, Double>> {
        val acc = linkedMapOf<String, Triple<Int, Int, Double>>()
        for (c in cycles) {
            val key = c.author.ifBlank { "legacy" }
            val cur = acc[key] ?: Triple(0, 0, 0.0)
            acc[key] = Triple(cur.first + (if (c.net > 0) 1 else 0),
                cur.second + (if (c.net <= 0) 1 else 0), cur.third + c.net)
        }
        return acc
    }

    /** Внешнее окно фандинга (LIVE — боевой учёт по выписке), идемпотентно по метке. */
    fun onFunding(longAmount: Double, shortAmount: Double, nowMs: Long) {
        if (nowMs <= lastFundingWindowTs) return
        lastFundingWindowTs = nowMs
        accrue(longAmount, shortAmount)
        emit()
    }

    /** Оживление ядра после полной сборки (снимок + мозг восстановлены).
     *  Остановленное stop() ядро не воскресает: жизненный цикл экземпляра один,
     *  новый старт — новый экземпляр от менеджера. */
    fun activate(): Boolean {
        if (stopped || running) return running
        running = true
        emit()
        return true
    }

    fun stop() {
        running = false
        stopped = true
        // LIVE: снимаем ВИСЯЧИЕ ВХОДЫ решётки (доктрина Ф2: TP позиций
        // не трогаем — это управление позицией, а не входы)
        if (config.liveMode) {
            legs.filter { it.status == Ihg2LegStatus.PLACED && it.orderId.isNotEmpty() }
                .forEach { pendingActions += Ihg2Action.CancelOid(it.orderId, "стоп бота") }
            legs.removeAll { it.status == Ihg2LegStatus.PLACED }
        }
        emit()
    }

    /** LIVE: менеджер забирает очередь действий после тика. */
    fun drainActions(): List<Ihg2Action> {
        if (pendingActions.isEmpty()) return emptyList()
        val out = pendingActions.toList(); pendingActions.clear(); return out
    }

    private fun closeLink(side: IhgLegSide): String =
        if (side == IhgLegSide.LONG) closeLinkL else closeLinkS

    private fun closeQty(side: IhgLegSide): Double =
        if (side == IhgLegSide.LONG) closeQtyL else closeQtyS

    private fun legacyInvalidationLink(side: IhgLegSide): String =
        if (side == IhgLegSide.LONG) invalidationLinkL else invalidationLinkS

    private fun hasPendingClose(side: IhgLegSide): Boolean =
        closeLink(side).isNotEmpty() || legacyInvalidationLink(side).isNotEmpty()

    private fun setPendingClose(side: IhgLegSide, linkId: String, qty: Double) {
        if (side == IhgLegSide.LONG) { closeLinkL = linkId; closeQtyL = qty }
        else { closeLinkS = linkId; closeQtyS = qty }
        if (linkId.endsWith("-I")) {
            if (side == IhgLegSide.LONG) invalidationLinkL = linkId else invalidationLinkS = linkId
        }
    }

    private fun clearPendingClose(side: IhgLegSide, linkId: String? = null) {
        val current = closeLink(side)
        val legacy = legacyInvalidationLink(side)
        if (linkId != null && linkId != current && linkId != legacy) return
        if (linkId == null || linkId == current) {
            if (side == IhgLegSide.LONG) { closeLinkL = ""; closeQtyL = 0.0 }
            else { closeLinkS = ""; closeQtyS = 0.0 }
        }
        if (linkId == null || linkId == legacy) {
            if (side == IhgLegSide.LONG) invalidationLinkL = "" else invalidationLinkS = ""
        }
    }

    private fun enqueueClose(side: IhgLegSide, qty: Double, linkId: String, why: String): Boolean {
        if (qty <= 0.0 || filled(side).isEmpty() || hasPendingClose(side)) return false
        setPendingClose(side, linkId, qty)
        pendingActions += Ihg2Action.CloseSideMarket(side, qty, linkId, why)
        return true
    }

    private fun settlePendingClose(side: IhgLegSide, linkId: String, filledQty: Double) {
        if (closeLink(side) != linkId) return
        val left = closeQty(side) - filledQty
        if (left <= 1e-12 || filled(side).isEmpty()) clearPendingClose(side, linkId)
        else if (side == IhgLegSide.LONG) closeQtyL = left else closeQtyS = left
    }

    /** Последний guard перед биржей: устаревшая ссылка и уже закрытый остаток
     *  не уходят в повторный market close; частичный TP уменьшает объём выхода. */
    fun pendingCloseQty(side: IhgLegSide, linkId: String, requestedQty: Double): Double {
        if (!config.liveMode || requestedQty <= 0.0 || closeLink(side) != linkId) return 0.0
        val actual = filled(side).sumOf { it.qty }
        if (actual <= 0.0) {
            clearPendingClose(side, linkId)
            emit()
            return 0.0
        }
        val unresolved = closeQty(side).let { if (it > 0.0) it else actual }
        return minOf(requestedQty, actual, unresolved).coerceAtLeast(0.0)
    }

    /** LIVE: подтверждение выставления ордера биржей (orderId по linkId). */
    fun onOrderAck(linkId: String, orderId: String) {
        legs.firstOrNull { it.linkId == linkId }?.let { it.orderId = orderId }
        when (linkId) {
            tpLinkL -> tpOrderIdL = orderId
            tpLinkS -> tpOrderIdS = orderId
        }
        emit()
    }

    /** LIVE: ордер отклонён биржей — нога/TP возвращаются в работу на тике. */
    fun onPlaceFailed(linkId: String, reason: String) {
        legs.firstOrNull { it.linkId == linkId && it.status == Ihg2LegStatus.PLACED }
            ?.let { legs.remove(it); log("⚠ ${config.symbol}: вход отклонён биржей ($reason) — уровень пересчитается") }
        if (linkId == tpLinkL) { tpLinkL = ""; tpOrderIdL = "" }
        if (linkId == tpLinkS) { tpLinkS = ""; tpOrderIdS = "" }
        // R319: отклонённый выстрел S7 не оставляет отложенного тейка
        if (linkId.endsWith("-7")) {
            if (linkId.startsWith("I2-L")) pendingS7TpL = 0.0 else pendingS7TpS = 0.0
        }
        for (side in IhgLegSide.entries) {
            if (closeLink(side) == linkId || legacyInvalidationLink(side) == linkId)
                clearPendingClose(side, linkId)
        }
        emit()
    }

    /** Сетевой/неизвестный исход — НЕ отказ. Намерение и PLACED-нога остаются:
     *  executions/open orders после рестарта обязаны разрешить его без повторной отправки. */
    fun onPlaceUnknown(linkId: String, reason: String) {
        if (!linkId.endsWith("-7")) { onPlaceFailed(linkId, reason); return }
        val msg = "⚠ ${config.symbol}: исход S7 неизвестен — повторный ордер заблокирован до сверки"
        log(msg); onEvent(msg); emit()
    }

    /**
     * LIVE: исполнение ордера по orderLinkId (дедуп по execId).
     *  I2-{L|S}{id}-E — вход ноги; I2-{L|S}-P{seq} — единый TP стороны;
     *  I2-{L|S}-X{seq} — рыночное закрытие стороны (парный развод учитывается
     *  по факту цены и комиссии).
     */
    fun onLiveFill(linkId: String, price: Double, qty: Double, fee: Double,
                   nowMs: Long, execId: String) {
        if (price <= 0 || qty <= 0) return
        if (execId.isNotEmpty() && !seenExecIds.add(execId)) return
        while (seenExecIds.size > 500) seenExecIds.remove(seenExecIds.first())
        when {
            linkId.endsWith("-E") -> {
                val leg = legs.firstOrNull { it.linkId == linkId } ?: return
                if (leg.status == Ihg2LegStatus.FILLED) return
                leg.status = Ihg2LegStatus.FILLED
                leg.fillPrice = price; leg.qty = qty; leg.filledMs = nowMs
                leg.feesEntry = fee; leg.execId = execId
                openCycleIfNeeded(leg.side, nowMs)
                leg.cycleId = if (leg.side == IhgLegSide.LONG) cycleIdL else cycleIdS
                if (leg.side == IhgLegSide.LONG) cFeesL += fee else cFeesS += fee
                retargetTp(leg.side)
                // R312-Г: вход ноги в LIVE — тоже строка журнала (канал значимых)
                onEvent("🦵 ${config.symbol}: нога " +
                    "${if (leg.side == IhgLegSide.LONG) "ЛОНГ" else "ШОРТ"} по ${fmtP(price)} · " +
                    "корзина ${filled(leg.side).size} ног · LIVE")
            }
            linkId.endsWith("-7") -> {
                // R319: выстрел/добор S7 исполнен биржей — учёт как у дозы,
                // но без счётчиков доз и без переноса якоря (решётка под щитом)
                val leg = legs.firstOrNull { it.linkId == linkId } ?: return
                // Cumulative partial fills: ACK и первый fill не завершают учёт.
                // VWAP/qty/fees накапливаются по новым execId до полного объёма intent.
                val oldQty = if (leg.status == Ihg2LegStatus.FILLED) leg.qty else 0.0
                val oldNotional = if (oldQty > 0.0) oldQty * leg.fillPrice else 0.0
                val newQty = oldQty + qty
                leg.status = Ihg2LegStatus.FILLED
                leg.fillPrice = (oldNotional + qty * price) / newQty
                leg.qty = newQty; leg.filledMs = nowMs
                leg.feesEntry += fee; leg.execId = execId
                openCycleIfNeeded(leg.side, nowMs)
                leg.cycleId = if (leg.side == IhgLegSide.LONG) cycleIdL else cycleIdS
                if (leg.side == IhgLegSide.LONG) cFeesL += fee else cFeesS += fee
                val pendingTp = if (leg.side == IhgLegSide.LONG) pendingS7TpL else pendingS7TpS
                if (pendingTp > 0) {
                    if (leg.side == IhgLegSide.LONG) { manualTpL = pendingTp; pendingS7TpL = 0.0 }
                    else { manualTpS = pendingTp; pendingS7TpS = 0.0 }
                }
                retargetTp(leg.side)   // сработает ручной тейк выстрела, если задан
                val m7 = "🐘 ${config.symbol}: выстрел S7 исполнен — " +
                    "${if (leg.side == IhgLegSide.LONG) "ЛОНГ" else "ШОРТ"} +${fmtQ(qty)} по ${fmtP(price)} · " +
                    "всего ${fmtQ(leg.qty)} VWAP ${fmtP(leg.fillPrice)} (LIVE)"
                log(m7); onEvent(m7)
            }
            linkId.endsWith("-D") -> {
                // R310-Г: рыночная доза усреднения исполнена биржей
                val leg = legs.firstOrNull { it.linkId == linkId } ?: return
                if (leg.status == Ihg2LegStatus.FILLED) return
                leg.status = Ihg2LegStatus.FILLED
                leg.fillPrice = price; leg.qty = qty; leg.filledMs = nowMs
                leg.feesEntry = fee; leg.execId = execId
                openCycleIfNeeded(leg.side, nowMs)
                leg.cycleId = if (leg.side == IhgLegSide.LONG) cycleIdL else cycleIdS
                if (leg.side == IhgLegSide.LONG) { cFeesL += fee; dosesL++; anchorL = price }
                else { cFeesS += fee; dosesS++; anchorS = price }
                retargetTp(leg.side)
                log("💉 ${config.symbol}: доза ${if (leg.side == IhgLegSide.LONG) "ЛОНГ" else "ШОРТ"} " +
                    "${fmtQ(qty)} по ${fmtP(price)} (LIVE)")
            }
            linkId.endsWith("-R") -> {
                val side = if (linkId.startsWith("I2-L")) IhgLegSide.LONG else IhgLegSide.SHORT
                reduceBasketByQty(side, qty, price, feeRateOf(fee, qty, price), nowMs,
                    "REDUCE (LIVE)")
                settlePendingClose(side, linkId, qty)
            }
            linkId.endsWith("-A") -> {
                val side = if (linkId.startsWith("I2-L")) IhgLegSide.LONG else IhgLegSide.SHORT
                val before = realizedPnl
                reduceBasketByQty(side, qty, price, feeRateOf(fee, qty, price), nowMs,
                    "амортизация (LIVE)")
                val dn = realizedPnl - before
                if (side == IhgLegSide.LONG) amortUsdtL += dn else amortUsdtS += dn
                settlePendingClose(side, linkId, qty)
            }
            linkId.endsWith("-I") -> {
                val side = if (linkId.startsWith("I2-L")) IhgLegSide.LONG else IhgLegSide.SHORT
                reduceBasketByQty(side, qty, price, feeRateOf(fee, qty, price), nowMs,
                    "инвалидация решения мозга (LIVE)")
                settlePendingClose(side, linkId, qty)
            }
            linkId.contains("-P") -> {
                val side = if (linkId.startsWith("I2-L")) IhgLegSide.LONG else IhgLegSide.SHORT
                val total = filled(side).sumOf { it.qty }
                // R317-Б: частичный филл TP — честная pro-rata реализация
                // среза, корзина ЖИВЁТ (раньше любой филл -P закрывал корзину
                // целиком: ордер со старым объёмом после дозы закрывался
                // частично, а ядро списывало всё — рассинхрон с биржей)
                if (total <= 0.0 || qty >= total * 0.999) {
                    if (side == IhgLegSide.LONG) { tpLinkL = ""; tpOrderIdL = "" }
                    else { tpLinkS = ""; tpOrderIdS = "" }
                    tpPlacedPrices.remove(linkId); tpPlacedQty.remove(linkId)
                    closeBasketAt(side, price, feeRateOf(fee, qty, price), nowMs, "TP (LIVE)")
                } else {
                    // если ордер исчерпан целиком (филл = его полный объём),
                    // снимаем ссылки — maintainTpsLive выставит свежий под
                    // остаток; если ордер жив с остатком — реквот по объёму
                    val placedQ = tpPlacedQty[linkId] ?: 0.0
                    if (placedQ > 0 && qty >= placedQ * 0.999) {
                        if (side == IhgLegSide.LONG) { tpLinkL = ""; tpOrderIdL = "" }
                        else { tpLinkS = ""; tpOrderIdS = "" }
                        tpPlacedPrices.remove(linkId); tpPlacedQty.remove(linkId)
                    }
                    reduceBasketByQty(side, qty, price, feeRateOf(fee, qty, price),
                        nowMs, "частичный TP (LIVE)")
                }
            }
            linkId.contains("-X") -> {
                // Частичный market fill срезает только исполненный объём; поздний
                // дубль по пустой корзине не создаёт вторую реализацию PnL.
                val side = if (linkId.startsWith("I2-L")) IhgLegSide.LONG else IhgLegSide.SHORT
                reduceBasketByQty(side, qty, price, feeRateOf(fee, qty, price), nowMs,
                    "рыночный выход (LIVE)")
                settlePendingClose(side, linkId, qty)
            }
        }
        emit()
    }

    /** LIVE: адопция позиции с биржи при старте/сверке — синтез FILLED-ноги
     *  по факту агрегата стороны (честная средняя биржи, нулевые издержки прошлого). */
    fun adoptLivePosition(side: IhgLegSide, qty: Double, avgPrice: Double, nowMs: Long): Boolean {
        if (!config.liveMode || qty <= 0 || avgPrice <= 0) return false
        if (filled(side).isNotEmpty()) return false   // корзина жива — нечего адoptить
        val leg = Ihg2Leg(id = ++seq, side = side, status = Ihg2LegStatus.FILLED,
            limitPrice = avgPrice, qty = qty, fillPrice = avgPrice,
            placedMs = nowMs, filledMs = nowMs, adopted = true)
        legs.add(leg)
        openCycleIfNeeded(side, nowMs)
        leg.cycleId = if (side == IhgLegSide.LONG) cycleIdL else cycleIdS
        retargetTp(side)
        log("🧬 ${config.symbol}: адопция позиции с биржи — ${if (side == IhgLegSide.LONG) "ЛОНГ" else "ШОРТ"} " +
            "${fmtQ(qty)} по ${fmtP(avgPrice)} — доводится до единого TP (R301)")
        onEvent("🧬 ${config.symbol}: позиция ${if (side == IhgLegSide.LONG) "ЛОНГ" else "ШОРТ"} " +
            "адoptирована с биржи (${fmtQ(qty)} по ${fmtP(avgPrice)})")
        emit()
        return true
    }

    // ── нейросеть: применение команд сквозь клампы ──

    fun applyBrain(cmds: List<Ihg2Cmd>, nowMs: Long) {
        for (c in cmds) when (c) {
            is Ihg2Cmd.SetStepMul -> {
                val v = c.mul.coerceIn(IhgDoctrine.BRAIN_STEP_MUL_MIN, IhgDoctrine.BRAIN_STEP_MUL_MAX)
                if (v != brainStepMul) { brainStepMul = v; brainActs++; brainSay(c.why) }
            }
            is Ihg2Cmd.SetTpMul -> {
                // экономический пол неприкосновенен: множитель никогда ниже 1.0
                val v = c.mul.coerceIn(IhgDoctrine.BRAIN_TP_MUL_MIN, IhgDoctrine.BRAIN_TP_MUL_MAX)
                if (v != brainTpMul) {
                    brainTpMul = v; brainActs++; brainSay(c.why)
                    retargetTp(IhgLegSide.LONG); retargetTp(IhgLegSide.SHORT)
                }
            }
            is Ihg2Cmd.SetLegMul -> {
                val v = c.mul.coerceIn(IhgDoctrine.BRAIN_LEG_MUL_MIN, IhgDoctrine.BRAIN_LEG_MUL_MAX)
                if (c.side == null || c.side == IhgLegSide.LONG)
                    if (v != brainLegMulL) { brainLegMulL = v; brainActs++; brainSay(c.why) }
                if (c.side == null || c.side == IhgLegSide.SHORT)
                    if (v != brainLegMulS) { brainLegMulS = v; brainActs++; brainSay(c.why) }
            }
            is Ihg2Cmd.Reanchor -> {
                // раздвижка: переякорить ТОЛЬКО пустые стороны (корзины не трогаем)
                var moved = false
                if (filled(IhgLegSide.LONG).isEmpty() && lastPrice > 0) { anchorL = lastPrice; moved = true }
                if (filled(IhgLegSide.SHORT).isEmpty() && lastPrice > 0) { anchorS = lastPrice; moved = true }
                if (moved) { brainActs++; brainSay(c.why) }
            }
            is Ihg2Cmd.PauseSide -> {
                // R315-А: пауза = аренда до nowMs + PAUSE_LEASE_MS. Переходы —
                // события журнала (раньше причины тонули во внутреннем кольце);
                // renew=true — молчаливое продление без событий и счётчиков.
                if (c.side == IhgLegSide.LONG) {
                    if (c.paused) {
                        brainPauseLUntilMs = nowMs + PAUSE_LEASE_MS
                        if (!brainPausedL) {
                            brainPausedL = true; brainActs++; brainSay(c.why)
                            onEvent("⏸ ${config.symbol}: ЛОНГ на паузе — ${c.why}")
                            cancelPlacedSide(IhgLegSide.LONG, "пауза нейросети")
                        }
                    } else {
                        brainPauseLUntilMs = 0L
                        if (brainPausedL) {
                            brainPausedL = false; brainActs++; brainSay(c.why)
                            onEvent("▶ ${config.symbol}: ЛОНГ снят с паузы — ${c.why}")
                        }
                    }
                }
                if (c.side == IhgLegSide.SHORT) {
                    if (c.paused) {
                        brainPauseSUntilMs = nowMs + PAUSE_LEASE_MS
                        if (!brainPausedS) {
                            brainPausedS = true; brainActs++; brainSay(c.why)
                            onEvent("⏸ ${config.symbol}: ШОРТ на паузе — ${c.why}")
                            cancelPlacedSide(IhgLegSide.SHORT, "пауза нейросети")
                        }
                    } else {
                        brainPauseSUntilMs = 0L
                        if (brainPausedS) {
                            brainPausedS = false; brainActs++; brainSay(c.why)
                            onEvent("▶ ${config.symbol}: ШОРТ снят с паузы — ${c.why}")
                        }
                    }
                }
            }
            is Ihg2Cmd.ApplyDose -> Unit   // R340: автономные дозы упразднены, команда не исполняется
            is Ihg2Cmd.SetRegime -> applyRegime(c.regime, c.why, nowMs)
            is Ihg2Cmd.Reduce ->
                applyReduce(c.side, c.fraction, lastPrice, nowMs, c.why)
            is Ihg2Cmd.Amortize ->
                amortizeFossil(c.side, lastPrice, nowMs, c.why)
            is Ihg2Cmd.SetExitMode -> {
                // R316-А: режим ВЫХОДА — тейк зависшей стороны сжимается к
                // экономическому полу. Переход — событие журнала; снимает
                // режим только закрытие корзины (closeBasketAt), терминальный
                val cur = if (c.side == IhgLegSide.LONG) exitModeL else exitModeS
                if (c.on != cur) {
                    if (c.side == IhgLegSide.LONG) exitModeL = c.on else exitModeS = c.on
                    brainActs++; brainSay(c.why)
                    if (c.on) onEvent("🏳 ${config.symbol}: ${if (c.side == IhgLegSide.LONG) "ЛОНГ" else "ШОРТ"} — режим ВЫХОДА: ${c.why}")
                    else onEvent("🏁 ${config.symbol}: ${if (c.side == IhgLegSide.LONG) "ЛОНГ" else "ШОРТ"} — режим ВЫХОДА снят: ${c.why}")
                    retargetTp(c.side)   // тейк немедленно пересчитывается
                }
            }
            is Ihg2Cmd.SetCampaignPlan -> applyCampaignPlan(c, nowMs)
            is Ihg2Cmd.SetLadder -> {
                // Пустой список — WAIT/REJECTED. Голая цена больше не является ордером.
                val clean = c.decisions.filter { d ->
                    d.side == c.side && d.status == Ihg2EntryStatus.APPROVED &&
                        d.decisionId.isNotBlank() && d.limitPrice.isFinite() && d.limitPrice > 0 &&
                        d.riskQty.isFinite() && d.riskQty > 0 && d.expectedValueNet.isFinite() &&
                        (d.expectedValueNet > 0.0 || d.exploration && !config.liveMode) &&
                        d.expiresAtMs > nowMs
                }.distinctBy { it.decisionId }.take(1)
                val cur = if (c.side == IhgLegSide.LONG) brainDecisionsL else brainDecisionsS
                val oldWhy = if (c.side == IhgLegSide.LONG) brainEntryWhyL else brainEntryWhyS
                if (clean != cur) {
                    if (c.side == IhgLegSide.LONG) brainDecisionsL = clean else brainDecisionsS = clean
                    brainActs++; brainSay(c.why)
                } else if (c.why != oldWhy) {
                    // R342: даже неизменный WAIT обязан один раз назвать точный барьер.
                    brainSay(c.why)
                }
                if (c.side == IhgLegSide.LONG) brainEntryWhyL = c.why else brainEntryWhyS = c.why
                if (c.side == IhgLegSide.LONG) brainDecisionsMsL = nowMs else brainDecisionsMsS = nowMs
            }
        }
        emit()
    }

    /** Единственный входной контур многоуровневой кампании. FILLED-паспорта
     *  сохраняются из прежней ревизии; небезопасный requote остатка отзывается. */
    private fun applyCampaignPlan(c: Ihg2Cmd.SetCampaignPlan, nowMs: Long) {
        campaignPlanVer++   // R370 П6а: вердикт ядра виден мозгу следующим тактом
        campaignPhase = c.phase
        campaignNextAction = c.nextAction
        val source = c.plan
        if (source == null) {
            activeCampaignPlan = null
            brainDecisionsL = emptyList(); brainDecisionsS = emptyList()
            brainDecisionsMsL = nowMs; brainDecisionsMsS = nowMs
            brainEntryWhyL = c.why; brainEntryWhyS = c.why
            brainActs++; brainSay(c.why)
            return
        }
        val previous = activeCampaignPlan
        val merged = mutableListOf<Ihg2EntryDecision>()
        val rejectedRequotes = mutableListOf<IhgLegSide>()
        for (side in IhgLegSide.entries) {
            val freshSide = source.decisions.filter { it.side == side }
            val filledSide = legs.filter {
                it.side == side && it.status == Ihg2LegStatus.FILLED && it.decisionId.isNotBlank()
            }
            if (filledSide.isEmpty()) {
                merged += freshSide
                continue
            }
            val previousSide = previous?.decisions?.filter { it.side == side }.orEmpty()
            val filledPassports = filledSide.mapNotNull { leg ->
                previousSide.firstOrNull { it.decisionId == leg.decisionId }
                    ?: freshSide.firstOrNull { it.decisionId == leg.decisionId }
            }.distinctBy { it.decisionId }
            // Неполный lineage живой корзины не разрешает новый averaging,
            // но не отзывает допуск противоположной стороны.
            if (filledPassports.size != filledSide.map { it.decisionId }.distinct().size) {
                rejectedRequotes += side
                merged += filledPassports
                continue
            }
            val anchor = filledPassports.first()
            // R372 Д4: единая НОВАЯ цель стороны в ревизии — приказ мозга по
            // выходу, а не расширение риска (убыток ограничен invalidation,
            // который по-прежнему проверяется против якоря). Если все свежие
            // уровни стороны несут одну цель, план принимает её для корзины:
            // FILLED-паспорт ноги неизменяем, но ЗАПИСЬ ПЛАНА о заполненном
            // уровне получает новую цель — retargetTp читает её (planShared).
            val freshTargets = freshSide.map { it.target }.distinct()
            val adoptTarget = freshSide.isNotEmpty() && freshTargets.size == 1 &&
                freshTargets[0] > 0.0
            val effectiveTarget = if (adoptTarget) freshTargets[0] else anchor.target
            val unfilled = freshSide.filter { fresh ->
                filledSide.none { it.decisionId == fresh.decisionId } &&
                    if (side == IhgLegSide.LONG)
                        fresh.invalidation >= anchor.invalidation - 1e-9
                    else fresh.invalidation <= anchor.invalidation + 1e-9
            }.filter { fresh ->
                kotlin.math.abs(fresh.target - effectiveTarget) <=
                    maxOf(1e-9, effectiveTarget * 1e-8)
            }
            // Requote разрешён только как единая корзина остатка. Даже после
            // TCN каждый новый уровень ограничен прежним одобренным количеством,
            // номиналом и убытком. Если прежний остаток уже был снят, эталоном
            // служат FILLED-паспорта, а не нулевой риск: поздний безопасный
            // пересчёт остаётся возможным без расширения кампании.
            val expected = freshSide.count { fresh -> filledSide.none { it.decisionId == fresh.decisionId } }
            val previousRemainder = previousSide.filter { old ->
                filledSide.none { it.decisionId == old.decisionId }
            }
            val riskReference = previousRemainder.ifEmpty { filledPassports }
            fun lossOf(d: Ihg2EntryDecision): Double {
                val dir = if (side == IhgLegSide.LONG) 1.0 else -1.0
                return (dir * (d.limitPrice - d.invalidation) * d.riskQty).coerceAtLeast(0.0) +
                    d.estimatedCosts.coerceAtLeast(0.0)
            }
            fun expanded(value: Double, cap: Double) =
                value > cap + maxOf(1e-9, kotlin.math.abs(cap) * 1e-8)
            val riskExpanded = unfilled.isNotEmpty() && (riskReference.isEmpty() || unfilled.any { fresh ->
                expanded(fresh.riskQty, riskReference.minOf { it.riskQty }) ||
                    expanded(fresh.riskQty * fresh.limitPrice,
                        riskReference.minOf { it.riskQty * it.limitPrice }) ||
                    expanded(lossOf(fresh), riskReference.minOf { lossOf(it) })
            })
            if (unfilled.size == expected && !riskExpanded) {
                merged += if (adoptTarget) filledPassports.map {
                    it.copy(target = effectiveTarget)
                } else filledPassports
                merged += unfilled
            } else {
                rejectedRequotes += side
                merged += if (previousSide.isNotEmpty()) previousSide else filledPassports
            }
        }
        val clean = merged.filter { d ->
            d.status == Ihg2EntryStatus.APPROVED && d.decisionId.isNotBlank() &&
                d.limitPrice.isFinite() && d.limitPrice > 0.0 &&
                d.riskQty.isFinite() && d.riskQty > 0.0 && d.expectedValueNet.isFinite() &&
                (d.expectedValueNet > 0.0 || d.exploration && !config.liveMode)
        }.distinctBy { it.decisionId }
        val sanitized = Ihg2CampaignPlanner.build(config, _state.value, nowMs,
            source.marketRevision, source, clean, source.primary, c.why)
        val eq = netEquityNow().coerceAtLeast(0.0)
        val riskValid = sanitized != null && eq > 0.0 &&
            sanitized.maxMarginUsdt.isFinite() && sanitized.maxMarginUsdt > 0.0 &&
            sanitized.maxLossUsdt.isFinite() && sanitized.maxLossUsdt >= 0.0 &&
            sanitized.stressLossUsdt.isFinite() &&
            sanitized.stressLossUsdt <= eq * IhgDoctrine.CAMPAIGN_STRESS_LOSS_LIMIT_PCT / 100.0 + 1e-8
        activeCampaignPlan = if (riskValid) sanitized else null
        brainDecisionsL = if (riskValid) sanitized!!.decisions.filter { it.side == IhgLegSide.LONG } else emptyList()
        brainDecisionsS = if (riskValid) sanitized!!.decisions.filter { it.side == IhgLegSide.SHORT } else emptyList()
        brainDecisionsMsL = nowMs; brainDecisionsMsS = nowMs
        brainEntryWhyL = c.why; brainEntryWhyS = c.why
        if (!riskValid) {
            campaignPhase = Ihg2CampaignPhase.PROTECT
            campaignNextAction = "план отклонён независимым пределом маржи/убытка; жду пересчёта мозга"
            // R370 П6в: оператор видит, КАКОЙ предел отрезал план, а не голое WAIT.
            val gateWhy = when {
                sanitized == null ->
                    "риск кампании: план пуст после независимой фильтрации APPROVED/EV"
                eq <= 0.0 ->
                    "риск кампании: эквити недоступно — план отклонён"
                !sanitized.maxMarginUsdt.isFinite() || sanitized.maxMarginUsdt <= 0.0 ->
                    "риск кампании: маржа плана не положительна — план отклонён"
                !sanitized.maxLossUsdt.isFinite() || sanitized.maxLossUsdt < 0.0 ||
                    !sanitized.stressLossUsdt.isFinite() ->
                    "риск кампании: убыток плана не вычислим — план отклонён"
                else -> "риск кампании: стресс-убыток ${"%.2f".format(sanitized.stressLossUsdt)} " +
                    "> лимит ${"%.2f".format(eq * IhgDoctrine.CAMPAIGN_STRESS_LOSS_LIMIT_PCT / 100.0)} " +
                    "(${IhgDoctrine.CAMPAIGN_STRESS_LOSS_LIMIT_PCT}% эквити ${"%.2f".format(eq)}) — план отклонён"
            }
            brainEntryWhyL = gateWhy; brainEntryWhyS = gateWhy
        } else if (legs.any { it.status == Ihg2LegStatus.FILLED }) {
            campaignPhase = Ihg2CampaignPhase.MANAGE
        }
        if (riskValid && rejectedRequotes.isNotEmpty()) {
            campaignNextAction = "небезопасный requote/lineage отклонён (${rejectedRequotes.joinToString { it.name }}); риск не расширяю"
        }
        brainActs++
        brainSay(if (!riskValid) "риск кампании: план отклонён"
            else if (rejectedRequotes.isNotEmpty()) campaignNextAction else c.why)
        // R372 Д4: принятый план — приказ для TP тоже. Раньше retargetTp
        // вызывался только на филле/смене tpMul/exit-mode: корзина жила со
        // СТАРОЙ целью при новом плане. Паспорт ноги неизменяем, но retargetTp
        // теперь читает basket-target из ЖИВОГО плана (приоритет над целью
        // паспорта) — TP корзины следует за каждой новой ревизией.
        if (riskValid) {
            retargetTp(IhgLegSide.LONG)
            retargetTp(IhgLegSide.SHORT)
        }
    }

    fun setBrainNote(note: String) { brainNote = note; emit() }

    /**
     * R319 «СЛОН»: ручной тейк стороны от пользователя (S7). Приоритет над
     * авторесчётом retargetTp в обе стороны (выше и ниже средней — осознанный
     * убыток принимается человеком). price ≤ 0 — снятие ручной цели, возврат
     * к авторежиму. LIVE: реквот ордера сделает maintainTpsLive ближайшим
     * тиком по дрейфу цели (R317-Б), отдельного канала ордеров нет.
     */
    fun setManualTp(side: IhgLegSide, price: Double, why: String) {
        if (stopped) return
        if (side == IhgLegSide.LONG) manualTpL = price else manualTpS = price
        retargetTp(side)
        val sideTxt = if (side == IhgLegSide.LONG) "ЛОНГ" else "ШОРТ"
        val msg = if (price > 0)
            "🐘 ${config.symbol}: ручной тейк $sideTxt → ${fmtP(price)} — $why"
        else "🐘 ${config.symbol}: ручной тейк $sideTxt снят, авторесчёт — $why"
        log(msg); onEvent(msg)
        emit()
    }

    /**
     * R319 «СЛОН»: щит S7 — монета под рукой пользователя. Новые входы обеих
     * сторон и автономные парные разводы блокируются; управление тейками
     * живых корзин продолжается (зависшая сторона не остаётся без цели).
     * Другие боты не затрагиваются никак — щит локален для этого ядра.
     */
    fun setS7Shield(on: Boolean, why: String) {
        if (on == s7Shield || stopped) return
        s7Shield = on
        if (on) {
            cancelPlacedSide(IhgLegSide.LONG, "щит S7")
            cancelPlacedSide(IhgLegSide.SHORT, "щит S7")
        }
        val msg = if (on)
            "🐘 ${config.symbol}: щит S7 поднят — новые входы и авто-разводы на паузе ($why)"
        else "🐘 ${config.symbol}: щит S7 снят — штатный режим ($why)"
        log(msg); onEvent(msg)
        emit()
    }

    /**
     * R319 «СЛОН»: выстрел/добор S7 — ТОЛЬКО по кнопке пользователя (менеджер
     * зовёт после диалога подтверждения). От дозы мозга отличается корнем:
     * нет кулдауна 30 минут и счётчиков доз (судья — человек), своя метка
     * linkId (-7) и префикс журнала 🐘. LIVE — рыночный вход через менеджер,
     * филл вернётся в onLiveFill; СИМ — честное исполнение по цене тика.
     * R367: recovery-канал намерений упразднён — выстрел строго ручной.
     */
    fun applyS7Shot(side: IhgLegSide, qty: Double, price: Double, nowMs: Long,
                    note: String, tpAfterFill: Double = 0.0): Boolean {
        if (qty <= 0 || price <= 0 || stopped) return false
        if (filled(side).isEmpty()) return false   // выстрел — в живую зависшую корзину
        // Серия ручных выстрелов разрешена: предыдущий ручной SIM-филл синхронен,
        // а в LIVE намерение снимается филлом/отказом биржи.
        if (legs.any { it.status == Ihg2LegStatus.PLACED && it.linkId.endsWith("-7") }) return false
        val legId = ++seq
        val linkId = "I2-${if (side == IhgLegSide.LONG) "L" else "S"}$legId-7"
        if (config.liveMode) {
            legs += Ihg2Leg(id = legId, side = side, limitPrice = price, qty = qty,
                status = Ihg2LegStatus.PLACED, placedMs = nowMs, linkId = linkId)
            // тейк вступит в силу по факту филла (onLiveFill "-7"), не раньше
            if (tpAfterFill > 0) {
                if (side == IhgLegSide.LONG) pendingS7TpL = tpAfterFill
                else pendingS7TpS = tpAfterFill
            }
            pendingActions += Ihg2Action.MarketEntry(side, qty, linkId, note)
        } else {
            // R368: ручной рыночный вход — тейкер с проскальзыванием (вход ЛОНГА
            // = buy-тейкер, проскальзывание против стороны входа)
            val fillPx = SimFillModel.takerFill(side == IhgLegSide.LONG, price).price
            val simFee = qty * fillPx * IhgDoctrine.TAKER_FEE
            legs += Ihg2Leg(id = legId, side = side, limitPrice = price, qty = qty,
                status = Ihg2LegStatus.FILLED, fillPrice = fillPx, placedMs = nowMs,
                filledMs = nowMs, feesEntry = simFee, linkId = linkId)
            openCycleIfNeeded(side, nowMs)
            if (side == IhgLegSide.LONG) cFeesL += simFee else cFeesS += simFee
            // СИМ: филл синхронный — тейк безубытка применяется немедленно
            if (tpAfterFill > 0) {
                if (side == IhgLegSide.LONG) manualTpL = tpAfterFill
                else manualTpS = tpAfterFill
            }
            retargetTp(side)
        }
        val msg = "🐘 ${config.symbol}: $note"
        log(msg); onEvent(msg)
        emit()
        return true
    }

    /** Перебанковать достигнутую нетто-прибыль: дневной якорь не сбрасывается. */
    fun resetNetEquityAnchor() {
        netEquityAnchor = netEquityNow()
        netEquityPeak = maxOf(netEquityPeak, netEquityAnchor)
        emit()
    }

    fun exportState(): Ihg2State = _state.value

    fun restoreState(s: Ihg2State): Boolean {
        if (s.id != config.id) return false
        legs.clear(); legs.addAll(s.legs.map { it.copy() })
        // running из снимка НЕ поднимается: оживление — только activate()
        // после полной сборки (R305); флаг "run" в снимке — маркер осознанной
        // остановки для автозапуска, а не команда ядру
        realizedPnl = s.realizedPnl; fundingPaid = s.fundingPaid
        mirrorEquity = s.mirrorEquity; mirrorAvailable = s.mirrorAvailable
        lastPrice = s.lastPrice
        adx = s.adx; atrPct = s.atrPct; trendDir = s.trendDir
        regime = runCatching { Ihg2Regime.valueOf(s.regime) }.getOrDefault(Ihg2Regime.UNCERTAIN)
        trendBrakeOn = s.trendBrakeOn
        trendBrakeSide = runCatching { IhgLegSide.valueOf(s.trendBrakeSide) }.getOrNull()
        trendPulls = s.trendPulls
        dosesL = s.dosesL; dosesS = s.dosesS   // R310-Г: бюджет доз переживает рестарт
        lastDoseMsL = s.lastDoseMsL; lastDoseMsS = s.lastDoseMsS   // R312-Д: и кулдаун
        structConf = s.structConf   // R313: согласованность структуры и окна разворота
        revLLevel = s.revLLevel; revLUntilMs = s.revLUntilMs
        revSLevel = s.revSLevel; revSUntilMs = s.revSUntilMs
        structMarks.clear(); s.structMarks.forEach { structMarks.addLast(it) }
        // R314: бакеты исходов, досье в полёте и метка аудита переживают рестарт
        outcomes.loadStats(s.outStats); outcomes.loadPending(s.outPending)
        outLastAuditMs = s.outLastAuditMs
        fundingRate8h = s.fundingRate8h; nextFundingMs = s.nextFundingMs
        anchorL = s.anchorL; anchorS = s.anchorS; tpL = s.tpL; tpS = s.tpS
        tpLinkL = s.tpLinkL; tpLinkS = s.tpLinkS
        tpOrderIdL = s.tpOrderIdL; tpOrderIdS = s.tpOrderIdS
        cycleIdL = s.cycleIdL; cycleIdS = s.cycleIdS
        cOpenMsL = s.cOpenMsL; cOpenMsS = s.cOpenMsS
        cFeesL = s.cFeesL; cFeesS = s.cFeesS
        cFundingL = s.cFundingL; cFundingS = s.cFundingS
        cMaxMinusL = s.cMaxMinusL; cMaxMinusS = s.cMaxMinusS
        cyclesClosedL = s.cyclesClosedL; cyclesClosedS = s.cyclesClosedS
        cyclesWonL = s.cyclesWonL; cyclesWonS = s.cyclesWonS
        dayKeyUtc = s.dayKeyUtc; dayPnl = s.dayPnl; dayDeals = s.dayDeals; dayWins = s.dayWins
        cyclesNetL = s.cyclesNetL; cyclesNetS = s.cyclesNetS
        cycles.clear(); cycles.addAll(s.cycles)
        lastFundingWindowTs = s.lastFundingWindowTs
        feesPaidTotal = s.feesPaidTotal
        brainStepMul = s.brainStepMul; brainTpMul = s.brainTpMul
        brainLegMulL = s.brainLegMulL; brainLegMulS = s.brainLegMulS
        brainPausedL = s.brainPausedL; brainPausedS = s.brainPausedS
        // R315-А: аренды из снимка; ЛЕГАСИ-миграция — защёлкнутая пауза без
        // аренды (снимки ≤7.12.83, жертва старой защёлки радара) получает
        // один lease от стены и самоисцеляется за 10 минут тиков
        val wallNow = System.currentTimeMillis()
        brainPauseLUntilMs = if (s.brainPauseLUntilMs > 0) s.brainPauseLUntilMs
            else if (s.brainPausedL) wallNow + PAUSE_LEASE_MS else 0L
        brainPauseSUntilMs = if (s.brainPauseSUntilMs > 0) s.brainPauseSUntilMs
            else if (s.brainPausedS) wallNow + PAUSE_LEASE_MS else 0L
        brainActs = s.brainActs
        brainEntryWhyL = s.brainEntryWhyL; brainEntryWhyS = s.brainEntryWhyS
        // R316: режим ВЫХОДА, HTF-направление и счёт REDUCE переживают рестарт;
        // легаси-снимки (≤7.12.84) не несут полей — дефолты false/0, и мозг
        // включит режим выхода на зависших сторонах ближайшим тактом
        exitModeL = s.exitModeL; exitModeS = s.exitModeS
        htfDir = s.htfDir
        // R317-А: купол переживает рестарт до первого такта менеджера (5 с),
        // дальше пересчитывается чистой функцией — протухнуть не успевает
        domeLevel = s.domeLevel; domeDir = s.domeDir
        // R319: ручной контур S7 переживает рестарт (тейк и щит — собственность
        // пользователя, не такта)
        manualTpL = s.manualTpL; manualTpS = s.manualTpS
        s7Shield = s.s7Shield
        lastReduceMsL = s.lastReduceMsL; lastReduceMsS = s.lastReduceMsS
        reduceCountL = s.reduceCountL; reduceCountS = s.reduceCountS
        atrDayFrac = s.atrDayFrac
        fossilL = s.fossilL; fossilS = s.fossilS
        amortCountL = s.amortCountL; amortCountS = s.amortCountS
        amortUsdtL = s.amortUsdtL; amortUsdtS = s.amortUsdtS
        fossilsBornL = s.fossilsBornL; fossilsBornS = s.fossilsBornS
        reentryBlockUntilL = s.reentryBlockUntilL; reentryBlockUntilS = s.reentryBlockUntilS
        reentryBlockDirL = s.reentryBlockDirL; reentryBlockDirS = s.reentryBlockDirS
        dayEquityAnchor = s.dayEquityAnchor
        dayAnchorBase = s.dayAnchorBase
        netEquityAnchor = s.netEquityAnchor; netEquityPeak = s.netEquityPeak
        invalidationLinkL = s.invalidationLinkL; invalidationLinkS = s.invalidationLinkS
        closeLinkL = s.closeLinkL.ifEmpty { s.invalidationLinkL }
        closeLinkS = s.closeLinkS.ifEmpty { s.invalidationLinkS }
        closeQtyL = if (s.closeQtyL > 0.0) s.closeQtyL
            else if (closeLinkL.isNotEmpty()) filled(IhgLegSide.LONG).sumOf { it.qty } else 0.0
        closeQtyS = if (s.closeQtyS > 0.0) s.closeQtyS
            else if (closeLinkS.isNotEmpty()) filled(IhgLegSide.SHORT).sumOf { it.qty } else 0.0
        seq = s.seq; startMs = s.startMs
        campaignId = s.campaignId; campaignSeq = s.campaignSeq
        campaignStartMs = s.campaignStartMs; campaignRealized0 = s.campaignRealized0
        lastCampaignNet = s.lastCampaignNet; cycleRecordSeq = s.cycleRecordSeq
        lastPriceMs = s.lastPriceMs
        activeCampaignPlan = s.campaign.activePlan
        campaignPhase = s.campaign.phase
        campaignNextAction = s.campaign.nextAction
        campaignPlanVer = s.campaign.planVer   // R370 П6а: счётчик переживает рестарт
        // Восстановленный план — не новый сигнал: свежесть каждого решения
        // проверяется на текущем такте, legacy-снимок без плана остаётся пустым.
        brainDecisionsL = activeCampaignPlan?.decisions?.filter { it.side == IhgLegSide.LONG }.orEmpty()
        brainDecisionsS = activeCampaignPlan?.decisions?.filter { it.side == IhgLegSide.SHORT }.orEmpty()
        brainDecisionsMsL = if (activeCampaignPlan != null) lastPriceMs else 0L
        brainDecisionsMsS = if (activeCampaignPlan != null) lastPriceMs else 0L
        seenExecIds.clear(); seenExecIds.addAll(s.seenExecIds)
        // Легаси-снимок с живой позицией получает campaign anchor один раз.
        // Для него недоступна реализованная база до установления снимка, поэтому
        // учёт начинается с текущего банка, а не с выдуманной истории биржи.
        if (campaignId <= 0L && legs.any { it.status == Ihg2LegStatus.FILLED }) {
            campaignId = ++campaignSeq; campaignStartMs = s.startMs
            campaignRealized0 = realizedPnl
        }
        events.clear(); events.addAll(s.events)
        emit()
        return true
    }

    // ── геометрия и режим ──

    private fun stepG(): Double {
        val atrFrac = (if (atrPct > 0) atrPct else IhgDoctrine.ATR_PCT_DEFAULT) / 100.0
        return (IhgDoctrine.STEP_K * atrFrac * brainStepMul)
            .coerceIn(IhgDoctrine.G_MIN_PCT / 100.0, IhgDoctrine.G_MAX_PCT / 100.0)
    }

    private fun regimeFlat(): Boolean = regime == Ihg2Regime.FLAT

    /** Режим — только решение мозга. Ядро лишь отзывает неразрешённые входы. */
    private fun applyRegime(next: Ihg2Regime, why: String, nowMs: Long) {
        if (regime == next) return
        regime = next
        brainActs++; brainSay(why)
        for (side in IhgLegSide.entries) {
            if (!sideAllowedByRegime(side, nowMs)) {
                cancelPlacedSide(side, "режим $next: входы стороны отозваны")
            }
        }
        val msg = "🧭 ${config.symbol}: режим $next — $why"
        log(msg); onEvent(msg)
    }

    private fun sideAllowedByRegime(side: IhgLegSide, nowMs: Long): Boolean {
        // R344: свежий полный HEDGE-паспорт разрешает тактическую сторону во
        // всех неlegacy-режимах. Ядро видит тот же план, а не голое имя сетапа.
        if (regime != Ihg2Regime.FLAT && brainDecisionsFresh(side, nowMs).any {
            it.setup == Ihg2EntryCore.HEDGE_SETUP
        }) return true
        return when (regime) {
            // Контртрендовый Directional-план по-прежнему требует окна разворота.
            Ihg2Regime.TREND_UP -> side == IhgLegSide.LONG || reversalActive(side, nowMs)
            Ihg2Regime.TREND_DOWN -> side == IhgLegSide.SHORT || reversalActive(side, nowMs)
            Ihg2Regime.RANGE -> true
            Ihg2Regime.UNCERTAIN -> reversalActive(side, nowMs)
            Ihg2Regime.FLAT -> false
        }
    }

    private fun trendSide(): IhgLegSide? = when (regime) {
        Ihg2Regime.TREND_UP -> IhgLegSide.LONG
        Ihg2Regime.TREND_DOWN -> IhgLegSide.SHORT
        else -> null
    }

    /** Предохранитель тренда (R305, доктрина рисков «выживание прежде роста»):
     *  плавающий минус про-тренд корзины глубже TREND_FLOAT_STOP_PCT% эквити —
     *  тренд, за которым мы шли, сломался: новые входы стоят, корзина живёт
     *  до TP/ножниц. Снятие автоматическое: корзина закрылась или отпустило. */
    private fun trendBrakeBreached(side: IhgLegSide, price: Double): Boolean {
        if (regime == Ihg2Regime.FLAT || side != trendSide()) return false
        if (filled(side).isEmpty()) return false
        return floatSide(side, price) <= -IhgDoctrine.TREND_FLOAT_STOP_PCT / 100.0 * equity()
    }

    private fun updateTrendBrake(price: Double) {
        // R315-В: предохранитель держится за КОРЗИНУ, а не за режим. Включается
        // по пробою плавающей про-тренд стороны; дальше живёт, пока ЭТА ЖЕ
        // корзина не восстановит плавающую выше порога (или не закроется).
        // Смена/мигание режима на состояние не влияет — событий-фантомов нет.
        val on = if (trendBrakeOn) {
            val bs = trendBrakeSide
            bs != null && filled(bs).isNotEmpty() &&
                floatSide(bs, price) <= -IhgDoctrine.TREND_FLOAT_STOP_PCT / 100.0 * equity()
        } else {
            val ts = trendSide()
            ts != null && trendBrakeBreached(ts, price)
        }
        if (on == trendBrakeOn) return
        trendBrakeOn = on
        trendBrakeSide = if (on) trendSide() else null
        if (on) {
            log("🧯 ${config.symbol}: предохранитель тренда — минус про-тренд корзины глубже " +
                "${"%.1f".format(IhgDoctrine.TREND_FLOAT_STOP_PCT)}% эквити, новые входы стоят")
            onEvent("🧯 ${config.symbol}: предохранитель тренда — входы приостановлены, корзина доводится до TP")
        } else {
            log("🧯 ${config.symbol}: предохранитель тренда снят — входы возобновлены")
            onEvent("🧯 ${config.symbol}: предохранитель тренда снят — входы возобновлены")
        }
    }

    /** Устав §2 (R373): сторож кровотечения одновременного хеджа. Обе стороны
     *  в рынке дольше HEDGE_BLEED_WATCH_MS — тактическая поза переросла в
     *  замок: двойные комиссии + funding против одной из ног. Наблюдение
     *  (без force-close), но молчать запрещено — событие каждые 30 мин. */
    private fun updateBleedWatch(nowMs: Long) {
        if (cOpenMsL <= 0 || cOpenMsS <= 0) return
        if (filled(IhgLegSide.LONG).isEmpty() || filled(IhgLegSide.SHORT).isEmpty()) return
        val bothSince = maxOf(cOpenMsL, cOpenMsS)
        if (nowMs - bothSince < IhgCharter.HEDGE_BLEED_WATCH_MS) return
        if (nowMs - lastBleedWarnMs < IhgCharter.HEDGE_BLEED_EVENT_GAP_MS) return
        lastBleedWarnMs = nowMs
        val hours = (nowMs - bothSince) / 3_600_000L
        val msg = "🩸 ${config.symbol}: устав·кровотечение хеджа — обе стороны в рынке " +
            "${hours}ч; это поза со сроком, а не замок: мозг обязан назначить выход слабой стороне"
        log(msg); onEvent(msg)
    }

    /** База сайзинга: LIVE — баланс кошелька (реализованное уже в нём);
     *  СИМ — зеркало эквити + собственный виртуальный трек; слепо — equity0 + трек. */
    private fun equity(): Double = netEquityNow()

    private fun legMul(side: IhgLegSide) = if (side == IhgLegSide.LONG) brainLegMulL else brainLegMulS
    private fun sidePaused(side: IhgLegSide) = if (side == IhgLegSide.LONG) brainPausedL else brainPausedS

    /** R315-А: аренда паузы истекла без продления — сторона возвращается в
     *  работу с событием в журнал (прозрачность вместо тихой защёлки). */
    private fun expirePauseLease(side: IhgLegSide, nowMs: Long) {
        val until = if (side == IhgLegSide.LONG) brainPauseLUntilMs else brainPauseSUntilMs
        if (until <= 0L || nowMs < until) return
        if (side == IhgLegSide.LONG) { brainPauseLUntilMs = 0L; brainPausedL = false }
        else { brainPauseSUntilMs = 0L; brainPausedS = false }
        onEvent("▶ ${config.symbol}: аренда паузы ${if (side == IhgLegSide.LONG) "ЛОНГ" else "ШОРТ"} истекла — " +
            "радар молчит ${PAUSE_LEASE_MS / 60_000L} мин, сторона в работе")
        emit()
    }

    private fun filled(side: IhgLegSide) = legs.filter { it.side == side && it.status == Ihg2LegStatus.FILLED }

    private fun fmtP(p: Double) = "%.6g".format(p)
    private fun fmtQ(q: Double) = "%.6g".format(q)
    private fun feeRateOf(fee: Double, qty: Double, price: Double): Double =
        if (qty * price > 0) fee / (qty * price) else IhgDoctrine.TAKER_FEE

    // ── входы: только свежие APPROVED-решения мозга, SIM и LIVE одинаково ──

    private fun brainDecisionsFresh(side: IhgLegSide, nowMs: Long): List<Ihg2EntryDecision> {
        val ms = if (side == IhgLegSide.LONG) brainDecisionsMsL else brainDecisionsMsS
        if (ms <= 0 || nowMs - ms > LADDER_FRESH_MS) return emptyList()
        val all = if (side == IhgLegSide.LONG) brainDecisionsL else brainDecisionsS
        return all.filter { it.expiresAtMs > nowMs && it.status == Ihg2EntryStatus.APPROVED }
    }

    private fun manualPlacement(l: Ihg2Leg): Boolean =
        l.linkId.endsWith("-7") || l.linkId.endsWith("-D")

    private fun cancelOrdinaryPlacedSide(side: IhgLegSide, why: String, live: Boolean) {
        val doomed = legs.filter {
            it.side == side && it.status == Ihg2LegStatus.PLACED && !manualPlacement(it)
        }
        if (live) doomed.forEach {
            if (it.orderId.isNotEmpty()) pendingActions += Ihg2Action.CancelOid(it.orderId, why)
        }
        legs.removeAll(doomed.toSet())
    }

    private fun entriesRailOpen(side: IhgLegSide, nowMs: Long): Boolean {
        if (!sideAllowedByRegime(side, nowMs)) return false
        if (trendBrakeOn && side == trendBrakeSide) return false
        val gridContinuation = activeCampaignPlan?.decisions?.any {
            it.side == side && Ihg2EntryCore.isGridDecision(it)
        } == true
        if (sidePaused(side) || s7Shield ||
            filled(side).isNotEmpty() && !gridContinuation) return false
        val dir = if (side == IhgLegSide.LONG) 1 else -1
        if (domeLevel >= 3 || (domeLevel >= 2 && domeDir == dir)) return false
        val until = if (side == IhgLegSide.LONG) reentryBlockUntilL else reentryBlockUntilS
        val blockDir = if (side == IhgLegSide.LONG) reentryBlockDirL else reentryBlockDirS
        val hedge = brainDecisionsFresh(side, nowMs).any { it.setup == Ihg2EntryCore.HEDGE_SETUP }
        // Антифоссил Directional (6 ч) не душит оборот HEDGE: там повторный вход
        // возможен только на новом баре и со стопом, а consumed-паспорт не повторяется.
        return hedge || !Ihg2Policy.reentryBlocked(until, blockDir, nowMs, trendDir, htfDir)
    }

    /** Решение остаётся авторитетным после выставления, пока мозг его не отозвал,
     *  не истёк TTL и рынок не пробил invalidation. PostOnly-геометрия сюда не входит:
     *  уже стоящий лимит нельзя отменять лишь потому, что цена его коснулась. */
    private fun decisionValid(d: Ihg2EntryDecision, price: Double, nowMs: Long): Boolean =
        decisionBlockReason(d, price, nowMs) == null

    /** R372 П7 (устав R373): та же проверка, что decisionValid, но возвращает
     *  ПУНКТ УСТАВА, отказавший решению (null = решение валидно). Молчаливый
     *  пропуск ноги больше невозможен: первый блокер виден в карточке. */
    private fun decisionBlockReason(d: Ihg2EntryDecision, price: Double, nowMs: Long): String? {
        if (d.side == IhgLegSide.LONG) {
            if (d.invalidation <= 0 || d.invalidation >= d.limitPrice || d.target <= d.limitPrice)
                return IhgCharter.GATE_GEOMETRY
            if (price <= d.invalidation)
                return IhgCharter.GATE_GEOMETRY + ": цена за инвалидацией"
        } else {
            if (d.invalidation <= d.limitPrice || d.target <= 0 || d.target >= d.limitPrice)
                return IhgCharter.GATE_GEOMETRY
            if (price >= d.invalidation)
                return IhgCharter.GATE_GEOMETRY + ": цена за инвалидацией"
        }
        if (d.regime != regime)
            return IhgCharter.GATE_REGIME + ": паспорт ${d.regime}, режим $regime"
        if (d.expiresAtMs <= nowMs) return IhgCharter.GATE_FRESH + ": TTL решения истёк"
        if (d.expectedValueNet <= 0.0 && (!d.exploration || config.liveMode))
            return IhgCharter.GATE_EV
        if (d.zoneLow <= 0 || d.zoneHigh < d.zoneLow || d.limitPrice !in d.zoneLow..d.zoneHigh)
            return IhgCharter.GATE_PLAN + ": лимит вне зоны решения"
        if (d.setup == Ihg2EntryCore.HEDGE_SETUP) {
            val grid = Ihg2EntryCore.isGridDecision(d)
            if (grid && activeCampaignPlan?.decisions?.any { it.decisionId == d.decisionId } != true)
                return IhgCharter.GATE_PLAN + ": уровня нет в активном плане"
            val atr = Ihg2EntryCore.atr(fastCandles) ?: return IhgCharter.GATE_PLAN + ": нет ATR"
            // R359: краевая котировка законно живёт на |limit − trigger| от центра;
            // отзыв только при прогоне цены ЗА котировку дальше 0,5 ATR.
            if (!grid && kotlin.math.abs(price - d.triggerPrice) >
                maxOf(atr, kotlin.math.abs(d.limitPrice - d.triggerPrice) + atr * 0.5))
                return IhgCharter.GATE_GEOMETRY + ": цена ушла за котировку"
        }
        if (trapGuardFresh(nowMs)) {
            if (d.side == IhgLegSide.LONG && trapCapL > 0 && d.limitPrice > trapCapL)
                return IhgCharter.GATE_TRAP + ": лимит выше крыши ${fmtP(trapCapL)}"
            if (d.side == IhgLegSide.SHORT && trapFloorS > 0 && d.limitPrice < trapFloorS)
                return IhgCharter.GATE_TRAP + ": лимит ниже пола ${fmtP(trapFloorS)}"
        }
        // Решение 2 аудита 01.12.2026 (vc355): нетто-кап по ПЛАНОВОМУ объёму.
        val nomL = filled(IhgLegSide.LONG).sumOf { it.qty * price }
        val nomS = filled(IhgLegSide.SHORT).sumOf { it.qty * price }
        val dir = if (d.side == IhgLegSide.LONG) 1 else -1
        // plannedQty == null не делает решение невалидным: место постановки
        // само отбракует null (устав·Г9), нетто-гейт здесь не применяется.
        val plannedQty = legQty(d, price) ?: return null
        return if (Ihg2Policy.netBlocked(Ihg2Policy.netExposure(nomL, nomS),
            plannedQty * d.limitPrice, dir, netEquityNow(), config.leverage.toDouble()))
            IhgCharter.GATE_NET else null
    }

    /** П7: запись вердикта размещения стороны. Без спама: строка меняется —
     *  одна запись в кольцо событий; неизменная причина не дублируется. */
    private fun reportEntryGate(side: IhgLegSide, why: String) {
        val cur = if (side == IhgLegSide.LONG) brainEntryWhyL else brainEntryWhyS
        if (cur == why) return
        if (side == IhgLegSide.LONG) brainEntryWhyL = why else brainEntryWhyS = why
        log("🚧 ${config.symbol} ${side.name}: $why")
    }

    private fun decisionExecutable(d: Ihg2EntryDecision, price: Double, nowMs: Long): Boolean {
        if (!decisionValid(d, price, nowMs)) return false
        return if (d.side == IhgLegSide.LONG) d.limitPrice < price else d.limitPrice > price
    }

    /** Размер — минимум риска мозга и независимых маржинальных рельсов ядра. */
    private fun legQty(d: Ihg2EntryDecision, price: Double): Double? {
        if (price <= 0 || d.riskQty <= 0) return null
        val lev = maxOf(1, config.leverage).toDouble()
        val marginCap = ihg2LegMarginBase(config.autoLegSizing, config.legEquityPct,
            config.legMarginUsdt, netEquityNow()) * legMul(d.side)
        val usedSide = legs.filter {
            it.side == d.side && (it.status == Ihg2LegStatus.FILLED || it.status == Ihg2LegStatus.PLACED)
        }.sumOf { it.qty * (if (it.fillPrice > 0) it.fillPrice else it.limitPrice) } / lev
        val sideRoom = (IhgDoctrine.TREND_SIDE_MARGIN_CAP_PCT / 100.0 * netEquityNow() - usedSide)
            .coerceAtLeast(0.0)
        // R369 П1: при ручном SIM-эквити зеркало отключено — и комната маржи
        // виртуальная (иначе кламп свободной маржи Bybit душил бы ручной режим).
        val simOverride = config.paperMode && config.simEquityOverrideUsdt > 0
        val availableRoom = if (simOverride) Double.POSITIVE_INFINITY
            else if (mirrorEquity > 0) {
                val reserved = legs.filter { it.status == Ihg2LegStatus.PLACED }
                    .sumOf { it.qty * it.limitPrice } / lev
                (mirrorAvailable - reserved).coerceAtLeast(0.0)
            } else Double.POSITIVE_INFINITY
        var marginRoom = minOf(marginCap, sideRoom, availableRoom)
        if (Ihg2EntryCore.isGridDecision(d)) {
            val plan = activeCampaignPlan ?: return null
            val ids = plan.decisions.map { it.decisionId }.toSet()
            val usedPlan = legs.filter {
                it.decisionId in ids && (it.status == Ihg2LegStatus.FILLED || it.status == Ihg2LegStatus.PLACED)
            }.sumOf { it.qty * (if (it.fillPrice > 0) it.fillPrice else it.limitPrice) } / lev
            marginRoom = minOf(marginRoom, (plan.maxMarginUsdt - usedPlan).coerceAtLeast(0.0))
        }
        val qtyByRails = marginRoom * lev / d.limitPrice
        val qty = minOf(d.riskQty, qtyByRails)
        if (!qty.isFinite() || qty <= 0 || qty * d.limitPrice < MIN_ORDER_NOTIONAL) return null
        return qty
    }

    private fun newDecisionLeg(d: Ihg2EntryDecision, qty: Double, nowMs: Long, live: Boolean): Ihg2Leg {
        val id = ++seq
        val tag = if (d.side == IhgLegSide.LONG) "L" else "S"
        return Ihg2Leg(id = id, side = d.side, limitPrice = d.limitPrice, qty = qty,
            placedMs = nowMs, linkId = if (live) "I2-$tag$id-E" else "",
            decisionId = d.decisionId, setup = d.setup, trigger = d.trigger,
            invalidation = d.invalidation, target = d.target, expiresAtMs = d.expiresAtMs,
            riskQty = d.riskQty, probability = d.probabilityCalibrated,
            expectedValueNet = d.expectedValueNet, estimatedCosts = d.estimatedCosts,
            entryTrendDir = trendDir, entryAtrPct = atrPct, entryRegime = regime.name,
            author = d.author, entryExploration = d.exploration)   // R363 атрибуция
    }

    private fun reconcileEntries(side: IhgLegSide, price: Double, nowMs: Long, live: Boolean) {
        if (!entriesRailOpen(side, nowMs)) {
            cancelOrdinaryPlacedSide(side, "входная рельса закрыта: только управление живой корзиной", live)
            reportEntryGate(side, railBlockReason(side, nowMs))
            return
        }
        // Устав §1 (Г7 ножницы): пролом уровня гэпом — добор стороны на паузе,
        // пока рынок не покажет остановку. Уже стоящие уровни плана не снимаем.
        val takerMs = if (side == IhgLegSide.LONG) lastTakerFillMsL else lastTakerFillMsS
        if (takerMs > 0 && nowMs - takerMs < IhgCharter.SCISSORS_DWELL_MS) {
            reportEntryGate(side, IhgCharter.GATE_SCISSORS +
                ": пролом ${(nowMs - takerMs) / 1000}с назад — добор на паузе " +
                "${IhgCharter.SCISSORS_DWELL_MS / 1000}с")
            return
        }
        val all = brainDecisionsFresh(side, nowMs)
        // Молчание мозга — ПОЛНЫЙ ОТЗЫВ: стоящие уровни стороны снимаются
        // в общем цикле ниже (ордера не висят без живого решения), причина
        // называется в итоговой строке такта. Ранний выход здесь запрещён:
        // он оставлял протухшие ордера в рынке (R312 TTL/свежесть).
        val rejected = all.mapNotNull { d ->
            decisionBlockReason(d, price, nowMs)?.let { d to it }
        }
        val fresh = all.filter { decisionValid(it, price, nowMs) }
        val filledIds = legs.filter { it.side == side && it.status == Ihg2LegStatus.FILLED }
            .map { it.decisionId }.toSet()
        val available = fresh.filter { it.decisionId !in filledIds }
        val campaign = activeCampaignPlan != null
        val want = (if (campaign) available else available.take(1)).toMutableList()
        val placed = legs.filter {
            it.side == side && it.status == Ihg2LegStatus.PLACED && !manualPlacement(it)
        }
        for (p in placed) {
            val idx = want.indexOfFirst {
                it.decisionId == p.decisionId && kotlin.math.abs(it.limitPrice - p.limitPrice) <=
                    maxOf(1e-12, p.limitPrice * 1e-8)
            }
            if (idx >= 0) want.removeAt(idx)
            else {
                if (live && p.orderId.isNotEmpty())
                    pendingActions += Ihg2Action.CancelOid(p.orderId, "решение мозга отозвано или протухло")
                legs.remove(p)
            }
        }
        var placedNow = 0
        var firstSkip: String? = null
        for (d in want) {
            if (!decisionExecutable(d, price, nowMs)) {
                if (firstSkip == null) firstSkip = IhgCharter.GATE_MAKER +
                    ": цена ${fmtP(price)} уже за лимитом ${fmtP(d.limitPrice)}"
                continue
            }
            if (legs.count {
                it.side == side && !manualPlacement(it) &&
                    (it.status == Ihg2LegStatus.FILLED || it.status == Ihg2LegStatus.PLACED)
            } >= IhgDoctrine.MAX_LEGS_PER_SIDE) {
                if (firstSkip == null) firstSkip = IhgCharter.GATE_FULL +
                    " (${IhgDoctrine.MAX_LEGS_PER_SIDE}/${IhgDoctrine.MAX_LEGS_PER_SIDE})"
                continue
            }
            val qty = legQty(d, price)
            if (qty == null) {
                if (firstSkip == null) firstSkip = IhgCharter.GATE_MARGIN
                continue
            }
            val leg = newDecisionLeg(d, qty, nowMs, live)
            legs.add(leg)
            placedNow++
            if (live) pendingActions += Ihg2Action.PlaceEntry(
                leg.id, side, leg.limitPrice, qty, leg.linkId)
        }
        // П7: итог такта размещения одной строкой — руки либо сделали шаг,
        // либо назвали пункт устава, который их удержал.
        if (placedNow > 0) {
            val total = placed.size + placedNow
            reportEntryGate(side, "план исполняется: выставлено уровней $total" +
                (if (campaign) " из ${activeCampaignPlan?.decisions?.count { it.side == side } ?: total}" else ""))
        } else if (placed.isEmpty()) {
            reportEntryGate(side, if (all.isEmpty())
                IhgCharter.GATE_FRESH +
                    ": решений мозга нет или TTL ${LADDER_FRESH_MS / 1000}с истёк — стоящие уровни сняты"
            else firstSkip
                ?: rejected.firstOrNull()?.let { (d, why) -> "$why (лимит ${fmtP(d.limitPrice)})" }
                ?: if (available.isEmpty() && fresh.isNotEmpty())
                    "план исполняется: все уровни стороны уже в рынке"
                else IhgCharter.GATE_FRESH)
        }
    }

    /** П7: конкретный пункт Г0 — какая именно рельса закрыта. */
    private fun railBlockReason(side: IhgLegSide, nowMs: Long): String {
        if (!sideAllowedByRegime(side, nowMs))
            return IhgCharter.GATE_RAIL + ": режим $regime не пускает ${side.name}" +
                " (переворот только через окно разворота)"
        if (trendBrakeOn && side == trendBrakeSide)
            return IhgCharter.GATE_RAIL + ": предохранитель тренда — корзина доводится до TP"
        if (sidePaused(side)) return IhgCharter.GATE_RAIL + ": сторона на паузе нейросети"
        if (s7Shield) return IhgCharter.GATE_RAIL + ": щит ручного контура S7"
        val gridContinuation = activeCampaignPlan?.decisions?.any {
            it.side == side && Ihg2EntryCore.isGridDecision(it)
        } == true
        if (filled(side).isNotEmpty() && !gridContinuation)
            return IhgCharter.GATE_RAIL + ": корзина без плана добора — только управление"
        val dir = if (side == IhgLegSide.LONG) 1 else -1
        if (domeLevel >= 3 || (domeLevel >= 2 && domeDir == dir))
            return IhgCharter.GATE_RAIL + ": купол уровень $domeLevel"
        return IhgCharter.GATE_RAIL + ": антифоссил повторного входа (6ч)"
    }

    private fun maintainGrids(price: Double, nowMs: Long) {
        for (side in IhgLegSide.entries) reconcileEntries(side, price, nowMs, live = false)
    }

    private fun maintainGridsLive(price: Double, nowMs: Long) {
        for (side in IhgLegSide.entries) reconcileEntries(side, price, nowMs, live = true)
    }

    /** Касание — только исполнение уже одобренного и всё ещё свежего плана. */
    private fun matchEntries(price: Double, nowMs: Long) {
        val touched = mutableSetOf<IhgLegSide>()
        for (leg in legs.toList()) {
            if (leg.status != Ihg2LegStatus.PLACED || manualPlacement(leg)) continue
            val passport = brainDecisionsFresh(leg.side, nowMs)
                .firstOrNull { it.decisionId == leg.decisionId }
            val gridContinuation =
                passport?.let { Ihg2EntryCore.isGridDecision(it) } == true
            val authorized = (filled(leg.side).isEmpty() || gridContinuation) &&
                brainDecisionsFresh(leg.side, nowMs).any {
                    it.decisionId == leg.decisionId && decisionValid(it, price, nowMs)
                }
            if (!authorized) continue
            val isLong = leg.side == IhgLegSide.LONG
            if (!SimFillModel.touched(isLong, leg.limitPrice, price)) continue
            // R368: единый закон SIM-исполнения. Отдыхающий лимит, проторгованный
            // фитилём, исполняется ПО ЛИМИТУ (мейкер); рыночный с рождения или
            // проколотый гэпом — по текущей цене с тейкер-экономикой (паритет
            // R296, до консолидации был только у ALGO — инцидент JASMY 04.10).
            val fill = SimFillModel.limitFill(isLong, leg.limitPrice, price)
            leg.status = Ihg2LegStatus.FILLED
            leg.fillPrice = fill.price
            leg.filledMs = nowMs
            // Устав §1: тейкер-фил = пролом уровня — взводим паузу добора (Г7)
            if (!fill.isMaker) {
                if (leg.side == IhgLegSide.LONG) lastTakerFillMsL = nowMs
                else lastTakerFillMsS = nowMs
            }
            leg.feesEntry = leg.qty * fill.price *
                (if (fill.isMaker) IhgDoctrine.MAKER_FEE else IhgDoctrine.TAKER_FEE)
            openCycleIfNeeded(leg.side, nowMs)
            leg.cycleId = if (leg.side == IhgLegSide.LONG) cycleIdL else cycleIdS
            if (leg.side == IhgLegSide.LONG) cFeesL += leg.feesEntry else cFeesS += leg.feesEntry
            val fillNote = if (fill.isMaker) "" else " (рыночный с рождения — по рынку, тейкер)"
            onEvent("🧠 ${config.symbol}: вход ${leg.side} ${leg.setup}/${leg.trigger} по ${fmtP(leg.fillPrice)}$fillNote")
            touched.add(leg.side)
        }
        touched.forEach { retargetTp(it) }
    }

    /** Инвалидация — заранее одобренный мозгом выход, не новая автономная стратегия. */
    private fun enforceInvalidations(price: Double, nowMs: Long) {
        for (side in IhgLegSide.entries) {
            val f = filled(side)
            if (f.isEmpty()) continue
            val breached = f.any {
                it.invalidation > 0 && if (side == IhgLegSide.LONG)
                    price <= it.invalidation else price >= it.invalidation
            }
            if (!breached) continue
            if (side == IhgLegSide.LONG) {
                brainDecisionsL = emptyList(); brainDecisionsMsL = 0L
            } else {
                brainDecisionsS = emptyList(); brainDecisionsMsS = 0L
            }
            cancelOrdinaryPlacedSide(side, "инвалидация входного решения", config.liveMode)
            val why = "инвалидация решения мозга по ${fmtP(price)}"
            if (!config.liveMode) {
                // R368: тейкер-выход с проскальзыванием (единый закон SimFillModel);
                // сторона ордера обратна корзине (выход ЛОНГА — sell-тейкер)
                val exitPx = SimFillModel.takerFill(side != IhgLegSide.LONG, price).price
                closeBasketAt(side, exitPx, IhgDoctrine.TAKER_FEE, nowMs, why)
            } else {
                if (hasPendingClose(side)) continue
                val oid = if (side == IhgLegSide.LONG) tpOrderIdL else tpOrderIdS
                if (oid.isNotEmpty()) pendingActions += Ihg2Action.CancelOid(oid, "инвалидация: отмена TP")
                if (side == IhgLegSide.LONG) { tpLinkL = ""; tpOrderIdL = "" }
                else { tpLinkS = ""; tpOrderIdS = "" }
                val link = "I2-${if (side == IhgLegSide.LONG) "L" else "S"}${++seq}-I"
                enqueueClose(side, f.sumOf { it.qty }, link, why)
                val msg = "🛑 ${config.symbol}: $why — один LIVE-выход отправлен, повторы заблокированы"
                log(msg); onEvent(msg)
            }
        }
    }

    /** LIVE: дисциплина единого TP стороны — выставить/перевыставить при
     *  дрейфе цели >0.10% (норма R230-А) или пропаже ордера. */
    private fun maintainTpsLive(price: Double) {
        for (side in IhgLegSide.entries) {
            val f = filled(side)
            val link = if (side == IhgLegSide.LONG) tpLinkL else tpLinkS
            val target = if (side == IhgLegSide.LONG) tpL else tpS
            if (f.isEmpty()) {
                if (hasPendingClose(side)) clearPendingClose(side)
                continue
            }
            // Пока market close не подтверждён, новый TP запрещён: иначе на том
            // же тике ядро вооружало выход, который только что отменило.
            if (hasPendingClose(side)) continue
            if (target <= 0) {
                if (link.isNotEmpty()) {
                    val oid = if (side == IhgLegSide.LONG) tpOrderIdL else tpOrderIdS
                    if (oid.isNotEmpty()) pendingActions += Ihg2Action.CancelOid(oid, "цель недосягаема: амортизация вместо TP")
                    if (side == IhgLegSide.LONG) { tpLinkL = ""; tpOrderIdL = "" }
                    else { tpLinkS = ""; tpOrderIdS = "" }
                    tpPlacedPrices.remove(link); tpPlacedQty.remove(link)
                }
                continue
            }
            val qty = f.sumOf { it.qty }
            if (link.isEmpty()) {
                placeTpLive(side, target, qty)
            } else {
                // R317-Б: реквот при дрейфе цели, при расхождении ОБЪЁМА
                // корзины с выставленным (доза/REDUCE меняют корзину — ордер
                // обязан следовать), и при потере памяти о выставленном
                // (рестарт: снимок знает link, мапы пусты — самолечение
                // одним перевыставлением вместо вечного залёта)
                val placed = tpPlacedPrice(link)
                val placedQ = tpPlacedQty[link] ?: 0.0
                val priceDrift = placed > 0 &&
                    kotlin.math.abs(target - placed) / placed > TP_REQUOTE_DRIFT
                val qtyDrift = placedQ > 0 && qty > 0 &&
                    kotlin.math.abs(qty - placedQ) / qty > TP_REQUOTE_QTY
                val unknown = placed <= 0.0 || placedQ <= 0.0
                if (priceDrift || qtyDrift || unknown) {
                    val oid = if (side == IhgLegSide.LONG) tpOrderIdL else tpOrderIdS
                    if (oid.isNotEmpty()) pendingActions += Ihg2Action.CancelOid(oid,
                        if (qtyDrift) "реквот TP: объём корзины изменился"
                        else if (unknown) "реквот TP: память выставленного потеряна (рестарт)"
                        else "реквот единого TP")
                    if (side == IhgLegSide.LONG) { tpLinkL = ""; tpOrderIdL = "" }
                    else { tpLinkS = ""; tpOrderIdS = "" }
                    tpPlacedPrices.remove(link); tpPlacedQty.remove(link)
                    placeTpLive(side, target, qty)
                }
            }
        }
    }

    /** R317-Б: выставление единого TP стороны с памятью цены И объёма. */
    private fun placeTpLive(side: IhgLegSide, target: Double, qty: Double) {
        val tag = if (side == IhgLegSide.LONG) "L" else "S"
        val newLink = "I2-$tag-P${++seq}"
        if (side == IhgLegSide.LONG) { tpLinkL = newLink; tpOrderIdL = "" }
        else { tpLinkS = newLink; tpOrderIdS = "" }
        tpPlacedPrices[newLink] = target
        tpPlacedQty[newLink] = qty
        pendingActions += Ihg2Action.PlaceTp(side, target, qty, newLink)
    }

    /** Цена выставленного TP по linkId (персист через legs? нет — через мапу ниже). */
    private val tpPlacedPrices = mutableMapOf<String, Double>()
    private fun tpPlacedPrice(link: String): Double = tpPlacedPrices[link] ?: 0.0
    // R317-Б: и ОБЪЁМ выставленного TP — до R317 реквот смотрел только на
    // цену, ордер на бирже навсегда оставался со старым объёмом после дозы
    private val tpPlacedQty = mutableMapOf<String, Double>()

    /** LIVE: парный развод рыночными выходами обеих сторон. */
    /** LIVE: отмена висящих входов стороны (пауза мозга/стоп). */
    private fun cancelPlacedSide(side: IhgLegSide, why: String) {
        legs.filter { it.side == side && it.status == Ihg2LegStatus.PLACED }.forEach { l ->
            if (l.orderId.isNotEmpty()) pendingActions += Ihg2Action.CancelOid(l.orderId, why)
        }
        legs.removeAll { it.side == side && it.status == Ihg2LegStatus.PLACED }
    }

    // ── единый TP стороны ──

    /** Цель единого TP: средняя корзины + дистанция max(шаг, экономический пол
     *  4×круговая maker+taker) × множитель мозга. Пол мозгу неподвластен (кламп ≥1.0). */
    private fun retargetTp(side: IhgLegSide) {
        val f = filled(side)
        if (f.isEmpty()) {
            if (side == IhgLegSide.LONG) tpL = 0.0 else tpS = 0.0
            return
        }
        val qty = f.sumOf { it.qty }
        val avg = f.sumOf { it.qty * it.fillPrice } / qty
        // R319: ручной тейк пользователя (S7) важнее любого авторесчёта —
        // и множителя мозга, и режима ВЫХОДА: цель ставит человек
        val manual = if (side == IhgLegSide.LONG) manualTpL else manualTpS
        if (manual > 0) {
            if (side == IhgLegSide.LONG) tpL = manual else tpS = manual
            return
        }
        // R316-А: в режиме ВЫХОДА цель корзины — освобождение маржи, а не
        // урожай: дистанция = экономический пол, без шагового процента
        val exitMode = if (side == IhgLegSide.LONG) exitModeL else exitModeS
        if (exitMode && !Ihg2Policy.exitTargetReachable(avg, lastPrice, atrDayFrac)) {
            if (side == IhgLegSide.LONG) tpL = 0.0 else tpS = 0.0
            return
        }
        // Все исполненные уровни одной кампании имеют общий basket-target.
        // R372 Д4: приоритет — цель из ЖИВОГО плана кампании (ревизии плана
        // ведут TP корзины); цель паспорта ноги — фолбэк. Если lineage
        // смешанный или цели различаются — консервативный расчёт от средней.
        val planTargets = activeCampaignPlan?.let { plan ->
            f.map { leg ->
                plan.decisions.firstOrNull { it.decisionId == leg.decisionId }?.target ?: 0.0
            }
        }.orEmpty()
        val planShared = planTargets.firstOrNull()?.takeIf { first ->
            first > 0.0 && planTargets.size == f.size && planTargets.all {
                it > 0.0 && kotlin.math.abs(it - first) <= maxOf(1e-9, first * 1e-8)
            }
        } ?: 0.0
        val sharedTarget = if (planShared > 0.0) planShared
            else f.firstOrNull()?.target?.takeIf { first ->
                first > 0.0 && f.all {
                    kotlin.math.abs(it.target - first) <= maxOf(1e-9, first * 1e-8)
                }
            } ?: 0.0
        val decisionTarget = if (!exitMode) sharedTarget else 0.0
        val targetValid = decisionTarget > 0 && if (side == IhgLegSide.LONG)
            decisionTarget > avg else decisionTarget < avg
        val tp = if (targetValid) decisionTarget else {
            val rtFee = IhgDoctrine.MAKER_FEE + IhgDoctrine.TAKER_FEE   // Решение 4: круговая maker+taker
            val dist = if (exitMode) MIN_EDGE_MULT * rtFee
                else maxOf(stepG(), MIN_EDGE_MULT * rtFee) * brainTpMul
            if (side == IhgLegSide.LONG) avg * (1 + dist) else avg * (1 - dist)
        }
        if (side == IhgLegSide.LONG) tpL = tp else tpS = tp
    }

    /** СИМ: maker-исполнение единого TP стороны по касанию. */
    private fun matchTakeProfits(price: Double, nowMs: Long) {
        for (side in IhgLegSide.entries) {
            val f = filled(side)
            if (f.isEmpty()) continue
            val manual = if (side == IhgLegSide.LONG) manualTpL else manualTpS
            val tp = if (side == IhgLegSide.LONG) tpL else tpS
            // Только что рассчитанный TP начинает действовать со следующего
            // тика. Исполнять его задним числом на том же тике нельзя.
            if (tp <= 0.0) {
                retargetTp(side)
                continue
            }
            // R368: касание — через единый закон; TP ЛОНГА — sell-заявка (сторона
            // ордера обратна корзине), отдыхающий TP исполняется ПО СВОЕМУ ЛИМИТУ
            // (мейкер) даже при проколе гэпом — заявка стояла в стакане до цены.
            if (SimFillModel.touched(side != IhgLegSide.LONG, tp, price)) {
                closeBasketAt(side, tp, IhgDoctrine.MAKER_FEE, nowMs,
                    if (manual > 0.0) "ручной TP S7" else "единый TP")
                continue
            }
        }
    }

    /** Открытие цикла стороны по первому исполненному входу: идентификатор,
     *  время открытия и обнуление накопителей боли/комиссий/фандинга. */
    private fun openCycleIfNeeded(side: IhgLegSide, nowMs: Long) {
        ensureCampaign(nowMs)
        if (side == IhgLegSide.LONG) {
            if (filled(IhgLegSide.LONG).size == 1 && cOpenMsL == 0L) {
                cycleIdL++; cOpenMsL = nowMs; cFeesL = 0.0; cFundingL = 0.0; cMaxMinusL = 0.0
                log("🎬 ${config.symbol}: цикл ЛОНГ #$cycleIdL открыт")
            }
        } else {
            if (filled(IhgLegSide.SHORT).size == 1 && cOpenMsS == 0L) {
                cycleIdS++; cOpenMsS = nowMs; cFeesS = 0.0; cFundingS = 0.0; cMaxMinusS = 0.0
                log("🎬 ${config.symbol}: цикл ШОРТ #$cycleIdS открыт")
            }
        }
    }

    /** Закрытие корзины стороны по цене с честной ставкой выхода:
     *  нетто → банк (R364: срезка котла упразднена),
     *  запись цикла (единица правды нейросети), сброс накопителей. */
    private fun closeBasketAt(side: IhgLegSide, exitPrice: Double, exitFeeRate: Double,
                              nowMs: Long, why: String) {
        val f = filled(side)
        if (f.isEmpty() || exitPrice <= 0) return
        val dir = if (side == IhgLegSide.LONG) 1.0 else -1.0
        val gross = f.sumOf { dir * (exitPrice - it.fillPrice) * it.qty }
        val feesIn = f.sumOf { it.feesEntry }
        val feesExit = f.sumOf { it.qty * exitPrice * exitFeeRate }
        val funding = if (side == IhgLegSide.LONG) cFundingL else cFundingS
        val net = gross - feesIn - feesExit + funding
        realizedPnl += net   // R364: котёл упразднён — нетто целиком идёт в банк
        feesPaidTotal += feesIn + feesExit
        val cid = if (side == IhgLegSide.LONG) cycleIdL else cycleIdS
        val openMs = if (side == IhgLegSide.LONG) cOpenMsL else cOpenMsS
        val pain = if (side == IhgLegSide.LONG) cMaxMinusL else cMaxMinusS
        cycles.addLast(Ihg2CycleRecord(side = side, cycleId = cid, openMs = openMs,
            closeMs = nowMs, legs = f.size, gross = gross, fees = feesIn + feesExit,
            funding = funding, net = net, maxFloatMinus = pain,
            entryAvg = f.sumOf { it.qty * it.fillPrice } / f.sumOf { it.qty },
            closePrice = exitPrice,
            strategy = if (f.any { it.setup == Ihg2EntryCore.HEDGE_SETUP }) "HEDGE" else "DIR",
            recordId = "${config.id}:C${++cycleRecordSeq}",
            entryTrendDir = f.firstOrNull()?.entryTrendDir ?: 0,
            entryAtrPct = f.firstOrNull()?.entryAtrPct ?: 0.0,
            entryRegime = f.firstOrNull()?.entryRegime ?: "",
            exitReason = why,
            // R363: автор цикла = автор первой ноги; exploration-флаг корзины.
            author = f.firstOrNull()?.author ?: "",
            entryExploration = f.any { it.entryExploration }))
        while (cycles.size > CYCLE_RING) cycles.removeFirst()
        if (side == IhgLegSide.LONG) {
            cyclesClosedL++; cyclesNetL += net
            if (net > 0) cyclesWonL++
            cOpenMsL = 0; cFeesL = 0.0; cFundingL = 0.0; cMaxMinusL = 0.0; tpL = 0.0; dosesL = 0   // R310-Г: новая корзина — новый бюджет доз
            manualTpL = 0.0   // R319: ручной тейк сгорает вместе с корзиной
            lastDoseMsL = 0   // R312-Д: и новый кулдаун
            exitModeL = false   // R316-А: режим ВЫХОДА терминален для корзины
            reduceCountL = 0; lastReduceMsL = 0L   // R316-В: и новый счёт сокращений
            amortCountL = 0; lastAmortMsL = 0L; invalidationLinkL = ""
        } else {
            cyclesClosedS++; cyclesNetS += net
            if (net > 0) cyclesWonS++
            cOpenMsS = 0; cFeesS = 0.0; cFundingS = 0.0; cMaxMinusS = 0.0; tpS = 0.0; dosesS = 0   // R310-Г
            manualTpS = 0.0   // R319
            lastDoseMsS = 0   // R312-Д
            exitModeS = false   // R316-А
            reduceCountS = 0; lastReduceMsS = 0L   // R316-В
            amortCountS = 0; lastAmortMsS = 0L; invalidationLinkS = ""
        }
        // Полное закрытие по любому каналу отменяет ожидающий market close:
        // поздний -I/-R/-A/-X получит нулевой guard и не закроет сторону повторно.
        clearPendingClose(side)
        // R318: после трендового TP блокируется немедленный контр-рестарт.
        if (why.contains("TP")) {
            val causeDir = if (side == IhgLegSide.LONG) 1 else -1
            when (Ihg2Policy.reentryBlockSide(side == IhgLegSide.LONG, trendDir, htfDir)) {
                1 -> {
                    reentryBlockUntilL = nowMs + Ihg2Policy.REENTRY_BLOCK_MS
                    reentryBlockDirL = causeDir
                }
                -1 -> {
                    reentryBlockUntilS = nowMs + Ihg2Policy.REENTRY_BLOCK_MS
                    reentryBlockDirS = causeDir
                }
            }
        }
        dayRoll(nowMs); dayPnl += net; dayDeals++; if (net > 0) dayWins++
        legs.removeAll { it.side == side && it.status == Ihg2LegStatus.FILLED }
        // R364: машина ножниц удалена — сторона закрылась, эпизодов больше нет.
        val sideTxt = if (side == IhgLegSide.LONG) "ЛОНГ" else "ШОРТ"
        // R363: журнальная атрибуция — автор решения и exploration-флаг цикла.
        val cycleAuthor = f.firstOrNull()?.author?.ifBlank { "legacy" } ?: "legacy"
        val explTag = if (f.any { it.entryExploration }) " · EXPLORATION" else ""
        log("✅ ${config.symbol}: $why — цикл $sideTxt закрыт, нетто ${"%.2f".format(net)} USDT" +
            " · автор=$cycleAuthor$explTag")
        onEvent("✅ ${config.symbol}: цикл $sideTxt закрыт (${"%.2f".format(net)} USDT)" +
            " · автор=$cycleAuthor$explTag")
    }

    /** Суточный ролл накопителей результативности (ключ — сутки UTC). */
    private fun dayRoll(nowMs: Long) {
        val cur = nowMs / 86_400_000L
        if (dayKeyUtc != cur) {
            dayKeyUtc = cur; dayPnl = 0.0; dayDeals = 0; dayWins = 0
            dayEquityAnchor = netEquityNow()
            dayAnchorBase = equityBaseNow()
        }
    }

    // ── фандинг ──

    /** СИМ: кассовое окно фандинга по расписанию биржи (nextFundingMs из сканера).
     *  Ставка > 0: лонг платит, шорт получает. LIVE учитывается через onFunding. */
    private fun paperFunding(price: Double, nowMs: Long) {
        if (config.liveMode) return
        if (nextFundingMs <= 0 || nowMs < nextFundingMs || price <= 0) return
        val notionalL = filled(IhgLegSide.LONG).sumOf { it.qty } * price
        val notionalS = filled(IhgLegSide.SHORT).sumOf { it.qty } * price
        accrue(-notionalL * fundingRate8h, +notionalS * fundingRate8h)
        lastFundingWindowTs = nextFundingMs
        nextFundingMs += FUNDING_PERIOD_MS
        if (nextFundingMs <= nowMs) nextFundingMs = nowMs + FUNDING_PERIOD_MS
    }

    /** Начисление фандинга (знаковый доход: >0 — получен, <0 — уплачен). */
    private fun accrue(incomeL: Double, incomeS: Double) {
        fundingPaid += incomeL + incomeS
        cFundingL += incomeL; cFundingS += incomeS
        allocate(IhgLegSide.LONG, incomeL)
        allocate(IhgLegSide.SHORT, incomeS)
        // R364: учёт кровотечения ножниц удалён вместе с машиной ножниц.
    }

    /** Пропорциональная аллокация фандинга по ногам (номинал входа). */
    private fun allocate(side: IhgLegSide, amount: Double) {
        val f = filled(side)
        if (f.isEmpty() || amount == 0.0) return
        val tot = f.sumOf { it.qty * it.fillPrice }
        if (tot <= 0) return
        f.forEach { it.fundingAlloc += amount * (it.qty * it.fillPrice) / tot }
    }

    // ── метрики и боль ──

    /** Плавающий нетто стороны: брутто от средних минус комиссии входа. */
    private fun floatSide(side: IhgLegSide, price: Double): Double {
        val dir = if (side == IhgLegSide.LONG) 1.0 else -1.0
        return filled(side).sumOf { dir * (price - it.fillPrice) * it.qty - it.feesEntry }
    }

    /** Пиковая боль живого цикла (плавающий минус брутто). */
    private fun trackCyclePain(price: Double) {
        for (side in IhgLegSide.entries) {
            if (filled(side).isEmpty()) continue
            val dir = if (side == IhgLegSide.LONG) 1.0 else -1.0
            val fl = filled(side).sumOf { dir * (price - it.fillPrice) * it.qty }
            if (side == IhgLegSide.LONG) cMaxMinusL = minOf(cMaxMinusL, fl)
            else cMaxMinusS = minOf(cMaxMinusS, fl)
        }
    }

    // ── сервис ──

    /** Голос нейросети в карточке и ленте. */
    private fun brainSay(why: String) {
        if (why.isBlank()) return
        brainNote = why
        log("🧠 $why")
    }

    private fun log(msg: String) {
        events.addFirst(msg)
        while (events.size > EVENT_RING) events.removeLast()
    }

    /** R364: детекция фоссилов (маркер «средняя недосягаема»); замковый трекинг
     *  lockPeak/bothMinus удалён вместе с машиной замка. */
    private fun trackFossils(price: Double) {
        val fL = filled(IhgLegSide.LONG); val fS = filled(IhgLegSide.SHORT)
        if (fL.isNotEmpty()) {
            val qty = fL.sumOf { it.qty }; val avg = fL.sumOf { it.qty * it.fillPrice } / qty
            val was = fossilL
            fossilL = Ihg2Policy.isFossil(avg, price, atrDayFrac)
            if (fossilL && !was) {
                fossilsBornL++
                val msg = "🧊 ${config.symbol}: ЛОНГ — фоссил, средняя ${fmtP(avg)} недосягаема"
                log(msg); onEvent(msg)
            }
        } else fossilL = false
        if (fS.isNotEmpty()) {
            val qty = fS.sumOf { it.qty }; val avg = fS.sumOf { it.qty * it.fillPrice } / qty
            val was = fossilS
            fossilS = Ihg2Policy.isFossil(avg, price, atrDayFrac)
            if (fossilS && !was) {
                fossilsBornS++
                val msg = "🧊 ${config.symbol}: ШОРТ — фоссил, средняя ${fmtP(avg)} недосягаема"
                log(msg); onEvent(msg)
            }
        } else fossilS = false
    }

    private fun estimatedExitCostsNow(): Double {
        if (lastPrice <= 0) return 0.0
        return legs.filter { it.status == Ihg2LegStatus.FILLED }
            .sumOf { it.qty * lastPrice * IhgDoctrine.TAKER_FEE }
    }

    /** R414: база эквити дневного якоря — единый источник (R369 П1). */
    private fun equityBaseNow(): Double =
        if (config.paperMode && config.simEquityOverrideUsdt > 0)
            config.simEquityOverrideUsdt
        else if (mirrorEquity > 0) mirrorEquity else config.equity0

    private fun netEquityNow(): Double {
        // R369 П1: ручной SIM-эквити важнее зеркала портфеля Bybit (только paper).
        val base = equityBaseNow()
        val fl = if (lastPrice > 0) floatSide(IhgLegSide.LONG, lastPrice) else 0.0
        val fs = if (lastPrice > 0) floatSide(IhgLegSide.SHORT, lastPrice) else 0.0
        return base + realizedPnl + fl + fs + cFundingL + cFundingS - estimatedExitCostsNow()
    }

    private fun emit() {
        finishCampaignIfFlat()
        val fL = filled(IhgLegSide.LONG); val fS = filled(IhgLegSide.SHORT)
        val qtyL = fL.sumOf { it.qty }; val qtyS = fS.sumOf { it.qty }
        val avgL = if (qtyL > 0) fL.sumOf { it.qty * it.fillPrice } / qtyL else 0.0
        val avgS = if (qtyS > 0) fS.sumOf { it.qty * it.fillPrice } / qtyS else 0.0
        val lev = maxOf(1, config.leverage).toDouble()
        val floatL = if (lastPrice > 0) floatSide(IhgLegSide.LONG, lastPrice) else 0.0
        val floatS = if (lastPrice > 0) floatSide(IhgLegSide.SHORT, lastPrice) else 0.0
        val exitCosts = estimatedExitCostsNow()
        val netEq = netEquityNow()
        if (netEquityAnchor <= 0) netEquityAnchor = netEq
        if (netEq > netEquityPeak) netEquityPeak = netEq
        // R414 «ЯКОРЬ НА СВОЕЙ БАЗЕ»: дневной якорь валиден только при той же
        // базе эквити. Смена ручного эквити/зеркала или снимок с чужой базой
        // давали фантомный «дневной лимит потерь» при нулевых ногах
        // (12.12: 301 пауза/сутки, авто-лечение лишь на UTC-полуночи).
        val baseNow = equityBaseNow()
        if (baseNow > 0 && (dayAnchorBase <= 0 ||
            kotlin.math.abs(baseNow - dayAnchorBase) > 1e-9)) {
            dayEquityAnchor = netEq
            dayAnchorBase = baseNow
        }
        if (dayEquityAnchor <= 0) { dayEquityAnchor = netEq; dayAnchorBase = baseNow }
        _state.value = Ihg2State(
            id = config.id, running = running, liveMode = config.liveMode,
            legs = legs.map { it.copy() }, equity0 = config.equity0,
            realizedPnl = realizedPnl, fundingPaid = fundingPaid,
            feesPaidTotal = feesPaidTotal,
            mirrorEquity = mirrorEquity, mirrorAvailable = mirrorAvailable,
            simEquityOverrideUsdt = if (config.paperMode) config.simEquityOverrideUsdt else 0.0,
            lastPrice = lastPrice, stepG = stepG(),
            adx = adx, atrPct = atrPct, trendDir = trendDir,
            fundingRate8h = fundingRate8h, nextFundingMs = nextFundingMs,
            anchorL = anchorL, anchorS = anchorS, tpL = tpL, tpS = tpS,
            tpLinkL = tpLinkL, tpLinkS = tpLinkS,
            tpOrderIdL = tpOrderIdL, tpOrderIdS = tpOrderIdS,
            cycleIdL = cycleIdL, cycleIdS = cycleIdS,
            cOpenMsL = cOpenMsL, cOpenMsS = cOpenMsS,
            cLegsL = fL.size, cLegsS = fS.size,
            cFeesL = cFeesL, cFeesS = cFeesS,
            cFundingL = cFundingL, cFundingS = cFundingS,
            cMaxMinusL = cMaxMinusL, cMaxMinusS = cMaxMinusS,
            cyclesClosedL = cyclesClosedL, cyclesClosedS = cyclesClosedS,
            cyclesWonL = cyclesWonL, cyclesWonS = cyclesWonS,
            dayKeyUtc = dayKeyUtc, dayPnl = dayPnl, dayDeals = dayDeals, dayWins = dayWins,
            dayEquityAnchor = dayEquityAnchor,
            dayAnchorBase = dayAnchorBase,
            dayNetPnl = if (dayEquityAnchor > 0) netEq - dayEquityAnchor else 0.0,
            cyclesNetL = cyclesNetL, cyclesNetS = cyclesNetS,
            cycles = cycles.toList(),
            floatL = floatL, floatS = floatS,
            frzL = fL.sumOf { it.qty * it.fillPrice } / lev,
            frzS = fS.sumOf { it.qty * it.fillPrice } / lev,
            qtyL = qtyL, qtyS = qtyS, avgL = avgL, avgS = avgS,
            regimeFlat = regimeFlat(), lastFundingWindowTs = lastFundingWindowTs,
            regime = regime.name, posture = IhgCharter.postureFor(regime).name,
            trendBrakeOn = trendBrakeOn,
            trendBrakeSide = trendBrakeSide?.name ?: "",
            trendPulls = trendPulls,
            // R310: глаза (свечи), страж ловушки, бюджет доз
            chartCandles = candles1m.toList(),
            trapCapL = trapCapL, trapFloorS = trapFloorS,
            dosesL = dosesL, dosesS = dosesS,
            lastDoseMsL = lastDoseMsL, lastDoseMsS = lastDoseMsS,
            structConf = structConf,
            revLLevel = revLLevel, revLUntilMs = revLUntilMs,
            revSLevel = revSLevel, revSUntilMs = revSUntilMs,
            structMarks = structMarks.toList(),
            outStats = outcomes.statsToStrings(),
            outPending = outcomes.pendingToStrings(),
            outLastAuditMs = outLastAuditMs,
            outHintL = outcomes.hint("SWEEP_L"),
            outHintS = outcomes.hint("SWEEP_S"),
            exitModeL = exitModeL, exitModeS = exitModeS,
            htfDir = htfDir,
            lastReduceMsL = lastReduceMsL, lastReduceMsS = lastReduceMsS,
            reduceCountL = reduceCountL, reduceCountS = reduceCountS,
            domeLevel = domeLevel, domeDir = domeDir,
            fossilL = fossilL, fossilS = fossilS, atrDayFrac = atrDayFrac,
            reentryBlockUntilL = reentryBlockUntilL, reentryBlockUntilS = reentryBlockUntilS,
            reentryBlockDirL = reentryBlockDirL, reentryBlockDirS = reentryBlockDirS,
            fossilsBornL = fossilsBornL, fossilsBornS = fossilsBornS,
            amortCountL = amortCountL, amortCountS = amortCountS,
            amortUsdtL = amortUsdtL, amortUsdtS = amortUsdtS,
            estimatedExitCosts = exitCosts,
            netEquityAnchor = netEquityAnchor, netEquityPeak = netEquityPeak,
            invalidationLinkL = invalidationLinkL, invalidationLinkS = invalidationLinkS,
            closeLinkL = closeLinkL, closeLinkS = closeLinkS,
            closeQtyL = closeQtyL, closeQtyS = closeQtyS,
            fastCandles = fastCandles, htfCandles = htfCandles,
            manualTpL = manualTpL, manualTpS = manualTpS,
            s7Shield = s7Shield,
            brainStepMul = brainStepMul, brainTpMul = brainTpMul,
            brainLegMulL = brainLegMulL, brainLegMulS = brainLegMulS,
            brainPausedL = brainPausedL, brainPausedS = brainPausedS,
            brainPauseLUntilMs = brainPauseLUntilMs, brainPauseSUntilMs = brainPauseSUntilMs,
            // R315-D: вето класса манипуляций радара — мозг видит в снимке
            outVetoL = !outcomes.verdict("MANIP_DN", spike = true, vwapDeep = false),
            outVetoS = !outcomes.verdict("MANIP_UP", spike = true, vwapDeep = false),
            brainNote = brainNote, brainActs = brainActs,
            brainEntryWhyL = brainEntryWhyL, brainEntryWhyS = brainEntryWhyS,
            seq = seq, startMs = startMs, events = events.toList(),
            campaign = Ihg2CampaignState(
                campaignId = campaignId, campaignSeq = campaignSeq,
                campaignStartMs = campaignStartMs, campaignRealized0 = campaignRealized0,
                lastCampaignNet = lastCampaignNet, cycleRecordSeq = cycleRecordSeq,
                seenExecIds = seenExecIds.toList(),
                lastPriceMs = lastPriceMs,
                activePlan = activeCampaignPlan, phase = campaignPhase,
                nextAction = campaignNextAction, planVer = campaignPlanVer),
        )
    }
}
