package com.cryptobot.app.engine

import com.cryptobot.app.Platform

import com.cryptobot.app.bybit.BybitApi
import com.cryptobot.app.bybit.BybitEnv
import com.cryptobot.app.bybit.LivePriceFeed
import com.cryptobot.app.data.ActaConfig
import com.cryptobot.app.data.ActaState
import com.cryptobot.app.data.Prefs
import com.cryptobot.app.data.Ticker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Менеджер ботов АЦТА: конфиги, запуск движков, потоки цен (WS + REST fallback),
 * подпитка свечей 5m/15m, funding, ставки комиссий и эквити с биржи,
 * подтверждение maker-лимитов и сверка позиций (live), персистентность
 * kill-switch'ей, портфельный уровень (≤3 открытых цикла, стоп-день 2.5%).
 * R164: независимый контур прибыли — реестр занятости (Э1), гейт свободной
 * монеты на старте и вето перед входом (Э2), профит-контур — доля прибыли
 * в общем эквити (Э3), контурный журнал (Э4), биржевая сверка занятости fail-closed.
 */
class ActaBotManager private constructor() {

    private val prefs = Platform.prefs()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    init {
        if (!Platform.serverViewerMode) {
            // R164 (Э4): контурный журнал — персистентность через Prefs
            ActaContourJournal.attach(prefs)
            // R164 (Э1): провайдер занятости — позиции/ордера РАБОТАЮЩИХ АЦТА-ботов
            PortfolioOccupancy.register {
                runCatching {
                    engines.values.filter { it.running }.mapNotNull { e ->
                        val st = e.state.value
                        when {
                            st.pos != null -> e.config.symbol to
                                PortfolioOccupancy.Occupant("АЦТА", "открытая позиция АЦТА-бота")
                            st.pending != null -> e.config.symbol to
                                PortfolioOccupancy.Occupant("АЦТА", "висящий ордер входа АЦТА-бота")
                            else -> null
                        }
                    }.toMap()
                }.getOrDefault(emptyMap())
            }
            ensureOccupancyLoop()
        }
    }

    // R164 (Э1): биржевая сверка занятости — раз в 5 мин; ошибка API = занято
    // (fail-closed), повтор через 5 мин. Без API-ключей сверка не вооружена.
    private var occupancyJob: kotlinx.coroutines.Job? = null
    private fun ensureOccupancyLoop() {
        if (occupancyJob?.isActive == true) return
        // R384: занятость портфеля АЦТА — трафик контура «АЦТА · Боты»
        occupancyJob = scope.launch(com.cryptobot.app.data.TrafficMeter.asElement(
            com.cryptobot.app.data.TrafficMeter.ACTA)) {
            while (isActive) {
                PortfolioOccupancy.exchangeArmed = prefs.apiKey.isNotBlank()
                if (prefs.apiKey.isNotBlank()) {
                    PortfolioOccupancy.refreshExchange(
                        BybitApi(prefs.apiKey, prefs.apiSecret, prefs.environment))
                }
                delay(60_000)
            }
        }
    }

    private val engines = mutableMapOf<String, ActaBotEngine>()

    private val _bots = MutableStateFlow(
        if (Platform.serverViewerMode) emptyList() else prefs.loadActaBots())
    val bots: StateFlow<List<ActaConfig>> = _bots

    // R153: журнал АЦТА — суточный цикл (TTL 24ч, JournalCycle), переживает
    // перезапуск (SharedPreferences); раньше был только в памяти и обнулялся
    private val journalTs =
        java.util.concurrent.CopyOnWriteArrayList<Pair<Long, String>>(
            if (Platform.serverViewerMode) emptyList() else prefs.loadActaEventsTs())
    private val _events = MutableStateFlow<List<String>>(journalTs.map { it.second })
    val events: StateFlow<List<String>> = _events

    private var priceLoopJob: kotlinx.coroutines.Job? = null
    private var candleCounter = 0
    private var reconcileCounter = 0
    private var snapshotCounter = 0
    private var lastFeeFetchMs = 0L

    // Портфельный уровень (§2): дневной стоп по суммарному нетто всех движков
    private var portfolioDayStamp = 0L
    private var portfolioDayStartNet = 0.0
    @Volatile private var portfolioHaltDay = false
    // R164 (Э3): предохранитель профит-контура — дневной убыток > 2% эквити
    private var contourDayStamp = 0L
    private var contourDayStartNet = 0.0
    @Volatile private var contourHaltDay = false

