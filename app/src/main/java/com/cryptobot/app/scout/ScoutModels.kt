package com.cryptobot.app.scout

/**
 * R92 «Оценка монеты» (проект «Оценка_монеты_проект.docx»): модели паспорта
 * инструмента — пред-торговая оценка во вкладке Bybit. Вся логика чистая JVM
 * (рейтинг, вердикт, сайзинг, сценарии) — покрыта unit-тестами; торговых
 * действий функция не выполняет.
 */

/** Один фактор рейтинга: значение [−1..+1], вес и пояснение для прозрачности. */
data class FactorScore(
    val name: String,
    val weight: Double,
    val value: Double,          // −1..+1 (плюс — «покупательский климат»)
    val note: String,           // «за что начислено» — строка в паспорте
)

/** Вердикт момента входа — «сейчас или ждать» (проект §4.2). */
enum class ScoutVerdict(val ru: String) {
    ENTER_NOW("Входить сейчас"),
    WAIT_PULLBACK("Ждать отката"),
    WAIT_BREAKOUT("Ждать подтверждения пробоя"),
    NO_ENTRY("Не входить"),
}

/** Свинг-уровень с силой (число касаний за историю). */
data class SwingLevel(
    val price: Double,
    val isResistance: Boolean,  // true — сопротивление сверху, false — поддержка снизу
    val touches: Int,
    val source: String,         // «4h», «1D», «BB 1h», «круглый»
)

/** Тип ордера плана входа. */
enum class EntryType(val ru: String) {
    MARKET("рыночный"), LIMIT("лимитный"), STOP("стоп-ордер на пробой"),
}

/** План входа: цена, стоп, три монотонные цели, R:R нетто (с комиссиями). */
data class EntryPlan(
    val isLong: Boolean,
    val entryType: EntryType,
    val entryPrice: Double,
    val stopLoss: Double,
    val tp1: Double, val tp2: Double, val tp3: Double,
    val rrNet1: Double, val rrNet2: Double, val rrNet3: Double,
    val notes: List<String>,
) {
    val stopPct: Double get() = if (entryPrice > 0)
        kotlin.math.abs(entryPrice - stopLoss) / entryPrice else 0.0
}

/** Вероятность и тайминг цели по эмпирике (базовая и «в похожем режиме»). */
data class TargetProb(
    val label: String,          // «TP1», «Стоп», «Безубыток»…
    val price: Double,
    val distPct: Double,        // расстояние от входа/цены, % (со знаком по ходу)
    val prob: Double, val n: Int, val medianHours: Double,
    val condProb: Double, val condN: Int, val condMedianHours: Double,
    val rough: Boolean,         // мало наблюдений — оценка грубая
)

/** Строка таблицы «плечо → маржа → дистанция ликвидации». */
data class LeverageRow(
    val leverage: Int,
    val margin: Double,         // требуемая маржа, USDT
    val liqDistPct: Double,     // дистанция ликвидации, % цены
    val liqDistAtr: Double,     // та же дистанция в ×ATR(1h)
    val recommended: Boolean,
)

/** Размер позиции и плечо — от состояния портфеля (проект §5). */
data class SizingPlan(
    val riskPctEff: Double,     // эффективный риск (после урезания), доля
    val halvedByExposure: Boolean, // урезан вдвое из-за односторонней экспозиции
    val riskUsdt: Double,
    val notional: Double,
    val qty: Double,
    val leverageRec: Int,
    val leverageRows: List<LeverageRow>,
    val valid: Boolean,
    val problems: List<String>, // честные причины невалидности/урезания
    val heatBeforePct: Double,  // открытый риск портфеля до входа, % эквити
    val heatAfterPct: Double,
    val marginAfterPct: Double, // загрузка маржи после входа, % эквити
    val liqDistAtrRec: Double,  // дистанция ликвидации при рекомендованном плече, ×ATR
)

/** Сценарий перспективы суммой в USDT (проект §6.3). */
data class ScenarioRow(
    val title: String,          // «Базовый», «Оптимистичный», «Пессимистичный»
    val probText: String,
    val resultUsdt: Double,
    val timeText: String,
    val note: String,
)

/** Паспорт монеты — итоговый отчёт функции. */
data class ScoutReport(
    val symbol: String,
    val price: Double,
    val atMs: Long,
    val testnet: Boolean,
    val rating: Int,            // CRS 0..100
    val direction: Int,         // +1 ЛОНГ / −1 ШОРТ / 0 — сторона не выбрана
    val quality: Int,           // 0..100 — согласованность факторов
    val factors: List<FactorScore>,
    val regimeRu: String,
    val verdict: ScoutVerdict,
    val verdictDetail: String,
    val cancelCondition: String,
    val plan: EntryPlan?,       // null — направление не выбрано
    val levels: List<SwingLevel>,
    val atr1hAbs: Double,
    val atr1hPct: Double,
    val sizing: SizingPlan?,
    val targets: List<TargetProb>,
    val scenarios: List<ScenarioRow>,
    val notes: List<String>,    // плашки честности и ограничения
    val existingPosition: Boolean,
    val dataWindowHours: Int,   // глубина истории эмпирики (баров 1h)
)
