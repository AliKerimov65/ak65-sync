package com.cryptobot.app

import com.cryptobot.app.bybit.bybitFiniteDouble
import com.cryptobot.app.data.Candle
import com.cryptobot.app.engine.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class Ihg3EngineTest {
    private val t0 = 1_800_000_000_000L
    private val config = Ihg3Config("b", "BTCUSDT", paperEquityUsdt = 1000.0,
        leverage = 5, levels = 4, legEquityPct = 1.5, stepAtrMult = 1.0,
        stopAtrMult = 1.5, maxCycleHours = 24)
    private val rules = Ihg3Rules(tickSize = 0.01, qtyStep = 0.001, minQty = 0.001, minNotional = 5.0)

    private fun candles(now: Long, interval: Long, rising: Boolean = true, count: Int = 40): List<Candle> =
        (0 until count).map { i ->
            val close = if (rising) 80.0 + i * 0.5 else 120.0 - i * 0.5
            Candle(now - (count - i) * interval, close - 0.2, close + 0.8, close - 0.8, close, 1000.0)
        }

    private fun rangeCandles(now: Long, interval: Long): List<Candle> = (0 until 40).map { i ->
        val close = 100.0 + if (i % 2 == 0) 0.1 else -0.1
        Candle(now - (40 - i) * interval, close - 0.05, close + 0.2, close - 0.2, close, 1000.0)
    }

    private fun snap(price: Double, now: Long, rising: Boolean = true,
        funding: Double = 0.0, nextFunding: Long = 0L) = Ihg3Snapshot(
        botId = "b", symbol = "BTCUSDT", price = price, priceAtMs = now,
        fundingRate8h = funding, nextFundingMs = nextFunding, turnover24h = 100_000_000.0,
        bid = price - 0.01, ask = price + 0.01, bookDepthUsdt = 2_000_000.0, bookAtMs = now,
        candles1m = candles(now, 60_000L, rising), candles15m = candles(now, 900_000L, rising),
        candles1h = candles(now, 3_600_000L, rising), candles4h = candles(now, 14_400_000L, rising),
    )

    private fun startedEngine(rising: Boolean = true, cfg: Ihg3Config = config): Ihg3Engine = Ihg3Engine(cfg, rules).also {
        it.start(); it.onSnapshot(snap(100.0, t0, rising), t0)
        assertEquals(if (rising) Ihg3Governor.TREND_LONG else Ihg3Governor.TREND_SHORT, it.state.value.governor)
        assertEquals(4, it.state.value.legs.count { l -> l.activeEntry })
    }

    private fun openLeg(side: Ihg3Side, price: Double = 99.0, qty: Double = 1.0, fee: Double = 0.02) = Ihg3Leg(
        id = "${side.name}-1", cycleId = "1", side = side, level = 0, generation = 1,
        qty = qty, limitPrice = price, status = Ihg3LegStatus.FILLED, createdMs = t0,
        fillPrice = price, filledMs = t0, entryFee = fee,
    )

    @Test
    fun `направление и RANGE являются разными доказанными режимами`() {
        assertEquals(Ihg3Direction.LONG, Ihg3DirectionEngine.resolve(candles(t0, 3_600_000L), candles(t0, 14_400_000L), t0))
        assertEquals(Ihg3Direction.MIXED, Ihg3DirectionEngine.resolve(candles(t0, 3_600_000L, true),
            candles(t0, 14_400_000L, false), t0))
        assertTrue(Ihg3PositionGovernor.rangeConfirmed(rangeCandles(t0, 900_000L)))
        assertFalse(Ihg3PositionGovernor.rangeConfirmed(candles(t0, 900_000L)))
        val rangeSnap = snap(100.0, t0).copy(candles15m = rangeCandles(t0, 900_000L),
            candles4h = candles(t0, 14_400_000L, false))
        assertEquals(Ihg3Governor.RANGE_CONFIRMED, Ihg3PositionGovernor.resolve(rangeSnap, t0))
        assertEquals(Ihg3Governor.TRANSITION, Ihg3PositionGovernor.resolve(snap(100.0, t0).copy(
            candles1h = candles(t0, 3_600_000L, count = 5), candles4h = candles(t0, 14_400_000L, count = 5)), t0))
    }

    @Test
    fun `сетка не содержит per-leg TP а мелкие ноги отсекаются`() {
        val legs = Ihg3Grid.plan("b", "1", Ihg3Side.LONG, 100.0, 1.0, 1000.0,
            1, t0, config, rules)
        assertEquals(4, legs.size)
        assertEquals(99.0, legs[0].limitPrice, 1e-9)
        assertTrue(legs.all { it.tpPrice == 0.0 })
        val dust = Ihg3Grid.plan("b", "1", Ihg3Side.LONG, 100.0, 1.0, 1000.0,
            1, t0, config.copy(legEquityPct = 0.1), rules.copy(minNotional = 1000.0))
        assertTrue(dust.isEmpty())
    }

    @Test
    fun `четыре LONG добора образуют одну корзину и положительный общий TP`() {
        val engine = startedEngine()
        val planned = engine.state.value.legs.filter { it.side == Ihg3Side.LONG }.sortedBy { it.level }
        planned.forEachIndexed { i, leg -> engine.onSnapshot(snap(leg.limitPrice, t0 + 5_000L * (i + 1)), t0 + 5_000L * (i + 1)) }
        val basket = engine.state.value
        val expectedQty = planned.sumOf { it.qty }
        val expectedAvg = planned.sumOf { it.limitPrice * it.qty } / expectedQty
        assertEquals(4, basket.openLegs(Ihg3Side.LONG).size)
        assertEquals(expectedQty, basket.qty(Ihg3Side.LONG), 1e-12)
        assertEquals(expectedAvg, basket.avg(Ihg3Side.LONG), 1e-12)
        assertTrue(basket.takeProfitL > basket.breakevenL)
        assertTrue(basket.takeProfitNetL > 0)
        assertTrue(planned.all { it.tpPrice == 0.0 })
        assertEquals(4, basket.tradeEvents.count { it.type == Ihg3TradeEventType.ENTRY || it.type == Ihg3TradeEventType.ADD })
        val tp = basket.takeProfitL
        engine.onSnapshot(snap(tp, t0 + 25_000), t0 + 25_000)
        val closed = engine.state.value
        assertEquals(0.0, closed.qty(Ihg3Side.LONG), 1e-12)
        assertEquals(1, closed.recentRounds.size)
        assertEquals(1, closed.dayDeals)
        assertTrue(closed.recentRounds.single().netPnl > 0)
        assertEquals(closed.recentRounds.single().netPnl, closed.realizedPnl, 1e-9)
        assertEquals(1, closed.tradeEvents.count { it.type == Ihg3TradeEventType.BASKET_TP })
    }

    @Test
    fun `четыре SHORT добора имеют TP ниже BE и положительное нетто`() {
        val engine = startedEngine(rising = false)
        val planned = engine.state.value.legs.filter { it.side == Ihg3Side.SHORT }.sortedBy { it.level }
        planned.forEachIndexed { i, leg -> engine.onSnapshot(snap(leg.limitPrice, t0 + 5_000L * (i + 1), false), t0 + 5_000L * (i + 1)) }
        val basket = engine.state.value
        assertEquals(4, basket.openLegs(Ihg3Side.SHORT).size)
        assertTrue(basket.takeProfitS < basket.breakevenS)
        assertTrue(basket.takeProfitNetS > 0)
        val tp = basket.takeProfitS
        engine.onSnapshot(snap(tp, t0 + 25_000, false), t0 + 25_000)
        assertEquals(1, engine.state.value.recentRounds.size)
        assertTrue(engine.state.value.recentRounds.single().netPnl > 0)
        assertEquals(Ihg3Side.SHORT, engine.state.value.recentRounds.single().side)
    }

    @Test
    fun `BE и TP пересчитываются для любого подмножества ног`() {
        val legs = (0 until 4).map { openLeg(Ihg3Side.LONG, 99.0 - it, 1.0 + it, 0.02 * (it + 1)).copy(id = "L$it", level = it) }
        val partial = Ihg3BasketExitManager.target(Ihg3Side.LONG, legs.take(2), -0.03, 0.01,
            atr = 1.0, tpAtrMult = 0.5)!!
        assertEquals(legs.take(2).sumOf { it.qty }, partial.qty, 1e-12)
        assertEquals(legs.take(2).sumOf { it.entryFee }, partial.entryFees, 1e-12)
        assertEquals(-0.03, partial.fundingPnl, 1e-12)
        assertTrue(partial.takeProfit > partial.breakeven)
        assertTrue(partial.conservativeNetAtTp > 0)
    }

    @Test
    fun `funding входит в сторону и атомарно повышает версию TP`() {
        val engine = startedEngine()
        val leg = engine.state.value.legs.single { it.level == 0 }
        engine.onSnapshot(snap(leg.limitPrice, t0 + 5000), t0 + 5000)
        val before = engine.state.value
        engine.onSnapshot(snap(leg.limitPrice, t0 + 10_000, funding = 0.001, nextFunding = t0 + 10_000), t0 + 10_000)
        val after = engine.state.value
        assertTrue(after.fundingL < 0)
        assertEquals(after.fundingL, after.fundingPnl, 1e-12)
        assertTrue(after.tpVersionL > before.tpVersionL)
        // vc416 (IHG-4): σ-геометрия — цена TP зафиксирована дистанцией b×ATR и НЕ двигается
        // от funding; funding атомарно входит в нетто-оценку корзины
        assertEquals(before.takeProfitL, after.takeProfitL, 1e-9)
        assertTrue(after.takeProfitNetL > 0)
    }

    @Test
    fun `flip закрывает старую корзину и не создаёт слепой равный lock`() {
        val engine = startedEngine()
        val leg = engine.state.value.legs.single { it.level == 0 }
        engine.onSnapshot(snap(leg.limitPrice, t0 + 5000), t0 + 5000)
        engine.onSnapshot(snap(99.2, t0 + 10_000, rising = false), t0 + 10_000)
        val state = engine.state.value
        assertEquals(Ihg3Governor.TREND_SHORT, state.governor)
        assertEquals(0.0, state.qty(Ihg3Side.LONG), 1e-12)
        assertEquals(0.0, state.qty(Ihg3Side.SHORT), 1e-12)
        assertTrue(state.legs.any { it.side == Ihg3Side.SHORT && it.activeEntry })
        assertEquals(1, state.tradeEvents.count { it.type == Ihg3TradeEventType.INVALIDATION })
        assertEquals(1, state.recentRounds.size)
    }

    @Test
    fun `TRANSITION не открывает кампании и не выдаёт себя за RANGE`() {
        val engine = Ihg3Engine(config, rules)
        engine.start()
        engine.onSnapshot(snap(100.0, t0).copy(candles1h = candles(t0, 3_600_000L, count = 5),
            candles4h = candles(t0, 14_400_000L, count = 5)), t0)
        assertEquals(Ihg3Governor.TRANSITION, engine.state.value.governor)
        assertTrue(engine.state.value.legs.none { it.activeEntry })
    }

    @Test
    fun `доказанный RANGE ставит две сетки но не открывает мгновенный lock`() {
        val engine = Ihg3Engine(config, rules)
        engine.start()
        engine.onSnapshot(snap(100.0, t0).copy(candles15m = rangeCandles(t0, 900_000L),
            candles4h = candles(t0, 14_400_000L, false)), t0)
        val state = engine.state.value
        assertEquals(Ihg3Governor.RANGE_CONFIRMED, state.governor)
        assertTrue(state.legs.any { it.side == Ihg3Side.LONG && it.activeEntry })
        assertTrue(state.legs.any { it.side == Ihg3Side.SHORT && it.activeEntry })
        assertEquals(0.0, state.qty(Ihg3Side.LONG), 1e-12)
        assertEquals(0.0, state.qty(Ihg3Side.SHORT), 1e-12)
    }

    @Test
    fun `gap через сетку и disaster сначала отменяет pending и не исполняет входы`() {
        val engine = startedEngine()
        val stop = engine.state.value.disasterL
        val now = t0 + 5000
        engine.onSnapshot(snap(stop - 0.1, now), now)
        val state = engine.state.value
        assertTrue(state.openLegs(Ihg3Side.LONG).isEmpty())
        assertTrue(state.tradeEvents.none { it.type == Ihg3TradeEventType.ENTRY || it.type == Ihg3TradeEventType.ADD })
        assertTrue(state.legs.filter { it.createdMs == t0 }.all { it.status == Ihg3LegStatus.CANCELLED })
        assertEquals(0.0, state.realizedPnl, 1e-12)
    }

    @Test
    fun `LONG disaster использует sell adverse slippage и закрывает одну корзину`() {
        val engine = startedEngine()
        val leg = engine.state.value.legs.single { it.level == 0 }
        engine.onSnapshot(snap(leg.limitPrice, t0 + 5000), t0 + 5000)
        val stop = engine.state.value.disasterL
        val now = t0 + 10_000
        engine.onSnapshot(snap(stop, now), now)
        val state = engine.state.value
        val event = state.tradeEvents.single { it.type == Ihg3TradeEventType.DISASTER }
        assertEquals(stop * (1.0 - SimFillModel.TAKER_SLIPPAGE_PCT / 100.0), event.price, 1e-12)
        assertEquals(now + 4 * 3_600_000L, state.quarantineUntilMs)
        assertEquals(1, state.recentRounds.size)
        assertTrue(state.recentRounds.single().netPnl < 0)
    }

    @Test
    fun `SHORT disaster использует buy adverse slippage`() {
        val engine = startedEngine(rising = false)
        val leg = engine.state.value.legs.single { it.level == 0 }
        engine.onSnapshot(snap(leg.limitPrice, t0 + 5000, false), t0 + 5000)
        val stop = engine.state.value.disasterS
        engine.onSnapshot(snap(stop, t0 + 10_000, false), t0 + 10_000)
        val event = engine.state.value.tradeEvents.single { it.type == Ihg3TradeEventType.DISASTER }
        assertEquals(stop * (1.0 + SimFillModel.TAKER_SLIPPAGE_PCT / 100.0), event.price, 1e-12)
    }

    @Test
    fun `тайм стоп закрывает всю корзину тейкером и даёт одно наблюдение`() {
        val engine = startedEngine()
        val leg = engine.state.value.legs.single { it.level == 0 }
        engine.onSnapshot(snap(leg.limitPrice, t0 + 5000), t0 + 5000)
        val now = t0 + 25 * 3_600_000L
        engine.onSnapshot(snap(leg.limitPrice, now), now)
        assertTrue(engine.state.value.openLegs(Ihg3Side.LONG).isEmpty())
        assertEquals(1, engine.state.value.recentRounds.size)
        assertEquals(1, engine.state.value.dayDeals)
        assertEquals(1, engine.state.value.tradeEvents.count { it.type == Ihg3TradeEventType.TIMEOUT })
    }

    @Test
    fun `маржа проверяется перед каждым фактическим добором`() {
        val cfg = config.copy(legEquityPct = 10.0, symbolMarginPct = 10.0, grossMarginPct = 35.0)
        val engine = startedEngine(cfg = cfg)
        val planned = engine.state.value.legs.sortedBy { it.level }
        engine.onSnapshot(snap(planned[0].limitPrice, t0 + 5000), t0 + 5000)
        assertEquals(1, engine.state.value.openLegs(Ihg3Side.LONG).size)
        engine.onSnapshot(snap(planned[1].limitPrice, t0 + 10_000), t0 + 10_000)
        assertEquals(1, engine.state.value.openLegs(Ihg3Side.LONG).size)
        assertTrue(engine.state.value.riskBlocks.any { it.contains("маржи/gross") })
        assertEquals(Ihg3LegStatus.CANCELLED, engine.state.value.legs.single { it.id == planned[1].id }.status)
    }

    @Test
    fun `gross и net exposure различаются при двух сторонах`() {
        val state = Ihg3State(botId = "b", symbol = "BTCUSDT", equity = 1000.0, lastPrice = 100.0,
            legs = listOf(openLeg(Ihg3Side.LONG, qty = 2.0), openLeg(Ihg3Side.SHORT, qty = 0.5)))
        assertEquals(250.0, state.grossExposure(), 1e-12)
        assertEquals(150.0, state.netExposure(), 1e-12)
    }

    @Test
    fun `restore не достраивает fills по одному ticker и сохраняет версию TP`() {
        val engine = startedEngine()
        val planned = engine.state.value.legs.sortedBy { it.level }
        engine.onSnapshot(snap(planned[0].limitPrice, t0 + 5000), t0 + 5000)
        val before = engine.state.value
        val restored = ihg3StateFromJson(ihg3StateToJson(before))
        val recovered = Ihg3Engine(config, rules, restored)
        assertEquals(before.takeProfitL, recovered.state.value.takeProfitL, 1e-12)
        recovered.onSnapshot(snap(planned[1].limitPrice, t0 + 10_000), t0 + 10_000)
        assertEquals(1, recovered.state.value.openLegs(Ihg3Side.LONG).size)
        assertEquals(before.tradeEvents.size, recovered.state.value.tradeEvents.size)
        assertTrue(recovered.state.value.riskBlocks.any { it.contains("RESTORE") })
    }

    @Test
    fun `lifetime корзины и события не обрезаются после 80 записей`() {
        val rounds = List(90) { Ihg3Round("basket-$it", Ihg3Side.LONG, 100.0, t0 + it, 1.0) }
        val events = List(90) { Ihg3TradeEvent("e$it", Ihg3Side.LONG, Ihg3TradeEventType.ADD, 99.0, 1.0, t0 + it) }
        val state = Ihg3State(botId = "b", symbol = "BTCUSDT", equity = 1000.0, recentRounds = rounds, tradeEvents = events)
        val restored = ihg3StateFromJson(ihg3StateToJson(state))
        assertEquals(90, restored.recentRounds.size)
        assertEquals(90, restored.tradeEvents.size)
    }

    @Test
    fun `legacy v1 сохраняет fills qty fees но не смешивает per-leg статистику`() {
        val legacyState = Ihg3State(botId = "b", symbol = "BTCUSDT", equity = 999.0,
            legs = listOf(openLeg(Ihg3Side.LONG)), recentRounds = listOf(Ihg3Round("old", Ihg3Side.LONG, 100.0, t0, 2.0)))
        val legacyJson = JSONObject(ihg3StateToJson(legacyState)).apply {
            put("schema", 1)
            // Настоящий v1 не содержал числовых полей BASKET v2.
            listOf("fundingL", "fundingS", "anchorL", "anchorS", "disasterL", "disasterS",
                "breakevenL", "breakevenS", "takeProfitL", "takeProfitS",
                "takeProfitNetL", "takeProfitNetS").forEach { remove(it) }
        }
        val migrated = ihg3StateFromJson(legacyJson.toString())
        assertEquals(1, migrated.openLegs(Ihg3Side.LONG).size)
        assertEquals(1.0, migrated.qty(Ihg3Side.LONG), 1e-12)
        assertEquals(0.02, migrated.openLegs(Ihg3Side.LONG).single().entryFee, 1e-12)
        assertTrue(migrated.recentRounds.isEmpty())
        assertTrue(migrated.migrationNote.contains("BASKET v2"))
        assertTrue(migrated.openLegs(Ihg3Side.LONG).all { it.tpPrice == 0.0 })
        assertTrue(listOf(migrated.fundingPnl, migrated.fundingL, migrated.fundingS,
            migrated.anchorL, migrated.anchorS, migrated.disasterL, migrated.disasterS,
            migrated.breakevenL, migrated.breakevenS, migrated.takeProfitL, migrated.takeProfitS,
            migrated.takeProfitNetL, migrated.takeProfitNetS).all { it.isFinite() })
        assertTrue(ihg3StateToJson(migrated).isNotBlank())
        val recovered = Ihg3Engine(config, rules, migrated)
        recovered.start()
        recovered.onSnapshot(snap(100.0, t0), t0)
        assertTrue(ihg3StateToJson(recovered.state.value).isNotBlank())
    }

    @Test
    fun `пустая сетка переякоряется после четырёх дальних тиков и минуты каденса`() {
        val engine = startedEngine()
        val oldAnchor = engine.state.value.anchorL
        engine.onSnapshot(snap(110.0, t0 + 5000), t0 + 5000)
        assertEquals(oldAnchor, engine.state.value.anchorL, 1e-12)
        engine.onSnapshot(snap(110.0, t0 + 65_000), t0 + 65_000)
        assertEquals(oldAnchor, engine.state.value.anchorL, 1e-12)
        listOf(125_000L, 185_000L).forEach { dt ->
            engine.onSnapshot(snap(110.0, t0 + dt), t0 + dt)
        }
        assertEquals(110.0, engine.state.value.anchorL, 1e-12)
        assertTrue(engine.state.value.legs.filter { it.activeEntry }.all { it.limitPrice < 110.0 })
    }

    @Test
    fun `vc416 σ-TP держит дистанцию b×ATR и проходит закон согласованности`() {
        val engine = startedEngine()
        val leg = engine.state.value.legs.single { it.level == 0 }
        engine.onSnapshot(snap(leg.limitPrice, t0 + 5000), t0 + 5000)
        val s = engine.state.value
        val atr = 1.6   // синтетика candles(): high-low = 1.6
        val avg = s.avg(Ihg3Side.LONG)
        // TP = avg + max(0.5×ATR, пол издержек); для одной ноги 0.5×1.6 = 0.8
        assertEquals(avg + 0.5 * atr, s.takeProfitL, 0.02)
        assertTrue(s.takeProfitNetL > 0)
        // IHG-4: L ≤ 3S — награда 0.8 ATR-полукратно против риска 1.5×ATR
        val reward = s.takeProfitL - avg
        val risk = avg - s.disasterL
        assertEquals(1.5 * atr, risk, 1e-9)
        assertTrue("закон согласованности L≤3S", reward * 3.0 >= risk - 1e-9)
    }

    @Test
    fun `vc416 disaster следует за последней ЗАПОЛНЕННОЙ ногой а не за планом`() {
        val engine = startedEngine()
        val planned = engine.state.value.legs.filter { it.side == Ihg3Side.LONG }.sortedBy { it.level }
        val atr = 1.6
        // до fills стоп от плана: последняя нога − c×ATR
        assertEquals(planned.last().limitPrice - 1.5 * atr, engine.state.value.disasterL, 1e-9)
        engine.onSnapshot(snap(planned[0].limitPrice, t0 + 5000), t0 + 5000)
        assertEquals(planned[0].limitPrice - 1.5 * atr, engine.state.value.disasterL, 1e-9)
        engine.onSnapshot(snap(planned[1].limitPrice, t0 + 10_000), t0 + 10_000)
        assertEquals(planned[1].limitPrice - 1.5 * atr, engine.state.value.disasterL, 1e-9)
    }

    @Test
    fun `vc417 разнобой голосов 1H vs 15м подтверждает RANGE без сжатой структуры`() {
        // 4H шорт, 1H лонг → MIXED; 15м шорт — противоположный голос 1H → пила/ранж
        val mixedVoteSnap = snap(100.0, t0).copy(
            candles4h = candles(t0, 14_400_000L, rising = false),
            candles15m = candles(t0, 900_000L, rising = false),
        )
        assertFalse(Ihg3PositionGovernor.rangeConfirmed(mixedVoteSnap.candles15m))
        assertEquals(Ihg3Governor.RANGE_CONFIRMED, Ihg3PositionGovernor.resolve(mixedVoteSnap, t0))
        // контроль: совпадающие голоса 1H и 15м путь по голосам не открывают
        val alignedVoteSnap = snap(100.0, t0).copy(
            candles4h = candles(t0, 14_400_000L, rising = false),
            candles15m = candles(t0, 900_000L, rising = true),
        )
        assertEquals(Ihg3Governor.TRANSITION, Ihg3PositionGovernor.resolve(alignedVoteSnap, t0))
    }

    @Test
    fun `vc417 стазис накапливается только в TRANSITION и капается окном`() {
        val engine = Ihg3Engine(config, rules)
        engine.start()
        // старт в TRANSITION (данных мало): 10 минут стазиса
        engine.onSnapshot(snap(100.0, t0).copy(candles1h = candles(t0, 3_600_000L, count = 5),
            candles4h = candles(t0, 14_400_000L, count = 5)), t0)
        engine.onSnapshot(snap(100.0, t0 + 600_000).copy(
            candles1h = candles(t0 + 600_000, 3_600_000L, count = 5),
            candles4h = candles(t0 + 600_000, 14_400_000L, count = 5)), t0 + 600_000)
        val st = engine.state.value
        assertEquals(Ihg3Governor.TRANSITION, st.governor)
        assertEquals(600_000L, st.transitionMs)
        assertEquals(1.0, st.stasisRatio(t0 + 600_000), 1e-12)
        // переключение в TREND_LONG: интервал TRANSITION закрыт (всего 900 с стазиса)
        engine.onSnapshot(snap(100.0, t0 + 900_000), t0 + 900_000)
        assertEquals(Ihg3Governor.TREND_LONG, engine.state.value.governor)
        assertEquals(900_000L, engine.state.value.transitionMs)
        // в тренде накопление стоит — доля разбавляется растущим окном
        engine.onSnapshot(snap(100.0, t0 + 1_500_000), t0 + 1_500_000)
        val after = engine.state.value
        assertEquals(Ihg3Governor.TREND_LONG, after.governor)
        assertEquals(900_000L, after.transitionMs)
        assertEquals(0.6, after.stasisRatio(t0 + 1_500_000), 1e-12)
    }

    @Test
    fun `якорь с открытой корзиной не двигается а TP принадлежит стороне`() {
        val engine = startedEngine()
        val leg = engine.state.value.legs.single { it.level == 0 }
        engine.onSnapshot(snap(leg.limitPrice, t0 + 5000), t0 + 5000)
        val before = engine.state.value
        engine.onSnapshot(snap(leg.limitPrice, t0 + 10_000), t0 + 10_000)
        assertEquals(before.anchorL, engine.state.value.anchorL, 1e-12)
        assertEquals(before.takeProfitL, engine.state.value.takeProfitL, 1e-12)
        assertTrue(engine.state.value.openLegs(Ihg3Side.LONG).all { it.tpPrice == 0.0 })
    }

    @Test
    fun `ручное изменение параметров не сбрасывает живое состояние`() {
        val engine = startedEngine()
        val flow = engine.state
        val before = engine.state.value
        engine.updateConfig(config.copy(levels = 6, stepAtrMult = 2.0, maxCycleHours = 12))
        assertSame(flow, engine.state)
        assertEquals(before, engine.state.value)
        assertEquals(6, engine.config.levels)
        assertEquals(2.0, engine.config.stepAtrMult, 1e-12)
        assertEquals(12, engine.config.maxCycleHours)
    }

    @Test
    fun `база содержит 14 исполняемых сценариев и чек-листы`() {
        assertEquals(14, Ihg3ScenarioLibrary.templates.size)
        assertEquals(14, Ihg3ScenarioLibrary.templates.map { it.code }.distinct().size)
        assertTrue(Ihg3ScenarioLibrary.templates.all { it.title.isNotBlank() && it.checklist.size >= 3 })
    }

    @Test
    fun `сценарный диспетчер различает все ветки риска`() {
        val base = Ihg3State(botId = "b", symbol = "BTCUSDT", equity = 1000.0, lastPrice = 100.0)
        val snapshot = snap(100.0, t0)
        fun select(state: Ihg3State, atr: Double = 1.0, recovering: Boolean = false) =
            Ihg3ScenarioLibrary.select(snapshot, state, config, atr, t0, recovering)
        assertEquals(Ihg3ScenarioCode.TRANSITION, select(base))
        assertEquals(Ihg3ScenarioCode.TREND_LONG, select(base.copy(governor = Ihg3Governor.TREND_LONG)))
        assertEquals(Ihg3ScenarioCode.TREND_SHORT, select(base.copy(governor = Ihg3Governor.TREND_SHORT)))
        assertEquals(Ihg3ScenarioCode.RANGE_CONFIRMED, select(base.copy(governor = Ihg3Governor.RANGE_CONFIRMED)))
        val longState = base.copy(governor = Ihg3Governor.TREND_SHORT, legs = listOf(openLeg(Ihg3Side.LONG)))
        assertEquals(Ihg3ScenarioCode.LONG_TO_SHORT, select(longState))
        val shortState = base.copy(governor = Ihg3Governor.TREND_LONG, legs = listOf(openLeg(Ihg3Side.SHORT)))
        assertEquals(Ihg3ScenarioCode.SHORT_TO_LONG, select(shortState))
        assertEquals(Ihg3ScenarioCode.STORM_CLIMAX, select(base, atr = 10.0))
        assertEquals(Ihg3ScenarioCode.THIN_LIQUIDITY, Ihg3ScenarioLibrary.select(snapshot.copy(bookDepthUsdt = 1.0), base, config, 1.0, t0))
        assertEquals(Ihg3ScenarioCode.GAP_DISASTER, select(base.copy(legs = listOf(openLeg(Ihg3Side.LONG)), disasterL = 101.0)))
        assertEquals(Ihg3ScenarioCode.RESTORE_RECOVERY, select(base, recovering = true))
        assertEquals(Ihg3ScenarioCode.STAGNATION_TIMEOUT, select(base.copy(legs = listOf(openLeg(Ihg3Side.LONG)), cycleStartedL = t0 - 23 * 3_600_000L)))
        assertEquals(Ihg3ScenarioCode.EXPOSURE_HEDGE_LIMIT, select(base.copy(legs = listOf(openLeg(Ihg3Side.LONG)), marginUsed = 170.0)))
        assertEquals(Ihg3ScenarioCode.ORDER_REJECTION, select(base.copy(tickError = "PostOnly rejected")))
        val fundingSnapshot = snapshot.copy(fundingRate8h = 0.002, nextFundingMs = t0)
        assertEquals(Ihg3ScenarioCode.FUNDING_EXTREME, Ihg3ScenarioLibrary.select(fundingSnapshot,
            base.copy(legs = listOf(openLeg(Ihg3Side.LONG))), config, 1.0, t0))
    }

    @Test
    fun `NaN funding не отравляет состояние и не ломает сохранение`() {
        assertEquals(0.0, bybitFiniteDouble("NaN"), 0.0)
        assertEquals(0.0, bybitFiniteDouble("Infinity"), 0.0)
        assertEquals(0.0, bybitFiniteDouble("-Infinity"), 0.0)
        assertEquals(0.002, bybitFiniteDouble("0.002"), 0.0)

        listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY).forEach { invalid ->
            val engine = startedEngine()
            val planned = engine.state.value.legs.single { it.level == 0 }
            engine.onSnapshot(snap(planned.limitPrice, t0 + 5_000), t0 + 5_000)
            val before = engine.state.value
            val corrupted = snap(planned.limitPrice, t0 + 10_000,
                funding = invalid, nextFunding = t0 + 10_000)
            engine.onSnapshot(corrupted, t0 + 10_000)
            val after = engine.state.value
            assertEquals(before.equity, after.equity, 0.0)
            assertEquals(before.fundingPnl, after.fundingPnl, 0.0)
            assertEquals(before.lastFundingMs, after.lastFundingMs)
            assertTrue(after.tickError.contains("NaN/Infinity"))
            assertTrue(ihg3StateToJson(after).isNotBlank())
            val restored = ihg3StateFromJson(ihg3StateToJson(after))
            assertTrue(listOf(restored.equity, restored.fundingPnl, restored.floatingPnl,
                restored.breakevenL, restored.takeProfitL).all { it.isFinite() })
        }
    }

    @Test
    fun `неизвестная схема жестко отвергается а T4 не имеет задания`() {
        assertThrows(IllegalArgumentException::class.java) { ihg3StateFromJson("{\"schema\":99}") }
        val task = Ihg3ScanTask("b", "BTCUSDT", Ihg3Phase.T4)
        assertEquals(0L, task.bookPeriodMs)
        assertEquals("задание удалено · трафик 0", task.description)
    }
}
