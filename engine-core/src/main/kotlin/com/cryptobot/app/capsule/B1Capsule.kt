package com.cryptobot.app.capsule

import com.cryptobot.app.Platform
import com.cryptobot.app.bybit.BybitApi
import com.cryptobot.app.bybit.BybitEnv
import com.cryptobot.app.data.Candle
import com.cryptobot.app.data.Prefs
import com.cryptobot.app.data.Ticker
import com.cryptobot.app.data.TrafficMeter
import com.cryptobot.app.engine.SimFillModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneOffset
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Б1 · PUMP/DUMP REVERSAL — полностью новая автономная SIM-капсула.
 *
 * HourlyScanner ищет аномалию по формулам Советника на закрытых 15m.
 * CandidateWatcher ждёт слом 5m-структуры. PositionManager каждые 20 секунд
 * ведёт риск независимо от сканера и рубильника новых входов. Старые позиции,
 * журнал и статистика BASKET/SWEEP-эпохи сюда не мигрируются.
 */
object B1Capsule {
    private const val JOURNAL_CAP = 400
    private const val UI_CANDIDATES_CAP = 30
    private const val STATE_VERSION = 1

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val candidateLock = Mutex()
    private val diskLock = Mutex()
    private val logLock = Any()
    private val candidateSeries = KlineSeriesCache(40, 20, 20_000L, keepForming = false)
    private val trailSeries = KlineSeriesCache(60, 20, 60_000L, keepForming = false)
    private val rulesCache = HashMap<String, Pair<Long, B1PumpDumpLogic.Rules>>()

    @Volatile private var started = false
    @Volatile private var prefs: Prefs? = null
    @Volatile private var positions: List<Position> = emptyList()
    @Volatile private var candidates: List<Candidate> = emptyList()
    @Volatile private var watches: List<B1PumpDumpLogic.Detection> = emptyList()
    @Volatile private var seenEvents: Map<String, Long> = emptyMap()
    @Volatile private var cooldownUntil: Map<String, Long> = emptyMap()
    @Volatile private var lastPrices: Map<String, Double> = emptyMap()
    @Volatile private var lastScanMs = 0L
    @Volatile private var nextScanMs = 0L
    @Volatile private var lastPassInfo = "ожидает первый проход"
    @Volatile private var lastErrorLogMs = 0L
    @Volatile private var dayKey = ""
    @Volatile var todayNet: Double = 0.0; private set
    @Volatile var closedToday: Int = 0; private set

    data class Candidate(
        val detection: B1PumpDumpLogic.Detection,
        val createdMs: Long,
        val expiresMs: Long,
        val eventHigh: Double,
        val eventLow: Double,
        val last5BarMs: Long,
        val confirmationClose: Double = 0.0,
        val confirmationMs: Long = 0L,
        val stage: String = "WAIT_5M",
        val reason: String = "ожидает слома 5m-структуры",
    )

    data class Position(
        val id: String,
        val symbol: String,
        val longSide: Boolean,
        val strong: Boolean,
        val eventId: String,
        val entry: Double,
        val initialStop: Double,
        val stop: Double,
        val tp1: Double,
        val tp2: Double,
        val qty: Double,
        val initQty: Double,
        val riskAbs: Double,
        val stage: Int = 0,
        val trailActive: Boolean = false,
        val peak: Double = entry,
        val trough: Double = entry,
        val realizedNet: Double,
        val fundingNet: Double = 0.0,
        val mfeR: Double = 0.0,
        val maeR: Double = 0.0,
        val bornMs: Long,
        val lastProgressMs: Long = bornMs,
        val nextFundingMs: Long = 0L,
        val lastFundingMs: Long = 0L,
        val movePct: Double,
        val volRatio: Double,
        val rsi: Double,
    )

    private data class Opportunity(
        val candidate: Candidate,
        val plan: B1PumpDumpLogic.EntryPlan,
        val ticker: Ticker,
    )

    fun isEnabled(): Boolean = Platform.prefs().b1CapsuleEnabled
    fun positionsCount(): Int = positions.size
    fun freeSlots(): Int = B1PumpDumpLogic.freeSlots(prefs?.b1cMaxOpen ?: 3, positions.size)
    fun requestScan() { nextScanMs = 0L }

