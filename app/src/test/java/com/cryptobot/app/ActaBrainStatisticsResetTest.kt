package com.cryptobot.app

import android.content.SharedPreferences
import com.cryptobot.app.data.ActaConfig
import com.cryptobot.app.data.ActaTradePlan
import com.cryptobot.app.data.Prefs
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

/** Проверяет сам production Prefs, а не копию алгоритма сброса в тесте. */
class ActaBrainStatisticsResetTest {

    /** Минимальный in-memory SharedPreferences без Android runtime и без сети. */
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
                    "clear" -> {
                        clear = true
                        editor
                    }
                    "commit" -> {
                        applyChanges()
                        true
                    }
                    "apply" -> {
                        applyChanges()
                        null
                    }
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
        // Обходим только Android-конструктор; все проверяемые методы работают с настоящим полем plain.
        val result = unsafeClass.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, Prefs::class.java) as Prefs
        Prefs::class.java.getDeclaredField("plain").apply {
            isAccessible = true
            set(result, com.cryptobot.app.data.SharedPreferencesKvStore(store.preferences))
        }
        return result
    }

    private fun plan() = ActaTradePlan(
        decisionId = "D1", cycleId = "B1", symbol = "BTCUSDT", dir = 1,
        module = "TREND", regime = "Тренд", score = 0.8, atrPct = 0.4,
        stopPct = 0.624, tp1Pct = 0.592, trailMult = 1.48,
        makerFeeRate = 0.0002, takerFeeRate = 0.00055, feeRatesLive = true,
        spreadPct = 0.01, costPct = 0.095, createdMs = 1_000L, expiresMs = 99_000L,
    )

    private fun seedStatistics(p: Prefs) {
        p.brainKazna = -45.0
        p.brainKaznaDayPnl = -20.0
        p.brainRiskMul = 0.5
        p.brainConsecLosses = 4
        p.brainPauseUntil = 999_999L
        p.brainCyclesTotal = 17
        p.brainCyclesWon = 3
        p.brainEpisodesJson = "[{\"net\":-45.0}]"
        p.brainShieldOn = true
    }

    private fun assertReset(p: Prefs) {
        assertEquals(0.0, p.brainKazna, 0.0)
        assertEquals(0.0, p.brainKaznaDayPnl, 0.0)
        assertEquals(1.0, p.brainRiskMul, 0.0)
        assertEquals(0, p.brainConsecLosses)
        assertEquals(0L, p.brainPauseUntil)
        assertEquals(0, p.brainCyclesTotal)
        assertEquals(0, p.brainCyclesWon)
        assertEquals("[]", p.brainEpisodesJson)
        assertFalse(p.brainShieldOn)
        assertTrue(p.brainKaznaDayKey.isNotBlank())
        assertTrue(p.brainStatsResetAtMs > 0L)
    }

    @Test
    fun migrationAndManualResetClearOnlyStatisticsAndAreIdempotent() {
        val store = MemoryStore()
        val p = prefs(store)
        seedStatistics(p)
        val config = ActaConfig("brain-1", "BTCUSDT", paperMode = false, plan = plan())
        p.saveActaBots(listOf(config))
        val campaignSnapshot = JSONObject()
            .put("plan", plan().toJson())
            .put("pos", JSONObject().put("side", "BUY").put("qty", 2.0).put("entry", 100.0))
            .put("pending", JSONObject().put("orderId", "active-order").put("qty", 1.0))
        p.saveActaSnap(config.id, campaignSnapshot)
        val persistedSnapshot = store.preferences.getString("acta_snap_${config.id}", "")!!
        p.brainWasRunning = true
        p.actaBotsWereRunning = true
        store.preferences.edit().putLong("wallet_balance", 123_456L).apply()

        assertTrue(p.migrateActaBrainStatisticsIfNeeded())
        assertReset(p)
        assertEquals(listOf(config), p.loadActaBots())
        assertEquals(persistedSnapshot, store.preferences.getString("acta_snap_${config.id}", ""))
        assertTrue(campaignSnapshot.similar(p.loadActaSnap(config.id)))
        assertTrue(p.brainWasRunning)
        assertTrue(p.actaBotsWereRunning)
        assertEquals(123_456L, store.preferences.getLong("wallet_balance", 0L))

        // Повторный запуск новой архитектуры не должен стирать уже новые результаты.
        p.brainKazna = 7.0
        assertFalse(p.migrateActaBrainStatisticsIfNeeded())
        assertEquals(7.0, p.brainKazna, 0.0)

        seedStatistics(p)
        p.resetActaBrainStatistics()
        assertReset(p)
        assertEquals(listOf(config), p.loadActaBots())
        assertEquals(persistedSnapshot, store.preferences.getString("acta_snap_${config.id}", ""))
        assertTrue(campaignSnapshot.similar(p.loadActaSnap(config.id)))
        assertTrue(p.brainWasRunning)
        assertTrue(p.actaBotsWereRunning)
        assertEquals(123_456L, store.preferences.getLong("wallet_balance", 0L))
    }
}
