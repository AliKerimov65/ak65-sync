package com.cryptobot.app.engine

import com.cryptobot.app.data.Candle
import com.cryptobot.app.data.candlesFromJson
import com.cryptobot.app.data.candlesToJson
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

/** Независимый контур IHG1: перенос Adaptive Hedge Grid из предоставленного Python-файла. */
const val IHG1_CONFIG_SCHEMA = 1
const val IHG1_SCHEMA = 1
const val IHG1_ALGORITHM = "ADAPTIVE_HEDGE_GRID_LINEAR_ATR_V2"
const val IHG1_LEGACY_ALGORITHM = "ADAPTIVE_HEDGE_GRID_SQRT_ATR"
const val IHG1_MAKER = 0.0002
const val IHG1_TAKER = 0.00055

enum class Ihg1Side { LONG, SHORT }
enum class Ihg1Phase { T0, T1, T2, T3, T4 }
enum class Ihg1OrderKind { GRID, HEDGE, TP }
enum class Ihg1OrderStatus { PLACED, FILLED, CLOSED, CANCELLED }
enum class Ihg1EventType { GRID_ENTRY, HEDGE_ENTRY, TRAIL_UP, TRAIL_DOWN, SIDE_TP, MANUAL_CLOSE }

data class Ihg1Config(
    val id: String,
    val symbol: String,
    val paperMode: Boolean = true,
    val paperEquityUsdt: Double = 1000.0,
    val marginPerLegUsdt: Double = 50.0,
    val leverage: Int = 10,
    val levels: Int = 5,
    val atrPeriod: Int = 14,
    val atrEmaSpan: Int = 20,
    val stepScale: Double = 0.8,
    val minStepPct: Double = 0.15,
    val maxStepPct: Double = 1.5,
    val stepRefreshMinutes: Int = 60,
    val trailingUpEnabled: Boolean = true,
    val trailingDownEnabled: Boolean = true,
    val knifeAtrMult: Double = 2.0,
    val knifeSpreadPct: Double = 0.15,
    val maxUnrealizedLossPct: Double = 20.0,
    /** Профитная дистанция поверх безубыточности стороны: 0.5 = половина ATR-шага. */
    val takeProfitAtrMult: Double = 0.5,
    val fillCooldownSec: Int = 5,
    val algorithm: String = IHG1_ALGORITHM,
) {
    fun normalized(): Ihg1Config = copy(
        symbol = symbol.trim().uppercase(), paperMode = true,
        paperEquityUsdt = paperEquityUsdt.coerceIn(100.0, 10_000_000.0),
        marginPerLegUsdt = marginPerLegUsdt.coerceIn(1.0, 1_000_000.0),
        leverage = leverage.coerceAtLeast(1), levels = levels.coerceIn(1, 20),
        atrPeriod = atrPeriod.coerceIn(2, 200), atrEmaSpan = atrEmaSpan.coerceIn(2, 200),
        stepScale = stepScale.coerceIn(0.05, 10.0),
        minStepPct = minStepPct.coerceIn(0.01, 20.0),
        maxStepPct = maxStepPct.coerceIn(minStepPct, 20.0),
        stepRefreshMinutes = stepRefreshMinutes.coerceIn(1, 24 * 60),
        knifeAtrMult = knifeAtrMult.coerceIn(0.1, 20.0),
        knifeSpreadPct = knifeSpreadPct.coerceIn(0.001, 20.0),
        maxUnrealizedLossPct = maxUnrealizedLossPct.coerceIn(0.1, 100.0),
        takeProfitAtrMult = takeProfitAtrMult.coerceIn(0.1, 3.0),
        fillCooldownSec = fillCooldownSec.coerceIn(0, 3600), algorithm = IHG1_ALGORITHM,
    )
}

data class Ihg1Rules(
    val tickSize: Double = 0.0001,
    val qtyStep: Double = 0.001,
    val minQty: Double = 0.001,
    val minNotional: Double = 5.0,
)

