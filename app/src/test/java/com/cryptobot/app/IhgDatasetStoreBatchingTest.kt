package com.cryptobot.app

import com.cryptobot.app.engine.IHG_DIRECTION_SHADOW
import com.cryptobot.app.engine.IhgDatasetStore
import com.cryptobot.app.engine.IhgFeatureSnapshot
import com.cryptobot.app.engine.IhgLearningSample
import com.cryptobot.app.engine.IhgLegSide
import com.cryptobot.app.engine.IhgNeuralSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class IhgDatasetStoreBatchingTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `rewrite flushes pending samples and preserves filled correction`() {
        val store = IhgDatasetStore(tmp.newFolder().resolve("dataset.jsonl"))
        assertTrue(store.appendOnce(sample("aux", fill = null)))
        assertTrue(store.appendOnce(sample("pending-fill", fill = 0.0)))

        assertEquals(2, store.all().size)
        assertTrue(store.markFilled("pending-fill"))
        assertEquals(1.0, store.get("pending-fill")!!.fillLabel!!, 0.0)

        val persisted = store.all().associateBy { it.sampleId }
        assertEquals(setOf("aux", "pending-fill"), persisted.keys)
        assertEquals(1.0, persisted["pending-fill"]!!.fillLabel!!, 0.0)
        store.close()
    }

    private fun sample(id: String, fill: Double?) = IhgLearningSample(
        sampleId = id,
        campaignKey = "direction:$id",
        decisionId = "decision-$id",
        symbol = "BTCUSDT",
        side = IhgLegSide.LONG,
        setup = IHG_DIRECTION_SHADOW,
        feature = feature(id),
        featureMs = 0L,
        closeMs = 0L,
        weight = 1.0,
        fillLabel = fill,
    )

    private fun feature(id: String) = IhgFeatureSnapshot(
        id = "feature-$id",
        botId = "bot",
        symbol = "BTCUSDT",
        side = IhgLegSide.LONG,
        setup = IHG_DIRECTION_SHADOW,
        createdMs = 0L,
        candlesEndMs = 0L,
        equity = 10_000.0,
        candleCount = 0,
        values = FloatArray(IhgNeuralSpec.FEATURES * IhgNeuralSpec.TIMES),
    )
}
