package com.cryptobot.app.capsule

import android.content.Context
import com.cryptobot.app.bybit.BybitApi
import com.cryptobot.app.bybit.BybitEnv
import com.cryptobot.app.data.Candle
import com.cryptobot.app.data.Prefs
import com.cryptobot.app.data.PrefsAndroid
import com.cryptobot.app.data.Ticker
import com.cryptobot.app.engine.DirectionEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * R382 «Б1-КАПСУЛА» + Б1-4 «ЗЕРКАЛЬНЫЙ СНАЙПЕР» (устав Ali 16.12).
 *
 * СВОЙ датчик: только нужные данные — 15m klines, тикер (цена/фандинг/спред/
 * оборот), ATR, SMA объёма, свои уровни. Ничего лишнего не собирается.
 * СВОЙ мозг: свип → геометрия → вход/SL/TP (доктрина СНАЙПЕР, теперь
 * двусторонняя: сетап строится по стороне согласия R413).
 * СВОЙ исполнитель: свои paper-ордера, свой учёт нетто (тейкер×2).
 * СВОЙ журнал: своё кольцо, без чужих записей.
 * СВОЙ рубильник: Prefs.b1CapsuleEnabled — OFF = нет проходов вообще.
 *
 * Никаких связей: ScannerLoop, TwoBlockEngine, ScannerOrderEngine,
 * PositionAdvisor/AdvisorPowers, RouterCore, AutoWatch — к капсуле НЕ
 * подключены и вызываться не могут.
 *
 * Доктрина СНАЙПЕР (единственный измеренный плюсовой карман, прогон ZETA
 * 09.12): торгуем ТОЛЬКО глубокий свип равных лоу с возвратом за уровень —
 * наблюдаемый факт, не гадание. Б1-4 дополняет её зеркалом: при согласии
 * ШОРТ (1H+4H ниже EMA20) тот же факт торгуется вниз — свип равных хаёв
 * с возвратом под уровень, пул — ближайший кластер равных лоу под входом.
 * Раньше контур был железно лонговым и в медвежьем режиме молчал неделями
 * (журнал: 0 входов 13.12–16.12 при живом детекторе направления).
 * Режимный зонтик BTC/ETH: разнобой монеты при чётком зонтике → сторона
 * зонтика; согласие монеты против зонтика → стоять.
 * Пол риска отсекает микро-стопы (урок vc375: риск 0.04% < тейкер-круг
 * 0.11% = гарантированный слив; Б1-4 добавил пол спреда — урок ZETA 12.12:
 * SL 0,39% сожран спредом, жизнь 0 мин). Гейт RR≥3 к пулу оставляет только
 * сетапы класса «WIN ZETA» (RR 3.15).
 */
object B1Capsule {

    // ---- устав капсулы (все константы — здесь, единый источник) ----
    const val TF_MIN = 15                 // рабочий ТФ (доктрина R378)
    const val BARS = 300                  // глубина своей серии
    const val MIN_BARS = 200
    const val KLINE_TTL_MS = 180_000L     // TTL кэша своих klines
    const val PASS_MS = 60_000L           // период прохода
    const val UNIVERSE_N = 30             // своя вселенная: топ-30 поля боя
    const val UNIVERSE_MIN_TURNOVER = 5_000_000.0   // пол ликвидности, USDT/24ч
    const val ATR_N = 14
    const val VOL_SMA = 20
    const val VOL_MULT = 1.5              // объём свип-бара ≥ 1.5×SMA20
    const val SL_BUF_ATR = 0.3            // буфер стопа за экстремумом (устав R377)
    const val RISK_FLOOR_ATR = 0.3        // пол риска №1: ≥ 0.3×ATR
    const val RISK_FLOOR_FEE_MULT = 3.0   // пол риска №2: ≥ 3× тейкер-круг
    const val RISK_FLOOR_SPREAD_MULT = 2.0 // Б1-4 пол риска №3: ≥ 2× спред стакана
    const val TAKER_FEE_PCT = 0.055       // тейкер, % (вход и выход — маркет)
    const val RR_POOL_MIN = 3.0           // СНАЙПЕР: RR до пула ≥ 3, иначе нет сделки
    const val EQ_TOL_ATR = 0.15           // толеранс кластера равных лоу/хаёв (R393)
    const val POOL_OUTLIER_ATR = 3.0      // R393: фолбэк-пул — отброс high > медиана+K×ATR
    const val EQ_TOUCHES = 2              // минимум касаний уровня
    const val LEVEL_AGE_BARS = 3          // последнее касание старше N баров до свипа
    const val SWEEP_DEPTH_MIN_ATR = 0.3   // глубина прокола уровня ≥ 0.3×ATR
    const val CHASE_ATR = 0.5             // ушла от закрытия возврата > 0.5×ATR — погони нет
    const val FUNDING_MAX = 0.005         // контекст фандинга Б1 (R379), доля
    const val COOLDOWN_MS = 4L * 3600_000L
    const val MAX_POSITIONS = 3
    const val RISK_PCT = 1.0              // % SIM-эквити на сделку
    const val TP1_R = 1.0                 // TP1 = 1R, 50%
    const val TP1_FRAC = 0.5
    const val JOURNAL_CAP = 400
    const val HEARTBEAT_MS = 5L * 60_000L   // vc412: «СКАН» в журнал не чаще раза в 5 мин
    const val SKIP_LOG_TTL_MS = 10L * 60_000L // Б1-4: «ПРОПУСК» по символу — не чаще раза в 10 мин
    const val SIM_EQUITY_DEF = 1000.0

