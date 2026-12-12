package com.cryptobot.app.engine

import com.cryptobot.app.data.Candle

// ═══════════════ IHG-2 — МОДЕЛИ (R301 «ПОЛНЫЙ ЗАПУСК», 7.12.72/vc321) ═══════════════
// IHG-2 — ЕДИНСТВЕННЫЙ движок вкладки «Боты». Никаких теней: каждый бот либо
// СИМ (бумажное исполнение на зеркале портфеля Bybit), либо LIVE (боевые
// ордера PostOnly). Режим выбирает оператор на карточке создания монеты.
//
// Ядро хедж-грида нового поколения:
//  1) единица учёта — ЦИКЛ стороны и ПАРА, а не изолированная нога;
//  2) парный нетто, замороженная маржа и стоимость удержания ножниц — нативны;
//  3) R304: этап C «ТРЕНД-РАЙДЕР» УДАЛЁН навсегда; R305: его функцию «добыча
//     тренда» наследует ТРЕНД-РЕЖИМ самой решётки (Ihg2Regime) — про-тренд
//     сторона работает мейкером на откатах, контр-тренд на паузе режима;
//  4) нейросеть Ihg2Brain управляет параметрами через команды Ihg2Cmd —
//     с полномочиями, но сквозь клампы ядра (экономический пол неприкосновенен);
//  5) LIVE-исполнение: ядро отдаёт действия Ihg2Action менеджеру и принимает
//     филлы обратно по orderLinkId (I2-{L|S}{seq}-E входы, I2-{L|S}-P{seq} TP).
//
// R367 «ДИЕТА ПАРАМЕТРОВ»: класс Ihg2Config упразднён — конфиг контура один
// (IhgConfig в IhgModels.kt, операторские поля), доктрина — IhgDoctrine.
// Recovery-модуль R346 удалён в корне: мартингейл-спасательные выстрелы не
// входят в доктрину; ручной S7-контур R319 «СЛОН» (кнопка оператора) сохранён.

/** R304: ЕДИНАЯ формула базовой маржи ноги — алиас доктрины (паритет «план на
 *  карточке == размер в ядре» держит тест). */
fun ihg2LegMarginBase(autoLegSizing: Boolean, legEquityPct: Double,
                      legMarginUsdt: Double, equity: Double): Double =
    IhgDoctrine.legMarginBase(autoLegSizing, legEquityPct, legMarginUsdt, equity)

/** Статус ноги ядра: выставлен лимит / исполнен (в корзине). */
enum class Ihg2LegStatus { PLACED, FILLED }

/** R305: режим ядра по тренду. ФЛЭТ — решётка добывает обе стороны; ТРЕНД —
 *  только про-тренд сторона мейкером на откатах, контр-тренд входы сняты
 *  режимом. Гистерезис и переключение — в ядре (updateRegime). */
enum class Ihg2Regime { FLAT, TREND_UP, TREND_DOWN, RANGE, UNCERTAIN }

/** Полный план входа, рождённый только мозгом. Цена без этого контракта
 *  не является торговым сигналом и не может создать ордер. */
enum class Ihg2EntryStatus { APPROVED, REJECTED, WAIT }

data class Ihg2EntryDecision(
    val decisionId: String,
    val side: IhgLegSide,
    val regime: Ihg2Regime,
    val setup: String,
    val trigger: String,
    val zoneLow: Double,
    val zoneHigh: Double,
    val limitPrice: Double,
    val triggerPrice: Double,
    val invalidation: Double,
    val target: Double,
    val riskQty: Double,
    val expiresAtMs: Long,
    val probabilityCalibrated: Double,
    val probabilitySamples: Int,
    val expectedValueNet: Double,
    val estimatedCosts: Double,
    val status: Ihg2EntryStatus = Ihg2EntryStatus.APPROVED,
    val why: String = "",
    /** Только ограниченный SIM-холодный старт; не является доказанным edge. */
    val exploration: Boolean = false,
    /** R363: автор решения — атрибуция исходов по авторитетам
     *  ("policy" — ядро/правила, "tcn" — переработка нейроцентра). */
    val author: String = "policy",
)

