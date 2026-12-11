package com.cryptobot.app

import com.cryptobot.app.scout.EntryPlan
import com.cryptobot.app.scout.EntryType
import com.cryptobot.app.scout.ScoutAlerts
import com.cryptobot.app.scout.ScoutReport
import com.cryptobot.app.scout.ScoutVerdict
import com.cryptobot.app.scout.SizingPlan
import com.cryptobot.app.scout.TargetProb
import com.cryptobot.app.scout.WatchState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R96: независимая оценка монет — решения об алерте точки входа [ScoutAlerts]:
 *  - алерт только при вердикте ENTER_NOW + выбранной стороне + рейтинге
 *    выше порога + валидном сайзинге от портфеля;
 *  - рекомендации алерта: вход/стоп/тейки, размер/маржа/плечо, досягаемость
 *    (условная выборка «похожий режим» при n ≥ 30, иначе базовая) и
 *    оценочное время отработки;
 *  - дедуп: та же точка — не чаще кулдауна; смена стороны или уход
 *    вердикта из ENTER_NOW и возврат — алерт немедленно;
 *  - персистентность алертов и статусов (JSON round-trip).
 */
class ScoutAlertsR96Test {

    private fun plan(isLong: Boolean = true) = EntryPlan(
        isLong = isLong, entryType = EntryType.MARKET, entryPrice = 100.0,
        stopLoss = if (isLong) 98.0 else 102.0,
        tp1 = if (isLong) 102.0 else 98.0,
        tp2 = if (isLong) 104.0 else 96.0,
        tp3 = if (isLong) 106.0 else 94.0,
        rrNet1 = 0.8, rrNet2 = 1.7, rrNet3 = 2.5, notes = emptyList())

    private fun sizing(valid: Boolean = true, qty: Double = 3.75,
                       problems: List<String> = emptyList(), lev: Int = 5) = SizingPlan(
        riskPctEff = 0.0075, halvedByExposure = false, riskUsdt = 7.5,
        notional = 375.0, qty = qty, leverageRec = lev,
        leverageRows = emptyList(), valid = valid, problems = problems,
        heatBeforePct = 1.0, heatAfterPct = 1.75, marginAfterPct = 12.0,
        liqDistAtrRec = 19.5)

    private fun target(label: String, prob: Double, n: Int, hours: Double,
                       condProb: Double = 0.0, condN: Int = 0, condHours: Double = 0.0) =
        TargetProb(label, 0.0, 1.0, prob, n, hours, condProb, condN, condHours, false)

    private fun report(
        verdict: ScoutVerdict = ScoutVerdict.ENTER_NOW,
        direction: Int = 1,
        rating: Int = 78,
        withPlan: Boolean = true,
        sz: SizingPlan? = sizing(),
        targets: List<TargetProb> = listOf(
            target("TP1", 0.63, 120, 7.0, condProb = 0.71, condN = 45, condHours = 5.0),
            target("TP2", 0.40, 120, 18.0),
            target("TP3", 0.22, 120, 31.0),
            target("Стоп", 0.30, 120, 9.0)),
        existing: Boolean = false,
    ) = ScoutReport(
        symbol = "BTCUSDT", price = 100.0, atMs = 1_000L, testnet = false,
        rating = rating, direction = direction, quality = 71,
        factors = emptyList(), regimeRu = "Тренд ↑",
        verdict = verdict, verdictDetail = "", cancelCondition = "",
        plan = if (withPlan) plan(direction >= 0) else null,
        levels = emptyList(), atr1hAbs = 1.0, atr1hPct = 1.0,
        sizing = sz, targets = targets, scenarios = emptyList(),
        notes = emptyList(), existingPosition = existing, dataWindowHours = 1000)

    // ---------------- решение об алерте ----------------

