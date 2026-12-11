package com.cryptobot.app

import com.cryptobot.app.data.Candle
import com.cryptobot.app.engine.*
import org.junit.Assert.*
import org.junit.Test

/**
 * Регрессия R310 (7.12.79/vc328) — четыре корня одним прогоном:
 *
 *  Б) СТРАЖ ЛОВУШКИ: якорь пустой стороны не встаёт за уровень свипа
 *     (крыша ЛОНГ / пол ШОРТ от радара, отступ в один шаг сетки), TTL 10 мин.
 *  В) ГЛАЗА НЕЙРОСЕТИ: кольцо баров 1м в ядре (идемпотентно, перерисовка
 *     хвоста, ринг 180); радар ловит манипуляцию МГНОВЕННО по фитилю+объёму
 *     закрытого бара — без 6-минутного лага подтверждения возврата.
 *  Г) ВЫЧИСЛЕННАЯ ДОЗА: объём усреднения из уравнения средней (не ступени
 *     ноги), цель — TP в зоне досягаемости ≤0.8×ATR1h; антимартингейл:
 *     ≤2 доз на корзину, ≤×4 базовой ноги, маржинальные крышки; полудоза,
 *     не доводящая TP до зоны, отклоняется целиком.
 *  (А) виртуальное эквити — покрыто менеджером (SimVirtEquity), здесь не дублируется.
 */
class Ihg2R310Test {

    private val t0 = 1_791_600_000_000L

    private fun engine(
        adx: Double = 15.0,
        trendDir: Int = 0,
        events: MutableList<String> = mutableListOf(),
        cfg: IhgConfig = IhgConfig(id = "r10", symbol = "TESTUSDT",
            leverage = 10, paperEquityUsdt = 1000.0,
            autoLegSizing = false, legMarginUsdt = 10.0),
    ): Ihg2Engine {
        val e = Ihg2Engine(cfg) { events.add(it) }
        e.updateContext(adx, 1.0, 0.0, 0L, trendDir)   // шаг сетки 0.5×1.0% = 0.5%
        return e
    }

    private fun flatBar(i: Int, vol: Double = if (i % 2 == 0) 900.0 else 1100.0) =
        Candle(t0 + i * 60_000L, 100.0, 100.2, 99.8, 100.0, vol)

    // ═══ Г. Математика дозы: точный объём из уравнения средней ═══

    @Test
    fun `доза лонга - объём доводит среднюю до зоны досягаемости`() {
        val p = Ihg2Dose.plan(isLong = true, qty0 = 10.0, avg0 = 100.0, price = 98.0,
            dist = 0.005, atr1hAbs = 2.0, equity = 10_000.0, sideMarginCapPct = 15.0,
            usedSideMargin = 0.0, mirrorFree = 0.0, lev = 10)
        assertNotNull("доза допустима", p)
        p!!
        val reach = minOf(0.8 * 2.0, 0.012 * 98.0)
        val expTp = 98.0 + reach
        val expAvg = expTp / 1.005
        assertEquals("TP — ближайшая досягаемая точка", expTp, p.targetTp, 1e-6)
        assertEquals("средняя из уравнения TP ядра", expAvg, p.targetAvg, 1e-6)
        // самосогласованность: средняя корзины после доливания == цели
        val avgN = (10.0 * 100.0 + p.qty * 98.0) / (10.0 + p.qty)
        assertEquals(avgN, p.targetAvg, 1e-6)
        // досягаемость факта: TP не дальше зоны
        assertTrue(p.targetTp - 98.0 <= reach * 1.000_001)
    }

    @Test
    fun `доза шорта - зеркальная геометрия`() {
        val p = Ihg2Dose.plan(isLong = false, qty0 = 10.0, avg0 = 100.0, price = 102.0,
            dist = 0.005, atr1hAbs = 2.0, equity = 10_000.0, sideMarginCapPct = 15.0,
            usedSideMargin = 0.0, mirrorFree = 0.0, lev = 10)
        assertNotNull(p); p!!
        val reach = minOf(0.8 * 2.0, 0.012 * 102.0)
        assertEquals(102.0 - reach, p.targetTp, 1e-6)
        assertEquals((102.0 - reach) / 0.995, p.targetAvg, 1e-6)
        val avgN = (10.0 * 100.0 + p.qty * 102.0) / (10.0 + p.qty)
        assertEquals(avgN, p.targetAvg, 1e-6)
    }

