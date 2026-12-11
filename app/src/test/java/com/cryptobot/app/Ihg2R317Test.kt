package com.cryptobot.app

import com.cryptobot.app.engine.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/**
 * Регрессия R317 (7.12.86/vc335) «КУПОЛ».
 *
 *  Диагноз из кода: портфельный анти-замок R257 существовал только как
 *  справка для мастера создания бота — боем никто не управлял, десять
 *  ботов законно набирали до 150% эквити в одном направлении (боевой срез
 *  08.10: все зависшие корзины лонговые); живой TP на бирже реквотился
 *  только по дрейфу цены — после дозы ордер навсегда оставался со старым
 *  объёмом, а любой филл -P закрывал корзину целиком даже при частичном
 *  исполнении (рассинхрон с биржей).
 *  Решение: А — портфельный купол как чистая функция дефицита каждый такт
 *  (ВЕТЕР тормозит, ШТОРМ закрывает направление, УРАГАН закрывает всё —
 *  только для НОВЫХ циклов; лечение живых корзин вне власти купола),
 *  Б — реквот TP по объёму + честный частичный филл + самолечение памяти
 *  выставленного после рестарта.
 */
class Ihg2R317Test {

    private val t0 = 1_791_600_000_000L

    private fun liveEngine(): Ihg2Engine {
        val e = Ihg2Engine(IhgConfig(id = "r317", symbol = "LCHUSDT", leverage = 10,
            paperEquityUsdt = 10000.0, paperMode = false)) { }
        e.updateContext(15.0, 1.0, 0.0, 0L, 0)
        e.activate()
        return e
    }

    private fun brain(id: String = "b317") = Ihg2Brain(IhgConfig(id = id, symbol = "LCHUSDT"))

    private fun longLeg(id: Long, price: Double = 100.0, qty: Double = 1.0) = Ihg2Leg(
        id = id, side = IhgLegSide.LONG, status = Ihg2LegStatus.FILLED,
        limitPrice = price, qty = qty, fillPrice = price, filledMs = t0, cycleId = 1)

    private fun ladderLevels(cmds: List<Ihg2Cmd>, side: IhgLegSide) =
        cmds.filterIsInstance<Ihg2Cmd.SetLadder>().first { it.side == side }

    // ── А. Чистая функция купола ────────────────────────────────────────

    @Test
    fun `купол - уровни по порогам дефицита, без эквити штиль`() {
        val eq = 1000.0
        assertEquals(0 to 0, Ihg2Dome.assess(149.0, 0.0, eq))          // <15% — штиль
        assertEquals(1 to 1, Ihg2Dome.assess(150.0, 0.0, eq))          // 15% лонги — ВЕТЕР
        assertEquals(1 to -1, Ihg2Dome.assess(100.0, 200.0, eq))       // шорты хуже — ВЕТЕР по шортам
        assertEquals(2 to 1, Ihg2Dome.assess(300.0, 0.0, eq))          // 30% — ШТОРМ по лонгам
        assertEquals(2 to -1, Ihg2Dome.assess(0.0, 350.0, eq))         // ШТОРМ по шортам
        assertEquals(3 to -1, Ihg2Dome.assess(200.0, 250.0, eq))       // сумма 45% — УРАГАН
        assertEquals(0 to 0, Ihg2Dome.assess(500.0, 500.0, 0.0))       // нет эквити — нет купола
        assertEquals("названия для журнала", "УРАГАН", Ihg2Dome.levelName(3))
    }

    // ── А. Купол ограничивает решения мозга, не механические слоты ────────

    @Test
    fun `мозг - ШТОРМ закрывает новые решения перегруженного направления`() {
        val cfg = IhgConfig(id = "b317", symbol = "LCHUSDT", paperEquityUsdt = 10000.0)
        val longState = ihg2RangeState(t0).copy(id = "b317", domeLevel = 2, domeDir = 1)
        assertNull("ЛОНГ под ШТОРМОМ отклонён", Ihg2EntryCore.buildDecision(
            longState, cfg, IhgLegSide.LONG, Ihg2Regime.RANGE, null, 0, t0))
        val shortState = ihg2RangeState(t0, IhgLegSide.SHORT)
            .copy(id = "b317", domeLevel = 2, domeDir = 1)
        assertNotNull("неперегруженный ШОРТ сохраняет право на полный план",
            Ihg2EntryCore.buildDecision(shortState, cfg, IhgLegSide.SHORT,
                Ihg2Regime.RANGE, null, 0, t0))
    }

