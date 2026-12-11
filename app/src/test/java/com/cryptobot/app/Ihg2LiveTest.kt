package com.cryptobot.app

import com.cryptobot.app.engine.Ihg2Action
import com.cryptobot.app.engine.Ihg2Cmd
import com.cryptobot.app.engine.IhgConfig
import com.cryptobot.app.engine.Ihg2Engine
import com.cryptobot.app.engine.Ihg2Leg
import com.cryptobot.app.engine.Ihg2LegStatus
import com.cryptobot.app.engine.Ihg2State
import com.cryptobot.app.engine.IhgLegSide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R301: LIVE-исполнение ядра IHG-2 и клампы команд нейросети.
 *  - ядро отдаёт действия менеджеру (PlaceEntry/PlaceTp/CancelOid) и принимает
 *    филлы по orderLinkId со строгим дедупом по execId;
 *  - адопция позиции с биржи (синтез корзины по агрегату стороны);
 *  - клампы полномочий мозга: экономический пол тейка неприкосновенен;
 *  - пауза стороны снимает её висящие входы, чужая сторона не страдает.
 *    (R364: форс-развод ножниц и котёл удалены из ядра вместе с командами.)
 */
class Ihg2LiveTest {

    private val t0 = 1_700_000_000_000L

    private fun live() = Ihg2Engine(IhgConfig(
        id = "lv", symbol = "TESTUSDT", paperMode = false, leverage = 5))
        .also { it.activate() }   // R305: ядро рождается остановленным

    private fun sim() = Ihg2Engine(IhgConfig(
        id = "sm", symbol = "TESTUSDT", paperMode = true, leverage = 5,
        paperEquityUsdt = 1000.0)).also { it.activate() }

    /** Первый тик: якоря к цене, книга выставляется действиями. */
    private fun primed(e: Ihg2Engine, price: Double = 100.0): List<Ihg2Action> {
        ihg2Approve(e, listOf(
            ihg2TestDecision(IhgLegSide.LONG, t0, 99.5,
                regime = com.cryptobot.app.engine.Ihg2Regime.RANGE),
            ihg2TestDecision(IhgLegSide.SHORT, t0, 100.5,
                regime = com.cryptobot.app.engine.Ihg2Regime.RANGE)), t0)
        e.onPrice(price, t0)
        return e.drainActions()
    }

    // ---------- выставление и подтверждения ----------

    @Test
    fun `live первый тик выставляет только одобренные входы действиями PlaceEntry`() {
        val e = live()
        val acts = primed(e)
        val entries = acts.filterIsInstance<Ihg2Action.PlaceEntry>()
        assertTrue(entries.isNotEmpty())
        assertTrue(entries.any { it.side == IhgLegSide.LONG && it.linkId.startsWith("I2-L") })
        assertTrue(entries.any { it.side == IhgLegSide.SHORT && it.linkId.startsWith("I2-S") })
        // СИМ-путь не трогается: действия только для LIVE
        assertEquals(0, e.state.value.cyclesClosedL + e.state.value.cyclesClosedS)
    }

    @Test
    fun `onOrderAck привязывает orderId а stop снимает только висячие входы`() {
        val e = live()
        val entries = primed(e).filterIsInstance<Ihg2Action.PlaceEntry>()
        entries.forEachIndexed { i, a -> e.onOrderAck(a.linkId, "oid$i") }
        assertTrue(e.state.value.legs.all { it.orderId.isNotEmpty() })
        e.stop()
        val cancels = e.drainActions().filterIsInstance<Ihg2Action.CancelOid>()
        assertEquals(entries.size, cancels.size)   // все висячие входы отозваны
        assertFalse(e.state.value.running)
        assertTrue(e.state.value.legs.none { it.status == Ihg2LegStatus.PLACED })
    }

    // ---------- филлы ----------

