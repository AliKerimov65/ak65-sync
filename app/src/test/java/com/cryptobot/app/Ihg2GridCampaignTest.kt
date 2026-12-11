package com.cryptobot.app

import com.cryptobot.app.engine.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Многоуровневая мозг-центричная HEDGE-кампания: lineage, риск и restart.
 *  Тесты проверяют механику исполнения, а не обещают положительное ожидание. */
class Ihg2GridCampaignTest {
    private val t0 = 1_791_600_000_000L
    private val cfg = IhgConfig(
        id = "grid-campaign", symbol = "TESTUSDT", paperEquityUsdt = 10_000.0,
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
    ) = ihg2TestDecision(
        side = side, nowMs = nowMs, limitPrice = limit,
        regime = Ihg2Regime.UNCERTAIN, riskQty = 0.2, ttlMs = 300_000L,
        decisionId = id, expectedValueNet = 1.0,
        targetPrice = target, invalidationPrice = invalidation,
    ).copy(
        setup = Ihg2EntryCore.HEDGE_SETUP,
        trigger = "GRID_${index}_OF_3",
        triggerPrice = 100.0,
    )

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
    fun `R372 П6г частичные корзины один забракованный уровень не хоронит сторону`() {
        val source = plan(longs() + shorts())
        // TCN одобрил SHORT полностью и только L1 из LONG. До П6г сторона
        // LONG отзывалась ЦЕЛИКОМ (атомарность) — вечный REQUOTE-пинг-понг
        // без единого ордера (дефект Д2 аудита R371). Теперь одобренные
        // уровни живут в исходном порядке сетки.
        val partial = Ihg2CampaignPlanner.withApprovedSideBaskets(
            source, source.decisions.filter { it.side == IhgLegSide.SHORT } + longs().first(),
            cfg.leverage,
        )!!
        assertEquals(4, partial.decisions.size)
        assertEquals(1, partial.decisions.count { it.side == IhgLegSide.LONG })
        assertEquals(3, partial.decisions.count { it.side == IhgLegSide.SHORT })
        assertEquals(IhgLegSide.SHORT, partial.primary)

        assertNull("пустой допуск — отзыв плана целиком",
            Ihg2CampaignPlanner.withApprovedSideBaskets(source, emptyList(), cfg.leverage))
    }

    @Test
    fun `частичный FILLED не дублируется а оставшиеся уровни исполняются с общим TP`() {
        val e = engine()
        approve(e, plan(longs()))
        e.onPrice(100.0, t0 + 1_000L)
        assertEquals(3, e.state.value.legs.count { it.status == Ihg2LegStatus.PLACED })

        e.onPrice(99.0, t0 + 2_000L)
        assertEquals(1, e.state.value.legs.count { it.status == Ihg2LegStatus.FILLED })
        val firstId = e.state.value.legs.single { it.status == Ihg2LegStatus.FILLED }.decisionId
        e.onPrice(99.0, t0 + 3_000L)
        assertEquals(1, e.state.value.legs.count { it.status == Ihg2LegStatus.FILLED })
        assertEquals(firstId, e.state.value.legs.single { it.status == Ihg2LegStatus.FILLED }.decisionId)

        e.onPrice(98.0, t0 + 4_000L)
        assertEquals(2, e.state.value.legs.count { it.status == Ihg2LegStatus.FILLED })
        assertEquals(98.5, e.state.value.avgL, 1e-9)
        e.onPrice(97.0, t0 + 5_000L)
        assertEquals(3, e.state.value.legs.count { it.status == Ihg2LegStatus.FILLED })
        assertEquals(98.0, e.state.value.avgL, 1e-9)
        assertEquals(104.0, e.state.value.tpL, 1e-9)
        assertEquals(3, e.state.value.legs.map { it.decisionId }.distinct().size)
    }

