package com.cryptobot.app

import com.cryptobot.app.data.ActaState
import com.cryptobot.app.engine.BotsPerfSummary
import com.cryptobot.app.engine.Ihg2State
import com.cryptobot.app.engine.ScannerPerfStats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R90: агрегация и форматирование карточки «Результативность ботов»
 * (главная страница) — блоки вкладок (AlgoTrading / Боты / АЦТА) со скопами
 * «сутки» и «итого», строка «Всего», правило свежести дневных накопителей,
 * знаковый PnL, плюрализация.
 */
class BotsPerfSummaryTest {

    private val nowMs = 1_700_000_000_000L   // фиксированный момент для тестов

    private fun perfTotals(closed: Int, wins: Int, pnl: Double) =
        ScannerPerfStats.PerfTotals(
            opened = closed, closed = closed, wins = wins, pnl = pnl,
            winRate = if (closed > 0) wins * 100.0 / closed else 0.0,
            profitFactor = null, avgWin = null, avgLoss = null,
            bestSym = null, bestPnl = null, worstSym = null, worstPnl = null,
            maxLossStreak = 0, paperClosed = 0, realClosed = 0,
            paperPnl = 0.0, realPnl = 0.0, tpDenom = 0,
            tp1Rate = null, tp2Rate = null, tp3Rate = null,
        )

    // ---------- скопы и win-rate ----------

    @Test
    fun `winRateOf пустая история даёт 0`() {
        assertEquals(0.0, BotsPerfSummary.winRateOf(0, 0), 1e-9)
    }

    @Test
    fun `winRateOf три из четырёх даёт 75 процентов`() {
        assertEquals(75.0, BotsPerfSummary.winRateOf(3, 4), 1e-9)
    }

    @Test
    fun `BlockRow win-rate скопов делегирует winRateOf`() {
        val b = BotsPerfSummary.scannerBlock(
            perfTotals(closed = 4, wins = 3, pnl = 1.0),
            perfTotals(closed = 6, wins = 3, pnl = 2.0), running = true)
        assertEquals(75.0, b.todayWinRate, 1e-9)
        assertEquals(50.0, b.totalWinRate, 1e-9)
    }

    // ---------- блоки вкладок ----------

    @Test
    fun `scannerBlock сквозная передача скопов сканера`() {
        val b = BotsPerfSummary.scannerBlock(
            perfTotals(closed = 2, wins = 1, pnl = 4.5),
            perfTotals(closed = 9, wins = 5, pnl = -1.25), running = true)
        assertEquals("scanner", b.key)
        assertEquals("AlgoTrading", b.title)
        assertTrue(b.running)
        assertEquals(1, b.sources)
        assertEquals(2, b.todayDeals); assertEquals(1, b.todayWins)
        assertEquals(4.5, b.todayPnl, 1e-9)
        assertEquals(9, b.totalDeals); assertEquals(5, b.totalWins)
        assertEquals(-1.25, b.totalPnl, 1e-9)
    }

    @Test
    fun `ihgBlock сутки только от ботов с актуальным ключом суток`() {
        val dayKey = nowMs / 86_400_000L
        val fresh = Ihg2State(
            id = "f", running = true, dayKeyUtc = dayKey,
            dayPnl = 5.5, dayNetPnl = 5.5, dayDeals = 3, dayWins = 2,
            realizedPnl = 20.0,
            cyclesClosedL = 6, cyclesClosedS = 2,
            cyclesWonL = 4, cyclesWonS = 1)
        val stale = Ihg2State(
            id = "s", running = false, dayKeyUtc = dayKey - 1,
            dayPnl = 9.0, dayDeals = 7, dayWins = 5,
            realizedPnl = -2.5,
            cyclesClosedL = 3, cyclesClosedS = 1,
            cyclesWonL = 1)
        val b = BotsPerfSummary.ihgBlock(listOf(fresh, stale), nowMs)
        // сутки — только «свежий» бот: вчерашние накопители не засчитаны
        assertEquals(3, b.todayDeals); assertEquals(2, b.todayWins)
        assertEquals(5.5, b.todayPnl, 1e-9)
        // итого — оба бота без фильтра (циклы сторон)
        assertEquals(12, b.totalDeals); assertEquals(6, b.totalWins)
        assertEquals(17.5, b.totalPnl, 1e-9)
        assertTrue(b.running); assertEquals(2, b.sources)
        assertTrue(b.subtitle.contains("2 бота"))
    }

