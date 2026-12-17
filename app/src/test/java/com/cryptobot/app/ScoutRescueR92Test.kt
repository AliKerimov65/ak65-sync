package com.cryptobot.app

import com.cryptobot.app.bybit.BybitPortfolio
import com.cryptobot.app.data.Candle
import com.cryptobot.app.indicators.ActaRegime
import com.cryptobot.app.indicators.EmpiricalEval
import com.cryptobot.app.rescue.RescueAction
import com.cryptobot.app.rescue.RescueAnalyzer
import com.cryptobot.app.rescue.RescuePlanner
import com.cryptobot.app.scout.EntryType
import com.cryptobot.app.scout.ScoutAnalyzer
import com.cryptobot.app.scout.ScoutScenarios
import com.cryptobot.app.scout.ScoutSizer
import com.cryptobot.app.scout.ScoutVerdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R92: инструменты «Оценка монеты» и «Спасатель» во вкладке Bybit:
 *  - эмпирический движок вероятностей [EmpiricalEval] — честные частоты
 *    по истории инструмента (обе границы в баре → стоп; зажим [3%..97%]);
 *  - паспорт монеты [ScoutAnalyzer] — рейтинг 0..100 из 8 взвешенных
 *    факторов, направление, дерево вердиктов, монотонный план входа;
 *  - сайзинг [ScoutSizer] — риск от РЕАЛЬНОГО портфеля: heat ≤6%, маржа
 *    ≤50%, урезание вдвое при односторонней экспозиции, честная невалидность;
 *  - сценарии USDT [ScoutScenarios] — базовый/оптимистичный/пессимистичный;
 *  - «Спасатель»: PHS 0..100 [RescueAnalyzer], матрица S0–S6 [RescuePlanner]
 *    с жёсткими гейтами из проекта.
 */
class ScoutRescueR92Test {

    // ---------------- генераторы рядов ----------------

    private fun trend(n: Int, start: Double, stepPct: Double, tfMs: Long = 3_600_000L): List<Candle> {
        val out = ArrayList<Candle>(n)
        var prev = start
        var t = 1_700_000_000_000L
        for (i in 0 until n) {
            val close = if (i == 0) start else prev * (1.0 + stepPct)
            val open = prev
            out += Candle(t, open, maxOf(open, close) * 1.001, minOf(open, close) * 0.999, close, 1000.0)
            prev = close; t += tfMs
        }
        return out
    }

    // ---------------- вход «Оценки монеты» ----------------

    private fun mkt(
        c1h: List<Candle>, c4h: List<Candle>, c1d: List<Candle>,
        regime: ActaRegime.Regime = ActaRegime.Regime.TREND_UP,
        price: Double = c1h.last().close,
        fundingRate: Double = 0.0001,
        consensus15m: Double? = 0.4,
        consensus1h: Double? = 0.5,
        priceChange8hPct: Double = 1.0,
    ) = ScoutAnalyzer.MarketInput(
        symbol = "TESTUSDT", price = price, nowMs = 1_700_000_000_000L,
        c1h = c1h, c4h = c4h, c1d = c1d, regime = regime,
        bbwPctl = 50.0, atrPctl1h = 50.0, spreadPct = 0.01,
        turnover24h = 50_000_000.0, fundingRate = fundingRate, minutesToFunding = 120L,
        oiChange8hPct = 2.0, priceChange8hPct = priceChange8hPct,
        consensus15m = consensus15m, consensus1h = consensus1h,
        takerFee = 0.00055, makerFee = 0.0002,
    )

    private fun resInp(
        c1h: List<Candle>, c4h: List<Candle>,
        isLong: Boolean = true,
        qty: Double = 0.1,
        entry: Double,
        mark: Double = c1h.last().close,
        leverage: Double = 3.0,
        liqPrice: Double = 0.0,
        exchangeSl: Double = 0.0,
        regime: ActaRegime.Regime = ActaRegime.Regime.TREND_UP,
        fundingRate: Double = 0.0,
        consensus1h: Double? = null,
    ): RescueAnalyzer.Input {
        val uPnl = (mark - entry) * qty * (if (isLong) 1.0 else -1.0)
        return RescueAnalyzer.Input(
            symbol = "TESTUSDT", isLong = isLong, qty = qty, entry = entry, mark = mark,
            uPnl = uPnl, leverage = leverage, liqPrice = liqPrice,
            exchangeSl = exchangeSl, exchangeTp = 0.0, positionAgeMs = 86_400_000L,
            c1h = c1h, c4h = c4h, regime = regime,
            fundingRate = fundingRate, minutesToFunding = 120L, fundingAccruedCost = 0.0,
            takerFee = 0.00055, makerFee = 0.0002,
            oiChange8hPct = null, priceChange8hPct = 0.0, volRatio = 1.0,
            consensus15m = null, consensus1h = consensus1h,
        )
    }

