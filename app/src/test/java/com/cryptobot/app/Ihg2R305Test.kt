package com.cryptobot.app

import com.cryptobot.app.data.Candle
import com.cryptobot.app.engine.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** R305 + R340: жизненный цикл ядра и риск-рельсы неизменны; режим и входы
 * теперь приходят только командами мозга, а не из механического ADX-контура. */
class Ihg2R305Test {

    private val t0 = 1_791_500_000_000L

    private fun engine(
        events: MutableList<String> = mutableListOf(),
        cfg: IhgConfig = IhgConfig(id = "r3", symbol = "TESTUSDT",
            leverage = 5, paperEquityUsdt = 1000.0),
    ): Ihg2Engine = Ihg2Engine(cfg) { events.add(it) }

    private fun approveBoth(e: Ihg2Engine, nowMs: Long = t0) = ihg2Approve(e, listOf(
        ihg2TestDecision(IhgLegSide.LONG, nowMs, 99.5, regime = Ihg2Regime.RANGE),
        ihg2TestDecision(IhgLegSide.SHORT, nowMs, 100.5, regime = Ihg2Regime.RANGE)), nowMs)

    @Test
    fun `ядро рождается остановленным и не торгует до activate даже с решением мозга`() {
        val e = engine()
        approveBoth(e)
        e.onPrice(100.0, t0)
        assertFalse(e.state.value.running)
        assertTrue(e.state.value.legs.isEmpty())
        assertTrue(e.activate())
        e.onPrice(100.0, t0 + 1_000)
        assertTrue(e.state.value.legs.any { it.side == IhgLegSide.LONG })
        assertTrue(e.state.value.legs.any { it.side == IhgLegSide.SHORT })
    }

    @Test
    fun `stop финален - activate не воскресает`() {
        val e = engine()
        approveBoth(e)
        e.activate()
        e.onPrice(100.0, t0)
        assertTrue(e.state.value.legs.isNotEmpty())
        e.stop()
        assertFalse(e.state.value.running)
        assertFalse(e.activate())
        assertFalse(e.state.value.running)
    }

    @Test
    fun `restoreState не поднимает running но legacy TP продолжает работать после activate`() {
        val a = engine()
        approveBoth(a)
        a.activate()
        a.onPrice(100.0, t0)
        a.onPrice(99.4, t0 + 1_000)
        assertEquals(1, a.state.value.cLegsL)
        val snap = ihg2StateFromJson(ihg2StateToJson(a.exportState(), t0 + 2_000))!!
        val b = engine()
        assertTrue(b.restoreState(snap))
        assertFalse(b.state.value.running)
        assertEquals(1, b.state.value.cLegsL)
        b.onPrice(93.0, t0 + 3_000)
        assertEquals(1, b.state.value.cLegsL)
        assertEquals(0, b.state.value.cyclesClosedL)
        b.activate()
        val target = b.state.value.tpL
        assertTrue("цель решения восстановлена", target > 0.0)
        b.onPrice(target, t0 + 4_000)
        assertEquals(1, b.state.value.cyclesClosedL)
    }

    @Test
    fun `контекст сам режим не меняет - власть только у SetRegime мозга`() {
        val e = engine()
        e.activate()
        e.updateContext(28.0, 1.0, 0.0, 0L, trendDir = -1, structConf = 3)
        e.onPrice(100.0, t0)
        assertEquals(Ihg2Regime.UNCERTAIN.name, e.state.value.regime)
        e.applyBrain(listOf(Ihg2Cmd.SetRegime(Ihg2Regime.TREND_DOWN, "мозг")), t0 + 1_000)
        assertEquals(Ihg2Regime.TREND_DOWN.name, e.state.value.regime)
        e.updateContext(26.5, 1.0, 0.0, 0L, trendDir = 1, structConf = 1)
        e.onPrice(100.0, t0 + 2_000)
        assertEquals("без новой команды разворота нет", Ihg2Regime.TREND_DOWN.name,
            e.state.value.regime)
        e.applyBrain(listOf(Ihg2Cmd.SetRegime(Ihg2Regime.RANGE, "мозг")), t0 + 3_000)
        assertEquals(Ihg2Regime.RANGE.name, e.state.value.regime)
    }

    @Test
    fun `разворот мозга отзывает старый план и разрешает только новую сторону`() {
        val e = engine()
        e.activate()
        ihg2Approve(e, listOf(ihg2TestDecision(IhgLegSide.SHORT, t0, 100.5,
            regime = Ihg2Regime.TREND_DOWN)), t0)
        e.onPrice(100.0, t0)
        assertEquals(Ihg2Regime.TREND_DOWN.name, e.state.value.regime)
        assertEquals(0, e.state.value.legs.count {
            it.side == IhgLegSide.LONG && it.status == Ihg2LegStatus.PLACED })
        assertTrue(e.state.value.legs.any {
            it.side == IhgLegSide.SHORT && it.status == Ihg2LegStatus.PLACED })
        ihg2Approve(e, listOf(ihg2TestDecision(IhgLegSide.LONG, t0 + 2_000, 99.5,
            regime = Ihg2Regime.TREND_UP)), t0 + 2_000)
        e.onPrice(100.0, t0 + 2_000)
        assertEquals(Ihg2Regime.TREND_UP.name, e.state.value.regime)
        assertEquals(0, e.state.value.legs.count {
            it.side == IhgLegSide.SHORT && it.status == Ihg2LegStatus.PLACED })
        assertTrue(e.state.value.legs.any {
            it.side == IhgLegSide.LONG && it.status == Ihg2LegStatus.PLACED })
    }