    @Test
    fun `алерт - входить сейчас с валидным сайзингом дает полный набор рекомендаций`() {
        val now = 10_000_000L
        val a = ScoutAlerts.decide(report(), null, 60, now)
        assertNotNull(a); a!!
        assertEquals("BTCUSDT", a.symbol)
        assertEquals(1, a.direction)
        assertEquals(78, a.rating)
        assertEquals("рыночный", a.entryTypeRu)
        assertEquals(100.0, a.entryPrice, 1e-9)
        assertEquals(98.0, a.stopLoss, 1e-9)
        assertEquals(0.02, a.stopPct, 1e-9)
        assertEquals(102.0, a.tp1, 1e-9); assertEquals(104.0, a.tp2, 1e-9)
        assertEquals(106.0, a.tp3, 1e-9)
        // размер от портфеля
        assertEquals(375.0, a.notional, 1e-9)
        assertEquals(3.75, a.qty, 1e-9)
        assertEquals(5, a.leverage)
        assertEquals(75.0, a.margin, 1e-9)          // 375 / 5
        assertEquals(7.5, a.riskUsdt, 1e-9)
        assertEquals(19.5, a.liqDistAtr, 1e-9)
        // досягаемость: условная выборка предпочтена (n=45 ≥ 30)
        assertEquals(0.71, a.probTp1, 1e-9)
        assertEquals(5.0, a.medianHoursTp1, 1e-9)
        // TP3 — базовая (условной нет)
        assertEquals(0.22, a.probTp3, 1e-9)
        assertEquals(31.0, a.medianHoursTp3, 1e-9)
        assertFalse(a.existingPosition)
        assertEquals("", a.note)
        assertEquals("BTCUSDT_$now", a.id)
    }

    @Test
    fun `нет алерта - вердикты ждать и не входить`() {
        assertNull(ScoutAlerts.decide(report(verdict = ScoutVerdict.WAIT_PULLBACK), null, 60, 1L))
        assertNull(ScoutAlerts.decide(report(verdict = ScoutVerdict.WAIT_BREAKOUT), null, 60, 1L))
        assertNull(ScoutAlerts.decide(report(verdict = ScoutVerdict.NO_ENTRY), null, 60, 1L))
    }

    @Test
    fun `нет алерта - рейтинг ниже порога или сторона не выбрана`() {
        assertNull(ScoutAlerts.decide(report(rating = 59), null, 60, 1L))
        assertNotNull(ScoutAlerts.decide(report(rating = 60), null, 60, 1L))
        assertNull(ScoutAlerts.decide(report(direction = 0), null, 60, 1L))
    }

    @Test
    fun `нет алерта - сайзинг невалиден, отсутствует или нулевой`() {
        assertNull(ScoutAlerts.decide(report(sz = sizing(valid = false)), null, 60, 1L))
        assertNull(ScoutAlerts.decide(report(sz = null), null, 60, 1L))
        assertNull(ScoutAlerts.decide(report(sz = sizing(qty = 0.0)), null, 60, 1L))
        assertNull(ScoutAlerts.decide(report(withPlan = false), null, 60, 1L))
    }

    @Test
    fun `алерт - по монете есть позиция, помечается добавкой с оговоркой`() {
        val a = ScoutAlerts.decide(report(existing = true,
            sz = sizing(problems = listOf("Риск урезан лимитом открытого риска 6.0% эквити"))),
            null, 60, 1L)
        assertNotNull(a); a!!
        assertTrue(a.existingPosition)
        assertEquals("Риск урезан лимитом открытого риска 6.0% эквити", a.note)
    }

    // ---------------- дедуп и кулдаун ----------------

    @Test
    fun `дедуп - та же точка внутри кулдауна не алертит повторно`() {
        val now = 100_000_000L
        val st = WatchState("BTCUSDT", ScoutVerdict.ENTER_NOW.name, 1, 78,
            atMs = now - 60_000L, lastAlertAt = now - 3_600_000L, lastAlertDir = 1) // 1 ч назад
        assertNull(ScoutAlerts.decide(report(), st, 60, now))
    }

    @Test
    fun `дедуп - после кулдауна та же точка алертит снова`() {
        val now = 100_000_000L
        val st = WatchState("BTCUSDT", ScoutVerdict.ENTER_NOW.name, 1, 78,
            atMs = now - 60_000L,
            lastAlertAt = now - ScoutAlerts.ALERT_COOLDOWN_MS - 60_000L, lastAlertDir = 1)
        assertNotNull(ScoutAlerts.decide(report(), st, 60, now))
    }

