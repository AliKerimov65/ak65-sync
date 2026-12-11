package com.cryptobot.app.engine

/**
 * R318 «ПАРА» — единый шов политики контура замка.
 *
 *  Корень беды (вскрытие журнала 09-10.10: 100% срезов всех ботов «обе
 *  стороны в минусе», ноль закрытых кругов за сутки): две независимые
 *  сетки с тейком от собственной средней на паре с ограниченным числом
 *  ног неизбежно рождают два фоссила по краям диапазона, а цена садится
 *  между ними — совместный плавающий парной корзины константен от цены,
 *  и ни один ценовой механизм выхода (тейк стороны, парный тейк, котёл,
 *  exit-режим) его не достаёт. Замок можно погасить только торговлей у
 *  текущей цены: ломтиками на откатах (амортизация) плюс свежими циклами
 *  рабочей стороны, и не допускать рождения новых фоссилов.
 *
 *  Все решения этого контура рождаются ЗДЕСЬ, а не размазаны по ядру и
 *  мозгу: сегодня политика эвристическая, завтра на эти же функции
 *  подключается нейросеть без перепайки вызывающих сторон (стоящий
 *  мандат: нейросеть контролирует, а не наблюдает). Каждая функция
 *  чистая: вход — числа, выход — решение, состояния нет.
 */
object Ihg2Policy {

    // ── классификация фоссила ──
    const val FOSSIL_ATRDAY_K = 2.0        // средняя дальше 2 дневных ATR = фоссил
    const val FOSSIL_FALLBACK_PCT = 0.03   // без дневного ATR (тесты, холодный старт): 3%

    // ── досягаемость exit-тейка (Г) ──
    const val EXIT_REACH_K = 1.5           // «безубыток+комиссии» ≤ 1.5 дневных ATR

    // ── амортизация (В) ──
    const val AMORT_COOLDOWN_MS = 60 * 60_000L   // ломтик не чаще часа на сторону
    const val AMORT_RETRACE_ATR = 0.5      // цена в благоприятной зоне окна: 0.5 × ATR1h от края
    const val AMORT_FRACTION = 0.20        // ломтик 20% остатка корзины
    const val AMORT_MAX_PER_CYCLE = 8      // рельса антимартингейла в обратную сторону
    const val AMORT_BARS = 60              // окно экстремумов — 60 баров 1м

    // ── антифоссил (Д) ──
    const val REENTRY_BLOCK_MS = 6 * 3_600_000L  // пауза контр-трендового рестарта 6ч

    // ── нетто-экспозиция (Решение 2 архитектурного аудита 01.12.2026, vc355) ──
    // Замена гросс-дисбаланса пары (бывший imbalanceBlocked, эпоха R318): тот
    // гейт сравнивал ВАЛОВЫЕ номиналы сторон друг с другом и принуждал держать
    // обе стороны («хедж не превращается в направленную позицию» = замок как
    // норма жизни). Риск пары — это |нетто| номинал против эквити с учётом
    // плеча: чистый хедж (нетто≈0) не жжёт маржу и капом не блокируется;
    // направленный перекос капается жёстко. Сторона, УМЕНЬШАЮЩАЯ |нетто|
    // (сворачивание перекоса / тактический хедж), этим гейтом не режется
    // никогда — её всё равно душат маржинальные рельсы legQty ядра.
    const val NET_CAP_EQUITY_MULT = 0.5    // потолок |нетто|: 0.5 × эквити × плечо

    /** Нетто-номинал пары: лонги минус шорты (знаковый, USDT). */
    fun netExposure(nomL: Double, nomS: Double): Double = nomL - nomS

    /** Текущий |нетто| уже у потолка (префлайт без размера будущей ноги:
     *  любая нога в знак перекоса заведомо запрещена). */
    fun netExceeded(netNow: Double, equity: Double, leverage: Double): Boolean {
        if (equity <= 0) return false
        return kotlin.math.abs(netNow) >= NET_CAP_EQUITY_MULT * equity * maxOf(1.0, leverage)
    }

