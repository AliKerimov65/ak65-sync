package com.cryptobot.app.ui

import com.cryptobot.app.engine.Ihg3Direction
import com.cryptobot.app.engine.Ihg3Side
import com.cryptobot.app.engine.Ihg3State

internal fun ihg3DirectionText(direction: Ihg3Direction): String = when (direction) {
    Ihg3Direction.LONG -> "LONG · новые циклы только LONG"
    Ihg3Direction.SHORT -> "SHORT · новые циклы только SHORT"
    Ihg3Direction.MIXED -> "РАЗНОБОЙ · новых циклов нет"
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
