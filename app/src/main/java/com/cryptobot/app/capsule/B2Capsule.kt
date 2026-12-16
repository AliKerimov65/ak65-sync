package com.cryptobot.app.capsule

import android.content.Context
import com.cryptobot.app.bybit.BybitApi
import com.cryptobot.app.bybit.BybitEnv
import com.cryptobot.app.data.Candle
import com.cryptobot.app.data.Prefs
import com.cryptobot.app.data.Ticker
import com.cryptobot.app.data.TrafficMeter
import com.cryptobot.app.engine.DirectionEngine
import com.cryptobot.app.engine.SimFillModel
import com.cryptobot.app.engine.WalletMirror
import com.cryptobot.app.scanner.ScannerTfStats
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.min

/** B2 v2 «SCALP-FADE» + Б2-4 «ФЕЙД ПО СТОРОНЕ СОГЛАСИЯ» (устав Ali 16.12):
 *  SWEEP→RECLAIM→ACCEPTED→ENTRY→MANAGE→EXIT, SIM-only, REST-only.
 *  Б2-4: режимный зонтик BTC/ETH (как Б1-4/IHG-4) — фейд торгуется только
 *  в сторону старшего согласия; разнобой монеты при чётком зонтике → сторона
 *  зонтика; конфликт → стоять. Закон издержек в prepareEntry (B2Logic). */
object B2Capsule {
    const val TF_MIN = 5
    const val BAR_MS = 300_000L
    const val TICK_MS = 20_000L
    const val BARS = 340
    const val MIN_BARS = 320
    const val SCAN_OFFSET_MS = 7_000L
    const val UNIVERSE_N = 80
    const val UNIVERSE_MIN_TURNOVER = 20_000_000.0
    const val TP1_FRAC = 0.5
    const val RISK_PCT = 0.5
    const val COOLDOWN_CLOSE_MS = 30L * 60_000L
    const val JOURNAL_CAP = 400
    const val HEARTBEAT_MS = 5L * 60_000L   // vc412: «СКАН» в журнал не чаще раза в 5 мин
    const val DEPOSIT_DEF = 1000.0

