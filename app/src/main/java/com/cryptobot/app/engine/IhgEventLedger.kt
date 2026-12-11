package com.cryptobot.app.engine

import org.json.JSONObject
import java.io.BufferedWriter
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** JSONL event ledger: одна хронология для решения, исполнения, исхода и обучения. */
data class IhgLedgerEvent(
    val eventId: String,
    val botId: String,
    val symbol: String,
    val tsMs: Long,
    val type: String,
    val candidateId: String = "",
    val decisionId: String = "",
    val orderId: String = "",
    val cycleId: String = "",
    val campaignId: String = "",
    val featureSnapshotId: String = "",
    val modelVersion: String = "",
    val datasetVersion: String = "",
    val payload: JSONObject = JSONObject(),
) {
    fun toJson() = JSONObject().apply {
        put("eventId", eventId); put("botId", botId); put("symbol", symbol)
        put("tsMs", tsMs); put("type", type); put("candidateId", candidateId)
        put("decisionId", decisionId); put("orderId", orderId); put("cycleId", cycleId)
        put("campaignId", campaignId); put("featureSnapshotId", featureSnapshotId)
        put("modelVersion", modelVersion); put("datasetVersion", datasetVersion)
        put("payload", payload)
    }

    companion object {
        fun fromJson(o: JSONObject) = IhgLedgerEvent(
            eventId = o.getString("eventId"), botId = o.getString("botId"),
            symbol = o.getString("symbol"), tsMs = o.getLong("tsMs"), type = o.getString("type"),
            candidateId = o.optString("candidateId"), decisionId = o.optString("decisionId"),
            orderId = o.optString("orderId"), cycleId = o.optString("cycleId"),
            campaignId = o.optString("campaignId"), featureSnapshotId = o.optString("featureSnapshotId"),
            modelVersion = o.optString("modelVersion"), datasetVersion = o.optString("datasetVersion"),
            payload = o.optJSONObject("payload") ?: JSONObject(),
        )
    }
}

object IhgLedgerTypes {
    const val SIGNAL = "SIGNAL"
    const val CANDIDATE = "CANDIDATE"
    const val FEATURES = "FEATURES"
    const val MODEL_OUTPUT = "MODEL_OUTPUT"
    const val DECISION = "DECISION"
    const val ORDER = "ORDER"
    const val PARTIAL_FILL = "PARTIAL_FILL"
    const val FILLED = "FILLED"
    const val EXIT = "EXIT"
    const val CAMPAIGN_CLOSED = "CAMPAIGN_CLOSED"
    const val LEARNING_SAMPLE_ADDED = "LEARNING_SAMPLE_ADDED"
    const val TRAINING_STARTED = "TRAINING_STARTED"
    const val VALIDATION_PASSED = "VALIDATION_PASSED"
    const val VALIDATION_FAILED = "VALIDATION_FAILED"
    const val MODEL_PROMOTED = "MODEL_PROMOTED"
    const val MODEL_ROLLED_BACK = "MODEL_ROLLED_BACK"
    const val LEARNED = "LEARNED"
    const val NN_ACTIVATED = "NN_ACTIVATED"
    const val COLD_START = "COLD_START"
    const val LIVE_NN_ENABLED_MANUALLY = "LIVE_NN_ENABLED_MANUALLY"
    const val LIVE_NN_DISABLED = "LIVE_NN_DISABLED"
    const val NN_INFERENCE_FAILED = "NN_INFERENCE_FAILED"
}

/**
 * Полная история находится только в JSONL. Heap не содержит список событий или всех ID.
 * Индекс является производной: после restart он заново строится из журнала, поэтому
 * авария между записью журнала и индекса не создаёт phantom-dedup.
 */
