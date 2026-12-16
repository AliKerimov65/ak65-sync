package com.cryptobot.app.engine

import android.content.Context
import com.cryptobot.app.bybit.LivePriceFeed
import com.cryptobot.app.data.Prefs
import com.cryptobot.app.data.PrefsAndroid
import com.cryptobot.app.data.ScannerOrderMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * R293 «ПОЛНОМОЧИЯ» — контроллер торговых полномочий советника R292.
 *
 * Железные инварианты (проверяются на КАЖДОЕ исполнение, второй контур
 * защиты дублируется в ScannerOrderEngine):
 *   - стоп только БЛИЖЕ к цене (никогда не дальше);
 *   - тейк только ближе (v1: фиксация = полное закрытие, частичная —
 *     этап 2 вместе с призраками TAKE_PROFIT);
 *   - размер только МЕНЬШЕ (добавки в советнике структурно отсутствуют —
 *     в словаре Action их нет и быть не может);
 *   - досрочное закрытие всегда разрешено;
 *   - действуют только активные ордера с исполненным входом.
 *
 * R299 «БОЙ БЕЗ ТЕНИ»: СИМУЛЯЦИЯ — полномочия по умолчанию: советник
 * сопровождает каждую бумажную сделку контура до закрытия (симуляция
 * обязана быть верной копией боя, а советник — часть боевого контура).
 * БОЙ (REAL на бирже) — двойной замок: жюри ghost-отчёта
 * champion-challenger (gateOpen по табло призраков) + явная команда
 * оператора (свитч в UI, флаги Prefs OFF по умолчанию). Флаг OFF — боевые
 * позиции советник только наблюдает (журнал).
 *
 * Этап 1: исполнение только для движка CONTOUR (ScannerOrderEngine).
 * IHG и АЦТА — этап 2: сетка и АЦТА требуют своих механик исполнения,
 * их флаги в UI заблокированы с честной пометкой.
 */
object AdvisorPowers {

    // ---- жюри ghost-отчёта (пороги допуска к полномочиям) ----
    const val GATE_MIN_RESOLVED = 30        // исходов призраков минимум
    const val GATE_MAX_AVG_DELTA = -0.05    // средняя дельта не хуже, п.п.
    const val GATE_MIN_ACCURACY = 55.0      // правота не ниже, %

    /** Запас поверх комиссий входа/выхода для стопа безубытка, %. */
    const val BE_FEE_BUFFER_PCT = 0.02

    data class GateCheck(val nameRu: String, val ok: Boolean, val detail: String)

    /** Чек-лист жюри по табло призраков (все три пункта обязательны). */
    fun gateChecks(sc: PositionAdvisor.Scorecard): List<GateCheck> = listOf(
        GateCheck("Исходы призраков", sc.resolved >= GATE_MIN_RESOLVED,
            "${sc.resolved} из $GATE_MIN_RESOLVED"),
        GateCheck("Правота советника", sc.accuracy >= GATE_MIN_ACCURACY,
            "${"%.0f".format(sc.accuracy)}% из ≥ ${"%.0f".format(GATE_MIN_ACCURACY)}%"),
        GateCheck("Средняя дельта выходов", sc.avgDelta <= GATE_MAX_AVG_DELTA,
            "${"%.2f".format(sc.avgDelta)} п.п. из ≤ $GATE_MAX_AVG_DELTA"),
    )

    fun gateOpen(sc: PositionAdvisor.Scorecard): Boolean = gateChecks(sc).all { it.ok }

    // ---- железные инварианты (чистые функции — сердце контроллера) ----

    /** Стоп только ближе. Отсутствие стопа (oldStop ≤ 0) — хуже любого стопа. */
    fun isStopCloser(isLong: Boolean, oldStop: Double, newStop: Double): Boolean {
        if (newStop <= 0.0) return false
        if (oldStop <= 0.0) return true
        return if (isLong) newStop > oldStop else newStop < oldStop
    }

    /** Стоп уже за текущей ценой — сработает мгновенно, такой перенос в вето. */
    fun stopBeyondPrice(isLong: Boolean, newStop: Double, lastPx: Double): Boolean {
        if (newStop <= 0.0 || lastPx <= 0.0) return true
        return if (isLong) newStop >= lastPx else newStop <= lastPx
    }

    /** Стоп безубытка: вход + комиссии входа/выхода + запас (по стороне). */
    fun breakevenStop(isLong: Boolean, entry: Double,
                      makerFee: Double, takerFee: Double): Double {
        if (entry <= 0.0) return 0.0
        val buf = makerFee + takerFee + BE_FEE_BUFFER_PCT / 100.0
        return if (isLong) entry * (1.0 + buf) else entry * (1.0 - buf)
    }

    // ---- состояние ----

