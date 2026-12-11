package com.cryptobot.app.scout

import com.cryptobot.app.data.Candle
import com.cryptobot.app.engine.ScannerRisk
import com.cryptobot.app.indicators.ActaRegime
import com.cryptobot.app.indicators.Indicators
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sign

/**
 * R92 «Оценка монеты» §4: аналитическое ядро — рейтинг CRS (8 факторов),
 * направление и качество, вердикт момента входа, свинг-уровни, план входа
 * с монотонной лестницей целей (монотонность — через ScannerRisk.sanitizeLadder,
 * единый гарант R91). Чистая JVM — без сети и Android.
 */
object ScoutAnalyzer {

    // Веса факторов (проект §4.1)
    const val W_TREND = 0.20
    const val W_ADX = 0.15
    const val W_MOMENTUM = 0.15
    const val W_CONSENSUS = 0.10
    const val W_VOL = 0.10
    const val W_STRUCTURE = 0.10
    const val W_FUNDING = 0.10
    const val W_OI = 0.10

    const val QUALITY_MIN_TRADE = 35      // ниже — «не входить»
    const val QUALITY_ENTER_NOW = 55      // с этого — допуск «входить сейчас»
    const val TURNOVER_MIN_USDT = 10_000_000.0  // тонкий рынок
    const val SPREAD_MAX_PCT = 0.05
    const val FUNDING_EXTREME = 0.0005    // 0.05% / 8 ч — перегретая толпа

    /** Рыночный срез — вход ядра (всё посчитано оркестратором заранее). */
    data class MarketInput(
        val symbol: String,
        val price: Double,
        val nowMs: Long,
        val c1h: List<Candle>,
        val c4h: List<Candle>,
        val c1d: List<Candle>,
        val regime: ActaRegime.Regime,
        val bbwPctl: Double,          // перцентиль BBW(5m) 0..100
        val atrPctl1h: Double,        // перцентиль ATR%(1h) за историю c1h
        val spreadPct: Double,        // 0 — нет данных
        val turnover24h: Double,
        val fundingRate: Double,
        val minutesToFunding: Long,   // Long.MAX_VALUE — неизвестно
        val oiChange8hPct: Double?,   // null — нет данных OI
        val priceChange8hPct: Double,
        val consensus15m: Double?,    // ScalpSignals score −1..+1
        val consensus1h: Double?,
        val takerFee: Double,         // доля (0.00055)
        val makerFee: Double,
    )

    /** Итог анализа рынка (без сайзинга/сценариев — они от портфеля). */
    data class MarketSlice(
        val rating: Int,
        val direction: Int,
        val quality: Int,
        val factors: List<FactorScore>,
        val verdict: ScoutVerdict,
        val verdictDetail: String,
        val cancelCondition: String,
        val plan: EntryPlan?,
        val levels: List<SwingLevel>,
        val atr1hAbs: Double,
        val atr1hPct: Double,
        val notes: List<String>,
    )

    // ---------------- факторы ----------------

    private fun trendFactor(inp: MarketInput): FactorScore {
        var up = 0; var down = 0; val bits = mutableListOf<String>()
        fun fan(c: List<Candle>, tag: String) {
            val closes = c.map { it.close }
            if (closes.size < 60) { bits += "$tag: мало истории"; return }
            val px = closes.last()
            val e20 = Indicators.ema(closes, 20); val e50 = Indicators.ema(closes, 50)
            val e200 = if (closes.size >= 200) Indicators.ema(closes, 200) else null
            val slope = Indicators.emaSlope(closes, 50, 5)
            if (e20 != null) { if (px > e20) up++ else down++ }
            if (e50 != null) { if (px > e50) up++ else down++ }
            if (e200 != null) { if (px > e200) up++ else down++ }
            if (slope != null) { if (slope > 0) up++ else if (slope < 0) down++ }
            bits += "$tag: " + (if (e200 != null && px > e20!! && px > e50!! && px > e200)
                "полный веер ↑" else if (e200 != null && px < e20!! && px < e50!! && px < e200)
                "полный веер ↓" else "веер смешанный")
        }
        fan(inp.c4h, "4h"); fan(inp.c1d, "1D")
        val total = up + down
        val v = if (total == 0) 0.0 else (up - down).toDouble() / total
        return FactorScore("Веер тренда 4h/1D", W_TREND, v, bits.joinToString("; "))
    }

