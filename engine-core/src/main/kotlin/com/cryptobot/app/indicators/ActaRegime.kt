package com.cryptobot.app.indicators

import com.cryptobot.app.data.Candle
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * АЦТА §3: режимный классификатор рынка.
 * Вектор признаков на закрытых 5-минутных барах + EMA50(15m) как старший фильтр.
 * Классификация — от запретов к разрешениям; гистерезис режима (2 бара на смену,
 * 3 бара на выход из HIGH_RISK) живёт в движке (ActaBotEngine).
 */
object ActaRegime {

    /** R85 (Б2, инструкция «Анализ АЦТА» §3): пороги смягчены — TREND при ADX>20
     *  (было 25 — умеренный тренд проваливался в CHOP/RANGE), CHOP при CHOP>66
     *  (было 61.8), фандинг-окно HIGH_RISK ±2 мин (было ±5: 30 мин вето в сутки
     *  без реальной причины). */
    const val TREND_ADX_MIN = 20.0
    const val CHOP_HARD = 66.0
    const val FUNDING_VETO_MIN = 2L

    enum class Regime(val code: String, val ru: String) {
        TREND_UP("TREND_UP", "Тренд ↑"),
        TREND_DOWN("TREND_DOWN", "Тренд ↓"),
        SQUEEZE("SQUEEZE", "Сжатие"),
        RANGE("RANGE", "Боковик"),
        CHOP("CHOP", "Пила"),
        HIGH_RISK("HIGH_RISK", "Высокий риск"),
    }

    data class Features(
        val barTs: Long,             // startTime последнего закрытого 5m бара
        val price: Double,
        val adx: Double,
        val chop: Double,
        val bbw: Double,             // ширина BB(20,2σ), %
        val bbwPctl: Double,         // перцентиль BBW за ≤500 баров, 0..100
        val atrAbs: Double,
        val atrPct: Double,          // ATR(14) в % от цены
        val atrPctl: Double,         // перцентиль ATR% за ≤500 баров
        val spreadPct: Double,       // спред стакана, % (0 = неизвестно)
        val volRatio: Double,        // объём бара / SMA20 объёма
        val fundingRate: Double,     // доля (0.0001 = 0.01%)
        val minutesToFunding: Long,  // signed; Long.MAX_VALUE = неизвестно
        val spreadTicks: Double = Double.MAX_VALUE,  // спред в тиках (MAX = нет спецификации)
        val ema50Dir: Int,           // +1 / −1 / 0 — направление EMA50 на 15m
        val bbUpper: Double,
        val bbMid: Double,
        val bbLower: Double,
    )

    /** Полосы Боллинджера (верх/середина/низ) по closes, period=20, mult=2σ. */
    fun bbBands(closes: List<Double>, period: Int = 20, mult: Double = 2.0): Triple<Double, Double, Double>? {
        if (closes.size < period) return null
        val win = closes.takeLast(period)
        val mid = win.average()
        val sd = sqrt(win.map { (it - mid) * (it - mid) }.average())
        return Triple(mid + mult * sd, mid, mid - mult * sd)
    }

    /** Перцентиль значения v среди истории values (0..100). */
    fun pctRank(values: List<Double>, v: Double): Double {
        if (values.isEmpty()) return 50.0
        val below = values.count { it <= v }
        return below * 100.0 / values.size
    }

    /**
     * Серия BBW% по окну closes (для перцентиля за 500 баров).
     * Идём по последним [lookback] точкам, каждая — BBW на суффиксе.
     */
    fun bbwSeries(closes: List<Double>, period: Int = 20, lookback: Int = 500): List<Double> {
        if (closes.size < period + 2) return emptyList()
        val out = ArrayList<Double>(lookback)
        val from = maxOf(period, closes.size - lookback)
        for (end in from..closes.size) {
            val win = closes.subList(end - period, end)
            val mid = win.average()
            if (mid <= 0) continue
            val sd = sqrt(win.map { (it - mid) * (it - mid) }.average())
            out.add(4.0 * sd / mid * 100.0)   // (upper-lower)/mid при mult=2
        }
        return out
    }

    /** Серия ATR% по последним [lookback] барам (каждая точка — ATR(14) на суффиксе). */
    fun atrPctSeries(candles: List<Candle>, lookback: Int = 500): List<Double> {
        if (candles.size < 16) return emptyList()
        val out = ArrayList<Double>(lookback)
        val from = maxOf(15, candles.size - lookback)
        for (end in from..candles.size) {
            val sub = candles.subList(0, end)
            val atr = Indicators.atr(sub, 14) ?: continue
            val px = sub.last().close
            if (px > 0) out.add(atr / px * 100.0)
        }
        return out
    }

