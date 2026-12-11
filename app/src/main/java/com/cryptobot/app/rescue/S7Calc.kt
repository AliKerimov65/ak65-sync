package com.cryptobot.app.rescue

import kotlin.math.abs
import kotlin.math.max

// ═══════════════ R319 «СЛОН» — S7 «Выход из ножниц»: холодная арифметика ═══════════════
// Доктрина пользователя: измерения ТОЛЬКО по графику монеты — цена, средние,
// флоты сторон; плюс живые числа счёта (эквити, свободная маржа). Ноль
// индикаторов, ноль ATR (подтверждение по ATR завело пару в ножницы).
// Исполнение — только красной кнопкой пользователя; этот объект лишь считает.
//
// Замеры, на которых построен метод (Binance 5m, окт 2026, наша выгрузка):
//   · медиана ноги пилы: ZEC 35 мин (p10=10, p90=100), XRP 80 мин;
//   · азард разворота плоский (~17–24% за 10 мин вне зависимости от возраста
//     ноги) — «правило 30 минут» памятью рынка НЕ подтверждено;
//   · из вершины/дна ноги +1% раньше −3%: 93% (ZEC) / 92% (XRP);
//     +1% раньше −5%: 95%; +2.5% раньше −3%: 65–67%.
object S7Calc {

    /** Пороги по умолчанию; редактируются с панели S7. */
    data class Params(
        val reachPct: Double = 1.0,        // зона досягаемости тейка от цены выстрела, %
        val adversePct: Double = 5.0,      // буфер неблагоприятного хода после выстрела, %
        val painPct: Double = 2.5,         // маркер боли: просадка от выстрела без касания тейка, %
        val equityFloorPct: Double = 50.0  // пол эквити: буфер боли не вправе уносить больше
    )

    /** R319-Б: сверка от шумов — рекомендация выстрела появляется только
     *  после STABLE_MS непрерывной стабильности условий (целевая сторона,
     *  k_нужн > 0, нет жёсткой стены). Сброс при смене любого условия. */
    const val STABLE_MS = 5 * 60_000L

    /** Справочные строки замеров (для диалога ручного тейка). */
    const val LEG_STATS_LINE =
        "замер Binance 5m: медиана ноги ZEC 35 мин / XRP 80 мин; " +
        "из края ноги +1% раньше −3% — 93%, +1% раньше −5% — 95%"

    /** Дефицит средней зависшей стороны относительно цены (доля).
     *  >0 — сторона под водой (лонг выше цены / шорт ниже цены). */
    fun deficit(isLong: Boolean, avg: Double, price: Double): Double {
        if (avg <= 0 || price <= 0) return 0.0
        return if (isLong) (avg - price) / price else (price - avg) / price
    }

    /** k_нужн: во сколько раз увеличить объём стороны добором по ТЕКУЩЕЙ цене,
     *  чтобы новая средняя встала ровно в reachPct от цены.
     *  Вывод: A'=(A+k·P)/(1+k); |A'−P|/P = d/(1+k) = reach → k = d/reach − 1.
     *  k ≤ 0 — средняя уже в зоне досягаемости, выстрел не нужен. */
    fun kNeeded(isLong: Boolean, avg: Double, price: Double, reachPct: Double): Double {
        val d = deficit(isLong, avg, price)
        val reach = reachPct / 100.0
        if (d <= 0 || reach <= 0) return 0.0
        return d / reach - 1.0
    }

    /** Новая средняя корзины после добора addQty по цене addPrice. */
    fun avgAfter(avg: Double, qty: Double, addQty: Double, addPrice: Double): Double {
        val total = qty + addQty
        if (total <= 0) return avg
        return (avg * qty + addPrice * addQty) / total
    }

    /** Цена безубытка НЕТТО для корзины после выстрела: закрытие всей корзины
     *  по этой цене даёт ноль после входных комиссий (накопленные + тейкер
     *  выстрела), выходной maker-комиссии и знакового фандинга цикла.
     *  Зеркит closeBasketAt ядра: net = gross − feesIn − feesExit + funding. */
    fun breakevenTp(isLong: Boolean, qtyTotal: Double, avgTotal: Double,
                    feesInTotal: Double, exitFeeRate: Double,
                    fundingSigned: Double): Double {
        if (qtyTotal <= 0 || avgTotal <= 0) return 0.0
        return if (isLong)
            (avgTotal * qtyTotal + feesInTotal - fundingSigned) / (qtyTotal * (1.0 - exitFeeRate))
        else
            (avgTotal * qtyTotal - feesInTotal + fundingSigned) / (qtyTotal * (1.0 + exitFeeRate))
    }

    /** k_безоп: потолок k по двум живым ограничениям счёта.
     *  Маржа:    k·Q·P/lev ≤ freeMargin.
     *  Боль:     adverseFrac·(1+k)·Q·P ≤ equity·(1−floorFrac) — просадка буфера
     *            неблагоприятного хода не уносит больше половины эквити.
     *  Точную ликвидацию считает биржа; здесь — честный грубый буфер. */
    fun kSafe(qty: Double, price: Double, leverage: Int,
              equity: Double, freeMargin: Double, params: Params): Double {
        if (qty <= 0 || price <= 0 || equity <= 0) return 0.0
        val lev = max(1, leverage).toDouble()
        val kMargin = if (freeMargin > 0) freeMargin * lev / (qty * price) else 0.0
        val adverseFrac = params.adversePct / 100.0
        val kPain = if (adverseFrac > 0)
            equity * (1.0 - params.equityFloorPct / 100.0) / (adverseFrac * qty * price) - 1.0
        else Double.MAX_VALUE
        return max(0.0, minOf(kMargin, kPain))
    }

