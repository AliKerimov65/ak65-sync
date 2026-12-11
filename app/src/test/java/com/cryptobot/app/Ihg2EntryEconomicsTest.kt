package com.cryptobot.app

import com.cryptobot.app.engine.Ihg2Brain
import com.cryptobot.app.engine.Ihg2BrainBucket
import com.cryptobot.app.engine.IhgConfig
import com.cryptobot.app.engine.Ihg2EntryCore
import com.cryptobot.app.engine.Ihg2Regime
import com.cryptobot.app.engine.IhgLegSide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Ihg2EntryEconomicsTest {
    private val t0 = 1_791_600_000_000L
    private val cfg = IhgConfig(id = "economics", symbol = "BTCUSDT", paperEquityUsdt = 10_000.0)
    private val state = ihg2RangeState(t0).copy(
        id = "economics",
        adx = 30.0,
        regime = Ihg2Regime.UNCERTAIN.name,
        revLUntilMs = 0L,
        revSUntilMs = 0L,
        revLLevel = 0.0,
        revSLevel = 0.0,
    )

    @Test
    fun `cold hedge uses break-even prior and explicit SIM exploration`() {
        val evaluation = Ihg2EntryCore.evaluateHedgeDecision(
            state, cfg, IhgLegSide.LONG, Ihg2Regime.UNCERTAIN, null, 0, t0)
        val decision = evaluation.decision!!

        // Доктрина: до статистики p = p0 — математический порог безубыточности
        // САМОЙ геометрии плана (R359 якорит котировку на крае окна, поэтому
        // привязка к конкретным цифрам 0.55/1.70 недопустима).
        val grossWin = decision.target - decision.limitPrice
        val grossLoss = decision.limitPrice - decision.invalidation
        assertEquals(grossLoss / (grossWin + grossLoss),
            decision.probabilityCalibrated, 1e-12)
        assertTrue(decision.expectedValueNet < 0.0)
        assertTrue(decision.exploration)
        assertEquals("EXPLORATION", evaluation.stage)
        assertTrue(decision.why.contains("edge не доказан"))
    }

    @Test
    fun `cold exploration never opens LIVE`() {
        val evaluation = Ihg2EntryCore.evaluateHedgeDecision(
            state, cfg.copy(paperMode = false), IhgLegSide.LONG,
            Ihg2Regime.UNCERTAIN, null, 0, t0)
        assertNull(evaluation.decision)
        assertEquals("EV", evaluation.stage)
    }

    @Test
    fun `validated risk uses conservative Wilson bound`() {
        val learned = Ihg2BrainBucket(n = 100, win = 1.0)
        val evaluation = Ihg2EntryCore.evaluateHedgeDecision(
            state, cfg, IhgLegSide.LONG, Ihg2Regime.UNCERTAIN, learned, 0, t0)
        val decision = evaluation.decision!!

        assertEquals(0.95, decision.probabilityCalibrated, 1e-12)
        assertTrue(decision.expectedValueNet > 0.0)
        assertFalse(decision.exploration)
        assertTrue(decision.probabilitySamples >= Ihg2Brain.MIN_N)
    }

    @Test
    fun `Wilson bound is below observed frequency and grows with evidence`() {
        val small = Ihg2EntryCore.wilsonLowerBound(0.7, 10)
        val large = Ihg2EntryCore.wilsonLowerBound(0.7, 100)
        assertTrue(small < large)
        assertTrue(large < 0.7)
        assertEquals(0.6041514536665332, large, 1e-12)
    }
}
