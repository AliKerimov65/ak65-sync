package com.cryptobot.app

import com.cryptobot.app.engine.AnalyticsSense
import com.cryptobot.app.engine.OrderEffectAnalyzer
import com.cryptobot.app.engine.PositionAdvisor
import com.cryptobot.app.engine.PositionAdvisorScorer
import com.cryptobot.app.engine.TrajectoryTracker
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * R292 «СОВЕТЧИК ПОСЛЕ ВХОДА» (ТЕНЬ) + мост AnalyticsSense (этапы A и B).
 * Нулевые торговые полномочия: тестируются предложения, призраки и табло.
 */
class PositionAdvisorR292Test {

    @Before
    fun setUp() {
        PositionAdvisor.resetForTests()
        AnalyticsSense.resetForTests()
        PositionAdvisorScorer.loadModel("") // изоляция: без модели, эвристика
    }

    @After
    fun tearDown() {
        PositionAdvisor.resetForTests()
        AnalyticsSense.resetForTests()
        PositionAdvisorScorer.loadModel("")
    }

    // ---- помощники ----

    private var snapSeq = 0
    private fun snap(
        engine: String = "CONTOUR", pid: String = "p1", symbol: String = "BTCUSDT",
        side: String = "L", event: String = "tick", entry: Double = 100.0,
        px: Double = 98.0, sl: Double = 95.0, tp: Double = 110.0,
        up: Double, mfe: Double, mae: Double, ageMin: Double = 10.0,
        dtp: Double = 12.2, dsl: Double = 3.06, tvol: Double = 0.05,
        mu: Double = 12.0, lev: Double = 5.0,
        extras: Map<String, String> = mapOf("blk" to "B2", "md" to "PAPER"),
        nowMs: Long = 1_000_000L,
    ) = TrajectoryTracker.SnapView(
        sid = "s${nowMs}_${++snapSeq}", engine = engine, pid = pid, symbol = symbol,
        side = side, event = event, qty = 0.5, entry = entry, px = px, lev = lev,
        sl = sl, tp = tp, upPct = up, mfePct = mfe, maePct = mae, ageMin = ageMin,
        dtpPct = dtp, dslPct = dsl, tvolPct = tvol, muPct = mu,
        extras = extras, nowMs = nowMs)

    private val tinyPack = """
        {"tag":"t1","base":0.0,"features_v":1,"dict_v":1,"trees":[
          {"nodes":[
            {"f":0,"t":1.0,"l":1,"r":2,"v":0},
            {"f":-1,"t":0,"l":-1,"r":-1,"v":1.0},
            {"f":-1,"t":0,"l":-1,"r":-1,"v":-1.0}
          ]}
        ]}
    """.trimIndent()

    // ---- скорер ----

    @Test
    fun scorer_packLoadsAndScores() {
        assertTrue(PositionAdvisorScorer.loadModel(tinyPack))
        assertEquals("t1", PositionAdvisorScorer.modelTag)
        assertEquals(1, PositionAdvisorScorer.treeCount)
        val feats = DoubleArray(PositionAdvisorScorer.FEATURES.size)
        // семантика узла: признак ≤ порога → ВЛЕВО (v=+1.0)
        feats[0] = 0.5
        val pHigh = PositionAdvisorScorer.score(feats)!!
        feats[0] = 2.0 // up > порога → ВПРАВО (v=−1.0)
        val pLow = PositionAdvisorScorer.score(feats)!!
        assertTrue(pHigh in 0.72..0.74)
        assertTrue(pLow in 0.26..0.28)
        PositionAdvisorScorer.loadModel("")
        assertNull(PositionAdvisorScorer.score(feats))
    }

    @Test
    fun scorer_versionMismatchRejected() {
        assertFalse(PositionAdvisorScorer.loadModel(
            tinyPack.replace("\"features_v\":1", "\"features_v\":99")))
        assertFalse(PositionAdvisorScorer.modelLoaded)
        assertFalse(PositionAdvisorScorer.loadModel(
            tinyPack.replace("\"dict_v\":1", "\"dict_v\":99")))
        assertFalse(PositionAdvisorScorer.modelLoaded)
        assertFalse(PositionAdvisorScorer.loadModel("{битый json"))
        assertNull(PositionAdvisorScorer.score(
            DoubleArray(PositionAdvisorScorer.FEATURES.size)))
    }

