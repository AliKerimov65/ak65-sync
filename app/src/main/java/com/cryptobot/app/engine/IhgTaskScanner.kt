package com.cryptobot.app.engine

import android.content.Context
import com.cryptobot.app.bybit.BybitApi
import com.cryptobot.app.bybit.BybitEnv
import com.cryptobot.app.data.Candle
import com.cryptobot.app.data.Prefs
import com.cryptobot.app.updates.UpdateChecker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import java.util.concurrent.ConcurrentHashMap

/**
 * Отдельный сканер контура IHG. Не связан с ScannerLoop и не имеет глобального
 * списка рынка: существуют только задания, выданные мозгом по botId.
 * Один планировщик, независимые задачи, ограниченный параллелизм и общий бюджет
 * публичных запросов Bybit. Пять активных ботов означают пять заданий.
 */
class IhgTaskScanner private constructor(private val context: Context) {

    data class Series(
        val candles: List<Candle>,
        val lastBarCloseMs: Long,
    )

    data class Snapshot(
        val botId: String,
        val symbol: String,
        val revision: Long,
        val price: Double = 0.0,
        val fundingRate8h: Double = 0.0,
        val priceAtMs: Long = 0L,
        val fastCandles: List<Candle> = emptyList(),
        val trendCandles: List<Candle> = emptyList(),
        val volCandles: List<Candle> = emptyList(),
        val candles1m: List<Candle> = emptyList(),
        val fastTfMin: Int = 0,
        val trendTfMin: Int = 0,
        val volTfMin: Int = 0,
        val fastAtMs: Long = 0L,
        val trendAtMs: Long = 0L,
        val volAtMs: Long = 0L,
        val candles1mAtMs: Long = 0L,
        val series: Map<Int, Series> = emptyMap(),
        val nextFundingMs: Long = 0L,
        val bookImb: Double = 0.0,
        val cvdSlope: Double = 0.0,
        val oiChgPct: Double = 0.0,
        val sensorAtMs: Long = 0L,
    )

    data class TaskStatus(
        val spec: IhgScanTaskSpec,
        val inFlight: Boolean = false,
        val lastAttemptMs: Long = 0L,
        val lastSuccessMs: Long = 0L,
        val lastError: String = "",
    )

    data class Status(
        val running: Boolean = false,
        val tasks: List<TaskStatus> = emptyList(),
    )

    private class TaskRuntime {
        val loadMutex = Mutex()
        @Volatile var inFlight = false
        var nextPriceAtMs = 0L
        var nextSensorAtMs = 0L
        var nextCandle1mAtMs = 0L
        val nextTfAtMs = mutableMapOf<Int, Long>()
    }

