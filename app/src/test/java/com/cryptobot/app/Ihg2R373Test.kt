package com.cryptobot.app

import com.cryptobot.app.engine.*
import org.junit.Assert.*
import org.junit.Test

/** R372+R373 «УСТАВ МОЗГА: РУКИ И НОГИ»: позы по уставу, П7 (именованные
 *  гейты размещения), Г7 (ножницы), Д3 (сетка баров), Д4 (TP следует за
 *  планом), сторож кровотечения хеджа и сквозной цикл «план → ордера →
 *  фил → TP → цикл» (проверка конечностей: бот не просто наблюдает). */
class Ihg2R373Test {
    private val t0 = 1_791_600_000_000L
    private val cfg = IhgConfig(
        id = "r373", symbol = "TESTUSDT", paperEquityUsdt = 10_000.0,
        autoLegSizing = false, legMarginUsdt = 100.0,
    )

    private fun market() = ihg2RangeState(t0).copy(
        id = cfg.id, equity0 = cfg.equity0, adx = 30.0,
        regime = Ihg2Regime.UNCERTAIN.name,
        revLUntilMs = 0L, revSUntilMs = 0L, revLLevel = 0.0, revSLevel = 0.0,
    )

    private fun decision(
        side: IhgLegSide,
        index: Int,
        limit: Double,
        nowMs: Long = t0,
        invalidation: Double = if (side == IhgLegSide.LONG) 94.0 else 106.0,
        target: Double = if (side == IhgLegSide.LONG) 104.0 else 96.0,
        id: String = "${side.name}-HEDGE-$nowMs-L$index",
        setup: String = Ihg2EntryCore.HEDGE_SETUP,
    ) = ihg2TestDecision(
        side = side, nowMs = nowMs, limitPrice = limit,
        regime = Ihg2Regime.UNCERTAIN, riskQty = 0.2, ttlMs = 300_000L,
        decisionId = id, expectedValueNet = 1.0,
        targetPrice = target, invalidationPrice = invalidation,
    ).copy(setup = setup, trigger = "GRID_${index}_OF_3", triggerPrice = 100.0)

    private fun longs(nowMs: Long = t0) = listOf(
        decision(IhgLegSide.LONG, 1, 99.0, nowMs),
        decision(IhgLegSide.LONG, 2, 98.0, nowMs),
        decision(IhgLegSide.LONG, 3, 97.0, nowMs),
    )

    private fun shorts(nowMs: Long = t0) = listOf(
        decision(IhgLegSide.SHORT, 1, 101.0, nowMs),
        decision(IhgLegSide.SHORT, 2, 102.0, nowMs),
        decision(IhgLegSide.SHORT, 3, 103.0, nowMs),
    )

    private fun plan(
        decisions: List<Ihg2EntryDecision>,
        nowMs: Long = t0,
        previous: Ihg2CampaignPlan? = null,
        revision: String = "market-1",
    ) = Ihg2CampaignPlanner.build(
        cfg, market(), nowMs, revision, previous, decisions,
        preferredPrimary = decisions.firstOrNull()?.side, why = "тестовый план мозга",
    )!!

    private fun engine(): Ihg2Engine {
        val st = market()
        return Ihg2Engine(cfg) { }.also { e ->
            e.updateContext(st.adx, st.atrPct, st.fundingRate8h, st.nextFundingMs,
                st.trendDir, st.structConf, st.htfDir, 0.0, st.fastCandles, st.htfCandles)
            e.activate()
            e.onPrice(st.lastPrice, t0)
        }
    }

    private fun approve(
        e: Ihg2Engine,
        plan: Ihg2CampaignPlan?,
        nowMs: Long = t0,
        phase: Ihg2CampaignPhase = Ihg2CampaignPhase.PLAN_LONG,
    ) {
        e.applyBrain(listOf(
            Ihg2Cmd.SetRegime(Ihg2Regime.UNCERTAIN, "тестовый режим мозга"),
            Ihg2Cmd.SetCampaignPlan(plan, phase, "следующий шаг мозга", "тестовый план мозга"),
        ), nowMs)
    }

