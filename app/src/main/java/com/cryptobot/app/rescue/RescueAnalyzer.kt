package com.cryptobot.app.rescue

import com.cryptobot.app.data.Candle
import com.cryptobot.app.indicators.ActaRegime
import com.cryptobot.app.indicators.EmpiricalEval
import com.cryptobot.app.indicators.Indicators
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sign

/**
 * R92 «Спасатель» §5: аналитическое ядро — индекс здоровья позиции (PHS,
 * 7 факторов относительно направления позиции), уровни с силой, безубыток
 * нетто (комиссии + фандинг), цели и эмпирические вероятности. Чистая JVM.
 */
object RescueAnalyzer {

    // Веса факторов PHS (проект §5.1)
    const val W_TREND = 0.25
    const val W_REGIME = 0.15
    const val W_MOMENTUM = 0.15
    const val W_STRUCTURE = 0.15
    const val W_LIQ = 0.15
    const val W_FUNDING = 0.10
    const val W_OI = 0.05

    data class Input(
        val symbol: String,
        val isLong: Boolean,
        val qty: Double,
        val entry: Double,
        val mark: Double,
        val uPnl: Double,
        val leverage: Double,
        val liqPrice: Double,          // 0 — нет данных
        val exchangeSl: Double,        // 0 — нет биржевого стопа
        val exchangeTp: Double,
        val positionAgeMs: Long,       // 0 — неизвестно
        val c1h: List<Candle>,
        val c4h: List<Candle>,
        val regime: ActaRegime.Regime,
        val fundingRate: Double,
        val minutesToFunding: Long,
        val fundingAccruedCost: Double, // USDT, положительное = расход (оценка/журнал)
        val takerFee: Double,
        val makerFee: Double,
        val oiChange8hPct: Double?,     // null — нет данных
        val priceChange8hPct: Double,
        val volRatio: Double,           // объём последнего 1h бара / SMA20
        val consensus15m: Double?,
        val consensus1h: Double?,
    )

    data class Slice(
        val phs: Int, val phsLabel: String,
        val factors: List<FactorLine>,
        val supports: List<Pair<Double, Int>>,    // цена → касания
        val resistances: List<Pair<Double, Int>>,
        val breakevenNet: Double,
        val fundingExpected: Double,
        val atr1hAbs: Double,
        val liqDistAtr: Double,
        val targets: List<RescueTarget>,
        val marketLines: List<String>,
        val probBreakeven72: Double,   // P(безубыток ≤72ч) — для гейтов сценариев
        val rsi1h: Double?,
        val probBe72EmpN: Int = 0,     // R211-C: n эмпирики P(BE≤72ч) — калибровка MC
        val trendScore: Double = 0.0,  // R211-C: взвешенный тренд-скор [-1..+1] относительно позиции (тренд+режим+моментум)
        val fundingRate: Double = 0.0, // R211-C: ставка фандинга (доля/8ч)
    )

    fun phsLabel(phs: Int): String = when {
        phs >= 65 -> "конструктивно"
        phs >= 45 -> "нейтрально"
        phs >= 30 -> "тревожно"
        else -> "критично"
    }

    // ---------------- факторы ----------------

    private fun trendFactor(inp: Input, dir: Double): FactorLine {
        var with = 0; var against = 0
        fun fan(c: List<Candle>, tag: String) {
            val closes = c.map { it.close }
            if (closes.size < 60) return
            val px = closes.last()
            Indicators.ema(closes, 20)?.let { if ((px > it) == (dir > 0)) with++ else against++ }
            Indicators.ema(closes, 50)?.let { if ((px > it) == (dir > 0)) with++ else against++ }
            if (closes.size >= 200)
                Indicators.ema(closes, 200)?.let { if ((px > it) == (dir > 0)) with++ else against++ }
            Indicators.emaSlope(closes, 50, 5)?.let {
                if ((it > 0) == (dir > 0)) with++ else against++
            }
        }
        fan(inp.c1h, "1h"); fan(inp.c4h, "4h")
        val total = with + against
        val v = if (total == 0) 0.0 else (with - against).toDouble() / total
        return FactorLine("Тренд старших ТФ", W_TREND, v,
            "согласовано с позицией $with из $total элементов веера 1h/4h")
    }

