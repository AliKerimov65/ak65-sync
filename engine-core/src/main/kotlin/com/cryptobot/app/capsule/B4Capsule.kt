package com.cryptobot.app.capsule

import com.cryptobot.app.Platform
import com.cryptobot.app.bybit.BybitApi
import com.cryptobot.app.bybit.BybitEnv
import com.cryptobot.app.bybit.LivePriceFeed
import com.cryptobot.app.data.Prefs
import com.cryptobot.app.engine.DirectionEngine
import com.cryptobot.app.engine.WalletMirror
import com.cryptobot.app.router.RiskSizer
import com.cryptobot.app.scanner.LevelArming
import com.cryptobot.app.scanner.LevelType
import com.cryptobot.app.scanner.SweepDetector
import com.cryptobot.app.scanner.SweepLevels
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * R387 «Б4-КАПСУЛА» — полностью автономный контур Блока 4 «ЛИМИТНИК»
 * (шаблон — капсулы Б1/Б2/Б3, R382/R385/R386). Сносятся последние
 * потребители «пожарного шланга» ScannerLoop: капсула сама следит за
 * тиками ТОЛЬКО своего поля боя (топ-40 по |24ч%|, оборот ≥20М) через
 * LivePriceFeed.setWanted — WS-трафик падает со всей вселенной до ~40
 * символов + активные позиции/заявки.
 *
 * ДОКТРИНА R403 «РЕКЛЕЙМ» (разбор слива 11.12: −1405.78 за день, 66 закрытий,
 * WR 39%; корни: вход на тике прокола внутрь выноса, «стоп» = маркет-выход по
 * закрытию 5м с проскальзыванием 2–6× планового риска, taker-погони 31/60):
 *  - ДАТЧИК: тиковый дозор свипов (порт SweepWatch): уровни SweepCore
 *    (PDH/PDL/Азия/EQ/свинг-4H) на своих сериях 1H×220 + 4H×200; прокол ≥
 *    MIN_PIERCE_PCT (0.05%) рождает событие НА ТИКЕ; экстремум углубляется
 *    только глубже; возврат за уровень → RETURNED; без возврата 8ч → EXPIRED.
 *  - МОЗГ (R403): заявка рождается НА ВОЗВРАТЕ (реклейме), не на проколе —
 *    вход отдыхающим ЛИМИТОМ НА УРОВНЕ пула после подтверждённого возврата;
 *    MAKER-ONLY: фил тейкером (пролёт >0.5% за уровень) запрещён — лимит
 *    снимается; стоп = замороженный экстремум выноса с буфером 0.05% и полом
 *    max(1.2% — R399, 0.05%, routerB4MinStopAtrMult×ATR5mEst); потолок 4%;
 *    лестница ОТ ДИСТАНЦИИ СТОПА: TP1 = 0.97R (стоп чуть глубже TP1 — решение
 *    Ali), фикс 50% → стоп в Б/У; TP2 = 1.94R — финал; множители НЕкруглые
 *    (круглые уровни снимают манипуляторы); qty = equity×riskPct/дистанция
 *    (RiskSizer.riskQty); SWING|L выключен (замер: WR 16%, −176.12);
 *    АНТИНОЖ: 2 провала модели подряд по символу → карантин 4ч.
 *  - ИСПОЛНИТЕЛЬ (paper, нетто maker 0.02%/taker 0.055%): лимит живёт 30 мин
 *    ОТ ВОЗВРАТА; фил — проход цены сквозь лимит (maker). Стоп модели:
 *    ЗАКРЫТИЕ 5м за стопом (фитиль игнорируется) + ДИЗАСТЕР-КЕП (R403): тик
 *    за 1.48× дистанции стопа (стадия 0) → немедленный маркет-выход, не
 *    дожидаясь бара; тайм-бокс 90 мин от фила; после TP1 раннер-бокс
 *    routerB4RunnerBoxMin (0 → фолбэк 300 мин), Б/У стоп — по 5м-модели.
 *
 * ИСКЛЮЧЕНО осознанно (машинерия маршрутизатора, не часть доктрины Б4):
 * RouterCore/CellTable/BrainArena/ML-вето/CapitalDispatcher/очередь/призраки
 * — капсула торгует КАЖДОЕ живое событие своего поля боя в пределах слотов.
 * Взамен — своя раздельная статистика ячеек «группа уровня × сторона»
 * (PD/ASIA/EQ/SWING × L/S): ответ, какие ячейки кормят, а какие сжигают.
 *
 * Настройки Ali: рубильник b4cEnabled; слоты b4cMaxOpen (1..5, дефолт 1 —
 * дисциплина единого контура); риск/сделку b4cRiskPct (дефолт 0.5%);
 * депозит авто (кошелёк Bybit) / ручной. Контур SIM-only.
 *
 * vc412 (решение Ali 14.12): ИНВАЛИДАЦИЯ_ТФ больше НЕ закрывает позицию —
 * противоречие с UI (R413 заявлен фильтром входа). Противоречие согласия
 * 1H/4H учитывается в shadow («ТФ-ТЕНЬ», один раз на смену состояния),
 * позиция живёт до структурных выходов (стоп-модель 5м/дизастер-кеп/
 * стагнация). Агрегированный heartbeat «СКАН» в журнал не чаще раза в 5 мин.
 *
 * Никаких связей: ScannerLoop, FuturesScanner, SweepWatch, RouterCore,
 * ScannerOrderEngine к капсуле НЕ подключены.
 */
object B4Capsule {

    // ---- устав капсулы ----
    const val BARS_1H = 220                 // полнота SweepStats/уровней
    const val MIN_BARS_1H = 200
    const val BARS_4H = 200                 // свинг-кластеры 30 суток + запас
    const val MIN_BARS_4H = 60
    const val TTL_1H_MS = 15L * 60_000L
    const val TTL_4H_MS = 60L * 60_000L
    const val TICK_MS = 20_000L             // сторож: TTL/тайм-бокс/стоп-модель
    const val UNIVERSE_N = 40               // поле боя лимитника (diet WS)
    const val UNIVERSE_MIN_TURNOVER = 20_000_000.0
    const val UNIVERSE_REFRESH_MS = 5L * 60_000L
    const val ENTRY_TTL_MS = 30L * 60_000L  // R403: 30 мин ОТ ВОЗВРАТА (реклейм)
    const val STOP_BUFFER_PCT = 0.05        // R401: микро-буфер стопа за экстремумом (из B4LimitBlock)
    const val MAKER_FEE_PCT = 0.02          // вход отдыхающим лимитом/тейки — maker
    const val TAKER_FEE_PCT = 0.055         // стоп-модель/дизастер/тайм-бокс/ручное — taker
    const val FILL_THROUGH_PCT = 0.02       // R89 (В-6): буфер проторговки лимита
    const val LEVEL_MAX_DIST_PCT = 2.0      // R394: гейт «мёртвый уровень» — пол дистанции, %
    const val LEVEL_MAX_DIST_ATR = 1.5      // R394: …и плавающая часть, ×ATR1h
    const val STOP_CAP_PCT = 4.0            // R394: потолок дистанции стопа (зеркало пола 0.02)
    // R399 «Б4-ШИРОКИЙ СТОП»: пол дистанции 1.2%. Журнал 11.12 (70 закрытий):
    // стоп <1.2% — WR 26%, нетто −646.54 (медиана 0.73% = внутри 5м-шума,
    // 60% смертей ≤10 мин); стоп ≥1.2% — WR 61%, PF 1.39, нетто +112.67.
    // qty и так считается от дистанции (RiskSizer.riskQty) → риск в USDT
    // константен, широкий стоп лишь ужимает объём. Вход не меняется.
    const val STOP_FLOOR_PCT = 1.2
    const val BE_FEE_ROUND_PCT = MAKER_FEE_PCT + TAKER_FEE_PCT  // R110: Б/У
    const val RUNNER_BOX_FALLBACK_MIN = 300 // Решение 1 аудита (0 → 300)
    const val DISASTER_R_MULT = 1.48        // тик за 1.48R (стадия 0) → маркет-выход
    const val KNIFE_MAX_FAILS = 2           // провалов модели подряд → карантин
    const val KNIFE_QUARANTINE_MS = 4L * 3_600_000L
    // vc418 F2 «АНТИДОГОН»: кулдаун символа после минуса стадии 0
    const val COOLDOWN_AFTER_LOSS_MS = 2L * 3_600_000L
    const val STAGNATION_0_MS = 90L * 60_000L // стадия 0: нет нового MFE, не календарный выход
    const val JOURNAL_CAP = 400
    const val DEPOSIT_DEF = 1000.0
    const val MAX_SWEEPS = 400
    const val CLOSED_SWEEP_TTL_MS = 24L * 3_600_000L
    const val HEARTBEAT_MS = 5L * 60_000L   // vc412: «СКАН» в журнал не чаще раза в 5 мин

    enum class SweepState { PIERCING, RETURNED, ACCEPTED, EXPIRED }

    /** Группа уровня для статистики ячеек (порт SweepWatch.groupOf без роутера). */
    fun groupOf(t: LevelType): String = when (t) {
        LevelType.PDH, LevelType.PDL -> "PD"
        LevelType.ASIA_HIGH, LevelType.ASIA_LOW -> "ASIA"
        LevelType.EQH, LevelType.EQL -> "EQ"
        LevelType.SWING_4H, LevelType.SWING_TF -> "SWING"
    }

