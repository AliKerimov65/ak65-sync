package com.cryptobot.app.engine

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

private data class IhgDecisionTrace(
    val key: String,
    val botId: String,
    val symbol: String,
    val decisionId: String,
    val candidateId: String,
    val side: IhgLegSide,
    val setup: String,
    val createdMs: Long,
    val expiresAtMs: Long,
    var riskQty: Double,
    var feature: IhgFeatureSnapshot? = null,
    var modelVersion: String = "",
    var orderId: String = "",
    var campaignKey: String = "",
    var cycleId: String = "",
    var lastFillQty: Double = 0.0,
    var fillComplete: Boolean = false,
    var expired: Boolean = false,
    var featureLookupDone: Boolean = false,
)

private data class IhgDirectionTrack(
    val key: String,
    val botId: String,
    val symbol: String,
    val createdMs: Long,
    val horizonMs: Long,
    val entryPrice: Double,
    val qty: Double,
    val fundingRate8h: Double,
    val modelVersion: String,
    val features: MutableMap<IhgLegSide, IhgFeatureSnapshot> = mutableMapOf(),
    val labeled: MutableSet<IhgLegSide> = mutableSetOf(),
)

private data class IhgCampaignTrack(
    val key: String,
    val botId: String,
    val startMs: Long,
    val decisionIds: MutableSet<String> = linkedSetOf(),
    var peakNet: Double = Double.NEGATIVE_INFINITY,
    var troughNet: Double = Double.POSITIVE_INFINITY,
    var closed: Boolean = false,
)

private class IhgNeuralSession(val model: IhgTcnModel, onnx: IhgOnnxInference?) {
    val inference = onnx
    fun close() = inference?.close()
}

private data class IhgOrderEvidence(val placed: IhgDiskIdIndex, val filled: IhgDiskIdIndex)

private fun buildOrderEvidence(rootDir: File): IhgOrderEvidence {
    val placed = IhgDiskIdIndex(File(rootDir, "order-placed.ids"))
    val filled = IhgDiskIdIndex(File(rootDir, "order-filled.ids"))
    File(rootDir, "bots").listFiles()?.filter { it.isDirectory }?.forEach { botDir ->
        File(botDir, "ledger").listFiles()?.filter { it.extension == "jsonl" }?.forEach { source ->
            source.forEachLine(Charsets.UTF_8) { line ->
                if (line.isBlank()) return@forEachLine
                val e = runCatching { IhgLedgerEvent.fromJson(JSONObject(line)) }.getOrNull()
                    ?: return@forEachLine
                if (e.decisionId.isBlank()) return@forEachLine
                val sampleId = "FILL:${e.botId}:${e.decisionId}"
                when (e.type) {
                    IhgLedgerTypes.ORDER -> if (!placed.contains(sampleId)) placed.appendDuringRebuild(sampleId)
                    IhgLedgerTypes.PARTIAL_FILL, IhgLedgerTypes.FILLED -> {
                        if (!placed.contains(sampleId)) placed.appendDuringRebuild(sampleId)
                        if (!filled.contains(sampleId)) filled.appendDuringRebuild(sampleId)
                    }
                }
            }
        }
    }
    placed.finishRebuild(); filled.finishRebuild()
    return IhgOrderEvidence(placed, filled)
}

/** Общий центр всех SIM-монет: registry, replay, training, inference и lineage. */
class IhgNeuralCenter(private val rootDir: File) {
    private val registry = IhgModelRegistry(rootDir)
    private val orderEvidence = buildOrderEvidence(rootDir)
    private val dataset = IhgDatasetStore(File(rootDir, "dataset.jsonl"),
        orderEvidence.placed, orderEvidence.filled)
    private val ledgers = ConcurrentHashMap<String, IhgEventLedger>()
    private val traces = ConcurrentHashMap<String, IhgDecisionTrace>()
    private val directionTracks = ConcurrentHashMap<String, IhgDirectionTrack>()
    private val directionCache = ConcurrentHashMap<String, IhgDirectionGuidance>()
    private val campaigns = ConcurrentHashMap<String, IhgCampaignTrack>()
    private val sessions = ConcurrentHashMap<String, IhgNeuralSession>()
    private val livePins = ConcurrentHashMap<String, String>()
    private val inferenceErrors = ConcurrentHashMap.newKeySet<String>()
    private val exitStreaks = ConcurrentHashMap<String, Int>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val training = AtomicBoolean(false)
    @Volatile private var lastValidation = "ещё не выполнялась"
    @Volatile private var lastError = ""
    @Volatile private var lastTrainedDataset = 0

    init {
        lastTrainedDataset = registry.versions().mapNotNull { v ->
            runCatching { registry.load(v).meta.datasetVersion }.getOrNull()
        }.maxOrNull() ?: 0
        // Миграция меток обязана вызвать новое обучение даже при неизменном числе samples.
        if (dataset.wasMigrated && lastTrainedDataset >= dataset.version) {
            lastTrainedDataset = (dataset.version - 1).coerceAtLeast(0)
        }
    }

    private fun ledger(botId: String, symbol: String): IhgEventLedger =
        ledgers.computeIfAbsent(botId) {
            IhgEventLedger(File(rootDirectory(botId), "ledger"), botId, symbol).also { replay(it) }
        }

    private fun rootDirectory(botId: String): File = File(rootDir, "bots/$botId")

    private fun traceKey(botId: String, decisionId: String) = "$botId:$decisionId"

    private fun ensureTrace(e: IhgLedgerEvent): IhgDecisionTrace {
        val key = traceKey(e.botId, e.decisionId)
        return traces.computeIfAbsent(key) {
            val p = e.payload
            IhgDecisionTrace(key, e.botId, e.symbol, e.decisionId, e.candidateId,
                IhgLegSide.valueOf(p.optString("side", "LONG")), p.optString("setup"),
                p.optLong("createdMs", e.tsMs), p.optLong("expiresAtMs", e.tsMs),
                p.optDouble("riskQty"))
        }
    }

    private fun restoreDirectionFeature(e: IhgLedgerEvent, feature: IhgFeatureSnapshot) {
        val p = e.payload
        val key = p.optString("trackKey").ifBlank { return }
        val track = directionTracks.computeIfAbsent(key) {
            IhgDirectionTrack(key, e.botId, e.symbol, feature.createdMs,
                p.optLong("horizonMs", feature.createdMs), p.optDouble("entryPrice"),
                p.optDouble("riskQty"), p.optDouble("fundingRate8h"), e.modelVersion)
        }
        track.features[feature.side] = feature
    }

    private fun replay(ledger: IhgEventLedger) {
        // ORDER/FILLED и восстановление canonical feature объединены в один проход.
        // Если ORDER встретился раньше своего FEATURES, canonicalFeatures применится ниже.
        val canonicalFeatures = mutableMapOf<String, String>()
        var replayMs = 0L
        ledger.forEachEvent { e ->
            replayMs = max(replayMs, e.tsMs)
            if ((e.type == IhgLedgerTypes.ORDER || e.type == IhgLedgerTypes.PARTIAL_FILL ||
                    e.type == IhgLedgerTypes.FILLED) && e.featureSnapshotId.isNotBlank()
            ) {
                val key = traceKey(e.botId, e.decisionId)
                canonicalFeatures[key] = e.featureSnapshotId
                val trace = ensureTrace(e)
                if (trace.feature?.id != e.featureSnapshotId) {
                    val canonicalEvent = ledger.featureForDecision(e.decisionId, e.featureSnapshotId)
                    val parsed = runCatching {
                        IhgFeatureSnapshot.fromJson(canonicalEvent!!.payload.getJSONObject("feature"))
                    }.getOrNull()
                    if (parsed != null) trace.feature = parsed
                }
            }
            when (e.type) {
                IhgLedgerTypes.CANDIDATE -> ensureTrace(e)
                IhgLedgerTypes.FEATURES -> {
                    val parsed = runCatching {
                        IhgFeatureSnapshot.fromJson(e.payload.getJSONObject("feature"))
                    }.getOrNull()
                    if (e.payload.optString("purpose") == "DIRECTION") {
                        if (parsed != null) restoreDirectionFeature(e, parsed)
                    } else {
                        val t = ensureTrace(e)
                        val canonical = canonicalFeatures[t.key]
                        if ((canonical != null && e.featureSnapshotId == canonical) ||
                            (canonical == null && t.feature == null)) t.feature = parsed
                        t.modelVersion = e.modelVersion
                    }
                }
                IhgLedgerTypes.DECISION -> {
                    if (e.payload.optString("purpose") == "DIRECTION") return@forEachEvent
                    // EXIT decisions не создают фиктивный входной trace.
                    val t = traces[traceKey(e.botId, e.decisionId)] ?: return@forEachEvent
                    val approvedQty = e.payload.optDouble("riskQty")
                    if (e.payload.optString("verdict") == "APPROVED" &&
                        approvedQty.isFinite() && approvedQty > 0.0) t.riskQty = approvedQty
                }
                IhgLedgerTypes.ORDER -> {
                    val t = ensureTrace(e); t.orderId = e.orderId
                    if (e.campaignId.isNotBlank()) t.campaignKey = e.campaignId
                }
                IhgLedgerTypes.PARTIAL_FILL, IhgLedgerTypes.FILLED -> {
                    val t = ensureTrace(e)
                    t.lastFillQty = max(t.lastFillQty, e.payload.optDouble("totalQty"))
                    t.fillComplete = t.fillComplete || e.type == IhgLedgerTypes.FILLED
                    t.campaignKey = e.campaignId; t.cycleId = e.cycleId
                    campaign(e.campaignId, e.botId, e.tsMs)?.decisionIds?.add(t.key)
                }
                IhgLedgerTypes.EXIT -> Unit
                IhgLedgerTypes.CAMPAIGN_CLOSED -> {
                    campaigns.remove(e.campaignId)?.decisionIds?.forEach { traces.remove(it) }
                }
                IhgLedgerTypes.LEARNING_SAMPLE_ADDED -> {
                    val id = e.payload.optString("sampleId")
                    if (id.startsWith("FILL:")) traces[id.removePrefix("FILL:")]?.expired = true
                    if (e.payload.optString("kind") == IHG_DIRECTION_SHADOW) {
                        val track = directionTracks[e.payload.optString("trackKey")]
                        val side = runCatching {
                            IhgLegSide.valueOf(e.payload.optString("side"))
                        }.getOrNull()
                        if (track != null && side != null) track.labeled += side
                    }
                }
            }
        }
        directionTracks.entries.filter {
            it.value.labeled.size == IhgLegSide.entries.size ||
                it.value.horizonMs + 15 * 60_000L < replayMs
        }.forEach { directionTracks.remove(it.key, it.value) }
    }

