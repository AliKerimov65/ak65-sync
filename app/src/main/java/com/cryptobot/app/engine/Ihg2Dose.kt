package com.cryptobot.app.engine

// ═══════════ R310-Г: ВЫЧИСЛЕННАЯ ДОЗА УСРЕДНЕНИЯ — точный объём вместо ступеней ═══════════
// Директива Али: усреднение по трендовому условию происходит на основе
// ВЫЧИСЛЕНИЙ нейросети — размер ордера такой, чтобы средняя оказалась в зоне
// досягаемости, не ступенями ноги, а точным математическим расчётом, чтобы
// закрыть зависшую сторону. Нейросеть (Ihg2Brain, секция 7) решает КОГДА,
// этот модуль отвечает СКОЛЬКО, допуск — PIM-гейт менеджера (Monte-Carlo
// PositionForecast с пост-дозовыми средней/безубытком) и лимиты антимартингейла.
// R315-Б: жёсткий потолок «≤2 дозы на корзину» снят — он превращался в стену,
// о которую разбивались глубоко зависшие корзины. Вместо счётчика экономический
// бюджет: порог pBe72 растёт с номером дозы (requiredPbe72: 45% + 10%×n, потолок
// 85%), маржинальные комнаты и кулдаун 30 минут в ядре остаются, ≤×2 объёма
// корзины здесь остаётся.
//
// Геометрия цели: ближайший досягаемый TP = цена ± reach,
//   reach = min(0.8×ATR1h, 1.2%×цены) — туда рынок реально доходит за часы,
// а не «куда-нибудь за облака». Требуемая средняя A* из уравнения TP ядра:
//   ЛОНГ: tp = A*×(1+dist) → A* = tp/(1+dist); ШОРТ: A* = tp/(1−dist).
// Объём дозы из уравнения средней A* = (Q0·A0 + Q·P)/(Q0+Q):
//   ЛОНГ: Q = Q0·(A0−A*)/(A*−P); ШОРТ: Q = Q0·(A*−A0)/(P−A*).
// После усечения по лимитам досягаемость ПЕРЕПРОВЕРЯЕТСЯ: урезанная доза,
// не доводящая TP до зоны, отклоняется — полудоза хуже отсутствия дозы.
//
// Чистая JVM-логика: без андроида, без IO — юнит-тестируется целиком.

/** План дозы: объём, пост-дозовые средняя и TP, маржа, объяснение.
 *  R316-Б: план может быть ПЕРВЫМ ШАГОМ траектории: reachesNow=false,
 *  pathDoses — оценка числа шагов до досягаемого тейка при текущей цене,
 *  pathFinal* — состояние корзины после полного пути (его оценивает PIM). */
data class Ihg2DosePlan(
    val qty: Double,
    val targetAvg: Double,
    val targetTp: Double,
    val marginNeed: Double,
    val reason: String,
    val reachesNow: Boolean = true,
    val pathDoses: Int = 1,
    val pathFinalAvg: Double = targetAvg,
    val pathFinalTp: Double = targetTp,
    val pathTotalQty: Double = qty,
)

object Ihg2Dose {
    const val REACH_ATR_MULT = 0.8     // зона досягаемости: доля ATR1h
    const val MAX_REACH_PCT = 0.012    // и не шире 1.2% цены
    const val MAX_DOSE_QTY_MULT = 2.0  // доза ≤ ×2 объёма корзины (антимартингейл)
    const val TRUNC_TOLERANCE = 1.25   // усечение: досягаемость не хуже ×1.25 зоны
    // ── R312-Д: гейты вырождения (кейс ZEC 08.10 — доза-пыль 0.0036 ZEC на 0.19 USDT
    // маржи через 62 секунды после полноценной сожгла слот бюджета) ──
    const val MIN_DOSE_FRAC = 0.05     // доза осмысленна: ≥5% объёма корзины
    const val MIN_DOSE_NOTIONAL = 5.0  // и ≥ минимального номинала Bybit, USDT
    const val MIN_AVG_SHIFT = 0.0005   // средняя обязана сдвинуться ≥0.05% цены
    // ── R315-Б: живой бюджет доз вместо счётного потолка ──
    const val PBE72_BASE = 0.45        // порог PIM-гейта для первой дозы
    const val PBE72_STEP = 0.10        // каждая следующая доза требует увереннее
    const val PBE72_MAX = 0.85         // потолок требования
    const val MAX_PATH_DOSES = 6       // R316-Б: потолок шагов траектории спасения

