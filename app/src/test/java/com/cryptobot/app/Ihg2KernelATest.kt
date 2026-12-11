package com.cryptobot.app

import com.cryptobot.app.engine.IHG2_SNAPSHOT_SCHEMA_VERSION
import com.cryptobot.app.engine.IhgConfig
import com.cryptobot.app.engine.Ihg2Engine
import com.cryptobot.app.engine.Ihg2Leg
import com.cryptobot.app.engine.Ihg2LegStatus
import com.cryptobot.app.engine.Ihg2State
import com.cryptobot.app.engine.IhgLegSide
import com.cryptobot.app.engine.ihg2StateFromJson
import com.cryptobot.app.engine.ihg2StateToJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * IHG2-A «ЯДРО»: чистое бумажное ядро хедж-грида.
 * Детерминизм: всё время — параметры; контекст подаётся явно; уровни решётки
 * вычисляются ТЕМИ ЖЕ выражениями, что в движке (float-совпадение точное).
 * Пути: грид-размещение, исполнения, единый TP корзины с экономическим
 * полом, запись цикла, фандинг (внешний и paper), режимный гейт, персист.
 * (R364: нативные ножницы удалены из ядра вместе со снимком-полями.)
 * Изоляция (урок 47.65): каждый тест — свой движок.
 */
class Ihg2KernelATest {

    private val t0 = 1_700_000_000_000L

    // Уровни решётки при якоре 100 и шаге 0.5% (atrPct = 1.0, stepK = 0.5)
    private val l1 = 100.0 * (1 - 0.005)          // лонг-уровень 1
    private val l2 = 100.0 * (1 - 2 * 0.005)      // лонг-уровень 2
    private val tp1 = l1 * (1 + 0.005)            // TP одной ноги
    // R312: память решётки — исполненный уровень закрыт навсегда, никакого
    // перевооружения на той же цене. Корзина после прохода по двум уровням —
    // ровно ДВЕ ноги: l1 + l2; цена tp3 (выше TP двухногой корзины) закрывает круг
    private val tp3 = ((75.0 * 2) / (75.0 / l1 + 75.0 / l2)) * (1 + 0.005) + 0.05

    private fun engine(
        atrPct: Double = 1.0,
        adx: Double = 15.0,
        events: MutableList<String> = mutableListOf(),
    ): Ihg2Engine {
        val e = Ihg2Engine(IhgConfig(id = "k1", symbol = "TESTUSDT",
            leverage = 5, paperEquityUsdt = 1000.0)) { events.add(it) }
        e.updateContext(adx, atrPct, 0.0, 0L)
        e.activate()   // R305: ядро рождается остановленным, тесты работают с живым
        ihg2Approve(e, listOf(
            ihg2TestDecision(IhgLegSide.LONG, t0, l1, regime = com.cryptobot.app.engine.Ihg2Regime.RANGE,
                targetPrice = tp1),
            ihg2TestDecision(IhgLegSide.SHORT, t0, 100.5,
                regime = com.cryptobot.app.engine.Ihg2Regime.RANGE)), t0)
        return e
    }

    // ── 1. Решётка: контр-импульсные лимиты обеих сторон от якоря ──

    @Test
    fun grid_placesOnlyApprovedDecisionsBothSides() {
        val e = engine()
        e.onPrice(100.0, t0)
        val st = e.state.value
        assertEquals(0.005, st.stepG, 1e-12)
        val placedL = st.legs.filter { it.side == IhgLegSide.LONG && it.status == Ihg2LegStatus.PLACED }
        val placedS = st.legs.filter { it.side == IhgLegSide.SHORT && it.status == Ihg2LegStatus.PLACED }
        assertEquals(1, placedL.size)
        assertEquals(1, placedS.size)
        assertTrue(placedL.all { it.limitPrice < 100.0 })
        assertTrue(placedS.all { it.limitPrice > 100.0 })
        assertEquals(l1, placedL.single().limitPrice, 1e-12)
        assertEquals(75.0 / l1, placedL.single().qty, 1e-9)
        assertTrue(placedL.single().decisionId.isNotEmpty())
        assertTrue(placedS.single().decisionId.isNotEmpty())
    }

    // ── 2. Исполнение + открытие цикла + единый TP с экономическим полом ──

    @Test
    fun fill_opensCycleAndSetsBasketTp() {
        val e = engine()
        e.onPrice(100.0, t0)
        e.onPrice(l1, t0 + 1_000)              // лонг l1 исполнен (точное совпадение уровня)
        val st = e.state.value
        assertEquals(1L, st.cycleIdL)
        assertEquals(1, st.cLegsL)
        assertEquals(tp1, st.tpL, 1e-9)        // TP = средняя × (1 + max(шаг 0.5%, 0.12% пол))
        assertEquals(0.0, st.tpS, 1e-9)
        val leg = st.legs.first { it.status == Ihg2LegStatus.FILLED }
        assertEquals(leg.qty * l1 * 0.0002, leg.feesEntry, 1e-9)
        assertEquals(leg.feesEntry, st.cFeesL, 1e-9)
    }

