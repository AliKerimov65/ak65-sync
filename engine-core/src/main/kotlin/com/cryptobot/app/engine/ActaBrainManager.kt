package com.cryptobot.app.engine

import com.cryptobot.app.Platform

import com.cryptobot.app.bybit.BybitApi
import com.cryptobot.app.data.ActaConfig
import com.cryptobot.app.data.ActaRevival
import com.cryptobot.app.data.ActaTradePlan
import com.cryptobot.app.data.ActaState
import com.cryptobot.app.data.Prefs
import com.cryptobot.app.data.Side
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

/** Направление вооружённой кампании учитывается до появления ордера/позиции. */
fun actaDirectionalSlotAvailable(
    candidateDir: Int,
    campaigns: List<ActaConfig>,
    stateOf: (String) -> ActaState?,
): Boolean {
    val dirs = campaigns.mapNotNull { b ->
        val st = stateOf(b.id)
        (st?.pos?.side ?: st?.pending?.side)?.let { if (it == Side.BUY) 1 else -1 } ?: b.plan?.dir
    }
    return dirs.count { it == candidateDir } < 2
}

// ═══════════ R276 «ЕДИНЫЙ МОЗГ» — ЕДИНАЯ КОНЦЕПЦИЯ МЕТА-КОНТУРА АЦТА ═══════════
// «Мозг» над АЦТА, пересобран с нуля по единой концепции (сверка «было/стало»
// и инвентарь зачистки — в CHANGELOG 7.12.46):
// ВЫБОР: сканер вселенной топ-40 по обороту (ActaBrainScanner) — гигиена
//   (спред, |funding|, funding-окно ±15 мин), режим подтверждён гистерезисом
//   (ActaRegime.effectiveRegime — то же, что прогрев движка R235), направление
//   по консенсусу ScalpSignals с порогом свежего бота (R235), план: стоп
//   1.56×ATR за круглым уровнем / TP1 1.48×ATR перед круглым (R233), эдж
//   ≥ 1.5× издержек круга.
// КАМПАНИЯ: одна монета = один бот на один цикл; стоп/тейк 50%/безубыток+
//   комиссии/трейлинг/тайм-стоп исполняет движок АЦТА — мозг план не дублирует.
//   Честный итог onCycleClosed (любой исход, ровно один раз), прибыль — в общий
//   депозит (казна — журнальный учёт: live-деньги и так в общем кошельке),
//   бот снят, цикл повторяется.
// СЛОТЫ: 1–3 кампании одновременно (ТЗ: не более трёх монет); направленная
//   диверсификация — не более 2 кампаний в одну сторону (в распродажах альты
//   коррелируют >0.7: три лонга = одна позиция).
// РИСК-КАРКАС (единый; заменил антиспираль R229, ЗЕРКАЛО R246 и ОРАКУЛ R248 —
//   три контура меряли одну сущность на шумовых выборках 5–6 циклов, дублировали
//   гейты друг друга и конфликтовали с защитами движка):
//   1) риск кампании 0.75% депозита, рамки [0.5%; 1%] (§5 guardrails);
//   2) тормоз серии: убыток → риск ×0.75; 2 подряд → ×0.5; 3 подряд → пауза
//      60 мин; 5 подряд → пауза до конца суток UTC; профит → сброс серии;
//   3) СТОП-ДЕНЬ МОЗГА: итог казны за сутки ≤ −1.5% эквити кошелька → новых
//      кампаний нет до 00:00 UTC (открытые доводит движок до штатных выходов);
//   4) ЩИТ: на окне 20 закрытых кампаний винрейт < 35% и сумма < 0 → риск 0.5%
//      и гейт эджа сканера 1.5 → 2.0; выход — винрейт ≥ 45% или сумма окна ≥ 0
//      (гистерезис, без дребезга). Зеркалирования сигнала больше нет: инверсия
//      против подтверждённого тренда — торговля шума, заменена честной
//      деградацией (риск↓ + отбор↑) по статистически значимому окну.
// ТАЙМАУТЫ R228 сохранены: бот не встал за 120 с → ОТКАЗ_ДИРИЖЁРА; входа нет
//   30 мин → ОТКАЗ_ВХОДА (отказ — полноценный исход), символ в карантин 60 мин.
// Fail-closed: любые ошибки сети/данных — пустой проход или пропуск тика,
//   никогда исключение наверх.

