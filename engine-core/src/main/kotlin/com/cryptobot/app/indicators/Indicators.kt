package com.cryptobot.app.indicators

import com.cryptobot.app.data.Candle
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sqrt

/** Технические индикаторы — чистые функции над массивами цен. */
object Indicators {

    fun emaSeries(values: List<Double>, period: Int): List<Double> {
        if (values.isEmpty()) return emptyList()
        val k = 2.0 / (period + 1)
        val out = ArrayList<Double>(values.size)
        var ema = values.first()
        out.add(ema)
        for (i in 1 until values.size) {
            ema = values[i] * k + ema * (1 - k)
            out.add(ema)
        }
        return out
    }

    fun ema(values: List<Double>, period: Int): Double? =
        if (values.size < period) null else emaSeries(values, period).last()

    /** RSI Уайлдера. */
    fun rsi(closes: List<Double>, period: Int = 14): Double? {
        if (closes.size < period + 1) return null
        var gain = 0.0
        var loss = 0.0
        for (i in 1..period) {
            val d = closes[i] - closes[i - 1]
            if (d >= 0) gain += d else loss -= d
        }
        var avgGain = gain / period
        var avgLoss = loss / period
        for (i in period + 1 until closes.size) {
            val d = closes[i] - closes[i - 1]
            avgGain = (avgGain * (period - 1) + maxOf(d, 0.0)) / period
            avgLoss = (avgLoss * (period - 1) + maxOf(-d, 0.0)) / period
        }
        if (avgLoss == 0.0) return 100.0
        val rs = avgGain / avgLoss
        return 100.0 - 100.0 / (1.0 + rs)
    }

    /**
     * R70 (ТЗ §5.5.1): разворотный паттерн последней ЗАКРЫТОЙ свечи —
     * подтверждение усреднения. [forLong]=true: бычий разворот у дна
     * (молот: нижняя тень ≥ 2× тела, закрытие в верхней половине диапазона;
     * или бычье поглощение); [forLong]=false: медвежий разворот у вершины
     * (падающая звезда — зеркально; или медвежье поглощение).
     * Свеча [candles].last() считается формирующейся и пропускается,
     * анализируется предпоследняя (закрытая).
     */
    fun reversalHint(candles: List<Candle>, forLong: Boolean): Boolean {
        if (candles.size < 3) return false
        val c = candles[candles.size - 2]       // последняя закрытая
        val p = candles[candles.size - 3]       // предыдущая закрытая
        val range = c.high - c.low
        if (range <= 0) return false
        val body = abs(c.close - c.open)
        val upperWick = c.high - maxOf(c.open, c.close)
        val lowerWick = minOf(c.open, c.close) - c.low
        val closePos = (c.close - c.low) / range   // 0 = закрытие на лое, 1 = на хае
        return if (forLong) {
            val hammer = lowerWick >= 2.0 * body && closePos >= 0.5
            val engulf = c.close > c.open && p.close < p.open &&
                c.close >= p.open && c.open <= p.close
            hammer || engulf
        } else {
            val shootingStar = upperWick >= 2.0 * body && closePos <= 0.5
            val engulf = c.close < c.open && p.close > p.open &&
                c.open >= p.close && c.close <= p.open
            shootingStar || engulf
        }
    }

    /** Average True Range. */
    fun atr(candles: List<Candle>, period: Int = 14): Double? {
        if (candles.size < period + 1) return null
        val trs = mutableListOf<Double>()
        for (i in 1 until candles.size) {
            val c = candles[i]
            val prevClose = candles[i - 1].close
            trs += maxOf(c.high - c.low, maxOf(abs(c.high - prevClose), abs(c.low - prevClose)))
        }
        return trs.takeLast(period).average()
    }

    /** MACD: (macdLine, signalLine, histogram). */
    fun macd(closes: List<Double>, fast: Int = 12, slow: Int = 26, signalP: Int = 9): Triple<Double, Double, Double>? {
        if (closes.size < slow + signalP) return null
        val fastE = emaSeries(closes, fast)
        val slowE = emaSeries(closes, slow)
        val macdLine = fastE.zip(slowE) { f, s -> f - s }
        val signal = emaSeries(macdLine, signalP)
        val m = macdLine.last()
        val s = signal.last()
        return Triple(m, s, m - s)
    }

