package com.cryptobot.app.headless

import com.cryptobot.app.Platform
import com.cryptobot.app.capsule.B1Capsule
import com.cryptobot.app.capsule.B2Capsule
import com.cryptobot.app.capsule.B3Capsule
import com.cryptobot.app.capsule.B4Capsule
import com.cryptobot.app.data.TrafficMeter
import com.cryptobot.app.engine.ActaBrainManager
import com.cryptobot.app.engine.Ihg3Manager
import com.cryptobot.app.engine.ScannerOrderEngine
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.time.Instant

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
        srv.createContext("/api/import") { ex -> guarded(ex) { handleImport(ex) } }
        srv.createContext("/api/restart") { ex -> guarded(ex) { handleRestart(ex) } }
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

    // ---------------- status ----------------

    private fun statusJson(): String {
        val prefs = Platform.prefs()
        val sb = StringBuilder(4096)
        sb.append("{\"nowMs\":").append(System.currentTimeMillis())
            .append(",\"uptimeSec\":").append((System.currentTimeMillis() - startedAtMs) / 1000)
            .append(",\"contours\":[")
        capsuleJson(sb, "b1", "Б1 · Капсула", prefs.b1CapsuleEnabled,
            B1Capsule.todayNet, B1Capsule.closedToday, B1Capsule.positions.size, B1Capsule.journal()).append(',')
        capsuleJson(sb, "b2", "Б2 · Капсула", prefs.b2cEnabled,
            B2Capsule.todayNet, B2Capsule.closedToday, B2Capsule.positions.size, B2Capsule.journal()).append(',')
        capsuleJson(sb, "b3", "Б3 · Капсула", prefs.b3cEnabled,
            B3Capsule.todayNet, B3Capsule.closedToday, B3Capsule.positions.size, B3Capsule.journal()).append(',')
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
    ): StringBuilder {
        sb.append("{\"id\":\"").append(id).append("\",\"name\":\"").append(esc(name))
            .append("\",\"toggle\":true,\"enabled\":").append(enabled)
            .append(",\"todayNet\":").append(r4(todayNet))
            .append(",\"closedToday\":").append(closedToday)
            .append(",\"positions\":").append(positions)
            .append(",\"journal\":[")
        journal.takeLast(15).forEachIndexed { i, line ->
            if (i > 0) sb.append(',')
            sb.append('\"').append(esc(line)).append('\"')
        }
        return sb.append("]}")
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
            .append('}')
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
  <p style="margin-bottom:12px">Токен пульта (из <code>~/.panel-token</code>… вернее <code>/opt/cryptobot/.panel-token</code>)</p>
  <input id="tok" type="password" placeholder="токен" autocomplete="off">
  <div><button onclick="saveTok()">Войти</button></div>
  <div class="err" id="tokerr"></div>
</div>
<div id="app" style="display:none">
  <div id="contours"></div>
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
async function api(path, method, body){
  const ctrl = new AbortController();
  const timer = setTimeout(()=>ctrl.abort(), 8000);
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
}
function boot(){ $('login').style.display='none'; refresh(); setInterval(()=>{refresh().catch(()=>{})}, 5000); }
if(TOKEN) boot(); else { $('login').style.display='block'; $('meta').textContent='нужен токен'; }
</script>
</body>
</html>
"""
}
