package com.cryptobot.app.engine

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sqrt

data class IhgTrainingConfig(
    val minSamples: Int = 30,
    val minCampaigns: Int = 8,
    val minSymbols: Int = 2,
    val epochs: Int = 60,
    val learningRate: Float = 0.004f,
    val embargoMs: Long = 60_000L,
)

data class IhgTrainingResult(
    val weights: IhgTcnWeights,
    val metrics: IhgValidationMetrics,
    val baselineMetrics: IhgValidationMetrics,
    val trainSamples: Int,
    val calibrationSamples: Int,
    val trainStartMs: Long,
    val trainEndMs: Long,
    val trainData: List<IhgLearningSample>,
    val calibrationData: List<IhgLearningSample>,
    val validationData: List<IhgLearningSample>,
)

object IhgTcnTrainer {
    private data class Split(
        val train: List<IhgLearningSample>, val calibration: List<IhgLearningSample>,
        val validation: List<IhgLearningSample>,
    )

    private fun split(samples: List<IhgLearningSample>, embargoMs: Long): Split {
        // Только закрытая кампания является независимой временной единицей split.
        // NOFILL обучает fill-head, но не двигает границы и не создаёт кампанию.
        val campaignSamples = samples.filter { it.isRealCampaignSample() }
        // Direction shadow и NOFILL — вспомогательные наблюдения, а не независимые
        // закрытые кампании и не основания для временных границ split.
        val fillOnly = samples.filter { !it.isRealCampaignSample() }
        val groups = campaignSamples.groupBy { it.campaignKey }.mapValues { (_, v) ->
            v.sortedWith(compareBy<IhgLearningSample> { it.closeMs }.thenBy { it.sampleId })
        }.toList().sortedWith(compareBy<Pair<String, List<IhgLearningSample>>> {
            it.second.maxOf { s -> s.closeMs }
        }.thenBy { it.first })
        require(groups.size >= 5) { "Need at least five independent campaigns" }
        val n = groups.size
        val i1 = (n * 0.60).toInt().coerceIn(1, n - 2)
        val i2 = (n * 0.80).toInt().coerceIn(i1 + 1, n - 1)
        var trainGroups = groups.subList(0, i1)
        var calibrationGroups = groups.subList(i1, i2)
        val validationGroups = groups.subList(i2, n)
        // Purge: соседняя кампания не попадает одновременно в две стороны границы.
        if (trainGroups.size > 2) trainGroups = trainGroups.dropLast(1)
        if (calibrationGroups.size > 1) calibrationGroups = calibrationGroups.dropLast(1)
        var train = trainGroups.flatMap { it.second }
        var calibration = calibrationGroups.flatMap { it.second }
        var validation = validationGroups.flatMap { it.second }
        val calibrationBoundary = calibration.minOfOrNull { it.featureMs }
        val validationBoundary = validation.minOfOrNull { it.featureMs }
        // Embargo: исходы рядом с границей не используются для обучения/калибратора.
        calibrationBoundary?.let { boundary ->
            train = train.filter { it.closeMs + embargoMs < boundary }
        }
        validationBoundary?.let { boundary ->
            calibration = calibration.filter { it.closeMs + embargoMs < boundary }
        }
        // Fill-only примеры проходят тот же временной барьер, но не меняют его.
        fillOnly.forEach { row ->
            when {
                calibrationBoundary != null && row.closeMs + embargoMs < calibrationBoundary -> train += row
                validationBoundary != null && row.closeMs + embargoMs < validationBoundary -> calibration += row
                else -> validation += row
            }
        }
        train = train.sortedWith(compareBy<IhgLearningSample> { it.closeMs }.thenBy { it.sampleId })
        calibration = calibration.sortedWith(compareBy<IhgLearningSample> { it.closeMs }.thenBy { it.sampleId })
        validation = validation.sortedWith(compareBy<IhgLearningSample> { it.closeMs }.thenBy { it.sampleId })
        require(train.isNotEmpty() && validation.any { it.netLabel != null }) {
            "Purged split became empty"
        }
        return Split(train, calibration, validation)
    }

    private fun fitNormalization(weights: IhgTcnWeights, train: List<IhgLearningSample>) {
        val f = IhgNeuralSpec.FEATURES; val t = IhgNeuralSpec.TIMES
        for (channel in 0 until f) {
            var sum = 0.0; var sum2 = 0.0; var count = 0
            train.forEach { s ->
                for (time in 0 until t) {
                    val v = s.feature.values[channel * t + time].toDouble()
                    if (v.isFinite()) { sum += v; sum2 += v * v; count++ }
                }
            }
            val mean = if (count > 0) sum / count else 0.0
            val variance = if (count > 0) (sum2 / count - mean * mean).coerceAtLeast(0.0) else 1.0
            weights.mean[channel] = mean.toFloat()
            weights.std[channel] = sqrt(variance).coerceIn(0.02, 20.0).toFloat()
        }
    }

    private fun logLoss(p: Double, y: Double): Double {
        val pc = p.coerceIn(1e-6, 1.0 - 1e-6)
        return -(y * ln(pc) + (1.0 - y) * ln(1.0 - pc))
    }

    private fun calibrate(weights: IhgTcnWeights, calibration: List<IhgLearningSample>) {
        val rows = calibration.filter { it.netLabel != null }.map {
            IhgTcnForward.raw(it.feature.tensor(), weights)[0] to if (it.netLabel!! > 0.0) 1.0 else 0.0
        }
        if (rows.size < 3 || rows.map { it.second }.distinct().size < 2) return
        var bestA = 1.0; var bestB = 0.0; var best = Double.POSITIVE_INFINITY
        listOf(0.25, 0.5, 1.0, 2.0, 4.0).forEach { a ->
            var b = -2.0
            while (b <= 2.0001) {
                val loss = rows.sumOf { (raw, y) ->
                    val z = (a * raw + b).coerceIn(-40.0, 40.0)
                    logLoss(1.0 / (1.0 + exp(-z)), y)
                } / rows.size
                if (loss < best) { best = loss; bestA = a; bestB = b }
                b += 0.1
            }
        }
        weights.calibrationA = bestA.toFloat(); weights.calibrationB = bestB.toFloat()
    }

