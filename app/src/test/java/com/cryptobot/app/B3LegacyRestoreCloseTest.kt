package com.cryptobot.app

import android.content.SharedPreferences
import com.cryptobot.app.capsule.B3Capsule
import com.cryptobot.app.data.Prefs
import com.cryptobot.app.scanner.ScannerTfStats
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

/** B3 v2: legacy R398 JSON → restore → persist → REST-price manualClose → ledger. */
class B3LegacyRestoreCloseTest {
    private class MemoryStore {
        private val values = mutableMapOf<String, Any?>()
        val preferences: SharedPreferences = Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader, arrayOf(SharedPreferences::class.java),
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
                        removals.remove(a[0]); editor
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
        val unsafe = unsafeClass.getDeclaredField("theUnsafe")
            .apply { isAccessible = true }.get(null)
        val result = unsafeClass.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, Prefs::class.java) as Prefs
        Prefs::class.java.getDeclaredField("plain").apply {
            isAccessible = true; set(result, com.cryptobot.app.data.SharedPreferencesKvStore(store.preferences))
        }
        return result
    }

    @Test fun `legacy R398 восстанавливается сохраняется и закрывается по REST цене`() {
        val p = prefs(MemoryStore())
        val legacy = JSONObject()
            .put("id", "R398-DOGE").put("s", "DOGEUSDT").put("l", true)
            .put("st", "R3").put("e", 100.0).put("sl", 98.8)
            .put("iq", 10.0).put("q", 10.0).put("t1", 101.2)
            .put("t2", 102.4).put("t3", 104.0).put("b", 2_000L)
            .put("r", 12.0).put("at", 0.5).put("g", 0).put("be", false)
            .put("ts", 100_000L).put("td", 5_400_000L).put("tx", false)
            .put("ta", false).put("pk", 100.0).put("rn", 0.0)
        // Поля B3 v2 event/lvl/rp/tf/mfe/mae/prog/fund/nf/lf/fees намеренно отсутствуют.
        p.b3cPositions = JSONArray().put(legacy).toString()
        p.b3cPending = "[]"
        val prefsField = B3Capsule::class.java.getDeclaredField("prefs").apply { isAccessible = true }
        prefsField.set(B3Capsule, p)
        try {
            B3Capsule::class.java.getDeclaredMethod("restore")
                .apply { isAccessible = true }.invoke(B3Capsule)
            val pos = B3Capsule.positions.single()
            assertEquals(1.2, pos.riskPct0, 1e-9)
            assertEquals(1, pos.tfMin)
            assertTrue(pos.legacy)
            assertEquals("R398-DOGE", pos.eventId)
            assertEquals(0.0, pos.mfeR, 0.0)
            assertEquals(0.0, pos.maeR, 0.0)
            assertEquals(0.0, pos.fundingNet, 0.0)
            assertEquals(2_000L, pos.lastProgressMs)
            assertTrue(listOf(pos.riskPct0, pos.mfeR, pos.maeR, pos.fundingNet,
                pos.feesPaid).all { it.isFinite() })

            B3Capsule::class.java.getDeclaredMethod("persist", Prefs::class.java)
                .apply { isAccessible = true }.invoke(B3Capsule, p)
            val saved = JSONArray(p.b3cPositions).getJSONObject(0)
            listOf("rp", "mfe", "mae", "fund", "fees").forEach {
                assertTrue(saved.getDouble(it).isFinite())
            }
            assertEquals("AEGIS_SCALP", JSONObject(p.b3cRiskState).getString("strategy"))
            assertEquals("[]", p.b3cCandidates)
            assertTrue(B3Capsule.manualCloseAt(p, pos.id, 101.0, 20_000L))
            assertFalse(B3Capsule.manualCloseAt(p, pos.id, 101.0, 20_001L))
            assertTrue(B3Capsule.positions.isEmpty())
            assertEquals(1, B3Capsule.closedToday)
            assertTrue(B3Capsule.todayNet.isFinite())
            val trade = JSONArray(p.b3cTradeLedger).getJSONObject(0)
            listOf("net", "r", "mfe", "mae", "fees", "funding").forEach {
                assertTrue(trade.getDouble(it).isFinite())
            }
            assertEquals("R398-DOGE", trade.getString("event"))
            assertEquals(1, trade.getInt("tf"))
            assertEquals("РУЧНОЕ", trade.getString("reason"))
            val tfStat = ScannerTfStats.fromJson(p.scannerTfStatsJson)["B3|1"]!!
            assertEquals(1, tfStat.closed)
            assertEquals(if (trade.getDouble("net") > 0.0) 1 else 0, tfStat.wins)
            assertEquals(trade.getDouble("net"), tfStat.pnl, 1e-9)
        } finally {
            B3Capsule::class.java.getDeclaredField("positions").apply { isAccessible = true }
                .set(B3Capsule, emptyList<B3Capsule.Position>())
            val handled = B3Capsule::class.java.getDeclaredField("handledEvents")
                .apply { isAccessible = true }.get(B3Capsule) as MutableSet<String>
            handled.clear()
            prefsField.set(B3Capsule, null)
        }
    }
}
