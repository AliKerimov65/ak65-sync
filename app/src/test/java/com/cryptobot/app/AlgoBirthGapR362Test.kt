package com.cryptobot.app

import com.cryptobot.app.engine.ScannerOrderEngine
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** R362 «ЗАЗОЗ РОЖДЕНИЯ»: лимит, рыночный при выставлении — план от протухшего
 *  уровня (журнал 07.12: медианный гэп фила 7.84%, −42.14 USDT/час на R300).
 *  Чистый предикат birthGapReject — поведение по сторонам рынка и буферу. */
class AlgoBirthGapR362Test {

    @Test
    fun `long limit below market is marketable and rejected`() {
        // лонг-лимит 100, рынок 90 — покупка по 100 при рынке 90? нет:
        // лонг-лимит 100 при рынке 90 — лимит ВЫШЕ рынка = агрессивнее
        // рынка → мгновенный фил по ~90, зазор 10% от лимита
        val r = ScannerOrderEngine.birthGapReject(isLong = true, price = 90.0, limit = 100.0)
        assertNotNull(r)
        assertTrue(r!!.contains("R362"))
        assertTrue(r.contains("10,00%") || r.contains("10.00%"))
    }

    @Test
    fun `long limit above market rests and passes`() {
        // ретест-лонг: покупка по 90 при рынке 100 — лимит ниже рынка,
        // ждём отката — честный отдыхающий лимит
        assertNull(ScannerOrderEngine.birthGapReject(isLong = true, price = 100.0, limit = 90.0))
    }

    @Test
    fun `short limit above market is marketable and rejected`() {
        // шорт-лимит 43138 при рынке 46644 (BTC из журнала 07.12) — продажа
        // по 43138 при рынке 46644 = мгновенный фил по рынку, гэп 8.13%
        val r = ScannerOrderEngine.birthGapReject(isLong = false, price = 46644.3, limit = 43138.55)
        assertNotNull(r)
        assertTrue(r!!.contains("8,13%") || r.contains("8.13%"))
    }

    @Test
    fun `short limit below market rests and passes`() {
        // ретест-шорт: продажа по 100 при рынке 90 — ждём возврата к сопротивлению
        assertNull(ScannerOrderEngine.birthGapReject(isLong = false, price = 90.0, limit = 100.0))
    }

    @Test
    fun `exact touch within buffer is not rejected`() {
        // цена ровно на лимите ± буфер 0.02% — лимит ещё «ждёт ретеста»
        assertNull(ScannerOrderEngine.birthGapReject(isLong = true, price = 100.0, limit = 100.0))
        assertNull(ScannerOrderEngine.birthGapReject(isLong = false, price = 100.0, limit = 100.0))
        // чуть внутри буфера — тоже не рыночен
        assertNull(ScannerOrderEngine.birthGapReject(isLong = true, price = 100.001, limit = 100.0))
    }

    @Test
    fun `garbage inputs are not judged`() {
        assertNull(ScannerOrderEngine.birthGapReject(isLong = true, price = 0.0, limit = 100.0))
        assertNull(ScannerOrderEngine.birthGapReject(isLong = true, price = 100.0, limit = 0.0))
        assertNull(ScannerOrderEngine.birthGapReject(isLong = true, price = -1.0, limit = -1.0))
    }
}
