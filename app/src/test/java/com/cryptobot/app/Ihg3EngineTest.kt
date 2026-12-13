package com.cryptobot.app

import com.cryptobot.app.data.Candle
import com.cryptobot.app.engine.*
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

    private fun snap(price: Double, now: Long, rising: Boolean = true,
        funding: Double = 0.0, nextFunding: Long = 0L) = Ihg3Snapshot(
        botId = "b", symbol = "BTCUSDT", price = price, priceAtMs = now,
        fundingRate8h = funding, nextFundingMs = nextFunding, turnover24h = 100_000_000.0,
        bid = price - 0.01, ask = price + 0.01, bookDepthUsdt = 2_000_000.0, bookAtMs = now,
        candles1m = candles(now, 60_000L, rising), candles15m = candles(now, 900_000L, rising),
        candles1h = candles(now, 3_600_000L, rising), candles4h = candles(now, 14_400_000L, rising),
    )

    private fun startedEngine(): Ihg3Engine = Ihg3Engine(config, rules).also {
        it.start(); it.onSnapshot(snap(100.0, t0), t0)
        assertEquals(Ihg3Direction.LONG, it.state.value.direction)
        assertEquals(4, it.state.value.legs.count { l -> l.activeEntry })
    }

    @Test
    fun `направление требует согласия закрытых 1h и 4h`() {
        assertEquals(Ihg3Direction.LONG, Ihg3DirectionEngine.resolve(candles(t0, 3_600_000L), candles(t0, 14_400_000L), t0))
        assertEquals(Ihg3Direction.MIXED, Ihg3DirectionEngine.resolve(candles(t0, 3_600_000L, true),
            candles(t0, 14_400_000L, false), t0))
        assertEquals(1, Ihg3DirectionEngine.closed(candles(t0, 3_600_000L, count = 1), 3_600_000L, t0).size)
        val unclosed = Candle(t0, 100.0, 101.0, 99.0, 100.0, 1000.0)
        assertEquals(0, Ihg3DirectionEngine.closed(listOf(unclosed), 3_600_000L, t0).size)
    }

    @Test
    fun `шаг покрывает издержки а мелкие ноги отсекаются`() {
        val legs = Ihg3Grid.plan("b", "1", Ihg3Side.LONG, 100.0, 1.0, 1000.0,
            1, t0, config, rules)
        assertEquals(4, legs.size)
        assertEquals(99.0, legs[0].limitPrice, 1e-9)
        assertEquals(100.0, legs[0].tpPrice, 1e-9)
        assertTrue(Ihg3Grid.economicRoundNet(Ihg3Side.LONG, 99.0, 100.0, legs[0].qty) > 0)
        val dust = Ihg3Grid.plan("b", "1", Ihg3Side.LONG, 100.0, 1.0, 1000.0,
            1, t0, config.copy(legEquityPct = 0.1), rules.copy(minNotional = 1000.0))
        assertTrue(dust.isEmpty())
    }

    @Test
    fun `круг исполняется отдельными тактами а нетто включает обе комиссии`() {
        val engine = startedEngine()
        val leg = engine.state.value.legs.single { it.level == 0 }
        engine.onSnapshot(snap(leg.limitPrice, t0 + 5000), t0 + 5000)
        val filled = engine.state.value.legs.single { it.id == leg.id }
        assertEquals(Ihg3LegStatus.TP_PLACED, filled.status)
        assertEquals(leg.tpPrice, filled.tpPrice, 1e-12)
        engine.onSnapshot(snap(leg.tpPrice, t0 + 10_000), t0 + 10_000)
        val closed = engine.state.value.legs.single { it.id == leg.id }
        assertEquals(Ihg3LegStatus.CLOSED, closed.status)
        val expected = (closed.closePrice - closed.fillPrice) * closed.qty -
            closed.fillPrice * closed.qty * IHG3_MAKER - closed.closePrice * closed.qty * IHG3_MAKER
        assertEquals(expected, closed.netPnl, 1e-9)
        assertEquals(expected, engine.state.value.realizedPnl, 1e-9)
        assertTrue(engine.state.value.feesPaid > 0)
    }

    @Test
    fun `пустая сетка переякоряется только после двух дальних тиков`() {
        val engine = startedEngine()
        val oldAnchor = engine.state.value.anchorL
        engine.onSnapshot(snap(110.0, t0 + 5000), t0 + 5000)
        assertEquals(oldAnchor, engine.state.value.anchorL, 1e-12)
        engine.onSnapshot(snap(110.0, t0 + 15_000), t0 + 15_000)
        assertEquals(110.0, engine.state.value.anchorL, 1e-12)
        assertTrue(engine.state.value.legs.filter { it.activeEntry }.all { it.limitPrice < 110.0 })
    }

    @Test
    fun `якорь и TP при открытой позиции не двигаются`() {
        val engine = startedEngine()
        val leg = engine.state.value.legs.single { it.level == 0 }
        engine.onSnapshot(snap(leg.limitPrice, t0 + 5000), t0 + 5000)
        val before = engine.state.value
        val open = before.legs.single { it.id == leg.id }
        assertFalse(Ihg3Grid.mustReanchor(before.legs.filter { it.side == Ihg3Side.LONG }, 110.0, 1.0))
        assertEquals(before.anchorL, engine.state.value.anchorL, 1e-12)
        assertEquals(leg.tpPrice, open.tpPrice, 1e-12)
    }

    @Test
    fun `флип направления немедленно снимает неисполненные входы`() {
        val engine = startedEngine()
        engine.onSnapshot(snap(100.5, t0 + 5000, rising = false), t0 + 5000)
        assertEquals(Ihg3Direction.SHORT, engine.state.value.direction)
        assertTrue(engine.state.value.legs.filter { it.side == Ihg3Side.LONG && it.createdMs == t0 }
            .all { it.status == Ihg3LegStatus.CANCELLED })
    }

    @Test
    fun `дизастер закрывает цикл и включает карантин четыре часа`() {
        val engine = startedEngine()
        val stop = engine.state.value.disasterL
        val now = t0 + 5000
        engine.onSnapshot(snap(stop - 0.1, now), now)
        val state = engine.state.value
        assertTrue(state.openLegs(Ihg3Side.LONG).isEmpty())
        assertEquals(now + 4 * 3_600_000L, state.quarantineUntilMs)
        assertTrue(state.realizedPnl < 0)
    }

    @Test
    fun `тайм стоп закрывает позицию тейкером`() {
        val engine = startedEngine()
        val leg = engine.state.value.legs.single { it.level == 0 }
        engine.onSnapshot(snap(leg.limitPrice, t0 + 5000), t0 + 5000)
        val now = t0 + 25 * 3_600_000L
        engine.onSnapshot(snap(leg.limitPrice, now), now)
        assertTrue(engine.state.value.openLegs(Ihg3Side.LONG).isEmpty())
        assertTrue(engine.state.value.recentRounds.isNotEmpty())
    }

    @Test
    fun `funding учитывается в нетто платящей стороны`() {
        val engine = startedEngine()
        val leg = engine.state.value.legs.single { it.level == 0 }
        engine.onSnapshot(snap(leg.limitPrice, t0 + 5000), t0 + 5000)
        engine.onSnapshot(snap(leg.limitPrice, t0 + 10_000, funding = 0.001, nextFunding = t0 + 10_000), t0 + 10_000)
        assertTrue(engine.state.value.fundingPnl < 0)
        assertTrue(engine.state.value.realizedPnl < 0)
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
    fun `legacy снимок жестко отвергается а T4 не имеет задания`() {
        assertThrows(IllegalArgumentException::class.java) { ihg3StateFromJson("{\"schema\":2}") }
        val task = Ihg3ScanTask("b", "BTCUSDT", Ihg3Phase.T4)
        assertEquals(0L, task.bookPeriodMs)
        assertEquals("задание удалено · трафик 0", task.description)
    }
}
