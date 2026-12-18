package com.cryptobot.app.engine

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Детерминированное SIM-ядро BOUNDED GRID 3+1 + AdvisorGate. */
class Ihg3Engine(
    config: Ihg3Config,
    private val rules: Ihg3Rules = Ihg3Rules(),
    restored: Ihg3State? = null,
) {
    @Volatile var config: Ihg3Config = config
        private set
    private val acceptedRestore = restored?.takeIf { it.algorithm == IHG3_ALGORITHM }
    private val _state = MutableStateFlow(acceptedRestore ?: Ihg3State(
        botId = config.id, symbol = config.symbol, equity = config.paperEquityUsdt,
        dayKeyUtc = 0L, dayStartEquity = config.paperEquityUsdt,
        migrationNote = "BOUNDED GRID 3+1: чистая SIM-эпоха; legacy-риск и параметры не принимаются",
    ))
    val state: StateFlow<Ihg3State> = _state
    private var cycleCounter = acceptedRestore?.generation ?: 0L
    private var recoveryPending = acceptedRestore != null
    private var portfolioEquity = 0.0
    private var portfolioMargin = 0.0

    fun updateConfig(updated: Ihg3Config) {
        require(updated.id == config.id && updated.symbol == config.symbol) { "config identity mismatch" }
        config = updated.normalized()
    }

    fun applyViewerState(snapshot: Ihg3State) {
        require(snapshot.botId == config.id && snapshot.symbol == config.symbol) { "viewer state identity mismatch" }
        _state.value = snapshot
    }

    fun updatePortfolioRisk(equity: Double, margin: Double) {
        portfolioEquity = equity
        portfolioMargin = margin
    }

    fun start() {
        _state.value = _state.value.copy(running = true, phase = Ihg3Phase.T0, tickError = "")
    }

    fun stop(nowMs: Long) {
        val now = _state.value
        _state.value = now.copy(
            running = false, phase = Ihg3Phase.T4,
            legs = now.legs.map { if (it.activeEntry) it.copy(status = Ihg3LegStatus.CANCELLED, updatedMs = nowMs) else it },
            runner = if (now.runner?.status == Ihg3RunnerStatus.OPEN) now.runner else null,
        )
    }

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
            val closed1h = Ihg3DirectionEngine.closed(snapshot.candles1h, 3_600_000L, nowMs)
            val advisor = AdvisorSignalEngine.evaluate(closed1h)
            val governor = when (advisor.direction) {
                Ihg3Direction.LONG -> Ihg3Governor.TREND_LONG
                Ihg3Direction.SHORT -> Ihg3Governor.TREND_SHORT
                Ihg3Direction.MIXED -> if (advisor.ready) Ihg3Governor.RANGE_CONFIRMED else Ihg3Governor.TRANSITION
            }
            val closed15 = Ihg3DirectionEngine.closed(snapshot.candles15m, 900_000L, nowMs)
            val atr = Ihg3DirectionEngine.atr(closed15)
            s = s.copy(
                direction = advisor.direction, governor = governor,
                advisorScore = advisor.score, advisorAdx = advisor.adx,
                advisorBull = advisor.bull, advisorBear = advisor.bear,
                chartCandles = snapshot.candles1m.takeLast(150),
                stasisWindowStartMs = if (s.stasisWindowStartMs == 0L) nowMs else s.stasisWindowStartMs,
            )
            if (!s.running) { _state.value = s.copy(phase = Ihg3Phase.T4); return }

            s = applyFunding(s, snapshot, nowMs)
            s = enforceGovernor(s, nowMs)
            s = manageRunner(s, snapshot, atr, nowMs, advisor, dataGap)
            s = protectGrid(s, snapshot, nowMs, advisor)
            if (!dataGap) {
                s = fillGridTakeProfits(s, snapshot, nowMs)
                s = fillGridEntries(s, snapshot, atr, nowMs)
                s = manageRunner(s, snapshot, atr, nowMs, advisor, dataGap = false)
            } else s = s.copy(riskBlocks = listOf("RESTORE/GAP: хронология не доказана, fills пропущены"))
            if (!recovering && !dataGap) s = openGrid(s, snapshot, atr, nowMs)
            s = syncDisplay(s)
            s = cleanup(s)
            s = recalc(s)
            val scenarioCode = Ihg3ScenarioLibrary.select(snapshot, s, config, atr, nowMs, recovering)
            val baseScenario = Ihg3ScenarioLibrary.template(scenarioCode).title
            val scenario = "D=${advisor.score} · ADX ${"%.0f".format(advisor.adx)} · $baseScenario · 3+1"
            val phase = when {
                !s.running -> Ihg3Phase.T4
                scenarioCode == Ihg3ScenarioCode.STORM_CLIMAX || nowMs < s.quarantineUntilMs -> Ihg3Phase.T3
                Ihg3Side.entries.any { s.openLegs(it).isNotEmpty() } -> Ihg3Phase.T2
                s.runner != null || Ihg3Side.entries.any { side -> s.activeLegs(side).any { it.activeEntry } } -> Ihg3Phase.T1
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

    private fun isGrid(leg: Ihg3Leg): Boolean = leg.level < Ihg3Grid.GRID_LEVELS
    private fun isRunner(leg: Ihg3Leg): Boolean = !isGrid(leg)
    private fun AdvisorSignalEngine.Signal.confirms(side: Ihg3Side): Boolean = when (side) {
        Ihg3Side.LONG -> direction == Ihg3Direction.LONG
        Ihg3Side.SHORT -> direction == Ihg3Direction.SHORT
    }

    private fun enforceGovernor(s: Ihg3State, nowMs: Long): Ihg3State {
        var out = s
        Ihg3Side.entries.forEach { side ->
            if (!Ihg3PositionGovernor.allows(s.governor, side)) out = cancelGridEntries(out, side, nowMs)
        }
        return out
    }

    private fun fillGridEntries(s: Ihg3State, snapshot: Ihg3Snapshot, atr: Double, nowMs: Long): Ihg3State {
        var out = s
        Ihg3Side.entries.forEach { side ->
            val leg = out.legs.filter { it.side == side && isGrid(it) && it.status == Ihg3LegStatus.PLACED }
                .sortedBy { it.level }
                .firstOrNull { SimFillModel.touched(side == Ihg3Side.LONG, it.limitPrice, snapshot.price) }
                ?: return@forEach
            val fill = SimFillModel.limitFill(side == Ihg3Side.LONG, leg.limitPrice, snapshot.price)
            if (fill.kind != SimFillModel.Kind.RESTING) {
                out = out.copy(
                    riskBlocks = (out.riskBlocks + "POSTONLY: рыночный с рождения вход отклонён").distinct(),
                    legs = out.legs.map { if (it.id == leg.id) it.copy(status = Ihg3LegStatus.CANCELLED, updatedMs = nowMs) else it },
                )
                return@forEach
            }
            val verdict = Ihg3Risk.evaluate(snapshot, side, out, config, atr, nowMs,
                candidateQty = leg.qty, candidatePrice = fill.price,
                portfolioEquity = portfolioEquity, portfolioMargin = portfolioMargin)
            if (!verdict.allowed) {
                out = out.copy(
                    riskBlocks = (out.riskBlocks + verdict.blocks).distinct(),
                    legs = out.legs.map { if (it.id == leg.id) it.copy(status = Ihg3LegStatus.CANCELLED, updatedMs = nowMs) else it },
                )
                return@forEach
            }
            val fee = fill.price * leg.qty * IHG3_MAKER
            val hasOpen = out.openLegs(side).any { isGrid(it) }
            val type = if (hasOpen) Ihg3TradeEventType.ADD else Ihg3TradeEventType.ENTRY
            val event = Ihg3TradeEvent("${config.id}-${nowMs}-${side}-GRID-${leg.level}-${type.name}",
                side, type, fill.price, leg.qty, nowMs, leg.level)
            out = out.copy(
                equity = out.equity - fee, realizedPnl = out.realizedPnl - fee,
                feesPaid = out.feesPaid + fee, dayNetPnl = out.dayNetPnl - fee,
                riskBlocks = emptyList(),
                legs = out.legs.map { if (it.id == leg.id) it.copy(
                    status = Ihg3LegStatus.FILLED, fillPrice = fill.price, filledMs = nowMs,
                    entryFee = fee, updatedMs = nowMs) else it },
                tradeEvents = out.tradeEvents + event,
            )
            out = recalc(out)
        }
        return out
    }

    private fun fillGridTakeProfits(s: Ihg3State, snapshot: Ihg3Snapshot, nowMs: Long): Ihg3State {
        var out = s
        Ihg3Side.entries.forEach { side ->
            val leg = out.openLegs(side).filter { isGrid(it) && it.tpPrice > 0 }
                .sortedBy { it.level }
                .firstOrNull {
                    if (side == Ihg3Side.LONG) snapshot.price >= it.tpPrice else snapshot.price <= it.tpPrice
                } ?: return@forEach
            val fill = SimFillModel.limitFill(side != Ihg3Side.LONG, leg.tpPrice, snapshot.price)
            out = closeLegs(out, listOf(leg), fill.price, nowMs, fill.isMaker,
                Ihg3TradeEventType.BASKET_TP, "GRID_TP_L${leg.level + 1}")
        }
        return out
    }

    private fun protectGrid(
        s: Ihg3State,
        snapshot: Ihg3Snapshot,
        nowMs: Long,
        advisor: AdvisorSignalEngine.Signal,
    ): Ihg3State {
        var out = s
        val closed = Ihg3DirectionEngine.closed(snapshot.candles1m, 60_000L, nowMs).lastOrNull()
        val low = min(out.lastPrice, closed?.low ?: out.lastPrice)
        val high = max(out.lastPrice, closed?.high ?: out.lastPrice)
        val gridRisk = out.legs.any { isGrid(it) && (it.activeEntry || it.openPosition) }
        if (!gridRisk) return out

        val upBreak = out.disasterS > 0 && high >= out.disasterS
        val downBreak = out.disasterL > 0 && low <= out.disasterL
        if (upBreak || downBreak) {
            val runnerSide = if (upBreak) Ihg3Side.LONG else Ihg3Side.SHORT
            val boundary = if (upBreak) out.disasterS else out.disasterL
            val anchor = if (upBreak) out.anchorS else out.anchorL
            val step = abs(boundary - anchor) / (Ihg3Grid.GRID_LEVELS + Ihg3Grid.BREAKOUT_BUFFER_STEPS)
            out = cancelGridEntries(out, null, nowMs)
            Ihg3Side.entries.forEach { side ->
                val open = out.openLegs(side).filter { isGrid(it) }
                if (open.isNotEmpty()) {
                    val fill = SimFillModel.takerFill(side != Ihg3Side.LONG, out.lastPrice)
                    out = closeLegs(out, open, fill.price, nowMs, maker = false,
                        Ihg3TradeEventType.DISASTER, "GRID_BOUNDARY")
                }
            }
            out = clearGrid(out).copy(quarantineUntilMs = nowMs + 3_600_000L)
            if (advisor.confirms(runnerSide) && step > 0) {
                cycleCounter += 1
                out = out.copy(runner = Ihg3Runner(runnerSide, cycleCounter.toString(),
                    Ihg3RunnerStatus.WAIT_CLOSE, boundary, step, createdMs = nowMs),
                    generation = cycleCounter, riskBlocks = emptyList())
            }
            return out
        }

        val started = maxOf(out.cycleStartedL, out.cycleStartedS)
        val timedOut = started > 0 && nowMs - started >= config.maxCycleHours * 3_600_000L &&
            Ihg3Side.entries.any { side -> out.openLegs(side).any { isGrid(it) } }
        if (timedOut) {
            out = cancelGridEntries(out, null, nowMs)
            Ihg3Side.entries.forEach { side ->
                val open = out.openLegs(side).filter { isGrid(it) }
                if (open.isNotEmpty()) {
                    val fill = SimFillModel.takerFill(side != Ihg3Side.LONG, out.lastPrice)
                    out = closeLegs(out, open, fill.price, nowMs, maker = false,
                        Ihg3TradeEventType.TIMEOUT, "GRID_TIMEOUT")
                }
            }
            out = clearGrid(out)
        }
        return out
    }

    private fun manageRunner(
        s: Ihg3State,
        snapshot: Ihg3Snapshot,
        atr: Double,
        nowMs: Long,
        advisor: AdvisorSignalEngine.Signal,
        dataGap: Boolean,
    ): Ihg3State {
        var out = s
        val runner = out.runner ?: return out
        if (runner.status != Ihg3RunnerStatus.OPEN && !advisor.confirms(runner.side)) {
            return out.copy(runner = null, riskBlocks = listOf("RUNNER: AdvisorGate отозвал подтверждение"))
        }
        if (runner.status != Ihg3RunnerStatus.OPEN && nowMs - runner.createdMs > 3_600_000L) {
            return out.copy(runner = null, riskBlocks = listOf("RUNNER: breakout/retest не подтверждён за 4 бара"))
        }
        val closed15 = Ihg3DirectionEngine.closed(snapshot.candles15m, 900_000L, nowMs).lastOrNull()
        when (runner.status) {
            Ihg3RunnerStatus.WAIT_CLOSE -> {
                val confirmed = closed15?.let {
                    if (runner.side == Ihg3Side.LONG) it.close > runner.boundary else it.close < runner.boundary
                } == true
                if (confirmed) out = out.copy(runner = runner.copy(status = Ihg3RunnerStatus.WAIT_RETEST))
            }
            Ihg3RunnerStatus.WAIT_RETEST -> {
                val failed = closed15?.let {
                    if (runner.side == Ihg3Side.LONG) it.close < runner.boundary else it.close > runner.boundary
                } == true
                if (failed) return out.copy(runner = null, riskBlocks = listOf("RUNNER: пробой не удержан"))
                if (dataGap) return out
                val bar = Ihg3DirectionEngine.closed(snapshot.candles1m, 60_000L, nowMs).lastOrNull()
                val retest = bar?.let {
                    if (runner.side == Ihg3Side.LONG)
                        it.low <= runner.boundary && it.close > runner.boundary && snapshot.price >= runner.boundary
                    else it.high >= runner.boundary && it.close < runner.boundary && snapshot.price <= runner.boundary
                } == true
                if (retest) out = openRunner(out, runner, snapshot, atr, nowMs)
            }
            Ihg3RunnerStatus.OPEN -> {
                val open = out.openLegs(runner.side).filter { isRunner(it) }
                if (open.isEmpty()) return out.copy(runner = null)
                val adverse = if (runner.side == Ihg3Side.LONG) snapshot.price <= runner.stopPrice
                    else snapshot.price >= runner.stopPrice
                if (adverse) {
                    val fill = SimFillModel.takerFill(runner.side != Ihg3Side.LONG, snapshot.price)
                    val reason = if ((runner.side == Ihg3Side.LONG && snapshot.price > runner.entryPrice) ||
                        (runner.side == Ihg3Side.SHORT && snapshot.price < runner.entryPrice))
                        Ihg3TradeEventType.BASKET_TP else Ihg3TradeEventType.DISASTER
                    out = closeLegs(out, open, fill.price, nowMs, maker = false, reason, "RUNNER_STOP")
                    return out.copy(runner = null, quarantineUntilMs = nowMs + 3_600_000L)
                }
                if (nowMs - runner.openedMs >= config.maxCycleHours * 3_600_000L) {
                    val fill = SimFillModel.takerFill(runner.side != Ihg3Side.LONG, snapshot.price)
                    out = closeLegs(out, open, fill.price, nowMs, maker = false,
                        Ihg3TradeEventType.TIMEOUT, "RUNNER_TIMEOUT")
                    return out.copy(runner = null)
                }
                val extreme = if (runner.side == Ihg3Side.LONG) max(runner.extremePrice, snapshot.price)
                    else min(runner.extremePrice, snapshot.price)
                val profitDistance = if (runner.side == Ihg3Side.LONG) extreme - runner.entryPrice
                    else runner.entryPrice - extreme
                var stop = runner.stopPrice
                if (profitDistance >= 2.0 * runner.step) {
                    val distance = max(runner.step, atr * config.tpAtrMult)
                    val candidate = if (runner.side == Ihg3Side.LONG) extreme - distance else extreme + distance
                    stop = if (runner.side == Ihg3Side.LONG) max(stop, candidate) else min(stop, candidate)
                } else if (profitDistance >= runner.step) {
                    val cost = runner.entryPrice * (2.0 * IHG3_TAKER + SimFillModel.TAKER_SLIPPAGE_PCT / 100.0)
                    val be = if (runner.side == Ihg3Side.LONG) runner.entryPrice + cost else runner.entryPrice - cost
                    stop = if (runner.side == Ihg3Side.LONG) max(stop, be) else min(stop, be)
                }
                out = out.copy(
                    runner = runner.copy(stopPrice = stop, extremePrice = extreme),
                    legs = out.legs.map { if (isRunner(it) && it.openPosition) it.copy(tpPrice = stop, updatedMs = nowMs) else it },
                )
            }
        }
        return out
    }

    private fun openRunner(
        s: Ihg3State,
        runner: Ihg3Runner,
        snapshot: Ihg3Snapshot,
        atr: Double,
        nowMs: Long,
    ): Ihg3State {
        val fill = SimFillModel.takerFill(runner.side == Ihg3Side.LONG, snapshot.price)
        val stopDistance = max(runner.step, atr * config.stopAtrMult)
        val stop = if (runner.side == Ihg3Side.LONG) runner.boundary - stopDistance else runner.boundary + stopDistance
        val risk = s.equity * config.campaignRiskPct / 100.0 * config.runnerRiskShare
        val perUnitRisk = abs(fill.price - stop) + fill.price * Ihg3Grid.cycleCostRate()
        if (risk <= 0 || perUnitRisk <= 0) return s.copy(runner = null)
        val qty = Ihg3Grid.roundDown(risk / perUnitRisk, rules.qtyStep)
        if (qty < rules.minQty || qty * fill.price < rules.minNotional)
            return s.copy(runner = null, riskBlocks = listOf("RUNNER: объём ниже minNotional"))
        val verdict = Ihg3Risk.evaluate(snapshot, runner.side, s, config, atr, nowMs,
            candidateQty = qty, candidatePrice = fill.price,
            portfolioEquity = portfolioEquity, portfolioMargin = portfolioMargin, forRunner = true)
        if (!verdict.allowed) return s.copy(runner = null, riskBlocks = verdict.blocks)
        val fee = fill.price * qty * IHG3_TAKER
        val id = "${config.id}-${runner.cycleId}-${runner.side}-RUNNER-${runner.createdMs}"
        val leg = Ihg3Leg(id, runner.cycleId, runner.side, Ihg3Grid.GRID_LEVELS, runner.createdMs.toInt(),
            qty, snapshot.price, stop, Ihg3LegStatus.FILLED, nowMs, nowMs,
            fill.price, nowMs, entryFee = fee, clientOrderId = id.take(36), riskUsdt = risk)
        val event = Ihg3TradeEvent("${config.id}-${nowMs}-${runner.side}-RUNNER", runner.side,
            Ihg3TradeEventType.ENTRY, fill.price, qty, nowMs, Ihg3Grid.GRID_LEVELS)
        return s.copy(
            equity = s.equity - fee, realizedPnl = s.realizedPnl - fee,
            feesPaid = s.feesPaid + fee, dayNetPnl = s.dayNetPnl - fee,
            legs = s.legs + leg, tradeEvents = s.tradeEvents + event,
            runner = runner.copy(status = Ihg3RunnerStatus.OPEN, qty = qty, entryPrice = fill.price,
                stopPrice = stop, extremePrice = fill.price, openedMs = nowMs),
            riskBlocks = emptyList(),
        )
    }

    private fun closeLegs(
        s: Ihg3State,
        closing: List<Ihg3Leg>,
        price: Double,
        nowMs: Long,
        maker: Boolean,
        reason: Ihg3TradeEventType,
        reasonDetail: String,
    ): Ihg3State {
        val ids = closing.map { it.id }.toSet()
        val open = s.legs.filter { it.id in ids && it.openPosition }
        val qty = open.sumOf { it.qty }
        if (qty <= 0 || price <= 0) return s
        val side = open.first().side
        val totalSideQty = s.qty(side)
        val funding = s.funding(side) * if (totalSideQty > 0) qty / totalSideQty else 0.0
        val entryFees = open.sumOf { it.entryFee }
        val gross = open.sumOf {
            (if (side == Ihg3Side.LONG) price - it.fillPrice else it.fillPrice - price) * it.qty
        }
        val exitFee = price * qty * (if (maker) IHG3_MAKER else IHG3_TAKER)
        val delta = gross - exitFee
        val net = gross - exitFee - entryFees + funding
        val cycleId = open.minOf { it.cycleId }
        val mfe = open.sumOf { leg ->
            val extreme = leg.mfePrice.takeIf { it > 0 } ?: leg.fillPrice
            (if (side == Ihg3Side.LONG) extreme - leg.fillPrice else leg.fillPrice - extreme) * leg.qty
        }
        val mae = open.sumOf { leg ->
            val extreme = leg.maePrice.takeIf { it > 0 } ?: leg.fillPrice
            (if (side == Ihg3Side.LONG) leg.fillPrice - extreme else extreme - leg.fillPrice) * leg.qty
        }
        val round = Ihg3Round("$reasonDetail-$cycleId-$nowMs", side, price, nowMs, net,
            qty, entryFees, funding, exitFee, reasonDetail,
            cycleId = cycleId, component = if (open.all { isRunner(it) }) "RUNNER" else "GRID",
            openedMs = open.minOf { if (it.filledMs > 0) it.filledMs else it.createdMs },
            grossPnl = gross, mfeUsdt = mfe, maeUsdt = mae,
            riskUsdt = open.sumOf { it.riskUsdt })
        val event = Ihg3TradeEvent("${config.id}-${nowMs}-${side}-${reasonDetail}", side, reason,
            price, qty, nowMs, open.minOf { it.level }, net)
        return s.copy(
            equity = s.equity + delta, realizedPnl = s.realizedPnl + delta,
            feesPaid = s.feesPaid + exitFee, dayNetPnl = s.dayNetPnl + delta,
            dayDeals = s.dayDeals + 1, dayWins = s.dayWins + if (net > 0) 1 else 0,
            fundingL = if (side == Ihg3Side.LONG) s.fundingL - funding else s.fundingL,
            fundingS = if (side == Ihg3Side.SHORT) s.fundingS - funding else s.fundingS,
            legs = s.legs.map { leg ->
                if (leg.id !in ids || !leg.openPosition) leg else {
                    val legGross = (if (side == Ihg3Side.LONG) price - leg.fillPrice else leg.fillPrice - price) * leg.qty
                    val legExitFee = price * leg.qty * (if (maker) IHG3_MAKER else IHG3_TAKER)
                    val legFunding = funding * leg.qty / qty
                    leg.copy(status = Ihg3LegStatus.CLOSED, closePrice = price, closedMs = nowMs,
                        netPnl = legGross - leg.entryFee - legExitFee + legFunding, updatedMs = nowMs)
                }
            },
            recentRounds = s.recentRounds + round,
            tradeEvents = s.tradeEvents + event,
        )
    }

    private fun openGrid(s: Ihg3State, snapshot: Ihg3Snapshot, atr: Double, nowMs: Long): Ihg3State {
        if (atr <= 0 || s.runner != null || s.governor == Ihg3Governor.TRANSITION) return s
        if (s.legs.any { isGrid(it) && (it.activeEntry || it.openPosition) }) return s
        if (nowMs < s.quarantineUntilMs) return s
        val closed15 = Ihg3DirectionEngine.closed(snapshot.candles15m, 900_000L, nowMs)
        val spread = if (snapshot.bid > 0 && snapshot.ask > snapshot.bid) snapshot.ask - snapshot.bid else 0.0
        var anchor = if (snapshot.bid > 0 && snapshot.ask > snapshot.bid)
            (snapshot.bid + snapshot.ask) / 2.0 else snapshot.price
        if (s.quarantineUntilMs > 0) {
            val window = closed15.takeLast(4)
            if (window.size < 4) return s
            val provisionalStep = Ihg3Grid.step(anchor, atr, config, spread)
            val range = window.maxOf { it.high } - window.minOf { it.low }
            if (range > 2.0 * provisionalStep)
                return s.copy(riskBlocks = listOf("REENTRY: после границы ещё нет консолидации 4×15m"))
            val volume = window.sumOf { it.volume }
            anchor = if (volume > 0) window.sumOf { it.close * it.volume } / volume else window.map { it.close }.average()
        }
        val step = Ihg3Grid.step(anchor, atr, config, spread)
        val sizing = Ihg3Grid.sizing(anchor, step, s.equity, config, rules)
        if (config.gridTargetNetTpUsdt > 0 && sizing.targetQty <= 0)
            return s.copy(riskBlocks = listOf("TARGET_TP: шаг сетки не покрывает комиссии либо цена/цель невалидна"))
        if (config.gridTargetNetTpUsdt > 0 && !sizing.targetFitsRisk)
            return s.copy(riskBlocks = listOf(
                "TARGET_TP: цель ${"%.2f".format(config.gridTargetNetTpUsdt)} USDT/нога требует риск grid " +
                    "${"%.2f".format(sizing.requiredGridRisk)} USDT (R=${"%.2f".format(sizing.requiredCampaignRiskPct)}% equity); " +
                    "увеличь R или уменьши целевой TP"))
        val qty = sizing.qty
        if (qty < rules.minQty || qty * anchor < rules.minNotional)
            return s.copy(riskBlocks = listOf("C1: размер ноги ниже minNotional"))
        cycleCounter += 1
        val cycleId = cycleCounter.toString()
        var out = s
        val blocks = mutableListOf<String>()
        Ihg3Side.entries.forEach { side ->
            if (!Ihg3PositionGovernor.allows(s.governor, side)) return@forEach
            val verdict = Ihg3Risk.evaluate(snapshot, side, s, config, atr, nowMs,
                candidateQty = qty, candidatePrice = anchor,
                portfolioEquity = portfolioEquity, portfolioMargin = portfolioMargin)
            if (!verdict.allowed) {
                blocks += verdict.blocks
                return@forEach
            }
            val planned = Ihg3Grid.plan(config.id, cycleId, side, anchor, step, qty,
                cycleCounter, nowMs, rules)
            if (planned.size != Ihg3Grid.GRID_LEVELS) {
                blocks += "C1: неполная grid-лестница"
                return@forEach
            }
            val disaster = Ihg3Grid.disaster(side, anchor, step)
            out = out.copy(
                legs = out.legs + planned,
                anchorL = if (side == Ihg3Side.LONG) anchor else out.anchorL,
                anchorS = if (side == Ihg3Side.SHORT) anchor else out.anchorS,
                cycleStartedL = if (side == Ihg3Side.LONG) nowMs else out.cycleStartedL,
                cycleStartedS = if (side == Ihg3Side.SHORT) nowMs else out.cycleStartedS,
                disasterL = if (side == Ihg3Side.LONG) disaster else out.disasterL,
                disasterS = if (side == Ihg3Side.SHORT) disaster else out.disasterS,
                lastReanchorL = if (side == Ihg3Side.LONG) nowMs else out.lastReanchorL,
                lastReanchorS = if (side == Ihg3Side.SHORT) nowMs else out.lastReanchorS,
            )
        }
        return out.copy(generation = cycleCounter, quarantineUntilMs = 0L,
            riskBlocks = blocks.distinct(), scenario = "BOUNDED GRID 3+1")
    }

    private fun cancelGridEntries(s: Ihg3State, side: Ihg3Side?, nowMs: Long): Ihg3State = s.copy(
        legs = s.legs.map {
            if (isGrid(it) && it.activeEntry && (side == null || it.side == side))
                it.copy(status = Ihg3LegStatus.CANCELLED, updatedMs = nowMs) else it
        },
    )

    private fun clearGrid(s: Ihg3State): Ihg3State = s.copy(
        anchorL = 0.0, anchorS = 0.0, cycleStartedL = 0L, cycleStartedS = 0L,
        disasterL = 0.0, disasterS = 0.0, farTicksL = 0, farTicksS = 0,
    )

    private fun syncDisplay(s: Ihg3State): Ihg3State {
        val activeRunner = s.runner
        fun values(side: Ihg3Side): Triple<Double, Double, Double> {
            val open = s.openLegs(side)
            val qty = open.sumOf { it.qty }
            if (qty <= 0) return Triple(0.0, 0.0, 0.0)
            val notional = open.sumOf { it.fillPrice * it.qty }
            val entryFees = open.sumOf { it.entryFee }
            val funding = s.funding(side)
            val exitRate = IHG3_TAKER + SimFillModel.TAKER_SLIPPAGE_PCT / 100.0
            val be = if (side == Ihg3Side.LONG)
                (notional + entryFees - funding) / (qty * (1.0 - exitRate))
                else (notional - entryFees + funding) / (qty * (1.0 + exitRate))
            val grid = open.filter { isGrid(it) && it.tpPrice > 0 }
            val tp = when {
                grid.isNotEmpty() && side == Ihg3Side.LONG -> grid.minOf { it.tpPrice }
                grid.isNotEmpty() -> grid.maxOf { it.tpPrice }
                activeRunner?.status == Ihg3RunnerStatus.OPEN && activeRunner.side == side -> activeRunner.stopPrice
                else -> 0.0
            }
            val net = grid.sumOf { Ihg3Grid.economicRoundNet(side, it.fillPrice, it.tpPrice, it.qty) } + funding
            return Triple(be, tp, net)
        }
        val long = values(Ihg3Side.LONG)
        val short = values(Ihg3Side.SHORT)
        return s.copy(
            breakevenL = long.first, takeProfitL = long.second, takeProfitNetL = long.third,
            breakevenS = short.first, takeProfitS = short.second, takeProfitNetS = short.third,
            tpVersionL = s.tpVersionL + if (long.second != s.takeProfitL) 1 else 0,
            tpVersionS = s.tpVersionS + if (short.second != s.takeProfitS) 1 else 0,
        )
    }

    private fun cleanup(s: Ihg3State): Ihg3State = s.copy(
        legs = s.legs.filter { it.activeEntry || it.openPosition || it.updatedMs == 0L ||
            it.updatedMs >= s.lastPriceMs - 86_400_000L }.takeLast(160),
        counterfactuals = s.counterfactuals.map { Ihg3Risk.resolveCounterfactual(it, s.lastPrice, s.lastPriceMs) }.takeLast(60),
    )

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

    private fun recalc(s: Ihg3State): Ihg3State {
        val marked = if (s.lastPrice <= 0) s.legs else s.legs.map { leg ->
            if (!leg.openPosition) leg else {
                val mfeBase = leg.mfePrice.takeIf { it > 0 } ?: leg.fillPrice
                val maeBase = leg.maePrice.takeIf { it > 0 } ?: leg.fillPrice
                if (leg.side == Ihg3Side.LONG) leg.copy(
                    mfePrice = max(mfeBase, s.lastPrice), maePrice = min(maeBase, s.lastPrice))
                else leg.copy(mfePrice = min(mfeBase, s.lastPrice), maePrice = max(maeBase, s.lastPrice))
            }
        }
        val floating = Ihg3Side.entries.sumOf { s.floating(it) }
        val margin = marked.filter { it.openPosition }.sumOf { it.fillPrice * it.qty } / config.leverage
        return s.copy(legs = marked, floatingPnl = floating, marginUsed = margin)
    }
}