    private fun campaign(key: String, botId: String, startMs: Long): IhgCampaignTrack? {
        if (key.isBlank()) return null
        return campaigns.computeIfAbsent(key) { IhgCampaignTrack(key, botId, startMs) }
    }

    private fun event(botId: String, symbol: String, type: String, eventId: String,
                      tsMs: Long, decisionId: String = "", candidateId: String = "",
                      orderId: String = "", cycleId: String = "", campaignId: String = "",
                      featureId: String = "", modelVersion: String = "",
                      datasetVersion: String = dataset.version.toString(), payload: JSONObject = JSONObject()) {
        ledger(botId, symbol).appendOnce(IhgLedgerEvent(eventId, botId, symbol, tsMs, type,
            candidateId, decisionId, orderId, cycleId, campaignId, featureId,
            modelVersion, datasetVersion, payload))
    }

    private fun session(version: String, sim: Boolean): IhgNeuralSession {
        // SIM fallback и боевой ONNX — разные сессии даже для одной версии модели.
        val sessionKey = "$version:${if (sim) "SIM" else "LIVE"}"
        val result = sessions.computeIfAbsent(sessionKey) {
            val model = registry.load(version)
            val onnx = runCatching { IhgOnnxInference(registry.onnxBytes(version)) }
                .onFailure {
                    lastError = "ONNX $version: ${it.message}"
                    if (!sim) throw it
                }.getOrNull()
            val now = System.currentTimeMillis()
            centerEvent(IhgLedgerTypes.NN_ACTIVATED, "nn-activated:$version:$sim", now, version,
                JSONObject().put("mode", if (sim) "SIM" else "LIVE_MANUAL")
                    .put("engine", if (onnx != null) "ONNX" else "JVM_SIM_FALLBACK")
                    .put("validated", model.meta.validated)
                    .put("executionValidated", model.meta.executionValidated))
            if (!model.meta.trained && sim) {
                centerEvent(IhgLedgerTypes.COLD_START, "cold-start:$version", now, version,
                    JSONObject().put("legCap", IhgRiskGovernor.COLD_START_LEG_CAP)
                        .put("meaning", "limited SIM exploration, not a proven edge"))
            }
            IhgNeuralSession(model, onnx)
        }
        // Активная SIM и все вручную закреплённые LIVE-модели остаются; старые
        // native-сессии после promotion/rollback обязаны освобождаться.
        val required = livePins.values.mapTo(mutableSetOf()) { "$it:LIVE" }
        required += "${registry.activeSimVersion()}:SIM"
        required += sessionKey
        sessions.keys.filter { it !in required }.forEach { stale ->
            sessions.remove(stale)?.close()
        }
        return result
    }

    private fun score(trace: IhgDecisionTrace, feature: IhgFeatureSnapshot,
                      modelVersion: String, sim: Boolean): Pair<IhgModelOutput, String> {
        val s = session(modelVersion, sim)
        return try {
            val out = when {
                s.inference != null -> s.inference.output(feature, s.model.weights)
                sim -> IhgTcnForward.output(feature, s.model.weights)
                else -> throw IllegalStateException("LIVE requires ONNX inference")
            }
            out to if (s.inference != null) "ONNX" else "JVM_SIM_FALLBACK"
        } catch (t: Throwable) {
            val key = "$modelVersion:${if (sim) "SIM" else "LIVE"}:${t.javaClass.simpleName}"
            if (inferenceErrors.add(key)) event(trace.botId, trace.symbol, IhgLedgerTypes.NN_INFERENCE_FAILED,
                "nn-failure:$key", feature.createdMs, decisionId = trace.decisionId,
                candidateId = trace.candidateId, modelVersion = modelVersion,
                payload = JSONObject().put("error", "${t.javaClass.simpleName}: ${t.message}"))
            if (sim) IhgTcnForward.output(feature, s.model.weights) to "JVM_SIM_FALLBACK" else throw t
        }
    }


    private data class Scored(
        val side: IhgLegSide, val output: IhgModelOutput, val decision: Ihg2EntryDecision?,
        val approved: Boolean, val why: String, val legMul: Double, val stepMul: Double, val tpMul: Double,
    )

    private fun riskInput(config: IhgConfig, st: Ihg2State, feature: IhgFeatureSnapshot,
                          validated: Boolean): IhgRiskInput = IhgRiskInput(
        liveMode = !config.paperMode, modelValidated = validated,
        equity = st.netEquity().coerceAtLeast(1.0), dailyNetPnl = st.dayNetPnl,
        dailyLossPct = config.dailyLossPct, campaignNet = st.campaignNet(),
        campaignLossLimitPct = IhgDoctrine.CAMPAIGN_STRESS_LOSS_LIMIT_PCT,
        usedMargin = st.frzL + st.frzS, availableMargin = st.mirrorAvailable,
        marginCapPct = min(config.grossMarginPct, config.symbolMarginPct),
        featureAgeMs = feature.createdMs - feature.candlesEndMs,
        candleCount = feature.candleCount, s7Shield = st.s7Shield,
    )

    private fun outputJson(o: IhgModelOutput) = JSONObject().apply {
        put("pNet", o.pNetPositive); put("pFill", o.pFill); put("netPerHour", o.netPerHour)
        put("adverse", o.pAdverseSelection); put("mae", o.maeUsdt); put("mfe", o.mfeUsdt)
        put("holdHours", o.holdHours); put("outcome", org.json.JSONArray(o.outcomeProbabilities))
    }

    private fun scopedFeatureId(scope: String, modelVersion: String, values: FloatArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(scope.toByteArray(Charsets.UTF_8))
        digest.update(modelVersion.toByteArray(Charsets.UTF_8))
        val buffer = ByteBuffer.allocate(4)
        values.forEach { value ->
            buffer.clear(); digest.update(buffer.putFloat(value).array())
        }
        val hex = digest.digest().joinToString("") { "%02x".format(it) }
        return "$scope:$hex"
    }

    private fun candidate(config: IhgConfig, d: Ihg2EntryDecision, nowMs: Long): IhgDecisionTrace {
        val key = traceKey(config.id, d.decisionId)
        val candidateId = "cand:$key"
        val common = JSONObject().put("side", d.side.name).put("setup", d.setup)
            .put("trigger", d.trigger).put("createdMs", nowMs).put("expiresAtMs", d.expiresAtMs)
            .put("riskQty", d.riskQty).put("plannedEv", d.expectedValueNet)
            .put("limitPrice", d.limitPrice)
        event(config.id, config.symbol, IhgLedgerTypes.SIGNAL, "signal:$key", nowMs,
            d.decisionId, candidateId, payload = common)
        event(config.id, config.symbol, IhgLedgerTypes.CANDIDATE, "candidate:$key", nowMs,
            d.decisionId, candidateId, payload = common)
        return traces.computeIfAbsent(key) {
            IhgDecisionTrace(key, config.id, config.symbol, d.decisionId, candidateId,
                d.side, d.setup, nowMs, d.expiresAtMs, d.riskQty)
        }
    }

