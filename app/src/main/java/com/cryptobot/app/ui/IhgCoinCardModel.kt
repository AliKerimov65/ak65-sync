package com.cryptobot.app.ui

import com.cryptobot.app.engine.Ihg2Leg
import com.cryptobot.app.engine.Ihg2LegStatus
import com.cryptobot.app.engine.Ihg2Regime
import com.cryptobot.app.engine.Ihg2State
import com.cryptobot.app.engine.IhgLegSide

/** R343: текст карточки повторяет реальные ветки Ihg2EntryCore, а не старую сетку. */
internal fun ihgRegimeRoute(regime: String): String = when (regime) {
    Ihg2Regime.TREND_UP.name ->
        "TREND_UP · ЛОНГ по откату; ШОРТ только в защищённом окне разворота"
    Ihg2Regime.TREND_DOWN.name ->
        "TREND_DOWN · ШОРТ по откату; ЛОНГ только в защищённом окне разворота"
    Ihg2Regime.RANGE.name ->
        "RANGE · только подтверждённые границы; середина диапазона запрещена"
    Ihg2Regime.UNCERTAIN.name ->
        "UNCERTAIN · только полный план в свежем защищённом окне разворота"
    else -> "режим уточняется · самостоятельного сетапа нет"
}

internal fun ihgHtfDirection(direction: Int): String = when {
    direction > 0 -> "вверх"
    direction < 0 -> "вниз"
    else -> "нейтрально"
}

/**
 * Последний реальный паспорт стороны: сначала по времени решения, затем по id.
 * PLACED — выставленный план, FILLED — паспорт уже открытой позиции. Старые
 * механические лоты без decisionId сюда не попадают и не выдаются за план мозга.
 */
internal fun ihgLatestDecisionLeg(state: Ihg2State, side: IhgLegSide): Ihg2Leg? =
    state.legs.asSequence()
        .filter {
            it.side == side && it.decisionId.isNotBlank() && it.qty > 0 &&
                (it.status == Ihg2LegStatus.PLACED || it.status == Ihg2LegStatus.FILLED)
        }
        .maxWithOrNull(compareBy<Ihg2Leg> { it.placedMs }.thenBy { it.id })
