package com.cryptobot.app.engine

import com.cryptobot.app.data.Candle
import com.cryptobot.app.data.candlesFromJson
import com.cryptobot.app.data.candlesToJson
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

/** IHG: GCX-style фиксированная сетка для новых сессий; прежний контур только до flat открытого риска. */
const val IHG3_CONFIG_SCHEMA = 1
const val IHG3_SCHEMA = 3
const val IHG3_ALGORITHM = "FLOATING_LOG_GRID_DELTA_HEDGE"
const val IHG3_GCX_ALGORITHM = "GCX_FIXED_GRID_NO_HEDGE_V1"
const val IHG3_LEGACY_ALGORITHM = "FIXED_HEDGE_GRID_LOCK"
const val IHG3_MAKER = 0.0002
const val IHG3_TAKER = 0.00055
/** Эпоха аналитики IHG; бухгалтерский realized/fees/funding и открытый риск не сбрасываются. */
const val IHG3_STATISTICS_EPOCH = 1

enum class Ihg3Side { LONG, SHORT }
enum class Ihg3Direction { LONG, SHORT, MIXED }
enum class Ihg3Governor { TREND_LONG, TREND_SHORT, RANGE_CONFIRMED, TRANSITION }
enum class Ihg3Phase { T0, T1, T2, T3, T4 }
enum class Ihg3LegStatus { PLANNED, PLACED, FILLED, TP_PLACED, CLOSED, CANCELLED }
enum class Ihg3RunnerStatus { WAIT_CLOSE, WAIT_RETEST, OPEN }
enum class Ihg3TradeEventType {
    ENTRY, ADD, BASKET_TP, INVALIDATION, DISASTER, TIMEOUT,
    LOCK_ENTRY, LOCK_TP, BASKET_CLOSE, MANUAL_CLOSE,
}
enum class Ihg3ScenarioCode {
    TREND_LONG, TREND_SHORT, RANGE_CONFIRMED, TRANSITION,
    LONG_TO_SHORT, SHORT_TO_LONG, STORM_CLIMAX, THIN_LIQUIDITY,
    FUNDING_EXTREME, GAP_DISASTER, RESTORE_RECOVERY, STAGNATION_TIMEOUT,
    EXPOSURE_HEDGE_LIMIT, ORDER_REJECTION,
}

data class Ihg3Config(
    val id: String,
    val symbol: String,
    val paperMode: Boolean = true,
    val paperEquityUsdt: Double = 1000.0,
    /** >0 = прямая маржа одной ноги; 0 = совместимый расчёт paperEquity/(2N). */
    val marginPerLegUsdt: Double = 0.0,
    /** Альтернативный размер ноги в базовой монете; имеет приоритет над маржой. */
    val baseQtyPerLeg: Double = 0.0,
    /** Автоматически только уменьшает ногу до утверждённого maxLoss; лимит никогда не повышает. */
    val autoRiskSizing: Boolean = true,
    val leverage: Int = 5,
    val levels: Int = Ihg3Grid.DEFAULT_LEVELS,
    // Транспортное legacy-поле для старого UI; торговый риск задан campaignRiskPct.
    val legEquityPct: Double = 0.25,
    val stepAtrMult: Double = 0.5,
    val stopAtrMult: Double = 1.5,
    val tpAtrMult: Double = 1.0,
    val maxCycleHours: Int = 24,
    val dailyLossPct: Double = 1.0,
    val grossMarginPct: Double = 35.0,
    val symbolMarginPct: Double = 20.0,
    val campaignRiskPct: Double = 0.25,
    val runnerRiskShare: Double = 0.30,
    /** 0 = прежний sizing по R; >0 = минимальный чистый TP каждой grid-ноги. */
    val gridTargetNetTpUsdt: Double = 0.0,
    /** Фиксированный шаг сетки в процентах от P0; минимум как в Python — 0,3%. */
    val gridStepPct: Double = 0.5,
    /** Цель положительного закрытия всей корзины, % от выделенной маржи. */
    val basketTargetPct: Double = 0.5,
    val gridMode: String = "NEUTRAL",
    /** AUTO направления: локальные закрытые 1H/4H; смена сессии только на flat. */
    val directionAuto: Boolean = false,
    val bandAtrMult: Double = 2.0,
    val breakoutAtrMult: Double = 0.5,
    val activationPrice: Double = 0.0,
    val maxLossUsdt: Double = 100.0,
    val closeOnStop: Boolean = false,
    val gridSpacing: String = "LOG",
    /** OFF = исходный диапазон; FLAT_ONLY = перенос только без открытых позиций. */
    val followMode: String = "FLAT_ONLY",
    val followUpLimit: Double = 0.0,
    val followDownLimit: Double = 0.0,
    val trailingExit: Boolean = false,
    val trailingPct: Double = 0.5,
    val reinvest: Boolean = false,
    val campaignTakeProfitUsdt: Double = 0.0,
    val maxDrawdownUsdt: Double = 0.0,
    val stopAbovePrice: Double = 0.0,
    val stopBelowPrice: Double = 0.0,
    val stopInNeutral: Boolean = false,
    /** GCX = новая фиксированная сетка; LEGACY = только сохранение прежней открытой сессии. */
    val gridStyle: String = "LEGACY",
    val algorithm: String = IHG3_ALGORITHM,
) {
    fun normalized(): Ihg3Config = copy(
        symbol = symbol.trim().uppercase(),
        paperEquityUsdt = paperEquityUsdt.coerceIn(100.0, 10_000_000.0),
        marginPerLegUsdt = marginPerLegUsdt.coerceIn(0.0, 10_000_000.0),
        baseQtyPerLeg = baseQtyPerLeg.coerceIn(0.0, 1_000_000_000.0),
        // Внутреннего потолка 25x больше нет: PanelServer сверяет leverageFilter Bybit.
        leverage = leverage.coerceAtLeast(1), levels = levels.coerceIn(2, 20),
        legEquityPct = legEquityPct.coerceIn(0.1, 10.0),
        stepAtrMult = stepAtrMult.coerceIn(0.2, 5.0),
        stopAtrMult = stopAtrMult.coerceIn(0.5, 10.0),
        tpAtrMult = tpAtrMult.coerceIn(0.2, 3.0),
        maxCycleHours = maxCycleHours.coerceIn(1, 168),
        dailyLossPct = dailyLossPct.coerceIn(0.1, 50.0),
        grossMarginPct = grossMarginPct.coerceIn(5.0, 90.0),
        symbolMarginPct = symbolMarginPct.coerceIn(5.0, grossMarginPct),
        campaignRiskPct = campaignRiskPct.coerceIn(0.05, 100.0),
        runnerRiskShare = runnerRiskShare.coerceIn(0.1, 0.5),
        gridTargetNetTpUsdt = gridTargetNetTpUsdt.coerceIn(0.0, 1_000_000.0),
        gridStepPct = gridStepPct.coerceIn(0.3, 20.0),
        basketTargetPct = basketTargetPct.coerceIn(0.01, 20.0),
        gridMode = gridMode.uppercase().let { if (it in setOf("NEUTRAL", "LONG", "SHORT")) it else "NEUTRAL" },
        bandAtrMult = bandAtrMult.coerceIn(0.1, 5.0), breakoutAtrMult = breakoutAtrMult.coerceIn(0.1, 2.0),
        activationPrice = activationPrice.coerceAtLeast(0.0), maxLossUsdt = maxLossUsdt.coerceIn(1.0, 1_000_000.0),
        gridSpacing = gridSpacing.uppercase().let { if (it in setOf("LOG", "LINEAR")) it else "LOG" },
        followMode = followMode.uppercase().let { if (it in setOf("OFF", "FLAT_ONLY")) it else "FLAT_ONLY" },
        followUpLimit = followUpLimit.coerceAtLeast(0.0), followDownLimit = followDownLimit.coerceAtLeast(0.0),
        trailingPct = trailingPct.coerceIn(0.05, 20.0), reinvest = reinvest,
        campaignTakeProfitUsdt = campaignTakeProfitUsdt.coerceIn(0.0, 1_000_000.0),
        maxDrawdownUsdt = maxDrawdownUsdt.coerceIn(0.0, 1_000_000.0),
        stopAbovePrice = stopAbovePrice.coerceAtLeast(0.0), stopBelowPrice = stopBelowPrice.coerceAtLeast(0.0),
        gridStyle = gridStyle.uppercase().let { if (it == "GCX") "GCX" else "LEGACY" },
        algorithm = if (gridStyle.uppercase() == "GCX") IHG3_GCX_ALGORITHM else IHG3_ALGORITHM,
    )
}