    // ── 3. Полный TP корзины: банк нетто, честная запись цикла ──

    @Test
    fun basketTp_banksNetAndWritesCycleRecord() {
        val e = engine()
        e.onPrice(100.0, t0)
        e.onPrice(l1, t0 + 1_000)
        e.onPrice(tp1, t0 + 2_000)             // TP лонга
        val st = e.state.value
        assertEquals(1, st.cyclesClosedL)
        assertEquals(0, st.cLegsL)
        assertEquals(0.0, st.tpL, 1e-9)
        val qty = 75.0 / l1
        val gross = (tp1 - l1) * qty
        val fees = qty * l1 * 0.0002 + qty * tp1 * 0.0002
        val expectNet = gross - fees
        assertEquals(expectNet, st.realizedPnl, 1e-6)
        assertEquals(expectNet, st.cyclesNetL, 1e-6)
        assertTrue(expectNet > 0)              // экономический пол: круг плюсовой после издержек
        val rec = st.cycles.first()
        assertEquals(1, rec.legs)
        assertEquals(expectNet, rec.net, 1e-9)
        assertEquals(fees, rec.fees, 1e-9)
        assertEquals(t0 + 1_000, rec.openMs)
        assertEquals(t0 + 2_000, rec.closeMs)
        assertEquals(1000.0 + expectNet, st.equity0 + st.realizedPnl, 1e-9)
    }

    // ── 4. Пиковая боль цикла трекается и попадает в запись ──

    @Test
    fun cycleRecord_carriesMaxFloatingPain_legacyBasket() {
        val e = engine()
        val legs = listOf(
            Ihg2Leg(id = 1, side = IhgLegSide.LONG, status = Ihg2LegStatus.FILLED,
                limitPrice = l1, fillPrice = l1, qty = 75.0 / l1, filledMs = t0, cycleId = 1),
            Ihg2Leg(id = 2, side = IhgLegSide.LONG, status = Ihg2LegStatus.FILLED,
                limitPrice = l2, fillPrice = l2, qty = 75.0 / l2, filledMs = t0 + 1, cycleId = 1))
        assertTrue(e.restoreState(Ihg2State(id = "k1", legs = legs, equity0 = 1000.0,
            cycleIdL = 1, cOpenMsL = t0, lastPrice = l2, seq = 2)))
        e.onPrice(l2, t0 + 2_000)
        assertTrue(e.state.value.cMaxMinusL < 0)
        e.onPrice(tp3, t0 + 3_000)
        val rec = e.state.value.cycles.first()
        assertEquals(2, rec.legs)
        assertTrue(rec.maxFloatMinus < 0)
        assertTrue(rec.net > 0)
    }

    // ── 5. Фандинг: разметка на ноги, идемпотентность окна ──

    @Test
    fun funding_allocatesPerLegAndIsIdempotent() {
        val e = engine()
        e.onPrice(100.0, t0)
        e.onPrice(l1, t0 + 1_000)
        e.onFunding(-0.5, 0.0, t0 + 2_000)
        e.onFunding(-0.5, 0.0, t0 + 2_000)     // дубликат окна — игнор
        e.onFunding(0.2, 0.0, t0 + 3_000)      // новое окно
        val st = e.state.value
        assertEquals(-0.3, st.fundingPaid, 1e-9)
        assertEquals(-0.3, st.cFundingL, 1e-9)
        val leg = st.legs.first { it.status == Ihg2LegStatus.FILLED }
        assertEquals(-0.3, leg.fundingAlloc, 1e-9)   // единственная нога несёт весь фандинг стороны
    }

    // ── 6. Paper-фандинг по ставке снимка: лонг платит при положительной ставке ──

    @Test
    fun paperFunding_chargesByRateOnWindowCross() {
        val e = engine()
        e.updateContext(15.0, 1.0, 0.0001, t0 + 8 * 3_600_000L)   // +0.01%/8ч
        e.onPrice(100.0, t0)
        e.onPrice(l1, t0 + 1_000)              // лонг l1, номинал ровно 75 (qty × цена)
        e.onPrice(l1, t0 + 8 * 3_600_000L)     // пересекли окно фандинга той же ценой
        val st = e.state.value
        assertEquals(-0.0001 * 75.0, st.fundingPaid, 1e-9)   // лонг платит
        assertTrue(st.nextFundingMs > t0 + 8 * 3_600_000L)   // окно продвинуто
    }

