package com.cryptobot.app

import com.cryptobot.app.bybit.BybitApi
import com.cryptobot.app.bybit.BybitEnv
import com.cryptobot.app.data.ActaClosePending
import com.cryptobot.app.data.ActaConfig
import com.cryptobot.app.data.ActaCycleLedger
import com.cryptobot.app.data.ActaTradePlan
import com.cryptobot.app.data.Side
import com.cryptobot.app.engine.ActaBotEngine
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Live-учёт меняется только фактическими executions, а не ACK, тиком или чужим ордером. */
class ActaLiveAttributionTest {

    private val plan = ActaTradePlan(
        decisionId = "D1", cycleId = "B1", symbol = "BTCUSDT", dir = 1,
        module = "TREND", regime = "Тренд", score = 0.8, atrPct = 0.4,
        stopPct = 0.624, tp1Pct = 0.592, trailMult = 1.48,
        makerFeeRate = 0.0002, takerFeeRate = 0.00055, feeRatesLive = true,
        spreadPct = 0.01, costPct = 0.095, createdMs = 1_000L, expiresMs = 99_000L,
    )
    private val config = ActaConfig(id = "brain-1", symbol = "BTCUSDT", paperMode = false, plan = plan)

    private fun engine(snapshot: JSONObject? = null): ActaBotEngine {
        val e = ActaBotEngine(config, BybitApi("", "", BybitEnv.MAINNET)) {}
        snapshot?.let(e::restoreFrom)
        return e
    }

    private fun baseSnapshot(ledger: ActaCycleLedger? = null) = JSONObject()
        .put("plan", plan.toJson())
        .put("dayStartNet", 0.0)
        .put("grossProfitPos", 0.0)
        .put("grossWinSum", 0.0)
        .put("grossLossSum", 0.0)
        .put("realizedNet", ledger?.net ?: 0.0)
        .put("realizedGross", ledger?.realizedGross ?: 0.0)
        .put("feesTotal", ledger?.fees ?: 0.0)
        .put("fundingTotal", ledger?.funding ?: 0.0)
        .also { if (ledger != null) it.put("ledger", ledger.toJson()) }

    private fun pendingSnapshot(): JSONObject = baseSnapshot().put("pending", JSONObject()
        .put("side", "BUY").put("limitPrice", 100.0).put("qty", 2.0)
        .put("placedBarTs", 1_000L).put("placedMs", 1_000L).put("orderId", "order-entry")
        .put("stopPct", 0.624).put("tp1Pct", 0.592).put("targetPct", 1.5)
        .put("atrPctEntry", 0.4).put("atrAbsEntry", 0.4).put("module", "TREND")
        .put("regime", "Тренд").put("score", 0.8).put("cycleId", "B1")
        .put("taker", false).put("orderLinkId", "entry-link").put("executedQty", 0.0))

    private fun positionSnapshot(
        ledger: ActaCycleLedger,
        qty: Double,
        tp1Done: Boolean = false,
        closePending: ActaClosePending? = null,
    ): JSONObject = baseSnapshot(ledger)
        .put("pos", JSONObject()
            .put("side", ledger.side.name).put("qty", qty).put("qty0", ledger.entryQty)
            .put("entry", ledger.entryPrice).put("openTime", 1_000L).put("entryBarTs", 0L)
            .put("atrPctEntry", 0.4).put("atrAbsEntry", 0.4).put("stopPct", 0.624)
            .put("tp1Pct", 0.592).put("targetPct", 1.5).put("trailPct", 0.592)
            .put("peak", ledger.entryPrice).put("peakPct", 0.0).put("tp1Done", tp1Done)
            .put("module", "TREND").put("regime", "Тренд").put("score", 0.8)
            .put("entryMaker", true).put("feesPaid", ledger.fees).put("cycleId", "B1"))
        .also { if (closePending != null) it.put("closePending", closePending.toJson()) }

    private fun entryLedger() = ActaCycleLedger(
        decisionId = "D1", cycleId = "B1", symbol = "BTCUSDT", side = Side.BUY,
    ).recordEntry("entry-1", 2.0, 100.0, 0.04)

