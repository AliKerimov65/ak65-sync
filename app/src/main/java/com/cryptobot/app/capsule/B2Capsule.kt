package com.cryptobot.app.capsule

import android.content.Context
import com.cryptobot.app.bybit.BybitApi
import com.cryptobot.app.bybit.BybitEnv
import com.cryptobot.app.bybit.LivePriceFeed
import com.cryptobot.app.data.Candle
import com.cryptobot.app.data.Prefs
import com.cryptobot.app.data.Ticker
import com.cryptobot.app.engine.DirectionEngine
import com.cryptobot.app.engine.WalletMirror
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

/**
 * R396 «Б2-РЕВЕРС» — капсула Блока 2 перевернута с доктрины продолжения
 * на доктрину ФЕЙДА ложного выноса (корневое решение по замеру приёма
 * R281→R395: продолжение структурно убыточно — риск 2.5×ATR против потолка
 * ~1×ATR у среднего возврата; убыточные сделки Б2 — в точности прибыльные
 * сделки фейда: SNXX/ANT/TSLA падали на полный стоп после ретеста).
 *
 * ДОКТРИНА (та же сторона, что у Б1/Б4 — против сбора ликвидности):
 *   ДЕТЕКТОР (без изменений, он верно находит ликвидное событие):
 *     бар выноса b1: закрытие за Дончиан-36 (предыдущие бары), тело
 *     ≥1.0×ATR5m, объём ≥1.5×SMA20, ATR5m% ≥ p70/24ч и ≥ 0.25%.
 *   ПОДТВЕРЖДЕНИЕ ПРОВАЛА: следующий бар b0 закрылся обратно ВНУТРИ
 *     канала (для ап-выноса — ниже donHi) и не далее 0.5×ATR от границы
 *     (вход у края, не в середине канала).
 *   ВХОД: ПРОТИВ выноса, маркет по закрытию b0 (taker 0.055%).
 *   СТОП: за экстремум свипа + буфер 0.3×ATR (узкий, однозначная
 *     инвалидация); риск обязан быть 0.25%..2.0×ATR — иначе это не фейд.
 *   ЦЕЛИ: TP1 = 1R (фикс 50%, стоп в Б/У+комиссии), TP2 = противоположная
 *     граница канала Дончиана-36, вход только при RR до TP2 ≥ 2.
 *   Тайм-стоп 60 мин: возврат после ложного выноса обязан развиваться
 *     сразу; не развился — выходим без сожалений.
 *
 * БАЗА ДАННЫХ — как прежде (без мусора):
 *   D1 tickers("linear") — юнивёрс/цена/фандинг/метка списания/спред/BTC 24ч;
 *   D2 свои klines 5м ×340 баров (кэш до границы бара);
 *   D3 живая цена — снапшоты общего WebSocket (LivePriceFeed).
 *
 * СВОЙ журнал (кольцо 400). СВОЙ рубильник Prefs.b2cEnabled.
 * Настройки Ali: слоты 1..5 (Prefs.b2cMaxOpen); лимит депозита ручной
 * (Prefs.b2cDepositManualUsdt) или АВТО от кошелька (Prefs.b2cDepositAuto).
 * Риск на сделку 0.5% лимита депозита.
 *
 * Никаких связей: ScannerLoop, TwoBlockEngine, ScannerOrderEngine,
 * PositionAdvisor, RouterCore, AutoWatch к капсуле НЕ подключены.
 */
object B2Capsule {