class ActaBrainManager private constructor() {

    /** Эпизод закрытой кампании (эпизодическая память R179). */
    data class Episode(val ts: Long, val symbol: String, val dir: Int,
                       val module: String, val score: Double,
                       val net: Double, val reason: String)

    data class UiState(
        val enabled: Boolean = true,
        val live: Boolean = false,
        val slots: Int = 2,
        val phase: String = "ОЖИДАНИЕ",
        val phaseDetail: String = "",
        val active: List<String> = emptyList(),
        val kazna: Double = 0.0,
        val dayPnl: Double = 0.0,
        val cyclesTotal: Int = 0,
        val cyclesWon: Int = 0,
        val consecLosses: Int = 0,
        val riskMul: Double = 1.0,
        val pauseLeftMs: Long = 0L,
        val shieldOn: Boolean = false,      // R276: режим ЩИТА активен
        val candidates: List<String> = emptyList(),
        val lastEpisodes: List<String> = emptyList(),
        val scannerError: String = "",
        val scannerNote: String = "",       // расшифровка гейтов прохода сканера
        val statsResetAtMs: Long = 0L,
    )

    private val prefs = Platform.prefs()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui

    fun remoteUiJson(): JSONObject = JSONObject().apply {
        val s = _ui.value
        put("enabled", prefs.brainEnabled); put("live", prefs.brainLive)
        put("autostart", prefs.brainAutostart); put("slots", prefs.brainSlots)
        put("phase", s.phase); put("phaseDetail", s.phaseDetail)
        put("active", JSONArray(s.active)); put("kazna", s.kazna); put("dayPnl", s.dayPnl)
        put("cyclesTotal", s.cyclesTotal); put("cyclesWon", s.cyclesWon)
        put("consecLosses", s.consecLosses); put("riskMul", s.riskMul)
        put("pauseLeftMs", s.pauseLeftMs); put("shieldOn", s.shieldOn)
        put("candidates", JSONArray(s.candidates)); put("lastEpisodes", JSONArray(s.lastEpisodes))
        put("scannerError", s.scannerError); put("scannerNote", s.scannerNote)
        put("statsResetAtMs", s.statsResetAtMs)
    }

    fun applyRemoteUi(o: JSONObject) {
        if (!Platform.serverViewerMode) return
        fun strings(key: String): List<String> {
            val a = o.optJSONArray(key) ?: return emptyList()
            return (0 until a.length()).map { a.optString(it) }
        }
        _ui.value = UiState(
            enabled = o.optBoolean("enabled", true), live = false,
            slots = o.optInt("slots", 2), phase = o.optString("phase"),
            phaseDetail = o.optString("phaseDetail"), active = strings("active"),
            kazna = o.optDouble("kazna"), dayPnl = o.optDouble("dayPnl"),
            cyclesTotal = o.optInt("cyclesTotal"), cyclesWon = o.optInt("cyclesWon"),
            consecLosses = o.optInt("consecLosses"), riskMul = o.optDouble("riskMul", 1.0),
            pauseLeftMs = o.optLong("pauseLeftMs"), shieldOn = o.optBoolean("shieldOn"),
            candidates = strings("candidates"), lastEpisodes = strings("lastEpisodes"),
            scannerError = o.optString("scannerError"), scannerNote = o.optString("scannerNote"),
            statsResetAtMs = o.optLong("statsResetAtMs"),
        )
    }

