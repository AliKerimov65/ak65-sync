package com.cryptobot.app

import com.cryptobot.app.engine.Ihg2Brain
import com.cryptobot.app.engine.Ihg2BrainBucket
import com.cryptobot.app.engine.IhgConfig
import com.cryptobot.app.engine.Ihg2CycleRecord
import com.cryptobot.app.engine.Ihg2Engine
import com.cryptobot.app.engine.Ihg2EntryCore
import com.cryptobot.app.engine.Ihg2Regime
import com.cryptobot.app.engine.IhgLegSide
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** R363 (vc363, волна A чистой архитектуры):
 *  1) РАДАР-СОВЕТНИК: вето радара снято (hit rate 28–32% не оправдывал гейт),
 *     вход против подтверждённого радара одобряется с тегом RADAR-ADVISORY —
 *     исходы по тегу измеряются отдельно, возврат гейта только после
 *     доказанного edge (n≥30);
 *  2) АТРИБУЦИЯ: каждое решение несёт автора ("policy" — ядро, "tcn" —
 *     переработка нейроцентра), автор доезжает до записи цикла и агрегируется
 *     в authorStats — двухмозговая архитектура становится измеримой;
 *  3) РАЗДЕЛЕНИЕ ВЁДЕР: exploration-циклы (SIM-холодный старт, edge не доказан)
 *     учатся в отдельных вёдрах и не размывают Wilson-статистику эксплуатации;
 *     флаг переживает экспорт/импорт опыта. */
class Ihg2WaveR363Test {

    private val t0 = 1_791_600_000_000L
    private val cfg = IhgConfig(id = "r363", symbol = "TESTUSDT", paperEquityUsdt = 10_000.0)
    private val state = ihg2RangeState(t0).copy(
        id = "r363",
        adx = 30.0,
        regime = Ihg2Regime.UNCERTAIN.name,
        revLUntilMs = 0L, revSUntilMs = 0L, revLLevel = 0.0, revSLevel = 0.0,
    )
    private val learned = Ihg2BrainBucket(n = 100, win = 1.0)

    // ---------- 1. радар → советник ----------

    @Test
    fun `вход против подтверждённого радара одобряется с тегом RADAR-ADVISORY`() {
        // radarPrecursor = -1: радар подтвердил шорт-манипуляцию, вход — ЛОНГ.
        val ev = Ihg2EntryCore.evaluateHedgeDecision(
            state, cfg, IhgLegSide.LONG, Ihg2Regime.UNCERTAIN, learned, -1, t0)
        val d = ev.decision
        assertNotNull("вето радара снято: решение обязано дойти до плана", d)
        assertTrue(d!!.why.contains("RADAR-ADVISORY"))
        assertFalse(ev.stage == "RADAR")
    }

    @Test
    fun `радар по направлению входа или отсутствующий тега не даёт`() {
        val aligned = Ihg2EntryCore.evaluateHedgeDecision(
            state, cfg, IhgLegSide.LONG, Ihg2Regime.UNCERTAIN, learned, +1, t0)
        assertNotNull(aligned.decision)
        assertFalse(aligned.decision!!.why.contains("RADAR-ADVISORY"))

        val none = Ihg2EntryCore.evaluateHedgeDecision(
            state, cfg, IhgLegSide.LONG, Ihg2Regime.UNCERTAIN, learned, 0, t0)
        assertNotNull(none.decision)
        assertFalse(none.decision!!.why.contains("RADAR-ADVISORY"))

        // Зеркальная сторона: шорт против лонг-радара тегируется.
        val shortState = ihg2RangeState(t0, IhgLegSide.SHORT).copy(
            id = "r363", adx = 30.0, regime = Ihg2Regime.UNCERTAIN.name,
            revLUntilMs = 0L, revSUntilMs = 0L, revLLevel = 0.0, revSLevel = 0.0)
        val against = Ihg2EntryCore.evaluateHedgeDecision(
            shortState, cfg, IhgLegSide.SHORT, Ihg2Regime.UNCERTAIN, learned, +1, t0)
        assertNotNull(against.decision)
        assertTrue(against.decision!!.why.contains("RADAR-ADVISORY"))
    }

    // ---------- 2. атрибуция ----------

    @Test
    fun `автор решения ядра по умолчанию policy`() {
        val ev = Ihg2EntryCore.evaluateHedgeDecision(
            state, cfg, IhgLegSide.LONG, Ihg2Regime.UNCERTAIN, learned, 0, t0)
        assertEquals("policy", ev.decision!!.author)
    }

