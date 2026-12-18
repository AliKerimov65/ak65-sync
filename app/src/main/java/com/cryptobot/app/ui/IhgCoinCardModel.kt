package com.cryptobot.app.ui

import com.cryptobot.app.engine.Ihg3Governor
import com.cryptobot.app.engine.Ihg3Side
import com.cryptobot.app.engine.Ihg3State

/** vc417 (п.3): порог предупреждения о стазисе (доля времени TRANSITION). */
internal const val IHG3_STASIS_WARN_RATIO = 0.30

/** Доля времени TRANSITION (стазис); пустая строка, если данных нет. */
internal fun ihg3StasisText(state: Ihg3State, nowMs: Long): String {
    if (state.stasisWindowStartMs <= 0L) return ""
    val pct = (state.stasisRatio(nowMs) * 100.0).toInt()
    if (pct <= 0) return ""
    return if (state.stasisRatio(nowMs) > IHG3_STASIS_WARN_RATIO) " · СТАЗИС $pct% ⚠"
    else " · стазис $pct%"
}

internal fun ihg3GovernorText(governor: Ihg3Governor): String = when (governor) {
    Ihg3Governor.TREND_LONG -> "TREND_LONG · LONG pullback grid разрешён · новые SHORT grid запрещены"
    Ihg3Governor.TREND_SHORT -> "TREND_SHORT · SHORT pullback grid разрешён · новые LONG grid запрещены"
    Ihg3Governor.RANGE_CONFIRMED -> "RANGE_CONFIRMED · LONG и SHORT grid разрешены · runner ждёт подтверждение тренда"
    Ihg3Governor.TRANSITION -> "TRANSITION · AdvisorGate не готов · новые grid-входы запрещены"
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