    private val plans = mutableMapOf<String, ActaBrainScanner.Candidate>()
    private val armedMs = mutableMapOf<String, Long>()
    private val symbolQuar = mutableMapOf<String, Long>()   // R228: карантин символа → до (мс)
    private var loopStarted = false
    private var dayGuardLoggedKey = ""                      // стоп-день журналируем раз в сутки

    companion object {
        const val ID_PREFIX = "brain-"
        const val LOOP_MS = 30_000L
        const val ARM_TIMEOUT_MS = 120_000L          // бот не встал за 2 мин → честный отказ
    const val ARM_FRESH_MS = 60_000L             // R307: вооружение только по слепку ≤60 с
        const val ENTRY_TIMEOUT_MS = 30 * 60_000L    // R228: входа нет 30 мин → честный снят
        const val ENTRY_QUAR_MS = 60 * 60_000L       // R228: карантин символа после ОТКАЗА_ВХОДА
        // ── единый риск-каркас R276 ──
        const val BASE_RISK = 0.0075                 // риск кампании — как у АЦТА (§6)
        const val RISK_MIN = 0.005                   // рамки §5 guardrails
        const val RISK_MAX = 0.01
        const val STREAK_RISK_1 = 0.75               // множитель риска после 1 убытка
        const val STREAK_RISK_2 = 0.5                // после 2 подряд
        const val PAUSE_3LOSS_MS = 60 * 60_000L      // 3 подряд → пауза запусков 60 мин
        const val STREAK_DAY_HALT = 5                // 5 подряд → пауза до 00:00 UTC
        const val DAY_GUARD_PCT = 0.015              // стоп-день мозга: итог суток ≤ −1.5% эквити
        // ── ЩИТ: честная деградация при доказанном провале окна ──
        // Этап 3 реанимации (аудит 01.12): окно 20→15, встреча 0.35→0.40 —
        // прежний ЩИТ реагировал слишком медленно (20 кампаний ≈ 1.5–2 суток).
        const val SHIELD_WINDOW = ActaRevival.SHIELD_WINDOW
        const val SHIELD_ON_WR = ActaRevival.SHIELD_ON_WR
        const val SHIELD_OFF_WR = ActaRevival.SHIELD_OFF_WR
        const val SHIELD_EDGE_RATIO = 2.0            // гейт эджа сканера в режиме щита
        const val EP_KEEP = 30                       // эпизодическая память
        @Volatile private var instance: ActaBrainManager? = null
        /** Доступ без создания (пульт/трекер не должны поднимать дирижёра). */
        fun peek(): ActaBrainManager? = instance
        fun get(): ActaBrainManager =
            instance ?: synchronized(this) {
                instance ?: ActaBrainManager().also {
                    instance = it
                    it.start()
                }
            }
    }

    private val acta: ActaBotManager by lazy { ActaBotManager.get() }
    private val scanner by lazy {
        ActaBrainScanner(BybitApi(prefs.apiKey, prefs.apiSecret, prefs.environment))
    }

    @Synchronized private fun start() {
        if (loopStarted) return
        loopStarted = true
        if (Platform.serverViewerMode) {
            _ui.value = _ui.value.copy(enabled = prefs.brainEnabled, live = false,
                slots = prefs.brainSlots)
            return
        }
        prefs.clearBrainLegacyKeys()   // R276: зачистка следов снятых контуров (разово, идемпотентно)
        val statsReset = prefs.migrateActaBrainStatisticsIfNeeded()
        ActaContourJournal.attach(prefs)
        if (statsReset) ActaContourJournal.log("СБРОС_СТАТИСТИКИ", "МОЗГ",
            "одноразовая миграция: казна, дневной итог, серии, паузы, ЩИТ и эпизоды обнулены; позиции/ордера/баланс не затронуты")
        resumeBrainBots()
        // R384: тики мозга-сканера АЦТА — контур «АЦТА · Мозг-сканер»
        scope.launch(com.cryptobot.app.data.TrafficMeter.asElement(
            com.cryptobot.app.data.TrafficMeter.ACTA_SCAN)) {
            while (isActive) { runCatching { tick() }; delay(LOOP_MS) } }
    }

