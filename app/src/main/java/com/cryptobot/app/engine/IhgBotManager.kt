package com.cryptobot.app.engine

import android.content.Context
import com.cryptobot.app.bybit.BybitApi
import com.cryptobot.app.bybit.BybitEnv
import com.cryptobot.app.bybit.BybitPortfolio
import com.cryptobot.app.data.Side
import com.cryptobot.app.data.Prefs
import com.cryptobot.app.indicators.Indicators
import com.cryptobot.app.rescue.PimReport
import com.cryptobot.app.rescue.PositionForecast
import com.cryptobot.app.rescue.RescueAction
import com.cryptobot.app.rescue.RescueAdvisor
import com.cryptobot.app.rescue.RescueReport
import com.cryptobot.app.rescue.S7Calc
import com.cryptobot.app.rescue.S7Observation
import com.cryptobot.app.rescue.S7Plan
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

// ═══════════════ R301/R366: ОРКЕСТРАТОР контура IHG-2 — вкладка «Боты» ═══════════════
// К2 (аудит 07.12): менеджер расщеплён на четыре связных класса. Этот
// ОРКЕСТРАТОР владеет жизненным циклом и циклом цен; рыночный фид — в
// IhgFeedAdapter (сканер заданий, структурный контекст R313, радар), запись
// снимков — в IhgPersister (один путь записи, дефект М3), хождение на биржу —
// в IhgExecutor (LIVE-действия/сверки/поток исполнений). Команды рождаются
// только в Ihg2PolicyCenter.decide (R365). Здесь: запуск/стоп ядер Ihg2Engine
// (СИМ = зеркало биржи, LIVE = PostOnly), такты политики (5с) и пульса (10 мин),
// купол R317, цель бота, консольные домены S7/Спасателя, журналы, витрины.
// IHG-1 (IhgEngine), тень «НЕВИДИМКА», автопилот, тюнер, облачный аналитик и
// вся uplink-machinery Криптогуру удалены навсегда.

/** Биржевые позиции сторон по символу (агрегат Bybit) — карточка монеты и
 *  блок «Позиции ботов (биржа Bybit)». */
data class IhgExchPos(
    val symbol: String = "",
    val longQty: Double = 0.0, val longAvg: Double = 0.0,
    val longUPnl: Double = 0.0, val longLiq: Double = 0.0,
    val shortQty: Double = 0.0, val shortAvg: Double = 0.0,
    val shortUPnl: Double = 0.0, val shortLiq: Double = 0.0,
    val longSl: Double = 0.0, val longTp: Double = 0.0,
    val shortSl: Double = 0.0, val shortTp: Double = 0.0,
    val longLev: Double = 0.0, val shortLev: Double = 0.0,
    val mark: Double = 0.0,
    val syncMs: Long = 0L,
)

class IhgBotManager private constructor(internal val context: Context) {