    // ---- устав капсулы ----
    const val TF_MIN = 5
    const val BAR_MS = 300_000L
    const val BARS = 340                    // 14 разминка ATR + 288 окно + запас
    const val MIN_BARS = 320
    const val SCAN_OFFSET_MS = 7_000L       // проход через 7с после закрытия бара
    const val TICK_MS = 20_000L             // ведение позиций по WS-ценам
    const val UNIVERSE_N = 80               // топ поля боя по |24ч%|
    const val UNIVERSE_MIN_TURNOVER = 20_000_000.0   // пол ликвидности R282, USDT/24ч
    const val BODY_ATR = 1.0                // тело бара выноса ≥ 1.0×ATR5m
    const val VOL_MULT = 1.5                // объём выноса ≥ 1.5×SMA20 (SMA с баром)
    const val DON_N = 36                    // канал Дончиана-36 (3ч на 5м)
    const val VOL_WINDOW = 288              // окно перцентиля ATR% = 24ч
    const val VOL_PCTL = 70.0               // ATR5m% ≥ p70 (ликвидное событие)
    const val ATR_FLOOR_PCT = 0.25          // абсолютный пол ATR5m% (бета-гейт)
    // R396: геометрия фейда
    const val SWEEP_BUF_ATR = 0.3           // буфер стопа за экстремумом свипа
    const val RETURN_MAX_ATR = 0.5          // возврат не далее 0.5×ATR от границы
    const val RISK_MAX_ATR = 2.0            // риск шире 2×ATR — это прорыв, не фейд
    const val SL_MIN_PCT = 0.25             // пол дистанции стопа (антимикростоп)
    const val RR_MIN = 2.0                  // вход только при RR до TP2 ≥ 2
    const val TP1_FRAC = 0.5                // фикс 50% на 1R
    const val BE_FEES_PCT = 0.12            // Б/У = вход + комиссии круга (2×taker)
    const val TIME_STOP_MS = 60L * 60_000L  // тайм-стоп позиции (12×5м)
    const val FUNDING_SOFT = 0.0005         // |f| ≥ 0.05% против позиции — запрет (§7.2)
    const val CASCADE_BTC_DROP_PCT = -3.0   // BTC 24ч ≤ −3% — шорт запрещён (§7.6)
    const val SPREAD_TO_TP_MAX = 0.20       // спред > 20% ближней цели (1R) — нерентабельно
    const val FUNDING_PAUSE_MS = 5L * 60_000L  // пауза перед списанием фандинга против (R136)
    const val TAKER_FEE_PCT = 0.055         // вход маркетом и выходы — taker
    const val RISK_PCT = 0.5                // риск на сделку: 0.5% лимита депозита
    const val COOLDOWN_CLOSE_MS = 30L * 60_000L   // античёрн R212: после закрытия
    const val JOURNAL_CAP = 400
    const val DEPOSIT_DEF = 1000.0

    // R282: юнивёрс — ТОЛЬКО крипто-перпы (сток-токены/металлы структурно
    // не проходят пол беты — поток отказов и ноль сделок)
    private val NON_CRYPTO = setOf(
        "AAOIUSDT", "AMDSTOCKUSDT", "AVGOUSDT", "COINUSDT", "CRCLUSDT",
        "EWYUSDT", "GOOGLUSDT", "INTCUSDT", "METAUSDT", "MRVLUSDT",
        "MSFTUSDT", "NBISUSDT", "NVDAUSDT", "QQQUSDT", "SAMSUNGUSDT",
        "SKHYUSDT", "SKHYNIXUSDT", "SOXLUSDT", "STONKUSDT", "TQQQUSDT",
        "XAUUSDT", "XAGUSDT", "CLUSDT", "BTCPERP",
    )

    // ---- состояние ----
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile private var started = false
    @Volatile private var prefs: Prefs? = null

    /** Открытая позиция капсулы (paper, нетто-учёт taker-вход/taker-выход). */
    data class Position(
        val id: String, val symbol: String, val longSide: Boolean,
        val entry: Double, val sl: Double,
        val tp1: Double,              // 1R: фикс 50%
        val tp2: Double,              // противоположная граница канала
        val qty: Double,              // остаток объёма
        val initQty: Double,          // объём на входе (доля/статистика)
        val bornMs: Long, val riskPct: Double,
        val atrPct: Double,           // ATR5m% на входе (масштаб сетапа)
        val stage: Int,               // 0 = полный объём; 1 = после TP1 (стоп в Б/У)
        val realizedNet: Double,      // зафиксированное нетто (TP1)
    )

    // R386 «ДИЕТА»: общий инкрементальный кэш серий капсул (полный прогрев
    // 340 баров → далее догрузка 4 баров на границе бара, ~4 КБ вместо ~100)
    private val tfSeries = KlineSeriesCache(BARS, MIN_BARS, BAR_MS)
    private val cooldownUntil = HashMap<String, Long>()
    @Volatile private var nextScanAtMs = 0L

