package com.cryptobot.app

import com.cryptobot.app.data.Candle
import com.cryptobot.app.engine.*
import org.junit.Assert.*
import org.junit.Test

/** R342: свежий бот обязан видеть полный путь сигнал → решение → ордер.
 *  Разворотное окно не заменяет риск/EV, а TTL не обрезается следующей свечой. */
class Ihg2R342Test {
    private val t0 = 1_791_600_000_000L
    private val cfg = IhgConfig(id = "r342", symbol = "FRESHUSDT", paperEquityUsdt = 10_000.0)

    private fun reversalState(side: IhgLegSide = IhgLegSide.LONG): Ihg2State {
        val isLong = side == IhgLegSide.LONG
        val base = ihg2RangeState(t0, side)
        val trigger = base.fastCandles.last()
        val confirm = if (isLong)
            Candle(t0 + 60_000L, 99.2, 99.5, 99.1, 99.35, 110.0)
        else
            Candle(t0 + 60_000L, 100.8, 100.9, 100.5, 100.65, 110.0)
        return base.copy(
            adx = 30.0,
            regime = Ihg2Regime.UNCERTAIN.name,
            fastCandles = base.fastCandles + confirm,
            lastPrice = confirm.close,
            revLLevel = if (isLong) trigger.close else 0.0,
            revLUntilMs = if (isLong) t0 + Ihg2Engine.REVERSAL_WINDOW_MS else 0L,
            revSLevel = if (!isLong) trigger.close else 0.0,
            revSUntilMs = if (!isLong) t0 + Ihg2Engine.REVERSAL_WINDOW_MS else 0L,
        )
    }

    /** R367: legacy-лестницы упразднены — решения стороны читаем из единого
     *  плана кампании; `why` несёт барьеры обеих сторон. */
    private data class SideLadder(val decisions: List<Ihg2EntryDecision>, val why: String)

    private fun ladder(cmds: List<Ihg2Cmd>, side: IhgLegSide): SideLadder {
        val cmd = cmds.filterIsInstance<Ihg2Cmd.SetCampaignPlan>().single()
        return SideLadder(cmd.plan?.decisions?.filter { it.side == side }.orEmpty(), cmd.why)
    }

    private fun freshEngine(st: Ihg2State, live: Boolean): Ihg2Engine {
        val e = Ihg2Engine(cfg.copy(paperMode = !live, autoLegSizing = false,
            legMarginUsdt = 100.0)) { }
        e.updateContext(st.adx, st.atrPct, st.fundingRate8h, st.nextFundingMs,
            st.trendDir, st.structConf, st.htfDir, 0.0, st.fastCandles, st.htfCandles)
        e.activate()
        e.onPrice(st.lastPrice, t0 + 60_000L)
        e.onSweepReclaim(IhgLegSide.LONG, st.revLLevel, 98.9, t0)
        return e
    }

    @Test
    fun `fresh start - свежий sweep reclaim в UNCERTAIN строит полный план а не молчит`() {
        for (side in IhgLegSide.entries) {
            val st = reversalState(side)
            val d = Ihg2EntryCore.buildDecision(st, cfg, side, Ihg2Regime.UNCERTAIN,
                null, 0, t0 + 60_000L)
            assertNotNull("$side: окно и подтверждение должны дойти до полного риск/EV-плана", d)
            assertEquals(Ihg2Regime.UNCERTAIN, d!!.regime)
            assertEquals("REVERSAL_SWEEP", d.setup)
            assertEquals("SWEEP_RECLAIM", d.trigger)
            assertTrue(d.exploration)
            assertTrue(d.expectedValueNet < 0.0)
            assertTrue(d.riskQty > 0.0)
            assertTrue(d.expiresAtMs <= st.revLUntilMs + st.revSUntilMs)
        }
    }

    @Test
    fun `разворот - без свежего окна UNCERTAIN по-прежнему закрыт`() {
        val st = reversalState().copy(revLUntilMs = t0 + 30_000L)
        assertNull(Ihg2EntryCore.buildDecision(st, cfg, IhgLegSide.LONG,
            Ihg2Regime.UNCERTAIN, null, 0, t0 + 60_000L))
    }

    @Test
    fun `паспорт - движение цены внутри той же свечи не пересчитывает одобренный лимит`() {
        val brain = Ihg2Brain(cfg)
        val first = reversalState()
        val d1 = ladder(brain.evaluate(first, 0, 0, t0 + 60_000L), IhgLegSide.LONG)
            .decisions
        val moved = first.copy(lastPrice = first.lastPrice + 0.05)
        val d2 = ladder(brain.evaluate(moved, 0, 0, t0 + 65_000L), IhgLegSide.LONG)
            .decisions
        assertTrue(d1.isNotEmpty())
        assertEquals("один triggerMs = один неизменный паспорт, без перестановки ордера", d1, d2)
    }

    @Test
    fun `TTL - следующая спокойная свеча не отзывает действующий план мозга`() {
        val brain = Ihg2Brain(cfg)
        val first = ihg2RangeState(t0).copy(id = "r342", regime = Ihg2Regime.RANGE.name)
        val d1 = ladder(brain.evaluate(first, 0, 0, t0), IhgLegSide.LONG)
            .decisions
        val quiet = Candle(t0 + 60_000L, 99.25, 99.45, 99.15, 99.30, 90.0)
        val second = first.copy(fastCandles = first.fastCandles + quiet, lastPrice = quiet.close)
        val d2 = ladder(brain.evaluate(second, 0, 0, t0 + 60_000L), IhgLegSide.LONG)
            .decisions
        assertTrue(d1.isNotEmpty())
        assertEquals(d1.map { it.decisionId }, d2.map { it.decisionId })
        assertEquals(d1.map { it.expiresAtMs }, d2.map { it.expiresAtMs })
    }

