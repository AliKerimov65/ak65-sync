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
        marginPerLegUsdt = 10.0, leverage = 5, levels = 4, maxLossUsdt = 1000.0)
    private val rules = Ihg3Rules(tickSize = 0.01, qtyStep = 0.001, minQty = 0.001, minNotional = 5.0)

    private fun series(now: Long, interval: Long, count: Int = 80, close: Double = 100.0,
        range: Double = 1.0, tail: List<Double> = emptyList()): List<Candle> =
        (0 until count).map { i ->
            val value = tail.getOrElse(i - (count - tail.size)) { close }
            Candle(now - (count - i) * interval, value, value + range, value - range, value, 1000.0)
        }

    private fun normal1m(now: Long) = series(now, 60_000L, range = 0.02)
    private fun band15m(now: Long, close: Double = 100.0) = series(now, 900_000L, close = close, range = 1.0)

    private fun snap(price: Double, now: Long, mark: Double = price,
        one: List<Candle> = normal1m(now), fifteen: List<Candle> = band15m(now),
        funding: Double = 0.0, nextFunding: Long = 0L, actualRules: Ihg3Rules? = rules) = Ihg3Snapshot(
        botId = "b", symbol = "BTCUSDT", price = price, priceAtMs = now, markPrice = mark,
        rules = actualRules, fundingRate8h = funding, nextFundingMs = nextFunding,
        turnover24h = 100_000_000.0, bid = price - 0.01, ask = price + 0.01,
        bookDepthUsdt = 2_000_000.0, bookAtMs = now,
        candles1m = one, candles15m = fifteen,
        candles1h = series(now, 3_600_000L), candles4h = series(now, 14_400_000L),
    )

    private fun started(cfg: Ihg3Config = config): Ihg3Engine = Ihg3Engine(cfg, rules).also {
        it.start(); it.onSnapshot(snap(100.0, t0), t0)
    }

    private fun openLeg(side: Ihg3Side, qty: Double, fill: Double = 100.0, tp: Double = 0.0,
        level: Int = 0, id: String = "open-${side.name}-$level") = Ihg3Leg(
        id, "1", side, level, 1, qty, fill, tp, Ihg3LegStatus.TP_PLACED,
        t0 - 60_000L, t0 - 60_000L, fill, t0 - 60_000L, entryFee = fill * qty * IHG3_MAKER)

    private fun restoredState(legs: List<Ihg3Leg>, algorithm: String = IHG3_ALGORITHM) = Ihg3State(
        botId = "b", symbol = "BTCUSDT", equity = 1000.0, dayStartEquity = 1000.0,
        dayKeyUtc = t0 / 86_400_000L, algorithm = algorithm, legs = legs, anchorL = 96.0, anchorS = 104.0,
        disasterL = 95.0, disasterS = 105.0, bandCenter = 100.0, bandAtr = 2.0,
        sessionLevels = 4, sessionMargin = 1000.0, sessionLeverage = 5, generation = 1)

    private fun restoredEngine(state: Ihg3State, cfg: Ihg3Config = config.copy(activationPrice = 200.0)): Ihg3Engine =
        Ihg3Engine(cfg, rules, state).also {
            it.start()
            it.onSnapshot(snap(100.0, t0), t0) // restore gap: первый тик без торговых действий
        }

    @Test
    fun `EMA20 ATR14 диапазон и логарифмические уровни рассчитываются корректно`() {
        val band = IhgFloatingGrid.band(band15m(t0), 2.0)!!
        assertEquals(100.0, band.center, 1e-9)
        assertEquals(2.0, band.atr, 1e-9)
        assertEquals(96.0, band.lower, 1e-9)
        assertEquals(104.0, band.upper, 1e-9)
        val levels = IhgFloatingGrid.levels(96.0, 104.0, 4)
        assertEquals(5, levels.size)
        assertEquals(96.0, levels.first(), 1e-9)
        assertEquals(104.0, levels.last(), 1e-9)
        val ratio = levels[1] / levels[0]
        levels.zipWithNext().forEach { (a, b) -> assertEquals(ratio, b / a, 1e-9) }
    }

    @Test
    fun `Neutral создаёт обе стороны а TP каждой ноги имеет положительное нетто`() {
        val state = started().state.value
        assertEquals(IHG3_ALGORITHM, state.algorithm)
        assertEquals(96.0, state.anchorL, 1e-9)
        assertEquals(104.0, state.anchorS, 1e-9)
        assertTrue(state.legs.any { it.side == Ihg3Side.LONG && it.activeEntry })
        assertTrue(state.legs.any { it.side == Ihg3Side.SHORT && it.activeEntry })
        state.legs.filter { it.activeEntry }.forEach {
            if (it.side == Ihg3Side.LONG) assertTrue(it.tpPrice > it.limitPrice)
            else assertTrue(it.tpPrice < it.limitPrice)
            assertTrue(IhgFloatingGrid.cycleNet(it.side, it.limitPrice, it.tpPrice, it.qty) > 0)
        }
        assertTrue(IhgFloatingGrid.cycleNet(Ihg3Side.LONG, 100.0, 100.01, 1.0) < 0)
    }

    @Test
    fun `исполненная grid нога закрывается на соседнем уровне с плюсом после издержек`() {
        val engine = started()
        val entry = engine.state.value.legs.filter { it.side == Ihg3Side.LONG && it.activeEntry }
            .maxBy { it.limitPrice }
        engine.onSnapshot(snap(entry.limitPrice, t0 + 2_000), t0 + 2_000)
        assertTrue(engine.state.value.openGridLegs(Ihg3Side.LONG).any { it.id == entry.id })
        engine.onSnapshot(snap(entry.tpPrice, t0 + 4_000), t0 + 4_000)
        val round = engine.state.value.recentRounds.single { it.reason == "GRID_TP_L${entry.level + 1}" }
        assertTrue(round.netPnl > 0)
        assertFalse(engine.state.value.legs.single { it.id == entry.id }.openPosition)
    }

    @Test
    fun `resting ордер не отменяется в буфере PostOnly и исполняется при плавном касании`() {
        val engine = started()
        val entry = engine.state.value.legs.filter { it.side == Ihg3Side.LONG && it.activeEntry }
            .maxBy { it.limitPrice }
        val nearButNotTouched = entry.limitPrice * 1.0004
        engine.onSnapshot(snap(nearButNotTouched, t0 + 2_000), t0 + 2_000)
        assertTrue(engine.state.value.legs.single { it.id == entry.id }.activeEntry)
        engine.onSnapshot(snap(entry.limitPrice, t0 + 4_000), t0 + 4_000)
        assertTrue(engine.state.value.openGridLegs(Ihg3Side.LONG).any { it.id == entry.id })
        assertEquals(entry.limitPrice, engine.state.value.legs.single { it.id == entry.id }.fillPrice, 1e-9)
    }

    @Test
    fun `гэп через лимит по прежнему отклоняется как marketable PostOnly`() {
        val engine = started()
        val entry = engine.state.value.legs.filter { it.side == Ihg3Side.LONG && it.activeEntry }
            .maxBy { it.limitPrice }
        engine.onSnapshot(snap(entry.limitPrice * 0.994, t0 + 2_000), t0 + 2_000)
        val after = engine.state.value.legs.single { it.id == entry.id }
        assertEquals(Ihg3LegStatus.CANCELLED, after.status)
        assertTrue(engine.state.value.openGridLegs(Ihg3Side.LONG).none { it.id == entry.id })
        assertTrue(engine.state.value.riskBlocks.any { it.contains("POSTONLY") })
    }

    @Test
    fun `границы имеют порог сдвига центра и сглаживание 75 25`() {
        val engine = started()
        val before = engine.state.value
        engine.onSnapshot(snap(100.0, t0 + 2_000, fifteen = band15m(t0 + 900_000, 100.1)), t0 + 2_000)
        assertEquals(before.anchorL, engine.state.value.anchorL, 1e-9)
        engine.onSnapshot(snap(100.0, t0 + 4_000, fifteen = band15m(t0 + 1_800_000, 102.0)), t0 + 4_000)
        assertEquals(96.5, engine.state.value.anchorL, 1e-9)
        assertEquals(104.5, engine.state.value.anchorS, 1e-9)
    }

    @Test
    fun `верхний пробой открывает LONG hedge ровно на чистый SHORT и запрещает сетку`() {
        val engine = restoredEngine(restoredState(listOf(openLeg(Ihg3Side.SHORT, 2.0))))
        val outside = series(t0 + 2_000, 60_000L, range = 0.02, tail = listOf(106.0, 106.0, 106.0))
        engine.onSnapshot(snap(100.0, t0 + 2_000, one = outside), t0 + 2_000)
        val state = engine.state.value
        assertEquals(Ihg3Side.LONG, state.lockSide)
        assertEquals(2.0, state.openLockLeg(Ihg3Side.LONG)?.qty ?: 0.0, 1e-9)
        assertTrue(state.breachSinceMs > 0)
        assertEquals(0, state.legs.count { it.activeEntry })
        assertEquals(2.0, state.gridQty(Ihg3Side.SHORT), 1e-9)
    }

    @Test
    fun `нижний пробой открывает SHORT hedge ровно на чистый LONG`() {
        val engine = restoredEngine(restoredState(listOf(openLeg(Ihg3Side.LONG, 1.25))))
        val outside = series(t0 + 2_000, 60_000L, range = 0.02, tail = listOf(94.0, 94.0, 94.0))
        engine.onSnapshot(snap(100.0, t0 + 2_000, one = outside), t0 + 2_000)
        assertEquals(Ihg3Side.SHORT, engine.state.value.lockSide)
        assertEquals(1.25, engine.state.value.openLockLeg(Ihg3Side.SHORT)?.qty ?: 0.0, 1e-9)
        assertEquals(0, engine.state.value.legs.count { it.activeEntry })
    }

    @Test
    fun `пробой без требуемого hedge всё равно блокирует повторное создание опасной стороны`() {
        val pending = openLeg(Ihg3Side.SHORT, 1.0).copy(status = Ihg3LegStatus.PLACED, fillPrice = 0.0)
        val engine = restoredEngine(restoredState(listOf(pending)))
        val outside = series(t0 + 2_000, 60_000L, range = 0.02, tail = listOf(106.0, 106.0, 106.0))
        engine.onSnapshot(snap(100.0, t0 + 2_000, one = outside), t0 + 2_000)
        assertNull(engine.state.value.lockSide)
        assertTrue(engine.state.value.breachSinceMs > 0)
        assertEquals(0, engine.state.value.legs.count { it.activeEntry })
    }

    @Test
    fun `hedge снимается reduce-only частями без превышения остатка`() {
        val engine = restoredEngine(restoredState(listOf(openLeg(Ihg3Side.SHORT, 2.0))))
        val outside = series(t0 + 2_000, 60_000L, range = 0.02, tail = listOf(106.0, 106.0, 106.0))
        engine.onSnapshot(snap(100.0, t0 + 2_000, one = outside), t0 + 2_000)
        engine.onSnapshot(snap(100.0, t0 + 4_000), t0 + 4_000)
        assertEquals(1.5, engine.state.value.openLockLeg(Ihg3Side.LONG)?.qty ?: 0.0, 1e-9)
        assertEquals(0.5, engine.state.value.recentRounds.single { it.reason == "HEDGE_UNWIND" }.qty, 1e-9)
        engine.onSnapshot(snap(100.0, t0 + 6_000), t0 + 6_000)
        assertEquals(1.5, engine.state.value.openLockLeg(Ihg3Side.LONG)?.qty ?: 0.0, 1e-9)
    }

    @Test
    fun `после полного unwind подтверждённый recenter не теряется`() {
        val hedge = openLeg(Ihg3Side.LONG, 1.0, level = Ihg3Grid.LOCK_LEVEL)
        val state = restoredState(listOf(hedge)).copy(lockSide = Ihg3Side.LONG, lockEntry = 100.0,
            lockPeakPct = 1.0, stable15m = 4, lastBandMs = band15m(t0).last().startTime)
        val engine = restoredEngine(state)
        listOf(2_000L, 12_000L, 22_000L, 32_000L).forEach {
            engine.onSnapshot(snap(100.0, t0 + it), t0 + it)
        }
        assertNull(engine.state.value.lockSide)
        assertEquals(4, engine.state.value.stable15m)
        assertTrue(engine.state.value.lockArmed)
        engine.onSnapshot(snap(100.0, t0 + 34_000, fifteen = band15m(t0 + 34_000, 102.0)), t0 + 34_000)
        assertEquals(98.0, engine.state.value.anchorL, 1e-9)
        assertEquals(106.0, engine.state.value.anchorS, 1e-9)
        assertFalse(engine.state.value.lockArmed)
    }

    @Test
    fun `STOPPING запрещает входы продолжает TP и завершается только на flat`() {
        val engine = restoredEngine(restoredState(listOf(openLeg(Ihg3Side.LONG, 1.0, tp = 101.0))))
        engine.stop(t0 + 1_000)
        assertTrue(engine.state.value.running)
        assertTrue(engine.state.value.stopping)
        engine.onSnapshot(snap(100.0, t0 + 2_000), t0 + 2_000)
        assertTrue(engine.state.value.running)
        assertEquals(0, engine.state.value.legs.count { it.activeEntry })
        engine.onSnapshot(snap(101.0, t0 + 4_000), t0 + 4_000)
        assertFalse(engine.state.value.running)
        assertFalse(engine.state.value.stopping)
        assertEquals(0, engine.state.value.legs.count { it.openPosition })
        engine.start()
        assertFalse(engine.state.value.stopping)
    }

    @Test
    fun `legacy корзина переводится в RECOVERY без принудительного закрытия и новой сетки`() {
        val engine = restoredEngine(restoredState(listOf(openLeg(Ihg3Side.LONG, 1.0, tp = 101.0)),
            algorithm = IHG3_LEGACY_ALGORITHM))
        engine.onSnapshot(snap(102.0, t0 + 2_000), t0 + 2_000)
        val state = engine.state.value
        assertTrue(state.recoveryLegacy)
        assertTrue(state.running)
        assertEquals(1, state.legs.count { it.openPosition })
        assertEquals(0, state.legs.count { it.activeEntry })
        assertTrue(state.scenario.contains("RECOVERY"))
    }

    @Test
    fun `maxLoss и dailyLoss закрывают открытый риск включая убыток`() {
        val maxLossEngine = restoredEngine(restoredState(listOf(openLeg(Ihg3Side.LONG, 1.0))),
            config.copy(activationPrice = 200.0, maxLossUsdt = 1.0))
        maxLossEngine.onSnapshot(snap(90.0, t0 + 2_000), t0 + 2_000)
        assertFalse(maxLossEngine.state.value.running)
        assertTrue(maxLossEngine.state.value.migrationNote.contains("MAX_BOT_LOSS"))
        assertTrue(maxLossEngine.state.value.recentRounds.any { it.reason == "MAX_BOT_LOSS" && it.netPnl < 0 })

        val dailyState = restoredState(listOf(openLeg(Ihg3Side.LONG, 0.01))).copy(dayNetPnl = -20.0)
        val dailyEngine = restoredEngine(dailyState, config.copy(activationPrice = 200.0, dailyLossPct = 1.0))
        dailyEngine.onSnapshot(snap(100.0, t0 + 2_000), t0 + 2_000)
        assertFalse(dailyEngine.state.value.running)
        assertTrue(dailyEngine.state.value.recentRounds.any { it.reason == "DAILY_LOSS" })
    }

    @Test
    fun `новые поля конфигурации и состояния сохраняются при сериализации`() {
        val custom = config.copy(gridMode = "SHORT", bandAtrMult = 2.5, breakoutAtrMult = 0.7,
            activationPrice = 123.0, maxLossUsdt = 77.0, closeOnStop = true).normalized()
        val restoredConfig = ihg3ConfigFromJson(ihg3ConfigToJson(custom))
        assertEquals(custom, restoredConfig)
        val state = restoredState(emptyList()).copy(gridMode = "LONG", bandCenter = 101.0,
            bandAtr = 2.2, lastBandMs = 1234L, stable15m = 3, lastHedgeUnwindMs = 5678L,
            recoveryLegacy = true, stopping = true)
        val restored = ihg3StateFromJson(ihg3StateToJson(state))
        assertEquals("LONG", restored.gridMode)
        assertEquals(101.0, restored.bandCenter, 1e-9)
        assertEquals(2.2, restored.bandAtr, 1e-9)
        assertEquals(1234L, restored.lastBandMs)
        assertEquals(3, restored.stable15m)
        assertEquals(5678L, restored.lastHedgeUnwindMs)
        assertTrue(restored.recoveryLegacy)
        assertTrue(restored.stopping)
    }

    @Test
    fun `NaN не отравляет состояние`() {
        assertEquals(0.0, bybitFiniteDouble("NaN"), 0.0)
        val engine = started()
        val before = engine.state.value
        engine.onSnapshot(snap(100.0, t0 + 2_000, funding = Double.NaN, nextFunding = t0 + 2_000), t0 + 2_000)
        assertEquals(before.equity, engine.state.value.equity, 0.0)
        assertTrue(engine.state.value.tickError.contains("NaN/Infinity"))
    }
}