    // ================= EmpiricalEval =================

    @Test
    fun `гонка - растущий ряд - цель всегда первая и зажата потолком`() {
        val r = EmpiricalEval.race(trend(120, 100.0, 0.005), 0.02, 0.02, true, 24)
        assertEquals(119, r.n)
        assertEquals(0.97, r.probTarget, 1e-9)
        assertEquals(0.9874, r.rawProb, 0.001)
        assertEquals(4.0, r.medianTargetBars, 1e-9)
        assertFalse(r.rough)
    }

    @Test
    fun `гонка - падающий ряд - стоп лонга первый и зажат полом`() {
        val r = EmpiricalEval.race(trend(120, 100.0, -0.005), 0.02, 0.02, true, 24)
        assertEquals(119, r.n)
        assertEquals(0.03, r.probTarget, 1e-9)
        assertEquals(4.0, r.medianStopBars, 1e-9)
    }

    @Test
    fun `гонка - обе границы в одном баре - засчитывается стоп`() {
        val bars = trend(60, 100.0, 0.0).toMutableList()
        bars += Candle(bars.last().startTime + 3_600_000L, 100.0, 105.0, 95.0, 100.0, 1000.0)
        val r = EmpiricalEval.race(bars, 0.02, 0.02, true, 4)
        assertEquals(60, r.n)
        assertEquals(0.4667, r.probTarget, 0.001)
        assertEquals(2.5, r.medianStopBars, 1e-9)
    }

    @Test
    fun `гонка - короткая история - флаг грубой оценки`() {
        val r = EmpiricalEval.race(trend(20, 100.0, 0.003), 0.02, 0.02, true, 10)
        assertTrue(r.rough)
        assertTrue(r.n < EmpiricalEval.MIN_OBSERVATIONS)
    }

    @Test
    fun `маска режима - закрытия выше EMA дают бычий трендовый контекст`() {
        val up = EmpiricalEval.regimeMask(trend(120, 100.0, 0.004), 50, 20.0)
        assertTrue(up.currentUp)
        assertTrue(up.currentStrong)
        val dn = EmpiricalEval.regimeMask(trend(120, 100.0, -0.004), 50, 20.0)
        assertFalse(dn.currentUp)
        assertTrue(dn.currentStrong)
    }

    // ================= ScoutAnalyzer =================

    @Test
    fun `паспорт - растущий рынок - лонг высокий балл и восемь факторов`() {
        val s = ScoutAnalyzer.analyze(
            mkt(trend(300, 100.0, 0.002), trend(200, 80.0, 0.004), trend(120, 50.0, 0.01)))
        assertEquals(1, s.direction)
        assertTrue("рейтинг ${s.rating} должен быть выше 60", s.rating > 60)
        assertEquals(8, s.factors.size)
        assertEquals(ScoutVerdict.WAIT_PULLBACK, s.verdict)   // RSI(1h)=100 в экстремуме против лонга
        assertNotNull(s.plan)
        val plan = s.plan!!
        assertEquals(EntryType.LIMIT, plan.entryType)
        assertTrue(plan.tp1 < plan.tp2 && plan.tp2 < plan.tp3)
    }

    @Test
    fun `паспорт - падающий рынок - шорт и балл ниже середины`() {
        val s = ScoutAnalyzer.analyze(
            mkt(trend(300, 200.0, -0.002), trend(200, 300.0, -0.004), trend(120, 400.0, -0.01),
                regime = ActaRegime.Regime.TREND_DOWN,
                consensus15m = -0.4, consensus1h = -0.5, priceChange8hPct = -1.0))
        assertEquals(-1, s.direction)
        assertTrue("рейтинг ${s.rating} должен быть ниже 40", s.rating < 40)
        assertNotNull(s.plan)
        val plan = s.plan!!
        assertTrue(plan.tp1 > plan.tp2 && plan.tp2 > plan.tp3)
    }

