package com.cryptobot.app.data

import com.cryptobot.app.indicators.Indicators
import java.util.Locale
import kotlin.math.abs

/**
 * АЦТА — план реанимации контура (аудит 01.12.2026, Решения 3–4): единые
 * константы и чистые функции Этапов 0–3. Живут в ОДНОМ месте, чтобы сканер
 * дирижёра и движок не расходились в доктрине (прежний рассинхрон: журнал
 * заявлял «R:R 1:2,00» при реальной геометрии 1.48/1.56 ≈ 0.95:1 — круг с
 * винрейтом 33% и таким R:R математически убыточен).
 */
object ActaRevival {

    // ── Этап 2: экономика — честная геометрия и единый fee-пол ──
    // Гипотеза R233 «магниты круглых ATR-кратных» НЕ доказана (аудит журнала:
    // 7/8 убытков — стоп-выносы за 1.56×ATR, касаний «магнита» 1.5 в плюс не
    // зафиксировано). Геометрия переведена на рабочую с исполнимым R:R ≥ 1.2
    // ДО комиссий: TP1/стоп = 1.60/1.30 ≈ 1.23.
    const val STOP_ATR = 1.30           // стоп 1.30×ATR (было 1.56)
    const val TP1_ATR = 1.60            // TP1 на 50% объёма 1.60×ATR (было 1.48)
    const val FEE_EDGE_MULT = 4.0       // эдж ≥ 4×(maker+taker) — аудит Решение 4
    const val TRAIL_A = 1.48            // A/B трейлинга: ветка A (прежняя, узкая)
    const val TRAIL_B = 2.20            // ветка B (широкий трейл)

    /** Единый fee-пол плана, %: эдж TP1 обязан покрывать 4× круговую
     *  комиссию (maker-вход + taker-выход), иначе круг убыточен при любом
     *  винрейте < ~80%. VIP0: 4×(0.0002+0.00055)×100 = 0.30%. */
    fun feeFloorPct(maker: Double, taker: Double): Double =
        FEE_EDGE_MULT * (maker + taker) * 100.0

    // ── Этап 1: сигнал — направление от старшего ТФ, объём как подтверждение ──
    const val MIN_VOL_RATIO = 1.5       // объём бара ≥ 1.5× SMA20 объёма
    const val SCORE_AUDIT_MIN = 0.25    // самоаудит исходов от зоны активности рейтинга

    /** Направленный импульс старшего ТФ (15m): EMA20 против EMA50 + цена
     *  против EMA20. +1/−1 — согласованный бычий/медвежий импульс,
     *  0 — направления нет (вход запрещён, fail-closed). ScalpSignals после
     *  этого — только тайминг входа внутри направления старшего ТФ. */
    fun seniorImpulse(c15: List<Candle>): Int {
        if (c15.size < 55) return 0
        val closes = c15.map { it.close }
        val e20 = Indicators.ema(closes, 20) ?: return 0
        val e50 = Indicators.ema(closes, 50) ?: return 0
        val px = closes.last()
        return when {
            e20 > e50 && px > e20 -> 1
            e20 < e50 && px < e20 -> -1
            else -> 0
        }
    }

    // ── Этап 3: управление — быстрый ЩИТ и волатильностный бан после стопов ──
    const val SHIELD_WINDOW = 15        // окно кампаний ЩИТа (было 20 — реакция на провал медленная)
    const val SHIELD_ON_WR = 0.40       // винрейт окна ниже — ЩИТ встал (было 0.35)
    const val SHIELD_OFF_WR = 0.45      // гистерезис снятия
    const val STOP_STREAK_FOR_BAN = 2   // после N стопов подряд:
    const val ATR_PCTL_BAN = 90.0       // входы запрещены при ATR-pctl > 90 (не лезем в раздутую волатильность)
    // (fee-пол: 4×(maker+taker)×100 = 0.30% при VIP0 — см. feeFloorPct)

    // ── Этап 0: самоаудит исходов сигнала (по образцу IHG) ──
    const val AUDIT_OUTCOME_BARS = 12   // горизонт оценки: 12 × 5m = 1 час
    const val AUDIT_REPORT_EVERY = 10   // отчёт в контурный журнал каждые 10 оценённых исходов
    private const val AUDIT_MAX_PENDING = 300

