package com.cryptobot.app.scanner

import com.cryptobot.app.data.Candle
import com.cryptobot.app.indicators.Indicators
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * R86 (v4.77.0): Блок 3 «Разворотный скальпер» — ядро по ТЗ «Блок 3 Разворотный Скальпер».
 *
 * Чистый JVM-объект (без Android-зависимостей) — юнит-тестируемый.
 * Идея: после затухающего импульса ищем смену характера движения (CHoCH) с
 * подтверждающим смещением (displacement) в не-пере trending режиме (Hurst/CHOP).
 *
 * Воронка (ТЗ §2):
 *  [1] ADX(14) имел пик >= B3_ADX_PEAK_MIN за последние 30 баров ТФ;
 *  [2] затухание: ADX упал на B3_ADX_DECAY_PCT% от пика ИЛИ RSI-дивергенция
 *      ИЛИ два «сухих» пивота (амплитуда < 0,6 x медианы);
 *  [3] CHoCH: ЗАКРЫТИЕ бара за последним HL/LH (фитиль игнорируется);
 *  [4] displacement: тело >= B3_DISPLACEMENT_ATR x ATR(ТФ) и объём >= B3_VOL_SPIKE x SMA20;
 *  [5] фильтр режима: Hurst(120, log-доходности) < B3_HURST_MAX и CHOP < B3_CHOP_MAX.
 */
object ReversalCore {

    // ---- Константы ТЗ (дублируются в TwoBlockEngine как B3_* — здесь для автономности ядра)
    const val ADX_PEAK_MIN = 25.0
    const val ADX_DECAY_PCT = 15.0
    const val ADX_LOOKBACK = 30
    const val DISPLACEMENT_ATR = 0.8
    const val VOL_SPIKE = 1.5
    const val HURST_MAX = 0.55
    const val CHOP_MAX = 61.8
    const val DRY_PIVOT_FRAC = 0.6
    const val RSI_BULL_MAX = 40.0
    const val RSI_BEAR_MIN = 60.0

    data class Swing(
        val isHigh: Boolean,
        val price: Double,
        val barIndex: Int,
        val timeMs: Long,
    )

    data class ReversalEvent(
        val longSide: Boolean,
        val chochBarIndex: Int,
        val brokenSwing: Swing,
        val extremum: Double,
        val hasRsiDivergence: Boolean,
        val displacementAtr: Double,   // тело CHoCH-бара в единицах ATR(ТФ)
        val volRatio: Double,          // объём CHoCH-бара / SMA20 объёма
        val adxPeak: Double,
        val adxNow: Double,
        val expectedHoldBars: Double,  // медиана длительности ног (бары ТФ)
        val expectedRangeAtr: Double,  // медиана амплитуды ног (в ATR ТФ)
    )

    /** Строгие пивоты: high/low бара выше/ниже всех lr соседей с каждой стороны. */
    fun swings(c: List<Candle>, lr: Int = 3): List<Swing> {
        val out = mutableListOf<Swing>()
        if (c.size < 2 * lr + 1) return out
        for (i in lr until c.size - lr) {
            var isH = true; var isL = true
            for (j in i - lr..i + lr) {
                if (j == i) continue
                if (c[j].high >= c[i].high) isH = false
                if (c[j].low <= c[i].low) isL = false
            }
            if (isH) out += Swing(true, c[i].high, i, c[i].startTime)
            if (isL) out += Swing(false, c[i].low, i, c[i].startTime)
        }
        return out.sortedBy { it.barIndex }
    }

    /**
     * RSI(14)-дивергенция между двумя последними однотипными пивотами:
     * лонг — цена даёт более низкий лоу, RSI — более высокий (и RSI последнего < 40);
     * шорт — цена даёт более высокий хай, RSI — более низкий (и RSI последнего > 60).
     * Расстояние между пивотами 5..30 баров.
     * R89 (В-1): [swAll] — заранее посчитанные пивоты (из detect), чтобы не
     * пересчитывать swings() на каждый вызов; null — считаем здесь (автономность).
     */
    fun rsiDivergence(c: List<Candle>, longSide: Boolean, swAll: List<Swing>? = null): Boolean {
        val sw = (swAll ?: swings(c, 3)).filter { it.isHigh != longSide }
        if (sw.size < 2) return false
        val last = sw.last(); val prev = sw[sw.size - 2]
        val gap = last.barIndex - prev.barIndex
        if (gap < 5 || gap > 30) return false
        val closes = c.map { it.close }
        val rsiLast = Indicators.rsi(closes.take(last.barIndex + 1)) ?: return false
        val rsiPrev = Indicators.rsi(closes.take(prev.barIndex + 1)) ?: return false
        return if (longSide) {
            last.price < prev.price && rsiLast > rsiPrev && rsiLast < RSI_BULL_MAX
        } else {
            last.price > prev.price && rsiLast < rsiPrev && rsiLast > RSI_BEAR_MIN
        }
    }

