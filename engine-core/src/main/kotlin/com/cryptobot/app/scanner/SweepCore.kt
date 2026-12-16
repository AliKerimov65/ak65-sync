package com.cryptobot.app.scanner

import com.cryptobot.app.data.Candle
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * R71 (ТЗ «Сканер точек входа Лонг/Шорт — антиманипуляция», 31.08.2026):
 * общее событийное ядро блоков — детектор уровней ликвидности и (R86: + Блок 3)
 * детектор свипа (§6.2–§6.3). Чистая JVM-логика без Android-зависимостей.
 *
 * Эмпирическая база ТЗ (разделы 1–4):
 *  - 78.7–89.1% пробоев PDH/PDL — ложные (свипы с возвратом);
 *  - 82.4% выносов Азиатского диапазона после 07:00 UTC возвращаются;
 *  - медиана «прокол → возврат» = 1 ч (p75 = 2 ч; 49.7% той же свечой);
 *  - глубина выноса: медиана 0.99% (BTC) … 2.87% (ZEC), p90 до 6.8%;
 *  - повторный свип того же уровня — 75.4% (поэтому Б/У до TP1 запрещён);
 *  - ночное окно 21:00–24:00 UTC — единственное, где пробойный скальп
 *    статистически оправдан (ложность падает до 20–56%).
 */

/** Тип уровня ликвидности (§6.2). Приоритет: PDH/PDL > Азия > свинг 4H > EQH/EQL. */
enum class LevelType(val priority: Int, val ruName: String) {
    PDH(3, "хай вчера (PDH)"),
    PDL(3, "лой вчера (PDL)"),
    ASIA_HIGH(2, "хай Азии"),
    ASIA_LOW(2, "лой Азии"),
    // R99 (Т-2): кластер свингов 4H (≥2 касания в допуске 0.15×ATR1h за 30 суток).
    // Приоритет — между Азией (2) и EQ (1): численно равен EQ, но в стабильной
    // сортировке по приоритету свинги 4H добавляются в build() РАНЬШЕ EQH/EQL,
    // поэтому в списке уровней стоят выше них.
    SWING_4H(1, "свинг 4H"),
    EQH(1, "равные хаи (EQH)"),
    EQL(1, "равные лоу (EQL)"),
    SWING_TF(1, "структурный пивот ТФ"),  // R86: сломанный HL/LH Блока 3 (CHoCH)
}

/** Уровень ликвидности (пул стопов). */
data class SweepLevel(
    val type: LevelType,
    val price: Double,
    val isLow: Boolean,          // true — уровень под ценой (лоёвый пул), свип вниз → готовит ЛОНГ
    val dayStartMs: Long,        // начало UTC-суток, к которым относится уровень
    val touches: Int = 1,        // число касаний (для EQH/EQL ≥ 2)
) {
    val id: String get() = "${type.name}@${dayStartMs}"
}

/** Направление выноса: DOWN — прокол лоёвого уровня (стопы лонгов), UP — хаёвого. */
enum class SweepDir { DOWN, UP }

/**
 * Событие свипа (§6.3). Подтверждение возврата: закрытие 1H за уровнем
 * ИЛИ 3 закрытых 15m-бара подряд за уровнем («быстрый» режим).
 */
data class SweepEvent(
    val level: SweepLevel,
    val dir: SweepDir,
    val pierceExtremum: Double,  // экстремум выноса (low/high свечи прокола)
    val pierceTimeMs: Long,      // время свечи прокола (1H)
    val pierceVolume: Double,    // объём свечи прокола
    val volRatio: Double,        // объём прокола / SMA20 объёма
    val wickPct: Double,         // доля фитиля в сторону прокола от диапазона свечи, 0..1
    val depthPct: Double,        // глубина выноса за уровень, %
    val returnTimeMs: Long = 0L, // время подтверждённого возврата (0 — возврата ещё нет)
    val fastReturn: Boolean = false, // возврат подтверждён 3×15m (быстрый режим)
) {
    val confirmed: Boolean get() = returnTimeMs > 0L
    val pierceToReturnMin: Int get() =
        if (!confirmed) 0 else ((returnTimeMs - pierceTimeMs) / 60_000L).toInt()
}

