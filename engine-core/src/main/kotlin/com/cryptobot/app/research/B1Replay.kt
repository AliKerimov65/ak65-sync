package com.cryptobot.app.research

import com.cryptobot.app.capsule.B1PumpDumpLogic
import com.cryptobot.app.data.Candle
import com.cryptobot.app.data.Ticker
import com.cryptobot.app.engine.SimFillModel
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

private data class B1Candidate(
    val detection: B1PumpDumpLogic.Detection,
    val createdMs: Long,
    val expiresMs: Long,
    val eventHigh: Double,
    val eventLow: Double,
    val last5BarMs: Long,
    val confirmationClose: Double = 0.0,
    val confirmationMs: Long = 0L,
)

private data class B1Position(
    val detection: B1PumpDumpLogic.Detection,
    val plan: B1PumpDumpLogic.EntryPlan,
    val bornMs: Long,
    val nextFundingMs: Long,
    val qty: Double,
    val stop: Double,
    val stage: Int = 0,
    val trailActive: Boolean = false,
    val peak: Double,
    val trough: Double,
    val mfeR: Double = 0.0,
    val maeR: Double = 0.0,
    val lastProgressMs: Long,
    val realizedNet: Double,
    val grossPnl: Double = 0.0,
    val fees: Double,
    val fundingNet: Double = 0.0,
    val lastFundingMs: Long = 0L,
)

class B1ReplayResult(
    val trades: List<LabTrade>,
    val funnel: Map<String, Int>,
    val openPositions: Int,
)

