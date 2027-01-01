package com.cryptobot.app.research

import com.cryptobot.app.engine.Ihg3Config
import com.cryptobot.app.engine.Ihg3Engine
import com.cryptobot.app.engine.Ihg3Rules
import com.cryptobot.app.engine.Ihg3Snapshot
import com.cryptobot.app.engine.Ihg3State

class IhgReplayResult(
    val state: Ihg3State,
    val trades: List<LabTrade>,
)

/** Replay вызывает сам Ihg3Engine: отдельной копии grid/AdvisorGate/runner нет. */
fun replayIhg(
    symbol: String,
    history: ReplayHistory,
    rules: Ihg3Rules,
    spreadBps: Double,
    equity: Double,
    gridStyle: String = "LEGACY",
): IhgReplayResult {
    val config = Ihg3Config("lab-ihg-$symbol", symbol, paperEquityUsdt = equity, gridStyle = gridStyle).normalized()
    val engine = Ihg3Engine(config, rules)
    engine.start()
    val cursor = ReplayCursor(history)
    history.candles1m.indices.forEach { index ->
        val f = cursor.frame(index)
        val price = f.bar.close
        val spread = price * spreadBps / 10_000.0
        val snapshot = Ihg3Snapshot(
            botId = config.id, symbol = symbol, price = price, priceAtMs = f.nowMs,
            fundingRate8h = f.fundingRate, nextFundingMs = f.nextFundingMs,
            turnover24h = f.turnover24h, bid = price - spread / 2.0, ask = price + spread / 2.0,
            bookDepthUsdt = 2_000_000.0, bookAtMs = f.nowMs,
            candles1m = f.candles1m, candles15m = f.candles15m,
            candles1h = f.candles1h, candles4h = f.candles4h,
        )
        engine.onSnapshot(snapshot, f.nowMs)
    }
    val state = engine.state.value
    val trades = state.recentRounds.map { r ->
        LabTrade(
            algorithm = state.algorithm, symbol = symbol, side = r.side.name,
            component = r.component, cycleId = r.cycleId, openedMs = r.openedMs, closedMs = r.closedMs,
            grossPnl = r.grossPnl, netPnl = r.netPnl, fees = r.entryFees + r.exitFee,
            funding = r.fundingPnl, reason = r.reason, riskUsdt = r.riskUsdt,
            mfeR = if (r.riskUsdt > 0) r.mfeUsdt / r.riskUsdt else 0.0,
            maeR = if (r.riskUsdt > 0) r.maeUsdt / r.riskUsdt else 0.0,
        )
    }
    return IhgReplayResult(state, trades)
}
