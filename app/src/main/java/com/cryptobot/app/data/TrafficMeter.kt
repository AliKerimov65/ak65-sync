package com.cryptobot.app.data

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * R384 «УЧЁТ ТРАФИКА»: по-контурный счётчик сетевого потребления.
 *
 * Задача — ответить на вопрос «какой контур сколько интернета ест»:
 * каждый фоновый контур (Б1-капсула, общий сканер, датчик Б2, исполнитель
 * ордеров, IHG, АЦТА, мозг АЦТА, зеркало кошелька, скаут, WS-лента цен,
 * системные проверки) помечает свой участок кода [scope], а BybitApi и
 * LivePriceFeed пишут фактические байты ответов/запросов в активную метку.
 *
 * Атрибуция — ThreadLocal с asContextElement: значение переживает
 * переключения диспетчеров (withContext(Dispatchers.IO) внутри get/post),
 * вложенный scope перекрывает внешний (исполнитель, вызванный из прохода
 * сканера, наследует метку сканера — честно: трафик породил сканер).
 *
 * Что считается: объёмы РАСПАКОВАННЫХ JSON-тел (OkHttp прозрачно снимает
 * gzip) + оценка запроса (URL+заголовки+тело). Проводной трафик с gzip
 * обычно заметно меньше — об этом честная оговорка в карточке UI.
 * Доли между контурами при этом сопоставимы, что и нужно для выводов.
 *
 * Персист: накопители в plain-prefs (JSON) раз в 30 с при наличии
 * изменений + момент старта учёта. Переживает перезапуск приложения.
 */
object TrafficMeter {

    // ---- Контуры (стабильные id → русское имя для карточки) ----
    const val B1C = "B1C"            // Б1 · Капсула (свой датчик 15m)
    const val SCAN = "SCAN"          // Сканер контура (R387: снят с дежурства — блоки в капсулах)
    const val B2P = "B2P"            // Б2 · Капсула
    const val B3C = "B3C"            // Б3 · Капсула (R386)
    const val B4C = "B4C"            // Б4 · Капсула (R387)
    const val EXEC = "EXEC"          // Исполнитель ордеров — собственный поллинг REAL
    const val IHG = "IHG"            // IHG · боты (вкладка «Боты», включая Спасателя)
    const val ACTA = "ACTA"          // АЦТА · боты
    const val ACTA_SCAN = "ACTA_SCAN"// АЦТА · мозг-сканер
    const val WALLET = "WALLET"      // Кошелёк · зеркало (R290)
    const val SCOUT = "SCOUT"        // Скаут
    const val WS = "WS"              // Живые цены (WebSocket-лента)
    const val SYS = "SYS"            // Система: обновления, штаб
    const val OTHER = "OTHER"        // Прочее: ручные действия и UI

    val LABELS = linkedMapOf(
        B1C to "Б1 · Капсула",
        SCAN to "Сканер контура (снят с дежурства, R387)",
        B2P to "Б2 · Капсула",
        B3C to "Б3 · Капсула",
        B4C to "Б4 · Капсула",
        EXEC to "Исполнитель ордеров",
        IHG to "IHG · Боты",
        ACTA to "АЦТА · Боты",
        ACTA_SCAN to "АЦТА · Мозг-сканер",
        WALLET to "Кошелёк · Зеркало",
        SCOUT to "Скаут",
        WS to "Живые цены (WebSocket)",
        SYS to "Система (обновления)",
        OTHER to "Прочее (UI, ручные)",
    )

    /** Одна строка снимка для UI. */
    data class Row(
        val id: String,
        val label: String,
        val upBytes: Long,
        val downBytes: Long,
        val calls: Long,
        val lastAtMs: Long,
    ) {
        val totalBytes: Long get() = upBytes + downBytes
    }

    private class Counter {
        val up = AtomicLong(0)
        val down = AtomicLong(0)
        val calls = AtomicLong(0)
        val lastAt = AtomicLong(0)
    }

    private val counters = ConcurrentHashMap<String, Counter>()