    data class Position(
        val id: String, val symbol: String, val longSide: Boolean, val eventId: String,
        val boundary: Double, val reclaimBarMs: Long,
        val entry: Double, val sl: Double, val tp1: Double, val tp2: Double,
        val qty: Double, val initQty: Double, val bornMs: Long,
        val riskPct: Double, val riskAbs0: Double, val atrPct: Double,
        val stage: Int, val realizedNet: Double, val feesPaid: Double,
        val fundingNet: Double = 0.0, val mfeR: Double = 0.0, val maeR: Double = 0.0,
        val lastProgressMs: Long = bornMs, val nextFundingMs: Long = 0L,
        val lastFundingMs: Long = 0L, val volRatio: Double = 0.0,
        val legacy: Boolean = false,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile private var started = false
    @Volatile private var prefs: Prefs? = null
    private val tfSeries = KlineSeriesCache(BARS, MIN_BARS, BAR_MS)
    private val cooldownUntil = HashMap<String, Long>()
    private val handledEvents = HashMap<String, String>()
    private val funnel = linkedMapOf(
        "DATA" to 0, "BODY_VOLUME" to 0, "SWEEP" to 0, "RECLAIM" to 0,
        "VOLATILITY" to 0, "MARKET" to 0, "EXECUTION" to 0, "DIRECTION" to 0)
    @Volatile private var nextScanAtMs = 0L

    @Volatile var positions: List<Position> = emptyList(); private set
    // vc420 П1: события выноса, ожидающие возврата в канал (окно 6 баров)
    @Volatile private var pendingSweeps: List<B2Logic.Signal> = emptyList()
    @Volatile var lastPassInfo: String = "ещё не было прохода"; private set
    @Volatile var lastPassMs: Long = 0L; private set
    @Volatile var lastSignalMs: Long = 0L; private set
    @Volatile var lastEntryMs: Long = 0L; private set
    @Volatile var lastError: String = ""; private set
    @Volatile var todayNet: Double = 0.0; private set
    @Volatile var closedToday: Int = 0; private set
    @Volatile var winsToday: Int = 0; private set
    @Volatile var lastPrices: Map<String, Double> = emptyMap(); private set
    @Volatile var lastPriceTimes: Map<String, Long> = emptyMap(); private set
    @Volatile private var lastHeartbeatMs = 0L

    fun fmtP(v: Double): String = fmt(v)

    fun depositLimit(p: Prefs): Double {
        if (p.b2cDepositAuto) {
            val snap = WalletMirror.snap.value
            if (snap != null && snap.isFresh(System.currentTimeMillis()) && snap.equity > 0.0)
                return snap.equity
        }
        return p.b2cDepositManualUsdt.takeIf { it > 0.0 } ?: DEPOSIT_DEF
    }

    fun depositModeLabel(p: Prefs): String = if (p.b2cDepositAuto) {
        val snap = WalletMirror.snap.value
        if (snap != null && snap.isFresh(System.currentTimeMillis()) && snap.equity > 0.0)
            "авто · кошелёк Bybit" else "авто · кошелёк недоступен → ручной"
    } else "ручной"

    fun isEnabled(context: Context): Boolean = Prefs(context).b2cEnabled

    fun ensureLoop(context: Context) {
        if (started) return
        started = true
        prefs = Prefs(context.applicationContext)
        restore()
        nextScanAtMs = System.currentTimeMillis() + 5_000L
        scope.launch(TrafficMeter.asElement(TrafficMeter.B2P)) {
            while (true) {
                val p = prefs
                if (p != null && p.b2cEnabled) {
                    runCatching { tick(p) }.onFailure { e ->
                        lastError = "${e.javaClass.simpleName}: ${e.message}"
                        log("ОШИБКА", "—", lastError)
                    }
                }
                delay(TICK_MS)
            }
        }
    }

    private suspend fun tick(p: Prefs) {
        val now = System.currentTimeMillis()
        rollDay(p, now)
        val api = BybitApi("", "", BybitEnv.MAINNET)
        managePositions(p, api, now)                 // MANAGE всегда
        if (now >= nextScanAtMs) {
            runCatching { runPass(p, api, now) }.onFailure { e ->
                lastPassMs = now
                lastError = "${e.javaClass.simpleName}: ${e.message}"
                lastPassInfo = "проход ${time(now)} · ошибка: $lastError"
                log("ОШИБКА", "—", lastPassInfo)
            }
            nextScanAtMs = (now / BAR_MS + 1) * BAR_MS + SCAN_OFFSET_MS
        }
        heartbeat(p, now)
    }

    /** vc412: агрегированный heartbeat «СКАН» — ноль сделок диагностируем из журнала. */
    private fun heartbeat(p: Prefs, now: Long) {
        if (now - lastHeartbeatMs < HEARTBEAT_MS) return
        lastHeartbeatMs = now
        val idleSignal = if (lastSignalMs > 0L) "${(now - lastSignalMs) / 60_000} мин назад" else "нет"
        val idleEntry = if (lastEntryMs > 0L) "${(now - lastEntryMs) / 60_000} мин назад" else "нет"
        log("СКАН", "—",
            "поз ${positions.size}/${p.b2cMaxOpen} · закрыто сегодня $closedToday · " +
                "нетто ${fmtS(todayNet)} · воронка " +
                funnel.entries.joinToString("/") { "${it.key.take(4)} ${it.value}" } +
                " · последний сигнал $idleSignal · ENTRY $idleEntry" +
                (if (lastError.isNotEmpty()) " · ошибка: $lastError" else ""))
    }

    private fun rollDay(p: Prefs, now: Long) {
        val dayKey = now / 86_400_000L
        if (p.b2cDayKey != dayKey) {
            p.b2cDayKey = dayKey
            todayNet = 0.0; closedToday = 0; winsToday = 0
            funnel.keys.forEach { funnel[it] = 0 }
            persist(p)
        }
    }

    private fun bump(stage: String) { funnel[stage] = (funnel[stage] ?: 0) + 1 }

    private suspend fun runPass(p: Prefs, api: BybitApi, now: Long) {
        lastPassMs = now
        val maxOpen = p.b2cMaxOpen.coerceIn(1, 5)
        if (!B2Logic.discoveryEnabled(positions.size, maxOpen)) {
            lastPassInfo = "проход ${time(now)} · MANAGE активен · DISCOVERY OFF: " +
                "слоты ${positions.size}/$maxOpen\n${funnelText()}"
            return
        }
        val tickers = try { api.tickers("linear") } catch (e: Exception) {
            lastError = "REST tickers: ${e.message}"
            lastPassInfo = "проход ${time(now)} · вселенная недоступна: $lastError"
            log("REST", "—", lastPassInfo)
            return
        }
        lastError = ""
        lastPrices = tickers.associate { it.symbol to it.lastPrice }
        val btc24hPct = (tickers.firstOrNull { it.symbol == "BTCUSDT" }?.price24hPcnt ?: 0.0) * 100.0
        val universe = CapsuleCommon.battleUniverse(tickers, UNIVERSE_N, UNIVERSE_MIN_TURNOVER)
        // Б2-4: режимный зонтик BTC/ETH — считается ОДИН раз на проход:
        // разнобой монеты при чётком зонтике → сторона зонтика; конфликт → стоять.
        val umbrella = if (p.directionFilterEnabled) {
            val ub = DirectionEngine.direction(api, "BTCUSDT", now)
            val ue = DirectionEngine.direction(api, "ETHUSDT", now)
            if (ub == ue) ub else null
        } else null
        var scanned = 0
        var accepted = 0
        var born = 0
        // vc420 П1: сначала дозревшие окна реклейма — они старше свежего скана
        born += checkPendingReclaims(p, api, btc24hPct, umbrella, maxOpen, now)
        for (oldTicker in universe) {
            if (!B2Logic.discoveryEnabled(positions.size, maxOpen)) break
            if (positions.any { it.symbol == oldTicker.symbol }) continue
            if ((cooldownUntil[oldTicker.symbol] ?: 0L) > now) continue
            scanned++
            val candles = tfSeries.get(api, oldTicker.symbol, TF_MIN, now)
            if (candles == null) { bump("DATA"); continue }
            val d = B2Logic.detect(oldTicker, candles, btc24hPct, now)
            val signal = d.signal
            if (signal == null) { bump(d.stage); continue }
            if (handledEvents.containsKey(signal.eventId)) continue
            accepted++
            lastSignalMs = now
            // vc420 П1: возврата на первом баре нет — событие ждёт окно реклейма
            if (signal.awaitingReclaim) {
                bump("RECL_WAIT")
                markEvent(signal.eventId, "WAITING")
                pendingSweeps = pendingSweeps.filter { it.eventId != signal.eventId } + signal
                log("СОБЫТИЕ", signal.symbol,
                    "${if (signal.longSide) "ЛОНГ" else "ШОРТ"} · вынос ${fmt(signal.boundary)} " +
                        "за Donchian-36 · окно реклейма ${B2Logic.RECLAIM_MAX_BARS} баров (vc420 П1)")
                continue
            }
            markEvent(signal.eventId, "ACCEPTED")
            if (p.directionFilterEnabled) {
                val dir = DirectionEngine.direction(api, signal.symbol, now)
                // Б2-4: фейд только по стороне эффективного согласия
                // (монета + зонтик BTC/ETH). eff=null — fail-open, как раньше.
                val eff = when {
                    dir == null -> umbrella          // fail-open: зонтик или null
                    umbrella == null -> dir          // зонтика нет — как раньше
                    dir == 0 -> umbrella             // разнобой монеты → зонтик
                    dir == umbrella -> dir
                    else -> 0                        // конфликт: жёсткий стоп
                }
                if (eff != null && (eff == 0 || (eff == 1) != signal.longSide)) {
                    bump("DIRECTION")
                    markEvent(signal.eventId, "REJECT_DIRECTION")
                    log("ПРОПУСК", signal.symbol,
                        "фейд против согласия (R413+Б2-4): ${DirectionEngine.dirText(dir)}" +
                        (if (umbrella != null) " · зонтик BTC/ETH: " +
                            DirectionEngine.dirText(umbrella) else ""))
                    continue
                }
            }
            if (!B2Logic.directionalAllowed(signal.longSide, positions.map { it.longSide })) {
                bump("DIRECTION")
                markEvent(signal.eventId, "REJECT_DIRECTIONAL_CAP")
                log("ПРОПУСК", signal.symbol, "не более 3 позиций одной стороны")
                continue
            }
            if (openPosition(p, api, signal, now)) born++ else bump("EXECUTION")
        }
        persist(p)
        lastPassInfo = "проход ${time(now)} · вселенная ${universe.size} · проверено $scanned · " +
            "события $accepted · ENTRY $born · позиции ${positions.size}/$maxOpen\n" +
            funnelText() + "\nпоследний сигнал ${time(lastSignalMs)} · последний ENTRY ${time(lastEntryMs)}" +
            (if (lastError.isNotBlank()) "\nошибка: $lastError" else "")
    }

    private fun funnelText(): String = funnel.entries.joinToString(" · ") { "${it.key}=${it.value}" }

    /** vc420 П1: дозревание окон реклейма — возврат в канал до 6 закрытых баров. */
    private suspend fun checkPendingReclaims(p: Prefs, api: BybitApi, btc24hPct: Double,
                                             umbrella: Int?, maxOpen: Int, now: Long): Int {
        if (pendingSweeps.isEmpty()) return 0
        var born = 0
        val kept = ArrayList<B2Logic.Signal>()
        for (s0 in pendingSweeps) {
            if (!B2Logic.discoveryEnabled(positions.size, maxOpen) ||
                positions.any { it.symbol == s0.symbol } ||
                (cooldownUntil[s0.symbol] ?: 0L) > now) { kept += s0; continue }
            val candles = tfSeries.get(api, s0.symbol, TF_MIN, now)
            if (candles == null) { kept += s0; continue }
            val v = B2Logic.reclaimState(s0.longSide, s0.boundary, s0.sweepBarMs,
                candles, s0.atrAbs)
            when (v.state) {
                B2Logic.ReclaimState.EXPIRED -> {
                    bump("RECL_TTL")
                    markEvent(s0.eventId, "REJECT_RECLAIM_TTL")
                    log("ПРОПУСК", s0.symbol,
                        "окно реклейма ${B2Logic.RECLAIM_MAX_BARS} баров истекло — " +
                            "reclaim отменён (vc420 П1)")
                }
                B2Logic.ReclaimState.WAITING -> kept += s0
                B2Logic.ReclaimState.RECLAIMED -> {
                    bump("RECL")
                    val s = s0.copy(awaitingReclaim = false, reclaimBarMs = v.reclaimBarMs)
                    var proceed = true
                    if (p.directionFilterEnabled) {
                        val dir = DirectionEngine.direction(api, s.symbol, now)
                        val eff = when {
                            dir == null -> umbrella
                            umbrella == null -> dir
                            dir == 0 -> umbrella
                            dir == umbrella -> dir
                            else -> 0
                        }
                        if (eff != null && (eff == 0 || (eff == 1) != s.longSide)) {
                            bump("DIRECTION")
                            markEvent(s.eventId, "REJECT_DIRECTION")
                            log("ПРОПУСК", s.symbol,
                                "фейд против согласия (R413+Б2-4): ${DirectionEngine.dirText(dir)}" +
                                (if (umbrella != null) " · зонтик BTC/ETH: " +
                                    DirectionEngine.dirText(umbrella) else ""))
                            proceed = false
                        }
                    }
                    if (proceed) {
                        if (openPosition(p, api, s, now)) born++ else bump("EXECUTION")
                    }
                }
            }
        }
        pendingSweeps = kept
        return born
    }

    private suspend fun openPosition(p: Prefs, api: BybitApi, s: B2Logic.Signal, now: Long): Boolean {
        if (!CapsuleExposure.tryAcquire("B2", s.symbol, s.longSide)) {
            markEvent(s.eventId, "REJECT_EXPOSURE")
            log("ПРОПУСК", s.symbol, "монета/направление заняты другой капсулой")
            return false
        }
        var opened = false
        try {
            // Свежая цена именно перед ENTRY: тикер начала 5m-прохода уже недопустим.
            val t = api.tickers("linear", s.symbol).firstOrNull()
                ?: run { markEvent(s.eventId, "REJECT_NO_REST"); return false }
            val r = api.instrumentRules(s.symbol)
                ?: run { markEvent(s.eventId, "REJECT_RULES"); return false }
            val riskUsdt = depositLimit(p) * RISK_PCT / 100.0
            val decision = B2Logic.prepareEntry(s, t.lastPrice, t.spreadPct, riskUsdt,
                B2Logic.Rules(r.tickSize, r.qtyStep, r.minOrderQty, r.maxMktOrderQty, r.minNotionalValue))
            val plan = decision.plan ?: run {
                markEvent(s.eventId, "REJECT_EXECUTION")
                log("ПРОПУСК", s.symbol, decision.reason)
                return false
            }
            val id = "b2c-" + now.toString(36) + "-" + (100..999).random()
            val entryFee = plan.qty * plan.entry * B2Logic.TAKER_FEE_PCT / 100.0
            val pos = Position(id, s.symbol, s.longSide, s.eventId, s.boundary, s.reclaimBarMs,
                plan.entry, plan.sl, plan.tp1, plan.tp2, plan.qty, plan.qty, now,
                plan.riskPct, plan.riskAbs, s.atrPct, 0, 0.0, entryFee,
                nextFundingMs = t.nextFundingTime, volRatio = s.volRatio)
            positions = positions + pos
            lastEntryMs = now
            markEvent(s.eventId, "ENTRY")
            registerSignalStat(p)
            registerOrderStat(p)
            log("ENTRY", s.symbol,
                "${if (s.longSide) "ЛОНГ" else "ШОРТ"} taker fill ${fmt(plan.entry)} · " +
                    "SL ${fmt(plan.sl)} · TP1 ${fmt(plan.tp1)} · TP2 ${fmt(plan.tp2)} · " +
                    "net-RR ${"%.2f".format(plan.netRr)} · риск ${"%.2f".format(riskUsdt)} USDT · " +
                    "event ${s.eventId}")
            persist(p)
            opened = true
            return true
        } catch (e: Exception) {
            markEvent(s.eventId, "REJECT_REST")
            lastError = "ENTRY ${s.symbol}: ${e.message}"
            log("ОШИБКА", s.symbol, lastError)
            return false
        } finally {
            if (!opened) CapsuleExposure.release("B2", s.symbol, s.longSide)
        }
    }

    private suspend fun managePositions(p: Prefs, api: BybitApi, now: Long) {
        var dirty = false
        for (snapshot in positions.toList()) {
            var cur = positions.firstOrNull { it.id == snapshot.id } ?: continue
            val t = try { api.tickers("linear", cur.symbol).firstOrNull() } catch (e: Exception) {
                lastError = "MANAGE ${cur.symbol}: ${e.message}"; null
            } ?: continue
            val price = t.lastPrice
            if (price <= 0.0) continue
            lastPrices = lastPrices + (cur.symbol to price)
            lastPriceTimes = lastPriceTimes + (cur.symbol to now)
            val dir = if (cur.longSide) 1.0 else -1.0

            if (cur.nextFundingMs > 0L && now >= cur.nextFundingMs && cur.lastFundingMs < cur.nextFundingMs) {
                val delta = B2Logic.fundingDelta(cur.longSide, cur.qty, price, t.fundingRate)
                cur = cur.copy(fundingNet = cur.fundingNet + delta,
                    lastFundingMs = cur.nextFundingMs, nextFundingMs = 0L)
                replace(cur); dirty = true
                log("FUNDING", cur.symbol, "учтено ${fmtS(delta)} USDT")
            } else if (cur.nextFundingMs == 0L && t.nextFundingTime > now) {
                cur = cur.copy(nextFundingMs = t.nextFundingTime); replace(cur); dirty = true
            }
            val exc = B2Logic.excursion(cur.entry, cur.riskAbs0, cur.longSide, price,
                cur.mfeR, cur.maeR, cur.lastProgressMs, now)
            cur = cur.copy(mfeR = exc.mfeR, maeR = exc.maeR, lastProgressMs = exc.lastProgressMs)
            replace(cur); dirty = true

            if ((price - cur.sl) * dir <= 0.0) {
                closePosition(p, cur, if (cur.stage == 0) "СТОП" else "Б/У-СТОП", price, now,
                    "REST-цена пересекла защитный уровень ${fmt(cur.sl)}")
                continue
            }
            val closed = tfSeries.get(api, cur.symbol, TF_MIN, now)
                ?.filter { it.startTime + BAR_MS <= now }.orEmpty()
            if (cur.boundary > 0.0 && B2Logic.fadeInvalidated(cur.longSide, cur.boundary,
                    cur.reclaimBarMs, closed)) {
                closePosition(p, cur, "ИНВАЛИДАЦИЯ", price, now,
                    "новый закрытый 5m-бар снова за границей ${fmt(cur.boundary)}")
                continue
            }
            if (cur.stage == 0 && (price - cur.tp1) * dir >= 0.0) {
                cur = partialTp1(p, cur, price, now); replace(cur); dirty = true
            }
            if (cur.stage == 1 && (price - cur.tp2) * dir >= 0.0) {
                closePosition(p, cur, "ТП2", price, now, "противоположная ликвидность ${fmt(cur.tp2)}")
                continue
            }
            if (B2Logic.stagnationDue(cur.lastProgressMs, now)) {
                closePosition(p, cur, "СТАГНАЦИЯ", price, now,
                    "нет нового MFE ${B2Logic.STAGNATION_MS / 60_000} мин · " +
                        "MFE ${"%.2f".format(cur.mfeR)}R / MAE ${"%.2f".format(cur.maeR)}R")
                continue
            }
            if (B2Logic.disasterDue(cur.bornMs, now)) {
                closePosition(p, cur, "DISASTER-CAP", price, now, "верхний предел 60 минут")
            }
        }
        if (dirty) persist(p)
    }

    private fun partialTp1(p: Prefs, pos: Position, marketPrice: Double, now: Long): Position {
        val raw = SimFillModel.limitFill(!pos.longSide, pos.tp1, marketPrice)
        val actual = if (raw.isMaker) raw.price else SimFillModel.takerFill(!pos.longSide, raw.price).price
        val feePct = if (raw.isMaker) B2Logic.MAKER_FEE_PCT else B2Logic.TAKER_FEE_PCT
        val q = min(pos.initQty * TP1_FRAC, pos.qty).coerceAtLeast(0.0)
        val dir = if (pos.longSide) 1.0 else -1.0
        val fee = q * actual * feePct / 100.0
        val netLeg = (actual - pos.entry) * dir * q - fee
        val be = B2Logic.breakEven(pos.entry, pos.longSide)
        CapsuleCum.recordTp(p, "B2", 1)
        log("ТП1", pos.symbol, "50% @ ${fmt(actual)} (${if (raw.isMaker) "maker" else "taker/gap"}) · " +
            "BE ${fmt(be)} · TP2 ${fmt(pos.tp2)}")
        return pos.copy(qty = pos.qty - q, sl = be, stage = 1,
            realizedNet = pos.realizedNet + netLeg, feesPaid = pos.feesPaid + fee,
            lastProgressMs = now)
    }

    @Synchronized
    private fun closePosition(p: Prefs, pos: Position, tag: String, exit: Double,
                              now: Long, detail: String) {
        if (positions.none { it.id == pos.id }) return
        val actualExit = SimFillModel.takerFill(!pos.longSide, exit).price
        val dir = if (pos.longSide) 1.0 else -1.0
        val exitFee = pos.qty * actualExit * B2Logic.TAKER_FEE_PCT / 100.0
        val netLeg = (actualExit - pos.entry) * dir * pos.qty - exitFee
        val entryFeeQty = if (pos.legacy) pos.qty else pos.initQty
        val entryFees = entryFeeQty * pos.entry * B2Logic.TAKER_FEE_PCT / 100.0
        val net = finite(pos.realizedNet + netLeg - entryFees + pos.fundingNet)
        todayNet = finite(todayNet + net)
        closedToday++
        if (net > 0.0) winsToday++
        CapsuleCum.recordClose(p, "B2", pos.symbol, net, now)
        CapsuleExposure.release("B2", pos.symbol, pos.longSide)
        cooldownUntil[pos.symbol] = now + COOLDOWN_CLOSE_MS
        positions = positions.filter { it.id != pos.id }
        markEvent(pos.eventId, "EXIT:$tag")
        registerCloseStat(p, net)
        log(tag, pos.symbol, "taker ${fmt(actualExit)} → нетто ${fmtS(net)} USDT · " +
            "MFE ${"%.2f".format(pos.mfeR)}R / MAE ${"%.2f".format(pos.maeR)}R · $detail")
        recordTrade(p, pos, tag, actualExit, net, exitFee, now, detail)
        persist(p)
    }

    suspend fun manualClose(p: Prefs, positionId: String): Boolean {
        val pos = positions.firstOrNull { it.id == positionId } ?: return false
        val api = BybitApi("", "", BybitEnv.MAINNET)
        val ticker = runCatching { api.tickers("linear", pos.symbol).firstOrNull() }.getOrNull() ?: return false
        return manualCloseAt(p, positionId, ticker.lastPrice, System.currentTimeMillis())
    }

    internal fun manualCloseAt(p: Prefs, positionId: String, price: Double, now: Long): Boolean {
        val pos = positions.firstOrNull { it.id == positionId } ?: return false
        if (price <= 0.0 || !price.isFinite()) return false
        closePosition(p, pos, "РУЧНОЕ", price, now, "свежая REST-цена, идемпотентный taker close")
        return true
    }

    private fun replace(pos: Position) { positions = positions.map { if (it.id == pos.id) pos else it } }

    private fun recordTrade(p: Prefs, pos: Position, reason: String, exit: Double,
                            net: Double, finalExitFee: Double, now: Long, detail: String) {
        val arr = runCatching { JSONArray(p.b2cTradeLedger) }.getOrElse { JSONArray() }
        val risk = pos.initQty * pos.riskAbs0
        val o = JSONObject()
        o.put("ts", now); o.put("id", pos.id); o.put("event", pos.eventId)
        o.put("s", pos.symbol); o.put("side", if (pos.longSide) "L" else "S"); o.put("tf", TF_MIN)
        o.put("entry", finite(pos.entry)); o.put("exit", finite(exit)); o.put("net", finite(net))
        o.put("r", if (risk > 0.0) finite(net / risk) else 0.0)
        o.put("mfe", finite(pos.mfeR)); o.put("mae", finite(pos.maeR))
        o.put("fees", finite(pos.feesPaid + finalExitFee)); o.put("funding", finite(pos.fundingNet))
        o.put("latency", now - pos.bornMs); o.put("vol", finite(pos.volRatio))
        o.put("stage", pos.stage); o.put("reason", reason); o.put("detail", detail)
        arr.put(o)
        while (arr.length() > 2000) arr.remove(0)
        p.b2cTradeLedger = arr.toString()
    }

    fun tradeLedger(): List<String> {
        val p = prefs ?: return emptyList()
        val arr = runCatching { JSONArray(p.b2cTradeLedger) }.getOrElse { return emptyList() }
        val f = java.text.SimpleDateFormat("dd.MM HH:mm:ss", java.util.Locale.US)
        return (arr.length() - 1 downTo 0).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            "${f.format(java.util.Date(o.optLong("ts")))} | ${o.optString("s")} ${o.optString("side")} | " +
                "${o.optString("reason")} | ${fmtS(finite(o.optDouble("net")))} USDT | " +
                "${fmt(finite(o.optDouble("r")))}R | MFE ${fmt(finite(o.optDouble("mfe")))} / " +
                "MAE ${fmt(finite(o.optDouble("mae")))} | fees ${fmt(finite(o.optDouble("fees")))} / " +
                "funding ${fmtS(finite(o.optDouble("funding")))}"
        }
    }

