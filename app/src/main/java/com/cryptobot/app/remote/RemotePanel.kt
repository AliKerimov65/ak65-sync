package com.cryptobot.app.remote

import android.content.Context
import com.cryptobot.app.data.ActaConfig
import com.cryptobot.app.data.Prefs
import com.cryptobot.app.data.PrefsAndroid
import com.cryptobot.app.data.actaConfigFromJson
import com.cryptobot.app.engine.ActaBotManager
import com.cryptobot.app.engine.ActaBrainManager
import com.cryptobot.app.engine.Ihg3Config
import com.cryptobot.app.engine.Ihg3Manager
import com.cryptobot.app.engine.Ihg3State
import com.cryptobot.app.engine.Ihg1Config
import com.cryptobot.app.engine.Ihg1Manager
import com.cryptobot.app.engine.Ihg1State
import com.cryptobot.app.engine.ihg1ConfigFromJson
import com.cryptobot.app.engine.ihg1ScanStatusFromJson
import com.cryptobot.app.engine.ihg1SnapshotFromJson
import com.cryptobot.app.engine.ihg1StateFromJson
import com.cryptobot.app.engine.ihg3ConfigFromJson
import com.cryptobot.app.engine.ihg3ScanStatusFromJson
import com.cryptobot.app.engine.ihg3SnapshotFromJson
import com.cryptobot.app.engine.ihg3StateFromJson
import java.io.IOException
import java.util.concurrent.TimeUnit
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
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * Б2: единственный канал Android ↔ серверный пульт. Токен живёт только в
 * EncryptedSharedPreferences, в URL/логи/ошибки не попадает. Все торговые
 * команды выполняются на VPS; телефон лишь зеркалит StateFlow существующих экранов.
 */
object RemotePanel {
    const val BASE_URL = "https://a65.aniigb.ru"
    private const val POLL_MS = 5_000L
    private const val MAX_BODY = 16L * 1024L * 1024L

    data class Connection(
        val online: Boolean = false,
        val connecting: Boolean = false,
        val polling: Boolean = true,
        val lastSuccessMs: Long = 0L,
        val uptimeSec: Long = 0L,
        val error: String = "",
    )

    data class TrafficRow(
        val id: String,
        val label: String,
        val calls: Long,
        val upBytes: Long,
        val downBytes: Long,
        val lastAtMs: Long,
    ) { val totalBytes: Long get() = upBytes + downBytes }

    data class ServerStatus(
        val nowMs: Long,
        val contours: Map<String, JSONObject>,
        val traffic: List<TrafficRow>,
    )

    private val _connection = MutableStateFlow(Connection())
    val connection: StateFlow<Connection> = _connection
    private val _status = MutableStateFlow<ServerStatus?>(null)
    val status: StateFlow<ServerStatus?> = _status

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshMutex = Mutex()
    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()

    @Volatile private var prefs: Prefs? = null
    @Volatile private var started = false

    @Synchronized
    fun init(context: Context) {
        if (started) return
        started = true
        prefs = PrefsAndroid.from(context.applicationContext)
        scope.launch {
            while (isActive) {
                if (_connection.value.polling) refreshNow()
                delay(POLL_MS)
            }
        }
    }

    fun reconfigure() { scope.launch { refreshNow() } }

    fun setPolling(enabled: Boolean) {
        _connection.value = _connection.value.copy(polling = enabled)
        if (enabled) reconfigure()
    }