    /**
     * Детектор CHoCH-события (слои 1-5 воронки). maxAgeBars — максимальный возраст
     * CHoCH-бара относительно последнего закрытого бара. null — слои не пройдены.
     */
    fun detect(candlesTf: List<Candle>, atrTf: Double, maxAgeBars: Int = 12,
               legStatsOverride: Pair<Double, Double>? = null): ReversalEvent? {
        val n = candlesTf.size
        if (n < 60 || atrTf <= 0.0) return null

        // [1] ADX-пик за последние ADX_LOOKBACK баров (серии нет — скользящие окна)
        // R89 (В-1): вместо ~30 вызовов Indicators.adx() O(n) с аллокациями
        // subList на каждый префикс — один проход O(n) по префиксным суммам
        // +DM/−DM/TR; математика окна идентична Indicators.adx (ADX = среднее
        // последних 14 DX префикса).
        val adxPs = AdxPrefixSums(candlesTf)
        var adxPeak = 0.0
        val from = maxOf(IndicatorsAdxMinBars, n - ADX_LOOKBACK)
        for (k in from until n) {
            val a = adxPs.adxAt(k + 1) ?: continue
            if (a > adxPeak) adxPeak = a
        }
        val adxNow = adxPs.adxAt(n) ?: return null
        if (adxPeak < ADX_PEAK_MIN) return null

        // [2] затухание: падение ADX ИЛИ RSI-дивергенция ИЛИ два сухих пивота
        // R89 (В-1): пивоты считаются ОДИН раз и разделяются всеми проверками
        // (до фикса swings() считался трижды за detect).
        val sw = swings(candlesTf, 3)
        val adxDecayed = adxNow <= adxPeak * (1.0 - ADX_DECAY_PCT / 100.0)
        val divLong = rsiDivergence(candlesTf, true, sw)
        val divShort = rsiDivergence(candlesTf, false, sw)
        val dryPivots = dryPivotCount(candlesTf, sw, atrTf) >= 2
        if (!adxDecayed && !divLong && !divShort && !dryPivots) return null

        // [3] CHoCH закрытием за последним HL (лонг-разворот) или LH (шорт-разворот).
        // Проверяются последние 4 пивота стороны (от свежего к старым): после CHoCH
        // формируются пивоты НОВОЙ структуры (топ BOS и т.п.) — их пробой является
        // продолжением, а не сменой характера; из прошедших слои 4-5 событий
        // выбирается с САМЫМ РАННИМ CHoCH-баром (исходная смена характера; R2 — ТЗ §2.3).
        val lastIdx = n - 1
        val minChochIdx = lastIdx - maxAgeBars
        var best: ReversalEvent? = null

        // лонг: пивот-хаи, пробитые закрытием вверх
        val highs = sw.filter { it.isHigh }
        if (highs.size >= 2) {
            for (lh in highs.takeLast(4).asReversed()) {
                for (k in maxOf(lh.barIndex + 1, minChochIdx)..lastIdx) {
                    if (candlesTf[k].close > lh.price) {
                        val ev = buildEvent(candlesTf, k, true, lh, sw, atrTf, adxPeak, adxNow, divLong, legStatsOverride)
                        if (ev != null && (best == null || ev.chochBarIndex < best!!.chochBarIndex)) best = ev
                        break
                    }
                }
            }
        }
        // шорт: пивот-лои, пробитые закрытием вниз
        val lows = sw.filter { !it.isHigh }
        if (lows.size >= 2) {
            for (hl in lows.takeLast(4).asReversed()) {
                for (k in maxOf(hl.barIndex + 1, minChochIdx)..lastIdx) {
                    if (candlesTf[k].close < hl.price) {
                        val ev = buildEvent(candlesTf, k, false, hl, sw, atrTf, adxPeak, adxNow, divShort, legStatsOverride)
                        if (ev != null && (best == null || ev.chochBarIndex < best!!.chochBarIndex)) best = ev
                        break
                    }
                }
            }
        }
        return best
    }