    private val tickListeners = mutableMapOf<String, LivePriceFeed.TickListener>()
    private val tickMutexes = mutableMapOf<String, Mutex>()
    private val lastTickDispatch = mutableMapOf<String, Long>()

    fun statesOf(id: String): StateFlow<ActaState>? = engines[id]?.state
    fun viewerStateJson(id: String): org.json.JSONObject? = engines[id]?.viewerJson()

    /** R147: экспорт персонального журнала АЦТА-бота (события + циклы). */
    fun exportBotJournal(id: String): String {
        val cfg = _bots.value.firstOrNull { it.id == id } ?: return "бот не найден"
        val sb = StringBuilder()
        sb.append("Журнал АЦТА-бота ").append(cfg.symbol).append(" · экспорт ")
            .append(java.text.SimpleDateFormat("dd.MM.yyyy HH:mm:ss",
                java.util.Locale.getDefault()).format(java.util.Date())).append("\n")
        sb.append("── События ──\n")
        val ev = _events.value.filter { it.contains(cfg.symbol + ":") }
        if (ev.isEmpty()) sb.append("— нет —\n") else ev.asReversed().forEach { sb.append(it).append("\n") }
        sb.append("── Циклы (сделки и отказы) ──\n")
        val cycles = engines[id]?.state?.value?.cycles ?: emptyList()
        if (cycles.isEmpty()) sb.append("— нет —\n")
        cycles.asReversed().forEach { c ->
            val w = java.text.SimpleDateFormat("dd.MM HH:mm", java.util.Locale.getDefault())
                .format(java.util.Date(c.tsClose))
            sb.append(w).append(" ").append(c.action).append(" ").append(c.cycleId)
                .append(" ").append(c.module).append("/").append(c.regime)
                .append(" → ").append(c.exitType)
                .append(" нетто ").append("%+.2f".format(c.pnlNet)).append(" USDT")
                .append(" (").append(c.holdBars).append(" бар.)")
                .append(if (c.note.isNotEmpty()) " — " + c.note else "").append("\n")
        }
        return sb.toString()
    }

    // R188: отдельных фондов больше нет — доля прибыли АЦТА остаётся в общем эквити
    // и сразу работает в едином конвейере IHG. Журнал фиксирует начисление.
    private fun onActaProfit(symbol: String, net: Double, cycleId: String) {
        val sharePct = prefs.actaProfitSharePct
        val amount = net * sharePct / 100.0
        if (amount < 0.01) return
        ActaContourJournal.noteTransfer(amount)
        ActaContourJournal.log("ДОЛЯ_ПРИБЫЛИ", symbol,
            sharePct.toString() + "% нетто +" + "%.2f".format(net) + " (" + cycleId +
            ") — остаётся в общем эквити конвейера", amount)
    }