    private fun scoreCandidate(config: IhgConfig, st: Ihg2State, d: Ihg2EntryDecision,
                               modelVersion: String, validated: Boolean, nowMs: Long): Scored {
        val trace = candidate(config, d, nowMs)
        val rawFeature = IhgNeuralFeatures.snapshot(st, config.symbol, d, nowMs)
        val featureId = scopedFeatureId("fs:${trace.key}", modelVersion, rawFeature.values)
        val feature = rawFeature.copy(id = featureId)
        if (trace.orderId.isBlank()) trace.feature = feature
        trace.modelVersion = modelVersion
        event(config.id, config.symbol, IhgLedgerTypes.FEATURES, "features:$featureId", nowMs,
            d.decisionId, trace.candidateId, featureId = featureId, modelVersion = modelVersion,
            payload = JSONObject().put("feature", feature.toJson()).put("schema", IhgNeuralSpec.SCHEMA)
                .put("candleCount", feature.candleCount).put("side", d.side.name).put("setup", d.setup)
                .put("createdMs", trace.createdMs).put("expiresAtMs", trace.expiresAtMs)
                .put("riskQty", trace.riskQty))
        val (out, engineName) = score(trace, feature, modelVersion, config.paperMode)
        event(config.id, config.symbol, IhgLedgerTypes.MODEL_OUTPUT, "output:$featureId:$modelVersion", nowMs,
            d.decisionId, trace.candidateId, featureId = featureId, modelVersion = modelVersion,
            payload = outputJson(out).put("engine", engineName).put("side", d.side.name)
                .put("setup", d.setup).put("createdMs", trace.createdMs)
                .put("expiresAtMs", trace.expiresAtMs).put("riskQty", trace.riskQty))
        val risk = IhgRiskGovernor.entry(riskInput(config, st, feature, validated))
        val currentMul = if (d.side == IhgLegSide.LONG) st.brainLegMulL else st.brainLegMulS
        val baseQty = d.riskQty / currentMul.coerceAtLeast(0.05)
        val legMul = if (!validated) IhgRiskGovernor.COLD_START_LEG_CAP else
            (((out.pNetPositive - 0.45) / 0.25).coerceIn(0.10, 1.0) *
                (1.0 - out.pAdverseSelection * 0.5).coerceIn(0.40, 1.0))
                .coerceAtMost(risk.maxLegMul)
        val qty = baseQty * legMul
        val modelApprove = validated && outputApprovesRisk(out)
        val coldExplore = !validated && config.paperMode
        val approved = risk.allowed && qty * d.limitPrice >= 5.0 && (modelApprove || coldExplore)
        val why = when {
            !risk.allowed -> risk.why
            qty * d.limitPrice < 5.0 -> "риск: нейросетевой размер ниже минимального номинала"
            coldExplore -> "COLD_START TCN · SIM исследование ×0.25 · p=${"%.3f".format(out.pNetPositive)} не считается преимуществом"
            !modelApprove -> "TCN veto: p=${"%.3f".format(out.pNetPositive)}, fill=${"%.3f".format(out.pFill)}, EV=${"%.4f".format(out.expectedNet)}, adverse=${"%.3f".format(out.pAdverseSelection)}"
            else -> "TCN ${modelVersion.take(18)} · p=${"%.3f".format(out.pNetPositive)}, EV=${"%.4f".format(out.expectedNet)} · $engineName"
        }
        val sizeRatio = if (d.riskQty.isFinite() && d.riskQty > 0.0)
            (qty / d.riskQty).coerceAtLeast(0.0) else 0.0
        // COLD_START использует прежний EV только как паспорт исследования: после
        // уменьшения объёма EV и издержки обязаны уменьшиться в той же пропорции.
        val expectedEv = if (validated) out.expectedNet else d.expectedValueNet * sizeRatio
        val estimatedCosts = d.estimatedCosts * sizeRatio
        // R363: TCN переписала объём/вероятность/EV/why — автор решения = "tcn"
        // (атрибуция исходов по авторитетам; policy-решения без переработки
        // сохраняют автора "policy").
        val newDecision = if (approved) d.copy(riskQty = qty, probabilityCalibrated = out.pNetPositive,
            probabilitySamples = dataset.version, expectedValueNet = expectedEv,
            estimatedCosts = estimatedCosts, status = Ihg2EntryStatus.APPROVED, why = why,
            exploration = !validated && config.paperMode, author = "tcn") else null
        if (newDecision != null) trace.riskQty = newDecision.riskQty
        event(config.id, config.symbol, IhgLedgerTypes.DECISION, "decision:$featureId", nowMs,
            d.decisionId, trace.candidateId, featureId = featureId, modelVersion = modelVersion,
            payload = JSONObject().put("verdict", if (approved) "APPROVED" else "REJECTED")
                .put("why", why).put("side", d.side.name).put("setup", d.setup)
                .put("createdMs", trace.createdMs).put("expiresAtMs", trace.expiresAtMs)
                .put("riskQty", newDecision?.riskQty ?: trace.riskQty)
                .put("expectedValueNet", expectedEv).put("estimatedCosts", estimatedCosts))
        val step = (1.0 + out.pAdverseSelection * 0.55 - out.pFill * 0.18).coerceIn(0.65, 1.55)
        val tp = (1.0 + out.mfeUsdt / st.netEquity().coerceAtLeast(1.0) * 8.0).coerceIn(1.0, 1.8)
        return Scored(d.side, out, newDecision, approved, why, legMul, step, tp)
    }

    private fun outputApprovesRisk(out: IhgModelOutput): Boolean =
        out.pNetPositive >= 0.52 && out.expectedNet > 0.0 &&
            out.pFill >= 0.45 && out.pAdverseSelection <= 0.75

    private fun manageOpenSides(config: IhgConfig, st: Ihg2State, modelVersion: String,
                                validated: Boolean, nowMs: Long): Pair<List<Ihg2Cmd>, List<Scored>> {
        val commands = mutableListOf<Ihg2Cmd>(); val scores = mutableListOf<Scored>()
        for (side in IhgLegSide.values()) {
            val qty = if (side == IhgLegSide.LONG) st.qtyL else st.qtyS
            if (qty <= 0.0) { exitStreaks.remove("${config.id}:$side"); continue }
            val leg = st.legs.filter { it.side == side && it.status == Ihg2LegStatus.FILLED }
                .maxByOrNull { it.filledMs } ?: continue
            val cycle = if (side == IhgLegSide.LONG) st.cycleIdL else st.cycleIdS
            val decisionId = leg.decisionId.ifBlank { "ADOPTED-${config.id}-$cycle" }
            val key = traceKey(config.id, decisionId)
            val trace = traces[key] ?: IhgDecisionTrace(key, config.id, config.symbol, decisionId,
                "cand:$key", side, leg.setup, leg.placedMs, nowMs, leg.riskQty)
            val tp = if (side == IhgLegSide.LONG) st.tpL else st.tpS
            val synthetic = Ihg2EntryDecision(decisionId, side, Ihg2Regime.valueOf(st.regime),
                leg.setup, leg.trigger, st.lastPrice, st.lastPrice, leg.limitPrice, st.lastPrice,
                leg.invalidation, tp, qty, nowMs + 5_000L, 0.5, 0, 0.0, 0.0)
            val rawFeature = IhgNeuralFeatures.snapshot(st, config.symbol, synthetic, nowMs)
            val featureId = scopedFeatureId("exit-fs:$key", modelVersion, rawFeature.values)
            val feature = rawFeature.copy(id = featureId)
            val (out, engineName) = score(trace, feature, modelVersion, config.paperMode)
            event(config.id, config.symbol, IhgLedgerTypes.MODEL_OUTPUT, "exit-output:$featureId:$modelVersion",
                nowMs, decisionId, trace.candidateId, cycleId = "${config.id}:$cycle",
                campaignId = if (st.campaignId > 0) "${config.id}:Campaign:${st.campaignId}" else "",
                featureId = featureId, modelVersion = modelVersion,
                payload = outputJson(out).put("engine", engineName).put("purpose", "EXIT"))
            val streakKey = "${config.id}:$side"
            val streak = if (validated && out.pNetPositive < 0.35 && out.pAdverseSelection > 0.75)
                (exitStreaks[streakKey] ?: 0) + 1 else 0
            exitStreaks[streakKey] = streak
            val exit = streak >= 3
            if (exit) commands += Ihg2Cmd.SetExitMode(side, true,
                "TCN три такта: pNet=${"%.3f".format(out.pNetPositive)}, adverse=${"%.3f".format(out.pAdverseSelection)}")
            event(config.id, config.symbol, IhgLedgerTypes.DECISION, "exit-decision:$featureId", nowMs,
                decisionId, trace.candidateId, cycleId = "${config.id}:$cycle",
                featureId = featureId, modelVersion = modelVersion,
                payload = JSONObject().put("verdict", if (exit) "EXIT_MODE" else "HOLD")
                    .put("why", "open-side score streak=$streak"))
            scores += Scored(side, out, null, false, "open", 1.0,
                (1.0 + out.pAdverseSelection * 0.55 - out.pFill * 0.18).coerceIn(0.65, 1.55),
                (1.0 + out.mfeUsdt / st.netEquity().coerceAtLeast(1.0) * 8.0).coerceIn(1.0, 1.8))
        }
        return commands to scores
    }