    /** Слои 4-5 + сборка события. null — displacement/режим не пройдены. */
    private fun buildEvent(
        c: List<Candle>, chochIdx: Int, longSide: Boolean, broken: Swing,
        sw: List<Swing>, atrTf: Double, adxPeak: Double, adxNow: Double, hasDiv: Boolean,
        legStatsOverride: Pair<Double, Double>? = null,
    ): ReversalEvent? {
        val bar = c[chochIdx]
        // [4] displacement: тело >= 0,8 x ATR и объём >= 1,5 x SMA20
        val body = abs(bar.close - bar.open)
        if (body < DISPLACEMENT_ATR * atrTf) return null
        val vFrom = maxOf(0, chochIdx - 20)
        val volSma = c.subList(vFrom, chochIdx).map { it.volume }.average()
        val volRatio = if (volSma > 0.0) bar.volume / volSma else 0.0
        if (volRatio < VOL_SPIKE) return null
        // [5] Hurst/CHOP — режим не должен быть пере-трендовым
        val h = hurst(c)
        if (h >= HURST_MAX) return null
        val chop = Indicators.chop(c) ?: return null
        if (chop >= CHOP_MAX) return null
        // экстремум: ближайший противоположный пивот до CHoCH-бара
        val ext = sw.filter { it.isHigh != longSide && it.barIndex < chochIdx }
            .maxByOrNull { it.barIndex }?.price ?: return null
        val (holdBars, rangeAtr) = legStatsOverride ?: legStats(c, atrTf)
        return ReversalEvent(
            longSide = longSide,
            chochBarIndex = chochIdx,
            brokenSwing = broken,
            extremum = ext,
            hasRsiDivergence = hasDiv,
            displacementAtr = body / atrTf,
            volRatio = volRatio,
            adxPeak = adxPeak,
            adxNow = adxNow,
            expectedHoldBars = holdBars,
            expectedRangeAtr = rangeAtr,
        )
    }

    /**
     * BOS-подтверждение (сетап R2): после CHoCH сформировался откатный пивот
     * в новом направлении и цена закрытием прошла за него.
     */
    fun confirmBos(c: List<Candle>, ev: ReversalEvent): Boolean {
        if (ev.chochBarIndex >= c.size - 3) return false
        val after = swings(c, 2).filter {
            it.barIndex > ev.chochBarIndex && it.isHigh == ev.longSide
        }
        val pivot = after.firstOrNull() ?: return false
        for (k in pivot.barIndex + 1 until c.size) {
            if (ev.longSide && c[k].close > pivot.price) return true
            if (!ev.longSide && c[k].close < pivot.price) return true
        }
        return false
    }

    /**
     * Статистика ног между пивотами (lr=3, до 300 последних баров):
     * ноги короче 0,5 x ATR отбрасываются; возвращает медиану длительности (бары)
     * и медиану амплитуды (в единицах ATR). (0,0; 0,0) — данных мало.
     */
    fun legStats(c: List<Candle>, atr: Double): Pair<Double, Double> {
        if (atr <= 0.0) return 0.0 to 0.0
        val win = if (c.size > 300) c.subList(c.size - 300, c.size) else c
        val sw = swings(win, 3)
        if (sw.size < 3) return 0.0 to 0.0
        val durs = mutableListOf<Double>()
        val amps = mutableListOf<Double>()
        for (i in 1 until sw.size) {
            val amp = abs(sw[i].price - sw[i - 1].price)
            if (amp < 0.5 * atr) continue
            durs += (sw[i].barIndex - sw[i - 1].barIndex).toDouble()
            amps += amp / atr
        }
        if (durs.isEmpty()) return 0.0 to 0.0
        return median(durs) to median(amps)
    }

