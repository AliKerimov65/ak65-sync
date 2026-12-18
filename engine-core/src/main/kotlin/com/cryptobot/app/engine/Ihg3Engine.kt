package com.cryptobot.app.engine

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Детерминированный SIM-перенос bybit_hedge_grid.py: fixed grid + hedge lock. */
class Ihg3Engine(
    config: Ihg3Config,
    private val defaultRules: Ihg3Rules = Ihg3Rules(),
    restored: Ihg3State? = null,
) {
    @Volatile var config: Ihg3Config = config.normalized()
        private set
    private val acceptedRestore = restored?.takeIf { it.algorithm == IHG3_ALGORITHM }
    private val _state = MutableStateFlow(acceptedRestore ?: Ihg3State(
        botId = config.id, symbol = config.symbol, equity = config.paperEquityUsdt,
        dayStartEquity = config.paperEquityUsdt,
        migrationNote = "FIXED HEDGE GRID: чистая SIM-эпоха; 3+1, runner и старый риск не принимаются",
    ))
    val state: StateFlow<Ihg3State> = _state
    private var cycleCounter = acceptedRestore?.generation ?: 0L
    private var recoveryPending = acceptedRestore != null
    private val priceHistory = java.util.ArrayDeque<Pair<Long, Double>>()

    fun updateConfig(updated: Ihg3Config) {
        require(updated.id == config.id && updated.symbol == config.symbol) { "config identity mismatch" }
        config = updated.normalized()
        val s = _state.value
        if (s.legs.none { it.activeEntry || it.openPosition }) {
            // На пустой сессии новые настройки образуют новый P0. Открытый риск не пересчитывается.
            _state.value = clearSession(s)
        }
    }

    fun applyViewerState(snapshot: Ihg3State) {
        require(snapshot.botId == config.id && snapshot.symbol == config.symbol) { "viewer state identity mismatch" }
        _state.value = snapshot
    }

    fun updatePortfolioRisk(equity: Double, margin: Double) = Unit

    fun start() {
        _state.value = _state.value.copy(running = true, phase = Ihg3Phase.T0, tickError = "")
    }

    /** Как shutdown в Python: снимаются только входы; позиции и их TP сохраняются. */
    fun stop(nowMs: Long) {
        val s = _state.value
        _state.value = cancelEntries(s.copy(running = false, phase = Ihg3Phase.T4), nowMs)
    }

    /** Ручной close: единственный штатный способ закрыть корзину независимо от знака PnL. */
    fun manualClose(price: Double, nowMs: Long): Boolean {
        val s = _state.value
        if (price <= 0 || s.legs.none { it.activeEntry || it.openPosition }) return false
        val closed = closeAll(cancelEntries(s, nowMs), price, nowMs, Ihg3TradeEventType.MANUAL_CLOSE, "MANUAL_CLOSE")
        _state.value = clearSession(closed).copy(running = false, phase = Ihg3Phase.T4)
        return true
    }

    fun onSnapshot(snapshot: Ihg3Snapshot, nowMs: Long = snapshot.priceAtMs) {
        require(snapshot.botId == config.id) { "snapshot botId mismatch" }
        if (!snapshot.hasFiniteMarketData()) {
            _state.value = _state.value.copy(
                tickError = "DATA: NaN/Infinity в снимке Bybit; тик отклонён, состояние сохранено",
                riskBlocks = listOf("DATA: нечисловой снимок отклонён"),
            )
            return
        }
        val previousPriceMs = _state.value.lastPriceMs
        var s = recalc(_state.value.copy(
            lastPrice = snapshot.price, lastPriceMs = snapshot.priceAtMs,
            riskBlocks = emptyList(), runner = null,
        ))
        _state.value = s
        try {
            if (snapshot.price <= 0) return
            val recovering = recoveryPending
            val dataGap = recovering || (previousPriceMs > 0 && nowMs - previousPriceMs > 60_000L)
            recoveryPending = false
            val rules = snapshot.rules ?: defaultRules
            s = rollDay(s, nowMs).copy(
                chartCandles = snapshot.candles1m.takeLast(150),
                stasisWindowStartMs = if (s.stasisWindowStartMs == 0L) nowMs else s.stasisWindowStartMs,
            )
            if (!s.running) { _state.value = s.copy(phase = Ihg3Phase.T4); return }
            s = applyFunding(s, snapshot, nowMs)
            val knifeResult = updateKnife(s, snapshot, nowMs)
            s = knifeResult.first
            val knife = knifeResult.second
            if (!dataGap) {
                var allowReconcile = true
                if (s.lockSide != null) {
                    s = manageLock(s, rules, nowMs)
                } else {
                    s = fillGridTakeProfits(s, nowMs)
                    s = fillGridEntries(s, nowMs)
                    s = maybeLock(s, knife, rules, nowMs)
                    if (s.lockSide == null) {
                        val beforeBasket = s.recentRounds.size
                        s = maybeCloseBasket(s, nowMs)
                        allowReconcile = s.recentRounds.size == beforeBasket
                    }
                }
                if (allowReconcile) s = reconcileGrid(s, knife, rules, nowMs)
            } else {
                s = s.copy(riskBlocks = listOf("RESTORE/GAP: хронология не доказана, fills и новые ордера пропущены"))
            }
            s = recalc(syncDisplay(s))
            s = cleanup(s)
            val locked = s.lockSide != null
            val scenario = when {
                locked -> "ХЕДЖ-ЛОК ${s.lockSide} · TP сетки заморожены"
                nowMs < s.knifeUntilMs -> "НОЖ · входы сняты до успокоения"
                s.breachSinceMs > 0 -> "BREACH · подтверждение 60 с"
                else -> "FIXED GRID · P0 ${fmt(s.anchorL)} · шаг ${s.sessionStepPct}%"
            }
            val phase = when {
                !s.running -> Ihg3Phase.T4
                knife -> Ihg3Phase.T3
                s.legs.any { it.openPosition } -> Ihg3Phase.T2
                s.legs.any { it.activeEntry } || s.anchorL > 0 -> Ihg3Phase.T1
                else -> Ihg3Phase.T0
            }
            _state.value = s.copy(
                scenario = scenario,
                scenarioCode = if (locked) Ihg3ScenarioCode.EXPOSURE_HEDGE_LIMIT
                    else if (knife) Ihg3ScenarioCode.STORM_CLIMAX else Ihg3ScenarioCode.RANGE_CONFIRMED,
                governor = if (knife) Ihg3Governor.TRANSITION else Ihg3Governor.RANGE_CONFIRMED,
                direction = Ihg3Direction.MIXED,
                advisorScore = 0, advisorAdx = 0.0, advisorBull = 0, advisorBear = 0,
                phase = phase, tickError = "",
            )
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

    private fun updateKnife(s: Ihg3State, snapshot: Ihg3Snapshot, nowMs: Long): Pair<Ihg3State, Boolean> {
        priceHistory.add(nowMs to snapshot.price)
        while (priceHistory.isNotEmpty() && nowMs - priceHistory.first.first > 60_000L) priceHistory.removeFirst()
        val prices = priceHistory.map { it.second }
        val rangePct = if (prices.isEmpty() || snapshot.price <= 0) 0.0
            else (prices.max() - prices.min()) / snapshot.price
        val step = (s.sessionStepPct.takeIf { it > 0 } ?: config.gridStepPct) / 100.0
        val knifeMove = rangePct > maxOf(0.010, 2.0 * step)
        val until = if (knifeMove) nowMs + 120_000L else s.knifeUntilMs
        val mark = snapshot.markPrice.takeIf { it > 0 } ?: snapshot.price
        val markKnife = mark > 0 && abs(snapshot.price - mark) / mark > 0.003
        val knife = nowMs < until || markKnife
        return s.copy(knifeUntilMs = until) to knife
    }

    private fun reconcileGrid(s: Ihg3State, knife: Boolean, rules: Ihg3Rules, nowMs: Long): Ihg3State {
        var out = s
        if (!out.running || out.lockSide != null) return out
        if (out.anchorL <= 0 || out.sessionQty <= 0) out = startSession(out, rules, nowMs)
        if (out.anchorL <= 0 || out.sessionQty <= 0) return out
        if (knife) return cancelEntries(out, nowMs).copy(
            riskBlocks = (out.riskBlocks + "НОЖ: PostOnly-входы сняты; TP открытых ног сохранены").distinct())
        val n = out.sessionLevels
        Ihg3Side.entries.forEach { side ->
            val full = out.openGridLegs(side).size
            val active = out.legs.filter { it.side == side && !it.isLock && it.activeEntry }
            val sign = if (side == Ihg3Side.SHORT) 1 else -1
            val entryPrice = if (full < n) Ihg3Grid.level(out.anchorL, out.sessionStepPct,
                sign * (full + 1), rules.tickSize) else 0.0
            val resting = full < n && ((side == Ihg3Side.SHORT && out.lastPrice < entryPrice - rules.tickSize) ||
                (side == Ihg3Side.LONG && out.lastPrice > entryPrice + rules.tickSize))
            if (!resting && active.isNotEmpty()) out = cancelEntries(out, nowMs, side)
            if (resting && active.isEmpty()) {
                val leg = Ihg3Grid.entry(config.id, out.generation.toString(), side, full,
                    out.anchorL, out.sessionStepPct, out.sessionQty, nowMs, rules)
                if (leg == null) out = out.copy(riskBlocks = (out.riskBlocks + "GRID: невалидный уровень").distinct())
                else out = out.copy(legs = out.legs + leg)
            } else if (resting && active.any { it.level != full }) {
                out = cancelEntries(out, nowMs, side)
                val leg = Ihg3Grid.entry(config.id, out.generation.toString(), side, full,
                    out.anchorL, out.sessionStepPct, out.sessionQty, nowMs, rules)
                if (leg != null) out = out.copy(legs = out.legs + leg)
            }
            // TP каждой ноги j — на уровень ближе к P0; геометрия не двигается.
            out = out.copy(legs = out.legs.map { leg ->
                if (leg.side != side || leg.isLock || !leg.openPosition) leg else {
                    val tp = Ihg3Grid.level(out.anchorL, out.sessionStepPct, sign * leg.level, rules.tickSize)
                    if (tp != leg.tpPrice) leg.copy(tpPrice = tp, status = Ihg3LegStatus.TP_PLACED, updatedMs = nowMs) else leg
                }
            })
        }
        return out
    }

    private fun startSession(s: Ihg3State, rules: Ihg3Rules, nowMs: Long): Ihg3State {
        val sizing = Ihg3Grid.sizing(s.lastPrice, config, rules)
        if (sizing.block.isNotBlank()) return s.copy(riskBlocks = (s.riskBlocks + sizing.block).distinct())
        cycleCounter += 1
        val upper = Ihg3Grid.boundary(s.lastPrice, config.gridStepPct, config.levels, true)
        val lower = Ihg3Grid.boundary(s.lastPrice, config.gridStepPct, config.levels, false)
        return s.copy(
            anchorL = s.lastPrice, anchorS = s.lastPrice, disasterL = lower, disasterS = upper,
            sessionQty = sizing.qty, sessionLevels = config.levels, sessionStepPct = config.gridStepPct,
            sessionMargin = config.paperEquityUsdt, sessionLeverage = config.leverage,
            sessionStartedMs = nowMs, basketBaseRealized = s.realizedPnl,
            generation = cycleCounter, cycleStartedL = nowMs, cycleStartedS = nowMs,
            migrationNote = "P0 зафиксирован; плановый минус на границе ≈${"%.2f".format(sizing.maxBoundaryLoss)} USDT; стопов нет",
        )
    }

    private fun fillGridEntries(s: Ihg3State, nowMs: Long): Ihg3State {
        var out = s
        val candidates = out.legs.filter { !it.isLock && it.status == Ihg3LegStatus.PLACED }
        candidates.forEach { leg ->
            val long = leg.side == Ihg3Side.LONG
            if (!SimFillModel.touched(long, leg.limitPrice, out.lastPrice)) return@forEach
            val fill = SimFillModel.limitFill(long, leg.limitPrice, out.lastPrice)
            if (fill.kind != SimFillModel.Kind.RESTING) {
                out = out.copy(
                    riskBlocks = (out.riskBlocks + "POSTONLY: рыночный с рождения вход отклонён").distinct(),
                    legs = out.legs.map { if (it.id == leg.id) it.copy(status = Ihg3LegStatus.CANCELLED, updatedMs = nowMs) else it },
                )
                return@forEach
            }
            val fee = fill.price * leg.qty * IHG3_MAKER
            val hasOpen = out.openGridLegs(leg.side).isNotEmpty()
            val type = if (hasOpen) Ihg3TradeEventType.ADD else Ihg3TradeEventType.ENTRY
            val event = Ihg3TradeEvent("${config.id}-${nowMs}-${leg.side}-G${leg.level}-${type.name}",
                leg.side, type, fill.price, leg.qty, nowMs, leg.level)
            out = out.copy(
                equity = out.equity - fee, realizedPnl = out.realizedPnl - fee,
                feesPaid = out.feesPaid + fee, dayNetPnl = out.dayNetPnl - fee,
                legs = out.legs.map { if (it.id == leg.id) it.copy(
                    status = Ihg3LegStatus.FILLED, fillPrice = fill.price, filledMs = nowMs,
                    entryFee = fee, updatedMs = nowMs) else it },
                tradeEvents = out.tradeEvents + event,
            )
        }
        return recalc(out)
    }

    private fun fillGridTakeProfits(s: Ihg3State, nowMs: Long): Ihg3State {
        var out = s
        val open = out.legs.filter { !it.isLock && it.openPosition && it.tpPrice > 0 }
        open.forEach { leg ->
            val touched = if (leg.side == Ihg3Side.LONG) out.lastPrice >= leg.tpPrice else out.lastPrice <= leg.tpPrice
            if (!touched) return@forEach
            val fill = SimFillModel.limitFill(leg.side == Ihg3Side.SHORT, leg.tpPrice, out.lastPrice)
            out = closeLegs(out, listOf(leg), fill.price, nowMs, fill.isMaker,
                Ihg3TradeEventType.BASKET_TP, "GRID_TP_L${leg.level + 1}")
        }
        return recalc(out)
    }

    private fun maybeLock(s: Ihg3State, knife: Boolean, rules: Ihg3Rules, nowMs: Long): Ihg3State {
        val upper = s.disasterS > 0 && s.lastPrice >= s.disasterS && s.gridQty(Ihg3Side.SHORT) > 0
        val lower = s.disasterL > 0 && s.lastPrice <= s.disasterL && s.gridQty(Ihg3Side.LONG) > 0
        if (!upper && !lower) return s.copy(breachSinceMs = 0L)
        if (knife) return s.copy(breachSinceMs = 0L,
            riskBlocks = (s.riskBlocks + "BREACH: на ноже лок запрещён").distinct())
        val since = if (s.breachSinceMs > 0) s.breachSinceMs else nowMs
        if (nowMs - since < 60_000L) return s.copy(breachSinceMs = since,
            riskBlocks = (s.riskBlocks + "BREACH: жду 60 с спокойного подтверждения").distinct())
        val under = if (upper) Ihg3Side.SHORT else Ihg3Side.LONG
        val other = if (under == Ihg3Side.LONG) Ihg3Side.SHORT else Ihg3Side.LONG
        val size = Ihg3Grid.roundDown(s.gridQty(under) - s.gridQty(other), rules.qtyStep)
        if (size < rules.minQty) return s.copy(breachSinceMs = since,
            riskBlocks = (s.riskBlocks + "LOCK: встречный объём уже покрывает опасную сторону").distinct())
        val fill = SimFillModel.takerFill(other == Ihg3Side.LONG, s.lastPrice)
        val fee = fill.price * size * IHG3_TAKER
        val id = "${config.id}-${s.generation}-LOCK-$nowMs"
        val leg = Ihg3Leg(id, s.generation.toString(), other, Ihg3Grid.LOCK_LEVEL,
            s.generation.toInt(), size, fill.price, 0.0, Ihg3LegStatus.FILLED, nowMs, nowMs,
            fill.price, nowMs, entryFee = fee, clientOrderId = id.take(36), riskUsdt = fill.price * size * 0.005)
        val event = Ihg3TradeEvent("${config.id}-LOCK-$nowMs", other, Ihg3TradeEventType.LOCK_ENTRY,
            fill.price, size, nowMs, Ihg3Grid.LOCK_LEVEL)
        return cancelEntries(s, nowMs).copy(
            equity = s.equity - fee, realizedPnl = s.realizedPnl - fee,
            feesPaid = s.feesPaid + fee, dayNetPnl = s.dayNetPnl - fee,
            legs = cancelEntries(s, nowMs).legs + leg, tradeEvents = s.tradeEvents + event,
            lockSide = other, lockEntry = fill.price, lockPeakPct = 0.0,
            lockArmed = false, breachSinceMs = 0L,
        )
    }

    private fun manageLock(s: Ihg3State, rules: Ihg3Rules, nowMs: Long): Ihg3State {
        val side = s.lockSide ?: return s
        val leg = s.openLockLeg(side) ?: return clearLock(s)
        if (s.lockEntry <= 0) return s.copy(riskBlocks = listOf("LOCK: не сохранена цена входа; автозакрытие запрещено"))
        val dir = if (side == Ihg3Side.LONG) 1 else -1
        val pnl = dir * (s.lastPrice / s.lockEntry - 1.0)
        val peak = max(s.lockPeakPct, pnl)
        val armed = s.lockArmed || (peak >= Ihg3Grid.LOCK_ARM && pnl <= Ihg3Grid.LOCK_RELEASE)
        var out = s.copy(lockPeakPct = peak, lockArmed = armed)
        if (armed) {
            val tp = Ihg3Grid.lockExit(s.lockEntry, side, rules.tickSize)
            out = out.copy(legs = out.legs.map { if (it.id == leg.id) it.copy(tpPrice = tp,
                status = Ihg3LegStatus.TP_PLACED, updatedMs = nowMs) else it })
            val touched = if (side == Ihg3Side.LONG) out.lastPrice >= tp else out.lastPrice <= tp
            if (touched) {
                val fill = SimFillModel.limitFill(side == Ihg3Side.SHORT, tp, out.lastPrice)
                out = closeLegs(out, listOf(leg), fill.price, nowMs, fill.isMaker,
                    Ihg3TradeEventType.LOCK_TP, "LOCK_TP")
                out = clearLock(out)
            }
        }
        return recalc(out)
    }

    private fun maybeCloseBasket(s: Ihg3State, nowMs: Long): Ihg3State {
        val marked = recalc(s)
        if (marked.legs.none { it.openPosition } || marked.floatingPnl >= 0) return marked
        val notional = marked.legs.filter { it.openPosition }.sumOf { it.qty * marked.lastPrice }
        val net = marked.basketRealized() + marked.floatingPnl - notional * IHG3_TAKER
        val target = marked.sessionMargin * config.basketTargetPct / 100.0
        if (net < target) return marked
        return closeAll(cancelEntries(marked, nowMs), marked.lastPrice, nowMs,
            Ihg3TradeEventType.BASKET_CLOSE, "BASKET_NET_POSITIVE")
    }

    private fun closeAll(s: Ihg3State, price: Double, nowMs: Long,
        type: Ihg3TradeEventType, reason: String): Ihg3State {
        var out = s
        Ihg3Side.entries.forEach { side ->
            val open = out.openLegs(side)
            if (open.isNotEmpty()) {
                val fill = SimFillModel.takerFill(side == Ihg3Side.SHORT, price)
                out = closeLegs(out, open, fill.price, nowMs, false, type, reason)
            }
        }
        return out.copy(basketBaseRealized = out.realizedPnl, lockSide = null, lockEntry = 0.0,
            lockPeakPct = 0.0, lockArmed = false, breachSinceMs = 0L)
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
        if (qty <= 0 || price <= 0 || open.map { it.side }.distinct().size != 1) return s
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
        val round = Ihg3Round("$reasonDetail-$cycleId-$nowMs-${open.minOf { it.level }}", side, price, nowMs, net,
            qty, entryFees, funding, exitFee, reasonDetail, cycleId = cycleId,
            component = if (open.all { it.isLock }) "LOCK" else "GRID",
            openedMs = open.minOf { if (it.filledMs > 0) it.filledMs else it.createdMs },
            grossPnl = gross, mfeUsdt = mfe, maeUsdt = mae, riskUsdt = open.sumOf { it.riskUsdt })
        val event = Ihg3TradeEvent("${config.id}-${nowMs}-${side}-$reasonDetail-${open.minOf { it.level }}",
            side, reason, price, qty, nowMs, open.minOf { it.level }, net)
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
            recentRounds = s.recentRounds + round, tradeEvents = s.tradeEvents + event,
        )
    }

    private fun cancelEntries(s: Ihg3State, nowMs: Long, side: Ihg3Side? = null): Ihg3State = s.copy(
        legs = s.legs.map {
            if (!it.isLock && it.activeEntry && (side == null || it.side == side))
                it.copy(status = Ihg3LegStatus.CANCELLED, updatedMs = nowMs) else it
        },
    )

    private fun clearLock(s: Ihg3State): Ihg3State = s.copy(
        lockSide = null, lockEntry = 0.0, lockPeakPct = 0.0, lockArmed = false, breachSinceMs = 0L)

    private fun clearSession(s: Ihg3State): Ihg3State = clearLock(s).copy(
        anchorL = 0.0, anchorS = 0.0, disasterL = 0.0, disasterS = 0.0,
        sessionQty = 0.0, sessionLevels = 0, sessionStepPct = 0.0,
        sessionMargin = 0.0, sessionLeverage = 0, sessionStartedMs = 0L,
        cycleStartedL = 0L, cycleStartedS = 0L, basketBaseRealized = s.realizedPnl,
        breachSinceMs = 0L, knifeUntilMs = 0L,
    )

    private fun syncDisplay(s: Ihg3State): Ihg3State {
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
            val grid = open.filter { !it.isLock && it.tpPrice > 0 }
            val lock = open.firstOrNull { it.isLock && it.tpPrice > 0 }
            val tp = lock?.tpPrice ?: when {
                grid.isNotEmpty() && side == Ihg3Side.LONG -> grid.minOf { it.tpPrice }
                grid.isNotEmpty() -> grid.maxOf { it.tpPrice }
                else -> 0.0
            }
            val net = open.filter { it.tpPrice > 0 }.sumOf {
                Ihg3Grid.economicRoundNet(side, it.fillPrice, it.tpPrice, it.qty)
            } + funding
            return Triple(be, tp, net)
        }
        val long = values(Ihg3Side.LONG); val short = values(Ihg3Side.SHORT)
        return s.copy(
            breakevenL = long.first, takeProfitL = long.second, takeProfitNetL = long.third,
            breakevenS = short.first, takeProfitS = short.second, takeProfitNetS = short.third,
            tpVersionL = s.tpVersionL + if (long.second != s.takeProfitL) 1 else 0,
            tpVersionS = s.tpVersionS + if (short.second != s.takeProfitS) 1 else 0,
        )
    }

    private fun cleanup(s: Ihg3State): Ihg3State = s.copy(
        legs = s.legs.filter { it.activeEntry || it.openPosition || it.updatedMs == 0L ||
            it.updatedMs >= s.lastPriceMs - 86_400_000L }.takeLast(240),
    )

    private fun rollDay(s: Ihg3State, nowMs: Long): Ihg3State {
        val day = nowMs / 86_400_000L
        if (s.dayKeyUtc == day) return s
        return s.copy(dayKeyUtc = day, dayStartEquity = s.equity + s.floatingPnl,
            dayDeals = 0, dayWins = 0, dayNetPnl = 0.0)
    }

    private fun applyFunding(s: Ihg3State, snapshot: Ihg3Snapshot, nowMs: Long): Ihg3State {
        if (snapshot.nextFundingMs <= 0 || nowMs < snapshot.nextFundingMs || snapshot.nextFundingMs <= s.lastFundingMs) return s
        var longDelta = 0.0; var shortDelta = 0.0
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
        val floating = Ihg3Side.entries.sumOf { side ->
            marked.filter { it.side == side && it.openPosition }.sumOf {
                (if (side == Ihg3Side.LONG) s.lastPrice - it.fillPrice else it.fillPrice - s.lastPrice) * it.qty
            }
        }
        val leverage = s.sessionLeverage.takeIf { it > 0 } ?: config.leverage
        val margin = marked.filter { it.openPosition }.sumOf { it.fillPrice * it.qty } / leverage
        return s.copy(legs = marked, floatingPnl = floating, marginUsed = margin)
    }

    private fun fmt(v: Double): String = if (v >= 1) "%.4f".format(v) else "%.8f".format(v)
}
