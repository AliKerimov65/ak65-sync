package com.cryptobot.app

import com.cryptobot.app.engine.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** R306 + R340: старые счётчики и маржинальные рельсы сохранены, но тренд
 * больше не даёт ядру права самостоятельно усредняться или подтягивать якорь. */
class Ihg2R306Test {

    private val t0 = 1_791_600_000_000L

    private fun engine(
        events: MutableList<String> = mutableListOf(),
        cfg: IhgConfig = IhgConfig(id = "r6", symbol = "TESTUSDT",
            leverage = 10, paperEquityUsdt = 1000.0,
            autoLegSizing = false, legMarginUsdt = 10.0),
    ): Ihg2Engine {
        val e = Ihg2Engine(cfg) { events.add(it) }
        e.updateContext(30.0, 1.0, 0.0, 0L, 1)
        e.activate()
        return e
    }

    private fun approveLong(e: Ihg2Engine, riskQty: Double = 1.0,
                            invalidationPrice: Double? = null) {
        ihg2Approve(e, listOf(ihg2TestDecision(IhgLegSide.LONG, t0, 99.5,
            regime = Ihg2Regime.TREND_UP, riskQty = riskQty,
            invalidationPrice = invalidationPrice)), t0)
    }

    @Test
    fun `тренд вверх - после одобренного входа ядро не усредняется и не тянет якорь`() {
        val e = engine()
        approveLong(e)
        e.onPrice(100.0, t0)
        e.onPrice(99.4, t0 + 1_000)
        assertEquals(1, e.state.value.cLegsL)
        val anchor = e.state.value.anchorL
        e.onPrice(98.9, t0 + 2_000)
        e.onPrice(97.9, t0 + 3_000)
        assertEquals(1, e.state.value.cLegsL)
        assertEquals(0, e.state.value.trendPulls)
        assertEquals(anchor, e.state.value.anchorL, 1e-9)
        assertTrue(e.state.value.legs.none {
            it.side == IhgLegSide.LONG && it.status == Ihg2LegStatus.PLACED })
    }

    @Test
    fun `ни тренд ни старый буст слотов не создают ноги глубже одобренного решения`() {
        val e = engine(cfg = IhgConfig(id = "r6", symbol = "TESTUSDT", leverage = 10,
            paperEquityUsdt = 1000.0, autoLegSizing = false, legMarginUsdt = 20.0))
        approveLong(e)
        e.onPrice(100.0, t0)
        listOf(99.4, 99.0, 98.9, 98.4, 97.9).forEachIndexed { i, p ->
            e.onPrice(p, t0 + (i + 1) * 1_000L)
        }
        assertEquals("одна одобренная нога вместо механической серии", 1, e.state.value.cLegsL)
        assertEquals(0, e.state.value.dosesL)
        assertEquals(0, e.state.value.trendPulls)
    }

    @Test
    fun `ручной потолок маржи ограничивает даже очень большой риск мозга`() {
        val e = engine(cfg = IhgConfig(id = "r6", symbol = "TESTUSDT", leverage = 10,
            paperEquityUsdt = 1000.0, autoLegSizing = false, legMarginUsdt = 1000.0))
        approveLong(e, riskQty = 1_000_000.0)
        e.onPrice(100.0, t0)
        val leg = e.state.value.legs.single { it.side == IhgLegSide.LONG }
        val margin = leg.qty * leg.limitPrice / e.config.leverage
        assertEquals("ручной потолок 10% эквити жёстче потолка стороны", 100.0, margin, 1e-6)
    }

    @Test
    fun `потолок стороны отдельно ограничивает авторазмер решения`() {
        val e = engine(cfg = IhgConfig(id = "r6", symbol = "TESTUSDT", leverage = 10,
            paperEquityUsdt = 1000.0, autoLegSizing = true, legEquityPct = 20.0))
        approveLong(e, riskQty = 1_000_000.0)
        e.onPrice(100.0, t0)
        val leg = e.state.value.legs.single { it.side == IhgLegSide.LONG }
        val margin = leg.qty * leg.limitPrice / e.config.leverage
        assertEquals("потолок стороны 15% эквити", 150.0, margin, 1e-6)
    }

    @Test
    fun `предохранитель не закрывает legacy корзину и не разрешает новый вход`() {
        val e = engine(cfg = IhgConfig(id = "r6", symbol = "TESTUSDT", leverage = 10,
            paperEquityUsdt = 1000.0, autoLegSizing = false, legMarginUsdt = 100.0))
        approveLong(e, riskQty = 100.0, invalidationPrice = 90.0)
        e.onPrice(100.0, t0)
        e.onPrice(99.4, t0 + 1_000)
        assertEquals(1, e.state.value.cLegsL)
        e.onPrice(93.5, t0 + 2_000)
        assertTrue(e.state.value.trendBrakeOn)
        assertEquals(1, e.state.value.cLegsL)
        assertEquals(0, e.state.value.trendPulls)
        assertTrue(e.state.value.legs.none {
            it.side == IhgLegSide.LONG && it.status == Ihg2LegStatus.PLACED })
    }

    @Test
    fun `FLAT только legacy - новых решений и подтяжки нет`() {
        val e = engine()
        ihg2Approve(e, listOf(ihg2TestDecision(IhgLegSide.LONG, t0, 99.5,
            regime = Ihg2Regime.FLAT)), t0)
        e.onPrice(100.0, t0)
        e.onPrice(97.0, t0 + 1_000)
        assertTrue(e.state.value.legs.isEmpty())
        assertEquals(0, e.state.value.trendPulls)
    }

    @Test
    fun `тренд вниз - шорт тоже исполняется один раз без автономной подтяжки`() {
        val e = engine()
        e.updateContext(30.0, 1.0, 0.0, 0L, -1)
        ihg2Approve(e, listOf(ihg2TestDecision(IhgLegSide.SHORT, t0, 100.5,
            regime = Ihg2Regime.TREND_DOWN)), t0)
        e.onPrice(100.0, t0)
        e.onPrice(100.6, t0 + 1_000)
        assertEquals(1, e.state.value.cLegsS)
        val anchor = e.state.value.anchorS
        e.onPrice(101.1, t0 + 2_000)
        assertEquals(1, e.state.value.cLegsS)
        assertEquals(0, e.state.value.trendPulls)
        assertEquals(anchor, e.state.value.anchorS, 1e-9)
    }

    @Test
    fun `снимок хранит старый счётчик подтяжек но не воскрешает механизм`() {
        val a = engine()
        assertTrue(a.restoreState(Ihg2State(id = "r6", trendPulls = 1,
            anchorL = 98.9, anchorS = 101.1)))
        val json = ihg2StateToJson(a.exportState(), t0 + 3_000)
        assertTrue(JSONObject(json).has("tpl"))
        val b = engine()
        assertTrue(b.restoreState(ihg2StateFromJson(json)!!))
        assertEquals(1, b.state.value.trendPulls)
        b.onPrice(97.0, t0 + 4_000)
        assertEquals(1, b.state.value.trendPulls)
        assertTrue(b.state.value.legs.isEmpty())
        val old = JSONObject(json); old.remove("tpl")
        assertEquals(0, ihg2StateFromJson(old.toString())!!.trendPulls)
    }
}
