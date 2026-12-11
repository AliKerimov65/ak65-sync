package com.cryptobot.app

import com.cryptobot.app.engine.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/**
 * Регрессия R314 (7.12.83/vc332) «УЧИТСЯ НА ИСХОДАХ».
 *
 *  Корень: эпизодическая память помнила решения, но не их исходы — пороги
 *  сигналов были экспертными, рынком не подтверждёнными. Теперь каждый сигнал
 *  структуры получает досье и объективный исход по цене (±2 шага сетки за
 *  10 минут; тишина = поражение), бакеты классов (вид × всплеск × VWAP)
 *  копят Бета-статистику с полураспадом, проигрывающий класс получает
 *  байесовское вето на окно разворота, реабилитация автоматическая.
 */
class Ihg2R314Test {

    private val t0 = 1_791_600_000_000L

    private fun engine(events: MutableList<String> = mutableListOf()): Ihg2Engine {
        val e = Ihg2Engine(IhgConfig(id = "r314", symbol = "LRNUSDT", leverage = 10,
            paperEquityUsdt = 1000.0, autoLegSizing = false, legMarginUsdt = 10.0)) { events.add(it) }
        e.updateContext(15.0, 1.0, 0.0, 0L, 0)   // шаг сетки 0.5%, флэт
        e.activate()
        return e
    }

    private fun loss(book: Ihg2Outcomes.Book, kind: String = "SWEEP_L",
                     spike: Boolean = false, i: Int = 0) {
        val ev = mutableListOf<String>()
        book.register(kind, 1, 100.0, 0.005, t0 + i * 1000, spike, false, ev)
        book.onPrice(98.9, t0 + i * 1000 + 500, ev)   // −1.1% = 2.2 шага против
    }

    private fun win(book: Ihg2Outcomes.Book, kind: String = "SWEEP_L",
                    spike: Boolean = false, i: Int = 100) {
        val ev = mutableListOf<String>()
        book.register(kind, 1, 100.0, 0.005, t0 + i * 1000, spike, false, ev)
        book.onPrice(101.1, t0 + i * 1000 + 500, ev)  // +1.1% = 2.2 шага в сторону
    }

    // ── А. Исходы ──

    @Test
    fun `исход — победа по follow-through, поражение против, тишина = поражение`() {
        val book = Ihg2Outcomes.Book()
        val ev = mutableListOf<String>()
        book.register("SWEEP_L", 1, 100.0, 0.005, t0, true, false, ev)
        book.onPrice(101.1, t0 + 1_000, ev)
        assertEquals(0, book.pending.size)
        assertEquals("1,0", book.statsToStrings()[Ihg2Outcomes.keyOf("SWEEP_L", true, false)])

        book.register("SWEEP_L", 1, 100.0, 0.005, t0 + 2_000, false, false, ev)
        book.onPrice(98.9, t0 + 3_000, ev)
        assertEquals("0,1", book.statsToStrings()[Ihg2Outcomes.keyOf("SWEEP_L", false, false)])

        book.register("SWEEP_S", -1, 100.0, 0.005, t0 + 4_000, false, false, ev)
        book.onPrice(100.1, t0 + 4_000 + Ihg2Outcomes.RESOLVE_MS + 1, ev)
        assertEquals("тишина 10 минут — сигнал не сдвинул рынок — поражение",
            "0,1", book.statsToStrings()[Ihg2Outcomes.keyOf("SWEEP_S", false, false)])
    }

    // ── Б. Байесовские пороги ──

    @Test
    fun `вето класса после 8 поражений, реабилитация при восстановлении hit-rate`() {
        val book = Ihg2Outcomes.Book()
        repeat(7) { loss(book, i = it) }
        assertTrue("7 исходов — ещё учимся", book.verdict("SWEEP_L", false, false))
        loss(book, i = 7)
        assertFalse("8 поражений, 0% — байесовское вето", book.verdict("SWEEP_L", false, false))
        assertEquals("0/8", book.hint("SWEEP_L"))

        repeat(5) { win(book, i = 100 + it) }
        assertFalse("5/13 = 38% — всё ещё вето", book.verdict("SWEEP_L", false, false))
        win(book, i = 105)
        assertTrue("6/14 = 43% — реабилитирован", book.verdict("SWEEP_L", false, false))
    }

