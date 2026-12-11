package com.cryptobot.app

import com.cryptobot.app.bybit.BybitApi
import com.cryptobot.app.bybit.BybitEnv
import com.cryptobot.app.data.ActaConfig
import com.cryptobot.app.data.ActaParams
import com.cryptobot.app.data.Candle
import com.cryptobot.app.data.Side
import com.cryptobot.app.data.actaEvGate
import com.cryptobot.app.engine.ActaBotEngine
import com.cryptobot.app.indicators.ActaRegime
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs

/**
 * R85: оживление бота АЦТА по инструкции «Анализ АЦТА» (пункты Б1–Б6).
 *
 * Диагноз инструкции: бот «практически ничего не делает» — не зависание, а
 * перкалиброванная система вето: EV-гейт 2× издержек запирал весь рынок при
 * ATR 5m < ~0.11%; классификатор (TREND только при ADX>25, CHOP при CHOP>61.8,
 * фандинг-окно ±5 мин ×3 в сутки) сужал торгуемое окно; порог консенсуса 0.5
 * завышен относительно собственной спецификации [0.45; 0.65]; maker-only вход
 * «не догонял» тренд (серии NO_FILL); блокировки (карантин 24ч, кулдаун 20 баров)
 * надолго гасили бота и были невидимы в UI.
 *
 * Покрываемое:
 *  Б1) EV-гейт: вето только при эдже < 1× издержек; 1×..1.5× — мягкий режим
 *      (половинный размер); ≥1.5× — полный размер (прежний множитель 2× отменён);
 *  Б2) классификатор: TREND_ADX_MIN=20, CHOP_HARD=66, фандинг-окно ±2 мин;
 *  Б3) thrIn=0.45 (дефолт), константы Б5: карантин 4ч, кулдаун после стопа 10 баров,
 *      эскалация после 2 NO_FILL (Б4);
 *  Б1-инт) спокойный тренд (ATR ≈ 0.1%), ранее запертый FEES_GT_EDGE, даёт вход;
 *  Б4-инт) в убегающем тренде после 2 NO_FILL третья попытка — тейкер, позиция
 *      открывается; таймер кулдауна виден на карточке (Б5);
 *  Б6) последний код отказа виден в состоянии (lastReject) — «бот молчит» снято.
 */
class ActaRevivalR85Test {

    private val t0 = 1_700_000_000_000L

    // ---------- Б1: EV-гейт — границы зон ----------

    @Test
    fun `EV-гейт вето только ниже 1х издержек, мягкая зона до полутора издержек, полный размер выше`() {
        val cost = 0.156   // fallback: (maker 0.02 + taker 0.055 + спред 0.02 + slip 0.03) × 1.25
        assertEquals("эдж 0.99× издержек — вето", 0, actaEvGate(cost * 0.99, cost))
        assertEquals("эдж ровно 1× издержек — уже не вето", 1, actaEvGate(cost, cost))
        assertEquals("эдж 1.2× издержек — мягкий режим", 1, actaEvGate(cost * 1.2, cost))
        assertEquals("эдж ровно 1.5× издержек — полный размер", 2, actaEvGate(cost * 1.5, cost))
        assertEquals("эдж 2× издержек — полный размер", 2, actaEvGate(cost * 2.0, cost))
    }

    // ---------- Б2: классификатор режимов ----------

    private fun feat(adx: Double, chop: Double, ema50Dir: Int, mtf: Long = Long.MAX_VALUE) =
        ActaRegime.Features(
            barTs = t0, price = 100.0, adx = adx, chop = chop,
            bbw = 2.0, bbwPctl = 50.0, atrAbs = 0.1, atrPct = 0.1, atrPctl = 50.0,
            spreadPct = 0.0, volRatio = 1.0, fundingRate = 0.0,
            minutesToFunding = mtf, ema50Dir = ema50Dir,
            bbUpper = 101.0, bbMid = 100.0, bbLower = 99.0)