class IhgEventLedger(private val directory: File, val botId: String, val symbol: String) : Closeable {
    companion object {
        private const val MAX_RECOVERY_WARNINGS = 32
        private const val MAX_PENDING_EVENTS = 32
        private const val MAX_PENDING_MS = 500L
        private const val MAX_FEATURE_CACHE = 64
        private val BATCHED_TYPES = setOf(
            IhgLedgerTypes.SIGNAL,
            IhgLedgerTypes.CANDIDATE,
            IhgLedgerTypes.FEATURES,
            IhgLedgerTypes.MODEL_OUTPUT,
            IhgLedgerTypes.DECISION,
            IhgLedgerTypes.NN_ACTIVATED,
            IhgLedgerTypes.COLD_START,
        )
    }

    private val file = File(directory, "${safe(botId)}.jsonl")
    private val ids = IhgDiskIdIndex(File(directory, "${safe(botId)}.ids"))
    private var appendOut: FileOutputStream? = null
    private var appendWriter: BufferedWriter? = null
    private var pendingEvents = 0
    private var lastSyncMs = 0L
    private val featureCache = object : LinkedHashMap<String, IhgLedgerEvent>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, IhgLedgerEvent>): Boolean =
            size > MAX_FEATURE_CACHE
    }
    private val featureByIdCache = object : LinkedHashMap<String, IhgLedgerEvent>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, IhgLedgerEvent>): Boolean =
            size > MAX_FEATURE_CACHE
    }
    val recoveryWarnings = mutableListOf<String>()
    private var recoveryWarningCount = 0

    private fun featureKey(decisionId: String, featureSnapshotId: String): String =
        "$decisionId\u0000$featureSnapshotId"

    private fun cacheFeature(event: IhgLedgerEvent) {
        if (event.type != IhgLedgerTypes.FEATURES || event.decisionId.isBlank()) return
        featureCache[event.decisionId] = event
        if (event.featureSnapshotId.isNotBlank()) {
            featureByIdCache[featureKey(event.decisionId, event.featureSnapshotId)] = event
        }
    }

    init {
        directory.mkdirs()
        if (file.exists()) {
            file.forEachLine(Charsets.UTF_8) { line ->
                if (line.isBlank()) return@forEachLine
                runCatching { IhgLedgerEvent.fromJson(JSONObject(line)) }
                    .onSuccess { e ->
                        if (!ids.contains(e.eventId)) ids.appendDuringRebuild(e.eventId)
                        cacheFeature(e)
                    }
                    .onFailure {
                        recoveryWarningCount++
                        if (recoveryWarnings.size < MAX_RECOVERY_WARNINGS) {
                            recoveryWarnings += "Повреждённая строка ledger сохранена в файле: ${it.message}"
                        }
                    }
            }
        }
        ids.finishRebuild()
        if (recoveryWarningCount > MAX_RECOVERY_WARNINGS) {
            recoveryWarnings += "Ещё повреждённых строк: ${recoveryWarningCount - MAX_RECOVERY_WARNINGS}"
        }
    }

    private fun ensureAppendWriter() {
        if (appendWriter != null) return
        directory.mkdirs()
        val out = FileOutputStream(file, true)
        appendOut = out
        appendWriter = out.bufferedWriter(Charsets.UTF_8)
        lastSyncMs = System.currentTimeMillis()
    }

    /** Flush видимости для читателей отдельно от более дорогой синхронизации накопителя. */
    private fun flushForReaders() {
        appendWriter?.flush()
    }

    private fun syncNow() {
        appendWriter?.flush()
        appendOut?.fd?.sync()
        pendingEvents = 0
        lastSyncMs = System.currentTimeMillis()
    }

    @Synchronized
    fun appendOnce(event: IhgLedgerEvent): Boolean {
        require(event.botId == botId) { "Ledger bot mismatch" }
        if (ids.contains(event.eventId)) return false
        ensureAppendWriter()
        appendWriter!!.write(event.toJson().toString())
        appendWriter!!.newLine()
        // Видимость для других экземпляров и restart не откладываем; группируется только fsync.
        appendWriter!!.flush()
        pendingEvents++
        val now = System.currentTimeMillis()
        // Неизвестные и исполнительные события не откладываем: безопасный default — fsync.
        if (event.type !in BATCHED_TYPES || pendingEvents >= MAX_PENDING_EVENTS ||
            now - lastSyncMs >= MAX_PENDING_MS
        ) syncNow()
        ids.add(event.eventId)
        cacheFeature(event)
        return true
    }

    /** Потоковый replay без материализации журнала. */
    fun forEachEvent(visitor: (IhgLedgerEvent) -> Unit) = synchronized(this) {
        flushForReaders()
        if (!file.exists()) return@synchronized
        file.forEachLine(Charsets.UTF_8) { line ->
            if (line.isBlank()) return@forEachLine
            runCatching { IhgLedgerEvent.fromJson(JSONObject(line)) }
                .onSuccess(visitor)
        }
    }

    fun contains(id: String): Boolean = synchronized(this) { ids.contains(id) }

    /** Поздний ORDER/FILLED восстанавливает feature своего decisionId с диска. */
    fun latestFeatureForDecision(decisionId: String): IhgLedgerEvent? =
        featureForDecision(decisionId, featureSnapshotId = "")

    fun featureForDecision(decisionId: String, featureSnapshotId: String): IhgLedgerEvent? = synchronized(this) {
        if (featureSnapshotId.isBlank()) {
            featureCache[decisionId]?.let { return@synchronized it }
        } else {
            featureByIdCache[featureKey(decisionId, featureSnapshotId)]?.let { return@synchronized it }
        }
        var found: IhgLedgerEvent? = null
        forEachEvent { e ->
            if (e.type == IhgLedgerTypes.FEATURES && e.decisionId == decisionId &&
                (featureSnapshotId.isBlank() || e.featureSnapshotId == featureSnapshotId)
            ) found = e
        }
        if (found != null) cacheFeature(found!!)
        found
    }

    /** Сырой потоковый экспорт полной истории, включая сохранённые повреждённые строки. */
    fun writeJsonl(out: Appendable) = synchronized(this) {
        flushForReaders()
        if (!file.exists()) return@synchronized
        file.bufferedReader(Charsets.UTF_8).use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isNotEmpty()) out.append(line).append('\n')
            }
        }
    }

    fun writeText(out: Appendable) = synchronized(this) {
        val df = SimpleDateFormat("dd.MM.yyyy HH:mm:ss.SSS", Locale.US)
        out.append("IHG neural event ledger · ").append(symbol).append(" · ").append(botId).append('\n')
        forEachEvent { e ->
            out.append(df.format(Date(e.tsMs))).append(" | ").append(e.type)
                .append(" | ").append(IhgLedgerText.human(e)).append('\n')
                .append("  ids: candidate=").append(e.candidateId)
                .append(" decision=").append(e.decisionId).append(" order=").append(e.orderId)
                .append(" cycle=").append(e.cycleId).append(" campaign=").append(e.campaignId)
                .append(" feature=").append(e.featureSnapshotId).append(" model=").append(e.modelVersion)
                .append(" dataset=").append(e.datasetVersion).append('\n')
        }
    }

    // Только для небольших выгрузок и обратной совместимости тестов. Большие журналы
    // выгружаются через write*-варианты напрямую в файловый Writer.
    fun exportJsonl(): String = buildString { writeJsonl(this) }
    fun exportText(): String = buildString { writeText(this) }

    @Synchronized
    override fun close() {
        try {
            if (appendWriter != null) syncNow()
        } finally {
            runCatching { appendWriter?.close() }
            appendWriter = null
            appendOut = null
            ids.close()
        }
    }

    private fun safe(v: String) = v.replace(Regex("[^A-Za-z0-9_.-]"), "_")
}

