package com.cryptobot.app.capsule

import com.cryptobot.app.Platform
import com.cryptobot.app.bybit.BybitApi
import com.cryptobot.app.bybit.BybitEnv
import com.cryptobot.app.data.Prefs
import com.cryptobot.app.data.TrafficMeter
import com.cryptobot.app.engine.SimFillModel
import com.cryptobot.app.engine.WalletMirror
import com.cryptobot.app.scanner.ScannerTfStats
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max

/** Б2 «VWAP/EMA PULLBACK»: закрытые 1m, SIM-only, REST-only, Bybit MAINNET. */
object B2Capsule {
    const val TF_MIN = 1
    const val BAR_MS = 60_000L
    const val TICK_MS = 20_000L
    const val BARS = 130
    const val MIN_BARS = 110
    const val SCAN_OFFSET_MS = 7_000L
    const val COOLDOWN_CLOSE_MS = 30L * 60_000L
    const val JOURNAL_CAP = 400
    const val HEARTBEAT_MS = 5L * 60_000L
    const val DEPOSIT_DEF = 1000.0

    /** Транспорт v2 сохранён: старые позиции восстанавливаются, старые sweep-окна удаляются. */
    data class Position(
        val id: String, val symbol: String, val longSide: Boolean, val eventId: String,
        val boundary: Double, val reclaimBarMs: Long,
        val entry: Double, val sl: Double, val tp1: Double, val tp2: Double,
        val qty: Double, val initQty: Double, val bornMs: Long,
        val riskPct: Double, val riskAbs0: Double, val atrPct: Double,
        val stage: Int, val realizedNet: Double, val feesPaid: Double,
        val fundingNet: Double = 0.0, val mfeR: Double = 0.0, val maeR: Double = 0.0,
        val lastProgressMs: Long = bornMs, val nextFundingMs: Long = 0L,
        val lastFundingMs: Long = 0L, val volRatio: Double = 0.0,
        val legacy: Boolean = false,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile private var started = false
    @Volatile private var prefs: Prefs? = null
    private val tfSeries = KlineSeriesCache(BARS, MIN_BARS, BAR_MS)
    private val btcSeries = KlineSeriesCache(20, 7, BAR_MS)
    private val cooldownUntil = HashMap<String, Long>()
    private val blacklistUntil = HashMap<String, Long>()
    private val handledEvents = HashMap<String, String>()
    private val oiHistory = HashMap<String, MutableList<Pair<Long, Double>>>()
    private val funnel = linkedMapOf(
        "DATA" to 0, "TICKER" to 0, "MANIPULATION" to 0, "SIGNAL" to 0,
        "BOOK" to 0, "EXECUTION" to 0, "PAUSE" to 0)
    @Volatile private var nextScanAtMs = 0L
    @Volatile private var lastHeartbeatMs = 0L
    @Volatile private var dayStartEquity = 0.0
    @Volatile private var dailyHalt = false
    @Volatile private var lossStreak = 0
    @Volatile private var pauseUntil = 0L

    @Volatile var positions: List<Position> = emptyList(); private set
    @Volatile var lastPassInfo: String = "ещё не было прохода"; private set
    @Volatile var lastPassMs: Long = 0L; private set
    @Volatile var lastSignalMs: Long = 0L; private set
    @Volatile var lastEntryMs: Long = 0L; private set
    @Volatile var lastError: String = ""; private set
    @Volatile var todayNet: Double = 0.0; private set
    @Volatile var closedToday: Int = 0; private set
    @Volatile var winsToday: Int = 0; private set
    @Volatile var lastPrices: Map<String, Double> = emptyMap(); private set
    @Volatile var lastPriceTimes: Map<String, Long> = emptyMap(); private set

    fun fmtP(v: Double): String = fmt(v)
    fun maxOpen(p: Prefs): Int = p.b2cMaxOpen.coerceIn(1, B2Logic.MAX_POSITIONS)
    fun marginSetting(p: Prefs): Double = p.b2cMarginManualUsdt.coerceIn(0.0, 1_000_000_000.0)

    fun depositLimit(p: Prefs): Double {
        if (p.b2cDepositAuto) {
            val snap = WalletMirror.snap.value
            if (snap != null && snap.isFresh(System.currentTimeMillis()) && snap.equity > 0.0) return snap.equity
        }
        return p.b2cDepositManualUsdt.takeIf { it > 0.0 } ?: DEPOSIT_DEF
    }

    fun isEnabled(): Boolean = Platform.prefs().b2cEnabled

    fun ensureLoop() {
        if (Platform.serverViewerMode || started) return
        started = true
        prefs = Platform.prefs()
        restore()
        nextScanAtMs = System.currentTimeMillis() + 5_000L
        scope.launch(TrafficMeter.asElement(TrafficMeter.B2P)) {
            while (true) {
                val p = prefs
                if (p != null && p.b2cEnabled) runCatching { tick(p) }.onFailure { e ->
                    lastError = "${e.javaClass.simpleName}: ${e.message}"
                    log("ОШИБКА", "—", lastError)
                }
                delay(TICK_MS)
            }
        }
    }

    private suspend fun tick(p: Prefs) {
        val now = System.currentTimeMillis()
        rollDay(p, now)
        val api = BybitApi("", "", BybitEnv.MAINNET)
        managePositions(p, api, now)
        if (now >= nextScanAtMs) {
            runCatching { runPass(p, api, now) }.onFailure { e ->
                lastPassMs = now
                lastError = "${e.javaClass.simpleName}: ${e.message}"
                lastPassInfo = "проход ${time(now)} · ошибка: $lastError"
                log("ОШИБКА", "—", lastPassInfo)
            }
            nextScanAtMs = (now / BAR_MS + 1) * BAR_MS + SCAN_OFFSET_MS
        }
        heartbeat(now)
    }

    private fun currentEquity(p: Prefs): Double {
        val floating = positions.sumOf { pos ->
            val price = lastPrices[pos.symbol] ?: pos.entry
            (price - pos.entry) * (if (pos.longSide) 1.0 else -1.0) * pos.qty +
                pos.realizedNet + pos.fundingNet - pos.feesPaid
        }
        return (depositLimit(p) + todayNet + floating).coerceAtLeast(0.0)
    }

    private fun rollDay(p: Prefs, now: Long) {
        val dayKey = now / 86_400_000L
        if (dayStartEquity <= 0.0) dayStartEquity = currentEquity(p)
        if (p.b2cDayKey != dayKey) {
            p.b2cDayKey = dayKey
            todayNet = 0.0; closedToday = 0; winsToday = 0
            dayStartEquity = currentEquity(p)
            dailyHalt = false; lossStreak = 0
            funnel.keys.forEach { funnel[it] = 0 }
            persist(p)
        }
    }

    private fun entriesAllowed(p: Prefs, now: Long): Boolean {
        if (dayStartEquity > 0.0 && currentEquity(p) <= dayStartEquity * (1.0 - B2Logic.DAILY_LOSS_LIMIT))
            dailyHalt = true
        return !dailyHalt && now >= pauseUntil
    }

    private fun heartbeat(now: Long) {
        if (now - lastHeartbeatMs < HEARTBEAT_MS) return
        lastHeartbeatMs = now
        log("СКАН", "—", "поз ${positions.size} · закрыто $closedToday · нетто ${fmtS(todayNet)} · " +
            funnel.entries.joinToString("/") { "${it.key.take(4)} ${it.value}" } +
            " · последний сигнал ${time(lastSignalMs)} · ENTRY ${time(lastEntryMs)}" +
            (if (lastError.isNotEmpty()) " · ошибка: $lastError" else ""))
    }

    private fun bump(stage: String) { funnel[stage] = (funnel[stage] ?: 0) + 1 }

    private fun updateOiAndGetJump(symbol: String, value: Double, now: Long): Double? {
        if (value <= 0.0) return null
        val history = oiHistory.getOrPut(symbol) { mutableListOf() }
        val old = history.filter { now - it.first >= 240_000L }.lastOrNull()?.second
        history += now to value
        while (history.size > 20) history.removeAt(0)
        return if (old != null && old > 0.0) (value - old) / old else null
    }

    private suspend fun runPass(p: Prefs, api: BybitApi, now: Long) {
        lastPassMs = now
        val slots = maxOpen(p)
        if (!B2Logic.discoveryEnabled(positions.size, slots)) {
            lastPassInfo = "проход ${time(now)} · MANAGE активен · слоты ${positions.size}/$slots"
            return
        }
        if (!entriesAllowed(p, now)) {
            bump("PAUSE")
            lastPassInfo = "проход ${time(now)} · входы на паузе · " +
                (if (dailyHalt) "дневной стоп 3%" else "до ${time(pauseUntil)}")
            return
        }
        val btc = btcSeries.get(api, "BTCUSDT", TF_MIN, now)
        if (btc == null) {
            bump("DATA"); lastPassInfo = "проход ${time(now)} · нет закрытых BTC 1m"; return
        }
        if (B2Logic.btcShock(btc)) {
            pauseUntil = now + B2Logic.BTC_PAUSE_MS
            bump("PAUSE"); persist(p)
            lastPassInfo = "проход ${time(now)} · BTC-шок · пауза 10 минут"
            log("ПАУЗА", "BTCUSDT", "движение 5×1m >1,5% · входы закрыты на 10 минут")
            return
        }
        val tickers = try { api.tickers("linear") } catch (e: Exception) {
            lastError = "REST tickers: ${e.message}"
            lastPassInfo = "проход ${time(now)} · вселенная недоступна: $lastError"
            log("REST", "—", lastPassInfo); return
        }
        lastError = ""
        lastPrices = tickers.associate { it.symbol to it.lastPrice }
        val universe = tickers.filter {
            it.symbol.endsWith("USDT") && it.symbol !in CapsuleCommon.NON_CRYPTO &&
                it.turnover24h >= B2Logic.MIN_TURNOVER_24H
        }.sortedByDescending { it.turnover24h }.take(B2Logic.TOP_N)
        var scanned = 0
        var accepted = 0
        var born = 0
        for (oldTicker in universe) {
            if (!B2Logic.discoveryEnabled(positions.size, slots)) break
            if (positions.any { it.symbol == oldTicker.symbol }) continue
            if ((cooldownUntil[oldTicker.symbol] ?: 0L) > now || (blacklistUntil[oldTicker.symbol] ?: 0L) > now) continue
            scanned++
            val oiJump = updateOiAndGetJump(oldTicker.symbol, oldTicker.openInterestValue, now)
            val tickerReject = B2Logic.tickerRejection(oldTicker, oiJump)
            if (tickerReject != null) {
                bump("TICKER")
                if (tickerReject in setOf("скачок OI", "last≠mark", "last≠index")) {
                    blacklistUntil[oldTicker.symbol] = now + B2Logic.BLACKLIST_MS
                    log("ЧЁРНЫЙ СПИСОК", oldTicker.symbol, "$tickerReject · 45 минут")
                }
                continue
            }
            val candles = tfSeries.get(api, oldTicker.symbol, TF_MIN, now)
            if (candles == null) { bump("DATA"); continue }
            val detection = B2Logic.detect(oldTicker, candles)
            val signal = detection.signal
            if (signal == null) {
                bump(detection.stage)
                if (detection.stage == "MANIPULATION") {
                    blacklistUntil[oldTicker.symbol] = now + B2Logic.BLACKLIST_MS
                    log("ЧЁРНЫЙ СПИСОК", oldTicker.symbol, "${detection.reason} · 45 минут")
                }
                continue
            }
            if (handledEvents.containsKey(signal.eventId)) continue
            accepted++
            lastSignalMs = now
            markEvent(signal.eventId, "ACCEPTED")
            if (openPosition(p, api, signal, now)) born++ else bump("EXECUTION")
        }
        persist(p)
        lastPassInfo = "проход ${time(now)} · топ ${universe.size} по обороту · проверено $scanned · " +
            "сигналы $accepted · ENTRY $born · позиции ${positions.size}/$slots\n" +
            funnelText() + "\nпоследний сигнал ${time(lastSignalMs)} · последний ENTRY ${time(lastEntryMs)}" +
            (if (lastError.isNotBlank()) "\nошибка: $lastError" else "")
    }

    private fun funnelText(): String = funnel.entries.joinToString(" · ") { "${it.key}=${it.value}" }

    private suspend fun openPosition(p: Prefs, api: BybitApi, s: B2Logic.Signal, now: Long): Boolean {
        if (!CapsuleExposure.tryAcquire("B2", s.symbol, s.longSide)) {
            markEvent(s.eventId, "REJECT_EXPOSURE")
            log("ПРОПУСК", s.symbol, "монета/направление заняты другой капсулой")
            return false
        }
        var opened = false
        try {
            val t = api.tickers("linear", s.symbol).firstOrNull()
                ?: run { markEvent(s.eventId, "REJECT_NO_REST"); return false }
            B2Logic.tickerRejection(t)?.let {
                markEvent(s.eventId, "REJECT_TICKER"); log("ПРОПУСК", s.symbol, it); return false
            }
            val r = api.instrumentRules(s.symbol, requireUsdtPerpetual = true)
                ?: run { markEvent(s.eventId, "REJECT_RULES"); return false }
            val equity = currentEquity(p)
            val decision = B2Logic.prepareEntry(s, t.lastPrice, equity,
                B2Logic.Rules(r.tickSize, r.qtyStep, r.minOrderQty, r.maxMktOrderQty, r.minNotionalValue),
                marginSetting(p))
            val plan = decision.plan ?: run {
                markEvent(s.eventId, "REJECT_EXECUTION")
                log("ПРОПУСК", s.symbol, decision.reason)
                return false
            }
            val book = api.orderbookLevels(s.symbol, 50)
            B2Logic.bookRejection(s.longSide, plan.qty * plan.entry,
                book.first.map { B2Logic.BookLevel(it.price, it.qty) },
                book.second.map { B2Logic.BookLevel(it.price, it.qty) })?.let {
                bump("BOOK"); markEvent(s.eventId, "REJECT_BOOK")
                log("ПРОПУСК", s.symbol, it); return false
            }
            val id = "b2c-" + now.toString(36) + "-" + (100..999).random()
            val entryFee = plan.qty * plan.entry * B2Logic.TAKER_FEE_PCT / 100.0
            val pos = Position(id, s.symbol, s.longSide, s.eventId, 0.0, 0L,
                plan.entry, plan.sl, plan.tp, 0.0, plan.qty, plan.qty, now,
                plan.riskPct, plan.riskAbs, s.atrPct, 0, 0.0, entryFee,
                nextFundingMs = t.nextFundingTime, volRatio = s.volRatio)
            positions = positions + pos
            lastEntryMs = now
            markEvent(s.eventId, "ENTRY")
            registerSignalStat(p); registerOrderStat(p)
            log("ENTRY", s.symbol, "${if (s.longSide) "ЛОНГ" else "ШОРТ"} taker ${fmt(plan.entry)} · " +
                "SL ${fmt(plan.sl)} · TP ${fmt(plan.tp)} · Q ${fmt(plan.qty)} · " +
                "маржа ${"%.2f".format(plan.qty * plan.entry / B2Logic.LEVERAGE)} USDT · " +
                "риск ${"%.2f".format(plan.riskUsdt)} USDT · event ${s.eventId}")
            persist(p)
            opened = true
            return true
        } catch (e: Exception) {
            markEvent(s.eventId, "REJECT_REST")
            lastError = "ENTRY ${s.symbol}: ${e.message}"
            log("ОШИБКА", s.symbol, lastError)
            return false
        } finally {
            if (!opened) CapsuleExposure.release("B2", s.symbol, s.longSide)
        }
    }

    private suspend fun managePositions(p: Prefs, api: BybitApi, now: Long) {
        var dirty = false
        for (snapshot in positions.toList()) {
            var cur = positions.firstOrNull { it.id == snapshot.id } ?: continue
            val t = try { api.tickers("linear", cur.symbol).firstOrNull() } catch (e: Exception) {
                lastError = "MANAGE ${cur.symbol}: ${e.message}"; null
            } ?: continue
            val price = t.lastPrice
            if (price <= 0.0) continue
            lastPrices = lastPrices + (cur.symbol to price)
            lastPriceTimes = lastPriceTimes + (cur.symbol to now)
            val dir = if (cur.longSide) 1.0 else -1.0
            if (cur.nextFundingMs > 0L && now >= cur.nextFundingMs && cur.lastFundingMs < cur.nextFundingMs) {
                val delta = B2Logic.fundingDelta(cur.longSide, cur.qty, price, t.fundingRate)
                cur = cur.copy(fundingNet = cur.fundingNet + delta,
                    lastFundingMs = cur.nextFundingMs, nextFundingMs = 0L)
                replace(cur); dirty = true
                log("FUNDING", cur.symbol, "учтено ${fmtS(delta)} USDT")
            } else if (cur.nextFundingMs == 0L && t.nextFundingTime > now) {
                cur = cur.copy(nextFundingMs = t.nextFundingTime); replace(cur); dirty = true
            }
            val exc = B2Logic.excursion(cur.entry, cur.riskAbs0, cur.longSide, price,
                cur.mfeR, cur.maeR, cur.lastProgressMs, now)
            cur = cur.copy(mfeR = exc.mfeR, maeR = exc.maeR, lastProgressMs = exc.lastProgressMs)
            replace(cur); dirty = true
            if ((price - cur.sl) * dir <= 0.0) {
                closePosition(p, cur, "СТОП", price, now, "REST-цена пересекла SL ${fmt(cur.sl)}")
                continue
            }
            if ((price - cur.tp1) * dir >= 0.0) {
                closePosition(p, cur, "ТП", price, now, "полная цель 1,8 ATR ${fmt(cur.tp1)}")
                continue
            }
            if (B2Logic.timeStopDue(cur.bornMs, now)) {
                closePosition(p, cur, "ТАЙМ-СТОП", price, now, "15 минут в позиции")
            }
        }
        if (dirty) persist(p)
    }

    @Synchronized
    private fun closePosition(p: Prefs, pos: Position, tag: String, exit: Double,
                              now: Long, detail: String) {
        if (positions.none { it.id == pos.id }) return
        val actualExit = SimFillModel.takerFill(!pos.longSide, exit).price
        val dir = if (pos.longSide) 1.0 else -1.0
        val exitFee = pos.qty * actualExit * B2Logic.TAKER_FEE_PCT / 100.0
        val netLeg = (actualExit - pos.entry) * dir * pos.qty - exitFee
        val entryFeeQty = if (pos.legacy) pos.qty else pos.initQty
        val entryFees = entryFeeQty * pos.entry * B2Logic.TAKER_FEE_PCT / 100.0
        val net = finite(pos.realizedNet + netLeg - entryFees + pos.fundingNet)
        todayNet = finite(todayNet + net)
        closedToday++
        if (net > 0.0) { winsToday++; lossStreak = 0 } else {
            lossStreak++
            if (lossStreak >= B2Logic.MAX_CONSEC_LOSSES) {
                pauseUntil = now + B2Logic.LOSS_PAUSE_MS
                lossStreak = 0
                log("ПАУЗА", pos.symbol, "4 убыточных закрытия подряд · входы остановлены на 30 минут")
            }
        }
        CapsuleCum.recordClose(p, "B2", pos.symbol, net, now)
        CapsuleExposure.release("B2", pos.symbol, pos.longSide)
        cooldownUntil[pos.symbol] = now + COOLDOWN_CLOSE_MS
        positions = positions.filter { it.id != pos.id }
        markEvent(pos.eventId, "EXIT:$tag")
        registerCloseStat(p, net)
        log(tag, pos.symbol, "taker ${fmt(actualExit)} → нетто ${fmtS(net)} USDT · " +
            "MFE ${"%.2f".format(pos.mfeR)}R / MAE ${"%.2f".format(pos.maeR)}R · $detail")
        recordTrade(p, pos, tag, actualExit, net, exitFee, now, detail)
        persist(p)
    }

    suspend fun manualClose(p: Prefs, positionId: String): Boolean {
        val pos = positions.firstOrNull { it.id == positionId } ?: return false
        val api = BybitApi("", "", BybitEnv.MAINNET)
        val ticker = runCatching { api.tickers("linear", pos.symbol).firstOrNull() }.getOrNull() ?: return false
        return manualCloseAt(p, positionId, ticker.lastPrice, System.currentTimeMillis())
    }

    fun manualCloseAt(p: Prefs, positionId: String, price: Double, now: Long): Boolean {
        val pos = positions.firstOrNull { it.id == positionId } ?: return false
        if (price <= 0.0 || !price.isFinite()) return false
        closePosition(p, pos, "РУЧНОЕ", price, now, "свежая REST-цена, идемпотентный taker close")
        return true
    }

    private fun replace(pos: Position) { positions = positions.map { if (it.id == pos.id) pos else it } }

    fun panelExtra(): JSONObject {
        val p = prefs ?: Platform.prefs()
        val now = System.currentTimeMillis()
        val root = JSONObject()
            .put("strategy", "VWAP/EMA21 pullback · закрытые 1m · SL 1,2 ATR · TP 1,8 ATR · time-stop 15 мин")
            .put("scanText", lastPassInfo)
            .put("maxOpen", maxOpen(p))
            .put("freeSlots", (maxOpen(p) - positions.size).coerceAtLeast(0))
            .put("riskPct", 0.5)
            .put("equityManual", p.b2cDepositManualUsdt)
            .put("equityAuto", p.b2cDepositAuto)
            .put("equityCurrent", currentEquity(p))
            .put("marginPerTrade", marginSetting(p))
            .put("leverage", B2Logic.LEVERAGE)
            .put("dailyHalt", dailyHalt)
            .put("lossStreak", lossStreak)
            .put("pauseUntil", pauseUntil)
            .put("blacklistCount", blacklistUntil.values.count { it > now })
        val open = JSONArray()
        positions.forEach { pos ->
            val price = lastPrices[pos.symbol] ?: pos.entry
            val dir = if (pos.longSide) 1.0 else -1.0
            val estimatedExitFee = price * pos.qty * B2Logic.TAKER_FEE_PCT / 100.0
            val floatingNet = (price - pos.entry) * dir * pos.qty + pos.realizedNet +
                pos.fundingNet - pos.feesPaid - estimatedExitFee
            open.put(JSONObject()
                .put("id", pos.id).put("symbol", pos.symbol)
                .put("side", if (pos.longSide) "LONG" else "SHORT")
                .put("entry", pos.entry).put("price", price).put("qty", pos.qty)
                .put("notional", pos.qty * price)
                .put("margin", pos.qty * pos.entry / B2Logic.LEVERAGE)
                .put("sl", pos.sl).put("tp", pos.tp1)
                .put("net", floatingNet).put("mfeR", pos.mfeR).put("maeR", pos.maeR)
                .put("bornMs", pos.bornMs)
                .put("timeLeftSec", max(0L, (pos.bornMs + B2Logic.HOLD_MAX_MS - now) / 1000L))
                .put("priceAgeSec", max(0L, (now - (lastPriceTimes[pos.symbol] ?: pos.bornMs)) / 1000L)))
        }
        return root.put("openList", open)
    }

    fun depositModeLabel(p: Prefs): String = if (p.b2cDepositAuto) {
        val snap = WalletMirror.snap.value
        if (snap != null && snap.isFresh(System.currentTimeMillis()) && snap.equity > 0.0)
            "авто · кошелёк Bybit" else "авто · кошелёк недоступен → ручной"
    } else "ручной"

    private fun recordTrade(p: Prefs, pos: Position, reason: String, exit: Double,
                            net: Double, finalExitFee: Double, now: Long, detail: String) {
        val arr = runCatching { JSONArray(p.b2cTradeLedger) }.getOrElse { JSONArray() }
        val risk = pos.initQty * pos.riskAbs0
        val o = JSONObject()
        o.put("ts", now); o.put("id", pos.id); o.put("event", pos.eventId)
        o.put("s", pos.symbol); o.put("side", if (pos.longSide) "L" else "S"); o.put("tf", TF_MIN)
        o.put("entry", finite(pos.entry)); o.put("exit", finite(exit)); o.put("net", finite(net))
        o.put("qty", finite(pos.initQty)); o.put("margin", finite(pos.initQty * pos.entry / B2Logic.LEVERAGE))
        o.put("r", if (risk > 0.0) finite(net / risk) else 0.0)
        o.put("mfe", finite(pos.mfeR)); o.put("mae", finite(pos.maeR))
        o.put("fees", finite(pos.feesPaid + finalExitFee)); o.put("funding", finite(pos.fundingNet))
        o.put("latency", now - pos.bornMs); o.put("vol", finite(pos.volRatio))
        o.put("stage", pos.stage); o.put("reason", reason); o.put("detail", detail)
        arr.put(o)
        while (arr.length() > 2000) arr.remove(0)
        p.b2cTradeLedger = arr.toString()
    }

    fun tradeLedger(): List<String> {
        val p = prefs ?: return emptyList()
        val arr = runCatching { JSONArray(p.b2cTradeLedger) }.getOrElse { return emptyList() }
        val f = java.text.SimpleDateFormat("dd.MM HH:mm:ss", java.util.Locale.US)
        return (arr.length() - 1 downTo 0).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            "${f.format(java.util.Date(o.optLong("ts")))} | ${o.optString("s")} ${o.optString("side")} | " +
                "${o.optString("reason")} | ${fmtS(finite(o.optDouble("net")))} USDT | " +
                "${fmt(finite(o.optDouble("r")))}R | MFE ${fmt(finite(o.optDouble("mfe")))} / " +
                "MAE ${fmt(finite(o.optDouble("mae")))} | fees ${fmt(finite(o.optDouble("fees")))} / " +
                "funding ${fmtS(finite(o.optDouble("funding")))}"
        }
    }