    private fun adxFactor(inp: MarketInput): FactorScore {
        fun one(c: List<Candle>, tag: String): Pair<Double, String>? {
            val r = Indicators.adxDi(c, 14) ?: return null
            val dir = sign(r.second - r.third)           // +DI против −DI
            val v = dir * ((r.first - 20.0) / 20.0).coerceIn(-1.0, 1.0)
            return v to "$tag ADX ${r.first.roundToInt()} ${if (dir > 0) "+DI>−DI" else if (dir < 0) "−DI>+DI" else "равные"}"
        }
        val a = one(inp.c1h, "1h"); val b = one(inp.c4h, "4h")
        val vs = listOfNotNull(a?.first, b?.first)
        val v = if (vs.isEmpty()) 0.0 else vs.average()
        val note = listOfNotNull(a?.second, b?.second).joinToString("; ")
            .ifEmpty { "нет данных ADX" }
        return FactorScore("ADX и сила тренда", W_ADX, v, note)
    }

    private fun momentumFactor(inp: MarketInput): FactorScore {
        val comps = mutableListOf<Double>(); val bits = mutableListOf<String>()
        fun macdH(c: List<Candle>, tag: String) {
            Indicators.macd(c.map { it.close })?.let { (_, _, h) ->
                comps += if (h > 0) 1.0 else if (h < 0) -1.0 else 0.0
                bits += "MACD $tag ${if (h > 0) "↑" else "↓"}"
            }
        }
        fun rsiC(c: List<Candle>, tag: String) {
            Indicators.rsi(c.map { it.close }, 14)?.let { r ->
                comps += ((r - 50.0) / 25.0).coerceIn(-1.0, 1.0)
                bits += "RSI $tag ${r.roundToInt()}"
            }
        }
        macdH(inp.c1h, "1h"); macdH(inp.c4h, "4h"); rsiC(inp.c1h, "1h"); rsiC(inp.c4h, "4h")
        Indicators.stochRsi(inp.c1h.map { it.close })?.let { (k, _) ->
            comps += ((k - 50.0) / 50.0).coerceIn(-1.0, 1.0); bits += "StochRSI ${k.roundToInt()}"
        }
        val v = if (comps.isEmpty()) 0.0 else comps.average().coerceIn(-1.0, 1.0)
        return FactorScore("Моментум", W_MOMENTUM, v, bits.joinToString(" · "))
    }

    private fun consensusFactor(inp: MarketInput): FactorScore {
        val vs = listOfNotNull(inp.consensus15m, inp.consensus1h)
        val v = if (vs.isEmpty()) 0.0 else vs.average().coerceIn(-1.0, 1.0)
        val note = buildString {
            inp.consensus15m?.let { append("15m ${fmt2(it)} ") }
            inp.consensus1h?.let { append("· 1h ${fmt2(it)}") }
            if (isEmpty()) append("нет данных консенсуса")
        }
        return FactorScore("Консенсус-скор", W_CONSENSUS, v, note.trim())
    }

