package com.cryptobot.app.capsule

import com.cryptobot.app.data.Candle
import com.cryptobot.app.data.Ticker
import com.cryptobot.app.engine.SimFillModel
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Б2: трендовый возврат к VWAP/EMA21 на закрытых 1m по присланному scalper.py. */
object B2Logic {
    const val TOP_N = 100
    const val MIN_TURNOVER_24H = 30_000_000.0
    const val RISK_PER_TRADE = 0.005
    const val MAX_NOTIONAL_X = 2.0
    const val LEVERAGE = 5.0
    const val MAX_POSITIONS = 4
    const val DAILY_LOSS_LIMIT = 0.03
    const val MAX_CONSEC_LOSSES = 4
    const val LOSS_PAUSE_MS = 30L * 60_000L
    const val HOLD_MAX_MS = 15L * 60_000L
    const val SL_ATR = 1.2
    const val TP_ATR = 1.8
    const val MIN_TP_PCT = 0.0030
    const val MAX_SPREAD_PCT = 0.06
    const val MAX_MARK_LAST_DEV = 0.003
    const val MAX_INDEX_LAST_DEV = 0.005
    const val MAX_ABS_FUNDING = 0.001
    const val MAX_OI_JUMP = 0.05
    const val PUMP_MOVE_5M = 0.025
    const val VOL_Z_SPIKE = 4.0
    const val WICK_RATIO = 0.6
    const val WICK_RANGE_ATR = 2.0
    const val BOOK_DEPTH_PCT = 0.003
    const val MIN_DEPTH_USDT = 150_000.0
    const val MAX_IMBALANCE = 0.80
    const val MAX_SLIPPAGE = 0.0007
    const val BTC_SHOCK_5M = 0.015
    const val BLACKLIST_MS = 45L * 60_000L
    const val BTC_PAUSE_MS = 10L * 60_000L
    const val TAKER_FEE_PCT = 0.055

    data class Signal(
        val eventId: String,
        val symbol: String,
        val longSide: Boolean,
        val atrAbs: Double,
        val atrPct: Double,
        val volRatio: Double,
        val signalBarMs: Long,
    )

    data class Detection(val signal: Signal? = null, val stage: String, val reason: String)
    data class Rules(val tickSize: Double, val qtyStep: Double, val minQty: Double,
                     val maxMktQty: Double, val minNotional: Double)
    data class EntryPlan(val entry: Double, val sl: Double, val tp: Double, val qty: Double,
                         val riskPct: Double, val riskAbs: Double, val riskUsdt: Double)
    data class EntryDecision(val plan: EntryPlan? = null, val reason: String = "")
    data class Excursion(val mfeR: Double, val maeR: Double, val lastProgressMs: Long)
    data class BookLevel(val price: Double, val qty: Double)

    fun emaSeries(values: List<Double>, len: Int): DoubleArray {
        val out = DoubleArray(values.size) { Double.NaN }
        if (values.isEmpty()) return out
        val alpha = 2.0 / (len + 1.0)
        out[0] = values[0]
        for (i in 1 until values.size) out[i] = alpha * values[i] + (1.0 - alpha) * out[i - 1]
        return out
    }

    fun rsiSeriesWilder(values: List<Double>, len: Int = 7): DoubleArray {
        val out = DoubleArray(values.size) { Double.NaN }
        if (values.size < 2) return out
        var up = max(values[1] - values[0], 0.0)
        var down = max(values[0] - values[1], 0.0)
        out[1] = if (down == 0.0) 100.0 else 100.0 - 100.0 / (1.0 + up / down)
        for (i in 2 until values.size) {
            val d = values[i] - values[i - 1]
            up = (up * (len - 1) + max(d, 0.0)) / len
            down = (down * (len - 1) + max(-d, 0.0)) / len
            out[i] = if (down == 0.0) 100.0 else 100.0 - 100.0 / (1.0 + up / down)
        }
        return out
    }

