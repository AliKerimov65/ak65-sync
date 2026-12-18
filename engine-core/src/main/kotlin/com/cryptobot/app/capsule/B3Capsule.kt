package com.cryptobot.app.capsule

import com.cryptobot.app.Platform
import com.cryptobot.app.bybit.BybitApi
import com.cryptobot.app.bybit.BybitEnv
import com.cryptobot.app.data.Prefs
import com.cryptobot.app.data.Ticker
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

/** Б3 AEGIS: sweep/pullback, REST-only SIM, Bybit MAINNET. */
object B3Capsule {
    const val TICK_MS = 20_000L
    const val SCAN_MS = 20_000L
    const val JOURNAL_CAP = 400
    const val HEARTBEAT_MS = 5L * 60_000L
    const val DEPOSIT_DEF = 10_000.0
    const val TOP_N = 100

    enum class Setup { R1, R2, R3, SWEEP, PULLBACK }

    /** Транспорт прежнего Б3 сохранён для restore; новый алгоритм использует один полный TP. */
    data class Position(
        val id: String, val symbol: String, val longSide: Boolean,
        val setup: Setup = Setup.PULLBACK, val eventId: String = id, val levelPrice: Double = 0.0,
        val entry: Double, val sl: Double, val initQty: Double, val qty: Double,
        val tp1: Double, val tp2: Double = 0.0,
        val bornMs: Long, val riskUsdt: Double,
        val riskPct0: Double = abs(entry - sl) / entry * 100.0,
        val atrTf: Double = 0.0, val tfMin: Int = 1,
        val timeStopDurMs: Long = 8L * 60_000L,
        val stage: Int = 0, val beMoved: Boolean = false,
        val trailArmed: Boolean = false, val peak: Double = entry,
        val realizedNet: Double = 0.0, val mfeR: Double = 0.0, val maeR: Double = 0.0,
        val lastProgressMs: Long = bornMs, val fundingNet: Double = 0.0,
        val nextFundingMs: Long = 0L, val lastFundingMs: Long = 0L,
        val feesPaid: Double = initQty * entry * B3Logic.TAKER_FEE,
        val volRatio: Double = 0.0, val wickPct: Double = 0.0, val depthPct: Double = 0.0,
        val tfInvalid: Boolean = false, val leverage: Double = 0.0,
        val score: Int = 0, val legacy: Boolean = false,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile private var started = false
    @Volatile private var prefs: Prefs? = null
    private val m1Series = KlineSeriesCache(120, 30, 60_000L)
    private val m5Series = KlineSeriesCache(80, 20, 60_000L)
    private val handledEvents = LinkedHashSet<String>()
    private val cooldownUntil = HashMap<String, Long>()
    private val funnel = linkedMapOf("DATA" to 0, "NO_SETUP" to 0, "BLOCK" to 0,
        "WAIT" to 0, "SIGNAL" to 0, "ENTRY" to 0, "EXECUTION" to 0)
    @Volatile private var nextScanAtMs = 0L
    @Volatile private var lastHeartbeatMs = 0L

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
    private var lastQuotes: Map<String, Pair<Double, Double>> = emptyMap()
    private var lastPriceTimes: Map<String, Long> = emptyMap()

    fun fmtP(v: Double): String = fmt(v)
    fun maxOpen(p: Prefs): Int = p.b3cMaxOpen.coerceIn(1, B3Logic.MAX_OPEN_DEFAULT)
    fun depositLimit(p: Prefs): Double {
        if (p.b3cDepositAuto) {
            val snap = WalletMirror.snap.value
            if (snap != null && snap.isFresh(System.currentTimeMillis()) && snap.equity > 0.0) return snap.equity
        }
        return p.b3cDepositManualUsdt.takeIf { it > 0.0 } ?: DEPOSIT_DEF
    }
    fun depositModeLabel(p: Prefs): String = if (p.b3cDepositAuto) {
        val snap = WalletMirror.snap.value
        if (snap != null && snap.isFresh(System.currentTimeMillis()) && snap.equity > 0.0)
            "авто · кошелёк Bybit" else "авто · кошелёк недоступен → ручной"
    } else "ручной"

    fun setupStatsLines(p: Prefs): List<String> {
        val root = runCatching { JSONObject(p.b3cSetupStats) }.getOrElse { return emptyList() }
        return listOf(Setup.SWEEP, Setup.PULLBACK).map { s ->
            val a = root.optJSONArray(s.name)
            if (a == null || a.optInt(0) == 0) "${s.name}: сделок нет" else {
                val cl = a.optInt(0); val w = a.optInt(1); val net = finite(a.optDouble(2))
                "${s.name}: $cl сд. · WR ${w * 100 / cl}% · нетто ${fmtS(net)} USDT"
            }
        }
    }

    fun isEnabled(): Boolean = Platform.prefs().b3cEnabled

    fun ensureLoop() {
        if (Platform.serverViewerMode || started) return
        started = true
        prefs = Platform.prefs()
        restore()
        nextScanAtMs = System.currentTimeMillis() + 5_000L
        scope.launch(TrafficMeter.asElement(TrafficMeter.B3C)) {
            while (true) {
                val p = prefs
                if (p != null && p.b3cEnabled) runCatching { tick(p) }.onFailure { e ->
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
                lastPassMs = now; lastError = "${e.javaClass.simpleName}: ${e.message}"
                lastPassInfo = "проход ${time(now)} · ошибка: $lastError"
                log("ОШИБКА", "—", lastPassInfo)
            }
            nextScanAtMs = now + SCAN_MS
        }
        heartbeat(now)
    }

    private fun currentEquity(p: Prefs): Double {
        val floating = positions.sumOf { pos ->
            val q = lastQuotes[pos.symbol]
            val price = q?.let { if (pos.longSide) it.first.takeIf { p0 -> p0 > 0 } else it.second.takeIf { p0 -> p0 > 0 } }
                ?: lastPrices[pos.symbol] ?: pos.entry
            (price - pos.entry) * (if (pos.longSide) 1.0 else -1.0) * pos.qty +
                pos.realizedNet + pos.fundingNet - pos.feesPaid
        }
        return (depositLimit(p) + todayNet + floating).coerceAtLeast(0.0)
    }

    private fun dailyLossLimit(p: Prefs): Double = -depositLimit(p) * p.b3cDailyLossPct
    private fun dailyHalt(p: Prefs): Boolean = todayNet <= dailyLossLimit(p)

    private fun rollDay(p: Prefs, now: Long) {
        val dayKey = now / 86_400_000L
        if (p.b3cDayKey != dayKey) {
            p.b3cDayKey = dayKey
            todayNet = 0.0; closedToday = 0; winsToday = 0
            p.b3cSetupStats = "{}"
            funnel.keys.forEach { funnel[it] = 0 }
            persist(p)
        }
    }

    private fun heartbeat(now: Long) {
        if (now - lastHeartbeatMs < HEARTBEAT_MS) return
        lastHeartbeatMs = now
        log("СКАН", "—", "поз ${positions.size}/${maxOpen(prefs ?: return)} · закрыто $closedToday · " +
            "нетто ${fmtS(todayNet)} · ${funnel.entries.joinToString("/") { "${it.key.take(4)} ${it.value}" }}" +
            (if (lastError.isNotBlank()) " · ошибка: $lastError" else ""))
    }

    private fun fastRow(t: Ticker, rules: B3Logic.Rules, now: Long, intervalH: Int = 8): B3Logic.FastRow {
        val mid = if (t.bid1Price > 0 && t.ask1Price >= t.bid1Price) (t.bid1Price + t.ask1Price) / 2 else t.lastPrice
        val spread = if (mid > 0 && t.ask1Price >= t.bid1Price) (t.ask1Price - t.bid1Price) / mid * 10_000 else 99.0
        val markDev = if (t.markPrice > 0) abs(t.lastPrice - t.markPrice) / t.markPrice * 10_000 else 0.0
        val range = if (t.highPrice24h > t.lowPrice24h)
            ((t.lastPrice - t.lowPrice24h) / (t.highPrice24h - t.lowPrice24h)).coerceIn(0.0, 1.0) else 0.5
        val bookImb = if (t.ask1Size > 0) t.bid1Size / t.ask1Size else 99.0
        val next = if (t.nextFundingTime > now) t.nextFundingTime else B3Logic.nextFundingTs(now, intervalH)
        return B3Logic.FastRow(t.symbol, t.lastPrice, t.bid1Price.takeIf { it > 0 } ?: t.lastPrice,
            t.ask1Price.takeIf { it > 0 } ?: t.lastPrice, t.price24hPcnt, t.turnover24h,
            t.fundingRate, next, spread, markDev, range, bookImb, B3Logic.TAKER_FEE, rules)
    }

    private fun suitabilityAt(row: B3Logic.FastRow, now: Long): Double {
        val thin = if (row.turnover < 8_000_000) 22.0 else if (row.turnover < 20_000_000) 8.0 else 0.0
        return B3Logic.scoreFast(row.spreadBps, row.markDevBps, row.funding, row.rangePos,
            row.change24h, row.bookImb, row.nextFundingTs, now).risk + row.spreadBps * 1.5 + thin
    }

    private suspend fun runPass(p: Prefs, api: BybitApi, now: Long) {
        lastPassMs = now
        val slots = maxOpen(p)
        if (positions.size >= slots) {
            lastPassInfo = "проход ${time(now)} · MANAGE · слоты ${positions.size}/$slots"; return
        }
        if (dailyHalt(p)) {
            lastPassInfo = "проход ${time(now)} · дневной стоп ${fmt(dailyLossLimit(p))} USDT"; return
        }
        val tickers = try { api.tickers("linear") } catch (e: Exception) {
            lastError = "REST tickers: ${e.message}"; lastPassInfo = "проход ${time(now)} · $lastError"; return
        }
        lastError = ""
        lastPrices = tickers.associate { it.symbol to it.lastPrice }
        lastQuotes = tickers.associate { it.symbol to (it.bid1Price to it.ask1Price) }
        val emptyRules = B3Logic.Rules(0.0, 0.0, 0.0, Double.MAX_VALUE, 0.0)
        val universe = tickers.filter {
            it.symbol.endsWith("USDT") && it.symbol !in CapsuleCommon.NON_CRYPTO && it.turnover24h > 0.0
        }.sortedByDescending { it.turnover24h }.take(TOP_N)
            .map { fastRow(it, emptyRules, now) }.sortedBy { suitabilityAt(it, now) }
        var scanned = 0; var potential = 0; var born = 0
        for (row in universe) {
            if (positions.size >= slots) break
            if (positions.any { it.symbol == row.symbol } || (cooldownUntil[row.symbol] ?: 0L) > now) continue
            scanned++
            val m1 = m1Series.get(api, row.symbol, 1, now)
            val m5 = m5Series.get(api, row.symbol, 5, now)
            if (m1 == null || m5 == null) { bump("DATA"); continue }
            if (!B3Logic.hasPotential(m1, m5, now)) { bump("NO_SETUP"); continue }
            potential++
            val rulesRaw = api.instrumentRules(row.symbol, requireUsdtPerpetual = true)
            if (rulesRaw == null) { bump("DATA"); continue }
            val rules = B3Logic.Rules(rulesRaw.tickSize, rulesRaw.qtyStep, rulesRaw.minOrderQty,
                rulesRaw.maxMktOrderQty, rulesRaw.minNotionalValue)
            val freshRow = fastRow(tickers.first { it.symbol == row.symbol }, rules, now,
                (rulesRaw.fundingIntervalMinutes / 60).coerceAtLeast(1))
            val book = api.orderbookLevels(row.symbol, 50)
            val trades = api.recentTrades(row.symbol, 60)
            val oi = api.openInterestPoints(row.symbol, "5min", 24)
            val pack = B3Logic.SymbolPack(freshRow, m1, m5,
                book.first.map { B3Logic.BookLevel(it.price, it.qty) },
                book.second.map { B3Logic.BookLevel(it.price, it.qty) },
                trades.map { B3Logic.TapeTrade(it.timeMs, it.price, it.qty, it.buy) },
                oi.map { B3Logic.OiPoint(it.timeMs, it.openInterest) })
            val account = B3Logic.AccountContext(currentEquity(p), p.b3cRiskPct, p.b3cMaxLeverage,
                todayNet, dailyLossLimit(p), cooldownUntil[row.symbol] ?: 0L,
                positions.map { it.symbol }, positions.size, slots)
            val signal = B3Logic.evaluateScalp(pack, account, now)
            if (signal.action == B3Logic.Action.BLOCK) { bump("BLOCK"); continue }
            if (signal.action == B3Logic.Action.WAIT) { bump("WAIT"); continue }
            bump("SIGNAL"); lastSignalMs = now
            registerSignalStat(p)
            val event = eventId(signal, row.symbol)
            if (event in handledEvents) continue
            handledEvents += event
            if (openPosition(p, api, pack, signal, now)) born++ else bump("EXECUTION")
        }
        persist(p)
        lastPassInfo = "проход ${time(now)} · топ ${universe.size} · проверено $scanned · потенциал $potential · " +
            "ENTRY $born · позиции ${positions.size}/$slots\n" +
            funnel.entries.joinToString(" · ") { "${it.key}=${it.value}" } +
            "\nпоследний сигнал ${time(lastSignalMs)} · ENTRY ${time(lastEntryMs)}" +
            (if (lastError.isNotBlank()) "\nошибка: $lastError" else "")
    }

    private fun eventId(s: B3Logic.Signal, symbol: String): String =
        "$symbol|${s.setup?.name}|${s.action.name}|${s.candleAt}"
    private fun bump(stage: String) { funnel[stage] = (funnel[stage] ?: 0) + 1 }


    private suspend fun openPosition(p: Prefs, api: BybitApi, pack: B3Logic.SymbolPack,
                                     initial: B3Logic.Signal, now: Long): Boolean {
        val side = if (initial.action == B3Logic.Action.LONG) B3Logic.Side.LONG else B3Logic.Side.SHORT
        val longSide = side == B3Logic.Side.LONG
        val symbol = pack.quote.symbol
        if (!CapsuleExposure.tryAcquire("B3", symbol, longSide)) {
            log("ПРОПУСК", symbol, "монета/направление заняты другой капсулой"); return false
        }
        var opened = false
        try {
            val exchangeMaxLev = api.maxLeverage(symbol)
            if (exchangeMaxLev == null || p.b3cMaxLeverage > exchangeMaxLev.toDouble()) {
                log("ПРОПУСК", symbol, "плечо ${fmt(p.b3cMaxLeverage)}× превышает лимит Bybit ${exchangeMaxLev ?: "неизвестен"}")
                return false
            }
            val t = api.tickers("linear", symbol).firstOrNull() ?: return false
            val freshRow = fastRow(t, pack.quote.rules, now,
                ((t.nextFundingTime.takeIf { it > 0 }?.let { 8 }) ?: 8))
            val book = api.orderbookLevels(symbol, 50)
            val freshPack = pack.copy(quote = freshRow,
                bids = book.first.map { B3Logic.BookLevel(it.price, it.qty) },
                asks = book.second.map { B3Logic.BookLevel(it.price, it.qty) })
            val account = B3Logic.AccountContext(currentEquity(p), p.b3cRiskPct, p.b3cMaxLeverage,
                todayNet, dailyLossLimit(p), cooldownUntil[symbol] ?: 0L,
                positions.map { it.symbol }, positions.size, maxOpen(p))
            val s = B3Logic.evaluateScalp(freshPack, account, now)
            if (s.action != initial.action || s.setup != initial.setup || s.candleAt != initial.candleAt) {
                log("ПРОПУСК", symbol, "сигнал изменился при повторной проверке перед ENTRY"); return false
            }
            val id = "b3a-" + now.toString(36) + "-" + (100..999).random()
            val pos = Position(id, symbol, longSide,
                if (s.setup == B3Logic.Setup.SWEEP) Setup.SWEEP else Setup.PULLBACK,
                "$symbol|${s.setup?.name}|${s.action.name}|${s.candleAt}", 0.0,
                s.entry, s.stop, s.qty, s.qty, s.takeProfit, 0.0, now, s.riskUsd,
                abs(s.entry - s.stop) / s.entry * 100.0, s.diag.atrBps / 10_000.0 * s.entry, 1,
                s.timeStopMin * 60_000L, feesPaid = s.qty * s.entry * pack.quote.takerFee,
                leverage = s.leverage, score = s.score)
            positions = positions + pos
            lastEntryMs = now
            lastQuotes = lastQuotes + (symbol to (t.bid1Price to t.ask1Price))
            lastPrices = lastPrices + (symbol to t.lastPrice)
            lastPriceTimes = lastPriceTimes + (symbol to now)
            registerOrderStat(p)
            log("ENTRY", symbol, "${if (longSide) "ЛОНГ" else "ШОРТ"} ${s.setup} · ${fmt(s.entry)} · " +
                "SL ${fmt(s.stop)} · TP ${fmt(s.takeProfit)} · Q ${fmt(s.qty)} · " +
                "плечо ${"%.2f".format(s.leverage)}× · риск ${"%.2f".format(s.riskUsd)} USDT · " +
                "netR ${"%.2f".format(s.netR)} · time-stop ${s.timeStopMin} мин")
            persist(p)
            opened = true
            return true
        } catch (e: Exception) {
            lastError = "ENTRY $symbol: ${e.message}"; log("ОШИБКА", symbol, lastError); return false
        } finally {
            if (!opened) CapsuleExposure.release("B3", symbol, longSide)
        }
    }

    private suspend fun managePositions(p: Prefs, api: BybitApi, now: Long) {
        var dirty = false
        for (snapshot in positions.toList()) {
            var cur = positions.firstOrNull { it.id == snapshot.id } ?: continue
            val t = try { api.tickers("linear", cur.symbol).firstOrNull() } catch (e: Exception) {
                lastError = "MANAGE ${cur.symbol}: ${e.message}"; null
            } ?: continue
            val rawExit = if (cur.longSide) t.bid1Price.takeIf { it > 0 } ?: t.lastPrice
            else t.ask1Price.takeIf { it > 0 } ?: t.lastPrice
            if (rawExit <= 0.0) continue
            lastPrices = lastPrices + (cur.symbol to t.lastPrice)
            lastQuotes = lastQuotes + (cur.symbol to (t.bid1Price to t.ask1Price))
            lastPriceTimes = lastPriceTimes + (cur.symbol to now)
            if (cur.nextFundingMs > 0L && now >= cur.nextFundingMs && cur.lastFundingMs < cur.nextFundingMs) {
                val delta = B3Logic.fundingDelta(cur.longSide, cur.qty,
                    t.markPrice.takeIf { it > 0 } ?: t.lastPrice, t.fundingRate)
                cur = cur.copy(fundingNet = cur.fundingNet + delta,
                    lastFundingMs = cur.nextFundingMs, nextFundingMs = 0L)
                replace(cur); dirty = true
                log("FUNDING", cur.symbol, "учтено ${fmtS(delta)} USDT")
            } else if (cur.nextFundingMs == 0L && t.nextFundingTime > now) {
                cur = cur.copy(nextFundingMs = t.nextFundingTime); replace(cur); dirty = true
            }
            val exc = B3Logic.excursion(cur.entry, abs(cur.entry - cur.sl), cur.longSide, rawExit,
                cur.mfeR, cur.maeR, cur.lastProgressMs, now)
            cur = cur.copy(mfeR = exc.mfeR, maeR = exc.maeR, lastProgressMs = exc.lastProgressMs)
            replace(cur); dirty = true
            if ((rawExit - cur.sl) * (if (cur.longSide) 1.0 else -1.0) <= 0.0) {
                closePosition(p, cur, "СТОП", rawExit, now, "bid/ask пересёк SL ${fmt(cur.sl)}"); continue
            }
            if ((rawExit - cur.tp1) * (if (cur.longSide) 1.0 else -1.0) >= 0.0) {
                closePosition(p, cur, "ТП", rawExit, now, "полная цель 1,4R ${fmt(cur.tp1)}"); continue
            }
            if (now - cur.bornMs >= cur.timeStopDurMs)
                closePosition(p, cur, "ТАЙМ-СТОП", rawExit, now, "${cur.timeStopDurMs / 60_000L} минут в позиции")
        }
        if (dirty) persist(p)
    }

    @Synchronized
    private fun closePosition(p: Prefs, pos: Position, tag: String, rawExit: Double,
                              now: Long, detail: String) {
        if (positions.none { it.id == pos.id }) return
        val actualExit = SimFillModel.takerFill(!pos.longSide, rawExit).price
        val dir = if (pos.longSide) 1.0 else -1.0
        val exitFee = pos.qty * actualExit * B3Logic.TAKER_FEE
        val gross = (actualExit - pos.entry) * dir * pos.qty
        val entryFeeQty = if (pos.legacy) pos.qty else pos.initQty
        val entryFees = entryFeeQty * pos.entry * B3Logic.TAKER_FEE
        val net = finite(pos.realizedNet + gross - exitFee - entryFees + pos.fundingNet)
        todayNet = finite(todayNet + net); closedToday++
        if (net > 0.0) winsToday++
        if (tag == "СТОП") cooldownUntil[pos.symbol] = now + B3Logic.STOP_COOLDOWN_MS
        CapsuleCum.recordClose(p, "B3", pos.symbol, net, now)
        CapsuleExposure.release("B3", pos.symbol, pos.longSide)
        positions = positions.filter { it.id != pos.id }
        registerCloseStat(p, net)
        registerSetupStat(p, pos.setup, net)
        log(tag, pos.symbol, "taker ${fmt(actualExit)} → нетто ${fmtS(net)} USDT · " +
            "MFE ${"%.2f".format(pos.mfeR)}R / MAE ${"%.2f".format(pos.maeR)}R · $detail")
        recordTrade(p, pos, tag, actualExit, net, exitFee, now, detail)
        persist(p)
    }

    suspend fun manualClose(p: Prefs, positionId: String): Boolean {
        val pos = positions.firstOrNull { it.id == positionId } ?: return false
        val api = BybitApi("", "", BybitEnv.MAINNET)
        val t = runCatching { api.tickers("linear", pos.symbol).firstOrNull() }.getOrNull() ?: return false
        val rawExit = if (pos.longSide) t.bid1Price.takeIf { it > 0 } ?: t.lastPrice
        else t.ask1Price.takeIf { it > 0 } ?: t.lastPrice
        return manualCloseAt(p, positionId, rawExit, System.currentTimeMillis())
    }

    fun manualCloseAt(p: Prefs, positionId: String, price: Double, now: Long): Boolean {
        val pos = positions.firstOrNull { it.id == positionId } ?: return false
        if (price <= 0.0 || !price.isFinite()) return false
        closePosition(p, pos, "РУЧНОЕ", price, now, "свежая REST bid/ask, идемпотентный taker close")
        return true
    }

    private fun replace(pos: Position) { positions = positions.map { if (it.id == pos.id) pos else it } }

    fun panelExtra(): JSONObject {
        val p = prefs ?: Platform.prefs()
        val now = System.currentTimeMillis()
        val root = JSONObject()
            .put("strategy", "AEGIS · sweep + EMA pullback · закрытые 1m/5m · TP 1,4R · time-stop 8–10 мин")
            .put("scanText", lastPassInfo).put("maxOpen", maxOpen(p))
            .put("freeSlots", (maxOpen(p) - positions.size).coerceAtLeast(0))
            .put("equityManual", p.b3cDepositManualUsdt).put("equityAuto", p.b3cDepositAuto)
            .put("equityCurrent", currentEquity(p)).put("riskPct", p.b3cRiskPct * 100.0)
            .put("maxLeverage", p.b3cMaxLeverage).put("leverage", p.b3cMaxLeverage)
            .put("dailyLossPct", p.b3cDailyLossPct * 100.0).put("dailyLossLimit", dailyLossLimit(p))
            .put("dailyHalt", dailyHalt(p)).put("cooldownCount", cooldownUntil.values.count { it > now })
        val open = JSONArray()
        positions.forEach { pos ->
            val q = lastQuotes[pos.symbol]
            val price = q?.let { if (pos.longSide) it.first.takeIf { p0 -> p0 > 0 } else it.second.takeIf { p0 -> p0 > 0 } }
                ?: lastPrices[pos.symbol] ?: pos.entry
            val dir = if (pos.longSide) 1.0 else -1.0
            val estimatedExitFee = price * pos.qty * B3Logic.TAKER_FEE
            val floatingNet = (price - pos.entry) * dir * pos.qty + pos.realizedNet +
                pos.fundingNet - pos.feesPaid - estimatedExitFee
            open.put(JSONObject().put("id", pos.id).put("symbol", pos.symbol)
                .put("side", if (pos.longSide) "LONG" else "SHORT").put("setup", pos.setup.name)
                .put("entry", pos.entry).put("price", price).put("qty", pos.qty)
                .put("notional", pos.qty * price)
                .put("margin", if (pos.leverage > 0) pos.qty * pos.entry / pos.leverage
                else pos.qty * pos.entry / p.b3cMaxLeverage)
                .put("leverage", pos.leverage).put("sl", pos.sl).put("tp", pos.tp1)
                .put("net", floatingNet).put("mfeR", pos.mfeR).put("maeR", pos.maeR)
                .put("score", pos.score).put("bornMs", pos.bornMs)
                .put("timeLeftSec", max(0L, (pos.bornMs + pos.timeStopDurMs - now) / 1000L))
                .put("priceAgeSec", max(0L, (now - (lastPriceTimes[pos.symbol] ?: pos.bornMs)) / 1000L)))
        }
        return root.put("openList", open)
    }


    private fun recordTrade(p: Prefs, pos: Position, reason: String, exit: Double,
                            net: Double, finalExitFee: Double, now: Long, detail: String) {
        val arr = runCatching { JSONArray(p.b3cTradeLedger) }.getOrElse { JSONArray() }
        val risk = pos.initQty * abs(pos.entry - pos.sl)
        arr.put(JSONObject().put("ts", now).put("id", pos.id).put("event", pos.eventId)
            .put("s", pos.symbol).put("side", if (pos.longSide) "L" else "S")
            .put("setup", pos.setup.name).put("tf", 1)
            .put("entry", finite(pos.entry)).put("exit", finite(exit)).put("net", finite(net))
            .put("qty", finite(pos.initQty)).put("leverage", finite(pos.leverage))
            .put("r", if (risk > 0) finite(net / risk) else 0.0)
            .put("mfe", finite(pos.mfeR)).put("mae", finite(pos.maeR))
            .put("fees", finite(pos.feesPaid + finalExitFee)).put("funding", finite(pos.fundingNet))
            .put("latency", now - pos.bornMs).put("score", pos.score)
            .put("reason", reason).put("detail", detail))
        while (arr.length() > 2000) arr.remove(0)
        p.b3cTradeLedger = arr.toString()
    }

    fun tradeLedger(): List<String> {
        val p = prefs ?: return emptyList()
        val arr = runCatching { JSONArray(p.b3cTradeLedger) }.getOrElse { return emptyList() }
        val f = java.text.SimpleDateFormat("dd.MM HH:mm:ss", java.util.Locale.US)
        return (arr.length() - 1 downTo 0).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            "${f.format(java.util.Date(o.optLong("ts")))} | ${o.optString("s")} ${o.optString("side")} | " +
                "${o.optString("setup")} · ${o.optString("reason")} | ${fmtS(finite(o.optDouble("net")))} USDT | " +
                "${fmt(finite(o.optDouble("r")))}R | MFE ${fmt(finite(o.optDouble("mfe")))} / " +
                "MAE ${fmt(finite(o.optDouble("mae")))}"
        }
    }

    private fun registerSignalStat(p: Prefs) {
        val stats = ScannerTfStats.fromJson(p.scannerTfStatsJson)
        p.scannerTfStatsJson = ScannerTfStats.toJson(ScannerTfStats.registerSignals(stats, "B3", 1, 1))
    }
    private fun registerOrderStat(p: Prefs) {
        val stats = ScannerTfStats.fromJson(p.scannerTfStatsJson)
        p.scannerTfStatsJson = ScannerTfStats.toJson(ScannerTfStats.registerOrderOpened(stats, "B3", 1))
    }
    private fun registerCloseStat(p: Prefs, net: Double) {
        val stats = ScannerTfStats.fromJson(p.scannerTfStatsJson)
        p.scannerTfStatsJson = ScannerTfStats.toJson(ScannerTfStats.registerClose(stats, "B3", 1, finite(net)))
    }
    private fun registerSetupStat(p: Prefs, setup: Setup, net: Double) {
        if (setup != Setup.SWEEP && setup != Setup.PULLBACK) return
        val root = runCatching { JSONObject(p.b3cSetupStats) }.getOrElse { JSONObject() }
        val a = root.optJSONArray(setup.name) ?: JSONArray().put(0).put(0).put(0.0)
        a.put(0, a.optInt(0) + 1); if (net > 0) a.put(1, a.optInt(1) + 1)
        a.put(2, finite(a.optDouble(2) + net)); root.put(setup.name, a)
        p.b3cSetupStats = root.toString()
    }

    private fun log(kind: String, symbol: String, text: String) {
        val p = prefs ?: return
        val arr = runCatching { JSONArray(p.b3cJournal) }.getOrElse { JSONArray() }
        arr.put(JSONObject().put("ts", System.currentTimeMillis()).put("k", kind).put("s", symbol).put("t", text))
        while (arr.length() > JOURNAL_CAP) arr.remove(0)
        p.b3cJournal = arr.toString()
    }

    fun journal(): List<String> {
        val p = prefs ?: return emptyList()
        val arr = runCatching { JSONArray(p.b3cJournal) }.getOrElse { return emptyList() }
        val f = java.text.SimpleDateFormat("dd.MM HH:mm:ss", java.util.Locale.US)
        return (arr.length() - 1 downTo 0).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            "${f.format(java.util.Date(o.optLong("ts")))} | ${o.optString("k")} | ${o.optString("s")} | ${o.optString("t")}"
        }
    }

