package com.cryptobot.app

import com.cryptobot.app.data.ActaRevival
import com.cryptobot.app.data.Candle
import com.cryptobot.app.engine.ActaBotEngine
import com.cryptobot.app.engine.Ihg3Config
import com.cryptobot.app.engine.Ihg3Grid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * План реанимации АЦТА (аудит 01.12.2026) + Решение 4 аудита (IHG):
 * регрессионные тесты новой доктрины — геометрия с честным R:R, единый
 * fee-пол, старший ТФ, самоаудит исходов, быстрый ЩИТ.
 */
class ActaRevivalPlanTest {

    private fun candle(ts: Long, px: Double, hi: Double = px, lo: Double = px,
                       vol: Double = 1.0) =
        Candle(startTime = ts, open = px, high = hi, low = lo, close = px, volume = vol)

    /** Равномерно растущая/падающая серия 15m-свечей (60+ баров для EMA50). */
    private fun trend15(up: Boolean, n: Int = 60, start: Double = 100.0, step: Double = 0.1): List<Candle> {
        val out = ArrayList<Candle>(n)
        var px = start
        for (i in 0 until n) {
            px += if (up) step else -step
            out.add(candle(i * 900_000L, px, px + step / 2, px - step / 2))
        }
        return out
    }

    // ── Этап 1: импульс старшего ТФ ──

    @Test
    fun `seniorImpulse - растущий 15m дает плюс один`() {
        assertEquals(1, ActaRevival.seniorImpulse(trend15(up = true)))
    }

    @Test
    fun `seniorImpulse - падающий 15m дает минус один`() {
        assertEquals(-1, ActaRevival.seniorImpulse(trend15(up = false)))
    }

    @Test
    fun `seniorImpulse - недостаточно данных дает ноль (fail-closed)`() {
        assertEquals(0, ActaRevival.seniorImpulse(trend15(up = true, n = 30)))
        assertEquals(0, ActaRevival.seniorImpulse(emptyList()))
    }

    @Test
    fun `seniorImpulse - цена против EMA20 дает ноль (нет согласия)`() {
        // рост в прошлом, но последний бар провалился ниже EMA20
        val base = trend15(up = true, n = 60).toMutableList()
        val last = base.last()
        base[base.size - 1] = candle(last.startTime, last.close - 5.0,
            last.close - 4.5, last.close - 5.5)
        assertEquals("EMA↑, но цена глубоко под EMA20 — согласия нет",
            0, ActaRevival.seniorImpulse(base))
    }

    // ── Этап 2: геометрия и единый fee-пол ──

    @Test
    fun `геометрия реанимации дает исполнимый RR не ниже 1 и 2 десятых`() {
        val rr = ActaRevival.TP1_ATR / ActaRevival.STOP_ATR
        assertTrue("TP1/стоп = $rr < 1.2 — круг не окупает винрейт 45%", rr >= 1.2)
        // движок и сканер берут значения из единого источника
        assertEquals(ActaRevival.STOP_ATR, ActaBotEngine.STOP_ATR, 1e-12)
        assertEquals(ActaRevival.TP1_ATR, ActaBotEngine.TP1_ATR, 1e-12)
    }

    @Test
    fun `fee-пол — четыре круговых комиссии VIP0`() {
        assertEquals("4×(maker+taker)×100", 0.30,
            ActaRevival.feeFloorPct(0.0002, 0.00055), 1e-9)
        assertTrue("TP1 при ATR 0.2% (0.32%) проходит пол",
            ActaRevival.TP1_ATR * 0.2 >= ActaRevival.feeFloorPct(0.0002, 0.00055))
        assertTrue("TP1 при ATR 0.1% (0.16%) отсекается полом",
            ActaRevival.TP1_ATR * 0.1 < ActaRevival.feeFloorPct(0.0002, 0.00055))
    }

