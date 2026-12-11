package com.cryptobot.app.rescue

import com.cryptobot.app.bybit.BybitApi
import com.cryptobot.app.bybit.BybitPortfolio
import com.cryptobot.app.data.Candle
import com.cryptobot.app.data.Ticker
import com.cryptobot.app.data.Side
import com.cryptobot.app.indicators.ActaRegime
import com.cryptobot.app.indicators.Indicators
import com.cryptobot.app.indicators.ScalpSignals
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/**
 * R92 «Спасатель» §4: оркестратор — загрузка данных, сборка отчёта из чистых
 * ядер (RescueAnalyzer + RescuePlanner), кэш 60 с; исполнение действий через
 * существующие методы BybitApi — ТОЛЬКО по явной команде пользователя из UI
 * (диалог подтверждения с числами). После любого изменения позиции — биржевой
 * стоп reduce-only (сценарий без итогового стопа не предлагается).
 */
class RescueAdvisor(private val api: BybitApi, private val testnet: Boolean) {

    private var cacheKey: String = ""
    private var cacheAt: Long = 0L
    private var cached: RescueReport? = null

    // ── R133 (Д4): кэш тяжёлого рыночного пакета по символу (60с) — обе стороны
    // одного символа и повторные прогоны наблюдателя IHG делят одну загрузку ──
    private data class MarketBundle(
        val atMs: Long,
        val c5: List<Candle>, val c15: List<Candle>,
        val c1h: List<Candle>, val c4h: List<Candle>,
        val ticker: Ticker?, val oiChg: Double?,
        val taker: Double, val maker: Double, val hedge: Boolean,
    )
    private var mktSymbol = ""
    private var mktCached: MarketBundle? = null

    private suspend fun loadMarket(symbol: String): MarketBundle = coroutineScope {
        val now = System.currentTimeMillis()
        mktCached?.takeIf { mktSymbol == symbol && now - it.atMs < 60_000L }
            ?.let { return@coroutineScope it }
        val c5Def = async { runCatching { api.klines(symbol, "5", 300) }.getOrDefault(emptyList()) }
        val c15Def = async { runCatching { api.klines(symbol, "15", 200) }.getOrDefault(emptyList()) }
        val c1hDef = async { runCatching { api.klines(symbol, "60", 1000) }.getOrDefault(emptyList()) }
        val c4hDef = async { runCatching { api.klines(symbol, "240", 200) }.getOrDefault(emptyList()) }
        // R133: тикер — ТОЛЬКО нужный символ (было: тикеры всего рынка)
        val tickDef = async { runCatching { api.tickers("linear", symbol) }.getOrDefault(emptyList()) }
        val oiDef = async { runCatching { api.openInterest(symbol, "15min", 32) }.getOrDefault(emptyList()) }
        val feeDef = async { runCatching { api.feeRate(symbol) }.getOrNull() }
        val hedgeDef = async { runCatching { api.detectPositionMode("linear") }.getOrDefault(false) }
        val c5 = c5Def.await(); val c15 = c15Def.await()
        val c1h = c1hDef.await(); val c4h = c4hDef.await()
        val ticker = tickDef.await().firstOrNull { it.symbol == symbol }
        val oi = oiDef.await()
        val oiChg = if (oi.size >= 2 && oi.last() > 0) (oi.first() - oi.last()) / oi.last() * 100.0 else null
        val fees = feeDef.await()
        val bundle = MarketBundle(
            atMs = now, c5 = c5, c15 = c15, c1h = c1h, c4h = c4h,
            ticker = ticker, oiChg = oiChg,
            taker = fees?.first ?: 0.00055, maker = fees?.second ?: 0.0002,
            hedge = hedgeDef.await(),
        )
        mktSymbol = symbol; mktCached = bundle
        bundle
    }

