package com.cryptobot.app

import com.cryptobot.app.engine.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** R370 «ЗРЯЧИЙ МОЗГ»: канал обратной связи мозг↔ядро о судьбе плана кампании.
 *  До R370 отозванный ядром/TCN план мозг HOLD'ил до TTL («слепой HOLD»):
 *  карточка показывала «уровни перепроверены», а ордеров не было. */
class Ihg2R370Test {
    private val t0 = 1_791_600_000_000L
    private val cfg = IhgConfig(
        id = "r370", symbol = "TESTUSDT", paperEquityUsdt = 10_000.0,
        autoLegSizing = false, legMarginUsdt = 100.0,
    )

    private fun market() = ihg2RangeState(t0).copy(
        id = cfg.id, equity0 = cfg.equity0, adx = 30.0,
        regime = Ihg2Regime.UNCERTAIN.name,
        revLUntilMs = 0L, revSUntilMs = 0L, revLLevel = 0.0, revSLevel = 0.0,
    )

    private fun engine(c: IhgConfig = cfg): Ihg2Engine {
        val st = market()
        return Ihg2Engine(c) { }.also { e ->
            e.updateContext(st.adx, st.atrPct, st.fundingRate8h, st.nextFundingMs,
                st.trendDir, st.structConf, st.htfDir, 0.0, st.fastCandles, st.htfCandles)
            e.activate()
            e.onPrice(st.lastPrice, t0)
        }
    }

    @Test
    fun `отозванный ядром план не HOLDится а перестраивается свежим на том же такте`() {
        val brain = Ihg2Brain(cfg)
        val e = engine()
        val initial = brain.evaluate(market(), 0, 0, t0)
            .filterIsInstance<Ihg2Cmd.SetCampaignPlan>().single().plan!!

        // Ядро/TCN обнулили план (REQUOTE): счётчик вердикта вырос, плана нет.
        e.applyBrain(listOf(
            Ihg2Cmd.SetCampaignPlan(null, Ihg2CampaignPhase.REQUOTE,
                "TCN отозвала неполные корзины", "HOLD · LONG: TCN veto")), t0 + 1_000L)
        val gutted = e.state.value
        assertNull(gutted.activeCampaignPlan)
        assertTrue(gutted.campaignPlanVer > 0L)

        val rebuilt = brain.evaluate(gutted, 0, 0, t0 + 30_000L)
            .filterIsInstance<Ihg2Cmd.SetCampaignPlan>().single()
        assertNotNull("мозг обязан построить свежий план, а не HOLD'ить труп", rebuilt.plan)
        assertTrue(rebuilt.why.contains("отозвали план"))
        assertTrue(rebuilt.plan!!.decisions.isNotEmpty())

        // Без нового вердикта ядра свежий план HOLD'ится штатно (без ложных отзывов).
        val hold = brain.evaluate(gutted, 0, 0, t0 + 60_000L)
            .filterIsInstance<Ihg2Cmd.SetCampaignPlan>().single()
        assertNotNull(hold.plan)
        assertFalse(hold.why.contains("отозвали план"))
        assertEquals(rebuilt.plan!!.planId, hold.plan!!.planId)
    }

    @Test
    fun `ручное состояние без вердикта ядра не вызывает ложный отзыв`() {
        // Регрессионный страж существующих тестов: состояния без ядра (planVer=0)
        // не интерпретируются как «план отозван» — HOLD внутри шага сохраняется.
        val brain = Ihg2Brain(cfg)
        val initial = brain.evaluate(market(), 0, 0, t0)
            .filterIsInstance<Ihg2Cmd.SetCampaignPlan>().single().plan!!
        val next = brain.evaluate(market(), 0, 0, t0 + 60_000L)
            .filterIsInstance<Ihg2Cmd.SetCampaignPlan>().single().plan!!
        assertEquals(initial.planId, next.planId)
        assertEquals(initial.decisions, next.decisions)
    }