    @Volatile var positions: List<Position> = emptyList(); private set
    @Volatile var lastPassInfo: String = "ещё не было прохода"; private set
    @Volatile var todayNet: Double = 0.0; private set
    @Volatile var closedToday: Int = 0; private set
    @Volatile var winsToday: Int = 0; private set
    /** Снимок цен тикеров последнего прохода — живой PnL в UI вкладки Б2. */
    @Volatile var lastPrices: Map<String, Double> = emptyMap(); private set

    fun fmtP(v: Double): String = fmt(v)

    /** Эффективный лимит депозита: авто (кошелёк Bybit, свежий снимок) или ручной. */
    fun depositLimit(p: Prefs): Double {
        if (p.b2cDepositAuto) {
            val snap = WalletMirror.snap.value
            if (snap != null && snap.isFresh(System.currentTimeMillis()) && snap.equity > 0)
                return snap.equity
        }
        return p.b2cDepositManualUsdt.takeIf { it > 0 } ?: DEPOSIT_DEF
    }

    fun depositModeLabel(p: Prefs): String =
        if (p.b2cDepositAuto) {
            val snap = WalletMirror.snap.value
            if (snap != null && snap.isFresh(System.currentTimeMillis()) && snap.equity > 0)
                "авто · кошелёк Bybit"
            else "авто · кошелёк недоступен → ручной"
        } else "ручной"

    // ================= РУБИЛЬНИК / ЗАПУСК =================

    fun isEnabled(context: Context): Boolean = Prefs(context).b2cEnabled

    /** Единая точка запуска (CryptoBotApp). Идемпотентно. */
    fun ensureLoop(context: Context) {
        if (started) return
        started = true
        prefs = Prefs(context.applicationContext)
        restore()
        nextScanAtMs = System.currentTimeMillis() + 20_000L  // первый проход сразу
        // R384/R385: вся сетевая работа капсулы — трафик контура «Б2 · Капсула»
        scope.launch(com.cryptobot.app.data.TrafficMeter.asElement(
            com.cryptobot.app.data.TrafficMeter.B2P)) {
            while (true) {
                val p = prefs
                if (p != null && p.b2cEnabled) {
                    runCatching { tick(p) }.onFailure { e ->
                        log("ОШИБКА", "—", "тик упал: ${e.javaClass.simpleName}: ${e.message}")
                    }
                } else {
                    LivePriceFeed.setWanted("B2C", emptySet())
                }
                delay(TICK_MS)
            }
        }
    }

    // ================= ТИК: ведение + проход по границе бара =================

    private suspend fun tick(p: Prefs) {
        val now = System.currentTimeMillis()
        rollDay(p, now)
        // 1) ведение: стопы, TP1/Б/У, TP2, тайм-стопы — по ЖИВЫМ WS-ценам
        manage(now)
        // R386 «ДИЕТА WS»: лента подписана только на активные символы капсулы
        LivePriceFeed.setWanted("B2C", positions.map { it.symbol }.toSet())
        // 2) скан-проход — строго после закрытия 5м-бара (внутри бара закрытые
        //    свечи не меняются — опроса вхолостую нет)
        if (now >= nextScanAtMs) {
            runCatching { runPass(p, now) }.onFailure { e ->
                log("ОШИБКА", "—", "проход упал: ${e.javaClass.simpleName}: ${e.message}")
            }
            nextScanAtMs = (now / BAR_MS + 1) * BAR_MS + SCAN_OFFSET_MS
        }
    }

    // ---- R400: воронка отсева за сутки (телеметрия, на торговлю не влияет) ----
    // 1 тело+объём ок, 2 вынос Дончиан-36, 3 возврат+антидогон ок,
    // 4 p70/флор ок, 5 фандинг/BTC ок, 6 риск-коридор ок, 7 RR≥2 ок
    @Volatile private var funnel = IntArray(8)
    private fun bump(idx: Int) { funnel[idx] = funnel[idx] + 1 }

