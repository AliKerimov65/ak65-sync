package com.cryptobot.app.engine

import kotlin.math.abs

/** Встроенная база знаний: 14 исполняемых шаблонов, а не справочный текст. */
object Ihg3ScenarioLibrary {
    data class Template(
        val code: Ihg3ScenarioCode,
        val title: String,
        val checklist: List<String>,
    )

    val templates = listOf(
        Template(Ihg3ScenarioCode.TREND_LONG, "TREND_LONG", listOf("1h/4h согласованы LONG", "только LONG-доборы", "SHORT инвалидируется без lock")),
        Template(Ihg3ScenarioCode.TREND_SHORT, "TREND_SHORT", listOf("1h/4h согласованы SHORT", "только SHORT-доборы", "LONG инвалидируется без lock")),
        Template(Ihg3ScenarioCode.RANGE_CONFIRMED, "RANGE_CONFIRMED", listOf("диапазон измерен на закрытых 15м", "две стороны только у границ", "gross/net cap перед каждым добором")),
        Template(Ihg3ScenarioCode.TRANSITION, "MIXED / TRANSITION", listOf("согласия или структуры нет", "новые кампании запрещены", "открытый риск защищается")),
        Template(Ihg3ScenarioCode.LONG_TO_SHORT, "LONG→SHORT FLIP", listOf("снять LONG pending", "закрыть LONG taker adverse", "SHORT только по подтверждённому режиму")),
        Template(Ihg3ScenarioCode.SHORT_TO_LONG, "SHORT→LONG FLIP", listOf("снять SHORT pending", "закрыть SHORT taker adverse", "LONG только по подтверждённому режиму")),
        Template(Ihg3ScenarioCode.STORM_CLIMAX, "STORM / CLIMAX", listOf("ATR или климакс вне коридора", "отменить новые доборы", "карантин важнее активности")),
        Template(Ihg3ScenarioCode.THIN_LIQUIDITY, "THIN_LIQUIDITY", listOf("спред/глубина/оборот проверены", "тонкий рынок запрещает вход", "не догонять цену")),
        Template(Ihg3ScenarioCode.FUNDING_EXTREME, "FUNDING_EXTREME", listOf("платящая сторона определена", "окно funding 15 минут", "funding входит в all-in BE")),
        Template(Ihg3ScenarioCode.GAP_DISASTER, "GAP / DISASTER", listOf("защита исполняется до fills", "сначала отмена pending", "taker close противоположной стороной")),
        Template(Ihg3ScenarioCode.RESTORE_RECOVERY, "RESTORE / RECOVERY", listOf("не достраивать сделки по одному ticker", "пересчитать basket TP версией", "сохранить fills/qty/fees")),
        Template(Ihg3ScenarioCode.STAGNATION_TIMEOUT, "STAGNATION / TIMEOUT", listOf("возраст корзины проверен", "timeout закрывает всю сторону", "новый цикл только после пересчёта риска")),
        Template(Ihg3ScenarioCode.EXPOSURE_HEDGE_LIMIT, "EXPOSURE / HEDGE_LIMIT", listOf("gross и net рассчитаны", "маржа проверена перед добором", "равный убыточный lock запрещён")),
        Template(Ihg3ScenarioCode.ORDER_REJECTION, "POSTONLY / ORDER_REJECTION", listOf("ошибка ордера видна оператору", "не считать rejection исполнением", "версионный cancel/replace TP")),
    )
    private val byCode = templates.associateBy { it.code }

    fun template(code: Ihg3ScenarioCode): Template = byCode.getValue(code)

    fun select(
        snapshot: Ihg3Snapshot,
        state: Ihg3State,
        config: Ihg3Config,
        atr: Double,
        nowMs: Long,
        recovering: Boolean = false,
    ): Ihg3ScenarioCode {
        val openLong = state.qty(Ihg3Side.LONG) > 0
        val openShort = state.qty(Ihg3Side.SHORT) > 0
        val disasterLong = openLong && state.disasterL > 0 && snapshot.price <= state.disasterL
        val disasterShort = openShort && state.disasterS > 0 && snapshot.price >= state.disasterS
        val atrPct = if (snapshot.price > 0) atr / snapshot.price else 0.0
        val closed15 = Ihg3DirectionEngine.closed(snapshot.candles15m, 900_000L, nowMs)
        val climax = closed15.lastOrNull()?.let { c ->
            val volumes = closed15.dropLast(1).takeLast(20).map { it.volume }
            val vma = if (volumes.isEmpty()) 0.0 else volumes.average()
            abs(c.close - c.open) >= 2.5 * atr && vma > 0 && c.volume >= 4.0 * vma
        } ?: false
        val legNotional = state.equity * config.legEquityPct / 100.0 * config.leverage
        val thin = (snapshot.bookDepthUsdt > 0 && snapshot.bookDepthUsdt < legNotional * 10.0) ||
            (snapshot.turnover24h > 0 && snapshot.turnover24h < 1_000_000.0)
        val paysFunding = (openLong && snapshot.fundingRate8h > 0.001) ||
            (openShort && snapshot.fundingRate8h < -0.001)
        val fundingWindow = snapshot.nextFundingMs > 0 && abs(snapshot.nextFundingMs - nowMs) <= 900_000L
        val started = maxOf(state.cycleStartedL, state.cycleStartedS)
        val nearTimeout = started > 0 && nowMs - started >= (config.maxCycleHours - 1).coerceAtLeast(0) * 3_600_000L
        val equity = (state.equity + state.floatingPnl).coerceAtLeast(0.01)
        val nearExposure = state.marginUsed / equity * 100.0 >= config.symbolMarginPct * 0.8
        return when {
            recovering -> Ihg3ScenarioCode.RESTORE_RECOVERY
            state.tickError.contains("reject", true) || state.tickError.contains("postonly", true) -> Ihg3ScenarioCode.ORDER_REJECTION
            disasterLong || disasterShort -> Ihg3ScenarioCode.GAP_DISASTER
            state.governor == Ihg3Governor.TREND_SHORT && openLong -> Ihg3ScenarioCode.LONG_TO_SHORT
            state.governor == Ihg3Governor.TREND_LONG && openShort -> Ihg3ScenarioCode.SHORT_TO_LONG
            climax || atrPct > 0.08 || nowMs < state.stormUntilMs -> Ihg3ScenarioCode.STORM_CLIMAX
            thin -> Ihg3ScenarioCode.THIN_LIQUIDITY
            paysFunding && fundingWindow -> Ihg3ScenarioCode.FUNDING_EXTREME
            nearExposure && (openLong || openShort) -> Ihg3ScenarioCode.EXPOSURE_HEDGE_LIMIT
            nearTimeout -> Ihg3ScenarioCode.STAGNATION_TIMEOUT
            state.governor == Ihg3Governor.TREND_LONG -> Ihg3ScenarioCode.TREND_LONG
            state.governor == Ihg3Governor.TREND_SHORT -> Ihg3ScenarioCode.TREND_SHORT
            state.governor == Ihg3Governor.RANGE_CONFIRMED -> Ihg3ScenarioCode.RANGE_CONFIRMED
            else -> Ihg3ScenarioCode.TRANSITION
        }
    }
}
