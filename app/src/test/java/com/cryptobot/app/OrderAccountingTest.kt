package com.cryptobot.app

import com.cryptobot.app.engine.OrderAccounting
import com.cryptobot.app.engine.ScannerRisk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R50: чистая учётная математика ордеров, извлечённая из ScannerOrderEngine.
 * Критично для «плачевных результатов»: от этих формул зависят ступени TP,
 * зачёт ПнЛ биржевых филов, комиссии финализации и геометрия усреднения.
 *
 * Включая регрессию R50-FIX: биржевой фил TP2 ПОСЛЕ принятой ступени 1
 * (closedFraction=0.4) — старый абсолютный порог 0.65×qty не срабатывал
 * никогда; порог ступени — дельта самой ступени.
 */
class OrderAccountingTest {

    private val qty = 100.0
    private val maker = 0.0002
    private val taker = 0.0005

    // ---------------- вывод ступени TP из positionSize ----------------

    // (1) Нет позиции / нулевой qty — ступень не меняется, расхождения нет
    @Test
    fun inferNoPositionKeepsStage() {
        val s = OrderAccounting.inferTpStageFromPosition(qty, 0.0, 0.0, 1, true, true)
        assertEquals(1, s.inferredStage)
        assertFalse(s.diverged)
    }

    // (2) Биржевой фил TP1: позиция сократилась на 40% сверх closedFraction=0
    @Test
    fun inferTp1Fill() {
        val s = OrderAccounting.inferTpStageFromPosition(qty, 0.0, 60.0, 0, true, true)
        assertEquals(1, s.inferredStage)
        assertEquals(0.40, s.closedActual, 1e-9)
        assertFalse(s.diverged)
    }

    // (3) Регрессия: SL_PARTIAL 50% уже записан в closedFraction и НЕ должен
    // читаться как биржевой фил TP1 на ступени 0
    @Test
    fun inferSlPartialIsNotTp1() {
        val s = OrderAccounting.inferTpStageFromPosition(qty, 0.5, 50.0, 0, true, true)
        assertEquals(0, s.inferredStage)
        assertFalse(s.diverged)
    }

    // (4) R50-FIX: фил TP2 ПОСЛЕ принятой ступени 1 (closedFraction=0.4,
    // позиция 60→30) — дельта 0.30×qty ≥ порога (TP2_FRAC−0.05)×qty
    @Test
    fun inferTp2AfterStage1() {
        val s = OrderAccounting.inferTpStageFromPosition(qty, 0.4, 30.0, 1, false, true)
        assertEquals(2, s.inferredStage)
        assertEquals(0.70, s.closedActual, 1e-9)
    }

    // (5) Переход 0→2 одним проходом (оба лимита исполнились, пока приложение
    // было мертво): unexpected 0.70×qty проходит оба порога
    @Test
    fun inferJumpZeroToTwo() {
        val s = OrderAccounting.inferTpStageFromPosition(qty, 0.0, 30.0, 0, true, true)
        assertEquals(2, s.inferredStage)
    }

    // (6) Допуск 5%: сокращение чуть НИЖЕ порога ступени — ступень не
    // выводится, но фиксируется расхождение (доверяем бирже)
    @Test
    fun inferToleranceAndDivergence() {
        // TP1 порог: 0.35×qty = 35; сокращение 34 → ступени нет, |66−100|=34 > 5
        val s = OrderAccounting.inferTpStageFromPosition(qty, 0.0, 66.0, 0, true, true)
        assertEquals(0, s.inferredStage)
        assertTrue(s.diverged)
        // Ровно на пороге — выводится (>=)
        val at = OrderAccounting.inferTpStageFromPosition(qty, 0.0, 65.0, 0, true, true)
        assertEquals(1, at.inferredStage)
    }

    // (7) Без размещённого лимита соответствующая ступень не выводится
    @Test
    fun inferRequiresPlacedLimit() {
        val noTp1 = OrderAccounting.inferTpStageFromPosition(qty, 0.0, 60.0, 0, false, true)
        assertEquals(0, noTp1.inferredStage)
        val noTp2 = OrderAccounting.inferTpStageFromPosition(qty, 0.0, 30.0, 0, true, false)
        assertEquals(1, noTp2.inferredStage)   // TP1 выводится, TP2 — нет
    }

    // ---------------- нетто биржевого maker-фила ----------------

