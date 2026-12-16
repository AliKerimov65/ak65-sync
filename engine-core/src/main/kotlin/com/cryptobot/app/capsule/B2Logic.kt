package com.cryptobot.app.capsule

import com.cryptobot.app.data.Candle
import com.cryptobot.app.data.Ticker
import com.cryptobot.app.engine.SimFillModel
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** Чистые правила B2 v2: скальп-фейд ложного выноса, без Android и сети. */
object B2Logic {
    const val DON_N = 36
    const val VOL_WINDOW = 288
    const val BODY_ATR = 1.0
    // vc420 П4: объёмный порог по распределению (зеркало vc419 Б3): 1.5× давал
    // 99.6% отсева BODY_VOLUME; тело ≥1 ATR (ядро доктрины) не трогаем.
    const val VOL_MULT = 1.25
    const val VOL_PCTL = 70.0
    const val ATR_FLOOR_PCT = 0.25
    const val SWEEP_BUF_ATR = 0.3
    const val RETURN_MAX_ATR = 0.5
    // vc420 П2: глубокий свип — самая качественная точка фейда; верх коридора 2→3 ATR
    const val RISK_MAX_ATR = 3.0
    const val SL_MIN_PCT = 0.25
    // vc420 П3: фейд канала даёт ~1.5–2R до противоположной границы; порог 2.0
    // запирал узкие каналы (NEAR net-RR 1.76 — отказ). 1.6 держит EV>0 при WR ~45–50%
    const val RR_MIN_NET = 1.6
    // vc420 П1: реклейм живёт до 6 закрытых баров после бара выноса (зеркало
    // окна кандидата Б3 vc419) — тренд не возвращается за один бар
    const val RECLAIM_MAX_BARS = 6
    // Б2-4 «закон издержек» (IHG-4): риск сделки ≥ 4× худший круговой оборот
    // (taker вход + taker выход). Сетап, не окупающий издержки с запасом,
    // математически обречён — это и давала асимметрия журнала 10–14.12
    // (средний выигрыш +10,6 против среднего проигрыша −26,1, PF 0.52).
    const val RISK_FLOOR_COST_MULT = 4.0
    const val TAKER_FEE_PCT = 0.055
    const val MAKER_FEE_PCT = 0.02
    const val FUNDING_SOFT = 0.0005
    const val CASCADE_BTC_DROP_PCT = -3.0
    const val SPREAD_TO_TP_MAX = 0.20
    const val FUNDING_PAUSE_MS = 5L * 60_000L
    const val STAGNATION_MS = 15L * 60_000L   // стартовый измеряемый baseline, не оптимум
    const val DISASTER_CAP_MS = 60L * 60_000L

    data class Signal(
        val eventId: String, val symbol: String, val longSide: Boolean,
        val boundary: Double, val opposite: Double, val sweepExtreme: Double,
        val atrAbs: Double, val atrPct: Double, val volRatio: Double,
        val sweepBarMs: Long, val reclaimBarMs: Long,
        // vc420 П1: событие ждёт возврата в канал до RECLAIM_MAX_BARS баров
        val awaitingReclaim: Boolean = false,
    )

    enum class ReclaimState { RECLAIMED, WAITING, EXPIRED }
    data class ReclaimVerdict(val state: ReclaimState, val reclaimBarMs: Long = 0L)

    /**
     * vc420 П1 «ОКНО РЕКЛЕЙМА»: возврат в канал проверяется по закрытым барам
     * после бара выноса; живём до RECLAIM_MAX_BARS баров, дальше — отмена.
     */
    fun reclaimState(longSide: Boolean, boundary: Double, sweepBarMs: Long,
                     closed: List<Candle>, atrAbs: Double): ReclaimVerdict {
        val after = closed.filter { it.startTime > sweepBarMs }
        if (after.isEmpty()) return ReclaimVerdict(ReclaimState.WAITING)
        if (after.size > RECLAIM_MAX_BARS) return ReclaimVerdict(ReclaimState.EXPIRED)
        val back = after.lastOrNull { if (longSide) it.close > boundary else it.close < boundary }
        if (back != null && abs(back.close - boundary) <= RETURN_MAX_ATR * atrAbs)
            return ReclaimVerdict(ReclaimState.RECLAIMED, back.startTime)
        return ReclaimVerdict(ReclaimState.WAITING)
    }