/** Перцентили глубин выносов монеты (§5.3: буфер стопа = max(p80, 0.4×ATR)). */
data class DepthStats(
    val samples: Int,
    val p50: Double,   // %
    val p80: Double,   // %
    val p90: Double,   // %
    // R108 (Н-4): ATR% серии на момент расчёта — инвалидация кэша по смене
    // волатильного режима, не только по TTL. 0 — записи старых версий.
    val atrPct: Double = 0.0,
)

object SweepLevels {

    const val ASIA_END_HOUR_UTC = 7          // Азиатский диапазон 00:00–06:59 UTC
    const val EQ_LOOKBACK_DAYS = 5           // окно поиска равных экстремумов
    const val EQ_TOLERANCE_ATR = 0.10        // допуск «равности» экстремумов (×ATR1h)
    const val EQ_MIN_TOUCHES = 2

    // ---- R99 (Т-2): кластеры свингов 4H ----
    const val SWING4H_LOOKBACK_DAYS = 30     // окно поиска свинг-кластеров, суток
    const val SWING4H_TOLERANCE_ATR = 0.15   // допуск кластеризации (×ATR1h)
    const val SWING4H_MIN_TOUCHES = 2        // минимум касаний (пивотов) в кластере
    const val SWING4H_PIVOT_LR = 3           // строгий пивот 4H: 3 соседа с каждой стороны

    /** Начало UTC-суток для метки времени. */
    fun dayStartMs(tsMs: Long): Long = tsMs - tsMs.mod(86_400_000L)

    private fun hourUtc(tsMs: Long): Int =
        ((tsMs % 86_400_000L) / 3_600_000L).toInt()

