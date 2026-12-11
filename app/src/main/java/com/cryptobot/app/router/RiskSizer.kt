package com.cryptobot.app.router

/**
 * R284 «ЕДИНЫЙ КОНТУР»: САЙЗЕР РИСКА + ПРОФИЛИ ВЫХОДОВ БЛОКА 4.
 *
 * Риск фиксирован планом: r = 0.5% депозита на сделку, объём
 *   qty = r × депозит / дистанция стопа
 * (полная проверка биржевых шагов/плеча/ликвидации — в ScannerRisk.planFromSignal
 * исполнителя; здесь — чистые формулы контура и измеренные профили тейков).
 *
 * Профили Б4 «ЛИМИТНИК» — из замера R283 (атлас 45 сут × 137 монет,
 * отложенная выборка, вход ЛИМИТ НА УРОВНЕ ПУЛА, стоп = закрытие 5м за
 * экстремумом выноса, комиссии мейкер-вход/тейкер-выход):
 *  - ДЕФ (защитный): scale-out 50% @ +0.6% + 50% @ +1.6%, тайм-бокс 90 мин →
 *    +0.330%/сделку, просадка 9.9 (лучшая по риску);
 *  - БАЗА: 100% @ +1.0%, тайм-бокс 60 мин → +0.362%/сделку, просадка 19.2;
 *  - АТАКА: 100% @ +2.0%, тайм-бокс 90 мин → +0.408%/сделку, просадка 26.8.
 * Дефолт — ДЕФ (выбор по просадке, не по голому EV: «нога выходит только
 * в плюс» требует живучести кривой).
 */
object RiskSizer {

    enum class B4Profile(
        val tp1Pct: Double, val tp2Pct: Double,       // дистанции тейков, %
        val tp1Frac: Double, val tp2Frac: Double,     // доли закрытия
        val timeBoxMin: Int,                          // тайм-бокс позиции, минут
        val ruName: String,
    ) {
        DEF(0.6, 1.6, 0.50, 0.50, 90, "ДЕФ 50%@0.6 + 50%@1.6 · 90м"),
        BAZA(1.0, 0.0, 1.00, 0.00, 60, "БАЗА 100%@1.0 · 60м"),
        ATAKA(2.0, 0.0, 1.00, 0.00, 90, "АТАКА 100%@2.0 · 90м");

        companion object {
            fun of(name: String): B4Profile =
                entries.firstOrNull { it.name == name.uppercase() } ?: DEF
        }
    }

    /** Объём от риска: qty = r% × equity / |entry − stop|; 0 — вход/стоп битые. */
    fun riskQty(entry: Double, stop: Double, equityUsdt: Double, riskPct: Double): Double {
        val dist = kotlin.math.abs(entry - stop)
        if (entry <= 0 || dist <= 0 || equityUsdt <= 0 || riskPct <= 0) return 0.0
        return equityUsdt * riskPct / 100.0 / dist
    }

    /** Нетто-% сделки от нотионала входа (учёт исхода в ячейке — как в замере). */
    fun pnlPctOfNotional(netPnlUsdt: Double, qty: Double, entryPrice: Double): Double {
        val notional = qty * entryPrice
        return if (notional > 0) netPnlUsdt / notional * 100.0 else 0.0
    }
}