    data class Detection(val signal: Signal? = null, val stage: String, val reason: String)
    data class Rules(val tickSize: Double, val qtyStep: Double, val minQty: Double,
                     val maxMktQty: Double, val minNotional: Double)
    data class EntryPlan(val entry: Double, val sl: Double, val tp1: Double, val tp2: Double,
                         val qty: Double, val riskPct: Double, val riskAbs: Double,
                         val riskUsdt: Double, val netRr: Double)
    data class EntryDecision(val plan: EntryPlan? = null, val reason: String = "")
    data class Excursion(val mfeR: Double, val maeR: Double, val lastProgressMs: Long)

    fun atrSeriesWilder(c: List<Candle>, len: Int = 14): DoubleArray {
        val out = DoubleArray(c.size) { Double.NaN }
        if (c.size <= len) return out
        var sum = 0.0
        for (i in 1 until c.size) {
            val tr = maxOf(c[i].high - c[i].low,
                abs(c[i].high - c[i - 1].close), abs(c[i].low - c[i - 1].close))
            if (i <= len) {
                sum += tr
                if (i == len) out[i] = sum / len
            } else out[i] = (out[i - 1] * (len - 1) + tr) / len
        }
        return out
    }

    /** Двухбарный SWEEP→RECLAIM; entry здесь намеренно отсутствует. */
    fun detect(t: Ticker, c: List<Candle>, btc24hPct: Double, now: Long): Detection {
        val i = c.lastIndex
        if (i < 14 + VOL_WINDOW + 1) return Detection(stage = "DATA", reason = "мало закрытых баров")
        val atr = atrSeriesWilder(c)
        val atrAbs = atr[i]
        val b0 = c[i]
        val b1 = c[i - 1]
        if (!atrAbs.isFinite() || atrAbs <= 0.0 || b0.close <= 0.0)
            return Detection(stage = "DATA", reason = "некорректные ATR/цена")
        val body = b1.close - b1.open
        var vSum = 0.0
        for (j in i - 20 until i) vSum += c[j].volume
        val vma = vSum / 20.0
        if (body == 0.0 || abs(body) < BODY_ATR * atrAbs || vma <= 0.0 || b1.volume < VOL_MULT * vma)
            return Detection(stage = "BODY_VOLUME",
                reason = "тело ${fmt2(if (atrAbs > 0) abs(body) / atrAbs else 0.0)}×ATR " +
                    "vol ×${fmt2(if (vma > 0) b1.volume / vma else 0.0)}")
        var donHi = Double.NEGATIVE_INFINITY
        var donLo = Double.POSITIVE_INFINITY
        for (j in i - 1 - DON_N until i - 1) {
            donHi = max(donHi, c[j].high)
            donLo = min(donLo, c[j].low)
        }
        if (!donHi.isFinite() || !donLo.isFinite() || donLo <= 0.0 || donLo >= donHi)
            return Detection(stage = "DATA", reason = "некорректный Donchian")
        val sweepUp = b1.close > donHi
        val sweepDown = b1.close < donLo
        if (!sweepUp && !sweepDown) return Detection(stage = "SWEEP", reason = "нет закрытия за Donchian-36")
        val longSide = sweepDown
        val boundary = if (sweepUp) donHi else donLo
        val returned = if (sweepUp) b0.close < donHi else b0.close > donLo
        val closeEnough = abs(b0.close - boundary) <= RETURN_MAX_ATR * atrAbs
        // vc420 П1: возврата на первом баре нет — событие рождается в ожидании
        // реклейма (awaitingReclaim); капсула проверяет окно до RECLAIM_MAX_BARS
        if (!returned || !closeEnough) {
            val id = "${t.symbol}|${if (sweepUp) "HI" else "LO"}|${if (longSide) "L" else "S"}|${b1.startTime}"
            return Detection(Signal(id, t.symbol, longSide, boundary,
                if (longSide) donHi else donLo, if (sweepUp) b1.high else b1.low,
                atrAbs, atrAbs / b0.close * 100.0, b1.volume / vma, b1.startTime, 0L,
                awaitingReclaim = true),
                "RECLAIM", "окно реклейма открыто (vc420 П1)")
        }
        val atrPct = atrAbs / b0.close * 100.0
        var below = 0
        var cnt = 0
        for (j in i - 1 - VOL_WINDOW until i - 1) {
            val a = atr[j]
            if (a.isNaN() || a <= 0.0 || c[j].close <= 0.0) continue
            cnt++
            if (a / c[j].close * 100.0 <= atrPct) below++
        }
        if (cnt < VOL_WINDOW) return Detection(stage = "DATA", reason = "неполное ATR-окно")
        val volPctl = below * 100.0 / cnt
        if (volPctl < VOL_PCTL || atrPct < ATR_FLOOR_PCT)
            return Detection(stage = "VOLATILITY", reason = "ATR p70/floor не пройден")
        if ((!longSide && btc24hPct <= CASCADE_BTC_DROP_PCT) ||
            (!longSide && t.fundingRate <= -FUNDING_SOFT) ||
            (longSide && t.fundingRate >= FUNDING_SOFT))
            return Detection(stage = "MARKET", reason = "funding/BTC гейт")
        val ft = t.nextFundingTime
        if (ft > 0L && ft - now in 0..FUNDING_PAUSE_MS) {
            val against = (longSide && t.fundingRate > 0.0) || (!longSide && t.fundingRate < 0.0)
            if (against) return Detection(stage = "MARKET", reason = "пауза перед funding")
        }
        val id = "${t.symbol}|${if (sweepUp) "HI" else "LO"}|${if (longSide) "L" else "S"}|${b1.startTime}"
        return Detection(Signal(id, t.symbol, longSide, boundary,
            if (longSide) donHi else donLo, if (sweepUp) b1.high else b1.low,
            atrAbs, atrPct, b1.volume / vma, b1.startTime, b0.startTime),
            "ACCEPTED", "SWEEP→RECLAIM подтверждён")
    }

