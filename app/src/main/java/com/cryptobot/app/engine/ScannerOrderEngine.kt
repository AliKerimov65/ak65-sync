package com.cryptobot.app.engine

import android.content.Context
import com.cryptobot.app.bybit.BybitApi
import com.cryptobot.app.bybit.BybitEnv
import com.cryptobot.app.bybit.ErrorClassifier
import com.cryptobot.app.bybit.FeeLedger
import com.cryptobot.app.bybit.LivePriceFeed
import com.cryptobot.app.data.Prefs
import com.cryptobot.app.data.PrefsAndroid
import com.cryptobot.app.data.PositionInfo
import com.cryptobot.app.data.ScannerOrder
import com.cryptobot.app.data.ScannerOrderMode
import com.cryptobot.app.data.ScannerOrderSide
import com.cryptobot.app.data.ScannerOrderSource
import com.cryptobot.app.data.ScannerOrderStatus
import com.cryptobot.app.data.Candle
import com.cryptobot.app.data.Side
import com.cryptobot.app.scanner.EntrySignal
import com.cryptobot.app.scanner.SignalBlock
import com.cryptobot.app.scanner.SweepDetector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Локальный валидационный отказ риск-движка (гварды, мьютекс блоков, нет
 * живой цены, отказ плана, объём ниже минимума биржи и т.п.). НЕ путать с
 * [BybitApi.ApiException]: это не ошибка биржи, ордер в списке не создаётся.
 */
private class LocalRejectException(val reason: String) :
    Exception("Отклонено риск-движком: $reason")

/**
 * Движок-супервизор ордеров сканера ДВУХ БЛОКОВ (R71, ТЗ «антиманипуляция»).
 *
 *  - Создание — ТОЛЬКО из сигнала [EntrySignal] (авто-исполнение или ручной
 *    запуск из карточки сигнала). Размер — от риска на сделку (§8.2), плечо —
 *    от модельного стопа (ScannerRisk.planFromSignal; R208: у Б1 — биржевая
 *    страховка 1.3× за модельным SL, плечо от дистанции страховки ×1.5).
 *  - Блок 1: вход ЛИМИТОМ в глубине ноги выноса (50% от экстремума к L, R134);
 *    R135: resting-лимит выставляется СРАЗУ при активном сигнале (не дожидаясь
 *    прихода цены к зоне), снятие через 30 мин без филла
 *    без фила (§6.5, статус PENDING_ENTRY); SL модели исполняется по закрытию
 *    1H (провал модели §6.6); биржевой «страховой» стоп удалён (R117);
 *    лестница TP устава блока (Б1 — R377: TP1/TP2 50/50, TP3 упразднён) reduce-only лимитами на бирже (после открытия,
 *    с ретраями и сверкой); после TP1 стоп → безубыток (вход + круг комиссий
 *    ×1.1, А6); после TP2 — трал по экстремумам закрытых 1H; тайм-стопы Б1
 *    удалены (R76; тайм-стоп есть только у Блока 3, §2.5, R86).
 *  - Блок 2: скальп по таблице §7.4 (S1 маркет, S2/S3 лимит), узкий стоп на
 *    бирже, правило «мгновенного возврата» (§7.5); тайм-стопы удалены (R76).
 *  - Мьютекс §8.1: одновременные позиции блоков по монете запрещены (R86: три блока)
 *    аппаратно на уровне этого исполнителя.
 *  - Связь TP/SL с Bybit (запрос пользователя R71): сверка каждые
 *    EXCH_CHECK_MS — stopLoss позиции и наличие лимитных TP на бирже;
 *    пропавшее перевыставляется, событие «🔁» в журнал ордера.
 *
 * PAPER — «исполнение» по живой цене LivePriceFeed, комиссии maker/taker.
 * REAL — поллинг позиции ~6 с, комиссии из execution/list, восстановление
 * филлов биржевых TP из исполнений (R61), часовой сторож дедлайнов (R34).
 */
class ScannerOrderEngine private constructor(context: Context) {

    init {
        // R164 (Э1): реестр занятости портфеля — провайдер авто-исполнения сканера
        PortfolioOccupancy.register {
            runCatching {
                _orders.value.filter { it.status.isActive }.associate {
                    it.symbol to PortfolioOccupancy.Occupant(
                        "СКАНЕР", "активный ордер авто-исполнения сканера (" + it.status.name + ")")
                }
            }.getOrDefault(emptyMap())
        }
    }