    @Test
    fun `ihgBlock пустой список даёт нули и нет ботов`() {
        val b = BotsPerfSummary.ihgBlock(emptyList(), nowMs)
        assertEquals(0, b.todayDeals); assertEquals(0, b.totalDeals)
        assertEquals(0.0, b.todayPnl, 1e-9); assertEquals(0.0, b.totalPnl, 1e-9)
        assertFalse(b.running); assertEquals(0, b.sources)
        assertTrue(b.subtitle.contains("нет ботов"))
    }

    @Test
    fun `actaBlock сутки как realizedNet минус dayStartNet свежих ботов`() {
        val stamp = nowMs / 86_400_000L
        val fresh = ActaState(
            id = "f", status = "RUNNING", dayStamp = stamp, dayStartNet = 100.0,
            realizedNet = 108.25, dayDeals = 4, dayWins = 3,
            deals = 12, wins = 7)
        val stale = ActaState(
            id = "s", status = "STOPPED", dayStamp = stamp - 1, dayStartNet = 50.0,
            realizedNet = 52.0, dayDeals = 9, dayWins = 9,
            deals = 3, wins = 1)
        val b = BotsPerfSummary.actaBlock(listOf(fresh, stale), nowMs)
        // сутки — только «свежий» бот (PnL суток = realizedNet − dayStartNet)
        assertEquals(4, b.todayDeals); assertEquals(3, b.todayWins)
        assertEquals(8.25, b.todayPnl, 1e-9)
        // итого — оба
        assertEquals(15, b.totalDeals); assertEquals(8, b.totalWins)
        assertEquals(160.25, b.totalPnl, 1e-9)
        assertTrue(b.running); assertEquals(2, b.sources)
    }

    @Test
    fun `actaBlock пустой список даёт нули и нет ботов`() {
        val b = BotsPerfSummary.actaBlock(emptyList(), nowMs)
        assertEquals(0, b.todayDeals); assertEquals(0, b.totalDeals)
        assertEquals(0.0, b.todayPnl, 1e-9); assertEquals(0.0, b.totalPnl, 1e-9)
        assertFalse(b.running)
        assertTrue(b.subtitle.contains("нет ботов"))
    }

    // ---------- «Всего» ----------

    @Test
    fun `totalOf пустой список даёт нули`() {
        val t = BotsPerfSummary.totalOf(emptyList())
        assertEquals(0, t.blocks)
        assertEquals(0, t.todayDeals); assertEquals(0, t.totalDeals)
        assertEquals(0.0, t.todayPnl, 1e-9); assertEquals(0.0, t.totalPnl, 1e-9)
        assertEquals(0.0, t.todayWinRate, 1e-9); assertEquals(0.0, t.totalWinRate, 1e-9)
    }

    @Test
    fun `totalOf суммирует блоки по обоим скопам`() {
        val dayKey = nowMs / 86_400_000L
        val stamp = nowMs / 86_400_000L
        val scanner = BotsPerfSummary.scannerBlock(
            perfTotals(closed = 2, wins = 1, pnl = 4.5),
            perfTotals(closed = 9, wins = 5, pnl = -1.25), running = true)
        val ihg = BotsPerfSummary.ihgBlock(listOf(Ihg2State(
            id = "f", running = true, dayKeyUtc = dayKey,
            dayPnl = 5.5, dayNetPnl = 5.5, dayDeals = 3, dayWins = 2,
            realizedPnl = 20.0,
            cyclesClosedL = 6, cyclesClosedS = 2,
            cyclesWonL = 4, cyclesWonS = 1)), nowMs)
        val acta = BotsPerfSummary.actaBlock(listOf(ActaState(
            id = "f", status = "RUNNING", dayStamp = stamp, dayStartNet = 100.0,
            realizedNet = 108.25, dayDeals = 4, dayWins = 3,
            deals = 12, wins = 7)), nowMs)
        val t = BotsPerfSummary.totalOf(listOf(scanner, ihg, acta))
        assertEquals(3, t.blocks)
        assertEquals(9, t.todayDeals); assertEquals(6, t.todayWins)
        assertEquals(4.5 + 5.5 + 8.25, t.todayPnl, 1e-9)
        assertEquals(29, t.totalDeals); assertEquals(17, t.totalWins)
        assertEquals(-1.25 + 20.0 + 108.25, t.totalPnl, 1e-9)
    }