    @Test
    fun `классификатор смягчён — умеренный тренд ADX 20-25 торгуется, CHOP с 66, фандинг окно 2 мин`() {
        assertEquals(20.0, ActaRegime.TREND_ADX_MIN, 1e-9)
        assertEquals(66.0, ActaRegime.CHOP_HARD, 1e-9)
        assertEquals(2L, ActaRegime.FUNDING_VETO_MIN)

        // ADX 22 (между старым 25 и новым 20) + CHOP 40 → TREND_UP (ранее — не TREND)
        assertEquals(ActaRegime.Regime.TREND_UP,
            ActaRegime.classifyRaw(feat(adx = 22.0, chop = 40.0, ema50Dir = 1)))
        // CHOP 63 (между старым 61.8 и новым 66), слабый ADX → RANGE, а не «пила»
        assertEquals(ActaRegime.Regime.RANGE,
            ActaRegime.classifyRaw(feat(adx = 10.0, chop = 63.0, ema50Dir = 0)))
        // Фандинг-окно ±2 мин: ±1 мин — HIGH_RISK; ±3 мин — уже нет (ранее ±5 ловило)
        assertEquals("funding", ActaRegime.highRiskTrigger(feat(30.0, 30.0, 1, mtf = 1)))
        assertEquals("funding", ActaRegime.highRiskTrigger(feat(30.0, 30.0, 1, mtf = -1)))
        assertNull(ActaRegime.highRiskTrigger(feat(30.0, 30.0, 1, mtf = 3)))
        assertNull(ActaRegime.highRiskTrigger(feat(30.0, 30.0, 1, mtf = -3)))
        assertEquals(ActaRegime.Regime.HIGH_RISK,
            ActaRegime.classifyRaw(feat(30.0, 30.0, 1, mtf = 1)))
    }

    // ---------- Б3/Б5/Б4: дефолты и константы ----------

    @Test
    fun `дефолт порога консенсуса 0,45 и константы блокировок R85`() {
        assertEquals(0.45, ActaParams().thrIn, 1e-9)
        assertEquals(4 * 3600_000L, ActaBotEngine.QUARANTINE_MS)
        assertEquals(10, ActaBotEngine.COOLDOWN_AFTER_STOP)
        assertEquals(2, ActaBotEngine.NO_FILL_TAKER_AFTER)
    }

    // ---------- интеграционный харнесс (paper, синтетические свечи) ----------

    private fun to15m(c5: List<Candle>): List<Candle> {
        val out = ArrayList<Candle>()
        var i = 0
        while (i + 2 < c5.size) {
            val g = c5.subList(i, i + 3)
            out += Candle(g[0].startTime, g[0].open, g.maxOf { it.high },
                g.minOf { it.low }, g[2].close, g.sumOf { it.volume })
            i += 3
        }
        return out
    }

    /** Спокойный тренд: ATR 5m ≈ 0.25–0.35%, объёмы ≥1.5× SMA20. Реанимация
     *  (Этапы 1–2): ATR 0.1% новым fee-полом 4×(maker+taker)=0.30% законно
     *  отсекается (TP1 0.16% < пола) — «спокойность» больше не оправдание
     *  убыточного круга; EV-гейт 1×/1.5× при этом не запирает рынок. */
    private fun calmTrendCandles(n: Int, seed: Long = 11): List<Candle> {
        val rnd = Random(seed)
        val out = ArrayList<Candle>(n)
        var p = 100.0
        var ts = t0
        repeat(n) {
            val o = p
            val c = p * (1 + 0.0008 + rnd.nextGaussian() * 0.0022)
            val h = maxOf(o, c) * (1 + abs(rnd.nextGaussian()) * 0.0008)
            val l = minOf(o, c) * (1 - abs(rnd.nextGaussian()) * 0.0008)
            out += Candle(ts, o, h, l, c, 160.0 * (1 + abs(rnd.nextGaussian()) * 0.4))
            p = c
            ts += ActaBotEngine.BAR_MS
        }
        return out
    }

    /** Убегающий тренд: строго вверх ≥ +0.25%/бар — maker-лимит никогда не
     *  догоняется; ATR и объёмы проходят гейты реанимации (Этапы 1–2). */
    private fun runawayCandles(n: Int, seed: Long = 7): List<Candle> {
        val rnd = Random(seed)
        val out = ArrayList<Candle>(n)
        var p = 100.0
        var ts = t0
        repeat(n) {
            val o = p
            val c = p * (1 + 0.0025 + abs(rnd.nextGaussian()) * 0.0006)
            val h = maxOf(o, c) * (1 + abs(rnd.nextGaussian()) * 0.0003)
            val l = o * (1 + 0.0005)   // лоу выше прошлого закрытия — отката к лимиту нет
            out += Candle(ts, o, h, l, c, 160.0 * (1 + abs(rnd.nextGaussian()) * 0.4))
            p = c
            ts += ActaBotEngine.BAR_MS
        }
        return out
    }