    private val prefs = Prefs(context)
    private val registry = IhgScanTaskRegistry()
    private val runtimes = ConcurrentHashMap<String, TaskRuntime>()
    private val snapshots = ConcurrentHashMap<String, Snapshot>()
    private val symbolLocks = ConcurrentHashMap<String, Mutex>()
    private val taskStates = ConcurrentHashMap<String, TaskStatus>()
    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO +
        kotlinx.coroutines.CoroutineExceptionHandler { _, t ->
            _status.value = _status.value.copy(running = false)
            System.err.println("IhgTaskScanner: ${t.javaClass.simpleName}: ${t.message}")
        })
    private var loopJob: kotlinx.coroutines.Job? = null
    private val parallelPermits = Semaphore(MAX_PARALLEL_TASKS)
    private val apiPaceMutex = Mutex()
    private var nextApiCallAtMs = 0L

    @Synchronized
    fun ensureRunning() {
        if (loopJob?.isActive == true) return
        loopJob = scope.launch { loop() }
        publishStatus()
    }

    fun snapshot(botId: String): Snapshot? = snapshots[botId]
    fun taskSpec(botId: String): IhgScanTaskSpec? = registry.spec(botId)
    fun taskCount(): Int = registry.size()

    /** Атомарная замена всего контура заданий: отсутствующие botId снимаются. */
    fun syncTasks(specs: List<IhgScanTaskSpec>) {
        val unique = specs.associateBy { it.botId }
        registry.retainOnly(unique.keys)
        val removed = runtimes.keys.filter { it !in unique.keys }
        removed.forEach {
            runtimes.remove(it)
            taskStates.remove(it)
            snapshots.remove(it)
        }
        unique.values.forEach { upsertInternal(it) }
        ensureRunning()
        publishStatus()
    }

    fun upsertTask(spec: IhgScanTaskSpec) {
        upsertInternal(spec)
        ensureRunning()
        publishStatus()
    }

    private fun upsertInternal(spec: IhgScanTaskSpec) {
        val old = registry.spec(spec.botId)
        registry.upsert(spec)
        if (old?.symbol != null && old.symbol != spec.symbol) snapshots.remove(spec.botId)
        val rt = runtimes.getOrPut(spec.botId) { TaskRuntime() }
        if (old != null && old != spec) {
            // Изменение мозгом режима/ТФ запускает новое расписание немедленно.
            // Старый снимок остаётся доступным до фактической загрузки новых баров.
            rt.nextPriceAtMs = 0L; rt.nextSensorAtMs = 0L; rt.nextCandle1mAtMs = 0L
            rt.nextTfAtMs.clear()
        }
        val state = taskStates[spec.botId]
        taskStates[spec.botId] = if (state == null) TaskStatus(spec)
        else state.copy(spec = spec, lastError = "")
    }

    fun removeTask(botId: String) {
        registry.remove(botId)
        runtimes.remove(botId)
        taskStates.remove(botId)
        snapshots.remove(botId)
        // Mutex намеренно остаётся в кэше: удалённое задание может ещё завершать
        // сетевой вызов. Повторное добавление того же symbol обязано ждать тот же lock.
        publishStatus()
    }

    /** Полный прогрев при старте/по кнопке; full=false — только резервный тикер. */
    suspend fun refreshTaskNow(botId: String, full: Boolean = true): Boolean {
        val spec = registry.spec(botId) ?: return false
        val rt = runtimes[botId] ?: return false
        val startedAt = System.currentTimeMillis()
        rt.loadMutex.lock()
        try {
            val current = registry.spec(botId)
            if (current != null)
                executeWithGuards(current, rt, forceFull = full, forcePrice = true)
        } finally {
            rt.loadMutex.unlock()
        }
        val current = registry.spec(botId) ?: return false
        val snap = snapshots[botId]
        return snap != null && snap.revision == current.revision && snap.price > 0.0 &&
            snap.priceAtMs >= startedAt
    }

    private suspend fun executeWithGuards(
        spec: IhgScanTaskSpec,
        rt: TaskRuntime,
        forceFull: Boolean,
        forcePrice: Boolean,
    ) {
        val identity = registry.identityOf(spec) ?: return
        rt.inFlight = true
        markAttempt(spec, rt)
        try {
            parallelPermits.acquire()
            val symbolMutex = symbolLocks.getOrPut(spec.symbol) { Mutex() }
            try {
                symbolMutex.lock()
                try {
                    if (registry.isCurrent(spec.botId, identity))
                        loadAndPublish(spec, identity, rt, forceFull, forcePrice)
                } finally {
                    symbolMutex.unlock()
                }
            } finally {
                parallelPermits.release()
            }
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            if (registry.isCurrent(spec.botId, identity)) {
                taskStates[spec.botId] = (taskStates[spec.botId] ?: TaskStatus(spec)).copy(
                    inFlight = false, lastError = "${t.javaClass.simpleName}: ${t.message}")
            }
        } finally {
            rt.inFlight = false
            publishStatus()
        }
    }

    private suspend fun loop() {
        while (scope.isActive) {
            val nowMs = System.currentTimeMillis()
            // Обновление идёт отдельно от планировщика: сетевой тайм-аут не останавливает задания.
            scope.launch { UpdateChecker.refreshKillSwitch(nowMs) }
            registry.specs().forEach { spec ->
                val rt = runtimes[spec.botId] ?: return@forEach
                if (!dueAny(rt, spec, nowMs) || rt.inFlight || !rt.loadMutex.tryLock()) return@forEach
                scope.launch {
                    try {
                        executeWithGuards(spec, rt, forceFull = false, forcePrice = false)
                    } finally {
                        rt.loadMutex.unlock()
                    }
                }
            }
            publishStatus()
            delay(SCHEDULER_TICK_MS)
        }
    }

    private fun dueAny(rt: TaskRuntime, spec: IhgScanTaskSpec, nowMs: Long): Boolean {
        return nowMs >= rt.nextPriceAtMs || nowMs >= rt.nextSensorAtMs ||
            nowMs >= rt.nextCandle1mAtMs || spec.effectiveTfLadder().any { tf ->
                nowMs >= (rt.nextTfAtMs[tf] ?: 0L)
            }
    }

    private suspend fun loadAndPublish(
        spec: IhgScanTaskSpec,
        identity: Long,
        rt: TaskRuntime,
        forceFull: Boolean,
        forcePrice: Boolean,
    ) {
        val startedAt = System.currentTimeMillis()
        val old = snapshots[spec.botId]?.takeIf { it.symbol == spec.symbol } ?:
            Snapshot(spec.botId, spec.symbol, spec.revision)
        val api = BybitApi("", "", BybitEnv.MAINNET)
        val errors = ArrayList<String>()

        var price = old.price
        var funding = old.fundingRate8h
        var priceAt = old.priceAtMs
        var nextFunding = old.nextFundingMs
        val doPrice = forcePrice || forceFull || startedAt >= rt.nextPriceAtMs
        if (doPrice) {
            try {
                val tick = apiCall { api.tickers("linear", spec.symbol) }
                    .firstOrNull { it.symbol == spec.symbol }
                if (tick == null || tick.lastPrice <= 0.0) {
                    errors += "тикер не вернул цену"
                } else {
                    price = tick.lastPrice
                    funding = tick.fundingRate
                    nextFunding = tick.nextFundingTime
                    priceAt = System.currentTimeMillis()
                }
            } catch (t: Throwable) { errors += "тикер: ${t.message ?: t.javaClass.simpleName}" }
        }

        val series = old.series.toMutableMap()
        val tfOk = mutableMapOf<Int, Boolean>()
        val doTf = mutableMapOf<Int, Boolean>()
        for (tf in spec.effectiveTfLadder()) {
            val due = forceFull || startedAt >= (rt.nextTfAtMs[tf] ?: 0L)
            doTf[tf] = due
            if (!due) continue
            val role = when (tf) {
                spec.fastTfMin -> "быстрый"
                spec.trendTfMin -> "трендовый"
                else -> "старший"
            }
            try {
                val barMs = tf * 60_000L
                val loaded = closedBars(apiCall {
                    api.klines(spec.symbol, tf.toString(), spec.barsFor(tf))
                }, barMs, System.currentTimeMillis())
                if (loaded.isEmpty()) errors += "$role ТФ $tf: нет закрытых баров"
                else {
                    val closeMs = loaded.last().startTime + barMs
                    series[tf] = Series(loaded, closeMs)
                    tfOk[tf] = true
                }
            } catch (t: Throwable) {
                errors += "$role ТФ $tf: ${t.message ?: t.javaClass.simpleName}"
            }
        }

        val fast = series[spec.fastTfMin]?.candles.orEmpty()
        val trend = series[spec.trendTfMin]?.candles.orEmpty()
        val vol = series[spec.volTfMin]?.candles.orEmpty()
        val fastAt = series[spec.fastTfMin]?.lastBarCloseMs ?: 0L
        val trendAt = series[spec.trendTfMin]?.lastBarCloseMs ?: 0L
        val volAt = series[spec.volTfMin]?.lastBarCloseMs ?: 0L
        var candles1m = old.candles1m
        var candles1mAt = old.candles1mAtMs
        var candle1mOk = false

        val doCandle1m = forceFull || startedAt >= rt.nextCandle1mAtMs
        if (doCandle1m) {
            try {
                val loaded = apiCall { api.klines(spec.symbol, "1", CANDLE_1M_BARS) }
                if (loaded.isEmpty()) errors += "1м: пустой ответ"
                else {
                    candles1m = loaded; candles1mAt = System.currentTimeMillis(); candle1mOk = true
                }
            } catch (t: Throwable) { errors += "1м: ${t.message ?: t.javaClass.simpleName}" }
        }

        // R416: тикер в этом цикле цену не обновил → берём живую цену из
        // последнего 1м-бара (тот же mainnet REST). Инцидент 12.12: цена
        // замирала навсегда при «здоровом» статусе «снимок Nс назад».
        if (priceAt == old.priceAtMs && candles1m.isNotEmpty()) {
            price = candles1m.last().close
            priceAt = candles1mAt.takeIf { it > 0 } ?: System.currentTimeMillis()
        }

        var bookImb = old.bookImb
        var cvd = old.cvdSlope
        var oiChg = old.oiChgPct
        var sensorAt = old.sensorAtMs
        val doSensors = forceFull || startedAt >= rt.nextSensorAtMs
        var sensorOk = false
        if (doSensors) {
            try {
                bookImb = apiCall { api.orderbookImbalance(spec.symbol) }; sensorOk = true
            } catch (t: Throwable) { errors += "стакан: ${t.message ?: t.javaClass.simpleName}" }
            try {
                cvd = apiCall { api.cvdSlope(spec.symbol) }; sensorOk = true
            } catch (t: Throwable) { errors += "CVD: ${t.message ?: t.javaClass.simpleName}" }
            try {
                val oi = apiCall { api.openInterest(spec.symbol, "15min", 2) }
                if (oi.size >= 2 && oi[1] > 0.0) {
                    oiChg = (oi[0] - oi[1]) / oi[1] * 100.0; sensorOk = true
                } else errors += "OI: недостаточно точек"
            } catch (t: Throwable) { errors += "OI: ${t.message ?: t.javaClass.simpleName}" }
            if (sensorOk) sensorAt = System.currentTimeMillis()
        }

        // Единственная точка публикации. Удаление или новая версия задания
        // делает весь сетевой результат устаревшим, включая частичные ответы.
        if (!registry.isCurrent(spec.botId, identity)) return
        val finishedAt = System.currentTimeMillis()
        snapshots[spec.botId] = Snapshot(
            botId = spec.botId, symbol = spec.symbol, revision = spec.revision,
            price = price, fundingRate8h = funding, priceAtMs = priceAt,
            fastCandles = fast, trendCandles = trend, volCandles = vol, candles1m = candles1m,
            fastTfMin = spec.fastTfMin, trendTfMin = spec.trendTfMin, volTfMin = spec.volTfMin,
            fastAtMs = fastAt, trendAtMs = trendAt, volAtMs = volAt, candles1mAtMs = candles1mAt,
            series = series.toMap(),
            nextFundingMs = nextFunding, bookImb = bookImb, cvdSlope = cvd, oiChgPct = oiChg,
            sensorAtMs = sensorAt,
        )
        if (doPrice) rt.nextPriceAtMs = finishedAt + spec.pricePeriodMs
        if (doSensors) rt.nextSensorAtMs = finishedAt + spec.sensorPeriodMs
        if (doCandle1m) rt.nextCandle1mAtMs = finishedAt +
            (if (candle1mOk) spec.candle1mPeriodMs else RETRY_FAILED_MS)
        for (tf in spec.effectiveTfLadder()) {
            if (doTf[tf] == true) {
                // R372 Д3: следующий опрос привязан к ЗАКРЫТИЮ БАРА (+1с grace),
                // а не к finishedAt+период — старый расчёт дрейфовал на время
                // сетевого ответа каждый цикл и рвал синхрон с закрытием свечи.
                rt.nextTfAtMs[tf] = nextAlignedBarAt(finishedAt, tf,
                    spec.refreshMsFor(tf), tfOk[tf] == true)
            }
        }
        val oldState = taskStates[spec.botId] ?: TaskStatus(spec)
        taskStates[spec.botId] = oldState.copy(
            spec = spec, inFlight = true, lastAttemptMs = startedAt,
            lastSuccessMs = if (errors.isEmpty()) finishedAt else oldState.lastSuccessMs,
            lastError = errors.joinToString(" · "),
        )
    }

    private fun nextAlignedBarAt(nowMs: Long, tfMin: Int, refreshMs: Long, success: Boolean): Long =
        alignedBarAt(nowMs, tfMin, refreshMs, success)

    private suspend fun <T> apiCall(block: suspend () -> T): T {
        apiPaceMutex.lock()
        return try {
            val wait = nextApiCallAtMs - System.currentTimeMillis()
            if (wait > 0) delay(wait)
            block()
        } finally {
            nextApiCallAtMs = System.currentTimeMillis() + API_MIN_GAP_MS
            apiPaceMutex.unlock()
        }
    }

    private fun markAttempt(spec: IhgScanTaskSpec, rt: TaskRuntime) {
        val old = taskStates[spec.botId] ?: TaskStatus(spec)
        taskStates[spec.botId] = old.copy(spec = spec, inFlight = true,
            lastAttemptMs = System.currentTimeMillis())
        publishStatus()
    }

    private fun publishStatus() {
        val states = registry.specs().map { spec ->
            taskStates[spec.botId]?.copy(spec = spec,
                inFlight = runtimes[spec.botId]?.inFlight == true) ?: TaskStatus(spec)
        }.sortedBy { it.spec.symbol }
        _status.value = Status(running = loopJob?.isActive == true, tasks = states)
    }

    companion object {
        const val FAST_BARS = 80
        const val TREND_BARS = 300
        const val VOL_BARS = 200
        const val CANDLE_1M_BARS = 150
        const val FAST_MIN = 40
        const val TREND_MIN = 205
        const val VOL_MIN = 60
        /** R372 Д3: ближайшая граница периода опроса после nowMs (+grace).
         *  Период — max(бар ТФ, настроенный refresh): кастомный редкий опрос
         *  сохраняет частоту, но тоже выравнивается по сетке, а не дрейфует.
         *  (Заменяет мёртвый nextCandleAt — у него не было ни одного вызова.) */
        internal fun alignedBarAt(nowMs: Long, tfMin: Int, refreshMs: Long, success: Boolean): Long {
            if (!success) return nowMs + RETRY_FAILED_MS
            val periodMs = maxOf(tfMin * 60_000L, refreshMs)
            return nowMs - (nowMs % periodMs) + periodMs + BAR_CLOSE_GRACE_MS
        }
        private const val MAX_PARALLEL_TASKS = 3
        private const val SCHEDULER_TICK_MS = 500L
        private const val API_MIN_GAP_MS = 50L
        private const val RETRY_FAILED_MS = 15_000L
        private const val BAR_CLOSE_GRACE_MS = 1_000L

        internal fun closedBars(raw: List<Candle>, barMs: Long, nowMs: Long): List<Candle> =
            if (raw.isNotEmpty() && raw.last().startTime + barMs > nowMs) raw.dropLast(1) else raw

        @Volatile private var instance: IhgTaskScanner? = null
        fun get(context: Context): IhgTaskScanner = instance ?: synchronized(this) {
            instance ?: IhgTaskScanner(context.applicationContext).also { instance = it }
        }
    }
}
