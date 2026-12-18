package com.cryptobot.app.capsule

import com.cryptobot.app.data.Candle
import com.cryptobot.app.data.Ticker
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Чистое ядро Б1 «PUMP/DUMP REVERSAL». Детектор повторяет формулы Советника,
 * но принимает только закрытые 15m-бары. Вход против импульса разрешён лишь
 * после отдельного 5m-подтверждения — здесь нет сети, Android и исполнения.
 */
object B1PumpDumpLogic {
    const val ALGORITHM = "B1_PUMP_DUMP_REVERSAL_V1"
    const val SCAN_BARS = 60
    const val MIN_TURNOVER_USDT = 20_000_000.0
    const val MAX_SPREAD_PCT = 0.10
    const val VOL_ACTIVE = 3.0
    const val MOVE_ACTIVE_PCT = 3.0
    const val MOVE_WATCH_PCT = 2.0
    const val STRONG_VOL = 5.0
    const val STRONG_MOVE_PCT = 5.0
    const val TAKER_FEE_PCT = 0.055
    const val STOP_ATR = 1.5
    const val EXTREME_BUFFER_ATR = 0.25
    const val ANTI_CHASE_ATR = 0.25
    const val COST_FLOOR_MULT = 4.0
    const val SPREAD_FLOOR_MULT = 2.0
    const val TP1_R = 1.0
    const val TP2_R = 2.0
    const val TP1_FRACTION = 0.5
    const val TRAIL_ATR = 1.5
    const val CANDIDATE_TTL_MS = 75L * 60_000L
    const val MANAGER_PASS_MS = 20_000L
    const val COOLDOWN_MS = 4L * 3_600_000L
    const val STAGNATION_MS = 4L * 3_600_000L
    const val CAMPAIGN_MAX_MS = 24L * 3_600_000L
    const val DAILY_STOP_PCT = 2.0

    enum class Kind { PUMP, DUMP, WATCH_PUMP, WATCH_DUMP }

    data class Detection(
        val symbol: String,
        val kind: Kind,
        val signalBarMs: Long,
        val price: Double,
        val rsi: Double,
        val volRatio: Double,
        val movePct: Double,
        val atr15: Double,
        val eventHigh: Double,
        val eventLow: Double,
    ) {
        val active: Boolean get() = kind == Kind.PUMP || kind == Kind.DUMP
        val longSide: Boolean get() = kind == Kind.DUMP || kind == Kind.WATCH_DUMP
        val strong: Boolean get() = active && volRatio >= STRONG_VOL &&
            abs(movePct) >= STRONG_MOVE_PCT && if (longSide) rsi <= 25.0 else rsi >= 75.0
        val eventId: String get() = "$symbol|$signalBarMs|${if (longSide) "L" else "S"}"
        val typeRu: String get() = when (kind) {
            Kind.PUMP -> if (strong) "PUMP STRONG → SHORT" else "PUMP → SHORT"
            Kind.DUMP -> if (strong) "DUMP STRONG → LONG" else "DUMP → LONG"
            Kind.WATCH_PUMP -> "PUMP · наблюдение"
            Kind.WATCH_DUMP -> "DUMP · наблюдение"
        }
    }

    data class Rules(
        val tickSize: Double,
        val minOrderQty: Double,
        val maxMktOrderQty: Double,
        val qtyStep: Double,
        val minNotionalValue: Double,
    )

    data class EntryPlan(
        val entry: Double,
        val stop: Double,
        val tp1: Double,
        val tp2: Double,
        val qty: Double,
        val riskAbs: Double,
        val riskUsdt: Double,
        val netRr: Double,
    )

    data class EntryDecision(val plan: EntryPlan? = null, val reason: String = "")

    fun closed(candles: List<Candle>, barMs: Long, nowMs: Long): List<Candle> =
        candles.filter { it.startTime + barMs <= nowMs }.sortedBy { it.startTime }

