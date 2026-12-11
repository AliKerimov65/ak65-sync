package com.cryptobot.app.engine

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.tanh

/** Единый контракт temporal-модели IHG. Все временные ряды идут только до решения. */
object IhgNeuralSpec {
    const val FEATURES = 16
    const val HIDDEN = 16
    const val TIMES = 16
    const val OUTPUTS = 10
    const val KERNEL = 3
    const val SCHEMA = "ihg-tcn-v1"
    const val COLD_VERSION = "cold-tcn-v1"
    const val MAX_NET_PER_HOUR = 20.0
    const val MAX_HOLD_HOURS = 168.0
}

data class IhgFeatureSnapshot(
    val id: String,
    val botId: String,
    val symbol: String,
    val side: IhgLegSide,
    val setup: String,
    val createdMs: Long,
    val candlesEndMs: Long,
    val equity: Double,
    val candleCount: Int,
    val values: FloatArray,
) {
    init {
        require(values.size == IhgNeuralSpec.FEATURES * IhgNeuralSpec.TIMES) {
            "Feature tensor must be ${IhgNeuralSpec.FEATURES}x${IhgNeuralSpec.TIMES}"
        }
        require(candlesEndMs <= createdMs) { "Look-ahead in feature snapshot $id" }
    }

    fun tensor(): Array<FloatArray> = Array(IhgNeuralSpec.FEATURES) { f ->
        FloatArray(IhgNeuralSpec.TIMES) { t -> values[f * IhgNeuralSpec.TIMES + t] }
    }

    fun toJson() = JSONObject().apply {
        put("id", id); put("botId", botId); put("symbol", symbol)
        put("side", side.name); put("setup", setup)
        put("createdMs", createdMs); put("candlesEndMs", candlesEndMs)
        put("equity", equity); put("candleCount", candleCount)
        put("values", JSONArray(values.map { it.toDouble() }))
    }

    companion object {
        fun fromJson(o: JSONObject): IhgFeatureSnapshot {
            val a = o.getJSONArray("values")
            return IhgFeatureSnapshot(
                id = o.getString("id"), botId = o.getString("botId"),
                symbol = o.getString("symbol"),
                side = IhgLegSide.valueOf(o.getString("side")),
                setup = o.getString("setup"), createdMs = o.getLong("createdMs"),
                candlesEndMs = o.getLong("candlesEndMs"), equity = o.getDouble("equity"),
                candleCount = o.getInt("candleCount"),
                values = FloatArray(a.length()) { i -> a.getDouble(i).toFloat() },
            )
        }
    }
}

data class IhgModelOutput(
    val pNetPositive: Double,
    val outcomeProbabilities: DoubleArray,
    val netPerHour: Double,
    val maeUsdt: Double,
    val mfeUsdt: Double,
    val pFill: Double,
    val pAdverseSelection: Double,
    val holdHours: Double,
) {
    val expectedNet: Double get() = netPerHour * holdHours
}

/** Два независимых прогноза одной TCN на одном рыночном состоянии до Entry Core. */
data class IhgDirectionScore(
    val side: IhgLegSide,
    val pNetPositive: Double,
    val expectedNet: Double,
    val pFill: Double,
    val adverseSelection: Double,
    val engine: String,
)

/** Направление — только первичный directional-план. HEDGE оценивается отдельно. */
data class IhgDirectionGuidance(
    val marketId: String,
    val createdMs: Long,
    val validUntilMs: Long,
    val primary: IhgLegSide?,
    val long: IhgDirectionScore?,
    val short: IhgDirectionScore?,
    val failClosed: Boolean = false,
    val reason: String,
) {
    fun allowsDirectional(side: IhgLegSide, nowMs: Long): Boolean =
        !failClosed && primary == side && nowMs >= createdMs && nowMs < validUntilMs
}