    /** Контекст символа поля боя (обновляется каждые 5 мин). */
    private data class SymCtx(
        val levels: List<com.cryptobot.app.scanner.SweepLevel>,
        val atr1h: Double,
        val funding: Double,
        val lastPrice: Double,
        val nextFundingMs: Long = 0L,
    )

    /** Живое событие свипа (рождено тиком, экстремум трекается). */
    data class LiveSweep(
        val id: String,                 // FP4|символ|уровень|рождение
        val symbol: String,
        val isLong: Boolean,            // свип лоёвого пула → лонг
        val levelId: String,
        val levelType: LevelType,
        val group: String,
        val levelPrice: Double,
        val birthMs: Long,
        val atr1h: Double,
        val funding: Double,
        @Volatile var extremum: Double,
        @Volatile var version: Int,     // число углублений экстремума
        @Volatile var state: SweepState,
        @Volatile var returnedMs: Long = 0L,
    ) {
        val depthPctNow: Double
            get() = abs(extremum - levelPrice) / levelPrice * 100.0
    }

    /** Отдыхающий лимит на уровне пула (жизнь 30 мин от прокола). */
    data class Pending(
        val id: String, val symbol: String, val longSide: Boolean,
        val group: String, val levelType: LevelType, val levelPrice: Double,
        val entry: Double, val sl: Double, val slPct0: Double,
        val qty: Double, val riskUsdt: Double,
        val tp1: Double, val tp2: Double, val tp1Frac: Double, val tp2Frac: Double,
        val profile: String, val pierceMs: Long, val expireMs: Long,
        val timeBoxDurMs: Long, val atr1h: Double, val sweepId: String,
        val nextFundingMs: Long = 0L,
    )

    /** Открытая позиция капсулы (paper, нетто-учёт maker/taker по ногам). */
    data class Position(
        val id: String, val symbol: String, val longSide: Boolean,
        val group: String, val levelType: LevelType, val levelPrice: Double,
        val entry: Double,               // фактическая цена фила (лимит или рынок)
        val entryMaker: Boolean,         // RESTING → maker, MARKETABLE → taker (R296)
        val sl: Double,                  // sl заморожен с фила
        val initQty: Double, val qty: Double,
        val tp1: Double, val tp2: Double, val tp1Frac: Double, val tp2Frac: Double,
        val profile: String, val createdAtMs: Long,  // = прокол (гвардия 5м-баров)
        val fillMs: Long, val timeStopMs: Long, val timeStopDurMs: Long,
        val stage: Int,                 // 0 — до TP1, 1 — раннер у противоположной ликвидности
        val beMoved: Boolean,
        val realizedNet: Double,        // накопленный нетто частичных фиксаций
        val riskPct0: Double,
        val mfeR: Double = 0.0,
        val maeR: Double = 0.0,
        val lastProgressMs: Long = fillMs,
        val fundingNet: Double = 0.0,
        val lastFundingMs: Long = 0L,
        val nextFundingMs: Long = 0L,
        // vc412: маркер shadow-учёта противоречия согласия ТФ (без закрытия)
        val tfInvalid: Boolean = false,
        // vc418 F4: маркер shadow-инвалидации (реклейм не состоялся — счёт анти-ножа,
        // позиция живёт по стоп-модели, без принудительного выхода)
        val invShadow: Boolean = false,
    )

    // ---- состояние ----
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile private var started = false
    @Volatile private var prefs: Prefs? = null

    private val h1Series = KlineSeriesCache(BARS_1H, MIN_BARS_1H, TTL_1H_MS)
    private val h4Series = KlineSeriesCache(BARS_4H, MIN_BARS_4H, TTL_4H_MS)
    private val m5Series = KlineSeriesCache(8, 3, 60_000L)   // стоп-модель 5м
    @Volatile private var nextUniverseAtMs = 0L
    @Volatile private var nextActiveRefreshAtMs = 0L
    @Volatile private var lastHeartbeatMs = 0L
    @Volatile private var r413Rejects = 0
    @Volatile private var restFails = 0

    @Volatile var positions: List<Position> = emptyList(); private set
    @Volatile var pendings: List<Pending> = emptyList(); private set
    @Volatile var lastPassInfo: String = "ещё не было прохода"; private set
    @Volatile var todayNet: Double = 0.0; private set
    @Volatile var closedToday: Int = 0; private set
    @Volatile var winsToday: Int = 0; private set
    @Volatile var universeNow: List<String> = emptyList(); private set

    // ---- дозор свипов (порт SweepWatch, локально) ----
    private val lock = Any()
    private val ctxBySymbol = HashMap<String, SymCtx>()
    private val sweeps = LinkedHashMap<String, LiveSweep>()       // id → событие
    private val activeByLevel = HashMap<String, String>()         // символ|уровень → id PIERCING
    private val armByLevel = HashMap<String, Boolean>()           // вооружение уровня
    private val tickListeners = HashMap<String, LivePriceFeed.TickListener>()
    private val deadLevels = HashSet<String>()   // R394: символ|уровень мёртв до пересборки ctx

    fun fmtP(v: Double): String = fmt(v)

    /** Эффективный лимит депозита: авто (кошелёк Bybit, свежий снимок) или ручной. */
    fun depositLimit(p: Prefs): Double {
        if (p.b4cDepositAuto) {
            val snap = WalletMirror.snap.value
            if (snap != null && snap.isFresh(System.currentTimeMillis()) && snap.equity > 0)
                return snap.equity
        }
        return p.b4cDepositManualUsdt.takeIf { it > 0 } ?: DEPOSIT_DEF
    }

    fun depositModeLabel(p: Prefs): String =
        if (p.b4cDepositAuto) {
            val snap = WalletMirror.snap.value
            if (snap != null && snap.isFresh(System.currentTimeMillis()) && snap.equity > 0)
                "авто · кошелёк Bybit"
            else "авто · кошелёк недоступен → ручной"
        } else "ручной"

    /** Раздельная статистика дня по ячейкам «группа|сторона»: "PD|L 3/4 · +1.20$". */
    fun cellStatsLines(p: Prefs): List<String> {
        val root = runCatching { JSONObject(p.b4cCellStats) }.getOrElse { return emptyList() }
        val keys = root.keys().asSequence().toList().sorted()
        if (keys.isEmpty()) return listOf("ячеек с закрытыми сделками нет")
        return keys.map { k ->
            val a = root.optJSONArray(k)
            if (a == null || a.optInt(0) == 0) "$k: сделок нет"
            else {
                val cl = a.optInt(0); val w = a.optInt(1); val net = a.optDouble(2)
                "$k: $cl сд. · WR ${w * 100 / cl}% · нетто ${fmtS(net)} USDT"
            }
        }
    }

    // ================= РУБИЛЬНИК / ЗАПУСК =================

    fun isEnabled(): Boolean = Platform.prefs().b4cEnabled

    /** Единая точка запуска (CryptoBotApp). Идемпотентно. */
    fun ensureLoop() {
        if (Platform.serverViewerMode) return
        if (started) return
        started = true
        prefs = Platform.prefs()
        restore()
        nextUniverseAtMs = System.currentTimeMillis() + 15_000L
        // R387: вся сетевая работа капсулы — трафик контура «Б4 · Капсула»
        scope.launch(com.cryptobot.app.data.TrafficMeter.asElement(
            com.cryptobot.app.data.TrafficMeter.B4C)) {
            while (true) {
                val p = prefs
                if (p != null && p.b4cEnabled) {
                    runCatching { tick(p) }.onFailure { e ->
                        log("ОШИБКА", "—", "тик упал: ${e.javaClass.simpleName}: ${e.message}")
                    }
                } else {
                    LivePriceFeed.setWanted(WS_OWNER, emptySet())
                    clearWatch()
                }
                delay(TICK_MS)
            }
        }
    }

    // ================= ТИК СТОРОЖА: вселенная + время-зависимое ведение =================

    private suspend fun tick(p: Prefs) {
        val now = System.currentTimeMillis()
        rollDay(p, now)
        ensureActiveWatch()
        val discovery = B4Logic.discoveryEnabled(positions.size, pendings.size, p.b4cMaxOpen)
        if (!discovery) {
            // Полный резерв: никакого сканирования вселенной и новых свипов.
            universeNow = emptyList()
            nextUniverseAtMs = 0L
            dropDiscoveryWatch()
            if (now >= nextActiveRefreshAtMs) {
                refreshActiveContexts(now)
                nextActiveRefreshAtMs = now + 60_000L
            }
        } else if (now >= nextUniverseAtMs) {
            runCatching { refreshUniverse(p, now) }.onFailure { e ->
                log("ОШИБКА", "—", "проход вселенной упал: ${e.javaClass.simpleName}: ${e.message}")
            }
            nextUniverseAtMs = now + UNIVERSE_REFRESH_MS
        } else if (now >= nextActiveRefreshAtMs) {
            refreshActiveContexts(now)
            nextActiveRefreshAtMs = now + 60_000L
        }
        manageTimeBased(p, now)
        LivePriceFeed.setWanted(WS_OWNER,
            ((if (discovery) universeNow else emptyList()) +
                positions.map { it.symbol } + pendings.map { it.symbol }).toSet())
        heartbeat(p, now, if (discovery) "discovery вкл" else "MANAGE ONLY")
    }

