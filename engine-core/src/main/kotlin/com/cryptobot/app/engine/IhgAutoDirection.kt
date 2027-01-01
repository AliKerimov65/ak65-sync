package com.cryptobot.app.engine

import com.cryptobot.app.data.Candle

/** Целевой AUTO-режим и разрешение новых входов. Не выполняет торговых действий. */
data class IhgAutoDecision(
    val targetMode: String,
    val entriesAllowed: Boolean,
    val reason: String,
)

/** Детерминированный AUTO-контур IHG: согласие 1H/4H + валидный диапазон 15m. */
object IhgAutoDirection {
    fun decide(
        candles1h: List<Candle>,
        candles4h: List<Candle>,
        nowMs: Long,
        band: IhgFloatingGrid.Band?,
        price: Double,
    ): IhgAutoDecision {
        val direction = DirectionEngine.analyzeCandles(candles1h, candles4h, nowMs)
        if (direction == null || band == null || price <= 0)
            return IhgAutoDecision("NEUTRAL", false,
                "AUTO WAIT: недостаточно закрытых 1H/4H или диапазона 15m; новые входы запрещены")
        val inside = price >= band.lower && price <= band.upper
        return when (direction.dir) {
            1 -> if (direction.confirmed) IhgAutoDecision("LONG", true,
                "AUTO LONG: закрытые 1H и 4H выше EMA20; направление подтверждено двумя 1H")
            else IhgAutoDecision("NEUTRAL", false,
                "AUTO WAIT: бычье согласие 1H/4H ждёт подтверждения второго закрытого 1H")
            -1 -> if (direction.confirmed) IhgAutoDecision("SHORT", true,
                "AUTO SHORT: закрытые 1H и 4H ниже EMA20; направление подтверждено двумя 1H")
            else IhgAutoDecision("NEUTRAL", false,
                "AUTO WAIT: медвежье согласие 1H/4H ждёт подтверждения второго закрытого 1H")
            else -> if (inside) IhgAutoDecision("NEUTRAL", true,
                "AUTO NEUTRAL/RANGE: разнобой 1H/4H; цена внутри валидного диапазона 15m")
            else IhgAutoDecision("NEUTRAL", false,
                "AUTO WAIT: разнобой 1H/4H и цена вне диапазона 15m; новые входы запрещены")
        }
    }
}
