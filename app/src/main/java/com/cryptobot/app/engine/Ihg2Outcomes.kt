package com.cryptobot.app.engine

/** R314 «УЧИТСЯ НА ИСХОДАХ»: кредитное присвоение и байесовские пороги.
 *
 *  Корень: эпизодическая память (R312) помнит РЕШЕНИЯ, но нигде не
 *  фиксировалось, ЧЕМ они кончились — пороги (свежесть свипа, всплеск ×2,
 *  окно 10 мин) были экспертными, рынком не подтверждёнными. Теперь каждый
 *  сигнал структуры (свип+возврат, CHoCH) получает досье и отслеживается до
 *  объективного исхода по цене:
 *    победа  — follow-through на TARGET_STEPS шагов сетки в сторону сигнала;
 *    поражение — столько же против, ИЛИ тишина RESOLVE_MS (сигнал не сдвинул
 *    рынок; «не проиграл» ≠ «сработал», нейтральных исходов нет).
 *  Бакеты (вид × всплеск объёма × глубина VWAP) копят победы/поражения с
 *  затуханием (полураспад после DECAY_AT — рынок имеет право передумать).
 *  Класс с hit-rate < MIN_HIT_RATE на MIN_SAMPLES+ исходах блокируется
 *  (байесовское вето на окно разворота), реабилитируется автоматически.
 *  Всё персистится: обучение переживает рестарт. */
object Ihg2Outcomes {

    const val TARGET_STEPS = 2.0        // исход в шагах сетки от уровня сигнала
    const val RESOLVE_MS = 10 * 60_000L // тишина = поражение
    const val MIN_SAMPLES = 8           // вето только на статистике
    const val MIN_HIT_RATE = 0.40       // ниже — класс блокируется
    const val DECAY_AT = 40             // полураспад бакета
    const val PENDING_RING = 12         // незакрытых досье одновременно

    /** Досье незакрытого сигнала. mfe/mae — благоприятный/неблагоприятный
     *  ход от уровня, в шагах сетки g (зафиксирован на момент сигнала). */
    data class Pending(val id: Long, val kind: String, val dir: Int, val level: Double,
        val g: Double, val openMs: Long, val spike: Boolean, val vwapDeep: Boolean,
        var mfe: Double = 0.0, var mae: Double = 0.0)

    fun keyOf(kind: String, spike: Boolean, vwapDeep: Boolean): String =
        "$kind|${if (spike) 1 else 0}|${if (vwapDeep) 1 else 0}"

    fun kindRu(kind: String): String = when (kind) {
        "SWEEP_L" -> "свип лоу (ЛОНГ-окно)"
        "SWEEP_S" -> "свип хая (ШОРТ-окно)"
        "CHOCH_UP" -> "CHoCH вверх"
        "CHOCH_DOWN" -> "CHoCH вниз"
        "MANIP_UP" -> "манипуляция радара (вынос вверх)"
        "MANIP_DN" -> "манипуляция радара (вынос вниз)"
        else -> kind
    }

    fun classRu(kind: String, spike: Boolean, vwapDeep: Boolean): String =
        kindRu(kind) + (if (spike) " со всплеском" else " без всплеска") +
            (if (vwapDeep) ", глубоко за VWAP" else "")

    class Book {
        /** key → [победы, поражения] */
        val buckets = LinkedHashMap<String, IntArray>()
        val pending = ArrayDeque<Pending>()
        private var seq = 0L
        private val allowedCache = HashMap<String, Boolean>()

        private fun hit(w: Int, l: Int): Double =
            if (w + l <= 0) 1.0 else w.toDouble() / (w + l)

        private fun aggOf(kind: String): IntArray {
            var w = 0; var l = 0
            buckets.forEach { (k, v) -> if (k.startsWith("$kind|")) { w += v[0]; l += v[1] } }
            return intArrayOf(w, l)
        }

        /** R414 «РАДАР-СОВЕТНИК В ДЕЙСТВИИ» (корневое решение К6 аудита IHG
         *  07.12): радарные классы MANIP_UP/MANIP_DN — ТОЛЬКО СОВЕТНИК, не гейт.
         *  Измеренный hit rate 19–38% (журналы 06–12.12) — «вето от
         *  подбрасывания монетки» (дефект Г2): вето по MANIP_* неделю душило
         *  ВСЕ входы контура (12.12: 0 ордеров/сутки, обе стороны всех ботов
         *  заблокированы). Прокси-метрика радара «2 шага за 10 мин» не
         *  измеряет экономику грид-входа IHG — права блокировать её не имеет.
         *  Возврат в accept-гейт — только по досье исходов САМИХ входов IHG
         *  на n ≥ 30. Досье радара продолжает копиться для самоаудита. */
        private fun advisoryOnly(kind: String) = kind == "MANIP_UP" || kind == "MANIP_DN"

