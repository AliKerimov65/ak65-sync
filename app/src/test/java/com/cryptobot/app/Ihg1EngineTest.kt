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
    fun `ATR EMA и равная линейная лестница ограничивают дальнюю ногу N шагами`() {
        val candles = (0 until 40).map { i -> Candle(t0 + i * 3_600_000L, 100.0, 101.0, 99.0, 100.0, 1.0) }
        assertEquals(1.5, Ihg1Grid.adaptiveStep(candles, config)!!, 1e-12)
        val levels = Ihg1Grid.levels(100.0, 0.5, 5)
        assertEquals(99.5, levels.first[0], 1e-12)
        assertEquals(101.0, levels.second[1], 1e-12)
        assertEquals(97.5, levels.first.last(), 1e-12)
        assertEquals(102.5, levels.second.last(), 1e-12)
    }

    @Test
    fun `bootstrap создаёт независимые двусторонние заявки с реальным sizing`() {
        val state = started().state.value
        assertEquals(IHG1_ALGORITHM, state.algorithm)
        assertEquals(100.0, state.anchorPrice, 1e-12)
        assertEquals(0.5, state.baseStepPct, 1e-12)
        assertEquals(0.5, state.gridStepPct, 1e-12)
        assertEquals(2, state.activeOrders(Ihg1Side.LONG).size)
        assertEquals(2, state.activeOrders(Ihg1Side.SHORT).size)
        assertEquals(5.025, state.activeOrders().first().qty, 1e-12)
        assertEquals(99.5, state.activeOrders(Ihg1Side.LONG).single { it.level == 1 }.limitPrice, 1e-12)
    }

    @Test
    fun `fill создаёт общий TP стороны с положительным нетто вместо HEDGE`() {
        val engine = started()
        engine.onSnapshot(snap(99.5, t0 + 2_000), t0 + 2_000)
        val state = engine.state.value
        val position = state.openOrders(Ihg1Side.LONG).single()
        assertEquals(Ihg1OrderKind.GRID, position.kind)
        assertEquals(99.5, position.fillPrice, 1e-12)
        val tp = state.takeProfit(Ihg1Side.LONG)!!
        assertEquals(position.qty, tp.qty, 1e-12)
        assertTrue(tp.limitPrice > position.fillPrice)
        assertTrue(state.sideNetAt(Ihg1Side.LONG, tp.limitPrice) > 0.0)
        assertNull(state.takeProfit(Ihg1Side.SHORT))
        assertTrue(state.orders.none { it.status == Ihg1OrderStatus.PLACED && it.kind == Ihg1OrderKind.HEDGE })
        assertEquals(0, state.recentRounds.size)
    }

    @Test
    fun `TP равен безубыточности плюс половина ATR независимо от маржи`() {
        val engine = started()
        engine.onSnapshot(snap(99.5, t0 + 2_000), t0 + 2_000)
        val state = engine.state.value
        val open = state.openOrders(Ihg1Side.LONG)
        val breakEven = Ihg1Grid.sideBreakEvenPrice(Ihg1Side.LONG, open, state.fundingL)!!
        val tp = state.takeProfit(Ihg1Side.LONG)!!
        assertEquals(0.0, state.sideNetAt(Ihg1Side.LONG, breakEven), 1e-8)
        assertEquals(breakEven * 1.0025, tp.limitPrice, 0.0001)
        assertTrue(state.sideNetAt(Ihg1Side.LONG, tp.limitPrice) > 0.0)
    }

    @Test
    fun `вторая нога пересчитывает TP от новой средней и суммарного qty`() {
        val engine = started()
        engine.onSnapshot(snap(99.5, t0 + 2_000), t0 + 2_000)
        val first = engine.state.value
        val oldTp = first.takeProfit(Ihg1Side.LONG)!!
        engine.onSnapshot(snap(98.7, t0 + 4_000), t0 + 4_000)
        val state = engine.state.value
        assertEquals(2, state.openOrders(Ihg1Side.LONG).size)
        val tp = state.takeProfit(Ihg1Side.LONG)!!
        assertEquals(state.qty(Ihg1Side.LONG), tp.qty, 1e-9)
        assertTrue(tp.limitPrice != oldTp.limitPrice)
        assertEquals(Ihg1OrderStatus.CANCELLED, state.orders.single { it.id == oldTp.id }.status)
        assertTrue(state.sideNetAt(Ihg1Side.LONG, tp.limitPrice) > 0.0)
        assertTrue(state.orders.none { it.status == Ihg1OrderStatus.PLACED && it.kind == Ihg1OrderKind.HEDGE })
    }

    @Test
    fun `TP закрывает всю сторону с положительным нетто даже на knife`() {
        val engine = started()
        engine.onSnapshot(snap(99.5, t0 + 2_000), t0 + 2_000)
        val tp = engine.state.value.takeProfit(Ihg1Side.LONG)!!
        engine.onSnapshot(snap(tp.limitPrice, t0 + 4_000, ask = tp.limitPrice * 1.002), t0 + 4_000)
        val state = engine.state.value
        assertTrue(state.knife)
        assertTrue(state.openOrders(Ihg1Side.LONG).isEmpty())
        assertNull(state.takeProfit(Ihg1Side.LONG))
        val round = state.recentRounds.single { it.reason == "SIDE_TP" }
        assertTrue(round.netPnl > 0.0)
        assertTrue(state.tradeEvents.any { it.type == Ihg1EventType.SIDE_TP })
        assertEquals(Ihg1OrderStatus.CLOSED, state.orders.single { it.id == tp.id }.status)
    }

    @Test
    fun `Trailing Up сдвигает сетку до исполнения крайнего уровня`() {
        val engine = started()
        val lowestBuy = engine.state.value.activeOrders(Ihg1Side.LONG).minByOrNull { it.limitPrice }!!.id
        engine.onSnapshot(snap(101.5, t0 + 2_000), t0 + 2_000)
        val state = engine.state.value
        assertTrue(state.tradeEvents.any { it.type == Ihg1EventType.TRAIL_UP })
        assertEquals(Ihg1OrderStatus.CANCELLED, state.orders.single { it.id == lowestBuy }.status)
        assertTrue(state.orders.any { it.kind == Ihg1OrderKind.GRID && it.side == Ihg1Side.SHORT && it.limitPrice > 101.5 })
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
    fun `restore отменяет pending HEDGE и сохраняет открытые позиции до общих TP`() {
        val engine = started()
        engine.onSnapshot(snap(99.5, t0 + 2_000), t0 + 2_000)
        val current = engine.state.value
        val long = current.openOrders(Ihg1Side.LONG).single()
        val oldShort = long.copy(id = "legacy-short-open", side = Ihg1Side.SHORT, kind = Ihg1OrderKind.HEDGE,
            status = Ihg1OrderStatus.FILLED, fillPrice = 100.0)
        val pending = long.copy(id = "legacy-hedge-pending", side = Ihg1Side.SHORT, kind = Ihg1OrderKind.HEDGE,
            status = Ihg1OrderStatus.PLACED, fillPrice = 0.0, filledMs = 0L)
        val restored = Ihg1Engine(config, restored = current.copy(orders = current.orders + oldShort + pending))
        restored.start()
        restored.onSnapshot(snap(100.0, t0 + 4_000), t0 + 4_000)
        assertEquals(Ihg1OrderStatus.CANCELLED, restored.state.value.orders.single { it.id == pending.id }.status)
        assertEquals(2, restored.state.value.openOrders().size)
        restored.onSnapshot(snap(99.75, t0 + 6_000), t0 + 6_000)
        assertNotNull(restored.state.value.takeProfit(Ihg1Side.LONG))
        assertNotNull(restored.state.value.takeProfit(Ihg1Side.SHORT))
        assertEquals(2, restored.state.value.openOrders().size)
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
        assertEquals(engine.state.value.gridStepPct, restored.gridStepPct, 1e-12)
        assertEquals(IHG1_ALGORITHM, restored.algorithm)
        assertEquals(0.5, ihg1ConfigFromJson(ihg1ConfigToJson(config)).takeProfitAtrMult, 1e-12)
    }

    @Test
    fun `flat сетка перестраивается при смене ATR шага и хранит фактический шаг`() {
        val engine = Ihg1Engine(config.copy(stepRefreshMinutes = 1))
        engine.start(); engine.onSnapshot(snap(100.0, t0), t0)
        val oldIds = engine.state.value.activeOrders().map { it.id }.toSet()
        val candles = (0 until 40).map { i -> Candle(t0 + i * 3_600_000L, 100.0, 101.0, 99.0, 100.0, 1.0) }
        engine.onSnapshot(snap(100.0, t0 + 60_000L, candles1h = candles), t0 + 60_000L)
        val state = engine.state.value
        assertEquals(1.5, state.baseStepPct, 1e-12)
        assertEquals(1.5, state.gridStepPct, 1e-12)
        assertEquals(100.0, state.anchorPrice, 1e-12)
        assertEquals(98.5, state.activeOrders(Ihg1Side.LONG).single { it.level == 1 }.limitPrice, 1e-12)
        assertEquals(101.5, state.activeOrders(Ihg1Side.SHORT).single { it.level == 1 }.limitPrice, 1e-12)
        assertTrue(state.activeOrders().none { it.id in oldIds })
    }

    @Test
    fun `открытая нога запрещает перецентровку и сохраняет прежнюю сетку`() {
        val engine = Ihg1Engine(config.copy(stepRefreshMinutes = 1))
        engine.start(); engine.onSnapshot(snap(100.0, t0), t0)
        engine.onSnapshot(snap(99.5, t0 + 2_000), t0 + 2_000)
        val before = engine.state.value.activeOrders().map { it.id to it.limitPrice }.toMap()
        val candles = (0 until 40).map { i -> Candle(t0 + i * 3_600_000L, 100.0, 101.0, 99.0, 100.0, 1.0) }
        engine.onSnapshot(snap(99.5, t0 + 60_000L, candles1h = candles), t0 + 60_000L)
        val state = engine.state.value
        assertEquals(1, state.openOrders(Ihg1Side.LONG).size)
        assertEquals(1.5, state.baseStepPct, 1e-12)
        assertEquals(0.5, state.gridStepPct, 1e-12)
        assertEquals(100.0, state.anchorPrice, 1e-12)
        assertEquals(before, state.activeOrders().map { it.id to it.limitPrice }.toMap())
        assertNotNull(state.takeProfit(Ihg1Side.LONG))
    }

    @Test
    fun `legacy flat сетка восстанавливается и безопасно перецентрируется после gap`() {
        val original = started().state.value.copy(algorithm = IHG1_LEGACY_ALGORITHM, gridStepPct = 0.0)
        val engine = Ihg1Engine(config, restored = original)
        engine.start()
        engine.onSnapshot(snap(100.0, t0 + 2_000), t0 + 2_000)
        assertEquals(0.0, engine.state.value.gridStepPct, 1e-12)
        engine.onSnapshot(snap(100.0, t0 + 4_000), t0 + 4_000)
        val state = engine.state.value
        assertEquals(IHG1_ALGORITHM, state.algorithm)
        assertEquals(0.5, state.gridStepPct, 1e-12)
        assertEquals(100.0, state.anchorPrice, 1e-12)
        assertTrue(state.openOrders().isEmpty())
        assertEquals(4, state.activeOrders().size)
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
