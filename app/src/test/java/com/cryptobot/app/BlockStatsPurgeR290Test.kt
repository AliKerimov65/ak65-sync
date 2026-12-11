package com.cryptobot.app

import com.cryptobot.app.data.ScannerOrder
import com.cryptobot.app.data.ScannerOrderMode
import com.cryptobot.app.data.ScannerOrderSide
import com.cryptobot.app.data.ScannerOrderSource
import com.cryptobot.app.data.ScannerOrderStatus
import com.cryptobot.app.engine.BlockStatsPurge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** R290 «ВИТРИНА»: обнуление статистики блока — чистое ядро фильтрации
 *  (гарантии R210 сохранены при обобщении с Б2 на все блоки). */
class BlockStatsPurgeR290Test {

    private fun ord(id: String, block: String, status: ScannerOrderStatus) = ScannerOrder(
        id = id, symbol = "BTCUSDT", side = ScannerOrderSide.LONG,
        source = ScannerOrderSource.AUTO, mode = ScannerOrderMode.PAPER,
        leverage = 3, marginUsdt = 10.0, qty = 0.01, entryPrice = 60_000.0,
        stopLoss = 59_000.0, takeProfit = 62_000.0, status = status,
        createdAt = 1_000L, block = block)

    @Test
    fun `удаляются только закрытые ордера целевого блока`() {
        val orders = listOf(
            ord("b4-tp", "B4", ScannerOrderStatus.CLOSED_TP),
            ord("b4-sl", "B4", ScannerOrderStatus.CLOSED_SL),
            ord("b4-work", "B4", ScannerOrderStatus.WORKING),       // активный: не трогаем
            ord("b4-pend", "B4", ScannerOrderStatus.PENDING_ENTRY), // активный: не трогаем
            ord("b1-tp", "B1", ScannerOrderStatus.CLOSED_TP),       // чужой блок
            ord("b2-exp", "B2", ScannerOrderStatus.CLOSED_EXPIRED)) // чужой блок
        assertEquals(setOf("b4-tp", "b4-sl"), BlockStatsPurge.purgeIdsOf(orders, "B4"))
    }

    @Test
    fun `все терминальные статусы считаются закрытыми`() {
        val closed = listOf(ScannerOrderStatus.CLOSED_TP, ScannerOrderStatus.CLOSED_SL,
            ScannerOrderStatus.LIQUIDATED, ScannerOrderStatus.CLOSED_MANUAL,
            ScannerOrderStatus.CLOSED_TIME, ScannerOrderStatus.CLOSED_EXPIRED,
            ScannerOrderStatus.CLOSED_ESCAPE, ScannerOrderStatus.ERROR)
        val orders = closed.mapIndexed { i, st -> ord("c$i", "B3", st) } +
            ord("alive", "B3", ScannerOrderStatus.SENT)
        val ids = BlockStatsPurge.purgeIdsOf(orders, "B3")
        assertEquals(closed.size, ids.size)
        assertFalse(ids.contains("alive"))
    }

    @Test
    fun `пустое окно и отсутствие блока дают пустой набор`() {
        assertTrue(BlockStatsPurge.purgeIdsOf(emptyList(), "B1").isEmpty())
        assertTrue(BlockStatsPurge.purgeIdsOf(
            listOf(ord("x", "B2", ScannerOrderStatus.CLOSED_TP)), "B1").isEmpty())
    }

    @Test
    fun `префикс ключей счётчиков Блок×ТФ нормализует регистр`() {
        assertEquals("B4|", BlockStatsPurge.tfKeyPrefix("B4"))
        assertEquals("B1|", BlockStatsPurge.tfKeyPrefix("b1"))
    }
}
