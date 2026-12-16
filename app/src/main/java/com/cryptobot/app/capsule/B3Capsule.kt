package com.cryptobot.app.capsule

import android.content.Context
import com.cryptobot.app.bybit.BybitApi
import com.cryptobot.app.bybit.BybitEnv
import com.cryptobot.app.data.Candle
import com.cryptobot.app.data.Prefs
import com.cryptobot.app.data.Ticker
import com.cryptobot.app.engine.DirectionEngine
import com.cryptobot.app.engine.SimFillModel
import com.cryptobot.app.engine.WalletMirror
import com.cryptobot.app.scanner.ScannerTfStats
import com.cryptobot.app.scanner.SweepDetector
import com.cryptobot.app.scanner.SweepDir
import com.cryptobot.app.scanner.SweepEvent
import com.cryptobot.app.scanner.SweepLevel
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
 * B3 v2 «СВИП-СНАЙПЕР» — автономный REST-only SIM-контур Bybit V5.
 *
 * Событие levelId+direction+pierceTime проходит ARMED→PIERCING→RETURNED→
 * ACCEPTED→ENTRY→MANAGE→EXIT. Исторический возврат 1H только вооружает
 * свежий retest. Вход — после acceptance на правильной стороне уровня.
 * Позиции и кандидаты резервируют слоты: 5/5 = MANAGE ONLY, ноль discovery.
 * WebSocket, LivePriceFeed и tick-listeners не используются вообще.
 *
 * vc412 (решение Ali 14.12): ИНВАЛИДАЦИЯ_ТФ больше НЕ закрывает позицию —
 * противоречие с UI (R413 заявлен фильтром входа). Противоречие согласия
 * 1H/4H учитывается в shadow («ТФ-ТЕНЬ», один раз на смену состояния),
 * позиция живёт до структурных выходов (стоп/reclaim/TP/стагнация).
 *
 * vc415 «Б3-5» (решение Ali 16.12): (1) пол риска из закона издержек IHG-4
 * (4× круговых taker-издержек ≈ 0.44%, зеркало Б2-4) — прижатый к экстремуму
 * свипа стоп РАСШИРЯЕТСЯ до пола вместо отказа от сетапа (корневая причина
 * нуля сделок 13–16.12: воронка 10→3→0 на коридоре риска); (2) accept-гейт
 * логирует КОНКРЕТНУЮ причину отказа (зеркало quality gate); (3) жёсткая
 * гребёнка R413 по монете заменена зонтиком BTC/ETH (матрица политик
 * направления: разнобой → стоять, null → fail-open).
 */
object B3Capsule {
    const val BARS_TF = 300
    const val MIN_BARS_TF = 60
    const val BARS_1H = 220
    const val MIN_BARS_1H = 200
    const val BARS_4H = 200
    const val MIN_BARS_4H = 60
    const val TTL_1H_MS = 15L * 60_000L
    const val TTL_4H_MS = 60L * 60_000L
    const val TTL_TF_MS = 180_000L
    const val SCAN_OFFSET_MS = 7_000L
    const val TICK_MS = 20_000L
    const val UNIVERSE_N = 80
    const val UNIVERSE_MIN_TURNOVER = 20_000_000.0
    const val SL_BUFFER_MIN_ATR = 0.3
    const val SL_JITTER_MAX_FRAC = 0.35
    const val RISK_MIN_PCT = 0.25
    const val RISK_MAX_PCT = 2.5
    const val SWEEP_FRESH_MS = 4L * 3_600_000L
    const val CHASE_MAX_ATR1H = 0.75
    const val OPEN_PIERCE_TF_MAX_MIN = 30
    const val TP1_FRAC = 0.50
    const val TP2_FRAC = 0.30
    const val RR2_NET_MIN = 1.8
    const val TIME_STOP_MAX_MS = 6L * 3_600_000L
    const val R3_LIMIT_MS = 2L * 3_600_000L
    const val BTC_HARD_PCT = 5.0
    const val SPREAD_MAX_PCT = 0.10
    const val MAKER_FEE_PCT = 0.02
    const val TAKER_FEE_PCT = 0.055
    const val BE_FEE_ROUND_PCT = 2.0 * TAKER_FEE_PCT * 1.1
    const val JOURNAL_CAP = 400
    const val DEPOSIT_DEF = 1000.0
    const val HEARTBEAT_MS = 5L * 60_000L   // vc412: «СКАН» в журнал не чаще раза в 5 мин

    enum class Setup { R1, R2, R3 }

    data class Candidate(
        val id: String, val symbol: String, val longSide: Boolean,
        val levelId: String, val levelType: String, val levelPrice: Double,
        val pierceMs: Long, val state: B3Logic.EventState,
        val extremum: Double, val returnedMs: Long,
        val awaitingRetest: Boolean, val retestSeen: Boolean,
        val deadlineMs: Long, val tfMin: Int, val atrTf: Double, val atr1h: Double,
        val volRatio: Double, val wickPct: Double, val depthPct: Double,
        val funding: Double, val nextFundingMs: Long, val confKind: String,
    )

    data class Position(
        val id: String, val symbol: String, val longSide: Boolean,
        val setup: Setup = Setup.R3,
        val eventId: String = id,
        val levelPrice: Double = 0.0,
        val entry: Double, val sl: Double, val initQty: Double, val qty: Double,
        val tp1: Double, val tp2: Double,
        val bornMs: Long, val riskUsdt: Double,
        val riskPct0: Double = abs(entry - sl) / entry * 100.0,
        val atrTf: Double = 0.0, val tfMin: Int = B3Logic.BASE_TF_MIN,
        val timeStopDurMs: Long = TIME_STOP_MAX_MS,
        val stage: Int = 0, val beMoved: Boolean = false,
        val trailArmed: Boolean = false, val peak: Double = entry,
        val realizedNet: Double = 0.0,
        val mfeR: Double = 0.0, val maeR: Double = 0.0,
        val lastProgressMs: Long = bornMs,
        val fundingNet: Double = 0.0,
        val nextFundingMs: Long = 0L, val lastFundingMs: Long = 0L,
        val feesPaid: Double = initQty * entry * TAKER_FEE_PCT / 100.0,
        val volRatio: Double = 0.0, val wickPct: Double = 0.0,
        val depthPct: Double = 0.0,
        // vc412: маркер shadow-учёта противоречия согласия ТФ (без закрытия)
        val tfInvalid: Boolean = false,
    )

