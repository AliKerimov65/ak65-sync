package com.cryptobot.app

import com.cryptobot.app.capsule.B1PumpDumpLogic
import com.cryptobot.app.data.Candle
import com.cryptobot.app.data.Ticker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class B1PumpDumpTest {
    private var t = 1_700_000_000_000L
    private fun bar(o: Double, h: Double, l: Double, c: Double, v: Double, ms: Long = 900_000L): Candle {
        val out = Candle(t, o, h, l, c, v); t += ms; return out
    }

    private fun series(lastClose: Double, lastVolume: Double): List<Candle> {
        t = 1_700_000_000_000L
        val out = ArrayList<Candle>()
        repeat(59) { out += bar(100.0, 100.6, 99.4, 100.0, 1000.0) }
        out += bar(lastClose * 0.995, lastClose + 1.0, lastClose - 1.0, lastClose, lastVolume)
        return out
    }

    private fun detection(longSide: Boolean = true, strong: Boolean = false) = B1PumpDumpLogic.Detection(
        symbol = "TESTUSDT", kind = if (longSide) B1PumpDumpLogic.Kind.DUMP else B1PumpDumpLogic.Kind.PUMP,
        signalBarMs = 1_000L, price = 100.0, rsi = if (longSide) 20.0 else 80.0,
        volRatio = if (strong) 6.0 else 4.0, movePct = if (longSide) -6.0 else 6.0,
        atr15 = 1.0, eventHigh = 102.0, eventLow = 98.0)

    private fun ticker(price: Double = 100.0) = Ticker(
        symbol = "TESTUSDT", lastPrice = price, price24hPcnt = 0.0,
        volume24h = 1e8, turnover24h = 1e8, highPrice24h = 110.0, lowPrice24h = 90.0,
        bid1Price = price * 0.9999, ask1Price = price * 1.0001)

    private val rules = B1PumpDumpLogic.Rules(
        tickSize = 0.01, minOrderQty = 0.001, maxMktOrderQty = 1e9,
        qtyStep = 0.001, minNotionalValue = 5.0)

    @Test
    fun `детектор повторяет активные пороги советника`() {
        val pump = B1PumpDumpLogic.detect("PUMPUSDT", series(106.0, 6000.0))
        assertNotNull(pump)
        assertEquals(B1PumpDumpLogic.Kind.PUMP, pump!!.kind)
        assertFalse(pump.longSide)
        assertTrue(pump.strong)
        assertEquals(6.0, pump.movePct, 0.001)
        assertEquals(6.0, pump.volRatio, 0.001)

        val dump = B1PumpDumpLogic.detect("DUMPUSDT", series(96.0, 4000.0))
        assertNotNull(dump)
        assertEquals(B1PumpDumpLogic.Kind.DUMP, dump!!.kind)
        assertTrue(dump.longSide)
        assertFalse(dump.strong)
    }

    @Test
    fun `watch не является активным сигналом`() {
        val d = B1PumpDumpLogic.detect("WATCHUSDT", series(102.5, 4000.0))
        assertNotNull(d)
        assertEquals(B1PumpDumpLogic.Kind.WATCH_PUMP, d!!.kind)
        assertFalse(d.active)
        assertFalse(d.strong)
    }

    @Test
    fun `формирующийся бар не меняет детектор`() {
        val now = 1_700_000_000_000L + 60L * 900_000L
        val closed = series(104.0, 6000.0)
        val forming = Candle(now, 104.0, 140.0, 50.0, 90.0, 1e9)
        val without = B1PumpDumpLogic.closed(closed + forming, 900_000L, now)
        assertEquals(closed.last().startTime, without.last().startTime)
        assertEquals(B1PumpDumpLogic.detect("TESTUSDT", closed),
            B1PumpDumpLogic.detect("TESTUSDT", without))
    }

    @Test
    fun `закрытие ровно на границе допускается`() {
        val c = series(104.0, 6000.0)
        val end = c.last().startTime + 900_000L
        assertEquals(60, B1PumpDumpLogic.closed(c, 900_000L, end).size)
        assertEquals(59, B1PumpDumpLogic.closed(c, 900_000L, end - 1).size)
    }

    @Test
    fun `подтверждение требует слом структуры и сильное закрытие`() {
        t = 2_000_000L
        val prevLong = bar(100.0, 101.0, 99.0, 100.0, 1000.0, 300_000L)
        val goodLong = bar(100.0, 102.0, 99.8, 101.5, 1500.0, 300_000L)
        assertTrue(B1PumpDumpLogic.confirmed(true, prevLong, goodLong))
        assertFalse(B1PumpDumpLogic.confirmed(false, prevLong, goodLong))
        val weakLong = bar(100.0, 102.0, 99.0, 100.1, 1500.0, 300_000L)
        assertFalse(B1PumpDumpLogic.confirmed(true, prevLong, weakLong))

        val prevShort = bar(100.0, 101.0, 99.0, 100.0, 1000.0, 300_000L)
        val goodShort = bar(100.0, 100.2, 98.0, 98.5, 1500.0, 300_000L)
        assertTrue(B1PumpDumpLogic.confirmed(false, prevShort, goodShort))
        assertFalse(B1PumpDumpLogic.confirmed(true, prevShort, goodShort))
    }

    @Test
    fun `long и short pnl имеют правильный знак`() {
        assertTrue(B1PumpDumpLogic.gross(true, 100.0, 102.0, 3.0) > 0.0)
        assertTrue(B1PumpDumpLogic.gross(true, 100.0, 98.0, 3.0) < 0.0)
        assertTrue(B1PumpDumpLogic.gross(false, 100.0, 98.0, 3.0) > 0.0)
        assertTrue(B1PumpDumpLogic.gross(false, 100.0, 102.0, 3.0) < 0.0)
        assertEquals(6.0, B1PumpDumpLogic.gross(false, 100.0, 98.0, 3.0), 0.0001)
    }

    @Test
    fun `геометрия long и short зеркальна`() {
        val longPlan = B1PumpDumpLogic.buildEntry(detection(true), 102.0, 98.0,
            100.0, ticker(), 100.0, 1000.0, 0.5, rules).plan
        assertNotNull(longPlan)
        assertEquals(97.75, longPlan!!.stop, 0.001)
        assertEquals(102.25, longPlan.tp1, 0.001)
        assertEquals(104.5, longPlan.tp2, 0.001)

        val shortPlan = B1PumpDumpLogic.buildEntry(detection(false), 102.0, 98.0,
            100.0, ticker(), 100.0, 1000.0, 0.5, rules).plan
        assertNotNull(shortPlan)
        assertEquals(102.25, shortPlan!!.stop, 0.001)
        assertEquals(97.75, shortPlan.tp1, 0.001)
        assertEquals(95.5, shortPlan.tp2, 0.001)
    }

    @Test
    fun `anti chase запрещает вход после ухода цены`() {
        val decision = B1PumpDumpLogic.buildEntry(detection(true), 102.0, 98.0,
            100.0, ticker(101.0), 101.0, 1000.0, 0.5, rules)
        assertNull(decision.plan)
        assertTrue(decision.reason.contains("погоня"))
    }

    @Test
    fun `стоп меньше пола издержек запрещён`() {
        val d = detection(true).copy(atr15 = 0.01)
        val decision = B1PumpDumpLogic.buildEntry(d, 100.01, 99.99,
            100.0, ticker(), 100.0, 1000.0, 0.5, rules)
        assertNull(decision.plan)
        assertTrue(decision.reason.contains("издержек"))
    }

    @Test
    fun `minQty не разрешает превысить бюджет`() {
        val strict = rules.copy(minOrderQty = 1000.0)
        val decision = B1PumpDumpLogic.buildEntry(detection(true), 102.0, 98.0,
            100.0, ticker(), 100.0, 1000.0, 0.5, strict)
        assertNull(decision.plan)
        assertTrue(decision.reason.contains("minQty"))
    }

    @Test
    fun `слоты учитывают позиции и pending`() {
        assertEquals(3, B1PumpDumpLogic.freeSlots(3, 0, 0))
        assertEquals(1, B1PumpDumpLogic.freeSlots(3, 1, 1))
        assertEquals(0, B1PumpDumpLogic.freeSlots(3, 3, 0))
        assertEquals(0, B1PumpDumpLogic.freeSlots(5, 9, 0))
    }

    @Test
    fun `strong только при всех повышенных порогах`() {
        assertTrue(detection(true, true).strong)
        assertFalse(detection(true, false).copy(volRatio = 4.9).strong)
        assertFalse(detection(true, false).copy(volRatio = 6.0, movePct = -4.9).strong)
        assertFalse(detection(true, false).copy(volRatio = 6.0, movePct = -6.0, rsi = 26.0).strong)
    }

    @Test
    fun `выходы be trailing и daily stop детерминированы`() {
        assertTrue(B1PumpDumpLogic.beStop(true, 100.0) > 100.0)
        assertTrue(B1PumpDumpLogic.beStop(false, 100.0) < 100.0)
        assertEquals(98.5, B1PumpDumpLogic.chandelier(true, 100.0, 1.0), 0.0001)
        assertEquals(101.5, B1PumpDumpLogic.chandelier(false, 100.0, 1.0), 0.0001)
        assertTrue(B1PumpDumpLogic.dailyStopHit(-20.0, 1000.0))
        assertFalse(B1PumpDumpLogic.dailyStopHit(-19.99, 1000.0))
        assertEquals(2.0, B1PumpDumpLogic.mfeR(true, 100.0, 1.0, 102.0), 0.0001)
        assertEquals(2.0, B1PumpDumpLogic.mfeR(false, 100.0, 1.0, 98.0), 0.0001)
    }
}