    /** vc412: агрегированный heartbeat «СКАН» — ноль сделок диагностируем из журнала. */
    private fun heartbeat(p: Prefs, now: Long, note: String) {
        if (now - lastHeartbeatMs < HEARTBEAT_MS) return
        lastHeartbeatMs = now
        val liveN = synchronized(lock) { sweeps.values.count { it.state == SweepState.PIERCING } }
        log("СКАН", "—",
            "поз ${positions.size} + лимитов ${pendings.size}/${p.b4cMaxOpen} · " +
                "живые свипы $liveN · закрыто сегодня $closedToday · нетто ${fmtS(todayNet)} · " +
                "R413-reject $r413Rejects · REST-ошибок $restFails · $note")
    }

    /** Активные монеты получают тиковое ведение независимо от поисковой вселенной. */
    private fun ensureActiveWatch() = synchronized(lock) {
        (positions.map { it.symbol } + pendings.map { it.symbol }).distinct().forEach {
            ensureListenerLocked(it)
        }
    }

    private fun dropDiscoveryWatch() = synchronized(lock) {
        val active = (positions.map { it.symbol } + pendings.map { it.symbol }).toSet()
        for (e in tickListeners.entries.toList()) {
            if (e.key !in active) {
                runCatching { LivePriceFeed.removeTickListener(e.key, e.value) }
                tickListeners.remove(e.key)
            }
        }
        ctxBySymbol.keys.toList().forEach { if (it !in active) ctxBySymbol.remove(it) }
        sweeps.values.toList().forEach {
            if (it.symbol !in active) {
                activeByLevel.remove(it.symbol + "|" + it.levelId, it.id)
                sweeps.remove(it.id)
            }
        }
    }

    private fun rollDay(p: Prefs, now: Long) {
        val dayKey = now / 86_400_000L
        if (p.b4cDayKey != dayKey) {
            p.b4cDayKey = dayKey
            todayNet = 0.0; closedToday = 0; winsToday = 0
            r413Rejects = 0
            restFails = 0
            p.b4cCellStats = "{}"
            p.b4cDayNetJson = "{}"   // vc418 F2: дневной лимит −1R на символ живёт сутки
            persist(p)
        }
    }

    private fun clearWatch() {
        synchronized(lock) {
            tickListeners.forEach { (sym, l) ->
                runCatching { LivePriceFeed.removeTickListener(sym, l) } }
            tickListeners.clear()
            ctxBySymbol.clear(); sweeps.clear(); activeByLevel.clear(); armByLevel.clear()
            deadLevels.clear()
        }
        universeNow = emptyList()
    }

    // ================= ДАТЧИК: вселенная + тиковый дозор свипов =================

    /** Проход вселенной (5 мин): свежие уровни, слушатели тиков, экспирация. */
    private suspend fun refreshUniverse(p: Prefs, now: Long) {
        val api = BybitApi("", "", BybitEnv.MAINNET)
        val tickers = runCatching { api.tickers("linear") }.getOrElse {
            restFails++
            return
        }
        restFails = 0
        val discovered = CapsuleCommon.battleUniverse(tickers, UNIVERSE_N, UNIVERSE_MIN_TURNOVER)
        val active = (positions.map { it.symbol } + pendings.map { it.symbol }).toSet()
        val bySymbol = tickers.associateBy { it.symbol }
        val universe = (discovered + active.mapNotNull { bySymbol[it] }).distinctBy { it.symbol }
        val fundBy = tickers.associate { it.symbol to it.fundingRate }
        val priceBy = tickers.associate { it.symbol to it.lastPrice }
        var built = 0
        synchronized(lock) {
            val symbols = universe.map { it.symbol }.toHashSet()
            universeNow = discovered.map { it.symbol }
            // Поисковая ротация никогда не снимает MANAGE с активной монеты.
            // R394: итерация ТОЛЬКО по снимкам — живой итератор по картам,
            // мутируемым WS-потоками, давал спорадический CME прохода
            for (e in tickListeners.entries.toList()) {
                if (e.key !in symbols) {
                    runCatching { LivePriceFeed.removeTickListener(e.key, e.value) }
                    tickListeners.remove(e.key)
                }
            }
            ctxBySymbol.keys.toList().forEach { if (it !in symbols) ctxBySymbol.remove(it) }
            armByLevel.keys.toList().forEach {
                if (it.substringBefore('|') !in symbols) armByLevel.remove(it) }
        }
        // серии грузим ВНЕ замка (сеть), контекст обновляем под замком
        for (t in universe) {
            val c1h = h1Series.get(api, t.symbol, 60, now) ?: continue
            val atr1h = SweepDetector.atr(c1h)
            if (atr1h <= 0.0) continue
            val c4h = h4Series.get(api, t.symbol, 240, now) ?: continue
            val levels = SweepLevels.build(c1h, now, atr1h, c4h)
            if (levels.isEmpty()) continue
            val lastPrice = priceBy[t.symbol] ?: 0.0
            if (lastPrice <= 0) continue
            val returns = ArrayList<LiveSweep>()
            synchronized(lock) {
                ctxBySymbol[t.symbol] = SymCtx(levels, atr1h,
                    fundBy[t.symbol] ?: 0.0, lastPrice, t.nextFundingTime)
                // R394: свежий контекст — уровни символа воскресают (новые id)
                deadLevels.removeAll { it.startsWith(t.symbol + "|") }
                ensureListenerLocked(t.symbol)
                // бэкстоп возвратов между тиками WS — по REST-снимку цены
                checkPriceLocked(t.symbol, lastPrice, now, returns)
            }
            returns.forEach { onSweepReturn(it, lastPrice, now) }
            built++
        }
        // экспирация зависших проколов + чистка закрытых
        synchronized(lock) {
            // R394: обход по снимку, удаление по ключу — никаких живых итераторов
            for (ev in sweeps.values.toList()) {
                if (ev.state == SweepState.PIERCING &&
                    now - ev.birthMs > SweepDetector.MAX_RETURN_WAIT_MS) {
                    ev.state = SweepState.EXPIRED
                    activeByLevel.remove(ev.symbol + "|" + ev.levelId, ev.id)
                }
                if (ev.state != SweepState.PIERCING &&
                    now - maxOf(ev.returnedMs, ev.birthMs) > CLOSED_SWEEP_TTL_MS) {
                    activeByLevel.remove(ev.symbol + "|" + ev.levelId, ev.id)
                    sweeps.remove(ev.id)
                }
            }
            while (sweeps.size > MAX_SWEEPS) {
                val oldest = sweeps.entries.toList()
                    .firstOrNull { it.value.state != SweepState.PIERCING } ?: break
                activeByLevel.remove(oldest.value.symbol + "|" + oldest.value.levelId,
                    oldest.value.id)
                sweeps.remove(oldest.key)
            }
        }
        // R389: подсчёт живых свипов — ТОЛЬКО под замком: WS-слушатели мутируют
        // sweeps под тем же lock, обход values без него давал CME на проходе
        val liveN = synchronized(lock) { sweeps.values.count { it.state == SweepState.PIERCING } }
        lastPassInfo = "поле боя ${universeNow.size} монет · контексты $built · " +
            "живых свипов $liveN · " +
            "позиции ${positions.size} + лимиты ${pendings.size} · нетто дня ${fmtS(todayNet)}"
    }

    /** MANAGE-контексты: только активные тикеры, без обращения к поисковой вселенной. */
    private suspend fun refreshActiveContexts(now: Long) {
        val active = (positions.map { it.symbol } + pendings.map { it.symbol }).distinct()
        if (active.isEmpty()) return
        val api = BybitApi("", "", BybitEnv.MAINNET)
        for (symbol in active) {
            val t = runCatching { api.tickers("linear", symbol).firstOrNull() }.getOrNull() ?: continue
            if (t.lastPrice <= 0.0) continue
            val c1h = h1Series.get(api, symbol, 60, now) ?: continue
            val atr1h = SweepDetector.atr(c1h)
            val c4h = h4Series.get(api, symbol, 240, now) ?: continue
            if (atr1h <= 0.0) continue
            val levels = SweepLevels.build(c1h, now, atr1h, c4h)
            val returns = ArrayList<LiveSweep>()
            synchronized(lock) {
                ctxBySymbol[symbol] = SymCtx(levels, atr1h, t.fundingRate, t.lastPrice, t.nextFundingTime)
                ensureListenerLocked(symbol)
                // Для активной монеты детектор новых входов не нужен: только сопровождение.
            }
            returns.clear()
        }
    }

    private fun ensureListenerLocked(symbol: String) {
        if (tickListeners.containsKey(symbol)) return
        val listener = LivePriceFeed.TickListener { sym, price, _, _ ->
            if (price <= 0) return@TickListener
            val now = System.currentTimeMillis()
            val p = prefs
            val discovery = p != null && p.b4cEnabled &&
                B4Logic.discoveryEnabled(positions.size, pendings.size, p.b4cMaxOpen)
            if (discovery) {
                val returns = ArrayList<LiveSweep>()
                synchronized(lock) { checkPriceLocked(sym, price, now, returns) }
                returns.forEach { onSweepReturn(it, price, now) }
            }
            // MANAGE не зависит от DISCOVERY и работает на каждом активном тике.
            if (p != null && p.b4cEnabled) managePrice(p, sym, price, now)
        }
        runCatching { LivePriceFeed.addTickListener(symbol, listener) }
        tickListeners[symbol] = listener
    }

