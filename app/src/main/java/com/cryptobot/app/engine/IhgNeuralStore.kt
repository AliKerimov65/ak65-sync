package com.cryptobot.app.engine

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.util.PriorityQueue
import java.nio.file.Files

private fun ihgBackup(file: File) = File(file.parentFile, file.name + ".bak")

private fun ihgRecoverAtomic(file: File) {
    val backup = ihgBackup(file)
    if (!file.exists() && backup.exists()) backup.renameTo(file)
}

private fun ihgCommitAtomic(tmp: File, file: File) {
    val backup = ihgBackup(file)
    if (backup.exists() && !backup.delete()) error("Cannot clear ${backup.name}")
    if (file.exists() && !file.renameTo(backup)) error("Cannot backup ${file.name}")
    if (!tmp.renameTo(file)) {
        if (backup.exists()) backup.renameTo(file)
        error("Cannot commit ${file.name}")
    }
    if (backup.exists()) backup.delete()
}

private fun ihgAtomicWrite(file: File, bytes: ByteArray) {
    file.parentFile?.mkdirs()
    ihgRecoverAtomic(file)
    val tmp = File(file.parentFile, file.name + ".tmp")
    FileOutputStream(tmp).use { it.write(bytes); it.fd.sync() }
    ihgCommitAtomic(tmp, file)
}

data class IhgDatasetStats(val samples: Int, val campaigns: Int, val symbols: Int)

private data class IhgCampaignStats(
    val key: String,
    val symbol: String,
    val minCloseMs: Long,
    val maxCloseMs: Long,
    val count: Int,
) {
    fun toJson() = JSONObject().apply {
        put("key", key); put("symbol", symbol); put("minCloseMs", minCloseMs)
        put("maxCloseMs", maxCloseMs); put("count", count)
    }

    companion object {
        fun fromJson(o: JSONObject) = IhgCampaignStats(
            o.getString("key"), o.getString("symbol"), o.getLong("minCloseMs"),
            o.getLong("maxCloseMs"), o.getInt("count"),
        )
    }
}

