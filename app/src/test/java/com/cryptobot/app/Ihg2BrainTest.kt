package com.cryptobot.app

import com.cryptobot.app.engine.Ihg2Brain
import com.cryptobot.app.engine.Ihg2Cmd
import com.cryptobot.app.engine.IhgConfig
import com.cryptobot.app.engine.Ihg2CycleRecord
import com.cryptobot.app.engine.Ihg2Leg
import com.cryptobot.app.engine.Ihg2LegStatus
import com.cryptobot.app.engine.Ihg2State
import com.cryptobot.app.engine.IhgLegSide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R301: нейросеть IHG-2 — активна с первого тика, наследует арсенал
 * ликвидированного регулятора. Тесты чистой JVM-логики:
 *  - обучение EWMA на закрытых циклах (идемпотентно по cycleId);
 *  - размер ноги по тренду (в тренде растёт, против тренда тает — директива);
 *  - компенсатор зависшей стороны (противоположная нога ×1.4);
 *  - шаг: сужение под водой в тишине, раздвижка на тренде с плюсовой массой;
 *  - дистанция тейка доминирующей корзины;
 *  - досрочный выход из ножниц;
 *  - паузы сторон по радару манипуляций;
 *  - антиспам классов команд (CMD_GAP_MS);
 *  - персист опыта (export/import).
 */
class Ihg2BrainTest {

    private val cfg = IhgConfig(id = "t", symbol = "TESTUSDT")
    private val t0 = 1_700_000_000_000L

    private fun cycle(id: Long, side: IhgLegSide, net: Double, pain: Double = 0.0) =
        Ihg2CycleRecord(side = side, cycleId = id, openMs = t0, closeMs = t0 + 60_000,
            legs = 1, gross = net, fees = 0.0, funding = 0.0, net = net,
            maxFloatMinus = pain)

    private fun state(
        trendDir: Int = 0,
        adx: Double = 15.0,
        atrPct: Double = 0.3,
        floatL: Double = 0.0,
        floatS: Double = 0.0,
        frzL: Double = 0.0,
        frzS: Double = 0.0,
        cycles: List<Ihg2CycleRecord> = emptyList(),
        legs: List<Ihg2Leg> = emptyList(),
        cOpenMsL: Long = 0L,
        cOpenMsS: Long = 0L,
        brainPausedL: Boolean = false,
        brainPausedS: Boolean = false,
        structConf: Int = -1,
    ) = Ihg2State(id = "t", trendDir = trendDir, adx = adx, atrPct = atrPct,
        floatL = floatL, floatS = floatS, frzL = frzL, frzS = frzS,
        cycles = cycles,
        legs = legs, cOpenMsL = cOpenMsL, cOpenMsS = cOpenMsS,
        brainPausedL = brainPausedL, brainPausedS = brainPausedS,
        // R313: «тренд» мозга = подтверждённая структура; дефолт хелпера —
        // как дефолт ядра: направление задано — структура считается подтверждённой
        structConf = if (structConf >= 0) structConf else if (trendDir != 0) 2 else 0,
        lastPrice = 100.0)

    private fun filledLeg(id: Long, side: IhgLegSide, fill: Double) =
        Ihg2Leg(id = id, side = side, status = Ihg2LegStatus.FILLED,
            limitPrice = fill, qty = 1.0, fillPrice = fill, filledMs = t0)

    // ---------- обучение ----------

    @Test
    fun `learn идемпотентен по cycleId и копит опыт`() {
        val brain = Ihg2Brain(cfg)
        val st = state(cycles = listOf(
            cycle(1, IhgLegSide.LONG, 1.0), cycle(2, IhgLegSide.SHORT, -0.5)))
        brain.learn(st)
        brain.learn(st)   // повтор того же снимка — не учится дважды
        assertEquals(2, brain.learnedCycles)
        brain.learn(state(cycles = listOf(
            cycle(1, IhgLegSide.LONG, 1.0), cycle(2, IhgLegSide.SHORT, -0.5),
            cycle(3, IhgLegSide.LONG, 2.0))))
        assertEquals(3, brain.learnedCycles)
    }

    // ---------- размер ноги по тренду ----------

    @Test
    fun `тренд вверх усиливает лонг и тает шорт`() {
        val brain = Ihg2Brain(cfg)
        val cmds = brain.evaluate(state(trendDir = 1, adx = 30.0), 0, 0, t0)
        val legL = cmds.filterIsInstance<Ihg2Cmd.SetLegMul>()
            .first { it.side == IhgLegSide.LONG }
        val legS = cmds.filterIsInstance<Ihg2Cmd.SetLegMul>()
            .first { it.side == IhgLegSide.SHORT }
        assertEquals(Ihg2Brain.TREND_LEG_MUL, legL.mul, 1e-9)
        assertEquals(Ihg2Brain.AGAINST_LEG_MUL, legS.mul, 1e-9)
    }

