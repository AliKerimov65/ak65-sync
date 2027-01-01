package com.cryptobot.app.engine

import com.cryptobot.app.Platform

import com.cryptobot.app.data.Prefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.Writer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

data class Ihg3Portfolio(
    val equity: Double = 0.0,
    val available: Double = 0.0,
    val marginUsed: Double = 0.0,
    val positions: Int = 0,
    val tsMs: Long = 0L,
)

/** Единая граница конфигурации fixed hedge grid: legacy сбрасывается один раз. */
fun hedgeGridIhgConfig(source: Ihg3Config, resetParameters: Boolean = false): Ihg3Config {
    val base = if (resetParameters) Ihg3Config(
        id = source.id, symbol = source.symbol, paperEquityUsdt = source.paperEquityUsdt,
    ) else source
    return base.copy(
        paperMode = true,
        levels = source.levels.coerceIn(2, 20),
        legEquityPct = 0.25,
        algorithm = base.algorithm,
    ).normalized()
}

/** Тонкий оркестратор: конфиги, подписки и журнал. Торгового цикла здесь нет. */
class Ihg3Manager private constructor() {
    private val prefs = Platform.prefs()
    private val persister = Ihg3Persister()
    private val scanner = Ihg3Scanner.get()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val engines = ConcurrentHashMap<String, Ihg3Engine>()
    private val jobs = ConcurrentHashMap<String, kotlinx.coroutines.Job>()
    private val lastErrorEvent = ConcurrentHashMap<String, Long>()

    private val _bots = MutableStateFlow<List<Ihg3Config>>(emptyList())
    val bots: StateFlow<List<Ihg3Config>> = _bots
    private val _events = MutableStateFlow<List<String>>(emptyList())
    val events: StateFlow<List<String>> = _events
    private val _botEvents = MutableStateFlow<Map<String, List<String>>>(emptyMap())
    val botEvents: StateFlow<Map<String, List<String>>> = _botEvents
    private val _simPortfolio = MutableStateFlow(Ihg3Portfolio())
    val simPortfolio: StateFlow<Ihg3Portfolio> = _simPortfolio

    init {
        if (!Platform.serverViewerMode) {
            prefs.purgeLegacyIhgKeys()
            val resumeIds = mutableListOf<String>()
            val loaded = prefs.loadIhgBots().map { old ->
                val previous = persister.load(old)
                val wasRunning = persister.wasRunning(old)
                val supported = setOf(IHG3_ALGORITHM, IHG3_GCX_ALGORITHM, IHG3_LEGACY_ALGORITHM)
                val replace = old.algorithm !in supported || (previous != null && previous.algorithm !in supported)
                val config = hedgeGridIhgConfig(old, resetParameters = replace)
                if (replace) {
                    // Одноразовая жёсткая смена алгоритма: старый риск и статистика не мигрируют.
                    persister.delete(old.id)
                    engines[config.id] = Ihg3Engine(config)
                } else {
                    val migrated = previous?.let {
                        if (it.statisticsEpoch < IHG3_STATISTICS_EPOCH)
                            it.clearedStatistics(System.currentTimeMillis()).also { migrated -> persister.save(migrated) } else it
                    }
                    val initial = migrated?.copy(running = false, phase = Ihg3Phase.T4)
                    engines[config.id] = Ihg3Engine(config, restored = initial)
                }
                if (wasRunning) resumeIds += config.id
                config
            }
            // Сначала состав и новая доктрина доступны startBot, затем автозапуск.
            _bots.value = loaded
            prefs.saveIhgBots(loaded)
            resumeIds.forEach { id -> scope.launch { startBot(id, restoring = true) } }
            updatePortfolio()
        }
    }

    fun statesOf(id: String): StateFlow<Ihg3State>? = engines[id]?.state
    fun scanner(): Ihg3Scanner = scanner

