package com.cryptobot.app.research

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.Locale
import kotlin.math.max

/** Единая запись закрытой кампании: runtime IHG и research Б1 приводятся к одному виду. */
data class LabTrade(
    val algorithm: String,
    val symbol: String,
    val side: String,
    val component: String,
    val cycleId: String,
    val openedMs: Long,
    val closedMs: Long,
    val grossPnl: Double,
    val netPnl: Double,
    val fees: Double,
    val funding: Double,
    val reason: String,
    val riskUsdt: Double,
    val mfeR: Double,
    val maeR: Double,
)

data class LabSummary(
    val algorithm: String,
    val symbol: String,
    val closed: Int,
    val wins: Int,
    val netPnl: Double,
    val grossPnl: Double,
    val fees: Double,
    val funding: Double,
    val profitFactor: Double?,
    val evR: Double?,
    val maxClosedDrawdown: Double,
    val avgMfeR: Double?,
    val avgMaeR: Double?,
    val reasons: Map<String, Int>,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("algorithm", algorithm); put("symbol", symbol); put("closed", closed); put("wins", wins)
        put("netPnl", netPnl); put("grossPnl", grossPnl); put("fees", fees); put("funding", funding)
        put("profitFactor", when {
            profitFactor == null -> JSONObject.NULL
            profitFactor.isInfinite() -> "Infinity"
            else -> profitFactor
        }); put("evR", evR ?: JSONObject.NULL)
        put("maxClosedDrawdown", maxClosedDrawdown)
        put("avgMfeR", avgMfeR ?: JSONObject.NULL); put("avgMaeR", avgMaeR ?: JSONObject.NULL)
        put("reasons", JSONObject(reasons))
    }
}

object ProfitabilityReport {
    fun summarize(algorithm: String, symbol: String, trades: List<LabTrade>): LabSummary {
        val ordered = trades.sortedBy { it.closedMs }
        val grossWin = ordered.filter { it.netPnl > 0 }.sumOf { it.netPnl }
        val grossLoss = -ordered.filter { it.netPnl < 0 }.sumOf { it.netPnl }
        var equity = 0.0
        var peak = 0.0
        var drawdown = 0.0
        ordered.forEach {
            equity += it.netPnl
            peak = max(peak, equity)
            drawdown = max(drawdown, peak - equity)
        }
        val withRisk = ordered.filter { it.riskUsdt > 0 }
        return LabSummary(
            algorithm = algorithm, symbol = symbol, closed = ordered.size,
            wins = ordered.count { it.netPnl > 0 }, netPnl = ordered.sumOf { it.netPnl },
            grossPnl = ordered.sumOf { it.grossPnl }, fees = ordered.sumOf { it.fees },
            funding = ordered.sumOf { it.funding },
            profitFactor = if (grossLoss > 0) grossWin / grossLoss else if (grossWin > 0) Double.POSITIVE_INFINITY else null,
            evR = withRisk.takeIf { it.isNotEmpty() }?.let { list -> list.sumOf { it.netPnl / it.riskUsdt } / list.size },
            maxClosedDrawdown = drawdown,
            avgMfeR = ordered.takeIf { it.isNotEmpty() }?.let { list -> list.sumOf { it.mfeR } / list.size },
            avgMaeR = ordered.takeIf { it.isNotEmpty() }?.let { list -> list.sumOf { it.maeR } / list.size },
            reasons = ordered.groupingBy { it.reason }.eachCount().toSortedMap(),
        )
    }

    fun tradeJson(t: LabTrade): JSONObject = JSONObject().apply {
        put("algorithm", t.algorithm); put("symbol", t.symbol); put("side", t.side)
        put("component", t.component); put("cycleId", t.cycleId)
        put("openedMs", t.openedMs); put("closedMs", t.closedMs)
        put("openedAt", if (t.openedMs > 0) Instant.ofEpochMilli(t.openedMs).toString() else "")
        put("closedAt", Instant.ofEpochMilli(t.closedMs).toString())
        put("grossPnl", t.grossPnl); put("netPnl", t.netPnl); put("fees", t.fees)
        put("funding", t.funding); put("reason", t.reason); put("riskUsdt", t.riskUsdt)
        put("mfeR", t.mfeR); put("maeR", t.maeR)
    }

    fun csv(trades: List<LabTrade>): String {
        val header = "algorithm,symbol,side,component,cycleId,openedAt,closedAt,grossPnl,netPnl,fees,funding,reason,riskUsdt,mfeR,maeR"
        fun esc(v: String) = "\"" + v.replace("\"", "\"\"") + "\""
        val rows = trades.sortedWith(compareBy<LabTrade> { it.algorithm }.thenBy { it.symbol }.thenBy { it.closedMs }).map {
            listOf(it.algorithm, it.symbol, it.side, it.component, it.cycleId,
                if (it.openedMs > 0) Instant.ofEpochMilli(it.openedMs).toString() else "",
                Instant.ofEpochMilli(it.closedMs).toString(),
                it.grossPnl.toString(), it.netPnl.toString(), it.fees.toString(), it.funding.toString(),
                esc(it.reason), it.riskUsdt.toString(), it.mfeR.toString(), it.maeR.toString())
                .joinToString(",")
        }
        return (listOf(header) + rows).joinToString("\n") + "\n"
    }

    fun markdown(summaries: List<LabSummary>, notes: List<String>): String {
        fun n(v: Double, digits: Int = 4) = String.format(Locale.US, "%+.${digits}f", v)
        fun opt(v: Double?, digits: Int = 3) = v?.let { String.format(Locale.US, "%.${digits}f", it) } ?: "—"
        val out = StringBuilder()
        out.append("# P0 Profitability Lab — базовый отчёт\n\n")
        out.append("Без оптимизации параметров. Это исследование SIM/replay, не доказательство LIVE-доходности.\n\n")
        out.append("| Алгоритм | Символ | n | Нетто | PF | EV(R) | MaxDD closed | Комиссии | Funding |\n")
        out.append("|---|---|---:|---:|---:|---:|---:|---:|---:|\n")
        summaries.forEach {
            out.append("| ${it.algorithm} | ${it.symbol} | ${it.closed} | ${n(it.netPnl)} | ${opt(it.profitFactor)} | ${opt(it.evR)} | ${String.format(Locale.US, "%.4f", it.maxClosedDrawdown)} | ${String.format(Locale.US, "%.4f", it.fees)} | ${String.format(Locale.US, "%.4f", it.funding)} |\n")
        }
        out.append("\n## Причины закрытия\n\n")
        summaries.filter { it.reasons.isNotEmpty() }.forEach { s ->
            out.append("- **${s.algorithm} ${s.symbol}**: ")
            out.append(s.reasons.entries.joinToString(", ") { "${it.key}=${it.value}" })
            out.append("\n")
        }
        out.append("\n## Допущения и ограничения\n\n")
        notes.forEach { out.append("- $it\n") }
        return out.toString()
    }
}