    /** Риск-увеличивающие команды проходят TCN-контур: ApplyDose допускается
     *  только при валидированной модели и одобрении выхода TCN. */
    private fun gateRiskIncreasingCommands(config: IhgConfig, st: Ihg2State,
                                           proposed: List<Ihg2Cmd>, scores: List<Scored>,
                                           validated: Boolean, modelVersion: String,
                                           nowMs: Long): List<Ihg2Cmd> {
        val adjusted = mutableListOf<Ihg2Cmd>()

        fun logAction(cmd: Ihg2Cmd, side: IhgLegSide, action: String, allowed: Boolean,
                      why: String, extra: JSONObject = JSONObject()) {
            event(config.id, config.symbol, IhgLedgerTypes.DECISION,
                "action-decision:${config.id}:$nowMs:${side.name}:$action", nowMs,
                modelVersion = modelVersion,
                payload = extra.put("verdict", if (allowed) "APPROVED" else "REJECTED")
                    .put("command", action).put("side", side.name).put("why", why))
        }

        proposed.forEach { cmd ->
            when (cmd) {
                is Ihg2Cmd.ApplyDose -> {
                    val score = scores.lastOrNull { it.side == cmd.side }
                    val allowed = validated && score != null && outputApprovesRisk(score.output)
                    val why = when {
                        !validated -> "TCN COLD_START: APPLY_DOSE запрещён до валидации модели"
                        score == null -> "TCN: APPLY_DOSE отклонён, нет свежего состояния открытой стороны"
                        !allowed -> "TCN veto APPLY_DOSE: p=${"%.3f".format(score.output.pNetPositive)}, " +
                            "EV=${"%.4f".format(score.output.expectedNet)}, " +
                            "adverse=${"%.3f".format(score.output.pAdverseSelection)}"
                        else -> "TCN допуск APPLY_DOSE: p=${"%.3f".format(score.output.pNetPositive)}, " +
                            "EV=${"%.4f".format(score.output.expectedNet)}"
                    }
                    logAction(cmd, cmd.side, "APPLY_DOSE", allowed, why)
                    if (allowed) adjusted += cmd
                }
                else -> Unit
            }
        }
        return adjusted
    }

    private fun failClosed(config: IhgConfig, proposed: List<Ihg2Cmd>, modelVersion: String,
                           nowMs: Long, error: Throwable): List<Ihg2Cmd> {
        // Новые входы закрываются, а уже предложенные ядром safety/exit
        // команды сохраняются. Ошибка не должна ронять рабочий цикл бота.
        val mode = if (config.paperMode) "SIM" else "LIVE"
        val key = "$modelVersion:$mode:${error.javaClass.simpleName}"
        lastError = "TCN $mode $modelVersion: ${error.message}"
        if (inferenceErrors.add(key)) {
            event(config.id, config.symbol, IhgLedgerTypes.NN_INFERENCE_FAILED,
                "nn-failure:$key", nowMs, modelVersion = modelVersion,
                payload = JSONObject().put("mode", mode)
                    .put("error", "${error.javaClass.simpleName}: ${error.message}"))
        }
        return proposed.mapNotNull { cmd ->
            when (cmd) {
                is Ihg2Cmd.SetLadder -> cmd.copy(decisions = emptyList(),
                    why = "TCN $mode fail-closed: новые входы заблокированы")
                is Ihg2Cmd.SetCampaignPlan -> cmd.copy(plan = null,
                    phase = Ihg2CampaignPhase.PROTECT,
                    nextAction = "жду восстановления исправного inference",
                    why = "TCN $mode fail-closed: кампания и новые входы заблокированы")
                // Без живого inference нельзя разрешать новое увеличение риска.
                is Ihg2Cmd.ApplyDose -> null
                else -> cmd
            }
        }
    }

    private fun directionFailure(config: IhgConfig, nowMs: Long, modelVersion: String,
                                 error: Throwable): IhgDirectionGuidance {
        val mode = if (config.paperMode) "SIM" else "LIVE"
        lastError = "TCN $mode direction $modelVersion: ${error.message}"
        val key = "$modelVersion:$mode:DIRECTION:${error.javaClass.simpleName}"
        if (inferenceErrors.add(key)) event(config.id, config.symbol, IhgLedgerTypes.NN_INFERENCE_FAILED,
            "nn-failure:$key", nowMs, modelVersion = modelVersion,
            payload = JSONObject().put("mode", mode).put("purpose", "DIRECTION")
                .put("error", "${error.javaClass.simpleName}: ${error.message}"))
        return IhgDirectionGuidance("DIRECTION-FAIL-$nowMs", nowMs, nowMs + 5_000L,
            null, null, null, failClosed = true,
            reason = "TCN $mode direction fail-closed: ${error.message}")
    }

    private fun settleDirectionOutcomes(config: IhgConfig, st: Ihg2State, nowMs: Long) {
        val ready = directionTracks.values.filter {
            it.botId == config.id && nowMs >= it.horizonMs && st.lastPrice > 0.0 &&
                st.lastPriceMs >= it.horizonMs && st.lastPriceMs <= nowMs
        }.sortedBy { it.createdMs }
        var appended = false
        ready.forEach { track ->
            if (config.paperMode) {
                val observedMs = st.lastPriceMs
                val hours = (observedMs - track.createdMs).coerceAtLeast(1L) / 3_600_000.0
                track.features.forEach { (side, feature) ->
                    if (side in track.labeled) return@forEach
                    val dir = if (side == IhgLegSide.LONG) 1.0 else -1.0
                    val gross = dir * (st.lastPrice - track.entryPrice) * track.qty
                    val costs = track.qty * (track.entryPrice + st.lastPrice) *
                        (IhgDoctrine.TAKER_FEE + Ihg2EntryCore.SLIPPAGE_FRAC)
                    val funding = (maxOf(0.0, dir * track.fundingRate8h) * track.entryPrice *
                        track.qty * hours / 8.0)
                    val net = gross - costs - funding
                    val sample = IhgLearningSample(
                        sampleId = "DIRECTION:${track.key}:${side.name}",
                        campaignKey = "DIRECTION:${track.key}",
                        decisionId = "${track.key}:${side.name}", symbol = track.symbol,
                        side = side, setup = IHG_DIRECTION_SHADOW, feature = feature,
                        featureMs = track.createdMs, closeMs = observedMs, weight = 0.20,
                        // Shadow не является выставленным ордером и не обучает fill-голову.
                        fillLabel = null, netLabel = net, netPerHourLabel = net / hours,
                        holdLabel = (ln(1.0 + hours) /
                            ln(1.0 + IhgNeuralSpec.MAX_HOLD_HOURS)).coerceIn(0.0, 1.0),
                    )
                    appended = dataset.appendOnce(sample) || appended
                    event(track.botId, track.symbol, IhgLedgerTypes.LEARNING_SAMPLE_ADDED,
                        "sample:${sample.sampleId}", nowMs, sample.decisionId, track.key,
                        featureId = feature.id, modelVersion = track.modelVersion,
                        payload = JSONObject().put("sampleId", sample.sampleId)
                            .put("kind", IHG_DIRECTION_SHADOW).put("trackKey", track.key)
                            .put("side", side.name).put("entryPrice", track.entryPrice)
                            .put("exitPrice", st.lastPrice).put("net", net)
                            .put("costs", costs + funding).put("horizonMs", track.horizonMs))
                    track.labeled += side
                }
            }
            // LIVE не обучается; SIM удаляет только полностью закрытую пару меток.
            if (!config.paperMode || track.labeled.size == IhgLegSide.entries.size)
                directionTracks.remove(track.key, track)
        }
        // При устаревшем потоке не придумываем исход: трек просто завершается без метки.
        directionTracks.values.filter {
            it.botId == config.id && nowMs > it.horizonMs + 15 * 60_000L
        }.forEach { directionTracks.remove(it.key, it) }
        if (appended) maybeTrain()
    }

