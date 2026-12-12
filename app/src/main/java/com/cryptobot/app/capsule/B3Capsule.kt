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
import com.cryptobot.app.scanner.ScannerTfStats
import com.cryptobot.app.scanner.SweepDetector
import com.cryptobot.app.scanner.SweepDir
import com.cryptobot.app.scanner.SweepEvent
import com.cryptobot.app.scanner.SweepLevels
import com.cryptobot.app.scanner.SweepStats
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * R398 «Б3-СВИП-СНАЙПЕР» — контур Блока 3 перенесён с поздней цепочки
 * «CHoCH → OTE-ретрейс» на само событие ликвидности (причина: журнал
 * 10.12 — матожидание −0.51R/сд, TP1@1.5R недостижим 0/4, стопы ровно
 * 2.5% клампом внутри шума ATR 3–6%, смерть за 6–15 минут; ожидание
 * CHoCH+OTE давало и редкость, и запоздалость входа).
 *
 * ДОКТРИНА (та же сторона, что у Б1/Б4/Б2-РЕВЕРС — против сбора
 * ликвидности; сильная сторона Б3 — карта ЗНАЧИМЫХ уровней и лестница
 * свинговых целей):
 *   ДЕТЕКТОР: свип уровня ликвидности 1H/4H (SweepLevels: вчерашний
 *     хай/лоу, Азия, EQH/EQL, свинг-кластеры 4H) — либо подтверждённый
 *     возвратом на 1H (свежесть ≤4ч), либо ЖИВОЙ прокол, по которому
 *     рабочий ТФ (≤30м) уже закрылся обратно за уровень.
 *   ВХОД: маркет по подтверждению возврата (taker), анти-догон — цена
 *     не дальше 0.75×ATR1h за уровнем. CHoCH НЕ требуется: ждём минуты
 *     (бар возврата), а не часы структуры — сетапов в разы больше.
 *   СТОП: за экстремум выноса + буфер max(p50 выносов ТФ, 0.3×ATR) +
 *     джиттер R135 + увод с круглых. Коридор риска 0.25–2.5% — ГЕЙТ
 *     (шире/уже — сделки нет), а не кламп: стоп внутри шума запрещён.
 *   ЦЕЛИ: TP1 = 1R (50% → Б/У+комиссии круга taker), TP2 = min(2.5R,
 *     медиана ног) 30%, раннер 20% — трал после TP3 min(3.5R, 1.5×медианы),
 *     дистанция max(0.25%, 0.75×ATR ТФ). Гейт экономики: RR до TP2 ≥ 1.8.
 *   Тайм-стоп min(mult×ожид., 6ч) с Б/У-продлением — как прежде.
 * Эмиссия ≤1/2ч на символ; антидубль R391; BTC-гейт |24ч| ≥ 5% против.
 * Сетапы R1/R2 (RSI-див/BOS после CHoCH) УПРАЗДНЕНЫ — та же поздняя
 * доктрина; статистика сетапов ведётся по линии R3.
 *
 * БАЗА ДАННЫХ: D1 tickers("linear"); D2 klines рабочего ТФ ×300 (AUTO,
 * дефолт 15м, KlineSeriesCache); D3 1H×220 + 4H×200 (уровни/свип, TTL
 * 15/60 мин); D4 живая цена — общий WebSocket (LivePriceFeed).
 * Настройки Ali: слоты 1..5 (Prefs.b3cMaxOpen); лимит депозита ручной/
 * АВТО; риск scannerB3RiskPct (0.5–1.0%); ТФ scannerTfB3Mode.
 *
 * Никаких связей: ScannerLoop, TwoBlockEngine, ScannerOrderEngine,
 * PositionAdvisor, RouterCore, AutoWatch к капсуле НЕ подключены.
 */
object B3Capsule {

