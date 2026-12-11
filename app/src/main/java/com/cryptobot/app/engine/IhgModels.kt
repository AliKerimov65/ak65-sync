package com.cryptobot.app.engine


// ═══════════════ INFINITY HEDGE GRID (IHG) — ЕДИНЫЙ КОНФИГ и чистые модели ═══════════════
// R367 «ДИЕТА ПАРАМЕТРОВ» (Этап 4 реанимации IHG-2): IhgConfig и Ihg2Config
// СЛИТЫ в один класс. Это единственный конфиг контура «Боты»: операторская
// карточка (Prefs/UI/Manager) и ядро читают один объект — fromLegacy-прослойка
// упразднена. Доктрина (шаг, комиссии, клампы мозга, тренд-предохранители)
// живёт в IhgDoctrine — код, а не ручка UI. Мёртвые ручки IHG-1 удалены:
// floatBrakePct, pendingLeverage, autoLeverage, fastTrend15m, fundingThresh,
// fundingPausePct, ema200Filter, adxSmaSmooth, avgMaxRounds, avgQtyMult,
// avgDirExposurePct (0 читателей по grep app/src). Recovery-ручки R346
// удалены вместе с recovery-модулем (см. CHANGELOG R367).
//
// Здесь также чистые JVM-утилиты UI/менеджера (вердикт создания,
// стоп-валидация, режим удаления, метка управляемости, модель STOPPED-карточки).

/** Сторона ноги IHG. */
enum class IhgLegSide { LONG, SHORT }


/**
 * ЕДИНЫЙ конфиг IHG-бота (R367): операторские поля карточки создания.
 * Размер ноги — авто (legEquityPct% эквити) или фиксированной маржей USDT.
 * Доктринные константы НЕ являются полями — см. [IhgDoctrine].
 */
data class IhgConfig(
    val id: String,
    val symbol: String,
    // ── экономика оператора ──
    val leverage: Int = 5,              // R185: дефолт 5x; потолок — maxLeverage инструмента
    val maxLeverage: Int = 25,          // максимум по инструменту
    val autoLegSizing: Boolean = true,  // true: нога = legEquityPct% эквити; false: фикс. маржа
    val legEquityPct: Double = 1.5,     // q_leg — доля эквити на ногу, % (ТЗ: 1.5%)
    val legMarginUsdt: Double = 10.0,   // фикс. маржа ноги (autoLegSizing=false)
    val paperMode: Boolean = true,      // true = симуляция; false = боевые ордера Bybit
    val paperEquityUsdt: Double = 1000.0, // виртуальный стартовый баланс (paper)
    // R369 П1: ручной SIM-эквити с ПРИОРИТЕТОМ над зеркалом портфеля Bybit.
    // 0.0 = как раньше (зеркало, если живо; иначе paperEquityUsdt). >0 = сайзинг,
    // потолки и комната маржи считаются от этого значения, зеркало отключено.
    val simEquityOverrideUsdt: Double = 0.0,
    // ── цели и защитные опции оператора ──
    val targetPnlUsdt: Double? = null,  // остановить/сработать при достижении ПнЛ
    val targetAction: Int = 0,          // 0 = стоп; 1 = перезапуск с банком цели; 2 = полное закрытие
    val sideMode: Int = 0,              // 0 = обе стороны; 1 = только ЛОНГ; 2 = только ШОРТ
    val budgetUsdt: Double = 0.0,       // М-2: потолок средств контура IHG, USDT; 0 = весь UTA
    val stopLossOnStopPct: Double = 0.0,  // Ф8: страховочный SL при остановке, %
    val stopLossOnStopAtrMult: Double = 0.0, // Ф8: SL как k×ATR быстрого ТФ (новые боты: 2.0)
    // ── риск-проценты контура (читает нейроцентр как контекст риска) ──
    val dailyLossPct: Double = 10.0,    // R249: дневной стоп −10% эквити UTC
    val grossMarginPct: Double = 35.0,  // max_gross_margin, % эквити (ТЗ)
    val symbolMarginPct: Double = 20.0, // max_symbol_margin, % эквити (ТЗ)
    // ── LIVE-допуск TCN: строго ручной, закреплён за конкретной версией ──
    val neuralLiveEnabled: Boolean = false,
    val neuralLiveModelVersion: String = "",
) {
    /** Проекции единого истины для ядра (бывшие поля Ihg2Config). */
    val liveMode: Boolean get() = !paperMode
    val equity0: Double get() = if (paperEquityUsdt > 0) paperEquityUsdt else 1000.0
}

