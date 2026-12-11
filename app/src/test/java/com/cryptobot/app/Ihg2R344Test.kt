package com.cryptobot.app

import com.cryptobot.app.data.Candle
import com.cryptobot.app.engine.*
import org.junit.Assert.*
import org.junit.Test

/** R344: мозг обязан вести двустороннюю кампанию, а не только одиночные входы.
 *  Тесты проверяют механику и риск-контракт, но не объявляют стратегию прибыльной. */
class Ihg2R344Test {
    private val t0 = 1_791_600_000_000L
    private val cfg = IhgConfig(id = "r344", symbol = "HEDGEUSDT", paperEquityUsdt = 10_000.0,
        autoLegSizing = false, legMarginUsdt = 100.0)

    private fun hedgeState(): Ihg2State = ihg2RangeState(t0).copy(
        id = "r344", adx = 30.0, regime = Ihg2Regime.UNCERTAIN.name,
        revLUntilMs = 0L, revSUntilMs = 0L, revLLevel = 0.0, revSLevel = 0.0,
    )

    /** R367: legacy-лестницы упразднены — решения стороны читаем из единого
     *  плана кампании; `why` несёт барьеры обеих сторон. */
    private data class SideLadder(val decisions: List<Ihg2EntryDecision>, val why: String)

    private fun ladder(cmds: List<Ihg2Cmd>, side: IhgLegSide): SideLadder {
        val cmd = cmds.filterIsInstance<Ihg2Cmd.SetCampaignPlan>().single()
        return SideLadder(cmd.plan?.decisions?.filter { it.side == side }.orEmpty(), cmd.why)
    }

    private fun engine(st: Ihg2State, live: Boolean = false): Ihg2Engine {
        val e = Ihg2Engine(cfg.copy(paperMode = !live)) { }
        e.updateContext(st.adx, st.atrPct, st.fundingRate8h, st.nextFundingMs,
            st.trendDir, st.structConf, st.htfDir, 0.0, st.fastCandles, st.htfCandles)
        e.activate()
        e.onPrice(st.lastPrice, t0)
        return e
    }

    @Test
    fun `UNCERTAIN без sweep - мозг строит две согласованные HEDGE котировки`() {
        val brain = Ihg2Brain(cfg)
        val cmds = brain.evaluate(hedgeState(), 0, 0, t0)
        val long = ladder(cmds, IhgLegSide.LONG).decisions.first()
        val short = ladder(cmds, IhgLegSide.SHORT).decisions.first()
        assertEquals(Ihg2EntryCore.HEDGE_SETUP, long.setup)
        assertEquals(Ihg2EntryCore.HEDGE_SETUP, short.setup)
        // Согласованность пары: одинаковый набор уровней с одного триггер-бара.
        assertEquals(ladder(cmds, IhgLegSide.LONG).decisions
            .map { it.decisionId.removePrefix("LONG-") }.toSet(),
            ladder(cmds, IhgLegSide.SHORT).decisions
                .map { it.decisionId.removePrefix("SHORT-") }.toSet())
        assertTrue(long.limitPrice < hedgeState().lastPrice)
        assertTrue(short.limitPrice > hedgeState().lastPrice)
        assertTrue(long.exploration && short.exploration)
        assertTrue(long.expectedValueNet < 0.0 && short.expectedValueNet < 0.0)
        assertTrue(long.estimatedCosts > 0.0 && short.estimatedCosts > 0.0)
        assertTrue(long.target > long.limitPrice && long.invalidation < long.limitPrice)
        assertTrue(short.target < short.limitPrice && short.invalidation > short.limitPrice)
    }

