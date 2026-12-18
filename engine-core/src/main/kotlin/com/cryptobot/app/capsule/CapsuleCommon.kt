package com.cryptobot.app.capsule

import com.cryptobot.app.bybit.BybitApi
import com.cryptobot.app.data.Candle
import com.cryptobot.app.data.Prefs
import com.cryptobot.app.data.Ticker
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * R386: общий инструментарий капсул (НЕ контур — чистые помощники):
 * юнивёрс поля боя и инкрементальный кэш свечных серий («ДИЕТА ТРАФИКА»).
 */
object CapsuleCommon {

    /** R282: НЕ-крипто перпы (сток-токены/металлы) — вне поля боя скальперов. */
    val NON_CRYPTO = setOf(
        "AAOIUSDT", "AAPLUSDT", "AMDSTOCKUSDT", "AVGOUSDT", "COINUSDT", "CRCLUSDT",
        "EWYUSDT", "GOOGLUSDT", "INTCUSDT", "METAUSDT", "MRVLUSDT",
        "MSFTUSDT", "NBISUSDT", "NVDAUSDT", "QQQUSDT", "SAMSUNGUSDT",
        "SKHYUSDT", "SKHYNIXUSDT", "SOXLUSDT", "SPYUSDT", "STONKUSDT", "TQQQUSDT",
        "XAUUSDT", "XAUTUSDT", "XAGUSDT", "CLUSDT", "BTCPERP",
        // Фактические stock/ETF/FX-токены Bybit из журнала B2 и публичного REST 14.12.2026.
        "TSLAUSDT", "SOXSUSDT", "PDDUSDT", "NUSTOCKUSDT", "QBTSUSDT",
        "EURUSDUSDT", "KLACUSDT", "XLEUSDT", "SPXLUSDT", "RIOTUSDT",
        "MCDUSDT", "VKTXUSDT", "PYPLUSDT", "LITEUSDT",
    )

    /** Поле боя: крипто-USDT-перпы с оборотом ≥ [minTurnover], топ-[n] по |24ч%|. */
    fun battleUniverse(tickers: List<Ticker>, n: Int, minTurnover: Double): List<Ticker> =
        tickers.filter {
            it.symbol.endsWith("USDT") && it.symbol !in NON_CRYPTO &&
                it.turnover24h >= minTurnover
        }.sortedByDescending { abs(it.price24hPcnt) }.take(n)
}

/**
 * R386 «ДИЕТА ТРАФИКА»: инкрементальный кэш свечной серии.
 * Прогрев — полный запрос [bars] баров; дальше по истечении срока
 * (min([ttlMs], граница бара)) догружаются только последние 4 бара и серия
 * склеивается по startTime (~4 КБ вместо ~100 КБ на символ за проход).
 * Рассинхрон (пропуск баров, дыра, старая серия) → автоматический полный
 * перепрогрев. Серия возвращается в ХРОНОЛОГИИ; [keepForming]=true оставляет
 * формирующийся бар последним (нужен детекторам Б1), false — только закрытые.
 */
class KlineSeriesCache(
    private val bars: Int,
    private val minBars: Int,
    private val ttlMs: Long,
    private val keepForming: Boolean = false,
) {
    private class Entry(val candles: List<Candle>, val validUntilMs: Long)
    private val cache = HashMap<String, Entry>()

    suspend fun get(api: BybitApi, symbol: String, tfMin: Int, now: Long): List<Candle>? {
        // R386: ключ включает ТФ — смена рабочего ТФ (AUTO/ручной) не должна
        // отдавать чужую серию из кэша
        val key = "$symbol|$tfMin"
        val barMs = tfMin * 60_000L
        val barStart = now - (now % barMs)
        val wantLast = if (keepForming) barStart else barStart - barMs
        val e = cache[key]
        if (e != null && now < e.validUntilMs) return e.candles
        // инкрементальная догрузка поверх живого кэша
        if (e != null && e.candles.isNotEmpty()) {
            val inc = runCatching { api.klines(symbol, tfMin.toString(), 4) }.getOrNull()
            val incClosed = (inc?.sortedBy { it.startTime } ?: emptyList())
                .let { if (keepForming) it else it.dropLast(1) }
                .filter { it.startTime <= wantLast }
            if (incClosed.isNotEmpty() &&
                incClosed.first().startTime <= e.candles.last().startTime + barMs) {
                val merged = (e.candles + incClosed).distinctBy { it.startTime }
                    .sortedBy { it.startTime }.takeLast(bars)
                if (merged.size >= minBars && merged.last().startTime == wantLast) {
                    cache[key] = Entry(merged, validUntil(now, ttlMs, barStart, barMs))
                    return merged
                }
            }
        }
        // полный прогрев / перепрогрев после рассинхрона
        val fresh = runCatching { api.klines(symbol, tfMin.toString(), bars) }.getOrNull()
            ?: return null
        val closed = fresh.sortedBy { it.startTime }
            .let { if (keepForming) it else it.dropLast(1) }
            .filter { it.startTime <= wantLast }
        if (closed.size < minBars) return null
        cache[key] = Entry(closed, validUntil(now, ttlMs, barStart, barMs))
        return closed
    }

    private fun validUntil(now: Long, ttlMs: Long, barStart: Long, barMs: Long): Long =
        min(now + ttlMs, barStart + barMs)
}