/** Временной replay адаптер; все пороги и ценовые формулы вызываются из B1PumpDumpLogic. */
fun replayB1(
    symbol: String,
    history: ReplayHistory,
    rules: B1PumpDumpLogic.Rules,
    spreadBps: Double,
    equity: Double,
    riskPct: Double,
): B1ReplayResult {
    var candidate: B1Candidate? = null
    var position: B1Position? = null
    var seenEventId = ""
    var cooldownUntil = 0L
    var day = Long.MIN_VALUE
    var todayNet = 0.0
    val trades = ArrayList<LabTrade>()
    val funnel = linkedMapOf(
        "scans" to 0, "watch" to 0, "active" to 0, "confirmed" to 0,
        "rejected" to 0, "entries" to 0, "dailyStopSkips" to 0,
    )
    fun bump(key: String) { funnel[key] = (funnel[key] ?: 0) + 1 }
    val cursor = ReplayCursor(history)

    history.candles1m.indices.forEach { index ->
        val f = cursor.frame(index)
        val now = f.nowMs
        val currentDay = now / 86_400_000L
        if (day != currentDay) { day = currentDay; todayNet = 0.0 }
        val price = f.bar.close
        val spread = price * spreadBps / 10_000.0
        val ticker = Ticker(symbol, price, 0.0, 0.0, f.turnover24h, 0.0, 0.0,
            f.fundingRate, f.nextFundingMs, price - spread / 2.0, price + spread / 2.0)

        position?.let { original ->
            var p = original
            val mfe = B1PumpDumpLogic.mfeR(p.detection.longSide, p.plan.entry, p.plan.riskAbs, price)
            val mae = -mfe
            if (mfe > p.mfeR || mae > p.maeR) {
                p = p.copy(mfeR = max(p.mfeR, mfe), maeR = max(p.maeR, mae),
                    peak = max(p.peak, price), trough = min(p.trough, price),
                    lastProgressMs = if (mfe > p.mfeR) now else p.lastProgressMs)
            }
            if (p.nextFundingMs > 0 && now >= p.nextFundingMs && p.lastFundingMs < p.nextFundingMs) {
                val at = p.nextFundingMs
                val delta = (if (p.detection.longSide) -f.fundingRate else f.fundingRate) * p.qty * price
                p = p.copy(realizedNet = p.realizedNet + delta, fundingNet = p.fundingNet + delta,
                    lastFundingMs = at, nextFundingMs = 0L)
                todayNet += delta
            }
            if (p.nextFundingMs <= 0 && f.nextFundingMs > p.lastFundingMs)
                p = p.copy(nextFundingMs = f.nextFundingMs)

            fun close(reason: String, marketPrice: Double) {
                val fill = SimFillModel.takerFill(!p.detection.longSide, marketPrice)
                val gross = B1PumpDumpLogic.gross(p.detection.longSide, p.plan.entry, fill.price, p.qty)
                val exitFee = p.qty * fill.price * B1PumpDumpLogic.TAKER_FEE_PCT / 100.0
                val totalNet = p.realizedNet + gross - exitFee
                val final = p.copy(realizedNet = totalNet, grossPnl = p.grossPnl + gross,
                    fees = p.fees + exitFee, qty = 0.0)
                trades += LabTrade(B1PumpDumpLogic.ALGORITHM, symbol,
                    if (p.detection.longSide) "LONG" else "SHORT",
                    if (p.detection.strong) "STRONG" else "NORMAL", p.detection.eventId,
                    p.bornMs, now, final.grossPnl, final.realizedNet, final.fees,
                    final.fundingNet, reason, p.plan.riskUsdt, final.mfeR, final.maeR)
                todayNet += gross - exitFee
                cooldownUntil = now + B1PumpDumpLogic.COOLDOWN_MS
                position = null
            }

            val age = now - p.bornMs
            val stopHit = if (p.detection.longSide) price <= p.stop else price >= p.stop
            when {
                stopHit -> close(if (p.trailActive) "СТОП-ТРЕЙЛИНГ" else "СТОП", price)
                age >= B1PumpDumpLogic.CAMPAIGN_MAX_MS -> close("ТАЙМ-БОКС 24Ч", price)
                p.stage == 0 && age >= B1PumpDumpLogic.STAGNATION_MS && p.mfeR < 0.5 ->
                    close("СТАГНАЦИЯ 4Ч", price)
                p.stage == 0 && (if (p.detection.longSide) price >= p.plan.tp1 else price <= p.plan.tp1) -> {
                    val q = min(p.plan.qty * B1PumpDumpLogic.TP1_FRACTION, p.qty)
                    val fill = SimFillModel.takerFill(!p.detection.longSide, p.plan.tp1)
                    val gross = B1PumpDumpLogic.gross(p.detection.longSide, p.plan.entry, fill.price, q)
                    val exitFee = q * fill.price * B1PumpDumpLogic.TAKER_FEE_PCT / 100.0
                    val net = gross - exitFee
                    todayNet += net
                    p = p.copy(qty = p.qty - q, stage = 1,
                        stop = if (p.detection.longSide) max(p.stop, B1PumpDumpLogic.beStop(true, p.plan.entry))
                        else min(p.stop, B1PumpDumpLogic.beStop(false, p.plan.entry)),
                        realizedNet = p.realizedNet + net, grossPnl = p.grossPnl + gross,
                        fees = p.fees + exitFee)
                }
            }
            if (position != null) {
                if (p.stage == 1 && !p.detection.strong &&
                    (if (p.detection.longSide) price >= p.plan.tp2 else price <= p.plan.tp2)) {
                    close("TP2", price)
                } else if (p.stage == 1 && p.detection.strong && p.mfeR >= 2.0) {
                    p = p.copy(trailActive = true)
                    val closed = f.candles15m
                    if (closed.size >= 15) {
                        val atr = B1PumpDumpLogic.atr(closed)
                        val high = max(p.peak, closed.filter { it.startTime >= p.bornMs }.maxOfOrNull { it.high } ?: p.peak)
                        val low = min(p.trough, closed.filter { it.startTime >= p.bornMs }.minOfOrNull { it.low } ?: p.trough)
                        val trail = B1PumpDumpLogic.chandelier(p.detection.longSide,
                            if (p.detection.longSide) high else low, atr)
                        val tighter = if (p.detection.longSide) trail > p.stop else trail < p.stop
                        if (atr > 0 && tighter) p = p.copy(stop = trail, peak = high, trough = low)
                    }
                }
                if (position != null) position = p
            }
        }

        if (now % 3_600_000L == 0L) {
            bump("scans")
            if (f.turnover24h >= B1PumpDumpLogic.MIN_TURNOVER_USDT && ticker.spreadPct <= B1PumpDumpLogic.MAX_SPREAD_PCT) {
                val d = B1PumpDumpLogic.detect(symbol, f.candles15m)
                if (d != null) {
                    if (d.active) {
                        bump("active")
                        if (d.eventId != seenEventId && position == null && now >= cooldownUntil) {
                            candidate = B1Candidate(d, now, now + B1PumpDumpLogic.CANDIDATE_TTL_MS,
                                d.eventHigh, d.eventLow, d.signalBarMs)
                            seenEventId = d.eventId
                        }
                    } else bump("watch")
                }
            }
        }

        candidate?.let { original ->
            if (original.expiresMs <= now) candidate = null
            else if (original.confirmationClose <= 0 && now % 300_000L == 0L && f.candles5m.size >= 2) {
                val current = f.candles5m.last()
                if (current.startTime > original.last5BarMs) {
                    val previous = f.candles5m[f.candles5m.size - 2]
                    val newHigh = f.candles5m.filter { it.startTime >= original.detection.signalBarMs }
                        .maxOfOrNull { it.high } ?: original.eventHigh
                    val newLow = f.candles5m.filter { it.startTime >= original.detection.signalBarMs }
                        .minOfOrNull { it.low } ?: original.eventLow
                    val newExtreme = if (original.detection.longSide) newLow < original.eventLow else newHigh > original.eventHigh
                    candidate = if (newExtreme) original.copy(eventHigh = newHigh, eventLow = newLow,
                        last5BarMs = current.startTime)
                    else if (B1PumpDumpLogic.confirmed(original.detection.longSide, previous, current)) {
                        bump("confirmed")
                        original.copy(eventHigh = newHigh, eventLow = newLow, last5BarMs = current.startTime,
                            confirmationClose = current.close, confirmationMs = current.startTime)
                    } else original.copy(eventHigh = newHigh, eventLow = newLow, last5BarMs = current.startTime)
                }
            }
        }

        candidate?.let { c ->
            if (c.confirmationClose > 0 && position == null) {
                if (B1PumpDumpLogic.dailyStopHit(todayNet, equity)) {
                    bump("dailyStopSkips")
                } else {
                    val fill = SimFillModel.takerFill(c.detection.longSide, price)
                    val decision = B1PumpDumpLogic.buildEntry(c.detection, c.eventHigh, c.eventLow,
                        c.confirmationClose, ticker, fill.price, equity, riskPct, rules)
                    val plan = decision.plan
                    if (plan == null) {
                        bump("rejected")
                        candidate = c.copy(confirmationClose = 0.0, confirmationMs = 0L)
                    } else {
                        val entryFee = plan.entry * plan.qty * B1PumpDumpLogic.TAKER_FEE_PCT / 100.0
                        position = B1Position(c.detection, plan, now, f.nextFundingMs, plan.qty, plan.stop,
                            peak = plan.entry, trough = plan.entry, lastProgressMs = now,
                            realizedNet = -entryFee, fees = entryFee)
                        todayNet -= entryFee
                        candidate = null
                        bump("entries")
                    }
                }
            }
        }
    }
    return B1ReplayResult(trades, funnel, if (position == null) 0 else 1)
}
