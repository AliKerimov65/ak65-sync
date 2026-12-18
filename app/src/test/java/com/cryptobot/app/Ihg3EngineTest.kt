package com.cryptobot.app

import com.cryptobot.app.bybit.bybitFiniteDouble
import com.cryptobot.app.data.Candle
import com.cryptobot.app.engine.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class Ihg3EngineTest {
    private val t0 = 1_800_000_000_000L
    private val config = Ihg3Config("b", "BTCUSDT", paperEquityUsdt = 1000.0)
    private val rules = Ihg3Rules(tickSize = 0.01, qtyStep = 0.001, minQty = 0.001, minNotional = 5.0)

    /** trend: true рост, false падение, null чередующийся диапазон. */
    private fun candles(now: Long, interval: Long, trend: Boolean? = true, count: Int = 80): List<Candle> =
        (0 until count).map { i ->
            val close = when (trend) {
                true -> 70.0 + i * 0.4
                false -> 130.0 - i * 0.4
                null -> 100.0 + if (i % 2 == 0) 0.1 else -0.1
            }
            Candle(now - (count - i) * interval, close - 0.2, close + 0.8, close - 0.8, close, 1000.0)
        }

    private fun snap(price: Double, now: Long, trend: Boolean? = true,
        funding: Double = 0.0, nextFunding: Long = 0L) = Ihg3Snapshot(
        botId = "b", symbol = "BTCUSDT", price = price, priceAtMs = now,
        fundingRate8h = funding, nextFundingMs = nextFunding, turnover24h = 100_000_000.0,
        bid = price - 0.01, ask = price + 0.01, bookDepthUsdt = 2_000_000.0, bookAtMs = now,
        candles1m = candles(now, 60_000L, trend), candles15m = candles(now, 900_000L, trend),
        candles1h = candles(now, 3_600_000L, trend), candles4h = candles(now, 14_400_000L, trend),
    )

    private fun startedEngine(trend: Boolean? = true, cfg: Ihg3Config = config): Ihg3Engine =
        Ihg3Engine(cfg, rules).also {
            it.start()
            it.onSnapshot(snap(100.0, t0, trend), t0)
        }

    private fun openLeg(side: Ihg3Side, price: Double = 99.0, qty: Double = 1.0) = Ihg3Leg(
        id = "${side.name}-1", cycleId = "1", side = side, level = 0, generation = 1,
        qty = qty, limitPrice = price, status = Ihg3LegStatus.FILLED, createdMs = t0,
        fillPrice = price, filledMs = t0, entryFee = 0.02,
    )

    @Test
    fun `AdvisorGate выделяет направление и не называет недостаток данных диапазоном`() {
        val long = AdvisorSignalEngine.evaluate(candles(t0, 3_600_000L, true))
        val short = AdvisorSignalEngine.evaluate(candles(t0, 3_600_000L, false))
        assertEquals(6, long.score)
        assertEquals(Ihg3Direction.LONG, long.direction)
        assertTrue(long.adx >= 25)
        assertEquals(-6, short.score)
        assertEquals(Ihg3Direction.SHORT, short.direction)
        assertFalse(AdvisorSignalEngine.evaluate(candles(t0, 3_600_000L, true, count = 20)).ready)
        assertEquals(Ihg3Governor.TRANSITION, Ihg3PositionGovernor.resolve(
            snap(100.0, t0).copy(candles1h = candles(t0, 3_600_000L, true, count = 20)), t0))
    }

    @Test
    fun `три ноги имеют TP на один шаг и рассчитанный риск`() {
        val qty = Ihg3Grid.qty(100.0, 1.0, 1000.0, config, rules)
        val legs = Ihg3Grid.plan("b", "1", Ihg3Side.LONG, 100.0, 1.0, qty, 1, t0, rules)
        assertEquals(3, legs.size)
        assertEquals(99.0, legs[0].limitPrice, 1e-9)
        assertEquals(100.0, legs[0].tpPrice, 1e-9)
        assertEquals(97.0, legs[2].limitPrice, 1e-9)
        assertEquals(98.0, legs[2].tpPrice, 1e-9)
        assertEquals(96.5, Ihg3Grid.disaster(Ihg3Side.LONG, 100.0, 1.0), 1e-9)
        val gridRisk = 1000.0 * config.campaignRiskPct / 100.0 * (1.0 - config.runnerRiskShare)
        assertTrue(Ihg3Grid.maxPlannedLoss(100.0, 1.0, qty) <= gridRisk)
    }

    @Test
    fun `сильный LONG сразу ставит только LONG сетку с фиксированной границей`() {
        val engine = startedEngine(true)
        val state = engine.state.value
        assertEquals(Ihg3Governor.TREND_LONG, state.governor)
        assertEquals(3, state.legs.count { it.side == Ihg3Side.LONG && it.activeEntry })
        assertEquals(0, state.legs.count { it.side == Ihg3Side.SHORT && it.activeEntry })
        assertEquals(100.0, state.anchorL, 1e-9)
        assertEquals(97.2, state.disasterL, 1e-9)
        assertEquals(0.8, state.anchorL - state.legs.filter { it.side == Ihg3Side.LONG }.maxOf { it.limitPrice }, 1e-9)
    }

    @Test
    fun `без сильного направления выставляются обе стороны от общего якоря`() {
        val engine = startedEngine(null)
        val state = engine.state.value
        assertEquals(Ihg3Governor.RANGE_CONFIRMED, state.governor)
        assertEquals(3, state.legs.count { it.side == Ihg3Side.LONG && it.activeEntry })
        assertEquals(3, state.legs.count { it.side == Ihg3Side.SHORT && it.activeEntry })
        assertEquals(state.anchorL, state.anchorS, 1e-9)
        assertEquals(0.0, state.qty(Ihg3Side.LONG), 1e-12)
        assertEquals(0.0, state.qty(Ihg3Side.SHORT), 1e-12)
    }

    @Test
    fun `grid нога закрывается на один шаг с положительным нетто`() {
        val engine = startedEngine(null)
        val leg = engine.state.value.legs.single { it.side == Ihg3Side.LONG && it.level == 0 }
        engine.onSnapshot(snap(leg.limitPrice, t0 + 5_000, null), t0 + 5_000)
        assertEquals(1, engine.state.value.openLegs(Ihg3Side.LONG).size)
        assertEquals(leg.tpPrice, engine.state.value.openLegs(Ihg3Side.LONG).single().tpPrice, 1e-9)
        engine.onSnapshot(snap(leg.tpPrice, t0 + 10_000, null), t0 + 10_000)
        val state = engine.state.value
        assertEquals(0.0, state.qty(Ihg3Side.LONG), 1e-12)
        assertEquals(1, state.recentRounds.size)
        assertEquals("GRID_TP_L1", state.recentRounds.single().reason)
        assertTrue(state.recentRounds.single().netPnl > 0)
        assertTrue(state.recentRounds.single().riskUsdt > 0)
        assertTrue(state.recentRounds.single().mfeUsdt > 0)
        assertTrue(state.recentRounds.single().openedMs > 0)
        assertEquals("GRID", state.recentRounds.single().component)
        assertEquals(1, state.dayDeals)
    }

    @Test
    fun `PostOnly не получает taker fill при рыночном с рождения входе`() {
        val engine = startedEngine(null)
        engine.onSnapshot(snap(98.6, t0 + 5_000, null), t0 + 5_000)
        val state = engine.state.value
        assertEquals(0.0, state.qty(Ihg3Side.LONG), 1e-12)
        assertTrue(state.riskBlocks.any { it.contains("POSTONLY") })
        assertTrue(state.legs.filter { it.side == Ihg3Side.LONG && it.level == 0 }
            .all { it.status == Ihg3LegStatus.CANCELLED })
    }

    @Test
    fun `граница закрывает grid до fills и вооружает только подтверждённый runner`() {
        val engine = startedEngine(null)
        val short = engine.state.value.legs.single { it.side == Ihg3Side.SHORT && it.level == 0 }
        engine.onSnapshot(snap(short.limitPrice, t0 + 5_000, null), t0 + 5_000)
        assertEquals(1, engine.state.value.openLegs(Ihg3Side.SHORT).size)
        engine.onSnapshot(snap(103.0, t0 + 10_000, true), t0 + 10_000)
        val state = engine.state.value
        assertEquals(0.0, state.qty(Ihg3Side.SHORT), 1e-12)
        assertTrue(state.recentRounds.any { it.reason == "GRID_BOUNDARY" && it.netPnl < 0 })
        assertEquals(Ihg3Side.LONG, state.runner?.side)
        assertEquals(Ihg3RunnerStatus.WAIT_CLOSE, state.runner?.status)
        assertTrue(state.legs.filter { it.level < 3 && it.activeEntry }.isEmpty())
    }

    @Test
    fun `runner открывается после retest и переводит стоп в BE и trailing`() {
        val engine = startedEngine(null)
        val short = engine.state.value.legs.single { it.side == Ihg3Side.SHORT && it.level == 0 }
        engine.onSnapshot(snap(short.limitPrice, t0 + 5_000, null), t0 + 5_000)
        engine.onSnapshot(snap(103.0, t0 + 10_000, true), t0 + 10_000)
        val boundary = engine.state.value.runner!!.boundary

        val breakout15 = candles(t0 + 15_000, 900_000L, true).dropLast(1) +
            Candle(t0 + 15_000 - 900_000L, 102.9, 103.4, 102.8, 103.2, 2000.0)
        val retest1m = candles(t0 + 15_000, 60_000L, true).dropLast(1) +
            Candle(t0 + 15_000 - 60_000L, 103.1, 103.2, boundary - 0.1, 103.1, 2000.0)
        engine.onSnapshot(snap(103.1, t0 + 15_000, true).copy(
            candles15m = breakout15, candles1m = retest1m), t0 + 15_000)
        val opened = engine.state.value.runner
        assertEquals(Ihg3RunnerStatus.OPEN, opened?.status)
        assertTrue(engine.state.value.openLegs(Ihg3Side.LONG).any { it.level == 3 })
        val initialStop = opened!!.stopPrice

        engine.onSnapshot(snap(104.0, t0 + 20_000, true), t0 + 20_000)
        val be = engine.state.value.runner!!
        assertTrue(be.stopPrice > initialStop)
        engine.onSnapshot(snap(105.0, t0 + 25_000, true), t0 + 25_000)
        assertTrue(engine.state.value.runner!!.stopPrice > be.stopPrice)
    }

    @Test
    fun `restore сохраняет runner и не достраивает fills по одному ticker`() {
        val engine = startedEngine(null)
        val leg = engine.state.value.legs.single { it.side == Ihg3Side.LONG && it.level == 0 }
        engine.onSnapshot(snap(leg.limitPrice, t0 + 5_000, null), t0 + 5_000)
        val before = engine.state.value.copy(
            runner = Ihg3Runner(Ihg3Side.SHORT, "9", Ihg3RunnerStatus.WAIT_RETEST, 96.5, 0.8, createdMs = t0))
        val recovered = Ihg3Engine(config, rules, ihg3StateFromJson(ihg3StateToJson(before)))
        assertEquals(before.runner, recovered.state.value.runner)
        val next = engine.state.value.legs.single { it.side == Ihg3Side.LONG && it.level == 1 }
        recovered.onSnapshot(snap(next.limitPrice, t0 + 10_000, null), t0 + 10_000)
        assertEquals(1, recovered.state.value.openLegs(Ihg3Side.LONG).size)
        assertTrue(recovered.state.value.riskBlocks.any { it.contains("RESTORE") })
    }

    @Test
    fun `legacy состояние не принимается и не переносит риск`() {
        val old = Ihg3State(botId = "b", symbol = "BTCUSDT", equity = 999.0,
            algorithm = "OLD", legs = listOf(openLeg(Ihg3Side.LONG)))
        val engine = Ihg3Engine(config, rules, old)
        assertEquals(config.paperEquityUsdt, engine.state.value.equity, 1e-12)
        assertTrue(engine.state.value.legs.isEmpty())
        assertTrue(engine.state.value.migrationNote.contains("чистая SIM-эпоха"))
    }

    @Test
    fun `funding учитывается один раз и не двигает grid TP`() {
        val engine = startedEngine(null)
        val leg = engine.state.value.legs.single { it.side == Ihg3Side.LONG && it.level == 0 }
        engine.onSnapshot(snap(leg.limitPrice, t0 + 5_000, null), t0 + 5_000)
        val tp = engine.state.value.openLegs(Ihg3Side.LONG).single().tpPrice
        engine.onSnapshot(snap(leg.limitPrice, t0 + 10_000, null,
            funding = 0.001, nextFunding = t0 + 10_000), t0 + 10_000)
        val state = engine.state.value
        assertTrue(state.fundingL < 0)
        assertEquals(state.fundingL, state.fundingPnl, 1e-12)
        assertEquals(tp, state.openLegs(Ihg3Side.LONG).single().tpPrice, 1e-12)
        engine.onSnapshot(snap(leg.limitPrice, t0 + 15_000, null,
            funding = 0.001, nextFunding = t0 + 10_000), t0 + 15_000)
        assertEquals(state.fundingPnl, engine.state.value.fundingPnl, 1e-12)
    }

    @Test
    fun `тайм стоп закрывает grid без runner`() {
        val engine = startedEngine(null)
        val leg = engine.state.value.legs.single { it.side == Ihg3Side.LONG && it.level == 0 }
        engine.onSnapshot(snap(leg.limitPrice, t0 + 5_000, null), t0 + 5_000)
        val now = t0 + 25 * 3_600_000L
        engine.onSnapshot(snap(leg.limitPrice, now, null), now)
        assertEquals(0.0, engine.state.value.qty(Ihg3Side.LONG), 1e-12)
        assertNull(engine.state.value.runner)
        assertTrue(engine.state.value.recentRounds.any { it.reason == "GRID_TIMEOUT" })
    }

    @Test
    fun `новое состояние сериализуется без потери эпохи и событий`() {
        val rounds = List(90) { Ihg3Round("grid-$it", Ihg3Side.LONG, 100.0, t0 + it, 1.0) }
        val events = List(90) { Ihg3TradeEvent("e$it", Ihg3Side.LONG, Ihg3TradeEventType.ADD, 99.0, 1.0, t0 + it) }
        val state = Ihg3State(botId = "b", symbol = "BTCUSDT", equity = 1000.0,
            recentRounds = rounds, tradeEvents = events, advisorScore = 5, advisorAdx = 42.0)
        val restored = ihg3StateFromJson(ihg3StateToJson(state))
        assertEquals(IHG3_ALGORITHM, restored.algorithm)
        assertEquals(90, restored.recentRounds.size)
        assertEquals(90, restored.tradeEvents.size)
        assertEquals(5, restored.advisorScore)
    }

    @Test
    fun `NaN funding не отравляет состояние и сохранение`() {
        assertEquals(0.0, bybitFiniteDouble("NaN"), 0.0)
        assertEquals(0.0, bybitFiniteDouble("Infinity"), 0.0)
        assertEquals(0.002, bybitFiniteDouble("0.002"), 0.0)
        listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY).forEach { invalid ->
            val engine = startedEngine(null)
            val before = engine.state.value
            engine.onSnapshot(snap(100.0, t0 + 5_000, null,
                funding = invalid, nextFunding = t0 + 5_000), t0 + 5_000)
            assertEquals(before.equity, engine.state.value.equity, 0.0)
            assertTrue(engine.state.value.tickError.contains("NaN/Infinity"))
            assertTrue(ihg3StateToJson(engine.state.value).isNotBlank())
        }
    }

    @Test
    fun `параметры не сбрасывают живое состояние а уровни всегда три`() {
        val engine = startedEngine(null)
        val before = engine.state.value
        engine.updateConfig(config.copy(levels = 8, stepAtrMult = 2.0, maxCycleHours = 12))
        assertEquals(before, engine.state.value)
        assertEquals(3, engine.config.levels)
        assertEquals(2.0, engine.config.stepAtrMult, 1e-12)
        assertEquals(12, engine.config.maxCycleHours)
    }

    @Test
    fun `актуальные настройки Bounded Grid сохраняются при создании и обновлении`() {
        val custom = config.copy(
            leverage = 7, levels = 8, legEquityPct = 9.0, campaignRiskPct = 0.8,
            runnerRiskShare = 0.4, stepAtrMult = 0.7, stopAtrMult = 1.8, tpAtrMult = 1.2,
            maxCycleHours = 36, dailyLossPct = 1.5, grossMarginPct = 40.0, symbolMarginPct = 25.0,
        )
        val actual = boundedIhgConfig(custom)
        assertEquals(IHG3_ALGORITHM, actual.algorithm)
        assertTrue(actual.paperMode)
        assertEquals(3, actual.levels)
        assertEquals(0.25, actual.legEquityPct, 1e-12)
        assertEquals(7, actual.leverage)
        assertEquals(0.8, actual.campaignRiskPct, 1e-12)
        assertEquals(0.4, actual.runnerRiskShare, 1e-12)
        assertEquals(0.7, actual.stepAtrMult, 1e-12)
        assertEquals(1.8, actual.stopAtrMult, 1e-12)
        assertEquals(1.2, actual.tpAtrMult, 1e-12)
        assertEquals(36, actual.maxCycleHours)
        assertEquals(1.5, actual.dailyLossPct, 1e-12)
        assertEquals(40.0, actual.grossMarginPct, 1e-12)
        assertEquals(25.0, actual.symbolMarginPct, 1e-12)
    }

    @Test
    fun `только legacy миграция сбрасывает параметры к доктрине 3 плюс 1`() {
        val legacy = config.copy(
            paperEquityUsdt = 2500.0, leverage = 20, levels = 8, legEquityPct = 5.0,
            campaignRiskPct = 1.5, runnerRiskShare = 0.5, stepAtrMult = 3.0,
            dailyLossPct = 20.0, algorithm = "OLD",
        )
        val actual = boundedIhgConfig(legacy, resetParameters = true)
        assertEquals(2500.0, actual.paperEquityUsdt, 1e-12)
        assertEquals(IHG3_ALGORITHM, actual.algorithm)
        assertEquals(5, actual.leverage)
        assertEquals(3, actual.levels)
        assertEquals(0.25, actual.campaignRiskPct, 1e-12)
        assertEquals(0.30, actual.runnerRiskShare, 1e-12)
        assertEquals(0.5, actual.stepAtrMult, 1e-12)
        assertEquals(1.0, actual.dailyLossPct, 1e-12)
    }

    @Test
    fun `целевой чистый TP достигается каждой ногой и прозрачно проверяется по риску`() {
        val cfg = config.copy(campaignRiskPct = 50.0, gridTargetNetTpUsdt = 5.0)
        val sizing = Ihg3Grid.sizing(100.0, 1.0, 1000.0, cfg, rules)
        assertTrue(sizing.targetQty > 0)
        assertTrue(sizing.targetFitsRisk)
        assertEquals(sizing.targetQty, sizing.qty, 1e-12)
        Ihg3Side.entries.forEach { side ->
            val legs = Ihg3Grid.plan("b", "target", side, 100.0, 1.0, sizing.qty, 1, t0, rules)
            assertEquals(3, legs.size)
            legs.forEach { leg ->
                assertTrue(Ihg3Grid.economicRoundNet(side, leg.limitPrice, leg.tpPrice, leg.qty) >= 5.0 - 1e-9)
            }
        }
        assertTrue(sizing.requiredGridRisk <= sizing.gridRiskBudget)
        assertTrue(sizing.requiredCampaignRiskPct > 0)
    }

    @Test
    fun `недостижимый целевой TP запрещает цикл вместо скрытого уменьшения ноги`() {
        val cfg = config.copy(gridTargetNetTpUsdt = 5.0)
        val sizing = Ihg3Grid.sizing(100.0, 1.0, 1000.0, cfg, rules)
        assertFalse(sizing.targetFitsRisk)
        assertTrue(sizing.requiredGridRisk > sizing.gridRiskBudget)
        val engine = startedEngine(null, cfg)
        assertTrue(engine.state.value.legs.none { it.activeEntry || it.openPosition })
        val block = engine.state.value.riskBlocks.single()
        assertTrue(block.contains("TARGET_TP"))
        assertTrue(block.contains("увеличь R или уменьши целевой TP"))
    }

    @Test
    fun `плечо не обрезано внутренним потолком и сверяется с правилом Bybit`() {
        val cfg = config.copy(leverage = 100, campaignRiskPct = 20.0, gridTargetNetTpUsdt = 25.0).normalized()
        assertEquals(100, cfg.leverage)
        assertEquals(20.0, cfg.campaignRiskPct, 1e-12)
        val restored = ihg3ConfigFromJson(ihg3ConfigToJson(cfg))
        assertEquals(100, restored.leverage)
        assertEquals(25.0, restored.gridTargetNetTpUsdt, 1e-12)
        assertNull(ihgLeverageError(100, 100))
        assertNotNull(ihgLeverageError(101, 100))
        assertNotNull(ihgLeverageError(10, null))
    }

    @Test
    fun `база сценариев и числовая схема остаются исполняемыми`() {
        assertEquals(14, Ihg3ScenarioLibrary.templates.size)
        assertTrue(Ihg3ScenarioLibrary.templates.all { it.title.isNotBlank() && it.checklist.size >= 3 })
        assertThrows(IllegalArgumentException::class.java) { ihg3StateFromJson("{\"schema\":99}") }
        assertThrows(IllegalArgumentException::class.java) {
            ihg3StateFromJson(JSONObject(ihg3StateToJson(Ihg3State(botId = "b", symbol = "BTCUSDT", equity = 1000.0)))
                .apply { put("schema", 1) }.toString())
        }
    }
}