    /**
     * Единая точка обработки цены (порт SweepWatch.checkPriceLocked):
     * рождение/углубление/возврат по каждому уровню символа. События,
     * ВЕРНУВШИЕСЯ за уровень на этом тике, собираются в [returns] и
     * обрабатываются ВНЕ замка (там рождается лимит-заявка, R403). Дедуп:
     * один PIERCING на уровень; повторный прокол после возврата — НОВОЕ событие.
     */
    private fun checkPriceLocked(symbol: String, price: Double, nowMs: Long,
                                 returns: MutableList<LiveSweep>) {
        val ctx = ctxBySymbol[symbol] ?: return
        for (lvl in ctx.levels) {
            val isLong = lvl.isLow
            val key = symbol + "|" + lvl.id
            val activeId = activeByLevel[key]
            val pierced = if (isLong)
                price < lvl.price * (1.0 - SweepDetector.MIN_PIERCE_PCT)
            else price > lvl.price * (1.0 + SweepDetector.MIN_PIERCE_PCT)
            // свип — наблюдаемый ПЕРЕХОД, а не состояние «цена за уровнем»
            // (R296): уровень, нарушенный до регистрации в дозоре, молчит
            val (armed, birth) = LevelArming.tick(armByLevel[key], pierced, activeId != null)
            armByLevel[key] = armed
            if (pierced) {
                if (activeId == null) {
                    if (!birth) continue
                    val id = "FP4|$symbol|${lvl.id}|$nowMs"
                    val ev = LiveSweep(id, symbol, isLong, lvl.id, lvl.type,
                        groupOf(lvl.type), lvl.price, nowMs,
                        ctx.atr1h, ctx.funding,
                        extremum = price, version = 1, state = SweepState.PIERCING)
                    sweeps[id] = ev
                    activeByLevel[key] = id
                } else {
                    val ev = sweeps[activeId]
                    if (ev != null) {
                        val deeper = if (isLong) price < ev.extremum else price > ev.extremum
                        if (deeper) { ev.extremum = price; ev.version++ }
                    }
                }
            } else if (activeId != null) {
                val ev = sweeps[activeId]
                if (ev != null) {
                    val back = if (isLong) price >= lvl.price else price <= lvl.price
                    if (back) {
                        ev.state = SweepState.RETURNED
                        ev.returnedMs = nowMs
                        activeByLevel.remove(key, activeId)
                        // Не вход: сначала 60 с acceptance; повторный retest не плодит заявки.
                    }
                }
            }
        }
        for (ev in sweeps.values.toList()) {
            if (ev.symbol != symbol || ev.state != SweepState.RETURNED) continue
            when (B4Logic.acceptance(ev.isLong, ev.levelPrice, price, ev.returnedMs, nowMs)) {
                -1 -> ev.state = SweepState.EXPIRED
                1 -> {
                    ev.state = SweepState.ACCEPTED
                    returns += ev
                }
            }
        }
    }

    // ================= МОЗГ: acceptance, чек-листы и структурные цели =================

    /**
     * Возврат цены за уровень (реклейм) — точка рождения заявки (R403).
     * До R403 заявка рождалась на тике ПРОКОЛА: вход исполнялся внутрь
     * активного выноса (ножа), 22/60 филов ≤5 с, медианный убыток стопа
     * −57.86 при плане −25. Теперь: лимит на уровне пула ждёт после
     * подтверждённого возврата; стоп — от замороженного экстремума выноса;
     * лестница от дистанции стопа (TP1 0.97R / TP2 1.94R, некруглые — анти-
     * манипуляция); maker-only; SWING|L выключен; карантин ножа. Решение о
     * торговле — слоты и мьютекс символа (маршрутизатор/ML исключены, R387).
     */
    @Synchronized
    private fun onSweepReturn(sw: LiveSweep, livePrice: Double, now: Long) {
        val p = prefs ?: return
        if (sw.state != SweepState.ACCEPTED) return
        val maxOpen = p.b4cMaxOpen.coerceIn(1, 5)
        if (!B4Logic.discoveryEnabled(positions.size, pendings.size, maxOpen)) return
        if (positions.any { it.symbol == sw.symbol } ||
            pendings.any { it.symbol == sw.symbol }) return   // мьютекс символа

        val isLong = sw.isLong
        if (!B4Logic.directionalAllowed(isLong,
                positions.map { it.longSide } + pendings.map { it.longSide })) {
            log("ПРОПУСК", sw.symbol, "портфельный чек-лист: уже ${B4Logic.MAX_SAME_SIDE} позиции этой стороны")
            return
        }
        val spreadPct = LivePriceFeed.spreadPct(sw.symbol)
        if (spreadPct > 0.10) {
            log("ПРОПУСК", sw.symbol, "execution: спред ${fmt(spreadPct)}% > 0.10%")
            return
        }
        if (abs(sw.funding) > SweepDetector.FUNDING_CTX_MAX) {
            log("ПРОПУСК", sw.symbol, "пул/контекст: экстремальный funding ${fmt(sw.funding * 100.0)}%")
            return
        }
        val dir = if (isLong) 1.0 else -1.0
        // R403: SWING|L выключен (замер 11.12: 6 сд., WR 16%, −176.12 USDT)
        if (sw.group == "SWING" && isLong) {
            log("ПРОПУСК", sw.symbol, "SWING|L отключён (R403: ячейка WR 16%)")
            return
        }
        // R413 «ДИВИЗОР НАПРАВЛЕНИЯ»: вход только по согласию 1H/4H EMA20.
        // Тик-путь неблокирующий: читаем кэш; промах → fail-open + фоновая
        // догрузка (следующие события символа уже идут через гейт)
        if (p.directionFilterEnabled) {
            // vc418 F3 «ЗОНТИК BTC/ETH»: зеркало матрицы политик Б3-5 — эффективная
            // сторона от монеты + зонтика (реестр 16.12: лонги SUI/WLD/MSTR купили
            // общерыночный пролив BTC −3.3% / ETH −5.6%; зонтик шортовал весь день)
            val dir = DirectionEngine.cachedDir(sw.symbol, now)
            if (dir == null) {
                val sym = sw.symbol
                scope.launch {
                    runCatching {
                        DirectionEngine.refresh(
                            BybitApi("", "", BybitEnv.MAINNET), sym,
                            System.currentTimeMillis())
                    }
                }
            }
            val ub = DirectionEngine.cachedDir("BTCUSDT", now)
            val ue = DirectionEngine.cachedDir("ETHUSDT", now)
            if (ub == null || ue == null) {
                scope.launch {
                    runCatching {
                        DirectionEngine.refresh(BybitApi("", "", BybitEnv.MAINNET),
                            "BTCUSDT", System.currentTimeMillis())
                        DirectionEngine.refresh(BybitApi("", "", BybitEnv.MAINNET),
                            "ETHUSDT", System.currentTimeMillis())
                    }
                }
            }
            val umbrella = if (ub != null && ub == ue) ub else null
            val eff = B4Logic.umbrellaEffective(dir, umbrella)
            if (eff != null && (eff == 0 || (eff == 1) != isLong)) {
                // vc412: shadow-учёт отклонённых надстройкой сетапов
                r413Rejects++
                log("ПРОПУСК", sw.symbol,
                    "${sw.group}|${if (isLong) "L" else "S"} запрещён " +
                        "надстройкой направления (vc418 зонтик): монета " +
                        DirectionEngine.dirText(dir) +
                        (if (umbrella != null) " · зонтик BTC/ETH: " +
                            DirectionEngine.dirText(umbrella) else ""))
                return
            }
        }
        // R403 «АНТИНОЖ»: карантин символа после серии провалов модели
        val blockedUntil = knifeBlockedUntil(p, sw.symbol)
        if (blockedUntil > now) {
            log("ПРОПУСК", sw.symbol,
                "${sw.group}|${if (isLong) "L" else "S"} карантин ножа до " +
                    "${java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(java.util.Date(blockedUntil))} (R403)")
            return
        }
        // vc418 F2 «АНТИДОГОН»: кулдаун после минуса стадии 0 + дневной лимит −1R
        val cdUntil = cooldownUntil(p, sw.symbol)
        if (cdUntil > now) {
            log("ПРОПУСК", sw.symbol,
                "${sw.group}|${if (isLong) "L" else "S"} кулдаун антидогона до " +
                    "${java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(java.util.Date(cdUntil))} (vc418 F2)")
            return
        }
        if (B4Logic.dayLimitExceeded(dayNetOf(p, sw.symbol),
                depositLimit(p) * p.b4cRiskPct / 100.0)) {
            log("ПРОПУСК", sw.symbol,
                "${sw.group}|${if (isLong) "L" else "S"} дневной лимит −1R " +
                    "на символ исчерпан (vc418 F2)")
            return
        }
        val entry = sw.levelPrice
        if (entry <= 0 || sw.extremum <= 0) return
        // R394 «МЁРТВЫЙ УРОВЕНЬ НЕ ТОРГУЕТСЯ»: гейт дистанции живой цены
        val dKey = sw.symbol + "|" + sw.levelId
        if (synchronized(lock) { deadLevels.contains(dKey) }) return
        if (livePrice > 0) {
            val distPct = abs(entry - livePrice) / livePrice * 100.0
            val maxDistPct = maxOf(LEVEL_MAX_DIST_PCT,
                LEVEL_MAX_DIST_ATR * sw.atr1h / livePrice * 100.0)
            if (distPct > maxDistPct) {
                synchronized(lock) { deadLevels.add(dKey) }
                log("ПРОПУСК", sw.symbol,
                    "${sw.group}|${if (isLong) "L" else "S"} уровень ${fmt(entry)} мёртв: " +
                        "дистанция до цены ${fmt(distPct)}% > ${fmt(maxDistPct)}% " +
                        "(R394, до пересборки)")
                return
            }
        }
        // модельный стоп — ЗАМОРОЖЕННЫЙ экстремум выноса с микро-буфером;
        // выход — по ЗАКРЫТИЮ 5м за ним + дизастер-кеп 1.48R тиком (R403)
        var stop = sw.extremum * (1.0 - dir * STOP_BUFFER_PCT / 100.0)
        // R288 (П5): волатильный пол дистанции стопа
        val atr5mEst = sw.atr1h * sqrt(5.0 / 60.0)
        val floorPct = maxOf(STOP_FLOOR_PCT, STOP_BUFFER_PCT,
            if (entry > 0) p.routerB4MinStopAtrMult * atr5mEst / entry * 100.0 else 0.0)
        val floorStop = entry * (1.0 - dir * floorPct / 100.0)
        if ((stop - floorStop) * dir > 0) stop = floorStop   // стоп не уже пола
        // защита от опоздавшего события: живая цена уже за экстремумом
        if (livePrice > 0 && (livePrice - stop) * dir <= 0) return
        val stopPct = abs(entry - stop) / entry * 100.0
        if (stopPct <= 0.02) return   // патологическая геометрия — не придумываем
        // R394: зеркальный потолок — стоп дальше STOP_CAP_PCT от уровня
        // недосягаем для 90-минутного бокса и раздувает qty-расчёт смысла риска
        if (stopPct > STOP_CAP_PCT) {
            log("ПРОПУСК", sw.symbol,
                "${sw.group}|${if (isLong) "L" else "S"} стоп ${fmt(stopPct)}% > " +
                    "потолка ${fmt(STOP_CAP_PCT)}% (R394)")
            return
        }

        // Цели существуют только у реальной противоположной ликвидности.
        val levels = synchronized(lock) { ctxBySymbol[sw.symbol]?.levels.orEmpty() }
        val targets = B4Logic.structuralTargets(entry, stopPct, isLong, levels)
        if (targets == null) {
            log("ПРОПУСК", sw.symbol, "структурная цель ближе ${B4Logic.MIN_TARGET_R}R или отсутствует — вход не разрешён")
            return
        }
        val (tp1, tp2) = targets
        val deposit = depositLimit(p)
        val qty = RiskSizer.riskQty(entry, stop, deposit, p.b4cRiskPct)
        if (qty <= 0.0) return
        val riskUsdt = deposit * p.b4cRiskPct / 100.0

        // R391 «АНТИ-ДУБЛЬ»: слот «монета|направление» занят другой капсулой
        if (!CapsuleExposure.tryAcquire("B4", sw.symbol, isLong)) {
            log("ПРОПУСК", sw.symbol,
                "${sw.group}|${if (isLong) "L" else "S"} лимит не выставлен: монета " +
                    "занята капсулой ${CapsuleExposure.holder(sw.symbol, isLong) ?: "?"} " +
                    "(R391 анти-дубль)")
            return
        }
        val po = Pending(
            id = "B4C|${sw.symbol}|${if (isLong) "L" else "S"}|${sw.birthMs}",
            symbol = sw.symbol, longSide = isLong,
            group = sw.group, levelType = sw.levelType, levelPrice = sw.levelPrice,
            entry = entry, sl = stop, slPct0 = stopPct,
            qty = qty, riskUsdt = riskUsdt,
            tp1 = tp1, tp2 = tp2, tp1Frac = 0.5, tp2Frac = 0.5,
            profile = "DEF",
            // R403: гвардия 5м-баров и TTL — от ВОЗВРАТА (бары выноса не убивают)
            pierceMs = now,
            expireMs = now + ENTRY_TTL_MS,
            timeBoxDurMs = STAGNATION_0_MS, atr1h = sw.atr1h, sweepId = sw.id,
            nextFundingMs = synchronized(lock) { ctxBySymbol[sw.symbol]?.nextFundingMs ?: 0L })
        pendings = pendings + po
        log("ЗАЯВКА", po.symbol,
            "${sw.group}|${if (isLong) "L" else "S"} лимит ${fmt(entry)} после 60с acceptance " +
                "· SL ${fmt(stop)} (${fmt(stopPct)}%) · структурный TP1 ${fmt(tp1)}" +
                (if (tp2 > 0) " · TP2 ${fmt(tp2)}" else " · раннер без обязательного TP2") +
                " · TTL 30м · ТФ ${DirectionEngine.dirText(DirectionEngine.cachedDir(po.symbol, now))}")
        persist(p)
    }