    /** Анализ позиции: ≤ 2 с на свежем кэше, иначе полная загрузка. */
    suspend fun analyze(row: BybitPortfolio.PositionRow,
                        equity: Double, freeMargin: Double,
                        managedBy: String,
                        stoppedIhgNote: Boolean = false): RescueReport = coroutineScope {
        val now = System.currentTimeMillis()
        val key = "${row.symbol}:${row.isLong}:${row.size}"
        cached?.takeIf { cacheKey == key && now - cacheAt < 60_000L }?.let { return@coroutineScope it }

        // R133 (Д4): тяжёлый пакет — из кэша символа (60с); funding-история —
        // по вызову (createdTime различается по сторонам позиции)
        val mkt = loadMarket(row.symbol)
        val fundDef = async {
            if (row.createdTime > 0)
                runCatching { api.fundingLog(row.symbol, row.createdTime) }.getOrDefault(emptyList())
            else emptyList()
        }

        val c5 = mkt.c5; val c15 = mkt.c15
        val c1h = mkt.c1h; val c4h = mkt.c4h
        if (c1h.size < 60) throw IllegalStateException("мало истории 1h (${c1h.size} баров) — анализ невозможен")
        val ticker = mkt.ticker
        val mark = ticker?.lastPrice?.takeIf { it > 0 } ?: row.markPrice
        val fundingRate = ticker?.fundingRate ?: 0.0
        val minToFund = if (ticker != null && ticker.nextFundingTime > 0)
            (ticker.nextFundingTime - now) / 60_000L else Long.MAX_VALUE
        val taker = mkt.taker
        val maker = mkt.maker
        // режим на закрытых 5m/15m барах
        val c5c = if (c5.size > 61) c5.dropLast(1) else c5
        val c15c = if (c15.size > 56) c15.dropLast(1) else c15
        val feats = ActaRegime.computeFeatures(c5c, c15c, ticker?.spreadPct ?: 0.0,
            fundingRate, ticker?.nextFundingTime ?: 0L, now)
        val regime = feats?.let { ActaRegime.classifyRaw(it) } ?: ActaRegime.Regime.RANGE
        val oiChg = mkt.oiChg
        val pxChg8h = if (c1h.size >= 9 && c1h[c1h.size - 9].close > 0)
            (mark / c1h[c1h.size - 9].close - 1.0) * 100.0 else 0.0
        val vols = c1h.map { it.volume }
        val volSma = vols.takeLast(21).dropLast(1).takeIf { it.isNotEmpty() }?.average() ?: 0.0
        val volRatio = if (volSma > 0) vols.last() / volSma else 1.0
        val cons15 = ScalpSignals.evaluate(c15, mark)?.score
        val cons1h = ScalpSignals.evaluate(c1h.takeLast(200), mark)?.score
        // фандинг, начисленный с момента входа: change>0 — получен, <0 — уплачен;
        // в стоимость безубытка идёт расход = −Σchange (положительный = расход)
        val fundAccrued = -fundDef.await().sumOf { it.second }

        val inp = RescueAnalyzer.Input(
            symbol = row.symbol, isLong = row.isLong, qty = row.size,
            entry = row.entryPrice, mark = mark, uPnl = row.uPnl,
            leverage = row.leverage, liqPrice = row.liqPrice,
            exchangeSl = row.stopLoss, exchangeTp = row.takeProfit,
            positionAgeMs = if (row.createdTime > 0) now - row.createdTime else 0L,
            c1h = c1h, c4h = c4h, regime = regime,
            fundingRate = fundingRate, minutesToFunding = minToFund,
            fundingAccruedCost = fundAccrued,
            takerFee = taker, makerFee = maker,
            oiChange8hPct = oiChg, priceChange8hPct = pxChg8h,
            volRatio = volRatio, consensus15m = cons15, consensus1h = cons1h,
        )
        val slice = RescueAnalyzer.analyze(inp)
        val atr4h = Indicators.atr(c4h, 14) ?: slice.atr1hAbs * 2.0
        val scenarios = RescuePlanner.build(inp, slice,
            RescuePlanner.Context(equity, freeMargin, mkt.hedge, atr4h))

        val honesty = mutableListOf<String>()
        if (testnet) honesty += "TESTNET: вероятности по testnet-истории — оценки грубее"
        if (row.createdTime <= 0L) honesty += "Время входа неизвестно — фандинг начисленный не учитывался (только ожидаемый)"
        honesty += "Режим маржи (cross/isolated) из API не читается — планы по марже посчитаны от свободного баланса с запасом"
        honesty += "Оценки — эмпирические частоты по истории инструмента, а не гарантия. Решение и ответственность — ваши"
        // Ф4 (СПАС-1): позиция остановленного IHG-бота — «Спасатель» доступен;
        // после Ф2 тейки при стопе на бирже остаются (формулировка смягчена)
        if (managedBy.isEmpty() && stoppedIhgNote)
            honesty += "Позиция осталась от остановленного IHG-бота; её TP-ордера оставлены " +
                "на бирже — проверьте биржевую защиту (сценарий S1). Вернуть бота в работу — " +
                "кнопкой в его карточке (сверка восстановит управление за ~60 с)"

        val report = RescueReport(
            symbol = row.symbol, atMs = now, testnet = testnet,
            isLong = row.isLong, qty = row.size, entry = row.entryPrice, mark = mark,
            uPnl = row.uPnl, leverage = row.leverage, liqPrice = row.liqPrice,
            exchangeSl = row.stopLoss, exchangeTp = row.takeProfit,
            phs = slice.phs, phsLabel = slice.phsLabel, factors = slice.factors,
            regimeRu = regime.ru, marketLines = slice.marketLines,
            atr1hAbs = slice.atr1hAbs, liqDistAtr = slice.liqDistAtr,
            breakevenNet = slice.breakevenNet, targets = slice.targets,
            scenarios = scenarios, honestyNotes = honesty,
            analysisOnly = managedBy.isNotEmpty(), managedBy = managedBy,
            trendScore = slice.trendScore, fundingRate = slice.fundingRate,   // R211-C
            probBe72Emp = slice.probBreakeven72, probBe72EmpN = slice.probBe72EmpN,
        )
        cacheKey = key; cacheAt = now; cached = report
        report
    }

