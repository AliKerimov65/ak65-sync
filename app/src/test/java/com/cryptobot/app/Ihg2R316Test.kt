package com.cryptobot.app

import com.cryptobot.app.engine.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/**
 * Регрессия R316 (7.12.85/vc334) «ВЫХОД ИЗ ЯМЫ».
 *
 *  Корень кризиса плавающего минуса 08.10 (скрин ЖИВЫЕ −27464 USDT при
 *  реализованном +13243): тейки сетки мизерные по конструкции (дистанция от
 *  шага, не от глубины корзины), одношаговый планер доз отклонял глубокие
 *  корзины ЦЕЛИКОМ (стена TRUNC_TOLERANCE — ZEC/PUMPFUN 10-14% под водой
 *  математически не спасались одной дозой), PIM-ветвь REDUCE была меткой
 *  без исполнителя, новые циклы открывались против старшего ТФ.
 *  Решение: А — режим ВЫХОДА (тейк зависшей корзины у экономического пола,
 *  терминальный до закрытия), Б — траектория доз planPath (путь k/N, PIM
 *  судит финал пути, порог по последнему шагу), В — исполнитель REDUCE
 *  (25% шаг, кулдаун 2ч, ≤3 за цикл, честная pro-rata реализация),
 *  Г — HTF-гейт первой ноги (новый цикл против структуры старшего ТФ
 *  не открывается, живая корзина ведётся штатно).
 */
class Ihg2R316Test {

    private val t0 = 1_791_600_000_000L

    private fun engine(events: MutableList<String> = mutableListOf(),
                       live: Boolean = false): Ihg2Engine {
        val e = Ihg2Engine(IhgConfig(id = "r316", symbol = "LCHUSDT", leverage = 10,
            paperEquityUsdt = 1000.0, autoLegSizing = false, legMarginUsdt = 10.0,
            paperMode = !live)) { events.add(it) }
        e.updateContext(15.0, 1.0, 0.0, 0L, 0)
        e.activate()
        return e
    }

    private fun brain(id: String = "b316") = Ihg2Brain(IhgConfig(id = id, symbol = "LCHUSDT"))

    private fun longLeg(id: Long, price: Double = 100.0, qty: Double = 1.0) = Ihg2Leg(
        id = id, side = IhgLegSide.LONG, status = Ihg2LegStatus.FILLED,
        limitPrice = price, qty = qty, fillPrice = price, filledMs = t0, cycleId = 1)

    // ── А. Режим ВЫХОДА ─────────────────────────────────────────────────

    @Test
    fun `режим ВЫХОДА - тейк сжимается к экономическому полу`() {
        val e = engine()
        assertTrue(e.restoreState(Ihg2State(id = "r316", legs = listOf(longLeg(1)),
            equity0 = 1000.0, seq = 1, cycleIdL = 1, cOpenMsL = t0, lastPrice = 95.0)))
        e.applyBrain(listOf(Ihg2Cmd.SetExitMode(IhgLegSide.LONG, true, "тест")), t0 + 1)
        val st = e.state.value
        assertTrue("флаг режима в состоянии", st.exitModeL)
        // пол: MIN_EDGE_MULT × (maker+taker) = 4 × 0.00075 = 0.003 → TP = 100.30
        assertEquals("тейк у пола безубыток+комиссии+минкрай",
            100.0 * 1.003, st.tpL, 1e-9)
    }

    @Test
    fun `режим ВЫХОДА - терминален и снимается только закрытием корзины`() {
        val e = engine()
        assertTrue(e.restoreState(Ihg2State(id = "r316", legs = listOf(longLeg(1)),
            equity0 = 1000.0, seq = 1, cycleIdL = 1, cOpenMsL = t0, lastPrice = 95.0)))
        e.applyBrain(listOf(Ihg2Cmd.SetExitMode(IhgLegSide.LONG, true, "тест")), t0 + 1)
        // повторная команда без изменения — не событие (терминальный режим не флапает)
        val acts0 = e.state.value.brainActs
        e.applyBrain(listOf(Ihg2Cmd.SetExitMode(IhgLegSide.LONG, true, "дубль")), t0 + 2)
        assertEquals("повтор включения не пересобирает режим", acts0, e.state.value.brainActs)
        // цена касается сжатого тейка — корзина закрывается, режим уходит с ней
        e.onPrice(100.31, t0 + 3)
        val st = e.state.value
        assertTrue("после закрытия корзины режим ВЫХОДА снят", !st.exitModeL)
        assertTrue("ноги закрыты", st.legs.none {
            it.side == IhgLegSide.LONG && it.status == Ihg2LegStatus.FILLED })
    }

