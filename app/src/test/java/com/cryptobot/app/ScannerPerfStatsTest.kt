package com.cryptobot.app

import com.cryptobot.app.data.ScannerOrder
import com.cryptobot.app.data.ScannerOrderMode
import com.cryptobot.app.data.ScannerOrderSide
import com.cryptobot.app.data.ScannerOrderSource
import com.cryptobot.app.data.ScannerOrderStatus
import com.cryptobot.app.engine.ScannerPerfStats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R46: чистая JVM-проверка ScannerPerfStats — два скопа «Сегодня (UTC)» и
 * «Всего с момента работы бота», накопитель CumPerf (fold/JSON), серия
 * убытков через границу окна, ставки ступеней TP, разбиение PAPER/REAL.
 */
class ScannerPerfStatsTest {

    private val dayMs = 86_400_000L
    // Полдень UTC фиксированного дня — «сейчас» для всех расчётов
    private val now = (1_700_000_000_000L / dayMs) * dayMs + 12 * 3_600_000L
    private val yesterday = now - dayMs

    private fun ord(id: String, symbol: String = "AAAUSDT",
                    status: ScannerOrderStatus = ScannerOrderStatus.CLOSED_TP,
                    net: Double = 1.0,
                    mode: ScannerOrderMode = ScannerOrderMode.PAPER,
                    createdAt: Long = now - 3_600_000L,
                    closedAt: Long = now - 1_800_000L,
                    tp1Price: Double? = 100.54,
                    tpStage: Int = 0,
                    trailArmed: Boolean = false,
                    margin: Double = 10.0) = ScannerOrder(
        id = id, symbol = symbol, side = ScannerOrderSide.LONG,
        source = ScannerOrderSource.AUTO, mode = mode,
        leverage = 10, marginUsdt = margin, qty = 1.0,
        entryPrice = 100.0, stopLoss = 99.55, takeProfit = 101.08,
        status = status, createdAt = createdAt, closedAt = closedAt,
        netPnl = net, tp1Price = tp1Price, tpStage = tpStage,
        trailArmed = trailArmed)

    // (1) Пустое состояние: ничего нет — нули, PF = null, sinceMs = 0
    @Test
    fun emptyState() {
        val p = ScannerPerfStats.compute(emptyList(), ScannerPerfStats.CumPerf(), now)
        assertEquals(0, p.today.closed)
        assertEquals(0, p.today.opened)
        assertNull(p.today.profitFactor)
        assertEquals(0, p.total.closed)
        assertEquals(0, p.total.opened)
        assertNull(p.total.profitFactor)
        assertEquals(0L, p.sinceMs)
        assertEquals(0, p.activeCount)
        assertEquals(0.0, p.activeMargin, 1e-9)
    }

    // (2) Скоп «Сегодня» отделён от «Всего»: закрытия по closedAt (UTC),
    // открытия по createdAt; вчерашние в «Сегодня» не попадают
    @Test
    fun todayScopeSeparatesUtcDays() {
        val a = ord("a", net = 2.0, createdAt = now - 3_600_000L,
            closedAt = now - 1_800_000L)                                  // сегодня
        val b = ord("b", net = -1.0, status = ScannerOrderStatus.CLOSED_SL,
            createdAt = yesterday - 3_600_000L, closedAt = yesterday)     // вчера
        val p = ScannerPerfStats.compute(listOf(a, b),
            ScannerPerfStats.CumPerf(), now)
        assertEquals(1, p.today.closed)
        assertEquals(2.0, p.today.pnl, 1e-9)
        assertEquals(1, p.today.opened)
        assertEquals(100.0, p.today.winRate, 1e-9)
        assertEquals(2, p.total.closed)
        assertEquals(1.0, p.total.pnl, 1e-9)
        assertEquals(2, p.total.opened)
    }

    // (3) «Всего» = накопитель вытесненных + живое окно; opened = вытесненные + окно
    @Test
    fun totalIsCumPlusLiveWindow() {
        var cum = ScannerPerfStats.CumPerf(sinceMs = now - 10 * dayMs, opened = 40)
        cum = cum.fold(ord("x1", net = 3.0, closedAt = now - 5 * dayMs))
        cum = cum.fold(ord("x2", net = 2.0, closedAt = now - 4 * dayMs))
        cum = cum.fold(ord("x3", net = -2.0, status = ScannerOrderStatus.CLOSED_SL,
            closedAt = now - 3 * dayMs))
        val live1 = ord("l1", net = 1.0)
        val live2 = ord("l2", net = -0.5, status = ScannerOrderStatus.CLOSED_MANUAL)
        val p = ScannerPerfStats.compute(listOf(live1, live2), cum, now)
        assertEquals(5, p.total.closed)
        assertEquals(3.5, p.total.pnl, 1e-9)
        assertEquals(42, p.total.opened)          // 40 вытесненных + 2 живых
        assertEquals(now - 10 * dayMs, p.sinceMs)
    }