    @Test
    fun `totalOf win-rate честный от сумм а не среднее процентов`() {
        // Блок 1: 1/2 = 50%, блок 2: 3/4 = 75%; среднее было бы 62.5%,
        // честный итог: 4/6 = 66.67%.
        val b1 = BotsPerfSummary.scannerBlock(
            perfTotals(closed = 2, wins = 1, pnl = 0.0),
            perfTotals(closed = 2, wins = 1, pnl = 0.0), running = false)
        val b2 = BotsPerfSummary.scannerBlock(
            perfTotals(closed = 4, wins = 3, pnl = 0.0),
            perfTotals(closed = 4, wins = 3, pnl = 0.0), running = false)
        val t = BotsPerfSummary.totalOf(listOf(b1, b2))
        assertEquals(400.0 / 6.0, t.todayWinRate, 1e-9)
        assertEquals(400.0 / 6.0, t.totalWinRate, 1e-9)
    }

    // ---------- форматирование ----------

    @Test
    fun `fmtPnl плюс со знаком и двумя знаками`() {
        assertEquals("+12.34", BotsPerfSummary.fmtPnl(12.342))
    }

    @Test
    fun `fmtPnl минус типографский`() {
        assertEquals("−0.45", BotsPerfSummary.fmtPnl(-0.451))
    }

    @Test
    fun `fmtPnl dead-zone у нуля без минуса`() {
        assertEquals("+0.00", BotsPerfSummary.fmtPnl(0.004))
        assertEquals("+0.00", BotsPerfSummary.fmtPnl(-0.004))
        assertEquals("+0.00", BotsPerfSummary.fmtPnl(0.0))
    }

    @Test
    fun `fmtWr без сделок прочерк с сделками один знак`() {
        assertEquals("—", BotsPerfSummary.fmtWr(0, 0))
        assertEquals("33.3%", BotsPerfSummary.fmtWr(1, 3))
        assertEquals("100.0%", BotsPerfSummary.fmtWr(5, 5))
    }

    @Test
    fun `plural русские формы сделка сделки сделок`() {
        assertEquals("сделка", BotsPerfSummary.plural(1, "сделка", "сделки", "сделок"))
        assertEquals("сделки", BotsPerfSummary.plural(2, "сделка", "сделки", "сделок"))
        assertEquals("сделки", BotsPerfSummary.plural(4, "сделка", "сделки", "сделок"))
        assertEquals("сделок", BotsPerfSummary.plural(5, "сделка", "сделки", "сделок"))
        assertEquals("сделок", BotsPerfSummary.plural(11, "сделка", "сделки", "сделок"))
        assertEquals("сделка", BotsPerfSummary.plural(21, "сделка", "сделки", "сделок"))
        assertEquals("сделок", BotsPerfSummary.plural(111, "сделка", "сделки", "сделок"))
    }

    @Test
    fun `dealsText ноль единственное и множественное`() {
        assertEquals("нет сделок", BotsPerfSummary.dealsText(0))
        assertEquals("1 сделка", BotsPerfSummary.dealsText(1))
        assertEquals("3 сделки", BotsPerfSummary.dealsText(3))
        assertEquals("7 сделок", BotsPerfSummary.dealsText(7))
    }

    @Test
    fun `botsText русские формы бот бота ботов`() {
        assertEquals("1 бот", BotsPerfSummary.botsText(1))
        assertEquals("2 бота", BotsPerfSummary.botsText(2))
        assertEquals("4 бота", BotsPerfSummary.botsText(4))
        assertEquals("5 ботов", BotsPerfSummary.botsText(5))
        assertEquals("12 ботов", BotsPerfSummary.botsText(12))
        assertEquals("21 бот", BotsPerfSummary.botsText(21))
    }

    @Test
    fun `fmtPnl не зависит от дефолтной локали`() {
        val prev = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale("ru", "RU"))
            assertEquals("+1.50", BotsPerfSummary.fmtPnl(1.5))
            assertEquals("50.0%", BotsPerfSummary.fmtWr(1, 2))
        } finally {
            java.util.Locale.setDefault(prev)
        }
    }
}
