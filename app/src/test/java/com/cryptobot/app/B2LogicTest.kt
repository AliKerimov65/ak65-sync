package com.cryptobot.app

import com.cryptobot.app.capsule.B2Logic
import com.cryptobot.app.data.Candle
import com.cryptobot.app.data.Ticker
import com.cryptobot.app.engine.SimFillModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.max
import kotlin.math.min

class B2LogicTest {
    private val rules = B2Logic.Rules(0.01, 0.001, 0.001, 1_000_000.0, 10.0)

    private fun ticker(symbol: String = "TESTUSDT") = Ticker(
        symbol = symbol, lastPrice = 100.0, price24hPcnt = 0.02, volume24h = 1e6,
        turnover24h = 30e6, highPrice24h = 110.0, lowPrice24h = 90.0,
        fundingRate = 0.0001, bid1Price = 99.99, ask1Price = 100.01,
        markPrice = 100.0, indexPrice = 100.0, openInterestValue = 1e6)

    private fun candle(i: Int, open: Double, close: Double, volume: Double) = Candle(
        i * 60_000L, open, max(open, close) + 0.1, min(open, close) - 0.1, close, volume)

    /** Детерминированный откат и RSI-кросс на двух последних ЗАКРЫТЫХ барах. */
    private fun signalBars(longSide: Boolean): List<Candle> {
        val closes = DoubleArray(110) { i ->
            if (longSide) 90.0 + 15.0 * i / 109.0 else 110.0 - 15.0 * i / 109.0
        }
        val d = if (longSide) -1.0 else 1.0
        closes[107] = closes[106] + d * 0.3
        closes[108] = closes[107] + d * 1.0
        closes[109] = closes[108] - d * 0.8
        val out = (0 until 110).map { i ->
            val open = if (i == 0) closes[0] else closes[i - 1]
            candle(i, open, closes[i], 100.0 + (i % 7) * 10.0)
        }.toMutableList()
        val average = (90 until 109).map { out[it].volume }.average()
        out[109] = out[109].copy(volume = average * 1.5)
        return out
    }

    private fun signal(atr: Double = 1.0, longSide: Boolean = true) = B2Logic.Signal(
        "TESTUSDT|${if (longSide) "L" else "S"}|123", "TESTUSDT", longSide,
        atr, atr / 100.0 * 100.0, 1.5, 123L)

    @Test fun `LONG и SHORT соответствуют VWAP EMA pullback на закрытых 1m`() {
        val long = B2Logic.detect(ticker(), signalBars(true))
        assertEquals(long.reason, "ACCEPTED", long.stage)
        val longSignal = long.signal!!
        assertTrue(longSignal.longSide)
        assertEquals("TESTUSDT|L|${109 * 60_000L}", longSignal.eventId)
        assertEquals(109 * 60_000L, longSignal.signalBarMs)

        val short = B2Logic.detect(ticker(), signalBars(false))
        assertEquals(short.reason, "ACCEPTED", short.stage)
        val shortSignal = short.signal!!
        assertFalse(shortSignal.longSide)
        assertEquals("TESTUSDT|S|${109 * 60_000L}", shortSignal.eventId)
    }

    @Test fun `объем ниже 1_2 и отсутствие RSI кросса не создают сигнал`() {
        val lowVolume = signalBars(true).toMutableList()
        lowVolume[109] = lowVolume[109].copy(volume = 100.0)
        assertEquals("SIGNAL", B2Logic.detect(ticker(), lowVolume).stage)
        val noCross = signalBars(true).toMutableList()
        noCross[109] = candle(109, noCross[108].close, noCross[108].close - 0.1, 200.0)
        assertNull(B2Logic.detect(ticker(), noCross).signal)
    }

    @Test fun `памп объемный всплеск и длинная тень уходят в manipulation`() {
        val pump = signalBars(true).toMutableList()
        val p = pump[109]
        pump[109] = p.copy(close = p.close * 1.04, high = p.close * 1.041)
        assertTrue(B2Logic.detect(ticker(), pump).reason.contains("памп/дамп"))

        val volume = signalBars(true).toMutableList()
        volume[109] = volume[109].copy(volume = 10_000.0)
        assertTrue(B2Logic.detect(ticker(), volume).reason.contains("всплеск объёма"))

        val wick = signalBars(true).toMutableList()
        wick[109] = wick[109].copy(high = wick[109].close + 10.0)
        assertTrue(B2Logic.detect(ticker(), wick).reason.contains("длинная тень"))
    }

    @Test fun `ticker защита отклоняет спред mark index funding и OI`() {
        assertNull(B2Logic.tickerRejection(ticker(), 0.01))
        assertEquals("широкий спред", B2Logic.tickerRejection(ticker().copy(ask1Price = 100.1)))
        assertEquals("last≠mark", B2Logic.tickerRejection(ticker().copy(lastPrice = 100.4)))
        assertEquals("last≠index", B2Logic.tickerRejection(ticker().copy(lastPrice = 100.6, markPrice = 100.6)))
        assertEquals("экстремальный funding", B2Logic.tickerRejection(ticker().copy(fundingRate = 0.0011)))
        assertEquals("скачок OI", B2Logic.tickerRejection(ticker(), 0.051))
    }

