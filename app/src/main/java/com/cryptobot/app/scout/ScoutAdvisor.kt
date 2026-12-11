package com.cryptobot.app.scout

import com.cryptobot.app.bybit.BybitApi
import com.cryptobot.app.bybit.BybitEnv
import com.cryptobot.app.bybit.BybitPortfolio
import com.cryptobot.app.data.Candle
import com.cryptobot.app.data.Ticker
import com.cryptobot.app.indicators.ActaRegime
import com.cryptobot.app.indicators.Indicators
import com.cryptobot.app.indicators.ScalpSignals
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/**
 * R92 «Оценка монеты» §3: оркестратор — параллельная загрузка данных Bybit,
 * сборка паспорта из чистых ядер (ScoutAnalyzer + ScoutSizer + ScoutScenarios).
 * Кэш рыночного среза 60 с на символ (переключатель риска не перезагружает рынок).
 * Торговых действий не выполняет — функция наблюдательная.
 */
class ScoutAdvisor(private val api: BybitApi, private val testnet: Boolean) {

    private var cacheSymbol: String = ""
    private var cacheAt: Long = 0L
    private var cachedSlice: ScoutAnalyzer.MarketSlice? = null
    private var cachedPortfolio: PortfolioSnap? = null
    private var cachedHist: List<Candle> = emptyList()
    private var cachedFees: Pair<Double, Double> = 0.00055 to 0.0002
    private var cachedFunding: Double = 0.0

    private data class PortfolioSnap(
        val overview: BybitPortfolio.Overview?,
        val rows: List<BybitPortfolio.PositionRow>,
        val qtyStep: Double, val minOrderQty: Double, val minNotional: Double,
        val maxLeverage: Int,
    )

