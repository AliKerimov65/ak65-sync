package com.cryptobot.app

import com.cryptobot.app.engine.ScannerOrderEngine
import com.cryptobot.app.engine.SimFillModel
import org.junit.Assert.*
import org.junit.Test

/** R368 (Этап 5, Решение 5): единый закон SIM-исполнения. Тесты фиксируют
 *  паритет биржи: отдыхающий лимит — по лимиту (мейкер), рыночный с рождения —
 *  по текущей цене (тейкер-экономика), тейкер — с проскальзыванием против
 *  стороны. Модель отвечает за цену и вид; ставки комиссий — дело контура. */
class SimFillModelTest {

    @Test
    fun `отдыхающий лимит проторгованный фитилём исполняется по лимиту`() {
        // buy-лимит 100, фитиль до 99.60 (0.4% — внутри буфера 0.5%)
        val f = SimFillModel.limitFill(isLong = true, limit = 100.0, price = 99.60)
        assertEquals(100.0, f.price, 1e-12)
        assertEquals(SimFillModel.Kind.RESTING, f.kind)
        assertTrue(f.isMaker)
        // sell-лимит 100, фитиль до 100.40
        val s = SimFillModel.limitFill(isLong = false, limit = 100.0, price = 100.40)
        assertEquals(100.0, s.price, 1e-12)
        assertTrue(s.isMaker)
    }

    @Test
    fun `рыночный с рождения исполняется по текущей цене - паритет R296`() {
        // buy-лимит 100 при рынке 99.20 (0.8% — за буфером): биржа дала бы ~99.20,
        // а не протухший лимит (инцидент JASMY 04.10: фантомные -38% с рождения)
        val f = SimFillModel.limitFill(isLong = true, limit = 100.0, price = 99.20)
        assertEquals(99.20, f.price, 1e-12)
        assertEquals(SimFillModel.Kind.MARKETABLE, f.kind)
        assertFalse(f.isMaker)
        // sell-лимит 100 при рынке 100.80
        val s = SimFillModel.limitFill(isLong = false, limit = 100.0, price = 100.80)
        assertEquals(100.80, s.price, 1e-12)
        assertFalse(s.isMaker)
    }

    @Test
    fun `граница буфера - ровно 0_5 процентов ещё по лимиту`() {
        val atEdge = SimFillModel.limitFill(isLong = true, limit = 100.0, price = 99.50)
        assertEquals(100.0, atEdge.price, 1e-12)   // price == limit - th: не marketable
        val beyond = SimFillModel.limitFill(isLong = true, limit = 100.0, price = 99.4999)
        assertEquals(99.4999, beyond.price, 1e-9)
    }

    @Test
    fun `тейкер проскальзывает против стороны`() {
        val buy = SimFillModel.takerFill(isLong = true, price = 100.0)
        assertEquals(100.0 * 1.0003, buy.price, 1e-9)   // покупает дороже
        assertEquals(SimFillModel.Kind.TAKER, buy.kind)
        val sell = SimFillModel.takerFill(isLong = false, price = 100.0)
        assertEquals(100.0 * 0.9997, sell.price, 1e-9)  // продаёт дешевле
    }

    @Test
    fun `касание и пересечение - семантика контуров задокументирована`() {
        // inclusive (IHG-2): касание фитилём достаточно
        assertTrue(SimFillModel.touched(isLong = true, limit = 100.0, price = 100.0))
        // strict (ACTA §6): нужно пересечение
        assertFalse(SimFillModel.crossed(isLong = true, limit = 100.0, price = 100.0))
        assertTrue(SimFillModel.crossed(isLong = true, limit = 100.0, price = 99.999))
        assertTrue(SimFillModel.touched(isLong = false, limit = 100.0, price = 100.0))
        assertFalse(SimFillModel.crossed(isLong = false, limit = 100.0, price = 100.0))
    }

    @Test
    fun `мусор на входе не роняет модель`() {
        val f = SimFillModel.limitFill(isLong = true, limit = 0.0, price = 100.0)
        assertEquals(0.0, f.price, 1e-12)
        val t = SimFillModel.takerFill(isLong = true, price = 0.0)
        assertEquals(0.0, t.price, 1e-12)
    }

    @Test
    fun `ALGO paperFillPrice делегирует единому закону без смены поведения`() {
        // побайтовый паритет с законом R296 на обеих ветках
        assertEquals(100.0, ScannerOrderEngine.paperFillPrice(true, 99.60, 100.0), 1e-12)
        assertEquals(99.20, ScannerOrderEngine.paperFillPrice(true, 99.20, 100.0), 1e-12)
        assertEquals(100.0, ScannerOrderEngine.paperFillPrice(false, 100.40, 100.0), 1e-12)
        assertEquals(100.80, ScannerOrderEngine.paperFillPrice(false, 100.80, 100.0), 1e-12)
        assertEquals(SimFillModel.MARKETABLE_BUFFER_PCT,
            ScannerOrderEngine.PAPER_FILL_MARKETABLE_PCT, 1e-12)
    }
}