    private fun regimeFactor(inp: Input, dir: Double): FactorLine {
        val (v, note) = when (inp.regime) {
            ActaRegime.Regime.TREND_UP -> (if (dir > 0) 1.0 else -1.0) to "тренд ↑"
            ActaRegime.Regime.TREND_DOWN -> (if (dir < 0) 1.0 else -1.0) to "тренд ↓"
            ActaRegime.Regime.RANGE -> 0.0 to "боковик — нейтрально"
            ActaRegime.Regime.CHOP -> 0.0 to "пила — нейтрально"
            ActaRegime.Regime.SQUEEZE -> 0.0 to "сжатие — ждать релиза"
            ActaRegime.Regime.HIGH_RISK -> -0.5 to "высокий риск — штраф"
        }
        return FactorLine("Режим рынка", W_REGIME, v, "${inp.regime.ru}: $note")
    }

    private fun momentumFactor(inp: Input, dir: Double): FactorLine {
        val comps = mutableListOf<Double>(); val bits = mutableListOf<String>()
        val closes1h = inp.c1h.map { it.close }
        val rsi = Indicators.rsi(closes1h, 14)
        rsi?.let { r ->
            comps += dir * ((r - 50.0) / 25.0).coerceIn(-1.0, 1.0)
            bits += "RSI(1h) ${r.roundToInt()}"
        }
        Indicators.macd(closes1h)?.let { (_, _, h) ->
            comps += dir * sign(h); bits += "MACD 1h ${if (h > 0) "↑" else "↓"}"
        }
        Indicators.stochRsi(closes1h)?.let { (k, _) ->
            comps += dir * ((k - 50.0) / 50.0).coerceIn(-1.0, 1.0); bits += "StochRSI ${k.roundToInt()}"
        }
        var v = if (comps.isEmpty()) 0.0 else comps.average().coerceIn(-1.0, 1.0)
        // RSI-дивергенция: цена обновила лой 12 баров, RSI вырос — бонус лонгу (и зеркально)
        if (closes1h.size >= 40 && rsi != null) {
            val rsiBack = Indicators.rsi(closes1h.dropLast(12), 14)
            val pxNow = closes1h.last(); val pxBack = closes1h[closes1h.size - 13]
            if (rsiBack != null) {
                val bullDiv = dir > 0 && pxNow < pxBack && rsi > rsiBack + 2
                val bearDiv = dir < 0 && pxNow > pxBack && rsi < rsiBack - 2
                if (bullDiv || bearDiv) { v = (v + 0.5).coerceIn(-1.0, 1.0); bits += "RSI-дивергенция в вашу пользу (+0.5)" }
            }
        }
        return FactorLine("Моментум", W_MOMENTUM, v, bits.joinToString(" · "))
    }

    private fun structureFactor(inp: Input, dir: Double, atr: Double,
                                sup: List<Pair<Double, Int>>, res: List<Pair<Double, Int>>): FactorLine {
        if (atr <= 0) return FactorLine("Положение в структуре", W_STRUCTURE, 0.0, "нет ATR")
        val px = inp.mark
        val dSup = sup.firstOrNull()?.let { (px - it.first) / atr } ?: 6.0
        val dRes = res.firstOrNull()?.let { (it.first - px) / atr } ?: 6.0
        // для лонга: близкая сильная поддержка снизу — плюс; близкое сопротивление сверху — минус
        val nearOwn = if (dir > 0) dSup else dRes
        val nearAgainst = if (dir > 0) dRes else dSup
        val strongOwn = (if (dir > 0) sup.firstOrNull()?.second else res.firstOrNull()?.second) ?: 0
        var v = 0.0; val bits = mutableListOf<String>()
        if (nearOwn <= 0.75 && strongOwn >= 2) { v += 0.8; bits += "сильный уровень в ${fmt2(nearOwn)}×ATR за ценой" }
        if (nearAgainst <= 0.75) { v -= 0.8; bits += "упирается в уровень против позиции (${fmt2(nearAgainst)}×ATR)" }
        if (v == 0.0) {
            v = (dir * (nearAgainst - nearOwn) / 3.0).coerceIn(-0.5, 0.5)
            bits += "поддержка ${fmt2(dSup)}×ATR · сопротивление ${fmt2(dRes)}×ATR"
        }
        return FactorLine("Положение в структуре", W_STRUCTURE, v.coerceIn(-1.0, 1.0), bits.joinToString("; "))
    }

