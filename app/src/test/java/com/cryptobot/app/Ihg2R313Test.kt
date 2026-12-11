package com.cryptobot.app

import com.cryptobot.app.data.Candle
import com.cryptobot.app.engine.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.sin

/**
 * Регрессия R313 (7.12.82/vc331) «СТРУКТУРА ВМЕСТО ADX».
 *
 *  Корень: ADX+DI — сглаженный запаздывающий усреднитель; на манипулятивном
 *  рынке он сигналит «вниз» ровно на дне выноса и разрешает шорты в фитиль.
 *  Классика — фундамент манипуляций: вынос строится так, чтобы классические
 *  индикаторы показали ложный тренд. Авторитет направления перенесён на
 *  СТРУКТУРУ рынка: свинг-фракталы (k=2), HH/HL против LH/LL, CHoCH (смена
 *  характера), свип+возврат (снос уровня фитилём и закрытие обратно — сам
 *  кончик фитиля принципиально не ловится, ловится ВОЗВРАТ), всплеск объёма,
 *  отклонение от сессионного VWAP.
 *
 *  Иерархия власти окна разворота (10 мин): гейт режима пропускает сторону,
 *  страж ловушки уступает, мозг строит лестницу против режима с причиной
 *  «РАЗВОРОТ». Якорь привязывается ТОЧНО к уровню возврата (не min/max):
 *  после сноса якорь мог остаться ниже уровня, и первая нога обязана встать
 *  у возврата, иначе окно промахивается под отскоком.
 */
class Ihg2R313Test {

    private val t0 = 1_791_600_000_000L   // 02:40 UTC — окно тестов не пересекает сутки

    /** Волна с трендом: close = base + trend×i + amp×sin(2πi/8).
     *  Период 8 баров при k=2 даёт настоящие свинги (±2 бара внутри склона волны). */
    private fun wave(size: Int, trend: Double, base: Double = 100.0,
                     amp: Double = 1.2, vol: Double = 100.0): List<Candle> {
        // open отвязан от прошлого close: цепочка open=prevClose давала РОВНО
        // равные хаи у пика и следующего бара — строгий фрактал (k=2) не
        // печатался никогда, и тест проверял пустой ответ. Пады различаются
        // по барам (±0.08), чтобы не было точных ничьих high/low соседей.
        return (0 until size).map { i ->
            val cl = base + trend * i + amp * sin(2.0 * Math.PI * i / 8.0)
            val padH = 0.20 + ((i * 7) % 5) * 0.02
            val padL = 0.20 + ((i * 11) % 5) * 0.02
            Candle(startTime = t0 + i * 60_000L, open = cl - 0.1,
                high = cl + padH, low = cl - 0.1 - padL, close = cl, volume = vol)
        }
    }

    private fun engine(events: MutableList<String> = mutableListOf()): Ihg2Engine {
        val e = Ihg2Engine(IhgConfig(id = "r313", symbol = "SWPUSDT", leverage = 10,
            paperEquityUsdt = 1000.0, autoLegSizing = false, legMarginUsdt = 10.0)) { events.add(it) }
        e.activate()
        return e
    }

    private fun placedL(e: Ihg2Engine) = e.state.value.legs.filter {
        it.side == IhgLegSide.LONG && it.status == Ihg2LegStatus.PLACED }

    /** Плоская волна 36 баров + нормальный бар, свип-бар и бар после. */
    private fun sweepScenario(down: Boolean, reclaim: Boolean): Pair<List<Candle>, Double> {
        val base = wave(36, 0.0)
        val st0 = Ihg2Structure.analyze(base, base.last().close)
        val lvl = if (down) st0.lastSwingLow else st0.lastSwingHigh
        assertTrue("в базовой волне свинг есть", lvl > 0)
        val tail = if (down) {
            val sweepClose = if (reclaim) lvl * 1.001 else lvl * 0.998
            val afterClose = if (reclaim) lvl * 1.003 else lvl * 0.997
            listOf(
                Candle(t0 + 36 * 60_000L, lvl * 1.004, lvl * 1.006, lvl * 1.002, lvl * 1.004, 100.0),
                Candle(t0 + 37 * 60_000L, lvl * 1.004, lvl * 1.006, lvl * 0.998, sweepClose, 400.0),
                Candle(t0 + 38 * 60_000L, sweepClose, lvl * 1.004, lvl * 0.9995, afterClose, 120.0))
        } else {
            val sweepClose = if (reclaim) lvl * 0.999 else lvl * 1.002
            val afterClose = if (reclaim) lvl * 0.997 else lvl * 1.003
            listOf(
                Candle(t0 + 36 * 60_000L, lvl * 0.996, lvl * 0.998, lvl * 0.994, lvl * 0.996, 100.0),
                Candle(t0 + 37 * 60_000L, lvl * 0.996, lvl * 1.002, lvl * 0.994, sweepClose, 400.0),
                Candle(t0 + 38 * 60_000L, sweepClose, lvl * 1.0005, lvl * 0.996, afterClose, 120.0))
        }
        return (base + tail) to lvl
    }