    // ---- устав капсулы (перенос B3_* из TwoBlockEngine без форка) ----
    const val BARS_TF = 300                 // глубина серии рабочего ТФ
    const val MIN_BARS_TF = 60
    const val BARS_1H = 220                 // R3: полнота SweepStats ≥200
    const val MIN_BARS_1H = 200
    const val BARS_4H = 200                 // R3: свинг-кластеры 30 суток + запас
    const val MIN_BARS_4H = 60
    const val TTL_1H_MS = 15L * 60_000L
    const val TTL_4H_MS = 60L * 60_000L
    const val TTL_TF_MS = 180_000L          // пересекается с границей бара
    const val SCAN_OFFSET_MS = 7_000L       // проход через 7с после закрытия бара ТФ
    const val TICK_MS = 20_000L             // ведение позиций по WS-ценам
    const val UNIVERSE_N = 60               // поле боя разворотника
    const val UNIVERSE_MIN_TURNOVER = 20_000_000.0
    // геометрия/гейты R398 «СВИП-СНАЙПЕР»
    const val SL_BUFFER_MIN_ATR = 0.3       // буфер SL: max(p50 выносов ТФ, 0.3×ATR)
    const val SL_JITTER_MAX_FRAC = 0.35     // R135: джиттер анти-охоты (доля буфера)
    const val RISK_MIN_PCT = 0.25           // коридор риска — ГЕЙТ (не кламп!):
    const val RISK_MAX_PCT = 2.5            // стоп вне 0.25–2.5% → сделки нет
    const val SWEEP_FRESH_MS = 4L * 3_600_000L  // свежесть 1H-подтверждённого свипа
    const val CHASE_MAX_ATR1H = 0.75        // анти-догон: вход ≤0.75×ATR1h за уровнем
    const val OPEN_PIERCE_TF_MAX_MIN = 30   // живой прокол + возврат рабочего ТФ ≤30м
    const val TP1_R = 1.0                   // TP1 = 1R (достижимость доказана Б1/Б2Р)
    const val TP2_R = 2.5                   // TP2 = min(2.5R, медиана ног)
    const val TP3_REF_R = 3.5               // раннер-ориентир = min(3.5R, 1.5×медианы)
    const val TP1_FRAC = 0.50
    const val TP2_FRAC = 0.30               // раннер = 1 − TP1 − TP2 = 0.20
    const val TP2_EXPECTED_FRAC = 1.0
    const val TP3_EXPECTED_FRAC = 1.5
    const val RR2_NET_MIN = 1.8             // гейт экономики: RR до TP2 нетто ≥ 1.8
    const val TIME_STOP_MAX_MS = 6L * 3_600_000L
    const val R3_LIMIT_MS = 2L * 3_600_000L   // эмиссия ≤ 1/2ч на символ
    const val BTC_HARD_PCT = 5.0            // |BTC 24ч| ≥ 5% против хода — стоп
    const val TP3_TRAIL_PCT = 0.25          // дистанция трала раннера: max(0.25%,
    const val TP3_TRAIL_ATR = 0.75          //   0.75×ATR ТФ) — бывш. ScannerRisk
    const val MAKER_FEE_PCT = 0.02          // тейки лимитом — maker
    const val TAKER_FEE_PCT = 0.055         // вход/стоп/тайм-стоп/трал маркетом — taker
    const val BE_FEE_ROUND_PCT = 2.0 * TAKER_FEE_PCT * 1.1  // Б/У = круг taker ×1.1
    const val JOURNAL_CAP = 400
    const val DEPOSIT_DEF = 1000.0

    enum class Setup { R1, R2, R3 }

    /** Открытая позиция капсулы (paper, нетто-учёт taker-вход/maker-тейки). */
    data class Position(
        val id: String, val symbol: String, val longSide: Boolean, val setup: Setup,
        val entry: Double, val sl: Double, val initQty: Double, val qty: Double,
        val tp1: Double, val tp2: Double, val tp3: Double,
        val bornMs: Long, val riskUsdt: Double, val atrTf: Double,
        val stage: Int,                 // 0 — до TP1, 1 — TP1 взят, 2 — TP2 взят (раннер)
        val beMoved: Boolean, val timeStopMs: Long, val timeStopDurMs: Long,
        val timeStopExtended: Boolean,
        val trailArmed: Boolean, val peak: Double,
        val realizedNet: Double,        // накопленный нетто частичных фиксаций
    )

    // ---- состояние ----
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile private var started = false
    @Volatile private var prefs: Prefs? = null

    private val tfSeries = KlineSeriesCache(BARS_TF, MIN_BARS_TF, TTL_TF_MS)
    private val h1Series = KlineSeriesCache(BARS_1H, MIN_BARS_1H, TTL_1H_MS)
    private val h4Series = KlineSeriesCache(BARS_4H, MIN_BARS_4H, TTL_4H_MS)
    @Volatile private var nextScanAtMs = 0L
    @Volatile private var tfMinUsed = 15

    @Volatile var positions: List<Position> = emptyList(); private set
    @Volatile var lastPassInfo: String = "ещё не было прохода"; private set
    @Volatile var todayNet: Double = 0.0; private set
    @Volatile var closedToday: Int = 0; private set
    @Volatile var winsToday: Int = 0; private set
    @Volatile var lastPrices: Map<String, Double> = emptyMap(); private set
    @Volatile var tfLabelNow: String = "15м"; private set

    fun fmtP(v: Double): String = fmt(v)

    /** Эффективный лимит депозита: авто (кошелёк Bybit, свежий снимок) или ручной. */
    fun depositLimit(p: Prefs): Double {
        if (p.b3cDepositAuto) {
            val snap = WalletMirror.snap.value
            if (snap != null && snap.isFresh(System.currentTimeMillis()) && snap.equity > 0)
                return snap.equity
        }
        return p.b3cDepositManualUsdt.takeIf { it > 0 } ?: DEPOSIT_DEF
    }

    fun depositModeLabel(p: Prefs): String =
        if (p.b3cDepositAuto) {
            val snap = WalletMirror.snap.value
            if (snap != null && snap.isFresh(System.currentTimeMillis()) && snap.equity > 0)
                "авто · кошелёк Bybit"
            else "авто · кошелёк недоступен → ручной"
        } else "ручной"

    /** Раздельная статистика дня по сетапам: "R1 2/3 · +1.20$" на сетап. */
    fun setupStatsLines(p: Prefs): List<String> {
        val root = runCatching { JSONObject(p.b3cSetupStats) }.getOrElse { return emptyList() }
        return Setup.entries.map { s ->
            val a = root.optJSONArray(s.name)
            if (a == null || a.optInt(0) == 0) "${s.name}: сделок нет"
            else {
                val cl = a.optInt(0); val w = a.optInt(1); val net = a.optDouble(2)
                "${s.name}: $cl сд. · WR ${w * 100 / cl}% · нетто ${fmtS(net)} USDT"
            }
        }
    }