    @Test
    fun `предохранитель тренда останавливает новые входы но сохраняет корзину до TP`() {
        val events = mutableListOf<String>()
        val cfg = IhgConfig(id = "r5", symbol = "BRAKEUSDT", leverage = 10,
            paperEquityUsdt = 1000.0, autoLegSizing = false, legMarginUsdt = 100.0)
        val e = engine(events, cfg)
        e.activate()
        ihg2Approve(e, listOf(ihg2TestDecision(IhgLegSide.LONG, t0, 99.5,
            regime = Ihg2Regime.TREND_UP, riskQty = 100.0, invalidationPrice = 90.0)), t0)
        e.onPrice(100.0, t0)
        e.onPrice(99.4, t0 + 1_000)
        assertEquals(1, e.state.value.cLegsL)
        assertFalse(e.state.value.trendBrakeOn)
        e.onPrice(93.5, t0 + 2_000)
        assertTrue(e.state.value.trendBrakeOn)
        assertTrue(events.any { it.contains("🧯") })
        assertEquals(1, e.state.value.cLegsL)
        e.onPrice(94.0, t0 + 3_000)
        assertFalse(e.state.value.trendBrakeOn)
        assertTrue(events.any { it.contains("предохранитель тренда снят") })
        val target = e.state.value.tpL
        assertTrue("цель принадлежит решению мозга", target > 0.0)
        e.onPrice(target, t0 + 4_000)
        assertEquals(1, e.state.value.cyclesClosedL)
        assertTrue(e.state.value.realizedPnl > 0)
    }

    @Test
    fun `updateConfig применяет новый конфиг без потери опыта и решений`() {
        val brain = Ihg2Brain(IhgConfig(id = "b", symbol = "XUSDT",
            paperEquityUsdt = 1000.0))
        val bars = (0 until 40).map { i ->
            val p = 100.0 + i * 0.01
            Candle(t0 + i * 60_000L, p, p + 0.2, p - 0.2, p, 100.0)
        }
        // adx=20 ≤ доктринального ADX_FLAT_MAX, htfDir=0, structConf<2 → RANGE
        val st = Ihg2State(id = "b", equity0 = 1000.0, adx = 20.0, atrPct = 1.0,
            lastPrice = 100.0, regime = "TREND_UP", fastCandles = bars,
            htfCandles = bars.take(30))
        val r1 = brain.evaluate(st, 0, 0, t0).filterIsInstance<Ihg2Cmd.SetRegime>().single()
        assertEquals(Ihg2Regime.RANGE, r1.regime)
        brain.learn(st.copy(cycles = listOf(Ihg2CycleRecord(side = IhgLegSide.LONG,
            cycleId = 1L, openMs = t0, closeMs = t0 + 60_000, legs = 1,
            gross = 5.0, fees = 0.4, funding = 0.0, net = 4.6, maxFloatMinus = -1.0))))
        // Ребинд на свежую карточку: порог режима — доктрина, опыт не сбрасывается
        brain.updateConfig(IhgConfig(id = "b", symbol = "XUSDT",
            paperEquityUsdt = 1000.0, leverage = 3))
        val r2 = brain.evaluate(st, 0, 0, t0 + 120_000)
            .filterIsInstance<Ihg2Cmd.SetRegime>().single()
        assertEquals(Ihg2Regime.RANGE, r2.regime)
        assertTrue(brain.exportJson().contains("\"learned\":1"))
    }

    @Test
    fun `пульс нейросети несёт режим и предохранитель`() {
        val brain = Ihg2Brain(IhgConfig(id = "b", symbol = "XUSDT", paperEquityUsdt = 1000.0))
        val st = Ihg2State(id = "b", equity0 = 1000.0, adx = 30.0, trendDir = -1,
            lastPrice = 100.0, regime = "TREND_DOWN", trendBrakeOn = true,
            floatL = 1.0, floatS = -2.0)
        val p = brain.pulse(st)
        assertTrue(p.contains("ТРЕНД-ВНИЗ"))
        assertTrue(p.contains("ADX 30"))
        assertTrue(p.contains("🧯"))
        assertTrue(brain.pulse(st.copy(regime = "FLAT", trendBrakeOn = false)).contains("LEGACY-FLAT"))
    }

    @Test
    fun `снимок R305 - режим и предохранитель переживают round-trip а старый формат безопасен`() {
        val st = Ihg2State(id = "r3", regime = "TREND_DOWN", trendBrakeOn = true,
            realizedPnl = 12.5, lastPrice = 100.0)
        val json = ihg2StateToJson(st, nowMs = t0)
        val back = ihg2StateFromJson(json)!!
        assertEquals("TREND_DOWN", back.regime)
        assertTrue(back.trendBrakeOn)
        assertEquals(12.5, back.realizedPnl, 1e-9)
        val o = JSONObject(json); o.remove("reg"); o.remove("tbr")
        val old = ihg2StateFromJson(o.toString())!!
        assertEquals(Ihg2Regime.FLAT.name, old.regime)
        assertFalse(old.trendBrakeOn)
        assertFalse(old.running)
    }
}
