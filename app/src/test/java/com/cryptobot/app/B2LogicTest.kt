package com.cryptobot.app

import com.cryptobot.app.capsule.B2Logic
import com.cryptobot.app.capsule.CapsuleCommon
import com.cryptobot.app.data.Candle
import com.cryptobot.app.data.Ticker
import com.cryptobot.app.engine.SimFillModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class B2LogicTest {
    private val rules = B2Logic.Rules(0.01, 0.001, 0.001, 1_000_000.0, 10.0)
    private fun signal(opposite: Double = 105.0) = B2Logic.Signal(
        "TEST|LO|L|123", "TESTUSDT", true, 100.0, opposite, 99.0,
        1.0, 1.0, 4.0, 123L, 456L)
    private fun ticker(symbol: String = "TESTUSDT") = Ticker(symbol = symbol,
        lastPrice = 100.2, price24hPcnt = 0.02, volume24h = 1e6,
        turnover24h = 30e6, highPrice24h = 110.0, lowPrice24h = 90.0)

    private fun detectionBars(): List<Candle> {
        val out = ArrayList<Candle>()
        for (i in 0 until 318) out += Candle(i * 300_000L, 100.0, 100.5, 99.5, 100.0, 100.0)
        out += Candle(318 * 300_000L, 100.0, 102.2, 99.8, 102.0, 1000.0) // sweep up
        out += Candle(319 * 300_000L, 101.9, 102.0, 100.0, 100.2, 100.0) // reclaim
        return out
    }

    @Test fun `двухбарный sweep reclaim создает стабильный event без исторического entry`() {
        val d = B2Logic.detect(ticker(), detectionBars(), 0.0, 320 * 300_000L)
        assertEquals("ACCEPTED", d.stage)
        val s = d.signal!!
        assertFalse(s.longSide)
        assertEquals("TESTUSDT|HI|S|${318 * 300_000L}", s.eventId)
        assertEquals(100.5, s.boundary, 1e-9)
        assertEquals(99.5, s.opposite, 1e-9)
    }

    @Test fun `слабое тело или объем не доходит до sweep`() {
        val bars = detectionBars().toMutableList()
        bars[318] = bars[318].copy(volume = 100.0)
        assertEquals("BODY_VOLUME", B2Logic.detect(ticker(), bars, 0.0, 320 * 300_000L).stage)
    }

    @Test fun `entry берется из текущего taker fill а не b0 close`() {
        val d = B2Logic.prepareEntry(signal(), 100.2, 0.01, 50.0, rules)
        assertTrue(d.reason, d.plan != null)
        val plan = d.plan!!
        assertEquals(SimFillModel.takerFill(true, 100.2).price, plan.entry, 1e-9)
        assertNotEquals(100.0, plan.entry, 1e-9)
        assertTrue(plan.qty * plan.entry >= rules.minNotional)
        assertTrue(plan.netRr >= 2.0)
    }

    @Test fun `wrong side и ушедшая котировка отклоняются после fill`() {
        assertNull(B2Logic.prepareEntry(signal(), 99.9, 0.01, 50.0, rules).plan)
        assertNull(B2Logic.prepareEntry(signal(), 100.6, 0.01, 50.0, rules).plan)
    }

    @Test fun `net RR включает taker slippage и fees`() {
        val rejected = B2Logic.prepareEntry(signal(opposite = 101.0), 100.2, 0.01, 50.0, rules)
        assertNull(rejected.plan)
        assertTrue(rejected.reason, rejected.reason.contains("net-RR"))
    }

    @Test fun `риск и min notional проверяются по фактическому fill`() {
        val wide = signal().copy(sweepExtreme = 97.0)
        assertNull(B2Logic.prepareEntry(wide, 100.2, 0.01, 50.0, rules).plan)
        val tiny = B2Logic.prepareEntry(signal(), 100.2, 0.01, 0.01, rules)
        assertNull(tiny.plan)
        assertTrue(tiny.reason, tiny.reason.contains("minNotional"))
    }

    @Test fun `gap stop выходит по текущей цене со slippage а не по уровню`() {
        val current = 95.0
        val exit = SimFillModel.takerFill(false, current).price
        assertTrue(exit < current)
        val planned = B2Logic.legNet(true, 100.0, 98.7, 10.0)
        val actual = B2Logic.legNet(true, 100.0, exit, 10.0)
        assertTrue(actual < planned)
    }

    @Test fun `рыночный TP gap получает taker экономику а resting TP maker`() {
        val resting = SimFillModel.limitFill(false, 102.0, 102.1)
        assertTrue(resting.isMaker)
        val gap = SimFillModel.limitFill(false, 102.0, 103.0)
        assertFalse(gap.isMaker)
        assertEquals(103.0, gap.price, 1e-9)
        val makerNet = B2Logic.legNet(true, 100.0, 102.0, 10.0,
            B2Logic.TAKER_FEE_PCT, B2Logic.MAKER_FEE_PCT)
        val takerNet = B2Logic.legNet(true, 100.0, 103.0, 10.0)
        assertTrue(takerNet > makerNet)
    }

    @Test fun `funding и BE считаются от фактического остатка и издержек`() {
        assertEquals(-2.0, B2Logic.fundingDelta(true, 10.0, 200.0, 0.001), 1e-9)
        assertEquals(2.0, B2Logic.fundingDelta(false, 10.0, 200.0, 0.001), 1e-9)
        val be = B2Logic.breakEven(100.0, true)
        assertEquals(0.0, B2Logic.legNet(true, 100.0, be, 10.0), 1e-9)
    }

    @Test fun `инвалидация требует новый закрытый бар за границей`() {
        val old = Candle(456L, 100.0, 101.0, 99.0, 100.2, 1.0)
        val inside = Candle(457L, 100.0, 101.0, 99.0, 100.4, 1.0)
        val invalid = Candle(458L, 100.0, 101.0, 98.0, 99.0, 1.0)
        assertFalse(B2Logic.fadeInvalidated(true, 100.0, 456L, listOf(old, inside)))
        assertTrue(B2Logic.fadeInvalidated(true, 100.0, 456L, listOf(old, invalid)))
    }

    @Test fun `MFE MAE стагнация и disaster cap разделены`() {
        val e1 = B2Logic.excursion(100.0, 2.0, true, 101.0, 0.0, 0.0, 1_000L, 2_000L)
        assertEquals(0.5, e1.mfeR, 1e-9)
        assertEquals(2_000L, e1.lastProgressMs)
        val e2 = B2Logic.excursion(100.0, 2.0, true, 98.0, e1.mfeR, e1.maeR,
            e1.lastProgressMs, 3_000L)
        assertEquals(-1.0, e2.maeR, 1e-9)
        assertFalse(B2Logic.stagnationDue(1_000L, B2Logic.STAGNATION_MS))
        assertTrue(B2Logic.stagnationDue(1_000L, B2Logic.STAGNATION_MS + 1_000L))
        assertTrue(B2Logic.disasterDue(1_000L, B2Logic.DISASTER_CAP_MS + 1_000L))
    }

    @Test fun `manage не зависит от discovery а directional cap ограничен тремя`() {
        assertFalse(B2Logic.discoveryEnabled(3, 3))
        assertTrue(B2Logic.discoveryEnabled(2, 3))
        assertFalse(B2Logic.directionalAllowed(true, listOf(true, true, true, false)))
        assertTrue(B2Logic.directionalAllowed(false, listOf(true, true, true, false)))
    }

    @Test fun `фактические stock ETF FX токены исключены из вселенной`() {
        val symbols = listOf("TSLAUSDT", "SOXSUSDT", "PDDUSDT", "QBTSUSDT", "EURUSDUSDT", "BTCUSDT")
        val universe = CapsuleCommon.battleUniverse(symbols.map { ticker(it) }, 80, 20e6)
        assertEquals(listOf("BTCUSDT"), universe.map { it.symbol })
    }
}