    /** R315-Б: антимартингейл через РАСТУЩУЮ уверенность: доза №(n+1)
     *  допускается только с pBe72 ≥ base + n×step (потолок 0.85). Спасать
     *  можно сколь угодно раз — но каждый раз доказательнее и в пределах
     *  маржинальной комнаты стороны (plan ниже). */
    fun requiredPbe72(dosesDone: Int): Double =
        minOf(PBE72_BASE + PBE72_STEP * dosesDone.coerceAtLeast(0), PBE72_MAX)

    /**
     * Расчёт дозы. dist — финальная дистанция TP ядра
     * (max(stepG, MIN_EDGE_MULT×(maker+taker))×brainTpMul — та же формула,
     * тот же TP, что выставит retargetTp после доливания; Решение 4 аудита).
     * Возвращает null, если доза не нужна, недостижима или не проходит лимиты.
     */
    fun plan(isLong: Boolean, qty0: Double, avg0: Double, price: Double,
             dist: Double, atr1hAbs: Double,
             equity: Double, sideMarginCapPct: Double, usedSideMargin: Double,
             mirrorFree: Double, lev: Int): Ihg2DosePlan? {
        if (qty0 <= 0 || avg0 <= 0 || price <= 0 || atr1hAbs <= 0 || lev <= 0) return null
        if (equity <= 0 || dist <= 0) return null
        // корзина должна быть под водой: лонг ниже средней, шорт выше
        if (isLong && avg0 <= price) return null
        if (!isLong && avg0 >= price) return null

        val reach = minOf(REACH_ATR_MULT * atr1hAbs, MAX_REACH_PCT * price)
        if (reach <= 0) return null
        val targetTp = if (isLong) price + reach else price - reach
        val targetAvg = if (isLong) targetTp / (1.0 + dist) else targetTp / (1.0 - dist)
        // требуемая средняя должна лежать СТРОГО между ценой и текущей средней:
        // иначе доза либо не нужна, либо досягаемость недостижима доливанием по P
        if (isLong && (targetAvg <= price || targetAvg >= avg0)) return null
        if (!isLong && (targetAvg >= price || targetAvg <= avg0)) return null

        var dose = if (isLong) qty0 * (avg0 - targetAvg) / (targetAvg - price)
            else qty0 * (targetAvg - avg0) / (price - targetAvg)
        if (!dose.isFinite() || dose <= 0) return null

        // антимартингейл: доза не больше ×2 объёма текущей корзины
        val maxQty = qty0 * MAX_DOSE_QTY_MULT
        if (dose > maxQty) dose = maxQty
        // маржинальные крышки: лимит маржи стороны и свободное зеркало (СИМ)
        var marginNeed = dose * price / lev
        val capRoom = equity * sideMarginCapPct / 100.0 - usedSideMargin
        val freeRoom = if (mirrorFree > 0) mirrorFree else Double.MAX_VALUE
        val room = minOf(capRoom, freeRoom)
        if (room <= 0) return null
        if (marginNeed > room) {
            dose *= room / marginNeed
            marginNeed = room
        }
        if (dose <= 0 || marginNeed <= 0) return null
        // R312-Д: вырожденная доза-пыль отклоняется — слот бюджета не тратится
        if (dose < qty0 * MIN_DOSE_FRAC || dose * price < MIN_DOSE_NOTIONAL) return null

        // перепроверка после усечения: фактические средняя/TP и досягаемость
        val avgN = (qty0 * avg0 + dose * price) / (qty0 + dose)
        val tpN = if (isLong) avgN * (1.0 + dist) else avgN * (1.0 - dist)
        val reachN = if (isLong) tpN - price else price - tpN
        if (reachN <= 0 || reachN > reach * TRUNC_TOLERANCE) return null
        // R312-Д: доза обязана реально сдвинуть среднюю (иначе — вырождение)
        if (kotlin.math.abs(avgN - avg0) / avg0 < MIN_AVG_SHIFT) return null

        val side = if (isLong) "ЛОНГ" else "ШОРТ"
        return Ihg2DosePlan(dose, avgN, tpN, marginNeed,
            "доза $side ${"%.6g".format(dose)} по ${"%.6g".format(price)} → " +
            "средняя ${"%.6g".format(avgN)}, TP ${"%.6g".format(tpN)} " +
            "(досягаемость ${"%.2f".format(reachN / atr1hAbs)}×ATR1h, маржа ${"%.2f".format(marginNeed)})")
    }