    private fun rollDay(p: Prefs, now: Long) {
        val dayKey = now / 86_400_000L
        if (p.b2cDayKey != dayKey) {
            p.b2cDayKey = dayKey
            todayNet = 0.0; closedToday = 0; winsToday = 0
            funnel = IntArray(8)
            persist(p)
        }
    }

    // ================= ДАТЧИК: проход после закрытия бара =================

    private suspend fun runPass(p: Prefs, now: Long) {
        val api = BybitApi("", "", BybitEnv.MAINNET)
        // D1: ОДИН вызов — вся вселенная (цена/фандинг/спред/оборот/BTC 24ч)
        val tickers = runCatching { api.tickers("linear") }.getOrElse { return }
        lastPrices = tickers.associate { it.symbol to it.lastPrice }
        val btc24hPct = (tickers.firstOrNull { it.symbol == "BTCUSDT" }
            ?.price24hPcnt ?: 0.0) * 100.0
        val maxOpen = p.b2cMaxOpen.coerceIn(1, 5)

        if (positions.size >= maxOpen) {
            lastPassInfo = "слоты заняты ${positions.size}/$maxOpen — скан пауза"
            return
        }
        // D2-юнивёрс: крипто-перпы с оборотом ≥20M, топ по |24ч%| — поле боя
        val universe = tickers.filter {
            it.symbol.endsWith("USDT") && it.symbol !in NON_CRYPTO &&
                it.turnover24h >= UNIVERSE_MIN_TURNOVER
        }.sortedByDescending { abs(it.price24hPcnt) }.take(UNIVERSE_N)
        // D3: живые цены — общий WebSocket; подписки ТОЛЬКО на активные
        // символы (позиции) — объявляются в tick() через setWanted (R386)

        var scanned = 0
        var born = 0
        for (t in universe) {
            if (positions.size >= maxOpen) break
            if (positions.any { it.symbol == t.symbol }) continue
            if ((cooldownUntil[t.symbol] ?: 0L) > now) continue
            scanned++
            val candles = klinesOf(api, t.symbol, now) ?: continue
            val plan = kernelDecide(t, candles, btc24hPct, now) ?: continue
            // R413 «ДИВИЗОР НАПРАВЛЕНИЯ»: вход только по согласию 1H/4H EMA20
            if (p.directionFilterEnabled) {
                val dir = DirectionEngine.direction(api, t.symbol, now)
                if (!DirectionEngine.allow(dir, plan.longSide)) {
                    log("ПРОПУСК", t.symbol,
                        "${if (plan.longSide) "ЛОНГ" else "ШОРТ"}-фейд запрещён " +
                            "надстройкой направления (R413): " +
                            DirectionEngine.dirText(dir))
                    continue
                }
            }
            openPosition(p, plan, now)
            born++
        }
        lastPassInfo = "вселенная ${universe.size}, просканировано $scanned, " +
            "новых входов $born, позиции ${positions.size} (слоты $maxOpen), " +
            "нетто дня ${fmtS(todayNet)}\nворонка дня: тело+объём ${funnel[1]} → " +
            "вынос ${funnel[2]} → возврат ${funnel[3]} → p70 ${funnel[4]} → " +
            "фандинг ${funnel[5]} → риск ${funnel[6]} → RR≥2 ${funnel[7]}"
    }

    /** D2: своя серия 5м ×340 — инкрементальный кэш (R386): прогрев полный,
     *  дальше 4 бара на границе бара; рассинхрон → перепрогрев. */
    private suspend fun klinesOf(api: BybitApi, symbol: String, now: Long): List<Candle>? =
        tfSeries.get(api, symbol, TF_MIN, now)

    // ================= МОЗГ: ФЕЙД ЛОЖНОГО ВЫНОСА (R396) =================

    data class Plan(val symbol: String, val longSide: Boolean, val entry: Double,
                    val sl: Double, val tp1: Double, val tp2: Double,
                    val riskPct: Double, val atrPct: Double, val rr: Double,
                    val why: String)

