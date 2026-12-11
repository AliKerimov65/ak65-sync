package com.cryptobot.app.engine

/**
 * R164 (Э6): ДОСКА РЕЖИМОВ — мост телеметрии сканера → SG-ПОРТФЕЛЬ.
 *
 * Сканер публикует рыночный режим каждого символа (TREND_UP / TREND_DOWN /
 * RANGE / CHOP / SQUEEZE + перекос стороны + достоверность + метка времени);
 * SG-ПОРТФЕЛЬ только ЧИТАЕТ доску: (а) гейт сборщика свободной стороны —
 * пауза в CHOP/SQUEEZE и против тренда стороны; (б) коэффициент режима в TTR
 * портфельного аудита; (в) пометка режима в событиях журнала. Контуры
 * остаются раздельными: доска не передаёт ордера, позиции и деньги — только
 * режимную телеметрию. Данные старше [STALE_MS] протухают — потребитель
 * переходит на локальный резерв из собственных индикаторов.
 */
object RegimePostureBoard {

    const val STALE_MS = 30 * 60_000L   // 30 минут

    data class Posture(
        val symbol: String,
        val regime: String,      // TREND_UP / TREND_DOWN / RANGE / CHOP / SQUEEZE
        val sideBias: Int,       // +1 лонг-перекос, −1 шорт-перекос, 0 нейтрально
        val confidence: Double,  // 0..1
        val ts: Long,
        val source: String,      // «сканер» / «локальный»
    )

    private val map = java.util.concurrent.ConcurrentHashMap<String, Posture>()

    fun publish(p: Posture) { map[p.symbol] = p }

    /** Свежая запись (не старше 30 мин) или null. */
    fun fresh(symbol: String, nowMs: Long = System.currentTimeMillis()): Posture? =
        map[symbol]?.takeIf { nowMs - it.ts <= STALE_MS }

    /**
     * Классификация режима по закрытым свечам (инструменты класса TradingView):
     * Kaufman Efficiency Ratio(20) — эффективность движения; EMA20/EMA50 —
     * направление; BBW(20,2σ)-персентиль за окно ~100 баров — сжатие
     * волатильности. Возвращает (режим, перекос стороны, достоверность)
     * или null при нехватке данных.
     */
    fun classify(closes: List<Double>): Triple<String, Int, Double>? {
        if (closes.size < 60) return null
        val n = closes.size
        // Kaufman ER(20): |Δ цены за 20 баров| / Σ |Δ бара|
        val w = 20
        val change = kotlin.math.abs(closes[n - 1] - closes[n - 1 - w])
        var path = 0.0
        for (i in n - w until n) path += kotlin.math.abs(closes[i] - closes[i - 1])
        val er = if (path > 0) change / path else 0.0
        // EMA(period) по хвосту серии
        fun ema(period: Int): Double {
            val k = 2.0 / (period + 1)
            var e = closes[n - period - 1]
            for (i in n - period until n) e = closes[i] * k + e * (1 - k)
            return e
        }
        val e20 = ema(20); val e50 = ema(50)
        // BBW(20, 2σ): ширина полос Боллинджера к SMA; перцентиль последнего значения
        fun bbw(end: Int): Double {
            var s = 0.0
            for (i in end - 20 until end) s += closes[i]
            val mean = s / 20
            var v = 0.0
            for (i in end - 20 until end) { val d = closes[i] - mean; v += d * d }
            val sd = kotlin.math.sqrt(v / 20)
            return if (mean > 0) 4.0 * sd / mean else 0.0
        }
        val from = maxOf(21, n - 100)
        val series = (from..n).map { bbw(it) }
        val lastBbw = series.last()
        val pctl = 100.0 * series.count { it <= lastBbw } / series.size
        val conf = (0.45 + er / 2).coerceAtMost(0.95)
        return when {
            pctl <= 20.0 -> Triple("SQUEEZE", 0, 0.55)
            er >= 0.45 && e20 > e50 -> Triple("TREND_UP", 1, conf)
            er >= 0.45 && e20 < e50 -> Triple("TREND_DOWN", -1, conf)
            er <= 0.18 -> Triple("CHOP", 0, 0.5)
            else -> Triple("RANGE", 0, 0.45)
        }
    }
}