    /** Текущая REST-котировка → taker-fill → все проверки ещё раз. b0.close сюда не передаётся. */
    fun prepareEntry(s: Signal, currentPrice: Double, spreadPct: Double,
                     depositRiskUsdt: Double, rules: Rules): EntryDecision {
        if (!currentPrice.isFinite() || currentPrice <= 0.0) return EntryDecision(reason = "нет свежей REST-цены")
        val entry = SimFillModel.takerFill(s.longSide, currentPrice).price
        val dir = if (s.longSide) 1.0 else -1.0
        if ((entry - s.boundary) * dir <= 0.0)
            return EntryDecision(reason = "текущий fill снова не на стороне reclaim")
        if (abs(entry - s.boundary) > RETURN_MAX_ATR * s.atrAbs)
            return EntryDecision(reason = "anti-chase: текущая цена ушла от границы")
        var sl = s.sweepExtreme - dir * SWEEP_BUF_ATR * s.atrAbs
        sl = if (s.longSide) floorToStep(sl, rules.tickSize) else ceilToStep(sl, rules.tickSize)
        // Расстояние до защитного стопа всегда положительно на стороне позиции.
        // R396 имело обратный знак (sl-entry)*dir и потому отклоняло КАЖДЫЙ сетап.
        val riskAbs = (entry - sl) * dir
        if (riskAbs <= 0.0) return EntryDecision(reason = "стоп на неправильной стороне fill")
        val riskPct = riskAbs / entry * 100.0
        // Б2-4: нижняя граница коридора — максимум из устава R382 и закона издержек.
        val riskFloorPct = max(SL_MIN_PCT, RISK_FLOOR_COST_MULT * 2.0 * TAKER_FEE_PCT)
        if (riskPct < riskFloorPct || riskAbs > RISK_MAX_ATR * s.atrAbs)
            return EntryDecision(reason = "риск вне коридора ${"%.2f".format(riskFloorPct)}%..2 ATR")
        if (spreadPct > 0.0 && spreadPct > SPREAD_TO_TP_MAX * riskPct)
            return EntryDecision(reason = "спред съедает ближнюю цель")
        var tp1 = entry + dir * riskAbs
        var tp2 = s.opposite
        tp1 = if (s.longSide) floorToStep(tp1, rules.tickSize) else ceilToStep(tp1, rules.tickSize)
        tp2 = if (s.longSide) floorToStep(tp2, rules.tickSize) else ceilToStep(tp2, rules.tickSize)
        val slExit = SimFillModel.takerFill(!s.longSide, sl).price
        val tp2Exit = SimFillModel.takerFill(!s.longSide, tp2).price
        val fee = TAKER_FEE_PCT / 100.0
        val netRisk = (entry - slExit) * dir + fee * (entry + slExit)
        val netReward = (tp2Exit - entry) * dir - fee * (entry + tp2Exit)
        if (netRisk <= 0.0 || netReward <= 0.0) return EntryDecision(reason = "отрицательная нетто-геометрия")
        val netRr = netReward / netRisk
        if (netRr < RR_MIN_NET) return EntryDecision(reason = "net-RR TP2 ${fmt2(netRr)} < 2")
        var qty = floorToStep(depositRiskUsdt / netRisk, rules.qtyStep)
        qty = min(qty, rules.maxMktQty)
        if (!qty.isFinite() || qty < rules.minQty || qty <= 0.0 || qty * entry < rules.minNotional)
            return EntryDecision(reason = "qty ниже minQty/minNotional")
        return EntryDecision(EntryPlan(entry, sl, tp1, tp2, qty, riskPct,
            riskAbs, depositRiskUsdt, netRr))
    }