    @Test
    fun `после рестарта мозг адоптирует живой план ядра с сохранением lineage`() {
        val e = engine()
        val st = market()
        val decisions = listOf(1, 2, 3).map {
            ihg2TestDecision(IhgLegSide.LONG, t0, limitPrice = 99.0 - it,
                regime = Ihg2Regime.UNCERTAIN, riskQty = 0.2, ttlMs = 300_000L,
                decisionId = "LONG-HEDGE-$t0-L$it", targetPrice = 104.0,
                invalidationPrice = 94.0)
                .copy(setup = Ihg2EntryCore.HEDGE_SETUP, trigger = "GRID_${it}_OF_3",
                    triggerPrice = 100.0)
        }
        val source = Ihg2CampaignPlanner.build(cfg, st, t0, "market-1", null,
            decisions, preferredPrimary = IhgLegSide.LONG, why = "план до рестарта")!!
        e.applyBrain(listOf(
            Ihg2Cmd.SetRegime(Ihg2Regime.UNCERTAIN, "режим"),
            Ihg2Cmd.SetCampaignPlan(source, Ihg2CampaignPhase.PLAN_LONG, "жду", "план")), t0)
        val restored = e.state.value
        assertNotNull(restored.activeCampaignPlan)

        // «Новый процесс»: мозг пуст, ядро несёт живой план — адопция, не пересчёт.
        val brain = Ihg2Brain(cfg)
        val adopted = brain.evaluate(restored, 0, 0, t0 + 30_000L)
            .filterIsInstance<Ihg2Cmd.SetCampaignPlan>().single().plan!!
        assertEquals(source.planId, adopted.planId)
        assertFalse(adopted.why.contains("отозвали план"))
    }

    @Test
    fun `снимок мозга не несёт план кампании а planVer и опыт переживают экспорт`() {
        val brain = Ihg2Brain(cfg)
        brain.evaluate(market(), 0, 0, t0)
        val json = JSONObject(brain.exportJson())
        assertFalse("план-труп больше не персистится", json.has("campaignPlan"))
        assertTrue(json.has("planVer"))

        // Legacy-снимок с ключом campaignPlan читается без падения, труп игнорируется.
        val e = engine()
        val st = market()
        val plan = Ihg2CampaignPlanner.build(cfg, st, t0, "market-1", null,
            listOf(ihg2TestDecision(IhgLegSide.LONG, t0, limitPrice = 98.0,
                regime = Ihg2Regime.UNCERTAIN, riskQty = 0.2, ttlMs = 300_000L,
                decisionId = "LONG-HEDGE-$t0-L1", targetPrice = 104.0,
                invalidationPrice = 94.0)
                .copy(setup = Ihg2EntryCore.HEDGE_SETUP, trigger = "GRID_1_OF_3",
                    triggerPrice = 100.0)),
            preferredPrimary = IhgLegSide.LONG, why = "труп")!!
        json.put("campaignPlan", ihg2CampaignPlanToJson(plan))
        val brain2 = Ihg2Brain(cfg)
        brain2.importJson(json.toString())
        val fresh = brain2.evaluate(market(), 0, 0, t0)
            .filterIsInstance<Ihg2Cmd.SetCampaignPlan>().single().plan!!
        assertTrue(fresh.decisions.isNotEmpty())
        assertFalse(fresh.why.contains("труп"))
    }

    @Test
    fun `риск-гейт ядра называет предел отрезавший план`() {
        val poor = cfg.copy(paperEquityUsdt = 10.0)   // лимит стресса = 10% × 10 = 1 USDT
        val e = engine(poor)
        val st = market().copy(equity0 = poor.equity0)
        val decisions = listOf(1, 2, 3).map {
            ihg2TestDecision(IhgLegSide.LONG, t0, limitPrice = 99.0 - it,
                regime = Ihg2Regime.UNCERTAIN, riskQty = 0.2, ttlMs = 300_000L,
                decisionId = "LONG-HEDGE-$t0-L$it", targetPrice = 104.0,
                invalidationPrice = 94.0)
                .copy(setup = Ihg2EntryCore.HEDGE_SETUP, trigger = "GRID_${it}_OF_3",
                    triggerPrice = 100.0)
        }
        val source = Ihg2CampaignPlanner.build(poor, st, t0, "market-1", null,
            decisions, preferredPrimary = IhgLegSide.LONG, why = "жирный план")!!
        e.applyBrain(listOf(
            Ihg2Cmd.SetRegime(Ihg2Regime.UNCERTAIN, "режим"),
            Ihg2Cmd.SetCampaignPlan(source, Ihg2CampaignPhase.PLAN_LONG, "жду", "план")), t0)
        val s = e.state.value
        assertNull("стресс плана выше лимита — ядро обязано отклонить", s.activeCampaignPlan)
        assertTrue(s.campaignPlanVer > 0L)
        assertTrue("карточка обязана назвать предел: ${s.brainEntryWhyL}",
            s.brainEntryWhyL.contains("стресс-убыток") && s.brainEntryWhyL.contains("лимит"))
    }
}
