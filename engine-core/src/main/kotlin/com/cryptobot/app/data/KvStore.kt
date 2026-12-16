package com.cryptobot.app.data

/**
 * R421 «ENGINE-CORE»: платформенно-нейтральный ключ-значение стор.
 *
 * API повторяет android.content.SharedPreferences (getX/edit-цепочки),
 * поэтому тело Prefs не меняется — меняются только типы его полей
 * secure/plain. Android-бэкенд — SharedPreferencesKvStore (в app-модуле),
 * серверный — JsonKvStore (файл).
 */
interface KvStore {
    val all: Map<String, Any?>
    fun getString(key: String, def: String?): String?
    fun getStringSet(key: String, def: Set<String>?): Set<String>?
    fun getInt(key: String, def: Int): Int
    fun getLong(key: String, def: Long): Long
    fun getBoolean(key: String, def: Boolean): Boolean
    fun getFloat(key: String, def: Float): Float
    fun contains(key: String): Boolean
    fun edit(): KvEditor
}

interface KvEditor {
    fun putString(key: String, value: String?): KvEditor
    fun putStringSet(key: String, value: Set<String>?): KvEditor
    fun putInt(key: String, value: Int): KvEditor
    fun putLong(key: String, value: Long): KvEditor
    fun putBoolean(key: String, value: Boolean): KvEditor
    fun putFloat(key: String, value: Float): KvEditor
    fun remove(key: String): KvEditor
    fun clear(): KvEditor
    fun apply()

    /** Синхронная запись (аналог SharedPreferences.Editor.commit); возвращает успех. */
    fun commit(): Boolean {
        apply()
        return true
    }
}
