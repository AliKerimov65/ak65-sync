package com.cryptobot.app.engine

import kotlin.math.abs

/** Чек-листы только запрещают/сжимают риск; вызываются и для плана, и для каждого fill. */
object Ihg3Risk {
    data class Verdict(
        val scenarioCode: Ihg3ScenarioCode,
        val blocks: List<String>,
        val storm: Boolean,
    ) {
        val scenario: String get() = Ihg3ScenarioLibrary.template(scenarioCode).title
        val allowed: Boolean get() = blocks.isEmpty()
    }

    fun evaluate(
        snapshot: Ihg3Snapshot,
        side: Ihg3Side,
        state: Ihg3State,
        config: Ihg3Config,
        atr: Double,
        nowMs: Long,
        candidateQty: Double = 0.0,
        candidatePrice: Double = 0.0,
        portfolioEquity: Double = 0.0,
        portfolioMargin: Double = 0.0,
        recovering: Boolean = false,
        forRunner: Boolean = false,
    ): Verdict {
        val blocks = mutableListOf<String>()
        val age = nowMs - snapshot.priceAtMs
        if (snapshot.price <= 0 || age !in 0..15_000L) blocks += "C12: цена протухла"
        val spreadPct = if (snapshot.bid > 0 && snapshot.ask > snapshot.bid)
            (snapshot.ask - snapshot.bid) / snapshot.price * 100.0 else 0.0
        val major = snapshot.symbol.startsWith("BTC") || snapshot.symbol.startsWith("ETH")
        val spreadLimit = if (major) 0.05 else 0.15
        if (snapshot.bookAtMs > 0 && spreadPct > spreadLimit) blocks += "C2: спред ${"%.3f".format(spreadPct)}%"
        if (snapshot.bookAtMs > 0 && nowMs - snapshot.bookAtMs > 90_000L) blocks += "C12: стакан протух"
        val candidateNotional = if (candidateQty > 0 && candidatePrice > 0) candidateQty * candidatePrice
            else state.equity * config.campaignRiskPct / 100.0 * config.leverage
        if (snapshot.bookDepthUsdt > 0 && snapshot.bookDepthUsdt < candidateNotional * 10.0)
            blocks += "C2: тонкий стакан"
        if (snapshot.turnover24h > 0 && snapshot.turnover24h < 1_000_000.0) blocks += "C2: тонкая лента"
        val atrPct = if (snapshot.price > 0) atr / snapshot.price else 0.0
        if (atrPct !in 0.0002..0.08) blocks += "C3: ATR вне коридора"
        val closed15 = Ihg3DirectionEngine.closed(snapshot.candles15m, 900_000L, nowMs)
        val climax = closed15.lastOrNull()?.let { c ->
            val volumes = closed15.dropLast(1).takeLast(20).map { it.volume }
            val vma = if (volumes.isEmpty()) 0.0 else volumes.average()
            abs(c.close - c.open) >= 2.5 * atr && vma > 0 && c.volume >= 4.0 * vma
        } ?: false
        val storm = climax || atrPct > 0.08 || nowMs < state.stormUntilMs
        if (storm) blocks += "C4/C7: шторм или климакс"
        if (!forRunner && nowMs < state.quarantineUntilMs) blocks += "C9: карантин после дизастера"
        val paysFunding = (side == Ihg3Side.LONG && snapshot.fundingRate8h > 0.001) ||
            (side == Ihg3Side.SHORT && snapshot.fundingRate8h < -0.001)
        val fundingWindow = snapshot.nextFundingMs > 0 && abs(snapshot.nextFundingMs - nowMs) <= 900_000L
        if (paysFunding && fundingWindow) blocks += "C5: платящая сторона у funding"
        val currentEquity = state.equity + state.floatingPnl
        val dayLoss = state.dayStartEquity - currentEquity
        if (state.dayStartEquity > 0 && dayLoss / state.dayStartEquity * 100.0 >= config.dailyLossPct)
            blocks += "дневной стоп"
        if (!Ihg3PositionGovernor.allows(state.governor, side)) blocks += "GOVERNOR: сторона запрещена режимом ${state.governor}"
        if (recovering) blocks += "RESTORE: первый снимок только сверяет риск, fills пропущены"

        // Перед КАЖДЫМ фактическим добором пересчитываются symbol gross/net и fleet margin.
        val longExposure = state.qty(Ihg3Side.LONG) * snapshot.price +
            if (side == Ihg3Side.LONG) candidateNotional else 0.0
        val shortExposure = state.qty(Ihg3Side.SHORT) * snapshot.price +
            if (side == Ihg3Side.SHORT) candidateNotional else 0.0
        val grossExposure = longExposure + shortExposure
        val netExposure = abs(longExposure - shortExposure)
        val projectedMargin = state.marginUsed + candidateNotional / config.leverage
        if (currentEquity > 0 && projectedMargin / currentEquity * 100.0 > config.symbolMarginPct + 1e-9)
            blocks += "потолок маржи/gross символа"
        if (currentEquity > 0 && netExposure / config.leverage / currentEquity * 100.0 > config.symbolMarginPct + 1e-9)
            blocks += "потолок net exposure"
        if (currentEquity > 0 && grossExposure <= 0 && candidateNotional <= 0) blocks += "C1: пустой номинал"
        if (portfolioEquity > 0 && portfolioMargin >= 0 &&
            (portfolioMargin + candidateNotional / config.leverage) / portfolioEquity * 100.0 > config.grossMarginPct + 1e-9)
            blocks += "потолок маржи флота"
        val scenarioCode = Ihg3ScenarioLibrary.select(snapshot, state, config, atr, nowMs, recovering)
        return Verdict(scenarioCode, blocks.distinct(), storm)
    }

    fun resolveCounterfactual(c: Ihg3Counterfactual, price: Double, nowMs: Long): Ihg3Counterfactual {
        if (c.resolvedMs > 0 || nowMs - c.createdMs < 3_600_000L) return c
        val move = if (c.side == Ihg3Side.LONG) price - c.entry else c.entry - price
        return c.copy(resolvedMs = nowMs, outcome = if (move >= c.step) "упущен потенциальный TP" else "блок сохранил от риска")
    }
}
