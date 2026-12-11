package com.cryptobot.app

import com.cryptobot.app.engine.EffectJournal
import com.cryptobot.app.engine.OrderEffectAnalyzer.Finding
import com.cryptobot.app.engine.OrderEffectAnalyzer.Severity
import com.cryptobot.app.engine.OrderEffectAnalyzer.Summary
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R50: суточный журнал почасовых итогов анализа алгоритма (указание
 * пользователя: «результаты каждого часа сохранять сутки»). TTL-чистка,
 * кап 24 записи, честный суточный агрегат (PF по валовым суммам, а не
 * среднее часовых PF), JSON-совместимость со старым форматом Prefs.
 */
class EffectJournalTest {

    private val hourMs = 3_600_000L
    private val now = 1_700_000_000_000L

    private fun sum(hoursAgo: Double, opened: Int = 1, closed: Int = 1,
                    wins: Int = 0, net: Double = -1.0,
                    gw: Double = 0.0, gl: Double = 1.0,
                    fails: Int = 0, warns: Int = 0,
                    findings: List<Finding> = emptyList()): Summary {
        val we = now - (hoursAgo * hourMs).toLong()
        return Summary(windowStartMs = we - hourMs, windowEndMs = we,
            opened = opened, closed = closed, wins = wins, losses = closed - wins,
            netPnl = net, failCount = fails, warnCount = warns,
            topFindings = findings, verdict = "тест",
            grossWinUsdt = gw, grossLossUsdt = gl)
    }

    // (1) TTL: запись с концом окна ровно 24ч назад отбрасывается (строго >),
    // свежее — остаётся
    @Test
    fun pruneTtlBoundary() {
        val kept = sum(23.9)
        val boundary = sum(24.0)   // windowEndMs == now − TTL → не > порога
        val fresh = sum(0.1)
        val out = EffectJournal.prune(listOf(boundary, kept, fresh), now)
        assertEquals(2, out.size)
        assertTrue(out.contains(kept))
        assertTrue(out.contains(fresh))
    }

    // (2) Кап 24: из 30 записей в пределах TTL остаются 24 НОВЕЙШИЕ
    @Test
    fun pruneCapsAt24Newest() {
        val all = (0 until 30).map { sum(it * 0.5) }   // 0..14.5ч назад
        val out = EffectJournal.prune(all, now)
        assertEquals(24, out.size)
        assertEquals(all.takeLast(24), out)
    }

    // (3) appended: хронология по windowEndMs + чистка; 25-я запись вытесняет
    // старейшую КАПОМ (все 24 в пределах TTL — вытеснение не по времени)
    @Test
    fun appendedSortsAndEvicts() {
        val day = (0 until 24).map { sum(it.toDouble() + 0.5) }   // 0.5..23.5ч назад
        val shuffled = day.reversed()
        val sorted = EffectJournal.prune(shuffled.sortedBy { it.windowEndMs }, now)
        assertEquals(24, sorted.size)
        val withNew = EffectJournal.appended(shuffled, sum(0.0), now)
        assertEquals(24, withNew.size)
        assertEquals(sum(0.0).windowEndMs, withNew.last().windowEndMs)
        // вытеснена именно старейшая (23.5ч) — кап 24, TTL её ещё держал
        assertTrue(withNew.none { it.windowEndMs == day.last().windowEndMs })
    }

    // (4) Пустой журнал / всё протухло → агрегата нет
    @Test
    fun rollupNullWhenEmpty() {
        assertNull(EffectJournal.rollup24(emptyList(), now))
        assertNull(EffectJournal.rollup24(listOf(sum(25.0)), now))
    }

    // (5) Честный PF суток: Σприбыль/Σубыток по часам, а не среднее часовых PF
    @Test
    fun rollupHonestProfitFactor() {
        val h1 = sum(2.0, opened = 2, closed = 1, wins = 1, net = 6.0, gw = 10.0, gl = 4.0)
        val h2 = sum(1.0, opened = 3, closed = 2, wins = 0, net = -1.0, gw = 5.0, gl = 6.0,
            fails = 1, warns = 2)
        val r = EffectJournal.rollup24(listOf(h1, h2), now)!!
        assertEquals(2, r.hours)
        assertEquals(5, r.opened)
        assertEquals(3, r.closed)
        assertEquals(1, r.wins)
        assertEquals(2, r.losses)
        assertEquals(1.5, r.profitFactor!!, 1e-9)          // (10+5)/(4+6)
        assertEquals(33.333, r.winRate, 0.001)
        assertEquals(5.0 / 3.0, r.expectancyUsdt, 1e-9)    // (6−1)/3
        assertEquals(5.0, r.netPnl, 1e-9)
        assertEquals(1, r.failCount)
        assertEquals(2, r.warnCount)
    }