    /** Два независимых цикла: часовой поиск не блокирует стопы и выходы. */
    fun ensureLoop() {
        if (Platform.serverViewerMode || started) return
        started = true
        prefs = Platform.prefs()
        restore()
        scope.launch(TrafficMeter.asElement(TrafficMeter.B1C)) {
            while (true) {
                val p = prefs
                if (p != null) runCatching { managerPass(p, System.currentTimeMillis()) }
                    .onFailure { logErrorThrottled("менеджер", it) }
                delay(B1PumpDumpLogic.MANAGER_PASS_MS)
            }
        }
        scope.launch(TrafficMeter.asElement(TrafficMeter.B1C)) {
            while (true) {
                val p = prefs
                val now = System.currentTimeMillis()
                if (p != null && p.b1CapsuleEnabled && now >= nextScanMs) {
                    runCatching { scannerPass(p, now) }.onFailure {
                        nextScanMs = System.currentTimeMillis() + 5L * 60_000L
                        logErrorThrottled("сканер", it)
                    }
                }
                delay(1_000L)
            }
        }
    }

    private fun rollDay(now: Long) {
        val key = Instant.ofEpochMilli(now).atZone(ZoneOffset.UTC).toLocalDate().toString()
        if (dayKey == key) return
        dayKey = key
        todayNet = 0.0
        closedToday = 0
    }

    // ================= ЧАСОВОЙ СКАНЕР =================

    private suspend fun scannerPass(p: Prefs, now: Long) {
        val api = BybitApi("", "", BybitEnv.MAINNET)
        val tickers = api.tickers()
        val universe = tickers.filter {
            it.symbol.endsWith("USDT") && it.symbol !in CapsuleCommon.NON_CRYPTO &&
                it.turnover24h >= B1PumpDumpLogic.MIN_TURNOVER_USDT &&
                it.spreadPct <= B1PumpDumpLogic.MAX_SPREAD_PCT
        }.sortedBy { it.symbol }
        val found = supervisorScope {
            universe.chunked(8).flatMap { chunk ->
                chunk.map { t ->
                    async {
                        runCatching {
                            val raw = api.klines(t.symbol, "15", B1PumpDumpLogic.SCAN_BARS + 1)
                            val closed = B1PumpDumpLogic.closed(raw, 900_000L, now)
                                .takeLast(B1PumpDumpLogic.SCAN_BARS)
                            B1PumpDumpLogic.detect(t.symbol, closed)
                        }.getOrNull()
                    }
                }.awaitAll().mapNotNull { it }
            }
        }
        candidateLock.withLock {
            val cutoff = now - 7L * 24 * 3_600_000L
            seenEvents = seenEvents.filterValues { it >= cutoff }
            cooldownUntil = cooldownUntil.filterValues { it > now }
            val active = found.filter { it.active }.sortedWith(
                compareByDescending<B1PumpDumpLogic.Detection> { it.strong }
                    .thenByDescending { it.volRatio }.thenByDescending { abs(it.movePct) })
            val current = candidates.toMutableList()
            for (d in active) {
                if (seenEvents.containsKey(d.eventId)) continue
                seenEvents = seenEvents + (d.eventId to now)
                if (positions.any { it.symbol == d.symbol } ||
                    (cooldownUntil[d.symbol] ?: 0L) > now) continue
                current.removeAll { it.detection.symbol == d.symbol }
                current += Candidate(d, now, now + B1PumpDumpLogic.CANDIDATE_TTL_MS,
                    d.eventHigh, d.eventLow, d.signalBarMs)
                log("СИГНАЛ", d.symbol, "${d.typeRu} · move ${fmt2(d.movePct)}% · " +
                    "объём ${fmt2(d.volRatio)}× · RSI ${fmt2(d.rsi)} · ожидание 5m")
            }
            candidates = current
            watches = found.filter { !it.active }.sortedByDescending { abs(it.movePct) }
        }
        lastScanMs = now
        nextScanMs = (now / 3_600_000L + 1) * 3_600_000L + 10_000L
        lastPassInfo = "скан ${universe.size} · аномалий ${found.size} · " +
            "активных ${found.count { it.active }} · наблюдение ${found.count { !it.active }}"
        log("СКАН", "—", lastPassInfo)
        persist()
    }