    @Volatile private var prefs: Prefs? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile var executedTotal = 0; private set
    @Volatile var vetoedTotal = 0; private set
    @Volatile var lastExecDetail: String = ""; private set

    /** Идемпотентно. Вызывается из PositionAdvisor.attach — единая точка. */
    fun attach(context: Context) {
        if (prefs == null) prefs = PrefsAndroid.from(context.applicationContext)
    }

    /** Флаг полномочий движка (OFF по умолчанию — тень). */
    fun powersOn(engine: String): Boolean =
        prefs?.advisorPowersEnabled(engine) ?: false

    /**
     * Хук из PositionAdvisor.maybePropose (после записи предложения в журнал).
     * НИКОГДА не бросает и не блокирует поток телеметрии.
     */
    fun onProposal(p: PositionAdvisor.Proposal) {
        try {
            if (p.engine != "CONTOUR") return      // этап 1: только контур
            // R299: бумажный ордер — исполняем по умолчанию; боевой ордер
            // на бирже — только за двойным замком (жюри + свитч оператора)
            val eng = ScannerOrderEngine.peek()
            val paperScope = eng?.orders?.value
                ?.firstOrNull { it.id == p.pid }?.mode == ScannerOrderMode.PAPER
            if (!paperScope && !powersOn(p.engine)) return   // БОЙ: только журнал
            scope.launch { runCatching { execute(p) } }
        } catch (_: Throwable) { }
    }

    data class ExecResult(val executed: Boolean, val detail: String)

    /** Исполнение предложения с перепроверкой каждого инварианта. */
    internal suspend fun execute(p: PositionAdvisor.Proposal): ExecResult {
        val eng = ScannerOrderEngine.peek()
            ?: return veto(p, "движок контура не запущен")
        val o = eng.orders.value.firstOrNull { it.id == p.pid }
            ?: return veto(p, "ордер не найден")
        if (!o.isActive) return veto(p, "ордер уже закрыт")
        if (!o.entryFilled) return veto(p, "вход не исполнен — позиции нет")
        return when (p.action) {
            PositionAdvisor.Action.CLOSE_EARLY -> {
                eng.closeOrder(p.pid, note = "🧠 досрочный выход по советнику R293")
                ok(p, "${o.symbol}: досрочный выход исполнен")
            }
            PositionAdvisor.Action.TAKE_PROFIT -> {
                eng.closeOrder(p.pid, note = "🧠 фиксация прибыли по советнику R293")
                ok(p, "${o.symbol}: прибыль зафиксирована (полное закрытие)")
            }
            PositionAdvisor.Action.TIGHTEN_SL -> tighten(eng, p,
                o.isLong, o.entryPrice, o.stopLoss, o.symbol,
                o.makerFeeRate, o.takerFeeRate)
        }
    }

    /** TIGHTEN_SL: стоп к безубытку с комиссиями — и только если он ближе. */
    private suspend fun tighten(eng: ScannerOrderEngine, p: PositionAdvisor.Proposal,
                                isLong: Boolean, entry: Double, curStop: Double,
                                symbol: String, makerFee: Double,
                                takerFee: Double): ExecResult {
        val be = breakevenStop(isLong, entry, makerFee, takerFee)
        if (be <= 0.0) return veto(p, "нет цены входа — безубыток не посчитать")
        if (!isStopCloser(isLong, curStop, be))
            return veto(p, "текущий стоп уже ближе безубытка")
        val px = LivePriceFeed.subscribe(symbol).value.takeIf { it > 0 } ?: p.px
        if (stopBeyondPrice(isLong, be, px))
            return veto(p, "безубыток уже за ценой — стоп не двигаем")
        return if (eng.advisorTightenStop(p.pid, be, "советник R293"))
            ok(p, "$symbol: стоп → безубыток ${"%.8g".format(be)}")
        else veto(p, "движок стоп не принял (уже ближе или отказ биржи)")
    }

    private fun ok(p: PositionAdvisor.Proposal, detail: String): ExecResult {
        executedTotal++
        lastExecDetail = detail
        AdvisorLog.append(AdvisorLog.execLine(p.id, System.currentTimeMillis(),
            p.pid, PositionAdvisor.actionCode(p.action), true, detail))
        return ExecResult(true, detail)
    }

    private fun veto(p: PositionAdvisor.Proposal, why: String): ExecResult {
        vetoedTotal++
        lastExecDetail = "ВЕТО: $why"
        AdvisorLog.append(AdvisorLog.execLine(p.id, System.currentTimeMillis(),
            p.pid, PositionAdvisor.actionCode(p.action), false, why))
        return ExecResult(false, why)
    }

    /** Тестовый сброс (JVM-тесты). */
    internal fun resetForTests() {
        executedTotal = 0; vetoedTotal = 0; lastExecDetail = ""
    }
}
