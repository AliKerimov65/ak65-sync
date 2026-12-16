package com.cryptobot.app.capsule

import com.cryptobot.app.data.Candle
import com.cryptobot.app.scanner.SweepDetector
import com.cryptobot.app.scanner.SweepEvent
import com.cryptobot.app.scanner.SweepLevel
import kotlin.math.abs

/** Детерминированные правила B3 v2. Android, REST и WebSocket здесь отсутствуют. */
object B3Logic {
    const val ACCEPTANCE_MS = 60_000L
    const val MAX_SAME_SIDE = 3
    const val BASE_TF_MIN = 15

    // Б3-5 (решение Ali 16.12): закон издержек IHG-4 — пол риска от круговых
    // taker-издержек (зеркало Б2-4). Стоп расширяется до пола вместо отказа
    // от сетапа с прижатым к экстремуму стопом (корневая причина нуля сделок).
    const val RISK_FLOOR_COST_MULT = 4.0
    const val RISK_FLOOR_PAD = 1.05

    // vc419 «Б3-6» (решение Ali 17.12): пороги quality gate откалиброваны по
    // распределению РЕАЛЬНЫХ событий, а не по учебному однобарному свипу.
    // Журнал 17.12 (306 пропусков): фитиль медиана ~0.2–0.3, объём медиана ~×1.1 —
    // учебный гейт (wick ≥ 0.50 ∧ vol ≥ 1.5) пропускал 0 событий, контур стрелял
    // в молоко. Константы SweepCore не трогаем: детектор/Б1/Б4 по своим правилам.
    const val QUALITY_WICK_MIN = 0.30
    const val QUALITY_VOL_MIN = 1.2

    // vc419: окно жизни кандидата — retest 1H-структуры физически не умещается
    // в рабочий ТФ (30 мин → массовый EXIT «retest/acceptance не завершён»).
    const val CANDIDATE_MIN_TTL_MS = 2L * 3_600_000L
    const val CANDIDATE_MAX_TTL_MS = 4L * 3_600_000L

    /** vc419: окно кандидата — не уже рабочего ТФ, не длиннее свежести свипа. */
    fun candidateTtlMs(tfMin: Int): Long =
        (tfMin.toLong() * 60_000L).coerceIn(CANDIDATE_MIN_TTL_MS, CANDIDATE_MAX_TTL_MS)

    /** vc419: свинг/широкие уровни с грубым стопом за коридором не заводятся. */
    fun roughStopWithinCorridor(levelPrice: Double, extremum: Double, maxStopPct: Double): Boolean {
        if (levelPrice <= 0.0 || extremum <= 0.0 || maxStopPct <= 0.0) return false
        return abs(levelPrice - extremum) / levelPrice * 100.0 <= maxStopPct
    }

    /** Риск в процентах от цены входа для стопа sl со стороной dir (+1 лонг). */
    fun riskPctOf(entry: Double, sl: Double, dir: Double): Double =
        if (entry <= 0.0 || sl <= 0.0) 0.0 else (entry - sl) * dir / entry * 100.0

    /**
     * Расширяет стоп до пола риска, если прижатый стоп даёт риск ниже пола.
     * Стоп всегда уходит ДАЛЬШЕ от входа (за экстремум свипа), сторона
     * сетапа не меняется. Детерминировано, чистая функция — тестируется в JVM.
     */
    fun widenStopToFloor(entry: Double, sl: Double, dir: Double, floorPct: Double): Double {
        if (entry <= 0.0 || sl <= 0.0 || floorPct <= 0.0) return sl
        if (riskPctOf(entry, sl, dir) >= floorPct) return sl
        return entry * (1.0 - dir * floorPct * RISK_FLOOR_PAD / 100.0)
    }

    enum class EventState { ARMED, PIERCING, RETURNED, ACCEPTED, ENTRY, MANAGE, EXIT }

    /** Позиции и активные события вместе резервируют слоты. */
    fun discoveryEnabled(positionCount: Int, candidateCount: Int, maxOpen: Int): Boolean =
        positionCount + candidateCount < maxOpen.coerceIn(1, 5)

