package com.cryptobot.app.engine

import com.cryptobot.app.bybit.BybitApi
import com.cryptobot.app.data.ActaParams
import com.cryptobot.app.data.ActaRevival
import com.cryptobot.app.data.Candle
import com.cryptobot.app.data.Ticker
import com.cryptobot.app.indicators.ActaRegime
import com.cryptobot.app.indicators.ScalpSignals

// ═══ R276 «ЕДИНЫЙ МОЗГ» (бывш. R226): СКАНЕР ВСЕЛЕННОЙ + СКОРИНГ СЕТАПОВ ═══
// Периодический анализ топ-монет Bybit (публичные эндпоинты — работает и без
// ключей: подпись нужна только приватным вызовам). Гигиена вселенной → глубокий
// скоринг на ГОТОВЫХ модулях движка (ActaRegime.computeFeatures +
// ScalpSignals.evaluate — не строим с нуля, доктрина «ничего не выдумывать»).
// Отбор честный: режим строго TREND_UP/DOWN, направление сигнала согласовано
// с режимом, эдж ≥ minEdgeRatio× издержек (1.5 штатно; 2.0 под ЩИТОМ R276,
// ставки — консервативный fallback VIP0). Гигиена: спред, |фандинг|, окно
// ±15 мин вокруг funding-начисления. Любая ошибка сети/данных → старый кэш
// или пустой проход (fail-closed), никогда — исключение.

class ActaBrainScanner(private val api: BybitApi) {

    data class Candidate(
        val symbol: String,
        val dir: Int,               // +1 лонг / −1 шорт
        val module: String,         // "TREND" (v1: только трендовый модуль)
        val regimeRu: String,       // режим по-русски (для UI)
        val score: Double,          // ScalpSignals −1..+1
        val rankScore: Double,      // |score| × edgeRatio — ранг кандидата
        val atrPct: Double,
        val stopPct: Double,        // план: стоп (1.56 ATR, R233 — за круглым)
        val tp1Pct: Double,         // план: TP1 на 50% объёма (1.48 ATR, R233 — перед круглым)
        val targetPct: Double,      // план: трейлинг-ориентир (≥2R)
        val edgeRatio: Double,      // эдж / издержки
        val turnover24h: Double,
        val fundingRate: Double,
        val ts: Long = 0L,            // R307: метка слепка — вооружение только по свежему
        val makerFeeRate: Double = FALLBACK_MAKER,
        val takerFeeRate: Double = FALLBACK_TAKER,
        val feeRatesLive: Boolean = false,
        val spreadPct: Double = 0.0,
        val costPct: Double = 0.0,
    )

    companion object {
        const val TOP_TURNOVER = 40          // первичная вселенная — топ по обороту
        const val DEEP_SCAN = 12             // глубокий скоринг — первые N после гигиены
        const val MAX_SPREAD_PCT = 0.05
        const val MAX_FUNDING_ABS = 0.001    // 0.1%/8ч
        const val FUNDING_GUARD_MIN = 15L    // R276: ±15 мин вокруг начисления — вне входа
        const val FALLBACK_TAKER = 0.00055   // VIP0 — зеркало движка
        const val FALLBACK_MAKER = 0.0002
        const val SLIPPAGE_PCT = 0.03        // проскальзывание, % — как в движке
        // Геометрия — реанимация (аудит 01.12, Этап 2): «магниты» R233 не
        // доказаны; исполнимый R:R ≥1.2 (TP1/стоп = 1.60/1.30 ≈ 1.23).
        // Значения — единый источник ActaRevival (движок берёт те же).
        const val STOP_ATR = ActaRevival.STOP_ATR
        const val TP1_ATR = ActaRevival.TP1_ATR
        const val MIN_EDGE_RATIO = 1.5       // полноразмерный EV-гейт движка
        const val SCAN_MS = 5 * 60_000L      // кэш полного прохода
        const val REGIME_BARS = 6            // R228: хвост баров для машины гистерезиса
    }

    @Volatile var lastScanMs = 0L; private set
    @Volatile private var lastScanLive = false
    @Volatile var candidates: List<Candidate> = emptyList(); private set
    @Volatile var lastError = ""; private set
    @Volatile var lastGateNote = ""; private set   // R271 (Б3): расшифровка гейтов прохода

    private fun closed(c: List<Candle>, barMs: Long, now: Long): List<Candle> =
        c.filter { it.startTime + barMs <= now }