    /**
     * Полная оценка: [onStage] получает названия этапов для прогресс-индикатора.
     * Бросает IllegalStateException с понятной причиной при нехватке данных.
     */
    suspend fun evaluate(symbol: String, riskPct: Double,
                         onStage: (String) -> Unit = {}): ScoutReport = coroutineScope {
        val now = System.currentTimeMillis()
        val fresh = cacheSymbol == symbol && now - cacheAt < 60_000L && cachedSlice != null
        if (!fresh) {
            onStage("свечи 5m/15m/1h/4h/1D…")
            val c5Def = async { runCatching { api.klines(symbol, "5", 600) }.getOrDefault(emptyList()) }
            val c15Def = async { runCatching { api.klines(symbol, "15", 200) }.getOrDefault(emptyList()) }
            val c1hDef = async { runCatching { api.klines(symbol, "60", 1000) }.getOrDefault(emptyList()) }
            val c4hDef = async { runCatching { api.klines(symbol, "240", 200) }.getOrDefault(emptyList()) }
            val c1dDef = async { runCatching { api.klines(symbol, "D", 180) }.getOrDefault(emptyList()) }
            val tickersDef = async { runCatching { api.tickers("linear") }.getOrDefault(emptyList()) }
            val oiDef = async { runCatching { api.openInterest(symbol, "15min", 32) }.getOrDefault(emptyList()) }
            onStage("правила инструмента и комиссии…")
            val rulesDef = async { runCatching { api.instrumentRules(symbol) }.getOrNull() }
            val maxLevDef = async { runCatching { api.maxLeverage(symbol) }.getOrNull() }
            val feeDef = async { runCatching { api.feeRate(symbol) }.getOrNull() }
            onStage("портфель и позиции…")
            val ovDef = async { runCatching { api.walletOverview() }.getOrNull() }
            val posDef = async { runCatching { api.positions("linear") }.getOrDefault(emptyList()) }

            val c5 = c5Def.await(); val c15 = c15Def.await()
            val c1h = c1hDef.await(); val c4h = c4hDef.await(); val c1d = c1dDef.await()
            val tickers = tickersDef.await()
            val ticker: Ticker = tickers.firstOrNull { it.symbol == symbol }
                ?: throw IllegalStateException("тикер $symbol не найден среди linear-пар Bybit")
            if (c1h.size < 60) throw IllegalStateException("мало истории 1h (${c1h.size} баров) — оценка невозможна")
            if (c4h.size < 60) throw IllegalStateException("мало истории 4h (${c4h.size} баров)")
            val price = ticker.lastPrice
            val rules = rulesDef.await()
            val maxLev = maxLevDef.await() ?: 10
            val fees = feeDef.await()
            val taker = fees?.first ?: 0.00055
            val maker = fees?.second ?: 0.0002
            onStage("режим рынка и консенсус…")
            // режим — на закрытых 5m/15m барах (последний формирующийся отброшен)
            val c5c = if (c5.size > 61) c5.dropLast(1) else c5
            val c15c = if (c15.size > 56) c15.dropLast(1) else c15
            val feats = ActaRegime.computeFeatures(c5c, c15c, ticker.spreadPct,
                ticker.fundingRate, ticker.nextFundingTime, now, rules?.tickSize ?: 0.0)
            val regime = feats?.let { ActaRegime.classifyRaw(it) } ?: ActaRegime.Regime.RANGE
            val bbwPctl = feats?.bbwPctl ?: 50.0
            // перцентиль ATR(1h) по истории 1h
            val atrHist = ActaRegime.atrPctSeries(c1h, 500)
            val atrNow = Indicators.atr(c1h, 14)?.let { it / price * 100.0 } ?: 0.0
            val atrPctl = ActaRegime.pctRank(atrHist.dropLast(1), atrNow)
            // консенсус на 15m и 1h с живой ценой
            val cons15 = ScalpSignals.evaluate(c15, price)?.score
            val cons1h = ScalpSignals.evaluate(c1h.takeLast(200), price)?.score
            // OI: отдаётся от новых к старым — динамика за 8 ч (32×15м)
            val oi = oiDef.await()
            val oiChg = if (oi.size >= 2 && oi.last() > 0)
                (oi.first() - oi.last()) / oi.last() * 100.0 else null
            val pxChg8h = if (c1h.size >= 9 && c1h[c1h.size - 9].close > 0)
                (price / c1h[c1h.size - 9].close - 1.0) * 100.0 else 0.0
            val minToFund = if (ticker.nextFundingTime > 0)
                (ticker.nextFundingTime - now) / 60_000L else Long.MAX_VALUE

            val inp = ScoutAnalyzer.MarketInput(
                symbol = symbol, price = price, nowMs = now,
                c1h = c1h, c4h = c4h, c1d = c1d,
                regime = regime, bbwPctl = bbwPctl, atrPctl1h = atrPctl,
                spreadPct = ticker.spreadPct, turnover24h = ticker.turnover24h,
                fundingRate = ticker.fundingRate, minutesToFunding = minToFund,
                oiChange8hPct = oiChg, priceChange8hPct = pxChg8h,
                consensus15m = cons15, consensus1h = cons1h,
                takerFee = taker, makerFee = maker,
            )
            onStage("рейтинг, вердикт, уровни…")
            cachedSlice = ScoutAnalyzer.analyze(inp)
            // R96 fix: цена и режим для шапки паспорта фиксируются здесь —
            // в R92 поля ниже объявлены, но никогда не присваивались
            // (паспорт показывал цену 0 и режим «—»)
            lastPrice = price
            regimeRuCache = regime.ru
            cachedHist = c1h
            cachedFees = taker to maker
            cachedFunding = ticker.fundingRate
            val marks = tickers.associate { it.symbol to it.lastPrice }
            cachedPortfolio = PortfolioSnap(
                ovDef.await(),
                BybitPortfolio.positionRows(posDef.await(), marks),
                rules?.qtyStep ?: 0.0, rules?.minOrderQty ?: 0.0,
                rules?.minNotionalValue ?: 0.0, maxLev,
            )
            cacheSymbol = symbol; cacheAt = now
        }

        val slice = cachedSlice!!
        val pf = cachedPortfolio!!
        val plan = slice.plan
        val sizing = if (plan != null && pf.overview != null) {
            onStage("размер позиции от портфеля…")
            val (posRisks, stopWarns) = ScoutSizer.heatOf(pf.rows)
            val s = ScoutSizer.size(ScoutSizer.Input(
                equity = pf.overview.totalEquity,
                freeMargin = (pf.overview.totalEquity - pf.overview.totalMarginUsed)
                    .coerceAtLeast(pf.overview.totalAvailable),
                positions = posRisks.filter { it.symbol != symbol }, // своя позиция — отдельно (режим добавки)
                isLong = plan.isLong, riskPct = riskPct, stopPct = plan.stopPct,
                entryPrice = plan.entryPrice, atr1hAbs = slice.atr1hAbs,
                qtyStep = pf.qtyStep, minOrderQty = pf.minOrderQty, minNotional = pf.minNotional,
                maxLeverage = pf.maxLeverage,
            ))
            s.copy(problems = stopWarns + s.problems)
        } else null
        onStage("вероятности и сценарии…")
        val scen = if (plan != null)
            ScoutScenarios.build(ScoutScenarios.Input(cachedHist, plan, sizing,
                cachedFunding, cachedFees.first))
        else ScoutScenarios.Out(emptyList(), emptyList(), emptyList())

        val notes = mutableListOf<String>()
        notes += slice.notes; notes += scen.notes
        val existing = pf.rows.any { it.symbol == symbol }
        if (existing) notes += "По $symbol уже есть открытая позиция — сайзинг посчитан как «добавка»; " +
            "оценка перспективы открытой позиции — функция «Спасателя» (карточка позиции)"
        if (testnet) notes += "TESTNET: вероятности по testnet-истории — оценки грубее"
        notes += "Инструмент читает только рыночные данные: новостной фон, делистинги и разлоки не учитываются"
        notes += "Вероятности — эмпирические частоты по истории монеты, не гарантия. Решение и ответственность — ваши"

        ScoutReport(
            symbol = symbol, price = lastPrice,
            atMs = now, testnet = testnet,
            rating = slice.rating, direction = slice.direction, quality = slice.quality,
            factors = slice.factors, regimeRu = regimeRuCache,
            verdict = slice.verdict, verdictDetail = slice.verdictDetail,
            cancelCondition = slice.cancelCondition,
            plan = slice.plan, levels = slice.levels,
            atr1hAbs = slice.atr1hAbs, atr1hPct = slice.atr1hPct,
            sizing = sizing, targets = scen.targets, scenarios = scen.scenarios,
            notes = notes, existingPosition = existing,
            dataWindowHours = cachedHist.size,
        )
    }

    // текущая цена и режим — фиксируются при свежей загрузке (для шапки паспорта)
    private var lastPrice: Double = 0.0
    private var regimeRuCache: String = "—"
}
