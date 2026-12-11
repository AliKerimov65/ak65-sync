package com.cryptobot.app

import com.cryptobot.app.engine.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** R304 + R340: инцидент сайзинга и старые снапшоты остаются регрессиями;
 * сценарий бывшего райдера больше не создаёт даже механическую сетку. */
class Ihg2RlcReproTest {

    private val t0 = 1_791_300_000_000L

    private fun simCfg(legUsdt: Double = 200.0, lev: Int = 20) = IhgConfig(
        id = "rlc", symbol = "RLCUSDT", leverage = lev, paperEquityUsdt = 1000.0,
        autoLegSizing = false, legMarginUsdt = legUsdt)

    private fun legacyState() = Ihg2State(id = "rlc", equity0 = 1000.0,
        realizedPnl = 12.5, lastPrice = 0.75, cycleIdL = 1, cOpenMsL = t0,
        legs = listOf(Ihg2Leg(id = 1, side = IhgLegSide.LONG,
            status = Ihg2LegStatus.FILLED, limitPrice = 0.75, fillPrice = 0.75,
            qty = 100.0, filledMs = t0, cycleId = 1)), seq = 1)

    @Test
    fun `фикс 200 USDT доезжает до одобренной ноги как 200 а не процент зеркала`() {
        val e = Ihg2Engine(simCfg(legUsdt = 200.0))
        e.updateContext(15.0, 0.5, 0.0001, 0L, 0)
        e.setMirror(12224.56, 10150.94)
        e.activate()
        ihg2Approve(e, listOf(ihg2TestDecision(IhgLegSide.LONG, t0, 0.7995,
            regime = Ihg2Regime.RANGE, riskQty = 1_000_000.0,
            invalidationPrice = 0.78, targetPrice = 0.82)), t0)
        repeat(4) { i -> e.onPrice(0.800 - i * 0.0002, t0 + i * 5_000L) }
        val leg = e.state.value.legs.first()
        val margin = leg.qty * leg.limitPrice / e.config.leverage
        assertEquals(200.0, margin, 1e-6)
        assertTrue(margin < 12224.56 * 0.10)
    }

    @Test
    fun `ручной фикс зажат потолком а нулевое эквити запрещает даже решение мозга`() {
        assertEquals(1222.456, ihg2LegMarginBase(false, 1.5, 2000.0, 12224.56), 1e-9)
        assertEquals(200.0, ihg2LegMarginBase(false, 1.5, 200.0, 12224.56), 1e-9)
        assertEquals(12224.56 * 0.015,
            ihg2LegMarginBase(true, 1.5, 200.0, 12224.56), 1e-9)
        assertEquals(0.0, ihg2LegMarginBase(false, 1.5, 200.0, 0.0), 1e-9)
        val e = Ihg2Engine(IhgConfig(id = "z", symbol = "ZUSDT", paperEquityUsdt = 0.0,
            autoLegSizing = false, legMarginUsdt = 200.0))
        e.activate()
        ihg2Approve(e, listOf(ihg2TestDecision(IhgLegSide.LONG, t0, 0.99,
            regime = Ihg2Regime.RANGE, riskQty = 1000.0)), t0)
        e.onPrice(1.0, t0)
        assertTrue(e.state.value.legs.isEmpty())
    }

    @Test
    fun `сценарий рейда RLC без решения мозга не порождает ни рейд ни сетку`() {
        val e = Ihg2Engine(simCfg())
        e.setMirror(12224.56, 10150.94)
        e.updateContext(32.0, 0.6, 0.0001, 0L, -1)
        e.activate()
        var t = t0
        var p = 0.736
        repeat(40) { e.onPrice(p, t); t += 5_000; p += 0.0004 }
        val acts = e.drainActions()
        assertTrue(acts.none { it is Ihg2Action.PlaceEntry })
        assertTrue(e.state.value.legs.isEmpty())
        val cmds = Ihg2Brain(e.config).evaluate(e.state.value, 0, 0, t)
        assertTrue(cmds.none { it is Ihg2Cmd.ApplyDose })
        // R367: нет решений мозга — единый пустой план кампании (WAIT),
        // а не две пустые legacy-лестницы.
        val campaign = cmds.filterIsInstance<Ihg2Cmd.SetCampaignPlan>().single()
        assertNull(campaign.plan)
        assertTrue(campaign.why.isNotBlank())
    }

    @Test
    fun `NaN и Infinity не роняют запись снимка`() {
        val st = Ihg2State(id = "nan", realizedPnl = Double.NaN,
            lastPrice = Double.POSITIVE_INFINITY,
            legs = listOf(Ihg2Leg(id = 1, side = IhgLegSide.LONG,
                limitPrice = Double.NaN, qty = 1.0)))
        val back = ihg2StateFromJson(ihg2StateToJson(st))!!
        assertEquals(0.0, back.realizedPnl, 1e-9)
        assertEquals(0.0, back.lastPrice, 1e-9)
        assertEquals(0.0, back.legs[0].limitPrice, 1e-9)
    }

    @Test
    fun `снимок несёт метку времени и legacy корзина переживает рестарт`() {
        val e = Ihg2Engine(simCfg())
        assertTrue(e.restoreState(legacyState()))
        val json = ihg2StateToJson(e.exportState(), nowMs = t0 + 1000)
        assertEquals(t0 + 1000, ihg2SnapshotTsMs(json))
        val e2 = Ihg2Engine(simCfg())
        assertTrue(e2.restoreState(ihg2StateFromJson(json)!!))
        e2.activate()
        assertEquals(12.5, e2.state.value.realizedPnl, 1e-9)
        assertEquals(1, e2.state.value.legs.size)
        e2.onPrice(0.748, t0 + 2000)
        assertEquals(0.748, e2.state.value.lastPrice, 1e-9)
        assertEquals(1, e2.state.value.cLegsL)
    }

    @Test
    fun `снимок формата vc323 поднимается без воскрешения старых механизмов`() {
        val src = Ihg2Engine(simCfg())
        assertTrue(src.restoreState(legacyState()))
        val o = JSONObject(ihg2StateToJson(src.exportState(), nowMs = t0))
        o.remove("ts")
        o.put("rSide", -1); o.put("rQty", 123.4); o.put("rEntry", 0.75)
        o.put("rTrail", 0.77); o.put("rFees", 0.31); o.put("rLink", "I2-R1")
        o.put("rNet", -1557.49); o.put("rTrips", 3); o.put("rWon", 1)
        o.put("bRider", 1.5)
        val vc323 = o.toString()
        assertEquals(0L, ihg2SnapshotTsMs(vc323))
        val e2 = Ihg2Engine(simCfg())
        assertTrue(e2.restoreState(ihg2StateFromJson(vc323)!!))
        e2.activate()
        repeat(10) { i -> e2.onPrice(0.748 + i * 0.0003, t0 + i * 5_000L) }
        assertEquals(12.5, e2.state.value.realizedPnl, 1e-9)
        assertEquals(1, e2.state.value.legs.size)
        assertTrue(e2.drainActions().none { it is Ihg2Action.PlaceEntry })
        assertEquals(t0 + 99, ihg2SnapshotTsMs(ihg2StateToJson(e2.exportState(), nowMs = t0 + 99)))
    }
}