    fun invalidate() { cacheAt = 0L; mktCached = null }

    /**
     * Исполнение действия сценария — только после диалога подтверждения в UI.
     * После изменения позиции выставляется/сохраняется биржевой стоп.
     * Возвращает человекочитаемый итог или бросает с причиной.
     */
    suspend fun execute(row: BybitPortfolio.PositionRow, action: RescueAction): String {
        val side = if (row.isLong) Side.BUY else Side.SELL
        return when (action) {
            is RescueAction.SetProtection -> {
                api.setTradingStop(row.symbol, action.sl, action.tp, side = side)
                invalidate()
                "Защита установлена: SL ${RescueAnalyzer.fmtPx(action.sl)}" +
                    (action.tp?.let { ", TP ${RescueAnalyzer.fmtPx(it)}" } ?: "")
            }
            is RescueAction.Reduce -> {
                api.closePosition(row.symbol, side, qtyText(action.qty))
                api.setTradingStop(row.symbol, action.slAfter, action.tpAfter, side = side)
                invalidate()
                "Сокращено ${RescueAnalyzer.fmt3(action.qty)}; остаток под защитой " +
                    "SL ${RescueAnalyzer.fmtPx(action.slAfter)}"
            }
            is RescueAction.Average -> {
                api.placeLimitGtc(row.symbol, side, qtyText(action.qty), action.limitPrice)
                api.setTradingStop(row.symbol, action.slAfter, null, side = side)
                invalidate()
                "Лимит усреднения ${RescueAnalyzer.fmt3(action.qty)} по " +
                    "${RescueAnalyzer.fmtPx(action.limitPrice)} выставлен; стоп всей позиции " +
                    "${RescueAnalyzer.fmtPx(action.slAfter)}"
            }
            is RescueAction.CloseAll -> {
                api.closePosition(row.symbol, side, qtyText(action.qty))
                invalidate()
                "Позиция закрыта тейкером (${RescueAnalyzer.fmt3(action.qty)})"
            }
            is RescueAction.Hedge -> {
                api.placeMarketOrder(row.symbol,
                    if (row.isLong) Side.SELL else Side.BUY, qtyText(action.qty),
                    stopLoss = null, takeProfit = null)
                invalidate()
                "Замок поставлен: встречная нога ${RescueAnalyzer.fmt3(action.qty)}"
            }
            is RescueAction.Flip -> {
                api.closePosition(row.symbol, side, qtyText(action.closeQty))
                api.placeMarketOrder(row.symbol,
                    if (row.isLong) Side.SELL else Side.BUY, qtyText(action.openQty),
                    stopLoss = action.sl, takeProfit = null)
                invalidate()
                "Разворот выполнен: закрыто ${RescueAnalyzer.fmt3(action.closeQty)}, " +
                    "открыто встречное ${RescueAnalyzer.fmt3(action.openQty)} со стопом " +
                    RescueAnalyzer.fmtPx(action.sl)
            }
        }
    }

    private fun qtyText(v: Double): String =
        java.math.BigDecimal(v.toString()).stripTrailingZeros().toPlainString()
}