    internal data class Plan(
        val entry: Double, val sl: Double, val slPct: Double,
        val tp1: Double, val tp2: Double, val rrNet: Double,
        val timeStopDurMs: Long, val why: String,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile private var started = false
    @Volatile private var prefs: Prefs? = null
    private val tfSeries = KlineSeriesCache(BARS_TF, MIN_BARS_TF, TTL_TF_MS)
    private val h1Series = KlineSeriesCache(BARS_1H, MIN_BARS_1H, TTL_1H_MS)
    private val h4Series = KlineSeriesCache(BARS_4H, MIN_BARS_4H, TTL_4H_MS)
    private val m5Series = KlineSeriesCache(40, 8, 60_000L)
    @Volatile private var nextScanAtMs = 0L
    @Volatile private var tfMinUsed = B3Logic.BASE_TF_MIN
    private val handledEvents = LinkedHashSet<String>()
    @Volatile private var lastHeartbeatMs = 0L
    @Volatile private var restFails = 0

    @Volatile var positions: List<Position> = emptyList(); private set
    @Volatile var activeCandidates: List<Candidate> = emptyList(); private set
    @Volatile var lastPassInfo: String = "ещё не было прохода"; private set
    @Volatile var todayNet: Double = 0.0; private set
    @Volatile var closedToday: Int = 0; private set
    @Volatile var winsToday: Int = 0; private set
    @Volatile var lastPrices: Map<String, Double> = emptyMap(); private set
    @Volatile var tfLabelNow: String = "15м"; private set

    fun fmtP(v: Double): String = fmt(v)

    fun depositLimit(p: Prefs): Double {
        if (p.b3cDepositAuto) {
            val snap = WalletMirror.snap.value
            if (snap != null && snap.isFresh(System.currentTimeMillis()) && snap.equity > 0)
                return snap.equity
        }
        return p.b3cDepositManualUsdt.takeIf { it > 0.0 } ?: DEPOSIT_DEF
    }

    fun depositModeLabel(p: Prefs): String = if (p.b3cDepositAuto) {
        val snap = WalletMirror.snap.value
        if (snap != null && snap.isFresh(System.currentTimeMillis()) && snap.equity > 0)
            "авто · кошелёк Bybit" else "авто · кошелёк недоступен → ручной"
    } else "ручной"

    fun setupStatsLines(p: Prefs): List<String> {
        val root = runCatching { JSONObject(p.b3cSetupStats) }.getOrElse { return emptyList() }
        return Setup.entries.map { s ->
            val a = root.optJSONArray(s.name)
            if (a == null || a.optInt(0) == 0) "${s.name}: сделок нет" else {
                val cl = a.optInt(0); val w = a.optInt(1); val net = finite(a.optDouble(2))
                "${s.name}: $cl сд. · WR ${w * 100 / cl}% · нетто ${fmtS(net)} USDT"
            }
        }
    }

    fun isEnabled(context: Context): Boolean = Prefs(context).b3cEnabled

    fun ensureLoop(context: Context) {
        if (started) return
        started = true
        prefs = Prefs(context.applicationContext)
        restore()
        nextScanAtMs = System.currentTimeMillis() + 20_000L
        scope.launch(com.cryptobot.app.data.TrafficMeter.asElement(
            com.cryptobot.app.data.TrafficMeter.B3C)) {
            while (true) {
                val p = prefs
                if (p != null && p.b3cEnabled) {
                    runCatching { tick(p) }.onFailure { e ->
                        log("ОШИБКА", "—", "тик упал: ${e.javaClass.simpleName}: ${e.message}")
                    }
                }
                delay(TICK_MS)
            }
        }
    }

    /** MANAGE не зависит от DISCOVERY. В паузе между проходами холостых запросов нет. */
    private suspend fun tick(p: Prefs) {
        val now = System.currentTimeMillis()
        rollDay(p, now)
        val maxOpen = p.b3cMaxOpen.coerceIn(1, 5)
        val discovery = B3Logic.discoveryEnabled(positions.size, activeCandidates.size, maxOpen)
        val discoveryDue = discovery && now >= nextScanAtMs
        if (positions.isEmpty() && activeCandidates.isEmpty() && !discoveryDue) return

        val api = BybitApi("", "", BybitEnv.MAINNET)
        val tickers = runCatching { api.tickers("linear") }.getOrElse {
            restFails++
            lastPrices = emptyMap() // не показывать устаревший снимок как свежую REST-цену
            lastPassInfo = "REST ticker недоступен — защитное состояние сохранено"
            heartbeat(p, now, "REST ОШИБКА (подряд $restFails)")
            return
        }
        restFails = 0
        lastPrices = tickers.associate { it.symbol to it.lastPrice }
        managePositions(p, api, tickers, now)
        manageCandidates(p, api, tickers, now)

        val discoveryNow = B3Logic.discoveryEnabled(
            positions.size, activeCandidates.size, maxOpen)
        if (discoveryNow && now >= nextScanAtMs) {
            runCatching { runDiscovery(p, api, tickers, now) }.onFailure { e ->
                log("ОШИБКА", "—", "проход упал: ${e.javaClass.simpleName}: ${e.message}")
            }
            val barMs = tfMinUsed * 60_000L
            nextScanAtMs = (now / barMs + 1) * barMs + SCAN_OFFSET_MS
        }
        heartbeat(p, now, if (discoveryNow) "discovery вкл" else "MANAGE ONLY")
        if (!discoveryNow) {
            lastPassInfo = "MANAGE ONLY · слоты ${positions.size + activeCandidates.size}/$maxOpen " +
                "(позиции ${positions.size}, кандидаты ${activeCandidates.size}) · " +
                "DISCOVERY OFF, поисковых запросов 0 · нетто дня ${fmtS(todayNet)}"
        }
    }

    /** vc412: агрегированный heartbeat «СКАН» — ноль сделок диагностируем из журнала. */
    private fun heartbeat(p: Prefs, now: Long, note: String) {
        if (now - lastHeartbeatMs < HEARTBEAT_MS) return
        lastHeartbeatMs = now
        log("СКАН", "—",
            "поз ${positions.size} · канд ${activeCandidates.size}/${p.b3cMaxOpen} · " +
                "закрыто сегодня $closedToday · нетто ${fmtS(todayNet)} · " +
                "воронка ${funnel.joinToString("/")} · R413-reject $r413Rejects · " +
                "REST-ошибок $restFails · $note")
    }

    @Volatile private var funnel = IntArray(7)
    @Volatile private var r413Rejects = 0
    private fun bump(idx: Int) { funnel[idx] = funnel[idx] + 1 }

    private fun rollDay(p: Prefs, now: Long) {
        val dayKey = now / 86_400_000L
        if (p.b3cDayKey != dayKey) {
            p.b3cDayKey = dayKey
            todayNet = 0.0; closedToday = 0; winsToday = 0
            funnel = IntArray(7)
            r413Rejects = 0
            restFails = 0
            p.b3cSetupStats = "{}"
            persist(p)
        }
    }

    // ================= DISCOVERY: только при свободных слотах =================

    private suspend fun runDiscovery(p: Prefs, api: BybitApi,
                                     tickers: List<Ticker>, now: Long) {
        // AUTO переведён в shadow: базовый торговый ТФ всегда 15m. Статистика
        // смены ТФ больше не управляет входами; TF входа замораживается в ledger.
        tfMinUsed = if (p.scannerTfB3Mode.equals("AUTO", true)) B3Logic.BASE_TF_MIN
            else p.scannerTfB3Mode.toIntOrNull()?.takeIf { it in listOf(5, 15, 30, 60, 240, 720) }
                ?: B3Logic.BASE_TF_MIN
        tfLabelNow = tfLabel(tfMinUsed) +
            if (p.scannerTfB3Mode.equals("AUTO", true)) " · AUTO shadow" else " · ручной"
        val btc24hPct = (tickers.firstOrNull { it.symbol == "BTCUSDT" }
            ?.price24hPcnt ?: 0.0) * 100.0
        val universe = CapsuleCommon.battleUniverse(tickers, UNIVERSE_N, UNIVERSE_MIN_TURNOVER)
        val emissions = loadEmissions(p)
        var scanned = 0; var born = 0
        for (t in universe) {
            if (!B3Logic.discoveryEnabled(positions.size, activeCandidates.size,
                    p.b3cMaxOpen)) break
            if (positions.any { it.symbol == t.symbol } ||
                activeCandidates.any { it.symbol == t.symbol }) continue
            scanned++
            val cTf = tfSeries.get(api, t.symbol, tfMinUsed, now) ?: continue
            val atrTf = SweepDetector.atr(cTf)
            if (atrTf <= 0.0) continue
            val c1h = h1Series.get(api, t.symbol, 60, now) ?: continue
            val atr1h = SweepDetector.atr(c1h)
            if (atr1h <= 0.0) continue
            val c4h = h4Series.get(api, t.symbol, 240, now) ?: continue
            val levels = SweepLevels.build(c1h, now, atr1h, c4h)
            if (levels.isEmpty()) continue
            bump(1)

            var created = false
            val confirmed = SweepDetector.detectConfirmed1h(levels, c1h, t.fundingRate)
            if (confirmed != null && confirmed.returnTimeMs > 0L &&
                now - confirmed.returnTimeMs <= SWEEP_FRESH_MS) {
                created = beginCandidate(p, t, confirmed, tfMinUsed, atrTf, atr1h,
                    now, awaitingRetest = true, returnedMs = 0L, confKind = "1H → свежий retest")
            }
            if (!created && tfMinUsed <= OPEN_PIERCE_TF_MAX_MIN) {
                val open = SweepDetector.detectOpenPierce(levels, c1h, t.lastPrice,
                    now, t.fundingRate)
                if (open != null) {
                    val last = cTf.lastOrNull()
                    val backInside = last != null && if (open.dir == SweepDir.DOWN)
                        last.close > open.level.price else last.close < open.level.price
                    if (backInside && last != null) {
                        created = beginCandidate(p, t, open, tfMinUsed, atrTf, atr1h,
                            now, awaitingRetest = false,
                            returnedMs = last.startTime + tfMinUsed * 60_000L,
                            confKind = "возврат ${tfLabel(tfMinUsed)}")
                    }
                }
            }
            if (created) {
                bump(2)
                emissions["${Setup.R3.name}|${t.symbol}"] = now
                born++
            }
        }
        if (born > 0) {
            saveEmissions(p, emissions)
            persist(p)
        }
        lastPassInfo = "REST · ТФ ${tfLabel(tfMinUsed)} · крипто-юнивёрс ${universe.size}, " +
            "просканировано $scanned, новых событий $born · позиции ${positions.size}, " +
            "кандидаты ${activeCandidates.size}, слоты ${p.b3cMaxOpen} · нетто дня ${fmtS(todayNet)}\n" +
            "воронка: уровни ${funnel[1]} → события ${funnel[2]} → догон-ок ${funnel[3]} → " +
            "риск ${funnel[4]} → экономика ${funnel[5]} → ENTRY ${funnel[6]}"
    }

    private fun eventId(t: Ticker, sw: SweepEvent): String =
        "B3|${t.symbol}|${sw.level.id}|${sw.dir.name}|${sw.pierceTimeMs}"

    /** Одно событие = один кандидат; reject/expiry помечаются обработанными без спама. */
    private fun beginCandidate(
        p: Prefs, t: Ticker, sw: SweepEvent, tfMin: Int, atrTf: Double, atr1h: Double,
        now: Long, awaitingRetest: Boolean, returnedMs: Long, confKind: String,
    ): Boolean {
        val id = eventId(t, sw)
        if (id in handledEvents || activeCandidates.any { it.id == id } ||
            positions.any { it.eventId == id }) return false
        val longSide = sw.dir == SweepDir.DOWN
        fun reject(reason: String): Boolean {
            markHandled(p, id)
            log("ПРОПУСК", t.symbol, "$id · $reason")
            return false
        }
        if (!B3Logic.qualityAccepted(sw, t.fundingRate))
            return reject("quality gate: объём ×${fmt(sw.volRatio)}, фитиль ${fmt(sw.wickPct)}, " +
                "глубина ${fmt(sw.depthPct)}%, funding ${fmt(t.fundingRate * 100.0)}%")
        // vc419 «Б3-6»: свинг/широкие уровни с грубым стопом за коридором не
        // резервируют слот (BARD SWING_4H 17.12: риск 21.87% — умирал в accept-гейте)
        if (!B3Logic.roughStopWithinCorridor(sw.level.price, sw.pierceExtremum, RISK_MAX_PCT))
            return reject("грубый стоп уровня вне коридора ≤ ${fmt(RISK_MAX_PCT)}% (vc419)")
        if (t.spreadPct > SPREAD_MAX_PCT)
            return reject("execution: спред ${fmt(t.spreadPct)}% > $SPREAD_MAX_PCT%")
        if (!B3Logic.discoveryEnabled(positions.size, activeCandidates.size, p.b3cMaxOpen))
            return false
        if (!B3Logic.directionalAllowed(longSide,
                positions.map { it.longSide } + activeCandidates.map { it.longSide }))
            return reject("портфельный cap: уже ${B3Logic.MAX_SAME_SIDE} события этой стороны")
        val lastEmission = emissionsSnapshot(p)["${Setup.R3.name}|${t.symbol}"] ?: 0L
        if (now - lastEmission < R3_LIMIT_MS) return reject("эмиссия R3 ≤1/2ч на символ")
        if (abs(t.fundingRate) >= SweepDetector.FUNDING_CTX_MAX)
            return reject("экстремальный funding")
        if (!CapsuleExposure.tryAcquire("B3", t.symbol, longSide))
            return reject("монета занята капсулой ${CapsuleExposure.holder(t.symbol, longSide) ?: "?"}")
        val c = Candidate(id, t.symbol, longSide, sw.level.id, sw.level.type.ruName,
            sw.level.price, sw.pierceTimeMs, B3Logic.EventState.RETURNED,
            sw.pierceExtremum, returnedMs, awaitingRetest, retestSeen = false,
            deadlineMs = now + B3Logic.candidateTtlMs(tfMin), tfMin = tfMin, atrTf = atrTf, atr1h = atr1h,
            volRatio = sw.volRatio, wickPct = sw.wickPct, depthPct = sw.depthPct,
            funding = t.fundingRate, nextFundingMs = t.nextFundingTime, confKind = confKind)
        activeCandidates = activeCandidates + c
        registerSignalStat(p, c.tfMin)
        log("СОБЫТИЕ", t.symbol,
            "${if (longSide) "ЛОНГ" else "ШОРТ"} · ${sw.level.type.ruName} ${fmt(sw.level.price)} · " +
                "$confKind · слот зарезервирован · event ${c.id}")
        return true
    }

    private suspend fun manageCandidates(p: Prefs, api: BybitApi,
                                         tickers: List<Ticker>, now: Long) {
        for (snapshot in activeCandidates.toList()) {
            var c = activeCandidates.firstOrNull { it.id == snapshot.id } ?: continue
            val t = tickers.firstOrNull { it.symbol == c.symbol }
            if (t == null) {
                if (now > c.deadlineMs) completeCandidate(p, c, "REST ticker отсутствует, TTL истёк")
                continue
            }
            val step = B3Logic.candidateTick(c.longSide, c.levelPrice, t.lastPrice,
                c.awaitingRetest, c.retestSeen, c.returnedMs, c.extremum, now)
            c = c.copy(state = step.state, extremum = step.extremum,
                awaitingRetest = step.awaitingRetest, retestSeen = step.retestSeen,
                returnedMs = step.returnedMs, nextFundingMs = t.nextFundingTime)
            if (step.state == B3Logic.EventState.EXIT) {
                completeCandidate(p, c, "повторная потеря уровня ${fmt(c.levelPrice)} — reclaim отменён")
                continue
            }
            if (now > c.deadlineMs) {
                completeCandidate(p, c, "свежий retest/acceptance не завершён за рабочий ТФ")
                continue
            }
            if (step.state != B3Logic.EventState.ACCEPTED) {
                activeCandidates = activeCandidates.map { if (it.id == c.id) c else it }
                continue
            }
            log("ACCEPTED", c.symbol, "${c.id} · возврат устойчив ${B3Logic.ACCEPTANCE_MS / 1000}с")
            val cTf = tfSeries.get(api, c.symbol, c.tfMin, now)
            val c1h = h1Series.get(api, c.symbol, 60, now)
            val c4h = h4Series.get(api, c.symbol, 240, now)
            val atr1h = c1h?.let { SweepDetector.atr(it) } ?: 0.0
            val levels = if (c1h != null && atr1h > 0.0 && c4h != null)
                SweepLevels.build(c1h, now, atr1h, c4h) else emptyList()
            val btc24hPct = (tickers.firstOrNull { it.symbol == "BTCUSDT" }
                ?.price24hPcnt ?: 0.0) * 100.0
            val (plan, planWhy) = if (cTf != null)
                buildPlan(p, c, t, cTf, levels, atr1h, btc24hPct, now)
            else null to "серия ${c.tfMin}м недоступна"
            if (plan == null) {
                // Б3-5: accept-гейт логирует КОНКРЕТНУЮ причину (зеркало quality gate)
                completeCandidate(p, c, "ACCEPTED отклонён: $planWhy")
                continue
            }
            if (p.directionFilterEnabled) {
                // Б3-5: зонтик BTC/ETH вместо голой гребёнки по монете
                // (матрица политик направления; разнобой → стоять, null → fail-open)
                val dir = DirectionEngine.direction(api, c.symbol, now)
                val ub = DirectionEngine.direction(api, "BTCUSDT", now)
                val ue = DirectionEngine.direction(api, "ETHUSDT", now)
                val umbrella = if (ub == ue) ub else null
                val eff = when {
                    dir == null -> umbrella
                    umbrella == null -> dir
                    dir == 0 -> umbrella
                    dir == umbrella -> dir
                    else -> 0
                }
                if (eff != null && (eff == 0 || (eff == 1) != c.longSide)) {
                    r413Rejects++
                    completeCandidate(p, c, "надстройка направления (Б3-5 зонтик): монета " +
                        DirectionEngine.dirText(dir) +
                        (if (umbrella != null) " · зонтик BTC/ETH: " +
                            DirectionEngine.dirText(umbrella) else ""))
                    continue
                }
            }
            openPosition(p, c, plan, t, now)
        }
        persist(p)
    }

    private fun completeCandidate(p: Prefs, c: Candidate, reason: String) {
        activeCandidates = activeCandidates.filter { it.id != c.id }
        CapsuleExposure.release("B3", c.symbol, c.longSide)
        markHandled(p, c.id)
        log("EXIT-СОБЫТИЕ", c.symbol, "${c.id} · $reason")
        persist(p)
    }

    // ================= МОЗГ: фактический fill, стоп и структурные цели =================

    private fun symJitter(symbol: String): Double =
        ((symbol.hashCode() and 0x7fffffff) % 1000) / 1000.0

    private fun avoidRound(sl: Double, dir: Double, price: Double): Double {
        if (sl <= 0.0 || price <= 0.0) return sl
        val step = Math.pow(10.0, Math.floor(Math.log10(price / 2.0)))
        val nearest = Math.round(sl / step) * step
        val gap = abs(sl - nearest)
        return if (gap < 0.0008 * price) sl - dir * (0.0010 * price - gap) else sl
    }

    /** Б3-5: возвращает Plan и, при отказе, КОНКРЕТНУЮ причину для журнала. */
    private fun buildPlan(
        p: Prefs, c: Candidate, t: Ticker, cTf: List<Candle>, levels: List<SweepLevel>,
        atr1h: Double, btc24hPct: Double, now: Long,
    ): Pair<Plan?, String?> {
        val dir = if (c.longSide) 1.0 else -1.0
        if (!B3Logic.correctSide(c.longSide, c.levelPrice, t.lastPrice))
            return null to "сторона: last ${fmt(t.lastPrice)} не на стороне уровня ${fmt(c.levelPrice)}"
        val entry = SimFillModel.takerFill(c.longSide, t.lastPrice).price
        if (!B3Logic.correctSide(c.longSide, c.levelPrice, entry))
            return null to "сторона: филл ${fmt(entry)} не на стороне уровня ${fmt(c.levelPrice)}"
        val chasePct = (t.lastPrice - c.levelPrice) * dir / t.lastPrice * 100.0
        val chaseMaxPct = CHASE_MAX_ATR1H * atr1h / t.lastPrice * 100.0
        if (chasePct < 0.0 || chasePct > chaseMaxPct)
            return null to "догон ${fmt(chasePct)}% вне 0..${fmt(chaseMaxPct)}% (0.75×ATR1H)"
        bump(3)
        val depthTf = runCatching {
            SweepStats.compute(cTf, now, 24 * 60 / c.tfMin) }.getOrNull()
        val p50Buf = depthTf?.takeIf { it.samples >= SweepStats.MIN_SAMPLES }?.p50 ?: 0.0
        val atrTfPct = c.atrTf / entry * 100.0
        val slBufPct = max(p50Buf, SL_BUFFER_MIN_ATR * atrTfPct) *
            (1.0 + SL_JITTER_MAX_FRAC * symJitter(c.symbol))
        val slTight = avoidRound(c.extremum * (1.0 - dir * slBufPct / 100.0), dir, entry)
        // Б3-5: пол риска из закона издержек IHG-4 (зеркало Б2-4);
        // прижатый к экстремуму стоп РАСШИРЯЕТСЯ до пола вместо отказа от сетапа
        val riskFloorPct = max(RISK_MIN_PCT,
            B3Logic.RISK_FLOOR_COST_MULT * 2.0 * TAKER_FEE_PCT)
        val sl = B3Logic.widenStopToFloor(entry, slTight, dir, riskFloorPct)
        val risk = abs(entry - sl)
        if (risk <= 0.0 || (entry - sl) * dir <= 0.0)
            return null to "стоп ${fmt(sl)} по направлению цены"
        val riskPct = risk / entry * 100.0
        if (riskPct < riskFloorPct || riskPct > RISK_MAX_PCT)
            return null to "риск ${fmt(riskPct)}% вне коридора ${fmt(riskFloorPct)}..${fmt(RISK_MAX_PCT)}%"
        bump(4)
        val targets = B3Logic.structuralTargets(entry, riskPct, c.longSide, levels)
            ?: return null to "структурные цели не построены (нет пула противоположной ликвидности)"
        val roundFeePct = TAKER_FEE_PCT + MAKER_FEE_PCT
        val rr1 = B3Logic.netR(entry, targets.first, riskPct, c.longSide, roundFeePct)
        if (rr1 <= 0.0) return null to "TP1 ${fmt(targets.first)} даёт RR нетто ${fmt(rr1)} ≤ 0"
        val rr2 = if (targets.second > 0.0)
            B3Logic.netR(entry, targets.second, riskPct, c.longSide, roundFeePct) else 0.0
        if (targets.second > 0.0 && rr2 < RR2_NET_MIN)
            return null to "TP2 ${fmt(targets.second)} даёт RR нетто ${fmt(rr2)} < ${fmt(RR2_NET_MIN)}"
        if (abs(btc24hPct) >= BTC_HARD_PCT &&
            ((c.longSide && btc24hPct < 0.0) || (!c.longSide && btc24hPct > 0.0)))
            return null to "BTC 24h ${fmt(btc24hPct)}% против входа"
        bump(5)
        val holdBars = 6.0 // никакой фиктивной «медианы» из мёртвого legStats
        val stagnationMs = min((p.scannerB3TimeStopMult.coerceIn(1.0, 3.0) *
            holdBars * c.tfMin * 60_000L).toLong(), TIME_STOP_MAX_MS)
        return Plan(entry, sl, riskPct, targets.first, targets.second, rr2, stagnationMs,
            "${c.confKind} · уровень ${c.levelType} ${fmt(c.levelPrice)} · " +
                "структурный TP1 ${fmt(targets.first)} (${fmt(rr1)}R нетто)" +
                (if (targets.second > 0.0) ", TP2 ${fmt(targets.second)} (${fmt(rr2)}R)" else ", TP2 нет → раннер") +
                " · качество vol×${fmt(c.volRatio)}/wick ${fmt(c.wickPct)}") to null
    }

    private fun openPosition(p: Prefs, c: Candidate, plan: Plan, t: Ticker, now: Long): Boolean {
        if (positions.size >= p.b3cMaxOpen.coerceIn(1, 5) ||
            positions.any { it.symbol == c.symbol }) {
            completeCandidate(p, c, "свободный слот исчез до ENTRY")
            return false
        }
        val otherSides = positions.map { it.longSide } +
            activeCandidates.filter { it.id != c.id }.map { it.longSide }
        if (!B3Logic.directionalAllowed(c.longSide, otherSides)) {
            completeCandidate(p, c, "directional cap перед ENTRY")
            return false
        }
        // Exposure уже захвачен кандидатом; повторный tryAcquire не нужен.
        if (CapsuleExposure.holder(c.symbol, c.longSide) != "B3") {
            completeCandidate(p, c, "потерян exposure перед ENTRY")
            return false
        }
        val deposit = depositLimit(p)
        val riskUsdt = deposit * p.scannerB3RiskPct / 100.0
        val qty = riskUsdt / (plan.slPct / 100.0) / plan.entry
        if (!qty.isFinite() || qty <= 0.0) {
            completeCandidate(p, c, "патологический qty")
            return false
        }
        val id = "b3c-" + now.toString(36) + "-" + (100..999).random()
        val pos = Position(id = id, symbol = c.symbol, longSide = c.longSide,
            eventId = c.id, levelPrice = c.levelPrice, entry = plan.entry, sl = plan.sl,
            initQty = qty, qty = qty, tp1 = plan.tp1, tp2 = plan.tp2,
            bornMs = now, riskUsdt = riskUsdt, riskPct0 = plan.slPct,
            atrTf = c.atrTf, tfMin = c.tfMin, timeStopDurMs = plan.timeStopDurMs,
            lastProgressMs = now, nextFundingMs = t.nextFundingTime,
            volRatio = c.volRatio, wickPct = c.wickPct, depthPct = c.depthPct)
        activeCandidates = activeCandidates.filter { it.id != c.id }
        positions = positions + pos
        registerOrderStat(p, pos.tfMin)
        markHandled(p, c.id)
        bump(6)
        log("ENTRY", c.symbol,
            "${if (c.longSide) "ЛОНГ" else "ШОРТ"} taker fill ${fmt(plan.entry)} · " +
                "SL ${fmt(plan.sl)} (${fmt(plan.slPct)}%) · риск ${fmt(riskUsdt)} USDT · " +
                "стагнация ${plan.timeStopDurMs / 60_000} мин · ${plan.why}")
        persist(p)
        return true
    }

    // ================= MANAGE: REST на каждом активном тике =================

    private suspend fun managePositions(p: Prefs, api: BybitApi,
                                        tickers: List<Ticker>, now: Long) {
        var dirty = false
        for (snapshot in positions.toList()) {
            var cur = positions.firstOrNull { it.id == snapshot.id } ?: continue
            val t = tickers.firstOrNull { it.symbol == cur.symbol } ?: continue
            val price = t.lastPrice
            val dir = if (cur.longSide) 1.0 else -1.0

            if (cur.nextFundingMs > 0L && now >= cur.nextFundingMs &&
                cur.lastFundingMs < cur.nextFundingMs) {
                val delta = B3Logic.fundingDelta(cur.longSide, cur.qty, price, t.fundingRate)
                cur = cur.copy(fundingNet = cur.fundingNet + delta,
                    lastFundingMs = cur.nextFundingMs, nextFundingMs = 0L)
                positions = positions.map { if (it.id == cur.id) cur else it }
                log("FUNDING", cur.symbol, "учтено ${fmtS(delta)} USDT")
                dirty = true
            } else if (cur.nextFundingMs == 0L && t.nextFundingTime > now) {
                cur = cur.copy(nextFundingMs = t.nextFundingTime)
                positions = positions.map { if (it.id == cur.id) cur else it }
                dirty = true
            }

            val exc = B4Logic.excursion(cur.entry, cur.riskPct0, cur.longSide, price,
                cur.mfeR, cur.maeR, cur.lastProgressMs, now)
            cur = cur.copy(mfeR = exc.mfeR, maeR = exc.maeR,
                lastProgressMs = exc.lastProgressMs)
            positions = positions.map { if (it.id == cur.id) cur else it }
            dirty = true

            if ((price - cur.sl) * dir <= 0.0) {
                closePosition(p, cur, if (cur.stage == 0) "СТОП" else "Б/У-СТОП",
                    price, now, "REST-тик защитного стопа ${fmt(cur.sl)}")
                continue
            }

            val c5 = m5Series.get(api, cur.symbol, 5, now)
            val closed = c5?.filter { it.startTime + 300_000L <= now }.orEmpty()
            if (cur.levelPrice > 0.0 && B3Logic.reclaimInvalid(cur.longSide, cur.levelPrice, closed)) {
                closePosition(p, cur, "ИНВАЛИДАЦИЯ", price, now,
                    "два закрытых 5m-бара обратно за уровнем ${fmt(cur.levelPrice)}")
                continue
            }
            if (p.directionFilterEnabled) {
                val higher = DirectionEngine.direction(api, cur.symbol, now)
                if (!DirectionEngine.allow(higher, cur.longSide)) {
                    // vc412 SHADOW: противоречие согласия ТФ НЕ закрывает позицию.
                    // Одна запись на смену состояния; структурные стоп/TP/стагнация
                    // продолжают работать (без continue — выходы не пропускаются).
                    if (!cur.tfInvalid) {
                        cur = cur.copy(tfInvalid = true)
                        positions = positions.map { if (it.id == cur.id) cur else it }
                        log("ТФ-ТЕНЬ", cur.symbol,
                            "позиция против согласия: ${DirectionEngine.dirText(higher)} — " +
                                "forced-exit отключён (vc412), учёт в shadow")
                        dirty = true
                    }
                } else if (cur.tfInvalid) {
                    cur = cur.copy(tfInvalid = false)
                    positions = positions.map { if (it.id == cur.id) cur else it }
                    log("ТФ-ТЕНЬ", cur.symbol,
                        "согласие восстановлено: ${DirectionEngine.dirText(higher)}")
                    dirty = true
                }
            }

            if (cur.stage == 0 && (price - cur.tp1) * dir >= 0.0) {
                cur = partialTp(p, cur, 1, price)
                positions = positions.map { if (it.id == cur.id) cur else it }
                dirty = true
            }
            if (cur.stage == 1 && cur.tp2 > 0.0 && (price - cur.tp2) * dir >= 0.0) {
                cur = partialTp(p, cur, 2, price)
                positions = positions.map { if (it.id == cur.id) cur else it }
                dirty = true
            }
            if (cur.stage == 2 || (cur.stage == 1 && cur.tp2 <= 0.0)) {
                val trail = B3Logic.trailingStop(cur.longSide, cur.sl, closed)
                if (trail != cur.sl && (price - trail) * dir > 0.0) {
                    cur = cur.copy(sl = trail)
                    positions = positions.map { if (it.id == cur.id) cur else it }
                    log("ТРЕЙЛИНГ", cur.symbol, "структурный стоп раннера → ${fmt(trail)}")
                    dirty = true
                }
            }
            if (B3Logic.stagnationDue(cur.lastProgressMs, cur.timeStopDurMs, now)) {
                closePosition(p, cur, "СТАГНАЦИЯ", price, now,
                    "нет нового MFE ${cur.timeStopDurMs / 60_000} мин · " +
                        "MFE ${fmt(cur.mfeR)}R / MAE ${fmt(cur.maeR)}R")
                continue
            }
        }
        if (dirty) persist(p)
    }

    /** Частичный TP через единый SimFillModel: гэп >0.5% не записывается maker по цели. */
    private fun partialTp(p: Prefs, pos: Position, number: Int, marketPrice: Double): Position {
        val target = if (number == 1) pos.tp1 else pos.tp2
        val dir = if (pos.longSide) 1.0 else -1.0
        val fill = SimFillModel.limitFill(!pos.longSide, target, marketPrice)
        val feePct = if (fill.isMaker) MAKER_FEE_PCT else TAKER_FEE_PCT
        val fraction = if (number == 1) TP1_FRAC else TP2_FRAC
        val q = min(pos.initQty * fraction, pos.qty).coerceAtLeast(0.0)
        val fee = q * fill.price * feePct / 100.0
        val net = (fill.price - pos.entry) * dir * q - fee
        val nextStage = number
        val beStop = if (number == 1) pos.entry * (1.0 + dir * BE_FEE_ROUND_PCT / 100.0) else pos.sl
        CapsuleCum.recordTp(p, "B3", number)
        log("TP$number", pos.symbol,
            "фикс ${(fraction * 100).toInt()}% @ ${fmt(fill.price)} " +
                "(${if (fill.isMaker) "maker" else "taker/gap"})" +
                (if (number == 1) " → Б/У ${fmt(beStop)}" else " → структурный раннер"))
        return pos.copy(stage = nextStage, qty = pos.qty - q, sl = beStop,
            beMoved = pos.beMoved || number == 1,
            trailArmed = pos.trailArmed || number == 2,
            realizedNet = pos.realizedNet + net, feesPaid = pos.feesPaid + fee,
            lastProgressMs = System.currentTimeMillis())
    }

    @Synchronized
    private fun closePosition(p: Prefs, pos: Position, tag: String, exit: Double,
                              now: Long, detail: String) {
        if (positions.none { it.id == pos.id }) return
        val dir = if (pos.longSide) 1.0 else -1.0
        val actualExit = SimFillModel.takerFill(!pos.longSide, exit).price
        val exitFee = pos.qty * actualExit * TAKER_FEE_PCT / 100.0
        val netLeg = (actualExit - pos.entry) * dir * pos.qty - exitFee
        val entryFees = pos.initQty * pos.entry * TAKER_FEE_PCT / 100.0
        val net = finite(pos.realizedNet + netLeg - entryFees + pos.fundingNet)
        todayNet = finite(todayNet + net)
        closedToday++
        if (net > 0.0) winsToday++
        addSetupStat(p, pos.setup, net)
        registerCloseStat(p, pos.tfMin, net)
        CapsuleCum.recordClose(p, "B3", pos.symbol, net, now)
        CapsuleExposure.release("B3", pos.symbol, pos.longSide)
        positions = positions.filter { it.id != pos.id }
        markHandled(p, pos.eventId)
        log(tag, pos.symbol,
            "${if (pos.longSide) "ЛОНГ" else "ШОРТ"} закрыт taker ${fmt(actualExit)} → " +
                "нетто ${fmtS(net)} USDT · жизнь ${(now - pos.bornMs) / 60_000} мин · " +
                "MFE ${fmt(pos.mfeR)}R / MAE ${fmt(pos.maeR)}R · $detail")
        recordTrade(p, pos, tag, actualExit, net, exitFee, now, detail)
        persist(p)
    }

    /** Ручное закрытие карточки: свежий публичный REST ticker, затем taker SIM. */
    suspend fun manualClose(p: Prefs, positionId: String): Boolean {
        val pos = positions.firstOrNull { it.id == positionId } ?: return false
        val api = BybitApi("", "", BybitEnv.MAINNET)
        val ticker = runCatching { api.tickers("linear", pos.symbol).firstOrNull() }
            .getOrNull() ?: return false
        return manualCloseAt(p, positionId, ticker.lastPrice, System.currentTimeMillis())
    }

    /** Детерминированная точка регресса: сеть уже заменена фактической ценой. */
    internal fun manualCloseAt(p: Prefs, positionId: String, price: Double, now: Long): Boolean {
        val pos = positions.firstOrNull { it.id == positionId } ?: return false
        if (price <= 0.0 || !price.isFinite()) return false
        closePosition(p, pos, "РУЧНОЕ", price, now,
            "ручное закрытие из REST-only карточки монеты")
        return true
    }

    private fun recordTrade(p: Prefs, pos: Position, reason: String, exit: Double,
                            net: Double, finalExitFee: Double, now: Long, detail: String) {
        val arr = runCatching { JSONArray(p.b3cTradeLedger) }.getOrElse { JSONArray() }
        val risk = pos.riskUsdt.takeIf { it > 0.0 }
            ?: (pos.initQty * pos.entry * pos.riskPct0 / 100.0)
        val o = JSONObject()
        o.put("ts", now); o.put("id", pos.id); o.put("event", pos.eventId)
        o.put("s", pos.symbol); o.put("side", if (pos.longSide) "L" else "S")
        o.put("tf", pos.tfMin); o.put("entry", finite(pos.entry)); o.put("exit", finite(exit))
        o.put("net", finite(net)); o.put("r", if (risk > 0.0) finite(net / risk) else 0.0)
        o.put("mfe", finite(pos.mfeR)); o.put("mae", finite(pos.maeR))
        o.put("fees", finite(pos.feesPaid + finalExitFee)); o.put("funding", finite(pos.fundingNet))
        o.put("vol", finite(pos.volRatio)); o.put("wick", finite(pos.wickPct))
        o.put("depth", finite(pos.depthPct)); o.put("stage", pos.stage)
        o.put("reason", reason); o.put("detail", detail)
        arr.put(o)
        while (arr.length() > 2000) arr.remove(0)
        p.b3cTradeLedger = arr.toString()
    }

    fun tradeLedger(): List<String> {
        val p = prefs ?: return emptyList()
        val arr = runCatching { JSONArray(p.b3cTradeLedger) }.getOrElse { return emptyList() }
        val f = java.text.SimpleDateFormat("dd.MM HH:mm:ss", java.util.Locale.US)
        return (arr.length() - 1 downTo 0).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            "${f.format(java.util.Date(o.optLong("ts")))} | ${o.optString("s")} " +
                "${o.optString("side")} ${o.optInt("tf")}m | ${o.optString("reason")} | " +
                "${fmtS(finite(o.optDouble("net")))} USDT | ${fmt(finite(o.optDouble("r")))}R | " +
                "MFE ${fmt(finite(o.optDouble("mfe")))} / MAE ${fmt(finite(o.optDouble("mae")))} | " +
                "fees ${fmt(finite(o.optDouble("fees")))} / funding ${fmtS(finite(o.optDouble("funding")))}"
        }
    }

