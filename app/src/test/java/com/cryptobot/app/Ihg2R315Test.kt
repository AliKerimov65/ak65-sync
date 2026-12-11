package com.cryptobot.app

import com.cryptobot.app.data.Candle
import com.cryptobot.app.engine.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/**
 * Регрессия R315 (7.12.84/vc333) «СНЯТИЕ ЗАЩЁЛКИ».
 *
 *  Корень кризиса журнала 08.10: паузы сторон защёлкивались сырым
 *  120-минутным прекурсором радара (события каждые ~30 минут — прекурсор
 *  не бывал нулём, снятие требовало ноль: вечная пауза обеих сторон);
 *  дозы упирались в мёртвый счётный потолок; предохранитель спамил
 *  событиями на каждой смене режима; сырые сигналы радара не отвечали
 *  за предсказательность. Теперь: паузы — аренды с самоистечением от
 *  подтверждённого прогноза (TTL), бюджет доз экономический (растущий
 *  pBe72), предохранитель держится за корзину, манипуляции радара
 *  получают досье исходов R314 с байесовским вето.
 */
class Ihg2R315Test {

    private val t0 = 1_791_600_000_000L

    private fun engine(events: MutableList<String> = mutableListOf()): Ihg2Engine {
        val e = Ihg2Engine(IhgConfig(id = "r315", symbol = "LCHUSDT", leverage = 10,
            paperEquityUsdt = 1000.0, autoLegSizing = false, legMarginUsdt = 10.0)) { events.add(it) }
        e.updateContext(15.0, 1.0, 0.0, 0L, 0)
        e.activate()
        return e
    }

    private fun brain(id: String = "b315") = Ihg2Brain(IhgConfig(id = id, symbol = "LCHUSDT"))

    private fun filledLeg(id: Long, price: Double = 100.0, qty: Double = 1.0) = Ihg2Leg(
        id = id, side = IhgLegSide.LONG, status = Ihg2LegStatus.FILLED,
        limitPrice = price, qty = qty, fillPrice = price, filledMs = t0, cycleId = 1)

    // ── А. Мозг: пауза как чистая функция текущего прогноза ──

    @Test
    fun `мозг - смена полюса прогноза снимает противоположную паузу`() {
        val st = Ihg2State(id = "b315", mirrorEquity = 1000.0, brainPausedS = true)
        val cmds = brain().evaluate(st, sonarDir = 0, radarPrecursor = -1, nowMs = t0)
        assertTrue("вынос вниз — пауза ЛОНГ",
            cmds.any { it is Ihg2Cmd.PauseSide && it.side == IhgLegSide.LONG && it.paused })
        assertTrue("ШОРТ снят с паузы при смене полюса",
            cmds.any { it is Ihg2Cmd.PauseSide && it.side == IhgLegSide.SHORT && !it.paused })
    }

    @Test
    fun `мозг - тишина радара снимает обе паузы`() {
        val st = Ihg2State(id = "b315", mirrorEquity = 1000.0,
            brainPausedL = true, brainPausedS = true)
        val cmds = brain().evaluate(st, 0, 0, t0)
        assertEquals("обе стороны освобождены", 2,
            cmds.count { it is Ihg2Cmd.PauseSide && !it.paused })
    }

    @Test
    fun `мозг - продление аренды молчаливое и не чаще пяти минут`() {
        val b = brain()
        val st = Ihg2State(id = "b315", mirrorEquity = 1000.0, brainPausedL = true)
        val c1 = b.evaluate(st, 0, -1, t0)
            .filterIsInstance<Ihg2Cmd.PauseSide>()
        assertEquals(1, c1.size)
        assertTrue("продление помечено renew", c1[0].renew && c1[0].paused)
        val c2 = b.evaluate(st, 0, -1, t0 + 60_000L)
            .filterIsInstance<Ihg2Cmd.PauseSide>()
        assertTrue("через минуту продления нет", c2.isEmpty())
        val c3 = b.evaluate(st, 0, -1, t0 + 6 * 60_000L)
            .filterIsInstance<Ihg2Cmd.PauseSide>()
        assertEquals("через 6 минут аренда продлена снова", 1, c3.size)
    }

    // ── Б. Ядро: аренда с самоистечением, журнал переходов ──

