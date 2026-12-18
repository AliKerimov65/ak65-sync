package com.cryptobot.app.scanner

import org.json.JSONObject

/**
 * R76: статистика эффективности СЛЕЖЕНИЯ по таймфреймам сканера и автовыбор
 * рабочего ТФ с гистерезисом. R120: лестница Б2/Б3 — 5м/15м/30м/1ч/4ч/12ч,
 * у Блока 1 — своя (R378: 15м/1ч/4ч/12ч, дефолт 15м) с собственным
 * автовыбором «Б1×ТФ».
 *
 * R99 (Т-4): реестр ключуется парой «блок×ТФ» ("B2|15", "B3|5", "B1|60") —
 * у Блока 2 и Блока 3 СВОИ рабочие ТФ (tfB2/tfB3) и СВОЙ автовыбор; у Блока 1
 * с R120 — СВОЯ лестница и свой автовыбор «Б1×ТФ»; S2 Блока 2
 * атрибутируется к "B2|60" — стратегия живёт на 1H (R121, Д-6).
 * Legacy-ключи "15" мигрируют в "B2|15" (до R99 ТФ был общим и
 * статистику доминировали скальпы Блока 2).
 *
 * Учёт двух сторон эффективности:
 *  - сколько сигналов породил ТФ (signals) и сколько из них дошло до ордера
 *    (ordersOpened) — конверсия «сигнал → сделка»;
 *  - как закрывались ордера, открытые по сигналам этого ТФ (closed/wins/pnl —
 *    атрибуция по ScannerOrder.block + ScannerOrder.signalTfMin, замороженным
 *    при создании).
 *
 * Автовыбор [pick]: кандидат обязан иметь ≥ [MIN_CLOSED] закрытых сделок и
 * матожидание на сделку минимум на [EDGE_MULT]−1 лучше текущего ТФ; смена не
 * чаще [MIN_SWITCH_MS] (анти-метель). Дефолт и fallback — 15 минут.
 *
 * Чистая JVM-логика (org.json) — юнит-тестируема без Android; клей с Prefs —
 * в ScannerLoop/UI.
 */
object ScannerTfStats {

    /** Поддерживаемые таймфреймы слежения (минуты) — участники автовыбора.
     *  R120: лестница расширена старшими ТФ (1ч/4ч/12ч) — «таймфрейм сканирования
     *  по запросу бота по каждому блоку отдельно»; R378: у Б1 ступень 15м. */
    val TFS = listOf(1, 5, 15, 30, 60, 240, 720)

    /** R120: лестница ТФ Блока 1 — стратегия «пробой закрытием старшего ТФ»
     *  (§6.2). R378 (доктрина Ali 08.12): манипуляции ловятся и отрабатываются
     *  на КОРОТКИХ ТФ — лестница расширена ВНИЗ ступенью 15 мин (дефолт);
     *  подтверждение возврата за 15–45 мин вместо часа, ретест и исчерпание
     *  видны на внутридневной геометрии. */
    val B1_TFS = listOf(15, 60, 240, 720)

    /** R99 (Т-4): дополнительный ТФ атрибуции Блока 1 (детекторы Б1 — на 1H,
     *  в автовыборе не участвует, но закрытия учитываются справочно). */
    const val B1_TF = 60

    /** R99 (Т-4): блоки-участники автовыбора ТФ. */
    val AUTO_BLOCKS = listOf("B2", "B3")

    /** Дефолтный ТФ (до накопления статистики и при пустых данных). */
    const val DEFAULT_TF = 15

    /** Минимум закрытых сделок ТФ для участия в соревновании. */
    const val MIN_CLOSED = 8

    /** Перевес кандидата по матожиданию на сделку для переключения (×1.2). */
    const val EDGE_MULT = 1.2

    /** Минимальный возраст текущего выбора перед сменой (анти-метель), 6 ч. */
    const val MIN_SWITCH_MS = 6L * 3_600_000L

    data class TfStat(
        val signals: Int = 0,
        val ordersOpened: Int = 0,
        val closed: Int = 0,
        val wins: Int = 0,
        val pnl: Double = 0.0,
    ) {
        /** Матожидание на закрытую сделку, USDT (0 при пустой выборке). */
        val expectancy: Double get() = if (closed > 0) pnl / closed else 0.0
        val winRate: Double get() = if (closed > 0) wins * 100.0 / closed else 0.0
        /** Конверсия «сигнал → ордер», % (0 при отсутствии сигналов). */
        val conversion: Double get() = if (signals > 0) ordersOpened * 100.0 / signals else 0.0
    }

    // ---------------- Реестр событий (R99: ключи «блок×ТФ») ----------------

