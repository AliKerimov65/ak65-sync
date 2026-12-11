package com.cryptobot.app

import com.cryptobot.app.data.ScannerOrder
import com.cryptobot.app.data.ScannerOrderMode
import com.cryptobot.app.data.ScannerOrderSide
import com.cryptobot.app.data.ScannerOrderSource
import com.cryptobot.app.data.ScannerOrderStatus
import com.cryptobot.app.engine.ScannerPerfStats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R50 (указание: «проанализировать работу каждого закрытого бота»):
 * по-символьная разбивка результативности — накопитель SymCum в CumPerf
 * (переживает вытеснение из 50-ордерного окна), слияние с живым окном,
 * сортировка худших сверху, JSON-персист.
 */
class ScannerPerfStatsR50Test {

    private val now = 1_700_000_000_000L

    private fun ord(id: String, symbol: String,
                    status: ScannerOrderStatus = ScannerOrderStatus.CLOSED_TP,
                    net: Double = 1.0,
                    closedAt: Long = now - 1_000L) = ScannerOrder(
        id = id, symbol = symbol, side = ScannerOrderSide.LONG,
        source = ScannerOrderSource.AUTO, mode = ScannerOrderMode.PAPER,
        leverage = 10, marginUsdt = 10.0, qty = 1.0,
        entryPrice = 100.0, stopLoss = 99.5, takeProfit = 101.0,
        status = status, createdAt = now - 2_000L, closedAt = closedAt,
        netPnl = net)

    // (1) Слияние накопителя с живым окном: вытесненные + свежие закрытия
    // одного символа суммируются; активные/не-результат не учитываются
    @Test
    fun bySymbolMergesCumAndLive() {
        val cum = ScannerPerfStats.CumPerf(symStats = mapOf(
            "AAAUSDT" to ScannerPerfStats.SymCum(closed = 2, wins = 1, pnl = -3.0)))
        val live = listOf(
            ord("1", "AAAUSDT", net = 1.0),                                   // win
            ord("2", "BBBUSDT", status = ScannerOrderStatus.CLOSED_SL, net = -2.0),
            ord("3", "BBBUSDT", status = ScannerOrderStatus.CLOSED_SL, net = -0.5),
            ord("4", "CCCUSDT", status = ScannerOrderStatus.WORKING, net = 0.0))
        val out = ScannerPerfStats.bySymbol(live, cum)
        assertEquals(2, out.size)                            // CCC (в работе) не попал
        val aaa = out.first { it.symbol == "AAAUSDT" }
        assertEquals(3, aaa.closed)
        assertEquals(2, aaa.wins)
        assertEquals(66.667, aaa.winRate, 0.001)
        assertEquals(-2.0, aaa.pnl, 1e-9)
        val bbb = out.first { it.symbol == "BBBUSDT" }
        assertEquals(2, bbb.closed)
        assertEquals(0, bbb.wins)
        assertEquals(-2.5, bbb.pnl, 1e-9)
    }

    // (2) Худшие по PnL сверху — «плачевные» боты видны первыми
    @Test
    fun bySymbolWorstFirst() {
        val live = listOf(
            ord("1", "WINUSDT", net = 5.0),
            ord("2", "MIDUSDT", status = ScannerOrderStatus.CLOSED_SL, net = -1.0),
            ord("3", "BADUSDT", status = ScannerOrderStatus.CLOSED_SL, net = -4.0))
        val out = ScannerPerfStats.bySymbol(live, ScannerPerfStats.CumPerf())
        assertEquals(listOf("BADUSDT", "MIDUSDT", "WINUSDT"), out.map { it.symbol })
    }

    // (3) fold: SymCum обновляется при свёртке закрытого с результатом;
    // не-результат накопитель не меняет (защита от мусора в статистике)
    @Test
    fun cumFoldUpdatesSymStats() {
        var c = ScannerPerfStats.CumPerf()
        c = c.fold(ord("1", "AAAUSDT", net = 2.0))
        c = c.fold(ord("2", "AAAUSDT", status = ScannerOrderStatus.CLOSED_SL, net = -1.0))
        c = c.fold(ord("3", "BBBUSDT", status = ScannerOrderStatus.WORKING, net = 0.0))
        assertEquals(1, c.symStats.size)
        val s = c.symStats.getValue("AAAUSDT")
        assertEquals(2, s.closed)
        assertEquals(1, s.wins)
        assertEquals(1.0, s.pnl, 1e-9)
        assertEquals(2, c.closed)                            // общий накопитель тоже 2
    }

    // (4) JSON round-trip накопителя с по-символьной картой (персист Prefs)
    @Test
    fun cumJsonRoundTripWithSymStats() {
        val c = ScannerPerfStats.CumPerf(
            sinceMs = now - 86_400_000L, closed = 5, wins = 3,
            symStats = mapOf(
                "AAAUSDT" to ScannerPerfStats.SymCum(3, 2, 4.5),
                "BBBUSDT" to ScannerPerfStats.SymCum(2, 1, -1.25)))
        val d = ScannerPerfStats.CumPerf.fromJson(c.toJson())
        assertEquals(2, d.symStats.size)
        assertEquals(4.5, d.symStats.getValue("AAAUSDT").pnl, 1e-9)
        assertEquals(1, d.symStats.getValue("BBBUSDT").wins)
        assertEquals(c.closed, d.closed)
        assertEquals(c.sinceMs, d.sinceMs)
    }

    // (5) Старый JSON без symStats (до R50) читается пустой картой
    @Test
    fun cumLegacyJsonWithoutSymStats() {
        val j = org.json.JSONObject()
        j.put("sinceMs", now); j.put("closed", 7); j.put("wins", 4)
        val d = ScannerPerfStats.CumPerf.fromJson(j)
        assertTrue(d.symStats.isEmpty())
        assertEquals(7, d.closed)
    }
}