    fun atrSeriesWilder(c: List<Candle>, len: Int = 14): DoubleArray {
        val out = DoubleArray(c.size) { Double.NaN }
        if (c.size <= len) return out
        var sum = 0.0
        for (i in 1 until c.size) {
            val tr = maxOf(c[i].high - c[i].low,
                abs(c[i].high - c[i - 1].close), abs(c[i].low - c[i - 1].close))
            if (i <= len) {
                sum += tr
                if (i == len) out[i] = sum / len
            } else out[i] = (out[i - 1] * (len - 1) + tr) / len
        }
        return out
    }

    fun vwapSeries(c: List<Candle>, len: Int = 30): DoubleArray {
        val out = DoubleArray(c.size) { Double.NaN }
        var pv = 0.0
        var volume = 0.0
        for (i in c.indices) {
            val typical = (c[i].high + c[i].low + c[i].close) / 3.0
            pv += typical * c[i].volume
            volume += c[i].volume
            if (i >= len) {
                val old = c[i - len]
                pv -= (old.high + old.low + old.close) / 3.0 * old.volume
                volume -= old.volume
            }
            if (volume > 0.0) out[i] = pv / volume
        }
        return out
    }

    fun tickerRejection(t: Ticker, oiJump: Double? = null): String? {
        if (t.bid1Price <= 0.0 || t.ask1Price <= t.bid1Price || t.markPrice <= 0.0) return "нет котировок"
        if ((t.ask1Price - t.bid1Price) / t.markPrice > MAX_SPREAD_PCT / 100.0) return "широкий спред"
        if (abs(t.lastPrice - t.markPrice) / t.markPrice > MAX_MARK_LAST_DEV) return "last≠mark"
        if (t.indexPrice > 0.0 && abs(t.lastPrice - t.indexPrice) / t.indexPrice > MAX_INDEX_LAST_DEV) return "last≠index"
        if (abs(t.fundingRate) > MAX_ABS_FUNDING) return "экстремальный funding"
        if (oiJump != null && abs(oiJump) > MAX_OI_JUMP) return "скачок OI"
        return null
    }

    fun candleManipulation(c: List<Candle>): String? {
        if (c.size < 60) return "мало закрытых баров"
        val i = c.lastIndex
        val atr = atrSeriesWilder(c)[i]
        if (!atr.isFinite() || atr <= 0.0 || c[i - 5].close <= 0.0) return "некорректные ATR/цена"
        if (abs(c[i].close / c[i - 5].close - 1.0) > PUMP_MOVE_5M) return "памп/дамп 5м"
        val window = c.takeLast(60)
        val recent = window.takeLast(3)
        val base = window.dropLast(3)
        val mean = base.map { it.volume }.average()
        val variance = base.map { (it.volume - mean) * (it.volume - mean) }.sum() / (base.size - 1).coerceAtLeast(1)
        val z = (recent.maxOf { it.volume } - mean) / (sqrt(variance) + 1e-9)
        if (z > VOL_Z_SPIKE) return "всплеск объёма z=${"%.1f".format(z)}"
        for (b in recent) {
            val range = b.high - b.low
            if (range <= 0.0) continue
            val wick = max(b.high - max(b.open, b.close), min(b.open, b.close) - b.low)
            if (range > WICK_RANGE_ATR * atr && wick / range > WICK_RATIO) return "длинная тень (stop-hunt)"
        }
        return null
    }