    @Test
    fun `доза отклоняется - корзина не под водой, цель недостижима, маржи нет`() {
        // корзина лонга в плюсе (цена выше средней) — усреднять нечего
        assertNull(Ihg2Dose.plan(true, 10.0, 100.0, 101.0, 0.005, 2.0,
            10_000.0, 15.0, 0.0, 0.0, 10))
        // требуемая средняя ниже текущей цены — доливанием по 95 недостижима
        assertNull(Ihg2Dose.plan(true, 10.0, 100.0, 95.0, 0.005, 0.5,
            10_000.0, 15.0, 0.0, 0.0, 10))
        // лимит маржи стороны исчерпан — комнаты нет
        assertNull(Ihg2Dose.plan(true, 10.0, 100.0, 98.0, 0.005, 2.0,
            10_000.0, 15.0, 1_500.0, 0.0, 10))
    }

    @Test
    fun `полудоза отклоняется - усечение по крышке не доводит TP до зоны`() {
        // глубоко под водой (5%): расчётная доза 6.6× корзины, крышка ×2
        // усечёт — TP остаётся вне досягаемости, отказ целиком
        assertNull(Ihg2Dose.plan(true, 10.0, 100.0, 95.0, 0.005, 2.0,
            10_000.0, 15.0, 0.0, 0.0, 10))
    }

    // ═══ Г. Ядро: автономная доза запрещена, legacy сохраняется ═══

    @Test
    fun `ядро - applyDose не доливает и не двигает живую legacy корзину`() {
        val e = engine()
        val leg = Ihg2Leg(id = 1, side = IhgLegSide.LONG, status = Ihg2LegStatus.FILLED,
            limitPrice = 100.0, fillPrice = 100.0, qty = 1.0, filledMs = t0)
        assertTrue(e.restoreState(Ihg2State(id = "r10", legs = listOf(leg), lastPrice = 98.0)))
        val before = e.state.value.legs.map { it.copy() }
        assertFalse(e.applyDose(IhgLegSide.LONG, 1.0, 98.0, t0 + 2_000, "тест"))
        assertFalse(e.applyDose(IhgLegSide.LONG, 1.0, 97.0, t0 + 31 * 60_000L, "и позже"))
        assertFalse(e.applyDose(IhgLegSide.SHORT, 1.0, 101.0, t0 + 3_000, "пустая сторона"))
        assertEquals(before, e.state.value.legs)
        assertEquals(0, e.state.value.dosesL)
    }

    @Test
    fun `ядро - старый бюджет доз переживает снимок без права на новую дозу`() {
        val e = engine()
        val leg = Ihg2Leg(id = 1, side = IhgLegSide.LONG, status = Ihg2LegStatus.FILLED,
            limitPrice = 100.0, fillPrice = 100.0, qty = 1.0, filledMs = t0)
        assertTrue(e.restoreState(Ihg2State(id = "r10", legs = listOf(leg),
            dosesL = 2, lastDoseMsL = t0)))
        val json = ihg2StateToJson(e.exportState(), t0 + 3_000)
        val back = ihg2StateFromJson(json)!!
        assertEquals(2, back.dosesL)
        assertEquals(0, back.dosesS)
        assertFalse(e.applyDose(IhgLegSide.LONG, 1.0, 98.0, t0 + 3_600_000L, "обход"))
        assertEquals(2, e.state.value.dosesL)
        assertEquals(1, e.state.value.cLegsL)
    }

    // ═══ Б. Страж ловушки как risk rail решения мозга ═══

    @Test
    fun `страж - одобренный лонг выше крыши не выставляется`() {
        val e = engine()
        e.activate()
        ihg2Approve(e, listOf(ihg2TestDecision(IhgLegSide.LONG, t0, 99.0)), t0)
        e.setTrapGuard(capL = 98.0, floorS = 0.0, nowMs = t0)
        e.onPrice(100.0, t0 + 1_000)
        assertTrue(e.state.value.legs.isEmpty())
        e.setTrapGuard(capL = 0.0, floorS = 0.0, nowMs = t0 + 2_000)
        e.onPrice(100.0, t0 + 2_000)
        assertTrue("снятие стража не подменяет решение мозга: план ещё жив",
            e.state.value.legs.any { it.status == Ihg2LegStatus.PLACED })
    }

    @Test
    fun `страж - протухание по TTL снова допускает ещё живое решение`() {
        val e = engine()
        e.activate()
        val decision = ihg2TestDecision(IhgLegSide.LONG, t0, 99.0,
            ttlMs = 20 * 60_000L)
        ihg2Approve(e, listOf(decision), t0)
        e.setTrapGuard(capL = 98.0, floorS = 0.0, nowMs = t0)
        e.onPrice(100.0, t0 + 1_000)
        assertTrue(e.state.value.legs.isEmpty())
        // Мозг обновляет аренду того же ещё живого решения; само ядро fallback не включает.
        ihg2Approve(e, listOf(decision), t0 + 11 * 60_000L)
        e.onPrice(100.0, t0 + 11 * 60_000L)
        assertTrue(e.state.value.legs.any { it.status == Ihg2LegStatus.PLACED })
    }

    // ═══ В. Свечные глаза ядра ═══