    @Test
    fun `приоритет - direction primary ставит сторону плана поверх HEDGE пары`() {
        val brain = Ihg2Brain(cfg)
        val initial = hedgeState()
        val first = brain.evaluate(initial, 0, 0, t0)
        val hedge = ladder(first, IhgLegSide.LONG).decisions.first()
        assertEquals(Ihg2EntryCore.HEDGE_SETUP, hedge.setup)

        val trigger = initial.fastCandles.last()
        val confirm = Candle(t0 + 60_000L, 99.2, 99.5, 99.1, 99.35, 110.0)
        val directionalState = initial.copy(
            fastCandles = initial.fastCandles + confirm, lastPrice = confirm.close,
            revLLevel = trigger.close,
            revLUntilMs = t0 + Ihg2Engine.REVERSAL_WINDOW_MS,
        )
        val guidance = IhgDirectionGuidance("direction:r1", t0 + 60_000L,
            t0 + 360_000L, IhgLegSide.LONG, null, null, reason="тестовый primary LONG")
        val next = brain.evaluate(directionalState, 0, 0, t0 + 60_000L,
            directionGuidance = guidance)
        val plan = next.filterIsInstance<Ihg2Cmd.SetCampaignPlan>().single().plan!!
        // R367: direction-контур выбирает primary плана, котировки остаются
        // HEDGE-уровнями единой кампании (legacy REVERSAL-лестница упразднена).
        assertEquals(IhgLegSide.LONG, plan.primary)
        assertEquals(Ihg2EntryCore.HEDGE_SETUP,
            plan.decisions.first { it.side == IhgLegSide.LONG }.setup)
    }

    @Test
    fun `direction primary не блокирует противоположную HEDGE ногу`() {
        val brain = Ihg2Brain(cfg)
        val initial = hedgeState()
        val trigger = initial.fastCandles.last()
        val confirm = Candle(t0 + 60_000L, 99.2, 99.5, 99.1, 99.35, 110.0)
        val state = initial.copy(fastCandles = initial.fastCandles + confirm,
            lastPrice = confirm.close, revLLevel = trigger.close,
            revLUntilMs = t0 + Ihg2Engine.REVERSAL_WINDOW_MS)
        val guidance = IhgDirectionGuidance("direction:r1", t0 + 60_000L,
            t0 + 360_000L, IhgLegSide.LONG, null, null, reason="тестовый primary LONG")
        val cmds = brain.evaluate(state, 0, 0, t0 + 60_000L, directionGuidance = guidance)

        val long = ladder(cmds, IhgLegSide.LONG).decisions.first()
        val short = ladder(cmds, IhgLegSide.SHORT).decisions.first()
        assertEquals(Ihg2EntryCore.HEDGE_SETUP, long.setup)
        assertEquals(Ihg2EntryCore.HEDGE_SETUP, short.setup)
        assertTrue(long.exploration && short.exploration)
        assertTrue(long.expectedValueNet < 0.0 && short.expectedValueNet < 0.0)
    }

    @Test
    fun `direction revision пересчитывает цену и TTL а HEDGE перепроверяется независимо`() {
        val brain = Ihg2Brain(cfg)
        val initial = hedgeState()
        val firstTrigger = initial.fastCandles.last()
        val firstConfirm = Candle(t0 + 60_000L, 99.2, 99.5, 99.1, 99.35, 110.0)
        val firstState = initial.copy(fastCandles = initial.fastCandles + firstConfirm,
            lastPrice = firstConfirm.close, revLLevel = firstTrigger.close,
            revLUntilMs = t0 + Ihg2Engine.REVERSAL_WINDOW_MS)
        val firstNow = t0 + 60_000L
        val firstGuidance = IhgDirectionGuidance("direction:r1", firstNow,
            firstNow + 300_000L, IhgLegSide.LONG, null, null, reason="первая ревизия")
        val first = brain.evaluate(firstState, 0, 0, firstNow, directionGuidance = firstGuidance)
        val oldPlan = first.filterIsInstance<Ihg2Cmd.SetCampaignPlan>().single().plan!!
        val oldLongIds = oldPlan.decisions.filter { it.side == IhgLegSide.LONG }
            .map { it.decisionId }
        val oldShortIds = oldPlan.decisions.filter { it.side == IhgLegSide.SHORT }
            .map { it.decisionId }
        assertEquals(IhgLegSide.LONG, oldPlan.primary)

        // Новый sweep/reclaim и follow-through: новая рыночная ревизия плана,
        // а не искусственное продление прежнего паспорта ради прохождения теста.
        val secondNow = t0 + 90_000L
        val secondConfirm = Candle(secondNow, 99.35, 99.6, 99.35, 99.36, 115.0)
        val secondState = firstState.copy(fastCandles = firstState.fastCandles + secondConfirm,
            lastPrice = secondConfirm.close, revLLevel = firstConfirm.close,
            revLUntilMs = firstNow + Ihg2Engine.REVERSAL_WINDOW_MS)
        val secondGuidance = IhgDirectionGuidance("direction:r2", secondNow,
            secondNow + 300_000L, IhgLegSide.LONG, null, null, reason="вторая ревизия")
        val second = brain.evaluate(secondState, 0, 0, secondNow, directionGuidance = secondGuidance)
        val newPlan = second.filterIsInstance<Ihg2Cmd.SetCampaignPlan>().single().plan!!

        // Идентичность кампании сохраняется, рыночная ревизия инкрементируется;
        // обе HEDGE-стороны независимо перепроверены (уровни, TTL, нетто-EV).
        assertEquals(oldPlan.planId, newPlan.planId)
        assertTrue(newPlan.revision > oldPlan.revision)
        assertEquals(oldLongIds, newPlan.decisions.filter { it.side == IhgLegSide.LONG }
            .map { it.decisionId })
        assertEquals(oldShortIds, newPlan.decisions.filter { it.side == IhgLegSide.SHORT }
            .map { it.decisionId })
        assertTrue(ladder(second, IhgLegSide.SHORT).why.contains("перепроверены"))
    }