    private fun metrics(weights: IhgTcnWeights, samples: List<IhgLearningSample>,
                        baselineNetPerHour: Double? = null): IhgValidationMetrics {
        var ll = 0.0; var br = 0.0; var nm = 0.0; var nl = 0; var nn = 0
        var fll = 0.0; var fbr = 0.0; var fn = 0; var fp = 0; var fneg = 0
        val fillSymbols = mutableSetOf<String>()
        samples.forEach { s ->
            val raw = IhgTcnForward.raw(s.feature.tensor(), weights)
            s.netLabel?.let { net ->
                val y = if (net > 0.0) 1.0 else 0.0
                val z = (weights.calibrationA * raw[0] + weights.calibrationB).toDouble().coerceIn(-40.0, 40.0)
                val p = baselineNetPerHour?.let { 0.5 } ?: (1.0 / (1.0 + exp(-z)))
                ll += logLoss(p, y); br += (p - y) * (p - y); nl++
            }
            s.netPerHourLabel?.let { actual ->
                val predicted = baselineNetPerHour
                    ?: (kotlin.math.tanh(raw[4].toDouble()) * IhgNeuralSpec.MAX_NET_PER_HOUR)
                nm += kotlin.math.abs(predicted - actual); nn++
            }
            // Execution-метрики принимают только фактические HEDGE-ордера.
            // Direction shadow и невыставленные кандидаты сюда не попадают.
            if (s.setup == Ihg2EntryCore.HEDGE_SETUP) s.fillLabel?.let { label ->
                val y = label.coerceIn(0.0, 1.0)
                val p = if (baselineNetPerHour != null) 0.5 else {
                    val z = raw[7].toDouble().coerceIn(-40.0, 40.0)
                    1.0 / (1.0 + exp(-z))
                }
                fll += logLoss(p, y); fbr += (p - y) * (p - y); fn++
                if (y >= 0.5) fp++ else fneg++
                fillSymbols += s.symbol
            }
        }
        return IhgValidationMetrics(
            logLoss = if (nl > 0) ll / nl else Double.NaN,
            brier = if (nl > 0) br / nl else Double.NaN,
            netMae = if (nn > 0) nm / nn else Double.NaN,
            validationSamples = samples.size,
            validationCampaigns = samples.filter { it.isRealCampaignSample() }
                .map { it.campaignKey }.distinct().size,
            fillLogLoss = if (fn > 0) fll / fn else Double.NaN,
            fillBrier = if (fn > 0) fbr / fn else Double.NaN,
            fillSamples = fn, fillPositive = fp, fillNegative = fneg,
            fillSymbols = fillSymbols.size,
        )
    }

    fun evaluate(weights: IhgTcnWeights, samples: List<IhgLearningSample>): IhgValidationMetrics =
        metrics(weights, samples)

    fun train(allSamples: List<IhgLearningSample>, config: IhgTrainingConfig = IhgTrainingConfig(),
              seed: Long = 9_731L): IhgTrainingResult {
        require(allSamples.size >= config.minSamples) { "Need ${config.minSamples} samples, have ${allSamples.size}" }
        // Shadow-наблюдения обучают direction-задачу, но не выдают себя за
        // реальные закрытые кампании в порогах допуска к обучению.
        val campaignRows = allSamples.filter { it.isRealCampaignSample() }
        require(campaignRows.map { it.campaignKey }.distinct().size >= config.minCampaigns) {
            "Need ${config.minCampaigns} closed campaigns"
        }
        require(campaignRows.map { it.symbol }.distinct().size >= config.minSymbols) {
            "Need campaign samples from ${config.minSymbols} symbols"
        }
        val clean = allSamples.filter { s ->
            s.featureMs <= s.closeMs && s.weight.isFinite() && s.weight > 0.0 &&
                s.feature.values.all { it.isFinite() }
        }.sortedWith(compareBy<IhgLearningSample> { it.closeMs }.thenBy { it.sampleId })
        val split = split(clean, config.embargoMs)
        val weights = IhgTcnWeights.cold(seed)
        fitNormalization(weights, split.train)
        var bestLoss = Double.POSITIVE_INFINITY
        for (epoch in 0 until config.epochs) {
            val order = split.train.shuffled(java.util.Random(seed + epoch * 1_009L))
            var loss = 0.0
            order.forEach { sample ->
                loss += IhgTcnForward.trainOne(weights, sample, config.learningRate,
                    0.0001f, 5.0f)
            }
            bestLoss = loss / order.size.coerceAtLeast(1)
            check(bestLoss.isFinite()) { "Non-finite training loss at epoch $epoch" }
        }
        calibrate(weights, split.calibration)
        val trainMeanNet = split.train.mapNotNull { it.netPerHourLabel }
            .takeIf { it.isNotEmpty() }?.average() ?: 0.0
        val metrics = metrics(weights, split.validation)
        val baseline = metrics(weights, split.validation, trainMeanNet)
        check(metrics.finite()) { "Validation has no finite campaign labels" }
        return IhgTrainingResult(weights, metrics, baseline, split.train.size,
            split.calibration.size, clean.minOf { it.featureMs }, clean.maxOf { it.closeMs },
            split.train, split.calibration, split.validation)
    }
}
