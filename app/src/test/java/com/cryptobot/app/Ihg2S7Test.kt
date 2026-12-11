package com.cryptobot.app

import com.cryptobot.app.engine.*
import com.cryptobot.app.rescue.S7Calc
import com.cryptobot.app.rescue.S7Plan
import org.junit.Assert.*
import org.junit.Test

/**
 * Регрессия R319 «СЛОН» (7.12.88/vc337) — S7 «Выход из ножниц», ручной контур:
 *
 *  · S7Calc: k_нужн = d/reach − 1 (замок ZEC 1330/1218 → k≈8.20), безубыток
 *    нетто с комиссиями и фандингом, k_безоп по марже и буферу боли,
 *    «ждём цену X», нога пилы по производной флота — ноль индикаторов;
 *  · ядро: ручной тейк важнее авторесчёта и множителя мозга, сгорает с
 *    корзиной; щит S7 стопит новые входы и авто-разводы, тейки живых корзин
 *    работают; выстрел без кулдауна и без счётчиков доз, тейк безубытка
 *    вступает ПОСЛЕ филла (СИМ — синхронно);
 *  · персист: ручной тейк/щит/план переживают рестарт;
 *  · приёмка: замок ZEC (Л 1330 / Ш 1160.8, цена 1218) — выстрел в ЛОНГ,
 *    тейк безубытка, закрытие по тейку даёт нетто ≈ 0, ШОРТ не тронут.
 */
class Ihg2S7Test {

    private val t0 = 1_791_600_000_000L

    private fun engine(
        id: String = "s7",
        symbol: String = "ZECUSDT",
        events: MutableList<String> = mutableListOf(),
    ): Ihg2Engine {
        val e = Ihg2Engine(IhgConfig(id = id, symbol = symbol, leverage = 10,
            paperEquityUsdt = 10_000.0, autoLegSizing = false, legMarginUsdt = 10.0)) { events.add(it) }
        e.updateContext(15.0, 1.0, 0.0, 0L, 0)
        return e
    }

    /** Зависшая корзина из одной ноги с честной maker-комиссией входа. */
    private fun fossilLeg(idLeg: Long, side: IhgLegSide, avg: Double, qty: Double,
                          makerFee: Double = 0.0002) = Ihg2Leg(
        id = idLeg, side = side, status = Ihg2LegStatus.FILLED,
        limitPrice = avg, qty = qty, fillPrice = avg,
        placedMs = t0 - 3_600_000L, filledMs = t0 - 3_600_000L,
        feesEntry = qty * avg * makerFee, cycleId = 1)

    private fun lockZec(events: MutableList<String> = mutableListOf()): Ihg2Engine {
        val e = engine(events = events)
        val st = Ihg2State(id = "s7", lastPrice = 1218.0,
            legs = listOf(
                fossilLeg(1, IhgLegSide.LONG, 1330.0, 1.0),
                fossilLeg(2, IhgLegSide.SHORT, 1160.8, 1.0)))
        assertTrue(e.restoreState(st))
        e.activate()
        e.onPrice(1218.0, t0)
        return e
    }

    // ═══ S7Calc: холодная арифметика ═══

    @Test
    fun `k_нужн замка ZEC - 8,2 объёма доводят среднюю до 1 проц от цены`() {
        val k = S7Calc.kNeeded(isLong = true, avg = 1330.0, price = 1218.0, reachPct = 1.0)
        assertEquals(8.195, k, 0.001)
        // самосогласованность: новая средняя ровно в зоне досягаемости
        val avgNew = S7Calc.avgAfter(1330.0, 1.0, 1.0 * k, 1218.0)
        assertEquals(0.01, (avgNew - 1218.0) / 1218.0, 1e-9)
    }

