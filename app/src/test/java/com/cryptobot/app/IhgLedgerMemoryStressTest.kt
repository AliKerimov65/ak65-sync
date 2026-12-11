package com.cryptobot.app

import com.cryptobot.app.engine.IhgEventLedger
import com.cryptobot.app.engine.IhgFeatureSnapshot
import com.cryptobot.app.engine.IhgLedgerEvent
import com.cryptobot.app.engine.IhgLedgerTypes
import com.cryptobot.app.engine.IhgLegSide
import com.cryptobot.app.engine.IhgNeuralSpec
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class IhgLedgerMemoryStressTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun legacyCrashVolumeStreamsAndDeduplicatesAfterRestart() {
        val dir = tmp.newFolder()
        val source = File(dir, "bot.jsonl")
        source.bufferedWriter().use { writer ->
            repeat(63_434) { i ->
                writer.write(event("large-$i", i.toLong()).toJson().toString())
                writer.newLine()
            }
        }
        val ledger = IhgEventLedger(dir, "bot", "BTCUSDT")
        assertTrue(ledger.contains("large-0"))
        assertTrue(ledger.contains("large-63433"))
        assertFalse(ledger.contains("not-present"))
        val jsonl = CountingAppendable()
        val text = CountingAppendable()
        ledger.writeJsonl(jsonl)
        ledger.writeText(text)
        assertEquals(63_434, jsonl.lines)
        assertEquals(126_869, text.lines)

        val recovered = IhgEventLedger(dir, "bot", "BTCUSDT")
        assertFalse(recovered.appendOnce(event("large-0", 0L)))
        assertTrue(recovered.appendOnce(event("after-restart", 63_434L)))
        val recoveredAgain = IhgEventLedger(dir, "bot", "BTCUSDT")
        assertTrue(recoveredAgain.contains("after-restart"))
        assertFalse(recoveredAgain.appendOnce(event("after-restart", 63_434L)))
    }

    private fun event(id: String, ts: Long): IhgLedgerEvent {
        val index = ts
        val type = when (index % 3) {
            0L -> IhgLedgerTypes.FEATURES
            1L -> IhgLedgerTypes.MODEL_OUTPUT
            else -> IhgLedgerTypes.DECISION
        }
        val payload = if (type == IhgLedgerTypes.FEATURES) {
            val feature = IhgFeatureSnapshot(
                id = "feature-$id", botId = "bot", symbol = "BTCUSDT", side = IhgLegSide.LONG,
                setup = "HEDGE_MAKER", createdMs = ts, candlesEndMs = ts, equity = 1_000.0,
                candleCount = 16,
                values = FloatArray(IhgNeuralSpec.FEATURES * IhgNeuralSpec.TIMES) {
                    ((it % 31) - 15) / 100.0f
                },
            )
            JSONObject().put("feature", feature.toJson()).put("schema", IhgNeuralSpec.SCHEMA)
                .put("candleCount", 16).put("side", "LONG").put("setup", "HEDGE_MAKER")
        } else if (type == IhgLedgerTypes.MODEL_OUTPUT) {
            JSONObject().put("pNet", 0.6).put("pFill", 0.5).put("netPerHour", 0.1)
                .put("adverse", 0.2)
        } else {
            JSONObject().put("verdict", "APPROVED").put("why", "stress")
        }
        return IhgLedgerEvent(
            eventId = id, botId = "bot", symbol = "BTCUSDT", tsMs = ts, type = type,
            decisionId = "decision-$id", featureSnapshotId = "feature-$id", payload = payload,
        )
    }

    private class CountingAppendable : Appendable {
        var chars = 0L
        var lines = 0L
        override fun append(csq: CharSequence?): Appendable {
            csq ?: return this
            chars += csq.length
            lines += csq.count { it == '\n' }
            return this
        }
        override fun append(csq: CharSequence?, start: Int, end: Int): Appendable =
            append(csq?.subSequence(start, end))
        override fun append(c: Char): Appendable {
            chars++
            if (c == '\n') lines++
            return this
        }
    }
}
