package com.cryptobot.app.scout

import com.cryptobot.app.bybit.BybitPortfolio
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.min

/**
 * R92 «Оценка монеты» §5: риск-движок — размер позиции и плечо от РЕАЛЬНОГО
 * состояния портфеля (снимок на момент оценки): свободная маржа, открытый
 * риск (portfolio heat), односторонняя экспозиция, лимиты. Чистая JVM.
 */
object ScoutSizer {

    const val HEAT_LIMIT_PCT = 6.0        // суммарный открытый риск после входа ≤ 6% эквити
    const val MARGIN_USAGE_LIMIT = 50.0   // загрузка маржи после входа ≤ 50%
    const val FREE_MARGIN_USE = 0.30      // маржа новой позиции ≤ 30% свободной
    const val NOTIONAL_CAP_EQUITY = 10.0  // номинал ≤ 10× эквити
    const val LIQ_MIN_ATR = 4.0           // ликвидация не ближе 4×ATR(1h)
    const val LEVERAGE_PREF_MAX = 10      // рекомендация не выше 10×
    const val MM_RATE_PCT_DEF = 0.5       // поддерживающая маржа по умолчанию, %

    /** Открытый риск одной позиции для heat-расчёта. */
    data class PosRisk(
        val symbol: String, val isLong: Boolean,
        val notional: Double, val margin: Double, val riskUsdt: Double,
        val noStop: Boolean,
    )

    data class Input(
        val equity: Double,
        val freeMargin: Double,
        val positions: List<PosRisk>,
        val isLong: Boolean,
        val riskPct: Double,        // выбор пользователя 0.005 / 0.0075 / 0.01
        val stopPct: Double,        // дистанция стопа плана, доля от цены входа
        val entryPrice: Double,
        val atr1hAbs: Double,
        val qtyStep: Double,
        val minOrderQty: Double,
        val minNotional: Double,
        val maxLeverage: Int,
        val mmRatePct: Double = MM_RATE_PCT_DEF,
    )

    /**
     * Открытый риск портфеля (portfolio heat): по каждой позиции — дистанция
     * до биржевого SL × номинал; если стопа нет — риск = маржа позиции целиком
     * (и это подсвечивается пользователю как проблема).
     */
    fun heatOf(rows: List<BybitPortfolio.PositionRow>): Pair<List<PosRisk>, List<String>> {
        val warns = mutableListOf<String>()
        val list = rows.map { r ->
            val risk: Double
            val noStop: Boolean
            if (r.stopLoss > 0 && r.markPrice > 0) {
                risk = abs(r.markPrice - r.stopLoss) / r.markPrice * r.notional
                noStop = false
            } else {
                risk = r.margin
                noStop = true
                warns += "У позиции ${r.symbol} нет биржевого стопа — в риск засчитана вся маржа"
            }
            PosRisk(r.symbol, r.isLong, r.notional, r.margin, risk, noStop)
        }
        return list to warns
    }

    private fun floorToStep(v: Double, step: Double): Double =
        if (step > 0) floor(v / step) * step else v

