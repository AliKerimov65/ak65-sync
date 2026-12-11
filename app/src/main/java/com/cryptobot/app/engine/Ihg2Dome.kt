package com.cryptobot.app.engine

// Чистая JVM-логика: без андроида, без IO — юнит-тестируется целиком.

/** R317-А «КУПОЛ»: портфельный уровень риска как ЧИСТАЯ ФУНКЦИЯ текущего
 *  плавающего дефицита всех живых LIVE-ботов. До R317 существовала только
 *  справка R257 для мастера создания бота (30% на сторону) — бою она не
 *  управляла: десять ботов по 15% маржи на сторону законно набирали 150%
 *  эквити в одном направлении, и коррелированный рынок альтов клал портфель
 *  в яму целиком (боевой срез 08.10: все зависшие корзины — лонги).
 *
 *  Доктрина: никаких защёлок (R315) — уровень пересчитывается каждый такт
 *  и спадает сам, когда дефицит тает. Купол закрывает только НОВЫЕ циклы
 *  (первая нога в мозге §8); живые корзины, дозы, REDUCE и тейки — вне
 *  юрисдикции купола: лечение не блокируется никогда. */
object Ihg2Dome {
    const val VETER_PCT = 15.0       // дефицит направления ≥15% эквити — тормоз
    const val STORM_PCT = 30.0       // ≥30% — новые циклы направления закрыты
    const val HURRICANE_PCT = 40.0   // суммарный дефицит ≥40% — только выходы

    const val CALM = 0
    const val VETER = 1
    const val STORM = 2
    const val HURRICANE = 3

    /** Оценка купола. defLong/defShort — суммарный плавающий МИНУС лонговых и
     *  шортовых корзин портфеля (положительные числа), equity — эквити счёта.
     *  Возвращает (уровень, направление): dir +1 — перегружены лонги,
     *  −1 — шорты, 0 — без направления. Нет эквити — нет купола (штиль). */
    fun assess(defLong: Double, defShort: Double, equity: Double): Pair<Int, Int> {
        if (equity <= 0) return CALM to 0
        val dl = defLong.coerceAtLeast(0.0); val ds = defShort.coerceAtLeast(0.0)
        val total = dl + ds
        if (total >= HURRICANE_PCT / 100.0 * equity) {
            val dir = when {
                dl > ds -> 1; ds > dl -> -1; else -> 0
            }
            return HURRICANE to dir
        }
        val mx = maxOf(dl, ds)
        if (mx >= STORM_PCT / 100.0 * equity)
            return STORM to (if (dl >= ds) 1 else -1)
        if (mx >= VETER_PCT / 100.0 * equity)
            return VETER to (if (dl >= ds) 1 else -1)
        return CALM to 0
    }

    fun levelName(level: Int): String = when (level) {
        VETER -> "ВЕТЕР"
        STORM -> "ШТОРМ"
        HURRICANE -> "УРАГАН"
        else -> "ШТИЛЬ"
    }
}
