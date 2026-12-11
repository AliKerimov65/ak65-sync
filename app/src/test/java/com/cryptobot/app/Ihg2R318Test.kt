package com.cryptobot.app

import com.cryptobot.app.data.Candle
import com.cryptobot.app.engine.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/**
 * Регрессия R318 (7.12.87/vc336) «ПАРА».
 *
 *  Вскрытие журнала 09-10.10 (3.2 МБ, 24ч): 100% срезов мозга всех 9 ботов
 *  «обе стороны в минусе», 0 закрытых кругов, 0 REDUCE, ~1600 смен режима.
 *  Корень архитектурный: две независимые сетки с тейком от своей средней
 *  при лимите ног рождают два фоссила по краям диапазона, цена садится
 *  между ними; совместный плавающий пары константен от цены, и НИ ОДИН
 *  ценовой механизм выхода (тейк стороны, парный тейк, котёл, exit-режим)
 *  его не достаёт. Замок гасится только торговлей у текущей цены.
 *  Решение: политика замка (Ihg2Policy — шов нейроконтроля), амортизация
 *  фоссилов ломтиками по благоприятному окну, досягаемость exit-цели,
 *  антифоссил-блок рестарта и потолок дисбаланса, гистерезис режима,
 *  метрики (время «обе в минусе», счётчик фоссилов, пик замка).
 */
class Ihg2R318Test {

    private val t0 = 1_791_600_000_000L

    private fun simEngine(id: String = "r318"): Ihg2Engine {
        val e = Ihg2Engine(IhgConfig(id = id, symbol = "LCHUSDT", leverage = 10,
            paperEquityUsdt = 10000.0)) { }
        e.updateContext(15.0, 1.0, 0.0, 0L, 0)
        return e
    }

    private fun brain(id: String = "b318") = Ihg2Brain(IhgConfig(id = id, symbol = "LCHUSDT"))

    private fun longLeg(id: Long, price: Double = 100.0, qty: Double = 1.0) = Ihg2Leg(
        id = id, side = IhgLegSide.LONG, status = Ihg2LegStatus.FILLED,
        limitPrice = price, qty = qty, fillPrice = price, filledMs = t0, cycleId = 1)

    private fun shortLeg(id: Long, price: Double = 100.0, qty: Double = 1.0) = Ihg2Leg(
        id = id, side = IhgLegSide.SHORT, status = Ihg2LegStatus.FILLED,
        limitPrice = price, qty = qty, fillPrice = price, filledMs = t0, cycleId = 1)

    private fun bar(i: Int, hi: Double, lo: Double) =
        Candle(t0 + i * 60_000L, (hi + lo) / 2, hi, lo, (hi + lo) / 2, 1000.0)

    private fun ladderLevels(cmds: List<Ihg2Cmd>, side: IhgLegSide) =
        cmds.filterIsInstance<Ihg2Cmd.SetLadder>().first { it.side == side }

    // ── Политика: чистые функции замка ──────────────────────────────────

    @Test
    fun `политика - фоссил по досягаемости средней`() {
        assertFalse("1% при досягаемости 2% — не фоссил",
            Ihg2Policy.isFossil(100.0, 99.0, 0.01))
        assertTrue("3.1% при досягаемости 2% — фоссил",
            Ihg2Policy.isFossil(100.0, 96.9, 0.01))
        assertTrue("без дневного ATR фолбэк 3%: 4% — фоссил",
            Ihg2Policy.isFossil(100.0, 96.0, 0.0))
        assertFalse("без дневного ATR фолбэк 3%: 2% — не фоссил",
            Ihg2Policy.isFossil(100.0, 98.0, 0.0))
        assertFalse("без корзины нет фоссила", Ihg2Policy.isFossil(0.0, 96.0, 0.01))
    }

    @Test
    fun `политика - exit цель досягаема в полутора дневных ATR`() {
        assertTrue(Ihg2Policy.exitTargetReachable(100.0, 98.8, 0.01))   // 1.2% ≤ 1.5%
        assertFalse(Ihg2Policy.exitTargetReachable(100.0, 96.0, 0.01))  // 4% > 1.5%
        assertTrue("легаси-контекст без ATR — досягаемо (старое поведение)",
            Ihg2Policy.exitTargetReachable(100.0, 90.0, 0.0))
    }