        /** Байесовский пропускной: сперва точный бакет (при полной выборке),
         *  иначе агрегат по виду, иначе оптимистичный дефолт (учимся). */
        fun verdict(kind: String, spike: Boolean, vwapDeep: Boolean): Boolean {
            if (advisoryOnly(kind)) return true
            val exact = buckets[keyOf(kind, spike, vwapDeep)]
            if (exact != null && exact[0] + exact[1] >= MIN_SAMPLES)
                return hit(exact[0], exact[1]) >= MIN_HIT_RATE
            val agg = aggOf(kind)
            if (agg[0] + agg[1] >= MIN_SAMPLES)
                return hit(agg[0], agg[1]) >= MIN_HIT_RATE
            return true
        }

        /** Агрегированные исходы вида «7/9» для подсказки мозгу (пусто — нет данных). */
        fun hint(kind: String): String {
            val agg = aggOf(kind)
            return if (agg[0] + agg[1] > 0) "${agg[0]}/${agg[0] + agg[1]}" else ""
        }

        fun register(kind: String, dir: Int, level: Double, g: Double, openMs: Long,
                     spike: Boolean, vwapDeep: Boolean, events: MutableList<String>): Pending {
            if (pending.size >= PENDING_RING) {
                // самое старое досье — таймаут-поражение: статистика не прячет хвосты
                resolve(pending.removeFirst(), won = false, events)
            }
            val p = Pending(++seq, kind, dir, level, g, openMs, spike, vwapDeep)
            pending.addLast(p)
            return p
        }

        /** Тик цены: обновить MFE/MAE досье и закрыть созревшие.
         *  Возвращает события обучения (вето/реабилитация классов). */
        fun onPrice(price: Double, nowMs: Long, events: MutableList<String>): Boolean {
            if (price <= 0 || pending.isEmpty()) return false
            var resolved = false
            val it = pending.iterator()
            while (it.hasNext()) {
                val p = it.next()
                val fav = p.dir * (price - p.level) / p.level / p.g
                val adv = p.dir * (p.level - price) / p.level / p.g
                if (fav > p.mfe) p.mfe = fav
                if (adv > p.mae) p.mae = adv
                val targetHit = p.mfe >= TARGET_STEPS
                val stopHit = p.mae >= TARGET_STEPS
                val timeout = nowMs - p.openMs >= RESOLVE_MS
                if (targetHit || stopHit || timeout) {
                    // оба порога на одном тике — бóльшая экскурсия решает
                    val won = if (targetHit && stopHit) p.mfe > p.mae else targetHit
                    it.remove()
                    resolve(p, won, events)
                    resolved = true
                }
            }
            return resolved
        }

        private fun resolve(p: Pending, won: Boolean, events: MutableList<String>) {
            val key = keyOf(p.kind, p.spike, p.vwapDeep)
            val b = buckets.getOrPut(key) { intArrayOf(0, 0) }
            if (won) b[0]++ else b[1]++
            // полураспад: память адаптивна, рынок может изменить характер
            if (b[0] + b[1] > DECAY_AT) {
                b[0] = if (b[0] > 0) maxOf(b[0] / 2, 1) else 0
                b[1] = if (b[1] > 0) maxOf(b[1] / 2, 1) else 0
            }
            // переворот вердикта класса — событие обучения для журнала
            val now = verdict(p.kind, p.spike, p.vwapDeep)
            val prev = allowedCache[key]
            if (prev != null && prev != now) {
                val agg = buckets[key]!!
                events += if (!now)
                    "🧠 обучение: класс «${classRu(p.kind, p.spike, p.vwapDeep)}» " +
                        "${agg[0]}/${agg[0] + agg[1]} — БАЙЕСОВСКОЕ ВЕТО, окна этого класса пропускаю"
                else
                    "🧠 обучение: класс «${classRu(p.kind, p.spike, p.vwapDeep)}» " +
                        "${agg[0]}/${agg[0] + agg[1]} — реабилитирован, окна снова вооружаю"
            }
            allowedCache[key] = now
        }