    private fun registerSignalStat(p: Prefs) {
        val stats = ScannerTfStats.fromJson(p.scannerTfStatsJson)
        p.scannerTfStatsJson = ScannerTfStats.toJson(ScannerTfStats.registerSignals(stats, "B2", TF_MIN, 1))
    }
    private fun registerOrderStat(p: Prefs) {
        val stats = ScannerTfStats.fromJson(p.scannerTfStatsJson)
        p.scannerTfStatsJson = ScannerTfStats.toJson(ScannerTfStats.registerOrderOpened(stats, "B2", TF_MIN))
    }
    private fun registerCloseStat(p: Prefs, net: Double) {
        val stats = ScannerTfStats.fromJson(p.scannerTfStatsJson)
        p.scannerTfStatsJson = ScannerTfStats.toJson(ScannerTfStats.registerClose(stats, "B2", TF_MIN, finite(net)))
    }

    @Synchronized
    private fun log(kind: String, symbol: String, text: String) {
        val p = prefs ?: return
        val arr = runCatching { JSONArray(p.b2cJournal) }.getOrElse { JSONArray() }
        val o = JSONObject().put("ts", System.currentTimeMillis()).put("k", kind).put("s", symbol).put("t", text)
        arr.put(o)
        while (arr.length() > JOURNAL_CAP) arr.remove(0)
        p.b2cJournal = arr.toString()
    }

