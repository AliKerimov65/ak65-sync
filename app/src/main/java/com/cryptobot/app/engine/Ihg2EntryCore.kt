package com.cryptobot.app.engine

import com.cryptobot.app.data.Candle
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Результат Entry Core: либо полный APPROVED-план, либо конкретный барьер WAIT/REJECTED. */
data class Ihg2EntryEvaluation(
    val decision: Ihg2EntryDecision?,
    val stage: String,
    val reason: String,
)

/** R340/R342 Directional Entry Core. Чистый расчёт для Ihg2Brain, без часов, ордеров
 *  и собственного состояния. Все данные — закрытые свечи сканера. */
object Ihg2EntryCore {
    const val MIN_FAST_BARS = 36
    const val MIN_HTF_BARS = 30
    const val RISK_PCT_LEARNED = 0.0035
    const val RISK_PCT_NEW = 0.00175
    const val VOL_RISK_PCT = 0.005
    const val SLIPPAGE_FRAC = 0.0002
    const val MIN_ORDER_NOTIONAL = 5.0
    const val REVERSAL_SETUP = "REVERSAL_SWEEP"
    const val HEDGE_SETUP = "HEDGE_MAKER"
    const val HEDGE_TRIGGER = "DUAL_QUOTE"
    const val HEDGE_RISK_PCT_LEARNED = 0.0025
    const val HEDGE_RISK_PCT_NEW = 0.00125
    private const val REVERSAL_WINDOW_MS = 10 * 60_000L

    /** R359: окно жизни хедж-котировки. Прежние 2 бара обрезали исполнение:
     *  уровень в 0,25–3,25 ATR от цены просто не успевал быть коснутым — сутками
     *  ноль fills («ХЕДЖ-ПОИСК … отрицательную сделку не открываю»). Защиту от
     *  протухания дают ежетактовые перепроверки revalidate/decisionValid:
     *  инвалидация, пауза, вето, EV с текущим фандингом и STALE-гейт прогона за котировку. */
    private const val GRID_TTL_MIN_MS = 15 * 60_000L
    private const val HEDGE_TTL_MIN_MS = 30 * 60_000L

    private data class Plan(
        val setup: String, val trigger: String,
        val zoneLow: Double, val zoneHigh: Double,
        val limit: Double, val triggerPrice: Double,
        val invalidation: Double, val target: Double,
        val triggerMs: Long, val barMs: Long,
    )

    private data class PlanOutcome(val plan: Plan? = null, val reason: String)

    /** Промежуточный расчёт сеточной корзины для конкретного набора уровней. */
    private data class GridSizing(
        val limits: List<Double>,
        val invalidation: Double,
        val average: Double,
        val riskUnit: Double,
        val rewardUnit: Double,
        val target: Double,
        val p0: Double,
        val p: Double,
        val fundingUnit: Double,
        val lossCostUnit: Double,
        val qty: Double,
    )

    /** Режим — часть решения мозга. FLAT оставлен только для legacy-снимков. */
    fun classifyRegime(st: Ihg2State, cfg: IhgConfig): Ihg2Regime {
        if (st.fastCandles.size < MIN_FAST_BARS || st.htfCandles.size < MIN_HTF_BARS)
            return Ihg2Regime.UNCERTAIN
        if (st.lastPrice <= 0 || st.atrPct <= 0 || st.adx <= 0) return Ihg2Regime.UNCERTAIN
        if (st.atrPct > max(IhgDoctrine.ATR_PCT_DEFAULT * 3.0, IhgDoctrine.G_MAX_PCT * 1.5))
            return Ihg2Regime.UNCERTAIN
        return when {
            st.structConf >= 2 && st.trendDir == 1 && st.htfDir >= 0 -> Ihg2Regime.TREND_UP
            st.structConf >= 2 && st.trendDir == -1 && st.htfDir <= 0 -> Ihg2Regime.TREND_DOWN
            st.adx <= IhgDoctrine.ADX_FLAT_MAX && st.htfDir == 0 && st.structConf < 2 -> Ihg2Regime.RANGE
            else -> Ihg2Regime.UNCERTAIN
        }
    }

    /** Совместимый контракт для существующих проверок и вызовов. */
    fun buildDecision(
        st: Ihg2State, cfg: IhgConfig, side: IhgLegSide,
        regime: Ihg2Regime, bucket: Ihg2BrainBucket?,
        radarPrecursor: Int, nowMs: Long,
    ): Ihg2EntryDecision? = evaluateDecision(st, cfg, side, regime, bucket, radarPrecursor, nowMs).decision

    /** APPROVED возвращается только после триггера и положительного нетто-EV.
     *  Каждый отказ имеет точную причину для карточки и журнала. */
    fun evaluateDecision(
        st: Ihg2State, cfg: IhgConfig, side: IhgLegSide,
        regime: Ihg2Regime, bucket: Ihg2BrainBucket?,
        radarPrecursor: Int, nowMs: Long,
    ): Ihg2EntryEvaluation {
        preflight(st, side, regime, radarPrecursor, nowMs)?.let { return it }
        val atr = atr(st.fastCandles) ?: return reject(side, regime, "ATR",
            "нет достоверного ATR по закрытым свечам")
        val reversal = usesReversal(regime, side)
        val outcome = if (reversal) reversalPlan(st, side, atr, nowMs) else when (regime) {
            Ihg2Regime.TREND_UP, Ihg2Regime.TREND_DOWN -> trendPlan(st, side, atr)
            Ihg2Regime.RANGE -> rangePlan(st, side, atr)
            else -> PlanOutcome(reason = "режим $regime не имеет торгового сетапа")
        }
        val plan = outcome.plan ?: return reject(side, regime, "SETUP", outcome.reason)
        return radarTag(approvePlan(st, cfg, side, regime, bucket, plan, reversal, nowMs, hedge = false),
            side, radarPrecursor)
    }

