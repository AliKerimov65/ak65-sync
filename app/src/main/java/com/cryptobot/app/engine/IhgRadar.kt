package com.cryptobot.app.engine

import com.cryptobot.app.data.Candle
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.round

// ═══════════════ R301: РАДАР МАНИПУЛЯЦИЙ — автономный модуль ═══════════════
// Извлечён из упразднённой тени «Невидимка» (R241/R270): логика детекции
// сохранена 1:1, убраны только карточки рекомендаций и облачный дайджест.
// Модуль ЧИСТЫЙ (без IO/Android): менеджер кормит 1-мин сэмплами цены и
// филлами бота; сканер Б1 читает precursor/predictDir/chronoProven (R272,
// столп 2: «нет данных → нет вето» обеспечивается на стороне читателя).
//
//  1) СВИП-ДЕТЕКТОР: опорный свинг — окно 120 мин БЕЗ последних 15 мин (там
//     живёт сам свип: экстремумы свипа иначе загрязняют уровень). Прокол
//     уровня ≥0.10% армирует кандидата; возврат за замороженный уровень
//     ≤6 мин — ловушка (манипуляция); 15 мин без возврата — истинный пробой.
//     Fail-closed: истории опорного окна <60 мин — молчим.
//  2) ТРИГГЕР-ПРЕДВЕСТНИК: ход ≥0.3% против свипа за 15 мин после события —
//     прогноз реального тренда (живёт PREDICT_TTL_MS).
//  3) ХРОНОС: кластеризация манипуляций у получасовых меток :00/:30 ±5 мин
//     (12 корзин по 5 минут часа UTC; 6 корзин у меток — норма 50%;
//     ≥65% при n≥12 — почерк алгоритмических кампаний).
//  4) СВЕРКА С АРХИТЕКТУРОЙ: входы бота за 10 мин до события против
//     предвестника = вход в расставленную ловушку (доля для журнала).
class IhgRadar(
    private val symbol: String,
    private val onEvent: (String) -> Unit = {},
) {
    /** R315-D: сырое событие манипуляции наружу (досье исходов R314):
     *  dir (−1 вынос ВНИЗ / +1 ВВЕРХ), цена экстремума свипа, время. */
    var onManip: ((dir: Int, extreme: Double, nowMs: Long) -> Unit)? = null
    companion object {
        const val TRAIL_KEEP_MS = 48 * 3_600_000L    // трейл 48ч (1-мин сэмплы)
        const val MANIP_WINDOW_MIN = 120L            // опорное окно свинга радара (мин)
        const val SWEEP_REF_EXCLUDE_MIN = 15L        // последние 15 мин НЕ в опорном свинге
        const val SWEEP_MIN_PCT = 0.001              // прокол свинга ≥0.10% — кандидат свипа
        const val SWEEP_RETURN_MIN = 6L              // возврат за уровень ≤6 мин — ловушка
        const val SWEEP_EXPIRE_MIN = 15L             // 15 мин без возврата — истинный пробой
        const val MANIP_DIR_REFIRE_MS = 10 * 60_000L // антиспам: событие на направление / 10 мин
        const val MANIP_MIN_SPAN_MIN = 60L           // минимум истории опорного окна (мин)
        const val TRIGGER_MIN_PCT = 0.003            // след против свипа ≥0.3% — подтверждение
        const val TRIGGER_CONFIRM_MIN = 15L          // окно подтверждения триггера (мин)
        const val CHRONO_MIN_EVENTS = 12             // минимум событий для вердикта кластера
        const val CHRONO_GRID_SHARE = 0.65           // доля у меток :00/:30 ±5мин (норма 50%)
        const val PREDICT_TTL_MS = 45 * 60_000L      // жизнь прогноза подтверждённого предвестника
        const val ARCH_LOOKBACK_MIN = 10L            // сверка с архитектурой: входы за 10 мин до
        // ── R310: свечной контур (глаза нейросети + мгновенная ловушка) ──
        const val CANDLE_RING_R = 240              // бары 1м в кольце радара
        const val WICK_TRAP_REF_BARS = 60          // опорный свинг свечного детектора (закрытые бары)
        const val WICK_TRAP_MIN_SHARE = 0.5        // фитиль ≥50% диапазона бара
        const val WICK_TRAP_VOL_Z = 4.0            // всплеск объёма: z по медиане/MAD за 60 баров
        const val TRAP_GUARD_WINDOW_MS = 45 * 60_000L // окно стража якорей после ловушки
    }

    data class ManipEvt(val ms: Long, val dir: Int, val extreme: Double,
                        val retMin: Int, val nearRound: Boolean)
    data class FillRec(val ms: Long, val side: Int)   // side: +1 лонг / −1 шорт

    private val trail = ArrayDeque<Pair<Long, Double>>()   // 1-мин сэмплы цены
    private var lastSampleMin = -1L
    private val manipEvents = ArrayDeque<ManipEvt>()
    private val fills = ArrayDeque<FillRec>()
    // свип-кандидаты
    private var swUpMs = 0L; private var swUpExt = 0.0; private var swUpRef = 0.0
    private var swDnMs = 0L; private var swDnExt = 0.0; private var swDnRef = 0.0
    private var lastEvUpMs = 0L; private var lastEvDnMs = 0L
    // триггер-предвестник
    private var pendTrigMs = 0L; private var pendTrigDir = 0; private var pendTrigExt = 0.0
    private var trigConfirmed = 0
    private var lastTrigDir = 0; private var lastTrigMs = 0L
    // ХРОНОС
    private val chronoBins = IntArray(12)
    private var chronoTotal = 0
    // сверка с архитектурой
    private var archTotal = 0; private var archHits = 0

    /** Кормление ценой: сэмпл 1/мин, на свежем сэмпле — проход детекторов. */
    @Synchronized
    fun feed(price: Double, nowMs: Long) {
        if (price <= 0) return
        val min = nowMs / 60_000L
        if (min == lastSampleMin) {
            // внутри минуты свип-кандидаты и триггер всё равно живут по цене
            tickDetectors(price, nowMs)
            return
        }
        lastSampleMin = min
        trail.addLast(nowMs to price)
        while (trail.isNotEmpty() && nowMs - trail.first().first > TRAIL_KEEP_MS)
            trail.removeFirst()
        while (fills.isNotEmpty() && nowMs - fills.first().ms > TRAIL_KEEP_MS)
            fills.removeFirst()
        tickDetectors(price, nowMs)
    }

    /** Учёт филла бота для сверки с архитектурой (side: +1 лонг / −1 шорт). */
    @Synchronized
    fun onFill(nowMs: Long, side: Int) {
        if (side == 0) return
        fills.addLast(FillRec(nowMs, side))
    }

    // ── R310-В3: свечной контур — те же бары 1м, что видит ядро и график ──
    private val candles = ArrayDeque<Candle>()
    private var trapRefUp = 0.0     // опорный уровень последней ловушки ЛОНГОВ
    private var trapRefDn = 0.0     // опорный уровень последней ловушки ШОРТОВ

    /** Кормление барами 1м из менеджера (публичный kline). Идемпотентно по
     *  startTime; при смене хвоста предыдущий бар финален — детектор по нему. */
    @Synchronized
    fun feedCandles(list: List<Candle>) {
        if (list.isEmpty()) return
        for (c in list) {
            val tail = candles.lastOrNull()
            if (tail != null && c.startTime == tail.startTime) {
                candles[candles.size - 1] = c            // перерисовка живого бара
            } else if (tail == null || c.startTime > tail.startTime) {
                if (tail != null) wickTrapDetect(tail)   // бар закрылся — проверка ловушки
                candles.addLast(c)
            }
        }
        while (candles.size > CANDLE_RING_R) candles.removeFirst()
    }

    /** R310-Б: мгновенная ловушка по закрытому бару — прокол опорного свинга
     *  длинным фитилём на всплеске объёма с закрытием обратно за уровень.
     *  Та же манипуляция, что ловит свип-детектор, но без 6-минутного лага
     *  подтверждения возврата: возврат уже зашит в фитиль бара. */
    private fun wickTrapDetect(bar: Candle) {
        val n = candles.size
        if (n < WICK_TRAP_REF_BARS + 2) return   // fail-closed: нужен опорный свинг и объёмы
        var refHi = 0.0; var refLo = Double.MAX_VALUE
        val vols = ArrayList<Double>(WICK_TRAP_REF_BARS)
        for (i in (n - 1 - WICK_TRAP_REF_BARS) until (n - 1)) {
            val b = candles[i]
            if (b.high > refHi) refHi = b.high
            if (b.low < refLo) refLo = b.low
            vols.add(b.volume)
        }
        if (refHi <= 0 || refLo == Double.MAX_VALUE) return
        val med = medianOf(vols)
        val dev = vols.map { abs(it - med) }
        val mad = medianOf(dev)
        val volZ = if (mad > 0) (bar.volume - med) / (1.4826 * mad) else 0.0
        if (volZ < WICK_TRAP_VOL_Z) return
        val range = bar.high - bar.low
        if (range <= 0) return
        val upWick = bar.high - maxOf(bar.open, bar.close)
        val dnWick = minOf(bar.open, bar.close) - bar.low
        val barMs = bar.startTime + 60_000L   // событие на закрытии бара
        // медвежья ловушка: прокол хая свинга, верхний фитиль ≥50%, возврат под уровень
        if (bar.high >= refHi * (1.0 + SWEEP_MIN_PCT) && upWick >= WICK_TRAP_MIN_SHARE * range &&
            bar.close <= refHi && barMs - lastEvUpMs >= MANIP_DIR_REFIRE_MS) {
            trapRefUp = refHi
            registerManip(barMs, -1, bar.high, 0)
            return
        }
        // бычья ловушка: прокол лоя свинга, нижний фитиль ≥50%, возврат над уровнем
        if (bar.low <= refLo * (1.0 - SWEEP_MIN_PCT) && dnWick >= WICK_TRAP_MIN_SHARE * range &&
            bar.close >= refLo && barMs - lastEvDnMs >= MANIP_DIR_REFIRE_MS) {
            trapRefDn = refLo
            registerManip(barMs, 1, bar.low, 0)
        }
    }

    private fun medianOf(v: List<Double>): Double {
        if (v.isEmpty()) return 0.0
        val s = v.sorted()
        val m = s.size / 2
        return if (s.size % 2 == 1) s[m] else (s[m - 1] + s[m]) / 2.0
    }

    /** R310-Б: крыша якоря ЛОНГ — опорный уровень активного/свежего свипа вверх
     *  (0 — стража нет). Пустая сторона выше этого уровня не якорится. */
    @Synchronized fun trapCapLong(nowMs: Long): Double {
        if (swUpMs > 0 && swUpRef > 0) return swUpRef
        if (lastEvUpMs > 0 && trapRefUp > 0 &&
            nowMs - lastEvUpMs <= TRAP_GUARD_WINDOW_MS) return trapRefUp
        return 0.0
    }

    /** R310-Б: пол якоря ШОРТ — опорный уровень активного/свежего свипа вниз. */
    @Synchronized fun trapFloorShort(nowMs: Long): Double {
        if (swDnMs > 0 && swDnRef > 0) return swDnRef
        if (lastEvDnMs > 0 && trapRefDn > 0 &&
            nowMs - lastEvDnMs <= TRAP_GUARD_WINDOW_MS) return trapRefDn
        return 0.0
    }

    private fun tickDetectors(price: Double, nowMs: Long) {
        manipRadar(price, nowMs)
        triggerWatch(price, nowMs)
    }

    private fun manipRadar(price: Double, nowMs: Long) {
        if (trail.size < 40) return
        val wf = nowMs - MANIP_WINDOW_MIN * 60_000L
        val wt = nowMs - SWEEP_REF_EXCLUDE_MIN * 60_000L
        var hi = 0.0; var lo = Double.MAX_VALUE; var first = 0L
        for (e in trail) {
            val t = e.first; val p = e.second
            if (t in wf..wt) {
                if (first == 0L) first = t
                if (p > hi) hi = p
                if (p < lo) lo = p
            }
        }
        if (first == 0L || wt - first < MANIP_MIN_SPAN_MIN * 60_000L) return
        // свип ВВЕРХ → ловушка лонгов, предвестник ВНИЗ (dir=-1)
        if (swUpMs > 0) {
            if (price > swUpExt) swUpExt = price
            if (price <= swUpRef) {
                val ret = ((nowMs - swUpMs) / 60_000L).toInt()
                if (ret <= SWEEP_RETURN_MIN) { trapRefUp = swUpRef; registerManip(nowMs, -1, swUpExt, ret) }
                swUpMs = 0L
            } else if (nowMs - swUpMs > SWEEP_EXPIRE_MIN * 60_000L) swUpMs = 0L
        }
        if (swUpMs == 0L && price > hi * (1.0 + SWEEP_MIN_PCT) &&
            nowMs - lastEvUpMs >= MANIP_DIR_REFIRE_MS) {
            swUpMs = nowMs; swUpExt = price; swUpRef = hi
        }
        // свип ВНИЗ → ловушка шортов, предвестник ВВЕРХ (dir=+1)
        if (swDnMs > 0) {
            if (price < swDnExt) swDnExt = price
            if (price >= swDnRef) {
                val ret = ((nowMs - swDnMs) / 60_000L).toInt()
                if (ret <= SWEEP_RETURN_MIN) { trapRefDn = swDnRef; registerManip(nowMs, 1, swDnExt, ret) }
                swDnMs = 0L
            } else if (nowMs - swDnMs > SWEEP_EXPIRE_MIN * 60_000L) swDnMs = 0L
        }
        if (swDnMs == 0L && price < lo * (1.0 - SWEEP_MIN_PCT) &&
            nowMs - lastEvDnMs >= MANIP_DIR_REFIRE_MS) {
            swDnMs = nowMs; swDnExt = price; swDnRef = lo
        }
    }

    /** Триггер-предвестник: ход ≥0.3% против свипа за 15 мин после события. */
    private fun triggerWatch(price: Double, nowMs: Long) {
        if (pendTrigMs <= 0) return
        if (nowMs - pendTrigMs > TRIGGER_CONFIRM_MIN * 60_000L) { pendTrigMs = 0L; return }
        val move = if (pendTrigDir < 0) (pendTrigExt - price) / pendTrigExt
            else (price - pendTrigExt) / pendTrigExt
        if (move >= TRIGGER_MIN_PCT) {
            trigConfirmed++
            lastTrigDir = pendTrigDir; lastTrigMs = nowMs
            pendTrigMs = 0L
            onEvent("🎯 $symbol: триггер-предвестник подтверждён — след " +
                "${"%.2f".format(move * 100)}% ${if (lastTrigDir < 0) "ВНИЗ" else "ВВЕРХ"} " +
                "после свипа (радар R301)")
        }
    }

    private fun registerManip(nowMs: Long, dir: Int, extreme: Double, retMin: Int) {
        val step = 10.0.pow(floor(log10(extreme)) - 1.0)
        val frac = extreme / step
        val near = abs(frac - round(frac)) * step / extreme <= 0.0015
        manipEvents.addLast(ManipEvt(nowMs, dir, extreme, retMin, near))
        while (manipEvents.size > 100) manipEvents.removeFirst()
        val minOfHour = ((nowMs / 60_000L) % 60).toInt()
        chronoBins[minOfHour / 5]++; chronoTotal++
        if (dir < 0) lastEvUpMs = nowMs else lastEvDnMs = nowMs
        pendTrigMs = nowMs; pendTrigDir = dir; pendTrigExt = extreme
        var any = false; var wrong = false
        for (f in fills) {
            if (f.ms in (nowMs - ARCH_LOOKBACK_MIN * 60_000L)..nowMs) {
                any = true
                if (f.side == -dir) wrong = true   // вход против предвестника = в ловушку
            }
        }
        if (any) { archTotal++; if (wrong) archHits++ }
        onEvent("🎯 $symbol: МАНИПУЛЯЦИЯ — свип ${if (dir < 0) "вверх" else "вниз"} " +
            "у ${"%.6g".format(extreme)}, возврат за $retMin мин" +
            (if (near) ", у круглой метки" else "") + " — предвестник " +
            (if (dir < 0) "ВНИЗ" else "ВВЕРХ") + " (радар R301)")
        // R315-D: каждое сырое событие получает досье исхода — радар
        // отвечает за предсказательность, как структурные сигналы R314
        onManip?.invoke(dir, extreme, nowMs)
    }

    /** Свежий предвестник манипуляции: −1 свип вверх (против ЛОНГ),
     *  +1 свип вниз (против ШОРТ), 0 — в окне windowMs тихо. Чтение-only. */
    @Synchronized fun manipPrecursor(nowMs: Long, windowMs: Long): Int {
        var dir = 0
        for (e in manipEvents) if (nowMs - e.ms <= windowMs) dir = e.dir
        return dir
    }

    /** Прогноз реального тренда от подтверждённого триггер-предвестника
     *  (−1 ВНИЗ / +1 ВВЕРХ), живёт PREDICT_TTL_MS. Чтение-only. */
    @Synchronized fun predictDir(nowMs: Long): Int =
        if (lastTrigMs > 0 && nowMs - lastTrigMs <= PREDICT_TTL_MS) lastTrigDir else 0

    /** Кластеризация ХРОНОС доказана (n≥12, доля у :00/:30 ≥65%). Чтение-only. */
    @Synchronized fun chronoProven(): Boolean {
        if (chronoTotal < CHRONO_MIN_EVENTS) return false
        val grid = chronoBins[11] + chronoBins[0] + chronoBins[1] +
            chronoBins[5] + chronoBins[6] + chronoBins[7]
        return grid.toDouble() / chronoTotal >= CHRONO_GRID_SHARE
    }

    /** Доля входов бота в ловушки (сверка с архитектурой) — для журнала/UI. */
    @Synchronized fun archTrapShare(): Pair<Int, Int> = archHits to archTotal

    /** Число подтверждённых триггеров за жизнь модуля — для журнала/UI. */
    @Synchronized fun triggersConfirmed(): Int = trigConfirmed
}