    @Test
    fun `ядро - аренда паузы истекает сама, переходы в журнале, продление молчит`() {
        val events = mutableListOf<String>()
        val e = engine(events)
        e.onPrice(100.0, t0)
        e.applyBrain(listOf(Ihg2Cmd.PauseSide(IhgLegSide.LONG, true, "тестовая пауза")), t0)
        assertTrue(e.state.value.brainPausedL)
        assertEquals(t0 + Ihg2Engine.PAUSE_LEASE_MS, e.state.value.brainPauseLUntilMs)
        assertEquals(1, events.count { it.contains("⏸") })
        assertEquals(1, e.state.value.brainActs)

        // молчаливое продление: аренда длиннее, событий и счётчиков не прибавилось
        e.applyBrain(listOf(Ihg2Cmd.PauseSide(IhgLegSide.LONG, true, "продление", renew = true)),
            t0 + 60_000L)
        assertEquals(t0 + 60_000L + Ihg2Engine.PAUSE_LEASE_MS, e.state.value.brainPauseLUntilMs)
        assertEquals(1, events.count { it.contains("⏸") })
        assertEquals(1, e.state.value.brainActs)

        // без новых продлений аренда умирает сама
        e.onPrice(100.0, t0 + 60_000L + Ihg2Engine.PAUSE_LEASE_MS + 1_000L)
        assertFalse("аренда истекла — пауза снята ядром", e.state.value.brainPausedL)
        assertTrue(events.any { it.contains("▶") && it.contains("аренда паузы") })
    }

    @Test
    fun `ядро - легаси снимок с защёлкнутой паузой самоисцеляется`() {
        val events = mutableListOf<String>()
        val e = engine(events)
        // снимок формата 7.12.83 и старше: пауза есть, аренды нет (жертва защёлки)
        e.restoreState(Ihg2State(id = "r315", brainPausedL = true, brainPauseLUntilMs = 0L))
        assertTrue("миграция дала аренду от стены", e.state.value.brainPauseLUntilMs > 0)
        val wall = System.currentTimeMillis()
        e.onPrice(100.0, wall + Ihg2Engine.PAUSE_LEASE_MS + 60_000L)
        assertFalse("защёлка прошлых версий снялась сама", e.state.value.brainPausedL)
        assertTrue(events.any { it.contains("▶") && it.contains("аренда паузы") })
    }

    // ── В. Дозы: экономический бюджет вместо счётного потолка ──

    @Test
    fun `ядро - ни первая ни третья автономная доза не исполняется`() {
        val e = engine()
        e.restoreState(Ihg2State(id = "r315", legs = listOf(filledLeg(1))))
        val before = e.state.value.legs.map { it.copy() }
        assertFalse(e.applyDose(IhgLegSide.LONG, 0.5, 98.0, t0, "д1"))
        assertFalse(e.applyDose(IhgLegSide.LONG, 0.5, 97.0,
            t0 + Ihg2Engine.DOSE_COOLDOWN_MS + 60_000L, "д2"))
        assertFalse(e.applyDose(IhgLegSide.LONG, 0.5, 96.0,
            t0 + 2 * Ihg2Engine.DOSE_COOLDOWN_MS + 120_000L, "д3"))
        assertEquals(0, e.state.value.dosesL)
        assertEquals(before, e.state.value.legs)
    }

    @Test
    fun `порог pBe72 растёт по номеру дозы и потолок 85 процентов`() {
        assertEquals(0.45, Ihg2Dose.requiredPbe72(0), 1e-9)
        assertEquals(0.55, Ihg2Dose.requiredPbe72(1), 1e-9)
        assertEquals(0.65, Ihg2Dose.requiredPbe72(2), 1e-9)
        assertEquals(0.75, Ihg2Dose.requiredPbe72(3), 1e-9)
        assertEquals(0.85, Ihg2Dose.requiredPbe72(4), 1e-9)
        assertEquals(0.85, Ihg2Dose.requiredPbe72(9), 1e-9)
    }

    // ── Г. Предохранитель: держится за корзину, не за режим ──

    @Test
    fun `предохранитель переживает мигание режима и снимается восстановлением`() {
        val events = mutableListOf<String>()
        val e = engine(events)
        e.restoreState(Ihg2State(id = "r315", legs = listOf(filledLeg(1))))
        // ТРЕНД-ВВЕРХ, корзина ЛОНГ глубоко под водой (плавающая −70 при пороге −60)
        e.updateContext(25.0, 1.0, 0.0, 0L, 1, 2)
        e.applyBrain(listOf(Ihg2Cmd.SetRegime(Ihg2Regime.TREND_UP, "мозг")), t0)
        e.onPrice(30.0, t0)
        assertTrue("пробой — предохранитель включён", e.state.value.trendBrakeOn)
        assertEquals("LONG", e.state.value.trendBrakeSide)
        assertEquals(1, events.count { it.contains("🧯") })

        // режим мигает во ФЛЭТ и обратно — состояние и лента не дёргаются
        e.applyBrain(listOf(Ihg2Cmd.SetRegime(Ihg2Regime.RANGE, "мигание")), t0 + 1_000)
        e.onPrice(30.0, t0 + 1_000)
        e.applyBrain(listOf(Ihg2Cmd.SetRegime(Ihg2Regime.TREND_UP, "мозг")), t0 + 2_000)
        e.onPrice(30.0, t0 + 2_000)
        e.applyBrain(listOf(Ihg2Cmd.SetRegime(Ihg2Regime.RANGE, "мигание")), t0 + 3_000)
        e.onPrice(30.0, t0 + 3_000)
        assertTrue("предохранитель держится за корзину сквозь мигание режима",
            e.state.value.trendBrakeOn)
        assertEquals("ни одного фантомного события", 1, events.count { it.contains("🧯") })

        // плавающая восстановилась выше порога — одно честное снятие
        e.onPrice(95.0, t0 + 4_000)
        assertFalse(e.state.value.trendBrakeOn)
        assertEquals("", e.state.value.trendBrakeSide)
        assertEquals(2, events.count { it.contains("🧯") })
    }