    @Test
    fun `authorStats агрегирует исходы по авторам а exploration доезжает до цикла`() {
        val e = Ihg2Engine(IhgConfig(id = "r363e", symbol = "TESTUSDT",
            leverage = 5, paperEquityUsdt = 1000.0)) { }

        // Цикл 1: решение ядра (автор по умолчанию).
        ihg2Approve(e, listOf(ihg2TestDecision(IhgLegSide.LONG, t0, 99.5,
            regime = Ihg2Regime.RANGE)), t0)
        e.activate()
        e.onPrice(100.0, t0)
        e.onPrice(99.4, t0 + 1_000)     // fill лимита 99.5
        e.onPrice(103.5, t0 + 2_000)    // тейк = limit + 4 → цикл закрыт в плюс
        assertEquals(1, e.state.value.cyclesClosedL)

        // Цикл 2: решение нейроцентра, exploration. Тик-путь зеркалит цикл 1:
        // сначала лимит ставится отдыхающим (цена выше лимита), потом фил.
        val t1 = t0 + 3_000
        ihg2Approve(e, listOf(ihg2TestDecision(IhgLegSide.LONG, t1, 99.5,
            regime = Ihg2Regime.RANGE).copy(author = "tcn", exploration = true)), t1)
        e.onPrice(100.0, t1)            // лимит 99.5 отдыхает — ордер выставлен
        e.onPrice(99.4, t1 + 1_000)     // fill лимита
        e.onPrice(103.5, t1 + 2_000)    // тейк — цикл закрыт в плюс
        assertEquals(2, e.state.value.cyclesClosedL)

        val stats = e.authorStats()
        val policy = stats["policy"]
        val tcn = stats["tcn"]
        assertNotNull("цикл ядра атрибутирован policy", policy)
        assertNotNull("цикл нейроцентра атрибутирован tcn", tcn)
        assertEquals(1, policy!!.first)   // победы
        assertEquals(0, policy.second)    // поражения
        assertTrue(policy.third > 0.0)    // нетто
        assertEquals(1, tcn!!.first)
        assertTrue(tcn.third > 0.0)

        val cycles = e.state.value.cycles
        val tcnCycle = cycles.firstOrNull { it.author == "tcn" }
        assertNotNull("автор доехал до записи цикла", tcnCycle)
        assertTrue("exploration доехал до записи цикла", tcnCycle!!.entryExploration)
        assertFalse(cycles.first { it.author == "policy" }.entryExploration)
    }

    // ---------- 3. разделение вёдер ----------

    private fun hedgeCycle(id: Long, exploration: Boolean, net: Double) =
        Ihg2CycleRecord(side = IhgLegSide.LONG, cycleId = id,
            openMs = t0, closeMs = t0 + 60_000, legs = 1,
            gross = net, fees = 0.0, funding = 0.0, net = net,
            maxFloatMinus = 0.0, strategy = "HEDGE",
            entryExploration = exploration)

    private fun hedgeBuckets(json: String): List<JSONObject> {
        val arr = JSONObject(json).getJSONArray("b")
        return (0 until arr.length()).map { arr.getJSONObject(it) }
            .filter { it.optString("strategy") == "HEDGE" }
    }

    @Test
    fun `exploration цикл учится в отдельном ведре и флаг переживает рестарт`() {
        val st = ihg2RangeState(t0).copy(id = "r363b", atrPct = 0.3, trendDir = 0)
        val brain = Ihg2Brain(cfg)
        brain.learn(st.copy(cycles = listOf(
            hedgeCycle(1, exploration = true, net = -5.0),
            hedgeCycle(2, exploration = false, net = 3.0))))
        assertEquals(2, brain.learnedCycles)

        // Один контекст, одна стратегия — но ДВА ведра: exploration отделён.
        val buckets = hedgeBuckets(brain.exportJson())
        assertEquals(2, buckets.size)
        assertEquals(1, buckets.count { it.optBoolean("expl", false) })
        assertEquals(1, buckets.count { !it.optBoolean("expl", false) })

        // Рестарт: экспорт → импорт в чистый мозг — разделение не теряется.
        val restored = Ihg2Brain(cfg)
        restored.importJson(brain.exportJson())
        val after = hedgeBuckets(restored.exportJson())
        assertEquals(2, after.size)
        assertEquals(1, after.count { it.optBoolean("expl", false) })
        assertEquals(1, after.count { !it.optBoolean("expl", false) })
    }

    @Test
    fun `exploration-опыт невидим для эксплуатационной статистики`() {
        val st = ihg2RangeState(t0).copy(id = "r363c", atrPct = 0.3, trendDir = 0)
        val brain = Ihg2Brain(cfg)
        // Только exploration-история: эксплуатационного ведра (expl=false)
        // для этого контекста существовать не должно — bucketOf мимо,
        // решение останется на холодном prior безубытка.
        brain.learn(st.copy(cycles = listOf(
            hedgeCycle(1, exploration = true, net = 10.0),
            hedgeCycle(2, exploration = true, net = 10.0))))
        assertEquals(2, brain.learnedCycles)
        val buckets = hedgeBuckets(brain.exportJson())
        assertTrue(buckets.isNotEmpty())
        assertTrue("exploration не создаёт эксплуатационное ведро",
            buckets.none { !it.optBoolean("expl", false) })
    }
}