    // (4) Лучшая/худшая сливаются из накопителя и окна (выбирается глобальная)
    @Test
    fun bestWorstMergeCumAndLive() {
        var cum = ScannerPerfStats.CumPerf()
        cum = cum.fold(ord("c1", symbol = "OLDUSDT", net = 5.0,
            closedAt = now - 5 * dayMs))
        cum = cum.fold(ord("c2", symbol = "BADOLDUSDT", net = -4.0,
            status = ScannerOrderStatus.CLOSED_SL, closedAt = now - 4 * dayMs))
        val liveBest = ord("l1", symbol = "NEWUSDT", net = 7.0)
        val liveMid = ord("l2", symbol = "MIDUSDT", net = -2.0,
            status = ScannerOrderStatus.CLOSED_SL)
        val p = ScannerPerfStats.compute(listOf(liveBest, liveMid), cum, now)
        assertEquals("NEWUSDT", p.total.bestSym)     // 7.0 > 5.0 — из окна
        assertEquals(7.0, p.total.bestPnl!!, 1e-9)
        assertEquals("BADOLDUSDT", p.total.worstSym) // −4.0 < −2.0 — из накопителя
        assertEquals(-4.0, p.total.worstPnl!!, 1e-9)
    }

    // (5) Профит-фактор: null без закрытых; +∞ без убыточных; отношение иначе
    @Test
    fun profitFactorVariants() {
        // нет закрытых → null
        assertNull(ScannerPerfStats.compute(
            listOf(ord("w", status = ScannerOrderStatus.WORKING, closedAt = 0)),
            ScannerPerfStats.CumPerf(), now).total.profitFactor)
        // только прибыльные → +∞
        val onlyWins = ScannerPerfStats.compute(
            listOf(ord("a", net = 2.0), ord("b", net = 1.0)),
            ScannerPerfStats.CumPerf(), now).total.profitFactor
        assertEquals(Double.POSITIVE_INFINITY, onlyWins!!, 1e-9)
        // и те, и те → winSum / |lossSum| = 3 / 1.5 = 2
        val mixed = ScannerPerfStats.compute(
            listOf(ord("a", net = 2.0), ord("b", net = 1.0),
                ord("c", net = -1.5, status = ScannerOrderStatus.CLOSED_SL)),
            ScannerPerfStats.CumPerf(), now).total.profitFactor
        assertEquals(2.0, mixed!!, 1e-9)
    }

    // (6) Серия убытков идёт через границу окна: накопитель (3 подряд) +
    // живые 2 убытка → максимум 5; выигрыш в окне серию обрывает
    @Test
    fun lossStreakCrossesWindowBoundary() {
        var cum = ScannerPerfStats.CumPerf()
        repeat(3) { i ->
            cum = cum.fold(ord("c$i", net = -1.0,
                status = ScannerOrderStatus.CLOSED_SL,
                closedAt = now - (10 - i) * dayMs))
        }
        assertEquals(3, cum.curLossStreak)
        assertEquals(3, cum.maxLossStreak)
        // Живое окно: ещё 2 убытка (хронология по closedAt), затем выигрыш
        val l1 = ord("l1", net = -1.0, status = ScannerOrderStatus.CLOSED_SL,
            closedAt = now - 3_600_000L)
        val l2 = ord("l2", net = -1.0, status = ScannerOrderStatus.CLOSED_SL,
            closedAt = now - 1_800_000L)
        val w1 = ord("w1", net = 2.0, closedAt = now - 600_000L)
        val p = ScannerPerfStats.compute(listOf(w1, l2, l1), cum, now)
        assertEquals(5, p.total.maxLossStreak)
        // Если окно начинается с выигрыша — серия не растёт
        val p2 = ScannerPerfStats.compute(listOf(w1.copy(id = "w2")), cum, now)
        assertEquals(3, p2.total.maxLossStreak)
    }

