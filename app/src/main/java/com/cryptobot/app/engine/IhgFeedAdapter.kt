package com.cryptobot.app.engine

import com.cryptobot.app.indicators.Indicators
import java.util.concurrent.ConcurrentHashMap

// ═══════════════ R366 (К2): FEED ADAPTER — рыночный фид контура IHG-2 ═══════════════
// Выделено из IhgBotManager (god object, аудит А2). Здесь живёт всё, что ЧИТАЕТ
// рынок: персональные задания сканера IhgTaskScanner, готовность фида,
// структурный контекст R313 (гистерезис направления, антидубли событий свипов
// и CHoCH), радар манипуляций. Команд не рождает, на биржу не ходит,
// состояния ядра не пишет — только данные и их устойчивость.

/** Рыночный фид IHG-2. Оркестратор (IhgBotManager) владеет жизненным циклом;
 *  политика (Ihg2PolicyCenter) получает данные через этот адаптер. */
internal class IhgFeedAdapter(private val mgr: IhgBotManager) {

    /** Сканер персональных заданий IHG (singleton контура). */
    val feedScanner: IhgTaskScanner by lazy { IhgTaskScanner.get(mgr.context) }
    /** Актуальные задания по botId (атомарно пересобираются syncScannerTasks). */
    val scanSpecs = ConcurrentHashMap<String, IhgScanTaskSpec>()

    // ── радар манипуляций по символу ──
    private val radars = ConcurrentHashMap<String, IhgRadar>()

    /** Доступ к живому радару БЕЗ создания (null — радара нет; читатель сам
     *  решает «нет данных → нет вето»). */
    internal fun radarPeek(symbol: String): IhgRadar? = radars[symbol]

    /** Радар символа (создаётся при первом обращении). R315-D: сырое событие
     *  манипуляции → досье исходов движка символа (байесовский учёт
     *  предсказательности радара; вето класса возвращается мозгу outVetoL/S). */
    internal fun radarOf(symbol: String): IhgRadar =
        radars.getOrPut(symbol) {
            IhgRadar(symbol, onEvent = { mgr.pushEvent(it) }).apply {
                onManip = { dir, px, ms ->
                    mgr.engines.values.firstOrNull { it.config.symbol == symbol }
                        ?.registerStructSignal(
                            if (dir < 0) "MANIP_DN" else "MANIP_UP",
                            dir, px, spike = true, vwapDeep = false, nowMs = ms)
                }
            }
        }

    /** Радар живёт, пока на символе есть боты (вызывает оркестратор). */
    internal fun removeRadar(symbol: String) { radars.remove(symbol) }

    // ── R313: структурная память на символ (антидубли событий) ──
    private data class StructMemo(var dir: Int = 0, var sweepKeyL: String = "", var sweepKeyS: String = "")
    private val structMemos = HashMap<String, StructMemo>()

    // Устойчивый контекст для мозга; сырые CHoCH остаются только событием.
    private data class Hyst(var accepted: Int = 0, var cand: Int = 0, var sinceMs: Long = 0L)
    private val hystFast = HashMap<String, Hyst>()
    private val hystHtf = HashMap<String, Hyst>()

    private fun hystDir(map: HashMap<String, Hyst>, symbol: String, raw: Int, nowMs: Long): Int {
        val h = map.getOrPut(symbol) { Hyst() }
        if (raw == h.accepted) { h.cand = raw; h.sinceMs = nowMs; return h.accepted }
        if (raw != h.cand) { h.cand = raw; h.sinceMs = nowMs; return h.accepted }
        if (nowMs - h.sinceMs >= IhgBotManager.STRUCT_HYST_MS) h.accepted = raw
        return h.accepted
    }

    /** Устойчивое направление быстрого ТФ (гистерезис STRUCT_HYST_MS). */
    internal fun dirFast(symbol: String, raw: Int, nowMs: Long): Int =
        hystDir(hystFast, symbol, raw, nowMs)

    /** Устойчивое направление старшего ТФ. */
    internal fun dirHtf(symbol: String, raw: Int, nowMs: Long): Int =
        hystDir(hystHtf, symbol, raw, nowMs)

