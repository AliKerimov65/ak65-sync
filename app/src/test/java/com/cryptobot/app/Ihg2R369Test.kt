package com.cryptobot.app

import com.cryptobot.app.data.Candle
import com.cryptobot.app.engine.IhgConfig
import com.cryptobot.app.engine.Ihg2Engine
import com.cryptobot.app.engine.Ihg2EntryCore
import com.cryptobot.app.engine.Ihg2Regime
import com.cryptobot.app.engine.Ihg2State
import com.cryptobot.app.engine.IhgLegSide
import com.cryptobot.app.engine.ihgConfigFromJson
import com.cryptobot.app.engine.ihgConfigToJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** R369 (vc369): пакет Ali по журналу 08.12 —
 *  П1 ручной SIM-эквити с приоритетом над зеркалом портфеля Bybit;
 *  П3а полноценный двусторонний грид в узком боковике (окно 1,5 → 1,2 ATR);
 *  П3б ближний уровень сетки подтянут к цене (max +0,30 ATR, PostOnly-зазор ≥ 0,05 ATR). */
class Ihg2R369Test {
    private val t0 = 1_791_600_000_000L

    // ── П1: ручной SIM-эквити ──

    @Test
    fun `конфиг R369 переживает JSON и legacy без ключа читается как зеркало`() {
        val cfg = IhgConfig(id = "t", symbol = "TESTUSDT", simEquityOverrideUsdt = 10_000.0)
        val back = ihgConfigFromJson(ihgConfigToJson(cfg))
        assertEquals(10_000.0, back.simEquityOverrideUsdt, 1e-9)
        val legacy = org.json.JSONObject().apply { put("id", "t"); put("symbol", "TESTUSDT") }
        assertEquals(0.0, ihgConfigFromJson(legacy).simEquityOverrideUsdt, 1e-9)
    }

    @Test
    fun `ручной SIM-эквити важнее зеркала в paper и не действует в LIVE`() {
        val paper = Ihg2State(id = "t", liveMode = false, mirrorEquity = 100.0,
            equity0 = 1000.0, simEquityOverrideUsdt = 10_000.0)
        assertEquals(10_000.0, paper.equityBase(), 1e-9)
        val mirrorBack = paper.copy(simEquityOverrideUsdt = 0.0)
        assertEquals(100.0, mirrorBack.equityBase(), 1e-9)
        val live = paper.copy(liveMode = true)
        assertEquals(100.0, live.equityBase(), 1e-9)   // LIVE всегда UTA, override игнор
    }

    @Test
    fun `ядро штампует override в состояние и считает базу от него при живом зеркале`() {
        val eng = Ihg2Engine(IhgConfig(id = "t", symbol = "TESTUSDT",
            paperEquityUsdt = 1000.0, simEquityOverrideUsdt = 10_000.0))
        eng.setMirror(100.0, 90.0)   // зеркало Bybit живо — и всё равно база ручная
        eng.onPrice(100.0, t0)       // триггер emit
        val st = eng.state.value
        assertEquals(10_000.0, st.simEquityOverrideUsdt, 1e-9)
        assertEquals(10_000.0, st.equityBase(), 1e-9)
        // снятие override на горячую возвращает зеркало
        eng.config = eng.config.copy(simEquityOverrideUsdt = 0.0)
        eng.onPrice(100.0, t0 + 1000)
        assertEquals(100.0, eng.state.value.equityBase(), 1e-9)
    }

    // ── П3б: ближний уровень сетки подтянут к цене ──

    private fun market(side: IhgLegSide = IhgLegSide.LONG) =
        ihg2RangeState(t0, side).copy(
            id = "r369", equity0 = 10_000.0, adx = 30.0,
            regime = Ihg2Regime.UNCERTAIN.name,
            revLUntilMs = 0L, revSUntilMs = 0L, revLLevel = 0.0, revSLevel = 0.0,
        )

    private fun cfg() = IhgConfig(id = "r369", symbol = "TESTUSDT", paperEquityUsdt = 10_000.0)

    @Test
    fun `П3б ЛОНГ первый уровень сетки ближе к цене чем краевой якорь`() {
        val st = market()
        val atr = Ihg2EntryCore.atr(st.fastCandles)!!
        val single = Ihg2EntryCore.evaluateHedgeDecision(st, cfg(),
            IhgLegSide.LONG, Ihg2Regime.UNCERTAIN, null, 0, t0).decision!!
        val grid = Ihg2EntryCore.evaluateHedgeGridDecisions(st, cfg(),
            IhgLegSide.LONG, Ihg2Regime.UNCERTAIN, null, 0, t0).mapNotNull { it.decision }
        assertTrue(grid.isNotEmpty())
        val l1 = grid.first().limitPrice
        // край окна далеко → подтяжка ровно на +0,30 ATR от краевого якоря
        assertEquals(single.limitPrice + atr * 0.30, l1, 1e-9)
        assertTrue(l1 < st.lastPrice)                       // PostOnly сохранён
        assertTrue(l1 <= st.lastPrice - atr * 0.05 + 1e-9)  // зазор ≥ 0,05 ATR
    }

