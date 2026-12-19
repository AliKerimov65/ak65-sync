package com.cryptobot.app

import com.cryptobot.app.bybit.bybitFiniteDouble
import com.cryptobot.app.data.Candle
import com.cryptobot.app.engine.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class Ihg3EngineTest {
    private val t0 = 1_800_000_000_000L
    private val config = Ihg3Config("b", "BTCUSDT", paperEquityUsdt = 100.0, levels = 2)
    private val rules = Ihg3Rules(tickSize = 0.01, qtyStep = 0.001, minQty = 0.001, minNotional = 5.0)

    private fun candles(now: Long, interval: Long, count: Int = 80): List<Candle> =
        (0 until count).map { i ->
            val close = 100.0 + if (i % 2 == 0) 0.01 else -0.01
            Candle(now - (count - i) * interval, close, close + 0.02, close - 0.02, close, 1000.0)
        }

    private fun snap(price: Double, now: Long, mark: Double = 0.0,
        funding: Double = 0.0, nextFunding: Long = 0L, actualRules: Ihg3Rules? = rules) = Ihg3Snapshot(
        botId = "b", symbol = "BTCUSDT", price = price, priceAtMs = now, markPrice = mark,
        rules = actualRules, fundingRate8h = funding, nextFundingMs = nextFunding,
        turnover24h = 100_000_000.0, bid = price - 0.01, ask = price + 0.01,
        bookDepthUsdt = 2_000_000.0, bookAtMs = now,
        candles1m = candles(now, 60_000L), candles15m = candles(now, 900_000L),
        candles1h = candles(now, 3_600_000L), candles4h = candles(now, 14_400_000L),
    )

    private fun started(cfg: Ihg3Config = config): Ihg3Engine = Ihg3Engine(cfg, rules).also {
        it.start(); it.onSnapshot(snap(100.0, t0), t0)
    }

    @Test
    fun `P0 и две первые PostOnly ноги фиксируются по правилам инструмента`() {
        val state = started().state.value
        assertEquals(IHG3_ALGORITHM, state.algorithm)
        assertEquals(100.0, state.anchorL, 1e-12)
        assertEquals(100.0, state.anchorS, 1e-12)
        assertEquals(2, state.sessionLevels)
        assertEquals(1.25, state.sessionQty, 1e-12)
        assertEquals(99.5, state.legs.single { it.side == Ihg3Side.LONG && it.activeEntry }.limitPrice, 1e-12)
        assertEquals(100.5, state.legs.single { it.side == Ihg3Side.SHORT && it.activeEntry }.limitPrice, 1e-12)
        assertEquals(98.75, state.disasterL, 1e-12)
        assertEquals(101.25, state.disasterS, 1e-12)
        assertEquals(0, state.advisorScore)
        assertNull(state.runner)
    }

    @Test
    fun `следующая нога появляется только после fill и TP стоит на уровень ближе к P0`() {
        val engine = started()
        engine.onSnapshot(snap(99.5, t0 + 2_000), t0 + 2_000)
        var state = engine.state.value
        val open = state.openGridLegs(Ihg3Side.LONG).single()
        assertEquals(0, open.level)
        assertEquals(100.0, open.tpPrice, 1e-12)
        assertEquals(99.0, state.legs.single { it.side == Ihg3Side.LONG && it.activeEntry }.limitPrice, 1e-12)
        engine.onSnapshot(snap(100.0, t0 + 4_000), t0 + 4_000)
        state = engine.state.value
        assertEquals(0, state.openGridLegs(Ihg3Side.LONG).size)
        assertEquals("GRID_TP_L1", state.recentRounds.single().reason)
        assertTrue(state.recentRounds.single().netPnl > 0)
        assertEquals(1, state.legs.count { it.side == Ihg3Side.LONG && it.activeEntry })
    }

    @Test
    fun `рыночный с рождения PostOnly вход отклоняется`() {
        val engine = started()
        engine.onSnapshot(snap(98.5, t0 + 2_000), t0 + 2_000)
        assertEquals(0.0, engine.state.value.gridQty(Ihg3Side.LONG), 1e-12)
        assertTrue(engine.state.value.riskBlocks.any { it.contains("POSTONLY") })
    }

    @Test
    fun `нож снимает входы и запрещает лок`() {
        val engine = started()
        engine.onSnapshot(snap(99.5, t0 + 2_000), t0 + 2_000)
        engine.onSnapshot(snap(97.5, t0 + 4_000), t0 + 4_000)
        val state = engine.state.value
        assertTrue(state.knifeUntilMs > t0 + 4_000)
        assertEquals(0, state.legs.count { it.activeEntry })
        assertNull(state.lockSide)
        assertTrue(state.riskBlocks.any { it.contains("НОЖ") })
    }

    @Test
    fun `расхождение last и mark больше 0 и 3 процента включает нож`() {
        val engine = started()
        engine.onSnapshot(snap(100.0, t0 + 2_000, mark = 100.5), t0 + 2_000)
        assertTrue(engine.state.value.knifeUntilMs == 0L)
        assertTrue(engine.state.value.legs.none { it.activeEntry })
        assertTrue(engine.state.value.riskBlocks.any { it.contains("НОЖ") })
    }

    @Test
    fun `граница подтверждается 60 секунд и открывает хедж лок без убыточного закрытия`() {
        val engine = started()
        engine.onSnapshot(snap(100.5, t0 + 2_000), t0 + 2_000)
        engine.onSnapshot(snap(100.75, t0 + 4_000), t0 + 4_000)
        engine.onSnapshot(snap(101.25, t0 + 64_000), t0 + 64_000)
        assertNull(engine.state.value.lockSide)
        assertTrue(engine.state.value.breachSinceMs > 0)
        assertEquals(2, engine.state.value.openGridLegs(Ihg3Side.SHORT).size)
        engine.onSnapshot(snap(101.25, t0 + 124_000), t0 + 124_000)
        val state = engine.state.value
        assertEquals(Ihg3Side.LONG, state.lockSide)
        assertEquals(2.5, state.openLockLeg(Ihg3Side.LONG)?.qty ?: 0.0, 1e-12)
        assertEquals(2, state.openGridLegs(Ihg3Side.SHORT).size)
        assertTrue(state.recentRounds.none { it.netPnl < 0 })
        assertEquals(0, state.legs.count { it.activeEntry })
    }

    @Test
    fun `лок закрывается только после arm release и положительного лимита`() {
        val engine = started()
        engine.onSnapshot(snap(100.5, t0 + 2_000), t0 + 2_000)
        engine.onSnapshot(snap(100.75, t0 + 4_000), t0 + 4_000)
        engine.onSnapshot(snap(101.25, t0 + 64_000), t0 + 64_000)
        engine.onSnapshot(snap(101.25, t0 + 124_000), t0 + 124_000)
        val entry = engine.state.value.lockEntry
        engine.onSnapshot(snap(entry * 1.006, t0 + 126_000), t0 + 126_000)
        assertNotNull(engine.state.value.lockSide)
        assertFalse(engine.state.value.lockArmed)
        engine.onSnapshot(snap(entry * 1.002, t0 + 128_000), t0 + 128_000)
        val state = engine.state.value
        assertNull(state.lockSide)
        assertTrue(state.recentRounds.any { it.reason == "LOCK_TP" && it.netPnl > 0 })
        assertEquals(2, state.openGridLegs(Ihg3Side.SHORT).size)
    }

    @Test
    fun `убыточная корзина не закрывается автоматически`() {
        val engine = started()
        engine.onSnapshot(snap(99.5, t0 + 2_000), t0 + 2_000)
        engine.onSnapshot(snap(99.0, t0 + 200_000), t0 + 200_000)
        assertTrue(engine.state.value.floatingPnl < 0)
        assertTrue(engine.state.value.openGridLegs(Ihg3Side.LONG).isNotEmpty())
        assertTrue(engine.state.value.recentRounds.none { it.reason == "BASKET_NET_POSITIVE" })
    }

    @Test
    fun `корзина закрывается когда реализованный плюс покрывает плавающий минус и цель`() {
        val engine = started()
        engine.onSnapshot(snap(99.5, t0 + 2_000), t0 + 2_000)
        engine.onSnapshot(snap(100.0, t0 + 4_000), t0 + 4_000)
        engine.onSnapshot(snap(99.5, t0 + 6_000), t0 + 6_000)
        engine.onSnapshot(snap(100.0, t0 + 8_000), t0 + 8_000)
        assertTrue(engine.state.value.recentRounds.size >= 2)
        engine.onSnapshot(snap(99.5, t0 + 10_000), t0 + 10_000)
        engine.onSnapshot(snap(99.2, t0 + 12_000), t0 + 12_000)
        val state = engine.state.value
        assertTrue(state.recentRounds.any { it.reason == "BASKET_NET_POSITIVE" })
        assertEquals(0.0, state.floatingPnl, 1e-12)
        assertEquals(state.realizedPnl, state.basketBaseRealized, 1e-12)
    }

    @Test
    fun `ручное закрытие допускает убыток и очищает сессию`() {
        val engine = started()
        engine.onSnapshot(snap(99.5, t0 + 2_000), t0 + 2_000)
        assertTrue(engine.manualClose(98.0, t0 + 4_000))
        val state = engine.state.value
        assertFalse(state.running)
        assertEquals(0.0, state.anchorL, 1e-12)
        assertEquals(0, state.legs.count { it.openPosition || it.activeEntry })
        assertTrue(state.recentRounds.any { it.reason == "MANUAL_CLOSE" && it.netPnl < 0 })
        assertFalse(engine.manualClose(98.0, t0 + 6_000))
    }

    @Test
    fun `stop снимает только входы и сохраняет открытые ноги`() {
        val engine = started()
        engine.onSnapshot(snap(99.5, t0 + 2_000), t0 + 2_000)
        engine.stop(t0 + 4_000)
        assertFalse(engine.state.value.running)
        assertEquals(1, engine.state.value.openGridLegs(Ihg3Side.LONG).size)
        assertEquals(0, engine.state.value.legs.count { it.activeEntry })
    }

    @Test
    fun `restore сохраняет сессию и пропускает первый непроверенный fill`() {
        val engine = started()
        engine.onSnapshot(snap(99.5, t0 + 2_000), t0 + 2_000)
        val before = engine.state.value
        val restored = Ihg3Engine(config, rules, ihg3StateFromJson(ihg3StateToJson(before)))
        assertEquals(before.sessionQty, restored.state.value.sessionQty, 1e-12)
        assertEquals(before.anchorL, restored.state.value.anchorL, 1e-12)
        restored.onSnapshot(snap(99.0, t0 + 4_000), t0 + 4_000)
        assertEquals(1, restored.state.value.openGridLegs(Ihg3Side.LONG).size)
        assertTrue(restored.state.value.riskBlocks.any { it.contains("RESTORE") })
    }

    @Test
    fun `настройки открытой сессии не пересчитываются а пустая получает новый P0`() {
        val engine = started()
        engine.onSnapshot(snap(99.5, t0 + 2_000), t0 + 2_000)
        val before = engine.state.value
        engine.updateConfig(config.copy(levels = 4, gridStepPct = 1.0, leverage = 10))
        assertEquals(before.anchorL, engine.state.value.anchorL, 1e-12)
        assertEquals(before.sessionQty, engine.state.value.sessionQty, 1e-12)
        engine.manualClose(99.5, t0 + 4_000)
        engine.updateConfig(config.copy(levels = 4, gridStepPct = 1.0, leverage = 10))
        assertEquals(0.0, engine.state.value.anchorL, 1e-12)
    }

    @Test
    fun `минимальный лот и плановый минус 50 процентов маржи fail closed`() {
        val small = Ihg3Grid.sizing(100.0, config.copy(paperEquityUsdt = 5.0, leverage = 1), rules)
        assertTrue(small.block.contains("minQty/minNotional"))
        val risky = Ihg3Grid.sizing(100.0,
            config.copy(paperEquityUsdt = 100.0, leverage = 100, levels = 20, gridStepPct = 10.0), rules)
        assertTrue(risky.block.contains("50% маржи"))
        val engine = started(config.copy(paperEquityUsdt = 100.0, leverage = 100, levels = 20, gridStepPct = 10.0))
        assertEquals(0.0, engine.state.value.anchorL, 1e-12)
    }

    @Test
    fun `фактические tick и qty правила применяются из снимка Bybit`() {
        val actual = Ihg3Rules(tickSize = 0.25, qtyStep = 0.5, minQty = 0.5, minNotional = 5.0)
        val engine = Ihg3Engine(config, rules)
        engine.start(); engine.onSnapshot(snap(100.0, t0, actualRules = actual), t0)
        val state = engine.state.value
        assertEquals(1.0, state.sessionQty, 1e-12)
        assertEquals(99.5, state.legs.single { it.side == Ihg3Side.LONG && it.activeEntry }.limitPrice, 1e-12)
    }

    @Test
    fun `состояние сериализуется с lock knife и basket baseline`() {
        val state = Ihg3State(botId = "b", symbol = "BTCUSDT", equity = 100.0,
            sessionQty = 1.25, sessionLevels = 2, sessionStepPct = 0.5,
            sessionMargin = 100.0, sessionLeverage = 5, basketBaseRealized = 3.0,
            knifeUntilMs = t0 + 120_000, lockSide = Ihg3Side.LONG,
            lockEntry = 101.0, lockPeakPct = 0.006, lockArmed = true)
        val restored = ihg3StateFromJson(ihg3StateToJson(state))
        assertEquals(1.25, restored.sessionQty, 1e-12)
        assertEquals(Ihg3Side.LONG, restored.lockSide)
        assertTrue(restored.lockArmed)
        assertEquals(3.0, restored.basketBaseRealized, 1e-12)
        assertThrows(IllegalArgumentException::class.java) {
            ihg3StateFromJson(JSONObject(ihg3StateToJson(state)).apply { put("schema", 2) }.toString())
        }
    }

    @Test
    fun `конфигурация сохраняет N шаг цель и плечо с проверкой Bybit`() {
        val custom = config.copy(leverage = 100, levels = 12, gridStepPct = 0.8, basketTargetPct = 0.7).normalized()
        val restored = ihg3ConfigFromJson(ihg3ConfigToJson(custom))
        assertEquals(100, restored.leverage)
        assertEquals(12, restored.levels)
        assertEquals(0.8, restored.gridStepPct, 1e-12)
        assertEquals(0.7, restored.basketTargetPct, 1e-12)
        assertNull(ihgLeverageError(100, 100))
        assertNotNull(ihgLeverageError(101, 100))
        assertNotNull(ihgLeverageError(10, null))
        assertEquals(custom, hedgeGridIhgConfig(custom))
    }

    @Test
    fun `прямая маржа ноги сохраняется а старый sizing не меняется`() {
        val legacy = Ihg3Grid.sizing(100.0, config, rules)
        assertEquals(1.25, legacy.qty, 1e-12)
        val direct = config.copy(marginPerLegUsdt = 10.0)
        assertEquals(0.5, Ihg3Grid.sizing(100.0, direct, rules).qty, 1e-12)
        val restored = ihg3ConfigFromJson(ihg3ConfigToJson(direct))
        assertEquals(10.0, restored.marginPerLegUsdt, 1e-12)
        val oldJson = JSONObject(ihg3ConfigToJson(config).toString()).apply { remove("marginPerLegUsdt") }
        assertEquals(0.0, ihg3ConfigFromJson(oldJson).marginPerLegUsdt, 1e-12)
        assertEquals(legacy.qty, Ihg3Grid.sizing(100.0, ihg3ConfigFromJson(oldJson), rules).qty, 1e-12)
    }

    @Test
    fun `legacy snapshot отдаёт running для автозапуска даже при отклонении торговой схемы`() {
        val legacy = JSONObject().apply { put("schema", 2); put("running", true) }.toString()
        assertTrue(ihg3RunningFlag(legacy))
        assertFalse(ihg3RunningFlag("{\"schema\":3,\"running\":false}"))
        assertFalse(ihg3RunningFlag("broken"))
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