    /** R344: тактическая нога единой хедж-кампании. Это не усреднение и не
     *  бессрочный замок: одна нога на сторону, короткий TTL котировки, свой
     *  стоп/тейк и отдельный риск-бюджет. Контртрендовый риск уменьшается. */
    fun evaluateHedgeDecision(
        st: Ihg2State, cfg: IhgConfig, side: IhgLegSide,
        regime: Ihg2Regime, bucket: Ihg2BrainBucket?,
        radarPrecursor: Int, nowMs: Long,
    ): Ihg2EntryEvaluation {
        preflight(st, side, regime, radarPrecursor, nowMs, hedge = true)?.let { return it }
        if (st.atrPct > max(IhgDoctrine.ATR_PCT_DEFAULT * 3.0, IhgDoctrine.G_MAX_PCT * 1.5))
            return reject(side, regime, "VOL", "экстремальная волатильность: парные котировки запрещены")
        val atr = atr(st.fastCandles) ?: return reject(side, regime, "ATR",
            "нет достоверного ATR для хедж-котировки")
        val outcome = hedgePlan(st, side, atr)
        val plan = outcome.plan ?: return reject(side, regime, "HEDGE_SETUP", outcome.reason)
        return radarTag(approvePlan(st, cfg, side, regime, bucket, plan, false, nowMs, hedge = true),
            side, radarPrecursor)
    }

    fun isGridDecision(d: Ihg2EntryDecision): Boolean =
        d.setup == HEDGE_SETUP && d.trigger.startsWith("GRID_")

    /** Многоуровневая кампания оценивается как одна корзина: общая инвалидация,
     *  общий basket-target и один риск-бюджет на все уровни. Каждый уровень всё
     *  равно получает собственный decisionId и независимо проходит TCN/риск-гейт. */
    fun evaluateHedgeGridDecisions(
        st: Ihg2State, cfg: IhgConfig, side: IhgLegSide,
        regime: Ihg2Regime, bucket: Ihg2BrainBucket?,
        radarPrecursor: Int, nowMs: Long,
    ): List<Ihg2EntryEvaluation> {
        val count = IhgDoctrine.MAX_LEGS_PER_SIDE.coerceIn(1, 8)
        if (count == 1) return listOf(evaluateHedgeDecision(
            st, cfg, side, regime, bucket, radarPrecursor, nowMs))
        preflight(st, side, regime, radarPrecursor, nowMs, hedge = true,
            allowBasket = true)?.let { return listOf(it) }
        if (st.atrPct > max(IhgDoctrine.ATR_PCT_DEFAULT * 3.0, IhgDoctrine.G_MAX_PCT * 1.5))
            return listOf(reject(side, regime, "VOL",
                "экстремальная волатильность: сеточная кампания запрещена"))
        val atr = atr(st.fastCandles) ?: return listOf(reject(side, regime, "ATR",
            "нет достоверного ATR для сеточной кампании"))
        val baseOutcome = hedgePlan(st, side, atr)
        val base = baseOutcome.plan ?: return listOf(reject(side, regime,
            "HEDGE_SETUP", baseOutcome.reason))
        val dir = if (side == IhgLegSide.LONG) 1.0 else -1.0
        val spacingAtr = max(0.35, IhgDoctrine.STEP_K)
        // R359: лесенка идёт ВНУТРЬ диапазона от котировки базового плана
        // (край окна, а не mid-price): свип края заполняет первый уровень,
        // углубление — остальные.
        // R369 П3б: ближний уровень подтягивается к цене максимум на 0,30 ATR
        // (боковик пилится у центра, а не только у края окна), с сохранением
        // PostOnly-зазора ≥ 0,05 ATR от текущей цены; дальше края не уходит.
        val l0 = if (st.lastPrice > 0 && atr > 0) {
            val shifted = base.limit + dir * atr * 0.30
            val postOnlyCap = st.lastPrice - dir * atr * 0.05
            if (dir > 0) minOf(shifted, postOnlyCap).coerceAtLeast(base.limit)
            else maxOf(shifted, postOnlyCap).coerceAtMost(base.limit)
        } else base.limit
        val fullLimits = (0 until count).map { level ->
            l0 - dir * atr * (level * spacingAtr)
        }
        val n = (bucket?.n ?: 0).coerceAtLeast(0)
        val riskPct = if (n >= Ihg2Brain.MIN_N) HEDGE_RISK_PCT_LEARNED else HEDGE_RISK_PCT_NEW
        val riskBudget = st.netEquity() * riskPct
        val legMul = if (side == IhgLegSide.LONG) st.brainLegMulL else st.brainLegMulS
        val margin = ihg2LegMarginBase(cfg.autoLegSizing, cfg.legEquityPct,
            cfg.legMarginUsdt, st.netEquity()) * legMul
        val counterRegime = (regime == Ihg2Regime.TREND_UP && side == IhgLegSide.SHORT) ||
            (regime == Ihg2Regime.TREND_DOWN && side == IhgLegSide.LONG)
        val counterHtf = st.htfDir == -(dir.toInt())
        val hedgeMul = when {
            counterRegime && counterHtf -> 0.35
            counterRegime || counterHtf -> 0.50
            else -> 1.0
        }
        val domeMul = if (st.domeLevel == 1 && st.domeDir == dir.toInt()) 0.5 else 1.0

        /** Геометрия/объём/EV корзины для конкретного набора уровней. */
        fun sized(limits: List<Double>): GridSizing? {
            val deepest = limits.last()
            val invalidation = deepest - dir * atr * 0.55
            val average = limits.average()
            val riskUnit = dir * (average - invalidation)
            if (average <= 0.0 || invalidation <= 0.0 || riskUnit <= 0.0) return null
            val rewardUnit = max(atr * 1.15, riskUnit * 2.2)
            val target = average + dir * rewardUnit
            val p0 = riskUnit / (rewardUnit + riskUnit)
            val p = (if (n < Ihg2Brain.MIN_N) p0
                else wilsonLowerBound(bucket?.win ?: 0.5, n)).coerceIn(0.05, 0.95)
            val fundingUnit = max(0.0, dir * st.fundingRate8h) * average
            val lossCostUnit = average * (IhgDoctrine.MAKER_FEE + SLIPPAGE_FRAC) +
                invalidation * IhgDoctrine.TAKER_FEE + fundingUnit
            val m = limits.size
            val qtyRisk = riskBudget / (m * (riskUnit + lossCostUnit))
            val qtyMargin = margin * max(1, cfg.leverage) / average
            val qtyVol = st.netEquity() * VOL_RISK_PCT / (atr * m)
            val qty = min(qtyRisk, min(qtyMargin, qtyVol)) * domeMul * hedgeMul
            return GridSizing(limits, invalidation, average, riskUnit, rewardUnit,
                target, p0, p, fundingUnit, lossCostUnit, qty)
        }

        // R359: объём считаем на полную сетку, затем отбрасываем самые глубокие
        // уровни, которые не дотягивают до минимального номинала, и пересчитываем
        // объём на остаток (риск-бюджет на уровень растёт). Прежний all-or-nothing
        // гейт резал ВСЮ сетку из-за хвоста — на малом эквити входов не было вообще.
        var g = sized(fullLimits)
            ?: return listOf(reject(side, regime, "GEOMETRY",
                "неположительная геометрия сеточной корзины"))
        var trimmed = 0
        while (g.limits.size > 1 && g.limits.last() * g.qty < MIN_ORDER_NOTIONAL) {
            trimmed++
            g = sized(fullLimits.take(fullLimits.size - trimmed))
                ?: return listOf(reject(side, regime, "GEOMETRY",
                    "неположительная геометрия сеточной корзины после обрезки"))
        }
        val limits = g.limits
        val countFit = limits.size
        val qty = g.qty
        if (!qty.isFinite() || qty <= 0.0 || limits.minOf { it * qty } < MIN_ORDER_NOTIONAL)
            return listOf(reject(side, regime, "SIZE",
                "даже ближний уровень сетки ниже минимального номинала $MIN_ORDER_NOTIONAL USDT " +
                "(эквити ${"%.0f".format(st.netEquity())} USDT не тянет хедж-сетку)"))
        val invalidation = g.invalidation
        val target = g.target
        val riskUnit = g.riskUnit
        val rewardUnit = g.rewardUnit
        val p0 = g.p0
        val p = g.p
        val fundingUnit = g.fundingUnit
        val totalQty = qty * countFit
        val expectedExit = p * target + (1.0 - p) * invalidation
        val entryCosts = limits.sumOf { it * qty * (IhgDoctrine.MAKER_FEE + SLIPPAGE_FRAC) }
        val costs = entryCosts + expectedExit * totalQty * IhgDoctrine.TAKER_FEE +
            fundingUnit * totalQty
        val ev = p * rewardUnit * totalQty - (1.0 - p) * riskUnit * totalQty - costs
        val exploring = !cfg.liveMode && n < Ihg2Brain.MIN_N && ev.isFinite() && ev <= 0.0
        if (!ev.isFinite() || ev <= 0.0 && !exploring)
            return listOf(reject(side, regime, "EV",
                "нетто-EV всей сеточной корзины неположительно после издержек"))
        val expires = base.triggerMs + max(6 * base.barMs, GRID_TTL_MIN_MS)
        if (expires <= nowMs) return listOf(reject(side, regime, "TTL",
            "окно сеточной кампании уже истекло"))
        val why = "${side.name} $regime HEDGE_GRID: уровней=$countFit" +
            (if (trimmed > 0) " (обрезано $trimmed ниже минимального номинала)" else "") +
            ", p=${"%.3f".format(p)} (n=$n, p0=${"%.3f".format(p0)}), " +
            "EV корзины=${"%.4f".format(ev)} USDT" +
            if (exploring) " · SIM EXPLORATION, edge не доказан" else ""
        return limits.mapIndexed { index, limit ->
            Ihg2EntryEvaluation(Ihg2EntryDecision(
                decisionId = "${side.name}-$HEDGE_SETUP-${base.triggerMs}-L${index + 1}",
                side = side, regime = regime, setup = HEDGE_SETUP,
                trigger = "GRID_${index + 1}_OF_$countFit",
                zoneLow = limit - atr * 0.20, zoneHigh = limit + atr * 0.20,
                limitPrice = limit, triggerPrice = st.lastPrice,
                invalidation = invalidation, target = target, riskQty = qty,
                expiresAtMs = expires, probabilityCalibrated = p, probabilitySamples = n,
                expectedValueNet = ev / countFit, estimatedCosts = costs / countFit,
                why = why, exploration = exploring,
            ), if (exploring) "EXPLORATION" else "APPROVED", why)
        }.map { radarTag(it, side, radarPrecursor) }
    }

