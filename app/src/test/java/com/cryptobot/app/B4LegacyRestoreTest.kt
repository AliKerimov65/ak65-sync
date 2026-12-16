package com.cryptobot.app

import android.content.SharedPreferences
import com.cryptobot.app.bybit.LivePriceFeed
import com.cryptobot.app.capsule.B4Capsule
import com.cryptobot.app.data.Prefs
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap

/** R406: настоящий путь аварии vc405 — R403 JSON → restore → persist → manualClose. */
class B4LegacyRestoreTest {

    private class MemoryStore {
        private val values = mutableMapOf<String, Any?>()

        val preferences: SharedPreferences = Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { proxy, method, args ->
            val a = args ?: emptyArray()
            when (method.name) {
                "getAll" -> values.toMap()
                "getString" -> values[a[0]] as? String ?: a[1]
                "getStringSet" -> @Suppress("UNCHECKED_CAST") {
                    (values[a[0]] as? Set<String>) ?: a[1]
                }
                "getInt" -> values[a[0]] as? Int ?: a[1]
                "getLong" -> values[a[0]] as? Long ?: a[1]
                "getFloat" -> values[a[0]] as? Float ?: a[1]
                "getBoolean" -> values[a[0]] as? Boolean ?: a[1]
                "contains" -> values.containsKey(a[0])
                "edit" -> newEditor()
                "registerOnSharedPreferenceChangeListener",
                "unregisterOnSharedPreferenceChangeListener" -> null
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
            editor = Proxy.newProxyInstance(
                SharedPreferences.Editor::class.java.classLoader,
                arrayOf(SharedPreferences.Editor::class.java),
            ) { proxy, method, args ->
                val a = args ?: emptyArray()
                when (method.name) {
                    "putString", "putStringSet", "putInt", "putLong", "putFloat", "putBoolean" -> {
                        updates[a[0] as String] = a[1]
                        removals.remove(a[0])
                        editor
                    }
                    "remove" -> {
                        removals += a[0] as String
                        updates.remove(a[0])
                        editor
                    }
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
        val unsafe = unsafeClass.getDeclaredField("theUnsafe")
            .apply { isAccessible = true }.get(null)
        val result = unsafeClass.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, Prefs::class.java) as Prefs
        Prefs::class.java.getDeclaredField("plain").apply {
            isAccessible = true
            set(result, com.cryptobot.app.data.SharedPreferencesKvStore(store.preferences))
        }
        return result
    }

    @Suppress("UNCHECKED_CAST")
    private fun seedPrice(symbol: String, price: Double) {
        val flows = LivePriceFeed::class.java.getDeclaredField("flows")
            .apply { isAccessible = true }.get(LivePriceFeed)
            as ConcurrentHashMap<String, MutableStateFlow<Double>>
        val ticks = LivePriceFeed::class.java.getDeclaredField("lastTickAt")
            .apply { isAccessible = true }.get(LivePriceFeed)
            as ConcurrentHashMap<String, Long>
        flows[symbol] = MutableStateFlow(price)
        ticks[symbol] = System.currentTimeMillis()
    }

    @Test fun `legacy R403 восстанавливается сохраняется и закрывается без NaN`() {
        val p = prefs(MemoryStore())
        val legacy = JSONObject()
            .put("id", "R403-XRP").put("s", "XRPUSDT").put("l", true)
            .put("g", "EQ").put("lt", "EQL").put("lp", 99.0)
            .put("e", 100.0).put("em", true).put("sl", 98.8)
            .put("iq", 10.0).put("q", 10.0)
            .put("t1", 101.2).put("t2", 102.4)
            .put("t1f", 0.5).put("t2f", 0.5)
            .put("pf", "DEF").put("c", 1_000L).put("f", 2_000L)
            .put("ts", 0L).put("td", 5_400_000L)
            .put("st", 0).put("be", false).put("rn", 0.0)
        // Намеренно отсутствуют s0/mfe/mae/prog/fund/fl/fn — формат R403.
        p.b4cPositions = JSONArray().put(legacy).toString()
        p.b4cPending = "[]"

        val prefsField = B4Capsule::class.java.getDeclaredField("prefs")
            .apply { isAccessible = true }
        prefsField.set(B4Capsule, p)
        try {
            B4Capsule::class.java.getDeclaredMethod("restore")
                .apply { isAccessible = true }.invoke(B4Capsule)

            val pos = B4Capsule.positions.single()
            assertEquals(1.2, pos.riskPct0, 1e-9)
            assertEquals(0.0, pos.mfeR, 0.0)
            assertEquals(0.0, pos.maeR, 0.0)
            assertEquals(0.0, pos.fundingNet, 0.0)
            assertEquals(2_000L, pos.lastProgressMs)
            assertTrue(listOf(pos.riskPct0, pos.mfeR, pos.maeR, pos.fundingNet).all { it.isFinite() })

            B4Capsule::class.java.getDeclaredMethod("persist", Prefs::class.java)
                .apply { isAccessible = true }.invoke(B4Capsule, p)
            val saved = JSONArray(p.b4cPositions).getJSONObject(0)
            assertTrue(saved.getDouble("s0").isFinite())
            assertTrue(saved.getDouble("mfe").isFinite())
            assertTrue(saved.getDouble("mae").isFinite())
            assertTrue(saved.getDouble("fund").isFinite())

            seedPrice(pos.symbol, 101.0)
            assertTrue(B4Capsule.manualClose(p, pos.id))
            assertTrue(B4Capsule.positions.isEmpty())
            assertEquals(1, B4Capsule.closedToday)
            assertTrue(B4Capsule.todayNet.isFinite())
            val trade = JSONArray(p.b4cTradeLedger).getJSONObject(0)
            assertTrue(trade.getDouble("net").isFinite())
            assertTrue(trade.getDouble("r").isFinite())
            assertTrue(trade.getDouble("mfe").isFinite())
            assertTrue(trade.getDouble("mae").isFinite())
            assertTrue(trade.getDouble("funding").isFinite())
        } finally {
            B4Capsule::class.java.getDeclaredField("positions")
                .apply { isAccessible = true }.set(B4Capsule, emptyList<B4Capsule.Position>())
            B4Capsule::class.java.getDeclaredField("pendings")
                .apply { isAccessible = true }.set(B4Capsule, emptyList<B4Capsule.Pending>())
            prefsField.set(B4Capsule, null)
        }
    }
}
