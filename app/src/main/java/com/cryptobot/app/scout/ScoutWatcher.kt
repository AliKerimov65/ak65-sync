package com.cryptobot.app.scout

import android.content.Context
import com.cryptobot.app.bybit.BybitApi
import com.cryptobot.app.bybit.BybitEnv
import com.cryptobot.app.data.Prefs
import com.cryptobot.app.data.PrefsAndroid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * R96 «Оценка монеты — независимое наблюдение»: фоновый цикл уровня
 * ПРИЛОЖЕНИЯ (запуск из CryptoBotApp; ручной прогон [runSweep] — из раздела
 * «Оценка монеты» во вкладке Bybit). С периодичностью из настроек оценивает
 * watchlist пользователя + топ-N по обороту 24 ч полным ядром R92
 * (рейтинг CRS, вердикт, план, сайзинг от ФАКТИЧЕСКОГО портфеля,
 * эмпирические вероятности). При пойманной точке входа (вердикт ENTER_NOW +
 * рейтинг + валидный сайзинг) — алерт в карточку раздела и пуш-уведомление
 * с рекомендациями: сторона/вход/стоп/тейки/размер/плечо/время отработки.
 * Наблюдательная функция: торговых действий не выполняет.
 */
object ScoutWatcher {

    /** Идёт проход прямо сейчас (кнопка «Оценка…»). */
    val isRunning = MutableStateFlow(false)
    /** Метка завершения последнего прохода (0 — ещё не было). */
    val lastSweepAt = MutableStateFlow(0L)
    /** Ошибка последнего прохода (null — проход чистый). */
    val lastError = MutableStateFlow<String?>(null)
    /** Фаза текущего прохода для индикатора (null — проход не идёт). */
    val sweepPhase = MutableStateFlow<String?>(null)
    /** Статусы монет под наблюдением после последнего прохода. */
    val statuses = MutableStateFlow<List<WatchState>>(emptyList())
    /** Алерты пойманных точек входа (новые сверху, максимум MAX_ALERTS). */
    val alerts = MutableStateFlow<List<EntryAlert>>(emptyList())

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile private var loopStarted = false
    @Volatile private var sweeping = false
    @Volatile private var restored = false

    /** Потолок кандидатов за проход (watchlist + топ-N) — бережём сеть и батарею. */
    const val MAX_CANDIDATES = 12

    /**
     * Запуск фонового цикла (идемпотентно). Период, watchlist, топ-N и порог
     * рейтинга читаются из Prefs на каждом тике — изменения настроек
     * подхватываются без перезапуска.
     */
    @Synchronized
    fun ensureLoop(context: Context) {
        if (loopStarted) return
        loopStarted = true
        val app = context.applicationContext
        // R384: проходы скаута — трафик контура «Скаут»
        scope.launch(com.cryptobot.app.data.TrafficMeter.asElement(
            com.cryptobot.app.data.TrafficMeter.SCOUT)) {
            val prefs = PrefsAndroid.from(app)
            restore(prefs)
            var lastRun = 0L
            while (true) {
                val now = System.currentTimeMillis()
                val intervalMs = prefs.scoutWatchIntervalMin.toLong()
                    .coerceIn(1, 24 * 60) * 60_000L
                if (prefs.scoutWatchEnabled && prefs.apiKey.isNotBlank() &&
                    now - lastRun >= intervalMs && !sweeping) {
                    runSweep(app)
                    lastRun = System.currentTimeMillis()
                }
                delay(20_000)
            }
        }
    }

    /** Восстановление алертов и статусов из Prefs (переживают перезапуск). */
    @Synchronized
    private fun restore(prefs: Prefs) {
        if (restored) return
        restored = true
        runCatching {
            val a = ScoutAlerts.alertsFromJson(prefs.scoutWatchAlertsJson)
            if (a.isNotEmpty()) alerts.value = a
            val st = ScoutAlerts.statesFromJson(prefs.scoutWatchStatesJson)
            if (st.isNotEmpty()) statuses.value = st
        }
    }