    @Test
    fun scorer_featuresCount_matchesFlagsDict() {
        // 15 базовых + словарь кодов — индексы пакета всегда сходятся
        assertEquals(15 + AnalyticsSense.FLAG_DICT.size,
            PositionAdvisorScorer.FEATURES.size)
    }

    // ---- мост AnalyticsSense ----

    private fun finding(id: String, sev: OrderEffectAnalyzer.Severity, code: String) =
        OrderEffectAnalyzer.Finding(id, "BTCUSDT", sev, code, "текст", 0L)

    @Test
    fun sense_flagsSortedSevThenDict_andVecCounts() {
        AnalyticsSense.wire(
            liveFindings = {
                listOf(
                    finding("o1", OrderEffectAnalyzer.Severity.WARN, "FAST_LOSS"),
                    finding("o1", OrderEffectAnalyzer.Severity.FAIL, "MISSED_TP1"),
                    finding("o2", OrderEffectAnalyzer.Severity.WARN, "GAVE_BACK"))
            },
            contourContext = { AnalyticsSense.ContourContext(3, 5, 60.0) },
            verdicts = { mapOf("B1" to "стратегия блока эффективна") },
        )
        val t0 = 1_000_000L
        // FAIL раньше WARN, внутри — порядок словаря
        assertEquals(listOf("MISSED_TP1", "FAST_LOSS"),
            AnalyticsSense.orderFlags("o1", t0))
        val v = AnalyticsSense.flagsVec("o1", t0)
        assertEquals(1.0, v[AnalyticsSense.FLAG_DICT.indexOf("MISSED_TP1")], 1e-9)
        assertEquals(1.0, v[AnalyticsSense.FLAG_DICT.indexOf("FAST_LOSS")], 1e-9)
        assertEquals(0.0, v[AnalyticsSense.FLAG_DICT.indexOf("LIQUIDATED")], 1e-9)
        assertEquals(3, AnalyticsSense.flagSeverityMax("o1", t0))
        assertEquals(2, AnalyticsSense.flagSeverityMax("o2", t0))
        assertEquals(0, AnalyticsSense.flagSeverityMax("oX", t0))
        assertEquals(1, AnalyticsSense.healthFails(t0))
        assertEquals(2, AnalyticsSense.healthWarns(t0))
        val cc = AnalyticsSense.contourContext(t0)
        assertEquals(3, cc.activeOrders)
        assertEquals(5, cc.closedLastHour)
        assertEquals(60.0, cc.winRateLastHour, 1e-9)
        assertEquals("стратегия блока эффективна",
            AnalyticsSense.blockVerdicts(t0)["B1"])
    }

    @Test
    fun sense_ttlCache_providerCalledOncePerWindow() {
        var calls = 0
        AnalyticsSense.wire(
            liveFindings = { calls++; emptyList() },
            contourContext = { AnalyticsSense.ContourContext(0, 0, 0.0) },
            verdicts = { emptyMap() },
        )
        val t0 = 1_000_000L
        AnalyticsSense.orderFlags("o1", t0)
        AnalyticsSense.orderFlags("o2", t0 + 1_000)
        assertEquals(1, calls) // внутри TTL — один опрос
        AnalyticsSense.orderFlags("o1", t0 + 61_000)
        assertEquals(2, calls) // TTL истёк — освежили
    }

    // ---- признаки советника (этап B: коды находок в векторе) ----