    // ================= РУБИЛЬНИК / ЗАПУСК =================

    fun isEnabled(context: Context): Boolean = Prefs(context).b3cEnabled

    /** Единая точка запуска (CryptoBotApp). Идемпотентно. */
    fun ensureLoop(context: Context) {
        if (started) return
        started = true
        prefs = Prefs(context.applicationContext)
        restore()
        nextScanAtMs = System.currentTimeMillis() + 20_000L
        // R386: вся сетевая работа капсулы — трафик контура «Б3 · Капсула»
        scope.launch(com.cryptobot.app.data.TrafficMeter.asElement(
            com.cryptobot.app.data.TrafficMeter.B3C)) {
            while (true) {
                val p = prefs
                if (p != null && p.b3cEnabled) {
                    runCatching { tick(p) }.onFailure { e ->
                        log("ОШИБКА", "—", "тик упал: ${e.javaClass.simpleName}: ${e.message}")
                    }
                } else {
                    LivePriceFeed.setWanted(WS_OWNER, emptySet())
                }
                delay(TICK_MS)
            }
        }
    }

    // ================= ТИК: ведение + проход по границе бара =================

    private suspend fun tick(p: Prefs) {
        val now = System.currentTimeMillis()
        rollDay(p, now)
        manage(now)
        // R386 «ДИЕТА WS»: подписки ленты — только активные символы капсулы
        LivePriceFeed.setWanted(WS_OWNER, positions.map { it.symbol }.toSet())
        if (now >= nextScanAtMs) {
            runCatching { runPass(p, now) }.onFailure { e ->
                log("ОШИБКА", "—", "проход упал: ${e.javaClass.simpleName}: ${e.message}")
            }
            val barMs = tfMinUsed * 60_000L
            nextScanAtMs = (now / barMs + 1) * barMs + SCAN_OFFSET_MS
        }
    }

    // ---- R400: воронка отсева за сутки (телеметрия, на торговлю не влияет) ----
    // 1 карта уровней построена, 2 свип с возвратом найден, 3 анти-догон ок,
    // 4 риск-коридор ок, 5 RR≥1.8 ок, 6 план построен
    @Volatile private var funnel = IntArray(7)
    private fun bump(idx: Int) { funnel[idx] = funnel[idx] + 1 }

    private fun rollDay(p: Prefs, now: Long) {
        val dayKey = now / 86_400_000L
        if (p.b3cDayKey != dayKey) {
            p.b3cDayKey = dayKey
            todayNet = 0.0; closedToday = 0; winsToday = 0
            funnel = IntArray(7)
            p.b3cSetupStats = "{}"
            persist(p)
        }
    }

    // ================= ДАТЧИК: проход после закрытия бара ТФ =================

