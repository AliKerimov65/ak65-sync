package com.cryptobot.app

import com.cryptobot.app.engine.ihgAutoTargetPlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R37: автонастройка мастера IHG-бота под цель «нетто сделки ≥ 10 USDT».
 *  - шаг решётки НЕ увеличивается (частота сделок сохраняется) — цель
 *    достигается номиналом ноги, плечом, маржой и эквити;
 *  - плечо поднимается только при необходимости (минимальное достаточное);
 *    R84: потолок автонастройки 20x (R43) СНЯТ полностью — предел подбора =
 *    фактический максимум Bybit инструмента (maxLeverage);
 *  - лимит маржи полного окна (ТЗ 20% эквити) соблюдается всегда;
 *  - в симуляции недостающий эквити поднимается автоматически; в live —
 *    честный отказ с указанием нужной суммы.
 *
 * Фикстуры: g = 0.3%, maker 0.02% → край круга 0.26%; цель 10 USDT →
 * номинал ноги 10 / 0.0026 = 3846.15 USDT; W=6 → 12 ног.
 */
class IhgAutoTargetTest {

    private val g = 0.3
    private val maker = 0.0002
    private val w = 6
    private val notionalNeed = 10.0 / 0.0026   // 3846.1538

    private fun plan(
        target: Double = 10.0,
        equity: Double = 100_000.0,
        fixed: Boolean = false,
        cur: Int = 3,
        maxL: Int = 25,
        gPct: Double = g,
    ) = ihgAutoTargetPlan(
        targetNetUsdt = target, equity = equity, equityFixed = fixed,
        gPct = gPct, windowLevels = w, makerFee = maker,
        currentLeverage = cur, maxLeverage = maxL)

    // ---------- запас эквити большой — плечо не трогаем ----------

    @Test
    fun headroomKeepsCurrentLeverage() {
        val p = plan(equity = 100_000.0, cur = 3)
        assertTrue(p.feasible)
        assertFalse(p.equityBumped)
        assertEquals(3, p.leverage)                      // levNeed=3 → без подъёма
        assertEquals(notionalNeed, p.notionalUsdt, 1e-6)
        assertEquals(notionalNeed / 3, p.legMarginUsdt, 1e-6)
        assertEquals(12 * notionalNeed / 3, p.fullWindowMarginUsdt, 1e-4)
        assertEquals(15.3846, p.fullWindowMarginPct, 1e-3)
        assertEquals(10.0, p.netPerRoundUsdt, 1e-6)
    }

    // ---------- эквити тесный — плечо поднимается ровно настолько, насколько нужно ----------

    @Test
    fun leverageRaisedToMinimumSufficient() {
        // levNeed = ceil(15.385) = 16 — вписывается в R43-потолок 20x:
        // плечо поднимается ровно до 16x, эквити не трогаем
        val p = plan(equity = 15_000.0, cur = 3, maxL = 25)
        assertTrue(p.feasible)
        assertFalse(p.equityBumped)
        assertEquals(16, p.leverage)
        assertEquals(15_000.0, p.equityUsdt, 1e-9)
        assertEquals(notionalNeed / 16, p.legMarginUsdt, 1e-6)
        assertTrue(p.fullWindowMarginPct <= 20.0 + 1e-6)
        assertTrue(p.note.contains("3x → 16x"))
    }

    @Test
    fun leverageNeverBelowCurrent() {
        // levNeed=3, но пользователь стоит на 10x — не понижаем (его выбор)
        val p = plan(equity = 100_000.0, cur = 10)
        assertTrue(p.feasible)
        assertEquals(10, p.leverage)
    }

    @Test
    fun currentLeverageAboveFormerCapIsKept() {
        // R84: потолка 20x больше нет — пользователь на 25x сохраняет своё плечо
        val p = plan(equity = 100_000.0, cur = 25, maxL = 50)
        assertTrue(p.feasible)
        assertEquals(25, p.leverage)
        assertTrue(p.note.contains("Текущего плеча 25x достаточно"))
    }

    // ---------- эквити критически мал: симуляция поднимает эквити, live — отказ ----------

    @Test
    fun simulationBumpsEquityAtMaxLeverage() {
        val p = plan(equity = 5_000.0, fixed = false, maxL = 25)
        assertTrue(p.feasible)
        assertTrue(p.equityBumped)
        assertEquals(25, p.leverage)                     // levNeed=47 > макс. Bybit 25x (R84)
        assertEquals(9_230.77, p.equityUsdt, 0.01)       // 12×(3846.15/25)×100/20
        assertEquals(20.0, p.fullWindowMarginPct, 1e-6)  // ровно лимит ТЗ
        assertEquals(10.0, p.netPerRoundUsdt, 1e-6)
    }

    @Test
    fun liveRefusesWhenEquityInsufficient() {
        val p = plan(equity = 5_000.0, fixed = true, maxL = 25)
        assertFalse(p.feasible)                          // live-эквити не «рисуется»
        assertFalse(p.equityBumped)
        assertEquals(5_000.0, p.equityUsdt, 1e-9)
        assertEquals(9_230.77, p.requiredEquityUsdt, 0.01)
        assertTrue(p.note.contains("9231"))            // %.0f от 9230.77
    }

    // ---------- недостижимые случаи без увеличения шага ----------

    @Test
    fun edgeNonPositiveIsRefused() {
        // g=0.03% < комиссии 0.04% — только увеличение шага помогло бы, но шаг не трогаем
        val p = plan(gPct = 0.03)
        assertFalse(p.feasible)
        val p0 = plan(gPct = 0.04)
        assertFalse(p0.feasible)
    }

    @Test
    fun belowMinNotionalIsRefused() {
        // Цель 0.01 USDT → номинал 3.85 < минимума Bybit 5 USDT
        val p = plan(target = 0.01)
        assertFalse(p.feasible)
    }

    // ---------- live до старта: эквити неизвестен — проверка на движке ----------

    @Test
    fun liveUnknownEquityDefersMarginCheck() {
        val p = plan(equity = 0.0, fixed = true)
        assertTrue(p.feasible)
        assertEquals(3, p.leverage)                      // плечо пользователя
        assertFalse(p.equityBumped)
        assertTrue(p.note.startsWith("Live"))
    }

    // ---------- инварианты: лимит маржи и цель нетто держатся на всей полосе эквити ----------

    @Test
    fun invariantsHoldAcrossEquitySweep() {
        var eq = 6_000.0
        while (eq <= 120_000.0) {
            val p = plan(equity = eq)
            assertTrue("feasible @ $eq", p.feasible)
            assertTrue("лимит маржи 20% @ $eq: ${p.fullWindowMarginPct}",
                p.fullWindowMarginPct <= 20.0 + 1e-6)
            assertTrue("нетто ≥ цели @ $eq", p.netPerRoundUsdt >= 10.0 - 1e-6)
            assertTrue("плечо в [3, 25] @ $eq", p.leverage in 3..25)   // R84: предел = макс. Bybit 25x
            eq += 3_700.0
        }
    }
}