    @Test
    fun `безопасный requote двигает только остаток и сохраняет FILLED паспорт`() {
        val e = engine()
        val initial = plan(longs())
        approve(e, initial)
        e.onPrice(100.0, t0 + 1_000L)
        e.onPrice(99.0, t0 + 2_000L)
        val filledBefore = e.state.value.legs.single { it.status == Ihg2LegStatus.FILLED }

        val remaining = listOf(
            decision(IhgLegSide.LONG, 2, 98.2, t0 + 60_000L, id = "LONG-REQUOTE-L2"),
            decision(IhgLegSide.LONG, 3, 97.2, t0 + 60_000L, id = "LONG-REQUOTE-L3"),
        ).map { it.copy(riskQty = 0.1) } // движение вверх не увеличивает номинал/убыток
        val revised = plan(longs().take(1) + remaining, t0 + 60_000L, initial, "market-2")
        approve(e, revised, t0 + 60_000L, Ihg2CampaignPhase.REQUOTE)
        e.onPrice(100.0, t0 + 61_000L)

        val filledAfter = e.state.value.legs.single { it.status == Ihg2LegStatus.FILLED }
        assertEquals(filledBefore.decisionId, filledAfter.decisionId)
        assertEquals(filledBefore.limitPrice, filledAfter.limitPrice, 1e-12)
        assertEquals(filledBefore.invalidation, filledAfter.invalidation, 1e-12)
        assertEquals(filledBefore.target, filledAfter.target, 1e-12)
        assertEquals(setOf("LONG-REQUOTE-L2", "LONG-REQUOTE-L3"),
            e.state.value.legs.filter { it.status == Ihg2LegStatus.PLACED }.map { it.decisionId }.toSet())
    }

    @Test
    fun `небезопасный requote отклоняется целиком и не отзывает прежний остаток`() {
        val e = engine()
        val initial = plan(longs())
        approve(e, initial)
        e.onPrice(100.0, t0 + 1_000L)
        e.onPrice(99.0, t0 + 2_000L)

        val widened = listOf(
            decision(IhgLegSide.LONG, 2, 98.2, t0 + 60_000L,
                invalidation = 93.0, id = "LONG-UNSAFE-L2"),
            decision(IhgLegSide.LONG, 3, 97.2, t0 + 60_000L,
                invalidation = 93.0, id = "LONG-UNSAFE-L3"),
        )
        val revised = plan(longs().take(1) + widened, t0 + 60_000L, initial, "market-2")
        approve(e, revised, t0 + 60_000L, Ihg2CampaignPhase.REQUOTE)
        e.onPrice(100.0, t0 + 61_000L)

        assertEquals(initial.decisions.map { it.decisionId }.toSet(),
            e.state.value.activeCampaignPlan!!.decisions.map { it.decisionId }.toSet())
        val filledId = e.state.value.legs.single { it.status == Ihg2LegStatus.FILLED }.decisionId
        assertEquals(initial.decisions.filter { it.decisionId != filledId }.map { it.decisionId }.toSet(),
            e.state.value.legs.filter { it.status == Ihg2LegStatus.PLACED }.map { it.decisionId }.toSet())
    }

    @Test
    fun `restart сохраняет план фазу lineage и не создает дубли уровней`() {
        val e = engine()
        val initial = plan(longs())
        approve(e, initial)
        e.onPrice(100.0, t0 + 1_000L)
        val snapshot = ihg2StateFromJson(ihg2StateToJson(e.state.value, t0 + 2_000L))!!
        assertEquals(initial.planId, snapshot.activeCampaignPlan!!.planId)
        assertEquals(initial.decisions, snapshot.activeCampaignPlan!!.decisions)
        assertEquals(Ihg2CampaignPhase.PLAN_LONG, snapshot.campaignPhase)

        val restored = engine()
        assertTrue(restored.restoreState(snapshot))
        restored.activate()
        restored.onPrice(100.0, t0 + 3_000L)
        assertEquals(3, restored.state.value.legs.size)
        assertEquals(3, restored.state.value.legs.map { it.decisionId }.distinct().size)
        assertEquals(initial.planId, restored.state.value.activeCampaignPlan!!.planId)
    }

    @Test
    fun `legacy snapshot не получает автоматически одобренную кампанию`() {
        val e = engine()
        approve(e, plan(longs()))
        val json = JSONObject(ihg2StateToJson(e.state.value, t0 + 1_000L))
        json.remove("campPlan")
        json.remove("campPhase")
        json.remove("campNext")
        val legacy = ihg2StateFromJson(json.toString())!!
        assertNull(legacy.activeCampaignPlan)
        assertEquals(Ihg2CampaignPhase.PROTECT, legacy.campaignPhase)
        assertEquals("жду первый план мозга", legacy.campaignNextAction)

        val restored = engine()
        assertTrue(restored.restoreState(legacy))
        restored.onPrice(100.0, t0 + 2_000L)
        assertTrue(restored.state.value.legs.isEmpty())
    }