    // ================= МЕНЕДЖЕР И 5M-ПОДТВЕРЖДЕНИЕ =================

    private suspend fun managerPass(p: Prefs, now: Long) {
        rollDay(now)
        val api = BybitApi("", "", BybitEnv.MAINNET)
        val tickers = api.tickers()
        lastPrices = tickers.associate { it.symbol to it.lastPrice }
        val bySymbol = tickers.associateBy { it.symbol }
        managePositions(api, bySymbol, p, now)
        if (p.b1CapsuleEnabled) {
            candidateLock.withLock {
                val alive = candidates.filter { it.expiresMs > now }
                if (alive.size != candidates.size) candidates = alive
            }
            watchCandidates(api, bySymbol, p, now)
        }
    }

    private suspend fun watchCandidates(api: BybitApi, tickers: Map<String, Ticker>, p: Prefs, now: Long) {
        val snapshot = candidates
        var changed = false
        for (original in snapshot) {
            if (original.confirmationClose > 0.0) continue
            val raw = candidateSeries.get(api, original.detection.symbol, 5, now) ?: continue
            val closed = B1PumpDumpLogic.closed(raw, 300_000L, now)
            if (closed.size < 2) continue
            val current = closed.last()
            if (current.startTime <= original.last5BarMs) continue
            val previous = closed[closed.size - 2]
            val newHigh = closed.filter { it.startTime >= original.detection.signalBarMs }
                .maxOfOrNull { it.high } ?: original.eventHigh
            val newLow = closed.filter { it.startTime >= original.detection.signalBarMs }
                .minOfOrNull { it.low } ?: original.eventLow
            val newExtreme = if (original.detection.longSide) newLow < original.eventLow
            else newHigh > original.eventHigh
            candidateLock.withLock {
                candidates = candidates.map {
                    if (it.detection.eventId != original.detection.eventId) it
                    else if (newExtreme) it.copy(eventHigh = newHigh, eventLow = newLow,
                        last5BarMs = current.startTime, reason = "новый экстремум — подтверждение сброшено")
                    else if (B1PumpDumpLogic.confirmed(original.detection.longSide, previous, current)) {
                        it.copy(eventHigh = newHigh, eventLow = newLow, last5BarMs = current.startTime,
                            confirmationClose = current.close, confirmationMs = current.startTime,
                            stage = "CONFIRMED", reason = "5m подтверждён — ожидает слот")
                    } else it.copy(eventHigh = newHigh, eventLow = newLow,
                        last5BarMs = current.startTime)
                }
            }
            changed = true
            if (newExtreme || B1PumpDumpLogic.confirmed(original.detection.longSide, previous, current)) {
                if (!newExtreme) log("ПОДТВЕРЖДЕНИЕ", original.detection.symbol,
                    "${if (original.detection.longSide) "LONG" else "SHORT"} · 5m ${fmt(current.close)}")
            }
        }
        if (!p.b1CapsuleEnabled || freeSlots() <= 0) {
            if (changed) persist()
            return
        }
        val opportunities = ArrayList<Opportunity>()
        for (c in candidates.filter { it.confirmationClose > 0.0 }) {
            val t = tickers[c.detection.symbol] ?: continue
            val rules = rulesOf(api, c.detection.symbol, now) ?: continue
            val fill = SimFillModel.takerFill(c.detection.longSide, t.lastPrice)
            val decision = B1PumpDumpLogic.buildEntry(c.detection, c.eventHigh, c.eventLow,
                c.confirmationClose, t, fill.price, p.b1cSimEquity, p.b1cPumpRiskPct, rules)
            val plan = decision.plan
            if (plan == null) {
                candidateLock.withLock {
                    candidates = candidates.map {
                        if (it.detection.eventId == c.detection.eventId)
                            it.copy(stage = "REJECTED", reason = decision.reason,
                                confirmationClose = 0.0, confirmationMs = 0L) else it
                    }
                }
                logSkip(c, "ОТКАЗ: ${decision.reason}")
                changed = true
            } else opportunities += Opportunity(c, plan, t)
        }
        opportunities.sortWith(compareByDescending<Opportunity> { it.candidate.detection.strong }
            .thenByDescending { it.plan.netRr }
            .thenByDescending { it.candidate.detection.volRatio }
            .thenByDescending { abs(it.candidate.detection.movePct) }
            .thenBy { it.candidate.detection.symbol })
        for (o in opportunities) {
            if (B1PumpDumpLogic.dailyStopHit(todayNet, p.b1cSimEquity)) break
            if (freeSlots() <= 0) break
            if (openPosition(p, o, now)) changed = true
        }
        if (changed) persist()
    }

