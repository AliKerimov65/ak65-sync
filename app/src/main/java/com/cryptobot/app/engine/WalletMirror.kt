package com.cryptobot.app.engine

import android.content.Context
import com.cryptobot.app.bybit.BybitApi
import com.cryptobot.app.data.Prefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * R290 «ВИТРИНА»: ЕДИНОЕ ЗЕРКАЛО КОШЕЛЬКА — один read-only снимок аккаунта
 * для витрины AlgoTrading, дайджеста Криптогуру (R289) и (с R294)
 * маршрутизатора. До R290 кошелёк читали три подсистемы раздельно
 * (IHG-зеркало 60с, АЦТА, контур по требованию) — три каденса, три точки
 * отказа и рассинхрон чисел между вкладками.
 *
 * Первичный источник — зеркало портфеля IHG (R149): оно уже опрашивает
 * Bybit каждые 60с и несёт полный снимок (эквити/свободно/маржа/позиции).
 * Доступ — только через peek(): зеркало витрины НИКОГДА не создаёт менеджер
 * IHG из чужой вкладки. Свой сетевой опрос включается лишь когда первичный
 * источник протух (флот остановлен) — двойной нагрузки на API нет
 * по построению. Выбор источника — чистые функции [chooseFresh] /
 * [needSelfPoll] (юнит-тесты R290).
 */
object WalletMirror {

    /** Снимок старше этого возраста считается протухшим. */
    const val FRESH_MS = 180_000L
    private const val SELF_POLL_MS = 60_000L
    private const val TICK_MS = 15_000L

    data class Snap(
        val equity: Double,        // эквити аккаунта, USDT (с uPnL)
        val available: Double,     // свободная маржа, USDT (0 — источник не несёт)
        val marginUsed: Double,    // задействованная маржа, USDT
        val posN: Int,             // число открытых позиций (0 — источник не несёт)
        val tsMs: Long,            // метка замера
        val source: String) {      // откуда снимок (для подписи в витрине)
        val marginUsedPct: Double
            get() = if (equity > 0) marginUsed / equity * 100.0 else 0.0

        fun isFresh(nowMs: Long): Boolean = tsMs > 0 && (nowMs - tsMs) in 0..FRESH_MS
    }

    /** Чистое ядро: первичный снимок принимаем только живым, иначе null. */
    internal fun chooseFresh(primary: Snap?, nowMs: Long): Snap? =
        primary?.takeIf { it.isFresh(nowMs) }

    /** Чистое ядро: свой опрос нужен, только когда первичного живого нет
     *  и каденс собственного опроса выдержан. */
    internal fun needSelfPoll(primary: Snap?, lastSelfPollMs: Long, nowMs: Long): Boolean =
        chooseFresh(primary, nowMs) == null && nowMs - lastSelfPollMs >= SELF_POLL_MS

    private val _snap = MutableStateFlow<Snap?>(null)
    val snap: StateFlow<Snap?> = _snap

    private var job: kotlinx.coroutines.Job? = null
    @Volatile private var lastSelfPollMs = 0L

    @Synchronized
    fun attach(context: Context) {
        if (job?.isActive == true) return
        val appCtx = context.applicationContext
        val prefs = Prefs(appCtx)
        // стартовый снимок — последний известный замер из персиста (подписан)
        if (_snap.value == null && prefs.ihgWalletEquityUsdt > 0) {
            _snap.value = Snap(prefs.ihgWalletEquityUsdt, 0.0, 0.0, 0,
                prefs.ihgWalletEquityMs, "последний замер")
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        // R384: прямой опрос кошелька — контур «Кошелёк · Зеркало»
        job = scope.launch(com.cryptobot.app.data.TrafficMeter.asElement(
            com.cryptobot.app.data.TrafficMeter.WALLET)) {
            while (isActive) {
                val now = System.currentTimeMillis()
                val primary = runCatching {
                    IhgBotManager.peek()?.simPortfolio?.value?.let { sp ->
                        if (sp.tsMs > 0) Snap(sp.equity, sp.available, sp.marginUsed,
                            sp.positions.size, sp.tsMs, "зеркало IHG") else null
                    }
                }.getOrNull()
                val fresh = chooseFresh(primary, now)
                when {
                    fresh != null -> _snap.value = fresh
                    prefs.apiKey.isNotBlank() && needSelfPoll(primary, lastSelfPollMs, now) -> {
                        lastSelfPollMs = now
                        val eq = runCatching {
                            BybitApi(prefs.apiKey, prefs.apiSecret, prefs.environment)
                                .walletBalanceUsdt()
                        }.getOrDefault(0.0)
                        if (eq > 0) _snap.value = Snap(eq, 0.0, 0.0, 0,
                            System.currentTimeMillis(), "прямой опрос")
                    }
                }
                delay(TICK_MS)
            }
        }
    }
}
