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

/** B2 v2: legacy restore → versioned persist → fresh-price close → idempotence/cooldown/event. */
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
        Prefs::class.java.getDeclaredField("plain").apply { isAccessible = true; set(result, com.cryptobot.app.data.SharedPreferencesKvStore(store.preferences)) }
        return result
    }

    @Test fun `restore persist manual close идемпотентны а cooldown и event переживают restart`() {
        val p = prefs(MemoryStore())
        val legacy = JSONObject().put("id", "R396-DOGE").put("s", "DOGEUSDT").put("l", true)
            .put("e", 100.0).put("sl", 98.0).put("t1", 102.0).put("t2", 105.0)
            .put("q", 10.0).put("q0", 10.0).put("b", 2_000L).put("rp", 2.0).put("ap", 1.0)
        p.b2cPositions = JSONArray().put(legacy).toString()
        p.b2cEvents = JSONObject().put("v", 1).put("items", JSONArray().put(
            JSONObject().put("id", "R396-DOGE").put("state", "ENTRY"))).toString()
        p.b2cCooldowns = JSONObject().put("v", 1).put("items", JSONArray().put(
            JSONObject().put("s", "BTCUSDT").put("u", System.currentTimeMillis() + 60_000L))).toString()
        val prefsField = B2Capsule::class.java.getDeclaredField("prefs").apply { isAccessible = true }
        prefsField.set(B2Capsule, p)
        try {
            B2Capsule::class.java.getDeclaredMethod("restore").apply { isAccessible = true }.invoke(B2Capsule)
            val pos = B2Capsule.positions.single()
            assertTrue(pos.legacy)
            assertEquals(2.0, pos.riskAbs0, 1e-9)
            B2Capsule::class.java.getDeclaredMethod("persist", Prefs::class.java)
                .apply { isAccessible = true }.invoke(B2Capsule, p)
            val root = JSONObject(p.b2cPositions)
            assertEquals(2, root.getInt("v"))
            assertTrue(root.getJSONArray("positions").getJSONObject(0).getDouble("fees").isFinite())

            val closeNow = System.currentTimeMillis()
            assertTrue(B2Capsule.manualCloseAt(p, pos.id, 101.0, closeNow))
            assertFalse(B2Capsule.manualCloseAt(p, pos.id, 101.0, closeNow + 1L))
            assertTrue(B2Capsule.positions.isEmpty())
            assertEquals(1, B2Capsule.closedToday)
            assertEquals(1, JSONArray(p.b2cTradeLedger).length())
            val trade = JSONArray(p.b2cTradeLedger).getJSONObject(0)
            assertEquals("R396-DOGE", trade.getString("event"))
            assertTrue(trade.getDouble("fees") > 0.0)
            assertTrue(JSONObject(p.b2cEvents).getJSONArray("items").toString().contains("EXIT:РУЧНОЕ"))
            assertTrue(JSONObject(p.b2cCooldowns).getJSONArray("items").toString().contains("DOGEUSDT"))

            B2Capsule::class.java.getDeclaredMethod("restore").apply { isAccessible = true }.invoke(B2Capsule)
            val cds = B2Capsule::class.java.getDeclaredField("cooldownUntil").apply { isAccessible = true }
                .get(B2Capsule) as Map<*, *>
            val events = B2Capsule::class.java.getDeclaredField("handledEvents").apply { isAccessible = true }
                .get(B2Capsule) as Map<*, *>
            assertTrue(cds.containsKey("DOGEUSDT"))
            assertTrue(cds.containsKey("BTCUSDT"))
            assertEquals("EXIT:РУЧНОЕ", events["R396-DOGE"])
        } finally {
            B2Capsule::class.java.getDeclaredField("positions").apply { isAccessible = true }
                .set(B2Capsule, emptyList<B2Capsule.Position>())
            (B2Capsule::class.java.getDeclaredField("cooldownUntil").apply { isAccessible = true }
                .get(B2Capsule) as MutableMap<*, *>).clear()
            (B2Capsule::class.java.getDeclaredField("handledEvents").apply { isAccessible = true }
                .get(B2Capsule) as MutableMap<*, *>).clear()
            prefsField.set(B2Capsule, null)
        }
    }
}
