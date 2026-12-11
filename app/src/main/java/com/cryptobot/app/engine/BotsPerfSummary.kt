package com.cryptobot.app.engine

import com.cryptobot.app.data.ActaState

/**
 * R90: сводка результативности для главной страницы — карточка
 * «Результативность ботов» теперь строится БЛОКАМИ ПО ВКЛАДКАМ (AlgoTrading,
 * Боты, АЦТА) с двумя скопами у каждого блока: «за сутки» (с 00:00 UTC) и
 * «итого за время работы», плюс строка «Всего» — сумма по всем вкладкам.
 *
 * Чистая JVM-логика агрегации и форматирования — юнит-тестируема без Android;
 * отрисовка — ui/BotsPerfCard.kt.
 *
 * Источники:
 *  - AlgoTrading: ScannerPerfStats.PerfTotals скопов «Сегодня»/«Всего»
 *    (движок сканера сам ведёт дневной скоп — накопитель вытесненных + окно);
 *  - Боты (IHG): Ihg2State — итого realizedPnl/циклы/победы, сутки
 *    dayRealizedPnl/dayTrades/dayWins (R90, персистятся движком);
 *  - АЦТА: ActaState — итого realizedNet/deals/wins, сутки dayStamp/dayStartNet/
 *    dayDeals/dayWins (суточный PnL = realizedNet − dayStartNet).
 *
 * Правило свежести суток: дневные накопители бота действительны, только когда
 * его сохранённый ключ суток равен ТЕКУЩИМ суткам UTC (IHG — dayKeyUtc, АЦТА —
 * dayStamp). Иначе (остановленный/давно не тикавший бот) «сутки» по нему
 * честно трактуются как 0 — вчерашнее не выдаём за сегодняшнее. «Итого»
 * считается по всем состояниям без фильтра.
 *
 * Win-rate любого итога честно считается от суммарных закрытий/побед
 * (не среднее процентов — у блоков разный вес).
 */
object BotsPerfSummary {

    /** Блок вкладки: два скопа (сутки / итого) по агрегату стратегий. */
    data class BlockRow(
        val key: String,          // "scanner" / "ihg" / "acta"
        val title: String,        // «AlgoTrading» / «Боты» / «АЦТА»
        val subtitle: String,     // короткое описание блока
        val running: Boolean,     // хотя бы один источник блока работает
        val sources: Int,         // число ботов/движков в блоке
        val todayDeals: Int,      // закрытые сделки/циклы за сутки UTC
        val todayWins: Int,       // из них прибыльные
        val todayPnl: Double,     // нетто за сутки UTC, USDT
        val totalDeals: Int,      // закрытые сделки/циклы за всё время
        val totalWins: Int,
        val totalPnl: Double,     // нетто за всё время, USDT
    ) {
        val todayWinRate: Double get() = winRateOf(todayWins, todayDeals)
        val totalWinRate: Double get() = winRateOf(totalWins, totalDeals)
    }

    /** Строка «Всего» — сумма блоков по каждому скопу. */
    data class Total(
        val blocks: Int,
        val todayDeals: Int,
        val todayWins: Int,
        val todayPnl: Double,
        val totalDeals: Int,
        val totalWins: Int,
        val totalPnl: Double,
    ) {
        val todayWinRate: Double get() = winRateOf(todayWins, todayDeals)
        val totalWinRate: Double get() = winRateOf(totalWins, totalDeals)
    }

    fun winRateOf(wins: Int, closed: Int): Double =
        if (closed > 0) wins * 100.0 / closed else 0.0

    // ---------- построители блоков ----------

    /** AlgoTrading: дневной и общий скопы уже посчитаны ScannerPerfStats. */
    fun scannerBlock(
        today: ScannerPerfStats.PerfTotals,
        total: ScannerPerfStats.PerfTotals,
        running: Boolean,
    ): BlockRow = BlockRow(
        key = "scanner",
        title = "AlgoTrading",
        subtitle = "сканер точек входа · 3 блока",
        running = running,
        sources = 1,
        todayDeals = today.closed, todayWins = today.wins, todayPnl = today.pnl,
        totalDeals = total.closed, totalWins = total.wins, totalPnl = total.pnl,
    )