    @Test
    fun `политика - окно амортизации режет лонг на силе и выкупает шорт на слабости`() {
        val atr = 1.0
        assertTrue("лонг у хая окна",
            Ihg2Policy.amortizeWindow(true, 96.3, 96.5, 95.5, atr))
        assertFalse("лонг у лоу окна — не режем на слабости",
            Ihg2Policy.amortizeWindow(true, 95.6, 96.5, 95.5, atr))
        assertTrue("шорт у лоу окна",
            Ihg2Policy.amortizeWindow(false, 95.6, 96.5, 95.5, atr))
        assertFalse("шорт у хая окна — не выкупаем на силе",
            Ihg2Policy.amortizeWindow(false, 96.4, 96.5, 95.5, atr))
        assertFalse("без ATR окна нет",
            Ihg2Policy.amortizeWindow(true, 96.3, 96.5, 95.5, 0.0))
    }

    @Test
    fun `политика - антифоссил блок контр стороны и растворение с трендом`() {
        // тейк ЛОНГ в восходящей ноге → блок ШОРТА; тренд вниз → не блок
        assertEquals(-1, Ihg2Policy.reentryBlockSide(true, 1, 0))
        assertEquals(-1, Ihg2Policy.reentryBlockSide(true, 0, 1))
        assertEquals(0, Ihg2Policy.reentryBlockSide(true, -1, 0))
        assertEquals(1, Ihg2Policy.reentryBlockSide(false, -1, 0))
        assertEquals(0, Ihg2Policy.reentryBlockSide(false, 1, 1))
        val until = t0 + Ihg2Policy.REENTRY_BLOCK_MS
        assertTrue("блок жив по сроку и тренду",
            Ihg2Policy.reentryBlocked(until, 1, t0 + 1000, 1, 0))
        assertTrue("тренд-причина на старшем ТФ тоже держит",
            Ihg2Policy.reentryBlocked(until, 1, t0 + 1000, 0, 1))
        assertFalse("тренд развернулся — блок растворился",
            Ihg2Policy.reentryBlocked(until, 1, t0 + 1000, -1, -1))
        assertFalse("срок вышел — блока нет",
            Ihg2Policy.reentryBlocked(t0 - 1, 1, t0, 1, 1))
        assertFalse("без блока — нет", Ihg2Policy.reentryBlocked(0L, 0, t0, 1, 1))
    }

    @Test
    fun `политика - нетто-экспозиция вместо гросс-дисбаланса (Решение 2 аудита)`() {
        // Решение 2 архитектурного аудита 01.12.2026 (vc355): риск пары —
        // |нетто| номинал против эквити×плечо, а не сравнение валовых сторон
        // (старое гросс-сравнение институционализировало замок как норму).
        assertEquals(0.0, Ihg2Policy.netExposure(100.0, 100.0), 1e-9)
        assertEquals(30.0, Ihg2Policy.netExposure(100.0, 70.0), 1e-9)
        assertEquals(-30.0, Ihg2Policy.netExposure(70.0, 100.0), 1e-9)
        // эквити 100, плечо 10 → кап 0.5×100×10 = 500
        assertFalse("чистый хедж у капа — свободно",
            Ihg2Policy.netExceeded(0.0, 100.0, 10.0))
        assertFalse("нетто 400 < 500 — свободно",
            Ihg2Policy.netExceeded(400.0, 100.0, 10.0))
        assertTrue("нетто 500 у капа — блок",
            Ihg2Policy.netExceeded(500.0, 100.0, 10.0))
        // нога в знак нетто: рост за кап блокируется
        assertTrue("лонг растит нетто 400→600 > 500 — блок",
            Ihg2Policy.netBlocked(400.0, 200.0, 1, 100.0, 10.0))
        assertFalse("лонг 400→450 ≤ 500 — свободно",
            Ihg2Policy.netBlocked(400.0, 50.0, 1, 100.0, 10.0))
        // нога против знака нетто (сворачивание перекоса/хедж) — НИКОГДА не блокируется
        assertFalse("шорт против лонг-перекоса — свободно даже «за кап»",
            Ihg2Policy.netBlocked(400.0, 9999.0, -1, 100.0, 10.0))
        // нетто=0: первая нога задаёт знак и капается как рост
        assertFalse("первая нога 300 ≤ 500 — свободно",
            Ihg2Policy.netBlocked(0.0, 300.0, 1, 100.0, 10.0))
        assertTrue("первая нога 600 > 500 — блок",
            Ihg2Policy.netBlocked(0.0, 600.0, 1, 100.0, 10.0))
    }