    // ─── главный цикл мозга ───
    private suspend fun tick() {
        val now = System.currentTimeMillis()
        val enabled = prefs.brainEnabled
        val live = prefs.brainLive
        val slots = prefs.brainSlots.coerceIn(1, 3)
        rollDay(now)
        val brainBots = acta.bots.value.filter { it.id.startsWith(ID_PREFIX) }
        val running = brainBots.filter { acta.statesOf(it.id)?.value?.status == "RUNNING" }
        // зависшие ARMED: бот создан, но не встал за таймаут → честный отказ
        for (b in brainBots) {
            if (acta.statesOf(b.id)?.value?.status == "RUNNING") continue
            val t0 = armedMs[b.id] ?: continue
            if (now - t0 > ARM_TIMEOUT_MS) {
                armedMs.remove(b.id)
                plans.remove(b.id)
                ActaContourJournal.log("ОТКАЗ_ДИРИЖЁР", b.symbol,
                    "бот не встал за ${ARM_TIMEOUT_MS / 1000}с (гейт занятости/пробная/fee) — снят")
                acta.removeBot(b.id)
            }
        }
        // R228: таймаут входа — бот RUNNING, но позиции/заявки нет дольше
        // ENTRY_TIMEOUT: честный снят (по ТЗ АЦТА отказ от сделки — полноценный
        // исход), символ в карантин сканера; казну и серию убытков НЕ трогаем —
        // это не убыток
        for (b in running) {
            val st = acta.statesOf(b.id)?.value
            if (st?.pos != null || st?.pending != null) {
                armedMs.remove(b.id)   // вход состоялся — таймаут входа снят
                continue
            }
            val t0 = armedMs[b.id] ?: continue
            if (now - t0 > ENTRY_TIMEOUT_MS) {
                armedMs.remove(b.id)
                plans.remove(b.id)
                symbolQuar[b.symbol] = now + ENTRY_QUAR_MS
                ActaContourJournal.log("ОТКАЗ_ВХОДА", b.symbol,
                    "входа нет ${ENTRY_TIMEOUT_MS / 60000} мин (вето движка: режим/EV/сигнал) — " +
                    "кампания снята без сделки (отказ = полноценный исход), символ в карантине 60 мин")
                acta.removeBot(b.id)
            }
        }
        // Стоп-день мозга (R276): итог казны за сутки ≤ −1.5% эквити → запусков
        // нет до 00:00 UTC; открытые кампании доводит движок до штатных выходов
        val equity = equityEstimate()
        val dayGuard = prefs.brainKaznaDayPnl <= -DAY_GUARD_PCT * equity
        if (dayGuard) {
            val key = (now / 86_400_000L).toString()
            if (dayGuardLoggedKey != key) {
                dayGuardLoggedKey = key
                ActaContourJournal.log("СТОПДЕНЬ_МОЗГА", "КОНТУР",
                    "итог суток " + "%+.2f".format(prefs.brainKaznaDayPnl) +
                    " USDT ≤ −1.5% эквити (" + "%.0f".format(equity) +
                    " USDT) — новых кампаний до 00:00 UTC; открытые доводит движок")
            }
        }
        val pauseLeft = prefs.brainPauseUntil - now
        var phase = "ОЖИДАНИЕ"
        var detail = ""
        if (!enabled) {
            phase = "ВЫКЛЮЧЕН"; detail = "контур остановлен оператором"
        } else if (dayGuard) {
            phase = "СТОП-ДЕНЬ"; detail = "итог суток ≤ −1.5% эквити — новых кампаний до 00:00 UTC"
        } else if (pauseLeft > 0) {
            phase = "ПАУЗА СЕРИИ"; detail = "тормоз серии убытков — запуски приостановлены"
        } else if (running.isNotEmpty()) {
            phase = "RUNNING"; detail = "кампания в работе"
        }
        // запуск новых кампаний — только при свободном слоте и без запретов
        if (enabled && !dayGuard && pauseLeft <= 0 && brainBots.size < slots) {
            if (running.isEmpty()) phase = "SCAN"
            val shield = prefs.brainShieldOn
            val list = scanner.scan(now, { sym -> busy(sym) },
                if (shield) SHIELD_EDGE_RATIO else ActaBrainScanner.MIN_EDGE_RATIO, live = live)
            val cand = list.firstOrNull { c ->
                brainBots.none { it.symbol == c.symbol } && slotRule(c, brainBots)
            }
            // R307: кэш сканера — для обнаружения; ВХОД В РЫНОК — только по
            // свежему слепку (≤60 с). Протухший кандидат переоценивается на
            // живых данных; направление изменилось или гейт упал — запуск
            // отменяется, а не входит по устаревшей идее.
            if (cand != null) {
                val minEdge = if (shield) SHIELD_EDGE_RATIO else ActaBrainScanner.MIN_EDGE_RATIO
                val ok = if (now - cand.ts <= ARM_FRESH_MS) cand
                    else scanner.rescore(cand.symbol, now, minEdge, live = live)
                        ?.takeIf { it.dir == cand.dir }
                if (ok != null) arm(ok, live, now, shield)
                else ActaContourJournal.log("СЛЕПОК_ПРОТУХ", cand.symbol,
                    "кандидат старше ${ARM_FRESH_MS / 1000}с не прошёл свежую переоценку " +
                    "в момент вооружения — запуск отменён, ждём нового прохода сканера")
            }
        }
        publish(now, enabled, live, slots, phase, detail, running, pauseLeft)
    }