/**
 * R82 → R167: миграция триггера дневного стопа. Оба исторических дефолта
 * (3.0 эпохи R82 и 4.0 эпохи R167) трактуются как устаревшие
 * и переводятся в 10.0 (R249); явно выставленное пользователем значение,
 * совпадающее со старым дефолтом, неотличимо от него. Любое другое
 * значение — пользовательское, не трогаем. Идемпотентна.
 */
fun ihgMigrateDailyLossPct(v: Double): Double = if (v == 3.0 || v == 4.0) 10.0 else v  // R167/R249: старые дефолты 3%/4% → 10%

/**
 * Ф4 (СПАС-1): метка управляемости символа на экране Bybit — «IHG-бот» только
 * если бот РАБОТАЕТ (статус RUNNING). Остановленный бот даёт пустую метку:
 * позиция не блокируется от «Спасателя» (который честно предупреждает об
 * оставленных на бирже TP — stoppedIhgNote). Чистая функция для юнит-тестов.
 */
internal fun ihgManagedMark(running: Boolean): String = if (running) "IHG-бот" else ""



// ══════════════════════════════════════════════════════════════════════
// RC-2/RC-3 «Оживление IHG» — чистые JVM-модели для UI/менеджера
// (Ф5, Ф13, Ф14, М-3). Без Android-зависимостей — покрываются юнит-тестами.
// ══════════════════════════════════════════════════════════════════════

// ── Ф14: вердикт создания IHG-бота (защита «одна монета = один бот») ──
sealed class IhgCreationVerdict {
    /** Создание разрешено. */
    object Allow : IhgCreationVerdict()
    /** Создание запрещено (кнопка недоступна). */
    data class Block(val reason: String) : IhgCreationVerdict()
    /** На бирже уже есть позиция по символу — предупреждение + создание
     *  только «с адопцией» (ноги подхватятся сверкой позиций, Ф1). */
    data class WarnExchange(val longSize: Double, val shortSize: Double) : IhgCreationVerdict()
}

/** Минимальный набор решений оператора для нового IHG-2 бота.
 *  Setup, триггер, зона, цель и TTL не настраиваются здесь: их строит мозг. */
data class IhgCreationDraft(
    val id: String,
    val symbol: String,
    val paperMode: Boolean = true,
    val paperEquityUsdt: Double = 1000.0,
    val legEquityPct: Double = 1.0,
    val leverage: Int = 5,
    val maxLeverage: Int = 25,
    val targetPnlUsdt: Double? = null,
    val targetAction: Int = 0,
    val stopLossOnStopPct: Double = 0.0,
    val stopLossOnStopAtrMult: Double = 0.0,
)

/** R367: мастер собирает только операторские поля; доктрина — [IhgDoctrine]. */
fun ihgBuildCreationConfig(d: IhgCreationDraft) = IhgConfig(
    id = d.id,
    symbol = d.symbol.trim().uppercase(),
    leverage = d.leverage.coerceIn(1, d.maxLeverage.coerceAtLeast(1)),
    maxLeverage = d.maxLeverage.coerceAtLeast(1),
    autoLegSizing = true,
    legEquityPct = d.legEquityPct.coerceIn(0.1, 10.0),
    legMarginUsdt = 10.0,
    paperEquityUsdt = d.paperEquityUsdt,
    targetPnlUsdt = d.targetPnlUsdt?.takeIf { it.isFinite() && it > 0.0 },
    targetAction = d.targetAction.coerceIn(0, 2),
    paperMode = d.paperMode,
    budgetUsdt = 0.0,
    stopLossOnStopPct = d.stopLossOnStopPct
        .takeIf { it.isFinite() }?.coerceIn(0.0, 20.0) ?: 0.0,
    stopLossOnStopAtrMult = d.stopLossOnStopAtrMult
        .takeIf { it.isFinite() }?.coerceIn(0.0, 5.0) ?: 0.0,
    sideMode = 0,
)

/** Проверка исполнительных ограничений, известных до запуска. Качество входа
 *  здесь не оценивается: это полномочие Entry Core после получения рынка. */
fun ihgCreationConfigError(cfg: IhgConfig, liveEquityUsdt: Double = 0.0): String? {
    if (cfg.symbol.isBlank()) return "Укажите инструмент"
    if (cfg.leverage !in 1..cfg.maxLeverage.coerceAtLeast(1))
        return "Плечо вне допустимого диапазона"
    if (cfg.paperMode && (!cfg.paperEquityUsdt.isFinite() || cfg.paperEquityUsdt <= 0.0))
        return "Виртуальный эквити должен быть больше нуля"
    val knownEquity = if (cfg.paperMode) cfg.paperEquityUsdt else liveEquityUsdt
    if (knownEquity > 0.0) {
        val notionalCap = knownEquity * cfg.legEquityPct / 100.0 * cfg.leverage
        if (notionalCap + 1e-9 < 5.0)
            return "При таком капитале, доле и плече номинал ниже минимума Bybit 5 USDT"
    }
    return null
}

