package com.cryptobot.app.engine

import com.cryptobot.app.data.ScannerOrder
import com.cryptobot.app.data.ScannerOrderMode
import com.cryptobot.app.data.ScannerOrderStatus
import org.json.JSONObject

/**
 * R46: результативность сканера в двух честных скопах — «За сегодня» (день
 * UTC по closedAt) и «Всего с момента работы бота». Движок хранит лишь
 * последние MAX_ORDERS (50) ордеров: чтобы скоп «Всего» не терял историю за
 * пределами окна, вытесненные закрытые ордера сворачиваются в накопительные
 * счётчики [CumPerf] (персистятся в Prefs), которые суммируются с живым
 * окном. Свёртка — только в момент вытеснения (addOrder), поэтому
 * накопитель + окно никогда не дублируют друг друга.
 */
object ScannerPerfStats {

    /** Статусы, считающиеся закрытием с результатом (единый набор шапки).
     *  R98 (Ч-6): CLOSED_ESCAPE — мёртвый legacy-статус (магнит-доктрина
     *  удалена, новых не возникает); оставлен в наборе только для корректного
     *  учёта СТАРОЙ истории. */
    val CLOSED_STATUSES = setOf(
        ScannerOrderStatus.CLOSED_TP, ScannerOrderStatus.CLOSED_SL,
        ScannerOrderStatus.LIQUIDATED, ScannerOrderStatus.CLOSED_MANUAL,
        ScannerOrderStatus.CLOSED_TIME, ScannerOrderStatus.CLOSED_ESCAPE)

    /**
     * R79: результат — только СОСТОЯВШАЯСЯ сделка. Отмена/экспирация
     * НЕисполненного лимита входа (entryFilled=false; CLOSED_EXPIRED и так
     * вне набора, а CLOSED_MANUAL бывает обоих видов) — не сделка: до фикса
     * такие отмены считались «закрытием в ноль», занижали винрейт и
     * накручивали серию убытков (netPnl=0 → не win → loss-streak).
     */
    fun isResultClosed(o: ScannerOrder): Boolean =
        o.status in CLOSED_STATUSES && o.entryFilled

    /**
     * Накопитель «всего»: свёрнутые счётчики вытесненных из окна ордеров.
     * [opened] — число ВЫТЕСНЕННЫХ ордеров (любой статус); живое окно
     * прибавляется отдельно. [curLossStreak] — серия убытков на границе окна:
     * продолжается живыми ордерами в хронологии.
     */
    /** R50: накопитель по одному символу (боту) — «работа каждого закрытого бота». */
    data class SymCum(
        val closed: Int = 0,
        val wins: Int = 0,
        val pnl: Double = 0.0,
    ) {
        fun fold(o: ScannerOrder): SymCum = copy(
            closed = closed + 1,
            wins = wins + if (o.netPnl > 0) 1 else 0,
            pnl = pnl + o.netPnl)
        fun toJson(): JSONObject = JSONObject().apply {
            put("closed", closed); put("wins", wins)
            put("pnl", if (pnl.isFinite()) pnl else 0.0) }   // R282: finite-гард
        companion object {
            fun fromJson(j: JSONObject): SymCum = SymCum(
                closed = j.optInt("closed", 0), wins = j.optInt("wins", 0),
                pnl = j.optDouble("pnl", 0.0))
        }
    }