data class Ihg1Snapshot(
    val botId: String,
    val symbol: String,
    val price: Double = 0.0,
    val priceAtMs: Long = 0L,
    val markPrice: Double = 0.0,
    val rules: Ihg1Rules? = null,
    val fundingRate8h: Double = 0.0,
    val nextFundingMs: Long = 0L,
    val turnover24h: Double = 0.0,
    val bid: Double = 0.0,
    val ask: Double = 0.0,
    val bookDepthUsdt: Double = 0.0,
    val bookAtMs: Long = 0L,
    val candles1m: List<Candle> = emptyList(),
    val candles1h: List<Candle> = emptyList(),
)

fun Ihg1Snapshot.hasFiniteMarketData(): Boolean {
    if (!listOf(price, markPrice, fundingRate8h, turnover24h, bid, ask, bookDepthUsdt).all { it.isFinite() }) return false
    if (rules?.let { it.tickSize <= 0 || it.qtyStep <= 0 || it.minQty <= 0 } == true) return false
    return (candles1m + candles1h).all { c -> listOf(c.open, c.high, c.low, c.close, c.volume).all { it.isFinite() } }
}

data class Ihg1ScanTask(val botId: String, val symbol: String, val phase: Ihg1Phase, val revision: Long = 1L) {
    val pricePeriodMs: Long get() = if (phase == Ihg1Phase.T4) 0L else 2_000L
    val candle1mPeriodMs: Long get() = if (phase == Ihg1Phase.T4) 0L else 10_000L
    val bookPeriodMs: Long get() = if (phase == Ihg1Phase.T4) 0L else 3_000L
    val candle1hPeriodMs: Long get() = if (phase == Ihg1Phase.T4) 0L else 300_000L
    val description: String get() = if (phase == Ihg1Phase.T4) "задание удалено · трафик 0"
        else "тикер 2с · стакан 3с · 1м 10с · 1ч 5м · правила инструмента"
}

data class Ihg1ScanStatus(
    val task: Ihg1ScanTask,
    val inFlight: Boolean = false,
    val lastSuccessMs: Long = 0L,
    val lastError: String = "",
    val requests: Long = 0L,
)
data class Ihg1ScannerStatus(val tasks: List<Ihg1ScanStatus> = emptyList(), val totalRequests: Long = 0L) {
    val trafficZero: Boolean get() = tasks.isEmpty()
}

/** Каждая заявка после fill становится самостоятельной hedge-позиций SIM. */
data class Ihg1Order(
    val id: String,
    val side: Ihg1Side,
    val kind: Ihg1OrderKind,
    val level: Int,
    val generation: Long,
    val qty: Double,
    val limitPrice: Double,
    val status: Ihg1OrderStatus = Ihg1OrderStatus.PLACED,
    val createdMs: Long,
    val updatedMs: Long = createdMs,
    val fillPrice: Double = 0.0,
    val filledMs: Long = 0L,
    val closePrice: Double = 0.0,
    val closedMs: Long = 0L,
    val entryFee: Double = 0.0,
    val netPnl: Double = 0.0,
    val clientOrderId: String = "",
    val mfePrice: Double = 0.0,
    val maePrice: Double = 0.0,
    val riskUsdt: Double = 0.0,
) {
    val activeEntry: Boolean get() = status == Ihg1OrderStatus.PLACED && kind == Ihg1OrderKind.GRID
    val activeTakeProfit: Boolean get() = status == Ihg1OrderStatus.PLACED && kind == Ihg1OrderKind.TP
    val openPosition: Boolean get() = status == Ihg1OrderStatus.FILLED && kind != Ihg1OrderKind.TP
}