    private fun registerSignalStat(p: Prefs) {
        val stats = ScannerTfStats.fromJson(p.scannerTfStatsJson)
        p.scannerTfStatsJson = ScannerTfStats.toJson(ScannerTfStats.registerSignals(stats, "B2", TF_MIN, 1))
    }

    private fun registerOrderStat(p: Prefs) {
        val stats = ScannerTfStats.fromJson(p.scannerTfStatsJson)
        p.scannerTfStatsJson = ScannerTfStats.toJson(ScannerTfStats.registerOrderOpened(stats, "B2", TF_MIN))
    }

    private fun registerCloseStat(p: Prefs, net: Double) {
        val stats = ScannerTfStats.fromJson(p.scannerTfStatsJson)
        p.scannerTfStatsJson = ScannerTfStats.toJson(ScannerTfStats.registerClose(stats, "B2", TF_MIN, finite(net)))
    }

    private fun log(kind: String, symbol: String, text: String) {
        val p = prefs ?: return
        val arr = runCatching { JSONArray(p.b2cJournal) }.getOrElse { JSONArray() }
        arr.put(JSONObject().put("ts", System.currentTimeMillis()).put("k", kind).put("s", symbol).put("t", text))
        while (arr.length() > JOURNAL_CAP) arr.remove(0)
        p.b2cJournal = arr.toString()
    }