    @Test
    fun `SIM - обе стороны исполняются в одной кампании без усреднения`() {
        val st = hedgeState()
        val e = engine(st)
        val brain = Ihg2Brain(e.config)
        val cmds = brain.evaluate(e.state.value, 0, 0, t0)
        val plan = cmds.filterIsInstance<Ihg2Cmd.SetCampaignPlan>().single().plan!!
        // Краевой уровень — ближайший к цене: касание исполняет только его.
        val long = ladder(cmds, IhgLegSide.LONG).decisions.maxBy { it.limitPrice }
        val short = ladder(cmds, IhgLegSide.SHORT).decisions.minBy { it.limitPrice }
        e.applyBrain(cmds, t0)
        e.onPrice(st.lastPrice, t0 + 1_000L)
        // R367: ядро выставляет ровно уровни одобренного плана — ни ногой больше.
        assertEquals(plan.decisions.size,
            e.state.value.legs.count { it.status == Ihg2LegStatus.PLACED })
        e.onPrice(long.limitPrice, t0 + 2_000L)
        assertEquals(1, e.state.value.legs.count {
            it.side == IhgLegSide.LONG && it.status == Ihg2LegStatus.FILLED
        })
        // Повторный такт по живой стороне не создаёт вторую ногу и не усредняется:
        // MANAGE-ветка удерживает FILLED-lineage, новых паспортов не появляется.
        val again = brain.evaluate(e.state.value, 0, 0, t0 + 2_500L)
        val againIds = ladder(again, IhgLegSide.LONG).decisions.map { it.decisionId }
        assertTrue(againIds.all { id -> plan.decisions.any { it.decisionId == id } })
        e.applyBrain(again, t0 + 2_500L)
        e.onPrice(long.limitPrice, t0 + 2_700L)
        assertEquals(1, e.state.value.legs.count {
            it.side == IhgLegSide.LONG && it.status == Ihg2LegStatus.FILLED
        })
        e.onPrice(short.limitPrice, t0 + 3_000L)
        // R359 edge-anchor: свип до края ШОРТа неизбежно проходит через TP ЛОНГа —
        // движок банкает ЛОНГ по мейкерскому TP на проходе, усреднения нет,
        // остаётся живая ШОРТ-нога (ХЕДЖ-ОБОРОТ). Обе стороны отработали в одной
        // кампании, риск не накапливался.
        assertEquals(1, e.state.value.legs.count {
            it.side == IhgLegSide.SHORT && it.status == Ihg2LegStatus.FILLED
        })
        assertEquals(0, e.state.value.legs.count {
            it.side == IhgLegSide.LONG && it.status == Ihg2LegStatus.FILLED
        })
        assertEquals(1, e.state.value.legs.count {
            it.side == IhgLegSide.SHORT && it.status == Ihg2LegStatus.FILLED &&
                it.decisionId.isNotBlank()
        })
        assertTrue(brain.note(e.state.value).contains("ХЕДЖ-ОБОРОТ"))
        assertTrue(brain.note(e.state.value).contains("ШОРТ жив"))
    }