    data class CumPerf(
        val sinceMs: Long = 0,          // момент первого запуска движка сканера
        val opened: Int = 0,            // вытеснено ордеров (любой статус)
        val closed: Int = 0,
        val wins: Int = 0,
        val winSum: Double = 0.0,
        val lossSum: Double = 0.0,      // ≤ 0
        val bestSym: String? = null, val bestPnl: Double? = null,
        val worstSym: String? = null, val worstPnl: Double? = null,
        val maxLossStreak: Int = 0,
        val curLossStreak: Int = 0,
        val paperClosed: Int = 0, val realClosed: Int = 0,
        val paperPnl: Double = 0.0, val realPnl: Double = 0.0,
        val tpDenom: Int = 0,           // закрытые с лестницей TP (tp1Price != null)
        val tp1Hits: Int = 0, val tp2Hits: Int = 0, val tp3Hits: Int = 0,
        // R50: по-символьный накопитель (число торгуемых символов мало — карта компактна)
        val symStats: Map<String, SymCum> = emptyMap(),
    ) {
        /**
         * Свёрнуть один ордер в накопитель. Учитываются только закрытые с
         * результатом; прочие (ERROR/активные) возвращают накопитель без
         * изменений. Вызов обязан идти в ХРОНОЛОГИИ (closedAt по возрастанию) —
         * от этого зависит корректность серии убытков.
         */
        fun fold(o: ScannerOrder): CumPerf {
            if (!isResultClosed(o)) return this
            val win = o.netPnl > 0
            val newCur = if (win) 0 else curLossStreak + 1
            val newBest = bestPnl == null || o.netPnl > bestPnl
            val newWorst = worstPnl == null || o.netPnl < worstPnl
            val ladder = o.tp1Price != null
            return copy(
                closed = closed + 1,
                wins = if (win) wins + 1 else wins,
                winSum = winSum + if (win) o.netPnl else 0.0,
                lossSum = lossSum + if (win) 0.0 else o.netPnl,
                bestSym = if (newBest) o.symbol else bestSym,
                bestPnl = if (newBest) o.netPnl else bestPnl,
                worstSym = if (newWorst) o.symbol else worstSym,
                worstPnl = if (newWorst) o.netPnl else worstPnl,
                maxLossStreak = maxOf(maxLossStreak, newCur),
                curLossStreak = newCur,
                paperClosed = paperClosed + if (o.mode == ScannerOrderMode.PAPER) 1 else 0,
                realClosed = realClosed + if (o.mode == ScannerOrderMode.REAL) 1 else 0,
                paperPnl = paperPnl + if (o.mode == ScannerOrderMode.PAPER) o.netPnl else 0.0,
                realPnl = realPnl + if (o.mode == ScannerOrderMode.REAL) o.netPnl else 0.0,
                tpDenom = tpDenom + if (ladder) 1 else 0,
                tp1Hits = tp1Hits + if (ladder && o.tpStage >= 1) 1 else 0,
                tp2Hits = tp2Hits + if (ladder && o.tpStage >= 2) 1 else 0,
                // Достижение TP3 = армирование трейлинга (stage 3 — раннер закрыт
                // трейлингом приложения; trailArmed при закрытии без stage 3 —
                // раннер закрыла биржевая защита R45)
                tp3Hits = tp3Hits + if (ladder && (o.tpStage >= 3 || o.trailArmed)) 1 else 0,
                symStats = symStats + (o.symbol to
                    (symStats[o.symbol] ?: SymCum()).fold(o)),
            )
        }

        // R282: те же гарды «Forbidden numeric value» — суммы и экстремумы
        // пишем только финитными (load даёт дефолт 0.0 на отсутствующее).
        private fun fin(v: Double) = if (v.isFinite()) v else 0.0
        fun toJson(): JSONObject {
            val j = JSONObject()
            j.put("sinceMs", sinceMs); j.put("opened", opened)
            j.put("closed", closed); j.put("wins", wins)
            j.put("winSum", fin(winSum)); j.put("lossSum", fin(lossSum))
            if (bestPnl != null) { j.put("bestPnl", fin(bestPnl)); j.put("bestSym", bestSym ?: "") }
            if (worstPnl != null) { j.put("worstPnl", fin(worstPnl)); j.put("worstSym", worstSym ?: "") }
            j.put("maxLossStreak", maxLossStreak); j.put("curLossStreak", curLossStreak)
            j.put("paperClosed", paperClosed); j.put("realClosed", realClosed)
            j.put("paperPnl", fin(paperPnl)); j.put("realPnl", fin(realPnl))
            j.put("tpDenom", tpDenom)
            j.put("tp1Hits", tp1Hits); j.put("tp2Hits", tp2Hits); j.put("tp3Hits", tp3Hits)
            val syms = JSONObject()
            symStats.forEach { (k, v) -> syms.put(k, v.toJson()) }
            j.put("symStats", syms)
            return j
        }

        companion object {
            /** Парсинг с дефолтами: отсутствующие поля → нули (legacy/пусто). */
            fun fromJson(j: JSONObject): CumPerf = CumPerf(
                sinceMs = j.optLong("sinceMs", 0),
                opened = j.optInt("opened", 0),
                closed = j.optInt("closed", 0),
                wins = j.optInt("wins", 0),
                winSum = j.optDouble("winSum", 0.0),
                lossSum = j.optDouble("lossSum", 0.0),
                bestPnl = if (j.has("bestPnl")) j.getDouble("bestPnl") else null,
                bestSym = j.optString("bestSym", "").ifBlank { null },
                worstPnl = if (j.has("worstPnl")) j.getDouble("worstPnl") else null,
                worstSym = j.optString("worstSym", "").ifBlank { null },
                maxLossStreak = j.optInt("maxLossStreak", 0),
                curLossStreak = j.optInt("curLossStreak", 0),
                paperClosed = j.optInt("paperClosed", 0),
                realClosed = j.optInt("realClosed", 0),
                paperPnl = j.optDouble("paperPnl", 0.0),
                realPnl = j.optDouble("realPnl", 0.0),
                tpDenom = j.optInt("tpDenom", 0),
                tp1Hits = j.optInt("tp1Hits", 0),
                tp2Hits = j.optInt("tp2Hits", 0),
                tp3Hits = j.optInt("tp3Hits", 0),
                symStats = j.optJSONObject("symStats")?.let { sj ->
                    buildMap {
                        sj.keys().forEach { k -> put(k, SymCum.fromJson(sj.getJSONObject(k))) }
                    }
                } ?: emptyMap(),
            )
        }
    }

