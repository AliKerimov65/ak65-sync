package com.cryptobot.app

import android.content.SharedPreferences
import com.cryptobot.app.capsule.B2Capsule
import com.cryptobot.app.data.Prefs
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

/** B2 v2: restore/persist, идемпотентный close и персистентные защитные паузы. */
class B2RestoreCloseTest {
    private class MemoryStore {
        private val values = mutableMapOf<String, Any?>()
        val preferences: SharedPreferences = Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader, arrayOf(SharedPreferences::class.java),
        ) { proxy, method, args ->
            val a = args ?: emptyArray()
            when (method.name) {
                "getAll" -> values.toMap()
                "getString" -> values[a[0]] as? String ?: a[1]
                "getStringSet" -> @Suppress("UNCHECKED_CAST") { (values[a[0]] as? Set<String>) ?: a[1] }
                "getInt" -> values[a[0]] as? Int ?: a[1]
                "getLong" -> values[a[0]] as? Long ?: a[1]
                "getFloat" -> values[a[0]] as? Float ?: a[1]
                "getBoolean" -> values[a[0]] as? Boolean ?: a[1]
                "contains" -> values.containsKey(a[0])
                "edit" -> newEditor()
                "registerOnSharedPreferenceChangeListener", "unregisterOnSharedPreferenceChangeListener" -> null
                "toString" -> "MemoryStore$values"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === a[0]
                else -> throw UnsupportedOperationException(method.name)
            }
        } as SharedPreferences

