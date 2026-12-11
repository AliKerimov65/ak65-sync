package com.cryptobot.app

import com.cryptobot.app.bybit.BybitApi
import com.cryptobot.app.bybit.BybitEnv
import com.cryptobot.app.data.ActaConfig
import com.cryptobot.app.data.ActaTradePlan
import com.cryptobot.app.data.Candle
import com.cryptobot.app.engine.ActaBotEngine
import com.cryptobot.app.engine.actaDirectionalSlotAvailable
import com.cryptobot.app.engine.occupiedExchangeSymbols
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs

class ActaArchitectureGatesTest {

    private fun armedPlan(id: String, symbol: String, dir: Int) = ActaTradePlan(
        decisionId = "D$id", cycleId = "B$id", symbol = symbol, dir = dir,
        module = "TREND", regime = "Тренд", score = 0.8, atrPct = 0.4,
        stopPct = 0.624, tp1Pct = 0.592, trailMult = 1.48,
        makerFeeRate = 0.0002, takerFeeRate = 0.00055, feeRatesLive = true,
        spreadPct = 0.01, costPct = 0.095, createdMs = 1_000L, expiresMs = 99_000L,
    )

    @Test
    fun armedPlansConsumeDirectionalSlotsBeforePositionExists() {
        val campaigns = listOf(
            ActaConfig("brain-1", "BTCUSDT", plan = armedPlan("1", "BTCUSDT", 1)),
            ActaConfig("brain-2", "ETHUSDT", plan = armedPlan("2", "ETHUSDT", 1)),
        )
        assertFalse("два вооружённых лонга уже занимают направленный лимит",
            actaDirectionalSlotAvailable(1, campaigns) { null })
        assertTrue("противоположное направление остаётся доступным",
            actaDirectionalSlotAvailable(-1, campaigns) { null })
        assertTrue(actaDirectionalSlotAvailable(1, campaigns.take(1)) { null })
    }

    @Test
    fun occupancyReadsActiveOrderSymbolInsteadOfOrderId() {
        val order = JSONObject()
            .put("orderId", "XRPUSDT") // регрессия: идентификатор не является символом
            .put("symbol", "ETHUSDT")
            .put("orderStatus", "New")
        val occupied = occupiedExchangeSymbols(listOf("BTCUSDT"), listOf(order))
        assertEquals(setOf("BTCUSDT", "ETHUSDT"), occupied)
        assertFalse("XRPUSDT" in occupied)
    }

    @Test
    fun brainPlanCannotBypassPortfolioHalt() = runBlocking {
        val t0 = 1_700_000_000_000L
        val rnd = Random(17)
        var price = 100.0
        val candles = (0 until 600).map { i ->
            val open = price
            val close = open * (1 + 0.0005 + rnd.nextGaussian() * 0.002)
            val candle = Candle(t0 + i * ActaBotEngine.BAR_MS, open,
                maxOf(open, close) * 1.001, minOf(open, close) * 0.999, close,
                100.0 * (1 + abs(rnd.nextGaussian()) * 0.2))
            price = close
            candle
        }
        val candles15 = candles.chunked(3).filter { it.size == 3 }.map { g ->
            Candle(g.first().startTime, g.first().open, g.maxOf { it.high },
                g.minOf { it.low }, g.last().close, g.sumOf { it.volume })
        }
        val plan = armedPlan("guard", "TESTUSDT", 1).copy(
            createdMs = t0, expiresMs = t0 + 600 * ActaBotEngine.BAR_MS)
        val engine = ActaBotEngine(
            ActaConfig(id = "brain-guard", symbol = "TESTUSDT", paperMode = true, plan = plan),
            BybitApi("", "", BybitEnv.MAINNET)) {}
        engine.portfolioHalt = true
        engine.start()
        engine.onCandles5(candles)
        engine.onCandles15(candles15)
        val now = candles.last().startTime + ActaBotEngine.BAR_MS
        engine.onTick(candles.last().close, 0.005, now)

        assertTrue("план мозга обязан уважать портфельный стоп: ${engine.state.value.lastReject}",
            engine.state.value.lastReject.startsWith("HALT_DAY"))
        assertNull(engine.state.value.pending)
        assertNull(engine.state.value.pos)
    }
}