    private suspend fun rulesOf(api: BybitApi, symbol: String, now: Long): B1PumpDumpLogic.Rules? {
        rulesCache[symbol]?.let { if (now - it.first < 3_600_000L) return it.second }
        val r = api.instrumentRules(symbol) ?: return null
        val mapped = B1PumpDumpLogic.Rules(r.tickSize, r.minOrderQty, r.maxMktOrderQty,
            r.qtyStep, r.minNotionalValue)
        rulesCache[symbol] = now to mapped
        return mapped
    }

    private suspend fun openPosition(p: Prefs, o: Opportunity, now: Long): Boolean {
        val c = o.candidate
        val d = c.detection
        if (positions.any { it.symbol == d.symbol }) return false
        if (!acquireSymbol(d.symbol)) {
            logSkip(c, "монета занята другой капсулой")
            return false
        }
        val plan = o.plan
        val entryFee = plan.entry * plan.qty * B1PumpDumpLogic.TAKER_FEE_PCT / 100.0
        val pos = Position(
            id = "b1pd-" + now.toString(36), symbol = d.symbol, longSide = d.longSide,
            strong = d.strong, eventId = d.eventId, entry = plan.entry,
            initialStop = plan.stop, stop = plan.stop, tp1 = plan.tp1, tp2 = plan.tp2,
            qty = plan.qty, initQty = plan.qty, riskAbs = plan.riskAbs,
            realizedNet = -entryFee, bornMs = now, nextFundingMs = o.ticker.nextFundingTime,
            movePct = d.movePct, volRatio = d.volRatio, rsi = d.rsi,
        )
        positions = positions + pos
        todayNet -= entryFee
        candidateLock.withLock {
            candidates = candidates.filterNot { it.detection.eventId == d.eventId }
        }
        log("ВХОД", d.symbol, "${if (d.longSide) "LONG" else "SHORT"} ${if (d.strong) "STRONG" else "NORMAL"} " +
            "@ ${fmt(plan.entry)} · SL ${fmt(plan.stop)} · TP1 ${fmt(plan.tp1)} (50%) · " +
            (if (d.strong) "трейлинг после +2R" else "TP2 ${fmt(plan.tp2)}") +
            " · риск ${fmt2(plan.riskUsdt)} USDT · move ${fmt2(d.movePct)}% · vol ${fmt2(d.volRatio)}×")
        return true
    }

    // ================= ВЕДЕНИЕ ПОЗИЦИЙ =================