    // ── Ядро: фоссил, амортизация, досягаемость, антифоссил ─────────────

    @Test
    fun `ядро - фоссил классифицируется тиком, счётчик и событие`() {
        val e = simEngine()
        e.restoreState(Ihg2State(id = "r318", lastPrice = 100.0,
            legs = listOf(longLeg(1, 100.0, 1.0)), cycleIdL = 1, cOpenMsL = t0))
        e.updateContext(15.0, 1.0, 0.0, 0L, 0, atrDayFrac = 0.01)
        e.onPrice(96.0, t0 + 1000)   // средняя 100 дальше 2 дневных ATR (2%)
        val st = e.state.value
        assertTrue("ЛОНГ — фоссил", st.fossilL)
        assertFalse("ШОРТА нет — фоссила нет", st.fossilS)
        assertEquals("счётчик фоссилов", 1, st.fossilsBornL)
        assertTrue("событие 🧊 в журнале", st.events.any { it.contains("🧊") })
    }

    @Test
    fun `ядро - амортизация режет ломтик 20 процентов по окну и честно реализует`() {
        val e = simEngine()
        e.restoreState(Ihg2State(id = "r318", lastPrice = 100.0,
            legs = listOf(longLeg(1, 100.0, 1.0), longLeg(2, 100.0, 1.0)),
            cycleIdL = 1, cOpenMsL = t0))
        e.updateContext(15.0, 1.0, 0.0, 0L, 0, atrDayFrac = 0.01)
        // окно часа: хай 96.5, лоу 95.5; цена у хая — благоприятно для среза лонга
        e.setCandles1m((0 until 60).map { bar(it, 96.5, 95.5) })
        e.onPrice(96.3, t0 + 1000)
        assertTrue("фоссил классифицирован", e.state.value.fossilL)
        val ok = e.amortizeFossil(IhgLegSide.LONG, 96.3, t0 + 2000, "тест")
        assertTrue("ломтик прошёл", ok)
        val st = e.state.value
        assertEquals("срезано 20% корзины", 1.6, st.qtyL, 1e-9)
        assertEquals("счётчик ломтиков", 1, st.amortCountL)
        assertTrue("минус честно реализован, не скрыт", st.amortUsdtL < 0.0)
        assertTrue("банк понёс ту же правду", st.realizedPnl < 0.0)
        assertFalse("кулдаун час — второй ломтик молчит",
            e.amortizeFossil(IhgLegSide.LONG, 96.3, t0 + 3000, "тест"))
    }

    @Test
    fun `ядро - амортизация молчит без фоссила и против окна`() {
        val e = simEngine()
        e.restoreState(Ihg2State(id = "r318", lastPrice = 100.0,
            legs = listOf(longLeg(1, 100.0, 1.0)), cycleIdL = 1, cOpenMsL = t0))
        e.updateContext(15.0, 1.0, 0.0, 0L, 0, atrDayFrac = 0.01)
        e.setCandles1m((0 until 60).map { bar(it, 96.5, 95.5) })
        e.onPrice(96.3, t0 + 1000)
        // средняя 100 дальше 2% — фоссил есть; но цена у ЛОУ окна — лонг не режем
        e.onPrice(95.6, t0 + 2000)
        assertFalse("против окна молчим",
            e.amortizeFossil(IhgLegSide.LONG, 95.6, t0 + 3000, "тест"))
        // без фоссила (цена рядом со средней) — молчим
        val e2 = simEngine("r318b")
        e2.restoreState(Ihg2State(id = "r318b", lastPrice = 100.0,
            legs = listOf(longLeg(1, 100.0, 1.0)), cycleIdL = 1, cOpenMsL = t0))
        e2.updateContext(15.0, 1.0, 0.0, 0L, 0, atrDayFrac = 0.01)
        e2.setCandles1m((0 until 60).map { bar(it, 100.5, 99.5) })
        e2.onPrice(100.3, t0 + 1000)
        assertFalse("без фоссила амортизации нет",
            e2.amortizeFossil(IhgLegSide.LONG, 100.3, t0 + 2000, "тест"))
    }

