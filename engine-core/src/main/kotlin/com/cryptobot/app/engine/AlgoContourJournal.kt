package com.cryptobot.app.engine

import com.cryptobot.app.data.Prefs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * R165: 📗 АЛГО · КОНТУР — журнал контура AlgoTrading (сканер + авто-исполнение).
 *
 * Причина заведения (диагностика Д1–Д5): нулевая эмиссия сигналов была
 * непрозрачна — ступень гибели потока не видна; проходы сканера жили только в
 * мгновенной UI-памяти (амнезия при перезапуске); авто-решения наблюдения
 * (ожидание/отказ/удержание гейтами) не попадали в журнал; след ордера дробился
 * между per-order событиями и общим журналом; ошибка прохода фиксировалась
 * только в UI-строке (lastError) и терялась.
 *
 * Алгоритм сбора и фиксации:
 *  1) ПРОХОД — каждый проход сканера: вселенная, фиды, отвалы с именами
 *     символов, сигналы (всего/новых), отказы, тренд BTC 1h, ТФ блоков,
 *     длительность, полная воронка ступеней.
 *  2) СИГНАЛ — каждый НОВЫЙ сигнал: блок·сетап, сторона, счёт, класс, вход,
 *     SL, TP1, R:R, допуск авто-входа.
 *  3) ОТКАЗ_ГЕЙТА — причины отказов гейтов движка (кап 25 на проход + сводка).
 *  4) АВТО_ВХОД / АВТО_ОТКАЗ / АВТО_ГОТОВ — цепочка авто-исполнения: выстрел
 *     в ордер, отказ наблюдения (троттлинг 30 мин на сигнал+причину),
 *     готовность, удержанная внешними гейтами (памп/дамп, §8.1, лимит прохода).
 *  5) ДВИЖОК — зеркало ВСЕХ событий движка ордеров (выставление, исполнение,
 *     TP/SL, перевыставления, ошибки) — след ордера больше не дробится.
 *  6) ОШИБКА_ПРОХОДА — сбой прохода с классом исключения (фиксация Д5).
 *  7) ДНЕВНОЙ_ИТОГ — суточные счётчики: проходов, сигналов, авто-входов.
 *
 * Конфигурация (как у «📗 АЦТА · КОНТУР», R164): кольцевой буфер 2000 записей,
 * суточный цикл 24 ч (R153), персистентность через Prefs — журнал переживает
 * перезапуск приложения. Формат: «дд.мм чч:мм:сс | ТИП | символ | текст | сумма».
 */
object AlgoContourJournal {

    const val MAX_ENTRIES = 2000
    private const val TTL_MS = 86_400_000L

    private val buf = java.util.concurrent.CopyOnWriteArrayList<Pair<Long, String>>()
    private val _events = MutableStateFlow<List<String>>(emptyList())
    val events: StateFlow<List<String>> = _events

    @Volatile private var prefs: Prefs? = null
    @Volatile private var dayStamp = 0L
    @Volatile private var dayPasses = 0
    @Volatile private var daySignals = 0
    @Volatile private var dayFires = 0

    @Synchronized
    fun attach(p: Prefs) {
        if (prefs != null) return
        prefs = p
        // R360: полный сброс статистики контура — СТРОГО до загрузки буфера,
        // иначе старые записи вернутся из персиста поверх чистого листа.
        // prefs уже присвоен: строка «СБРОС_СТАТИСТИКИ» дойдёт до персиста.
        AlgoStatsReset.runIfNeeded(p)
        val now = System.currentTimeMillis()
        buf.clear()
        buf.addAll(prune(p.loadAlgoContourEventsTs(now), now))
        // R166 (П3): дневные счётчики персистим — снятие процесса системой
        // больше не обнуляет «проходов/сигналов/авто-входов» посреди суток
        dayStamp = now / TTL_MS
        if (p.algoContourDayStamp == dayStamp) {
            dayPasses = p.algoContourDayPasses
            daySignals = p.algoContourDaySignals
            dayFires = p.algoContourDayFires
        }
        publish()
    }

    /** Единая точка записи. Типы: ПРОХОД / СИГНАЛ / ОТКАЗ_ГЕЙТА / АВТО_ВХОД /
     *  АВТО_ОТКАЗ / АВТО_ГОТОВ / ДВИЖОК / ОШИБКА_ПРОХОДА / ДНЕВНОЙ_ИТОГ. */
    @Synchronized
    fun log(type: String, symbol: String, text: String, amount: Double? = null) {
        val now = System.currentTimeMillis()
        rolloverLocked(now)
        val df = java.text.SimpleDateFormat("dd.MM HH:mm:ss", java.util.Locale.getDefault())
        val line = df.format(java.util.Date(now)) + " | " + type + " | " + symbol + " | " +
            text + " | " +
            (if (amount != null) "%.2f".format(java.util.Locale.US, amount) + " USDT" else "—")
        buf.add(0, now to line)
        val pruned = prune(buf.toList(), now)
        buf.clear(); buf.addAll(pruned)
        runCatching { prefs?.saveAlgoContourEventsTs(pruned) }
        publish()
    }

    /** R360 «ПОЛНЫЙ СБРОС»: чистое полотно контура — буфер, дневные счётчики,
     *  дедуп-окна. Позиции/ордера/настройки НЕ трогаем (это статистика, не состояние). */
    @Synchronized fun clearAll() {
        buf.clear()
        dayPasses = 0; daySignals = 0; dayFires = 0
        dedupSeen.clear()
        runCatching { prefs?.saveAlgoContourEventsTs(emptyList()) }
        prefs?.algoContourDayStamp = 0L
        prefs?.algoContourDayPasses = 0
        prefs?.algoContourDaySignals = 0
        prefs?.algoContourDayFires = 0
        publish()
    }