    fun journal(): List<String> {
        val p = prefs ?: return emptyList()
        val arr = runCatching { JSONArray(p.b2cJournal) }.getOrElse { return emptyList() }
        val f = java.text.SimpleDateFormat("dd.MM HH:mm:ss", java.util.Locale.US)
        return (arr.length() - 1 downTo 0).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            "${f.format(java.util.Date(o.optLong("ts")))} | ${o.optString("k")} | ${o.optString("s")} | ${o.optString("t")}"
        }
    }

    private fun markEvent(id: String, state: String) {
        if (id.isNotBlank()) handledEvents[id] = state
    }

    @Synchronized
    private fun persist(p: Prefs) {
        val arr = JSONArray()
        for (x in positions) {
            val o = JSONObject()
            o.put("id", x.id); o.put("s", x.symbol); o.put("l", x.longSide); o.put("event", x.eventId)
            o.put("lvl", finite(x.boundary)); o.put("rb", x.reclaimBarMs)
            o.put("e", finite(x.entry)); o.put("sl", finite(x.sl)); o.put("t1", finite(x.tp1)); o.put("t2", finite(x.tp2))
            o.put("q", finite(x.qty)); o.put("q0", finite(x.initQty)); o.put("b", x.bornMs)
            o.put("rp", finite(x.riskPct)); o.put("ra", finite(x.riskAbs0)); o.put("ap", finite(x.atrPct))
            o.put("st", x.stage); o.put("rn", finite(x.realizedNet)); o.put("fees", finite(x.feesPaid))
            o.put("fund", finite(x.fundingNet)); o.put("mfe", finite(x.mfeR)); o.put("mae", finite(x.maeR))
            o.put("prog", x.lastProgressMs); o.put("nf", x.nextFundingMs); o.put("lf", x.lastFundingMs)
            o.put("vol", finite(x.volRatio)); o.put("legacy", x.legacy)
            arr.put(o)
        }
        p.b2cPositions = JSONObject().put("v", 2).put("strategy", "VWAP_EMA_PULLBACK").put("positions", arr).toString()
        p.b2cPending = "[]" // старые sweep/reclaim-окна не воскресают после смены алгоритма
        val events = JSONArray()
        handledEvents.entries.sortedBy { it.key }.takeLast(2000).forEach { (id, state) ->
            events.put(JSONObject().put("id", id).put("state", state))
        }
        p.b2cEvents = JSONObject().put("v", 1).put("items", events).toString()
        val cds = JSONArray()
        val bl = JSONArray()
        val now = System.currentTimeMillis()
        cooldownUntil.entries.filter { it.value > now }.forEach { (s, until) ->
            cds.put(JSONObject().put("s", s).put("u", until))
        }
        blacklistUntil.entries.filter { it.value > now }.forEach { (s, until) ->
            bl.put(JSONObject().put("s", s).put("u", until))
        }
        p.b2cCooldowns = JSONObject().put("v", 1).put("items", cds).toString()
        p.b2cRiskState = JSONObject().put("v", 1)
            .put("dayStartEquity", finite(dayStartEquity)).put("dailyHalt", dailyHalt)
            .put("lossStreak", lossStreak).put("pauseUntil", pauseUntil)
            .put("blacklist", bl).toString()
        p.b2cTodayNet = finite(todayNet); p.b2cClosedToday = closedToday; p.b2cWinsToday = winsToday
    }

    private fun restore() {
        val p = prefs ?: return
        val root = runCatching { JSONObject(p.b2cPositions) }.getOrNull()
        val arr = root?.optJSONArray("positions")
            ?: runCatching { JSONArray(p.b2cPositions) }.getOrElse { JSONArray() }
        val restored = ArrayList<Position>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val entry = finite(o.optDouble("e")); val sl = finite(o.optDouble("sl"))
            val qty = finite(o.optDouble("q")); val born = o.optLong("b")
            val id = o.optString("id"); val symbol = o.optString("s")
            if (id.isBlank() || symbol.isBlank() || entry <= 0.0 || sl <= 0.0 || qty <= 0.0 || born <= 0L) continue
            val legacy = root == null || o.optBoolean("legacy", false)
            restored += Position(id, symbol, o.optBoolean("l", true),
                o.optString("event", id), o.optDouble("lvl"), o.optLong("rb"),
                entry, sl, o.optDouble("t1"), o.optDouble("t2"), qty,
                o.optDouble("q0", qty), born, o.optDouble("rp"),
                o.optDouble("ra", abs(entry - sl)), o.optDouble("ap"), o.optInt("st"),
                finite(o.optDouble("rn")), finite(o.optDouble("fees",
                    o.optDouble("q0", qty) * entry * B2Logic.TAKER_FEE_PCT / 100.0)),
                finite(o.optDouble("fund")), finite(o.optDouble("mfe")), finite(o.optDouble("mae")),
                o.optLong("prog", born), o.optLong("nf"), o.optLong("lf"),
                finite(o.optDouble("vol")), legacy)
        }
        positions = restored
        todayNet = finite(p.b2cTodayNet); closedToday = p.b2cClosedToday; winsToday = p.b2cWinsToday
        restored.forEach { CapsuleExposure.rehydrate("B2", it.symbol, it.longSide) }
        val ev = runCatching { JSONObject(p.b2cEvents).optJSONArray("items") }.getOrNull() ?: JSONArray()
        handledEvents.clear()
        for (i in 0 until ev.length()) ev.optJSONObject(i)?.let {
            if (it.optString("id").isNotBlank()) handledEvents[it.optString("id")] = it.optString("state")
        }
        val now = System.currentTimeMillis()
        val cd = runCatching { JSONObject(p.b2cCooldowns).optJSONArray("items") }.getOrNull() ?: JSONArray()
        cooldownUntil.clear()
        for (i in 0 until cd.length()) cd.optJSONObject(i)?.let {
            if (it.optLong("u") > now && it.optString("s").isNotBlank()) cooldownUntil[it.optString("s")] = it.optLong("u")
        }
        val risk = runCatching { JSONObject(p.b2cRiskState) }.getOrNull()
        dayStartEquity = finite(risk?.optDouble("dayStartEquity") ?: 0.0)
        dailyHalt = risk?.optBoolean("dailyHalt", false) ?: false
        lossStreak = (risk?.optInt("lossStreak", 0) ?: 0).coerceIn(0, B2Logic.MAX_CONSEC_LOSSES - 1)
        pauseUntil = risk?.optLong("pauseUntil", 0L) ?: 0L
        blacklistUntil.clear()
        risk?.optJSONArray("blacklist")?.let { items ->
            for (i in 0 until items.length()) items.optJSONObject(i)?.let {
                if (it.optLong("u") > now && it.optString("s").isNotBlank()) blacklistUntil[it.optString("s")] = it.optLong("u")
            }
        }
        p.b2cPending = "[]"
    }

    private fun finite(v: Double): Double = if (v.isFinite()) v else 0.0
    private fun fmt(v: Double): String {
        val a = abs(v)
        val d = when { a >= 100 -> 2; a >= 1 -> 4; a >= 0.01 -> 6; else -> 8 }
        return "%.${d}f".format(v)
    }
    private fun fmtS(v: Double): String = (if (v >= 0.0) "+" else "") + "%.2f".format(v)
    private fun time(ms: Long): String = if (ms <= 0L) "—" else
        java.text.SimpleDateFormat("dd.MM HH:mm:ss", java.util.Locale.US).format(java.util.Date(ms))
}