    /** R313: перевод структурных событий в ядро и журнал.
     *  Свип+возврат → окно разворота в ядре (onSweepReclaim) + метка на график;
     *  смена dir через CHoCH → метка + строка журнала. Каждое событие — раз
     *  (дедуп по уровню и минуте бара). */
    internal fun handleStructEvents(engine: Ihg2Engine, s: Ihg2StructState,
                                    price: Double, nowMs: Long) {
        val memo = structMemos.getOrPut(engine.config.symbol) { StructMemo() }
        if (s.sweepDownReclaim) {
            val key = "%.6g".format(s.sweptLevel) + ":" + (s.sweepMs / 60_000L)
            if (memo.sweepKeyL != key) {
                memo.sweepKeyL = key
                engine.onSweepReclaim(IhgLegSide.LONG, s.reclaimPrice, s.sweptLevel, nowMs,
                    spike = s.volSpike, vwapDeep = s.vwapDev <= -1.5)
                mgr.pushEvent("🔱 ${engine.config.symbol}: снос лоу ${"%.6g".format(s.sweptLevel)}" +
                    " и возврат ${"%.6g".format(s.reclaimPrice)}" +
                    (if (s.volSpike) " со всплеском объёма" else "") +
                    (if (s.vwapDev <= -1.5) ", глубоко под VWAP" else "") +
                    " — вооружаю ЛОНГ-окно разворота")
            }
        }
        if (s.sweepUpReclaim) {
            val key = "%.6g".format(s.sweptLevel) + ":" + (s.sweepMs / 60_000L)
            if (memo.sweepKeyS != key) {
                memo.sweepKeyS = key
                engine.onSweepReclaim(IhgLegSide.SHORT, s.reclaimPrice, s.sweptLevel, nowMs,
                    spike = s.volSpike, vwapDeep = s.vwapDev >= 1.5)
                mgr.pushEvent("🔱 ${engine.config.symbol}: снос хая ${"%.6g".format(s.sweptLevel)}" +
                    " и возврат ${"%.6g".format(s.reclaimPrice)}" +
                    (if (s.volSpike) " со всплеском объёма" else "") +
                    (if (s.vwapDev >= 1.5) ", высоко над VWAP" else "") +
                    " — вооружаю ШОРТ-окно разворота")
            }
        }
        if (s.dir != memo.dir) {
            if (s.dir == 1 && s.chochUp) {
                engine.addStructMark(nowMs, "CHOCH_UP", price)
                // R314: CHoCH тоже получает досье — измеряем его предиктивность (без вето в v1)
                engine.registerStructSignal("CHOCH_UP", 1, price,
                    spike = false, vwapDeep = s.vwapDev >= 1.5, nowMs = nowMs)
                mgr.pushEvent("🔀 ${engine.config.symbol}: CHoCH вверх — структура сменилась на ВОСХОДЯЩУЮ (пробит последний нижний максимум ${"%.6g".format(s.lastSwingHigh)})")
            } else if (s.dir == -1 && s.chochDown) {
                engine.addStructMark(nowMs, "CHOCH_DOWN", price)
                engine.registerStructSignal("CHOCH_DOWN", -1, price,
                    spike = false, vwapDeep = s.vwapDev <= -1.5, nowMs = nowMs)
                mgr.pushEvent("🔀 ${engine.config.symbol}: CHoCH вниз — структура сменилась на НИСХОДЯЩУЮ (пробит последний нижний минимум ${"%.6g".format(s.lastSwingLow)})")
            }
            memo.dir = s.dir
        }
    }