    @Test
    fun `устав поза детерминированно выводится из режима и видна в состоянии`() {
        assertEquals(IhgPosture.LONG_ONLY, IhgCharter.postureFor(Ihg2Regime.TREND_UP))
        assertEquals(IhgPosture.SHORT_ONLY, IhgCharter.postureFor(Ihg2Regime.TREND_DOWN))
        assertEquals(IhgPosture.HEDGE_TACTICAL, IhgCharter.postureFor(Ihg2Regime.RANGE))
        assertEquals(IhgPosture.HEDGE_TACTICAL, IhgCharter.postureFor(Ihg2Regime.UNCERTAIN))
        assertEquals(IhgPosture.FLAT, IhgCharter.postureFor(Ihg2Regime.FLAT))

        val e = engine()
        e.applyBrain(listOf(Ihg2Cmd.SetRegime(Ihg2Regime.UNCERTAIN, "режим")), t0)
        assertEquals(IhgPosture.HEDGE_TACTICAL.name, e.state.value.posture)
        e.applyBrain(listOf(Ihg2Cmd.SetRegime(Ihg2Regime.TREND_DOWN, "флип")), t0 + 1_000L)
        assertEquals(IhgPosture.SHORT_ONLY.name, e.state.value.posture)
    }

    @Test
    fun `руки и ноги сквозной цикл план-ордера-фил-TP следует за планом-тейк-цикл`() {
        val e = engine()
        val initial = plan(longs())
        approve(e, initial)
        // РУКИ: ордера реально выставлены, причина названа положительно.
        e.onPrice(100.0, t0 + 1_000L)
        assertEquals(3, e.state.value.legs.count { it.status == Ihg2LegStatus.PLACED })
        assertTrue(e.state.value.brainEntryWhyL.contains("план исполняется"))

        // Фил первого уровня (мейкер) → TP корзины из плана.
        e.onPrice(99.0, t0 + 2_000L)
        assertEquals(1, e.state.value.legs.count { it.status == Ihg2LegStatus.FILLED })
        assertEquals(104.0, e.state.value.tpL, 1e-9)

        // Д4: безопасная ревизия (FILLED-паспорт + остаток без расширения
        // риска) сдвинула единую цель корзины → TP СЛЕДУЕТ за живым планом.
        val remaining = listOf(
            decision(IhgLegSide.LONG, 2, 98.0, t0 + 60_000L,
                target = 105.0, id = "LONG-REQUOTE-L2"),
            decision(IhgLegSide.LONG, 3, 97.0, t0 + 60_000L,
                target = 105.0, id = "LONG-REQUOTE-L3"),
        ).map { it.copy(riskQty = 0.1) }
        val revised = plan(longs().take(1).map { it.copy(target = 105.0) } + remaining,
            t0 + 60_000L, initial, "market-2")
        approve(e, revised, t0 + 60_000L, Ihg2CampaignPhase.REQUOTE)
        assertEquals("TP обязан следовать за живым планом", 105.0, e.state.value.tpL, 1e-9)

        // Тейк по новой цели → цикл закрыт в плюс (после комиссий).
        e.onPrice(105.0, t0 + 61_000L)
        val s = e.state.value
        assertEquals(1, s.cyclesClosedL)
        assertTrue("цикл обязан быть в плюс после издержек", s.realizedPnl > 0.0)
        assertEquals(0, s.legs.count { it.status == Ihg2LegStatus.FILLED })
    }

    @Test
    fun `Г7 ножницы пролом уровня ставит добор на паузу затем отпускает`() {
        val e = engine()
        val initial = plan(longs())
        approve(e, initial)
        e.onPrice(100.0, t0 + 1_000L)
        assertEquals(3, e.state.value.legs.count { it.status == Ihg2LegStatus.PLACED })

        // ПРОЛОМ: цена гэпом сквозь L1 (0,5% за буфером) — тейкер-фил.
        e.onPrice(98.4, t0 + 2_000L)
        assertEquals(1, e.state.value.legs.count { it.status == Ihg2LegStatus.FILLED })
        assertEquals(98.4, e.state.value.legs.single {
            it.status == Ihg2LegStatus.FILLED }.fillPrice, 1e-9)

        // Безопасный requote остатка (FILLED-паспорт + движение остатка без
        // расширения риска — как в доктрине requote) — но НОВЫЕ уровни
        // встают на паузу Г7: пролом был секунды назад.
        val remaining = listOf(
            decision(IhgLegSide.LONG, 2, 98.2, t0 + 3_000L, id = "LONG-REQUOTE-L2"),
            decision(IhgLegSide.LONG, 3, 97.2, t0 + 3_000L, id = "LONG-REQUOTE-L3"),
        ).map { it.copy(riskQty = 0.1) }
        val revised = plan(longs().take(1) + remaining, t0 + 3_000L, initial, "market-2")
        approve(e, revised, t0 + 3_000L, Ihg2CampaignPhase.REQUOTE)
        e.onPrice(98.6, t0 + 4_000L)
        assertTrue("ожидался пункт Г7: ${e.state.value.brainEntryWhyL}",
            e.state.value.brainEntryWhyL.contains("устав·Г7"))
        assertTrue("ни одной новой ноги на проломе",
            e.state.value.legs.none { it.decisionId.startsWith("LONG-REQUOTE") })

        // Пауза истекла — мозг перевыпускает план (в бою — каждые 5с,
        // TTL решений 45с < паузы 60с), добор разрешён, уровни встают.
        approve(e, revised, t0 + 62_000L, Ihg2CampaignPhase.REQUOTE)
        e.onPrice(98.6, t0 + 63_000L)
        assertEquals(setOf("LONG-REQUOTE-L2", "LONG-REQUOTE-L3"),
            e.state.value.legs.filter { it.status == Ihg2LegStatus.PLACED }
                .map { it.decisionId }.toSet())
    }