    /** Эквити общего кошелька — от движков АЦТА (баланс с биржи, P0-10);
     *  fallback 1000 (как PAPER_DEFAULT_EQUITY движка). */
    private fun equityEstimate(): Double =
        acta.bots.value.mapNotNull { acta.statesOf(it.id)?.value?.equityUsdt }
            .filter { it > 0 }.maxOrNull() ?: 1000.0

    private fun busy(sym: String): Boolean =
        PortfolioOccupancy.occupantOf(sym) != null ||
            acta.bots.value.any { it.symbol == sym } ||
            (symbolQuar[sym] ?: 0L) > System.currentTimeMillis()   // R228

    /** Направленная диверсификация (R276): не более 2 кампаний в одну сторону.
     *  Направление работающих — по факту позиции или ожидающей заявки. */
    private fun slotRule(c: ActaBrainScanner.Candidate, running: List<ActaConfig>): Boolean =
        actaDirectionalSlotAvailable(c.dir, running) { acta.statesOf(it)?.value }

    /** Вооружить кампанию: создать бота мозга и стартовать (гейты — в startBot). */
    private suspend fun arm(c: ActaBrainScanner.Candidate, live: Boolean, now: Long, shield: Boolean) {
        val slotIdx = (1..3).firstOrNull { idx ->
            val id = "$ID_PREFIX$idx"
            !plans.containsKey(id) && acta.bots.value.none { it.id == id }
        } ?: return
        val id = "$ID_PREFIX$slotIdx"
        var risk = (BASE_RISK * prefs.brainRiskMul).coerceIn(RISK_MIN, RISK_MAX)
        if (shield) risk = RISK_MIN   // ЩИТ: минимальный риск на кампанию
        // Этап 2 (реанимация): A/B трейлинга — чётная кампания ветка A (1.48×ATR),
        // нечётная — ветка B (2.20×ATR); ветка пишется в журнал, сравнение
        // итогов по веткам — по записям ЗАПУСК_ДИРИЖЁР/итогам циклов
        val trailAb = if (prefs.brainCyclesTotal % 2 == 0) ActaRevival.TRAIL_A
                      else ActaRevival.TRAIL_B
        val tradePlan = ActaTradePlan(
            decisionId = "D" + now.toString(36) + "-" + slotIdx,
            cycleId = "B" + now.toString(36) + slotIdx,
            symbol = c.symbol, dir = c.dir, module = c.module, regime = c.regimeRu,
            score = c.score, atrPct = c.atrPct, stopPct = c.stopPct, tp1Pct = c.tp1Pct,
            trailMult = trailAb, makerFeeRate = c.makerFeeRate, takerFeeRate = c.takerFeeRate,
            feeRatesLive = c.feeRatesLive, spreadPct = c.spreadPct, costPct = c.costPct,
            createdMs = now, expiresMs = now + ENTRY_TIMEOUT_MS)
        val cfg = ActaConfig(id = id, symbol = c.symbol, riskPct = risk,
            rangeModuleOn = false, paperMode = !live, plan = tradePlan)
        plans[id] = c
        armedMs[id] = now
        prefs.brainWasRunning = true
        ActaContourJournal.log("ЗАПУСК_ДИРИЖЁР", c.symbol,
            (if (live) "LIVE" else "СИМ") + " · " + (if (c.dir > 0) "ЛОНГ" else "ШОРТ") +
            " · " + c.module + " · ранг " + "%.2f".format(c.rankScore) +
            " · стоп " + "%.2f".format(c.stopPct) + "% · тейк " + "%.2f".format(c.tp1Pct) +
            "%+трейл " + "%.2f".format(trailAb) + "×ATR" +
            " · R:R 1:" + "%.2f".format(if (c.stopPct > 0) c.tp1Pct / c.stopPct else 0.0) +
            " (TP1/стоп)" +
            " · риск " + "%.2f".format(risk * 100) + "%" +
            (if (shield) " · 🛡ЩИТ" else ""))
        acta.addBot(cfg)
        acta.startBot(id)
    }