    @Test
    fun `hard pause очищает кампанию но не трогает safety команды`() {
        val campaign = Ihg2Cmd.SetCampaignPlan(plan(longs()), Ihg2CampaignPhase.PLAN_LONG,
            "жду уровни", "план")
        val pause = Ihg2Cmd.PauseSide(IhgLegSide.LONG, true, "safety")
        val input = IhgRiskInput(
            liveMode = false, modelValidated = false, equity = 1_000.0,
            dailyNetPnl = -100.0, dailyLossPct = 5.0,
            campaignNet = 0.0, campaignLossLimitPct = 10.0,
            usedMargin = 0.0, availableMargin = 1_000.0, marginCapPct = 30.0,
            featureAgeMs = 0L, candleCount = 36, s7Shield = false,
        )
        val enforced = IhgRiskGovernor.enforce(listOf(campaign, pause), input)
        val blocked = enforced.filterIsInstance<Ihg2Cmd.SetCampaignPlan>().single()
        assertNull(blocked.plan)
        assertEquals(Ihg2CampaignPhase.PROTECT, blocked.phase)
        assertTrue(enforced.any { it == pause })
    }

    @Test
    fun `NeuralCenter не переоценивает FILLED паспорт и сохраняет requote остатка`() {
        val center = IhgNeuralCenter(java.nio.file.Files.createTempDirectory(
            "ihg-filled-lineage").toFile())
        val legacy = IhgConfig(id = cfg.id, symbol = cfg.symbol, paperMode = true)
        val filled = decision(IhgLegSide.LONG, 1, 99.0, t0).copy(expiresAtMs = t0 - 1L)
        val fresh = decision(IhgLegSide.LONG, 2, 98.0, t0, id = "PENDING-FRESH")
            .copy(riskQty = 1.0)
        val source = plan(listOf(filled, fresh), t0)
        val leg = Ihg2Leg(id = 1L, side = IhgLegSide.LONG, status = Ihg2LegStatus.FILLED,
            limitPrice = filled.limitPrice, qty = filled.riskQty, fillPrice = filled.limitPrice,
            decisionId = filled.decisionId)
        val st = market().copy(id = cfg.id, running = true, legs = listOf(leg),
            qtyL = leg.qty, avgL = leg.fillPrice)

        val commands = center.orchestrate(legacy, st, listOf(
            Ihg2Cmd.SetCampaignPlan(source, Ihg2CampaignPhase.REQUOTE,
                "requote остатка", "тест FILLED lineage")), t0)
        val sanitized = commands.filterIsInstance<Ihg2Cmd.SetCampaignPlan>().single().plan!!
        assertEquals(setOf(filled.decisionId, fresh.decisionId),
            sanitized.decisions.map { it.decisionId }.toSet())
        assertEquals(filled, sanitized.decisions.single { it.decisionId == filled.decisionId })
        val events = center.exportJsonl(cfg.id, cfg.symbol).lineSequence()
            .filter { it.isNotBlank() }
            .map { IhgLedgerEvent.fromJson(JSONObject(it)) }
            .toList()
        val filledEvents = events.filter { it.decisionId == filled.decisionId }
        assertTrue(filledEvents.isNotEmpty())
        assertTrue(filledEvents.all { event ->
            when (event.type) {
                IhgLedgerTypes.MODEL_OUTPUT -> event.eventId.startsWith("exit-output:") &&
                    event.payload.optString("purpose") == "EXIT"
                IhgLedgerTypes.DECISION -> event.eventId.startsWith("exit-decision:") &&
                    event.payload.optString("verdict") == "HOLD"
                else -> false
            }
        })
        val freshEvents = events.filter { it.decisionId == fresh.decisionId }
        assertTrue(freshEvents.any { it.type == IhgLedgerTypes.CANDIDATE })
        assertTrue(freshEvents.any { it.type == IhgLedgerTypes.FEATURES })
    }

    @Test
    fun `TCN не может увеличить количество или риск безопасного requote`() {
        val e = engine()
        val initial = plan(longs())
        approve(e, initial)
        e.onPrice(100.0, t0 + 1_000L)
        e.onPrice(99.0, t0 + 2_000L)
        val filledId = e.state.value.legs.single { it.status == Ihg2LegStatus.FILLED }.decisionId
        val enlarged = initial.decisions.filter { it.decisionId != filledId }.map { old ->
            old.copy(decisionId = "TCN-ENLARGED-${old.trigger}", riskQty = old.riskQty * 1.25,
                expectedValueNet = old.expectedValueNet * 1.25,
                estimatedCosts = old.estimatedCosts * 1.25)
        }
        val revised = plan(initial.decisions.filter { it.decisionId == filledId } + enlarged,
            t0 + 60_000L, initial, "market-2")
        approve(e, revised, t0 + 60_000L, Ihg2CampaignPhase.REQUOTE)
        e.onPrice(100.0, t0 + 61_000L)

        assertEquals(initial.decisions.map { it.decisionId }.toSet(),
            e.state.value.activeCampaignPlan!!.decisions.map { it.decisionId }.toSet())
        assertEquals(initial.decisions.filter { it.decisionId != filledId }.map { it.decisionId }.toSet(),
            e.state.value.legs.filter { it.status == Ihg2LegStatus.PLACED }.map { it.decisionId }.toSet())
    }