    @Test
    fun `мозг - зависшая сторона получает ВЫХОД, включённый режим не дублируется`() {
        val stuck = Ihg2State(id = "b316", mirrorEquity = 1000.0, lastPrice = 100.0,
            stepG = 0.005, floatL = -25.0, cOpenMsL = t0 - 7 * 3_600_000L)
        val cmds = brain().evaluate(stuck, sonarDir = 0, radarPrecursor = 0, nowMs = t0)
        assertTrue("корзина −2.5% эквити старше 6ч — команда ВЫХОД",
            cmds.any { it is Ihg2Cmd.SetExitMode && it.side == IhgLegSide.LONG && it.on })
        // режим уже включён — мозг молчит (терминальность без флапа)
        val cmds2 = brain().evaluate(stuck.copy(exitModeL = true),
            sonarDir = 0, radarPrecursor = 0, nowMs = t0)
        assertTrue("включённый режим не командуется повторно",
            cmds2.none { it is Ihg2Cmd.SetExitMode })
        // независшая сторона режим не получает
        val calm = stuck.copy(floatL = -5.0)
        val cmds3 = brain().evaluate(calm, sonarDir = 0, radarPrecursor = 0, nowMs = t0)
        assertTrue("−0.5% эквити — ещё не яма",
            cmds3.none { it is Ihg2Cmd.SetExitMode })
    }

    // ── Б. Траектория доз ───────────────────────────────────────────────

    @Test
    fun `планер пути - глубокая корзина достижима серией доз, первый шаг исполним`() {
        // кейс ZEC: средняя 100, цена 90 (−10%), ATR1h 0.5, дистанция пола 0.12%
        val oneShot = Ihg2Dose.plan(true, 1.0, 100.0, 90.0, 0.0012, 0.5,
            100000.0, 15.0, 0.0, 0.0, 10)
        assertNull("старая стена: одна доза глубокую корзину не берёт", oneShot)
        val p = Ihg2Dose.planPath(true, 1.0, 100.0, 90.0, 0.0012, 0.5,
            100000.0, 15.0, 0.0, 0.0, 10)
        assertNotNull("путь спасения найден", p)
        p!!
        assertFalse("одной дозой не достижимо — это путь", p.reachesNow)
        assertEquals("четыре шага ×2 до досягаемого тейка", 4, p.pathDoses)
        assertEquals("первая доза = ×2 корзины", 2.0, p.qty, 1e-9)
        assertEquals("средняя после первого шага", (100.0 + 2 * 90.0) / 3, p.targetAvg, 1e-9)
        assertTrue("финальная средняя пути ниже промежуточной", p.pathFinalAvg < p.targetAvg)
        assertTrue("финальный тейк досягаем: в пределах 0.8×ATR1h от цены",
            p.pathFinalTp - 90.0 <= 0.4 + 1e-9)
        assertTrue("полный объём пути посчитан", p.pathTotalQty > 1.0 + p.qty)
        assertTrue("причина называет шаг и путь", p.reason.contains("шаг 1/4"))
    }

    @Test
    fun `планер пути - честный отказ без маржи, территория REDUCE`() {
        // та же яма, но эквити 100 USDT: комната стороны 15 USDT — путь не собирается
        val p = Ihg2Dose.planPath(true, 1.0, 100.0, 90.0, 0.0012, 0.5,
            100.0, 15.0, 0.0, 0.0, 10)
        assertNull("путь упёрся в маржу — честный null, а не пыльная доза", p)
    }

    @Test
    fun `планер пути - мелкая корзина решается одной дозой как раньше`() {
        val p = Ihg2Dose.planPath(true, 1.0, 100.0, 99.5, 0.0012, 0.5,
            100000.0, 15.0, 0.0, 0.0, 10)
        assertNotNull(p)
        p!!
        assertTrue("одношаговый план — идеальный случай", p.reachesNow)
        assertEquals(1, p.pathDoses)
        assertEquals("доза меньше ×2 корзины", 0.7837, p.qty, 0.01)
        assertTrue("тейк досягаем сразу", p.targetTp - 99.5 <= 0.4 + 1e-9)
    }