fun ihgDecodeModelOutput(raw: FloatArray, calibrationA: Double, calibrationB: Double,
                         equity: Double): IhgModelOutput {
    require(raw.size == IhgNeuralSpec.OUTPUTS)
    fun sigmoid(x: Double): Double = if (x >= 0) {
        val e = exp(-x); 1.0 / (1.0 + e)
    } else {
        val e = exp(x); e / (1.0 + e)
    }
    val calibratedLogit = calibrationA * raw[0] + calibrationB
    val pNet = sigmoid(calibratedLogit)
    val exps = DoubleArray(3) { i -> exp(raw[1 + i].toDouble().coerceIn(-30.0, 30.0)) }
    val sum = exps.sum().takeIf { it > 0 } ?: 1.0
    val moneyScale = (equity * 0.05).coerceAtLeast(1.0)
    val holdNorm = sigmoid(raw[9].toDouble())
    return IhgModelOutput(
        pNetPositive = pNet,
        outcomeProbabilities = DoubleArray(3) { exps[it] / sum },
        netPerHour = tanh(raw[4].toDouble()) * IhgNeuralSpec.MAX_NET_PER_HOUR,
        maeUsdt = sigmoid(raw[5].toDouble()) * moneyScale,
        mfeUsdt = sigmoid(raw[6].toDouble()) * moneyScale,
        pFill = sigmoid(raw[7].toDouble()),
        pAdverseSelection = sigmoid(raw[8].toDouble()),
        holdHours = exp(holdNorm * ln(1.0 + IhgNeuralSpec.MAX_HOLD_HOURS)) - 1.0,
    )
}

data class IhgValidationMetrics(
    val logLoss: Double = Double.NaN,
    val brier: Double = Double.NaN,
    val netMae: Double = Double.NaN,
    val validationSamples: Int = 0,
    val validationCampaigns: Int = 0,
    val fillLogLoss: Double = Double.NaN,
    val fillBrier: Double = Double.NaN,
    val fillSamples: Int = 0,
    val fillPositive: Int = 0,
    val fillNegative: Int = 0,
    val fillSymbols: Int = 0,
) {
    fun finite(): Boolean = logLoss.isFinite() && brier.isFinite() && netMae.isFinite()
    fun executionFinite(minSymbols: Int): Boolean = fillLogLoss.isFinite() && fillBrier.isFinite() &&
        fillSamples > 0 && fillPositive > 0 && fillNegative > 0 && fillSymbols >= minSymbols

    fun toJson() = JSONObject().apply {
        // org.json отклоняет NaN/Infinity: отсутствие валидации сохраняем как null.
        put("logLoss", if (logLoss.isFinite()) logLoss else JSONObject.NULL)
        put("brier", if (brier.isFinite()) brier else JSONObject.NULL)
        put("netMae", if (netMae.isFinite()) netMae else JSONObject.NULL)
        put("validationSamples", validationSamples); put("validationCampaigns", validationCampaigns)
        put("fillLogLoss", if (fillLogLoss.isFinite()) fillLogLoss else JSONObject.NULL)
        put("fillBrier", if (fillBrier.isFinite()) fillBrier else JSONObject.NULL)
        put("fillSamples", fillSamples); put("fillPositive", fillPositive)
        put("fillNegative", fillNegative); put("fillSymbols", fillSymbols)
    }
    companion object {
        fun fromJson(o: JSONObject) = IhgValidationMetrics(
            logLoss = o.optDouble("logLoss"), brier = o.optDouble("brier"),
            netMae = o.optDouble("netMae"), validationSamples = o.optInt("validationSamples"),
            validationCampaigns = o.optInt("validationCampaigns"),
            fillLogLoss = o.optDouble("fillLogLoss"), fillBrier = o.optDouble("fillBrier"),
            fillSamples = o.optInt("fillSamples"), fillPositive = o.optInt("fillPositive"),
            fillNegative = o.optInt("fillNegative"), fillSymbols = o.optInt("fillSymbols"),
        )
    }
}

data class IhgModelMeta(
    val version: String,
    val schema: String = IhgNeuralSpec.SCHEMA,
    val status: String,
    val trained: Boolean,
    val validated: Boolean,
    val createdMs: Long,
    val executionValidated: Boolean = false,
    val trainStartMs: Long = 0L,
    val trainEndMs: Long = 0L,
    val datasetVersion: Int = 0,
    val sampleCount: Int = 0,
    val parentVersion: String = "",
    val metrics: IhgValidationMetrics = IhgValidationMetrics(),
) {
    fun toJson() = JSONObject().apply {
        put("version", version); put("schema", schema); put("status", status)
        put("trained", trained); put("validated", validated)
        put("executionValidated", executionValidated); put("createdMs", createdMs)
        put("trainStartMs", trainStartMs); put("trainEndMs", trainEndMs)
        put("datasetVersion", datasetVersion); put("sampleCount", sampleCount)
        put("parentVersion", parentVersion); put("metrics", metrics.toJson())
    }
    companion object {
        fun fromJson(o: JSONObject) = IhgModelMeta(
            version = o.getString("version"), schema = o.optString("schema", IhgNeuralSpec.SCHEMA),
            status = o.getString("status"), trained = o.optBoolean("trained"),
            validated = o.optBoolean("validated"), createdMs = o.getLong("createdMs"),
            // Legacy VALIDATED подтверждает только direction/net, не исполнение.
            executionValidated = o.optBoolean("executionValidated", false),
            trainStartMs = o.optLong("trainStartMs"), trainEndMs = o.optLong("trainEndMs"),
            datasetVersion = o.optInt("datasetVersion"), sampleCount = o.optInt("sampleCount"),
            parentVersion = o.optString("parentVersion"),
            metrics = o.optJSONObject("metrics")?.let { IhgValidationMetrics.fromJson(it) }
                ?: IhgValidationMetrics(),
        )
    }
}

