package com.cryptobot.app

import com.cryptobot.app.capsule.B3Logic
import com.cryptobot.app.data.Candle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class B3LogicTest {
    private val now = 30 * 60_000L
    private val rules = B3Logic.Rules(0.01, 0.001, 0.001, 1_000_000.0, 10.0)
    private fun row() = B3Logic.FastRow("TESTUSDT", 100.0, 99.99, 100.01,
        0.01, 50_000_000.0, 0.0, now + 3_600_000L, 1.0, 1.0,
        0.5, 1.0, B3Logic.TAKER_FEE, rules)
    private fun account(maxLev: Double = 4.0) = B3Logic.AccountContext(
        10_000.0, 0.003, maxLev, 0.0, -150.0, 0L, emptyList(), 0, 2)
    private fun candle(i: Int, open: Double, close: Double, low: Double, high: Double) =
        Candle(i * 60_000L, open, high, low, close, 100.0)
    private fun flatM1() = (0 until 29).map { candle(it, 100.0, 100.0, 99.8, 100.2) }.toMutableList()
    private fun flatM5() = (0 until 25).map { i ->
        Candle(i * 300_000L, 100.0, 100.2, 99.8, 100.0, 100.0)
    }
    private fun sweepBars(short: Boolean = false): List<Candle> {
        val out = flatM1()
        out += if (!short) candle(29, 100.0, 100.1, 99.6, 100.2)
        else candle(29, 100.0, 99.9, 99.8, 100.4)
        return out
    }
    private fun pack(m1: List<Candle> = sweepBars(), m5: List<Candle> = flatM5()): B3Logic.SymbolPack {
        val bids = (0 until 10).map { B3Logic.BookLevel(99.99 - it * 0.01, 100.0) }
        val asks = (0 until 10).map { B3Logic.BookLevel(100.01 + it * 0.01, 100.0) }
        val trades = (0 until 10).map { B3Logic.TapeTrade(now - 20_000L + it * 2_000L, 100.0, 1.0, it % 2 == 0) }
        val oi = listOf(B3Logic.OiPoint(now - 600_000L, 1000.0),
            B3Logic.OiPoint(now - 300_000L, 1000.0), B3Logic.OiPoint(now, 1000.0))
        return B3Logic.SymbolPack(row(), m1, m5, bids, asks, trades, oi)
    }

    @Test fun `forming бар отделен а sweep существует только после закрытого reclaim`() {
        val forming = candle(30, 100.0, 99.0, 98.0, 101.0)
        val (closed, live) = B3Logic.splitForming(sweepBars() + forming, 60_000L, now)
        assertEquals(30, closed.size); assertEquals(forming, live)
        val long = B3Logic.detectSweep(sweepBars())!!
        assertEquals(B3Logic.Side.LONG, long.side); assertEquals(99.6, long.extreme, 1e-9)
        val short = B3Logic.detectSweep(sweepBars(true))!!
        assertEquals(B3Logic.Side.SHORT, short.side); assertEquals(100.4, short.extreme, 1e-9)
        assertNull(B3Logic.detectSweep(flatM1()))
    }

    @Test fun `EMA pullback требует тело удержание и не_extended вход`() {
        val closes = (0 until 30).map { 90.0 + 2.0 * it / 29.0 }.toMutableList()
        closes[28] = closes[27] + 0.1; closes[29] = closes[28] - 0.1
        val bars = closes.mapIndexed { i, close ->
            val open = if (i == 29) close - 0.1 else if (i == 0) close else closes[i - 1]
            val wick = if (i == 29) 0.05 else 0.5
            candle(i, open, close, minOf(open, close) - wick, maxOf(open, close) + wick)
        }
        val pull = B3Logic.detectPullback(bars, B3Logic.Side.LONG, B3Logic.atr(bars))
        assertNotNull(pull); assertEquals(B3Logic.Side.LONG, pull!!.side)
        val weak = bars.toMutableList()
        weak[29] = weak[29].copy(open = weak[29].close, close = weak[29].close)
        assertNull(B3Logic.detectPullback(weak, B3Logic.Side.LONG, B3Logic.atr(weak)))
    }

    @Test fun `AEGIS sweep LONG проходит полный пакет и дает TP 1_4R time stop 10`() {
        val s = B3Logic.evaluateScalp(pack(), account(), now)
        assertEquals(s.reason, B3Logic.Action.LONG, s.action)
        assertEquals(B3Logic.Setup.SWEEP, s.setup)
        assertEquals(10, s.timeStopMin)
        assertTrue(s.qty > 0.0 && s.takeProfit > s.entry && s.stop < s.entry)
        assertTrue(s.netR >= B3Logic.MIN_NET_R)
        assertTrue(s.leverage <= 4.0)
    }

    @Test fun `дневной стоп cooldown и funding блокируют до разбора сетапа`() {
        val day = B3Logic.evaluateScalp(pack(), account().copy(dayPnl = -150.0), now)
        assertEquals(B3Logic.Action.BLOCK, day.action)
        val cool = B3Logic.evaluateScalp(pack(), account().copy(cooldownUntil = now + 60_000L), now)
        assertEquals(B3Logic.Action.BLOCK, cool.action)
        val fund = B3Logic.evaluateScalp(pack().let { it.copy(quote = it.quote.copy(funding = 0.0004)) }, account(), now)
        assertTrue(fund.flags.any { it.id == "fund-long" })
    }

    @Test fun `лента OI стена и fast risk детерминированы`() {
        val tape = B3Logic.tapeStats((0 until 10).map {
            B3Logic.TapeTrade(now - 20_000L + it * 2_000L, 100.0, 1.0, it < 8)
        })
        assertEquals(80.0, tape.buyPct, 1e-9); assertEquals(0.0, tape.moveBps, 1e-9)
        val oi = listOf(B3Logic.OiPoint(now - 600_000L, 1000.0),
            B3Logic.OiPoint(now - 300_000L, 1010.0), B3Logic.OiPoint(now, 1020.0))
        assertEquals(2.0, B3Logic.oiDeltaPct(oi, sweepBars(), 100.0)!!, 1e-9)
        val levels = (0 until 7).map { B3Logic.BookLevel(100.0 - it * 0.01, if (it == 0) 1000.0 else 100.0) }
        assertNotNull(B3Logic.findWall(levels, 100.0))
        val block = B3Logic.scoreFast(9.0, 0.0, 0.0, 0.5, 0.0, 1.0, now + 3_600_000L, now)
        assertEquals(B3Logic.Gate.BLOCK, block.gate)
        assertEquals(7_200_000L, B3Logic.nextFundingTs(3_600_000L, 1))
    }

    @Test fun `buildTrade считает риск плечо SHORT и не допускает широкий стоп`() {
        val long = B3Logic.buildTrade(row(), account(), B3Logic.Side.LONG, 99.5, 0)
        assertTrue(long.reason, long.ok)
        val trade = long.trade!!
        assertTrue(trade.netR >= 0.4 && trade.takeProfit > trade.entry)
        assertTrue(trade.qty * trade.entry <= 40_000.0)
        val capped = B3Logic.buildTrade(row(), account(maxLev = 1.0).copy(riskPct = 0.008),
            B3Logic.Side.LONG, 99.5, 0)
        assertTrue(capped.reason, capped.ok)
        val cappedTrade = capped.trade!!
        assertTrue(cappedTrade.notional <= 10_000.0 + 0.1)
        assertTrue(cappedTrade.leverage <= 1.0)
        val short = B3Logic.buildTrade(row(), account(), B3Logic.Side.SHORT, 100.5, 0)
        assertTrue(short.reason, short.ok)
        val shortTrade = short.trade!!
        assertTrue(shortTrade.takeProfit < shortTrade.entry)
        assertFalse(B3Logic.buildTrade(row(), account(), B3Logic.Side.LONG, 98.0, 0).ok)
        assertFalse(B3Logic.buildTrade(row(), account(), B3Logic.Side.LONG, 100.2, 0).ok)
    }

    @Test fun `шумный фон урезает риск вдвое а min lot отклоняет сделку`() {
        val normal = B3Logic.buildTrade(row(), account(), B3Logic.Side.LONG, 99.5, 0)
        val half = B3Logic.buildTrade(row(), account(), B3Logic.Side.LONG, 99.5, 34)
        assertTrue(half.ok && half.half)
        val normalTrade = normal.trade!!; val halfTrade = half.trade!!
        assertTrue(halfTrade.qty < normalTrade.qty)
        val tinyRules = rules.copy(minNotional = 1_000_000.0)
        val tiny = B3Logic.buildTrade(row().copy(rules = tinyRules), account(), B3Logic.Side.LONG, 99.5, 0)
        assertFalse(tiny.ok); assertTrue(tiny.reason.contains("минимального лота"))
    }

    @Test fun `funding MFE MAE и next funding не зависят от UI`() {
        assertEquals(-2.0, B3Logic.fundingDelta(true, 10.0, 200.0, 0.001), 1e-9)
        assertEquals(2.0, B3Logic.fundingDelta(false, 10.0, 200.0, 0.001), 1e-9)
        val up = B3Logic.excursion(100.0, 2.0, true, 101.0, 0.0, 0.0, 1_000L, 2_000L)
        assertEquals(0.5, up.mfeR, 1e-9)
        val down = B3Logic.excursion(100.0, 2.0, true, 98.0, up.mfeR, up.maeR, up.lastProgressMs, 3_000L)
        assertEquals(-1.0, down.maeR, 1e-9)
    }
}
