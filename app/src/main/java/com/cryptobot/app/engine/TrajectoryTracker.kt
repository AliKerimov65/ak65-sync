package com.cryptobot.app.engine

import android.content.Context
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.sqrt
import org.json.JSONObject

/**
 * R291 «ТЕЛЕМЕТРИЯ ТРАЕКТОРИЙ»: блок-агностичное ядро снятия траекторий
 * открытых позиций всех движков. Нулевые торговые полномочия.
 *
 * Архитектура (правило оператора «все решения в комплексе» и план
 * последовательного редизайна блоков): движки отдают только тонкую витрину
 * позиций [PosSample] через зарегистрированные провайдеры; всё производное
 * (MFE/MAE от входа, тиковая волатильность, возраст, дистанции, форвард-
 * метки +5/+15/+60 мин, призрак first-hit «держать без изменений») считает
 * ядро по потоку цен. Редизайн любого блока меняет только его адаптер —
 * формат журнала и ядро остаются стабильными.
 *
 * Закрытие позиции НЕ прекращает наблюдение: снимок close тоже получает
 * реестр меток, поэтому журнал отвечает и на вопрос «а что было бы, если
 * держать» — это контрфактный призрак выхода, нужный R292/R293.
 *
 * Честные ограничения гранулярности (фиксируем осознанно):
 *  - цены приходят с опросом провайдеров раз SNAP_MS, поэтому MFE/MAE и
 *    first-hit видят экстремумы с точностью до минуты, не внутри минуты;
 *  - метка горизонта пишется на первом тике ПОСЛЕ горизонта (лага ≤ тика);
 *  - после закрытия позиции цена её символа обновляется, пока символ жив в
 *    других движках или пока свежесть кэша не истечёт (PRICE_STALE_MS);
 *    дальше метки по этому символу ждут освежения (priceRefresher, если
 *    приложение его подключило) либо остаются невосполненными — это
 *    задокументированный компромисс вместо скрытого сетевого опроса;
 *  - «закрытием» считается исчезновение позиции из витрины её движка при
 *    условии, что движок в этой волне ответил (enginesPresent): молчание
 *    адаптера никогда не порождает ложных закрытий.
 */
object TrajectoryTracker {

    const val SNAP_MS = 60_000L
    const val TICK_MS = 20_000L
    const val PRICE_STALE_MS = 300_000L
    private const val TVOL_WINDOW = 32
    private val HORIZONS_SEC = longArrayOf(300, 900, 3600)
    private const val FIRST_HIT_WINDOW_SEC = 3600L
    private const val RESTORE_TAIL_LINES = 12_000

    /** Витрина одной открытой позиции от адаптера движка. */
    data class PosSample(
        val engine: String,                 // "IHG" | "CONTOUR" | "ACTA"
        val pid: String,                    // уникальный id позиции в движке
        val symbol: String,
        val side: String,                   // "L" | "S"
        val qty: Double,
        val entry: Double,
        val price: Double,
        val leverage: Double,
        val sl: Double = 0.0,               // 0 — стоп не задан
        val tp: Double = 0.0,               // 0 — тейк не задан
        val openTimeMs: Long = 0L,          // 0 — неизвестно (возьмём первый замер)
        val extras: Map<String, String> = emptyMap(),
    )

    /** Провайдер витрины позиций одного движка (регистрируют адаптеры). */
    fun interface Provider { fun samples(): List<PosSample> }

    /**
     * R292: готовый снимок позиции ПОСЛЕ всех вычислений ядра (то, что ушло
     * в журнал + служебные поля). Слушатель получает копию на каждый
     * записанный снимок (open/tick/close) — блок-агностично, нулевые
     * торговые полномочия. Первый потребитель — теневой советник
     * [PositionAdvisor].
     */
    data class SnapView(
        val sid: String, val engine: String, val pid: String, val symbol: String,
        val side: String, val event: String,           // open | tick | close
        val qty: Double, val entry: Double, val px: Double, val lev: Double,
        val sl: Double, val tp: Double,
        val upPct: Double, val mfePct: Double, val maePct: Double,
        val ageMin: Double, val dtpPct: Double, val dslPct: Double,
        val tvolPct: Double, val muPct: Double,
        val extras: Map<String, String>, val nowMs: Long,
    )

    /** Слушатель готовых снимков (советник R292). Ошибка слушателя НИКОГДА
     *  не прерывает телеметрию — ядро изолирует её через runCatching. */
    @Volatile private var snapListener: ((SnapView) -> Unit)? = null