    fun addBot(config: Ihg3Config): Boolean {
        if (Platform.serverViewerMode) return false
        val c = hedgeGridIhgConfig(config)
        if (c.symbol.isBlank() || !c.symbol.endsWith("USDT") || _bots.value.any { it.symbol == c.symbol }) return false
        _bots.value = _bots.value + c
        engines[c.id] = Ihg3Engine(c)
        prefs.saveIhgBots(_bots.value)
        pushEvent(c.id, if (c.gridStyle == "GCX") "GCX FIXED GRID создан · SIM · задание после ручного старта"
            else "FLOATING LOG GRID создан · SIM · задание появится после ручного старта")
        return true
    }

    fun updateBot(config: Ihg3Config): Boolean {
        if (Platform.serverViewerMode) return false
        val c = hedgeGridIhgConfig(config)
        val engine = engines[c.id] ?: return false
        if (_bots.value.none { it.id == c.id }) return false
        _bots.value = _bots.value.map { if (it.id == c.id) c else it }
        engine.updateConfig(c)
        prefs.saveIhgBots(_bots.value)
        pushEvent(c.id, "Настройки ${c.algorithm} сохранены · открытый риск не пересчитан")
        return true
    }

    fun startBot(id: String, restoring: Boolean = false): Boolean {
        if (Platform.serverViewerMode) return false
        val config = _bots.value.firstOrNull { it.id == id } ?: return false
        val engine = engines[id] ?: return false
        if (jobs[id]?.isActive == true) return true
        if (!config.paperMode) {
            pushEvent(id, "LIVE заблокирован: сначала EV ≥ +0.10R, PF ≥ 1.3, n ≥ 100 в SIM")
            return false
        }
        engine.start()
        scanner.upsertTask(id, config.symbol, Ihg3Phase.T0)
        val job = scope.launch {
            scanner.snapshotFlow(id).collect { snapshot ->
                if (snapshot == null) return@collect
                val before = engine.state.value
                val fleet = engines.values.map { it.state.value }
                val fleetEquity = fleet.sumOf { it.equity + it.floatingPnl }
                val fleetMargin = fleet.sumOf { it.marginUsed }
                engines.values.forEach { it.updatePortfolioRisk(fleetEquity, fleetMargin) }
                engine.onSnapshot(snapshot)
                val after = engine.state.value
                journalLegChanges(config, before, after)
                if (after.tickError.isNotBlank()) {
                    val last = lastErrorEvent[id] ?: 0L
                    if (snapshot.priceAtMs - last >= 60_000L) {
                        lastErrorEvent[id] = snapshot.priceAtMs
                        pushEvent(id, "СБОЙ ТАКТА: ${after.tickError}")
                    }
                }
                if (!persister.save(after)) pushEvent(id, "ОШИБКА СНИМКА: состояние не сохранено, поток не остановлен")
                if (after.phase != Ihg3Phase.T4 && after.phase != scannerTaskPhase(id)) {
                    scanner.upsertTask(id, config.symbol, after.phase)
                }
                updatePortfolio()
                if (!after.running) {
                    scanner.removeTask(id)
                    jobs.remove(id)?.cancel()
                }
            }
        }
        jobs[id] = job
        pushEvent(id, if (restoring) "Восстановлено задание для живого риска" else "Ручной старт · задание T0 выдано")
        prefs.gridBotsWereRunning = true
        return true
    }

    private fun scannerTaskPhase(id: String): Ihg3Phase? =
        scanner.status.value.tasks.firstOrNull { it.task.botId == id }?.task?.phase

    fun stopBot(id: String) {
        if (Platform.serverViewerMode) return
        val engine = engines[id] ?: return
        val now = System.currentTimeMillis()
        engine.stop(now)
        val stopping = engine.state.value.running && engine.state.value.stopping
        if (!stopping) {
            jobs.remove(id)?.cancel()
            scanner.removeTask(id)
        }
        persister.save(engine.state.value)
        prefs.gridBotsWereRunning = engines.values.any { it.state.value.running }
        pushEvent(id, if (stopping) "STOPPING · новые входы запрещены · TP" +
            (if (engine.state.value.algorithm == IHG3_GCX_ALGORITHM) " открытых ног" else " и снятие hedge") + " продолжаются до flat"
            else "Остановлен · входы сняты · задание удалено · трафик 0")
        updatePortfolio()
    }

