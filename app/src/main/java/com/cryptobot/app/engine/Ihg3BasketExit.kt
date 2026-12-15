package com.cryptobot.app.engine

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max

/** Единственный владелец выхода: one reduceOnly TP на агрегированную сторону. */
object Ihg3BasketExitManager {
    data class Target(
        val qty: Double,
        val avg: Double,
        val entryFees: Double,
        val fundingPnl: Double,
        val breakeven: Double,
        val takeProfit: Double,
        val conservativeNetAtTp: Double,
    )

    private fun roundUp(value: Double, quantum: Double): Double =
        if (quantum <= 0) value else ceil(value / quantum - 1e-10) * quantum

    private fun roundDown(value: Double, quantum: Double): Double =
        if (quantum <= 0) value else floor(value / quantum + 1e-10) * quantum

    /** Консервативный выход: taker fee + adverse slippage, хотя TP в SIM лимитный. */
    fun target(
        side: Ihg3Side,
        openLegs: List<Ihg3Leg>,
        fundingPnl: Double,
        tickSize: Double,
    ): Target? {
        val open = openLegs.filter { it.openPosition && it.qty > 0 && it.fillPrice > 0 }
        val qty = open.sumOf { it.qty }
        if (qty <= 0) return null
        val avg = open.sumOf { it.fillPrice * it.qty } / qty
        val entryFees = open.sumOf { it.entryFee }
        val notional = avg * qty
        // Положительная цель новой эпохи: 0.10% входного номинала, минимум 0.01 USDT.
        val desiredNet = max(0.01, notional * 0.001)
        val exitRate = IHG3_TAKER + SimFillModel.TAKER_SLIPPAGE_PCT / 100.0
        val rawBe: Double
        val rawTp: Double
        if (side == Ihg3Side.LONG) {
            rawBe = (notional + entryFees - fundingPnl) / (qty * (1.0 - exitRate))
            rawTp = (notional + entryFees - fundingPnl + desiredNet) / (qty * (1.0 - exitRate))
        } else {
            rawBe = (notional - entryFees + fundingPnl) / (qty * (1.0 + exitRate))
            rawTp = (notional - entryFees + fundingPnl - desiredNet) / (qty * (1.0 + exitRate))
        }
        val be = if (side == Ihg3Side.LONG) roundUp(rawBe, tickSize) else roundDown(rawBe, tickSize)
        val tp = if (side == Ihg3Side.LONG) roundUp(rawTp, tickSize) else roundDown(rawTp, tickSize)
        if (be <= 0 || tp <= 0) return null
        val conservativeExit = tp * qty * exitRate
        val gross = if (side == Ihg3Side.LONG) (tp - avg) * qty else (avg - tp) * qty
        val net = gross - entryFees + fundingPnl - conservativeExit
        return Target(qty, avg, entryFees, fundingPnl, be, tp, net)
    }
}
