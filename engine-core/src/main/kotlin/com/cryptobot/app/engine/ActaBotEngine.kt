package com.cryptobot.app.engine

import com.cryptobot.app.bybit.BybitApi
import com.cryptobot.app.data.ActaClosePending
import com.cryptobot.app.data.ActaConfig
import com.cryptobot.app.data.ActaCycleLedger
import com.cryptobot.app.data.ActaCycleRec
import com.cryptobot.app.data.ActaParams
import com.cryptobot.app.data.ActaPending
import com.cryptobot.app.data.ActaPosition
import com.cryptobot.app.data.ActaRevival
import com.cryptobot.app.data.ActaState
import com.cryptobot.app.data.ActaTradePlan
import com.cryptobot.app.data.Candle
import com.cryptobot.app.data.Side
import com.cryptobot.app.data.actaEvGate
import com.cryptobot.app.data.candlesFromJson
import com.cryptobot.app.data.candlesToJson
import com.cryptobot.app.indicators.ActaRegime
import com.cryptobot.app.indicators.ScalpSignals
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.sqrt

/**
 * АЦТА — адаптивный циклический торговый алгоритм (спецификация v1.0).
 * Цикл: SCAN → REGIME GATE → SIGNAL → RISK SIZING → EXECUTE → MANAGE →
 * CLOSE → LEARN → COOLDOWN. Одна пара — одна направленная позиция или ноль
 * (прямой хедж запрещён §2.1). Рабочий ТФ 5m, решения только на закрытых
 * барах; фильтр направления — EMA50(15m). Maker-first исполнение (post-only),
 * комиссии — только из API (§6), риск на цикл 0.5–1% депозита от ATR-стопа,
 * kill-switch'и §5г, медленная адаптация раз в 30 циклов §5.
 */