    /** Скрыть алерт (пользователь разобрался) — с персистентностью. */
    fun dismissAlert(context: Context, id: String) {
        alerts.value = alerts.value.filter { it.id != id }
        PrefsAndroid.from(context.applicationContext).scoutWatchAlertsJson =
            ScoutAlerts.alertsToJson(alerts.value)
    }

    /** Очистить все алерты. */
    fun clearAlerts(context: Context) {
        alerts.value = emptyList()
        PrefsAndroid.from(context.applicationContext).scoutWatchAlertsJson = ""
    }

    /**
     * Один проход наблюдения: кандидаты = watchlist + топ-N по обороту;
     * каждая монета — полная оценка ScoutAdvisor (сайзинг от живого
     * портфеля); решения об алертах — ScoutAlerts.decide (дедуп внутри).
     * Потокобезопасно: повторный вход во время прохода пропускается.
     */
    suspend fun runSweep(context: Context) {
        if (sweeping) return
        sweeping = true
        isRunning.value = true
        lastError.value = null
        val app = context.applicationContext
        val prefs = PrefsAndroid.from(app)
        try {
            if (prefs.apiKey.isBlank()) {
                lastError.value = "API-ключи не заданы — наблюдение невозможно"
                return
            }
            val testnet = prefs.environment == BybitEnv.TESTNET
            val api = BybitApi(prefs.apiKey, prefs.apiSecret, prefs.environment)
            val advisor = ScoutAdvisor(api, testnet)
            sweepPhase.value = "Тикеры Bybit…"
            val tickers = api.tickers("linear")
            val top = tickers.sortedByDescending { it.turnover24h }
                .take(prefs.scoutWatchTopN.coerceIn(0, 20)).map { it.symbol }
            val wl = prefs.scoutWatchlist.split(",", ";", " ")
                .map { it.trim().uppercase() }.filter { it.isNotEmpty() }
            val listed = tickers.mapTo(HashSet()) { it.symbol }
            val candidates = (wl + top).distinct().filter { it in listed }
                .take(MAX_CANDIDATES)
            if (candidates.isEmpty()) {
                lastError.value = "Некого оценивать: watchlist пуст и топ по обороту не собран"
                return
            }
            val prev = statuses.value.associateBy { it.symbol }
            val next = mutableListOf<WatchState>()
            val now = System.currentTimeMillis()
            candidates.forEach { sym ->
                sweepPhase.value = "Оценка $sym (${next.size + 1}/${candidates.size})…"
                runCatching { advisor.evaluate(sym, prefs.scoutWatchRiskPct) }
                    .onSuccess { rep ->
                        val st = prev[sym]
                        val alert = ScoutAlerts.decide(rep, st,
                            prefs.scoutWatchMinRating, System.currentTimeMillis())
                        if (alert != null) {
                            alerts.value = (listOf(alert) + alerts.value)
                                .take(ScoutAlerts.MAX_ALERTS)
                            ScoutPush.notify(app, alert)
                            next += WatchState(sym, rep.verdict.name, rep.direction,
                                rep.rating, alert.atMs, alert.atMs, rep.direction)
                        } else {
                            next += WatchState(sym, rep.verdict.name, rep.direction,
                                rep.rating, System.currentTimeMillis(),
                                st?.lastAlertAt ?: 0L, st?.lastAlertDir ?: 0)
                        }
                    }
                    .onFailure { e ->
                        val st = prev[sym]
                        next += WatchState(sym, st?.verdict ?: "", st?.direction ?: 0,
                            st?.rating ?: 0, System.currentTimeMillis(),
                            st?.lastAlertAt ?: 0L, st?.lastAlertDir ?: 0,
                            error = e.message ?: "ошибка оценки")
                    }
            }
            statuses.value = next
            prefs.scoutWatchAlertsJson = ScoutAlerts.alertsToJson(alerts.value)
            prefs.scoutWatchStatesJson = ScoutAlerts.statesToJson(next)
            lastSweepAt.value = System.currentTimeMillis()
        } catch (e: Exception) {
            lastError.value = e.message ?: "ошибка прохода наблюдения"
        } finally {
            sweeping = false
            isRunning.value = false
            sweepPhase.value = null
        }
    }
}
