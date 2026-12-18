package com.cryptobot.app.research

import com.cryptobot.app.data.Candle
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.time.Duration

data class FundingPoint(val atMs: Long, val rate: Double)

/** Публичная история MAINNET без ключей; ответы не смешиваются с testnet/demo. */
class HistoricalBybit {
    private val client = OkHttpClient.Builder()
        .connectTimeout(Duration.ofSeconds(15)).readTimeout(Duration.ofSeconds(25))
        .writeTimeout(Duration.ofSeconds(15)).build()

    private fun get(path: String, query: Map<String, String>): JSONObject {
        var last: Throwable? = null
        repeat(4) { attempt ->
            try {
                val builder = "https://api.bybit.com$path".toHttpUrl().newBuilder()
                query.forEach { (k, v) -> builder.addQueryParameter(k, v) }
                client.newCall(Request.Builder().url(builder.build()).build()).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (!response.isSuccessful) error("Bybit HTTP ${response.code}: ${body.take(240)}")
                    val root = JSONObject(body)
                    if (root.optInt("retCode", -1) != 0) error("Bybit ${root.optString("retMsg")}: ${body.take(240)}")
                    return root.getJSONObject("result")
                }
            } catch (t: Throwable) {
                last = t
                Thread.sleep(250L * (attempt + 1))
            }
        }
        throw last ?: IllegalStateException("Bybit request failed")
    }

    fun klines1m(symbol: String, startMs: Long, endMs: Long): List<Candle> {
        val all = linkedMapOf<Long, Candle>()
        var cursorEnd = endMs
        while (cursorEnd >= startMs) {
            val result = get("/v5/market/kline", mapOf(
                "category" to "linear", "symbol" to symbol, "interval" to "1",
                "start" to startMs.toString(), "end" to cursorEnd.toString(), "limit" to "1000",
            ))
            val list = result.getJSONArray("list")
            if (list.length() == 0) break
            var oldest = Long.MAX_VALUE
            for (i in 0 until list.length()) {
                val a = list.getJSONArray(i)
                val candle = Candle(a.getString(0).toLong(), a.getString(1).toDouble(),
                    a.getString(2).toDouble(), a.getString(3).toDouble(),
                    a.getString(4).toDouble(), a.getString(5).toDouble())
                if (candle.startTime in startMs..endMs) all[candle.startTime] = candle
                oldest = minOf(oldest, candle.startTime)
            }
            if (list.length() < 1000 || oldest <= startMs) break
            cursorEnd = oldest - 1L
            Thread.sleep(60)
        }
        return all.values.sortedBy { it.startTime }
    }

    fun funding(symbol: String, startMs: Long, endMs: Long): List<FundingPoint> {
        val all = linkedMapOf<Long, FundingPoint>()
        var cursorEnd = endMs
        while (cursorEnd >= startMs) {
            val result = get("/v5/market/funding/history", mapOf(
                "category" to "linear", "symbol" to symbol,
                "startTime" to startMs.toString(), "endTime" to cursorEnd.toString(), "limit" to "200",
            ))
            val list = result.getJSONArray("list")
            if (list.length() == 0) break
            var oldest = Long.MAX_VALUE
            for (i in 0 until list.length()) {
                val o = list.getJSONObject(i)
                val at = o.optString("fundingRateTimestamp").toLongOrNull() ?: continue
                val rate = o.optString("fundingRate").toDoubleOrNull() ?: continue
                if (at in startMs..endMs) all[at] = FundingPoint(at, rate)
                oldest = minOf(oldest, at)
            }
            if (list.length() < 200 || oldest <= startMs) break
            cursorEnd = oldest - 1L
            Thread.sleep(60)
        }
        return all.values.sortedBy { it.atMs }
    }
}

/** Полные агрегаты только из уже закрытых 1m; неполные окна не выдумываются. */
fun aggregateClosed(candles1m: List<Candle>, intervalMs: Long): List<Candle> {
    require(intervalMs >= 60_000L && intervalMs % 60_000L == 0L)
    val expected = (intervalMs / 60_000L).toInt()
    return candles1m.groupBy { it.startTime / intervalMs * intervalMs }.entries.mapNotNull { (start, bars) ->
        val complete = bars.sortedBy { it.startTime }
        if (complete.size != expected || complete.last().startTime != start + intervalMs - 60_000L) return@mapNotNull null
        Candle(start, complete.first().open, complete.maxOf { it.high }, complete.minOf { it.low },
            complete.last().close, complete.sumOf { it.volume })
    }.sortedBy { it.startTime }
}
