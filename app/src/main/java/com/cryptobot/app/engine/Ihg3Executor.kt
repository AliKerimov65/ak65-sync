package com.cryptobot.app.engine

import com.cryptobot.app.bybit.BybitApi
import com.cryptobot.app.data.Side

/** LIVE-адаптер Bybit hedge. Менеджер не включает его до положительной SIM-приёмки. */
class Ihg3Executor(
    private val api: BybitApi,
    private val rules: Ihg3Rules,
) {
    suspend fun prepare(config: Ihg3Config) {
        check(api.switchToHedgeMode()) { "Bybit hedge mode not enabled" }
        api.setLeverage(config.symbol, config.leverage)
    }

    suspend fun placeEntry(config: Ihg3Config, leg: Ihg3Leg): String = api.placeLimitPostOnly(
        symbol = config.symbol, side = if (leg.side == Ihg3Side.LONG) Side.BUY else Side.SELL,
        qtyText = leg.qty.toPlainStringFixed(8), price = leg.limitPrice, tickSize = rules.tickSize,
        positionIdx = if (leg.side == Ihg3Side.LONG) 1 else 2, reduceOnly = false,
        orderLinkId = leg.clientOrderId,
    )

    /** Один reduceOnly TP на весь Q стороны. Вызов остаётся отключённым менеджером. */
    suspend fun placeBasketTakeProfit(config: Ihg3Config, state: Ihg3State, side: Ihg3Side): String = api.placeLimitPostOnly(
        symbol = config.symbol, side = if (side == Ihg3Side.LONG) Side.SELL else Side.BUY,
        qtyText = state.qty(side).toPlainStringFixed(8), price = state.takeProfit(side), tickSize = rules.tickSize,
        positionIdx = if (side == Ihg3Side.LONG) 1 else 2, reduceOnly = true,
        orderLinkId = "${config.id}-${side.name}-TP-v${state.tpVersion(side)}".take(36),
    )

    suspend fun closeBasketTaker(config: Ihg3Config, state: Ihg3State, side: Ihg3Side): String = api.placeMarketOrder(
        symbol = config.symbol, side = if (side == Ihg3Side.LONG) Side.SELL else Side.BUY,
        qtyText = state.qty(side).toPlainStringFixed(8), stopLoss = null, takeProfit = null,
        tickSize = rules.tickSize, positionIdx = if (side == Ihg3Side.LONG) 1 else 2,
        orderLinkId = "${config.id}-${side.name}-X".take(36), reduceOnly = true,
    )

    suspend fun cancel(orderId: String, symbol: String) {
        if (orderId.isNotBlank()) api.cancelOrder(symbol, orderId)
    }
}

private fun Double.toPlainStringFixed(maxDecimals: Int): String =
    java.math.BigDecimal.valueOf(this).stripTrailingZeros().setScale(maxDecimals.coerceAtMost(8),
        java.math.RoundingMode.DOWN).toPlainString().trimEnd('0').trimEnd('.').ifEmpty { "0" }