    // ================= ИСПОЛНИТЕЛЬ: ведение по цене (тик WS) =================

    /** Тик цены символа: трекинг экстремума/фил лимитов + лестница позиций. */
    @Synchronized
    private fun managePrice(p: Prefs, symbol: String, price: Double, now: Long) {
        var dirty = false

        // ---- лимитные заявки: TTL + фил (maker-only, R403) ----
        val pen = pendings.filter { it.symbol == symbol }
        if (pen.isNotEmpty()) {
            val kept = pendings.toMutableList()
            for (po in pen) {
                val cur = kept.firstOrNull { it.id == po.id } ?: continue
                when {
                    now > cur.expireMs -> {
                        kept.remove(cur)
                        CapsuleExposure.release("B4", cur.symbol, cur.longSide)
                        log("СНЯТИЕ", cur.symbol,
                            "лимит ${fmt(cur.entry)} не исполнен за " +
                                "${(now - cur.pierceMs) / 60_000} мин от возврата — снят")
                        dirty = true
                    }
                    // фил — проход цены СКВОЗЬ лимит с буфером проторговки
                    // (R89 В-6). R403 «MAKER-ONLY»: пролёт >0.5% за уровень
                    // (тейкер) запрещён — геометрия уровня потеряна, лимит снят
                    else -> {
                        val buf = cur.entry * FILL_THROUGH_PCT / 100.0
                        val fillable = if (cur.longSide) price <= cur.entry - buf
                            else price >= cur.entry + buf
                        if (fillable) {
                            val fill = com.cryptobot.app.engine.SimFillModel.limitFill(
                                cur.longSide, cur.entry, price)
                            kept.remove(cur)
                            if (!fill.isMaker) {
                                CapsuleExposure.release("B4", cur.symbol, cur.longSide)
                                log("СНЯТИЕ", cur.symbol,
                                    "фил был бы тейкером (пролёт >0.5% за уровень) — " +
                                        "maker-only (R403), лимит ${fmt(cur.entry)} снят")
                            } else {
                                fillPosition(p, cur, fill.price, fill.isMaker, now)
                            }
                            dirty = true
                        }
                    }
                }
            }
            pendings = kept
        }

        // ---- позиции: TP1 → Б/У + раннер-бокс; TP2 — финал (стоп — только
        // закрытием 5м, НЕ тиком: фитиль = охота, игнорируется — R283) ----
        for (pp in positions.filter { it.symbol == symbol }) {
            val cur0 = positions.firstOrNull { it.id == pp.id } ?: continue
            val dir = if (cur0.longSide) 1.0 else -1.0
            var cur = cur0
            val exc = B4Logic.excursion(cur.entry, cur.riskPct0, cur.longSide, price,
                cur.mfeR, cur.maeR, cur.lastProgressMs, now)
            cur = cur.copy(mfeR = exc.mfeR, maeR = exc.maeR, lastProgressMs = exc.lastProgressMs)
            // vc418 F1 «ЗАЩИТА ПРИБЫЛИ»: MFE ≥ 0.5R — стоп поднимается в БЕ+издержки,
            // не дожидаясь структурного TP1 (убит класс «был +2R, умер в дизастер»:
            // MSTRUSDT MFE 1.21R → −4.56R, ICNTUSDT MFE 2.09R → −1.83R, реестр 16.12)
            if (cur.stage == 0 && cur.mfeR >= B4Logic.MFE_BE_TRIGGER_R) {
                val raised = B4Logic.beProtectedStop(cur.longSide, cur.entry, cur.sl,
                    cur.mfeR, BE_FEE_ROUND_PCT)
                if (raised != cur.sl) {
                    cur = cur.copy(sl = raised, beMoved = true)
                    log("БЕ-СТОП", cur.symbol,
                        "MFE ${fmt(cur.mfeR)}R ≥ ${B4Logic.MFE_BE_TRIGGER_R}R — стоп в " +
                            "безубыток ${fmt(raised)} (vc418 F1)")
                    dirty = true
                }
            }
            // R403 «ДИЗАСТЕР-КЕП» (только стадия 0): тик за 1.48× дистанции
            // стопа → немедленный маркет-выход, не дожидаясь закрытия 5м.
            // Замер 11.12: 17/17 пробойных стопов закрылись в 2.2–6.1R от
            // плана — ожидание бара в настоящем ноже = подарок рынку.
            if (cur.stage == 0) {
                val dist0 = abs(cur.entry - cur.sl) / cur.entry
                if (dist0 > 0.0) {
                    val disaster = cur.entry * (1.0 - dir * dist0 * DISASTER_R_MULT)
                    if ((price - disaster) * dir <= 0) {
                        closePosition(p, cur, "ДИЗАСТЕР", price, now, takerExit = true,
                            tag2 = "тик за ${DISASTER_R_MULT}× дистанции стопа " +
                                "${fmt(cur.sl)} — аварийный кеп (R403)")
                        dirty = true
                        continue
                    }
                }
            }
            if (cur.stage == 0 && (price - cur.tp1) * dir >= 0) {
                val q1 = cur.initQty * cur.tp1Frac
                val net1 = (cur.tp1 - cur.entry) * dir * q1 -
                    q1 * cur.tp1 * MAKER_FEE_PCT / 100.0
                val beStop = cur.entry * (1.0 + dir * BE_FEE_ROUND_PCT / 100.0)
                // R288 П7: после TP1 раннер живёт в боксе routerB4RunnerBoxMin
                // (0 → фолбэк 300 мин — Решение 1 аудита, бокс не выключается)
                val boxMin = if (p.routerB4RunnerBoxMin > 0)
                    p.routerB4RunnerBoxMin else RUNNER_BOX_FALLBACK_MIN
                val boxMs = boxMin.toLong() * 60_000L
                if (cur.tp1Frac >= 1.0) {
                    // БАЗА/АТАКА: TP1 — финальная фиксация всей ноги
                    closePosition(p, cur.copy(realizedNet = cur.realizedNet + net1),
                        "TP1", cur.tp1, now, takerExit = false)
                    dirty = true
                    continue
                }
                cur = cur.copy(stage = 1, qty = cur.qty - q1, sl = beStop,
                    beMoved = true, realizedNet = cur.realizedNet + net1,
                    timeStopMs = 0L, timeStopDurMs = boxMs, lastProgressMs = now)
                CapsuleCum.recordTp(p, "B4", 1)
                log("TP1", cur.symbol,
                    "${cur.profile} фикс ${(cur.tp1Frac * 100).toInt()}% @ " +
                        "${fmt(cur.tp1)} (maker) → стоп в безубыток ${fmt(beStop)} " +
                        "(R110) · раннер-бокс $boxMin мин")
                dirty = true
            }
            if (cur.stage == 1 && cur.tp2 > 0 && (price - cur.tp2) * dir >= 0) {
                closePosition(p, cur, "TP2", cur.tp2, now, takerExit = false)
                dirty = true
                continue
            }
            if (cur !== cur0)
                positions = positions.map { if (it.id == cur.id) cur else it }
        }
        if (dirty) persist(p)
    }

