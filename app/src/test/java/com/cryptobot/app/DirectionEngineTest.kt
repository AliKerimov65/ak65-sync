package com.cryptobot.app

import com.cryptobot.app.engine.DirectionEngine
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * vc412: truth table гейта R413 «ДИВИЗОР НАПРАВЛЕНИЯ».
 *
 * Регрессионный барьер против исторического дефекта: формула
 * `(dir > 0) == longSide` разрешала ШОРТ при dir=0 («разнобой 1H/4H») —
 * измеренное отсутствие эджа (замер R412) пропускалось гейтом.
 * Разнобой = жёсткий стоп ОБЕИМ сторонам; null = fail-open (нет данных).
 */
class DirectionEngineTest {

    @Test fun `нет данных fail-open обеим сторонам`() {
        assertTrue(DirectionEngine.allow(null, longSide = true))
        assertTrue(DirectionEngine.allow(null, longSide = false))
    }

    @Test fun `согласие лонг разрешает только лонг`() {
        assertTrue(DirectionEngine.allow(1, longSide = true))
        assertFalse(DirectionEngine.allow(1, longSide = false))
    }

    @Test fun `согласие шорт разрешает только шорт`() {
        assertTrue(DirectionEngine.allow(-1, longSide = false))
        assertFalse(DirectionEngine.allow(-1, longSide = true))
    }

    @Test fun `разнобой запрещает обе стороны`() {
        assertFalse(DirectionEngine.allow(0, longSide = true))
        assertFalse(DirectionEngine.allow(0, longSide = false))
    }
}