    private fun liqFactor(inp: Input, atr: Double): FactorLine {
        if (inp.liqPrice <= 0 || atr <= 0 || inp.mark <= 0)
            return FactorLine("Дистанция до ликвидации", W_LIQ, 0.0, "цена ликвидации неизвестна")
        val distAtr = abs(inp.mark - inp.liqPrice) / atr
        val v = when {
            distAtr >= 5.0 -> 1.0
            distAtr >= 2.0 -> (distAtr - 2.0) / 3.0
            distAtr >= 1.0 -> distAtr - 2.0
            else -> -1.0
        }
        return FactorLine("Дистанция до ликвидации", W_LIQ, v,
            "${fmt2(distAtr)}×ATR(1h) (${fmt2(abs(inp.mark - inp.liqPrice) / inp.mark * 100)}% цены)")
    }

    private fun fundingFactor(inp: Input, dir: Double): FactorLine {
        val f = inp.fundingRate
        // лонг платит при f>0 → ставка против лонга; шорт платит при f<0
        val against = sign(f) == dir && abs(f) > 0
        var v = when {
            abs(f) >= 0.0005 -> if (against) -1.0 else 1.0
            abs(f) >= 0.0001 -> if (against) -0.5 else 0.5
            else -> 0.0
        }
        val bits = mutableListOf("ставка ${fmtFunding(f)} " +
            (if (against) "против позиции" else if (v != 0.0) "в пользу позиции" else "— нейтральна"))
        if (against && inp.minutesToFunding in 0..30) {
            v = (v * 1.5).coerceIn(-1.0, 1.0); bits += "окно через ${inp.minutesToFunding} мин"
        }
        return FactorLine("Фандинг", W_FUNDING, v, bits.joinToString("; "))
    }

    private fun oiFactor(inp: Input, dir: Double): FactorLine {
        val chg = inp.oiChange8hPct
            ?: return FactorLine("Открытый интерес + объём", W_OI, 0.0, "нет данных OI")
        val priceAgainst = (inp.priceChange8hPct > 0) != (dir > 0)
        val rsi = Indicators.rsi(inp.c1h.map { it.close }, 14)
        val capitulation = inp.volRatio >= 2.0 && rsi != null &&
            ((dir > 0 && rsi <= 30.0) || (dir < 0 && rsi >= 70.0))
        val (v, note) = when {
            chg > 1.0 && priceAgainst -> -1.0 to "OI +${fmt2(chg)}% при движении против позиции — тренд подпитывается"
            capitulation -> 0.5 to "капитуляционный объём ×${fmt2(inp.volRatio)} + RSI-экстремум — зачатки разворота"
            chg < -1.0 -> 0.0 to "OI ${fmt2(chg)}% — выкашивание плечей"
            else -> 0.0 to "OI ${fmtSigned2(chg)}% за 8ч"
        }
        return FactorLine("Открытый интерес + объём", W_OI, v, note)
    }

    // ---------------- уровни ----------------

    /** Свинги 4h (3-барные фракталы) + границы BB(1h); сила — касания по истории 1h. */
    fun levels(inp: Input, atr: Double): Pair<List<Pair<Double, Int>>, List<Pair<Double, Int>>> {
        if (atr <= 0) return emptyList<Pair<Double, Int>>() to emptyList()
        val sup = mutableListOf<Double>(); val res = mutableListOf<Double>()
        for (i in 3 until inp.c4h.size - 3) {
            val w = inp.c4h.subList(i - 3, i + 4); val m = inp.c4h[i]
            if (m.low == w.minOf { it.low } && m.low < inp.mark) sup += m.low
            if (m.high == w.maxOf { it.high } && m.high > inp.mark) res += m.high
        }
        Indicators.bollinger(inp.c1h.map { it.close }, 20, 2.0)?.let { (_, up, lo) ->
            if (lo < inp.mark) sup += lo
            if (up > inp.mark) res += up
        }
        val tol = 0.15 * atr
        fun strength(px: Double) = inp.c1h.count { it.high >= px - tol && it.low <= px + tol }
        fun dedupe(list: List<Double>): List<Pair<Double, Int>> {
            val out = mutableListOf<Pair<Double, Int>>()
            list.sorted().forEach { px ->
                if (out.lastOrNull()?.let { abs(it.first - px) < 0.25 * atr } == true) return@forEach
                val t = strength(px); if (t > 0) out += px to t
            }
            return out
        }
        val supports = dedupe(sup).sortedByDescending { it.first }.take(3)
        val resistances = dedupe(res).sortedBy { it.first }.take(3)
        return supports to resistances
    }