    /** Подписка на поток снимков (идемпотентно, последний вызов побеждает). */
    fun setSnapListener(l: ((SnapView) -> Unit)?) {
        snapListener = l
        core?.snapListener = l
    }

    /** Освежитель цен для символов с незакрытыми метками (опционально). */
    fun interface PriceRefresher { fun refresh(symbols: Set<String>): Map<String, Double> }

    /** Освежитель funding-ставок активных символов (опционально, раз FUNDING_MS). */
    fun interface FundingRefresher { fun refresh(symbols: Set<String>): Map<String, Double> }

    private val providers = CopyOnWriteArrayList<Pair<String, Provider>>()

    @Volatile var priceRefresher: PriceRefresher? = null
    @Volatile var fundingRefresher: FundingRefresher? = null
    const val FUNDING_MS = 300_000L
    @Volatile private var lastFundingMs = 0L

    /** Регистрация адаптера движка (идемпотентно по имени). */
    fun registerProvider(name: String, p: Provider) {
        providers.removeAll { it.first == name }
        providers.add(name to p)
    }

    // ------------------------------------------------------------------
    // Ядро (чистое, без Android — тестируется JVM-тестами)
    // ------------------------------------------------------------------

    internal class Core(
        val sink: (String) -> Unit,
        var muPctProvider: () -> Double = { 0.0 },
    ) {
        internal class PosState(
            val engine: String, val pid: String, val symbol: String, val side: String,
            val entry: Double, var openTimeMs: Long,
            var mfePct: Double = 0.0, var maePct: Double = 0.0,
            var lastPx: Double = 0.0, var lastSl: Double = 0.0, var lastTp: Double = 0.0,
            var lastSnapMs: Long = 0L,
            var seenThisSweep: Boolean = false,
        )

        internal class Pending(
            val sid: String, val ts: Long, val symbol: String, val side: String,
            val px0: Double, val sl: Double, val tp: Double,
            val written: MutableSet<Long> = mutableSetOf(),
            var firstHitDone: Boolean = false,
        )

        internal val positions = HashMap<String, PosState>()
        internal val pendings = LinkedHashMap<String, Pending>()
        internal val lastPxBySymbol = HashMap<String, Pair<Double, Long>>()
        internal val returnsBySymbol = HashMap<String, ArrayDeque<Double>>()
        internal val fundingBySymbol = HashMap<String, Double>()
        private var sidSeq = 0

        /** R292: слушатель готовых снимков (ставит продакшн-обвязка из
         *  [TrajectoryTracker.setSnapListener]). */
        @Volatile var snapListener: ((SnapView) -> Unit)? = null

        /** Кэш funding-ставок (доля за 8 ч, как отдаёт Bybit). */
        fun noteFunding(map: Map<String, Double>) {
            map.forEach { (sym, f) -> fundingBySymbol[sym] = f }
        }

        /**
         * Одна волна опроса: samples — все живые позиции, enginesPresent —
         * имена движков, чей адаптер в этой волне ответил без ошибки.
         */
        fun sweep(samples: List<PosSample>, nowMs: Long, enginesPresent: Set<String>) {
            // 1. цены символов и доходности
            samples.forEach { s ->
                if (s.price > 0) {
                    val prev = lastPxBySymbol[s.symbol]
                    if (prev != null && prev.first > 0 && nowMs - prev.second in 30_000..180_000) {
                        val r = (s.price - prev.first) / prev.first
                        val dq = returnsBySymbol.getOrPut(s.symbol) { ArrayDeque() }
                        dq.addLast(r)
                        while (dq.size > TVOL_WINDOW) dq.removeFirst()
                    }
                    lastPxBySymbol[s.symbol] = s.price to nowMs
                }
            }
            // 2. открытия/тики
            positions.values.forEach { it.seenThisSweep = false }
            samples.forEach { s ->
                if (s.entry <= 0 || s.qty <= 0 || s.price <= 0) return@forEach
                val key = "${s.engine}|${s.pid}"
                val dir = if (s.side == "S") -1.0 else 1.0
                val upPct = dir * (s.price / s.entry - 1.0) * 100.0
                var st = positions[key]
                if (st == null) {
                    st = PosState(s.engine, s.pid, s.symbol, s.side, s.entry,
                        if (s.openTimeMs > 0) s.openTimeMs else nowMs,
                        mfePct = maxOf(0.0, upPct), maePct = minOf(0.0, upPct),
                        lastPx = s.price, lastSl = s.sl, lastTp = s.tp)
                    positions[key] = st
                    st.seenThisSweep = true
                    emitSnap(st, s.qty, s.price, s.leverage, s.sl, s.tp, upPct, "open", nowMs, s.extras)
                    st.lastSnapMs = nowMs
                } else {
                    st.seenThisSweep = true
                    st.lastPx = s.price
                    if (s.sl > 0) st.lastSl = s.sl
                    if (s.tp > 0) st.lastTp = s.tp
                    if (upPct > st.mfePct) st.mfePct = upPct
                    if (upPct < st.maePct) st.maePct = upPct
                    if (nowMs - st.lastSnapMs >= SNAP_MS) {
                        emitSnap(st, s.qty, s.price, s.leverage, s.sl, s.tp, upPct, "tick", nowMs, s.extras)
                        st.lastSnapMs = nowMs
                    }
                }
            }
            // 3. закрытия: позиция исчезла из витрины ОТВЕТИВШЕГО движка
            val closed = positions.values
                .filter { !it.seenThisSweep && it.engine in enginesPresent }
                .map { it.engine + "|" + it.pid }
            closed.forEach { key ->
                val st = positions.remove(key) ?: return@forEach
                val dir = if (st.side == "S") -1.0 else 1.0
                val upPct = if (st.entry > 0 && st.lastPx > 0)
                    dir * (st.lastPx / st.entry - 1.0) * 100.0 else 0.0
                // close-снимок с последними известными уровнями: реестр меток
                // продолжает следить и отвечает «что было бы, если держать».
                emitSnap(st, 0.0, st.lastPx, 0.0, st.lastSl, st.lastTp, upPct, "close", nowMs, emptyMap())
            }
            // 4. жнец меток
            reap(nowMs)
        }

        private fun emitSnap(st: PosState, qty: Double, px: Double, lev: Double,
                             sl: Double, tp: Double, upPct: Double,
                             event: String, nowMs: Long, extras: Map<String, String>) {
            val sid = nextSid(nowMs)
            // funding — рыночный признак символа: ядро подмешивает само,
            // адаптер может переопределить своим значением ("fr" в extras).
            val x = if (extras.containsKey("fr")) extras else {
                val f = fundingBySymbol[st.symbol]
                if (f != null) extras + ("fr" to "%.5f".format(f)) else extras
            }
            sink(TrajectoryLog.snapLine(
                sid = sid, ts = nowMs, eng = st.engine, pid = st.pid,
                sym = st.symbol, side = st.side, event = event,
                qty = qty, entry = st.entry, px = px, lev = lev,
                sl = sl, tp = tp,
                upPct = upPct, mfePct = st.mfePct, maePct = st.maePct,
                ageMin = (nowMs - st.openTimeMs) / 60_000.0,
                dtpPct = distPct(px, tp), dslPct = distPct(px, sl),
                tvolPct = tvol(st.symbol), muPct = muPctProvider(),
                extras = x))
            pendings[sid] = Pending(sid, nowMs, st.symbol, st.side, px, sl, tp)
            // R292: готовый снимок — слушателю (теневой советник). Его сбой
            // не имеет права ронять телеметрию, изолируем.
            snapListener?.let { l ->
                runCatching {
                    l(SnapView(
                        sid = sid, engine = st.engine, pid = st.pid,
                        symbol = st.symbol, side = st.side, event = event,
                        qty = qty, entry = st.entry, px = px, lev = lev,
                        sl = sl, tp = tp,
                        upPct = upPct, mfePct = st.mfePct, maePct = st.maePct,
                        ageMin = (nowMs - st.openTimeMs) / 60_000.0,
                        dtpPct = distPct(px, tp), dslPct = distPct(px, sl),
                        tvolPct = tvol(st.symbol), muPct = muPctProvider(),
                        extras = x, nowMs = nowMs))
                }
            }
        }

        private fun nextSid(nowMs: Long): String = "s${nowMs}_${++sidSeq}"

        internal fun distPct(px: Double, level: Double): Double =
            if (level > 0 && px > 0) (level / px - 1.0) * 100.0 else 0.0

        internal fun tvol(symbol: String): Double {
            val dq = returnsBySymbol[symbol] ?: return 0.0
            if (dq.size < 4) return 0.0
            val n = dq.size
            val mean = dq.sum() / n
            val varr = dq.sumOf { (it - mean) * (it - mean) } / n
            return sqrt(varr) * 100.0
        }

        /** Жнец: метки горизонтов + призрак first-hit по свежим ценам. */
        fun reap(nowMs: Long, refreshed: Map<String, Double> = emptyMap()) {
            refreshed.forEach { (sym, px) ->
                if (px > 0) lastPxBySymbol[sym] = px to nowMs
            }
            val done = mutableListOf<String>()
            pendings.values.forEach { p ->
                val lp = lastPxBySymbol[p.symbol] ?: return@forEach
                val (px, pxTs) = lp
                if (px <= 0 || nowMs - pxTs > PRICE_STALE_MS) return@forEach
                val dir = if (p.side == "S") -1.0 else 1.0
                val ageSec = (nowMs - p.ts) / 1000.0
                // горизонтальные метки
                HORIZONS_SEC.forEach { h ->
                    if (h !in p.written && nowMs - p.ts >= h * 1000) {
                        val upPct = dir * (px / p.px0 - 1.0) * 100.0
                        sink(TrajectoryLog.labelLine(p.sid, h, px, upPct))
                        p.written.add(h)
                    }
                }
                // призрак first-hit «держать до TP/SL без изменений»
                if (!p.firstHitDone && (p.sl > 0 || p.tp > 0)) {
                    val hitTp = p.tp > 0 && (dir > 0 && px >= p.tp || dir < 0 && px <= p.tp)
                    val hitSl = p.sl > 0 && (dir > 0 && px <= p.sl || dir < 0 && px >= p.sl)
                    when {
                        hitTp -> {
                            sink(TrajectoryLog.labelLine(p.sid, -1, p.tp,
                                dir * (p.tp / p.px0 - 1.0) * 100.0, "tp", ageSec / 60.0))
                            p.firstHitDone = true
                        }
                        hitSl -> {
                            sink(TrajectoryLog.labelLine(p.sid, -1, p.sl,
                                dir * (p.sl / p.px0 - 1.0) * 100.0, "sl", ageSec / 60.0))
                            p.firstHitDone = true
                        }
                        ageSec >= FIRST_HIT_WINDOW_SEC -> {
                            sink(TrajectoryLog.labelLine(p.sid, -1, px,
                                dir * (px / p.px0 - 1.0) * 100.0, "none", ageSec / 60.0))
                            p.firstHitDone = true
                        }
                    }
                }
                val horizonsDone = p.written.containsAll(HORIZONS_SEC.toList())
                val fhDone = p.firstHitDone || (p.sl <= 0 && p.tp <= 0) ||
                    ageSec >= FIRST_HIT_WINDOW_SEC
                if (horizonsDone && fhDone) done.add(p.sid)
            }
            done.forEach { pendings.remove(it) }
        }

        /** Символы с незакрытыми метками и протухшей ценой (для освежителя). */
        fun staleLabelSymbols(nowMs: Long): Set<String> {
            return pendings.values
                .filter { p ->
                    val lp = lastPxBySymbol[p.symbol]
                    lp == null || nowMs - lp.second > PRICE_STALE_MS
                }
                .map { it.symbol }.toSet()
        }

        /**
         * Восстановление после перезапуска из хвоста журнала:
         *  - реестр меток для снимков младше окна first-hit (уже выписанные
         *    метки учитываются и не дублируются), включая close-снимки
         *    (призрак «если бы держали» переживает рестарт);
         *  - живые позиции и их MFE/MAE — из последнего не-close снимка
         *    каждого pid, чтобы экстремумы не обнулялись на перезапуске.
         */
        fun restore(lines: List<String>, nowMs: Long) {
            val labeled = HashMap<String, MutableSet<Long>>()
            val fhDone = HashSet<String>()
            val lastSnapByPid = HashMap<String, JSONObject>()
            lines.forEach { ln ->
                runCatching {
                    val o = JSONObject(ln)
                    when (o.optString("t")) {
                        "l" -> {
                            val sid = o.optString("sid")
                            val h = o.optLong("h", 0)
                            if (h > 0) labeled.getOrPut(sid) { mutableSetOf() }.add(h)
                            else fhDone.add(sid)
                        }
                        "s" -> {
                            val key = o.optString("eng") + "|" + o.optString("pid")
                            val prev = lastSnapByPid[key]
                            if (prev == null || o.optLong("ts", 0) >= prev.optLong("ts", 0)) {
                                lastSnapByPid[key] = o
                            }
                        }
                    }
                }
            }
            // живые позиции (последний снимок не close и позиция моложе суток)
            lastSnapByPid.values.forEach { o ->
                val ts = o.optLong("ts", 0)
                if (o.optString("e") == "close") return@forEach
                if (nowMs - ts > 86_400_000L) return@forEach
                val eng = o.optString("eng"); val pid = o.optString("pid")
                val key = "$eng|$pid"
                if (positions.containsKey(key)) return@forEach
                val ageMin = o.optDouble("age", 0.0)
                positions[key] = PosState(
                    engine = eng, pid = pid,
                    symbol = o.optString("sym"), side = o.optString("sd"),
                    entry = o.optDouble("en"),
                    openTimeMs = ts - (ageMin * 60_000).toLong(),
                    mfePct = o.optDouble("mfe", 0.0), maePct = o.optDouble("mae", 0.0),
                    lastPx = o.optDouble("px"),
                    lastSl = o.optDouble("sl", 0.0), lastTp = o.optDouble("tp", 0.0),
                    lastSnapMs = ts)
            }
            // реестр меток по всем свежим снимкам (open/tick/close)
            lines.forEach { ln ->
                runCatching {
                    val o = JSONObject(ln)
                    if (o.optString("t") != "s") return@runCatching
                    val ts = o.optLong("ts", 0)
                    if (nowMs - ts > FIRST_HIT_WINDOW_SEC * 1000) return@runCatching
                    val sid = o.optString("sid")
                    if (sid.isEmpty() || pendings.containsKey(sid)) return@runCatching
                    pendings[sid] = Pending(
                        sid = sid, ts = ts,
                        symbol = o.optString("sym"), side = o.optString("sd"),
                        px0 = o.optDouble("px"),
                        sl = o.optDouble("sl", 0.0), tp = o.optDouble("tp", 0.0),
                        written = labeled[sid] ?: mutableSetOf(),
                        firstHitDone = fhDone.contains(sid))
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Продакшн-обвязка
    // ------------------------------------------------------------------

    @Volatile internal var core: Core? = null
    @Volatile private var running = false

    /** Подключение журнала и петли опроса (вызывать один раз из приложения). */
    fun attach(context: Context) {
        TrajectoryLog.init(context)
        if (core == null) {
            val c = Core(sink = { line -> TrajectoryLog.append(line) },
                muPctProvider = { WalletMirror.snap.value?.marginUsedPct ?: 0.0 })
            c.snapListener = snapListener
            c.restore(TrajectoryLog.tailLines(RESTORE_TAIL_LINES), System.currentTimeMillis())
            core = c
        }
        // R292: теневой советник подключается к тому же потоку снимков
        // (идемпотентно; сам ничего не исполняет).
        PositionAdvisor.attach(context)
        if (running) return
        running = true
        Thread {
            while (running) {
                runCatching { tick() }
                Thread.sleep(TICK_MS)
            }
        }.apply { isDaemon = true; name = "trajectory-tracker" }.start()
    }

    internal fun tick() {
        val c = core ?: return
        val nowMs = System.currentTimeMillis()
        val all = ArrayList<PosSample>(64)
        val present = HashSet<String>()
        providers.forEach { (name, p) ->
            runCatching {
                val s = p.samples()
                present.add(name)          // адаптер ответил — его молчание = закрытия
                all.addAll(s)
            }
        }
        c.sweep(all, nowMs, present)
        // освежение цен символов с незакрытыми метками (если приложение дало освежитель)
        val stale = c.staleLabelSymbols(nowMs)
        if (stale.isNotEmpty()) {
            val refreshed = runCatching { priceRefresher?.refresh(stale) }.getOrNull().orEmpty()
            if (refreshed.isNotEmpty()) c.reap(nowMs, refreshed)
        }
        // funding-ставки активных символов раз FUNDING_MS (публичные данные)
        if (nowMs - lastFundingMs >= FUNDING_MS) {
            val syms = all.map { it.symbol }.toSet()
            if (syms.isNotEmpty()) {
                val f = runCatching { fundingRefresher?.refresh(syms) }.getOrNull().orEmpty()
                if (f.isNotEmpty()) {
                    c.noteFunding(f)
                    lastFundingMs = nowMs
                }
            }
        }
    }
}