    /** Ручное закрытие всей корзины по свежей MAINNET-цене, включая возможный убыток. */
    fun manualClose(id: String, price: Double, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (Platform.serverViewerMode) return false
        val engine = engines[id] ?: return false
        if (!engine.manualClose(price, nowMs)) return false
        jobs.remove(id)?.cancel()
        scanner.removeTask(id)
        persister.save(engine.state.value)
        prefs.gridBotsWereRunning = engines.values.any { it.state.value.running }
        pushEvent(id, "Ручное закрытие корзины выполнено · новая сессия не запущена")
        updatePortfolio()
        return true
    }

    /** Очищает только аналитическую серию; задание сканера и торговый жизненный цикл не меняются. */
    fun clearStatistics(id: String): Boolean {
        if (Platform.serverViewerMode) return false
        val engine = engines[id] ?: return false
        engine.clearStatistics(System.currentTimeMillis())
        val saved = persister.save(engine.state.value)
        pushEvent(id, if (saved) "Накопленная статистика очищена · позиции, заявки и риск-лимиты сохранены"
            else "Статистика очищена в памяти, но снимок не сохранён")
        return saved
    }

    fun removeBot(id: String): Boolean {
        if (Platform.serverViewerMode) return false
        val state = engines[id]?.state?.value ?: return false
        if (state.legs.any { it.openPosition }) { pushEvent(id, "Удаление запрещено: есть открытая корзина"); return false }
        stopBot(id)
        jobs.remove(id)?.cancel(); engines.remove(id); scanner.removeTask(id)
        _bots.value = _bots.value.filterNot { it.id == id }
        prefs.saveIhgBots(_bots.value); persister.delete(id)
        _botEvents.value = _botEvents.value - id
        pushEvent("Бот ${state.symbol} удалён")
        updatePortfolio(); return true
    }

    /** Б2: атомарное зеркало серверного состава и состояний, без торговых побочных эффектов. */
    fun applyRemoteSnapshot(
        items: List<Pair<Ihg3Config, Ihg3State>>,
        sharedJournal: List<String>,
        botJournals: Map<String, List<String>>,
    ) {
        if (!Platform.serverViewerMode) return
        val configs = items.map { it.first }
        val ids = configs.mapTo(HashSet()) { it.id }
        engines.keys.filter { it !in ids }.forEach { engines.remove(it) }
        items.forEach { (config, state) ->
            val engine = engines.getOrPut(config.id) { Ihg3Engine(config, restored = state) }
            engine.updateConfig(config)
            engine.applyViewerState(state)
        }
        if (_bots.value != configs) _bots.value = configs
        _events.value = sharedJournal
        _botEvents.value = botJournals
        updatePortfolio()
    }

    /** Работающий бот возобновляется и с риском, и в наблюдении/ожидании retest. */
    fun resumeIfNeeded() {
        if (Platform.serverViewerMode) return
        _bots.value.forEach { c ->
            val s = engines[c.id]?.state?.value
            if (s?.running == true) startBot(c.id, restoring = true)
        }
    }