/** Нога ядра: лимитный вход грида. В LIVE несёт биржевые идентификаторы. */
data class Ihg2Leg(
    val id: Long,                       // последовательность движка
    val side: IhgLegSide,
    var status: Ihg2LegStatus = Ihg2LegStatus.PLACED,
    val limitPrice: Double,             // цена выставленного лимита
    var qty: Double,                    // объём (базовая валюта)
    var fillPrice: Double = 0.0,        // фактическая цена входа (SIM: = limit, maker)
    var placedMs: Long = 0L,
    var filledMs: Long = 0L,
    var feesEntry: Double = 0.0,        // комиссия входа, USDT
    var fundingAlloc: Double = 0.0,     // аллоцированный фандинг ноги, USDT
    var cycleId: Long = 0L,             // цикл стороны, которому принадлежит нога
    // ── LIVE-исполнение (R301) ──
    var linkId: String = "",            // orderLinkId входа: I2-{L|S}{id}-E
    var orderId: String = "",           // orderId на бирже ("" — не выставлен/СИМ)
    var execId: String = "",            // последний учтённый execId (дедуп)
    var adopted: Boolean = false,       // нога синтезирована адопцией позиции с биржи
    // ── неизменяемый паспорт решения мозга (legacy-ноги: пустые/нулевые) ──
    val decisionId: String = "",
    val setup: String = "",
    val trigger: String = "",
    val invalidation: Double = 0.0,
    val target: Double = 0.0,
    val expiresAtMs: Long = 0L,
    val riskQty: Double = 0.0,
    val probability: Double = 0.0,
    val expectedValueNet: Double = 0.0,
    val estimatedCosts: Double = 0.0,
    // Рыночный контекст именно на входе; не подменяется контекстом закрытия.
    val entryTrendDir: Int = 0,
    val entryAtrPct: Double = 0.0,
    val entryRegime: String = "",
    /** R363: автор решения, породившего ногу (атрибуция исходов). */
    val author: String = "",
    /** R363: нога родилась exploration-решением (SIM-холодный старт). */
    val entryExploration: Boolean = false,
)

/** Запись закрытого цикла стороны — единица правды нейросети: честный нетто
 *  круга со всеми издержками и пиковой болью удержания. */
data class Ihg2CycleRecord(
    val side: IhgLegSide,
    val cycleId: Long,
    val openMs: Long,
    val closeMs: Long,
    val legs: Int,
    val gross: Double,                  // суммарный брутто круга
    val fees: Double,                   // комиссии входа+выхода
    val funding: Double,                // фандинг цикла (знаковый)
    val net: Double,                    // gross − fees + funding
    val maxFloatMinus: Double,          // пиковый плавающий минус цикла (боль, ≤0)
    val entryAvg: Double = 0.0,         // средняя входа корзины (метка графика)
    val closePrice: Double = 0.0,       // цена закрытия цикла (метка графика)
    val strategy: String = "DIR",       // DIR / HEDGE: опыт стратегий не смешивается
    val recordId: String = "",          // глобально устойчивая идентичность записи
    val entryTrendDir: Int = 0,
    val entryAtrPct: Double = 0.0,
    val entryRegime: String = "",
    val exitReason: String = "",
    /** R363: автор решения первой ноги цикла ("" — legacy/ручная нога). */
    val author: String = "",
    /** R363: цикл открыт exploration-решением — в вёдрах учится отдельно. */
    val entryExploration: Boolean = false,
)

// ── Единый план кампании: монета → мозг → уровни → HEDGE/S7 ──

enum class Ihg2CampaignPhase { PLAN_LONG, PLAN_SHORT, REQUOTE, MANAGE, PROTECT }