    @Test
    fun `мозг - УРАГАН закрывает новые решения обеих сторон`() {
        val cfg = IhgConfig(id = "b317", symbol = "LCHUSDT", paperEquityUsdt = 10000.0)
        for (side in IhgLegSide.entries) {
            val st = ihg2RangeState(t0, side).copy(id = "b317", domeLevel = 3, domeDir = -1)
            assertNull(Ihg2EntryCore.buildDecision(st, cfg, side,
                Ihg2Regime.RANGE, null, 0, t0))
        }
    }

    @Test
    fun `мозг - живая корзина не получает новую дозу даже вне перегруженной стороны`() {
        val cfg = IhgConfig(id = "b317", symbol = "LCHUSDT", paperEquityUsdt = 10000.0)
        val st = ihg2RangeState(t0).copy(id = "b317", domeLevel = 2, domeDir = -1,
            legs = listOf(longLeg(1, 100.0, 1.0)), cycleIdL = 1, cOpenMsL = t0)
        assertNull("filled-корзина обслуживается выходами, а не новым EntryDecision",
            Ihg2EntryCore.buildDecision(st, cfg, IhgLegSide.LONG,
                Ihg2Regime.RANGE, null, 0, t0))
    }

    @Test
    fun `мозг - ВЕТЕР половинит риск только перегруженного направления`() {
        val cfg = IhgConfig(id = "b317", symbol = "LCHUSDT", paperEquityUsdt = 10000.0)
        val baseL = ihg2RangeState(t0).copy(id = "b317")
        val calm = Ihg2EntryCore.buildDecision(baseL, cfg, IhgLegSide.LONG,
            Ihg2Regime.RANGE, null, 0, t0)
        assertNotNull("в штиль RANGE-план возможен", calm)
        val windy = Ihg2EntryCore.buildDecision(baseL.copy(domeLevel = 1, domeDir = 1),
            cfg, IhgLegSide.LONG, Ihg2Regime.RANGE, null, 0, t0)
        assertNotNull("ВЕТЕР уменьшает риск, а не подменяет план", windy)
        assertEquals(calm!!.riskQty * 0.5, windy!!.riskQty, 1e-9)

        val baseS = ihg2RangeState(t0, IhgLegSide.SHORT).copy(id = "b317")
        val calmS = Ihg2EntryCore.buildDecision(baseS, cfg, IhgLegSide.SHORT,
            Ihg2Regime.RANGE, null, 0, t0)
        val windyS = Ihg2EntryCore.buildDecision(baseS.copy(domeLevel = 1, domeDir = 1),
            cfg, IhgLegSide.SHORT, Ihg2Regime.RANGE, null, 0, t0)
        assertNotNull(calmS); assertNotNull(windyS)
        assertEquals("неперегруженная сторона не урезана", calmS!!.riskQty,
            windyS!!.riskQty, 1e-9)
    }

    // ── Б. Консистентность TP по объёму ─────────────────────────────────

    @Test
    fun `ядро - TP реквотится при смене объёма корзины без дрейфа цены`() {
        val e = liveEngine()
        assertTrue(e.restoreState(Ihg2State(id = "r317", legs = listOf(longLeg(1, 100.0, 1.0)),
            equity0 = 10000.0, seq = 1, cycleIdL = 1, cOpenMsL = t0, lastPrice = 100.0,
            tpL = 100.5)))
        e.onPrice(100.0, t0 + 1)
        val tp1 = e.drainActions().filterIsInstance<Ihg2Action.PlaceTp>().last()
        assertEquals(1.0, tp1.qty, 1e-9)
        // корзина выросла вдвое при ТОЙ ЖЕ средней (доза исполнена биржей):
        // цель по цене не двигается — раньше ордер навсегда оставался старым
        val link = e.state.value.tpLinkL
        assertTrue(e.restoreState(Ihg2State(id = "r317",
            legs = listOf(longLeg(1, 100.0, 1.0), longLeg(2, 100.0, 1.0)),
            equity0 = 10000.0, seq = 2, cycleIdL = 1, cOpenMsL = t0,
            lastPrice = 100.0, tpL = 100.5, tpLinkL = link)))
        e.onPrice(100.0, t0 + 2)
        val tp2 = e.drainActions().filterIsInstance<Ihg2Action.PlaceTp>().lastOrNull()
        assertNotNull("реквот по объёму", tp2)
        assertEquals(2.0, tp2!!.qty, 1e-9)
        assertEquals("цена цели не изменилась — сработала сверка объёма", tp1.price, tp2.price, 1e-9)
    }