    /**
     * StochRSI: серия RSI(rsiP) → windowed(stochP) rawK → SMA(smoothK) → K;
     * D = SMA3 последних K.
     * null — мало истории.
     */
    fun stochRsi(closes: List<Double>, rsiP: Int = 14, stochP: Int = 14, smoothK: Int = 3): Pair<Double, Double>? {
        if (closes.size < rsiP + stochP + smoothK + 2) return null
        // серия RSI
        val rsiSeries = mutableListOf<Double>()
        for (end in rsiP + 1..closes.size) {
            rsi(closes.subList(0, end), rsiP)?.let { rsiSeries += it }
        }
        if (rsiSeries.size < stochP + smoothK) return null
        val rawK = rsiSeries.windowed(stochP).map { w ->
            val lo = w.min(); val hi = w.max()
            if (hi - lo == 0.0) 50.0 else (w.last() - lo) / (hi - lo) * 100.0
        }
        if (rawK.size < smoothK + 2) return null
        val kSeries = rawK.windowed(smoothK).map { it.average() }
        val d = kSeries.takeLast(3).average()
        return Pair(kSeries.last(), d)
    }

    /** Полосы Боллинджера: (middle, upper, lower). */
    fun bollinger(closes: List<Double>, period: Int = 20, mult: Double = 2.0): Triple<Double, Double, Double>? {
        if (closes.size < period) return null
        val window = closes.takeLast(period)
        val mid = window.average()
        val sd = sqrt(window.map { (it - mid).pow(2) }.average())
        return Triple(mid, mid + mult * sd, mid - mult * sd)
    }

    /** Упрощённый ADX (сила тренда 0..100). */
    fun adx(candles: List<Candle>, period: Int = 14): Double? {
        if (candles.size < period * 2) return null
        val plusDM = mutableListOf<Double>()
        val minusDM = mutableListOf<Double>()
        val trs = mutableListOf<Double>()
        for (i in 1 until candles.size) {
            val up = candles[i].high - candles[i - 1].high
            val down = candles[i - 1].low - candles[i].low
            plusDM += if (up > down && up > 0) up else 0.0
            minusDM += if (down > up && down > 0) down else 0.0
            val c = candles[i]; val pc = candles[i - 1].close
            trs += maxOf(c.high - c.low, maxOf(abs(c.high - pc), abs(c.low - pc)))
        }
        val dxs = mutableListOf<Double>()
        for (i in period - 1 until trs.size) {
            val tr = trs.subList(i - period + 1, i + 1).sum()
            if (tr == 0.0) { dxs += 0.0; continue }
            val pdi = 100.0 * plusDM.subList(i - period + 1, i + 1).sum() / tr
            val mdi = 100.0 * minusDM.subList(i - period + 1, i + 1).sum() / tr
            dxs += if (pdi + mdi == 0.0) 0.0 else 100.0 * abs(pdi - mdi) / (pdi + mdi)
        }
        return if (dxs.isEmpty()) null else dxs.takeLast(period).average()
    }

    /**
     * ADX Уайлдера с направленными индексами: Triple(ADX, +DI, −DI).
     * Сглаживание Уайлдера по TR/+DM/−DM и DX. null — мало истории.
     */
    fun adxDi(candles: List<Candle>, period: Int = 14): Triple<Double, Double, Double>? {
        if (candles.size < period * 2 + 1) return null
        val n = candles.size - 1
        val tr = DoubleArray(n); val pdm = DoubleArray(n); val mdm = DoubleArray(n)
        for (i in 1 until candles.size) {
            val c = candles[i]; val p = candles[i - 1]
            val up = c.high - p.high
            val down = p.low - c.low
            pdm[i - 1] = if (up > down && up > 0) up else 0.0
            mdm[i - 1] = if (down > up && down > 0) down else 0.0
            tr[i - 1] = maxOf(c.high - c.low, maxOf(abs(c.high - p.close), abs(c.low - p.close)))
        }
        // Первые сглаженные суммы — по первым period значениям
        var smTr = tr.take(period).sum()
        var smP = pdm.take(period).sum()
        var smM = mdm.take(period).sum()
        val dxs = mutableListOf<Double>()
        var lastPdi = 0.0; var lastMdi = 0.0
        fun pushDx() {
            if (smTr == 0.0) { dxs += 0.0; return }
            val pdi = 100.0 * smP / smTr
            val mdi = 100.0 * smM / smTr
            lastPdi = pdi; lastMdi = mdi
            dxs += if (pdi + mdi == 0.0) 0.0 else 100.0 * abs(pdi - mdi) / (pdi + mdi)
        }
        pushDx()
        for (i in period until n) {
            smTr = smTr - smTr / period + tr[i]
            smP = smP - smP / period + pdm[i]
            smM = smM - smM / period + mdm[i]
            pushDx()
        }
        if (dxs.size < period) return null
        // ADX — сглаживание Уайлдера по DX
        var adx = dxs.take(period).average()
        for (i in period until dxs.size) adx = (adx * (period - 1) + dxs[i]) / period
        return Triple(adx, lastPdi, lastMdi)
    }