/** Канонический план мозга. decisions — единственный источник уровней: нога
 *  ссылается на decisionId, отдельного несогласованного списка цен нет.
 *  maxLoss/stressLoss — оценки полного сценария до общей инвалидации, а не
 *  обещание максимально возможного убытка при разрыве рынка. */
data class Ihg2CampaignPlan(
    val planId: String,
    val revision: Long,
    val marketRevision: String,
    val createdMs: Long,
    val expiresAtMs: Long,
    val primary: IhgLegSide?,
    val confidence: Double,
    val decisions: List<Ihg2EntryDecision>,
    val basketTpDistPct: Double,
    val maxMarginUsdt: Double,
    val maxLossUsdt: Double,
    val stressLossUsdt: Double,
    val exploration: Boolean,
    val expectedValueNet: Double,
    val estimatedCosts: Double,
    val why: String,
    /** Последняя фактическая перестановка уровней и их число внутри planId. */
    val lastReanchorMs: Long = 0L,
    val reanchorCount: Int = 0,
)

// ── Команды нейросети → ядро (R301: активные полномочия с клампами) ──

sealed class Ihg2Cmd {
    /** Множитель шага решётки (сужение/расширение от ATR-базы). */
    data class SetStepMul(val mul: Double, val why: String) : Ihg2Cmd()
    /** Множитель дистанции единого TP стороны (≥1.0 — пол неприкосновенен). */
    data class SetTpMul(val mul: Double, val why: String) : Ihg2Cmd()
    /** Множитель размера новых ног стороны (null — обе стороны). */
    data class SetLegMul(val side: IhgLegSide?, val mul: Double, val why: String) : Ihg2Cmd()
    /** Одноразовая раздвижка: переякорить пустую/работающую решётку к цене с
     *  ТЕКУЩИМ шагом (якорь корзины с ногами не трогается — доктрина). */
    data class Reanchor(val why: String) : Ihg2Cmd()
    /** Пауза/возобновление новых входов стороны (корзина живёт до TP).
     *  R315-А: пауза — АРЕНДА с самоистечением в ядре; renew=true — молчаливое
     *  продление аренды (без событий и эпизодов), пока прогноз радара жив. */
    data class PauseSide(val side: IhgLegSide, val paused: Boolean, val why: String,
                         val renew: Boolean = false) : Ihg2Cmd()
    /** R310-Г: намерение дозы усреднения зависшей стороны. Мозг решает КОГДА
     *  (зависание + условие по тренду + лимиты), менеджер решает СКОЛЬКО
     *  (Ihg2Dose + PIM-гейт), ядро исполняет. */
    data class ApplyDose(val side: IhgLegSide, val why: String) : Ihg2Cmd()
    /** R316-А: режим ВЫХОДА зависшей стороны. Тейк сжимается к экономическому
     *  полу (безубыток + комиссии + минимальный край): цель корзины меняется
     *  с «урожая» на «освобождение маржи». Терминальный для корзины режим:
     *  снимается только её закрытием, не восстановлением плавающего. */
    data class SetExitMode(val side: IhgLegSide, val on: Boolean, val why: String) : Ihg2Cmd()

    /** Режим рынка — решение мозга, а не механического переключателя ядра. */
    data class SetRegime(val regime: Ihg2Regime, val why: String) : Ihg2Cmd()
    /** Реализация части убыточной корзины по решению мозга. */
    data class Reduce(val side: IhgLegSide, val fraction: Double, val why: String) : Ihg2Cmd()
    /** Амортизация фоссила по решению мозга; ядро повторно проверяет рельсы. */
    data class Amortize(val side: IhgLegSide, val why: String) : Ihg2Cmd()

    /** R340: вместо голых цен мозг передаёт полные планы входа. Пустой список —
     *  WAIT/REJECTED: новых ордеров нет. levels оставлен read-only для UI/тестов. */
    data class SetLadder(val side: IhgLegSide, val decisions: List<Ihg2EntryDecision>,
                         val why: String) : Ihg2Cmd() {
        val levels: List<Double> get() = decisions.map { it.limitPrice }
    }

