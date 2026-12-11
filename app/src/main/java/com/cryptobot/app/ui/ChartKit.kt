package com.cryptobot.app.ui

import com.cryptobot.app.data.Candle

/**
 * R401 «ЗАЧИСТКА»: общие хелперы нативных свечных графиков.
 * Восстановлены после демонтажа PositionChart.kt (R401): файл-носитель
 * умер вместе со сканер-контуром, но четыре функции остались живыми —
 * их использует график карточки IHG (IhgGridChart). Выделены сюда.
 *
 * Чистая математика отрисовки: окно баров, Y-диапазон с запасом,
 * проекция цены в пиксели, шаг свечи. Никаких связей с движками.
 */

/** Последние [n] баров серии (окно графика). */
internal fun chartWindow(candles: List<Candle>, n: Int): List<Candle> =
    if (candles.size <= n) candles else candles.subList(candles.size - n, candles.size)

/**
 * Y-диапазон графика: min/max по low/high свечей плюс дополнительные
 * уровни [extra] (позиции, ордера, метки), с запасом 4% сверху и снизу,
 * чтобы фитили и метки не касались краёв. При пустом входе — (0, 0).
 */
internal fun chartRange(candles: List<Candle>, extra: List<Double>): Pair<Double, Double> {
    var lo = Double.MAX_VALUE
    var hi = -Double.MAX_VALUE
    candles.forEach { c ->
        if (c.low > 0 && c.low < lo) lo = c.low
        if (c.high > hi) hi = c.high
    }
    extra.forEach { p ->
        if (p > 0) {
            if (p < lo) lo = p
            if (p > hi) hi = p
        }
    }
    if (lo == Double.MAX_VALUE || hi <= 0) return 0.0 to 0.0
    if (hi <= lo) {
        val pad = if (hi > 0) hi * 0.001 else 1.0
        return (lo - pad) to (hi + pad)
    }
    val pad = (hi - lo) * 0.04
    return (lo - pad) to (hi + pad)
}

/** Проекция цены в Y-пиксель области графика высотой [heightPx] (верх = rMax). */
internal fun priceToY(price: Double, rMin: Double, rMax: Double, heightPx: Float): Float {
    if (rMax <= rMin || heightPx <= 0f) return heightPx / 2f
    val frac = ((price - rMin) / (rMax - rMin)).coerceIn(0.0, 1.0)
    return (heightPx * (1.0 - frac)).toFloat()
}

/** Горизонтальный шаг свечи при [count] баров на ширине [widthPx]. */
internal fun candleStep(count: Int, widthPx: Float): Float =
    if (count <= 0 || widthPx <= 0f) 0f else widthPx / count