    /**
     * Построение актуальных уровней по 1H-свечам:
     *  - PDH/PDL — экстремумы вчерашних UTC-суток;
     *  - Asia High/Low — диапазон 00:00–06:59 UTC ТЕКУЩИХ суток (после 07:00);
     *  - R99 (Т-2): SWING_4H — кластеры строгих пивотов 4H (≥[SWING4H_MIN_TOUCHES]
     *    касаний в допуске [SWING4H_TOLERANCE_ATR]×ATR1h) за [SWING4H_LOOKBACK_DAYS]
     *    суток; строятся по [candles4h] (пустой список — без свинг-уровней,
     *    поведение как до R99; SweepStats пересчитывает историю без 4H);
     *  - EQH/EQL — ≥2 равных экстремума (допуск 0.1×ATR) за EQ_LOOKBACK_DAYS.
     */
    fun build(candles1h: List<Candle>, nowMs: Long, atr1h: Double,
              candles4h: List<Candle> = emptyList()): List<SweepLevel> {
        if (candles1h.size < 30) return emptyList()
        val todayStart = dayStartMs(nowMs)
        val yesterdayStart = todayStart - 86_400_000L
        val out = mutableListOf<SweepLevel>()

        val yesterday = candles1h.filter { it.startTime in yesterdayStart until todayStart }
        if (yesterday.isNotEmpty()) {
            out += SweepLevel(LevelType.PDH, yesterday.maxOf { it.high }, false, yesterdayStart)
            out += SweepLevel(LevelType.PDL, yesterday.minOf { it.low }, true, yesterdayStart)
        }

        val asia = candles1h.filter {
            it.startTime >= todayStart && hourUtc(it.startTime) < ASIA_END_HOUR_UTC
        }
        if (asia.isNotEmpty()) {
            out += SweepLevel(LevelType.ASIA_HIGH, asia.maxOf { it.high }, false, todayStart)
            out += SweepLevel(LevelType.ASIA_LOW, asia.minOf { it.low }, true, todayStart)
        }

        // R99 (Т-2): свинг-кластеры 4H за 30 суток. Добавляются ДО EQH/EQL —
        // при равном приоритете стабильная сортировка ставит их выше EQ
        // («между Азией и EQ» по инструкции). Дедуп против PDH/PDL — как у EQ.
        if (candles4h.size >= 2 * SWING4H_PIVOT_LR + SWING4H_MIN_TOUCHES) {
            val tol4 = max(atr1h * SWING4H_TOLERANCE_ATR, 1e-12)
            val since4 = nowMs - SWING4H_LOOKBACK_DAYS * 86_400_000L
            val w4 = candles4h.filter { it.startTime >= since4 }
            val pivots = ReversalCore.swings(w4, SWING4H_PIVOT_LR)
            fun swingClusters(values: List<Double>): List<Pair<Double, Int>> {
                val sorted = values.sorted()
                val res = mutableListOf<Pair<Double, Int>>()
                var i = 0
                while (i < sorted.size) {
                    var j = i + 1
                    var sum = sorted[i]
                    while (j < sorted.size && sorted[j] - sorted[i] <= tol4) { sum += sorted[j]; j++ }
                    val cnt = j - i
                    if (cnt >= SWING4H_MIN_TOUCHES) res += (sum / cnt) to cnt
                    i = j
                }
                return res
            }
            swingClusters(pivots.filter { it.isHigh }.map { it.price }).forEach { (p, n) ->
                if (out.none { abs(it.price - p) <= tol4 })
                    out += SweepLevel(LevelType.SWING_4H, p, false, todayStart, n)
            }
            swingClusters(pivots.filter { !it.isHigh }.map { it.price }).forEach { (p, n) ->
                if (out.none { abs(it.price - p) <= tol4 })
                    out += SweepLevel(LevelType.SWING_4H, p, true, todayStart, n)
            }
        }

        // Равные экстремумы: кластеризация хаёв/лоёв последних суток EQ_LOOKBACK_DAYS
        val since = todayStart - EQ_LOOKBACK_DAYS * 86_400_000L
        val window = candles1h.filter { it.startTime >= since && it.startTime < todayStart }
        val tol = max(atr1h * EQ_TOLERANCE_ATR, 1e-12)
        fun clusters(values: List<Double>): List<Pair<Double, Int>> {
            val sorted = values.sorted()
            val res = mutableListOf<Pair<Double, Int>>()
            var i = 0
            while (i < sorted.size) {
                var j = i + 1
                var sum = sorted[i]
                while (j < sorted.size && sorted[j] - sorted[i] <= tol) { sum += sorted[j]; j++ }
                val cnt = j - i
                if (cnt >= EQ_MIN_TOUCHES) res += (sum / cnt) to cnt
                i = j
            }
            return res
        }
        clusters(window.map { it.high }).forEach { (p, n) ->
            // не дублируем PDH
            if (out.none { it.type == LevelType.PDH && abs(it.price - p) <= tol })
                out += SweepLevel(LevelType.EQH, p, false, todayStart, n)
        }
        clusters(window.map { it.low }).forEach { (p, n) ->
            if (out.none { it.type == LevelType.PDL && abs(it.price - p) <= tol })
                out += SweepLevel(LevelType.EQL, p, true, todayStart, n)
        }
        return out.sortedByDescending { it.type.priority }
    }
}

