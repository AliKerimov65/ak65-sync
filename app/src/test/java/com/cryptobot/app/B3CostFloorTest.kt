package com.cryptobot.app

import com.cryptobot.app.capsule.B3Logic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Б3-5: закон издержек IHG-4 — прижатый стоп расширяется до пола риска. */
class B3CostFloorTest {

    @Test
    fun widen_tightLongStop_toCostFloor() {
        // entry=100, прижатый стоп 99.90 → риск 0.10% < пола 0.44% → расширение
        val sl = B3Logic.widenStopToFloor(100.0, 99.90, 1.0, 0.44)
        assertTrue("стоп должен уйти ниже 99.90", sl < 99.90)
        assertTrue("риск должен достать до пола",
            B3Logic.riskPctOf(100.0, sl, 1.0) >= 0.44)
    }

    @Test
    fun keep_wideLongStop_unchanged() {
        // entry=100, стоп 98.0 → риск 2% ≥ пола → без изменений
        val sl = B3Logic.widenStopToFloor(100.0, 98.0, 1.0, 0.44)
        assertEquals(98.0, sl, 1e-9)
    }

    @Test
    fun widen_tightShortStop_mirror() {
        // шорт: стоп 100.15 (риск 0.15%) → расширение вверх за пол
        val sl = B3Logic.widenStopToFloor(100.0, 100.15, -1.0, 0.44)
        assertTrue("стоп шорта должен уйти выше 100.15", sl > 100.15)
        assertTrue("риск шорта должен достать до пола",
            B3Logic.riskPctOf(100.0, sl, -1.0) >= 0.44)
    }
}
