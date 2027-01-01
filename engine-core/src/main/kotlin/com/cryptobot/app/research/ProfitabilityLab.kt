package com.cryptobot.app.research

import com.cryptobot.app.bybit.BybitApi
import com.cryptobot.app.bybit.BybitEnv
import com.cryptobot.app.capsule.B1PumpDumpLogic
import com.cryptobot.app.engine.IHG3_ALGORITHM
import com.cryptobot.app.engine.IHG3_GCX_ALGORITHM
import com.cryptobot.app.engine.Ihg3Rules
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant

/** CLI: java -cp cryptobot-headless.jar com.cryptobot.app.research.ProfitabilityLabKt [--days=14] */
fun main(args: Array<String>) = runBlocking {
    val options = args.mapNotNull {
        if (!it.startsWith("--") || !it.contains("=")) null else it.substring(2).split("=", limit = 2).let { p -> p[0] to p[1] }
    }.toMap()
    val days = options["days"]?.toIntOrNull()?.coerceIn(1, 60) ?: 14
    val endMs = options["end"]?.let { Instant.parse(it).toEpochMilli() }
        ?: (System.currentTimeMillis() / 60_000L * 60_000L - 1L)
    val startMs = endMs - days * 86_400_000L + 1L
    val symbols = (options["symbols"] ?: "BTCUSDT,ETHUSDT,SOLUSDT,DOGEUSDT,WIFUSDT")
        .split(',').map { it.trim().uppercase() }.filter { it.isNotBlank() }.distinct()
    require(symbols.isNotEmpty()) { "empty symbols" }
    val spreadBps = options["spread-bps"]?.toDoubleOrNull()?.coerceIn(0.0, 100.0) ?: 2.0
    val equity = options["equity"]?.toDoubleOrNull()?.takeIf { it > 0 } ?: 1000.0
    val styleOption = (options["ihg-style"] ?: "LEGACY").uppercase()
    val ihgStyles = when (styleOption) {
        "BOTH" -> listOf("LEGACY", "GCX")
        "GCX" -> listOf("GCX")
        else -> listOf("LEGACY")
    }
    val out = File(options["out"] ?: "build/reports/profitability").apply { mkdirs() }
    val api = HistoricalBybit()
    val instrumentApi = BybitApi("", "", BybitEnv.MAINNET)
    val trades = ArrayList<LabTrade>()
    val summaries = ArrayList<LabSummary>()
    val symbolReports = JSONArray()
    val finalStates = JSONObject()

    symbols.forEach { symbol ->
        println("P0 $symbol: MAINNET 1m ${Instant.ofEpochMilli(startMs)} → ${Instant.ofEpochMilli(endMs)}")
        val candles = api.klines1m(symbol, startMs, endMs)
        require(candles.isNotEmpty()) { "$symbol: no 1m history" }
        val funding = api.funding(symbol, startMs, endMs)
        val rules = instrumentApi.instrumentRules(symbol)
            ?: error("$symbol: no active instrument rules on MAINNET")
        val history = ReplayHistory(candles, funding)
        val ihgResults = ihgStyles.map { style ->
            style to replayIhg(symbol, history,
                Ihg3Rules(rules.tickSize, rules.qtyStep, rules.minOrderQty, rules.minNotionalValue), spreadBps, equity, style)
        }
        val b1 = replayB1(symbol, history,
            B1PumpDumpLogic.Rules(rules.tickSize, rules.minOrderQty, rules.maxMktOrderQty,
                rules.qtyStep, rules.minNotionalValue), spreadBps, equity, 0.5)
        ihgResults.forEach { (style, ihg) ->
            trades += ihg.trades
            summaries += ProfitabilityReport.summarize(if (ihgStyles.size > 1) "IHG_$style" else "IHG", symbol, ihg.trades)
        }
        trades += b1.trades
        summaries += ProfitabilityReport.summarize("B1", symbol, b1.trades)
        finalStates.put(symbol, JSONObject().apply {
            ihgResults.forEach { (style, ihg) ->
                put("ihg${style}RealizedPnl", ihg.state.realizedPnl); put("ihg${style}FloatingPnl", ihg.state.floatingPnl)
                put("ihg${style}OpenLegs", ihg.state.legs.count { it.openPosition })
                put("ihg${style}HedgeRounds", ihg.state.recentRounds.count { it.component == "HEDGE" })
            }
            put("b1OpenPositions", b1.openPositions)
        })
        symbolReports.put(JSONObject().apply {
            put("symbol", symbol); put("bars1m", candles.size); put("fundingPoints", funding.size)
            put("firstBar", Instant.ofEpochMilli(candles.first().startTime).toString())
            put("lastBar", Instant.ofEpochMilli(candles.last().startTime).toString())
            put("bars5m", history.candles5m.size); put("bars15m", history.candles15m.size)
            put("bars1h", history.candles1h.size); put("bars4h", history.candles4h.size)
            put("b1Funnel", JSONObject(b1.funnel))
        })
        val ihgText = ihgResults.joinToString(" · ") { (style, ihg) ->
            "$style n=${ihg.trades.size} net=${ihg.state.realizedPnl}" }
        println("P0 $symbol: $ihgText; B1 n=${b1.trades.size}; funnel=${b1.funnel}")
    }

    ihgStyles.forEach { style ->
        summaries += ProfitabilityReport.summarize(if (ihgStyles.size > 1) "IHG_$style" else "IHG", "ALL",
            trades.filter { it.algorithm == if (style == "GCX") IHG3_GCX_ALGORITHM else IHG3_ALGORITHM })
    }
    summaries += ProfitabilityReport.summarize("B1", "ALL", trades.filter { it.algorithm.startsWith("B1_") })
    val notes = listOf(
        "Источник: публичный Bybit V5 MAINNET, закрытые 1m и funding/history; testnet/demo не используются.",
        "Диапазон: ${Instant.ofEpochMilli(startMs)} — ${Instant.ofEpochMilli(endMs)}; символы: ${symbols.joinToString()}.",
        "IHG replay вызывает действующий Ihg3Engine в режиме ${ihgStyles.joinToString("+")}; обе ветки используют одинаковые бары и издержки. Б1 использует действующие B1PumpDumpLogic detect/confirmed/buildEntry/BE/Chandelier.",
        "Исторического стакана нет: bid/ask моделируются спредом $spreadBps bps, bookDepthUsdt=2000000 только для прохождения существующих risk-гейтов. Это не фактическая ликвидность.",
        "Б1 PositionManager в replay проходит по закрытым 1m, а не каждые 20 секунд. Внутрибарная последовательность OHLC неизвестна; результаты являются приближением, не tick-backtest.",
        "Каждый символ исследуется изолированно с equity=$equity USDT; портфельные слоты и корреляции не моделируются. ALL — сумма изолированных результатов, не доходность единого портфеля.",
        "Параметры не оптимизировались, walk-forward и out-of-sample отбор не выполнялись. Отчёт является базой P0, а не основанием для LIVE.",
    )
    val root = JSONObject().apply {
        put("schema", 1); put("generatedAt", Instant.now().toString())
        put("startMs", startMs); put("endMs", endMs)
        put("startAt", Instant.ofEpochMilli(startMs).toString()); put("endAt", Instant.ofEpochMilli(endMs).toString())
        put("spreadBps", spreadBps); put("equityPerSymbol", equity); put("ihgStyles", JSONArray(ihgStyles))
        put("notes", JSONArray(notes)); put("symbols", symbolReports)
        put("summaries", JSONArray().also { a -> summaries.forEach { a.put(it.toJson()) } })
        put("finalStates", finalStates)
        put("trades", JSONArray().also { a -> trades.forEach { a.put(ProfitabilityReport.tradeJson(it)) } })
    }
    File(out, "p0-report.json").writeText(root.toString(2))
    File(out, "p0-trades.csv").writeText(ProfitabilityReport.csv(trades))
    File(out, "p0-report.md").writeText(ProfitabilityReport.markdown(summaries, notes))
    println(ProfitabilityReport.markdown(summaries, notes))
    println("P0_REPORT_OK ${File(out, "p0-report.md").absolutePath}")
}
