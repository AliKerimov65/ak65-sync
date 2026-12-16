package com.cryptobot.app.data

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

/** Единственный паспорт alpha-решения мозга. Движок исполняет его, а не ищет вторую сделку. */
data class ActaTradePlan(
    val decisionId: String,
    val cycleId: String,
    val symbol: String,
    val dir: Int,
    val module: String,
    val regime: String,
    val score: Double,
    val atrPct: Double,
    val stopPct: Double,
    val tp1Pct: Double,
    val trailMult: Double,
    val makerFeeRate: Double,
    val takerFeeRate: Double,
    val feeRatesLive: Boolean = false,
    val spreadPct: Double,
    val costPct: Double,
    val createdMs: Long,
    val expiresMs: Long,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("decisionId", decisionId).put("cycleId", cycleId).put("symbol", symbol)
        .put("dir", dir).put("module", module).put("regime", regime).put("score", score)
        .put("atrPct", atrPct).put("stopPct", stopPct).put("tp1Pct", tp1Pct)
        .put("trailMult", trailMult).put("makerFeeRate", makerFeeRate)
        .put("takerFeeRate", takerFeeRate).put("feeRatesLive", feeRatesLive)
        .put("spreadPct", spreadPct).put("costPct", costPct)
        .put("createdMs", createdMs).put("expiresMs", expiresMs)

    companion object {
        fun fromJson(o: JSONObject?): ActaTradePlan? {
            if (o == null) return null
            val decision = o.optString("decisionId")
            val cycle = o.optString("cycleId")
            val symbol = o.optString("symbol")
            val dir = o.optInt("dir")
            if (decision.isBlank() || cycle.isBlank() || symbol.isBlank() || dir !in intArrayOf(-1, 1)) return null
            return ActaTradePlan(decision, cycle, symbol, dir, o.optString("module", "TREND"),
                o.optString("regime"), o.optDouble("score"), o.optDouble("atrPct"),
                o.optDouble("stopPct"), o.optDouble("tp1Pct"), o.optDouble("trailMult", 1.48),
                o.optDouble("makerFeeRate"), o.optDouble("takerFeeRate"), o.optBoolean("feeRatesLive"),
                o.optDouble("spreadPct"), o.optDouble("costPct"), o.optLong("createdMs"), o.optLong("expiresMs"))
        }
    }
}

/**
 * Полная экономика одной кампании. funding имеет биржевой знак: получен >0, уплачен <0.
 * Исполнения дедуплицируются по execId; ACK ордера сюда не попадает.
 */
