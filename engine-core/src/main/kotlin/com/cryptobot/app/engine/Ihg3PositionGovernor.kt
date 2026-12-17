package com.cryptobot.app.engine

/** AdvisorGate разрешает стороны; открытый риск закрывается только ценой/временем, не сменой балла. */
object Ihg3PositionGovernor {
    fun resolve(snapshot: Ihg3Snapshot, nowMs: Long): Ihg3Governor {
        val closed1h = Ihg3DirectionEngine.closed(snapshot.candles1h, 3_600_000L, nowMs)
        return when (AdvisorSignalEngine.evaluate(closed1h).direction) {
            Ihg3Direction.LONG -> Ihg3Governor.TREND_LONG
            Ihg3Direction.SHORT -> Ihg3Governor.TREND_SHORT
            Ihg3Direction.MIXED -> if (closed1h.size >= 60) Ihg3Governor.RANGE_CONFIRMED else Ihg3Governor.TRANSITION
        }
    }

    fun allows(governor: Ihg3Governor, side: Ihg3Side): Boolean = when (governor) {
        Ihg3Governor.TREND_LONG -> side == Ihg3Side.LONG
        Ihg3Governor.TREND_SHORT -> side == Ihg3Side.SHORT
        Ihg3Governor.RANGE_CONFIRMED -> true
        Ihg3Governor.TRANSITION -> false
    }

    /** Индикатор запрещает новые входы, но не является самостоятельным стоп-сигналом. */
    fun invalidates(governor: Ihg3Governor, side: Ihg3Side): Boolean = false
}