    /** Shadow-статистика: AUTO не торгует, но воронка и результат атрибутируются TF события/входа. */
    private fun registerSignalStat(p: Prefs, tfMin: Int) {
        val stats = ScannerTfStats.fromJson(p.scannerTfStatsJson)
        p.scannerTfStatsJson = ScannerTfStats.toJson(
            ScannerTfStats.registerSignals(stats, "B3", tfMin, 1))
    }

    private fun registerOrderStat(p: Prefs, tfMin: Int) {
        val stats = ScannerTfStats.fromJson(p.scannerTfStatsJson)
        p.scannerTfStatsJson = ScannerTfStats.toJson(
            ScannerTfStats.registerOrderOpened(stats, "B3", tfMin))
    }

    private fun registerCloseStat(p: Prefs, tfMin: Int, net: Double) {
        val stats = ScannerTfStats.fromJson(p.scannerTfStatsJson)
        p.scannerTfStatsJson = ScannerTfStats.toJson(
            ScannerTfStats.registerClose(stats, "B3", tfMin, finite(net)))
    }

    private fun addSetupStat(p: Prefs, setup: Setup, net: Double) {
        val root = runCatching { JSONObject(p.b3cSetupStats) }.getOrElse { JSONObject() }
        val a = root.optJSONArray(setup.name) ?: JSONArray().put(0).put(0).put(0.0)
        root.put(setup.name, JSONArray().put(a.optInt(0) + 1)
            .put(a.optInt(1) + if (net > 0.0) 1 else 0)
            .put(finite(a.optDouble(2)) + net))
        p.b3cSetupStats = root.toString()
    }

