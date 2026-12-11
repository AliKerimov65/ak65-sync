package com.cryptobot.app

import com.cryptobot.app.engine.IhgConfig
import com.cryptobot.app.engine.Ihg2EntryCore
import com.cryptobot.app.engine.Ihg2Regime
import com.cryptobot.app.engine.IhgLegSide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** R359 (vc359): исполнимость и прибыльность хедж-режима.
 *  1) котировка якорится на КРАЙ локального окна (не mid-price) — свип за край
 *     заполняет лимит, «вынос-возврат» работает на мейкера;
 *  2) TTL кампании достаточен для касания уровней (прежние 2 бара давали
 *     сутками ноль fills — «ХЕДЖ-ПОИСК … отрицательную сделку не открываю»);
 *  3) глубокие уровни ниже минимального номинала обрезаются, а не режут
 *     всю сетку (на малом эквити входов не было вообще). */
class Ihg2HedgeProfitabilityTest {
    private val t0 = 1_791_600_000_000L

    private fun market(equity: Double = 10_000.0, side: IhgLegSide = IhgLegSide.LONG) =
        ihg2RangeState(t0, side).copy(
            id = "r359", equity0 = equity, adx = 30.0,
            regime = Ihg2Regime.UNCERTAIN.name,
            revLUntilMs = 0L, revSUntilMs = 0L, revLLevel = 0.0, revSLevel = 0.0,
        )

    private fun cfg(equity: Double) = IhgConfig(
        id = "r359", symbol = "TESTUSDT", paperEquityUsdt = equity,
    )

    @Test
    fun `хедж котировка ЛОНГ якорится на поддержку окна а не на mid-price`() {
        val st = market()
        val atr = Ihg2EntryCore.atr(st.fastCandles)!!
        val window = st.fastCandles.takeLast(24)
        val low = window.minOf { it.low }
        val high = window.maxOf { it.high }
        val d = Ihg2EntryCore.evaluateHedgeDecision(st, cfg(10_000.0),
            IhgLegSide.LONG, Ihg2Regime.UNCERTAIN, null, 0, t0).decision
        assertNotNull(d)
        assertEquals(low + atr * 0.10, d!!.limitPrice, 1e-9)
        assertEquals(low - atr * 0.45, d.invalidation, 1e-9)
        assertEquals(minOf(high - atr * 0.05, d.limitPrice + atr * 1.60), d.target, 1e-9)
        assertTrue(d.limitPrice < st.lastPrice)
    }

    @Test
    fun `хедж котировка ШОРТ якорится на сопротивление окна симметрично`() {
        val st = market(side = IhgLegSide.SHORT)
        val atr = Ihg2EntryCore.atr(st.fastCandles)!!
        val window = st.fastCandles.takeLast(24)
        val low = window.minOf { it.low }
        val high = window.maxOf { it.high }
        val d = Ihg2EntryCore.evaluateHedgeDecision(st, cfg(10_000.0),
            IhgLegSide.SHORT, Ihg2Regime.UNCERTAIN, null, 0, t0).decision
        assertNotNull(d)
        assertEquals(high - atr * 0.10, d!!.limitPrice, 1e-9)
        assertEquals(high + atr * 0.45, d.invalidation, 1e-9)
        assertEquals(maxOf(low + atr * 0.05, d.limitPrice - atr * 1.60), d.target, 1e-9)
        assertTrue(d.limitPrice > st.lastPrice)
    }

    @Test
    fun `TTL хедж кампании достаточен для касания котировки`() {
        val st = market()
        val grid = Ihg2EntryCore.evaluateHedgeGridDecisions(st, cfg(10_000.0),
            IhgLegSide.LONG, Ihg2Regime.UNCERTAIN, null, 0, t0)
        assertTrue(grid.isNotEmpty())
        val gd = grid.first().decision
        assertNotNull(gd)
        // 1-минутные бары фикстуры: прежний TTL был 2 минуты, новый — ≥ 15 минут
        assertTrue(gd!!.expiresAtMs >= t0 + 15 * 60_000L)

        val single = Ihg2EntryCore.evaluateHedgeDecision(st, cfg(10_000.0),
            IhgLegSide.LONG, Ihg2Regime.UNCERTAIN, null, 0, t0).decision
        assertNotNull(single)
        assertTrue(single!!.expiresAtMs >= t0 + 30 * 60_000L)
    }

    @Test
    fun `глубокие уровни ниже минимального номинала обрезаются а сетка живёт`() {
        // Доктринальный шаг (STEP_K=0.5 ATR) и эквити 110: полная 4-уровневая
        // сетка даёт ближний уровень ниже 5 USDT, но 3-уровневая — исполнима.
        val st = market(equity = 110.0)
        val grid = Ihg2EntryCore.evaluateHedgeGridDecisions(st, cfg(110.0),
            IhgLegSide.LONG, Ihg2Regime.UNCERTAIN, null, 0, t0)
        val decisions = grid.mapNotNull { it.decision }
        assertEquals(3, decisions.size)
        assertTrue(grid.first().reason.contains("обрезано 1"))
        assertTrue(decisions.all { it.limitPrice * it.riskQty >= 5.0 })
        assertEquals("GRID_3_OF_3", decisions.last().trigger)
    }

    @Test
    fun `эквити не тянущее даже один уровень честно отклоняется SIZE`() {
        val st = market(equity = 10.0)
        val grid = Ihg2EntryCore.evaluateHedgeGridDecisions(st, cfg(10.0),
            IhgLegSide.LONG, Ihg2Regime.UNCERTAIN, null, 0, t0)
        assertEquals(1, grid.size)
        assertNull(grid.single().decision)
        assertEquals("SIZE", grid.single().stage)
    }
}
