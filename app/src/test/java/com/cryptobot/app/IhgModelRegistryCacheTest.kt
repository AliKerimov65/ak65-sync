package com.cryptobot.app

import com.cryptobot.app.engine.IhgModelMeta
import com.cryptobot.app.engine.IhgModelRegistry
import com.cryptobot.app.engine.IhgTcnModel
import com.cryptobot.app.engine.IhgTcnWeights
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class IhgModelRegistryCacheTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `unchanged model is reused and save invalidates cache`() {
        val registry = IhgModelRegistry(tmp.newFolder())
        val model = IhgTcnModel(
            IhgTcnWeights.cold(),
            IhgModelMeta(
                version = "cache-test",
                status = "COLD_START",
                trained = false,
                validated = false,
                executionValidated = false,
                createdMs = 0L,
            ),
        )
        registry.save(model)

        val first = registry.load("cache-test")
        val second = registry.load("cache-test")
        assertSame(first, second)

        registry.save(model.copy(meta = model.meta.copy(status = "UPDATED")))
        val updated = registry.load("cache-test")
        assertNotSame(first, updated)
        assertEquals("UPDATED", updated.meta.status)
        assertSame(updated, registry.load("cache-test"))
    }
}
