package com.cryptobot.app

import com.cryptobot.app.engine.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.max

class IhgTcnNumericsTest {
    private val t0 = 1_791_500_000_000L

    private fun feature(id: String, symbol: String = "BTCUSDT", ms: Long, seed: Int): IhgFeatureSnapshot {
        val rnd = java.util.Random(seed.toLong())
        val values = FloatArray(IhgNeuralSpec.FEATURES * IhgNeuralSpec.TIMES) {
            ((rnd.nextDouble() - 0.5) * 0.4).toFloat()
        }
        return IhgFeatureSnapshot(id, "bot-$symbol", symbol, IhgLegSide.LONG, "TEST",
            ms, ms, 1_000.0, IhgNeuralSpec.TIMES, values)
    }

    private fun sample(id: String, campaign: String, symbol: String, featureMs: Long,
                       closeMs: Long, net: Double?): IhgLearningSample {
        val f = feature("fs-$id", symbol, featureMs, id.hashCode())
        return IhgLearningSample("sample-$id", campaign, "decision-$id", symbol,
            IhgLegSide.LONG, "TEST", f, featureMs, closeMs, 1.0,
            fillLabel = if (net == null) 0.0 else 1.0, netLabel = net,
            netPerHourLabel = net?.div(2.0),
            maeLabel = if (net == null) null else 0.2,
            mfeLabel = if (net == null) null else 0.3,
            adverseLabel = if (net == null) null else if (net < 0.0) 1.0 else 0.0,
            holdLabel = if (net == null) null else 0.4)
    }

    @Test
    fun `causal блоки не меняют прошлое при изменении будущих входов`() {
        val weights = IhgTcnWeights.cold(91_731L)
        val input = feature("causal", ms = t0, seed = 17).tensor()
        val changed = input.map { it.clone() }.toTypedArray()
        val cut = 7
        for (f in changed.indices) for (t in cut + 1 until IhgNeuralSpec.TIMES) {
            changed[f][t] = if ((f + t) % 2 == 0) 500.0f else -500.0f
        }
        val before = IhgTcnForward.cache(input, weights)
        val after = IhgTcnForward.cache(changed, weights)
        for (h in 0 until IhgNeuralSpec.HIDDEN) for (t in 0..cut) {
            assertEquals("channel=$h time=$t", before.a2[h][t], after.a2[h][t], 0.0f)
        }
    }

    @Test
    fun `backpropagation совпадает с конечными разностями по представительным весам`() {
        val weights = IhgTcnWeights.cold(7_349L)
        val row = sample("gradient", "campaign-gradient", "BTCUSDT", t0, t0 + 10_000L, 1.0)
        val learningRate = 0.00001f
        val epsilon = 0.001f
        val parameters = listOf(
            Triple("w1[0]", { w: IhgTcnWeights -> w.w1 }, 0),
            Triple("w2[0]", { w: IhgTcnWeights -> w.w2 }, 0),
            Triple("wo[0]", { w: IhgTcnWeights -> w.wo }, 0),
            Triple("bo[0]", { w: IhgTcnWeights -> w.bo }, 0),
        )
        parameters.forEach { (name, array, index) ->
            val analyticWeights = weights.copyDeep()
            val before = array(analyticWeights)[index]
            IhgTcnForward.trainOne(analyticWeights, row, learningRate, 0.0f, Float.MAX_VALUE)
            val analytic = (before - array(analyticWeights)[index]) / learningRate

            val plus = weights.copyDeep()
            val minus = weights.copyDeep()
            array(plus)[index] += epsilon
            array(minus)[index] -= epsilon
            val lossPlus = IhgTcnForward.trainOne(plus, row, 0.0f, 0.0f, Float.MAX_VALUE)
            val lossMinus = IhgTcnForward.trainOne(minus, row, 0.0f, 0.0f, Float.MAX_VALUE)
            val numeric = ((lossPlus - lossMinus) / (2.0 * epsilon)).toFloat()
            val relative = abs(analytic - numeric) / max(0.0001f, abs(numeric))
            assertTrue("$name analytic=$analytic numeric=$numeric relative=$relative", relative < 0.08f)
        }
    }

    @Test
    fun `NOFILL не двигает campaign split и не увеличивает число validation кампаний`() {
        val rows = mutableListOf<IhgLearningSample>()
        for (c in 0 until 12) {
            val close = t0 + c * 240_000L
            for (j in 0 until 3) {
                val net = if ((c + j) % 3 == 0) -1.0 - j else 1.0 + j
                rows += sample("$c-$j", "campaign-$c", if (c % 2 == 0) "BTCUSDT" else "ETHUSDT",
                    close - 120_000L + j * 1_000L, close + j * 1_000L, net)
            }
            rows += sample("nofill-$c", "NOFILL:$c", "SOLUSDT",
                close - 30_000L, close + 30_000L, null)
        }
        val result = IhgTcnTrainer.train(rows, IhgTrainingConfig(epochs = 1))
        val trainCampaigns = result.trainData.filter { it.netLabel != null }.map { it.campaignKey }.toSet()
        val calibrationCampaigns = result.calibrationData.filter { it.netLabel != null }.map { it.campaignKey }.toSet()
        val validationCampaigns = result.validationData.filter { it.netLabel != null }.map { it.campaignKey }.toSet()
        assertTrue(trainCampaigns.intersect(calibrationCampaigns).isEmpty())
        assertTrue(trainCampaigns.intersect(validationCampaigns).isEmpty())
        assertTrue(calibrationCampaigns.intersect(validationCampaigns).isEmpty())
        assertEquals(validationCampaigns.size, result.metrics.validationCampaigns)
        assertTrue(validationCampaigns.isNotEmpty())
        assertTrue(result.metrics.finite())
    }
}
