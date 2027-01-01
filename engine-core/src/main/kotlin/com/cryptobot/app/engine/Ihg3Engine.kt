package com.cryptobot.app.engine

import com.cryptobot.app.data.Candle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

object IhgFloatingGrid {
    data class Band(val center: Double, val atr: Double, val lower: Double, val upper: Double)

    private fun ema(values: List<Double>, span: Int): Double {
        val alpha = 2.0 / (span + 1.0)
        var result = values.first()
        values.drop(1).forEach { result = alpha * it + (1.0 - alpha) * result }
        return result
    }

    fun band(candles: List<Candle>, atrMult: Double): Band? {
        if (candles.size < 34) return null
        val tr = candles.mapIndexed { i, c ->
            val previous = if (i == 0) c.close else candles[i - 1].close
            maxOf(c.high - c.low, abs(c.high - previous), abs(c.low - previous))
        }
        val atr = tr.takeLast(14).average()
        val center = ema(candles.map { it.close }.takeLast(60), 20)
        if (center <= 0 || atr <= 0) return null
        return Band(center, atr, center - atrMult * atr, center + atrMult * atr)
    }

    fun levels(lower: Double, upper: Double, intervals: Int, spacing: String = "LOG"): List<Double> {
        if (lower <= 0 || upper <= lower || intervals < 1) return emptyList()
        if (spacing.uppercase() == "LINEAR")
            return (0..intervals).map { lower + (upper - lower) * it / intervals }
        val ratio = (upper / lower).pow(1.0 / intervals)
        return (0..intervals).map { lower * ratio.pow(it) }
    }

    /** Консервативный нетто grid-цикла: maker вход, taker+slippage выход. */
    fun cycleNet(side: Ihg3Side, entry: Double, tp: Double, qty: Double): Double {
        if (entry <= 0 || tp <= 0 || qty <= 0) return Double.NEGATIVE_INFINITY
        val exit = SimFillModel.takerFill(side == Ihg3Side.SHORT, tp).price
        val gross = (if (side == Ihg3Side.LONG) exit - entry else entry - exit) * qty
        return gross - entry * qty * IHG3_MAKER - exit * qty * IHG3_TAKER
    }
}

