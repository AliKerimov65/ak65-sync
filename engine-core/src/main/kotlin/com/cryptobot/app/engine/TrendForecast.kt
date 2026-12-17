package com.cryptobot.app.engine

import com.cryptobot.app.data.Candle
import com.cryptobot.app.indicators.Indicators
import kotlin.math.abs

/**
 * R284 «ЕДИНЫЙ КОНТУР»: прогноз тренда для ЗАЩИТЫ СТОПА (R135/R136).
 *
 * Извлечено из упразднённого TpMagnet: притягивание тейков к эмпирической
 * досягаемости (R95) удалено — оно противоречило измеренным фиксированным
 * профилям тейков (ДЕФ/БАЗА/АТАКА атласа R283) и динамически двигало цели
 * после входа. Остаётся единственная защитная функция: контроль тренд-флипа
 * ПРОТИВ позиции → подтяжка СТОПА (только туже, цели не трогаются).
 *
 * Чистый JVM-модуль (без Android/SDK).
 */
object TrendForecast {

    data class Forecast(
        val dir: Int,              // +1 восходящий · −1 нисходящий · 0 флэт/неопределённость
        val adx: Double,           // сила тренда (ADX 14)
        val strong: Boolean,       // ADX ≥ 20 — режим трендовый
        val labelRu: String,       // человекочитаемый ярлык для карточки ордера
    )

    /**
     * Прогноз тренда монеты: EMA-веер 20/50 по закрытиям + ADX(14).
     * Направление — положение быстрой EMA относительно медленной и цены
     * относительно быстрой; сила — ADX (как в TradingView: ≥20 — тренд).
     */
    fun of(bars: List<Candle>): Forecast {
        if (bars.size < 40) return Forecast(0, 0.0, false, "→ данных мало")
        val closes = bars.map { it.close }
        val emaFast = Indicators.emaSeries(closes, 20).last()
        val emaSlow = Indicators.emaSeries(closes, 50).last()
        val last = closes.last()
        val adx = Indicators.adx(bars, 14) ?: 0.0
        val strong = adx >= 20.0
        // веер сжат (< 0.1% цены между EMA) — направления нет, не выдумываем
        val sep = abs(emaFast - emaSlow) / last
        val dir = when {
            sep < 0.001 -> 0
            emaFast > emaSlow && last >= emaFast -> 1
            emaFast < emaSlow && last <= emaFast -> -1
            else -> 0
        }
        val dirTxt = when (dir) {
            1 -> "↑ восходящий"
            -1 -> "↓ нисходящий"
            else -> "→ флэт"
        }
        val strengthTxt = if (strong) "сильный" else "слабый"
        return Forecast(dir, adx, strong,
            "$dirTxt · ADX ${"%.0f".format(adx)} ($strengthTxt)")
    }
}