    @Test
    fun `onLiveFill дедуп по execId учитывает исполнение ровно один раз`() {
        val e = live()
        val entry = primed(e).filterIsInstance<Ihg2Action.PlaceEntry>()
            .first { it.side == IhgLegSide.LONG }
        e.onOrderAck(entry.linkId, "oidL")
        e.onLiveFill(entry.linkId, entry.price, entry.qty, 0.001, t0 + 1_000, "ex1")
        val afterFirst = e.state.value
        assertEquals(1, afterFirst.legs.count {
            it.status == Ihg2LegStatus.FILLED && it.side == IhgLegSide.LONG })
        // повтор того же execId — мимо
        e.onLiveFill(entry.linkId, entry.price, entry.qty, 0.001, t0 + 2_000, "ex1")
        val afterDup = e.state.value
        assertEquals(1, afterDup.legs.count {
            it.status == Ihg2LegStatus.FILLED && it.side == IhgLegSide.LONG })
        assertEquals(afterFirst.cFeesL, afterDup.cFeesL, 1e-9)
    }

    @Test
    fun `исполнение единого TP закрывает корзину и банкует нетто`() {
        val e = live()
        val entry = primed(e).filterIsInstance<Ihg2Action.PlaceEntry>()
            .first { it.side == IhgLegSide.LONG }
        e.onOrderAck(entry.linkId, "oidL")
        e.onLiveFill(entry.linkId, entry.price, entry.qty, 0.001, t0 + 1_000, "ex1")
        // тик ядра: maintainTpsLive выставляет единый TP стороны на биржу
        e.onPrice(entry.price, t0 + 1_500)
        val tp = e.drainActions().filterIsInstance<Ihg2Action.PlaceTp>()
            .firstOrNull { it.side == IhgLegSide.LONG }
        assertTrue(tp != null)
        e.onOrderAck(tp!!.linkId, "oidTpL")
        // цена ушла вверх — TP лонга исполнен с прибылью
        val tpFill = tp.price
        e.onLiveFill(tp.linkId, tpFill, entry.qty, 0.001, t0 + 2_000, "ex2")
        val st = e.state.value
        assertEquals(1, st.cyclesClosedL)
        assertEquals(1, st.cyclesWonL)
        assertTrue(st.realizedPnl > 0.0)
        assertTrue(st.legs.none {
            it.side == IhgLegSide.LONG && it.status == Ihg2LegStatus.FILLED })
        assertEquals(1, st.dayDeals)   // дневной накопитель тоже учёл круг
        assertEquals(1, st.dayWins)
    }

    @Test
    fun `рыночное закрытие стороны по X-ссылке учитывается как выход`() {
        val e = live()
        val entry = primed(e).filterIsInstance<Ihg2Action.PlaceEntry>()
            .first { it.side == IhgLegSide.SHORT }
        e.onOrderAck(entry.linkId, "oidS")
        e.onLiveFill(entry.linkId, entry.price, entry.qty, 0.001, t0 + 1_000, "ex1")
        e.drainActions()
        // парный развод/ручное закрытие: филл рыночного выхода шорта ниже входа = плюс
        e.onLiveFill("I2-S-X1", entry.price * 0.998, entry.qty, 0.002, t0 + 3_000, "ex9")
        val st = e.state.value
        assertEquals(1, st.cyclesClosedS)
        assertTrue(st.cyclesNetS > 0.0)
    }

    // ---------- адопция ----------

    @Test
    fun `адопция синтезирует корзину только в live и только в пустую сторону`() {
        val e = live()
        assertTrue(e.adoptLivePosition(IhgLegSide.LONG, 0.5, 99.0, t0))
        val st = e.state.value
        val leg = st.legs.single()
        assertTrue(leg.adopted)
        assertEquals(Ihg2LegStatus.FILLED, leg.status)
        assertEquals(99.0, leg.fillPrice, 1e-9)
        // корзина жива — повторная адопция той же стороны запрещена
        assertFalse(e.adoptLivePosition(IhgLegSide.LONG, 0.5, 99.0, t0))
        // шорт пуст — адопция разрешена
        assertTrue(e.adoptLivePosition(IhgLegSide.SHORT, 0.4, 101.0, t0))
        // СИМ адопцию не выполняет (там корзина — истина ядра)
        assertFalse(sim().adoptLivePosition(IhgLegSide.LONG, 0.5, 99.0, t0))
    }

    // ---------- клампы нейросети ----------