    // ---- состояние ----
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()
    @Volatile private var started = false
    @Volatile private var prefs: Prefs? = null

    data class Position(
        val id: String, val symbol: String, val entry: Double, val sl: Double,
        val tp1: Double, val tp2: Double, val qty: Double, val fracLeft: Double,
        val stage: Int,              // 0 — до TP1, 1 — после TP1 (стоп BE+fees)
        val bornMs: Long, val level: Double, val riskPct: Double,
        val realized: Double,        // нетто, зафиксированное ступенями
        val long: Boolean = true,    // Б1-4: сторона сделки (лонг/шорт-зеркало)
    )

    // R386 «ДИЕТА»: общий инкрементальный кэш серий капсул (прогрев 300 баров
    // → догрузка 4 баров по TTL 3 мин; keepForming — детектору нужен текущий бар)
    private val tfSeries = KlineSeriesCache(BARS, MIN_BARS, KLINE_TTL_MS,
        keepForming = true)
    private val cooldownUntil = HashMap<String, Long>()
    private val skipLogUntil = HashMap<String, Long>()   // Б1-4: троттлинг «ПРОПУСК»

    @Volatile var positions: List<Position> = emptyList(); private set
    @Volatile var lastPassInfo: String = "ещё не было прохода"; private set
    @Volatile var todayNet: Double = 0.0; private set
    @Volatile var closedToday: Int = 0; private set
    /** Снимок цен тикеров последнего прохода — живой PnL в UI вкладки Б1. */
    @Volatile var lastPrices: Map<String, Double> = emptyMap(); private set
    @Volatile private var lastHeartbeatMs = 0L
    @Volatile private var lastDayKey = ""   // Б1-4: сброс счётчиков по смене суток

    /** Формат цены для UI капсулы (тот же шаг знаков, что в журнале). */
    fun fmtP(v: Double): String = fmt(v)

    // ================= РУБИЛЬНИК / ЗАПУСК =================

    fun isEnabled(context: Context): Boolean = PrefsAndroid.from(context).b1CapsuleEnabled

    /** Единая точка запуска (CryptoBotApp). Идемпотентно. */
    fun ensureLoop(context: Context) {
        if (started) return
        started = true
        prefs = PrefsAndroid.from(context.applicationContext)
        restore()
        // R384: вся сетевая работа петли капсулы — трафик контура «Б1 · Капсула»
        scope.launch(com.cryptobot.app.data.TrafficMeter.asElement(
            com.cryptobot.app.data.TrafficMeter.B1C)) {
            while (true) {
                val p = prefs
                if (p != null && p.b1CapsuleEnabled) {
                    runCatching { runPass(p) }.onFailure { e ->
                        log("ОШИБКА", "—", "проход упал: ${e.javaClass.simpleName}: ${e.message}")
                    }
                }
                delay(PASS_MS)
            }
        }
    }

