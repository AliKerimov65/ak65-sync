package com.cryptobot.app.bybit

import com.cryptobot.app.data.Candle
import com.cryptobot.app.data.PositionInfo
import com.cryptobot.app.data.Prefs
import com.cryptobot.app.data.Side
import com.cryptobot.app.data.Ticker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Bybit передаёт числа строками; NaN/Infinity не являются допустимыми рыночными данными. */
fun bybitFiniteDouble(raw: String): Double =
    raw.toDoubleOrNull()?.takeIf { it.isFinite() } ?: 0.0

/**
 * Классификатор ошибок Bybit v5 (P0-9): отделяет фатальные от временных,
 * чтобы движки не спамили ретраями при битом ключе и отдыхали при rate-limit.
 */
object ErrorClassifier {
    enum class Kind { FATAL_AUTH, RATE_LIMIT, PARAM, POSITION_MODE, NETWORK, OTHER }

    /** Столько фатальных ошибок подряд размыкает circuit breaker. */
    const val FATAL_CIRCUIT_THRESHOLD = 3

    /** Экспоненциальный backoff при rate-limit: 1с / 3с / 9с / 27с (макс 4 повтора). */
    val RATE_LIMIT_BACKOFF_MS = longArrayOf(1_000L, 3_000L, 9_000L, 27_000L)

    fun classify(e: BybitApi.ApiException): Kind = when {
        // 10003 API key invalid, 10004 sign error, 10005 permission denied, 33004 (UTA) auth
        e.retCode == 10003 || e.retCode == 10004 || e.retCode == 10005 || e.retCode == 33004 ->
            Kind.FATAL_AUTH
        e.retCode == 10006 || e.retCode == 10016 -> Kind.RATE_LIMIT
        e.retCode == 10001 && (e.message ?: "").contains("position idx", ignoreCase = true) ->
            Kind.POSITION_MODE
        e.retCode == 10001 -> Kind.PARAM
        e.retCode <= 0 -> Kind.NETWORK
        else -> Kind.OTHER
    }

    fun isFatal(e: BybitApi.ApiException): Boolean = classify(e) == Kind.FATAL_AUTH
}

/**
 * Клиент Bybit API v5.
 * Документация: https://bybit-exchange.github.io/docs/v5/intro
 *
 * Подпись: HMAC_SHA256(secret, timestamp + apiKey + recvWindow + payload),
 * payload = queryString (GET) или jsonBody (POST).
 * Заголовки: X-BAPI-API-KEY, X-BAPI-TIMESTAMP, X-BAPI-SIGN, X-BAPI-RECV-WINDOW.
 */