    /** Потеря USDT при неблагоприятном ходе adversePct от цены выстрела
     *  по увеличенной корзине (знаковая, отрицательная). Направление стороны
     *  не важно: модуль хода одинаков. */
    fun lossAtAdverse(qtyTotal: Double, price: Double, adversePct: Double): Double {
        val move = price * adversePct / 100.0
        return -move * qtyTotal
    }

    /** «Ждём цену X»: цена, на которой k_нужн сравняется с k_безоп.
     *  Лонг-завислая: ждём роста к средней; шорт-завислая: снижения.
     *  0 — конечной цены нет (k_безоп закрывает потребность на любой цене). */
    fun waitPrice(isLong: Boolean, avg: Double, reachPct: Double, kSafe: Double): Double {
        val rf = reachPct / 100.0 * (1.0 + kSafe)
        if (avg <= 0 || rf <= 0) return 0.0
        return if (isLong) {
            avg / (1.0 + rf)
        } else {
            val den = 1.0 - rf
            if (den <= 0.0) 0.0 else avg / den
        }
    }

    /** Полный расчёт выстрела для целевой стороны. */
    data class ShotCalc(
        val kNeeded: Double,       // во сколько раз увеличить объём (0 — не нужно)
        val kSafe: Double,         // безопасный потолок k
        val addQty: Double,        // добор в монете
        val addUsdt: Double,       // добор в USDT (номинал)
        val addMargin: Double,     // маржа добора
        val avgAfter: Double,      // новая средняя
        val breakevenTp: Double,   // тейк безубытка нетто
        val lossAtAdverse: Double, // USDT при ходе adversePct против (знаково)
        val possible: Boolean,     // k_нужн вписывается в k_безоп
        val waitPrice: Double,     // иначе — цена, на которой вписывается
        val hardWall: Boolean      // буфер боли пробит даже без добора — отказ
    )

    fun shot(isLong: Boolean, qty: Double, avg: Double, price: Double,
             feesInTotal: Double, fundingSigned: Double, exitFeeRate: Double,
             leverage: Int, equity: Double, freeMargin: Double,
             params: Params): ShotCalc {
        val kN = kNeeded(isLong, avg, price, params.reachPct)
        val kS = kSafe(qty, price, leverage, equity, freeMargin, params)
        val addQty = qty * kN
        val addUsdt = addQty * price
        val lev = max(1, leverage).toDouble()
        val addMargin = addUsdt / lev
        val qtyTotal = qty + addQty
        val avgA = avgAfter(avg, qty, addQty, price)
        val be = breakevenTp(isLong, qtyTotal, avgA, feesInTotal, exitFeeRate, fundingSigned)
        val loss = lossAtAdverse(qtyTotal, price, params.adversePct)
        val floorLoss = -equity * (1.0 - params.equityFloorPct / 100.0)
        val hardWall = loss <= floorLoss
        val possible = kN > 0 && kN <= kS && !hardWall
        val wait = if (possible || kN <= 0) 0.0 else waitPrice(isLong, avg, params.reachPct, kS)
        return ShotCalc(kN, kS, addQty, addUsdt, addMargin, avgA, be, loss,
            possible, wait, hardWall)
    }

    /** Нога пилы по производной флота сторон (самый точный индикатор — сама
     *  монета: флот лонга растёт → цена идёт вверх). Окно сравнения — ближайший
     *  замер к nowMs−windowMs; мёртвая зона по USDT гасит шум тиков.
     *  Возврат: направление (+1 вверх / −1 вниз / 0 данных мало) и скорость
     *  изменения флота лонга, USDT/мин. */
    fun legDir(histFloatL: List<Pair<Long, Double>>, nowMs: Long,
               windowMs: Long = 60_000L, deadbandUsdt: Double = 0.5): Pair<Int, Double> {
        if (histFloatL.size < 2) return 0 to 0.0
        val last = histFloatL.last()
        val past = histFloatL.lastOrNull { it.first <= nowMs - windowMs }
            ?: histFloatL.first()
        val dt = (last.first - past.first).coerceAtLeast(1L)
        val d = last.second - past.second
        val rate = d / dt * 60_000.0
        val dir = when {
            d > deadbandUsdt -> 1
            d < -deadbandUsdt -> -1
            else -> 0
        }
        return dir to rate
    }

    /** Строка вердикта для панели. */
    fun verdict(c: ShotCalc, kNeededRaw: Double): String = when {
        c.hardWall -> "ОТКАЗ: буфер боли пробит даже без добора — маржи/эквити не хватает"
        kNeededRaw <= 0 -> "средняя уже в зоне досягаемости — выстрел не нужен, ждём тейк"
        c.possible -> "выстрел возможен: k=${"%.2f".format(c.kNeeded)} ≤ безопасного ${"%.2f".format(c.kSafe)}"
        else -> "ждём цену ${"%.4f".format(c.waitPrice)} (k=${"%.2f".format(c.kNeeded)} > безопасного ${"%.2f".format(c.kSafe)})"
    }
}
