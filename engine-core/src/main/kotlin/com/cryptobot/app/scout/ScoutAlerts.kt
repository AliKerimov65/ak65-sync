package com.cryptobot.app.scout

import kotlin.math.roundToInt

/**
 * R96 «Оценка монеты — независимое наблюдение»: решение об АЛЕРТЕ точки входа.
 * Ядро «Оценки монеты» (R92, ScoutAnalyzer/Sizer/Scenarios) периодически
 * прогоняет watchlist; когда вердикт «Входить сейчас» подтверждён рейтингом
 * и сайзингом от ФАКТИЧЕСКОГО портфеля — формируется алерт с рекомендациями:
 * сторона, вход, стоп, три тейка, размер/маржа/плечо, досягаемость и
 * оценочное время отработки. Дедуп: повторный алерт по той же точке —
 * не чаще кулдауна; смена стороны/вердикта сбрасывает кулдаун.
 * Чистая JVM (без Android и сети) — покрыто unit-тестами.
 */

/** Алерт «поймана точка входа» — с рекомендациями от состояния портфеля. */
data class EntryAlert(
    val id: String,             // symbol_atMs — ключ дедупа и пуша
    val symbol: String,
    val direction: Int,         // +1 лонг / −1 шорт
    val rating: Int,            // CRS 0..100
    val quality: Int,           // согласованность факторов 0..100
    val entryTypeRu: String,    // «рыночный» / «лимитный» / «стоп-ордер на пробой»
    val entryPrice: Double,
    val stopLoss: Double,
    val stopPct: Double,        // дистанция стопа, доля от входа
    val tp1: Double, val tp2: Double, val tp3: Double,
    val rr1: Double, val rr2: Double, val rr3: Double,   // R:R нетто (с комиссиями)
    // рекомендация по размеру — от фактического портфеля (ScoutSizer)
    val riskUsdt: Double,
    val riskPctEff: Double,     // эффективный риск, доля эквити
    val notional: Double,       // USDT
    val qty: Double,
    val margin: Double,         // USDT при рекомендованном плече
    val leverage: Int,
    val liqDistAtr: Double,     // дистанция ликвидации при этом плече, ×ATR(1h)
    // досягаемость и оценочное время отработки (эмпирика 1h)
    val probTp1: Double,        // 0..1
    val medianHoursTp1: Double,
    val probTp3: Double,
    val medianHoursTp3: Double,
    val existingPosition: Boolean,  // по монете уже есть позиция — «добавка»
    val note: String,           // первая важная оговорка сайзинга или ""
    val atMs: Long,
    val testnet: Boolean,
) {
    val isLong: Boolean get() = direction > 0
}

/** Состояние наблюдения за монетой (для дедупа алертов и статус-строки UI). */
data class WatchState(
    val symbol: String,
    val verdict: String,        // ScoutVerdict.name последней оценки
    val direction: Int,
    val rating: Int,
    val atMs: Long,             // время последней оценки
    val lastAlertAt: Long,      // время последнего алерта (0 — не было)
    val lastAlertDir: Int,      // направление последнего алерта
    val error: String = "",     // ошибка последней оценки ("" — оценка успешна)
)

object ScoutAlerts {

    /** Повторный алерт по той же точке входа — не чаще 4 ч. */
    const val ALERT_COOLDOWN_MS = 4L * 3_600_000L

    /** Максимум хранимых алертов (UI + персистентность). */
    const val MAX_ALERTS = 10

    /** В условную выборку «похожий режим» верим при n ≥ 30 (как rough-порог EmpiricalEval). */
    const val COND_MIN_N = 30