    /** До Entry Core одна и та же TCN оценивает два рыночных shadow-сценария.
     * Shadow-исход появляется только после горизонта и содержит taker/slippage/
     * funding издержки. Убыток LONG никогда не превращается в метку прибыли SHORT. */
    fun directionFirst(config: IhgConfig, st: Ihg2State, nowMs: Long): IhgDirectionGuidance {
        ledger(config.id, config.symbol)
        settleDirectionOutcomes(config, st, nowMs)
        directionCache[config.id]?.takeIf {
            nowMs >= it.createdMs && nowMs < it.validUntilMs
        }?.let { return it }
        val modelVersion = if (config.paperMode) registry.activeSimVersion() else config.neuralLiveModelVersion
        if (!config.paperMode && config.neuralLiveEnabled && modelVersion.isNotBlank()) {
            livePins[config.id] = modelVersion
        }
        if (modelVersion.isBlank()) return directionFailure(config, nowMs, modelVersion,
            IllegalStateException("Neural model version is blank"))
        val model = try { registry.load(modelVersion) } catch (t: Throwable) {
            return directionFailure(config, nowMs, modelVersion, t)
        }
        val validated = model.meta.validated && model.meta.trained
        if (!config.paperMode && !validated) return directionFailure(config, nowMs, modelVersion,
            IllegalStateException("LIVE direction requires a validated manually pinned model"))
        if (st.lastPrice <= 0.0 || st.netEquity() <= 0.0) return directionFailure(config, nowMs,
            modelVersion, IllegalStateException("Direction market state is not reliable"))
        return try {
            val key = "direction:${config.id}:$nowMs"
            val horizonMs = nowMs + 15 * 60_000L
            val validUntilMs = nowMs + 5 * 60_000L
            val qty = st.netEquity().coerceAtLeast(1.0) * 0.001 / st.lastPrice
            val track = IhgDirectionTrack(key, config.id, config.symbol, nowMs, horizonMs,
                st.lastPrice, qty, st.fundingRate8h, modelVersion)
            val scores = mutableMapOf<IhgLegSide, IhgDirectionScore>()
            val outputs = mutableMapOf<IhgLegSide, IhgModelOutput>()
            for (side in IhgLegSide.entries) {
                val dir = if (side == IhgLegSide.LONG) 1.0 else -1.0
                val atr = (st.lastPrice * st.atrPct / 100.0).takeIf { it > 0.0 }
                    ?: (st.lastPrice * 0.003)
                val decision = Ihg2EntryDecision("${key}:${side.name}", side,
                    Ihg2Regime.valueOf(st.regime), IHG_DIRECTION_SHADOW, "FIXED_HORIZON",
                    minOf(st.lastPrice, st.lastPrice - dir * atr),
                    maxOf(st.lastPrice, st.lastPrice - dir * atr),
                    st.lastPrice, st.lastPrice, st.lastPrice - dir * atr,
                    st.lastPrice + dir * 2.0 * atr, qty, horizonMs,
                    0.5, 0, 0.0, 0.0, status = Ihg2EntryStatus.WAIT)
                val featureId = "direction-fs:$key:${side.name}"
                val feature = IhgNeuralFeatures.snapshot(st, config.symbol, decision, nowMs)
                    .copy(id = featureId)
                track.features[side] = feature
                val trace = IhgDecisionTrace(traceKey(config.id, decision.decisionId), config.id,
                    config.symbol, decision.decisionId, key, side, IHG_DIRECTION_SHADOW,
                    nowMs, horizonMs, qty)
                val common = JSONObject().put("purpose", "DIRECTION").put("trackKey", key)
                    .put("side", side.name).put("setup", IHG_DIRECTION_SHADOW)
                    .put("createdMs", nowMs).put("horizonMs", horizonMs)
                    .put("entryPrice", track.entryPrice).put("riskQty", qty)
                    .put("fundingRate8h", track.fundingRate8h)
                event(config.id, config.symbol, IhgLedgerTypes.FEATURES, "features:$featureId", nowMs,
                    decision.decisionId, key, featureId = featureId, modelVersion = modelVersion,
                    payload = common.put("feature", feature.toJson()).put("schema", IhgNeuralSpec.SCHEMA)
                        .put("candleCount", feature.candleCount))
                val (out, engineName) = score(trace, feature, modelVersion, config.paperMode)
                outputs[side] = out
                scores[side] = IhgDirectionScore(side, out.pNetPositive, out.expectedNet,
                    out.pFill, out.pAdverseSelection, engineName)
                event(config.id, config.symbol, IhgLedgerTypes.MODEL_OUTPUT,
                    "direction-output:$featureId:$modelVersion", nowMs, decision.decisionId, key,
                    featureId = featureId, modelVersion = modelVersion,
                    payload = outputJson(out).put("engine", engineName).put("purpose", "DIRECTION")
                        .put("trackKey", key).put("side", side.name))
            }
            directionTracks[key] = track
            val eligible = scores.values.filter { score ->
                !validated || score.expectedNet > 0.0 && score.pNetPositive >= 0.52 &&
                    score.adverseSelection <= 0.75
            }
            val primary = eligible.maxWithOrNull(compareBy<IhgDirectionScore> { it.expectedNet }
                .thenBy { it.pNetPositive })?.side
            val longScore = scores[IhgLegSide.LONG]!!
            val shortScore = scores[IhgLegSide.SHORT]!!
            val reason = "LONG p=${"%.3f".format(longScore.pNetPositive)} " +
                "EV=${"%.4f".format(longScore.expectedNet)}; SHORT p=${"%.3f".format(shortScore.pNetPositive)} " +
                "EV=${"%.4f".format(shortScore.expectedNet)}; " +
                (if (primary != null) "primary=$primary" else "обе стороны WAIT") +
                (if (!validated) " · COLD_START исследование, не доказанное преимущество" else "")
            for (side in IhgLegSide.entries) {
                val out = outputs[side]!!
                event(config.id, config.symbol, IhgLedgerTypes.DECISION,
                    "direction-decision:$key:${side.name}", nowMs, "${key}:${side.name}", key,
                    modelVersion = modelVersion,
                    payload = JSONObject().put("purpose", "DIRECTION").put("trackKey", key)
                        .put("side", side.name).put("verdict", when {
                            primary == side -> "PRIMARY"
                            primary != null -> "SECONDARY"
                            else -> "WAIT"
                        }).put("why", reason).put("expectedNet", out.expectedNet)
                        .put("pNet", out.pNetPositive))
            }
            IhgDirectionGuidance(key, nowMs, validUntilMs, primary, longScore, shortScore,
                reason = reason).also { directionCache[config.id] = it }
        } catch (t: Throwable) {
            directionFailure(config, nowMs, modelVersion, t)
        }
    }

    private fun logEntryWaits(config: IhgConfig, proposed: List<Ihg2Cmd>, nowMs: Long) {
        proposed.filterIsInstance<Ihg2Cmd.SetLadder>().filter { it.decisions.isEmpty() }.forEach { cmd ->
            event(config.id, config.symbol, IhgLedgerTypes.DECISION,
                "entry-wait:${config.id}:${cmd.side.name}:${cmd.why.hashCode()}", nowMs,
                modelVersion = if (config.paperMode) registry.activeSimVersion()
                    else config.neuralLiveModelVersion,
                payload = JSONObject().put("verdict", "WAIT").put("stage", "ENTRY_CORE")
                    .put("side", cmd.side.name).put("why", cmd.why))
        }
    }

