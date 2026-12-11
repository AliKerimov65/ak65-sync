package com.cryptobot.app

import com.cryptobot.app.engine.IhgConfig
import com.cryptobot.app.engine.Ihg2Leg
import com.cryptobot.app.engine.Ihg2LegStatus
import com.cryptobot.app.engine.Ihg2State
import com.cryptobot.app.engine.IhgLegSide
import com.cryptobot.app.engine.IhgScanFeedSeries
import com.cryptobot.app.engine.IhgScanMode
import com.cryptobot.app.engine.ihgScanFeedReady
import com.cryptobot.app.engine.IhgScanTaskPlanner
import com.cryptobot.app.engine.IhgScanTaskRegistry
import com.cryptobot.app.engine.IhgScanTaskSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IhgScanTaskTest {

    private val now = 10_000_000L

    private fun cfg(n: Int) = IhgConfig(id = "bot$n", symbol = "COIN${n}USDT")

    private fun activeSpec(config: IhgConfig, st: Ihg2State): IhgScanTaskSpec {
        val boot = IhgScanTaskPlanner.build(config, st, now, null, feedReady = false)!!
        return IhgScanTaskPlanner.build(config, st, now, boot, feedReady = true)!!
    }

    @Test
    fun `пять активных монет получают ровно пять независимых заданий`() {
        val registry = IhgScanTaskRegistry()
        val specs = (1..5).map { n ->
            val c = cfg(n)
            activeSpec(c, Ihg2State(id = c.id, running = true))
        }
        specs.forEach { registry.upsert(it) }

        assertEquals(5, registry.size())
        assertEquals(specs.map { it.botId }.toSet(), registry.specs().map { it.botId }.toSet())
        assertEquals(5, specs.map { registry.identityOf(it) }.toSet().size)
        specs.forEach { assertEquals(IhgScanMode.ACTIVE, it.mode) }
    }

    @Test
    fun `остановленная flat монета снимается а любой открытый риск получает PROTECT`() {
        val c = cfg(1)
        assertNull(IhgScanTaskPlanner.build(c, Ihg2State(c.id), now, null, feedReady = false))

        val qtyOnly = IhgScanTaskPlanner.build(c,
            Ihg2State(c.id, qtyL = 0.25), now, null, feedReady = false)
        val placed = Ihg2Leg(id = 1, side = IhgLegSide.LONG,
            status = Ihg2LegStatus.PLACED, limitPrice = 100.0, qty = 1.0)
        val pendingOrder = IhgScanTaskPlanner.build(c,
            Ihg2State(c.id, legs = listOf(placed)), now, null, feedReady = false)

        assertEquals(IhgScanMode.PROTECT, qtyOnly?.mode)
        assertEquals(IhgScanMode.PROTECT, pendingOrder?.mode)
        assertEquals(10_000L, qtyOnly?.pricePeriodMs)
        assertEquals(30_000L, qtyOnly?.sensorPeriodMs)
        assertEquals(30_000L, qtyOnly?.candle1mPeriodMs)
    }

    @Test
    fun `paused и bootstrap имеют собственные каденсы`() {
        val c = cfg(2)
        val running = Ihg2State(c.id, running = true)
        val active = activeSpec(c, running)
        val paused = IhgScanTaskPlanner.build(c,
            running.copy(brainPausedL = true, brainPausedS = true),
            now, active, feedReady = true)!!
        val bootstrap = IhgScanTaskPlanner.build(c, Ihg2State(c.id), now, active,
            feedReady = false, bootstrapping = true)!!

        assertEquals(IhgScanMode.PAUSED, paused.mode)
        assertEquals(listOf(30_000L, 120_000L, 30_000L),
            listOf(paused.pricePeriodMs, paused.sensorPeriodMs, paused.candle1mPeriodMs))
        assertEquals(IhgScanMode.BOOTSTRAP, bootstrap.mode)
        assertEquals(listOf(5_000L, 15_000L, 5_000L),
            listOf(bootstrap.pricePeriodMs, bootstrap.sensorPeriodMs, bootstrap.candle1mPeriodMs))
    }

    @Test
    fun `изменение одной монеты не меняет identity остальных`() {
        val registry = IhgScanTaskRegistry()
        val c1 = cfg(1); val c2 = cfg(2)
        val s1 = activeSpec(c1, Ihg2State(c1.id, running = true))
        val s2 = activeSpec(c2, Ihg2State(c2.id, running = true))
        val i1 = registry.upsert(s1); val i2 = registry.upsert(s2)
        val changed = s1.copy(mode = IhgScanMode.PAUSED, revision = s1.revision + 1)
        val ni1 = registry.upsert(changed)

        assertNotEquals(i1, ni1)
        assertEquals(i2, registry.identityOf(s2))
        assertFalse(registry.isCurrent(s1.botId, i1))
        assertTrue(registry.isCurrent(s2.botId, i2))
        assertEquals(s1.revision + 1, changed.revision)
    }

    @Test
    fun `поздний ответ update remove и повторного add не проходит identity guard`() {
        val registry = IhgScanTaskRegistry()
        val original = IhgScanTaskSpec(botId = "bot", symbol = "BTCUSDT")
        val first = registry.upsert(original)
        assertEquals(first, registry.upsert(original))

        val updated = original.copy(revision = 2, mode = IhgScanMode.PROTECT)
        val second = registry.upsert(updated)
        assertNotEquals(first, second)
        assertFalse(registry.isCurrent(original.botId, first))
        assertTrue(registry.isCurrent(updated.botId, second))

        registry.remove(original.botId)
        assertFalse(registry.isCurrent(original.botId, second))
        val third = registry.upsert(updated)
        assertNotEquals(second, third)
        assertFalse(registry.isCurrent(original.botId, second))
        assertTrue(registry.isCurrent(original.botId, third))
    }

    @Test
    fun `revision растёт только при фактическом изменении задания`() {
        val c = cfg(3)
        val running = Ihg2State(c.id, running = true)
        val active = activeSpec(c, running)
        val same = IhgScanTaskPlanner.build(c, running, now + 1_000, active, feedReady = true)
        val paused = IhgScanTaskPlanner.build(c,
            running.copy(brainPausedL = true, brainPausedS = true),
            now + 2_000, active, feedReady = true)!!

        assertEquals(active, same)
        assertEquals(active.revision + 1, paused.revision)
    }

    @Test
    fun `кандидат ТФ ждёт hold dwell и прогрев а после switch задаёт trend`() {
        val c = cfg(4)
        val st = Ihg2State(c.id, running = true, atrPct = 0.2)
        val previous = IhgScanTaskSpec(botId = c.id, symbol = c.symbol,
            revision = 7, mode = IhgScanMode.ACTIVE, tfChangedAtMs = 0L)
        val t0 = 1_000_000L
        val candidate = IhgScanTaskPlanner.build(c, st, t0, previous, feedReady = true)!!

        assertEquals(15, candidate.fastTfMin)
        assertEquals(60, candidate.tfCandidateMin)
        assertEquals(t0, candidate.tfCandidateSinceMs)
        val held = IhgScanTaskPlanner.build(c, st,
            t0 + IhgScanTaskPlanner.TF_CANDIDATE_HOLD_MS - 1, candidate, feedReady = true)!!
        assertEquals(15, held.fastTfMin)

        val switched = IhgScanTaskPlanner.build(c, st,
            t0 + IhgScanTaskPlanner.TF_CANDIDATE_HOLD_MS, candidate, feedReady = true)!!
        assertEquals(60, switched.fastTfMin)
        assertEquals(240, switched.trendTfMin)
        assertEquals(switched.tfChangedAtMs + 60 * 60_000L, switched.warmupUntilMs)
        assertEquals(0, switched.tfCandidateMin)

        val duringWarmup = IhgScanTaskPlanner.build(c, st.copy(atrPct = 10.0),
            switched.tfChangedAtMs + IhgScanTaskPlanner.TF_DWELL_MS,
            switched, feedReady = true)!!
        assertEquals(60, duringWarmup.fastTfMin)
        assertEquals(0, duringWarmup.tfCandidateMin)

        val nextCandidate = IhgScanTaskPlanner.build(c, st.copy(atrPct = 10.0),
            switched.warmupUntilMs, switched, feedReady = true)!!
        assertEquals(1, nextCandidate.tfCandidateMin)
        val nextSwitch = IhgScanTaskPlanner.build(c, st.copy(atrPct = 10.0),
            nextCandidate.tfCandidateSinceMs + IhgScanTaskPlanner.TF_CANDIDATE_HOLD_MS,
            nextCandidate, feedReady = true)!!
        assertEquals(1, nextSwitch.fastTfMin)
        assertEquals(15, nextSwitch.trendTfMin)
    }

    @Test
    fun `bootstrap и protect не переключают таймфрейм`() {
        val c = cfg(5)
        val previous = IhgScanTaskSpec(botId = c.id, symbol = c.symbol,
            mode = IhgScanMode.ACTIVE, fastTfMin = 15, trendTfMin = 60,
            tfChangedAtMs = 0L, tfCandidateMin = 30, tfCandidateSinceMs = 1L)
        val running = Ihg2State(c.id, running = true, atrPct = 0.2)
        val modes = listOf(
            IhgScanTaskPlanner.build(c, running, now, previous,
                feedReady = true, bootstrapping = true)!!,
            IhgScanTaskPlanner.build(c, running.copy(running = false, qtyS = 1.0),
                now, previous, feedReady = true)!!,
        )

        assertEquals(listOf(IhgScanMode.BOOTSTRAP, IhgScanMode.PROTECT),
            modes.map { it.mode })
        modes.forEach {
            assertEquals(15, it.fastTfMin)
            assertEquals(60, it.trendTfMin)
            assertEquals(0, it.tfCandidateMin)
        }
    }

    @Test
    fun `задание содержит лестницу глубину каденсы и предельный возраст каждого ТФ`() {
        val c = cfg(6)
        val spec = activeSpec(c, Ihg2State(c.id, running = true))
        assertEquals(listOf(15, 60, 720), spec.effectiveTfLadder())
        assertEquals(80, spec.barsFor(15))
        assertEquals(300, spec.barsFor(60))
        assertEquals(200, spec.barsFor(720))
        spec.effectiveTfLadder().forEach { tf ->
            assertEquals(tf * 60_000L, spec.refreshMsFor(tf))
            assertEquals(spec.refreshMsFor(tf) * 3 / 2, spec.maxAgeMsFor(tf))
        }
    }

    @Test
    fun `freshness проверяет фактическое закрытие бара а не время ответа сети`() {
        val c = cfg(7)
        val spec = activeSpec(c, Ihg2State(c.id, running = true))
        val fresh = spec.effectiveTfLadder().associateWith { tf ->
            IhgScanFeedSeries(spec.readyBarsFor(tf), now)
        }
        assertTrue(ihgScanFeedReady(spec, spec.revision, 100.0, 1, fresh, now))

        val staleFast = fresh.toMutableMap()
        staleFast[spec.fastTfMin] = IhgScanFeedSeries(
            spec.readyBarsFor(spec.fastTfMin),
            now - spec.maxAgeMsFor(spec.fastTfMin) - 1,
        )
        assertFalse(ihgScanFeedReady(spec, spec.revision, 100.0, 1, staleFast, now))

        val shortTrend = fresh.toMutableMap()
        shortTrend[spec.trendTfMin] = IhgScanFeedSeries(
            spec.readyBarsFor(spec.trendTfMin) - 1, now)
        assertFalse(ihgScanFeedReady(spec, spec.revision, 100.0, 1, shortTrend, now))
        assertFalse(ihgScanFeedReady(spec, spec.revision + 1, 100.0, 1, fresh, now))
    }
}