    @Test
    fun `ядро - частичный филл TP реализует срез, корзина живёт`() {
        val e = liveEngine()
        assertTrue(e.restoreState(Ihg2State(id = "r317",
            legs = listOf(longLeg(1, 100.0, 1.0), longLeg(2, 100.0, 1.0)),
            equity0 = 10000.0, seq = 2, cycleIdL = 1, cOpenMsL = t0, lastPrice = 100.0,
            tpL = 100.5)))
        e.onPrice(100.0, t0 + 1)
        val tp = e.drainActions().filterIsInstance<Ihg2Action.PlaceTp>().last()
        assertEquals(2.0, tp.qty, 1e-9)
        // биржа исполнила половину TP (лимитник взял часть, цена ушла)
        e.onLiveFill(tp.linkId, tp.price, 1.0, 0.001, t0 + 2, "exP")
        val st = e.state.value
        val f = st.legs.filter { it.side == IhgLegSide.LONG && it.status == Ihg2LegStatus.FILLED }
        assertTrue("корзина ЖИВЁТ после частичного тейка", f.isNotEmpty())
        assertEquals("остаток pro-rata", 1.0, f.sumOf { it.qty }, 1e-9)
        assertEquals("цикл не закрыт", 1, st.cycleIdL)
        assertTrue("плюс среза реализован честно", st.realizedPnl > 0)
        assertTrue("ордер с остатком жив — ссылки на месте", st.tpLinkL.isNotEmpty())
    }

    @Test
    fun `ядро - полный филл TP закрывает корзину как раньше`() {
        val e = liveEngine()
        assertTrue(e.restoreState(Ihg2State(id = "r317",
            legs = listOf(longLeg(1, 100.0, 1.0), longLeg(2, 100.0, 1.0)),
            equity0 = 10000.0, seq = 2, cycleIdL = 1, cOpenMsL = t0, lastPrice = 100.0,
            tpL = 100.5)))
        e.onPrice(100.0, t0 + 1)
        val tp = e.drainActions().filterIsInstance<Ihg2Action.PlaceTp>().last()
        e.onLiveFill(tp.linkId, tp.price, 2.0, 0.002, t0 + 2, "exF")
        val st = e.state.value
        assertTrue("корзина закрыта целиком", st.legs.none {
            it.side == IhgLegSide.LONG && it.status == Ihg2LegStatus.FILLED })
        assertEquals("цикл сброшен", 0L, st.cOpenMsL)
        assertEquals("ссылка TP очищена", "", st.tpLinkL)
        assertTrue("плюс реализован", st.realizedPnl > 0)
    }

    @Test
    fun `ядро - память выставленного TP самолечится после рестарта`() {
        val e = liveEngine()
        // снимок знает ссылку и orderId тейка, рантайм-мапы пусты (рестарт)
        assertTrue(e.restoreState(Ihg2State(id = "r317", legs = listOf(longLeg(1, 100.0, 1.0)),
            equity0 = 10000.0, seq = 7, cycleIdL = 1, cOpenMsL = t0, lastPrice = 100.0,
            tpL = 100.5, tpLinkL = "I2-L-P7", tpOrderIdL = "oid-7")))
        e.onPrice(100.0, t0 + 1)
        val acts = e.drainActions()
        assertTrue("старый ордер отозван",
            acts.any { it is Ihg2Action.CancelOid && it.orderId == "oid-7" })
        val tp = acts.filterIsInstance<Ihg2Action.PlaceTp>().lastOrNull()
        assertNotNull("свежий TP выставлен вместо залёгшего", tp)
        assertTrue("новая ссылка", e.state.value.tpLinkL != "I2-L-P7")
    }

    // ── Д. Персист ──────────────────────────────────────────────────────

    @Test
    fun `снимок - купол переживает круговорот, легаси читается штилем`() {
        val st = Ihg2State(id = "r317", domeLevel = 2, domeDir = -1)
        val back = ihg2StateFromJson(ihg2StateToJson(st, nowMs = t0))!!
        assertEquals(2, back.domeLevel); assertEquals(-1, back.domeDir)
        val o = JSONObject(ihg2StateToJson(st, nowMs = t0))
        o.remove("dml"); o.remove("dmd")
        val old = ihg2StateFromJson(o.toString())!!
        assertEquals("старый снимок — штиль, гейт неактивен", 0, old.domeLevel)
        assertEquals(0, old.domeDir)
    }
}