    @Test
    fun `до первого FILLED мозг держит уровни внутри шага и переякоривает только после ухода`() {
        val initialState = market()
        val brain = Ihg2Brain(cfg)
        val initial = brain.evaluate(initialState, 0, 0, t0)
            .filterIsInstance<Ihg2Cmd.SetCampaignPlan>().single().plan!!
        val oldLong = initial.decisions.filter { it.side == IhgLegSide.LONG }
        val reference = oldLong.first().triggerPrice
        val step = oldLong.map { it.limitPrice }.sorted().zipWithNext()
            .map { (a, b) -> b - a }.filter { it > 0.0 }.min()

        val smallNow = t0 + 60_000L
        val smallPrice = reference + step * 0.5
        val smallState = initialState.copy(
            fastCandles = initialState.fastCandles + com.cryptobot.app.data.Candle(
                smallNow, smallPrice, smallPrice + 0.1, smallPrice - 0.1, smallPrice, 100.0),
            lastPrice = smallPrice,
        )
        val small = brain.evaluate(smallState, 0, 0, smallNow)
            .filterIsInstance<Ihg2Cmd.SetCampaignPlan>().single().plan!!
        assertEquals(oldLong, small.decisions.filter { it.side == IhgLegSide.LONG })
        assertEquals(initial.planId, small.planId)
        assertEquals(0, small.reanchorCount)

        val largeBrain = Ihg2Brain(cfg)
        val largeInitial = largeBrain.evaluate(initialState, 0, 0, t0)
            .filterIsInstance<Ihg2Cmd.SetCampaignPlan>().single().plan!!
        val largePrice = reference + step * 1.2
        val largeState = initialState.copy(
            fastCandles = initialState.fastCandles + com.cryptobot.app.data.Candle(
                smallNow, largePrice, largePrice + 0.1, largePrice - 0.1, largePrice, 100.0),
            lastPrice = largePrice,
        )
        val large = largeBrain.evaluate(largeState, 0, 0, smallNow)
            .filterIsInstance<Ihg2Cmd.SetCampaignPlan>().single().plan!!
        assertEquals(largeInitial.planId, large.planId)
        assertEquals(1, large.reanchorCount)
        assertEquals(smallNow, large.lastReanchorMs)
        assertNotEquals(oldLong.map { it.decisionId }.toSet(),
            large.decisions.filter { it.side == IhgLegSide.LONG }.map { it.decisionId }.toSet())
    }

    @Test
    fun `пятая перестановка пустой сетки запрещена лимитом кампании`() {
        val brain = Ihg2Brain(cfg)
        val initialState = market()
        var current = brain.evaluate(initialState, 0, 0, t0)
            .filterIsInstance<Ihg2Cmd.SetCampaignPlan>().single().plan!!
        val planId = current.planId
        val oldLong = current.decisions.filter { it.side == IhgLegSide.LONG }
        val reference = oldLong.first().triggerPrice
        val step = oldLong.map { it.limitPrice }.sorted().zipWithNext()
            .map { (a, b) -> b - a }.filter { it > 0.0 }.min()
        var state = initialState
        var now = t0

        repeat(Ihg2Brain.MAX_GRID_REANCHORS) { index ->
            now += 30_000L
            val price = reference + step * 1.2 * (index + 1)
            state = state.copy(
                fastCandles = state.fastCandles + com.cryptobot.app.data.Candle(
                    now, price, price + 0.1, price - 0.1, price, 100.0),
                lastPrice = price,
            )
            current = brain.evaluate(state, 0, 0, now)
                .filterIsInstance<Ihg2Cmd.SetCampaignPlan>().single().plan!!
            assertEquals(planId, current.planId)
            assertEquals(index + 1, current.reanchorCount)
            assertEquals(now, current.lastReanchorMs)
        }

        val beforeFifth = current
        now += 30_000L
        val fifthPrice = reference + step * 1.2 * (Ihg2Brain.MAX_GRID_REANCHORS + 1)
        state = state.copy(
            fastCandles = state.fastCandles + com.cryptobot.app.data.Candle(
                now, fifthPrice, fifthPrice + 0.1, fifthPrice - 0.1, fifthPrice, 100.0),
            lastPrice = fifthPrice,
        )
        val fifth = brain.evaluate(state, 0, 0, now)
            .filterIsInstance<Ihg2Cmd.SetCampaignPlan>().single().plan!!
        assertEquals(planId, fifth.planId)
        assertEquals(Ihg2Brain.MAX_GRID_REANCHORS, fifth.reanchorCount)
        assertEquals(beforeFifth.lastReanchorMs, fifth.lastReanchorMs)
        assertEquals(beforeFifth.decisions.filter { it.side == IhgLegSide.LONG },
            fifth.decisions.filter { it.side == IhgLegSide.LONG })
        assertTrue(fifth.why.contains("лимит ${Ihg2Brain.MAX_GRID_REANCHORS} reanchor исчерпан"))
    }