    /** Атомарная ревизия всей кампании. null означает активный пересчёт/защиту,
     *  а не разрешение ядру торговать по устаревшему плану. */
    data class SetCampaignPlan(
        val plan: Ihg2CampaignPlan?,
        val phase: Ihg2CampaignPhase,
        val nextAction: String,
        val why: String,
    ) : Ihg2Cmd()
}

// ── Действия ядра → менеджер (LIVE-исполнение через BybitApi) ──

sealed class Ihg2Action {
    /** Выставить Limit PostOnly вход ноги (GTC, positionIdx по стороне). */
    data class PlaceEntry(val legId: Long, val side: IhgLegSide, val price: Double,
                          val qty: Double, val linkId: String) : Ihg2Action()
    /** Выставить Limit PostOnly reduceOnly единый TP позиции стороны. */
    data class PlaceTp(val side: IhgLegSide, val price: Double, val qty: Double,
                       val linkId: String) : Ihg2Action()
    /** Отозвать ордер по orderId. */
    data class CancelOid(val orderId: String, val why: String) : Ihg2Action()
    /** Рыночное закрытие ВСЕЙ стороны (парный развод). */
    data class CloseSideMarket(val side: IhgLegSide, val qty: Double,
                               val linkId: String, val why: String) : Ihg2Action()
    /** R310-Г: рыночное ДОЛИВАНИЕ стороны (доза усреднения, тейкер). */
    data class MarketEntry(val side: IhgLegSide, val qty: Double,
                           val linkId: String, val why: String) : Ihg2Action()
    /** Сообщение в журнал. */
    data class Notify(val text: String) : Ihg2Action()
}

/** Состояние одной кампании. Вынесено из конструктора Ihg2State: JVM
 *  ограничивает метод 255 параметрами, а плоский снимок уже находился у
 *  этого системного предела. R367: recovery-автомат удалён в корне. */
data class Ihg2CampaignState(
    val campaignId: Long = 0L,
    val campaignSeq: Long = 0L,
    val campaignStartMs: Long = 0L,
    val campaignRealized0: Double = 0.0,
    val lastCampaignNet: Double = 0.0,
    val cycleRecordSeq: Long = 0L,
    val seenExecIds: List<String> = emptyList(),
    val lastPriceMs: Long = 0L,
    val activePlan: Ihg2CampaignPlan? = null,
    val phase: Ihg2CampaignPhase = Ihg2CampaignPhase.PROTECT,
    val nextAction: String = "жду первый план мозга",
    // R370 П6а: монотонный счётчик обработок SetCampaignPlan ядром. Мозг по
    // его росту узнаёт, что ядро/TCN приняли или отозвали план (канал обратной
    // связи; до R370 мозг HOLD'ил отозванный план до TTL — «слепой HOLD»).
    val planVer: Long = 0L,
)

