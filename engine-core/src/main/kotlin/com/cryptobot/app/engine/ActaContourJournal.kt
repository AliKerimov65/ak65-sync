package com.cryptobot.app.engine

import com.cryptobot.app.data.Prefs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * R164 (Э4): 📗 АЦТА · КОНТУР — журнал независимого контура прибыли АЦТА.
 *
 * Задачи:
 *  З1 — хронология запусков/стопов/отказов (с указанием, кем монета занята);
 *  З2 — полный след сделок: СИГНАЛ → ВЕТО/ВХОД (причина и R:R) → ВЫХОД (нетто);
 *  З3 — денежный след: каждый перевод в фонд выкупа (кому, сколько), дневной итог;
 *  З4 — экспорт кнопкой 📤 + автовключение в сводный экспорт всех журналов.
 *
 * Конфигурация: кольцевой буфер 2000 записей + суточный цикл 24 ч (R153);
 * персистентность через Prefs — журнал переживает перезапуск приложения.
 * Формат строки: «дд.мм чч:мм:сс | ТИП | символ | текст | сумма».
 * Типы: ЗАПУСК / СТОП / ОТКАЗ_ЗАНЯТО / СИГНАЛ / ВЕТО / ВХОД / ВЫХОД /
 *       ПЕРЕВОД_В_ФОНД / ДНЕВНОЙ_ИТОГ / ПАУЗА_КОНТУРА.
 */
object ActaContourJournal {

    const val MAX_ENTRIES = 2000          // кольцевой буфер (план Э4)
    private const val TTL_MS = 86_400_000L

    private val buf = java.util.concurrent.CopyOnWriteArrayList<Pair<Long, String>>()
    private val _events = MutableStateFlow<List<String>>(emptyList())
    val events: StateFlow<List<String>> = _events

    @Volatile private var prefs: Prefs? = null
    @Volatile private var dayStamp = 0L
    @Volatile private var dayTransferred = 0.0
    @Volatile var totalTransferred = 0.0
        private set

    @Synchronized
    fun attach(p: Prefs) {
        if (prefs != null) return
        prefs = p
        val now = System.currentTimeMillis()
        buf.clear()
        buf.addAll(prune(p.loadActaContourEventsTs(now), now))
        totalTransferred = p.actaRescueFundTotal
        dayStamp = now / TTL_MS
        publish()
    }

    /** Единая точка записи в журнал контура. */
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
        runCatching { prefs?.saveActaContourEventsTs(pruned) }
        publish()
    }

    /** Учёт перевода в фонд выкупа (дневной и накопительный счётчики). */
    @Synchronized
    fun noteTransfer(amount: Double) {
        val now = System.currentTimeMillis()
        rolloverLocked(now)
        dayTransferred += amount
        totalTransferred += amount
        runCatching { prefs?.actaRescueFundTotal = totalTransferred }
    }

    /** Переведено в фонды спасения за текущие сутки UTC. */
    fun dayTransferredNow(): Double {
        rolloverCheck()
        return dayTransferred
    }

    /** Суточный ролловер из внешнего цикла (менеджер АЦТА). */
    fun dailyRolloverCheck() = rolloverCheck()

    @Synchronized
    private fun rolloverCheck() {
        rolloverLocked(System.currentTimeMillis())
    }

    /** Смена суток UTC: фиксация ДНЕВНОЙ_ИТОГ и сброс дневного счётчика. */
    private fun rolloverLocked(now: Long) {
        val stamp = now / TTL_MS
        if (dayStamp == 0L) { dayStamp = stamp; return }
        if (stamp == dayStamp) return
        if (dayTransferred > 0.0) {
            val df = java.text.SimpleDateFormat("dd.MM HH:mm:ss", java.util.Locale.getDefault())
            val line = df.format(java.util.Date(now)) + " | ДНЕВНОЙ_ИТОГ | КОНТУР | " +
                "итог минувших суток: переведено в фонды спасения " +
                "%.2f".format(java.util.Locale.US, dayTransferred) + " USDT | " +
                "%.2f".format(java.util.Locale.US, dayTransferred) + " USDT"
            buf.add(0, now to line)
            val pruned = prune(buf.toList(), now)
            buf.clear(); buf.addAll(pruned)
            runCatching { prefs?.saveActaContourEventsTs(pruned) }
            publish()
        }
        dayTransferred = 0.0
        dayStamp = stamp
    }

    /** Экспорт (З4): шапка со сводкой + строки в хронологическом порядке. */
    fun export(): String {
        rolloverCheck()
        val dfFull = java.text.SimpleDateFormat("dd.MM.yyyy HH:mm:ss", java.util.Locale.getDefault())
        val sb = StringBuilder()
        sb.appendLine("📗 АЦТА · КОНТУР — ЖУРНАЛ НЕЗАВИСИМОГО КОНТУРА ПРИБЫЛИ (R164)")
        sb.appendLine("Экспорт: " + dfFull.format(java.util.Date()))
        sb.appendLine("Хранение: суточный цикл 24 ч · кольцевой буфер " + MAX_ENTRIES + " записей (R153)")
        sb.appendLine("Формат: дд.мм чч:мм:сс | ТИП | символ | текст | сумма")
        sb.appendLine("СВОДКА: переведено в фонды спасения всего " +
            "%.2f".format(java.util.Locale.US, totalTransferred) + " USDT · за сегодня " +
            "%.2f".format(java.util.Locale.US, dayTransferred) + " USDT · доля профита " +
            (prefs?.actaProfitSharePct ?: 50) + "%")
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
