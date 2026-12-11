package com.cryptobot.app

import com.cryptobot.app.bybit.BybitPortfolio
import com.cryptobot.app.data.PositionInfo
import com.cryptobot.app.data.Side
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R51: чистая модель портфеля Bybit (вкладка наблюдения). Парсинг ответа
 * wallet-balance, производные позиций (ROE, дистанция до ликвидации),
 * итоги, сортировка худших сверху, форматтеры.
 */
class BybitPortfolioTest {

    private fun walletJson(): JSONObject = JSONObject("""
        {"totalEquity":"1250.5","totalAvailableBalance":"800.25",
         "totalInitialMargin":"450.25","accountIMRate":"0.36","accountMMRate":"0.028",
         "coin":[
           {"coin":"USDT","equity":"1000.5","availableToWithdraw":"700.25",
            "usdValue":"1000.49","unrealisedPnl":"-5.5"},
           {"coin":"BTC","equity":"0.004","availableToWithdraw":"0.004",
            "usdValue":"250.01","unrealisedPnl":"2.5"},
           {"coin":"DOGE","equity":"0","usdValue":"0"}
         ]}
    """.trimIndent())

    // (1) Полный разбор: сводка, ставки ×100 (доли → %), монеты без нулей,
    // сортировка по usdValue убыв.
    @Test
    fun parseWalletFull() {
        val ov = BybitPortfolio.parseWallet(walletJson())
        assertEquals(1250.5, ov.totalEquity, 1e-9)
        assertEquals(800.25, ov.totalAvailable, 1e-9)
        assertEquals(450.25, ov.totalMarginUsed, 1e-9)
        assertEquals(36.0, ov.imRatePct, 1e-9)
        assertEquals(2.8, ov.mmRatePct, 1e-9)
        assertEquals(2, ov.coins.size)                       // DOGE с нулём отброшен
        assertEquals("USDT", ov.coins[0].coin)               // крупнейший usdValue первым
        assertEquals(-5.5, ov.coins[0].unrealisedPnl, 1e-9)
        assertEquals("BTC", ov.coins[1].coin)
        assertEquals(36.0, ov.marginUsagePct, 0.01)          // 450.25/1250.5
    }

    // (2) Частичный ответ: полей нет — нули, без падения; coin отсутствует
    @Test
    fun parseWalletSparse() {
        val ov = BybitPortfolio.parseWallet(JSONObject("""{"totalEquity":"100.0"}"""))
        assertEquals(100.0, ov.totalEquity, 1e-9)
        assertEquals(0.0, ov.totalAvailable, 1e-9)
        assertEquals(0.0, ov.imRatePct, 1e-9)
        assertTrue(ov.coins.isEmpty())
        // Нулевой эквити — нулевая загруженность маржи (деления на ноль нет)
        assertEquals(0.0, BybitPortfolio.parseWallet(JSONObject("{}")).marginUsagePct, 1e-9)
    }

    private fun pos(sym: String, side: Side = Side.BUY, size: Double = 0.5,
                    entry: Double = 100.0, uPnl: Double = 0.0,
                    lev: Double = 10.0, liq: Double = 0.0) =
        PositionInfo(symbol = sym, side = side, size = size, entryPrice = entry,
            unrealisedPnl = uPnl, leverage = lev, liqPrice = liq)

    // (3) Рыночная цена из тикеров; без тикера — fallback на вход; худшие сверху
    @Test
    fun positionRowsMarksAndSort() {
        val rows = BybitPortfolio.positionRows(
            listOf(pos("AAAUSDT", uPnl = 5.0), pos("BBBUSDT", uPnl = -3.0),
                pos("CCCUSDT", uPnl = 1.0)),
            mapOf("AAAUSDT" to 110.0))                       // только AAA с тикером
        assertEquals(listOf("BBBUSDT", "CCCUSDT", "AAAUSDT"), rows.map { it.symbol })
        assertEquals(110.0, rows.first { it.symbol == "AAAUSDT" }.markPrice, 1e-9)
        assertEquals(100.0, rows.first { it.symbol == "BBBUSDT" }.markPrice, 1e-9)  // fallback
    }

    // (4) Производные позиции: номинал, маржа (номинал/плечо), ROE %
    @Test
    fun positionRowDerived() {
        val r = BybitPortfolio.positionRows(
            listOf(pos("AAAUSDT", uPnl = 5.0, lev = 10.0)),
            mapOf("AAAUSDT" to 110.0)).single()
        assertEquals(55.0, r.notional, 1e-9)                 // 0.5 × 110
        assertEquals(5.5, r.margin, 1e-9)                    // 55 / 10
        assertEquals(90.909, r.roePct, 0.001)                // 5 / 5.5
    }

    // (5) Дистанция до ликвидации и просадка буфера (<10%)
    @Test
    fun liqDistanceAndClose() {
        val close = BybitPortfolio.positionRows(
            listOf(pos("AAAUSDT", liq = 92.0)), mapOf("AAAUSDT" to 100.0)).single()
        assertEquals(8.0, close.liqDistPct, 1e-9)
        assertTrue(close.liqClose())
        val far = BybitPortfolio.positionRows(
            listOf(pos("AAAUSDT", liq = 80.0)), mapOf("AAAUSDT" to 100.0)).single()
        assertFalse(far.liqClose())
        val noLiq = BybitPortfolio.positionRows(
            listOf(pos("AAAUSDT", liq = 0.0)), mapOf("AAAUSDT" to 100.0)).single()
        assertEquals(0.0, noLiq.liqDistPct, 1e-9)
        assertFalse(noLiq.liqClose())
    }

    // (6) Итоги по позициям
    @Test
    fun totalsSum() {
        val rows = BybitPortfolio.positionRows(
            listOf(pos("AAAUSDT", uPnl = 5.0), pos("BBBUSDT", uPnl = -2.0)),
            mapOf("AAAUSDT" to 110.0, "BBBUSDT" to 90.0))
        val t = BybitPortfolio.totals(rows)
        assertEquals(3.0, t.uPnl, 1e-9)
        assertEquals(55.0 + 45.0, t.notional, 1e-9)
        assertEquals(5.5 + 4.5, t.margin, 1e-9)
    }

    // (7) Форматтеры: знак, подавление −0.00, ярусы цены
    @Test
    fun formatters() {
        assertEquals("+1.25", BybitPortfolio.fmtSigned(1.25))
        assertEquals("-1.25", BybitPortfolio.fmtSigned(-1.25))
        assertEquals("+0.00", BybitPortfolio.fmtSigned(-0.0000001))
        assertEquals("12,500.0", BybitPortfolio.fmtPrice(12500.0))
        assertEquals("1.234", BybitPortfolio.fmtPrice(1.234))
        assertEquals("0.012345", BybitPortfolio.fmtPrice(0.012345))
    }
}