    @Test
    fun `без тренда размеры ног не двигаются`() {
        val brain = Ihg2Brain(cfg)
        val cmds = brain.evaluate(state(trendDir = 0), 0, 0, t0)
        assertTrue(cmds.filterIsInstance<Ihg2Cmd.SetLegMul>().isEmpty())
    }

    @Test
    fun `проигрышный контекст по опыту режет ногу ещё сильнее`() {
        // 8 проигрышных циклов шорта против тренда (win EWMA → 0 < WIN_LO):
        // база 0.6 × win-риск 0.8 × отрицательный нетто/час 0.9 = 0.432
        val brain = Ihg2Brain(cfg)
        brain.learn(state(trendDir = 1,
            cycles = (1L..8L).map { cycle(it, IhgLegSide.SHORT, -1.0) }))
        val cmds = brain.evaluate(state(trendDir = 1, adx = 30.0), 0, 0, t0)
        val legS = cmds.filterIsInstance<Ihg2Cmd.SetLegMul>()
            .first { it.side == IhgLegSide.SHORT }
        assertEquals(Ihg2Brain.AGAINST_LEG_MUL * 0.8 * 0.9, legS.mul, 1e-9)
    }

    @Test
    fun `компенсатор зависшей стороны усиливает противоположную ногу`() {
        val brain = Ihg2Brain(cfg)
        // ШОРТ завис: минус глубже 2% эквити (1000) дольше 6ч
        val st = state(floatS = -25.0, cOpenMsS = t0 - 7 * 3_600_000L)
        val cmds = brain.evaluate(st, 0, 0, t0)
        val legL = cmds.filterIsInstance<Ihg2Cmd.SetLegMul>()
            .firstOrNull { it.side == IhgLegSide.LONG }
        assertTrue(legL != null && legL.mul >= Ihg2Brain.COUNTER_LEG_MUL)
    }

    // ---------- шаг ----------

    @Test
    fun `под водой в тишине шаг сужается`() {
        val brain = Ihg2Brain(cfg)
        // большинство ног лонга под водой (цена 100 < входов), ATR тихий
        val legs = listOf(
            filledLeg(1, IhgLegSide.LONG, 101.0),
            filledLeg(2, IhgLegSide.LONG, 102.0),
            filledLeg(3, IhgLegSide.LONG, 103.0))
        val cmds = brain.evaluate(state(atrPct = 0.2, legs = legs), 0, 0, t0)
        val step = cmds.filterIsInstance<Ihg2Cmd.SetStepMul>().firstOrNull()
        assertTrue(step != null && step.mul < 1.0)
    }

    @Test
    fun `тренд с плюсовой массой раздвигает шаг`() {
        val brain = Ihg2Brain(cfg)
        val cmds = brain.evaluate(
            state(trendDir = 1, adx = 35.0, floatL = 5.0, floatS = 1.0), 0, 0, t0)
        val step = cmds.filterIsInstance<Ihg2Cmd.SetStepMul>().firstOrNull()
        assertTrue(step != null && step.mul > 1.0)
    }

    // ---------- тейк ----------

    @Test
    fun `доминирующая корзина по тренду получает длинный тейк`() {
        val brain = Ihg2Brain(cfg)
        val cmds = brain.evaluate(
            state(trendDir = 1, adx = 30.0, frzL = 100.0, frzS = 20.0), 0, 0, t0)
        val tp = cmds.filterIsInstance<Ihg2Cmd.SetTpMul>().firstOrNull()
        assertTrue(tp != null && tp.mul == Ihg2Brain.TP_TREND_MUL)
    }

    @Test
    fun `доминирующая корзина против тренда держит тейк у пола`() {
        val brain = Ihg2Brain(cfg)
        val cmds = brain.evaluate(
            state(trendDir = 1, adx = 30.0, frzL = 20.0, frzS = 100.0), 0, 0, t0)
        // против тренда — target 1.0, а текущий brainTpMul уже 1.0 → команды нет
        assertTrue(cmds.filterIsInstance<Ihg2Cmd.SetTpMul>().isEmpty())
    }

    // ---------- радар манипуляций ----------

    @Test
    fun `вынос вверх ставит шорт на паузу`() {
        val brain = Ihg2Brain(cfg)
        val cmds = brain.evaluate(state(), 0, radarPrecursor = 1, t0)
        val p = cmds.filterIsInstance<Ihg2Cmd.PauseSide>().firstOrNull()
        assertTrue(p != null && p.side == IhgLegSide.SHORT && p.paused)
    }