    @Synchronized
    private fun persist(p: Prefs) {
        val arr = JSONArray()
        for (x in positions) {
            val o = JSONObject()
            o.put("id", x.id); o.put("s", x.symbol); o.put("l", x.longSide)
            o.put("st", x.setup.name); o.put("event", x.eventId); o.put("lvl", finite(x.levelPrice))
            o.put("e", finite(x.entry)); o.put("sl", finite(x.sl))
            o.put("iq", finite(x.initQty)); o.put("q", finite(x.qty))
            o.put("t1", finite(x.tp1)); o.put("t2", finite(x.tp2))
            o.put("b", x.bornMs); o.put("r", finite(x.riskUsdt)); o.put("rp", finite(x.riskPct0))
            o.put("at", finite(x.atrTf)); o.put("tf", x.tfMin); o.put("td", x.timeStopDurMs)
            o.put("g", x.stage); o.put("be", x.beMoved); o.put("ta", x.trailArmed)
            o.put("pk", finite(x.peak)); o.put("rn", finite(x.realizedNet))
            o.put("mfe", finite(x.mfeR)); o.put("mae", finite(x.maeR)); o.put("prog", x.lastProgressMs)
            o.put("fund", finite(x.fundingNet)); o.put("nf", x.nextFundingMs); o.put("lf", x.lastFundingMs)
            o.put("fees", finite(x.feesPaid)); o.put("vol", finite(x.volRatio))
            o.put("wick", finite(x.wickPct)); o.put("depth", finite(x.depthPct)); o.put("tfi", x.tfInvalid)
            o.put("lev", finite(x.leverage)); o.put("score", x.score); o.put("legacy", x.legacy)
            arr.put(o)
        }
        p.b3cPositions = arr.toString()
        p.b3cCandidates = "[]"; p.b3cPending = "[]"
        p.b3cEventHistory = JSONArray().also { events ->
            handledEvents.toList().takeLast(2000).forEach(events::put)
        }.toString()
        val now = System.currentTimeMillis()
        val cds = JSONArray()
        cooldownUntil.entries.filter { it.value > now }.forEach { (s, until) ->
            cds.put(JSONObject().put("s", s).put("u", until))
        }
        p.b3cRiskState = JSONObject().put("v", 1).put("strategy", "AEGIS_SCALP")
            .put("cooldown", cds).toString()
        p.b3cTodayNet = finite(todayNet); p.b3cClosedToday = closedToday; p.b3cWinsToday = winsToday
    }