    /** R363 «РАДАР-СОВЕТНИК»: вето радара снято (hit rate 28–32% по журналам
     *  06.12 — не гейт). Подтверждённый радар против входа маркирует решение
     *  тегом RADAR-ADVISORY: исходы по тегу измеряются отдельно, возврат в
     *  accept-гейт — только после доказанного edge на n ≥ 30. */
    private fun radarTag(ev: Ihg2EntryEvaluation, side: IhgLegSide,
        radarPrecursor: Int): Ihg2EntryEvaluation {
        val d = ev.decision ?: return ev
        val dir = if (side == IhgLegSide.LONG) 1 else -1
        if (radarPrecursor != -dir) return ev
        val tag = "RADAR-ADVISORY: вход против подтверждённого радара (вето снято R363)"
        return ev.copy(decision = d.copy(why = d.why + " · " + tag))
    }

    /** Общий экономический паспорт Directional и Hedge: одинаковые EV, издержки,
     *  волатильность, маржа и минимальный номинал. Различаются только риск-бюджет
     *  и TTL стратегии, а не честность расчёта. */
    private fun approvePlan(
        st: Ihg2State, cfg: IhgConfig, side: IhgLegSide,
        regime: Ihg2Regime, bucket: Ihg2BrainBucket?, plan: Plan,
        reversal: Boolean, nowMs: Long, hedge: Boolean,
    ): Ihg2EntryEvaluation {
        if (plan.invalidation <= 0 || plan.target <= 0 || plan.limit <= 0)
            return reject(side, regime, "GEOMETRY", "неположительная цена в геометрии плана")
        val dir = if (side == IhgLegSide.LONG) 1 else -1
        val grossWin = dir * (plan.target - plan.limit)
        val grossLoss = dir * (plan.limit - plan.invalidation)
        val atr = atr(st.fastCandles) ?: return reject(side, regime, "ATR", "ATR потерян при проверке плана")
        if (grossWin <= 0 || grossLoss < atr * 0.20 || grossLoss > atr * 4.0)
            return reject(side, regime, "GEOMETRY",
                "риск до инвалидации вне коридора 0,20–4,00 ATR")
        if (grossWin < grossLoss * 1.8)
            return reject(side, regime, "RR",
                "потенциал до цели меньше 1,8R при текущей инвалидации")

        // До статистики вероятность не выдумывается: p0 — математический порог
        // безубыточности конкретной геометрии. После MIN_N риск может расти только
        // от консервативной нижней Wilson-границы, а не от оптимистичного среднего.
        val n = (bucket?.n ?: 0).coerceAtLeast(0)
        val p0 = grossLoss / (grossWin + grossLoss)
        val p = (if (n < Ihg2Brain.MIN_N) p0
            else wilsonLowerBound(bucket?.win ?: 0.5, n)).coerceIn(0.05, 0.95)
        val expectedExit = p * plan.target + (1.0 - p) * plan.invalidation
        val fundingCost = max(0.0, dir * st.fundingRate8h) * plan.limit
        val costUnit = plan.limit * (IhgDoctrine.MAKER_FEE + SLIPPAGE_FRAC) +
            expectedExit * IhgDoctrine.TAKER_FEE + fundingCost
        val evUnit = p * grossWin - (1.0 - p) * grossLoss - costUnit
        val exploring = !cfg.liveMode && n < Ihg2Brain.MIN_N && evUnit.isFinite() && evUnit <= 0.0
        if (!evUnit.isFinite() || evUnit <= 0.0 && !exploring)
            return reject(side, regime, "EV", "нетто-EV неположительно после комиссий, проскальзывания и фандинга")

        val lossCostUnit = plan.limit * (IhgDoctrine.MAKER_FEE + SLIPPAGE_FRAC) +
            plan.invalidation * IhgDoctrine.TAKER_FEE + fundingCost
        val riskPct = if (hedge) {
            if (n >= Ihg2Brain.MIN_N) HEDGE_RISK_PCT_LEARNED else HEDGE_RISK_PCT_NEW
        } else if (n >= Ihg2Brain.MIN_N) RISK_PCT_LEARNED else RISK_PCT_NEW
        val riskBudget = st.netEquity() * riskPct
        val qtyRisk = riskBudget / (grossLoss + lossCostUnit)
        val legMul = if (side == IhgLegSide.LONG) st.brainLegMulL else st.brainLegMulS
        val margin = ihg2LegMarginBase(cfg.autoLegSizing, cfg.legEquityPct,
            cfg.legMarginUsdt, st.netEquity()) * legMul
        val qtyMargin = margin * max(1, cfg.leverage) / plan.limit
        val qtyVol = st.netEquity() * VOL_RISK_PCT / atr
        val domeMul = if (st.domeLevel == 1 && st.domeDir == dir) 0.5 else 1.0
        val counterRegime = (regime == Ihg2Regime.TREND_UP && side == IhgLegSide.SHORT) ||
            (regime == Ihg2Regime.TREND_DOWN && side == IhgLegSide.LONG)
        val counterHtf = st.htfDir == -dir
        val hedgeMul = if (!hedge) 1.0 else when {
            counterRegime && counterHtf -> 0.35
            counterRegime || counterHtf -> 0.50
            else -> 1.0
        }
        val qty = min(qtyRisk, min(qtyMargin, qtyVol)) * domeMul * hedgeMul
        val ev = evUnit * qty
        if (qty <= 0 || qty * plan.limit < MIN_ORDER_NOTIONAL || !ev.isFinite() ||
            ev <= 0.0 && !exploring)
            return reject(side, regime, "SIZE",
                "объём ниже минимума $MIN_ORDER_NOTIONAL USDT или итоговое EV неположительно")
        val ttl = plan.triggerMs + max(15 * 60_000L, 3 * plan.barMs)
        val expires = when {
            // R359: хедж живёт достаточно для касания котировки; протухание
            // ловят STALE-гейт прогона за котировку, инвалидация и ежетактовый EV-пересчёт.
            hedge -> plan.triggerMs + max(8 * plan.barMs, HEDGE_TTL_MIN_MS)
            reversal -> min(ttl, reversalUntil(st, side))
            else -> ttl
        }
        if (expires <= nowMs)
            return reject(side, regime, "TTL", "срок сетапа и окно исполнения уже истекли")
        val id = "${side.name}-${plan.setup}-${plan.triggerMs}"
        val modeWhy = if (exploring) " · SIM EXPLORATION, edge не доказан" else ""
        val why = "${side.name} $regime ${plan.setup}/${plan.trigger}: " +
            "p=${"%.3f".format(p)} (n=$n, p0=${"%.3f".format(p0)}), " +
            "EV net=${"%.4f".format(ev)} USDT" +
            (if (hedge) ", риск ноги ${"%.3f".format(riskPct * 100)}%, множитель ${"%.2f".format(hedgeMul)}" else "") +
            modeWhy
        return Ihg2EntryEvaluation(Ihg2EntryDecision(
            decisionId = id, side = side, regime = regime,
            setup = plan.setup, trigger = plan.trigger,
            zoneLow = plan.zoneLow, zoneHigh = plan.zoneHigh,
            limitPrice = plan.limit, triggerPrice = plan.triggerPrice,
            invalidation = plan.invalidation, target = plan.target,
            riskQty = qty, expiresAtMs = expires,
            probabilityCalibrated = p, probabilitySamples = n,
            expectedValueNet = ev, estimatedCosts = costUnit * qty, why = why,
            exploration = exploring,
        ), if (exploring) "EXPLORATION" else "APPROVED", why)
    }