        /** Список классов под вето (для самоаудита). R414: радарные MANIP_*
         *  сюда не входят — они советник (см. advisoryClasses). */
        fun blockedClasses(): List<String> {
            val out = mutableListOf<String>()
            buckets.forEach { (k, v) ->
                val kind = k.substringBefore('|')
                if (!advisoryOnly(kind) && v[0] + v[1] >= MIN_SAMPLES &&
                    hit(v[0], v[1]) < MIN_HIT_RATE) {
                    val parts = k.split('|')
                    out += "${classRu(parts[0], parts[1] == "1", parts[2] == "1")} (${v[0]}/${v[0] + v[1]})"
                }
            }
            return out
        }

        /** R414: радарные классы со слабой статистикой — показ в самоаудите
         *  как СОВЕТ (входы не блокируют). */
        fun advisoryClasses(): List<String> {
            val out = mutableListOf<String>()
            buckets.forEach { (k, v) ->
                val kind = k.substringBefore('|')
                if (advisoryOnly(kind) && v[0] + v[1] >= MIN_SAMPLES &&
                    hit(v[0], v[1]) < MIN_HIT_RATE) {
                    val parts = k.split('|')
                    out += "${classRu(parts[0], parts[1] == "1", parts[2] == "1")} (${v[0]}/${v[0] + v[1]})"
                }
            }
            return out
        }

        /** Часовой самоаудит: агрегаты по видам, вето, незакрытые досье. */
        fun auditText(symbol: String): String {
            var w = 0; var l = 0
            buckets.values.forEach { w += it[0]; l += it[1] }
            if (w + l == 0 && pending.isEmpty())
                return "📊 $symbol: самоаудит — исходов пока нет, статистика сигналов копится"
            val pct = if (w + l > 0) " = ${(100 * w / (w + l))}%" else ""
            val perKind = listOf("SWEEP_L", "SWEEP_S", "CHOCH_UP", "CHOCH_DOWN")
                .mapNotNull { k -> hint(k).takeIf { it.isNotEmpty() }?.let { "${kindRu(k)} $it" } }
                .joinToString(" · ")
            val blocked = blockedClasses()
            val advisory = advisoryClasses()
            return "📊 $symbol: самоаудит исходов — ${w + l} сигналов (✓$w/✗$l$pct)" +
                (if (perKind.isNotEmpty()) " · $perKind" else "") +
                " · в работе ${pending.size}" +
                (if (blocked.isNotEmpty()) " · ВЕТО: ${blocked.joinToString(", ")}" else "") +
                (if (advisory.isNotEmpty())
                    " · советник мимо гейта (R414): ${advisory.joinToString(", ")}" else "")
        }

        // ── персист ──
        fun statsToStrings(): Map<String, String> =
            buckets.mapValues { "${it.value[0]},${it.value[1]}" }

        fun pendingToStrings(): List<String> = pending.map { p ->
            listOf(p.id, p.kind, p.dir, "%.10g".format(p.level), "%.10g".format(p.g),
                p.openMs, if (p.spike) 1 else 0, if (p.vwapDeep) 1 else 0,
                "%.6g".format(p.mfe), "%.6g".format(p.mae)).joinToString("|")
        }

        fun loadStats(map: Map<String, String>) {
            map.forEach { (k, v) ->
                val parts = v.split(',')
                if (parts.size == 2) {
                    val w = parts[0].toIntOrNull() ?: return@forEach
                    val l = parts[1].toIntOrNull() ?: return@forEach
                    if (w >= 0 && l >= 0) buckets[k] = intArrayOf(w, l)
                }
            }
        }

        fun loadPending(list: List<String>) {
            list.forEach { s ->
                val p = s.split('|')
                if (p.size != 10) return@forEach
                val id = p[0].toLongOrNull() ?: return@forEach
                val dir = p[2].toIntOrNull()?.coerceIn(-1, 1) ?: return@forEach
                val level = p[3].toDoubleOrNull() ?: return@forEach
                val g = p[4].toDoubleOrNull() ?: return@forEach
                val openMs = p[5].toLongOrNull() ?: return@forEach
                if (dir == 0 || level <= 0 || g <= 0) return@forEach
                pending.addLast(Pending(id, p[1], dir, level, g, openMs,
                    p[6] == "1", p[7] == "1",
                    p[8].toDoubleOrNull() ?: 0.0, p[9].toDoubleOrNull() ?: 0.0))
                if (id > seq) seq = id
            }
            while (pending.size > PENDING_RING) pending.removeFirst()
        }
    }
}
