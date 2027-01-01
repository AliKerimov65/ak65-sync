package com.cryptobot.app

import com.cryptobot.app.data.Candle
import com.cryptobot.app.engine.IHG3_ALGORITHM
import com.cryptobot.app.engine.IHG3_GCX_ALGORITHM
import com.cryptobot.app.engine.Ihg3Grid
import com.cryptobot.app.engine.Ihg3Rules
import com.cryptobot.app.engine.Ihg3Side
import com.cryptobot.app.engine.Ihg3Round
import com.cryptobot.app.engine.Ihg3State
import com.cryptobot.app.engine.ihg3StateFromJson
import com.cryptobot.app.engine.ihg3StateToJson
import com.cryptobot.app.research.FundingPoint
import com.cryptobot.app.research.LabTrade
import com.cryptobot.app.research.ProfitabilityReport
import com.cryptobot.app.research.ReplayCursor
import com.cryptobot.app.research.ReplayHistory
import com.cryptobot.app.research.aggregateClosed
import com.cryptobot.app.research.replayIhg
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfitabilityLabTest {
    private val t0 = 1_800_000_000_000L

    private fun trade(net: Double, risk: Double, reason: String) = LabTrade(
        IHG3_ALGORITHM, "BTCUSDT", "LONG", "GRID", "1", t0, t0 + 60_000,
        net + 1.0, net, 1.0, 0.0, reason, risk, 1.5, 0.5,
    )

    @Test
    fun `метрики считают PF EV R и closed drawdown без подмены бесконечности`() {
        val trades = listOf(trade(20.0, 10.0, "TP"), trade(-5.0, 10.0, "SL"))
        val summary = ProfitabilityReport.summarize("IHG", "BTCUSDT", trades)
        assertEquals(2, summary.closed)
        assertEquals(4.0, summary.profitFactor!!, 1e-12)
        assertEquals(0.75, summary.evR!!, 1e-12)
        assertEquals(5.0, summary.maxClosedDrawdown, 1e-12)
        assertEquals("TP" in summary.reasons, true)
        assertTrue(ProfitabilityReport.csv(trades).contains("riskUsdt"))
        assertTrue(summary.toJson().getDouble("profitFactor") > 0)
    }

    @Test
    fun `агрегаты используют только полные закрытые окна`() {
        val bars = (0 until 11).map {
            Candle(t0 + it * 60_000L, 100.0 + it, 101.0 + it, 99.0 + it, 100.5 + it, 10.0)
        }
        val aggregated = aggregateClosed(bars, 300_000L)
        assertEquals(2, aggregated.size)
        assertEquals(50.0, aggregated[0].volume, 1e-12)
        assertEquals(bars[4].close, aggregated[0].close, 1e-12)
    }

    @Test
    fun `funding не подставляется из будущего до наступления события`() {
        val bars = (0 until 2).map { Candle(t0 + it * 60_000L, 100.0, 101.0, 99.0, 100.0, 1.0) }
        val fundingAt = t0 + 120_000L
        val history = ReplayHistory(bars, listOf(FundingPoint(fundingAt, 0.001)))
        val cursor = ReplayCursor(history)
        assertEquals(fundingAt, cursor.frame(0).nextFundingMs)
        assertEquals(fundingAt, cursor.frame(1).nextFundingMs)
        assertEquals(0.001, cursor.frame(1).fundingRate, 1e-12)
    }

    @Test
    fun `карточка кампании и риск переживают сериализацию`() {
        val round = Ihg3Round("r1", Ihg3Side.LONG, 101.0, t0 + 60_000, 2.0,
            qty = 1.0, entryFees = 0.02, exitFee = 0.03, reason = "GRID_TP_L1",
            cycleId = "7", component = "GRID", openedMs = t0, grossPnl = 2.05,
            mfeUsdt = 3.0, maeUsdt = 1.0, riskUsdt = 4.0)
        val state = Ihg3State(botId = "b", symbol = "BTCUSDT", equity = 1000.0, recentRounds = listOf(round))
        val restored = ihg3StateFromJson(ihg3StateToJson(state)).recentRounds.single()
        assertEquals("7", restored.cycleId)
        assertEquals(t0, restored.openedMs)
        assertEquals(2.05, restored.grossPnl, 1e-12)
        assertEquals(3.0, restored.mfeUsdt, 1e-12)
        assertEquals(1.0, restored.maeUsdt, 1e-12)
        assertEquals(4.0, restored.riskUsdt, 1e-12)
    }

    @Test
    fun `фиксированная grid нога сохраняет риск и TP на предыдущем уровне`() {
        val rules = Ihg3Rules(tickSize = 0.01, qtyStep = 0.001)
        val leg = Ihg3Grid.entry("b", "1", Ihg3Side.LONG, 0, 100.0, 0.5, 0.1, t0, rules)!!
        assertEquals(99.5, leg.limitPrice, 1e-12)
        assertEquals(100.0, leg.tpPrice, 1e-12)
        assertTrue(leg.riskUsdt > 0)
        assertEquals(0.05, Ihg3Grid.maxBoundaryLoss(100.0, 0.1, 2, 0.5), 1e-12)
    }

    @Test
    fun `GCX replay использует то же ядро и не создаёт hedge записей`() {
        val bars = (0 until 2_400).map { i ->
            val price = 100.0 + 3.0 * kotlin.math.sin(i / 35.0) + 0.4 * kotlin.math.sin(i / 7.0)
            Candle(t0 + i * 60_000L, price, price + 0.08, price - 0.08, price, 100.0)
        }
        val result = replayIhg("BTCUSDT", ReplayHistory(bars, emptyList()),
            Ihg3Rules(tickSize = 0.01, qtyStep = 0.001), 2.0, 1000.0, "GCX")
        assertEquals(IHG3_GCX_ALGORITHM, result.state.algorithm)
        assertTrue(result.state.gcxInitialized)
        assertTrue(result.trades.all { it.component != "HEDGE" })
        assertTrue(result.state.legs.none { it.isLock && it.openPosition })
    }
}
