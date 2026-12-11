package com.cryptobot.app.rescue

// ═══════════════ R319 «СЛОН» — состояние плана S7 (переживает перезапуск) ═══════════════
// План заводится на монету в момент, когда пользователь нажимает «ВЫСТРЕЛ»,
// и живёт до закрытия ОБЕИХ ног ножниц (тогда монета возвращается в штатный
// режим) либо до явной отмены. Журнал S7 — отдельный контур (Prefs s7_events).

/** Состояние ручного контура S7 по одной монете. */
data class S7Plan(
    val botId: String,
    val symbol: String,
    val armedMs: Long,          // когда пользователь запустил контур
    val side: String = "",      // целевая сторона последнего выстрела: "L"/"S"/""
    val shots: Int = 0,         // число выстрелов (первый + доборы)
    val lastShotQty: Double = 0.0,
    val lastShotPrice: Double = 0.0,
    val lastShotMs: Long = 0L,
    val breakevenTp: Double = 0.0,   // тейк безубытка на момент выстрела
    val maxFavorablePct: Double = 0.0, // лучший ход от выстрела в сторону тейка, %
    val maxAdversePct: Double = 0.0,   // худший ход против, %
    val painLogged: Boolean = false,   // маркер боли уже записан в журнал
    val sideClosedLogged: Boolean = false, // событие закрытия целевой стороны записано
    val done: Boolean = false          // обе ноги закрыты — монета вернулась в строй
) {
    fun toJson(): String = org.json.JSONObject().apply {
        put("botId", botId); put("symbol", symbol); put("armedMs", armedMs)
        put("side", side); put("shots", shots)
        put("lq", lastShotQty); put("lp", lastShotPrice); put("lm", lastShotMs)
        put("be", breakevenTp)
        put("mf", maxFavorablePct); put("ma", maxAdversePct)
        put("pl", painLogged); put("scl", sideClosedLogged); put("done", done)
    }.toString()

    companion object {
        fun fromJson(s: String): S7Plan? = runCatching {
            val o = org.json.JSONObject(s)
            S7Plan(
                botId = o.getString("botId"), symbol = o.optString("symbol"),
                armedMs = o.optLong("armedMs", 0L),
                side = o.optString("side", ""), shots = o.optInt("shots", 0),
                lastShotQty = o.optDouble("lq", 0.0),
                lastShotPrice = o.optDouble("lp", 0.0),
                lastShotMs = o.optLong("lm", 0L),
                breakevenTp = o.optDouble("be", 0.0),
                maxFavorablePct = o.optDouble("mf", 0.0),
                maxAdversePct = o.optDouble("ma", 0.0),
                painLogged = o.optBoolean("pl", false),
                sideClosedLogged = o.optBoolean("scl", false),
                done = o.optBoolean("done", false))
        }.getOrNull()
    }
}

/** Живой слепок расчёта S7 для панели (пересчитывается каждый тик цены). */
data class S7Observation(
    val atMs: Long,
    val price: Double,
    val qtyL: Double, val avgL: Double, val floatL: Double,
    val qtyS: Double, val avgS: Double, val floatS: Double,
    val scissorsPct: Double,       // ширина ножниц: |avgL−avgS|/price·100
    val jointFloat: Double,        // совместный флот пары (инвариант цены у замка)
    val legDir: Int,               // +1 вверх / −1 вниз / 0 — данных мало
    val legRateUsdtMin: Double,    // скорость изменения флота лонга, USDT/мин
    val targetIsLong: Boolean,     // сторона выстрела по текущей ноге
    val calc: S7Calc.ShotCalc,     // холодный расчёт по целевой стороне
    val liqDistPct: Double,        // дистанция до ликвидации целевой стороны, % (биржа)
    val equity: Double, val freeMargin: Double,
    // R319-Б: непрерывное время сверки условий выстрела (мс); рекомендация
    // появляется от S7Calc.STABLE_MS — шумофильтр против тикового мерцания
    val stableMs: Long = 0
) {
    val verdict: String get() = S7Calc.verdict(calc, calc.kNeeded)
}