    private fun newEngine(events: MutableList<String>): ActaBotEngine {
        val engine = ActaBotEngine(
            ActaConfig(id = "r85", symbol = "TESTUSDT", paperMode = true),
            BybitApi("", "", BybitEnv.MAINNET),
        ) { events += it }
        engine.start()
        return engine
    }

    @Test
    fun `спокойный тренд больше не заперт EV-гейтом — вход происходит (Б1)`() = runBlocking {
        val events = mutableListOf<String>()
        val engine = newEngine(events)
        val candles = calmTrendCandles(900)
        var entered = false
        for (i in 60 until candles.size) {
            val window = candles.subList(0, i + 1)
            engine.onCandles5(window)
            engine.onCandles15(to15m(window))
            val now = window.last().startTime + ActaBotEngine.BAR_MS
            engine.onTick(window.last().close, 0.005, now)
            engine.state.value.pending?.let { p ->
                val cross = if (p.side == Side.BUY) p.limitPrice * 0.999 else p.limitPrice * 1.001
                engine.onTick(cross, 0.005, now + 1_000)
            }
            if (engine.state.value.pos != null) { entered = true; break }
        }
        assertTrue(
            "на спокойном тренде (ATR≈0.3%, выше fee-пола) вход не произошёл; " +
                "события: ${events.takeLast(6)}; журнал: " +
                engine.state.value.cycles.take(6).map { it.action + ":" + it.note },
            entered)
        assertTrue("событие открытия позиции должно быть в журнале событий",
            events.any { it.contains("открыт @") })
    }

    @Test
    fun `после 2 NO_FILL третья попытка тейкером — вход в убегающем тренде (Б4), кулдаун виден (Б5)`() = runBlocking {
        val events = mutableListOf<String>()
        val engine = newEngine(events)
        val candles = runawayCandles(900)
        var entered = false
        var sawCooldownBlock = false
        for (i in 60 until candles.size) {
            val window = candles.subList(0, i + 1)
            engine.onCandles5(window)
            engine.onCandles15(to15m(window))
            val now = window.last().startTime + ActaBotEngine.BAR_MS
            engine.onTick(window.last().close, 0.005, now)
            // лимит НЕ пересекаем — рынок убегает, maker не исполняется (NO_FILL)
            if (engine.state.value.blocksText.contains("кулдаун")) sawCooldownBlock = true
            if (engine.state.value.pos != null) { entered = true; break }
        }
        assertTrue(
            "убегающий тренд: вход тейкером не состоялся; события: ${events.takeLast(8)}; " +
                "журнал: ${engine.state.value.cycles.take(8).map { it.action + ":" + it.note }}",
            entered)
        assertTrue("должно быть ≥2 NO_FILL до эскалации: $events",
            events.count { it.contains("NO_FILL") } >= 2)
        assertTrue("должна быть эскалация ТЕЙКЕРОМ: $events",
            events.any { it.contains("эскалация") && it.contains("ТЕЙКЕР") })
        assertTrue("таймер кулдауна должен показываться на карточке (Б5)",
            sawCooldownBlock)
        assertTrue("вход зафиксирован как тейкер (пометка maker→тейкер в событии открытия)",
            events.any { it.contains("открыт @") && it.contains("тейкер") })
    }

    @Test
    fun `последний отказ виден в состоянии карточки (Б6)`() = runBlocking {
        val events = mutableListOf<String>()
        val engine = newEngine(events)
        engine.onTick(100.0, 0.005, t0)
        val st = engine.state.value
        assertTrue("lastReject должен объяснять молчание бота: '${st.lastReject}'",
            st.lastReject.contains("WAIT_DATA"))
        assertTrue("строка состояния несёт диагностику: '${st.message}'",
            st.message.contains("WAIT_DATA") || st.message.contains("SCAN") ||
                st.message.contains("нет данных"))
    }
}