/** Нейтральная логарифмическая сетка с плавающим диапазоном и временным delta-hedge. */
class Ihg3Engine(
    config: Ihg3Config,
    private val defaultRules: Ihg3Rules = Ihg3Rules(),
    restored: Ihg3State? = null,
) {
    @Volatile var config: Ihg3Config = config.normalized()
        private set
    private val acceptedRestore = restored?.takeIf {
        it.algorithm == IHG3_ALGORITHM || it.algorithm == IHG3_GCX_ALGORITHM || it.algorithm == IHG3_LEGACY_ALGORITHM
    }
    private val legacyRecovery = acceptedRestore?.algorithm == IHG3_LEGACY_ALGORITHM &&
        acceptedRestore.legs.any { it.openPosition }
    private val migratedRestore = acceptedRestore?.let {
        if (it.statisticsEpoch < IHG3_STATISTICS_EPOCH) it.clearedStatistics(System.currentTimeMillis()) else it
    }
    private val _state = MutableStateFlow(migratedRestore?.copy(
        algorithm = migratedRestore.algorithm, recoveryLegacy = legacyRecovery,
        stopping = false,
        gridMode = if (migratedRestore.legs.any { it.openPosition }) migratedRestore.gridMode else config.gridMode,
    ) ?: Ihg3State(
        botId = config.id, symbol = config.symbol, equity = config.paperEquityUsdt,
        dayStartEquity = config.paperEquityUsdt, algorithm = config.algorithm,
        gridMode = config.gridMode,
        migrationNote = if (config.gridStyle == "GCX")
            "GCX FIXED GRID: фиксированный диапазон · стартовая позиция LONG/SHORT · без hedge"
            else "FLOATING LOG GRID: прежняя SIM-сессия сохранена до естественного flat",
    ))
    val state: StateFlow<Ihg3State> = _state
    private var cycleCounter = acceptedRestore?.generation ?: 0L
    private var recoveryPending = acceptedRestore != null
    private val priceHistory = java.util.ArrayDeque<Pair<Long, Double>>()

    fun updateConfig(updated: Ihg3Config) {
        require(updated.id == config.id && updated.symbol == config.symbol) { "config identity mismatch" }
        config = updated.normalized()
        val s = _state.value
        _state.value = if (s.legs.none { it.openPosition }) clearSession(s).copy(
            legs = s.legs.map { if (it.activeEntry) it.copy(status = Ihg3LegStatus.CANCELLED) else it })
        else s // Вся sessionConfigJson и риск-план открытой корзины остаются неизменными до flat.
    }

    fun applyViewerState(snapshot: Ihg3State) {
        require(snapshot.botId == config.id && snapshot.symbol == config.symbol) { "viewer state identity mismatch" }
        _state.value = snapshot
    }

    /** Новая аналитическая эпоха без закрытия риска, старта/остановки и изменения торгового учёта. */
    fun clearStatistics(nowMs: Long) {
        _state.value = _state.value.clearedStatistics(nowMs)
    }

    fun updatePortfolioRisk(equity: Double, margin: Double) = Unit

    fun start() {
        val s = _state.value
        val stopping = s.stopping && s.legs.any { it.openPosition }
        _state.value = s.copy(running = true, stopping = stopping,
            phase = if (stopping) Ihg3Phase.T3 else Ihg3Phase.T0, tickError = "")
    }

    fun stop(nowMs: Long) {
        val s = _state.value
        if (config.closeOnStop && s.legs.any { it.openPosition }) {
            manualClose(s.lastPrice, nowMs); return
        }
        val out = cancelEntries(s, nowMs)
        _state.value = if (out.legs.any { it.openPosition })
            out.copy(running = true, stopping = true, phase = Ihg3Phase.T3)
        else out.copy(running = false, stopping = false, phase = Ihg3Phase.T4)
    }

    fun manualClose(price: Double, nowMs: Long): Boolean {
        val s = _state.value
        if (price <= 0 || s.legs.none { it.activeEntry || it.openPosition }) return false
        val closed = closeAll(cancelEntries(s, nowMs), price, nowMs, Ihg3TradeEventType.MANUAL_CLOSE, "MANUAL_CLOSE")
        _state.value = clearSession(closed).copy(running = false, stopping = false, phase = Ihg3Phase.T4)
        return true
    }

    fun onSnapshot(snapshot: Ihg3Snapshot, nowMs: Long = snapshot.priceAtMs) {
        require(snapshot.botId == config.id) { "snapshot botId mismatch" }
        if (!snapshot.hasFiniteMarketData()) {
            _state.value = _state.value.copy(tickError = "DATA: NaN/Infinity в снимке Bybit; тик отклонён",
                riskBlocks = listOf("DATA: нечисловой снимок отклонён"))
            return
        }
        val previousPriceMs = _state.value.lastPriceMs
        var s = recalc(_state.value.copy(lastPrice = snapshot.price, lastPriceMs = snapshot.priceAtMs,
            chartCandles = snapshot.candles1m.takeLast(150), riskBlocks = emptyList(), runner = null))
        _state.value = s
        try {
            if (snapshot.price <= 0) return
            val dataGap = recoveryPending || (previousPriceMs > 0 && nowMs - previousPriceMs > 60_000L)
            recoveryPending = false
            val rules = snapshot.rules ?: defaultRules
            val closed1m = snapshot.candles1m.filter { it.startTime + 60_000L <= nowMs }
            val closed15m = snapshot.candles15m.filter { it.startTime + 900_000L <= nowMs }
            val closed1h = snapshot.candles1h.filter { it.startTime + 3_600_000L <= nowMs }
            val closed4h = snapshot.candles4h.filter { it.startTime + 14_400_000L <= nowMs }
            s = rollDay(s, nowMs)
            if (!s.running) { _state.value = s.copy(phase = Ihg3Phase.T4); return }
            s = applyFunding(s, snapshot, nowMs)
            if (s.recoveryLegacy) {
                s = cancelEntries(s, nowMs)
                if (s.legs.none { it.openPosition }) {
                    s = clearSession(s).copy(running = true, recoveryLegacy = false)
                } else {
                    _state.value = finish(s, false).copy(
                        scenario = "RECOVERY: старая корзина сохранена; новые входы запрещены до её закрытия",
                        riskBlocks = listOf("RECOVERY: открытые legacy-позиции не закрываются принудительно; доступно ручное закрытие"))
                    return
                }
            }
            if (dataGap) {
                _state.value = finish(s, false).copy(
                    scenario = "RESTORE/GAP: хронология не доказана; fills и новые ордера пропущены",
                    riskBlocks = listOf("RESTORE/GAP: торговые действия пропущены до следующего подтверждённого тика"))
                return
            }
            val knifeResult = updateKnife(s, snapshot, nowMs)
            s = knifeResult.first
            val knife = knifeResult.second
            if (config.gridStyle == "GCX" && s.algorithm == IHG3_ALGORITHM && s.legs.none { it.openPosition }) {
                s = clearSession(cancelEntries(s, nowMs)).copy(gridMode = config.gridMode)
            }
            if (sessionConfig(s).gridStyle == "GCX") {
                onGcxSnapshot(s, closed15m, closed1h, closed4h, rules, nowMs, knife)
                return
            }
            s = updateAutoDirection(s, closed1h, closed4h, closed15m, nowMs)
            s = updateBand(s, closed15m, rules, nowMs)
            if (s.stopping) {
                s = fillGridTakeProfits(s, nowMs)
                if (s.lockSide != null) s = manageHedge(s, closed1m, rules, nowMs)
                if (s.legs.none { it.openPosition }) {
                    s = clearSession(s).copy(running = false, stopping = false, phase = Ihg3Phase.T4)
                } else {
                    s = riskCheck(s, nowMs)
                }
                _state.value = finish(s, knife)
                return
            }
            s = fillGridTakeProfits(s, nowMs)
            // TP мог завершить последнюю ногу: новое AUTO-направление применяется только на этом новом flat.
            s = updateAutoDirection(s, closed1h, closed4h, closed15m, nowMs)
            s = updateBand(s, closed15m, rules, nowMs)
            // Защитный гейт ДО новых fills/hedge. TP уже уменьшили риск, новая экспозиция ещё не создана.
            s = riskCheck(s, nowMs)
            if (!s.running) {
                _state.value = finish(s, knife)
                return
            }
            if (knife) {
                s = cancelEntries(s, nowMs).copy(
                    riskBlocks = (s.riskBlocks + "НОЖ: новые grid-входы и hedge запрещены; TP открытых ног работают").distinct())
            } else if (s.lockSide != null) {
                s = manageHedge(s, closed1m, rules, nowMs)
            } else {
                s = detectBreakout(s, closed1m, rules, nowMs)
                if (s.lockSide == null && s.breachSinceMs == 0L) {
                    s = fillGridEntries(s, nowMs)
                    s = reconcileGrid(s, rules, nowMs)
                }
            }
            s = riskCheck(s, nowMs)
            _state.value = finish(s, knife)
        } catch (t: Throwable) {
            _state.value = _state.value.copy(lastPrice = snapshot.price, lastPriceMs = snapshot.priceAtMs,
                tickError = "${t.javaClass.simpleName}: ${t.message ?: "без сообщения"}")
        }
    }

    private fun onGcxSnapshot(
        source: Ihg3State,
        candles15m: List<Candle>,
        candles1h: List<Candle>,
        candles4h: List<Candle>,
        rules: Ihg3Rules,
        nowMs: Long,
        knife: Boolean,
    ) {
        var s = updateAutoDirection(source, candles1h, candles4h, candles15m, nowMs)
        s = updateGcxBand(s, candles15m, rules, nowMs)
        if (s.stopping) {
            s = fillGridTakeProfits(s, nowMs)
            if (s.legs.none { it.openPosition }) {
                s = clearSession(s).copy(running = false, stopping = false, phase = Ihg3Phase.T4)
            } else s = riskCheck(s, nowMs)
            _state.value = finish(s, knife)
            return
        }
        s = fillGridTakeProfits(s, nowMs)
        s = updateAutoDirection(s, candles1h, candles4h, candles15m, nowMs)
        s = updateGcxBand(s, candles15m, rules, nowMs)
        s = riskCheck(s, nowMs)
        if (!s.running) {
            _state.value = finish(s, knife)
            return
        }
        if (knife) {
            s = cancelEntries(s, nowMs).copy(riskBlocks = (s.riskBlocks +
                "НОЖ: новые GCX-входы запрещены; TP открытых ног работают").distinct())
        } else {
            s = fillGcxEntries(s, nowMs)
            s = reconcileGcxGrid(s, rules, nowMs)
            // LONG/SHORT marketable уровни исполняются сразу после создания сессии.
            s = fillGcxEntries(s, nowMs)
            s = reconcileGcxGrid(s, rules, nowMs)
        }
        s = riskCheck(s, nowMs)
        _state.value = finish(s, knife)
    }

    private fun updateGcxBand(s: Ihg3State, candles: List<Candle>, rules: Ihg3Rules, nowMs: Long): Ihg3State {
        val active = sessionConfig(s)
        var out = if (s.algorithm != IHG3_GCX_ALGORITHM && s.legs.none { it.openPosition })
            cancelEntries(s, nowMs).copy(algorithm = IHG3_GCX_ALGORITHM, anchorL = 0.0, anchorS = 0.0,
                disasterL = 0.0, disasterS = 0.0, sessionConfigJson = "", gcxInitialized = false) else s
        if (out.anchorL > 0 && out.anchorS > out.anchorL) return out
        if (active.activationPrice > 0 && out.lastPrice < active.activationPrice) return out.copy(
            riskBlocks = (out.riskBlocks + "АКТИВАЦИЯ: жду цену ${active.activationPrice}").distinct())
        val raw = Ihg3Gcx.band(candles, out.lastPrice, active.bandAtrMult) ?: return out.copy(
            riskBlocks = (out.riskBlocks + "GCX: нужны закрытые 15m для фактического диапазона и ATR14").distinct())
        cycleCounter += 1
        val initialMode = if (active.directionAuto)
            out.autoTargetMode.takeIf { it.isNotBlank() } ?: "NEUTRAL" else active.gridMode
        val sessionCfg = active.copy(gridStyle = "GCX", gridMode = initialMode, followMode = "OFF").normalized()
        val disasterL = raw.lower - sessionCfg.breakoutAtrMult * raw.atr
        val disasterS = raw.upper + sessionCfg.breakoutAtrMult * raw.atr
        val multiplier = reinvestMultiplier(out, sessionCfg)
        val plan = Ihg3Risk.plan(sessionCfg, raw.lower, raw.upper, disasterL, disasterS, out.lastPrice, rules, multiplier)
        val inside = out.lastPrice in raw.lower..raw.upper
        val prepared = out.copy(anchorL = raw.lower, anchorS = raw.upper,
            disasterL = disasterL, disasterS = disasterS, bandCenter = raw.center, bandAtr = raw.atr,
            lastBandMs = candles.last().startTime, stable15m = 0,
            sessionLevels = sessionCfg.levels, sessionMargin = sessionCfg.paperEquityUsdt * multiplier,
            sessionLeverage = sessionCfg.leverage, sessionStepPct = sessionCfg.gridStepPct,
            sessionStartedMs = nowMs, generation = cycleCounter, gridMode = initialMode,
            gcxInitialized = false,
            autoEntriesAllowed = if (sessionCfg.directionAuto) out.autoEntriesAllowed else inside,
            autoDirectionReason = if (!sessionCfg.directionAuto && !inside)
                "GCX WAIT: цена вне фиксированного диапазона; новые входы запрещены" else out.autoDirectionReason,
            migrationNote = "GCX FIXED GRID · экстремумы закрытых 15m + ATR-буфер · без recenter и delta-hedge")
        return applyRiskPlan(prepared, sessionCfg, plan)
    }

    private fun reconcileGcxGrid(s: Ihg3State, rules: Ihg3Rules, nowMs: Long): Ihg3State {
        var out = s
        val active = sessionConfig(s)
        if (out.anchorL <= 0 || out.anchorS <= out.anchorL || !out.autoEntriesAllowed) return out
        if (out.lastPrice !in out.anchorL..out.anchorS) return out.copy(
            autoEntriesAllowed = false,
            riskBlocks = (out.riskBlocks + "GCX WAIT: цена вне диапазона; стартовая позиция не создаётся").distinct())
        val rawLevels = Ihg3Risk.levels(active, out.anchorL, out.anchorS)
        if (rawLevels.size != active.levels + 1) return out
        val levels = rawLevels.map { Ihg3Grid.roundPrice(it, rules.tickSize) }
        val allowed = when (out.gridMode) {
            "LONG" -> setOf(Ihg3Side.LONG)
            "SHORT" -> setOf(Ihg3Side.SHORT)
            else -> Ihg3Side.entries.toSet()
        }
        val orderLevels = mutableMapOf<Pair<Ihg3Side, Int>, Double>()
        val candidates = mutableMapOf<Pair<Ihg3Side, Int>, Pair<Double, Boolean>>()
        Ihg3Side.entries.filter { it in allowed }.forEach { side ->
            levels.forEachIndexed { index, price ->
                val tpIndex = if (side == Ihg3Side.LONG) index + 1 else index - 1
                if (tpIndex !in levels.indices) return@forEachIndexed
                val key = side to index
                val riskAllowed = out.sessionConfigJson.isBlank() || when (side) {
                    Ihg3Side.LONG -> index in out.allowedLongLevels
                    Ihg3Side.SHORT -> index in out.allowedShortLevels
                }
                if (riskAllowed) orderLevels[key] = price
                val initial = !out.gcxInitialized && out.gridMode != "NEUTRAL" && riskAllowed &&
                    ((side == Ihg3Side.LONG && price >= out.lastPrice) || (side == Ihg3Side.SHORT && price <= out.lastPrice))
                val distance = maxOf(rules.tickSize * 4, price * 0.0005)
                val resting = riskAllowed && if (side == Ihg3Side.LONG)
                    out.lastPrice > price + distance else out.lastPrice < price - distance
                if (initial || resting) candidates[key] = price to initial
            }
        }
        out = out.copy(legs = out.legs.map { leg ->
            if (leg.isLock || !leg.activeEntry) leg
            else if (orderLevels[leg.side to leg.level] == null)
                leg.copy(status = Ihg3LegStatus.CANCELLED, updatedMs = nowMs) else leg
        })
        val margin = out.sessionLegMargin.takeIf { it > 0 } ?: active.marginPerLegUsdt.takeIf { it > 0 }
            ?: active.paperEquityUsdt / (2.0 * active.levels)
        val leverage = out.sessionLeverage.takeIf { it > 0 } ?: active.leverage
        candidates.forEach { (key, candidate) ->
            val (side, level) = key
            val (price, initial) = candidate
            if (out.openGridLegs(side).any { it.level == level }) return@forEach
            val existing = out.legs.firstOrNull { !it.isLock && it.activeEntry && it.side == side && it.level == level }
            if (existing != null && abs(existing.limitPrice - price) < maxOf(rules.tickSize * 4, price * 0.0005)) return@forEach
            if (existing != null) out = out.copy(legs = out.legs.map {
                if (it.id == existing.id) it.copy(status = Ihg3LegStatus.CANCELLED, updatedMs = nowMs) else it
            })
            val qty = if (out.sessionBaseQty > 0) Ihg3Grid.roundDown(out.sessionBaseQty, rules.qtyStep)
                else Ihg3Grid.roundDown(margin * leverage / price, rules.qtyStep)
            val tp = levels[if (side == Ihg3Side.LONG) level + 1 else level - 1]
            val actualEntry = if (initial) SimFillModel.takerFill(side == Ihg3Side.LONG, out.lastPrice).price else price
            val net = Ihg3Gcx.cycleNet(side, actualEntry, tp, qty, initial)
            if (qty < rules.minQty || price * qty < rules.minNotional || net <= 0) {
                out = out.copy(riskBlocks = (out.riskBlocks +
                    "GCX $side L${level + 1}: отклонён minQty/minNotional/нетто≤0").distinct())
                return@forEach
            }
            val id = "${config.id}-x${out.generation}-${side.name.take(1)}-$level-$nowMs-${out.legs.size}"
            val risk = Ihg3Risk.positionRisk(side, actualEntry, qty,
                if (side == Ihg3Side.LONG) out.disasterL else out.disasterS, initial)
            val leg = Ihg3Leg(id, out.generation.toString(), side, level, out.generation.toInt(), qty, price, tp,
                Ihg3LegStatus.PLACED, nowMs, clientOrderId = id.take(36), riskUsdt = risk, gcxInitial = initial)
            out = out.copy(legs = out.legs + leg)
        }
        out = out.copy(gcxInitialized = true, legs = out.legs.map { leg ->
            if (leg.isLock || !leg.openPosition || leg.level !in levels.indices) leg else {
                val tpIndex = if (leg.side == Ihg3Side.LONG) leg.level + 1 else leg.level - 1
                if (tpIndex !in levels.indices) leg else {
                    val tp = levels[tpIndex]
                    if (Ihg3Gcx.cycleNet(leg.side, leg.fillPrice, tp, leg.qty, leg.gcxInitial) > 0)
                        leg.copy(tpPrice = tp, status = Ihg3LegStatus.TP_PLACED, updatedMs = nowMs) else leg
                }
            }
        })
        return out.copy(riskBlocks = if (out.riskSizingNote.isBlank()) out.riskBlocks
            else (out.riskBlocks + out.riskSizingNote).distinct())
    }

    private fun fillGcxEntries(s: Ihg3State, nowMs: Long): Ihg3State {
        if (!s.autoEntriesAllowed || s.lastPrice !in s.anchorL..s.anchorS) return s
        var out = s
        out.legs.filter { !it.isLock && it.status == Ihg3LegStatus.PLACED }.forEach { leg ->
            val long = leg.side == Ihg3Side.LONG
            val budget = sessionConfig(out).maxLossUsdt
            val projected = Ihg3Risk.projectedRisk(out, leg.side)
            if (projected > budget && out.disasterL > 0 && out.disasterS > 0) {
                out = out.copy(riskBlocks = (out.riskBlocks +
                    "RISK-FILL ${leg.side}: полный worst-case ${"%.2f".format(projected)} > $budget; вход запрещён").distinct())
                return@forEach
            }
            val fill = if (leg.gcxInitial) SimFillModel.takerFill(long, out.lastPrice) else {
                if (!SimFillModel.touched(long, leg.limitPrice, out.lastPrice)) return@forEach
                val resting = SimFillModel.limitFill(long, leg.limitPrice, out.lastPrice)
                if (resting.kind != SimFillModel.Kind.RESTING) {
                    out = out.copy(riskBlocks = (out.riskBlocks + "POSTONLY: рыночный с рождения вход отклонён").distinct(),
                        legs = out.legs.map { item -> if (item.id == leg.id) item.copy(status = Ihg3LegStatus.CANCELLED, updatedMs = nowMs) else item })
                    return@forEach
                }
                resting
            }
            val maker = !leg.gcxInitial
            val fee = fill.price * leg.qty * (if (maker) IHG3_MAKER else IHG3_TAKER)
            val type = if (out.openGridLegs(leg.side).isEmpty()) Ihg3TradeEventType.ENTRY else Ihg3TradeEventType.ADD
            val event = Ihg3TradeEvent("${config.id}-${nowMs}-${leg.side}-X${leg.level}",
                leg.side, type, fill.price, leg.qty, nowMs, leg.level)
            out = out.copy(equity = out.equity - fee, realizedPnl = out.realizedPnl - fee,
                feesPaid = out.feesPaid + fee, dayNetPnl = out.dayNetPnl - fee,
                legs = out.legs.map { if (it.id == leg.id) it.copy(status = Ihg3LegStatus.FILLED,
                    fillPrice = fill.price, filledMs = nowMs, entryFee = fee, updatedMs = nowMs) else it },
                tradeEvents = out.tradeEvents + event)
        }
        return recalc(out)
    }

    private fun updateAutoDirection(s: Ihg3State, candles1h: List<Candle>, candles4h: List<Candle>,
        candles15m: List<Candle>, nowMs: Long): Ihg3State {
        val active = sessionConfig(s)
        if (!active.directionAuto) return s.copy(autoTargetMode = "", autoEntriesAllowed = true, autoDirectionReason = "")
        val band = if (active.gridStyle == "GCX") Ihg3Gcx.band(candles15m, s.lastPrice, active.bandAtrMult)
            else IhgFloatingGrid.band(candles15m, active.bandAtrMult)
        val decision = IhgAutoDirection.decide(candles1h, candles4h, nowMs, band, s.lastPrice)
        if (s.legs.any { it.openPosition }) return s.copy(
            autoTargetMode = decision.targetMode,
            autoDirectionReason = decision.reason + "; фактическая сессия ${s.gridMode} и её риск сохранены до flat")
        var out = s
        if (out.gridMode != decision.targetMode) {
            out = clearSession(cancelEntries(out, nowMs)).copy(gridMode = decision.targetMode)
        }
        out = out.copy(autoTargetMode = decision.targetMode, autoEntriesAllowed = decision.entriesAllowed,
            autoDirectionReason = decision.reason)
        return if (decision.entriesAllowed) out else cancelEntries(out, nowMs)
    }

    private fun updateBand(s: Ihg3State, candles: List<Candle>, rules: Ihg3Rules, nowMs: Long): Ihg3State {
        val active = sessionConfig(s)
        val raw = IhgFloatingGrid.band(candles, active.bandAtrMult) ?: return s.copy(
            riskBlocks = (s.riskBlocks + "BAND: нужны закрытые 15m-свечи для EMA20/ATR14").distinct())
        var out = s
        val candleMs = candles.last().startTime
        if (out.lastBandMs != candleMs) out = out.copy(lastBandMs = candleMs, stable15m = out.stable15m + 1)
        if (out.anchorL <= 0 || out.anchorS <= 0) {
            cycleCounter += 1
            val lower = raw.lower
            val upper = raw.upper
            val disasterL = lower - config.breakoutAtrMult * raw.atr
            val disasterS = upper + config.breakoutAtrMult * raw.atr
            val initialMode = if (config.directionAuto) out.autoTargetMode.takeIf { it.isNotBlank() } ?: "NEUTRAL"
                else config.gridMode
            val sessionCfg = config.copy(gridMode = initialMode)
            val multiplier = reinvestMultiplier(out, sessionCfg)
            val plan = Ihg3Risk.plan(sessionCfg, lower, upper, disasterL, disasterS, out.lastPrice, rules, multiplier)
            return applyRiskPlan(out.copy(anchorL = lower, anchorS = upper,
                disasterL = disasterL, disasterS = disasterS,
                bandCenter = raw.center, bandAtr = raw.atr, lastBandMs = candleMs, stable15m = 0,
                sessionLevels = sessionCfg.levels, sessionMargin = sessionCfg.paperEquityUsdt * multiplier,
                sessionLeverage = sessionCfg.leverage, sessionStepPct = sessionCfg.gridStepPct,
                sessionStartedMs = if (sessionCfg.activationPrice > 0) 0L else nowMs,
                generation = cycleCounter, gridMode = initialMode,
                migrationNote = "Плавающий EMA20/ATR14 · ${sessionCfg.gridSpacing} · риск рассчитан до заявок"), sessionCfg, plan)
        }
        if (out.lockSide != null || out.breachSinceMs > 0 || active.followMode == "OFF") return out
        if (out.legs.any { it.openPosition }) return out.copy(riskBlocks = (out.riskBlocks +
            "FOLLOW FLAT_ONLY: диапазон не двигается и позиции не закрываются до естественного flat").distinct())
        val forceRecenter = out.stable15m >= 4 && out.lockArmed
        if (!forceRecenter && abs(raw.center - out.bandCenter) < raw.atr * 0.25) return out
        var lower = if (forceRecenter) raw.lower else out.anchorL * 0.75 + raw.lower * 0.25
        var upper = if (forceRecenter) raw.upper else out.anchorS * 0.75 + raw.upper * 0.25
        if (active.followDownLimit > 0) lower = max(lower, active.followDownLimit)
        if (active.followUpLimit > 0) upper = min(upper, active.followUpLimit)
        if (lower <= 0 || upper <= lower) return out.copy(riskBlocks = (out.riskBlocks +
            "FOLLOW: ограничения схлопнули диапазон; прежние границы сохранены").distinct())
        val disasterL = lower - active.breakoutAtrMult * raw.atr
        val disasterS = upper + active.breakoutAtrMult * raw.atr
        val multiplier = reinvestMultiplier(out, active)
        val plan = Ihg3Risk.plan(active, lower, upper, disasterL, disasterS, out.lastPrice, rules, multiplier)
        return applyRiskPlan(out.copy(anchorL = lower, anchorS = upper,
            disasterL = disasterL, disasterS = disasterS, sessionMargin = active.paperEquityUsdt * multiplier,
            bandCenter = raw.center, bandAtr = raw.atr, stable15m = 0, lockArmed = false), active, plan)
    }

    private fun reinvestMultiplier(s: Ihg3State, cfg: Ihg3Config): Double =
        if (cfg.reinvest) (1.0 + (max(0.0, s.basketRealized()) + s.reinvestCreditUsdt.coerceAtLeast(0.0)) /
            cfg.paperEquityUsdt).coerceIn(1.0, 10.0) else 1.0

    private fun applyRiskPlan(s: Ihg3State, cfg: Ihg3Config, plan: Ihg3Risk.Plan): Ihg3State = s.copy(
        sessionConfigJson = ihg3ConfigToJson(cfg).toString(), sessionLegMargin = plan.legMargin,
        sessionBaseQty = plan.baseQty, sessionQty = plan.baseQty,
        riskLongUsdt = plan.riskLong, riskShortUsdt = plan.riskShort,
        riskBudgetLongUsdt = plan.budgetLong, riskBudgetShortUsdt = plan.budgetShort,
        allowedLongLevels = plan.allowedLong.sorted(), allowedShortLevels = plan.allowedShort.sorted(),
        riskSizingNote = plan.note, reinvestCreditUsdt = 0.0)

    private fun sessionConfig(s: Ihg3State): Ihg3Config = runCatching {
        if (s.sessionConfigJson.isNotBlank())
            ihg3ConfigFromJson(JSONObject(s.sessionConfigJson), defaultGridStyle = "LEGACY")
        else if (s.legs.any { it.openPosition } && s.algorithm == IHG3_ALGORITHM)
            config.copy(gridStyle = "LEGACY").normalized()
        else config
    }.getOrDefault(config)

    private fun reconcileGrid(s: Ihg3State, rules: Ihg3Rules, nowMs: Long): Ihg3State {
        var out = s
        val active = sessionConfig(s)
        if (out.anchorL <= 0 || out.anchorS <= out.anchorL || out.lockSide != null || out.breachSinceMs > 0) return out
        if (active.activationPrice > 0 && out.sessionStartedMs == 0L) {
            if (out.lastPrice < active.activationPrice) return out.copy(
                riskBlocks = (out.riskBlocks + "АКТИВАЦИЯ: жду цену ${active.activationPrice}").distinct())
            out = out.copy(sessionStartedMs = nowMs)
        }
        val rawLevels = Ihg3Risk.levels(active, out.anchorL, out.anchorS)
        if (rawLevels.size != active.levels + 1) return out
        val levels = rawLevels.map { Ihg3Grid.roundPrice(it, rules.tickSize) }
        val allowed = if (active.directionAuto && !out.autoEntriesAllowed) emptySet() else when (out.gridMode) {
            "LONG" -> setOf(Ihg3Side.LONG)
            "SHORT" -> setOf(Ihg3Side.SHORT)
            else -> Ihg3Side.entries.toSet()
        }
        val validLevels = mutableMapOf<Pair<Ihg3Side, Int>, Double>()
        val orderLevels = mutableMapOf<Pair<Ihg3Side, Int>, Double>()
        val candidates = mutableMapOf<Pair<Ihg3Side, Int>, Double>()
        Ihg3Side.entries.filter { it in allowed }.forEach { side ->
            levels.forEachIndexed { index, price ->
                val tpIndex = if (side == Ihg3Side.LONG) index + 1 else index - 1
                if (tpIndex !in levels.indices) return@forEachIndexed
                val key = side to index
                validLevels[key] = price
                val riskAllowed = out.sessionConfigJson.isBlank() || when (side) {
                    Ihg3Side.LONG -> index in out.allowedLongLevels
                    Ihg3Side.SHORT -> index in out.allowedShortLevels
                }
                if (riskAllowed) orderLevels[key] = price
                val distance = maxOf(rules.tickSize * 4, price * 0.0005)
                val resting = if (side == Ihg3Side.LONG) out.lastPrice > price + distance else out.lastPrice < price - distance
                if (resting && riskAllowed) candidates[key] = price
            }
        }
        out = out.copy(legs = out.legs.map { leg ->
            if (leg.isLock || !leg.activeEntry) leg
            // Буфер PostOnly запрещает только НОВЫЙ marketable ордер. Уже resting ордер
            // нельзя снимать при плавном подходе цены: следующий тик должен получить fill.
            else if (orderLevels[leg.side to leg.level] == null)
                leg.copy(status = Ihg3LegStatus.CANCELLED, updatedMs = nowMs) else leg
        })
        val margin = out.sessionLegMargin.takeIf { it > 0 } ?: active.marginPerLegUsdt.takeIf { it > 0 }
            ?: active.paperEquityUsdt / (2.0 * active.levels)
        val leverage = out.sessionLeverage.takeIf { it > 0 } ?: active.leverage
        candidates.forEach { (key, price) ->
            val (side, level) = key
            if (out.openGridLegs(side).any { it.level == level }) return@forEach
            val existing = out.legs.firstOrNull { !it.isLock && it.activeEntry && it.side == side && it.level == level }
            if (existing != null && abs(existing.limitPrice - price) < maxOf(rules.tickSize * 4, price * 0.0005)) return@forEach
            if (existing != null) out = out.copy(legs = out.legs.map {
                if (it.id == existing.id) it.copy(status = Ihg3LegStatus.CANCELLED, updatedMs = nowMs) else it
            })
            val qty = if (out.sessionBaseQty > 0) Ihg3Grid.roundDown(out.sessionBaseQty, rules.qtyStep)
                else Ihg3Grid.roundDown(margin * leverage / price, rules.qtyStep)
            val tp = levels[if (side == Ihg3Side.LONG) level + 1 else level - 1]
            val net = IhgFloatingGrid.cycleNet(side, price, tp, qty)
            if (qty < rules.minQty || price * qty < rules.minNotional || net <= 0) {
                out = out.copy(riskBlocks = (out.riskBlocks +
                    "GRID $side L${level + 1}: уровень отклонён minQty/minNotional/нетто≤0").distinct())
                return@forEach
            }
            val id = "${config.id}-g${out.generation}-${side.name.take(1)}-$level-$nowMs-${out.legs.size}"
            val risk = Ihg3Risk.positionRisk(side, price, qty,
                if (side == Ihg3Side.LONG) out.disasterL else out.disasterS)
            val leg = Ihg3Leg(id, out.generation.toString(), side, level, out.generation.toInt(), qty, price, tp,
                Ihg3LegStatus.PLACED, nowMs, clientOrderId = id.take(36), riskUsdt = risk)
            out = out.copy(legs = out.legs + leg)
        }
        out = out.copy(legs = out.legs.map { leg ->
            if (leg.isLock || !leg.openPosition || leg.level !in levels.indices) leg else {
                val tpIndex = if (leg.side == Ihg3Side.LONG) leg.level + 1 else leg.level - 1
                if (tpIndex !in levels.indices) leg else {
                    val tp = levels[tpIndex]
                    if (IhgFloatingGrid.cycleNet(leg.side, leg.fillPrice, tp, leg.qty) > 0)
                        leg.copy(tpPrice = tp, status = Ihg3LegStatus.TP_PLACED, updatedMs = nowMs) else leg
                }
            }
        })
        return out.copy(riskBlocks = if (out.riskSizingNote.isBlank()) out.riskBlocks
            else (out.riskBlocks + out.riskSizingNote).distinct())
    }

    private fun fillGridEntries(s: Ihg3State, nowMs: Long): Ihg3State {
        if (sessionConfig(s).directionAuto && !s.autoEntriesAllowed) return s
        var out = s
        out.legs.filter { !it.isLock && it.status == Ihg3LegStatus.PLACED }.forEach { leg ->
            val long = leg.side == Ihg3Side.LONG
            val budget = sessionConfig(out).maxLossUsdt
            val projected = Ihg3Risk.projectedRisk(out, leg.side)
            if (projected > budget && out.disasterL > 0 && out.disasterS > 0) {
                out = out.copy(riskBlocks = (out.riskBlocks +
                    "RISK-FILL ${leg.side}: полный worst-case ${"%.2f".format(projected)} > $budget; вход запрещён").distinct())
                return@forEach
            }
            if (!SimFillModel.touched(long, leg.limitPrice, out.lastPrice)) return@forEach
            val fill = SimFillModel.limitFill(long, leg.limitPrice, out.lastPrice)
            if (fill.kind != SimFillModel.Kind.RESTING) {
                out = out.copy(riskBlocks = (out.riskBlocks + "POSTONLY: рыночный с рождения вход отклонён").distinct(),
                    legs = out.legs.map { if (it.id == leg.id) it.copy(status = Ihg3LegStatus.CANCELLED, updatedMs = nowMs) else it })
                return@forEach
            }
            val fee = fill.price * leg.qty * IHG3_MAKER
            val type = if (out.openGridLegs(leg.side).isEmpty()) Ihg3TradeEventType.ENTRY else Ihg3TradeEventType.ADD
            val event = Ihg3TradeEvent("${config.id}-${nowMs}-${leg.side}-G${leg.level}",
                leg.side, type, fill.price, leg.qty, nowMs, leg.level)
            out = out.copy(equity = out.equity - fee, realizedPnl = out.realizedPnl - fee,
                feesPaid = out.feesPaid + fee, dayNetPnl = out.dayNetPnl - fee,
                legs = out.legs.map { if (it.id == leg.id) it.copy(status = Ihg3LegStatus.FILLED,
                    fillPrice = fill.price, filledMs = nowMs, entryFee = fee, updatedMs = nowMs) else it },
                tradeEvents = out.tradeEvents + event)
        }
        return recalc(out)
    }

    private fun fillGridTakeProfits(s: Ihg3State, nowMs: Long): Ihg3State {
        var out = s
        out.legs.filter { !it.isLock && it.openPosition && it.tpPrice > 0 }.forEach { leg ->
            val long = leg.side == Ihg3Side.LONG
            val touched = if (long) out.lastPrice >= leg.tpPrice else out.lastPrice <= leg.tpPrice
            val active = sessionConfig(out)
            if (!active.trailingExit) {
                if (!touched) return@forEach
                val fill = SimFillModel.limitFill(!long, leg.tpPrice, out.lastPrice)
                out = closeLegs(out, listOf(leg), fill.price, nowMs, fill.isMaker,
                    Ihg3TradeEventType.BASKET_TP, "GRID_TP_L${leg.level + 1}")
                return@forEach
            }
            if (!leg.trailingArmed) {
                if (!touched) return@forEach
                val stop = out.lastPrice * if (long) 1.0 - active.trailingPct / 100.0 else 1.0 + active.trailingPct / 100.0
                out = out.copy(legs = out.legs.map { if (it.id == leg.id) it.copy(trailingArmed = true,
                    trailingExtreme = out.lastPrice, trailingStopPrice = stop, updatedMs = nowMs) else it })
                return@forEach
            }
            val previousExtreme = leg.trailingExtreme.takeIf { it > 0 } ?: out.lastPrice
            val extreme = if (long) max(previousExtreme, out.lastPrice) else min(previousExtreme, out.lastPrice)
            val candidate = extreme * if (long) 1.0 - active.trailingPct / 100.0 else 1.0 + active.trailingPct / 100.0
            val previousStop = leg.trailingStopPrice.takeIf { it > 0 } ?: candidate
            val stop = if (long) max(previousStop, candidate) else min(previousStop, candidate)
            val trailingLeg = leg.copy(trailingExtreme = extreme, trailingStopPrice = stop, updatedMs = nowMs)
            out = out.copy(legs = out.legs.map { if (it.id == leg.id) trailingLeg else it })
            val retraced = if (long) out.lastPrice <= stop else out.lastPrice >= stop
            if (retraced) {
                val fill = SimFillModel.takerFill(!long, out.lastPrice)
                out = closeLegs(out, listOf(trailingLeg), fill.price, nowMs, false,
                    Ihg3TradeEventType.BASKET_TP, "TRAILING_TP_L${leg.level + 1}")
            }
        }
        return recalc(out)
    }

    private fun detectBreakout(s: Ihg3State, candles: List<Candle>, rules: Ihg3Rules, nowMs: Long): Ihg3State {
        if (s.bandAtr <= 0 || candles.size < 3) return s
        val last3 = candles.takeLast(3)
        val upper = last3.all { it.close > s.disasterS }
        val lower = last3.all { it.close < s.disasterL }
        if (!upper && !lower) {
            return if (s.breachSinceMs > 0 && last3.all { it.close in s.anchorL..s.anchorS })
                s.copy(breachSinceMs = 0L) else s
        }
        val hedgeSide = if (upper) Ihg3Side.LONG else Ihg3Side.SHORT
        val delta = s.gridQty(Ihg3Side.LONG) - s.gridQty(Ihg3Side.SHORT)
        val required = if (upper) -delta else delta
        var out = cancelEntries(s, nowMs).copy(breachSinceMs = if (s.breachSinceMs > 0) s.breachSinceMs else nowMs)
        if (required <= 0) return out.copy(
            riskBlocks = (out.riskBlocks + "BREAKOUT ${if (upper) "UP" else "DOWN"}: дисбаланс уже покрыт встречной позицией; сетка заморожена").distinct())
        val qty = Ihg3Grid.roundDown(required, rules.qtyStep)
        if (qty < rules.minQty) return out.copy(
            riskBlocks = (out.riskBlocks + "HEDGE: требуемый объём ниже minQty; сетка заморожена").distinct())
        val fill = SimFillModel.takerFill(hedgeSide == Ihg3Side.LONG, out.lastPrice)
        val fee = fill.price * qty * IHG3_TAKER
        val id = "${config.id}-${out.generation}-HEDGE-$nowMs"
        val leg = Ihg3Leg(id, out.generation.toString(), hedgeSide, Ihg3Grid.LOCK_LEVEL,
            out.generation.toInt(), qty, fill.price, 0.0, Ihg3LegStatus.FILLED, nowMs, nowMs,
            fill.price, nowMs, entryFee = fee, clientOrderId = id.take(36), riskUsdt = sessionConfig(s).maxLossUsdt)
        val event = Ihg3TradeEvent(id, hedgeSide, Ihg3TradeEventType.LOCK_ENTRY, fill.price, qty, nowMs, Ihg3Grid.LOCK_LEVEL)
        out = out.copy(
            equity = out.equity - fee, realizedPnl = out.realizedPnl - fee,
            feesPaid = out.feesPaid + fee, dayNetPnl = out.dayNetPnl - fee,
            legs = out.legs + leg, tradeEvents = out.tradeEvents + event,
            lockSide = hedgeSide, lockEntry = fill.price, lockPeakPct = qty,
            lockArmed = false, stable15m = 0, lastHedgeUnwindMs = 0L)
        return recalc(out)
    }

    private fun manageHedge(s: Ihg3State, candles: List<Candle>, rules: Ihg3Rules, nowMs: Long): Ihg3State {
        val side = s.lockSide ?: return s
        val leg = s.openLockLeg(side) ?: return clearLock(s)
        var out = s
        val returned = candles.size >= 3 && candles.takeLast(3).all { it.close in out.anchorL..out.anchorS }
        if (returned || out.stable15m >= 4) out = out.copy(lockArmed = true)
        if (!out.lockArmed) return out.copy(
            riskBlocks = (out.riskBlocks + "HEDGE $side: жду возврат в диапазон или 4 спокойные свечи 15m").distinct())
        if (out.lastHedgeUnwindMs > 0 && nowMs - out.lastHedgeUnwindMs < 10_000L) return out
        val originalPart = out.lockPeakPct / 4.0
        val part = if (originalPart > 0 && leg.qty > originalPart * 1.5)
            Ihg3Grid.roundDown(originalPart, rules.qtyStep).coerceAtLeast(rules.minQty).coerceAtMost(leg.qty) else leg.qty
        val recenterAfterHedge = out.stable15m >= 4
        val fill = SimFillModel.takerFill(side == Ihg3Side.SHORT, out.lastPrice)
        out = closeLegs(out, listOf(leg), fill.price, nowMs, false,
            Ihg3TradeEventType.LOCK_TP, "HEDGE_UNWIND", partialQty = part)
        out = out.copy(lastHedgeUnwindMs = nowMs)
        return if (out.openLockLeg(side) == null) clearLock(out).copy(
            stable15m = if (recenterAfterHedge) 4 else 0,
            lockArmed = recenterAfterHedge, lastHedgeUnwindMs = nowMs)
            else recalc(out)
    }

    private fun riskCheck(s: Ihg3State, nowMs: Long): Ihg3State {
        val active = sessionConfig(s)
        val hasOpen = s.legs.any { it.openPosition }
        val costs = s.grossExposure() * (IHG3_TAKER + SimFillModel.TAKER_SLIPPAGE_PCT / 100.0)
        val liquidation = s.basketRealized() + s.floatingPnl - costs
        val peak = max(s.campaignPeakPnl, liquidation)
        val drawdown = peak - liquidation
        val dailyLimit = s.dayStartEquity * active.dailyLossPct / 100.0
        val reason = when {
            active.stopAbovePrice > 0 && s.lastPrice >= active.stopAbovePrice -> "PRICE_STOP_ABOVE"
            active.stopBelowPrice > 0 && s.lastPrice <= active.stopBelowPrice -> "PRICE_STOP_BELOW"
            active.campaignTakeProfitUsdt > 0 && liquidation >= active.campaignTakeProfitUsdt -> "CAMPAIGN_TP"
            active.maxDrawdownUsdt > 0 && drawdown >= active.maxDrawdownUsdt -> "MAX_DRAWDOWN"
            active.stopInNeutral && active.gridMode == "NEUTRAL" && s.anchorL > 0 &&
                (s.lastPrice < s.anchorL || s.lastPrice > s.anchorS) -> "NEUTRAL_RANGE_STOP"
            hasOpen && liquidation <= -active.maxLossUsdt -> "MAX_BOT_LOSS"
            dailyLimit > 0 && s.dayNetPnl <= -dailyLimit -> "DAILY_LOSS"
            else -> return s.copy(campaignPeakPnl = peak, riskBlocks = (s.riskBlocks +
                "Риск: закрытие ${"%.2f".format(liquidation)} · план L ${"%.2f".format(s.riskLongUsdt)} / S ${"%.2f".format(s.riskShortUsdt)} · лимит −${active.maxLossUsdt}").distinct())
        }
        val closed = closeAll(cancelEntries(s, nowMs), s.lastPrice, nowMs, Ihg3TradeEventType.DISASTER, reason)
        return clearSession(closed).copy(running = false, stopping = false, phase = Ihg3Phase.T4,
            migrationNote = "$reason: " + (if (active.gridStyle == "GCX") "фиксированная сетка закрыта"
                else "сетка и hedge закрыты") + " по заданному защитному правилу; автоматический перезапуск запрещён")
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
        return out.copy(lockSide = null, lockEntry = 0.0,
            lockPeakPct = 0.0, lockArmed = false, breachSinceMs = 0L)
    }

    private fun closeLegs(
        s: Ihg3State, closing: List<Ihg3Leg>, price: Double, nowMs: Long, maker: Boolean,
        reason: Ihg3TradeEventType, reasonDetail: String, partialQty: Double = 0.0,
    ): Ihg3State {
        val ids = closing.map { it.id }.toSet()
        val open = s.legs.filter { it.id in ids && it.openPosition }.map { leg ->
            if (partialQty > 0 && closing.size == 1) {
                val fraction = (partialQty / leg.qty).coerceIn(0.0, 1.0)
                leg.copy(qty = partialQty, entryFee = leg.entryFee * fraction, riskUsdt = leg.riskUsdt * fraction)
            } else leg
        }
        val qty = open.sumOf { it.qty }
        if (qty <= 0 || price <= 0 || open.map { it.side }.distinct().size != 1) return s
        val side = open.first().side
        val totalSideQty = s.qty(side)
        val funding = s.funding(side) * if (totalSideQty > 0) qty / totalSideQty else 0.0
        val entryFees = open.sumOf { it.entryFee }
        val gross = open.sumOf { (if (side == Ihg3Side.LONG) price - it.fillPrice else it.fillPrice - price) * it.qty }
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
            component = when {
                open.all { it.isLock } -> "HEDGE"
                reasonDetail.startsWith("GRID_TP") || reasonDetail.startsWith("TRAILING_TP") -> "GRID"
                reasonDetail.startsWith("RECENTER") -> "RECENTER"
                else -> "STOP"
            },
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
                    val remaining = if (partialQty > 0 && closing.size == 1) leg.qty - partialQty else 0.0
                    if (remaining > 1e-12) {
                        val fraction = remaining / leg.qty
                        leg.copy(qty = remaining, entryFee = leg.entryFee * fraction,
                            riskUsdt = leg.riskUsdt * fraction, updatedMs = nowMs)
                    } else {
                        val legGross = (if (side == Ihg3Side.LONG) price - leg.fillPrice else leg.fillPrice - price) * leg.qty
                        val legExitFee = price * leg.qty * (if (maker) IHG3_MAKER else IHG3_TAKER)
                        val legFunding = funding * leg.qty / qty
                        leg.copy(status = Ihg3LegStatus.CLOSED, closePrice = price, closedMs = nowMs,
                            netPnl = legGross - leg.entryFee - legExitFee + legFunding, updatedMs = nowMs)
                    }
                }
            },
            recentRounds = s.recentRounds + round, tradeEvents = s.tradeEvents + event)
    }

    private fun cancelEntries(s: Ihg3State, nowMs: Long, side: Ihg3Side? = null): Ihg3State = s.copy(
        legs = s.legs.map {
            if (!it.isLock && it.activeEntry && (side == null || it.side == side))
                it.copy(status = Ihg3LegStatus.CANCELLED, updatedMs = nowMs) else it
        })

    private fun clearLock(s: Ihg3State): Ihg3State = s.copy(lockSide = null, lockEntry = 0.0,
        lockPeakPct = 0.0, lockArmed = false, breachSinceMs = 0L)

    private fun clearSession(s: Ihg3State): Ihg3State = clearLock(s).copy(
        anchorL = 0.0, anchorS = 0.0, disasterL = 0.0, disasterS = 0.0,
        sessionQty = 0.0, sessionLevels = 0, sessionStepPct = 0.0,
        sessionMargin = 0.0, sessionLeverage = 0, sessionStartedMs = 0L,
        cycleStartedL = 0L, cycleStartedS = 0L, basketBaseRealized = s.realizedPnl,
        breachSinceMs = 0L, knifeUntilMs = 0L, bandCenter = 0.0, bandAtr = 0.0,
        lastBandMs = 0L, stable15m = 0, lastHedgeUnwindMs = 0L,
        recoveryLegacy = false, stopping = false, algorithm = config.algorithm, gcxInitialized = false,
        sessionConfigJson = "", sessionLegMargin = 0.0, sessionBaseQty = 0.0,
        riskLongUsdt = 0.0, riskShortUsdt = 0.0, riskBudgetLongUsdt = 0.0, riskBudgetShortUsdt = 0.0,
        allowedLongLevels = emptyList(), allowedShortLevels = emptyList(), riskSizingNote = "",
        campaignPeakPnl = 0.0, basketBaseRoundCount = s.recentRounds.size,
        reinvestCreditUsdt = if (config.reinvest) max(0.0, s.basketRealized()) else 0.0)

    private fun updateKnife(s: Ihg3State, snapshot: Ihg3Snapshot, nowMs: Long): Pair<Ihg3State, Boolean> {
        priceHistory.add(nowMs to snapshot.price)
        while (priceHistory.isNotEmpty() && nowMs - priceHistory.first.first > 60_000L) priceHistory.removeFirst()
        val prices = priceHistory.map { it.second }
        val rangePct = if (prices.isEmpty() || snapshot.price <= 0) 0.0 else (prices.max() - prices.min()) / snapshot.price
        val step = if (s.bandAtr > 0 && snapshot.price > 0) s.bandAtr / snapshot.price else config.gridStepPct / 100.0
        val knifeMove = rangePct > maxOf(0.010, 2.0 * step)
        val until = if (knifeMove) nowMs + 120_000L else s.knifeUntilMs
        val mark = snapshot.markPrice.takeIf { it > 0 } ?: snapshot.price
        val markKnife = mark > 0 && abs(snapshot.price - mark) / mark > 0.003
        return s.copy(knifeUntilMs = until) to (nowMs < until || markKnife)
    }

    private fun finish(s: Ihg3State, knife: Boolean): Ihg3State {
        val out = cleanup(recalc(syncDisplay(s)))
        val scenario = when {
            out.recoveryLegacy -> "RECOVERY: старая корзина; новые входы запрещены"
            out.stopping -> "STOPPING: новые входы запрещены; TP и снятие hedge продолжаются"
            out.lockSide != null -> "HEDGE ${out.lockSide} · ${if (out.lockArmed) "поэтапное снятие" else "ожидание подтверждения выхода"}"
            knife -> "НОЖ: новые входы приостановлены; TP работают"
            out.autoTargetMode.isNotBlank() && !out.autoEntriesAllowed -> "AUTO WAIT · ${out.autoTargetMode} · новые входы запрещены"
            out.autoTargetMode.isNotBlank() -> "AUTO ${out.gridMode} · цель ${out.autoTargetMode} · ${out.anchorL}…${out.anchorS}"
            out.algorithm == IHG3_GCX_ALGORITHM && !out.autoEntriesAllowed -> "GCX WAIT · ${out.gridMode} · цена вне диапазона или риск не валиден"
            out.algorithm == IHG3_GCX_ALGORITHM && out.anchorL <= 0 -> "Ожидание фактического GCX-диапазона 15m"
            out.algorithm == IHG3_GCX_ALGORITHM -> "GCX ${out.gridMode} · фиксированные ${out.anchorL}…${out.anchorS} · без hedge"
            out.anchorL <= 0 -> "Ожидание EMA20/ATR14 диапазона"
            else -> "RANGE ${out.gridMode} · ${out.anchorL}…${out.anchorS}"
        }
        val phase = when {
            !out.running -> Ihg3Phase.T4
            out.stopping || out.lockSide != null || knife -> Ihg3Phase.T3
            out.legs.any { it.openPosition } -> Ihg3Phase.T2
            out.legs.any { it.activeEntry } || out.anchorL > 0 -> Ihg3Phase.T1
            else -> Ihg3Phase.T0
        }
        return out.copy(scenario = scenario, phase = phase, tickError = "",
            scenarioCode = when {
                out.recoveryLegacy -> Ihg3ScenarioCode.RESTORE_RECOVERY
                out.lockSide != null -> Ihg3ScenarioCode.EXPOSURE_HEDGE_LIMIT
                knife -> Ihg3ScenarioCode.STORM_CLIMAX
                else -> Ihg3ScenarioCode.RANGE_CONFIRMED
            }, governor = if (knife) Ihg3Governor.TRANSITION else Ihg3Governor.RANGE_CONFIRMED,
            direction = when (out.gridMode) {
                "LONG" -> Ihg3Direction.LONG
                "SHORT" -> Ihg3Direction.SHORT
                else -> Ihg3Direction.MIXED
            }, advisorScore = 0, advisorAdx = 0.0, advisorBull = 0, advisorBear = 0)
    }

    private fun syncDisplay(s: Ihg3State): Ihg3State {
        fun values(side: Ihg3Side): Triple<Double, Double, Double> {
            val open = s.openLegs(side); val qty = open.sumOf { it.qty }
            if (qty <= 0) return Triple(0.0, 0.0, 0.0)
            val notional = open.sumOf { it.fillPrice * it.qty }; val entryFees = open.sumOf { it.entryFee }
            val funding = s.funding(side); val exitRate = IHG3_TAKER + SimFillModel.TAKER_SLIPPAGE_PCT / 100.0
            val be = if (side == Ihg3Side.LONG) (notional + entryFees - funding) / (qty * (1.0 - exitRate))
                else (notional - entryFees + funding) / (qty * (1.0 + exitRate))
            val grid = open.filter { !it.isLock && it.tpPrice > 0 }
            val tp = when {
                grid.isNotEmpty() && side == Ihg3Side.LONG -> grid.minOf { it.tpPrice }
                grid.isNotEmpty() -> grid.maxOf { it.tpPrice }
                else -> 0.0
            }
            val net = grid.sumOf { IhgFloatingGrid.cycleNet(side, it.fillPrice, it.tpPrice, it.qty) } + funding
            return Triple(be, tp, net)
        }
        val long = values(Ihg3Side.LONG); val short = values(Ihg3Side.SHORT)
        return s.copy(breakevenL = long.first, takeProfitL = long.second, takeProfitNetL = long.third,
            breakevenS = short.first, takeProfitS = short.second, takeProfitNetS = short.third,
            tpVersionL = s.tpVersionL + if (long.second != s.takeProfitL) 1 else 0,
            tpVersionS = s.tpVersionS + if (short.second != s.takeProfitS) 1 else 0)
    }

    private fun cleanup(s: Ihg3State): Ihg3State = s.copy(
        legs = s.legs.filter { it.activeEntry || it.openPosition || it.updatedMs == 0L ||
            it.updatedMs >= s.lastPriceMs - 86_400_000L }.takeLast(240))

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
                if (leg.side == Ihg3Side.LONG) leg.copy(mfePrice = max(mfeBase, s.lastPrice), maePrice = min(maeBase, s.lastPrice))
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
}