data class Ihg1Round(
    val id: String,
    val side: Ihg1Side,
    val closePrice: Double,
    val closedMs: Long,
    val netPnl: Double,
    val qty: Double,
    val entryFees: Double,
    val fundingPnl: Double,
    val exitFee: Double,
    val reason: String,
    val openedMs: Long,
    val grossPnl: Double,
    val mfeUsdt: Double,
    val maeUsdt: Double,
    val riskUsdt: Double,
)

data class Ihg1TradeEvent(
    val id: String,
    val side: Ihg1Side,
    val type: Ihg1EventType,
    val price: Double,
    val qty: Double,
    val atMs: Long,
    val level: Int = -1,
    val netPnl: Double = 0.0,
)

data class Ihg1State(
    val schema: Int = IHG1_SCHEMA,
    val botId: String,
    val symbol: String,
    val running: Boolean = false,
    val phase: Ihg1Phase = Ihg1Phase.T4,
    val lastPrice: Double = 0.0,
    val lastPriceMs: Long = 0L,
    val tickError: String = "",
    val riskBlocks: List<String> = emptyList(),
    val equity: Double,
    val realizedPnl: Double = 0.0,
    val feesPaid: Double = 0.0,
    val fundingPnl: Double = 0.0,
    val fundingL: Double = 0.0,
    val fundingS: Double = 0.0,
    val floatingPnl: Double = 0.0,
    val floatingL: Double = 0.0,
    val floatingS: Double = 0.0,
    val marginUsed: Double = 0.0,
    val dayKeyUtc: Long = 0L,
    val dayStartEquity: Double = equity,
    val dayDeals: Int = 0,
    val dayWins: Int = 0,
    val dayNetPnl: Double = 0.0,
    val orders: List<Ihg1Order> = emptyList(),
    val recentRounds: List<Ihg1Round> = emptyList(),
    val tradeEvents: List<Ihg1TradeEvent> = emptyList(),
    val chartCandles: List<Candle> = emptyList(),
    val anchorPrice: Double = 0.0,
    val baseStepPct: Double = 0.0,
    /** Фактический шаг размещённой сетки; baseStepPct может обновиться раньше безопасной перестановки. */
    val gridStepPct: Double = 0.0,
    val stepUpdatedAtMs: Long = 0L,
    val sessionStartedMs: Long = 0L,
    val sessionMarginPerLeg: Double = 0.0,
    val sessionLevels: Int = 0,
    val sessionLeverage: Int = 0,
    val generation: Long = 0L,
    val lastFillL: Long = 0L,
    val lastFillS: Long = 0L,
    val lastFundingMs: Long = 0L,
    val knife: Boolean = false,
    val persistError: String = "",
    val algorithm: String = IHG1_ALGORITHM,
) {
    fun activeOrders(side: Ihg1Side? = null) = orders.filter { it.activeEntry && (side == null || it.side == side) }
    fun openOrders(side: Ihg1Side? = null) = orders.filter { it.openPosition && (side == null || it.side == side) }
    fun takeProfit(side: Ihg1Side) = orders.singleOrNull { it.activeTakeProfit && it.side == side }
    fun sideNetAt(side: Ihg1Side, price: Double): Double {
        val open = openOrders(side); if (open.isEmpty() || price <= 0) return 0.0
        val exit = SimFillModel.takerFill(side == Ihg1Side.SHORT, price).price
        val qty = open.sumOf { it.qty }
        val gross = open.sumOf { (if (side == Ihg1Side.LONG) exit - it.fillPrice else it.fillPrice - exit) * it.qty }
        val funding = if (side == Ihg1Side.LONG) fundingL else fundingS
        return gross - open.sumOf { it.entryFee } - exit * qty * IHG1_TAKER + funding
    }
    fun qty(side: Ihg1Side) = openOrders(side).sumOf { it.qty }
    fun avg(side: Ihg1Side): Double {
        val open = openOrders(side); val q = open.sumOf { it.qty }
        return if (q > 0) open.sumOf { it.fillPrice * it.qty } / q else 0.0
    }
    fun floating(side: Ihg1Side): Double = openOrders(side).sumOf {
        (if (side == Ihg1Side.LONG) lastPrice - it.fillPrice else it.fillPrice - lastPrice) * it.qty
    }
    fun sideBlocked(side: Ihg1Side, maxLossPct: Double): Boolean {
        val limit = sessionMarginPerLeg * sessionLevels * maxLossPct / 100.0
        return qty(side) > 0 && limit > 0 && -floating(side) >= limit
    }
    fun liquidationPnl(): Double {
        var result = realizedPnl
        Ihg1Side.entries.forEach { side ->
            openOrders(side).forEach { order ->
                val exit = SimFillModel.takerFill(side == Ihg1Side.SHORT, lastPrice).price
                val gross = (if (side == Ihg1Side.LONG) exit - order.fillPrice else order.fillPrice - exit) * order.qty
                result += gross - exit * order.qty * IHG1_TAKER
            }
        }
        return result
    }
    fun nearestEntryDistance(side: Ihg1Side): Double? = activeOrders(side).minOfOrNull { abs(it.limitPrice - lastPrice) }
}

