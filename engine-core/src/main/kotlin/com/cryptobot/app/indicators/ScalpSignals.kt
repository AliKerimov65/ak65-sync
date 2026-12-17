package com.cryptobot.app.indicators

import com.cryptobot.app.data.Candle

/**
 * Скальп-сигналы v3.0: сводный технический рейтинг по принципу TradingView
 * «Technicals» — голосование осцилляторов и трендовых индикаторов по
 * 1-минутным свечам даёт оценку −1..+1:
 *
 *   ≥ +0.5  STRONG_BUY   — вход ЛОНГ
 *   +0.1..+0.5  BUY      — лонг держим, новых входов нет
 *   −0.1..+0.1  NEUTRAL  — вне рынка
 *   −0.5..−0.1  SELL     — шорт держим
 *   ≤ −0.5  STRONG_SELL  — вход ШОРТ
 *
 * Голоса (каждый −1..+1, взвешенная сумма нормируется):
 *  1) EMA(9)/EMA(21) — положение и наклон быстрой EMA (тренд минутки);
 *  2) MACD(12,26,9) — знак и изменение гистограммы (импульс);
 *  3) RSI(14) — зона импульса 50±20 (плавный голос);
 *  4) Bollinger %B(20,2) — положение цены в канале (пробой = продолжение);
 *  5) Моментум 3 баров в единицах ATR(14) — сила текущего хода;
 *  6) Объём — множитель уверенности: всплеск объёма усиливает оценку.
 *
 * Живая цена подменяет close последней свечи — решение принимается на тике,
 * не дожидаясь закрытия минутного бара.
 */
object ScalpSignals {

    enum class Rating { STRONG_SELL, SELL, NEUTRAL, BUY, STRONG_BUY }

    data class Snapshot(
        val score: Double,              // −1..+1
        val rating: Rating,
        val atrPct: Double,             // ATR(14) в % от цены — масштаб стопа/цели
        val volRatio: Double,           // объём последнего бара / средний 20
        val votes: List<Pair<String, Double>>,  // расшифровка голосов для журнала
        val ts: Long = System.currentTimeMillis(),
    ) {
        val isLongSignal get() = score >= 0.5
        val isShortSignal get() = score <= -0.5
        val longExhausted get() = score <= -0.1    // импульс лонга иссяк → выход
        val shortExhausted get() = score >= 0.1
    }

    /**
     * Оценить рынок. [livePrice] > 0 подменяет close последней свечи —
     * рейтинг «живой», на текущем тике. null — данных мало (< 40 свечей).
     */
    fun evaluate(candles: List<Candle>, livePrice: Double = 0.0): Snapshot? {
        if (candles.size < 40) return null
        val cs = if (livePrice > 0) {
            val last = candles.last()
            candles.dropLast(1) + last.copy(
                close = livePrice,
                high = maxOf(last.high, livePrice),
                low = minOf(last.low, livePrice),
            )
        } else candles
        val closes = cs.map { it.close }
        val price = closes.last()
        if (price <= 0) return null

        val atr = Indicators.atr(cs, 14) ?: return null
        if (atr <= 0) return null
        val atrPct = atr / price * 100

        // 1) EMA(9) vs EMA(21) + наклон быстрой
        val emaFast = Indicators.emaSeries(closes, 9)
        val emaSlow = Indicators.emaSeries(closes, 21)
        val gap = (emaFast.last() - emaSlow.last()) / atr            // в единицах ATR
        val slope = (emaFast.last() - emaFast[emaFast.size - 3]) / atr
        val vEma = clamp(gap * 0.9 + slope * 0.6)

        // 2) MACD-гистограмма: знак + дельта
        val macd = Indicators.macd(closes)
        val vMacd = if (macd == null) 0.0 else {
            val prev = run {
                val f = Indicators.emaSeries(closes.dropLast(1), 12)
                val s = Indicators.emaSeries(closes.dropLast(1), 26)
                val line = f.zip(s) { a, b -> a - b }
                val sig = Indicators.emaSeries(line, 9)
                line.last() - sig.last()
            }
            clamp(macd.third / atr * 1.6 + (macd.third - prev) / atr * 1.2)
        }

        // 3) RSI(14): плавный голос зоны импульса
        val rsi = Indicators.rsi(closes, 14)
        val vRsi = if (rsi == null) 0.0 else clamp((rsi - 50.0) / 20.0)

        // 4) Bollinger %B: >0.5 бычья половина, пробой вверх (>1) — сильный бычий голос
        val bb = Indicators.bollinger(closes, 20, 2.0)
        val vBb = if (bb == null) 0.0 else {
            val width = bb.second - bb.third
            if (width <= 0) 0.0 else clamp(((price - bb.third) / width - 0.5) * 2.2)
        }

        // 5) Моментум 3 баров в ATR
        val past = closes[closes.size - 1 - 3]
        val vMom = clamp((price - past) / atr * 0.7)

        // 6) Объём: всплеск усиливает направление (множитель, не голос)
        val vols = cs.map { it.volume }
        val avgVol = vols.takeLast(21).dropLast(1).average()
        val volRatio = if (avgVol > 0) vols.last() / avgVol else 1.0
        val volBoost = 1.0 + (volRatio - 1.0).coerceIn(0.0, 1.5) * 0.25

        val raw = (vEma * 1.2 + vMacd * 1.1 + vRsi * 0.8 + vBb * 0.9 + vMom * 1.0) / 5.0
        val score = clamp(raw * volBoost)

        val rating = when {
            score >= 0.5 -> Rating.STRONG_BUY
            score >= 0.1 -> Rating.BUY
            score <= -0.5 -> Rating.STRONG_SELL
            score <= -0.1 -> Rating.SELL
            else -> Rating.NEUTRAL
        }
        return Snapshot(
            score = score, rating = rating, atrPct = atrPct, volRatio = volRatio,
            votes = listOf(
                "EMA9/21" to vEma, "MACD" to vMacd, "RSI" to vRsi,
                "BB%B" to vBb, "Моментум" to vMom,
            ),
        )
    }