    private fun volatilityFactor(inp: MarketInput): FactorScore {
        val subs = mutableListOf<Double>(); val bits = mutableListOf<String>()
        subs += when {
            inp.atrPctl1h > 95 -> -1.0.also { bits += "ATR-экстремум (перцентиль ${inp.atrPctl1h.roundToInt()})" }
            inp.atrPctl1h > 80 -> -0.4.also { bits += "волатильность повышена (п${inp.atrPctl1h.roundToInt()})" }
            inp.atrPctl1h < 10 -> -0.2.also { bits += "рынок непривычно тихий (п${inp.atrPctl1h.roundToInt()})" }
            else -> 0.4.also { bits += "волатильность в норме (п${inp.atrPctl1h.roundToInt()})" }
        }
        if (inp.spreadPct > 0) {
            subs += when {
                inp.spreadPct > SPREAD_MAX_PCT -> -1.0.also { bits += "спред ${fmt3(inp.spreadPct)}% — широкий" }
                inp.spreadPct > 0.02 -> -0.4.also { bits += "спред ${fmt3(inp.spreadPct)}%" }
                else -> 0.3.also { bits += "спред ${fmt3(inp.spreadPct)}% — узкий" }
            }
        }
        subs += when {
            inp.turnover24h < TURNOVER_MIN_USDT -> -1.0.also { bits += "оборот ${fmtMoney(inp.turnover24h)} — тонкий рынок" }
            inp.turnover24h < 50_000_000 -> -0.3.also { bits += "оборот ${fmtMoney(inp.turnover24h)} — умеренный" }
            else -> 0.3.also { bits += "оборот ${fmtMoney(inp.turnover24h)} — ликвидный" }
        }
        return FactorScore("Волатильность и ликвидность", W_VOL,
            subs.average().coerceIn(-1.0, 1.0), bits.joinToString("; "))
    }

    private fun structureFactor(inp: MarketInput, levels: List<SwingLevel>, atr: Double): FactorScore {
        val px = inp.price
        val res = levels.filter { it.isResistance && it.price > px }.minByOrNull { it.price }
        val sup = levels.filter { !it.isResistance && it.price < px }.maxByOrNull { it.price }
        val dRes = if (res != null && atr > 0) (res.price - px) / atr else 6.0
        val dSup = if (sup != null && atr > 0) (px - sup.price) / atr else 6.0
        val v = ((dRes - dSup) / 3.0).coerceIn(-1.0, 1.0)
        val note = buildString {
            if (sup != null) append("поддержка ${fmtPx(sup.price)} (${fmt2(dSup)}×ATR, ${sup.touches} кас.) ")
            if (res != null) append("· сопротивление ${fmtPx(res.price)} (${fmt2(dRes)}×ATR, ${res.touches} кас.)")
            if (isEmpty()) append("уровней в истории не найдено")
        }
        return FactorScore("Положение в структуре", W_STRUCTURE, v, note.trim())
    }

    private fun fundingFactor(inp: MarketInput): FactorScore {
        val f = inp.fundingRate
        var v = when {
            abs(f) >= FUNDING_EXTREME -> -sign(f) * 1.0
            abs(f) >= 0.0001 -> -sign(f) * 0.3
            else -> 0.0
        }
        val bits = mutableListOf("ставка ${fmtFunding(f)}")
        if (inp.minutesToFunding in 0..30) {
            v = (v * 1.5).coerceIn(-1.0, 1.0)
            bits += "окно через ${inp.minutesToFunding} мин"
        }
        if (abs(f) >= FUNDING_EXTREME)
            bits += if (f > 0) "перегретые лонги платят" else "перегретые шорты платят"
        return FactorScore("Фандинг", W_FUNDING, v, bits.joinToString("; "))
    }

    private fun oiFactor(inp: MarketInput): FactorScore {
        val chg = inp.oiChange8hPct
            ?: return FactorScore("Открытый интерес", W_OI, 0.0, "нет данных OI")
        val priceUp = inp.priceChange8hPct > 0
        val (v, note) = when {
            chg > 1.0 && priceUp -> 0.8 to "OI +${fmt2(chg)}% за 8ч при росте цены — тренд подпитывается"
            chg > 1.0 && !priceUp -> -0.8 to "OI +${fmt2(chg)}% при падении — набор шортов/давление"
            chg < -1.0 -> -0.1 to "OI ${fmt2(chg)}% — выкашивание плечей, топливо иссякает"
            else -> 0.0 to "OI ${fmtSigned2(chg)}% за 8ч — без сдвига"
        }
        return FactorScore("Открытый интерес", W_OI, v, note)
    }

    // ---------------- уровни ----------------

