package com.cryptobot.app

import com.cryptobot.app.capsule.B2Logic
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Б2-4 «закон издержек» (IHG-4): риск сделки ≥ 4× худший круговой оборот
 * (taker вход 0.055% + taker выход 0.055% → пол 0.44%). Сетап уже пола
 * математически обречён — асимметрия журнала 10–14.12 (PF 0.52).
 */
class B2CostFloorTest {
    private val rules = B2Logic.Rules(0.01, 0.001, 0.001, 1_000_000.0, 10.0)

    private fun signal(sweepExtreme: Double) = B2Logic.Signal(
        "T|LO|L|1", "TESTUSDT", true, 100.0, 105.0, sweepExtreme,
        1.0, 1.0, 4.0, 1L, 2L)

    @Test
    fun `риск выше 4 кругов издержек проходит`() {
        // SL = 99.25 − 0.3×ATR ≈ 98.95 → риск ≈ 1.3% > 0.44%
        val d = B2Logic.prepareEntry(signal(99.25), 100.2, 0.01, 50.0, rules)
        assertNotNull(d.reason, d.plan)
    }

    @Test
    fun `риск ниже 4 кругов издержек отклоняется законом издержек`() {
        // SL = 100.15 − 0.3×ATR ≈ 99.85 → риск ≈ 0.38% < 0.44%
        val d = B2Logic.prepareEntry(signal(100.15), 100.2, 0.01, 50.0, rules)
        assertNull(d.plan)
    }
}
