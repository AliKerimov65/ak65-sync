package com.cryptobot.app.engine

import com.cryptobot.app.bybit.BybitApi
import com.cryptobot.app.data.Candle
import java.util.concurrent.ConcurrentHashMap

/**
 * R413 «ДИВИЗОР НАПРАВЛЕНИЯ» — единая надстройка над гейтами входа
 * капсул Б1–Б4 (устав Ali 12.12: «чтобы не возвращаться к этой
 * надстройке каждый раз»).
 *
 * ПРИНЦИП (замер R412, первый подтверждённый эдж проекта): вход только
 * в сторону СОГЛАСИЯ старших ТФ — последний ЗАКРЫТЫЙ бар 1H и последний
 * ЗАКРЫТЫЙ бар 4H одновременно выше своих EMA20 → разрешён ЛОНГ;
 * одновременно ниже → разрешён ШОРТ; разнобой → стоп обеим сторонам.
 * Замер на 39 символах (5м-бары, ноябрь in-sample / декабрь OOS):
 * сделки по согласию — WR ~60%, гросс +22.9 бпс (ноябрь) и +32.1 бпс
 * (декабрь OOS), плюс переживает полный тейкер-круг.
 *
 * ДАННЫЕ: Bybit kline 60/240 (формирующийся бар отброшен по времени
 * закрытия), EMA20 с прогревом от начала серии. Кэш на символ с TTL —
 * согласие старших ТФ меняется не чаще часа, трафик не раздуваем.
 *
 * FAIL-OPEN: данных нет (сеть/пустой ответ) → гейт прозрачен (торгуем
 * как раньше), журналирование на стороне капсулы. Разнобой (dir=0) —
 * ЖЁСТКИЙ стоп обеим сторонам, это измеренное отсутствие эджа.
 *
 * Тумблер: Prefs.directionFilterEnabled (дефолт ВКЛ).
 */
object DirectionEngine {
    const val EMA_SPAN = 20
    const val LIMIT_1H = 60              // 60 закрытых часов на прогрев EMA
    const val LIMIT_4H = 40              // 160 часов
    const val TTL_MS = 5L * 60_000L

    /** dir: +1 — согласие ЛОНГ, −1 — согласие ШОРТ, 0 — разнобой ТФ. */
    data class State(val dir: Int, val c1h: Double, val e1h: Double,
                     val c4h: Double, val e4h: Double, val atMs: Long,
                     /** Для LONG/SHORT предыдущий закрытый 1H подтверждает текущий. */
                     val confirmed: Boolean = false)

    private val cache = ConcurrentHashMap<String, State>()

    /**
     * Гейт: true — вход разрешён. dir=null (нет данных) = fail-open.
     *
     * vc412 (truth-table fix): разнобой dir=0 раньше проходил старой
     * формулой `(dir > 0) == longSide` как разрешение ШОРТУ — измеренное
     * отсутствие эджа пропускалось гейтом. Теперь разнобой = жёсткий
     * стоп ОБЕИМ сторонам, согласие действует только в свою сторону.
     * Барьер — DirectionEngineTest (8 комбинаций null/−1/0/+1 × L/S).
     */
    fun allow(dir: Int?, longSide: Boolean): Boolean =
        dir == null || (dir == 1 && longSide) || (dir == -1 && !longSide)

    fun dirText(dir: Int?): String = when (dir) {
        null -> "нет данных (fail-open)"
        1 -> "согласие ЛОНГ (1H и 4H выше EMA20)"
        -1 -> "согласие ШОРТ (1H и 4H ниже EMA20)"
        else -> "разнобой 1H/4H — вход запрещён обеим сторонам"
    }

    /** Строка состояния для UI: размер кэша и свежесть. */
    fun statusLine(now: Long): String {
        if (cache.isEmpty()) return "кэш пуст — наполнится на первых гейтах"
        val fresh = cache.values.count { now - it.atMs < TTL_MS }
        val longs = cache.values.count { it.dir == 1 }
        val shorts = cache.values.count { it.dir == -1 }
        val flat = cache.values.count { it.dir == 0 }
        return "символов в кэше ${cache.size} (свежих $fresh): " +
            "ЛОНГ $longs · ШОРТ $shorts · разнобой $flat"
    }

    /** Suspend-гейт для проходных капсул (Б1/Б2/Б3): кэш по TTL, иначе догрузка. */
    suspend fun direction(api: BybitApi, symbol: String, now: Long): Int? {
        val st = cache[symbol]
        if (st != null && now - st.atMs < TTL_MS) return st.dir
        return refresh(api, symbol, now)
    }

    /** Неблокирующий гейт для тик-пути Б4: null — кэш пуст/протух (fail-open). */
    fun cachedDir(symbol: String, now: Long): Int? =
        cache[symbol]?.takeIf { now - it.atMs < TTL_MS }?.dir

    /** Обновление кэша символа. null — данные недоступны (fail-open). */
    suspend fun refresh(api: BybitApi, symbol: String, now: Long): Int? {
        val st = compute(api, symbol, now) ?: return null
        cache[symbol] = st
        return st.dir
    }

    private suspend fun compute(api: BybitApi, symbol: String, now: Long): State? {
        val k1 = runCatching { api.klines(symbol, "60", LIMIT_1H) }
            .getOrNull() ?: return null
        val k4 = runCatching { api.klines(symbol, "240", LIMIT_4H) }
            .getOrNull() ?: return null
        return analyzeCandles(k1, k4, now)
    }

    /** Чистый расчёт по закрытым барам; IHG AUTO дополнительно требует confirmed для смены направления. */
    fun analyzeCandles(candles1h: List<Candle>, candles4h: List<Candle>, nowMs: Long): State? {
        // Bybit отдаёт newest-first с формирующимся баром — оставляем только закрытые бары.
        val c1 = candles1h.filter { it.startTime + 3_600_000L <= nowMs }
            .sortedBy { it.startTime }.map { it.close }
        val c4 = candles4h.filter { it.startTime + 14_400_000L <= nowMs }
            .sortedBy { it.startTime }.map { it.close }
        if (c1.size < EMA_SPAN || c4.size < EMA_SPAN) return null
        val e1 = emaLast(c1)
        val e4 = emaLast(c4)
        val d1 = if (c1.last() > e1) 1 else -1
        val d4 = if (c4.last() > e4) 1 else -1
        val dir = if (d1 == d4) d1 else 0
        val confirmed = dir != 0 && c1.size > EMA_SPAN && run {
            val previous = c1.dropLast(1)
            val previousDir = if (previous.last() > emaLast(previous)) 1 else -1
            previousDir == dir
        }
        return State(dir, c1.last(), e1, c4.last(), e4, nowMs, confirmed)
    }

    /** EMA(span) по хронологической серии, прогрев от первого значения. */
    private fun emaLast(values: List<Double>): Double {
        val a = 2.0 / (EMA_SPAN + 1)
        var e = values.first()
        for (i in 1 until values.size) e = a * values[i] + (1.0 - a) * e
        return e
    }
}
