package com.cryptobot.app

import com.cryptobot.app.data.Candle
import com.cryptobot.app.engine.*
import org.junit.Assert.*
import org.junit.Test

class Ihg1EngineTest {
    private val t0 = 1_800_000_000_000L
    private val config = Ihg1Config("ihg1-test", "BTCUSDT", paperEquityUsdt = 1000.0,
        marginPerLegUsdt = 50.0, leverage = 10, levels = 2)
    private val rules = Ihg1Rules(tickSize = 0.0001, qtyStep = 0.001, minQty = 0.001, minNotional = 1.0)

    private fun snap(price: Double, at: Long, bid: Double = price * 0.9999, ask: Double = price * 1.0001,
        candles1m: List<Candle> = emptyList(), candles1h: List<Candle> = emptyList()) = Ihg1Snapshot(
        botId = config.id, symbol = config.symbol, price = price, priceAtMs = at, markPrice = price,
        rules = rules, bid = bid, ask = ask, candles1m = candles1m, candles1h = candles1h)

    private fun started(): Ihg1Engine {
        val engine = Ihg1Engine(config)
        engine.start(); engine.onSnapshot(snap(100.0, t0), t0)
        return engine
    }

    @Test
    fun `ATR EMA и sqrt лестница соответствуют источнику`() {
        val candles = (0 until 40).map { i -> Candle(t0 + i * 3_600_000L, 100.0, 101.0, 99.0, 100.0, 1.0) }
        assertEquals(1.5, Ihg1Grid.adaptiveStep(candles, config)!!, 1e-12)
        val levels = Ihg1Grid.levels(100.0, 0.5, 2)
        assertEquals(99.5, levels.first[0], 1e-12)
        assertEquals(100.0 * (1.0 + (0.5 + 0.5 * kotlin.math.sqrt(2.0)) / 100.0), levels.second[1], 1e-12)
    }

    @Test
    fun `bootstrap создаёт независимые двусторонние заявки с реальным sizing`() {
        val state = started().state.value
        assertEquals(IHG1_ALGORITHM, state.algorithm)
        assertEquals(100.0, state.anchorPrice, 1e-12)
        assertEquals(0.5, state.baseStepPct, 1e-12)
        assertEquals(2, state.activeOrders(Ihg1Side.LONG).size)
        assertEquals(2, state.activeOrders(Ihg1Side.SHORT).size)
        assertEquals(5.0, state.activeOrders().first().qty, 1e-12)
        assertEquals(99.5, state.activeOrders(Ihg1Side.LONG).single { it.level == 1 }.limitPrice, 1e-12)
    }

    @Test
    fun `fill открывает позицию и противоположную HEDGE заявку без ложного TP`() {
        val engine = started()
        engine.onSnapshot(snap(99.5, t0 + 2_000), t0 + 2_000)
        val state = engine.state.value
        val position = state.openOrders(Ihg1Side.LONG).single()
        assertEquals(Ihg1OrderKind.GRID, position.kind)
        assertEquals(99.5, position.fillPrice, 1e-12)
        val hedge = state.activeOrders(Ihg1Side.SHORT).single { it.kind == Ihg1OrderKind.HEDGE }
        assertEquals(99.9975, hedge.limitPrice, 1e-12)
        assertEquals(position.qty, hedge.qty, 1e-12)
        assertTrue(state.tradeEvents.any { it.type == Ihg1EventType.HEDGE_ENTRY || it.type == Ihg1EventType.GRID_ENTRY })
        assertEquals(0, state.recentRounds.size)
    }

    @Test
    fun `fill cooldown не создаёт вторую hedge заявку за пять секунд`() {
        val engine = started()
        engine.onSnapshot(snap(99.5, t0 + 2_000), t0 + 2_000)
        assertEquals(1, engine.state.value.activeOrders().count { it.kind == Ihg1OrderKind.HEDGE })
        engine.onSnapshot(snap(98.7, t0 + 4_000), t0 + 4_000)
        assertEquals(2, engine.state.value.openOrders(Ihg1Side.LONG).size)
        assertEquals(1, engine.state.value.activeOrders().count { it.kind == Ihg1OrderKind.HEDGE })
    }

    @Test
    fun `Trailing Up сдвигает сетку до исполнения крайнего уровня`() {
        val engine = started()
        val lowestBuy = engine.state.value.activeOrders(Ihg1Side.LONG).minByOrNull { it.limitPrice }!!.id
        engine.onSnapshot(snap(101.5, t0 + 2_000), t0 + 2_000)
        val state = engine.state.value
        assertTrue(state.tradeEvents.any { it.type == Ihg1EventType.TRAIL_UP })
        assertEquals(Ihg1OrderStatus.CANCELLED, state.orders.single { it.id == lowestBuy }.status)
        assertTrue(state.orders.any { it.kind == Ihg1OrderKind.GRID && it.side == Ihg1Side.SHORT && it.limitPrice > 101.7 })
    }