/**
 * Полный persistence-контракт (cfgV=2, R367). Пишутся только операторские
 * поля; доктрина не персистится (живёт в [IhgDoctrine] как код). Чтение
 * обратно-совместимо: ключи legacy-схемы (stepK, gMinPct, recovery* и пр.)
 * без адресата игнорируются opt*-читателями, мёртвые ручки не воскрешают.
 */
fun ihgConfigToJson(b: IhgConfig) = org.json.JSONObject().apply {
    put("cfgV", 2)
    put("id", b.id); put("symbol", b.symbol)
    put("leverage", b.leverage); put("maxLeverage", b.maxLeverage)
    put("autoLegSizing", b.autoLegSizing)
    put("legEquityPct", b.legEquityPct); put("legMarginUsdt", b.legMarginUsdt)
    put("paperEquityUsdt", b.paperEquityUsdt); put("paperMode", b.paperMode)
    put("simEquityOverrideUsdt", b.simEquityOverrideUsdt)   // R369 П1
    put("targetPnlUsdt", b.targetPnlUsdt ?: 0.0)
    put("targetAction", b.targetAction); put("sideMode", b.sideMode)
    put("budgetUsdt", b.budgetUsdt)
    put("stopLossOnStopPct", b.stopLossOnStopPct)
    put("stopLossOnStopAtrMult", b.stopLossOnStopAtrMult)
    put("dailyLossPct", b.dailyLossPct)
    put("grossMarginPct", b.grossMarginPct); put("symbolMarginPct", b.symbolMarginPct)
    put("neuralLiveEnabled", b.neuralLiveEnabled)
    put("neuralLiveModelVersion", b.neuralLiveModelVersion)
}

fun ihgConfigFromJson(o: org.json.JSONObject) = IhgConfig(
    id = o.getString("id"), symbol = o.getString("symbol"),
    leverage = o.optInt("leverage", 5).coerceIn(1, 125),
    maxLeverage = o.optInt("maxLeverage", 25).coerceIn(1, 125),
    autoLegSizing = o.optBoolean("autoLegSizing", true),
    legEquityPct = o.optDouble("legEquityPct", 1.5).coerceIn(0.1, 10.0),
    legMarginUsdt = o.optDouble("legMarginUsdt", 10.0),
    paperEquityUsdt = o.optDouble("paperEquityUsdt", 1000.0),
    paperMode = o.optBoolean("paperMode", true),
    simEquityOverrideUsdt = o.optDouble("simEquityOverrideUsdt", 0.0)
        .coerceIn(0.0, 10_000_000.0),   // R369 П1
    targetPnlUsdt = o.optDouble("targetPnlUsdt", 0.0).takeIf { it > 0.0 },
    targetAction = o.optInt("targetAction", 0).coerceIn(0, 2),
    sideMode = o.optInt("sideMode", 0).coerceIn(0, 2),
    budgetUsdt = o.optDouble("budgetUsdt", 0.0),
    stopLossOnStopPct = o.optDouble("stopLossOnStopPct", 0.0),
    stopLossOnStopAtrMult = o.optDouble("stopLossOnStopAtrMult", 0.0),
    dailyLossPct = ihgMigrateDailyLossPct(o.optDouble("dailyLossPct", 10.0)),
    grossMarginPct = o.optDouble("grossMarginPct", 35.0),
    symbolMarginPct = o.optDouble("symbolMarginPct", 20.0),
    neuralLiveEnabled = o.optBoolean("neuralLiveEnabled", false),
    neuralLiveModelVersion = o.optString("neuralLiveModelVersion", ""),
)

/**
 * Ф14 (Е1): единая проверка перед созданием IHG-бота.
 *
 * Цепочка (порядок важен):
 *  1) IHG-бот по символу уже существует → Block ВСЕГДА (и live, и paper —
 *     «одна монета = один бот» без исключений);
 *  2) по символу работает Acta-бот → Block только для live (paper не трогает
 *     биржу и с Acta не конфликтует);
 *  3) по символу активен РЕАЛЬНЫЙ ордер сканера → Block только для live
 *     (бумажный сканер live-боту не мешает);
 *  4) на бирже есть позиция по символу → WarnExchange только для live
 *     (создание возможно с адопцией после подтверждения пользователем);
 *  5) иначе → Allow.
 *
 * Бумажный сканер ([scannerPaperActive]) в вердикт не входит: paper-контуры
 * изолированы и конфликтов не создают — параметр оставлен в сигнатуре
 * для единообразия вызова из мастера (мастер знает оба флага сканера).
 */
