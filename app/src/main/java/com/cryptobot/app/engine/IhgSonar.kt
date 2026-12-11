package com.cryptobot.app.engine

import com.cryptobot.app.data.Candle
import kotlin.math.abs

/**
 * R188: аналитический сонар единого конвейера IHG. Чистая логика без сети.
 *  1) ПУЛЬС ПОЗИЦИИ — скорость изменения плавающего PnL ноги (USDT/мин) на
 *     окнах 60с/5мин: открытая позиция сообщает направление рынка раньше
 *     лагающих индикаторов (приказ пользователя 19.09.2026);
 *  2) СОВЕТ ТРЕНДА — 5 голосов (ADX, EMA-лента 8/21/55, структура свингов,
 *     CVD-поток сделок, funding-контрариан), score −100..+100; решение при
 *     |score| ≥ 60, конфликт ADX↔структура = нейтраль;
 *  3) КАРТА КАПКАНОВ — пулы равных экстремумов, свипы (фитиль сквозь пул без
 *     закрытия за ним), FVG ≥ 0.15×ATR, дисплейсмент тела ≥ 1×ATR: входы НЕ
 *     на пуле, цели — на следующем пуле (SMC, проверенные источники R182).
 */
object IhgSonar {

    // ═══════════════════ 1. ПУЛЬС ПОЗИЦИИ ═══════════════════
    class PulseTracker(private val keepMs: Long = 30 * 60_000L) {
        private val hist = HashMap<String, ArrayDeque<Pair<Long, Double>>>()
        fun feed(key: String, floatNet: Double, nowMs: Long) {
            val d = hist.getOrPut(key) { ArrayDeque() }
            if (d.isNotEmpty() && nowMs - d.last().first < 4_000L) {
                d.removeLast(); d.addLast(nowMs to floatNet)   // дедупликация тика
            } else d.addLast(nowMs to floatNet)
            while (d.isNotEmpty() && nowMs - d.first().first > keepMs) d.removeFirst()
        }
        /** Скорость плавающего PnL, USDT/мин за окно; null — истории мало. */
        fun velPerMin(key: String, nowMs: Long, windowMs: Long): Double? {
            val d = hist[key] ?: return null
            if (d.size < 2) return null
            val ref = d.lastOrNull { nowMs - it.first >= windowMs } ?: d.first()
            val last = d.last()
            val dtMin = (last.first - ref.first) / 60_000.0
            if (dtMin < 0.2) return null
            return (last.second - ref.second) / dtMin
        }
        fun gc(active: Set<String>) { hist.keys.retainAll(active) }
    }

    // ═══════════════════ 2. СОВЕТ ТРЕНДА ═══════════════════
    const val COUNCIL_STRONG = 60
    data class Council(val score: Int, val dir: Int, val conflict: Boolean, val detail: String)

    fun ema(values: List<Double>, period: Int): Double {
        if (values.isEmpty()) return 0.0
        val k = 2.0 / (period + 1)
        var e = values.first()
        for (i in 1 until values.size) e = values[i] * k + e * (1 - k)
        return e
    }

    /**
     * 5 голосов. adxEff — действующий ADX движка; adxDir — его знак (−1/0/+1);
     * fast — закрытые свечи быстрого ТФ по возрастанию времени; funding8h —
     * ставка фандинга (доля за 8ч); cvdSlope — знаковый приток сделок
     * (USDT/мин, тейкер Buy − Sell); oiChgPct — изменение OI за 15 мин (%).
     */
    fun council(adxEff: Double, adxDir: Int, fast: List<Candle>,
                funding8h: Double, cvdSlope: Double, oiChgPct: Double): Council {
        var score = 0; val parts = mutableListOf<String>()
        // Голос 1: ADX (±25 сильный / ±10 умеренный)
        val adxVote = if (adxDir != 0 && adxEff > 25.0) 25 * adxDir
            else if (adxDir != 0 && adxEff > 20.0) 10 * adxDir else 0
        score += adxVote; if (adxVote != 0) parts += "ADX ${if (adxVote > 0) "+" else ""}$adxVote"
        // Голос 2: EMA-лента 8/21/55 (±20 полный стек / ±10 частичный)
        var emaVote = 0
        if (fast.size >= 56) {
            val closes = fast.map { it.close }
            val e8 = ema(closes, 8); val e21 = ema(closes, 21); val e55 = ema(closes, 55)
            val p = closes.last()
            emaVote = when {
                p > e8 && e8 > e21 && e21 > e55 -> 20
                p < e8 && e8 < e21 && e21 < e55 -> -20
                p > e21 && e21 > e55 -> 10
                p < e21 && e21 < e55 -> -10
                else -> 0
            }
        }
        score += emaVote; if (emaVote != 0) parts += "EMA ${if (emaVote > 0) "+" else ""}$emaVote"
        // Голос 3: структура свингов 1-бар (±25 HH+HL / LH+LL, ±10 частично)
        var stVote = 0
        if (fast.size >= 12) {
            val hi = ArrayList<Double>(); val lo = ArrayList<Double>()
            for (i in 1 until fast.size - 1) {
                val c = fast[i]
                if (c.high > fast[i - 1].high && c.high > fast[i + 1].high) hi += c.high
                if (c.low < fast[i - 1].low && c.low < fast[i + 1].low) lo += c.low
            }
            val hh = hi.size >= 2 && hi.last() > hi[hi.size - 2]
            val hl = lo.size >= 2 && lo.last() > lo[lo.size - 2]
            val lh = hi.size >= 2 && hi.last() < hi[hi.size - 2]
            val ll = lo.size >= 2 && lo.last() < lo[lo.size - 2]
            stVote = when {
                hh && hl -> 25; ll && lh -> -25
                hh || hl -> 10; ll || lh -> -10
                else -> 0
            }
        }
        score += stVote; if (stVote != 0) parts += "BOS ${if (stVote > 0) "+" else ""}$stVote"
        // Голос 4: CVD-поток (±15); дивергенция с ценой — контр-сигнал
        var cvdVote = 0
        if (cvdSlope != 0.0 && fast.size >= 5) {
            val priceUp = fast.last().close > fast[fast.size - 5].close
            val flowUp = cvdSlope > 0
            cvdVote = when {
                flowUp && priceUp -> 15
                !flowUp && !priceUp -> -15
                flowUp && !priceUp -> 15     // поглощение продаж — скрытая сила
                else -> -15                  // хаи без покупок — ралли выдохлось
            }
        }
        score += cvdVote; if (cvdVote != 0) parts += "CVD ${if (cvdVote > 0) "+" else ""}$cvdVote"
        // Голос 5: funding-контрариан (±15 при |f|≥0.05%, ±20 при |f|≥0.10%)
        val fVote = if (abs(funding8h) >= 0.001) (if (funding8h > 0) -20 else 20)
            else if (abs(funding8h) >= 0.0005) (if (funding8h > 0) -15 else 15) else 0
        score += fVote; if (fVote != 0) parts += "FUND ${if (fVote > 0) "+" else ""}$fVote"
        // OI-модификатор (не голос): OI скачет ≥3%/15мин — фиксируем в детали
        if (abs(oiChgPct) >= 3.0) parts += "OI⚠${"%+.1f".format(oiChgPct)}%"
        val conflict = abs(adxVote) >= 25 && abs(stVote) >= 25 && (adxVote > 0) != (stVote > 0)
        val clamped = score.coerceIn(-100, 100)
        val dir = when { clamped >= COUNCIL_STRONG -> 1; clamped <= -COUNCIL_STRONG -> -1; else -> 0 }
        return Council(clamped, dir, conflict, parts.joinToString(" · "))
    }
}
