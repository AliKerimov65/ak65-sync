package com.cryptobot.app.engine

/**
 * R265 «ЗАМЕР» (учёт, без смены параметров): счётчики судьбы лимитных входов
 * (⏳ выставлен → ✅ исполнен / ⏳→✖ истёк / ✖ отменён) и калибровочный замер
 * глубины входа Блока 1.
 *
 * Источник задачи: аудит Б1 (повторный), п. «Глубина входа 50% → калибровочная
 * опция 38/50% (после замера филов по журналу ⏳→✖ vs ✅)»; ПАМЯТЬ R208 урок 5:
 * «калибровка входа 38% ждёт замера филов из журнала». Менять глубину вслепую
 * запрещено — сначала данные.
 *
 * Для каждого ИСТЁКШЕГО без фила лимита Б1 замеряется критическая доля ноги
 * выноса f* — глубочайшая точка, которой коснулась цена за окно жизни лимита,
 * в доле ноги (0 = экстремум выноса, 1 = уровень L; фактический вход R134 —
 * f = 0.50, гипотеза — f = [ALT_DEPTH_FRAC]):
 *   f* ≤ 0.38 → вход на 38% ноги БЫЛ БЫ исполнен (упущенный фил из-за глубины);
 *   0.38 < f* ≤ 0.50 → даже 50% «должен» был филиться (граница касания/прохода
 *   R89 В-6 или гонка фила — аномалия, считается отдельно);
 *   f* > 0.50 → цена не дошла и до 50% — глубина не при чём, сетап не вернулся.
 * Персист — Prefs (b1FillStatsJson), переживает перезапуск. ТОЛЬКО УЧЁТ.
 */
object B1FillStats {

    /** Калибровочная гипотеза глубины входа Б1 (аудит Б1). НЕ применяется к входам. */
    const val ALT_DEPTH_FRAC = 0.38

    /** Дайджест в журнал — не чаще раза в 6 ч (и только при новых событиях). */
    private const val DIGEST_MS = 6L * 3_600_000L

    /** Агрегаты по одной стороне (LONG/SHORT) — по всем блокам с лимитным входом. */
    class Side {
        var placed = 0          // ⏳ лимит выставлен
        var filled = 0          // ✅ исполнен
        var expired = 0         // ⏳→✖ истёк без фила
        var extCancel = 0       // ✖ отменён внешне на бирже
        var manualCancel = 0    // ✋ снят вручную пользователем
        var modelCancel = 0     // ⚡ снят контуром по тику: второй прокол пробил экстремум первого выноса (R272)
        // ---- замер f* (только Б1-истёкшие с известным окном цены) ----
        var measured = 0        // замеров f* выполнено
        var wouldFillAlt = 0    // f* ≤ 0.38 — 38%-вход БЫЛ БЫ исполнен
        var bEdge50 = 0         // 0.38 < f* ≤ 0.50 — граница касания/аномалия
        var b5075 = 0           // 0.50 < f* ≤ 0.75
        var b75100 = 0          // 0.75 < f* ≤ 1.00
        var bGt100 = 0          // f* > 1.00 — цена не вернулась даже к уровню L
        var sumFStar = 0.0

        val fillRatePct: Int get() =
            if (placed > 0) (filled * 100.0 / placed).toInt() else 0
        val avgFStar: Double get() = if (measured > 0) sumFStar / measured else 0.0
    }

    private val long = Side()
    private val short = Side()
    private var lastDigestMs = 0L
    private var dirty = false

    private fun side(isLong: Boolean) = if (isLong) long else short

    // ---------------- события (вызывает ScannerOrderEngine) ----------------

    @Synchronized fun notePlaced(isLong: Boolean, block: String) {
        side(isLong).placed++; dirty = true
    }

    @Synchronized fun noteFilled(isLong: Boolean, block: String) {
        side(isLong).filled++; dirty = true
    }

    /** Истёк без фила. [fStar] — критическая доля ноги (null — окно цены неизвестно,
     *  напр. восстановление после рестарта; блок не Б1 — замер не определён). */
    @Synchronized fun noteExpired(isLong: Boolean, block: String, fStar: Double?) {
        val s = side(isLong)
        s.expired++
        if (fStar != null && block == "B1") {
            s.measured++
            s.sumFStar += fStar
            when {
                fStar <= ALT_DEPTH_FRAC -> s.wouldFillAlt++
                fStar <= 0.50 -> s.bEdge50++
                fStar <= 0.75 -> s.b5075++
                fStar <= 1.00 -> s.b75100++
                else -> s.bGt100++
            }
        }
        dirty = true
    }

    @Synchronized fun noteCanceled(isLong: Boolean, block: String, external: Boolean) {
        val s = side(isLong)
        if (external) s.extCancel++ else s.manualCancel++
        dirty = true
    }

    /** R272: лимит снят контуром по тику (второй прокол пробил экстремум первого
     *  выноса) — отдельный счётчик, ручные/внешние отмены не размываются. */
    @Synchronized fun noteModelCancel(isLong: Boolean, block: String) {
        side(isLong).modelCancel++; dirty = true
    }