    /** Боты (IHG-2): сутки — сумма дневных накопителей ядер с актуальным
     *  ключом суток UTC; итого — lifetime-счётчики закрытых циклов сторон
     *  (парные разводы входят через циклы своих сторон — двойного учёта нет). */
    fun ihgBlock(states: List<Ihg2State>, nowMs: Long): BlockRow {
        val dayKey = nowMs / 86_400_000L
        val fresh = states.filter { it.dayKeyUtc == dayKey }
        return BlockRow(
            key = "ihg",
            title = "Боты",
            subtitle = if (states.isEmpty()) "хедж-грид IHG-2 · нет ботов"
                else "хедж-грид IHG-2 · ${botsText(states.size)}",
            running = states.any { it.running },
            sources = states.size,
            todayDeals = fresh.sumOf { it.dayDeals },
            todayWins = fresh.sumOf { it.dayWins },
            todayPnl = fresh.sumOf { it.dayNetPnl },
            totalDeals = states.sumOf { it.cyclesClosedL + it.cyclesClosedS },
            totalWins = states.sumOf { it.cyclesWonL + it.cyclesWonS },
            totalPnl = states.sumOf { it.netPnl() },
        )
    }

    /** АЦТА: сутки — realizedNet − dayStartNet ботов с актуальным штампом суток
     *  (dayDeals/dayWins тех же ботов); итого — lifetime-накопители. */
    fun actaBlock(states: List<ActaState>, nowMs: Long): BlockRow {
        val stamp = nowMs / 86_400_000L
        val fresh = states.filter { it.dayStamp == stamp }
        return BlockRow(
            key = "acta",
            title = "АЦТА",
            subtitle = if (states.isEmpty()) "адаптивный циклический · нет ботов"
                else "адаптивный циклический · ${botsText(states.size)}",
            running = states.any { it.status == "RUNNING" },
            sources = states.size,
            todayDeals = fresh.sumOf { it.dayDeals },
            todayWins = fresh.sumOf { it.dayWins },
            todayPnl = fresh.sumOf { it.realizedNet - it.dayStartNet },
            totalDeals = states.sumOf { it.deals },
            totalWins = states.sumOf { it.wins },
            totalPnl = states.sumOf { it.realizedNet },
        )
    }

    /** «Всего» — сумма блоков по каждому скопу; WR — от сумм. */
    fun totalOf(blocks: List<BlockRow>): Total = Total(
        blocks = blocks.size,
        todayDeals = blocks.sumOf { it.todayDeals },
        todayWins = blocks.sumOf { it.todayWins },
        todayPnl = blocks.sumOf { it.todayPnl },
        totalDeals = blocks.sumOf { it.totalDeals },
        totalWins = blocks.sumOf { it.totalWins },
        totalPnl = blocks.sumOf { it.totalPnl },
    )

    // ---------- форматирование ----------

    /** Dead-zone у нуля: |v| < 0.005 → 0.00, чтобы не выводить «−0.00» из-за float. */
    private fun dz(v: Double): Double = if (kotlin.math.abs(v) < 0.005) 0.0 else v

    /** «+12.34» / «−0.45» (типографский минус) / «0.00» — знак всегда, 2 знака. */
    fun fmtPnl(v: Double): String {
        val x = dz(v)
        return if (x >= 0.0) String.format(java.util.Locale.US, "+%.2f", x)
        else String.format(java.util.Locale.US, "−%.2f", -x)
    }

    /** «62.5%» — один знак после запятой; без закрытых сделок — «—». */
    fun fmtWr(wins: Int, closed: Int): String =
        if (closed > 0) String.format(java.util.Locale.US, "%.1f%%", winRateOf(wins, closed))
        else "—"

    /** Русская плюрализация: plural(5, "сделка", "сделки", "сделок") = "сделок". */
    fun plural(n: Int, one: String, few: String, many: String): String {
        val a = kotlin.math.abs(n) % 100
        val b = a % 10
        return when {
            a in 11..14 -> many
            b == 1 -> one
            b in 2..4 -> few
            else -> many
        }
    }

    /** «5 сделок» / «1 сделка» / «нет сделок». */
    fun dealsText(n: Int): String =
        if (n <= 0) "нет сделок" else "$n ${plural(n, "сделка", "сделки", "сделок")}"

    /** «2 бота» / «1 бот» / «5 ботов». */
    fun botsText(n: Int): String = "$n ${plural(n, "бот", "бота", "ботов")}"
}