    /** Нижняя 95% Wilson-граница для осторожной оценки после накопления опыта. */
    internal fun wilsonLowerBound(winRate: Double, samples: Int): Double {
        if (samples <= 0 || !winRate.isFinite()) return 0.0
        val n = samples.toDouble()
        val p = winRate.coerceIn(0.0, 1.0)
        val z = 1.959963984540054
        val z2 = z * z
        val denominator = 1.0 + z2 / n
        val center = (p + z2 / (2.0 * n)) / denominator
        val margin = z * kotlin.math.sqrt(p * (1.0 - p) / n + z2 / (4.0 * n * n)) / denominator
        return (center - margin).coerceIn(0.0, 1.0)
    }

    /** Безопасный reanchor неисполненного остатка. Общие инвалидация и цель
     *  берутся из FILLED-паспорта, а объём ограничивается минимальным одобренным
     *  риском, номиналом и количеством прежнего остатка. EV и издержки после
     *  изменения геометрии пересчитываются, а не копируются из свежей сетки. */
    fun requoteGridDecision(
        st: Ihg2State, cfg: IhgConfig, side: IhgLegSide,
        regime: Ihg2Regime, fresh: Ihg2EntryDecision,
        anchor: Ihg2EntryDecision, previousRemainder: List<Ihg2EntryDecision>,
        radarPrecursor: Int, nowMs: Long,
    ): Ihg2EntryEvaluation {
        if (fresh.side != side || anchor.side != side || previousRemainder.isEmpty() ||
            previousRemainder.any { it.side != side })
            return reject(side, regime, "LINEAGE", "reanchor получил чужую или пустую lineage")
        val dir = if (side == IhgLegSide.LONG) 1.0 else -1.0
        val limit = fresh.limitPrice
        val grossWin = dir * (anchor.target - limit)
        val grossLoss = dir * (limit - anchor.invalidation)
        if (grossWin <= 0.0 || grossLoss <= 0.0)
            return reject(side, regime, "GEOMETRY",
                "новый уровень вышел за общую инвалидацию/цель исполненной корзины")
        val n = fresh.probabilitySamples.coerceAtLeast(0)
        val p0 = grossLoss / (grossWin + grossLoss)
        val p = (if (n < Ihg2Brain.MIN_N) p0 else fresh.probabilityCalibrated)
            .coerceIn(0.05, 0.95)
        val expectedExit = p * anchor.target + (1.0 - p) * anchor.invalidation
        val fundingCost = max(0.0, dir * st.fundingRate8h) * limit
        val costUnit = limit * (IhgDoctrine.MAKER_FEE + SLIPPAGE_FRAC) +
            expectedExit * IhgDoctrine.TAKER_FEE + fundingCost
        val previousNotional = previousRemainder.minOf { it.riskQty * it.limitPrice }
        val previousLoss = previousRemainder.minOf { d ->
            (dir * (d.limitPrice - d.invalidation) * d.riskQty).coerceAtLeast(0.0) +
                d.estimatedCosts.coerceAtLeast(0.0)
        }
        val lossQty = if (grossLoss + costUnit > 0.0)
            previousLoss / (grossLoss + costUnit) else 0.0
        val qty = minOf(fresh.riskQty, previousRemainder.minOf { it.riskQty },
            previousNotional / limit, lossQty)
        if (!qty.isFinite() || qty <= 0.0 || limit * qty < MIN_ORDER_NOTIONAL)
            return reject(side, regime, "SIZE",
                "reanchor не укладывается в прежний риск/номинал и минимальный ордер")
        val evUnit = p * grossWin - (1.0 - p) * grossLoss - costUnit
        val ev = evUnit * qty
        val exploring = !cfg.liveMode && n < Ihg2Brain.MIN_N && ev.isFinite() && ev <= 0.0
        if (!ev.isFinite() || ev <= 0.0 && !exploring)
            return reject(side, regime, "EV",
                "после reanchor нетто-EV остатка неположительно")
        val candidate = fresh.copy(
            invalidation = anchor.invalidation,
            target = anchor.target,
            riskQty = qty,
            probabilityCalibrated = p,
            expectedValueNet = ev,
            estimatedCosts = costUnit * qty,
            exploration = exploring,
            why = "${fresh.why} · REANCHOR: общий стоп/TP сохранены, риск не расширен",
        )
        return revalidateDecision(st, cfg, side, regime, candidate, radarPrecursor, nowMs)
    }