    fun correctSide(longSide: Boolean, level: Double, price: Double): Boolean =
        level > 0.0 && price > 0.0 && if (longSide) price >= level else price <= level

    /** Один quality gate для confirmed1h и openPierce. */
    fun qualityAccepted(event: SweepEvent, funding: Double): Boolean =
        event.pierceExtremum > 0.0 &&
            event.depthPct >= SweepDetector.MIN_PIERCE_PCT * 100.0 &&
            event.volRatio >= QUALITY_VOL_MIN &&
            event.wickPct >= QUALITY_WICK_MIN &&
            kotlin.math.abs(funding) < SweepDetector.FUNDING_CTX_MAX

    fun directionalAllowed(longSide: Boolean, activeSides: List<Boolean>): Boolean =
        activeSides.count { it == longSide } < MAX_SAME_SIDE

    /** Funding начисляется на фактический остаток по mark price, не по цене входа. */
    fun fundingDelta(longSide: Boolean, qty: Double, markPrice: Double, rate: Double): Double =
        (if (longSide) -rate else rate) * qty * markPrice

    data class CandidateState(
        val state: EventState,
        val extremum: Double,
        val awaitingRetest: Boolean,
        val retestSeen: Boolean,
        val returnedMs: Long,
    )

    /**
     * REST-тик события. Исторический возврат с awaitingRetest=true не даёт вход:
     * нужен новый уход за уровень и возврат. Повторная потеря уровня после
     * обычного RETURNED отменяет событие. Только устойчивый reclaim → ACCEPTED.
     */
    fun candidateTick(
        longSide: Boolean,
        level: Double,
        price: Double,
        awaitingRetest: Boolean,
        retestSeen: Boolean,
        returnedMs: Long,
        extremum: Double,
        nowMs: Long,
    ): CandidateState {
        if (awaitingRetest) {
            if (!correctSide(longSide, level, price)) {
                val ext = if (extremum <= 0.0) price else if (longSide)
                    minOf(extremum, price) else maxOf(extremum, price)
                return CandidateState(EventState.RETURNED, ext, true, true, 0L)
            }
            if (retestSeen) {
                return CandidateState(EventState.RETURNED, extremum, false, true, nowMs)
            }
            return CandidateState(EventState.RETURNED, extremum, true, false, 0L)
        }
        if (!correctSide(longSide, level, price)) {
            return CandidateState(EventState.EXIT, extremum, false, retestSeen, returnedMs)
        }
        val accepted = returnedMs > 0L && nowMs - returnedMs >= ACCEPTANCE_MS
        return CandidateState(if (accepted) EventState.ACCEPTED else EventState.RETURNED,
            extremum, false, retestSeen, returnedMs)
    }

    /** Ближайшие реальные пулы противоположной ликвидности; TP1 обязателен. */
    fun structuralTargets(
        entry: Double,
        stopPct: Double,
        longSide: Boolean,
        levels: List<SweepLevel>,
    ): Pair<Double, Double>? = B4Logic.structuralTargets(entry, stopPct, longSide, levels)

    fun netR(entry: Double, target: Double, stopPct: Double, longSide: Boolean,
             roundFeePct: Double): Double {
        if (entry <= 0.0 || stopPct <= 0.0) return Double.NEGATIVE_INFINITY
        val dir = if (longSide) 1.0 else -1.0
        val grossPct = (target - entry) * dir / entry * 100.0
        return (grossPct - roundFeePct) / stopPct
    }

    fun reclaimInvalid(longSide: Boolean, level: Double, closed5m: List<Candle>): Boolean =
        B4Logic.reclaimInvalid(longSide, level, closed5m)

    fun trailingStop(longSide: Boolean, currentStop: Double, closed5m: List<Candle>): Double =
        B4Logic.trailingStop(longSide, currentStop, closed5m)

    fun stagnationDue(lastProgressMs: Long, limitMs: Long, nowMs: Long): Boolean =
        B4Logic.stagnationDue(lastProgressMs, limitMs, nowMs)
}