/** Метки с масками: истёкший без fill кандидат не получает выдуманных меток кампании. */
const val IHG_DIRECTION_SHADOW = "DIRECTION_SHADOW"

fun IhgLearningSample.isRealCampaignSample(): Boolean =
    netLabel != null && setup != IHG_DIRECTION_SHADOW

data class IhgLearningSample(
    val sampleId: String,
    val campaignKey: String,
    val decisionId: String,
    val symbol: String,
    val side: IhgLegSide,
    val setup: String,
    val feature: IhgFeatureSnapshot,
    val featureMs: Long,
    val closeMs: Long,
    val weight: Double,
    val fillLabel: Double? = null,
    val netLabel: Double? = null,
    val netPerHourLabel: Double? = null,
    val maeLabel: Double? = null,
    val mfeLabel: Double? = null,
    val adverseLabel: Double? = null,
    val holdLabel: Double? = null,
    val learnedByModel: String = "",
) {
    fun toJson() = JSONObject().apply {
        put("sampleId", sampleId); put("campaignKey", campaignKey); put("decisionId", decisionId)
        put("symbol", symbol); put("side", side.name); put("setup", setup)
        put("feature", feature.toJson()); put("featureMs", featureMs); put("closeMs", closeMs)
        put("weight", weight); put("fillLabel", fillLabel ?: JSONObject.NULL)
        put("netLabel", netLabel ?: JSONObject.NULL); put("netPerHourLabel", netPerHourLabel ?: JSONObject.NULL)
        put("maeLabel", maeLabel ?: JSONObject.NULL); put("mfeLabel", mfeLabel ?: JSONObject.NULL)
        put("adverseLabel", adverseLabel ?: JSONObject.NULL); put("holdLabel", holdLabel ?: JSONObject.NULL)
        put("learnedByModel", learnedByModel)
    }

    companion object {
        private fun JSONObject.nullableDouble(name: String): Double? =
            if (!has(name) || isNull(name)) null else getDouble(name).takeIf { it.isFinite() }
        fun fromJson(o: JSONObject) = IhgLearningSample(
            sampleId = o.getString("sampleId"), campaignKey = o.getString("campaignKey"),
            decisionId = o.getString("decisionId"), symbol = o.getString("symbol"),
            side = IhgLegSide.valueOf(o.getString("side")), setup = o.getString("setup"),
            feature = IhgFeatureSnapshot.fromJson(o.getJSONObject("feature")),
            featureMs = o.getLong("featureMs"), closeMs = o.getLong("closeMs"),
            weight = o.getDouble("weight"), fillLabel = o.nullableDouble("fillLabel"),
            netLabel = o.nullableDouble("netLabel"), netPerHourLabel = o.nullableDouble("netPerHourLabel"),
            maeLabel = o.nullableDouble("maeLabel"), mfeLabel = o.nullableDouble("mfeLabel"),
            adverseLabel = o.nullableDouble("adverseLabel"), holdLabel = o.nullableDouble("holdLabel"),
            learnedByModel = o.optString("learnedByModel"),
        )
    }
}

data class IhgNeuralUiState(
    val architecture: String = "TCN 16×16×16",
    val status: String = "COLD_START",
    val executionValidated: Boolean = false,
    val executionSamples: Int = 0,
    val modelVersion: String = IhgNeuralSpec.COLD_VERSION,
    val mode: String = "SIM ACTIVE",
    val samples: Int = 0,
    val campaigns: Int = 0,
    val symbols: Int = 0,
    val training: Boolean = false,
    val lastValidation: String = "ещё не выполнялась",
    val lastError: String = "",
    val liveEnabled: Boolean = false,
    val availableVersions: List<String> = emptyList(),
    val liveVersions: List<String> = emptyList(),
)