/**
 * R391 «АНТИ-ДУБЛЬ»: реестр занятости «монета|направление» между капсулами.
 *
 * Одна и та же монета В ОДНОМ НАПРАВЛЕНИИ может быть занята только одной
 * капсулой — открытой позицией ИЛИ живой лимитной заявкой (заявка резервирует
 * слот с момента постановки: иначе две капсулы выставили бы лимиты, которые
 * потом исполнятся обе). Попытка занять чужой слот отклоняется с записью
 * «ПРОПУСК» в журнал капсулы.
 *
 * Повторный захват своим же владельцем — идемпотентен (перевыставление
 * заявки той же капсулы). Противоположное направление сейчас РАЗРЕШЕНО
 * (SIM; в LIVE one-way режиме Bybit встречная позиция неттится — это
 * отдельное решение оператора перед боем).
 *
 * Реестр живёт в памяти процесса; после рестарта приложения каждая капсула
 * перерегистрирует свои персистные позиции/заявки через [rehydrate].
 * Для LIVE-режима сюда же лягут позиции, открытые вне бота (зеркало Bybit).
 */
object CapsuleExposure {
    private val lock = Any()
    private val taken = HashMap<String, String>()   // "SYMBOL|L"/"SYMBOL|S" -> "B1".."B4"

    private fun key(symbol: String, longSide: Boolean): String =
        symbol + "|" + (if (longSide) "L" else "S")

    /** Захватить слот. false — слот занят ДРУГОЙ капсулой. */
    fun tryAcquire(capsule: String, symbol: String, longSide: Boolean): Boolean =
        synchronized(lock) {
            val k = key(symbol, longSide)
            val holder = taken[k]
            if (holder == null || holder == capsule) { taken[k] = capsule; true } else false
        }

    /** Кто держит слот (null — свободен). */
    fun holder(symbol: String, longSide: Boolean): String? =
        synchronized(lock) { taken[key(symbol, longSide)] }

    /** Освободить слот (действует только для владельца). */
    fun release(capsule: String, symbol: String, longSide: Boolean) {
        synchronized(lock) {
            val k = key(symbol, longSide)
            if (taken[k] == capsule) taken.remove(k)
        }
    }

    /** Перерегистрация своего слота после рестарта (из персиста капсулы). */
    fun rehydrate(capsule: String, symbol: String, longSide: Boolean) {
        synchronized(lock) { taken[key(symbol, longSide)] = capsule }
    }

    /** Снимок занятости для диагностики/UI. */
    fun snapshot(): Map<String, String> = synchronized(lock) { HashMap(taken) }
}

/**
 * R391: накопительная (за всё время) статистика капсулы для карточки
 * «Результативность (PRO)». Хранится JSON в Prefs (b1cCum..b4cCum),
 * обновляется на каждом полном закрытии позиции и на достижении TP.
 *
 * Поля: net/closed/wins/gw/gl — суммы и счётчики; ls/mls — серия убытков
 * (текущая/максимальная); tp1..tp3 — досягаемость целей; sym — нетто
 * по монетам (лучшая/худшая); hist — кольцо закрытий [tsMs, net] для
 * equity-кривой контура (последние [HIST_CAP]).
 */
object CapsuleCum {
    private const val HIST_CAP = 300

    /** R398: org.json принимает литерал NaN при парсинге, а put() с NaN
     *  бросает — одна отравленная запись замораживала ВСЮ статистику
     *  («закрыто 0», «ВСЕГО NaN USDT»). Все чтения — только через fin(). */
    private fun fin(v: Double): Double = if (v.isFinite()) v else 0.0