    @Test
    fun features_builtFromSnapAndFindingCodes() {
        val v = snap(up = -1.0, mfe = 0.5, mae = -1.5,
            extras = mapOf("blk" to "B2", "md" to "PAPER",
                "fr" to "0.01", "of" to "MISSED_TP1|FAST_LOSS"))
        val f = PositionAdvisor.featuresOf(v)
        assertEquals(PositionAdvisorScorer.FEATURES.size, f.size)
        assertEquals(-1.0, f[0], 1e-9)      // up
        assertEquals(0.5, f[1], 1e-9)       // mfe
        assertEquals(-1.5, f[2], 1e-9)      // mae
        assertEquals(1.5, f[3], 1e-9)       // giveback
        assertEquals(kotlin.math.ln(11.0), f[4], 1e-9) // age_log
        assertEquals(0.05, f[7], 1e-9)      // tvol
        assertEquals(12.0, f[8], 1e-9)      // mu
        assertEquals(1.0, f[9], 1e-9)       // side L
        assertEquals(0.01, f[11], 1e-9)     // fr
        assertEquals(1.0, f[12], 1e-9)      // eng CONTOUR
        assertEquals(1.0, f[13], 1e-9)      // paper
        assertEquals(2.0, f[14], 1e-9)      // blk B2
        assertEquals(1.0, f[15 + AnalyticsSense.FLAG_DICT.indexOf("MISSED_TP1")], 1e-9)
        assertEquals(1.0, f[15 + AnalyticsSense.FLAG_DICT.indexOf("FAST_LOSS")], 1e-9)
        // шорт и неизвестный блок
        val fs = PositionAdvisor.featuresOf(snap(side = "S", up = 1.0, mfe = 1.0,
            mae = 0.0, extras = emptyMap()))
        assertEquals(-1.0, fs[9], 1e-9)
        assertEquals(0.0, fs[14], 1e-9)
        assertEquals(0.0, fs[15], 1e-9) // кодов нет — нули
    }

    // ---- политика: эвристика ----

    @Test
    fun decide_heuristic_closeTightenTpHold() {
        // CLOSE: тонет, стоп далеко
        val dClose = PositionAdvisor.decide(
            snap(up = -1.8, mfe = 0.2, mae = -2.5, dsl = 1.5), null)
        assertEquals(PositionAdvisor.Action.CLOSE_EARLY, dClose!!.action)
        // TIGHTEN: пик был, отдали много
        val dTight = PositionAdvisor.decide(
            snap(up = 0.5, mfe = 1.5, mae = 0.0), null)
        assertEquals(PositionAdvisor.Action.TIGHTEN_SL, dTight!!.action)
        // TAKE_PROFIT: прибыль у пика, цель далеко
        val dTp = PositionAdvisor.decide(
            snap(up = 2.5, mfe = 2.7, mae = 0.0, dtp = 2.0), null)
        assertEquals(PositionAdvisor.Action.TAKE_PROFIT, dTp!!.action)
        // HOLD: спокойная позиция
        assertNull(PositionAdvisor.decide(
            snap(up = 0.4, mfe = 0.6, mae = -0.3), null))
        // приоритет: CLOSE выше TIGHTEN при совпадении условий
        val both = PositionAdvisor.decide(
            snap(up = -1.8, mfe = 1.5, mae = -2.5, dsl = 1.5), null)
        assertEquals(PositionAdvisor.Action.CLOSE_EARLY, both!!.action)
    }

    // ---- политика: модель ----

    @Test
    fun decide_modelThresholds() {
        val lowP = PositionAdvisor.decide(
            snap(up = 0.1, mfe = 0.3, mae = -0.2), 0.20)
        assertEquals(PositionAdvisor.Action.CLOSE_EARLY, lowP!!.action)
        assertTrue(lowP.conf > 0.3)
        val midP = PositionAdvisor.decide(
            snap(up = 0.5, mfe = 1.5, mae = 0.0), 0.45) // giveback 1.0
        assertEquals(PositionAdvisor.Action.TIGHTEN_SL, midP!!.action)
        val highP = PositionAdvisor.decide(
            snap(up = -1.8, mfe = 0.2, mae = -2.5, dsl = 1.5), 0.80)
        assertNull(highP) // модель верит — эвристика НЕ подмешивается
    }

    // ---- призраки: жизненный цикл ----