    internal val prefs = Prefs(context)
    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default +
        kotlinx.coroutines.CoroutineExceptionHandler { _, t ->
            pushEvent("⚠ внутренняя ошибка менеджера IHG: ${t.javaClass.simpleName}: ${t.message}")
        })

    internal val engines = java.util.concurrent.ConcurrentHashMap<String, Ihg2Engine>()
    // R365: ОДИН Policy на бота — команды рождаются только в Ihg2PolicyCenter.decide
    internal val policies = java.util.concurrent.ConcurrentHashMap<String, Ihg2PolicyCenter>()
    // Общий TCN-советник: владение — у PolicyCenter каждого бота; здесь остаётся
    // только консольный канал (uiState/LIVE-допуск/ledger) для остановленных ботов.
    private val neuralCenter by lazy {
        IhgNeuralCenter(java.io.File(context.filesDir, "ihg_neural"))
    }

    // R366 (К2): четырёхзвенная структура контура — Оркестратор (этот класс) +
    // FeedAdapter (фид) + Persister (снимки) + Executor (биржа)
    internal val feedAdapter = IhgFeedAdapter(this)
    internal val persister = IhgPersister(this)
    internal val executor = IhgExecutor(this)

    init {
        // Реестр занятости портфеля — провайдер IHG-контура (замороженная маржа корзин)
        PortfolioOccupancy.register {
            runCatching {
                engines.values.mapNotNull { e ->
                    val st = e.state.value
                    val detail = buildString {
                        if (st.qtyL > 0) append("ЛОНГ маржа ${"%.2f".format(st.frzL)} USDT")
                        if (st.qtyS > 0) {
                            if (isNotEmpty()) append(" · ")
                            append("ШОРТ маржа ${"%.2f".format(st.frzS)} USDT")
                        }
                    }
                    if (detail.isEmpty()) null
                    else e.config.symbol to PortfolioOccupancy.Occupant("IHG", detail)
                }.toMap()
            }.getOrDefault(emptyMap())
        }
    }

    internal val _bots = MutableStateFlow(prefs.loadIhgBots())
    val bots: StateFlow<List<IhgConfig>> = _bots

    // Журнал общий (суточный цикл) + персональные журналы ботов
    private val journalTs =
        java.util.concurrent.CopyOnWriteArrayList<Pair<Long, String>>(prefs.loadGridEventsTs())
    private val _events = MutableStateFlow<List<String>>(journalTs.map { it.second })
    val events: StateFlow<List<String>> = _events
    private val journalByBot = java.util.concurrent.ConcurrentHashMap<String,
        java.util.concurrent.CopyOnWriteArrayList<Pair<Long, String>>>()
    private val _botEvents = MutableStateFlow<Map<String, List<String>>>(emptyMap())
    val botEvents: StateFlow<Map<String, List<String>>> = _botEvents

    private var priceLoopJob: kotlinx.coroutines.Job? = null
    private val feeCache = mutableMapOf<String, Triple<Long, Double, Double>>()

    /** Runtime-контекст ядра: метки каденсов, биржевая правда сверки (Спасатель). */
    internal data class Runtime(
        var lastExecTs: Long = 0L,
        var lastFundingTs: Long = 0L,
        var lastSyncMs: Long = 0L,
        var lastTickMs: Long = 0L,
        var lastEngineTickMs: Long = 0L,
        var lastRestPollMs: Long = 0L,
        var lastCandleMs: Long = 0L,      // R310-В1: каденс опроса баров 1м
        var lastBrainMs: Long = 0L,
        var lastExecPollMs: Long = 0L,
        var lastPersistMs: Long = 0L,
        var ready: Boolean = false,     // R305: ядро собрано и восстановлено — цикл/персист видят только ready
        var lastPulseMs: Long = 0L,     // R305: пульс нейросети (10 мин)
        var lastReportedRealized: Double = 0.0,
        var instr: BybitApi.InstrumentRules? = null,
        // биржевая правда сторон из сверки (ликвидация/защита) — Спасатель
        var exchLiqL: Double = 0.0, var exchLiqS: Double = 0.0,
        var exchSlL: Double = 0.0, var exchSlS: Double = 0.0,
        var exchTpL: Double = 0.0, var exchTpS: Double = 0.0,
        var atrDayFrac: Double = 0.0,   // дневной ATR (доля цены) — вход PIM
    )
    internal val runtimes = mutableMapOf<String, Runtime>()

    /** R417: боты, чей такт цены сейчас изолирован сбоем (для однократного
     *  события в журнал вместо спама каждый цикл). */
    private val tickFailBots = mutableSetOf<String>()

    init {
        // R367: однократная миграция R172 (геометрия/контуры концепции) удалена
        // вместе с мёртвыми ручками IHG-1 — все установки давно на версии ≥1.
        // Миграция v4.27.0: классический грид заменён на IHG
        if (prefs.legacyGridBotsExist()) {
            prefs.clearLegacyGridBots()
            pushEvent("♾ Алгоритм вкладки «Боты» заменён на Infinity Hedge Grid: " +
                "старые сеточные конфиги удалены. Создайте IHG-бота заново.")
        }
        // R301: сироты упразднённых миров (снимки IHG-1, тень «ihg2_shadow_»)
        // выметаются с устройства навсегда
        prefs.purgeLegacyIhgKeys()
        // Отдельный сканер IHG: восстанавливаем только реально нужные задания.
        feedAdapter.restoreProtectiveScanTasks()
        feedAdapter.feedScanner.ensureRunning()
        // Персональные журналы поднимаем сразу (после перезапуска не пустые)
        _bots.value.forEach { b ->
            val jl = journalByBot.getOrPut(b.id) {
                java.util.concurrent.CopyOnWriteArrayList(prefs.loadBotEventsTs(b.id))
            }
            if (jl.isNotEmpty())
                _botEvents.value = _botEvents.value + (b.id to jl.map { it.second })
        }
    }

    // ═══════════════ ПУБЛИЧНОЕ API ═══════════════

    fun statesOf(id: String): StateFlow<Ihg2State>? = engines[id]?.state

    fun makerFeeOf(id: String): Double = IhgDoctrine.MAKER_FEE

    /** Снимок радара манипуляций символа для сканера Б1 (null — радара нет,
     *  «нет данных → нет вето» на стороне читателя). */
    data class IhgRadarSnap(val precursor: Int, val predictDir: Int, val chronoProven: Boolean)

    fun radarSnapOf(symbol: String, nowMs: Long): IhgRadarSnap? {
        val r = feedAdapter.radarPeek(symbol) ?: return null
        return IhgRadarSnap(
            precursor = r.manipPrecursor(nowMs, IhgRadar.MANIP_WINDOW_MIN * 60_000L),
            predictDir = r.predictDir(nowMs),
            chronoProven = r.chronoProven())
    }

    /** Радар символа — владение у FeedAdapter (R366); канал внутри контура. */
    internal fun radarOf(symbol: String): IhgRadar = feedAdapter.radarOf(symbol)

    /** Версия карты движков — UI перечитывает statesOf при её изменении. */
    private val _enginesVersion = MutableStateFlow(0)
    val enginesVersion: StateFlow<Int> = _enginesVersion
    private fun bumpEngines() { _enginesVersion.value++ }

    // Последний известный баланс портфеля Bybit (UTA, USDT) — карточка результативности
    private val _walletEquity = MutableStateFlow(prefs.ihgWalletEquityUsdt)
    val walletEquity: StateFlow<Double> = _walletEquity
    internal fun noteWalletEquity(v: Double) {
        if (v <= 0) return
        _walletEquity.value = v
        prefs.ihgWalletEquityUsdt = v
        prefs.ihgWalletEquityMs = System.currentTimeMillis()
    }

    // Биржевые позиции сторон по символу (сверка LIVE-ботов)
    internal val _exchangePos = MutableStateFlow<Map<String, IhgExchPos>>(emptyMap())
    val exchangePos: StateFlow<Map<String, IhgExchPos>> = _exchangePos

    fun resetAllStats() {
        _bots.value.forEach { cfg ->
            engines[cfg.id]?.stop()
            engines.remove(cfg.id)
            policies.remove(cfg.id)
            runtimes.remove(cfg.id)
            prefs.deleteIhg2State(cfg.id)
            prefs.deleteIhg2Brain(cfg.id)
            prefs.deleteIhg2RealizedAccum(cfg.id)
            feedAdapter.scanSpecs.remove(cfg.id)
            feedAdapter.feedScanner.removeTask(cfg.id)
        }
        bumpEngines()
        prefs.resetGridStats()
        pushEvent("📊 Результативность IHG: вся статистика обнулена")
    }

    /** Ф14: «одна монета = один бот» — дубликат символа отклоняется всегда. */
    fun addBot(config: IhgConfig): Boolean {
        if (_bots.value.any { it.symbol == config.symbol }) {
            pushEvent("⛔ ${config.symbol}: бот по этой монете уже существует — дубликат отклонён (Ф14)")
            return false
        }
        val list = _bots.value + config
        _bots.value = list
        prefs.saveIhgBots(list)
        pushEvent("➕ ${config.symbol}: бот создан (${if (config.paperMode) "СИМУЛЯЦИЯ" else "LIVE"}, " +
            "плечо ${config.leverage}x) — IHG-2 с нейросетью в работе с первого тика")
        return true
    }

    fun removeBot(id: String) {
        val eng = engines[id]
        if (eng != null) {
            eng.stop()
            // Ф13: ветка «оставить позиции с TP на бирже» — тейки не снимаем
            if (eng.config.liveMode) {
                scope.launch { runCatching { executor.executeActions(eng, eng.drainActions()) } }
            }
        }
        deleteBotRecord(id)
    }

    /**
     * Ф13: «закрыть позиции тейкером и удалить». Запись удаляется ТОЛЬКО когда
     * позиции фактически закрыты биржей (или их нет / СИМ). До подтверждения
     * TP остаются на бирже — позиция ни на мгновение без защиты.
     */
    fun removeBotWithTakerClose(id: String) {
        val eng = engines[id]
        val st = eng?.state?.value ?: prefs.loadIhg2State(id)?.let { ihg2StateFromJson(it) }
        val cfg = _bots.value.firstOrNull { it.id == id } ?: eng?.config?.let {
            _bots.value.firstOrNull { b -> b.id == id }
        }
        if (cfg == null) { deleteBotRecord(id); return }
        val sym = cfg.symbol
        val legsFilled = st?.legs?.filter { it.status == Ihg2LegStatus.FILLED } ?: emptyList()
        if (st == null || legsFilled.isEmpty()) {
            // позиций нет — обычное удаление со снятием всех ордеров I2-
            eng?.stop()
            if (eng != null && eng.config.liveMode) scope.launch {
                runCatching { executor.executeActions(eng, eng.drainActions()) }
                runCatching { executor.cancelAllOurOrders(sym) }
            }
            deleteBotRecord(id)
            return
        }
        eng?.stop()
        scope.launch {
            var failed = false
            if (!cfg.paperMode) {
                val api = BybitApi(prefs.apiKey, prefs.apiSecret, prefs.environment)
                // входы отзываем, TP ПОКА остаются — защита на время закрытия
                eng?.let { runCatching { executor.executeActions(it, it.drainActions()) } }
                for (side in IhgLegSide.entries) {
                    val qty = legsFilled.filter { it.side == side }.sumOf { it.qty }
                    if (qty <= 0) continue
                    val apiSide = if (side == IhgLegSide.LONG) Side.BUY else Side.SELL
                    val sideTxt = if (side == IhgLegSide.LONG) "ЛОНГ" else "ШОРТ"
                    val qtyText = runtimes[id]?.instr
                        ?.let { BybitApi.formatByStep(qty, it.qtyStep) } ?: qty.toString()
                    runCatching {
                        api.closePosition(sym, apiSide, qtyText,
                            positionIdx = if (side == IhgLegSide.LONG) 1 else 2)
                    }.onSuccess {
                        pushEvent("✂ $sym: позиция $sideTxt ($qtyText) закрыта тейкером перед удалением (Ф13)")
                    }.onFailure {
                        failed = true
                        pushEvent("🚨 $sym: не удалось закрыть $sideTxt тейкером — " +
                            "${it.message}; закройте её в Bybit вручную (Ф13)")
                    }
                }
            }
            if (failed) {
                pushEvent("🚨 $sym: удаление отменено — не все позиции закрыты; бот " +
                    "оставлен в списке остановленным, TP позиций сохранены на бирже (Ф13)")
            } else {
                if (!cfg.paperMode) runCatching { executor.cancelAllOurOrders(sym) }
                deleteBotRecord(id)
            }
        }
    }

    /** Общий хвост удаления бота. */
    private fun deleteBotRecord(id: String) {
        val sym0 = _bots.value.firstOrNull { it.id == id }?.symbol
        feedAdapter.scanSpecs.remove(id)
        feedAdapter.feedScanner.removeTask(id)
        engines.remove(id)
        policies.remove(id)
        runtimes.remove(id)
        bumpEngines()
        prefs.deleteIhg2State(id)
        prefs.deleteIhg2Brain(id)
        prefs.deleteIhg2RealizedAccum(id)
        persister.removeWarn(id)
        val list = _bots.value.filter { it.id != id }
        _bots.value = list
        prefs.saveIhgBots(list)
        // радар живёт, пока на символе есть боты
        if (sym0 != null && list.none { it.symbol == sym0 }) {
            feedAdapter.removeRadar(sym0)
            rescueAdvisors.keys.removeAll { it.startsWith("$sym0|") }
        }
        journalByBot.remove(id)
        _botEvents.value = _botEvents.value - id
        startFailedAtMs.remove(id)
        startFailReason.remove(id)
        startMutexes.remove(id)
        if (list.isEmpty()) stopAll()
    }

    // ── запуск / остановка ──

    private val startMutexes = mutableMapOf<String, Mutex>()
    private val startFailedAtMs = mutableMapOf<String, Long>()
    private val startFailReason = mutableMapOf<String, String>()
    private val startRetryCount = mutableMapOf<String, Int>()   // R305: автоповторы запуска
    fun startFailReasonOf(id: String): String? = startFailReason[id]

    fun startBot(id: String, manual: Boolean = true) {
        val config = _bots.value.firstOrNull { it.id == id } ?: return
        if (engines[id]?.running == true) return
        if (manual) startRetryCount.remove(id)
        if (!manual) {
            val failedAt = startFailedAtMs[id] ?: 0L
            if (failedAt > 0 && System.currentTimeMillis() - failedAt < START_FAIL_COOLDOWN_MS) return
        }
        scope.launch {
            startMutexes.getOrPut(id) { Mutex() }.withLock {
                if (engines[id]?.running == true) return@withLock
                val ok = runCatching { startBotInternal(config) }.getOrElse { e ->
                    pushEvent("⛔ ${config.symbol}: сбой запуска — " +
                        (e.message ?: e.javaClass.simpleName))
                    startFailReason[id] = "сбой запуска: " +
                        (e.message ?: e.javaClass.simpleName)
                    engines.remove(id); policies.remove(id); runtimes.remove(id); bumpEngines()
                    feedAdapter.scanSpecs.remove(id); feedAdapter.feedScanner.removeTask(id)
                    feedAdapter.restoreProtectiveScanTasks()
                    false
                }
                if (ok) { startFailedAtMs.remove(id); startFailReason.remove(id)
                    startRetryCount.remove(id) }
                else {
                    startFailedAtMs[id] = System.currentTimeMillis()
                    if (!manual) scheduleStartRetry(id, config.symbol)
                }
            }
        }
    }

    private suspend fun startBotInternal(config: IhgConfig): Boolean {
        val id = config.id
        val api = BybitApi(prefs.apiKey, prefs.apiSecret, prefs.environment)
        engines.remove(id)
        val engine = Ihg2Engine(config,
            onEvent = { msg -> pushEvent(msg) })
        // R365: единый центр политики бота (правила+EWMA мозг + TCN-советник)
        val policy = Ihg2PolicyCenter(config.id, config.symbol, Ihg2Brain(engine.config), neuralCenter)
        engines[id] = engine
        policies[id] = policy
        bumpEngines()
        val rt = Runtime(lastExecTs = System.currentTimeMillis() - 60_000,
            lastFundingTs = System.currentTimeMillis() - 8 * 3_600_000L)
        runtimes[id] = rt

        fun fail(reason: String): Boolean {
            startFailReason[id] = reason
            engines.remove(id); policies.remove(id); runtimes.remove(id)
            feedAdapter.scanSpecs.remove(id); feedAdapter.feedScanner.removeTask(id)
            feedAdapter.restoreProtectiveScanTasks()
            bumpEngines()
            return false
        }

        // Политика выдаёт персональное BOOTSTRAP-задание ДО первой загрузки.
        val bootstrap = policy.scanTask(engine.state.value, System.currentTimeMillis(),
            feedAdapter.scanSpecs[id], feedReady = false, bootstrapping = true)
        if (bootstrap != null) {
            feedAdapter.scanSpecs[id] = bootstrap
            feedAdapter.feedScanner.upsertTask(bootstrap)
        }
        runCatching { feedAdapter.feedScanner.refreshTaskNow(id, full = true) }
        // Правила инструмента — публичный эндпоинт (шаг лота/минимумы)
        val rules = fetchInstrumentRules(api, config.symbol)
        if (rules.first == null) {
            pushEvent("⛔ ${config.symbol}: спецификация инструмента недоступна после 4 попыток — " +
                "${rules.second ?: "нет ответа"}. Проверьте сеть/VPN и среду Bybit (Настройки). Бот не запущен.")
            return fail("спецификация инструмента недоступна (${rules.second ?: "нет ответа"}) — сеть/VPN/среда Bybit")
        }
        rt.instr = rules.first
        pushEvent("📐 ${config.symbol}: шаг объёма ${rt.instr!!.qtyStep}, мин. ордер " +
            "${rt.instr!!.minOrderQty}, мин. номинал ${rt.instr!!.minNotionalValue} USDT")

        // Ставки комиссий — доктринальные константы (IhgDoctrine); фактический
        // тариф аккаунта только для события, LIVE — fail-closed без ответа
        val fees = fetchFeeRates(api, config.symbol)
        if (fees != null) {
            pushEvent("🧾 ${config.symbol}: тариф аккаунта — taker " +
                "${"%.4f".format(fees.first * 100)}%, maker " +
                "${"%.4f".format(fees.second * 100)}% (ордера IHG-2 — Limit PostOnly, maker)")
        } else if (!config.paperMode) {
            pushEvent("⛔ ${config.symbol}: ставки комиссий недоступны после 3 попыток — не запущен")
            return fail("ставки комиссий Bybit недоступны после 3 попыток")
        }
        policy.updateConfig(engine.config)   // R305: конфиг доехал до политики

        if (!config.paperMode) {
            // LIVE: проверка ключа — до любых ордеров
            val keyCheck = runCatching { api.checkApiKey() }
            if (keyCheck.isFailure) {
                pushEvent("⛔ ${config.symbol}: боевой режим не запущен — " +
                    "${keyCheck.exceptionOrNull()?.message}. Проверьте ключи: " +
                    "Настройки → «Проверить ключи на Bybit».")
                return fail("проверка API-ключа не пройдена: ${keyCheck.exceptionOrNull()?.message}")
            }
            // Хедж-режим обязателен: двусторонние позиции (positionIdx 1/2)
            val hedge = runCatching { api.detectPositionMode() }.getOrDefault(false) ||
                runCatching { api.switchToHedgeMode() }.getOrDefault(false)
            if (!hedge) {
                pushEvent("⛔ ${config.symbol}: IHG-2 требует Hedge Mode (двусторонние позиции). " +
                    "Включите в Bybit: Настройки деривативов → Режим позиции → Hedge Mode " +
                    "(нельзя переключить при открытых позициях/ордерах). Бот не запущен.")
                return fail("Hedge Mode не активен — при открытых позициях/ордерах он не переключается; включите его в Bybit")
            }
            pushEvent("🧭 ${config.symbol}: Hedge Mode активен — лонг и шорт одновременно")
            runCatching { api.setLeverage(config.symbol,
                config.leverage.coerceIn(1, config.maxLeverage.coerceAtLeast(1))) }
            // Зеркало портфеля LIVE = баланс кошелька
            val (balOnly, eqWithUpnl) = runCatching { api.walletUsdtPair() }.getOrDefault(0.0 to 0.0)
            noteWalletEquity(eqWithUpnl)
            if (balOnly > 0) engine.setMirror(eqWithUpnl.takeIf { it > 0 } ?: balOnly, balOnly)
        } else {
            // СИМ: зеркало портфеля Bybit из обозревателя (или стартовый баланс карточки)
            _simPortfolio.value?.let { engine.setMirror(it.equity, it.available) }
        }

        // Прайминг контекста (ATR/ADX быстрого ТФ, тренд, фандинг) — шаг известен
        // с первой минуты; радар получает поток с первого тика
        runCatching { feedAdapter.primeContext(engine, rt) }
        radarOf(config.symbol)

        val price = feedAdapter.feedScanner.snapshot(id)?.price ?: 0.0
        if (price <= 0) {
            pushEvent("⚠ ${config.symbol}: сканер данных не вернул цену, бот не запущен")
            return fail("сканер данных не вернул цену — повторите запуск через несколько секунд")
        }
        // Восстановление состояния ядра и мозга до первого тика — Persister (R366)
        persister.restoreState(config, engine, policy)

        // R305: зеркало СИМ перечитываем ПОСЛЕ restore — снимок нёс устаревшее
        if (config.paperMode) _simPortfolio.value?.let { engine.setMirror(it.equity, it.available) }
        // R305: ядро оживает только теперь — собрано и восстановлено. До этого
        // момента цикл цен/персист его не видели (ready-стража): пустое
        // состояние не имеет права затирать живой снимок (урок 47.68)
        if (engines[id] !== engine) {
            pushEvent("⏹ ${config.symbol}: запуск отменён — бот остановлен или удалён во время старта")
            runtimes.remove(id); policies.remove(id)
            return false
        }
        rt.ready = true
        engine.activate()
        feedAdapter.syncScannerTasks(System.currentTimeMillis())
        // R319: план S7 переживает рестарт (щит и ручные тейки восстановило
        // ядро из снимка; здесь — журнально-расчётная часть контура)
        prefs.loadS7Plan(id)?.let { json ->
            S7Plan.fromJson(json)?.let { plan ->
                if (!plan.done) {
                    _s7Plans.value = _s7Plans.value + (id to plan)
                    pushS7Event("${config.symbol}: контур S7 восстановлен после рестарта " +
                        "(выстрелов ${plan.shots}, сторона ${plan.side})")
                } else prefs.clearS7Plan(id)
            }
        }

        // LIVE: сверка «сирот» и адопция позиций — при первой сверке (60с)
        feedAdapter.feedScanner.ensureRunning()
        ensurePriceLoop()
        ensureSimPortfolioMirror()
        ensureRescueObserver()
        prefs.gridBotsWereRunning = true
        rt.lastReportedRealized = engine.state.value.realizedPnl
        val simModeTxt = if (config.simEquityOverrideUsdt > 0)
            "СИМУЛЯЦИЯ — ручной эквити ${"%.0f".format(config.simEquityOverrideUsdt)} USDT (зеркало отключено)"
        else "СИМУЛЯЦИЯ — зеркало портфеля Bybit"
        pushEvent("▶ ${config.symbol}: IHG-2 запущен (${if (config.paperMode) simModeTxt else "LIVE — боевые ордера PostOnly"}). " +
            "Мозг активен с первого тика; новый ордер — только по свежему APPROVED-плану Entry Core")
        // Настройки оператора — ограничения исполнения, не механическая геометрия входа.
        pushEvent("🎛 ${config.symbol}: ограничения перехвачены — плечо ${engine.config.leverage}x, " +
            "потолок маржи " + (if (engine.config.autoLegSizing)
                "${"%.1f".format(engine.config.legEquityPct)}% эквити"
             else "фикс ${"%.0f".format(engine.config.legMarginUsdt)} USDT") +
            "; предохранитель тренда ${"%.1f".format(IhgDoctrine.TREND_FLOAT_STOP_PCT)}% эквити. " +
            "Старые корзины сопровождают R318 и S7")
        return true
    }

    fun stopBot(id: String) {
        startRetryCount.remove(id)   // запланированный автоповтор не воскресит остановленного (плюс стража run:false)
        val eng = engines[id]
        if (eng == null) {
            persister.markSnapshotStopped(id)
            feedAdapter.scanSpecs.remove(id); feedAdapter.feedScanner.removeTask(id)
            feedAdapter.restoreProtectiveScanTasks()
            return
        }
        eng.stop()
        if (runtimes[id]?.ready == true) {
            // LIVE: drain отзывов входов; TP позиций остаются (доктрина Ф2)
            if (eng.config.liveMode) {
                scope.launch { runCatching { executor.executeActions(eng, eng.drainActions()) } }
                if (eng.state.value.legs.any { it.status == Ihg2LegStatus.FILLED })
                    pushEvent("🛡 ${eng.config.symbol}: входы отозваны; единый TP позиций ОСТАВЛЕН " +
                        "на бирже — позиции под защитой тейков до вашего решения (Ф2)")
                executor.applyStopLossOnStop(eng)
            }
            // Снимок ПОСЛЕ остановки (running=false) — автозапуск не воскрешает
            // осознанно остановленного бота
            persister.persistEngine(id, eng, System.currentTimeMillis(), force = true)
            persister.persistBrain(id)
        } else {
            // R305: стоп во время старта — недособранное ядро ПУСТОЕ, его
            // состояние не персистим; живой снимок не трогаем, только метка
            // «осознанно остановлен». Ядро вычёркивается: старт-контур сам
            // оборвётся на проверке engines[id] !== engine
            persister.markSnapshotStopped(id)
            engines.remove(id); policies.remove(id); runtimes.remove(id); bumpEngines()
        }
        pushEvent("⏹ ${eng.config.symbol}: остановлен оператором — автозапуск не воскресит; " +
            "старт кнопкой перехватит текущие настройки карточки")
        if (engines.values.none { it.running }) prefs.gridBotsWereRunning = false
        feedAdapter.syncScannerTasks(System.currentTimeMillis())
    }

    /** R305: автоповтор запуска с нарастающей паузой (1→2→4→8→15 мин, максимум
     *  5 попыток). Сетевой шторм в момент обновления больше не выглядит как
     *  «всё встало»: бот доезжает сам, журнал честно показывает попытки.
     *  Стражи: бот не запущен, флот не остановлен, снимок не «run:false». */
    private fun scheduleStartRetry(id: String, symbol: String) {
        val n = (startRetryCount[id] ?: 0) + 1
        startRetryCount[id] = n
        if (n > RETRY_MAX) {
            pushEvent("⛔ $symbol: автозапуск прекращён после $RETRY_MAX попыток — " +
                "проверьте сеть/VPN; запуск — кнопкой в карточке")
            return
        }
        val delayMs = (RETRY_BASE_MS shl (n - 1)).coerceAtMost(RETRY_MAX_MS)
        pushEvent("🔄 $symbol: повтор запуска через ${delayMs / 60_000L} мин (попытка $n/$RETRY_MAX)")
        scope.launch {
            delay(delayMs)
            if (engines[id]?.running == true) return@launch
            if (!prefs.gridBotsWereRunning) return@launch
            val json = prefs.loadIhg2State(id)
            if (json != null && json.contains("\"run\":false")) return@launch
            startBot(id, manual = false)
        }
    }

    fun stopAll() {
        // R305: стоп через единый контур stopBot — включая недособранные ядра
        // (стартующие обрываются меткой run:false, без перезаписи снимков)
        engines.keys.toList().forEach { stopBot(it) }
        prefs.gridBotsWereRunning = false
        priceLoopJob?.cancel()
        priceLoopJob = null
    }

    /**
     * Перезапуск ботов после рестарта приложения. Осознанно остановленный
     * (снимок «run»:false) не воскресает — запуск кнопкой в карточке.
     */
    fun resumeIfNeeded() {
        if (!prefs.gridBotsWereRunning) return
        _bots.value.forEach { cfg ->
            val json = prefs.loadIhg2State(cfg.id)
            if (json != null && json.contains("\"run\":false")) {
                pushEvent("🎯 ${cfg.symbol}: бот был осознанно остановлен — автозапуск " +
                    "пропущен; запуск — кнопкой в карточке")
                return@forEach
            }
            startBot(cfg.id, manual = false)
        }
    }

    // ── настройки карточки (на ходу, без рестарта) ──

    fun setLeverage(id: String, leverage: Int) {
        val cfg = _bots.value.firstOrNull { it.id == id } ?: return
        val lev = leverage.coerceIn(1, cfg.maxLeverage.coerceAtLeast(1))
        if (cfg.leverage == lev) return
        val list = _bots.value.map { if (it.id == id) it.copy(leverage = lev) else it }
        _bots.value = list
        prefs.saveIhgBots(list)
        engines[id]?.config = list.first { it.id == id }
        engines[id]?.let { e -> policies[id]?.updateConfig(e.config) }   // R305: политика на свежей конфигурации
        pushEvent("🎚 ${cfg.symbol}: плечо ${cfg.leverage}x → ${lev}x — номинал ноги = маржа × ${lev}x " +
            "(пересчёт со следующего размещения; позиции и ордера не тронуты)")
        if (engines[id]?.running == true && !cfg.paperMode) {
            scope.launch {
                runCatching {
                    BybitApi(prefs.apiKey, prefs.apiSecret, prefs.environment)
                        .setLeverage(cfg.symbol, lev)
                }.onFailure {
                    pushEvent("⚠ ${cfg.symbol}: плечо ${lev}x не применено на Bybit (${it.message}) — " +
                        "повторится при перезапуске")
                }
            }
        }
    }

    fun setTargetAction(id: String, action: Int) {
        val act = action.coerceIn(0, 2)
        val cfg = _bots.value.firstOrNull { it.id == id } ?: return
        if (cfg.targetAction == act) return
        val list = _bots.value.map { if (it.id == id) it.copy(targetAction = act) else it }
        _bots.value = list
        prefs.saveIhgBots(list)
        val actTxt = when (act) {
            1 -> "перезапуск (цель банкуется, работа продолжается)"
            2 -> "полное закрытие (позиции тейкером, отзыв ВСЕХ ордеров)"
            else -> "стоп бота (TP позиций остаются на бирже)"
        }
        pushEvent("🎯 ${cfg.symbol}: действие по достижению цели — $actTxt")
        // Цель исполняет менеджер на такте: реализованный ПнЛ ядра против targetPnlPct
    }

    /**
     * R301: размер ноги. Авто-режим — % эквити (legEquityPct), фикс — USDT
     * конвертируется в % текущего эквити на момент установки (честно журналируется;
     * дальше размером ноги ведает нейросеть через свои множители).
     */
    fun setLegSizing(id: String, autoSizing: Boolean, legEquityPct: Double, legMarginUsdt: Double) {
        val cfg = _bots.value.firstOrNull { it.id == id } ?: return
        val pct = legEquityPct.coerceIn(0.1, 10.0)
        val usdt = legMarginUsdt.coerceIn(1.0, 100_000.0)
        // R304: фикс-USDT хранится в исходных единицах и считается движком на момент
        // размещения через ihg2LegMarginBase (потолок 10% эквити — тот же, что в авто);
        // гонки «процент от устаревшего эквити» больше нет
        val list = _bots.value.map {
            if (it.id == id) it.copy(autoLegSizing = autoSizing, legEquityPct = pct,
                legMarginUsdt = usdt) else it
        }
        _bots.value = list
        prefs.saveIhgBots(list)
        engines[id]?.let { eng -> eng.config = eng.config.copy(
            autoLegSizing = autoSizing, legEquityPct = pct, legMarginUsdt = usdt)
            policies[id]?.updateConfig(eng.config) }   // R305
        val modeTxt = if (autoSizing) "авто ${"%.1f".format(pct)}% эквити"
            else "фикс ${"%.0f".format(usdt)} USDT (потолок 10% эквити, единый с авто-режимом)"
        pushEvent("🎚 ${cfg.symbol}: маржа ноги → $modeTxt (пересчёт со следующего размещения; " +
            "позиции и ордера не тронуты; на ходу размером ведает нейросеть)")
    }

    /** R369 П1: ручной SIM-эквити. 0.0 = вернуться к зеркалу портфеля Bybit. */
    fun setSimEquityOverride(id: String, usdt: Double) {
        val cfg = _bots.value.firstOrNull { it.id == id } ?: return
        val v = usdt.coerceIn(0.0, 10_000_000.0)
        if (cfg.simEquityOverrideUsdt == v) return
        val list = _bots.value.map {
            if (it.id == id) it.copy(simEquityOverrideUsdt = v) else it
        }
        _bots.value = list
        prefs.saveIhgBots(list)
        engines[id]?.let { eng -> eng.config = eng.config.copy(simEquityOverrideUsdt = v)
            policies[id]?.updateConfig(eng.config) }
        pushEvent("⚖ ${cfg.symbol}: эквити SIM → " +
            if (v > 0) "ручной ${"%.0f".format(v)} USDT (зеркало Bybit отключено; " +
                "сайзинг и потолки — от ручного значения)"
            else "зеркало портфеля Bybit (ручное значение снято)")
    }

    fun setSizingMode(id: String, auto: Boolean) {
        val cfg = _bots.value.firstOrNull { it.id == id } ?: return
        if (cfg.autoLegSizing == auto) return
        val list = _bots.value.map {
            if (it.id == id) it.copy(autoLegSizing = auto) else it
        }
        _bots.value = list
        prefs.saveIhgBots(list)
        engines[id]?.let { eng -> eng.config = eng.config.copy(autoLegSizing = auto)
            policies[id]?.updateConfig(eng.config) }   // R305
        pushEvent("📐 ${cfg.symbol}: режим «Размер ордера и плечо» → " +
            (if (auto) "АВТОНАСТРОЙКА ПО РЫНКУ (нога % эквити; множителями ведает нейросеть)"
                else "РУЧНАЯ УСТАНОВКА (фикс. маржа USDT и плечо из карточки)"))
    }

    /**
     * R172: «перехват всех карточек» — распространить настройки ЭТОГО бота на
     * остальные монеты. НЕ копируются: символ, maxLeverage, СИМ/LIVE, цели и
     * стоп/тейк по цене (привязаны к монете).
     */
    fun propagateSettings(fromId: String) {
        val src = _bots.value.firstOrNull { it.id == fromId } ?: return
        val others = _bots.value.filter { it.id != fromId }
        if (others.isEmpty()) return
        val list = _bots.value.map { b ->
            if (b.id == fromId) b else {
                val lev = src.leverage.coerceIn(1, b.maxLeverage.coerceAtLeast(1))
                b.copy(
                    leverage = lev,
                    autoLegSizing = src.autoLegSizing,
                    legEquityPct = src.legEquityPct, legMarginUsdt = src.legMarginUsdt,
                    sideMode = src.sideMode, targetAction = src.targetAction,
                    budgetUsdt = src.budgetUsdt, stopLossOnStopPct = src.stopLossOnStopPct,
                    stopLossOnStopAtrMult = src.stopLossOnStopAtrMult,
                )
            }
        }
        _bots.value = list
        prefs.saveIhgBots(list)
        list.forEach { cfg ->
            if (cfg.id != fromId) engines[cfg.id]?.let { eng ->
                eng.config = cfg
                policies[cfg.id]?.updateConfig(eng.config)   // R305
            }
        }
        list.filter { it.id != fromId && !it.paperMode && engines[it.id]?.running == true }
            .forEach { cfg ->
                scope.launch {
                    runCatching {
                        BybitApi(prefs.apiKey, prefs.apiSecret, prefs.environment)
                            .setLeverage(cfg.symbol, cfg.leverage)
                    }.onFailure {
                        pushEvent("⚠ ${cfg.symbol}: плечо ${cfg.leverage}x не применено на Bybit " +
                            "(${it.message}) — повторится при перезапуске")
                    }
                }
            }
        val sizingTxt = if (src.autoLegSizing) "авто ${"%.1f".format(src.legEquityPct)}% эквити"
            else "фикс ${"%.0f".format(src.legMarginUsdt)} USDT"
        pushEvent("⤢ ${src.symbol}: настройки распространены на ${others.size} бот(ов) — плечо " +
            "${src.leverage}x (с капом Bybit), нога $sizingTxt, " +
            "режим сторон ${src.sideMode} и действие по цели — как у источника; " +
            "символ, цели и СИМ/LIVE у каждого бота остались своими (R172)")
    }

    // ── R257 «ВЕСЫ»: портфельный анти-замок (информация для мастера создания) ──

    data class PortfolioLockInfo(
        val blocked: Boolean, val side: String, val sideDef: Double,
        val totalDef: Double, val eq: Double)

    fun portfolioLockInfo(): PortfolioLockInfo {
        val eq = _simPortfolio.value?.equity?.takeIf { it > 0 } ?: _walletEquity.value
        val combat = engines.values.filter { it.running && it.config.liveMode }
        var defL = 0.0; var defS = 0.0
        combat.forEach { e ->
            val st = e.state.value
            if (st.floatL < 0) defL += -st.floatL
            if (st.floatS < 0) defS += -st.floatS
        }
        val bl = eq > 0 && defL > 0.30 * eq
        val bs = eq > 0 && defS > 0.30 * eq
        val side = if (bl && bs) "ЛОНГ+ШОРТ" else if (bl) "ЛОНГ" else if (bs) "ШОРТ" else ""
        return PortfolioLockInfo(bl || bs, side, maxOf(defL, defS), defL + defS, eq)
    }

    // ── зеркало портфеля Bybit (СИМ-симулятор и карточка кошелька) ──

    data class SimPortfolioMirror(
        val equity: Double, val available: Double, val marginUsed: Double,
        val positions: List<BybitPortfolio.PositionRow>,
        val tsMs: Long)

    private val _simPortfolio = MutableStateFlow<SimPortfolioMirror?>(null)
    val simPortfolio: StateFlow<SimPortfolioMirror?> = _simPortfolio

    // ── R310-А: ЖИВОЕ ВИРТУАЛЬНОЕ ЭКВИТИ — зеркало Bybit + результат сим-ботов ──

    /** Виртуальный портфель симулятора: реальное эквити аккаунта плюс
     *  реализованный и плавающий результат всех СИМ-ботов. Риск-базы других
     *  контуров (АЦТА, сканер через WalletMirror) сюда НЕ смотрят: чужие
     *  лимиты считаются от реального эквити, виртуальная прибыль их не раздувает. */
    data class SimVirtEquity(
        val mirrorEquity: Double,   // реальное эквити аккаунта (зеркало)
        val realized: Double,       // суммарный реализ. ПнЛ сим-ботов
        val floating: Double,       // суммарный плавающий ПнЛ сим-ботов
        val marginBots: Double,     // маржа, связанная в сим-позициях
        val equity: Double,         // зеркало + реализ + плав
        val available: Double,      // equity − маржа рынка − маржа ботов
        val tsMs: Long)

    fun simVirtEquity(): SimVirtEquity? {
        val sp = _simPortfolio.value ?: return null
        var realized = 0.0; var floating = 0.0; var marginBots = 0.0
        for ((_, eng) in engines) {
            if (eng.config.liveMode) continue
            val st = eng.state.value
            realized += st.realizedPnl
            floating += st.floatL + st.floatS
            val price = st.lastPrice
            if (price > 0 && eng.config.leverage > 0) {
                marginBots += st.legs.filter {
                    it.status == Ihg2LegStatus.FILLED && it.qty > 0
                }.sumOf { it.qty * price } / eng.config.leverage
            }
        }
        val eq = sp.equity + realized + floating
        val avail = eq - sp.marginUsed - marginBots
        return SimVirtEquity(sp.equity, realized, floating, marginBots,
            eq, avail, sp.tsMs)
    }
    private var simMirrorJob: kotlinx.coroutines.Job? = null
    private var simMirrorLogged = false

    /** Опрос Bybit каждые 60с (read-only): эквити, свободная/задействованная
     *  маржа, позиции. Снимок уходит в ядра: СИМ считает от реального портфеля,
     *  LIVE получает баланс кошелька как базу эквити. */
    fun ensureSimPortfolioMirror() {
        if (simMirrorJob?.isActive == true) return
        if (prefs.apiKey.isBlank() || prefs.apiSecret.isBlank()) return
        // R384: зеркало портфеля IHG — трафик контура «IHG · Боты»
        simMirrorJob = scope.launch(com.cryptobot.app.data.TrafficMeter.asElement(
            com.cryptobot.app.data.TrafficMeter.IHG)) {
            while (isActive) {
                runCatching {
                    val api = BybitApi(prefs.apiKey, prefs.apiSecret, prefs.environment)
                    val ov = api.walletOverview()
                    if (ov != null) {
                        val pos = api.positions()
                        val marks = pos.associate { it.symbol to it.markPrice }
                        val rows = BybitPortfolio.positionRows(pos, marks)
                        _simPortfolio.value = SimPortfolioMirror(ov.totalEquity, ov.totalAvailable,
                            ov.totalMarginUsed, rows, System.currentTimeMillis())
                        noteWalletEquity(ov.totalEquity)
                        engines.values.forEach { eng ->
                            if (eng.config.liveMode) eng.setMirror(ov.totalEquity, ov.totalAvailable)
                            else eng.setMirror(ov.totalEquity, ov.totalAvailable)
                        }
                        if (!simMirrorLogged) {
                            simMirrorLogged = true
                            pushEvent("🏦 Зеркало портфеля Bybit подключено: эквити " +
                                "${"%.2f".format(ov.totalEquity)} USDT, свободно " +
                                "${"%.2f".format(ov.totalAvailable)} USDT, позиций ${rows.size} " +
                                "— СИМ считает от реального портфеля (R301)")
                        }
                    }
                }.onFailure { pushEvent("⚠ зеркало портфеля: ${it.message}") }
                delay(60_000L)
            }
        }
    }

    // ═══════════════ СПАСАТЕЛЬ-НАБЛЮДАТЕЛЬ (R301) ═══════════════
    // LIVE: полный анализ RescueAdvisor по биржевой правде сверки; исполнение
    // сценариев — по явному выбору пользователя. СИМ: отчёт по виртуальной
    // корзине (наблюдение), исполнение честно отклоняется — виртуальной
    // позицией ведают ядро и нейросеть, Спасатель действует на бирже.

    private val _rescueReports = MutableStateFlow<Map<String, RescueReport>>(emptyMap())
    /** Отчёты Спасателя: ключ «botId:L» / «botId:S». */
    val rescueReports: StateFlow<Map<String, RescueReport>> = _rescueReports

    private val _pimReports = MutableStateFlow<Map<String, PimReport>>(emptyMap())
    /** PIM-прогноз (Monte-Carlo) поверх отчётов: ключ «botId:L» / «botId:S». */
    val pimReports: StateFlow<Map<String, PimReport>> = _pimReports
    private val pimBranchByKey = mutableMapOf<String, String>()
    // R317-А: последний опубликованный уровень купола (дедуп событий журнала)
    private var domeLastLevel = 0
    private var domeLastDir = 0
    private val pimCalibLoggedMs = mutableMapOf<String, Long>()
    private val doseGateLoggedMs = mutableMapOf<String, Long>()   // R310-Г: антиспам отказов PIM-гейта

    private val _rescueModes = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    /** Режимы Спасателя: ключ «botId:L» / «botId:S» (true = «В РАБОТЕ»). */
    val rescueModes: StateFlow<Map<String, Boolean>> = _rescueModes

    // ═══════════════ R319 «СЛОН» — S7 «Выход из ножниц» (ручной контур) ═══════════════
    // Наблюдение и холодный расчёт — каждый тик цены, исполнение — ТОЛЬКО
    // кнопкой пользователя (красная кнопка). Другие монеты не затрагиваются
    // никак; архитектура контура бота не меняется.
    private val _s7Plans = MutableStateFlow<Map<String, S7Plan>>(emptyMap())
    /** Планы S7 по монетам (ключ — id бота). */
    val s7Plans: StateFlow<Map<String, S7Plan>> = _s7Plans
    private val _s7Obs = MutableStateFlow<Map<String, S7Observation>>(emptyMap())
    /** Живой расчёт S7 по монетам (ключ — id бота), пересчёт каждый тик. */
    val s7Obs: StateFlow<Map<String, S7Observation>> = _s7Obs
    // Отдельный журнал S7 (решение пользователя: свой контур — свой журнал)
    private val s7JournalTs =
        java.util.concurrent.CopyOnWriteArrayList<Pair<Long, String>>(prefs.loadS7EventsTs())
    private val _s7Events = MutableStateFlow<List<String>>(s7JournalTs.map { it.second })
    val s7Events: StateFlow<List<String>> = _s7Events
    // История флотов сторон для производной (нога пилы): ключ «id:L»/«id:S»
    /** R319-Б: таймер сверки от шумов (бот → ключ условий to с каких пор). */
    private val s7StableSince = java.util.concurrent.ConcurrentHashMap<String,
        Pair<String, Long>>()
    private val s7FloatHist = java.util.concurrent.ConcurrentHashMap<String,
        java.util.ArrayDeque<Pair<Long, Double>>>()

    private var rescueLoopJob: kotlinx.coroutines.Job? = null
    private val rescueAdvisors = mutableMapOf<String, RescueAdvisor>()
    private fun rescueAdvisorOf(symbol: String): RescueAdvisor {
        val testnet = prefs.environment == BybitEnv.TESTNET
        val key = "$symbol|$testnet"
        return rescueAdvisors.getOrPut(key) {
            RescueAdvisor(BybitApi(prefs.apiKey, prefs.apiSecret, prefs.environment), testnet)
        }
    }

    fun ensureRescueObserver() {
        if (rescueLoopJob?.isActive == true) return
        // R384: Спасатель-наблюдатель — трафик контура «IHG · Боты»
        rescueLoopJob = scope.launch(com.cryptobot.app.data.TrafficMeter.asElement(
            com.cryptobot.app.data.TrafficMeter.IHG)) {
            while (isActive) {
                runCatching { refreshRescueAll() }
                    .onFailure { pushEvent("⚠ Спасатель-наблюдатель: ${it.message}") }
                delay(60_000L)
            }
        }
    }

    private fun setRescueMode(id: String, isLong: Boolean, atWork: Boolean) {
        val key = "$id:${if (isLong) "L" else "S"}"
        _rescueModes.value = _rescueModes.value + (key to atWork)
    }

    /** Ручное переключение режима из карточки. */
    fun toggleRescueModeManual(id: String, isLong: Boolean) {
        val key = "$id:${if (isLong) "L" else "S"}"
        val now = !(_rescueModes.value[key] ?: false)
        _rescueModes.value = _rescueModes.value + (key to now)
        pushEvent("🛟 ${engines[id]?.config?.symbol ?: id}: режим Спасателя " +
            "(${if (isLong) "ЛОНГ" else "ШОРТ"}) переключён вручную → " +
            (if (now) "В РАБОТЕ" else "НАБЛЮДЕНИЕ"))
    }

    /** Автовозврат в НАБЛЮДЕНИЕ: задача исполнена, когда позиция стороны закрыта. */
    private fun rescueAutoReturnCheck() {
        val m = _rescueModes.value
        if (m.values.none { it }) return
        val out = m.toMutableMap(); var changed = false
        for ((key, atWork) in m) {
            if (!atWork) continue
            val id = key.substringBeforeLast(":")
            val isLong = key.endsWith(":L")
            val engine = engines[id] ?: continue
            val st = engine.state.value
            val qty = if (isLong) st.qtyL else st.qtyS
            if (qty <= 0) {
                out[key] = false; changed = true
                pushEvent("✅ 🛟 ${engine.config.symbol}: задача Спасателя исполнена " +
                    "(${if (isLong) "ЛОНГ" else "ШОРТ"}) — автовозврат в режим НАБЛЮДЕНИЯ")
            }
        }
        if (changed) _rescueModes.value = out
    }

    /** Строка позиции стороны для Спасателя. LIVE — биржевая правда сверки
     *  (ликвидация/защита из runtime); СИМ — виртуальная корзина ядра. */
    private fun rescueRowOf(engine: Ihg2Engine, isLong: Boolean): BybitPortfolio.PositionRow? {
        val st = engine.state.value
        val qty = if (isLong) st.qtyL else st.qtyS
        val avg = if (isLong) st.avgL else st.avgS
        if (qty <= 0 || avg <= 0 || st.lastPrice <= 0) return null
        val mark = st.lastPrice
        val uPnl = if (isLong) (mark - avg) * qty else (avg - mark) * qty
        val rt = runtimes[engine.config.id]
        val created = st.legs.filter {
            it.status == Ihg2LegStatus.FILLED &&
                (it.side == IhgLegSide.LONG) == isLong && it.filledMs > 0
        }.minOfOrNull { it.filledMs } ?: 0L
        return BybitPortfolio.PositionRow(
            symbol = engine.config.symbol, isLong = isLong, size = qty,
            entryPrice = avg, markPrice = mark, uPnl = uPnl,
            leverage = engine.config.leverage.toDouble(),
            liqPrice = if (isLong) rt?.exchLiqL ?: 0.0 else rt?.exchLiqS ?: 0.0,
            stopLoss = if (isLong) rt?.exchSlL ?: 0.0 else rt?.exchSlS ?: 0.0,
            takeProfit = if (isLong)
                (rt?.exchTpL ?: 0.0).takeIf { it > 0 } ?: st.tpL
            else (rt?.exchTpS ?: 0.0).takeIf { it > 0 } ?: st.tpS,
            createdTime = created)
    }

    /** R310-Г: намерение дозы от нейросети → точный объём (Ihg2Dose) →
     *  PIM-гейт (Monte-Carlo с пост-дозовыми средней/безубытком) → ядро.
     *  Отказы — не чаще 10 мин на сторону в журнал; исполнение — всегда событие. */
    private suspend fun tryDose(engine: Ihg2Engine, rt: Runtime,
                                cmd: Ihg2Cmd.ApplyDose, nowMs: Long) {
        val st = engine.state.value
        val isLong = cmd.side == IhgLegSide.LONG
        val cfg = engine.config
        val pair = analyzeSide(engine, isLong,
            prefs.environment == BybitEnv.TESTNET) ?: return
        val rep = pair.second
        if (rep.mark <= 0 || rep.atr1hAbs <= 0 || rep.entry <= 0 || rep.qty <= 0) return
        // R316-А: в режиме ВЫХОДА тейк у экономического пола (та же формула,
        // что в retargetTp — единый источник цели); иначе шаговая дистанция
        val exitMode = if (isLong) st.exitModeL else st.exitModeS
        val rtFee = IhgDoctrine.MAKER_FEE + IhgDoctrine.TAKER_FEE   // Решение 4: круговая maker+taker
        val dist = if (exitMode) Ihg2Engine.MIN_EDGE_MULT * rtFee
            else maxOf(st.stepG, Ihg2Engine.MIN_EDGE_MULT * rtFee) * st.brainTpMul
        val eq = _walletEquity.value.takeIf { it > 0 }
            ?: st.mirrorEquity.takeIf { it > 0 } ?: st.equity0
        val usedSide = if (isLong) st.frzL else st.frzS
        val mirrorFree = if (cfg.liveMode) 0.0 else st.mirrorAvailable
        // R316-Б: планер строит ТРАЕКТОРИЮ. Одна доза — идеальный случай;
        // глубокой корзине (ZEC, PUMPFUN — 10-14% под водой) одна доза
        // неподъёмна математически, и старая стена «план или ничего»
        // оставляла её гнить. Теперь — путь из ≤ MAX_PATH_DOSES шагов,
        // исполняется первый; следующие пересчитываются по факту цены
        val plan = Ihg2Dose.planPath(isLong, rep.qty, rep.entry, rep.mark, dist, rep.atr1hAbs,
            eq, IhgDoctrine.TREND_SIDE_MARGIN_CAP_PCT, usedSide, mirrorFree, cfg.leverage) ?: return
        // PIM-гейт: прогноз восстановления по ФИНАЛУ пути — именно туда
        // ведёт траектория, а не только состояние после первого шага
        val fc = PositionForecast.forecast(
            PositionForecast.Input(
                isLong = isLong, entryPrice = plan.pathFinalAvg,
                bePrice = plan.pathFinalAvg * (rep.breakevenNet / rep.entry),
                markPrice = rep.mark, liqPrice = rep.liqPrice,
                atr1hAbs = rep.atr1hAbs, atrDayFrac = rt.atrDayFrac,
                trendScore = rep.trendScore, fundingRate8h = rep.fundingRate,
                stepPct = st.stepG * 100.0, leverage = rep.leverage,
                grossUsdt = plan.pathTotalQty * rep.mark, equityUsdt = eq),
            seed = (cfg.id + (if (isLong) "L" else "S")).hashCode().toLong())
        val distAtr1h = if (rep.liqPrice > 0)
            kotlin.math.abs(rep.mark - rep.liqPrice) / rep.atr1hAbs else Double.MAX_VALUE
        val key = "${cfg.id}:${if (isLong) "L" else "S"}"
        // R315-Б + R316-Б: живой бюджет доз — порог уверенности по ПОСЛЕДНЕМУ
        // шагу пути (dosesDone + pathDoses − 1): чем длиннее траектория,
        // тем доказательнее обязан быть прогноз её финала
        val dosesDone = if (isLong) st.dosesL else st.dosesS
        val needPbe = Ihg2Dose.requiredPbe72(dosesDone + plan.pathDoses - 1)
        if (fc.pBe72 < needPbe || distAtr1h < 2.5) {
            val last = doseGateLoggedMs[key] ?: 0L
            if (nowMs - last >= 10 * 60_000L) {
                doseGateLoggedMs[key] = nowMs
                pushEvent("🛡 PIM-гейт ${cfg.symbol} ${if (isLong) "ЛОНГ" else "ШОРТ"}: " +
                    "доза #${dosesDone + 1} (шаг 1/${plan.pathDoses} пути) отклонена — pBe72 финала пути " +
                    "${"%.0f".format(fc.pBe72 * 100)}% (<${"%.0f".format(needPbe * 100)}%), дистанция до ликвидации " +
                    "${"%.1f".format(distAtr1h)}×ATR1h")
            }
            return
        }
        val note = "${plan.reason} · PIM pBe72 ${"%.0f".format(fc.pBe72 * 100)}%"
        if (engine.applyDose(cmd.side, plan.qty, rep.mark, nowMs, note)) {
            pushEvent("💉 ${cfg.symbol}: $note")
            if (cfg.liveMode)
                runCatching { executor.executeActions(engine, engine.drainActions()) }
                    .onFailure { pushEvent("⚠ ${cfg.symbol}: исполнение дозы — ${it.message}") }
        }
    }

    private suspend fun analyzeSide(engine: Ihg2Engine, isLong: Boolean,
                                    testnet: Boolean): Pair<String, RescueReport>? {
        val row = rescueRowOf(engine, isLong) ?: return null
        val key = "${engine.config.id}:${if (isLong) "L" else "S"}"
        val st = engine.state.value
        val eq = _walletEquity.value.takeIf { it > 0 }
            ?: st.mirrorEquity.takeIf { it > 0 } ?: st.equity0
        return runCatching {
            rescueAdvisorOf(engine.config.symbol).analyze(row, eq, eq, managedBy = "IHG-2")
        }.getOrNull()?.let { key to it }
    }

    /** PIM-прогноз поверх отчёта Спасателя (наблюдение + журнал смены ветви). */
    private fun pimOf(engine: Ihg2Engine, isLong: Boolean, rep: RescueReport): PimReport? {
        val st = engine.state.value
        if (rep.mark <= 0 || rep.entry <= 0 || rep.atr1hAbs <= 0) return null
        val rt = runtimes[engine.config.id]
        val liq = rep.liqPrice
        val eq = _walletEquity.value.takeIf { it > 0 }
            ?: st.mirrorEquity.takeIf { it > 0 } ?: st.equity0
        val fc = PositionForecast.forecast(
            PositionForecast.Input(
                isLong = isLong, entryPrice = rep.entry, bePrice = rep.breakevenNet,
                markPrice = rep.mark, liqPrice = liq,
                atr1hAbs = rep.atr1hAbs, atrDayFrac = rt?.atrDayFrac ?: 0.0,
                trendScore = rep.trendScore, fundingRate8h = rep.fundingRate,
                stepPct = st.stepG * 100.0, leverage = rep.leverage,
                grossUsdt = rep.qty * rep.mark, equityUsdt = eq),
            seed = (engine.config.id + (if (isLong) "L" else "S")).hashCode().toLong())
        val distAtr1h = if (liq > 0) kotlin.math.abs(rep.mark - liq) / rep.atr1hAbs else 0.0
        val atrDayAbs = (rt?.atrDayFrac ?: 0.0) * rep.mark
        val distDay = if (liq > 0 && atrDayAbs > 0)
            kotlin.math.abs(rep.mark - liq) / atrDayAbs else Double.MAX_VALUE
        val branch = when {
            fc.pBe72 >= 0.45 && (liq <= 0 || distAtr1h >= 2.5) -> "AVERAGE"
            fc.pBe72 < 0.25 && distDay < 1.5 -> "REDUCE"
            fc.pBe72 < 0.45 -> "WAIT"
            else -> "HOLD"
        }
        val key = "${engine.config.id}:${if (isLong) "L" else "S"}"
        val prev = pimBranchByKey[key]
        if (prev != branch) {
            pimBranchByKey[key] = branch
            if (prev != null) pushEvent("🧠 PIM ${engine.config.symbol} " +
                "${if (isLong) "ЛОНГ" else "ШОРТ"}: ветвь $prev → $branch · " +
                "pBe72 ${"%.0f".format(fc.pBe72 * 100)}% · " +
                "pLiq ${"%.0f".format(fc.pLiqBefore72 * 100)}%")
        }
        var calibNote = ""
        if (rep.probBe72EmpN >= 30 && rep.probBe72Emp >= 0) {
            val diff = kotlin.math.abs(fc.pBe72 - rep.probBe72Emp)
            if (diff > 0.15) {
                calibNote = "раскалибровка: MC ${"%.0f".format(fc.pBe72 * 100)}% vs эмпирика " +
                    "${"%.0f".format(rep.probBe72Emp * 100)}% (n=${rep.probBe72EmpN})"
                val last = pimCalibLoggedMs[key] ?: 0L
                if (System.currentTimeMillis() - last > 6 * 3_600_000L) {
                    pimCalibLoggedMs[key] = System.currentTimeMillis()
                    pushEvent("🧮 PIM ${engine.config.symbol}: $calibNote — " +
                        "доверие к MC снижено до перекалибровки")
                }
            }
        }
        val clazzRu = when (fc.clazz) {
            PositionForecast.Clazz.RECOVERABLE -> "ВОССТАНОВИМА"
            PositionForecast.Clazz.STALLED -> "ЗАСТОЙ"
            PositionForecast.Clazz.CRITICAL -> "КРИТИЧНА"
        }
        return PimReport(
            symbol = engine.config.symbol, atMs = System.currentTimeMillis(),
            isLong = isLong, pBe24 = fc.pBe24, pBe48 = fc.pBe48, pBe72 = fc.pBe72,
            pLiq72 = fc.pLiqBefore72, eTimeToBeMin = fc.eTimeToBeMin,
            eMaxAdverseAtr = fc.eMaxAdverseAtr, clazzRu = clazzRu,
            branch = branch, liqDistAtr = distAtr1h, calibNote = calibNote)
    }

    /** Прогон наблюдения по всем работающим ботам (обе стороны с позицией). */
    suspend fun refreshRescueAll() {
        val testnet = prefs.environment == BybitEnv.TESTNET
        val out = _rescueReports.value.toMutableMap()
        val pimOut = _pimReports.value.toMutableMap()
        val alive = mutableSetOf<String>()
        for (engine in engines.values.filter { it.running }) {
            for (isLong in listOf(true, false)) {
                val key = "${engine.config.id}:${if (isLong) "L" else "S"}"
                val r = analyzeSide(engine, isLong, testnet)
                if (r == null) { out.remove(key); pimOut.remove(key) }
                else {
                    out[r.first] = r.second; alive += key
                    val pim = pimOf(engine, isLong, r.second)
                    if (pim != null) pimOut[r.first] = pim else pimOut.remove(key)
                }
            }
        }
        out.keys.retainAll(alive)
        pimOut.keys.retainAll(alive)
        pimBranchByKey.keys.retainAll(alive)
        pimCalibLoggedMs.keys.retainAll(alive)
        _rescueReports.value = out
        _pimReports.value = pimOut
    }

    /** Прогон наблюдения по одному боту (кнопка «Обновить» в карточке). */
    suspend fun refreshRescueFor(id: String) =
        kotlinx.coroutines.withContext(Dispatchers.Default) {
        val engine = engines[id] ?: return@withContext
        val testnet = prefs.environment == BybitEnv.TESTNET
        val out = _rescueReports.value.toMutableMap()
        val pimOut = _pimReports.value.toMutableMap()
        for (isLong in listOf(true, false)) {
            val key = "$id:${if (isLong) "L" else "S"}"
            val r = analyzeSide(engine, isLong, testnet)
            if (r == null) { out.remove(key); pimOut.remove(key) }
            else {
                out[r.first] = r.second
                val pim = pimOf(engine, isLong, r.second)
                if (pim != null) pimOut[r.first] = pim else pimOut.remove(key)
            }
        }
        _rescueReports.value = out
        _pimReports.value = pimOut
        }

    /**
     * Исполнение сценария Спасателя — ТОЛЬКО по явному выбору пользователя.
     * LIVE: теми же методами BybitApi, что и во вкладке Bybit; ядро принимает
     * изменение позиции штатной сверкой (адопция). СИМ: честный отказ —
     * виртуальной корзиной управляют ядро и нейросеть (компенсатор, парный
     * развод), биржевых действий у симуляции нет.
     */
    suspend fun executeRescue(id: String, isLong: Boolean, action: RescueAction): String {
        val engine = engines[id] ?: return "бот не найден"
        if (!engine.config.liveMode) {
            val msg = "СИМ-режим: Спасатель действует на биржевых позициях; " +
                "виртуальной корзиной уже управляют ядро IHG-2 и нейросеть " +
                "(компенсатор застрявшей стороны, парный развод, выход из ножниц)"
            pushEvent("🛟 ${engine.config.symbol}: $msg")
            return msg
        }
        if (!engine.running)
            return "бот остановлен — позицией управляйте из вкладки Bybit"
        val row = rescueRowOf(engine, isLong) ?: return "позиция стороны не найдена"
        val msg = rescueAdvisorOf(engine.config.symbol).execute(row, action)
        pushEvent("🛟 ${engine.config.symbol}: Спасатель по выбору пользователя " +
            "(${if (isLong) "ЛОНГ" else "ШОРТ"}) — $msg")
        setRescueMode(id, isLong, true)
        runtimes[id]?.let { rt -> runCatching { executor.syncEngine(engine, rt) } }
        runCatching { refreshRescueFor(id) }
        return msg
    }

    // ═══════════════ R319 «СЛОН» — S7 «ВЫХОД ИЗ НОЖНИЦ» (ручной контур) ═══════════════
    // Наблюдение и холодный расчёт — каждый тик; исполнение — только кнопкой
    // пользователя. Формулы — S7Calc (цена/средние/флоты/счёт, без индикаторов).

    private fun pushS7Event(msg: String) {
        val now = System.currentTimeMillis()
        val t = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())
            .format(java.util.Date(now))
        val line = "$t  🐘 $msg"
        val list = JournalCycle.appended(s7JournalTs.toList(), now, line)
        s7JournalTs.clear(); s7JournalTs.addAll(list)
        _s7Events.value = list.map { it.second }
        runCatching { prefs.saveS7EventsTs(list) }
        pushEvent("🐘 $msg")   // дубль в общий/персональный журнал — события значимые
    }

    fun s7Params() = S7Calc.Params(
        reachPct = prefs.s7ReachPct, adversePct = prefs.s7AdversePct,
        painPct = prefs.s7PainPct)

    /** Изменение порогов S7 с панели (переживает рестарт через Prefs). */
    fun updateS7Params(reachPct: Double, adversePct: Double, painPct: Double) {
        if (reachPct > 0) prefs.s7ReachPct = reachPct
        if (adversePct > 0) prefs.s7AdversePct = adversePct
        if (painPct > 0) prefs.s7PainPct = painPct
    }

    /** R319: такт S7 — история флотов (нога пилы), живой холодный расчёт,
     *  маркеры и переходы плана. Дешёвая арифметика каждый тик; биржу не дёргает. */
    private fun tickS7(engine: Ihg2Engine, nowMs: Long) {
        val st = engine.state.value
        val price = st.lastPrice
        if (price <= 0) return
        val id = engine.config.id
        val dqL = s7FloatHist.getOrPut("$id:L") { java.util.ArrayDeque() }
        val dqS = s7FloatHist.getOrPut("$id:S") { java.util.ArrayDeque() }
        if (dqL.lastOrNull()?.first != nowMs) {
            dqL.addLast(nowMs to st.floatL); while (dqL.size > 90) dqL.removeFirst()
            dqS.addLast(nowMs to st.floatS); while (dqS.size > 90) dqS.removeFirst()
        }
        val plan = _s7Plans.value[id]
        val undL = st.qtyL > 0 && st.floatL < 0
        val undS = st.qtyS > 0 && st.floatS < 0
        val anyPos = st.qtyL > 0 || st.qtyS > 0
        if (!anyPos) {
            _s7Obs.value = _s7Obs.value - id
            s7StableSince.remove(id)
            if (plan != null && !plan.done && plan.shots > 0) finishS7(engine, "обе ноги закрыты")
            return
        }
        val (legDir, legRate) = S7Calc.legDir(dqL.toList(), nowMs)
        // целевая сторона: под водой; обе под водой (замок) — по ноге пилы
        val targetLong = when {
            undL && undS -> when {
                legDir > 0 -> true
                legDir < 0 -> false
                else -> S7Calc.deficit(true, st.avgL, price) >=
                    S7Calc.deficit(false, st.avgS, price)
            }
            undL -> true
            undS -> false
            else -> st.qtyL > 0
        }
        val qtyT = if (targetLong) st.qtyL else st.qtyS
        val avgT = if (targetLong) st.avgL else st.avgS
        val rt = runtimes[id]
        val eq = _walletEquity.value.takeIf { it > 0 }
            ?: st.mirrorEquity.takeIf { it > 0 } ?: st.equity0
        val free = _simPortfolio.value?.available?.takeIf { it > 0 } ?: st.mirrorAvailable
        val params = s7Params()
        val calc = if (qtyT > 0 && avgT > 0) {
            // комиссии входа = накопленные по живым ногам + тейкер самого
            // выстрела (без него тейк безубытка занижен — закрытие ушло бы
            // в минус ровно на комиссию выстрела; зеркало s7AddCalc)
            val feesInT = st.legs.filter {
                it.status == Ihg2LegStatus.FILLED && (it.side == IhgLegSide.LONG) == targetLong
            }.sumOf { it.feesEntry }
            val kNow = S7Calc.kNeeded(targetLong, avgT, price, params.reachPct)
            val feeShot = if (kNow > 0) qtyT * kNow * price * IhgDoctrine.TAKER_FEE else 0.0
            val fundingT = if (targetLong) st.cFundingL else st.cFundingS
            S7Calc.shot(targetLong, qtyT, avgT, price, feesInT + feeShot, fundingT,
                IhgDoctrine.MAKER_FEE, engine.config.leverage, eq, free, params)
        } else null
        // R319-Б: сверка от шумов — рекомендация живёт только после STABLE_MS
        // непрерывной стабильности условий (сторона + возможность выстрела).
        // Смена стороны, k≤0 или жёсткая стена — таймер с нуля.
        val condKey = "$targetLong:${calc?.possible == true}"
        val stableMs = if (calc != null && calc.possible) {
            val cur = s7StableSince[id]
            val since = if (cur != null && cur.first == condKey) cur.second
                else nowMs.also { s7StableSince[id] = condKey to it }
            nowMs - since
        } else {
            s7StableSince.remove(id)
            0L
        }
        if (calc != null) {
            val liq = if (targetLong) rt?.exchLiqL ?: 0.0 else rt?.exchLiqS ?: 0.0
            val liqDist = if (liq > 0) kotlin.math.abs(price - liq) / price * 100.0 else 0.0
            val scissors = if (st.avgL > 0 && st.avgS > 0)
                kotlin.math.abs(st.avgL - st.avgS) / price * 100.0 else 0.0
            _s7Obs.value = _s7Obs.value + (id to S7Observation(
                atMs = nowMs, price = price,
                qtyL = st.qtyL, avgL = st.avgL, floatL = st.floatL,
                qtyS = st.qtyS, avgS = st.avgS, floatS = st.floatS,
                scissorsPct = scissors, jointFloat = st.floatL + st.floatS,
                legDir = legDir, legRateUsdtMin = legRate,
                targetIsLong = targetLong, calc = calc,
                liqDistPct = liqDist, equity = eq, freeMargin = free,
                stableMs = stableMs))
        } else {
            _s7Obs.value = _s7Obs.value - id
            s7StableSince.remove(id)
        }
        if (plan != null && !plan.done) updatePlanTick(engine, plan, st, price, params)
    }

    /** Маркеры плана на тике: размахи от выстрела, маркер боли, закрытие ноги. */
    private fun updatePlanTick(engine: Ihg2Engine, plan: S7Plan, st: Ihg2State,
                               price: Double, params: S7Calc.Params) {
        if (plan.shots <= 0 || plan.lastShotPrice <= 0) return
        val isLong = plan.side == "L"
        val shot = plan.lastShotPrice
        val favPct = if (isLong) (price - shot) / shot * 100.0 else (shot - price) / shot * 100.0
        val advPct = -favPct
        var p = plan
        var changed = false
        if (favPct > p.maxFavorablePct) { p = p.copy(maxFavorablePct = favPct); changed = true }
        if (advPct > p.maxAdversePct) { p = p.copy(maxAdversePct = advPct); changed = true }
        // маркер боли: просадка от выстрела без касания тейка (информационно —
        // не запрет: контуру управляет пользователь)
        val tpTouched = plan.breakevenTp > 0 &&
            p.maxFavorablePct + 1e-9 >= kotlin.math.abs(plan.breakevenTp - shot) / shot * 100.0
        if (!p.painLogged && !tpTouched && advPct >= params.painPct) {
            p = p.copy(painLogged = true); changed = true
            pushS7Event("${engine.config.symbol}: маркер боли — цена ушла на " +
                "${"%.1f".format(advPct)}% от выстрела без касания тейка " +
                "(информационно; решение за вами)")
        }
        val targetQty = if (isLong) st.qtyL else st.qtyS
        if (!p.sideClosedLogged && targetQty <= 0) {
            p = p.copy(sideClosedLogged = true); changed = true
            pushS7Event("${engine.config.symbol}: целевая сторона " +
                "${if (isLong) "ЛОНГ" else "ШОРТ"} закрыта — ждём разворота для второй ноги")
        }
        if (changed) {
            _s7Plans.value = _s7Plans.value + (engine.config.id to p)
            runCatching { prefs.saveS7Plan(engine.config.id, p.toJson()) }
        }
    }

    /** Финиш контура: обе ноги закрыты — щит снимается, монета в строю. */
    private fun finishS7(engine: Ihg2Engine, why: String) {
        val id = engine.config.id
        pushS7Event("${engine.config.symbol}: контур S7 завершён ($why) — " +
            "монета возвращается в штатный режим, освобождённая маржа работает")
        engine.setS7Shield(false, "S7 завершён: $why")
        _s7Plans.value = _s7Plans.value - id
        s7StableSince.remove(id)
        runCatching { prefs.clearS7Plan(id) }
        scope.launch { runCatching { refreshRescueFor(id) } }
    }

    /** Нетто USDT при закрытии ВСЕЙ корзины стороны по данной цене (диалог
     *  ручного тейка: осознанный убыток виден знаком и цифрой заранее). */
    fun s7NetAt(id: String, isLong: Boolean, price: Double): Double? {
        val engine = engines[id] ?: return null
        val st = engine.state.value
        val f = st.legs.filter {
            it.status == Ihg2LegStatus.FILLED && (it.side == IhgLegSide.LONG) == isLong
        }
        if (f.isEmpty() || price <= 0) return null
        val dir = if (isLong) 1.0 else -1.0
        val gross = f.sumOf { dir * (price - it.fillPrice) * it.qty }
        val feesIn = f.sumOf { it.feesEntry }
        val feesExit = f.sumOf { it.qty } * price * IhgDoctrine.MAKER_FEE
        val funding = if (isLong) st.cFundingL else st.cFundingS
        return gross - feesIn - feesExit + funding
    }

    private data class S7AddCalc(val avgAfter: Double, val breakevenTp: Double,
                                 val addMargin: Double, val lossAtAdverse: Double,
                                 val hardWall: Boolean)

    private fun s7AddCalc(id: String, isLong: Boolean, qtyUser: Double): S7AddCalc? {
        val engine = engines[id] ?: return null
        val obs = _s7Obs.value[id] ?: return null
        val st = engine.state.value
        val qty = if (isLong) st.qtyL else st.qtyS
        val avg = if (isLong) st.avgL else st.avgS
        if (qty <= 0 || avg <= 0 || qtyUser <= 0) return null
        val price = obs.price
        val feesIn = st.legs.filter {
            it.status == Ihg2LegStatus.FILLED && (it.side == IhgLegSide.LONG) == isLong
        }.sumOf { it.feesEntry } + qtyUser * price * IhgDoctrine.TAKER_FEE
        val funding = if (isLong) st.cFundingL else st.cFundingS
        val qtyTotal = qty + qtyUser
        val avgA = S7Calc.avgAfter(avg, qty, qtyUser, price)
        val be = S7Calc.breakevenTp(isLong, qtyTotal, avgA, feesIn,
            IhgDoctrine.MAKER_FEE, funding)
        val params = s7Params()
        val loss = S7Calc.lossAtAdverse(qtyTotal, price, params.adversePct)
        val floorLoss = -obs.equity * (1.0 - params.equityFloorPct / 100.0)
        return S7AddCalc(avgA, be, qtyUser * price / maxOf(1, engine.config.leverage),
            loss, loss <= floorLoss)
    }

    /** Предпросмотр добора для диалога (свежие числа на момент показа).
     *  R319-Б: сторону выбирает пользователь — добор это его ручной инструмент. */
    fun s7AddPreview(id: String, isLong: Boolean, qtyUser: Double): List<String> {
        val obs = _s7Obs.value[id] ?: return listOf("расчёт ещё не готов — дождитесь тика цены")
        val pv = s7AddCalc(id, isLong, qtyUser)
            ?: return listOf("выбранная сторона пуста — добираем только живую корзину")
        val rt = runtimes[id]
        val sideTxt = if (isLong) "ЛОНГ" else "ШОРТ"
        val liqSide = if (isLong) rt?.exchLiqL ?: 0.0 else rt?.exchLiqS ?: 0.0
        val liqTxt = if (liqSide > 0)
            ", до ликвидации ${"%.1f".format(
                kotlin.math.abs(obs.price - liqSide) / obs.price * 100.0)}% (биржа, до добора)" else ""
        return listOf(
            "Сторона: $sideTxt · добор ${"%.4f".format(qtyUser)} " +
                "(${"%.2f".format(qtyUser * obs.price)} USDT, маржа ${"%.2f".format(pv.addMargin)})",
            "Новая средняя: ${"%.4f".format(pv.avgAfter)}",
            "Тейк безубытка (комиссии+фандинг): ${"%.4f".format(pv.breakevenTp)}",
            "Потеря при ходе −${"%.1f".format(s7Params().adversePct)}% после добора: " +
                "${"%.2f".format(pv.lossAtAdverse)} USDT$liqTxt",
            if (pv.hardWall) "⛔ БУФЕР БОЛИ ПРОБИТ — исполнение будет отклонено"
            else "Стена: только ликвидационный буфер; решение за вами")
    }

    /** Общий исполнитель выстрела/добора: щит → ордер ядра → план → журнал. */
    private suspend fun executeS7ShotQty(engine: Ihg2Engine, isLong: Boolean,
                                         qtyRaw: Double, breakevenTp: Double,
                                         price: Double, label: String): String {
        val id = engine.config.id
        val rt = runtimes[id]
        val qty = rt?.instr?.let {
            BybitApi.formatByStep(qtyRaw, it.qtyStep).toDoubleOrNull()
        } ?: qtyRaw
        if (qty <= 0) return "объём добора округлился до нуля по шагу биржи"
        if (qty * price < Ihg2Engine.MIN_ORDER_NOTIONAL)
            return "добор ниже минимального номинала биржи (${Ihg2Engine.MIN_ORDER_NOTIONAL} USDT)"
        val side = if (isLong) IhgLegSide.LONG else IhgLegSide.SHORT
        val sideTxt = if (isLong) "ЛОНГ" else "ШОРТ"
        val nowMs = System.currentTimeMillis()
        // щит ДО выстрела: решётка не добавит ногу между кнопкой и филлом
        engine.setS7Shield(true, "контур S7 активен")
        val note = "S7 $label: $sideTxt добор ${"%.4f".format(qty)} " +
            "(${"%.2f".format(qty * price)} USDT, маржа " +
            "${"%.2f".format(qty * price / maxOf(1, engine.config.leverage))}) — " +
            "тейк безубытка ${"%.4f".format(breakevenTp)}"
        if (!engine.applyS7Shot(side, qty, price, nowMs, note, tpAfterFill = breakevenTp))
            return "ядро отклонило выстрел — живой корзины стороны нет"
        if (engine.config.liveMode)
            runCatching { executor.executeActions(engine, engine.drainActions()) }
                .onFailure {
                    pushS7Event("${engine.config.symbol}: отправка выстрела на биржу — ${it.message}")
                }
        val old = _s7Plans.value[id]
        val np = (old ?: S7Plan(botId = id, symbol = engine.config.symbol, armedMs = nowMs))
            .copy(side = if (isLong) "L" else "S", shots = (old?.shots ?: 0) + 1,
                lastShotQty = qty, lastShotPrice = price, lastShotMs = nowMs,
                breakevenTp = breakevenTp, maxFavorablePct = 0.0, maxAdversePct = 0.0,
                painLogged = false, sideClosedLogged = false, done = false)
        _s7Plans.value = _s7Plans.value + (id to np)
        runCatching { prefs.saveS7Plan(id, np.toJson()) }
        pushS7Event("${engine.config.symbol}: $note")
        return note
    }

    /**
     * R319: ВЫСТРЕЛ S7 — один полный k по холодному расчёту, тейк безубытка
     *  вступает сразу после филла. Только кнопкой пользователя. LIVE — боевой
     *  рыночный ордер штатным каналом ядра; СИМ — честное виртуальное исполнение.
     */
    suspend fun executeS7Shot(id: String): String {
        val engine = engines[id] ?: return "бот не найден"
        if (!engine.running) return "бот остановлен"
        val obs = _s7Obs.value[id] ?: return "расчёт ещё не готов — дождитесь тика цены"
        val c = obs.calc
        if (c.kNeeded <= 0) return "средняя уже в зоне досягаемости — выстрел не нужен"
        if (c.hardWall) return "ОТКАЗ: буфер боли пробит даже без добора — " +
            "маржи/эквити не хватает (см. расчёт на панели)"
        // R319-Б: рекомендация только после пятиминутной сверки от шумов
        if (obs.stableMs < S7Calc.STABLE_MS) {
            val left = (S7Calc.STABLE_MS - obs.stableMs) / 1000
            return "сверка от шумов: условия держатся " +
                "${obs.stableMs / 1000} с из 300 — рекомендация через ${left} с"
        }
        return executeS7ShotQty(engine, obs.targetIsLong, c.addQty, c.breakevenTp,
            obs.price, "выстрел k=${"%.2f".format(c.kNeeded)}")
    }

    /** R319-Б: ДОБОР — ручной инструмент пользователя: сторона и объём его.
     *  Работает и до выстрела (первый добор сам поднимает контур и щит).
     *  Стена одна: ликвидационный буфер. */
    suspend fun executeS7Add(id: String, isLong: Boolean, qtyUser: Double): String {
        val engine = engines[id] ?: return "бот не найден"
        if (!engine.running) return "бот остановлен"
        val obs = _s7Obs.value[id] ?: return "расчёт ещё не готов — дождитесь тика цены"
        if (qtyUser <= 0) return "объём добора должен быть положительным"
        val pv = s7AddCalc(id, isLong, qtyUser)
            ?: return "выбранная сторона пуста — добираем только живую корзину"
        if (pv.hardWall) return "ОТКАЗ: буфер боли пробит — после добора ход " +
            "−${"%.1f".format(s7Params().adversePct)}% уносит больше половины эквити"
        return executeS7ShotQty(engine, isLong, qtyUser, pv.breakevenTp,
            obs.price, "добор #${(_s7Plans.value[id]?.shots ?: 0) + 1}")
    }

    /** R319: ручной тейк в ЛЮБУЮ сторону (выше — по тренду, ниже — осознанный
     *  убыток). Приоритет над авторесчётом до закрытия корзины. */
    fun executeS7SetTp(id: String, isLong: Boolean, price: Double): String {
        val engine = engines[id] ?: return "бот не найден"
        if (price <= 0 || !price.isFinite()) return "цена тейка должна быть положительной"
        val st = engine.state.value
        val qty = if (isLong) st.qtyL else st.qtyS
        if (qty <= 0) return "сторона пуста — тейк некому нести"
        val net = s7NetAt(id, isLong, price)
        engine.setManualTp(if (isLong) IhgLegSide.LONG else IhgLegSide.SHORT, price,
            "S7: цель пользователя")
        val msg = "${engine.config.symbol}: ручной тейк " +
            "${if (isLong) "ЛОНГ" else "ШОРТ"} → ${"%.4f".format(price)}" +
            (net?.let { ", нетто при закрытии ${"%+.2f".format(it)} USDT" } ?: "")
        pushS7Event(msg)
        return msg
    }

    /** R319: отмена контура — щит снимается, ручные тейки возвращаются
     *  авторесчёту, план сгорает. Позиции НЕ трогаются. */
    fun cancelS7(id: String): String {
        val engine = engines[id] ?: return "бот не найден"
        engine.setS7Shield(false, "контур отменён пользователем")
        val st = engine.state.value
        if (st.manualTpL > 0) engine.setManualTp(IhgLegSide.LONG, 0.0, "отмена S7")
        if (st.manualTpS > 0) engine.setManualTp(IhgLegSide.SHORT, 0.0, "отмена S7")
        _s7Plans.value = _s7Plans.value - id
        s7StableSince.remove(id)
        runCatching { prefs.clearS7Plan(id) }
        val msg = "${engine.config.symbol}: контур S7 отменён пользователем — штатный режим"
        pushS7Event(msg)
        return msg
    }

    /** Экспорт отдельного журнала S7 (полные метки даты/времени). */
    fun exportS7Journal(): String {
        val df = java.text.SimpleDateFormat("dd.MM HH:mm:ss", java.util.Locale.getDefault())
        val sb = StringBuilder()
        sb.append("Журнал S7 «Выход из ножниц» · экспорт ")
            .append(java.text.SimpleDateFormat("dd.MM.yyyy HH:mm:ss",
                java.util.Locale.getDefault()).format(java.util.Date())).append("\n")
        val list = s7JournalTs.toList()
        if (list.isEmpty()) sb.append("— записей пока нет —\n")
        list.forEach { (ms, line) ->
            sb.append(df.format(java.util.Date(ms))).append(" | ").append(line).append("\n")
        }
        return sb.toString()
    }

    // ═══════════════ ЦИКЛ ЦЕН (сканер → ядро → действия → нейросеть) ═══════════════

    private fun ensurePriceLoop() {
        if (priceLoopJob?.isActive == true) return
        ensureRescueObserver()
        ensureSimPortfolioMirror()
        // R384: главный такт IHG (цены, движки, купол) — контур «IHG · Боты»
        priceLoopJob = scope.launch(com.cryptobot.app.data.TrafficMeter.asElement(
            com.cryptobot.app.data.TrafficMeter.IHG)) {
            while (isActive) {
              runCatching {
                feedAdapter.syncScannerTasks(System.currentTimeMillis())
                val active = engines.values.filter { it.running && runtimes[it.config.id]?.ready == true }
                if (active.isEmpty()) { delay(5_000); return@runCatching }
                feedAdapter.feedScanner.ensureRunning()
                rescueAutoReturnCheck()
                val nowMs = System.currentTimeMillis()
                // ── R317-А: ПОРТФЕЛЬНЫЙ КУПОЛ. Чистая функция плавающего
                // дефицита всех живых LIVE-ботов (без защёлок, доктрина R315:
                // пересчёт каждый такт, спадает сам, когда дефицит тает).
                // Купол закрывает только НОВЫЕ циклы (мозг §8, первая нога);
                // живые корзины, дозы, REDUCE и тейки — вне его власти ──
                run {
                    val combat = active.filter { it.config.liveMode }
                    if (combat.isNotEmpty()) {
                        var defL = 0.0; var defS = 0.0
                        for (ce in combat) {
                            val cst = ce.state.value
                            if (cst.floatL < 0) defL += -cst.floatL
                            if (cst.floatS < 0) defS += -cst.floatS
                        }
                        val dome = Ihg2Dome.assess(defL, defS, _walletEquity.value)
                        if (dome.first != domeLastLevel || dome.second != domeLastDir) {
                            val dirTxt = when {
                                dome.second > 0 -> ", перегруз ЛОНГОВ"
                                dome.second < 0 -> ", перегруз ШОРТОВ"
                                else -> "" }
                            pushEvent("🌐 КУПОЛ: ${Ihg2Dome.levelName(domeLastLevel)} → " +
                                "${Ihg2Dome.levelName(dome.first)}$dirTxt (дефицит: лонги " +
                                "${"%.1f".format(defL)}, шорты ${"%.1f".format(defS)} USDT)")
                            domeLastLevel = dome.first; domeLastDir = dome.second
                        }
                        for (ce in combat) ce.setDome(dome.first, dome.second)
                    }
                }
                for (engine in active) {
                  val id = engine.config.id
                  // R417 «ИЗОЛЯЦИЯ ТАКТА»: сбой одного бота НЕ голодает
                  // остальных. Раньше весь проход жил в одном общем
                  // runCatching — исключение в блоке первого бота прерывало
                  // такт для всех следующих КАЖДЫЙ цикл (инцидент 12.12:
                  // «жив только BTC, остальные в истории»). Сбой изолирован
                  // и виден в журнале один раз до восстановления.
                  runCatching {
                    val rt = runtimes[id] ?: return@runCatching
                    val sym = engine.config.symbol
                    val snap = feedAdapter.feedScanner.snapshot(id)
                    var fresh = false
                    if (snap != null && snap.price > 0 && snap.priceAtMs > rt.lastTickMs) {
                        rt.lastTickMs = snap.priceAtMs
                        fresh = true
                        // контекст рынка → ядро (шаг/режим)
                        val atrAbs = Indicators.atr(snap.fastCandles, 14) ?: 0.0
                        val atrPct = atrAbs / snap.price * 100.0
                        val di = Indicators.adxDi(snap.fastCandles, 14)
                        val adx = di?.first ?: 0.0   // R313: справочно, власть изъята
                        // R313: направление — структура рынка; события (свип+возврат,
                        // CHoCH) идут в ядро и журнал
                        val struct = Ihg2Structure.analyze(snap.fastCandles, snap.price)
                        feedAdapter.handleStructEvents(engine, struct, snap.price, snap.priceAtMs)
                        // R316-Г: направление структуры старшего ТФ
                        val htfDir = if (snap.trendCandles.size >= 30)
                            Ihg2Structure.analyze(snap.trendCandles, snap.price).dir else 0
                        val trendAtr = Indicators.atr(snap.trendCandles, 14) ?: 0.0
                        if (trendAtr > 0)
                            rt.atrDayFrac = trendAtr / snap.price *
                                kotlin.math.sqrt(1440.0 / snap.trendTfMin.coerceAtLeast(1))
                        engine.updateContext(adx, atrPct, snap.fundingRate8h,
                            snap.nextFundingMs, feedAdapter.dirFast(sym, struct.dir, nowMs), struct.conf,
                            feedAdapter.dirHtf(sym, htfDir, nowMs), rt.atrDayFrac,
                            snap.fastCandles, snap.trendCandles)
                        // R314: часовой самоаудит исходов сигналов (первая строка — «копится», далее по часу)
                        if (snap.priceAtMs - engine.state.value.outLastAuditMs >= 3_600_000L) {
                            pushEvent(engine.auditOutcomes())
                            engine.markOutcomesAudited(snap.priceAtMs)
                        }
                        // радар манипуляций — живой поток (кормит Б1 и мозг)
                        radarOf(sym).feed(snap.price, nowMs)
                        // тик ядра
                        engine.onPrice(snap.price, nowMs)
                        if (engine.config.liveMode)
                            runCatching { executor.executeActions(engine, engine.drainActions()) }
                            .onFailure { pushEvent("⚠ $sym: исполнение действий — ${it.message}") }
                    } else if ((snap == null || nowMs - snap.priceAtMs > 60_000L) &&
                        nowMs - rt.lastRestPollMs >= 30_000L) {
                        // Резервный тикер исполняется тем же заданием сканера.
                        // Никакого обходного Bybit-вызова и отдельного рыночного пути.
                        rt.lastRestPollMs = nowMs
                        runCatching { feedAdapter.feedScanner.refreshTaskNow(id, full = false) }
                    }
                    // R319: такт S7 — живой расчёт выхода из ножниц (наблюдение),
                    // маркеры плана; дешёвая арифметика, биржу не дёргает
                    runCatching { tickS7(engine, nowMs) }
                    // Бары 1м приходят только из персонального задания сканера.
                    // lastCandleMs — метка потреблённой версии, а не обходного опроса.
                    val scanNow = feedAdapter.feedScanner.snapshot(id)
                    if (scanNow != null && scanNow.candles1mAtMs > rt.lastCandleMs &&
                        scanNow.candles1m.isNotEmpty()) {
                        rt.lastCandleMs = scanNow.candles1mAtMs
                        engine.setCandles1m(scanNow.candles1m)
                        radarOf(sym).feedCandles(scanNow.candles1m)
                    }
                    // ── такт политики (5с): ОДИН PolicyCenter — советники → политика → губернатор ──
                    if (nowMs - rt.lastBrainMs >= 5_000L) {
                        rt.lastBrainMs = nowMs
                        val policy = policies[id]
                        if (policy != null) {
                            runCatching {
                                val st = engine.state.value
                                val radar = radarOf(sym)
                                // R310-Б: страж якорей от ловушек радара (крыша Л / пол Ш) —
                                // защита ядра, а не совет политике: остаётся снаружи decide
                                engine.setTrapGuard(radar.trapCapLong(nowMs),
                                    radar.trapFloorShort(nowMs), nowMs)
                                val cfg = _bots.value.firstOrNull { it.id == id }
                                    ?: error("конфигурация бота удалена")
                                // R372 Д5 (устав·Д5): страж протухшей цены — решение
                                // по мёртвым данным опаснее пропущенного такта. Политика
                                // не рождает команд без свежего снимка; причина видна.
                                if (snap == null || snap.price <= 0 ||
                                    nowMs - snap.priceAtMs > IhgCharter.STALE_PRICE_GUARD_MS) {
                                    engine.setBrainNote("страж Д5: нет свежей цены " +
                                        (if (snap == null) "(снимка нет)"
                                        else "(${(nowMs - snap.priceAtMs) / 1000}с)") +
                                        " — такт политики пропущен")
                                    return@runCatching
                                }
                                // R365: единственная точка рождения команд. Агрегация
                                // советников (сонар/радар/TCN-direction) — внутри центра,
                                // спецификация приоритетов — шапка Ihg2PolicyCenter.
                                val cmds = policy.decide(cfg, st, snap, radar, nowMs)
                                if (cmds.isNotEmpty()) {
                                    engine.applyBrain(cmds, nowMs)
                                    if (engine.config.liveMode)
                                        executor.executeActions(engine, engine.drainActions())
                                }
                                policy.observe(cfg, engine.state.value, nowMs)
                                val nn = policy.uiState(cfg)
                                engine.setBrainNote("${nn.mode} · ${nn.status} · ${nn.modelVersion} · " +
                                    "примеры ${nn.samples} · кампании ${nn.campaigns}" +
                                    (if (nn.training) " · обучение" else ""))
                            }.onFailure {
                                pushEvent("⚠ $sym: такт политики — ${it.message}")
                            }
                        }
                    }
                    // ── R305: пульс политики (10 мин): режим, корзины, планы —
                    // мозг в карточке и журнале не молчит ──
                    if (nowMs - rt.lastPulseMs >= PULSE_GAP_MS) {
                        rt.lastPulseMs = nowMs
                        policies[id]?.let { p ->
                            runCatching {
                                // R363: пульс несёт атрибуцию исходов по авторам.
                                val attr = engine.authorStats().entries.joinToString(" · ") { (a, t) ->
                                    "$a ${t.first}W/${t.second}L ${"%.1f".format(t.third)}U" }
                                pushEvent("🧠 $sym: " + p.pulse(engine.state.value) +
                                    (if (attr.isBlank()) "" else " · $attr"))
                            }
                        }
                    }
                    // ── LIVE: поток исполнений и фандинга (15с) ──
                    if (engine.config.liveMode && nowMs - rt.lastExecPollMs >= 15_000L) {
                        rt.lastExecPollMs = nowMs
                        runCatching { executor.pollExecutions(engine, rt) }
                            .onFailure { pushEvent("⚠ $sym: сверка исполнений — ${it.message}") }
                    }
                    // ── LIVE: сверка позиций/ордеров/кошелька (60с) ──
                    if (engine.config.liveMode && nowMs - rt.lastSyncMs >= 60_000L) {
                        rt.lastSyncMs = nowMs
                        runCatching { executor.syncEngine(engine, rt) }
                            .onFailure { pushEvent("⚠ $sym: сверка с биржей — ${it.message}") }
                    }
                    // Единый ledger наблюдает факт после исполнения, не намерение политики.
                    _bots.value.firstOrNull { it.id == id }?.let { cfg ->
                        runCatching { policies[id]?.observe(cfg, engine.state.value, nowMs) }
                            .onFailure { pushEvent("⚠ $sym: event ledger — ${it.message}") }
                    }
                    // ── персист состояния и мозга (30с) ──
                    if (nowMs - rt.lastPersistMs >= 30_000L) {
                        rt.lastPersistMs = nowMs
                        persister.persistEngine(id, engine, nowMs)
                        runCatching { persister.persistBrain(id) }
                    }
                    // ── реализованная дельта → статистика результативности ──
                    val realizedNow = engine.state.value.realizedPnl
                    val delta = realizedNow - rt.lastReportedRealized
                    if (delta != 0.0) {
                        rt.lastReportedRealized = realizedNow
                        prefs.addGridRealizedDelta(delta)
                        // R304: деньги-событие — аккумулятор бота + немедленный снимок
                        prefs.addIhg2RealizedDelta(id, delta)
                        persister.persistEngine(id, engine, nowMs)
                        rt.lastPersistMs = nowMs
                    }
                    // ── цель бота (действие по достижению) ──
                    checkTarget(engine)
                  }.onFailure {
                      if (tickFailBots.add(id))
                          pushEvent("⚠ ${engine.config.symbol}: такт цены изолирован — " +
                              "${it.javaClass.simpleName}: ${it.message}")
                  }.onSuccess { tickFailBots.remove(id) }
                }
              }.onFailure {
                  pushEvent("⚠ цикл цен IHG-2: ${it.javaClass.simpleName}: ${it.message}")
              }
              delay(1_000L)
            }
        }
    }

    /** Действие по достижении цели ПнЛ (targetAction карточки): 0 стоп /
     *  1 продолжить с новой отметкой / 2 полное закрытие. База — изменение
     *  нетто-эквити от сохранённого якоря: реализованное + плавающее + фандинг − издержки. */
    private fun checkTarget(engine: Ihg2Engine) {
        val cfg = _bots.value.firstOrNull { it.id == engine.config.id } ?: return
        val target = cfg.targetPnlUsdt
        if (target == null || target <= 0) return
        val st = engine.state.value
        val netProgress = st.netPnlSinceAnchor()
        if (netProgress < target) return
        when (cfg.targetAction) {
            1 -> {
                pushEvent("🎯 ${cfg.symbol}: цель +${"%.2f".format(target)} USDT " +
                    "достигнута (нетто-эквити ${"%+.2f".format(netProgress)} USDT) — " +
                    "новая отметка, работа продолжается")
                // банкование: цель снимается, оператор задаёт новую от новой базы
                val list = _bots.value.map {
                    if (it.id == cfg.id) it.copy(targetPnlUsdt = null) else it }
                _bots.value = list; prefs.saveIhgBots(list)
                engine.resetNetEquityAnchor()
                pushEvent("ℹ ${cfg.symbol}: цель сброшена после новой нетто-отметки — " +
                    "задайте новую в карточке при необходимости")
            }
            2 -> {
                pushEvent("🎯 ${cfg.symbol}: цель достигнута — полное закрытие и остановка")
                stopBot(cfg.id)
                removeBotWithTakerClose(cfg.id)
            }
            else -> {
                pushEvent("🎯 ${cfg.symbol}: цель +${"%.2f".format(target)} USDT " +
                    "достигнута — стоп бота (TP позиций остаются на бирже)")
                stopBot(cfg.id)
            }
        }
    }

    // ── ставки комиссий и спецификация инструмента (fail-closed с ретраями) ──

    private suspend fun fetchFeeRates(api: BybitApi, symbol: String): Pair<Double, Double>? {
        val cached = feeCache[symbol]
        if (cached != null && System.currentTimeMillis() - cached.first < 600_000L)
            return cached.second to cached.third
        var attempt = 0
        while (attempt < 3) {
            val r = runCatching { api.feeRate(symbol) }
            val v = r.getOrNull()
            if (v != null) {
                feeCache[symbol] = Triple(System.currentTimeMillis(), v.first, v.second)
                return v
            }
            attempt++
            if (attempt < 3) delay(if (attempt == 1) 1_000L else 3_000L)
        }
        return null
    }

    private suspend fun fetchInstrumentRules(api: BybitApi, symbol: String):
            Pair<BybitApi.InstrumentRules?, String?> {
        var attempt = 0
        var err: String? = null
        while (attempt < 4) {
            val r = runCatching { api.instrumentRules(symbol) }
            val v = r.getOrNull()
            if (v != null) return v to null
            err = r.exceptionOrNull()?.message
            attempt++
            if (attempt < 4) delay(1_000L * attempt)
        }
        return null to err
    }

    // ── телеметрия траекторий (витрина сторон флота) ──

    fun trajectorySamples(): List<TrajectoryTracker.PosSample> {
        val out = ArrayList<TrajectoryTracker.PosSample>(engines.size * 2)
        engines.values.forEach { engine ->
            val st = engine.state.value
            if (st.startMs <= 0 || st.lastPrice <= 0) return@forEach
            val sym = engine.config.symbol
            val extras = buildMap {
                put("reg", if (st.regimeFlat) "flat" else "trend")
                put("td", st.trendDir.toString())
                put("mode", if (st.liveMode) "live" else "sim")
            }
            val lev = engine.config.leverage.toDouble()
            if (st.qtyL > 0 && st.avgL > 0) out.add(
                TrajectoryTracker.PosSample("IHG", "${engine.config.id}|L", sym, "L",
                    st.qtyL, st.avgL, st.lastPrice, lev, extras = extras))
            if (st.qtyS > 0 && st.avgS > 0) out.add(
                TrajectoryTracker.PosSample("IHG", "${engine.config.id}|S", sym, "S",
                    st.qtyS, st.avgS, st.lastPrice, lev, extras = extras))
        }
        return out
    }

    /** Освежители рыночных данных трекера — публичные тикеры Bybit (без ключей). */
    @Volatile private var trajectoryRefreshersWired = false
    internal fun wireTrajectoryRefreshers() {
        if (trajectoryRefreshersWired) return
        trajectoryRefreshersWired = true
        // Телеметрия IHG читает те же задания, а не создаёт второй рыночный контур.
        TrajectoryTracker.priceRefresher = TrajectoryTracker.PriceRefresher { syms ->
            val bySymbol = _bots.value.associate { it.symbol to it.id }
            syms.mapNotNull { s -> bySymbol[s]?.let { id -> feedAdapter.feedScanner.snapshot(id) } }
                .filter { it.price > 0.0 }.associate { it.symbol to it.price }
        }
        TrajectoryTracker.fundingRefresher = TrajectoryTracker.FundingRefresher { syms ->
            val bySymbol = _bots.value.associate { it.symbol to it.id }
            syms.mapNotNull { s -> bySymbol[s]?.let { id -> feedAdapter.feedScanner.snapshot(id) } }
                .associate { it.symbol to it.fundingRate8h }
        }
    }

    // ── журнал ──

    internal fun pushEvent(msg: String) {
        val now = System.currentTimeMillis()
        val t = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())
            .format(java.util.Date(now))
        val line = "$t  $msg"
        val bot = _bots.value.firstOrNull { b -> msg.contains("${b.symbol}:") }
        if (bot != null) {
            val jl = journalByBot.getOrPut(bot.id) {
                java.util.concurrent.CopyOnWriteArrayList(prefs.loadBotEventsTs(bot.id))
            }
            val bl = JournalCycle.appended(jl.toList(), now, line)
            jl.clear(); jl.addAll(bl)
            _botEvents.value = _botEvents.value + (bot.id to bl.map { it.second })
            runCatching { prefs.saveBotEventsTs(bot.id, bl) }
        }
        val list = JournalCycle.appended(journalTs.toList(), now, line)
        journalTs.clear(); journalTs.addAll(list)
        _events.value = list.map { it.second }
        runCatching { prefs.saveGridEventsTs(list) }
    }

    fun neuralState(botId: String): IhgNeuralUiState? =
        _bots.value.firstOrNull { it.id == botId }?.let { cfg ->
            // R365: консоль советника — через центр политики живого бота;
            // для остановленного — тот же общий инстанс напрямую (только чтение)
            policies[botId]?.uiState(cfg) ?: neuralCenter.uiState(cfg)
        }

    /** Ручной допуск конкретной validated-версии в LIVE. null — полный bypass. */
    fun setNeuralLive(botId: String, version: String?): Boolean {
        val cfg = _bots.value.firstOrNull { it.id == botId } ?: return false
        if (cfg.paperMode) return false
        val center = policies[botId]
        val updated = runCatching {
            if (version == null) center?.disableLiveNeural(cfg) ?: neuralCenter.disableLive(cfg)
            else center?.enableLiveNeural(cfg, version) ?: neuralCenter.enableLive(cfg, version)
        }.getOrElse {
            pushEvent("⛔ ${cfg.symbol}: LIVE TCN не изменён — ${it.message}")
            return false
        }
        _bots.value = _bots.value.map { if (it.id == botId) updated else it }
        prefs.saveIhgBots(_bots.value)
        pushEvent(if (version == null) "🧠 ${cfg.symbol}: нейросеть отключена от LIVE-ордеров"
        else "🧠 ${cfg.symbol}: ручной LIVE-допуск TCN $version")
        return true
    }

    fun rollbackNeuralSim(botId: String): Boolean {
        val cfg = _bots.value.firstOrNull { it.id == botId } ?: return false
        if (!cfg.paperMode) return false
        val target = (policies[botId]?.rollbackNeuralSim() ?: neuralCenter.rollbackSim()) ?: return false
        pushEvent("↩ ${cfg.symbol}: SIM TCN откачена к $target; LIVE не затронут")
        return true
    }

    fun writeNeuralLedger(botId: String, out: Appendable, jsonl: Boolean = false) {
        val symbol = _bots.value.firstOrNull { it.id == botId }?.symbol ?: botId
        policies[botId]?.let { it.writeNeuralLedger(out, jsonl); return }
        if (jsonl) neuralCenter.writeJsonl(botId, symbol, out)
        else neuralCenter.writeText(botId, symbol, out)
    }

    fun exportNeuralLedger(botId: String, jsonl: Boolean = false): String =
        buildString { writeNeuralLedger(botId, this, jsonl) }

    /** Потоковый экспорт персонального журнала без общей итоговой строки. */
    fun writeBotJournal(botId: String, out: Appendable) {
        val sym = _bots.value.firstOrNull { it.id == botId }?.symbol ?: botId
        val df = java.text.SimpleDateFormat("dd.MM HH:mm:ss", java.util.Locale.getDefault())
        out.append("Журнал IHG-2 бота ").append(sym).append(" · экспорт ")
            .append(java.text.SimpleDateFormat("dd.MM.yyyy HH:mm:ss",
                java.util.Locale.getDefault()).format(java.util.Date()))
            .append("\n")
        val list = journalByBot[botId]?.toList() ?: prefs.loadBotEventsTs(botId)
        if (list.isEmpty()) out.append("— записей пока нет —\n")
        list.forEach { (ms, line) ->
            out.append(df.format(java.util.Date(ms))).append(" | ").append(line).append("\n")
        }
    }

    fun exportBotJournal(botId: String): String = buildString { writeBotJournal(botId, this) }

    /** Потоковый экспорт общего суточного журнала. */
    fun writeJournal(out: Appendable) {
        val df = java.text.SimpleDateFormat("dd.MM HH:mm:ss", java.util.Locale.getDefault())
        out.append("Журнал действий IHG-2 CryptoBot · экспорт ")
            .append(java.text.SimpleDateFormat("dd.MM.yyyy HH:mm:ss",
                java.util.Locale.getDefault()).format(java.util.Date()))
            .append("\n")
        journalTs.forEach { (ms, line) ->
            out.append(df.format(java.util.Date(ms))).append(" | ").append(line).append("\n")
        }
    }

    fun exportJournal(): String = buildString { writeJournal(this) }

    companion object {
        /** Минимальная устойчивость кандидата структурного направления. */
        const val STRUCT_HYST_MS = 10 * 60_000L
        /** Кулдаун авто-перезапуска после неудачного старта (анти-спам журнала). */
        private const val START_FAIL_COOLDOWN_MS = 60_000L

        /** R305: пульс нейросети в журнал/карточку — раз в 10 минут. */
        private const val PULSE_GAP_MS = 10 * 60_000L

        /** R305: автоповтор запуска — пауза 1 мин ×2^(n−1), потолок 15 мин, максимум 5. */
        private const val RETRY_BASE_MS = 60_000L
        private const val RETRY_MAX_MS = 15 * 60_000L
        private const val RETRY_MAX = 5

        @Volatile
        private var instance: IhgBotManager? = null

        /** Доступ к уже созданному менеджеру БЕЗ создания. */
        fun peek(): IhgBotManager? = instance

        fun get(context: Context): IhgBotManager =
            instance ?: synchronized(this) {
                instance ?: IhgBotManager(context.applicationContext).also {
                    instance = it
                    TrajectoryTracker.registerProvider("IHG") {
                        peek()?.trajectorySamples().orEmpty()
                    }
                    it.wireTrajectoryRefreshers()
                    TrajectoryTracker.attach(context)
                }
            }
    }
}