    /** Удержание ранее одобренного плана между закрытыми свечами и после рестарта.
     *  Это не новый сигнал: все текущие запреты, инвалидация, TTL и нетто-EV
     *  проверяются заново на каждом такте мозга. */
    fun revalidateDecision(
        st: Ihg2State, cfg: IhgConfig, side: IhgLegSide,
        regime: Ihg2Regime, decision: Ihg2EntryDecision,
        radarPrecursor: Int, nowMs: Long,
    ): Ihg2EntryEvaluation {
        val hedge = decision.setup == HEDGE_SETUP
        val grid = isGridDecision(decision)
        preflight(st, side, regime, radarPrecursor, nowMs, hedge,
            allowBasket = grid)?.let { return it }
        if (decision.side != side || decision.regime != regime ||
            decision.status != Ihg2EntryStatus.APPROVED || decision.decisionId.isBlank())
            return reject(side, regime, "REVOKED", "паспорт решения не совпадает с текущим режимом/стороной")
        val reversal = usesReversal(regime, side)
        if (!hedge && ((reversal && decision.setup != REVERSAL_SETUP) ||
            (!reversal && decision.setup == REVERSAL_SETUP)))
            return reject(side, regime, "REVOKED", "тип сетапа не соответствует режиму и окну разворота")
        if (hedge) {
            val currentAtr = atr(st.fastCandles) ?: return reject(side, regime, "ATR",
                "нет ATR для перепроверки хедж-котировки")
            // R359: краевая котировка (hedgePlan §edge) законно живёт на расстоянии
            // |limit − trigger| от центра — до 1,6 ATR. Отзываем, только если цена
            // прошла ЗА котировку дальше 0,5 ATR без исполнения (прогон рынка).
            // Гейт «цель пройдена» для мейкера удалён намеренно: лимит на краю окна
            // касается только после возврата цены, а проход цели — норма диапазона;
            // гейт душил исполнение («ХЕДЖ-ПОИСК» без fills за сутки).
            if (!grid && abs(st.lastPrice - decision.triggerPrice) >
                maxOf(currentAtr, abs(decision.limitPrice - decision.triggerPrice) +
                    currentAtr * 0.5))
                return reject(side, regime, "STALE",
                    "цена прошла за котировку дальше 0,5 ATR без исполнения")
        }
        if (decision.expiresAtMs <= nowMs)
            return reject(side, regime, "TTL", "TTL решения истёк — план отозван")
        if (!decision.riskQty.isFinite() || decision.riskQty <= 0 ||
            !decision.expectedValueNet.isFinite() ||
            decision.expectedValueNet <= 0.0 && !decision.exploration ||
            decision.exploration && cfg.liveMode)
            return reject(side, regime, "EV", "паспорт объёма/EV повреждён или режим исследования недопустим")
        if (decision.zoneLow <= 0 || decision.zoneHigh < decision.zoneLow ||
            decision.limitPrice !in decision.zoneLow..decision.zoneHigh)
            return reject(side, regime, "GEOMETRY", "лимит вышел за паспортную зону — план отозван")
        val dir = if (side == IhgLegSide.LONG) 1 else -1
        val grossWin = dir * (decision.target - decision.limitPrice)
        val grossLoss = dir * (decision.limitPrice - decision.invalidation)
        if (grossWin <= 0 || grossLoss <= 0)
            return reject(side, regime, "GEOMETRY", "инвалидация/цель потеряли геометрию — план отозван")
        if ((side == IhgLegSide.LONG && st.lastPrice <= decision.invalidation) ||
            (side == IhgLegSide.SHORT && st.lastPrice >= decision.invalidation))
            return reject(side, regime, "INVALIDATION", "цена пробила инвалидацию — план отозван")
        val p = decision.probabilityCalibrated.coerceIn(0.05, 0.95)
        val expectedExit = p * decision.target + (1.0 - p) * decision.invalidation
        val fundingCost = max(0.0, dir * st.fundingRate8h) * decision.limitPrice
        val costUnit = decision.limitPrice * (IhgDoctrine.MAKER_FEE + SLIPPAGE_FRAC) +
            expectedExit * IhgDoctrine.TAKER_FEE + fundingCost
        val evUnit = p * grossWin - (1.0 - p) * grossLoss - costUnit
        if (!evUnit.isFinite() || evUnit * decision.riskQty <= 0.0 && !decision.exploration)
            return reject(side, regime, "EV", "при текущем фандинге нетто-EV стало неположительным — план отозван")
        return Ihg2EntryEvaluation(decision, "ACTIVE",
            "${decision.why} · TTL, инвалидация, вето и нетто-EV перепроверены")
    }

