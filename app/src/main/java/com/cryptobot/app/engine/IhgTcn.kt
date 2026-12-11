package com.cryptobot.app.engine

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.math.tanh

/** Веса двух residual causal-dilated блоков и multitask-головы. */
data class IhgTcnWeights(
    val w1: FloatArray,
    val b1: FloatArray,
    val w2: FloatArray,
    val b2: FloatArray,
    val wo: FloatArray,
    val bo: FloatArray,
    val mean: FloatArray,
    val std: FloatArray,
    var calibrationA: Float = 1.0f,
    var calibrationB: Float = 0.0f,
) {
    init {
        val f = IhgNeuralSpec.FEATURES; val h = IhgNeuralSpec.HIDDEN; val o = IhgNeuralSpec.OUTPUTS
        require(w1.size == h * f * 3 && w2.size == h * h * 3)
        require(b1.size == h && b2.size == h && wo.size == o * h && bo.size == o)
        require(mean.size == f && std.size == f && std.all { it > 0.0f && it.isFinite() })
    }

    fun copyDeep() = IhgTcnWeights(w1.clone(), b1.clone(), w2.clone(), b2.clone(),
        wo.clone(), bo.clone(), mean.clone(), std.clone(), calibrationA, calibrationB)

    private fun JSONArray.putAll(a: FloatArray) { a.forEach { put(it.toDouble()) } }
    fun toJson() = JSONObject().apply {
        put("w1", JSONArray().also { it.putAll(w1) }); put("b1", JSONArray().also { it.putAll(b1) })
        put("w2", JSONArray().also { it.putAll(w2) }); put("b2", JSONArray().also { it.putAll(b2) })
        put("wo", JSONArray().also { it.putAll(wo) }); put("bo", JSONArray().also { it.putAll(bo) })
        put("mean", JSONArray().also { it.putAll(mean) }); put("std", JSONArray().also { it.putAll(std) })
        put("calibrationA", calibrationA.toDouble()); put("calibrationB", calibrationB.toDouble())
    }

    companion object {
        private fun arr(o: JSONObject, name: String): FloatArray {
            val a = o.getJSONArray(name); return FloatArray(a.length()) { a.getDouble(it).toFloat() }
        }
        fun fromJson(o: JSONObject) = IhgTcnWeights(
            arr(o, "w1"), arr(o, "b1"), arr(o, "w2"), arr(o, "b2"), arr(o, "wo"), arr(o, "bo"),
            arr(o, "mean"), arr(o, "std"), o.optDouble("calibrationA", 1.0).toFloat(),
            o.optDouble("calibrationB", 0.0).toFloat(),
        )

        fun cold(seed: Long = 734_821L): IhgTcnWeights {
            val rnd = java.util.Random(seed)
            val f = IhgNeuralSpec.FEATURES; val h = IhgNeuralSpec.HIDDEN; val o = IhgNeuralSpec.OUTPUTS
            fun randomArray(size: Int, fanIn: Int) = FloatArray(size) {
                val u1 = rnd.nextDouble().coerceAtLeast(1e-12); val u2 = rnd.nextDouble()
                (sqrt(-2.0 * ln(u1)) * kotlin.math.cos(2.0 * Math.PI * u2) *
                    sqrt(2.0 / fanIn) * 0.65).toFloat()
            }
            return IhgTcnWeights(
                randomArray(h * f * 3, f * 3), FloatArray(h),
                randomArray(h * h * 3, h * 3), FloatArray(h),
                randomArray(o * h, h) , FloatArray(o),
                FloatArray(f), FloatArray(f) { 1.0f },
            )
        }
    }
}

data class IhgTcnModel(val weights: IhgTcnWeights, val meta: IhgModelMeta) {
    fun toJson() = JSONObject().apply { put("weights", weights.toJson()); put("meta", meta.toJson()) }
    companion object {
        fun fromJson(o: JSONObject) = IhgTcnModel(IhgTcnWeights.fromJson(o.getJSONObject("weights")),
            IhgModelMeta.fromJson(o.getJSONObject("meta")))
    }
}

/** Чистый JVM forward. Используется обучением, golden-тестами и аварийным SIM fallback. */
object IhgTcnForward {
    internal class Cache(
        val x: Array<FloatArray>, val z1: Array<FloatArray>, val a1: Array<FloatArray>,
        val z2: Array<FloatArray>, val a2: Array<FloatArray>, val raw: FloatArray,
    )