    @Test
    fun ghost_marksAndScorecard() {
        val t0 = 1_000_000L
        // открытие: позиция тонет → CLOSE_EARLY, призрак создан
        PositionAdvisor.onSnap(snap(event = "open", up = -1.8, mfe = 0.2,
            mae = -2.5, dsl = 1.5, nowMs = t0))
        assertEquals(1, PositionAdvisor.scorecard().proposalsTotal)
        assertEquals(1, PositionAdvisor.scorecard().ghostOpen)
        // +16 мин: стало ещё хуже → m15, дельта отрицательная → советник прав
        PositionAdvisor.onSnap(snap(up = -3.0, mfe = 0.2, mae = -3.2, dsl = 1.5,
            nowMs = t0 + 16 * 60_000L))
        var sc = PositionAdvisor.scorecard()
        assertEquals(1, sc.resolved)
        assertEquals(1, sc.right)
        assertEquals(-1.2, sc.avgDelta, 1e-9)
        assertEquals(1, sc.ghostOpen) // m60 ещё ждёт
        // +61 мин: чуть откатило, но всё равно хуже выхода → m60, призрак
        // завершён; позиция всё ещё тонет, кулдаун истёк → советник честно
        // повторяет предложение (новый призрак)
        PositionAdvisor.onSnap(snap(up = -2.5, mfe = 0.2, mae = -3.2, dsl = 1.5,
            nowMs = t0 + 61 * 60_000L))
        sc = PositionAdvisor.scorecard()
        assertEquals(2, sc.resolved)
        assertEquals(2, sc.right)
        assertEquals(2, sc.proposalsTotal) // повторное предложение после кулдауна
        assertEquals(1, sc.ghostOpen) // это уже НОВЫЙ призрак, первый снят
        assertEquals(100.0, sc.accuracy, 1e-9)
    }

    @Test
    fun ghost_closeResolves_andCooldownDeduplicates() {
        val t0 = 2_000_000L
        PositionAdvisor.onSnap(snap(event = "open", up = -1.8, mfe = 0.2,
            mae = -2.5, dsl = 1.5, nowMs = t0))
        // повторный тик через минуту: условия те же, но кулдаун/один призрак
        PositionAdvisor.onSnap(snap(up = -1.9, mfe = 0.2, mae = -2.6, dsl = 1.5,
            nowMs = t0 + 60_000L))
        assertEquals(1, PositionAdvisor.scorecard().proposalsTotal)
        assertEquals(1, PositionAdvisor.scorecard().ghostOpen)
        // закрытие позиции: призрак разрешается событием close
        PositionAdvisor.onSnap(snap(event = "close", up = -2.2, mfe = 0.2,
            mae = -2.6, dsl = 1.5, nowMs = t0 + 5 * 60_000L))
        val sc = PositionAdvisor.scorecard()
        assertEquals(1, sc.resolved)
        assertEquals(1, sc.right) // −2.2 − (−1.8) = −0.4 → прав
        assertEquals(0, sc.ghostOpen)
    }

    @Test
    fun ghost_shortSide_deltaSignHonest() {
        val t0 = 3_000_000L
        // шорт: up считается со знаком; ухудшение для шорта = рост цены
        PositionAdvisor.onSnap(snap(side = "S", event = "open", up = -1.8,
            mfe = 0.2, mae = -2.5, dsl = 1.5, nowMs = t0))
        // через 16 мин up стал −2.8 (цена выросла, шорту хуже) → дельта −1.0
        PositionAdvisor.onSnap(snap(side = "S", up = -2.8, mfe = 0.2,
            mae = -3.0, dsl = 1.5, nowMs = t0 + 16 * 60_000L))
        val sc = PositionAdvisor.scorecard()
        assertEquals(1, sc.right)
        assertEquals(-1.0, sc.avgDelta, 1e-9)
        // а если бы шорту стало ЛУЧШЕ (up вырос до −0.5) → советник ошибся
        PositionAdvisor.resetForTests()
        PositionAdvisor.onSnap(snap(side = "S", event = "open", up = -1.8,
            mfe = 0.2, mae = -2.5, dsl = 1.5, nowMs = t0))
        PositionAdvisor.onSnap(snap(side = "S", up = -0.5, mfe = 0.2,
            mae = -2.5, dsl = 1.5, nowMs = t0 + 16 * 60_000L))
        val sc2 = PositionAdvisor.scorecard()
        assertEquals(1, sc2.wrong) // +1.3 п.п. после «выхода» — удержание лучше
        assertEquals(0, sc2.right)
    }