    /** Общие вето нового и уже существующего решения. Никакое окно разворота
     *  не отменяет HTF, паузы, радар, купол, риск корзины или S7. */
    private fun preflight(
        st: Ihg2State, side: IhgLegSide, regime: Ihg2Regime,
        radarPrecursor: Int, nowMs: Long, hedge: Boolean = false,
        allowBasket: Boolean = false,
    ): Ihg2EntryEvaluation? {
        if (st.fastCandles.size < MIN_FAST_BARS)
            return reject(side, regime, "DATA",
                "закрытых быстрых свечей ${st.fastCandles.size}/$MIN_FAST_BARS — истории недостаточно")
        if (st.htfCandles.size < MIN_HTF_BARS)
            return reject(side, regime, "DATA",
                "закрытых HTF-свечей ${st.htfCandles.size}/$MIN_HTF_BARS — истории недостаточно")
        if (regime == Ihg2Regime.FLAT)
            return reject(side, regime, "REGIME", "legacy-FLAT не создаёт новых входов")
        if (st.s7Shield) return reject(side, regime, "S7", "щит S7 запрещает новые входы")
        if (st.lastPrice <= 0) return reject(side, regime, "DATA", "нет достоверной последней цены")
        if (st.netEquity() <= 0) return reject(side, regime, "EQUITY", "нетто-эквити неположительно")
        val filled = st.legs.any { it.side == side && it.status == Ihg2LegStatus.FILLED }
        if (filled && !allowBasket) return reject(side, regime, "BASKET",
            "сторона уже имеет FILLED-корзину: веду выход, новый averaging запрещён")
        val paused = if (side == IhgLegSide.LONG) st.brainPausedL else st.brainPausedS
        val veto = if (side == IhgLegSide.LONG) st.outVetoL else st.outVetoS
        if (paused) return reject(side, regime, "PAUSE", "сторона на паузе нейросети")
        if (veto) return reject(side, regime, "OUTCOME", "действует байесовское вето исходов")
        // R363 «РАДАР-СОВЕТНИК»: вето снято. Измеренный hit rate радара 28–32%
        // (журналы 06.12) не даёт права блокировать входы: совет фиксируется в
        // why решения (тег RADAR-ADVISORY) и учитывается в досье исходов R314;
        // возврат в accept-гейт — только после доказанного edge на n ≥ 30.
        val dir = if (side == IhgLegSide.LONG) 1 else -1
        if (!hedge && usesReversal(regime, side)) {
            if (reversalUntil(st, side) <= nowMs || reversalLevel(st, side) <= 0)
                return reject(side, regime, "REVERSAL",
                    "нет свежего sweep/reclaim окна: режим сам по себе вход не разрешает")
        } else if (!hedge && ((regime == Ihg2Regime.TREND_UP && side != IhgLegSide.LONG) ||
            (regime == Ihg2Regime.TREND_DOWN && side != IhgLegSide.SHORT)))
            return reject(side, regime, "REGIME", "сторона запрещена текущим трендом")
        if (!hedge && st.htfDir == -dir)
            return reject(side, regime, "HTF", "структура старшего ТФ против входа; окно её не отменяет")
        if (st.trendBrakeOn && st.trendBrakeSide == side.name)
            return reject(side, regime, "BRAKE", "предохранитель тренда закрыл новые входы стороны")
        if (st.domeLevel >= 3 || (st.domeLevel >= 2 && st.domeDir == dir))
            return reject(side, regime, "DOME", "портфельный купол закрыл новое направление")

        val until = if (side == IhgLegSide.LONG) st.reentryBlockUntilL else st.reentryBlockUntilS
        val blockDir = if (side == IhgLegSide.LONG) st.reentryBlockDirL else st.reentryBlockDirS
        if (!hedge && Ihg2Policy.reentryBlocked(until, blockDir, nowMs, st.trendDir, st.htfDir))
            return reject(side, regime, "REENTRY", "кулдаун повторного входа ещё активен")
        // Нетто-кап Решения 2 архитектурного аудита 01.12.2026 (vc355) здесь
        // НЕ продублирован намеренно: единственная точка enforcement — decisionValid
        // ядра (Ihg2Engine) с ПЛАНОВЫМ номиналом legQty. Ранняя фильтрация на
        // этапе оценки была бы прокси-сайзингом и резала бы легитимные входы.
        return null
    }

    private fun usesReversal(regime: Ihg2Regime, side: IhgLegSide): Boolean = when (regime) {
        Ihg2Regime.UNCERTAIN -> true
        Ihg2Regime.TREND_UP -> side == IhgLegSide.SHORT
        Ihg2Regime.TREND_DOWN -> side == IhgLegSide.LONG
        else -> false
    }

    private fun reversalUntil(st: Ihg2State, side: IhgLegSide): Long =
        if (side == IhgLegSide.LONG) st.revLUntilMs else st.revSUntilMs

    private fun reversalLevel(st: Ihg2State, side: IhgLegSide): Double =
        if (side == IhgLegSide.LONG) st.revLLevel else st.revSLevel

    private fun reject(side: IhgLegSide, regime: Ihg2Regime, stage: String, detail: String) =
        Ihg2EntryEvaluation(null, stage, "${side.name} $regime · $stage: $detail")