private fun JSONObject.finite(key: String, fallback: Double = 0.0): Double =
    optDouble(key, fallback).takeIf { it.isFinite() } ?: fallback

fun ihg1ConfigToJson(c: Ihg1Config): JSONObject = JSONObject().apply {
    put("schema", IHG1_CONFIG_SCHEMA); put("id", c.id); put("symbol", c.symbol)
    put("paperMode", true); put("paperEquityUsdt", c.paperEquityUsdt); put("marginPerLegUsdt", c.marginPerLegUsdt)
    put("leverage", c.leverage); put("levels", c.levels); put("atrPeriod", c.atrPeriod); put("atrEmaSpan", c.atrEmaSpan)
    put("stepScale", c.stepScale); put("minStepPct", c.minStepPct); put("maxStepPct", c.maxStepPct)
    put("stepRefreshMinutes", c.stepRefreshMinutes); put("trailingUpEnabled", c.trailingUpEnabled)
    put("trailingDownEnabled", c.trailingDownEnabled); put("knifeAtrMult", c.knifeAtrMult)
    put("knifeSpreadPct", c.knifeSpreadPct); put("maxUnrealizedLossPct", c.maxUnrealizedLossPct)
    put("takeProfitAtrMult", c.takeProfitAtrMult)
    put("fillCooldownSec", c.fillCooldownSec); put("algorithm", c.algorithm)
}

fun ihg1ConfigFromJson(o: JSONObject): Ihg1Config {
    require(o.optInt("schema") == IHG1_CONFIG_SCHEMA) { "unknown IHG1 config schema" }
    return Ihg1Config(
        id = o.getString("id"), symbol = o.getString("symbol"), paperEquityUsdt = o.finite("paperEquityUsdt", 1000.0),
        marginPerLegUsdt = o.finite("marginPerLegUsdt", 50.0), leverage = o.optInt("leverage", 10),
        levels = o.optInt("levels", 5), atrPeriod = o.optInt("atrPeriod", 14), atrEmaSpan = o.optInt("atrEmaSpan", 20),
        stepScale = o.finite("stepScale", 0.8), minStepPct = o.finite("minStepPct", 0.15),
        maxStepPct = o.finite("maxStepPct", 1.5), stepRefreshMinutes = o.optInt("stepRefreshMinutes", 60),
        trailingUpEnabled = o.optBoolean("trailingUpEnabled", true), trailingDownEnabled = o.optBoolean("trailingDownEnabled", true),
        knifeAtrMult = o.finite("knifeAtrMult", 2.0), knifeSpreadPct = o.finite("knifeSpreadPct", 0.15),
        maxUnrealizedLossPct = o.finite("maxUnrealizedLossPct", 20.0),
        takeProfitAtrMult = o.finite("takeProfitAtrMult", 0.5), fillCooldownSec = o.optInt("fillCooldownSec", 5),
        algorithm = o.optString("algorithm", IHG1_ALGORITHM),
    ).normalized()
}