    // ── 7. R364: секция нативных ножниц упразднена вместе с механизмом ──

    // ── 8. R305: ТРЕНД-ВНИЗ — добывает только ШОРТ, контр-тренд снят, тейки живут ──

    @Test
    fun trendRegime_shortSideHarvests_contraCancelled_exitsKeepWorking() {
        val e = engine(adx = 15.0)
        e.onPrice(100.0, t0)
        e.onPrice(l1, t0 + 1_000)
        assertEquals(1, e.state.value.cLegsL)
        e.updateContext(30.0, 1.0, 0.0, 0L, trendDir = -1)
        ihg2Approve(e, listOf(ihg2TestDecision(IhgLegSide.SHORT, t0 + 2_000, 100.5)), t0 + 2_000)
        e.onPrice(l1 + 0.1, t0 + 2_000)
        val st = e.state.value
        assertEquals("TREND_DOWN", st.regime)
        assertFalse(st.regimeFlat)
        assertEquals(0, st.legs.count { it.side == IhgLegSide.LONG && it.status == Ihg2LegStatus.PLACED })
        assertTrue(st.legs.any { it.side == IhgLegSide.SHORT && it.status == Ihg2LegStatus.PLACED })
        e.onPrice(tp1, t0 + 3_000)
        assertEquals(1, e.state.value.cyclesClosedL)
        ihg2Approve(e, listOf(
            ihg2TestDecision(IhgLegSide.LONG, t0 + 4_000, l1,
                regime = com.cryptobot.app.engine.Ihg2Regime.RANGE, targetPrice = tp1),
            ihg2TestDecision(IhgLegSide.SHORT, t0 + 4_000, 100.5,
                regime = com.cryptobot.app.engine.Ihg2Regime.RANGE)), t0 + 4_000)
        e.onPrice(tp1, t0 + 4_000)
        val st2 = e.state.value
        assertEquals("RANGE", st2.regime)
        assertTrue(st2.legs.any { it.side == IhgLegSide.LONG && it.status == Ihg2LegStatus.PLACED })
    }

    // ── 9. Персист: полный round-trip, работа продолжается после рестарта ──

    @Test
    fun persistence_roundTrip_continuesTrading() {
        val e = engine()
        e.onPrice(100.0, t0)
        e.onPrice(l1, t0 + 1_000)
        e.onFunding(-0.05, 0.0, t0 + 2_000)               // мелкий фандинг: круг остаётся плюсовым
        val json = ihg2StateToJson(e.state.value)
        val parsed = ihg2StateFromJson(json)!!
        assertEquals(1L, parsed.cycleIdL)
        assertEquals(-0.05, parsed.fundingPaid, 1e-9)
        assertEquals(tp1, parsed.tpL, 1e-9)

        val e2 = Ihg2Engine(IhgConfig(id = "k1", symbol = "TESTUSDT", leverage = 5, paperEquityUsdt = 1000.0))
        assertTrue(e2.restoreState(parsed))
        e2.activate()   // R305: оживление — только после полной сборки
        e2.updateContext(15.0, 1.0, 0.0, 0L)
        e2.onPrice(tp1, t0 + 3_000)                       // TP срабатывает и после рестарта
        val st2 = e2.state.value
        assertEquals(1, st2.cyclesClosedL)
        val qty = 75.0 / l1
        val expectNet = (tp1 - l1) * qty - (qty * l1 * 0.0002 + qty * tp1 * 0.0002) - 0.05
        assertEquals(expectNet, st2.realizedPnl, 1e-9)    // нетто круга с учётом фандинга
        assertTrue(expectNet > 0)
        assertEquals(-0.05, st2.cycles.first().funding, 1e-9)  // фандинг цикла в записи
    }

    // ── 10. R364: жёсткий отказ от старых схем и защита от мусора ──

    @Test
    fun persistence_hardRejectsLegacyAndToleratesGarbage() {
        // R364: снимок без версии или с v < SCHEMA_VERSION жёстко отвергается.
        assertTrue(ihg2StateFromJson("""{"id":"k1","rp":12.5,"unknownField":42}""") == null)
        assertTrue(ihg2StateFromJson("""{"v":1,"id":"k1","rp":12.5}""") == null)
        // снимок текущей версии читается штатно
        val ok = ihg2StateFromJson(
            """{"v":${IHG2_SNAPSHOT_SCHEMA_VERSION},"id":"k1","rp":12.5}""")
        assertTrue(ok != null)
        assertEquals(12.5, ok!!.realizedPnl, 1e-9)
        assertTrue(ihg2StateFromJson("не json") == null)
        // чужой id не восстанавливается
        val e = engine()
        assertFalse(e.restoreState(Ihg2State(id = "чужой", equity0 = 1000.0)))
    }
}