    /** Доходность за последние n баров (моментум). */
    fun momentum(closes: List<Double>, n: Int): Double? {
        if (closes.size < n + 1) return null
        val past = closes[closes.size - 1 - n]
        if (past == 0.0) return null
        return closes.last() / past - 1.0
    }

    /** Средневзвешенная волатильность (стд. отклонение доходностей). */
    fun volatility(closes: List<Double>, n: Int = 20): Double? {
        if (closes.size < n + 1) return null
        val rets = closes.takeLast(n + 1).zipWithNext { a, b -> if (a == 0.0) 0.0 else b / a - 1.0 }
        val mean = rets.average()
        return sqrt(rets.map { (it - mean).pow(2) }.average())
    }

    /** Z-score последнего значения относительно окна. */
    fun zScore(values: List<Double>, n: Int = 20): Double? {
        if (values.size < n) return null
        val window = values.takeLast(n)
        val mean = window.average()
        val sd = sqrt(window.map { (it - mean).pow(2) }.average())
        if (sd == 0.0) return 0.0
        return (values.last() - mean) / sd
    }

    /** Наклон EMA: (ema_now - ema_n_back) / ema_n_back. */
    fun emaSlope(closes: List<Double>, period: Int, back: Int = 5): Double? {
        if (closes.size < period + back) return null
        val series = emaSeries(closes, period)
        val past = series[series.size - 1 - back]
        if (past == 0.0) return null
        return series.last() / past - 1.0
    }

    /**
     * CHOP — индекс «пилы» (0..100): 100·log10(ΣTR(n) / (maxHigh(n)−minLow(n))) / log10(n).
     * > 61.8 — рынок в боковике (аудит §5.2: вето на вход), < 38.2 — тренд.
     */
    fun chop(candles: List<Candle>, period: Int = 14): Double? {
        if (candles.size < period + 1) return null
        val win = candles.takeLast(period + 1)
        var trSum = 0.0
        for (i in 1 until win.size) {
            val c = win[i]; val pc = win[i - 1].close
            trSum += maxOf(c.high - c.low, maxOf(abs(c.high - pc), abs(c.low - pc)))
        }
        val hh = win.maxOf { it.high }
        val ll = win.minOf { it.low }
        val range = hh - ll
        if (range <= 0 || trSum <= 0) return null
        val log10 = { x: Double -> ln(x) / ln(10.0) }
        return 100.0 * log10(trSum / range) / log10(period.toDouble())
    }

    /** BBW — ширина полос Боллинджера в % от средней: (upper−lower)/mid·100. */
    fun bbw(closes: List<Double>, period: Int = 20, mult: Double = 2.0): Double? {
        val bb = bollinger(closes, period, mult) ?: return null
        if (bb.first <= 0) return null
        return (bb.second - bb.third) / bb.first * 100.0
    }

    /**
     * Сжатие волатильности: текущий BBW на минимуме за [lookback] баров
     * (аудит §5.2: вход на сжатии = ложные пробои → вето).
     */
    fun bbwAtMinimum(closes: List<Double>, period: Int = 20, lookback: Int = 20): Boolean {
        if (closes.size < period + lookback) return false
        val cur = bbw(closes, period) ?: return false
        var mn = Double.MAX_VALUE
        for (back in 1..lookback) {
            val v = bbw(closes.dropLast(back), period) ?: continue
            if (v < mn) mn = v
        }
        return mn != Double.MAX_VALUE && cur <= mn * 1.02
    }
}
