package com.cryptobot.app.engine

import kotlin.math.abs

/** Предрасчёт полной сетки до выставления заявок. Hedge не уменьшает этот консервативный worst-case. */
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

    const val COST_RESERVE_SHARE = 0.10

    data class Plan(
        val legMargin: Double,
        val baseQty: Double,
        val riskLong: Double,
        val riskShort: Double,
        val budgetLong: Double,
        val budgetShort: Double,
        val allowedLong: Set<Int>,
        val allowedShort: Set<Int>,
        val note: String,
    )

    fun levels(config: Ihg3Config, lower: Double, upper: Double): List<Double> =
        IhgFloatingGrid.levels(lower, upper, config.levels, config.gridSpacing)

    fun plan(
        config: Ihg3Config,
        lower: Double,
        upper: Double,
        disasterL: Double,
        disasterS: Double,
        marketPrice: Double,
        rules: Ihg3Rules,
        sizeMultiplier: Double = 1.0,
    ): Plan {
        val levels = levels(config, lower, upper)
        if (levels.size != config.levels + 1 || disasterL <= 0 || disasterS <= 0) return Plan(
            0.0, 0.0, 0.0, 0.0, 0.0, 0.0, emptySet(), emptySet(), "RISK: диапазон недоступен")
        val longLevels = levels.indices.filter { it + 1 in levels.indices }.toSet()
        val shortLevels = levels.indices.filter { it - 1 in levels.indices }.toSet()
        val multiplier = sizeMultiplier.coerceIn(1.0, 10.0)
        val margin = (config.marginPerLegUsdt.takeIf { it > 0 }
            ?: config.paperEquityUsdt / (2.0 * config.levels.coerceAtLeast(1))) * multiplier
        val baseQty = config.baseQtyPerLeg.coerceAtLeast(0.0) * multiplier

        fun qty(price: Double, scale: Double): Double = if (baseQty > 0)
            Ihg3Grid.roundDown(baseQty * scale, rules.qtyStep)
        else Ihg3Grid.roundDown(margin * scale * config.leverage / price, rules.qtyStep)

        fun risk(side: Ihg3Side, selected: Set<Int>, scale: Double): Double = selected.sumOf { index ->
            val limit = levels[index]
            val initialTaker = config.gridStyle == "GCX" &&
                ((side == Ihg3Side.LONG && limit >= marketPrice) || (side == Ihg3Side.SHORT && limit <= marketPrice))
            val entry = if (initialTaker) SimFillModel.takerFill(side == Ihg3Side.LONG, marketPrice).price else limit
            val q = qty(limit, scale)
            if (q <= 0) 0.0 else positionRisk(side, entry, q,
                if (side == Ihg3Side.LONG) disasterL else disasterS, entryTaker = initialTaker)
        }
        val budgetLong = risk(Ihg3Side.LONG, longLevels, 1.0)
        val budgetShort = risk(Ihg3Side.SHORT, shortLevels, 1.0)
        val worst = maxOf(budgetLong, budgetShort)

        if (config.autoRiskSizing) {
            var scale = 1.0
            if (worst > config.maxLossUsdt) {
                var low = 0.0
                var high = 1.0
                repeat(24) {
                    val middle = (low + high) / 2.0
                    val candidate = maxOf(risk(Ihg3Side.LONG, longLevels, middle),
                        risk(Ihg3Side.SHORT, shortLevels, middle))
                    if (candidate <= config.maxLossUsdt) low = middle else high = middle
                }
                scale = low
            }
            val long = risk(Ihg3Side.LONG, longLevels, scale)
            val short = risk(Ihg3Side.SHORT, shortLevels, scale)
            val actualMargin = margin * scale
            val actualBase = baseQty * scale
            val validScale = scale > 0 && levels.any { price ->
                val q = qty(price, scale)
                q >= rules.minQty && price * q >= rules.minNotional
            }
            val allowed = validScale
            val note = when {
                !allowed -> "RISK: maxLoss недостижим даже минимальным ордером Bybit; новые входы запрещены"
                scale < 0.999999 -> "AUTO-RISK: нога уменьшена до ${"%.4f".format(scale * 100)}% · worst-case ≤ maxLoss"
                else -> "AUTO-RISK: полная сетка LONG/SHORT вписывается в maxLoss с учётом издержек"
            }
            return Plan(actualMargin, actualBase, long, short, budgetLong, budgetShort,
                if (allowed) longLevels else emptySet(), if (allowed) shortLevels else emptySet(), note)
        }

        val allowedLong = mutableSetOf<Int>()
        val allowedShort = mutableSetOf<Int>()
        longLevels.sortedBy { abs(levels[it] - marketPrice) }.forEach { index ->
            val candidate = allowedLong + index
            if (risk(Ihg3Side.LONG, candidate, 1.0) <= config.maxLossUsdt) allowedLong += index
        }
        shortLevels.sortedBy { abs(levels[it] - marketPrice) }.forEach { index ->
            val candidate = allowedShort + index
            if (risk(Ihg3Side.SHORT, candidate, 1.0) <= config.maxLossUsdt) allowedShort += index
        }
        val long = risk(Ihg3Side.LONG, allowedLong, 1.0)
        val short = risk(Ihg3Side.SHORT, allowedShort, 1.0)
        val rejected = (longLevels.size - allowedLong.size) + (shortLevels.size - allowedShort.size)
        return Plan(margin, baseQty, long, short, budgetLong, budgetShort, allowedLong, allowedShort,
            if (rejected > 0) "MANUAL-RISK: ближайшие уровни сохранены, избыточных заявок отклонено $rejected; maxLoss не изменён"
            else "MANUAL-RISK: все уровни вписываются в maxLoss с учётом издержек")
    }

    /** Убыток позиции до защитного выхода + maker вход + taker/slippage выход + 10% резерва издержек. */
    fun positionRisk(side: Ihg3Side, entry: Double, qty: Double, stop: Double, entryTaker: Boolean = false): Double {
        if (entry <= 0 || qty <= 0 || stop <= 0) return 0.0
        val exit = SimFillModel.takerFill(side == Ihg3Side.SHORT, stop).price
        val gross = (if (side == Ihg3Side.LONG) exit - entry else entry - exit) * qty
        val entryFee = entry * qty * (if (entryTaker) IHG3_TAKER else IHG3_MAKER)
        val exitFee = exit * qty * IHG3_TAKER
        return (-(gross - entryFee - exitFee) + (entryFee + exitFee) * COST_RESERVE_SHARE).coerceAtLeast(0.0)
    }

    /** Консервативный риск открытых и resting ног одной стороны перед новым fill. */
    fun projectedRisk(state: Ihg3State, side: Ihg3Side): Double {
        val stop = if (side == Ihg3Side.LONG) state.disasterL else state.disasterS
        return state.legs.filter { !it.isLock && it.side == side && (it.openPosition || it.activeEntry) }.sumOf {
            positionRisk(side, if (it.openPosition) it.fillPrice else it.limitPrice, it.qty, stop, it.gcxInitial)
        }
    }
}