    @Test
    fun `ядро - кольцо свечей идемпотентно, хвост перерисовывается, ринг 180`() {
        val e = engine()
        val bars = (0 until 60).map { flatBar(it) }
        e.setCandles1m(bars)
        assertEquals(60, e.state.value.chartCandles.size)
        // повтор той же ленты: размер не растёт, хвост перерисован
        val bars2 = bars.dropLast(1) + bars.last().copy(close = 101.0)
        e.setCandles1m(bars2)
        assertEquals(60, e.state.value.chartCandles.size)
        assertEquals(101.0, e.state.value.chartCandles.last().close, 1e-9)
        // новый бар — добавляется
        e.setCandles1m(bars2 + flatBar(60))
        assertEquals(61, e.state.value.chartCandles.size)
        // ринг 180
        e.setCandles1m((0 until 200).map { flatBar(it) })
        assertEquals(Ihg2Engine.CANDLE_RING, e.state.value.chartCandles.size)
    }

    // ═══ В/Б. Радар: мгновенная ловушка по фитилю и объёму ═══

    @Test
    fun `радар - пин-бар на всплеске объёма даёт предвестник без лага возврата`() {
        val r = IhgRadar("TESTUSDT")
        val trap = Candle(t0 + 70 * 60_000L, 100.0, 101.5, 99.7, 99.9, 20_000.0)
        val after = Candle(t0 + 71 * 60_000L, 99.9, 100.1, 99.6, 99.8, 950.0)
        r.feedCandles((0 until 70).map { flatBar(it) } + trap + after)
        val now = t0 + 72 * 60_000L
        assertEquals("свип вверх — предвестник ВНИЗ мгновенно", -1,
            r.manipPrecursor(now, IhgRadar.MANIP_WINDOW_MIN * 60_000L))
        assertEquals("крыша якоря — опорный уровень свинга", 100.2, r.trapCapLong(now), 1e-6)
        assertEquals("пола для шорта нет", 0.0, r.trapFloorShort(now), 1e-9)
    }

    @Test
    fun `радар - молот снизу симметрично, без всплеска объёма ловушки нет`() {
        val r = IhgRadar("TESTUSDT")
        val hammer = Candle(t0 + 70 * 60_000L, 100.0, 100.3, 98.5, 100.1, 20_000.0)
        val after = Candle(t0 + 71 * 60_000L, 100.1, 100.2, 99.9, 100.0, 950.0)
        r.feedCandles((0 until 70).map { flatBar(it) } + hammer + after)
        val now = t0 + 72 * 60_000L
        assertEquals(1, r.manipPrecursor(now, IhgRadar.MANIP_WINDOW_MIN * 60_000L))
        assertEquals(99.8, r.trapFloorShort(now), 1e-6)

        val q = IhgRadar("TESTUSDT")
        val quiet = Candle(t0 + 70 * 60_000L, 100.0, 101.5, 99.7, 99.9, 1_000.0)
        q.feedCandles((0 until 70).map { flatBar(it) } + quiet + after)
        assertEquals("без всплеска объёма — молчим (fail-closed)", 0,
            q.manipPrecursor(now, IhgRadar.MANIP_WINDOW_MIN * 60_000L))
    }

    // ═══ Г. Нейросеть: ни один контекст не возрождает автономную дозу ═══

    @Test
    fun `мозг - зависшая корзина не порождает ApplyDose`() {
        val cfg = IhgConfig(id = "r10", symbol = "TESTUSDT")
        val base = Ihg2State(id = "r10", mirrorEquity = 1000.0,
            floatL = -50.0, cOpenMsL = t0, trendDir = 1)
        val now = t0 + 7 * 3_600_000L
        val variants = listOf(base, base.copy(dosesL = 3), base.copy(trendDir = 0),
            base.copy(floatS = -20.0, cOpenMsS = t0))
        for (st in variants) {
            val cmds = Ihg2Brain(cfg).evaluate(st, 0, 0, now)
            assertTrue(cmds.none { it is Ihg2Cmd.ApplyDose })
            assertTrue(cmds.filterIsInstance<Ihg2Cmd.SetLadder>().all { it.levels.isEmpty() })
        }
        assertTrue(Ihg2Brain(cfg).evaluate(base, 0, -1, now).none { it is Ihg2Cmd.ApplyDose })
    }

    @Test
    fun `ядро - команда дозы через applyBrain безопасна (перехват менеджером)`() {
        val e = engine()
        e.activate()
        e.onPrice(100.0, t0)
        e.applyBrain(listOf(Ihg2Cmd.ApplyDose(IhgLegSide.LONG, "тест")), t0 + 1_000)
        assertEquals("ядро само ничего не доливает", 0, e.state.value.cLegsL)
        assertEquals(0, e.state.value.dosesL)
    }
}
