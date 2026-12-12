package com.cryptobot.app.bybit

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Публичный WebSocket-поток Bybit v5 для живых цен.
 * Канал: tickers.{symbol} на wss://stream.bybit.com/v5/public/linear
 *
 * Хранит последнюю цену каждого подписанного символа в памяти и
 * публикует обновления в StateFlow — UI перерисовывается мгновенно,
 * без опроса REST. Соединение автоматически переподключается.
 */
object LivePriceFeed {

    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // WS держит соединение открытым
        .build()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var ws: WebSocket? = null
    private val subscriptions = ConcurrentHashMap.newKeySet<String>()

    /** R386 «ДИЕТА WS»: подписки по владельцам — контур декларирует, какие
     *  символы ему нужны СЕЙЧАС; лента держит поток только пока символ нужен
     *  хотя бы одному владельцу (или ручной subscribe() из UI/движков). */
    private val wantedByOwner = ConcurrentHashMap<String, Set<String>>()
    private val manualSubs = ConcurrentHashMap.newKeySet<String>()

    /** symbol -> lastPrice (StateFlow для реактивного UI). */
    private val flows = ConcurrentHashMap<String, MutableStateFlow<Double>>()

    /** Время последнего тика по символу (для индикатора «живости»). */
    private val lastTickAt = ConcurrentHashMap<String, Long>()

    /** symbol -> последний лучший бид (для спреда). */
    private val bestBid = ConcurrentHashMap<String, Double>()
    /** symbol -> последний лучший аск (для спреда). */
    private val bestAsk = ConcurrentHashMap<String, Double>()

    /** Слушатели живых тиков (движки торговли) — v3.0: цена идёт в алгоритм мгновенно. */
    fun interface TickListener {
        fun onTick(symbol: String, price: Double, bid: Double, ask: Double)
    }
    private val listeners = ConcurrentHashMap<String, CopyOnWriteArrayList<TickListener>>()

    fun addTickListener(symbol: String, listener: TickListener) {
        listeners.getOrPut(symbol.uppercase()) { CopyOnWriteArrayList() }.add(listener)
    }

    fun removeTickListener(symbol: String, listener: TickListener) {
        listeners[symbol.uppercase()]?.remove(listener)
    }

    /** Текущий спред лучшей пары bid/ask в % (0 — данных пока нет). */
    fun spreadPct(symbol: String): Double {
        val sym = symbol.uppercase()
        val b = bestBid[sym] ?: return 0.0
        val a = bestAsk[sym] ?: return 0.0
        val mid = (a + b) / 2
        return if (mid > 0 && a >= b) (a - b) / mid * 100 else 0.0
    }

    @Volatile
    var connected: Boolean = false
        private set

    /** Текущая среда потока (по умолчанию реальный рынок — самые точные цены). */
    @Volatile
    private var env: BybitEnv = BybitEnv.MAINNET

    /** R416 «РЫНОК ВСЕГДА MAINNET»: публичный поток цен — ТОЛЬКО mainnet.
     *  Лента demo/testnet тонкая: последняя сделка может висеть минутами
     *  (инцидент 12.12: BTC замёрз на 48 087 при реальных 48 198). Торговая
     *  среда (ключи/ордера) переключается отдельно, рынок — никогда. */
    @Synchronized
    fun setEnvironment(newEnv: BybitEnv) {
        if (BybitEnv.MAINNET == env) return
        env = BybitEnv.MAINNET
        runCatching { ws?.close(1000, "env switch") }
        ws = null
        connected = false
        if (subscriptions.isNotEmpty()) connect()
    }

    /** Подписаться на живую цену символа. Возвращает StateFlow с ценой (0.0 = пока нет данных). */
    fun subscribe(symbol: String): StateFlow<Double> {
        val sym = symbol.uppercase()
        val flow = flows.getOrPut(sym) { MutableStateFlow(0.0) }
        if (manualSubs.add(sym)) reconcileSubscriptions()
        return flow
    }

    /**
     * R386 «ДИЕТА WS»: владелец объявляет полный набор нужных ему символов —
     * лента сама доводит подписки до объединения наборов всех владельцев и
     * ручных subscribe(): лишние символы отписываются (батчами по 10),
     * недостающие подписываются. Повтор с тем же набором — без сети.
     */
    fun setWanted(owner: String, symbols: Set<String>) {
        val syms = symbols.map { it.uppercase() }.toSet()
        if (wantedByOwner[owner] == syms) return
        wantedByOwner[owner] = syms
        reconcileSubscriptions()
    }

    @Synchronized
    private fun reconcileSubscriptions() {
        val target = HashSet<String>(manualSubs)
        wantedByOwner.values.forEach { target += it }
        val toRemove = subscriptions - target
        if (toRemove.isNotEmpty()) {
            subscriptions.removeAll(toRemove)
            toRemove.chunked(10).forEach { chunk ->
                val args = chunk.joinToString(",") { "\"tickers.$it\"" }
                send("""{"op":"unsubscribe","args":[$args]}""")
            }
        }
        val toAdd = target - subscriptions
        if (toAdd.isNotEmpty()) {
            ensureConnected()
            subscriptions += toAdd
            toAdd.chunked(10).forEach { chunk ->
                val args = chunk.joinToString(",") { "\"tickers.$it\"" }
                send("""{"op":"subscribe","args":[$args]}""")
            }
        }
    }

