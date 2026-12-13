package com.cryptobot.app.engine

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.abs

/** Детерминированное SIM-ядро IHG-3. Время приходит только параметром. */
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

    /** Горячее обновление ручек оператора: StateFlow, ноги, TP и история не пересоздаются. */
    fun updateConfig(updated: Ihg3Config) {
        require(updated.id == config.id && updated.symbol == config.symbol) { "config identity mismatch" }
        config = updated.normalized()
    }

    fun start() { _state.value = _state.value.copy(running = true, phase = Ihg3Phase.T0, tickError = "") }

    fun stop(nowMs: Long) {
        val now = _state.value
        _state.value = now.copy(
            running = false, phase = Ihg3Phase.T4,
            legs = now.legs.map { if (it.activeEntry) it.copy(status = Ihg3LegStatus.CANCELLED, updatedMs = nowMs) else it },
        )
    }

    /** Один входной поток сканера. Цена публикуется до торговых блоков и в finally. */
    fun onSnapshot(snapshot: Ihg3Snapshot, nowMs: Long = snapshot.priceAtMs) {
        require(snapshot.botId == config.id) { "snapshot botId mismatch" }
        var s = _state.value.copy(lastPrice = snapshot.price, lastPriceMs = snapshot.priceAtMs)
        _state.value = s
        try {
            if (snapshot.price <= 0) return
            s = rollDay(s, nowMs)
            val direction = Ihg3DirectionEngine.resolve(snapshot.candles1h, snapshot.candles4h, nowMs)
            val atr = Ihg3DirectionEngine.atr(Ihg3DirectionEngine.closed(snapshot.candles15m, 900_000L, nowMs))
            s = s.copy(direction = direction, chartCandles = snapshot.candles1m.takeLast(150))
            if (!s.running) { _state.value = s.copy(phase = Ihg3Phase.T4); return }
            if (direction != Ihg3Direction.MIXED) {
                val forbidden = if (direction == Ihg3Direction.LONG) Ihg3Side.SHORT else Ihg3Side.LONG
                s = cancelEntries(s, forbidden, nowMs)
            }
            s = applyFunding(s, snapshot, nowMs)
            s = fillEntries(s, snapshot, nowMs)
            s = fillTakeProfits(s, snapshot, nowMs)
            s = protectiveExits(s, atr, nowMs)
            s = reanchorEmpty(s, snapshot, atr, nowMs)
            s = openMissingCycles(s, snapshot, atr, nowMs)
            s = cleanupCycles(s)
            s = resolveCounterfactuals(s, nowMs)
            s = recalc(s)
            val scenario = scenarioOf(s, snapshot, atr, nowMs)
            val phase = when {
                !s.running -> Ihg3Phase.T4
                scenario == "ШТОРМ" || nowMs < s.quarantineUntilMs -> Ihg3Phase.T3
                Ihg3Side.entries.any { s.openLegs(it).isNotEmpty() } -> Ihg3Phase.T2
                Ihg3Side.entries.any { side -> s.activeLegs(side).any { it.activeEntry } } -> Ihg3Phase.T1
                else -> Ihg3Phase.T0
            }
            _state.value = s.copy(scenario = scenario, phase = phase, tickError = "")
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
        return s.copy(dayKeyUtc = day, dayStartEquity = s.equity, dayDeals = 0, dayWins = 0, dayNetPnl = 0.0)
    }

    private fun fillEntries(s: Ihg3State, snapshot: Ihg3Snapshot, nowMs: Long): Ihg3State {
        var out = s
        val ordered = s.legs.filter { it.status == Ihg3LegStatus.PLACED }
            .sortedWith(compareBy<Ihg3Leg> { it.side }.thenBy { it.level })
        ordered.forEach { leg ->
            if (!SimFillModel.touched(leg.side == Ihg3Side.LONG, leg.limitPrice, snapshot.price)) return@forEach
            val fill = SimFillModel.limitFill(leg.side == Ihg3Side.LONG, leg.limitPrice, snapshot.price)
            val feeRate = if (fill.isMaker) IHG3_MAKER else IHG3_TAKER
            val fee = fill.price * leg.qty * feeRate
            out = out.copy(
                equity = out.equity - fee, realizedPnl = out.realizedPnl - fee,
                feesPaid = out.feesPaid + fee, dayNetPnl = out.dayNetPnl - fee,
                legs = out.legs.map { if (it.id == leg.id) it.copy(
                    status = Ihg3LegStatus.TP_PLACED, fillPrice = fill.price, filledMs = nowMs,
                    entryFee = fee, updatedMs = nowMs) else it },
            )
        }
        return out
    }

    private fun fillTakeProfits(s: Ihg3State, snapshot: Ihg3Snapshot, nowMs: Long): Ihg3State {
        var out = s
        s.legs.filter { it.status == Ihg3LegStatus.TP_PLACED }.forEach { leg ->
            val touched = if (leg.side == Ihg3Side.LONG) snapshot.price >= leg.tpPrice else snapshot.price <= leg.tpPrice
            if (!touched) return@forEach
            val fill = SimFillModel.limitFill(leg.side != Ihg3Side.LONG, leg.tpPrice, snapshot.price)
            out = closeLeg(out, leg, fill.price, nowMs, fill.isMaker, disaster = false)
        }
        return out
    }

    private fun closeLeg(
        s: Ihg3State, leg: Ihg3Leg, price: Double, nowMs: Long, maker: Boolean, disaster: Boolean,
    ): Ihg3State {
        val fee = price * leg.qty * (if (maker) IHG3_MAKER else IHG3_TAKER)
        val gross = (if (leg.side == Ihg3Side.LONG) price - leg.fillPrice else leg.fillPrice - price) * leg.qty
        val delta = gross - fee
        val net = delta - leg.entryFee
        val round = Ihg3Round(leg.id, leg.side, price, nowMs, net)
        return s.copy(
            equity = s.equity + delta, realizedPnl = s.realizedPnl + delta,
            feesPaid = s.feesPaid + fee, dayNetPnl = s.dayNetPnl + delta,
            dayDeals = s.dayDeals + 1, dayWins = s.dayWins + if (net > 0) 1 else 0,
            legs = s.legs.map { if (it.id == leg.id) it.copy(status = Ihg3LegStatus.CLOSED,
                closePrice = price, closedMs = nowMs, netPnl = net, updatedMs = nowMs) else it },
            recentRounds = (s.recentRounds + round).takeLast(5000),
            quarantineUntilMs = if (disaster) nowMs + 4 * 3_600_000L else s.quarantineUntilMs,
        )
    }

    private fun protectiveExits(s: Ihg3State, atr: Double, nowMs: Long): Ihg3State {
        var out = s
        Ihg3Side.entries.forEach { side ->
            val open = out.openLegs(side)
            if (open.isEmpty()) return@forEach
            val started = if (side == Ihg3Side.LONG) out.cycleStartedL else out.cycleStartedS
            val disasterPrice = if (side == Ihg3Side.LONG) out.disasterL else out.disasterS
            val disaster = disasterPrice > 0 && if (side == Ihg3Side.LONG) out.lastPrice <= disasterPrice else out.lastPrice >= disasterPrice
            val timeout = started > 0 && nowMs - started >= config.maxCycleHours * 3_600_000L
            if (!disaster && !timeout) return@forEach
            out = cancelEntries(out, side, nowMs)
            open.forEach { leg ->
                val fill = SimFillModel.takerFill(leg.side == Ihg3Side.LONG, out.lastPrice)
                out = closeLeg(out, leg, fill.price, nowMs, maker = false, disaster = disaster)
            }
        }
        return out
    }

    private fun reanchorEmpty(s: Ihg3State, snapshot: Ihg3Snapshot, atr: Double, nowMs: Long): Ihg3State {
        if (atr <= 0) return s
        var out = s
        Ihg3Side.entries.forEach { side ->
            val active = out.activeLegs(side)
            if (active.isEmpty() || active.any { it.openPosition }) return@forEach
            val distance = Ihg3Grid.nearestDistanceAtr(side, active, out.lastPrice, atr) ?: return@forEach
            val oldFar = if (side == Ihg3Side.LONG) out.farTicksL else out.farTicksS
            val far = if (distance > 2.0) oldFar + 1 else 0
            out = if (side == Ihg3Side.LONG) out.copy(farTicksL = far) else out.copy(farTicksS = far)
            val lastMove = if (side == Ihg3Side.LONG) out.lastReanchorL else out.lastReanchorS
            if (far >= 2 && nowMs - lastMove >= 10_000L) {
                out = cancelEntries(out, side, nowMs)
                out = clearCycle(out, side)
                out = placeCycle(out, snapshot, side, atr, nowMs, reanchor = true)
            }
        }
        return out
    }

    private fun openMissingCycles(s: Ihg3State, snapshot: Ihg3Snapshot, atr: Double, nowMs: Long): Ihg3State {
        if (atr <= 0 || s.direction == Ihg3Direction.MIXED) return s
        val side = if (s.direction == Ihg3Direction.LONG) Ihg3Side.LONG else Ihg3Side.SHORT
        if (s.activeLegs(side).isNotEmpty()) return s
        return placeCycle(s, snapshot, side, atr, nowMs, reanchor = false)
    }

    private fun placeCycle(
        s: Ihg3State, snapshot: Ihg3Snapshot, side: Ihg3Side, atr: Double, nowMs: Long, reanchor: Boolean,
    ): Ihg3State {
        val verdict = Ihg3Risk.evaluate(snapshot, side, s, config, atr, nowMs)
        var base = s.copy(scenario = verdict.scenario, riskBlocks = verdict.blocks,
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
        var delta = 0.0
        s.legs.filter { it.openPosition }.forEach { leg ->
            val sign = if (leg.side == Ihg3Side.LONG) 1.0 else -1.0
            delta += -sign * snapshot.fundingRate8h * leg.fillPrice * leg.qty
        }
        return s.copy(equity = s.equity + delta, realizedPnl = s.realizedPnl + delta,
            fundingPnl = s.fundingPnl + delta, dayNetPnl = s.dayNetPnl + delta,
            lastFundingMs = snapshot.nextFundingMs)
    }

    private fun resolveCounterfactuals(s: Ihg3State, nowMs: Long): Ihg3State = s.copy(
        counterfactuals = s.counterfactuals.map { Ihg3Risk.resolveCounterfactual(it, s.lastPrice, nowMs) }.takeLast(60),
    )

    private fun scenarioOf(s: Ihg3State, snapshot: Ihg3Snapshot, atr: Double, nowMs: Long): String {
        val side = if (s.direction == Ihg3Direction.SHORT) Ihg3Side.SHORT else Ihg3Side.LONG
        return Ihg3Risk.evaluate(snapshot, side, s, config, atr, nowMs).scenario
    }

    private fun recalc(s: Ihg3State): Ihg3State {
        val floating = Ihg3Side.entries.sumOf { s.floating(it) }
        val margin = s.legs.filter { it.openPosition }.sumOf { it.fillPrice * it.qty } / config.leverage
        return s.copy(floatingPnl = floating, marginUsed = margin)
    }
}