    class Stat(
        val net: Double, val closed: Int, val wins: Int,
        val grossWin: Double, val grossLoss: Double,
        val maxLossStreak: Int,
        val tp1: Int, val tp2: Int, val tp3: Int,
        val bestSym: String?, val bestNet: Double,
        val worstSym: String?, val worstNet: Double,
        val hist: List<Pair<Long, Double>>,
    ) {
        val winRate: Double get() = if (closed > 0) wins * 100.0 / closed else 0.0
        val losses: Int get() = closed - wins
        val profitFactor: Double? get() = when {
            grossLoss < 0.0 -> grossWin / -grossLoss
            grossWin > 0.0 -> Double.POSITIVE_INFINITY
            else -> null
        }
        val avgWin: Double? get() = if (wins > 0) grossWin / wins else null
        val avgLoss: Double? get() = if (losses > 0) grossLoss / losses else null
        val expectancy: Double? get() = if (closed > 0) net / closed else null
    }

    /** Полное закрытие позиции капсулы: нетто всей сделки (все ноги). */
    fun recordClose(p: Prefs, capsule: String, symbol: String, net: Double, now: Long) {
        if (!net.isFinite()) return   // R398: NaN/Inf не писать и не считать
        runCatching {
            val root = runCatching { JSONObject(read(p, capsule)) }
                .getOrElse { JSONObject() }
            val ls = if (net > 0) 0 else root.optInt("ls") + 1
            val sym = root.optJSONObject("sym") ?: JSONObject()
            sym.put(symbol, fin(sym.optDouble(symbol)) + net)
            val hist = root.optJSONArray("hist") ?: JSONArray()
            hist.put(JSONArray().put(now).put(net))
            while (hist.length() > HIST_CAP) hist.remove(0)
            root.put("net", fin(root.optDouble("net")) + net)
                .put("closed", root.optInt("closed") + 1)
                .put("wins", root.optInt("wins") + if (net > 0) 1 else 0)
                .put("gw", fin(root.optDouble("gw")) + if (net > 0) net else 0.0)
                .put("gl", fin(root.optDouble("gl")) + if (net <= 0) net else 0.0)
                .put("ls", ls)
                .put("mls", max(root.optInt("mls"), ls))
                .put("sym", sym)
                .put("hist", hist)
            write(p, capsule, root.toString())
        }
    }

    /** Достижение цели TP1/TP2/TP3 (в т.ч. частичная фиксация ноги). */
    fun recordTp(p: Prefs, capsule: String, tp: Int) {
        if (tp !in 1..3) return
        runCatching {
            val root = runCatching { JSONObject(read(p, capsule)) }
                .getOrElse { JSONObject() }
            root.put("tp$tp", root.optInt("tp$tp") + 1)
            write(p, capsule, root.toString())
        }
    }

    /** Снимок накопленной статистики капсулы (пустой, если закрытий не было). */
    fun load(p: Prefs, capsule: String): Stat {
        val root = runCatching { JSONObject(read(p, capsule)) }
            .getOrElse { JSONObject() }
        val sym = root.optJSONObject("sym")
        var bestSym: String? = null; var bestNet = 0.0
        var worstSym: String? = null; var worstNet = 0.0
        if (sym != null) {
            val it = sym.keys()
            while (it.hasNext()) {
                val k = it.next()
                val v = fin(sym.optDouble(k))
                if (bestSym == null || v > bestNet) { bestSym = k; bestNet = v }
                if (worstSym == null || v < worstNet) { worstSym = k; worstNet = v }
            }
        }
        val histArr = root.optJSONArray("hist") ?: JSONArray()
        val hist = ArrayList<Pair<Long, Double>>(histArr.length())
        for (i in 0 until histArr.length()) {
            val a = histArr.optJSONArray(i) ?: continue
            hist += a.optLong(0) to fin(a.optDouble(1))
        }
        return Stat(
            fin(root.optDouble("net")), root.optInt("closed"), root.optInt("wins"),
            fin(root.optDouble("gw")), fin(root.optDouble("gl")), root.optInt("mls"),
            root.optInt("tp1"), root.optInt("tp2"), root.optInt("tp3"),
            bestSym, bestNet, worstSym, worstNet, hist)
    }

    private fun read(p: Prefs, capsule: String): String = when (capsule) {
        "B1" -> p.b1cPumpCum
        "B2" -> p.b2cCum
        "B3" -> p.b3cCum
        else -> p.b4cCum
    }

    private fun write(p: Prefs, capsule: String, v: String) {
        when (capsule) {
            "B1" -> p.b1cPumpCum = v
            "B2" -> p.b2cCum = v
            "B3" -> p.b3cCum = v
            else -> p.b4cCum = v
        }
    }
}