    // (8) Лонг и шорт: валовая направления минус maker-комиссии входа и выхода
    // (комиссии различаются оборотом — считаются от entry+tp, не зеркальны)
    @Test
    fun exchangeTpPnlLongShort() {
        val fq = qty * ScannerRisk.TP1_FRAC     // 40
        val l = OrderAccounting.exchangeTpPnl(100.0, 101.0, fq, true, maker)
        assertEquals(40.0 - fq * 201.0 * maker, l, 1e-9)   // 40 − 1.608
        val s = OrderAccounting.exchangeTpPnl(100.0, 99.0, fq, false, maker)
        assertEquals(40.0 - fq * 199.0 * maker, s, 1e-9)   // 40 − 1.592
        // Убыточный фил лонга (цена ниже входа)
        val loss = OrderAccounting.exchangeTpPnl(100.0, 99.0, fq, true, maker)
        assertEquals(-40.0 - fq * 199.0 * maker, loss, 1e-9)
    }

    // (8а) А7 (аудит v4.86): биржевой TP — триггер-маркет (taker, R91), вход
    // лимитом — maker: нетто при (maker, taker) строго меньше нетто при
    // (maker, maker) ровно на qty×tp×(taker−maker); дефолт 5-аргументный —
    // прежняя maker-модель (обратная совместимость)
    @Test
    fun exchangeTpPnlTakerExit() {
        val fq = qty * ScannerRisk.TP1_FRAC     // 40
        val taker = 0.00055
        val bothMaker = OrderAccounting.exchangeTpPnl(100.0, 101.0, fq, true, maker)
        val takerExit = OrderAccounting.exchangeTpPnl(100.0, 101.0, fq, true,
            entryFeeRate = maker, exitFeeRate = taker)
        assertEquals(bothMaker - fq * 101.0 * (taker - maker), takerExit, 1e-9)
        assertTrue("taker-выход строго дороже", takerExit < bothMaker)
        // маркет-вход S1 (taker) + taker-выход: обе ноги по taker
        val takerBoth = OrderAccounting.exchangeTpPnl(100.0, 101.0, fq, true,
            entryFeeRate = taker, exitFeeRate = taker)
        assertEquals(40.0 - fq * 100.0 * taker - fq * 101.0 * taker, takerBoth, 1e-9)
        // шорт зеркально: раздельные ставки
        val shortMt = OrderAccounting.exchangeTpPnl(100.0, 99.0, fq, false,
            entryFeeRate = maker, exitFeeRate = taker)
        assertEquals(40.0 - fq * 100.0 * maker - fq * 99.0 * taker, shortMt, 1e-9)
    }

    // ---------------- комиссии финализации ----------------

    // (9) Комиссии из execution/list масштабируются долей ОСТАТКА (без
    // задвоения частичных); legacy closedFraction=0 — полная сумма
    @Test
    fun finalFeesExecScaledByRemainder() {
        assertEquals(6.0, OrderAccounting.finalFees(10.0, 0.4, qty, 100.0, 101.0, taker), 1e-9)
        assertEquals(10.0, OrderAccounting.finalFees(10.0, 0.0, qty, 100.0, 101.0, taker), 1e-9)
    }

    // (10) Нет статистики (null/0) → taker-формула по обороту остатка
    @Test
    fun finalFeesFallbackTaker() {
        // rem=0.6: (60×100 + 60×101) × 0.0005 = 6.03
        assertEquals(6.03, OrderAccounting.finalFees(null, 0.4, qty, 100.0, 101.0, taker), 1e-9)
        assertEquals(6.03, OrderAccounting.finalFees(0.0, 0.4, qty, 100.0, 101.0, taker), 1e-9)
    }

    // ---------------- усреднение ----------------

    // (11) Геометрия усреднения: новый вход/объём, масштаб целей, маржа, комиссия
    @Test
    fun averagedPositionMath() {
        val a = OrderAccounting.averagedPosition(100.0, 10.0, 90.0, 0.5, 10, maker)!!
        assertEquals(5.0, a.addQty, 1e-9)
        assertEquals(15.0, a.newQty, 1e-9)
        assertEquals((1000.0 + 450.0) / 15.0, a.newEntry, 1e-9)   // 96.6667
        assertEquals(a.newEntry / 100.0, a.ratio, 1e-9)
        assertEquals(5.0 * 90.0 / 10, a.addMargin, 1e-9)          // 45
        assertEquals(5.0 * 90.0 * maker, a.addFees, 1e-9)         // 0.09
    }

    // (12) Нулевые параметры докупки → null (усреднение невозможно)
    @Test
    fun averagedPositionRejectsZero() {
        assertNull(OrderAccounting.averagedPosition(100.0, 10.0, 90.0, 0.0, 10, maker))
        assertNull(OrderAccounting.averagedPosition(100.0, 10.0, 0.0, 0.5, 10, maker))
        assertNull(OrderAccounting.averagedPosition(100.0, 0.0, 90.0, 0.5, 10, maker))
    }
}