    /** Прайминг контекста из снимка сканера: ATR/ADX/DI быстрого ТФ, дневной
     *  ATR (оценка по трендовому ТФ), фандинг, направление тренда. */
    internal fun primeContext(engine: Ihg2Engine, rt: IhgBotManager.Runtime) {
        val snap = feedScanner.snapshot(engine.config.id) ?: return
        val price = snap.price
        if (price <= 0) return
        val atrAbs = Indicators.atr(snap.fastCandles, 14) ?: 0.0
        val atrPct = if (price > 0) atrAbs / price * 100.0 else 0.0
        val di = Indicators.adxDi(snap.fastCandles, 14)
        val adx = di?.first ?: 0.0   // R313: ADX — справочный дескриптор силы, власть изъята
        // R313: авторитет направления — СТРУКТУРА рынка (свинги, CHoCH, свипы)
        val struct = Ihg2Structure.analyze(snap.fastCandles, price)
        val nowMs = System.currentTimeMillis()
        handleStructEvents(engine, struct, price, nowMs)
        val trendAtr = Indicators.atr(snap.trendCandles, 14) ?: 0.0
        if (trendAtr > 0) {
            val tfMin = snap.trendTfMin.coerceAtLeast(1)
            rt.atrDayFrac = trendAtr / price * kotlin.math.sqrt(1440.0 / tfMin)
        }
        val htfDir = if (snap.trendCandles.size >= 30)
            Ihg2Structure.analyze(snap.trendCandles, price).dir else 0
        engine.updateContext(adx, atrPct, snap.fundingRate8h, snap.nextFundingMs,
            dirFast(engine.config.symbol, struct.dir, nowMs), struct.conf,
            dirHtf(engine.config.symbol, htfDir, nowMs), rt.atrDayFrac,
            snap.fastCandles, snap.trendCandles)
    }

    /** Готовность полного рыночного контекста конкретного botId. */
    internal fun scanFeedReady(id: String, nowMs: Long): Boolean {
        val spec = scanSpecs[id] ?: return false
        val snap = feedScanner.snapshot(id) ?: return false
        if (snap.fastTfMin != spec.fastTfMin || snap.trendTfMin != spec.trendTfMin ||
            snap.volTfMin != spec.volTfMin) return false
        val series = snap.series.mapValues { (_, item) ->
            IhgScanFeedSeries(item.candles.size, item.lastBarCloseMs)
        }.toMutableMap()
        if (series.isEmpty()) {
            series[spec.fastTfMin] = IhgScanFeedSeries(snap.fastCandles.size, snap.fastAtMs)
            series[spec.trendTfMin] = IhgScanFeedSeries(snap.trendCandles.size, snap.trendAtMs)
            series[spec.volTfMin] = IhgScanFeedSeries(snap.volCandles.size, snap.volAtMs)
        }
        return ihgScanFeedReady(spec, snap.revision, snap.price, snap.candles1m.size,
            series, nowMs)
    }

    /** Мозг каждого бота пересобирает своё задание; сканер получает весь набор
     *  атомарно. Остановленный flat исчезает, stopped с риском остаётся PROTECT. */
    internal fun syncScannerTasks(nowMs: Long) {
        val desired = LinkedHashMap<String, IhgScanTaskSpec>()
        mgr._bots.value.forEach { cfg ->
            val engine = mgr.engines[cfg.id]
            val policy = mgr.policies[cfg.id]
            if (engine != null && policy != null) {
                val spec = policy.scanTask(engine.state.value, nowMs, scanSpecs[cfg.id],
                    feedReady = scanFeedReady(cfg.id, nowMs),
                    bootstrapping = mgr.runtimes[cfg.id]?.ready != true)
                if (spec != null) desired[cfg.id] = spec
            } else {
                scanSpecs[cfg.id]?.takeIf { it.mode == IhgScanMode.PROTECT }
                    ?.let { desired[cfg.id] = it }
            }
        }
        scanSpecs.clear(); scanSpecs.putAll(desired)
        feedScanner.syncTasks(desired.values.toList())
    }

    /** После перезапуска приложения stopped flat не опрашивается. Снапшот с
     *  позицией/pending получает защитное наблюдение ещё до решения автозапуска. */
    internal fun restoreProtectiveScanTasks() {
        val nowMs = System.currentTimeMillis()
        mgr._bots.value.forEach { cfg ->
            // Живые ядра планирует только syncScannerTasks: сохранённый снимок
            // другой монеты не должен откатить её актуальный режим или TF candidate.
            if (mgr.engines.containsKey(cfg.id)) return@forEach
            val state = mgr.prefs.loadIhg2State(cfg.id)?.let { json ->
                runCatching { ihg2StateFromJson(json) }.getOrNull()
            } ?: return@forEach
            Ihg2PolicyCenter.protectiveScanTask(cfg, state, nowMs)
                ?.let { scanSpecs[cfg.id] = it }
        }
        feedScanner.syncTasks(scanSpecs.values.toList())
    }
}