    // ── В. REDUCE ───────────────────────────────────────────────────────

    @Test
    fun `REDUCE - пропорциональный срез честно реализует минус, средняя не двигается`() {
        val e = engine()
        assertTrue(e.restoreState(Ihg2State(id = "r316",
            legs = listOf(longLeg(1, 100.0, 1.0), longLeg(2, 100.0, 1.0)),
            equity0 = 1000.0, seq = 2, cycleIdL = 1, cOpenMsL = t0, lastPrice = 80.0)))
        val before = e.state.value.realizedPnl
        assertTrue(e.applyReduce(IhgLegSide.LONG, Ihg2Engine.REDUCE_FRACTION, 80.0, t0 + 1000, "тест"))
        val st = e.state.value
        // R368: тейкер-выход с проскальзыванием (выход ЛОНГА = sell-тейкер):
        // exitPx = 80×0.9997; срез 0.5 из 2.0: gross = (exitPx−100)×2×0.25
        val exitPx = SimFillModel.takerFill(false, 80.0).price
        assertEquals("минус реализован в банк, не скрыт",
            before + (exitPx - 100.0) * 0.5 - 0.5 * exitPx * 0.00055, st.realizedPnl, 1e-9)
        val f = st.legs.filter { it.side == IhgLegSide.LONG && it.status == Ihg2LegStatus.FILLED }
        assertEquals("ноги масштабированы pro-rata", 1.5, f.sumOf { it.qty }, 1e-9)
        val avg = f.sumOf { it.qty * it.fillPrice } / f.sumOf { it.qty }
        assertEquals("средняя корзины не двигается", 100.0, avg, 1e-9)
        assertEquals(1, st.reduceCountL)
        assertEquals(t0 + 1000, st.lastReduceMsL)
    }

    @Test
    fun `REDUCE - кулдаун два часа и потолок три среза за цикл`() {
        val e = engine()
        assertTrue(e.restoreState(Ihg2State(id = "r316",
            legs = listOf(longLeg(1, 100.0, 64.0)),
            equity0 = 100000.0, seq = 1, cycleIdL = 1, cOpenMsL = t0, lastPrice = 80.0)))
        assertTrue("первый срез", e.applyReduce(IhgLegSide.LONG, 0.25, 80.0, t0 + 1000, "1"))
        assertFalse("кулдаун: второй сразу запрещён",
            e.applyReduce(IhgLegSide.LONG, 0.25, 80.0, t0 + 2000, "2"))
        val t2 = t0 + 1000 + 2 * 3_600_000L + 1
        assertTrue("через 2 часа — можно", e.applyReduce(IhgLegSide.LONG, 0.25, 80.0, t2, "2"))
        val t3 = t2 + 2 * 3_600_000L + 1
        assertTrue("третий срез — последний", e.applyReduce(IhgLegSide.LONG, 0.25, 80.0, t3, "3"))
        val t4 = t3 + 2 * 3_600_000L + 1
        assertFalse("четвёртый за потолком цикла", e.applyReduce(IhgLegSide.LONG, 0.25, 80.0, t4, "4"))
        assertEquals(3, e.state.value.reduceCountL)
    }

    @Test
    fun `REDUCE - счёт и кулдаун сбрасываются закрытием цикла`() {
        val e = engine()
        assertTrue(e.restoreState(Ihg2State(id = "r316", legs = listOf(longLeg(1, 100.0, 4.0)),
            equity0 = 10000.0, seq = 1, cycleIdL = 1, cOpenMsL = t0, lastPrice = 100.0)))
        assertTrue(e.applyReduce(IhgLegSide.LONG, 0.25, 100.0, t0 + 1000, "тест"))
        assertEquals(1, e.state.value.reduceCountL)
        // тейк корзины 100×(1+max(0.005,0.0012)) = 100.5 — закрываем цикл по тейку
        e.onPrice(100.6, t0 + 2000)
        val st = e.state.value
        assertTrue("цикл закрыт", st.legs.none {
            it.side == IhgLegSide.LONG && it.status == Ihg2LegStatus.FILLED })
        assertEquals("счёт REDUCE обнуляется с циклом", 0, st.reduceCountL)
        assertEquals("кулдаун обнуляется с циклом", 0L, st.lastReduceMsL)
    }