    /** Короткая подпись рейтинга для журнала/UI. */
    fun label(r: Rating): String = when (r) {
        Rating.STRONG_BUY -> "STRONG BUY"
        Rating.BUY -> "BUY"
        Rating.NEUTRAL -> "NEUTRAL"
        Rating.SELL -> "SELL"
        Rating.STRONG_SELL -> "STRONG SELL"
    }

    /** Текстовая расшифровка голосов: «EMA +0.4, MACD +0.7, RSI +0.3…». */
    fun explain(s: Snapshot): String =
        s.votes.joinToString(", ") { (n, v) -> "$n ${if (v >= 0) "+" else ""}${"%.2f".format(v)}" } +
            ", объём ×${"%.1f".format(s.volRatio)}, ATR ${"%.2f".format(s.atrPct)}%"

    /** ATR(14) в % от цены по произвольному окну свечей (0 — данных мало). */
    fun atrPctOf(candles: List<Candle>): Double {
        val price = candles.lastOrNull()?.close ?: return 0.0
        if (price <= 0) return 0.0
        val atr = Indicators.atr(candles, 14) ?: return 0.0
        return atr / price * 100.0
    }

    /**
     * РЕЖИМНЫЙ ФИЛЬТР (аудит §5.2 — P0): вход разрешён только в «рабочем» режиме:
     *  — ADX(14) > 22 и РАСТУЩИЙ (тренд есть и усиливается);
     *  — CHOP(14) < 61.8 (не пила);
     *  — BBW не на минимуме 20 баров (нет сжатия → нет ложных пробоев);
     *  — объём последнего закрытого бара ≥ 1.3× SMA20 объёма;
     *  — спред ≤ 10% ATR (экономика сделки);
     *  — ATR ≥ 0.22% (зона «нет торговли»: движение не окупит комиссии).
     * Считать ТОЛЬКО по закрытым барам (анти-перерисовка, аудит §5.4).
     */
    data class Regime(
        val ok: Boolean,
        val adx: Double,
        val adxRising: Boolean,
        val chop: Double,
        val bbw: Double,
        val squeeze: Boolean,
        val volRatio: Double,
        val atrPct: Double,
        val spreadOk: Boolean,
        val veto: List<String>,        // причины отказа (для журнала/UI)
    )

    fun evaluateRegime(candles: List<Candle>, spreadPct: Double): Regime {
        val empty = Regime(false, 0.0, false, 50.0, 0.0, false, 0.0, 0.0, true,
            listOf("мало закрытых баров"))
        if (candles.size < 60) return empty
        val price = candles.last().close
        if (price <= 0) return empty

        val adxNow = Indicators.adx(candles) ?: 0.0
        val adxPrev = Indicators.adx(candles.dropLast(1)) ?: adxNow
        val adxRising = adxNow > adxPrev
        val chopV = Indicators.chop(candles) ?: 61.8
        val closes = candles.map { it.close }
        val bbwV = Indicators.bbw(closes) ?: 0.0
        val squeeze = Indicators.bbwAtMinimum(closes)
        val atrAbs = Indicators.atr(candles, 14) ?: 0.0
        val atrPct = atrAbs / price * 100.0
        val vols = candles.map { it.volume }
        val avgVol = vols.takeLast(21).dropLast(1).average()
        val volRatio = if (avgVol > 0) vols.last() / avgVol else 0.0
        // Спред неизвестен (0) — не блокируем; иначе спред ≤ 10% ATR
        val spreadOk = spreadPct <= 0.0 || atrPct <= 0.0 || spreadPct <= atrPct * 0.10

        val veto = mutableListOf<String>()
        if (adxNow <= 22.0) veto += "ADX ${"%.0f".format(adxNow)} ≤ 22"
        if (!adxRising) veto += "ADX падает"
        if (chopV >= 61.8) veto += "CHOP ${"%.0f".format(chopV)} ≥ 61.8 (пила)"
        if (squeeze) veto += "сжатие BB"
        if (volRatio < 1.3) veto += "объём ×${"%.1f".format(volRatio)} < 1.3"
        if (atrPct < 0.22) veto += "ATR ${"%.2f".format(atrPct)}% < 0.22%"
        if (!spreadOk) veto += "спред ${"%.3f".format(spreadPct)}% > 10% ATR"
        return Regime(veto.isEmpty(), adxNow, adxRising, chopV, bbwV, squeeze,
            volRatio, atrPct, spreadOk, veto)
    }

    private fun clamp(v: Double): Double = v.coerceIn(-1.0, 1.0)
}
