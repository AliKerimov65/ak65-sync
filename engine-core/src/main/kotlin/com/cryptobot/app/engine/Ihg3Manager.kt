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
            val loaded = prefs.loadIhgBots()
            _bots.value = loaded
            loaded.forEach { config ->
                val restored = persister.load(config)
                val hasRisk = restored?.legs?.any { it.activeEntry || it.openPosition } == true
                val resume = restored?.running == true && hasRisk
                val initial = restored?.copy(running = false, phase = Ihg3Phase.T4)
                engines[config.id] = Ihg3Engine(config, restored = initial)
                if (resume) scope.launch { startBot(config.id, restoring = true) }
            }
            updatePortfolio()
        }
    }

    fun statesOf(id: String): StateFlow<Ihg3State>? = engines[id]?.state
    fun scanner(): Ihg3Scanner = scanner

    fun addBot(config: Ihg3Config): Boolean {
        if (Platform.serverViewerMode) return false
        val c = config.normalized()
        if (c.symbol.isBlank() || !c.symbol.endsWith("USDT") || _bots.value.any { it.symbol == c.symbol }) return false
        _bots.value = _bots.value + c
        engines[c.id] = Ihg3Engine(c)
        prefs.saveIhgBots(_bots.value)
        pushEvent(c.id, "IHG-3 создан · SIM · задание появится после ручного старта")
        return true
    }

    fun updateBot(config: Ihg3Config): Boolean {
        if (Platform.serverViewerMode) return false
        val c = config.normalized()
        val engine = engines[c.id] ?: return false
        if (_bots.value.none { it.id == c.id }) return false
        _bots.value = _bots.value.map { if (it.id == c.id) c else it }
        engine.updateConfig(c)
        prefs.saveIhgBots(_bots.value)
        pushEvent(c.id, "Параметры IHG-3 сохранены · открытые ноги и история сохранены")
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
        jobs.remove(id)?.cancel()
        engine.stop(now)
        scanner.removeTask(id)
        persister.save(engine.state.value)
        prefs.gridBotsWereRunning = engines.values.any { it.state.value.running }
        pushEvent(id, "Остановлен · входы сняты · задание удалено · трафик 0")
        updatePortfolio()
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

    /** После перезапуска сервис вызывает только восстановление живого риска. */
    fun resumeIfNeeded() {
        if (Platform.serverViewerMode) return
        _bots.value.forEach { c ->
            val s = engines[c.id]?.state?.value
            if (s?.running == true && s.legs.any { it.activeEntry || it.openPosition }) startBot(c.id, restoring = true)
        }
    }

    private fun journalLegChanges(config: Ihg3Config, before: Ihg3State, after: Ihg3State) {
        // Ledger уже персистнут: после restore старые события не журналируются повторно.
        after.tradeEvents.drop(before.tradeEvents.size).forEach { event ->
            val text = when (event.type) {
                Ihg3TradeEventType.ENTRY -> "${event.side} вход ${fmt(event.price)} · qty ${event.qty} · общий TP v${after.tpVersion(event.side)} ${fmt(after.takeProfit(event.side))}"
                Ihg3TradeEventType.ADD -> "${event.side} добор L${event.level + 1} ${fmt(event.price)} · qty ${event.qty} · TP v${after.tpVersion(event.side)} ${fmt(after.takeProfit(event.side))}"
                Ihg3TradeEventType.BASKET_TP -> "${event.side} КОРЗИНА закрыта по общему TP ${fmt(event.price)} · нетто ${"%+.4f".format(Locale.US, event.netPnl)} USDT"
                Ihg3TradeEventType.INVALIDATION -> "${event.side} корзина закрыта по инвалидации · нетто ${"%+.4f".format(Locale.US, event.netPnl)} USDT"
                Ihg3TradeEventType.DISASTER -> "${event.side} DISASTER · вся корзина закрыта · нетто ${"%+.4f".format(Locale.US, event.netPnl)} USDT"
                Ihg3TradeEventType.TIMEOUT -> "${event.side} TIMEOUT · вся корзина закрыта · нетто ${"%+.4f".format(Locale.US, event.netPnl)} USDT"
            }
            pushEvent(config.id, text)
        }
        if (before.anchorL > 0 && after.anchorL != before.anchorL && after.anchorL > 0)
            pushEvent(config.id, "Пустая LONG-сетка переякорена: ${fmt(before.anchorL)} → ${fmt(after.anchorL)}")
        if (before.anchorS > 0 && after.anchorS != before.anchorS && after.anchorS > 0)
            pushEvent(config.id, "Пустая SHORT-сетка переякорена: ${fmt(before.anchorS)} → ${fmt(after.anchorS)}")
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

fun ihg3ManagedMark(running: Boolean): String = if (running) "IHG-3" else ""
