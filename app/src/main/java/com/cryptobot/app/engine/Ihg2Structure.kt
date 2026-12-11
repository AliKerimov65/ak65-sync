package com.cryptobot.app.engine

import com.cryptobot.app.data.Candle

/** R313 «СТРУКТУРА ВМЕСТО ADX»: свинг точка структуры рынка. */
data class Ihg2Swing(val price: Double, val ms: Long, val isHigh: Boolean)

/** R313: структурное состояние рынка — авторитет направления вместо ADX.
 *  dir: +1 структура вверх (HH/HL), −1 вниз (LH/LL), 0 смешанная/переход.
 *  conf: 0..3 — согласованность последних свингов (водитель гистерезиса режима).
 *  Свип+возврат: фитиль под свинг-лоу и закрытие обратно выше уровня —
 *  торгуемый сигнал разворота (сам кончик фитиля принципиально не ловится,
 *  ловится ВОЗВРАТ). */
data class Ihg2StructState(
    val dir: Int = 0,
    val conf: Int = 0,
    val lastSwingHigh: Double = 0.0,
    val lastSwingLow: Double = 0.0,
    val chochUp: Boolean = false,
    val chochDown: Boolean = false,
    val sweepDownReclaim: Boolean = false,   // снос лоу + возврат → ЛОНГ-окно
    val sweepUpReclaim: Boolean = false,     // снос хая + возврат → ШОРТ-окно
    val sweptLevel: Double = 0.0,
    val sweepMs: Long = 0L,
    val reclaimPrice: Double = 0.0,
    val volSpike: Boolean = false,
    val vwapDev: Double = 0.0,               // отклонение цены от сессионного VWAP, в σ
)

object Ihg2Structure {

    const val SWING_K = 2               // фрактал: строго выше/ниже 2 соседей с каждой стороны
    const val SWEEP_BPS = 0.0005        // пробитие уровня минимум на 0.05%
    const val RECLAIM_MAX_AGE_BARS = 6  // возврат свеж, если случился в последних 6 барах
    const val VOL_SPIKE_MULT = 2.0      // всплеск объёма на свип-баре ×2 к медиане 20

