package com.cryptobot.app.engine

import com.cryptobot.app.data.Candle
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

/** IHG-3: компактная модель хедж-грида. Схема несовместима со старыми снимками. */
const val IHG3_SCHEMA = 1
const val IHG3_MAKER = 0.0002
const val IHG3_TAKER = 0.00055

enum class Ihg3Side { LONG, SHORT }
enum class Ihg3Direction { LONG, SHORT, MIXED }
enum class Ihg3Phase { T0, T1, T2, T3, T4 }
enum class Ihg3LegStatus { PLANNED, PLACED, FILLED, TP_PLACED, CLOSED, CANCELLED }

data class Ihg3Config(
    val id: String,
    val symbol: String,
    val paperMode: Boolean = true,
    val paperEquityUsdt: Double = 1000.0,
    val leverage: Int = 5,
    val levels: Int = 4,
    val legEquityPct: Double = 1.5,
    val stepAtrMult: Double = 1.0,
    val stopAtrMult: Double = 1.5,
    val maxCycleHours: Int = 24,
    val dailyLossPct: Double = 10.0,
    val grossMarginPct: Double = 35.0,
    val symbolMarginPct: Double = 20.0,
) {
    fun normalized(): Ihg3Config = copy(
        symbol = symbol.trim().uppercase(),
        paperEquityUsdt = paperEquityUsdt.coerceIn(100.0, 10_000_000.0),
        leverage = leverage.coerceIn(1, 25), levels = levels.coerceIn(2, 8),
        legEquityPct = legEquityPct.coerceIn(0.1, 10.0),
        stepAtrMult = stepAtrMult.coerceIn(0.2, 5.0),
        stopAtrMult = stopAtrMult.coerceIn(0.5, 10.0),
        maxCycleHours = maxCycleHours.coerceIn(1, 168),
        dailyLossPct = dailyLossPct.coerceIn(1.0, 50.0),
        grossMarginPct = grossMarginPct.coerceIn(5.0, 90.0),
        symbolMarginPct = symbolMarginPct.coerceIn(5.0, grossMarginPct),
    )
}

data class Ihg3Rules(
    val tickSize: Double = 0.0001,
    val qtyStep: Double = 0.001,
    val minQty: Double = 0.001,
    val minNotional: Double = 5.0,
)

data class Ihg3Snapshot(
    val botId: String,
    val symbol: String,
    val price: Double = 0.0,
    val priceAtMs: Long = 0L,
    val fundingRate8h: Double = 0.0,
    val nextFundingMs: Long = 0L,
    val turnover24h: Double = 0.0,
    val bid: Double = 0.0,
    val ask: Double = 0.0,
    val bookDepthUsdt: Double = 0.0,
    val bookAtMs: Long = 0L,
    val candles1m: List<Candle> = emptyList(),
    val candles15m: List<Candle> = emptyList(),
    val candles1h: List<Candle> = emptyList(),
    val candles4h: List<Candle> = emptyList(),
)

data class Ihg3ScanTask(
    val botId: String,
    val symbol: String,
    val phase: Ihg3Phase,
    val revision: Long = 1L,
) {
    val pricePeriodMs: Long get() = if (phase == Ihg3Phase.T3) 15_000L else 5_000L
    val candle1mPeriodMs: Long get() = if (phase == Ihg3Phase.T1 || phase == Ihg3Phase.T2) 10_000L else 0L
    val bookPeriodMs: Long get() = when (phase) {
        Ihg3Phase.T0 -> 15_000L; Ihg3Phase.T1 -> 30_000L; Ihg3Phase.T2 -> 60_000L; else -> 0L
    }
    val description: String get() = when (phase) {
        Ihg3Phase.T0 -> "тикер 5с · 15м/1ч/4ч по закрытию · стакан 15с"
        Ihg3Phase.T1 -> "тикер 5с · 1м 10с · стакан 30с · 15м/1ч/4ч по закрытию"
        Ihg3Phase.T2 -> "тикер 5с · 1м 10с · стакан 60с · 15м/1ч/4ч по закрытию"
        Ihg3Phase.T3 -> "тикер 15с · 15м/1ч/4ч по закрытию · стакан выключен"
        Ihg3Phase.T4 -> "задание удалено · трафик 0"
    }
}