    // ---------------- персист ----------------

    /** true (однократно) — были изменения с прошлого снимка; движок пишет Prefs. */
    @Synchronized fun consumeDirty(): Boolean {
        val d = dirty; dirty = false; return d
    }

    @Synchronized fun toJson(): String {
        val root = org.json.JSONObject()
        root.put("long", sideJson(long)); root.put("short", sideJson(short))
        root.put("lastDigestMs", lastDigestMs)
        return root.toString()
    }

    @Synchronized fun restore(json: String) {
        if (json.isBlank()) return
        runCatching {
            val root = org.json.JSONObject(json)
            sideFromJson(long, root.optJSONObject("long"))
            sideFromJson(short, root.optJSONObject("short"))
            lastDigestMs = root.optLong("lastDigestMs", 0L)
        }
    }

    /** R360 «ПОЛНЫЙ СБРОС»: обнуление измерительных агрегатов (restore("")
     *  намеренно НЕ обнуляет — ранняя выхода на пустом json; здесь — честный 0). */
    @Synchronized fun reset() {
        longReset(); shortReset()
        lastDigestMs = 0L
        dirty = false
    }

    private fun longReset() { resetSide(long) }
    private fun shortReset() { resetSide(short) }

    private fun resetSide(s: Side) {
        s.placed = 0; s.filled = 0; s.expired = 0; s.extCancel = 0
        s.manualCancel = 0; s.modelCancel = 0
        s.measured = 0; s.wouldFillAlt = 0; s.bEdge50 = 0; s.b5075 = 0
        s.b75100 = 0; s.bGt100 = 0; s.sumFStar = 0.0
    }

    private fun sideJson(s: Side) = org.json.JSONObject()
        .put("placed", s.placed).put("filled", s.filled)
        .put("expired", s.expired).put("extCancel", s.extCancel)
        .put("manualCancel", s.manualCancel).put("modelCancel", s.modelCancel)
        .put("measured", s.measured)
        .put("wouldFillAlt", s.wouldFillAlt).put("bEdge50", s.bEdge50)
        .put("b5075", s.b5075).put("b75100", s.b75100).put("bGt100", s.bGt100)
        .put("sumFStar", s.sumFStar)

    private fun sideFromJson(s: Side, j: org.json.JSONObject?) {
        if (j == null) return
        s.placed = j.optInt("placed"); s.filled = j.optInt("filled")
        s.expired = j.optInt("expired"); s.extCancel = j.optInt("extCancel")
        s.manualCancel = j.optInt("manualCancel"); s.modelCancel = j.optInt("modelCancel")
        s.measured = j.optInt("measured")
        s.wouldFillAlt = j.optInt("wouldFillAlt"); s.bEdge50 = j.optInt("bEdge50")
        s.b5075 = j.optInt("b5075"); s.b75100 = j.optInt("b75100")
        s.bGt100 = j.optInt("bGt100"); s.sumFStar = j.optDouble("sumFStar")
    }

    // ---------------- дайджест ----------------

    /** Строка сводки для журнала — раз в [DIGEST_MS] и лишь при накопленных событиях. */
    @Synchronized fun digestIfDue(nowMs: Long): String? {
        val totPlaced = long.placed + short.placed
        if (totPlaced == 0) return null
        if (lastDigestMs > 0 && nowMs - lastDigestMs < DIGEST_MS) return null
        lastDigestMs = nowMs; dirty = true
        val totFilled = long.filled + short.filled
        val totExpired = long.expired + short.expired
        val totMeasured = long.measured + short.measured
        val totWould = long.wouldFillAlt + short.wouldFillAlt
        val rate = if (totPlaced > 0) (totFilled * 100.0 / totPlaced).toInt() else 0
        val sb = StringBuilder()
        sb.append("📏 ЗАМЕР-ВХОД (R265, сводка 6ч): лимиты — выставлено $totPlaced, ")
        sb.append("исполнено $totFilled ($rate%), истекло $totExpired")
        val totCancel = long.extCancel + short.extCancel +
            long.manualCancel + short.manualCancel
        if (totCancel > 0) sb.append(", отменено $totCancel")
        val totModel = long.modelCancel + short.modelCancel
        if (totModel > 0) sb.append(", снято по тику R272 $totModel")
        if (totMeasured > 0) {
            val pct = totWould * 100 / totMeasured
            sb.append(". Замер f* Б1 ($totMeasured истёкших): 38%-вход спас бы ")
            sb.append("$totWould ($pct%)")
            val l = long; val sh = short
            sb.append(" [LONG ${l.wouldFillAlt}/${l.measured}, SHORT ${sh.wouldFillAlt}/${sh.measured}]")
            sb.append("; глубже 50% не дошло: ")
            sb.append("${l.b5075 + sh.b5075 + l.b75100 + sh.b75100 + l.bGt100 + sh.bGt100}")
        } else sb.append(". Замеров f* пока нет (нет истёкших Б1 с окном цены)")
        return sb.toString()
    }
}