    private suspend fun runPass(p: Prefs, now: Long) {
        val api = BybitApi("", "", BybitEnv.MAINNET)
        // рабочий ТФ: AUTO с гистерезисом (статистика «B3|ТФ») или ручной
        val tfStats = ScannerTfStats.fromJson(p.scannerTfStatsJson)
        val tfMin = ScannerTfStats.effectiveTf(p.scannerTfB3Mode,
            ScannerTfStats.forBlock(tfStats, "B3"),
            p.scannerTfB3AutoCurrent, p.scannerTfB3AutoPickMs, now)
        tfMinUsed = tfMin
        tfLabelNow = tfLabel(tfMin) + if (p.scannerTfB3Mode.equals("AUTO", true)) " (авто)" else ""
        if (p.scannerTfB3Mode.equals("AUTO", true) && tfMin != p.scannerTfB3AutoCurrent) {
            p.scannerTfB3AutoCurrent = tfMin
            p.scannerTfB3AutoPickMs = now
            log("ТФ", "—", "автовыбор рабочего ТФ: ${tfLabel(tfMin)} (гистерезис «B3|ТФ»)")
        }
        // D1: ОДИН вызов — вселенная/цена/фандинг/BTC 24ч
        val tickers = runCatching { api.tickers("linear") }.getOrElse { return }
        lastPrices = tickers.associate { it.symbol to it.lastPrice }
        val btc24hPct = (tickers.firstOrNull { it.symbol == "BTCUSDT" }
            ?.price24hPcnt ?: 0.0) * 100.0
        val maxOpen = p.b3cMaxOpen.coerceIn(1, 5)
        if (positions.size >= maxOpen) {
            lastPassInfo = "слоты заняты ${positions.size}/$maxOpen — скан пауза"
            return
        }
        val universe = CapsuleCommon.battleUniverse(tickers, UNIVERSE_N, UNIVERSE_MIN_TURNOVER)
        val emissions = loadEmissions(p)
        var scanned = 0; var born = 0
        for (t in universe) {
            if (positions.size >= maxOpen) break
            if (positions.any { it.symbol == t.symbol }) continue
            scanned++
            // D2: своя серия рабочего ТФ (инкрементальная догрузка)
            val cTf = tfSeries.get(api, t.symbol, tfMin, now) ?: continue
            val atrTf = SweepDetector.atr(cTf)
            if (atrTf <= 0.0) continue
            // D3: карта уровней ликвидности 1H/4H — детектор капсулы (R398):
            // свип значимого уровня — и есть сигнал; CHoCH не требуется
            val c1h = h1Series.get(api, t.symbol, 60, now) ?: continue
            val atr1h = SweepDetector.atr(c1h)
            if (atr1h <= 0.0) continue
            val c4h = h4Series.get(api, t.symbol, 240, now) ?: continue
            val levels = SweepLevels.build(c1h, now, atr1h, c4h)
            if (levels.isEmpty()) continue
            bump(1)   // R400: карта уровней построена
            // подтверждение возврата: готовое на 1H (свежее ≤4ч)…
            var sweep: SweepEvent? = null
            var confKind = ""
            val swC = SweepDetector.detectConfirmed1h(levels, c1h, t.fundingRate)
            if (swC != null && swC.returnTimeMs > 0 &&
                now - swC.returnTimeMs <= SWEEP_FRESH_MS) {
                sweep = swC; confKind = "возврат 1H"
            }
            // …либо живой прокол, по которому рабочий ТФ (≤30м) закрылся за уровень
            if (sweep == null && tfMin <= OPEN_PIERCE_TF_MAX_MIN) {
                val swO = SweepDetector.detectOpenPierce(levels, c1h, t.lastPrice,
                    now, t.fundingRate)
                if (swO != null) {
                    val lvl = swO.level.price
                    val backInside = if (swO.dir == SweepDir.DOWN)
                        cTf.last().close > lvl else cTf.last().close < lvl
                    if (backInside) { sweep = swO; confKind = "возврат ${tfLabel(tfMin)}" }
                }
            }
            if (sweep == null) continue
            bump(2)   // R400: свип с подтверждённым возвратом найден
            val plan = kernelSweepBuild(t, sweep, cTf, atrTf, atr1h, tfMin, btc24hPct,
                emissions, now, confKind) ?: continue
            // R413 «ДИВИЗОР НАПРАВЛЕНИЯ»: вход только по согласию 1H/4H EMA20
            if (p.directionFilterEnabled) {
                val dir = DirectionEngine.direction(api, t.symbol, now)
                if (!DirectionEngine.allow(dir, plan.longSide)) {
                    log("ПРОПУСК", t.symbol,
                        "R3 ${if (plan.longSide) "ЛОНГ" else "ШОРТ"} запрещён " +
                            "надстройкой направления (R413): " +
                            DirectionEngine.dirText(dir))
                    continue
                }
            }
            if (openPosition(p, plan, now)) {
                emissions["${plan.setup.name}|${t.symbol}"] = now
                registerSignalStat(p, tfMin)
                born++
            }
        }
        if (born > 0) saveEmissions(p, emissions)
        lastPassInfo = "ТФ ${tfLabel(tfMin)} · вселенная ${universe.size}, " +
            "просканировано $scanned, новых входов $born, позиции ${positions.size} " +
            "(слоты $maxOpen), нетто дня ${fmtS(todayNet)}\nворонка дня: " +
            "уровни ${funnel[1]} → свип ${funnel[2]} → догон-ок ${funnel[3]} → " +
            "риск ${funnel[4]} → RR≥1.8 ${funnel[5]} → план ${funnel[6]}"
    }

    // ================= МОЗГ: геометрия и гейты (порт buildR без форка) =================

    internal data class Plan(
        val symbol: String, val longSide: Boolean, val setup: Setup,
        val entry: Double, val sl: Double, val slPct: Double,
        val tp1: Double, val tp2: Double, val tp3: Double,
        val rrNet: Double, val atrTf: Double,
        val timeStopDurMs: Long, val why: String,
    )

    /** R135: детерминированный джиттер 0..1 по символу (анти-охота за стопами). */
    private fun symJitter(symbol: String): Double =
        ((symbol.hashCode() and 0x7fffffff) % 1000) / 1000.0

    /** R135: увод стопа с круглой психологической отметки (только ДАЛЬШЕ от входа). */
    private fun avoidRound(sl: Double, dir: Double, price: Double): Double {
        if (sl <= 0 || price <= 0) return sl
        val step = Math.pow(10.0, Math.floor(Math.log10(price / 2.0)))
        val nearest = Math.round(sl / step) * step
        val gap = abs(sl - nearest)
        return if (gap < 0.0008 * price) sl - dir * (0.0010 * price - gap) else sl
    }