    /** Полный итог кампании. Недоверенный legacy не меняет казну, серии, ЩИТ и обучение. */
    fun onCycleClosed(botId: String, symbol: String, net: Double, reason: String, cycleId: String, trusted: Boolean) {
        if (!botId.startsWith(ID_PREFIX)) return
        val now = System.currentTimeMillis()
        rollDay(now)
        val cfg = acta.bots.value.firstOrNull { it.id == botId }
        val candidate = plans.remove(botId)
        val tradePlan = cfg?.plan
        armedMs.remove(botId)
        if (!trusted) {
            ActaContourJournal.log("ЦИКЛ_БЕЗ_АТРИБУЦИИ", symbol,
                "$cycleId закрыт; полная экономика не доказана executions/funding — " +
                "казна, серии, ЩИТ и обучение НЕ изменены. Известный остаток ${"%+.2f".format(net)} USDT")
            scope.launch {
                delay(5_000)
                acta.removeBot(botId)
                prefs.brainWasRunning = acta.bots.value.any { it.id.startsWith(ID_PREFIX) }
            }
            return
        }
        prefs.brainKazna = prefs.brainKazna + net
        prefs.brainKaznaDayPnl = prefs.brainKaznaDayPnl + net
        prefs.brainCyclesTotal = prefs.brainCyclesTotal + 1
        if (net >= 0) prefs.brainCyclesWon = prefs.brainCyclesWon + 1
        if (net < 0) {
            prefs.brainConsecLosses = prefs.brainConsecLosses + 1
            prefs.brainRiskMul = if (prefs.brainConsecLosses >= 2) STREAK_RISK_2 else STREAK_RISK_1
            if (prefs.brainConsecLosses >= STREAK_DAY_HALT) {
                prefs.brainConsecLosses = 0
                prefs.brainPauseUntil = (now / 86_400_000L + 1) * 86_400_000L
                ActaContourJournal.log("ПАУЗА_ДИРИЖЁРА", symbol,
                    "$STREAK_DAY_HALT убыточных кампаний подряд — пауза запусков до 00:00 UTC (R276)")
            } else if (prefs.brainConsecLosses >= 3) {
                prefs.brainPauseUntil = now + PAUSE_3LOSS_MS
                ActaContourJournal.log("ПАУЗА_ДИРИЖЁРА", symbol,
                    "3 убыточные кампании подряд — пауза запусков 60 мин (R276)")
            }
        } else {
            prefs.brainConsecLosses = 0
            prefs.brainRiskMul = 1.0
        }
        val eps = loadEpisodes().toMutableList()
        eps.add(0, Episode(now, symbol, candidate?.dir ?: tradePlan?.dir ?: 0,
            candidate?.module ?: tradePlan?.module ?: "?",
            candidate?.score ?: tradePlan?.score ?: 0.0, net, reason))
        while (eps.size > EP_KEEP) eps.removeAt(eps.size - 1)
        saveEpisodes(eps)
        ActaContourJournal.log("ЦИКЛ_ДИРИЖЁРА", symbol,
            (if (net >= 0) "ПРОФИТ " else "УБЫТОК ") + "%+.2f".format(net) + " USDT · " +
            reason + " · казна " + "%+.2f".format(prefs.brainKazna) +
            (if (prefs.brainLive) "" else " [сим]"), net)
        val win = eps.take(SHIELD_WINDOW)
        if (win.size >= SHIELD_WINDOW) {
            val wr = win.count { it.net >= 0 }.toDouble() / win.size
            val sum = win.sumOf { it.net }
            if (!prefs.brainShieldOn && wr < SHIELD_ON_WR && sum < 0) {
                prefs.brainShieldOn = true
                ActaContourJournal.log("ЩИТ_ВКЛ", symbol,
                    "винрейт окна $SHIELD_WINDOW кампаний " + "%.0f".format(wr * 100) +
                    "% при сумме " + "%+.2f".format(sum) + " USDT — риск 0.5%, " +
                    "гейт эджа ×" + "%.1f".format(SHIELD_EDGE_RATIO) + " до восстановления винрейта ≥45% (R276)")
            } else if (prefs.brainShieldOn && (wr >= SHIELD_OFF_WR || sum >= 0)) {
                prefs.brainShieldOn = false
                ActaContourJournal.log("ЩИТ_ВЫКЛ", symbol,
                    "винрейт окна " + "%.0f".format(wr * 100) + "% / сумма " +
                    "%+.2f".format(sum) + " USDT — щит снят, штатный режим (R276)")
            }
        }
        scope.launch {
            delay(5_000)
            acta.removeBot(botId)
            prefs.brainWasRunning = acta.bots.value.any { it.id.startsWith(ID_PREFIX) }
        }
    }