/**
 * R296 «ЧЕСТНОЕ РОЖДЕНИЕ»: машина вооружения уровня дозора.
 *
 * Корневая правда методологии R283: свип — это ПЕРЕХОД (прокол уровня,
 * наблюдаемый дозором), а не СОСТОЯНИЕ («цена находится за уровнем»).
 * Инцидент JASMYUSDT 04.10: свинг-кластер сентября 0.003851 при рынке
 * 0.005335 рождал ложный «свип» на первом тике после регистрации уровня
 * и перерождался каждые MAX_RETURN_WAIT_MS — насос отравы сигналов,
 * ячеек EV и ML-журнала (paper-вход 0.003851 при живой 0.005335 = −38%
 * фантома с рождения).
 *
 * Инвариант: уровень вооружён, только когда цена на ЧИСТОЙ стороне
 * (для хаёвого пула — не выше уровня, для лоёвого — не ниже). Событие
 * рождается лишь проколом ВООРУЖЁННОГО уровня. Уровень, нарушенный до
 * регистрации, молчит до возврата цены на чистую сторону (возврат и
 * перевооружает — «повторный прокол после возврата = новое событие», R283).
 * Плата за честность: прокол, случившийся ДО подключения дозора (рестарт
 * приложения / rotation вселенной), тиковый путь пропускает — истинный
 * экстремум до регистрации тикам недоступен; свежие свипы дублирует
 * свечной ScanSensor (прокол в свежем баре + закрытие на чистой стороне).
 */
internal object LevelArming {

    /**
     * Тик машины. [armed] — прошлое состояние (null — уровень видим впервые),
     * [pierced] — тик/опрос за уровнем, [hasActive] — событие уровня живо.
     * Возвращает новое состояние вооружения и разрешение на рождение.
     */
    fun tick(armed: Boolean?, pierced: Boolean, hasActive: Boolean): Pair<Boolean, Boolean> =
        when {
            !pierced -> true to false                 // чистая сторона → вооружён (даже если
                                                      // событие закрывается этим же тиком)
            hasActive -> (armed ?: false) to false    // событие живёт: рождения нет
            armed == true -> false to true            // наблюдаемый переход → рождение
            else -> false to false                    // нарушен до нас — молчим до возврата
        }
}

object SweepDetector {

    const val MIN_PIERCE_PCT = 0.0005        // минимальный прокол 0.05% (§6.3)
    const val VOL_MULT = 1.5                 // объём прокола ≥ 1.5× SMA20 (§6.3)
    const val WICK_MIN_PCT = 0.50            // фитиль ≥ 50% диапазона свечи (§6.3)
    const val FUNDING_CTX_MAX = 0.001        // |funding| < 0.1%/8h — контекст (§6.3)
    const val MAX_RETURN_WAIT_MS = 8L * 3_600_000L  // возврат позже 8ч — уровень отменён (горизонт Блока 1)

    /** ATR(14) по 1H-свечам (абсолютный). */
    fun atr(candles: List<Candle>, period: Int = 14): Double {
        if (candles.size < period + 1) return 0.0
        val tail = candles.takeLast(period + 1)
        var sum = 0.0
        for (i in 1 until tail.size) {
            val c = tail[i]; val p = tail[i - 1]
            sum += max(c.high - c.low,
                max(abs(c.high - p.close), abs(c.low - p.close)))
        }
        return sum / period
    }

    /** SMA объёма по последним [period] ЗАКРЫТЫМ свечам. */
    fun volSma(candles: List<Candle>, period: Int = 20): Double {
        if (candles.isEmpty()) return 0.0
        val tail = candles.takeLast(period)
        return tail.sumOf { it.volume } / tail.size
    }