    @Test
    fun `ядро - exit цель недосягаема не выставляется, досягаема выставляется`() {
        val e = simEngine()
        e.restoreState(Ihg2State(id = "r318", lastPrice = 96.0, exitModeL = true,
            legs = listOf(longLeg(1, 100.0, 1.0)), cycleIdL = 1, cOpenMsL = t0))
        e.updateContext(15.0, 1.0, 0.0, 0L, 0, atrDayFrac = 0.01)
        e.activate()
        e.onPrice(96.0, t0 + 1000)   // безубыток 4% > 1.5 дневных ATR — цель пуста
        assertEquals("недосягаемый exit-тейк не выставляется", 0.0, e.state.value.tpL, 1e-12)
        val e2 = simEngine("r318c")
        e2.restoreState(Ihg2State(id = "r318c", lastPrice = 98.8, exitModeL = true,
            legs = listOf(longLeg(1, 100.0, 1.0)), cycleIdL = 1, cOpenMsL = t0))
        e2.updateContext(15.0, 1.0, 0.0, 0L, 0, atrDayFrac = 0.01)
        e2.activate()
        e2.onPrice(98.8, t0 + 1000)  // безубыток 1.2% — досягаем
        assertEquals("досягаемый exit-тейк у экономического пола",
            100.0 * 1.003, e2.state.value.tpL, 1e-9)
    }

    @Test
    fun `ядро - тейк по трендовой ноге вооружает антифоссил блок контр стороны`() {
        val e = simEngine()
        e.restoreState(Ihg2State(id = "r318", lastPrice = 100.5, tpL = 100.5,
            legs = listOf(longLeg(1, 100.0, 1.0)), cycleIdL = 1, cOpenMsL = t0))
        e.updateContext(15.0, 1.0, 0.0, 0L, 1)   // быстрый тренд ВВЕРХ
        e.activate()
        e.onPrice(100.6, t0 + 1000)   // тейк ЛОНГ исполняется
        val st = e.state.value
        assertEquals("круг закрыт", 1, st.cyclesClosedL)
        assertTrue("блок рестарта ШОРТ вооружён", st.reentryBlockUntilS > t0)
        assertEquals("причина — восходящая нога", 1, st.reentryBlockDirS)
        assertEquals("сторона тейка блоком не накрыта", 0L, st.reentryBlockUntilL)
    }

    @Test
    fun `ядро - тейк против тренда блок не вооружает`() {
        val e = simEngine()
        e.restoreState(Ihg2State(id = "r318", lastPrice = 100.5, tpL = 100.5,
            legs = listOf(longLeg(1, 100.0, 1.0)), cycleIdL = 1, cOpenMsL = t0))
        e.updateContext(15.0, 1.0, 0.0, 0L, -1)  // тренд ВНИЗ — отскок, не нога
        e.activate()
        e.onPrice(100.6, t0 + 1000)
        val st = e.state.value
        assertEquals("круг закрыт", 1, st.cyclesClosedL)
        assertEquals("блока нет — рестарт свободен", 0L, st.reentryBlockUntilS)
    }

    // ── Ядро: те же гейты действуют на полное решение мозга ─────────────

    @Test
    fun `ядро - антифоссил гейт закрывает рестарт и растворяется с трендом`() {
        val blocked = simEngine()
        assertTrue(blocked.restoreState(Ihg2State(id = "r318", lastPrice = 100.0,
            reentryBlockUntilS = t0 + Ihg2Policy.REENTRY_BLOCK_MS,
            reentryBlockDirS = 1, trendDir = 1)))
        blocked.activate()
        ihg2Approve(blocked, listOf(ihg2TestDecision(IhgLegSide.SHORT, t0, 101.0)), t0)
        blocked.onPrice(100.0, t0 + 1)
        assertTrue(blocked.state.value.legs.isEmpty())

        val free = simEngine("r318free")
        assertTrue(free.restoreState(Ihg2State(id = "r318free", lastPrice = 100.0,
            reentryBlockUntilS = t0 + Ihg2Policy.REENTRY_BLOCK_MS,
            reentryBlockDirS = 1, trendDir = -1, htfDir = -1)))
        free.activate()
        ihg2Approve(free, listOf(ihg2TestDecision(IhgLegSide.SHORT, t0, 101.0)), t0)
        free.onPrice(100.0, t0 + 1)
        assertTrue(free.state.value.legs.any { it.status == Ihg2LegStatus.PLACED })
    }