    @Test
    fun `дедуп - смена стороны алертит немедленно, не дожидаясь кулдауна`() {
        val now = 100_000_000L
        val st = WatchState("BTCUSDT", ScoutVerdict.ENTER_NOW.name, -1, 78,
            atMs = now - 60_000L, lastAlertAt = now - 3_600_000L, lastAlertDir = -1)
        assertNotNull(ScoutAlerts.decide(report(direction = 1), st, 60, now))
    }

    @Test
    fun `дедуп - уход вердикта из входить сейчас и возврат алертит немедленно`() {
        val now = 100_000_000L
        val st = WatchState("BTCUSDT", ScoutVerdict.WAIT_PULLBACK.name, 1, 55,
            atMs = now - 60_000L, lastAlertAt = now - 3_600_000L, lastAlertDir = 1)
        assertNotNull(ScoutAlerts.decide(report(), st, 60, now))
    }

    // ---------------- досягаемость и время ----------------

    @Test
    fun `досягаемость - условная выборка только при достаточном n`() {
        val t = target("TP1", 0.50, 100, 8.0, condProb = 0.80, condN = 5, condHours = 3.0)
        val (p, h) = ScoutAlerts.pickReach(t)
        assertEquals(0.50, p, 1e-9); assertEquals(8.0, h, 1e-9)   // n=5 < 30 → базовая
        val t2 = target("TP1", 0.50, 100, 8.0, condProb = 0.80, condN = 40, condHours = 0.0)
        val (p2, h2) = ScoutAlerts.pickReach(t2)
        assertEquals(0.50, p2, 1e-9); assertEquals(8.0, h2, 1e-9) // медиана 0 → базовая
        assertEquals(0.0 to 0.0, ScoutAlerts.pickReach(null))
    }

    @Test
    fun `время отработки - человекочитаемый формат`() {
        assertEquals("—", ScoutAlerts.fmtHours(0.0))
        assertEquals("≈30 мин", ScoutAlerts.fmtHours(0.5))
        assertEquals("≈1 мин", ScoutAlerts.fmtHours(0.01))
        assertEquals("≈7 ч", ScoutAlerts.fmtHours(7.0))
        assertEquals("≈23 ч", ScoutAlerts.fmtHours(23.4))
        assertEquals("≈1 д", ScoutAlerts.fmtHours(24.0))
        assertEquals("≈1 д 23 ч", ScoutAlerts.fmtHours(47.4))
        assertEquals("≈1 д 7 ч", ScoutAlerts.fmtHours(31.0))
    }

    // ---------------- персистентность ----------------

    @Test
    fun `персистентность - алерты и статусы переживают JSON round-trip`() {
        val a = ScoutAlerts.decide(report(existing = true,
            sz = sizing(problems = listOf("оговорка"))), null, 60, 777L)!!
        val list = ScoutAlerts.alertsFromJson(ScoutAlerts.alertsToJson(listOf(a)))
        assertEquals(1, list.size)
        val b = list[0]
        assertEquals(a.id, b.id); assertEquals(a.symbol, b.symbol)
        assertEquals(a.direction, b.direction); assertEquals(a.rating, b.rating)
        assertEquals(a.entryTypeRu, b.entryTypeRu)
        assertEquals(a.entryPrice, b.entryPrice, 1e-9)
        assertEquals(a.stopLoss, b.stopLoss, 1e-9)
        assertEquals(a.tp3, b.tp3, 1e-9)
        assertEquals(a.leverage, b.leverage)
        assertEquals(a.margin, b.margin, 1e-9)
        assertEquals(a.probTp1, b.probTp1, 1e-9)
        assertEquals(a.medianHoursTp3, b.medianHoursTp3, 1e-9)
        assertTrue(b.existingPosition)
        assertEquals("оговорка", b.note)
        assertEquals(777L, b.atMs)

        val st = WatchState("ETHUSDT", ScoutVerdict.ENTER_NOW.name, -1, 66,
            111L, 222L, -1, error = "")
        val sts = ScoutAlerts.statesFromJson(ScoutAlerts.statesToJson(listOf(st)))
        assertEquals(1, sts.size)
        assertEquals(st, sts[0])
        // пустая/битая строка — пустой список, без падения
        assertTrue(ScoutAlerts.alertsFromJson("").isEmpty())
        assertTrue(ScoutAlerts.statesFromJson("не-json").isEmpty())
    }
}