    /** ATR Уайлдера (14) СЕРИЕЙ — перцентильному окну нужна история ATR%
     *  (seed = среднее TR[1..14], далее (atr×13 + TR)/14). */
    internal fun atrSeriesWilder(c: List<Candle>, len: Int = 14): DoubleArray {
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

    /**
     * Решение по одному символу — ДВУХБАРНЫЙ паттерн на закрытых барах 5м:
     *   b1 (вынос): |тело| ≥ 1.0×ATR5m И объём ≥ 1.5×SMA20 (с баром) И
     *     закрытие ЗА границей Дончиана-36 предыдущих баров;
     *   b0 (возврат): закрытие обратно ВНУТРИ канала, не далее 0.5×ATR
     *     от границы.
     * Вход ПРОТИВ выноса маркетом по закрытию b0. Стоп за экстремум свипа
     * +0.3×ATR (риск 0.25%..2.0×ATR). TP1 = 1R, TP2 = противоположная
     * граница канала, RR до TP2 ≥ 2.
     * Гейты: ATR5m% ≥ p70 окна 288 баров; ATR5m% ≥ 0.25%; шорт при каскаде
     * BTC ≤ −3%/24ч запрещён; funding ±0.05% против — запрет; спред ≤ 20%
     * ближней цели; пауза 5 мин перед списанием фандинга против позиции.
     */
    internal fun kernelDecide(t: Ticker, c: List<Candle>, btc24hPct: Double,
                              now: Long): Plan? {
        val i = c.lastIndex   // b0 — последний ЗАКРЫТЫЙ бар (возврат)
        if (i < 14 + VOL_WINDOW + 1) return null
        val atr = atrSeriesWilder(c)
        val atrAbs = atr[i]
        if (atrAbs.isNaN() || atrAbs <= 0.0) return null
        val b0 = c[i]
        val b1 = c[i - 1]     // бар выноса (свип)
        val close = b0.close
        if (close <= 0.0) return null
        val atrPct = atrAbs / close * 100.0
        // перцентиль ATR%: доля окна баров до выноса ≤ текущего
        var below = 0; var cnt = 0
        for (j in i - 1 - VOL_WINDOW until i - 1) {
            val a = atr[j]
            if (a.isNaN() || a <= 0.0 || c[j].close <= 0.0) continue
            cnt++
            if (a / c[j].close * 100.0 <= atrPct) below++
        }
        if (cnt < VOL_WINDOW) return null   // окно обязано быть полным
        val volPctl = below * 100.0 / cnt
        // объёмное топливо бара выноса: SMA20 объёма С баром выноса
        var vSum = 0.0
        for (j in i - 20 until i) vSum += c[j].volume
        val vma = vSum / 20.0
        // тело выноса и Дончиан-36 баров ДО него
        val body = b1.close - b1.open
        if (body == 0.0) return null
        if (abs(body) < BODY_ATR * atrAbs) return null
        if (vma <= 0.0 || b1.volume < VOL_MULT * vma) return null
        bump(1)   // R400: тело+объём выноса ок
        var donHi = Double.NEGATIVE_INFINITY
        var donLo = Double.POSITIVE_INFINITY
        for (j in i - 1 - DON_N until i - 1) {
            if (c[j].high > donHi) donHi = c[j].high
            if (c[j].low < donLo) donLo = c[j].low
        }
        if (!donHi.isFinite() || !donLo.isFinite() || donLo <= 0.0 || donLo >= donHi)
            return null
        val sweepUp = b1.close > donHi
        val sweepDown = b1.close < donLo
        if (!sweepUp && !sweepDown) return null
        bump(2)   // R400: вынос Дончиан-36 состоялся
        // R396: вход ПРОТИВ выноса — фейд после подтверждённого провала
        val longSide = sweepDown
        val dir = if (longSide) 1.0 else -1.0
        val boundary = if (sweepUp) donHi else donLo
        val returned = if (sweepUp) b0.close < donHi else b0.close > donLo
        if (!returned) return null
        // анти-догон: возврат у края канала, иначе RR съеден
        if (abs(b0.close - boundary) > RETURN_MAX_ATR * atrAbs) return null
        bump(3)   // R400: возврат в канал без догона

        // ---- гейты авто-входа ----
        if (volPctl < VOL_PCTL) return null
        if (atrPct < ATR_FLOOR_PCT) return null
        bump(4)   // R400: p70/флор волатильности ок
        if (!longSide && btc24hPct <= CASCADE_BTC_DROP_PCT) return null
        if (!longSide && t.fundingRate <= -FUNDING_SOFT) return null
        if (longSide && t.fundingRate >= FUNDING_SOFT) return null
        bump(5)   // R400: фандинг/BTC гейты ок

        // ---- геометрия фейда ----
        val entry = close   // маркет по закрытию бара возврата (taker)
        val sl = if (sweepUp) b1.high + SWEEP_BUF_ATR * atrAbs
                 else b1.low - SWEEP_BUF_ATR * atrAbs
        val riskAbs = (sl - entry) * dir
        if (riskAbs <= 0.0) return null
        val riskPct = riskAbs / entry * 100.0
        if (riskPct < SL_MIN_PCT) return null
        if (riskAbs > RISK_MAX_ATR * atrAbs) return null
        bump(6)   // R400: риск-коридор ок
        val tp1 = entry + dir * riskAbs                    // 1R: фикс 50% + Б/У
        val tp2 = if (longSide) donHi else donLo           // противоположная граница
        val rr = (tp2 - entry) * dir / riskAbs
        if (rr < RR_MIN) return null
        bump(7)   // R400: RR≥2 до противоположной границы ок
        // спред > 20% ближней цели (1R) — нерентабельно (R136)
        if (t.spreadPct > 0 && t.spreadPct > SPREAD_TO_TP_MAX * riskPct) return null
        // R136: пауза входа за 5 мин до списания фандинга, направленного против
        val ft = t.nextFundingTime
        if (ft > 0 && ft - now in 0..FUNDING_PAUSE_MS) {
            val against = (longSide && t.fundingRate > 0) || (!longSide && t.fundingRate < 0)
            if (against) return null
        }

        val sideRu = if (longSide) "ЛОНГ-фейд" else "ШОРТ-фейд"
        return Plan(t.symbol, longSide, entry, sl, tp1, tp2, riskPct, atrPct, rr,
            "$sideRu: ложный вынос Дончиан-36 ${fmt(boundary)} — тело " +
                "${"%.1f".format(abs(body) / atrAbs)}×ATR5m, объём " +
                "×${"%.1f".format(b1.volume / vma)}, ATR5m% ${"%.3f".format(atrPct)} " +
                "(p${"%.0f".format(volPctl)}/24ч) · возврат в канал, стоп за " +
                "экстремум ${fmt(if (sweepUp) b1.high else b1.low)}, " +
                "цель ${fmt(tp2)} (RR ${"%.1f".format(rr)})")
    }

    // ================= ИСПОЛНИТЕЛЬ (paper) =================

    private fun openPosition(p: Prefs, plan: Plan, now: Long) {
        // R391 «АНТИ-ДУБЛЬ»: слот «монета|направление» занят другой капсулой
        if (!CapsuleExposure.tryAcquire("B2", plan.symbol, plan.longSide)) {
            log("ПРОПУСК", plan.symbol,
                "${if (plan.longSide) "ЛОНГ" else "ШОРТ"} не открыт: монета занята " +
                    "капсулой ${CapsuleExposure.holder(plan.symbol, plan.longSide) ?: "?"} " +
                    "(R391 анти-дубль)")
            return
        }
        val deposit = depositLimit(p)
        val riskUsdt = deposit * RISK_PCT / 100.0
        val qty = riskUsdt / (plan.riskPct / 100.0) / plan.entry
        val id = "b2c-" + now.toString(36) + "-" + (100..999).random()
        positions = positions + Position(id, plan.symbol, plan.longSide, plan.entry,
            plan.sl, plan.tp1, plan.tp2, qty, qty, now, plan.riskPct, plan.atrPct,
            stage = 0, realizedNet = 0.0)
        log("ВХОД", plan.symbol,
            "${if (plan.longSide) "ЛОНГ" else "ШОРТ"} маркет @ ${fmt(plan.entry)} " +
                "(taker) · SL ${fmt(plan.sl)} (${"%.2f".format(plan.riskPct)}%) · " +
                "TP1 ${fmt(plan.tp1)} (1R, 50%) · TP2 ${fmt(plan.tp2)} " +
                "(RR ${"%.1f".format(plan.rr)}) · риск " +
                "${"%.2f".format(riskUsdt)} USDT (${"%.0f".format(deposit)}×0.5%) — " +
                plan.why)
        persist(p)
    }

    /** Ведение по живым WS-ценам (ноль REST): стоп, TP1 (50% + Б/У), TP2,
     *  тайм-стоп. Цена символа — LivePriceFeed; если WS молчит, пропуск тика. */
    private fun manage(now: Long) {
        val p = prefs ?: return
        if (positions.isEmpty()) return
        var dirty = false
        val kept = ArrayList<Position>()
        for (pos in positions) {
            val price = LivePriceFeed.priceIfFresh(pos.symbol)
            if (price <= 0) { kept += pos; continue }
            val dir = if (pos.longSide) 1.0 else -1.0
            when {
                // стоп (тейкер); после TP1 — это Б/У+комиссии
                (price - pos.sl) * dir <= 0 ->
                    closePosition(p, pos, if (pos.stage == 0) "СТОП" else "Б/У", pos.sl, now)
                // тайм-стоп 60 мин маркетом: возврат обязан развиваться сразу
                now - pos.bornMs >= TIME_STOP_MS ->
                    closePosition(p, pos, "ТАЙМ-СТОП", price, now)
                // TP1 = 1R: фикс 50% тейкером, стоп остатка в Б/У+комиссии
                pos.stage == 0 && pos.tp1 > 0 && (price - pos.tp1) * dir >= 0 -> {
                    val partQty = pos.initQty * TP1_FRAC
                    val legNet = legNetQty(pos.longSide, pos.entry, pos.tp1, partQty)
                    val be = pos.entry * (1.0 + dir * BE_FEES_PCT / 100.0)
                    val cur = pos.copy(qty = pos.initQty - partQty, sl = be, stage = 1,
                        realizedNet = pos.realizedNet + legNet)
                    CapsuleCum.recordTp(p, "B2", 1)
                    log("ТП1", pos.symbol,
                        "1R взят @ ${fmt(pos.tp1)} — фикс 50% " +
                            "(${fmtS(legNet)} USDT), стоп остатка в Б/У ${fmt(be)}, " +
                            "цель TP2 ${fmt(pos.tp2)}")
                    kept += cur; dirty = true
                }
                // TP2: противоположная граница канала
                pos.stage == 1 && pos.tp2 > 0 && (price - pos.tp2) * dir >= 0 ->
                    closePosition(p, pos, "ТП2", pos.tp2, now)
                else -> kept += pos
            }
        }
        positions = kept
        if (dirty) persist(p)
    }

    private fun closePosition(p: Prefs, pos: Position, tag: String, exit: Double, now: Long) {
        val net = pos.realizedNet + legNetQty(pos.longSide, pos.entry, exit, pos.qty)
        todayNet += net
        closedToday++
        if (net > 0) winsToday++
        CapsuleCum.recordClose(p, "B2", pos.symbol, net, now)
        CapsuleExposure.release("B2", pos.symbol, pos.longSide)
        cooldownUntil[pos.symbol] = now + COOLDOWN_CLOSE_MS
        positions = positions.filter { it.id != pos.id }
        log(tag, pos.symbol,
            "${if (pos.longSide) "ЛОНГ" else "ШОРТ"} закрыт @ ${fmt(exit)} → " +
                "нетто ${fmtS(net)} USDT (жизнь ${(now - pos.bornMs) / 60_000} мин, " +
                "риск был ${"%.2f".format(pos.riskPct)}%)")
        persist(p)
    }

    /** Нетто части сделки: вход и выход taker — консервативный учёт. */
    private fun legNetQty(longSide: Boolean, entry: Double, exit: Double,
                          qty: Double): Double {
        val dir = if (longSide) 1.0 else -1.0
        val gross = (exit - entry) * dir * qty
        val fees = qty * (entry + exit) * TAKER_FEE_PCT / 100.0
        return gross - fees
    }

    /** R407: ручное закрытие позиции из карточки монеты (маркет, taker).
     *  Возвращает false, если нет живой цены символа. */
    fun manualClose(p: Prefs, positionId: String): Boolean {
        val pos = positions.firstOrNull { it.id == positionId } ?: return false
        val price = LivePriceFeed.priceIfFresh(pos.symbol).takeIf { it > 0 }
            ?: return false
        closePosition(p, pos, "РУЧНОЕ", price, System.currentTimeMillis())
        return true
    }

    // ================= ЖУРНАЛ (своё кольцо) =================

    private fun log(kind: String, symbol: String, text: String) {
        val p = prefs ?: return
        val arr = runCatching { JSONArray(p.b2cJournal) }.getOrElse { JSONArray() }
        val o = JSONObject()
        o.put("ts", System.currentTimeMillis()); o.put("k", kind)
        o.put("s", symbol); o.put("t", text)
        arr.put(o)
        while (arr.length() > JOURNAL_CAP) arr.remove(0)
        p.b2cJournal = arr.toString()
    }

    fun journal(): List<String> {
        val p = prefs ?: return emptyList()
        val arr = runCatching { JSONArray(p.b2cJournal) }.getOrElse { return emptyList() }
        val out = ArrayList<String>()
        val f = java.text.SimpleDateFormat("dd.MM HH:mm:ss", java.util.Locale.US)
        for (i in arr.length() - 1 downTo 0) {
            val o = arr.optJSONObject(i) ?: continue
            out.add("${f.format(java.util.Date(o.optLong("ts")))} | ${o.optString("k")} | " +
                "${o.optString("s")} | ${o.optString("t")}")
        }
        return out
    }

    // ================= СТОЙКОСТЬ =================

    private fun persist(p: Prefs) {
        val arr = JSONArray()
        for (x in positions) {
            val o = JSONObject()
            o.put("id", x.id); o.put("s", x.symbol); o.put("l", x.longSide)
            o.put("e", x.entry); o.put("sl", x.sl)
            o.put("t1", x.tp1); o.put("t2", x.tp2)
            o.put("q", x.qty); o.put("q0", x.initQty)
            o.put("b", x.bornMs); o.put("rp", x.riskPct)
            o.put("ap", x.atrPct)
            o.put("st", x.stage); o.put("rn", x.realizedNet)
            arr.put(o)
        }
        p.b2cPositions = arr.toString()
        p.b2cPending = "[]"   // R396: заявок больше нет — наследие стёрто
        p.b2cTodayNet = todayNet
        p.b2cClosedToday = closedToday
        p.b2cWinsToday = winsToday
    }

    private fun restore() {
        val p = prefs ?: return
        val arr = runCatching { JSONArray(p.b2cPositions) }.getOrElse { JSONArray() }
        val pos = ArrayList<Position>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val legacy = !o.has("t1")   // позиции эпохи трала: без лестницы TP
            pos += Position(o.optString("id"), o.optString("s"), o.optBoolean("l", true),
                o.optDouble("e"), o.optDouble("sl"),
                o.optDouble("t1"), o.optDouble("t2"),
                o.optDouble("q"), o.optDouble("q0", o.optDouble("q")),
                o.optLong("b"), o.optDouble("rp"),
                o.optDouble("ap").takeIf { it > 0 }
                    ?: (o.optDouble("rp") / 2.5).takeIf { it > 0 } ?: ATR_FLOOR_PCT,
                // наследие ведём только стопом/тайм-стопом (stage=1 без целей)
                o.optInt("st", if (legacy) 1 else 0),
                o.optDouble("rn"))
        }
        positions = pos
        // заявки эпохи ретеста не воскрешаем (b2cPending игнорируется и стирается)
        todayNet = p.b2cTodayNet
        closedToday = p.b2cClosedToday
        winsToday = p.b2cWinsToday
        // R391: перерегистрация занятых слотов после рестарта
        pos.forEach { CapsuleExposure.rehydrate("B2", it.symbol, it.longSide) }
    }

    private fun fmt(v: Double): String {
        val a = abs(v)
        val d = when { a >= 100 -> 2; a >= 1 -> 4; a >= 0.01 -> 6; else -> 8 }
        return "%.${d}f".format(v)
    }
    private fun fmtS(v: Double): String = (if (v >= 0) "+" else "") + "%.2f".format(v)
}
