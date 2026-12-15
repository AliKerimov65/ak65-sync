package com.cryptobot.app.ui

import com.cryptobot.app.engine.Ihg3Governor
import com.cryptobot.app.engine.Ihg3Side
import com.cryptobot.app.engine.Ihg3State

internal fun ihg3GovernorText(governor: Ihg3Governor): String = when (governor) {
    Ihg3Governor.TREND_LONG -> "TREND_LONG · кампании только LONG · SHORT инвалидируется"
    Ihg3Governor.TREND_SHORT -> "TREND_SHORT · кампании только SHORT · LONG инвалидируется"
    Ihg3Governor.RANGE_CONFIRMED -> "RANGE_CONFIRMED · две стороны разрешены под gross/net cap"
    Ihg3Governor.TRANSITION -> "MIXED / TRANSITION · новых кампаний нет · это НЕ RANGE"
}

internal fun ihg3NearestText(state: Ihg3State, side: Ihg3Side, atr: Double): String {
    val distance = state.nearestEntryAtr(side, atr) ?: return "входов нет"
    val zone = when { distance <= 0.5 -> "БЛИЗКО"; distance <= 2.0 -> "РАБОЧАЯ"; else -> "ДАЛЕКО" }
    return "%.2f ATR · %s".format(distance, zone)
}

internal fun ihg3ProfitFactor(state: Ihg3State): Double {
    val profit = state.recentRounds.filter { it.netPnl > 0 }.sumOf { it.netPnl }
    val loss = -state.recentRounds.filter { it.netPnl < 0 }.sumOf { it.netPnl }
    return if (loss > 0) profit / loss else if (profit > 0) Double.POSITIVE_INFINITY else 0.0
}

internal fun ihg3ProfitFactorText(state: Ihg3State): String {
    val value = ihg3ProfitFactor(state)
    return when {
        state.recentRounds.isEmpty() -> "—"
        value.isInfinite() -> "∞"
        else -> "%.2f".format(value)
    }
}