    /** Свежий sweep/reclaim + последующее закрытое подтверждение → PostOnly retest.
     *  Уровень окна — цена возврата; сам снос находим на закрытых барах, поэтому
     *  план не зависит от того, успела ли после события закрыться ещё одна свеча. */
    private fun reversalPlan(st: Ihg2State, side: IhgLegSide, atr: Double, nowMs: Long): PlanOutcome {
        val cs = st.fastCandles
        val n = cs.size
        if (n < MIN_FAST_BARS) return PlanOutcome(reason = "недостаточно баров для разворотного сетапа")
        val until = reversalUntil(st, side)
        val level = reversalLevel(st, side)
        if (until <= nowMs || level <= 0) return PlanOutcome(reason = "окно разворота истекло или не задано")
        val isLong = side == IhgLegSide.LONG
        val dir = if (isLong) 1 else -1
        val barMs = if (n >= 2) (cs.last().startTime - cs[n - 2].startTime).coerceAtLeast(60_000L)
            else 15 * 60_000L
        val eventMs = until - REVERSAL_WINDOW_MS
        val tol = max(atr * 0.15, level * 0.000001)
        val trigger = cs.withIndex().lastOrNull { (_, c) ->
            c.startTime >= eventMs - barMs && abs(c.close - level) <= tol &&
                (if (isLong) c.low < level && c.close >= level - tol
                else c.high > level && c.close <= level + tol)
        } ?: return PlanOutcome(reason = "в закрытых барах не найден sweep/reclaim уровня возврата")
        val after = cs.subList(trigger.index + 1, n)
        if (after.isEmpty()) return PlanOutcome(reason = "жду закрытое подтверждение после sweep/reclaim")
        val confirmed = after.any { if (isLong) it.close > level else it.close < level }
        if (!confirmed) return PlanOutcome(reason = "после возврата нет закрытого follow-through")
        val limit = if (isLong) min(level - atr * 0.05, st.lastPrice - atr * 0.02)
            else max(level + atr * 0.05, st.lastPrice + atr * 0.02)
        val zoneLow = if (isLong) level - atr * 0.75 else level - atr * 0.25
        val zoneHigh = if (isLong) level + atr * 0.25 else level + atr * 0.75
        if (limit < zoneLow || limit > zoneHigh)
            return PlanOutcome(reason = "PostOnly-ретест вне зоны возврата")
        if ((isLong && limit >= st.lastPrice) || (!isLong && limit <= st.lastPrice))
            return PlanOutcome(reason = "текущая цена не оставляет PostOnly-геометрию ретеста")
        val path = cs.subList(trigger.index, n)
        val invalidation = if (isLong) min(path.minOf { it.low }, zoneLow) - atr * 0.50
            else max(path.maxOf { it.high }, zoneHigh) + atr * 0.50
        val risk = dir * (limit - invalidation)
        if (risk <= 0) return PlanOutcome(reason = "инвалидация не оставляет положительного риска")
        if ((isLong && st.lastPrice <= invalidation) || (!isLong && st.lastPrice >= invalidation))
            return PlanOutcome(reason = "цена уже пробила инвалидацию разворота")
        val target = limit + dir * risk * 2.2
        return PlanOutcome(Plan(REVERSAL_SETUP, "SWEEP_RECLAIM", zoneLow, zoneHigh,
            limit, after.first().close, invalidation, target, trigger.value.startTime, barMs), "")
    }

    /** BOS → pullback → sweep/reclaim ИЛИ micro-BOS → PostOnly retest. */
    private fun trendPlan(st: Ihg2State, side: IhgLegSide, atr: Double): PlanOutcome {
        val cs = st.fastCandles
        val n = cs.size
        if (n < MIN_FAST_BARS) return PlanOutcome(reason = "недостаточно баров для BOS/retest")
        val isLong = side == IhgLegSide.LONG
        val dir = if (isLong) 1 else -1
        val lookback = 12
        var bos = -1
        var level = 0.0
        val start = max(lookback, n - 12)
        for (i in start until n - 1) {
            val prior = cs.subList(i - lookback, i)
            val candidate = if (isLong) prior.maxOf { it.high } else prior.minOf { it.low }
            val tol = atr * 0.10
            val broken = if (isLong) cs[i].close > candidate + tol else cs[i].close < candidate - tol
            val wasInside = if (isLong) cs[i - 1].close <= candidate + tol else cs[i - 1].close >= candidate - tol
            if (broken && wasInside) { bos = i; level = candidate }
        }
        if (bos < 0) return PlanOutcome(reason = "в последних 12 барах нет закрытого BOS")
        if (bos >= n - 1) return PlanOutcome(reason = "BOS на последнем баре ещё не имеет pullback/trigger")
        val after = cs.subList(bos + 1, n)
        val pullback = if (isLong) after.any { it.low <= level + atr * 0.50 }
            else after.any { it.high >= level - atr * 0.50 }
        if (!pullback) return PlanOutcome(reason = "после BOS ещё нет pullback к уровню")
        val last = cs.last()
        val sweep = if (isLong)
            last.low < level && last.close > level && last.close > last.open
        else last.high > level && last.close < level && last.close < last.open
        val micro = if (isLong)
            last.close > last.open && last.close > max(cs[n - 2].high, cs[n - 3].high)
        else last.close < last.open && last.close < min(cs[n - 2].low, cs[n - 3].low)
        if (!sweep && !micro) return PlanOutcome(reason = "на последнем закрытом баре нет sweep/reclaim или micro-BOS")
        val limit = if (isLong) min(level - atr * 0.05, st.lastPrice - atr * 0.02)
            else max(level + atr * 0.05, st.lastPrice + atr * 0.02)
        val zoneLow = if (isLong) level - atr * 0.75 else level - atr * 0.25
        val zoneHigh = if (isLong) level + atr * 0.25 else level + atr * 0.75
        if (limit < zoneLow || limit > zoneHigh) return PlanOutcome(reason = "PostOnly-лимит вне зоны ретеста")
        if ((isLong && limit >= st.lastPrice) || (!isLong && limit <= st.lastPrice))
            return PlanOutcome(reason = "текущая цена не оставляет PostOnly-вход")
        val invalidation = if (isLong)
            min(after.minOf { it.low }, zoneLow) - atr * 0.50
        else max(after.maxOf { it.high }, zoneHigh) + atr * 0.50
        val risk = dir * (limit - invalidation)
        if (risk <= 0) return PlanOutcome(reason = "инвалидация не оставляет положительного риска")
        val target = limit + dir * risk * 2.2
        val barMs = if (n >= 2) (cs.last().startTime - cs[n - 2].startTime).coerceAtLeast(60_000L)
            else 15 * 60_000L
        return PlanOutcome(Plan("BOS_RETEST", if (sweep) "SWEEP_RECLAIM" else "MICRO_BOS",
            zoneLow, zoneHigh, limit, last.close, invalidation, target, last.startTime, barMs), "")
    }