data class ActaCycleLedger(
    val decisionId: String = "",
    val cycleId: String = "",
    val symbol: String = "",
    val side: Side = Side.BUY,
    val entryQty: Double = 0.0,
    val entryNotional: Double = 0.0,
    val entryFees: Double = 0.0,
    val realizedGross: Double = 0.0,
    val exitFees: Double = 0.0,
    val funding: Double = 0.0,
    val tp1Gross: Double = 0.0,
    val tp1Fees: Double = 0.0,
    val tp1Qty: Double = 0.0,
    val closedQty: Double = 0.0,
    val trusted: Boolean = true,
    val entryExecIds: List<String> = emptyList(),
    val exitExecIds: List<String> = emptyList(),
    val fundingIds: List<String> = emptyList(),
) {
    val entryPrice: Double get() = if (entryQty > 0) entryNotional / entryQty else 0.0
    val fees: Double get() = entryFees + exitFees
    val net: Double get() = realizedGross - fees + funding
    val tp1Net: Double get() = tp1Gross - tp1Fees

    fun recordEntry(execId: String, qty: Double, price: Double, fee: Double): ActaCycleLedger {
        if (qty <= 0 || price <= 0 || (execId.isNotBlank() && execId in entryExecIds)) return this
        return copy(entryQty = entryQty + qty, entryNotional = entryNotional + qty * price,
            entryFees = entryFees + fee,
            entryExecIds = if (execId.isBlank()) entryExecIds else entryExecIds + execId)
    }

    fun recordExit(execId: String, qty: Double, price: Double, fee: Double, isTp1: Boolean): ActaCycleLedger {
        if (qty <= 0 || price <= 0 || entryPrice <= 0 || (execId.isNotBlank() && execId in exitExecIds)) return this
        val sign = if (side == Side.BUY) 1.0 else -1.0
        val gross = sign * (price - entryPrice) * qty
        return copy(realizedGross = realizedGross + gross, exitFees = exitFees + fee,
            tp1Gross = if (isTp1) tp1Gross + gross else tp1Gross,
            tp1Fees = if (isTp1) tp1Fees + fee else tp1Fees,
            tp1Qty = if (isTp1) tp1Qty + qty else tp1Qty,
            closedQty = closedQty + qty,
            exitExecIds = if (execId.isBlank()) exitExecIds else exitExecIds + execId)
    }

    fun recordFunding(id: String, amount: Double): ActaCycleLedger {
        if (id.isNotBlank() && id in fundingIds) return this
        return copy(funding = funding + amount,
            fundingIds = if (id.isBlank()) fundingIds else fundingIds + id)
    }

    /** Процент движения от средней цены входа, при котором полный net кампании равен нулю. */
    fun breakevenPct(remainingQty: Double, exitFeeRate: Double): Double? {
        val q = remainingQty
        val e = entryPrice
        if (q <= 0 || e <= 0 || abs(exitFeeRate) >= 0.2) return null
        val base = net // уже реализованная часть, включая входные комиссии и funding
        val target = if (side == Side.BUY)
            (e - base / q) / (1.0 - exitFeeRate)
        else
            (e + base / q) / (1.0 + exitFeeRate)
        if (target <= 0) return null
        return (if (side == Side.BUY) -1.0 else 1.0) * (target / e - 1.0) * 100.0
    }

    fun toJson(): JSONObject = JSONObject()
        .put("decisionId", decisionId).put("cycleId", cycleId).put("symbol", symbol)
        .put("side", side.name).put("entryQty", entryQty).put("entryNotional", entryNotional)
        .put("entryFees", entryFees).put("realizedGross", realizedGross).put("exitFees", exitFees)
        .put("funding", funding).put("tp1Gross", tp1Gross).put("tp1Fees", tp1Fees)
        .put("tp1Qty", tp1Qty).put("closedQty", closedQty).put("trusted", trusted)
        .put("entryExecIds", JSONArray(entryExecIds)).put("exitExecIds", JSONArray(exitExecIds))
        .put("fundingIds", JSONArray(fundingIds))

    companion object {
        fun fromJson(o: JSONObject?): ActaCycleLedger? {
            if (o == null) return null
            fun strings(key: String): List<String> {
                val a = o.optJSONArray(key) ?: return emptyList()
                return (0 until a.length()).mapNotNull { a.optString(it).takeIf(String::isNotBlank) }
            }
            return ActaCycleLedger(o.optString("decisionId"), o.optString("cycleId"), o.optString("symbol"),
                runCatching { Side.valueOf(o.optString("side", "BUY")) }.getOrDefault(Side.BUY),
                o.optDouble("entryQty"), o.optDouble("entryNotional"), o.optDouble("entryFees"),
                o.optDouble("realizedGross"), o.optDouble("exitFees"), o.optDouble("funding"),
                o.optDouble("tp1Gross"), o.optDouble("tp1Fees"), o.optDouble("tp1Qty"),
                o.optDouble("closedQty"), o.optBoolean("trusted", false),
                strings("entryExecIds"), strings("exitExecIds"), strings("fundingIds"))
        }
    }
}

/** Заявка на выход отправлена, но учёт меняется только по executions с тем же orderLinkId. */
data class ActaClosePending(
    val orderLinkId: String,
    val role: String,                 // TP1 / FULL
    val requestedQty: Double,
    val placedMs: Long,
    val reason: String,
    val filledQty: Double = 0.0,
    val awaitingFlat: Boolean = false,
) {
    val isTp1: Boolean get() = role == "TP1"
    fun toJson(): JSONObject = JSONObject().put("orderLinkId", orderLinkId).put("role", role)
        .put("requestedQty", requestedQty).put("placedMs", placedMs).put("reason", reason)
        .put("filledQty", filledQty).put("awaitingFlat", awaitingFlat)
    companion object {
        fun fromJson(o: JSONObject?): ActaClosePending? {
            if (o == null || o.optString("orderLinkId").isBlank()) return null
            return ActaClosePending(o.optString("orderLinkId"), o.optString("role", "FULL"),
                o.optDouble("requestedQty"), o.optLong("placedMs"), o.optString("reason"),
                o.optDouble("filledQty"), o.optBoolean("awaitingFlat"))
        }
    }
}