    /**
     * Свинг-уровни: 3-барные фракталы 4h и 1D + границы BB(20,2) 1h.
     * Сила — число касаний (фитилём, допуск 0.15×ATR(1h)) по истории 1h.
     * Уровни ближе 0.25×ATR сливаются (берётся более сильный).
     */
    fun swingLevels(inp: MarketInput, atr1h: Double): List<SwingLevel> {
        if (atr1h <= 0) return emptyList()
        val raw = mutableListOf<SwingLevel>()
        fun fractals(c: List<Candle>, tag: String) {
            for (i in 3 until c.size - 3) {
                val w = c.subList(i - 3, i + 4)
                val m = c[i]
                if (m.high == w.maxOf { it.high } && m.high > inp.price * 0.5)
                    raw += SwingLevel(m.high, true, 0, tag)
                if (m.low == w.minOf { it.low })
                    raw += SwingLevel(m.low, false, 0, tag)
            }
        }
        fractals(inp.c4h, "4h"); fractals(inp.c1d, "1D")
        Indicators.bollinger(inp.c1h.map { it.close }, 20, 2.0)?.let { (mid, up, lo) ->
            if (up > inp.price) raw += SwingLevel(up, true, 0, "BB 1h")
            if (lo < inp.price) raw += SwingLevel(lo, false, 0, "BB 1h")
            if (mid < inp.price) raw += SwingLevel(mid, false, 0, "BB 1h")
            else raw += SwingLevel(mid, true, 0, "BB 1h")
        }
        // касания по истории 1h
        val tol = 0.15 * atr1h
        val merged = mutableListOf<SwingLevel>()
        raw.sortedBy { it.price }.forEach { lv ->
            val near = merged.lastOrNull()?.takeIf { abs(it.price - lv.price) < 0.25 * atr1h }
            if (near != null) return@forEach
            val touches = inp.c1h.count { (it.high >= lv.price - tol && it.low <= lv.price + tol) }
            if (touches > 0 || lv.source == "BB 1h")
                merged += lv.copy(touches = touches)
        }
        // оставляем ближайшие 4 с каждой стороны
        val px = inp.price
        val below = merged.filter { it.price < px }.sortedByDescending { it.price }.take(4)
        val above = merged.filter { it.price > px }.sortedBy { it.price }.take(4)
        return (below + above).sortedBy { it.price }
    }

    // ---------------- рейтинг / вердикт / план ----------------

