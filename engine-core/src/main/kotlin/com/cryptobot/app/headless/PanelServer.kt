package com.cryptobot.app.headless

import com.cryptobot.app.Platform
import com.cryptobot.app.bybit.BybitApi
import com.cryptobot.app.bybit.BybitEnv
import com.cryptobot.app.capsule.B1Capsule
import com.cryptobot.app.capsule.B2Capsule
import com.cryptobot.app.capsule.B3Capsule
import com.cryptobot.app.capsule.B4Capsule
import com.cryptobot.app.data.ActaConfig
import com.cryptobot.app.data.TrafficMeter
import com.cryptobot.app.engine.ActaBotManager
import com.cryptobot.app.engine.ActaBrainManager
import com.cryptobot.app.engine.IHG3_ALGORITHM
import com.cryptobot.app.engine.Ihg3Config
import com.cryptobot.app.engine.Ihg3Grid
import com.cryptobot.app.engine.Ihg3Manager
import com.cryptobot.app.engine.Ihg1Config
import com.cryptobot.app.engine.Ihg1Manager
import com.cryptobot.app.engine.ScannerOrderEngine
import com.cryptobot.app.engine.ihgLeverageError
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * R422 «ПУЛЬТ»: мини-панель движка на 127.0.0.1:8080 — наружу смотрит только
 * через Cloudflare Tunnel (a65.aniigb.ru), порт в UFW не открывается.
 *
 * Доступ: токен из <workDir>/.panel-token (создаётся установщиком туннеля,
 * chmod 600; в лог/чат не печатается). Страница хранит токен в localStorage
 * браузера и шлёт Authorization: Bearer. Без валидного токена API — 401.
 *
 * Тумблеры — те же Prefs-ключи, что читают петли контуров: переключение
 * действует живьём, без рестарта (петли перечитывают Prefs каждый проход).
 *
 * Б1 «ПУЛЬТ-МАСТЕР»: состав ботов IHG/АЦТА рождается на сервере —
 * добавление монеты (валидация пары на MAINNET), старт/стоп/удаление.
 * Все новые боты — paperMode=true принудительно (SIM-only доктрина).
 */
object PanelServer {

    @Volatile private var server: HttpServer? = null
    @Volatile private var token: String = ""
    private val startedAtMs = System.currentTimeMillis()

    fun start(workDir: File, log: (String) -> Unit) {
        if (server != null) return
        val tokenFile = File(workDir, ".panel-token")
        if (!tokenFile.isFile || tokenFile.readText().trim().length < 16) {
            log("ПАНЕЛЬ: нет валидного .panel-token — пульт выключен (создаётся установщиком туннеля)")
            return
        }
        token = tokenFile.readText().trim()
        val srv = HttpServer.create(InetSocketAddress("127.0.0.1", 8080), 16)
        srv.createContext("/api/status") { ex -> guarded(ex) { respond(ex, 200, statusJson(), "application/json; charset=utf-8") } }
        srv.createContext("/api/toggle") { ex -> guarded(ex) { handleToggle(ex) } }
        srv.createContext("/api/b1") { ex -> guarded(ex) { handleB1(ex) } }
        srv.createContext("/api/b2") { ex -> guarded(ex) { handleB2(ex) } }
        srv.createContext("/api/b3") { ex -> guarded(ex) { handleB3(ex) } }
        srv.createContext("/api/import") { ex -> guarded(ex) { handleImport(ex) } }
        srv.createContext("/api/restart") { ex -> guarded(ex) { handleRestart(ex) } }
        srv.createContext("/api/ihg") { ex -> guarded(ex) { handleIhg(ex) } }
        srv.createContext("/api/ihg1") { ex -> guarded(ex) { handleIhg1(ex) } }
        srv.createContext("/api/acta") { ex -> guarded(ex) { handleActa(ex) } }
        srv.createContext("/api/brain") { ex -> guarded(ex) { handleBrain(ex) } }
        srv.createContext("/") { ex -> respond(ex, 200, INDEX_HTML, "text/html; charset=utf-8") }
        srv.executor = java.util.concurrent.Executors.newCachedThreadPool { r ->
            Thread(r, "panel-http").apply { isDaemon = true }
        }
        srv.start()
        server = srv
        log("ПАНЕЛЬ: пульт слушает 127.0.0.1:8080 (доступ по токену, наружу — Cloudflare Tunnel)")
    }

    // ---------------- auth ----------------

    private fun guarded(ex: HttpExchange, block: () -> Unit) {
        try {
            if (!authorized(ex)) {
                respond(ex, 401, "{\"error\":\"unauthorized\"}", "application/json; charset=utf-8")
                return
            }
            block()
        } catch (t: Throwable) {
            runCatching {
                respond(ex, 500, "{\"error\":\"${esc(t.javaClass.simpleName)}\"}", "application/json; charset=utf-8")
            }
        } finally {
            ex.close()
        }
    }

    private fun authorized(ex: HttpExchange): Boolean {
        val h = ex.requestHeaders.getFirst("Authorization")
        if (h == "Bearer $token") return true
        val q = ex.requestURI.rawQuery ?: return false
        return q.split("&").any {
            it.startsWith("token=") &&
                it.removePrefix("token=").let { v -> URLDecoder.decode(v, Charsets.UTF_8) } == token
        }
    }

