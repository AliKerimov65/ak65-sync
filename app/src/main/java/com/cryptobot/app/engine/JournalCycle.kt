package com.cryptobot.app.engine

/**
 * R49: журнал ботов вкладки «Боты» — суточный цикл.
 *
 * Записи старше 24 часов удаляются при каждом добавлении новой записи
 * (и при загрузке из хранилища): журнал всегда отражает последние сутки
 * работы, а не копит недельную историю (раздувание SharedPreferences,
 * простыня устаревших строк в шапке вкладки). Кап 3000 записей — вторичный
 * аварийный предел от флуда (R153: фиксируются ВСЕ действия ботов за сутки —
 * основной предел суточного цикла TTL 24ч, а не счётчик).
 *
 * Чистый JVM-модуль (без Android) — покрыт юнит-тестами.
 */
internal object JournalCycle {

    const val TTL_MS = 86_400_000L        // сутки
    const val MAX_ENTRIES = 3000          // R153: антифлуд-предел; главный фильтр — TTL 24ч

    /** Чистка списка (newest-first): TTL 24ч + кап MAX_ENTRIES. */
    fun prune(entries: List<Pair<Long, String>>, nowMs: Long): List<Pair<Long, String>> =
        entries.filter { nowMs - it.first <= TTL_MS }.take(MAX_ENTRIES)

    /** Добавление записи с одновременной чисткой суточного цикла. */
    fun appended(entries: List<Pair<Long, String>>, nowMs: Long, line: String): List<Pair<Long, String>> =
        prune(listOf(nowMs to line) + entries, nowMs)

    /**
     * Метка времени наследной строки формата «HH:mm:ss  …» (без даты):
     * сегодняшнее время; если оно оказывается в будущем — вчерашнее.
     * Нечитаемые строки считаются свежими (переживут ровно одни сутки).
     */
    fun legacyTs(line: String, nowMs: Long): Long = runCatching {
        val h = line.substring(0, 2).toInt()
        val m = line.substring(3, 5).toInt()
        val s = line.substring(6, 8).toInt()
        require(h in 0..23 && m in 0..59 && s in 0..59)
        val cal = java.util.Calendar.getInstance()
        cal.timeInMillis = nowMs
        cal.set(java.util.Calendar.HOUR_OF_DAY, h)
        cal.set(java.util.Calendar.MINUTE, m)
        cal.set(java.util.Calendar.SECOND, s)
        cal.set(java.util.Calendar.MILLISECOND, 0)
        var ts = cal.timeInMillis
        if (ts > nowMs) ts -= TTL_MS
        ts
    }.getOrDefault(nowMs)
}