fun ihg1SnapshotToJson(s: Ihg1Snapshot): JSONObject = JSONObject().apply {
    put("botId", s.botId); put("symbol", s.symbol); put("price", s.price); put("priceAtMs", s.priceAtMs)
    put("markPrice", s.markPrice); put("fundingRate8h", s.fundingRate8h); put("nextFundingMs", s.nextFundingMs)
    put("turnover24h", s.turnover24h); put("bid", s.bid); put("ask", s.ask); put("bookDepthUsdt", s.bookDepthUsdt)
    put("bookAtMs", s.bookAtMs); put("candles1m", candlesToJson(s.candles1m)); put("candles1h", candlesToJson(s.candles1h))
    s.rules?.let { r -> put("rules", JSONObject().apply { put("tickSize", r.tickSize); put("qtyStep", r.qtyStep)
        put("minQty", r.minQty); put("minNotional", r.minNotional) }) }
}

fun ihg1SnapshotFromJson(o: JSONObject): Ihg1Snapshot = Ihg1Snapshot(
    botId = o.getString("botId"), symbol = o.getString("symbol"), price = o.finite("price"), priceAtMs = o.optLong("priceAtMs"),
    markPrice = o.finite("markPrice"), fundingRate8h = o.finite("fundingRate8h"), nextFundingMs = o.optLong("nextFundingMs"),
    turnover24h = o.finite("turnover24h"), bid = o.finite("bid"), ask = o.finite("ask"), bookDepthUsdt = o.finite("bookDepthUsdt"),
    bookAtMs = o.optLong("bookAtMs"), candles1m = candlesFromJson(o.optJSONArray("candles1m")),
    candles1h = candlesFromJson(o.optJSONArray("candles1h")),
    rules = o.optJSONObject("rules")?.let { r -> Ihg1Rules(r.finite("tickSize"), r.finite("qtyStep"), r.finite("minQty"), r.finite("minNotional")) },
)

fun ihg1ScanStatusToJson(s: Ihg1ScanStatus): JSONObject = JSONObject().apply {
    put("botId", s.task.botId); put("symbol", s.task.symbol); put("phase", s.task.phase.name); put("revision", s.task.revision)
    put("inFlight", s.inFlight); put("lastSuccessMs", s.lastSuccessMs); put("lastError", s.lastError); put("requests", s.requests)
}
fun ihg1ScanStatusFromJson(o: JSONObject): Ihg1ScanStatus {
    val task = Ihg1ScanTask(o.getString("botId"), o.getString("symbol"),
        runCatching { Ihg1Phase.valueOf(o.optString("phase")) }.getOrDefault(Ihg1Phase.T4), o.optLong("revision", 1L))
    return Ihg1ScanStatus(task, o.optBoolean("inFlight"), o.optLong("lastSuccessMs"), o.optString("lastError"), o.optLong("requests"))
}

