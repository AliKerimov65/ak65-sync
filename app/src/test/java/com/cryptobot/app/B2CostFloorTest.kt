package com.cryptobot.app

import com.cryptobot.app.capsule.B2Logic
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Минимальная цель 0,30% и полный taker-риск не подменяются грубым ATR-размером. */
class B2CostFloorTest {
    private val rules = B2Logic.Rules(0.01, 0.001, 0.001, 1_000_000.0, 10.0)
    private fun signal(atr: Double) = B2Logic.Signal(
        "TESTUSDT|L|1", "TESTUSDT", true, atr, atr, 1.5, 1L)

    @Test fun `TP 1_8 ATR выше пола 0_30 проходит`() {
        val d = B2Logic.prepareEntry(signal(0.20), 100.0, 1000.0, rules)
        assertNotNull(d.reason, d.plan)
        val p = d.plan!!
        assertTrue((p.tp - p.entry) / p.entry >= 0.0030 - 0.00011)
    }

    @Test fun `TP ниже 0_30 отклоняется до обращения к стакану`() {
        val d = B2Logic.prepareEntry(signal(0.16), 100.0, 1000.0, rules)
        assertNull(d.plan)
        assertTrue(d.reason.contains("0,30%"))
    }

    @Test fun `стоповый риск включает taker slippage и обе комиссии`() {
        val p = B2Logic.prepareEntry(signal(1.0), 100.0, 1000.0, rules).plan!!
        val grossRisk = p.qty * p.riskAbs
        assertTrue(p.riskUsdt > grossRisk)
        assertTrue(p.riskUsdt <= 5.0 + 1e-8)
    }

    @Test fun `круговой taker на ровной цене убыточен`() {
        assertTrue(B2Logic.legNet(true, 100.0, 100.0, 10.0) < 0.0)
        assertTrue(B2Logic.legNet(false, 100.0, 100.0, 10.0) < 0.0)
    }
}