    fun orchestrate(config: IhgConfig, st: Ihg2State, proposed: List<Ihg2Cmd>, nowMs: Long): List<Ihg2Cmd> {
        logEntryWaits(config, proposed, nowMs)
        if (config.paperMode) expireCandidates(config, nowMs)
        if (!config.paperMode && !config.neuralLiveEnabled) return proposed
        val modelVersion = if (config.paperMode) registry.activeSimVersion() else config.neuralLiveModelVersion
        if (!config.paperMode && config.neuralLiveEnabled && modelVersion.isNotBlank()) {
            livePins[config.id] = modelVersion
        }
        if (modelVersion.isBlank()) return failClosed(config, proposed, modelVersion, nowMs,
            IllegalStateException("Neural model version is blank"))
        val model = try {
            registry.load(modelVersion)
        } catch (t: Throwable) {
            return failClosed(config, proposed, modelVersion, nowMs, t)
        }
        val validated = model.meta.validated && model.meta.trained
        val executionValidated = validated && model.meta.executionValidated
        if (!config.paperMode && !executionValidated) return proposed.mapNotNull { cmd ->
            when (cmd) {
                is Ihg2Cmd.SetLadder -> cmd.copy(decisions = emptyList(), why = "LIVE TCN fail-closed")
                is Ihg2Cmd.SetCampaignPlan -> cmd.copy(plan = null,
                    phase = Ihg2CampaignPhase.PROTECT,
                    nextAction = "LIVE жду ручного допуска validated ONNX",
                    why = "LIVE TCN fail-closed")
                is Ihg2Cmd.ApplyDose -> null
                else -> cmd
            }
        }
        try {
            val scores = mutableListOf<Scored>()
            val out = mutableListOf<Ihg2Cmd>()
            proposed.forEach { cmd ->
                when (cmd) {
                    is Ihg2Cmd.SetCampaignPlan -> {
                        val source = cmd.plan
                        if (source == null) {
                            out += cmd
                        } else {
                            // FILLED — неизменяемый lineage открытой корзины, а не новый
                            // входной кандидат. Повторный TCN-scoring исполненного уровня
                            // после TTL/смены рынка не должен отзывать весь requote остатка.
                            val filledIds = st.legs.filter {
                                it.status == Ihg2LegStatus.FILLED && it.decisionId.isNotBlank()
                            }.map { it.decisionId }.toSet()
                            val filledLineage = source.decisions.filter {
                                it.decisionId in filledIds
                            }
                            val pending = source.decisions.filterNot {
                                it.decisionId in filledIds
                            }
                            val scored = pending.map {
                                scoreCandidate(config, st, it, modelVersion, executionValidated, nowMs)
                            }
                            scores += scored
                            val approved = filledLineage + scored.mapNotNull { it.decision }
                            val sanitized = Ihg2CampaignPlanner.withApprovedSideBaskets(
                                source, approved, config.leverage)
                            val rejectedWhy = scored.filter { !it.approved }
                                .joinToString(" · ") { "${it.side.name}: ${it.why}" }
                            out += cmd.copy(plan = sanitized,
                                phase = if (sanitized == null) Ihg2CampaignPhase.REQUOTE else cmd.phase,
                                nextAction = if (sanitized == null)
                                    "TCN отозвала неполные корзины; мозг пересчитает обе стороны на новых данных"
                                else cmd.nextAction,
                                why = if (rejectedWhy.isBlank()) cmd.why else "${cmd.why} · $rejectedWhy")
                        }
                    }
                    is Ihg2Cmd.SetLadder -> {
                        val scored = cmd.decisions.map {
                            scoreCandidate(config, st, it, modelVersion, executionValidated, nowMs)
                        }
                        scores += scored
                        val approved = scored.mapNotNull { it.decision }
                        out += cmd.copy(decisions = approved,
                            why = scored.lastOrNull()?.why ?: "TCN: кандидатов нет")
                    }
                    // Эти три параметра теперь задаёт нейросеть, а не старый EWMA-регулятор.
                    is Ihg2Cmd.SetStepMul, is Ihg2Cmd.SetTpMul, is Ihg2Cmd.SetLegMul -> Unit
                    // Рискующие добавления проходят общий TCN контур ниже.
                    is Ihg2Cmd.ApplyDose -> Unit
                    else -> out += cmd
                }
            }
            val (exitCommands, exitScores) = manageOpenSides(config, st, modelVersion, validated, nowMs)
            out += exitCommands
            scores += exitScores
            scores.groupBy { it.side }.forEach { (side, list) ->
                val latest = list.last()
                // Engine сохраняет прежний контракт state-множителя (по умолчанию ≥0.5).
                // Более строгий COLD_START cap фактически уже применён к riskQty кандидата.
                val stateMul = latest.legMul.coerceIn(IhgDoctrine.BRAIN_LEG_MUL_MIN,
                    IhgDoctrine.BRAIN_LEG_MUL_MAX)
                out += Ihg2Cmd.SetLegMul(side, stateMul,
                    "TCN state-множитель ${side.name}; фактический объём задан riskQty")
            }
            if (scores.isNotEmpty()) {
                out += Ihg2Cmd.SetStepMul(scores.maxOf { it.stepMul }, "TCN шаг по fill/adverse")
                out += Ihg2Cmd.SetTpMul(scores.maxOf { it.tpMul }, "TCN цель по MFE")
            }
            out += gateRiskIncreasingCommands(config, st, proposed, scores, executionValidated, modelVersion, nowMs)
            val risk = riskInput(config, st,
                IhgNeuralFeatures.snapshot(st, config.symbol,
                    st.legs.firstOrNull()?.let { leg ->
                        Ihg2EntryDecision(leg.decisionId.ifBlank { "RISK" }, leg.side,
                            Ihg2Regime.valueOf(st.regime), leg.setup, leg.trigger, 0.0, 0.0,
                            leg.limitPrice, st.lastPrice, leg.invalidation, leg.target, leg.qty,
                            nowMs + 1_000, 0.5, 0, 0.0, 0.0)
                    } ?: Ihg2EntryDecision("RISK", IhgLegSide.LONG, Ihg2Regime.valueOf(st.regime),
                        "RISK", "RISK", 0.0, 0.0, st.lastPrice, st.lastPrice, 0.0, st.lastPrice,
                        1.0, nowMs + 1_000, 0.5, 0, 0.0, 0.0), nowMs), executionValidated)
            return IhgRiskGovernor.enforce(out, risk)
        } catch (t: Throwable) {
            return failClosed(config, proposed, modelVersion, nowMs, t)
        }
    }


    private fun expireCandidates(config: IhgConfig, nowMs: Long) {
        var appendedAny = false
        traces.values.filter { it.botId == config.id && !it.expired && !it.fillComplete &&
            it.lastFillQty <= 0.0 && nowMs > it.expiresAtMs }.forEach { t ->
            t.expired = true
            val f = t.feature
            if (t.orderId.isNotBlank() && f != null) {
                val sample = IhgLearningSample(
                    sampleId = "FILL:${t.key}", campaignKey = "NOFILL:${t.key}",
                    decisionId = t.decisionId, symbol = t.symbol, side = t.side, setup = t.setup,
                    feature = f, featureMs = f.createdMs, closeMs = nowMs, weight = 1.0,
                    fillLabel = 0.0,
                )
                val appended = dataset.appendOnce(sample)
                if (appended) appendedAny = true
                // Событие идемпотентно и восстанавливает lineage даже если dataset
                // уже был записан, а процесс умер до журнального подтверждения.
                event(t.botId, t.symbol, IhgLedgerTypes.LEARNING_SAMPLE_ADDED,
                    "sample:${sample.sampleId}", nowMs, t.decisionId, t.candidateId,
                    featureId = f.id, modelVersion = t.modelVersion,
                    payload = JSONObject().put("sampleId", sample.sampleId).put("kind", "FILL_ONLY"))
            }
            // Невыставленный кандидат не получает fill=0. Завершённый trace уходит
            // из heap; при позднем fill feature восстанавливается из дискового dataset.
            traces.remove(t.key, t)
        }
        if (appendedAny) maybeTrain()
    }

    private fun closeCampaign(track: IhgCampaignTrack, st: Ihg2State, symbol: String,
                              learn: Boolean, nowMs: Long) {
        if (track.closed) return
        val net = st.lastCampaignNet
        // Restart может впервые увидеть кампанию уже на закрытом снимке. В этом
        // случае sentinels peak/trough заменяются фактическим итогом, а не Infinity.
        val peak = max(net, if (track.peakNet.isFinite()) track.peakNet else net)
        val trough = min(net, if (track.troughNet.isFinite()) track.troughNet else net)
        track.peakNet = peak; track.troughNet = trough
        val equity = st.netEquity().coerceAtLeast(1.0)
        val hours = ((nowMs - track.startMs).coerceAtLeast(1L) / 3_600_000.0)
        val members = track.decisionIds.mapNotNull { traces[it] }.filter { it.feature != null }
        val riskBased = members.sumOf { it.riskQty.coerceAtLeast(0.0) } > 0.0
        val totalRisk = members.sumOf { it.riskQty.coerceAtLeast(0.0) }
            .takeIf { riskBased } ?: members.size.toDouble().coerceAtLeast(1.0)
        if (learn) members.forEach { t ->
            val f = t.feature ?: return@forEach
            val weight = if (riskBased) (t.riskQty.coerceAtLeast(0.0) / totalRisk)
                .coerceIn(0.02, 1.0) else 1.0 / members.size
            val allocatedNet = net * weight
            val moneyScale = (f.equity * 0.05).coerceAtLeast(1.0)
            val sample = IhgLearningSample(
                sampleId = "CAMPAIGN:${track.key}:${t.decisionId}", campaignKey = track.key,
                decisionId = t.decisionId, symbol = t.symbol, side = t.side, setup = t.setup,
                feature = f, featureMs = f.createdMs, closeMs = nowMs, weight = weight,
                fillLabel = 1.0, netLabel = allocatedNet,
                netPerHourLabel = allocatedNet / hours,
                maeLabel = (abs(min(0.0, trough)) * weight / moneyScale).coerceIn(0.0, 1.0),
                mfeLabel = (max(0.0, peak) * weight / moneyScale).coerceIn(0.0, 1.0),
                adverseLabel = if (trough < -0.01 && net <= 0.0) 1.0 else 0.0,
                holdLabel = (ln(1.0 + hours) / ln(1.0 + IhgNeuralSpec.MAX_HOLD_HOURS)).coerceIn(0.0, 1.0),
            )
            dataset.appendOnce(sample)
            event(t.botId, t.symbol, IhgLedgerTypes.LEARNING_SAMPLE_ADDED, "sample:${sample.sampleId}",
                nowMs, t.decisionId, t.candidateId, cycleId = t.cycleId, campaignId = track.key,
                featureId = f.id, modelVersion = t.modelVersion,
                payload = JSONObject().put("sampleId", sample.sampleId).put("kind", "CAMPAIGN")
                    .put("net", allocatedNet).put("campaignNet", net).put("weight", weight))
        }
        event(track.botId, symbol, IhgLedgerTypes.CAMPAIGN_CLOSED, "campaign-closed:${track.key}", nowMs,
            campaignId = track.key, payload = JSONObject().put("net", net).put("peak", peak)
                .put("trough", trough).put("decisions", track.decisionIds.size)
                .put("samples", members.size))
        track.closed = true
        track.decisionIds.forEach { traces.remove(it) }
        campaigns.remove(track.key, track)
        if (learn) maybeTrain()
    }

