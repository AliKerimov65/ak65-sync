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
    // Б2: защитная сверка last/mark/index, funding и изменение денежного OI.
    val markPrice: Double = 0.0,
    val indexPrice: Double = 0.0,
    val openInterestValue: Double = 0.0,
    val openInterest: Double = 0.0,
    val bid1Size: Double = 0.0,
    val ask1Size: Double = 0.0,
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

/** Общий компактный JSON свечей для серверного зеркала Б2. */
fun candlesToJson(items: List<Candle>): org.json.JSONArray =
    org.json.JSONArray().also { arr ->
        items.forEach { c ->
            arr.put(org.json.JSONArray().put(c.startTime).put(c.open).put(c.high)
                .put(c.low).put(c.close).put(c.volume))
        }
    }

fun candlesFromJson(arr: org.json.JSONArray?): List<Candle> {
    if (arr == null) return emptyList()
    return (0 until arr.length()).mapNotNull { i ->
        val a = arr.optJSONArray(i) ?: return@mapNotNull null
        if (a.length() < 6) return@mapNotNull null
        val values = (1..5).map { a.optDouble(it, Double.NaN) }
        if (values.any { !it.isFinite() }) return@mapNotNull null
        Candle(a.optLong(0), values[0], values[1], values[2], values[3], values[4])
    }
}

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
// Актуальный хедж-грид находится в engine/Ihg3Models.kt и engine/Ihg3Manager.kt.
// Старые ограниченные сетки и прежние модели удалены.