    @Test
    fun `паспорт - разнонаправленные ТФ - сторона не выбрана и запрет входа`() {
        // 4h растёт, 1h и 1D падают: веер (4 против 4 с EMA200) и ADX гасят друг друга,
        // консенсус против гасит остаточный моментум — мёртвая зона направления
        val s = ScoutAnalyzer.analyze(
            mkt(trend(300, 200.0, -0.002), trend(200, 80.0, 0.004), trend(220, 400.0, -0.01),
                regime = ActaRegime.Regime.RANGE, consensus15m = -0.5, consensus1h = -0.5))
        assertEquals(0, s.direction)
        assertEquals(ScoutVerdict.NO_ENTRY, s.verdict)
        assertTrue(s.verdictDetail.contains("сторона не выбрана"))
        assertNull(s.plan)
    }

    @Test
    fun `паспорт - режим высокого риска - не входить даже в тренде`() {
        val s = ScoutAnalyzer.analyze(
            mkt(trend(300, 100.0, 0.002), trend(200, 80.0, 0.004), trend(120, 50.0, 0.01),
                regime = ActaRegime.Regime.HIGH_RISK))
        assertEquals(ScoutVerdict.NO_ENTRY, s.verdict)
        assertTrue(s.verdictDetail.contains("HIGH_RISK"))
        assertNull(s.plan)
    }

    @Test
    fun `план - без контр уровня стоп ровно на минимальном ATR`() {
        val inp = mkt(trend(120, 100.0, 0.001), trend(120, 90.0, 0.002), trend(120, 80.0, 0.003),
            price = 100.0)
        val p = ScoutAnalyzer.buildPlan(inp, ScoutVerdict.ENTER_NOW, true, 0.4,
            emptyList(), null, null)
        assertEquals(EntryType.MARKET, p.entryType)
        assertEquals(100.0 - 1.2 * 0.4, p.stopLoss, 1e-9)
        assertTrue(p.notes.any { it.contains("Контр-уровень не найден") })
    }

    @Test
    fun `план - лестница целей лонга монотонна и RR растёт`() {
        val inp = mkt(trend(120, 100.0, 0.001), trend(120, 90.0, 0.002), trend(120, 80.0, 0.003),
            price = 100.0)
        val p = ScoutAnalyzer.buildPlan(inp, ScoutVerdict.ENTER_NOW, true, 0.4,
            emptyList(), null, null)
        assertTrue(p.tp1 > p.entryPrice && p.tp1 < p.tp2 && p.tp2 < p.tp3)
        assertTrue(p.rrNet1 > 0.0)
        assertTrue(p.rrNet3 > p.rrNet1)
    }

    @Test
    fun `план - лестница целей шорта зеркально монотонна`() {
        val inp = mkt(trend(120, 100.0, -0.001), trend(120, 110.0, -0.002), trend(120, 120.0, -0.003),
            price = 100.0)
        val p = ScoutAnalyzer.buildPlan(inp, ScoutVerdict.ENTER_NOW, false, 0.4,
            emptyList(), null, null)
        assertEquals(100.0 + 1.2 * 0.4, p.stopLoss, 1e-9)
        assertTrue(p.tp1 < p.entryPrice && p.tp1 > p.tp2 && p.tp2 > p.tp3)
    }

    // ================= ScoutSizer =================

    private fun sizeInp(
        equity: Double = 1000.0,
        free: Double = 900.0,
        positions: List<ScoutSizer.PosRisk> = emptyList(),
        riskPct: Double = 0.0075,
        stopPct: Double = 0.01,
        minNotional: Double = 5.0,
    ) = ScoutSizer.Input(
        equity = equity, freeMargin = free, positions = positions, isLong = true,
        riskPct = riskPct, stopPct = stopPct, entryPrice = 100.0, atr1hAbs = 1.0,
        qtyStep = 0.001, minOrderQty = 0.001, minNotional = minNotional, maxLeverage = 20,
    )