    /**
     * Конструктор плана Б3 «СВИП-СНАЙПЕР» (R398):
     * вход МАРКЕТ по подтверждённому возврату за свипнутый уровень (taker);
     * анти-догон ≤0.75×ATR1h за уровнем; SL за экстремумом выноса с буфером
     * max(p50 выносов ТФ, 0.3×ATR) + джиттер R135 + увод с круглых; коридор
     * риска 0.25–2.5% — ГЕЙТ (не кламп); TP1 = 1R + круг taker; TP2/TP3 по
     * медиане ног с потолками 2.5R/3.5R; гейт RR до TP2 ≥ 1.8 нетто; эмиссия
     * R3|символ ≤1/2ч; BTC-гейт §2.7.
     */
    internal fun kernelSweepBuild(
        t: Ticker, sw: SweepEvent, cTf: List<Candle>, atrTf: Double, atr1h: Double,
        tfMin: Int, btc24hPct: Double, emissions: MutableMap<String, Long>,
        now: Long, confKind: String,
    ): Plan? {
        val p = prefs ?: return null
        val longSide = sw.dir == SweepDir.DOWN   // вынос лоёв → ЛОНГ, хаёв → ШОРТ
        val dir = if (longSide) 1.0 else -1.0
        val price = t.lastPrice
        if (price <= 0.0) return null
        val level = sw.level.price
        val atrTfPct = atrTf / price * 100.0
        val atr1hPct = atr1h / price * 100.0

        // --- анти-догон: цена ушла за уровень дальше 0.75×ATR1h — поздно ---
        val chasePct = (price - level) * dir / price * 100.0
        if (chasePct > CHASE_MAX_ATR1H * atr1hPct) return null
        bump(3)   // R400: анти-догон ок

        // --- стоп за экстремумом выноса (R108/R135 буфер, БЕЗ клампа риска) ---
        val depthTf = runCatching {
            SweepStats.compute(cTf, now, 24 * 60 / tfMin) }.getOrNull()
        val p50Buf = depthTf?.takeIf { it.samples >= SweepStats.MIN_SAMPLES }?.p50 ?: 0.0
        val slBufPct = max(p50Buf, SL_BUFFER_MIN_ATR * atrTfPct) *
            (1.0 + SL_JITTER_MAX_FRAC * symJitter(t.symbol))
        val sl = avoidRound(sw.pierceExtremum * (1.0 - dir * slBufPct / 100.0), dir, price)
        val risk = abs(price - sl)
        if (risk <= 0.0) return null
        val riskPct = risk / price * 100.0
        // коридор риска — ГЕЙТ: стоп внутри шума (<0.25%) или за пределами
        // разумной инвалидации (>2.5%) → сделки нет, стоп НЕ поджимаем
        if (riskPct < RISK_MIN_PCT || riskPct > RISK_MAX_PCT) return null
        bump(4)   // R400: риск-коридор ок

        // --- цели: TP1 = 1R + комиссии круга; TP2/TP3 — медиана ног с потолком ---
        val entry = price
        val feeRt = entry * TAKER_FEE_PCT / 100.0 * 2.0
        val legOv = ScannerTfStats.legGet(p.scannerLegStatsJson, t.symbol, tfMin, now)
        val eAbs = (legOv?.second ?: 0.0) * atrTf
        val tp1 = entry + dir * (TP1_R * risk + feeRt)
        val tp2Dist = if (eAbs > 0.0) min(TP2_R * risk, TP2_EXPECTED_FRAC * eAbs)
            else TP2_R * risk
        val tp3Dist = if (eAbs > 0.0) min(TP3_REF_R * risk, TP3_EXPECTED_FRAC * eAbs)
            else TP3_REF_R * risk
        var tp2 = entry + dir * tp2Dist
        var tp3 = entry + dir * tp3Dist
        if ((tp2 - tp1) * dir <= 0.0) tp2 = tp1 + dir * maxOf(0.2 * risk, feeRt)
        if ((tp3 - tp2) * dir <= 0.0) tp3 = tp2 + dir * maxOf(0.2 * risk, feeRt)
        val rrNet2 = ((tp2 - entry) * dir - feeRt) / risk

        // --- тайм-стоп: множитель × медиане длительности ноги, потолок 6ч ---
        val tfMs = tfMin * 60_000L
        val holdBars = legOv?.first ?: 6.0
        val timeStopDurMs = min(
            (p.scannerB3TimeStopMult.coerceIn(1.0, 3.0) * holdBars * tfMs).toLong(),
            TIME_STOP_MAX_MS)

        // --- гейты авто-входа ---
        if (rrNet2 < RR2_NET_MIN - 1e-9) return null
        bump(5)   // R400: RR до TP2 ≥1.8 ок
        val last = emissions["${Setup.R3.name}|${t.symbol}"] ?: 0L
        if (now - last < R3_LIMIT_MS) return null
        // §2.7: |BTC 24ч| ≥ 5% ПРОТИВ направления сделки
        if (abs(btc24hPct) >= BTC_HARD_PCT &&
            ((longSide && btc24hPct < 0.0) || (!longSide && btc24hPct > 0.0))) return null
        bump(6)   // R400: эмиссия/BTC ок — план построен

        val sideRu = if (longSide) "ЛОНГ" else "ШОРТ"
        return Plan(t.symbol, longSide, Setup.R3, entry, sl, riskPct,
            tp1, tp2, tp3, rrNet2, atrTf, timeStopDurMs,
            "R3-СВИП · $sideRu: вынос ${sw.level.type.ruName} ${fmt(level)} → " +
                "$confKind, вход по возврату (taker), стоп за экстремум " +
                "${fmt(sw.pierceExtremum)} (${fmt(riskPct)}%), RR до TP2 " +
                "${"%.2f".format(rrNet2)}, объём выноса ×${"%.1f".format(sw.volRatio)}")
    }