    private fun restore() {
        val p = prefs ?: return
        val arr = runCatching { JSONArray(p.b3cPositions) }.getOrElse { JSONArray() }
        val restored = ArrayList<Position>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val entry = finite(o.optDouble("e")); val sl = finite(o.optDouble("sl"))
            val qty = finite(o.optDouble("q")); val initQty = finite(o.optDouble("iq"))
            val born = o.optLong("b"); val id = o.optString("id"); val symbol = o.optString("s")
            if (id.isBlank() || symbol.isBlank() || entry <= 0.0 || sl <= 0.0 || qty <= 0.0 || initQty <= 0.0 || born <= 0L) continue
            val setup = runCatching { Setup.valueOf(o.optString("st")) }.getOrDefault(Setup.R3)
            val legacy = o.optBoolean("legacy", setup in setOf(Setup.R1, Setup.R2, Setup.R3))
            restored += Position(id = id, symbol = symbol, longSide = o.optBoolean("l", true),
                setup = setup, eventId = o.optString("event", id), levelPrice = finite(o.optDouble("lvl")),
                entry = entry, sl = sl, initQty = initQty, qty = qty,
                tp1 = finite(o.optDouble("t1")), tp2 = finite(o.optDouble("t2")), bornMs = born,
                riskUsdt = finite(o.optDouble("r", initQty * abs(entry - sl))),
                riskPct0 = finite(o.optDouble("rp", abs(entry - sl) / entry * 100.0)),
                atrTf = finite(o.optDouble("at")), tfMin = o.optInt("tf", 1),
                timeStopDurMs = o.optLong("td", if (legacy) 6L * 3_600_000L else 8L * 60_000L)
                    .takeIf { it > 0L } ?: 8L * 60_000L,
                stage = o.optInt("g"), beMoved = o.optBoolean("be"), trailArmed = o.optBoolean("ta"),
                peak = finite(o.optDouble("pk", entry)), realizedNet = finite(o.optDouble("rn")),
                mfeR = finite(o.optDouble("mfe")), maeR = finite(o.optDouble("mae")),
                lastProgressMs = o.optLong("prog", born), fundingNet = finite(o.optDouble("fund")),
                nextFundingMs = o.optLong("nf"), lastFundingMs = o.optLong("lf"),
                feesPaid = finite(o.optDouble("fees", initQty * entry * B3Logic.TAKER_FEE)),
                volRatio = finite(o.optDouble("vol")), wickPct = finite(o.optDouble("wick")),
                depthPct = finite(o.optDouble("depth")), tfInvalid = o.optBoolean("tfi"),
                leverage = finite(o.optDouble("lev")), score = o.optInt("score"), legacy = legacy)
        }
        positions = restored
        handledEvents.clear()
        runCatching {
            val h = JSONArray(p.b3cEventHistory)
            for (i in 0 until h.length()) h.optString(i).takeIf { it.isNotBlank() }?.let(handledEvents::add)
        }
        todayNet = finite(p.b3cTodayNet); closedToday = p.b3cClosedToday; winsToday = p.b3cWinsToday
        restored.forEach { CapsuleExposure.rehydrate("B3", it.symbol, it.longSide) }
        cooldownUntil.clear()
        val now = System.currentTimeMillis()
        val risk = runCatching { JSONObject(p.b3cRiskState) }.getOrNull()
        risk?.optJSONArray("cooldown")?.let { items ->
            for (i in 0 until items.length()) items.optJSONObject(i)?.let {
                if (it.optLong("u") > now && it.optString("s").isNotBlank()) cooldownUntil[it.optString("s")] = it.optLong("u")
            }
        }
        p.b3cCandidates = "[]"; p.b3cPending = "[]"
    }

    private fun finite(v: Double, fallback: Double = 0.0): Double = if (v.isFinite()) v else fallback
    private fun fmt(v: Double): String {
        val safe = finite(v); val a = abs(safe)
        val d = when { a >= 100 -> 2; a >= 1 -> 4; a >= 0.01 -> 6; else -> 8 }
        return "%.${d}f".format(safe)
    }
    private fun fmtS(v: Double): String = (if (v >= 0.0) "+" else "") + "%.2f".format(finite(v))
    private fun time(ms: Long): String = if (ms <= 0L) "—" else
        java.text.SimpleDateFormat("dd.MM HH:mm:ss", java.util.Locale.US).format(java.util.Date(ms))
}