    @Test
    fun `LIVE - обе стороны проходят биржевой путь PlaceEntry ack fill без усреднения`() {
        val st = hedgeState()
        val e = engine(st, live = true)
        val brain = Ihg2Brain(e.config)
        val decisions = IhgLegSide.entries.associateWith { side ->
            Ihg2EntryCore.evaluateHedgeDecision(st, e.config, side, Ihg2Regime.UNCERTAIN,
                Ihg2BrainBucket(n = 100, win = 1.0), 0, t0).decision!!
        }
        ihg2Approve(e, decisions.values.toList(), t0)
        e.onPrice(st.lastPrice, t0 + 1_000L)
        val actions = e.drainActions().filterIsInstance<Ihg2Action.PlaceEntry>()
        assertEquals(2, actions.size)
        assertEquals(IhgLegSide.entries.toSet(), actions.map { it.side }.toSet())
        actions.forEachIndexed { index, action ->
            assertEquals(decisions.getValue(action.side).limitPrice, action.price, 1e-12)
            e.onOrderAck(action.linkId, "oid-r344-${action.side}")
            e.onLiveFill(action.linkId, action.price, action.qty, 0.001,
                t0 + 2_000L + index, "exec-r344-${action.side}")
        }
        assertEquals(2, e.state.value.legs.count { it.status == Ihg2LegStatus.FILLED })
        IhgLegSide.entries.forEach { side ->
            val leg = e.state.value.legs.single {
                it.side == side && it.status == Ihg2LegStatus.FILLED
            }
            assertEquals(decisions.getValue(side).decisionId, leg.decisionId)
        }
        e.applyBrain(brain.evaluate(e.state.value, 0, 0, t0 + 3_000L), t0 + 3_000L)
        e.onPrice(st.lastPrice, t0 + 4_000L)
        assertTrue(e.drainActions().filterIsInstance<Ihg2Action.PlaceEntry>().isEmpty())
        assertEquals(2, e.state.value.legs.count { it.status == Ihg2LegStatus.FILLED })
    }

    @Test
    fun `оборот - прибыльный цикл закрывается а новый вход возможен только на новом баре`() {
        val st = hedgeState()
        val e = engine(st)
        val brain = Ihg2Brain(e.config)
        val first = brain.evaluate(e.state.value, 0, 0, t0)
        // Краевой уровень — ближайший к цене: касание исполняет только его.
        val long = ladder(first, IhgLegSide.LONG).decisions.maxBy { it.limitPrice }
        e.applyBrain(first, t0)
        e.onPrice(st.lastPrice, t0 + 1_000L)
        e.onPrice(long.limitPrice, t0 + 2_000L)
        // Мозг видит исполнение и навсегда расходует этот паспорт.
        e.applyBrain(brain.evaluate(e.state.value, 0, 0, t0 + 2_500L), t0 + 2_500L)
        e.onPrice(long.target, t0 + 3_000L)
        assertTrue(e.state.value.realizedPnl > 0.0)
        assertEquals(1, e.state.value.cycles.size)
        assertEquals("HEDGE", e.state.value.cycles.single().strategy)
        assertTrue(e.state.value.legs.none {
            it.side == IhgLegSide.LONG && it.status == Ihg2LegStatus.FILLED
        })

        val sameBar = brain.evaluate(e.state.value, 0, 0, t0 + 4_000L)
        assertTrue(ladder(sameBar, IhgLegSide.LONG).decisions.isEmpty())
        assertTrue(ladder(sameBar, IhgLegSide.LONG).why.contains("CONSUMED"))

        // После рестарта мозг тоже помнит исполненный паспорт.
        val restored = Ihg2Brain(e.config)
        restored.importJson(brain.exportJson())
        val restoredSameBar = restored.evaluate(e.state.value, 0, 0, t0 + 4_500L)
        assertTrue(ladder(restoredSameBar, IhgLegSide.LONG).decisions.isEmpty())

        val newBar = Candle(t0 + 60_000L, long.target - 0.05, long.target + 0.08,
            long.target - 0.08, long.target, 100.0)
        val newFast = st.fastCandles + newBar
        e.updateContext(st.adx, st.atrPct, 0.0, 0L, 0, 0, 0, 0.0,
            newFast, st.htfCandles)
        // updateContext меняет внутренний контекст; onPrice публикует его в StateFlow.
        e.onPrice(long.target, t0 + 60_000L)
        val next = restored.evaluate(e.state.value, 0, 0, t0 + 60_000L)
        val nextLongLadder = ladder(next, IhgLegSide.LONG)
        assertTrue(nextLongLadder.why, nextLongLadder.decisions.isNotEmpty())
        val nextLong = nextLongLadder.decisions.maxBy { it.limitPrice }
        assertNotEquals(long.decisionId, nextLong.decisionId)
        e.applyBrain(next, t0 + 60_000L)
        e.onPrice(long.target, t0 + 61_000L)
        e.onPrice(nextLong.limitPrice, t0 + 62_000L)
        val filled = e.state.value.legs.single {
            it.side == IhgLegSide.LONG && it.status == Ihg2LegStatus.FILLED
        }
        assertEquals(nextLong.decisionId, filled.decisionId)
    }