    @Test
    fun `клампы ядра режут полномочия мозга по коридору конфига`() {
        val e = sim()
        e.applyBrain(listOf(
            Ihg2Cmd.SetStepMul(99.0, "тест"),
            Ihg2Cmd.SetTpMul(0.1, "тест"),      // ниже экономического пола — запрещено
            Ihg2Cmd.SetLegMul(IhgLegSide.LONG, 0.01, "тест"),
        ), t0)
        val st = e.state.value
        assertEquals(1.8, st.brainStepMul, 1e-9)     // brainStepMulMax
        assertEquals(1.0, st.brainTpMul, 1e-9)       // пол неприкосновенен: 1.0
        assertEquals(0.5, st.brainLegMulL, 1e-9)     // brainLegMulMin
        // актов 2: step + leg (tp клампится к 1.0 == текущему значению, акта нет)
        assertEquals(2, st.brainActs)
    }

    @Test
    fun `пауза стороны снимает её висячие входы и не трогает чужую сторону`() {
        val e = live()
        val entries = primed(e).filterIsInstance<Ihg2Action.PlaceEntry>()
        entries.forEachIndexed { i, a -> e.onOrderAck(a.linkId, "oid$i") }
        e.applyBrain(listOf(Ihg2Cmd.PauseSide(IhgLegSide.LONG, true, "тест")), t0)
        val acts = e.drainActions()
        val cancels = acts.filterIsInstance<Ihg2Action.CancelOid>()
        val longEntries = entries.filter { it.side == IhgLegSide.LONG }.size
        assertEquals(longEntries, cancels.size)
        val st = e.state.value
        assertTrue(st.brainPausedL)
        assertFalse(st.brainPausedS)
        assertTrue(st.legs.none { it.side == IhgLegSide.LONG && it.status == Ihg2LegStatus.PLACED })
        assertTrue(st.legs.any { it.side == IhgLegSide.SHORT && it.status == Ihg2LegStatus.PLACED })
    }

    // ---------- персист ядра ----------

    @Test
    fun `экспорт и восстановление состояния сохраняют счётчики и мозг`() {
        val e = sim()
        ihg2Approve(e, listOf(ihg2TestDecision(IhgLegSide.LONG, t0, 99.8)), t0)
        e.onPrice(100.0, t0)
        e.onPrice(99.80, t0 + 1_000)
        e.applyBrain(listOf(Ihg2Cmd.SetStepMul(1.2, "тест")), t0 + 2_000)
        val snap = com.cryptobot.app.engine.ihg2StateToJson(e.state.value)
        val e2 = sim()
        val restored = com.cryptobot.app.engine.ihg2StateFromJson(snap)!!
        assertTrue(e2.restoreState(restored))
        val st = e2.state.value
        assertEquals(e.state.value.qtyL, st.qtyL, 1e-9)
        assertEquals(1.2, st.brainStepMul, 1e-9)
        assertEquals(e.state.value.legs.size, st.legs.size)
    }

    // ---------- R340: единый pending-close контур ----------

    private fun longWithTp(): Triple<Ihg2Engine, Ihg2Action.PlaceEntry, Ihg2Action.PlaceTp> {
        val e = live()
        val entry = primed(e).filterIsInstance<Ihg2Action.PlaceEntry>()
            .first { it.side == IhgLegSide.LONG }
        e.onOrderAck(entry.linkId, "oidL")
        e.onLiveFill(entry.linkId, entry.price, entry.qty, 0.001, t0 + 1_000, "entry-L")
        e.onPrice(entry.price, t0 + 1_500)
        val tp = e.drainActions().filterIsInstance<Ihg2Action.PlaceTp>()
            .first { it.side == IhgLegSide.LONG }
        e.onOrderAck(tp.linkId, "oidTpL")
        return Triple(e, entry, tp)
    }