    @Test
    fun `П3б ШОРТ первый уровень сетки симметричен`() {
        val st = market(IhgLegSide.SHORT)
        val atr = Ihg2EntryCore.atr(st.fastCandles)!!
        val single = Ihg2EntryCore.evaluateHedgeDecision(st, cfg(),
            IhgLegSide.SHORT, Ihg2Regime.UNCERTAIN, null, 0, t0).decision!!
        val grid = Ihg2EntryCore.evaluateHedgeGridDecisions(st, cfg(),
            IhgLegSide.SHORT, Ihg2Regime.UNCERTAIN, null, 0, t0).mapNotNull { it.decision }
        assertTrue(grid.isNotEmpty())
        val l1 = grid.first().limitPrice
        assertEquals(single.limitPrice - atr * 0.30, l1, 1e-9)
        assertTrue(l1 > st.lastPrice)
        assertTrue(l1 >= st.lastPrice + atr * 0.05 - 1e-9)
    }

    @Test
    fun `П3б подтяжка никогда не нарушает PostOnly у самой цены`() {
        val st = market()
        val atr = Ihg2EntryCore.atr(st.fastCandles)!!
        val single = Ihg2EntryCore.evaluateHedgeDecision(st, cfg(),
            IhgLegSide.LONG, Ihg2Regime.UNCERTAIN, null, 0, t0).decision!!
        // цена почти у края: край+0,3 ATR вылез бы ЗА цену → кламп на price − 0,05 ATR
        val near = st.copy(lastPrice = single.limitPrice + atr * 0.20)
        val grid = Ihg2EntryCore.evaluateHedgeGridDecisions(near, cfg(),
            IhgLegSide.LONG, Ihg2Regime.UNCERTAIN, null, 0, t0).mapNotNull { it.decision }
        assertTrue(grid.isNotEmpty())
        val l1 = grid.first().limitPrice
        assertEquals(near.lastPrice - atr * 0.05, l1, 1e-9)
        assertTrue(l1 < near.lastPrice)
    }

    // ── П3а: узкое окно 1,2–1,5 ATR теперь вооружает кампанию ──

    private fun narrowState(nowMs: Long): Ihg2State {
        // ATR ≈ 0,993 (14 баров), окно 24 баров = 1,4 → width/ATR ≈ 1,41:
        // старый порог 1,5 отклонял кампанию, новый 1,2 — вооружает.
        val fast = (0 until 36).map { i ->
            val ts = nowMs - (35 - i) * 60_000L
            if (i == 20) Candle(ts, 100.0, 100.9, 100.0, 100.0, 100.0)
            else Candle(ts, 100.0, 100.5, 99.5, 100.0, 100.0)
        }
        return Ihg2State(id = "r369w", equity0 = 10_000.0, adx = 30.0, atrPct = 1.0,
            lastPrice = 100.0, fastCandles = fast, htfCandles = fast.take(30),
            regime = Ihg2Regime.UNCERTAIN.name)
    }

    @Test
    fun `П3а окно уже 1,5 ATR но шире 1,2 ATR вооружает двустороннюю сетку`() {
        val st = narrowState(t0)
        val atr = Ihg2EntryCore.atr(st.fastCandles)!!
        val window = st.fastCandles.takeLast(24)
        val width = window.maxOf { it.high } - window.minOf { it.low }
        assertTrue(width < atr * 1.5)   // фикстура действительно в запретной зоне старого порога
        assertTrue(width >= atr * 1.2)
        val gridL = Ihg2EntryCore.evaluateHedgeGridDecisions(st, cfg(),
            IhgLegSide.LONG, Ihg2Regime.UNCERTAIN, null, 0, t0).mapNotNull { it.decision }
        val gridS = Ihg2EntryCore.evaluateHedgeGridDecisions(st, cfg(),
            IhgLegSide.SHORT, Ihg2Regime.UNCERTAIN, null, 0, t0).mapNotNull { it.decision }
        assertTrue("ЛОНГ-сетка вооружена в узком окне", gridL.isNotEmpty())
        assertTrue("ШОРТ-сетка вооружена в узком окне", gridS.isNotEmpty())
        assertNotNull(gridL.first())
    }
}