    /** R99 (Т-4): ключ реестра — "БЛОК|ТФмин" ("B2|15", "B3|5", "B1|60"). */
    private fun key(block: String, tf: Int): String = "${block.uppercase()}|$tf"

    /** Допустимый ключ: Б2/Б3 — весь набор [TFS]; Б1 — своя лестница [B1_TFS] (R120). */
    private fun keyAllowed(block: String, tf: Int): Boolean =
        if (block.uppercase() == "B1") tf in B1_TFS else tf in TFS

    fun registerSignals(stats: Map<String, TfStat>, block: String, tf: Int,
                        count: Int): Map<String, TfStat> {
        if (count <= 0 || !keyAllowed(block, tf)) return stats
        val k = key(block, tf)
        val s = stats[k] ?: TfStat()
        return stats + (k to s.copy(signals = s.signals + count))
    }

    fun registerOrderOpened(stats: Map<String, TfStat>, block: String,
                            tf: Int): Map<String, TfStat> {
        if (!keyAllowed(block, tf)) return stats
        val k = key(block, tf)
        val s = stats[k] ?: TfStat()
        return stats + (k to s.copy(ordersOpened = s.ordersOpened + 1))
    }

    fun registerClose(stats: Map<String, TfStat>, block: String, tf: Int,
                      netPnl: Double): Map<String, TfStat> {
        if (!keyAllowed(block, tf)) return stats
        val k = key(block, tf)
        val s = stats[k] ?: TfStat()
        return stats + (k to s.copy(closed = s.closed + 1,
            wins = s.wins + if (netPnl > 0) 1 else 0, pnl = s.pnl + netPnl))
    }

    /** R99 (Т-4): срез реестра по блоку → Map<ТФмин, стат> (для автовыбора/UI). */
    fun forBlock(stats: Map<String, TfStat>, block: String): Map<Int, TfStat> {
        val prefix = "${block.uppercase()}|"
        val out = mutableMapOf<Int, TfStat>()
        stats.forEach { (k, s) ->
            if (k.startsWith(prefix))
                k.removePrefix(prefix).toIntOrNull()?.let { out[it] = s }
        }
        return out
    }

    // ---------------- Автовыбор с гистерезисом ----------------

    /**
     * Рабочий ТФ блока на проход. Ручной режим ("5"/"15"/"30") возвращает его
     * сам; "AUTO" — [pick] по накопленной статистике СВОЕГО блока
     * ([blockStats] — срез [forBlock]).
     */
    fun effectiveTf(mode: String, stats: Map<Int, TfStat>, currentAuto: Int,
                    lastPickMs: Long, nowMs: Long,
                    allowed: List<Int> = TFS): Int {
        val manual = mode.uppercase().toIntOrNull()
        // дефолт 15 мин сохранён для Б2/Б3; для лестницы Б1 (без 15) — её первая
        // ступень (60) — регресса дефолта на 5 мин при расширении TFS нет (R120)
        val fallback = if (DEFAULT_TF in allowed) DEFAULT_TF else allowed.first()
        if (mode.uppercase() != "AUTO")
            return if (manual in allowed) manual!! else fallback
        return pick(stats, currentAuto.takeIf { it in allowed } ?: fallback,
            lastPickMs, nowMs, allowed)
    }

    /**
     * Выбор лучшего ТФ с гистерезисом: текущий удерживается, пока кандидат не
     * докажет перевес (≥ MIN_CLOSED закрытых и матожидание ≥ EDGE_MULT ×
     * текущего); переключение не чаще MIN_SWITCH_MS. При равенстве/пустых
     * данных — текущий (стартовое значение 15).
     */
    fun pick(stats: Map<Int, TfStat>, current: Int, lastPickMs: Long, nowMs: Long,
             allowed: List<Int> = TFS): Int {
        if (nowMs - lastPickMs < MIN_SWITCH_MS) return current
        val cur = stats[current] ?: TfStat()
        val best = allowed.filter { it != current }
            .map { it to (stats[it] ?: TfStat()) }
            .filter { (_, s) -> s.closed >= MIN_CLOSED }
            .maxByOrNull { (_, s) -> s.expectancy }
        if (best == null) return current
        val (candTf, cand) = best
        val curReady = cur.closed >= MIN_CLOSED
        val better = if (curReady) cand.expectancy > cur.expectancy * EDGE_MULT &&
            cand.expectancy > 0
        else cand.expectancy > 0
        return if (better) candTf else current
    }

    // ---------------- R86: кэш legStats Блока 3 (TTL 6ч, ТЗ шаг 5) ----------------

    /** TTL кэша статистики ног (медианы длительности/амплитуды пивот-ног). */
    const val LEG_TTL_MS = 6L * 3_600_000L

