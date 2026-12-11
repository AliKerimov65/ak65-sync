package com.cryptobot.app

import com.cryptobot.app.bybit.BybitApi
import com.cryptobot.app.bybit.BybitEnv
import com.cryptobot.app.data.ActaConfig
import com.cryptobot.app.data.Candle
import com.cryptobot.app.data.Side
import com.cryptobot.app.engine.ActaBotEngine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import java.util.Random

/**
 * Регрессионный тест жалобы «АЦТА работает, журнал пишется, но входов нет».
 * Прогоняет движок в paper-режиме на синтетических свечах:
 *  1) восходящий тренд с волатильностью ликвидного альта → вход ДОЛЖЕН произойти;
 *  2) нехватка истории (<60 закрытых 5m баров) → диагностика WAIT_BARS в журнале/статусе,
 *     а не молчание.
 */
class ActaEngineCycleTest {

    private fun trendCandles(n: Int, seed: Long = 42): List<Candle> {
        val rnd = Random(seed)
        val out = ArrayList<Candle>(n)
        var p = 100.0
        var ts = 1_700_000_000_000L
        repeat(n) {
            val o = p
            val c = p * (1 + 0.0008 + rnd.nextGaussian() * 0.003)
            val h = maxOf(o, c) * (1 + abs(rnd.nextGaussian()) * 0.001)
            val l = minOf(o, c) * (1 - abs(rnd.nextGaussian()) * 0.001)
            out += Candle(ts, o, h, l, c, 100.0 * (1 + abs(rnd.nextGaussian()) * 0.3))
            p = c
            ts += ActaBotEngine.BAR_MS
        }
        return out
    }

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

    private fun newEngine(events: MutableList<String>): ActaBotEngine {
        val engine = ActaBotEngine(
            ActaConfig(id = "t1", symbol = "TESTUSDT", paperMode = true),
            BybitApi("", "", BybitEnv.MAINNET),
        ) { events += it }
        engine.start()
        return engine
    }

    @Test
    fun statusIsRunningImmediatelyAfterStart() {
        val engine = newEngine(mutableListOf())
        assertEquals("RUNNING", engine.state.value.status)
    }

    @Test
    fun uptrendLeadsToEntry() = runBlocking {
        val events = mutableListOf<String>()
        val engine = newEngine(events)
        val candles = trendCandles(700)
        var entered = false
        for (i in 60 until candles.size) {
            val window = candles.subList(0, i + 1)
            engine.onCandles5(window)
            engine.onCandles15(to15m(window))
            val now = window.last().startTime + ActaBotEngine.BAR_MS // бар только что закрылся
            engine.onTick(window.last().close, 0.005, now)
            engine.state.value.pending?.let { p ->
                // paper: цена прошла сквозь maker-лимит → консервативное исполнение
                val cross = if (p.side == Side.BUY) p.limitPrice * 0.999 else p.limitPrice * 1.001
                engine.onTick(cross, 0.005, now + 1_000)
            }
            if (engine.state.value.pos != null) { entered = true; break }
        }
        assertTrue(
            "на восходящем тренде вход не произошёл; события: ${events.takeLast(6)}; " +
                "журнал: ${engine.state.value.cycles.take(6).map { it.action + ":" + it.note }}",
            entered,
        )
    }

    @Test
    fun shortHistoryProducesWaitDiagnostics() = runBlocking {
        val events = mutableListOf<String>()
        val engine = newEngine(events)
        val candles = trendCandles(40) // <60 закрытых баров
        engine.onCandles5(candles)
        engine.onCandles15(to15m(candles))
        val now = candles.last().startTime + ActaBotEngine.BAR_MS
        engine.onTick(candles.last().close, 0.005, now)
        val st = engine.state.value
        assertTrue("ожидалась запись WAIT_BARS в журнале: ${st.cycles}",
            st.cycles.any { it.action == "WAIT_BARS" })
        assertTrue("статус должен объяснять ожидание баров: '${st.message}'",
            st.message.contains("WAIT_BARS") || st.message.contains("жду"))
    }

    @Test
    fun noCandlesProducesWaitDataDiagnostics() = runBlocking {
        val engine = newEngine(mutableListOf())
        engine.onTick(100.0, 0.005, 1_700_000_000_000L)
        val st = engine.state.value
        assertTrue("ожидалась запись WAIT_DATA в журнале: ${st.cycles}",
            st.cycles.any { it.action == "WAIT_DATA" })
        assertTrue(st.message.contains("WAIT_DATA") || st.message.contains("нет данных"))
    }
}
