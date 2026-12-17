package com.cryptobot.app.indicators

import com.cryptobot.app.data.Candle

/**
 * R92 («Оценка монеты» §6.2 / «Спасатель» §5.3): эмпирические вероятности —
 * честные частоты по истории САМОГО инструмента, без «мнений».
 *
 * Метод скользящего окна: для каждого стартового бара i смотрим вперёд до
 * [horizonBars] баров и фиксируем, что наступило раньше — касание цели
 * (+targetPct по направлению сделки) или стопа (−stopPct против). Если в
 * одном баре задеты обе границы (неизвестен внутрибарный порядок) — исход
 * засчитывается как СТОП (консервативно, против оптимизма оценки).
 *
 * Вероятность = доля стартов, где цель достигнута первой. Жёстко ограничена
 * [3%..97%]; при n<30 — флаг «мало данных, оценка грубая». Медианное время —
 * медиана баров до первого касания цели/стопа по соответствующим подвыборкам.
 */
object EmpiricalEval {

    const val MIN_OBSERVATIONS = 30
    const val PROB_FLOOR = 0.03
    const val PROB_CAP = 0.97

    data class Race(
        val probTarget: Double,      // доля окон «цель первая» [0.03..0.97]
        val n: Int,                  // число окон (наблюдений)
        val medianTargetBars: Double,// медиана баров до цели (0 — цель не достигалась)
        val medianStopBars: Double,  // медиана баров до стопа (0 — стоп не срабатывал)
        val rough: Boolean,          // n < MIN_OBSERVATIONS
        val rawProb: Double,         // доля до ограничения [floor..cap] (для журнала)
    )

    /**
     * Гонка «цель против стопа» по барам (старое → новое).
     * [targetPct], [stopPct] — доли (>0): 0.018 = 1.8%. [isLong] — цель вверху.
     * [filter] — необязательный отбор стартовых баров (условная выборка
     * «в похожем режиме»): true — старт участвует.
     */
    fun race(
        bars: List<Candle>,
        targetPct: Double,
        stopPct: Double,
        isLong: Boolean,
        horizonBars: Int,
        filter: ((Int) -> Boolean)? = null,
    ): Race {
        if (bars.size < 10 || targetPct <= 0 || stopPct <= 0 || horizonBars < 1)
            return Race(0.5, 0, 0.0, 0.0, rough = true, rawProb = 0.5)
        var targetFirst = 0
        var stopFirst = 0
        var none = 0
        val targetBars = ArrayList<Int>()
        val stopBars = ArrayList<Int>()
        val lastStart = bars.size - 2
        for (i in 0..lastStart) {
            if (filter != null && !filter(i)) continue
            val entry = bars[i].close
            if (entry <= 0) continue
            val tp = if (isLong) entry * (1.0 + targetPct) else entry * (1.0 - targetPct)
            val sl = if (isLong) entry * (1.0 - stopPct) else entry * (1.0 + stopPct)
            val end = minOf(i + horizonBars, bars.size - 1)
            var decided = false
            for (j in i + 1..end) {
                val b = bars[j]
                val hitTp = if (isLong) b.high >= tp else b.low <= tp
                val hitSl = if (isLong) b.low <= sl else b.high >= sl
                if (hitTp && hitSl) {           // обе границы в одном баре → стоп (консервативно)
                    stopFirst++; stopBars += j - i; decided = true; break
                }
                if (hitTp) { targetFirst++; targetBars += j - i; decided = true; break }
                if (hitSl) { stopFirst++; stopBars += j - i; decided = true; break }
            }
            if (!decided) none++
        }
        val n = targetFirst + stopFirst + none
        if (n == 0) return Race(0.5, 0, 0.0, 0.0, rough = true, rawProb = 0.5)
        // «Ничего не произошло» за горизонт — половинным весом против цели:
        // цель не достигнута, но и стоп не подтверждён (честная середина).
        val raw = (targetFirst + 0.5 * none) / n
        return Race(
            probTarget = raw.coerceIn(PROB_FLOOR, PROB_CAP),
            n = n,
            medianTargetBars = median(targetBars),
            medianStopBars = median(stopBars),
            rough = n < MIN_OBSERVATIONS,
            rawProb = raw,
        )
    }

    private fun median(v: List<Int>): Double {
        if (v.isEmpty()) return 0.0
        val s = v.sorted()
        val m = s.size / 2
        return if (s.size % 2 == 1) s[m].toDouble() else (s[m - 1] + s[m]) / 2.0
    }

    /**
     * Маска «похожего режима» для условной выборки: для каждого бара i —
     * знак тренда (close относительно EMA[emaPeriod]) и признак сильного
     * тренда (ADX ≥ [adxStrong]) на суффиксе истории до i включительно.
     * Условная выборка = старты с тем же знаком и тем же классом силы,
     * что у текущего (последнего) бара.
     */
    data class RegimeMask(
        val dirUp: BooleanArray,     // close > EMA — бычий контекст
        val strong: BooleanArray,    // ADX ≥ порога — трендовый режим
    ) {
        val currentUp: Boolean get() = dirUp.lastOrNull() ?: false
        val currentStrong: Boolean get() = strong.lastOrNull() ?: false

        /** Фильтр стартов «в похожем режиме» (тот же знак И тот же класс силы). */
        fun similarFilter(): (Int) -> Boolean {
            val up = currentUp; val st = currentStrong
            return { i -> i < dirUp.size && dirUp[i] == up && strong[i] == st }
        }
    }

    fun regimeMask(bars: List<Candle>, emaPeriod: Int = 50, adxStrong: Double = 20.0): RegimeMask {
        val n = bars.size
        val dirUp = BooleanArray(n)
        val strong = BooleanArray(n)
        if (n == 0) return RegimeMask(dirUp, strong)
        val closes = bars.map { it.close }
        val ema = Indicators.emaSeries(closes, emaPeriod)
        for (i in 0 until n) dirUp[i] = closes[i] >= ema[i]
        // ADX по суффиксу: точки с малым остатком истории — false (неопределённость)
        for (i in 30 until n) {
            if (i % 4 != 0 && i != n - 1) {  // прореживание ради скорости: каждый 4-й бар точно,
                strong[i] = strong[i - 1]     // между ними — ближайшее вычисленное значение
                continue
            }
            val sub = bars.subList(0, i + 1)
            strong[i] = (Indicators.adx(sub, 14) ?: 0.0) >= adxStrong
        }
        return RegimeMask(dirUp, strong)
    }

    /** Процент от значения с клампом — формат строки «NN%» для UI. */
    fun pctText(p: Double): String = "${(p * 100).toInt()}%"
}
