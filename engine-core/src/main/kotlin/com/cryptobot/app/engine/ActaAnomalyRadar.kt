package com.cryptobot.app.engine

import com.cryptobot.app.data.Candle
import kotlin.math.abs

// ═══ R307 «СВЕЖЕСТЬ И АНОМАЛИИ»: РАДАР АНОМАЛИЙ (глаза против манипуляций) ═══
// Решения движка принимаются на закрытых 5m барах — между барами контур был
// слеп к пампам, дампам, выносам стопов и всплескам спреда. Радар смотрит
// хвост 1m баров и тик: робастные z-оценки (медиана/MAD, устойчивы к самим
// выбросам) по доходности, диапазону и объёму, плюс скачок цены, всплеск
// спреда и всплеск funding. Любой флаг = ВХОД ЗАПРЕЩЁН (VETO_ANOMALY).
// Сопровождение открытых позиций радар не трогает. Пустой хвост 1m — радар
// молчит (слепоту канала карает книга свежести, а не радар).

object ActaAnomalyRadar {

    const val WINDOW = 30               // хвост закрытых 1m баров для оценок
    const val Z_FLAG = 6.0              // порог робастного z (|x−med| / (1.4826·MAD))
    const val JUMP_ATR = 3.0            // скачок тика от последнего 1m закрытия, × медианный диапазон
    const val SPREAD_FLAG_PCT = 0.20    // спред хуже 0.20% — аномалия сама по себе
    const val FUNDING_FLAG = 0.002      // |funding| > 0.2%/8ч — аномалия
    const val MIN_BARS = 10             // меньше — оценок нет, радар молчит

    data class Verdict(
        val danger: Boolean,
        val flags: List<String>,
    ) {
        val text: String get() = flags.joinToString(" · ")
    }

    fun assess(
        candles1m: List<Candle>,
        spreadPct: Double,
        fundingRate: Double,
        price: Double,
        now: Long,
    ): Verdict {
        val flags = mutableListOf<String>()
        if (spreadPct > SPREAD_FLAG_PCT)
            flags += "спред " + "%.3f".format(spreadPct) + "% > " +
                "%.2f".format(SPREAD_FLAG_PCT) + "%"
        if (abs(fundingRate) > FUNDING_FLAG)
            flags += "funding " + "%.4f".format(fundingRate * 100) + "%/8ч — всплеск"

        // только закрытые 1m бары (формирующийся отбрасываем)
        val closed = candles1m.filter { it.startTime + 60_000L <= now }.takeLast(WINDOW + 1)
        if (closed.size >= MIN_BARS + 1) {
            val rets = mutableListOf<Double>()
            val ranges = mutableListOf<Double>()
            val vols = mutableListOf<Double>()
            for (i in 1 until closed.size) {
                val c = closed[i]; val p = closed[i - 1]
                if (p.close > 0 && c.close > 0) {
                    rets += c.close / p.close - 1.0
                    ranges += (c.high - c.low) / c.close
                    vols += c.volume
                }
            }
            if (rets.size >= MIN_BARS) {
                val zr = robustZ(rets.dropLast(1), rets.last())
                if (zr != null && abs(zr) > Z_FLAG)
                    flags += "скачок доходности 1m: |z|=" + "%.1f".format(abs(zr))
                val zg = robustZ(ranges.dropLast(1), ranges.last())
                if (zg != null && zg > Z_FLAG)
                    flags += "выносной диапазон 1m: z=" + "%.1f".format(zg)
                val zv = robustZ(vols.dropLast(1), vols.last())
                if (zv != null && zv > Z_FLAG)
                    flags += "всплеск объёма 1m: z=" + "%.1f".format(zv)
                // скачок тика от последнего закрытия (вынос стопов между барами)
                if (price > 0.0) {
                    val atr1 = median(ranges.dropLast(1))
                    val lastClose = closed.last().close
                    if (atr1 > 0.0 && lastClose > 0.0) {
                        val jump = abs(price - lastClose) / lastClose / atr1
                        if (jump > JUMP_ATR)
                            flags += "скачок цены " + "%.1f".format(jump) + "×ATR(1m) от закрытия"
                    }
                }
            }
        }
        return Verdict(flags.isNotEmpty(), flags)
    }

    /** Робастная z-оценка последнего значения относительно окна: (x−med)/(1.4826·MAD).
     *  null — окно вырождено (MAD≈0), оценки нет. */
    fun robustZ(window: List<Double>, x: Double): Double? {
        if (window.size < MIN_BARS) return null
        val med = median(window)
        val mad = median(window.map { abs(it - med) })
        if (mad <= 1e-12) return null
        return (x - med) / (1.4826 * mad)
    }

    fun median(v: List<Double>): Double {
        if (v.isEmpty()) return 0.0
        val s = v.sorted()
        val m = s.size / 2
        return if (s.size % 2 == 1) s[m] else (s[m - 1] + s[m]) / 2.0
    }
}