    /** R316-Б: ТРАЕКТОРИЯ доз. Одной дозе глубокая корзина неподъёмна —
     *  доктрина «полудоза хуже отсутствия» превращалась в стену: план
     *  отклонялся целиком, корзина гнила. Теперь планер строит ПУТЬ: серия
     *  доз по текущей цене, каждая ≤ ×2 от растущей корзины и в пределах
     *  маржинальной комнаты, до досягаемого тейка. Возвращается ПЕРВЫЙ шаг
     *  пути; следующие пересчитываются заново по факту цены (рынок имеет
     *  право уйти — путь адаптируется каждые 30 минут кулдауна).
     *  Честный отказ (null): путь не достигает цели за MAX_PATH_DOSES шагов
     *  или упирается в маржу — это территория REDUCE, а не усреднения. */
    fun planPath(isLong: Boolean, qty0: Double, avg0: Double, price: Double,
                 dist: Double, atr1hAbs: Double,
                 equity: Double, sideMarginCapPct: Double, usedSideMargin: Double,
                 mirrorFree: Double, lev: Int): Ihg2DosePlan? {
        // одношаговый план — идеальный случай, он и возвращается
        plan(isLong, qty0, avg0, price, dist, atr1hAbs,
            equity, sideMarginCapPct, usedSideMargin, mirrorFree, lev)?.let { return it }
        if (qty0 <= 0 || avg0 <= 0 || price <= 0 || atr1hAbs <= 0 || lev <= 0) return null
        if (equity <= 0 || dist <= 0) return null
        if (isLong && avg0 <= price) return null
        if (!isLong && avg0 >= price) return null
        val reach = minOf(REACH_ATR_MULT * atr1hAbs, MAX_REACH_PCT * price)
        if (reach <= 0) return null
        // комната маржи стороны на ВЕСЬ путь (каждый шаг тратит из неё)
        val capRoom = equity * sideMarginCapPct / 100.0 - usedSideMargin
        val freeRoom = if (mirrorFree > 0) mirrorFree else Double.MAX_VALUE
        var roomLeft = minOf(capRoom, freeRoom)
        if (roomLeft <= 0) return null
        // симуляция пути по ТЕКУЩЕЙ цене: каждая доза ≤ ×2 растущей корзины
        var qty = qty0
        var avg = avg0
        var firstDose = -1.0
        var steps = 0
        for (k in 1..MAX_PATH_DOSES) {
            var dk = qty * MAX_DOSE_QTY_MULT
            val afford = roomLeft * lev / price
            if (dk > afford) dk = afford
            if (dk <= 0 || dk * price < MIN_DOSE_NOTIONAL) break
            if (firstDose < 0) firstDose = dk
            avg = (qty * avg + dk * price) / (qty + dk)
            qty += dk
            roomLeft -= dk * price / lev
            steps = k
            val tpK = if (isLong) avg * (1.0 + dist) else avg * (1.0 - dist)
            val reachK = if (isLong) tpK - price else price - tpK
            // цель достигнута, включая перелёт (тейк за ценой = корзина в плюсе)
            if (reachK <= reach) break
        }
        if (steps == 0 || firstDose <= 0) return null
        val tpF = if (isLong) avg * (1.0 + dist) else avg * (1.0 - dist)
        val reachF = if (isLong) tpF - price else price - tpF
        if (reachF > reach) return null   // путь не достиг цели — честный отказ
        // первый шаг обязан быть осмысленным и реально сдвигать среднюю
        if (firstDose < qty0 * MIN_DOSE_FRAC || firstDose * price < MIN_DOSE_NOTIONAL) return null
        val avg1 = (qty0 * avg0 + firstDose * price) / (qty0 + firstDose)
        if (kotlin.math.abs(avg1 - avg0) / avg0 < MIN_AVG_SHIFT) return null
        val marginNeed = firstDose * price / lev
        val side = if (isLong) "ЛОНГ" else "ШОРТ"
        return Ihg2DosePlan(qty = firstDose, targetAvg = avg1,
            targetTp = if (isLong) avg1 * (1.0 + dist) else avg1 * (1.0 - dist),
            marginNeed = marginNeed,
            reason = "путь спасения $side: шаг 1/$steps, доза ${"%.6g".format(firstDose)} " +
                "по ${"%.6g".format(price)} → средняя ${"%.6g".format(avg1)}; финал пути " +
                "средняя ${"%.6g".format(avg)}, TP ${"%.6g".format(tpF)} " +
                "(${"%.2f".format(reachF / atr1hAbs)}×ATR1h), маржа шага ${"%.2f".format(marginNeed)}",
            reachesNow = false, pathDoses = steps,
            pathFinalAvg = avg, pathFinalTp = tpF, pathTotalQty = qty)
    }
}