    /**
     * Решение об алерте по свежему паспорту монеты.
     * Условия: вердикт ENTER_NOW, сторона выбрана, рейтинг ≥ minRating,
     * план входа есть, сайзинг от портфеля валиден. Дедуп: та же точка
     * (вердикт/сторона не менялись) — не чаще [cooldownMs]; смена стороны
     * или уход вердикта из ENTER_NOW и возврат — алерт немедленно.
     */
    fun decide(rep: ScoutReport, st: WatchState?, minRating: Int, nowMs: Long,
               cooldownMs: Long = ALERT_COOLDOWN_MS): EntryAlert? {
        if (rep.verdict != ScoutVerdict.ENTER_NOW) return null
        if (rep.direction == 0) return null
        if (rep.rating < minRating) return null
        val plan = rep.plan ?: return null
        val sz = rep.sizing
        if (sz == null || !sz.valid || sz.qty <= 0.0 || sz.notional <= 0.0) return null
        if (st != null && st.lastAlertAt > 0 &&
            st.verdict == ScoutVerdict.ENTER_NOW.name &&
            st.lastAlertDir == rep.direction &&
            nowMs - st.lastAlertAt < cooldownMs
        ) return null
        return buildAlert(rep, plan, sz, nowMs)
    }

    /** Сборка алерта: рекомендации входа, размера и времени отработки. */
    fun buildAlert(rep: ScoutReport, plan: EntryPlan, sz: SizingPlan, nowMs: Long): EntryAlert {
        val t1 = rep.targets.firstOrNull { it.label == "TP1" }
        val t3 = rep.targets.firstOrNull { it.label == "TP3" }
        val (p1, h1) = pickReach(t1)
        val (p3, h3) = pickReach(t3)
        return EntryAlert(
            id = "${rep.symbol}_$nowMs",
            symbol = rep.symbol,
            direction = rep.direction,
            rating = rep.rating,
            quality = rep.quality,
            entryTypeRu = plan.entryType.ru,
            entryPrice = plan.entryPrice,
            stopLoss = plan.stopLoss,
            stopPct = plan.stopPct,
            tp1 = plan.tp1, tp2 = plan.tp2, tp3 = plan.tp3,
            rr1 = plan.rrNet1, rr2 = plan.rrNet2, rr3 = plan.rrNet3,
            riskUsdt = sz.riskUsdt,
            riskPctEff = sz.riskPctEff,
            notional = sz.notional,
            qty = sz.qty,
            margin = if (sz.leverageRec > 0) sz.notional / sz.leverageRec else sz.notional,
            leverage = sz.leverageRec,
            liqDistAtr = sz.liqDistAtrRec,
            probTp1 = p1, medianHoursTp1 = h1,
            probTp3 = p3, medianHoursTp3 = h3,
            existingPosition = rep.existingPosition,
            note = sz.problems.firstOrNull() ?: "",
            atMs = nowMs,
            testnet = rep.testnet,
        )
    }

    /**
     * Досягаемость цели: предпочитаем условную выборку «в похожем режиме»
     * при достаточном n, иначе базовую; вероятность и медиана часов до цели.
     */
    fun pickReach(t: TargetProb?): Pair<Double, Double> = when {
        t == null -> 0.0 to 0.0
        t.condN >= COND_MIN_N && t.condMedianHours > 0 -> t.condProb to t.condMedianHours
        else -> t.prob to t.medianHours
    }

    /** Человекочитаемая оценка времени отработки: «≈40 мин», «≈7 ч», «≈1 д 7 ч». */
    fun fmtHours(h: Double): String = when {
        h <= 0.0 -> "—"
        h < 1.0 -> "≈${(h * 60.0).roundToInt().coerceAtLeast(1)} мин"
        h < 24.0 -> "≈${h.roundToInt()} ч"
        else -> {
            val d = (h / 24.0).toInt()
            val rem = (h - d * 24.0).roundToInt()
            if (rem > 0) "≈$d д $rem ч" else "≈$d д"
        }
    }

    // ---------------- персистентность (JSON, Prefs) ----------------

