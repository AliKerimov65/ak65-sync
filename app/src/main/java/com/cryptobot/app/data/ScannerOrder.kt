package com.cryptobot.app.data

/**
 * Ордер, открытый из Сканера блоков (R71, ТЗ «антиманипуляция»; R76; R86: + Блок 3):
 * вручную из карточки сигнала или авто-режимом. Живёт в ScannerOrderEngine:
 * Блок 1 — лимитный вход на ретесте (30 мин), SL по mark price за p50-буфером
 * (R76), лестница TP по уставу блока (Б1 — R377: TP1 1R 50% / TP2 пул 50%, TP3 упразднён) с биржевыми reduce-only лимитами, после TP1
 * стоп → безубыток (цена входа); Блок 2 — скальп с узким стопом и тралами
 * сетапов. R76: тайм-стопы позиции удалены полностью (Б1: 4ч/8ч; Б2:
 * 45/180/30 мин) — выход только по SL/TP/тралу/провалу модели/ручному.
 * Персистентность в Prefs.
 */
enum class ScannerOrderSide { LONG, SHORT }
enum class ScannerOrderSource { MANUAL, AUTO }
enum class ScannerOrderMode { PAPER, REAL }

enum class ScannerOrderStatus {
    PENDING_ENTRY,  // R71: лимитный вход Блока 1 на ретесте (снятие через 30 мин, §6.5)
    SENT,           // отправлен на биржу / создаётся
    WORKING,        // позиция открыта, идёт трекинг SL/TP
    CLOSED_TP,      // закрыт по тейк-профиту
    CLOSED_SL,      // закрыт по стоп-лоссу (в т.ч. провал модели §6.6)
    LIQUIDATED,     // ликвидация (paper-симуляция по liqPrice риск-движка)
    CLOSED_MANUAL,  // закрыт вручную из UI (или внешне на бирже)
    CLOSED_TIME,    // R76: для Б1/Б2 только история; R86: тайм-стоп Блока 3 (§2.5) использует
    CLOSED_EXPIRED, // R71: лимит входа не исполнен за 30 мин — снят (§6.5)
    CLOSED_ESCAPE,  // R44–R62: магнит-выход (упразднён — статус только для истории закрытых)
    ERROR;          // ошибка размещения/трекинга

    val isActive: Boolean get() = this == PENDING_ENTRY || this == SENT || this == WORKING
}