    /** Решение 2: блок ноги, РАСТЯЩЕЙ |нетто| за кап. Нога против знака
     *  нетто (хедж/сворачивание перекоса) этим гейтом не блокируется. */
    fun netBlocked(netNow: Double, addNom: Double, sideDir: Int,
                   equity: Double, leverage: Double): Boolean {
        if (equity <= 0 || addNom <= 0) return false
        val cap = NET_CAP_EQUITY_MULT * equity * maxOf(1.0, leverage)
        val growsNet = netNow == 0.0 || ((netNow > 0) == (sideDir > 0))
        if (!growsNet) return false
        return kotlin.math.abs(netNow) + addNom > cap
    }

    /** Фоссил: корзина есть, а её средняя (и значит безубыток и тейк)
     *  недосягаемы для рынка — ждать возврата бессмысленно, лечить ломтиками. */
    fun isFossil(avg: Double, price: Double, atrDayFrac: Double): Boolean {
        if (avg <= 0 || price <= 0) return false
        val dist = kotlin.math.abs(avg - price) / price
        val reach = if (atrDayFrac > 0) FOSSIL_ATRDAY_K * atrDayFrac else FOSSIL_FALLBACK_PCT
        return dist > reach
    }

    /** Г: exit-тейк «безубыток+комиссии» выставляется только когда цель
     *  досягаема; иначе флаг пустой, а сторону ведут парный контур и
     *  амортизация. Без дневного ATR (легаси-контекст) — досягаемо. */
    fun exitTargetReachable(avg: Double, price: Double, atrDayFrac: Double): Boolean {
        if (avg <= 0 || price <= 0 || atrDayFrac <= 0) return true
        return kotlin.math.abs(avg - price) / price <= EXIT_REACH_K * atrDayFrac
    }

    /** В: окно благоприятной цены для ломтика. Лонг-фоссил режем на силе
     *  (цена у хая окна), шорт-фоссил выкупаем на слабости (цена у лоу):
     *  срез всегда по лучшей цене последнего часа, а не по рынку вслепую. */
    fun amortizeWindow(isLong: Boolean, price: Double, hi: Double, lo: Double,
                       atr1hAbs: Double): Boolean {
        if (price <= 0 || hi <= 0 || lo <= 0 || atr1hAbs <= 0 || hi < lo) return false
        return if (isLong) price >= hi - AMORT_RETRACE_ATR * atr1hAbs
        else price <= lo + AMORT_RETRACE_ATR * atr1hAbs
    }

    /** Д: какую сторону блокировать после тейка. Круг стороны А оплатило
     *  движение В НАПРАВЛЕНИИ А; если тренд (быстрый или старший) туда же,
     *  нога продолжается, и мгновенный НОВЫЙ цикл контр-стороны покупает
     *  край ноги — так рождались фоссилы-коллекции. Возврат: сторона для
     *  блока (+1 = блок ЛОНГ рестарта, -1 = блок ШОРТ, 0 = не блокировать). */
    fun reentryBlockSide(closedSideIsLong: Boolean, trendDir: Int, htfDir: Int): Int {
        val legDir = if (closedSideIsLong) 1 else -1
        val trendOngoing = trendDir == legDir || htfDir == legDir
        if (!trendOngoing) return 0
        // тейк ЛОНГА в восходящей ноге → блокируем рестарт ШОРТА (и наоборот)
        return if (closedSideIsLong) -1 else 1
    }

    /** Д: блок ещё активен? Живёт до срока и только пока тренд-причина
     *  сохраняется: структура развернулась — блок растворяется сам,
     *  защёлки нет (доктрина R315). */
    fun reentryBlocked(untilMs: Long, blockDir: Int, nowMs: Long,
                       trendDir: Int, htfDir: Int): Boolean {
        if (untilMs <= 0 || blockDir == 0 || nowMs >= untilMs) return false
        return trendDir == blockDir || (trendDir == 0 && htfDir == blockDir)
    }

    // Бывший imbalanceBlocked (R318) УДАЛЁН — заменён нетто-капом Решения 2
    // аудита (netExposure/netExceeded/netBlocked выше): гросс-сравнение сторон
    // институционализировало замок, риск пары теперь измеряется по |нетто|.
}