    @Test
    fun `IHG-3 фиксированный шаг не ниже экономического минимума 0 и 3 процента`() {
        val cfg = Ihg3Config("t", "BTCUSDT").normalized()
        assertTrue(cfg.gridStepPct >= Ihg3Grid.MIN_STEP_PCT)
        assertEquals(99.5, Ihg3Grid.level(100.0, cfg.gridStepPct, -1, 0.01), 1e-9)
        assertEquals(100.5, Ihg3Grid.level(100.0, cfg.gridStepPct, 1, 0.01), 1e-9)
    }

    @Test
    fun `AB трейлинга - ветки заданы и различимы`() {
        assertEquals(1.48, ActaRevival.TRAIL_A, 1e-12)
        assertEquals(2.20, ActaRevival.TRAIL_B, 1e-12)
        assertTrue(ActaRevival.TRAIL_B > ActaRevival.TRAIL_A)
    }

    // ── Этап 3: быстрый ЩИТ ──

    @Test
    fun `щит реанимации - окно 15 и встреча при винрейте 40 процентов`() {
        assertEquals(15, ActaRevival.SHIELD_WINDOW)
        assertEquals(0.40, ActaRevival.SHIELD_ON_WR, 1e-12)
        assertTrue(ActaRevival.SHIELD_OFF_WR > ActaRevival.SHIELD_ON_WR)
    }

    // ── Этап 0: самоаудит исходов сигнала ──

    @Test
    fun `самоаудит - отчет только после квартала оцененных исходов`() {
        val audit = ActaRevival.SignalAudit()
        val t0 = 1_700_000_000_000L
        // 12 образцов на барах 0..11, цена 100, ATR-планка 0.05% (бары растут на 0.01%/бар)
        for (i in 0 until 12)
            audit.onBar(t0 + i * 300_000L, 0.5, 100.0 + i * 0.01, 0.05)
        // малый горизонт: вызреют только бары 0..3 (4 < 10) — отчёта нет
        val short = (0..15).map { candle(t0 + it * 300_000L, 100.0 + it * 0.01) }
        assertNull("4 оценённых исхода < квартала 10 — молчим", audit.evaluate(short))
        // длинный горизонт: вызреют бары 0..10 (11 ≥ 10) — отчёт обязан быть
        val long = (0..22).map { candle(t0 + it * 300_000L, 100.0 + it * 0.01) }
        val rep = audit.evaluate(long)
        assertNotNull("11 оценённых исходов — отчёт в журнал", rep)
        assertTrue("бакет |score| 0.45–0.60 присутствует", rep!!.contains("0.45–0.60"))
        assertTrue("проход 1×ATR засчитан на растущем ряде",
            rep.contains("проход 1×ATR 100%"))
    }

    @Test
    fun `самоаудит - низкий рейтинг не пишется в бакет высокого`() {
        val audit = ActaRevival.SignalAudit()
        val t0 = 1_700_000_000_000L
        // 13 образцов: 6 низкого рейтинга (0.30) + 7 высокого (0.80)
        for (i in 0 until 13)
            audit.onBar(t0 + i * 300_000L, if (i < 6) 0.30 else 0.80, 100.0, 0.2)
        // бар 23: вызреют бары 0..11 → 6 низких + 6 высоких оценено (12 ≥ 10 — отчёт)
        val bars = (0..23).map { candle(t0 + it * 300_000L, 100.0) }
        val rep = audit.evaluate(bars) ?: throw AssertionError("ожидался отчёт")
        assertTrue(rep.contains("|score| 0.25–0.45: n=6"))
        assertTrue(rep.contains("|score| 0.75+: n=6"))
    }

    @Test
    fun `самоаудит - пассивная зона рейтинга не регистрируется`() {
        val audit = ActaRevival.SignalAudit()
        val t0 = 1_700_000_000_000L
        audit.onBar(t0, 0.10, 100.0, 0.2)          // ниже SCORE_AUDIT_MIN
        audit.onBar(t0 + 300_000L, -0.24, 100.0, 0.2)
        val bars = (0..22).map { candle(t0 + it * 300_000L, 100.0) }
        assertNull("образцов нет — отчёта нет", audit.evaluate(bars))
    }
}