    /**
     * Поиск ПОДТВЕРЖДЁННОГО свипа по закрытым 1H-свечам (§6.3, все условия):
     * прокол уровня ≥ 0.05%, объём ≥ 1.5× SMA20, фитиль ≥ 50% диапазона,
     * закрытие свечи прокола или одной из следующих вернулось за уровень.
     * Сканируются последние [lookbackBars] закрытых баров; возвращается
     * САМОЕ СВЕЖЕЕ подтверждённое событие (по времени возврата), либо null.
     * [funding] — текущая ставка финансирования (доля, 0.0001 = 0.01%).
     * [fundingCtxMax] — R379: порог контекстного гейта фандинга. Дефолт
     * FUNDING_CTX_MAX (0.1%/8ч, наследие 1H-доктрины на мажорах); путь Б1
     * передаёт свой (B1Charter.FUNDING_CTX_MAX_B1) — на манипулируемых
     * альтах funding ≥0.1% — норма, жёсткий гейт слепил датчик именно на
     * поле боя (событий 0). Квалификация фандинга — устав Б1 (В4/бонусы).
     */
    fun detectConfirmed1h(
        levels: List<SweepLevel>,
        candles1h: List<Candle>,   // только ЗАКРЫТЫЕ, старые первыми
        funding: Double,
        lookbackBars: Int = 10,
        barMs: Long = 3_600_000L,  // R120: длительность бара РАБОЧЕЙ серии (ТФ Б1 ≠ 1H)
        fundingCtxMax: Double = FUNDING_CTX_MAX,  // R379: см. выше
    ): SweepEvent? {
        if (levels.isEmpty() || candles1h.size < 25) return null
        if (abs(funding) >= fundingCtxMax) return null   // контекст: экстремальный фандинг — события нет
        var best: SweepEvent? = null
        val startIdx = max(20, candles1h.size - lookbackBars)
        for (i in startIdx until candles1h.size) {
            val c = candles1h[i]
            val smaV = volSma(candles1h.subList(0, i), 20)
            if (smaV <= 0) continue
            for (lvl in levels) {
                val ev = trySweepAt(levels, lvl, i, candles1h, smaV, barMs) ?: continue
                if (ev.confirmed && (best == null || ev.returnTimeMs > best.returnTimeMs)) best = ev
            }
        }
        return best
    }

    /**
     * Поиск НЕЗАВЕРШЁННОГО прокола (свип идёт прямо сейчас, возврата нет) —
     * фаза 1 фазовой машины (арминг S1 скальпера) и класс РАНО для Блока 1.
     * Проверяется последняя закрытая 1H-свеча и живой тик [lastPrice].
     */
    fun detectOpenPierce(
        levels: List<SweepLevel>,
        candles1h: List<Candle>,
        lastPrice: Double,
        nowMs: Long,
        funding: Double,
        barMs: Long = 3_600_000L,  // R120: длительность бара РАБОЧЕЙ серии (ТФ Б1 ≠ 1H)
        fundingCtxMax: Double = FUNDING_CTX_MAX,  // R379: путь Б1 передаёт свой порог
    ): SweepEvent? {
        if (levels.isEmpty() || candles1h.size < 25 || lastPrice <= 0) return null
        if (abs(funding) >= fundingCtxMax) return null
        val i = candles1h.lastIndex
        val c = candles1h[i]
        // прокол обязан быть свежим: текущий бар или предыдущий (R120: 2×бар ТФ)
        if (nowMs - c.startTime > 2L * barMs) return null
        val smaV = volSma(candles1h.subList(0, i), 20)
        if (smaV <= 0) return null
        var best: SweepEvent? = null
        for (lvl in levels) {
            val dir = if (lvl.isLow) SweepDir.DOWN else SweepDir.UP
            val pierced = if (dir == SweepDir.DOWN) {
                val minLow = min(c.low, lastPrice)
                minLow < lvl.price * (1.0 - MIN_PIERCE_PCT) && c.close >= lvl.price
            } else {
                val maxHigh = max(c.high, lastPrice)
                maxHigh > lvl.price * (1.0 + MIN_PIERCE_PCT) && c.close <= lvl.price
            }
            if (!pierced) continue
            val extremum = if (dir == SweepDir.DOWN) min(c.low, lastPrice) else max(c.high, lastPrice)
            val depthPct = abs(lvl.price - extremum) / lvl.price * 100.0
            val volRatio = c.volume / smaV
            val range = c.high - c.low
            val wick = if (dir == SweepDir.DOWN) min(c.open, c.close) - c.low
            else c.high - max(c.open, c.close)
            val wickPct = if (range > 0) (wick / range).coerceIn(0.0, 1.0) else 0.0
            val ev = SweepEvent(lvl, dir, extremum, c.startTime, c.volume, volRatio,
                wickPct, depthPct, returnTimeMs = 0L)
            if (best == null || ev.depthPct > best.depthPct) best = ev
        }
        return best
    }