    // ── Д. Досье манипуляций радара ──

    @Test
    fun `радар - свечная ловушка вызывает onManip с направлением и ценой`() {
        val got = mutableListOf<Triple<Int, Double, Long>>()
        val r = IhgRadar("LCHUSDT")
        r.onManip = { dir, px, ms -> got += Triple(dir, px, ms) }
        val bars = ArrayList<Candle>()
        // 62 закрытых бара опорного свинга около 100; объёмы варьируются,
        // чтобы медианное отклонение было ненулевым (иначе z-оценка не считается)
        for (k in 0 until 62)
            bars += Candle(t0 + k * 60_000L, 100.0, 100.1, 99.9, 100.0, 10.0 + (k % 3))
        // бар-ловушка: прокол хая свинга длинным верхним фитилём на всплеске
        bars += Candle(t0 + 62 * 60_000L, 100.0, 100.5, 99.95, 100.0, 1000.0)
        // следующий бар закрывает ловушку — детектор срабатывает на её закрытии
        bars += Candle(t0 + 63 * 60_000L, 100.0, 100.05, 99.9, 99.98, 10.0)
        r.feedCandles(bars)
        assertEquals(1, got.size)
        assertEquals("прокол хая — предвестник ВНИЗ", -1, got[0].first)
        assertEquals(100.5, got[0].second, 1e-9)
    }

    @Test
    fun `вето класса манипуляций видно в снимке и вяжет паузу мозга`() {
        val e = engine()
        e.onPrice(100.0, t0)
        // 8 сигналов MANIP_DN, рынок пошёл против всех — класс под вето
        for (k in 0 until 8) {
            e.registerStructSignal("MANIP_DN", -1, 100.0,
                spike = true, vwapDeep = false, nowMs = t0 + k * 10_000L)
            e.onPrice(101.1, t0 + k * 10_000L + 5_000)
        }
        assertTrue("класс MANIP_DN под байесовским вето", e.state.value.outVetoL)
        assertFalse("обратный класс чист", e.state.value.outVetoS)

        val cmds = brain().evaluate(e.state.value.copy(id = "b315"),
            sonarDir = 0, radarPrecursor = -1, nowMs = t0 + 600_000L)
        assertTrue("под вето исходов пауза ЛОНГ не ставится",
            cmds.none { it is Ihg2Cmd.PauseSide && it.side == IhgLegSide.LONG && it.paused })
    }

    // ── Е. Персист ──

    @Test
    fun `снимок - аренды пауз, вето и сторона предохранителя переживают round-trip`() {
        val st = Ihg2State(id = "r315",
            brainPausedL = true, brainPauseLUntilMs = t0 + 600_000L,
            brainPauseSUntilMs = t0 + 300_000L,
            outVetoL = true, outVetoS = false,
            trendBrakeOn = true, trendBrakeSide = "LONG")
        val back = ihg2StateFromJson(ihg2StateToJson(st, nowMs = t0))!!
        assertEquals(t0 + 600_000L, back.brainPauseLUntilMs)
        assertEquals(t0 + 300_000L, back.brainPauseSUntilMs)
        assertTrue(back.outVetoL)
        assertFalse(back.outVetoS)
        assertEquals("LONG", back.trendBrakeSide)

        // старый формат (без ключей R315) — безопасные дефолты
        val o = JSONObject(ihg2StateToJson(st, nowMs = t0))
        listOf("bPLU", "bPSU", "ovl", "ovs", "tbs").forEach { o.remove(it) }
        val old = ihg2StateFromJson(o.toString())!!
        assertEquals(0L, old.brainPauseLUntilMs)
        assertFalse(old.outVetoL)
        assertEquals("", old.trendBrakeSide)

        // движок поднимает аренду и сторону предохранителя из снимка
        val e = engine()
        e.restoreState(back)
        assertEquals(t0 + 600_000L, e.state.value.brainPauseLUntilMs)
        assertEquals("LONG", e.state.value.trendBrakeSide)
    }
}