    /** Формула RSI Wilder идентична advisor.html, включая стартовое SMA14. */
    fun rsi(closes: List<Double>, period: Int = 14): Double {
        if (closes.size < period + 1) return 50.0
        var gains = 0.0
        var losses = 0.0
        for (i in 1..period) {
            val d = closes[i] - closes[i - 1]
            if (d > 0) gains += d else losses -= d
        }
        var avgGain = gains / period
        var avgLoss = losses / period
        for (i in period + 1 until closes.size) {
            val d = closes[i] - closes[i - 1]
            avgGain = (avgGain * (period - 1) + if (d > 0) d else 0.0) / period
            avgLoss = (avgLoss * (period - 1) + if (d < 0) -d else 0.0) / period
        }
        if (avgLoss == 0.0) return 100.0
        return 100.0 - 100.0 / (1.0 + avgGain / avgLoss)
    }

    fun atr(candles: List<Candle>, period: Int = 14): Double {
        if (candles.size < period + 1) return 0.0
        val trs = ArrayList<Double>(candles.size - 1)
        for (i in 1 until candles.size) {
            val c = candles[i]
            val p = candles[i - 1]
            trs += max(c.high - c.low, max(abs(c.high - p.close), abs(c.low - p.close)))
        }
        var value = trs.take(period).average()
        for (i in period until trs.size) value = (value * (period - 1) + trs[i]) / period
        return value
    }

    /** Детектор Советника: active и watch разделены, watch никогда не открывает риск. */
    fun detect(symbol: String, closed15: List<Candle>): Detection? {
        if (closed15.size < SCAN_BARS) return null
        val cs = closed15.sortedBy { it.startTime }
        val last = cs.last()
        val closes = cs.map { it.close }
        val avgVol = cs.dropLast(1).takeLast(20).map { it.volume }.average()
        if (avgVol <= 0.0 || last.close <= 0.0 || last.volume <= 0.0) return null
        val base = closes[closes.size - 5]
        if (base <= 0.0) return null
        val volRatio = last.volume / avgVol
        val movePct = (last.close - base) / base * 100.0
        val rsi = rsi(closes)
        val atr15 = atr(cs)
        if (!rsi.isFinite() || !atr15.isFinite() || atr15 <= 0.0) return null
        val kind = when {
            volRatio >= VOL_ACTIVE && movePct >= MOVE_ACTIVE_PCT && rsi >= 65.0 -> Kind.PUMP
            volRatio >= VOL_ACTIVE && movePct <= -MOVE_ACTIVE_PCT && rsi <= 35.0 -> Kind.DUMP
            volRatio >= VOL_ACTIVE && movePct >= MOVE_WATCH_PCT && rsi >= 55.0 -> Kind.WATCH_PUMP
            volRatio >= VOL_ACTIVE && movePct <= -MOVE_WATCH_PCT && rsi <= 45.0 -> Kind.WATCH_DUMP
            else -> return null
        }
        return Detection(symbol, kind, last.startTime, last.close, rsi, volRatio,
            movePct, atr15, last.high, last.low)
    }

    /** Однобарный слом структуры после экстремума; формирующиеся бары сюда не попадают. */
    fun confirmed(longSide: Boolean, previous: Candle, current: Candle): Boolean {
        val range = current.high - current.low
        if (range <= 0.0) return false
        return if (longSide) {
            current.close > previous.high && current.close >= current.low + range * 0.5
        } else {
            current.close < previous.low && current.close <= current.low + range * 0.5
        }
    }

    fun roundDown(value: Double, quantum: Double): Double =
        if (quantum <= 0.0) value else floor(value / quantum + 1e-9) * quantum

    private fun roundPrice(value: Double, tick: Double): Double =
        if (tick <= 0.0) value else floor(value / tick + 0.5) * tick

