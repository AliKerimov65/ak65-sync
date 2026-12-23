package com.cryptobot.app.engine

import com.cryptobot.app.Platform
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

data class Ihg1Portfolio(
    val equity: Double = 0.0,
    val available: Double = 0.0,
    val marginUsed: Double = 0.0,
    val positions: Int = 0,
    val tsMs: Long = 0L,
)

class Ihg1Persister {
    private val prefs = Platform.prefs()
    fun save(state: Ihg1State): Boolean = runCatching { prefs.saveIhg1State(state.botId, ihg1StateToJson(state)) }.getOrDefault(false)
    fun load(config: Ihg1Config): Ihg1State? = prefs.loadIhg1State(config.id)?.let { raw ->
        runCatching { ihg1StateFromJson(raw, config.paperEquityUsdt) }.getOrNull()
    }
    fun wasRunning(config: Ihg1Config): Boolean = prefs.loadIhg1State(config.id)?.let(::ihg1RunningFlag) == true
    fun delete(botId: String) = prefs.deleteIhg1State(botId)
}

/** Оркестратор только IHG1. Дубликат символа запрещён внутри IHG1, но не между IHG и IHG1. */
class Ihg1Manager private constructor() {
    private val prefs = Platform.prefs()
    private val persister = Ihg1Persister()
    private val scanner = Ihg1Scanner.get()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val engines = ConcurrentHashMap<String, Ihg1Engine>()
    private val jobs = ConcurrentHashMap<String, kotlinx.coroutines.Job>()
    private val lastErrorEvent = ConcurrentHashMap<String, Long>()
    private val _bots = MutableStateFlow<List<Ihg1Config>>(emptyList())
    val bots: StateFlow<List<Ihg1Config>> = _bots
    private val _events = MutableStateFlow<List<String>>(emptyList())
    val events: StateFlow<List<String>> = _events
    private val _botEvents = MutableStateFlow<Map<String, List<String>>>(emptyMap())
    val botEvents: StateFlow<Map<String, List<String>>> = _botEvents
    private val _simPortfolio = MutableStateFlow(Ihg1Portfolio())
    val simPortfolio: StateFlow<Ihg1Portfolio> = _simPortfolio

    init {
        if (!Platform.serverViewerMode) {
            val resumeIds = mutableListOf<String>()
            val loaded = prefs.loadIhg1Bots().map { config ->
                val previous = persister.load(config)
                if (previous?.running == true) resumeIds += config.id
                engines[config.id] = Ihg1Engine(config, restored = previous?.copy(running = false, phase = Ihg1Phase.T4))
                config.normalized()
            }
            _bots.value = loaded; prefs.saveIhg1Bots(loaded)
            resumeIds.forEach { id -> scope.launch { startBot(id, restoring = true) } }
            updatePortfolio()
        }
    }

    fun statesOf(id: String): StateFlow<Ihg1State>? = engines[id]?.state
    fun scanner(): Ihg1Scanner = scanner

    fun addBot(config: Ihg1Config): Boolean {
        if (Platform.serverViewerMode) return false
        val c = config.normalized()
        if (c.symbol.isBlank() || !c.symbol.endsWith("USDT") || _bots.value.any { it.symbol == c.symbol }) return false
        _bots.value += c; engines[c.id] = Ihg1Engine(c); prefs.saveIhg1Bots(_bots.value)
        pushEvent(c.id, "IHG1 ADAPTIVE HEDGE GRID создан · SIM · ожидает ручного старта")
        return true
    }

    fun updateBot(config: Ihg1Config): Boolean {
        if (Platform.serverViewerMode) return false
        val c = config.normalized(); val engine = engines[c.id] ?: return false
        if (_bots.value.none { it.id == c.id }) return false
        _bots.value = _bots.value.map { if (it.id == c.id) c else it }
        engine.updateConfig(c); prefs.saveIhg1Bots(_bots.value)
        pushEvent(c.id, "Настройки IHG1 сохранены · sizing открытой сессии не пересчитан")
        return true
    }

