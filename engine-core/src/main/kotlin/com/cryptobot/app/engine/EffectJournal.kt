package com.cryptobot.app.engine

import com.cryptobot.app.engine.OrderEffectAnalyzer.Finding
import com.cryptobot.app.engine.OrderEffectAnalyzer.Severity
import com.cryptobot.app.engine.OrderEffectAnalyzer.Summary
import org.json.JSONArray
import org.json.JSONObject

/**
 * R50 (указание пользователя: «журнал анализа алгоритма расширить до суток —
 * результаты каждого часа сохранять сутки»): суточный журнал почасовых итогов
 * анализа эффективности. Раньше хранилась только ПОСЛЕДНЯЯ часовая сводка —
 * картина суток терялась, «плачевные» часы было не отличить от случайных.
 *
 * Модель: список часовых сводок [Summary], чистка по TTL 24 ч от конца окна
 * (windowEndMs > now − 24ч) + жёсткий кап [MAX_HOURS] записей; чистка и при
 * добавлении новой сводки, и при загрузке из хранилища (устройство могло
 * спать). Чистая JVM-логика — юнит-тестируема без Android.
 *
 * Агрегат суток [rollup24] считается по ЧЕСТНЫМ валовым суммам (grossWin/
 * grossLoss добавлены в Summary в R50): PF суток = Σприбыль / Σубыток, а не
 * среднее часовых PF — иначе часы без убытков (PF=∞) взвешивались бы неверно.
 */
object EffectJournal {

    const val JOURNAL_TTL_MS = 86_400_000L          // сутки
    const val MAX_HOURS = 24                        // по записи на час

    /** Чистка журнала: только сводки за последние 24 ч, не более 24 записей. */
    fun prune(list: List<Summary>, nowMs: Long): List<Summary> =
        list.filter { it.windowEndMs > nowMs - JOURNAL_TTL_MS }.takeLast(MAX_HOURS)

    /** Добавление свежей часовой сводки с чисткой (хронология по windowEndMs). */
    fun appended(list: List<Summary>, s: Summary, nowMs: Long): List<Summary> =
        prune((list + s).sortedBy { it.windowEndMs }, nowMs)

    /** Суточный агрегат журнала; null — данных за сутки нет. */
    data class Rollup24(
        val hours: Int,               // часов с записями (включая пустые окна)
        val opened: Int,
        val closed: Int,
        val wins: Int,
        val losses: Int,
        val netPnl: Double,
        val grossWin: Double,
        val grossLoss: Double,        // положительная величина
        val failCount: Int,
        val warnCount: Int,
        val profitFactor: Double?,    // null = закрытых нет; +∞ = убытков не было
        val winRate: Double,          // % (0 при closed = 0)
        val expectancyUsdt: Double,   // нетто на закрытый ордер
    )

    fun rollup24(list: List<Summary>, nowMs: Long): Rollup24? {
        val j = prune(list, nowMs)
        if (j.isEmpty()) return null
        val opened = j.sumOf { it.opened }
        val closed = j.sumOf { it.closed }
        val wins = j.sumOf { it.wins }
        val gw = j.sumOf { it.grossWinUsdt }
        val gl = j.sumOf { it.grossLossUsdt }
        return Rollup24(
            hours = j.size, opened = opened, closed = closed,
            wins = wins, losses = closed - wins,
            netPnl = j.sumOf { it.netPnl }, grossWin = gw, grossLoss = gl,
            failCount = j.sumOf { it.failCount }, warnCount = j.sumOf { it.warnCount },
            profitFactor = when {
                closed == 0 -> null
                gl > 0 -> gw / gl
                else -> Double.POSITIVE_INFINITY
            },
            winRate = if (closed > 0) wins * 100.0 / closed else 0.0,
            expectancyUsdt = if (closed > 0) j.sumOf { it.netPnl } / closed else 0.0,
        )
    }

    // ═══════════════ СЕРИАЛИЗАЦИЯ (единый layout с Prefs.effect_summary) ═══

