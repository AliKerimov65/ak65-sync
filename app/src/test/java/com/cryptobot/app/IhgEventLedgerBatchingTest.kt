package com.cryptobot.app

import com.cryptobot.app.engine.IhgEventLedger
import com.cryptobot.app.engine.IhgLedgerEvent
import com.cryptobot.app.engine.IhgLedgerTypes
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class IhgEventLedgerBatchingTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `pending telemetry is visible to readers and close`() {
        val dir = tmp.newFolder()
        val ledger = IhgEventLedger(dir, "bot", "BTCUSDT")
        repeat(3) { i ->
            assertTrue(ledger.appendOnce(event("d-$i", IhgLedgerTypes.DECISION, "decision-$i")))
        }
        assertTrue(ledger.appendOnce(event("f-1", IhgLedgerTypes.FEATURES, "decision-x", "feature-1")))
        assertTrue(ledger.appendOnce(event("f-2", IhgLedgerTypes.FEATURES, "decision-x", "feature-2")))

        val exported = ledger.exportJsonl()
        assertEquals(5, exported.lines().count { it.isNotBlank() })
        assertEquals("feature-2", ledger.latestFeatureForDecision("decision-x")!!.featureSnapshotId)
        assertEquals("feature-1", ledger.featureForDecision("decision-x", "feature-1")!!.featureSnapshotId)

        ledger.close()
        val persisted = dir.resolve("bot.jsonl").readLines().filter { it.isNotBlank() }
        assertEquals(5, persisted.size)
    }

    private fun event(
        id: String,
        type: String,
        decisionId: String,
        featureId: String = "",
    ) = IhgLedgerEvent(
        eventId = id,
        botId = "bot",
        symbol = "BTCUSDT",
        tsMs = 1L,
        type = type,
        decisionId = decisionId,
        featureSnapshotId = featureId,
        payload = JSONObject(),
    )
}