    // (7) Ставки ступеней: знаменатель — только закрытые с лестницей
    // (tp1Price != null); TP3 засчитывается по tpStage >= 3 ИЛИ trailArmed
    @Test
    fun tpRatesOnlyLadderOrders() {
        val full = ord("f", tpStage = 3)                                   // TP1+TP2+TP3
        val onlyTp1 = ord("o", tpStage = 1)                                // только TP1
        val trail = ord("t", tpStage = 2, trailArmed = true)               // TP1+TP2+TP3(трейл)
        val legacy = ord("g", tp1Price = null, tpStage = 0)                // вне знаменателя
        val p = ScannerPerfStats.compute(listOf(full, onlyTp1, trail, legacy),
            ScannerPerfStats.CumPerf(), now)
        assertEquals(3, p.total.tpDenom)
        assertEquals(100.0, p.total.tp1Rate!!, 1e-9)                       // 3/3
        assertEquals(200.0 / 3.0, p.total.tp2Rate!!, 1e-6)                 // 2/3
        assertEquals(200.0 / 3.0, p.total.tp3Rate!!, 1e-6)                 // 2/3
    }

    // (8) Разбиение по режимам PAPER/REAL в скопе «Всего»
    @Test
    fun modeSplitPaperReal() {
        val paper = ord("p", net = 1.5, mode = ScannerOrderMode.PAPER)
        val real = ord("r", net = -0.5, mode = ScannerOrderMode.REAL,
            status = ScannerOrderStatus.CLOSED_SL)
        val p = ScannerPerfStats.compute(listOf(paper, real),
            ScannerPerfStats.CumPerf(), now)
        assertEquals(1, p.total.paperClosed)
        assertEquals(1, p.total.realClosed)
        assertEquals(1.5, p.total.paperPnl, 1e-9)
        assertEquals(-0.5, p.total.realPnl, 1e-9)
    }

    // (9) JSON-раундтрип накопителя: все поля сохраняются; пустой/частичный
    // JSON читается с дефолтами (null-лучшая/худшая)
    @Test
    fun cumPerfJsonRoundtrip() {
        var cum = ScannerPerfStats.CumPerf(sinceMs = now - 30 * dayMs, opened = 77)
        cum = cum.fold(ord("a", symbol = "BTCUSDT", net = 5.0, tpStage = 3))
        cum = cum.fold(ord("b", symbol = "ACEUSDT", net = -2.0,
            status = ScannerOrderStatus.CLOSED_SL, tpStage = 0))
        val parsed = ScannerPerfStats.CumPerf.fromJson(cum.toJson())
        assertEquals(cum, parsed)
        // Пустой JSON → дефолты
        assertEquals(ScannerPerfStats.CumPerf(),
            ScannerPerfStats.CumPerf.fromJson(org.json.JSONObject()))
        // Частичный JSON (старая версия) → нули и null там, где нет полей
        val partial = org.json.JSONObject().put("closed", 3).put("wins", 2)
        val fromPartial = ScannerPerfStats.CumPerf.fromJson(partial)
        assertEquals(3, fromPartial.closed)
        assertEquals(2, fromPartial.wins)
        assertNull(fromPartial.bestPnl)
        assertNull(fromPartial.worstPnl)
    }

    // (10) Свёртка игнорирует незакрытые/ошибочные ордера (они не влияют
    // на счётчики результата, но opened учитывается отдельно в addOrder)
    @Test
    fun foldIgnoresNonClosed() {
        val cum = ScannerPerfStats.CumPerf(opened = 5)
        val working = ord("w", status = ScannerOrderStatus.WORKING, closedAt = 0)
        val error = ord("e", status = ScannerOrderStatus.ERROR, closedAt = 0)
        assertTrue(cum === cum.fold(working))
        assertTrue(cum === cum.fold(error))
        assertEquals(5, cum.fold(working).opened)
        assertEquals(0, cum.fold(error).closed)
    }

    // (11) «В работе»: активные (SENT/WORKING) с суммарной маржой; открытые
    // входят в opened скопа «Всего»
    @Test
    fun activeCountAndMargin() {
        val w = ord("w", status = ScannerOrderStatus.WORKING, closedAt = 0,
            margin = 10.0)
        val s = ord("s", status = ScannerOrderStatus.SENT, closedAt = 0,
            margin = 5.0)
        val c = ord("c", margin = 20.0)
        val p = ScannerPerfStats.compute(listOf(w, s, c),
            ScannerPerfStats.CumPerf(), now)
        assertEquals(2, p.activeCount)
        assertEquals(15.0, p.activeMargin, 1e-9)
        assertEquals(3, p.total.opened)
        assertEquals(1, p.total.closed)
    }
}