    /** Сводка одного скопа (сегодня / всего). */
    data class PerfTotals(
        val opened: Int,                // создано ордеров в скопе
        val closed: Int,
        val wins: Int,
        val pnl: Double,
        val winRate: Double,            // % (0 при closed = 0)
        val profitFactor: Double?,      // null = нет закрытых; +∞ = убытков не было
        val avgWin: Double?, val avgLoss: Double?,
        val bestSym: String?, val bestPnl: Double?,
        val worstSym: String?, val worstPnl: Double?,
        val maxLossStreak: Int,
        val paperClosed: Int, val realClosed: Int,
        val paperPnl: Double, val realPnl: Double,
        val tpDenom: Int,               // знаменатель ставок ступеней
        val tp1Rate: Double?, val tp2Rate: Double?, val tp3Rate: Double?,  // % или null
    )

    /** Итог шапки: два скопа + контекст работы. */
    data class ScannerPerf(
        val today: PerfTotals,
        val total: PerfTotals,
        val sinceMs: Long,              // 0 = данных нет
        val activeCount: Int,
        val activeMargin: Double,
    )

    private fun totalsOf(c: CumPerf, opened: Int): PerfTotals {
        val losses = c.closed - c.wins
        return PerfTotals(
            opened = opened, closed = c.closed, wins = c.wins,
            pnl = c.winSum + c.lossSum,
            winRate = if (c.closed > 0) c.wins * 100.0 / c.closed else 0.0,
            profitFactor = when {
                c.closed == 0 -> null
                c.lossSum < 0 -> c.winSum / kotlin.math.abs(c.lossSum)
                else -> Double.POSITIVE_INFINITY
            },
            avgWin = if (c.wins > 0) c.winSum / c.wins else null,
            avgLoss = if (losses > 0) c.lossSum / losses else null,
            bestSym = c.bestSym, bestPnl = c.bestPnl,
            worstSym = c.worstSym, worstPnl = c.worstPnl,
            maxLossStreak = c.maxLossStreak,
            paperClosed = c.paperClosed, realClosed = c.realClosed,
            paperPnl = c.paperPnl, realPnl = c.realPnl,
            tpDenom = c.tpDenom,
            tp1Rate = if (c.tpDenom > 0) c.tp1Hits * 100.0 / c.tpDenom else null,
            tp2Rate = if (c.tpDenom > 0) c.tp2Hits * 100.0 / c.tpDenom else null,
            tp3Rate = if (c.tpDenom > 0) c.tp3Hits * 100.0 / c.tpDenom else null,
        )
    }

    /** R50: результативность одного символа (бота) за всё время. */
    data class SymbolPerf(
        val symbol: String,
        val closed: Int,
        val wins: Int,
        val winRate: Double,            // %
        val pnl: Double,
    )

    /**
     * R50 («проанализировать работу каждого закрытого бота»): разбивка по
     * символам — накопитель вытесненных + живое окно, худшие по PnL сверху
     * (плачевные результаты видны первыми). Только закрытия с результатом.
     */
    fun bySymbol(orders: List<ScannerOrder>, cum: CumPerf): List<SymbolPerf> {
        var m = cum.symStats
        orders.filter { isResultClosed(it) }.sortedBy { it.closedAt }.forEach { o ->
            m = m + (o.symbol to (m[o.symbol] ?: SymCum()).fold(o))
        }
        return m.map { (sym, c) ->
            SymbolPerf(sym, c.closed, c.wins,
                if (c.closed > 0) c.wins * 100.0 / c.closed else 0.0, c.pnl)
        }.sortedBy { it.pnl }
    }

    /**
     * Полный расчёт шапки. Скоп «Сегодня» считается по живому окну (свежие
     * ордера всегда в окне — вытесняются старейшие); скоп «Всего» =
     * накопитель вытесненных + живое окно, свёрнутое в хронологии closedAt.
     */
    fun compute(orders: List<ScannerOrder>, cum: CumPerf, nowMs: Long): ScannerPerf {
        val todayDay = nowMs / 86_400_000L
        // Сегодня (UTC): закрытия по closedAt, открытия по createdAt
        val closedToday = orders.filter { isResultClosed(it) && it.closedAt > 0 &&
            it.closedAt / 86_400_000L == todayDay }.sortedBy { it.closedAt }
        val openedToday = orders.count { it.createdAt > 0 &&
            it.createdAt / 86_400_000L == todayDay }
        val today = totalsOf(closedToday.fold(CumPerf()) { acc, o -> acc.fold(o) },
            openedToday)
        // Всего: накопитель + живое окно (хронология — серия убытков идёт
        // через границу окна: накопитель несёт curLossStreak старых ордеров)
        val liveClosed = orders.filter { isResultClosed(it) }.sortedBy { it.closedAt }
        val totalCum = liveClosed.fold(cum) { acc, o -> acc.fold(o) }
        val total = totalsOf(totalCum, cum.opened + orders.size)
        val active = orders.filter { it.isActive }
        return ScannerPerf(
            today = today, total = total,
            sinceMs = cum.sinceMs,
            activeCount = active.size,
            activeMargin = active.sumOf { it.marginUsdt },
        )
    }
}