/** Единственный верхний предел плеча — публичное правило конкретного инструмента Bybit. */
fun ihgLeverageError(requested: Int, exchangeMax: Int?): String? = when {
    requested < 1 -> "плечо должно быть целым числом не меньше 1"
    exchangeMax == null || exchangeMax < 1 -> "не удалось проверить максимум плеча Bybit; сохранение отклонено"
    requested > exchangeMax -> "плечо ${requested}× выше максимума Bybit ${exchangeMax}× для этого инструмента"
    else -> null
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
    val markPrice: Double = 0.0,
    val rules: Ihg3Rules? = null,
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

/** Числовая граница ядра: повреждённый REST-снимок не должен менять торговое состояние. */
fun Ihg3Snapshot.hasFiniteMarketData(): Boolean {
    if (!listOf(price, markPrice, fundingRate8h, turnover24h, bid, ask, bookDepthUsdt).all { it.isFinite() }) return false
    if (rules?.let { it.tickSize <= 0 || it.qtyStep <= 0 || it.minQty <= 0 } == true) return false
    return listOf(candles1m, candles15m, candles1h, candles4h).all { series ->
        series.all { c -> listOf(c.open, c.high, c.low, c.close, c.volume).all { it.isFinite() } }
    }
}

fun ihg3SnapshotToJson(s: Ihg3Snapshot): JSONObject = JSONObject().apply {
    put("botId", s.botId); put("symbol", s.symbol); put("price", s.price); put("priceAtMs", s.priceAtMs)
    put("markPrice", s.markPrice)
    s.rules?.let { r -> put("rules", JSONObject().apply {
        put("tickSize", r.tickSize); put("qtyStep", r.qtyStep); put("minQty", r.minQty); put("minNotional", r.minNotional)
    }) }
    put("fundingRate8h", s.fundingRate8h); put("nextFundingMs", s.nextFundingMs)
    put("turnover24h", s.turnover24h); put("bid", s.bid); put("ask", s.ask)
    put("bookDepthUsdt", s.bookDepthUsdt); put("bookAtMs", s.bookAtMs)
    put("candles1m", candlesToJson(s.candles1m)); put("candles15m", candlesToJson(s.candles15m))
    put("candles1h", candlesToJson(s.candles1h)); put("candles4h", candlesToJson(s.candles4h))
}

fun ihg3SnapshotFromJson(o: JSONObject): Ihg3Snapshot = Ihg3Snapshot(
    botId = o.getString("botId"), symbol = o.getString("symbol"),
    price = o.optDouble("price"), priceAtMs = o.optLong("priceAtMs"),
    markPrice = o.finiteDouble("markPrice"),
    rules = o.optJSONObject("rules")?.let { r -> Ihg3Rules(
        tickSize = r.finiteDouble("tickSize"), qtyStep = r.finiteDouble("qtyStep"),
        minQty = r.finiteDouble("minQty"), minNotional = r.finiteDouble("minNotional")) },
    fundingRate8h = o.optDouble("fundingRate8h"), nextFundingMs = o.optLong("nextFundingMs"),
    turnover24h = o.optDouble("turnover24h"), bid = o.optDouble("bid"), ask = o.optDouble("ask"),
    bookDepthUsdt = o.optDouble("bookDepthUsdt"), bookAtMs = o.optLong("bookAtMs"),
    candles1m = candlesFromJson(o.optJSONArray("candles1m")),
    candles15m = candlesFromJson(o.optJSONArray("candles15m")),
    candles1h = candlesFromJson(o.optJSONArray("candles1h")),
    candles4h = candlesFromJson(o.optJSONArray("candles4h")),
)

data class Ihg3ScanTask(
    val botId: String,
    val symbol: String,
    val phase: Ihg3Phase,
    val revision: Long = 1L,
) {
    val pricePeriodMs: Long get() = if (phase == Ihg3Phase.T4) 0L else 2_000L
    val candle1mPeriodMs: Long get() = if (phase == Ihg3Phase.T4) 0L else 10_000L
    val bookPeriodMs: Long get() = when (phase) {
        Ihg3Phase.T0 -> 15_000L; Ihg3Phase.T1 -> 30_000L; Ihg3Phase.T2 -> 60_000L; else -> 0L
    }
    val description: String get() = when (phase) {
        Ihg3Phase.T0, Ihg3Phase.T1, Ihg3Phase.T2, Ihg3Phase.T3 ->
            "тикер last/mark 2с · 1м 10с · правила инструмента · старшие ТФ по закрытию"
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

fun ihg3ScanStatusToJson(s: Ihg3ScanStatus): JSONObject = JSONObject().apply {
    put("botId", s.task.botId); put("symbol", s.task.symbol); put("phase", s.task.phase.name)
    put("revision", s.task.revision); put("inFlight", s.inFlight)
    put("lastSuccessMs", s.lastSuccessMs); put("lastError", s.lastError); put("requests", s.requests)
}

fun ihg3ScanStatusFromJson(o: JSONObject): Ihg3ScanStatus {
    val task = Ihg3ScanTask(o.getString("botId"), o.getString("symbol"),
        runCatching { Ihg3Phase.valueOf(o.optString("phase")) }.getOrDefault(Ihg3Phase.T4),
        o.optLong("revision", 1L))
    return Ihg3ScanStatus(task, o.optBoolean("inFlight"), o.optLong("lastSuccessMs"),
        o.optString("lastError"), o.optLong("requests"))
}

/** Нога — история pending/fill/fee; tpPrice сохранён только для чтения legacy JSON. */
data class Ihg3Leg(
    val id: String,
    val cycleId: String,
    val side: Ihg3Side,
    val level: Int,
    val generation: Int,
    val qty: Double,
    val limitPrice: Double,
    val tpPrice: Double = 0.0,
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
    val mfePrice: Double = 0.0,
    val maePrice: Double = 0.0,
    val riskUsdt: Double = 0.0,
    val trailingArmed: Boolean = false,
    val trailingExtreme: Double = 0.0,
    val trailingStopPrice: Double = 0.0,
    /** Стартовый marketable уровень LONG/SHORT GCX: исполнение и комиссия taker. */
    val gcxInitial: Boolean = false,
) {
    val activeEntry: Boolean get() = status == Ihg3LegStatus.PLANNED || status == Ihg3LegStatus.PLACED
    val openPosition: Boolean get() = status == Ihg3LegStatus.FILLED || status == Ihg3LegStatus.TP_PLACED
    val isLock: Boolean get() = level == Ihg3Grid.LOCK_LEVEL
}

/** Атрибуция результата — завершённая корзина, а не отдельная нога. */
data class Ihg3Round(
    val legId: String,
    val side: Ihg3Side,
    val closePrice: Double,
    val closedMs: Long,
    val netPnl: Double,
    val qty: Double = 0.0,
    val entryFees: Double = 0.0,
    val fundingPnl: Double = 0.0,
    val exitFee: Double = 0.0,
    val reason: String = "",
    val cycleId: String = "",
    val component: String = "GRID",
    val openedMs: Long = 0L,
    val grossPnl: Double = 0.0,
    val mfeUsdt: Double = 0.0,
    val maeUsdt: Double = 0.0,
    val riskUsdt: Double = 0.0,
)

data class Ihg3TradeEvent(
    val id: String,
    val side: Ihg3Side,
    val type: Ihg3TradeEventType,
    val price: Double,
    val qty: Double,
    val atMs: Long,
    val level: Int = -1,
    val netPnl: Double = 0.0,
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

data class Ihg3Runner(
    val side: Ihg3Side,
    val cycleId: String,
    val status: Ihg3RunnerStatus,
    val boundary: Double,
    val step: Double,
    val qty: Double = 0.0,
    val entryPrice: Double = 0.0,
    val stopPrice: Double = 0.0,
    val extremePrice: Double = 0.0,
    val createdMs: Long,
    val openedMs: Long = 0L,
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
    val governor: Ihg3Governor = Ihg3Governor.TRANSITION,
    val scenario: String = "MIXED / TRANSITION",
    val scenarioCode: Ihg3ScenarioCode = Ihg3ScenarioCode.TRANSITION,
    val riskBlocks: List<String> = emptyList(),
    val equity: Double,
    val realizedPnl: Double = 0.0,
    val feesPaid: Double = 0.0,
    val fundingPnl: Double = 0.0,
    val fundingL: Double = 0.0,
    val fundingS: Double = 0.0,
    val floatingPnl: Double = 0.0,
    val marginUsed: Double = 0.0,
    val dayKeyUtc: Long = 0L,
    val dayStartEquity: Double = equity,
    val dayDeals: Int = 0,
    val dayWins: Int = 0,
    val dayNetPnl: Double = 0.0,
    val legs: List<Ihg3Leg> = emptyList(),
    val recentRounds: List<Ihg3Round> = emptyList(),
    val tradeEvents: List<Ihg3TradeEvent> = emptyList(),
    val counterfactuals: List<Ihg3Counterfactual> = emptyList(),
    val chartCandles: List<Candle> = emptyList(),
    val anchorL: Double = 0.0,
    val anchorS: Double = 0.0,
    val cycleStartedL: Long = 0L,
    val cycleStartedS: Long = 0L,
    // vc417 (п.3): метрика стазиса — накопленное время TRANSITION / наблюдаемое окно.
    val transitionMs: Long = 0L,
    val governorSinceMs: Long = 0L,
    val stasisWindowStartMs: Long = 0L,
    val disasterL: Double = 0.0,
    val disasterS: Double = 0.0,
    val breakevenL: Double = 0.0,
    val breakevenS: Double = 0.0,
    val takeProfitL: Double = 0.0,
    val takeProfitS: Double = 0.0,
    val takeProfitNetL: Double = 0.0,
    val takeProfitNetS: Double = 0.0,
    val tpVersionL: Long = 0L,
    val tpVersionS: Long = 0L,
    val quarantineUntilMs: Long = 0L,
    val stormUntilMs: Long = 0L,
    val lastFundingMs: Long = 0L,
    val farTicksL: Int = 0,
    val farTicksS: Int = 0,
    val lastReanchorL: Long = 0L,
    val lastReanchorS: Long = 0L,
    val generation: Long = 0L,
    val migrationNote: String = "",
    val persistError: String = "",
    val algorithm: String = IHG3_ALGORITHM,
    val advisorScore: Int = 0,
    val advisorAdx: Double = 0.0,
    val advisorBull: Int = 0,
    val advisorBear: Int = 0,
    val runner: Ihg3Runner? = null,
    // Параметры сессии фиксируются при P0 и не пересчитываются на открытом риске.
    val sessionQty: Double = 0.0,
    val sessionLevels: Int = 0,
    val sessionStepPct: Double = 0.0,
    val sessionMargin: Double = 0.0,
    val sessionLeverage: Int = 0,
    val sessionStartedMs: Long = 0L,
    val basketBaseRealized: Double = 0.0,
    val knifeUntilMs: Long = 0L,
    val breachSinceMs: Long = 0L,
    val lockSide: Ihg3Side? = null,
    val lockEntry: Double = 0.0,
    val lockPeakPct: Double = 0.0,
    val lockArmed: Boolean = false,
    val gridMode: String = "NEUTRAL",
    val bandCenter: Double = 0.0,
    val bandAtr: Double = 0.0,
    val lastBandMs: Long = 0L,
    val stable15m: Int = 0,
    val lastHedgeUnwindMs: Long = 0L,
    val recoveryLegacy: Boolean = false,
    val stopping: Boolean = false,
    // Снимок параметров и риск-план неизменны до естественного flat.
    val sessionConfigJson: String = "",
    val sessionLegMargin: Double = 0.0,
    val sessionBaseQty: Double = 0.0,
    val riskLongUsdt: Double = 0.0,
    val riskShortUsdt: Double = 0.0,
    val riskBudgetLongUsdt: Double = 0.0,
    val riskBudgetShortUsdt: Double = 0.0,
    val allowedLongLevels: List<Int> = emptyList(),
    val allowedShortLevels: List<Int> = emptyList(),
    val riskSizingNote: String = "",
    val campaignPeakPnl: Double = 0.0,
    val basketBaseRoundCount: Int = 0,
    val reinvestCreditUsdt: Double = 0.0,
    val statisticsEpoch: Int = IHG3_STATISTICS_EPOCH,
    val statisticsBaseRealized: Double = 0.0,
    val statisticsBaseFeesPaid: Double = 0.0,
    val statisticsBaseFundingPnl: Double = 0.0,
    val statisticsResetMs: Long = 0L,
    /** Целевой AUTO-режим; фактический gridMode открытой сессии неизменен до flat. */
    val autoTargetMode: String = "",
    val autoEntriesAllowed: Boolean = true,
    val autoDirectionReason: String = "",
    /** Стартовая GCX-позиция создаётся один раз на сессию, а не заново после каждого flat. */
    val gcxInitialized: Boolean = false,
) {
    fun legsOf(side: Ihg3Side) = legs.filter { it.side == side }
    fun activeLegs(side: Ihg3Side) = legsOf(side).filter { it.activeEntry || it.openPosition }
    fun openLegs(side: Ihg3Side) = legsOf(side).filter { it.openPosition }
    fun openGridLegs(side: Ihg3Side) = openLegs(side).filter { !it.isLock }
    fun openLockLeg(side: Ihg3Side) = openLegs(side).firstOrNull { it.isLock }
    fun qty(side: Ihg3Side) = openLegs(side).sumOf { it.qty }
    fun gridQty(side: Ihg3Side) = openGridLegs(side).sumOf { it.qty }
    fun basketRealized(): Double = realizedPnl - basketBaseRealized
    fun basketRounds(): List<Ihg3Round> = recentRounds.drop(basketBaseRoundCount.coerceIn(0, recentRounds.size))

    /** vc417 (п.3): доля времени TRANSITION (стазис) за наблюдаемое окно, 0..1. */
    fun stasisRatio(nowMs: Long): Double {
        val window = nowMs - stasisWindowStartMs
        if (window <= 0L) return 0.0
        return (transitionMs.toDouble() / window).coerceIn(0.0, 1.0)
    }
    fun avg(side: Ihg3Side): Double {
        val open = openLegs(side); val q = open.sumOf { it.qty }
        return if (q > 0) open.sumOf { it.fillPrice * it.qty } / q else 0.0
    }
    fun floating(side: Ihg3Side): Double = openLegs(side).sumOf {
        (if (it.side == Ihg3Side.LONG) lastPrice - it.fillPrice else it.fillPrice - lastPrice) * it.qty
    }
    fun funding(side: Ihg3Side) = if (side == Ihg3Side.LONG) fundingL else fundingS
    fun breakeven(side: Ihg3Side) = if (side == Ihg3Side.LONG) breakevenL else breakevenS
    fun takeProfit(side: Ihg3Side) = if (side == Ihg3Side.LONG) takeProfitL else takeProfitS
    fun takeProfitNet(side: Ihg3Side) = if (side == Ihg3Side.LONG) takeProfitNetL else takeProfitNetS
    fun tpVersion(side: Ihg3Side) = if (side == Ihg3Side.LONG) tpVersionL else tpVersionS
    fun grossExposure(price: Double = lastPrice): Double = Ihg3Side.entries.sumOf { qty(it) * price }
    fun netExposure(price: Double = lastPrice): Double = (qty(Ihg3Side.LONG) - qty(Ihg3Side.SHORT)) * price
    fun equityDelta(): Double = realizedPnl + floatingPnl
    fun totalClosed(): Int = recentRounds.size
    fun netPnl(): Double = statisticsRealizedPnl()
    fun statisticsRealizedPnl(): Double = realizedPnl - statisticsBaseRealized
    fun statisticsFeesPaid(): Double = feesPaid - statisticsBaseFeesPaid
    fun statisticsFundingPnl(): Double = fundingPnl - statisticsBaseFundingPnl
    fun nearestEntryAtr(side: Ihg3Side, atr: Double): Double? {
        if (atr <= 0) return null
        return activeLegs(side).filter { it.activeEntry }.minOfOrNull { abs(it.limitPrice - lastPrice) / atr }
    }
}

/** Очищает аналитику, сохраняя сырой учёт, дневной риск и все активные/открытые ноги. */
fun Ihg3State.clearedStatistics(nowMs: Long): Ihg3State = copy(
    statisticsEpoch = IHG3_STATISTICS_EPOCH,
    statisticsBaseRealized = realizedPnl,
    statisticsBaseFeesPaid = feesPaid,
    statisticsBaseFundingPnl = fundingPnl,
    statisticsResetMs = nowMs,
    recentRounds = emptyList(),
    tradeEvents = emptyList(),
    counterfactuals = emptyList(),
    legs = legs.filter { it.activeEntry || it.openPosition },
    basketBaseRoundCount = 0,
    dayDeals = 0,
    dayWins = 0,
)

/** Restore-граница: отсутствующие, текстовые NaN/Infinity и повреждённые числа получают безопасный fallback. */
private fun JSONObject.finiteDouble(key: String, fallback: Double = 0.0): Double {
    val safeFallback = fallback.takeIf { it.isFinite() } ?: 0.0
    return optDouble(key, safeFallback).takeIf { it.isFinite() } ?: safeFallback
}

fun ihg3ConfigToJson(c: Ihg3Config): JSONObject = JSONObject().apply {
    put("schema", IHG3_CONFIG_SCHEMA); put("id", c.id); put("symbol", c.symbol)
    put("paperMode", c.paperMode); put("paperEquityUsdt", c.paperEquityUsdt)
    put("marginPerLegUsdt", c.marginPerLegUsdt); put("baseQtyPerLeg", c.baseQtyPerLeg)
    put("autoRiskSizing", c.autoRiskSizing)
    put("leverage", c.leverage); put("levels", c.levels); put("legEquityPct", c.legEquityPct)
    put("stepAtrMult", c.stepAtrMult); put("stopAtrMult", c.stopAtrMult)
    put("tpAtrMult", c.tpAtrMult)
    put("maxCycleHours", c.maxCycleHours); put("dailyLossPct", c.dailyLossPct)
    put("grossMarginPct", c.grossMarginPct); put("symbolMarginPct", c.symbolMarginPct)
    put("campaignRiskPct", c.campaignRiskPct); put("runnerRiskShare", c.runnerRiskShare)
    put("gridTargetNetTpUsdt", c.gridTargetNetTpUsdt)
    put("gridStepPct", c.gridStepPct); put("basketTargetPct", c.basketTargetPct)
    put("gridMode", c.gridMode); put("directionAuto", c.directionAuto)
    put("bandAtrMult", c.bandAtrMult); put("breakoutAtrMult", c.breakoutAtrMult)
    put("activationPrice", c.activationPrice); put("maxLossUsdt", c.maxLossUsdt); put("closeOnStop", c.closeOnStop)
    put("gridSpacing", c.gridSpacing); put("followMode", c.followMode)
    put("followUpLimit", c.followUpLimit); put("followDownLimit", c.followDownLimit)
    put("trailingExit", c.trailingExit); put("trailingPct", c.trailingPct); put("reinvest", c.reinvest)
    put("campaignTakeProfitUsdt", c.campaignTakeProfitUsdt); put("maxDrawdownUsdt", c.maxDrawdownUsdt)
    put("stopAbovePrice", c.stopAbovePrice); put("stopBelowPrice", c.stopBelowPrice); put("stopInNeutral", c.stopInNeutral)
    put("gridStyle", c.gridStyle)
    put("algorithm", c.algorithm)
}

fun ihg3ConfigFromJson(o: JSONObject, defaultGridStyle: String = "GCX"): Ihg3Config {
    require(o.optInt("schema", 0) == IHG3_CONFIG_SCHEMA) { "legacy IHG config rejected" }
    return Ihg3Config(
        id = o.getString("id"), symbol = o.getString("symbol"),
        paperMode = o.optBoolean("paperMode", true), paperEquityUsdt = o.finiteDouble("paperEquityUsdt", 1000.0),
        marginPerLegUsdt = o.finiteDouble("marginPerLegUsdt", 0.0),
        baseQtyPerLeg = o.finiteDouble("baseQtyPerLeg", 0.0), autoRiskSizing = o.optBoolean("autoRiskSizing", true),
        leverage = o.optInt("leverage", 5), levels = o.optInt("levels", 3),
        legEquityPct = o.finiteDouble("legEquityPct", 0.25), stepAtrMult = o.finiteDouble("stepAtrMult", 0.5),
        stopAtrMult = o.finiteDouble("stopAtrMult", 1.5), tpAtrMult = o.finiteDouble("tpAtrMult", 1.0),
        maxCycleHours = o.optInt("maxCycleHours", 24),
        dailyLossPct = o.finiteDouble("dailyLossPct", 1.0), grossMarginPct = o.finiteDouble("grossMarginPct", 35.0),
        symbolMarginPct = o.finiteDouble("symbolMarginPct", 20.0),
        campaignRiskPct = o.finiteDouble("campaignRiskPct", 0.25),
        runnerRiskShare = o.finiteDouble("runnerRiskShare", 0.30),
        gridTargetNetTpUsdt = o.finiteDouble("gridTargetNetTpUsdt", 0.0),
        gridStepPct = o.finiteDouble("gridStepPct", 0.5),
        basketTargetPct = o.finiteDouble("basketTargetPct", 0.5),
        gridMode = o.optString("gridMode", "NEUTRAL"), directionAuto = o.optBoolean("directionAuto", false),
        bandAtrMult = o.finiteDouble("bandAtrMult", 2.0),
        breakoutAtrMult = o.finiteDouble("breakoutAtrMult", 0.5), activationPrice = o.finiteDouble("activationPrice", 0.0),
        maxLossUsdt = o.finiteDouble("maxLossUsdt", 100.0), closeOnStop = o.optBoolean("closeOnStop", false),
        gridSpacing = o.optString("gridSpacing", "LOG"), followMode = o.optString("followMode", "FLAT_ONLY"),
        followUpLimit = o.finiteDouble("followUpLimit", 0.0), followDownLimit = o.finiteDouble("followDownLimit", 0.0),
        trailingExit = o.optBoolean("trailingExit", false), trailingPct = o.finiteDouble("trailingPct", 0.5),
        reinvest = o.optBoolean("reinvest", false),
        campaignTakeProfitUsdt = o.finiteDouble("campaignTakeProfitUsdt", 0.0),
        maxDrawdownUsdt = o.finiteDouble("maxDrawdownUsdt", 0.0),
        stopAbovePrice = o.finiteDouble("stopAbovePrice", 0.0), stopBelowPrice = o.finiteDouble("stopBelowPrice", 0.0),
        stopInNeutral = o.optBoolean("stopInNeutral", false),
        gridStyle = o.optString("gridStyle", defaultGridStyle),
        algorithm = o.optString("algorithm", ""),
    ).normalized()
}

fun Ihg3Leg.toJson(): JSONObject = JSONObject().apply {
    put("id", id); put("cycleId", cycleId); put("side", side.name); put("level", level)
    put("generation", generation); put("qty", qty); put("limitPrice", limitPrice); put("tpPrice", tpPrice)
    put("status", status.name); put("createdMs", createdMs); put("updatedMs", updatedMs)
    put("fillPrice", fillPrice); put("filledMs", filledMs); put("closePrice", closePrice)
    put("closedMs", closedMs); put("entryFee", entryFee); put("netPnl", netPnl); put("clientOrderId", clientOrderId)
    put("mfePrice", mfePrice); put("maePrice", maePrice); put("riskUsdt", riskUsdt)
    put("trailingArmed", trailingArmed); put("trailingExtreme", trailingExtreme); put("trailingStopPrice", trailingStopPrice)
    put("gcxInitial", gcxInitial)
}

fun ihg3LegFromJson(o: JSONObject): Ihg3Leg = Ihg3Leg(
    id = o.getString("id"), cycleId = o.getString("cycleId"), side = Ihg3Side.valueOf(o.getString("side")),
    level = o.getInt("level"), generation = o.optInt("generation"), qty = o.finiteDouble("qty"),
    limitPrice = o.finiteDouble("limitPrice"), tpPrice = o.finiteDouble("tpPrice"),
    status = Ihg3LegStatus.valueOf(o.getString("status")), createdMs = o.getLong("createdMs"),
    updatedMs = o.optLong("updatedMs", o.getLong("createdMs")), fillPrice = o.finiteDouble("fillPrice"),
    filledMs = o.optLong("filledMs"), closePrice = o.finiteDouble("closePrice"), closedMs = o.optLong("closedMs"),
    entryFee = o.finiteDouble("entryFee"), netPnl = o.finiteDouble("netPnl"), clientOrderId = o.optString("clientOrderId"),
    mfePrice = o.finiteDouble("mfePrice"), maePrice = o.finiteDouble("maePrice"), riskUsdt = o.finiteDouble("riskUsdt"),
    trailingArmed = o.optBoolean("trailingArmed", false), trailingExtreme = o.finiteDouble("trailingExtreme"),
    trailingStopPrice = o.finiteDouble("trailingStopPrice"),
    gcxInitial = o.optBoolean("gcxInitial", false),
)

private fun Ihg3Round.toJson(): JSONObject = JSONObject().apply {
    put("legId", legId); put("side", side.name); put("closePrice", closePrice); put("closedMs", closedMs)
    put("netPnl", netPnl); put("qty", qty); put("entryFees", entryFees); put("fundingPnl", fundingPnl)
    put("exitFee", exitFee); put("reason", reason)
    put("cycleId", cycleId); put("component", component); put("openedMs", openedMs)
    put("grossPnl", grossPnl); put("mfeUsdt", mfeUsdt); put("maeUsdt", maeUsdt); put("riskUsdt", riskUsdt)
}

private fun Ihg3TradeEvent.toJson(): JSONObject = JSONObject().apply {
    put("id", id); put("side", side.name); put("type", type.name); put("price", price); put("qty", qty)
    put("atMs", atMs); put("level", level); put("netPnl", netPnl)
}

private fun Ihg3Counterfactual.toJson(): JSONObject = JSONObject().apply {
    put("createdMs", createdMs); put("side", side.name); put("entry", entry); put("step", step)
    put("reason", reason); put("resolvedMs", resolvedMs); put("outcome", outcome)
}

private fun Ihg3Runner.toJson(): JSONObject = JSONObject().apply {
    put("side", side.name); put("cycleId", cycleId); put("status", status.name)
    put("boundary", boundary); put("step", step); put("qty", qty); put("entryPrice", entryPrice)
    put("stopPrice", stopPrice); put("extremePrice", extremePrice)
    put("createdMs", createdMs); put("openedMs", openedMs)
}

private fun ihg3RunnerFromJson(o: JSONObject?): Ihg3Runner? {
    if (o == null) return null
    return runCatching {
        Ihg3Runner(
            side = Ihg3Side.valueOf(o.getString("side")), cycleId = o.getString("cycleId"),
            status = Ihg3RunnerStatus.valueOf(o.getString("status")),
            boundary = o.finiteDouble("boundary"), step = o.finiteDouble("step"), qty = o.finiteDouble("qty"),
            entryPrice = o.finiteDouble("entryPrice"), stopPrice = o.finiteDouble("stopPrice"),
            extremePrice = o.finiteDouble("extremePrice"), createdMs = o.getLong("createdMs"),
            openedMs = o.optLong("openedMs"),
        )
    }.getOrNull()
}

fun ihg3StateToJson(s: Ihg3State): String = JSONObject().apply {
    put("schema", IHG3_SCHEMA); put("botId", s.botId); put("symbol", s.symbol); put("running", s.running)
    put("phase", s.phase.name); put("lastPrice", s.lastPrice); put("lastPriceMs", s.lastPriceMs)
    put("tickError", s.tickError); put("floatingPnl", s.floatingPnl); put("marginUsed", s.marginUsed)
    put("direction", s.direction.name); put("governor", s.governor.name)
    put("scenario", s.scenario); put("scenarioCode", s.scenarioCode.name); put("riskBlocks", JSONArray(s.riskBlocks))
    put("equity", s.equity); put("realizedPnl", s.realizedPnl); put("feesPaid", s.feesPaid)
    put("fundingPnl", s.fundingPnl); put("fundingL", s.fundingL); put("fundingS", s.fundingS)
    put("dayKeyUtc", s.dayKeyUtc); put("dayStartEquity", s.dayStartEquity)
    put("dayDeals", s.dayDeals); put("dayWins", s.dayWins); put("dayNetPnl", s.dayNetPnl)
    put("legs", JSONArray().also { a -> s.legs.takeLast(160).forEach { a.put(it.toJson()) } })
    // Lifetime SIM-эпоха не обрезается при save/restore.
    put("rounds", JSONArray().also { a -> s.recentRounds.forEach { a.put(it.toJson()) } })
    put("events", JSONArray().also { a -> s.tradeEvents.forEach { a.put(it.toJson()) } })
    put("counterfactuals", JSONArray().also { a -> s.counterfactuals.takeLast(80).forEach { a.put(it.toJson()) } })
    put("chartCandles", candlesToJson(s.chartCandles.takeLast(150)))
    put("anchorL", s.anchorL); put("anchorS", s.anchorS); put("cycleStartedL", s.cycleStartedL)
    put("transitionMs", s.transitionMs); put("governorSinceMs", s.governorSinceMs)
    put("stasisWindowStartMs", s.stasisWindowStartMs)
    put("cycleStartedS", s.cycleStartedS); put("disasterL", s.disasterL); put("disasterS", s.disasterS)
    put("breakevenL", s.breakevenL); put("breakevenS", s.breakevenS)
    put("takeProfitL", s.takeProfitL); put("takeProfitS", s.takeProfitS)
    put("takeProfitNetL", s.takeProfitNetL); put("takeProfitNetS", s.takeProfitNetS)
    put("tpVersionL", s.tpVersionL); put("tpVersionS", s.tpVersionS)
    put("quarantineUntilMs", s.quarantineUntilMs); put("stormUntilMs", s.stormUntilMs)
    put("lastFundingMs", s.lastFundingMs); put("generation", s.generation); put("migrationNote", s.migrationNote)
    put("farTicksL", s.farTicksL); put("farTicksS", s.farTicksS)
    put("lastReanchorL", s.lastReanchorL); put("lastReanchorS", s.lastReanchorS)
    put("persistError", s.persistError)
    put("algorithm", s.algorithm); put("advisorScore", s.advisorScore); put("advisorAdx", s.advisorAdx)
    put("advisorBull", s.advisorBull); put("advisorBear", s.advisorBear)
    put("sessionQty", s.sessionQty); put("sessionLevels", s.sessionLevels)
    put("sessionStepPct", s.sessionStepPct); put("sessionMargin", s.sessionMargin)
    put("sessionLeverage", s.sessionLeverage); put("sessionStartedMs", s.sessionStartedMs)
    put("basketBaseRealized", s.basketBaseRealized); put("knifeUntilMs", s.knifeUntilMs)
    put("breachSinceMs", s.breachSinceMs); put("lockSide", s.lockSide?.name ?: JSONObject.NULL)
    put("lockEntry", s.lockEntry); put("lockPeakPct", s.lockPeakPct); put("lockArmed", s.lockArmed)
    put("gridMode", s.gridMode); put("bandCenter", s.bandCenter); put("bandAtr", s.bandAtr)
    put("lastBandMs", s.lastBandMs); put("stable15m", s.stable15m)
    put("lastHedgeUnwindMs", s.lastHedgeUnwindMs); put("recoveryLegacy", s.recoveryLegacy); put("stopping", s.stopping)
    put("sessionConfigJson", s.sessionConfigJson); put("sessionLegMargin", s.sessionLegMargin); put("sessionBaseQty", s.sessionBaseQty)
    put("riskLongUsdt", s.riskLongUsdt); put("riskShortUsdt", s.riskShortUsdt)
    put("riskBudgetLongUsdt", s.riskBudgetLongUsdt); put("riskBudgetShortUsdt", s.riskBudgetShortUsdt)
    put("allowedLongLevels", JSONArray(s.allowedLongLevels)); put("allowedShortLevels", JSONArray(s.allowedShortLevels))
    put("riskSizingNote", s.riskSizingNote); put("campaignPeakPnl", s.campaignPeakPnl)
    put("basketBaseRoundCount", s.basketBaseRoundCount); put("reinvestCreditUsdt", s.reinvestCreditUsdt)
    put("statisticsEpoch", s.statisticsEpoch); put("statisticsBaseRealized", s.statisticsBaseRealized)
    put("statisticsBaseFeesPaid", s.statisticsBaseFeesPaid); put("statisticsBaseFundingPnl", s.statisticsBaseFundingPnl)
    put("statisticsResetMs", s.statisticsResetMs)
    put("autoTargetMode", s.autoTargetMode); put("autoEntriesAllowed", s.autoEntriesAllowed)
    put("autoDirectionReason", s.autoDirectionReason); put("gcxInitialized", s.gcxInitialized)
    put("runner", s.runner?.toJson() ?: JSONObject.NULL)
}.toString()

/** Флаг жизненного цикла читается даже из legacy-снимка, который торговое ядро отклоняет. */
fun ihg3RunningFlag(raw: String): Boolean =
    runCatching { JSONObject(raw).optBoolean("running", false) }.getOrDefault(false)

fun ihg3StateFromJson(raw: String, fallbackEquity: Double = 1000.0): Ihg3State {
    val o = JSONObject(raw)
    val schema = o.optInt("schema", 0)
    require(schema == IHG3_SCHEMA) { "legacy IHG snapshot rejected" }
    val la = o.optJSONArray("legs") ?: JSONArray()
    val ra = o.optJSONArray("rounds") ?: JSONArray()
    val ea = o.optJSONArray("events") ?: JSONArray()
    val ca = o.optJSONArray("counterfactuals") ?: JSONArray()
    val parsed = Ihg3State(
        botId = o.getString("botId"), symbol = o.getString("symbol"), running = o.optBoolean("running"),
        phase = runCatching { Ihg3Phase.valueOf(o.optString("phase")) }.getOrDefault(Ihg3Phase.T4),
        lastPrice = o.finiteDouble("lastPrice"), lastPriceMs = o.optLong("lastPriceMs"),
        tickError = o.optString("tickError"), floatingPnl = o.finiteDouble("floatingPnl"),
        marginUsed = o.finiteDouble("marginUsed"),
        direction = runCatching { Ihg3Direction.valueOf(o.optString("direction")) }.getOrDefault(Ihg3Direction.MIXED),
        governor = runCatching { Ihg3Governor.valueOf(o.optString("governor")) }.getOrDefault(Ihg3Governor.TRANSITION),
        scenario = o.optString("scenario", "MIXED / TRANSITION"),
        scenarioCode = runCatching { Ihg3ScenarioCode.valueOf(o.optString("scenarioCode")) }.getOrDefault(Ihg3ScenarioCode.TRANSITION),
        riskBlocks = (o.optJSONArray("riskBlocks") ?: JSONArray()).let { a -> (0 until a.length()).map { a.getString(it) } },
        equity = o.finiteDouble("equity", fallbackEquity), realizedPnl = o.finiteDouble("realizedPnl"),
        feesPaid = o.finiteDouble("feesPaid"), fundingPnl = o.finiteDouble("fundingPnl"),
        fundingL = o.finiteDouble("fundingL"), fundingS = o.finiteDouble("fundingS"),
        dayKeyUtc = o.optLong("dayKeyUtc"), dayStartEquity = o.finiteDouble("dayStartEquity", fallbackEquity),
        dayDeals = o.optInt("dayDeals"), dayWins = o.optInt("dayWins"), dayNetPnl = o.finiteDouble("dayNetPnl"),
        legs = (0 until la.length()).map { ihg3LegFromJson(la.getJSONObject(it)) },
        recentRounds = (0 until ra.length()).map { i -> ra.getJSONObject(i).let { r ->
            Ihg3Round(r.getString("legId"), Ihg3Side.valueOf(r.getString("side")), r.finiteDouble("closePrice"),
                r.getLong("closedMs"), r.finiteDouble("netPnl"), r.finiteDouble("qty"), r.finiteDouble("entryFees"),
                r.finiteDouble("fundingPnl"), r.finiteDouble("exitFee"), r.optString("reason"),
                cycleId = r.optString("cycleId"), component = r.optString("component", "GRID"),
                openedMs = r.optLong("openedMs"), grossPnl = r.finiteDouble("grossPnl"),
                mfeUsdt = r.finiteDouble("mfeUsdt"), maeUsdt = r.finiteDouble("maeUsdt"),
                riskUsdt = r.finiteDouble("riskUsdt")) } },
        tradeEvents = (0 until ea.length()).map { i -> ea.getJSONObject(i).let { e ->
            Ihg3TradeEvent(e.getString("id"), Ihg3Side.valueOf(e.getString("side")),
                Ihg3TradeEventType.valueOf(e.getString("type")), e.finiteDouble("price"), e.finiteDouble("qty"),
                e.getLong("atMs"), e.optInt("level", -1), e.finiteDouble("netPnl")) } },
        counterfactuals = (0 until ca.length()).map { i -> ca.getJSONObject(i).let { c ->
            Ihg3Counterfactual(c.optLong("createdMs"),
                runCatching { Ihg3Side.valueOf(c.optString("side")) }.getOrDefault(Ihg3Side.LONG),
                c.finiteDouble("entry"), c.finiteDouble("step"), c.optString("reason"),
                c.optLong("resolvedMs"), c.optString("outcome")) } },
        chartCandles = candlesFromJson(o.optJSONArray("chartCandles")),
        anchorL = o.finiteDouble("anchorL"), anchorS = o.finiteDouble("anchorS"),
        cycleStartedL = o.optLong("cycleStartedL"), cycleStartedS = o.optLong("cycleStartedS"),
        transitionMs = o.optLong("transitionMs"), governorSinceMs = o.optLong("governorSinceMs"),
        stasisWindowStartMs = o.optLong("stasisWindowStartMs"),
        disasterL = o.finiteDouble("disasterL"), disasterS = o.finiteDouble("disasterS"),
        breakevenL = o.finiteDouble("breakevenL"), breakevenS = o.finiteDouble("breakevenS"),
        takeProfitL = o.finiteDouble("takeProfitL"), takeProfitS = o.finiteDouble("takeProfitS"),
        takeProfitNetL = o.finiteDouble("takeProfitNetL"), takeProfitNetS = o.finiteDouble("takeProfitNetS"),
        tpVersionL = o.optLong("tpVersionL"), tpVersionS = o.optLong("tpVersionS"),
        quarantineUntilMs = o.optLong("quarantineUntilMs"), stormUntilMs = o.optLong("stormUntilMs"),
        lastFundingMs = o.optLong("lastFundingMs"), generation = o.optLong("generation"),
        migrationNote = o.optString("migrationNote"),
        farTicksL = o.optInt("farTicksL"), farTicksS = o.optInt("farTicksS"),
        lastReanchorL = o.optLong("lastReanchorL"), lastReanchorS = o.optLong("lastReanchorS"),
        persistError = o.optString("persistError"),
        algorithm = o.optString("algorithm", ""),
        advisorScore = o.optInt("advisorScore"), advisorAdx = o.finiteDouble("advisorAdx"),
        advisorBull = o.optInt("advisorBull"), advisorBear = o.optInt("advisorBear"),
        sessionQty = o.finiteDouble("sessionQty"), sessionLevels = o.optInt("sessionLevels"),
        sessionStepPct = o.finiteDouble("sessionStepPct"), sessionMargin = o.finiteDouble("sessionMargin"),
        sessionLeverage = o.optInt("sessionLeverage"), sessionStartedMs = o.optLong("sessionStartedMs"),
        basketBaseRealized = o.finiteDouble("basketBaseRealized"), knifeUntilMs = o.optLong("knifeUntilMs"),
        breachSinceMs = o.optLong("breachSinceMs"),
        lockSide = o.optString("lockSide", "").let { v -> runCatching { Ihg3Side.valueOf(v) }.getOrNull() },
        lockEntry = o.finiteDouble("lockEntry"), lockPeakPct = o.finiteDouble("lockPeakPct"),
        lockArmed = o.optBoolean("lockArmed"),
        gridMode = o.optString("gridMode", "NEUTRAL"), bandCenter = o.finiteDouble("bandCenter"),
        bandAtr = o.finiteDouble("bandAtr"), lastBandMs = o.optLong("lastBandMs"), stable15m = o.optInt("stable15m"),
        lastHedgeUnwindMs = o.optLong("lastHedgeUnwindMs"), recoveryLegacy = o.optBoolean("recoveryLegacy"),
        stopping = o.optBoolean("stopping"),
        sessionConfigJson = o.optString("sessionConfigJson"), sessionLegMargin = o.finiteDouble("sessionLegMargin"),
        sessionBaseQty = o.finiteDouble("sessionBaseQty"), riskLongUsdt = o.finiteDouble("riskLongUsdt"),
        riskShortUsdt = o.finiteDouble("riskShortUsdt"), riskBudgetLongUsdt = o.finiteDouble("riskBudgetLongUsdt"),
        riskBudgetShortUsdt = o.finiteDouble("riskBudgetShortUsdt"),
        allowedLongLevels = (o.optJSONArray("allowedLongLevels") ?: JSONArray()).let { a -> (0 until a.length()).map { a.optInt(it) } },
        allowedShortLevels = (o.optJSONArray("allowedShortLevels") ?: JSONArray()).let { a -> (0 until a.length()).map { a.optInt(it) } },
        riskSizingNote = o.optString("riskSizingNote"), campaignPeakPnl = o.finiteDouble("campaignPeakPnl"),
        basketBaseRoundCount = o.optInt("basketBaseRoundCount",
            if (o.finiteDouble("basketBaseRealized") != 0.0) ra.length() else 0),
        reinvestCreditUsdt = o.finiteDouble("reinvestCreditUsdt"),
        statisticsEpoch = o.optInt("statisticsEpoch", 0),
        statisticsBaseRealized = o.finiteDouble("statisticsBaseRealized"),
        statisticsBaseFeesPaid = o.finiteDouble("statisticsBaseFeesPaid"),
        statisticsBaseFundingPnl = o.finiteDouble("statisticsBaseFundingPnl"),
        statisticsResetMs = o.optLong("statisticsResetMs"),
        autoTargetMode = o.optString("autoTargetMode"), autoEntriesAllowed = o.optBoolean("autoEntriesAllowed", true),
        autoDirectionReason = o.optString("autoDirectionReason"),
        gcxInitialized = o.optBoolean("gcxInitialized", false),
        runner = ihg3RunnerFromJson(o.optJSONObject("runner")),
    )
    return parsed
}
