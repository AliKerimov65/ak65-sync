package com.cryptobot.app.engine

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/** Минимальный ONNX writer без protobuf-зависимости: граф строго повторяет JVM TCN. */
object IhgOnnxCodec {
    private fun varint(v: Long): ByteArray {
        var x = v; val out = ByteArrayOutputStream()
        while (x and 0x7fL.inv() != 0L) {
            out.write(((x and 0x7fL) or 0x80L).toInt()); x = x ushr 7
        }
        out.write(x.toInt()); return out.toByteArray()
    }
    private fun key(field: Int, wire: Int) = varint(((field shl 3) or wire).toLong())
    private fun vi(field: Int, value: Long) = key(field, 0) + varint(value)
    private fun msg(field: Int, value: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(); out.write(key(field, 2)); out.write(varint(value.size.toLong()))
        out.write(value); return out.toByteArray()
    }
    private fun str(field: Int, value: String) = msg(field, value.toByteArray(Charsets.UTF_8))
    private fun concat(vararg parts: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(); parts.forEach { out.write(it) }; return out.toByteArray()
    }
    private fun packedLongs(values: LongArray): ByteArray = concat(*values.map { varint(it) }.toTypedArray())
    private fun packedLongField(field: Int, values: LongArray) = msg(field, packedLongs(values))
    private fun rawFloats(values: FloatArray): ByteArray {
        val b = ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        values.forEach { b.putFloat(it) }; return b.array()
    }
    private fun rawLongs(values: LongArray): ByteArray {
        val b = ByteBuffer.allocate(values.size * 8).order(ByteOrder.LITTLE_ENDIAN)
        values.forEach { b.putLong(it) }; return b.array()
    }

    private fun tensor(name: String, dims: LongArray, values: FloatArray) = concat(
        packedLongField(1, dims), vi(2, 1), str(8, name), msg(9, rawFloats(values)),
    )
    private fun tensorLong(name: String, dims: LongArray, values: LongArray) = concat(
        packedLongField(1, dims), vi(2, 7), str(8, name), msg(9, rawLongs(values)),
    )
    private fun attrInt(name: String, value: Long) = concat(str(1, name), vi(3, value), vi(20, 2))
    private fun attrInts(name: String, values: LongArray) = concat(
        str(1, name), packedLongField(8, values), vi(20, 7),
    )
    private fun node(op: String, inputs: List<String>, output: String,
                     attributes: List<ByteArray> = emptyList()) = concat(
        *inputs.map { str(1, it) }.toTypedArray(), str(2, output), str(3, output + "_node"), str(4, op),
        *attributes.map { msg(5, it) }.toTypedArray(),
    )

    private fun dim(value: Long) = vi(1, value)
    private fun shape(dims: LongArray) = concat(*dims.map { msg(1, dim(it)) }.toTypedArray())
    private fun valueInfo(name: String, dims: LongArray): ByteArray {
        val tensorType = concat(vi(1, 1), msg(2, shape(dims)))
        return concat(str(1, name), msg(2, msg(1, tensorType)))
    }

    /** ONNX Conv движется по времени в прямом порядке kernel index; JVM causal TCN —
     *  в обратном. Разворот только последней оси сохраняет и каузальность, и parity. */
    private fun causalWeights(values: FloatArray, outputChannels: Int, inputChannels: Int): FloatArray {
        val kernel = IhgNeuralSpec.KERNEL
        val out = values.clone()
        for (oc in 0 until outputChannels) for (ic in 0 until inputChannels) for (k in 0 until kernel) {
            val base = (oc * inputChannels + ic) * kernel
            out[base + k] = values[base + kernel - 1 - k]
        }
        return out
    }

    fun write(weights: IhgTcnWeights): ByteArray {
        val f = IhgNeuralSpec.FEATURES.toLong(); val h = IhgNeuralSpec.HIDDEN.toLong()
        val t = IhgNeuralSpec.TIMES.toLong(); val o = IhgNeuralSpec.OUTPUTS.toLong()
        val nodes = listOf(
            node("Sub", listOf("input", "feature_mean"), "centered"),
            node("Div", listOf("centered", "feature_std"), "normalized"),
            node("Clip", listOf("normalized", "clip_min", "clip_max"), "clipped"),
            node("Conv", listOf("clipped", "w1", "b1"), "conv1", listOf(
                attrInts("dilations", longArrayOf(1)), attrInts("kernel_shape", longArrayOf(3)),
                attrInts("pads", longArrayOf(2, 0)), attrInt("group", 1),
            )),
            node("Add", listOf("conv1", "clipped"), "residual1"),
            node("Relu", listOf("residual1"), "a1"),
            node("Conv", listOf("a1", "w2", "b2"), "conv2", listOf(
                attrInts("dilations", longArrayOf(2)), attrInts("kernel_shape", longArrayOf(3)),
                attrInts("pads", longArrayOf(4, 0)), attrInt("group", 1),
            )),
            node("Add", listOf("conv2", "a1"), "residual2"),
            node("Relu", listOf("residual2"), "a2"),
            node("Gather", listOf("a2", "last_index"), "last_time", listOf(attrInt("axis", 2))),
            node("Reshape", listOf("last_time", "last_shape"), "last"),
            node("Gemm", listOf("last", "wo", "bo"), "raw", listOf(attrInt("transB", 1))),
        )
        val initializers = listOf(
            tensor("feature_mean", longArrayOf(f, 1), weights.mean),
            tensor("feature_std", longArrayOf(f, 1), weights.std),
            tensor("clip_min", longArrayOf(1), floatArrayOf(-12.0f)),
            tensor("clip_max", longArrayOf(1), floatArrayOf(12.0f)),
            tensor("w1", longArrayOf(h, f, 3),
                causalWeights(weights.w1, IhgNeuralSpec.HIDDEN, IhgNeuralSpec.FEATURES)),
            tensor("b1", longArrayOf(h), weights.b1),
            tensor("w2", longArrayOf(h, h, 3),
                causalWeights(weights.w2, IhgNeuralSpec.HIDDEN, IhgNeuralSpec.HIDDEN)),
            tensor("b2", longArrayOf(h), weights.b2),
            tensor("wo", longArrayOf(o, h), weights.wo), tensor("bo", longArrayOf(o), weights.bo),
            tensorLong("last_index", longArrayOf(1), longArrayOf(t - 1)),
            tensorLong("last_shape", longArrayOf(2), longArrayOf(1, h)),
        )
        val graph = concat(
            *nodes.map { msg(1, it) }.toTypedArray(), str(2, "ihg_causal_tcn_v1"),
            *initializers.map { msg(5, it) }.toTypedArray(),
            msg(11, valueInfo("input", longArrayOf(1, f, t))),
            msg(12, valueInfo("raw", longArrayOf(1, o))),
        )
        val opset = concat(str(1, ""), vi(2, 13))
        return concat(
            vi(1, 8), str(2, "CryptoBot-IHG"), str(3, "1.0"), msg(7, graph), msg(8, opset),
        )
    }

    fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }
}