    /** Фил лимита: позиция рождается, тайм-бокс профиля от ФИЛА (R284).
     *  [fillPrice]/[entryMaker] — закон SimFillModel (R296/R368).
     *  R390 (решение Ali — вариант B): стоп переякоряется ОТ ЦЕНЫ ФИЛА на
     *  исходную плановую дистанцию [Pending.slPct0]. До этого taker-фил
     *  далеко за уровнем оставлял эффективный стоп ~0.05% от фактического
     *  входа → позиция умирала на первом закрытии 5м с проскальзыванием
     *  (ZECUSDT: плановый риск ~2.4 USDT, факт −24.25). Риск в USDT
     *  сохраняется: qty уже рассчитан от той же дистанции slPct0, а
     *  fillPrice ≈ entry. Для maker-фила fillPrice == entry (уровень) —
     *  переякорение тождественно, геометрия экстремума не меняется. */
    private fun fillPosition(p: Prefs, po: Pending, fillPrice: Double,
                             entryMaker: Boolean, now: Long) {
        pendings = pendings.filter { it.id != po.id }
        val dir = if (po.longSide) 1.0 else -1.0
        val slAnchored = fillPrice * (1.0 - dir * po.slPct0 / 100.0)
        val pos = Position(
            id = po.id, symbol = po.symbol, longSide = po.longSide,
            group = po.group, levelType = po.levelType, levelPrice = po.levelPrice,
            entry = fillPrice, entryMaker = entryMaker, sl = slAnchored,
            initQty = po.qty, qty = po.qty,
            tp1 = po.tp1, tp2 = po.tp2, tp1Frac = po.tp1Frac, tp2Frac = po.tp2Frac,
            profile = po.profile, createdAtMs = po.pierceMs,
            fillMs = now, timeStopMs = 0L,
            timeStopDurMs = po.timeBoxDurMs,
            stage = 0, beMoved = false, realizedNet = 0.0,
            riskPct0 = po.slPct0, lastProgressMs = now,
            nextFundingMs = po.nextFundingMs)
        positions = positions + pos
        log("ВХОД", pos.symbol,
            "${pos.group}|${if (pos.longSide) "L" else "S"} фил @ ${fmt(pos.entry)} " +
                "(maker, отдыхающий лимит — R403) · ТФ ${DirectionEngine.dirText(DirectionEngine.cachedDir(pos.symbol, now))}" +
                " · SL ${fmt(pos.sl)} (${fmt(po.slPct0)}% от фила) · " +
                "TP1 ${fmt(pos.tp1)} (0.97R)/TP2 ${fmt(pos.tp2)} (1.94R) · " +
                "тайм-бокс ${pos.timeStopDurMs / 60_000} мин")
    }

    // ================= СТОРОЖ: время-зависимое ведение (20 с) =================

    /** TTL лимитов (бэкстоп тиков), тайм-бокс и стоп-модель 5м позиций. */
    private suspend fun manageTimeBased(p: Prefs, now: Long) {
        var dirty = false
        // TTL лимитов — бэкстоп (на живых тиках снимаются в managePrice)
        val expired = pendings.filter { now > it.expireMs }
        if (expired.isNotEmpty()) {
            pendings = pendings.filter { now <= it.expireMs }
            expired.forEach {
                CapsuleExposure.release("B4", it.symbol, it.longSide)
                log("СНЯТИЕ", it.symbol, "лимит ${fmt(it.entry)} не исполнен за " +
                    "${(now - it.pierceMs) / 60_000} мин от прокола — снят (сторож)")
            }
            dirty = true
        }
        if (positions.isEmpty()) { if (dirty) persist(p); return }
        val api = BybitApi("", "", BybitEnv.MAINNET)
        for (pos0 in positions.toList()) {
            val price = LivePriceFeed.priceIfFresh(pos0.symbol)
                .takeIf { it > 0 } ?: continue
            var pos = pos0
            val ctx = synchronized(lock) { ctxBySymbol[pos.symbol] }
            if (pos.nextFundingMs == 0L && ctx != null && ctx.nextFundingMs > now) {
                pos = pos.copy(nextFundingMs = ctx.nextFundingMs)
                positions = positions.map { if (it.id == pos.id) pos else it }
                dirty = true
            }
            if (pos.nextFundingMs > 0L && now >= pos.nextFundingMs &&
                pos.lastFundingMs < pos.nextFundingMs && ctx != null) {
                val signedRate = if (pos.longSide) -ctx.funding else ctx.funding
                val fundingDelta = signedRate * pos.entry * pos.qty
                pos = pos.copy(fundingNet = pos.fundingNet + fundingDelta,
                    lastFundingMs = pos.nextFundingMs, nextFundingMs = 0L)
                positions = positions.map { if (it.id == pos.id) pos else it }
                log("FUNDING", pos.symbol, "учтено ${fmtS(fundingDelta)} USDT в нетто позиции")
                dirty = true
            }
            val c5 = m5Series.get(api, pos.symbol, 5, now)
            val closed = c5?.filter {
                it.startTime + 300_000L <= now && it.startTime + 300_000L > pos.createdAtMs
            }.orEmpty()
            val deadBar = closed.lastOrNull()
            if (deadBar != null &&
                (if (pos.longSide) deadBar.close < pos.sl else deadBar.close > pos.sl)) {
                closePosition(p, pos, "СТОП", price, now, takerExit = true,
                    tag2 = "закрытие 5м ${fmt(deadBar.close)} за стопом ${fmt(pos.sl)}")
                dirty = true
                continue
            }
            if (B4Logic.reclaimInvalid(pos.longSide, pos.levelPrice, closed)) {
                // vc418 F4: инвалидация переведена из принудительного выхода в
                // shadow-маркер (реестр 16.12: 19 выходов по −0.44R в среднем резали
                // живые структурные сделки); позиция живёт по стоп-модели 5м/дизастеру.
                // F2: провал реклейма один раз идёт в счёт анти-ножа.
                if (!pos.invShadow) {
                    pos = pos.copy(invShadow = true)
                    positions = positions.map { if (it.id == pos.id) pos else it }
                    registerKnifeFail(p, pos.symbol, now)
                    log("ИНВАЛИДАЦИЯ-ТЕНЬ", pos.symbol,
                        "два закрытых 5м-бара обратно за пулом ${fmt(pos.levelPrice)} — " +
                            "провал реклейма в счёт анти-ножа (vc418 F2/F4), позиция " +
                            "живёт по стоп-модели")
                    dirty = true
                }
            } else if (pos.invShadow) {
                pos = pos.copy(invShadow = false)
                positions = positions.map { if (it.id == pos.id) pos else it }
                log("ИНВАЛИДАЦИЯ-ТЕНЬ", pos.symbol,
                    "реклейм восстановлен — shadow-маркер снят")
                dirty = true
            }
            if (pos.stage == 1 && closed.size >= 4) {
                val trail = B4Logic.trailingStop(pos.longSide, pos.sl, closed)
                if (trail != pos.sl) {
                    pos = pos.copy(sl = trail)
                    positions = positions.map { if (it.id == pos.id) pos else it }
                    log("ТРЕЙЛИНГ", pos.symbol, "структурный стоп раннера → ${fmt(trail)}")
                    dirty = true
                }
            }
            if (p.directionFilterEnabled) {
                val higher = DirectionEngine.direction(api, pos.symbol, now)
                if (!DirectionEngine.allow(higher, pos.longSide)) {
                    // vc412 SHADOW: противоречие согласия ТФ НЕ закрывает позицию.
                    // Одна запись на смену состояния; стоп-модель 5м / дизастер-
                    // кеп / стагнация продолжают работать (без continue — выходы
                    // внизу цикла не пропускаются). Выгода отключения выходов
                    // не доказана — режим накопления статистики.
                    if (!pos.tfInvalid) {
                        pos = pos.copy(tfInvalid = true)
                        positions = positions.map { if (it.id == pos.id) pos else it }
                        log("ТФ-ТЕНЬ", pos.symbol,
                            "позиция против согласия: ${DirectionEngine.dirText(higher)} — " +
                                "forced-exit отключён (vc412), учёт в shadow")
                        dirty = true
                    }
                } else if (pos.tfInvalid) {
                    pos = pos.copy(tfInvalid = false)
                    positions = positions.map { if (it.id == pos.id) pos else it }
                    log("ТФ-ТЕНЬ", pos.symbol,
                        "согласие восстановлено: ${DirectionEngine.dirText(higher)}")
                    dirty = true
                }
            }
            if (B4Logic.stagnationDue(pos.lastProgressMs, pos.timeStopDurMs, now)) {
                closePosition(p, pos, "СТАГНАЦИЯ", price, now, takerExit = true,
                    tag2 = "нет нового MFE ${pos.timeStopDurMs / 60_000} мин · " +
                        "MFE ${fmt(pos.mfeR)}R / MAE ${fmt(pos.maeR)}R")
                dirty = true
                continue
            }
            if (now - LivePriceFeed.lastTickMillis(pos.symbol) > 120_000L) {
                managePrice(p, pos.symbol, price, now)
            }
        }
        if (dirty) persist(p)
    }