    private suspend fun managePositions(api: BybitApi, tickers: Map<String, Ticker>, p: Prefs, now: Long) {
        if (positions.isEmpty()) return
        val next = ArrayList<Position>()
        var dirty = false
        for (original in positions) {
            var pos = original
            val t = tickers[pos.symbol]
            val price = t?.lastPrice ?: 0.0
            if (price <= 0.0) { next += pos; continue }
            val mfe = B1PumpDumpLogic.mfeR(pos.longSide, pos.entry, pos.riskAbs, price)
            val mae = -mfe
            if (mfe > pos.mfeR || mae > pos.maeR) {
                pos = pos.copy(mfeR = max(pos.mfeR, mfe), maeR = max(pos.maeR, mae),
                    peak = max(pos.peak, price), trough = min(pos.trough, price),
                    lastProgressMs = if (mfe > pos.mfeR) now else pos.lastProgressMs)
                dirty = true
            }
            if (t != null) {
                if (pos.nextFundingMs <= 0L && t.nextFundingTime > pos.lastFundingMs)
                    pos = pos.copy(nextFundingMs = t.nextFundingTime)
                if (pos.nextFundingMs > 0L && now >= pos.nextFundingMs && pos.lastFundingMs < pos.nextFundingMs) {
                    val at = pos.nextFundingMs
                    val delta = (if (pos.longSide) -t.fundingRate else t.fundingRate) * pos.qty * price
                    pos = pos.copy(realizedNet = pos.realizedNet + delta,
                        fundingNet = pos.fundingNet + delta, lastFundingMs = at,
                        nextFundingMs = if (t.nextFundingTime > at) t.nextFundingTime else 0L)
                    todayNet += delta
                    log("FUNDING", pos.symbol, signed(delta) + " USDT")
                    dirty = true
                }
            }
            val age = now - pos.bornMs
            val stopHit = if (pos.longSide) price <= pos.stop else price >= pos.stop
            when {
                stopHit -> {
                    closePosition(pos, "СТОП" + if (pos.trailActive) "-ТРЕЙЛИНГ" else "", price, now)
                    dirty = true
                    continue
                }
                age >= B1PumpDumpLogic.CAMPAIGN_MAX_MS -> {
                    closePosition(pos, "ТАЙМ-БОКС 24Ч", price, now); dirty = true; continue
                }
                pos.stage == 0 && age >= B1PumpDumpLogic.STAGNATION_MS && pos.mfeR < 0.5 -> {
                    closePosition(pos, "СТАГНАЦИЯ 4Ч", price, now); dirty = true; continue
                }
                pos.stage == 0 && (if (pos.longSide) price >= pos.tp1 else price <= pos.tp1) -> {
                    pos = partialTp1(pos, now); dirty = true
                }
            }
            if (pos.stage == 1) {
                if (!pos.strong && (if (pos.longSide) price >= pos.tp2 else price <= pos.tp2)) {
                    closePosition(pos, "TP2", price, now); dirty = true; continue
                }
                if (pos.strong && pos.mfeR >= 2.0) {
                    if (!pos.trailActive) {
                        pos = pos.copy(trailActive = true)
                        log("ТРЕЙЛИНГ", pos.symbol, "активирован после +2R · 1.5×ATR15")
                    }
                    val raw = trailSeries.get(api, pos.symbol, 15, now)
                    val closed = raw?.let { B1PumpDumpLogic.closed(it, 900_000L, now) }.orEmpty()
                    if (closed.size >= 15) {
                        val atr = B1PumpDumpLogic.atr(closed)
                        val high = max(pos.peak, closed.filter { it.startTime >= pos.bornMs }
                            .maxOfOrNull { it.high } ?: pos.peak)
                        val low = min(pos.trough, closed.filter { it.startTime >= pos.bornMs }
                            .minOfOrNull { it.low } ?: pos.trough)
                        val trail = B1PumpDumpLogic.chandelier(pos.longSide,
                            if (pos.longSide) high else low, atr)
                        val tighter = if (pos.longSide) trail > pos.stop else trail < pos.stop
                        if (atr > 0.0 && tighter) {
                            pos = pos.copy(stop = trail, peak = high, trough = low)
                            log("ТРЕЙЛИНГ", pos.symbol, "стоп → ${fmt(trail)}")
                        }
                    }
                    dirty = true
                }
            }
            next += pos
        }
        positions = next
        if (dirty) persist()
    }

    private fun partialTp1(pos: Position, now: Long): Position {
        val q = min(pos.initQty * B1PumpDumpLogic.TP1_FRACTION, pos.qty)
        val fill = SimFillModel.takerFill(!pos.longSide, pos.tp1).price
        val net = exitNet(pos, fill, q)
        todayNet += net
        prefs?.let { CapsuleCum.recordTp(it, "B1", 1) }
        val moved = pos.copy(qty = pos.qty - q, stage = 1,
            stop = if (pos.longSide) max(pos.stop, B1PumpDumpLogic.beStop(true, pos.entry))
            else min(pos.stop, B1PumpDumpLogic.beStop(false, pos.entry)),
            realizedNet = pos.realizedNet + net)
        log("TP1", pos.symbol, "50% @ ${fmt(fill)} → ${signed(net)} USDT · стоп BE+fees ${fmt(moved.stop)}")
        return moved
    }