    /** Полный проход сканирования (кэш 5 мин); busy(sym)=true — монета занята
     *  другим контуром или уже есть у АЦТА-ботов. minEdgeRatio — порог эджа
     *  (штатно MIN_EDGE_RATIO=1.5; под ЩИТОМ R276 мозг передаёт 2.0). */
    suspend fun scan(now: Long, busy: (String) -> Boolean,
                     minEdgeRatio: Double = MIN_EDGE_RATIO, live: Boolean = false): List<Candidate> {
        if (now - lastScanMs < SCAN_MS && live == lastScanLive) return candidates.filter { !busy(it.symbol) }
        val tickers = runCatching { api.tickers("linear") }.getOrNull() ?: run {
            lastError = "тикеры недоступны"
            return candidates.filter { !busy(it.symbol) }   // fail-closed: старый кэш
        }
        lastError = ""
        val universe = tickers.filter {
            it.symbol.endsWith("USDT") && it.lastPrice > 0 && it.turnover24h > 0
        }.sortedByDescending { it.turnover24h }.take(TOP_TURNOVER)
        // R271 (Б3): счётчики отказов по гейтам — пустой проход обязан назвать причину
        var nBusy = 0; var nHyg = 0; var nData = 0
        var nRegime = 0; var nSignal = 0; var nEdge = 0; var nFund = 0
        var nVol = 0; var nSenior = 0   // Этап 1 реанимации: новые гейты со счётчиками
        val hygienic = universe.filter { t ->
            if (busy(t.symbol)) { nBusy++; return@filter false }
            if (kotlin.math.abs(t.fundingRate) > MAX_FUNDING_ABS) { nHyg++; return@filter false }
            // R276: ±15 мин вокруг funding-начисления — цена искажена, вход запрещён
            if (t.nextFundingTime > 0 &&
                kotlin.math.abs(t.nextFundingTime - now) <= FUNDING_GUARD_MIN * 60_000L) {
                nFund++; return@filter false
            }
            val spread = if (t.bid1Price > 0 && t.ask1Price > t.bid1Price)
                (t.ask1Price - t.bid1Price) / t.lastPrice * 100.0 else 0.0
            if (spread > MAX_SPREAD_PCT) { nHyg++; return@filter false }
            true
        }.take(DEEP_SCAN)
        val accepted = mutableListOf<Candidate>()
        for (t in hygienic) {
            val cand = deepEvaluate(t, now, minEdgeRatio, live) { gate ->
                when (gate) {
                    "DATA" -> nData++
                    "REGIME" -> nRegime++
                    "SIGNAL" -> nSignal++
                    "EDGE" -> nEdge++
                    "VOLUME" -> nVol++
                    "SENIOR" -> nSenior++
                }
            }
            if (cand != null) accepted += cand
        }
        candidates = accepted.sortedByDescending { it.rankScore }
        lastScanMs = now
        lastScanLive = live
        lastGateNote = "проход: топ-" + universe.size + " · занято " + nBusy +
            " · гигиена " + nHyg + " · funding-окно " + nFund +
            " · нет данных " + nData + " · режим " + nRegime +
            " · сигнал " + nSignal + " · объём " + nVol +
            " · ст.ТФ " + nSenior + " · эдж " + nEdge + " → принято " + accepted.size
        return candidates
    }