    private val prefs = PrefsAndroid.from(context.applicationContext)
    // R165 (А2): контурный журнал AlgoTrading — инициализация до любых событий
    private val contourJournalInit: Unit = AlgoContourJournal.attach(prefs)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default +
        kotlinx.coroutines.CoroutineExceptionHandler { _, t ->
            logEvent("⚠ внутренняя ошибка движка ордеров: ${t.javaClass.simpleName}: ${t.message}")
        })

    // SENT при загрузке = ордер застрял между отправкой и подтверждением
    // (процесс был убит) — честно помечаем ошибкой, трекинг не возобновляем.
    private val _orders = MutableStateFlow(
        prefs.loadScannerOrders().map {
            if (it.status == ScannerOrderStatus.SENT)
                it.copy(status = ScannerOrderStatus.ERROR,
                    note = "прервано перезапуском приложения",
                    closedAt = System.currentTimeMillis())
            else it
        }.take(MAX_ORDERS)
    )
    val orders: StateFlow<List<ScannerOrder>> = _orders

    /** Журнал движка (авто-пропуски, закрытия, ошибки) — суточный цикл (TTL 24ч,
     *  JournalCycle), переживает перезапуск (R153); раньше был только в памяти. */
    private val journalTs =
        java.util.concurrent.CopyOnWriteArrayList<Pair<Long, String>>(prefs.loadScanEventsTs())
    private val _events = MutableStateFlow<List<String>>(journalTs.map { it.second })
    val events: StateFlow<List<String>> = _events


    // ---- аудит эффективности ордеров (шапка сканера, итоги каждый час) ----
    private val _effectFindings = MutableStateFlow(prefs.loadEffectFindings())
    val effectFindings: StateFlow<List<OrderEffectAnalyzer.Finding>> = _effectFindings
    private val _effectSummary = MutableStateFlow(prefs.loadEffectSummary())
    val effectSummary: StateFlow<OrderEffectAnalyzer.Summary?> = _effectSummary
    private val _effectJournal = MutableStateFlow(
        prefs.loadEffectJournal(System.currentTimeMillis()))
    val effectJournal: StateFlow<List<OrderEffectAnalyzer.Summary>> = _effectJournal

    init {
        // R360: сброс статистики контура (idempotent; attach журнала тоже зовёт,
        // первая из точек старта побеждает, вторая — немедленный возврат)
        AlgoStatsReset.runIfNeeded(prefs)
        // R265 «ЗАМЕР»: восстановление измерительных агрегатов (переживают рестарт)
        B1FillStats.restore(prefs.b1FillStatsJson)
        // Авто-очистка мёртвых ERROR-заглушек PAPER
        val dead = _orders.value.filter {
            it.status == ScannerOrderStatus.ERROR && it.mode == ScannerOrderMode.PAPER
        }
        if (dead.isNotEmpty()) {
            val deadIds = dead.mapTo(HashSet()) { it.id }
            _orders.value = _orders.value.filterNot { it.id in deadIds }
            prefs.saveScannerOrders(_orders.value)
            val syms = dead.map { it.symbol }.take(5).joinToString(", ")
            logEvent("🧹 удалены ошибочные PAPER-ордера: ${dead.size} ($syms)")
        }
        // Точка отсчёта «Всего с момента работы бота»
        val cum0 = prefs.loadScannerPerfCum()
        if (cum0.sinceMs <= 0L) {
            val earliest = _orders.value.map { it.createdAt }.filter { it > 0L }.minOrNull()
            val since = minOf(System.currentTimeMillis(), earliest ?: Long.MAX_VALUE)
            prefs.saveScannerPerfCum(cum0.copy(sinceMs = since))
        }
        // R210 (7.5.0, RC-3): одноразовый сброс ОТРАВЛЕННОЙ статистики Б2
        // (фантомные исходы двойных закрытий — аудит Б2, P0-2, 21.09.2026):
        // чистая база для честного «до/после» фиксов P0-1/P0-2
        if (!prefs.b2StatsReset239Done) {
            val n0 = resetB2Stats()
            prefs.b2StatsReset239Done = true
            if (n0 > 0) logEvent("🧹 Миграция 7.5.0: статистика Б2 обнулена " +
                "($n0 закрытых ордеров Б2) — чистая база после фиксов §7.5/closePaper (R210)")
        }
    }

    /** Дедуп авто-сигналов: EntrySignal.id (блок|символ|сторона|сетап|уровень|бар). */
    private val processedSignals = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** WS-подписки paper-ордеров: symbol → listener. */
    private val tickListeners = mutableMapOf<String, LivePriceFeed.TickListener>()
    private val orderMutex = Mutex()
    private var realPollJob: kotlinx.coroutines.Job? = null
    private var clockJob: kotlinx.coroutines.Job? = null

    /** Кэш klines для правил 1H/15m в трекинге (TTL KLINES_TTL_MS). */
    private val klinesCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<Candle>>>()

    // ---------------- Журнал ----------------

    private fun stamp(ts: Long = System.currentTimeMillis()): String =
        SimpleDateFormat("dd.MM HH:mm:ss", Locale.getDefault()).format(Date(ts))

    private fun logEvent(msg: String) {
        val now = System.currentTimeMillis()
        val list = JournalCycle.appended(journalTs.toList(), now, "[${stamp(now)}] $msg")
        journalTs.clear(); journalTs.addAll(list)
        _events.value = list.map { it.second }
        runCatching { prefs.saveScanEventsTs(list) }
        // R165 (А3): зеркало событий движка в контурный журнал AlgoTrading —
        // след ордера не дробится между журналами (Д4).
        // R166 (П3): 🚫-серии отказов гейтов НЕ зеркалим — их уже несёт
        // ОТКАЗ_ГЕЙТА ScannerLoop (кап 25 + сводка «ещё N»); иначе один проход
        // писал каждый отказ 2–3 раза и буфер 2000 жил ~2 часа вместо суток.
        if (msg.startsWith("🚫")) return
        val cType = when {
            msg.startsWith("🎯 авто-вход") -> "АВТО_ВХОД"
            msg.startsWith("⛔ авто ") -> "АВТО_ОТКАЗ"
            else -> "ДВИЖОК"
        }
        if (cType == "АВТО_ВХОД") AlgoContourJournal.noteFire()
        // R282: зеркало отказов — через dedupLog (одна причина × флап сигнала
        // давала сотни строк в час); АВТО_ВХОД и ДВИЖОК пишутся как прежде —
        // исполнения и закрытия подавлять нельзя.
        if (cType == "АВТО_ОТКАЗ") AlgoContourJournal.dedupLog(cType, "—", msg)
        else AlgoContourJournal.log(cType, "—", msg)
    }

    /** Внешняя запись в журнал (причины отказов гейтов сигналов, ScannerLoop). */
    fun logExternal(msg: String) = logEvent(msg)

    private fun updateOrder(id: String, transform: (ScannerOrder) -> ScannerOrder) {
        val list = _orders.value.map { if (it.id == id) transform(it) else it }
        _orders.value = list
        prefs.saveScannerOrders(list)
    }

    private fun addOrder(o: ScannerOrder) {
        val merged = listOf(o) + _orders.value
        // вытесненные из окна ордера сворачиваем в накопитель «Всего»
        val dropped = merged.drop(MAX_ORDERS)
        if (dropped.isNotEmpty()) {
            var cum = prefs.loadScannerPerfCum()
            cum = cum.copy(opened = cum.opened + dropped.size)
            dropped.asReversed().forEach { cum = cum.fold(it) }
            prefs.saveScannerPerfCum(cum)
        }
        val list = merged.take(MAX_ORDERS)
        _orders.value = list
        prefs.saveScannerOrders(list)
    }

    // ---------------- Аудит эффективности ----------------

    /** Аудит закрытого ордера: находки WARN/FAIL — в хранилище и журнал. */
    private fun auditOnClose(orderId: String) {
        val o = _orders.value.firstOrNull { it.id == orderId } ?: return
        if (o.isActive) return
        // R76: атрибуция результата таймфрейму слежения, породившему сигнал
        // (автовыбор ТФ 5/15/30 по эффективности — ScannerTfStats)
        // R79: только СОСТОЯВШИЕСЯ сделки — отмена/экспирация НЕисполненного
        // лимита не результат ТФ (нулевые «закрытия» занижали винрейт ТФ и
        // смещали автовыбор таймфрейма)
        if (o.entryFilled) runCatching {
            val stats = com.cryptobot.app.scanner.ScannerTfStats.fromJson(prefs.scannerTfStatsJson)
            // R99 (Т-4): атрибуция по паре «блок×ТФ» (у Б2/Б3 свои ТФ)
            prefs.scannerTfStatsJson = com.cryptobot.app.scanner.ScannerTfStats.toJson(
                com.cryptobot.app.scanner.ScannerTfStats.registerClose(stats,
                    o.block, o.signalTfMin, o.netPnl))
        }
        val found = OrderEffectAnalyzer.analyze(o)
            .filter { it.severity != OrderEffectAnalyzer.Severity.INFO }
        if (found.isNotEmpty()) {
            val merged = (_effectFindings.value + found)
                .takeLast(OrderEffectAnalyzer.MAX_STORED_FINDINGS)
            _effectFindings.value = merged
            prefs.saveEffectFindings(merged)
            val worst = found.maxBy { it.severity }
            val icon = if (worst.severity == OrderEffectAnalyzer.Severity.FAIL) "🔴" else "🟡"
            logEvent("$icon 🧪 #${o.id} ${o.symbol}: ${worst.text}" +
                if (found.size > 1) " (+${found.size - 1})" else "")
        }
        maybeRollEffectSummary()
    }

    /** Итоговая сводка эффективности каждый час (окно от предыдущей). */
    fun maybeRollEffectSummary() {
        val now = System.currentTimeMillis()
        val lastAt = prefs.effectSummaryAtMs
        if (lastAt > 0 && now - lastAt < OrderEffectAnalyzer.SUMMARY_WINDOW_MS) return
        val ws = if (lastAt > 0) lastAt else now - OrderEffectAnalyzer.SUMMARY_WINDOW_MS
        val s = OrderEffectAnalyzer.summarize(_orders.value, _effectFindings.value, ws, now)
        _effectSummary.value = s
        prefs.effectSummaryAtMs = now
        prefs.saveEffectSummary(s)
        _effectJournal.value = EffectJournal.appended(_effectJournal.value, s, now)
        prefs.saveEffectJournal(_effectJournal.value)
        if (s.closed > 0 || s.opened > 0 || s.failCount + s.warnCount > 0) {
            val pf = if (s.profitFactor == Double.POSITIVE_INFINITY) "∞"
            else fmt(s.profitFactor, 2)
            logEvent("🧪 ИТОГИ 1ч: открыто ${s.opened}, закрыто ${s.closed} " +
                "(${s.wins}✓/${s.losses}✗), нетто ${fmtSigned(s.netPnl)} USDT, " +
                "сбоев ${s.failCount}, предупреждений ${s.warnCount} — ${s.verdict}")
        }
    }

    fun activeCount(): Int = _orders.value.count { it.isActive }

    /** Символ → блок активного ордера (мьютекс §8.1, контекст ScannerLoop). */
    fun activeBlocks(): Map<String, SignalBlock> =
        _orders.value.filter { it.isActive && it.status == ScannerOrderStatus.WORKING }
            .associate { it.symbol to when (it.block) {   // R86: строгое соответствие
                "B1" -> SignalBlock.B1; "B2" -> SignalBlock.B2; "B3" -> SignalBlock.B3
                else -> SignalBlock.B4 } }   // R284

    // R93: setupCountsToday() УДАЛЁН — суточных лимитов сетапов больше нет,
    // счётчики UTC-суток не нужны ни одному гейту.

    // ---------------- Хелперы ----------------

    private suspend fun fetchEquity(): Double =
        if (prefs.apiKey.isNotBlank())
            runCatching {
                BybitApi(prefs.apiKey, prefs.apiSecret, prefs.environment)
                    .walletBalanceUsdt()
            }.getOrDefault(0.0)
        else 0.0

    /** R284: equity для маршрутизатора (диспетчер капитала, виртуальная кривая).
     *  R360: без API-ключей — SIM-капитал, иначе дневной DD-стоп диспетчера
     *  делится на ноль и контур глохнет. */
    suspend fun contourEquity(): Double {
        val real = fetchEquity()
        val sim = prefs.scannerSimEquityUsdt
        return when {
            prefs.apiKey.isNotBlank() && real > 0 -> real
            sim > 0 -> sim
            else -> real
        }
    }

    /** klines с кэшем TTL (правила 1H/15m в трекинге — не дёргаем биржу каждый тик). */
    private suspend fun klinesCached(api: BybitApi, symbol: String, interval: String,
                                     limit: Int): List<Candle> {
        val key = "$symbol|$interval|$limit"
        val now = System.currentTimeMillis()
        klinesCache[key]?.let { if (now - it.first < KLINES_TTL_MS) return it.second }
        val fresh = runCatching { api.klines(symbol, interval, limit) }.getOrNull()
            ?: return klinesCache[key]?.second ?: emptyList()
        klinesCache[key] = now to fresh
        return fresh
    }

    /**
     * R98 (Ж-1): дедлайн лимитного входа, мс. Маркет-вход — 0 (без дедлайна);
     * Б2 — 30 мин (§6.5); Б1 — R208 (RC+1): min(годность сигнала, max(3ч, ½
     * бара ТФ)) — аудит Б1 (P0-1): окно 30 мин при годности 3ч системно
     * снимало лимит ДО глубокого ретеста — исполнялись лишь проигрышные
     * сценарии (adverse selection), выигрышные резались «TP1 достигнут без
     * позиции»; Б3 — min(настройка scannerB3EntryExpiryMin [30 мин – 4 ч,
     * дефолт 2 ч], длительность тайм-стопа сигнала).
     */
    private fun entryExpiryMsFor(sig: EntrySignal): Long {
        if (sig.marketEntry) return 0L
        if (sig.block == com.cryptobot.app.scanner.SignalBlock.B1) {
            // R208 (RC+1): лимит живёт, пока жив СИГНАЛ (потолок 3ч; на старшем
            // ТФ — не меньше ½ бара, как учил R120). Страховка от битых данных —
            // прежние 30 мин, если годность вдруг уже в прошлом.
            val capMs = maxOf(B1_ENTRY_VALID_CAP_MS,
                sig.signalTfMin * 60_000L / 2)
            val remainMs = sig.validUntilMs - System.currentTimeMillis()
            return if (remainMs > 0) minOf(remainMs, capMs)
            else B1_ENTRY_EXPIRY_MS
        }
        // R294-Б: Б4 — лимит живёт до ЧЕСТНОЙ годности сигнала (TTL от
        // прокола, якорь выставлен блоком); потолок — прежние 30 мин.
        // До фикса Б4 падал в дефолтную ветку: очередь могла родить лимит
        // с полным 30-мин сроком, хотя сетап умирал через пару минут.
        if (sig.block == com.cryptobot.app.scanner.SignalBlock.B4) {
            val remainMs = sig.validUntilMs - System.currentTimeMillis()
            if (remainMs > 0)
                return minOf(remainMs, B1_ENTRY_EXPIRY_MS)
            return 60_000L   // годность на исходе — минутная страховка, дальше экспирация
        }
        if (sig.block != com.cryptobot.app.scanner.SignalBlock.B3)
            return B1_ENTRY_EXPIRY_MS
        val prefMs = prefs.scannerB3EntryExpiryMin.toLong() * 60_000L
        return if (sig.timeStopMs > 0) minOf(prefMs, sig.timeStopMs) else prefMs
    }

    /** R98 (Ж-1): «N мин» — фактический срок лимита входа для текстов. */
    private fun entryExpiryMinFor(sig: EntrySignal): Long = entryExpiryMsFor(sig) / 60_000L

    /** R98 (Ж-1/Ч-5): сколько минут лимит прожил до снятия (для текстов экспирации). */
    private fun expiryLivedMin(o: ScannerOrder): Long =
        if (o.entryDeadlineMs > o.createdAt)
            (o.entryDeadlineMs - o.createdAt) / 60_000L else 0L

    // ---------------- R98 (Ж-2): перевыставление лимита Б3 после экспирации ----------------

    /** Счётчик перевыставлений лимита: signalId → уже использовано попыток (кап 3). */
    private val replaceAttempts = mutableMapOf<String, Int>()

    /**
     * R98 (Ж-2): после CLOSED_EXPIRED лимита Блока 3 перевыставить вход, если
     * сигнал ещё валиден и контур включён (мастер + свитч авто Б3). Кап —
     * 3 попытки на сигнал; гейты без изменений (создание идёт через
     * createOrderFromSignal — те же риск-проверки и мьютекс §8.1).
     * ВЫЗЫВАТЬ ТОЛЬКО из свежей корутины под orderMutex: сайты экспирации
     * сами исполняются под мьютексом (Mutex нереентерабелен).
     */
    private suspend fun tryReplaceExpiredLimit(orderId: String) {
        val o = _orders.value.firstOrNull { it.id == orderId } ?: return
        if (!o.isB3 || o.status != ScannerOrderStatus.CLOSED_EXPIRED) return
        // R299: единый контур — перевыставлением владеет маршрутизатор
        // (очередь решений с TTL от прокола), legacy-контур мёртв
        if (prefs.unifiedContourEnabled) return
        // R287: допуск Б3 — режим маршрутизатора (единый стоп-кран вкладки Б3)
        if (!prefs.scannerAutoExecEnabled || prefs.routerB3Mode != "TRADE") return
        val sigId = o.signalId
        if (sigId.isBlank()) return
        val now = System.currentTimeMillis()
        val sig = watchSignals.firstOrNull { it.id == sigId } ?: return
        if (!sig.autoAllowed || sig.validUntilMs <= now) return
        if (activeBlocks().containsKey(sig.symbol)) return          // §8.1
        val attempt = (replaceAttempts[sigId] ?: 0) + 1
        if (attempt > 3) {
            logEvent("⛔ #${o.id} ${o.symbol}: лимит Б3 снят — перевыставления исчерпаны (3 на сигнал, Ж-2)")
            return
        }
        replaceAttempts[sigId] = attempt
        // антидубль с контуром автонаблюдения: повторная попытка по этому
        // сигналу отложена на WATCH_RETRY_MS
        watchAttempts[sigId] = WatchAttempt(now, "перевыставление лимита")
        val r = createOrderFromSignal(sig, ScannerOrderSource.AUTO)
        r.onSuccess { no ->
            logEvent("🔁 #${o.id} ${o.symbol}: лимит перевыставлен ($attempt-я попытка) → ордер #${no.id}")
        }.onFailure { e ->
            logEvent("⚠ #${o.id} ${o.symbol}: перевыставление лимита не прошло — ${e.message}")
        }
        if (replaceAttempts.size > 400) replaceAttempts.clear()
    }

    // ---------------- Создание ордера из сигнала (единственный путь) ----------------

    /**
     * Создать ордер по сигналу сканера (R86: три блока). Вся валидация ДО addOrder
     * (гварды §8.2, мьютекс §8.1, живой рынок, спецификация, план риска);
     * при валидационном отказе ордер в списке НЕ появляется.
     */
    suspend fun createOrderFromSignal(
        sig: EntrySignal,
        source: ScannerOrderSource,
        forceMode: ScannerOrderMode? = null,   // R284: маршрутизатор (shadow → PAPER)
        riskMult: Double = 1.0,                // R284: множитель риска (карантин ×0.5)
    ): Result<ScannerOrder> {
        val id = UUID.randomUUID().toString().substring(0, 8)
        val srcTag = if (source == ScannerOrderSource.AUTO) "AUTO" else "РУЧНОЙ"
        val blockRu = when (sig.block) {   // R86
            SignalBlock.B1 -> "Блок 1"; SignalBlock.B2 -> "Блок 2"; SignalBlock.B3 -> "Блок 3"
            SignalBlock.B4 -> "Блок 4" }
        try {
            // R300 «СТЕНА»: СТОП-КРАН ВЕРСИЙ — манифест обновлений пометил
            // эту сборку недопустимой (minVersionCode выше нашей): АВТО-входы
            // запрещены до обновления (роутер глохнет раньше, это — последний
            // рубеж). Ручные ордера — выбор оператора, не блокируются.
            if (source == ScannerOrderSource.AUTO &&
                com.cryptobot.app.updates.UpdateChecker.killSwitchActive)
                throw LocalRejectException(
                    "СТОП-КРАН R300: версия ниже минимально допустимой " +
                    "(≥${com.cryptobot.app.updates.UpdateChecker.killSwitchMinCode}) — " +
                    "авто-входы запрещены до обновления приложения")
            // R296 «РЕЖИМ БЛОКА»: место исполнения решает гейт блока
            // (мастер Live × ключи × хранилище × блок в prefs.liveBlocks);
            // forceMode маршрутизатора (shadow → PAPER) — выше гейта.
            val liveAllowed = BlockModeGate.liveAllowed(
                masterLive = prefs.liveTradingEnabled,
                hasKeys = prefs.apiKey.isNotBlank(),
                insecureStorage = prefs.insecureStorage,
                liveBlocks = prefs.liveBlocks,
                block = sig.block.name)
            val mode = forceMode ?:
                (if (liveAllowed) ScannerOrderMode.REAL else ScannerOrderMode.PAPER)
            val api = BybitApi(
                if (liveAllowed) prefs.apiKey else "",
                if (liveAllowed) prefs.apiSecret else "",
                prefs.environment)
            val isLong = sig.side == Side.BUY
            val side = if (isLong) ScannerOrderSide.LONG else ScannerOrderSide.SHORT
            val isB1 = sig.block == SignalBlock.B1
            val isB3 = sig.block == SignalBlock.B3   // R86
            val isB4 = sig.block == SignalBlock.B4   // R284
            // R360 «ВЕРДИКТ ЖИВЁТ ТОЛЬКО В БОЮ»: измеренный вердикт R280
            // (поток разворотов Б3 убыточен при любой геометрии) — это риск-гейт
            // ДЕПОЗИТА, а не запрет на сбор данных. В SIM Б3 работает и копит
            // свежий замер для перепроектирования сетапа; в REAL отклоняется.
            if (isB3 && source == ScannerOrderSource.AUTO &&
                mode == ScannerOrderMode.REAL)
                throw LocalRejectException(
                    B3_AUTO_VERDICT)
            val now = System.currentTimeMillis()

            // ---- Лок символа (§8.1, R93): Bybit one-way допускает ОДНУ позицию
            // на монету на аккаунте — физическое ограничение биржи, а не
            // конфликт стратегий: блоки независимы, аккаунт общий ----
            val activeSame = _orders.value.filter { it.symbol == sig.symbol && it.isActive }
            if (activeSame.isNotEmpty())
                throw LocalRejectException("по ${sig.symbol} уже есть активный ордер — биржа допускает одну позицию на монету (§8.1)")

            // ---- Живая цена ----
            var price = LivePriceFeed.subscribe(sig.symbol).value
            if (price <= 0) price = runCatching {
                api.tickers("linear").firstOrNull { it.symbol == sig.symbol }?.lastPrice ?: 0.0
            }.getOrDefault(0.0)
            if (price <= 0)
                throw LocalRejectException("нет живой цены ${sig.symbol} — повторите позже")

            // ---- Годность сигнала ----
            if (now > sig.validUntilMs)
                throw LocalRejectException("сигнал протух (годен до окна сетапа) — пропуск")

            // R362 «ЗАЗОР РОЖДЕНИЯ» (журнал 07.12): лимит, рыночный УЖЕ при
            // выставлении (цена прошла сквозь уровень до ордера) — план от
            // протухшего уровня. 36 SIM-филов с медианным гэпом 7.84%
            // (макс 32.87%) → мгновенные TECH-закрытия R300 на −42.14 USDT
            // за час фейкового убытка. Фил «рыночным» лимитом = тейкер-вход
            // не там, где рождался план (RR/стоп от лимита) — честнее отклонить
            // ДО создания ордера, и в SIM, и в REAL (на бирже post-only дал бы
            // reject, GTC — мгновенный фил по рынку = тот же мёртвый вход).
            if (!sig.marketEntry) {
                val bg = birthGapReject(isLong, price, sig.entryLimit)
                if (bg != null) throw LocalRejectException(bg)
            }

            // ---- Правила инструмента и комиссии ----
            val rules = runCatching {
                BybitApi("", "", BybitEnv.MAINNET).instrumentRules(sig.symbol)
            }.getOrNull()
            if (mode == ScannerOrderMode.REAL && rules == null)
                throw LocalRejectException("нет спецификации инструмента ${sig.symbol}")
            val rates = FeeLedger(prefs, api).takerMaker(sig.symbol, allowFallback = true)
                ?: (FeeLedger.FALLBACK_TAKER to FeeLedger.FALLBACK_MAKER)

            // ---- План риска от сигнала ТЗ ----
            // R360 «SIM-КАПИТАЛ»: PAPER-исполнение без API-ключей сайзится от
            // настройки, а не от живого баланса (он = 0 → контур мёртв). REAL —
            // строго от живого баланса, fail-closed без изменений.
            val realEquity = fetchEquity()
            val simEquity = prefs.scannerSimEquityUsdt
            val equity = when {
                mode == ScannerOrderMode.REAL -> realEquity
                simEquity > 0 -> simEquity
                else -> realEquity
            }
            // R93: три НЕЗАВИСИМЫЕ доли капитала — у каждого блока СВОЯ
            // настройка (Б2 больше не «остаток» после Б1/Б3)
            val sharePct = when (sig.block) {
                SignalBlock.B1 -> prefs.scannerB1CapitalSharePct
                SignalBlock.B3 -> prefs.scannerB3CapitalSharePct
                else -> prefs.scannerB2CapitalSharePct
            }
            // R284: при включённом едином контуре риск задаёт МАРШРУТИЗАТОР:
            // доли блоков R93 не применяются — капитал = весь equity, риск =
            // routerRiskPct × riskMult (карантин ×0.5); K-слоты и дневной
            // DD-стоп контролирует CapitalDispatcher ДО этого вызова.
            // R375 «Б1-АВТОНОМ»: у контура Б1 СВОЙ бюджет всегда (доля
            // scannerB1CapitalSharePct и риск scannerB1RiskPct) — бюджет
            // маршрутизатора к Б1 не применяется ни в каком режиме.
            val contourOn = prefs.unifiedContourEnabled && sig.block != SignalBlock.B1
            val blockCapital = if (contourOn) equity
                else if (equity > 0) equity * sharePct / 100.0 else 0.0
            val riskPct = if (contourOn) prefs.routerRiskPct * riskMult
                else when (sig.block) {   // R86
                    SignalBlock.B1 -> prefs.scannerB1RiskPct
                    SignalBlock.B3 -> prefs.scannerB3RiskPct
                    else -> prefs.scannerB2RiskPct
                }
            // ручной оверрайд фиксированной маржой (legacy-настройка)
            val fixedMargin = prefs.scannerAutoExecMarginUsdt
            val entryForPlan = if (sig.marketEntry) price else sig.entryLimit
            var rejectReason: String? = null
            // R118: стратегический кап дистанции стопа (R93) удалён по аудиту —
            // экономика сделки от ширины стопа не зависит (риск фиксирован
            // сайзингом; RR до TP1 у Б3 конструируется 1.5R нетто). Остаётся
            // только анти-абсурдный потолок 50% (ScannerRisk.SL_MAX_PCT_MANUAL).
            val plan = ScannerRisk.planFromSignal(
                isLong = isLong, entry = entryForPlan,
                sl = sig.stopLoss,
                tp1 = sig.tp1, tp2 = sig.tp2, tp3 = sig.tp3,
                atr1h = sig.atr1h,
                equityUsdt = equity, blockCapitalUsdt = blockCapital,
                riskPct = riskPct,
                maxLeverage = prefs.scannerMaxSignalLeverage,
                makerFee = rates.second, takerFee = rates.first,
                qtyStep = rules?.qtyStep ?: 0.0,
                minQty = rules?.minOrderQty ?: 0.0,
                minNotional = rules?.minNotionalValue ?: 0.0,
                // R208 (RC+1): у Б1 ликвидация обязана стоять за биржевой
                // СТРАХОВКОЙ (1.3× дистанции стопа) с буфером, не за модельным SL
                // R284: Б4 разделяет доктрину Б1 — ликвидация обязана стоять
                // за биржевой страховкой (стоп Б4 исполняется ботом)
                liqDistMult = if (isB1 || isB4) ScannerRisk.B1_LIQ_DIST_MULT else 1.0,
            ) { rejectReason = it }
            if (plan == null) throw LocalRejectException(rejectReason ?: "риск-план отклонён")

            // фиксированная маржа из настроек (если задана) переопределяет размер
            var qty = plan.qty
            var margin = plan.marginUsdt
            if (fixedMargin > 0) {
                margin = fixedMargin
                qty = fixedMargin * plan.leverage / entryForPlan
                if (rules != null && rules.qtyStep > 0)
                    qty = BybitApi.floorToStep(qty, rules.qtyStep)
            }
            val qtyText = if (rules != null && rules.qtyStep > 0)
                BybitApi.formatByStep(qty, rules.qtyStep) else fmtQty(qty)
            qty = qtyText.toDoubleOrNull() ?: qty
            if (qty <= 0) throw LocalRejectException("объём ордера = 0")
            if (rules != null) {
                val minNeed = maxOf(rules.minNotionalValue, rules.minOrderQty * entryForPlan)
                if (qty * entryForPlan < minNeed)
                    throw LocalRejectException(
                        "объём ${fmt(qty * entryForPlan)} USDT ниже минимума биржи ≈ ${fmt(minNeed)} USDT")
            }

            // ---- Гварды §8.2 (R93: без суточных ограничений; локи/кулдауны) ----
            val guardReject = ScannerRisk.guardCheck(
                symbol = sig.symbol, isLong = isLong, margin = margin, now = now,
                active = _orders.value.filter { it.isActive },
                closed = _orders.value.filter { !it.isActive },
                equityUsdt = equity,
                // R286: под контуром пер-блочные кулдауны/лимиты позиций не
                // действуют (карантин ячеек + слоты K); значения ниже —
                // для легаси-режима с выключенным контуром
                contourOn = contourOn,
                cooldownMin = prefs.slCooldownMinForBlock(sig.block.name),
                doubleLossCooldownMin = prefs.doubleLossCooldownMinForBlock(sig.block.name),
                exposureCapPct = prefs.scannerExposureCapPct,
                block = sig.block.name,                     // "B1"|"B2"|"B3" (лимиты СВОЕГО блока §8.2)
                setupId = sig.setup.name,
                maxPosB1 = prefs.scannerB1MaxPositions,     // R76: регулируемые лимиты позиций
                maxPosB2 = prefs.scannerB2MaxPositions,
                maxPosB3 = prefs.scannerB3MaxPositions,     // R86
            )
            if (guardReject != null) throw LocalRejectException(guardReject)

            // AUTO: класс/гейты обязаны быть пройдены. R273 «ЕДИНОНАЧАЛИЕ»:
            // для Б1 это уже не «двойная защита», а недостижимый инвариант —
            // сигналы Б1 поступают из единого контура отбора scanB1 уже
            // отобранными (autoAllowed всегда true); проверка остаётся
            // рабочим контуром дисциплины Б2/Б3 (их доктрина R81).
            if (source == ScannerOrderSource.AUTO && !sig.autoAllowed)
                throw LocalRejectException("автовход запрещён: " +
                    (sig.blockReasons.firstOrNull() ?: "гейты ТЗ не пройдены"))

            // R212: тайм-стоп Б2/Б3 жив (R136, до TP1); горизонт досягаемости
            // TP фиксированный (Б1 — идея на часы, Б2 — скальп на десятки минут)
            val feas = ScannerRisk.tpFeasibility(isLong, entryForPlan,
                sig.tp1, sig.tp2, sig.tp3, sig.atr1h,
                horizonMin = if (isB1) 480
                else if (isB3) (sig.expectedHoldMs / 60_000L).toInt().coerceIn(30, 480)  // R86
                else if (isB4) (sig.timeStopMs / 60_000L).toInt().coerceIn(30, 120)  // R284: тайм-бокс профиля
                else 60)

            val dirTxt = if (isLong) "LONG" else "SHORT"
            addOrder(ScannerOrder(
                id = id, symbol = sig.symbol, side = side, source = source, mode = mode,
                leverage = plan.leverage, leverageRequested = prefs.scannerMaxSignalLeverage,
                marginUsdt = margin, qty = qty, qtyText = qtyText,
                entryPrice = entryForPlan, stopLoss = plan.slPrice,
                takeProfit = sig.tp1,
                makerFeeRate = rates.second, takerFeeRate = rates.first,
                liqPrice = plan.liqPrice, slPct = plan.slPct,
                tpPct = if (sig.tp3 > 0) abs(sig.tp3 - entryForPlan) / entryForPlan * 100.0
                else abs(sig.tp1 - entryForPlan) / entryForPlan * 100.0,
                block = sig.block.name, setupId = sig.setup.name,   // R86: "B1"|"B2"|"B3"
                entryClass = sig.entryClass.name,
                levelPrice = sig.levelPrice, sweepExtremum = sig.sweepExtremum,
                fundingAtEntry = sig.funding, riskUsdt = plan.riskUsdt,
                tp1Price = sig.tp1.takeIf { it > 0 },
                tp2Price = sig.tp2.takeIf { it > 0 },
                tp3Price = sig.tp3,
                tp1Frac = sig.tp1Frac, tp2Frac = sig.tp2Frac, tp3Frac = sig.tp3Frac,
                // А6: безубыток = вход + круг комиссий. R377 «Б1-ГЕОМЕТРИЯ»:
                // lock-in R376 упразднён — после TP1 (1R, фикс 50%) стоп
                // остатка на безубыток+комиссии, раннер закрывается пулом.
                postTp1Stop = plan.postTp1Stop,
                signalTfMin = sig.signalTfMin,              // R76: ТФ слежения сигнала
                trailMode = sig.trailMode.name,
                b4Profile = sig.b4Profile,                  // R294-Б: атрибуция профиля Б4
                atr15mAbs = sig.atrTf, atr1hAbs = sig.atr1h,
                atrTfAbs = sig.atrTf,                       // R86: пивот-трал Б3
                timeStopDurMs = sig.timeStopMs,             // R86: длительность тайм-стопа Б3 (армирование при филе)
                entryScore = sig.score, tpFeasNote = feas.note,
                riskNote = plan.reasons.joinToString("; ").ifBlank { null },
                entryLimitPrice = if (sig.marketEntry) 0.0 else sig.entryLimit,
                // R98 (Ж-1): дедлайн лимита — Б1/Б2 30 мин (§6.5); Б3 —
                // min(настройка 30 мин–4 ч, тайм-стоп)
                entryDeadlineMs = if (sig.marketEntry) 0L else now + entryExpiryMsFor(sig),
                signalId = sig.id,                          // R98 (Ж-2): связь с сигналом
                status = ScannerOrderStatus.SENT, createdAt = now,
            ).withEvent("${stamp()} 📤 ордер создан ($srcTag, $mode, $blockRu · ${sig.setup.ruName})")
                .withEvent("${stamp()} 📐 план ТЗ: вход ${fmtPrice(entryForPlan)}" +
                    (if (sig.marketEntry) " (маркет)"
                     else " (лимит, снятие через ${entryExpiryMinFor(sig)} мин)") +
                    ", SL ${fmtPrice(plan.slPrice)} (${fmt(plan.slPct, 2)}%), " +
                    if (isB1) "TP1 ${fmtPrice(sig.tp1)} (${(sig.tp1Frac * 100).toInt()}%, 1R) / " +
                        "TP2 ${fmtPrice(sig.tp2)} (${(sig.tp2Frac * 100).toInt()}%, пул) — устав R377, TP3 упразднён"
                    else if (isB3) "TP ${fmtPrice(sig.tp1)}/${fmtPrice(sig.tp2)} (50/30%, раннер 20% — трал по пивотам ТФ; тайм-стоп ${sig.timeStopMs / 60_000L} мин)"
                    else if (isB4) ("TP " + listOfNotNull(
                        sig.tp1.takeIf { it > 0 }?.let { fmtPrice(it) + " (${(sig.tp1Frac * 100).toInt()}%)" },
                        sig.tp2.takeIf { it > 0 }?.let { fmtPrice(it) + " (${(sig.tp2Frac * 100).toInt()}%)" })
                        .joinToString("/") + ", тайм-бокс ${sig.timeStopMs / 60_000L} мин (R284)")
                    else if (sig.tp1 <= 0) "фикс-TP нет — трал ИГНИЦИИ +0.25%/0.08% от пика, тайм-стоп 60 мин (R281)"
                    else "TP ${fmtPrice(sig.tp1)} (скальп, ${fmt(sig.rrTp1, 2)}R)")
                .withEvent("${stamp()} 🎯 класс «${sig.entryClass.ruName}», скор ${sig.score}/100" +
                    " · реалистичность: ${feas.note} (${feas.score}/100)"))

            // ---- Размещение ----
            if (mode == ScannerOrderMode.REAL) {
                runCatching { api.setLeverage(sig.symbol, plan.leverage) }.onFailure { e ->
                    val ae = e as? BybitApi.ApiException
                    if (ae != null && ae.retCode == 110043) return@onFailure
                    if (ae != null && ErrorClassifier.isFatal(ae)) throw e
                }
                if (sig.marketEntry) {
                    placeRealMarket(id, sig, api, rules?.tickSize ?: 0.0, qtyText, srcTag)
                } else {
                    placeRealLimitEntry(id, sig, api, rules?.tickSize ?: 0.0, qtyText, srcTag)
                }
                ensureRealPoll()
            } else {
                if (sig.marketEntry) {
                    updateOrder(id) {
                        it.copy(status = ScannerOrderStatus.WORKING,
                            // R121 (Д-3): штамп фила — окно §7.5 от входа, не от выставления
                            workingSinceMs = if (it.workingSinceMs > 0) it.workingSinceMs else now,
                            // R86: тайм-стоп Б3 от момента входа
                            timeStopMs = if (it.timeStopDurMs > 0) now + it.timeStopDurMs else 0L)
                            .withEvent("${stamp()} ✅ исполнен @ ${fmtPrice(price)} (paper, maker ${fmt(rates.second * 100, 3)}%)")
                    }
                } else {
                    updateOrder(id) {
                        it.copy(status = ScannerOrderStatus.PENDING_ENTRY)
                            .withEvent("${stamp()} ⏳ лимит входа @ ${fmtPrice(sig.entryLimit)} — ждём ретеста (paper, до ${entryExpiryMinFor(sig)} мин)")
                    }
                    noteLimitPlaced(id)   // R265 ЗАМЕР: учёт выставления лимита
                }
                attachPaperTicker(sig.symbol)
            }
            if (source == ScannerOrderSource.MANUAL) {
                prefs.appendManualTradeLog(
                    "РУЧНОЙ ЗАПУСК СИГНАЛА: $dirTxt ${sig.symbol} [$blockRu · ${sig.setup.ruName}] " +
                        "$qtyText @ ${fmtPrice(entryForPlan)}, плечо ${plan.leverage}x, " +
                        "стоп ${fmtPrice(plan.slPrice)}, цели ${fmtPrice(sig.tp1)}" +
                        (if (sig.tp2 > 0) "/${fmtPrice(sig.tp2)}/${fmtPrice(sig.tp3)}" else "") +
                        " → трекер #$id ($mode)")
            }
            logEvent("${if (mode == ScannerOrderMode.REAL) "🔴" else "🔵"} $srcTag #$id: " +
                "$dirTxt ${sig.symbol} [$blockRu·${sig.setup.name}] @ ${fmtPrice(entryForPlan)}, " +
                "плечо ${plan.leverage}x — ${if (sig.marketEntry) "в работе" else "лимит ждёт ретеста"}")
            return Result.success(_orders.value.first { it.id == id })
        } catch (e: LocalRejectException) {
            logEvent("⛔ $srcTag-пропуск ${sig.symbol}: ${e.reason}")
            return Result.failure(e)
        } catch (e: Exception) {
            pendingExtremes.remove(id)   // R265 ЗАМЕР: окно не понадобится
            updateOrder(id) {
                it.copy(status = ScannerOrderStatus.ERROR,
                    note = e.message ?: "ошибка",
                    closedAt = System.currentTimeMillis())
                    .withEvent("${stamp()} ⛔ ошибка: ${e.message}")
            }
            logEvent("⛔ ордер ${sig.symbol}: ${e.message}")
            return Result.failure(e)
        }
    }

    // ---------------- Размещение REAL ----------------

    /** Маркет-вход (Блок 2 S1). R117 (у Б2/Б3 жива, у Б1 отменена R208):
     *  биржевая SL-страховка не ставится — стоп модели исполняет приложение;
     *  на биржу выносятся только TP и пост-TP1 стопы (безубыток/трал). */
    private suspend fun placeRealMarket(id: String, sig: EntrySignal, api: BybitApi,
                                        tickSize: Double, qtyText: String, srcTag: String) {
        val o = _orders.value.firstOrNull { it.id == id } ?: return
        val orderId = api.placeMarketOrder(
            sig.symbol, sig.side, qtyText,
            stopLoss = null, takeProfit = null,
            tickSize = tickSize)
        val pos = runCatching {
            api.positions().firstOrNull { it.symbol == sig.symbol }
        }.getOrNull()
        val entry = if (pos != null && pos.entryPrice > 0) pos.entryPrice else o.entryPrice
        updateOrder(id) {
            it.copy(status = ScannerOrderStatus.WORKING, entryPrice = entry, orderId = orderId,
                // R121 (Д-3): штамп фила — окно §7.5 от входа
                workingSinceMs = if (it.workingSinceMs > 0) it.workingSinceMs
                    else System.currentTimeMillis(),
                // R86: тайм-стоп Б3 от момента входа
                timeStopMs = if (it.timeStopDurMs > 0)
                    System.currentTimeMillis() + it.timeStopDurMs else 0L)
                .withEvent("${stamp()} ✅ исполнен @ ${fmtPrice(entry)} (REAL, id=$orderId; " +
                    "стоп модели ведёт приложение)")
        }
        _orders.value.firstOrNull { it.id == id }?.let { placed ->
            placeRestingTps(placed, api)
        }
    }

    /**
     * Лимитный вход на ретесте (§6.5 Блок 1, §7.4 S2/S3): post-only лимит
     * (fallback — GTC у цены), снятие через 30 мин без фила. Активация —
     * поллингом позиции (checkRealOrder ветка PENDING_ENTRY).
     */
    private suspend fun placeRealLimitEntry(id: String, sig: EntrySignal, api: BybitApi,
                                            tickSize: Double, qtyText: String, srcTag: String) {
        val linkId = "sce-$id"
        var entryOrderId = ""
        var postOnlyRejected = false
        try {
            entryOrderId = api.placeLimitPostOnly(
                sig.symbol, sig.side, qtyText, sig.entryLimit,
                tickSize = tickSize, orderLinkId = linkId)
        } catch (e: Exception) {
            postOnlyRejected = true
        }
        if (entryOrderId.isBlank() && postOnlyRejected) {
            // у цены — post-only отклонён; GTC исполнится по лучшей цене
            entryOrderId = api.placeLimitGtc(
                sig.symbol, sig.side, qtyText, sig.entryLimit,
                tickSize = tickSize, orderLinkId = linkId)
        }
        updateOrder(id) {
            it.copy(status = ScannerOrderStatus.PENDING_ENTRY, entryOrderId = entryOrderId)
                .withEvent("${stamp()} ⏳ лимит входа @ ${fmtPrice(sig.entryLimit)} на бирже " +
                    "(id=$entryOrderId, снятие через ${entryExpiryMinFor(sig)} мин без фила" +
                    "${if (sig.block == com.cryptobot.app.scanner.SignalBlock.B3) ", R98 Ж-1" else ", §6.5"})")
        }
        logEvent("⏳ #$id ${sig.symbol}: лимит входа @ ${fmtPrice(sig.entryLimit)} выставлен ($srcTag)")
        noteLimitPlaced(id)   // R265 ЗАМЕР: учёт выставления лимита
    }

    /** Активация после фила входа (REAL): лимитные TP. R208: у Б1 до TP1 на
     *  бирже — стоп-страховка 1.3× за модельным SL (ставит/держит сверка
     *  verifyExchangeProtection); у Б2/Б3 R117 — только TP и пост-TP1 стопы. */
    private suspend fun activateRealWorking(o: ScannerOrder, api: BybitApi, pos: PositionInfo) {
        // R300 «СТЕНА»: ГЕЙТ ПРЕМИСЫ на боевом филе — биржа исполнила вход
        // вне премисы плана (протухший уровень / сломанная экономика) →
        // позиция закрывается маркетом НЕМЕДЛЕННО, лимитные TP не ставятся.
        // Урок 05.10: 4 ордера Б4 родились мёртвыми по протухшим уровням.
        val fillPx = if (pos.entryPrice > 0) pos.entryPrice else o.entryPrice
        val reject = premiseGateReject(o.isLong, fillPx, o.entryLimitPrice,
            o.stopLoss, o.tp1Price ?: o.takeProfit, o.makerFeeRate, o.takerFeeRate)
        if (reject != null) {
            updateOrder(o.id) {
                it.copy(status = ScannerOrderStatus.WORKING,
                    entryPrice = fillPx,
                    workingSinceMs = if (it.workingSinceMs > 0) it.workingSinceMs
                        else System.currentTimeMillis())
                    .withEvent("${stamp()} ⚠ R300: премиса мертва на боевом филе @ ${fmtPrice(fillPx)} — $reject")
            }
            val fresh = _orders.value.firstOrNull { it.id == o.id } ?: o
            closeRealMarket(fresh, api, fillPx, ScannerOrderStatus.CLOSED_MANUAL,
                "🛠 TECH закрытие (премиса мертва)",
                noteOverride = TECH_NOTE_PREFIX + " фил вне премисы: " + reject)
            logEvent("🛠 #${o.id} ${o.symbol}: TECH на боевом филе @ ${fmtPrice(fillPx)} — $reject (R300)")
            return
        }
        updateOrder(o.id) {
            it.copy(status = ScannerOrderStatus.WORKING,
                entryPrice = if (pos.entryPrice > 0) pos.entryPrice else it.entryPrice,
                // R121 (Д-3): штамп фила — окно §7.5 от входа (повторная
                // активация после рестарта дедлайн не перевзводит)
                workingSinceMs = if (it.workingSinceMs > 0) it.workingSinceMs
                    else System.currentTimeMillis(),
                // R86: тайм-стоп Б3 от фила входа
                // R89 (В-11): при повторной активации (рестарт/переподключение)
                // сохраняем персистный дедлайн — timeStopMs персистится в
                // Prefs; до фикса каждая активация перевзводила отсчёт с нуля,
                // растягивая тайм-стоп за пределы §2.5.
                timeStopMs = if (it.timeStopMs > 0) it.timeStopMs
                    else if (it.timeStopDurMs > 0)
                        System.currentTimeMillis() + it.timeStopDurMs else 0L)
                .withEvent("${stamp()} ✅ вход исполнен @ ${fmtPrice(if (pos.entryPrice > 0) pos.entryPrice else it.entryPrice)} — " +
                    "позиция открыта, ставлю лимитные TP (стоп модели ведёт приложение)")
        }
        _orders.value.firstOrNull { it.id == o.id }?.let { placeRestingTps(it, api) }
        logEvent("✅ #${o.id} ${o.symbol}: лимит входа исполнен — ордер в работе")
        noteLimitFilled(o)   // R265 ЗАМЕР: учёт фила лимита
    }

    // ---------------- Биржевые триггер-TP (связь TP с Bybit, R91) ----------------

    /**
     * R91: биржевые TP — УСЛОВНЫЕ ТРИГГЕР-МАРКЕТ reduce-only ордера (Bybit V5,
     * triggerPrice + triggerDirection + triggerBy=LastPrice). Исполнение
     * гарантировано самим ДОСТИЖЕНИЕМ цели: касание триггера → рыночное
     * закрытие плеча. Прежняя схема resting post-only/GTC лимитов давала
     * очередь стакана и post-only реджекты у цены — коренной источник
     * «TP достигнут, но не исполнен» (аудит R91). Лимитный путь оставлен
     * как fallback при отказе условного ордера.
     * Ступени: Блок 1 — TP1/TP2 (50/50%, устав R377, TP3 упразднён), Блок 3 — TP1/TP2/TP3
     * (50/30/20%, R91: TP3 3.5R — финал раннера у ВСЕХ блоков), Блок 2 —
     * TP (полный или 50% для S2). Best-effort: при сбое остаётся
     * маркет-логика приложения + ретрай 60 с.
     */
    private suspend fun placeRestingTps(o: ScannerOrder, api: BybitApi) {
        val closeSide = if (o.isLong) Side.SELL else Side.BUY
        // TP срабатывает движением цены К цели: лонг — ростом (1), шорт — падением (2)
        val trigDir = if (o.isLong) 1 else 2
        val rules = runCatching {
            BybitApi("", "", BybitEnv.MAINNET).instrumentRules(o.symbol)
        }.getOrNull()
        val tick = rules?.tickSize ?: 0.0
        data class TpLeg(val price: Double, val frac: Double, val linkPrefix: String)
        // R91: стейдж-гварды ВНУТРИ размещения — перевыставление (ретрай,
        // сверка, автокоррекция) обязано игнорировать уже исполненные ступени,
        // иначе повторное плечо reduce-only закрыло бы позицию сверх плана.
        val legs = mutableListOf<TpLeg>()
        val tp1 = o.tp1Price
        if (o.tpStage == 0 && tp1 != null && tp1 > 0 && o.tp1Frac > 0) legs += TpLeg(tp1, o.tp1Frac, "sct1-")
        val tp2 = o.tp2Price
        if (o.tpStage <= 1 && tp2 != null && tp2 > 0 && o.tp2Frac > 0) legs += TpLeg(tp2, o.tp2Frac, "sct2-")
        // R91: TP3 — у ВСЕХ блоков, у которых ступень задана доктриной (Б1/Б3).
        // R95: для TP3_TRAIL биржевую ногу TP3 НЕ выставляем — касание TP3
        // активирует скользящий стоп-ордер (setRunnerProtection после филла
        // TP2), иначе resting-триггер закрыл бы раннер раньше включения трала.
        if (o.tpStage <= 2 && o.tp3Price > 0 && o.tp3Frac > 0 &&
            o.trailMode != "TP3_TRAIL") legs += TpLeg(o.tp3Price, o.tp3Frac, "sct3-")
        if (legs.isEmpty()) return

        suspend fun placeLeg(leg: TpLeg): String {
            val legQty = BybitApi.floorToStep(o.qty * leg.frac, rules?.qtyStep ?: 0.0)
            if (legQty <= 0) return ""
            val legQtyText = if (rules != null && rules.qtyStep > 0)
                BybitApi.formatByStep(legQty, rules.qtyStep) else fmtQty(legQty)
            val link = (leg.linkPrefix + o.id).take(36)
            // R91: первичный путь — условный триггер-маркет (исполнение касанием)
            try {
                return api.placeConditionalMarket(o.symbol, closeSide, legQtyText,
                    triggerPrice = leg.price, triggerDirection = trigDir,
                    triggerBy = "LastPrice", tickSize = tick,
                    reduceOnly = true, orderLinkId = link)
            } catch (e: Exception) {
                // fallback — прежняя схема: post-only лимит, затем GTC (R47)
                return try {
                    api.placeLimitPostOnly(o.symbol, closeSide, legQtyText, leg.price,
                        tickSize = tick, reduceOnly = true, orderLinkId = link)
                } catch (e2: Exception) {
                    runCatching {
                        api.placeLimitGtc(o.symbol, closeSide, legQtyText, leg.price,
                            tickSize = tick, reduceOnly = true, orderLinkId = link + "g")
                    }.getOrDefault("")
                }
            }
        }

        val id1 = legs.firstOrNull { it.linkPrefix == "sct1-" }?.let { placeLeg(it) } ?: ""
        val id2 = legs.firstOrNull { it.linkPrefix == "sct2-" }?.let { placeLeg(it) } ?: ""
        val id3 = legs.firstOrNull { it.linkPrefix == "sct3-" }?.let { placeLeg(it) } ?: ""
        updateOrder(o.id) {
            var upd = it.copy(
                tp1OrderId = if (legs.any { l -> l.linkPrefix == "sct1-" }) id1 else it.tp1OrderId,
                tp2OrderId = if (legs.any { l -> l.linkPrefix == "sct2-" }) id2 else it.tp2OrderId,
                tp3OrderId = if (legs.any { l -> l.linkPrefix == "sct3-" }) id3 else it.tp3OrderId)
            val placedTxt = buildString {
                if (id1.isNotEmpty()) append("TP1 ${fmtPrice(o.tp1Price!!)}×${(o.tp1Frac * 100).toInt()}% ")
                if (id2.isNotEmpty()) append("TP2 ${fmtPrice(o.tp2Price!!)}×${(o.tp2Frac * 100).toInt()}% ")
                if (id3.isNotEmpty()) append("TP3 ${fmtPrice(o.tp3Price)}×${(o.tp3Frac * 100).toInt()}%")
            }.trim()
            if (placedTxt.isNotEmpty())
                upd = upd.withEvent("${stamp()} 📌 биржевые TP выставлены (триггер-маркет, reduce-only): $placedTxt")
            val failed = legs.count { l ->
                (l.linkPrefix == "sct1-" && id1.isEmpty()) ||
                    (l.linkPrefix == "sct2-" && id2.isEmpty()) ||
                    (l.linkPrefix == "sct3-" && id3.isEmpty()) }
            if (failed > 0)
                upd = upd.withEvent("${stamp()} ⚠ биржевые TP: не размещено $failed плеч(о) — ретрай каждые 60 с + фикс приложением")
            upd
        }
        if (id1.isNotEmpty() || id2.isNotEmpty() || id3.isNotEmpty())
            logEvent("📌 #${o.id} ${o.symbol}: биржевые триггер-TP выставлены " +
                "(${listOf(id1.isNotEmpty(), id2.isNotEmpty(), id3.isNotEmpty()).count { it }}/${legs.size} плеча)")
    }

    /** Ретрай неразмещённых биржевых TP (каждые TP_RETRY_MS из поллинга). */
    private var lastTpRetryAt = 0L
    private suspend fun maybeRetryRestingTps(o: ScannerOrder, api: BybitApi) {
        val now = System.currentTimeMillis()
        if (now - lastTpRetryAt < TP_RETRY_MS) return
        val need1 = o.tp1Price != null && o.tp1Frac > 0 && o.tp1OrderId.isEmpty() && o.tpStage == 0
        val need2 = o.tp2Price != null && o.tp2Frac > 0 && o.tp2OrderId.isEmpty() && o.tpStage <= 1
        // R91: TP3 — у всех блоков со ступенью по доктрине.
        // R95: TP3_TRAIL — ноги sct3- нет по доктрине (скользящий стоп-ордер),
        // ретрай её не требует и не создаёт.
        val need3 = o.tp3Price > 0 && o.tp3Frac > 0 && o.tp3OrderId.isEmpty() &&
            o.tpStage <= 2 && o.trailMode != "TP3_TRAIL"
        if (!need1 && !need2 && !need3) return
        lastTpRetryAt = now
        placeRestingTps(o, api)
    }

    /** Отмена биржевых лимитных TP (закрытие позиции, перевыставление). */
    private suspend fun cancelRestingTps(o: ScannerOrder, api: BybitApi, reason: String) {
        for (oid in listOf(o.tp1OrderId, o.tp2OrderId, o.tp3OrderId)) {
            if (oid.isNotEmpty())
                runCatching { api.cancelOrder(o.symbol, oid) }
        }
        if (o.entryOrderId.isNotEmpty() && o.status == ScannerOrderStatus.PENDING_ENTRY)
            runCatching { api.cancelOrder(o.symbol, o.entryOrderId) }
        updateOrder(o.id) {
            it.copy(tp1OrderId = "", tp2OrderId = "", tp3OrderId = "", entryOrderId = "")
                .withEvent("${stamp()} 📌 биржевые TP/вход сняты ($reason)")
        }
    }

    // ---------------- Сверка связи TP/SL с биржей (R71) ----------------

    /**
     * Сверка биржевой защиты с моделью (запрос пользователя: «проверить
     * реальную связь TP и SL ордеров с Bybit после открытия, в процессе и
     * после авто-корректировки»). Каждые EXCH_CHECK_MS по активному REAL-ордеру:
     *  1) stopLoss позиции обязан совпадать с ожидаемым уровнем (R208: у Б1
     *     до TP1 — биржевая страховка на 1.3× дистанции стопа за модельным SL;
     *     у Б2/Б3 до TP1 стопа нет (R117); после TP1 — безубыток (цена входа,
     *     R76); далее — трал 1H);
     *  2) лимитные TP незакрытых ступеней обязаны присутствовать на бирже
     *     (orderLinkId sct1-/sct2-/sct3-).
     * Пропавшее перевыставляется немедленно, событие «🔁» — в журнал ордера.
     */
    private suspend fun verifyExchangeProtection(o: ScannerOrder, api: BybitApi,
                                                 pos: PositionInfo) {
        val now = System.currentTimeMillis()
        if (now - o.lastExchCheckMs < EXCH_CHECK_MS) return
        updateOrder(o.id) { it.copy(lastExchCheckMs = now) }
        val cur = _orders.value.firstOrNull { it.id == o.id } ?: return
        if (cur.status != ScannerOrderStatus.WORKING) return
        val rules = runCatching {
            BybitApi("", "", BybitEnv.MAINNET).instrumentRules(cur.symbol)
        }.getOrNull()
        val tick = rules?.tickSize ?: 0.0
        val eps = max(tick, cur.entryPrice * 1e-6)

        // 1) биржевой SL позиции. R208 (RC+1, ОТМЕНА R117 для Б1): до TP1 у
        // Блока 1 снова есть биржевая СТРАХОВКА — стоп за модельным SL на
        // 1.3× дистанции стопа (модельный выход по закрытию бара остаётся
        // ПЕРВИЧНЫМ и срабатывает раньше; страховка — только от офлайна и
        // катастрофического фитиля, худший случай ≈1.3R вместо ликвидации).
        // У Б2/Б3 прежняя доктрина R117 — страховки нет.
        // R284: у Б4 страховка как у Б1 — его стоп исполняется ботом.
        val b1InsSl = if ((cur.isB1 || cur.isB4) && !cur.beMoved && !cur.trailArmed &&
            cur.stopLoss > 0 && cur.entryPrice > 0) {
            val d = kotlin.math.abs(cur.entryPrice - cur.stopLoss) *
                (ScannerRisk.B1_INS_STOP_DIST_MULT - 1.0)
            if (cur.isLong) cur.stopLoss - d else cur.stopLoss + d
        } else 0.0
        val expectedSl = when {
            cur.trailArmed && cur.stopLoss > 0 -> cur.stopLoss       // трал 1H (B1 после TP2) / Б/У+трал (S2)
            cur.beMoved && cur.postTp1Stop > 0 -> cur.postTp1Stop    // после TP1 — безубыток (R76)
            b1InsSl > 0 -> b1InsSl                                   // R208: страховка Б1 до TP1
            else -> 0.0
        }
        if (expectedSl <= 0.0 && pos.stopLoss > 0 && cur.stopLoss > 0) {
            val legacyInsurance = if (cur.isLong)
                pos.stopLoss < cur.stopLoss - eps else pos.stopLoss > cur.stopLoss + eps
            if (legacyInsurance) {
                runCatching {
                    api.setTradingStopPartial(cur.symbol,
                        if (cur.isLong) Side.BUY else Side.SELL, stopLoss = 0.0)
                    updateOrder(cur.id) {
                        it.withEvent("${stamp()} 🧹 снят legacy-стоп страховки @ ${fmtPrice(pos.stopLoss)} (R117: страховка удалена)")
                    }
                    logEvent("🧹 #${cur.id} ${cur.symbol}: legacy-стоп страховки @ ${fmtPrice(pos.stopLoss)} снят (R117)")
                }.onFailure {
                    logEvent("⚠ #${cur.id} ${cur.symbol}: не удалось снять legacy-стоп — ${it.message}")
                }
            }
        }
        // R89 (В-12): восстанавливаем биржевой SL ТОЛЬКО если он отсутствует
        // или ожидаемый уровень ЖЁСТЧЕ биржевого — тот же tighter-only guard,
        // что в moveExchangeStop. До фикса сверка могла ОСЛАБИТЬ вручную
        // подтянутый на бирже стоп обратно до модельного уровня.
        val exchNotLooser = pos.stopLoss > 0 &&
            (if (cur.isLong) pos.stopLoss >= expectedSl - eps
            else pos.stopLoss <= expectedSl + eps)
        if (expectedSl > 0 && abs(pos.stopLoss - expectedSl) > eps && !exchNotLooser) {
            runCatching {
                api.setTradingStopPartial(cur.symbol,
                    if (cur.isLong) Side.BUY else Side.SELL,
                    stopLoss = expectedSl, tickSize = tick, slTriggerByMark = cur.isB1 || cur.isB4)
                updateOrder(cur.id) {
                    it.withEvent("${stamp()} 🔁 биржевой SL восстановлен @ ${fmtPrice(expectedSl)} " +
                        "(на бирже был ${if (pos.stopLoss > 0) fmtPrice(pos.stopLoss) else "ОТСУТСТВОВАЛ"})")
                }
                logEvent("🔁 #${cur.id} ${cur.symbol}: биржевой SL восстановлен @ ${fmtPrice(expectedSl)}")
            }.onFailure {
                logEvent("⚠ #${cur.id} ${cur.symbol}: не удалось восстановить биржевой SL — ${it.message}")
            }
        }

        // 2) биржевые TP незакрытых ступеней
        // R91: TP — условные триггер-маркет ордера; Bybit возвращает их ТОЛЬКО
        // с orderFilter=StopOrder (дефолт "Order" их не видит) — сверяем оба
        // фильтра, иначе сверка считала бы триггер-TP «пропавшими».
        val openLinks = (runCatching { api.openOrdersDetailed(cur.symbol) }
            .getOrDefault(emptyList()) +
            runCatching { api.openOrdersDetailed(cur.symbol, orderFilter = "StopOrder") }
                .getOrDefault(emptyList())).map { it.second }.toSet()
        val missing = mutableListOf<String>()
        if (cur.tpStage == 0 && cur.tp1Price != null && cur.tp1Frac > 0 &&
            openLinks.none { it.startsWith("sct1-" + cur.id) }) missing += "TP1"
        if (cur.tpStage <= 1 && cur.tp2Price != null && cur.tp2Frac > 0 &&
            openLinks.none { it.startsWith("sct2-" + cur.id) }) missing += "TP2"
        // R91: TP3 — у всех блоков со ступенью по доктрине (ранее только Б1).
        // R95: TP3_TRAIL — ноги sct3- нет по доктрине: раннер закрывает
        // скользящий стоп-ордер биржи (setRunnerProtection), «пропажа» не считается.
        if (cur.tpStage <= 2 && cur.tp3Price > 0 && cur.tp3Frac > 0 &&
            cur.trailMode != "TP3_TRAIL" &&
            openLinks.none { it.startsWith("sct3-" + cur.id) }) missing += "TP3"
        if (missing.isNotEmpty()) {
            logEvent("🔁 #${cur.id} ${cur.symbol}: на бирже отсутствуют TP (${missing.joinToString()}) — перевыставление")
            updateOrder(cur.id) {
                it.withEvent("${stamp()} 🔁 биржевые TP ${missing.joinToString()} отсутствовали на бирже — перевыставлены")
                    .copy(tp1OrderId = if ("TP1" in missing) "" else it.tp1OrderId,
                        tp2OrderId = if ("TP2" in missing) "" else it.tp2OrderId,
                        tp3OrderId = if ("TP3" in missing) "" else it.tp3OrderId)
            }
            _orders.value.firstOrNull { it.id == cur.id }?.let { placeRestingTps(it, api) }
        }
    }

    // ---------------- Трекинг PAPER (тики WS) ----------------

    private fun attachPaperTicker(symbol: String) {
        ensureClockWatchdog()
        if (tickListeners.containsKey(symbol)) return
        LivePriceFeed.subscribe(symbol)
        val listener = LivePriceFeed.TickListener { sym, p, _, _ ->
            if (p <= 0) return@TickListener
            scope.launch { orderMutex.withLock { onPaperTick(sym, p) } }
        }
        LivePriceFeed.addTickListener(symbol, listener)
        tickListeners[symbol] = listener
    }

    private fun detachPaperTickerIfIdle(symbol: String) {
        val stillActive = _orders.value.any {
            it.symbol == symbol && it.mode == ScannerOrderMode.PAPER && it.isActive
        }
        if (!stillActive) {
            tickListeners.remove(symbol)?.let { LivePriceFeed.removeTickListener(symbol, it) }
        }
    }

    // ---------------- R265 «ЗАМЕР»: измерительные крюки (только учёт) ----------------
    // Экстремумы цены за окно жизни ЛИМИТА ВХОДА (PENDING_ENTRY) — в памяти:
    // [0] минимум, [1] максимум. Paper — каждый WS-тик; REAL — семпл поллинга
    // (~REAL_POLL_MS). Персист не нужен: окно ≤ срока лимита, после рестарта
    // замер окна честно помечается неизвестным.
    private val pendingExtremes =
        java.util.concurrent.ConcurrentHashMap<String, DoubleArray>()

    private fun notePendingTick(id: String, price: Double) {
        if (price <= 0) return
        val ex = pendingExtremes.getOrPut(id) {
            doubleArrayOf(Double.POSITIVE_INFINITY, 0.0)
        }
        if (price < ex[0]) ex[0] = price
        if (price > ex[1]) ex[1] = price
    }

    private fun flushB1FillStats() {
        if (B1FillStats.consumeDirty()) prefs.b1FillStatsJson = B1FillStats.toJson()
        B1FillStats.digestIfDue(System.currentTimeMillis())?.let { logEvent(it) }
    }

    private fun noteLimitPlaced(id: String) {
        val o = _orders.value.firstOrNull { it.id == id } ?: return
        if (o.entryLimitPrice <= 0 || o.entryDeadlineMs <= 0) return
        pendingExtremes[id] = doubleArrayOf(Double.POSITIVE_INFINITY, 0.0)
        B1FillStats.notePlaced(o.isLong, o.block)
        flushB1FillStats()
    }

    private fun noteLimitFilled(o: ScannerOrder) {
        if (o.entryLimitPrice <= 0 || o.entryDeadlineMs <= 0) return
        pendingExtremes.remove(o.id)
        B1FillStats.noteFilled(o.isLong, o.block)
        flushB1FillStats()
    }

    private fun noteLimitCanceled(o: ScannerOrder, external: Boolean) {
        if (o.entryLimitPrice <= 0) return
        pendingExtremes.remove(o.id)
        B1FillStats.noteCanceled(o.isLong, o.block, external)
        flushB1FillStats()
    }

    /** R272 (столп 3): учёт снятия лимита по тику (второй прокол пробил экстремум). */
    private fun noteLimitModelCancel(o: ScannerOrder) {
        if (o.entryLimitPrice <= 0) return
        pendingExtremes.remove(o.id)
        B1FillStats.noteModelCancel(o.isLong, o.block)
        flushB1FillStats()
    }

    /**
     * ⏳→✖: учёт + калибровочный замер f* для Б1 (аудит Б1 «38/50%» — только
     * замер, глубина входа НЕ меняется). f* — глубочайшая точка окна в доле
     * ноги выноса (0 = экстремум, 1 = уровень L): f* ≤ 0.38 → вход на 38%
     * ноги был бы исполнен.
     */
    private fun noteLimitExpired(o: ScannerOrder) {
        if (o.entryLimitPrice <= 0) return
        val ex = pendingExtremes.remove(o.id)
        val fStar = entryDepthFStar(o, ex)
        B1FillStats.noteExpired(o.isLong, o.block, fStar)
        if (o.isB1) {
            val dirWord = if (o.isLong) "минимум" else "максимум"
            val line = when {
                o.levelPrice <= 0 || o.sweepExtremum <= 0 ->
                    "📏 ЗАМЕР-ВХОД #${o.id} ${o.symbol}: геометрия ноги не записана — f* не определён"
                ex == null || ex[0] == Double.POSITIVE_INFINITY || ex[1] <= 0.0 ->
                    "📏 ЗАМЕР-ВХОД #${o.id} ${o.symbol}: окно цены неизвестно (рестарт) — f* не определён"
                fStar != null -> {
                    val depth = (o.levelPrice - o.sweepExtremum) * (if (o.isLong) 1.0 else -1.0)
                    val altEntry = o.sweepExtremum +
                        (if (o.isLong) 1.0 else -1.0) * B1FillStats.ALT_DEPTH_FRAC * depth
                    val reached = if (o.isLong) ex[0] else ex[1]
                    val pct = (fStar * 100).toInt()
                    val verdict = if (fStar <= B1FillStats.ALT_DEPTH_FRAC)
                        "вход 38% БЫЛ БЫ исполнен — упущенный фил"
                    else if (fStar <= 0.50)
                        "даже 50% на границе касания — аномалия, в разбор"
                    else "вход 38% ТОЖЕ не исполнился бы (не дошла и до 50%)"
                    "📏 ЗАМЕР-ВХОД #${o.id} ${o.symbol} ${o.side}: цена дошла до " +
                        "$pct% ноги ($dirWord ${fmtPrice(reached)}; вход50 " +
                        "${fmtPrice(o.entryLimitPrice)}, вход38 ${fmtPrice(altEntry)}) → $verdict"
                }
                else -> null
            }
            if (line != null) logEvent(line)
        }
        flushB1FillStats()
    }

    /** Критическая доля ноги выноса f* для истёкшего лимита Б1 (null — замер
     *  не определён: нет геометрии или окна цены). Только учёт. */
    private fun entryDepthFStar(o: ScannerOrder, ex: DoubleArray?): Double? {
        if (!o.isB1 || o.levelPrice <= 0 || o.sweepExtremum <= 0) return null
        if (ex == null || ex[0] == Double.POSITIVE_INFINITY || ex[1] <= 0.0) return null
        val dir = if (o.isLong) 1.0 else -1.0
        val depth = (o.levelPrice - o.sweepExtremum) * dir
        if (depth <= 0) return null   // вырожденная нога (фолбэк entryZoneOf R134)
        val reached = if (o.isLong) ex[0] else ex[1]
        return if (o.isLong) (reached - o.sweepExtremum) / depth
        else (o.sweepExtremum - reached) / depth
    }

    /** Тик PAPER-ордера: фил лимита входа, лестница TP/SL новой доктрины. */
    private fun onPaperTick(symbol: String, price: Double) {
        val now = System.currentTimeMillis()
        _orders.value.filter {
            it.symbol == symbol && it.mode == ScannerOrderMode.PAPER && it.isActive
        }.forEach { o ->
            // ---- лимитный вход: фил при касании, снятие по дедлайну 30 мин ----
            if (o.status == ScannerOrderStatus.PENDING_ENTRY) {
                notePendingTick(o.id, price)   // R265 ЗАМЕР: окно цены лимита
                // R388: тиковый трекинг экстремума Б4 (R288 П4, SweepWatch)
                // демонтирован вместе со сканером — контур Б4 живёт в
                // capsule/B4Capsule; движок — бухгалтерия наследия.
                when {
                    o.entryDeadlineMs > 0 && now > o.entryDeadlineMs -> {
                        // R98 (Ж-1/Ч-5): в тексте — фактический срок лимита
                        val livedMin = expiryLivedMin(o)
                        val ruleRef = if (o.isB3) "R98 Ж-1" else "§6.5"
                        updateOrder(o.id) {
                            it.copy(status = ScannerOrderStatus.CLOSED_EXPIRED,
                                closedAt = now, closePrice = price, entryFilled = false,
                                note = "лимит не исполнен за $livedMin мин — снят ($ruleRef)")
                                .withEvent("${stamp()} ⏳→✖ лимит ${fmtPrice(o.entryLimitPrice)} не исполнен за $livedMin мин — снят")
                        }
                        logEvent("⏳→✖ #${o.id} ${o.symbol}: лимит входа не исполнен за $livedMin мин — снят ($ruleRef)")
                        noteLimitExpired(o)   // R265 ЗАМЕР: учёт + замер f* Б1
                        // R98 (Ж-2): перевыставление лимита Б3 — свежая корутина
                        // (мы уже под orderMutex), гейты без изменений
                        scope.launch(Dispatchers.IO) {
                            orderMutex.withLock { tryReplaceExpiredLimit(o.id) }
                        }
                    }
                    // R89 (В-6): фил только при ПРОХОДЕ цены сквозь лимит
                    // (paperEntryFillable), а не ровно по касанию lastPrice
                    o.entryLimitPrice > 0 &&
                        paperEntryFillable(o.isLong, price, o.entryLimitPrice) -> {
                        // R296: цена фила по биржевому паритету — рыночный
                        // лимит исполняется по рынку, отдыхающий — по лимиту
                        val fillPx = paperFillPrice(o.isLong, price, o.entryLimitPrice)
                        // R300 «СТЕНА»: ГЕЙТ ПРЕМИСЫ на филе — факт исполнения
                        // против плана. Премиса мертва → позиция не рождается
                        // (техзакрытие по цене фила, потеря = комиссии круга)
                        val reject = premiseGateReject(o.isLong, fillPx, o.entryLimitPrice,
                            o.stopLoss, o.tp1Price ?: o.takeProfit,
                            o.makerFeeRate, o.takerFeeRate)
                        if (reject != null) {
                            techClosePaperFill(o, fillPx, now, reject)
                            return@forEach
                        }
                        val mkt = if (fillPx != o.entryLimitPrice) " · рыночный лимит → по рынку" else ""
                        updateOrder(o.id) {
                            it.copy(status = ScannerOrderStatus.WORKING,
                                entryPrice = fillPx,
                                // R121 (Д-3): штамп фила — окно §7.5 от входа
                                workingSinceMs = if (it.workingSinceMs > 0) it.workingSinceMs else now,
                                // R86: тайм-стоп Б3 от фила входа
                                timeStopMs = if (it.timeStopDurMs > 0) now + it.timeStopDurMs else 0L)
                                .withEvent("${stamp()} ✅ лимит входа исполнен @ ${fmtPrice(fillPx)} (paper$mkt)")
                        }
                        logEvent("✅ #${o.id} ${o.symbol}: лимит входа исполнен @ ${fmtPrice(fillPx)} (paper$mkt)")
                        noteLimitFilled(o)   // R265 ЗАМЕР: учёт фила лимита
                    }
                }
                return@forEach
            }
            if (o.status != ScannerOrderStatus.WORKING) return@forEach
            val tp1 = o.tp1Price
            if (tp1 == null || tp1 <= 0) {
                // legacy-ордер без лестницы: одиночный SL/TP
                val liq = o.liqPrice
                val hitLiq = liq != null && liq > 0 &&
                    (if (o.isLong) price <= liq else price >= liq)
                val hitSl = if (o.isLong) price <= o.stopLoss else price >= o.stopLoss
                val hitTp = o.takeProfit > 0 &&
                    (if (o.isLong) price >= o.takeProfit else price <= o.takeProfit)
                when {
                    hitLiq -> closePaper(o, liq!!, ScannerOrderStatus.LIQUIDATED,
                        "🔻 ЛИКВИДАЦИЯ (буфер ${ScannerRisk.LIQ_BUFFER}/плечо ${o.leverage}x)",
                        grossOverride = -o.marginUsdt)
                    hitSl -> closePaper(o, o.stopLoss, ScannerOrderStatus.CLOSED_SL, "🔻 SL")
                    hitTp -> closePaper(o, o.takeProfit, ScannerOrderStatus.CLOSED_TP, "✅ TP")
                }
                return@forEach
            }
            paperLadderAt(o, price)
        }
        maybeRollEffectSummary()
        detachPaperTickerIfIdle(symbol)
    }

    /**
     * R80: единый проход лестницы PAPER по цене [price] — цикл событий
     * (TP1/TP2/TP3/трал/SL/ликвидация) + персист состояния и экстремумов.
     * Вызывается из WS-тиков (onPaperTick) и из 1m-бэкстопа clockSweep
     * (синтетические точки high/low закрытых баров — касания между тиками).
     */
    private fun paperLadderAt(o: ScannerOrder, price: Double) {
        shadowB2TrailTick(o, price)  // R212 (F5): теневая калибровка трала Б2
        // Лестница R71: цикл по событиям тика
        var state = ladderStateOf(o)
        var steps = 0
        while (steps++ < 5) {
            val cur = _orders.value.firstOrNull { it.id == o.id } ?: break
            if (cur.status != ScannerOrderStatus.WORKING) break
            val tick = ScannerRisk.ladderTick(price, state, ladderCtxOf(cur, modelFail1h = false, trailAnchor1h = null))
            when (tick.event) {
                ScannerRisk.LadderEvent.NONE -> { state = tick.newState; break }
                ScannerRisk.LadderEvent.TP1 -> {
                    partialPaper(cur, tick,
                        if (cur.isB1) "✅ TP1 ${(cur.tp1Frac * 100).toInt()}% (1R, устав R377)"
                        else if (cur.isB3) "✅ TP1 50% (min(1.5R, ½ ожид. хода), §2.5 Б3)"
                        else if (cur.isB4) "✅ TP1 ${(cur.tp1Frac * 100).toInt()}% (профиль Б4, замер R283)"
                        else "✅ TP скальпа",
                        note2 = if (cur.isB1) "🛡 стоп → БЕЗУБЫТОК+комиссии @ ${fmtPrice(tick.newState.curSlPrice)} (R76/R377)"
                        else if (cur.isB3) "🛡 стоп → БЕЗУБЫТОК (цена входа), раннер на пивот-трале ТФ (§2.5 Б3)"
                        else if (cur.isB4) "🛡 стоп → БЕЗУБЫТОК (вход + комиссии, R110)"
                        else if (cur.trailMode == "S2_RUNNER") "🛡 остаток 50% → безубыток + трал"
                        else null)
                    // R288 П7: после TP1 раннер Б4 живёт в боксе routerB4RunnerBoxMin.
                    // Решение 1 аудита (vc355, отмена R200): настройка 0 больше НЕ
                    // оставляет раннер без дедлайна — фолбэк B4_RUNNER_BOX_FALLBACK_MIN.
                    if (cur.isB4) {
                        val boxMin = if (prefs.routerB4RunnerBoxMin > 0)
                            prefs.routerB4RunnerBoxMin
                        else ScannerRisk.B4_RUNNER_BOX_FALLBACK_MIN
                        val boxMs = boxMin.toLong() * 60_000L
                        updateOrder(cur.id) { it.copy(timeStopMs = System.currentTimeMillis() + boxMs, timeStopDurMs = boxMs)
                            .withEvent("⏱ Б4: TP1 исполнен — раннер-бокс $boxMin мин " +
                                "(R288" + (if (prefs.routerB4RunnerBoxMin > 0) ")" else ", фолбэк — бокс был выкл., Решение 1 аудита)")) }
                    }
                }
                ScannerRisk.LadderEvent.TP2 ->
                    // R380: TP2 Б1 — ФИНАЛЬНАЯ ступень устава R377 (раннер 50%
                    // в противоположный пул, TP3 упразднён). До фикса PAPER-
                    // ордер с closedFraction=1.0 оставался WORKING навсегда:
                    // зависший слот и потерянная статистика закрытия.
                    if (tick.closeOrder) {
                        closePaper(cur, tick.fillPrice, ScannerOrderStatus.CLOSED_TP,
                            if (cur.isB1) "✅ TP2 ${(cur.tp2Frac * 100).toInt()}% — противоположный пул, позиция закрыта (устав R377)"
                            else "✅ TP2 ${(cur.tp2Frac * 100).toInt()}% — финальная фиксация")
                    } else {
                        partialPaper(cur, tick,
                            if (cur.isB3) "✅ TP2 30% (min(2.5R, ожид. ход), §2.5 Б3)"
                            else "✅ TP2 ${(cur.tp2Frac * 100).toInt()}%",
                            note2 = if (cur.trailMode == "TP3_TRAIL") {
                                // R95: трал по лоям 1H удалён — раннер ждёт TP3
                                if (cur.isB3) "🎯 раннер 20% ждёт TP3 ${fmtPrice(cur.tp3Price)} — скользящий стоп-ордер (R95)"
                                else "🎯 раннер ждёт TP3 ${fmtPrice(cur.tp3Price)} — скользящий стоп-ордер (R95)"
                            } else if (cur.isB3) "🎯 раннер 20% — трал по пивотам ТФ (мин. дистанция 0.4×ATR ТФ)"
                            else "🎯 раннер — цель TP3 ${fmtPrice(cur.tp3Price)} (противоположный пул)")
                    }
                ScannerRisk.LadderEvent.TP3 ->
                    if (tick.closeOrder) {
                        closePaper(cur, tick.fillPrice, ScannerOrderStatus.CLOSED_TP,
                            "✅ TP3 ${(cur.tp3Frac * 100).toInt()}% — противоположный пул ликвидности @ ${fmtPrice(tick.fillPrice)}")
                    } else {
                        // R95 (TP3_TRAIL): касание TP3 НЕ закрывает позицию —
                        // вооружается скользящий стоп-ордер: стоп следует за
                        // ценой и закрывает раннер по лучшей цене на откате.
                        updateOrder(cur.id) {
                            it.copy(tpStage = 3, trailArmed = true,
                                trailExtreme = tick.fillPrice)
                                .withEvent("${stamp()} 🎯 TP3 ${fmtPrice(tick.fillPrice)} достигнут — " +
                                    "скользящий стоп-ордер активирован: следование за ценой, " +
                                    "закрытие по лучшей цене (R95)")
                        }
                        logEvent("🎯 #${cur.id} ${cur.symbol}: TP3 ${fmtPrice(tick.fillPrice)} — " +
                            "скользящий стоп-ордер активирован (paper)")
                    }
                ScannerRisk.LadderEvent.TRAIL_CLOSE ->
                    closePaper(cur, tick.fillPrice, ScannerOrderStatus.CLOSED_TP,
                        if (cur.trailMode == "TP3_TRAIL")
                            "🎯 СКОЛЬЗЯЩИЙ СТОП-ОРДЕР: закрытие по лучшей цене " +
                                "(откат от экстремума ${fmtPrice(tick.newState.trailExtreme)}, R95)"
                        else "🎯 ТРЕЙЛИНГ-СТОП (${cur.trailMode}): от экстремума ${fmtPrice(tick.newState.trailExtreme)}")
                ScannerRisk.LadderEvent.SL ->
                    closePaper(cur, tick.fillPrice, ScannerOrderStatus.CLOSED_SL,
                        "🔻 SL (стоп модели)")
                ScannerRisk.LadderEvent.SL_MODEL_FAIL ->
                    closePaper(cur, tick.fillPrice, ScannerOrderStatus.CLOSED_SL,
                        "🔻 ПРОВАЛ МОДЕЛИ: закрытие 1H глубже экстремума − буфер — выход по рынку (§6.6)")
                ScannerRisk.LadderEvent.LIQUIDATED ->
                    closePaper(cur, cur.liqPrice!!, ScannerOrderStatus.LIQUIDATED,
                        "🔻 ЛИКВИДАЦИЯ (буфер ${ScannerRisk.LIQ_BUFFER}/плечо ${cur.leverage}x)",
                        grossOverride = -cur.marginUsdt * (1.0 - cur.closedFraction) +
                            cur.realizedPnl)
            }
            if (tick.closeOrder) break
            state = tick.newState
        }
        // персист состояния + экстремумов (краш-рестарт продолжит с них)
        val newMax = if (o.maxSeenPrice <= 0 || price > o.maxSeenPrice) price else o.maxSeenPrice
        val newMin = if (o.minSeenPrice <= 0 || price < o.minSeenPrice) price else o.minSeenPrice
        val newTpMax = if (o.tpMaxSeen <= 0 || price > o.tpMaxSeen) price else o.tpMaxSeen
        val newTpMin = if (o.tpMinSeen <= 0 || price < o.tpMinSeen) price else o.tpMinSeen
        val afterLadder = _orders.value.firstOrNull { it.id == o.id }
        if (afterLadder != null && afterLadder.isActive &&
            (state.trailExtreme != o.trailExtreme || state.trailArmed != o.trailArmed ||
                state.curSlPrice != o.stopLoss ||
                newMax != o.maxSeenPrice || newMin != o.minSeenPrice ||
                newTpMax != o.tpMaxSeen || newTpMin != o.tpMinSeen))
            updateOrder(o.id) { it.copy(trailExtreme = state.trailExtreme,
                trailArmed = state.trailArmed, stopLoss = state.curSlPrice,
                maxSeenPrice = newMax, minSeenPrice = newMin,
                tpMaxSeen = newTpMax, tpMinSeen = newTpMin) }
        // R89 (В-10): тайм-стоп Б3 проверяется и на WS-тиках (до фикса —
        // только из 30-с сторожа clockSweep: перенос в Б/У по +0.3R мог
        // опаздывать до 30 с). После лестницы: если тик дал TP1 — tpStage
        // уже != 0 и тайм-стоп корректно пропускается (В-3).
        paperB3TimeStop(o, price, System.currentTimeMillis())
        paperB2TimeStop(o, price, System.currentTimeMillis())  // R136 (П2)
        paperB4TimeBox(o, price, System.currentTimeMillis())   // R284
        paperLegAgeGuard(o, price, System.currentTimeMillis()) // Решение 1 аудита: макс. срок жизни ноги
    }

    /**
     * R89 (В-3/В-10): тайм-стоп Блока 3 (§2.5) для PAPER — общий для 30-с
     * сторожа (clockSweep) и WS-тиков (paperLadderAt, включая синтетические
     * точки 1m-бэкстопа). Возвращает true, если ордер закрыт по тайм-стопу
     * (вызывающий делает continue).
     *
     * В-3: блок работает ТОЛЬКО до TP1 (tpStage == 0) — после TP1 позиция
     * защищена безубытком, смысл тайм-стопа исчерпан (до фикса тайм-стоп мог
     * закрыть раннер в Б/У после отработанного TP1); pnlR считается от
     * ОСТАТКА позиции (1 − closedFraction), а не от исходного qty (до фикса
     * после частичного TP порог 0.3R фактически превращался в 0.15R).
     * В-10: перенос в Б/У и продление дедлайна — ОДНИМ атомарным updateOrder
     * (до фикса — двумя отдельными: тик между ними видел промежуточное
     * состояние; Б/У срабатывал только из сторожа).
     */
    private fun paperB3TimeStop(ord: ScannerOrder, price: Double, now: Long): Boolean {
        val o = _orders.value.firstOrNull { it.id == ord.id } ?: return false
        if (!o.isB3 || o.timeStopMs <= 0 || o.riskUsdt <= 0 || o.entryPrice <= 0) return false
        if (o.status != ScannerOrderStatus.WORKING || o.tpStage != 0) return false
        val dirR = if (o.isLong) 1.0 else -1.0
        val remainFrac = (1.0 - o.closedFraction).coerceIn(0.0, 1.0)
        val pnlR = (price - o.entryPrice) * dirR * o.qty * remainFrac / o.riskUsdt
        // R98 (В-1): порог плоскости и продление — настройки Блока 3
        val flatR = prefs.scannerB3TimeStopFlatR
        if (pnlR > flatR && (!o.beMoved || !o.timeStopExtended)) {
            val ext = if (!o.timeStopExtended)
                (prefs.scannerB3TimeStopExtMult * o.timeStopDurMs).toLong() else 0L
            updateOrder(o.id) {
                // R98 (В-5): единый безубыток А6 — вход + круг комиссий ×1.1
                // (postTp1Stop), а не голая цена входа
                val beStop = if (it.postTp1Stop > 0) it.postTp1Stop else it.entryPrice
                it.copy(stopLoss = if (!it.beMoved) beStop else it.stopLoss,
                    beMoved = true,
                    timeStopMs = it.timeStopMs + ext,
                    timeStopExtended = true)
                    .withEvent("${stamp()} ⏱ Б3: профит > +${fmt(flatR, 2)}R без TP1 — " +
                        (if (!it.beMoved) "стоп к безубытку (вход + комиссии ×1.1, А6)"
                         else "стоп уже в Б/У") +
                        (if (ext > 0) ", продление тайм-стопа +${ext / 60_000L} мин (однократно, §2.5)"
                         else "") + " [paper]")
            }
        }
        val c3 = _orders.value.firstOrNull { it.id == o.id } ?: return false
        if (c3.status == ScannerOrderStatus.WORKING && now >= c3.timeStopMs &&
            abs(pnlR) < flatR) {
            closePaper(c3, price, ScannerOrderStatus.CLOSED_TIME,
                "⏱ ТАЙМ-СТОП Б3: за ${c3.timeStopDurMs / 60_000L} мин движение не пошло " +
                    "(|pnl| < ${fmt(flatR, 2)}R) — выход (§2.5)")
            return true
        }
        return false
    }

    /**
     * R284: тайм-бокс Блока 4 (лимитник на пуле) для PAPER — безусловный
     * выход к дедлайну профиля (ДЕФ 90 / БАЗА 60 / АТАКА 90 мин). Горизонт
     * сетапа измерен в R283; удержание дальше — вне доктрины. Общий для
     * 30-с сторожа и WS-тиков (паритет с paperB3TimeStop/paperB2TimeStop).
     */
    private fun paperB4TimeBox(ord: ScannerOrder, price: Double, now: Long): Boolean {
        val o = _orders.value.firstOrNull { it.id == ord.id } ?: return false
        if (!o.isB4 || o.timeStopMs <= 0 || o.entryPrice <= 0) return false
        if (o.status != ScannerOrderStatus.WORKING) return false
        if (now < o.timeStopMs) return false
        closePaper(o, price, ScannerOrderStatus.CLOSED_TIME,
            "⏱ ТАЙМ-БОКС Б4: ${o.timeStopDurMs / 60_000L} мин — горизонт сетапа исчерпан, выход (R284)")
        return true
    }

    /**
     * Решение 1 архитектурного аудита 01.12.2026 (vc355, отмена R200/R110):
     * максимальный срок жизни ноги — безусловный выход к дедлайну ВОЗРАСТА
     * позиции от фила (workingSinceMs) для ВСЕХ блоков. Б4 в норме живёт
     * профильным боксом R284 и раннер-боксом R288 (они проверяются раньше и
     * дают точное событие); 24-часовой бэкстоп Б4 ловит только патологию
     * (legacy-ордер без timeStopMs). Общий для 30-с сторожа и WS-тиков
     * (паритет с paperB4TimeBox/paperB3TimeStop).
     */
    private fun paperLegAgeGuard(ord: ScannerOrder, price: Double, now: Long): Boolean {
        val o = _orders.value.firstOrNull { it.id == ord.id } ?: return false
        if (o.status != ScannerOrderStatus.WORKING) return false
        val ageMs = ScannerRisk.maxLegAgeMs(o.block)
        val since = if (o.workingSinceMs > 0) o.workingSinceMs else o.createdAt
        if (ageMs <= 0 || since <= 0 || now - since < ageMs) return false
        closePaper(o, price, ScannerOrderStatus.CLOSED_TIME,
            "⏱ МАКС. СРОК ЖИЗНИ НОГИ: ${ageMs / 3_600_000L} ч от фила — выход (Решение 1 аудита, отмена R200)")
        return true
    }

    /**
     * R136 (П2): тайм-стоп скальпа Блока 2 (PAPER). Моментум скальпа живёт
     * минуты: за (2×ТФ+5) мин (S1/S3; 90 мин у S2) цена не прошла +30%
     * дистанции до TP1 — скальп мёртв, выходим, не дожидаясь полного стопа.
     * Только до TP1 (tpStage == 0): после фикса позицию ведут безубыток/трал.
     * Движение пошло (≥ +30% цели) — ордер живёт дальше без продления.
     */
    private fun paperB2TimeStop(ord: ScannerOrder, price: Double, now: Long): Boolean {
        val o = _orders.value.firstOrNull { it.id == ord.id } ?: return false
        if (!o.isB2 || o.timeStopMs <= 0 || o.entryPrice <= 0) return false
        if (o.status != ScannerOrderStatus.WORKING || o.tpStage != 0) return false
        if (now < o.timeStopMs) return false
        // R281 «ИГНИЦИЯ»: тайм-стоп контура — БЕЗУСЛОВНЫЙ выход маркетом через
        // 60 мин (горизонт концепции §7: 5–60 мин); фикс-TP у сетапа нет —
        // проверка «+30% цели» неприменима
        if (o.trailMode == "IGNITION") {
            closePaper(o, price, ScannerOrderStatus.CLOSED_TIME,
                "⏱ ТАЙМ-СТОП ИГНИЦИИ: 60 мин — горизонт скальпа исчерпан, выход маркетом (R281)")
            return true
        }
        val dirR = if (o.isLong) 1.0 else -1.0
        val tp1p = o.tp1Price ?: return false
        val flatThresh = 0.3 * abs(tp1p - o.entryPrice)
        if (flatThresh <= 0) return false
        if ((price - o.entryPrice) * dirR >= flatThresh) return false
        closePaper(o, price, ScannerOrderStatus.CLOSED_TIME,
          "⏱ ТАЙМ-СТОП Б2: за ${o.timeStopDurMs / 60_000L} мин скальп не дал +30% цели — выход (R136)")
        return true
    }

    // ---------------- Отображение состояния ордера в риск-движок ----------------

    private fun ladderStateOf(o: ScannerOrder) = ScannerRisk.LadderState(
        tpStage = o.tpStage, closedFraction = o.closedFraction,
        beMoved = o.beMoved, curSlPrice = o.stopLoss,
        trailExtreme = o.trailExtreme, trailArmed = o.trailArmed)

    /**
     * Контекст лестницы. [modelFail1h] — закрытие последней 1H-свечи глубже
     * SL модели (провал §6.6, только B1); [trailAnchor1h] — экстремум
     * последнего закрытого 1H-бара для трала раннера (§5.4).
     */
    private fun ladderCtxOf(o: ScannerOrder, modelFail1h: Boolean,
                            trailAnchor1h: Double?,
                            trailAnchorTf: Double? = null): ScannerRisk.LadderCtx =
        ScannerRisk.LadderCtx(
            isLong = o.isLong, entry = o.entryPrice, qty = o.qty, isB1 = o.isB1,
            tp1 = o.tp1Price ?: 0.0, tp2 = o.tp2Price ?: 0.0, tp3 = o.tp3Price,
            tp1Frac = o.tp1Frac, tp2Frac = o.tp2Frac, tp3Frac = o.tp3Frac,
            slPrice = o.stopLoss, postTp1Stop = o.postTp1Stop,
            liqPrice = o.liqPrice ?: 0.0, atr1h = o.atr1hAbs,
            trailMode = o.trailMode, trailAnchor1h = trailAnchor1h,
            modelFailClose1h = modelFail1h,
            isB3 = o.isB3,                      // R86
            trailAnchorTf = trailAnchorTf,      // R86: пивот рабочего ТФ (трал раннера Б3)
            atrTf = o.atrTfAbs,                 // R86
            isB4 = o.isB4)                      // R288 (П6): паритет Б4

    // ---------------- R212 (F5): теневой трал Б2 (без исполнения) ----------------
    // Калибровка асимметрии S1_TRAIL (боевой: арм +0.3%/дист 0.15% — журнал
    // 21.09: победители режутся на +0.15–0.3%, проигравшие бегут полный SL,
    // асимметрия 1:4). Тень считает вариант «арм +0.45% / дист 0.25%» на тех
    // же тиках; срабатывание — только событие в журнал, позиция не трогается.
    private data class ShadowTrail(val armed: Boolean, val extreme: Double, val fired: Boolean)
    private val shadowTrailB2 = java.util.concurrent.ConcurrentHashMap<String, ShadowTrail>()

    private fun shadowB2TrailTick(o: ScannerOrder, price: Double) {
        if (!o.isB2 || o.trailMode != "S1_TRAIL") return
        if (o.status != ScannerOrderStatus.WORKING) { shadowTrailB2.remove(o.id); return }
        val dir = if (o.isLong) 1.0 else -1.0
        val st0 = shadowTrailB2[o.id] ?: ShadowTrail(false, 0.0, false)
        if (st0.fired) return
        var armed = st0.armed
        var extreme = st0.extreme
        if (!armed && (price - o.entryPrice) * dir >= o.entryPrice * SHADOW_TRAIL_ARM_PCT / 100.0) {
            armed = true; extreme = price
        }
        if (armed) {
            extreme = if (dir > 0) maxOf(extreme, price)
            else if (extreme > 0) minOf(extreme, price) else price
            val stop = extreme * (1.0 - dir * SHADOW_TRAIL_DIST_PCT / 100.0)
            if ((price - stop) * dir <= 0) {
                val rem = 1.0 - o.closedFraction
                val gross = dir * (stop - o.entryPrice) * o.qty * rem
                val fees = o.qty * rem * (o.entryPrice * o.makerFeeRate + stop * o.takerFeeRate)
                logEvent("🧪 ТЕНЬ-ТРАЛ (0.45/0.25) #${o.id} ${o.symbol} @ ${fmtPrice(stop)} → " +
                    "нетто ${fmtSigned(gross - fees)} USDT (тень, без исполнения, R212-F5)")
                shadowTrailB2[o.id] = ShadowTrail(true, extreme, true)
                return
            }
        }
        shadowTrailB2[o.id] = ShadowTrail(armed, extreme, false)
    }

    // ---------------- Частичные/полные закрытия PAPER ----------------

    private fun partialPaper(o: ScannerOrder, tick: ScannerRisk.LadderTick,
                             tag: String, note2: String? = null) {
        val fracQty = o.qty * tick.fillFraction
        val dir = if (o.isLong) 1.0 else -1.0
        val grossPart = dir * (tick.fillPrice - o.entryPrice) * fracQty
        val feesPart = fracQty * o.entryPrice * o.makerFeeRate +
            fracQty * tick.fillPrice * o.takerFeeRate
        val netPart = grossPart - feesPart
        val newClosed = o.closedFraction + tick.fillFraction
        updateOrder(o.id) {
            var upd = it.copy(
                realizedPnl = it.realizedPnl + netPart,
                closedFraction = newClosed,
                tpStage = tick.newState.tpStage,
                beMoved = tick.newState.beMoved,
                stopLoss = tick.newState.curSlPrice)
                .withEvent("${stamp()} $tag @ ${fmtPrice(tick.fillPrice)} → " +
                    "нетто части ${fmtSigned(netPart)} USDT (закрыто ${fmt(newClosed, 2)}/1)")
            if (note2 != null) upd = upd.withEvent("${stamp()} $note2")
            upd
        }
        logEvent("$tag #${o.id} ${o.symbol} @ ${fmtPrice(tick.fillPrice)} → " +
            "часть нетто ${fmtSigned(netPart)} USDT" + (note2?.let { "; $it" } ?: ""))
    }

    /**
     * R210 (7.5.0, RC-3): сброс статистики Блока 2. Удаляет ЗАКРЫТЫЕ ордера Б2
     * из живого окна (карточки «Результативность»/«Аналитика» Б2 считаются по
     * окну → обнуляются), ключи «B2|*» из статистики «блок×ТФ» и находки по
     * удалённым ордерам. Активные ордера Б2, журналы и общий накопитель
     * scanner_perf_cum (без разметки блоков — частичный сброс невозможен)
     * НЕ затрагиваются. Возвращает число удалённых закрытых ордеров.
     */
    /** R290 «ВИТРИНА»: обнуление статистики ЛЮБОГО блока вручную (обобщение
     *  R210 с Б2 на Б1/Б3/Б4). Гарантии прежние: из живого окна удаляются
     *  ЗАКРЫТЫЕ ордера блока, чистятся счётчики «Блок×ТФ» и находки по этим
     *  ордерам; активные ордера, журналы и общий накопитель результата НЕ
     *  затрагиваются. Обучение ячеек маршрутизатора (CellTable) не сбрасывается.
     *  Фильтрация — чистое ядро BlockStatsPurge (юнит-тесты R290). */
    fun resetBlockStats(block: String): Int {
        val purgedIds = BlockStatsPurge.purgeIdsOf(_orders.value, block)
        if (purgedIds.isNotEmpty()) {
            val kept = _orders.value.filter { it.id !in purgedIds }
            _orders.value = kept
            prefs.saveScannerOrders(kept)
        }
        runCatching {
            val st = com.cryptobot.app.scanner.ScannerTfStats.fromJson(prefs.scannerTfStatsJson)
            prefs.scannerTfStatsJson = com.cryptobot.app.scanner.ScannerTfStats.toJson(
                st.filterKeys { !it.startsWith(BlockStatsPurge.tfKeyPrefix(block)) })
        }
        if (purgedIds.isNotEmpty()) runCatching {
            val fl = prefs.loadEffectFindings().filter { it.orderId !in purgedIds }
            prefs.saveEffectFindings(fl)
            _effectFindings.value = fl
        }
        if (purgedIds.isNotEmpty())
            logEvent("🧹 Статистика $block сброшена: закрытых ордеров удалено ${purgedIds.size} (R290)")
        return purgedIds.size
    }

    fun resetB2Stats(): Int = resetBlockStats("B2")   // R210 → обобщение R290

    /**
     * R300 «СТЕНА»: ТЕХЗАКРЫТИЕ сразу после paper-фила — гейт премисы нашёл
     * факт исполнения вне плана. Ордер честно фиксирует фил и закрывается
     * по той же цене: потеря = комиссии круга, позиция не живёт ни тика.
     * Метка TECH: RouterCore не трогает ячейки опыта и ML-выборку, но нетто
     * идёт в дневной нетто диспетчера (защита дня видит реальные потери).
     */
    private fun techClosePaperFill(o: ScannerOrder, fillPx: Double, now: Long,
                                   reason: String) {
        updateOrder(o.id) {
            it.copy(status = ScannerOrderStatus.WORKING,
                entryPrice = fillPx,
                workingSinceMs = if (it.workingSinceMs > 0) it.workingSinceMs else now,
                timeStopMs = 0L)
                .withEvent("${stamp()} ⚠ R300: премиса входа мертва на филе @ ${fmtPrice(fillPx)} — $reason")
        }
        closePaper(o, fillPx, ScannerOrderStatus.CLOSED_MANUAL,
            "🛠 TECH закрытие (премиса мертва)",
            noteOverride = TECH_NOTE_PREFIX + " фил вне премисы: " + reason)
        logEvent("🛠 #${o.id} ${o.symbol}: TECH на филе @ ${fmtPrice(fillPx)} — $reason (R300)")
    }

    private fun closePaper(o: ScannerOrder, exitPrice: Double,
                           status: ScannerOrderStatus, tag: String,
                           grossOverride: Double? = null,
                           noteOverride: String? = null) {   // R300: метка TECH атомарно с закрытием
        // R210 (7.5.0, аудит Б2 P0-2): ИДЕМПОТЕНТНОСТЬ. Закрытие только из
        // активного состояния, расчёт по СВЕЖЕЙ копии ордера внутри updateOrder
        // (трансформ получает актуальное состояние). Повторный вызов (устаревший
        // снимок цикла: §7.5 после лесенки SL в том же sweep) — no-op: без
        // повторного события, записи в журнал и фантомного исхода в статистике.
        var closed = false
        var gross = 0.0; var fees = 0.0; var net = 0.0
        updateOrder(o.id) { cur ->
            if (!cur.isActive) {
                cur
            } else {
                closed = true
                val rem = 1.0 - cur.closedFraction
                gross = grossOverride ?: (cur.realizedPnl + cur.liveRemainingGross(exitPrice))
                fees = cur.qty * rem * cur.entryPrice * cur.makerFeeRate +
                    cur.qty * rem * exitPrice * cur.takerFeeRate
                net = gross - fees
                cur.copy(status = status, closedAt = System.currentTimeMillis(),
                    closePrice = exitPrice, grossPnl = gross, netPnl = net, fees = fees,
                    closedFraction = 1.0,
                    note = noteOverride ?: cur.note)   // R300: TECH-метка
                    .withEvent("${stamp()} $tag @ ${fmtPrice(exitPrice)} → нетто ${fmtSigned(net)} USDT " +
                        "(брутто ${fmtSigned(gross)}, комиссии ${fmt(fees)})")
            }
        }
        if (!closed) return
        logEvent("$tag #${o.id} ${o.symbol} @ ${fmtPrice(exitPrice)} → нетто ${fmtSigned(net)} USDT")
        auditOnClose(o.id)
    }

    // ---------------- Трекинг REAL (поллинг биржи) ----------------

    private fun ensureRealPoll() {
        if (realPollJob?.isActive == true) return
        // R384: собственный поллинг REAL-ордеров — контур «Исполнитель ордеров»
        realPollJob = scope.launch(Dispatchers.IO +
            com.cryptobot.app.data.TrafficMeter.asElement(
                com.cryptobot.app.data.TrafficMeter.EXEC)) {
            while (isActive) {
                val activeReal = orderMutex.withLock {
                    _orders.value.filter { it.mode == ScannerOrderMode.REAL && it.isActive }
                }
                if (activeReal.isEmpty()) break
                val api = BybitApi(prefs.apiKey, prefs.apiSecret, prefs.environment)
                val positions = runCatching { api.positions() }
                    .getOrElse { emptyList() }
                for (o in activeReal) {
                    try {
                        orderMutex.withLock { checkRealOrder(o, api, positions) }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logEvent("⚠ поллинг #${o.id} ${o.symbol}: ${e.message}")
                    }
                }
                delay(REAL_POLL_MS)
            }
        }
    }

    /**
     * Полный цикл сверки REAL-ордера с биржей (каждые REAL_POLL_MS):
     * PENDING_ENTRY → фил/снятие лимита; WORKING → экстремумы, ретрай TP,
     * сверка защиты, провал модели (1H), мгновенный возврат (15m),
     * тайм-стопы, ступени лестницы по размеру позиции, трал; исчезновение
     * позиции → реконструкция закрытия по исполнениям биржи.
     */
    private suspend fun checkRealOrder(o: ScannerOrder, api: BybitApi,
                                       positions: List<PositionInfo>) {
        val now = System.currentTimeMillis()
        val pos = positions.firstOrNull { it.symbol == o.symbol }
        val posSize = pos?.size ?: 0.0

        // ---- ветка PENDING_ENTRY: лимитный вход ----
        if (o.status == ScannerOrderStatus.PENDING_ENTRY) {
            if (pos != null && posSize > 0) { activateRealWorking(o, api, pos); return }
            // R265 ЗАМЕР: окно цены лимита (семпл поллинга ~REAL_POLL_MS)
            val liveNow = LivePriceFeed.subscribe(o.symbol).value
            notePendingTick(o.id, liveNow)
            // R272 (столп 3): живой тик пробил экстремум ПЕРВОГО выноса —
            // второй прокол идёт, манипуляция продолжается: лимит снимается
            // по ТИКУ, не дожидаясь дедлайна/закрытия бара (стоп модели
            // глубже — ждать его = оставаться топливом второго прохода).
            // Гонка фила: ордер мог исполниться, а позиция ещё не видна —
            // сверяем исполнения ДО снятия (как ветка внешней отмены ниже).
            if (o.isB1 && o.sweepExtremum > 0 && liveNow > 0 &&
                (if (o.isLong) liveNow <= o.sweepExtremum else liveNow >= o.sweepExtremum)) {
                val fillQty = runCatching { api.executions(o.symbol, o.createdAt - 60_000) }
                    .getOrDefault(emptyList())
                    .filter { it.orderLinkId == "sce-${o.id}" }.sumOf { it.qty }
                if (fillQty > 0) return  // фил есть — позиция появится к следующему поллу
                if (o.entryOrderId.isNotEmpty())
                    runCatching { api.cancelOrder(o.symbol, o.entryOrderId) }
                updateOrder(o.id) {
                    it.copy(status = ScannerOrderStatus.CLOSED_EXPIRED, closedAt = now,
                        entryOrderId = "", entryFilled = false,
                        note = "второй прокол пробил экстремум ${fmtPrice(o.sweepExtremum)} — лимит снят по тику (R272)")
                        .withEvent("${stamp()} ⚡→✖ лимит ${fmtPrice(o.entryLimitPrice)} снят по тику: " +
                            "второй прокол пробил экстремум ${fmtPrice(o.sweepExtremum)} (R272)")
                }
                logEvent("⚡→✖ #${o.id} ${o.symbol}: лимит входа снят по тику — второй прокол " +
                    "пробил экстремум первого выноса ${fmtPrice(o.sweepExtremum)} (R272)")
                noteLimitModelCancel(o)   // R272: отдельный счётчик, замер f* не размывается
                auditOnClose(o.id)
                return
            }
            // ---- R288 (П8): Б4 — «смерть уровня» до фила: 5m-закрытие за
            // стопом → лимит снимается. R388: тиковый трекинг экстремума
            // (П4, SweepWatch) демонтирован вместе со сканером — контур Б4
            // живёт в capsule/B4Capsule; здесь остаётся защита наследия. ----
            if (o.isB4 && liveNow > 0) {
                val oo = _orders.value.firstOrNull { it.id == o.id } ?: return
                if (oo.status == ScannerOrderStatus.PENDING_ENTRY && oo.stopLoss > 0) {
                    val deadBar = klinesCached(api, oo.symbol, "5", 3)
                        .lastOrNull { it.startTime + 300_000L <= now &&
                            it.startTime + 300_000L > oo.createdAt }
                    if (deadBar != null &&
                        (if (oo.isLong) deadBar.close < oo.stopLoss
                        else deadBar.close > oo.stopLoss)) {
                        val fillQty = runCatching { api.executions(oo.symbol, oo.createdAt - 60_000) }
                            .getOrDefault(emptyList())
                            .filter { it.orderLinkId == "sce-${oo.id}" }.sumOf { it.qty }
                        if (fillQty > 0) return
                        if (oo.entryOrderId.isNotEmpty())
                            runCatching { api.cancelOrder(oo.symbol, oo.entryOrderId) }
                        updateOrder(oo.id) {
                            it.copy(status = ScannerOrderStatus.CLOSED_EXPIRED, closedAt = now,
                                entryOrderId = "", entryFilled = false,
                                note = "Б4: закрытие 5m ${fmtPrice(deadBar.close)} за стопом до фила — уровень мёртв, лимит снят (R288 П8)")
                                .withEvent("${stamp()} ⚡→✖ Б4: 5m-закрытие за стопом до фила — лимит снят с биржи (R288 П8)")
                        }
                        logEvent("⚡→✖ #${oo.id} ${oo.symbol}: Б4 — уровень мёртв (5m за стопом до фила), лимит снят с биржи (R288 П8)")
                        noteLimitModelCancel(oo)
                        auditOnClose(oo.id)
                        return
                    }
                }
            }
            if (o.entryDeadlineMs > 0 && now > o.entryDeadlineMs) {
                if (o.entryOrderId.isNotEmpty())
                    runCatching { api.cancelOrder(o.symbol, o.entryOrderId) }
                // R98 (Ж-1/Ч-5): в тексте — фактический срок лимита
                val livedMin = expiryLivedMin(o)
                val ruleRef = if (o.isB3) "R98 Ж-1" else "§6.5"
                updateOrder(o.id) {
                    it.copy(status = ScannerOrderStatus.CLOSED_EXPIRED, closedAt = now,
                        entryOrderId = "", entryFilled = false,
                        note = "лимит не исполнен за $livedMin мин — снят ($ruleRef)")
                        .withEvent("${stamp()} ⏳→✖ лимит ${fmtPrice(o.entryLimitPrice)} не исполнен за $livedMin мин — снят с биржи ($ruleRef)")
                }
                logEvent("⏳→✖ #${o.id} ${o.symbol}: лимит входа снят с биржи ($livedMin мин без фила, $ruleRef)")
                noteLimitExpired(o)   // R265 ЗАМЕР: учёт + замер f* Б1
                auditOnClose(o.id)
                // R98 (Ж-2): перевыставление лимита Б3 — свежая корутина (мы под orderMutex)
                scope.launch(Dispatchers.IO) {
                    orderMutex.withLock { tryReplaceExpiredLimit(o.id) }
                }
                return
            }
            // внешняя отмена лимита (ордера нет, позиции нет, фила нет)
            if (o.entryOrderId.isNotEmpty()) {
                val open = runCatching { api.openOrdersDetailed(o.symbol) }
                    .getOrDefault(emptyList())
                if (open.none { it.first == o.entryOrderId || it.second == "sce-${o.id}" }) {
                    val fillQty = runCatching { api.executions(o.symbol, o.createdAt - 60_000) }
                        .getOrDefault(emptyList())
                        .filter { it.orderLinkId == "sce-${o.id}" }.sumOf { it.qty }
                    if (fillQty > 0) return  // фил есть — позиция появится к следующему поллу
                    updateOrder(o.id) {
                        it.copy(status = ScannerOrderStatus.CLOSED_MANUAL, closedAt = now,
                            entryOrderId = "", entryFilled = false,
                            note = "лимит входа отменён внешне на бирже")
                            .withEvent("${stamp()} ✖ лимит входа отменён внешне на бирже — ордер закрыт")
                    }
                    logEvent("✖ #${o.id} ${o.symbol}: лимит входа отменён внешне на бирже")
                    noteLimitCanceled(o, external = true)   // R265 ЗАМЕР
                    auditOnClose(o.id)
                }
            }
            return
        }
        if (o.status != ScannerOrderStatus.WORKING) return

        // ---- позиция исчезла → биржа/внешнее закрытие (SL, TP3, ликвидация) ----
        if (pos == null || posSize <= 0) { reconstructExchangeClose(o, api); return }

        val price = if (pos.markPrice > 0) pos.markPrice
        else LivePriceFeed.subscribe(o.symbol).value.takeIf { it > 0 } ?: o.entryPrice

        // экстремумы (краш-рестарт продолжит с них)
        val newMax = if (o.maxSeenPrice <= 0 || price > o.maxSeenPrice) price else o.maxSeenPrice
        val newMin = if (o.minSeenPrice <= 0 || price < o.minSeenPrice) price else o.minSeenPrice
        if (newMax != o.maxSeenPrice || newMin != o.minSeenPrice)
            updateOrder(o.id) { it.copy(maxSeenPrice = newMax, minSeenPrice = newMin) }
        var cur = _orders.value.firstOrNull { it.id == o.id } ?: return

        // ретрай недовыставленных биржевых TP + сверка связи SL/TP с биржей
        maybeRetryRestingTps(cur, api)
        verifyExchangeProtection(cur, api, pos)
        cur = _orders.value.firstOrNull { it.id == o.id } ?: return
        if (cur.status != ScannerOrderStatus.WORKING) return

        // ---- провал модели §6.6 (B1, до TP1): закрытие РАБОЧЕГО ТФ сигнала
        // глубже SL → рынок. R121 (Д-2): до фикса — жёстко 1H даже для сигналов
        // 4H/12H (R120): внутрибарный шум 1H выбивал живую позицию старшего ТФ,
        // а карточка обещает выход по закрытию СВОЕГО ТФ.
        // R284: Б4 в той же ветке — его стоп «закрытие 5m за экстремумом
        // свипа» (замер R283) реализуется этим же механизмом с ТФ 5 мин. ----
        if ((cur.isB1 || cur.isB4) && cur.tpStage == 0 && cur.stopLoss > 0) {
            val tfMinB1 = cur.signalTfMin.takeIf {
                it in (if (cur.isB4) B4_MODEL_TFS else B1_MODEL_TFS)
            } ?: (if (cur.isB4) 5 else 60)
            val barMsB1 = tfMinB1 * 60_000L
            // R288 П8: бары, закрывшиеся ДО рождения сигнала Б4 (createdAt), не убивают лимит —
            // сигнал родился от тика на свежем экстремуме, а не от закрытия старого бара
            val lastClosedB1 = klinesCached(api, cur.symbol, tfMinB1.toString(), 3)
                .lastOrNull { it.startTime + barMsB1 <= now && (!cur.isB4 || it.startTime + barMsB1 > cur.createdAt) }
            if (lastClosedB1 != null &&
                (if (cur.isLong) lastClosedB1.close < cur.stopLoss
                else lastClosedB1.close > cur.stopLoss)) {
                closeRealMarket(cur, api, price, ScannerOrderStatus.CLOSED_SL,
                    (if (cur.isB4) "🔻 ПРОВАЛ МОДЕЛИ Б4: закрытие ${tfCloseLabel(tfMinB1)} " +
                        "${fmtPrice(lastClosedB1.close)} за экстремумом свипа — стоп "
                    else "🔻 ПРОВАЛ МОДЕЛИ: закрытие ${tfCloseLabel(tfMinB1)} " +
                        "${fmtPrice(lastClosedB1.close)} глубже ") +
                        "SL ${fmtPrice(cur.stopLoss)} — выход по рынку " +
                        (if (cur.isB4) "(R284, замер R283)" else "(§6.6)"))
                return
            }
        }

        // ---- R279 (Н-1): тиковый стоп модели Б2 в REAL (до TP1, до арминга
        // трала) — исполнитель, которого у Б2 не было (b3ModelStopHit — только
        // Б3): голая позиция ждала §7.5/тайм-стопа, хвосты −1.5..−3.5R против
        // −1.25..−1.5R у paper (замер прогона 45сут×20). Паритет с paper-контуром
        // (ScannerRisk.ladderTick шаг 4, B2_SL_TICK_BUFFER_PCT) и доктриной
        // CHANGELOG 7.8.x «Б2 — тиковый стоп приложением». Защищает любую
        // реальную позицию Б2, включая ручной вход по карточке сигнала. ----
        if (cur.isB2 && cur.tpStage == 0 && !cur.trailArmed &&
            cur.stopLoss > 0 && cur.entryPrice > 0) {
            val dirB2 = if (cur.isLong) 1.0 else -1.0
            val slTickBuf = maxOf(cur.stopLoss * ScannerRisk.B2_SL_TICK_BUFFER_PCT / 100.0,
                0.1 * cur.atrTfAbs)
            if ((price - (cur.stopLoss - dirB2 * slTickBuf)) * dirB2 <= 0) {
                closeRealMarket(cur, api, price, ScannerOrderStatus.CLOSED_SL,
                    "🔻 СТОП Б2 по тику ${fmtPrice(price)}: модельный стоп " +
                        "${fmtPrice(cur.stopLoss)} + буфер ${fmtPrice(slTickBuf)} — " +
                        "выход по рынку (R279, паритет paper)")
                return
            }
        }

        // ---- мгновенный возврат §7.5 (B2, первые 2 бара рабочего ТФ): закрытие ТФ-бара за L ----
        run {
            val tfMin = cur.signalTfMin.takeIf { it in B2_B3_MODEL_TFS } ?: 15
            // R121 (Д-3): окно «первые 2 бара» — от ФАКТИЧЕСКОГО ВХОДА
            // (workingSinceMs), не от выставления лимита: у S2/S3 лимит может
            // исполниться через 30 мин, старое окно от createdAt истекало ДО
            // входа — защита §7.5 не действовала именно на лимитных входах.
            val sinceMs = if (cur.workingSinceMs > 0) cur.workingSinceMs else cur.createdAt
            if (cur.isB2 && cur.levelPrice > 0 && now - sinceMs <= 2L * tfMin * 60_000L) {   // R86: §7.5 — только Б2
                // R210 (7.5.0, аудит Б2 P0-1): только бар, закрывшийся ПОСЛЕ фила
                // (паритет с paper-контуром — та же защита от устаревшего бара)
                val lastClosedTf = klinesCached(api, cur.symbol, tfMin.toString(), 4)
                    .lastOrNull { it.startTime + tfMin * 60_000L <= now &&
                        it.startTime >= sinceMs }
                if (lastClosedTf != null &&
                    (if (cur.isLong) lastClosedTf.close < cur.levelPrice
                    else lastClosedTf.close > cur.levelPrice)) {
                    closeRealMarket(cur, api, price, ScannerOrderStatus.CLOSED_SL,
                        "🔻 МГНОВЕННЫЙ ВОЗВРАТ за уровень L ${fmtPrice(cur.levelPrice)} " +
                            "(${tfMin}m-закрытие) — выход (§7.5)")
                    return
                }
            }
        }
        // ---- R86: тайм-стоп Блока 3 (§2.5). К дедлайну |pnl| < 0.3R → выход
        // по рынку; профит > +0.3R без TP1 → стоп к входу + однократное
        // продление на 0.5× ожидаемой отработки. (Б1/Б2 тайм-стопов нет, R76.)
        // R89 (В-3): блок работает ТОЛЬКО до TP1 (tpStage == 0): после TP1
        // позиция защищена безубытком — смысл тайм-стопа исчерпан (до фикса
        // тайм-стоп мог закрыть раннер в Б/У после отработанного TP1).
        // R89 (В-3): pnlR — от ОСТАТКА позиции (1 − closedFraction), а не от
        // исходного qty (до фикса после частичного TP порог 0.3R фактически
        // превращался в 0.15R для остатка).
        if (cur.isB3 && cur.timeStopMs > 0 && cur.riskUsdt > 0 && cur.entryPrice > 0 &&
            cur.tpStage == 0) {
            val dirR = if (cur.isLong) 1.0 else -1.0
            val remainFrac = (1.0 - cur.closedFraction).coerceIn(0.0, 1.0)
            val pnlR = (price - cur.entryPrice) * dirR * cur.qty * remainFrac / cur.riskUsdt
            // R98 (В-1): порог плоскости и продление — настройки Блока 3
            val flatR = prefs.scannerB3TimeStopFlatR
            if (pnlR > flatR) {
                if (!cur.beMoved) {
                    // R98 (В-5): единый безубыток А6 — вход + круг комиссий ×1.1
                    val beStop = if (cur.postTp1Stop > 0) cur.postTp1Stop else cur.entryPrice
                    moveExchangeStop(cur, api, beStop,
                        "Б3: >+${fmt(flatR, 2)}R без TP1 — стоп к безубытку (вход + комиссии ×1.1, §2.5)")
                }
                if (!cur.timeStopExtended) {
                    val ext = (prefs.scannerB3TimeStopExtMult *
                        cur.timeStopDurMs).toLong()
                    updateOrder(cur.id) {
                        it.copy(timeStopMs = it.timeStopMs + ext, timeStopExtended = true,
                            beMoved = true)
                            .withEvent("${stamp()} ⏱ Б3: профит > +${fmt(flatR, 2)}R без TP1 — " +
                                "стоп к безубытку (вход + комиссии ×1.1)" +
                                (if (ext > 0) ", продление тайм-стопа +${ext / 60_000L} мин (однократно, §2.5)" else ""))
                    }
                    cur = _orders.value.firstOrNull { it.id == o.id } ?: return
                }
            }
            if (now >= cur.timeStopMs && abs(pnlR) < flatR) {
                closeRealMarket(cur, api, price, ScannerOrderStatus.CLOSED_TIME,
                    "⏱ ТАЙМ-СТОП Б3: за ${cur.timeStopDurMs / 60_000L} мин движение не пошло " +
                        "(|pnl| < ${fmt(flatR, 2)}R) — выход по рынку (§2.5)")
                return
            }
        }

        // ---- R136 (П2): тайм-стоп скальпа Блока 2 (REAL) — та же логика,
        // что paperB2TimeStop: дедлайн (2×ТФ+5) мин без +30% цели → выход
        // по рынку. Только до TP1; трал/безубыток после TP1 не трогаем. ----
        if (cur.isB2 && cur.timeStopMs > 0 && cur.entryPrice > 0 &&
            cur.status == ScannerOrderStatus.WORKING && cur.tpStage == 0 &&
            now >= cur.timeStopMs) {
            // R281 «ИГНИЦИЯ»: тайм-стоп контура — БЕЗУСЛОВНЫЙ выход по рынку
            // через 60 мин (фикс-TP у сетапа нет — проверка «+30% цели» неприменима)
            if (cur.trailMode == "IGNITION") {
                closeRealMarket(cur, api, price, ScannerOrderStatus.CLOSED_TIME,
                    "⏱ ТАЙМ-СТОП ИГНИЦИИ: 60 мин — горизонт скальпа исчерпан, выход по рынку (R281)")
                return
            }
            val dirR2 = if (cur.isLong) 1.0 else -1.0
            val tp1p = cur.tp1Price ?: 0.0
            val flatThresh = if (tp1p > 0) 0.3 * abs(tp1p - cur.entryPrice) else 0.0
            if (flatThresh > 0 && (price - cur.entryPrice) * dirR2 < flatThresh) {
                closeRealMarket(cur, api, price, ScannerOrderStatus.CLOSED_TIME,
                    "⏱ ТАЙМ-СТОП Б2: за ${cur.timeStopDurMs / 60_000L} мин скальп не дал +30% цели — выход по рынку (R136)")
                return
            }
        }

        // ---- R284: тайм-бокс Б4 (REAL) — безусловный выход по рынку к
        // дедлайну профиля (ДЕФ 90 / БАЗА 60 / АТАКА 90 мин): горизонт сетапа
        // измерен (R283), удержание дальше — вне доктрины. ----
        if (cur.isB4 && cur.timeStopMs > 0 && cur.entryPrice > 0 &&
            cur.status == ScannerOrderStatus.WORKING && now >= cur.timeStopMs) {
            closeRealMarket(cur, api, price, ScannerOrderStatus.CLOSED_TIME,
                "⏱ ТАЙМ-БОКС Б4: ${cur.timeStopDurMs / 60_000L} мин — горизонт сетапа исчерпан, выход по рынку (R284)")
            return
        }

        // ---- Решение 1 архитектурного аудита 01.12.2026 (vc355, отмена
        // R200/R110): максимальный срок жизни ноги (REAL) — жёсткий дедлайн
        // возраста позиции от фила для всех блоков; Б4 в норме закрывается
        // боксами R284/R288 выше, 24-часовой бэкстоп ловит только патологию
        // (legacy-ордер без timeStopMs). Зеркально paperLegAgeGuard. ----
        val legAgeMs = ScannerRisk.maxLegAgeMs(cur.block)
        val legSince = if (cur.workingSinceMs > 0) cur.workingSinceMs else cur.createdAt
        if (legAgeMs > 0 && cur.status == ScannerOrderStatus.WORKING &&
            legSince > 0 && now - legSince >= legAgeMs) {
            closeRealMarket(cur, api, price, ScannerOrderStatus.CLOSED_TIME,
                "⏱ МАКС. СРОК ЖИЗНИ НОГИ: ${legAgeMs / 3_600_000L} ч от фила — выход по рынку (Решение 1 аудита, отмена R200)")
            return
        }

        // ---- А2 (аудит v4.86): модельный стоп Б3 в REAL. R117: страховой
        // биржевой уровень удалён — стоп один, модельный; слом по mark price
        // поллинга: выход по рынку, статус CLOSED_SL. ----
        if (b3ModelStopHit(cur, price)) {
            closeRealMarket(cur, api, price, ScannerOrderStatus.CLOSED_SL,
                "🔻 СЛОМ МОДЕЛИ Б3: mark ${fmtPrice(price)} за модельным стопом " +
                    "${fmtPrice(cur.stopLoss)} — выход по рынку (§2.5)")
            return
        }

        // R76: тайм-стопы позиций Б1/Б2 удалены — далее лестница ступеней (Б3 — выше, R86).
        cur = _orders.value.firstOrNull { it.id == o.id } ?: return
        if (cur.status != ScannerOrderStatus.WORKING) return

        // ---- ступени лестницы: сверка размера позиции с моделью ----
        val sync = OrderAccounting.inferTpStageFromPosition(
            cur.qty, cur.closedFraction, posSize, cur.tpStage,
            tp1Placed = cur.tp1OrderId.isNotEmpty(),
            tp2Placed = cur.tp2OrderId.isNotEmpty(),
            tp1Frac = cur.tp1Frac, tp2Frac = cur.tp2Frac)   // R80: доли ордера
        if (sync.inferredStage > cur.tpStage) {
            realizeRealStages(cur, api, sync.inferredStage, price)
            cur = _orders.value.firstOrNull { it.id == o.id } ?: return
            if (cur.status != ScannerOrderStatus.WORKING) return
        }
        // R80: расхождение позиции с книгами БЕЗ вывода ступени (частичный
        // филл resting-лимита TP, внешнее частичное закрытие на бирже):
        // до фикса sync.diverged вычислялся, но НИГДЕ не применялся — книги
        // молча расходились с биржей (класс находок FRACTION_MISMATCH), а
        // финальное закрытие считало ПнЛ от ЗАВЫШЕННОГО остатка
        // (rem = 1 − closedFraction). Синхронизируем closedFraction по факту
        // биржи с видимым событием в журнале ордера.
        else if (sync.diverged && sync.closedActual > cur.closedFraction + 0.02) {
            updateOrder(cur.id) {
                it.copy(closedFraction = sync.closedActual)
                    .withEvent("${stamp()} ⚠ синхронизация: биржа закрыла " +
                        "${(sync.closedActual * 100).toInt()}% против книжных " +
                        "${(cur.closedFraction * 100).toInt()}% (ступень ${cur.tpStage}) — " +
                        "книги приведены к факту биржи")
            }
            logEvent("⚠ #${cur.id} ${cur.symbol}: расхождение позиции — " +
                "closedFraction ${(cur.closedFraction * 100).toInt()}% → " +
                "${(sync.closedActual * 100).toInt()}% (факт биржи)")
            cur = _orders.value.firstOrNull { it.id == o.id } ?: return
            if (cur.status != ScannerOrderStatus.WORKING) return
        }

        // ---- А3 (аудит v4.86) + R281: армирование трала скальпера Б2 в REAL
        // (IGNITION: +0.25% от входа; legacy S1_TRAIL: +0.3%). До фикса трал S1
        // существовал только в PAPER (ladderTick) — реальная сделка, развернувшаяся
        // с +0.45% без касания TP, уходила в полный стоп. ----
        if (cur.isB2 && (cur.trailMode == "IGNITION" || cur.trailMode == "S1_TRAIL") &&
            !cur.trailArmed && cur.entryPrice > 0) {
            val arm = if (cur.trailMode == "IGNITION")
                ignitionTrailArmPrice(cur.isLong, cur.entryPrice)
            else s1TrailArmPrice(cur.isLong, cur.entryPrice)   // legacy
            val armed = if (cur.isLong) price >= arm else price <= arm
            if (armed) updateOrder(cur.id) {
                it.copy(trailArmed = true, trailExtreme = price)
                    .withEvent("${stamp()} 🎯 " +
                        (if (cur.trailMode == "IGNITION")
                            "ИГНИЦИЯ: +0.25% — трал вооружён (дистанция 0.08%, REAL)"
                         else "S1: +0.3% — трал вооружён (дистанция 0.15%, legacy REAL)"))
            }
            cur = _orders.value.firstOrNull { it.id == o.id } ?: return
        }

        // ---- трал: биржевой стоп подтягивается вслед (S1/S2/B1 1H) ----
        updateRealTrail(cur, api, price)
    }

    /**
     * Реализация ступеней лестницы REAL по факту сокращения позиции: букинг
     * нетто части (оценка по цене ступени; точный филл — реконструкцией при
     * закрытии), перенос биржевого стопа после TP1 на БЕЗУБЫТОК (цена входа,
     * R76), армирование трала после TP2 / фикса 50% S2.
     */
    private suspend fun realizeRealStages(o: ScannerOrder, api: BybitApi,
                                          newStage: Int, price: Double) {
        var cur = o
        for (st in (o.tpStage + 1)..newStage) {
            val frac = if (st == 1) cur.tp1Frac else cur.tp2Frac
            if (frac <= 0) continue
            val estPrice = if (st == 1) (cur.tp1Price ?: price) else (cur.tp2Price ?: price)
            // А7 (аудит v4.86): ставки по факту механики — вход лимит maker /
            // маркет taker (S1), биржевой TP — триггер-маркет taker (R91).
            val netPart = OrderAccounting.exchangeTpPnl(
                cur.entryPrice, estPrice, cur.qty * frac, cur.isLong,
                entryFeeRate = if (cur.entryLimitPrice > 0) cur.makerFeeRate
                    else cur.takerFeeRate,
                exitFeeRate = cur.takerFeeRate)
            updateOrder(cur.id) {
                it.copy(realizedPnl = it.realizedPnl + netPart,
                    closedFraction = (it.closedFraction + frac).coerceAtMost(1.0),
                    tpStage = st, beMoved = true, trailExtreme = price)
                    .withEvent("${stamp()} ✅ биржевой TP$st исполнен @ ~${fmtPrice(estPrice)} → " +
                        "нетто части ${fmtSigned(netPart)} USDT")
            }
            logEvent("✅ #${cur.id} ${cur.symbol}: биржевой TP$st исполнен @ ~${fmtPrice(estPrice)} " +
                "→ нетто части ${fmtSigned(netPart)} USDT")
            when {
                st == 1 && cur.isB1 -> {
                    // R377 «Б1-ГЕОМЕТРИЯ»: после TP1 (1R, фикс 50%) стоп →
                    // безубыток+комиссии (plan.postTp1Stop); раннер 50% ждёт
                    // противоположный пул (TP2 — финальная ступень, TP3 нет).
                    val newStop = cur.postTp1Stop.takeIf { it > 0 } ?: cur.entryPrice
                    moveExchangeStop(cur, api, newStop,
                        "после TP1: безубыток+комиссии (устав R377)")
                    updateOrder(cur.id) {
                        it.copy(stopLoss = newStop)
                            .withEvent("${stamp()} 🛡 стоп → ${fmtPrice(newStop)} " +
                                "(безубыток+комиссии, устав R377)")
                    }
                }
                st == 1 && cur.isB4 -> {
                    // R288 П7: Б4 после TP1 — обменный стоп на БЕ + раннер-бокс routerB4RunnerBoxMin
                    val newStop = cur.postTp1Stop.takeIf { it > 0 } ?: cur.entryPrice
                    moveExchangeStop(cur, api, newStop,
                        "Б4: после TP1 безубыток (R110)")
                    val boxMs = prefs.routerB4RunnerBoxMin.toLong() * 60_000L
                    val armed = prefs.routerB4RunnerBoxMin > 0
                    updateOrder(cur.id) {
                        it.copy(
                            stopLoss = newStop,
                            timeStopMs = if (armed) System.currentTimeMillis() + boxMs else it.timeStopMs,
                            timeStopDurMs = if (armed) boxMs else it.timeStopDurMs
                        ).withEvent("${stamp()} 🛡 Б4: стоп → ${fmtPrice(newStop)} (безубыток, R110)" +
                            (if (armed) ", раннер-бокс ${prefs.routerB4RunnerBoxMin} мин (R288)" else ""))
                    }
                }
                st == 1 && cur.isB3 -> {
                    // R86, §2.5 Б3: после TP1 (50%) стоп → безубыток.
                    // R95: пивот-трал ТФ вооружается только у legacy-ордеров
                    // (R3_TRAIL); для TP3_TRAIL раннер ждёт TP3 на безубытке.
                    val legacyPivot = cur.trailMode == "R3_TRAIL"
                    moveExchangeStop(cur, api, cur.entryPrice, "Б3: фикс 50% → безубыток (§2.5)")
                    updateOrder(cur.id) {
                        it.copy(stopLoss = cur.entryPrice,
                            trailArmed = it.trailArmed || legacyPivot)
                            .withEvent("${stamp()} 🛡 Б3: фикс 50% → безубыток" +
                                if (legacyPivot) " + трал по пивотам ТФ"
                                else "; раннер ждёт TP3 — скользящий стоп-ордер (R95)")
                    }
                }
                st == 1 && cur.trailMode == "S2_RUNNER" -> {
                    moveExchangeStop(cur, api, cur.entryPrice, "S2: фикс 50% → безубыток")
                    updateOrder(cur.id) {
                        it.copy(stopLoss = cur.entryPrice, trailArmed = true)
                            .withEvent("${stamp()} 🛡 S2: фикс 50% → безубыток + трал 0.3%")
                    }
                }
                st == 2 && (cur.isB1 || cur.isB3) && cur.trailMode == "TP3_TRAIL" &&
                    cur.tp3Price > 0 -> {
                    // R95: после филла TP2 ставим НАТИВНЫЙ скользящий стоп-ордер
                    // Bybit: активируется касанием TP3 (activePrice), дальше биржа
                    // САМА ведёт стоп за экстремумом и закрывает раннер маркетом
                    // по лучшей цене на откате. Дистанция: Б1 — max(0.30%,
                    // 1.0×ATR1h), Б3 — max(0.25%, 0.75×ATR ТФ). Ноги sct3- нет
                    // (не выставляется с R95), чтобы триггер не закрыл раннер
                    // раньше включения трала.
                    // R377: ветка только при ЖИВОМ TP3 (tp3Price > 0): у Б1
                    // «ГЕОМЕТРИИ» TP3 нет — TP2 (пул) финальная ступень,
                    // позиция закрыта, защита раннера не нужна.
                    val rules = runCatching {
                        BybitApi("", "", BybitEnv.MAINNET).instrumentRules(cur.symbol)
                    }.getOrNull()
                    val distPct = if (cur.isB1) ScannerRisk.B1_TP3_TRAIL_PCT
                    else ScannerRisk.B3_TP3_TRAIL_PCT
                    val atrPart = if (cur.isB1)
                        ScannerRisk.B1_TP3_TRAIL_ATR * cur.atr1hAbs
                    else ScannerRisk.B3_TP3_TRAIL_ATR * cur.atrTfAbs
                    val dist = maxOf(distPct / 100.0 * cur.tp3Price, atrPart)
                    val ok = dist > 0 && runCatching {
                        api.setRunnerProtection(cur.symbol,
                            if (cur.isLong) Side.BUY else Side.SELL,
                            stopLoss = cur.stopLoss.takeIf { it > 0 } ?: cur.entryPrice,
                            trailingDistance = dist, activePrice = cur.tp3Price,
                            tickSize = rules?.tickSize ?: 0.0)
                        true
                    }.getOrDefault(false)
                    if (ok) {
                        updateOrder(cur.id) {
                            it.copy(trailArmed = true, trailExtreme = 0.0)
                                .withEvent("${stamp()} 🎯 раннер ${(cur.tp3Frac * 100).toInt()}% — " +
                                    "скользящий стоп-ордер на бирже: активация @ TP3 " +
                                    "${fmtPrice(cur.tp3Price)}, дистанция ${fmtPrice(dist)} — " +
                                    "следование за ценой, закрытие по лучшей цене (R95)")
                        }
                        logEvent("🎯 #${cur.id} ${cur.symbol}: скользящий стоп-ордер выставлен " +
                            "(активация TP3 ${fmtPrice(cur.tp3Price)}, дист. ${fmtPrice(dist)})")
                    } else {
                        // Fallback: биржа не приняла трейлинг — классическая
                        // нога TP3 триггер-маркетом (закрытие раннера касанием).
                        logEvent("⚠ #${cur.id} ${cur.symbol}: трейлинг-стоп отклонён биржей — " +
                            "выставляю классический TP3")
                        placeRestingTp3Fallback(cur, api, rules?.tickSize ?: 0.0)
                    }
                }
                st == 2 && cur.isB1 && cur.tp3Price > 0 -> updateOrder(cur.id) {
                    it.copy(trailArmed = true)
                        .withEvent("${stamp()} 🎯 раннер ${(cur.tp3Frac * 100).toInt()}% — трал по лоям 1H, цель TP3 ${fmtPrice(cur.tp3Price)} (противоположный пул)")
                }
            }
            cur = _orders.value.firstOrNull { it.id == o.id } ?: return
        }
    }

    /**
     * R95 fallback: биржа отклонила нативный трейлинг-стоп — выставляем
     * классическую ногу TP3 (условный триггер-маркет, reduce-only), чтобы
     * раннер не остался без цели. Используется только для TP3_TRAIL-ордеров
     * при сбое setRunnerProtection.
     */
    private suspend fun placeRestingTp3Fallback(o: ScannerOrder, api: BybitApi,
                                                tickSize: Double) {
        if (o.tp3Price <= 0 || o.tp3Frac <= 0) return
        val rules = runCatching {
            BybitApi("", "", BybitEnv.MAINNET).instrumentRules(o.symbol)
        }.getOrNull()
        val legQty = BybitApi.floorToStep(o.qty * o.tp3Frac, rules?.qtyStep ?: 0.0)
        if (legQty <= 0) return
        val qtyText = if (rules != null && rules.qtyStep > 0)
            BybitApi.formatByStep(legQty, rules.qtyStep) else fmtQty(legQty)
        val link = ("sct3-" + o.id).take(36)
        val closeSide = if (o.isLong) Side.SELL else Side.BUY
        val id = runCatching {
            api.placeConditionalMarket(o.symbol, closeSide, qtyText,
                triggerPrice = o.tp3Price, triggerDirection = if (o.isLong) 1 else 2,
                triggerBy = "LastPrice", tickSize = tickSize,
                reduceOnly = true, orderLinkId = link)
        }.getOrDefault("")
        updateOrder(o.id) {
            it.copy(tp3OrderId = id)
                .withEvent("${stamp()} 📌 TP3 выставлен классическим триггер-маркетом " +
                    "@ ${fmtPrice(o.tp3Price)} (fallback после отказа трейлинга)")
        }
    }

    /** Перенос биржевого стопа (только туже; троттлинг TRAIL_PUSH_MS). */
    private val lastStopPushAt = mutableMapOf<String, Long>()
    private suspend fun moveExchangeStop(o: ScannerOrder, api: BybitApi,
                                         newStop: Double, why: String): Boolean {
        if (newStop <= 0) return false
        val tighter = if (o.isLong) newStop > o.stopLoss
        else (o.stopLoss <= 0 || newStop < o.stopLoss)
        if (!tighter) return false
        val now = System.currentTimeMillis()
        if (now - (lastStopPushAt[o.id] ?: 0L) < TRAIL_PUSH_MS) return false
        lastStopPushAt[o.id] = now
        return runCatching {
            api.setTradingStopPartial(o.symbol,
                if (o.isLong) Side.BUY else Side.SELL,
                stopLoss = newStop, slTriggerByMark = o.isB1 || o.isB4)
            updateOrder(o.id) {
                it.copy(stopLoss = newStop)
                    .withEvent("${stamp()} 🛡 биржевой стоп → ${fmtPrice(newStop)} ($why)")
            }
            logEvent("🛡 #${o.id} ${o.symbol}: биржевой стоп → ${fmtPrice(newStop)} ($why)")
            true
        }.getOrElse {
            logEvent("⚠ #${o.id} ${o.symbol}: не удалось перенести стоп — ${it.message}")
            false
        }
    }

    /**
     * Трал REAL: экстремум обновляется с цены, кандидат стопа — по режиму
     * (IGNITION (R281): 0.08% от экстремума; legacy S1: 0.15%; S2: 0.3% с полом безубытка; B1: экстремумы
     * закрытых 1H ∓ 0.1×ATR1h), биржевой стоп подтягивается только туже.
     * Срабатывание трала исполняет БИРЖА (стоп стоит на ней) — закрытие
     * фиксируется веткой «позиция исчезла».
     */
    private suspend fun updateRealTrail(o: ScannerOrder, api: BybitApi, price: Double) {
        if (!o.trailArmed || o.trailMode == "NONE") return
        val dir = if (o.isLong) 1.0 else -1.0
        val extreme = if (o.trailExtreme > 0)
            (if (o.isLong) max(o.trailExtreme, price) else min(o.trailExtreme, price))
        else price
        if (extreme != o.trailExtreme) updateOrder(o.id) { it.copy(trailExtreme = extreme) }
        val cur = _orders.value.firstOrNull { it.id == o.id } ?: return
        var cand = 0.0
        when (cur.trailMode) {
            "LOWS_1H" -> {
                val lastClosed1h = klinesCached(api, cur.symbol, "60", 3)
                    .lastOrNull { it.startTime + 3_600_000L <= System.currentTimeMillis() }
                if (lastClosed1h != null && cur.atr1hAbs > 0) {
                    val anchor = if (cur.isLong) lastClosed1h.low else lastClosed1h.high
                    cand = anchor - dir * ScannerRisk.B1_TRAIL_1H_BUF_ATR * cur.atr1hAbs
                }
            }
            "R3_TRAIL" -> {
                // R86, §2.5 Б3: стоп за последним пивотом рабочего ТФ,
                // не ближе 0.4×ATR(ТФ) к цене
                val tfMin = cur.signalTfMin.takeIf { it in listOf(5, 15, 30) } ?: 15
                val barsTf = klinesCached(api, cur.symbol, tfMin.toString(), 60)
                    .filter { it.startTime + tfMin * 60_000L <= System.currentTimeMillis() }
                val piv = com.cryptobot.app.scanner.ReversalCore.swings(barsTf, 3)
                    .filter { it.isHigh != cur.isLong }.maxByOrNull { it.barIndex }
                if (piv != null && cur.atrTfAbs > 0 &&
                    (price - piv.price) * dir >= ScannerRisk.B3_TRAIL_MIN_DIST_ATR * cur.atrTfAbs)
                    cand = piv.price
            }
            "IGNITION" -> cand = extreme * (1.0 - dir * ScannerRisk.IGNITION_TRAIL_DIST_PCT / 100.0)
            "S1_TRAIL" -> cand = extreme * (1.0 - dir * ScannerRisk.S1_TRAIL_DIST_PCT / 100.0)   // legacy
            "S2_RUNNER" -> {
                val t = extreme * (1.0 - dir * ScannerRisk.S2_TRAIL_DIST_PCT / 100.0)
                cand = if (cur.isLong) max(t, cur.entryPrice) else min(t, cur.entryPrice)
            }
            // R95: TP3_TRAIL — трал ведёт САМА БИРЖЯ (нативный скользящий
            // стоп-ордер, setRunnerProtection после филла TP2). Ручной подтяг
            // не нужен и небезопасен (конфликт с exchange-side trailing).
            "TP3_TRAIL" -> return
        }
        if (cand <= 0) return
        val valid = if (cur.isLong) cand < price else cand > price
        if (valid) moveExchangeStop(cur, api, cand, "трал (${cur.trailMode})")
    }


    /** Рыночное закрытие REAL: снять лимиты TP → reduce-only маркет → финализация. */
    private suspend fun closeRealMarket(o: ScannerOrder, api: BybitApi, price: Double,
                                        status: ScannerOrderStatus, tag: String,
                                        noteOverride: String? = null) {   // R300: метка TECH
        cancelRestingTps(o, api, tag)
        val rules = runCatching {
            BybitApi("", "", BybitEnv.MAINNET).instrumentRules(o.symbol)
        }.getOrNull()
        val remQty = o.qty * (1.0 - o.closedFraction)
        val qtyText = if (rules != null && rules.qtyStep > 0)
            BybitApi.formatByStep(BybitApi.floorToStep(remQty, rules.qtyStep), rules.qtyStep)
        else fmtQty(remQty)
        if (qtyText.toDoubleOrNull()?.let { it > 0 } == true)
            runCatching {
                api.closePosition(o.symbol, if (o.isLong) Side.BUY else Side.SELL, qtyText)
            }.onFailure {
                logEvent("⚠ #${o.id} ${o.symbol}: closePosition — ${it.message}")
            }
        finalizeReal(o, api, price, status, tag, noteOverride)
    }

    /** Финализация REAL: нетто с фактическими комиссиями биржи (если лента дала). */
    private suspend fun finalizeReal(o: ScannerOrder, api: BybitApi, exitPrice: Double,
                                     status: ScannerOrderStatus, tag: String,
                                     noteOverride: String? = null) {   // R300: метка TECH
        val entrySide = if (o.isLong) Side.BUY else Side.SELL
        val knownTpIds = setOf(o.tp1OrderId, o.tp2OrderId, o.tp3OrderId)
            .filter { it.isNotEmpty() }.toSet()
        val finalExecs = runCatching { api.executions(o.symbol, o.createdAt - 120_000) }
            .getOrDefault(emptyList())
            .filter { it.side != entrySide && it.orderId !in knownTpIds &&
                !it.orderLinkId.startsWith("sct") && it.orderLinkId != "sce-${o.id}" }
        val execFees = finalExecs.sumOf { it.fee }.takeIf { finalExecs.isNotEmpty() }
        val vwap = if (finalExecs.isNotEmpty())
            finalExecs.sumOf { it.price * it.qty } / finalExecs.sumOf { it.qty }
        else exitPrice
        val rem = 1.0 - o.closedFraction
        val gross = o.realizedPnl +
            (if (o.isLong) 1.0 else -1.0) * (vwap - o.entryPrice) * o.qty * rem
        val fees = OrderAccounting.finalFees(execFees, o.closedFraction, o.qty,
            o.entryPrice, vwap, o.takerFeeRate)
        val net = gross - fees
        updateOrder(o.id) {
            it.copy(status = status, closedAt = System.currentTimeMillis(),
                closePrice = vwap, grossPnl = gross, netPnl = net, fees = o.fees + fees,
                closedFraction = 1.0,
                note = noteOverride ?: it.note)   // R300: TECH-метка атомарно с закрытием
                .withEvent("${stamp()} $tag @ ${fmtPrice(vwap)} → нетто ${fmtSigned(net)} USDT " +
                    "(брутто ${fmtSigned(gross)}, комиссии ${fmt(fees)})")
        }
        logEvent("$tag #${o.id} ${o.symbol} @ ${fmtPrice(vwap)} → нетто ${fmtSigned(net)} USDT")
        auditOnClose(o.id)
    }

    /**
     * Реконструкция закрытия REAL при исчезновении позиции (R61-порт под
     * лестницу устава блока): филлы биржевых TP восстанавливаются по orderLinkId
     * (sct1-/sct2-/sct3-), остаток — по ленте исполнений (биржевой SL,
     * ликвидация или внешнее закрытие). Источник истины — биржа.
     */
    private suspend fun reconstructExchangeClose(o: ScannerOrder, api: BybitApi) {
        val now = System.currentTimeMillis()
        val entrySide = if (o.isLong) Side.BUY else Side.SELL
        val execs = runCatching { api.executions(o.symbol, o.createdAt - 120_000) }
            .getOrDefault(emptyList())
        val closes = execs.filter { it.side != entrySide && it.orderLinkId != "sce-${o.id}" }
        if (closes.isEmpty()) {
            updateOrder(o.id) {
                it.copy(status = ScannerOrderStatus.CLOSED_MANUAL, closedAt = now,
                    closedFraction = 1.0, note = "позиция закрыта внешне (лента исполнений пуста)")
                    .withEvent("${stamp()} ✖ позиция закрыта внешне — исполнений в ленте нет")
            }
            logEvent("✖ #${o.id} ${o.symbol}: позиция исчезла с биржи, исполнений нет — закрыто внешне")
            auditOnClose(o.id)
            return
        }
        var realized = o.realizedPnl
        var closedFrac = o.closedFraction
        var stage = o.tpStage
        val events = mutableListOf<String>()
        // незабукированные филлы биржевых TP (краш-окно между филлом и поллом)
        for ((idx, prefix) in listOf(1 to "sct1-", 2 to "sct2-", 3 to "sct3-")) {
            val leg = closes.filter { it.orderLinkId.startsWith(prefix + o.id) }
            if (leg.isEmpty()) continue
            val q = leg.sumOf { it.qty }
            val frac = q / o.qty
            if (frac <= closedFrac - 1e-9 && idx <= stage) continue  // уже учтено поллингом
            val vwap = leg.sumOf { it.price * it.qty } / q
            val net = OrderAccounting.recoveredTpPnl(o.entryPrice, vwap, q,
                o.isLong, o.makerFeeRate, leg.sumOf { it.fee })
            realized += net
            closedFrac = (closedFrac + frac).coerceAtMost(1.0)
            stage = max(stage, idx)
            events += "${stamp()} 🔁 восстановлен филл биржевого TP$idx @ ${fmtPrice(vwap)} " +
                "×${(frac * 100).toInt()}% → нетто ${fmtSigned(net)} USDT"
        }
        // остаток: биржевой SL / ликвидация / внешний маркет
        val other = closes.filter { c ->
            !c.orderLinkId.startsWith("sct1-" + o.id) &&
                !c.orderLinkId.startsWith("sct2-" + o.id) &&
                !c.orderLinkId.startsWith("sct3-" + o.id)
        }
        val rem = (1.0 - closedFrac).coerceAtLeast(0.0)
        val dir = if (o.isLong) 1.0 else -1.0
        var remGross = 0.0
        var remFees = 0.0
        var lastPrice = closes.maxByOrNull { it.execTimeMs }?.price ?: o.stopLoss
        if (other.isNotEmpty()) {
            val q = other.sumOf { it.qty }
            val vwap = other.sumOf { it.price * it.qty } / q
            remGross = dir * (vwap - o.entryPrice) * min(q, o.qty * rem)
            remFees = other.sumOf { it.fee }
            lastPrice = vwap
        } else if (rem > 1e-9) {
            // лента не дала финального исполнения — оценка по стопу модели (R117)
            val est = o.stopLoss
            remGross = dir * (est - o.entryPrice) * o.qty * rem
            remFees = o.qty * rem * (o.entryPrice + est) * o.takerFeeRate
            lastPrice = est
        }
        val liq = o.liqPrice
        val status = when {
            stage >= 3 || other.any { it.orderLinkId.startsWith("sct3-") } ->
                ScannerOrderStatus.CLOSED_TP
            liq != null && liq > 0 && (dir * (liq - lastPrice) >= 0) &&
                abs(lastPrice - liq) / o.entryPrice < 0.005 ->
                ScannerOrderStatus.LIQUIDATED
            o.stopLoss > 0 && dir * (o.stopLoss - lastPrice) >= -abs(o.stopLoss) * 0.002 ->
                ScannerOrderStatus.CLOSED_SL
            else -> ScannerOrderStatus.CLOSED_MANUAL
        }
        if (status == ScannerOrderStatus.LIQUIDATED)
            remGross = -o.marginUsdt * rem
        val gross = realized + remGross
        val net = gross - remFees
        val tag = when (status) {
            ScannerOrderStatus.CLOSED_TP -> "✅ позиция закрыта биржей по TP (реконструкция филлов)"
            ScannerOrderStatus.CLOSED_SL -> "🔻 позиция закрыта биржевым SL @ ${fmtPrice(lastPrice)}"
            ScannerOrderStatus.LIQUIDATED -> "🔻 ЛИКВИДАЦИЯ на бирже @ ${fmtPrice(lastPrice)}"
            else -> "✖ позиция закрыта внешне @ ${fmtPrice(lastPrice)}"
        }
        updateOrder(o.id) {
            var upd = it.copy(status = status, closedAt = now, closePrice = lastPrice,
                grossPnl = gross, netPnl = net, fees = it.fees + remFees,
                closedFraction = 1.0, tpStage = stage, realizedPnl = realized,
                tp1OrderId = "", tp2OrderId = "", tp3OrderId = "")
            events.forEach { e -> upd = upd.withEvent(e) }
            upd.withEvent("${stamp()} $tag → нетто ${fmtSigned(net)} USDT " +
                "(брутто ${fmtSigned(gross)}, комиссии ${fmt(remFees)})")
        }
        logEvent("$tag #${o.id} ${o.symbol} → нетто ${fmtSigned(net)} USDT")
        auditOnClose(o.id)
    }

    // ---------------- Часовой сторож (дедлайны не зависят от тиков) ----------------

    /**
     * Сторож 30 с: paper-дедлайны, тайм-стоп Блока 3 (R86, §2.5),
     * paper-экспирация лимитов входа, paper-правила по закрытым барам
     * (провал модели 1H, мгновенный возврат 15m, якорь трала 1H),
     * keepalive real-поллинга. Тики WS могут молчать — дедлайны обязаны
     * срабатывать (урок DEADLINE_MATH из аудита 4.61.0).
     */
    private fun ensureClockWatchdog() {
        if (clockJob?.isActive == true) return
        clockJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(CLOCK_WATCHDOG_MS)
                try {
                    orderMutex.withLock { clockSweep() }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // R282: класс + стек — «Forbidden numeric value: Infinity»
                    // без локации ловился вслепую (журнал 02.10 21:17)
                    logEvent("⚠ clock-watchdog: ${e.javaClass.simpleName}: ${e.message} · " +
                        (e.stackTrace.firstOrNull()?.let { "at $it" } ?: "стек пуст"))
                }
                // R91: сторожок живёт и БЕЗ активных ордеров — автонаблюдение
                // авто-входа оценивает сигналы каждые 30 с (evaluateAutoWatch)
                if (_orders.value.none { it.isActive } &&
                    (watchSignals.isEmpty() || !prefs.scannerAutoExecEnabled)) break
            }
        }
    }

    // R136 (П3): троттлинг быстрого тренд-контроля Блока 2 (раз в 60 с)
    private val b2TrendLastAt = mutableMapOf<String, Long>()

    /**
     * R136 (П3): БЫСТРЫЙ тренд-контроль скальпов Блока 2. 1H-магнит скальпу
     * неприменим (А4), поэтому тренд оценивается на РАБОЧЕМ ТФ сигнала
     * (signalTfMin: 5–30 мин; у S2 — 60): EMA20/50 + ADX14 (как TradingView,
     * сильный = ADX ≥ 20). Сильный флип ПРОТИВ позиции → стоп подтягивается
     * на 50% остатка дистанции (запас от цены ≥ 0.3×ATR рабочего ТФ), только
     * туже; позиции на вооружённом трале не трогаем — их ведёт трал.
     * Событие «🧭 быстрый тренд-флип Б2» уходит в карточку монеты.
     */
    private suspend fun b2TrendSweep(api: BybitApi, now: Long) {
        val active = _orders.value.filter {
            it.isActive && it.status == ScannerOrderStatus.WORKING && it.isB2 &&
                it.stopLoss > 0 && it.tpStage == 0 && !it.trailArmed
        }
        for (o in active) {
            if (now - (b2TrendLastAt[o.id] ?: 0L) < 60_000L) continue
            b2TrendLastAt[o.id] = now
            val ivl = o.signalTfMin.takeIf { it > 0 } ?: 15
            val bars = runCatching { klinesCached(api, o.symbol, ivl.toString(), 60) }
                .getOrDefault(emptyList())
            if (bars.size < 40) continue
            val tr = TrendForecast.of(bars)   // R284: прогноз из TrendForecast
            val posDir = if (o.isLong) 1 else -1
            if (!tr.strong || tr.dir != -posDir) continue
            val live = LivePriceFeed.subscribe(o.symbol).value.takeIf { it > 0 } ?: continue
            val distLive = (live - o.stopLoss) * posDir
            if (distLive <= 0) continue
            var newSl = o.stopLoss + posDir * distLive * 0.5
            if (o.atrTfAbs > 0 && (live - newSl) * posDir < 0.3 * o.atrTfAbs)
                newSl = live - posDir * 0.3 * o.atrTfAbs
            val tighter = (newSl - o.stopLoss) * posDir > 0 && (live - newSl) * posDir > 0
            if (!tighter) continue
            if (o.mode == ScannerOrderMode.REAL && prefs.apiKey.isNotBlank()) {
                val apiAuthed = BybitApi(prefs.apiKey, prefs.apiSecret, prefs.environment)
                moveExchangeStop(o, apiAuthed, newSl,
                    "🧭 быстрый тренд-флип Б2 (${ivl}m, ADX ${"%.0f".format(tr.adx)}) (R136)")
            } else {
                updateOrder(o.id) {
                    it.copy(stopLoss = newSl)
                        .withEvent("${stamp()} 🧭 быстрый тренд-флип Б2 (${ivl}m, " +
                            "ADX ${"%.0f".format(tr.adx)}) — стоп → ${fmtPrice(newSl)} (R136)")
                }
            }
        }
    }

    /**
     * R284: ТРЕНД-ГАРД стопов (наследник R135 без магнита TP). Постоянный
     * контроль тренда 1H по Б1/Б3: сильный флип ПРОТИВ позиции (ADX ≥ 20) →
     * стоп подтягивается на 50% остатка дистанции (запас от цены ≥ 0.3×ATR1h),
     * только туже; позиции на вооружённом трале не трогаем — их ведёт трал.
     * Притягивание ТЕЙКОВ (R95) упразднено: профили выходов фиксированы
     * замером R283 (ДЕФ/БАЗА/АТАКА), двигать цели после входа нельзя.
     */
    private val trendGuardLastAt = mutableMapOf<String, Long>()

    private suspend fun trendGuardSweep(api: BybitApi, now: Long) {
        val active = _orders.value.filter {
            it.isActive && it.status == ScannerOrderStatus.WORKING &&
                (it.isB1 || it.isB3) && it.stopLoss > 0 && !it.trailArmed
        }
        for (o in active) {
            if (now - (trendGuardLastAt[o.id] ?: 0L) < 300_000L) continue
            trendGuardLastAt[o.id] = now
            val live = LivePriceFeed.subscribe(o.symbol).value.takeIf { it > 0 } ?: continue
            val bars = runCatching { klinesCached(api, o.symbol, "60", 120) }
                .getOrDefault(emptyList())
            if (bars.size < 40) continue
            val tr = TrendForecast.of(bars)
            val posDir = if (o.isLong) 1 else -1
            if (!tr.strong || tr.dir != -posDir) continue
            val distLive = (live - o.stopLoss) * posDir
            if (distLive <= 0) continue
            var newSl = o.stopLoss + posDir * distLive * 0.5
            // запас от живой цены ≥ 0.3×ATR1h — не душим позицию вплотную
            if (o.atr1hAbs > 0 && (live - newSl) * posDir < 0.3 * o.atr1hAbs)
                newSl = live - posDir * 0.3 * o.atr1hAbs
            val tighter = (newSl - o.stopLoss) * posDir > 0 &&
                (live - newSl) * posDir > 0
            if (!tighter) continue
            if (o.mode == ScannerOrderMode.REAL && prefs.apiKey.isNotBlank()) {
                val apiAuthed = BybitApi(prefs.apiKey, prefs.apiSecret, prefs.environment)
                moveExchangeStop(o, apiAuthed, newSl,
                    "🧭 тренд-флип против позиции: ADX ${"%.0f".format(tr.adx)} (R135)")
            } else {
                updateOrder(o.id) {
                    it.copy(stopLoss = newSl)
                        .withEvent("${stamp()} 🧭 тренд-флип против позиции " +
                            "(ADX ${"%.0f".format(tr.adx)}) — стоп → ${fmtPrice(newSl)} (R135)")
                }
            }
        }
    }


    private suspend fun clockSweep() {
        val now = System.currentTimeMillis()
        val api = BybitApi("", "", BybitEnv.MAINNET)  // публичные klines — без ключей
        val activePaper = _orders.value.filter {
            it.mode == ScannerOrderMode.PAPER && it.isActive
        }
        for (o in activePaper) {
            val price = LivePriceFeed.subscribe(o.symbol).value
                .takeIf { it > 0 } ?: o.entryPrice
            // экспирация лимитного входа (на случай молчащего WS)
            if (o.status == ScannerOrderStatus.PENDING_ENTRY) {
                // R288 (П8): Б4 — «смерть уровня» ДО фила: 5m-бар, закрывшийся
                // ПОСЛЕ создания ордера, за стопом → лимит снимается (замер
                // R283: стоп-модель «закрытие 5m за экстремумом» действует и
                // до входа — держать лимит в мёртвом уровне нельзя)
                if (o.isB4 && o.stopLoss > 0) {
                    val deadBar = klinesCached(api, o.symbol, "5", 3)
                        .lastOrNull { it.startTime + 300_000L <= now &&
                            it.startTime + 300_000L > o.createdAt }
                    if (deadBar != null &&
                        (if (o.isLong) deadBar.close < o.stopLoss
                        else deadBar.close > o.stopLoss)) {
                        updateOrder(o.id) {
                            it.copy(status = ScannerOrderStatus.CLOSED_EXPIRED, closedAt = now,
                                closePrice = price, entryFilled = false,
                                note = "Б4: закрытие 5m ${fmtPrice(deadBar.close)} за стопом до фила — уровень мёртв, лимит снят (R288 П8)")
                                .withEvent("${stamp()} ⚡→✖ Б4: 5m-закрытие за стопом до фила — лимит снят (R288 П8)")
                        }
                        logEvent("⚡→✖ #${o.id} ${o.symbol}: Б4 — уровень мёртв (5m за стопом до фила), лимит снят (R288 П8)")
                        auditOnClose(o.id)
                        continue
                    }
                }
                if (o.entryDeadlineMs > 0 && now > o.entryDeadlineMs) {
                    // R98 (Ж-1/Ч-5): в тексте — фактический срок лимита
                    val livedMin = expiryLivedMin(o)
                    val ruleRef = if (o.isB3) "R98 Ж-1" else "§6.5"
                    updateOrder(o.id) {
                        it.copy(status = ScannerOrderStatus.CLOSED_EXPIRED, closedAt = now,
                            closePrice = price, entryFilled = false,
                            note = "лимит не исполнен за $livedMin мин — снят ($ruleRef)")
                            .withEvent("${stamp()} ⏳→✖ лимит ${fmtPrice(o.entryLimitPrice)} не исполнен за $livedMin мин — снят ($ruleRef)")
                    }
                    logEvent("⏳→✖ #${o.id} ${o.symbol}: лимит входа не исполнен за $livedMin мин — снят ($ruleRef)")
                    auditOnClose(o.id)
                    // R98 (Ж-2): перевыставление лимита Б3 — свежая корутина (мы под orderMutex)
                    scope.launch(Dispatchers.IO) {
                        orderMutex.withLock { tryReplaceExpiredLimit(o.id) }
                    }
                } else if (o.entryLimitPrice > 0) {
                    // R89 (В-6): 1m-бэкстоп входа — WS-тики могут пропустить
                    // проторговку лимита между тиками (для TP/SL такой бэкстоп
                    // есть с R80, для входа отсутствовал). Консервативно: фил
                    // только если закрытый бар прошёл СКВОЗЬ лимит на
                    // PAPER_FILL_THROUGH_PCT (тот же буфер, что в тик-пути);
                    // учитываются лишь бары, закрывшиеся после создания ордера.
                    val filledBar = klinesCached(api, o.symbol, "1", 3)
                        .filter { it.startTime + 60_000L <= now &&
                            it.startTime + 60_000L > o.createdAt }
                        .sortedBy { it.startTime }
                        .firstOrNull {
                            paperEntryFillable(o.isLong,
                                if (o.isLong) it.low else it.high, o.entryLimitPrice)
                        }
                    if (filledBar != null) {
                        // R296: паритет — бар ОТКРЫЛСЯ за лимитом (гэп) → биржа
                        // даёт цену открытия; проторговка внутри бара → лимит
                        val fillPx = if (o.isLong) minOf(o.entryLimitPrice, filledBar.open)
                                     else maxOf(o.entryLimitPrice, filledBar.open)
                        // R300 «СТЕНА»: гейт премисы и на барном филе — именно
                        // гэп открытия 1m-бара способен родить фил вне плана
                        val reject = premiseGateReject(o.isLong, fillPx, o.entryLimitPrice,
                            o.stopLoss, o.tp1Price ?: o.takeProfit,
                            o.makerFeeRate, o.takerFeeRate)
                        if (reject != null) {
                            techClosePaperFill(o, fillPx, now, reject)
                            continue
                        }
                        updateOrder(o.id) {
                            it.copy(status = ScannerOrderStatus.WORKING,
                                entryPrice = fillPx,
                                // R121 (Д-3): штамп фила — окно §7.5 от входа
                                workingSinceMs = if (it.workingSinceMs > 0) it.workingSinceMs else now,
                                timeStopMs = if (it.timeStopDurMs > 0)
                                    now + it.timeStopDurMs else 0L)
                                .withEvent("${stamp()} ✅ лимит входа исполнен @ ${fmtPrice(fillPx)} (paper, 1m-бэкстоп)")
                        }
                        logEvent("✅ #${o.id} ${o.symbol}: лимит входа исполнен @ ${fmtPrice(fillPx)} (paper, 1m-бэкстоп)")
                    }
                }
                continue
            }
            if (o.status != ScannerOrderStatus.WORKING || o.tp1Price == null) continue

            // ---- R80: paper-бэкстоп по ЗАКРЫТЫМ 1m-барам ----
            // WS-тики пропускают касания TP/SL между тиками (класс находок
            // MISSED_TP1: CLOUSDT ≈ −175.62 USDT — касание TP1 без фиксации,
            // итог SL). Раз в 30 с дообрабатываем high/low каждого закрытого
            // 1m-бара с метки lastPaperBarMs (маркер персистится — кэш/рестарт
            // не дают ни пропуска, ни двойной обработки). КОНСЕРВАТИВНО: если
            // в одном баре и стоп, и цель — сначала худшая точка (для лонга
            // low→high, для шорта high→low).
            run {
                val bars1m = klinesCached(api, o.symbol, "1", 3)
                    .filter { it.startTime + 60_000L <= now &&
                        it.startTime > o.lastPaperBarMs }
                    .sortedBy { it.startTime }
                var lastBar = o.lastPaperBarMs
                for (bar in bars1m) {
                    val cur = _orders.value.firstOrNull { it.id == o.id } ?: break
                    if (cur.status != ScannerOrderStatus.WORKING) break
                    val worstFirst = if (cur.isLong)
                        listOf(bar.low, bar.high) else listOf(bar.high, bar.low)
                    for (p in worstFirst) {
                        val c2 = _orders.value.firstOrNull { it.id == o.id } ?: break
                        if (c2.status != ScannerOrderStatus.WORKING) break
                        paperLadderAt(c2, p)
                    }
                    lastBar = bar.startTime
                }
                if (lastBar > o.lastPaperBarMs)
                    updateOrder(o.id) { it.copy(lastPaperBarMs = lastBar) }
            }

            // R76: тайм-стопы удалены — сторож ведёт: 1) провал модели B1 §6.6
            // по закрытию РАБОЧЕГО ТФ сигнала (R121 Д-2: было жёстко 1H) +
            // якорь legacy-трала §5.4 (LOWS_1H — по определению 1H).
            // R284: Б4 в той же ветке — стоп «закрытие 5m за экстремумом».
            if (o.isB1 || o.isB4) {
                val tfMinB1 = o.signalTfMin.takeIf {
                    it in (if (o.isB4) B4_MODEL_TFS else B1_MODEL_TFS)
                } ?: (if (o.isB4) 5 else 60)
                val barMsB1 = tfMinB1 * 60_000L
                // R288 П8: для Б4 учитываем только бары, закрывшиеся после рождения сигнала
                val lastClosedB1 = klinesCached(api, o.symbol, tfMinB1.toString(), 3)
                    .lastOrNull { it.startTime + barMsB1 <= now && (!o.isB4 || it.startTime + barMsB1 > o.createdAt) }
                if (lastClosedB1 != null) {
                    val modelFail = o.tpStage == 0 && o.stopLoss > 0 &&
                        (if (o.isLong) lastClosedB1.close < o.stopLoss
                        else lastClosedB1.close > o.stopLoss)
                    if (modelFail) {
                        closePaper(o, price, ScannerOrderStatus.CLOSED_SL,
                            (if (o.isB4) "🔻 ПРОВАЛ МОДЕЛИ Б4: закрытие ${tfCloseLabel(tfMinB1)} " +
                                "${fmtPrice(lastClosedB1.close)} за экстремумом свипа — стоп "
                            else "🔻 ПРОВАЛ МОДЕЛИ: закрытие ${tfCloseLabel(tfMinB1)} " +
                                "${fmtPrice(lastClosedB1.close)} глубже ") +
                                "SL ${fmtPrice(o.stopLoss)} — выход по рынку " +
                                (if (o.isB4) "(R284)" else "(§6.6)"))
                        continue
                    }
                }
                if (o.trailArmed && o.trailMode == "LOWS_1H") {
                    val lastClosed1h = klinesCached(api, o.symbol, "60", 3)
                        .lastOrNull { it.startTime + 3_600_000L <= now }
                    if (lastClosed1h != null) {
                        val anchor = if (o.isLong) lastClosed1h.low else lastClosed1h.high
                        val lt = ScannerRisk.ladderTick(price, ladderStateOf(o),
                            ladderCtxOf(o, modelFail1h = false, trailAnchor1h = anchor))
                        if (lt.event == ScannerRisk.LadderEvent.TRAIL_CLOSE) {
                            closePaper(o, lt.fillPrice, ScannerOrderStatus.CLOSED_TP,
                                "🎯 ТРЕЙЛИНГ-СТОП (экстремумы 1H): якорь ${fmtPrice(anchor)}")
                            continue
                        }
                        if (lt.newState.curSlPrice != o.stopLoss && lt.newState.curSlPrice > 0)
                            updateOrder(o.id) {
                                it.copy(stopLoss = lt.newState.curSlPrice,
                                    trailExtreme = lt.newState.trailExtreme)
                                    .withEvent("${stamp()} 🎯 трал 1H → ${fmtPrice(lt.newState.curSlPrice)} " +
                                        "(якорь ${fmtPrice(anchor)})")
                            }
                    }
                }
            }

            // 1б) R86: Блок 3 — тайм-стоп §2.5 и пивот-трал раннера (якорь по закрытым барам ТФ)
            // R89 (В-10): ветка тайм-стопа вынесена в paperB3TimeStop() — общую
            // для 30-с сторожа и WS-тиков (до фикса Б/У по +0.3R срабатывал
            // только из сторожа — с задержкой до 30 с).
            if (o.isB3) {
                // R212 (F8): мёртвый вызов paperB2TimeStop в ветке Б3 удалён
                // (внутри функции обязателен isB2 — конъюнкция невозможна)
                if (paperB3TimeStop(o, price, now)) continue
                val c4 = _orders.value.firstOrNull { it.id == o.id }
                if (c4 != null && c4.status == ScannerOrderStatus.WORKING &&
                    c4.trailArmed && c4.trailMode == "R3_TRAIL" && c4.atrTfAbs > 0) {
                    val tfMin = c4.signalTfMin.takeIf { it in B2_B3_MODEL_TFS } ?: 15   // R121 (Д-3)
                    val barsTf = klinesCached(api, o.symbol, tfMin.toString(), 60)
                        .filter { it.startTime + tfMin * 60_000L <= now }
                    val piv = com.cryptobot.app.scanner.ReversalCore.swings(barsTf, 3)
                        .filter { it.isHigh != c4.isLong }.maxByOrNull { it.barIndex }
                    if (piv != null) {
                        val lt = ScannerRisk.ladderTick(price, ladderStateOf(c4),
                            ladderCtxOf(c4, modelFail1h = false, trailAnchor1h = null,
                                trailAnchorTf = piv.price))
                        if (lt.event == ScannerRisk.LadderEvent.TRAIL_CLOSE) {
                            closePaper(c4, lt.fillPrice, ScannerOrderStatus.CLOSED_TP,
                                "🎯 ТРЕЙЛИНГ-СТОП (пивоты ТФ): якорь ${fmtPrice(piv.price)} (§2.5 Б3)")
                            continue
                        }
                        if (lt.newState.curSlPrice != c4.stopLoss && lt.newState.curSlPrice > 0)
                            updateOrder(o.id) {
                                it.copy(stopLoss = lt.newState.curSlPrice,
                                    trailExtreme = lt.newState.trailExtreme)
                                    .withEvent("${stamp()} 🎯 трал по пивотам ТФ → " +
                                        "${fmtPrice(lt.newState.curSlPrice)} (якорь ${fmtPrice(piv.price)})")
                            }
                    }
                }
            }

            // 1в) R284: Блок 4 — тайм-бокс профиля (paper-сторож)
            if (o.isB4 && paperB4TimeBox(o, price, now)) continue

            // 1г) Решение 1 аудита (vc355): максимальный срок жизни ноги —
            // жёсткий дедлайн возраста от фила, все блоки (после боксов Б4)
            if (paperLegAgeGuard(o, price, now)) continue

            // 2) B2: мгновенный возврат §7.5 (закрытие бара рабочего ТФ за L, первые 2 бара)
            run {
                val tfMin = o.signalTfMin.takeIf { it in B2_B3_MODEL_TFS } ?: 15   // R121 (Д-3)
                // R121 (Д-3): окно «первые 2 бара» — от фила (workingSinceMs)
                val sinceMs = if (o.workingSinceMs > 0) o.workingSinceMs else o.createdAt
                if (o.isB2 && o.levelPrice > 0 && now - sinceMs <= 2L * tfMin * 60_000L) {   // R86: §7.5 — только Б2
                    // R210 (7.5.0, аудит Б2 P0-1): «мгновенный возврат» — ТОЛЬКО по
                    // бару, закрывшемуся ПОСЛЕ фила: бар, закрытый ДО входа, не
                    // доказывает возврат — он предшествовал сделке (ранее §7.5
                    // убивал скальпы класса РАНО устаревшим баром за 10–60 сек)
                    val lastClosedTf = klinesCached(api, o.symbol, tfMin.toString(), 4)
                        .lastOrNull { it.startTime + tfMin * 60_000L <= now &&
                            it.startTime >= sinceMs }
                    if (lastClosedTf != null &&
                        (if (o.isLong) lastClosedTf.close < o.levelPrice
                        else lastClosedTf.close > o.levelPrice)) {
                        closePaper(o, price, ScannerOrderStatus.CLOSED_SL,
                            "🔻 МГНОВЕННЫЙ ВОЗВРАТ за L ${fmtPrice(o.levelPrice)} " +
                                "(${tfMin}m-закрытие) — выход (§7.5)")
                    }
                }
            }
        }
        // ---- R284: тренд-гард стопов (наследник R135; магнит TP упразднён —
        // цели фиксированы профилями R283, двигать их после входа нельзя) ----
        trendGuardSweep(api, now)
        b2TrendSweep(api, now)  // R136 (П3): быстрый тренд-контроль скальпов Б2
        maybeRollEffectSummary()
        // R401: автонаблюдение авто-входа демонтировано вместе со сканером —
        // сигналов больше нет, капсулы входят сами.
        // keepalive: real-поллинг обязан жить, пока есть активные REAL
        if (_orders.value.any { it.mode == ScannerOrderMode.REAL && it.isActive } &&
            realPollJob?.isActive != true) ensureRealPoll()
    }

    // ---------------- Автонаблюдение авто-входа (R91) ----------------

    /**
     * R91: АВТОНАБЛЮДЕНИЕ вместо «один выстрел при рождении сигнала».
     * Аудит: раньше processedSignals-дедуп исполнял сигнал один раз при
     * появлении; сигнал жил в сторе до часа, но когда цена ПОЗЖЕ заходила
     * в зону лимитного входа — «действий на авто-вход не было».
     * Теперь каждый проход сканера обновляет снимок сигналов, а оценка
     * ([evaluateAutoWatch]) идёт по ЖИВОЙ цене каждый проход и каждые 30 с
     * из сторожка. Условия — независимые по блокам ([AutoWatch] +
     * [BlockProfiles]): свой свитч авто, своя норма живого R:R, свой класс
     * входа. Терминальные отказы (модель отменена/сигнал истёк) публикуются
     * в [watchStates] для карточки сигнала.
     */

    /** Статусы автонаблюдения по сигналам — читает карточка сигнала (UI). */
    private val _watchStates = MutableStateFlow<Map<String, AutoWatch.WatchStatus>>(emptyMap())
    val watchStates: StateFlow<Map<String, AutoWatch.WatchStatus>> = _watchStates

    /** Актуальный снимок сигналов сканера (перезаписывается каждый проход). */
    @Volatile private var watchSignals: List<EntrySignal> = emptyList()
    // R210 (7.5.0): наблюдение РАЗДЕЛЕНО по источникам — общий скан (Б1/Б3) и
    // собственный поставщик Б2; watchSignals выше = их объединение (пересобирается
    // при каждой поставке). Читатели (AutoWatch, UI, запрос периода скана)
    // работают с объединением без изменений.
    @Volatile private var watchSignalsMain: List<EntrySignal> = emptyList()
    @Volatile private var watchSignalsB2: List<EntrySignal> = emptyList()
    @Volatile private var watchPumpDump: Set<String> = emptySet()

    /** Троттлинг попыток авто-входа: signalId → (время, причина отказа). */
    private data class WatchAttempt(val atMs: Long, val note: String)
    private val watchAttempts = mutableMapOf<String, WatchAttempt>()

    /** Повторная попытка авто-входа по сигналу — не чаще раза в 5 минут. */
    private val WATCH_RETRY_MS = 5 * 60_000L

    /**
     * О-2 (R98): агрегатор отказов авто-входа — ключ «сигнал|причина».
     * Вместо молчаливого once(): каждый отказ журналируется, повторы той же
     * причины сворачиваются счётчиком «(×N за 30 мин)».
     */
    private data class RejectAgg(var count: Int, val firstAtMs: Long)
    private val rejectAgg = mutableMapOf<String, RejectAgg>()
    // R165: троттлинг контурных авто-событий (30 мин на ключ «сигнал|причина»)
    private val contourThrottleMs = HashMap<String, Long>()
    private fun contourThrottled(key: String, ms: Long): Boolean {
        val now = System.currentTimeMillis()
        if (now - (contourThrottleMs[key] ?: 0L) < ms) return false
        contourThrottleMs[key] = now
        if (contourThrottleMs.size > 600) contourThrottleMs.clear()
        return true
    }
    private val REJECT_AGG_MS = 30 * 60_000L

    /**
     * Ручное закрытие ордера из карточки (UI).
     * R293: note — причина для журнала/событий при закрытии позиции
     * (по умолчанию ручное закрытие; советник передаёт свою пометку).
     */
    suspend fun closeOrder(id: String, note: String = "✋ закрыто вручную") {
        orderMutex.withLock {
            val o = _orders.value.firstOrNull { it.id == id } ?: return
            if (!o.isActive) return
            val now = System.currentTimeMillis()
            if (o.mode == ScannerOrderMode.REAL) {
                val api = BybitApi(prefs.apiKey, prefs.apiSecret, prefs.environment)
                if (o.status == ScannerOrderStatus.PENDING_ENTRY) {
                    if (o.entryOrderId.isNotEmpty())
                        runCatching { api.cancelOrder(o.symbol, o.entryOrderId) }
                    updateOrder(o.id) {
                        it.copy(status = ScannerOrderStatus.CLOSED_MANUAL, closedAt = now,
                            entryOrderId = "", entryFilled = false,
                            note = "лимит входа снят вручную")
                            .withEvent("${stamp()} ✋ лимит входа снят вручную")
                    }
                    logEvent("✋ #${o.id} ${o.symbol}: лимит входа снят вручную")
                    noteLimitCanceled(o, external = false)   // R265 ЗАМЕР
                } else {
                    val price = LivePriceFeed.subscribe(o.symbol).value
                        .takeIf { it > 0 } ?: o.entryPrice
                    // R300: TECH-нота уходит в ордер атомарно с закрытием —
                    // RouterCore исключает техисходы из ячеек опыта и ML
                    closeRealMarket(o, api, price, ScannerOrderStatus.CLOSED_MANUAL, note,
                        noteOverride = if (note.startsWith(TECH_NOTE_PREFIX)) note else null)
                }
            } else {
                if (o.status == ScannerOrderStatus.PENDING_ENTRY) {
                    updateOrder(o.id) {
                        it.copy(status = ScannerOrderStatus.CLOSED_MANUAL, closedAt = now,
                            entryFilled = false, note = "лимит входа снят вручную")
                            .withEvent("${stamp()} ✋ лимит входа снят вручную")
                    }
                    logEvent("✋ #${o.id} ${o.symbol}: лимит входа снят вручную (paper)")
                    noteLimitCanceled(o, external = false)   // R265 ЗАМЕР
                } else {
                    val price = LivePriceFeed.subscribe(o.symbol).value
                        .takeIf { it > 0 } ?: o.entryPrice
                    closePaper(o, price, ScannerOrderStatus.CLOSED_MANUAL, note,
                        noteOverride = if (note.startsWith(TECH_NOTE_PREFIX)) note else null)
                }
            }
            detachPaperTickerIfIdle(o.symbol)
        }
    }

    /**
     * R293 «ПОЛНОМОЧИЯ»: подтяжка стопа советником. Второй контур защиты
     * железного инварианта «стоп только ближе» (первый — AdvisorPowers):
     * перенос дальше от цены здесь отклоняется молча (false). Действует
     * только на активный ордер с исполненным входом.
     * PAPER: перенос поля stopLoss (бумажный риск-контур закроет по нему).
     * REAL: перенос биржевого стопа (moveExchangeStop сам перепроверяет
     * «только туже» и троттлит обращения к бирже).
     * true — стоп перенесён.
     */
    suspend fun advisorTightenStop(id: String, newStop: Double, why: String): Boolean =
        orderMutex.withLock {
            val o = _orders.value.firstOrNull { it.id == id } ?: return@withLock false
            if (!o.isActive || !o.entryFilled || newStop <= 0) return@withLock false
            val closer = if (o.isLong) newStop > o.stopLoss
                else (o.stopLoss <= 0 || newStop < o.stopLoss)
            if (!closer) return@withLock false
            if (o.mode == ScannerOrderMode.REAL) {
                val api = BybitApi(prefs.apiKey, prefs.apiSecret, prefs.environment)
                moveExchangeStop(o, api, newStop, why)
            } else {
                updateOrder(o.id) {
                    it.copy(stopLoss = newStop)
                        .withEvent("${stamp()} 🛡 стоп → ${fmtPrice(newStop)} ($why)")
                }
                logEvent("🛡 #${o.id} ${o.symbol}: стоп → ${fmtPrice(newStop)} ($why, paper)")
                true
            }
        }

    // ---------------- Восстановление после перезапуска ----------------

    /** Возобновление трекинга активных ордеров после рестарта приложения. */
    fun resumeTracking() {
        // R300 «СТЕНА»: РЕВИЗИЯ НАСЛЕДИЯ — аудит активных WORKING при каждом
        // возобновлении. Позиции, рождённые с мёртвой премисой (гэп фила от
        // лимита > 1% или RR от фила < 1.0 — класс «4 мёртвых ордера Б4»,
        // 05.10), закрываются как TECH: жить не имеют права, но и не отравляют
        // ячейки/ML. Гейт смотрит геометрию РОЖДЕНИЯ (tpStage == 0 — стоп ещё
        // не двигался ни лестницей, ни советником): у честных гэп ~0% и
        // RR ≥ 2, здоровые позиции не задеваются. Закрытие — вне мьютекса
        // (closeOrder берёт его сам), иначе дедлок.
        scope.launch(Dispatchers.IO) {
            val suspects = orderMutex.withLock {
                _orders.value.filter {
                    it.isActive && it.status == ScannerOrderStatus.WORKING && it.tpStage == 0
                }.mapNotNull { o ->
                    premiseGateReject(o.isLong, o.entryPrice, o.entryLimitPrice,
                        o.stopLoss, o.tp1Price ?: o.takeProfit,
                        o.makerFeeRate, o.takerFeeRate)?.let { o.id to it }
                }
            }
            for ((id, reason) in suspects) {
                logEvent("🛠 R300 ревизия наследия: #$id техзакрытие — $reason")
                runCatching { closeOrder(id, TECH_NOTE_PREFIX + " ревизия премисы: " + reason) }
            }
        }
        val active = _orders.value.filter { it.isActive }
        // R91: санитация лестниц TP активных ордеров, загруженных с диска —
        // нарушение вида «TP3 ниже TP2» чинится до продолжения трекинга,
        // монотонность восстанавливается с зазором max(0.1×ATR1h, 0.05%).
        active.forEach { o ->
            val tp1 = o.tp1Price ?: return@forEach
            val s = ScannerRisk.sanitizeLadder(o.isLong, o.entryPrice,
                tp1, o.tp2Price ?: 0.0, o.tp3Price, o.atr1hAbs)
            if (s.repaired)
                updateOrder(o.id) {
                    it.copy(tp1Price = s.tp1.takeIf { v -> v > 0 },
                        tp2Price = if (o.tp2Price != null) s.tp2.takeIf { v -> v > 0 } else null,
                        tp3Price = if (o.tp3Price > 0) s.tp3 else o.tp3Price,
                        takeProfit = if (s.tp1 > 0) s.tp1 else it.takeProfit)
                        .withEvent("${stamp()} 🔧 лестница TP приведена к монотонной при возобновлении (R91)")
                }
        }
        active.filter { it.mode == ScannerOrderMode.PAPER }
            .forEach { attachPaperTicker(it.symbol) }
        if (active.any { it.mode == ScannerOrderMode.REAL } &&
            prefs.apiKey.isNotBlank()) ensureRealPoll()
        if (active.isNotEmpty()) ensureClockWatchdog()
        if (active.isNotEmpty())
            logEvent("▶ возобновлено отслеживание ${active.size} ордер(ов) сканера")
    }

    // ---------------- Форматирование ----------------

    private fun fmt(v: Double, d: Int = 2): String =
        "%.${d}f".format(Locale.US, v)

    private fun fmtSigned(v: Double): String =
        (if (v >= 0) "+" else "") + fmt(v)

    private fun fmtPrice(v: Double): String = when {
        v >= 1000 -> fmt(v, 1)
        v >= 1 -> fmt(v, 3)
        v >= 0.01 -> fmt(v, 5)
        else -> fmt(v, 7)
    }

    private fun fmtQty(v: Double): String = when {
        v >= 100 -> fmt(v, 1)
        v >= 1 -> fmt(v, 3)
        v >= 0.01 -> fmt(v, 4)
        else -> fmt(v, 6)
    }

    /**
     * R291: витрина позиций контура для TrajectoryTracker — только ордера
     * с реальной экспозицией (WORKING: позиция открыта, идёт трекинг);
     * PENDING_ENTRY/SENT — намерения, не позиции, трекер их не видит.
     * Цена — публичный тикер Bybit по символу с кэшем 30 с (без ключей);
     * если тикер недоступен, ордер в этой волне пропускается (ядро терпит
     * пропуски: MFE/MAE и метки догоняются на следующей волне).
     */
    fun trajectorySamples(): List<TrajectoryTracker.PosSample> {
        val act = _orders.value.filter {
            it.status == ScannerOrderStatus.WORKING && it.qty > 0 && it.entryPrice > 0
        }
        if (act.isEmpty()) return emptyList()
        val pxMap = trajectoryPrices(act.map { it.symbol }.distinct())
        return act.mapNotNull { o ->
            val px = pxMap[o.symbol] ?: return@mapNotNull null
            TrajectoryTracker.PosSample(
                engine = "CONTOUR", pid = o.id, symbol = o.symbol,
                side = if (o.isLong) "L" else "S",
                qty = o.qty, entry = o.entryPrice, price = px,
                leverage = o.leverage.toDouble(),
                sl = o.stopLoss, tp = o.takeProfit,
                openTimeMs = o.createdAt,
                extras = buildMap {
                    put("blk", o.block)
                    put("src", o.source.name)
                    put("md", o.mode.name)
                    put("set", o.setupId)
                    if (o.fundingAtEntry != 0.0) put("fr0", "%.5f".format(o.fundingAtEntry))
                    if (o.tpStage > 0) put("tps", o.tpStage.toString())
                    // R292 этап A моста AnalyticsSense: живые коды находок
                    // ордера ("of") + факты контура (ccl/cwr/chf/chw) — единый
                    // источник истины с UI, нулевое изменение поведения.
                    AnalyticsSense.orderFlags(o.id).takeIf { it.isNotEmpty() }
                        ?.let { put("of", it.joinToString("|")) }
                    val cc = AnalyticsSense.contourContext()
                    put("ccl", cc.closedLastHour.toString())
                    if (cc.closedLastHour > 0) put("cwr", "%.1f".format(cc.winRateLastHour))
                    AnalyticsSense.healthFails().takeIf { it > 0 }?.let { put("chf", it.toString()) }
                    AnalyticsSense.healthWarns().takeIf { it > 0 }?.let { put("chw", it.toString()) }
                })
        }
    }

    @Volatile private var trajPxCache: Pair<Long, Map<String, Double>> = 0L to emptyMap()

    /** Публичные lastPrice активных символов (кэш 30 с, вызов с фонового
     *  потока трекера — блокировка допустима). */
    private fun trajectoryPrices(symbols: List<String>): Map<String, Double> {
        val now = System.currentTimeMillis()
        trajPxCache.let { if (now - it.first < 30_000L) return it.second }
        val map = HashMap<String, Double>(symbols.size)
        symbols.forEach { sym ->
            kotlinx.coroutines.runBlocking {
                runCatching {
                    BybitApi("", "", BybitEnv.MAINNET).tickers("linear", sym)
                        .firstOrNull { it.symbol == sym }
                        ?.let { if (it.lastPrice > 0) map[sym] = it.lastPrice }
                }
            }
        }
        trajPxCache = now to map
        return map
    }

    companion object {
        /** Окно хранения ордеров (вытесненные сворачиваются в накопитель «Всего»). */
        const val MAX_ORDERS = 50

        // R388 «ФИНАЛЬНЫЙ ДЕМОНТАЖ»: константы переехали сюда из удалённого
        // scanner/TwoBlockEngine.kt — движок сканирования изъят целиком,
        // движок ордеров остаётся бухгалтерией активных/исторических ордеров.
        /** Лимит не исполнен 30 мин → снятие (НЕ тайм-стоп позиции). */
        const val B1_ENTRY_EXPIRY_MS = 30L * 60_000L
        /** R208 (RC+1): дедлайн лимита Б1 = min(годность сигнала, 3ч). */
        const val B1_ENTRY_VALID_CAP_MS = 3L * 3_600_000L
        /** Измеренный вердикт авто-входа Б3 (риск-гейт депозита, R360). */
        const val B3_AUTO_VERDICT = "R280: авто-вход Б3 выключен измеренным вердиктом — " +
            "поток разворотов убыточен при любой геометрии (прогон 45сут×20: 954 кандидата, " +
            "6 вариантов EV −0,31…−0,81%/сд); сигнал — для ручной работы, авто вернётся " +
            "после перепроектирования сетапа"

        // R121 (Д-2/Д-3): лестницы ТФ слежения за моделью по сигналу. До фикса
        // fallback {5,15,30} ?: 15 — после расширения R120 (60/240/720) слежение
        // шло по чужому ТФ; у Б1 провал модели §6.6 был жёстко по 1H.
        // R379: +15 в лестнице Б1 (R378 — дефолтный рабочий ТФ 15м): без него
        // слежение «провал модели» на 15м-сигналах падало в fallback 60 (1H).
        private val B2_B3_MODEL_TFS = listOf(5, 15, 30, 60, 240, 720)
        private val B1_MODEL_TFS = listOf(15, 60, 240, 720)
        // R284: рабочий ТФ модели Б4 — стоп «закрытие 5m за экстремумом свипа»
        private val B4_MODEL_TFS = listOf(5)
        private fun tfCloseLabel(tfMin: Int): String = when (tfMin) {
            60 -> "1H"; 240 -> "4H"; 720 -> "12H"; else -> "${tfMin}m"
        }
        /** Период поллинга биржи по активным REAL-ордерам. */
        const val REAL_POLL_MS = 6_000L
        /** Троттлинг ретрая неразмещённых биржевых TP. */
        const val TP_RETRY_MS = 60_000L
        /** Период часового сторожа (дедлайны, правила по закрытым барам). */
        const val CLOCK_WATCHDOG_MS = 30_000L
        /** Период сверки связи SL/TP с биржей (восстановление пропавших). */
        const val EXCH_CHECK_MS = 300_000L
        /** TTL кэша klines в трекинге (правила 1H/15m). */
        const val KLINES_TTL_MS = 60_000L
        /** Минимальный интервал между переносами биржевого стопа (трал). */
        const val TRAIL_PUSH_MS = 45_000L
        // R212 (F8): мёртвая константа MAX_AUTO_PER_SCAN_PER_DIR удалена.
        // R284: ползунок scannerMaxAutoPerScan (R73) упразднён — параллелизм
        // единого контура считает CapitalDispatcher (K = DD-стоп / риск).
        /** R89 (В-6): буфер «проторговки» лимита paper-входа, % сквозь цену. */
        const val PAPER_FILL_THROUGH_PCT = 0.02
        /** R212 (F5): параметры теневого трала Б2 (арм/дистанция) — без исполнения. */
        const val SHADOW_TRAIL_ARM_PCT = 0.45
        const val SHADOW_TRAIL_DIST_PCT = 0.25

        /**
         * R89 (В-6): paper-фил лимитного входа только если цена ПРОШЛА СКВОЗЬ
         * лимит на [PAPER_FILL_THROUGH_PCT]% (лонг: last ≤ limit − буфер;
         * шорт: last ≥ limit + буфер). До фикса фил давался ровно по касанию
         * lastPrice — без очереди/спреда/проскальзывания, что завышало
         * точность paper-исполнения относительно реальной биржи.
         */
        fun paperEntryFillable(isLong: Boolean, price: Double, limit: Double): Boolean {
            if (limit <= 0 || price <= 0) return false
            val buf = limit * PAPER_FILL_THROUGH_PCT / 100.0
            return if (isLong) price <= limit - buf else price >= limit + buf
        }

        // R368: буфер рыночности — доктринальная константа единого закона SIM-исполнения
        const val PAPER_FILL_MARKETABLE_PCT = SimFillModel.MARKETABLE_BUFFER_PCT

        /**
         * R296: биржевой паритет ЦЕНЫ фила. Отдыхающий лимит, проторгованный
         * фитилём, исполняется ПО ЛИМИТУ (мейкер). Лимит, РЫНОЧНЫЙ с рождения
         * или проколотый гэпом (цена ушла за [PAPER_FILL_MARKETABLE_PCT]),
         * биржа исполняет по лучшей доступной — ТЕКУЩЕЙ — цене, а не по
         * лимиту. Инцидент JASMY 04.10: paper записал вход 0.003851 при
         * рынке 0.005335 — фантомные −38% с рождения; биржа дала бы ~0.0053.
         * Для нормальной проторговки отличие от старого поведения ≤ буфера.
         */
        fun paperFillPrice(isLong: Boolean, price: Double, limit: Double): Double =
            SimFillModel.limitFill(isLong, limit, price).price   // R368: единый закон

        /** R300 «СТЕНА»: префикс ТЕХНИЧЕСКОГО закрытия — премиса входа была
         *  мертва, позиция не имела права жить. RouterCore исключает такие
         *  исходы из ячеек опыта и ML-выборки (нет честной сделки — нет
         *  опыта), но нетто идёт в дневной PnL диспетчера. */
        const val TECH_NOTE_PREFIX = "TECH:"

        /** R300: гэп премисы — фил дальше этого от лимита = вход НЕ там,
         *  где рождался план. 2× порога рыночности лимита (R296): между 0.5%
         *  и 1.0% фил ещё «свежий рыночный» (тик рождения Б4), за 1.0% —
         *  протухший уровень. Инцидент 05.10: гэп 31.7% (убит с запасом ×30);
         *  честные филы Б4: 0% (отдыхающий лимит) или 0.05–0.5% (тик рождения). */
        const val PREMISE_MAX_GAP_PCT = 1.0

        /** R300: минимальный RR от ФАКТА фила до TP1. Ниже — даже идеальный
         *  исход не окупает риск: позиция рождена мёртвой. Честный план Б4
         *  (стоп ≥ 0.5×ATR5м, TP1 0.6%): RR ≈ 2–4. */
        const val PREMISE_MIN_RR = 1.0

        /**
         * R300 «СТЕНА»: ГЕЙТ ПРЕМИСЫ НА ФИЛЕ (урок 4 «мёртвых» ордеров 05.10:
         * план строился от УРОВНЯ, исполнение прошло по рынку в 31.7% от него,
         * стоп оказался в 0.024% от фила — позиция родилась мёртвой, и никто
         * в контуре этого не заметил; заметил оператор глазами).
         *
         * ФАКТ исполнения против ПЛАНА, две ноги:
         *  1) ГЭП ПРЕМИСЫ: |фил − лимит|/лимит > [PREMISE_MAX_GAP_PCT]% —
         *     вход случился не там, где рождался план (уровень протух);
         *  2) ЭКОНОМИКА: RR от фила до TP1 = |TP1−фил| / (|фил−стоп| + комиссии
         *     круга) < [PREMISE_MIN_RR] — риск не окупается даже идеальным TP1.
         *
         * Гейт чистый: нет данных (нет лимита/TP1/стопа) — не судим (null).
         * Возвращает текст причины или null, если премиса цела.
         */
        /** R362 «ЗАЗОР РОЖДЕНИЯ»: лимит входа, рыночный уже в момент
         *  выставления (цена прошла сквозь уровень до ордера) — план от
         *  протухшего уровня. Журнал 07.12: 36 SIM-филов таких лимитов,
         *  медианный гэп 7.84% (макс 32.87%), каждый убит R300 на филе —
         *  −42.14 USDT фейкового убытка за час. Порог — буфер тик-пути
         *  paperEntryFillable: чуть точнее касания лимит ещё «ждёт ретеста»,
         *  дальше он исполнился бы немедленно по рынку = вход не там, где
         *  рождался план (стоп/RR посчитаны от лимита). null — лимит честен. */
        fun birthGapReject(isLong: Boolean, price: Double, limit: Double): String? {
            if (price <= 0 || limit <= 0) return null
            if (!paperEntryFillable(isLong, price, limit)) return null
            val gapPct = kotlin.math.abs(price - limit) / limit * 100.0
            return "протухший уровень (R362): лимит $limit уже рыночен при рождении " +
                "(цена $price, зазор ${"%.2f".format(gapPct)}%) — вход отклонён"
        }

        fun premiseGateReject(isLong: Boolean, fillPx: Double, limitPx: Double,
                              stopLoss: Double, tp1: Double?,
                              makerFee: Double, takerFee: Double): String? {
            if (fillPx <= 0 || stopLoss <= 0) return null
            if (limitPx > 0) {
                val gapPct = kotlin.math.abs(fillPx - limitPx) / limitPx * 100.0
                if (gapPct > PREMISE_MAX_GAP_PCT)
                    return "гэп премисы ${"%.2f".format(gapPct)}% > ${PREMISE_MAX_GAP_PCT}% " +
                        "(фил ${fillPx} vs лимит ${limitPx})"
            }
            val tp1v = tp1 ?: return null
            if (tp1v <= 0) return null
            val reward = kotlin.math.abs(tp1v - fillPx)
            val risk = kotlin.math.abs(fillPx - stopLoss)
            if (reward <= 0 || risk <= 0)
                return "сломанная геометрия от фила (фил $fillPx, стоп $stopLoss, TP1 $tp1v)"
            val feesRt = fillPx * (makerFee + takerFee)
            val rr = reward / (risk + feesRt)
            if (rr < PREMISE_MIN_RR)
                return "RR от фила ${"%.2f".format(rr)} < ${PREMISE_MIN_RR} " +
                    "(риск ${"%.3f".format(risk / fillPx * 100)}% + комиссии, " +
                    "награда ${"%.3f".format(reward / fillPx * 100)}%)"
            return null
        }

        /**
         * А2 (аудит v4.86): слом МОДЕЛЬНОГО стопа Б3 по mark price поллинга.
         * Чистый предикат ветки checkRealOrder (тест-шов paper/real-parity):
         * модельный стоп исполняется только до TP1 (после — позиция защищена
         * безубытком/тралом). R117: страховочный биржевой стоп удалён.
         */
        fun b3ModelStopHit(o: ScannerOrder, price: Double): Boolean =
            o.isB3 && o.stopLoss > 0 && o.tpStage == 0 && price > 0 &&
                (if (o.isLong) price <= o.stopLoss else price >= o.stopLoss)

        /**
         * А3 (аудит v4.86): цена вооружения трала S1 — +0.3% от входа по ходу
         * позиции (ScannerRisk.S1_TRAIL_ARM_PCT, §7.4). Чистая функция —
         * тест-шов границы армирования REAL-ветки (в paper — ladderTick).
         */
        fun s1TrailArmPrice(isLong: Boolean, entryPrice: Double): Double =
            entryPrice * (1.0 + (if (isLong) 1.0 else -1.0) *
                ScannerRisk.S1_TRAIL_ARM_PCT / 100.0)

        /** R281: цена вооружения трала ИГНИЦИИ — +0.25% от входа по ходу позиции. */
        fun ignitionTrailArmPrice(isLong: Boolean, entryPrice: Double): Double =
            entryPrice * (1.0 + (if (isLong) 1.0 else -1.0) *
                ScannerRisk.IGNITION_TRAIL_ARM_PCT / 100.0)


        @Volatile
        private var instance: ScannerOrderEngine? = null

        /** R291: доступ к уже созданному движку БЕЗ создания — трекер
         *  траекторий не должен инициировать контур сканера. */
        fun peek(): ScannerOrderEngine? = instance

        fun get(context: Context): ScannerOrderEngine =
            instance ?: synchronized(this) {
                instance ?: ScannerOrderEngine(context.applicationContext)
                    .also {
                        instance = it
                        // R291 «ТЕЛЕМЕТРИЯ ТРАЕКТОРИЙ»: read-only витрина
                        // активных ордеров контура (нулевые полномочия).
                        TrajectoryTracker.registerProvider("CONTOUR") {
                            peek()?.trajectorySamples().orEmpty()
                        }
                        // R292, мост AnalyticsSense: адаптер подключает мост
                        // к живым данным контура (мост сам ничего не ищет).
                        AnalyticsSense.wire(
                            liveFindings = {
                                peek()?.let { e ->
                                    OrderEffectAnalyzer.liveHealth(
                                        e.orders.value, System.currentTimeMillis())
                                }.orEmpty()
                            },
                            contourContext = {
                                val e = peek()
                                if (e == null) AnalyticsSense.ContourContext(0, 0, 0.0)
                                else {
                                    val now = System.currentTimeMillis()
                                    val all = e.orders.value
                                    val closedH = all.filter {
                                        !it.isActive && it.entryFilled &&
                                            now - it.closedAt <= 3_600_000L }
                                    val winsH = closedH.count { it.netPnl > 0.005 }
                                    AnalyticsSense.ContourContext(
                                        activeOrders = all.count { it.isActive },
                                        closedLastHour = closedH.size,
                                        winRateLastHour = if (closedH.isNotEmpty())
                                            winsH * 100.0 / closedH.size else 0.0)
                                }
                            },
                            verdicts = {
                                peek()?.let { e ->
                                    OrderEffectAnalyzer.perBlockStats(e.orders.value)
                                        .associate { it.block to it.verdict }
                                }.orEmpty()
                            },
                            // R294-Б (этап C): структурированный замер
                            // результативности блоков — корм жюри R293
                            // и панели оператора
                            blockPerf = {
                                peek()?.let { e ->
                                    OrderEffectAnalyzer.perBlockStats(e.orders.value)
                                        .associate {
                                            it.block to AnalyticsSense.BlockPerf(
                                                deals = it.closed,
                                                expectancyUsdt = it.expectancyUsdt,
                                                profitFactor = it.profitFactor,
                                                winRatePct = it.winRatePct)
                                        }
                                }.orEmpty()
                            },
                        )
                        TrajectoryTracker.attach(context)
                    }
            }
    }
}