    private fun exec(
        id: String,
        link: String,
        side: Side,
        qty: Double,
        price: Double,
        fee: Double,
        ts: Long = 2_000L,
    ) = BybitApi.ExecutionInfo(
        orderId = "order-$id", orderLinkId = link, side = side, price = price,
        qty = qty, fee = fee, isMaker = false, execTimeMs = ts, execId = id,
    )

    @Test
    fun partialEntryIsNotAfillAndFinalEntryUsesActualVwapAndSignedFees() = runBlocking {
        val e = engine(pendingSnapshot())
        e.markPendingPartial(0.5)
        var snap = e.snapshotJson()
        assertEquals(0.5, snap.getJSONObject("pending").getDouble("executedQty"), 1e-12)
        assertFalse(snap.has("pos"))
        assertFalse(snap.has("ledger"))

        val first = exec("entry-a", "entry-link", Side.BUY, 1.0, 100.0, -0.01, 1_100L)
        e.confirmPendingLiveFills(listOf(first), actualQty = 2.0, now = 1_200L)
        assertTrue("объём fills не совпал с позицией — вход подтверждать нельзя", e.snapshotJson().has("pending"))

        val second = exec("entry-b", "entry-link", Side.BUY, 1.0, 102.0, 0.0204, 1_200L)
        e.confirmPendingLiveFills(listOf(first, second), actualQty = 2.0, now = 1_300L)
        snap = e.snapshotJson()
        val pos = snap.getJSONObject("pos")
        val ledger = ActaCycleLedger.fromJson(snap.getJSONObject("ledger"))!!
        assertEquals(101.0, pos.getDouble("entry"), 1e-12)
        assertEquals(1_100L, pos.getLong("openTime"))
        assertEquals(0.0104, ledger.entryFees, 1e-9)
        assertEquals(-0.0104, snap.getDouble("realizedNet"), 1e-9)
        assertEquals(0.0104, snap.getDouble("feesTotal"), 1e-9)
        assertTrue(ledger.trusted)
    }

    @Test
    fun liveTp1PartialFillsDoNotCloseCampaignAndMoveRemainderToCampaignBreakeven() = runBlocking {
        val cp = ActaClosePending("tp1-link", "TP1", 1.0, 1_500L, "TP1")
        val e = engine(positionSnapshot(entryLedger(), qty = 2.0, closePending = cp))
        var terminalCalls = 0
        var profitCalls = 0
        e.onCycleClosed = { _, _, _, _ -> terminalCalls++ }
        e.onProfitClose = { _, _ -> profitCalls++ }
        val a = exec("tp1-a", "tp1-link", Side.SELL, 0.4, 102.0, 0.00816, 2_000L)
        val b = exec("tp1-b", "tp1-link", Side.SELL, 0.6, 101.0, 0.01212, 2_100L)

        e.confirmCloseLiveFills(listOf(a), actualQty = 1.6, now = 2_000L)
        var snap = e.snapshotJson()
        assertEquals(1.6, snap.getJSONObject("pos").getDouble("qty"), 1e-12)
        assertEquals(0.4, snap.getJSONObject("closePending").getDouble("filledQty"), 1e-12)
        assertTrue(snap.getJSONObject("pos").getBoolean("tp1Done"))

        e.confirmCloseLiveFills(listOf(a, b), actualQty = 1.0, now = 2_100L)
        snap = e.snapshotJson()
        val pos = snap.getJSONObject("pos")
        val ledger = ActaCycleLedger.fromJson(snap.getJSONObject("ledger"))!!
        assertEquals(1.0, pos.getDouble("qty"), 1e-12)
        assertEquals(1.0, ledger.closedQty, 1e-12)
        assertEquals(1.0, ledger.tp1Qty, 1e-12)
        assertEquals(1.4, ledger.realizedGross, 1e-12)
        assertEquals(ledger.breakevenPct(1.0, e.takerFeeRate)!!, pos.getDouble("stopPct"), 1e-12)
        assertFalse(snap.has("closePending"))
        assertEquals(0, snap.getInt("deals"))
        assertEquals(0, terminalCalls)
        assertEquals(0, profitCalls)
    }