    private fun journalLegChanges(config: Ihg3Config, before: Ihg3State, after: Ihg3State) {
        val previousEventIds = before.tradeEvents.mapTo(HashSet()) { it.id }
        after.tradeEvents.filter { it.id !in previousEventIds }.forEach { event ->
            val net = "%+.4f".format(Locale.US, event.netPnl)
            val text = when (event.type) {
                Ihg3TradeEventType.ENTRY, Ihg3TradeEventType.ADD ->
                    "${event.side} GRID L${event.level + 1} вход ${fmt(event.price)} · qty ${event.qty} · PostOnly"
                Ihg3TradeEventType.BASKET_TP -> "${event.side} TP ${fmt(event.price)} · нетто $net USDT"
                Ihg3TradeEventType.LOCK_ENTRY -> "${event.side} DELTA-HEDGE ${fmt(event.price)} · qty ${event.qty} · сетка заморожена"
                Ihg3TradeEventType.LOCK_TP -> "${event.side} HEDGE частично/полностью снят ${fmt(event.price)} · нетто $net USDT"
                Ihg3TradeEventType.BASKET_CLOSE -> "${event.side} корзина закрыта с положительным итогом · нетто $net USDT"
                Ihg3TradeEventType.MANUAL_CLOSE -> "${event.side} ручное закрытие ${fmt(event.price)} · нетто $net USDT"
                Ihg3TradeEventType.INVALIDATION -> "${event.side} инвалидация · нетто $net USDT"
                Ihg3TradeEventType.DISASTER -> "${event.side} защитное закрытие · нетто $net USDT"
                Ihg3TradeEventType.TIMEOUT -> "${event.side} TIMEOUT · нетто $net USDT"
            }
            pushEvent(config.id, text)
        }
        if (before.running && !after.running && after.migrationNote.isNotBlank())
            pushEvent(config.id, "СТОП · ${after.migrationNote}")
        if ((before.anchorL != after.anchorL || before.anchorS != after.anchorS) && after.anchorL > 0)
            pushEvent(config.id, "Диапазон EMA20/ATR14: ${fmt(after.anchorL)}…${fmt(after.anchorS)} · центр ${fmt(after.bandCenter)}")
        if (before.lockSide == null && after.lockSide != null)
            pushEvent(config.id, "Пробой трёх 1m · включён delta-hedge ${after.lockSide} на чистый дисбаланс")
        if (before.lockSide != null && after.lockSide == null)
            pushEvent(config.id, "Hedge полностью снят · логарифмическая сетка возобновлена")
    }

    private fun updatePortfolio() {
        val states = engines.values.map { it.state.value }
        val equity = states.sumOf { it.equity + it.floatingPnl }
        val margin = states.sumOf { it.marginUsed }
        _simPortfolio.value = Ihg3Portfolio(equity, (equity - margin).coerceAtLeast(0.0), margin,
            states.sumOf { s -> Ihg3Side.entries.sumOf { if (s.qty(it) > 0) 1.toInt() else 0 } },
            System.currentTimeMillis())
    }

    private fun pushEvent(botId: String, text: String) {
        val stamped = "${SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())}  $text"
        _botEvents.value = _botEvents.value + (botId to ((_botEvents.value[botId] ?: emptyList()) + stamped).takeLast(160))
        pushEvent("${configSymbol(botId)}$text")
    }

    private fun configSymbol(botId: String): String =
        _bots.value.firstOrNull { it.id == botId }?.symbol?.let { "$it · " } ?: ""

    private fun pushEvent(text: String) {
        val stamped = "${SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())}  $text"
        _events.value = (_events.value + stamped).takeLast(240)
    }

    fun exportBotJournal(id: String): String = (_botEvents.value[id] ?: emptyList()).joinToString("\n")
    fun exportJournal(): String = _events.value.joinToString("\n")
    fun writeBotJournal(id: String, out: Writer) { out.appendLine(exportBotJournal(id)) }
    fun writeJournal(out: Writer) { out.appendLine(exportJournal()) }

    companion object {
        @Volatile private var instance: Ihg3Manager? = null
        fun get(): Ihg3Manager = instance ?: synchronized(this) {
            instance ?: Ihg3Manager().also { instance = it }
        }
        fun peek(): Ihg3Manager? = instance
        private fun fmt(v: Double): String = if (v >= 1) "%.4f".format(Locale.US, v) else "%.8f".format(Locale.US, v)
    }
}

fun ihg3ManagedMark(running: Boolean): String = if (running) "HG" else ""