    @Test
    fun `TTL - после рестарта мозг строит свежий план а живой паспорт отзывается по сроку`() {
        val brain = Ihg2Brain(cfg)
        val first = ihg2RangeState(t0).copy(id = "r342", regime = Ihg2Regime.RANGE.name)
        val d1 = ladder(brain.evaluate(first, 0, 0, t0), IhgLegSide.LONG)
            .decisions.first()
        // R370 П6б: снимок мозга больше не несёт план кампании — после рестарта
        // мозг не HOLD'ит возможный труп (ядро/TCN могли его отозвать), а строит
        // СВЕЖИЙ план на текущем баре. Живой план переживает рестарт в снимке
        // ЯДРА и адоптируется мозгом по planVer (П6а), а не через снимок мозга.
        val restored = Ihg2Brain(cfg)
        restored.importJson(brain.exportJson())
        val quiet = Candle(t0 + 60_000L, 99.25, 99.45, 99.15, 99.30, 90.0)
        val second = first.copy(fastCandles = first.fastCandles + quiet, lastPrice = quiet.close)
        val fresh = ladder(restored.evaluate(second, 0, 0, t0 + 60_000L), IhgLegSide.LONG)
            .decisions
        assertTrue(fresh.isNotEmpty())
        assertTrue(fresh.none { it.decisionId == d1.decisionId })
        // TTL-дисциплина живого плана неизменна: на своём дедлайне паспорт d1
        // обязан быть отозван (R359). Свежая краевая котировка после его смерти
        // может появиться — это само исправление.
        val expired = ladder(brain.evaluate(second, 0, 0, d1.expiresAtMs), IhgLegSide.LONG)
        assertTrue(expired.decisions.none { it.decisionId == d1.decisionId })
    }

    @Test
    fun `диагностика - WAIT называет реальный барьер вместо общего режима`() {
        val brain = Ihg2Brain(cfg)
        val st = Ihg2State(id = "r342", equity0 = 10_000.0, lastPrice = 100.0,
            regime = Ihg2Regime.UNCERTAIN.name)
        val cmd = ladder(brain.evaluate(st, 0, 0, t0), IhgLegSide.LONG)
        assertTrue(cmd.decisions.isEmpty())
        assertTrue(cmd.why.contains("36", ignoreCase = true))
        assertTrue(cmd.why.contains("свеч", ignoreCase = true))
    }

    @Test
    fun `SIM fresh start - мозг выдаёт план ядро выставляет лимит и принимает филл`() {
        val st = reversalState()
        val e = freshEngine(st, live = false)
        val brain = Ihg2Brain(e.config)
        val cmds = brain.evaluate(e.state.value, 0, 0, t0 + 60_000L)
        val plan = ladder(cmds, IhgLegSide.LONG).decisions.first()
        assertEquals(Ihg2EntryCore.HEDGE_SETUP, plan.setup)
        e.applyBrain(cmds, t0 + 60_000L)
        e.onPrice(st.lastPrice, t0 + 61_000L)
        val placed = e.state.value.legs.first {
            it.status == Ihg2LegStatus.PLACED && it.decisionId == plan.decisionId
        }
        assertEquals(plan.decisionId, placed.decisionId)
        e.onPrice(placed.limitPrice, t0 + 62_000L)
        val filled = e.state.value.legs.first {
            it.status == Ihg2LegStatus.FILLED && it.decisionId == plan.decisionId
        }
        assertEquals(plan.decisionId, filled.decisionId)
        assertTrue(filled.expectedValueNet < 0.0)
    }

    @Test
    fun `LIVE fresh start - тот же план становится PlaceEntry и биржевым филлом`() {
        val st = reversalState()
        val e = freshEngine(st, live = true)
        val plan = Ihg2EntryCore.evaluateDecision(st, e.config, IhgLegSide.LONG,
            Ihg2Regime.UNCERTAIN, Ihg2BrainBucket(n = 100, win = 1.0),
            0, t0 + 60_000L).decision!!
        ihg2Approve(e, listOf(plan), t0 + 60_000L)
        e.onPrice(st.lastPrice, t0 + 61_000L)
        val action = e.drainActions().filterIsInstance<Ihg2Action.PlaceEntry>()
            .single { it.side == IhgLegSide.LONG }
        assertEquals(plan.limitPrice, action.price, 1e-12)
        e.onOrderAck(action.linkId, "oid-r342")
        e.onLiveFill(action.linkId, action.price, action.qty, 0.001,
            t0 + 62_000L, "exec-r342")
        val filled = e.state.value.legs.single { it.status == Ihg2LegStatus.FILLED }
        assertEquals(plan.decisionId, filled.decisionId)
        assertEquals("oid-r342", filled.orderId)
    }

    @Test
    fun `SIM - полный разворотный план в UNCERTAIN проходит независимые рельсы ядра`() {
        val e = Ihg2Engine(cfg.copy(autoLegSizing = false, legMarginUsdt = 100.0)) { }
        e.updateContext(15.0, 1.0, 0.0, 0L, 0)
        e.activate()
        e.onSweepReclaim(IhgLegSide.LONG, 97.0, 96.5, t0)
        val d = ihg2TestDecision(IhgLegSide.LONG, t0, 97.0,
            regime = Ihg2Regime.UNCERTAIN, ttlMs = 120_000L)
            .copy(setup = "REVERSAL_SWEEP", trigger = "SWEEP_RECLAIM")
        ihg2Approve(e, listOf(d), t0)
        e.onPrice(99.0, t0 + 1_000L)
        assertEquals(1, e.state.value.legs.count { it.status == Ihg2LegStatus.PLACED })
    }
}
