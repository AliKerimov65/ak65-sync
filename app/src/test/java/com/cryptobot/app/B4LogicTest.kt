package com.cryptobot.app

import com.cryptobot.app.capsule.B4Logic
import com.cryptobot.app.data.Candle
import com.cryptobot.app.scanner.LevelType
import com.cryptobot.app.scanner.SweepLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class B4LogicTest {
    private fun level(price: Double, low: Boolean) =
        SweepLevel(if (low) LevelType.PDL else LevelType.PDH, price, low, 0L)

    private fun candle(close: Double, low: Double = close, high: Double = close, start: Long = 0L) =
        Candle(start, close, high, low, close, 1.0)

    @Test fun `полный резерв останавливает discovery, освобождение возобновляет`() {
        assertFalse(B4Logic.discoveryEnabled(4, 1, 5))
        assertFalse(B4Logic.discoveryEnabled(5, 0, 5))
        assertTrue(B4Logic.discoveryEnabled(4, 0, 5))
    }

    @Test fun `активная монета переживает ротацию вселенной`() {
        assertTrue(B4Logic.keepListener("BTCUSDT", emptySet(), setOf("BTCUSDT")))
        assertTrue(B4Logic.keepListener("ETHUSDT", setOf("ETHUSDT"), emptySet()))
        assertFalse(B4Logic.keepListener("SOLUSDT", setOf("ETHUSDT"), setOf("BTCUSDT")))
    }

    @Test fun `acceptance требует удержания и отменяет потерю уровня`() {
        val t = 1_000_000L
        assertEquals(0, B4Logic.acceptance(true, 100.0, 101.0, t, t + 59_999L))
        assertEquals(1, B4Logic.acceptance(true, 100.0, 101.0, t, t + 60_000L))
        assertEquals(-1, B4Logic.acceptance(true, 100.0, 99.0, t, t + 1_000L))
        assertEquals(1, B4Logic.acceptance(false, 100.0, 99.0, t, t + 60_000L))
    }

    @Test fun `лонг берет ближайшие верхние пулы как цели`() {
        val targets = B4Logic.structuralTargets(100.0, 1.0, true,
            listOf(level(99.0, true), level(102.0, false), level(101.5, false)))
        assertEquals(101.5, targets!!.first, 1e-9)
        assertEquals(102.0, targets.second, 1e-9)
    }

    @Test fun `шорт берет ближайшие нижние пулы а не самый дальний`() {
        val targets = B4Logic.structuralTargets(100.0, 1.0, false,
            listOf(level(101.0, false), level(98.0, true), level(98.5, true)))
        assertEquals(98.5, targets!!.first, 1e-9)
        assertEquals(98.0, targets.second, 1e-9)
    }

    @Test fun `недостижимая структурная цель запрещает вход`() {
        assertNull(B4Logic.structuralTargets(100.0, 2.0, true,
            listOf(level(101.0, false))))
        assertNull(B4Logic.structuralTargets(100.0, 1.0, true,
            listOf(level(99.0, true))))
    }

    @Test fun `портфель не набирает четвертую позицию одной стороны`() {
        assertFalse(B4Logic.directionalAllowed(true, listOf(true, true, true, false)))
        assertTrue(B4Logic.directionalAllowed(false, listOf(true, true, true, false)))
    }

    @Test fun `MFE обновляет прогресс а MAE не сбрасывается`() {
        val first = B4Logic.excursion(100.0, 1.0, true, 101.0,
            0.0, 0.0, 100L, 200L)
        assertEquals(1.0, first.mfeR, 1e-9)
        assertEquals(200L, first.lastProgressMs)
        val second = B4Logic.excursion(100.0, 1.0, true, 99.5,
            first.mfeR, first.maeR, first.lastProgressMs, 300L)
        assertEquals(1.0, second.mfeR, 1e-9)
        assertEquals(-0.5, second.maeR, 1e-9)
        assertEquals(200L, second.lastProgressMs)
    }

    @Test fun `стагнация зависит от прогресса а не от времени входа`() {
        assertFalse(B4Logic.stagnationDue(1_000L, 90_000L, 90_999L))
        assertTrue(B4Logic.stagnationDue(1_000L, 90_000L, 91_000L))
    }

    @Test fun `трейлинг движется только в сторону прибыли`() {
        val bars = (1..4).map { candle(100.0, low = 99.0, high = 101.0, start = it * 300_000L) }
        assertTrue(B4Logic.trailingStop(true, 98.0, bars) > 98.0)
        assertEquals(100.0, B4Logic.trailingStop(true, 100.0, bars), 1e-9)
        assertTrue(B4Logic.trailingStop(false, 102.0, bars) < 102.0)
        assertEquals(100.0, B4Logic.trailingStop(false, 100.0, bars), 1e-9)
    }

    @Test fun `два закрытых бара за пулом инвалидируют реклейм`() {
        val bars = listOf(candle(99.0), candle(99.5))
        assertTrue(B4Logic.reclaimInvalid(true, 100.0, bars))
        assertFalse(B4Logic.reclaimInvalid(true, 100.0, bars.take(1)))
        assertTrue(B4Logic.reclaimInvalid(false, 98.0, bars))
    }

    @Test fun `vc418 F1 защита прибыли поднимает стоп в БЕ при MFE от 0_5R`() {
        // лонг: MFE 0.6R → стоп поднят до БЕ+издержки
        val raised = B4Logic.beProtectedStop(true, 100.0, 98.0, 0.6, 0.075)
        assertEquals(100.075, raised, 1e-9)
        // MFE ниже порога — без изменений
        assertEquals(98.0, B4Logic.beProtectedStop(true, 100.0, 98.0, 0.4, 0.075), 1e-9)
        // стоп уже выше БЕ — не понижаем
        assertEquals(100.5, B4Logic.beProtectedStop(true, 100.0, 100.5, 0.9, 0.075), 1e-9)
        // шорт-зеркало: стоп опускается до БЕ, выше не поднимаем
        assertEquals(99.925, B4Logic.beProtectedStop(false, 100.0, 102.0, 0.6, 0.075), 1e-9)
        assertEquals(99.5, B4Logic.beProtectedStop(false, 100.0, 99.5, 0.9, 0.075), 1e-9)
    }

    @Test fun `vc418 F3 зонтик эффективная сторона по таблице матрицы`() {
        // совпадение монеты и зонтика — торгуем
        assertEquals(1, B4Logic.umbrellaEffective(1, 1))
        assertEquals(-1, B4Logic.umbrellaEffective(-1, -1))
        // монета без голоса — сторона зонтика
        assertEquals(-1, B4Logic.umbrellaEffective(0, -1))
        assertEquals(-1, B4Logic.umbrellaEffective(null, -1))
        // зонтик в разнобое — сторона монеты (fail-open)
        assertEquals(1, B4Logic.umbrellaEffective(1, null))
        // конфликт монеты с чётким зонтиком — стоять
        assertEquals(0, B4Logic.umbrellaEffective(1, -1))
        // оба без голоса — fail-open (нет запрета)
        assertEquals(null, B4Logic.umbrellaEffective(null, null))
    }

    @Test fun `vc418 F2 дневной лимит минус 1R на символ`() {
        assertFalse(B4Logic.dayLimitExceeded(-4.9, 5.0))
        assertTrue(B4Logic.dayLimitExceeded(-5.0, 5.0))
        assertTrue(B4Logic.dayLimitExceeded(-7.3, 5.0))
        assertFalse(B4Logic.dayLimitExceeded(3.0, 5.0))
    }
}
