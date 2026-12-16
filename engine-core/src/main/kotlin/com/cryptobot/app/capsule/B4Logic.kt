package com.cryptobot.app.capsule

import com.cryptobot.app.data.Candle
import com.cryptobot.app.scanner.SweepLevel
import kotlin.math.abs

/** Детерминированные правила B4 v2. Никаких Android/сетевых зависимостей. */
object B4Logic {
    const val ACCEPTANCE_MS = 60_000L
    const val MIN_TARGET_R = 0.97
    const val MAX_SAME_SIDE = 3
    // vc418 F1 «ЗАЩИТА ПРИБЫЛИ»: MFE ≥ 0.5R — стоп поднимается в БЕ+издержки
    const val MFE_BE_TRIGGER_R = 0.5
    private const val STRUCTURE_BUFFER = 0.0005

    fun discoveryEnabled(positionCount: Int, pendingCount: Int, maxOpen: Int): Boolean =
        positionCount + pendingCount < maxOpen.coerceIn(1, 5)

    /** Активные позиции/заявки не зависят от поисковой ротации. */
    fun keepListener(symbol: String, discovery: Set<String>, active: Set<String>): Boolean =
        symbol in active || symbol in discovery

    /** -1 — реклейм отменён, 0 — ждём acceptance, +1 — можно строить заявку. */
    fun acceptance(longSide: Boolean, level: Double, price: Double, returnedMs: Long, nowMs: Long): Int {
        val dir = if (longSide) 1.0 else -1.0
        if ((price - level) * dir < 0.0) return -1
        return if (nowMs - returnedMs >= ACCEPTANCE_MS) 1 else 0
    }

    /** Ближайший и следующий противоположные пулы; первый обязан дать минимум R. */
    fun structuralTargets(
        entry: Double,
        stopPct: Double,
        longSide: Boolean,
        levels: List<SweepLevel>,
    ): Pair<Double, Double>? {
        if (entry <= 0.0 || stopPct <= 0.0) return null
        val dir = if (longSide) 1.0 else -1.0
        val targets = levels.asSequence()
            .filter { it.isLow != longSide } // для лонга — хаёвые пулы, для шорта — лоёвые
            .map { it.price }
            .filter { (it - entry) * dir > 0.0 }
            .map { abs(it - entry) / entry * 100.0 }
            .sorted()
            .map { entry * (1.0 + dir * it / 100.0) }
            .distinct()
            .toList()
        val first = targets.firstOrNull() ?: return null
        val targetR = abs(first - entry) / entry * 100.0 / stopPct
        if (targetR < MIN_TARGET_R) return null
        return first to (targets.getOrNull(1) ?: 0.0)
    }

    fun directionalAllowed(longSide: Boolean, activeSides: List<Boolean>): Boolean =
        activeSides.count { it == longSide } < MAX_SAME_SIDE

    data class Excursion(val mfeR: Double, val maeR: Double, val lastProgressMs: Long)

    fun excursion(
        entry: Double,
        riskPct0: Double,
        longSide: Boolean,
        price: Double,
        mfeR: Double,
        maeR: Double,
        lastProgressMs: Long,
        nowMs: Long,
    ): Excursion {
        if (entry <= 0.0 || riskPct0 <= 0.0) return Excursion(mfeR, maeR, lastProgressMs)
        val dir = if (longSide) 1.0 else -1.0
        val r = (price - entry) * dir / entry * 100.0 / riskPct0
        val newMfe = maxOf(mfeR, r)
        return Excursion(
            newMfe,
            minOf(maeR, r),
            if (newMfe >= mfeR + 0.05) nowMs else lastProgressMs,
        )
    }

    fun stagnationDue(lastProgressMs: Long, limitMs: Long, nowMs: Long): Boolean =
        lastProgressMs > 0L && limitMs > 0L && nowMs - lastProgressMs >= limitMs

    /** Трейлинг только в сторону прибыли по последним закрытым 5m-барам. */
    fun trailingStop(longSide: Boolean, currentStop: Double, closed5m: List<Candle>): Double {
        if (closed5m.size < 4) return currentStop
        val tail = closed5m.takeLast(4)
        val candidate = if (longSide)
            tail.minOf { it.low } * (1.0 - STRUCTURE_BUFFER)
        else
            tail.maxOf { it.high } * (1.0 + STRUCTURE_BUFFER)
        return if (longSide) maxOf(currentStop, candidate) else minOf(currentStop, candidate)
    }

    /** Два закрытых бара обратно за пулом = реклейм не состоялся. */
    fun reclaimInvalid(longSide: Boolean, level: Double, closed5m: List<Candle>): Boolean {
        val tail = closed5m.takeLast(2)
        if (tail.size < 2) return false
        return if (longSide) tail.all { it.close < level } else tail.all { it.close > level }
    }

    /**
     * vc418 F1 «ЗАЩИТА ПРИБЫЛИ»: при MFE ≥ trigger стоп поднимается в БЕ+круговые
     * издержки (не дожидаясь структурного TP1). Возвращает новый стоп или текущий.
     */
    fun beProtectedStop(longSide: Boolean, entry: Double, sl: Double,
                        mfeR: Double, beRoundPct: Double): Double {
        if (entry <= 0.0 || sl <= 0.0 || mfeR < MFE_BE_TRIGGER_R) return sl
        val dir = if (longSide) 1.0 else -1.0
        val be = entry * (1.0 + dir * beRoundPct / 100.0)
        return if (longSide) maxOf(sl, be) else minOf(sl, be)
    }

    /** vc418 F3 «ЗОНТИК BTC/ETH»: эффективная сторона; null — fail-open, 0 — стоять. */
    fun umbrellaEffective(dir: Int?, umbrella: Int?): Int? = when {
        dir == null -> umbrella
        umbrella == null -> dir
        dir == 0 -> umbrella
        dir == umbrella -> dir
        else -> 0
    }

    /** vc418 F2 «АНТИДОГОН»: дневной лимит −1R на символ. */
    fun dayLimitExceeded(dayNet: Double, riskUsdt: Double): Boolean =
        riskUsdt > 0.0 && dayNet <= -riskUsdt
}