    @Test
    fun `после частичного FILLED мозг соблюдает dwell и пересчитывает только остаток`() {
        val brain = Ihg2Brain(cfg)
        val e = engine()
        val initialCommands = brain.evaluate(market(), 0, 0, t0)
        val initial = initialCommands.filterIsInstance<Ihg2Cmd.SetCampaignPlan>().single().plan!!
        e.applyBrain(initialCommands, t0)
        e.onPrice(market().lastPrice, t0 + 1_000L)
        val nearest = initial.decisions.filter { it.side == IhgLegSide.LONG }.maxBy { it.limitPrice }
        e.onPrice(nearest.limitPrice, t0 + 2_000L)
        val filled = e.state.value.legs.single { it.status == Ihg2LegStatus.FILLED }
        assertEquals(nearest.decisionId, filled.decisionId)

        val earlyNow = t0 + 5 * 60_000L
        val earlyState = e.state.value.copy(
            fastCandles = e.state.value.fastCandles + com.cryptobot.app.data.Candle(
                earlyNow, nearest.limitPrice, nearest.limitPrice + 0.1,
                nearest.limitPrice - 0.1, nearest.limitPrice, 100.0),
            lastPrice = nearest.limitPrice,
        )
        val early = brain.evaluate(earlyState, 0, 0, earlyNow)
            .filterIsInstance<Ihg2Cmd.SetCampaignPlan>().single().plan!!
        assertEquals(initial.decisions.filter { it.side == IhgLegSide.LONG },
            early.decisions.filter { it.side == IhgLegSide.LONG })
        assertEquals(initial.planId, early.planId)
        assertEquals(0, early.reanchorCount)

        val dueNow = t0 + 16 * 60_000L
        val duePrice = nearest.limitPrice - 0.2
        val dueState = earlyState.copy(
            fastCandles = earlyState.fastCandles + com.cryptobot.app.data.Candle(
                dueNow, duePrice, duePrice + 0.1, duePrice - 0.1, duePrice, 100.0),
            lastPrice = duePrice,
        )
        val revised = brain.evaluate(dueState, 0, 0, dueNow)
            .filterIsInstance<Ihg2Cmd.SetCampaignPlan>().single().plan!!
        val long = revised.decisions.filter { it.side == IhgLegSide.LONG }
        assertEquals(initial.planId, revised.planId)
        assertEquals(1, revised.reanchorCount)
        assertEquals(dueNow, revised.lastReanchorMs)
        val persisted = ihg2CampaignPlanFromJson(ihg2CampaignPlanToJson(revised))!!
        assertEquals(1, persisted.reanchorCount)
        assertEquals(dueNow, persisted.lastReanchorMs)
        assertEquals(initial.decisions.count { it.side == IhgLegSide.LONG }, long.size)
        assertEquals(1, long.count { it.decisionId == filled.decisionId })
        val oldRemainder = initial.decisions.filter {
            it.side == IhgLegSide.LONG && it.decisionId != filled.decisionId
        }
        val newRemainder = long.filter { it.decisionId != filled.decisionId }
        assertEquals(oldRemainder.size, newRemainder.size)
        assertTrue(newRemainder.none { fresh -> oldRemainder.any { it.decisionId == fresh.decisionId } })
        assertTrue(newRemainder.all {
            it.invalidation == nearest.invalidation && it.target == nearest.target
        })

        approve(e, revised, dueNow, Ihg2CampaignPhase.REQUOTE)
        e.onPrice(duePrice, dueNow + 1_000L)
        assertEquals(filled.decisionId,
            e.state.value.legs.single { it.status == Ihg2LegStatus.FILLED }.decisionId)
        assertEquals(newRemainder.map { it.decisionId }.toSet(),
            e.state.value.legs.filter { it.status == Ihg2LegStatus.PLACED && it.side == IhgLegSide.LONG }
                .map { it.decisionId }.toSet())
    }
}
