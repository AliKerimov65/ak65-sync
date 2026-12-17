package com.cryptobot.app.engine

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.abs

/** Детерминированное SIM-ядро BASKET-HEDGE. Время приходит только параметром. */
class Ihg3Engine(
    config: Ihg3Config,
    private val rules: Ihg3Rules = Ihg3Rules(),
    restored: Ihg3State? = null,
) {
    @Volatile var config: Ihg3Config = config
        private set
    private val _state = MutableStateFlow(restored ?: Ihg3State(
        botId = config.id, symbol = config.symbol, equity = config.paperEquityUsdt,
        dayKeyUtc = 0L, dayStartEquity = config.paperEquityUsdt,
    ))
    val state: StateFlow<Ihg3State> = _state
    private var cycleCounter = restored?.generation ?: 0L
    private var recoveryPending = restored != null
    private var portfolioEquity = 0.0
    private var portfolioMargin = 0.0

    init {
        // vc416: восстановленный TP не пересчитывается без рынка (ATR неизвестен
        // до первого снимка); пересчёт только у стороны с открытым риском без TP.
        if (restored != null) {
            val s = _state.value
            val needL = s.qty(Ihg3Side.LONG) > 0 && s.takeProfitL <= 0
            val needS = s.qty(Ihg3Side.SHORT) > 0 && s.takeProfitS <= 0
            if (needL || needS) _state.value = syncBaskets(s, 0.0)
        }
    }

    fun updateConfig(updated: Ihg3Config) {
        require(updated.id == config.id && updated.symbol == config.symbol) { "config identity mismatch" }
        config = updated.normalized()
    }

    /** Б2: публикация серверного снимка без запуска локального торгового цикла. */
    fun applyViewerState(snapshot: Ihg3State) {
        require(snapshot.botId == config.id && snapshot.symbol == config.symbol) { "viewer state identity mismatch" }
        _state.value = snapshot
    }

    fun updatePortfolioRisk(equity: Double, margin: Double) {
        portfolioEquity = equity
        portfolioMargin = margin
    }

    fun start() { _state.value = syncBaskets(_state.value.copy(running = true, phase = Ihg3Phase.T0, tickError = "")) }

    fun stop(nowMs: Long) {
        val now = _state.value
        _state.value = now.copy(
            running = false, phase = Ihg3Phase.T4,
            legs = now.legs.map { if (it.activeEntry) it.copy(status = Ihg3LegStatus.CANCELLED, updatedMs = nowMs) else it },
        )
    }

    /** Защита → отмена pending → управление риском → допустимые fills → новые циклы. */
    fun onSnapshot(snapshot: Ihg3Snapshot, nowMs: Long = snapshot.priceAtMs) {
        require(snapshot.botId == config.id) { "snapshot botId mismatch" }
        if (!snapshot.hasFiniteMarketData()) {
            _state.value = _state.value.copy(
                tickError = "DATA: NaN/Infinity в снимке Bybit; тик отклонён, состояние сохранено",
                riskBlocks = (_state.value.riskBlocks + "DATA: нечисловой снимок отклонён").distinct(),
            )
            return
        }
        val previousPriceMs = _state.value.lastPriceMs
        var s = recalc(_state.value.copy(lastPrice = snapshot.price, lastPriceMs = snapshot.priceAtMs))
        _state.value = s
        try {
            if (snapshot.price <= 0) return
            val recovering = recoveryPending
            val dataGap = recovering || (previousPriceMs > 0 && nowMs - previousPriceMs > 60_000L)
            recoveryPending = false
            s = rollDay(s, nowMs)
            val direction = Ihg3DirectionEngine.resolve(snapshot.candles1h, snapshot.candles4h, nowMs)
            val governor = Ihg3PositionGovernor.resolve(snapshot, nowMs)
            val atr = Ihg3DirectionEngine.atr(Ihg3DirectionEngine.closed(snapshot.candles15m, 900_000L, nowMs))
            // vc417 (п.3): накопление времени TRANSITION (стазис) с закрытием интервала
            // при смене губернатора; окно стартует с первого тика и переживает save/restore.
            val gs = s.governorSinceMs
            val (accTransitionMs, newGovernorSince) = when {
                gs == 0L -> s.transitionMs to nowMs
                // rolling-накопление внутри длинного TRANSITION каждый тик
                governor == Ihg3Governor.TRANSITION ->
                    (s.transitionMs + (nowMs - gs).coerceAtLeast(0L)) to nowMs
                s.governor == governor -> s.transitionMs to gs
                else -> (s.transitionMs +
                    if (s.governor == Ihg3Governor.TRANSITION) (nowMs - gs).coerceAtLeast(0L) else 0L) to nowMs
            }
            s = s.copy(direction = direction, governor = governor,
                transitionMs = accTransitionMs, governorSinceMs = newGovernorSince,
                stasisWindowStartMs = if (s.stasisWindowStartMs == 0L) nowMs else s.stasisWindowStartMs,
                chartCandles = snapshot.candles1m.takeLast(150))
            if (!s.running) { _state.value = s.copy(phase = Ihg3Phase.T4); return }

            s = applyFunding(s, snapshot, nowMs)
            s = syncBaskets(s, atr)
            s = enforceGovernor(s, nowMs)
            s = protectiveExits(s, snapshot, atr, nowMs)
            s = syncBaskets(s, atr)
            // После защиты общий TP исполняется до новых доборов; один ticker после restore fills не доказывает.
            if (!dataGap) s = fillTakeProfits(s, snapshot, nowMs)
            s = syncBaskets(s, atr)
            if (!dataGap) s = fillEntries(s, snapshot, atr, nowMs)
            else s = s.copy(riskBlocks = listOf("RESTORE/GAP: хронология не доказана, fills пропущены"))
            s = syncBaskets(s, atr)
            s = reanchorEmpty(s, snapshot, atr, nowMs)
            if (!recovering) s = openMissingCycles(s, snapshot, atr, nowMs)
            s = cleanupCycles(s)
            s = resolveCounterfactuals(s, nowMs)
            s = recalc(s)
            val scenarioCode = Ihg3ScenarioLibrary.select(snapshot, s, config, atr, nowMs, recovering)
            val scenario = Ihg3ScenarioLibrary.template(scenarioCode).title
            val phase = when {
                !s.running -> Ihg3Phase.T4
                scenarioCode == Ihg3ScenarioCode.STORM_CLIMAX || nowMs < s.quarantineUntilMs -> Ihg3Phase.T3
                Ihg3Side.entries.any { s.openLegs(it).isNotEmpty() } -> Ihg3Phase.T2
                Ihg3Side.entries.any { side -> s.activeLegs(side).any { it.activeEntry } } -> Ihg3Phase.T1
                else -> Ihg3Phase.T0
            }
            _state.value = s.copy(scenario = scenario, scenarioCode = scenarioCode, phase = phase, tickError = "")
        } catch (t: Throwable) {
            _state.value = _state.value.copy(
                lastPrice = snapshot.price, lastPriceMs = snapshot.priceAtMs,
                tickError = "${t.javaClass.simpleName}: ${t.message ?: "без сообщения"}",
            )
        } finally {
            val cur = _state.value
            if (cur.lastPrice != snapshot.price || cur.lastPriceMs != snapshot.priceAtMs)
                _state.value = cur.copy(lastPrice = snapshot.price, lastPriceMs = snapshot.priceAtMs)
        }
    }

    private fun rollDay(s: Ihg3State, nowMs: Long): Ihg3State {
        val day = nowMs / 86_400_000L
        if (s.dayKeyUtc == day) return s
        return s.copy(dayKeyUtc = day, dayStartEquity = s.equity + s.floatingPnl,
            dayDeals = 0, dayWins = 0, dayNetPnl = 0.0)
    }

    private fun enforceGovernor(s: Ihg3State, nowMs: Long): Ihg3State {
        var out = s
        Ihg3Side.entries.forEach { side ->
            if (!Ihg3PositionGovernor.allows(s.governor, side)) out = cancelEntries(out, side, nowMs)
        }
        return out
    }

    private fun fillEntries(s: Ihg3State, snapshot: Ihg3Snapshot, atr: Double, nowMs: Long): Ihg3State {
        var out = s
        val ordered = s.legs.filter { it.status == Ihg3LegStatus.PLACED }
            .sortedWith(compareBy<Ihg3Leg> { it.side }.thenBy { it.level })
        ordered.forEach { leg ->
            if (!SimFillModel.touched(leg.side == Ihg3Side.LONG, leg.limitPrice, snapshot.price)) return@forEach
            val fill = SimFillModel.limitFill(leg.side == Ihg3Side.LONG, leg.limitPrice, snapshot.price)
            val verdict = Ihg3Risk.evaluate(snapshot, leg.side, out, config, atr, nowMs,
                candidateQty = leg.qty, candidatePrice = fill.price,
                portfolioEquity = portfolioEquity, portfolioMargin = portfolioMargin)
            if (!verdict.allowed) {
                out = out.copy(
                    riskBlocks = (out.riskBlocks + verdict.blocks).distinct(),
                    legs = out.legs.map { if (it.id == leg.id) it.copy(status = Ihg3LegStatus.CANCELLED, updatedMs = nowMs) else it },
                )
                return@forEach
            }
            val feeRate = if (fill.isMaker) IHG3_MAKER else IHG3_TAKER
            val fee = fill.price * leg.qty * feeRate
            val eventType = if (out.qty(leg.side) > 0) Ihg3TradeEventType.ADD else Ihg3TradeEventType.ENTRY
            val event = Ihg3TradeEvent("${config.id}-${nowMs}-${leg.side}-${leg.level}-${eventType.name}",
                leg.side, eventType, fill.price, leg.qty, nowMs, leg.level)
            out = out.copy(
                equity = out.equity - fee, realizedPnl = out.realizedPnl - fee,
                feesPaid = out.feesPaid + fee, dayNetPnl = out.dayNetPnl - fee,
                riskBlocks = emptyList(),
                legs = out.legs.map { if (it.id == leg.id) it.copy(
                    status = Ihg3LegStatus.FILLED, fillPrice = fill.price, filledMs = nowMs,
                    entryFee = fee, updatedMs = nowMs, tpPrice = 0.0) else it },
                tradeEvents = out.tradeEvents + event,
            )
            out = recalc(out)
            val filledNow = out.openLegs(leg.side)
            if (filledNow.isNotEmpty()) {
                // vc416 (IHG-4): disaster живёт за ПОСЛЕДНЕЙ ЗАПОЛНЕННОЙ ногой
                // (c×ATR), а не за планом — риск одной ноги 1.5 ATR вместо 4.5.
                val d = Ihg3Grid.disaster(leg.side, filledNow, atr, config)
                out = if (leg.side == Ihg3Side.LONG) out.copy(disasterL = d)
                    else out.copy(disasterS = d)
            }
        }
        return out
    }

    private fun fillTakeProfits(s: Ihg3State, snapshot: Ihg3Snapshot, nowMs: Long): Ihg3State {
        var out = s
        Ihg3Side.entries.forEach { side ->
            val tp = out.takeProfit(side)
            if (out.qty(side) <= 0 || tp <= 0) return@forEach
            val touched = if (side == Ihg3Side.LONG) snapshot.price >= tp else snapshot.price <= tp
            if (!touched) return@forEach
            val fill = SimFillModel.limitFill(side != Ihg3Side.LONG, tp, snapshot.price)
            out = closeBasket(out, side, fill.price, nowMs, fill.isMaker,
                Ihg3TradeEventType.BASKET_TP, disaster = false)
        }
        return out
    }

    private fun protectiveExits(s: Ihg3State, snapshot: Ihg3Snapshot, atr: Double, nowMs: Long): Ihg3State {
        var out = s
        val closedBar = Ihg3DirectionEngine.closed(snapshot.candles1m, 60_000L, nowMs).lastOrNull()
        Ihg3Side.entries.forEach { side ->
            val open = out.openLegs(side)
            val started = if (side == Ihg3Side.LONG) out.cycleStartedL else out.cycleStartedS
            val disasterPrice = if (side == Ihg3Side.LONG) out.disasterL else out.disasterS
            val adverse = when (side) {
                Ihg3Side.LONG -> minOf(out.lastPrice, closedBar?.low ?: out.lastPrice)
                Ihg3Side.SHORT -> maxOf(out.lastPrice, closedBar?.high ?: out.lastPrice)
            }
            val hasGridRisk = open.isNotEmpty() || out.activeLegs(side).any { it.activeEntry }
            val disaster = hasGridRisk && disasterPrice > 0 &&
                if (side == Ihg3Side.LONG) adverse <= disasterPrice else adverse >= disasterPrice
            val invalidation = open.isNotEmpty() && Ihg3PositionGovernor.invalidates(out.governor, side)
            val timeout = open.isNotEmpty() && started > 0 && nowMs - started >= config.maxCycleHours * 3_600_000L
            if (!disaster && !invalidation && !timeout) return@forEach
            out = cancelEntries(out, side, nowMs)
            if (open.isEmpty()) {
                out = out.copy(
                    quarantineUntilMs = if (disaster) nowMs + 4 * 3_600_000L else out.quarantineUntilMs,
                    riskBlocks = if (disaster) listOf("GAP/DISASTER: pending сняты до fills") else out.riskBlocks,
                )
                return@forEach
            }
            val reason = when {
                disaster -> Ihg3TradeEventType.DISASTER
                invalidation -> Ihg3TradeEventType.INVALIDATION
                else -> Ihg3TradeEventType.TIMEOUT
            }
            val trigger = if (disaster) adverse else out.lastPrice
            // Закрытие LONG = sell/takerFill(false); закрытие SHORT = buy/takerFill(true).
            val fill = SimFillModel.takerFill(side != Ihg3Side.LONG, trigger)
            out = closeBasket(out, side, fill.price, nowMs, maker = false, reason = reason, disaster = disaster)
        }
        return out
    }

    private fun closeBasket(
        s: Ihg3State,
        side: Ihg3Side,
        price: Double,
        nowMs: Long,
        maker: Boolean,
        reason: Ihg3TradeEventType,
        disaster: Boolean,
    ): Ihg3State {
        val open = s.openLegs(side)
        val qty = open.sumOf { it.qty }
        if (qty <= 0 || price <= 0) return s
        val entryFees = open.sumOf { it.entryFee }
        val funding = s.funding(side)
        val gross = open.sumOf {
            (if (side == Ihg3Side.LONG) price - it.fillPrice else it.fillPrice - price) * it.qty
        }
        val exitFee = price * qty * (if (maker) IHG3_MAKER else IHG3_TAKER)
        val delta = gross - exitFee
        val net = gross - exitFee - entryFees + funding
        val cycleId = open.minOf { it.cycleId }
        val round = Ihg3Round("basket-$cycleId-$nowMs", side, price, nowMs, net,
            qty, entryFees, funding, exitFee, reason.name)
        val event = Ihg3TradeEvent("${config.id}-${nowMs}-${side}-${reason.name}", side, reason,
            price, qty, nowMs, netPnl = net)
        return s.copy(
            equity = s.equity + delta, realizedPnl = s.realizedPnl + delta,
            feesPaid = s.feesPaid + exitFee, dayNetPnl = s.dayNetPnl + delta,
            dayDeals = s.dayDeals + 1, dayWins = s.dayWins + if (net > 0) 1 else 0,
            fundingL = if (side == Ihg3Side.LONG) 0.0 else s.fundingL,
            fundingS = if (side == Ihg3Side.SHORT) 0.0 else s.fundingS,
            legs = s.legs.map { leg ->
                if (leg.side != side || !leg.openPosition) leg else {
                    val legGross = (if (side == Ihg3Side.LONG) price - leg.fillPrice else leg.fillPrice - price) * leg.qty
                    val legExitFee = price * leg.qty * (if (maker) IHG3_MAKER else IHG3_TAKER)
                    leg.copy(status = Ihg3LegStatus.CLOSED, closePrice = price, closedMs = nowMs,
                        netPnl = legGross - leg.entryFee - legExitFee + funding * leg.qty / qty, updatedMs = nowMs)
                }
            },
            recentRounds = s.recentRounds + round,
            tradeEvents = s.tradeEvents + event,
            quarantineUntilMs = if (disaster) nowMs + 4 * 3_600_000L else s.quarantineUntilMs,
        )
    }

    /** Версионный атомарный cancel/replace одного общего TP после fill/funding/restore. */
    private fun syncBaskets(s: Ihg3State, atr: Double = 0.0): Ihg3State {
        val long = Ihg3BasketExitManager.target(Ihg3Side.LONG, s.openLegs(Ihg3Side.LONG),
            s.fundingL, rules.tickSize, atr, config.tpAtrMult)
        val short = Ihg3BasketExitManager.target(Ihg3Side.SHORT, s.openLegs(Ihg3Side.SHORT),
            s.fundingS, rules.tickSize, atr, config.tpAtrMult)
        val longChanged = (long?.takeProfit ?: 0.0) != s.takeProfitL ||
            (long?.breakeven ?: 0.0) != s.breakevenL || (long?.conservativeNetAtTp ?: 0.0) != s.takeProfitNetL
        val shortChanged = (short?.takeProfit ?: 0.0) != s.takeProfitS ||
            (short?.breakeven ?: 0.0) != s.breakevenS || (short?.conservativeNetAtTp ?: 0.0) != s.takeProfitNetS
        return s.copy(
            breakevenL = long?.breakeven ?: 0.0, takeProfitL = long?.takeProfit ?: 0.0,
            takeProfitNetL = long?.conservativeNetAtTp ?: 0.0,
            breakevenS = short?.breakeven ?: 0.0, takeProfitS = short?.takeProfit ?: 0.0,
            takeProfitNetS = short?.conservativeNetAtTp ?: 0.0,
            tpVersionL = s.tpVersionL + if (longChanged) 1 else 0,
            tpVersionS = s.tpVersionS + if (shortChanged) 1 else 0,
        )
    }

    private fun reanchorEmpty(s: Ihg3State, snapshot: Ihg3Snapshot, atr: Double, nowMs: Long): Ihg3State {
        if (atr <= 0) return s
        var out = s
        Ihg3Side.entries.forEach { side ->
            if (!Ihg3PositionGovernor.allows(out.governor, side)) return@forEach
            val active = out.activeLegs(side)
            if (active.isEmpty() || active.any { it.openPosition }) return@forEach
            val distance = Ihg3Grid.nearestDistanceAtr(side, active, out.lastPrice, atr) ?: return@forEach
            val oldFar = if (side == Ihg3Side.LONG) out.farTicksL else out.farTicksS
            // vc416: каденс reanchor 10с→60с, порог 2→2.5 ATR, 2→4 дальних тика —
            // конец гонки за ценой в тренде.
            val far = if (distance > 2.5) oldFar + 1 else 0
            out = if (side == Ihg3Side.LONG) out.copy(farTicksL = far) else out.copy(farTicksS = far)
            val lastMove = if (side == Ihg3Side.LONG) out.lastReanchorL else out.lastReanchorS
            if (far >= 4 && nowMs - lastMove >= 60_000L) {
                out = cancelEntries(out, side, nowMs)
                out = clearCycle(out, side)
                out = placeCycle(out, snapshot, side, atr, nowMs)
            }
        }
        return out
    }

    private fun openMissingCycles(s: Ihg3State, snapshot: Ihg3Snapshot, atr: Double, nowMs: Long): Ihg3State {
        if (atr <= 0) return s
        var out = s
        Ihg3Side.entries.forEach { side ->
            if (!Ihg3PositionGovernor.allows(out.governor, side)) return@forEach
            if (out.activeLegs(side).isEmpty()) out = placeCycle(out, snapshot, side, atr, nowMs)
        }
        return out
    }

    private fun placeCycle(
        s: Ihg3State,
        snapshot: Ihg3Snapshot,
        side: Ihg3Side,
        atr: Double,
        nowMs: Long,
    ): Ihg3State {
        val verdict = Ihg3Risk.evaluate(snapshot, side, s, config, atr, nowMs,
            portfolioEquity = portfolioEquity, portfolioMargin = portfolioMargin)
        var base = s.copy(scenario = verdict.scenario, scenarioCode = verdict.scenarioCode, riskBlocks = verdict.blocks,
            stormUntilMs = if (verdict.storm && s.stormUntilMs < nowMs) nowMs + 1_800_000L else s.stormUntilMs)
        if (!verdict.allowed) {
            val reason = verdict.blocks.joinToString("; ")
            val duplicate = base.counterfactuals.lastOrNull()?.let {
                it.reason == reason && nowMs - it.createdMs < 60_000L
            } == true
            if (!duplicate) {
                val cf = Ihg3Counterfactual(nowMs, side, snapshot.price, Ihg3Grid.step(snapshot.price, atr, config), reason)
                base = base.copy(counterfactuals = (base.counterfactuals + cf).takeLast(60))
            }
            return base
        }
        cycleCounter += 1
        val cycleId = cycleCounter.toString()
        val planned = Ihg3Grid.plan(config.id, cycleId, side, snapshot.price, atr, s.equity,
            cycleCounter, nowMs, config, rules)
        if (planned.isEmpty()) return base.copy(riskBlocks = listOf("C1: нога ниже minNotional"))
        val disaster = Ihg3Grid.disaster(side, planned, atr, config)
        return base.copy(
            legs = base.legs + planned, riskBlocks = emptyList(), generation = cycleCounter,
            anchorL = if (side == Ihg3Side.LONG) snapshot.price else base.anchorL,
            anchorS = if (side == Ihg3Side.SHORT) snapshot.price else base.anchorS,
            cycleStartedL = if (side == Ihg3Side.LONG) nowMs else base.cycleStartedL,
            cycleStartedS = if (side == Ihg3Side.SHORT) nowMs else base.cycleStartedS,
            disasterL = if (side == Ihg3Side.LONG) disaster else base.disasterL,
            disasterS = if (side == Ihg3Side.SHORT) disaster else base.disasterS,
            farTicksL = if (side == Ihg3Side.LONG) 0 else base.farTicksL,
            farTicksS = if (side == Ihg3Side.SHORT) 0 else base.farTicksS,
            lastReanchorL = if (side == Ihg3Side.LONG) nowMs else base.lastReanchorL,
            lastReanchorS = if (side == Ihg3Side.SHORT) nowMs else base.lastReanchorS,
        )
    }

    private fun cancelEntries(s: Ihg3State, side: Ihg3Side, nowMs: Long): Ihg3State = s.copy(
        legs = s.legs.map { if (it.side == side && it.activeEntry)
            it.copy(status = Ihg3LegStatus.CANCELLED, updatedMs = nowMs) else it },
    )

    private fun clearCycle(s: Ihg3State, side: Ihg3Side): Ihg3State =
        if (side == Ihg3Side.LONG) s.copy(anchorL = 0.0, cycleStartedL = 0L, disasterL = 0.0, farTicksL = 0)
        else s.copy(anchorS = 0.0, cycleStartedS = 0L, disasterS = 0.0, farTicksS = 0)

    private fun cleanupCycles(s: Ihg3State): Ihg3State {
        var out = s
        Ihg3Side.entries.forEach { side ->
            if (out.activeLegs(side).isEmpty()) out = clearCycle(out, side)
        }
        return out.copy(legs = out.legs.filter { it.activeEntry || it.openPosition || it.updatedMs == 0L ||
            it.updatedMs >= out.lastPriceMs - 86_400_000L }.takeLast(160))
    }

    private fun applyFunding(s: Ihg3State, snapshot: Ihg3Snapshot, nowMs: Long): Ihg3State {
        if (snapshot.nextFundingMs <= 0 || nowMs < snapshot.nextFundingMs || snapshot.nextFundingMs <= s.lastFundingMs) return s
        var longDelta = 0.0
        var shortDelta = 0.0
        s.openLegs(Ihg3Side.LONG).forEach { longDelta -= snapshot.fundingRate8h * snapshot.price * it.qty }
        s.openLegs(Ihg3Side.SHORT).forEach { shortDelta += snapshot.fundingRate8h * snapshot.price * it.qty }
        val delta = longDelta + shortDelta
        return s.copy(equity = s.equity + delta, realizedPnl = s.realizedPnl + delta,
            fundingPnl = s.fundingPnl + delta, fundingL = s.fundingL + longDelta, fundingS = s.fundingS + shortDelta,
            dayNetPnl = s.dayNetPnl + delta, lastFundingMs = snapshot.nextFundingMs)
    }

    private fun resolveCounterfactuals(s: Ihg3State, nowMs: Long): Ihg3State = s.copy(
        counterfactuals = s.counterfactuals.map { Ihg3Risk.resolveCounterfactual(it, s.lastPrice, nowMs) }.takeLast(60),
    )

    private fun recalc(s: Ihg3State): Ihg3State {
        val floating = Ihg3Side.entries.sumOf { s.floating(it) }
        val margin = s.legs.filter { it.openPosition }.sumOf { it.fillPrice * it.qty } / config.leverage
        return s.copy(floatingPnl = floating, marginUsed = margin)
    }
}