    @Test
    fun `k_нужн шорта - зеркальная геометрия`() {
        val k = S7Calc.kNeeded(isLong = false, avg = 1160.8, price = 1218.0, reachPct = 1.0)
        val avgNew = S7Calc.avgAfter(1160.8, 1.0, 1.0 * k, 1218.0)
        assertEquals(0.01, (1218.0 - avgNew) / 1218.0, 1e-9)
    }

    @Test
    fun `безубыток нетто учитывает комиссии и фандинг`() {
        // лонг: X(1−f)Q = AQ + feesIn − funding
        val be = S7Calc.breakevenTp(isLong = true, qtyTotal = 2.0, avgTotal = 100.0,
            feesInTotal = 0.05, exitFeeRate = 0.0002, fundingSigned = 0.0)
        val net = (be - 100.0) * 2.0 - 0.05 - be * 2.0 * 0.0002
        assertEquals(0.0, net, 1e-9)
        // шорт с положительным фандингом: безубыток выше средней на фандинг
        val beS = S7Calc.breakevenTp(isLong = false, qtyTotal = 2.0, avgTotal = 100.0,
            feesInTotal = 0.05, exitFeeRate = 0.0002, fundingSigned = 0.10)
        val netS = (100.0 - beS) * 2.0 - 0.05 - beS * 2.0 * 0.0002 + 0.10
        assertEquals(0.0, netS, 1e-9)
    }

    @Test
    fun `k_безоп - маржа и буфер боли, жёсткая стена только у пола эквити`() {
        val p = S7Calc.Params()
        // маржа связывает: 500 свободных ×10 плечо / 1218 номинала = 4.105
        val kS = S7Calc.kSafe(qty = 1.0, price = 1218.0, leverage = 10,
            equity = 10_000.0, freeMargin = 500.0, params = p)
        assertEquals(4.105, kS, 0.01)
        // буфер боли связывает при жирной марже
        val kS2 = S7Calc.kSafe(qty = 10.0, price = 1218.0, leverage = 10,
            equity = 10_000.0, freeMargin = 1_000_000.0, params = p)
        assertEquals((5000.0 / (0.05 * 10.0 * 1218.0)) - 1.0, kS2, 1e-6)
        // жёсткая стена: потеря буфера уносит половину эквити
        // (k=8.2 на объёме 10: −0.05·(1+8.2)·10·1218 ≈ −5600 ≤ −5000 пола)
        val wall = S7Calc.shot(true, 10.0, 1330.0, 1218.0, 0.0, 0.0, 0.0002, 10,
            equity = 10_000.0, freeMargin = 1_000_000.0, params = p)
        assertTrue(wall.hardWall)
        assertFalse(wall.possible)
    }

    @Test
    fun `ждём цену X - на ней k_нужн сравнивается с k_безоп`() {
        val p = S7Calc.Params()
        val kS = 4.105
        val x = S7Calc.waitPrice(isLong = true, avg = 1330.0, reachPct = 1.0, kSafe = kS)
        assertTrue(x in 1218.0..1330.0)   // ждём роста к средней
        val kAtX = S7Calc.kNeeded(true, 1330.0, x, 1.0)
        assertEquals(kS, kAtX, 0.01)
        // шорт: ждём снижения (k_безоп=2 < текущего k_нужн=3.7 — ждать есть смысл)
        val xS = S7Calc.waitPrice(isLong = false, avg = 1160.8, reachPct = 1.0, kSafe = 2.0)
        assertTrue(xS in 1160.8..1218.0)
        assertEquals(2.0, S7Calc.kNeeded(false, 1160.8, xS, 1.0), 0.01)
    }

    @Test
    fun `нога пилы по производной флота лонга`() {
        val hist = listOf(
            t0 - 120_000L to -170.0,
            t0 - 60_000L to -169.0,
            t0 - 30_000L to -167.0,
            t0 to -165.0)
        val (dir, rate) = S7Calc.legDir(hist, t0, windowMs = 60_000L)
        assertEquals(1, dir)   // флот лонга растёт → нога вверх
        assertTrue(rate > 0)
        // разворот вниз
        val down = listOf(t0 - 60_000L to -160.0, t0 to -163.0)
        assertEquals(-1, S7Calc.legDir(down, t0, 60_000L).first)
        // шум в мёртвой зоне — не нога
        val flat = listOf(t0 - 60_000L to -160.0, t0 to -160.3)
        assertEquals(0, S7Calc.legDir(flat, t0, 60_000L).first)
    }