    /** Наблюдение фактического состояния ядра; никаких новых ордеров здесь не создаётся. */
    fun observeState(config: IhgConfig, st: Ihg2State, nowMs: Long) {
        // Replay обязан завершиться до вычисления campaignKey для нового EXIT.
        // Иначе restart на уже закрытом снимке теряет campaign lineage выхода.
        ledger(config.id, config.symbol)
        val activeCampaign = if (st.campaignId > 0L) "${config.id}:Campaign:${st.campaignId}" else ""
        val track = campaign(activeCampaign, config.id, st.campaignStartMs.takeIf { it > 0 } ?: nowMs)
        if (track != null) {
            val net = st.campaignNet()
            track.peakNet = max(track.peakNet, net); track.troughNet = min(track.troughNet, net)
        }
        st.legs.forEach { leg ->
            if (leg.decisionId.isBlank()) return@forEach
            val key = traceKey(config.id, leg.decisionId)
            val t = traces[key] ?: IhgDecisionTrace(key, config.id, config.symbol, leg.decisionId,
                "cand:$key", leg.side, leg.setup, leg.placedMs, leg.expiresAtMs, leg.riskQty).also { traces[key] = it }
            if (leg.status == Ihg2LegStatus.FILLED && t.feature == null) {
                val nofill = dataset.get("FILL:$key")
                if (nofill != null) {
                    t.feature = nofill.feature
                    if (nofill.fillLabel == 0.0) dataset.markFilled(nofill.sampleId)
                }
            }
            if (t.feature == null && !t.featureLookupDone) {
                t.featureLookupDone = true
                val historical = ledger(config.id, config.symbol).latestFeatureForDecision(leg.decisionId)
                if (historical != null) {
                    t.feature = runCatching {
                        IhgFeatureSnapshot.fromJson(historical.payload.getJSONObject("feature"))
                    }.getOrNull()
                    if (t.modelVersion.isBlank()) t.modelVersion = historical.modelVersion
                }
            }
            if (leg.status == Ihg2LegStatus.FILLED && t.expired) {
                dataset.markFilled("FILL:$key"); t.expired = false
            }
            val oid = leg.orderId.ifBlank { leg.linkId.ifBlank { "SIM-${config.id}-${leg.id}" } }
            val cycle = "${config.id}:${leg.side}:${leg.cycleId}"
            t.orderId = oid; t.cycleId = cycle
            if (activeCampaign.isNotBlank()) {
                t.campaignKey = activeCampaign; track?.decisionIds?.add(key)
            }
            event(config.id, config.symbol, IhgLedgerTypes.ORDER, "order:${config.id}:${leg.id}", leg.placedMs,
                leg.decisionId, t.candidateId, oid, cycle, activeCampaign,
                featureId = t.feature?.id.orEmpty(), modelVersion = t.modelVersion,
                payload = JSONObject().put("side", leg.side.name).put("setup", leg.setup)
                    .put("createdMs", t.createdMs).put("expiresAtMs", t.expiresAtMs).put("riskQty", t.riskQty)
                    .put("qty", leg.qty).put("limit", leg.limitPrice).put("linkId", leg.linkId))
            if (leg.status == Ihg2LegStatus.PLACED && leg.execId.isNotBlank() && leg.qty < leg.riskQty * 0.999) {
                t.lastFillQty = max(t.lastFillQty, leg.qty)
                event(config.id, config.symbol, IhgLedgerTypes.PARTIAL_FILL,
                    "partial:${config.id}:${leg.id}:${leg.execId}:${leg.qty}", nowMs,
                    leg.decisionId, t.candidateId, oid, cycle, activeCampaign,
                featureId = t.feature?.id.orEmpty(), modelVersion = t.modelVersion,
                    payload = JSONObject().put("side", leg.side.name).put("setup", leg.setup)
                        .put("createdMs", t.createdMs).put("expiresAtMs", t.expiresAtMs).put("riskQty", t.riskQty)
                        .put("totalQty", leg.qty).put("execId", leg.execId))
            }
            if (leg.status == Ihg2LegStatus.FILLED) {
                t.fillComplete = true; t.lastFillQty = leg.qty
                event(config.id, config.symbol, IhgLedgerTypes.FILLED, "filled:${config.id}:${leg.id}", leg.filledMs,
                    leg.decisionId, t.candidateId, oid, cycle, activeCampaign,
                featureId = t.feature?.id.orEmpty(), modelVersion = t.modelVersion,
                    payload = JSONObject().put("side", leg.side.name).put("setup", leg.setup)
                        .put("createdMs", t.createdMs).put("expiresAtMs", t.expiresAtMs).put("riskQty", t.riskQty)
                        .put("totalQty", leg.qty).put("fillPrice", leg.fillPrice).put("entryFees", leg.feesEntry))
            }
        }
        st.cycles.forEach { c ->
            val cycle = c.recordId.ifBlank { "${config.id}:${c.side}:${c.cycleId}:${c.closeMs}" }
            val exitEventId = "exit:$cycle"
            if (ledger(config.id, config.symbol).contains(exitEventId)) return@forEach
            val campaignKey = activeCampaign.ifBlank {
                campaigns.values.filter { it.botId == config.id && !it.closed }.maxByOrNull { it.startMs }?.key ?: ""
            }
            event(config.id, config.symbol, IhgLedgerTypes.EXIT, exitEventId, c.closeMs,
                cycleId = cycle, campaignId = campaignKey,
                payload = JSONObject().put("side", c.side.name).put("net", c.net).put("gross", c.gross)
                    .put("fees", c.fees).put("funding", c.funding).put("exitReason", c.exitReason)
                    .put("strategy", c.strategy).put("maxFloatMinus", c.maxFloatMinus))
        }
        if (st.campaignId <= 0L) {
            campaigns.values.filter { it.botId == config.id && !it.closed }
                .sortedBy { it.startMs }.forEach { closeCampaign(it, st, config.symbol, config.paperMode, nowMs) }
        }
        if (config.paperMode) expireCandidates(config, nowMs)
    }

    private fun centerEvent(type: String, id: String, nowMs: Long, modelVersion: String = "",
                            payload: JSONObject = JSONObject()) {
        event("_global", "ALL", type, id, nowMs, modelVersion = modelVersion, payload = payload)
    }

    private fun golden(model: IhgTcnModel, rows: List<IhgLearningSample>): Double {
        val onnx = IhgOnnxInference(registry.onnxBytes(model.meta.version))
        return try {
            rows.take(8).maxOfOrNull { s ->
                val expected = IhgTcnForward.raw(s.feature.tensor(), model.weights)
                val actual = onnx.raw(s.feature.tensor())
                expected.indices.maxOf { i -> abs(expected[i] - actual[i]).toDouble() }
            } ?: 0.0
        } finally { onnx.close() }
    }

