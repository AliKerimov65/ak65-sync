package com.cryptobot.app

import com.cryptobot.app.engine.*
import org.junit.Assert.*
import org.junit.Test

/** R312 → R340: команды мозга вместо механической решётки и автономных доз. */
class Ihg2R312Test {

    private val t0 = 1_791_600_000_000L

    private fun mkCfg(equity: Double = 1000.0) =
        IhgConfig(id = "r12", symbol = "TESTUSDT", leverage = 10,
            paperEquityUsdt = equity, autoLegSizing = false, legMarginUsdt = 10.0)

    private fun mk(equity: Double = 1000.0): Pair<Ihg2Engine, MutableList<String>> {
        val events = mutableListOf<String>()
        val e = Ihg2Engine(mkCfg(equity)) { events.add(it) }
        e.updateContext(15.0, 1.0, 0.0, 0L, 0)
        e.activate()
        return e to events
    }

    private fun fills(e: Ihg2Engine, side: IhgLegSide) = e.state.value.legs.filter {
        it.side == side && it.status == Ihg2LegStatus.FILLED
    }

    private fun legacyLong(id: Long = 1L) = Ihg2Leg(
        id = id, side = IhgLegSide.LONG, status = Ihg2LegStatus.FILLED,
        limitPrice = 100.0, fillPrice = 100.0, qty = 1.0, filledMs = t0)

    @Test
    fun `SIM - без свежего решения мозга касание не создаёт вход`() {
        val (e, _) = mk()
        e.onPrice(100.0, t0)
        e.onPrice(99.0, t0 + 1)
        e.onPrice(95.0, t0 + 2)
        assertTrue(e.state.value.legs.isEmpty())
        assertEquals(0.0, e.state.value.qtyL, 1e-12)
    }

    @Test
    fun `SIM - одобренный лонг исполняется по касанию и не усредняется автономно`() {
        val (e, _) = mk()
        ihg2Approve(e, listOf(ihg2TestDecision(IhgLegSide.LONG, t0, 99.0)), t0)
        e.onPrice(100.0, t0 + 1)
        assertEquals(1, e.state.value.legs.count { it.status == Ihg2LegStatus.PLACED })
        e.onPrice(99.0, t0 + 2)
        assertEquals(1, fills(e, IhgLegSide.LONG).size)
        assertEquals(99.0, fills(e, IhgLegSide.LONG).single().fillPrice, 1e-12)
        e.onPrice(98.5, t0 + 3)
        e.onPrice(98.0, t0 + 4)
        assertEquals("новой автономной дозы нет", 1, fills(e, IhgLegSide.LONG).size)
        assertEquals(0, e.state.value.dosesL)
    }

    @Test
    fun `SIM - шорт зеркален и тоже требует решение`() {
        val (e, _) = mk()
        ihg2Approve(e, listOf(ihg2TestDecision(IhgLegSide.SHORT, t0, 101.0)), t0)
        e.onPrice(100.0, t0 + 1)
        e.onPrice(101.0, t0 + 2)
        assertEquals(1, fills(e, IhgLegSide.SHORT).size)
        assertTrue(fills(e, IhgLegSide.LONG).isEmpty())
        e.onPrice(102.0, t0 + 3)
        assertEquals(1, fills(e, IhgLegSide.SHORT).size)
    }

    @Test
    fun `TTL решения - протухший план отменяется до касания`() {
        val (e, _) = mk()
        ihg2Approve(e, listOf(ihg2TestDecision(IhgLegSide.LONG, t0, 99.0, ttlMs = 1_000L)), t0)
        e.onPrice(100.0, t0 + 1)
        assertEquals(1, e.state.value.legs.count { it.status == Ihg2LegStatus.PLACED })
        e.onPrice(99.0, t0 + 1_001)
        assertTrue(fills(e, IhgLegSide.LONG).isEmpty())
        assertTrue(e.state.value.legs.none { it.status == Ihg2LegStatus.PLACED })
    }

    @Test
    fun `свежесть команды - молчание мозга не включает механический fallback`() {
        val (e, _) = mk()
        ihg2Approve(e, listOf(ihg2TestDecision(IhgLegSide.LONG, t0, 99.0, ttlMs = 120_000L)), t0)
        e.onPrice(100.0, t0 + 1)
        e.onPrice(99.0, t0 + 46_000L)
        assertTrue(fills(e, IhgLegSide.LONG).isEmpty())
        assertTrue(e.state.value.legs.isEmpty())
    }

    @Test
    fun `рельсы - UNCERTAIN неверный PostOnly и отрицательный EV не торгуют`() {
        val (e, _) = mk()
        ihg2Approve(e, listOf(ihg2TestDecision(IhgLegSide.LONG, t0, 99.0,
            regime = Ihg2Regime.UNCERTAIN)), t0)
        e.onPrice(100.0, t0 + 1)
        assertTrue(e.state.value.legs.isEmpty())

        val (e2, _) = mk()
        ihg2Approve(e2, listOf(ihg2TestDecision(IhgLegSide.LONG, t0, 101.0)), t0)
        e2.onPrice(100.0, t0 + 1)
        assertTrue("лимит выше рынка не является PostOnly-входом лонга", e2.state.value.legs.isEmpty())

        val (e3, _) = mk()
        ihg2Approve(e3, listOf(ihg2TestDecision(IhgLegSide.LONG, t0, 99.0,
            expectedValueNet = 0.0)), t0)
        e3.onPrice(100.0, t0 + 1)
        assertTrue(e3.state.value.legs.isEmpty())
    }

