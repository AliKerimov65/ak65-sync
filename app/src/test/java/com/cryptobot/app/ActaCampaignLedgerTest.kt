package com.cryptobot.app

import com.cryptobot.app.data.ActaCycleLedger
import com.cryptobot.app.data.ActaTradePlan
import com.cryptobot.app.data.Side
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Регрессии полной экономики кампании: вход + TP1 + остаток + fees + funding. */
class ActaCampaignLedgerTest {

    private fun plan(dir: Int = 1) = ActaTradePlan(
        decisionId = "D1", cycleId = "B1", symbol = "BTCUSDT", dir = dir,
        module = "TREND", regime = "Тренд", score = 0.8, atrPct = 0.4,
        stopPct = 0.624, tp1Pct = 0.592, trailMult = 1.48,
        makerFeeRate = 0.0002, takerFeeRate = 0.00055, feeRatesLive = true,
        spreadPct = 0.01, costPct = 0.095, createdMs = 1_000L, expiresMs = 2_000L,
    )

    @Test
    fun fullNetIncludesEntryTp1RemainderFeesAndFundingExactlyOnce() {
        var l = ActaCycleLedger(decisionId = "D1", cycleId = "B1", symbol = "BTCUSDT", side = Side.BUY)
        l = l.recordEntry("entry-1", 2.0, 100.0, 0.04)
        l = l.recordEntry("entry-1", 2.0, 100.0, 0.04) // повторная доставка execution
        l = l.recordExit("tp1-1", 1.0, 102.0, 0.0204, isTp1 = true)
        l = l.recordFunding("live-2000", -0.10)
        l = l.recordFunding("live-2000", -0.10)
        l = l.recordExit("full-1", 1.0, 101.0, 0.0505, isTp1 = false)

        assertEquals(2.0, l.entryQty, 1e-12)
        assertEquals(0.04, l.entryFees, 1e-12)
        assertEquals(1.0, l.tp1Qty, 1e-12)
        assertEquals(1.9796, l.tp1Net, 1e-9)
        assertEquals(3.0, l.realizedGross, 1e-12)
        assertEquals(0.1109, l.fees, 1e-9)
        assertEquals(-0.10, l.funding, 1e-12)
        assertEquals(2.7891, l.net, 1e-9)
        assertEquals(2.0, l.closedQty, 1e-12)
    }

    @Test
    fun makerRebateKeepsItsNegativeSign() {
        var l = ActaCycleLedger(cycleId = "B1", symbol = "BTCUSDT", side = Side.BUY)
        l = l.recordEntry("entry-rebate", 1.0, 100.0, -0.02)
        l = l.recordExit("tp1-rebate", 0.5, 102.0, -0.01, isTp1 = true)
        l = l.recordExit("full-rebate", 0.5, 101.0, -0.01, isTp1 = false)

        assertEquals(-0.02, l.entryFees, 1e-12)
        assertEquals(-0.01, l.tp1Fees, 1e-12)
        assertEquals(-0.04, l.fees, 1e-12)
        assertEquals(1.54, l.net, 1e-12) // gross 1.5 − (−0.04)
        assertTrue(l.net > l.realizedGross)
    }

    @Test
    fun campaignBreakevenHasCorrectAdverseCoordinatesForLongAndShort() {
        for (side in listOf(Side.BUY, Side.SELL)) {
            var l = ActaCycleLedger(cycleId = "B1", symbol = "BTCUSDT", side = side)
            l = l.recordEntry("entry", 2.0, 100.0, 0.04)
            val tpPrice = if (side == Side.BUY) 102.0 else 98.0
            l = l.recordExit("tp1", 1.0, tpPrice, 0.0204, isTp1 = true)
            l = l.recordFunding("funding", -0.10)
            val stopPct = l.breakevenPct(1.0, 0.00055)!!
            val target = if (side == Side.BUY)
                100.0 * (1.0 - stopPct / 100.0)
            else
                100.0 * (1.0 + stopPct / 100.0)
            val remainingGross = if (side == Side.BUY) target - 100.0 else 100.0 - target
            val resultAtStop = l.net + remainingGross - target * 0.00055
            assertEquals("нулевой полный net на стопе для $side", 0.0, resultAtStop, 1e-9)
        }
    }

    @Test
    fun planAndLedgerRoundTripPreservesAttribution() {
        val p = plan(-1)
        assertEquals(p, ActaTradePlan.fromJson(JSONObject(p.toJson().toString())))
        assertNull(ActaTradePlan.fromJson(JSONObject(p.toJson().toString()).put("dir", 0)))

        val original = ActaCycleLedger(decisionId = "D1", cycleId = "B1", symbol = "BTCUSDT", side = Side.SELL)
            .recordEntry("e1", 1.0, 100.0, -0.02)
            .recordExit("x1", 0.5, 99.0, 0.01, isTp1 = true)
            .recordFunding("f1", 0.25)
            .copy(trusted = false)
        val restored = ActaCycleLedger.fromJson(JSONObject(original.toJson().toString()))!!
        assertEquals(original, restored)
        assertFalse(restored.trusted)
        assertEquals(listOf("e1"), restored.entryExecIds)
        assertEquals(listOf("x1"), restored.exitExecIds)
        assertEquals(listOf("f1"), restored.fundingIds)
    }

    @Test
    fun legacyLedgerWithoutTrustFlagIsNotTrusted() {
        val json = ActaCycleLedger(cycleId = "legacy", symbol = "BTCUSDT").toJson()
            .also { it.remove("trusted") }
        assertFalse(ActaCycleLedger.fromJson(json)!!.trusted)
    }
}