    fun alertToJson(a: EntryAlert): org.json.JSONObject = org.json.JSONObject().apply {
        put("id", a.id); put("symbol", a.symbol); put("direction", a.direction)
        put("rating", a.rating); put("quality", a.quality)
        put("entryTypeRu", a.entryTypeRu); put("entryPrice", a.entryPrice)
        put("stopLoss", a.stopLoss); put("stopPct", a.stopPct)
        put("tp1", a.tp1); put("tp2", a.tp2); put("tp3", a.tp3)
        put("rr1", a.rr1); put("rr2", a.rr2); put("rr3", a.rr3)
        put("riskUsdt", a.riskUsdt); put("riskPctEff", a.riskPctEff)
        put("notional", a.notional); put("qty", a.qty); put("margin", a.margin)
        put("leverage", a.leverage); put("liqDistAtr", a.liqDistAtr)
        put("probTp1", a.probTp1); put("medianHoursTp1", a.medianHoursTp1)
        put("probTp3", a.probTp3); put("medianHoursTp3", a.medianHoursTp3)
        put("existingPosition", a.existingPosition); put("note", a.note)
        put("atMs", a.atMs); put("testnet", a.testnet)
    }

    fun alertFromJson(o: org.json.JSONObject): EntryAlert = EntryAlert(
        id = o.getString("id"), symbol = o.getString("symbol"),
        direction = o.getInt("direction"), rating = o.getInt("rating"),
        quality = o.getInt("quality"), entryTypeRu = o.getString("entryTypeRu"),
        entryPrice = o.getDouble("entryPrice"), stopLoss = o.getDouble("stopLoss"),
        stopPct = o.getDouble("stopPct"),
        tp1 = o.getDouble("tp1"), tp2 = o.getDouble("tp2"), tp3 = o.getDouble("tp3"),
        rr1 = o.getDouble("rr1"), rr2 = o.getDouble("rr2"), rr3 = o.getDouble("rr3"),
        riskUsdt = o.getDouble("riskUsdt"), riskPctEff = o.getDouble("riskPctEff"),
        notional = o.getDouble("notional"), qty = o.getDouble("qty"),
        margin = o.getDouble("margin"), leverage = o.getInt("leverage"),
        liqDistAtr = o.getDouble("liqDistAtr"),
        probTp1 = o.getDouble("probTp1"), medianHoursTp1 = o.getDouble("medianHoursTp1"),
        probTp3 = o.getDouble("probTp3"), medianHoursTp3 = o.getDouble("medianHoursTp3"),
        existingPosition = o.getBoolean("existingPosition"),
        note = o.optString("note", ""),
        atMs = o.getLong("atMs"), testnet = o.optBoolean("testnet", false),
    )

    fun alertsToJson(list: List<EntryAlert>): String {
        val arr = org.json.JSONArray()
        list.take(MAX_ALERTS).forEach { arr.put(alertToJson(it)) }
        return arr.toString()
    }

    fun alertsFromJson(s: String): List<EntryAlert> = runCatching {
        val arr = org.json.JSONArray(s)
        (0 until arr.length()).map { alertFromJson(arr.getJSONObject(it)) }
    }.getOrDefault(emptyList())

    fun stateToJson(st: WatchState): org.json.JSONObject = org.json.JSONObject().apply {
        put("symbol", st.symbol); put("verdict", st.verdict)
        put("direction", st.direction); put("rating", st.rating)
        put("atMs", st.atMs); put("lastAlertAt", st.lastAlertAt)
        put("lastAlertDir", st.lastAlertDir); put("error", st.error)
    }

    fun stateFromJson(o: org.json.JSONObject): WatchState = WatchState(
        symbol = o.getString("symbol"), verdict = o.getString("verdict"),
        direction = o.getInt("direction"), rating = o.getInt("rating"),
        atMs = o.getLong("atMs"), lastAlertAt = o.getLong("lastAlertAt"),
        lastAlertDir = o.getInt("lastAlertDir"), error = o.optString("error", ""),
    )

    fun statesToJson(list: List<WatchState>): String {
        val arr = org.json.JSONArray()
        list.forEach { arr.put(stateToJson(it)) }
        return arr.toString()
    }

    fun statesFromJson(s: String): List<WatchState> = runCatching {
        val arr = org.json.JSONArray(s)
        (0 until arr.length()).map { stateFromJson(arr.getJSONObject(it)) }
    }.getOrDefault(emptyList())
}