    // ═══ Ядро: ручной тейк, щит, выстрел ═══

    @Test
    fun `ручной тейк важнее авторесчёта и множителя мозга, сгорает с корзиной`() {
        val e = engine(symbol = "TESTUSDT")
        e.restoreState(Ihg2State(id = "s7", lastPrice = 99.0,
            legs = listOf(fossilLeg(1, IhgLegSide.LONG, 100.0, 1.0))))
        e.activate()
        e.onPrice(99.0, t0)
        e.setManualTp(IhgLegSide.LONG, 101.5, "тест")
        assertEquals(101.5, e.state.value.tpL, 1e-9)
        // множитель мозга не двигает ручную цель
        e.applyBrain(listOf(Ihg2Cmd.SetTpMul(2.0, "мозг")), t0 + 1000)
        assertEquals(101.5, e.state.value.tpL, 1e-9)
        // и режим ВЫХОДА не двигает
        e.applyBrain(listOf(Ihg2Cmd.SetExitMode(IhgLegSide.LONG, true, "тест")), t0 + 2000)
        assertEquals(101.5, e.state.value.tpL, 1e-9)
        // снятие ручной цели — возврат к авторесчёту
        e.setManualTp(IhgLegSide.LONG, 0.0, "снятие")
        assertTrue(e.state.value.tpL > 0 && e.state.value.tpL != 101.5)
        // ручной тейк сгорает с корзиной
        e.setManualTp(IhgLegSide.LONG, 99.5, "осознанный минус")
        e.onPrice(99.6, t0 + 3000)   // выше тейка 99.5 → закрытие
        assertEquals(0.0, e.state.value.qtyL, 1e-9)
        assertEquals(0.0, e.state.value.manualTpL, 1e-9)
    }

    @Test
    fun `щит S7 стопит новые входы, тейки работают`() {
        val events = mutableListOf<String>()
        val e = lockZec(events)
        assertTrue("живой замок не получает автономную доливку",
            e.state.value.legs.none { it.status == Ihg2LegStatus.PLACED })
        e.setS7Shield(true, "тест")
        ihg2Approve(e, listOf(
            ihg2TestDecision(IhgLegSide.LONG, t0 + 5000, 1217.0, regime = Ihg2Regime.RANGE),
            ihg2TestDecision(IhgLegSide.SHORT, t0 + 5000, 1219.0, regime = Ihg2Regime.RANGE)),
            t0 + 5000)
        e.onPrice(1218.0, t0 + 5000)
        assertTrue("под щитом висящих входов нет",
            e.state.value.legs.none { it.status == Ihg2LegStatus.PLACED })
        // R364: авто-развод упразднён вместе с командой ForcePairUnwind.
        // тейк живой корзины под щитом исполняется
        e.setManualTp(IhgLegSide.SHORT, 1210.0, "тест")
        e.onPrice(1209.0, t0 + 8000)
        assertEquals("шорт закрылся по ручному тейку под щитом", 0.0, e.state.value.qtyS, 1e-9)
        assertTrue(e.state.value.qtyL > 0)
        // После снятия щита исполняется только ещё свежее решение мозга.
        e.setS7Shield(false, "тест")
        ihg2Approve(e, listOf(ihg2TestDecision(IhgLegSide.SHORT, t0 + 9000, 1210.0,
            regime = Ihg2Regime.RANGE)), t0 + 9000)
        e.onPrice(1209.0, t0 + 9000)
        assertTrue(e.state.value.legs.any {
            it.side == IhgLegSide.SHORT && it.status == Ihg2LegStatus.PLACED })
        assertTrue("живой лонг по-прежнему без новой дозы", e.state.value.legs.none {
            it.side == IhgLegSide.LONG && it.status == Ihg2LegStatus.PLACED })
        assertTrue(events.any { it.contains("🐘") })
    }