    private fun empty(channels: Int) = Array(channels) { FloatArray(IhgNeuralSpec.TIMES) }
    private fun sigmoid(x: Float): Float = (1.0 / (1.0 + exp(-x.toDouble()))).toFloat()

    private fun conv(input: Array<FloatArray>, w: FloatArray, b: FloatArray, dilation: Int): Array<FloatArray> {
        val h = b.size; val f = input.size; val tCount = IhgNeuralSpec.TIMES
        val out = empty(h)
        for (oh in 0 until h) for (t in 0 until tCount) {
            var sum = b[oh]
            for (ic in 0 until f) for (k in 0 until 3) {
                val sourceT = t - k * dilation
                if (sourceT >= 0) sum += w[(oh * f + ic) * 3 + k] * input[ic][sourceT]
            }
            out[oh][t] = sum
        }
        return out
    }

    internal fun cache(input: Array<FloatArray>, w: IhgTcnWeights): Cache {
        require(input.size == IhgNeuralSpec.FEATURES && input.all { it.size == IhgNeuralSpec.TIMES })
        val x = empty(IhgNeuralSpec.FEATURES)
        for (f in input.indices) for (t in input[f].indices)
            x[f][t] = ((input[f][t] - w.mean[f]) / w.std[f]).coerceIn(-12.0f, 12.0f)
        val z1 = conv(x, w.w1, w.b1, 1)
        val a1 = empty(IhgNeuralSpec.HIDDEN)
        for (c in a1.indices) for (t in a1[c].indices) a1[c][t] = max(0.0f, z1[c][t] + x[c][t])
        val z2 = conv(a1, w.w2, w.b2, 2)
        val a2 = empty(IhgNeuralSpec.HIDDEN)
        for (c in a2.indices) for (t in a2[c].indices) a2[c][t] = max(0.0f, z2[c][t] + a1[c][t])
        val raw = FloatArray(IhgNeuralSpec.OUTPUTS)
        val lastT = IhgNeuralSpec.TIMES - 1
        for (o in raw.indices) {
            var sum = w.bo[o]
            for (h in 0 until IhgNeuralSpec.HIDDEN) sum += w.wo[o * IhgNeuralSpec.HIDDEN + h] * a2[h][lastT]
            raw[o] = sum
        }
        return Cache(x, z1, a1, z2, a2, raw)
    }

    fun raw(input: Array<FloatArray>, w: IhgTcnWeights): FloatArray = cache(input, w).raw.clone()

    fun output(snapshot: IhgFeatureSnapshot, w: IhgTcnWeights): IhgModelOutput =
        ihgDecodeModelOutput(raw(snapshot.tensor(), w), w.calibrationA.toDouble(),
            w.calibrationB.toDouble(), snapshot.equity)

    private class Gradients(w: IhgTcnWeights) {
        val w1 = FloatArray(w.w1.size); val b1 = FloatArray(w.b1.size)
        val w2 = FloatArray(w.w2.size); val b2 = FloatArray(w.b2.size)
        val wo = FloatArray(w.wo.size); val bo = FloatArray(w.bo.size)
        fun scale(v: Float) {
            listOf(w1, b1, w2, b2, wo, bo).forEach { a ->
                for (i in a.indices) a[i] *= v
            }
        }
        fun norm(): Double {
            var n = 0.0
            listOf(w1, b1, w2, b2, wo, bo).forEach { a -> a.forEach { n += it * it } }
            return sqrt(n)
        }
    }

    private fun convBackward(input: Array<FloatArray>, upstream: Array<FloatArray>, w: FloatArray,
                             gw: FloatArray, gb: FloatArray, dilation: Int): Array<FloatArray> {
        val h = upstream.size; val f = input.size; val dx = empty(f)
        for (oh in 0 until h) for (t in 0 until IhgNeuralSpec.TIMES) {
            val g = upstream[oh][t]
            if (g == 0.0f) continue
            gb[oh] += g
            for (ic in 0 until f) for (k in 0 until 3) {
                val sourceT = t - k * dilation
                if (sourceT >= 0) {
                    val wi = (oh * f + ic) * 3 + k
                    gw[wi] += g * input[ic][sourceT]
                    dx[ic][sourceT] += g * w[wi]
                }
            }
        }
        return dx
    }