data class Ihg3ScanStatus(
    val task: Ihg3ScanTask,
    val inFlight: Boolean = false,
    val lastSuccessMs: Long = 0L,
    val lastError: String = "",
    val requests: Long = 0L,
)

data class Ihg3ScannerStatus(
    val tasks: List<Ihg3ScanStatus> = emptyList(),
    val totalRequests: Long = 0L,
) { val trafficZero: Boolean get() = tasks.isEmpty() }

data class Ihg3Leg(
    val id: String,
    val cycleId: String,
    val side: Ihg3Side,
    val level: Int,
    val generation: Int,
    val qty: Double,
    val limitPrice: Double,
    val tpPrice: Double,
    val status: Ihg3LegStatus = Ihg3LegStatus.PLANNED,
    val createdMs: Long,
    val updatedMs: Long = createdMs,
    val fillPrice: Double = 0.0,
    val filledMs: Long = 0L,
    val closePrice: Double = 0.0,
    val closedMs: Long = 0L,
    val entryFee: Double = 0.0,
    val netPnl: Double = 0.0,
    val clientOrderId: String = "",
) {
    val activeEntry: Boolean get() = status == Ihg3LegStatus.PLANNED || status == Ihg3LegStatus.PLACED
    val openPosition: Boolean get() = status == Ihg3LegStatus.FILLED || status == Ihg3LegStatus.TP_PLACED
}

data class Ihg3Round(
    val legId: String,
    val side: Ihg3Side,
    val closePrice: Double,
    val closedMs: Long,
    val netPnl: Double,
)

data class Ihg3Counterfactual(
    val createdMs: Long,
    val side: Ihg3Side,
    val entry: Double,
    val step: Double,
    val reason: String,
    val resolvedMs: Long = 0L,
    val outcome: String = "",
)

data class Ihg3State(
    val schema: Int = IHG3_SCHEMA,
    val botId: String,
    val symbol: String,
    val running: Boolean = false,
    val phase: Ihg3Phase = Ihg3Phase.T4,
    val lastPrice: Double = 0.0,
    val lastPriceMs: Long = 0L,
    val tickError: String = "",
    val direction: Ihg3Direction = Ihg3Direction.MIXED,
    val scenario: String = "ОЖИДАНИЕ",
    val riskBlocks: List<String> = emptyList(),
    val equity: Double,
    val realizedPnl: Double = 0.0,
    val feesPaid: Double = 0.0,
    val fundingPnl: Double = 0.0,
    val floatingPnl: Double = 0.0,
    val marginUsed: Double = 0.0,
    val dayKeyUtc: Long = 0L,
    val dayStartEquity: Double = equity,
    val dayDeals: Int = 0,
    val dayWins: Int = 0,
    val dayNetPnl: Double = 0.0,
    val legs: List<Ihg3Leg> = emptyList(),
    val recentRounds: List<Ihg3Round> = emptyList(),
    val counterfactuals: List<Ihg3Counterfactual> = emptyList(),
    val chartCandles: List<Candle> = emptyList(),
    val anchorL: Double = 0.0,
    val anchorS: Double = 0.0,
    val cycleStartedL: Long = 0L,
    val cycleStartedS: Long = 0L,
    val disasterL: Double = 0.0,
    val disasterS: Double = 0.0,
    val quarantineUntilMs: Long = 0L,
    val stormUntilMs: Long = 0L,
    val lastFundingMs: Long = 0L,
    val farTicksL: Int = 0,
    val farTicksS: Int = 0,
    val lastReanchorL: Long = 0L,
    val lastReanchorS: Long = 0L,
    val generation: Long = 0L,
    val persistError: String = "",
) {
    fun legsOf(side: Ihg3Side) = legs.filter { it.side == side }
    fun activeLegs(side: Ihg3Side) = legsOf(side).filter { it.activeEntry || it.openPosition }
    fun openLegs(side: Ihg3Side) = legsOf(side).filter { it.openPosition }
    fun qty(side: Ihg3Side) = openLegs(side).sumOf { it.qty }
    fun avg(side: Ihg3Side): Double {
        val open = openLegs(side); val q = open.sumOf { it.qty }
        return if (q > 0) open.sumOf { it.fillPrice * it.qty } / q else 0.0
    }
    fun floating(side: Ihg3Side): Double = openLegs(side).sumOf {
        (if (it.side == Ihg3Side.LONG) lastPrice - it.fillPrice else it.fillPrice - lastPrice) * it.qty
    }
    fun totalClosed(): Int = recentRounds.size
    fun netPnl(): Double = realizedPnl
    fun nearestEntryAtr(side: Ihg3Side, atr: Double): Double? {
        if (atr <= 0) return null
        return activeLegs(side).filter { it.activeEntry }.minOfOrNull { abs(it.limitPrice - lastPrice) / atr }
    }
}