    @Test
    fun `инвалидация LIVE один выход без нового TP и повтор после отказа`() {
        val (e, entry, _) = longWithTp()
        e.onPrice(97.0, t0 + 2_000)
        val first = e.drainActions()
        val closes = first.filterIsInstance<Ihg2Action.CloseSideMarket>()
            .filter { it.side == IhgLegSide.LONG }
        assertEquals(1, closes.size)
        assertTrue(first.none { it is Ihg2Action.PlaceTp && it.side == IhgLegSide.LONG })
        assertEquals(entry.qty, e.pendingCloseQty(IhgLegSide.LONG,
            closes.single().linkId, entry.qty), 1e-9)
        assertEquals(0.0, e.pendingCloseQty(IhgLegSide.LONG,
            "устаревшая-ссылка", entry.qty), 1e-9)

        e.onPrice(97.0, t0 + 2_500)
        assertTrue(e.drainActions().none {
            it is Ihg2Action.CloseSideMarket && it.side == IhgLegSide.LONG })
        e.onPlaceFailed(closes.single().linkId, "тестовый отказ")
        assertEquals(0.0, e.pendingCloseQty(IhgLegSide.LONG,
            closes.single().linkId, entry.qty), 1e-9)

        e.onPrice(97.0, t0 + 3_000)
        val retry = e.drainActions().filterIsInstance<Ihg2Action.CloseSideMarket>()
            .filter { it.side == IhgLegSide.LONG }
        assertEquals(1, retry.size)
        assertTrue(retry.single().linkId != closes.single().linkId)
    }

    @Test
    fun `поздний полный TP отменяет ожидающую инвалидацию без двойного PnL`() {
        val (e, entry, tp) = longWithTp()
        e.onPrice(97.0, t0 + 2_000)
        val close = e.drainActions().filterIsInstance<Ihg2Action.CloseSideMarket>()
            .single { it.side == IhgLegSide.LONG }
        e.onLiveFill(tp.linkId, tp.price, entry.qty, 0.002, t0 + 2_100, "late-tp-full")
        val afterTp = e.state.value
        assertEquals(1, afterTp.cyclesClosedL)
        assertTrue(afterTp.realizedPnl > 0.0)
        assertEquals(0.0, e.pendingCloseQty(IhgLegSide.LONG, close.linkId, close.qty), 1e-9)

        e.onLiveFill(close.linkId, 97.0, close.qty, 0.002, t0 + 2_200, "late-close-empty")
        assertEquals(afterTp.realizedPnl, e.state.value.realizedPnl, 1e-9)
        assertEquals(1, e.state.value.cyclesClosedL)
    }

    @Test
    fun `частичный TP уменьшает ожидающий market close до фактического остатка`() {
        val (e, entry, tp) = longWithTp()
        e.onPrice(97.0, t0 + 2_000)
        val close = e.drainActions().filterIsInstance<Ihg2Action.CloseSideMarket>()
            .single { it.side == IhgLegSide.LONG }
        val tpQty = entry.qty * 0.4
        e.onLiveFill(tp.linkId, tp.price, tpQty, 0.001, t0 + 2_100, "late-tp-part")
        val remainder = entry.qty - tpQty
        assertEquals(remainder, e.pendingCloseQty(IhgLegSide.LONG,
            close.linkId, close.qty), 1e-9)
        e.onLiveFill(close.linkId, 97.0, remainder, 0.001, t0 + 2_200, "close-remainder")
        assertEquals(0.0, e.state.value.qtyL, 1e-9)
        assertEquals(0.0, e.pendingCloseQty(IhgLegSide.LONG,
            close.linkId, close.qty), 1e-9)
    }

    @Test
    fun `pending инвалидация переживает снапshot и не дублируется после рестарта`() {
        val (e, entry, _) = longWithTp()
        e.onPrice(97.0, t0 + 2_000)
        val close = e.drainActions().filterIsInstance<Ihg2Action.CloseSideMarket>()
            .single { it.side == IhgLegSide.LONG }
        val restored = com.cryptobot.app.engine.ihg2StateFromJson(
            com.cryptobot.app.engine.ihg2StateToJson(e.state.value))!!
        val e2 = live()
        assertTrue(e2.restoreState(restored))
        e2.activate()
        assertEquals(close.linkId, e2.state.value.closeLinkL)
        assertEquals(entry.qty, e2.pendingCloseQty(IhgLegSide.LONG,
            close.linkId, close.qty), 1e-9)
        e2.onPrice(97.0, t0 + 3_000)
        val actions = e2.drainActions()
        assertTrue(actions.none { it is Ihg2Action.CloseSideMarket && it.side == IhgLegSide.LONG })
        assertTrue(actions.none { it is Ihg2Action.PlaceTp && it.side == IhgLegSide.LONG })
    }

}