    /** Только закрытые 1m: EMA100/EMA21/VWAP30 → RSI7 + объём + EMA9. */
    fun detect(t: Ticker, c: List<Candle>): Detection {
        if (c.size < 110) return Detection(stage = "DATA", reason = "нужно 110 закрытых 1m")
        candleManipulation(c)?.let { return Detection(stage = "MANIPULATION", reason = it) }
        val closes = c.map { it.close }
        val e9 = emaSeries(closes, 9)
        val e21 = emaSeries(closes, 21)
        val e100 = emaSeries(closes, 100)
        val rsi = rsiSeriesWilder(closes)
        val atr = atrSeriesWilder(c)
        val vwap = vwapSeries(c)
        val i = c.lastIndex
        val cur = c[i]
        val prev = c[i - 1]
        val previousVolumes = c.takeLast(20).dropLast(1).map { it.volume }
        val vma = previousVolumes.average()
        val volRatio = if (vma > 0.0) cur.volume / vma else 0.0
        if (volRatio < 1.2) return Detection(stage = "SIGNAL", reason = "объём ×${"%.2f".format(volRatio)} < 1.2")
        val slope = if (e100[i - 10] > 0.0) e100[i] / e100[i - 10] - 1.0 else 0.0
        val long = cur.close > e100[i] && slope > 0.0 && e21[i] > e100[i] &&
            prev.low <= max(e21[i - 1], vwap[i - 1]) * 1.001 &&
            rsi[i - 1] < 40.0 && rsi[i] >= 40.0 && cur.close > cur.open && cur.close > e9[i]
        val short = cur.close < e100[i] && slope < 0.0 && e21[i] < e100[i] &&
            prev.high >= min(e21[i - 1], vwap[i - 1]) * 0.999 &&
            rsi[i - 1] > 60.0 && rsi[i] <= 60.0 && cur.close < cur.open && cur.close < e9[i]
        if (!long && !short) return Detection(stage = "SIGNAL", reason = "нет подтверждённого возврата к VWAP/EMA21")
        val side = if (long) "L" else "S"
        return Detection(Signal("${t.symbol}|$side|${cur.startTime}", t.symbol, long,
            atr[i], atr[i] / cur.close * 100.0, volRatio, cur.startTime),
            "ACCEPTED", if (long) "LONG VWAP/EMA21 + RSI40" else "SHORT VWAP/EMA21 + RSI60")
    }

    /** Глубина ±0,3%, спуфинг/стена и реальный VW market-ордера по уровням. */
    fun bookRejection(longSide: Boolean, notional: Double,
                      bids: List<BookLevel>, asks: List<BookLevel>): String? {
        if (bids.isEmpty() || asks.isEmpty() || notional <= 0.0) return "пустой стакан"
        val mid = (bids.first().price + asks.first().price) / 2.0
        if (mid <= 0.0) return "некорректная середина стакана"
        val bidDepth = bids.filter { it.price >= mid * (1.0 - BOOK_DEPTH_PCT) }.sumOf { it.price * it.qty }
        val askDepth = asks.filter { it.price <= mid * (1.0 + BOOK_DEPTH_PCT) }.sumOf { it.price * it.qty }
        if (min(bidDepth, askDepth) < MIN_DEPTH_USDT) return "тонкий стакан"
        val imbalance = (bidDepth - askDepth) / (bidDepth + askDepth)
        if (abs(imbalance) > MAX_IMBALANCE) return "перекос стакана"
        if ((longSide && imbalance < -0.5) || (!longSide && imbalance > 0.5)) return "стакан против входа"
        val levels = if (longSide) asks else bids
        var remaining = notional
        var quantity = 0.0
        var cost = 0.0
        for (level in levels) {
            val takeNotional = min(remaining, level.price * level.qty)
            val takeQty = takeNotional / level.price
            quantity += takeQty
            cost += takeNotional
            remaining -= takeNotional
            if (remaining <= 1e-9) break
        }
        if (remaining > 1e-9 || quantity <= 0.0) return "не хватает ликвидности"
        val average = cost / quantity
        if (abs(average - mid) / mid > MAX_SLIPPAGE) return "большое проскальзывание"
        return null
    }