    private fun loadEmissions(p: Prefs): MutableMap<String, Long> = emissionsSnapshot(p)

    private fun emissionsSnapshot(p: Prefs): MutableMap<String, Long> {
        val out = HashMap<String, Long>()
        runCatching {
            val root = JSONObject(p.b3cEmissions)
            val now = System.currentTimeMillis()
            root.keys().forEach { k ->
                val ts = root.optLong(k, 0L)
                if (ts > 0L && now - ts < 86_400_000L) out[k] = ts
            }
        }
        return out
    }

    private fun saveEmissions(p: Prefs, m: Map<String, Long>) {
        val root = JSONObject()
        m.forEach { (k, v) -> root.put(k, v) }
        p.b3cEmissions = root.toString()
    }

    private fun markHandled(p: Prefs, id: String) {
        if (id.isEmpty() || handledEvents.contains(id)) return
        handledEvents += id
        while (handledEvents.size > 500) handledEvents.remove(handledEvents.first())
        val arr = JSONArray()
        handledEvents.forEach { arr.put(it) }
        p.b3cEventHistory = arr.toString()
    }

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

    // ================= СТОЙКОСТЬ: legacy R398 + candidates + event history =================

    private fun persist(p: Prefs) {
        val arr = JSONArray()
        for (x in positions) {
            val o = JSONObject()
            o.put("id", x.id); o.put("s", x.symbol); o.put("l", x.longSide)
            o.put("st", x.setup.name); o.put("event", x.eventId); o.put("lvl", finite(x.levelPrice))
            o.put("e", finite(x.entry)); o.put("sl", finite(x.sl))
            o.put("iq", finite(x.initQty)); o.put("q", finite(x.qty))
            o.put("t1", finite(x.tp1)); o.put("t2", finite(x.tp2))
            o.put("b", x.bornMs); o.put("r", finite(x.riskUsdt)); o.put("rp", finite(x.riskPct0))
            o.put("at", finite(x.atrTf)); o.put("tf", x.tfMin); o.put("td", x.timeStopDurMs)
            o.put("g", x.stage); o.put("be", x.beMoved); o.put("ta", x.trailArmed)
            o.put("pk", finite(x.peak)); o.put("rn", finite(x.realizedNet))
            o.put("mfe", finite(x.mfeR)); o.put("mae", finite(x.maeR)); o.put("prog", x.lastProgressMs)
            o.put("fund", finite(x.fundingNet)); o.put("nf", x.nextFundingMs); o.put("lf", x.lastFundingMs)
            o.put("fees", finite(x.feesPaid)); o.put("vol", finite(x.volRatio))
            o.put("wick", finite(x.wickPct)); o.put("depth", finite(x.depthPct))
            o.put("tfi", x.tfInvalid)
            arr.put(o)
        }
        p.b3cPositions = arr.toString()
        val ca = JSONArray()
        for (x in activeCandidates) {
            val o = JSONObject()
            o.put("id", x.id); o.put("s", x.symbol); o.put("l", x.longSide)
            o.put("lid", x.levelId); o.put("lt", x.levelType); o.put("lvl", finite(x.levelPrice))
            o.put("pm", x.pierceMs); o.put("state", x.state.name); o.put("ex", finite(x.extremum))
            o.put("ret", x.returnedMs); o.put("await", x.awaitingRetest); o.put("seen", x.retestSeen)
            o.put("dead", x.deadlineMs); o.put("tf", x.tfMin)
            o.put("at", finite(x.atrTf)); o.put("a1", finite(x.atr1h))
            o.put("vol", finite(x.volRatio)); o.put("wick", finite(x.wickPct)); o.put("depth", finite(x.depthPct))
            o.put("fund", finite(x.funding)); o.put("nf", x.nextFundingMs); o.put("kind", x.confKind)
            ca.put(o)
        }
        p.b3cCandidates = ca.toString()
        p.b3cPending = "[]" // OTE-заявки старой эпохи не воскрешаем
        p.b3cTodayNet = finite(todayNet)
        p.b3cClosedToday = closedToday
        p.b3cWinsToday = winsToday
    }