    // ================= ПРОХОД =================

    private suspend fun runPass(p: Prefs) {
        val now = System.currentTimeMillis()
        // Б1-4: счётчики дня сбрасываются по смене суток (дефект D1: копились
        // с первого запуска — heartbeat показывал «закрыто сегодня 12» неделю)
        val dayKey = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US)
            .format(java.util.Date(now))
        if (dayKey != lastDayKey) {
            lastDayKey = dayKey
            if (todayNet != 0.0 || closedToday != 0) {
                todayNet = 0.0; closedToday = 0; persist()
            }
        }
        val api = BybitApi("", "", BybitEnv.MAINNET)
        // ДАТЧИК: один вызов — вся вселенная (цена/фандинг/спред/оборот)
        val tickers = runCatching { api.tickers() }.getOrElse { return }
        val bySymbol = tickers.associateBy { it.symbol }
        lastPrices = tickers.associate { it.symbol to it.lastPrice }

        // 1) ведение открытых позиций (свой исполнитель)
        managePositions(tickers, now)

        // 2) своя вселенная: поле боя — ликвидные movers (свой отбор, без мусора)
        val maxOpen = p.b1cMaxOpen   // R389: лимит из карточки настроек Б1
        if (positions.size >= maxOpen) {
            lastPassInfo = "позиций ${positions.size}/$maxOpen — скан пауза"
            heartbeat(p, now)
            return
        }
        val universe = tickers.filter { it.turnover24h >= UNIVERSE_MIN_TURNOVER }
            .sortedByDescending { abs(it.price24hPcnt) }
            .take(UNIVERSE_N)

        // Б1-4: режимный зонтик BTC/ETH — считается ОДИН раз на проход.
        // Разнобой монеты при чётком зонтике → сторона зонтика; согласие
        // монеты против зонтика → стоять.
        val umbrella = if (p.directionFilterEnabled) {
            val ub = DirectionEngine.direction(api, "BTCUSDT", now)
            val ue = DirectionEngine.direction(api, "ETHUSDT", now)
            if (ub == ue) ub else null
        } else null