    /** Глубокая оценка одного тикера: свечи → признаки → режимный гистерезис
     *  → направление → геометрия/эдж. onGate получает код отказа
     *  (DATA/REGIME/SIGNAL/EDGE) для счётчиков прохода. R307: выделено из
     *  scan(), чтобы момент вооружения переоценивал кандидата СВЕЖО (rescore). */
    private suspend fun deepEvaluate(t: Ticker, now: Long, minEdgeRatio: Double, live: Boolean,
                                     onGate: (String) -> Unit): Candidate? {
        val c5raw = runCatching { api.klines(t.symbol, "5", 120) }.getOrNull()
        val c15raw = runCatching { api.klines(t.symbol, "15", 80) }.getOrNull()
        if (c5raw == null || c15raw == null) { onGate("DATA"); return null }
        val c5 = closed(c5raw, 300_000L, now)
        val c15 = closed(c15raw, 900_000L, now)
        if (c5.size < 60) { onGate("DATA"); return null }
        val spread = if (t.bid1Price > 0 && t.ask1Price > t.bid1Price)
            (t.ask1Price - t.bid1Price) / t.lastPrice * 100.0 else 0.0
        val f = ActaRegime.computeFeatures(c5, c15, spread,
            t.fundingRate, t.nextFundingTime, now)
        if (f == null) { onGate("DATA"); return null }
        // R228: режим обязан быть ПОДТВЕРЖДЁН гистерезисом (§3.3.1), как у
        // движка — иначе свежий бот гарантированно сидит в VETO_REGIME
        // первые бары (калибровка из stable=null). Прогоняем чистую
        // машину ActaRegime.effectiveRegime по сырым режимам хвоста баров;
        // признаки исторических баров — на тех же закрытых свечах
        // (funding/спред — текущие, допустимое приближение для сканера).
        val rawSeries = mutableListOf<ActaRegime.Regime>()
        var seriesOk = true
        for (idx in (c5.size - REGIME_BARS).coerceAtLeast(0) until c5.size) {
            val barNow = c5[idx].startTime + 300_000L
            val c15h = c15.filter { it.startTime + 900_000L <= barNow }
            val fh = ActaRegime.computeFeatures(c5.subList(0, idx + 1), c15h,
                spread, t.fundingRate, t.nextFundingTime, barNow)
            if (fh == null) { seriesOk = false; break }
            rawSeries += ActaRegime.classifyRaw(fh)
        }
        if (!seriesOk) { onGate("DATA"); return null }
        val regime = ActaRegime.effectiveRegime(rawSeries)
        if (regime != ActaRegime.Regime.TREND_UP && regime != ActaRegime.Regime.TREND_DOWN) { onGate("REGIME"); return null }
        val snap = ScalpSignals.evaluate(c5)
        if (snap == null) { onGate("DATA"); return null }
        // R235 (единая доктрина): порог направления = порогу свежего бота
        // (ActaParams.thrIn, дефолт 0.45, строгое сравнение как в trendSignal)
        // — раньше здесь был свой 0.5: дирижёр вооружал кандидатов, которых
        // движок потом резал NO_SIGNAL (ложные запуски → карантин R228)
        val dir = when {
            snap.score > ActaParams().thrIn -> 1
            snap.score < -ActaParams().thrIn -> -1
            else -> { onGate("SIGNAL"); return null }
        }
        // направление обязано совпасть с режимом (иначе движок отклонит вход)
        if (regime == ActaRegime.Regime.TREND_UP && dir < 0) { onGate("SIGNAL"); return null }
        if (regime == ActaRegime.Regime.TREND_DOWN && dir > 0) { onGate("SIGNAL"); return null }
        // Этап 1 (реанимация): импульс подтверждён объёмом и согласован со старшим ТФ
        if (f.volRatio < ActaRevival.MIN_VOL_RATIO) { onGate("VOLUME"); return null }
        val impulse = ActaRevival.seniorImpulse(c15)
        if (impulse == 0 || impulse != dir) { onGate("SENIOR"); return null }
        // Геометрия плана. Несуществующий TP2 в EV больше не подставляется:
        // ожидаемый результат трейлинга неизвестен, поэтому сравниваем TP1 с полной ценой круга.
        val stopPct = STOP_ATR * f.atrPct
        val tp1Pct = TP1_ATR * f.atrPct
        val targetPct = 2.0 * stopPct // только информационный ориентир, не исполняемый выход
        val rates = runCatching { api.feeRate(t.symbol) }.getOrNull()
        if (rates == null && live) { onGate("DATA"); return null } // live без фактических fee — fail-closed
        val maker = rates?.second ?: FALLBACK_MAKER
        val taker = rates?.first ?: FALLBACK_TAKER
        val edgePct = tp1Pct
        val costPct = (maker + taker) * 100 + spread + SLIPPAGE_PCT
        // Этап 2 (реанимация) + аудит Решение 4: единый fee-пол 4×(maker+taker)
        if (edgePct < ActaRevival.feeFloorPct(maker, taker)) { onGate("EDGE"); return null }
        val edgeRatio = if (costPct > 0) edgePct / costPct else 0.0
        if (edgeRatio < minEdgeRatio) { onGate("EDGE"); return null }
        return Candidate(
            symbol = t.symbol, dir = dir, module = "TREND",
            regimeRu = regime.ru, score = snap.score,
            rankScore = kotlin.math.abs(snap.score) * edgeRatio,
            atrPct = f.atrPct, stopPct = stopPct, tp1Pct = tp1Pct,
            targetPct = targetPct, edgeRatio = edgeRatio,
            turnover24h = t.turnover24h, fundingRate = t.fundingRate, ts = now,
            makerFeeRate = maker, takerFeeRate = taker, feeRatesLive = rates != null,
            spreadPct = spread, costPct = costPct)
    }

    /** R307: свежая переоценка ОДНОГО символа в момент вооружения — мимо кэша.
     *  Та же гигиена и глубокая оценка, что у полного прохода. null — слепок
     *  не подтверждён (гигиена/данные/режим/направление/эдж), запуск отменяем. */
    suspend fun rescore(symbol: String, now: Long,
                        minEdgeRatio: Double = MIN_EDGE_RATIO, live: Boolean = false): Candidate? {
        val t = runCatching { api.tickers("linear", symbol) }.getOrNull()
            ?.firstOrNull { it.symbol == symbol } ?: return null
        if (kotlin.math.abs(t.fundingRate) > MAX_FUNDING_ABS) return null
        if (t.nextFundingTime > 0 &&
            kotlin.math.abs(t.nextFundingTime - now) <= FUNDING_GUARD_MIN * 60_000L) return null
        val spread = if (t.bid1Price > 0 && t.ask1Price > t.bid1Price)
            (t.ask1Price - t.bid1Price) / t.lastPrice * 100.0 else 0.0
        if (spread > MAX_SPREAD_PCT) return null
        return deepEvaluate(t, now, minEdgeRatio, live) {}
    }
}
