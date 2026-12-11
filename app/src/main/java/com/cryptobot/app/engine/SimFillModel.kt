package com.cryptobot.app.engine

/**
 * R368 (Этап 5 реанимации IHG-2, Решение 5): ЕДИНЫЙ ЗАКОН SIM-ИСПОЛНЕНИЯ.
 *
 * До консолидации три контура симулировали филы тремя разными моделями:
 *  - ALGO (ScannerOrderEngine, R296): паритет отдыхающего лимита — проторгованный
 *    фитилём исполняется по лимиту, «рыночный с рождения» (гэп > 0.5%) — по
 *    текущей цене. Инцидент JASMY 04.10: paper записал вход 0.003851 при
 *    рынке 0.005335 — фантомные −38% с рождения.
 *  - ACTA (ActaBotEngine, §6): лимит — строгое пересечение, фил ВСЕГДА по лимиту
 *    (гэп сквозь лимит записывался по лимиту — оптимистично); тейкер — с
 *    проскальзыванием 0.03%.
 *  - IHG-2 (Ihg2Engine): вход по касанию ВСЕГДА по лимиту (та же оптимистичная
 *    дыра для гэпов), тейкер-выходы БЕЗ проскальзывания (завышение нетто на
 *    ~0.03% на каждом тейкер-выходе).
 *
 * Теперь все три движка считают SIM-филы через этот модуль. Константы —
 * доктринальные (паттерн IhgDoctrine/ActaRevival): код, а не ручка UI.
 *
 * Границы модуля: модель отвечает за ЦЕНУ и ВИД исполнения. Ставки комиссий —
 * собственные у каждого контура (IHG-2 — IhgDoctrine, ACTA/ALGO — свои тарифные
 * поля); модуль возвращает [Kind], а контур сам отображает вид в свою ставку.
 * Полное слияние движков в один исполнительный каркас — отдельная задача,
 * за пределами Этапа 5.
 */
object SimFillModel {

    /** Буфер рыночности лимита, % (владелец: ALGO R296). Отдыхающий лимит,
     *  проторгованный фитилём в пределах буфера, исполняется ПО ЛИМИТУ (мейкер).
     *  Лимит, рыночный с рождения или проколотый гэпом дальше буфера, биржа
     *  исполняет по лучшей доступной — ТЕКУЩЕЙ — цене (тейкер-экономика). */
    const val MARKETABLE_BUFFER_PCT = 0.5

    /** Проскальзывание тейкера в симуляции, % (владелец: ACTA §6). Применяется
     *  ПРОТИВ стороны: тейкер-лонг покупает дороже, тейкер-шорт продаёт дешевле. */
    const val TAKER_SLIPPAGE_PCT = 0.03

    /** Вид исполнения — контур отображает в свою ставку комиссии. */
    enum class Kind { RESTING, MARKETABLE, TAKER }

    data class Fill(val price: Double, val kind: Kind) {
        /** Мейкер-экономика только у отдыхающего лимита. */
        val isMaker: Boolean get() = kind == Kind.RESTING
    }

    /** Касание лимита включительно (IHG-2, фитиль коснулся уровня). */
    fun touched(isLong: Boolean, limit: Double, price: Double): Boolean =
        if (isLong) price <= limit else price >= limit

    /** Строгое пересечение лимита (ACTA §6 — консервативная модель). */
    fun crossed(isLong: Boolean, limit: Double, price: Double): Boolean =
        if (isLong) price < limit else price > limit

    /** Паритет отдыхающего лимита (закон R296, обобщён на все контуры):
     *  проторгованный фитилём в пределах [MARKETABLE_BUFFER_PCT] — фил по лимиту
     *  (RESTING, мейкер); рыночный с рождения / проколотый гэпом — фил по
     *  текущей цене (MARKETABLE, тейкер-экономика). Для нормальной проторговки
     *  отличие от наивной модели ≤ буфера. */
    fun limitFill(isLong: Boolean, limit: Double, price: Double): Fill {
        if (limit <= 0.0 || price <= 0.0) return Fill(limit, Kind.RESTING)
        val th = limit * MARKETABLE_BUFFER_PCT / 100.0
        val marketable = if (isLong) price < limit - th else price > limit + th
        return if (marketable) Fill(price, Kind.MARKETABLE) else Fill(limit, Kind.RESTING)
    }

    /** Тейкер-исполнение с проскальзыванием [TAKER_SLIPPAGE_PCT] против стороны. */
    fun takerFill(isLong: Boolean, price: Double): Fill {
        if (price <= 0.0) return Fill(price, Kind.TAKER)
        val slipped = if (isLong) price * (1.0 + TAKER_SLIPPAGE_PCT / 100.0)
            else price * (1.0 - TAKER_SLIPPAGE_PCT / 100.0)
        return Fill(slipped, Kind.TAKER)
    }
}
