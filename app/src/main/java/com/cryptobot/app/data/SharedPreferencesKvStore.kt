package com.cryptobot.app.data

import android.content.SharedPreferences

/**
 * R421 «ENGINE-CORE»: адаптер KvStore поверх android SharedPreferences.
 * Сигнатуры совпадают один в один — тело Prefs работает без изменений.
 */
class SharedPreferencesKvStore(private val sp: SharedPreferences) : KvStore {

    override val all: Map<String, Any?> get() = sp.all

    override fun getString(key: String, def: String?): String? = sp.getString(key, def)

    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String, def: Set<String>?): Set<String>? = sp.getStringSet(key, def)

    override fun getInt(key: String, def: Int): Int = sp.getInt(key, def)

    override fun getLong(key: String, def: Long): Long = sp.getLong(key, def)

    override fun getBoolean(key: String, def: Boolean): Boolean = sp.getBoolean(key, def)

    override fun getFloat(key: String, def: Float): Float = sp.getFloat(key, def)

    override fun contains(key: String): Boolean = sp.contains(key)

    override fun edit(): KvEditor {
        val e = sp.edit()
        return object : KvEditor {
            override fun putString(key: String, value: String?): KvEditor { e.putString(key, value); return this }
            override fun putStringSet(key: String, value: Set<String>?): KvEditor { e.putStringSet(key, value); return this }
            override fun putInt(key: String, value: Int): KvEditor { e.putInt(key, value); return this }
            override fun putLong(key: String, value: Long): KvEditor { e.putLong(key, value); return this }
            override fun putBoolean(key: String, value: Boolean): KvEditor { e.putBoolean(key, value); return this }
            override fun putFloat(key: String, value: Float): KvEditor { e.putFloat(key, value); return this }
            override fun remove(key: String): KvEditor { e.remove(key); return this }
            override fun clear(): KvEditor { e.clear(); return this }
            override fun apply() { e.apply() }
        }
    }
}