    /**
     * Hurst-показатель по log-доходностям (окно win, метод R/S):
     * H = ln(R/S) / ln(n). < 0,5 — mean-reversion, > 0,5 — тренд-персистентность.
     */
    fun hurst(c: List<Candle>, win: Int = 120): Double {
        if (c.size < win + 1) return 0.5
        val closes = c.takeLast(win + 1).map { it.close }
        val rets = DoubleArray(win)
        for (i in 1 until closes.size) {
            val p0 = closes[i - 1]; val p1 = closes[i]
            if (p0 <= 0.0 || p1 <= 0.0) return 0.5
            rets[i - 1] = ln(p1 / p0)
        }
        val mean = rets.average()
        var cum = 0.0; var maxDev = Double.NEGATIVE_INFINITY; var minDev = Double.POSITIVE_INFINITY
        var sd = 0.0
        for (r in rets) {
            val d = r - mean
            sd += d * d
            cum += d
            if (cum > maxDev) maxDev = cum
            if (cum < minDev) minDev = cum
        }
        sd = sqrt(sd / win)
        if (sd <= 0.0) return 0.5
        val rs = (maxDev - minDev) / sd
        if (rs <= 1.0) return 0.5
        return ln(rs) / ln(win.toDouble())
    }

    /** Число «сухих» пивотов: амплитуда ноги к пивоту < 0,6 x медианы амплитуд. */
    private fun dryPivotCount(c: List<Candle>, sw: List<Swing>, atr: Double): Int {
        if (sw.size < 4 || atr <= 0.0) return 0
        val amps = mutableListOf<Double>()
        for (i in 1 until sw.size) amps += abs(sw[i].price - sw[i - 1].price) / atr
        val med = median(amps)
        if (med <= 0.0) return 0
        var dry = 0
        // проверяем два последних пивота
        for (i in maxOf(1, sw.size - 2) until sw.size) {
            if (amps[i - 1] < DRY_PIVOT_FRAC * med) dry++
        }
        return dry
    }

    private fun median(v: List<Double>): Double {
        if (v.isEmpty()) return 0.0
        val s = v.sorted()
        val m = s.size / 2
        return if (s.size % 2 == 1) s[m] else (s[m - 1] + s[m]) / 2.0
    }

    /**
     * R89 (В-1): префиксные суммы +DM/−DM/TR — все скользящие окна ADX(14)
     * слоя 1 за один проход O(n) без аллокаций subList. Математика строго
     * соответствует Indicators.adx: DX по trs-индексу i — окно из 14 значений
     * trs[i−13..i]; ADX префикса из candleCount свечей — среднее последних
     * 14 DX (trs-индексы candleCount−15 .. candleCount−2).
     */
    internal class AdxPrefixSums(c: List<Candle>, private val period: Int = 14) {
        private val srcSize = c.size
        private val p: DoubleArray
        private val m: DoubleArray
        private val t: DoubleArray

        init {
            val sz = maxOf(0, c.size - 1)          // trs-индексы 0..sz-1
            p = DoubleArray(sz + 1); m = DoubleArray(sz + 1); t = DoubleArray(sz + 1)
            for (i in 1 until c.size) {
                val up = c[i].high - c[i - 1].high
                val down = c[i - 1].low - c[i].low
                p[i] = p[i - 1] + (if (up > down && up > 0) up else 0.0)
                m[i] = m[i - 1] + (if (down > up && down > 0) down else 0.0)
                val pc = c[i - 1].close
                t[i] = t[i - 1] + maxOf(c[i].high - c[i].low,
                    maxOf(abs(c[i].high - pc), abs(c[i].low - pc)))
            }
        }

        /** ADX(14) для префикса из [candleCount] свечей; null — истории мало. */
        fun adxAt(candleCount: Int): Double? {
            if (candleCount < period * 2 || candleCount > srcSize) return null
            var s = 0.0
            for (i in (candleCount - period - 1) until (candleCount - 1)) {
                val tr = t[i + 1] - t[i - period + 1]
                if (tr == 0.0) continue                       // DX=0 (как в Indicators.adx)
                val pdi = 100.0 * (p[i + 1] - p[i - period + 1]) / tr
                val mdi = 100.0 * (m[i + 1] - m[i - period + 1]) / tr
                s += if (pdi + mdi == 0.0) 0.0 else 100.0 * abs(pdi - mdi) / (pdi + mdi)
            }
            return s / period
        }
    }

    /** Минимум баров для осмысленного ADX(14) в скользящем окне. */
    private const val IndicatorsAdxMinBars = 28
}