    @Test
    fun `нож сохраняет заявки но запрещает трейлинг и новый bootstrap`() {
        val engine = Ihg1Engine(config); engine.start()
        engine.onSnapshot(snap(100.0, t0, bid = 100.0, ask = 100.2), t0)
        assertTrue(engine.state.value.knife)
        assertEquals(0, engine.state.value.activeOrders().size)
        assertEquals(Ihg1Phase.T3, engine.state.value.phase)
        assertTrue(engine.state.value.riskBlocks.any { it.contains("НОЖ") })
    }

    @Test
    fun `риск пауза не закрывает убыточную сторону автоматически`() {
        val engine = started()
        engine.onSnapshot(snap(99.5, t0 + 2_000), t0 + 2_000)
        engine.onSnapshot(snap(90.0, t0 + 8_000), t0 + 8_000)
        val state = engine.state.value
        assertTrue(state.sideBlocked(Ihg1Side.LONG, config.maxUnrealizedLossPct))
        assertTrue(state.openOrders(Ihg1Side.LONG).isNotEmpty())
        assertTrue(state.riskBlocks.any { it.contains("РИСК LONG") })
        assertTrue(state.recentRounds.isEmpty())
    }

    @Test
    fun `ручное закрытие допускает убыток и очищает только IHG1 сессию`() {
        val engine = started()
        engine.onSnapshot(snap(99.5, t0 + 2_000), t0 + 2_000)
        assertTrue(engine.manualClose(95.0, t0 + 4_000))
        val state = engine.state.value
        assertFalse(state.running)
        assertEquals(0.0, state.anchorPrice, 1e-12)
        assertTrue(state.openOrders().isEmpty()); assertTrue(state.activeOrders().isEmpty())
        assertTrue(state.recentRounds.isNotEmpty())
        assertTrue(state.realizedPnl < 0)
        assertTrue(state.recentRounds.all { it.reason == "MANUAL_CLOSE" })
        assertFalse(engine.manualClose(95.0, t0 + 6_000))
    }

    @Test
    fun `stop сохраняет заявки и открытый риск без дальнейшего исполнения`() {
        val engine = started()
        val active = engine.state.value.activeOrders().size
        engine.stop(t0 + 2_000)
        assertEquals(active, engine.state.value.activeOrders().size)
        engine.onSnapshot(snap(99.0, t0 + 4_000), t0 + 4_000)
        assertTrue(engine.state.value.openOrders().isEmpty())
        assertFalse(engine.state.value.running)
    }

    @Test
    fun `restore пропускает непроверенный gap и продолжает со следующего тика`() {
        val engine = started()
        val raw = ihg1StateToJson(engine.state.value)
        val restored = ihg1StateFromJson(raw)
        val resumed = Ihg1Engine(config, restored = restored)
        resumed.start()
        resumed.onSnapshot(snap(99.5, t0 + 2_000), t0 + 2_000)
        assertTrue(resumed.state.value.openOrders().isEmpty())
        assertTrue(resumed.state.value.riskBlocks.any { it.contains("RESTORE/GAP") })
        resumed.onSnapshot(snap(99.5, t0 + 4_000), t0 + 4_000)
        assertEquals(1, resumed.state.value.openOrders(Ihg1Side.LONG).size)
    }

    @Test
    fun `сериализация и заморозка sizing открытой сессии`() {
        val engine = started()
        engine.updateConfig(config.copy(marginPerLegUsdt = 100.0, levels = 10))
        assertEquals(2, engine.state.value.sessionLevels)
        assertEquals(50.0, engine.state.value.sessionMarginPerLeg, 1e-12)
        val restored = ihg1StateFromJson(ihg1StateToJson(engine.state.value))
        assertEquals(engine.state.value.orders.map { it.id }, restored.orders.map { it.id })
        assertEquals(engine.state.value.baseStepPct, restored.baseStepPct, 1e-12)
        assertEquals(IHG1_ALGORITHM, restored.algorithm)
    }

    @Test
    fun `заявки меньше биржевого минимума отклоняются fail closed`() {
        val engine = Ihg1Engine(config)
        engine.start()
        engine.onSnapshot(snap(100.0, t0).let { it.copy(rules = rules.copy(minNotional = 1000.0)) }, t0)
        assertTrue(engine.state.value.activeOrders().isEmpty())
        assertTrue(engine.state.value.openOrders().isEmpty())
    }
}