    private fun respond(ex: HttpExchange, code: Int, body: String, contentType: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        ex.responseHeaders.set("Content-Type", contentType)
        ex.responseHeaders.set("Cache-Control", "no-store")
        ex.sendResponseHeaders(code, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    // ---------------- toggle ----------------

    private fun handleToggle(ex: HttpExchange) {
        if (ex.requestMethod != "POST") {
            respond(ex, 405, "{\"error\":\"method\"}", "application/json; charset=utf-8"); return
        }
        val q = ex.requestURI.rawQuery ?: ""
        val params = q.split("&").filter { it.contains("=") }
            .associate { it.substringBefore("=") to it.substringAfter("=") }
        val id = params["id"] ?: ""
        val v = params["v"] == "1"
        val prefs = Platform.prefs()
        val ok = when (id) {
            "b1" -> { prefs.b1CapsuleEnabled = v; true }
            "b2" -> { prefs.b2cEnabled = v; true }
            "b3" -> { prefs.b3cEnabled = v; true }
            "b4" -> { prefs.b4cEnabled = v; true }
            "brain" -> { prefs.brainEnabled = v; true }
            else -> false
        }
        if (ok) respond(ex, 200, "{\"ok\":true,\"id\":\"${esc(id)}\",\"enabled\":$v}", "application/json; charset=utf-8")
        else respond(ex, 400, "{\"error\":\"unknown contour\"}", "application/json; charset=utf-8")
    }

    // ---------------- Б1 Pump/Dump: слоты, риск, ручной скан ----------------

    private fun handleB1(ex: HttpExchange) {
        if (ex.requestMethod != "POST") {
            respond(ex, 405, "{\"error\":\"method\"}", "application/json; charset=utf-8"); return
        }
        val params = (ex.requestURI.rawQuery ?: "").split("&").filter { it.contains("=") }
            .associate { it.substringBefore("=") to it.substringAfter("=") }
        val p = Platform.prefs()
        when (params["action"] ?: "set") {
            "scan" -> B1Capsule.requestScan()
            "set" -> {
                params["slots"]?.toIntOrNull()?.let { p.b1cMaxOpen = it.coerceIn(1, 5) }
                params["risk"]?.toDoubleOrNull()?.takeIf { it.isFinite() }
                    ?.let { p.b1cPumpRiskPct = it.coerceIn(0.1, 2.0) }
            }
            else -> { respond(ex, 400, "{\"error\":\"unknown action\"}", "application/json; charset=utf-8"); return }
        }
        respond(ex, 200, JSONObject().put("ok", true).put("maxOpen", p.b1cMaxOpen)
            .put("riskPct", p.b1cPumpRiskPct).put("freeSlots", B1Capsule.freeSlots()).toString(),
            "application/json; charset=utf-8")
    }

    // ---------------- Б2 VWAP/EMA: equity, маржа, слоты и ручное закрытие ----------------

    private fun handleB2(ex: HttpExchange) {
        if (ex.requestMethod != "POST") { jsonError(ex, 405, "method"); return }
        val p = Platform.prefs()
        when (queryParam(ex, "action") ?: "set") {
            "set" -> {
                queryParam(ex, "equity")?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }?.let {
                    p.b2cDepositManualUsdt = it.coerceAtMost(1_000_000_000.0)
                    p.b2cDepositAuto = false
                }
                queryParam(ex, "margin")?.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }?.let {
                    p.b2cMarginManualUsdt = it.coerceAtMost(1_000_000_000.0)
                }
                queryParam(ex, "slots")?.toIntOrNull()?.let { p.b2cMaxOpen = it.coerceIn(1, 4) }
                respond(ex, 200, JSONObject().put("ok", true)
                    .put("equityManual", p.b2cDepositManualUsdt)
                    .put("marginPerTrade", p.b2cMarginManualUsdt)
                    .put("maxOpen", p.b2cMaxOpen).toString(), "application/json; charset=utf-8")
            }
            "close" -> {
                val id = queryParam(ex, "id")?.takeIf { it.isNotBlank() }
                    ?: run { jsonError(ex, 400, "position id required"); return }
                val closed = runCatching {
                    runBlocking { withTimeoutOrNull(15_000) { B2Capsule.manualClose(p, id) } }
                }.getOrNull() == true
                if (!closed) { jsonError(ex, 409, "Позиция уже закрыта или свежая MAINNET-цена недоступна"); return }
                respond(ex, 200, JSONObject().put("ok", true).put("closed", id).toString(),
                    "application/json; charset=utf-8")
            }
            else -> jsonError(ex, 400, "unknown action")
        }
    }

    // ---------------- Б3 AEGIS: equity, риск, плечо, дневной стоп, слоты ----------------