    /**
     * Свежий кэш legStats: ключ "SYMBOL|TFмин". Возвращает
     * Pair(медиана длительности ног в барах, медиана амплитуды в ATR) или null
     * (нет записи / протухла).
     */
    fun legGet(json: String, symbol: String, tfMin: Int, nowMs: Long): Pair<Double, Double>? {
        if (json.isBlank()) return null
        return runCatching {
            val o = JSONObject(json).optJSONObject("$symbol|$tfMin") ?: return null
            val at = o.optLong("at", 0L)
            if (nowMs - at > LEG_TTL_MS) return null
            val hold = o.optDouble("hold", 0.0); val range = o.optDouble("range", 0.0)
            if (hold <= 0.0 || range <= 0.0) null else hold to range
        }.getOrNull()
    }

    /** Запись legStats в кэш (возвращает обновлённый JSON). */
    fun legPut(json: String, symbol: String, tfMin: Int,
               holdBars: Double, rangeAtr: Double, nowMs: Long): String {
        val root = runCatching { if (json.isBlank()) JSONObject() else JSONObject(json) }
            .getOrDefault(JSONObject())
        root.put("$symbol|$tfMin", JSONObject()
            .put("hold", holdBars).put("range", rangeAtr).put("at", nowMs))
        return root.toString()
    }

    // ---------------- R89 (В-14): чистка журнала меток эмиссий Б3 ----------------

    /**
     * Максимальный возраст метки эмиссии (ключи "R1|SYM"/"R2|SYM"/"R3|SYM").
     * Самый длинный лимит — 4 ч (R1); сутки — с безопасным запасом.
     */
    const val EMISSION_MARKS_MAX_AGE_MS = 24L * 3_600_000L

    /**
     * Чистка журнала меток эмиссий Б3: удаляются записи старше
     * [EMISSION_MARKS_MAX_AGE_MS] и записи символов вне [validSymbols]
     * (выбывшие из вселенной). До R89 JSON рос бесконечно (записи никогда
     * не удалялись) и парсился каждый проход сканирования.
     * Возвращает обновлённый JSON; при любой ошибке — исходную строку (fail-open).
     */
    fun cleanEmissionMarks(json: String, nowMs: Long, maxAgeMs: Long,
                           validSymbols: Set<String>): String {
        if (json.isBlank()) return json
        return runCatching {
            val root = JSONObject(json)
            val it = root.keys()
            val dead = mutableListOf<String>()
            while (it.hasNext()) {
                val k = it.next()
                val sym = k.substringAfter('|', "")
                val ts = root.optLong(k, 0L)
                if (sym.isEmpty() || (validSymbols.isNotEmpty() && sym !in validSymbols) ||
                    ts <= 0L || nowMs - ts > maxAgeMs) dead += k
            }
            dead.forEach { root.remove(it) }
            root.toString()
        }.getOrDefault(json)
    }

    // ---------------- Сериализация (fail-open) ----------------

    fun toJson(stats: Map<String, TfStat>): String {
        val root = JSONObject()
        stats.forEach { (k, s) ->
            root.put(k, JSONObject()
                .put("signals", s.signals).put("ordersOpened", s.ordersOpened)
                .put("closed", s.closed).put("wins", s.wins).put("pnl", s.pnl))
        }
        return root.toString()
    }

    /**
     * Чтение реестра. R99 (Т-4): ключи "БЛОК|ТФ"; legacy-ключи "5"/"15"/"30"
     * (до R99 ТФ был единым) мигрируют в "B2|<ТФ>" — статистику того периода
     * доминировали скальпы Блока 2.
     */
    fun fromJson(json: String): Map<String, TfStat> {
        if (json.isBlank()) return emptyMap()
        return runCatching {
            val root = JSONObject(json)
            val out = mutableMapOf<String, TfStat>()
            root.keys().forEach { k ->
                val o = root.getJSONObject(k)
                val s = TfStat(
                    signals = o.optInt("signals", 0),
                    ordersOpened = o.optInt("ordersOpened", 0),
                    closed = o.optInt("closed", 0),
                    wins = o.optInt("wins", 0),
                    pnl = o.optDouble("pnl", 0.0),
                )
                val legacyTf = k.toIntOrNull()
                if (legacyTf != null) {
                    if (legacyTf in TFS) out["B2|$legacyTf"] = s   // миграция R99
                } else {
                    val parts = k.split('|')
                    val tf = parts.getOrNull(1)?.toIntOrNull()
                    if (parts.size == 2 && tf != null &&
                        keyAllowed(parts[0], tf)) out[k] = s
                }
            }
            out
        }.getOrDefault(emptyMap())
    }
}
