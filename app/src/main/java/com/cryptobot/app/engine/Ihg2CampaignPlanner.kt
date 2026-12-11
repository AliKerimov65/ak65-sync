package com.cryptobot.app.engine

import kotlin.math.abs

/** Чистая сборка ревизии кампании из уже одобренных Entry Core решений.
 *  Не создаёт второй входной контур: уровни остаются теми же decisionId,
 *  которые далее независимо оценивают TCN и IhgRiskGovernor. */
object Ihg2CampaignPlanner {

    fun build(
        config: IhgConfig,
        st: Ihg2State,
        nowMs: Long,
        marketRevision: String,
        previous: Ihg2CampaignPlan?,
        decisions: List<Ihg2EntryDecision>,
        preferredPrimary: IhgLegSide? = null,
        why: String,
        reanchor: Boolean = false,
    ): Ihg2CampaignPlan? {
        if (decisions.isEmpty() || marketRevision.isBlank()) return null
        // Рыночная ревизия меняет содержимое плана, но не его идентичность.
        // Новый planId появляется только после сброса предыдущей кампании.
        val sameIdentity = previous != null
        val planId = if (sameIdentity) previous!!.planId
            else "${config.id}:P${st.campaignSeq + 1L}:$marketRevision"
        val revision = if (sameIdentity) {
            if (previous!!.decisions == decisions && previous.marketRevision == marketRevision)
                previous.revision else previous.revision + 1L
        } else 1L
        val created = if (sameIdentity) previous!!.createdMs else nowMs
        val primary = preferredPrimary?.takeIf { p -> decisions.any { it.side == p } }
            ?: decisions.groupBy { it.side }.maxByOrNull { (_, list) ->
                list.sumOf { it.expectedValueNet }
            }?.key
        val base = Ihg2CampaignPlan(
            planId = planId,
            revision = revision,
            marketRevision = marketRevision,
            createdMs = created,
            expiresAtMs = decisions.minOf { it.expiresAtMs },
            primary = primary,
            confidence = decisions.maxOf { it.probabilityCalibrated }.coerceIn(0.0, 1.0),
            decisions = decisions.sortedWith(compareBy({ it.side.name }, { it.limitPrice })),
            basketTpDistPct = 0.0,
            maxMarginUsdt = 0.0,
            maxLossUsdt = 0.0,
            stressLossUsdt = 0.0,
            exploration = decisions.any { it.exploration },
            expectedValueNet = decisions.sumOf { it.expectedValueNet },
            estimatedCosts = decisions.sumOf { it.estimatedCosts },
            why = why,
            lastReanchorMs = if (reanchor) nowMs else previous?.lastReanchorMs ?: 0L,
            reanchorCount = (previous?.reanchorCount ?: 0) + if (reanchor) 1 else 0,
        )
        return withRiskMetrics(base, primary, config.leverage)
    }

    /** R372 П6г (устав R373): частичные корзины сторон. Один забракованный
     *  TCN уровень НЕ хоронит всю сторону: в план попадают одобренные уровни
     *  в исходном порядке сетки (порядок задан планом: side, limitPrice).
     *  Внутристоронний all-or-nothing упразднён — он порождал вечный
     *  REQUOTE-пинг-понг без единого ордера (дефект Д2 аудита R371).
     *  Пустой итог — отзыв плана; забракованные уровни видны в why. */
    fun withApprovedSideBaskets(
        plan: Ihg2CampaignPlan,
        approved: List<Ihg2EntryDecision>,
        leverage: Int,
    ): Ihg2CampaignPlan? {
        val approvedById = approved.associateBy { it.decisionId }
        val ordered = plan.decisions.mapNotNull { approvedById[it.decisionId] }
        if (ordered.isEmpty()) return null
        // Ведущая сторона — по уцелевшему весу EV после фильтра TCN:
        // прежний primary сохраняется только если его сторона не проиграла
        // по суммарному EV (ничья — в пользу решения мозга).
        val evBySide = ordered.groupingBy { it.side }
            .fold(0.0) { acc, d -> acc + d.expectedValueNet }
        val leader = evBySide.maxByOrNull { it.value }?.key
        val primary = plan.primary?.takeIf { p ->
            val own = evBySide[p] ?: return@takeIf false
            own >= (evBySide[leader] ?: Double.NEGATIVE_INFINITY)
        } ?: leader
        return withRiskMetrics(plan.copy(decisions = ordered, primary = primary,
            expiresAtMs = ordered.minOf { it.expiresAtMs },
            exploration = ordered.any { it.exploration },
            expectedValueNet = ordered.sumOf { it.expectedValueNet },
            estimatedCosts = ordered.sumOf { it.estimatedCosts },
            confidence = ordered.maxOf { it.probabilityCalibrated }.coerceIn(0.0, 1.0)),
            primary, leverage)
    }

    private fun withRiskMetrics(
        plan: Ihg2CampaignPlan,
        primary: IhgLegSide?,
        leverage: Int,
    ): Ihg2CampaignPlan {
        val lev = maxOf(1, leverage).toDouble()
        val maxMargin = plan.decisions.sumOf { it.riskQty * it.limitPrice } / lev
        val maxLoss = plan.decisions.sumOf { d ->
            val dir = if (d.side == IhgLegSide.LONG) 1.0 else -1.0
            (dir * (d.limitPrice - d.invalidation) * d.riskQty).coerceAtLeast(0.0) +
                d.estimatedCosts.coerceAtLeast(0.0)
        }
        val side = plan.decisions.filter { it.side == primary }
        val tpDist = if (side.isNotEmpty()) {
            val qty = side.sumOf { it.riskQty }
            val avg = if (qty > 0.0) side.sumOf { it.riskQty * it.limitPrice } / qty else 0.0
            val target = side.first().target
            if (avg > 0.0 && target > 0.0) abs(target / avg - 1.0) * 100.0 else 0.0
        } else 0.0
        return plan.copy(
            basketTpDistPct = tpDist,
            maxMarginUsdt = maxMargin,
            maxLossUsdt = maxLoss,
            stressLossUsdt = maxLoss * 1.5,
        )
    }
}