/** Дисковый dataset. Полный список допустим только в явно тестовом all(), не в рабочем цикле. */
class IhgDatasetStore(
    private val file: File,
    placedFillSampleIds: IhgDiskIdIndex? = null,
    filledSampleIds: IhgDiskIdIndex? = null,
) {
    companion object {
        private const val MAX_TRAINING_CAMPAIGNS = 256
        private const val MAX_CAMPAIGN_SAMPLES = 4_000
        private const val MAX_AUX_SAMPLES = 2_000
        private const val MAX_PENDING_EVENTS = 32
        private const val MAX_PENDING_MS = 500L
        private const val MAX_SAMPLE_CACHE = 64
    }

    private val ids = IhgDiskIdIndex(File(file.parentFile, "dataset.ids"))
    private val campaignsDir = File(file.parentFile, "dataset_campaigns")
    private var sampleCount = 0
    private var campaignCount = 0
    private val campaignSymbols = mutableSetOf<String>()
    private var appendOut: FileOutputStream? = null
    private var appendWriter: BufferedWriter? = null
    private var pendingEvents = 0
    private var lastSyncMs = 0L
    private val sampleCache = object : LinkedHashMap<String, IhgLearningSample>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, IhgLearningSample>): Boolean =
            size > MAX_SAMPLE_CACHE
    }
    var wasMigrated: Boolean = false
        private set

    init {
        file.parentFile?.mkdirs()
        ihgRecoverAtomic(file)
        IhgDiskIdIndex.deleteRecursively(campaignsDir)
        check(campaignsDir.mkdirs() || campaignsDir.isDirectory)
        val migrate = placedFillSampleIds != null
        val tmp = if (migrate) File(file.parentFile, file.name + ".migration.tmp") else null
        val tmpOut = tmp?.let { FileOutputStream(it) }
        val writer = tmpOut?.bufferedWriter(Charsets.UTF_8)
        var directionFillCleared = 0
        var unplacedFillCleared = 0
        var lateFillCorrected = 0
        fun writeLine(sample: IhgLearningSample) {
            if (writer != null) {
                writer.write(sample.toJson().toString()); writer.newLine()
            }
        }
        if (file.exists()) file.forEachLine(Charsets.UTF_8) { line ->
            if (line.isBlank()) return@forEachLine
            val parsed = runCatching { IhgLearningSample.fromJson(JSONObject(line)) }.getOrNull()
            if (parsed == null) {
                if (writer != null) { writer.write(line); writer.newLine() }
                return@forEachLine
            }
            var sample = parsed
            if (migrate) {
                if (sample.setup == IHG_DIRECTION_SHADOW && sample.fillLabel != null) {
                    sample = sample.copy(fillLabel = null); directionFillCleared++
                }
                if (sample.sampleId.startsWith("FILL:")) {
                    when {
                        filledSampleIds?.contains(sample.sampleId) == true && sample.fillLabel == 0.0 -> {
                            sample = sample.copy(fillLabel = 1.0); lateFillCorrected++
                        }
                        placedFillSampleIds?.contains(sample.sampleId) != true && sample.fillLabel != null -> {
                            sample = sample.copy(fillLabel = null); unplacedFillCleared++
                        }
                    }
                }
            }
            sampleCache[sample.sampleId] = sample
            if (!ids.contains(sample.sampleId)) {
                ids.appendDuringRebuild(sample.sampleId)
                sampleCount++
                updateCampaign(sample)
                writeLine(sample)
            }
        }
        writer?.flush()
        tmpOut?.fd?.sync()
        writer?.close()
        ids.finishRebuild()
        val changes = directionFillCleared + unplacedFillCleared + lateFillCorrected
        if (changes > 0) {
            wasMigrated = true
            val backup = File(file.parentFile, "dataset.pre-execution-migration.jsonl.bak")
            if (!backup.exists()) {
                FileOutputStream(backup).use { out ->
                    file.inputStream().use { it.copyTo(out) }; out.fd.sync()
                }
            }
            ihgCommitAtomic(tmp!!, file)
            ihgAtomicWrite(File(file.parentFile, "dataset.execution-migration.json"), JSONObject().apply {
                put("schema", "execution-labels-v1"); put("directionFillCleared", directionFillCleared)
                put("unplacedFillCleared", unplacedFillCleared); put("lateFillCorrected", lateFillCorrected)
                put("samples", sampleCount); put("migratedMs", System.currentTimeMillis())
            }.toString().toByteArray(Charsets.UTF_8))
        } else {
            tmp?.delete()
        }
    }

    val version: Int @Synchronized get() = sampleCount
    @Synchronized fun stats() = IhgDatasetStats(sampleCount, campaignCount, campaignSymbols.size)

    private fun campaignFile(key: String): File {
        val hex = IhgDiskIdIndex.digest(key).joinToString("") { "%02x".format(it) }
        return File(campaignsDir, "$hex.json")
    }

    private fun updateCampaign(sample: IhgLearningSample) {
        if (!sample.isRealCampaignSample()) return
        val target = campaignFile(sample.campaignKey)
        val old = if (target.exists()) runCatching {
            IhgCampaignStats.fromJson(JSONObject(target.readText()))
        }.getOrNull() else null
        if (old == null) campaignCount++
        campaignSymbols += sample.symbol
        val next = IhgCampaignStats(
            key = sample.campaignKey, symbol = sample.symbol,
            minCloseMs = if (old == null) sample.closeMs else minOf(old.minCloseMs, sample.closeMs),
            maxCloseMs = if (old == null) sample.closeMs else maxOf(old.maxCloseMs, sample.closeMs),
            count = (old?.count ?: 0) + 1,
        )
        ihgAtomicWrite(target, next.toJson().toString().toByteArray(Charsets.UTF_8))
    }

    private fun ensureAppendWriter() {
        if (appendWriter != null) return
        file.parentFile?.mkdirs()
        val out = FileOutputStream(file, true)
        appendOut = out
        appendWriter = out.bufferedWriter(Charsets.UTF_8)
        lastSyncMs = System.currentTimeMillis()
    }

    private fun syncNow() {
        appendWriter?.flush()
        appendOut?.fd?.sync()
        pendingEvents = 0
        lastSyncMs = System.currentTimeMillis()
    }

    private fun closeAppendWriter(sync: Boolean) {
        try {
            if (sync && appendWriter != null) syncNow() else appendWriter?.flush()
        } finally {
            runCatching { appendWriter?.close() }
            appendWriter = null
            appendOut = null
        }
    }

    @Synchronized
    fun close() = closeAppendWriter(sync = true)

    @Synchronized
    fun forEach(visitor: (IhgLearningSample) -> Unit) {
        appendWriter?.flush()
        if (!file.exists()) return
        file.forEachLine(Charsets.UTF_8) { line ->
            if (line.isBlank()) return@forEachLine
            runCatching { IhgLearningSample.fromJson(JSONObject(line)) }.onSuccess(visitor)
        }
    }

    /** Только обратная совместимость небольших тестов. В production использовать потоковые методы. */
    fun all(): List<IhgLearningSample> = synchronized(this) {
        val seen = HashSet<String>()
        val rows = mutableListOf<IhgLearningSample>()
        forEach { if (seen.add(it.sampleId)) rows += it }
        rows
    }

    @Synchronized
    fun get(id: String): IhgLearningSample? {
        sampleCache[id]?.let { return it }
        appendWriter?.flush()
        if (!file.exists()) return null
        file.bufferedReader(Charsets.UTF_8).use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isBlank()) continue
                val sample = runCatching { IhgLearningSample.fromJson(JSONObject(line)) }.getOrNull()
                if (sample?.sampleId == id) {
                    sampleCache[id] = sample
                    return sample
                }
            }
        }
        return null
    }

    @Synchronized
    fun appendOnce(sample: IhgLearningSample): Boolean {
        if (ids.contains(sample.sampleId)) return false
        ensureAppendWriter()
        appendWriter!!.write(sample.toJson().toString())
        appendWriter!!.newLine()
        // Новый экземпляр после restart обязан видеть событие до отложенного fsync.
        appendWriter!!.flush()
        pendingEvents++
        ids.add(sample.sampleId)
        sampleCache[sample.sampleId] = sample
        sampleCount++
        updateCampaign(sample)
        val now = System.currentTimeMillis()
        val executionEvidence = sample.fillLabel != null || sample.isRealCampaignSample()
        if (executionEvidence || pendingEvents >= MAX_PENDING_EVENTS ||
            now - lastSyncMs >= MAX_PENDING_MS
        ) syncNow()
        return true
    }

    /** Ограниченный детерминированный снимок: кампании не разрываются, история не удаляется. */
    @Synchronized
    fun trainingSnapshot(): List<IhgLearningSample> {
        val newest = PriorityQueue<IhgCampaignStats>(MAX_TRAINING_CAMPAIGNS,
            compareBy<IhgCampaignStats> { it.maxCloseMs }.thenBy { it.key })
        if (campaignsDir.exists()) {
            Files.newDirectoryStream(campaignsDir.toPath()).use { stream ->
                stream.forEach { path ->
                    val stats = runCatching {
                        IhgCampaignStats.fromJson(JSONObject(path.toFile().readText()))
                    }.getOrNull() ?: return@forEach
                    if (newest.size < MAX_TRAINING_CAMPAIGNS) newest += stats else {
                        val first = newest.peek() ?: return@forEach
                        val isNewer = stats.maxCloseMs > first.maxCloseMs ||
                            (stats.maxCloseMs == first.maxCloseMs && stats.key > first.key)
                        if (isNewer) {
                            newest.poll(); newest += stats
                        }
                    }
                }
            }
        }
        val selected = mutableListOf<IhgCampaignStats>()
        var campaignSamples = 0
        newest.sortedWith(compareByDescending<IhgCampaignStats> { it.maxCloseMs }.thenBy { it.key })
            .forEach { stats ->
                if (stats.count > MAX_CAMPAIGN_SAMPLES) return@forEach
                if (selected.isNotEmpty() && campaignSamples + stats.count > MAX_CAMPAIGN_SAMPLES)
                    return@forEach
                selected += stats; campaignSamples += stats.count
            }
        if (selected.isEmpty()) return emptyList()
        val selectedKeys = selected.map { it.key }.toSet()
        val windowStart = selected.minOf { it.minCloseMs }
        val campaigns = mutableListOf<IhgLearningSample>()
        val auxComparator = compareBy<IhgLearningSample> { it.closeMs }.thenBy { it.sampleId }
        val auxiliary = PriorityQueue(MAX_AUX_SAMPLES, auxComparator)
        forEach { sample ->
            when {
                sample.isRealCampaignSample() && sample.campaignKey in selectedKeys -> campaigns += sample
                !sample.isRealCampaignSample() && sample.closeMs >= windowStart -> {
                    if (auxiliary.size < MAX_AUX_SAMPLES) auxiliary += sample else {
                        val first = auxiliary.peek() ?: return@forEach
                        if (auxComparator.compare(sample, first) > 0) {
                            auxiliary.poll(); auxiliary += sample
                        }
                    }
                }
            }
        }
        return (campaigns + auxiliary).sortedWith(
            compareBy<IhgLearningSample> { it.closeMs }.thenBy { it.sampleId })
    }

    @Synchronized
    fun markLearned(idsToMark: Collection<String>, modelVersion: String): List<IhgLearningSample> {
        val wanted = idsToMark.toSet()
        if (wanted.isEmpty() || !file.exists()) return emptyList()
        closeAppendWriter(sync = true)
        val changed = mutableListOf<IhgLearningSample>()
        val tmp = File(file.parentFile, file.name + ".learned.tmp")
        val out = FileOutputStream(tmp)
        val writer = out.bufferedWriter(Charsets.UTF_8)
        file.forEachLine(Charsets.UTF_8) { line ->
            if (line.isBlank()) return@forEachLine
            val old = runCatching { IhgLearningSample.fromJson(JSONObject(line)) }.getOrNull()
            if (old == null) {
                writer.write(line); writer.newLine(); return@forEachLine
            }
            val next = if (old.sampleId in wanted && old.learnedByModel.isBlank()) {
                old.copy(learnedByModel = modelVersion).also { changed += it }
            } else old
            writer.write(next.toJson().toString()); writer.newLine()
        }
        writer.flush(); out.fd.sync(); writer.close()
        if (changed.isNotEmpty()) ihgCommitAtomic(tmp, file) else tmp.delete()
        changed.forEach { sampleCache[it.sampleId] = it }
        return changed
    }

    /** Позднее исполнение исправляет ранее записанный NOFILL без создания второго примера. */
    @Synchronized
    fun markFilled(sampleId: String): Boolean {
        if (!file.exists() || !ids.contains(sampleId)) return false
        closeAppendWriter(sync = true)
        var corrected = false
        var correctedSample: IhgLearningSample? = null
        val tmp = File(file.parentFile, file.name + ".filled.tmp")
        val out = FileOutputStream(tmp)
        val writer = out.bufferedWriter(Charsets.UTF_8)
        file.forEachLine(Charsets.UTF_8) { line ->
            if (line.isBlank()) return@forEachLine
            val old = runCatching { IhgLearningSample.fromJson(JSONObject(line)) }.getOrNull()
            if (old == null) {
                writer.write(line); writer.newLine(); return@forEachLine
            }
            val next = if (old.sampleId == sampleId && old.fillLabel == 0.0) {
                corrected = true
                old.copy(fillLabel = 1.0).also { correctedSample = it }
            } else old
            writer.write(next.toJson().toString()); writer.newLine()
        }
        writer.flush(); out.fd.sync(); writer.close()
        if (corrected) ihgCommitAtomic(tmp, file) else tmp.delete()
        correctedSample?.let { sampleCache[sampleId] = it }
        return corrected
    }
}