    @Synchronized fun notePass() { rolloverLocked(System.currentTimeMillis()); dayPasses++; persistDayLocked() }
    @Synchronized fun noteSignals(n: Int) { rolloverLocked(System.currentTimeMillis()); daySignals += n; persistDayLocked() }
    @Synchronized fun noteFire() { rolloverLocked(System.currentTimeMillis()); dayFires++; persistDayLocked() }

    // ---- R282: дедупликация повторных строк ----
    // Корень спама (аудит 02.10): строки отказов/проходов содержат плавающие
    // числа (ATR% 0,362→0,404, длительность прохода), поэтому КАЖДЫЙ повтор
    // считался новой строкой — буфер 2000 записей съедался за 2ч13м вместо
    // обещанных суток, пользователь не видел дневную картину. Здесь: ключ =
    // тип|символ|текст с числами, свёрнутыми в «#»; повтор ключа внутри окна
    // 30 мин подавляется, счётчик подавленных дописывается к следующей
    // прошедшей записи («… · ещё ×N за окно»). Дневные счётчики notePass/
    // noteSignals/noteFire НЕ зависят от этого — статистика остаётся честной.
    private const val DEDUP_WINDOW_MS = 30L * 60_000L
    private val dedupSeen = HashMap<String, Pair<Long, Int>>()   // ключ -> (последняя запись, подавлено)
    private val dedupNumRx = Regex("[0-9]+[.,]?[0-9]*")

    @Synchronized
    fun dedupLog(type: String, symbol: String, text: String, windowMs: Long = DEDUP_WINDOW_MS) {
        val now = System.currentTimeMillis()
        val key = type + "|" + symbol + "|" + text.replace(dedupNumRx, "#")
        val prev = dedupSeen[key]
        if (prev != null && now - prev.first < windowMs) {
            dedupSeen[key] = prev.first to (prev.second + 1)
            return
        }
        val suppressed = prev?.second ?: 0
        dedupSeen[key] = now to 0
        if (dedupSeen.size > 400) {   // GC: выкидываем ключи старше двух окон
            val it = dedupSeen.entries.iterator()
            while (it.hasNext()) { if (now - it.next().value.first > windowMs * 2) it.remove() }
        }
        log(type, symbol, if (suppressed > 0) "$text · ещё ×$suppressed за окно" else text)
    }

    /** R166 (П3): снимок дневных счётчиков в Prefs — переживает снятие процесса. */
    private fun persistDayLocked() {
        val p = prefs ?: return
        runCatching {
            p.algoContourDayStamp = dayStamp
            p.algoContourDayPasses = dayPasses
            p.algoContourDaySignals = daySignals
            p.algoContourDayFires = dayFires
        }
    }

    @Synchronized
    private fun rolloverLocked(now: Long) {
        val stamp = now / TTL_MS
        if (dayStamp == 0L) { dayStamp = stamp; return }
        if (stamp == dayStamp) return
        if (dayPasses > 0 || daySignals > 0 || dayFires > 0) {
            val df = java.text.SimpleDateFormat("dd.MM HH:mm:ss", java.util.Locale.getDefault())
            val line = df.format(java.util.Date(now)) + " | ДНЕВНОЙ_ИТОГ | КОНТУР | " +
                "итог минувших суток: проходов " + dayPasses + " · сигналов " + daySignals +
                " · авто-входов " + dayFires + " | —"
            buf.add(0, now to line)
            val pruned = prune(buf.toList(), now)
            buf.clear(); buf.addAll(pruned)
            runCatching { prefs?.saveAlgoContourEventsTs(pruned) }
            publish()
        }
        dayPasses = 0; daySignals = 0; dayFires = 0
        dayStamp = stamp
        persistDayLocked()
    }

    /** Экспорт: шапка со сводкой + строки в хронологическом порядке. */
    fun export(): String {
        val dfFull = java.text.SimpleDateFormat("dd.MM.yyyy HH:mm:ss", java.util.Locale.getDefault())
        val sb = StringBuilder()
        sb.appendLine("📗 АЛГО · КОНТУР — ЖУРНАЛ КОНТУРА ALGOTRADING (сканер + авто-исполнение, R165)")
        sb.appendLine("Экспорт: " + dfFull.format(java.util.Date()))
        sb.appendLine("Хранение: суточный цикл 24 ч · кольцевой буфер " + MAX_ENTRIES + " записей (R153)")
        sb.appendLine("Формат: дд.мм чч:мм:сс | ТИП | символ | текст | сумма")
        sb.appendLine("СВОДКА за сегодня: проходов " + dayPasses + " · сигналов " + daySignals +
            " · авто-входов " + dayFires)
        sb.appendLine("Записей: " + buf.size)
        sb.appendLine("──────────────────────────────────────────────────")
        if (buf.isEmpty()) sb.appendLine("— записей пока нет —")
        else buf.toList().asReversed().forEach { sb.appendLine(it.second) }
        return sb.toString()
    }

    private fun publish() { _events.value = buf.toList().map { it.second } }

    private fun prune(entries: List<Pair<Long, String>>, nowMs: Long): List<Pair<Long, String>> =
        entries.filter { nowMs - it.first <= TTL_MS }.take(MAX_ENTRIES)
}