    private fun restore() {
        val p = prefs ?: return
        val arr = runCatching { JSONArray(p.b3cPositions) }.getOrElse { JSONArray() }
        val restored = ArrayList<Position>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val entry = finite(o.optDouble("e")); val sl = finite(o.optDouble("sl"))
            val qty = finite(o.optDouble("q")); val initQty = finite(o.optDouble("iq"))
            val born = o.optLong("b")
            if (entry <= 0.0 || sl <= 0.0 || qty <= 0.0 || initQty <= 0.0) continue
            val id = o.optString("id")
            val riskPct = finite(o.optDouble("rp", abs(entry - sl) / entry * 100.0))
            restored += Position(id = id, symbol = o.optString("s"),
                longSide = o.optBoolean("l", true),
                setup = runCatching { Setup.valueOf(o.optString("st")) }.getOrDefault(Setup.R3),
                eventId = o.optString("event", id), levelPrice = finite(o.optDouble("lvl")),
                entry = entry, sl = sl, initQty = initQty, qty = qty,
                tp1 = finite(o.optDouble("t1")), tp2 = finite(o.optDouble("t2")),
                bornMs = born, riskUsdt = finite(o.optDouble("r")), riskPct0 = riskPct,
                atrTf = finite(o.optDouble("at")), tfMin = o.optInt("tf", B3Logic.BASE_TF_MIN),
                timeStopDurMs = o.optLong("td", TIME_STOP_MAX_MS).takeIf { it > 0L } ?: TIME_STOP_MAX_MS,
                stage = o.optInt("g"), beMoved = o.optBoolean("be"),
                trailArmed = o.optBoolean("ta"), peak = finite(o.optDouble("pk", entry)),
                realizedNet = finite(o.optDouble("rn")), mfeR = finite(o.optDouble("mfe")),
                maeR = finite(o.optDouble("mae")), lastProgressMs = o.optLong("prog", born),
                fundingNet = finite(o.optDouble("fund")), nextFundingMs = o.optLong("nf"),
                lastFundingMs = o.optLong("lf"),
                feesPaid = finite(o.optDouble("fees", initQty * entry * TAKER_FEE_PCT / 100.0)),
                volRatio = finite(o.optDouble("vol")), wickPct = finite(o.optDouble("wick")),
                depthPct = finite(o.optDouble("depth")),
                tfInvalid = o.optBoolean("tfi"))
        }
        positions = restored
        val ca = runCatching { JSONArray(p.b3cCandidates) }.getOrElse { JSONArray() }
        val candidates = ArrayList<Candidate>()
        for (i in 0 until ca.length()) {
            val o = ca.optJSONObject(i) ?: continue
            val state = runCatching { B3Logic.EventState.valueOf(o.optString("state")) }
                .getOrDefault(B3Logic.EventState.RETURNED)
            if (state == B3Logic.EventState.EXIT || state == B3Logic.EventState.ENTRY) continue
            candidates += Candidate(o.optString("id"), o.optString("s"), o.optBoolean("l", true),
                o.optString("lid"), o.optString("lt"), finite(o.optDouble("lvl")),
                o.optLong("pm"), state, finite(o.optDouble("ex")), o.optLong("ret"),
                o.optBoolean("await"), o.optBoolean("seen"), o.optLong("dead"),
                o.optInt("tf", B3Logic.BASE_TF_MIN), finite(o.optDouble("at")),
                finite(o.optDouble("a1")), finite(o.optDouble("vol")), finite(o.optDouble("wick")),
                finite(o.optDouble("depth")), finite(o.optDouble("fund")), o.optLong("nf"),
                o.optString("kind"))
        }
        activeCandidates = candidates
        handledEvents.clear()
        runCatching {
            val h = JSONArray(p.b3cEventHistory)
            for (i in 0 until h.length()) handledEvents += h.optString(i)
        }
        todayNet = finite(p.b3cTodayNet)
        closedToday = p.b3cClosedToday
        winsToday = p.b3cWinsToday
        restored.forEach { CapsuleExposure.rehydrate("B3", it.symbol, it.longSide) }
        candidates.forEach { CapsuleExposure.rehydrate("B3", it.symbol, it.longSide) }
    }

    private fun tfLabel(tfMin: Int): String = when {
        tfMin < 60 -> "${tfMin}м"
        tfMin < 1440 -> "${tfMin / 60}ч"
        else -> "${tfMin / 720}×12ч"
    }

    private fun finite(v: Double, fallback: Double = 0.0): Double =
        if (v.isFinite()) v else fallback

    private fun fmt(v: Double): String {
        val safe = finite(v)
        val a = abs(safe)
        val d = when { a >= 100 -> 2; a >= 1 -> 4; a >= 0.01 -> 6; else -> 8 }
        return "%.${d}f".format(safe)
    }

    private fun fmtS(v: Double): String = (if (v >= 0.0) "+" else "") + "%.2f".format(finite(v))
}