    fun startBot(id: String, restoring: Boolean = false): Boolean {
        if (Platform.serverViewerMode) return false
        val config = _bots.value.firstOrNull { it.id == id } ?: return false
        val engine = engines[id] ?: return false
        if (jobs[id]?.isActive == true) return true
        if (!config.paperMode) { pushEvent(id, "LIVE заблокирован независимо от результата IHG"); return false }
        engine.start(); scanner.upsertTask(id, config.symbol, Ihg1Phase.T0)
        val job = scope.launch {
            scanner.snapshotFlow(id).collect { snapshot ->
                if (snapshot == null) return@collect
                val before = engine.state.value
                engine.onSnapshot(snapshot)
                val after = engine.state.value
                journalChanges(config, before, after)
                if (after.tickError.isNotBlank()) {
                    val last = lastErrorEvent[id] ?: 0L
                    if (snapshot.priceAtMs - last >= 60_000L) {
                        lastErrorEvent[id] = snapshot.priceAtMs; pushEvent(id, "СБОЙ ТАКТА: ${after.tickError}")
                    }
                }
                if (!persister.save(after)) pushEvent(id, "ОШИБКА СНИМКА IHG1: состояние не сохранено")
                if (after.phase != Ihg1Phase.T4 && after.phase != scannerTaskPhase(id))
                    scanner.upsertTask(id, config.symbol, after.phase)
                updatePortfolio()
            }
        }
        jobs[id] = job
        pushEvent(id, if (restoring) "Восстановлен независимый контур IHG1" else "Ручной старт IHG1 · задание T0 выдано")
        return true
    }

    private fun scannerTaskPhase(id: String): Ihg1Phase? = scanner.status.value.tasks.firstOrNull { it.task.botId == id }?.task?.phase

    fun stopBot(id: String) {
        if (Platform.serverViewerMode) return
        val engine = engines[id] ?: return
        jobs.remove(id)?.cancel(); engine.stop(System.currentTimeMillis()); scanner.removeTask(id)
        persister.save(engine.state.value)
        pushEvent(id, "IHG1 остановлен · задания сохранены без исполнения · сканер удалён")
        updatePortfolio()
    }

    fun manualClose(id: String, price: Double, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (Platform.serverViewerMode) return false
        val engine = engines[id] ?: return false
        if (!engine.manualClose(price, nowMs)) return false
        jobs.remove(id)?.cancel(); scanner.removeTask(id); persister.save(engine.state.value)
        pushEvent(id, "Ручное закрытие всей IHG1-корзины выполнено · новая сессия не запущена")
        updatePortfolio(); return true
    }

    fun removeBot(id: String): Boolean {
        if (Platform.serverViewerMode) return false
        val state = engines[id]?.state?.value ?: return false
        if (state.openOrders().isNotEmpty()) { pushEvent(id, "Удаление запрещено: есть открытая IHG1-позиция"); return false }
        stopBot(id); jobs.remove(id)?.cancel(); engines.remove(id); scanner.removeTask(id)
        _bots.value = _bots.value.filterNot { it.id == id }; prefs.saveIhg1Bots(_bots.value); persister.delete(id)
        _botEvents.value -= id; pushEvent("Бот IHG1 ${state.symbol} удалён"); updatePortfolio(); return true
    }

    fun applyRemoteSnapshot(items: List<Pair<Ihg1Config, Ihg1State>>, sharedJournal: List<String>, botJournals: Map<String, List<String>>) {
        if (!Platform.serverViewerMode) return
        val configs = items.map { it.first }; val ids = configs.mapTo(HashSet()) { it.id }
        engines.keys.filter { it !in ids }.forEach { engines.remove(it) }
        items.forEach { (config, state) ->
            val engine = engines.getOrPut(config.id) { Ihg1Engine(config, restored = state) }
            engine.updateConfig(config); engine.applyViewerState(state)
        }
        if (_bots.value != configs) _bots.value = configs
        _events.value = sharedJournal; _botEvents.value = botJournals; updatePortfolio()
    }