    suspend fun refreshNow() = refreshMutex.withLock {
        val p = prefs ?: return@withLock
        if (p.panelToken.isBlank()) {
            _connection.value = _connection.value.copy(online = false, connecting = false,
                error = "Введите токен пульта в Настройках")
            return@withLock
        }
        _connection.value = _connection.value.copy(connecting = true)
        try {
            // Сначала полные снимки ботов, затем общий статус. Любой сбой виден
            // пользователю; прежний снимок остаётся на экране с пометкой потери связи.
            val ihg = request("/api/ihg")
            applyIhg(ihg)
            val ihg1 = request("/api/ihg1")
            applyIhg1(ihg1)
            val acta = request("/api/acta")
            applyActa(acta)
            val root = request("/api/status")
            val parsed = parseStatus(root)
            _status.value = parsed
            parsed.contours["brain"]?.optJSONObject("remote")?.let {
                ActaBrainManager.get().applyRemoteUi(it)
            }
            _connection.value = _connection.value.copy(
                online = true, connecting = false, lastSuccessMs = System.currentTimeMillis(),
                uptimeSec = root.optLong("uptimeSec"), error = "",
            )
        } catch (t: Throwable) {
            _connection.value = _connection.value.copy(online = false, connecting = false,
                error = t.message?.take(240) ?: t.javaClass.simpleName)
        }
    }