    private fun exitNet(pos: Position, exit: Double, qty: Double): Double {
        val gross = B1PumpDumpLogic.gross(pos.longSide, pos.entry, exit, qty)
        val exitFee = qty * exit * B1PumpDumpLogic.TAKER_FEE_PCT / 100.0
        return gross - exitFee
    }

    private fun closePosition(pos: Position, tag: String, marketPrice: Double, now: Long) {
        val fill = SimFillModel.takerFill(!pos.longSide, marketPrice).price
        val net = exitNet(pos, fill, pos.qty)
        val total = pos.realizedNet + net
        todayNet += net
        closedToday++
        cooldownUntil = cooldownUntil + (pos.symbol to now + B1PumpDumpLogic.COOLDOWN_MS)
        releaseSymbol(pos.symbol)
        prefs?.let {
            if (tag == "TP2") CapsuleCum.recordTp(it, "B1", 2)
            CapsuleCum.recordClose(it, "B1", pos.symbol, total, now)
        }
        log(tag, pos.symbol, "закрыта @ ${fmt(fill)} → нетто сделки ${signed(total)} USDT · " +
            "MFE ${fmt2(pos.mfeR)}R · жизнь ${(now - pos.bornMs) / 60_000} мин")
    }

    // ================= ЗАНЯТОСТЬ СИМВОЛА =================

    private fun acquireSymbol(symbol: String): Boolean {
        val own = positions.any { it.symbol == symbol }
        if (own) return false
        val h1 = CapsuleExposure.holder(symbol, true)
        val h2 = CapsuleExposure.holder(symbol, false)
        if (h1 != null || h2 != null) return false
        if (!CapsuleExposure.tryAcquire("B1", symbol, true)) return false
        if (!CapsuleExposure.tryAcquire("B1", symbol, false)) {
            CapsuleExposure.release("B1", symbol, true)
            return false
        }
        return true
    }

    private fun releaseSymbol(symbol: String) {
        CapsuleExposure.release("B1", symbol, true)
        CapsuleExposure.release("B1", symbol, false)
    }

    // ================= UI / API =================

    fun panelExtra(): JSONObject {
        val p = prefs ?: Platform.prefs()
        val root = JSONObject()
        root.put("algorithm", B1PumpDumpLogic.ALGORITHM)
        root.put("maxOpen", p.b1cMaxOpen)
        root.put("riskPct", p.b1cPumpRiskPct)
        root.put("freeSlots", freeSlots())
        root.put("scanText", lastPassInfo)
        root.put("lastScanMs", lastScanMs)
        root.put("nextScanMs", nextScanMs)
        val ca = JSONArray()
        val active = candidates.sortedWith(compareByDescending<Candidate> { it.detection.strong }
            .thenByDescending { it.detection.volRatio }).map { c ->
            JSONObject().put("symbol", c.detection.symbol).put("type", c.detection.typeRu)
                .put("movePct", c.detection.movePct).put("volRatio", c.detection.volRatio)
                .put("rsi", c.detection.rsi).put("stage", c.stage).put("reason", c.reason)
                .put("strong", c.detection.strong)
        }
        val watch = watches.map { d -> JSONObject().put("symbol", d.symbol).put("type", d.typeRu)
            .put("movePct", d.movePct).put("volRatio", d.volRatio).put("rsi", d.rsi)
            .put("stage", "WATCH").put("reason", "только наблюдение").put("strong", false) }
        (active + watch).take(UI_CANDIDATES_CAP).forEach { ca.put(it) }
        root.put("candidateList", ca)
        val pa = JSONArray()
        positions.forEach { pos ->
            val price = lastPrices[pos.symbol] ?: pos.entry
            pa.put(JSONObject().put("symbol", pos.symbol)
                .put("side", if (pos.longSide) "LONG" else "SHORT")
                .put("strong", pos.strong).put("entry", pos.entry).put("stop", pos.stop)
                .put("tp1", pos.tp1).put("tp2", pos.tp2).put("qty", pos.qty)
                .put("r", B1PumpDumpLogic.mfeR(pos.longSide, pos.entry, pos.riskAbs, price))
                .put("trail", pos.trailActive).put("stage", pos.stage))
        }
        root.put("openList", pa)
        return root
    }

