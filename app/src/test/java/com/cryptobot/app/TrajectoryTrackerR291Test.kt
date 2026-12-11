package com.cryptobot.app

import com.cryptobot.app.engine.TrajectoryLog
import com.cryptobot.app.engine.TrajectoryTracker
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R291 «ТЕЛЕМЕТРИЯ ТРАЕКТОРИЙ»: чистое ядро трекера — снимки open/tick/close,
 * MFE/MAE от входа, метки горизонтов +5/+15/+60 мин, призрак first-hit,
 * призрак «если бы держали» после закрытия, защита от ложных закрытий при
 * молчании адаптера, восстановление из хвоста журнала, формат строк JSONL.
 */
class TrajectoryTrackerR291Test {

    private fun sample(
        engine: String = "CONTOUR", pid: String = "p1", symbol: String = "BTCUSDT",
        side: String = "L", qty: Double = 0.01, entry: Double = 100.0,
        price: Double = 100.0, sl: Double = 95.0, tp: Double = 110.0,
        openTimeMs: Long = 0L,
    ) = TrajectoryTracker.PosSample(
        engine = engine, pid = pid, symbol = symbol, side = side, qty = qty,
        entry = entry, price = price, leverage = 10.0, sl = sl, tp = tp,
        openTimeMs = openTimeMs, extras = mapOf("blk" to "B1"))

    private class Harness {
        val lines = mutableListOf<String>()
        val core = TrajectoryTracker.Core(sink = { lines.add(it) })
        fun snaps(): List<JSONObject> = lines.map { JSONObject(it) }.filter { it.getString("t") == "s" }
        fun labels(): List<JSONObject> = lines.map { JSONObject(it) }.filter { it.getString("t") == "l" }
    }

    @Test
    fun `open then tick after cadence writes snapshots with mfe mae`() {
        val h = Harness()
        val t0 = 1_000_000L
        h.core.sweep(listOf(sample(price = 100.0, openTimeMs = t0)), t0, setOf("CONTOUR"))
        assertEquals(1, h.snaps().size)
        val s0 = h.snaps()[0]
        assertEquals("open", s0.getString("e"))
        assertEquals(0.0, s0.getDouble("up"), 1e-9)

        // до каденса — тик не пишется, но MFE обновляется
        h.core.sweep(listOf(sample(price = 104.0)), t0 + 30_000, setOf("CONTOUR"))
        assertEquals(1, h.snaps().size)
        // после каденса — тик; MFE=+4%, MAE=0
        h.core.sweep(listOf(sample(price = 102.0)), t0 + 61_000, setOf("CONTOUR"))
        assertEquals(2, h.snaps().size)
        val s1 = h.snaps()[1]
        assertEquals("tick", s1.getString("e"))
        assertEquals(4.0, s1.getDouble("mfe"), 1e-6)
        assertEquals(0.0, s1.getDouble("mae"), 1e-6)
        assertEquals(2.0, s1.getDouble("up"), 1e-6)
        // просадка ниже входа — MAE уходит в минус, MFE держится
        h.core.sweep(listOf(sample(price = 97.0)), t0 + 122_000, setOf("CONTOUR"))
        val s2 = h.snaps()[2]
        assertEquals(4.0, s2.getDouble("mfe"), 1e-6)
        assertEquals(-3.0, s2.getDouble("mae"), 1e-6)
    }

    @Test
    fun `short side inverts signs`() {
        val h = Harness()
        val t0 = 1_000_000L
        h.core.sweep(listOf(sample(side = "S", price = 100.0, sl = 105.0, tp = 90.0)), t0, setOf("CONTOUR"))
        h.core.sweep(listOf(sample(side = "S", price = 96.0, sl = 105.0, tp = 90.0)), t0 + 61_000, setOf("CONTOUR"))
        val s1 = h.snaps()[1]
        assertEquals(4.0, s1.getDouble("up"), 1e-6)   // шорт в плюсе при падении
        assertEquals(4.0, s1.getDouble("mfe"), 1e-6)
    }