    /** Внутренний разбор свечи [i] на предмет свипа уровня [lvl] (с возвратом).
     *  R120: [barMs] — длительность бара серии (метки возврата = close бара). */
    private fun trySweepAt(
        levels: List<SweepLevel>, lvl: SweepLevel, i: Int,
        candles: List<Candle>, smaV: Double, barMs: Long = 3_600_000L,
    ): SweepEvent? {
        val c = candles[i]
        val dir = if (lvl.isLow) SweepDir.DOWN else SweepDir.UP
        val pierced = if (dir == SweepDir.DOWN)
            c.low < lvl.price * (1.0 - MIN_PIERCE_PCT)
        else c.high > lvl.price * (1.0 + MIN_PIERCE_PCT)
        if (!pierced) return null
        // уровень обязан быть «вчерашним» относительно свечи прокола
        if (lvl.dayStartMs >= SweepLevels.dayStartMs(c.startTime) &&
            (lvl.type == LevelType.PDH || lvl.type == LevelType.PDL)) return null

        val volRatio = c.volume / smaV
        if (volRatio < VOL_MULT) return null
        val range = c.high - c.low
        if (range <= 0) return null
        val wick = if (dir == SweepDir.DOWN) min(c.open, c.close) - c.low
        else c.high - max(c.open, c.close)
        val wickPct = (wick / range).coerceIn(0.0, 1.0)
        if (wickPct < WICK_MIN_PCT) return null

        val extremum = if (dir == SweepDir.DOWN) c.low else c.high
        val depthPct = abs(lvl.price - extremum) / lvl.price * 100.0

        // Возврат: закрытие свечи прокола за уровнем ИЛИ одной из следующих
        // (≤ MAX_RETURN_WAIT; R120: на старшем ТФ — не меньше 2 баров ТФ, иначе
        // на 12H возврат следующим баром (12 ч) уже за горизонтом 8 ч)
        val returnWaitMs = max(MAX_RETURN_WAIT_MS, 2 * barMs)
        var returnMs = 0L
        if (if (dir == SweepDir.DOWN) c.close > lvl.price else c.close < lvl.price) {
            returnMs = c.startTime + barMs
        } else {
            var j = i + 1
            while (j < candles.size && candles[j].startTime - c.startTime <= returnWaitMs) {
                val n = candles[j]
                // экстремум выноса углубляется — фиксируем глубже
                if (dir == SweepDir.DOWN && n.close > lvl.price) { returnMs = n.startTime + barMs; break }
                if (dir == SweepDir.UP && n.close < lvl.price) { returnMs = n.startTime + barMs; break }
                j++
            }
        }
        if (returnMs == 0L) return null
        // уточняем экстремум выноса по барам до возврата
        var ext = extremum
        var k = i + 1
        while (k < candles.size && candles[k].startTime + barMs <= returnMs) {
            ext = if (dir == SweepDir.DOWN) min(ext, candles[k].low) else max(ext, candles[k].high)
            k++
        }
        val depthFinal = abs(lvl.price - ext) / lvl.price * 100.0
        return SweepEvent(lvl, dir, ext, c.startTime, c.volume, volRatio, wickPct,
            depthFinal, returnMs)
    }
}

/**
 * R78: только ЗАКРЫТЫЕ бары — Bybit v5 отдаёт ПОСЛЕДНИМ формирующийся
 * (незакрытый) бар; детекторы ТЗ работают исключительно по закрытым свечам
 * («пробой закрытием 1H», volRatio, фитили, ATR, «закрытия ТФ за уровнем»).
 * Бар, у которого startTime + barMs == nowMs, считается закрытым
 * (как в ScannerOrderEngine §6.6/§7.5).
 */