    /** SCAN (§2): признаки на последнем закрытом 5m баре. null — данных мало. */
    fun computeFeatures(
        c5: List<Candle>,            // закрытые 5m бары (последний — актуальный)
        c15: List<Candle>,           // закрытые 15m бары (для EMA50)
        spreadPct: Double,
        fundingRate: Double,
        nextFundingMs: Long,
        now: Long,
        tickSize: Double = 0.0,
    ): Features? {
        if (c5.size < 60) return null
        val closes = c5.map { it.close }
        val price = closes.last()
        if (price <= 0) return null
        val adx = Indicators.adx(c5, 14) ?: return null
        val chop = Indicators.chop(c5, 14) ?: 61.8
        val bands = bbBands(closes) ?: return null
        val (bbU, bbM, bbL) = bands
        val bbw = (bbU - bbL) / bbM * 100.0
        val bbwHist = bbwSeries(closes, 20, 500)
        val bbwPctl = pctRank(bbwHist.dropLast(1), bbw)
        val atrAbs = Indicators.atr(c5, 14) ?: return null
        val atrPct = atrAbs / price * 100.0
        val atrHist = atrPctSeries(c5, 500)
        val atrPctl = pctRank(atrHist.dropLast(1), atrPct)
        val vols = c5.map { it.volume }
        val volSma = vols.takeLast(21).dropLast(1).takeIf { it.isNotEmpty() }?.average() ?: 0.0
        val volRatio = if (volSma > 0) vols.last() / volSma else 1.0
        val minutesToFunding = if (nextFundingMs > 0)
            (nextFundingMs - now) / 60_000L else Long.MAX_VALUE
        val spreadTicks = if (tickSize > 0) (spreadPct / 100.0 * price) / tickSize
            else Double.MAX_VALUE
        val closes15 = c15.map { it.close }
        val ema50Dir = if (closes15.size >= 55) {
            val slope = Indicators.emaSlope(closes15, 50, 5) ?: 0.0
            when {
                slope > 0.0002 -> 1
                slope < -0.0002 -> -1
                else -> 0
            }
        } else 0
        return Features(
            barTs = c5.last().startTime, price = price, adx = adx, chop = chop,
            bbw = bbw, bbwPctl = bbwPctl, atrAbs = atrAbs, atrPct = atrPct, atrPctl = atrPctl,
            spreadPct = spreadPct, volRatio = volRatio, fundingRate = fundingRate,
            minutesToFunding = minutesToFunding, ema50Dir = ema50Dir, spreadTicks = spreadTicks,
            bbUpper = bbU, bbMid = bbM, bbLower = bbL,
        )
    }

    /**
     * Классификация без гистерезиса (§3: порядок — от запретов к разрешениям).
     * TREND требует ADX>[TREND_ADX_MIN] и CHOP<45 (R85/Б2: порог ADX понижен
     * 25 → 20 по инструкции «Анализ АЦТА» — умеренный тренд тоже торгуется);
     * границы намеренно «непродуктивны».
     */
    /**
     * Триггер HIGH_RISK (v3.3.1 — разделение жёстких и мягких причин):
     *  "atr"     — жёсткий: всплеск волатильности (ATR% выше p95 за 500 баров);
     *  "spread"  — мягкий (R166 П2): СТРУКТУРНО широкий стакан (≥6 тиков И
     *              >25% ATR) ИЛИ спред >50% ATR (съедает треть TP1 = 1.48×ATR);
     *              3–5 тиков на дешёвых альтах — норма микроструктуры, не риск
     *              (экономику добирает EV-гейт §6);
     *  "funding" — мягкий: ±2 мин вокруг funding (R85: было ±5; знаковые минуты,
 *              прошедший funding гаснет сам).
     */
    fun highRiskTrigger(f: Features): String? {
        if (f.atrPctl > 95) return "atr"
        // R166 (П2): структурно широкий стакан (≥6 тиков и >25% ATR) — 3–5
        // тиков на тонких альтах норма, иначе COAI/LIGHT жили в вечном HIGH_RISK
        if (f.spreadPct > 0 && f.spreadTicks >= 6.0 && f.spreadPct > 0.25 * f.atrPct) return "spread"
        // R166 (П2): спред > 50% ATR съедает треть TP1 (TP1 = 1.48×ATR) — убийца EV
        if (f.spreadPct > 0 && f.spreadTicks >= 3.0 && f.spreadPct > 0.5 * f.atrPct) return "spread"
        if (f.minutesToFunding in -FUNDING_VETO_MIN..FUNDING_VETO_MIN) return "funding"
        return null
    }