    @Test
    fun `close only when engine present and post close ghost keeps labeling`() {
        val h = Harness()
        val t0 = 1_000_000L
        h.core.sweep(listOf(sample(price = 100.0)), t0, setOf("CONTOUR"))
        // адаптер промолчал (enginesPresent пусто) — закрытия НЕТ
        h.core.sweep(emptyList(), t0 + 61_000, emptySet())
        assertEquals(1, h.snaps().size)
        // адаптер ответил, позиции нет — закрытие по последней цене
        h.core.sweep(emptyList(), t0 + 122_000, setOf("CONTOUR"))
        val closes = h.snaps().filter { it.getString("e") == "close" }
        assertEquals(1, closes.size)
        // призрак «если бы держали»: цена символа живёт от другой позиции,
        // метки close-снимка продолжают выписываться
        val other = sample(pid = "p2", price = 106.0)
        h.core.sweep(listOf(other), t0 + 122_000 + 300_000, setOf("CONTOUR"))
        val closeSid = closes[0].getString("sid")
        val ghost = h.labels().filter { it.getString("sid") == closeSid && it.getLong("h") == 300L }
        assertEquals(1, ghost.size)
        assertEquals(6.0, ghost[0].getDouble("up"), 1e-6)  // держать дало бы +6%
    }

    @Test
    fun `horizon labels fire once each with correct up`() {
        val h = Harness()
        val t0 = 1_000_000L
        h.core.sweep(listOf(sample(price = 100.0)), t0, setOf("CONTOUR"))
        val openSid = h.snaps()[0].getString("sid")
        // +5 мин: цена 103
        h.core.sweep(listOf(sample(price = 103.0)), t0 + 300_000, setOf("CONTOUR"))
        // +15 мин: цена 105
        h.core.sweep(listOf(sample(price = 105.0)), t0 + 900_000, setOf("CONTOUR"))
        // +60 мин: цена 108
        h.core.sweep(listOf(sample(price = 108.0)), t0 + 3_600_000, setOf("CONTOUR"))
        val ls = h.labels().filter { it.getString("sid") == openSid && it.getLong("h") > 0 }
        assertEquals(3, ls.size)
        assertEquals(3.0, ls.first { it.getLong("h") == 300L }.getDouble("up"), 1e-6)
        assertEquals(5.0, ls.first { it.getLong("h") == 900L }.getDouble("up"), 1e-6)
        assertEquals(8.0, ls.first { it.getLong("h") == 3600L }.getDouble("up"), 1e-6)
        // повторная волна — дублей нет
        h.core.sweep(listOf(sample(price = 108.0)), t0 + 3_660_000, setOf("CONTOUR"))
        assertEquals(3, h.labels().count { it.getString("sid") == openSid && it.getLong("h") > 0 })
    }

    @Test
    fun `first hit ghost reports tp then stops tracking`() {
        val h = Harness()
        val t0 = 1_000_000L
        h.core.sweep(listOf(sample(price = 100.0, tp = 110.0, sl = 95.0)), t0, setOf("CONTOUR"))
        val sid = h.snaps()[0].getString("sid")
        // касание тейка через ~10 минут
        h.core.sweep(listOf(sample(price = 110.5, tp = 110.0, sl = 95.0)), t0 + 600_000, setOf("CONTOUR"))
        val fh = h.labels().filter { it.getString("sid") == sid && it.getLong("h") == -1L }
        assertEquals(1, fh.size)
        assertEquals("tp", fh[0].getString("hit"))
        assertEquals(10.0, fh[0].getDouble("mins"), 0.6)
        assertEquals(10.0, fh[0].getDouble("up"), 1e-6)
        // дальнейший рост не плодит новых first-hit
        h.core.sweep(listOf(sample(price = 120.0, tp = 110.0, sl = 95.0)), t0 + 1_200_000, setOf("CONTOUR"))
        assertEquals(1, h.labels().count { it.getString("sid") == sid && it.getLong("h") == -1L })
    }

    @Test
    fun `first hit none after window`() {
        val h = Harness()
        val t0 = 1_000_000L
        h.core.sweep(listOf(sample(price = 100.0, tp = 110.0, sl = 95.0)), t0, setOf("CONTOUR"))
        val sid = h.snaps()[0].getString("sid")
        h.core.sweep(listOf(sample(price = 101.0, tp = 110.0, sl = 95.0)), t0 + 3_600_000, setOf("CONTOUR"))
        val fh = h.labels().filter { it.getString("sid") == sid && it.getLong("h") == -1L }
        assertEquals(1, fh.size)
        assertEquals("none", fh[0].getString("hit"))
        assertEquals(1.0, fh[0].getDouble("up"), 1e-6)
    }