    private fun book(bidQty: Double = 1000.0, askQty: Double = 1000.0):
        Pair<List<B2Logic.BookLevel>, List<B2Logic.BookLevel>> {
        val bids = (0 until 50).map { B2Logic.BookLevel(100.0 - it * 0.01, bidQty) }
        val asks = (0 until 50).map { B2Logic.BookLevel(100.01 + it * 0.01, askQty) }
        return bids to asks
    }

    @Test fun `стакан проверяет глубину стены перекос и VW проскальзывание`() {
        val normal = book()
        assertNull(B2Logic.bookRejection(true, 10_000.0, normal.first, normal.second))
        val thin = book(1.0, 1.0)
        assertEquals("тонкий стакан", B2Logic.bookRejection(true, 10_000.0, thin.first, thin.second))
        val skew = book(100.0, 1000.0)
        assertEquals("перекос стакана", B2Logic.bookRejection(true, 10_000.0, skew.first, skew.second))
        val wall = book(300.0, 1000.0)
        assertEquals("стакан против входа", B2Logic.bookRejection(true, 10_000.0, wall.first, wall.second))
        assertEquals("большое проскальзывание",
            B2Logic.bookRejection(true, 2_900_000.0, normal.first, normal.second))
    }

    @Test fun `SL 1_2 ATR и TP 1_8 ATR строятся от taker fill`() {
        val long = B2Logic.prepareEntry(signal(), 100.0, 1000.0, rules).plan!!
        assertEquals(SimFillModel.takerFill(true, 100.0).price, long.entry, 1e-9)
        assertEquals(98.83, long.sl, 1e-8)
        assertEquals(101.83, long.tp, 1e-8)
        val short = B2Logic.prepareEntry(signal(longSide = false), 100.0, 1000.0, rules).plan!!
        assertEquals(SimFillModel.takerFill(false, 100.0).price, short.entry, 1e-9)
        assertEquals(101.17, short.sl, 1e-8)
        assertEquals(98.17, short.tp, 1e-8)
    }

    @Test fun `риск не превышает 0_5 процентов а номинал ограничен 2 equity`() {
        val plan = B2Logic.prepareEntry(signal(), 100.0, 1000.0, rules).plan!!
        assertTrue(plan.riskUsdt <= 5.0 + 1e-8)
        assertTrue(plan.riskUsdt > plan.qty * plan.riskAbs) // комиссии и stop-slippage включены
        assertTrue(plan.qty * plan.entry <= 2000.0 + 1e-8)
    }

    @Test fun `ручная маржа ограничивает номинал через 5x без изменения открытого qty`() {
        val automatic = B2Logic.prepareEntry(signal(), 100.0, 1000.0, rules).plan!!
        val capped = B2Logic.prepareEntry(signal(), 100.0, 1000.0, rules, marginUsdt = 10.0).plan!!
        assertTrue(capped.qty < automatic.qty)
        assertTrue(capped.qty * capped.entry <= 50.0 + 0.001)
        assertNull(B2Logic.prepareEntry(signal(), 100.0, 1000.0, rules, marginUsdt = 0.1).plan)
    }

    @Test fun `слоты time stop BTC shock funding и MFE MAE работают независимо`() {
        assertTrue(B2Logic.discoveryEnabled(0, 1))
        assertFalse(B2Logic.discoveryEnabled(1, 1))
        assertFalse(B2Logic.discoveryEnabled(4, 99))
        assertFalse(B2Logic.timeStopDue(1_000L, 1_000L + B2Logic.HOLD_MAX_MS - 1L))
        assertTrue(B2Logic.timeStopDue(1_000L, 1_000L + B2Logic.HOLD_MAX_MS))
        val calm = (0 until 6).map { candle(it, 100.0, 100.0, 100.0) }
        assertFalse(B2Logic.btcShock(calm))
        val shock = calm.dropLast(1) + candle(5, 100.0, 101.6, 100.0)
        assertTrue(B2Logic.btcShock(shock))
        assertEquals(-2.0, B2Logic.fundingDelta(true, 10.0, 200.0, 0.001), 1e-9)
        assertEquals(2.0, B2Logic.fundingDelta(false, 10.0, 200.0, 0.001), 1e-9)
        val up = B2Logic.excursion(100.0, 2.0, true, 101.0, 0.0, 0.0, 1_000L, 2_000L)
        assertEquals(0.5, up.mfeR, 1e-9)
        val down = B2Logic.excursion(100.0, 2.0, true, 98.0, up.mfeR, up.maeR, up.lastProgressMs, 3_000L)
        assertEquals(-1.0, down.maeR, 1e-9)
    }
}
