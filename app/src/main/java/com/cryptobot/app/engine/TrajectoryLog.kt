package com.cryptobot.app.engine

import android.content.Context
import java.io.File
import org.json.JSONObject

/**
 * R291 «ТЕЛЕМЕТРИЯ ТРАЕКТОРИЙ»: хранилище снимков позиций и форвард-меток
 * для всех трёх движков (IHG / контур AlgoTrading / АЦТА). Нулевые торговые
 * полномочия: только запись наблюдений, никаких приказов.
 *
 * Назначение: накопление обучающей выборки «состояние позиции → будущее»
 * для внешнего обучения GBDT-советника (R292) и контрфактного отчёта
 * champion-challenger (R293). Формат и ротация — по конвенции MlTrainingLog
 * (R288), чтобы инструменты выгрузки и разметки работали одинаково.
 *
 * Файл trajectory.jsonl во внутренней памяти, кольцо MAX_ROWS строк с
 * обрезкой до TRIM_TO_ROWS свежих. Строки двух типов:
 *
 *  Снимок (пишет TrajectoryTracker каждые SNAP_MS на живую позицию + open/close):
 *   {"t":"s","v":1,"sid":уникальный id снимка,"ts":мс,
 *    "eng":"IHG|CONTOUR|ACTA","pid":id позиции движка,"sym","sd":"L|S",
 *    "e":"open|tick|close","q":объём,"en":вход,"px":текущая цена,"lev":плечо,
 *    "up":плавающий ПнЛ % от входа (без плеча),"mfe"/"mae":лучшее/худшее
 *    отклонение % от входа с рождения позиции,"age":мин в позиции,
 *    "dtp"/"dsl":дистанция до тейка/стопа % от текущей цены (0 — не задано),
 *    "tvol":σ доходностей между опросами за ~30 опросов, %,
 *    "mu":маржа портфеля % эквити (WalletMirror, 0 если нет замера),
 *    "x":{опциональные поля адаптера: block/module/regime/radar/...}}
 *
 *  Метка (жнец дописывает по достижении горизонта):
 *   {"t":"l","sid":id снимка,"h":300|900|3600,"px":цена на горизонте,
 *    "up":доходность % от цены снимка по стороне}
 *  Призрак «держать без изменений до TP/SL»:
 *   {"t":"l","sid","h":-1,"hit":"tp|sl|none","mins":минут до касания,
 *    "up":доходность % к уровню касания (для none — к цене конца окна)}
 *
 * Связь меток со снимками — по "sid"; при импорте строки джойнятся внешним
 * инструментом. Append-only: строка снимка никогда не переписывается, метки
 * живут отдельными строками — это сознательно, журнал не требует транзакций
 * и переживает обрыв процесса в любой точке.
 */
object TrajectoryLog {

    private const val FILE_NAME = "trajectory.jsonl"
    const val MAX_ROWS = 100_000
    const val TRIM_TO_ROWS = 50_000
    const val SCHEMA_V = 1

    @Volatile var rowCount: Int = 0
        private set
    @Volatile private var appCtx: Context? = null

    /** Ленивая инициализация из TrajectoryTracker.attach (подсчёт — в фоне). */
    fun init(context: Context) {
        appCtx = context.applicationContext
        Thread {
            rowCount = runCatching {
                val f = file()
                if (f.exists()) f.bufferedReader().useLines { it.count() } else 0
            }.getOrDefault(0)
        }.apply { isDaemon = true }.start()
    }

    internal fun file(): File =
        File(appCtx?.filesDir ?: throw IllegalStateException("TrajectoryLog not init"), FILE_NAME)