    @Test
    fun `точный бакет важнее агрегата — всплеск решает судьбу своего класса`() {
        val book = Ihg2Outcomes.Book()
        repeat(8) { loss(book, spike = false, i = it) }
        assertFalse(book.verdict("SWEEP_L", spike = false, vwapDeep = false))
        assertFalse("агрегат 0/8 давит и нетестированный класс",
            book.verdict("SWEEP_L", spike = true, vwapDeep = false))

        repeat(8) { win(book, spike = true, i = 100 + it) }
        assertTrue("класс со всплеском 8/0 — разрешён",
            book.verdict("SWEEP_L", spike = true, vwapDeep = false))
        assertFalse("класс без всплеска 0/8 — всё ещё в вето",
            book.verdict("SWEEP_L", spike = false, vwapDeep = false))
        assertTrue("новый класс (VWAP) живёт по агрегату 8/16",
            book.verdict("SWEEP_L", spike = false, vwapDeep = true))
    }

    @Test
    fun `полураспад бакета — память адаптивна, хвост не бессмертен`() {
        val book = Ihg2Outcomes.Book()
        repeat(21) { win(book, i = it) }
        repeat(19) { loss(book, i = 100 + it) }
        val before = book.buckets[Ihg2Outcomes.keyOf("SWEEP_L", false, false)]!!
        assertEquals(40, before[0] + before[1])
        win(book, i = 200)   // 41-е наблюдение — полураспад
        val after = book.buckets[Ihg2Outcomes.keyOf("SWEEP_L", false, false)]!!
        assertTrue("бакет уполовинен: ${after[0]}/${after[1]}",
            after[0] + after[1] <= 21 && after[0] > 0)
    }

    @Test
    fun `переворот вердикта — видимое событие обучения в журнал`() {
        val book = Ihg2Outcomes.Book()
        val allEv = mutableListOf<String>()
        repeat(8) { i ->
            book.register("SWEEP_L", 1, 100.0, 0.005, t0 + i * 1000, false, false, allEv)
            book.onPrice(98.9, t0 + i * 1000 + 500, allEv)
        }
        assertTrue(allEv.any { it.contains("🧠 обучение") && it.contains("ВЕТО") })
    }

    // ── В. Движок ──

    @Test
    fun `движок — окно открывается при пустой статистике, исход пишется в бакет`() {
        val events = mutableListOf<String>()
        val e = engine(events)
        e.onPrice(100.0, t0)
        e.onSweepReclaim(IhgLegSide.LONG, 97.0, 96.5, t0 + 1_000)
        assertTrue("окно открыто", e.state.value.revLUntilMs > t0)
        assertTrue(events.any { it.contains("🔱") })
        e.onPrice(99.0, t0 + 2_000)   // +2.06% от возврата = 4+ шага — победа
        assertEquals("1,0", e.state.value.outStats["SWEEP_L|0|0"])
        assertEquals("1/1", e.state.value.outHintL)
    }

    @Test
    fun `движок — байесовское вето, окно не открывается, метка факта остаётся`() {
        val events = mutableListOf<String>()
        val e = engine(events)
        e.restoreState(Ihg2State(id = "r314",
            outStats = mapOf("SWEEP_L|0|0" to "0,8")))
        e.onPrice(100.0, t0)
        e.onSweepReclaim(IhgLegSide.LONG, 97.0, 96.5, t0 + 1_000)
        assertEquals("окно НЕ открыто", 0L, e.state.value.revLUntilMs)
        assertTrue(events.any { it.contains("📉") && it.contains("ПРОПУЩЕНО") })
        assertTrue("факт свипа на графике остаётся",
            e.state.value.structMarks.any { it.contains("SWEEP_L") })
    }