    fun toJson(s: Summary): JSONObject {
        val top = JSONArray()
        s.topFindings.forEach { f -> top.put(findingToJson(f)) }
        return JSONObject().apply {
            put("ws", s.windowStartMs); put("we", s.windowEndMs)
            put("opened", s.opened); put("closed", s.closed)
            put("wins", s.wins); put("losses", s.losses)
            put("netPnl", s.netPnl)
            put("failCount", s.failCount); put("warnCount", s.warnCount)
            put("verdict", s.verdict); put("top", top)
            put("scratches", s.scratches); put("profitFactor", s.profitFactor)
            put("expectancyUsdt", s.expectancyUsdt); put("feesUsdt", s.feesUsdt)
            put("avgLifetimeMin", s.avgLifetimeMin)
            put("slClosed", s.slClosed); put("timeClosed", s.timeClosed)
            put("trailClosed", s.trailClosed); put("tp3Closed", s.tp3Closed)
            put("liqClosed", s.liqClosed)
            put("reachedTp1", s.reachedTp1); put("reachedTp2", s.reachedTp2)
            put("reachedTp3", s.reachedTp3)
            put("avgMfePct", s.avgMfePct); put("avgMaePct", s.avgMaePct)
            // R50: валовые суммы для честного PF суточного агрегата
            put("grossWinUsdt", s.grossWinUsdt); put("grossLossUsdt", s.grossLossUsdt)
            put("missedEntries", s.missedEntries)   // R98 (Ж-3)
        }
    }

    fun fromJson(o: JSONObject): Summary {
        val topArr = o.optJSONArray("top")
        val top = if (topArr != null) (0 until topArr.length()).map { i ->
            findingFromJson(topArr.getJSONObject(i))
        } else emptyList()
        return Summary(
            windowStartMs = o.getLong("ws"), windowEndMs = o.getLong("we"),
            opened = o.optInt("opened"), closed = o.optInt("closed"),
            wins = o.optInt("wins"), losses = o.optInt("losses"),
            netPnl = o.optDouble("netPnl"),
            failCount = o.optInt("failCount"), warnCount = o.optInt("warnCount"),
            topFindings = top, verdict = o.optString("verdict"),
            // дефолты — старый JSON читается
            scratches = o.optInt("scratches", 0),
            profitFactor = o.optDouble("profitFactor", 0.0),
            expectancyUsdt = o.optDouble("expectancyUsdt", 0.0),
            feesUsdt = o.optDouble("feesUsdt", 0.0),
            avgLifetimeMin = o.optDouble("avgLifetimeMin", 0.0),
            slClosed = o.optInt("slClosed", 0),
            timeClosed = o.optInt("timeClosed", 0),
            trailClosed = o.optInt("trailClosed", 0),
            tp3Closed = o.optInt("tp3Closed", 0),
            liqClosed = o.optInt("liqClosed", 0),
            reachedTp1 = o.optInt("reachedTp1", 0),
            reachedTp2 = o.optInt("reachedTp2", 0),
            reachedTp3 = o.optInt("reachedTp3", 0),
            avgMfePct = o.optDouble("avgMfePct", 0.0),
            avgMaePct = o.optDouble("avgMaePct", 0.0),
            grossWinUsdt = o.optDouble("grossWinUsdt", 0.0),
            grossLossUsdt = o.optDouble("grossLossUsdt", 0.0),
            missedEntries = o.optInt("missedEntries", 0),   // R98 (Ж-3)
        )
    }

    private fun findingToJson(f: Finding): JSONObject = JSONObject().apply {
        put("orderId", f.orderId); put("symbol", f.symbol)
        put("severity", f.severity.name); put("code", f.code)
        put("text", f.text); put("atMs", f.atMs)
    }

    private fun findingFromJson(o: JSONObject): Finding = Finding(
        orderId = o.optString("orderId"), symbol = o.optString("symbol"),
        severity = runCatching { Severity.valueOf(o.optString("severity", "WARN")) }
            .getOrDefault(Severity.WARN),
        code = o.optString("code"), text = o.optString("text"),
        atMs = o.optLong("atMs", 0L))

    /** Список → строка для Prefs. */
    fun listToString(list: List<Summary>): String {
        val arr = JSONArray()
        list.forEach { arr.put(toJson(it)) }
        return arr.toString()
    }

    /** Строка → список; чистка по TTL при загрузке (устройство могло спать). */
    fun listFromString(raw: String?, nowMs: Long): List<Summary> = runCatching {
        val arr = JSONArray(raw ?: return@runCatching emptyList())
        prune((0 until arr.length()).map { i -> fromJson(arr.getJSONObject(i)) }, nowMs)
    }.getOrDefault(emptyList())
}