    // (6) Убыточных закрытий не было → PF = +∞ (не 0 и не null)
    @Test
    fun rollupPfInfiniteWithoutLosses() {
        val h = sum(1.0, closed = 2, wins = 2, net = 8.0, gw = 8.0, gl = 0.0)
        val r = EffectJournal.rollup24(listOf(h), now)!!
        assertEquals(Double.POSITIVE_INFINITY, r.profitFactor!!, 0.0)
        assertEquals(100.0, r.winRate, 1e-9)
    }

    // (7) Закрытых за сутки нет → PF = null (знаменателя нет), WR = 0
    @Test
    fun rollupPfNullWithoutClosed() {
        val h = sum(1.0, opened = 2, closed = 0, wins = 0, net = 0.0, gw = 0.0, gl = 0.0)
        val r = EffectJournal.rollup24(listOf(h), now)!!
        assertNull(r.profitFactor)
        assertEquals(0.0, r.winRate, 1e-9)
        assertEquals(0.0, r.expectancyUsdt, 1e-9)
    }

    // (8) JSON round-trip: все поля, включая валовые суммы и findings
    @Test
    fun jsonRoundTrip() {
        val f = Finding(orderId = "42", symbol = "TRUMPUSDT",
            severity = Severity.FAIL, code = "MISSED_TP1", text = "тест", atMs = now)
        val s = Summary(windowStartMs = now - hourMs, windowEndMs = now,
            opened = 3, closed = 2, wins = 1, losses = 1, netPnl = 1.25,
            failCount = 1, warnCount = 1, topFindings = listOf(f), verdict = "вердикт",
            scratches = 1, profitFactor = 2.0, expectancyUsdt = 0.625,
            feesUsdt = 0.5, avgLifetimeMin = 33.0, slClosed = 1, timeClosed = 0,
            trailClosed = 0, tp3Closed = 1, liqClosed = 0, reachedTp1 = 2,
            reachedTp2 = 1, reachedTp3 = 1, avgMfePct = 1.1,
            avgMaePct = -0.7, grossWinUsdt = 3.0, grossLossUsdt = 1.75)
        val d = EffectJournal.fromJson(EffectJournal.toJson(s))
        assertEquals(s.windowStartMs, d.windowStartMs)
        assertEquals(s.windowEndMs, d.windowEndMs)
        assertEquals(s.opened, d.opened)
        assertEquals(s.closed, d.closed)
        assertEquals(s.netPnl, d.netPnl, 1e-9)
        assertEquals(3.0, d.grossWinUsdt, 1e-9)
        assertEquals(1.75, d.grossLossUsdt, 1e-9)
        assertEquals(1, d.topFindings.size)
        assertEquals("MISSED_TP1", d.topFindings[0].code)
        assertEquals(Severity.FAIL, d.topFindings[0].severity)
        assertEquals("вердикт", d.verdict)
    }

    // (9) Старый JSON (до R50, без grossWin/grossLoss) читается с нулями —
    // обратная совместимость с Prefs.effect_summary
    @Test
    fun legacyJsonReadsWithZeroGross() {
        val o = JSONObject()
        o.put("ws", now - hourMs); o.put("we", now)
        o.put("opened", 1); o.put("closed", 1); o.put("wins", 1); o.put("losses", 0)
        o.put("netPnl", 2.5); o.put("failCount", 0); o.put("warnCount", 0)
        o.put("verdict", "старый")
        val d = EffectJournal.fromJson(o)
        assertEquals(0.0, d.grossWinUsdt, 1e-9)
        assertEquals(0.0, d.grossLossUsdt, 1e-9)
        assertEquals(2.5, d.netPnl, 1e-9)
        assertEquals(0, d.scratches)
    }

    // (10) Список: round-trip + чистка при загрузке (устройство спало) +
    // битая строка → пусто
    @Test
    fun listRoundTripPruneAndCorrupt() {
        val list = listOf(sum(30.0), sum(2.0), sum(1.0))
        val raw = EffectJournal.listToString(list)
        val loaded = EffectJournal.listFromString(raw, now)
        assertEquals(2, loaded.size)                      // 30ч-запись отброшена
        assertEquals(emptyList<Summary>(), EffectJournal.listFromString("бито", now))
        assertEquals(emptyList<Summary>(), EffectJournal.listFromString(null, now))
    }
}