    @Test
    fun `REDUCE - живой путь снимает тейк и уходит рыночным сокращением`() {
        val e = engine(live = true)
        assertTrue(e.restoreState(Ihg2State(id = "r316", legs = listOf(longLeg(1, 100.0, 1.0)),
            equity0 = 1000.0, seq = 1, cycleIdL = 1, cOpenMsL = t0, lastPrice = 80.0,
            tpOrderIdL = "oid123", tpLinkL = "lnk1")))
        assertTrue(e.applyReduce(IhgLegSide.LONG, 0.25, 80.0, t0 + 1000, "тест"))
        val acts = e.drainActions()
        assertTrue("старый тейк снят до сокращения",
            acts.any { it is Ihg2Action.CancelOid && it.orderId == "oid123" })
        assertTrue("рыночное сокращение ушло в канал",
            acts.any { it is Ihg2Action.CloseSideMarket && it.side == IhgLegSide.LONG })
        val st = e.state.value
        assertEquals("ссылка тейка очищена", "", st.tpOrderIdL)
        assertEquals("колбэк тейка очищен", "", st.tpLinkL)
        assertTrue("СИМ-реализации не было — учёт по факту филла биржи",
            st.legs.any { it.status == Ihg2LegStatus.FILLED && it.qty == 1.0 })
    }

    // ── Г. HTF-гейт первой ноги ─────────────────────────────────────────

    @Test
    fun `мозг - новый цикл против структуры старшего ТФ не открывается`() {
        val cfg = IhgConfig(id = "b316", symbol = "LCHUSDT", paperEquityUsdt = 10_000.0)
        val flat = ihg2RangeState(t0).copy(id = "b316", htfDir = -1)
        assertNull("против HTF решение отклонено", Ihg2EntryCore.buildDecision(
            flat, cfg, IhgLegSide.LONG, Ihg2Regime.RANGE, null, 0, t0))
        val allowed = Ihg2EntryCore.buildDecision(flat.copy(htfDir = 0), cfg,
            IhgLegSide.LONG, Ihg2Regime.RANGE, null, 0, t0)
        assertNotNull("без противоположного HTF полный RANGE-план возможен", allowed)
        assertTrue(allowed!!.exploration)
        assertTrue(allowed.expectedValueNet < 0)
    }
    @Test
    fun `ядро - htfDir из контекста клампится и попадает в состояние`() {
        val e = engine()
        // контекст эмитится с ближайшим тиком цены (доктрина ядра: emit по тику)
        e.updateContext(15.0, 1.0, 0.0, 0L, 0, -1, 5)
        e.onPrice(100.0, t0 + 1)
        assertEquals("выше +1 сжимается", 1, e.state.value.htfDir)
        e.updateContext(15.0, 1.0, 0.0, 0L, 0, -1, -7)
        e.onPrice(100.0, t0 + 2)
        assertEquals("ниже −1 сжимается", -1, e.state.value.htfDir)
    }

    // ── Д. Персист ──────────────────────────────────────────────────────

    @Test
    fun `снимок - поля R316 переживают круговорот, старые снимки читаются дефолтами`() {
        val st = Ihg2State(id = "r316", exitModeL = true, exitModeS = false, htfDir = -1,
            lastReduceMsL = 123456L, lastReduceMsS = 777L, reduceCountL = 2, reduceCountS = 1)
        val back = ihg2StateFromJson(ihg2StateToJson(st, nowMs = t0))!!
        assertTrue(back.exitModeL); assertFalse(back.exitModeS)
        assertEquals(-1, back.htfDir)
        assertEquals(123456L, back.lastReduceMsL); assertEquals(777L, back.lastReduceMsS)
        assertEquals(2, back.reduceCountL); assertEquals(1, back.reduceCountS)
        // снимок времён vc333: новых ключей нет — безопасные дефолты
        val o = JSONObject(ihg2StateToJson(st, nowMs = t0))
        listOf("exl", "exs", "htd", "rdl", "rds", "rcl", "rcs").forEach { o.remove(it) }
        val old = ihg2StateFromJson(o.toString())!!
        assertFalse(old.exitModeL); assertFalse(old.exitModeS)
        assertEquals(0, old.htfDir)
        assertEquals(0L, old.lastReduceMsL); assertEquals(0L, old.lastReduceMsS)
        assertEquals(0, old.reduceCountL); assertEquals(0, old.reduceCountS)
    }
}