    fun analyze(inp: MarketInput): MarketSlice {
        val atr1h = Indicators.atr(inp.c1h, 14) ?: (inp.price * 0.005)
        val atr1hPct = if (inp.price > 0) atr1h / inp.price * 100.0 else 0.0
        val levels = swingLevels(inp, atr1h)
        val factors = listOf(
            trendFactor(inp), adxFactor(inp), momentumFactor(inp), consensusFactor(inp),
            volatilityFactor(inp), structureFactor(inp, levels, atr1h),
            fundingFactor(inp), oiFactor(inp),
        )
        val sumSigned = factors.sumOf { it.weight * it.value }
        val sumAbs = factors.sumOf { it.weight * abs(it.value) }
        val rating = (50.0 + 50.0 * sumSigned).roundToInt().coerceIn(0, 100)
        // направление — по трендовым факторам; мёртвая зона ±0.05 = «сторона не выбрана»
        val dirScore = factors[0].weight * factors[0].value + factors[1].weight * factors[1].value +
            factors[2].weight * factors[2].value + factors[3].weight * factors[3].value
        val direction = when { dirScore > 0.05 -> 1; dirScore < -0.05 -> -1; else -> 0 }
        // качество — согласованность знаков × насыщенность, со штрафами режима
        val agreement = if (sumAbs > 0) abs(sumSigned) / sumAbs else 0.0
        var quality = (100.0 * agreement * (0.4 + 0.6 * sumAbs)).roundToInt().coerceIn(0, 100)
        val notes = mutableListOf<String>()
        when (inp.regime) {
            ActaRegime.Regime.CHOP -> { quality = (quality * 0.8).roundToInt(); notes += "Режим «пила» — штраф качества ×0.8" }
            ActaRegime.Regime.HIGH_RISK -> { quality = (quality * 0.5).roundToInt(); notes += "Режим высокого риска — штраф качества ×0.5" }
            ActaRegime.Regime.SQUEEZE -> { quality = (quality * 0.9).roundToInt(); notes += "Сжатие волатильности — направление не торгуется до релиза диапазона" }
            else -> {}
        }

        // ---- вердикт момента входа (все дистанции в ×ATR(1h)) ----
        val px = inp.price
        val closes1h = inp.c1h.map { it.close }
        val ema20_1h = Indicators.ema(closes1h, 20)
        val rsi1h = Indicators.rsi(closes1h, 14)
        val bb1h = Indicators.bollinger(closes1h, 20, 2.0)
        val isLong = direction >= 0
        val distEma20Atr = if (ema20_1h != null && atr1h > 0) (px - ema20_1h) / atr1h else 0.0
        val counterLevel = if (direction != 0) {
            if (isLong) levels.filter { !it.isResistance && it.price < px }.maxByOrNull { it.price }
            else levels.filter { it.isResistance && it.price > px }.minByOrNull { it.price }
        } else null
        val counterDistAtr = if (counterLevel != null && atr1h > 0)
            abs(px - counterLevel.price) / atr1h else Double.MAX_VALUE
        val fundingExtremeAgainst = direction != 0 && abs(inp.fundingRate) >= FUNDING_EXTREME &&
            ((direction > 0 && inp.fundingRate > 0) || (direction < 0 && inp.fundingRate < 0))
        val rsiExtremeAgainst = rsi1h != null &&
            ((direction > 0 && rsi1h > 75.0) || (direction < 0 && rsi1h < 25.0))

        var verdict: ScoutVerdict
        var detail: String
        var cancel: String
        val bans = mutableListOf<String>()
        if (inp.regime == ActaRegime.Regime.HIGH_RISK) bans += "режим HIGH_RISK"
        if (quality < QUALITY_MIN_TRADE) bans += "качество $quality < $QUALITY_MIN_TRADE"
        if (inp.spreadPct > SPREAD_MAX_PCT) bans += "спред ${fmt3(inp.spreadPct)}% > $SPREAD_MAX_PCT%"
        if (inp.turnover24h in 1.0..TURNOVER_MIN_USDT) bans += "оборот ${fmtMoney(inp.turnover24h)} — тонкий рынок"
        if (direction == 0) bans += "сторона не выбрана (трендовые факторы разнонаправлены)"
        if (fundingExtremeAgainst && inp.minutesToFunding in 0..30)
            bans += "экстремальный фандинг против входа, окно через ${inp.minutesToFunding} мин"
        if (direction != 0 && counterDistAtr < 0.8)
            bans += "до уровня против входа ${fmt2(counterDistAtr)}×ATR < 0.8 — нет пространства"

        when {
            bans.isNotEmpty() -> {
                verdict = ScoutVerdict.NO_ENTRY
                detail = "Запреты: " + bans.joinToString("; ")
                cancel = "Пересмотр — при снятии запретов (смена режима, рост качества ≥ $QUALITY_MIN_TRADE)"
            }
            inp.regime == ActaRegime.Regime.SQUEEZE || inp.bbwPctl < 20 -> {
                verdict = ScoutVerdict.WAIT_BREAKOUT
                val edge = if (isLong) bb1h?.second else bb1h?.third
                detail = "Сжатие (BBW-перцентиль ${inp.bbwPctl.roundToInt()} < 20): вход стоп-ордером " +
                    "за границей BB(1h) ${fmtPx(edge ?: 0.0)} ± 0.2×ATR после релиза диапазона"
                cancel = "Вердикт отменяется, если BBW-перцентиль ушёл выше 40 без пробоя — сжатие разрешилось внутрь"
            }
            abs(distEma20Atr) > 1.5 || rsiExtremeAgainst -> {
                verdict = ScoutVerdict.WAIT_PULLBACK
                val target = pullbackTarget(inp, ema20_1h, bb1h, levels, atr1h)
                detail = "Цена оторвалась от EMA20(1h) на ${fmt2(abs(distEma20Atr))}×ATR" +
                    (if (rsiExtremeAgainst) " и RSI(1h) ${rsi1h!!.roundToInt()} в экстремуме против входа" else "") +
                    " — лимит-план на откат к ${fmtPx(target)}"
                cancel = "Вердикт отменяется при закрытии 1h-бара " +
                    (if (isLong) "ниже ${fmtPx((ema20_1h ?: px) - 1.5 * atr1h)}" else "выше ${fmtPx((ema20_1h ?: px) + 1.5 * atr1h)}")
            }
            quality >= QUALITY_ENTER_NOW && abs(distEma20Atr) <= 0.8 -> {
                verdict = ScoutVerdict.ENTER_NOW
                detail = "Направление + качество $quality ≥ $QUALITY_ENTER_NOW, цена у EMA20(1h) " +
                    "(${fmt2(abs(distEma20Atr))}×ATR) — рыночный/лимит-план с немедленным стопом"
                cancel = "Вердикт отменяется при закрытии 1h-бара " +
                    (if (isLong) "ниже ${fmtPx(px - 1.2 * atr1h)}" else "выше ${fmtPx(px + 1.2 * atr1h)}")
            }
            else -> {
                verdict = ScoutVerdict.WAIT_PULLBACK
                val target = pullbackTarget(inp, ema20_1h, bb1h, levels, atr1h)
                detail = "Точка входа посередине (до EMA20 ${fmt2(abs(distEma20Atr))}×ATR, качество $quality) — " +
                    "лимит-план на откат к ${fmtPx(target)}"
                cancel = "Вердикт отменяется при закрытии 1h-бара " +
                    (if (isLong) "ниже ${fmtPx((ema20_1h ?: px) - 1.5 * atr1h)}" else "выше ${fmtPx((ema20_1h ?: px) + 1.5 * atr1h)}")
            }
        }

        // план входа — только когда вход вообще предложен (нет запрета и сторона выбрана)
        val plan = if (direction == 0 || verdict == ScoutVerdict.NO_ENTRY) null
            else buildPlan(inp, verdict, isLong, atr1h, levels, ema20_1h, bb1h)
        return MarketSlice(rating, direction, quality, factors, verdict, detail, cancel,
            plan, levels, atr1h, atr1hPct, notes)
    }

