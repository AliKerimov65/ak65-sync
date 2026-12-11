package com.cryptobot.app

import com.cryptobot.app.engine.AdvisorLog
import com.cryptobot.app.engine.AdvisorPowers
import com.cryptobot.app.engine.PositionAdvisor
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * R293 «ПОЛНОМОЧИЯ» — контроллер железных инвариантов и жюри ghost-отчёта.
 *
 * Матрица инвариантов: стоп только ближе (лонг/шорт), стоп не за ценой,
 * безубыток по стороне, добавки структурно отсутствуют в словаре действий.
 * Матрица жюри: три проверки, граничные значения, двойной замок.
 * Исполнение без движка — вето, а не падение; флаг OFF — чистая тень.
 */
class AdvisorPowersR293Test {

    @Before
    fun setUp() { AdvisorPowers.resetForTests() }

    @After
    fun tearDown() { AdvisorPowers.resetForTests() }

    // ---------------- жюри ghost-отчёта ----------------

    private fun sc(resolved: Int = 0, right: Int = 0, wrong: Int = 0,
                   avgDelta: Double = 0.0, accuracy: Double = 0.0) =
        PositionAdvisor.Scorecard(
            proposalsTotal = resolved, ghostOpen = 0, resolved = resolved,
            right = right, wrong = wrong, neutral = 0,
            avgDelta = avgDelta, accuracy = accuracy, modelTag = "")

    @Test
    fun gate_closed_when_no_ghost_outcomes() {
        val g = AdvisorPowers.gateChecks(sc())
        assertEquals(3, g.size)
        assertTrue(g.none { it.ok })
        assertFalse(AdvisorPowers.gateOpen(sc()))
    }

    @Test
    fun gate_opens_exactly_at_thresholds() {
        val ok = sc(resolved = AdvisorPowers.GATE_MIN_RESOLVED,
            right = 20, wrong = 10,
            avgDelta = AdvisorPowers.GATE_MAX_AVG_DELTA,
            accuracy = AdvisorPowers.GATE_MIN_ACCURACY)
        assertTrue(AdvisorPowers.gateChecks(ok).all { it.ok })
        assertTrue(AdvisorPowers.gateOpen(ok))
    }

    @Test
    fun gate_closed_below_min_resolved() {
        assertFalse(AdvisorPowers.gateOpen(sc(resolved = 29,
            avgDelta = -0.1, accuracy = 80.0)))
    }

    @Test
    fun gate_closed_below_min_accuracy() {
        assertFalse(AdvisorPowers.gateOpen(sc(resolved = 40,
            avgDelta = -0.1, accuracy = 54.9)))
    }

    @Test
    fun gate_closed_when_avg_delta_not_negative_enough() {
        assertFalse(AdvisorPowers.gateOpen(sc(resolved = 40,
            avgDelta = -0.04, accuracy = 80.0)))
    }

    @Test
    fun gate_closed_when_advisor_wrong_on_average() {
        assertFalse(AdvisorPowers.gateOpen(sc(resolved = 40,
            avgDelta = 0.3, accuracy = 90.0)))
    }

    // ---------------- инвариант «стоп только ближе» ----------------

    @Test
    fun stop_closer_matrix_long() {
        assertTrue(AdvisorPowers.isStopCloser(true, 100.0, 101.0))   // ближе
        assertFalse(AdvisorPowers.isStopCloser(true, 100.0, 100.0))  // тот же
        assertFalse(AdvisorPowers.isStopCloser(true, 100.0, 99.0))   // дальше
        assertTrue(AdvisorPowers.isStopCloser(true, 0.0, 50.0))      // не было стопа
        assertFalse(AdvisorPowers.isStopCloser(true, 100.0, 0.0))    // снятие стопа
        assertFalse(AdvisorPowers.isStopCloser(true, 100.0, -5.0))   // мусор
    }

    @Test
    fun stop_closer_matrix_short() {
        assertTrue(AdvisorPowers.isStopCloser(false, 100.0, 99.0))
        assertFalse(AdvisorPowers.isStopCloser(false, 100.0, 100.0))
        assertFalse(AdvisorPowers.isStopCloser(false, 100.0, 101.0))
        assertTrue(AdvisorPowers.isStopCloser(false, 0.0, 50.0))
        assertFalse(AdvisorPowers.isStopCloser(false, 100.0, 0.0))
    }

    @Test
    fun stop_beyond_price_is_vetoed() {
        // лонг: стоп выше текущей цены — мгновенное срабатывание
        assertTrue(AdvisorPowers.stopBeyondPrice(true, 100.0, 99.0))
        assertFalse(AdvisorPowers.stopBeyondPrice(true, 98.0, 99.0))
        // шорт: стоп ниже текущей цены — мгновенное срабатывание
        assertTrue(AdvisorPowers.stopBeyondPrice(false, 100.0, 101.0))
        assertFalse(AdvisorPowers.stopBeyondPrice(false, 102.0, 101.0))
        // нет цены — не двигаем вслепую
        assertTrue(AdvisorPowers.stopBeyondPrice(true, 100.0, 0.0))
    }