    @Test
    fun `сайзинг - базовый расчёт по формуле риска`() {
        val s = ScoutSizer.size(sizeInp())
        assertTrue(s.valid)
        assertEquals(7.5, s.riskUsdt, 1e-9)
        assertEquals(750.0, s.notional, 1e-9)
        assertEquals(7.5, s.qty, 1e-9)
        assertEquals(0.75, s.heatAfterPct, 1e-9)
        assertFalse(s.halvedByExposure)
    }

    @Test
    fun `сайзинг - две позиции в ту же сторону урезают риск вдвое`() {
        val pos = listOf(
            ScoutSizer.PosRisk("AUSDT", true, 100.0, 20.0, 5.0, false),
            ScoutSizer.PosRisk("BUSDT", true, 100.0, 20.0, 5.0, false),
        )
        val s = ScoutSizer.size(sizeInp(positions = pos))
        assertTrue(s.halvedByExposure)
        assertEquals(3.75, s.riskUsdt, 1e-9)
        assertTrue(s.problems.any { it.contains("вдвое") })
    }

    @Test
    fun `сайзинг - исчерпанный лимит открытого риска отклоняет вход`() {
        val pos = listOf(ScoutSizer.PosRisk("XUSDT", true, 600.0, 60.0, 60.0, false))
        val s = ScoutSizer.size(sizeInp(positions = pos))
        assertFalse(s.valid)
        assertTrue(s.problems.any { it.contains("исчерпан лимит открытого риска") })
    }

    @Test
    fun `сайзинг - маленький депозит честно не проходит минимальный номинал`() {
        val s = ScoutSizer.size(sizeInp(equity = 10.0, free = 9.0, minNotional = 10.0))
        assertFalse(s.valid)
        assertTrue(s.problems.any { it.contains("не позволяет валидный вход") })
    }

    @Test
    fun `сайзинг - рекомендовано минимальное плечо с далёкой ликвидацией`() {
        val s = ScoutSizer.size(sizeInp())
        assertEquals(3, s.leverageRec)
        val row = s.leverageRows.first { it.leverage == 3 }
        assertTrue(row.recommended)
        assertTrue(row.liqDistAtr >= ScoutSizer.LIQ_MIN_ATR)
        assertFalse(s.leverageRows.first { it.leverage == 1 }.recommended)
    }

    @Test
    fun `сайзинг - позиция без биржевого стопа засчитывается всей маржой`() {
        val row = BybitPortfolio.PositionRow(
            symbol = "XUSDT", isLong = true, size = 1.0, entryPrice = 100.0, markPrice = 100.0,
            uPnl = 0.0, leverage = 5.0, liqPrice = 0.0)
        val (risks, warns) = ScoutSizer.heatOf(listOf(row))
        assertEquals(20.0, risks[0].riskUsdt, 1e-9)   // вся маржа 100/5
        assertTrue(risks[0].noStop)
        assertTrue(warns.any { it.contains("XUSDT") })
    }

    // ================= ScoutScenarios =================

    @Test
    fun `сценарии - три исхода в USDT и четыре эмпирические цели`() {
        val inp = mkt(trend(120, 100.0, 0.001), trend(120, 90.0, 0.002), trend(120, 80.0, 0.003),
            price = 100.0)
        val plan = ScoutAnalyzer.buildPlan(inp, ScoutVerdict.ENTER_NOW, true, 0.4,
            emptyList(), null, null)
        val sizing = ScoutSizer.size(sizeInp(stopPct = plan.stopPct))
        assertTrue(sizing.valid)
        val out = ScoutScenarios.build(
            ScoutScenarios.Input(trend(400, 100.0, 0.002), plan, sizing, 0.0001, 0.00055))
        assertEquals(4, out.targets.size)
        assertEquals(listOf("TP1", "TP2", "TP3", "Стоп"), out.targets.map { it.label })
        assertEquals(3, out.scenarios.size)
        assertTrue(out.scenarios[1].resultUsdt > 0.0)   // оптимистичный — полная лестница
        assertTrue(out.scenarios[2].resultUsdt < 0.0)   // пессимистичный — стоп
    }

    // ================= RescueAnalyzer =================

    @Test
    fun `спасатель - здоровье прибыльного лонга в тренде конструктивно`() {
        val c1h = trend(250, 100.0, 0.002)
        val inp = resInp(c1h, trend(200, 80.0, 0.004), entry = 150.0, liqPrice = 50.0)
        val s = RescueAnalyzer.analyze(inp)
        assertTrue("PHS ${s.phs} должен быть ≥ 65", s.phs >= 65)
        assertEquals("конструктивно", s.phsLabel)
        assertEquals(7, s.factors.size)
    }

