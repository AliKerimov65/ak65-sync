package com.cryptobot.app.engine

import com.cryptobot.app.data.Candle
import kotlin.math.abs
import kotlin.math.sqrt

/** Серверный перенос направленного блока Advisor Pro. Работает только на закрытых барах. */
object AdvisorSignalEngine {
    data class Signal(
        val score: Int = 0,
        val adx: Double = 0.0,
        val bull: Int = 0,
        val bear: Int = 0,
        val overbought: Boolean = false,
        val oversold: Boolean = false,
        val ready: Boolean = false,
    ) {
        val direction: Ihg3Direction get() = when {
            ready && score >= 4 && adx >= 25.0 -> Ihg3Direction.LONG
            ready && score <= -4 && adx >= 25.0 -> Ihg3Direction.SHORT
            else -> Ihg3Direction.MIXED
        }
    }

    private fun sign(value: Double): Int = when {
        value > 0.0 -> 1
        value < 0.0 -> -1
        else -> 0
    }

    private fun ema(values: List<Double>, period: Int): List<Double> {
        if (values.isEmpty()) return emptyList()
        val k = 2.0 / (period + 1.0)
        val out = ArrayList<Double>(values.size)
        out += values.first()
        for (i in 1 until values.size) out += values[i] * k + out[i - 1] * (1.0 - k)
        return out
    }

    private fun rsi(closes: List<Double>, period: Int = 14): Double {
        if (closes.size < period + 1) return 50.0
        var gain = 0.0
        var loss = 0.0
        for (i in 1..period) {
            val d = closes[i] - closes[i - 1]
            if (d > 0) gain += d else loss -= d
        }
        var avgGain = gain / period
        var avgLoss = loss / period
        for (i in period + 1 until closes.size) {
            val d = closes[i] - closes[i - 1]
            avgGain = (avgGain * (period - 1) + maxOf(d, 0.0)) / period
            avgLoss = (avgLoss * (period - 1) + maxOf(-d, 0.0)) / period
        }
        if (avgLoss == 0.0) return 100.0
        return 100.0 - 100.0 / (1.0 + avgGain / avgLoss)
    }

    private fun macdHistogram(closes: List<Double>): Double {
        if (closes.size < 35) return 0.0
        val fast = ema(closes, 12)
        val slow = ema(closes, 26)
        val line = fast.zip(slow) { f, s -> f - s }
        val signal = ema(line, 9)
        return line.last() - signal.last()
    }

    private fun bollingerPct(closes: List<Double>, period: Int = 20, mult: Double = 2.0): Double {
        if (closes.size < period) return 50.0
        val window = closes.takeLast(period)
        val mid = window.average()
        val sd = sqrt(window.sumOf { (it - mid) * (it - mid) } / period)
        val upper = mid + mult * sd
        val lower = mid - mult * sd
        return if (upper == lower) 50.0 else (closes.last() - lower) / (upper - lower) * 100.0
    }

    /** Точное сглаживание Уайлдера из advisor.html, а не упрощённый Kotlin ADX. */
    private fun adx(candles: List<Candle>, period: Int = 14): Double {
        if (candles.size < period + 2) return 25.0
        val trs = ArrayList<Double>()
        val plusDm = ArrayList<Double>()
        val minusDm = ArrayList<Double>()
        for (i in 1 until candles.size) {
            val c = candles[i]
            val p = candles[i - 1]
            val up = c.high - p.high
            val down = p.low - c.low
            plusDm += if (up > down && up > 0) up else 0.0
            minusDm += if (down > up && down > 0) down else 0.0
            trs += maxOf(c.high - c.low, abs(c.high - p.close), abs(c.low - p.close))
        }
        var atr = trs.take(period).average()
        var plus = plusDm.take(period).average()
        var minus = minusDm.take(period).average()
        val dx = ArrayList<Double>()
        for (i in period until trs.size) {
            atr = (atr * (period - 1) + trs[i]) / period
            plus = (plus * (period - 1) + plusDm[i]) / period
            minus = (minus * (period - 1) + minusDm[i]) / period
            val pdi = 100.0 * plus / (if (atr == 0.0) 1.0 else atr)
            val mdi = 100.0 * minus / (if (atr == 0.0) 1.0 else atr)
            dx += 100.0 * abs(pdi - mdi) / (if (pdi + mdi == 0.0) 1.0 else pdi + mdi)
        }
        if (dx.size < period) return 25.0
        var result = dx.take(period).average()
        for (i in period until dx.size) result = (result * (period - 1) + dx[i]) / period
        return result
    }

    private fun stochRsi(closes: List<Double>, rsiPeriod: Int = 14, stochPeriod: Int = 14): Double {
        val series = ArrayList<Double>()
        for (i in rsiPeriod..closes.size) series += rsi(closes.subList(0, i), rsiPeriod)
        if (series.size < stochPeriod) return 50.0
        val recent = series.takeLast(stochPeriod)
        val lo = recent.min()
        val hi = recent.max()
        return if (hi == lo) 50.0 else 100.0 * (series.last() - lo) / (hi - lo)
    }

    private fun obvDelta(candles: List<Candle>, period: Int = 10): Double {
        var obv = 0.0
        val values = ArrayList<Double>()
        for (i in 1 until candles.size) {
            val c = candles[i]
            val p = candles[i - 1]
            obv += when {
                c.close > p.close -> c.volume
                c.close < p.close -> -c.volume
                else -> 0.0
            }
            values += obv
        }
        if (values.size < period) return 0.0
        return values.last() - values[values.size - period]
    }

    fun evaluate(closed1h: List<Candle>): Signal {
        if (closed1h.size < 60) return Signal()
        val closes = closed1h.map { it.close }
        val last = closes.last()
        val ema20 = ema(closes, 20).last()
        val ema50 = ema(closes, 50).last()
        val macd = macdHistogram(closes)
        val adx = adx(closed1h)
        val obv = obvDelta(closed1h)
        val emaDirection = sign(ema20 - ema50)
        var bull = 0
        var bear = 0
        fun vote(direction: Int, weight: Int = 1) {
            if (direction > 0) bull += weight else if (direction < 0) bear += weight
        }
        vote(sign(last - ema50), 2)
        vote(emaDirection)
        vote(sign(macd))
        if (adx > 25.0) vote(emaDirection)
        vote(sign(obv))
        val rsi = rsi(closes)
        val stoch = stochRsi(closes)
        val bb = bollingerPct(closes)
        return Signal(
            score = bull - bear,
            adx = adx,
            bull = bull,
            bear = bear,
            overbought = rsi > 70.0 || stoch > 80.0 || bb > 80.0,
            oversold = rsi < 30.0 || stoch < 20.0 || bb < 20.0,
            ready = true,
        )
    }
}
