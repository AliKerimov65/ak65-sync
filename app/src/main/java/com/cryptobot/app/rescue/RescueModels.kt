package com.cryptobot.app.rescue

/**
 * R92 «Спасатель» (проект «Спасатель_проект.docx»): модели советника по
 * открытым позициям во вкладке Bybit — индекс здоровья, сценарии спасения,
 * прогноз с эмпирической оценкой реальности. «Второй пилот»: анализ + план +
 * исполнение только по явной команде пользователя.
 */

/** Один фактор индекса здоровья: значение [−1..+1] относительно направления позиции. */
data class FactorLine(
    val name: String,
    val weight: Double,
    val value: Double,          // −1..+1 (плюс — в пользу позиции)
    val note: String,
)

/** Цель с эмпирической вероятностью и таймингом. */
data class RescueTarget(
    val label: String,          // «Безубыток», «TP1», «Ликвидация»…
    val price: Double,
    val prob: Double, val n: Int, val medianHours: Double,
    val condProb: Double, val condN: Int,
    val rough: Boolean,
)

/** Действие сценария — исполняется ТОЛЬКО после диалога подтверждения. */
sealed class RescueAction {
    abstract val confirmTitle: String
    abstract val confirmLines: List<String>

    /** Установить/подтянуть биржевую защиту (стоп и, опционально, тейк). */
    data class SetProtection(val sl: Double, val tp: Double?, val lines: List<String>) : RescueAction() {
        override val confirmTitle get() = "Установить биржевую защиту"
        override val confirmLines get() = lines
    }

    /** Сократить позицию (частичное закрытие тейкером) + защита остатка. */
    data class Reduce(val qty: Double, val frac: Int, val slAfter: Double, val tpAfter: Double?,
                      val lines: List<String>) : RescueAction() {
        override val confirmTitle get() = "Сократить позицию на $frac%"
        override val confirmLines get() = lines
    }

    /** Усреднение лимитным ордером у сильного уровня + стоп за уровнем. */
    data class Average(val qty: Double, val limitPrice: Double, val slAfter: Double,
                       val lines: List<String>) : RescueAction() {
        override val confirmTitle get() = "Усреднить позицию (ДВОЙНОЙ риск)"
        override val confirmLines get() = lines
    }

    /** Закрыть позицию полностью тейкером. */
    data class CloseAll(val qty: Double, val lines: List<String>) : RescueAction() {
        override val confirmTitle get() = "Закрыть позицию полностью"
        override val confirmLines get() = lines
    }

    /** Замок: встречная рыночная позиция равного объёма (хедж-режим). */
    data class Hedge(val qty: Double, val lines: List<String>) : RescueAction() {
        override val confirmTitle get() = "Поставить замок (хедж)"
        override val confirmLines get() = lines
    }

    /** Разворот: закрыть и открыть встречную позицию (двойное подтверждение). */
    data class Flip(val closeQty: Double, val openQty: Double, val sl: Double,
                    val lines: List<String>) : RescueAction() {
        override val confirmTitle get() = "РАЗВОРОТ позиции (двойное подтверждение)"
        override val confirmLines get() = lines
    }
}

/** Сценарий спасения S0–S6 с числовым планом. */
data class RescueScenario(
    val code: String,           // «S0»..«S6»
    val title: String,
    val summary: String,        // почему предложен / почему нет
    val steps: List<String>,    // план с ценами, объёмами, суммами
    val expectedUsdt: Double?,  // ожидаемый результат (null — не оценивается)
    val probText: String,
    val warn: String?,          // красная плашка
    val action: RescueAction?,  // null — сценарий без действия (S0/недоступен)
    val rank: Double,           // ранжирование: EV × вероятность − штраф риска
    val recommended: Boolean = false,
)

/** Отчёт «Спасателя» по открытой позиции. */
data class RescueReport(
    val symbol: String,
    val atMs: Long,
    val testnet: Boolean,
    // позиция
    val isLong: Boolean, val qty: Double, val entry: Double, val mark: Double,
    val uPnl: Double, val leverage: Double, val liqPrice: Double,
    val exchangeSl: Double, val exchangeTp: Double,
    // здоровье
    val phs: Int,               // 0..100
    val phsLabel: String,       // «конструктивно»/«нейтрально»/«тревожно»/«критично»
    val factors: List<FactorLine>,
    // рынок
    val regimeRu: String,
    val marketLines: List<String>,
    val atr1hAbs: Double,
    val liqDistAtr: Double,
    // цели
    val breakevenNet: Double,   // безубыток нетто (комиссии + фандинг)
    val targets: List<RescueTarget>,
    // сценарии
    val scenarios: List<RescueScenario>,
    val honestyNotes: List<String>,
    val analysisOnly: Boolean,  // позицией управляет бот приложения — действия отключены
    val managedBy: String,      // чем управляется («АЦТА», «IHG», «сканер») — для подписи
    // ── R211-C: входы PIM-shadow (Monte-Carlo прогноз поверх отчёта) ──
    val trendScore: Double = 0.0,     // взвешенный тренд-скор [-1..+1] относительно позиции
    val fundingRate: Double = 0.0,    // ставка фандинга (доля/8ч)
    val probBe72Emp: Double = -1.0,   // эмпирическая P(BE≤72ч) от race (−1 — нет)
    val probBe72EmpN: Int = 0,        // n эмпирики (калибровка MC при n ≥ 30)
)

/**
 * R211-C: отчёт PIM-shadow — Monte-Carlo прогноз позиционного интеллекта
 * (PositionForecast) и рекомендация ветви политики. ТОЛЬКО наблюдение:
 * исполнения нет (ветви WAIT/REDUCE — волны D/E по ТЗ PIM).
 */
data class PimReport(
    val symbol: String,
    val atMs: Long,
    val isLong: Boolean,
    val pBe24: Double,            // P(безубыток ≤24ч)
    val pBe48: Double,
    val pBe72: Double,            // P(безубыток ≤72ч) — главная вероятность
    val pLiq72: Double,           // P(ликвидация раньше безубытка, 72ч)
    val eTimeToBeMin: Double,     // среднее время до безубытка среди достигших, мин
    val eMaxAdverseAtr: Double,   // средняя макс. экскурсия против позиции, ×ATR(1ч)
    val clazzRu: String,          // ВОССТАНОВИМА / ЗАСТОЙ / КРИТИЧНА
    val branch: String,           // AVERAGE / WAIT / REDUCE / HOLD — рекомендация (shadow)
    val liqDistAtr: Double,       // дистанция до ликвидации, ×ATR(1ч) (0 — нет данных)
    val calibNote: String = "",   // «раскалибровка» при расходе MC с эмпирикой > 15 п.п.
)