    private fun handleB3(ex: HttpExchange) {
        if (ex.requestMethod != "POST") { jsonError(ex, 405, "method"); return }
        val p = Platform.prefs()
        when (queryParam(ex, "action") ?: "set") {
            "set" -> {
                queryParam(ex, "equity")?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }?.let {
                    p.b3cDepositManualUsdt = it.coerceAtMost(1_000_000_000.0); p.b3cDepositAuto = false
                }
                queryParam(ex, "risk")?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }?.let {
                    p.b3cRiskPct = (it / 100.0).coerceIn(0.0015, 0.008)
                }
                queryParam(ex, "leverage")?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }?.let {
                    p.b3cMaxLeverage = it.coerceIn(1.0, 100.0)
                }
                queryParam(ex, "dailyLoss")?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }?.let {
                    p.b3cDailyLossPct = when {
                        it <= 1.25 -> 0.01; it <= 1.75 -> 0.015; else -> 0.02
                    }
                }
                queryParam(ex, "slots")?.toIntOrNull()?.let { p.b3cMaxOpen = it.coerceIn(1, 2) }
                respond(ex, 200, JSONObject().put("ok", true)
                    .put("equityManual", p.b3cDepositManualUsdt).put("riskPct", p.b3cRiskPct * 100.0)
                    .put("maxLeverage", p.b3cMaxLeverage).put("dailyLossPct", p.b3cDailyLossPct * 100.0)
                    .put("maxOpen", p.b3cMaxOpen).toString(), "application/json; charset=utf-8")
            }
            "close" -> {
                val id = queryParam(ex, "id")?.takeIf { it.isNotBlank() }
                    ?: run { jsonError(ex, 400, "position id required"); return }
                val closed = runCatching {
                    runBlocking { withTimeoutOrNull(15_000) { B3Capsule.manualClose(p, id) } }
                }.getOrNull() == true
                if (!closed) { jsonError(ex, 409, "Позиция уже закрыта или свежая MAINNET-цена недоступна"); return }
                respond(ex, 200, JSONObject().put("ok", true).put("closed", id).toString(),
                    "application/json; charset=utf-8")
            }
            else -> jsonError(ex, 400, "unknown action")
        }
    }

    // ---------------- import / restart (перенос конфигов телефон→сервер) ----------------

    /** Ключи, которые НЕ переезжают: секреты, среда, LIVE-рубильники, флаги платформы. */
    private val IMPORT_BLOCKLIST = setOf(
        "apiKey", "apiSecret", "environment", "testnet",
        "liveTradingEnabled", "insecureStorage",
    )

    private fun handleImport(ex: HttpExchange) {
        if (ex.requestMethod != "POST") {
            respond(ex, 405, "{\"error\":\"method\"}", "application/json; charset=utf-8"); return
        }
        val body = ex.requestBody.readBytes().toString(Charsets.UTF_8)
        if (body.length > 512 * 1024) {
            respond(ex, 413, "{\"error\":\"too large\"}", "application/json; charset=utf-8"); return
        }
        val root = runCatching { org.json.JSONObject(body) }.getOrNull()
            ?: run { respond(ex, 400, "{\"error\":\"bad json\"}", "application/json; charset=utf-8"); return }
        val plain = root.optJSONObject("plain")
            ?: run { respond(ex, 400, "{\"error\":\"нет объекта plain\"}", "application/json; charset=utf-8"); return }
        val entries = LinkedHashMap<String, Any?>()
        plain.keys().forEach { k ->
            val v = plain.get(k)
            entries[k] = when (v) {
                is String, is Boolean, is Int, is Long, is Double -> v
                is Float -> v.toDouble()
                is org.json.JSONArray -> buildSet<String> { (0 until v.length()).forEach { add(v.getString(it)) } }
                org.json.JSONObject.NULL -> null
                else -> null
            }
        }
        val imported = Platform.prefs().importPlain(entries, IMPORT_BLOCKLIST)
        respond(ex, 200,
            "{\"ok\":true,\"imported\":$imported,\"skipped\":${entries.size - imported}}",
            "application/json; charset=utf-8")
    }

    /** Мягкий перезапуск: systemd (Restart=always) поднимает движок с новыми конфигами. */
    private fun handleRestart(ex: HttpExchange) {
        if (ex.requestMethod != "POST") {
            respond(ex, 405, "{\"error\":\"method\"}", "application/json; charset=utf-8"); return
        }
        respond(ex, 200, "{\"ok\":true,\"restartInSec\":2}", "application/json; charset=utf-8")
        Thread {
            Thread.sleep(2000)
            kotlin.system.exitProcess(0)
        }.apply { isDaemon = true; name = "panel-restart" }.start()
    }

    // ---------------- состав ботов IHG / АЦТА (пульт-мастер, Б1) ----------------

    private fun queryParam(ex: HttpExchange, name: String): String? =
        (ex.requestURI.rawQuery ?: "").split("&").filter { it.contains("=") }
            .firstOrNull { it.substringBefore("=") == name }?.substringAfter("=")

    private fun jsonError(ex: HttpExchange, code: Int, message: String) {
        respond(ex, code, "{\"error\":\"" + esc(message) + "\"}", "application/json; charset=utf-8")
    }

    private fun readJsonBody(ex: HttpExchange, maxBytes: Int): org.json.JSONObject? {
        val body = ex.requestBody.readBytes().toString(Charsets.UTF_8)
        if (body.length > maxBytes) { jsonError(ex, 413, "too large"); return null }
        val o = runCatching { org.json.JSONObject(body) }.getOrNull()
        if (o == null) jsonError(ex, 400, "bad json")
        return o
    }

    private fun validSymbol(raw: String): String? =
        raw.trim().uppercase().takeIf { it.matches(Regex("[A-Z0-9]{2,20}USDT")) }

    /** Публичная проверка: пара существует и торгуется на Bybit MAINNET. */
    private fun instrumentTrading(symbol: String): Boolean = runCatching {
        runBlocking {
            withTimeoutOrNull(12_000) {
                BybitApi("", "", BybitEnv.MAINNET).instrumentRules(symbol)
            }
        } != null
    }.getOrDefault(false)

    private fun instrumentMaxLeverage(symbol: String): Int? = runCatching {
        runBlocking {
            withTimeoutOrNull(12_000) {
                BybitApi("", "", BybitEnv.MAINNET).maxLeverage(symbol)
            }
        }
    }.getOrNull()

    private fun handleIhg(ex: HttpExchange) {
        if (ex.requestMethod == "GET") {
            respond(ex, 200, ihgListJson(), "application/json; charset=utf-8"); return
        }
        if (ex.requestMethod != "POST") { jsonError(ex, 405, "method"); return }
        val mgr = Ihg3Manager.get()
        when (queryParam(ex, "action")) {
            "add" -> {
                val o = readJsonBody(ex, 8 * 1024) ?: return
                val sym = validSymbol(o.optString("symbol"))
                    ?: run { jsonError(ex, 400, "символ в формате XXXUSDT"); return }
                if (mgr.bots.value.any { it.symbol == sym }) {
                    jsonError(ex, 400, "$sym уже есть в составе"); return
                }
                if (!instrumentTrading(sym)) {
                    jsonError(ex, 400, "$sym не найден на Bybit MAINNET (опечатка или пара не торгуется)"); return
                }
                val requestedLeverage = o.optInt("leverage", 5)
                ihgLeverageError(requestedLeverage, instrumentMaxLeverage(sym))?.let {
                    jsonError(ex, 400, it); return
                }
                val cfg = Ihg3Config(
                    id = "ihg-" + UUID.randomUUID().toString().take(8),
                    symbol = sym, paperMode = true,
                    paperEquityUsdt = o.optDouble("paperEquityUsdt", 1000.0),
                    marginPerLegUsdt = o.optDouble("marginPerLegUsdt", 0.0),
                    baseQtyPerLeg = o.optDouble("baseQtyPerLeg", 0.0), autoRiskSizing = o.optBoolean("autoRiskSizing", true),
                    leverage = o.optInt("leverage", 5),
                    levels = o.optInt("levels", Ihg3Grid.DEFAULT_LEVELS), legEquityPct = 0.25,
                    gridStepPct = o.optDouble("gridStepPct", 0.5),
                    basketTargetPct = o.optDouble("basketTargetPct", 0.5),
                    stepAtrMult = o.optDouble("stepAtrMult", 0.5),
                    stopAtrMult = o.optDouble("stopAtrMult", 1.5),
                    tpAtrMult = o.optDouble("tpAtrMult", 1.0),
                    maxCycleHours = o.optInt("maxCycleHours", 24),
                    dailyLossPct = o.optDouble("dailyLossPct", 1.0),
                    grossMarginPct = o.optDouble("grossMarginPct", 35.0),
                    symbolMarginPct = o.optDouble("symbolMarginPct", 20.0),
                    campaignRiskPct = o.optDouble("campaignRiskPct", 0.25),
                    runnerRiskShare = o.optDouble("runnerRiskShare", 0.30),
                    gridTargetNetTpUsdt = o.optDouble("gridTargetNetTpUsdt", 0.0),
                    gridMode = o.optString("gridMode", "NEUTRAL"), directionAuto = o.optBoolean("directionAuto", false),
                    bandAtrMult = o.optDouble("bandAtrMult", 2.0),
                    breakoutAtrMult = o.optDouble("breakoutAtrMult", 0.5), activationPrice = o.optDouble("activationPrice", 0.0),
                    maxLossUsdt = o.optDouble("maxLossUsdt", 100.0), closeOnStop = o.optBoolean("closeOnStop", false),
                    gridSpacing = o.optString("gridSpacing", "LOG"), followMode = o.optString("followMode", "FLAT_ONLY"),
                    followUpLimit = o.optDouble("followUpLimit", 0.0), followDownLimit = o.optDouble("followDownLimit", 0.0),
                    trailingExit = o.optBoolean("trailingExit", false), trailingPct = o.optDouble("trailingPct", 0.5),
                    reinvest = o.optBoolean("reinvest", false),
                    campaignTakeProfitUsdt = o.optDouble("campaignTakeProfitUsdt", 0.0),
                    maxDrawdownUsdt = o.optDouble("maxDrawdownUsdt", 0.0),
                    stopAbovePrice = o.optDouble("stopAbovePrice", 0.0), stopBelowPrice = o.optDouble("stopBelowPrice", 0.0),
                    stopInNeutral = o.optBoolean("stopInNeutral", false),
                    gridStyle = o.optString("gridStyle", "GCX"),
                    algorithm = IHG3_ALGORITHM,
                ).normalized()
                if (mgr.addBot(cfg)) {
                    respond(ex, 200, "{\"ok\":true,\"symbol\":\"$sym\"}", "application/json; charset=utf-8")
                } else jsonError(ex, 400, "движок отклонил добавление (дубликат/невалид)")
            }
            "update" -> {
                val id = queryParam(ex, "id") ?: ""
                val old = mgr.bots.value.firstOrNull { it.id == id }
                    ?: run { jsonError(ex, 404, "бот не найден"); return }
                val o = readJsonBody(ex, 8 * 1024) ?: return
                val requestedLeverage = o.optInt("leverage", old.leverage)
                ihgLeverageError(requestedLeverage, instrumentMaxLeverage(old.symbol))?.let {
                    jsonError(ex, 400, it); return
                }
                val cfg = runCatching {
                    com.cryptobot.app.engine.ihg3ConfigFromJson(o).copy(id = id, symbol = old.symbol, paperMode = true)
                }.getOrNull() ?: run { jsonError(ex, 400, "невалидная конфигурация"); return }
                if (mgr.updateBot(cfg)) respond(ex, 200, "{\"ok\":true}", "application/json; charset=utf-8")
                else jsonError(ex, 400, "движок отклонил обновление")
            }
            "start" -> {
                val id = queryParam(ex, "id") ?: ""
                if (mgr.startBot(id)) {
                    respond(ex, 200, "{\"ok\":true}", "application/json; charset=utf-8")
                } else jsonError(ex, 400, "бот не найден или старт запрещён (LIVE-гейт)")
            }
            "stop" -> {
                mgr.stopBot(queryParam(ex, "id") ?: "")
                respond(ex, 200, "{\"ok\":true}", "application/json; charset=utf-8")
            }
            "close" -> {
                val id = queryParam(ex, "id") ?: ""
                val cfg = mgr.bots.value.firstOrNull { it.id == id }
                    ?: run { jsonError(ex, 404, "бот не найден"); return }
                val price = runCatching {
                    runBlocking {
                        withTimeoutOrNull(15_000) {
                            BybitApi("", "", BybitEnv.MAINNET).tickers(symbol = cfg.symbol)
                                .firstOrNull()?.lastPrice?.takeIf { it > 0 }
                        }
                    }
                }.getOrNull()
                if (price == null) { jsonError(ex, 409, "нет свежей MAINNET-цены; корзина не изменена"); return }
                if (mgr.manualClose(id, price)) respond(ex, 200, "{\"ok\":true}", "application/json; charset=utf-8")
                else jsonError(ex, 409, "нет открытой корзины или входных ордеров")
            }
            "clear-stats" -> {
                val id = queryParam(ex, "id") ?: ""
                if (mgr.clearStatistics(id)) respond(ex, 200, "{\"ok\":true}", "application/json; charset=utf-8")
                else jsonError(ex, 400, "бот не найден или статистика не сохранена")
            }
            "advise" -> {
                val id = queryParam(ex, "id") ?: ""
                val cfg = mgr.bots.value.firstOrNull { it.id == id }
                    ?: run { jsonError(ex, 404, "бот не найден"); return }
                val state = mgr.statesOf(id)?.value
                    ?: run { jsonError(ex, 404, "состояние бота не найдено"); return }
                val local = com.cryptobot.app.engine.Ihg3Advisor.analyze(cfg, state, mgr.scanner().snapshot(id))
                val advice = IhgAiAdvisor.enrich(local)
                respond(ex, 200, JSONObject().put("ok", true).put("advice", advice).toString(),
                    "application/json; charset=utf-8")
            }
            "refresh" -> {
                val id = queryParam(ex, "id") ?: ""
                val ok = runCatching {
                    runBlocking { withTimeoutOrNull(25_000) { mgr.scanner().refreshTaskNow(id) } }
                }.getOrNull()
                if (ok == true) respond(ex, 200, "{\"ok\":true}", "application/json; charset=utf-8")
                else jsonError(ex, 400, "задание не найдено или обновление не удалось")
            }
            "remove" -> {
                val id = queryParam(ex, "id") ?: ""
                if (mgr.removeBot(id)) {
                    respond(ex, 200, "{\"ok\":true}", "application/json; charset=utf-8")
                } else jsonError(ex, 400, "удаление запрещено: бот не найден или есть открытая корзина")
            }
            else -> jsonError(ex, 400, "unknown action")
        }
    }

    private fun ihgListJson(): String {
        val mgr = Ihg3Manager.get()
        val root = org.json.JSONObject()
        val bots = org.json.JSONArray()
        mgr.bots.value.forEach { c ->
            val st = mgr.statesOf(c.id)?.value
            bots.put(org.json.JSONObject().apply {
                put("id", c.id); put("symbol", c.symbol)
                put("running", st?.running == true); put("phase", st?.phase?.name ?: "—")
                put("equity", r4(st?.equity ?: c.paperEquityUsdt))
                put("floating", r4(st?.floatingPnl ?: 0.0)); put("dayNet", r4(st?.dayNetPnl ?: 0.0))
                put("openLegs", st?.legs?.count { it.openPosition } ?: 0); put("leverage", c.leverage)
                put("config", com.cryptobot.app.engine.ihg3ConfigToJson(c))
                if (st != null) put("state", org.json.JSONObject(com.cryptobot.app.engine.ihg3StateToJson(st)))
            })
        }
        root.put("bots", bots); root.put("events", org.json.JSONArray(mgr.events.value))
        root.put("botEvents", org.json.JSONObject().apply {
            mgr.botEvents.value.forEach { (id, lines) -> put(id, org.json.JSONArray(lines)) }
        })
        val scanner = mgr.scanner()
        root.put("scanner", org.json.JSONObject().apply {
            put("tasks", org.json.JSONArray().also { a ->
                scanner.status.value.tasks.forEach { a.put(com.cryptobot.app.engine.ihg3ScanStatusToJson(it)) }
            })
            put("snapshots", org.json.JSONObject().apply {
                scanner.status.value.tasks.forEach { task ->
                    scanner.snapshot(task.task.botId)?.let {
                        put(task.task.botId, com.cryptobot.app.engine.ihg3SnapshotToJson(it))
                    }
                }
            })
        })
        return root.toString()
    }

    // ---------------- IHG1: полностью отдельный состав, API и снимки ----------------

    private fun handleIhg1(ex: HttpExchange) {
        if (ex.requestMethod == "GET") {
            respond(ex, 200, ihg1ListJson(), "application/json; charset=utf-8"); return
        }
        if (ex.requestMethod != "POST") { jsonError(ex, 405, "method"); return }
        val mgr = Ihg1Manager.get()
        when (queryParam(ex, "action")) {
            "add" -> {
                val o = readJsonBody(ex, 8 * 1024) ?: return
                val sym = validSymbol(o.optString("symbol"))
                    ?: run { jsonError(ex, 400, "символ в формате XXXUSDT"); return }
                if (mgr.bots.value.any { it.symbol == sym }) {
                    jsonError(ex, 400, "$sym уже есть в составе IHG1"); return
                }
                if (!instrumentTrading(sym)) {
                    jsonError(ex, 400, "$sym не найден на Bybit MAINNET"); return
                }
                val requestedLeverage = o.optInt("leverage", 10)
                ihgLeverageError(requestedLeverage, instrumentMaxLeverage(sym))?.let {
                    jsonError(ex, 400, it); return
                }
                val cfg = runCatching {
                    com.cryptobot.app.engine.ihg1ConfigFromJson(JSONObject(o.toString())
                        .put("id", "ihg1-" + UUID.randomUUID().toString().take(8)).put("symbol", sym))
                }.getOrNull() ?: run { jsonError(ex, 400, "невалидная конфигурация IHG1"); return }
                if (mgr.addBot(cfg)) respond(ex, 200, "{\"ok\":true,\"symbol\":\"$sym\"}", "application/json; charset=utf-8")
                else jsonError(ex, 400, "движок IHG1 отклонил добавление")
            }
            "update" -> {
                val id = queryParam(ex, "id") ?: ""
                val old = mgr.bots.value.firstOrNull { it.id == id }
                    ?: run { jsonError(ex, 404, "бот IHG1 не найден"); return }
                val o = readJsonBody(ex, 8 * 1024) ?: return
                val requestedLeverage = o.optInt("leverage", old.leverage)
                ihgLeverageError(requestedLeverage, instrumentMaxLeverage(old.symbol))?.let {
                    jsonError(ex, 400, it); return
                }
                val cfg = runCatching {
                    com.cryptobot.app.engine.ihg1ConfigFromJson(o).copy(id = id, symbol = old.symbol, paperMode = true)
                }.getOrNull() ?: run { jsonError(ex, 400, "невалидная конфигурация IHG1"); return }
                if (mgr.updateBot(cfg)) respond(ex, 200, "{\"ok\":true}", "application/json; charset=utf-8")
                else jsonError(ex, 400, "движок IHG1 отклонил обновление")
            }
            "start" -> {
                val id = queryParam(ex, "id") ?: ""
                if (mgr.startBot(id)) respond(ex, 200, "{\"ok\":true}", "application/json; charset=utf-8")
                else jsonError(ex, 400, "бот IHG1 не найден или старт запрещён")
            }
            "stop" -> {
                mgr.stopBot(queryParam(ex, "id") ?: "")
                respond(ex, 200, "{\"ok\":true}", "application/json; charset=utf-8")
            }
            "close" -> {
                val id = queryParam(ex, "id") ?: ""
                val cfg = mgr.bots.value.firstOrNull { it.id == id }
                    ?: run { jsonError(ex, 404, "бот IHG1 не найден"); return }
                val price = runCatching {
                    runBlocking {
                        withTimeoutOrNull(15_000) {
                            BybitApi("", "", BybitEnv.MAINNET).tickers(symbol = cfg.symbol)
                                .firstOrNull()?.lastPrice?.takeIf { it > 0 }
                        }
                    }
                }.getOrNull()
                if (price == null) { jsonError(ex, 409, "нет свежей MAINNET-цены; IHG1 не изменён"); return }
                if (mgr.manualClose(id, price)) respond(ex, 200, "{\"ok\":true}", "application/json; charset=utf-8")
                else jsonError(ex, 409, "нет открытой IHG1-корзины или заявок")
            }
            "refresh" -> {
                val id = queryParam(ex, "id") ?: ""
                val ok = runCatching {
                    runBlocking { withTimeoutOrNull(25_000) { mgr.scanner().refreshTaskNow(id) } }
                }.getOrNull()
                if (ok == true) respond(ex, 200, "{\"ok\":true}", "application/json; charset=utf-8")
                else jsonError(ex, 400, "задание IHG1 не найдено или обновление не удалось")
            }
            "remove" -> {
                val id = queryParam(ex, "id") ?: ""
                if (mgr.removeBot(id)) respond(ex, 200, "{\"ok\":true}", "application/json; charset=utf-8")
                else jsonError(ex, 400, "удаление запрещено: бот IHG1 не найден или есть открытая позиция")
            }
            else -> jsonError(ex, 400, "unknown action")
        }
    }

    private fun ihg1ListJson(): String {
        val mgr = Ihg1Manager.get()
        val root = JSONObject()
        val bots = org.json.JSONArray()
        mgr.bots.value.forEach { c ->
            val st = mgr.statesOf(c.id)?.value
            bots.put(JSONObject().apply {
                put("id", c.id); put("symbol", c.symbol); put("running", st?.running == true)
                put("phase", st?.phase?.name ?: "—"); put("equity", r4(st?.equity ?: c.paperEquityUsdt))
                put("floating", r4(st?.floatingPnl ?: 0.0)); put("dayNet", r4(st?.dayNetPnl ?: 0.0))
                put("openLegs", st?.openOrders()?.size ?: 0); put("leverage", c.leverage)
                put("config", com.cryptobot.app.engine.ihg1ConfigToJson(c))
                if (st != null) put("state", JSONObject(com.cryptobot.app.engine.ihg1StateToJson(st)))
            })
        }
        root.put("bots", bots); root.put("events", org.json.JSONArray(mgr.events.value))
        root.put("botEvents", JSONObject().apply {
            mgr.botEvents.value.forEach { (id, lines) -> put(id, org.json.JSONArray(lines)) }
        })
        val scanner = mgr.scanner()
        root.put("scanner", JSONObject().apply {
            put("tasks", org.json.JSONArray().also { a ->
                scanner.status.value.tasks.forEach { a.put(com.cryptobot.app.engine.ihg1ScanStatusToJson(it)) }
            })
            put("snapshots", JSONObject().apply {
                scanner.status.value.tasks.forEach { task ->
                    scanner.snapshot(task.task.botId)?.let {
                        put(task.task.botId, com.cryptobot.app.engine.ihg1SnapshotToJson(it))
                    }
                }
            })
        })
        return root.toString()
    }

    private fun handleActa(ex: HttpExchange) {
        if (ex.requestMethod == "GET") {
            respond(ex, 200, actaListJson(), "application/json; charset=utf-8"); return
        }
        if (ex.requestMethod != "POST") { jsonError(ex, 405, "method"); return }
        val mgr = ActaBotManager.get()
        when (queryParam(ex, "action")) {
            "add" -> {
                val o = readJsonBody(ex, 8 * 1024) ?: return
                val sym = validSymbol(o.optString("symbol"))
                    ?: run { jsonError(ex, 400, "символ в формате XXXUSDT"); return }
                if (mgr.bots.value.any { it.symbol == sym }) {
                    jsonError(ex, 400, "$sym уже есть в составе"); return
                }
                if (!instrumentTrading(sym)) {
                    jsonError(ex, 400, "$sym не найден на Bybit MAINNET (опечатка или пара не торгуется)"); return
                }
                val riskPct = (o.optDouble("riskPct", 0.75) / 100.0).coerceIn(0.005, 0.01)
                val target = o.optDouble("targetPnlUsdt", 0.0).takeIf { it > 0 }
                val cfg = ActaConfig(
                    id = "acta-" + UUID.randomUUID().toString().take(8),
                    symbol = sym, riskPct = riskPct,
                    rangeModuleOn = o.optBoolean("rangeModuleOn", false),
                    paperMode = true, targetPnlUsdt = target, plan = null,
                )
                mgr.addBot(cfg)
                respond(ex, 200, "{\"ok\":true,\"symbol\":\"$sym\"}", "application/json; charset=utf-8")
            }
            "start" -> {
                mgr.startBot(queryParam(ex, "id") ?: "")
                respond(ex, 200,
                    "{\"ok\":true,\"note\":\"старт инициирован — исход смотри в журнале АЦТА\"}",
                    "application/json; charset=utf-8")
            }
            "stop" -> {
                mgr.stopBot(queryParam(ex, "id") ?: "")
                respond(ex, 200, "{\"ok\":true}", "application/json; charset=utf-8")
            }
            "remove" -> {
                val id = queryParam(ex, "id") ?: ""
                if (mgr.statesOf(id)?.value?.pos?.isOpen == true) {
                    jsonError(ex, 400, "есть открытая позиция — сначала закрой её"); return
                }
                mgr.removeBot(id)
                respond(ex, 200, "{\"ok\":true}", "application/json; charset=utf-8")
            }
            else -> jsonError(ex, 400, "unknown action")
        }
    }

    private fun actaListJson(): String {
        val mgr = ActaBotManager.get()
        val root = org.json.JSONObject()
        val bots = org.json.JSONArray()
        mgr.bots.value.forEach { c ->
            val st = mgr.statesOf(c.id)?.value
            bots.put(org.json.JSONObject().apply {
                put("id", c.id); put("symbol", c.symbol); put("running", st?.status == "RUNNING")
                put("status", st?.status ?: "IDLE"); put("net", r4(st?.realizedNet ?: 0.0))
                put("pos", st?.pos?.isOpen == true); put("riskPct", c.riskPct * 100.0)
                put("rangeModuleOn", c.rangeModuleOn); put("targetPnlUsdt", c.targetPnlUsdt ?: 0.0)
                put("lastReject", st?.lastReject ?: "")
                put("config", com.cryptobot.app.data.actaConfigToJson(c))
                put("state", mgr.viewerStateJson(c.id) ?: org.json.JSONObject().put("status", "IDLE"))
            })
        }
        root.put("bots", bots); root.put("events", org.json.JSONArray(mgr.events.value))
        return root.toString()
    }

    private fun handleBrain(ex: HttpExchange) {
        if (ex.requestMethod != "POST") { jsonError(ex, 405, "method"); return }
        val prefs = Platform.prefs()
        when (queryParam(ex, "action")) {
            "set" -> {
                if (queryParam(ex, "live") == "1") {
                    jsonError(ex, 400, "LIVE через вьювер запрещён: отдельное решение после SIM-эпохи"); return
                }
                queryParam(ex, "enabled")?.let { prefs.brainEnabled = it == "1" }
                queryParam(ex, "autostart")?.let { prefs.brainAutostart = it == "1" }
                queryParam(ex, "slots")?.toIntOrNull()?.let { prefs.brainSlots = it.coerceIn(1, 3) }
                respond(ex, 200, "{\"ok\":true}", "application/json; charset=utf-8")
            }
            "reset" -> {
                ActaBrainManager.get().resetStatistics()
                respond(ex, 200, "{\"ok\":true}", "application/json; charset=utf-8")
            }
            else -> jsonError(ex, 400, "unknown action")
        }
    }

    // ---------------- status ----------------

    private fun statusJson(): String {
        val prefs = Platform.prefs()
        val sb = StringBuilder(4096)
        sb.append("{\"nowMs\":").append(System.currentTimeMillis())
            .append(",\"uptimeSec\":").append((System.currentTimeMillis() - startedAtMs) / 1000)
            .append(",\"contours\":[")
        capsuleJson(sb, "b1", "Б1 · Pump/Dump Reversal", prefs.b1CapsuleEnabled,
            B1Capsule.todayNet, B1Capsule.closedToday, B1Capsule.positionsCount(), B1Capsule.journal(),
            B1Capsule.panelExtra()).append(',')
        capsuleJson(sb, "b2", "Б2 · VWAP/EMA Pullback", prefs.b2cEnabled,
            B2Capsule.todayNet, B2Capsule.closedToday, B2Capsule.positions.size, B2Capsule.journal(),
            B2Capsule.panelExtra()).append(',')
        capsuleJson(sb, "b3", "Б3 · AEGIS Scalper", prefs.b3cEnabled,
            B3Capsule.todayNet, B3Capsule.closedToday, B3Capsule.positions.size, B3Capsule.journal(),
            B3Capsule.panelExtra()).append(',')
        capsuleJson(sb, "b4", "Б4 · Капсула", prefs.b4cEnabled,
            B4Capsule.todayNet, B4Capsule.closedToday, B4Capsule.positions.size, B4Capsule.journal()).append(',')
        ihgJson(sb).append(',')
        scanJson(sb).append(',')
        brainJson(sb, prefs.brainEnabled)
        sb.append("],\"traffic\":[")
        TrafficMeter.snapshotAll().forEachIndexed { i, r ->
            if (i > 0) sb.append(',')
            sb.append("{\"id\":\"").append(esc(r.id)).append("\",\"label\":\"").append(esc(r.label))
                .append("\",\"calls\":").append(r.calls)
                .append(",\"up\":").append(r.upBytes).append(",\"down\":").append(r.downBytes)
                .append(",\"lastAt\":").append(r.lastAtMs).append('}')
        }
        sb.append("]}")
        return sb.toString()
    }

    private fun capsuleJson(
        sb: StringBuilder, id: String, name: String, enabled: Boolean,
        todayNet: Double, closedToday: Int, positions: Int, journal: List<String>,
        extra: JSONObject? = null,
    ): StringBuilder {
        sb.append("{\"id\":\"").append(id).append("\",\"name\":\"").append(esc(name))
            .append("\",\"toggle\":true,\"enabled\":").append(enabled)
            .append(",\"todayNet\":").append(r4(todayNet))
            .append(",\"closedToday\":").append(closedToday)
            .append(",\"positions\":").append(positions)
        if (extra != null) {
            val keys = extra.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                sb.append(',').append(JSONObject.quote(key)).append(':')
                    .append(JSONObject.valueToString(extra.get(key)))
            }
        }
        sb.append(",\"journal\":[")
        journal.takeLast(15).forEachIndexed { i, line ->
            if (i > 0) sb.append(',')
            sb.append('\"').append(esc(line)).append('\"')
        }
        val cum = com.cryptobot.app.capsule.CapsuleCum.load(Platform.prefs(), id.uppercase())
        sb.append("],\"cum\":{")
            .append("\"net\":").append(r4(cum.net)).append(",\"closed\":").append(cum.closed)
            .append(",\"wins\":").append(cum.wins).append(",\"grossWin\":").append(r4(cum.grossWin))
            .append(",\"grossLoss\":").append(r4(cum.grossLoss)).append(",\"maxLossStreak\":").append(cum.maxLossStreak)
            .append(",\"tp1\":").append(cum.tp1).append(",\"tp2\":").append(cum.tp2).append(",\"tp3\":").append(cum.tp3)
            .append(",\"hist\":[")
        cum.hist.forEachIndexed { i, h ->
            if (i > 0) sb.append(',')
            sb.append('[').append(h.first).append(',').append(r4(h.second)).append(']')
        }
        return sb.append("]}}")
    }

    private fun ihgJson(sb: StringBuilder): StringBuilder {
        val mgr = Ihg3Manager.peek()
        val bots = mgr?.bots?.value ?: emptyList()
        val port = mgr?.simPortfolio?.value
        val events = mgr?.events?.value ?: emptyList()
        sb.append("{\"id\":\"ihg\",\"name\":\"IHG · сетки\",\"toggle\":false")
            .append(",\"bots\":").append(bots.size)
            .append(",\"equity\":").append(r4(port?.equity ?: 0.0))
            .append(",\"marginUsed\":").append(r4(port?.marginUsed ?: 0.0))
            .append(",\"positions\":").append(port?.positions ?: 0)
            .append(",\"journal\":[")
        events.takeLast(15).forEachIndexed { i, line ->
            if (i > 0) sb.append(',')
            sb.append('\"').append(esc(line)).append('\"')
        }
        return sb.append("]}")
    }

    private fun scanJson(sb: StringBuilder): StringBuilder {
        val eng = ScannerOrderEngine.peek()
        val orders = eng?.orders?.value ?: emptyList()
        val active = orders.count { it.status.isActive }
        sb.append("{\"id\":\"scan\",\"name\":\"Сканер-ордера\",\"toggle\":false")
            .append(",\"ordersActive\":").append(active)
            .append(",\"ordersTotal\":").append(orders.size)
            .append('}')
        return sb
    }

    private fun brainJson(sb: StringBuilder, enabled: Boolean): StringBuilder {
        val brain = ActaBrainManager.peek()
        val ui = brain?.ui?.value
        sb.append("{\"id\":\"brain\",\"name\":\"АЦТА · Дирижёр\",\"toggle\":true,\"enabled\":").append(enabled)
            .append(",\"phase\":\"").append(esc(ui?.phase ?: "—")).append('\"')
            .append(",\"active\":").append(ui?.active?.size ?: 0)
            .append(",\"dayPnl\":").append(r4(ui?.dayPnl ?: 0.0))
            .append(",\"cyclesTotal\":").append(ui?.cyclesTotal ?: 0)
            .append(",\"cyclesWon\":").append(ui?.cyclesWon ?: 0)
        if (brain != null) sb.append(",\"remote\":").append(brain.remoteUiJson().toString())
        sb.append('}')
        return sb
    }

    // ---------------- utils ----------------

    private fun esc(s: String): String = buildString(s.length + 8) {
        for (c in s) when (c) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
        }
    }

    private fun r4(v: Double): Double = if (v.isFinite()) (v * 10_000).toLong() / 10_000.0 else 0.0

    // ---------------- UI ----------------

    private val INDEX_HTML: String = """
<!DOCTYPE html>
<html lang="ru">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover">
<title>Пульт CryptoBot</title>
<style>
:root{color-scheme:dark}
*{box-sizing:border-box;margin:0;padding:0}
body{background:#0b0e14;color:#e6e9ef;font:15px/1.45 -apple-system,Segoe UI,Roboto,sans-serif;padding:12px;max-width:860px;margin:0 auto}
h1{font-size:19px;margin:8px 0 4px}
.sub{color:#8b93a5;font-size:12px;margin-bottom:14px}
.card{background:#141926;border:1px solid #232b3d;border-radius:14px;padding:14px;margin-bottom:12px}
.card h2{font-size:16px;display:flex;justify-content:space-between;align-items:center;gap:8px}
.badge{font-size:12px;padding:3px 10px;border-radius:999px;font-weight:600;white-space:nowrap}
.on{background:#123d2a;color:#4ade80;border:1px solid #1f5c3d}
.off{background:#3d1620;color:#f87171;border:1px solid #5c1f2c}
.grid{display:flex;flex-wrap:wrap;gap:10px;margin-top:10px}
.kv{min-width:100px}
.kv .k{font-size:11px;color:#8b93a5}
.kv .v{font-size:16px;font-weight:600;font-variant-numeric:tabular-nums}
.pos{color:#4ade80}.neg{color:#f87171}
button{background:#1f6feb;color:#fff;border:0;border-radius:10px;padding:8px 14px;font-size:14px;font-weight:600;cursor:pointer}
button.off2{background:#374151;color:#d1d5db}
button.small{padding:4px 10px;font-size:12px}
input.in{background:#0d1117;border:1px solid #30363d;border-radius:10px;color:#e6e9ef;padding:8px 10px;font-size:14px;width:100%;margin-top:6px}
.botrow{display:flex;flex-wrap:wrap;gap:8px;align-items:center;padding:8px 0;border-bottom:1px solid #232b3d;font-size:13px}
.botrow:last-child{border-bottom:0}
.botrow b{min-width:100px}
pre{background:#0d1117;border:1px solid #21262d;border-radius:10px;padding:10px;margin-top:10px;font-size:11px;line-height:1.5;overflow-x:auto;white-space:pre-wrap;word-break:break-word;max-height:260px;overflow-y:auto}
.login{margin-top:30vh;text-align:center}
.login input{background:#0d1117;border:1px solid #30363d;border-radius:10px;color:#e6e9ef;padding:10px 12px;font-size:16px;width:min(320px,80%);text-align:center}
.login button{margin-top:10px}
.traffic td,.traffic th{padding:4px 8px;font-size:12px;text-align:right;font-variant-numeric:tabular-nums}
.traffic th{color:#8b93a5;font-weight:500;text-align:left}
.traffic td:first-child{text-align:left}
.err{color:#f87171;font-size:13px;margin:8px 0}
</style>
</head>
<body>
<h1>🎛 Пульт CryptoBot</h1>
<div class="sub" id="meta">подключение…</div>
<div id="login" class="login card" style="display:none">
  <p style="margin-bottom:12px">Токен пульта (из <code>/opt/cryptobot/.panel-token</code>)</p>
  <input id="tok" type="password" placeholder="токен" autocomplete="off">
  <div><button onclick="saveTok()">Войти</button></div>
  <div class="err" id="tokerr"></div>
</div>
<div id="app" style="display:none">
  <div id="contours"></div>
  <div class="card"><h2>IHG · состав <button class="small" onclick="toggleAdd('ihgadd')">+ монета</button></h2>
    <div id="ihglist"><div class="sub">загрузка…</div></div>
    <div id="ihgadd" style="display:none;margin-top:8px">
      <input class="in" id="ihgsym" placeholder="Символ (напр. BTCUSDT)">
      <input class="in" id="ihgeq" type="number" placeholder="Эквити SIM, USDT (по умолч. 1000)">
      <input class="in" id="ihglev" type="number" placeholder="Плечо (по умолч. 5)">
      <div style="margin-top:8px;display:flex;gap:8px">
        <button class="small" onclick="ihgAdd()">Создать</button>
        <button class="small off2" onclick="toggleAdd('ihgadd')">Отмена</button>
      </div>
    </div>
    <div class="err" id="ihgerr"></div>
  </div>
  <div class="card"><h2>АЦТА · состав <button class="small" onclick="toggleAdd('actaadd')">+ монета</button></h2>
    <div id="actalist"><div class="sub">загрузка…</div></div>
    <div id="actaadd" style="display:none;margin-top:8px">
      <input class="in" id="actasym" placeholder="Символ (напр. ETHUSDT)">
      <input class="in" id="actarisk" type="number" step="0.05" placeholder="Риск на цикл, % (0.5–1.0; по умолч. 0.75)">
      <input class="in" id="actatarget" type="number" placeholder="Цель PnL, USDT (пусто = без цели)">
      <label style="display:block;margin-top:8px;font-size:13px"><input type="checkbox" id="actarange"> RANGE-модуль</label>
      <div style="margin-top:8px;display:flex;gap:8px">
        <button class="small" onclick="actaAdd()">Создать</button>
        <button class="small off2" onclick="toggleAdd('actaadd')">Отмена</button>
      </div>
    </div>
    <div class="err" id="actaerr"></div>
  </div>
  <div class="card"><h2>Перенос конфигов с телефона</h2>
    <p class="sub">JSON из приложения («Перенос на сервер» → «Экспорт») — запишется в state сервера; затем перезапуск.</p>
    <textarea id="importjson" style="width:100%;height:110px;background:#0d1117;color:#e6e9ef;border:1px solid #30363d;border-radius:10px;padding:10px;font-size:12px" placeholder='{"v":1,"plain":{…}}'></textarea>
    <div style="margin-top:8px;display:flex;gap:8px">
      <button onclick="doImport()">Импорт</button>
      <button class="off2" onclick="doRestart()">Перезапуск движка</button>
    </div>
    <div class="err" id="importerr"></div>
  </div>
  <div class="card"><h2>Трафик по контурам</h2><table class="traffic" id="traffic"></table></div>
</div>
<script>
let TOKEN='';
try{ TOKEN = localStorage.getItem('panel_token')||''; }catch(e){}
const qp = new URLSearchParams(location.search).get('token');
if(qp) TOKEN = qp;
TOKEN = (TOKEN||'').replace(/\s+/g,'');
const $ = id => document.getElementById(id);
window.onerror = e => { try{ $('meta').textContent = 'JS: ' + (e.message||e); }catch(_){} };
function saveTok(){
  TOKEN = $('tok').value.replace(/\s+/g,'');
  if(!TOKEN) return;
  try{ localStorage.setItem('panel_token', TOKEN); }catch(e){}
  boot();
}
function fmt(n){ return (n>=0?'+':'') + Number(n).toFixed(4); }
function cls(n){ return n>=0?'pos':'neg'; }
function toggleAdd(id){ const el=$(id); el.style.display = el.style.display==='none'?'block':'none'; }
async function api(path, method, body){
  const ctrl = new AbortController();
  const timer = setTimeout(()=>ctrl.abort(), 15000);
  const r = await fetch(path, {method: method||'GET',
    headers:{'Authorization':'Bearer '+TOKEN}, body: body, signal: ctrl.signal});
  clearTimeout(timer);
  if(r.status === 401) throw new Error('401');
  return r.json();
}
async function doImport(){
  const txt = $('importjson').value.trim();
  const out = $('importerr');
  if(!txt){ out.style.color='#f87171'; out.textContent='Вставь JSON из приложения'; return; }
  out.style.color='#8b93a5'; out.textContent='Записываю…';
  try{
    const r = await api('/api/import', 'POST', txt);
    out.style.color='#4ade80';
    out.textContent = 'Записано ключей: '+r.imported+' (пропущено '+r.skipped+'). Теперь — «Перезапуск движка».';
  }catch(e){ out.style.color='#f87171'; out.textContent='Ошибка импорта: '+(e.message||e); }
}
async function doRestart(){
  const out = $('importerr');
  out.style.color='#8b93a5'; out.textContent='Перезапускаю… страница вернётся сама через ~15 с';
  try{ await api('/api/restart','POST'); }catch(e){}
  setTimeout(()=>location.reload(), 15000);
}
async function toggle(id, enabled){
  await api('/api/toggle?id='+id+'&v='+(enabled?'1':'0'), 'POST');
  refresh();
}
function botRow(b, kind){
  const running = b.running;
  let info = '';
  if(kind==='ihg') info = ' фаза '+b.phase+' · день '+fmt(b.dayNet)+' ᵮ · ног '+b.openLegs+' · плечо '+b.leverage+'x';
  else info = ' '+b.status+' · нетто '+fmt(b.net)+' ᵮ · риск '+Number(b.riskPct).toFixed(2)+'%'+(b.pos?' · ПОЗИЦИЯ':'');
  return '<div class="botrow"><b>'+b.symbol+'</b>'+
    '<span class="badge '+(running?'on':'off')+'">'+(running?'работает':'стоп')+'</span>'+
    '<span style="flex:1 1 100%;color:#8b93a5">'+info+'</span>'+
    '<button class="small" onclick="'+kind+'Act(\''+(running?'stop':'start')+'\',\''+b.id+'\')">'+(running?'Стоп':'Старт')+'</button>'+
    '<button class="small off2" onclick="'+kind+'Act(\'remove\',\''+b.id+'\')">Удалить</button></div>';
}
async function listRefresh(kind){
  try{
    const r = await api('/api/'+kind);
    const host = $(kind+'list');
    host.innerHTML = r.bots.length ? r.bots.map(b=>botRow(b,kind)).join('') :
      '<div class="sub">пусто — добавь первую монету (SIM)</div>';
  }catch(e){}
}
async function ihgAct(action, id){
  const r = await api('/api/ihg?action='+action+'&id='+encodeURIComponent(id), 'POST');
  $('ihgerr').textContent = r.error || r.note || '';
  listRefresh('ihg'); refresh();
}
async function actaAct(action, id){
  const r = await api('/api/acta?action='+action+'&id='+encodeURIComponent(id), 'POST');
  $('actaerr').textContent = r.error || r.note || '';
  listRefresh('acta'); refresh();
}
async function ihgAdd(){
  const out = $('ihgerr'); out.textContent='Проверяю пару на MAINNET…';
  const body = JSON.stringify({symbol: $('ihgsym').value.trim(),
    paperEquityUsdt: Number($('ihgeq').value)||1000, leverage: Number($('ihglev').value)||5});
  const r = await api('/api/ihg?action=add', 'POST', body);
  if(r.ok){ out.textContent=''; $('ihgsym').value=''; toggleAdd('ihgadd'); }
  else out.textContent = r.error || 'отказ';
  listRefresh('ihg'); refresh();
}
async function actaAdd(){
  const out = $('actaerr'); out.textContent='Проверяю пару на MAINNET…';
  const body = JSON.stringify({symbol: $('actasym').value.trim(),
    riskPct: Number($('actarisk').value)||0.75,
    targetPnlUsdt: Number($('actatarget').value)||0,
    rangeModuleOn: $('actarange').checked});
  const r = await api('/api/acta?action=add', 'POST', body);
  if(r.ok){ out.textContent=''; $('actasym').value=''; toggleAdd('actaadd'); }
  else out.textContent = r.error || 'отказ';
  listRefresh('acta'); refresh();
}
async function refresh(){
  let s;
  try { s = await api('/api/status'); }
  catch(e){
    $('app').style.display='none'; $('login').style.display='block';
    $('tokerr').textContent = TOKEN ? 'Токен не подошёл — проверь и введи заново' : '';
    if(!e.message || e.message!=='401') $('tokerr').textContent = 'Нет связи с движком';
    return;
  }
  $('login').style.display='none'; $('app').style.display='block';
  $('meta').textContent = 'движок жив · аптайм ' + Math.floor(s.uptimeSec/60) + ' мин · обновлено ' +
    new Date(s.nowMs).toLocaleTimeString('ru-RU');
  const host = $('contours'); host.innerHTML='';
  for(const c of s.contours){
    const div = document.createElement('div'); div.className='card';
    let html = '<h2>'+c.name;
    if(c.toggle){
      html += '<button class="'+(c.enabled?'':'off2')+'" onclick="toggle(\''+c.id+'\','+(!c.enabled)+')">'+
        (c.enabled?'ВКЛ':'ВЫКЛ')+'</button>';
    } else html += '<span class="badge '+(c.bots>0||c.ordersActive>0?'on':'off')+'">'+
      ((c.bots>0||c.ordersActive>0)?'активен':'ждёт')+'</span>';
    html += '</h2><div class="grid">';
    const kv = (k,v,cl)=> '<div class="kv"><div class="k">'+k+'</div><div class="v '+(cl||'')+'">'+v+'</div></div>';
    if(c.todayNet!==undefined) html += kv('нетто сегодня', fmt(c.todayNet)+' ᵮ', cls(c.todayNet));
    if(c.closedToday!==undefined) html += kv('закрыто', c.closedToday);
    if(c.positions!==undefined) html += kv('позиции', c.positions);
    if(c.bots!==undefined) html += kv('боты', c.bots);
    if(c.equity!==undefined) html += kv('эквити', fmt(c.equity)+' ᵮ', cls(c.equity));
    if(c.marginUsed!==undefined) html += kv('маржа', fmt(c.marginUsed)+' ᵮ');
    if(c.ordersActive!==undefined) html += kv('ордера', c.ordersActive+' / '+c.ordersTotal);
    if(c.phase!==undefined) html += kv('фаза', c.phase);
    if(c.dayPnl!==undefined) html += kv('PnL дня', fmt(c.dayPnl)+' ᵮ', cls(c.dayPnl));
    if(c.cyclesTotal!==undefined) html += kv('циклы', c.cyclesWon+'/'+c.cyclesTotal);
    html += '</div>';
    if(c.journal && c.journal.length) html += '<pre>'+c.journal.map(x=>x.replace(/</g,'&lt;')).join('\n')+'</pre>';
    div.innerHTML = html; host.appendChild(div);
  }
  const tb = $('traffic'); let rows='<tr><th>контур</th><th>запросы</th><th>↑ Б</th><th>↓ Б</th></tr>';
  for(const t of s.traffic) rows += '<tr><td>'+t.label+'</td><td>'+t.calls+'</td><td>'+t.up+'</td><td>'+t.down+'</td></tr>';
  tb.innerHTML = rows;
  listRefresh('ihg'); listRefresh('acta');
}
function boot(){ $('login').style.display='none'; refresh(); setInterval(()=>{refresh().catch(()=>{})}, 5000); }
if(TOKEN) boot(); else { $('login').style.display='block'; $('meta').textContent='нужен токен'; }
</script>
</body>
</html>
"""
}