/** Полный снимок ядра: транзит для UI и персист одним объектом. */
data class Ihg2State(
    val id: String,
    val running: Boolean = false,       // R305: ядро рождается остановленным, оживает activate() после restore
    val liveMode: Boolean = false,      // СИМ/LIVE — бейдж карточки
    val legs: List<Ihg2Leg> = emptyList(),
    val equity0: Double = 1000.0,
    val realizedPnl: Double = 0.0,      // банк закрытых циклов (эквити = equity0 + realizedPnl)
    val fundingPaid: Double = 0.0,      // кассовый счётчик фандинга (знаковый)
    val feesPaidTotal: Double = 0.0,    // комиссии за жизнь ядра
    val mirrorEquity: Double = 0.0,     // СИМ: эквити зеркала портфеля Bybit (0 — слепо)
    val mirrorAvailable: Double = 0.0,  // СИМ: свободная маржа зеркала (реализм маржи)
    // R369 П1: штампуется из конфига каждым emit(); >0 → база эквити ручная, зеркало off
    val simEquityOverrideUsdt: Double = 0.0,
    val lastPrice: Double = 0.0,
    val stepG: Double = 0.0,            // действующий шаг (доля, с множителем мозга)
    // ── контекст (ADX/ATR/фандинг-ставка/направление тренда) ──
    val adx: Double = 0.0,
    val atrPct: Double = 0.0,
    val trendDir: Int = 0,              // −1/0/+1 по DI быстрого ТФ
    val fundingRate8h: Double = 0.0,
    val nextFundingMs: Long = 0L,
    // ── якоря и единые TP сторон ──
    val anchorL: Double = 0.0, val anchorS: Double = 0.0,
    val tpL: Double = 0.0, val tpS: Double = 0.0,
    val tpLinkL: String = "", val tpLinkS: String = "",   // LIVE: linkId единого TP стороны
    val tpOrderIdL: String = "", val tpOrderIdS: String = "",
    // ── живые циклы сторон (накопители до закрытия) ──
    val cycleIdL: Long = 0L, val cycleIdS: Long = 0L,
    val cOpenMsL: Long = 0L, val cOpenMsS: Long = 0L,
    val cLegsL: Int = 0, val cLegsS: Int = 0,
    val cFeesL: Double = 0.0, val cFeesS: Double = 0.0,
    val cFundingL: Double = 0.0, val cFundingS: Double = 0.0,
    val cMaxMinusL: Double = 0.0, val cMaxMinusS: Double = 0.0,
    // ── счёт закрытых циклов ──
    val cyclesClosedL: Int = 0, val cyclesClosedS: Int = 0,
    val cyclesNetL: Double = 0.0, val cyclesNetS: Double = 0.0,
    val cyclesWonL: Int = 0, val cyclesWonS: Int = 0,
    // ── суточные накопители результативности (UTC-сутки; карточка «Боты») ──
    val dayKeyUtc: Long = -1L,
    val dayPnl: Double = 0.0,
    val dayDeals: Int = 0,
    val dayWins: Int = 0,
    val dayEquityAnchor: Double = 0.0,   // нетто-эквити на начале UTC-суток
    val dayAnchorBase: Double = 0.0,     // R414: база эквити, на которой поставлен якорь
    val dayNetPnl: Double = 0.0,         // реализованное + плавающее − издержки за сутки
    val cycles: List<Ihg2CycleRecord> = emptyList(),   // кольцо последних 50
    // ── транзитные метрики тика ──
    val floatL: Double = 0.0, val floatS: Double = 0.0,
    val frzL: Double = 0.0, val frzS: Double = 0.0,
    val qtyL: Double = 0.0, val qtyS: Double = 0.0,
    val avgL: Double = 0.0, val avgS: Double = 0.0,
    val regimeFlat: Boolean = true,
    val lastFundingWindowTs: Long = 0L,
    // ── нейросеть (транзит управления + видимость) ──
    val brainStepMul: Double = 1.0,
    val brainTpMul: Double = 1.0,
    val brainLegMulL: Double = 1.0, val brainLegMulS: Double = 1.0,
    val brainPausedL: Boolean = false, val brainPausedS: Boolean = false,
    // R315-А: аренды пауз (мс эпохи); 0 — нет аренды. Персист для миграции
    // защёлкнутых снимков: легаси true без аренды получает lease на restore
    val brainPauseLUntilMs: Long = 0L, val brainPauseSUntilMs: Long = 0L,
    // R315-D: байесовское вето класса манипуляций радара (исходы R314)
    val outVetoL: Boolean = false, val outVetoS: Boolean = false,
    val brainNote: String = "",         // строка карточки: что мозг делает сейчас
    val brainActs: Int = 0,             // вмешательств за жизнь ядра
    // R343: точный последний вердикт Entry Core по каждой стороне для карточки.
    val brainEntryWhyL: String = "",
    val brainEntryWhyS: String = "",
    val seq: Long = 0L,
    val startMs: Long = 0L,             // первый запуск ядра (возраст бота)
    val events: List<String> = emptyList(),   // кольцо последних 30
    // ── R305: тренд-режим (транзит для карточки и персиста) ──
    val regime: String = Ihg2Regime.FLAT.name,
    // R373: поза контура по уставу (рантайм, выводится из режима каждым emit)
    val posture: String = IhgPosture.FLAT.name,
    val trendBrakeOn: Boolean = false,  // предохранитель тренда активен
    val trendBrakeSide: String = "",    // R315-В: корзина, за которую держится предохранитель
    val trendPulls: Int = 0,            // R306: подтяжки якоря тренд-усреднения за сессию
    // R310-В1: свечи 1м контура (глаза нейросети и график карточки) — рантайм, не персист
    val chartCandles: List<Candle> = emptyList(),
    // R310-Б: крыша/пол якоря от радара-ловушек (рантайм с TTL, не персист)
    val trapCapL: Double = 0.0,
    val trapFloorS: Double = 0.0,
    // R310-Г: дозы усреднения по сторонам за текущую корзину (персист: dsl/dss)
    val dosesL: Int = 0,
    val dosesS: Int = 0,
    // R312-Д: метка последней дозы стороны — кулдаун 30 мин (персист: ldl/lds)
    val lastDoseMsL: Long = 0L,
    val lastDoseMsS: Long = 0L,
    // R313: авторитет направления — структура рынка, не ADX.
    // Согласованность свингов 0..3 (персист: sc), окно разворота после
    // свипа+возврата по сторонам (персист: rvl/rvtl, rvs/rvts),
    // метки структуры для графика "ms|KIND|price" кольцо 12 (персист: se)
    val structConf: Int = 0,
    val revLLevel: Double = 0.0,
    val revLUntilMs: Long = 0L,
    val revSLevel: Double = 0.0,
    val revSUntilMs: Long = 0L,
    val structMarks: List<String> = emptyList(),
    // R314: учёт исходов сигналов структуры — бакеты «w,l» по ключу kind|spike|vwap (персист: os),
    // досье в полёте (персист: op), метка часового аудита (персист: oam),
    // боевые расклады классов для мозга «7/9» (персист: ohl/ohs)
    val outStats: Map<String, String> = emptyMap(),
    val outPending: List<String> = emptyList(),
    val outLastAuditMs: Long = 0L,
    val outHintL: String = "",
    val outHintS: String = "",
    // ── R316 «ВЫХОД ИЗ ЯМЫ» ──
    // А. режим ВЫХОДА стороны: тейк у экономического пола (персист: exl/exs).
    // Терминальный для корзины: снимается только её закрытием
    val exitModeL: Boolean = false,
    val exitModeS: Boolean = false,
    // Г. направление структуры старшего ТФ (персист: htd); 0 — нет данных,
    // гейт первой ноги против HTF неактивен
    val htfDir: Int = 0,
    // В. REDUCE: метка последнего сокращения стороны и счёт за цикл
    // (персист: rdl/rds, rcl/rcs)
    val lastReduceMsL: Long = 0L,
    val lastReduceMsS: Long = 0L,
    val reduceCountL: Int = 0,
    val reduceCountS: Int = 0,
    // ── R317 «КУПОЛ» ──
    // А. уровень портфельного купола (0 штиль … 3 ураган) и направление
    // перегруза (+1 лонги, −1 шорты, 0 нет). Кормится менеджером каждый
    // такт чистой функцией дефицита — без защёлок (персист: dml/dmd)
    val domeLevel: Int = 0,
    val domeDir: Int = 0,
    // ── R319 «СЛОН» — S7 «Выход из ножниц» (ручной контур пользователя) ──
    // Ручной тейк стороны: >0 — цель пользователя, имеет приоритет над
    // авторесчётом retargetTp в обе стороны (выше И ниже средней — осознанный
    // убыток тоже принимается). Сбрасывается закрытием корзины (персист: mtl/mts)
    val manualTpL: Double = 0.0,
    val manualTpS: Double = 0.0,
    // Щит S7: пока контур вооружён, ядро не открывает НОВЫЕ входы обеих сторон
    // и не исполняет автономные парные разводы — монета под рукой пользователя.
    // Управление тейками живых корзин продолжается (персист: s7sh)
    val s7Shield: Boolean = false,
    // ── R318 «ПАРА»: восстановленный контур замка ──
    val fossilL: Boolean = false, val fossilS: Boolean = false,
    val atrDayFrac: Double = 0.0,
    val reentryBlockUntilL: Long = 0L, val reentryBlockUntilS: Long = 0L,
    val reentryBlockDirL: Int = 0, val reentryBlockDirS: Int = 0,
    val fossilsBornL: Int = 0, val fossilsBornS: Int = 0,
    val amortCountL: Int = 0, val amortCountS: Int = 0,
    val amortUsdtL: Double = 0.0, val amortUsdtS: Double = 0.0,
    // ── R340: нетто-эквити и рантайм-глаза мозга (свечи не персистятся) ──
    val estimatedExitCosts: Double = 0.0,
    val netEquityAnchor: Double = 0.0,
    val netEquityPeak: Double = 0.0,
    val invalidationLinkL: String = "",
    val invalidationLinkS: String = "",
    // Единый LIVE-выход стороны (-I/-R/-A/-X): ссылка и неисполненный объём.
    // Старые invalidationLink сохранены для миграции снапшотов ≤vc339.
    val closeLinkL: String = "", val closeLinkS: String = "",
    val closeQtyL: Double = 0.0, val closeQtyS: Double = 0.0,
    val fastCandles: List<Candle> = emptyList(),
    val htfCandles: List<Candle> = emptyList(),
    // ── R346: единая кампания от первой ноги до полного выхода обеих сторон ──
    val campaign: Ihg2CampaignState = Ihg2CampaignState(),
) {
    // read-only проекции сохраняют прежний контракт st.campaignId и пр.
    // для мозга, UI и JSON, не раздувая конструктор Ihg2State.
    val campaignId: Long get() = campaign.campaignId
    val campaignSeq: Long get() = campaign.campaignSeq
    val campaignStartMs: Long get() = campaign.campaignStartMs
    val campaignRealized0: Double get() = campaign.campaignRealized0
    val lastCampaignNet: Double get() = campaign.lastCampaignNet
    val cycleRecordSeq: Long get() = campaign.cycleRecordSeq
    val seenExecIds: List<String> get() = campaign.seenExecIds
    val lastPriceMs: Long get() = campaign.lastPriceMs
    val activeCampaignPlan: Ihg2CampaignPlan? get() = campaign.activePlan
    val campaignPhase: Ihg2CampaignPhase get() = campaign.phase
    val campaignNextAction: String get() = campaign.nextAction
    val campaignPlanVer: Long get() = campaign.planVer

    /** База без результата текущего ядра; realized/float/costs добавляются один раз. */
    fun equityBase(): Double = when {
        liveMode -> if (mirrorEquity > 0) mirrorEquity else equity0
        simEquityOverrideUsdt > 0 -> simEquityOverrideUsdt   // R369 П1: ручной SIM-эквити
        mirrorEquity > 0 -> mirrorEquity
        else -> equity0
    }
    /** Честный текущий результат: floatL/S уже содержат комиссии входа. */
    fun netPnl(): Double = realizedPnl + floatL + floatS + cFundingL + cFundingS - estimatedExitCosts
    fun netEquity(): Double = equityBase() + netPnl()
    fun netPnlSinceAnchor(): Double = if (netEquityAnchor > 0) netEquity() - netEquityAnchor else 0.0
    /** Нетто всей кампании: прошлые реализованные исходы + обе живые ноги +
     *  текущий фандинг − оценка полного выхода. floatL/S уже net of entry fees. */
    fun campaignNet(): Double = if (campaignId <= 0L) 0.0 else
        realizedPnl - campaignRealized0 + floatL + floatS + cFundingL + cFundingS - estimatedExitCosts
}