class BybitApi(
    private val apiKey: String,
    private val apiSecret: String,
    private val env: BybitEnv = BybitEnv.TESTNET,
) {
    /** Совместимость со старыми вызовами: testnet=true/false -> TESTNET/MAINNET. */
    constructor(apiKey: String, apiSecret: String, testnet: Boolean) :
        this(apiKey, apiSecret, if (testnet) BybitEnv.TESTNET else BybitEnv.MAINNET)

    private val baseUrl = env.restUrl
    private val recvWindow = "10000"

    /** Смещение часов устройства относительно сервера Bybit (защита от ошибок timestamp/recv_window). */
    @Volatile
    private var serverOffsetMs: Long? = null

    // R315-F: часы телефона ПЛЫВУТ (кейс журнала 08.10: retCode 10002 при
    // сдвиге ~12 с) — офсет пересинхронизируется по TTL и сбрасывается при
    // любом отказе 10002, следующий вызов подтянет время заново
    @Volatile
    private var serverTimeSyncedAtMs: Long = 0L

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .addInterceptor { chain ->
            // Стандартный UA OkHttp ("okhttp/x.y.z") режется WAF/DPI-фильтрами —
            // отдаём осмысленный UA и желаемый формат ответа.
            chain.proceed(
                chain.request().newBuilder()
                    .header("User-Agent", "CryptoBot/1.5 (Android; Bybit-v5)")
                    .header("Accept", "application/json")
                    .build()
            )
        }
        .build()

    class ApiException(val retCode: Int, message: String) : Exception(
        if (retCode > 0) "Bybit retCode=$retCode: $message" else message
    )

    /** Колбэк фатального события API (P0-9) — движки переводят в halt + баннер UI. */
    fun interface FatalEventListener {
        fun onFatal(retCode: Int, message: String, circuitOpen: Boolean)
    }

    /** Circuit breaker P0-9: 3 фатальные ошибки подряд → вызовы отклоняются без сети. */
    private val fatalStreak = AtomicInteger(0)

    @Volatile
    var circuitOpen: Boolean = false
        private set

    /** Анти-спам по 10001: symbol → момент (мс), до которого ордера отклоняются локально. */
    private val paramRejectUntil = ConcurrentHashMap<String, Long>()

    private fun notifyFatal(retCode: Int, message: String) {
        runCatching { fatalEventListener?.onFatal(retCode, message, circuitOpen) }
    }

    /**
     * P0-9: единая обработка ошибок размещения ордеров (размещение/закрытие).
     * - 10003/10004/10005/33004 (ключ) — фатально: колбэк + счётчик; 3 подряд → circuit breaker;
     * - 10006/10016 (rate-limit) — экспоненциальный backoff 1/3/9/27 с, максимум 4 повтора;
     * - 10001 (параметр) — один рефреш instruments-info, затем отказ; повторные попытки по
     *   символу в течение 60 с отклоняются локально (без спама биржи);
     * - «position idx not match» пробрасывается как есть (обрабатывается flip-retry вызывающего).
     */
    private suspend fun <T> withOrderErrorControl(
        symbol: String,
        category: String = "linear",
        block: suspend () -> T,
    ): T {
        if (circuitOpen) throw ApiException(10003,
            "Circuit breaker: торговля остановлена после серии фатальных ошибок API — проверьте ключ")
        if (System.currentTimeMillis() < (paramRejectUntil[symbol] ?: 0L)) throw ApiException(10001,
            "Ордер по $symbol отклонён локально (анти-спам после 10001) — обновите правила инструмента")
        var attempt = 0
        while (true) {
            try {
                val r = block()
                fatalStreak.set(0)
                return r
            } catch (e: ApiException) {
                when (ErrorClassifier.classify(e)) {
                    ErrorClassifier.Kind.FATAL_AUTH -> {
                        val streak = fatalStreak.incrementAndGet()
                        if (streak >= ErrorClassifier.FATAL_CIRCUIT_THRESHOLD) circuitOpen = true
                        notifyFatal(e.retCode, e.message ?: "")
                        throw e
                    }
                    ErrorClassifier.Kind.RATE_LIMIT -> {
                        if (attempt >= ErrorClassifier.RATE_LIMIT_BACKOFF_MS.size) throw e
                        delay(ErrorClassifier.RATE_LIMIT_BACKOFF_MS[attempt])
                        attempt++
                    }
                    ErrorClassifier.Kind.PARAM -> {
                        // Один рефреш правил инструмента, затем отказ без спама
                        paramRejectUntil[symbol] = System.currentTimeMillis() + 60_000L
                        val refreshed = runCatching { instrumentRules(symbol, category) }.getOrNull()
                        if (refreshed != null) rulesInvalidationListeners.forEach { l ->
                            runCatching { l(symbol) }
                        }
                        throw e
                    }
                    else -> throw e
                }
            }
        }
    }

    private fun hmacSha256(data: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(apiSecret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(data.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    /** Подтягивает серверное время, чтобы подпись не упиралась в сбитые часы
     *  телефона. R315-F: не «один раз», а по TTL 6ч — часы устройства плывут. */
    private suspend fun ensureTimeSynced() {
        if (serverOffsetMs != null &&
            System.currentTimeMillis() - serverTimeSyncedAtMs < TIME_SYNC_TTL_MS) return
        runCatching {
            val st = serverTime()
            if (st > 0) {
                serverOffsetMs = st - System.currentTimeMillis()
                serverTimeSyncedAtMs = System.currentTimeMillis()
            }
        }
    }

    /** R315-F: отказ по метке времени — сброс офсета, ресинк на следующем вызове. */
    private fun noteTimestampRejected() {
        serverOffsetMs = null
        serverTimeSyncedAtMs = 0L
    }

    private fun nowMillis(): Long = System.currentTimeMillis() + (serverOffsetMs ?: 0L)

    private fun signedHeaders(payload: String): Map<String, String> {
        val timestamp = nowMillis().toString()
        val sign = hmacSha256(timestamp + apiKey + recvWindow + payload)
        return mapOf(
            "X-BAPI-API-KEY" to apiKey,
            "X-BAPI-TIMESTAMP" to timestamp,
            "X-BAPI-SIGN" to sign,
            "X-BAPI-RECV-WINDOW" to recvWindow,
        )
    }

    private suspend fun get(path: String, params: Map<String, String> = emptyMap(), signed: Boolean = false): JSONObject =
        withContext(Dispatchers.IO) {
            val query = params.entries.joinToString("&") { "${it.key}=${it.value}" }
            val url = if (query.isEmpty()) "$baseUrl$path" else "$baseUrl$path?$query"
            val rb = Request.Builder().url(url)
            if (signed) {
                ensureTimeSynced()
                signedHeaders(query).forEach { (k, v) -> rb.addHeader(k, v) }
            }
            val resp = client.newCall(rb.build()).execute()
            val body = resp.body?.string().orEmpty()
            // R384 «УЧЁТ ТРАФИКА»: объёмы распакованных JSON (gzip снят OkHttp) +
            // оценка запроса (URL + заголовки; подписанные — длиннее)
            com.cryptobot.app.data.TrafficMeter.record(
                up = url.toByteArray(Charsets.UTF_8).size + if (signed) 600L else 250L,
                down = body.toByteArray(Charsets.UTF_8).size.toLong())
            if (body.isBlank()) {
                // Сервер/фильтр вернул пустой ответ (типично при блокировке DPI/WAF/VPN)
                throw ApiException(-1, "HTTP ${resp.code}: пустой ответ от сервера — " +
                    "запрос, скорее всего, блокируется сетью (фильтр провайдера, VPN, антивирус)")
            }
            val json = runCatching { JSONObject(body) }.getOrElse {
                throw ApiException(-1, "HTTP ${resp.code}: не-JSON ответ: ${body.take(100)}")
            }
            val retCode = json.optInt("retCode", -1)
            // Показываем расширенную информацию отказа (retExtInfo) — там реальная причина 10001
            if (retCode != 0) {
                // R315-F: биржа отвергла метку времени — офсет устарел, ресинк
                if (retCode == 10002) noteTimestampRejected()
                var msg = json.optString("retMsg")
                val ext = json.optJSONObject("retExtInfo")?.toString()
                if (!ext.isNullOrEmpty() && ext != "{}") msg += " | $ext"
                throw ApiException(retCode, msg)
            }
            json.getJSONObject("result")
        }

    private suspend fun post(path: String, body: JSONObject): JSONObject =
        withContext(Dispatchers.IO) {
            val bodyStr = body.toString()
            val rb = Request.Builder()
                .url("$baseUrl$path")
                .post(bodyStr.toRequestBody("application/json".toMediaType()))
            ensureTimeSynced()
            signedHeaders(bodyStr).forEach { (k, v) -> rb.addHeader(k, v) }
            val resp = client.newCall(rb.build()).execute()
            val text = resp.body?.string().orEmpty()
            // R384 «УЧЁТ ТРАФИКА»: запрос = URL + тело JSON + подписанные заголовки
            com.cryptobot.app.data.TrafficMeter.record(
                up = (path.length + bodyStr.toByteArray(Charsets.UTF_8).size) + 600L,
                down = text.toByteArray(Charsets.UTF_8).size.toLong())
            if (text.isBlank()) {
                throw ApiException(-1, "HTTP ${resp.code}: пустой ответ от сервера — " +
                    "запрос, скорее всего, блокируется сетью (фильтр провайдера, VPN, антивирус)")
            }
            val json = runCatching { JSONObject(text) }.getOrElse {
                throw ApiException(-1, "HTTP ${resp.code}: не-JSON ответ: ${text.take(100)}")
            }
            val retCode = json.optInt("retCode", -1)
            if (retCode != 0) {
                // R315-F: биржа отвергла метку времени — офсет устарел, ресинк
                if (retCode == 10002) noteTimestampRejected()
                var msg = json.optString("retMsg")
                val ext = json.optJSONObject("retExtInfo")?.toString()
                if (!ext.isNullOrEmpty() && ext != "{}") msg += " | $ext"
                throw ApiException(retCode, msg)
            }
            json.optJSONObject("result") ?: JSONObject()
        }

    // ---------------- Public market data ----------------

    /** Все тикеры категории (по умолчанию — линейные USDT-перпетуалы).
     *  R101: опциональный [symbol] — тикер одного инструмента (сканер IHG не
     *  тянет весь рынок: 1 запрос на символ вместо полного списка). */
    suspend fun tickers(category: String = "linear", symbol: String? = null): List<Ticker> {
        val params = mutableMapOf("category" to category)
        if (symbol != null) params["symbol"] = symbol
        val result = get("/v5/market/tickers", params)
        val list = result.getJSONArray("list")
        return (0 until list.length()).map { i ->
            val o = list.getJSONObject(i)
            Ticker(
                symbol = o.getString("symbol"),
                lastPrice = bybitFiniteDouble(o.optString("lastPrice", "0")),
                price24hPcnt = bybitFiniteDouble(o.optString("price24hPcnt", "0")),
                volume24h = bybitFiniteDouble(o.optString("volume24h", "0")),
                turnover24h = bybitFiniteDouble(o.optString("turnover24h", "0")),
                highPrice24h = bybitFiniteDouble(o.optString("highPrice24h", "0")),
                lowPrice24h = bybitFiniteDouble(o.optString("lowPrice24h", "0")),
                fundingRate = bybitFiniteDouble(o.optString("fundingRate", "0")),
                nextFundingTime = o.optString("nextFundingTime", "0").toLongOrNull() ?: 0L,
                bid1Price = bybitFiniteDouble(o.optString("bid1Price", "0")),
                ask1Price = bybitFiniteDouble(o.optString("ask1Price", "0")),
                markPrice = bybitFiniteDouble(o.optString("markPrice", "0")),
                indexPrice = bybitFiniteDouble(o.optString("indexPrice", "0")),
                openInterestValue = bybitFiniteDouble(o.optString("openInterestValue", "0")),
                openInterest = bybitFiniteDouble(o.optString("openInterest", "0")),
                bid1Size = bybitFiniteDouble(o.optString("bid1Size", "0")),
                ask1Size = bybitFiniteDouble(o.optString("ask1Size", "0")),
            )
        }.filter { it.lastPrice > 0 }
    }

    /** Свечи. interval: 1,3,5,15,30,60,120,240,D,W,M (минуты или буквы). */
    suspend fun klines(symbol: String, interval: String = "60", limit: Int = 200, category: String = "linear"): List<Candle> {
        val result = get("/v5/market/kline", mapOf(
            "category" to category, "symbol" to symbol, "interval" to interval, "limit" to limit.toString()
        ))
        val list = result.getJSONArray("list")
        val out = mutableListOf<Candle>()
        for (i in 0 until list.length()) {
            val a = list.getJSONArray(i)
            out += Candle(
                startTime = a.getString(0).toLong(),
                open = a.getString(1).toDouble(),
                high = a.getString(2).toDouble(),
                low = a.getString(3).toDouble(),
                close = a.getString(4).toDouble(),
                volume = a.getString(5).toDouble(),
            )
        }
        return out.sortedBy { it.startTime }  // Bybit отдаёт от новых к старым
    }

    /**
     * R21: открытый интерес (GET /v5/market/open-interest), публичный, без подписи.
     * intervalTime: "5min","15min","30min","1h","4h","1d". Возвращает значения OI
     * в монетах, отсортированные от НОВЫХ к старым (как отдаёт Bybit).
     */
    suspend fun openInterest(symbol: String, intervalTime: String = "15min", limit: Int = 8, category: String = "linear"): List<Double> {
        val result = get("/v5/market/open-interest", mapOf(
            "category" to category, "symbol" to symbol,
            "intervalTime" to intervalTime, "limit" to limit.toString()
        ))
        val list = result.getJSONArray("list")
        val out = mutableListOf<Double>()
        for (i in 0 until list.length()) {
            val o = list.getJSONObject(i)
            out += o.optString("openInterest", "0").toDoubleOrNull() ?: 0.0
        }
        return out  // Bybit отдаёт от новых к старым — не переворачиваем
    }

    data class OpenInterestPoint(val timeMs: Long, val openInterest: Double)
    data class TradeTick(val timeMs: Long, val price: Double, val qty: Double, val buy: Boolean)

    /** Б3 AEGIS: временные точки OI для каскада ликвидаций и OI-trap. */
    suspend fun openInterestPoints(symbol: String, intervalTime: String = "5min", limit: Int = 24,
                                   category: String = "linear"): List<OpenInterestPoint> {
        val result = get("/v5/market/open-interest", mapOf(
            "category" to category, "symbol" to symbol,
            "intervalTime" to intervalTime, "limit" to limit.coerceIn(1, 200).toString()))
        val list = result.optJSONArray("list") ?: return emptyList()
        return (0 until list.length()).mapNotNull { i ->
            val o = list.optJSONObject(i) ?: return@mapNotNull null
            val ts = o.optString("timestamp", "0").toLongOrNull() ?: 0L
            val oi = bybitFiniteDouble(o.optString("openInterest", "0"))
            if (ts > 0L && oi > 0.0) OpenInterestPoint(ts, oi) else null
        }.sortedBy { it.timeMs }
    }

    /** Б3 AEGIS: публичная лента тейкер-сделок Bybit, без WS и без другой биржи. */
    suspend fun recentTrades(symbol: String, limit: Int = 60, category: String = "linear"): List<TradeTick> {
        val result = get("/v5/market/recent-trade", mapOf(
            "category" to category, "symbol" to symbol, "limit" to limit.coerceIn(1, 1000).toString()))
        val list = result.optJSONArray("list") ?: return emptyList()
        return (0 until list.length()).mapNotNull { i ->
            val o = list.optJSONObject(i) ?: return@mapNotNull null
            val ts = o.optString("time", "0").toLongOrNull() ?: 0L
            val price = bybitFiniteDouble(o.optString("price", "0"))
            val qty = bybitFiniteDouble(o.optString("size", "0"))
            if (ts > 0L && price > 0.0 && qty > 0.0)
                TradeTick(ts, price, qty, o.optString("side").equals("Buy", ignoreCase = true)) else null
        }.sortedBy { it.timeMs }
    }

    /**
     * R184 Э1 «СЕНСОРЫ»: дисбаланс стакана top-N (GET /v5/market/orderbook,
     * публичный, официальный эндпоинт v5). Возвращает (Σbids − Σasks) /
     * (Σbids + Σasks) в диапазоне −1..+1: + = перевес покупателей в стакане.
     */
    suspend fun orderbookImbalance(symbol: String, limit: Int = 25, category: String = "linear"): Double {
        val result = get("/v5/market/orderbook", mapOf(
            "category" to category, "symbol" to symbol, "limit" to limit.toString()))
        val bids = result.getJSONArray("b"); val asks = result.getJSONArray("a")
        var bq = 0.0; var aq = 0.0
        for (i in 0 until bids.length())
            bq += bids.getJSONArray(i).optString(1, "0").toDoubleOrNull() ?: 0.0
        for (i in 0 until asks.length())
            aq += asks.getJSONArray(i).optString(1, "0").toDoubleOrNull() ?: 0.0
        return if (bq + aq > 0) (bq - aq) / (bq + aq) else 0.0
    }

    data class OrderbookSnapshot(val bid: Double, val ask: Double, val depthUsdt: Double)

    /** IHG-3: только лучшие цены и денежная глубина top-N; CVD/OI не запрашиваются. */
    suspend fun orderbookSnapshot(symbol: String, limit: Int = 25, category: String = "linear"): OrderbookSnapshot {
        val result = get("/v5/market/orderbook", mapOf(
            "category" to category, "symbol" to symbol, "limit" to limit.toString()))
        val bids = result.getJSONArray("b"); val asks = result.getJSONArray("a")
        fun level(a: org.json.JSONArray, i: Int): Pair<Double, Double> {
            val row = a.getJSONArray(i)
            return (row.optString(0).toDoubleOrNull() ?: 0.0) to (row.optString(1).toDoubleOrNull() ?: 0.0)
        }
        var depth = 0.0
        for (i in 0 until bids.length()) level(bids, i).let { depth += it.first * it.second }
        for (i in 0 until asks.length()) level(asks, i).let { depth += it.first * it.second }
        val bid = if (bids.length() > 0) level(bids, 0).first else 0.0
        val ask = if (asks.length() > 0) level(asks, 0).first else 0.0
        return OrderbookSnapshot(bid, ask, depth / 2.0)
    }

    data class OrderbookLevel(val price: Double, val qty: Double)

    /** Б2: полные уровни bids/asks для глубины ±0,3%, imbalance и VW market-fill. */
    suspend fun orderbookLevels(symbol: String, limit: Int = 50, category: String = "linear"):
        Pair<List<OrderbookLevel>, List<OrderbookLevel>> {
        val result = get("/v5/market/orderbook", mapOf(
            "category" to category, "symbol" to symbol, "limit" to limit.coerceIn(1, 200).toString()))
        fun parse(name: String): List<OrderbookLevel> {
            val rows = result.optJSONArray(name) ?: return emptyList()
            return (0 until rows.length()).mapNotNull { i ->
                val row = rows.optJSONArray(i) ?: return@mapNotNull null
                val price = bybitFiniteDouble(row.optString(0, "0"))
                val qty = bybitFiniteDouble(row.optString(1, "0"))
                if (price > 0.0 && qty > 0.0) OrderbookLevel(price, qty) else null
            }
        }
        return parse("b") to parse("a")
    }

    /**
     * R184 Э1 «СЕНСОРЫ»: CVD-поток по публичным сделкам (GET /v5/market/recent-trade,
     * публичный, официальный эндпоинт v5; side — сторона ТЕЙКЕРА). Возвращает
     * знаковый денежный объём (Buy − Sell) за окно windowMs, USDT/мин.
     */
    suspend fun cvdSlope(symbol: String, windowMs: Long = 300_000L, limit: Int = 500,
                         category: String = "linear"): Double {
        val result = get("/v5/market/recent-trade", mapOf(
            "category" to category, "symbol" to symbol, "limit" to limit.toString()))
        val list = result.getJSONArray("list")
        val nowMs = System.currentTimeMillis()
        var signed = 0.0
        for (i in 0 until list.length()) {
            val o = list.getJSONObject(i)
            val t = o.optString("time", "0").toLongOrNull() ?: 0L
            if (t <= 0 || nowMs - t > windowMs) continue
            val v = (o.optString("size", "0").toDoubleOrNull() ?: 0.0) *
                (o.optString("price", "0").toDoubleOrNull() ?: 0.0)
            signed += if (o.optString("side") == "Buy") v else -v
        }
        return signed / (windowMs / 60_000.0)
    }

    /**
     * Проверка API-ключа: GET /v5/user/query-api — официальный эндпоинт v5
     * (документация: v5/user/apikey-info). Работает для ключей мастер- и саб-аккаунтов.
     * При HTTP-сбое эндпоинта — запасная проверка подписанным запросом баланса.
     * Бросает ApiException при отклонённом ключе (10003 — не та среда/удалён/отозван).
     */
    suspend fun checkApiKey(): String {
        val r = runCatching { get("/v5/user/query-api", signed = true) }.getOrElse { e ->
            // Настоящий отказ биржи с retCode — пробрасываем как есть.
            if (e is ApiException && e.retCode > 0) throw e
            // Эндпоинт недоступен на HTTP-уровне — запасной способ: подписанный
            // запрос баланса кошелька (доступен любому ключу с правом чтения).
            get("/v5/account/wallet-balance", mapOf("accountType" to "UNIFIED"), signed = true)
            return "Ключ действителен — среда «${env.title}» (подтверждено запросом баланса)"
        }
        val sb = StringBuilder("Ключ действителен — среда «${env.title}»")
        // permissions — ОБЪЕКТ вида {"ContractTrade": ["Order","Position"], "Spot": [...], ...}
        val perms = r.optJSONObject("permissions")
        var hasContractOrder = false
        if (perms != null) {
            val names = mutableListOf<String>()
            perms.keys().forEach { k ->
                val arr = perms.optJSONArray(k) ?: return@forEach
                for (j in 0 until arr.length()) {
                    val v = arr.optString(j)
                    if (v.isBlank()) continue
                    names += "$k: $v"
                    if (k == "ContractTrade" && (v.equals("Order", true) || v.equals("Position", true)))
                        hasContractOrder = true
                }
            }
            if (names.isNotEmpty()) sb.append("\nПрава: ").append(names.joinToString(", "))
        }
        if (r.optInt("readOnly", 0) == 1)
            sb.append("\n⚠ Ключ «только чтение» — торговля невозможна!")
        else if (perms != null && !hasContractOrder)
            sb.append("\n⚠ Нет прав Contract Trade (Orders/Positions) — реальные ордера не пройдут")
        val ips = r.optJSONArray("ips")
        if (ips != null) {
            val list = (0 until ips.length()).map { ips.optString(it) }.filter { it.isNotBlank() }
            if (list.isNotEmpty() && list.none { it == "*" })
                sb.append("\n⚠ Включён белый список IP (${list.joinToString()}) — IP телефона должен быть в нём")
        }
        val days = r.optInt("deadlineDay", -1)
        if (days > 0) sb.append("\nСрок действия ключа: $days дн.")
        return sb.toString()
    }

    /** Максимальное плечо инструмента по данным Bybit (leverageFilter.maxLeverage). */
    suspend fun maxLeverage(symbol: String, category: String = "linear"): Int? {
        val result = get("/v5/market/instruments-info", mapOf("category" to category, "symbol" to symbol))
        val list = result.optJSONArray("list") ?: return null
        if (list.length() == 0) return null
        val o = list.getJSONObject(0)
        return o.optJSONObject("leverageFilter")
            ?.optString("maxLeverage")?.toDoubleOrNull()?.toInt()
    }

    /** Правила инструмента Bybit (lotSizeFilter/priceFilter) — обязательны для валидных ордеров. */
    data class InstrumentRules(
        val tickSize: Double,        // шаг цены (priceFilter.tickSize)
        val minOrderQty: Double,     // минимальный объём ордера (lotSizeFilter.minOrderQty)
        val maxOrderQty: Double,     // максимальный объём лимитного ордера (lotSizeFilter.maxOrderQty)
        val maxMktOrderQty: Double,  // максимальный объём РЫНОЧНОГО ордера (lotSizeFilter.maxMktOrderQty)
        val qtyStep: Double,         // шаг объёма (lotSizeFilter.qtyStep)
        val minNotionalValue: Double,// минимальный номинал ордера, USDT (lotSizeFilter.minNotionalValue)
        val fundingIntervalMinutes: Int = 0, // fundingInterval, минуты; 0 — не указано
    )

    /**
     * Правила лота и цены инструмента: без них ордер получает 10001 Qty/Price invalid.
     * ВНИМАНИЕ: объект называется lotSizeFilter (не lotFilter); у рыночных ордеров
     * свой лимит maxMktOrderQty. Невалидная/пустая спецификация = null (не дефолты!).
     */
    suspend fun instrumentRules(symbol: String, category: String = "linear",
                                requireUsdtPerpetual: Boolean = false): InstrumentRules? {
        val result = get("/v5/market/instruments-info", mapOf("category" to category, "symbol" to symbol))
        val list = result.optJSONArray("list") ?: return null
        if (list.length() == 0) return null
        val o = list.getJSONObject(0)
        if (o.optString("status", "Trading") != "Trading") return null
        if (requireUsdtPerpetual && (o.optString("quoteCoin") != "USDT" ||
            o.optString("contractType") != "LinearPerpetual")) return null
        val pf = o.optJSONObject("priceFilter")
        // Фолбэк на старое имя — на случай прокси/старых сред; основное — lotSizeFilter
        val lf = o.optJSONObject("lotSizeFilter") ?: o.optJSONObject("lotFilter")
        fun num(o2: JSONObject?, key: String): Double? =
            o2?.optString(key)?.takeIf { it.isNotBlank() }?.toDoubleOrNull()
        val qtyStep = num(lf, "qtyStep")
        val minQty = num(lf, "minOrderQty")
        // Без валидного шага и минимума спецификация бесполезна — НЕ подставляем дефолты
        if (qtyStep == null || qtyStep <= 0 || minQty == null || minQty <= 0) return null
        val maxQty = num(lf, "maxOrderQty") ?: Double.MAX_VALUE
        val maxMkt = num(lf, "maxMktOrderQty") ?: maxQty
        return InstrumentRules(
            tickSize = num(pf, "tickSize") ?: 0.0001,
            minOrderQty = minQty,
            maxOrderQty = maxQty,
            maxMktOrderQty = minOf(maxMkt, maxQty),
            qtyStep = qtyStep,
            minNotionalValue = num(lf, "minNotionalValue") ?: 0.0,
            fundingIntervalMinutes = o.optInt("fundingInterval", 0),
        )
    }

    suspend fun serverTime(): Long {
        val r = get("/v5/market/time")
        return r.optString("timeSecond", "0").toLongOrNull()?.times(1000)
            ?: r.optLong("timeNano", 0L) / 1_000_000
    }

    // ---------------- Private: account & positions ----------------

    /**
     * Фактические ставки комиссий аккаунта для символа (VIP-уровень):
     * GET /v5/account/fee-rate → (taker, maker) в долях (0.00055 = 0.055%).
     * null — эндпоинт недоступен (нет прав/сеть): вызывающий применяет запасной VIP0.
     * Аудит §3: решения только по НЕТТО-ПнЛ с реальными ставками, без хардкода сетки.
     */
    suspend fun feeRate(symbol: String, category: String = "linear"): Pair<Double, Double>? {
        if (apiKey.isBlank()) return null
        return runCatching {
            val result = get("/v5/account/fee-rate",
                mapOf("category" to category, "symbol" to symbol), signed = true)
            val list = result.optJSONArray("list") ?: return null
            if (list.length() == 0) return null
            val o = list.getJSONObject(0)
            val taker = o.optString("takerFeeRate").toDoubleOrNull() ?: return null
            val maker = o.optString("makerFeeRate").toDoubleOrNull() ?: return null
            if (taker <= 0 || maker < 0) return null
            taker to maker
        }.getOrNull()
    }

    suspend fun walletBalanceUsdt(accountType: String = "UNIFIED"): Double {
        if (apiKey.isBlank()) return 0.0
        val result = get("/v5/account/wallet-balance", mapOf("accountType" to accountType), signed = true)
        val list = result.getJSONArray("list")
        if (list.length() == 0) return 0.0
        val account = list.getJSONObject(0)
        val coins = account.getJSONArray("coin")
        for (i in 0 until coins.length()) {
            val c = coins.getJSONObject(i)
            if (c.getString("coin") == "USDT") {
                return c.optString("equity", c.optString("walletBalance", "0")).toDoubleOrNull() ?: 0.0
            }
        }
        return account.optString("totalEquity", "0").toDoubleOrNull() ?: 0.0
    }

    /**
     * R221-Д2: ПАРА балансов USDT в UTA одним запросом:
     * first  = walletBalance — БЕЗ плавающего ПнЛ (риск-база движка IHG: движок
     *          сам прибавляет свой floatingGross; подача equity давала двойной
     *          учёт своего флоата и лишний чужой uPnL в сайзинге/дневном стопе);
     * second = equity — с uPnL (портфельная карточка результативности).
     */
    suspend fun walletUsdtPair(accountType: String = "UNIFIED"): Pair<Double, Double> {
        if (apiKey.isBlank()) return 0.0 to 0.0
        val result = get("/v5/account/wallet-balance", mapOf("accountType" to accountType), signed = true)
        val list = result.getJSONArray("list")
        if (list.length() == 0) return 0.0 to 0.0
        val account = list.getJSONObject(0)
        val coins = account.getJSONArray("coin")
        for (i in 0 until coins.length()) {
            val c = coins.getJSONObject(i)
            if (c.getString("coin") == "USDT") {
                val wb = c.optString("walletBalance", "0").toDoubleOrNull() ?: 0.0
                val eq = c.optString("equity", "").toDoubleOrNull() ?: wb
                return wb to eq
            }
        }
        return 0.0 to (account.optString("totalEquity", "0").toDoubleOrNull() ?: 0.0)
    }

    /**
     * R51: полный снимок кошелька UNIFIED для вкладки Bybit — наблюдение
     * за портфелем (read-only). null — нет ключей или сбой запроса.
     */
    suspend fun walletOverview(): BybitPortfolio.Overview? {
        if (apiKey.isBlank()) return null
        return runCatching {
            val result = get("/v5/account/wallet-balance",
                mapOf("accountType" to "UNIFIED"), signed = true)
            val list = result.getJSONArray("list")
            if (list.length() == 0) return null
            BybitPortfolio.parseWallet(list.getJSONObject(0))
        }.getOrNull()
    }

    suspend fun positions(category: String = "linear"): List<PositionInfo> {
        if (apiKey.isBlank()) return emptyList()
        val result = get("/v5/position/list", mapOf("category" to category, "settleCoin" to "USDT"), signed = true)
        val list = result.getJSONArray("list")
        val out = mutableListOf<PositionInfo>()
        for (i in 0 until list.length()) {
            val p = list.getJSONObject(i)
            val size = p.optString("size", "0").toDoubleOrNull() ?: 0.0
            if (size <= 0) continue
            out += PositionInfo(
                symbol = p.getString("symbol"),
                side = if (p.getString("side") == "Buy") Side.BUY else Side.SELL,
                size = size,
                entryPrice = p.optString("avgPrice", "0").toDoubleOrNull() ?: 0.0,
                unrealisedPnl = p.optString("unrealisedPnl", "0").toDoubleOrNull() ?: 0.0,
                leverage = p.optString("leverage", "1").toDoubleOrNull() ?: 1.0,
                liqPrice = p.optString("liqPrice", "0").toDoubleOrNull() ?: 0.0,
                // R71: биржевая защита позиции (сверка связи TP/SL сканера)
                stopLoss = p.optString("stopLoss", "0").toDoubleOrNull() ?: 0.0,
                takeProfit = p.optString("takeProfit", "0").toDoubleOrNull() ?: 0.0,
                trailingStop = p.optString("trailingStop", "0").toDoubleOrNull() ?: 0.0,
                markPrice = p.optString("markPrice", "0").toDoubleOrNull() ?: 0.0,
                createdTime = p.optString("createdTime", "0").toLongOrNull() ?: 0L,
            )
        }
        return out
    }

    // ---------------- Режим позиций (односторонний / хедж) ----------------

    /**
     * Подсказка о режиме позиций аккаунта: null — неизвестно,
     * true — хедж-режим (двусторонние позиции, positionIdx 1=Buy, 2=Sell),
     * false — односторонний (positionIdx=0). Определяется автоматически при
     * старте бота и самокорректируется при ошибке "position idx not match".
     * Инициализируется из [persistedHedgeModeHint] и при каждом изменении
     * сохраняется через [hedgeModeHintPersistor] — переживает reloadConfig.
     */
    @Volatile
    var hedgeModeHint: Boolean? = persistedHedgeModeHint
        set(v) {
            field = v
            if (v != null) {
                persistedHedgeModeHint = v
                runCatching { hedgeModeHintPersistor?.invoke(v) }
            }
        }

    /** positionIdx для ордера: в хедж-режиме Buy→1, Sell→2; иначе 0. */
    fun positionIdxFor(side: Side): Int =
        if (hedgeModeHint == true) (if (side == Side.BUY) 1 else 2) else 0

    /** true, если текст ошибки Bybit — несовпадение режима позиций. */
    fun isPositionModeError(e: ApiException): Boolean =
        e.retCode == 10001 && (e.message ?: "").contains("position idx", ignoreCase = true)

    /**
     * Авто-детект режима позиций по открытым позициям (любая позиция с
     * positionIdx>0 означает хедж-режим). Если позиций нет — неопределённость
     * снимается первым реальным ордером через flip-retry.
     */
    suspend fun detectPositionMode(category: String = "linear"): Boolean {
        hedgeModeHint?.let { return it }
        val r = get("/v5/position/list", mapOf("category" to category, "settleCoin" to "USDT"), signed = true)
        val arr = r.optJSONArray("list")
        var hedge = false
        if (arr != null) {
            for (i in 0 until arr.length()) {
                if (arr.getJSONObject(i).optInt("positionIdx", 0) > 0) { hedge = true; break }
            }
        }
        if (hedge) hedgeModeHint = true
        return hedge
    }

    /**
     * IHG (v4.27): принудительное включение хедж-режима (двусторонние позиции,
     * positionIdx 1=Buy / 2=Sell) — обязателен по ТЗ. Bybit отклонит переключение,
     * если есть открытые позиции/ордера (retCode 110025 «Position mode not modified»).
     * Возвращает true, если хедж-режим активен после вызова.
     */
    suspend fun switchToHedgeMode(category: String = "linear"): Boolean {
        return runCatching {
            post("/v5/position/switch-mode", JSONObject().apply {
                put("category", category); put("mode", 3)
            })
            hedgeModeHint = true
            true
        }.getOrElse { e ->
            // 110025 = уже в нужном режиме ИЛИ мешают позиции — уточняем детектом
            hedgeModeHint = null
            runCatching { detectPositionMode(category) }.getOrDefault(false)
        }
    }

    // ---------------- Private: orders ----------------

    suspend fun setLeverage(symbol: String, leverage: Int, category: String = "linear") {
        post("/v5/position/set-leverage", JSONObject().apply {
            put("category", category)
            put("symbol", symbol)
            put("buyLeverage", leverage.toString())
            put("sellLeverage", leverage.toString())
        })
    }

    /**
     * Рыночный ордер со встроенным стоп-лоссом и тейк-профитом
     * (стоп хранится на стороне биржи — срабатывает даже при отключении телефона).
     * [qtyText] — объём, уже округлённый по qtyStep инструмента (см. formatByStep).
     */
    suspend fun placeMarketOrder(
        symbol: String,
        side: Side,
        qtyText: String,
        stopLoss: Double?,
        takeProfit: Double?,
        category: String = "linear",
        tickSize: Double = 0.0,
        positionIdx: Int? = null,
        slTriggerByMark: Boolean = false,   // R71: SL по mark price (ТЗ §5.3 Блока 1)
        orderLinkId: String? = null,        // R112: стартовая нога IHG — fill придёт по linkId
        reduceOnly: Boolean = false,
    ): String {
        val body = JSONObject().apply {
            put("category", category)
            put("symbol", symbol)
            put("side", if (side == Side.BUY) "Buy" else "Sell")
            put("orderType", "Market")
            put("qty", qtyText)
            put("timeInForce", "IOC")
            // SL/TP обязаны соответствовать шагу цены инструмента (tickSize)
            if (stopLoss != null) put("stopLoss",
                if (tickSize > 0) formatByStep(stopLoss, tickSize) else stopLoss.toPlainStringFixed(8))
            if (takeProfit != null) put("takeProfit",
                if (tickSize > 0) formatByStep(takeProfit, tickSize) else takeProfit.toPlainStringFixed(8))
            if (stopLoss != null && slTriggerByMark) put("slTriggerBy", "MarkPrice")
            put("tpslMode", "Full")
            put("positionIdx", positionIdx ?: positionIdxFor(side))
            if (orderLinkId != null) put("orderLinkId", orderLinkId)
            if (reduceOnly) put("reduceOnly", true)
        }
        val result = withOrderErrorControl(symbol, category) { post("/v5/order/create", body) }
        return result.optString("orderId", "")
    }

    /**
     * АЦТА: post-only лимитный ордер (maker-first, §6). Биржа отклонит ордер,
     * если он исполнился бы немедленно (retCode 10001-style) — движок трактует
     * это как NO_FILL, а не как ошибку.
     */
    suspend fun placeLimitPostOnly(
        symbol: String,
        side: Side,
        qtyText: String,
        price: Double,
        tickSize: Double = 0.0,
        category: String = "linear",
        positionIdx: Int? = null,
        reduceOnly: Boolean = false,
        orderLinkId: String? = null,
    ): String {
        val body = JSONObject().apply {
            put("category", category)
            put("symbol", symbol)
            put("side", if (side == Side.BUY) "Buy" else "Sell")
            put("orderType", "Limit")
            put("qty", qtyText)
            put("price", if (tickSize > 0) formatByStep(price, tickSize) else price.toPlainStringFixed(8))
            put("timeInForce", "PostOnly")
            put("positionIdx", positionIdx ?: positionIdxFor(side))
            if (reduceOnly) put("reduceOnly", true)
            if (!orderLinkId.isNullOrBlank()) put("orderLinkId", orderLinkId.take(36))
        }
        val result = withOrderErrorControl(symbol, category) { post("/v5/order/create", body) }
        return result.optString("orderId", "")
    }

    /**
     * R47: обычный GTC-лимит (reduce-only) — fallback, когда post-only отклонён
     * биржей у цены (коренной источник MISSED_TP1: TP так и не встал на биржу).
     * Для тейк-профита немедленное исполнение по лучшей цене приемлемо —
     * это и есть фиксация цели; проигрыш в maker-фи меньше потери ступени.
     */
    suspend fun placeLimitGtc(
        symbol: String,
        side: Side,
        qtyText: String,
        price: Double,
        tickSize: Double = 0.0,
        category: String = "linear",
        positionIdx: Int? = null,
        reduceOnly: Boolean = false,
        orderLinkId: String? = null,
    ): String {
        val body = JSONObject().apply {
            put("category", category)
            put("symbol", symbol)
            put("side", if (side == Side.BUY) "Buy" else "Sell")
            put("orderType", "Limit")
            put("qty", qtyText)
            put("price", if (tickSize > 0) formatByStep(price, tickSize) else price.toPlainStringFixed(8))
            put("timeInForce", "GTC")
            put("positionIdx", positionIdx ?: positionIdxFor(side))
            if (reduceOnly) put("reduceOnly", true)
            if (!orderLinkId.isNullOrBlank()) put("orderLinkId", orderLinkId.take(36))
        }
        val result = withOrderErrorControl(symbol, category) { post("/v5/order/create", body) }
        return result.optString("orderId", "")
    }

    /**
     * R91: УСЛОВНЫЙ ТРИГГЕР-МАРКЕТ reduce-only — профессиональное исполнение
     * тейк-профитов (Bybit V5 /v5/order/create, orderType=Market + triggerPrice).
     * В отличие от resting post-only/GTC лимита, ордер срабатывает КАСАНИЕМ
     * триггер-цены и исполняется рыночно — фиксация ступени гарантирована
     * самим достижением уровня, без очереди стакана и post-only реджектов.
     *
     * @param triggerDirection 1 = срабатывание РОСТОМ цены до triggerPrice
     *                         (TP лонга / стоп шорта), 2 = ПАДЕНИЕМ
     *                         (TP шорта / стоп лонга).
     * @param triggerBy "LastPrice" | "IndexPrice" | "MarkPrice".
     */
    suspend fun placeConditionalMarket(
        symbol: String,
        side: Side,
        qtyText: String,
        triggerPrice: Double,
        triggerDirection: Int,
        triggerBy: String = "LastPrice",
        tickSize: Double = 0.0,
        category: String = "linear",
        positionIdx: Int? = null,
        reduceOnly: Boolean = true,
        orderLinkId: String? = null,
    ): String {
        val body = JSONObject().apply {
            put("category", category)
            put("symbol", symbol)
            put("side", if (side == Side.BUY) "Buy" else "Sell")
            put("orderType", "Market")
            put("qty", qtyText)
            put("triggerPrice", if (tickSize > 0) formatByStep(triggerPrice, tickSize)
                else triggerPrice.toPlainStringFixed(8))
            put("triggerDirection", triggerDirection)
            put("triggerBy", triggerBy)
            put("positionIdx", positionIdx ?: positionIdxFor(side))
            if (reduceOnly) put("reduceOnly", true)
            if (!orderLinkId.isNullOrBlank()) put("orderLinkId", orderLinkId.take(36))
        }
        val result = withOrderErrorControl(symbol, category) { post("/v5/order/create", body) }
        return result.optString("orderId", "")
    }

    /** Отмена ВСЕХ ордеров символа (защитные контуры, ТЗ IHG §10). Лимит 1/с — вызывать редко. */
    suspend fun cancelAllOrders(symbol: String, category: String = "linear") {
        post("/v5/order/cancel-all", JSONObject().apply {
            put("category", category); put("symbol", symbol)
        })
    }

    /** Одно исполнение (fill) из /v5/execution/list — для сопоставления по orderLinkId (ТЗ IHG §11). */
    data class ExecutionInfo(
        val orderId: String,
        val orderLinkId: String,
        val side: Side,
        val price: Double,
        val qty: Double,
        val fee: Double,
        val isMaker: Boolean,
        val execTimeMs: Long,
        val execId: String = "",   // R192 К1: уникальный id исполнения — дедупликация доставок
    )

    /**
     * Детальные исполнения с момента [sinceMs] (торговые, без Funding),
     * отсортированные по времени. Пагинация: до 3 страниц по 100.
     */
    suspend fun executions(symbol: String, sinceMs: Long, category: String = "linear"): List<ExecutionInfo> {
        if (apiKey.isBlank()) return emptyList()
        val out = mutableListOf<ExecutionInfo>()
        var cursor: String? = null
        for (page in 1..3) {
            val params = mutableMapOf(
                "category" to category, "symbol" to symbol,
                "startTime" to sinceMs.toString(), "limit" to "100",
            )
            if (!cursor.isNullOrBlank()) params["cursor"] = cursor!!
            val result = get("/v5/execution/list", params, signed = true)
            val list = result.optJSONArray("list") ?: return out.sortedBy { it.execTimeMs }
            for (i in 0 until list.length()) {
                val o = list.getJSONObject(i)
                if (o.optString("execType") == "Funding") continue
                out += ExecutionInfo(
                    orderId = o.optString("orderId"),
                    orderLinkId = o.optString("orderLinkId"),
                    side = if (o.optString("side") == "Buy") Side.BUY else Side.SELL,
                    price = o.optString("execPrice", "0").toDoubleOrNull() ?: 0.0,
                    qty = o.optString("execQty", "0").toDoubleOrNull() ?: 0.0,
                    fee = o.optString("execFee", "0").toDoubleOrNull() ?: 0.0,
                    isMaker = o.optBoolean("isMaker", false),
                    execTimeMs = o.optString("execTime", "0").toLongOrNull() ?: 0L,
                    execId = o.optString("execId", ""),
                )
            }
            cursor = result.optString("nextPageCursor", "").takeIf { it.isNotBlank() } ?: break
        }
        return out.sortedBy { it.execTimeMs }
    }

    /**
     * Начисления фандинга по символу с момента [sinceMs] (ТЗ IHG §8:
     * GET /v5/account/transaction-log type=SETTLEMENT). Возвращает пары
     * (время, знаковая сумма USDT: отрицательная = платим), по времени ↑.
     */
    /**
     * Фандинг-начисления (SETTLEMENT) по символу: Triple(время, change, side).
     * change: положительное = получено, отрицательное = уплачено (документация v5);
     * side — сторона позиции записи ("Buy" = лонг, "Sell" = шорт, "" = нет данных).
     * R133 (аудит IHG, Д1): side добавлен — в hedge-режиме записи приходят
     * РАЗДЕЛЬНО на сторону позиции; без него корректная разметка начисления
     * по сторонам позиций невозможна.
     */
    suspend fun fundingLog(symbol: String, sinceMs: Long, accountType: String = "UNIFIED"): List<Triple<Long, Double, String>> {
        if (apiKey.isBlank()) return emptyList()
        return runCatching {
            val result = get("/v5/account/transaction-log", mapOf(
                "accountType" to accountType, "type" to "SETTLEMENT",
                "currency" to "USDT", "startTime" to sinceMs.toString(), "limit" to "50",
            ), signed = true)
            val list = result.optJSONArray("list") ?: return emptyList()
            (0 until list.length()).mapNotNull { i ->
                val o = list.getJSONObject(i)
                if (!o.optString("symbol").equals(symbol, ignoreCase = true)) return@mapNotNull null
                val change = o.optString("change", "0").toDoubleOrNull() ?: return@mapNotNull null
                val ts = o.optString("transactionTime", "0").toLongOrNull() ?: 0L
                Triple(ts, change, o.optString("side", ""))
            }.sortedBy { it.first }
        }.getOrDefault(emptyList())
    }

    /** Строгий funding-log для полного ledger АЦТА: ошибки не маскируются пустым списком. */
    suspend fun fundingLogStrict(symbol: String, sinceMs: Long, accountType: String = "UNIFIED"): List<Triple<Long, Double, String>> {
        if (apiKey.isBlank()) throw IllegalStateException("API key required for funding ledger")
        val out = mutableListOf<Triple<Long, Double, String>>()
        var cursor = ""
        repeat(10) {
            val params = mutableMapOf("accountType" to accountType, "type" to "SETTLEMENT",
                "currency" to "USDT", "startTime" to sinceMs.toString(), "limit" to "50")
            if (cursor.isNotBlank()) params["cursor"] = cursor
            val result = get("/v5/account/transaction-log", params, signed = true)
            val list = result.optJSONArray("list") ?: return out.sortedBy { it.first }
            for (i in 0 until list.length()) {
                val o = list.getJSONObject(i)
                if (!o.optString("symbol").equals(symbol, ignoreCase = true)) continue
                val change = o.optString("change", "0").toDoubleOrNull() ?: continue
                val ts = o.optString("transactionTime", "0").toLongOrNull() ?: 0L
                out += Triple(ts, change, o.optString("side", ""))
            }
            cursor = result.optString("nextPageCursor", "")
            if (cursor.isBlank()) return out.sortedBy { it.first }
        }
        return out.sortedBy { it.first }
    }

    /** Отмена ордера (истёкший maker-лимит АЦТА). */
    suspend fun cancelOrder(symbol: String, orderId: String, category: String = "linear") {
        val body = JSONObject().apply {
            put("category", category); put("symbol", symbol); put("orderId", orderId)
        }
        post("/v5/order/cancel", body)
    }

    /** Активные (неисполненные) ордера по символу — для сверки pending-лимита. */
    suspend fun openOrders(symbol: String, category: String = "linear"): List<String> =
        openOrdersFull(symbol, category, orderFilter = null)
            .map { it.optString("orderId") }

    /**
     * R267 «ПАГИНАЦИЯ»: ВСЕ активные ордера по символу (сырые JSONObject) —
     * limit=50 + цикл по nextPageCursor (предохранитель ≤10 страниц = 500 ордеров).
     * Дефолт Bybit — первая страница 20 без курсора: ордера за ней были НЕВИДИМЫ
     * сверке → срез живых ног и ТП (EntryVanished/TpMissing), призраки на бирже
     * и воскрешения по fill «в полёте» (эхо-насос 20× COTI 27.09: сверка резала
     * ноги невидимых ордеров, fill воскрешал, конвейер ставил заново).
     * [orderFilter] = null — параметр опущен (легаси-семантика openOrders). */
    suspend fun openOrdersFull(symbol: String, category: String = "linear",
                               orderFilter: String? = "Order"): List<JSONObject> {
        val out = mutableListOf<JSONObject>()
        var cursor = ""
        repeat(10) {
            val params = mutableMapOf("category" to category, "symbol" to symbol,
                "settleCoin" to "USDT", "limit" to "50")
            if (orderFilter != null) params["orderFilter"] = orderFilter
            if (cursor.isNotEmpty()) params["cursor"] = cursor
            val result = get("/v5/order/realtime", params, signed = true)
            val list = result.optJSONArray("list") ?: return out
            for (i in 0 until list.length()) out += list.getJSONObject(i)
            cursor = result.optString("nextPageCursor", "")
            if (cursor.isEmpty()) return out
        }
        return out
    }

    /**
     * Активные ордера с orderLinkId (IHG, v4.27): (orderId, orderLinkId).
     * Нужны, чтобы отличать свои ордера от ордеров других движков на том же
     * символе и подхватывать «сирот» после перезапуска по схеме IHG-… (ТЗ §11).
     */
    suspend fun openOrdersDetailed(symbol: String, category: String = "linear",
                                   orderFilter: String = "Order"): List<Pair<String, String>> {
        // R91: orderFilter="StopOrder" — НЕсработавшие условные (триггер) ордера;
        // дефолт Bybit "Order" их не возвращает, сверка триггер-TP обязана
        // запрашивать оба фильтра (см. verifyExchangeProtection).
        // R267: пагинация limit=50 + cursor — вся книга, не первая страница.
        return openOrdersFull(symbol, category, orderFilter)
            .map { it.optString("orderId") to it.optString("orderLinkId") }
    }

    /**
     * АЦТА LEARN (§2, §6): фактическая экономика исполнений с момента [sinceMs] —
     * сумма execFee, доля maker-исполнений, funding-платежи (execType=Funding).
     * Возвращает (комиссии USDT, maker-кол-во, taker-кол-во, funding USDT) или null.
     */
    suspend fun executionStats(symbol: String, sinceMs: Long, category: String = "linear"): QuadrupleFees? {
        if (apiKey.isBlank()) return null
        return runCatching {
            val result = get("/v5/execution/list", mapOf(
                "category" to category, "symbol" to symbol,
                "startTime" to sinceMs.toString(), "limit" to "100"), signed = true)
            val list = result.optJSONArray("list") ?: return null
            var fees = 0.0; var makers = 0; var takers = 0; var funding = 0.0
            for (i in 0 until list.length()) {
                val o = list.getJSONObject(i)
                if (o.optString("execType") == "Funding") {
                    funding += o.optString("execFee", "0").toDoubleOrNull() ?: 0.0
                } else {
                    fees += o.optString("execFee", "0").toDoubleOrNull() ?: 0.0
                    if (o.optBoolean("isMaker", false)) makers++ else takers++
                }
            }
            QuadrupleFees(fees, makers, takers, funding)
        }.getOrNull()
    }

    data class QuadrupleFees(val fees: Double, val makers: Int, val takers: Int, val funding: Double)

    suspend fun closePosition(symbol: String, side: Side, qtyText: String, category: String = "linear", positionIdx: Int? = null, orderLinkId: String = "") {
        // Закрытие = ордер в противоположную сторону с reduceOnly.
        // [side] — сторона ОТКРЫТОЙ позиции; в хедж-режиме positionIdx берётся от неё.
        // R256: orderLinkId (необязательный) — fill дожима маршрутизируется в onPosTpFill.
        val body = JSONObject().apply {
            put("category", category)
            put("symbol", symbol)
            put("side", if (side == Side.BUY) "Sell" else "Buy")
            put("orderType", "Market")
            put("qty", qtyText)
            put("reduceOnly", true)
            put("positionIdx", positionIdx ?: positionIdxFor(side))
            if (orderLinkId.isNotEmpty()) put("orderLinkId", orderLinkId)
        }
        withOrderErrorControl(symbol, category) { post("/v5/order/create", body) }
    }

    suspend fun setTradingStop(symbol: String, stopLoss: Double?, takeProfit: Double?, category: String = "linear", side: Side = Side.BUY) {
        val body = JSONObject().apply {
            put("category", category)
            put("symbol", symbol)
            put("positionIdx", positionIdxFor(side))
            // R128: значение <= 0 — СНЯТИЕ защиты (v5: «0» сбрасывает SL/TP позиции)
            if (stopLoss != null) put("stopLoss",
                if (stopLoss > 0) stopLoss.toPlainStringFixed(8) else "0")
            if (takeProfit != null) put("takeProfit",
                if (takeProfit > 0) takeProfit.toPlainStringFixed(8) else "0")
            put("tpslMode", "Full")
        }
        post("/v5/position/trading-stop", body)
    }

    /**
     * R45: защита раннера после TP2 — НАТИВНЫЙ скользящий стоп Bybit (точный
     * аналог скользящего стопа в интерфейсе биржи) + пол TP2 ОДНИМ вызовом
     * /v5/position/trading-stop:
     *  - stopLoss — биржевой стоп остатка позиции (пол TP2: текущий
     *    модельный стоп — безубыток/трал; R117: страховочный «насильственный»
     *    уровень удалён, стоп один — модельный);
     *  - trailingStop — дистанция отката скользящего стопа (в единицах цены);
     *  - activePrice — цена активации трейлинга (= TP3): до касания TP3
     *    трейлинг спит, работает пол TP2; после касания биржа САМА ведёт
     *    стоп за экстремумом и закрывает раннер маркетом при откате на
     *    дистанцию — исполнение TP3-триггера не зависит от живости телефона.
     * При сбое вызова движок оставляет программный трейлинг (фолбэк R40).
     */
    suspend fun setRunnerProtection(
        symbol: String,
        side: Side,
        stopLoss: Double,
        trailingDistance: Double,
        activePrice: Double,
        tickSize: Double = 0.0,
        category: String = "linear",
    ) {
        fun fmt(v: Double) =
            if (tickSize > 0) formatByStep(v, tickSize) else v.toPlainStringFixed(8)
        val body = JSONObject().apply {
            put("category", category)
            put("symbol", symbol)
            put("positionIdx", positionIdxFor(side))
            put("stopLoss", fmt(stopLoss))
            put("trailingStop", fmt(trailingDistance))
            put("activePrice", fmt(activePrice))
            put("tpslMode", "Full")
        }
        post("/v5/position/trading-stop", body)
    }

    /**
     * Биржевой стоп/тейк на СТОРОНУ позиции (tpslMode=Partial): действует на
     * текущий размер и применяется к каждому изменению позиции этой стороны.
     * Виден в приложении Bybit у позиции — позиция защищена даже при выключенном
     * телефоне. В хедж-режиме задаётся отдельно для Buy (idx=1) и Sell (idx=2).
     */
    suspend fun setTradingStopPartial(
        symbol: String,
        side: Side,
        stopLoss: Double? = null,
        takeProfit: Double? = null,
        tickSize: Double = 0.0,
        category: String = "linear",
        slTriggerByMark: Boolean = false,   // R71: триггер стопа по mark price (ТЗ §5.3)
    ) {
        if (stopLoss == null && takeProfit == null) return
        val body = JSONObject().apply {
            put("category", category)
            put("symbol", symbol)
            put("positionIdx", positionIdxFor(side))
            if (stopLoss != null) put("stopLoss",
                if (tickSize > 0) formatByStep(stopLoss, tickSize) else stopLoss.toPlainStringFixed(8))
            if (takeProfit != null) put("takeProfit",
                if (tickSize > 0) formatByStep(takeProfit, tickSize) else takeProfit.toPlainStringFixed(8))
            if (stopLoss != null && slTriggerByMark) put("slTriggerBy", "MarkPrice")
            put("tpslMode", "Partial")
        }
        post("/v5/position/trading-stop", body)
    }

    companion object {
        /** R315-F: свежесть офсета серверного времени (часы устройства плывут). */
        private const val TIME_SYNC_TTL_MS = 6 * 3_600_000L

        /** Глобальный слушатель фатальных ошибок API (переживает пересоздание клиента). */
        @Volatile
        var fatalEventListener: FatalEventListener? = null

        /** Персистентная подсказка режима позиций (хедж) — приложение восстанавливает из Prefs. */
        @Volatile
        var persistedHedgeModeHint: Boolean? = null

        /** Колбэк сохранения подсказки режима позиций — приложение пишет в Prefs. */
        @Volatile
        var hedgeModeHintPersistor: ((Boolean) -> Unit)? = null

        /** Слушатели инвалидации кэша правил инструмента (после 10001 — рефреш instruments-info). */
        val rulesInvalidationListeners = CopyOnWriteArrayList<(String) -> Unit>()

        /** Округление объёма/цены ВНИЗ до шага биржи (qtyStep/tickSize).
         *  R115: арифметика BigDecimal — убран мусор double вида 143.70000000000002
         *  (floor(v/step)·step не возвращал к десятичной сетке шага). */
        fun floorToStep(value: Double, step: Double): Double {
            if (step <= 0) return value
            val bs = java.math.BigDecimal(step.toString())
            return java.math.BigDecimal(value.toString())
                .divideToIntegralValue(bs).multiply(bs).toDouble()
        }

        /** Число знаков после запятой у шага (0.01 → 2, 0.0001 → 4, 1 → 0). */
        fun stepDecimals(step: Double): Int =
            java.math.BigDecimal(step.toString()).stripTrailingZeros().scale().coerceAtLeast(0)

        /** Строка значения, округлённого вниз до шага — безопасна для поля qty/price. */
        fun formatByStep(value: Double, step: Double): String {
            val scale = if (step > 0) stepDecimals(step) else 4
            return java.math.BigDecimal(value)
                .setScale(scale, java.math.RoundingMode.DOWN)
                .stripTrailingZeros().toPlainString()
        }

        /** Человекочитаемая расшифровка сетевой ошибки для диагностики связи с биржей. */
        fun explainNetworkError(t: Throwable): String {
            if (t is ApiException) return t.message ?: "ошибка API"
            val m = t.message ?: return t.javaClass.simpleName
            return when {
                m.contains("Unable to resolve host", true) ->
                    "домен не резолвится (DNS) — вероятна блокировка провайдером/РКН"
                m.contains("Software caused connection abort", true) ||
                    m.contains("Connection reset", true) ->
                    "соединение сброшено — типично при DPI-фильтрации провайдера"
                m.contains("timeout", true) -> "тайм-аут соединения"
                m.contains("Failed to connect", true) -> "не удалось подключиться к серверу"
                t is javax.net.ssl.SSLException ->
                    "TLS-ошибка (возможно вмешательство в соединение): ${m.take(60)}"
                else -> m.take(100)
            }
        }
    }

    /**
     * Пробная сделка: открытие минимальным объёмом и немедленное закрытие.
     * Доказывает, что аккаунт РЕАЛЬНО может торговать деривативом [symbol]
     * через API (права ключа, режим аккаунта, отсутствие ограничений).
     * Возвращает успех или бросает ApiException с точной причиной отказа.
     * Стоимость проверки ≈ 2 комиссии от мин. объёма (копейки).
     */
    suspend fun probeTrading(
        symbol: String,
        rules: InstrumentRules,
        leverage: Int = 1,
        price: Double,
        category: String = "linear",
    ): String {
        // Объём пробы: не ниже minOrderQty И не ниже minNotionalValue (ордер ≥ 5 USDT),
        // округлённый ВВЕРХ до шага — иначе биржа отвечает «minimum limit allowed»
        var qty = rules.minOrderQty
        if (price > 0 && rules.minNotionalValue > 0 && qty * price < rules.minNotionalValue) {
            qty = kotlin.math.ceil(rules.minNotionalValue / price / rules.qtyStep) * rules.qtyStep
        }
        if (qty > rules.maxMktOrderQty) qty = rules.maxMktOrderQty
        val qtyText = formatByStep(qty, rules.qtyStep)
        runCatching { setLeverage(symbol, leverage, category) }
        val orderId = try {
            placeMarketOrder(symbol, Side.BUY, qtyText, null, null, category)
        } catch (e: ApiException) {
            if (isPositionModeError(e)) {
                // Аккаунт в другом режиме позиций — переключаем подсказку и повторяем один раз.
                hedgeModeHint = !(hedgeModeHint ?: false)
                placeMarketOrder(symbol, Side.BUY, qtyText, null, null, category)
            } else throw e
        }
        runCatching { closePosition(symbol, Side.BUY, qtyText, category) }
        return orderId
    }

    private fun Double.toPlainStringFixed(scale: Int): String =
        java.math.BigDecimal(this).setScale(scale, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
}

/**
 * FeeLedger (P1-12 / P0-fees): единый поставщик ставок комиссий с кэшем в Prefs.
 *
 * Порядок получения ставок: память → кэш Prefs (taker,maker,timestamp) →
 * API GET /v5/account/fee-rate с retry → fallback VIP0 (только если разрешён;
 * в live-движках fallback запрещать и блокировать старт — у VIP-аккаунтов
 * ставки другие, хардкод искажает PnL). Фактический учёт комиссий — через
 * [BybitApi.executionStats] (execFee, execType=Funding), он уже на месте.
 */
class FeeLedger(
    private val prefs: Prefs,
    private val api: BybitApi,
) {
    companion object {
        const val FALLBACK_TAKER = 0.00055   // VIP0 taker 0.055%
        const val FALLBACK_MAKER = 0.0002    // VIP0 maker 0.02%
        const val CACHE_TTL_MS = 3_600_000L  // свежесть кэша — 1 час
    }

    private val mem = ConcurrentHashMap<String, Pair<Double, Double>>()

    private fun key(category: String, symbol: String) = "$category:${symbol.uppercase()}"

    /**
     * Ставки (taker, maker) в долях для категории+символа.
     * null — ставки недоступны и [allowFallback] = false (live должен блокировать старт).
     */
    suspend fun takerMaker(
        symbol: String,
        category: String = "linear",
        allowFallback: Boolean = true,
    ): Pair<Double, Double>? {
        val k = key(category, symbol)
        mem[k]?.let { return it }
        // Кэш Prefs в пределах TTL — без сети
        prefs.loadFeeRate(category, symbol)?.let { (taker, maker, ts) ->
            if (System.currentTimeMillis() - ts <= CACHE_TTL_MS) {
                return (taker to maker).also { mem[k] = it }
            }
        }
        // API с retry (2 повтора, backoff 0.5с/1.5с) — ставки нужны до первого live-ордера
        repeat(3) { attempt ->
            val r = runCatching { api.feeRate(symbol, category) }.getOrNull()
            if (r != null) {
                prefs.saveFeeRate(category, symbol, r.first, r.second)
                mem[k] = r
                return r
            }
            if (attempt < 2) delay(500L * (attempt * 2 + 1))
        }
        // Протухший кэш лучше, чем ничего
        prefs.loadFeeRate(category, symbol)?.let { (taker, maker, _) ->
            return (taker to maker).also { mem[k] = it }
        }
        return if (allowFallback) (FALLBACK_TAKER to FALLBACK_MAKER).also { mem[k] = it } else null
    }

    suspend fun takerFee(symbol: String, category: String = "linear", allowFallback: Boolean = true): Double? =
        takerMaker(symbol, category, allowFallback)?.first
}
