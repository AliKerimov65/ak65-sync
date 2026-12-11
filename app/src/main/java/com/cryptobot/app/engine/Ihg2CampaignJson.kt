package com.cryptobot.app.engine

import org.json.JSONArray
import org.json.JSONObject

/** Полный lineage EntryDecision/CampaignPlan. Все новые ключи читаются через
 *  opt*: legacy-снимок не получает автоматически принятый план. */
internal fun ihg2EntryDecisionToJson(d: Ihg2EntryDecision): JSONObject = JSONObject().apply {
    put("id", d.decisionId); put("side", d.side.name); put("regime", d.regime.name)
    put("setup", d.setup); put("trigger", d.trigger)
    put("zl", d.zoneLow); put("zh", d.zoneHigh); put("limit", d.limitPrice)
    put("tp", d.triggerPrice); put("inv", d.invalidation); put("target", d.target)
    put("qty", d.riskQty); put("exp", d.expiresAtMs); put("p", d.probabilityCalibrated)
    put("n", d.probabilitySamples); put("ev", d.expectedValueNet)
    put("cost", d.estimatedCosts); put("status", d.status.name); put("why", d.why)
    put("exploration", d.exploration); put("author", d.author)   // R363
}

internal fun ihg2EntryDecisionFromJson(o: JSONObject): Ihg2EntryDecision? = try {
    Ihg2EntryDecision(
        decisionId = o.getString("id"), side = IhgLegSide.valueOf(o.getString("side")),
        regime = Ihg2Regime.valueOf(o.getString("regime")),
        setup = o.getString("setup"), trigger = o.getString("trigger"),
        zoneLow = o.getDouble("zl"), zoneHigh = o.getDouble("zh"),
        limitPrice = o.getDouble("limit"), triggerPrice = o.getDouble("tp"),
        invalidation = o.getDouble("inv"), target = o.getDouble("target"),
        riskQty = o.getDouble("qty"), expiresAtMs = o.getLong("exp"),
        probabilityCalibrated = o.getDouble("p"), probabilitySamples = o.getInt("n"),
        expectedValueNet = o.getDouble("ev"), estimatedCosts = o.getDouble("cost"),
        status = Ihg2EntryStatus.valueOf(o.optString("status", Ihg2EntryStatus.APPROVED.name)),
        why = o.optString("why", ""), exploration = o.optBoolean("exploration", false),
        author = o.optString("author", "policy"),   // R363: legacy-паспорта — policy
    )
} catch (_: Exception) { null }

internal fun ihg2CampaignPlanToJson(p: Ihg2CampaignPlan): JSONObject = JSONObject().apply {
    put("id", p.planId); put("rev", p.revision); put("market", p.marketRevision)
    put("created", p.createdMs); put("expires", p.expiresAtMs)
    put("primary", p.primary?.name ?: ""); put("confidence", p.confidence)
    put("tpPct", p.basketTpDistPct); put("margin", p.maxMarginUsdt)
    put("loss", p.maxLossUsdt); put("stress", p.stressLossUsdt)
    put("exploration", p.exploration); put("ev", p.expectedValueNet)
    put("cost", p.estimatedCosts); put("why", p.why)
    put("lastReanchor", p.lastReanchorMs); put("reanchors", p.reanchorCount)
    put("decisions", JSONArray().apply { p.decisions.forEach { put(ihg2EntryDecisionToJson(it)) } })
}

internal fun ihg2CampaignPlanFromJson(o: JSONObject?): Ihg2CampaignPlan? {
    if (o == null) return null
    return try {
        val decisions = o.optJSONArray("decisions")?.let { arr ->
            (0 until arr.length()).mapNotNull { ihg2EntryDecisionFromJson(arr.getJSONObject(it)) }
        }.orEmpty()
        if (decisions.isEmpty()) return null
        Ihg2CampaignPlan(
            planId = o.getString("id"), revision = o.optLong("rev", 1L),
            marketRevision = o.getString("market"), createdMs = o.optLong("created", 0L),
            expiresAtMs = o.optLong("expires", 0L),
            primary = o.optString("primary", "").takeIf { it.isNotBlank() }
                ?.let { IhgLegSide.valueOf(it) },
            confidence = o.optDouble("confidence", 0.0), decisions = decisions,
            basketTpDistPct = o.optDouble("tpPct", 0.0),
            maxMarginUsdt = o.optDouble("margin", 0.0),
            maxLossUsdt = o.optDouble("loss", 0.0),
            stressLossUsdt = o.optDouble("stress", 0.0),
            exploration = o.optBoolean("exploration", false),
            expectedValueNet = o.optDouble("ev", 0.0),
            estimatedCosts = o.optDouble("cost", 0.0), why = o.optString("why", ""),
            lastReanchorMs = o.optLong("lastReanchor", 0L),
            reanchorCount = o.optInt("reanchors", 0).coerceAtLeast(0),
        )
    } catch (_: Exception) { null }
}