fun ihg3ConfigToJson(c: Ihg3Config): JSONObject = JSONObject().apply {
    put("schema", IHG3_SCHEMA); put("id", c.id); put("symbol", c.symbol)
    put("paperMode", c.paperMode); put("paperEquityUsdt", c.paperEquityUsdt)
    put("leverage", c.leverage); put("levels", c.levels); put("legEquityPct", c.legEquityPct)
    put("stepAtrMult", c.stepAtrMult); put("stopAtrMult", c.stopAtrMult)
    put("maxCycleHours", c.maxCycleHours); put("dailyLossPct", c.dailyLossPct)
    put("grossMarginPct", c.grossMarginPct); put("symbolMarginPct", c.symbolMarginPct)
}

fun ihg3ConfigFromJson(o: JSONObject): Ihg3Config {
    require(o.optInt("schema", 0) == IHG3_SCHEMA) { "legacy IHG snapshot rejected" }
    return Ihg3Config(
        id = o.getString("id"), symbol = o.getString("symbol"),
        paperMode = o.optBoolean("paperMode", true), paperEquityUsdt = o.optDouble("paperEquityUsdt", 1000.0),
        leverage = o.optInt("leverage", 5), levels = o.optInt("levels", 4),
        legEquityPct = o.optDouble("legEquityPct", 1.5), stepAtrMult = o.optDouble("stepAtrMult", 1.0),
        stopAtrMult = o.optDouble("stopAtrMult", 1.5), maxCycleHours = o.optInt("maxCycleHours", 24),
        dailyLossPct = o.optDouble("dailyLossPct", 10.0), grossMarginPct = o.optDouble("grossMarginPct", 35.0),
        symbolMarginPct = o.optDouble("symbolMarginPct", 20.0),
    ).normalized()
}

internal fun Ihg3Leg.toJson(): JSONObject = JSONObject().apply {
    put("id", id); put("cycleId", cycleId); put("side", side.name); put("level", level)
    put("generation", generation); put("qty", qty); put("limitPrice", limitPrice); put("tpPrice", tpPrice)
    put("status", status.name); put("createdMs", createdMs); put("updatedMs", updatedMs)
    put("fillPrice", fillPrice); put("filledMs", filledMs); put("closePrice", closePrice)
    put("closedMs", closedMs); put("entryFee", entryFee); put("netPnl", netPnl); put("clientOrderId", clientOrderId)
}

internal fun ihg3LegFromJson(o: JSONObject): Ihg3Leg = Ihg3Leg(
    id = o.getString("id"), cycleId = o.getString("cycleId"), side = Ihg3Side.valueOf(o.getString("side")),
    level = o.getInt("level"), generation = o.optInt("generation"), qty = o.getDouble("qty"),
    limitPrice = o.getDouble("limitPrice"), tpPrice = o.getDouble("tpPrice"),
    status = Ihg3LegStatus.valueOf(o.getString("status")), createdMs = o.getLong("createdMs"),
    updatedMs = o.optLong("updatedMs", o.getLong("createdMs")), fillPrice = o.optDouble("fillPrice"),
    filledMs = o.optLong("filledMs"), closePrice = o.optDouble("closePrice"), closedMs = o.optLong("closedMs"),
    entryFee = o.optDouble("entryFee"), netPnl = o.optDouble("netPnl"), clientOrderId = o.optString("clientOrderId"),
)