    // ── А. Чтение структуры ─────────────────────────────────────────────

    @Test
    fun `структура читает восходящий рынок — HH и HL, dir плюс 1, conf от 2`() {
        val up = wave(48, 0.12)
        val st = Ihg2Structure.analyze(up, up.last().close)
        assertEquals("HH/HL = структура вверх", 1, st.dir)
        assertTrue("согласованность свингов conf=${st.conf} >= 2", st.conf >= 2)
        assertTrue(st.lastSwingHigh > st.lastSwingLow)
        assertFalse(st.chochUp); assertFalse(st.chochDown)
        assertFalse("в чистом тренде свипа нет", st.sweepDownReclaim || st.sweepUpReclaim)
    }

    @Test
    fun `структура читает нисходящий рынок — LH и LL, dir минус 1`() {
        val dn = wave(48, -0.12)
        val st = Ihg2Structure.analyze(dn, dn.last().close)
        assertEquals("LH/LL = структура вниз", -1, st.dir)
        assertTrue(st.conf >= 2)
    }

    @Test
    fun `CHoCH без закрытого ретеста не переворачивает режим и не является входом`() {
        val dn = wave(48, -0.12)
        val st0 = Ihg2Structure.analyze(dn, dn.last().close)
        assertEquals(-1, st0.dir)
        val h = st0.lastSwingHigh
        val breakout = Candle(t0 + 48 * 60_000L, h * 0.998, h * 1.02,
            h * 0.997, h * 1.01, 150.0)
        val st1 = Ihg2Structure.analyze(dn + breakout, breakout.close)
        assertTrue("закрытый пробой отмечен как CHoCH", st1.chochUp)
        assertEquals("один пробой не получает власть над режимом", -1, st1.dir)
        val retest = Candle(t0 + 49 * 60_000L, h * 1.008, h * 1.012,
            h * 0.999, h * 1.002, 120.0)
        val st2 = Ihg2Structure.analyze(dn + breakout + retest, retest.close)
        assertEquals("только последующий ретест подтверждает смену характера", 1, st2.dir)
    }
    @Test
    fun `свип лоу с возвратом и всплеском объёма — сигнал ЛОНГ`() {
        val (cs, lvl) = sweepScenario(down = true, reclaim = true)
        val st = Ihg2Structure.analyze(cs, cs.last().close)
        assertTrue("снос лоу + возврат распознан", st.sweepDownReclaim)
        assertFalse(st.sweepUpReclaim)
        assertEquals("уровень сноса = свинг-лоу", lvl, st.sweptLevel, lvl * 0.001)
        assertEquals("возврат = закрытие свип-бара", lvl * 1.001, st.reclaimPrice, lvl * 0.0005)
        assertTrue("объём ×4 к медиане — всплеск", st.volSpike)
    }

    @Test
    fun `свип хая с возвратом — сигнал ШОРТ`() {
        val (cs, lvl) = sweepScenario(down = false, reclaim = true)
        val st = Ihg2Structure.analyze(cs, cs.last().close)
        assertTrue(st.sweepUpReclaim)
        assertFalse(st.sweepDownReclaim)
        assertEquals(lvl, st.sweptLevel, lvl * 0.001)
        assertEquals(lvl * 0.999, st.reclaimPrice, lvl * 0.0005)
    }

    @Test
    fun `свип без возврата — закрытие за уровнем, сигнала нет`() {
        val (csD, _) = sweepScenario(down = true, reclaim = false)
        assertFalse("закрепление под лоу — пробой, а не свип",
            Ihg2Structure.analyze(csD, csD.last().close).sweepDownReclaim)
        val (csU, _) = sweepScenario(down = false, reclaim = false)
        assertFalse("закрепление над хаем — пробой, а не свип",
            Ihg2Structure.analyze(csU, csU.last().close).sweepUpReclaim)
    }

    @Test
    fun `vwapDev — знак отклонения цены от сессионного VWAP`() {
        val up = wave(48, 0.12)
        assertTrue(Ihg2Structure.analyze(up, up.last().close * 1.05).vwapDev > 0)
        assertTrue(Ihg2Structure.analyze(up, up.last().close * 0.95).vwapDev < 0)
    }

    // ── В. Ядро: окно разворота ─────────────────────────────────────────

