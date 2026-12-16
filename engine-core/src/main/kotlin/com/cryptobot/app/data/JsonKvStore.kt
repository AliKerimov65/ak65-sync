package com.cryptobot.app.data

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * R421 «ENGINE-CORE»: серверный KvStore поверх JSON-файла.
 *
 * Потокобезопасен (единый lock). Запись атомарная: tmp-файл + rename,
 * журнал сохранения не обрывает поток (ошибка фиксируется и глотается —
 * правило «JSON-save не должен обрывать поток» из устава проекта).
 * Числа читаются толерантно: любое Number/строка приводится к типу геттера,
 * нефинитные значения отбрасываются в дефолт (правило конечных Double).
 */
class JsonKvStore(private val file: File) : KvStore {

    private val lock = Any()
    private val data = HashMap<String, Any?>()
    @Volatile private var loaded = false

    private fun ensureLoaded() {
        if (loaded) return
        synchronized(lock) {
            if (loaded) return
            runCatching {
                if (file.isFile) {
                    val obj = JSONObject(file.readText())
                    for (k in obj.keys()) {
                        val v = obj.get(k)
                        data[k] = when (v) {
                            is JSONArray -> (0 until v.length()).mapTo(LinkedHashSet()) { v.getString(it) }
                            JSONObject.NULL -> null
                            else -> v
                        }
                    }
                }
            }
            loaded = true
        }
    }

    private fun flush() {
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            val obj = JSONObject()
            for ((k, v) in data) {
                when (v) {
                    null -> obj.put(k, JSONObject.NULL)
                    is Set<*> -> obj.put(k, JSONArray(v.toList()))
                    is Double -> if (v.isFinite()) obj.put(k, v)
                    is Float -> if (v.isFinite()) obj.put(k, v.toDouble())
                    else -> obj.put(k, v)
                }
            }
            tmp.writeText(obj.toString())
            if (!tmp.renameTo(file)) {
                file.writeText(tmp.readText())
                tmp.delete()
            }
        }
    }

    private fun num(v: Any?): Double? = when (v) {
        is Number -> v.toDouble().takeIf { it.isFinite() }
        is String -> v.toDoubleOrNull()?.takeIf { it.isFinite() }
        else -> null
    }

    override val all: Map<String, Any?>
        get() { ensureLoaded(); synchronized(lock) { return HashMap(data) } }

    override fun getString(key: String, def: String?): String? {
        ensureLoaded(); synchronized(lock) { return data[key]?.toString() ?: def }
    }

    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String, def: Set<String>?): Set<String>? {
        ensureLoaded(); synchronized(lock) { return (data[key] as? Set<String>) ?: def }
    }

    override fun getInt(key: String, def: Int): Int {
        ensureLoaded(); synchronized(lock) { return num(data[key])?.toInt() ?: def }
    }

    override fun getLong(key: String, def: Long): Long {
        ensureLoaded(); synchronized(lock) { return num(data[key])?.toLong() ?: def }
    }

    override fun getBoolean(key: String, def: Boolean): Boolean {
        ensureLoaded(); synchronized(lock) {
            return when (val v = data[key]) {
                is Boolean -> v
                is String -> v.equals("true", true)
                is Number -> v.toInt() != 0
                else -> def
            }
        }
    }

    override fun getFloat(key: String, def: Float): Float {
        ensureLoaded(); synchronized(lock) { return num(data[key])?.toFloat() ?: def }
    }

    override fun contains(key: String): Boolean { ensureLoaded(); synchronized(lock) { return data.containsKey(key) } }

    override fun edit(): KvEditor {
        ensureLoaded()
        return object : KvEditor {
            override fun putString(key: String, value: String?) = mutate { if (value == null) it.remove(key) else it[key] = value }
            override fun putStringSet(key: String, value: Set<String>?) = mutate { if (value == null) it.remove(key) else it[key] = LinkedHashSet(value) }
            override fun putInt(key: String, value: Int) = mutate { it[key] = value }
            override fun putLong(key: String, value: Long) = mutate { it[key] = value }
            override fun putBoolean(key: String, value: Boolean) = mutate { it[key] = value }
            override fun putFloat(key: String, value: Float) = mutate { it[key] = if (value.isFinite()) value.toDouble() else 0.0 }
            override fun remove(key: String) = mutate { it.remove(key) }
            override fun clear() = mutate { it.clear() }
            private fun mutate(fn: (HashMap<String, Any?>) -> Unit): KvEditor {
                synchronized(lock) { fn(data); flush() }
                return this
            }
            override fun apply() { /* запись уже выполнена в mutate — атомарность на каждой правке */ }
        }
    }
}