    /** Полное закрытие позиции (оставшегося qty) с нетто-учётом по ногам. */
    @Synchronized
    private fun closePosition(p: Prefs, pos: Position, tag: String, exit: Double,
                              now: Long, takerExit: Boolean, tag2: String = "") {
        val dir = if (pos.longSide) 1.0 else -1.0
        val actualExit = if (takerExit)
            com.cryptobot.app.engine.SimFillModel.takerFill(!pos.longSide, exit).price else exit
        val feePct = if (takerExit) TAKER_FEE_PCT else MAKER_FEE_PCT
        val netLeg = (actualExit - pos.entry) * dir * pos.qty -
            pos.qty * actualExit * feePct / 100.0
        // входная нога — по виду фила (R296): отдыхающий лимит maker,
        // рыночный с рождения/гэп — taker
        val entryFeePct = if (pos.entryMaker) MAKER_FEE_PCT else TAKER_FEE_PCT
        val entryFees = pos.initQty * pos.entry * entryFeePct / 100.0
        val net = pos.realizedNet + netLeg - entryFees + pos.fundingNet
        todayNet += net
        closedToday++
        if (net > 0) winsToday++
        addCellStat(p, pos.group, pos.longSide, net)
        // R403 «АНТИНОЖ»: провал модели на стадии 0 (СТОП/ДИЗАСТЕР) ведёт счёт
        // серии по символу; любой другой исход серию сбрасывает.
        // vc418 F2: защитный БЕ-выход (beMoved) — защита прибыли, не провал модели
        if ((tag == "СТОП" || tag == "ДИЗАСТЕР") && pos.stage == 0 && !pos.beMoved)
            registerKnifeFail(p, pos.symbol, now)
        else clearKnifeFails(p, pos.symbol)
        // vc418 F2 «АНТИДОГОН»: кулдаун символа после минуса стадии 0 (догон
        // SUI×4 / WLD×3 / MSTR×3 за день, реестр 16.12) + дневной нетто для лимита −1R
        if (net < 0.0 && pos.stage == 0 && !pos.beMoved)
            setCooldown(p, pos.symbol, now + COOLDOWN_AFTER_LOSS_MS)
        addDayNet(p, pos.symbol, net)
        // R391: досягаемость финальных TP + накопительная статистика + слот
        if (tag == "TP1") CapsuleCum.recordTp(p, "B4", 1)
        if (tag == "TP2") CapsuleCum.recordTp(p, "B4", 2)
        CapsuleCum.recordClose(p, "B4", pos.symbol, net, now)
        CapsuleExposure.release("B4", pos.symbol, pos.longSide)
        positions = positions.filter { it.id != pos.id }
        log(tag, pos.symbol,
            "${pos.group}|${if (pos.longSide) "L" else "S"} ${pos.profile} закрыт @ " +
                "${fmt(actualExit)} → нетто ${fmtS(net)} USDT (жизнь " +
                "${(now - pos.fillMs) / 60_000} мин, стадия ${pos.stage}, " +
                "MFE ${fmt(pos.mfeR)}R / MAE ${fmt(pos.maeR)}R)" +
                (if (tag2.isNotEmpty()) " · $tag2" else ""))
        recordTrade(p, pos, tag, actualExit, net, now, tag2)
        persist(p)
    }

    private fun recordTrade(p: Prefs, pos: Position, reason: String, exit: Double,
                            net: Double, now: Long, detail: String) {
        val arr = runCatching { JSONArray(p.b4cTradeLedger) }.getOrElse { JSONArray() }
        val risk = pos.initQty * pos.entry * pos.riskPct0 / 100.0
        val o = JSONObject()
        o.put("ts", now); o.put("id", pos.id); o.put("s", pos.symbol)
        o.put("side", if (pos.longSide) "L" else "S"); o.put("cell", pos.group)
        o.put("entry", pos.entry); o.put("exit", exit); o.put("net", net)
        o.put("r", if (risk > 0.0) net / risk else 0.0)
        o.put("mfe", pos.mfeR); o.put("mae", pos.maeR); o.put("stage", pos.stage)
        o.put("reason", reason); o.put("detail", detail); o.put("funding", pos.fundingNet)
        arr.put(o)
        while (arr.length() > 2000) arr.remove(0)
        p.b4cTradeLedger = arr.toString()
    }

