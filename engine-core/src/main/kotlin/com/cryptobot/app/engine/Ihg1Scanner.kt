package com.cryptobot.app.engine

import com.cryptobot.app.bybit.BybitApi
import com.cryptobot.app.bybit.BybitEnv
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
import java.util.concurrent.ConcurrentHashMap

/** Отдельный владелец рыночных заданий IHG1; задачи IHG3 здесь не читаются и не изменяются. */
class Ihg1Scanner private constructor() {
    private val api = BybitApi("", "", BybitEnv.MAINNET)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tasks = ConcurrentHashMap<String, Ihg1ScanTask>()
    private val flows = ConcurrentHashMap<String, MutableStateFlow<Ihg1Snapshot?>>()
    private val statuses = ConcurrentHashMap<String, Ihg1ScanStatus>()
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val nextPrice = ConcurrentHashMap<String, Long>()
    private val next1m = ConcurrentHashMap<String, Long>()
    private val nextBook = ConcurrentHashMap<String, Long>()
    private val next1h = ConcurrentHashMap<String, Long>()
    private val revisions = ConcurrentHashMap<String, Long>()
    private val instrumentRules = ConcurrentHashMap<String, Ihg1Rules>()
    private val _status = MutableStateFlow(Ihg1ScannerStatus())
    val status: StateFlow<Ihg1ScannerStatus> = _status
    private var started = false

    @Synchronized
    fun ensureRunning() {
        if (com.cryptobot.app.Platform.serverViewerMode || started) return
        started = true
        scope.launch {
            while (isActive) {
                tasks.values.forEach { task -> if (task.phase != Ihg1Phase.T4) launchLoad(task) }
                delay(500L)
            }
        }
    }

    fun snapshotFlow(botId: String): StateFlow<Ihg1Snapshot?> = flows.getOrPut(botId) { MutableStateFlow(null) }
    fun snapshot(botId: String): Ihg1Snapshot? = snapshotFlow(botId).value
    fun taskCount(): Int = tasks.size

    fun upsertTask(botId: String, symbol: String, phase: Ihg1Phase) {
        if (phase == Ihg1Phase.T4) { removeTask(botId); return }
        val revision = (revisions[botId] ?: 0L) + 1L; revisions[botId] = revision
        val task = Ihg1ScanTask(botId, symbol, phase, revision)
        val old = tasks.put(botId, task)
        if (old?.symbol != symbol) flows[botId]?.value = null
        statuses[botId] = (statuses[botId] ?: Ihg1ScanStatus(task)).copy(task = task, lastError = "")
        nextPrice[botId] = 0L
        if (old?.phase != phase) { next1m[botId] = 0L; nextBook[botId] = 0L; next1h[botId] = 0L }
        ensureRunning(); publishStatus()
    }

    fun removeTask(botId: String) {
        tasks.remove(botId); statuses.remove(botId); nextPrice.remove(botId); next1m.remove(botId)
        nextBook.remove(botId); next1h.remove(botId); flows[botId]?.value = null
        locks.remove(botId); revisions.remove(botId); instrumentRules.remove(botId); publishStatus()
    }

    suspend fun refreshTaskNow(botId: String): Boolean {
        val task = tasks[botId] ?: return false
        nextPrice[botId] = 0L; next1m[botId] = 0L; nextBook[botId] = 0L; next1h[botId] = 0L
        return load(task, force = true)
    }

    fun applyRemoteSnapshot(remoteTasks: List<Ihg1ScanStatus>, snapshots: Map<String, Ihg1Snapshot>) {
        if (!com.cryptobot.app.Platform.serverViewerMode) return
        tasks.clear(); statuses.clear()
        remoteTasks.forEach { tasks[it.task.botId] = it.task; statuses[it.task.botId] = it }
        val ids = remoteTasks.mapTo(HashSet()) { it.task.botId }
        flows.keys.filter { it !in ids }.forEach { flows.remove(it) }
        snapshots.forEach { (id, snap) -> flows.getOrPut(id) { MutableStateFlow(null) }.value = snap }
        publishStatus()
    }

    private fun launchLoad(task: Ihg1ScanTask) {
        val status = statuses[task.botId] ?: return
        if (status.inFlight) return
        statuses[task.botId] = status.copy(inFlight = true)
        scope.launch { try { load(task, false) } catch (t: Throwable) { fail(task.botId, t) } }
    }