data class ScannerOrder(
    val id: String,
    val symbol: String,
    val side: ScannerOrderSide,
    val source: ScannerOrderSource,
    val mode: ScannerOrderMode,
    val leverage: Int,
    val marginUsdt: Double,
    val qty: Double,
    val qtyText: String = "",        // объём строкой по шагу биржи (для reduce-only закрытия REAL)
    val entryPrice: Double,
    val stopLoss: Double,            // SL модели (B1: экстремум ∓ max(p80, 0.4×ATR1h))
    val takeProfit: Double,          // TP1 (совместимость/отчётность)
    val status: ScannerOrderStatus,
    val createdAt: Long,
    val closedAt: Long = 0L,
    val closePrice: Double = 0.0,
    val grossPnl: Double = 0.0,      // брутто-ПнЛ (без комиссий), USDT
    val netPnl: Double = 0.0,        // нетто-ПнЛ (после комиссий), USDT
    val fees: Double = 0.0,          // суммарные комиссии, USDT
    val makerFeeRate: Double = 0.0002,  // ставка входа (paper: maker)
    val takerFeeRate: Double = 0.00055, // ставка выхода (paper: taker)
    val orderId: String = "",        // биржевой id (REAL)
    val note: String = "",           // текст ошибки / пояснение
    val events: List<String> = emptyList(), // журнал событий ордера (старые первыми)
    // ---- Риск-план (поля с дефолтами — старые JSON-записи читаются) ----
    val leverageRequested: Int = leverage, // плечо, запрошенное пользователем/настройками
    val liqPrice: Double? = null,       // ориентир ликвидации (буфер LIQ_BUFFER/плечо)
    val slPct: Double = 0.0,            // дистанция стопа от входа, %
    val tpPct: Double = 0.0,            // дистанция цели (TP3) от входа, %
    val riskNote: String? = null,       // причины риск-плана (понижение плеча и т.п.)
    // ---- R71: принадлежность архитектуре блоков (ТЗ §6–§8; R86: + Блок 3) ----
    val block: String = "B1",           // "B1" антиманипуляция | "B2" скальпер
    val setupId: String = "L1",         // L1/L2/L3 | S1/S2/S3
    val entryClass: String = "IDEAL",   // EARLY/IDEAL/WAIT/LATE на момент входа
    val levelPrice: Double = 0.0,       // уровень пула ликвидности L
    val sweepExtremum: Double = 0.0,    // экстремум выноса
    val fundingAtEntry: Double = 0.0,   // funding на момент входа (для §6.6 мониторинга)
    val riskUsdt: Double = 0.0,         // плановый риск сделки R (дневной стоп −2R, §8.2)
    // ---- Лестница TP (доли ступеней — устав блока; Б1: B1Charter 0.5/0.5/0.0, R377) ----
    val tp1Price: Double? = null,       // цена TP1; null у legacy-ордеров → одиночный TP
    val tp2Price: Double? = null,       // цена TP2
    val tp3Price: Double = 0.0,         // R71: цена TP3 (противоположный пул ликвидности)
    val tp1Frac: Double = 0.40,
    val tp2Frac: Double = 0.35,
    val tp3Frac: Double = 0.25,
    val tpStage: Int = 0,               // ступень лестницы: 0 — до TP1, 1/2 — после TP1/TP2
    val closedFraction: Double = 0.0,   // закрытая доля исходного qty частичными TP (0..1)
    val realizedPnl: Double = 0.0,      // НЕТТО-ПнЛ уже закрытых частей (после их комиссий)
    val beMoved: Boolean = false,       // R76: стоп перенесён после TP1 на БЕЗУБЫТОК (цена входа)
    val postTp1Stop: Double = 0.0,      // уровень стопа после TP1 (вход + круг комиссий, безубыток А6)
    val signalTfMin: Int = 15,          // R76: таймфрейм слежения сигнала (5/15/30 мин)
    val trailExtreme: Double = 0.0,     // экстремум цены с момента армирования трейлинга
    val trailArmed: Boolean = false,    // трейлинг активирован (B1: после TP2; B2 S1: после +0.3%)
    val trailMode: String = "NONE",     // NONE | IGNITION (R281) | S2_RUNNER | legacy: S1_TRAIL | LOWS_1H
    val momentumExtended: Boolean = false, // legacy (R18, доктрина моментума удалена в R71) — всегда false
    // ---- R71: двухуровневая защита стопа (§5.3/§6.6) ----
    val atr15mAbs: Double = 0.0,        // ATR15m на момент планирования
    val atr1hAbs: Double = 0.0,         // ATR1h на момент планирования (трал раннера по 1H)
    // ---- Экстремумы цены за жизнь ордера (аудит эффективности) ----
    val maxSeenPrice: Double = 0.0,     // максимум цены с момента открытия (0 = не зафиксирован)
    val minSeenPrice: Double = 0.0,     // минимум цены с момента открытия (0 = не зафиксирован)
    // ---- legacy-счётчики анти-выноса (доктрина удалена в R71; всегда 0) ----
    val softProbes: Int = 0,
    val hardProbes: Int = 0,
    val avgAdds: Int = 0,               // усреднение удалено в R71 (§6.6 «действий нет»)
    // ---- Экстремумы при ТЕКУЩИХ уровнях TP (аудит MISSED_TP1) ----
    val tpMaxSeen: Double = 0.0,
    val tpMinSeen: Double = 0.0,
    // ---- Биржевые лимитные TP (REAL): страховка исполнения ступеней ----
    val tp1OrderId: String = "",        // id reduce-only лимитного TP1 на бирже ("" = нет, фикс ведёт приложение)
    val tp2OrderId: String = "",        // id reduce-only лимитного TP2 на бирже
    val tp3OrderId: String = "",        // R71: id reduce-only лимитного TP3 (раннер 25%)
    // ---- Качество входа и реалистичность целей ----
    val entryScore: Int = -1,           // оценка точки входа 0..100 (−1 = не рассчитана)
    val tpFeasNote: String? = null,     // реалистичность TP1-TP3
    // ---- R71: лимитный вход Блока 1 (§6.5) ----
    val entryLimitPrice: Double = 0.0,  // цена лимитного входа (0 — маркет-вход, B2 S1)
    val entryDeadlineMs: Long = 0L,     // снятие лимита после 30 мин без фила (Б3: R98 Ж-1 — настройка 30–240 мин)
    val entryOrderId: String = "",      // id лимитного ордера входа на бирже
    val signalId: String = "",          // R98 (Ж-2): id породившего сигнала (перевыставление лимита Б3)
    // ---- R71: сверка защиты с биржей (связь TP/SL) ----
    val lastExchCheckMs: Long = 0L,     // метка последней сверки SL/TP с биржей (троттлинг 5 мин)
    // ---- R79: честное различение «закрытая сделка» vs «лимит так и не исполнен» ----
    val entryFilled: Boolean = true,    // вход исполнен? false = лимит снят/истёк БЕЗ фила —
                                        // сделки не было: не сделка, не «закрытие в ноль»,
                                        // в статистику результата не входит
    // ---- R80: paper-бэкстоп по закрытым 1m-барам (касания TP/SL между WS-тиками) ----
    val lastPaperBarMs: Long = 0L,      // startTime последнего 1m-бара, обработанного бэкстопом
    // ---- R86: Блок 3 «Разворотный скальпер» (ТЗ §2.5) ----
    val timeStopMs: Long = 0L,          // абсолютный дедлайн тайм-стопа Б3 (0 — не армирован/нет)
    val timeStopDurMs: Long = 0L,       // длительность тайм-стопа из сигнала (армирование при филе входа)
    val timeStopExtended: Boolean = false, // продление +0.5×ожид. отработки уже использовано (однократно)
    val atrTfAbs: Double = 0.0,         // ATR рабочего ТФ на момент сигнала (пивот-трал раннера Б3)
    // ---- R91: почасовая автокоррекция TP (притягивание целей к досягаемым) ----
    val workingSinceMs: Long = 0L,      // метка жизни ПОЗИЦИИ (штамп сторожка при первом заходе в WORKING, ≤30 с)
    val tpTightenedHours: Int = 0,      // сколько полных часов автокоррекции уже применено
    // ---- R294-Б: Б4 «ВЫНОС-ЛИМИТ» — профиль риск-лестницы ("" — не Б4/legacy-запись) ----
    val b4Profile: String = "",         // DEF | BAZA | ATAKA — атрибуция замера профилей
) {
    val isActive: Boolean get() = status.isActive
    val isLong: Boolean get() = side == ScannerOrderSide.LONG
    // R86: строгое соответствие блокам (ранее block != "B2" относило Б3 к Б1)
    val isB1: Boolean get() = block == "B1"
    val isB2: Boolean get() = block == "B2"
    val isB3: Boolean get() = block == "B3"
    // R284: Блок 4 — лимитник на пуле ликвидности (единый контур маршрутизатора)
    val isB4: Boolean get() = block == "B4"

    /** Живой брутто-ПнЛ по текущей цене (ПОЛНАЯ позиция; для legacy/отчётности). */
    fun liveGrossPnl(price: Double): Double =
        qty * (price - entryPrice) * (if (isLong) 1.0 else -1.0)

    /** Живой брутто-ПнЛ ОСТАТКА позиции (после частичных закрытий лестницы). */
    fun liveRemainingGross(price: Double): Double =
        qty * (1.0 - closedFraction) * (price - entryPrice) * (if (isLong) 1.0 else -1.0)

    /**
     * Живой нетто-ПнЛ: нетто закрытых частей + брутто остатка − комиссии остатка
     * (вход maker + выход taker, пропорционально (1−closedFraction)).
     */
    fun liveNetPnl(price: Double): Double {
        val rem = 1.0 - closedFraction
        return realizedPnl + liveRemainingGross(price) -
            qty * rem * entryPrice * makerFeeRate - qty * rem * price * takerFeeRate
    }

    fun withEvent(stamped: String): ScannerOrder =
        copy(events = (events + stamped).takeLast(50))
}