    @Test
    fun `инвалидация - убыточная нога закрывается и не превращается в фоссил`() {
        val st = hedgeState()
        val e = engine(st)
        val brain = Ihg2Brain(e.config)
        val cmds = brain.evaluate(e.state.value, 0, 0, t0)
        val long = ladder(cmds, IhgLegSide.LONG).decisions.first()
        e.applyBrain(cmds, t0)
        e.onPrice(st.lastPrice, t0 + 1_000L)
        e.onPrice(long.limitPrice, t0 + 2_000L)
        e.applyBrain(brain.evaluate(e.state.value, 0, 0, t0 + 2_500L), t0 + 2_500L)
        e.onPrice(long.invalidation, t0 + 3_000L)
        assertTrue(e.state.value.legs.none {
            it.side == IhgLegSide.LONG && it.status == Ihg2LegStatus.FILLED
        })
        assertEquals(1, e.state.value.cycles.size)
        assertTrue(e.state.value.cycles.single().net < 0.0)
        assertTrue(e.state.value.realizedPnl < 0.0)
    }

    @Test
    fun `риск - контртрендовая нога меньше а пауза и S7 не обходятся`() {
        val st = hedgeState()
        val base = Ihg2EntryCore.evaluateHedgeDecision(st, cfg, IhgLegSide.LONG,
            Ihg2Regime.UNCERTAIN, null, 0, t0).decision!!
        val counter = Ihg2EntryCore.evaluateHedgeDecision(st.copy(htfDir = -1), cfg,
            IhgLegSide.LONG, Ihg2Regime.UNCERTAIN, null, 0, t0).decision!!
        assertTrue(counter.riskQty < base.riskQty)

        val brain = Ihg2Brain(cfg)
        val paused = brain.evaluate(st.copy(brainPausedS = true), 0, 0, t0)
        assertTrue(ladder(paused, IhgLegSide.SHORT).decisions.isEmpty())
        assertTrue(ladder(paused, IhgLegSide.SHORT).why.contains("PAUSE"))
        val shielded = Ihg2Brain(cfg).evaluate(st.copy(s7Shield = true), 0, 0, t0)
        assertTrue(ladder(shielded, IhgLegSide.LONG).decisions.isEmpty())
        assertTrue(ladder(shielded, IhgLegSide.SHORT).decisions.isEmpty())
    }

    @Test
    fun `снимок - старый цикл без strategy остаётся читаемым`() {
        val legacy = org.json.JSONObject()
            .put("side", "LONG").put("cy", 1L).put("om", t0).put("cm", t0 + 60_000L)
            .put("n", 1).put("g", 2.0).put("f", 0.2).put("fu", 0.0)
            .put("net", 1.8).put("mm", -0.5).put("ea", 100.0).put("cp", 102.0)
        val state = org.json.JSONObject(ihg2StateToJson(hedgeState(), t0))
        state.put("cyc", org.json.JSONArray().put(legacy))
        val restored = ihg2StateFromJson(state.toString())!!
        assertEquals("DIR", restored.cycles.single().strategy)
    }
}
