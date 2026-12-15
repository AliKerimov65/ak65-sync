package com.cryptobot.app

import com.cryptobot.app.capsule.B1Capsule
import com.cryptobot.app.data.Candle
import com.cryptobot.app.data.Ticker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Б1-4 «ЗЕРКАЛЬНЫЙ СНАЙПЕР»: барьер симметрии ядра.
 * Лонг-свип EQL с возвратом → ЛОНГ-план; шорт-свип EQH с возвратом → ШОРТ-план
 * (зеркальные SL/пул/RR); ядро на чужой серии — null; без свипа — null.
 * Геометрия серий: пул ≥ 3R от входа, глубина свипа ≥ 0.3×ATR (устав СНАЙПЕР).
 */
class B1MirrorTest {

    private fun ticker(price: Double) = Ticker(
        symbol = "TESTUSDT", lastPrice = price, price24hPcnt = -0.05,
        volume24h = 1e7, turnover24h = 1e8, highPrice24h = price * 1.2,
        lowPrice24h = price * 0.8, fundingRate = 0.0001,
        nextFundingTime = 0L, bid1Price = price * 0.9999, ask1Price = price * 1.0001)

    /**
     * Серия 219 баров: кластер равных хаёв [highLevel] (касания каждые 40 баров),
     * кластер равных лоёв [lowLevel], нейтральное поле 99.4–100.6.
     * sweepUp — прокол хаёв последним закрытым баром, sweepDown — прокол лоёв.
     */
    private fun series(sweepUp: Boolean, sweepDown: Boolean,
                       highLevel: Double, lowLevel: Double): List<Candle> {
        val out = ArrayList<Candle>()
        var t = 1_700_000_000_000L
        fun bar(o: Double, h: Double, l: Double, c: Double, v: Double): Candle {
            val r = Candle(t, o, h, l, c, v); t += 60_000L; return r
        }
        for (i in 0 until 200) {
            out += when (i % 40) {
                10 -> bar(100.0, highLevel, 99.0, 100.4, 1000.0)   // касание хая
                25 -> bar(99.5, 100.8, lowLevel, 99.2, 1000.0)     // касание лоя
                else -> bar(100.0, 100.6, 99.4, 100.1, 1000.0)
            }
        }
        repeat(17) { out += bar(100.0, 100.6, 99.4, 100.1, 1000.0) }
        out += when {
            sweepUp -> bar(100.0, highLevel + 0.9, 99.5, 100.2, 5000.0)
            sweepDown -> bar(100.0, 100.7, lowLevel - 0.8, 99.9, 5000.0)
            else -> bar(100.0, 100.6, 99.4, 100.1, 1000.0)
        }
        out += bar(100.1, 100.2, 100.0, 100.1, 1000.0)             // формирующийся
        return out
    }

    @Test
    fun `лонг-свип EQL дает лонг-план с пулом EQH`() {
        val plan = B1Capsule.kernelDecide(
            ticker(100.05), series(false, true, 110.5, 98.0), 0L, true)
        assertNotNull(plan)
        assertTrue(plan!!.long)
        assertTrue(plan.sl < plan.entry)
        assertTrue(plan.tp2 > plan.entry)
        assertTrue(plan.rrPool >= 3.0)
    }

    @Test
    fun `шорт-свип EQH дает шорт-план с пулом EQL`() {
        val plan = B1Capsule.kernelDecide(
            ticker(99.95), series(true, false, 101.5, 89.5), 0L, false)
        assertNotNull(plan)
        assertEquals(false, plan!!.long)
        assertTrue(plan.sl > plan.entry)
        assertTrue(plan.tp2 < plan.entry)
        assertTrue(plan.rrPool >= 3.0)
    }

    @Test
    fun `ядро на чужой серии null в обе стороны`() {
        assertNull(B1Capsule.kernelDecide(
            ticker(99.95), series(false, true, 110.5, 98.0), 0L, false))
        assertNull(B1Capsule.kernelDecide(
            ticker(100.05), series(true, false, 101.5, 89.5), 0L, true))
    }

    @Test
    fun `без свипа сетапов нет ни в одну сторону`() {
        assertNull(B1Capsule.kernelDecide(
            ticker(100.05), series(false, false, 110.5, 98.0), 0L, true))
        assertNull(B1Capsule.kernelDecide(
            ticker(99.95), series(false, false, 101.5, 89.5), 0L, false))
    }
}