    // ---------------- безубыток нетто ----------------

    /**
     * breakeven = entry ± (feeIn + feeOut + fundingAccrued + fundingExpected)/qty.
     * feeIn/feeOut — по реальным ставкам (taker консервативно), фандинг —
     * начисленный (оценка по журналу) + ожидаемый за 3 окна до цели.
     */
    fun breakevenNet(inp: Input): Pair<Double, Double> {
        if (inp.qty <= 0 || inp.entry <= 0) return inp.entry to 0.0
        val feeIn = inp.qty * inp.entry * inp.takerFee
        val feeOut = inp.qty * inp.mark * inp.takerFee
        val fundingExpected = inp.fundingRate * inp.qty * inp.mark * 3.0 *
            (if (inp.isLong) 1.0 else -1.0)   // >0 — расход для лонга при положительной ставке
        val cost = feeIn + feeOut + inp.fundingAccruedCost + fundingExpected
        val be = inp.entry + (if (inp.isLong) 1 else -1) * cost / inp.qty
        return be to fundingExpected
    }

    // ---------------- полный анализ ----------------

    fun analyze(inp: Input): Slice {
        val dir = if (inp.isLong) 1.0 else -1.0
        val atr = Indicators.atr(inp.c1h, 14) ?: (inp.mark * 0.005)
        val (sup, res) = levels(inp, atr)
        val factors = listOf(
            trendFactor(inp, dir), regimeFactor(inp, dir), momentumFactor(inp, dir),
            structureFactor(inp, dir, atr, sup, res), liqFactor(inp, atr),
            fundingFactor(inp, dir), oiFactor(inp, dir),
        )
        val sum = factors.sumOf { it.weight * it.value }
        val phs = (50.0 + 50.0 * sum).roundToInt().coerceIn(0, 100)
        val (be, fundExp) = breakevenNet(inp)
        val liqDistAtr = if (inp.liqPrice > 0 && atr > 0) abs(inp.mark - inp.liqPrice) / atr else 0.0

        // цели: безубыток, TP1 — ближайший уровень по ходу (≥0.5×ATR), TP2 — следующий
        val along = if (inp.isLong) res.map { it.first } else sup.map { it.first }
        val tp1 = along.firstOrNull { abs(it - inp.mark) >= 0.5 * atr }
            ?: (inp.mark + dir * 1.48 * atr)   // R233: ПЕРЕД круглым 1.5
        val tp2 = along.getOrNull(1)?.takeIf { abs(it - inp.mark) >= abs(tp1 - inp.mark) }
            ?: (inp.mark + dir * 2.48 * atr)   // R233: ПЕРЕД круглым 2.5
        val tp3 = be + dir * 0.98 * atr   // «выход в плюс»: безубыток + 0.98×ATR (R233: ПЕРЕД круглым 1.0)
        // защитная граница гонки: биржевой стоп, иначе ликвидация, иначе 2×ATR
        val guard = when {
            inp.exchangeSl > 0 -> inp.exchangeSl
            inp.liqPrice > 0 -> inp.liqPrice
            else -> inp.mark - dir * 2.06 * atr   // R233: защита ЗА круглым 2.0
        }
        val guardPct = abs(inp.mark - guard) / inp.mark
        val mask = EmpiricalEval.regimeMask(inp.c1h, 50, 20.0)
        val filter = mask.similarFilter()
        fun prob(label: String, price: Double, horizon: Int): RescueTarget {
            val tp = abs(price - inp.mark) / inp.mark
            val base = EmpiricalEval.race(inp.c1h, tp, guardPct, inp.isLong, horizon)
            val cond = EmpiricalEval.race(inp.c1h, tp, guardPct, inp.isLong, horizon, filter)
            return RescueTarget(label, price, base.probTarget, base.n, base.medianTargetBars,
                cond.probTarget, cond.n, base.rough || cond.rough)
        }
        val targets = mutableListOf<RescueTarget>()
        if (abs(be - inp.mark) / inp.mark > 0.0005) targets += prob("Безубыток нетто", be, 72)
        targets += prob("TP1", tp1, 72)
        targets += prob("TP2", tp2, 120)
        targets += prob("Выход в плюс (BE+1ATR)", tp3, 168)
        // ликвидация/граница — симметричная гонка
        val guardRace = EmpiricalEval.race(inp.c1h, guardPct, abs(tp1 - inp.mark) / inp.mark, !inp.isLong, 168)
        // защитная граница — ВСЕГДА последняя цель списка (её вероятность нужна S0/S5)
        targets += RescueTarget(
            if (inp.exchangeSl > 0) "Стоп (биржевой)"
            else if (inp.liqPrice > 0) "Ликвидация"
            else "Граница 2×ATR (стопа нет)",
            guard, guardRace.probTarget, guardRace.n, guardRace.medianTargetBars,
            guardRace.probTarget, guardRace.n, guardRace.rough)
        val probBe = targets.firstOrNull { it.label == "Безубыток нетто" }?.prob
            ?: targets.firstOrNull { it.label == "TP1" }?.prob ?: 0.5

        val market = mutableListOf<String>()
        val ema20 = Indicators.ema(inp.c1h.map { it.close }, 20)
        if (ema20 != null) market += "EMA20(1h) ${fmtPx(ema20)} — цена ${if ((inp.mark > ema20) == inp.isLong) "по ходу позиции" else "против позиции"}"
        if (sup.isNotEmpty()) market += "поддержка ${fmtPx(sup.first().first)} (${sup.first().second} кас.)"
        if (res.isNotEmpty()) market += "сопротивление ${fmtPx(res.first().first)} (${res.first().second} кас.)"
        if (inp.minutesToFunding in 0..480)
            market += "окно фандинга через ${inp.minutesToFunding} мин (${fmtFunding(inp.fundingRate)})"
        if (inp.exchangeSl <= 0) market += "биржевой стоп НЕ установлен — риск = вся маржа"

        // R211-C: тренд-скор для MC-дрейфа PIM — тренд+режим+моментум, веса нормируются
        val wT = factors.take(3).sumOf { it.weight }
        val tScore = if (wT > 0) (factors.take(3).sumOf { it.weight * it.value } / wT)
            .coerceIn(-1.0, 1.0) else 0.0
        val beEmpN = targets.firstOrNull { it.label == "Безубыток нетто" }?.n ?: 0
        return Slice(phs, phsLabel(phs), factors, sup, res, be, fundExp, atr, liqDistAtr,
            targets, market, probBe, Indicators.rsi(inp.c1h.map { it.close }, 14),
            probBe72EmpN = beEmpN, trendScore = tScore, fundingRate = inp.fundingRate)
    }

    // ---------------- форматтеры ----------------

    fun fmt2(v: Double): String = java.lang.String.format(java.util.Locale.US, "%.2f", v)
    fun fmt3(v: Double): String = java.lang.String.format(java.util.Locale.US, "%.3f", v)
    fun fmtSigned2(v: Double): String = (if (v >= 0) "+" else "") + fmt2(v)
    fun fmtPx(v: Double): String = when {
        v >= 1000 -> java.lang.String.format(java.util.Locale.US, "%,.1f", v)
        v >= 1 -> java.lang.String.format(java.util.Locale.US, "%.3f", v)
        v <= 0 -> "0"
        else -> java.lang.String.format(java.util.Locale.US, "%.6f", v)
    }
    fun fmtFunding(f: Double): String =
        java.lang.String.format(java.util.Locale.US, "%+.4f%%", f * 100.0)
}