    /** Один шаг SGD с масками меток. Возвращает невзвешенный диагностический loss. */
    internal fun trainOne(w: IhgTcnWeights, sample: IhgLearningSample, learningRate: Float,
                          weightDecay: Float, clipNorm: Float): Double {
        val c = cache(sample.feature.tensor(), w)
        val d = FloatArray(IhgNeuralSpec.OUTPUTS)
        val weight = sample.weight.coerceIn(0.0, 1.0).toFloat()
        var loss = 0.0
        sample.netLabel?.let { net ->
            val y = if (net > 0.0) 1.0f else 0.0f
            val p = sigmoid(c.raw[0]).coerceIn(1e-6f, 1.0f - 1e-6f)
            loss -= y * ln(p.toDouble()) + (1.0f - y) * ln(1.0f - p.toDouble())
            d[0] += (p - y) * weight
            val probs = DoubleArray(3) { i -> exp(c.raw[1 + i].toDouble().coerceIn(-30.0, 30.0)) }
            val sum = probs.sum()
            val cls = if (net > 0.0) 2 else if (net < 0.0) 0 else 1
            loss -= 0.35 * ln((probs[cls] / sum).coerceAtLeast(1e-12))
            for (i in 0..2) d[1 + i] += ((probs[i] / sum).toFloat() - if (i == cls) 1.0f else 0.0f) * 0.35f * weight
        }
        sample.netPerHourLabel?.let { label ->
            val y = (label / IhgNeuralSpec.MAX_NET_PER_HOUR).coerceIn(-1.0, 1.0).toFloat()
            val p = tanh(c.raw[4].toDouble()).toFloat()
            loss += 0.25 * (p - y) * (p - y)
            d[4] += 0.5f * (p - y) * (1.0f - p * p) * weight
        }
        listOf(5 to sample.maeLabel, 6 to sample.mfeLabel, 9 to sample.holdLabel).forEach { (index, label) ->
            label?.let {
                val y = it.coerceIn(0.0, 1.0).toFloat(); val p = sigmoid(c.raw[index])
                loss += 0.2 * (p - y) * (p - y)
                d[index] += 0.4f * (p - y) * p * (1.0f - p) * weight
            }
        }
        listOf(7 to sample.fillLabel, 8 to sample.adverseLabel).forEach { (index, label) ->
            label?.let {
                val y = it.coerceIn(0.0, 1.0).toFloat(); val p = sigmoid(c.raw[index]).coerceIn(1e-6f, 1.0f - 1e-6f)
                loss -= 0.35 * (y * ln(p.toDouble()) + (1.0f - y) * ln(1.0f - p.toDouble()))
                d[index] += 0.35f * (p - y) * weight
            }
        }

        val g = Gradients(w)
        val lastT = IhgNeuralSpec.TIMES - 1
        val da2 = empty(IhgNeuralSpec.HIDDEN)
        for (o in d.indices) {
            g.bo[o] += d[o]
            for (h in 0 until IhgNeuralSpec.HIDDEN) {
                g.wo[o * IhgNeuralSpec.HIDDEN + h] += d[o] * c.a2[h][lastT]
                da2[h][lastT] += d[o] * w.wo[o * IhgNeuralSpec.HIDDEN + h]
            }
        }
        val dh1 = empty(IhgNeuralSpec.HIDDEN)
        val dz2 = empty(IhgNeuralSpec.HIDDEN)
        for (h in 0 until IhgNeuralSpec.HIDDEN) for (t in 0 until IhgNeuralSpec.TIMES) {
            dh1[h][t] += da2[h][t]
            dz2[h][t] = if (c.z2[h][t] + c.a1[h][t] > 0.0f) da2[h][t] else 0.0f
        }
        val fromConv = convBackward(c.a1, dz2, w.w2, g.w2, g.b2, 2)
        val dz1 = empty(IhgNeuralSpec.HIDDEN)
        for (h in 0 until IhgNeuralSpec.HIDDEN) for (t in 0 until IhgNeuralSpec.TIMES) {
            dh1[h][t] += fromConv[h][t]
            dz1[h][t] = if (c.z1[h][t] + c.x[h][t] > 0.0f) dh1[h][t] else 0.0f
        }
        convBackward(c.x, dz1, w.w1, g.w1, g.b1, 1)
        val norm = g.norm()
        if (norm > clipNorm) g.scale((clipNorm / norm).toFloat())
        fun update(a: FloatArray, ga: FloatArray) {
            for (i in a.indices) a[i] -= learningRate * (ga[i] + weightDecay * a[i])
        }
        update(w.w1, g.w1); update(w.b1, g.b1); update(w.w2, g.w2); update(w.b2, g.b2)
        update(w.wo, g.wo); update(w.bo, g.bo)
        return loss
    }
}
