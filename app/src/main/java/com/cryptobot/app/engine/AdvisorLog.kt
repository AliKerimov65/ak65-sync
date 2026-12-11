package com.cryptobot.app.engine

import java.io.File

/**
 * R292 «СОВЕТЧИК ПОСЛЕ ВХОДА» — журнал теневых предложений советника и
 * исходов призраков (advisor.jsonl, кольцо по конвенции TrajectoryLog).
 *
 * Строка-предложение:
 *  {"t":"p","id","ts","eng","pid","sym","sd","a","c","p","px","r"}
 *   a — действие: C (CLOSE_EARLY) / T (TIGHTEN_SL) / P (TAKE_PROFIT);
 *   c — уверенность 0..1; p — P(удержание) модели или null (эвристика);
 *   r — короткое обоснование по-русски (≤ 96 символов, одна строка).
 * Строка-исход призрака:
 *  {"t":"g","id","by","px","d","ts"}
 *   by — чем закрыт призрак: m15 / m60 / close / exp;
 *   d  — дельта, п.п.: фактический up позиции на отметке МИНУС up на цене
 *        выхода призрака (со знаком стороны). d < 0 — советник был прав
 *        (после его выхода стало хуже), d > 0 — удержание было лучше.
 *
 * Строка-исполнение (R293 «ПОЛНОМОЧИЯ»):
 *  {"t":"e","id","ts","pid","a","ok","r"}
 *   ok — 1: действие исполнено; 0: вето контроллера инвариантов;
 *   r — короткая расшифровка по-русски.
 *
 * Полномочия OFF (по умолчанию): журнал фиксирует ТОЛЬКО теневые
 * предложения. Полномочия ON: добавляются строки фактов исполнения t=e.
 */
object AdvisorLog {

    const val FILE_NAME = "advisor.jsonl"
    const val MAX_ROWS = 50_000
    const val TRIM_TO_ROWS = 25_000
    const val SCHEMA_V = 1

    @Volatile private var file: File? = null

    fun init(context: android.content.Context) {
        if (file == null) {
            file = File(context.filesDir, FILE_NAME)
            // подсчёт строк — один раз на старте, фоном (как TrajectoryLog)
            Thread {
                runCatching { rowCountInternal = file?.takeIf { it.exists() }
                    ?.bufferedReader()?.use { var n = 0; while (it.readLine() != null) n++; n } ?: 0 }
            }.apply { isDaemon = true }.start()
        }
    }

    @Volatile private var rowCountInternal = 0
    val rowCount: Int get() = rowCountInternal

    @Synchronized
    fun append(line: String) {
        val f = file ?: return
        runCatching {
            f.appendText(line + "\n")
            rowCountInternal++
            if (rowCountInternal > MAX_ROWS) trimRing(f)
        }
    }

    private fun trimRing(f: File) {
        runCatching {
            val lines = f.readLines()
            val kept = if (lines.size > TRIM_TO_ROWS) lines.takeLast(TRIM_TO_ROWS) else lines
            f.writeText(kept.joinToString("\n") + "\n")
            rowCountInternal = kept.size
        }
    }

    /** Хвост журнала (для восстановления табло призраков после перезапуска). */
    fun tailLines(maxLines: Int): List<String> {
        val f = file ?: return emptyList()
        if (!f.exists()) return emptyList()
        return runCatching {
            f.bufferedReader().use { r ->
                val ring = ArrayDeque<String>(maxLines)
                var line = r.readLine()
                while (line != null) {
                    if (ring.size == maxLines) ring.removeFirst()
                    ring.addLast(line)
                    line = r.readLine()
                }
                ring.toList()
            }
        }.getOrDefault(emptyList())
    }

    // ---------- построители строк ----------

    fun proposalLine(id: String, ts: Long, eng: String, pid: String, sym: String,
                     side: String, action: String, conf: Double, pHold: Double?,
                     px: Double, reason: String): String {
        val r = reason.replace("\n", " ").take(96)
        val p = if (pHold == null) "null" else TrajectoryLog.r4(pHold).toString()
        return "{\"t\":\"p\",\"v\":$SCHEMA_V,\"id\":\"$id\",\"ts\":$ts," +
            "\"eng\":\"${esc(eng)}\",\"pid\":\"${esc(pid)}\",\"sym\":\"${esc(sym)}\"," +
            "\"sd\":\"$side\",\"a\":\"$action\",\"c\":${TrajectoryLog.r4(conf)}," +
            "\"p\":$p,\"px\":${TrajectoryLog.r8(px)},\"r\":\"${esc(r)}\"}"
    }

    fun outcomeLine(id: String, by: String, px: Double, deltaPct: Double, ts: Long): String =
        "{\"t\":\"g\",\"id\":\"${esc(id)}\",\"by\":\"$by\"," +
            "\"px\":${TrajectoryLog.r8(px)},\"d\":${TrajectoryLog.r4(deltaPct)},\"ts\":$ts}"

    /** R293: факт исполнения/вето полномочий по предложению id. */
    fun execLine(id: String, ts: Long, pid: String, action: String,
                 ok: Boolean, detail: String): String {
        val r = detail.replace("\n", " ").take(96)
        return "{\"t\":\"e\",\"id\":\"${esc(id)}\",\"ts\":$ts," +
            "\"pid\":\"${esc(pid)}\",\"a\":\"$action\",\"ok\":${if (ok) 1 else 0}," +
            "\"r\":\"${esc(r)}\"}"
    }

    private fun esc(s: String): String =
        s.replace("\\", "\\\\").replace("\"", "\\\"")
}
