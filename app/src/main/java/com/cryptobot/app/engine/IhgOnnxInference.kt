package com.cryptobot.app.engine

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.FloatBuffer

/** Потокобезопасный ONNX Runtime inference. Модель неизменяема за время жизни объекта. */
class IhgOnnxInference(modelBytes: ByteArray) : AutoCloseable {
    private val environment: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val session: OrtSession = environment.createSession(modelBytes)
    @Volatile private var closed = false

    @Synchronized
    fun raw(input: Array<FloatArray>): FloatArray {
        check(!closed) { "ONNX session is closed" }
        require(input.size == IhgNeuralSpec.FEATURES && input.all { it.size == IhgNeuralSpec.TIMES })
        val flat = FloatArray(IhgNeuralSpec.FEATURES * IhgNeuralSpec.TIMES)
        for (f in input.indices) for (t in input[f].indices)
            flat[f * IhgNeuralSpec.TIMES + t] = input[f][t]
        val shape = longArrayOf(1, IhgNeuralSpec.FEATURES.toLong(), IhgNeuralSpec.TIMES.toLong())
        OnnxTensor.createTensor(environment, FloatBuffer.wrap(flat), shape).use { tensor ->
            session.run(mapOf("input" to tensor)).use { result ->
                val value = result.get(0).value
                return when (value) {
                    is Array<*> -> {
                        val first = value.firstOrNull()
                        if (first is FloatArray) first.clone()
                        else (value as Array<FloatArray>)[0].clone()
                    }
                    is FloatArray -> value.clone()
                    else -> error("Unexpected ONNX output ${value?.javaClass?.name}")
                }
            }
        }
    }

    fun output(snapshot: IhgFeatureSnapshot, weights: IhgTcnWeights): IhgModelOutput =
        ihgDecodeModelOutput(raw(snapshot.tensor()), weights.calibrationA.toDouble(),
            weights.calibrationB.toDouble(), snapshot.equity)

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        runCatching { session.close() }
        // close ждёт завершения raw на том же monitor; новый raw после закрытия запрещён.
        // OrtEnvironment — общий процессный singleton, его здесь не закрываем.
    }
}
