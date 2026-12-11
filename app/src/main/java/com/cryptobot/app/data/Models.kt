package com.cryptobot.app.data

enum class Side { BUY, SELL, NONE }

data class Ticker(
    val symbol: String,
    val lastPrice: Double,
    val price24hPcnt: Double,   // доля, 0.05 = +5%
    val volume24h: Double,
    val turnover24h: Double,
    val highPrice24h: Double,
    val lowPrice24h: Double,
    val fundingRate: Double = 0.0,
    val nextFundingTime: Long = 0L,   // мс epoch; 0 — неизвестно
    // R92 («Оценка монеты»/«Спасатель»): лучшие bid/ask тикера — спред рынка
    val bid1Price: Double = 0.0,
    val ask1Price: Double = 0.0,
) {
    /** Спред стакана, % от середины (0 — нет данных). */
    val spreadPct: Double
        get() = if (bid1Price > 0 && ask1Price > bid1Price) {
            val mid = (bid1Price + ask1Price) / 2.0
            if (mid > 0) (ask1Price - bid1Price) / mid * 100.0 else 0.0
        } else 0.0
}

data class Candle(
    val startTime: Long,
    val open: Double,
    val high: Double,
    val low: Double,
    val close: Double,
    val volume: Double,
)

data class PositionInfo(
    val symbol: String,
    val side: Side,
    val size: Double,
    val entryPrice: Double,
    val unrealisedPnl: Double,
    val leverage: Double,
    val liqPrice: Double = 0.0,   // v4.27: цена ликвидации позиции Bybit (информационно)
    // R71: биржевая защита позиции — сверка связи TP/SL с Bybit (сканер трёх блоков, R86)
    val stopLoss: Double = 0.0,   // биржевой SL позиции (0 — не установлен)
    val takeProfit: Double = 0.0, // биржевой TP позиции (0 — не установлен)
    val trailingStop: Double = 0.0, // дистанция нативного трейлинг-стопа (0 — нет)
    val markPrice: Double = 0.0,  // mark price позиции
    // R92 («Спасатель»): время открытия позиции (мс epoch; 0 — неизвестно) — расчёт накопленного фандинга
    val createdTime: Long = 0L,
)

// ============================== GRID BOT ==============================
// v4.27.0: классический грид-бот (ограниченная сетка) полностью заменён на
// Infinity Hedge Grid (IHG) по ТЗ — см. engine/IhgModels.kt, engine/IhgEngine.kt,
// engine/IhgBotManager.kt. Старые модели удалены.