    /** Общий trainer всех монет. Работает только по SIM dataset; LIVE его не вызывает. */
    fun maybeTrain() {
        if (training.get()) return
        val version = dataset.version
        if (version <= lastTrainedDataset) return
        val rows = dataset.trainingSnapshot()
        val campaignRows = rows.filter { it.isRealCampaignSample() }
        val campaignCount = campaignRows.map { it.campaignKey }.distinct().size
        val campaignSymbols = campaignRows.map { it.symbol }.distinct().size
        val thresholds = IhgTrainingConfig()
        if (rows.size < thresholds.minSamples || campaignCount < thresholds.minCampaigns ||
            campaignSymbols < thresholds.minSymbols) return
        if (!training.compareAndSet(false, true)) return
        scope.launch {
            val started = System.currentTimeMillis()
            val parent = registry.activeSimVersion()
            val modelVersion = "tcn-$version-$started"
            centerEvent(IhgLedgerTypes.TRAINING_STARTED, "training-start:$modelVersion", started,
                modelVersion, JSONObject().put("datasetVersion", version).put("samples", rows.size)
                    .put("campaigns", campaignCount).put("symbols", campaignSymbols))
            try {
                val result = IhgTcnTrainer.train(rows)
                var meta = IhgModelMeta(modelVersion, status = "CANDIDATE", trained = true,
                    validated = false, createdMs = started, trainStartMs = result.trainStartMs,
                    trainEndMs = result.trainEndMs, datasetVersion = version, sampleCount = rows.size,
                    parentVersion = parent, metrics = result.metrics)
                registry.save(IhgTcnModel(result.weights, meta))
                val parity = golden(IhgTcnModel(result.weights, meta), result.validationData)
                val champion = runCatching { registry.load(parent) }.getOrNull()
                    ?.takeIf { it.meta.validated && it.meta.trained }
                val championMetrics = champion?.let { IhgTcnTrainer.evaluate(it.weights, result.validationData) }
                val executionChampionMetrics = champion
                    ?.takeIf { it.meta.executionValidated }?.let { championMetrics }
                val beatsBaseline = result.metrics.logLoss <= result.baselineMetrics.logLoss * 0.995 &&
                    result.metrics.brier <= result.baselineMetrics.brier * 1.02 &&
                    result.metrics.netMae <= result.baselineMetrics.netMae * 1.05
                val beatsChampion = championMetrics == null ||
                    (result.metrics.logLoss <= championMetrics.logLoss * 0.995 &&
                        result.metrics.netMae <= championMetrics.netMae * 1.05)
                val passed = parity <= 0.0002 && beatsBaseline && beatsChampion
                val executionBeatsBaseline = result.metrics.executionFinite(thresholds.minSymbols) &&
                    result.metrics.fillLogLoss <= result.baselineMetrics.fillLogLoss * 0.995 &&
                    result.metrics.fillBrier <= result.baselineMetrics.fillBrier * 1.02
                val executionBeatsChampion = executionChampionMetrics == null ||
                    (result.metrics.fillLogLoss <= executionChampionMetrics.fillLogLoss * 0.995 &&
                        result.metrics.fillBrier <= executionChampionMetrics.fillBrier * 1.02)
                val executionPassed = passed && parity <= 0.0002 &&
                    executionBeatsBaseline && executionBeatsChampion
                val status = when {
                    !passed -> "VALIDATION_FAILED"
                    executionPassed -> "VALIDATED"
                    else -> "DIRECTION_VALIDATED"
                }
                meta = meta.copy(status = status, validated = passed,
                    executionValidated = executionPassed)
                registry.save(IhgTcnModel(result.weights, meta))
                val details = JSONObject().put("datasetVersion", version).put("samples", rows.size)
                    .put("metrics", result.metrics.toJson()).put("baseline", result.baselineMetrics.toJson())
                    .put("parityMaxAbs", parity).put("beatsBaseline", beatsBaseline)
                    .put("beatsChampion", beatsChampion)
                    .put("executionValidated", executionPassed)
                    .put("executionBeatsBaseline", executionBeatsBaseline)
                    .put("executionBeatsChampion", executionBeatsChampion)
                    .put("champion", championMetrics?.toJson() ?: JSONObject.NULL)
                centerEvent(if (passed) IhgLedgerTypes.VALIDATION_PASSED else IhgLedgerTypes.VALIDATION_FAILED,
                    "validation:$modelVersion", System.currentTimeMillis(), modelVersion, details)
                lastValidation = "${modelVersion}: direction=${if (passed) "допущена" else "отклонена"}, " +
                    "execution=${if (executionPassed) "допущена" else "обучение"}; " +
                    "logLoss=${"%.5f".format(result.metrics.logLoss)}, " +
                    "fill=${result.metrics.fillSamples}, parity=${"%.7f".format(parity)}"
                if (passed) {
                    registry.promoteSim(modelVersion, parent)
                    centerEvent(IhgLedgerTypes.MODEL_PROMOTED, "promoted:$modelVersion",
                        System.currentTimeMillis(), modelVersion, JSONObject().put("from", parent).put("scope", "SIM_ONLY"))
                }
                val learned = dataset.markLearned(rows.map { it.sampleId }, modelVersion)
                learned.forEach { s ->
                    event(s.feature.botId, s.symbol, IhgLedgerTypes.LEARNED,
                        "learned:${s.sampleId}:$modelVersion", System.currentTimeMillis(), s.decisionId,
                        campaignId = s.campaignKey, featureId = s.feature.id, modelVersion = modelVersion,
                        payload = JSONObject().put("sampleId", s.sampleId).put("promoted", passed))
                }
                lastError = ""
            } catch (t: Throwable) {
                lastError = "${t.javaClass.simpleName}: ${t.message}"
                lastValidation = "ошибка: ${t.message}"
                centerEvent(IhgLedgerTypes.VALIDATION_FAILED, "training-failed:$modelVersion",
                    System.currentTimeMillis(), modelVersion,
                    JSONObject().put("error", lastError).put("datasetVersion", version))
            } finally {
                lastTrainedDataset = max(lastTrainedDataset, version)
                training.set(false)
            }
        }
    }

    fun rollbackSim(): String? {
        val target = registry.rollbackSim() ?: return null
        centerEvent(IhgLedgerTypes.MODEL_ROLLED_BACK, "rollback:${System.currentTimeMillis()}",
            System.currentTimeMillis(), target, JSONObject().put("scope", "SIM_ONLY"))
        return target
    }

    fun enableLive(config: IhgConfig, version: String, nowMs: Long = System.currentTimeMillis()): IhgConfig {
        require(!config.paperMode) { "Manual LIVE activation is only for LIVE bots" }
        val model = registry.load(version)
        require(model.meta.trained && model.meta.validated && model.meta.executionValidated) {
            "LIVE requires validated direction and execution models"
        }
        event(config.id, config.symbol, IhgLedgerTypes.LIVE_NN_ENABLED_MANUALLY,
            "live-nn-enabled:$version:$nowMs", nowMs, modelVersion = version,
            payload = JSONObject().put("manual", true))
        return config.copy(neuralLiveEnabled = true, neuralLiveModelVersion = version)
    }

    fun disableLive(config: IhgConfig, nowMs: Long = System.currentTimeMillis()): IhgConfig {
        event(config.id, config.symbol, IhgLedgerTypes.LIVE_NN_DISABLED,
            "live-nn-disabled:$nowMs", nowMs, modelVersion = config.neuralLiveModelVersion)
        return config.copy(neuralLiveEnabled = false)
    }

    fun uiState(config: IhgConfig): IhgNeuralUiState {
        val version = if (config.paperMode) registry.activeSimVersion() else config.neuralLiveModelVersion
        val model = runCatching { registry.load(version) }.getOrNull()
        val stats = dataset.stats()
        return IhgNeuralUiState(
            status = when {
                !config.paperMode && !config.neuralLiveEnabled -> "LIVE BYPASS"
                model == null -> "MODEL ERROR"
                model.meta.validated && model.meta.executionValidated -> "VALIDATED"
                model.meta.validated -> "DIRECTION_VALIDATED"
                else -> "COLD_START"
            },
            executionValidated = model?.meta?.executionValidated == true,
            executionSamples = model?.meta?.metrics?.fillSamples ?: 0,
            modelVersion = version,
            mode = if (config.paperMode) "SIM ACTIVE" else if (config.neuralLiveEnabled) "LIVE MANUAL" else "LIVE OFF",
            samples = stats.samples, campaigns = stats.campaigns,
            symbols = stats.symbols, training = training.get(),
            lastValidation = lastValidation, lastError = lastError,
            liveEnabled = !config.paperMode && config.neuralLiveEnabled,
            availableVersions = registry.validatedVersions(),
            liveVersions = registry.validatedVersions(executionOnly = true),
        )
    }

    fun writeJsonl(botId: String, symbol: String, out: Appendable) =
        ledger(botId, symbol).writeJsonl(out)

    fun writeText(botId: String, symbol: String, out: Appendable) =
        ledger(botId, symbol).writeText(out)

    fun exportJsonl(botId: String, symbol: String): String = ledger(botId, symbol).exportJsonl()
    fun exportText(botId: String, symbol: String): String = ledger(botId, symbol).exportText()
}