    fun size(inp: Input): SizingPlan {
        val problems = mutableListOf<String>()
        if (inp.equity <= 0 || inp.entryPrice <= 0 || inp.stopPct <= 0)
            return SizingPlan(inp.riskPct, false, 0.0, 0.0, 0.0, 1, emptyList(), false,
                listOf("нет эквити/цены/стопа — расчёт невозможен"), 0.0, 0.0, 0.0, 0.0)

        val heatBefore = inp.positions.sumOf { it.riskUsdt }
        val heatBeforePct = heatBefore / inp.equity * 100.0
        val marginUsed = inp.positions.sumOf { it.margin }

        // односторонняя экспозиция: ≥2 позиций в ту же сторону → риск вдвое
        val sameSide = inp.positions.count { it.isLong == inp.isLong }
        val halved = sameSide >= 2
        var riskPctEff = if (halved) inp.riskPct / 2.0 else inp.riskPct
        if (halved) problems += "Уже открыто $sameSide поз. в ту же сторону — риск урезан вдвое (корреляция движений)"

        // лимит heat: риск новой позиции вписываем в остаток до 6%
        val heatRoom = HEAT_LIMIT_PCT / 100.0 * inp.equity - heatBefore
        var riskUsdt = inp.equity * riskPctEff
        if (riskUsdt > heatRoom) {
            riskUsdt = heatRoom
            riskPctEff = riskUsdt / inp.equity
            if (riskUsdt <= 0)
                return SizingPlan(riskPctEff, halved, 0.0, 0.0, 0.0, 1, emptyList(), false,
                    problems + "исчерпан лимит открытого риска $HEAT_LIMIT_PCT% эквити (сейчас ${ScoutAnalyzer.fmt2(heatBeforePct)}%)",
                    heatBeforePct, heatBeforePct, marginUsed / inp.equity * 100.0, 0.0)
            problems += "Риск урезан лимитом открытого риска $HEAT_LIMIT_PCT% эквити"
        }

        // номинал из формулы АЦТА §6: номинал = эквити × риск% / стоп%
        var notional = riskUsdt / inp.stopPct
        val capNotional = NOTIONAL_CAP_EQUITY * inp.equity
        if (notional > capNotional) { notional = capNotional; problems += "Номинал урезан потолком 10× эквити" }

        // таблица плеч: маржа + дистанция ликвидации (% и ×ATR)
        val levSet = (listOf(1, 3, 5, 10, inp.maxLeverage).distinct()
            .filter { it >= 1 && it <= inp.maxLeverage }).sorted()
        var recLev = 0
        val rows = levSet.map { lev ->
            val margin = notional / lev
            val liqPct = (100.0 / lev - inp.mmRatePct).coerceAtLeast(0.0)
            val liqAtr = if (inp.atr1hAbs > 0) liqPct / 100.0 * inp.entryPrice / inp.atr1hAbs else 0.0
            val fits = margin <= FREE_MARGIN_USE * inp.freeMargin
            val ok = fits && liqAtr >= LIQ_MIN_ATR && lev <= LEVERAGE_PREF_MAX
            if (ok && recLev == 0) recLev = lev
            LeverageRow(lev, margin, liqPct, liqAtr, recommended = false)
        }
        if (recLev == 0) {
            // нет идеального: берём минимальное плечо, где маржа влезает (с предупреждением)
            val fitsAny = rows.firstOrNull { it.margin <= FREE_MARGIN_USE * inp.freeMargin }
            if (fitsAny != null) {
                recLev = fitsAny.leverage
                problems += "Ликвидация ближе ${LIQ_MIN_ATR.toInt()}×ATR на малых плечах — " +
                    "рекомендовано ${recLev}× как минимально влезающее в маржу"
            } else {
                recLev = rows.lastOrNull()?.leverage ?: 1
                problems += "Свободной маржи не хватает даже на плече ${recLev}× — вход недоступен"
            }
        }
        if (inp.maxLeverage < recLev) {
            recLev = inp.maxLeverage
            problems += "Биржевой максимум плеча монеты ${inp.maxLeverage}× ниже нужного"
        }
        val rowsMarked = rows.map { it.copy(recommended = it.leverage == recLev) }
        val liqRecAtr = rowsMarked.firstOrNull { it.leverage == recLev }?.liqDistAtr ?: 0.0

        // лимит загрузки маржи ≤ 50% эквити
        var margin = notional / recLev
        val marginAfterPct0 = (marginUsed + margin) / inp.equity * 100.0
        if (marginAfterPct0 > MARGIN_USAGE_LIMIT) {
            val room = (MARGIN_USAGE_LIMIT / 100.0 * inp.equity - marginUsed).coerceAtLeast(0.0)
            val notionalCap = room * recLev
            if (notionalCap < notional) {
                notional = notionalCap
                margin = notional / recLev
                problems += "Номинал урезан лимитом загрузки маржи $MARGIN_USAGE_LIMIT% эквити"
            }
        }

        // валидность объёма по правилам инструмента
        val qty = floorToStep(notional / inp.entryPrice, inp.qtyStep)
        val notionalEff = qty * inp.entryPrice
        val valid: Boolean
        when {
            qty <= 0 || (inp.qtyStep > 0 && qty < inp.minOrderQty) -> {
                valid = false
                problems += "Депозит не позволяет валидный вход с этим риском: " +
                    "объём ${ScoutAnalyzer.fmt3(qty)} < минимального ${ScoutAnalyzer.fmt3(inp.minOrderQty)}"
            }
            inp.minNotional > 0 && notionalEff < inp.minNotional -> {
                valid = false
                problems += "Депозит не позволяет валидный вход с этим риском: " +
                    "номинал ${ScoutAnalyzer.fmt2(notionalEff)} < минимального ${ScoutAnalyzer.fmt2(inp.minNotional)} USDT"
            }
            else -> valid = true
        }

        return SizingPlan(
            riskPctEff = riskPctEff,
            halvedByExposure = halved,
            riskUsdt = riskUsdt,
            notional = notionalEff,
            qty = qty,
            leverageRec = recLev,
            leverageRows = rowsMarked,
            valid = valid,
            problems = problems,
            heatBeforePct = heatBeforePct,
            heatAfterPct = (heatBefore + riskUsdt) / inp.equity * 100.0,
            marginAfterPct = (marginUsed + margin) / inp.equity * 100.0,
            liqDistAtrRec = liqRecAtr,
        )
    }
}
