package com.cryptobot.app

import com.cryptobot.app.capsule.B3Logic
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** AEGIS: стоп должен покрывать круг taker-комиссий и оставить минимум 0,4R. */
class B3CostFloorTest {
    private val rules = B3Logic.Rules(0.01, 0.001, 0.001, 1_000_000.0, 10.0)
    private fun row(fee: Double = B3Logic.TAKER_FEE) = B3Logic.FastRow(
        "TESTUSDT", 100.0, 99.99, 100.01, 0.0, 50_000_000.0, 0.0,
        3_600_000L, 1.0, 0.0, 0.5, 1.0, fee, rules)
    private val account = B3Logic.AccountContext(10_000.0, 0.003, 4.0,
        0.0, -150.0, 0L, emptyList(), 0, 2)

    @Test fun `прижатый стоп ниже cost hurdle отклоняется а не расширяется`() {
        val d = B3Logic.buildTrade(row(), account, B3Logic.Side.LONG, 99.9, 0)
        assertFalse(d.ok)
        assertTrue(d.reason.contains("комисс"))
    }

    @Test fun `стоп с запасом оставляет TP 1_4R и netR выше 0_4`() {
        val d = B3Logic.buildTrade(row(), account, B3Logic.Side.LONG, 99.5, 0)
        assertTrue(d.reason, d.ok)
        val t = d.trade!!
        assertTrue(t.netR >= B3Logic.MIN_NET_R)
        val expected = t.entry + (t.entry - t.stop) * B3Logic.TP_R
        assertTrue(kotlin.math.abs(t.takeProfit - expected) <= rules.tickSize + 1e-9)
    }

    @Test fun `завышенная комиссия уничтожает netR и запрещает сделку`() {
        val d = B3Logic.buildTrade(row(0.01), account, B3Logic.Side.LONG, 99.5, 0)
        assertFalse(d.ok)
    }

    @Test fun `minStopPct наследует формулу TP 1_4 MIN_NET_R 0_4`() {
        val hurdle = B3Logic.minStopPct(B3Logic.TAKER_FEE)
        assertTrue(hurdle > 0.0015 && hurdle < 0.0016)
        assertTrue(B3Logic.minStopPct(0.0) > hurdle)
    }
}