    @Test
    fun `щит S7 сам блокирует свежее решение на пустой стороне`() {
        val e = engine(symbol = "TESTUSDT")
        e.activate()
        val d = ihg2TestDecision(IhgLegSide.LONG, t0, 99.0,
            regime = Ihg2Regime.RANGE, ttlMs = 120_000L)
        e.setS7Shield(true, "тест")
        ihg2Approve(e, listOf(d), t0)
        e.onPrice(100.0, t0)
        assertTrue(e.state.value.legs.isEmpty())
        e.setS7Shield(false, "тест")
        ihg2Approve(e, listOf(d), t0 + 1_000)
        e.onPrice(100.0, t0 + 1_000)
        assertTrue(e.state.value.legs.any { it.status == Ihg2LegStatus.PLACED })
    }

    @Test
    fun `выстрел S7 - без кулдауна и счётчиков доз, отказ без корзины`() {
        val e = lockZec()
        // без корзины стороны — отказ (выстрел не рождает позицию с нуля)
        val empty = engine(symbol = "TESTUSDT")
        empty.restoreState(Ihg2State(id = "s7", lastPrice = 100.0,
            legs = listOf(fossilLeg(1, IhgLegSide.LONG, 101.0, 1.0))))
        empty.activate(); empty.onPrice(100.0, t0)
        assertFalse(empty.applyS7Shot(IhgLegSide.SHORT, 1.0, 100.0, t0, "тест"))
        // два выстрела подряд — кулдауна нет (судья — пользователь)
        assertTrue(e.applyS7Shot(IhgLegSide.LONG, 2.0, 1218.0, t0 + 1000, "первый"))
        assertTrue(e.applyS7Shot(IhgLegSide.LONG, 1.0, 1217.0, t0 + 61_000L, "добор"))
        assertEquals("счётчик доз мозга не тронут", 0, e.state.value.dosesL)
        // R368: выстрелы — buy-тейкер с проскальзыванием; средняя по честным филам
        val f1 = SimFillModel.takerFill(true, 1218.0).price
        val f2 = SimFillModel.takerFill(true, 1217.0).price
        assertEquals((1330.0 + 2 * f1 + f2) / 4.0, e.state.value.avgL, 1e-6)
    }

    @Test
    fun `персист - ручной тейк и щит переживают рестарт, легаси отвергнут`() {
        val e = lockZec()
        e.setS7Shield(true, "тест")
        e.setManualTp(IhgLegSide.LONG, 1231.0, "тест")
        val json = ihg2StateToJson(e.exportState(), t0)
        val back = ihg2StateFromJson(json)!!
        assertEquals(1231.0, back.manualTpL, 1e-9)
        assertTrue(back.s7Shield)
        // рестарт в новое ядро
        val e2 = engine()
        assertTrue(e2.restoreState(back))
        assertEquals(1231.0, e2.state.value.manualTpL, 1e-9)
        assertTrue(e2.state.value.s7Shield)
        // R364: легаси-снимок без версии схемы жёстко отвергается
        assertTrue(ihg2StateFromJson(
            """{"id":"s7","run":false,"lp":1218.0,"legs":[]}""") == null)
    }

    @Test
    fun `план S7 - круг JSON переживает перезапуск`() {
        val p = S7Plan(botId = "s7", symbol = "ZECUSDT", armedMs = t0,
            side = "L", shots = 2, lastShotQty = 8.195, lastShotPrice = 1218.0,
            lastShotMs = t0, breakevenTp = 1231.05, maxFavorablePct = 0.4,
            maxAdversePct = 1.1, painLogged = true)
        val back = S7Plan.fromJson(p.toJson())!!
        assertEquals(p, back)
        assertNull(S7Plan.fromJson("битая строка"))
    }