    fun journal(): List<String> {
        val p = prefs ?: return emptyList()
        val arr = runCatching { JSONArray(p.b2cJournal) }.getOrElse { return emptyList() }
        val f = java.text.SimpleDateFormat("dd.MM HH:mm:ss", java.util.Locale.US)
        return (arr.length() - 1 downTo 0).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            "${f.format(java.util.Date(o.optLong("ts")))} | ${o.optString("k")} | ${o.optString("s")} | ${o.optString("t")}"
        }
    }

    private fun markEvent(id: String, state: String) { if (id.isNotBlank()) handledEvents[id] = state }

    @Synchronized
    private fun persist(p: Prefs) {
        val arr = JSONArray()
        for (x in positions) {
            val o = JSONObject()
            o.put("id", x.id); o.put("s", x.symbol); o.put("l", x.longSide); o.put("event", x.eventId)
            o.put("lvl", finite(x.boundary)); o.put("rb", x.reclaimBarMs)
            o.put("e", finite(x.entry)); o.put("sl", finite(x.sl)); o.put("t1", finite(x.tp1)); o.put("t2", finite(x.tp2))
            o.put("q", finite(x.qty)); o.put("q0", finite(x.initQty)); o.put("b", x.bornMs)
            o.put("rp", finite(x.riskPct)); o.put("ra", finite(x.riskAbs0)); o.put("ap", finite(x.atrPct))
            o.put("st", x.stage); o.put("rn", finite(x.realizedNet)); o.put("fees", finite(x.feesPaid))
            o.put("fund", finite(x.fundingNet)); o.put("mfe", finite(x.mfeR)); o.put("mae", finite(x.maeR))
            o.put("prog", x.lastProgressMs); o.put("nf", x.nextFundingMs); o.put("lf", x.lastFundingMs)
            o.put("vol", finite(x.volRatio)); o.put("legacy", x.legacy)
            arr.put(o)
        }
        p.b2cPositions = JSONObject().put("v", 2).put("positions", arr).toString()
        // vc420 П1: окна реклейма переживают перезапуск бота
        val par = JSONArray()
        for (x in pendingSweeps) {
            val o = JSONObject()
            o.put("id", x.eventId); o.put("s", x.symbol); o.put("l", x.longSide)
            o.put("b", finite(x.boundary)); o.put("opp", finite(x.opposite))
            o.put("ex", finite(x.sweepExtreme)); o.put("atr", finite(x.atrAbs))
            o.put("ap", finite(x.atrPct)); o.put("vol", finite(x.volRatio))
            o.put("sw", x.sweepBarMs); o.put("rb", x.reclaimBarMs)
            o.put("aw", x.awaitingReclaim)
            par.put(o)
        }
        p.b2cPending = par.toString()
        val events = JSONArray()
        handledEvents.entries.sortedBy { it.key }.takeLast(2000).forEach { (id, state) ->
            events.put(JSONObject().put("id", id).put("state", state))
        }
        p.b2cEvents = JSONObject().put("v", 1).put("items", events).toString()
        val cds = JSONArray()
        val now = System.currentTimeMillis()
        cooldownUntil.entries.filter { it.value > now }.forEach { (s, until) ->
            cds.put(JSONObject().put("s", s).put("u", until))
        }
        p.b2cCooldowns = JSONObject().put("v", 1).put("items", cds).toString()
        p.b2cTodayNet = finite(todayNet); p.b2cClosedToday = closedToday; p.b2cWinsToday = winsToday
    }

    private fun restore() {
        val p = prefs ?: return
        val root = runCatching { JSONObject(p.b2cPositions) }.getOrNull()
        val arr = root?.optJSONArray("positions")
            ?: runCatching { JSONArray(p.b2cPositions) }.getOrElse { JSONArray() }
        val restored = ArrayList<Position>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val entry = finite(o.optDouble("e")); val sl = finite(o.optDouble("sl"))
            val born = o.optLong("b")
            val legacy = root == null || o.optBoolean("legacy", false)
            restored += Position(o.optString("id"), o.optString("s"), o.optBoolean("l", true),
                o.optString("event", o.optString("id")), o.optDouble("lvl"), o.optLong("rb", Long.MAX_VALUE),
                entry, sl, o.optDouble("t1"), o.optDouble("t2"), o.optDouble("q"),
                o.optDouble("q0", o.optDouble("q")), born, o.optDouble("rp"),
                o.optDouble("ra", abs(entry - sl)), o.optDouble("ap"), o.optInt("st"),
                finite(o.optDouble("rn")), finite(o.optDouble("fees",
                    o.optDouble("q0", o.optDouble("q")) * entry * B2Logic.TAKER_FEE_PCT / 100.0)),
                finite(o.optDouble("fund")), finite(o.optDouble("mfe")), finite(o.optDouble("mae")),
                o.optLong("prog", born), o.optLong("nf"), o.optLong("lf"),
                finite(o.optDouble("vol")), legacy)
        }
        positions = restored
        // vc420 П1: восстановление окон реклейма
        val parr = runCatching { JSONArray(p.b2cPending) }.getOrElse { JSONArray() }
        val sweeps = ArrayList<B2Logic.Signal>()
        for (i in 0 until parr.length()) {
            val o = parr.optJSONObject(i) ?: continue
            sweeps += B2Logic.Signal(o.optString("id"), o.optString("s"),
                o.optBoolean("l", true), o.optDouble("b"), o.optDouble("opp"),
                o.optDouble("ex"), o.optDouble("atr"), o.optDouble("ap"),
                o.optDouble("vol"), o.optLong("sw"), o.optLong("rb"),
                o.optBoolean("aw", true))
        }
        pendingSweeps = sweeps.filter { it.eventId.isNotBlank() && it.symbol.isNotBlank() }
        todayNet = finite(p.b2cTodayNet); closedToday = p.b2cClosedToday; winsToday = p.b2cWinsToday
        restored.forEach { CapsuleExposure.rehydrate("B2", it.symbol, it.longSide) }
        val ev = runCatching { JSONObject(p.b2cEvents).optJSONArray("items") }.getOrNull() ?: JSONArray()
        handledEvents.clear()
        for (i in 0 until ev.length()) ev.optJSONObject(i)?.let { handledEvents[it.optString("id")] = it.optString("state") }
        val cd = runCatching { JSONObject(p.b2cCooldowns).optJSONArray("items") }.getOrNull() ?: JSONArray()
        cooldownUntil.clear()
        val now = System.currentTimeMillis()
        for (i in 0 until cd.length()) cd.optJSONObject(i)?.let {
            if (it.optLong("u") > now) cooldownUntil[it.optString("s")] = it.optLong("u")
        }
    }

    private fun finite(v: Double): Double = if (v.isFinite()) v else 0.0
    private fun fmt(v: Double): String {
        val a = abs(v)
        val d = when { a >= 100 -> 2; a >= 1 -> 4; a >= 0.01 -> 6; else -> 8 }
        return "%.${d}f".format(v)
    }
    private fun fmtS(v: Double): String = (if (v >= 0.0) "+" else "") + "%.2f".format(v)
    private fun time(ms: Long): String = if (ms <= 0L) "—" else
        java.text.SimpleDateFormat("dd.MM HH:mm:ss", java.util.Locale.US).format(java.util.Date(ms))
}