    @Test
    fun `ядро - нетто-кап Решения 2 - рост перекоса закрыт, сворачивание разрешено`() {
        // cap = 0.5 × 10000 × 10 = 50000; заполненный ЛОНГ 600×100 = 60000 ≥ cap
        val e = simEngine()
        assertTrue(e.restoreState(Ihg2State(id = "r318", lastPrice = 100.0,
            legs = listOf(longLeg(1, 100.0, 600.0)), cycleIdL = 1, cOpenMsL = t0)))
        e.activate()
        // рост нетто: новый ЛОНГ закрыт
        ihg2Approve(e, listOf(ihg2TestDecision(IhgLegSide.LONG, t0, 99.0, riskQty = 2.0)), t0)
        e.onPrice(100.0, t0 + 1)
        assertTrue("нетто у капа: новый ЛОНГ закрыт", e.state.value.legs.none {
            it.side == IhgLegSide.LONG && it.status == Ihg2LegStatus.PLACED })
        // сворачивание перекоса хеджем разрешено даже у капа: нога против знака
        // нетто |60000| уменьшает перекос и капом не блокируется (Решение 2)
        ihg2Approve(e, listOf(ihg2TestDecision(IhgLegSide.SHORT, t0 + 2, 101.0, riskQty = 2.0)), t0 + 2)
        e.onPrice(100.0, t0 + 3)
        assertTrue("хедж против перекоса у капа разрешён", e.state.value.legs.any {
            it.side == IhgLegSide.SHORT && it.status == Ihg2LegStatus.PLACED })
        assertEquals("старый ЛОНГ не удалён", 600.0, e.state.value.qtyL, 1e-9)
    }

    @Test
    fun `ядро - против знака перекоса ниже капа нога разрешена - замена дисбаланса`() {
        // Тот же сценарий, что у бывшего imbalanceBlocked: ШОРТ 0.5×100 = 50,
        // новый ЛОНГ ~200. По СТАРОЙ доктрине «тяжёлая сторона» блокировалась;
        // по Решению 2 нетто (−50) далеко от капа (50000), а ЛОНГ идёт ПРОТИВ
        // знака перекоса — сворачивает его, а не растит.
        val e = simEngine()
        assertTrue(e.restoreState(Ihg2State(id = "r318", lastPrice = 100.0,
            legs = listOf(shortLeg(2, 100.0, 0.5)), cycleIdS = 1, cOpenMsS = t0)))
        e.activate()
        ihg2Approve(e, listOf(ihg2TestDecision(IhgLegSide.LONG, t0, 99.0, riskQty = 2.0)), t0)
        e.onPrice(100.0, t0 + 1)
        assertTrue("хедж против перекоса ниже капа разрешён", e.state.value.legs.any {
            it.side == IhgLegSide.LONG && it.status == Ihg2LegStatus.PLACED })
        assertEquals("старый ШОРТ не удалён", 0.5, e.state.value.qtyS, 1e-9)
    }

    // ── Снимок контура фоссилов (R364: метрики замка удалены из ядра) ──

    @Test
    fun `снимок - поля контура фоссилов переживают круг, легаси отвергнут`() {
        val st = Ihg2State(id = "r318", fossilL = true, fossilS = true,
            atrDayFrac = 0.0123, reentryBlockUntilS = 123456L, reentryBlockDirS = 1,
            fossilsBornL = 2, fossilsBornS = 1, amortCountL = 3,
            amortUsdtL = -12.5)
        val back = ihg2StateFromJson(ihg2StateToJson(st, t0))!!
        assertTrue(back.fossilL); assertTrue(back.fossilS)
        assertEquals(0.0123, back.atrDayFrac, 1e-12)
        assertEquals(123456L, back.reentryBlockUntilS)
        assertEquals(1, back.reentryBlockDirS)
        assertEquals(2, back.fossilsBornL); assertEquals(1, back.fossilsBornS)
        assertEquals(3, back.amortCountL)
        assertEquals(-12.5, back.amortUsdtL, 1e-12)
        // R364: легаси-снимок без версии схемы жёстко отвергается
        assertTrue(ihg2StateFromJson(JSONObject().put("id", "r318").toString()) == null)
    }
}