    // ═══ Приёмка: замок ZEC 1330/1160.8 по цене 1218 ═══

    @Test
    fun `приёмка ЗЕЦ - выстрел в лонг, тейк безубытка, нетто ноль, шорт цел`() {
        val events = mutableListOf<String>()
        val e = lockZec(events)
        val st0 = e.state.value
        // инвариант замка: флот ядра нетто комиссий входа
        // (Л: (1218−1330)−0.266; Ш: (1160.8−1218)−0.23216)
        assertEquals(-112.266, st0.floatL, 0.01)
        assertEquals(-57.43216, st0.floatS, 0.01)

        // холодный расчёт выстрела (как на панели): комиссии входа =
        // накопленные по ноге + тейкер самого выстрела (зеркало tickS7).
        // R368: SIM-фил выстрела — buy-тейкер с проскальзыванием; панель считает
        // по той же честной цене, иначе «нетто ноль» на тейке расходится.
        val shotFill = SimFillModel.takerFill(true, 1218.0).price
        val feesInL = st0.legs.filter { it.status == Ihg2LegStatus.FILLED &&
            it.side == IhgLegSide.LONG }.sumOf { it.feesEntry }
        val kN = S7Calc.kNeeded(true, st0.avgL, shotFill, 1.0)
        val feeShot = st0.qtyL * kN * shotFill * 0.00055   // тейкер выстрела
        val calc = S7Calc.shot(true, st0.qtyL, st0.avgL, shotFill,
            feesInTotal = feesInL + feeShot, fundingSigned = 0.0,
            exitFeeRate = 0.0002, leverage = 10,
            equity = 10_000.0, freeMargin = 9_000.0, params = S7Calc.Params())
        assertTrue("выстрел возможен", calc.possible)
        // R368: k от честного тейкер-фила (1218.365), не от голого тика
        assertEquals(8.163, calc.kNeeded, 0.01)

        // ВЫСТРЕЛ (кнопка пользователя): тейк безубытка вступает после филла
        e.setS7Shield(true, "контур S7")
        assertTrue(e.applyS7Shot(IhgLegSide.LONG, calc.addQty, 1218.0, t0 + 1000,
            "S7 выстрел", tpAfterFill = calc.breakevenTp))
        val st1 = e.state.value
        assertEquals(calc.avgAfter, st1.avgL, 0.01)
        assertEquals(calc.breakevenTp, st1.tpL, 1e-6)
        assertEquals(calc.breakevenTp, st1.manualTpL, 1e-6)
        // мозг не сдвигает ручную цель
        e.applyBrain(listOf(Ihg2Cmd.SetTpMul(1.5, "мозг")), t0 + 2000)
        assertEquals(calc.breakevenTp, e.state.value.tpL, 1e-6)

        // нога вверх: цена касается тейка — ЛОНГ закрывается в ноль (±копейка)
        e.onPrice(calc.breakevenTp + 0.01, t0 + 30 * 60_000L)
        val st2 = e.state.value
        assertEquals("лонг закрыт по тейку", 0.0, st2.qtyL, 1e-9)
        val closedLong = st2.cycles.lastOrNull { it.side == IhgLegSide.LONG }!!
        assertEquals("нетто цикла лонга ≈ безубыток", 0.0, closedLong.net, 0.02)
        // шорт не тронут, щит жив, ручной тейк сгорел с корзиной
        assertEquals(1.0, st2.qtyS, 1e-9)
        assertEquals(1160.8, st2.avgS, 1e-9)
        assertTrue(st2.s7Shield)
        assertEquals(0.0, st2.manualTpL, 1e-9)
        assertTrue(events.any { it.contains("🐘") && it.contains("S7 выстрел") })
        assertTrue(st2.events.any { it.contains("🐘") })
    }
}