    @Test
    fun `чистый радар снимает паузы сторон`() {
        val brain = Ihg2Brain(cfg)
        val cmds = brain.evaluate(
            state(brainPausedL = true, brainPausedS = true), 0, 0, t0)
        val un = cmds.filterIsInstance<Ihg2Cmd.PauseSide>().filter { !it.paused }
        assertEquals(2, un.size)
    }

    // ---------- антиспам ----------

    @Test
    fun `класс команды не повторяется чаще CMD_GAP_MS`() {
        val brain = Ihg2Brain(cfg)
        val st = state(trendDir = 1, adx = 30.0)
        val first = brain.evaluate(st, 0, 0, t0)
        assertTrue(first.filterIsInstance<Ihg2Cmd.SetLegMul>().isNotEmpty())
        // через 30с антиспам держит: состояние то же, а мозг молчит
        val second = brain.evaluate(st, 0, 0, t0 + 30_000L)
        assertTrue(second.filterIsInstance<Ihg2Cmd.SetLegMul>().isEmpty())
        // через 61с окно истекло — команда честно перевозбуждается
        // (ядро идемпотентно: тот же множитель оно не применяет повторно)
        val third = brain.evaluate(st, 0, 0, t0 + 61_000L)
        assertTrue(third.filterIsInstance<Ihg2Cmd.SetLegMul>().isNotEmpty())
    }

    // ---------- персист ----------

    @Test
    fun `опыт переживает export import`() {
        val brain = Ihg2Brain(cfg)
        brain.learn(state(trendDir = 1, cycles = (1L..5L).map { cycle(it, IhgLegSide.LONG, 1.0) }))
        val json = brain.exportJson()
        val brain2 = Ihg2Brain(cfg)
        brain2.importJson(json)
        assertEquals(5, brain2.learnedCycles)
        // повторный импорт тех же циклов не удваивает опыт
        brain2.learn(state(trendDir = 1, cycles = (1L..5L).map { cycle(it, IhgLegSide.LONG, 1.0) }))
        assertEquals(5, brain2.learnedCycles)
    }

    @Test
    fun `open risk отделяет закрытый результат и нормируется по времени с персистом`() {
        val brain = Ihg2Brain(cfg)
        val first = state(floatL = 2.0).copy(realizedPnl = 10.0,
            cFundingL = -0.5, estimatedExitCosts = 0.25)
        brain.evaluate(first, 0, 0, t0)
        val second = state(floatL = 3.0).copy(realizedPnl = 20.0,
            cFundingL = -0.5, estimatedExitCosts = 0.25)
        brain.evaluate(second, 0, 0, t0 + Ihg2Brain.OPEN_SAMPLE_MS)
        // Нетто-эквити выросло на 11, из них 10 — уже закрытый цикл.
        // Открытый результат +1 за 15 минут = +4 USDT/час.
        assertEquals(1, brain.learnedOpenSamples)
        assertEquals(4.0, brain.hourlyOpenNet, 1e-9)
        val json = brain.exportJson()
        assertTrue(json.contains("\"openReal\":20"))

        val restored = Ihg2Brain(cfg)
        restored.importJson(json)
        val third = state(floatL = 4.0).copy(realizedPnl = 20.0,
            cFundingL = -0.5, estimatedExitCosts = 0.25)
        restored.evaluate(third, 0, 0, t0 + 2 * Ihg2Brain.OPEN_SAMPLE_MS)
        assertEquals(2, restored.learnedOpenSamples)
        assertEquals(4.0, restored.hourlyOpenNet, 1e-9)
        assertTrue(restored.exportJson().contains("\"openReal\":20"))
    }

    @Test
    fun `нетто эквити не складывает закрытый funding повторно`() {
        val st = state(floatL = 2.0, floatS = -0.5).copy(realizedPnl = 10.0,
            fundingPaid = 5.0, cFundingL = -1.0, cFundingS = 0.25,
            estimatedExitCosts = 0.5)
        assertEquals(10.25, st.netPnl(), 1e-9)
        assertEquals(1010.25, st.netEquity(), 1e-9)
    }

    @Test
    fun `битый json опыта не роняет мозг`() {
        val brain = Ihg2Brain(cfg)
        brain.importJson("{битый json")
        assertEquals(0, brain.learnedCycles)
        brain.importJson(null)
        assertEquals(0, brain.learnedCycles)
    }

    // ---------- строка карточки ----------

    @Test
    fun `note честно показывает наблюдение без множителей`() {
        val brain = Ihg2Brain(cfg)
        val n = brain.note(state())
        assertTrue(n.contains("ХЕДЖ-ПОИСК"))
        assertTrue(n.contains("опыт 0 циклов"))
    }
}