    private suspend fun load(task: Ihg1ScanTask, force: Boolean): Boolean {
        val lock = locks.getOrPut(task.botId) { Mutex() }
        lock.withLock {
            val current = tasks[task.botId] ?: return false
            if (current.revision != task.revision && !force) {
                statuses.computeIfPresent(task.botId) { _, status -> status.copy(task = current, inFlight = false) }
                publishStatus(); return false
            }
            val now = System.currentTimeMillis()
            var snapshot = snapshotFlow(task.botId).value ?: Ihg1Snapshot(task.botId, task.symbol)
            var requests = 0L; var changed = false
            try {
                if (!instrumentRules.containsKey(task.botId)) {
                    val r = api.instrumentRules(task.symbol, requireUsdtPerpetual = true); requests++
                    check(r != null) { "Bybit не вернул правила USDT-перпа ${task.symbol}" }
                    instrumentRules[task.botId] = Ihg1Rules(r.tickSize, r.qtyStep, r.minOrderQty, r.minNotionalValue)
                }
                snapshot = snapshot.copy(rules = instrumentRules[task.botId])
                if (force || now >= (nextPrice[task.botId] ?: 0L)) {
                    val ticker = api.tickers(symbol = task.symbol).firstOrNull(); requests++
                    if (ticker != null && ticker.lastPrice > 0) {
                        snapshot = snapshot.copy(price = ticker.lastPrice, priceAtMs = System.currentTimeMillis(),
                            markPrice = ticker.markPrice.takeIf { it > 0 } ?: ticker.lastPrice,
                            fundingRate8h = ticker.fundingRate.takeIf { it.isFinite() } ?: 0.0,
                            nextFundingMs = ticker.nextFundingTime, turnover24h = ticker.turnover24h,
                            bid = if (snapshot.bookAtMs == 0L) ticker.bid1Price else snapshot.bid,
                            ask = if (snapshot.bookAtMs == 0L) ticker.ask1Price else snapshot.ask)
                        changed = true
                    }
                    nextPrice[task.botId] = now + current.pricePeriodMs
                }
                if (force || now >= (nextBook[task.botId] ?: 0L)) {
                    val book = api.orderbookSnapshot(task.symbol); requests++
                    snapshot = snapshot.copy(bid = book.bid, ask = book.ask, bookDepthUsdt = book.depthUsdt,
                        bookAtMs = System.currentTimeMillis())
                    nextBook[task.botId] = now + current.bookPeriodMs; changed = true
                }
                if (force || now >= (next1m[task.botId] ?: 0L)) {
                    snapshot = snapshot.copy(candles1m = api.klines(task.symbol, "1", 150)); requests++
                    next1m[task.botId] = now + current.candle1mPeriodMs; changed = true
                }
                if (force || now >= (next1h[task.botId] ?: 0L)) {
                    snapshot = snapshot.copy(candles1h = api.klines(task.symbol, "60", 200)); requests++
                    next1h[task.botId] = now + current.candle1hPeriodMs; changed = true
                }
                val latest = tasks[task.botId] ?: return false
                val published = changed && latest.revision == task.revision
                if (published) flows.getOrPut(task.botId) { MutableStateFlow(null) }.value = snapshot
                statuses[task.botId] = (statuses[task.botId] ?: Ihg1ScanStatus(latest)).copy(task = latest,
                    inFlight = false, lastSuccessMs = System.currentTimeMillis(), lastError = "",
                    requests = (statuses[task.botId]?.requests ?: 0L) + requests)
                publishStatus(); return published
            } catch (t: Throwable) {
                if (tasks.containsKey(task.botId)) statuses[task.botId] = (statuses[task.botId] ?: Ihg1ScanStatus(current)).copy(
                    inFlight = false, requests = (statuses[task.botId]?.requests ?: 0L) + requests)
                throw t
            }
        }
    }

    private fun fail(botId: String, t: Throwable) {
        val task = tasks[botId] ?: return
        statuses[botId] = (statuses[botId] ?: Ihg1ScanStatus(task)).copy(inFlight = false,
            lastError = "${t.javaClass.simpleName}: ${t.message ?: "без сообщения"}")
        nextPrice[botId] = System.currentTimeMillis() + 5_000L; publishStatus()
    }

    private fun publishStatus() {
        _status.value = Ihg1ScannerStatus(statuses.values.sortedBy { it.task.symbol }, statuses.values.sumOf { it.requests })
    }

    companion object {
        @Volatile private var instance: Ihg1Scanner? = null
        fun get(): Ihg1Scanner = instance ?: synchronized(this) { instance ?: Ihg1Scanner().also { instance = it } }
        fun peek(): Ihg1Scanner? = instance
    }
}