    private fun pushEvent(msg: String) {
        val now = System.currentTimeMillis()
        // Дедупликация подряд идущих одинаковых событий (дубли запуска/ставок, батч B)
        if (journalTs.firstOrNull()?.second?.substringAfter("] ", "") == msg) return
        val ts = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())
            .format(java.util.Date(now))
        val list = JournalCycle.appended(journalTs.toList(), now, "[$ts] $msg")
        journalTs.clear(); journalTs.addAll(list)
        _events.value = list.map { it.second }
        runCatching { prefs.saveActaEventsTs(list) }
    }

    fun addBot(config: ActaConfig) {
        if (Platform.serverViewerMode) return
        val dup = _bots.value.firstOrNull { it.symbol == config.symbol && it.id != config.id }
        if (dup != null) {
            pushEvent("⛔ ${config.symbol}: бот по этой паре уже существует — §2.1: одна пара = один цикл")
            return
        }
        val list = _bots.value.filter { it.id != config.id } + config
        _bots.value = list
        prefs.saveActaBots(list)
    }

    /** Ф14: символы РАБОТАЮЩИХ Acta-ботов — гейт создания IHG-бота
     *  (конфликт живых контуров на одной паре; остановленные не мешают). */
    fun runningSymbols(): Set<String> =
        _bots.value.filter { engines[it.id]?.running == true }.map { it.symbol }.toSet()

    fun removeBot(id: String) {
        if (Platform.serverViewerMode) return
        stopBot(id)
        engines.remove(id)
        prefs.clearActaSnap(id)
        val list = _bots.value.filter { it.id != id }
        _bots.value = list
        prefs.saveActaBots(list)
    }

    // single-flight мьютексы на запуск по id (гонка resumeIfNeeded + ручной старт)
    private val startMutexes = mutableMapOf<String, Mutex>()

    fun startBot(id: String) {
        if (Platform.serverViewerMode) return
        val config = _bots.value.firstOrNull { it.id == id } ?: return
        // Идемпотентность: работающий движок не пересоздаём (дубли запуска, батч B)
        if (engines[id]?.running == true) {
            pushEvent("ℹ ${config.symbol}: бот уже запущен — повторный старт проигнорирован")
            return
        }
        scope.launch {
            startMutexes.getOrPut(id) { Mutex() }.withLock {
                if (engines[id]?.running == true) return@withLock   // второй заход под мьютексом
                startBotInternal(config)
            }
        }
    }

    private suspend fun startBotInternal(config: ActaConfig) {
        // Пересоздание — только после полной остановки старого движка (WS-листенер отсоединён,
        // снимок сохранён), иначе оба движка живы и торгуют одну пару
        if (engines.containsKey(config.id)) stopBot(config.id)
        // R164 (Э2): гейт свободной монеты — запуск только на незанятой.
        // Исключение: штатный перезапуск СОБСТВЕННОГО бота с открытой позицией
        // (снимок хранит pos/pending — позиция на бирже наша, управление
        // продолжается до штатного стопа/тейка).
        val ownResume = runCatching {
            val snap = prefs.loadActaSnap(config.id)
            snap?.optJSONObject("pos") != null || snap?.optJSONObject("pending") != null
        }.getOrDefault(false)
        val occupant = PortfolioOccupancy.occupantOf(config.symbol)
        if (occupant != null && !ownResume) {
            val who = occupant.contour + ": " + occupant.detail
            pushEvent("⛔ " + config.symbol + ": запуск АЦТА ОТКЛОНЁН — монета занята (" + who + ") (R164)")
            ActaContourJournal.log("ОТКАЗ_ЗАНЯТО", config.symbol, who)
            return
        }
        ActaContourJournal.log("ЗАПУСК", config.symbol,
            (if (config.paperMode) "симуляция (paper)" else "РЕАЛЬНАЯ торговля") +
            if (ownResume) " — штатный перезапуск со своей позиции" else " — монета свободна")
        val api = BybitApi(prefs.apiKey, prefs.apiSecret, prefs.environment)
        val engine = ActaBotEngine(config, api) { msg -> pushEvent(msg) }
        engines[config.id] = engine
        // R164 (Э2/Э3/Э4): вето занятости, профит-контур, контурный журнал
        engine.occupancyVeto = { PortfolioOccupancy.describe(config.symbol) }
        engine.onProfitClose = { net, cid -> onActaProfit(config.symbol, net, cid) }
        engine.onContourEvent = { type, text, amount ->
            ActaContourJournal.log(type, config.symbol, text, amount)
        }
        // R226: дирижёр — честный итог цикла (все исходы, один раз на полное
        // закрытие); внутри отфильтровываются только боты дирижёра (id brain-*)
        engine.onCycleClosed = { net, reason, cid, trusted ->
            ActaBrainManager.get().onCycleClosed(config.id, config.symbol, net, reason, cid, trusted)
        }
        // Восстановление kill-switch'ей/журнала — рестарт не создаёт амнезии (§2)
        prefs.loadActaSnap(config.id)?.let { snap ->
            runCatching { engine.restoreFrom(snap) }
                .onFailure { pushEvent("⚠ ${config.symbol}: снимок состояния повреждён — старт с чистого листа") }
        }
        LivePriceFeed.setEnvironment(prefs.environment)
        if (!config.paperMode) {
            val keyCheck = runCatching { api.checkApiKey() }
            if (keyCheck.isFailure) {
                pushEvent("⛔ ${config.symbol}: проверка ключа не прошла — ${keyCheck.exceptionOrNull()?.message}")
                return
            }
            val rules = runCatching { api.instrumentRules(config.symbol) }.getOrNull()
            if (rules == null) {
                pushEvent("⛔ ${config.symbol}: не удалось получить спецификацию инструмента — бот не запущен")
                return
            }
            engine.instrumentRules = rules
            pushEvent("📐 ${config.symbol}: шаг объёма ${rules.qtyStep}, мин. ордер ${rules.minOrderQty}, " +
                "мин. номинал ${rules.minNotionalValue} USDT")
            // Обязательной пробной сделки больше нет: live-доступ подтверждается ключом,
            // спецификацией и реальными executions основного ордера, без скрытых затрат.
        }
        // §6: ставки комиссий и эквити — только из API (и для paper-учёта тоже).
        // Retry с backoff 1с/3с/9с (P1-12: массовый старт 6 ботов давал rate-limit и
        // fallback на сутки); live без live-ставок запрещён (fail-closed).
        if (prefs.apiKey.isNotBlank()) {
            val rates = fetchFeeRatesWithRetry(api, config.symbol)
            if (rates != null) {
                val (t, m) = rates
                val planned = config.plan
                if (planned != null && (!planned.feeRatesLive ||
                    kotlin.math.abs(planned.takerFeeRate - t) > 1e-10 ||
                    kotlin.math.abs(planned.makerFeeRate - m) > 1e-10)) {
                    pushEvent("⛔ ${config.symbol}: биржевые комиссии изменились относительно плана мозга — " +
                        "старая экономика не подменена, кампания не запущена")
                    return
                }
                engine.takerFeeRate = planned?.takerFeeRate ?: t
                engine.makerFeeRate = planned?.makerFeeRate ?: m
                engine.feeRatesLive = true
                lastFeeFetchMs = System.currentTimeMillis()
                pushEvent("💸 ${config.symbol}: комиссии с биржи — taker ${"%.3f".format(t * 100)}%, " +
                    "maker ${"%.3f".format(m * 100)}%")
            } else if (!config.paperMode) {
                pushEvent("⛔ ${config.symbol}: ставки комиссий не получены после 3 попыток — " +
                    "live-старт ЗАПРЕЩЁН (fail-closed, §6: учёт только по биржевым ставкам)")
                return
            } else {
                pushEvent("💸 ${config.symbol}: ставки не получены после 3 попыток — fallback VIP0 " +
                    "(taker 0.055%) [сим]: PnL ориентировочный, рефреш ставок каждые 6 ч")
            }
            runCatching { api.walletBalanceUsdt() }.getOrNull()
                ?.let { bal -> if (bal > 0) engine.equityUsdt = bal }
        }
        if (engine.instrumentRules == null) {
            // публичная спецификация инструмента — и для paper: tickSize нужен классификатору
            runCatching { BybitApi("", "", BybitEnv.MAINNET).instrumentRules(config.symbol) }
                .getOrNull()?.let { engine.instrumentRules = it }
        }
        val price = currentPrice(config.symbol)
        if (price <= 0) {
            pushEvent("⚠ ${config.symbol}: не удалось получить цену, бот не запущен")
            return
        }
        val err = engine.start()
        if (err != null) {
            pushEvent("⛔ ${config.symbol}: $err")
            return
        }
        engine.activeEnginesCount = engines.values.count { it.running }.coerceAtLeast(1)
        LivePriceFeed.subscribe(config.symbol)
        attachTickFeed(config.id, engine)
        // Подпитка свечами: рабочий 5m (600 баров — перцентили за 500, §3) и 15m для EMA50
        scope.launch {
            val pubApi = BybitApi("", "", BybitEnv.MAINNET)
            runCatching { engine.onCandles5(pubApi.klines(config.symbol, "5", 600)) }
            runCatching { engine.onCandles15(pubApi.klines(config.symbol, "15", 200)) }
            runCatching { engine.onCandles1(pubApi.klines(config.symbol, "1", 120)) }
        }
        ensurePriceLoop()
        prefs.actaBotsWereRunning = true
    }

    /** Ставки комиссий с retry и backoff 1с/3с/9с (P1-12); null — все попытки упали. */
    private suspend fun fetchFeeRatesWithRetry(api: BybitApi, symbol: String): Pair<Double, Double>? {
        var backoffMs = 1_000L
        for (attempt in 1..3) {
            val r = runCatching { api.feeRate(symbol) }.getOrNull()
            if (r != null) return r
            if (attempt < 3) {
                delay(backoffMs)
                backoffMs *= 3
            }
        }
        return null
    }

    /** Живой поток WS-тиков → движок (троттлинг 400 мс, мьютекс на движок). */
    private fun attachTickFeed(id: String, engine: ActaBotEngine) {
        detachTickFeed(id)
        val mutex = tickMutexes.getOrPut(id) { Mutex() }
        val listener = LivePriceFeed.TickListener { symbol, p, bid, ask ->
            if (p <= 0) return@TickListener
            val nowMs = System.currentTimeMillis()
            val last = lastTickDispatch[id] ?: 0L
            if (nowMs - last < 400) return@TickListener
            lastTickDispatch[id] = nowMs
            val spread = if (bid > 0 && ask >= bid) (ask - bid) / ((ask + bid) / 2) * 100 else 0.0
            scope.launch {
                mutex.withLock {
                    runCatching { engine.onTick(p, spread, nowMs) }
                        .onFailure { pushEvent("⚠ $symbol: ошибка тика — ${it.message}") }
                }
            }
        }
        LivePriceFeed.addTickListener(engine.config.symbol, listener)
        tickListeners[id] = listener
    }

    private fun detachTickFeed(id: String) {
        val engine = engines[id]
        val listener = tickListeners.remove(id)
        if (engine != null && listener != null)
            LivePriceFeed.removeTickListener(engine.config.symbol, listener)
        tickMutexes.remove(id)
        lastTickDispatch.remove(id)
    }

    fun stopBot(id: String) {
        if (Platform.serverViewerMode) return
        detachTickFeed(id)
        engines[id]?.let { engine ->
            // R132 (аудит Д3): живой maker-ордер нельзя бросать на бирже без надзора —
            // отменяем ДО остановки (иначе «зомби»-ордер мог исполниться без движка)
            engine.pendingLiveOrderId()?.let { oid ->
                val sym = engine.config.symbol
                scope.launch {
                    runCatching {
                        BybitApi(prefs.apiKey, prefs.apiSecret, prefs.environment).cancelOrder(sym, oid)
                    }.onSuccess { pushEvent("🧹 $sym: maker-лимит отменён при остановке бота") }
                        .onFailure {
                            pushEvent("⚠ $sym: maker-лимит при остановке не отменён (${it.message}) — проверьте ордера на бирже")
                        }
                }
            }
            engine.stop()
            ActaContourJournal.log("СТОП", engine.config.symbol, "бот остановлен (пользователь/система)")
            runCatching { prefs.saveActaSnap(id, engine.snapshotJson()) }
        }
        if (engines.values.none { it.running }) prefs.actaBotsWereRunning = false
    }

    fun stopAll() {
        if (Platform.serverViewerMode) return
        engines.keys.toList().forEach { detachTickFeed(it) }
        engines.values.forEach {
            if (it.running) it.stop("Остановка всех ботов")
        }
        engines.forEach { (id, e) -> runCatching { prefs.saveActaSnap(id, e.snapshotJson()) } }
        prefs.actaBotsWereRunning = false
        priceLoopJob?.cancel()
        priceLoopJob = null
    }

    /** Б2: серверные конфиги и полные состояния для существующих Compose-карточек. */
    fun applyRemoteSnapshot(items: List<Pair<ActaConfig, org.json.JSONObject>>, sharedJournal: List<String>) {
        if (!Platform.serverViewerMode) return
        val configs = items.map { it.first }
        val ids = configs.mapTo(HashSet()) { it.id }
        engines.keys.filter { it !in ids }.forEach { engines.remove(it) }
        items.forEach { (config, json) ->
            val engine = engines.getOrPut(config.id) {
                ActaBotEngine(config, BybitApi("", "", BybitEnv.MAINNET)) { }
            }
            engine.applyViewerJson(json)
        }
        if (_bots.value != configs) _bots.value = configs
        _events.value = sharedJournal
    }

    fun resumeIfNeeded() {
        if (Platform.serverViewerMode || !prefs.actaBotsWereRunning) return
        _bots.value.forEach { startBot(it.id) }
    }

    /**
     * Сервисный цикл (3 с): REST-fallback цен при молчании WS, подпитка свечей
     * 5m/15m (~15 с), funding из тикеров, обновление ставок/эквити (24 ч),
     * fills, partial/close, funding и позиций (live, каждые ~3 с),
     * снапшоты состояния (~1 мин), портфельный дневной стоп.
     */
    private fun ensurePriceLoop() {
        if (priceLoopJob?.isActive == true) return
        // R384: главный ценовой такт АЦТА — контур «АЦТА · Боты»
        priceLoopJob = scope.launch(com.cryptobot.app.data.TrafficMeter.asElement(
            com.cryptobot.app.data.TrafficMeter.ACTA)) {
            while (isActive) {
                val active = engines.values.filter { it.running }
                if (active.isEmpty()) {
                    delay(5_000)
                    continue
                }
                val nowMs = System.currentTimeMillis()
                val tickers = fetchTickerMap()
                // Портфельный уровень: дневной стоп 2.5% по суммарному нетто (§2)
                run {
                    val stamp = nowMs / 86_400_000L
                    if (stamp != portfolioDayStamp) {
                        portfolioDayStamp = stamp
                        portfolioDayStartNet = active.sumOf { it.state.value.realizedNet }
                        if (portfolioHaltDay) {
                            portfolioHaltDay = false
                            pushEvent("🌅 Портфель АЦТА: новые сутки UTC — стоп-день снят")
                        }
                    }
                    val totalNet = active.sumOf { it.state.value.realizedNet }
                    // P0-10: equity — баланс ОДНОГО общего кошелька, а не сумма по ботам
                    // (иначе база стоп-дня завышалась в N раз)
                    val totalEquity = active.map { it.equityUsdt }.filter { it > 0 }.maxOrNull() ?: 1000.0
                    if (!portfolioHaltDay &&
                        totalNet - portfolioDayStartNet <= -0.025 * totalEquity) {
                        portfolioHaltDay = true
                        pushEvent("🧯 ПОРТФЕЛЬ АЦТА: дневной убыток 2.5% — стоп-день для всех движков до 00:00 UTC")
                    }
                    // R164 (Э3): предохранитель профит-контура — убыток контура > 2%
                    // эквити за сутки → пауза новых входов до следующих суток UTC
                    if (stamp != contourDayStamp) {
                        contourDayStamp = stamp
                        contourDayStartNet = totalNet
                        if (contourHaltDay) {
                            contourHaltDay = false
                            ActaContourJournal.log("ДНЕВНОЙ_ИТОГ", "КОНТУР",
                                "новые сутки UTC — пауза контура снята")
                        }
                    }
                    if (!contourHaltDay && totalNet - contourDayStartNet <= -0.02 * totalEquity) {
                        contourHaltDay = true
                        pushEvent("🧯 АЦТА КОНТУР: дневной убыток контура 2% эквити — пауза входов до 00:00 UTC (R164)")
                        ActaContourJournal.log("ПАУЗА_КОНТУРА", "КОНТУР",
                            "дневной убыток > 2% эквити — новые входы приостановлены до следующих суток")
                    }
                    ActaContourJournal.dailyRolloverCheck()
                    val openCount = active.count { it.state.value.pos != null }
                    val openNotional = active.sumOf { it.state.value.pos?.let { p -> p.qty * p.entry } ?: 0.0 }
                    active.forEach {
                        it.portfolioOpenCount = openCount
                        it.portfolioOpenNotional = openNotional
                        it.activeEnginesCount = active.size
                        it.portfolioHalt = portfolioHaltDay || contourHaltDay
                    }
                }
                // Funding из тикеров (ставка + время окна, §3)
                active.forEach { engine ->
                    tickers[engine.config.symbol]?.let { t ->
                        engine.onFunding(t.fundingRate, t.nextFundingTime)
                    }
                }
                for (engine in active) {
                    val sym = engine.config.symbol
                    val wsFresh = LivePriceFeed.lastTickMillis(sym).let { it > 0 && nowMs - it < 6_000 }
                    if (!wsFresh) {
                        val price = tickers[sym]?.lastPrice
                            ?: LivePriceFeed.subscribe(sym).value.takeIf { it > 0 }
                        if (price != null && price > 0) {
                            val mutex = tickMutexes.getOrPut(engine.config.id) { Mutex() }
                            mutex.withLock {
                                runCatching { engine.onTick(price, LivePriceFeed.spreadPct(sym), nowMs) }
                                    .onFailure { pushEvent("⚠ $sym: ошибка тика — ${it.message}") }
                            }
                        }
                    }
                }
                // Свечи ~каждые 15 с
                if (++candleCounter >= 5) {
                    candleCounter = 0
                    val pubApi = BybitApi("", "", BybitEnv.MAINNET)
                    active.forEach { engine ->
                        runCatching { engine.onCandles5(pubApi.klines(engine.config.symbol, "5", 600)) }
                        runCatching { engine.onCandles15(pubApi.klines(engine.config.symbol, "15", 200)) }
                        runCatching { engine.onCandles1(pubApi.klines(engine.config.symbol, "1", 120)) }
                    }
                }
                // Live: fills/funding/позиция сверяются каждый сервисный цикл (~3 с).
                active.filter { !it.config.paperMode }.forEach { engine ->
                    val st = engine.state.value
                    if (st.pending != null || st.pos != null || st.closePending != null) {
                        runCatching { reconcileLive(engine) }
                            .onFailure { pushEvent("⚠ ${engine.config.symbol}: сверка live отложена — ${it.message}; учёт не изменён") }
                    }
                }
                // Ставки комиссий и эквити: плановый рефреш 24 ч; если движок на fallback
                // (!feeRatesLive) — повтор каждые 6 ч, а не через сутки (P1-12, §6)
                val feeRefreshDue = nowMs - lastFeeFetchMs > 24 * 3600_000L ||
                    (nowMs - lastFeeFetchMs > 6 * 3600_000L && active.any { !it.feeRatesLive })
                if (feeRefreshDue && prefs.apiKey.isNotBlank()) {
                    lastFeeFetchMs = nowMs
                    active.forEach { engine ->
                        runCatching {
                            BybitApi(prefs.apiKey, prefs.apiSecret, prefs.environment)
                                .feeRate(engine.config.symbol)
                        }.getOrNull()?.let { (t, m) ->
                            if (engine.config.plan == null) {
                                engine.takerFeeRate = t; engine.makerFeeRate = m; engine.feeRatesLive = true
                            }
                        }
                        runCatching {
                            BybitApi(prefs.apiKey, prefs.apiSecret, prefs.environment).walletBalanceUsdt()
                        }.getOrNull()?.let { bal -> if (bal > 0) engine.equityUsdt = bal }
                    }
                }
                // Персистентность kill-switch'ей (~1 мин)
                if (++snapshotCounter >= 20) {
                    snapshotCounter = 0
                    engines.forEach { (id, e) ->
                        runCatching { prefs.saveActaSnap(id, e.snapshotJson()) }
                    }
                }
                delay(3_000)
            }
        }
    }

    /** Live-сверка только по позициям, ордерам и executions; ACK и тик не являются заполнением. */
    private suspend fun reconcileLive(engine: ActaBotEngine) {
        val api = BybitApi(prefs.apiKey, prefs.apiSecret, prefs.environment)
        val sym = engine.config.symbol
        val st = engine.state.value
        val nowMs = System.currentTimeMillis()
        val pending = st.pending
        val position = st.pos
        val since = pending?.placedMs ?: position?.openTime ?: return
        val positions = api.positions().filter { it.symbol == sym && it.size > 0 }
        val orders = api.openOrdersFull(sym, orderFilter = null)
        val fills = api.executions(sym, (since - 10_000L).coerceAtLeast(0L))

        if (pending != null) {
            val actual = positions.firstOrNull { it.side == pending.side }
            val entryFills = fills.filter {
                it.side == pending.side && it.qty > 0.0 && it.price > 0.0 &&
                    if (pending.orderLinkId.isNotBlank()) it.orderLinkId == pending.orderLinkId
                    else pending.orderId.isNotBlank() && it.orderId == pending.orderId
            }
            val orderActive = orders.any {
                (pending.orderId.isNotBlank() && it.optString("orderId") == pending.orderId) ||
                    (pending.orderLinkId.isNotBlank() && it.optString("orderLinkId") == pending.orderLinkId)
            }
            if (entryFills.isNotEmpty()) {
                val filledQty = entryFills.sumOf { it.qty }
                if (orderActive) {
                    engine.markPendingPartial(filledQty)
                } else if (actual != null) {
                    // Остаток maker уже отменён движком; финализируем только фактически исполненный объём.
                    engine.confirmPendingLiveFills(entryFills, actual.size, nowMs)
                    pushEvent("✅ $sym: вход подтверждён ${entryFills.size} execution(s), объём ${"%.8f".format(filledQty)}")
                } else {
                    // Вход и выход успели исполниться между сверками: восстанавливаем оба по fills.
                    engine.confirmPendingLiveFills(entryFills, filledQty, nowMs)
                    engine.onExternalClose(fills, nowMs)
                }
            } else if (!orderActive) {
                if (actual == null) {
                    engine.failPendingLive("ордер исчез без позиции и executions — отклонён/отменён")
                } else if (pending.orderLinkId.isBlank()) {
                    // Только legacy-снимок: управление сохраняем, результат не допускаем к обучению.
                    engine.confirmPendingLive(actual.entryPrice, nowMs)
                    pushEvent("⚠ $sym: legacy-вход восстановлен без executions — результат кампании не для обучения")
                } else {
                    pushEvent("⚠ $sym: позиция есть, но fills нашего входа не найдены — подтверждение отложено")
                }
            }
            return
        }

        if (position != null) {
            val actualQty = positions.firstOrNull { it.side == position.side }?.size ?: 0.0
            val funding = runCatching { api.fundingLogStrict(sym, (position.openTime - 1_000L).coerceAtLeast(0L)) }
            funding.onSuccess { engine.applyLiveFunding(it) }
            if (funding.isFailure && actualQty <= 1e-8) {
                // Ноль funding без успешного ответа не выдумываем: терминальный итог недоверенный.
                engine.markCurrentResultUntrusted()
            }
            val cp = st.closePending
            if (cp != null) {
                engine.confirmCloseLiveFills(fills, actualQty, nowMs)
                if (actualQty <= 1e-8) {
                    // Если наших fills нет, позицию закрыл внешний стоп/ручной ордер.
                    engine.onExternalClose(fills, nowMs)
                } else {
                    val active = orders.any { it.optString("orderLinkId") == cp.orderLinkId }
                    val known = st.ledger?.exitExecIds.orEmpty()
                    val hasNewOwnFill = fills.any {
                        it.orderLinkId == cp.orderLinkId && it.execId.isNotBlank() && it.execId !in known
                    }
                    if (!active && !hasNewOwnFill && nowMs - cp.placedMs > 5_000L) {
                        engine.releaseRejectedClosePending()
                        pushEvent("⚠ $sym: выход не исполнен/частично исполнен и уже неактивен — остаток снова под управлением")
                    }
                }
            } else {
                // Внешний partial/full close и расхождение qty — по фактическим executions.
                engine.reconcileExternalPosition(fills, actualQty, nowMs)
            }
        }
    }

    private suspend fun currentPrice(symbol: String): Double {
        val ws = LivePriceFeed.subscribe(symbol).value
        if (ws > 0) return ws
        return fetchTickerMap()[symbol]?.lastPrice ?: 0.0
    }

    private suspend fun fetchTickerMap(): Map<String, Ticker> {
        val api = BybitApi("", "", BybitEnv.MAINNET)
        return runCatching {
            api.tickers("linear").associateBy { it.symbol }
        }.getOrDefault(emptyMap())
    }

    companion object {
        @Volatile
        private var instance: ActaBotManager? = null

        /** R291: доступ к уже созданному менеджеру БЕЗ создания — трекер
         *  траекторий не должен инициировать подсистему АЦТА. */
        fun peek(): ActaBotManager? = instance

        fun get(): ActaBotManager =
            instance ?: synchronized(this) {
                instance ?: ActaBotManager().also {
                    instance = it
                    // R291 «ТЕЛЕМЕТРИЯ ТРАЕКТОРИЙ»: read-only витрина позиций
                    // АЦТА для блок-агностичного трекера (нулевые полномочия).
                    TrajectoryTracker.registerProvider("ACTA") {
                        peek()?.trajectorySamples().orEmpty()
                    }
                    TrajectoryTracker.attach()
                }
            }
    }

    /**
     * R291: витрина открытых позиций АЦТА для TrajectoryTracker.
     * Честные ограничения v1: стоп/тейк — ПЕРВОНАЧАЛЬНЫЕ уровни цикла
     * (stopPct/tp1Pct от входа); живой трал движка и безубыток после TP1
     * здесь не отражаются (кандидат v1.1 — экспортировать текущий стоп из
     * движка). Плечо не задано (риск-модель АЦТА в % эквити) — lev=0.
     */
    fun trajectorySamples(): List<TrajectoryTracker.PosSample> {
        val out = ArrayList<TrajectoryTracker.PosSample>(_bots.value.size)
        _bots.value.forEach { cfg ->
            val st = engines[cfg.id]?.state?.value ?: return@forEach
            val p = st.pos ?: return@forEach
            if (!p.isOpen || st.lastPrice <= 0 || p.entry <= 0) return@forEach
            val isLong = p.side == com.cryptobot.app.data.Side.BUY
            val dirSgn = if (isLong) 1.0 else -1.0
            val sl = if (p.stopPct > 0) p.entry * (1.0 - dirSgn * p.stopPct / 100.0) else 0.0
            val tp = if (p.tp1Pct > 0) p.entry * (1.0 + dirSgn * p.tp1Pct / 100.0) else 0.0
            out.add(TrajectoryTracker.PosSample(
                engine = "ACTA", pid = cfg.id, symbol = cfg.symbol,
                side = if (isLong) "L" else "S",
                qty = p.qty, entry = p.entry, price = st.lastPrice,
                leverage = 0.0, sl = sl, tp = tp, openTimeMs = p.openTime,
                extras = buildMap {
                    put("mod", p.module)
                    val reg = st.regime.ifEmpty { p.regime }
                    if (reg.isNotEmpty()) put("reg", reg)
                    if (p.score != 0.0) put("sc", "%.1f".format(p.score))
                    put("md", if (cfg.paperMode) "PAPER" else "REAL")
                    if (p.tp1Done) put("t1", "1")
                }))
        }
        return out
    }
}
