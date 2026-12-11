package com.cryptobot.app.engine

import kotlin.math.abs

/**
 * R50 (генеральное тестирование сканера): чистая учётная математика ордеров,
 * извлечённая из ScannerOrderEngine (Android-синглтон, 2453 строки, ранее —
 * нулевое покрытие тестами). Сюда выносятся формулы, от которых зависит
 * корректность ПнЛ и состояния ордера; движок вызывает их, тесты бьют напрямую.
 *
 * 1. [inferTpStageFromPosition] — вывод ступени лестницы TP по фактическому
 *    positionSize биржи (единственный канал фикса биржевых лимитов TP1/TP2, R44).
 * 2. [exchangeTpPnl] — нетто биржевого maker-фила ступени.
 * 3. [finalFees] — комиссии финализации REAL без задвоения при частичных закрытиях.
 * 4. [averagedPosition] — пересчёт входа/объёма/маржи при усреднении (R36/R38).
 */
object OrderAccounting {

    // ═══════════════ 1. ВЫВОД СТУПЕНИ TP ИЗ positionSize БИРЖИ ═══════════════

    /** Результат сверки: фактически закрытая доля, выведенная ступень, расхождение. */
    data class TpStageSync(
        val closedActual: Double,     // фактически закрытая доля (0..1)
        val inferredStage: Int,       // ступень, выведенная из сокращения позиции
        val diverged: Boolean,        // размер ≠ остаток по stage сверх допуска 5%
    )

    /**
     * Сверка размера позиции с ожидаемым остатком по stage (ловит краш-окно:
     * fill на бирже и closedFraction в prefs разошлись). Вывод ступени — по
     * сокращению позиции СВЕРХ записанного closedFraction: app-driven частичные
     * закрытия (SL_PARTIAL 50%) уже учтены и НЕ читаются как биржевой фил TP
     * (иначе SL_PARTIAL на ступени 0 ложно примется за TP1). Допуск 0.05 доли
     * qty — на пыль и округление qtyStep биржи.
     */
    fun inferTpStageFromPosition(
        qty: Double,
        closedFraction: Double,
        positionSize: Double,
        tpStage: Int,
        tp1Placed: Boolean,
        tp2Placed: Boolean,
        // R80: пороги по долям ОРДЕРА (пользовательский сплит), а не по
        // константам 40/35 — иначе при нестандартном сплите вывод ступени
        // системно ошибался (класс находок FRACTION_MISMATCH)
        tp1Frac: Double = ScannerRisk.TP1_FRAC,
        tp2Frac: Double = ScannerRisk.TP2_FRAC,
    ): TpStageSync {
        if (positionSize <= 0.0 || qty <= 0.0)
            return TpStageSync(0.0, tpStage, false)
        val expectedRem = qty * (1.0 - closedFraction)
        val closedActual = (1.0 - positionSize / qty).coerceIn(0.0, 1.0)
        val unexpectedClosed = expectedRem - positionSize
        var inferred = tpStage
        // Закрытие, объяснённое ступенями, выведенными в ЭТОМ проходе (когда
        // closedFraction ещё не содержит доли свежевыведенной ступени)
        var explained = 0.0
        if (tp1Placed && inferred == 0 &&
            unexpectedClosed >= qty * (tp1Frac - 0.05)) {
            inferred = 1; explained = qty * tp1Frac
        }
        // R50-FIX: порог ступени 2 — ДЕЛЬТА самого TP2 сверх уже объяснённого
        // ((TP2_FRAC − допуск)×qty), а не сумма TP1+TP2: unexpectedClosed
        // отсчитывается от записанного closedFraction, поэтому старый порог
        // 0.65×qty после принятой ступени 1 (closedFraction=0.4 → дельта TP2
        // = 0.30×qty < 0.65×qty) НИКОГДА не срабатывал — биржевой фил TP2
        // ловился лишь как безымянная «синхронизация» без зачёта ПнЛ ступени
        // и без армирования защиты раннера R45. Вычитание explained не даёт
        // одиночному филу TP1 (0.40×qty) перепрыгнуть сразу на ступень 2;
        // переход 0→2 ловится: 0.70×qty − 0.40×qty = 0.30×qty ≥ порога.
        if (tp2Placed && inferred == 1 &&
            unexpectedClosed - explained >= qty * (tp2Frac - 0.05))
            inferred = 2
        val diverged = inferred == tpStage &&
            abs(positionSize - expectedRem) > qty * 0.05
        return TpStageSync(closedActual, inferred, diverged)
    }

    // ═══════════════ 2. НЕТТО БИРЖЕВОГО MAKER-ФИЛА СТУПЕНИ ═══════════════