    fun journal(): List<String> {
        val p = prefs ?: return emptyList()
        val arr = runCatching { JSONArray(p.b1cPumpJournal) }.getOrElse { JSONArray() }
        val out = ArrayList<String>()
        val f = java.text.SimpleDateFormat("dd.MM HH:mm:ss", java.util.Locale.US)
        for (i in arr.length() - 1 downTo 0) {
            val o = arr.optJSONObject(i) ?: continue
            out.add("${f.format(java.util.Date(o.optLong("ts")))} | ${o.optString("k")} | " +
                "${o.optString("s")} | ${o.optString("t")}")
        }
        return out
    }

    private fun logSkip(c: Candidate, text: String) {
        log("ПРОПУСК", c.detection.symbol, text)
    }

    private fun logErrorThrottled(where: String, error: Throwable) {
        val now = System.currentTimeMillis()
        if (now - lastErrorLogMs < 5L * 60_000L) return
        lastErrorLogMs = now
        log("ОШИБКА", "—", "$where: ${error.javaClass.simpleName}: ${error.message}")
    }

    private fun log(kind: String, symbol: String, text: String) {
        val p = prefs ?: return
        synchronized(logLock) {
            val arr = runCatching { JSONArray(p.b1cPumpJournal) }.getOrElse { JSONArray() }
            arr.put(JSONObject().put("ts", System.currentTimeMillis()).put("k", kind)
                .put("s", symbol).put("t", text))
            while (arr.length() > JOURNAL_CAP) arr.remove(0)
            p.b1cPumpJournal = arr.toString()
        }
    }

    // ================= СТОЙКОСТЬ НОВОЙ ЭПОХИ =================

    private suspend fun persist() {
        val p = prefs ?: return
        diskLock.withLock {
            val root = JSONObject().put("version", STATE_VERSION)
                .put("algorithm", B1PumpDumpLogic.ALGORITHM).put("day", dayKey)
                .put("todayNet", todayNet).put("closedToday", closedToday)
            val pa = JSONArray()
            positions.forEach { x ->
                pa.put(JSONObject().put("id", x.id).put("s", x.symbol).put("ln", x.longSide)
                    .put("strong", x.strong).put("event", x.eventId).put("e", x.entry)
                    .put("is", x.initialStop).put("sl", x.stop).put("t1", x.tp1).put("t2", x.tp2)
                    .put("q", x.qty).put("iq", x.initQty).put("ra", x.riskAbs).put("st", x.stage)
                    .put("ta", x.trailActive).put("pk", x.peak).put("tr", x.trough)
                    .put("rz", x.realizedNet).put("fn", x.fundingNet).put("mfe", x.mfeR).put("mae", x.maeR)
                    .put("b", x.bornMs).put("lp", x.lastProgressMs).put("nf", x.nextFundingMs)
                    .put("lf", x.lastFundingMs).put("mp", x.movePct).put("vr", x.volRatio).put("rsi", x.rsi))
            }
            root.put("positions", pa)
            val ca = JSONArray()
            candidates.forEach { x ->
                val d = x.detection
                ca.put(JSONObject().put("kind", d.kind.name).put("s", d.symbol).put("sb", d.signalBarMs)
                    .put("price", d.price).put("rsi", d.rsi).put("vr", d.volRatio).put("mp", d.movePct)
                    .put("atr", d.atr15).put("eh", x.eventHigh).put("el", x.eventLow)
                    .put("created", x.createdMs).put("expires", x.expiresMs).put("last5", x.last5BarMs)
                    .put("cc", x.confirmationClose).put("cm", x.confirmationMs)
                    .put("stage", x.stage).put("reason", x.reason))
            }
            root.put("candidates", ca)
            root.put("seen", JSONObject(seenEvents))
            root.put("cooldown", JSONObject(cooldownUntil))
            p.b1cPumpState = root.toString()
            p.b1cPumpTodayNet = todayNet
            p.b1cPumpClosedToday = closedToday
        }
    }