        private fun newEditor(): SharedPreferences.Editor {
            val updates = mutableMapOf<String, Any?>()
            val removals = mutableSetOf<String>()
            var clear = false
            lateinit var editor: SharedPreferences.Editor
            fun applyChanges() {
                if (clear) values.clear()
                removals.forEach(values::remove)
                values.putAll(updates)
            }
            editor = Proxy.newProxyInstance(SharedPreferences.Editor::class.java.classLoader,
                arrayOf(SharedPreferences.Editor::class.java)) { proxy, method, args ->
                val a = args ?: emptyArray()
                when (method.name) {
                    "putString", "putStringSet", "putInt", "putLong", "putFloat", "putBoolean" -> {
                        updates[a[0] as String] = a[1]; removals.remove(a[0]); editor
                    }
                    "remove" -> { removals += a[0] as String; updates.remove(a[0]); editor }
                    "clear" -> { clear = true; editor }
                    "commit" -> { applyChanges(); true }
                    "apply" -> { applyChanges(); null }
                    "toString" -> "MemoryEditor"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === a[0]
                    else -> throw UnsupportedOperationException(method.name)
                }
            } as SharedPreferences.Editor
            return editor
        }
    }

    private fun prefs(store: MemoryStore): Prefs {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val result = unsafeClass.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, Prefs::class.java) as Prefs
        Prefs::class.java.getDeclaredField("plain").apply {
            isAccessible = true; set(result, com.cryptobot.app.data.SharedPreferencesKvStore(store.preferences))
        }
        return result
    }

    private fun field(name: String) = B2Capsule::class.java.getDeclaredField(name).apply { isAccessible = true }
    private fun restore() = B2Capsule::class.java.getDeclaredMethod("restore")
        .apply { isAccessible = true }.invoke(B2Capsule)
    private fun persist(p: Prefs) = B2Capsule::class.java.getDeclaredMethod("persist", Prefs::class.java)
        .apply { isAccessible = true }.invoke(B2Capsule, p)
    @Suppress("UNCHECKED_CAST")
    private fun map(name: String) = field(name).get(B2Capsule) as MutableMap<String, Long>

    private fun install(p: Prefs) { field("prefs").set(B2Capsule, p) }

    private fun cleanup() {
        field("positions").set(B2Capsule, emptyList<B2Capsule.Position>())
        map("cooldownUntil").clear(); map("blacklistUntil").clear()
        (field("handledEvents").get(B2Capsule) as MutableMap<*, *>).clear()
        field("lastPrices").set(B2Capsule, emptyMap<String, Double>())
        field("lastPriceTimes").set(B2Capsule, emptyMap<String, Long>())
        field("todayNet").setDouble(B2Capsule, 0.0)
        field("closedToday").setInt(B2Capsule, 0); field("winsToday").setInt(B2Capsule, 0)
        field("lossStreak").setInt(B2Capsule, 0); field("pauseUntil").setLong(B2Capsule, 0L)
        field("dayStartEquity").setDouble(B2Capsule, 0.0); field("dailyHalt").setBoolean(B2Capsule, false)
        field("prefs").set(B2Capsule, null)
    }

    private fun legacy(id: String, symbol: String, entry: Double = 100.0, qty: Double = 1.0,
                       born: Long = 2_000L) = JSONObject().put("id", id).put("s", symbol).put("l", true)
        .put("e", entry).put("sl", entry * 0.98).put("t1", entry * 1.02).put("t2", entry * 1.05)
        .put("q", qty).put("q0", qty).put("b", born).put("rp", 2.0).put("ap", 1.0)

    @Test fun `restore persist manual close идемпотентны а состояние переживает restart`() {
        val p = prefs(MemoryStore())
        p.b2cPositions = JSONArray().put(legacy("R396-DOGE", "DOGEUSDT", qty = 10.0)).toString()
        p.b2cEvents = JSONObject().put("v", 1).put("items", JSONArray().put(
            JSONObject().put("id", "R396-DOGE").put("state", "ENTRY"))).toString()
        val now = System.currentTimeMillis()
        p.b2cCooldowns = JSONObject().put("v", 1).put("items", JSONArray().put(
            JSONObject().put("s", "BTCUSDT").put("u", now + 60_000L))).toString()
        install(p)
        try {
            restore()
            val pos = B2Capsule.positions.single()
            assertTrue(pos.legacy)
            assertEquals(2.0, pos.riskAbs0, 1e-9)
            map("blacklistUntil")["ETHUSDT"] = now + 120_000L
            persist(p)
            val root = JSONObject(p.b2cPositions)
            assertEquals(2, root.getInt("v"))
            assertEquals("VWAP_EMA_PULLBACK", root.getString("strategy"))
            assertEquals("[]", p.b2cPending)
            assertTrue(root.getJSONArray("positions").getJSONObject(0).getDouble("fees").isFinite())

            assertTrue(B2Capsule.manualCloseAt(p, pos.id, 101.0, now))
            assertFalse(B2Capsule.manualCloseAt(p, pos.id, 101.0, now + 1L))
            assertTrue(B2Capsule.positions.isEmpty())
            assertEquals(1, B2Capsule.closedToday)
            assertEquals(1, JSONArray(p.b2cTradeLedger).length())
            val trade = JSONArray(p.b2cTradeLedger).getJSONObject(0)
            assertEquals("R396-DOGE", trade.getString("event"))
            assertTrue(trade.getDouble("fees") > 0.0)
            assertTrue(JSONObject(p.b2cEvents).getJSONArray("items").toString().contains("EXIT:РУЧНОЕ"))
            assertTrue(JSONObject(p.b2cCooldowns).getJSONArray("items").toString().contains("DOGEUSDT"))
            assertEquals(0, JSONObject(p.b2cRiskState).getInt("lossStreak")) // выход 101 > вход 100: серия убытков сброшена

            restore()
            assertTrue(map("cooldownUntil").containsKey("DOGEUSDT"))
            assertTrue(map("cooldownUntil").containsKey("BTCUSDT"))
            assertTrue(map("blacklistUntil").containsKey("ETHUSDT"))
            assertEquals(0, field("lossStreak").getInt(B2Capsule))
            val events = field("handledEvents").get(B2Capsule) as Map<*, *>
            assertEquals("EXIT:РУЧНОЕ", events["R396-DOGE"])
        } finally { cleanup() }
    }

    @Test fun `четыре убыточных закрытия дают персистентную паузу 30 минут`() {
        val p = prefs(MemoryStore())
        val items = JSONArray()
        (0 until 4).forEach { items.put(legacy("LOSS-$it", "LOSS${it}USDT")) }
        p.b2cPositions = items.toString()
        install(p)
        val now = System.currentTimeMillis()
        try {
            restore()
            (0 until 4).forEach { assertTrue(B2Capsule.manualCloseAt(p, "LOSS-$it", 90.0, now + it * 1000L)) }
            val expectedPause = now + 3_000L + B2Capsule.COOLDOWN_CLOSE_MS
            assertEquals(expectedPause, field("pauseUntil").getLong(B2Capsule))
            assertEquals(0, field("lossStreak").getInt(B2Capsule))
            val allowed = B2Capsule::class.java.getDeclaredMethod("entriesAllowed", Prefs::class.java, Long::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(B2Capsule, p, now + 4_000L) as Boolean
            assertFalse(allowed)
            restore()
            assertEquals(expectedPause, field("pauseUntil").getLong(B2Capsule))
        } finally { cleanup() }
    }

    @Test fun `дневной стоп 3 процента сохраняется и блокирует только входы`() {
        val p = prefs(MemoryStore())
        p.b2cDepositAuto = false; p.b2cDepositManualUsdt = 100.0; p.b2cTodayNet = -4.0
        p.b2cRiskState = JSONObject().put("dayStartEquity", 100.0).toString()
        install(p)
        try {
            restore()
            val allowed = B2Capsule::class.java.getDeclaredMethod("entriesAllowed", Prefs::class.java, Long::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(B2Capsule, p, System.currentTimeMillis()) as Boolean
            assertFalse(allowed)
            assertTrue(field("dailyHalt").getBoolean(B2Capsule))
            persist(p)
            field("dailyHalt").setBoolean(B2Capsule, false)
            restore()
            assertTrue(field("dailyHalt").getBoolean(B2Capsule))
            assertTrue(B2Capsule.positions.isEmpty())
        } finally { cleanup() }
    }
}