fun ihgCreationVerdict(
    symbol: String,
    newPaper: Boolean,
    ihgSymbols: Set<String>,
    actaRunningSymbols: Set<String>,
    scannerRealActive: Boolean,
    scannerPaperActive: Boolean,
    exchLong: Double,
    exchShort: Double,
): IhgCreationVerdict = when {
    symbol in ihgSymbols ->
        IhgCreationVerdict.Block(
            "IHG-бот по $symbol уже существует — одна монета = один бот")
    !newPaper && symbol in actaRunningSymbols ->
        IhgCreationVerdict.Block(
            "по $symbol работает Acta-бот — конфликт живых контуров на одной паре")
    !newPaper && scannerRealActive ->
        IhgCreationVerdict.Block(
            "по $symbol активен реальный ордер сканера — конфликт живых контуров")
    !newPaper && (exchLong > 0.0 || exchShort > 0.0) ->
        IhgCreationVerdict.WarnExchange(exchLong, exchShort)
    else -> IhgCreationVerdict.Allow
}

// ── Ф5: блок карточки STOPPED-бота «позиции без активного управления» ──
data class IhgStoppedCardModel(
    val positionsCount: Int,        // открытые ноги, оставшиеся без управления
    val floatingUsdt: Double,       // плавающий нетто по последней цене, USDT
    val tpOnExchange: Boolean?,     // TP стоят на бирже: да/нет; null — неизвестно
)

/**
 * Ф5: модель блока для карточки остановленного бота. null — блок не нужен
 * (открытых позиций нет). Плавающий — транзит ядра IHG-2 (floatL + floatS).
 */
fun ihgStoppedCardModel(state: Ihg2State, tpOnExchange: Boolean?): IhgStoppedCardModel? {
    val open = state.legs.filter { it.status == Ihg2LegStatus.FILLED }
    if (open.isEmpty()) return null
    return IhgStoppedCardModel(
        positionsCount = open.size,
        floatingUsdt = state.floatL + state.floatS,
        tpOnExchange = tpOnExchange,
    )
}

// ── Ф8: страховочный стоп позиций на бирже при остановке бота ──
/**
 * Ф8: цена страховочного стопа стороны при остановке live-бота:
 * long — ниже минимального фактического входа −pct%, short — выше
 * максимального +pct%. null — опция выключена (pct ≤ 0) или входов нет.
 */
fun ihgStopLossOnStop(side: IhgLegSide, fills: List<Double>, pct: Double): Double? {
    if (pct <= 0.0 || fills.isEmpty()) return null
    return if (side == IhgLegSide.LONG) fills.min() * (1.0 - pct / 100.0)
        else fills.max() * (1.0 + pct / 100.0)
}

// ── М-3: валидация стопа/тейка бота относительно текущей цены (§5.7.3) ──
/**
 * М-3: до запуска пробника — стоп бота не может стоять ВЫШЕ текущей цены,
 * тейк бота не может стоять НИЖЕ текущей цены (иначе сработают мгновенно).
 * Возвращает текст ошибки или null. Цена 0 (неизвестна) — проверка пропускается.
 */
fun ihgStopTakeError(botStop: Double, botTake: Double, priceNow: Double): String? {
    if (priceNow <= 0.0) return null
    if (botStop > 0.0 && botStop >= priceNow)
        return "Стоп бота ${botStop} выше текущей цены ${priceNow} — сработает " +
            "мгновенно после запуска (§5.7.3). Укажите стоп ниже цены или 0 (выкл.)"
    if (botTake > 0.0 && botTake <= priceNow)
        return "Тейк бота ${botTake} ниже текущей цены ${priceNow} — сработает " +
            "мгновенно после запуска (§5.7.3). Укажите тейк выше цены или 0 (выкл.)"
    return null
}

// ── Ф13: решение об удалении бота с позициями ──
enum class IhgDeleteMode {
    /** Позиций нет — удаление сразу, без диалога. */
    DIRECT,
    /** Есть ноги в позиции — только через диалог с выбором судьбы позиций. */
    DIALOG,
}

/** Ф13: removeBot бота с открытыми ногами — только через диалог (3 ветки в UI). */
fun ihgDeleteMode(hasOpenPositions: Boolean): IhgDeleteMode =
    if (hasOpenPositions) IhgDeleteMode.DIALOG else IhgDeleteMode.DIRECT