    /** RANGE: только граница и подтверждение; середина не создаёт решения. */
    private fun rangePlan(st: Ihg2State, side: IhgLegSide, atr: Double): PlanOutcome {
        val cs = st.fastCandles
        val n = cs.size
        if (n < MIN_FAST_BARS) return PlanOutcome(reason = "недостаточно баров для RANGE-границ")
        val base = cs.subList(n - 34, n - 2)
        val support = base.minOf { it.low }
        val resistance = base.maxOf { it.high }
        if (resistance - support < atr * 2.0)
            return PlanOutcome(reason = "диапазон уже 2 ATR: нет пространства для защищённого входа")
        val last = cs.last()
        val isLong = side == IhgLegSide.LONG
        val recent = cs.takeLast(3)
        val near = if (isLong) recent.any { it.low <= support + atr * 0.25 }
            else recent.any { it.high >= resistance - atr * 0.25 }
        if (!near) return PlanOutcome(reason = "цена не у подтверждённой границы; середина RANGE запрещена")
        val sweep = if (isLong) last.low < support && last.close > support && last.close > last.open
            else last.high > resistance && last.close < resistance && last.close < last.open
        val micro = if (isLong) last.close > last.open && last.close > cs[n - 2].high
            else last.close < last.open && last.close < cs[n - 2].low
        if (!sweep && !micro)
            return PlanOutcome(reason = "у границы нет sweep/reclaim или micro-BOS на последнем закрытом баре")
        if ((isLong && st.lastPrice > support + atr) || (!isLong && st.lastPrice < resistance - atr))
            return PlanOutcome(reason = "цена уже ушла от границы дальше 1 ATR")
        val limit = if (isLong) support + atr * 0.10 else resistance - atr * 0.10
        if ((isLong && limit >= st.lastPrice) || (!isLong && limit <= st.lastPrice))
            return PlanOutcome(reason = "текущая цена не оставляет PostOnly-ретест границы")
        val invalidation = if (isLong) support - atr * 0.75 else resistance + atr * 0.75
        val target = (support + resistance) / 2.0
        val zoneLow = if (isLong) support - atr * 0.25 else resistance - atr * 0.50
        val zoneHigh = if (isLong) support + atr * 0.50 else resistance + atr * 0.25
        val barMs = (cs.last().startTime - cs[n - 2].startTime).coerceAtLeast(60_000L)
        return PlanOutcome(Plan(if (isLong) "RANGE_LOW_RETEST" else "RANGE_HIGH_RETEST",
            if (sweep) "SWEEP_RECLAIM" else "MICRO_BOS",
            zoneLow, zoneHigh, limit, last.close, invalidation, target, last.startTime, barMs), "")
    }

    /** Парная котировка. R359: котировка ставится НА КРАЙ локального окна
     *  (поддержка для ЛОНГ / сопротивление для ШОРТ), а не в середине — мейкер
     *  добывает край диапазона: касаний больше (свип за край заполняет лимит),
     *  цена входа лучше, манипуляция «вынос-возврат» работает на нас.
     *  План рождается на последнем закрытом баре; центр фиксируется в паспорте.
     *  Если цена уже прижата к краю — честный fallback на котировку от центра. */
    private fun hedgePlan(st: Ihg2State, side: IhgLegSide, atr: Double): PlanOutcome {
        val cs = st.fastCandles
        val n = cs.size
        if (n < MIN_FAST_BARS) return PlanOutcome(reason = "недостаточно баров для хедж-кампании")
        val window = cs.takeLast(24)
        val width = window.maxOf { it.high } - window.minOf { it.low }
        // R369 П3а: полноценный двусторонний грид и в узком боковике (UNCERTAIN):
        // порог окна 1,5 → 1,2 ATR — в пиле кампания вооружается, а не ждёт тренда.
        if (width < atr * 1.2)
            return PlanOutcome(reason = "локальный ход уже 1,2 ATR: пространства для двусторонней работы нет")
        val center = st.lastPrice
        if (center <= 0) return PlanOutcome(reason = "нет центра хедж-котировки")
        val isLong = side == IhgLegSide.LONG
        val dir = if (isLong) 1 else -1
        val edge = if (isLong) window.minOf { it.low } + atr * 0.10
            else window.maxOf { it.high } - atr * 0.10
        // Край должен оставлять PostOnly-пространство; иначе — fallback от центра.
        val anchored = if (isLong) edge < center - atr * 0.05 else edge > center + atr * 0.05
        val limit = if (anchored) edge else center - dir * atr * 0.25
        val invalidation = if (anchored) {
            if (isLong) window.minOf { it.low } - atr * 0.45
            else window.maxOf { it.high } + atr * 0.45
        } else limit - dir * atr * 0.55
        val target = if (anchored) {
            val opposite = if (isLong) window.maxOf { it.high } - atr * 0.05
                else window.minOf { it.low } + atr * 0.05
            if (isLong) min(opposite, limit + atr * 1.60)
            else max(opposite, limit - atr * 1.60)
        } else limit + dir * atr * 1.15
        val zoneLow = limit - atr * 0.20
        val zoneHigh = limit + atr * 0.20
        if (limit <= 0 || invalidation <= 0 || target <= 0)
            return PlanOutcome(reason = "неположительная геометрия хедж-котировки")
        val barMs = (cs.last().startTime - cs[n - 2].startTime).coerceAtLeast(60_000L)
        return PlanOutcome(Plan(HEDGE_SETUP, HEDGE_TRIGGER, zoneLow, zoneHigh,
            limit, center, invalidation, target, cs.last().startTime, barMs), "")
    }

    /** ATR(14) по закрытым барам с учётом истинного диапазона. */
    fun atr(cs: List<Candle>, period: Int = 14): Double? {
        if (cs.size <= period) return null
        val trs = ArrayList<Double>(cs.size - 1)
        for (i in 1 until cs.size) {
            val c = cs[i]; val pc = cs[i - 1].close
            trs += max(c.high - c.low, max(abs(c.high - pc), abs(c.low - pc)))
        }
        return trs.takeLast(period).average().takeIf { it > 0 && it.isFinite() }
    }
}
