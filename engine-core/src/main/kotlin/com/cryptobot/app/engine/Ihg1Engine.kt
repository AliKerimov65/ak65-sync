package com.cryptobot.app.engine

import com.cryptobot.app.data.Candle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.abs

object Ihg1Grid {
    fun roundDown(value: Double, quantum: Double): Double =
        if (quantum <= 0) value else kotlin.math.floor(value / quantum + 1e-9) * quantum
    fun roundUp(value: Double, quantum: Double): Double =
        if (quantum <= 0) value else kotlin.math.ceil(value / quantum - 1e-9) * quantum
    fun roundPrice(value: Double, tick: Double): Double = if (tick <= 0) value else round(value / tick) * tick

    /** Нулевой нетто ВСЕЙ стороны после entry fees, taker/slippage выхода и signed funding. */
    fun sideBreakEvenPrice(side: Ihg1Side, open: List<Ihg1Order>, funding: Double): Double? {
        val qty = open.sumOf { it.qty }
        if (open.isEmpty() || qty <= 0 || open.any { it.fillPrice <= 0 }) return null
        val entryValue = open.sumOf { it.fillPrice * it.qty }
        val entryFees = open.sumOf { it.entryFee }
        val slip = SimFillModel.TAKER_SLIPPAGE_PCT / 100.0
        val raw = if (side == Ihg1Side.LONG) {
            (entryValue + entryFees - funding) / (qty * (1.0 - slip) * (1.0 - IHG1_TAKER))
        } else {
            (entryValue - entryFees + funding) / (qty * (1.0 + slip) * (1.0 + IHG1_TAKER))
        }
        return raw.takeIf { it.isFinite() && it > 0 }
    }

    /** TP = безубыточность стороны ± stepPct×atrMult; дистанция не зависит от маржи/числа ног. */
    fun sideTakeProfitPrice(
        side: Ihg1Side, open: List<Ihg1Order>, funding: Double,
        stepPct: Double, atrMult: Double, tickSize: Double,
    ): Double? {
        if (stepPct <= 0 || atrMult <= 0) return null
        val breakEven = sideBreakEvenPrice(side, open, funding) ?: return null
        val distance = stepPct * atrMult / 100.0
        val raw = if (side == Ihg1Side.LONG) breakEven * (1.0 + distance) else breakEven * (1.0 - distance)
        if (!raw.isFinite() || raw <= 0) return null
        val rounded = if (side == Ihg1Side.LONG) roundUp(raw, tickSize) else roundDown(raw, tickSize)
        return rounded.takeIf { it.isFinite() && it > 0 }
    }

    /** Равные процентные интервалы: дальняя нога N стоит ровно на N×step от P0. */
    fun levels(anchor: Double, stepPct: Double, count: Int): Pair<List<Double>, List<Double>> {
        val buy = mutableListOf<Double>(); val sell = mutableListOf<Double>()
        for (i in 1..count) {
            val distance = stepPct * i / 100.0
            buy += anchor * (1.0 - distance)
            sell += anchor * (1.0 + distance)
        }
        return buy to sell
    }

    /** Python: EMA(ATR% на 1h), adjust=true; TR делится на close текущего бара. */
    fun adaptiveStep(candles: List<Candle>, config: Ihg1Config): Double? {
        if (candles.size < config.atrPeriod + config.atrEmaSpan) return null
        val values = ArrayList<Double>(candles.size)
        candles.forEachIndexed { index, c ->
            val previousClose = if (index == 0) c.close else candles[index - 1].close
            val tr = maxOf(c.high - c.low, kotlin.math.abs(c.high - previousClose), kotlin.math.abs(c.low - previousClose))
            if (c.close > 0) values += tr / c.close * 100.0
        }
        if (values.isEmpty()) return null
        val alpha = 2.0 / (config.atrEmaSpan + 1.0)
        var ema = values.first()
        values.drop(1).forEach { ema = alpha * it + (1.0 - alpha) * ema }
        return (ema * config.stepScale).coerceIn(config.minStepPct, config.maxStepPct)
    }