    /**
     * Нетто частичного закрытия [fracQty] по цене ступени [tpPrice]: валовый
     * ПнЛ направления минус комиссии входа и выхода закрываемой части.
     * А7 (аудит v4.86): ставки параметризованы по факту механики — вход
     * лимитом maker / маркетом taker ([entryFeeRate]), биржевой TP —
     * триггер-маркет taker ([exitFeeRate]). Обратно-совместимый дефолт
     * (exitFeeRate = entryFeeRate) сохраняет прежнюю maker-модель.
     */
    fun exchangeTpPnl(
        entryPrice: Double, tpPrice: Double, fracQty: Double,
        isLong: Boolean,
        entryFeeRate: Double, exitFeeRate: Double = entryFeeRate,
    ): Double {
        val dir = if (isLong) 1.0 else -1.0
        return dir * (tpPrice - entryPrice) * fracQty -
            fracQty * entryPrice * entryFeeRate - fracQty * tpPrice * exitFeeRate
    }

    /**
     * R61 (F-1, ТЗ v2.0 §9.1): нетто восстановленного филла биржевого TP-лимита
     * по факту исполнений биржи: гросс направления от VWAP − оценка входной
     * maker-комиссии − фактическая execFee исполнений.
     */
    /**
     * R63: синхронный сдвиг целевого уровня на величину коррекции входа после
     * усреднения. Доктрина пользователя: TP1/TP2/TP3 подтягиваются на тот же Δ,
     * на который сместилась средняя цена входа (абсолютный сдвиг — ценовая
     * дистанция цели от входа сохраняется). Заменяет прежний пересчёт ×ratio:
     * мультипликация абсолютной цены масштабировала дистанцию пропорционально
     * ratio и для дорогих инструментов сдвигала цели заметно сильнее/слабее
     * реальной коррекции входа.
     */
    fun shiftedLevel(oldEntry: Double, newEntry: Double, level: Double): Double =
        level + (newEntry - oldEntry)

    fun recoveredTpPnl(
        entryPrice: Double, vwap: Double, qty: Double,
        isLong: Boolean, makerFeeRate: Double, execFee: Double,
    ): Double {
        val dir = if (isLong) 1.0 else -1.0
        return dir * (vwap - entryPrice) * qty -
            qty * entryPrice * makerFeeRate - execFee
    }

    // ═══════════════ 3. КОМИССИИ ФИНАЛИЗАЦИИ REAL ═══════════════
    /**
     * Комиссии при финальном закрытии. realizedPnl ордера — уже НЕТТО частичных
     * закрытий лестницы, поэтому из суммарных комиссий execution/list берётся
     * лишь доля ОСТАТКА (пропорц. обороту) — иначе комиссии частей задвоятся.
     * Fallback (нет статистики executions): taker-формула по обороту остатка.
     * Legacy (closedFraction = 0) — полная сумма, как до лестницы.
     */
    fun finalFees(
        execFees: Double?,
        closedFraction: Double,
        qty: Double,
        entryPrice: Double,
        closePrice: Double,
        takerFeeRate: Double,
    ): Double {
        val rem = 1.0 - closedFraction
        return execFees?.takeIf { it > 0 }?.let { it * rem }
            ?: ((qty * rem * entryPrice + qty * rem * closePrice) * takerFeeRate)
    }

    // ═══════════════ 4. МАТЕМАТИКА УСРЕДНЕНИЯ (R36/R38) ═══════════════

    /** Итог усреднения: новый объём/вход, коэффициент сдвига целей, добавки. */
    data class AvgResult(
        val addQty: Double,
        val newQty: Double,
        val newEntry: Double,
        val ratio: Double,        // newEntry / entryPrice — масштаб целей TP
        val addMargin: Double,    // добавка маржи: addQty × addPrice / плечо
        val addFees: Double,      // maker-комиссия добавки
    )

    /**
     * Пересчёт позиции при усредняющей докупке [addFraction]×qty по [addPrice].
     * Цели TP масштабируются на ratio — процентная геометрия лестницы
     * сохраняется. null — докупка невозможна (нулевая доля/цена/объём).
     */
    fun averagedPosition(
        entryPrice: Double,
        qty: Double,
        addPrice: Double,
        addFraction: Double,
        leverage: Int,
        makerFeeRate: Double,
    ): AvgResult? {
        if (addFraction <= 0.0 || addPrice <= 0.0) return null
        val addQty = qty * addFraction
        if (addQty <= 0.0) return null
        val newQty = qty + addQty
        val newEntry = (entryPrice * qty + addPrice * addQty) / newQty
        val ratio = if (entryPrice > 0) newEntry / entryPrice else 1.0
        return AvgResult(
            addQty = addQty, newQty = newQty, newEntry = newEntry, ratio = ratio,
            addMargin = addQty * addPrice / leverage.coerceAtLeast(1),
            addFees = addQty * addPrice * makerFeeRate)
    }
}