    fun buildEntry(
        d: Detection,
        eventHigh: Double,
        eventLow: Double,
        confirmationClose: Double,
        ticker: Ticker,
        entry: Double,
        equity: Double,
        riskPct: Double,
        rules: Rules,
    ): EntryDecision {
        if (!entry.isFinite() || entry <= 0.0 || equity <= 0.0 || riskPct <= 0.0)
            return EntryDecision(reason = "некорректные цена/эквити/риск")
        if (abs(entry - confirmationClose) > ANTI_CHASE_ATR * d.atr15)
            return EntryDecision(reason = "погоня >0.25×ATR15")
        val rawStop = if (d.longSide) {
            min(entry - STOP_ATR * d.atr15, eventLow - EXTREME_BUFFER_ATR * d.atr15)
        } else {
            max(entry + STOP_ATR * d.atr15, eventHigh + EXTREME_BUFFER_ATR * d.atr15)
        }
        val stop = roundPrice(rawStop, rules.tickSize)
        val riskAbs = if (d.longSide) entry - stop else stop - entry
        if (!riskAbs.isFinite() || riskAbs <= 0.0) return EntryDecision(reason = "стоп не по стороне")
        val roundTrip = entry * 2.0 * TAKER_FEE_PCT / 100.0
        val spreadAbs = entry * max(ticker.spreadPct, 0.0) / 100.0
        val floorRisk = max(COST_FLOOR_MULT * roundTrip, SPREAD_FLOOR_MULT * spreadAbs)
        if (riskAbs < floorRisk) return EntryDecision(reason = "стоп меньше пола издержек")
        val budget = equity * riskPct / 100.0
        val qty = roundDown(budget / (riskAbs + roundTrip), rules.qtyStep)
        if (qty <= 0.0 || qty < rules.minOrderQty) return EntryDecision(reason = "minQty превышает риск-бюджет")
        if (qty > rules.maxMktOrderQty) return EntryDecision(reason = "qty выше maxMktOrderQty")
        if (qty * entry < rules.minNotionalValue) return EntryDecision(reason = "minNotional превышает риск-бюджет")
        val riskNow = if (d.longSide) entry - stop else stop - entry
        if (riskNow <= 0.0) return EntryDecision(reason = "стоп не по стороне после округления")
        val tp1 = roundPrice(if (d.longSide) entry + TP1_R * riskNow else entry - TP1_R * riskNow,
            rules.tickSize)
        val tp2 = roundPrice(if (d.longSide) entry + TP2_R * riskNow else entry - TP2_R * riskNow,
            rules.tickSize)
        val netRr = (1.5 * riskNow - roundTrip) / (riskNow + roundTrip)
        return EntryDecision(EntryPlan(entry, stop, tp1, tp2, qty, riskNow,
            qty * (riskNow + roundTrip), netRr))
    }

    fun freeSlots(maxOpen: Int, openPositions: Int, pendingEntries: Int = 0): Int =
        (maxOpen.coerceIn(1, 5) - openPositions - pendingEntries).coerceAtLeast(0)

    fun gross(longSide: Boolean, entry: Double, exit: Double, qty: Double): Double =
        (exit - entry) * (if (longSide) 1.0 else -1.0) * qty

    fun beStop(longSide: Boolean, entry: Double): Double =
        entry * (1.0 + (if (longSide) 1.0 else -1.0) * 2.0 * TAKER_FEE_PCT / 100.0)

    fun mfeR(longSide: Boolean, entry: Double, riskAbs: Double, price: Double): Double =
        if (riskAbs <= 0.0) 0.0 else (price - entry) * (if (longSide) 1.0 else -1.0) / riskAbs

    fun chandelier(longSide: Boolean, favorableExtreme: Double, atr15: Double): Double =
        if (longSide) favorableExtreme - TRAIL_ATR * atr15 else favorableExtreme + TRAIL_ATR * atr15

    fun dailyStopHit(todayNet: Double, equity: Double): Boolean =
        equity > 0.0 && todayNet <= -equity * DAILY_STOP_PCT / 100.0
}