    fun knife(candles: List<Candle>, bid: Double, ask: Double, config: Ihg1Config): Boolean {
        if (candles.size >= 20) {
            val last = candles.takeLast(20)
            val meanRange = last.map { it.high - it.low }.average()
            val lastRange = candles.last().high - candles.last().low
            if (meanRange > 0 && lastRange > meanRange * config.knifeAtrMult) return true
        }
        return bid > 0 && ask >= bid && (ask - bid) / bid * 100.0 > config.knifeSpreadPct
    }
}

/** Детерминированный SIM-перенос GridEngine; состояние и ордера не пересекаются с IHG3. */
class Ihg1Engine(
    config: Ihg1Config,
    private val defaultRules: Ihg1Rules = Ihg1Rules(),
    restored: Ihg1State? = null,
) {
    @Volatile var config: Ihg1Config = config.normalized()
        private set
    private val acceptedRestore = restored?.takeIf {
        it.algorithm == IHG1_ALGORITHM || it.algorithm == IHG1_LEGACY_ALGORITHM
    }
    private val _state = MutableStateFlow(acceptedRestore ?: Ihg1State(
        botId = config.id, symbol = config.symbol, equity = config.paperEquityUsdt,
        dayStartEquity = config.paperEquityUsdt,
    ))
    val state: StateFlow<Ihg1State> = _state
    private var generationCounter = acceptedRestore?.generation ?: 0L
    private var recoveryPending = acceptedRestore != null

    fun updateConfig(updated: Ihg1Config) {
        require(updated.id == config.id && updated.symbol == config.symbol) { "config identity mismatch" }
        config = updated.normalized()
        val s = _state.value
        if (s.orders.none { it.activeEntry || it.openPosition }) _state.value = clearSession(s)
    }

    fun applyViewerState(snapshot: Ihg1State) {
        require(snapshot.botId == config.id && snapshot.symbol == config.symbol) { "viewer state identity mismatch" }
        _state.value = snapshot
    }

    fun start() { _state.value = _state.value.copy(running = true, phase = Ihg1Phase.T0, tickError = "") }

    /** Семантика STOP в источнике: заявки сохраняются, но движок не исполняет и не трейлит их. */
    fun stop(nowMs: Long) {
        _state.value = recalc(_state.value.copy(running = false, phase = Ihg1Phase.T4, knife = false), nowMs)
    }

    fun manualClose(price: Double, nowMs: Long): Boolean {
        val s = _state.value
        if (price <= 0 || s.orders.none { it.activeEntry || it.openPosition }) return false
        var out = cancelEntries(s, nowMs)
        Ihg1Side.entries.forEach { side ->
            val open = out.openOrders(side)
            if (open.isNotEmpty()) {
                val fill = SimFillModel.takerFill(side == Ihg1Side.SHORT, price)
                out = closeSide(out, side, open, fill.price, nowMs)
            }
        }
        _state.value = clearSession(out).copy(running = false, phase = Ihg1Phase.T4)
        return true
    }

    fun onSnapshot(snapshot: Ihg1Snapshot, nowMs: Long = snapshot.priceAtMs) {
        require(snapshot.botId == config.id) { "snapshot botId mismatch" }
        if (!snapshot.hasFiniteMarketData()) {
            _state.value = _state.value.copy(tickError = "DATA: NaN/Infinity в снимке Bybit; тик отклонён",
                riskBlocks = listOf("DATA: нечисловой снимок отклонён"))
            return
        }
        val previousPriceMs = _state.value.lastPriceMs
        val migrated = _state.value.copy(lastPrice = snapshot.price, lastPriceMs = snapshot.priceAtMs,
            chartCandles = snapshot.candles1m.takeLast(150), tickError = "", algorithm = IHG1_ALGORITHM,
            orders = _state.value.orders.map {
                if (it.status == Ihg1OrderStatus.PLACED && it.kind == Ihg1OrderKind.HEDGE)
                    it.copy(status = Ihg1OrderStatus.CANCELLED, updatedMs = nowMs) else it
            })
        var s = recalc(migrated, nowMs)
        _state.value = s
        try {
            if (snapshot.price <= 0) return
            val dataGap = recoveryPending || (previousPriceMs > 0 && nowMs - previousPriceMs > 60_000L)
            recoveryPending = false
            s = rollDay(s, nowMs)
            if (!s.running) { _state.value = s.copy(phase = Ihg1Phase.T4); return }
            s = applyFunding(s, snapshot, nowMs)
            s = refreshStep(s, snapshot.candles1h, nowMs)
            val knife = Ihg1Grid.knife(snapshot.candles1m, snapshot.bid, snapshot.ask, config)
            s = s.copy(knife = knife)
            val rules = snapshot.rules ?: defaultRules
            if (!dataGap) {
                if (!knife) {
                    if (s.anchorPrice <= 0 && s.orders.none { it.activeEntry || it.openPosition }) s = bootstrap(s, rules, nowMs)
                    // Сначала сдвиг крайнего уровня, затем fills: иначе касание крайней
                    // заявки навсегда обнуляло бы возможность Trailing Up/Down.
                    s = trail(s, rules, nowMs)
                }
                // TP закрывает уже открытый риск и не зависит от knife/риск-паузы новых входов.
                s = syncSideTakeProfits(s, rules, nowMs)
                s = fillTakeProfits(s, nowMs)
                // Как WS order events: resting GRID-заявки могут исполниться и на ноже.
                s = fillEntries(s, rules, nowMs)
                s = syncSideTakeProfits(s, rules, nowMs)
                // Только после fills: перестановка не должна отменять заявку, которой цена уже коснулась.
                if (!knife) s = recenterFlatGrid(s, rules, nowMs)
            }
            s = recalc(s, nowMs)
            val blocks = mutableListOf<String>()
            if (dataGap) blocks += "RESTORE/GAP: хронология не доказана, fills и новые ордера пропущены"
            if (knife) blocks += "НОЖ/СПРЕД: новые заявки и трейлинг приостановлены; resting-заявки сохранены"
            Ihg1Side.entries.forEach { side ->
                if (s.sideBlocked(side, config.maxUnrealizedLossPct))
                    blocks += "РИСК $side: новые заявки стороны запрещены; TP открытой позиции сохраняется"
                if (!dataGap && s.openOrders(side).isNotEmpty() && s.takeProfit(side) == null)
                    blocks += "TP $side: не создан по правилам инструмента или невалидной целевой цене"
            }
            val phase = when {
                !s.running -> Ihg1Phase.T4
                knife -> Ihg1Phase.T3
                s.openOrders().isNotEmpty() -> Ihg1Phase.T2
                s.activeOrders().isNotEmpty() || s.anchorPrice > 0 -> Ihg1Phase.T1
                else -> Ihg1Phase.T0
            }
            _state.value = s.copy(phase = phase, riskBlocks = blocks, tickError = "")
        } catch (t: Throwable) {
            _state.value = _state.value.copy(lastPrice = snapshot.price, lastPriceMs = snapshot.priceAtMs,
                tickError = "${t.javaClass.simpleName}: ${t.message ?: "без сообщения"}")
        }
    }

    private fun refreshStep(s: Ihg1State, candles: List<Candle>, nowMs: Long): Ihg1State {
        val refreshMs = config.stepRefreshMinutes * 60_000L
        if (s.baseStepPct > 0 && nowMs - s.stepUpdatedAtMs < refreshMs) return s
        val computed = Ihg1Grid.adaptiveStep(candles, config) ?: 0.5
        return s.copy(baseStepPct = computed, stepUpdatedAtMs = nowMs)
    }

    private fun bootstrap(s: Ihg1State, rules: Ihg1Rules, nowMs: Long): Ihg1State {
        val step = s.baseStepPct.takeIf { it > 0 } ?: return s
        generationCounter += 1
        val generation = generationCounter
        var out = s.copy(anchorPrice = s.lastPrice, gridStepPct = step, sessionStartedMs = nowMs,
            sessionMarginPerLeg = config.marginPerLegUsdt, sessionLevels = config.levels,
            sessionLeverage = config.leverage, generation = generation)
        val levels = Ihg1Grid.levels(s.lastPrice, step, config.levels)
        levels.first.forEachIndexed { index, price ->
            out = addOrder(out, Ihg1Side.LONG, Ihg1OrderKind.GRID, index + 1, price, rules, nowMs)?.second ?: out
        }
        levels.second.forEachIndexed { index, price ->
            out = addOrder(out, Ihg1Side.SHORT, Ihg1OrderKind.GRID, index + 1, price, rules, nowMs)?.second ?: out
        }
        return out
    }

    /** Возвращает созданную заявку и состояние; null означает fail-closed по правилам инструмента. */
    private fun addOrder(
        s: Ihg1State, side: Ihg1Side, kind: Ihg1OrderKind, level: Int, rawPrice: Double,
        rules: Ihg1Rules, nowMs: Long,
    ): Pair<Ihg1Order, Ihg1State>? {
        val price = Ihg1Grid.roundPrice(rawPrice, rules.tickSize)
        val margin = s.sessionMarginPerLeg.takeIf { it > 0 } ?: config.marginPerLegUsdt
        val leverage = s.sessionLeverage.takeIf { it > 0 } ?: config.leverage
        val qty = Ihg1Grid.roundDown(margin * leverage / price, rules.qtyStep)
        if (price <= 0 || qty < rules.minQty || price * qty < rules.minNotional) return null
        val id = "${config.id}-g${s.generation}-${side.name.take(1)}-${kind.name.take(1)}-$level-$nowMs-${s.orders.size}"
        val order = Ihg1Order(id, side, kind, level, s.generation, qty, price,
            createdMs = nowMs, clientOrderId = id.take(36),
            riskUsdt = margin * config.maxUnrealizedLossPct / 100.0)
        return order to s.copy(orders = s.orders + order)
    }

    private fun fillEntries(s: Ihg1State, rules: Ihg1Rules, nowMs: Long): Ihg1State {
        var out = s
        out.activeOrders().forEach { order ->
            val isLong = order.side == Ihg1Side.LONG
            if (!SimFillModel.touched(isLong, order.limitPrice, out.lastPrice)) return@forEach
            val fill = SimFillModel.limitFill(isLong, order.limitPrice, out.lastPrice)
            val fee = fill.price * order.qty * (if (fill.isMaker) IHG1_MAKER else IHG1_TAKER)
            val event = Ihg1TradeEvent("${order.id}-fill", order.side, Ihg1EventType.GRID_ENTRY,
                fill.price, order.qty, nowMs, order.level)
            out = out.copy(equity = out.equity - fee, realizedPnl = out.realizedPnl - fee,
                feesPaid = out.feesPaid + fee, dayNetPnl = out.dayNetPnl - fee,
                lastFillL = if (order.side == Ihg1Side.LONG) nowMs else out.lastFillL,
                lastFillS = if (order.side == Ihg1Side.SHORT) nowMs else out.lastFillS,
                orders = out.orders.map { if (it.id == order.id) it.copy(status = Ihg1OrderStatus.FILLED,
                    fillPrice = fill.price, filledMs = nowMs, updatedMs = nowMs, entryFee = fee,
                    mfePrice = fill.price, maePrice = fill.price) else it },
                tradeEvents = out.tradeEvents + event)
        }
        return recalc(out, nowMs)
    }

    /** Один reduce-only TP на совокупную позицию каждой стороны от qty-средней. */
    private fun syncSideTakeProfits(s: Ihg1State, rules: Ihg1Rules, nowMs: Long): Ihg1State {
        var out = s
        Ihg1Side.entries.forEach { side ->
            val open = out.openOrders(side); val existing = out.takeProfit(side)
            if (open.isEmpty()) {
                if (existing != null) out = cancelEntries(out, nowMs, side, existing.id)
                return@forEach
            }
            val funding = out.funding(side)
            val targetPrice = Ihg1Grid.sideTakeProfitPrice(side, open, funding,
                out.baseStepPct, config.takeProfitAtrMult, rules.tickSize) ?: return@forEach
            val rawQty = open.sumOf { it.qty }
            val qty = if (rules.qtyStep > 0) round(rawQty / rules.qtyStep) * rules.qtyStep else rawQty
            if (qty < rules.minQty || qty * targetPrice < rules.minNotional) return@forEach
            if (existing != null && existing.limitPrice == targetPrice && kotlin.math.abs(existing.qty - qty) < 1e-9)
                return@forEach
            if (existing != null) out = cancelEntries(out, nowMs, side, existing.id)
            val id = "${config.id}-g${out.generation}-${side.name.take(1)}-TP-$nowMs-${out.orders.size}"
            val tp = Ihg1Order(id, side, Ihg1OrderKind.TP, 0, out.generation, qty, targetPrice,
                createdMs = nowMs, clientOrderId = id.take(36))
            out = out.copy(orders = out.orders + tp)
        }
        return out
    }

    private fun fillTakeProfits(s: Ihg1State, nowMs: Long): Ihg1State {
        var out = s
        Ihg1Side.entries.forEach { side ->
            val tp = out.takeProfit(side) ?: return@forEach
            val isBuy = side == Ihg1Side.SHORT
            if (!SimFillModel.touched(isBuy, tp.limitPrice, out.lastPrice)) return@forEach
            val open = out.openOrders(side)
            if (open.isEmpty() || kotlin.math.abs(open.sumOf { it.qty } - tp.qty) > 1e-6) return@forEach
            val fill = SimFillModel.limitFill(isBuy, tp.limitPrice, out.lastPrice)
            val exitFee = fill.price * tp.qty * (if (fill.isMaker) IHG1_MAKER else IHG1_TAKER)
            out = closeSide(out, side, open, fill.price, nowMs, "SIDE_TP", exitFee, Ihg1EventType.SIDE_TP)
            out = out.copy(orders = out.orders.map {
                if (it.id == tp.id) it.copy(status = Ihg1OrderStatus.CLOSED, closePrice = fill.price,
                    closedMs = nowMs, updatedMs = nowMs) else it
            })
        }
        return recalc(out, nowMs)
    }

    /**
     * Подтягивает устаревший P0 и ATR-шаг только при нулевом открытом риске.
     * При любой открытой ноге сетка и sizing заморожены; общие TP продолжают работать.
     */
    private fun recenterFlatGrid(s: Ihg1State, rules: Ihg1Rules, nowMs: Long): Ihg1State {
        if (s.openOrders().isNotEmpty() || s.activeOrders().isEmpty() || s.anchorPrice <= 0 || s.baseStepPct <= 0) return s
        val stepChanged = s.gridStepPct <= 0 ||
            abs(s.baseStepPct - s.gridStepPct) / s.gridStepPct >= 0.10
        val driftPct = abs(s.lastPrice - s.anchorPrice) / s.anchorPrice * 100.0
        if (!stepChanged && driftPct < s.baseStepPct) return s
        val reset = cancelEntries(s, nowMs).copy(anchorPrice = 0.0, gridStepPct = 0.0)
        return bootstrap(reset, rules, nowMs)
    }

    private fun trail(s: Ihg1State, rules: Ihg1Rules, nowMs: Long): Ihg1State {
        var out = s
        val stepAbs = out.baseStepPct / 100.0 * out.lastPrice
        if (stepAbs <= 0) return out
        val buys = out.activeOrders(Ihg1Side.LONG); val sells = out.activeOrders(Ihg1Side.SHORT)
        if (buys.isEmpty() || sells.isEmpty()) return out
        val highestSell = sells.maxByOrNull { it.limitPrice }!!
        val lowestBuy = buys.minByOrNull { it.limitPrice }!!
        if (config.trailingUpEnabled && out.lastPrice >= highestSell.limitPrice + stepAbs * 0.5) {
            out = cancelEntries(out, nowMs, Ihg1Side.LONG, lowestBuy.id)
            if (!out.sideBlocked(Ihg1Side.SHORT, config.maxUnrealizedLossPct)) {
                val newPrice = highestSell.limitPrice * (1.0 + out.baseStepPct / 100.0)
                addOrder(out, Ihg1Side.SHORT, Ihg1OrderKind.GRID, sells.maxOf { it.level } + 1,
                    newPrice, rules, nowMs)?.let { created ->
                    out = created.second.copy(tradeEvents = created.second.tradeEvents + Ihg1TradeEvent(
                        "${created.first.id}-trail", Ihg1Side.SHORT, Ihg1EventType.TRAIL_UP,
                        created.first.limitPrice, created.first.qty, nowMs, created.first.level))
                }
            }
        }
        val currentBuys = out.activeOrders(Ihg1Side.LONG); val currentSells = out.activeOrders(Ihg1Side.SHORT)
        if (currentBuys.isEmpty() || currentSells.isEmpty()) return out
        val currentLowest = currentBuys.minByOrNull { it.limitPrice }!!
        val currentHighest = currentSells.maxByOrNull { it.limitPrice }!!
        if (config.trailingDownEnabled && out.lastPrice <= currentLowest.limitPrice - stepAbs * 0.5) {
            out = cancelEntries(out, nowMs, Ihg1Side.SHORT, currentHighest.id)
            if (!out.sideBlocked(Ihg1Side.LONG, config.maxUnrealizedLossPct)) {
                val newPrice = currentLowest.limitPrice * (1.0 - out.baseStepPct / 100.0)
                addOrder(out, Ihg1Side.LONG, Ihg1OrderKind.GRID, currentBuys.minOf { it.level } - 1,
                    newPrice, rules, nowMs)?.let { created ->
                    out = created.second.copy(tradeEvents = created.second.tradeEvents + Ihg1TradeEvent(
                        "${created.first.id}-trail", Ihg1Side.LONG, Ihg1EventType.TRAIL_DOWN,
                        created.first.limitPrice, created.first.qty, nowMs, created.first.level))
                }
            }
        }
        return out
    }

    private fun closeSide(
        s: Ihg1State, side: Ihg1Side, open: List<Ihg1Order>, price: Double, nowMs: Long,
        reason: String = "MANUAL_CLOSE", chargedExitFee: Double? = null,
        eventType: Ihg1EventType = Ihg1EventType.MANUAL_CLOSE,
    ): Ihg1State {
        if (open.isEmpty() || price <= 0) return s
        val qty = open.sumOf { it.qty }; val entryFees = open.sumOf { it.entryFee }
        val sideQty = s.qty(side); val funding = s.funding(side) * if (sideQty > 0) qty / sideQty else 0.0
        val gross = open.sumOf { (if (side == Ihg1Side.LONG) price - it.fillPrice else it.fillPrice - price) * it.qty }
        val exitFee = chargedExitFee ?: price * qty * IHG1_TAKER
        val delta = gross - exitFee; val net = delta - entryFees + funding
        val mfe = open.sumOf { (if (side == Ihg1Side.LONG) it.mfePrice - it.fillPrice else it.fillPrice - it.mfePrice) * it.qty }
        val mae = open.sumOf { (if (side == Ihg1Side.LONG) it.fillPrice - it.maePrice else it.maePrice - it.fillPrice) * it.qty }
        val round = Ihg1Round("${config.id}-$reason-$side-$nowMs", side, price, nowMs, net, qty, entryFees, funding,
            exitFee, reason, open.minOf { it.filledMs }, gross, mfe, mae, open.sumOf { it.riskUsdt })
        val event = Ihg1TradeEvent("${config.id}-$reason-$side-$nowMs", side, eventType,
            price, qty, nowMs, netPnl = net)
        val ids = open.mapTo(HashSet()) { it.id }
        return s.copy(equity = s.equity + delta, realizedPnl = s.realizedPnl + delta, feesPaid = s.feesPaid + exitFee,
            dayNetPnl = s.dayNetPnl + delta, dayDeals = s.dayDeals + 1, dayWins = s.dayWins + if (net > 0) 1 else 0,
            fundingL = if (side == Ihg1Side.LONG) s.fundingL - funding else s.fundingL,
            fundingS = if (side == Ihg1Side.SHORT) s.fundingS - funding else s.fundingS,
            orders = s.orders.map { if (it.id in ids) it.copy(status = Ihg1OrderStatus.CLOSED, closePrice = price,
                closedMs = nowMs, updatedMs = nowMs, netPnl = (if (side == Ihg1Side.LONG) price - it.fillPrice else it.fillPrice - price) * it.qty -
                    it.entryFee - exitFee * it.qty / qty + funding * it.qty / qty) else it },
            recentRounds = s.recentRounds + round, tradeEvents = s.tradeEvents + event)
    }

    private fun cancelEntries(s: Ihg1State, nowMs: Long, side: Ihg1Side? = null, onlyId: String? = null): Ihg1State = s.copy(
        orders = s.orders.map { if ((it.activeEntry || it.activeTakeProfit) &&
            (side == null || it.side == side) && (onlyId == null || it.id == onlyId))
            it.copy(status = Ihg1OrderStatus.CANCELLED, updatedMs = nowMs) else it })

    private fun clearSession(s: Ihg1State): Ihg1State = s.copy(anchorPrice = 0.0, baseStepPct = 0.0, gridStepPct = 0.0, stepUpdatedAtMs = 0L,
        sessionStartedMs = 0L, sessionMarginPerLeg = 0.0, sessionLevels = 0, sessionLeverage = 0,
        lastFillL = 0L, lastFillS = 0L, knife = false, riskBlocks = emptyList())

    private fun Ihg1State.funding(side: Ihg1Side) = if (side == Ihg1Side.LONG) fundingL else fundingS

    private fun applyFunding(s: Ihg1State, snapshot: Ihg1Snapshot, nowMs: Long): Ihg1State {
        if (snapshot.nextFundingMs <= 0 || nowMs < snapshot.nextFundingMs || snapshot.nextFundingMs <= s.lastFundingMs) return s
        var long = 0.0; var short = 0.0
        s.openOrders(Ihg1Side.LONG).forEach { long -= snapshot.fundingRate8h * snapshot.price * it.qty }
        s.openOrders(Ihg1Side.SHORT).forEach { short += snapshot.fundingRate8h * snapshot.price * it.qty }
        val delta = long + short
        return s.copy(equity = s.equity + delta, realizedPnl = s.realizedPnl + delta, fundingPnl = s.fundingPnl + delta,
            fundingL = s.fundingL + long, fundingS = s.fundingS + short, dayNetPnl = s.dayNetPnl + delta,
            lastFundingMs = snapshot.nextFundingMs)
    }

    private fun recalc(s: Ihg1State, nowMs: Long): Ihg1State {
        val marked = if (s.lastPrice <= 0) s.orders else s.orders.map { order ->
            if (!order.openPosition) order else if (order.side == Ihg1Side.LONG) order.copy(
                mfePrice = max(order.mfePrice.takeIf { it > 0 } ?: order.fillPrice, s.lastPrice),
                maePrice = min(order.maePrice.takeIf { it > 0 } ?: order.fillPrice, s.lastPrice))
            else order.copy(mfePrice = min(order.mfePrice.takeIf { it > 0 } ?: order.fillPrice, s.lastPrice),
                maePrice = max(order.maePrice.takeIf { it > 0 } ?: order.fillPrice, s.lastPrice))
        }
        val withMarks = s.copy(orders = marked)
        val long = withMarks.floating(Ihg1Side.LONG); val short = withMarks.floating(Ihg1Side.SHORT)
        val leverage = s.sessionLeverage.takeIf { it > 0 } ?: config.leverage
        val margin = marked.filter { it.openPosition }.sumOf { it.fillPrice * it.qty } / leverage
        val recent = s.orders.filter { it.activeEntry || it.activeTakeProfit || it.openPosition ||
            it.updatedMs == 0L || it.updatedMs >= nowMs - 86_400_000L }.takeLast(300)
        return withMarks.copy(orders = recent, floatingL = long, floatingS = short, floatingPnl = long + short, marginUsed = margin)
    }

    private fun rollDay(s: Ihg1State, nowMs: Long): Ihg1State {
        val day = nowMs / 86_400_000L
        if (s.dayKeyUtc == day) return s
        return s.copy(dayKeyUtc = day, dayStartEquity = s.equity + s.floatingPnl, dayDeals = 0, dayWins = 0, dayNetPnl = 0.0)
    }
}
