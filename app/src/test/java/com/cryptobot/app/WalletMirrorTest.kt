package com.cryptobot.app

import com.cryptobot.app.engine.WalletMirror
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** R290 «ВИТРИНА»: чистое ядро единого зеркала кошелька — свежесть снимка,
 *  выбор источника и каденс запасного опроса (двойная нагрузка на API
 *  исключена по построению: свой опрос только при мёртвом первичном). */
class WalletMirrorTest {

    private fun snap(eq: Double = 1000.0, ts: Long = 100_000L, src: String = "тест") =
        WalletMirror.Snap(eq, 400.0, 600.0, 3, ts, src)

    @Test
    fun `marginUsedPct считает долю и не делит на ноль`() {
        assertEquals(60.0, snap().marginUsedPct, 1e-9)
        assertEquals(0.0,
            WalletMirror.Snap(0.0, 0.0, 500.0, 0, 1L, "x").marginUsedPct, 1e-9)
    }

    @Test
    fun `isFresh границы окна свежести`() {
        val now = 100_000L + WalletMirror.FRESH_MS
        assertTrue(snap().isFresh(now))                 // ровно граница — жив
        assertFalse(snap().isFresh(now + 1))            // за границей — протух
        assertFalse(snap(ts = 0L).isFresh(1_000L))      // без метки — неживой
        assertFalse(snap().isFresh(99_999L))            // метка из будущего — неживой
    }

    @Test
    fun `chooseFresh принимает только живой первичный снимок`() {
        val now = 200_000L
        assertNotNull(WalletMirror.chooseFresh(snap(ts = now - 60_000L), now))
        assertNull(WalletMirror.chooseFresh(
            snap(ts = now - WalletMirror.FRESH_MS - 1), now))
        assertNull(WalletMirror.chooseFresh(null, now))
    }

    @Test
    fun `needSelfPoll каденс и отсутствие первичного`() {
        val now = 1_000_000L
        // первичный протух и каденс выдержан — опрашиваем сами
        assertTrue(WalletMirror.needSelfPoll(snap(ts = 1L), 0L, now))
        // каденс не выдержан — ждём
        assertFalse(WalletMirror.needSelfPoll(snap(ts = 1L), now - 30_000L, now))
        // первичный жив — свой опрос не нужен никогда
        assertFalse(WalletMirror.needSelfPoll(snap(ts = now - 10_000L), 0L, now))
    }
}