    /** Команда на VPS + немедленное обновление зеркала. Секрет в ответ не пишем. */
    suspend fun post(
        path: String,
        params: Map<String, String> = emptyMap(),
        body: JSONObject? = null,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            request(path, "POST", params, body)
            Unit
        }.onSuccess { refreshNow() }
    }

    /** Read-only ответ пульта без автоматического повторного опроса и без изменения конфигурации. */
    suspend fun postForJson(
        path: String,
        params: Map<String, String> = emptyMap(),
        body: JSONObject? = null,
    ): Result<JSONObject> = withContext(Dispatchers.IO) {
        runCatching { request(path, "POST", params, body) }
    }

    private fun parseStatus(root: JSONObject): ServerStatus {
        val contours = mutableMapOf<String, JSONObject>()
        val ca = root.optJSONArray("contours") ?: JSONArray()
        for (i in 0 until ca.length()) {
            val o = ca.optJSONObject(i) ?: continue
            contours[o.optString("id")] = o
        }
        val traffic = mutableListOf<TrafficRow>()
        val ta = root.optJSONArray("traffic") ?: JSONArray()
        for (i in 0 until ta.length()) {
            val o = ta.optJSONObject(i) ?: continue
            traffic += TrafficRow(o.optString("id"), o.optString("label"), o.optLong("calls"),
                o.optLong("up"), o.optLong("down"), o.optLong("lastAt"))
        }
        return ServerStatus(root.optLong("nowMs"), contours, traffic)
    }

    private fun applyIhg(root: JSONObject) {
        val items = mutableListOf<Pair<Ihg3Config, Ihg3State>>()
        val bots = root.optJSONArray("bots") ?: JSONArray()
        for (i in 0 until bots.length()) {
            val row = bots.optJSONObject(i) ?: continue
            val config = ihg3ConfigFromJson(row.getJSONObject("config"))
            val state = row.optJSONObject("state")?.let {
                ihg3StateFromJson(it.toString(), config.paperEquityUsdt)
            } ?: Ihg3State(botId = config.id, symbol = config.symbol, equity = config.paperEquityUsdt)
            items += config to state
        }
        val shared = stringList(root.optJSONArray("events"))
        val botEvents = mutableMapOf<String, List<String>>()
        root.optJSONObject("botEvents")?.let { all ->
            all.keys().forEach { id -> botEvents[id] = stringList(all.optJSONArray(id)) }
        }
        val manager = Ihg3Manager.get()
        manager.applyRemoteSnapshot(items, shared, botEvents)
        val scanner = root.optJSONObject("scanner")
        val tasks = mutableListOf<com.cryptobot.app.engine.Ihg3ScanStatus>()
        val ta = scanner?.optJSONArray("tasks") ?: JSONArray()
        for (i in 0 until ta.length()) tasks += ihg3ScanStatusFromJson(ta.getJSONObject(i))
        val snapshots = mutableMapOf<String, com.cryptobot.app.engine.Ihg3Snapshot>()
        scanner?.optJSONObject("snapshots")?.let { all ->
            all.keys().forEach { id ->
                all.optJSONObject(id)?.let { snapshots[id] = ihg3SnapshotFromJson(it) }
            }
        }
        manager.scanner().applyRemoteSnapshot(tasks, snapshots)
    }

    private fun applyIhg1(root: JSONObject) {
        val items = mutableListOf<Pair<Ihg1Config, Ihg1State>>()
        val bots = root.optJSONArray("bots") ?: JSONArray()
        for (i in 0 until bots.length()) {
            val row = bots.optJSONObject(i) ?: continue
            val config = ihg1ConfigFromJson(row.getJSONObject("config"))
            val state = row.optJSONObject("state")?.let {
                ihg1StateFromJson(it.toString(), config.paperEquityUsdt)
            } ?: Ihg1State(botId = config.id, symbol = config.symbol, equity = config.paperEquityUsdt)
            items += config to state
        }
        val shared = stringList(root.optJSONArray("events"))
        val botEvents = mutableMapOf<String, List<String>>()
        root.optJSONObject("botEvents")?.let { all ->
            all.keys().forEach { id -> botEvents[id] = stringList(all.optJSONArray(id)) }
        }
        val manager = Ihg1Manager.get()
        manager.applyRemoteSnapshot(items, shared, botEvents)
        val scanner = root.optJSONObject("scanner")
        val tasks = mutableListOf<com.cryptobot.app.engine.Ihg1ScanStatus>()
        val ta = scanner?.optJSONArray("tasks") ?: JSONArray()
        for (i in 0 until ta.length()) tasks += ihg1ScanStatusFromJson(ta.getJSONObject(i))
        val snapshots = mutableMapOf<String, com.cryptobot.app.engine.Ihg1Snapshot>()
        scanner?.optJSONObject("snapshots")?.let { all ->
            all.keys().forEach { id -> all.optJSONObject(id)?.let { snapshots[id] = ihg1SnapshotFromJson(it) } }
        }
        manager.scanner().applyRemoteSnapshot(tasks, snapshots)
    }

    private fun applyActa(root: JSONObject) {
        val items = mutableListOf<Pair<ActaConfig, JSONObject>>()
        val bots = root.optJSONArray("bots") ?: JSONArray()
        for (i in 0 until bots.length()) {
            val row = bots.optJSONObject(i) ?: continue
            val config = actaConfigFromJson(row.getJSONObject("config"))
            val state = row.optJSONObject("state") ?: JSONObject().put("status", "IDLE")
            items += config to state
        }
        ActaBotManager.get().applyRemoteSnapshot(items, stringList(root.optJSONArray("events")))
    }

    private fun stringList(a: JSONArray?): List<String> {
        if (a == null) return emptyList()
        return (0 until a.length()).map { a.optString(it) }
    }

    private fun request(
        path: String,
        method: String = "GET",
        params: Map<String, String> = emptyMap(),
        body: JSONObject? = null,
    ): JSONObject {
        val p = prefs ?: error("Клиент пульта не инициализирован")
        val token = p.panelToken
        if (token.isBlank()) error("Нет токена пульта")
        val url = (BASE_URL + path).toHttpUrl().newBuilder().apply {
            params.forEach { (k, v) -> addQueryParameter(k, v) }
        }.build()
        val request = Request.Builder().url(url)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .header("Cache-Control", "no-cache")
            .apply {
                if (method == "POST") {
                    val payload = (body ?: JSONObject()).toString()
                    post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                }
            }
            .build()
        client.newCall(request).execute().use { response ->
            val raw = response.body?.string() ?: ""
            if (raw.length > MAX_BODY) error("Снимок сервера слишком большой")
            val json = runCatching { JSONObject(raw) }.getOrElse {
                throw IOException("HTTP ${response.code}: не JSON от сервера")
            }
            if (!response.isSuccessful) {
                val message = json.optString("error").ifBlank { "HTTP ${response.code}" }
                throw IOException(message)
            }
            return json
        }
    }
}