    /** Текст причины HIGH_RISK для телеметрии/событий. */
    fun hrReasonText(trig: String, f: Features): String = when (trig) {
        "atr" -> "всплеск ATR: перцентиль ${"%.0f".format(f.atrPctl)} > 95"
        "spread" -> {
            val s = "спред ${"%.3f".format(f.spreadPct)}% (${"%.1f".format(f.spreadTicks)} тик.)"
            if (f.spreadPct > 0.5 * f.atrPct)
                "$s > 50%×ATR (${"%.3f".format(0.5 * f.atrPct)}%) — съедает треть TP1 (R166)"
            else "$s ≥6 тик. и > 25%×ATR (${"%.3f".format(0.25 * f.atrPct)}%) — тонкий стакан (R166)"
        }
        "funding" -> "funding через ${f.minutesToFunding.coerceAtLeast(0)} мин (окно ±2)"
        else -> "—"
    }

    fun classifyRaw(f: Features): Regime {
        if (highRiskTrigger(f) != null) return Regime.HIGH_RISK
        if (f.chop > CHOP_HARD) return Regime.CHOP   // R85: 61.8 → 66
        // v3.3.1: сжатие — только при отсутствии сложившегося тренда; узкий BBW при ADX>20 —
        // это пауза тренда, а не сжатие (иначе BTC с ADX 55 часами ждал «пробоя»)
        if (f.bbwPctl < 20 && f.adx < TREND_ADX_MIN) return Regime.SQUEEZE
        if (f.adx > TREND_ADX_MIN && f.chop < 45)
            return if (f.ema50Dir > 0) Regime.TREND_UP
            else if (f.ema50Dir < 0) Regime.TREND_DOWN
            else Regime.CHOP
        // P1-3: тренд с шумной микроструктурой (ADX>20, CHOP∈[45;66]) — это НЕ пила:
        // отдаём TREND по EMA50 (движок снизит размер вдвое), при нейтральной EMA — RANGE
        // с его гейтами, а не безусловное CHOP-вето («Пила при ADX 53»)
        if (f.adx > TREND_ADX_MIN && f.chop >= 45)
            return if (f.ema50Dir > 0) Regime.TREND_UP
            else if (f.ema50Dir < 0) Regime.TREND_DOWN
            else Regime.RANGE
        if (f.adx < TREND_ADX_MIN && f.chop >= 45 && f.chop <= CHOP_HARD) return Regime.RANGE
        return Regime.CHOP
    }

    /** Тело бара как доля диапазона (фильтр ложного пробоя §4.2: ≥60%). */
    fun bodyFraction(c: Candle): Double {
        val range = c.high - c.low
        return if (range > 0) abs(c.close - c.open) / range else 0.0
    }

    /** R228: чистая машина гистерезиса режима (§3, v3.3.1) по серии сырых
     *  режимов — зеркало updateRegime движка БЕЗ побочных эффектов: старт с
     *  CHOP (как у свежего бота, stable=null), смена после 2 подряд баров
     *  кандидата (после HIGH_RISK — 3), HIGH_RISK считаем немедленным
     *  (консервативно). Используется сканером АЦТА-ДИРИЖЁРА, чтобы отбирать
     *  монеты с ПОДТВЕРЖДЁННЫМ режимом, а не сырым — иначе свежий бот
     *  гарантированно сидит в VETO_REGIME первые бары. */
    fun effectiveRegime(rawSeries: List<Regime>): Regime {
        var stable: Regime? = null
        var cand: Regime? = null
        var candBars = 0
        for (raw in rawSeries) {
            if (raw == Regime.HIGH_RISK) {
                stable = Regime.HIGH_RISK; cand = null; candBars = 0
                continue
            }
            if (raw == stable) { cand = null; candBars = 0; continue }
            if (raw == cand) candBars++ else { cand = raw; candBars = 1 }
            val need = if (stable == Regime.HIGH_RISK) 3 else 2
            if (candBars >= need) { stable = raw; cand = null; candBars = 0 }
        }
        return stable ?: Regime.CHOP
    }
}
