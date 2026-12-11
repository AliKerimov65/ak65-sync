package com.cryptobot.app

import com.cryptobot.app.engine.IhgEventLedger
import com.cryptobot.app.engine.IhgLedgerEvent
import com.cryptobot.app.engine.IhgLedgerTypes
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class IhgEventLedgerStreamingTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun streamingVariantsMatchCompatibilityExports() {
        val ledger = IhgEventLedger(tmp.newFolder(), "bot", "BTCUSDT")
        repeat(3) { i ->
            assertTrue(ledger.appendOnce(event("small-$i", i.toLong())))
        }

        val jsonl = StringBuilder()
        val text = StringBuilder()
        ledger.writeJsonl(jsonl)
        ledger.writeText(text)

        assertEquals(ledger.exportJsonl(), jsonl.toString())
        assertEquals(ledger.exportText(), text.toString())
    }

    @Test
    fun largeLedgerStreamsIntoDiscardingAppendable() {
        val dir = tmp.newFolder()
        val source = File(dir, "bot.jsonl")
        source.bufferedWriter().use { writer ->
            repeat(20_000) { i ->
                writer.write(event("large-$i", i.toLong()).toJson().toString())
                writer.newLine()
            }
        }
        val ledger = IhgEventLedger(dir, "bot", "BTCUSDT")
        val jsonl = CountingAppendable()
        val text = CountingAppendable()

        ledger.writeJsonl(jsonl)
        ledger.writeText(text)

        assertEquals(20_000, jsonl.lines)
        assertEquals(40_001, text.lines)
        assertTrue(jsonl.chars > 2_000_000)
        assertTrue(text.chars > 2_000_000)
    }

    private fun event(id: String, ts: Long) = IhgLedgerEvent(
        eventId = id,
        botId = "bot",
        symbol = "BTCUSDT",
        tsMs = ts,
        type = IhgLedgerTypes.DECISION,
        decisionId = "decision-$id",
        payload = JSONObject().put("verdict", "APPROVED").put("why", "streaming test"),
    )

    private class CountingAppendable : Appendable {
        var chars = 0L
        var lines = 0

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