    @Test
    fun restartAfterTp1PreservesPlanFundingAndFullTerminalNet() = runBlocking {
        val tp1 = ActaClosePending("tp1-link", "TP1", 1.0, 1_500L, "TP1")
        val beforeRestart = engine(positionSnapshot(entryLedger(), 2.0, closePending = tp1))
        beforeRestart.confirmCloseLiveFills(
            listOf(exec("tp1-1", "tp1-link", Side.SELL, 1.0, 102.0, 0.0204)),
            actualQty = 1.0, now = 2_000L)
        beforeRestart.applyLiveFunding(listOf(
            Triple(2_000L, -0.10, "Buy"), Triple(2_000L, -0.10, "Buy")))
        val saved = beforeRestart.snapshotJson()
        assertEquals(-0.10, saved.getDouble("fundingTotal"), 1e-12)

        saved.put("closePending", ActaClosePending("full-link", "FULL", 1.0, 2_500L, "трейлинг|trail").toJson())
        val restored = engine(saved)
        val closed = mutableListOf<Triple<Double, String, Boolean>>()
        var profitCalls = 0
        restored.onCycleClosed = { net, reason, cid, trusted -> closed += Triple(net, cid, trusted) }
        restored.onProfitClose = { _, _ -> profitCalls++ }
        assertEquals(plan, ActaTradePlan.fromJson(restored.snapshotJson().getJSONObject("plan")))
        assertEquals(1.0, ActaCycleLedger.fromJson(restored.snapshotJson().getJSONObject("ledger"))!!.tp1Qty, 1e-12)

        restored.confirmCloseLiveFills(
            listOf(exec("full-1", "full-link", Side.SELL, 1.0, 101.0, 0.0505)),
            actualQty = 0.0, now = 3_000L)
        restored.confirmCloseLiveFills(emptyList(), actualQty = 0.0, now = 3_100L) // повторная сверка
        val snap = restored.snapshotJson()
        assertEquals(1, closed.size)
        assertEquals(2.7891, closed.single().first, 1e-9)
        assertEquals("B1", closed.single().second)
        assertTrue(closed.single().third)
        assertEquals(1, profitCalls)
        assertEquals(1, snap.getInt("deals"))
        assertEquals(1, snap.getInt("wins"))
        assertEquals(2.7891, snap.getDouble("grossWinSum"), 1e-9)
        assertTrue(snap.getJSONArray("dealJournal").getJSONObject(0).getBoolean("trusted"))
        assertFalse(snap.has("pos"))
    }

    @Test
    fun partialFullCloseDeduplicatesEarlierExecutions() = runBlocking {
        val cp = ActaClosePending("full-link", "FULL", 2.0, 1_500L, "стоп|stop")
        val e = engine(positionSnapshot(entryLedger(), 2.0, closePending = cp))
        val closed = mutableListOf<Double>()
        e.onCycleClosed = { net, _, _, _ -> closed += net }
        val a = exec("full-a", "full-link", Side.SELL, 0.75, 99.0, 0.037125, 2_000L)
        val b = exec("full-b", "full-link", Side.SELL, 1.25, 98.0, 0.06, 2_100L)

        e.confirmCloseLiveFills(listOf(a), actualQty = 1.25, now = 2_000L)
        assertTrue(closed.isEmpty())
        assertEquals(1.25, e.snapshotJson().getJSONObject("pos").getDouble("qty"), 1e-12)
        e.confirmCloseLiveFills(listOf(a, b), actualQty = 0.0, now = 2_100L)

        val snap = e.snapshotJson()
        val ledger = ActaCycleLedger.fromJson(snap.getJSONObject("ledger"))!!
        assertEquals(2.0, ledger.closedQty, 1e-12)
        assertEquals(-3.25, ledger.realizedGross, 1e-12)
        assertEquals(-3.387125, closed.single(), 1e-9)
        assertEquals(1, closed.size)
        assertEquals(1, snap.getInt("deals"))
    }