    @Test
    fun `П7 закрытая рельса называет пункт устава и конкретную причину`() {
        val e = engine()
        // НЕ-hedge сетап в UNCERTAIN без окна разворота: сторона не допущена режимом.
        val shortPlan = plan(shorts().map { it.copy(setup = "BOS_RETEST") })
        approve(e, shortPlan)
        e.onPrice(100.0, t0 + 1_000L)
        val why = e.state.value.brainEntryWhyS
        assertTrue("ожидался Г0 с причиной: $why",
            why.contains("устав·Г0") && why.contains("режим"))
        assertEquals(0, e.state.value.legs.count { it.status == Ihg2LegStatus.PLACED })
    }

    @Test
    fun `П7 ловушка sweep называется пунктом устава с уровнем крыши`() {
        val e = engine()
        approve(e, plan(longs()))
        // Снос хая: крыша ЛОНГА 96.5 — все лимиты (99/98/97) выше неё.
        e.setTrapGuard(96.5, 0.0, t0)
        e.onPrice(100.0, t0 + 1_000L)
        val why = e.state.value.brainEntryWhyL
        assertTrue("ожидался Г5 с уровнем крыши: $why",
            why.contains("устав·Г5") && why.contains("96"))
        assertEquals(0, e.state.value.legs.count { it.status == Ihg2LegStatus.PLACED })
    }

    @Test
    fun `Д3 расписание опроса привязано к сетке бара и не дрейфует`() {
        val now = t0 + 123_456L
        // ТФ 15м: следующая граница 15-минутной сетки + 1с grace.
        val next15 = IhgTaskScanner.alignedBarAt(now, 15, 900_000L, true)
        assertEquals(0L, (next15 - 1_000L) % 900_000L)
        assertTrue(next15 > now && next15 - now <= 900_000L + 1_000L)
        // Кастомный редкий опрос (час) выравнивается по своей сетке.
        val nextCustom = IhgTaskScanner.alignedBarAt(now, 15, 3_600_000L, true)
        assertEquals(0L, (nextCustom - 1_000L) % 3_600_000L)
        // Сбой — короткий retry, не выравнивание.
        assertEquals(now + 15_000L, IhgTaskScanner.alignedBarAt(now, 15, 900_000L, false))
        // Дрейфа нет: результат зависит от сетки, а не от момента вызова
        // внутри периода — два вызова в одном баре дают одну границу.
        assertEquals(IhgTaskScanner.alignedBarAt(now, 15, 900_000L, true),
            IhgTaskScanner.alignedBarAt(now + 5_000L, 15, 900_000L, true))
    }

    @Test
    fun `устав §2 сторож кровотечения хеджа пишет событие после 6ч замка`() {
        val e = engine()
        approve(e, plan(longs() + shorts()))
        e.onPrice(100.0, t0 + 1_000L)
        e.onPrice(99.0, t0 + 2_000L)    // мейкер-фил LONG L1
        e.onPrice(101.0, t0 + 3_000L)   // мейкер-фил SHORT S1
        assertEquals(1, e.state.value.legs.count {
            it.side == IhgLegSide.LONG && it.status == Ihg2LegStatus.FILLED })
        assertEquals(1, e.state.value.legs.count {
            it.side == IhgLegSide.SHORT && it.status == Ihg2LegStatus.FILLED })

        // Обе стороны в рынке дольше HEDGE_BLEED_WATCH_MS — молчать запрещено.
        e.onPrice(100.0, t0 + 3_000L + IhgCharter.HEDGE_BLEED_WATCH_MS + 60_000L)
        assertTrue(e.state.value.events.any { it.contains("кровотечение хеджа") })
    }
}