    @Test
    fun `restore rebuilds pendings without duplicating labels and keeps mfe mae`() {
        val h1 = Harness()
        val t0 = 1_000_000L
        h1.core.sweep(listOf(sample(price = 100.0, openTimeMs = t0)), t0, setOf("CONTOUR"))
        h1.core.sweep(listOf(sample(price = 104.0)), t0 + 61_000, setOf("CONTOUR"))
        h1.core.sweep(listOf(sample(price = 103.0)), t0 + 300_000, setOf("CONTOUR"))
        val written = h1.labels().count { it.getLong("h") == 300L }
        assertEquals(1, written)

        // «перезапуск»: новое ядро восстанавливается из хвоста журнала
        val h2 = Harness()
        h2.core.restore(h1.lines, t0 + 310_000)
        // позиция жива, MFE не обнулён
        val st = h2.core.positions["CONTOUR|p1"]
        assertTrue(st != null)
        assertEquals(4.0, st!!.mfePct, 1e-6)
        // метка +5 уже выписана — жнец восстановленного ядра её не дублирует
        h2.core.sweep(listOf(sample(price = 105.0)), t0 + 320_000, setOf("CONTOUR"))
        val dup = h2.labels().count { it.getLong("h") == 300L }
        assertEquals(0, dup)
        // а метку +15 догонит на горизонте
        h2.core.sweep(listOf(sample(price = 106.0)), t0 + 900_000, setOf("CONTOUR"))
        assertEquals(1, h2.labels().count { it.getLong("h") == 900L })
    }

    @Test
    fun `stale price does not produce labels`() {
        val h = Harness()
        val t0 = 1_000_000L
        h.core.sweep(listOf(sample(price = 100.0)), t0, setOf("CONTOUR"))
        // позиция закрылась, символ замолчал: через 6 мин цена протухла
        h.core.sweep(emptyList(), t0 + 61_000, setOf("CONTOUR"))
        h.core.reap(t0 + 61_000 + 310_000)
        val openSid = h.snaps()[0].getString("sid")
        assertEquals(0, h.labels().count { it.getString("sid") == openSid })
        // освежитель принёс цену — жнец выписывает метки с ней
        h.core.reap(t0 + 61_000 + 310_000, mapOf("BTCUSDT" to 107.0))
        assertTrue(h.labels().count { it.getString("sid") == openSid } >= 1)
    }

    @Test
    fun `line format round trip`() {
        val ln = TrajectoryLog.snapLine(
            sid = "s1_1", ts = 123L, eng = "IHG", pid = "b|L", sym = "ETHUSDT",
            side = "L", event = "tick", qty = 0.5, entry = 3000.0, px = 3030.0,
            lev = 5.0, sl = 2900.0, tp = 3200.0,
            upPct = 1.0, mfePct = 1.5, maePct = -0.5, ageMin = 12.0,
            dtpPct = 5.6, dslPct = -4.3, tvolPct = 0.07, muPct = 33.3,
            extras = mapOf("reg" to "flat"))
        val o = JSONObject(ln)
        assertEquals("s", o.getString("t"))
        assertEquals(TrajectoryLog.SCHEMA_V, o.getInt("v"))
        assertEquals("IHG", o.getString("eng"))
        assertEquals(3030.0, o.getDouble("px"), 1e-9)
        assertEquals(2900.0, o.getDouble("sl"), 1e-9)
        assertEquals("flat", o.getJSONObject("x").getString("reg"))

        val ll = TrajectoryLog.labelLine("s1_1", 300, 3033.0, 1.1)
        val lo = JSONObject(ll)
        assertEquals("l", lo.getString("t"))
        assertEquals(300L, lo.getLong("h"))
        assertEquals(1.1, lo.getDouble("up"), 1e-9)

        val fl = TrajectoryLog.labelLine("s1_1", -1, 3200.0, 6.67, "tp", 42.0)
        val fo = JSONObject(fl)
        assertEquals("tp", fo.getString("hit"))
        assertEquals(42.0, fo.getDouble("mins"), 1e-9)
    }

    @Test
    fun `funding is merged into extras by core`() {
        val h = Harness()
        h.core.noteFunding(mapOf("BTCUSDT" to 0.0001))
        val t0 = 1_000_000L
        h.core.sweep(listOf(sample(price = 100.0)), t0, setOf("CONTOUR"))
        val x = h.snaps()[0].getJSONObject("x")
        assertEquals("0.00010", x.getString("fr"))
        assertEquals("B1", x.getString("blk"))  // адаптерные extras не потеряны
    }

    @Test
    fun `tvol needs four returns within cadence window`() {
        val h = Harness()
        val t0 = 1_000_000L
        // 5 волн с каденсом 60 с и разными ценами
        listOf(100.0, 101.0, 99.0, 102.0, 100.0).forEachIndexed { i, px ->
            h.core.sweep(listOf(sample(price = px)), t0 + i * 60_000L, setOf("CONTOUR"))
        }
        val tv = h.core.tvol("BTCUSDT")
        assertTrue("tvol must be positive after 4 returns, got $tv", tv > 0.0)
        // неизвестный символ — ноль
        assertEquals(0.0, h.core.tvol("DOGEUSDT"), 1e-9)
    }
}