    // ================= ИСПОЛНИТЕЛЬ (paper) =================

    /** R398: немедленный вход МАРКЕТ по плану свип-снайпера (paper, taker). */
    private fun openPosition(p: Prefs, plan: Plan, now: Long): Boolean {
        // R391 «АНТИ-ДУБЛЬ»: слот «монета|направление» занят другой капсулой
        if (!CapsuleExposure.tryAcquire("B3", plan.symbol, plan.longSide)) {
            log("ПРОПУСК", plan.symbol,
                "R3 ${if (plan.longSide) "ЛОНГ" else "ШОРТ"} не открыт: " +
                    "монета занята капсулой " +
                    "${CapsuleExposure.holder(plan.symbol, plan.longSide) ?: "?"} " +
                    "(R391 анти-дубль)")
            return false
        }
        val deposit = depositLimit(p)
        val riskUsdt = deposit * p.scannerB3RiskPct / 100.0
        val qty = riskUsdt / (plan.slPct / 100.0) / plan.entry
        val id = "b3c-" + now.toString(36) + "-" + (100..999).random()
        val pos = Position(id, plan.symbol, plan.longSide, plan.setup,
            plan.entry, plan.sl, qty, qty, plan.tp1, plan.tp2, plan.tp3,
            now, riskUsdt, plan.atrTf, stage = 0, beMoved = false,
            timeStopMs = now + plan.timeStopDurMs,
            timeStopDurMs = plan.timeStopDurMs, timeStopExtended = false,
            trailArmed = false, peak = plan.entry, realizedNet = 0.0)
        positions = positions + pos
        registerOrderStat(p)
        log("ВХОД", plan.symbol,
            "R3-СВИП ${if (plan.longSide) "ЛОНГ" else "ШОРТ"} маркет @ " +
                "${fmt(plan.entry)} (taker) · SL ${fmt(plan.sl)} " +
                "(${fmt(plan.slPct)}%) · TP1 ${fmt(plan.tp1)}/TP2 " +
                "${fmt(plan.tp2)}/TP3 ${fmt(plan.tp3)} (50/30/раннер 20%) · " +
                "риск ${"%.2f".format(riskUsdt)} USDT " +
                "(${"%.0f".format(deposit)}×${p.scannerB3RiskPct}%) · " +
                "т-стоп ${plan.timeStopDurMs / 60_000} мин — ${plan.why}")
        persist(p)
        return true
    }

    /** Ведение по живым WS-ценам (ноль REST): лестница TP, Б/У,
     *  тайм-стоп, трал раннера. WS молчит по символу → пропуск тика. */
    private fun manage(now: Long) {
        val p = prefs ?: return
        if (positions.isEmpty()) return
        var dirty = false

        // ---- ведение позиций ----
        if (positions.isNotEmpty()) {
            val kept = ArrayList<Position>()
            for (pos in positions) {
                val price = LivePriceFeed.priceIfFresh(pos.symbol)
                if (price <= 0) { kept += pos; continue }
                val dir = if (pos.longSide) 1.0 else -1.0
                var cur = pos

                // стоп (модельный до TP1; после TP1 — это безубыток) — тейкер
                if ((price - cur.sl) * dir <= 0) {
                    closePosition(p, cur, if (cur.stage == 0) "СТОП" else "Б/У-СТОП",
                        cur.sl, now, takerExit = true)
                    dirty = true; continue
                }
                // TP1 50% → безубыток (вход + круг комиссий ×1.1)
                if (cur.stage == 0 && (price - cur.tp1) * dir >= 0) {
                    val q1 = cur.initQty * TP1_FRAC
                    val net1 = (cur.tp1 - cur.entry) * dir * q1 -
                        q1 * cur.tp1 * MAKER_FEE_PCT / 100.0
                    val beStop = cur.entry * (1.0 + dir * BE_FEE_ROUND_PCT / 100.0)
                    cur = cur.copy(stage = 1, qty = cur.qty - q1, sl = beStop,
                        beMoved = true, realizedNet = cur.realizedNet + net1)
                    CapsuleCum.recordTp(p, "B3", 1)
                    log("TP1", cur.symbol, "${cur.setup.name} фикс 50% @ ${fmt(cur.tp1)} " +
                        "(maker) → стоп в безубыток ${fmt(beStop)}")
                    dirty = true
                }
                // TP2 30% → раннер ждёт TP3 с тралом
                if (cur.stage == 1 && (price - cur.tp2) * dir >= 0) {
                    val q2 = cur.initQty * TP2_FRAC
                    val net2 = (cur.tp2 - cur.entry) * dir * q2 -
                        q2 * cur.tp2 * MAKER_FEE_PCT / 100.0
                    cur = cur.copy(stage = 2, qty = cur.qty - q2,
                        realizedNet = cur.realizedNet + net2)
                    CapsuleCum.recordTp(p, "B3", 2)
                    log("TP2", cur.symbol, "${cur.setup.name} фикс 30% @ ${fmt(cur.tp2)} " +
                        "(maker) · раннер 20% — трал после TP3 ${fmt(cur.tp3)}")
                    dirty = true
                }
                // раннер: арм тралом касанием TP3, дистанция max(0.25%, 0.75×ATR ТФ)
                if (cur.stage == 2) {
                    if (!cur.trailArmed && (price - cur.tp3) * dir >= 0) {
                        cur = cur.copy(trailArmed = true, peak = price)
                        CapsuleCum.recordTp(p, "B3", 3)
                        log("ТРАЛ-АРМ", cur.symbol,
                            "${cur.setup.name} TP3 ${fmt(cur.tp3)} коснут — трал раннера активен")
                        dirty = true
                    }
                    if (cur.trailArmed) {
                        val newPeak = if (cur.longSide) max(cur.peak, price)
                            else min(cur.peak, price)
                        if (newPeak != cur.peak) { cur = cur.copy(peak = newPeak); dirty = true }
                        val dist = max(TP3_TRAIL_PCT / 100.0 * cur.peak,
                            TP3_TRAIL_ATR * cur.atrTf)
                        val stopPx = cur.peak - dir * dist
                        if ((price - stopPx) * dir <= 0) {
                            closePosition(p, cur, "ТРАЛ", price, now, takerExit = true)
                            dirty = true; continue
                        }
                    }
                }
                // тайм-стоп (только до TP1): профит > flatR без TP1 → Б/У + одно
                // продление; к дедлайну |pnl| < flatR → выход маркетом
                if (cur.stage == 0) {
                    val flatR = p.scannerB3TimeStopFlatR
                    val pnlR = (price - cur.entry) * dir * cur.qty / cur.riskUsdt
                    if (pnlR > flatR) {
                        var upd = cur
                        if (!upd.beMoved) {
                            val beStop = cur.entry * (1.0 + dir * BE_FEE_ROUND_PCT / 100.0)
                            upd = upd.copy(sl = beStop, beMoved = true)
                        }
                        if (!upd.timeStopExtended) {
                            val ext = (p.scannerB3TimeStopExtMult *
                                cur.timeStopDurMs).toLong()
                            upd = upd.copy(timeStopMs = cur.timeStopMs + ext,
                                timeStopExtended = true)
                            log("ТАЙМ-СТОП+", cur.symbol,
                                "профит > +${"%.2f".format(flatR)}R без TP1 — стоп в " +
                                    "безубыток" + (if (ext > 0) ", продление " +
                                    "+${ext / 60_000} мин (однократно)" else ""))
                        }
                        cur = upd; dirty = true
                    }
                    if (now >= cur.timeStopMs && abs(pnlR) < p.scannerB3TimeStopFlatR) {
                        closePosition(p, cur, "ТАЙМ-СТОП", price, now, takerExit = true)
                        dirty = true; continue
                    }
                }
                kept += cur
            }
            positions = kept
        }
        if (dirty) persist(p)
    }