    @Test
    fun breakeven_stop_covers_fees_on_both_sides() {
        val maker = 0.0002; val taker = 0.00055
        val buf = maker + taker + AdvisorPowers.BE_FEE_BUFFER_PCT / 100.0
        val longBe = AdvisorPowers.breakevenStop(true, 100.0, maker, taker)
        assertEquals(100.0 * (1.0 + buf), longBe, 1e-9)
        assertTrue(longBe > 100.0)
        val shortBe = AdvisorPowers.breakevenStop(false, 100.0, maker, taker)
        assertEquals(100.0 * (1.0 - buf), shortBe, 1e-9)
        assertTrue(shortBe < 100.0)
        assertEquals(0.0, AdvisorPowers.breakevenStop(true, 0.0, maker, taker), 0.0)
    }

    // ---------------- добавки структурно запрещены ----------------

    @Test
    fun action_dictionary_has_no_add_size() {
        val names = PositionAdvisor.Action.values().map { it.name }
        assertEquals(listOf("CLOSE_EARLY", "TIGHTEN_SL", "TAKE_PROFIT"), names)
        // ни одно действие не увеличивает размер и не отодвигает уровни
        assertTrue(names.none { it.contains("ADD") || it.contains("INCREASE")
            || it.contains("WIDEN") || it.contains("LOOSEN") })
    }

    // ---------------- исполнение: флаг OFF и отсутствие движка ----------------

    private fun prop(engine: String = "CONTOUR",
                     action: PositionAdvisor.Action = PositionAdvisor.Action.CLOSE_EARLY) =
        PositionAdvisor.Proposal("a1", engine, "ord1", "BTCUSDT", "L",
            action, 0.6, null, 100.0, "тест", 1L)

    @Test
    fun flag_off_means_pure_shadow() {
        // prefs не подключён (контекста в JVM-тесте нет) — полномочия OFF:
        // предложение НЕ уходит в исполнение, счётчики не двигаются
        AdvisorPowers.onProposal(prop())
        assertEquals(0, AdvisorPowers.executedTotal)
        assertEquals(0, AdvisorPowers.vetoedTotal)
    }

    @Test
    fun non_contour_engines_are_stage_two() {
        AdvisorPowers.onProposal(prop(engine = "IHG"))
        AdvisorPowers.onProposal(prop(engine = "ACTA"))
        assertEquals(0, AdvisorPowers.executedTotal)
        assertEquals(0, AdvisorPowers.vetoedTotal)
    }

    @Test
    fun execute_without_engine_is_veto_not_crash() = runBlocking {
        val r = AdvisorPowers.execute(prop())
        assertFalse(r.executed)
        assertEquals(0, AdvisorPowers.executedTotal)
        assertEquals(1, AdvisorPowers.vetoedTotal)
        assertTrue(AdvisorPowers.lastExecDetail.startsWith("ВЕТО"))
    }

    // ---------------- журнал исполнения ----------------

    @Test
    fun exec_line_carries_fact_and_reason() {
        val ok = AdvisorLog.execLine("a1", 123L, "ord1", "C", true, "выход исполнен")
        assertTrue(ok.contains("\"t\":\"e\""))
        assertTrue(ok.contains("\"ok\":1"))
        assertTrue(ok.contains("\"pid\":\"ord1\""))
        assertTrue(ok.contains("\"a\":\"C\""))
        val veto = AdvisorLog.execLine("a2", 124L, "ord2", "T", false, "стоп уже ближе")
        assertTrue(veto.contains("\"ok\":0"))
        assertTrue(veto.contains("стоп уже ближе"))
    }

    @Test
    fun exec_line_escapes_quotes_and_cuts_long_reason() {
        val line = AdvisorLog.execLine("a3", 1L, "o\"3", "P", false,
            "x".repeat(300) + "\nперенос")
        assertTrue(line.contains("o\\\"3"))
        assertFalse(line.contains("\n"))
    }

    // ---------------- изоляция ----------------

    @Test
    fun reset_clears_counters() = runBlocking {
        AdvisorPowers.execute(prop())
        assertEquals(1, AdvisorPowers.vetoedTotal)
        AdvisorPowers.resetForTests()
        assertEquals(0, AdvisorPowers.vetoedTotal)
        assertEquals(0, AdvisorPowers.executedTotal)
        assertEquals("", AdvisorPowers.lastExecDetail)
    }
}
