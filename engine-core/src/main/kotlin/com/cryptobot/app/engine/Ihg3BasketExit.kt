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

    /**
     * Консервативный выход: taker fee + adverse slippage, хотя TP в SIM лимитный.
     * vc416 (IHG-4): σ-TP — дистанция от средней = max(b×ATR, 4×круговые издержки
     * в цене). Фиксированные 0.10% номинала убивали математику (RR 1:30).
     */
    fun target(
        side: Ihg3Side,
        openLegs: List<Ihg3Leg>,
        fundingPnl: Double,
        tickSize: Double,
        atr: Double = 0.0,
        tpAtrMult: Double = 0.5,
    ): Target? {
        val open = openLegs.filter { it.openPosition && it.qty > 0 && it.fillPrice > 0 }
        val qty = open.sumOf { it.qty }
        if (qty <= 0) return null
        val avg = open.sumOf { it.fillPrice * it.qty } / qty
        val entryFees = open.sumOf { it.entryFee }
        val notional = avg * qty
        val exitRate = IHG3_TAKER + SimFillModel.TAKER_SLIPPAGE_PCT / 100.0
        val costPct = IHG3_MAKER + IHG3_TAKER + SimFillModel.TAKER_SLIPPAGE_PCT / 100.0
        val sigmaDist = if (atr > 0.0 && tpAtrMult > 0.0)
            max(tpAtrMult * atr, 4.0 * costPct * avg) else 0.0
        // Положительная цель: σ-геометрия IHG-4; legacy-запас 0.10% номинала при atr=0.
        val desiredNet = if (sigmaDist > 0.0) {
            val raw = if (side == Ihg3Side.LONG)
                (avg + sigmaDist) * qty * (1.0 - exitRate) - notional - entryFees + fundingPnl
            else
                notional - entryFees + fundingPnl - (avg - sigmaDist) * qty * (1.0 + exitRate)
            max(0.01, raw)
        } else max(0.01, notional * 0.001)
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