    /**
     * R108 (Н-2): пакетная подписка батчами (норма Bybit WS). R386: реализована
     * через [setWanted] владельца "__batch__" — снятие тоже централизовано.
     */
    fun subscribeAll(symbols: Collection<String>) = setWanted("__batch__", symbols.toSet())

    /**
     * R108 (Н-1): свежая стрим-цена символа (тик не старше [maxAgeMs]);
     * 0.0 — стрима нет или тик устарел (вызывающий падает на REST-снимок).
     */
    fun priceIfFresh(symbol: String, maxAgeMs: Long = 120_000L): Double {
        val sym = symbol.uppercase()
        val p = flows[sym]?.value ?: return 0.0
        val at = lastTickAt[sym] ?: return 0.0
        return if (p > 0 && System.currentTimeMillis() - at <= maxAgeMs) p else 0.0
    }

    fun unsubscribe(symbol: String) {
        manualSubs.remove(symbol.uppercase())
        reconcileSubscriptions()
    }

    fun lastTickMillis(symbol: String): Long = lastTickAt[symbol.uppercase()] ?: 0L

    private fun ensureConnected() {
        if (ws != null && connected) return
        connect()
    }

    private fun connect() {
        val request = Request.Builder().url(env.wsPublicLinearUrl).build()
        ws = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                connected = true
                // Переподписываем все активные символы после (пере)подключения
                subscriptions.forEach { sendSubscribe(it) }
                startPing()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                // R384 «УЧЁТ ТРАФИКА»: входящий фрейм ленты цен
                com.cryptobot.app.data.TrafficMeter.record(
                    com.cryptobot.app.data.TrafficMeter.WS, 0L,
                    text.toByteArray(Charsets.UTF_8).size.toLong())
                handleMessage(text)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                connected = false
                scheduleReconnect()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                connected = false
                scheduleReconnect()
            }
        })
    }

    private fun sendSubscribe(symbol: String) {
        send("""{"op":"subscribe","args":["tickers.$symbol"]}""")
    }

    private fun send(json: String) {
        // R384: исходящие фреймы (subscribe/unsubscribe/ping) — тоже трафик ленты
        com.cryptobot.app.data.TrafficMeter.record(
            com.cryptobot.app.data.TrafficMeter.WS,
            json.toByteArray(Charsets.UTF_8).size.toLong(), 0L)
        runCatching { ws?.send(json) }
    }

    private fun handleMessage(text: String) {
        runCatching {
            val json = JSONObject(text)
            val topic = json.optString("topic", "")
            if (!topic.startsWith("tickers.")) return
            val symbol = topic.removePrefix("tickers.")
            val data = json.optJSONObject("data") ?: return
            // v5 tickers: lastPrice присутствует в snapshot и delta
            val price = data.optString("lastPrice", "").toDoubleOrNull() ?: return
            if (price <= 0) return
            // Дедупликация тиков: тот же символ в окне 1 с с той же ценой — дубль дельты
            val now = System.currentTimeMillis()
            val prevAt = lastTickAt[symbol] ?: 0L
            val prevPrice = flows[symbol]?.value ?: 0.0
            if (now - prevAt < 1_000L && price == prevPrice) return
            flows.getOrPut(symbol) { MutableStateFlow(0.0) }.value = price
            lastTickAt[symbol] = now
            // Лучшие bid/ask — спред для экономики сделки (могут отсутствовать в delta)
            data.optString("bid1Price", "").toDoubleOrNull()?.takeIf { it > 0 }?.let { bestBid[symbol] = it }
            data.optString("ask1Price", "").toDoubleOrNull()?.takeIf { it > 0 }?.let { bestAsk[symbol] = it }
            // v3.0: мгновенная доставка тика в движки (решения за доли секунды, не за 3 секунды REST)
            val bid = bestBid[symbol] ?: 0.0
            val ask = bestAsk[symbol] ?: 0.0
            listeners[symbol]?.forEach { l -> runCatching { l.onTick(symbol, price, bid, ask) } }
        }
    }

    private fun startPing() {
        scope.launch {
            while (isActive && connected) {
                send("""{"op":"ping"}""")
                delay(20_000)
            }
        }
    }

    /** Счётчик неудачных переподключений — экспоненциальный backoff. */
    private val reconnectAttempts = AtomicInteger(0)

    /** Защита от параллельных reconnect-джоб при повторных onFailure/onClosed. */
    private val reconnectScheduled = AtomicBoolean(false)

    /** Экспоненциальный backoff переподключения: 3с → 6с → 12с → … → макс 60с. */
    private fun scheduleReconnect() {
        if (subscriptions.isEmpty()) return
        if (!reconnectScheduled.compareAndSet(false, true)) return
        val attempt = reconnectAttempts.getAndIncrement()
        val delayMs = (3_000L shl attempt).coerceAtMost(60_000L)
        scope.launch {
            delay(delayMs)
            reconnectScheduled.set(false)
            if (subscriptions.isNotEmpty() && !connected) connect()
        }
    }

    fun shutdown() {
        subscriptions.clear()
        ws?.close(1000, "shutdown")
        ws = null
        connected = false
    }
}
