package com.cryptobot.app.engine

import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest

/**
 * Точный дисковый индекс идентификаторов. Полные строки хранятся только в bucket-файлах.
 * Bloom-фильтр лишь пропускает заведомо новые ID; ложноположительный ответ всегда
 * проверяется чтением bucket-файла, поэтому событие не может быть потеряно из-за коллизии.
 */
class IhgDiskIdIndex(private val directory: File) : Closeable {
    companion object {
        private const val BLOOM_BITS = 8 * 1024 * 1024
        private const val MAX_ID_BYTES = 1024 * 1024
        private const val RECENT_LIMIT = 2048

        fun digest(value: String): ByteArray =
            MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))

        fun deleteRecursively(file: File) {
            if (!file.exists()) return
            file.listFiles()?.forEach { child ->
                if (child.isDirectory) deleteRecursively(child) else child.delete()
            }
            if (!file.delete()) throw IOException("Cannot delete $file")
        }
    }

    private val bloom = java.util.BitSet(BLOOM_BITS)
    private val writers = arrayOfNulls<DataOutputStream>(256)
    private val recent = object : LinkedHashMap<String, Boolean>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>) =
            size > RECENT_LIMIT
    }

    init {
        deleteRecursively(directory)
        check(directory.mkdirs() || directory.isDirectory) { "Cannot create $directory" }
    }

    private fun bucket(idDigest: ByteArray) = idDigest[0].toInt() and 0xff

    private fun bloomPositions(idDigest: ByteArray): IntArray {
        fun intAt(offset: Int): Int =
            ((idDigest[offset].toInt() and 0xff) shl 24) or
                ((idDigest[offset + 1].toInt() and 0xff) shl 16) or
                ((idDigest[offset + 2].toInt() and 0xff) shl 8) or
                (idDigest[offset + 3].toInt() and 0xff)
        return intArrayOf(intAt(8), intAt(12), intAt(16), intAt(20))
            .map { (it and Int.MAX_VALUE) % BLOOM_BITS }.toIntArray()
    }

    private fun bucketFile(bucket: Int) = File(directory, "%02x.bin".format(bucket))

    private fun writer(bucket: Int): DataOutputStream = writers[bucket] ?: run {
        val stream = DataOutputStream(FileOutputStream(bucketFile(bucket), true).buffered(32 * 1024))
        writers[bucket] = stream
        stream
    }

    private fun writeRecord(id: String, idDigest: ByteArray) {
        val bytes = id.toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_ID_BYTES) { "ID is too large: ${bytes.size}" }
        val out = writer(bucket(idDigest))
        out.writeInt(bytes.size)
        out.write(bytes)
        bloomPositions(idDigest).forEach { bloom.set(it) }
        recent[id] = true
    }

    /** Используется только при потоковом восстановлении индекса из исходного журнала. */
    @Synchronized
    fun appendDuringRebuild(id: String) = writeRecord(id, digest(id))

    @Synchronized
    fun finishRebuild() = syncAll()

    @Synchronized
    fun syncAll() {
        writers.forEach { out ->
            out ?: return@forEach
            out.flush()
        }
    }

    @Synchronized
    fun add(id: String) {
        val idDigest = digest(id)
        val bucket = bucket(idDigest)
        writeRecord(id, idDigest)
        writers[bucket]?.flush()
        // Файл журнала уже синхронизирован вызывающей стороной. Индекс является
        // восстанавливаемой производной и полностью перестраивается после restart.
    }

    @Synchronized
    fun contains(id: String): Boolean {
        if (recent.containsKey(id)) return true
        val idDigest = digest(id)
        val positions = bloomPositions(idDigest)
        if (positions.any { !bloom.get(it) }) return false
        val bucket = bucket(idDigest)
        writers[bucket]?.flush()
        val file = bucketFile(bucket)
        if (!file.exists()) return false
        val expected = id.toByteArray(Charsets.UTF_8)
        DataInputStream(FileInputStream(file).buffered(32 * 1024)).use { input ->
            try {
                while (true) {
                    val size = input.readInt()
                    if (size < 0 || size > MAX_ID_BYTES) throw IOException("Corrupt ID bucket $file")
                    val bytes = ByteArray(size)
                    input.readFully(bytes)
                    if (bytes.contentEquals(expected)) {
                        recent[id] = true
                        return true
                    }
                }
            } catch (_: EOFException) {
                return false
            }
        }
    }

    @Synchronized
    override fun close() {
        writers.forEachIndexed { index, out ->
            out ?: return@forEachIndexed
            runCatching { out.flush() }
            runCatching { out.close() }
            writers[index] = null
        }
        recent.clear()
    }
}