    /** Цель отката: EMA20(1h) / середина BB / ближайший уровень — что ближе к цене по ходу. */
    private fun pullbackTarget(inp: MarketInput, ema20: Double?, bb: Triple<Double, Double, Double>?,
                               levels: List<SwingLevel>, atr: Double): Double {
        val px = inp.price
        val cands = mutableListOf<Double>()
        if (ema20 != null) cands += ema20
        if (bb != null) cands += bb.first
        // уровень со стороны отката: для лонга — поддержка под ценой, для шорта — сопротивление над
        return cands.minByOrNull { abs(it - px) } ?: (px - sign(px - (ema20 ?: px)) * atr)
    }

    /**
     * План входа: стоп за контр-уровнем (не ближе 1.2×ATR), TP1 — ближайший
     * уровень по ходу (≤2×ATR), TP2 — следующий (≤3.5×ATR), TP3 = 4.5×ATR.
     * Монотонность лестницы гарантирует ScannerRisk.sanitizeLadder (R91).
     * R:R нетто — с учётом комиссий taker вход+выход (консервативно).
     */
    fun buildPlan(inp: MarketInput, verdict: ScoutVerdict, isLong: Boolean, atr: Double,
                  levels: List<SwingLevel>, ema20: Double?, bb: Triple<Double, Double, Double>?): EntryPlan {
        val px = inp.price
        val (entryType, entry) = when (verdict) {
            ScoutVerdict.ENTER_NOW -> EntryType.MARKET to px
            ScoutVerdict.WAIT_BREAKOUT -> {
                val edge = if (isLong) (bb?.second ?: (px + atr)) + 0.2 * atr
                else (bb?.third ?: (px - atr)) - 0.2 * atr
                EntryType.STOP to edge
            }
            else -> EntryType.LIMIT to pullbackTarget(inp, ema20, bb, levels, atr)
        }
        // контр-уровень от ТОЧКИ ВХОДА
        val counter = if (isLong) levels.filter { !it.isResistance && it.price < entry }.maxByOrNull { it.price }
            else levels.filter { it.isResistance && it.price > entry }.minByOrNull { it.price }
        val levelStop = if (counter != null)
            (if (isLong) counter.price - 0.36 * atr else counter.price + 0.36 * atr) else null   // R233: буфер стопа ЗА круглым 0.3
        val minStop = if (isLong) entry - 1.2 * atr else entry + 1.2 * atr
        val stop = when {
            levelStop == null -> minStop
            isLong -> min(levelStop, entry - 1.2 * atr)   // не ближе 1.2×ATR
            else -> max(levelStop, entry + 1.2 * atr)
        }
        // цели по уровням по ходу, с дистанционными ограничениями
        val along = if (isLong) levels.filter { it.price > entry }.sortedBy { it.price }
            else levels.filter { it.price < entry }.sortedByDescending { it.price }
        fun tpAt(idx: Int, maxAtr: Double, fallbackAtr: Double): Double {
            val lv = along.getOrNull(idx)
            val byLevel = lv?.price
            val cap = if (isLong) entry + maxAtr * atr else entry - maxAtr * atr
            val fb = if (isLong) entry + fallbackAtr * atr else entry - fallbackAtr * atr
            return when {
                byLevel == null -> fb
                isLong && byLevel > cap -> cap
                !isLong && byLevel < cap -> cap
                else -> byLevel
            }
        }
        val rawTp1 = tpAt(0, 2.0, 1.8)
        val rawTp2 = tpAt(1, 3.5, 3.0)
        val rawTp3 = if (isLong) entry + 4.5 * atr else entry - 4.5 * atr
        // монотонность — единый гарант R91 (подтягивает ступени к зазору max(0.1×ATR, 0.05% входа))
        val mono = ScannerRisk.sanitizeLadder(isLong, entry, rawTp1, rawTp2, rawTp3, atr)
        val feeDrag = entry * (inp.takerFee + inp.takerFee)      // taker вход + выход, в цене
        val risk = abs(entry - stop)
        fun rrNet(tp: Double): Double {
            val gain = abs(tp - entry) - feeDrag
            return if (risk + feeDrag > 0) gain / (risk + feeDrag) else 0.0
        }
        val notes = mutableListOf<String>()
        if (counter == null) notes += "Контр-уровень не найден — стоп по минимуму 1.2×ATR"
        if (mono.repaired) notes += "Лестница приведена к монотонной (R91)"
        notes += "R:R нетто — с комиссиями taker вход+выход (${fmt3(inp.takerFee * 100)}% ×2)"
        return EntryPlan(isLong, entryType, entry, stop, mono.tp1, mono.tp2, mono.tp3,
            rrNet(mono.tp1), rrNet(mono.tp2), rrNet(mono.tp3), notes)
    }

    // ---------------- форматтеры (локаль US) ----------------

    fun fmt2(v: Double): String = java.lang.String.format(java.util.Locale.US, "%.2f", v)
    fun fmt3(v: Double): String = java.lang.String.format(java.util.Locale.US, "%.3f", v)
    fun fmtSigned2(v: Double): String = (if (v >= 0) "+" else "") + fmt2(v)
    fun fmtPx(v: Double): String = when {
        v >= 1000 -> java.lang.String.format(java.util.Locale.US, "%,.1f", v)
        v >= 1 -> fmt3(v)
        v <= 0 -> "0"
        else -> java.lang.String.format(java.util.Locale.US, "%.6f", v)
    }
    fun fmtMoney(v: Double): String = when {
        v >= 1_000_000_000 -> fmt2(v / 1_000_000_000) + " млрд"
        v >= 1_000_000 -> fmt2(v / 1_000_000) + " млн"
        else -> fmt2(v / 1_000) + " тыс"
    }
    fun fmtFunding(f: Double): String =
        java.lang.String.format(java.util.Locale.US, "%+.4f%%", f * 100.0)
}