object IhgLedgerText {
    fun human(e: IhgLedgerEvent): String {
        val p = e.payload
        return when (e.type) {
            IhgLedgerTypes.SIGNAL -> "сигнал ${p.optString("side")} ${p.optString("setup")}/${p.optString("trigger")}"
            IhgLedgerTypes.CANDIDATE -> "кандидат сформирован, EV плана ${p.optDouble("plannedEv").let { "%.6f".format(it) }}"
            IhgLedgerTypes.FEATURES -> "зафиксированы признаки ${p.optInt("candleCount")} баров, schema=${p.optString("schema")}"
            IhgLedgerTypes.MODEL_OUTPUT -> "pNet=${"%.4f".format(p.optDouble("pNet"))}, pFill=${"%.4f".format(p.optDouble("pFill"))}, net/h=${"%.4f".format(p.optDouble("netPerHour"))}, adverse=${"%.4f".format(p.optDouble("adverse"))}"
            IhgLedgerTypes.DECISION -> "${p.optString("verdict")}: ${p.optString("why")}"
            IhgLedgerTypes.ORDER -> "ордер ${p.optString("linkId")} qty=${p.optDouble("qty")} price=${p.optDouble("limit", p.optDouble("price"))}"
            IhgLedgerTypes.PARTIAL_FILL -> "частичное исполнение qty=${p.optDouble("totalQty")} fillPrice=${p.optDouble("fillPrice")}"
            IhgLedgerTypes.FILLED -> "исполнение qty=${p.optDouble("totalQty")} fillPrice=${p.optDouble("fillPrice")}"
            IhgLedgerTypes.EXIT -> "выход ${p.optString("side")}: net=${"%.6f".format(p.optDouble("net"))}, причина=${p.optString("exitReason", p.optString("reason"))}"
            IhgLedgerTypes.CAMPAIGN_CLOSED -> "кампания закрыта: net=${"%.6f".format(p.optDouble("net"))}, peak=${"%.6f".format(p.optDouble("peak"))}, trough=${"%.6f".format(p.optDouble("trough"))}"
            IhgLedgerTypes.LEARNING_SAMPLE_ADDED -> "пример ${p.optString("kind", "CAMPAIGN")} добавлен в replay dataset: ${p.optString("sampleId")}"
            IhgLedgerTypes.TRAINING_STARTED -> "обучение запущено: примеров=${p.optInt("samples")}, кампаний=${p.optInt("campaigns")}, монет=${p.optInt("symbols")}"
            IhgLedgerTypes.VALIDATION_PASSED -> "валидация пройдена: ${p.optJSONObject("metrics")?.toString() ?: "метрики в JSONL"}"
            IhgLedgerTypes.VALIDATION_FAILED -> "валидация не пройдена: ${p.optString("error", p.optString("why", p.optJSONObject("metrics")?.toString() ?: "причина в JSONL"))}"
            IhgLedgerTypes.MODEL_PROMOTED -> "SIM champion: ${p.optString("from")} → ${e.modelVersion}"
            IhgLedgerTypes.MODEL_ROLLED_BACK -> "rollback SIM → ${e.modelVersion}"
            IhgLedgerTypes.LEARNED -> "пример использован обучением модели ${e.modelVersion}"
            IhgLedgerTypes.NN_ACTIVATED -> "нейросеть активирована: ${p.optString("mode")}"
            IhgLedgerTypes.COLD_START -> "COLD_START: нет обученных весов, только ограниченное SIM-исследование"
            IhgLedgerTypes.LIVE_NN_ENABLED_MANUALLY -> "LIVE нейросеть вручную допущена: ${e.modelVersion}"
            IhgLedgerTypes.LIVE_NN_DISABLED -> "LIVE нейросеть отключена; автоматической подмены нет"
            IhgLedgerTypes.NN_INFERENCE_FAILED -> "сбой inference: ${p.optString("error")}"
            else -> p.toString()
        }
    }
}