    /** Компактная сериализация снимка (чистая, для JVM-тестов). */
    internal fun snapLine(
        sid: String, ts: Long, eng: String, pid: String, sym: String, side: String,
        event: String, qty: Double, entry: Double, px: Double, lev: Double,
        sl: Double, tp: Double,
        upPct: Double, mfePct: Double, maePct: Double, ageMin: Double,
        dtpPct: Double, dslPct: Double, tvolPct: Double, muPct: Double,
        extras: Map<String, String>,
    ): String {
        val o = JSONObject()
        o.put("t", "s"); o.put("v", SCHEMA_V)
        o.put("sid", sid); o.put("ts", ts)
        o.put("eng", eng); o.put("pid", pid); o.put("sym", sym); o.put("sd", side)
        o.put("e", event)
        o.put("q", r6(qty)); o.put("en", r8(entry)); o.put("px", r8(px)); o.put("lev", r2(lev))
        o.put("sl", r8(sl)); o.put("tp", r8(tp))
        o.put("up", r4(upPct)); o.put("mfe", r4(mfePct)); o.put("mae", r4(maePct))
        o.put("age", r2(ageMin))
        o.put("dtp", r4(dtpPct)); o.put("dsl", r4(dslPct))
        o.put("tvol", r4(tvolPct)); o.put("mu", r2(muPct))
        if (extras.isNotEmpty()) {
            val x = JSONObject()
            extras.forEach { (k, v) -> x.put(k, v.take(40)) }
            o.put("x", x)
        }
        return o.toString()
    }

    /** Компактная сериализация метки горизонта или first-hit призрака. */
    internal fun labelLine(sid: String, horizonSec: Long, px: Double, upPct: Double,
                           hit: String = "", mins: Double = 0.0): String {
        val o = JSONObject()
        o.put("t", "l"); o.put("sid", sid); o.put("h", horizonSec)
        if (horizonSec > 0) {
            o.put("px", r8(px)); o.put("up", r4(upPct))
        } else {
            o.put("hit", hit); o.put("mins", r2(mins)); o.put("up", r4(upPct))
        }
        return o.toString()
    }

    /** Дописать готовую строку (сериализация снаружи, запись атомарна). */
    @Synchronized
    fun append(line: String) {
        val ctx = appCtx ?: return
        runCatching {
            val f = file()
            f.appendText(line + "\n")
            rowCount++
            if (rowCount > MAX_ROWS) trimRing(ctx, f)
        }
    }

    /** Кольцо: при переполнении оставляем TRIM_TO_ROWS свежих строк. */
    private fun trimRing(ctx: Context, f: File) {
        runCatching {
            val lines = f.readLines()
            val keep = lines.takeLast(TRIM_TO_ROWS)
            val tmp = File(ctx.filesDir, "$FILE_NAME.tmp")
            tmp.writeText(keep.joinToString("\n") + "\n")
            if (tmp.renameTo(f).not()) {
                f.delete(); tmp.renameTo(f)
            }
            rowCount = keep.size
        }
    }

    /**
     * Хвост файла для восстановления реестра меток после перезапуска
     * (читаем не более maxLines последних строк; только парсинг, без записи).
     */
    internal fun tailLines(maxLines: Int): List<String> {
        val f = runCatching { file() }.getOrNull() ?: return emptyList()
        if (!f.exists()) return emptyList()
        return runCatching {
            val all = f.readLines()
            if (all.size <= maxLines) all else all.subList(all.size - maxLines, all.size)
        }.getOrDefault(emptyList())
    }

    // ---- округления для компактности строк ----
    // ВАЖНО: только toLong — (цена × 1e8) для BTC 100 000+ переполняет Int
    // (урок теста «line format round trip» R291: 3030.0 превращалось в 21.47).
    internal fun r2(v: Double): Double = (v * 100).toLong() / 100.0
    internal fun r4(v: Double): Double = (v * 10_000).toLong() / 10_000.0
    internal fun r6(v: Double): Double = (v * 1_000_000).toLong() / 1_000_000.0
    internal fun r8(v: Double): Double = (v * 100_000_000).toLong() / 100_000_000.0
}