        var scanned = 0
        for (t in universe) {
            if (positions.size >= maxOpen) break
            if (positions.any { it.symbol == t.symbol }) continue
            if ((cooldownUntil[t.symbol] ?: 0L) > now) continue
            scanned++
            // R413 + Б1-4 «ДИВИЗОР НАПРАВЛЕНИЯ»: сторона сетапа = сторона
            // согласия 1H/4H EMA20, усиленная зонтиком BTC/ETH. dir=null —
            // fail-open (сторона зонтика, без зонтика — лонг как раньше).
            var longSide = true
            var dirBlockedText: String? = null
            if (p.directionFilterEnabled) {
                val dir = DirectionEngine.direction(api, t.symbol, now)
                val eff = when {
                    dir == null -> umbrella          // fail-open: зонтик или null
                    umbrella == null -> dir          // зонтика нет — как раньше
                    dir == 0 -> umbrella             // разнобой монеты → зонтик
                    dir == umbrella -> dir
                    else -> 0                        // конфликт: жёсткий стоп
                }
                when (eff) {
                    null, 1 -> longSide = true
                    -1 -> longSide = false
                    else -> dirBlockedText =
                        "вход запрещён надстройкой направления (R413+Б1-4): " +
                        "конфликт монеты с зонтиком BTC/ETH " +
                        "(${DirectionEngine.dirText(dir)})"
                }
            }
            val candles = klinesOf(api, t.symbol, now) ?: continue
            val plan = kernelDecide(t, candles, now, longSide) ?: continue
            // «ПРОПУСК» логируем ТОЛЬКО при реальном сетапе (дефект D2:
            // без троттлинга одна монета забивала кольцо журнала)
            if (dirBlockedText != null) {
                logSkipThrottled(t.symbol, now, "ПРОПУСК", dirBlockedText)
                continue
            }
            openPosition(p, plan, now)
        }
        lastPassInfo = "вселенная ${universe.size}, просканировано $scanned, " +
            "позиций ${positions.size}/$maxOpen, нетто дня ${fmtS(todayNet)}"
        heartbeat(p, now)
    }

    /** Б1-4: «ПРОПУСК» по символу — не чаще одной записи в SKIP_LOG_TTL_MS. */
    private fun logSkipThrottled(symbol: String, now: Long, kind: String, text: String) {
        if ((skipLogUntil[symbol] ?: 0L) > now) return
        skipLogUntil[symbol] = now + SKIP_LOG_TTL_MS
        log(kind, symbol, text)
    }

    /** vc412: агрегированный heartbeat «СКАН» — ноль сделок диагностируем из журнала. */
    private fun heartbeat(p: Prefs, now: Long) {
        if (now - lastHeartbeatMs < HEARTBEAT_MS) return
        lastHeartbeatMs = now
        log("СКАН", "—",
            "поз ${positions.size}/${p.b1cMaxOpen} · закрыто сегодня $closedToday · " +
                "нетто ${fmtS(todayNet)}")
    }

    private suspend fun klinesOf(api: BybitApi, symbol: String, now: Long): List<Candle>? =
        tfSeries.get(api, symbol, TF_MIN, now)

    // ================= МОЗГ (СНАЙПЕР + зеркало Б1-4) =================

    data class Plan(val symbol: String, val entry: Double, val sl: Double,
                    val tp1: Double, val tp2: Double, val level: Double,
                    val riskPct: Double, val rrPool: Double, val why: String,
                    val long: Boolean = true)

    /** Решение по одному символу. Только наблюдаемые факты последнего ЗАКРЫТОГО бара. */
    internal fun kernelDecide(t: Ticker, candles: List<Candle>, now: Long,
                              longSide: Boolean = true): Plan? {
        // klines Bybit: newest-first → приводим к хронологии
        val cs = candles.sortedBy { it.startTime }
        if (cs.size < MIN_BARS) return null
        val price = t.lastPrice
        if (price <= 0) return null
        if (abs(t.fundingRate) > FUNDING_MAX) return null

        val atr = atr(cs, ATR_N)
        if (atr <= 0) return null

        // последний ЗАКРЫТЫЙ бар — свип-кандидат
        val bar = cs[cs.size - 2]
        val prior = cs.subList(0, cs.size - 2)

        // свип-уровень и пул — по стороне сетапа (Б1-4 зеркало)
        val level: Double
        val pool: Double
        val poolKind: String
        if (longSide) {
            // ЛОНГ (доктрина R382): свип равных лоу с возвратом вверх
            level = eqLevel(prior, atr, cs.size - 2) ?: return null
            if (bar.low >= level) return null
            val depth = (level - bar.low) / atr
            if (depth < SWEEP_DEPTH_MIN_ATR) return null
            if (bar.close <= level) return null
        } else {
            // ШОРТ (Б1-4 зеркало): свип равных хаёв с возвратом вниз
            level = eqHighLevel(prior, atr, cs.size - 2) ?: return null
            if (bar.high <= level) return null
            val depth = (bar.high - level) / atr
            if (depth < SWEEP_DEPTH_MIN_ATR) return null
            if (bar.close >= level) return null
        }
        // факт 3: объём — общий для обеих сторон
        val volSma = prior.takeLast(VOL_SMA).map { it.volume }.average()
        if (volSma <= 0 || bar.volume < VOL_MULT * volSma) return null

        // геометрия от ФАКТИЧЕСКОЙ цены (вход маркет)
        val entry = price
        // погони нет: цена ушла от закрытия бара возврата > CHASE_ATR — сетап съеден
        if (longSide && entry - bar.close > CHASE_ATR * atr) return null
        if (!longSide && bar.close - entry > CHASE_ATR * atr) return null
        val sl = if (longSide) bar.low - SL_BUF_ATR * atr
                 else bar.high + SL_BUF_ATR * atr
        val riskAbs = if (longSide) entry - sl else sl - entry
        if (riskAbs <= 0) return null
        // ПОЛ РИСКА (урок vc375 + Б1-4): ≥ 0.3×ATR И ≥ 3× тейкер-круг И ≥ 2× спред.
        // Спред-пол — урок ZETA 12.12: SL 0,39% сожран спредом, жизнь 0 минут.
        val feeRtAbs = entry * 2.0 * TAKER_FEE_PCT / 100.0
        val spreadAbs = entry * max(t.spreadPct, 0.0) / 100.0
        val riskFloor = max(RISK_FLOOR_ATR * atr,
            max(RISK_FLOOR_FEE_MULT * feeRtAbs, RISK_FLOOR_SPREAD_MULT * spreadAbs))
        if (riskAbs < riskFloor) return null

        if (longSide) {
            // R393 «ДОКТРИННЫЙ ПУЛ»: противоположная ликвидность = БЛИЖАЙШИЙ
            // кластер равных хаёв (EQH) над входом. Одиночный битый принт/дикий
            // фитиль кластер ≥EQ_TOUCHES касаний образовать не может — яд
            // исключён самой геометрией (инцидент ZETAUSDT: TP2 0.125 = 291%).
            val eqh = eqhPool(prior, atr, cs.size - 2, entry)
            val highs100 = prior.takeLast(100).map { it.high }
            val med = highs100.sorted()[highs100.size / 2]
            val poolMax = highs100.filter { it <= med + POOL_OUTLIER_ATR * atr }
                .maxOrNull()
            when {
                eqh != null -> { pool = eqh; poolKind = "EQH" }
                poolMax != null && poolMax > entry -> {
                    pool = poolMax; poolKind = "макс окна (робаст.)" }
                else -> return null
            }
            if (pool <= entry) return null
        } else {
            // Б1-4 шорт-пул: ближайший кластер равных лоу ПОД входом.
            // Зеркало R393: одиночный прокол кластер не образует.
            val eql = eqPoolBelow(prior, atr, cs.size - 2, entry)
            val lows100 = prior.takeLast(100).map { it.low }
            val med = lows100.sorted()[lows100.size / 2]
            val poolMin = lows100.filter { it >= med - POOL_OUTLIER_ATR * atr }
                .minOrNull()
            when {
                eql != null -> { pool = eql; poolKind = "EQL" }
                poolMin != null && poolMin < entry -> {
                    pool = poolMin; poolKind = "мин окна (робаст.)" }
                else -> return null
            }
            if (pool >= entry) return null
        }
        val rrPool = (if (longSide) pool - entry else entry - pool) / riskAbs
        if (rrPool < RR_POOL_MIN) return null   // СНАЙПЕР: только RR≥3

        val tp1 = if (longSide) entry + TP1_R * riskAbs else entry - TP1_R * riskAbs
        val riskPct = riskAbs / entry * 100.0
        return Plan(t.symbol, entry, sl, tp1, pool, level, riskPct, rrPool,
            "свип ${if (longSide) "EQL" else "EQH"} ${fmt(level)} глубиной " +
                "${"%.1f".format((if (longSide) level - bar.low else bar.high - level) / atr)}×ATR, " +
                "объём ${"%.1f".format(bar.volume / volSma)}×SMA, возврат закрытием ${fmt(bar.close)}" +
                " · пул $poolKind ${fmt(pool)} (RR ${"%.1f".format(rrPool)})",
            longSide)
    }

    /** Кластеры равных лоу: swing-лоу, сгруппированные в пределах EQ_TOL_ATR×ATR. */
    private fun eqLevel(cs: List<Candle>, atr: Double, beforeIdx: Int): Double? {
        val swings = ArrayList<Double>()
        val start = max(2, beforeIdx - 190)
        for (i in start until beforeIdx - LEVEL_AGE_BARS) {
            val c = cs[i]
            if (c.low < cs[i - 1].low && c.low < cs[i - 2].low &&
                c.low < cs[i + 1].low && c.low < cs[i + 2].low) swings.add(c.low)
        }
        val tol = EQ_TOL_ATR * atr
        var best: Pair<Double, Int>? = null
        for (s in swings) {
            val cluster = swings.filter { abs(it - s) <= tol }
            if (cluster.size >= EQ_TOUCHES) {
                val lvl = cluster.average()
                if (best == null || cluster.size > best!!.second ||
                    (cluster.size == best!!.second && lvl < best!!.first))
                    best = lvl to cluster.size
            }
        }
        return best?.first
    }

    /** Б1-4: кластеры равных хаёв — swing-хаи, сгруппированные в пределах
     *  EQ_TOL_ATR×ATR. Зеркало eqLevel: максимум касаний, при равенстве —
     *  верхний уровень (для шорт-свипа). */
    private fun eqHighLevel(cs: List<Candle>, atr: Double, beforeIdx: Int): Double? {
        val swings = ArrayList<Double>()
        val start = max(2, beforeIdx - 190)
        for (i in start until beforeIdx - LEVEL_AGE_BARS) {
            val c = cs[i]
            if (c.high > cs[i - 1].high && c.high > cs[i - 2].high &&
                c.high > cs[i + 1].high && c.high > cs[i + 2].high) swings.add(c.high)
        }
        val tol = EQ_TOL_ATR * atr
        var best: Pair<Double, Int>? = null
        for (s in swings) {
            val cluster = swings.filter { abs(it - s) <= tol }
            if (cluster.size >= EQ_TOUCHES) {
                val lvl = cluster.average()
                if (best == null || cluster.size > best!!.second ||
                    (cluster.size == best!!.second && lvl > best!!.first))
                    best = lvl to cluster.size
            }
        }
        return best?.first
    }

    /** R393: кластеры равных хаёв (EQH) НАД входом — ближайший (пул-магнит).
     *  Зеркало eqLevel; одиночный выброс кластер не образует (нужно ≥EQ_TOUCHES). */
    private fun eqhPool(cs: List<Candle>, atr: Double, beforeIdx: Int, entry: Double): Double? {
        val swings = ArrayList<Double>()
        val start = max(2, beforeIdx - 190)
        for (i in start until beforeIdx - LEVEL_AGE_BARS) {
            val c = cs[i]
            if (c.high > cs[i - 1].high && c.high > cs[i - 2].high &&
                c.high > cs[i + 1].high && c.high > cs[i + 2].high) swings.add(c.high)
        }
        val tol = EQ_TOL_ATR * atr
        var best: Pair<Double, Int>? = null
        for (s in swings) {
            if (s <= entry) continue
            val cluster = swings.filter { abs(it - s) <= tol }
            if (cluster.size >= EQ_TOUCHES) {
                val lvl = cluster.average()
                if (lvl <= entry) continue
                // ближайший над входом; при равенстве — сильнее (больше касаний)
                if (best == null || lvl < best!!.first ||
                    (lvl == best!!.first && cluster.size > best!!.second))
                    best = lvl to cluster.size
            }
        }
        return best?.first
    }

    /** Б1-4: кластеры равных лоу (EQL) ПОД входом — ближайший (пул-магнит
     *  внизу). Зеркало eqhPool для шорт-сетапов. */
    private fun eqPoolBelow(cs: List<Candle>, atr: Double, beforeIdx: Int, entry: Double): Double? {
        val swings = ArrayList<Double>()
        val start = max(2, beforeIdx - 190)
        for (i in start until beforeIdx - LEVEL_AGE_BARS) {
            val c = cs[i]
            if (c.low < cs[i - 1].low && c.low < cs[i - 2].low &&
                c.low < cs[i + 1].low && c.low < cs[i + 2].low) swings.add(c.low)
        }
        val tol = EQ_TOL_ATR * atr
        var best: Pair<Double, Int>? = null
        for (s in swings) {
            if (s >= entry) continue
            val cluster = swings.filter { abs(it - s) <= tol }
            if (cluster.size >= EQ_TOUCHES) {
                val lvl = cluster.average()
                if (lvl >= entry) continue
                // ближайший под входом; при равенстве — сильнее (больше касаний)
                if (best == null || lvl > best!!.first ||
                    (lvl == best!!.first && cluster.size > best!!.second))
                    best = lvl to cluster.size
            }
        }
        return best?.first
    }

    private fun atr(cs: List<Candle>, n: Int): Double {
        if (cs.size < n + 1) return 0.0
        var sum = 0.0
        for (i in cs.size - n until cs.size) {
            val c = cs[i]; val p = cs[i - 1]
            sum += max(c.high - c.low,
                max(abs(c.high - p.close), abs(c.low - p.close)))
        }
        return sum / n
    }

    // ================= ИСПОЛНИТЕЛЬ (paper) =================

    private fun openPosition(p: Prefs, plan: Plan, now: Long) {
        // R391 «АНТИ-ДУБЛЬ»: монета в этом направлении уже занята другой
        // капсулой (позиция или живая заявка) — не лезем
        if (!CapsuleExposure.tryAcquire("B1", plan.symbol, plan.long)) {
            logSkipThrottled(plan.symbol, now, "ПРОПУСК",
                "${if (plan.long) "ЛОНГ" else "ШОРТ"} не открыт: монета занята капсулой " +
                    (CapsuleExposure.holder(plan.symbol, plan.long) ?: "?") +
                    " (R391 анти-дубль)")
            return
        }
        val equity = p.b1cSimEquity.takeIf { it > 0 } ?: SIM_EQUITY_DEF
        val riskPctNow = p.b1cRiskPct          // R389: риск из карточки настроек Б1
        val riskUsdt = equity * riskPctNow / 100.0
        val qty = riskUsdt / (plan.riskPct / 100.0) / plan.entry
        val id = "b1c-" + now.toString(36) + "-" + (100..999).random()
        val pos = Position(id, plan.symbol, plan.entry, plan.sl, plan.tp1, plan.tp2,
            qty, 1.0, 0, now, plan.level, plan.riskPct, 0.0, plan.long)
        positions = positions + pos
        cooldownUntil[plan.symbol] = now + COOLDOWN_MS
        log("ВХОД", plan.symbol,
            "${if (plan.long) "ЛОНГ" else "ШОРТ"} @ ${fmt(plan.entry)} · SL ${fmt(plan.sl)} " +
                "(${"%.2f".format(plan.riskPct)}%) · TP1 ${fmt(plan.tp1)} (1R, 50%) · " +
                "TP2 ${fmt(plan.tp2)} (пул, 50%) · RR до пула ${"%.1f".format(plan.rrPool)} · " +
                "риск ${"%.2f".format(riskUsdt)} USDT — ${plan.why}")
        persist()
    }

    private fun managePositions(tickers: List<Ticker>, now: Long) {
        if (positions.isEmpty()) return
        val px = tickers.associateBy { it.symbol }
        val next = ArrayList<Position>()
        for (pos in positions) {
            val price = px[pos.symbol]?.lastPrice ?: 0.0
            if (price <= 0) { next += pos; continue }
            // Б1-4: стоп/тейки зеркальны по стороне позиции
            val stopped = if (pos.long) price <= pos.sl else price >= pos.sl
            val hitTp2 = if (pos.long) price >= pos.tp2 else price <= pos.tp2
            val hitTp1 = if (pos.long) price >= pos.tp1 else price <= pos.tp1
            when {
                // стоп (до TP1 — исходный; после TP1 — BE+fees)
                stopped -> {
                    val net = legNet(pos, pos.sl, pos.fracLeft)
                    closeLeg(pos, "СТОП", pos.sl, net, now, full = true)
                }
                // TP2 — пул (финал)
                pos.stage >= 1 && hitTp2 -> {
                    val net = legNet(pos, pos.tp2, pos.fracLeft)
                    closeLeg(pos, "TP2-ПУЛ", pos.tp2, net, now, full = true)
                }
                // TP1 — 1R, 50%; стоп → BE+fees
                pos.stage == 0 && hitTp1 -> {
                    val net = legNet(pos, pos.tp1, TP1_FRAC)
                    val beStop = if (pos.long)
                        pos.entry * (1.0 + 2.0 * TAKER_FEE_PCT / 100.0)
                    else
                        pos.entry * (1.0 - 2.0 * TAKER_FEE_PCT / 100.0)
                    val moved = pos.copy(fracLeft = 1.0 - TP1_FRAC, stage = 1,
                        sl = if (pos.long) max(pos.sl, beStop) else min(pos.sl, beStop),
                        realized = pos.realized + net)
                    positions = positions.map { if (it.id == pos.id) moved else it }
                    todayNet += net
                    prefs?.let { CapsuleCum.recordTp(it, "B1", 1) }
                    log("TP1", pos.symbol, "50% @ ${fmt(pos.tp1)} → нетто ${fmtS(net)} USDT · стоп → БЕ+комиссии ${fmt(moved.sl)}")
                    next += moved
                }
                else -> next += pos
            }
        }
        positions = next
        persist()
    }

    private fun legNet(pos: Position, exit: Double, frac: Double): Double {
        // Б1-4: знак-нейтрально — для шорта exit < entry даёт отрицательный гросс
        val q = pos.qty * frac
        val gross = (exit - pos.entry) * q
        val fees = q * (pos.entry + exit) * TAKER_FEE_PCT / 100.0
        return gross - fees
    }

    private fun closeLeg(pos: Position, tag: String, exit: Double, net: Double,
                         now: Long, full: Boolean) {
        val total = pos.realized + net
        todayNet += net
        closedToday++
        // R391: накопительная статистика + освобождение слота монеты
        prefs?.let {
            if (tag.startsWith("TP2")) CapsuleCum.recordTp(it, "B1", 2)
            CapsuleCum.recordClose(it, "B1", pos.symbol, total, now)
        }
        CapsuleExposure.release("B1", pos.symbol, pos.long)
        log(tag, pos.symbol,
            "закрыта @ ${fmt(exit)} → нетто сделки ${fmtS(total)} USDT " +
                "(жизнь ${(now - pos.bornMs) / 60_000} мин, риск был ${"%.2f".format(pos.riskPct)}%)")
    }

    // ================= ЖУРНАЛ (своё кольцо) =================

    private fun log(kind: String, symbol: String, text: String) {
        val p = prefs ?: return
        val arr = runCatching { JSONArray(p.b1cJournal) }.getOrElse { JSONArray() }
        val o = JSONObject()
        o.put("ts", System.currentTimeMillis()); o.put("k", kind)
        o.put("s", symbol); o.put("t", text)
        arr.put(o)
        while (arr.length() > JOURNAL_CAP) arr.remove(0)
        p.b1cJournal = arr.toString()
    }

    fun journal(): List<String> {
        val p = prefs ?: return emptyList()
        val arr = runCatching { JSONArray(p.b1cJournal) }.getOrElse { return emptyList() }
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

    private fun persist() {
        val p = prefs ?: return
        val arr = JSONArray()
        for (x in positions) {
            val o = JSONObject()
            o.put("id", x.id); o.put("s", x.symbol); o.put("e", x.entry)
            o.put("sl", x.sl); o.put("tp1", x.tp1); o.put("tp2", x.tp2)
            o.put("q", x.qty); o.put("fl", x.fracLeft); o.put("st", x.stage)
            o.put("b", x.bornMs); o.put("lv", x.level); o.put("rp", x.riskPct)
            o.put("rz", x.realized); o.put("ln", x.long)   // Б1-4: сторона
            arr.put(o)
        }
        p.b1cPositions = arr.toString()
        p.b1cTodayNet = todayNet
        p.b1cClosedToday = closedToday
    }

    private fun restore() {
        val p = prefs ?: return
        val arr = runCatching { JSONArray(p.b1cPositions) }.getOrElse { JSONArray() }
        val out = ArrayList<Position>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out += Position(o.optString("id"), o.optString("s"), o.optDouble("e"),
                o.optDouble("sl"), o.optDouble("tp1"), o.optDouble("tp2"),
                o.optDouble("q"), o.optDouble("fl", 1.0), o.optInt("st"),
                o.optLong("b"), o.optDouble("lv"), o.optDouble("rp"), o.optDouble("rz"),
                o.optBoolean("ln", true))
        }
        positions = out
        todayNet = p.b1cTodayNet
        closedToday = p.b1cClosedToday
        // R391: перерегистрация занятых слотов после рестарта
        out.forEach { CapsuleExposure.rehydrate("B1", it.symbol, it.long) }
    }

    private fun fmt(v: Double): String {
        val a = abs(v)
        val d = when { a >= 100 -> 2; a >= 1 -> 4; a >= 0.01 -> 6; else -> 8 }
        return "%.${d}f".format(v)
    }
    private fun fmtS(v: Double): String = (if (v >= 0) "+" else "") + "%.2f".format(v)
}