    @Test
    fun `ядро - окно разворота само не входит а решение мозга подчиняется TTL`() {
        val events = mutableListOf<String>()
        val e = engine(events)
        e.updateContext(15.0, 1.0, 0.0, 0L, trendDir = -1, structConf = 3)
        e.applyBrain(listOf(Ihg2Cmd.SetRegime(Ihg2Regime.TREND_DOWN, "мозг")), t0)
        e.onPrice(100.0, t0)
        assertTrue(placedL(e).isEmpty())
        e.onSweepReclaim(IhgLegSide.LONG, 97.0, 96.5, t0 + 1_000)
        e.onPrice(99.0, t0 + 1_500)
        assertTrue("окно без EntryDecision остаётся наблюдением", placedL(e).isEmpty())
        ihg2Approve(e, listOf(ihg2TestDecision(IhgLegSide.LONG, t0 + 2_000, 97.0,
            regime = Ihg2Regime.TREND_DOWN)), t0 + 2_000)
        e.onPrice(99.0, t0 + 2_000)
        assertTrue("полный план мозга может использовать окно", placedL(e).isNotEmpty())
        assertTrue(e.state.value.structMarks.any { it.contains("SWEEP_L") })
        assertTrue(events.any { it.contains("🔱") })
        val snap = ihg2StateToJson(e.state.value, nowMs = t0 + 2_500)
        val e3 = engine()
        e3.restoreState(ihg2StateFromJson(snap)!!)
        assertEquals(t0 + 1_000 + Ihg2Engine.REVERSAL_WINDOW_MS, e3.state.value.revLUntilMs)
        assertTrue(e3.state.value.structMarks.any { it.contains("SWEEP_L") })
        e.onPrice(99.0, t0 + 1_000 + Ihg2Engine.REVERSAL_WINDOW_MS + 1_000)
        assertTrue("к истечению окна протухший план отозван", placedL(e).isEmpty())
    }
    @Test
    fun `ядро - окно разворота не отменяет страж ловушки`() {
        val e = engine()
        ihg2Approve(e, listOf(ihg2TestDecision(IhgLegSide.LONG, t0, 94.0,
            regime = Ihg2Regime.RANGE)), t0)
        e.onPrice(100.0, t0)
        assertTrue(placedL(e).isNotEmpty())
        e.setTrapGuard(capL = 95.0, floorS = 0.0, nowMs = t0 + 1_000)
        e.onSweepReclaim(IhgLegSide.LONG, 97.0, 96.5, t0 + 3_000)
        ihg2Approve(e, listOf(ihg2TestDecision(IhgLegSide.LONG, t0 + 3_000, 97.0,
            regime = Ihg2Regime.RANGE)), t0 + 3_000)
        e.setTrapGuard(capL = 95.0, floorS = 0.0, nowMs = t0 + 3_500)
        e.onPrice(99.0, t0 + 4_000)
        assertTrue("решение выше cap отклонено даже в окне разворота", placedL(e).isEmpty())
    }
    @Test
    fun `мозг - окно разворота не создаёт самостоятельный контртрендовый вход`() {
        val cfg = IhgConfig(id = "b313", symbol = "SWPUSDT", paperEquityUsdt = 1000.0)
        val st = ihg2RangeState(t0).copy(id = "b313", equity0 = 1000.0,
            regime = "TREND_DOWN", trendDir = -1, structConf = 3, htfDir = 0,
            revLLevel = 97.0, revLUntilMs = t0 + Ihg2Engine.REVERSAL_WINDOW_MS)
        fun longPlan(state: Ihg2State) = Ihg2Brain(cfg).evaluate(state, 0, 0, t0)
            .filterIsInstance<Ihg2Cmd.SetCampaignPlan>().single().plan
            ?.decisions?.filter { it.side == IhgLegSide.LONG }.orEmpty()
        val withWindow = longPlan(st)
        val withoutWindow = longPlan(st.copy(revLLevel = 0.0, revLUntilMs = 0L))
        assertEquals("одно лишь окно не должно менять решение без полного Directional-сетапа",
            withoutWindow, withWindow)
    }
    @Test
    fun `снимок R313 — структура, окна разворота и метки переживают round-trip, старый формат читается`() {
        val st = Ihg2State(id = "r313", structConf = 3,
            revLLevel = 97.0, revLUntilMs = t0 + 600_000,
            revSLevel = 101.0, revSUntilMs = t0 + 300_000,
            structMarks = listOf("$t0|SWEEP_L|96.5", "${t0 + 60_000}|CHOCH_UP|99.2"))
        val json = ihg2StateToJson(st, nowMs = t0)
        assertTrue(json.contains("\"sc\":3"))
        val back = ihg2StateFromJson(json)!!
        assertEquals(3, back.structConf)
        assertEquals(97.0, back.revLLevel, 1e-9)
        assertEquals(t0 + 600_000, back.revLUntilMs)
        assertEquals(101.0, back.revSLevel, 1e-9)
        assertEquals(t0 + 300_000, back.revSUntilMs)
        assertEquals(2, back.structMarks.size)
        assertTrue(back.structMarks[0].contains("SWEEP_L"))

        val o = JSONObject(json)
        listOf("sc", "rvl", "rvtl", "rvs", "rvts", "se").forEach { o.remove(it) }
        val old = ihg2StateFromJson(o.toString())!!
        assertEquals(0, old.structConf)
        assertEquals(0L, old.revLUntilMs)
        assertTrue(old.structMarks.isEmpty())
    }
}