    /** Пережить перезапуск приложения: боты мозга со снимком позиции —
     *  штатное продолжение (ownResume в startBot), без позиции — снять. */
    private fun resumeBrainBots() {
        val list = acta.bots.value.filter { it.id.startsWith(ID_PREFIX) }
        for (b in list) {
            val snap = runCatching { prefs.loadActaSnap(b.id) }.getOrNull()
            val hasPos = snap?.optJSONObject("pos") != null ||
                snap?.optJSONObject("pending") != null
            if (hasPos && prefs.brainWasRunning) {
                armedMs[b.id] = System.currentTimeMillis()
                acta.startBot(b.id)
            } else acta.removeBot(b.id)
        }
    }

    private fun rollDay(now: Long) {
        val key = (now / 86_400_000L).toString()
        if (prefs.brainKaznaDayKey != key) {
            prefs.brainKaznaDayKey = key
            prefs.brainKaznaDayPnl = 0.0
        }
    }

    private fun publish(now: Long, enabled: Boolean, live: Boolean, slots: Int,
                        phase: String, detail: String, running: List<ActaConfig>,
                        pauseLeft: Long) {
        val active = running.map { b ->
            val plan = plans[b.id]
            val st = acta.statesOf(b.id)?.value
            val dirTxt = st?.pos?.let { if (it.side == Side.BUY) "ЛОНГ" else "ШОРТ" }
                ?: plan?.let { if (it.dir > 0) "ЛОНГ→вход" else "ШОРТ→вход" }
                ?: b.plan?.let { if (it.dir > 0) "ЛОНГ→вход" else "ШОРТ→вход" } ?: "—"
            b.symbol + " " + dirTxt + (plan?.let {
                " · план: стоп " + "%.2f".format(it.stopPct) + "% · тейк " +
                "%.2f".format(it.tp1Pct) + "%+трейл · эдж×" + "%.1f".format(it.edgeRatio)
            } ?: b.plan?.let {
                " · план: стоп " + "%.2f".format(it.stopPct) + "% · тейк " +
                "%.2f".format(it.tp1Pct) + "%+трейл · издержки " + "%.3f".format(it.costPct) + "%"
            } ?: "")
        }
        val candTxt = scanner.candidates.take(3).map {
            it.symbol + " " + (if (it.dir > 0) "Л" else "Ш") + " ранг " + "%.2f".format(it.rankScore)
        }
        val eps = loadEpisodes().take(3).map {
            val t = java.text.SimpleDateFormat("dd.MM HH:mm", java.util.Locale.US)
                .format(java.util.Date(it.ts))
            t + " " + it.symbol + " " + "%+.2f".format(it.net)
        }
        _ui.value = UiState(enabled, live, slots, phase, detail, active,
            prefs.brainKazna, prefs.brainKaznaDayPnl, prefs.brainCyclesTotal,
            prefs.brainCyclesWon, prefs.brainConsecLosses, prefs.brainRiskMul,
            pauseLeft.coerceAtLeast(0), prefs.brainShieldOn,
            candTxt, eps, scanner.lastError, scanner.lastGateNote, prefs.brainStatsResetAtMs)
    }