    private fun restore() {
        val p = prefs ?: return
        val root = runCatching { JSONObject(p.b1cPumpState) }.getOrElse { return }
        if (root.optString("algorithm") != B1PumpDumpLogic.ALGORITHM) return
        dayKey = root.optString("day")
        todayNet = root.optDouble("todayNet", 0.0)
        closedToday = root.optInt("closedToday", 0)
        val restored = ArrayList<Position>()
        val pa = root.optJSONArray("positions") ?: JSONArray()
        for (i in 0 until pa.length()) {
            val o = pa.optJSONObject(i) ?: continue
            val pos = Position(o.optString("id"), o.optString("s"), o.optBoolean("ln"),
                o.optBoolean("strong"), o.optString("event"), o.optDouble("e"), o.optDouble("is"),
                o.optDouble("sl"), o.optDouble("t1"), o.optDouble("t2"), o.optDouble("q"),
                o.optDouble("iq"), o.optDouble("ra"), o.optInt("st"), o.optBoolean("ta"),
                o.optDouble("pk", o.optDouble("e")), o.optDouble("tr", o.optDouble("e")),
                o.optDouble("rz"), o.optDouble("fn"), o.optDouble("mfe"), o.optDouble("mae"),
                o.optLong("b"), o.optLong("lp", o.optLong("b")), o.optLong("nf"), o.optLong("lf"),
                o.optDouble("mp"), o.optDouble("vr"), o.optDouble("rsi"))
            if (pos.entry > 0.0 && pos.stop > 0.0 && pos.qty > 0.0 && pos.riskAbs > 0.0) restored += pos
        }
        positions = restored
        restored.forEach { CapsuleExposure.rehydrate("B1", it.symbol, true); CapsuleExposure.rehydrate("B1", it.symbol, false) }
        val restoredCandidates = ArrayList<Candidate>()
        val ca = root.optJSONArray("candidates") ?: JSONArray()
        for (i in 0 until ca.length()) {
            val o = ca.optJSONObject(i) ?: continue
            val kind = runCatching { B1PumpDumpLogic.Kind.valueOf(o.optString("kind")) }.getOrNull() ?: continue
            val d = B1PumpDumpLogic.Detection(o.optString("s"), kind, o.optLong("sb"),
                o.optDouble("price"), o.optDouble("rsi"), o.optDouble("vr"), o.optDouble("mp"),
                o.optDouble("atr"), o.optDouble("eh"), o.optDouble("el"))
            if (d.symbol.isBlank() || d.atr15 <= 0.0) continue
            restoredCandidates += Candidate(d, o.optLong("created"), o.optLong("expires"),
                o.optDouble("eh"), o.optDouble("el"), o.optLong("last5"), o.optDouble("cc"),
                o.optLong("cm"), o.optString("stage", "WAIT_5M"), o.optString("reason"))
        }
        candidates = restoredCandidates
        seenEvents = jsonLongMap(root.optJSONObject("seen"))
        cooldownUntil = jsonLongMap(root.optJSONObject("cooldown"))
        rollDay(System.currentTimeMillis())
    }

    private fun jsonLongMap(o: JSONObject?): Map<String, Long> {
        if (o == null) return emptyMap()
        val out = HashMap<String, Long>()
        o.keys().forEach { k -> out[k] = o.optLong(k, 0L) }
        return out
    }

    private fun fmt(v: Double): String {
        val a = abs(v)
        val d = when { a >= 100 -> 2; a >= 1 -> 4; a >= 0.01 -> 6; else -> 8 }
        return String.format(java.util.Locale.US, "%.${d}f", v)
    }
    private fun fmt2(v: Double): String = String.format(java.util.Locale.US, "%.2f", v)
    private fun signed(v: Double): String = (if (v >= 0) "+" else "") + fmt2(v)
}