fun ihg3StateToJson(s: Ihg3State): String = JSONObject().apply {
    put("schema", IHG3_SCHEMA); put("botId", s.botId); put("symbol", s.symbol); put("running", s.running)
    put("phase", s.phase.name); put("lastPrice", s.lastPrice); put("lastPriceMs", s.lastPriceMs)
    put("direction", s.direction.name); put("scenario", s.scenario); put("riskBlocks", JSONArray(s.riskBlocks))
    put("equity", s.equity); put("realizedPnl", s.realizedPnl); put("feesPaid", s.feesPaid)
    put("fundingPnl", s.fundingPnl); put("dayKeyUtc", s.dayKeyUtc); put("dayStartEquity", s.dayStartEquity)
    put("dayDeals", s.dayDeals); put("dayWins", s.dayWins); put("dayNetPnl", s.dayNetPnl)
    put("legs", JSONArray().also { a -> s.legs.takeLast(160).forEach { a.put(it.toJson()) } })
    put("rounds", JSONArray().also { a -> s.recentRounds.takeLast(80).forEach { r ->
        a.put(JSONObject().apply { put("legId", r.legId); put("side", r.side.name); put("closePrice", r.closePrice)
            put("closedMs", r.closedMs); put("netPnl", r.netPnl) }) } })
    put("anchorL", s.anchorL); put("anchorS", s.anchorS); put("cycleStartedL", s.cycleStartedL)
    put("cycleStartedS", s.cycleStartedS); put("disasterL", s.disasterL); put("disasterS", s.disasterS)
    put("quarantineUntilMs", s.quarantineUntilMs); put("stormUntilMs", s.stormUntilMs)
    put("lastFundingMs", s.lastFundingMs); put("generation", s.generation)
}.toString()

fun ihg3StateFromJson(raw: String, fallbackEquity: Double = 1000.0): Ihg3State {
    val o = JSONObject(raw)
    require(o.optInt("schema", 0) == IHG3_SCHEMA) { "legacy IHG snapshot rejected" }
    val la = o.optJSONArray("legs") ?: JSONArray()
    val ra = o.optJSONArray("rounds") ?: JSONArray()
    return Ihg3State(
        botId = o.getString("botId"), symbol = o.getString("symbol"), running = o.optBoolean("running"),
        phase = runCatching { Ihg3Phase.valueOf(o.optString("phase")) }.getOrDefault(Ihg3Phase.T4),
        lastPrice = o.optDouble("lastPrice"), lastPriceMs = o.optLong("lastPriceMs"),
        direction = runCatching { Ihg3Direction.valueOf(o.optString("direction")) }.getOrDefault(Ihg3Direction.MIXED),
        scenario = o.optString("scenario", "ОЖИДАНИЕ"),
        riskBlocks = (o.optJSONArray("riskBlocks") ?: JSONArray()).let { a -> (0 until a.length()).map { a.getString(it) } },
        equity = o.optDouble("equity", fallbackEquity), realizedPnl = o.optDouble("realizedPnl"),
        feesPaid = o.optDouble("feesPaid"), fundingPnl = o.optDouble("fundingPnl"),
        dayKeyUtc = o.optLong("dayKeyUtc"), dayStartEquity = o.optDouble("dayStartEquity", fallbackEquity),
        dayDeals = o.optInt("dayDeals"), dayWins = o.optInt("dayWins"), dayNetPnl = o.optDouble("dayNetPnl"),
        legs = (0 until la.length()).map { ihg3LegFromJson(la.getJSONObject(it)) },
        recentRounds = (0 until ra.length()).map { i -> ra.getJSONObject(i).let { r -> Ihg3Round(
            r.getString("legId"), Ihg3Side.valueOf(r.getString("side")), r.getDouble("closePrice"),
            r.getLong("closedMs"), r.getDouble("netPnl")) } },
        anchorL = o.optDouble("anchorL"), anchorS = o.optDouble("anchorS"),
        cycleStartedL = o.optLong("cycleStartedL"), cycleStartedS = o.optLong("cycleStartedS"),
        disasterL = o.optDouble("disasterL"), disasterS = o.optDouble("disasterS"),
        quarantineUntilMs = o.optLong("quarantineUntilMs"), stormUntilMs = o.optLong("stormUntilMs"),
        lastFundingMs = o.optLong("lastFundingMs"), generation = o.optLong("generation"),
    )
}