    @Test
    fun foreignOrUnconfirmedCloseFillDoesNotChangePositionOrLedger() = runBlocking {
        val cp = ActaClosePending("full-link", "FULL", 2.0, 1_500L, "стоп|stop")
        val e = engine(positionSnapshot(entryLedger(), 2.0, closePending = cp))
        val before = e.snapshotJson().getJSONObject("ledger").toString()
        e.confirmCloseLiveFills(
            listOf(exec("foreign", "other-link", Side.SELL, 2.0, 90.0, 0.1)),
            actualQty = 2.0, now = 2_000L)
        var snap = e.snapshotJson()
        assertEquals(before, snap.getJSONObject("ledger").toString())
        assertEquals(2.0, snap.getJSONObject("pos").getDouble("qty"), 1e-12)
        assertEquals(0, snap.getInt("deals"))
        e.releaseRejectedClosePending()
        snap = e.snapshotJson()
        assertFalse(snap.has("closePending"))
        assertEquals(2.0, snap.getJSONObject("pos").getDouble("qty"), 1e-12)
    }

    @Test
    fun externalCloseUsesExecutionPriceAndFullCampaignLoss() = runBlocking {
        val e = engine(positionSnapshot(entryLedger(), 2.0))
        val closed = mutableListOf<Double>()
        e.onCycleClosed = { net, _, _, _ -> closed += net }
        e.onExternalClose(
            listOf(exec("external", "manual", Side.SELL, 2.0, 93.0, 0.10)), now = 2_000L)
        val snap = e.snapshotJson()
        assertEquals(-14.14, closed.single(), 1e-9) // никакого последнего тика в расчёте нет
        assertEquals(1, snap.getInt("deals"))
        assertEquals(0, snap.getInt("wins"))
        assertEquals(14.14, snap.getDouble("grossLossSum"), 1e-9)
    }

    @Test
    fun profitableTp1DoesNotHideLosingWholeCampaign() = runBlocking {
        val afterTp1 = entryLedger().recordExit("tp1", 1.0, 102.0, 0.0204, isTp1 = true)
        val cp = ActaClosePending("full-link", "FULL", 1.0, 1_500L, "стоп|stop")
        val e = engine(positionSnapshot(afterTp1, 1.0, tp1Done = true, closePending = cp))
        var result: Pair<Double, Boolean>? = null
        e.onCycleClosed = { net, _, _, trusted -> result = net to trusted }
        e.confirmCloseLiveFills(
            listOf(exec("full", "full-link", Side.SELL, 1.0, 90.0, 0.045)), 0.0, 2_000L)
        val snap = e.snapshotJson()
        assertEquals(-8.1054, result!!.first, 1e-9)
        assertTrue(result!!.second)
        assertEquals(0, snap.getInt("wins"))
        assertEquals(8.1054, snap.getDouble("grossLossSum"), 1e-9)
    }

    @Test
    fun legacyPositionKeepsRecoveryButNeverTeachesBrain() = runBlocking {
        val legacy = positionSnapshot(entryLedger(), 2.0).also { it.remove("ledger") }
        val e = engine(legacy)
        var trustedResult: Boolean? = null
        var profitCalls = 0
        e.onCycleClosed = { _, _, _, trusted -> trustedResult = trusted }
        e.onProfitClose = { _, _ -> profitCalls++ }
        val restored = e.snapshotJson()
        assertNotNull(restored.getJSONObject("pos"))
        assertFalse(ActaCycleLedger.fromJson(restored.getJSONObject("ledger"))!!.trusted)

        e.onExternalClose(listOf(exec("legacy-exit", "manual", Side.SELL, 2.0, 102.0, 0.02)), 2_000L)
        val snap = e.snapshotJson()
        assertEquals(false, trustedResult)
        assertEquals(0, profitCalls)
        assertEquals(0, snap.getInt("wins"))
        assertEquals(0.0, snap.getDouble("grossWinSum"), 1e-12)
        assertEquals(0.0, snap.getDouble("grossLossSum"), 1e-12)
        assertFalse(snap.getJSONArray("dealJournal").getJSONObject(0).getBoolean("trusted"))
    }
}
