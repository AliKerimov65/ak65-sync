package com.cryptobot.app.rescue

import kotlin.math.sqrt

/**
 * R211-C (ТЗ PIM §3.1, волна 7.6.0): прогнозный слой позиционного интеллекта —
 * Monte-Carlo первого прохождения. GBM по 5-минутным шагам: дрейф из тренд-скора
 * (относительно позиции — как факторы Спасателя), σ из ATR(1ч). Горизонт 72ч.
 *
 * Чистая JVM (без Android-зависимостей). Калибровка — против EmpiricalEval.race
 * (менеджер: расход > 15 п.п. при n ≥ 30 → «раскалибровка», доверие снижено).
 * Только shadow-режим: исполнения нет (ветви WAIT/REDUCE — волны D/E по ТЗ PIM).
 */
object PositionForecast {

    const val PATHS = 5000               // траекторий на прогон (сходимость ±1 п.п.)
    const val STEPS_PER_HOUR = 12        // шаг 5 минут
    const val HORIZON_H = 72
    const val MAX_DRIFT_ATR_PER_H = 0.35 // тренд-скор ±1 → дрейф 0.35×ATR(1ч) в час

    enum class Clazz { RECOVERABLE, STALLED, CRITICAL }

    data class Input(
        val isLong: Boolean,
        val entryPrice: Double,
        val bePrice: Double,          // безубыток нетто (комиссии+фандинг) от Спасателя
        val markPrice: Double,
        val liqPrice: Double,         // 0 — ликвидации нет/вне диапазона (paper-синтетика R211-A или биржевая)
        val atr1hAbs: Double,
        val atrDayFrac: Double,       // 0 — нет данных (резерв ветви REDUCE)
        val trendScore: Double,       // [-1..+1] ОТНОСИТЕЛЬНО позиции (+ = ветер в спину)
        val fundingRate8h: Double,    // доля/8ч (резерв калибровки дрейфа)
        val stepPct: Double,          // шаг сетки (доля) — триггеры WAIT в карточке
        val leverage: Double,
        val grossUsdt: Double,
        val equityUsdt: Double,
    )

    data class Forecast(
        val pBe24: Double,            // P(безубыток ≤24ч)
        val pBe48: Double,
        val pBe72: Double,            // P(безубыток ≤72ч) — главная вероятность политики
        val eTimeToBeMin: Double,     // среднее время до безубытка среди достигших, мин
        val eMaxAdverseAtr: Double,   // средняя макс. экскурсия против позиции, ×ATR(1ч)
        val pLiqBefore72: Double,     // P(ликвидация раньше безубытка в горизонте 72ч)
        val clazz: Clazz,
    )

    fun forecast(inp: Input, paths: Int = PATHS, seed: Long = 1L): Forecast {
        if (inp.markPrice <= 0 || inp.bePrice <= 0 || inp.atr1hAbs <= 0 || paths <= 0)
            return Forecast(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, Clazz.CRITICAL)
        val dir = if (inp.isLong) 1.0 else -1.0
        val totalSteps = HORIZON_H * STEPS_PER_HOUR
        val steps24 = 24 * STEPS_PER_HOUR
        val steps48 = 48 * STEPS_PER_HOUR
        val sigmaStep = inp.atr1hAbs / sqrt(STEPS_PER_HOUR.toDouble())
        // тренд-скор относительно позиции: «+» тянет цену к безубытку
        // (лонг — вверх, шорт — вниз), потому домножаем на dir
        val muStep = dir * inp.trendScore.coerceIn(-1.0, 1.0) * MAX_DRIFT_ATR_PER_H *
            inp.atr1hAbs / STEPS_PER_HOUR
        val rnd = java.util.Random(seed)
        var hit24 = 0
        var hit48 = 0
        var hit72 = 0
        var liqFirst = 0
        var timeSumMin = 0.0
        var adverseSum = 0.0
        repeat(paths) {
            var p = inp.markPrice
            var beStep = -1
            var liqHit = false
            var maxAdv = 0.0
            var step = 0
            while (step < totalSteps && beStep < 0 && !liqHit) {
                p += muStep + sigmaStep * rnd.nextGaussian()
                step++
                if (dir * (p - inp.bePrice) >= 0) { beStep = step; break }   // безубыток пройден
                val adv = -dir * (p - inp.markPrice) / inp.atr1hAbs
                if (adv > maxAdv) maxAdv = adv
                if (inp.liqPrice > 0) {
                    val liqTouch = if (inp.isLong) p <= inp.liqPrice else p >= inp.liqPrice
                    if (liqTouch) { liqHit = true; break }
                }
            }
            if (beStep > 0) {
                hit72++
                if (beStep <= steps48) hit48++
                if (beStep <= steps24) hit24++
                timeSumMin += beStep * (60.0 / STEPS_PER_HOUR)
            } else if (liqHit) {
                liqFirst++   // ликвидация раньше безубытка (иначе путь «застрял» — ни BE, ни ликв.)
            }
            adverseSum += maxAdv
        }
        val pBe72 = hit72.toDouble() / paths
        val pLiq = liqFirst.toDouble() / paths
        return Forecast(
            pBe24 = hit24.toDouble() / paths,
            pBe48 = hit48.toDouble() / paths,
            pBe72 = pBe72,
            eTimeToBeMin = if (hit72 > 0) timeSumMin / hit72 else 0.0,
            eMaxAdverseAtr = adverseSum / paths,
            pLiqBefore72 = pLiq,
            clazz = when {
                pBe72 >= 0.45 -> Clazz.RECOVERABLE
                pBe72 < 0.25 || pLiq >= 0.15 -> Clazz.CRITICAL
                else -> Clazz.STALLED
            },
        )
    }
}