    /** Полное закрытие позиции (оставшегося qty) с нетто-учётом по ногам. */
    private fun closePosition(p: Prefs, pos: Position, tag: String, exit: Double,
                              now: Long, takerExit: Boolean) {
        val dir = if (pos.longSide) 1.0 else -1.0
        val feePct = if (takerExit) TAKER_FEE_PCT else MAKER_FEE_PCT
        val netLeg = (exit - pos.entry) * dir * pos.qty -
            pos.qty * exit * feePct / 100.0
        // R398: вход теперь маркетом — комиссия входа taker (для позиций
        // старой эпохи это чуть завысит комиссию — консервативно, допустимо)
        val entryFees = pos.initQty * pos.entry * TAKER_FEE_PCT / 100.0
        val net = pos.realizedNet + netLeg - entryFees
        todayNet += net
        closedToday++
        if (net > 0) winsToday++
        addSetupStat(p, pos.setup, net)
        registerCloseStat(p, net)
        CapsuleCum.recordClose(p, "B3", pos.symbol, net, now)
        CapsuleExposure.release("B3", pos.symbol, pos.longSide)
        positions = positions.filter { it.id != pos.id }
        log(tag, pos.symbol,
            "${pos.setup.name} ${if (pos.longSide) "ЛОНГ" else "ШОРТ"} закрыт @ " +
                "${fmt(exit)} → нетто ${fmtS(net)} USDT (жизнь " +
                "${(now - pos.bornMs) / 60_000} мин, стадия ${pos.stage})")
        persist(p)
    }

    // ---- статистика: раздельно по сетапам + реестр «B3|ТФ» для автовыбора ----

    private fun addSetupStat(p: Prefs, setup: Setup, net: Double) {
        val root = runCatching { JSONObject(p.b3cSetupStats) }.getOrElse { JSONObject() }
        val a = root.optJSONArray(setup.name) ?: JSONArray().put(0).put(0).put(0.0)
        root.put(setup.name, JSONArray().put(a.optInt(0) + 1)
            .put(a.optInt(1) + if (net > 0) 1 else 0)
            .put(a.optDouble(2) + net))
        p.b3cSetupStats = root.toString()
    }

    private fun registerSignalStat(p: Prefs, tfMin: Int) {
        runCatching {
            val s = ScannerTfStats.registerSignals(
                ScannerTfStats.fromJson(p.scannerTfStatsJson), "B3", tfMin, 1)
            p.scannerTfStatsJson = ScannerTfStats.toJson(s)
        }
    }