    /** Свежая цена → taker fill → SL 1,2 ATR / TP 1,8 ATR → риск и лимит 2× equity. */
    fun prepareEntry(s: Signal, currentPrice: Double, equity: Double, rules: Rules,
                     marginUsdt: Double = 0.0): EntryDecision {
        if (!currentPrice.isFinite() || currentPrice <= 0.0 || equity <= 0.0 || s.atrAbs <= 0.0)
            return EntryDecision(reason = "некорректные цена/equity/ATR")
        val entry = SimFillModel.takerFill(s.longSide, currentPrice).price
        val dir = if (s.longSide) 1.0 else -1.0
        val slDistance = SL_ATR * s.atrAbs
        val tpDistance = TP_ATR * s.atrAbs
        if (tpDistance / entry < MIN_TP_PCT) return EntryDecision(reason = "TP меньше комиссий с запасом 0,30%")
        var sl = entry - dir * slDistance
        var tp = entry + dir * tpDistance
        sl = if (s.longSide) floorToStep(sl, rules.tickSize) else ceilToStep(sl, rules.tickSize)
        tp = if (s.longSide) floorToStep(tp, rules.tickSize) else ceilToStep(tp, rules.tickSize)
        val riskAbs = (entry - sl) * dir
        if (riskAbs <= 0.0) return EntryDecision(reason = "стоп на неправильной стороне fill")
        val slExit = SimFillModel.takerFill(!s.longSide, sl).price
        val fee = TAKER_FEE_PCT / 100.0
        val netRiskPerUnit = (entry - slExit) * dir + fee * (entry + slExit)
        if (netRiskPerUnit <= 0.0) return EntryDecision(reason = "отрицательный чистый риск")
        val riskBudget = equity * RISK_PER_TRADE
        val marginNotionalCap = if (marginUsdt > 0.0) marginUsdt * LEVERAGE else Double.POSITIVE_INFINITY
        val notionalCap = min(equity * MAX_NOTIONAL_X, marginNotionalCap)
        var qty = min(riskBudget / netRiskPerUnit, notionalCap / entry)
        qty = min(floorToStep(qty, rules.qtyStep), rules.maxMktQty)
        if (!qty.isFinite() || qty < rules.minQty || qty <= 0.0 || qty * entry < rules.minNotional)
            return EntryDecision(reason = "qty ниже minQty/minNotional")
        return EntryDecision(EntryPlan(entry, sl, tp, qty, riskAbs / entry * 100.0,
            riskAbs, qty * netRiskPerUnit))
    }

    fun btcShock(closed: List<Candle>): Boolean =
        closed.size >= 6 && closed.last().close > 0.0 && closed[closed.lastIndex - 5].close > 0.0 &&
            abs(closed.last().close / closed[closed.lastIndex - 5].close - 1.0) > BTC_SHOCK_5M

    fun discoveryEnabled(positionCount: Int, maxOpen: Int = MAX_POSITIONS): Boolean =
        positionCount < maxOpen.coerceIn(1, MAX_POSITIONS)
    fun timeStopDue(bornMs: Long, now: Long): Boolean = now - bornMs >= HOLD_MAX_MS
    fun fundingDelta(longSide: Boolean, qty: Double, markPrice: Double, rate: Double): Double =
        (if (longSide) -rate else rate) * qty * markPrice

    fun excursion(entry: Double, riskAbs: Double, longSide: Boolean, price: Double,
                  oldMfe: Double, oldMae: Double, oldProgressMs: Long, now: Long): Excursion {
        val dir = if (longSide) 1.0 else -1.0
        val r = if (riskAbs > 0.0) (price - entry) * dir / riskAbs else 0.0
        val mfe = max(oldMfe, r)
        val mae = min(oldMae, r)
        return Excursion(mfe, mae, if (mfe > oldMfe + 0.01) now else oldProgressMs)
    }

    fun legNet(longSide: Boolean, entry: Double, exit: Double, qty: Double,
               entryFeePct: Double = TAKER_FEE_PCT, exitFeePct: Double = TAKER_FEE_PCT): Double {
        val dir = if (longSide) 1.0 else -1.0
        return (exit - entry) * dir * qty - qty * entry * entryFeePct / 100.0 -
            qty * exit * exitFeePct / 100.0
    }

    fun floorToStep(v: Double, step: Double): Double =
        if (step > 0.0 && v.isFinite()) floor(v / step + 1e-9) * step else v
    fun ceilToStep(v: Double, step: Double): Double =
        if (step > 0.0 && v.isFinite()) -floorToStep(-v, step) else v
}