    fun tradeLedger(): List<String> {
        val p = prefs ?: return emptyList()
        val arr = runCatching { JSONArray(p.b4cTradeLedger) }.getOrElse { return emptyList() }
        val f = java.text.SimpleDateFormat("dd.MM HH:mm:ss", java.util.Locale.US)
        return (arr.length() - 1 downTo 0).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            "${f.format(java.util.Date(o.optLong("ts")))} | ${o.optString("s")} " +
                "${o.optString("side")} | ${o.optString("reason")} | " +
                "${fmtS(o.optDouble("net"))} USDT | ${fmt(o.optDouble("r"))}R | " +
                "MFE ${fmt(o.optDouble("mfe"))} / MAE ${fmt(o.optDouble("mae"))}"
        }
    }

    // ---- R403 «АНТИНОЖ»: карантин символа после серии провалов модели ----

    private fun knifeBlockedUntil(p: Prefs, symbol: String): Long = runCatching {
        JSONObject(p.b4cKnifeJson).optJSONObject(symbol)?.optLong("u", 0L) ?: 0L
    }.getOrDefault(0L)

    private fun registerKnifeFail(p: Prefs, symbol: String, now: Long) {
        val root = runCatching { JSONObject(p.b4cKnifeJson) }.getOrElse { JSONObject() }
        val o = root.optJSONObject(symbol) ?: JSONObject()
        val f = o.optInt("f", 0) + 1
        o.put("f", f)
        if (f >= KNIFE_MAX_FAILS) {
            o.put("f", 0)
            o.put("u", now + KNIFE_QUARANTINE_MS)
            log("КАРАНТИН", symbol,
                "$KNIFE_MAX_FAILS провала модели подряд — карантин ножа на " +
                    "${KNIFE_QUARANTINE_MS / 3_600_000}ч (R403)")
        }
        root.put(symbol, o)
        p.b4cKnifeJson = root.toString()
    }

    private fun clearKnifeFails(p: Prefs, symbol: String) {
        val root = runCatching { JSONObject(p.b4cKnifeJson) }.getOrElse { return }
        val o = root.optJSONObject(symbol) ?: return
        if (o.optInt("f", 0) == 0) return
        o.put("f", 0)
        root.put(symbol, o)
        p.b4cKnifeJson = root.toString()
    }

    // ---- vc418 F2 «АНТИДОГОН»: кулдаун символа + дневной нетто ----

    private fun cooldownUntil(p: Prefs, symbol: String): Long = runCatching {
        JSONObject(p.b4cCooldownJson).optLong(symbol, 0L)
    }.getOrDefault(0L)

    private fun setCooldown(p: Prefs, symbol: String, untilMs: Long) {
        val root = runCatching { JSONObject(p.b4cCooldownJson) }.getOrElse { JSONObject() }
        root.put(symbol, untilMs)
        p.b4cCooldownJson = root.toString()
    }

    private fun dayNetOf(p: Prefs, symbol: String): Double = runCatching {
        JSONObject(p.b4cDayNetJson).optDouble(symbol, 0.0)
    }.getOrDefault(0.0)

    private fun addDayNet(p: Prefs, symbol: String, net: Double) {
        val root = runCatching { JSONObject(p.b4cDayNetJson) }.getOrElse { JSONObject() }
        root.put(symbol, root.optDouble(symbol, 0.0) + net)
        p.b4cDayNetJson = root.toString()
    }

    /** R403: ручное закрытие позиции из карточки монеты (маркет, taker). */
    fun manualClose(p: Prefs, positionId: String): Boolean {
        val pos = positions.firstOrNull { it.id == positionId } ?: return false
        val price = LivePriceFeed.priceIfFresh(pos.symbol).takeIf { it > 0 }
            ?: return false
        closePosition(p, pos, "РУЧНОЕ", price, System.currentTimeMillis(),
            takerExit = true, tag2 = "ручное закрытие из карточки монеты (R403)")
        return true
    }

    // ---- статистика ячеек «группа|сторона» (своя, вместо CellTable роутера) ----

    private fun addCellStat(p: Prefs, group: String, longSide: Boolean, net: Double) {
        val key = "$group|${if (longSide) "L" else "S"}"
        val root = runCatching { JSONObject(p.b4cCellStats) }.getOrElse { JSONObject() }
        val a = root.optJSONArray(key) ?: JSONArray().put(0).put(0).put(0.0)
        root.put(key, JSONArray().put(a.optInt(0) + 1)
            .put(a.optInt(1) + if (net > 0.0) 1 else 0)
            .put(a.optDouble(2) + net))
        p.b4cCellStats = root.toString()
    }

    // ================= ЖУРНАЛ (своё кольцо) =================

    private const val WS_OWNER = "B4C"

    private fun log(kind: String, symbol: String, text: String) {
        val p = prefs ?: return
        val arr = runCatching { JSONArray(p.b4cJournal) }.getOrElse { JSONArray() }
        val o = JSONObject()
        o.put("ts", System.currentTimeMillis()); o.put("k", kind)
        o.put("s", symbol); o.put("t", text)
        arr.put(o)
        while (arr.length() > JOURNAL_CAP) arr.remove(0)
        p.b4cJournal = arr.toString()
    }

    fun journal(): List<String> {
        val p = prefs ?: return emptyList()
        val arr = runCatching { JSONArray(p.b4cJournal) }.getOrElse { return emptyList() }
        val out = ArrayList<String>()
        val f = java.text.SimpleDateFormat("dd.MM HH:mm:ss", java.util.Locale.US)
        for (i in arr.length() - 1 downTo 0) {
            val o = arr.optJSONObject(i) ?: continue
            out.add("${f.format(java.util.Date(o.optLong("ts")))} | ${o.optString("k")} | " +
                "${o.optString("s")} | ${o.optString("t")}")
        }
        return out
    }

    /** Живые свипы дозора (для UI): краткий список PIERCING. */
    fun liveSweepsInfo(): List<String> = synchronized(lock) {
        sweeps.values.filter { it.state == SweepState.PIERCING }.map {
            "${it.symbol} ${it.group}|${if (it.isLong) "L" else "S"} уровень " +
                "${fmt(it.levelPrice)} · глубина ${"%.3f".format(it.depthPctNow)}% · " +
                "v${it.version}"
        }
    }

    // ================= СТОЙКОСТЬ =================

    private fun persist(p: Prefs) {
        val arr = JSONArray()
        for (x in positions) {
            val o = JSONObject()
            o.put("id", x.id); o.put("s", x.symbol); o.put("l", x.longSide)
            o.put("g", x.group); o.put("lt", x.levelType.name); o.put("lp", x.levelPrice)
            o.put("e", x.entry); o.put("em", x.entryMaker); o.put("sl", x.sl)
            o.put("iq", x.initQty); o.put("q", x.qty)
            o.put("t1", x.tp1); o.put("t2", x.tp2)
            o.put("t1f", x.tp1Frac); o.put("t2f", x.tp2Frac)
            o.put("pf", x.profile); o.put("c", x.createdAtMs); o.put("f", x.fillMs)
            o.put("ts", x.timeStopMs); o.put("td", x.timeStopDurMs)
            o.put("st", x.stage); o.put("be", x.beMoved); o.put("rn", x.realizedNet)
            o.put("s0", x.riskPct0); o.put("mfe", x.mfeR); o.put("mae", x.maeR)
            o.put("prog", x.lastProgressMs); o.put("fund", x.fundingNet)
            o.put("fl", x.lastFundingMs); o.put("fn", x.nextFundingMs)
            o.put("tfi", x.tfInvalid); o.put("inv", x.invShadow)
            arr.put(o)
        }
        p.b4cPositions = arr.toString()
        val par = JSONArray()
        for (x in pendings) {
            val o = JSONObject()
            o.put("id", x.id); o.put("s", x.symbol); o.put("l", x.longSide)
            o.put("g", x.group); o.put("lt", x.levelType.name); o.put("lp", x.levelPrice)
            o.put("e", x.entry); o.put("sl", x.sl); o.put("s0", x.slPct0)
            o.put("q", x.qty); o.put("r", x.riskUsdt)
            o.put("t1", x.tp1); o.put("t2", x.tp2)
            o.put("t1f", x.tp1Frac); o.put("t2f", x.tp2Frac)
            o.put("pf", x.profile); o.put("pm", x.pierceMs); o.put("x", x.expireMs)
            o.put("td", x.timeBoxDurMs); o.put("at", x.atr1h); o.put("sw", x.sweepId)
            o.put("fn", x.nextFundingMs)
            par.put(o)
        }
        p.b4cPending = par.toString()
        p.b4cTodayNet = todayNet
        p.b4cClosedToday = closedToday
        p.b4cWinsToday = winsToday
    }

    private fun restore() {
        val p = prefs ?: return
        val arr = runCatching { JSONArray(p.b4cPositions) }.getOrElse { JSONArray() }
        val pos = ArrayList<Position>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            pos += Position(o.optString("id"), o.optString("s"), o.optBoolean("l", true),
                o.optString("g", "PD"),
                runCatching { LevelType.valueOf(o.optString("lt")) }
                    .getOrDefault(LevelType.EQL),
                o.optDouble("lp"), o.optDouble("e"), o.optBoolean("em", true),
                o.optDouble("sl"),
                o.optDouble("iq"), o.optDouble("q"),
                o.optDouble("t1"), o.optDouble("t2"),
                o.optDouble("t1f", 1.0), o.optDouble("t2f"),
                o.optString("pf", "DEF"), o.optLong("c"), o.optLong("f"),
                o.optLong("ts"), o.optLong("td"),
                o.optInt("st"), o.optBoolean("be"), o.optDouble("rn"),
                optFinite(o, "s0", abs(o.optDouble("e") - o.optDouble("sl")) /
                    o.optDouble("e", 1.0) * 100.0),
                // R406: legacy R403 не содержит новых полей. optDouble(key) без
                // fallback возвращает NaN → PnL NaN и JSONException на persist/close.
                optFinite(o, "mfe", 0.0), optFinite(o, "mae", 0.0),
                o.optLong("prog", o.optLong("f")), optFinite(o, "fund", 0.0),
                o.optLong("fl"), o.optLong("fn"), o.optBoolean("tfi"),
                o.optBoolean("inv"))
        }
        positions = pos
        val par = runCatching { JSONArray(p.b4cPending) }.getOrElse { JSONArray() }
        val pen = ArrayList<Pending>()
        val now = System.currentTimeMillis()
        for (i in 0 until par.length()) {
            val o = par.optJSONObject(i) ?: continue
            if (o.optLong("x") <= now) continue   // протухшие заявки не воскрешаем
            pen += Pending(o.optString("id"), o.optString("s"), o.optBoolean("l", true),
                o.optString("g", "PD"),
                runCatching { LevelType.valueOf(o.optString("lt")) }
                    .getOrDefault(LevelType.EQL),
                o.optDouble("lp"), o.optDouble("e"), o.optDouble("sl"),
                o.optDouble("s0", 0.05), o.optDouble("q"), o.optDouble("r"),
                o.optDouble("t1"), o.optDouble("t2"),
                o.optDouble("t1f", 1.0), o.optDouble("t2f"),
                o.optString("pf", "DEF"), o.optLong("pm"), o.optLong("x"),
                o.optLong("td"), o.optDouble("at"), o.optString("sw"), o.optLong("fn"))
        }
        pendings = pen
        todayNet = p.b4cTodayNet
        closedToday = p.b4cClosedToday
        winsToday = p.b4cWinsToday
        // R391: перерегистрация занятых слотов после рестарта
        pos.forEach { CapsuleExposure.rehydrate("B4", it.symbol, it.longSide) }
        pen.forEach { CapsuleExposure.rehydrate("B4", it.symbol, it.longSide) }
        // живые свипы НЕ персистятся: трекинг стопа заявок после рестарта
        // ведётся от замороженного sl (движок делал так же до R288)
    }

    /** Числовая граница restore: отсутствующие/NaN/Inf не попадают в SIM и JSON. */
    private fun optFinite(o: JSONObject, key: String, fallback: Double): Double {
        val safeFallback = fallback.takeIf { it.isFinite() } ?: 0.0
        return o.optDouble(key, safeFallback).takeIf { it.isFinite() } ?: safeFallback
    }

    private fun fmt(v: Double): String {
        val a = abs(v)
        val d = when { a >= 100 -> 2; a >= 1 -> 4; a >= 0.01 -> 6; else -> 8 }
        return "%.${d}f".format(v)
    }
    private fun fmtS(v: Double): String = (if (v >= 0.0) "+" else "") + "%.2f".format(v)
}