    fun directionalAllowed(longSide: Boolean, sides: List<Boolean>, cap: Int = 3): Boolean =
        sides.count { it == longSide } < cap

    fun discoveryEnabled(positionCount: Int, maxOpen: Int): Boolean = positionCount < maxOpen

    fun fundingDelta(longSide: Boolean, qty: Double, markPrice: Double, rate: Double): Double =
        (if (longSide) -rate else rate) * qty * markPrice

    /** BE одной оставшейся ноги из фактического entry и taker fees круга. */
    fun breakEven(entry: Double, longSide: Boolean, takerFeePct: Double = TAKER_FEE_PCT): Double {
        val f = takerFeePct / 100.0
        return if (longSide) entry * (1.0 + f) / (1.0 - f)
        else entry * (1.0 - f) / (1.0 + f)
    }

    fun excursion(entry: Double, riskAbs: Double, longSide: Boolean, price: Double,
                  oldMfe: Double, oldMae: Double, oldProgressMs: Long, now: Long): Excursion {
        val dir = if (longSide) 1.0 else -1.0
        val r = if (riskAbs > 0.0) (price - entry) * dir / riskAbs else 0.0
        val mfe = max(oldMfe, r)
        val mae = min(oldMae, r)
        return Excursion(mfe, mae, if (mfe > oldMfe + 0.01) now else oldProgressMs)
    }

    /** Один новый закрытый бар за границей ломает фейд; старый reclaim-bar не участвует. */
    fun fadeInvalidated(longSide: Boolean, boundary: Double, reclaimBarMs: Long,
                        closed: List<Candle>): Boolean {
        val b = closed.lastOrNull { it.startTime > reclaimBarMs } ?: return false
        return if (longSide) b.close < boundary else b.close > boundary
    }

    fun stagnationDue(lastProgressMs: Long, now: Long): Boolean = now - lastProgressMs >= STAGNATION_MS
    fun disasterDue(bornMs: Long, now: Long): Boolean = now - bornMs >= DISASTER_CAP_MS

    fun legNet(longSide: Boolean, entry: Double, exit: Double, qty: Double,
               entryFeePct: Double = TAKER_FEE_PCT, exitFeePct: Double = TAKER_FEE_PCT): Double {
        val dir = if (longSide) 1.0 else -1.0
        return (exit - entry) * dir * qty -
            qty * entry * entryFeePct / 100.0 - qty * exit * exitFeePct / 100.0
    }

    fun floorToStep(v: Double, step: Double): Double =
        if (step > 0.0 && v.isFinite()) floor(v / step + 1e-9) * step else v
    fun ceilToStep(v: Double, step: Double): Double =
        if (step > 0.0 && v.isFinite()) -floorToStep(-v, step) else v

    private fun fmt2(v: Double) = "%.2f".format(v)
}