    @Test
    fun `рельсы - середина RANGE не создаёт решения даже при полном рынке`() {
        val base = ihg2RangeState(t0)
        val fast = base.fastCandles.mapIndexed { i, c ->
            if (i == 35) c.copy(open = 100.0, high = 100.2, low = 99.8, close = 100.0) else c
        }
        val st = base.copy(lastPrice = 100.0, fastCandles = fast, htfCandles = fast.take(30))
        for (side in IhgLegSide.entries) {
            assertNull("$side: середина диапазона не является зоной входа",
                Ihg2EntryCore.buildDecision(st, mkCfg(), side, Ihg2Regime.RANGE, null, 0, t0))
        }
    }

    @Test
    fun `рельсы - касание границы RANGE без триггера не создаёт решения`() {
        for (side in IhgLegSide.entries) {
            val base = ihg2RangeState(t0, side)
            val isLong = side == IhgLegSide.LONG
            val fast = base.fastCandles.mapIndexed { i, c ->
                if (i != 35) c else if (isLong)
                    c.copy(open = 99.0, high = 99.2, low = 98.9, close = 99.0)
                else c.copy(open = 101.0, high = 101.1, low = 100.8, close = 101.0)
            }
            val st = base.copy(fastCandles = fast, htfCandles = fast.take(30))
            assertNull("$side: касание без sweep/reclaim или micro-BOS",
                Ihg2EntryCore.buildDecision(st, mkCfg(), side, Ihg2Regime.RANGE, null, 0, t0))
        }
    }

    @Test
    fun `дозы - публичный обход закрыт а legacy корзина сохраняется`() {
        val (e, _) = mk()
        assertTrue(e.restoreState(Ihg2State(id = "r12", legs = listOf(legacyLong()), lastPrice = 100.0)))
        val before = e.state.value.legs.map { it.copy() }
        assertFalse(e.applyDose(IhgLegSide.LONG, 1.0, 98.0, t0 + 1, "запрещённая доза"))
        assertFalse(e.applyDose(IhgLegSide.LONG, 1.0, 96.0, t0 + 31 * 60_000L, "и после кулдауна"))
        assertFalse(e.applyDose(IhgLegSide.SHORT, 1.0, 102.0, t0 + 2, "пустая сторона"))
        assertEquals(before, e.state.value.legs)
        assertEquals(0, e.state.value.dosesL)
    }

    @Test
    fun `дозы - старые счётчики снимка читаются но не дают новых входов`() {
        val (e, _) = mk()
        assertTrue(e.restoreState(Ihg2State(id = "r12", legs = listOf(legacyLong()),
            dosesL = 2, lastDoseMsL = t0)))
        val json = ihg2StateToJson(e.state.value, t0 + 1)
        val back = ihg2StateFromJson(json)!!
        assertEquals(2, back.dosesL)
        assertEquals(t0, back.lastDoseMsL)
        assertFalse(e.applyDose(IhgLegSide.LONG, 1.0, 98.0, t0 + 3_600_000L, "обход"))
        assertEquals(2, e.state.value.dosesL)
        assertEquals(1, fills(e, IhgLegSide.LONG).size)
    }

    @Test
    fun `мозг - без закрытых баров выдаёт WAIT а не механическую лестницу`() {
        val brain = Ihg2Brain(mkCfg())
        val st = Ihg2State(id = "r12", mirrorEquity = 1000.0, lastPrice = 100.0)
        val cmds = brain.evaluate(st, 0, 0, t0)
        // R367: единая кампания — WAIT это пустой план с названным барьером,
        // а не две пустые legacy-лестницы.
        val campaign = cmds.filterIsInstance<Ihg2Cmd.SetCampaignPlan>().single()
        assertNull(campaign.plan)
        assertEquals(Ihg2CampaignPhase.REQUOTE, campaign.phase)
        assertTrue(campaign.why.isNotBlank())
        assertTrue(cmds.any { it is Ihg2Cmd.SetRegime && it.regime == Ihg2Regime.UNCERTAIN })
        assertTrue(brain.episodesSnapshot().any { it.contains("КАМПАНИЯ") })
        val brain2 = Ihg2Brain(mkCfg())
        brain2.importJson(brain.exportJson())
        assertEquals(brain.episodesSnapshot(), brain2.episodesSnapshot())
    }

    @Test
    fun `журнал - филл содержит паспорт решения мозга`() {
        val (e, events) = mk()
        ihg2Approve(e, listOf(ihg2TestDecision(IhgLegSide.LONG, t0, 99.0)), t0)
        e.onPrice(100.0, t0 + 1)
        e.onPrice(99.0, t0 + 2)
        assertTrue(events.any { it.contains("🧠") && it.contains("вход LONG") })
        val leg = fills(e, IhgLegSide.LONG).single()
        assertEquals("BOS_RETEST", leg.setup)
        assertEquals("MICRO_BOS", leg.trigger)
        assertTrue(leg.decisionId.isNotEmpty())
        assertTrue(leg.expectedValueNet > 0.0)
    }
}