    @Test
    fun `спасатель - безубыток нетто выше входа для лонга`() {
        val inp = resInp(trend(120, 100.0, 0.0), trend(120, 100.0, 0.0),
            qty = 0.5, entry = 100.0, mark = 100.0, fundingRate = 0.0001)
            .copy(fundingAccruedCost = 0.2)
        val (be, fundExp) = RescueAnalyzer.breakevenNet(inp)
        assertTrue(be > inp.entry)
        assertEquals(0.015, fundExp, 1e-9)
    }

    @Test
    fun `спасатель - близкая ликвидация роняет фактор до минимума`() {
        val flat = trend(120, 100.0, 0.0)
        val inp = resInp(flat, flat, entry = 101.0, mark = 100.0, liqPrice = 99.9)
        val s = RescueAnalyzer.analyze(inp)
        val liq = s.factors.first { it.name == "Дистанция до ликвидации" }
        assertEquals(-1.0, liq.value, 1e-9)
        assertEquals(0.5, s.liqDistAtr, 0.01)
    }

    @Test
    fun `спасатель - метки здоровья по границам шкалы`() {
        assertEquals("конструктивно", RescueAnalyzer.phsLabel(65))
        assertEquals("нейтрально", RescueAnalyzer.phsLabel(45))
        assertEquals("тревожно", RescueAnalyzer.phsLabel(30))
        assertEquals("критично", RescueAnalyzer.phsLabel(29))
    }

    // ================= RescuePlanner =================

    private fun ctx(equity: Double = 1000.0, free: Double = 800.0, hedge: Boolean = true,
                    atr4h: Double = 1.6) =
        RescuePlanner.Context(equity = equity, freeMargin = free, hedgeMode = hedge, atr4hAbs = atr4h)

    @Test
    fun `планировщик - критичное здоровье предлагает принять и закрыть`() {
        val c1h = trend(250, 164.0, -0.002)
        // ликвидация в пределах 1×ATR — фактор дистанции на минимуме, PHS < 30
        val inp = resInp(c1h, trend(200, 300.0, -0.004), entry = 110.0,
            liqPrice = c1h.last().close * 0.9985,
            regime = ActaRegime.Regime.TREND_DOWN)
        val s = RescueAnalyzer.analyze(inp)
        assertTrue("PHS ${s.phs} должен быть < 30", s.phs < 30)
        val plans = RescuePlanner.build(inp, s, ctx())
        val s5 = plans.first { it.code == "S5" }
        assertTrue(s5.action is RescueAction.CloseAll)
        assertTrue(s5.recommended)
        assertEquals(1, plans.count { it.recommended })
        assertTrue(plans.any { it.code == "S0" })
    }

    @Test
    fun `планировщик - усреднение против тренда запрещено`() {
        val c1h = trend(250, 164.0, -0.002)
        val inp = resInp(c1h, trend(200, 300.0, -0.004), entry = 110.0,
            regime = ActaRegime.Regime.TREND_DOWN)
        val s = RescueAnalyzer.analyze(inp)
        val plans = RescuePlanner.build(inp, s, ctx())
        val s2 = plans.first { it.code == "S2" }
        assertNull(s2.action)
        assertTrue(s2.summary.startsWith("Не предложено"))
        assertTrue(s2.summary.contains("усреднение против тренда запрещено"))
    }

    @Test
    fun `планировщик - здоровой позиции без стопа предлагается защита`() {
        val c1h = trend(250, 100.0, 0.002)
        val inp = resInp(c1h, trend(200, 80.0, 0.004), entry = 150.0, liqPrice = 50.0)
        val s = RescueAnalyzer.analyze(inp)
        assertTrue(s.phs >= 50)
        val plans = RescuePlanner.build(inp, s, ctx())
        val s1 = plans.first { it.code == "S1" }
        assertTrue(s1.action is RescueAction.SetProtection)
        assertEquals(1, plans.count { it.recommended })
        // закрытие здоровой позиции не предлагается
        assertNull(plans.first { it.code == "S5" }.action)
    }
}