    fun analyze(cs: List<Candle>, price: Double): Ihg2StructState {
        if (cs.size < 12 || price <= 0) return Ihg2StructState()
        val highs = mutableListOf<Ihg2Swing>()
        val lows = mutableListOf<Ihg2Swing>()
        for (i in SWING_K until cs.size - SWING_K) {
            val c = cs[i]
            var isH = true; var isL = true
            for (j in 1..SWING_K) {
                if (cs[i - j].high >= c.high || cs[i + j].high >= c.high) isH = false
                if (cs[i - j].low <= c.low || cs[i + j].low <= c.low) isL = false
            }
            if (isH) highs += Ihg2Swing(c.high, c.startTime, true)
            if (isL) lows += Ihg2Swing(c.low, c.startTime, false)
        }
        if (highs.isEmpty() || lows.isEmpty()) return Ihg2StructState(vwapDev = vwapDev(cs, price))

        // направление и согласованность по последним переходам свингов
        var rawDir = 0
        if (highs.size >= 2 && lows.size >= 2) {
            val hUp = highs.last().price > highs[highs.size - 2].price
            val lUp = lows.last().price > lows[lows.size - 2].price
            val hDn = highs.last().price < highs[highs.size - 2].price
            val lDn = lows.last().price < lows[lows.size - 2].price
            rawDir = if (hUp && lUp) 1 else if (hDn && lDn) -1 else 0
        }
        var conf = 0
        if (rawDir != 0) {
            // последние 3 перехода свингов: IntRange.takeLast нет — прямой диапазон
            val fromH = maxOf(1, highs.size - 3)
            val fromL = maxOf(1, lows.size - 3)
            val transH = (fromH until highs.size)
                .count { (highs[it].price > highs[it - 1].price) == (rawDir > 0) }
            val transL = (fromL until lows.size)
                .count { (lows[it].price > lows[it - 1].price) == (rawDir > 0) }
            conf = minOf(transH, transL)
        }
        val lastSH = highs.last().price
        val lastSL = lows.last().price

        // R340: CHoCH — уведомление, не самостоятельный вход и не разворот режима.
        // Пробой принимается только по ЗАКРЫТИЮ с ATR-допуском. Направление
        // меняется лишь после последующего ретеста и удержания уровня; даже тогда
        // CHoCH добавляет не более conf=1 — торговый триггер рассчитывает EntryCore.
        val atrAbs = Ihg2EntryCore.atr(cs) ?: (cs.last().close * SWEEP_BPS)
        val tol = maxOf(cs.last().close * SWEEP_BPS, atrAbs * 0.10)
        // Фиксируем ПЕРВЫЙ закрытый пробой после соответствующего свинга.
        // LastOrNull ошибочно переносил якорь на сам ретест и делал подтверждение
        // невозможным: для confirmed* после break обязан остаться следующий бар.
        val breakUp = cs.indices.firstOrNull {
            cs[it].startTime > highs.last().ms && cs[it].close > lastSH + tol
        }
        val breakDown = cs.indices.firstOrNull {
            cs[it].startTime > lows.last().ms && cs[it].close < lastSL - tol
        }
        val chochUp = rawDir != 1 && breakUp != null && cs.size - 1 - breakUp <= RECLAIM_MAX_AGE_BARS
        val chochDown = rawDir != -1 && breakDown != null && cs.size - 1 - breakDown <= RECLAIM_MAX_AGE_BARS
        val confirmedUp = chochUp && breakUp != null && breakUp < cs.size - 1 &&
            (breakUp + 1 until cs.size).any { cs[it].low <= lastSH + tol && cs[it].close > lastSH }
        val confirmedDown = chochDown && breakDown != null && breakDown < cs.size - 1 &&
            (breakDown + 1 until cs.size).any { cs[it].high >= lastSL - tol && cs[it].close < lastSL }
        val dir = if (confirmedUp) 1 else if (confirmedDown) -1 else rawDir
        if (confirmedUp || confirmedDown) conf = maxOf(conf, 1)

        // свип + возврат: фитиль за свинг, закрытие обратно; свежесть по барам
        var sweepDown = false; var sweepUp = false
        var sweptLevel = 0.0; var sweepMs = 0L; var reclaimPrice = 0.0; var spike = false
        run {
            val L = lastSL; val swingMs = lows.last().ms
            val sweepIdx = cs.indices.firstOrNull { i ->
                cs[i].startTime > swingMs && cs[i].low < L - tol
            }
            if (sweepIdx != null) {
                val recIdx = (sweepIdx..cs.size - 1).firstOrNull { cs[it].close > L }
                val broken = (sweepIdx until cs.size - 1).any { cs[it].close < L - tol }
                if (recIdx != null && !broken && cs.size - 1 - recIdx <= RECLAIM_MAX_AGE_BARS) {
                    sweepDown = true; sweptLevel = L
                    sweepMs = cs[sweepIdx].startTime; reclaimPrice = cs[recIdx].close
                    spike = volSpike(cs, sweepIdx)
                }
            }
        }
        run {
            val H = lastSH; val swingMs = highs.last().ms
            val sweepIdx = cs.indices.firstOrNull { i ->
                cs[i].startTime > swingMs && cs[i].high > H + tol
            }
            if (sweepIdx != null) {
                val recIdx = (sweepIdx..cs.size - 1).firstOrNull { cs[it].close < H }
                val broken = (sweepIdx until cs.size - 1).any { cs[it].close > H + tol }
                if (recIdx != null && !broken && cs.size - 1 - recIdx <= RECLAIM_MAX_AGE_BARS) {
                    sweepUp = true; sweptLevel = H
                    sweepMs = cs[sweepIdx].startTime; reclaimPrice = cs[recIdx].close
                    spike = volSpike(cs, sweepIdx)
                }
            }
        }
        return Ihg2StructState(
            dir = dir, conf = conf, lastSwingHigh = lastSH, lastSwingLow = lastSL,
            chochUp = chochUp, chochDown = chochDown,
            sweepDownReclaim = sweepDown, sweepUpReclaim = sweepUp,
            sweptLevel = sweptLevel, sweepMs = sweepMs, reclaimPrice = reclaimPrice,
            volSpike = spike, vwapDev = vwapDev(cs, price),
        )
    }

    private fun volSpike(cs: List<Candle>, idx: Int): Boolean {
        val from = maxOf(0, idx - 20)
        if (idx - from < 5) return false
        val med = cs.subList(from, idx).map { it.volume }.sorted().let { it[it.size / 2] }
        return med > 0 && cs[idx].volume >= med * VOL_SPIKE_MULT
    }

    /** Отклонение цены от сессионного VWAP (UTC-сутки) в единицах σ. */
    private fun vwapDev(cs: List<Candle>, price: Double): Double {
        if (cs.isEmpty()) return 0.0
        val dayMs = 86_400_000L
        val dayKey = cs.last().startTime / dayMs
        val ses = cs.filter { it.startTime / dayMs == dayKey && it.volume > 0 }
        if (ses.size < 5) return 0.0
        val pv = ses.sumOf { (it.high + it.low + it.close) / 3.0 * it.volume }
        val vv = ses.sumOf { it.volume }
        if (vv <= 0) return 0.0
        val vwap = pv / vv
        if (vwap <= 0) return 0.0
        val devs = ses.map { (it.close - vwap) / vwap }
        val mean = devs.average()
        val sigma = kotlin.math.sqrt(devs.sumOf { (it - mean) * (it - mean) } / devs.size)
        if (sigma <= 0) return 0.0
        return (price - vwap) / vwap / sigma
    }
}