    /** Ручной сброс только внутренней статистики/обучения. Позиции, ордера и баланс не затрагиваются. */
    fun resetStatistics() {
        if (Platform.serverViewerMode) return
        prefs.resetActaBrainStatistics()
        _ui.value = _ui.value.copy(
            kazna = 0.0, dayPnl = 0.0, cyclesTotal = 0, cyclesWon = 0,
            consecLosses = 0, riskMul = 1.0, pauseLeftMs = 0L,
            shieldOn = false, lastEpisodes = emptyList(), statsResetAtMs = prefs.brainStatsResetAtMs)
        ActaContourJournal.log("СБРОС_СТАТИСТИКИ", "МОЗГ",
            "ручной сброс: только казна, дневной итог, серии, паузы, ЩИТ и эпизоды; позиции/ордера/баланс не затронуты")
    }

    // ─── эпизодическая память (JSON в Prefs) ───
    private fun loadEpisodes(): List<Episode> {
        val arr = runCatching { JSONArray(prefs.brainEpisodesJson) }.getOrNull() ?: return emptyList()
        val out = mutableListOf<Episode>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            // старые записи (с полями mir/ses снятых контуров) читаются штатно —
            // лишние ключи JSON игнорируются
            out += Episode(o.optLong("ts"), o.optString("symbol"), o.optInt("dir"),
                o.optString("module"), o.optDouble("score"),
                o.optDouble("net"), o.optString("reason"))
        }
        return out
    }

    private fun saveEpisodes(list: List<Episode>) {
        val arr = JSONArray()
        for (e in list) {
            arr.put(JSONObject()
                .put("ts", e.ts).put("symbol", e.symbol).put("dir", e.dir)
                .put("module", e.module).put("score", e.score)
                .put("net", e.net).put("reason", e.reason))
        }
        prefs.brainEpisodesJson = arr.toString()
    }
}