    @Test
    fun `движок — CHoCH получает досье и резолвится в бакет`() {
        val e = engine()
        e.onPrice(100.0, t0)
        e.registerStructSignal("CHOCH_UP", 1, 100.0, spike = false, vwapDeep = false, nowMs = t0)
        assertEquals(1, e.outcomes.pending.size)
        e.onPrice(102.3, t0 + 5_000)
        assertEquals("1,0", e.state.value.outStats["CHOCH_UP|0|0"])
    }

    @Test
    fun `движок — часовой аудит пишет итоги и отмечается`() {
        val e = engine()
        e.onPrice(100.0, t0)
        e.onSweepReclaim(IhgLegSide.LONG, 97.0, 96.5, t0)
        e.onPrice(99.0, t0 + 1_000)
        val text = e.auditOutcomes()
        assertTrue(text, text.contains("самоаудит исходов"))
        assertTrue(text, text.contains("1/1"))
        e.markOutcomesAudited(t0 + 2_000)
        assertEquals(t0 + 2_000, e.state.value.outLastAuditMs)
    }

    // ── Г. Мозг ──

    @Test
    fun `мозг - статистика исходов сама по себе не создаёт вход`() {
        val cfg = IhgConfig(id = "b314", symbol = "LRNUSDT", paperEquityUsdt = 1000.0)
        val st = ihg2RangeState(t0).copy(id = "b314", equity0 = 1000.0,
            regime = "TREND_DOWN", trendDir = -1, structConf = 3,
            revLLevel = 97.0, revLUntilMs = t0 + Ihg2Engine.REVERSAL_WINDOW_MS,
            outHintL = "7/9")
        fun longPlan(state: Ihg2State) = Ihg2Brain(cfg).evaluate(state, 0, 0, t0)
            .filterIsInstance<Ihg2Cmd.SetCampaignPlan>().single().plan
            ?.decisions?.filter { it.side == IhgLegSide.LONG }.orEmpty()
        val withHint = longPlan(st)
        val withoutHint = longPlan(st.copy(outHintL = ""))
        assertEquals("досье без вето не должно становиться самостоятельным входным сигналом",
            withoutHint, withHint)
    }
    @Test
    fun `снимок R314 — бакеты, досье и аудит переживают round-trip, старый формат читается`() {
        val st = Ihg2State(id = "r314",
            outStats = mapOf("SWEEP_L|1|0" to "7,3", "CHOCH_UP|0|0" to "1,1"),
            outPending = listOf("3|SWEEP_L|1|97.0|0.005|$t0|1|0|0.5|0.1"),
            outLastAuditMs = t0, outHintL = "7/10")
        val json = ihg2StateToJson(st, nowMs = t0)
        val back = ihg2StateFromJson(json)!!
        assertEquals("7,3", back.outStats["SWEEP_L|1|0"])
        assertEquals(1, back.outPending.size)
        assertEquals(t0, back.outLastAuditMs)
        assertEquals("7/10", back.outHintL)

        // движок оживляет книгу из снимка
        val e = engine()
        e.restoreState(back)
        assertEquals(intArrayOf(7, 3).toList(),
            e.outcomes.buckets["SWEEP_L|1|0"]!!.toList())
        assertEquals(1, e.outcomes.pending.size)

        // старый формат (без ключей R314) — безопасные дефолты
        val o = JSONObject(json)
        listOf("os", "op", "oam", "ohl", "ohs").forEach { o.remove(it) }
        val old = ihg2StateFromJson(o.toString())!!
        assertTrue(old.outStats.isEmpty())
        assertTrue(old.outPending.isEmpty())
        assertEquals(0L, old.outLastAuditMs)
        assertEquals("", old.outHintL)
    }
}
