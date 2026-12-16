package com.cryptobot.app

import com.cryptobot.app.capsule.B3Logic
import com.cryptobot.app.data.Candle
import com.cryptobot.app.scanner.LevelType
import com.cryptobot.app.scanner.SweepDir
import com.cryptobot.app.scanner.SweepEvent
import com.cryptobot.app.scanner.SweepLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class B3LogicTest {
    private fun level(price: Double, low: Boolean) =
        SweepLevel(if (low) LevelType.PDL else LevelType.PDH, price, low, 0L)

    private fun event(dir: SweepDir = SweepDir.DOWN, vol: Double = 1.5,
                      wick: Double = 0.5, depth: Double = 0.1) = SweepEvent(
        level(100.0, dir == SweepDir.DOWN), dir,
        if (dir == SweepDir.DOWN) 99.9 else 100.1,
        1_000L, 150.0, vol, wick, depth, 2_000L)

    private fun candle(close: Double, low: Double = close, high: Double = close) =
        Candle(0L, close, high, low, close, 1.0)

    @Test fun `позиции и кандидаты вместе закрывают discovery`() {
        assertFalse(B3Logic.discoveryEnabled(4, 1, 5))
        assertFalse(B3Logic.discoveryEnabled(5, 0, 5))
        assertFalse(B3Logic.discoveryEnabled(0, 5, 5))
        assertTrue(B3Logic.discoveryEnabled(4, 0, 5))
        assertTrue(B3Logic.discoveryEnabled(5, 0, 5).not())
    }

    @Test fun `один quality gate отсекает слабый объем в любой ветке`() {
        assertTrue(B3Logic.qualityAccepted(event(), 0.0001))
        assertFalse(B3Logic.qualityAccepted(event(vol = B3Logic.QUALITY_VOL_MIN - 0.01), 0.0001))
        assertFalse(B3Logic.qualityAccepted(event(wick = B3Logic.QUALITY_WICK_MIN - 0.01), 0.0001))
        assertFalse(B3Logic.qualityAccepted(event(depth = 0.01), 0.0001))
        assertFalse(B3Logic.qualityAccepted(event(), 0.001))
    }

    @Test fun `vc419 реалистичный свип проходит а учебный гейт его убивал`() {
        // распределение журнала 17.12: wick ~0.3, vol ~×1.2 — рабочий свип, не мусор
        assertTrue(B3Logic.qualityAccepted(event(vol = 1.25, wick = 0.31), 0.0001))
        // мусорный уход без объёма и фитиля по-прежнему отсекается
        assertFalse(B3Logic.qualityAccepted(event(vol = 0.9, wick = 0.29), 0.0001))
        assertFalse(B3Logic.qualityAccepted(event(vol = 1.3, wick = 0.10), 0.0001))
        assertFalse(B3Logic.qualityAccepted(event(vol = 0.55, wick = 0.50), 0.0001))
    }

    @Test fun `vc419 окно кандидата не уже рабочего ТФ и не длиннее свежести свипа`() {
        assertEquals(B3Logic.CANDIDATE_MIN_TTL_MS, B3Logic.candidateTtlMs(30))
        assertEquals(B3Logic.CANDIDATE_MIN_TTL_MS, B3Logic.candidateTtlMs(15))
        assertEquals(150L * 60_000L, B3Logic.candidateTtlMs(150))
        assertEquals(B3Logic.CANDIDATE_MAX_TTL_MS, B3Logic.candidateTtlMs(480))
    }

    @Test fun `vc419 грубый пред-гейт отсекает свинг вне коридора риска`() {
        // BARD SWING_4H 17.12: экстремум на ~21.9% от уровня → не заводится
        assertFalse(B3Logic.roughStopWithinCorridor(0.0776, 0.0606, 2.5))
        // обычный уход ~0.5–2.4% — заводится
        assertTrue(B3Logic.roughStopWithinCorridor(100.0, 99.5, 2.5))
        assertTrue(B3Logic.roughStopWithinCorridor(100.0, 97.6, 2.5))
        assertFalse(B3Logic.roughStopWithinCorridor(100.0, 0.0, 2.5))
    }

    @Test fun `исторический возврат не дает вход без свежего ретеста`() {
        val waiting = B3Logic.candidateTick(true, 100.0, 101.0,
            true, false, 0L, 99.0, 10_000L)
        assertEquals(B3Logic.EventState.RETURNED, waiting.state)
        assertTrue(waiting.awaitingRetest)
        assertFalse(waiting.retestSeen)
    }

    @Test fun `свежий ретест обновляет экстремум и затем запускает acceptance`() {
        val pierce = B3Logic.candidateTick(true, 100.0, 98.5,
            true, false, 0L, 99.0, 10_000L)
        assertTrue(pierce.retestSeen)
        assertEquals(98.5, pierce.extremum, 1e-9)
        val back = B3Logic.candidateTick(true, 100.0, 100.5,
            pierce.awaitingRetest, pierce.retestSeen, pierce.returnedMs,
            pierce.extremum, 20_000L)
        assertFalse(back.awaitingRetest)
        assertEquals(20_000L, back.returnedMs)
        assertEquals(B3Logic.EventState.RETURNED, back.state)
        val accepted = B3Logic.candidateTick(true, 100.0, 100.5,
            back.awaitingRetest, back.retestSeen, back.returnedMs,
            back.extremum, 80_000L)
        assertEquals(B3Logic.EventState.ACCEPTED, accepted.state)
    }

    @Test fun `повторная потеря уровня отменяет обычный reclaim`() {
        val lost = B3Logic.candidateTick(true, 100.0, 99.9,
            false, false, 1_000L, 99.0, 70_000L)
        assertEquals(B3Logic.EventState.EXIT, lost.state)
        assertFalse(B3Logic.correctSide(false, 100.0, 100.1))
        assertTrue(B3Logic.correctSide(false, 100.0, 99.9))
    }

    @Test fun `acceptance ждет ровно удержание а не только время бара`() {
        val early = B3Logic.candidateTick(false, 100.0, 99.5,
            false, false, 1_000L, 101.0, 60_999L)
        assertEquals(B3Logic.EventState.RETURNED, early.state)
        val late = B3Logic.candidateTick(false, 100.0, 99.5,
            false, false, 1_000L, 101.0, 61_000L)
        assertEquals(B3Logic.EventState.ACCEPTED, late.state)
    }

    @Test fun `funding зависит от стороны остатка и mark price`() {
        assertEquals(-2.0, B3Logic.fundingDelta(true, 10.0, 200.0, 0.001), 1e-9)
        assertEquals(2.0, B3Logic.fundingDelta(false, 10.0, 200.0, 0.001), 1e-9)
        assertEquals(0.5, B3Logic.fundingDelta(true, 5.0, 100.0, -0.001), 1e-9)
    }

    @Test fun `структурные цели берутся у противоположной ликвидности`() {
        val long = B3Logic.structuralTargets(100.0, 1.0, true,
            listOf(level(99.0, true), level(102.0, false), level(101.5, false)))
        assertEquals(101.5, long!!.first, 1e-9)
        assertEquals(102.0, long.second, 1e-9)
        val short = B3Logic.structuralTargets(100.0, 1.0, false,
            listOf(level(101.0, false), level(98.0, true), level(98.5, true)))
        assertEquals(98.5, short!!.first, 1e-9)
        assertEquals(98.0, short.second, 1e-9)
        assertNull(B3Logic.structuralTargets(100.0, 2.0, true, listOf(level(101.0, false))))
    }

    @Test fun `экономика цели считается после комиссий`() {
        assertTrue(B3Logic.netR(100.0, 102.0, 1.0, true, 0.075) > 1.9)
        assertTrue(B3Logic.netR(100.0, 100.05, 1.0, true, 0.075) < 0.0)
    }

    @Test fun `четвертая однонаправленная сделка запрещена`() {
        assertFalse(B3Logic.directionalAllowed(true, listOf(true, true, true, false)))
        assertTrue(B3Logic.directionalAllowed(false, listOf(true, true, true, false)))
    }

    @Test fun `стагнация и инвалидация не зависят от календарного выхода`() {
        assertFalse(B3Logic.stagnationDue(1_000L, 90_000L, 90_999L))
        assertTrue(B3Logic.stagnationDue(1_000L, 90_000L, 91_000L))
        assertTrue(B3Logic.reclaimInvalid(true, 100.0, listOf(candle(99.0), candle(99.5))))
        assertFalse(B3Logic.reclaimInvalid(true, 100.0, listOf(candle(101.0), candle(100.5))))
    }

    @Test fun `структурный трейлинг движется только в прибыль`() {
        val bars = (1..4).map { Candle(it * 300_000L, 100.0, 101.0, 99.0, 100.0, 1.0) }
        assertTrue(B3Logic.trailingStop(true, 98.0, bars) > 98.0)
        assertEquals(100.0, B3Logic.trailingStop(true, 100.0, bars), 1e-9)
        assertTrue(B3Logic.trailingStop(false, 102.0, bars) < 102.0)
    }
}
