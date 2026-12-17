package com.cryptobot.app.scout

import com.cryptobot.app.data.Candle
import com.cryptobot.app.indicators.EmpiricalEval
import kotlin.math.abs

/**
 * R92 «Оценка монеты» §6: эмпирические вероятности и тайминг целей +
 * три сценария перспективы суммами в USDT. Метод скользящего окна по
 * 1h-истории инструмента (EmpiricalEval) — базовая и условная («в похожем
 * режиме») выборки. Чистая JVM.
 */
object ScoutScenarios {

    // Доли траншей лестницы оценки (Б1-подобная 50/30/20 — унифицировано для паспорта)
    const val FRAC1 = 0.50
    const val FRAC2 = 0.30
    const val FRAC3 = 0.20

    data class Input(
        val c1h: List<Candle>,
        val plan: EntryPlan,
        val sizing: SizingPlan?,      // null — сценарии без USDT (только вероятности)
        val fundingRate: Double,      // доля за 8 ч
        val takerFee: Double,
    )

    data class Out(
        val targets: List<TargetProb>,
        val scenarios: List<ScenarioRow>,
        val notes: List<String>,
    )

    fun build(inp: Input): Out {
        val plan = inp.plan
        val entry = plan.entryPrice
        if (inp.c1h.size < 60 || entry <= 0)
            return Out(emptyList(), emptyList(), listOf("История 1h мала — вероятности не считались"))
        val mask = EmpiricalEval.regimeMask(inp.c1h, 50, 20.0)
        val filter = mask.similarFilter()
        val stopPct = abs(entry - plan.stopLoss) / entry
        val notes = mutableListOf<String>()

        fun target(label: String, price: Double, horizon: Int): TargetProb {
            val tp = abs(price - entry) / entry
            val base = EmpiricalEval.race(inp.c1h, tp, stopPct, plan.isLong, horizon)
            val cond = EmpiricalEval.race(inp.c1h, tp, stopPct, plan.isLong, horizon, filter)
            return TargetProb(
                label = label, price = price,
                distPct = (price - entry) / entry * 100.0 * (if (plan.isLong) 1 else -1),
                prob = base.probTarget, n = base.n, medianHours = base.medianTargetBars,
                condProb = cond.probTarget, condN = cond.n, condMedianHours = cond.medianTargetBars,
                rough = base.rough || cond.rough,
            )
        }
        val t1 = target("TP1", plan.tp1, 72)
        val t2 = target("TP2", plan.tp2, 120)
        val t3 = target("TP3", plan.tp3, 168)
        // стоп: симметричная гонка (цель шорта/лонга меняется местами)
        val tp1Pct = abs(plan.tp1 - entry) / entry
        val stopBase = EmpiricalEval.race(inp.c1h, stopPct, tp1Pct, !plan.isLong, 72)
        val tStop = TargetProb("Стоп", plan.stopLoss,
            (plan.stopLoss - entry) / entry * 100.0 * (if (plan.isLong) 1 else -1),
            stopBase.probTarget, stopBase.n, stopBase.medianTargetBars,
            stopBase.probTarget, stopBase.n, stopBase.medianTargetBars, stopBase.rough)

        val scenarios = mutableListOf<ScenarioRow>()
        val sz = inp.sizing
        if (sz != null && sz.valid && sz.qty > 0) {
            val fees = sz.qty * entry * inp.takerFee * 2.0      // вход+выход taker
            fun gainUsd(tp: Double, frac: Double): Double =
                sz.qty * frac * abs(tp - entry) - fees * frac
            // фандинг за ожидаемое удержание (медиана TP1, минимум 1 окно)
            val holdHours = maxOf(t1.medianHours, 8.0)
            val windows = holdHours / 8.0
            val fundingCost = inp.fundingRate * sz.notional * windows *
                (if (plan.isLong) 1.0 else -1.0)   // >0: лонг платит при положительной ставке
            // пессимистичный: стоп — точный убыток = риск + комиссии + фандинг
            val pess = -(sz.riskUsdt + fees + fundingCost)
            // базовый: EV лестницы по эмпирическим вероятностям
            val ev = gainUsd(plan.tp1, FRAC1) * t1.prob +
                gainUsd(plan.tp2, FRAC2) * t2.prob +
                gainUsd(plan.tp3, FRAC3) * t3.prob +
                pess * tStop.prob
            // оптимистичный: вся лестница
            val opt = gainUsd(plan.tp1, FRAC1) + gainUsd(plan.tp2, FRAC2) + gainUsd(plan.tp3, FRAC3) - fundingCost
            scenarios += ScenarioRow("Базовый (ожидаемый итог)",
                "P(TP1) ${pct(t1.prob)} · P(стоп) ${pct(tStop.prob)} по истории",
                ev, "типично до TP1 ~${t1.medianHours.toInt()} ч",
                "Матожидание лестницы 50/30/20 по эмпирическим частотам, с комиссиями и фандингом")
            scenarios += ScenarioRow("Оптимистичный (все цели)",
                "P(TP3) ${pct(t3.prob)} (в похожем режиме ${pct(t3.condProb)})",
                opt, "медиана до TP3 ~${t3.medianHours.toInt()} ч",
                "Полная лестница TP1→TP2→TP3 при развитии тренда")
            scenarios += ScenarioRow("Пессимистичный (стоп)",
                "P(стоп) ${pct(tStop.prob)}, типично за ~${tStop.medianHours.toInt()} ч",
                pess, "точный убыток = риск + комиссии + фандинг",
                "Цена ошибки известна заранее — стоп обязателен")
            notes += "Суммы сценариев — с комиссиями taker вход+выход и фандингом за ~${windows.toInt()} окн."
        } else {
            notes += "Сайзинг невалиден — сценарии в USDT не посчитаны (см. проблемы размера)"
        }
        if (t1.rough) notes += "Наблюдений мало (n<30) — оценки вероятностей грубые"
        return Out(listOf(t1, t2, t3, tStop), scenarios, notes)
    }

    private fun pct(p: Double): String = "${(p * 100).toInt()}%"
}