    /**
     * Самоаудит исходов: по каждому бару с активным рейтингом (|score| ≥ 0.25)
     * фиксируется образец; через [AUDIT_OUTCOME_BARS] баров по закрытым свечам
     * считаются MFE/MAE, % и факт прохождения 1×ATR в сторону сигнала.
     * Накопление — по бакетам |score| (0.25–0.45 / 0.45–0.60 / 0.60–0.75 / 0.75+),
     * чтобы проверить калибровку: высокий счёт обязан давать исходы лучше низкого.
     * Память в пределах сессии движка — телеметрия, не состояние позиции.
     */
    class SignalAudit {
        private class Sample(val barTs: Long, val score: Double, val price: Double,
                             val atrPct: Double)
        private class Acc(var n: Int = 0, var hits: Int = 0,
                          var mfeSum: Double = 0.0, var maeSum: Double = 0.0)
        private val pending = ArrayDeque<Sample>()
        private val acc = sortedMapOf<String, Acc>()
        private var evaluated = 0
        private var reportedAt = 0

        fun onBar(barTs: Long, score: Double, price: Double, atrPct: Double) {
            if (price <= 0 || abs(score) < SCORE_AUDIT_MIN) return
            pending.addLast(Sample(barTs, score, price, atrPct))
            while (pending.size > AUDIT_MAX_PENDING) pending.removeFirst()
        }

        /** Оценить вызревшие образцы по закрытым 5m свечам. null — отчёта нет
         *  (нет вызревших образцов или не набран квартал [AUDIT_REPORT_EVERY]). */
        fun evaluate(closed5: List<Candle>): String? {
            if (pending.isEmpty() || closed5.size < 2) return null
            val horizonTs = closed5.last().startTime - (AUDIT_OUTCOME_BARS - 1) * 300_000L
            val finished = mutableListOf<Sample>()
            for (s in pending) {
                if (s.barTs >= horizonTs) break
                val future = closed5.filter { it.startTime > s.barTs }
                if (future.isEmpty()) continue
                val long = s.score > 0
                val mfePx = if (long) future.maxOf { it.high } else future.minOf { it.low }
                val maePx = if (long) future.minOf { it.low } else future.maxOf { it.high }
                // отрицательное значение означает «хода в эту сторону не было» —
                // честный ноль, а не отбраковка образца (иначе монотонный ряд
                // вёзде давал MAE<0 и аудит молчал бы вечно)
                val mfePct = maxOf(0.0, if (long) (mfePx / s.price - 1.0) * 100.0
                                    else (1.0 - mfePx / s.price) * 100.0)
                val maePct = maxOf(0.0, if (long) (1.0 - maePx / s.price) * 100.0
                                    else (maePx / s.price - 1.0) * 100.0)
                val a = acc.getOrPut(bucket(abs(s.score))) { Acc() }
                a.n++; a.mfeSum += mfePct; a.maeSum += maePct
                if (mfePct >= s.atrPct) a.hits++
                finished += s
            }
            if (finished.isEmpty()) return null
            pending.removeAll(finished.toSet())
            evaluated += finished.size
            if (evaluated - reportedAt < AUDIT_REPORT_EVERY) return null
            reportedAt = evaluated
            val sb = StringBuilder("самоаудит исходов сигнала (горизонт ${AUDIT_OUTCOME_BARS} баров, всего оценено $evaluated): ")
            for ((k, a) in acc) {
                if (a.n == 0) continue
                sb.append("|score| ").append(k).append(": n=").append(a.n)
                    .append(" проход 1×ATR ").append(a.hits * 100 / a.n).append("%")
                    .append(" MFE +").append(fmt(a.mfeSum / a.n))
                    .append("%/MAE −").append(fmt(a.maeSum / a.n)).append("% ")
            }
            return sb.toString().trim()
        }

        private fun bucket(v: Double): String = when {
            v < 0.45 -> "0.25–0.45"
            v < 0.60 -> "0.45–0.60"
            v < 0.75 -> "0.60–0.75"
            else -> "0.75+"
        }

        private fun fmt(v: Double): String = "%.2f".format(Locale.US, v)
    }
}