    /** Метка активного контура на текущем потоке (переживает диспетчеры). */
    private val current = ThreadLocal<String>()

    @Volatile
    private var sinceMs: Long = 0L

    private val dirty = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private val scopeIo = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile
    private var prefs: Prefs? = null

    /** Пометить участок работы контура: все сетевые вызовы внутри — его трафик. */
    suspend fun <T> scope(contour: String, block: suspend () -> T): T =
        withContext(current.asContextElement(contour)) { block() }

    /** Контекст-элемент для `scope.launch(TrafficMeter.asElement(X))` — метка
     *  живёт всю жизнь корутины и наследуется дочерними. */
    fun asElement(contour: String) = current.asContextElement(contour)

    /** Точка учёта из BybitApi/LivePriceFeed. [down] — байты ответа, [up] — байты запроса. */
    fun record(up: Long, down: Long) = record(current.get() ?: OTHER, up, down)

    /** Явная атрибуция (WebSocket-лента и прочие вызовы вне coroutine-scope). */
    fun record(contour: String, up: Long, down: Long) {
        val c = counters.getOrPut(contour) { Counter() }
        if (up > 0) c.up.addAndGet(up)
        if (down > 0) c.down.addAndGet(down)
        c.calls.incrementAndGet()
        c.lastAt.set(System.currentTimeMillis())
        dirty.set(true)
    }

    /** Снимок по контурам, отсортированный по убыванию полного объёма. */
    fun snapshot(): List<Row> = counters.map { (id, c) ->
        Row(id, LABELS[id] ?: id, c.up.get(), c.down.get(), c.calls.get(), c.lastAt.get())
    }.filter { it.calls > 0 }.sortedByDescending { it.totalBytes }

    /** R386: снимок по ВСЕМ контурам LABELS — включая нулевые: контуры без
     *  трафика (напр. АЦТА/IHG без ботов) остаются ВИДИМЫ в карточке.
     *  Ненулевые — по убыванию объёма, нулевые — в конце в порядке LABELS. */
    fun snapshotAll(): List<Row> {
        val live = snapshot()
        val liveIds = live.mapTo(HashSet()) { it.id }
        val zeros = LABELS.filterKeys { it !in liveIds }
            .map { (id, label) -> Row(id, label, 0, 0, 0, 0) }
        return live + zeros
    }

    fun sinceMs(): Long = sinceMs

    /** Полный сброс учёта (кнопка в UI): счётчики и накопители в ноль. */
    fun reset() {
        counters.clear()
        sinceMs = System.currentTimeMillis()
        dirty.set(true)
        flushNow()
    }

    /** Инициализация из CryptoBotApp.onCreate: поднять накопители, петля сброса на диск. */
    fun init(context: Context) {
        if (!started.compareAndSet(false, true)) return
        val p = Prefs(context.applicationContext)
        prefs = p
        runCatching {
            val json = JSONObject(p.trafficTotals)
            json.keys().forEach { k ->
                val a = json.optJSONArray(k) ?: return@forEach
                val c = counters.getOrPut(k) { Counter() }
                c.up.set(a.optLong(0, 0)); c.down.set(a.optLong(1, 0)); c.calls.set(a.optLong(2, 0))
            }
        }
        sinceMs = p.trafficSinceMs.let { if (it > 0) it else System.currentTimeMillis() }
            .also { if (p.trafficSinceMs <= 0) p.trafficSinceMs = it }
        scopeIo.launch {
            while (isActive) {
                delay(30_000)
                if (dirty.compareAndSet(true, false)) flushNow()
            }
        }
    }

    private fun flushNow() {
        val p = prefs ?: return
        runCatching {
            val json = JSONObject()
            counters.forEach { (id, c) ->
                json.put(id, org.json.JSONArray().apply {
                    put(c.up.get()); put(c.down.get()); put(c.calls.get())
                })
            }
            p.trafficTotals = json.toString()
            p.trafficSinceMs = sinceMs
        }
    }
}