class IhgModelRegistry(private val root: File) {
    private val modelsDir = File(root, "models")
    private val manifestFile = File(root, "registry.json")
    private var activeSim: String = IhgNeuralSpec.COLD_VERSION
    private val history = mutableListOf<String>()
    private val hashes = mutableMapOf<String, String>()
    private data class CachedModel(
        val model: IhgTcnModel,
        val jsonModifiedMs: Long,
        val jsonLength: Long,
        val onnxModifiedMs: Long,
        val onnxLength: Long,
    )
    private val modelCache = object : LinkedHashMap<String, CachedModel>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedModel>): Boolean =
            size > 16
    }

    init {
        modelsDir.mkdirs()
        ihgRecoverAtomic(manifestFile)
        if (manifestFile.exists()) runCatching {
            val o = JSONObject(manifestFile.readText())
            activeSim = o.optString("activeSim", activeSim)
            history += o.optJSONArray("history")?.let { a -> List(a.length()) { a.getString(it) } }.orEmpty()
            o.optJSONObject("hashes")?.let { h -> h.keys().forEach { k -> hashes[k] = h.getString(k) } }
        }
        if (modelFile(IhgNeuralSpec.COLD_VERSION).exists().not()) {
            val cold = IhgTcnModel(IhgTcnWeights.cold(), IhgModelMeta(
                version = IhgNeuralSpec.COLD_VERSION, status = "COLD_START",
                trained = false, validated = false, executionValidated = false, createdMs = 0L,
            ))
            save(cold)
            activeSim = IhgNeuralSpec.COLD_VERSION; persist()
        }
        if (!modelFile(activeSim).exists()) activeSim = IhgNeuralSpec.COLD_VERSION
    }

    private fun modelFile(version: String) = File(modelsDir, "$version.json")
    private fun onnxFile(version: String) = File(modelsDir, "$version.onnx")
    private fun persist() {
        ihgAtomicWrite(manifestFile, JSONObject().apply {
            put("activeSim", activeSim); put("history", JSONArray(history))
            put("hashes", JSONObject().apply { hashes.forEach { (k, v) -> put(k, v) } })
        }.toString().toByteArray(Charsets.UTF_8))
    }

    @Synchronized
    fun save(model: IhgTcnModel) {
        val onnx = IhgOnnxCodec.write(model.weights)
        ihgAtomicWrite(modelFile(model.meta.version), model.toJson().toString().toByteArray(Charsets.UTF_8))
        ihgAtomicWrite(onnxFile(model.meta.version), onnx)
        hashes[model.meta.version] = IhgOnnxCodec.sha256(onnx)
        persist()
        modelCache.remove(model.meta.version)
    }

    @Synchronized
    fun load(version: String): IhgTcnModel {
        val json = modelFile(version)
        val onnx = onnxFile(version)
        ihgRecoverAtomic(json); ihgRecoverAtomic(onnx)
        val jsonModifiedMs = json.lastModified()
        val jsonLength = json.length()
        val onnxModifiedMs = onnx.lastModified()
        val onnxLength = onnx.length()
        modelCache[version]?.let { cached ->
            if (
                cached.jsonModifiedMs == jsonModifiedMs && cached.jsonLength == jsonLength &&
                cached.onnxModifiedMs == onnxModifiedMs && cached.onnxLength == onnxLength
            ) return cached.model
        }
        val model = IhgTcnModel.fromJson(JSONObject(json.readText()))
        require(model.meta.schema == IhgNeuralSpec.SCHEMA) { "Unsupported model schema" }
        val expected = hashes[version]
        if (expected != null) require(IhgOnnxCodec.sha256(onnx.readBytes()) == expected) {
            "ONNX hash mismatch for $version"
        }
        modelCache[version] = CachedModel(
            model = model,
            jsonModifiedMs = jsonModifiedMs,
            jsonLength = jsonLength,
            onnxModifiedMs = onnxModifiedMs,
            onnxLength = onnxLength,
        )
        return model
    }

    @Synchronized fun activeSimVersion(): String = activeSim
    @Synchronized fun activeSimModel(): IhgTcnModel = load(activeSim)
    @Synchronized fun onnxBytes(version: String): ByteArray = onnxFile(version).readBytes()
    @Synchronized fun versions(): List<String> = modelsDir.listFiles().orEmpty()
        .filter { it.extension == "json" }.map { it.nameWithoutExtension }.sorted()
    @Synchronized fun validatedVersions(executionOnly: Boolean = false): List<String> =
        versions().mapNotNull { v ->
            runCatching {
                load(v).takeIf {
                    it.meta.validated && it.meta.trained &&
                        (!executionOnly || it.meta.executionValidated)
                }?.meta?.version
            }.getOrNull()
        }

    @Synchronized
    fun promoteSim(version: String, fromVersion: String = activeSim) {
        val model = load(version)
        require(model.meta.validated && model.meta.trained) { "Unvalidated model cannot be promoted" }
        if (fromVersion != version && modelFile(fromVersion).exists()) {
            history.remove(fromVersion); history += fromVersion
            while (history.size > 8) history.removeFirst()
        }
        activeSim = version; persist()
    }

    @Synchronized
    fun rollbackSim(): String? {
        val target = history.removeLastOrNull() ?: return null
        val from = activeSim
        if (modelFile(target).exists()) {
            activeSim = target; history += from; persist(); return target
        }
        return null
    }
}