    @Test
    fun recentProposals_visibleForPanel() {
        val t0 = 4_000_000L
        assertTrue(PositionAdvisor.recentProposals().isEmpty())
        PositionAdvisor.onSnap(snap(event = "open", up = -1.8, mfe = 0.2,
            mae = -2.5, dsl = 1.5, nowMs = t0))
        val r = PositionAdvisor.recentProposals()
        assertEquals(1, r.size)
        assertEquals(PositionAdvisor.Action.CLOSE_EARLY, r[0].action)
        assertEquals("BTCUSDT", r[0].symbol)
        assertTrue(r[0].reason.contains("резать раньше стопа"))
        assertNull(r[0].pHold) // эвристика
    }

    // ---- интеграция: ядро R291 отдаёт готовые снимки слушателю ----

    @Test
    fun trackerCore_emitsSnapView_openTickClose() {
        val lines = mutableListOf<String>()
        val core = TrajectoryTracker.Core(sink = { lines += it })
        val views = mutableListOf<TrajectoryTracker.SnapView>()
        core.snapListener = { views += it }
        val t0 = 5_000_000L
        fun sample(px: Double) = TrajectoryTracker.PosSample(
            engine = "CONTOUR", pid = "p1", symbol = "BTCUSDT", side = "L",
            qty = 0.5, entry = 100.0, price = px, leverage = 5.0,
            sl = 95.0, tp = 110.0, openTimeMs = t0)
        core.sweep(listOf(sample(101.0)), t0, setOf("CONTOUR"))
        assertEquals(1, views.size)
        assertEquals("open", views[0].event)
        assertEquals(1.0, views[0].upPct, 1e-9)
        assertEquals(1.0, views[0].mfePct, 1e-9)
        // тик через 61 с
        core.sweep(listOf(sample(102.0)), t0 + 61_000L, setOf("CONTOUR"))
        assertEquals(2, views.size)
        assertEquals("tick", views[1].event)
        assertEquals(2.0, views[1].upPct, 1e-9)
        // позиция исчезла при ответившем движке → close
        core.sweep(emptyList(), t0 + 122_000L, setOf("CONTOUR"))
        assertEquals(3, views.size)
        assertEquals("close", views[2].event)
        assertEquals(2.0, views[2].upPct, 1e-9) // последняя известная цена
    }

    // ---- формат журнала ----

    @Test
    fun advisorLog_linesRoundTrip() {
        val p = com.cryptobot.app.engine.AdvisorLog.proposalLine(
            id = "a1", ts = 123L, eng = "CONTOUR", pid = "p1", sym = "BTCUSDT",
            side = "L", action = "C", conf = 0.6, pHold = null, px = 99.123456789,
            reason = "резать раньше стопа")
        val o = JSONObject(p)
        assertEquals("p", o.getString("t"))
        assertEquals("C", o.getString("a"))
        assertTrue(o.isNull("p"))
        assertEquals(99.12345679, o.getDouble("px"), 1e-6)
        val p2 = com.cryptobot.app.engine.AdvisorLog.proposalLine(
            id = "a2", ts = 124L, eng = "IHG", pid = "b|L", sym = "ETHUSDT",
            side = "S", action = "T", conf = 0.5, pHold = 0.42, px = 3000.0,
            reason = "подтянуть стоп")
        val o2 = JSONObject(p2)
        assertEquals(0.42, o2.getDouble("p"), 1e-9)
        val g = com.cryptobot.app.engine.AdvisorLog.outcomeLine(
            "a1", "m15", 98.0, -1.2345, 125L)
        val og = JSONObject(g)
        assertEquals("g", og.getString("t"))
        assertEquals("m15", og.getString("by"))
        assertEquals(-1.2345, og.getDouble("d"), 1e-9)
    }
}