private fun Ihg1Order.json(): JSONObject = JSONObject().apply {
    put("id", id); put("side", side.name); put("kind", kind.name); put("level", level); put("generation", generation)
    put("qty", qty); put("limitPrice", limitPrice); put("status", status.name); put("createdMs", createdMs); put("updatedMs", updatedMs)
    put("fillPrice", fillPrice); put("filledMs", filledMs); put("closePrice", closePrice); put("closedMs", closedMs)
    put("entryFee", entryFee); put("netPnl", netPnl); put("clientOrderId", clientOrderId)
    put("mfePrice", mfePrice); put("maePrice", maePrice); put("riskUsdt", riskUsdt)
}
private fun orderJson(o: JSONObject): Ihg1Order = Ihg1Order(
    id = o.getString("id"), side = Ihg1Side.valueOf(o.getString("side")), kind = Ihg1OrderKind.valueOf(o.getString("kind")),
    level = o.optInt("level"), generation = o.optLong("generation"), qty = o.finite("qty"), limitPrice = o.finite("limitPrice"),
    status = Ihg1OrderStatus.valueOf(o.getString("status")), createdMs = o.getLong("createdMs"), updatedMs = o.optLong("updatedMs"),
    fillPrice = o.finite("fillPrice"), filledMs = o.optLong("filledMs"), closePrice = o.finite("closePrice"), closedMs = o.optLong("closedMs"),
    entryFee = o.finite("entryFee"), netPnl = o.finite("netPnl"), clientOrderId = o.optString("clientOrderId"),
    mfePrice = o.finite("mfePrice"), maePrice = o.finite("maePrice"), riskUsdt = o.finite("riskUsdt"),
)
private fun Ihg1Round.json(): JSONObject = JSONObject().apply {
    put("id", id); put("side", side.name); put("closePrice", closePrice); put("closedMs", closedMs); put("netPnl", netPnl)
    put("qty", qty); put("entryFees", entryFees); put("fundingPnl", fundingPnl); put("exitFee", exitFee); put("reason", reason)
    put("openedMs", openedMs); put("grossPnl", grossPnl); put("mfeUsdt", mfeUsdt); put("maeUsdt", maeUsdt); put("riskUsdt", riskUsdt)
}
private fun Ihg1TradeEvent.json(): JSONObject = JSONObject().apply {
    put("id", id); put("side", side.name); put("type", type.name); put("price", price); put("qty", qty)
    put("atMs", atMs); put("level", level); put("netPnl", netPnl)
}

fun ihg1StateToJson(s: Ihg1State): String = JSONObject().apply {
    put("schema", IHG1_SCHEMA); put("botId", s.botId); put("symbol", s.symbol); put("running", s.running); put("phase", s.phase.name)
    put("lastPrice", s.lastPrice); put("lastPriceMs", s.lastPriceMs); put("tickError", s.tickError); put("riskBlocks", JSONArray(s.riskBlocks))
    put("equity", s.equity); put("realizedPnl", s.realizedPnl); put("feesPaid", s.feesPaid); put("fundingPnl", s.fundingPnl)
    put("fundingL", s.fundingL); put("fundingS", s.fundingS); put("floatingPnl", s.floatingPnl); put("floatingL", s.floatingL)
    put("floatingS", s.floatingS); put("marginUsed", s.marginUsed); put("dayKeyUtc", s.dayKeyUtc); put("dayStartEquity", s.dayStartEquity)
    put("dayDeals", s.dayDeals); put("dayWins", s.dayWins); put("dayNetPnl", s.dayNetPnl)
    put("orders", JSONArray().also { a -> s.orders.takeLast(240).forEach { a.put(it.json()) } })
    put("rounds", JSONArray().also { a -> s.recentRounds.forEach { a.put(it.json()) } })
    put("events", JSONArray().also { a -> s.tradeEvents.forEach { a.put(it.json()) } })
    put("chartCandles", candlesToJson(s.chartCandles.takeLast(150))); put("anchorPrice", s.anchorPrice)
    put("baseStepPct", s.baseStepPct); put("gridStepPct", s.gridStepPct)
    put("stepUpdatedAtMs", s.stepUpdatedAtMs); put("sessionStartedMs", s.sessionStartedMs)
    put("sessionMarginPerLeg", s.sessionMarginPerLeg); put("sessionLevels", s.sessionLevels); put("sessionLeverage", s.sessionLeverage)
    put("generation", s.generation); put("lastFillL", s.lastFillL); put("lastFillS", s.lastFillS)
    put("lastFundingMs", s.lastFundingMs); put("knife", s.knife)
    put("persistError", s.persistError); put("algorithm", s.algorithm)
}.toString()