fun closedBarsOnly(candles: List<Candle>, barMs: Long, nowMs: Long): List<Candle> =
    candles.filter { it.startTime + barMs <= nowMs }

object SweepStats {

    const val MIN_SAMPLES = 5
    const val FALLBACK_P50_PCT = 1.2
    const val FALLBACK_P80_PCT = 2.5   // консервативный дефолт между BTC 1.9% и SOL 2.8% (§5.3)
    const val FALLBACK_P90_PCT = 4.0

    /** Перцентили глубин выносов по истории 1H (пересчёт ≤ 1 раза в сутки, §10). */
    /**
     * R121 (Д-7): barsPerDay — число баров суток у серии (1H=24, 4H=6, 12H=2):
     * гейт полноты дня «не меньше половины суток» вместо жёстких 12 баров —
     * для 4H/12H старый гейт был недостижим, статистика всегда уходила
     * в fallback-константы (1.2/2.5/4.0).
     */
    fun compute(candles1h: List<Candle>, nowMs: Long, barsPerDay: Int = 24): DepthStats {
        if (candles1h.size < 200) return fallback()
        val minDayBars = maxOf(1, barsPerDay / 2)
        val atr1h = SweepDetector.atr(candles1h)
        val depths = mutableListOf<Double>()
        // скользим по дням: уровни дня D строим из прошлых данных, свипы ищем в дне D
        val day0 = SweepLevels.dayStartMs(candles1h.first().startTime)
        val dayN = SweepLevels.dayStartMs(nowMs)
        var d = day0 + 86_400_000L
        while (d <= dayN) {
            val hist = candles1h.filter { it.startTime < d }
            val dayCandles = candles1h.filter { it.startTime in d until (d + 86_400_000L) }
            if (hist.size >= 30 && dayCandles.size >= minDayBars) {
                val lvls = SweepLevels.build(hist, d, atr1h)
                // для статистики считаем глубины выносов без гейта фандинга
                for (lvl in lvls) {
                    val dir = if (lvl.isLow) SweepDir.DOWN else SweepDir.UP
                    var pierced = false
                    var ext = lvl.price
                    for (c in dayCandles) {
                        val hit = if (dir == SweepDir.DOWN)
                            c.low < lvl.price * (1.0 - SweepDetector.MIN_PIERCE_PCT)
                        else c.high > lvl.price * (1.0 + SweepDetector.MIN_PIERCE_PCT)
                        if (hit) {
                            pierced = true
                            ext = if (dir == SweepDir.DOWN) min(ext, c.low) else max(ext, c.high)
                        }
                    }
                    if (pierced) depths += abs(lvl.price - ext) / lvl.price * 100.0
                }
            }
            d += 86_400_000L
        }
        if (depths.size < MIN_SAMPLES) return fallback(depths.size)
        // ATR% серии на момент расчёта (Н-4): atr выше уже посчитан
        val lastClose = candles1h.lastOrNull()?.close ?: 0.0
        val atrPctNow = if (lastClose > 0) atr1h / lastClose * 100.0 else 0.0
        val s = depths.sorted()
        fun pct(p: Double): Double {
            val idx = (p * (s.size - 1)).coerceIn(0.0, (s.size - 1).toDouble())
            val lo = idx.toInt(); val hi = min(lo + 1, s.size - 1)
            val f = idx - lo
            return s[lo] * (1 - f) + s[hi] * f
        }
        return DepthStats(s.size, pct(0.50), pct(0.80), pct(0.90), atrPctNow)
    }

    fun fallback(samples: Int = 0) =
        DepthStats(samples, FALLBACK_P50_PCT, FALLBACK_P80_PCT, FALLBACK_P90_PCT)
}
