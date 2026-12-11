package com.cryptobot.app.engine

/** Независимый deterministic risk governor. Не использует вероятности модели. */
data class IhgRiskInput(
    val liveMode: Boolean,
    val modelValidated: Boolean,
    val equity: Double,
    val dailyNetPnl: Double,
    val dailyLossPct: Double,
    val campaignNet: Double,
    val campaignLossLimitPct: Double,
    val usedMargin: Double,
    val availableMargin: Double,
    val marginCapPct: Double,
    val featureAgeMs: Long,
    val candleCount: Int,
    val s7Shield: Boolean,
)

data class IhgRiskVerdict(val allowed: Boolean, val why: String, val maxLegMul: Double) {
    companion object {
        fun reject(why: String) = IhgRiskVerdict(false, why, 0.0)
    }
}

object IhgRiskGovernor {
    const val COLD_START_LEG_CAP = 0.25
    const val MAX_FEATURE_AGE_MS = 20_000L

    fun entry(input: IhgRiskInput): IhgRiskVerdict {
        if (!input.equity.isFinite() || input.equity <= 0.0) return IhgRiskVerdict.reject("риск: неизвестно эквити")
        if (input.liveMode && !input.modelValidated) return IhgRiskVerdict.reject("риск LIVE: модель не прошла валидацию")
        if (input.s7Shield) return IhgRiskVerdict.reject("риск: активен щит S7")
        if (input.featureAgeMs < 0L || input.featureAgeMs > MAX_FEATURE_AGE_MS)
            return IhgRiskVerdict.reject("риск: признаки устарели")
        if (input.candleCount < 4) return IhgRiskVerdict.reject("риск: недостаточно прошлых баров")
        val equity = input.equity
        if (input.dailyNetPnl <= -equity * input.dailyLossPct.coerceIn(1.0, 25.0) / 100.0)
            return IhgRiskVerdict.reject("риск: дневной лимит потерь")
        if (input.campaignNet <= -equity * input.campaignLossLimitPct.coerceIn(1.0, 25.0) / 100.0)
            return IhgRiskVerdict.reject("риск: лимит потерь кампании")
        val cap = input.marginCapPct.coerceIn(1.0, 100.0)
        if (input.usedMargin >= equity * cap / 100.0)
            return IhgRiskVerdict.reject("риск: исчерпан лимит маржи")
        if (input.availableMargin > 0.0 && input.availableMargin < 5.0)
            return IhgRiskVerdict.reject("риск: свободной маржи меньше минимального ордера")
        return IhgRiskVerdict(true, "риск: допущено", if (input.modelValidated) 1.0 else COLD_START_LEG_CAP)
    }

    fun hardPause(input: IhgRiskInput): String? {
        val equity = input.equity.takeIf { it.isFinite() && it > 0.0 } ?: return "риск: неизвестно эквити"
        if (input.dailyNetPnl <= -equity * input.dailyLossPct.coerceIn(1.0, 25.0) / 100.0)
            return "независимый риск: дневной лимит потерь"
        if (input.campaignNet <= -equity * input.campaignLossLimitPct.coerceIn(1.0, 25.0) / 100.0)
            return "независимый риск: лимит потерь кампании"
        return null
    }

    /** Последний фильтр перед Engine. Safety-exit команды не блокируются. */
    fun enforce(commands: List<Ihg2Cmd>, input: IhgRiskInput): List<Ihg2Cmd> {
        val pauseWhy = hardPause(input)
        if (pauseWhy == null) return commands
        return commands.map { cmd -> when (cmd) {
            is Ihg2Cmd.SetLadder -> cmd.copy(decisions = emptyList(), why = pauseWhy)
            is Ihg2Cmd.SetCampaignPlan -> cmd.copy(plan = null,
                phase = Ihg2CampaignPhase.PROTECT,
                nextAction = "независимый риск-стоп активен; новые входы запрещены",
                why = pauseWhy)
            else -> cmd
        } } + listOf(
            Ihg2Cmd.PauseSide(IhgLegSide.LONG, true, pauseWhy, renew = true),
            Ihg2Cmd.PauseSide(IhgLegSide.SHORT, true, pauseWhy, renew = true),
        )
    }
}