fun ihg1RunningFlag(raw: String): Boolean = runCatching { JSONObject(raw).optBoolean("running") }.getOrDefault(false)

fun ihg1StateFromJson(raw: String, fallbackEquity: Double = 1000.0): Ihg1State {
    val o = JSONObject(raw); require(o.optInt("schema") == IHG1_SCHEMA) { "unknown IHG1 state schema" }
    val orders = o.optJSONArray("orders") ?: JSONArray(); val rounds = o.optJSONArray("rounds") ?: JSONArray()
    val events = o.optJSONArray("events") ?: JSONArray(); val blocks = o.optJSONArray("riskBlocks") ?: JSONArray()
    return Ihg1State(
        botId = o.getString("botId"), symbol = o.getString("symbol"), running = o.optBoolean("running"),
        phase = runCatching { Ihg1Phase.valueOf(o.optString("phase")) }.getOrDefault(Ihg1Phase.T4),
        lastPrice = o.finite("lastPrice"), lastPriceMs = o.optLong("lastPriceMs"), tickError = o.optString("tickError"),
        riskBlocks = (0 until blocks.length()).map { blocks.optString(it) }, equity = o.finite("equity", fallbackEquity),
        realizedPnl = o.finite("realizedPnl"), feesPaid = o.finite("feesPaid"), fundingPnl = o.finite("fundingPnl"),
        fundingL = o.finite("fundingL"), fundingS = o.finite("fundingS"), floatingPnl = o.finite("floatingPnl"),
        floatingL = o.finite("floatingL"), floatingS = o.finite("floatingS"), marginUsed = o.finite("marginUsed"),
        dayKeyUtc = o.optLong("dayKeyUtc"), dayStartEquity = o.finite("dayStartEquity", fallbackEquity),
        dayDeals = o.optInt("dayDeals"), dayWins = o.optInt("dayWins"), dayNetPnl = o.finite("dayNetPnl"),
        orders = (0 until orders.length()).map { orderJson(orders.getJSONObject(it)) },
        recentRounds = (0 until rounds.length()).map { i -> rounds.getJSONObject(i).let { r -> Ihg1Round(
            r.getString("id"), Ihg1Side.valueOf(r.getString("side")), r.finite("closePrice"), r.getLong("closedMs"), r.finite("netPnl"),
            r.finite("qty"), r.finite("entryFees"), r.finite("fundingPnl"), r.finite("exitFee"), r.optString("reason"), r.optLong("openedMs"),
            r.finite("grossPnl"), r.finite("mfeUsdt"), r.finite("maeUsdt"), r.finite("riskUsdt")) } },
        tradeEvents = (0 until events.length()).map { i -> events.getJSONObject(i).let { e -> Ihg1TradeEvent(
            e.getString("id"), Ihg1Side.valueOf(e.getString("side")), Ihg1EventType.valueOf(e.getString("type")), e.finite("price"),
            e.finite("qty"), e.getLong("atMs"), e.optInt("level", -1), e.finite("netPnl")) } },
        chartCandles = candlesFromJson(o.optJSONArray("chartCandles")), anchorPrice = o.finite("anchorPrice"),
        baseStepPct = o.finite("baseStepPct"), gridStepPct = o.finite("gridStepPct"),
        stepUpdatedAtMs = o.optLong("stepUpdatedAtMs"), sessionStartedMs = o.optLong("sessionStartedMs"),
        sessionMarginPerLeg = o.finite("sessionMarginPerLeg"), sessionLevels = o.optInt("sessionLevels"), sessionLeverage = o.optInt("sessionLeverage"),
        generation = o.optLong("generation"), lastFillL = o.optLong("lastFillL"), lastFillS = o.optLong("lastFillS"),
        lastFundingMs = o.optLong("lastFundingMs"), knife = o.optBoolean("knife"),
        persistError = o.optString("persistError"), algorithm = o.optString("algorithm", ""),
    )
}