    fun resumeIfNeeded() {
        if (Platform.serverViewerMode) return
        _bots.value.forEach { c -> if (engines[c.id]?.state?.value?.running == true) startBot(c.id, restoring = true) }
    }

    private fun journalChanges(config: Ihg1Config, before: Ihg1State, after: Ihg1State) {
        after.tradeEvents.drop(before.tradeEvents.size).forEach { event ->
            val text = when (event.type) {
                Ihg1EventType.GRID_ENTRY -> "${event.side} GRID L${event.level} вход ${fmt(event.price)} · qty ${event.qty}"
                Ihg1EventType.HEDGE_ENTRY -> "${event.side} HEDGE L${event.level} вход ${fmt(event.price)} · qty ${event.qty}"
                Ihg1EventType.TRAIL_UP -> "TRAIL UP · новый SELL ${fmt(event.price)}"
                Ihg1EventType.TRAIL_DOWN -> "TRAIL DOWN · новый BUY ${fmt(event.price)}"
                Ihg1EventType.SIDE_TP -> "${event.side} TP всей стороны ${fmt(event.price)} · нетто ${"%+.4f".format(Locale.US, event.netPnl)} USDT"
                Ihg1EventType.MANUAL_CLOSE -> "${event.side} ручное закрытие ${fmt(event.price)} · нетто ${"%+.4f".format(Locale.US, event.netPnl)} USDT"
            }
            pushEvent(config.id, text)
        }
        if (before.anchorPrice <= 0 && after.anchorPrice > 0)
            pushEvent(config.id, "Сетка IHG1 от ${fmt(after.anchorPrice)} · шаг ${after.gridStepPct}% · N=${after.sessionLevels}/сторона")
        else if (after.anchorPrice > 0 && before.generation != after.generation)
            pushEvent(config.id, "FLAT RECENTER · P0 ${fmt(before.anchorPrice)} → ${fmt(after.anchorPrice)} · шаг ${after.gridStepPct}%")
        if (before.baseStepPct != after.baseStepPct && after.baseStepPct > 0 && before.baseStepPct > 0)
            pushEvent(config.id, "ATR-шаг ${before.baseStepPct}% → ${after.baseStepPct}%")
    }

    private fun updatePortfolio() {
        val states = engines.values.map { it.state.value }
        val equity = states.sumOf { it.equity + it.floatingPnl }; val margin = states.sumOf { it.marginUsed }
        _simPortfolio.value = Ihg1Portfolio(equity, (equity - margin).coerceAtLeast(0.0), margin,
            states.sumOf { s -> Ihg1Side.entries.count { side -> s.qty(side) > 0 } }, System.currentTimeMillis())
    }

    private fun pushEvent(botId: String, text: String) {
        val stamped = "${SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())}  $text"
        _botEvents.value += botId to ((_botEvents.value[botId] ?: emptyList()) + stamped).takeLast(160)
        pushEvent("${_bots.value.firstOrNull { it.id == botId }?.symbol?.let { "$it · " } ?: ""}$text")
    }
    private fun pushEvent(text: String) {
        val stamped = "${SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())}  $text"
        _events.value = (_events.value + stamped).takeLast(240)
    }

    fun exportBotJournal(id: String): String = (_botEvents.value[id] ?: emptyList()).joinToString("\n")
    fun exportJournal(): String = _events.value.joinToString("\n")
    fun writeBotJournal(id: String, out: Writer) { out.appendLine(exportBotJournal(id)) }
    fun writeJournal(out: Writer) { out.appendLine(exportJournal()) }

    companion object {
        @Volatile private var instance: Ihg1Manager? = null
        fun get(): Ihg1Manager = instance ?: synchronized(this) { instance ?: Ihg1Manager().also { instance = it } }
        fun peek(): Ihg1Manager? = instance
        private fun fmt(v: Double): String = if (v >= 1) "%.4f".format(Locale.US, v) else "%.8f".format(Locale.US, v)
    }
}
