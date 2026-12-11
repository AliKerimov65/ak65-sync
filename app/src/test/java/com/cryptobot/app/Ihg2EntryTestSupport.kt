package com.cryptobot.app

import com.cryptobot.app.data.Candle
import com.cryptobot.app.engine.Ihg2Cmd
import com.cryptobot.app.engine.Ihg2Engine
import com.cryptobot.app.engine.Ihg2EntryDecision
import com.cryptobot.app.engine.Ihg2Regime
import com.cryptobot.app.engine.Ihg2State
import com.cryptobot.app.engine.IhgLegSide

/** Полный паспорт решения мозга для регрессий: ядро не обязано достраивать план. */
internal fun ihg2TestDecision(
    side: IhgLegSide,
    nowMs: Long,
    limitPrice: Double? = null,
    regime: Ihg2Regime = if (side == IhgLegSide.LONG) Ihg2Regime.TREND_UP else Ihg2Regime.TREND_DOWN,
    riskQty: Double = 1.0,
    ttlMs: Long = 60_000L,
    decisionId: String = "${side.name}-TEST-$nowMs",
    expectedValueNet: Double = 1.0,
    targetPrice: Double? = null,
    invalidationPrice: Double? = null,
): Ihg2EntryDecision {
    val isLong = side == IhgLegSide.LONG
    val limit = limitPrice ?: if (isLong) 99.0 else 101.0
    return Ihg2EntryDecision(
        decisionId = decisionId,
        side = side,
        regime = regime,
        setup = if (isLong) "BOS_RETEST" else "BOS_RETEST",
        trigger = "MICRO_BOS",
        zoneLow = limit - 0.5,
        zoneHigh = limit + 0.5,
        limitPrice = limit,
        triggerPrice = if (isLong) limit + 0.5 else limit - 0.5,
        invalidation = invalidationPrice ?: if (isLong) limit - 2.0 else limit + 2.0,
        target = targetPrice ?: if (isLong) limit + 4.0 else limit - 4.0,
        riskQty = riskQty,
        expiresAtMs = nowMs + ttlMs,
        probabilityCalibrated = 0.6,
        probabilitySamples = 8,
        expectedValueNet = expectedValueNet,
        estimatedCosts = 0.1,
        why = "тестовое полное решение мозга",
    )
}

internal fun ihg2Approve(
    engine: Ihg2Engine,
    decisions: List<Ihg2EntryDecision>,
    nowMs: Long,
) {
    val cmds = mutableListOf<Ihg2Cmd>()
    decisions.map { it.regime }.distinct().forEach {
        cmds += Ihg2Cmd.SetRegime(it, "тестовый режим мозга")
    }
    for (side in IhgLegSide.entries) {
        cmds += Ihg2Cmd.SetLadder(side, decisions.filter { it.side == side }, "тестовый план мозга")
    }
    engine.applyBrain(cmds, nowMs)
}


/** Закрытые бары с настоящей RANGE-границей и sweep/reclaim на последнем баре.
 *  Не сигнал «в угоду тесту»: решение всё равно обязано пройти EV и риск-рельсы. */
internal fun ihg2RangeState(
    nowMs: Long,
    side: IhgLegSide = IhgLegSide.LONG,
): Ihg2State {
    val isLong = side == IhgLegSide.LONG
    val fast = (0 until 36).map { i ->
        when (i) {
            10 -> Candle(nowMs - (35 - i) * 60_000L, 100.1, 100.2, 99.0, 100.0, 100.0)
            20 -> Candle(nowMs - (35 - i) * 60_000L, 99.9, 101.0, 99.8, 100.0, 100.0)
            35 -> if (isLong)
                Candle(nowMs, 99.0, 99.3, 98.9, 99.2, 120.0)
            else
                Candle(nowMs, 101.0, 101.1, 100.7, 100.8, 120.0)
            else -> Candle(nowMs - (35 - i) * 60_000L,
                100.0, 100.2, 99.8, 100.0, 100.0)
        }
    }
    return Ihg2State(id = "entry-fixture", equity0 = 10_000.0,
        adx = 15.0, atrPct = 1.0, lastPrice = if (isLong) 99.2 else 100.8,
        fastCandles = fast, htfCandles = fast.take(30))
}