class ActaBotEngine(
    val config: ActaConfig,
    private val api: BybitApi,
    private val onEvent: (String) -> Unit,
) {
    companion object {
        const val FALLBACK_TAKER_FEE = 0.00055   // VIP0 perp, до ответа /v5/account/fee-rate
        const val FALLBACK_MAKER_FEE = 0.0002
        const val BAR_MS = 300_000L              // рабочий таймфрейм 5m (§2)
        const val REGIME_WARMUP_BARS = 6         // R235: прогрев режимной машины — тот же хвост, что у сканера дирижёра (R228)
        // Сигнал и антидребезг (§4.1)
        const val THR_OUT = 0.25                 // зона нейтрализации рейтинга
        const val FLIP_COOLDOWN_BARS = 5
        const val MIN_HOLD_BARS = 3
        const val TIME_STOP_BARS = 20            // ATR-окно тайм-стопа
        // COOLDOWN / kill-switch (§2, §5г)
        const val COOLDOWN_AFTER_STOP = 10       // R85 (Б5): 20 → 10 баров после стопа
        const val COOLDOWN_AFTER_CLOSE = 5       // баров после обычного закрытия
        const val STOPS_STREAK_LIMIT = 3         // 3 стопа подряд → кулдаун COOLDOWN_AFTER_STOP баров
        const val QUARANTINE_MS = 4 * 3600_000L  // R85 (Б5): 24ч → 4ч + автосброс при смене режима
        const val EV_WINDOW = 20
        const val DAILY_LOSS_LIMIT_PCT = 2.5     // стоп-день (§5г)
        const val FEE_SHARE_LIMIT = 0.20         // доля комиссий в валовом плюсе
        const val ADAPT_EVERY = 30               // циклов DEAL между пересчётами (§5)
        const val DIAG_REPEAT_BARS = 10          // повтор одинаковой диагностики не чаще, чем раз в 10 баров
        // Геометрия (§4.1–4.3) — реанимация контура (аудит 01.12.2026, Этап 2):
        // гипотеза R233 «магниты» НЕ доказана (7/8 убытков — стоп-выносы);
        // рабочая геометрия с исполнимым R:R ≥ 1.2 ДО комиссий
        // (TP1/стоп = 1.60/1.30 ≈ 1.23). Единый источник значений — ActaRevival.
        const val STOP_ATR = ActaRevival.STOP_ATR
        const val TP1_ATR = ActaRevival.TP1_ATR
        const val RANGE_STOP_ATR = 1.06
        // Риск (§6)
        const val MAX_EFF_LEVERAGE = 100.0   // v4.1: потолок плеча снят — только максимум биржи
        const val MAX_NOTIONAL_X_EQUITY = 10.0
        const val PORTFOLIO_MAX_NOTIONAL_X = 3.0  // кап суммарного номинала портфеля, × equity кошелька (P0-10)
        const val NO_FILL_TAKER_AFTER = 2         // R85 (Б4): после 2 подряд NO_FILL третья попытка — тейкер
        // R368: проскальзывание тейкера — доктринальная константа единого закона SIM-исполнения
        const val PAPER_SLIPPAGE_PCT = SimFillModel.TAKER_SLIPPAGE_PCT
        const val PAPER_DEFAULT_EQUITY = 1000.0
    }

    // ---- внешние данные (подпитывает менеджер) ----
    @Volatile private var candles5m: List<Candle> = emptyList()
    @Volatile private var candles15m: List<Candle> = emptyList()
    @Volatile private var candles1m: List<Candle> = emptyList()
    @Volatile private var lastSpreadPct: Double = 0.0
    @Volatile private var fundingRate: Double = 0.0
    @Volatile private var nextFundingMs: Long = 0L
    private var fundingAppliedForMs = 0L    // R132: funding-окно, уже учтённое в paper
    @Volatile var takerFeeRate = FALLBACK_TAKER_FEE
    @Volatile var makerFeeRate = FALLBACK_MAKER_FEE
    @Volatile var feeRatesLive = false
    @Volatile var equityUsdt = 0.0             // баланс кошелька (один на весь портфель)
    @Volatile var activeEnginesCount = 1       // активных движков АЦТА — сайзинг от equity/N (P0-10)
    @Volatile var portfolioOpenCount = 0       // открытых циклов во всём портфеле АЦТА
    @Volatile var portfolioOpenNotional = 0.0  // суммарный номинал открытых циклов портфеля (P0-10)
    @Volatile var portfolioHalt = false        // портфельный стоп-день
    // R164 (Э2/Э3/Э4): связи с контуром — задаёт менеджер при создании движка
    var occupancyVeto: (() -> String?)? = null            // Э2: кем занята монета (null — свободна)
    var onProfitClose: ((Double, String) -> Unit)? = null // Э3: (нетто, cycleId) плюсового закрытия
    var onContourEvent: ((String, String, Double?) -> Unit)? = null // Э4: (тип, текст, сумма)
    // R226 «АЦТА-ДИРИЖЁР»: (нетто, причина, cycleId) — ровно ОДИН раз на ПОЛНОЕ
    // закрытие позиции с ЛЮБЫМ исходом (прибыль/убыток/внешнее); в отличие от
    // onProfitClose — стреляет и в минус, и не дублируется на TP1
    var onCycleClosed: ((Double, String, String, Boolean) -> Unit)? = null
    var instrumentRules: BybitApi.InstrumentRules? = null

    private val _state = MutableStateFlow(ActaState(id = config.id))
    val state: StateFlow<ActaState> = _state

    @Volatile var running: Boolean = false
        private set

    // ---- рантайм-состояние (персистентное через snapshot) ----
    private var lastBarTs = 0L
    // Этап 0 (реанимация): самоаудит исходов сигнала — телеметрия сессии,
    // в snapshot не входит (потеря при перезапуске некритична)
    private val signalAudit = ActaRevival.SignalAudit()
    private var regimeStable: ActaRegime.Regime? = null
    private var regimeCand: ActaRegime.Regime? = null
    private var regimeCandBars = 0
    private var regimeStableBars = 0
    private var squeezeBars = 0                // подряд баров BBW-персентиль < 20
    private var prevSignal = 0                 // последний активный сигнал (+1/−1/0), гистерезис
    private var flipCooldownUntilBar = 0L
    private var cooldownUntilBar = 0L
    private var quarantineUntil = 0L
    private var stopsStreak = 0
    private var dayDeals = 0
    private var dayStamp = 0L
    private var dayStartNet = 0.0
    private var dayWins = 0   // R90: прибыльные сделки за сутки (карточка главной)
    private var haltDay = false
    private var makerOnlyMode = false
    private var hrSoftBars = 0      // подряд идущие бары мягкого HIGH_RISK (спред/funding)
    private var hrHard = false      // текущий HIGH_RISK вызван всплеском ATR (жёсткий)
    private var hrOrigin: String? = null  // R166 (П2): исходная причина HIGH_RISK — текст вето на гистерезисе
    private var params = ActaParams(riskPct = config.riskPct)
    private var cyclesSinceAdapt = 0
    private var lastAdaptNote = ""
    private var cycleSeq = 0
    private var lastTelemBar = 0L              // не более одной записи журнала на бар

    // учёт
    private var realizedNet = 0.0
    private var realizedGross = 0.0
    private var feesTotal = 0.0
    private var fundingTotal = 0.0
    private var grossProfitPos = 0.0
    private var grossWinSum = 0.0    // накопительный плюс DEAL (PF не зависит от журнала, P1-5)
    private var grossLossSum = 0.0   // накопительный минус DEAL (положительное число)
    private var deals = 0
    private var wins = 0
    private var stops = 0
    private var makerEntries = 0
    private var takerEntries = 0
    private var noFillStreak = 0          // подряд NO_FILL maker-входов (эскалация тейкером, R85/Б4)
    private val journal = ArrayDeque<ActaCycleRec>()   // последние 60, LEARN (сделки + отказы)
    private val dealJournal = ArrayDeque<ActaCycleRec>() // только DEAL — EV-гейт/адаптация защищены от вето-спама

    private var pos: ActaPosition? = null
    private var pending: ActaPending? = null
    private var closePending: ActaClosePending? = null
    private var ledger: ActaCycleLedger? = null
    private var plan: ActaTradePlan? = config.plan
    private var externalCloseSinceMs = 0L

    // ==================== Цикл жизни ====================

    fun start(): String? {
        if (running) return null
        if (!config.paperMode && instrumentRules == null)
            return "нет спецификации инструмента — бот не запущен"
        running = true
        onEvent("▶ ${config.symbol}: АЦТА запущен (5m, закрытые бары; риск " +
            "${"%.2f".format(params.riskPct * 100)}%/цикл; RANGE-модуль " +
            (if (config.rangeModuleOn) "вкл" else "выкл") +
            (if (config.paperMode) ") [сим]" else ") [РЕАЛЬНЫЙ]"))
        publish("Старт: жду закрытого 5-минутного бара…")
        return null
    }

    fun stop(reason: String = "Остановлен пользователем") {
        if (!running) return
        running = false
        publish("○ $reason")
        onEvent("⏸ ${config.symbol}: $reason")
    }

    /** R132 (аудит Д3): live-ордер ожидающего входа — отменяется менеджером при стопе. */
    fun pendingLiveOrderId(): String? =
        pending?.takeIf { !config.paperMode && it.orderId.isNotEmpty() }?.orderId

    // Принимаем и короткие списки: иначе при <60 барах (новый листинг, неполный
    // ответ API) candles5m оставался пустым и диагностика «жду баров N/60» врала
    // ── R307: книга свежести сигналов. Метка канала — последний ЖИВОЙ тик
    //  (в боевом режиме == настенные часы; в прогонах — время прогона). ──
    private val freshness = SignalFreshness()
    private var lastTickNowMs = 0L
    private var anomalyText = ""
    private fun feedNow(): Long =
        if (lastTickNowMs > 0) lastTickNowMs else System.currentTimeMillis()

    fun onCandles5(list: List<Candle>) {
        if (list.isNotEmpty()) { candles5m = list; freshness.touch(SignalKind.BAR_5M, feedNow()) }
    }
    fun onCandles15(list: List<Candle>) {
        if (list.isNotEmpty()) { candles15m = list; freshness.touch(SignalKind.BAR_15M, feedNow()) }
    }
    /** 1-минутные свечи — только для графика в UI (§8: наблюдаемость). */
    fun onCandles1(list: List<Candle>) {
        if (list.size >= 30) { candles1m = list; freshness.touch(SignalKind.BAR_1M, feedNow()) }
    }
    fun onFunding(rate: Double, nextMs: Long) {
        freshness.touch(SignalKind.FUNDING, feedNow())
        // R132 (аудит Д4): paper — честный учёт funding. Скачок nextFundingMs вперёд
        // = прошедшее окно расчётов; лонг платит при rate > 0 (шорт — наоборот).
        // Ставка — та, что действовала ДО обновления (расчётная за прошедшее окно).
        val oldNext = nextFundingMs
        if (config.paperMode && oldNext > 0 && nextMs > oldNext && fundingAppliedForMs < oldNext) {
            pos?.let { p ->
                val px = _state.value.lastPrice.takeIf { it > 0 } ?: p.entry
                val cash = -p.qty * px * fundingRate * (if (p.side == Side.BUY) 1.0 else -1.0)
                fundingTotal += cash
                realizedNet += cash
                ledger = ledger?.recordFunding("paper-$oldNext", cash)
                onEvent("💸 ${config.symbol}: funding-окно прошло — " +
                    (if (cash < 0) "списано" else "начислено") +
                    " ${"%.3f".format(abs(cash))} USDT [сим]")
            }
            fundingAppliedForMs = oldNext
        }
        fundingRate = rate
        if (nextMs > 0) nextFundingMs = nextMs
    }

    /** Фактические funding-начисления Bybit; id окна дедуплицирует повторные сверки. */
    fun applyLiveFunding(records: List<Triple<Long, Double, String>>) {
        val p = pos ?: return
        val current = ledger ?: return
        var next = current
        records.forEach { (ts, amount, sideText) ->
            if (ts < p.openTime) return@forEach
            val sameSide = sideText.isBlank() ||
                (p.side == Side.BUY && sideText.equals("Buy", true)) ||
                (p.side == Side.SELL && sideText.equals("Sell", true))
            if (sameSide) next = next.recordFunding("live-$ts", amount)
        }
        val delta = next.funding - current.funding
        if (delta != 0.0) {
            ledger = next
            fundingTotal += delta
            realizedNet += delta
        }
    }

    // ==================== Главный обработчик тика ====================

    suspend fun onTick(price: Double, spreadPct: Double, now: Long) {
        if (!running) return
        val s = _state.value
        if (s.status != "RUNNING") return
        config.targetPnlUsdt?.let { if (realizedNet >= it) { stop("Целевой ПнЛ $it USDT достигнут"); return } }
        if (spreadPct > 0) lastSpreadPct = spreadPct
        lastTickNowMs = now
        freshness.touch(SignalKind.TICK, now)
        if (spreadPct > 0) freshness.touch(SignalKind.SPREAD, now)
        rollDay(now)
        checkDailyLoss()

        val closed5 = closedCandles(candles5m, now)
        val barTs = closed5.lastOrNull()?.startTime ?: 0L
        val newBar = barTs > 0 && barTs != lastBarTs

        // 0) Новый бар: lastBarTs обновляем ДО сопровождения (кулдауны от текущего бара,
        //    не от предыдущего) и пересчитываем режим ОДИН раз на бар — результат делят
        //    MANAGE и SCAN (P0-12: двойной updateRegime давал метание режимов и
        //    post-factum выходы через секунды после входа)
        if (newBar) {
            lastBarTs = barTs
            if (closed5.size >= 60) refreshBarRegime(closed5, now)
        }

        // 1) Сопровождение pending-лимита и открытой позиции — каждый тик
        pending?.let { managePending(it, price, closed5, now) }
        if (closePending != null) {
            publish("Выход отправлен — жду фактические исполнения биржи", price, now)
            return
        }
        pos?.let { managePosition(it, price, closed5, now) }

        // 2) Новый цикл — только на закрытом баре, во флэте, без pending.
        //    Раньше ветки «нет свечей»/«мало баров» завершали тик молча: бот
        //    «работал» без единой записи о причине. Теперь — троттлированная
        //    диагностика в журнал и UI-статус.
        if (pos == null && pending == null && closePending == null) {
            when {
                closed5.isEmpty() ->
                    diag("WAIT_DATA", 0L, now, "нет данных свечей 5m — загрузка истории…")
                newBar && closed5.size < 60 ->
                    diag("WAIT_BARS", barTs, now,
                        "жду истории закрытых 5m баров: ${closed5.size}/60")
                newBar -> runCycle(closed5, now)
            }
        }
        publish(null, price, now)
    }

    // Режим и признаки текущего бара — вычисляются один раз (refreshBarRegime)
    private var barRegime: ActaRegime.Regime? = null
    private var barFeatures: ActaRegime.Features? = null
    private var lastRegimeCheckBar = 0L
    private var lastRawRegime: ActaRegime.Regime? = null   // сырой режим без гистерезиса (диагностика)
    private var lastScore = 0.0                            // последний консенсус-рейтинг (диагностика)

    private fun refreshBarRegime(closed5: List<Candle>, now: Long) {
        val closed15 = closedCandles(candles15m, now, 900_000L)
        val f = ActaRegime.computeFeatures(closed5, closed15, lastSpreadPct,
            fundingRate, nextFundingMs, now, instrumentRules?.tickSize ?: 0.0) ?: return
        barFeatures = f
        lastRawRegime = ActaRegime.classifyRaw(f)
        // R235 (единая доктрина дирижёр↔бот): холодный старт — прогреваем
        // режимную машину тем же хвостом истории, что прогонял сканер дирижёра
        // (R228). Иначе свежий бот первые бары сидит в «калибровке»/чужом
        // гистерезисе и ветует то, что сканер уже подтвердил (ложный запуск).
        if (regimeStable == null && regimeStableBars == 0 && regimeCand == null) {
            for (idx in (closed5.size - 1 - REGIME_WARMUP_BARS).coerceAtLeast(0)
                until closed5.size - 1) {
                val barNow = closed5[idx].startTime + BAR_MS
                val c15h = closed15.filter { it.startTime + 900_000L <= barNow }
                val fh = ActaRegime.computeFeatures(closed5.subList(0, idx + 1), c15h,
                    lastSpreadPct, fundingRate, nextFundingMs, barNow,
                    instrumentRules?.tickSize ?: 0.0) ?: break
                updateRegime(fh)
            }
        }
        barRegime = updateRegime(f)
        lastRegimeCheckBar = f.barTs
    }

    // ==================== Цикл: SCAN → GATE → SIGNAL → RISK → EXECUTE ====================

    private suspend fun runCycle(closed5: List<Candle>, now: Long) {
        val barTs = closed5.last().startTime
        // Этап 0 (реанимация): вызревшие образцы самоаудита оцениваем по новым барам
        signalAudit.evaluate(closed5)?.let { rep ->
            val emit = onContourEvent ?: { t, x, _ -> onEvent("📋 ${config.symbol}: $x") }
            emit("САМОАУДИТ", rep, null)
        }
        val brainPlan = plan
        if (brainPlan == null && config.id.startsWith("brain-")) {
            return reject("LEGACY_RECOVERY", null, barTs,
                "legacy-кампания: только сопровождение открытой позиции, новый вход без плана мозга запрещён")
        }
        if (brainPlan != null) {
            val f = barFeatures?.takeIf { it.barTs == barTs }
            if (f == null) return reject("WAIT_DATA", null, barTs, "план мозга ждёт свежие признаки исполнения")
            if (rejectUnsafeEntry(f, closed5, now)) return
            if (now > brainPlan.expiresMs)
                return reject("PLAN_EXPIRED", f, barTs, "срок alpha-решения мозга истёк — новый вход запрещён")
            // Мозг уже выбрал режим, сторону, score и EV. Здесь только свежесть, риск и исполнимость.
            tryEnter(brainPlan.dir, brainPlan.score, f, brainPlan.stopPct, brainPlan.tp1Pct,
                (2.0 * brainPlan.stopPct).coerceAtLeast(brainPlan.tp1Pct), brainPlan.module,
                regimeStable ?: ActaRegime.Regime.CHOP, now, price = f.price)
            return
        }
        // Признаки/режим уже посчитаны на этом баре в onTick (один пересчёт на бар).
        // Раньше null признаков завершал цикл молча — ни журнала, ни статуса.
        val f = barFeatures?.takeIf { it.barTs == barTs } ?: run {
            val closed15 = closedCandles(candles15m, now, 900_000L)
            ActaRegime.computeFeatures(closed5, closed15, lastSpreadPct,
                fundingRate, nextFundingMs, now, instrumentRules?.tickSize ?: 0.0)
        } ?: run {
            diag("NO_DATA", barTs, now,
                "признаки недоступны: ADX/ATR/BB не посчитаны (${closed5.size} баров)")
            return
        }

        if (rejectUnsafeEntry(f, closed5, now)) return

        val closed15 = closedCandles(candles15m, now, 900_000L)

        // SQUEEZE-счётчик ведём по сырому признаку (независимо от гистерезиса режима)
        val wasSqueeze = squeezeBars
        if (f.bbwPctl < 20) squeezeBars++  // сброс после обработки release-бара ниже

        // --- вето верхнего уровня (§7) ---
        val regime = barRegime?.takeIf { barFeatures?.barTs == barTs } ?: updateRegime(f)
        lastRawRegime = ActaRegime.classifyRaw(f)
        // Консенсус-рейтинг считаем один раз на бар — и для сигнала, и для диагностики
        val score = ScalpSignals.evaluate(closed5, 0.0)?.score ?: 0.0
        lastScore = score
        signalAudit.onBar(barTs, score, f.price, f.atrPct)   // Этап 0: образец для самоаудита
        if (regime == ActaRegime.Regime.CHOP || regime == ActaRegime.Regime.HIGH_RISK)
            return reject("VETO_REGIME", f, barTs,
                if (regime == ActaRegime.Regime.CHOP) chopVetoReason(f)
                else hrVetoReason(f))

        // --- SIGNAL по модулю режима (§4) ---
        when (regime) {
            ActaRegime.Regime.TREND_UP, ActaRegime.Regime.TREND_DOWN -> {
                val dir = trendSignal(score, regime, barTs)
                if (dir == 0) {
                    if (squeezeBars > 0 && f.bbwPctl >= 20) squeezeBars = 0
                    return reject("NO_SIGNAL", f, barTs,
                        "рейтинг ${"%+.2f".format(score)} при пороге ±${"%.2f".format(params.thrIn)}")
                }
                // Этап 1 (реанимация): импульс обязан быть подтверждён объёмом
                if (f.volRatio < ActaRevival.MIN_VOL_RATIO)
                    return reject("VETO_VOLUME", f, barTs,
                        "объём ${"%.2f".format(f.volRatio)}× < ${"%.1f".format(ActaRevival.MIN_VOL_RATIO)}× " +
                        "SMA20 — импульс не подтверждён")
                // Этап 1: направление — от старшего ТФ (15m); ScalpSignals — только тайминг
                val imp = ActaRevival.seniorImpulse(closed15)
                if (imp == 0)
                    return reject("VETO_SENIOR", f, barTs,
                        "старший ТФ (15m): EMA20/EMA50 без согласованного направления — вход запрещён")
                if (imp != dir)
                    return reject("VETO_SENIOR", f, barTs,
                        "старший ТФ (15m) против входа (${if (imp > 0) "импульс ↑" else "импульс ↓"}) — запрещено")
                val stopPct = STOP_ATR * f.atrPct
                val tp1Pct = TP1_ATR * f.atrPct
                val targetPct = 2.0 * stopPct   // остаток собирает трейлинг, цель — ориентир ≥2R
                // P1-3: тренд при CHOP≥45 (шумная микроструктура) — пониженный размер
                val riskMult = if (f.chop >= 45) 0.5 else 1.0
                tryEnter(dir, score, f, stopPct, tp1Pct, targetPct, "TREND", regime, now,
                    price = f.price, riskMult = riskMult)
            }
            ActaRegime.Regime.SQUEEZE -> {
                // Модуль «взведён» (§4.2): ждём расширения BBW после ≥8 баров сжатия
                if (f.bbwPctl < 20) {
                    return reject("NO_SIGNAL", f, barTs, "сжатие BBW держится ${squeezeBars} бар(ов) — ждём пробоя")
                }
                val last = closed5.last()
                val dir = when {
                    wasSqueeze < 8 -> { squeezeBars = 0; 0 }
                    last.close > f.bbUpper -> 1
                    last.close < f.bbLower -> -1
                    else -> { squeezeBars = 0; 0 }
                }
                if (dir == 0) return reject("NO_SIGNAL", f, barTs, "расширение BBW без закрытия за полосой")
                val bodyOk = ActaRegime.bodyFraction(last) >= 0.60
                val volOk = f.volRatio >= 1.5
                val agrees = if (dir > 0) score > THR_OUT else score < -THR_OUT
                if (!bodyOk || !volOk || !agrees) {
                    squeezeBars = 0
                    return reject("NO_SIGNAL", f, barTs,
                        "фильтры пробоя: тело ${"%.0f".format(ActaRegime.bodyFraction(last) * 100)}% " +
                        "(≥60), объём ×${"%.1f".format(f.volRatio)} (≥1.5), скоринг ${"%+.2f".format(score)}")
                }
                squeezeBars = 0
                val halfWidthPct = (f.bbUpper - f.bbMid) / f.price * 100
                val midDistPct = abs(f.price - f.bbMid) / f.price * 100
                val stopPct = minOf(midDistPct, STOP_ATR * f.atrPct).coerceAtLeast(RANGE_STOP_ATR * f.atrPct)
                val tp1Pct = TP1_ATR * f.atrPct
                val targetPct = 2.0 * halfWidthPct   // цель = 2× полуширины squeeze (RR≈2:1)
                tryEnter(dir, score, f, stopPct, tp1Pct, targetPct, "BREAKOUT", regime, now, price = f.price)
            }
            ActaRegime.Regime.RANGE -> {
                if (!config.rangeModuleOn)
                    return reject("VETO_REGIME", f, barTs, "RANGE-модуль выключен (§4.3 — по умолчанию)")
                if (f.minutesToFunding in 0..30)
                    return reject("VETO_REGIME", f, barTs, "RANGE: funding-окно ≤30 мин")
                // P1-11: вход только при |score| ≥ thrIn и знаковом согласии с направлением
                // (убран «ЛОНГ по умолчанию»: вход при рейтинге +0.07 был без сигнала)
                val preferShort = f.fundingRate > 0.0005
                val preferLong = f.fundingRate < -0.0005
                val scoreDir = if (score >= params.thrIn) 1 else if (score <= -params.thrIn) -1 else 0
                val dir = when {
                    preferShort && scoreDir < 0 -> -1
                    preferLong && scoreDir > 0 -> 1
                    !preferShort && !preferLong -> scoreDir
                    else -> 0   // funding-приоритет без подтверждения скорингом — не входим
                }
                if (dir == 0) return reject("NO_SIGNAL", f, barTs,
                    "RANGE: рейтинг ${"%+.2f".format(score)} не подтверждает направление " +
                    "(нужен |score| ≥ ${"%.2f".format(params.thrIn)} и знаковое согласие)")
                val limitPrice = if (dir > 0) f.bbLower - 0.1 * f.atrAbs else f.bbUpper + 0.1 * f.atrAbs
                val stopPct = RANGE_STOP_ATR * f.atrPct + abs(f.price - limitPrice) / f.price * 100
                // P1-11: цель и TP1 — середина BB; инвариант target ≥ 1.5×stop, иначе отказ
                val targetPct = abs(f.bbMid - limitPrice) / limitPrice * 100
                if (targetPct < 1.5 * stopPct)
                    return reject("NO_SIGNAL", f, barTs,
                        "RANGE: цель ${"%.2f".format(targetPct)}% < 1.5× стопа " +
                        "${"%.2f".format(stopPct)}% — R:R против нас, вход запрещён")
                // R276: направление входа — всегда исходный сигнал;
                // боты мозга RANGE не запускают (rangeModuleOn=false)
                tryEnter(dir, score, f, stopPct, targetPct, targetPct, "RANGE",
                    regime, now, price = f.price, limitOverride = limitPrice)
            }
            else -> {}
        }
    }

    /** Общий защитный контур входа: мозг владеет alpha, но не отменяет риск-запреты. */
    private fun rejectUnsafeEntry(f: ActaRegime.Features, closed5: List<Candle>, now: Long): Boolean {
        val barTs = f.barTs
        freshness.veto(SignalFreshness.ENTRY_KINDS, now)?.let {
            reject("VETO_FRESH", f, barTs, it); return true
        }
        historyGap(closed5)?.let {
            reject("VETO_FRESH", f, barTs, it); return true
        }
        ActaAnomalyRadar.assess(candles1m, lastSpreadPct, fundingRate,
            closed5.last().close, now).let { v ->
            anomalyText = if (v.danger) v.text else ""
            if (v.danger) { reject("VETO_ANOMALY", f, barTs, v.text); return true }
        }
        if (haltDay || portfolioHalt) {
            reject("HALT_DAY", f, barTs, "дневной лимит убытка"); return true
        }
        if (portfolioOpenCount >= 3) {
            reject("VETO_PORTFOLIO", f, barTs, "открыто ≥3 циклов"); return true
        }
        // Этап 3 (реанимация): после серии стопов не входим в раздутую волатильность
        if (stopsStreak >= ActaRevival.STOP_STREAK_FOR_BAN && f.atrPctl > ActaRevival.ATR_PCTL_BAN) {
            reject("VETO_VOLA", f, barTs,
                "после ${stopsStreak} стопов подряд ATR-pctl ${"%.0f".format(f.atrPctl)} > " +
                "${"%.0f".format(ActaRevival.ATR_PCTL_BAN)} — вход запрещён")
            return true
        }
        if (now < quarantineUntil) {
            reject("VETO_COOLDOWN", f, barTs,
                "карантин до ${timeStr(quarantineUntil)} (EV<0 на $EV_WINDOW циклах)"); return true
        }
        if (barTs <= cooldownUntilBar) {
            reject("VETO_COOLDOWN", f, barTs,
                "кулдаун ${(cooldownUntilBar - barTs) / BAR_MS + 1} бар(ов)"); return true
        }
        return false
    }

    /** Гистерезис режима (§3, обновлён в 3.3.1): 2 бара на смену;
     *  HIGH_RISK: мгновенно при всплеске ATR (жёсткий), 2 бара подряд при шуме спреда/funding
     *  (мягкий); выход — 3 нормальных бара. Мягкий HIGH_RISK ветирует только входы. */
    private fun updateRegime(f: ActaRegime.Features): ActaRegime.Regime {
        val raw = ActaRegime.classifyRaw(f)
        if (raw == ActaRegime.Regime.HIGH_RISK) {
            val trig = ActaRegime.highRiskTrigger(f) ?: "atr"
            val hard = trig == "atr"
            if (regimeStable == ActaRegime.Regime.HIGH_RISK) {
                if (hard) hrHard = true
                hrSoftBars = 0
                regimeStableBars++; regimeCand = null; regimeCandBars = 0
                return ActaRegime.Regime.HIGH_RISK
            }
            if (hard) hrSoftBars = 0 else hrSoftBars++
            if (hard || hrSoftBars >= 2) {
                hrHard = hard
                hrOrigin = ActaRegime.hrReasonText(trig, f)   // R166 (П2): исходная причина
                onEvent("⛔ ${config.symbol}: режим HIGH_RISK " +
                    "(${ActaRegime.hrReasonText(trig, f)}) — входы запрещены")
                regimeStable = ActaRegime.Regime.HIGH_RISK
                regimeStableBars++; regimeCand = null; regimeCandBars = 0
                return ActaRegime.Regime.HIGH_RISK
            }
            // мягкий триггер не подтверждён вторым баром — держим прежний режим
            regimeStableBars++
            return regimeStable ?: ActaRegime.Regime.CHOP
        }
        hrSoftBars = 0
        if (raw == regimeStable) {
            regimeStableBars++; regimeCand = null; regimeCandBars = 0
            return regimeStable!!
        }
        if (raw == regimeCand) regimeCandBars++ else { regimeCand = raw; regimeCandBars = 1 }
        val need = if (regimeStable == ActaRegime.Regime.HIGH_RISK) 3 else 2
        if (regimeCandBars >= need) {
            val old = regimeStable
            regimeStable = raw; regimeStableBars = 1; regimeCand = null; regimeCandBars = 0
            hrHard = false
            hrOrigin = null   // R166 (П2)
            // R85 (Б5): карантин EV<0 снимается досрочно при подтверждённой смене режима
            if (quarantineUntil > 0) {
                quarantineUntil = 0
                onEvent("✅ ${config.symbol}: режим сменился на ${raw.ru} — " +
                    "карантин EV<0 снят досрочно (R85)")
            }
            if (old != null)
                onEvent("🧭 ${config.symbol}: режим ${old.ru} → ${raw.ru} " +
                    "(ADX ${"%.0f".format(f.adx)}, CHOP ${"%.0f".format(f.chop)}, " +
                    "BBW-pctl ${"%.0f".format(f.bbwPctl)})")
        } else regimeStableBars++
        return regimeStable ?: ActaRegime.Regime.CHOP
    }

    /** R166 (П2): честная причина HIGH_RISK-вето. Пока триггер жив — числа
     *  текущего бара; на гистерезисе (3 нормальных бара на выход) — исходная
     *  причина + обратный отсчёт вместо ложного «перцентиль 76 > 95» (аудит
     *  журнала 13.09: вето с перцентилем 30–84 выглядело как баг триггера). */
    private fun hrVetoReason(f: ActaRegime.Features): String {
        val trig = ActaRegime.highRiskTrigger(f)
        if (trig != null) return "высокий риск: " + ActaRegime.hrReasonText(trig, f)
        val left = (3 - regimeCandBars).coerceAtLeast(1)
        return "высокий риск держится гистерезисом (было: " + (hrOrigin ?: "—") +
            "); выход через " + left + " норм. бар(ов); текущие: ATR-pctl " +
            "${"%.0f".format(f.atrPctl)}, спред ${"%.3f".format(f.spreadPct)}%"
    }

    /** R166 (П2): честная причина CHOP-вето — различает пилу (CHOP > 66),
     *  отсутствие направления (слабый ADX / нейтральная EMA50) и удержание
     *  режима гистерезисом; устраняет ложные «пила (CHOP 16)» при тренде. */
    private fun chopVetoReason(f: ActaRegime.Features): String {
        val raw = lastRawRegime
        if (raw != null && raw != ActaRegime.Regime.CHOP) {
            val left = (2 - regimeCandBars).coerceAtLeast(1)
            return "режим CHOP удерживается гистерезисом (текущие: CHOP " +
                "${"%.0f".format(f.chop)}, ADX ${"%.0f".format(f.adx)}; сырой режим " +
                raw.ru + "; выход через " + left + " бар(ов))"
        }
        return when {
            f.chop > ActaRegime.CHOP_HARD -> "пила (CHOP ${"%.0f".format(f.chop)})"
            f.adx <= ActaRegime.TREND_ADX_MIN -> "нет направления (ADX " +
                "${"%.0f".format(f.adx)} ≤ 20, CHOP ${"%.0f".format(f.chop)})"
            else -> "тренд без направления EMA50 (ADX ${"%.0f".format(f.adx)}, " +
                "CHOP ${"%.0f".format(f.chop)})"
        }
    }

    /** Гистерезис сигнала (§4.1): вход при |score|>thr_in, flip — после нейтрализации. */
    private fun trendSignal(score: Double, regime: ActaRegime.Regime, barTs: Long): Int {
        if (abs(score) < THR_OUT) {
            if (prevSignal != 0) {
                flipCooldownUntilBar = barTs + FLIP_COOLDOWN_BARS * BAR_MS
                prevSignal = 0
            }
            return 0
        }
        val dir = if (regime == ActaRegime.Regime.TREND_UP) 1 else -1
        if (dir > 0 && score > params.thrIn) {
            if (prevSignal < 0 && barTs < flipCooldownUntilBar) return 0
            prevSignal = 1; return 1
        }
        if (dir < 0 && score < -params.thrIn) {
            if (prevSignal > 0 && barTs < flipCooldownUntilBar) return 0
            prevSignal = -1; return -1
        }
        return 0
    }

    /**
     * RISK SIZING + EV-гейт + EXECUTE (§6): объём от риска и стопа;
     * maker-first post-only лимит у микроструктуры (живёт ≤2 баров).
     */
    private suspend fun tryEnter(
        dir: Int, score: Double, f: ActaRegime.Features,
        stopPct: Double, tp1Pct: Double, targetPct: Double,
        module: String, regime: ActaRegime.Regime, now: Long,
        price: Double, limitOverride: Double? = null, riskMult: Double = 1.0,
    ) {
        val barTs = f.barTs
        val side = if (dir > 0) Side.BUY else Side.SELL
        // R164 (Э4/З2): след сделки — сигнал с причиной и ЧЕСТНЫМ R:R (реанимация
        // Этап 0): исполняемое отношение — TP1/стоп; targetPct — лишь ориентир
        // трейлинга и в R:R больше не подставляется (ложное «1:2,00» в журнале)
        onContourEvent?.invoke("СИГНАЛ",
            (if (dir > 0) "ЛОНГ" else "ШОРТ") + " · " + module + " · счёт " + "%.2f".format(score) +
            " · R:R(TP1/стоп) 1:" + "%.2f".format(if (stopPct > 0) tp1Pct / stopPct else 0.0) +
            " · ориентир трейлинга 1:" + "%.2f".format(if (stopPct > 0) targetPct / stopPct else 0.0), null)
        // R164 (Э2): вето занятости перед каждым входом — открытую сделку не трогаем,
        // она идёт до штатного стопа/тейка; новых входов на занятой монете нет
        occupancyVeto?.invoke()?.let { who ->
            onContourEvent?.invoke("ВЕТО", "монета занята (" + who + ") — вход запрещён", null)
            return reject("VETO_OCCUPIED", f, barTs, "монета занята (" + who + ") — R164")
        }

        // Для brain-плана геометрия уже утверждена мозгом; informational target не является TP2.
        if (plan == null && targetPct < 1.5 * stopPct) {
            return reject("NO_SIGNAL", f, barTs,
                "инвариант R:R: цель ${"%.2f".format(targetPct)}% < 1.5× стопа " +
                "${"%.2f".format(stopPct)}% — вход запрещён")
        }

        // EV-гейт (§6, переработан R85/Б1 по «Анализ АЦТА» §2): прежний множитель 2×
        // издержек при ATR 5m < ~0.11% запирал ВЕСЬ спокойный рынок (перманентное
        // FEES_GT_EDGE часами). Теперь вето только при заведомо убыточном круге
        // (эдж < 1× издержек); 1× ≤ эдж < 1.5× — мягкий режим: половинный размер
        // с записью в журнал. Круг — maker/тейкер-вход + taker-выход; без live-ставок —
        // запас 25% (fallback VIP0 занижен, P1-12). Эдж — ПЛАНОВАЯ ЦЕЛЬ позиции (P1-12).
        // R85 (Б4): при тейкер-эскалации (после 2 NO_FILL) вход считается по тейкер-ставке.
        // R132 (аудит Д1): kill-switch «ТОЛЬКО MAKER» РЕАЛЬНО запрещает эскалацию
        // тейкером (раньше текст события лгал — эскалация срабатывала): вместо
        // market-входа — длинная пауза и возврат к maker-политике
        if (makerOnlyMode && noFillStreak >= NO_FILL_TAKER_AFTER) {
            noFillStreak = 0
            cooldownUntilBar = f.barTs + COOLDOWN_AFTER_STOP * BAR_MS
            onEvent("🧯 ${config.symbol}: режим ТОЛЬКО MAKER — эскалация тейкером " +
                "ЗАПРЕЩЕНА (комиссии >20% валового плюса); пауза $COOLDOWN_AFTER_STOP баров")
            return reject("NO_FILL", f, f.barTs,
                "maker-only: тейкер-эскалация запрещена kill-switch'ем")
        }
        val takerAttempt = noFillStreak >= NO_FILL_TAKER_AFTER
        // Несуществующий TP2 не входит в EV. Для brain используется тот же fee/cost snapshot,
        // который прошёл сканер; второй независимый EV-гейт здесь не создаётся.
        val edgePct = plan?.tp1Pct ?: tp1Pct
        val entryFeeRate = if (takerAttempt) takerFeeRate else makerFeeRate
        var costPct = plan?.costPct ?: ((entryFeeRate + takerFeeRate) * 100 + lastSpreadPct + PAPER_SLIPPAGE_PCT)
        if (plan == null && !feeRatesLive) costPct *= 1.25
        if (plan == null && actaEvGate(edgePct, costPct) == 0) {
            return reject("FEES_GT_EDGE", f, barTs,
                "эдж TP1 ${"%.2f".format(edgePct)}% < издержек ${"%.2f".format(costPct)}% " +
                "(ATR ${"%.3f".format(f.atrPct)}%) — комиссии заведомо не окупаются")
        }
        // Этап 2 (реанимация) + аудит Решение 4: единый fee-пол — эдж TP1 должен
        // покрывать 4×(maker+taker); ниже пола круг убыточен при любом винрейте.
        // Для brain-плана пол прошит на сканере (тот же ActaRevival) — здесь не дублируем.
        if (plan == null) {
            val feeFloor = ActaRevival.feeFloorPct(entryFeeRate, takerFeeRate)
            if (edgePct < feeFloor) {
                return reject("FEES_GT_EDGE", f, barTs,
                    "эдж TP1 ${"%.2f".format(edgePct)}% < fee-пола ${"%.2f".format(feeFloor)}% " +
                    "(4×(maker+taker), ATR ${"%.3f".format(f.atrPct)}%) — экономика круга отрицательна")
            }
        }
        // R85 (Б1): мягкий режим низкой волатильности — половинный размер
        val volSoftMult = if (plan == null && actaEvGate(edgePct, costPct) == 1) 0.5 else 1.0
        val softNote = if (volSoftMult < 1.0)
            "; низкая волатильность — вход уменьшен ×0.5 (эдж < 1.5× издержек)" else ""

        // P0-10: сайзинг от доли движка equity/N_ACTIVE (кошелёк общий, каждый движок
        // не вправе сайзить от полного депозита)
        val equity = if (equityUsdt > 0) equityUsdt else PAPER_DEFAULT_EQUITY
        val shareEquity = equity / activeEnginesCount.coerceAtLeast(1)
        var notional = shareEquity * params.riskPct * riskMult * volSoftMult / (stopPct / 100)
        notional = notional.coerceAtMost(shareEquity * MAX_NOTIONAL_X_EQUITY)
        var effLev = notional / shareEquity
        if (effLev > MAX_EFF_LEVERAGE) {
            notional = shareEquity * MAX_EFF_LEVERAGE
            effLev = MAX_EFF_LEVERAGE
        }
        // Портфельный кап: суммарный номинал всех циклов ≤ 3× equity кошелька
        val portfolioRoom = equity * PORTFOLIO_MAX_NOTIONAL_X - portfolioOpenNotional
        if (portfolioRoom <= 0) {
            return reject("VETO_PORTFOLIO", f, barTs,
                "портфельный лимит номинала ${PORTFOLIO_MAX_NOTIONAL_X.toInt()}× equity исчерпан " +
                "(открыто ${"%.0f".format(portfolioOpenNotional)} USDT)")
        }
        if (notional > portfolioRoom) notional = portfolioRoom
        if (!config.paperMode) {
            val r = instrumentRules
            if (r == null) { onEvent("⚠ ${config.symbol}: нет спецификации инструмента"); return }
            if (notional < r.minNotionalValue || notional / price < r.minOrderQty) {
                return reject("NO_TRADE", f, barTs,
                    "номинал ${"%.2f".format(notional)} USDT ниже минимума Bybit " +
                    "(${trimNum(r.minNotionalValue)} USDT) — увеличьте депозит или риск%/цикл")
            }
        } else if (notional < 5) {
            return reject("NO_TRADE", f, barTs, "номинал ${"%.2f".format(notional)} USDT ниже минимума 5")
        }

        // R85 (Б4): после 2 подряд NO_FILL — третья попытка ТЕЙКЕРОМ (market),
        // затем кулдаун 5 баров. Прежняя эскалация сдвигала лимит лишь на 1 тик —
        // в тренде бот бесконечно «не догонял» рынок («Анализ АЦТА» §5).
        if (takerAttempt) {
            noFillStreak = 0
            cooldownUntilBar = barTs + COOLDOWN_AFTER_CLOSE * BAR_MS
            val tCycleId = plan?.cycleId ?: "C${++cycleSeq}"
            if (config.paperMode) {
                // R368: тейкер-эскалация — через единый закон SIM-исполнения
                val fillPrice = SimFillModel.takerFill(dir > 0, price).price
                onEvent("📥 ${config.symbol}: $NO_FILL_TAKER_AFTER NO_FILL подряд — эскалация: " +
                    "ТЕЙКЕР-${if (dir > 0) "ЛОНГ" else "ШОРТ"} @ ~${fmt(fillPrice)} ($module, " +
                    "рейтинг ${"%+.2f".format(score)})$softNote; кулдаун $COOLDOWN_AFTER_CLOSE баров")
                fillPosition(ActaPending(
                    side = side, limitPrice = fillPrice, qty = notional / fillPrice,
                    placedBarTs = barTs, placedMs = now,
                    stopPct = stopPct, tp1Pct = tp1Pct, targetPct = targetPct,
                    atrPctEntry = plan?.atrPct ?: f.atrPct, atrAbsEntry = f.atrAbs,
                    module = module, regime = plan?.regime ?: regime.code, score = score,
                    cycleId = tCycleId, taker = true), fillPrice, now, maker = false)
            } else {
                val r = instrumentRules
                if (r == null) { onEvent("⚠ ${config.symbol}: нет спецификации инструмента"); return }
                val qtyText = BybitApi.formatByStep(notional / price, r.qtyStep)
                runCatching { api.setLeverage(config.symbol, ceil(effLev).toInt().coerceIn(1, 100)) }
                try {
                    val oid = api.placeMarketOrder(config.symbol, side, qtyText, null, null,
                        orderLinkId = orderLinkId(tCycleId, "E"))
                    pending = ActaPending(
                        side = side, limitPrice = price,
                        qty = qtyText.toDoubleOrNull() ?: (notional / price),
                        placedBarTs = barTs, placedMs = now, orderId = oid,
                        stopPct = stopPct, tp1Pct = tp1Pct, targetPct = targetPct,
                        atrPctEntry = plan?.atrPct ?: f.atrPct, atrAbsEntry = f.atrAbs,
                        module = module, regime = plan?.regime ?: regime.code, score = score,
                        cycleId = tCycleId, taker = true, orderLinkId = orderLinkId(tCycleId, "E"))
                    onEvent("📥 ${config.symbol}: $NO_FILL_TAKER_AFTER NO_FILL подряд — эскалация: " +
                        "ТЕЙКЕР-market ${if (dir > 0) "ЛОНГ" else "ШОРТ"} $qtyText ($module)$softNote; " +
                        "кулдаун $COOLDOWN_AFTER_CLOSE баров — ждём подтверждения биржи")
                } catch (e: Exception) {
                    onEvent("⚠ ${config.symbol}: тейкер-ордер отклонён (${e.message}) — NO_FILL")
                    telemetry("NO_FILL", f, "", module, 0.0)
                }
            }
            return
        }
        val limitPrice = limitOverride ?: run {
            // maker-first: лонг — у верха бида, шорт — у низа аска (§4.1)
            val half = if (lastSpreadPct > 0) lastSpreadPct / 2 else 0.01
            if (dir > 0) price * (1 - half / 100) else price * (1 + half / 100)
        }
        val cycleId = plan?.cycleId ?: "C${++cycleSeq}"
        pending = ActaPending(
            side = side, limitPrice = limitPrice, qty = notional / limitPrice,
            placedBarTs = barTs, placedMs = now,
            stopPct = stopPct, tp1Pct = tp1Pct, targetPct = targetPct,
            atrPctEntry = plan?.atrPct ?: f.atrPct, atrAbsEntry = f.atrAbs,
            module = module, regime = plan?.regime ?: regime.code, score = score, cycleId = cycleId,
            orderLinkId = orderLinkId(cycleId, "E"),
        )
        if (!config.paperMode) {
            val r = instrumentRules!!
            val qtyText = BybitApi.formatByStep(pending!!.qty, r.qtyStep)
            runCatching { api.setLeverage(config.symbol, ceil(effLev).toInt().coerceIn(1, 100)) }
            try {
                val oid = api.placeLimitPostOnly(config.symbol, side, qtyText, limitPrice, r.tickSize,
                    orderLinkId = pending!!.orderLinkId)
                pending = pending!!.copy(orderId = oid, qty = qtyText.toDoubleOrNull() ?: pending!!.qty)
                onEvent("📥 ${config.symbol}: post-only ${if (dir > 0) "ЛОНГ" else "ШОРТ"} " +
                    "${trimNum(pending!!.qty)} @ ${fmt(limitPrice)} ($module, рейтинг ${"%+.2f".format(score)}); " +
                    "стоп −${"%.2f".format(stopPct)}%, TP1 +${"%.2f".format(tp1Pct)}%, " +
                    "риск ${"%.2f".format(params.riskPct * 100)}% депозита$softNote — ждём maker-исполнения ≤2 баров")
            } catch (e: Exception) {
                onEvent("⚠ ${config.symbol}: лимит отклонён биржей (${e.message}) — NO_FILL")
                telemetry("NO_FILL", f, "", module, 0.0)
                pending = null
                noFillStreak++
            }
        } else {
            onEvent("📥 ${config.symbol}: post-only ${if (dir > 0) "ЛОНГ" else "ШОРТ"} " +
                "${trimNum(pending!!.qty)} @ ${fmt(limitPrice)} ($module, рейтинг ${"%+.2f".format(score)}); " +
                "стоп −${"%.2f".format(stopPct)}%, TP1 +${"%.2f".format(tp1Pct)}%$softNote — симуляция maker-входа")
        }
    }

    private fun orderLinkId(cycleId: String, role: String): String =
        ("AC-" + abs(config.id.hashCode()).toString(36) + "-" + cycleId + "-" + role).take(36)

    // ==================== EXECUTE: сопровождение maker-лимита ====================

    private suspend fun managePending(p: ActaPending, price: Double, closed5: List<Candle>, now: Long) {
        val barTs = closed5.lastOrNull()?.startTime ?: 0L
        // Истёк срок maker-ордера: 2 бара (§4.1: рынок не догоняем).
        // R85 (Б4): к тейкер-пендингу не применяется — его жизненный цикл ведёт
        // менеджер (confirmPendingLive/failPendingLive по сверке позиций/ордеров).
        val expired = !p.taker &&
            (barTs > p.placedBarTs + BAR_MS || now - p.placedMs > 2 * BAR_MS + 30_000)
        if (expired) {
            if (!config.paperMode) {
                if (p.orderId.isNotEmpty()) runCatching { api.cancelOrder(config.symbol, p.orderId) }
                // Live pending снимает только менеджер после executions: частичный вход нельзя потерять.
                onEvent("⌛ ${config.symbol}: срок maker-лимита истёк, остаток отменён — жду итоговую сверку executions")
                return
            }
            onEvent("⌛ ${config.symbol}: maker-лимит не взят за 2 бара — отменён (NO_FILL, рынок не догоняем)")
            telemetry("NO_FILL", null, p, p.module, 0.0)
            pending = null
            noFillStreak++
            cooldownUntilBar = barTs + COOLDOWN_AFTER_CLOSE * BAR_MS
            return
        }
        // Исполнение: цена прошла сквозь лимит (консервативная модель §6)
        val filled = SimFillModel.crossed(p.side == Side.BUY, p.limitPrice, price)
        if (!filled) return
        if (config.paperMode) {
            // R368: единый закон — лимит, проколотый гэпом дальше буфера,
            // исполняется по рынку с тейкер-экономикой (паритет R296), а не по
            // протухшему лимиту; обычная проторговка — по лимиту (мейкер).
            val fill = SimFillModel.limitFill(p.side == Side.BUY, p.limitPrice, price)
            fillPosition(p, fill.price, now, maker = fill.isMaker)
        }
        // live: факт исполнения подтверждает менеджер сверкой позиций (checkPendingLive)
    }

    /** Частичный entry виден в UI, но не попадает в ledger до окончательной сверки ордера. */
    fun markPendingPartial(qty: Double) {
        val p = pending ?: return
        if (qty > 0) pending = p.copy(executedQty = qty.coerceAtMost(p.qty))
        publish("Вход исполняется частично: ${"%.6f".format(qty)} из ${"%.6f".format(p.qty)}")
    }

    /** Подтверждение входа только фактическими executions нашего orderLinkId и стороны. */
    suspend fun confirmPendingLiveFills(fills: List<BybitApi.ExecutionInfo>, actualQty: Double, now: Long) {
        val p = pending ?: return
        if (fills.isEmpty() || actualQty <= 0) return
        val valid = fills.all {
            it.side == p.side && it.qty > 0 && it.price > 0 &&
                (p.orderLinkId.isBlank() || it.orderLinkId == p.orderLinkId)
        }
        if (!valid) {
            onEvent("⚠ ${config.symbol}: вход не подтверждён — fills не принадлежат ордеру/стороне")
            return
        }
        val filledQty = fills.sumOf { it.qty }
        if (filledQty <= 0 || kotlin.math.abs(actualQty - filledQty) > 1e-8) {
            onEvent("⚠ ${config.symbol}: вход не подтверждён — объём fills не сходится с позицией")
            return
        }
        val vwap = fills.sumOf { it.qty * it.price } / filledQty
        fillPosition(p.copy(qty = actualQty), vwap, now, maker = !p.taker, entryFills = fills)
    }

    /** Legacy API оставлен для совместимости; без fills такой вход не используется для обучения. */
    suspend fun confirmPendingLive(avgPrice: Double, now: Long) {
        val p = pending ?: return
        fillPosition(p, avgPrice, now, maker = !p.taker, trusted = false)
    }

    /** Менеджер (live): ордера нет ни в активных, ни в позиции → отказ биржи. */
    fun failPendingLive(reason: String) {
        val p = pending ?: return
        onEvent("⚠ ${config.symbol}: ${if (p.taker) "тейкер" else "maker"}-ордер не исполнен ($reason) — NO_FILL")
        telemetry("NO_FILL", null, p, p.module, 0.0)
        pending = null
        noFillStreak++
    }

    private suspend fun fillPosition(
        p: ActaPending,
        fillPrice: Double,
        now: Long,
        maker: Boolean,
        entryFills: List<BybitApi.ExecutionInfo> = emptyList(),
        trusted: Boolean = true,
    ) {
        var cycleLedger = ActaCycleLedger(
            decisionId = plan?.decisionId ?: "", cycleId = p.cycleId, symbol = config.symbol,
            side = p.side, trusted = trusted && (config.paperMode || entryFills.isNotEmpty()))
        if (entryFills.isNotEmpty()) {
            entryFills.forEach { f -> cycleLedger = cycleLedger.recordEntry(f.execId, f.qty, f.price, f.fee) }
        } else {
            val estimatedFee = p.qty * fillPrice * (if (maker) makerFeeRate else takerFeeRate)
            cycleLedger = cycleLedger.recordEntry("entry-${p.cycleId}", p.qty, fillPrice, estimatedFee)
        }
        val fee = cycleLedger.entryFees
        ledger = cycleLedger
        feesTotal += fee
        realizedNet -= fee // входная комиссия — часть полного нетто, ровно один раз
        if (maker) makerEntries++ else takerEntries++
        pos = ActaPosition(
            side = p.side, qty = p.qty, qty0 = p.qty, entry = fillPrice,
            openTime = entryFills.minOfOrNull { it.execTimeMs } ?: now, entryBarTs = p.placedBarTs,
            atrPctEntry = p.atrPctEntry, atrAbsEntry = p.atrAbsEntry,
            stopPct = p.stopPct, tp1Pct = p.tp1Pct, targetPct = p.targetPct,
            trailPct = (plan?.trailMult ?: params.trailMult) * p.atrPctEntry,
            peak = fillPrice, module = p.module, regime = p.regime, score = p.score,
            entryMaker = maker, feesPaid = fee, cycleId = p.cycleId,
        )
        pending = null
        externalCloseSinceMs = 0L
        lastReject = ""
        noFillStreak = 0
        lastRegimeCheckBar = maxOf(lastRegimeCheckBar, p.placedBarTs)
        onEvent("${if (p.side == Side.BUY) "🟢" else "🔴"} ${config.symbol}: ${p.cycleId} " +
            "${if (p.side == Side.BUY) "ЛОНГ" else "ШОРТ"} открыт @ ${fmt(fillPrice)} " +
            "(${p.module}, maker${if (!maker) "→тейкер" else ""}, комиссия ${"%.3f".format(fee)} USDT) — " +
            "стоп −${"%.2f".format(p.stopPct)}%, TP1 +${"%.2f".format(p.tp1Pct)}% (50%), " +
            "трейл ${"%.2f".format(plan?.trailMult ?: params.trailMult)}×ATR" +
            (if (config.paperMode) " [сим]" else ""))
        onContourEvent?.invoke("ВХОД",
            (if (p.side == Side.BUY) "ЛОНГ" else "ШОРТ") + " открыт @ " + fmt(fillPrice) +
            " · стоп −" + "%.2f".format(p.stopPct) + "% · TP1 +" + "%.2f".format(p.tp1Pct) +
            "% · R:R 1:" + "%.2f".format(if (p.stopPct > 0) p.targetPct / p.stopPct else 0.0) +
            (if (config.paperMode) " · сим" else " · РЕАЛ"), null)
        if (!config.paperMode) {
            val r = instrumentRules
            if (r != null) {
                val sl = if (p.side == Side.BUY) fillPrice * (1 - p.stopPct / 100)
                    else fillPrice * (1 + p.stopPct / 100)
                runCatching { api.setTradingStopPartial(config.symbol, p.side, stopLoss = sl, tickSize = r.tickSize) }
                    .onFailure { onEvent("⚠ ${config.symbol}: не удалось поставить биржевой стоп — ${it.message}") }
            }
        }
    }

    // ==================== MANAGE → CLOSE (§4.1, §7) ====================

    private suspend fun managePosition(p: ActaPosition, price: Double, closed5: List<Candle>, now: Long) {
        val isLong = p.side == Side.BUY
        val grossPct = if (isLong) (price - p.entry) / p.entry * 100 else (p.entry - price) / p.entry * 100
        val adverse = -grossPct
        // Пик следует за ценой
        val peak = if (p.peak <= 0) price
            else if (isLong) maxOf(p.peak, price) else minOf(p.peak, price)
        val peakGross = if (isLong) (peak - p.entry) / p.entry * 100 else (p.entry - peak) / p.entry * 100
        if (peak != p.peak || peakGross != p.peakPct) pos = p.copy(peak = peak, peakPct = peakGross)
        val cur = pos!!

        // ── Честная симуляция: ликвидация при эффективном плече (§6, потолок 10x) ──
        if (config.paperMode && adverse > 0) {
            val equity = if (equityUsdt > 0) equityUsdt else PAPER_DEFAULT_EQUITY
            val effLev = (cur.qty0 * cur.entry / equity).coerceIn(1.0, MAX_EFF_LEVERAGE)
            val liqPct = (100.0 / effLev - 0.5).coerceAtLeast(1.0)
            if (adverse >= liqPct) {
                val margin = cur.qty * cur.entry / effLev
                val fee = cur.qty * price * takerFeeRate
                closeWhole(cur, price, "ликвидация (сим)", "stop", takerExit = true,
                    forcedNet = -margin - fee, forcedFee = fee)
                return
            }
        }

        // ── Стоп по тезису (1.56×ATR — R233, за круглым; после TP1 — безубыток+комиссии, stopPct < 0) ──
        if (adverse >= cur.stopPct) {
            closeWhole(cur, price,
                if (cur.stopPct > 0) "стоп по тезису (−${"%.2f".format(cur.stopPct)}% = 1.56×ATR, R233)"
                else "безубыток+комиссии", "stop", takerExit = true)
            return
        }

        // ── TP1: 50% объёма при +1.48×ATR (R233: перед круглым; консервативно: +проход сквозь уровень) ──
        if (!cur.tp1Done && grossPct >= cur.tp1Pct + 0.02) {
            closeFraction(cur, 0.5, price, "TP1 +${"%.2f".format(cur.tp1Pct)}% (1.48×ATR, R233): фиксация 50%",
                makerExit = true)
            if (closePending != null) return // live: безубыток только после фактического TP1 fill
            val after = pos ?: return
            // Безубыток ВСЕЙ кампании: TP1, остаток, вход/выход fees и funding из ledger.
            val beStop = ledger?.breakevenPct(after.qty, takerFeeRate) ?: return
            pos = after.copy(stopPct = beStop)
            tightenExchangeStop(pos!!)
            onEvent("🔒 ${config.symbol}: стоп остатка → безубыток+комиссии; " +
                "трейлинг ${"%.2f".format(cur.trailPct)}% (${"%.1f".format(params.trailMult)}×ATR) от пика")
            return
        }

        // ── Трейлинг остатка (после TP1): trail_mult × ATR от пика (§4.1) ──
        if (cur.tp1Done && peakGross > 0 && peakGross - grossPct >= cur.trailPct) {
            closeWhole(cur, price,
                "трейлинг: откат ${"%.2f".format(peakGross - grossPct)}% от пика " +
                "+${"%.2f".format(peakGross)}%", "trail", takerExit = true)
            return
        }

        val heldBars = barsHeld(cur, closed5)

        // ── Тайм-стоп по ATR-окну (§4.1): 20 баров, прогресс < 0.5×ATR×√20 ──
        if (heldBars >= TIME_STOP_BARS) {
            val need = 0.5 * cur.atrPctEntry * sqrt(TIME_STOP_BARS.toDouble())
            if (cur.atrPctEntry > 0 && peakGross < need) {
                closeWhole(cur, price,
                    "ATR-тайм-стоп: $heldBars баров, экскурсия ${"%.2f".format(peakGross)}% < " +
                    "${"%.2f".format(need)}% (0.5×ATR×√20)", "time_stop", takerExit = true)
                return
            }
        }

        // ── Режимное вето на удержание (§7 MANAGE): режим пересчитан ОДИН раз на бар
        //    в onTick — здесь только читаем результат. MIN_HOLD_BARS (§4.1): режимные
        //    выходы не раньше 3 баров после входа; жёсткий HIGH_RISK на min-hold —
        //    tighten стопа вместо post-factum закрытия (P0-12, «сделка 6 секунд»).
        val barTs = closed5.lastOrNull()?.startTime ?: 0L
        val bf = barFeatures?.takeIf { it.barTs == barTs && barTs > 0 }
        val r = if (bf != null) barRegime else null
        if (bf != null && r != null) {
            when {
                r == ActaRegime.Regime.HIGH_RISK -> {
                    // v3.3.1: позицию убивает только ЖЁСТКИЙ риск (всплеск ATR);
                    // шум спреда/funding — вето на входы, открытую позицию не трогаем
                    if (hrHard || bf.atrPctl > 95) {
                        if (heldBars < MIN_HOLD_BARS) {
                            // min-hold: не закрываем post factum — ужимаем стоп как защиту
                            val tight = 0.5 * cur.atrPctEntry
                            if (tight > 0 && cur.stopPct > tight) {
                                pos = cur.copy(stopPct = tight)
                                onEvent("⛔ ${config.symbol}: HIGH_RISK (всплеск ATR) на min-hold " +
                                    "($heldBars/$MIN_HOLD_BARS бара) — стоп ужат до " +
                                    "−${"%.2f".format(tight)}% вместо досрочного выхода")
                                tightenExchangeStop(pos!!)
                            }
                        } else {
                            closeWhole(cur, price, "режимное вето: HIGH_RISK (всплеск ATR) — выход",
                                "veto", takerExit = true)
                            return
                        }
                    }
                }
                r == ActaRegime.Regime.CHOP && cur.module != "RANGE" -> {
                    if (grossPct > makerFeeRate * 2 * 100 + 0.05) {
                        // «tighten»: стоп → безубыток+комиссии, не отдаём плюс пиле
                        val beStop = -(makerFeeRate * 2 * 100 + 0.02)
                        if (cur.stopPct > beStop) {
                            pos = cur.copy(stopPct = beStop)
                            onEvent("🌀 ${config.symbol}: режим CHOP — стоп ужат до безубытка+комиссии")
                            tightenExchangeStop(pos!!)
                        }
                    } else if (heldBars >= MIN_HOLD_BARS) {
                        closeWhole(cur, price, "режимное вето: рынок ушёл в пилу (CHOP)", "veto",
                            takerExit = true)
                        return
                    }
                }
                cur.module == "RANGE" && heldBars >= MIN_HOLD_BARS &&
                    (r == ActaRegime.Regime.TREND_UP || r == ActaRegime.Regime.TREND_DOWN) -> {
                    closeWhole(cur, price, "RANGE: смена режима на тренд — досрочный выход", "veto",
                        takerExit = true)
                    return
                }
                cur.module == "RANGE" && heldBars >= MIN_HOLD_BARS && bf.minutesToFunding <= 30 -> {
                    closeWhole(cur, price, "RANGE: funding-окно ≤30 мин — не держим (§4.3)", "veto",
                        takerExit = true)
                    return
                }
            }
        }
    }

    /** TP1 — промежуточное исполнение кампании, а не завершённая сделка. */
    private suspend fun closeFraction(p: ActaPosition, frac: Double, price: Double, reason: String, makerExit: Boolean) {
        if (closePending != null) return
        val qtyClose = p.qty * frac
        val isTp1 = true
        if (!config.paperMode) {
            val r = instrumentRules
            val qtyText = if (r != null) BybitApi.formatByStep(qtyClose, r.qtyStep) else trimNum(qtyClose)
            if (qtyText.toDoubleOrNull()?.let { it <= 0.0 } != false) return
            val link = orderLinkId(p.cycleId, "TP1")
            closePending = ActaClosePending(link, "TP1", qtyText.toDouble(), System.currentTimeMillis(), reason)
            try {
                api.closePosition(config.symbol, p.side, qtyText, orderLinkId = link)
            } catch (e: Exception) {
                closePending = null
                onEvent("⚠ ${config.symbol}: TP1 не принят биржей — позиция и учёт без изменений: ${e.message}")
            }
            return
        }
        val fee = qtyClose * price * (if (makerExit) makerFeeRate else takerFeeRate)
        bookExit("paper-${p.cycleId}-TP1", qtyClose, price, fee, isTp1, trusted = true)
        onEvent("💰 ${config.symbol}: ${p.cycleId} $reason @ ${fmt(price)} [сим]")
    }

    /** Полное закрытие остатка. Live ACK лишь создаёт ожидание fill, учёт не меняется. */
    private suspend fun closeWhole(
        p: ActaPosition, price: Double, reason: String, exitType: String, takerExit: Boolean,
        forcedNet: Double? = null, forcedFee: Double? = null,
    ) {
        if (closePending != null) return
        val now = System.currentTimeMillis()
        if (!config.paperMode) {
            val r = instrumentRules
            val qtyText = if (r != null) BybitApi.formatByStep(p.qty, r.qtyStep) else trimNum(p.qty)
            if (qtyText.toDoubleOrNull()?.let { it <= 0.0 } != false) return
            val link = orderLinkId(p.cycleId, "FULL")
            closePending = ActaClosePending(link, "FULL", qtyText.toDouble(), now, reason + "|" + exitType)
            try {
                api.closePosition(config.symbol, p.side, qtyText, orderLinkId = link)
            } catch (e: Exception) {
                closePending = null
                onEvent("⚠ ${config.symbol}: выход не принят биржей — позиция и учёт без изменений: ${e.message}")
            }
            return
        }
        val isLong = p.side == Side.BUY
        // R368: тейкер-выход с проскальзыванием — через единый закон (выход
        // лонга = sell-тейкер, проскальзывание против стороны ордера)
        val execPrice = if (takerExit) SimFillModel.takerFill(!isLong, price).price else price
        var gross = if (isLong) (execPrice - p.entry) * p.qty else (p.entry - execPrice) * p.qty
        var fee = p.qty * execPrice * takerFeeRate
        if (forcedNet != null && forcedFee != null) { gross = forcedNet + forcedFee; fee = forcedFee }
        // recordExit считает обычное брутто от VWAP; ликвидация — особый симуляционный сценарий.
        val before = ledger?.realizedGross ?: 0.0
        bookExit("paper-${p.cycleId}-FULL-${now}", p.qty, execPrice, fee, false, trusted = true)
        if (forcedNet != null && forcedFee != null) {
            val ordinary = (ledger?.realizedGross ?: 0.0) - before
            ledger = ledger?.copy(realizedGross = (ledger?.realizedGross ?: 0.0) - ordinary + gross)
            realizedGross += gross - ordinary
            realizedNet += gross - ordinary
        }
        finalizeCampaign(p, reason, exitType, execPrice, now, trusted = true)
    }

    /** Единственная точка записи фактического/симулированного exit fill. */
    private fun bookExit(
        execId: String, qty: Double, price: Double, fee: Double, isTp1: Boolean, trusted: Boolean,
    ): Boolean {
        val p = pos ?: return false
        val old = ledger ?: ActaCycleLedger(
            decisionId = plan?.decisionId ?: "", cycleId = p.cycleId, symbol = config.symbol,
            side = p.side, entryQty = p.qty0, entryNotional = p.qty0 * p.entry,
            entryFees = p.feesPaid, trusted = false)
        if (execId.isNotBlank() && execId in old.exitExecIds) return false
        if (qty <= 0.0 || price <= 0.0 || qty > p.qty + 1e-8) return false
        val next = old.recordExit(execId, qty, price, fee, isTp1).copy(trusted = old.trusted && trusted)
        if (next == old && execId.isNotBlank()) return false
        ledger = next
        val gross = if (p.side == Side.BUY) (price - old.entryPrice) * qty else (old.entryPrice - price) * qty
        realizedGross += gross
        realizedNet += gross - fee
        feesTotal += fee
        pos = p.copy(qty = (p.qty - qty).coerceAtLeast(0.0),
            tp1Done = p.tp1Done || isTp1, feesPaid = p.feesPaid + fee)
        return true
    }

    /** Терминальный результат формируется ровно один раз из всего ledger. */
    private fun finalizeCampaign(
        p: ActaPosition, reason: String, exitType: String, execPrice: Double, now: Long, trusted: Boolean,
    ) {
        val l = ledger
        val net = l?.net ?: realizedNet
        val gross = l?.realizedGross ?: realizedGross
        val fees = l?.fees ?: feesTotal
        val funding = l?.funding ?: fundingTotal
        val resultTrusted = trusted && (l?.trusted ?: false)
        if (resultTrusted) {
            if (net >= 0) { grossWinSum += net; wins++; dayWins++ } else grossLossSum += -net
            if (net > 0) grossProfitPos += net
        }
        if (resultTrusted && net > 0) {
            onContourEvent?.invoke("ВЫХОД",
                (if (p.side == Side.BUY) "ЛОНГ" else "ШОРТ") + " закрыт: " + reason + " · " + exitType, net)
            onProfitClose?.invoke(net, p.cycleId)
        }
        deals++
        val isStop = exitType == "stop" && p.stopPct > 0
        if (isStop) stops++
        onEvent("${if (net >= 0) "✅" else "🔻"} ${config.symbol}: ${p.cycleId} " +
            "${if (p.side == Side.BUY) "ЛОНГ" else "ШОРТ"} закрыт @ ${fmt(execPrice)} — $reason: " +
            "ПОЛНЫЙ нетто ${"%+.2f".format(net)} USDT (брутто ${"%+.2f".format(gross)}, " +
            "комиссии ${"%.2f".format(fees)}, funding ${"%+.2f".format(funding)})" +
            (if (!resultTrusted) " — НЕ ДЛЯ ОБУЧЕНИЯ: нет полной биржевой атрибуции" else "") +
            (if (config.paperMode) " [сим]" else ""))
        telemetry("DEAL", null, p, p.module, net, exitType, gross, fees, funding)
        journal.firstOrNull()?.let { if (it.cycleId == p.cycleId && it.action == "DEAL") journal[0] = it.copy(trusted = resultTrusted) }
        dealJournal.firstOrNull()?.let { if (it.cycleId == p.cycleId && it.action == "DEAL") dealJournal[0] = it.copy(trusted = resultTrusted) }
        pos = null
        closePending = null
        registerClose(net, isStop, now)
        onCycleClosed?.invoke(net, reason, p.cycleId, resultTrusted)
        if (resultTrusted) checkFeeShare()
        adaptIfNeeded()
    }

    /** Сверка live TP1/FULL строго по executions своего orderLinkId и противоположной стороны. */
    suspend fun confirmCloseLiveFills(
        fills: List<BybitApi.ExecutionInfo>, actualQty: Double, now: Long,
    ) {
        val cp = closePending ?: return
        val p = pos ?: return
        if (actualQty < 0.0) return
        val exitSide = if (p.side == Side.BUY) Side.SELL else Side.BUY
        val own = fills.filter {
            it.orderLinkId == cp.orderLinkId && it.side == exitSide && it.qty > 0.0 && it.price > 0.0
        }.sortedBy { it.execTimeMs }
        var booked = 0.0
        var lastPrice = p.entry
        for (f in own) {
            val remaining = (pos?.qty ?: 0.0)
            if (remaining <= 1e-10) break
            val q = minOf(f.qty, remaining)
            if (bookExit(f.execId, q, f.price, f.fee * (q / f.qty), cp.isTp1, trusted = true)) {
                booked += q
                lastPrice = f.price
            }
        }
        val current = pos ?: return
        val filledTotal = cp.filledQty + booked
        if (actualQty > 1e-8) {
            // Частичный fill либо неполная атрибуция: реальная позиция остаётся, флэт не публикуем.
            val accumulated = filledTotal
            pos = current.copy(qty = actualQty, tp1Done = current.tp1Done || (cp.isTp1 && booked > 0.0))
            closePending = if (accumulated + 1e-8 >= cp.requestedQty) null
                else cp.copy(filledQty = accumulated, awaitingFlat = !cp.isTp1)
            if (cp.isTp1 && pos?.tp1Done == true) {
                // Live TP1 подтверждён executions: только теперь остаток переходит
                // на безубыток всей кампании, как и в paper-контуре.
                val afterTp1 = pos!!
                val beStop = ledger?.breakevenPct(afterTp1.qty, takerFeeRate)
                if (beStop != null) {
                    pos = afterTp1.copy(stopPct = beStop)
                    tightenExchangeStop(pos!!)
                    onEvent("🔒 ${config.symbol}: TP1 подтверждён — стоп остатка → безубыток всей кампании")
                }
            }
            if (booked > 0.0) onEvent("⏳ ${config.symbol}: исполнено ${trimNum(booked)}, на бирже остаток ${trimNum(actualQty)} — позиция остаётся под управлением")
            return
        }
        val complete = ledger?.let { it.entryQty > 0.0 && it.closedQty + 1e-8 >= it.entryQty } == true
        if (!complete) ledger = ledger?.copy(trusted = false)
        if (cp.isTp1) {
            // Нулевой остаток после TP1 возможен только при фактически закрытой всей позиции.
            if (filledTotal <= 0.0) return
            finalizeCampaign(current, cp.reason.substringBefore('|'), "tp1_flat", lastPrice, now, trusted = complete)
        } else {
            if (filledTotal <= 0.0) return
            finalizeCampaign(current, cp.reason.substringBefore('|'), cp.reason.substringAfter('|', "close"), lastPrice, now, trusted = complete)
        }
    }

    /** COOLDOWN + kill-switch'и (§2, §5г) после закрытия цикла. */
    private fun registerClose(net: Double, stopExit: Boolean, now: Long) {
        dayDeals++
        // off-by-one: кулдаун от ТЕКУЩЕГО закрытого бара, а не от предыдущего
        val barTs = maxOf(lastBarTs, closedCandles(candles5m, now).lastOrNull()?.startTime ?: 0L)
        if (stopExit) {
            stopsStreak++
            cooldownUntilBar = barTs + COOLDOWN_AFTER_STOP * BAR_MS
            if (stopsStreak >= STOPS_STREAK_LIMIT) {
                stopsStreak = 0
                onEvent("🧯 ${config.symbol}: $STOPS_STREAK_LIMIT стопа подряд — кулдаун " +
                    "$COOLDOWN_AFTER_STOP баров (смена микроструктуры, §5г)")
            }
        } else {
            stopsStreak = 0
            cooldownUntilBar = barTs + COOLDOWN_AFTER_CLOSE * BAR_MS
        }
        // Kill-switch по EV последних 20 циклов DEAL (§5г); dealJournal защищён от вето-спама
        val recent = dealJournal.filter { it.trusted }.take(EV_WINDOW)
        if (recent.size >= EV_WINDOW && recent.sumOf { it.pnlNet } < 0) {
            quarantineUntil = now + QUARANTINE_MS
            onEvent("🧯 ${config.symbol}: EV последних $EV_WINDOW циклов < 0 " +
                "(${"%.2f".format(recent.sumOf { it.pnlNet })} USDT) — КАРАНТИН 4 ч (R85) " +
                "или до смены режима; мониторинг продолжается")
        }
    }

    /** Kill-switch доли комиссий (§5г): >20% валового плюса → maker-only режим. */
    private fun checkFeeShare() {
        if (!makerOnlyMode && grossProfitPos > 1.0 && feesTotal / grossProfitPos > FEE_SHARE_LIMIT) {
            makerOnlyMode = true
            onEvent("🧯 ${config.symbol}: комиссии съели ${"%.0f".format(feesTotal / grossProfitPos * 100)}% " +
                "валового плюса (>20%) — режим ТОЛЬКО MAKER (тейкер-входы запрещены)")
        } else if (makerOnlyMode && grossProfitPos > 1.0 &&
            feesTotal / grossProfitPos < FEE_SHARE_LIMIT * 0.8) {
            makerOnlyMode = false
            onEvent("✅ ${config.symbol}: доля комиссий нормализовалась — maker-only снят")
        }
    }

    // ==================== LEARN / адаптация (§5) ====================

    private fun telemetry(
        action: String, f: ActaRegime.Features?, p: Any?, module: String, pnlNet: Double,
        exitType: String = "", gross: Double = 0.0, fees: Double = 0.0, funding: Double = 0.0,
        note: String = "",
    ) {
        val now = System.currentTimeMillis()
        val barTs = f?.barTs ?: lastBarTs
        if (action != "DEAL" && barTs == lastTelemBar) return   // ≤1 отказа на бар
        lastTelemBar = barTs
        val rec = when (p) {
            is ActaPosition -> ActaCycleRec(
                cycleId = p.cycleId, tsOpen = p.openTime, tsClose = now, action = action,
                regime = p.regime, score = p.score, module = module, exitType = exitType,
                holdBars = barsHeld(p, closedCandles(candles5m, now)),
                pnlGross = gross, fees = fees, funding = funding, pnlNet = pnlNet,
                peakPct = p.peakPct, atrPctEntry = p.atrPctEntry, makerEntry = p.entryMaker,
                note = note)
            is ActaPending -> ActaCycleRec(
                cycleId = p.cycleId, tsOpen = p.placedMs, tsClose = now, action = action,
                regime = p.regime, score = p.score, module = module, note = note)
            else -> ActaCycleRec(
                cycleId = "V${++cycleSeq}", tsOpen = now, tsClose = now, action = action,
                regime = f?.let { (regimeStable ?: ActaRegime.classifyRaw(it)).code } ?: "",
                score = f?.let { ScalpSignals.evaluate(closedCandles(candles5m, now), 0.0)?.score } ?: 0.0,
                note = note)
        }
        journal.addFirst(rec)
        while (journal.size > 60) journal.removeLast()
        // DEAL-события — отдельно от вето-спама: EV-гейт и адаптация читают только их
        if (action == "DEAL") {
            dealJournal.addFirst(rec)
            while (dealJournal.size > 60) dealJournal.removeLast()
        }
    }

    private var lastReject = ""

    private fun reject(action: String, f: ActaRegime.Features?, barTs: Long, why: String) {
        telemetry(action, f, null, "", 0.0, note = why)
        lastReject = "$action: $why"
    }

    // ---- Диагностика «тихих» веток (нет бара/нет признаков): в UI-статус — всегда,
    // в журнал — при смене причины или раз в DIAG_REPEAT_BARS баров (анти-спам) ----
    private var lastDiagKey = ""
    private var lastDiagMs = 0L

    private fun diag(action: String, barTs: Long, now: Long, why: String) {
        lastReject = "$action: $why"
        val key = "$action:$why"
        val due = key != lastDiagKey || now - lastDiagMs >= DIAG_REPEAT_BARS * BAR_MS
        if (!due) return
        lastDiagKey = key
        lastDiagMs = now
        // Своя записи журнала (не через telemetry): троттлинг диагностики не должен
        // съедать лимит «1 отказ на бар» для настоящих вето и наоборот
        val rec = ActaCycleRec(
            cycleId = "D${++cycleSeq}", tsOpen = now, tsClose = now, action = action,
            regime = regimeStable?.code ?: "", score = lastScore, note = why)
        journal.addFirst(rec)
        while (journal.size > 60) journal.removeLast()
    }

    /**
     * Медленная адаптация (§5): раз в 30 циклов DEAL, только по журналу,
     * ровно три параметра, жёсткие рамки, каждое изменение — с обоснованием.
     */
    private fun adaptIfNeeded() {
        // Старый тюнер смешивал проценты цены с USDT и повышал риск на малой выборке.
        // Адаптация теперь принадлежит только мозгу и получает полный trusted ledger кампании.
        lastAdaptNote = "Локальный автотюнер отключён: обучение только в мозге по полному результату кампании"
    }

    // ==================== Дневной контур (§5г) ====================

    private fun rollDay(now: Long) {
        val stamp = now / 86_400_000L
        if (stamp != dayStamp) {
            dayStamp = stamp
            dayDeals = 0
            dayStartNet = realizedNet
            dayWins = 0   // R90
            haltDay = false
            makerOnlyMode = false   // защёлка «только maker» пересматривается каждые сутки
        }
    }

    private fun checkDailyLoss() {
        if (haltDay) return
        val equity = if (equityUsdt > 0) equityUsdt else PAPER_DEFAULT_EQUITY
        if (realizedNet - dayStartNet <= -DAILY_LOSS_LIMIT_PCT / 100 * equity) {
            haltDay = true
            onEvent("🧯 ${config.symbol}: дневной лимит убытка $DAILY_LOSS_LIMIT_PCT% депозита — " +
                "входы закрыты до 00:00 UTC")
        }
    }

    // ==================== Внешние события (live) ====================

    /** Внешние/биржевые exits сверяются с executions; тик никогда не заменяет fill. */
    suspend fun reconcileExternalPosition(
        fills: List<BybitApi.ExecutionInfo>, actualQty: Double, now: Long,
    ) {
        val p = pos ?: return
        if (actualQty < 0.0) return
        val exitSide = if (p.side == Side.BUY) Side.SELL else Side.BUY
        val activeLink = closePending?.orderLinkId
        var lastPrice = p.entry
        for (f in fills.filter {
            it.side == exitSide && it.execTimeMs >= p.openTime && it.qty > 0.0 && it.price > 0.0 &&
                (activeLink == null || it.orderLinkId != activeLink)
        }.sortedBy { it.execTimeMs }) {
            val remaining = pos?.qty ?: break
            val q = minOf(f.qty, remaining)
            if (bookExit(f.execId, q, f.price, f.fee * (q / f.qty), false, trusted = true)) lastPrice = f.price
        }
        val current = pos ?: return
        if (actualQty > 1e-8) {
            pos = current.copy(qty = actualQty)
            return
        }
        val complete = ledger?.let { it.closedQty + 1e-8 >= it.entryQty && it.entryQty > 0.0 } == true
        if (!complete) ledger = ledger?.copy(trusted = false)
        closePending = null
        onEvent("🔔 ${config.symbol}: биржевая позиция закрыта внешним стопом/вручную; " +
            if (complete) "все выходы сопоставлены с executions" else "полная атрибуция выходов недоступна — результат исключён из обучения")
        finalizeCampaign(current, "внешнее закрытие (стоп/вручную)", "external", lastPrice, now, trusted = complete)
    }

    suspend fun onExternalClose(fills: List<BybitApi.ExecutionInfo>, now: Long) =
        reconcileExternalPosition(fills, 0.0, now)

    /** Менеджер снимает ожидание только после подтверждённого reject/cancel без fills. */
    fun releaseRejectedClosePending() {
        // Уже записанные fills остаются в ledger; неподтверждённый ACK учёта не менял.
        closePending = null
    }

    /** Нет строгого funding/execution evidence — экономика не участвует в адаптации. */
    fun markCurrentResultUntrusted() {
        ledger = ledger?.copy(trusted = false)
    }

    // ==================== Персистентность (§2: амнезия cooldown — дыра в риск-контуре) ====================

    fun snapshotJson(): org.json.JSONObject {
        val o = org.json.JSONObject()
        o.put("cooldownUntilBar", cooldownUntilBar); o.put("quarantineUntil", quarantineUntil)
        o.put("stopsStreak", stopsStreak); o.put("dayDeals", dayDeals)
        o.put("dayStamp", dayStamp); o.put("dayStartNet", dayStartNet); o.put("haltDay", haltDay)
        o.put("dayWins", dayWins)   // R90
        o.put("makerOnlyMode", makerOnlyMode); o.put("cyclesSinceAdapt", cyclesSinceAdapt)
        o.put("hrSoftBars", hrSoftBars); o.put("hrHard", hrHard)
        o.put("cycleSeq", cycleSeq); o.put("prevSignal", prevSignal)
        o.put("flipCooldownUntilBar", flipCooldownUntilBar)
        o.put("trailMult", params.trailMult); o.put("thrIn", params.thrIn); o.put("riskPct", params.riskPct)
        o.put("realizedNet", realizedNet); o.put("realizedGross", realizedGross)
        o.put("feesTotal", feesTotal); o.put("fundingTotal", fundingTotal)
        o.put("grossProfitPos", grossProfitPos); o.put("deals", deals); o.put("wins", wins)
        o.put("grossWinSum", grossWinSum); o.put("grossLossSum", grossLossSum)
        o.put("stops", stops); o.put("makerEntries", makerEntries); o.put("takerEntries", takerEntries)
        plan?.let { o.put("plan", it.toJson()) }
        ledger?.let { o.put("ledger", it.toJson()) }
        closePending?.let { o.put("closePending", it.toJson()) }
        // R132 (аудит Д2): позиция и ожидающий ордер — в снимок (рестарт ≠ амнезия:
        // раньше live-позиция после перезапуска оставалась на бирже без TP1/трейлинга)
        pos?.let { p ->
            o.put("pos", org.json.JSONObject().apply {
                put("side", p.side.name); put("qty", p.qty); put("qty0", p.qty0)
                put("entry", p.entry); put("openTime", p.openTime); put("entryBarTs", p.entryBarTs)
                put("atrPctEntry", p.atrPctEntry); put("atrAbsEntry", p.atrAbsEntry)
                put("stopPct", p.stopPct); put("tp1Pct", p.tp1Pct); put("targetPct", p.targetPct)
                put("trailPct", p.trailPct); put("peak", p.peak); put("peakPct", p.peakPct)
                put("tp1Done", p.tp1Done); put("module", p.module); put("regime", p.regime)
                put("score", p.score); put("entryMaker", p.entryMaker)
                put("feesPaid", p.feesPaid); put("cycleId", p.cycleId)
            })
        }
        pending?.let { p ->
            o.put("pending", org.json.JSONObject().apply {
                put("side", p.side.name); put("limitPrice", p.limitPrice); put("qty", p.qty)
                put("placedBarTs", p.placedBarTs); put("placedMs", p.placedMs)
                put("orderId", p.orderId); put("stopPct", p.stopPct); put("tp1Pct", p.tp1Pct)
                put("targetPct", p.targetPct); put("atrPctEntry", p.atrPctEntry)
                put("atrAbsEntry", p.atrAbsEntry); put("module", p.module)
                put("regime", p.regime); put("score", p.score); put("cycleId", p.cycleId)
                put("taker", p.taker); put("orderLinkId", p.orderLinkId)
                put("executedQty", p.executedQty)
            })
        }
        fun recToJson(c: ActaCycleRec) = org.json.JSONObject().apply {
            put("cycleId", c.cycleId); put("tsOpen", c.tsOpen); put("tsClose", c.tsClose)
            put("action", c.action); put("regime", c.regime); put("score", c.score)
            put("module", c.module); put("exitType", c.exitType); put("holdBars", c.holdBars)
            put("pnlGross", c.pnlGross); put("fees", c.fees); put("funding", c.funding)
            put("pnlNet", c.pnlNet); put("peakPct", c.peakPct)
            put("atrPctEntry", c.atrPctEntry); put("makerEntry", c.makerEntry)
            put("note", c.note); put("trusted", c.trusted)
        }
        val arr = org.json.JSONArray()
        journal.take(30).forEach { arr.put(recToJson(it)) }   // newest-first
        o.put("journal", arr)
        val darr = org.json.JSONArray()
        dealJournal.take(30).forEach { darr.put(recToJson(it)) }   // newest-first
        o.put("dealJournal", darr)
        return o
    }

    /** Полный read-only снимок для Android-вьювера Б2 (не меняет торговый движок). */
    fun viewerJson(): org.json.JSONObject {
        val o = snapshotJson()
        val s = state.value
        o.put("status", s.status); o.put("regime", s.regime); o.put("regimeBars", s.regimeBars)
        o.put("message", s.message); o.put("lastPrice", s.lastPrice); o.put("lastTick", s.lastTick)
        o.put("takerFeePct", s.takerFeePct); o.put("makerFeePct", s.makerFeePct)
        o.put("feeRatesLive", s.feeRatesLive); o.put("equityUsdt", s.equityUsdt)
        o.put("lastAdaptNote", s.lastAdaptNote); o.put("lastReject", s.lastReject)
        o.put("blocksText", s.blocksText); o.put("portfolioHalt", s.portfolioHalt)
        o.put("portfolioOpen", s.portfolioOpen); o.put("freshVeto", s.freshVeto)
        o.put("anomalyText", s.anomalyText); o.put("chartCandles", candlesToJson(s.chartCandles.takeLast(150)))
        return o
    }

    /** Б2: наполнение карточки серверным снимком. running остаётся false — локальных тиков нет. */
    fun applyViewerJson(o: org.json.JSONObject) {
        journal.clear(); dealJournal.clear()
        pos = null; pending = null; closePending = null; ledger = null
        restoreFrom(o)
        running = false
        equityUsdt = o.optDouble("equityUsdt")
        feeRatesLive = o.optBoolean("feeRatesLive")
        takerFeeRate = o.optDouble("takerFeePct", 0.055) / 100.0
        makerFeeRate = o.optDouble("makerFeePct", 0.02) / 100.0
        lastAdaptNote = o.optString("lastAdaptNote")
        lastReject = o.optString("lastReject")
        regimeStableBars = o.optInt("regimeBars")
        portfolioHalt = o.optBoolean("portfolioHalt")
        portfolioOpenCount = o.optInt("portfolioOpen")
        anomalyText = o.optString("anomalyText")
        candles1m = candlesFromJson(o.optJSONArray("chartCandles"))
        val message = o.optString("message")
        publish(message.ifBlank { "Серверный снимок" }, o.optDouble("lastPrice"), o.optLong("lastTick"))
        _state.value = _state.value.copy(
            status = o.optString("status", "STOPPED"), regime = o.optString("regime"),
            regimeBars = o.optInt("regimeBars"), message = message,
            lastPrice = o.optDouble("lastPrice"), lastTick = o.optLong("lastTick"),
            blocksText = o.optString("blocksText"), freshVeto = o.optString("freshVeto"),
            anomalyText = o.optString("anomalyText"), chartCandles = candles1m,
        )
    }

    fun restoreFrom(o: org.json.JSONObject) {
        cooldownUntilBar = o.optLong("cooldownUntilBar")
        quarantineUntil = o.optLong("quarantineUntil")
        stopsStreak = o.optInt("stopsStreak"); dayDeals = o.optInt("dayDeals")
        dayStamp = o.optLong("dayStamp"); dayStartNet = o.optDouble("dayStartNet")
        dayWins = o.optInt("dayWins")   // R90
        haltDay = o.optBoolean("haltDay"); makerOnlyMode = o.optBoolean("makerOnlyMode")
        hrSoftBars = o.optInt("hrSoftBars"); hrHard = o.optBoolean("hrHard")
        cyclesSinceAdapt = o.optInt("cyclesSinceAdapt"); cycleSeq = o.optInt("cycleSeq")
        prevSignal = o.optInt("prevSignal")
        flipCooldownUntilBar = o.optLong("flipCooldownUntilBar")
        params = ActaParams(
            trailMult = o.optDouble("trailMult", 1.48)
                .let { if (it == 2.0) 1.48 else it }   // R235: миграция старого дефолта → вне магнита (R233)
                .coerceIn(1.06, 3.0),
            // R85 (Б3): дефолт порога 0.5 → 0.45; сохранённый ровно 0.5 мигрирует (идемпотентно)
            thrIn = o.optDouble("thrIn", 0.45).let { if (it == 0.5) 0.45 else it }.coerceIn(0.45, 0.65),
            riskPct = o.optDouble("riskPct", config.riskPct).coerceIn(0.005, 0.01),
        )
        realizedNet = o.optDouble("realizedNet"); realizedGross = o.optDouble("realizedGross")
        feesTotal = o.optDouble("feesTotal"); fundingTotal = o.optDouble("fundingTotal")
        grossProfitPos = o.optDouble("grossProfitPos"); deals = o.optInt("deals")
        wins = o.optInt("wins"); stops = o.optInt("stops")
        grossWinSum = o.optDouble("grossWinSum"); grossLossSum = o.optDouble("grossLossSum")
        makerEntries = o.optInt("makerEntries"); takerEntries = o.optInt("takerEntries")
        plan = ActaTradePlan.fromJson(o.optJSONObject("plan")) ?: config.plan
        ledger = ActaCycleLedger.fromJson(o.optJSONObject("ledger"))
        closePending = ActaClosePending.fromJson(o.optJSONObject("closePending"))
        fun recFromJson(c: org.json.JSONObject) = ActaCycleRec(
            cycleId = c.optString("cycleId"), tsOpen = c.optLong("tsOpen"),
            tsClose = c.optLong("tsClose"), action = c.optString("action"),
            regime = c.optString("regime"), score = c.optDouble("score"),
            module = c.optString("module"), exitType = c.optString("exitType"),
            holdBars = c.optInt("holdBars"), pnlGross = c.optDouble("pnlGross"),
            fees = c.optDouble("fees"), funding = c.optDouble("funding"),
            pnlNet = c.optDouble("pnlNet"), peakPct = c.optDouble("peakPct"),
            atrPctEntry = c.optDouble("atrPctEntry"), makerEntry = c.optBoolean("makerEntry", true),
            note = c.optString("note", ""), trusted = c.optBoolean("trusted", false))
        // Снимок newest-first → итерируем с конца, иначе журнал инвертировался
        // (take(EV_WINDOW)/take(ADAPT_EVERY) брали старейшие сделки вместо новейших)
        val arr = o.optJSONArray("journal")
        if (arr != null) for (i in arr.length() - 1 downTo 0) journal.addLast(recFromJson(arr.getJSONObject(i)))
        while (journal.size > 60) journal.removeLast()
        val darr = o.optJSONArray("dealJournal")
        if (darr != null) for (i in darr.length() - 1 downTo 0) dealJournal.addLast(recFromJson(darr.getJSONObject(i)))
        while (dealJournal.size > 60) dealJournal.removeLast()
        // R132 (аудит Д2): восстановление позиции/ожидания — live-позиция больше не
        // становится «зомби» после рестарта; менеджер сверкой подхватывает факт биржи
        o.optJSONObject("pos")?.let { p ->
            pos = ActaPosition(
                side = if (p.optString("side") == "SELL") Side.SELL else Side.BUY,
                qty = p.optDouble("qty"), qty0 = p.optDouble("qty0"),
                entry = p.optDouble("entry"), openTime = p.optLong("openTime"),
                entryBarTs = p.optLong("entryBarTs"),
                atrPctEntry = p.optDouble("atrPctEntry"), atrAbsEntry = p.optDouble("atrAbsEntry"),
                stopPct = p.optDouble("stopPct"), tp1Pct = p.optDouble("tp1Pct"),
                targetPct = p.optDouble("targetPct"), trailPct = p.optDouble("trailPct"),
                peak = p.optDouble("peak"), peakPct = p.optDouble("peakPct"),
                tp1Done = p.optBoolean("tp1Done"), module = p.optString("module", "TREND"),
                regime = p.optString("regime"), score = p.optDouble("score"),
                entryMaker = p.optBoolean("entryMaker", true),
                feesPaid = p.optDouble("feesPaid"), cycleId = p.optString("cycleId"))
        }
        o.optJSONObject("pending")?.let { p ->
            pending = ActaPending(
                side = if (p.optString("side") == "SELL") Side.SELL else Side.BUY,
                limitPrice = p.optDouble("limitPrice"), qty = p.optDouble("qty"),
                placedBarTs = p.optLong("placedBarTs"), placedMs = p.optLong("placedMs"),
                orderId = p.optString("orderId"), stopPct = p.optDouble("stopPct"),
                tp1Pct = p.optDouble("tp1Pct"), targetPct = p.optDouble("targetPct"),
                atrPctEntry = p.optDouble("atrPctEntry"), atrAbsEntry = p.optDouble("atrAbsEntry"),
                module = p.optString("module", "TREND"), regime = p.optString("regime"),
                score = p.optDouble("score"), cycleId = p.optString("cycleId"),
                taker = p.optBoolean("taker"), orderLinkId = p.optString("orderLinkId"),
                executedQty = p.optDouble("executedQty"))
        }
        val restoredPos = pos
        if (restoredPos != null && ledger == null) {
            // Старый снимок не содержит полной атрибуции входа/TP1. Сохраняем управление позицией,
            // но не выдумываем прошлую экономику и не передаём её в обучение/риск-адаптацию.
            val alreadyClosed = (restoredPos.qty0 - restoredPos.qty).coerceAtLeast(0.0)
            ledger = ActaCycleLedger(
                decisionId = plan?.decisionId ?: "", cycleId = restoredPos.cycleId, symbol = config.symbol,
                side = restoredPos.side, entryQty = restoredPos.qty0,
                entryNotional = restoredPos.qty0 * restoredPos.entry,
                exitFees = restoredPos.feesPaid.coerceAtLeast(0.0),
                tp1Qty = if (restoredPos.tp1Done) alreadyClosed else 0.0,
                closedQty = alreadyClosed, trusted = false)
        }
        pos?.let { onEvent("♻️ ${config.symbol}: позиция ${it.cycleId} восстановлена из снимка — сопровождение продолжается") }
        pending?.let { onEvent("♻️ ${config.symbol}: ожидающий ордер ${it.cycleId} восстановлен из снимка") }
    }

    // ==================== Хелперы и публикация ====================

    private fun closedCandles(list: List<Candle>, now: Long, barMs: Long = BAR_MS): List<Candle> =
        list.filter { it.startTime + barMs <= now }

    /** R307: целостность истории — дыра в последних 60 закрытых 5m барах делает
     *  индикаторы недостоверными (пропуск баров после сбоя канала). */
    private fun historyGap(closed5: List<Candle>): String? {
        val tail = closed5.takeLast(60)
        for (i in 1 until tail.size) {
            val dt = tail[i].startTime - tail[i - 1].startTime
            if (dt != BAR_MS)
                return "дыра в истории 5m баров (" + (dt / 60_000L) +
                    " мин между барами) — индикаторы недостоверны, вход запрещён"
        }
        return null
    }

    private fun barsHeld(p: ActaPosition, closed: List<Candle>): Int =
        if (p.entryBarTs <= 0L) 0 else closed.count { it.startTime >= p.entryBarTs }

    private suspend fun tightenExchangeStop(p: ActaPosition) {
        if (config.paperMode || !p.isOpen) return
        val r = instrumentRules ?: return
        val isLong = p.side == Side.BUY
        // stopPct < 0 → стоп за входом в прибыльной стороне (безубыток+): формула корректна
        val sl = if (isLong) p.entry * (1 - p.stopPct / 100) else p.entry * (1 + p.stopPct / 100)
        runCatching { api.setTradingStopPartial(config.symbol, p.side, stopLoss = sl, tickSize = r.tickSize) }
    }

    private fun publish(phase: String?, price: Double = _state.value.lastPrice,
                        now: Long = System.currentTimeMillis()) {
        val cur = _state.value
        val reg = regimeStable
        val msg = phase ?: buildPhase(price)
        _state.value = cur.copy(
            status = if (running) "RUNNING" else "STOPPED",
            regime = reg?.ru ?: "—", regimeBars = regimeStableBars,
            message = msg, lastPrice = price, lastTick = now,
            pos = pos, pending = pending, closePending = closePending,
            plan = plan, ledger = ledger,
            realizedNet = realizedNet, realizedGross = realizedGross,
            feesTotal = feesTotal, fundingTotal = fundingTotal, grossProfitPos = grossProfitPos,
            grossWinSum = grossWinSum, grossLossSum = grossLossSum,
            deals = deals, wins = wins, stops = stops,
            makerEntries = makerEntries, takerEntries = takerEntries,
            cooldownUntilBar = cooldownUntilBar, quarantineUntil = quarantineUntil,
            stopsStreak = stopsStreak, dayDeals = dayDeals,
            dayStamp = dayStamp, dayStartNet = dayStartNet, dayWins = dayWins,   // R90
            haltDay = haltDay,
            makerOnlyMode = makerOnlyMode,
            takerFeePct = takerFeeRate * 100, makerFeePct = makerFeeRate * 100,
            feeRatesLive = feeRatesLive, equityUsdt = equityUsdt,
            params = params, cyclesSinceAdapt = cyclesSinceAdapt, lastAdaptNote = lastAdaptNote,
            cycles = journal.toList(),
            chartCandles = candles1m,
            freshVeto = freshness.veto(SignalFreshness.ENTRY_KINDS, now) ?: "",
            anomalyText = anomalyText,
            portfolioHalt = portfolioHalt, portfolioOpen = portfolioOpenCount,
            lastReject = lastReject, blocksText = buildBlocks(now),
        )
    }

    /** R85 (Б5): активные блокировки со счётчиками/таймерами — строка на карточку,
     *  чтобы «молчание» бота было объяснено в UI («Анализ АЦТА» §6/Б5). */
    private fun buildBlocks(now: Long): String {
        val b = ArrayList<String>(5)
        if (haltDay || portfolioHalt) b += "стоп-день −$DAILY_LOSS_LIMIT_PCT%: до 00:00 UTC"
        if (now < quarantineUntil) {
            val ms = quarantineUntil - now
            b += "карантин EV<0: ещё ${ms / 3_600_000}ч ${(ms % 3_600_000) / 60_000}мин"
        }
        if (lastBarTs in 1..cooldownUntilBar)
            b += "кулдаун: ещё ${(cooldownUntilBar - lastBarTs) / BAR_MS + 1} бар(ов)"
        if (makerOnlyMode) b += "режим ТОЛЬКО MAKER"
        if (stopsStreak > 0) b += "стопов подряд: $stopsStreak/$STOPS_STREAK_LIMIT"
        return b.joinToString(" • ")
    }

    private fun buildPhase(price: Double): String {
        pos?.let { p ->
            val isLong = p.side == Side.BUY
            val g = if (isLong) (price - p.entry) / p.entry * 100 else (p.entry - price) / p.entry * 100
            return "${p.cycleId} ${if (isLong) "ЛОНГ" else "ШОРТ"} ${"%+.2f".format(g)}% " +
                "(${p.module}) — стоп −${"%.2f".format(p.stopPct)}%" +
                (if (!p.tp1Done) ", TP1 +${"%.2f".format(p.tp1Pct)}%"
                 else ", трейл ${"%.2f".format(p.trailPct)}% от пика")
        }
        pending?.let { p ->
            return if (p.taker)
                "⏳ ТЕЙКЕР-вход ${if (p.side == Side.BUY) "ЛОНГ" else "ШОРТ"} (market) — " +
                    "ждём подтверждения биржи"
            else "⏳ maker-лимит ${if (p.side == Side.BUY) "ЛОНГ" else "ШОРТ"} @ ${fmt(p.limitPrice)} " +
                "ждёт исполнения (≤2 баров)"
        }
        // Диагностика в статусе: стабильный и сырой режим, рейтинг против порога —
        // видно, ЧТО именно не даёт войти (режим-вето, слабый рейтинг, издержки)
        val raw = lastRawRegime
        return "SCAN: режим ${regimeStable?.ru ?: "прогрев по истории (R235)"}" +
            (if (raw != null && raw != regimeStable) " (сырой: ${raw.ru})" else "") +
            " • рейтинг ${"%+.2f".format(lastScore)} при пороге ±${"%.2f".format(params.thrIn)}" +
            " • ждём сигнал на закрытом 5m баре" +
            (if (lastReject.isNotEmpty()) " • ⛔ $lastReject" else "")
    }

    private fun trimNum(v: Double): String =
        java.math.BigDecimal(v.toString()).stripTrailingZeros().toPlainString()

    private fun fmt(v: Double): String = when {
        v >= 1000 -> "%,.1f".format(v); v >= 10 -> "%.2f".format(v)
        v >= 0.1 -> "%.4f".format(v); else -> "%.6f".format(v)
    }

    private fun timeStr(ms: Long): String =
        java.text.SimpleDateFormat("HH:mm dd.MM", java.util.Locale.getDefault())
            .format(java.util.Date(ms))
}