    private fun registerOrderStat(p: Prefs) {
        runCatching {
            val s = ScannerTfStats.registerOrderOpened(
                ScannerTfStats.fromJson(p.scannerTfStatsJson), "B3", tfMinUsed)
            p.scannerTfStatsJson = ScannerTfStats.toJson(s)
        }
    }

    private fun registerCloseStat(p: Prefs, net: Double) {
        runCatching {
            val s = ScannerTfStats.registerClose(
                ScannerTfStats.fromJson(p.scannerTfStatsJson), "B3", tfMinUsed, net)
            p.scannerTfStatsJson = ScannerTfStats.toJson(s)
        }
    }

    // ---- лимиты эмиссии сетапов (свои метки, персист) ----

    private fun loadEmissions(p: Prefs): MutableMap<String, Long> {
        val out = HashMap<String, Long>()
        runCatching {
            val root = JSONObject(p.b3cEmissions)
            val now = System.currentTimeMillis()
            root.keys().forEach { k ->
                val ts = root.optLong(k, 0L)
                if (ts > 0 && now - ts < 86_400_000L) out[k] = ts
            }
        }
        return out
    }

    private fun saveEmissions(p: Prefs, m: Map<String, Long>) {
        runCatching {
            val root = JSONObject()
            m.forEach { (k, v) -> root.put(k, v) }
            p.b3cEmissions = root.toString()
        }
    }

    // ================= ЖУРНАЛ (своё кольцо) =================

    private const val WS_OWNER = "B3C"

    private fun log(kind: String, symbol: String, text: String) {
        val p = prefs ?: return
        val arr = runCatching { JSONArray(p.b3cJournal) }.getOrElse { JSONArray() }
        val o = JSONObject()
        o.put("ts", System.currentTimeMillis()); o.put("k", kind)
        o.put("s", symbol); o.put("t", text)
        arr.put(o)
        while (arr.length() > JOURNAL_CAP) arr.remove(0)
        p.b3cJournal = arr.toString()
    }

    fun journal(): List<String> {
        val p = prefs ?: return emptyList()
        val arr = runCatching { JSONArray(p.b3cJournal) }.getOrElse { return emptyList() }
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
            o.put("st", x.setup.name); o.put("e", x.entry); o.put("sl", x.sl)
            o.put("iq", x.initQty); o.put("q", x.qty)
            o.put("t1", x.tp1); o.put("t2", x.tp2); o.put("t3", x.tp3)
            o.put("b", x.bornMs); o.put("r", x.riskUsdt); o.put("at", x.atrTf)
            o.put("g", x.stage); o.put("be", x.beMoved)
            o.put("ts", x.timeStopMs); o.put("td", x.timeStopDurMs)
            o.put("tx", x.timeStopExtended)
            o.put("ta", x.trailArmed); o.put("pk", x.peak); o.put("rn", x.realizedNet)
            arr.put(o)
        }
        p.b3cPositions = arr.toString()
        // R398: лимитных заявок OTE больше нет — ключ обнуляем, чтобы
        // унаследованные заявки старой эпохи не воскресали после рестарта
        p.b3cPending = "[]"
        p.b3cTodayNet = todayNet
        p.b3cClosedToday = closedToday
        p.b3cWinsToday = winsToday
    }

    private fun restore() {
        val p = prefs ?: return
        val arr = runCatching { JSONArray(p.b3cPositions) }.getOrElse { JSONArray() }
        val pos = ArrayList<Position>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            pos += Position(o.optString("id"), o.optString("s"), o.optBoolean("l", true),
                runCatching { Setup.valueOf(o.optString("st")) }.getOrDefault(Setup.R2),
                o.optDouble("e"), o.optDouble("sl"), o.optDouble("iq"), o.optDouble("q"),
                o.optDouble("t1"), o.optDouble("t2"), o.optDouble("t3"),
                o.optLong("b"), o.optDouble("r"), o.optDouble("at"),
                o.optInt("g"), o.optBoolean("be"), o.optLong("ts"), o.optLong("td"),
                o.optBoolean("tx"), o.optBoolean("ta"),
                o.optDouble("pk", o.optDouble("e")), o.optDouble("rn"))
        }
        positions = pos
        // R398: унаследованные лимитные заявки OTE старой эпохи не воскрешаем —
        // слоты их символов освобождены, свежий проход найдёт новые входы
        todayNet = p.b3cTodayNet
        closedToday = p.b3cClosedToday
        winsToday = p.b3cWinsToday
        // R391: перерегистрация занятых слотов после рестарта
        pos.forEach { CapsuleExposure.rehydrate("B3", it.symbol, it.longSide) }
    }

    private fun tfLabel(tfMin: Int): String = when {
        tfMin < 60 -> "${tfMin}м"
        tfMin < 1440 -> "${tfMin / 60}ч"
        else -> "${tfMin / 720}×12ч"
    }

    private fun fmt(v: Double): String {
        val a = abs(v)
        val d = when { a >= 100 -> 2; a >= 1 -> 4; a >= 0.01 -> 6; else -> 8 }
        return "%.${d}f".format(v)
    }
    private fun fmtS(v: Double): String = (if (v >= 0) "+" else "") + "%.2f".format(v)
}
