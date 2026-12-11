package com.cryptobot.app.engine

import android.content.Context
import java.io.File
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import org.json.JSONObject

/**
 * R292 «СОВЕТЧИК ПОСЛЕ ВХОДА» — ТЕНЬ по умолчанию. Торговые полномочия —
 * только через контроллер R293 (AdvisorPowers): флаги движков OFF, включение
 * после зелёного жюри ghost-отчёта и явной команды оператора.
 *
 * Советник смотрит на КАЖДУЮ открытую позицию всех движков (через поток
 * снимков R291, блок-агностично) и раз в минуту отвечает на вопрос:
 * «держать дальше или что-то менять?». Ответ — теневое предложение:
 *
 *   CLOSE_EARLY  — выйти досрочно (железный инвариант R293: всегда разрешено);
 *   TIGHTEN_SL   — подтянуть стоп ближе (инвариант: стоп только ближе);
 *   TAKE_PROFIT  — зафиксировать прибыль у текущих уровней (тейк только ближе);
 *   HOLD         — ничего не предлагать (статус-кво, предложение не пишется).
 *
 * Два мозга, один контракт:
 *  - модель GBDT (PositionAdvisorScorer, оффлайн-обучение на trajectory.jsonl,
 *    импорт пакета через advisor_model.json) — когда загружена;
 *  - эвристика (прозрачные правила ниже) — до появления модели и как
 *    запасной контур при битом пакете. Champion-challenger R293 сравнивает
 *    призраков обоих мозгов по одному табло.
 *
 * Контрфактные призраки: предложение CLOSE_EARLY фиксирует цену «выхода
 * призрака»; дальше поток снимков той же позиции даёт отметки +15/+60 мин
 * и финал «close». Дельта d = up(отметка) − up(выход призрака), п.п.:
 * d < 0 — после выхода стало хуже, советник был ПРАВ; d > 0 — удержание
 * было лучше. TIGHTEN_SL/TAKE_PROFIT в v1 призраков не создают (их «что
 * если» требует моделирования исполнения — осознанно вне v1), учитываются
 * только в счётчике предложений.
 *
 * Честные ограничения v1:
 *  - отметки призраков берутся из минутных снимков позиции (та же
 *    гранулярность, что у меток R291);
 *  - неразрешённые призраки перезапуск не переживают (табо восстанавливается
 *    по исходам из хвоста журнала), живые призраки начинаются заново;
 *  - советник НЕ видит стакан/свечи — только телеметрию R291 + коды находок.
 */
object PositionAdvisor {

    enum class Action { CLOSE_EARLY, TIGHTEN_SL, TAKE_PROFIT }

    /** R300: [force] — решение в обход кулдауна (премиса мертва: ждать 15
     *  минут — значит похоронить позицию; урок 05.10, 4 «мёртвых» ордера). */
    data class Decision(val action: Action, val conf: Double, val reason: String,
                        val force: Boolean = false)

    data class Proposal(
        val id: String, val engine: String, val pid: String, val symbol: String,
        val side: String, val action: Action, val conf: Double,
        val pHold: Double?, val px: Double, val reason: String, val atMs: Long,
    )

    /** Табло champion-challenger по исходам призраков. */
    data class Scorecard(
        val proposalsTotal: Int,
        val ghostOpen: Int,
        val resolved: Int,
        val right: Int,          // d <= -RIGHT_BAND
        val wrong: Int,          // d >= +RIGHT_BAND
        val neutral: Int,
        val avgDelta: Double,    // средняя дельта по всем исходам, п.п.
        val accuracy: Double,    // right / (right + wrong), % (0 если нет данных)
        val modelTag: String,    // "" — эвристика
    )

    // ---- пороги эвристики (прозрачные, из доктрины инвариантов) ----
    internal const val H_CLOSE_MAE = -2.0     // пузо хуже −2%
    internal const val H_CLOSE_UP = -1.5      // и текущий минус хуже −1.5%
    internal const val H_CLOSE_DSL = 0.8      // а до стопа ещё дальше 0.8%
    internal const val H_TIGHT_MFE = 1.2      // пик был ≥ +1.2%
    internal const val H_TIGHT_GIVEBACK = 0.8 // и отдано ≥ 0.8 п.п.
    internal const val H_TP_UP = 2.0          // прибыль ≥ +2%
    internal const val H_TP_DTP = 1.5         // а до тейка ещё ≥ 1.5%
    internal const val H_TP_GIVEBACK = 0.5    // и цена у пика (отдано ≤ 0.5)
    // R300 «СТЕНА»: РОЖДЕНА МЁРТВОЙ. Стоп ближе 0.05% от цены на первых
    // минутах жизни НЕВОЗМОЖЕН при честном рождении: движок держит стоп
    // Б4 не ближе буфера экстремума 0.05% (B4LimitBlock.STOP_BUFFER_PCT),
    // у Б1/Б2/Б3 стопы шире. Инцидент 05.10: стоп 0.024% от фила — советник
    // был слеп, потому что H_CLOSE_DSL=0.8 предполагал здравую геометрию.
    internal const val H_BORN_DEAD_DSL = 0.05   // стоп ближе, % — невозможно
    internal const val H_BORN_DEAD_AGE = 2.0    // окно рождения, минут

    // ---- пороги модели ----
    internal const val M_CLOSE_P = 0.35       // p(удержание) ниже — выход
    internal const val M_TIGHT_P = 0.50       // ниже — слабая вера + отдача

    internal const val COOLDOWN_MS = 15 * 60_000L
    internal const val GHOST_M15_MS = 15 * 60_000L
    internal const val GHOST_M60_MS = 60 * 60_000L
    internal const val GHOST_EXPIRE_MS = 2 * 3_600_000L
    internal const val RIGHT_BAND = 0.05      // полоса нейтрали, п.п.
    private const val MODEL_FILE = "advisor_model.json"
    private const val RESTORE_TAIL_LINES = 20_000
    private const val MAX_RECENT = 50

    // ---- состояние ----

    internal class PosBook(
        val engine: String, val pid: String,
        var symbol: String, var side: String, var entry: Double,
        var lastPx: Double, var lastUp: Double, var lastSeenMs: Long,
        val lastProposalAt: HashMap<Action, Long> = HashMap(),
        var closeGhostId: String? = null,
    )

    internal class Ghost(
        val id: String, val posKey: String, val symbol: String, val side: String,
        val px0: Double, val up0: Double, val atMs: Long,
        var m15Done: Boolean = false, var m60Done: Boolean = false,
    )

    internal val books = HashMap<String, PosBook>()
    internal val ghosts = LinkedHashMap<String, Ghost>()
    private val recent = ArrayList<Proposal>()
    private var seq = 0

    @Volatile private var attached = false
    @Volatile private var proposalsTotal = 0
    @Volatile private var resolved = 0
    @Volatile private var right = 0
    @Volatile private var wrong = 0
    @Volatile private var neutral = 0
    @Volatile private var sumDelta = 0.0

    // ------------------------------------------------------------------
    // Подключение
    // ------------------------------------------------------------------

    /** Идемпотентно. Вызывается из TrajectoryTracker.attach — единая точка. */
    fun attach(context: Context) {
        AdvisorLog.init(context)
        AdvisorPowers.attach(context)   // R293 ПОЛНОМОЧИЯ (флаги OFF = тень)
        if (attached) {
            TrajectoryTracker.setSnapListener { v -> runCatching { onSnap(v) } }
            return
        }
        attached = true
        // модель с диска (если оператор/конвейер положил пакет); нет — эвристика
        runCatching {
            val f = File(context.filesDir, MODEL_FILE)
            if (f.exists()) PositionAdvisorScorer.loadModel(f.readText())
        }
        restoreScorecard()
        TrajectoryTracker.setSnapListener { v -> runCatching { onSnap(v) } }
    }

    /** Перезагрузка модели с диска (будущий импорт из UI/штаба). */
    fun reloadModel(context: Context): Boolean = runCatching {
        val f = File(context.filesDir, MODEL_FILE)
        if (f.exists()) PositionAdvisorScorer.loadModel(f.readText()) else false
    }.getOrDefault(false)

    /** Табло по исходам призраков из хвоста журнала (после перезапуска). */
    private fun restoreScorecard() {
        AdvisorLog.tailLines(RESTORE_TAIL_LINES).forEach { ln ->
            runCatching {
                val o = JSONObject(ln)
                when (o.optString("t")) {
                    "p" -> proposalsTotal++
                    "g" -> noteOutcome(o.optDouble("d", 0.0))
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Поток снимков
    // ------------------------------------------------------------------

    @Synchronized
    internal fun onSnap(v: TrajectoryTracker.SnapView) {
        val key = "${v.engine}|${v.pid}"
        if (v.event == "close") {
            // финальное разрешение призраков позиции по последней цене
            ghosts.values.filter { it.posKey == key }.toList().forEach { g ->
                resolveDueMarks(g, v.px, v.upPct, v.nowMs)
                writeOutcome(g, "close", v.px, v.upPct, v.nowMs)
                ghosts.remove(g.id)
            }
            books.remove(key)
            expireGhosts(v.nowMs)
            return
        }
        var b = books[key]
        if (b == null) {
            b = PosBook(v.engine, v.pid, v.symbol, v.side, v.entry,
                v.px, v.upPct, v.nowMs)
            books[key] = b
        } else {
            b.symbol = v.symbol; b.side = v.side
            if (v.entry > 0) b.entry = v.entry
            b.lastPx = v.px; b.lastUp = v.upPct; b.lastSeenMs = v.nowMs
        }
        // отметки действующих призраков этой позиции
        ghosts.values.filter { it.posKey == key }.toList().forEach { g ->
            resolveDueMarks(g, v.px, v.upPct, v.nowMs)
            if (g.m15Done && g.m60Done) {
                b.closeGhostId = null
                ghosts.remove(g.id)
            }
        }
        expireGhosts(v.nowMs)
        maybePropose(key, b, v)
    }

    /** Отметки +15/+60 мин по тику позиции. */
    private fun resolveDueMarks(g: Ghost, px: Double, upPct: Double, nowMs: Long) {
        if (!g.m15Done && nowMs - g.atMs >= GHOST_M15_MS) {
            writeOutcome(g, "m15", px, upPct, nowMs)
            g.m15Done = true
        }
        if (!g.m60Done && nowMs - g.atMs >= GHOST_M60_MS) {
            writeOutcome(g, "m60", px, upPct, nowMs)
            g.m60Done = true
        }
    }

    /** Истёкшие призраки молчащих позиций (движок пропал из волн). */
    private fun expireGhosts(nowMs: Long) {
        if (ghosts.isEmpty()) return
        ghosts.values.toList().forEach { g ->
            val b = books[g.posKey] ?: return@forEach
            if (nowMs - b.lastSeenMs >= GHOST_EXPIRE_MS) {
                if (!g.m15Done) writeOutcome(g, "m15", b.lastPx, b.lastUp, nowMs)
                if (!g.m60Done) writeOutcome(g, "m60", b.lastPx, b.lastUp, nowMs)
                writeOutcome(g, "exp", b.lastPx, b.lastUp, nowMs)
                b.closeGhostId = null
                ghosts.remove(g.id)
                books.remove(g.posKey)
            }
        }
    }

    // ------------------------------------------------------------------
    // Решение
    // ------------------------------------------------------------------

    /** Этап B: счётчики кодов находок из extras снимка (подмешал адаптер
     *  контура; у IHG/АЦТА кодов нет — нули). Словарь версионирован. */
    internal fun flagCounts(extras: Map<String, String>): DoubleArray {
        val v = DoubleArray(AnalyticsSense.FLAG_DICT.size)
        val of = extras["of"].orEmpty()
        if (of.isEmpty()) return v
        of.split('|').forEach { c ->
            val i = AnalyticsSense.FLAG_DICT.indexOf(c)
            if (i >= 0) v[i] += 1.0
        }
        return v
    }

    /** Вектор признаков (порядок PositionAdvisorScorer.FEATURES). */
    internal fun featuresOf(v: TrajectoryTracker.SnapView): DoubleArray {
        val fr = v.extras["fr"]?.toDoubleOrNull() ?: 0.0
        val eng = when (v.engine) { "IHG" -> 0.0; "CONTOUR" -> 1.0; "ACTA" -> 2.0; else -> 3.0 }
        val paper = if (v.extras["md"] == "PAPER") 1.0 else 0.0
        val blk = when (v.extras["blk"]) {
            "B1" -> 1.0; "B2" -> 2.0; "B3" -> 3.0; "B4" -> 4.0; else -> 0.0 }
        val side = if (v.side == "S") -1.0 else 1.0
        val base = doubleArrayOf(
            v.upPct, v.mfePct, v.maePct, v.mfePct - v.upPct,
            ln(1.0 + max(0.0, v.ageMin)),
            min(20.0, max(-20.0, v.dtpPct)),
            min(20.0, max(-20.0, v.dslPct)),
            v.tvolPct, v.muPct, side, v.lev, fr, eng, paper, blk)
        return base + flagCounts(v.extras)
    }

    /**
     * Политика решения. Модель загружена → пороговая политика по p(удержание);
     * нет → прозрачная эвристика. Оба мозга НИКОГДА не предлагают добавку
     * и не двигают уровни дальше — только инвариантные действия.
     */
    internal fun decide(v: TrajectoryTracker.SnapView, pHold: Double?): Decision? {
        val giveback = v.mfePct - v.upPct
        // R300 «СТЕНА»: РОЖДЕНА МЁРТВОЙ — первая проверка, выше модели и
        // прочих эвристик. Стоп ближе минимального буфера экстремума на
        // первых минутах жизни = премиса мертва (урок 05.10): немедленный
        // выход, в обход кулдауна (force). Второй контур после гейтов
        // премисы движка: всё, что проскочило рождение, умирает здесь.
        if (v.ageMin < H_BORN_DEAD_AGE && v.dslPct > 0.0 && v.dslPct < H_BORN_DEAD_DSL) {
            return Decision(Action.CLOSE_EARLY, 0.9,
                "позиция рождена мёртвой: стоп в ${"%.3f".format(v.dslPct)}% от цены " +
                    "(невозможно при честном рождении, минимум 0.05%) — " +
                    "выйти немедленно (R300)", force = true)
        }
        if (pHold != null) {
            if (pHold < M_CLOSE_P) {
                val conf = min(1.0, (M_CLOSE_P - pHold) / M_CLOSE_P + 0.3)
                return Decision(Action.CLOSE_EARLY, conf,
                    "модель: удержание неблагоприятно (p=${pct(pHold)}) — выйти досрочно")
            }
            if (pHold < M_TIGHT_P && giveback >= H_TIGHT_GIVEBACK) {
                return Decision(Action.TIGHTEN_SL, 0.5,
                    "модель слабо верит в удержание (p=${pct(pHold)}), " +
                        "от пика отдано ${r1(giveback)} п.п. — подтянуть стоп")
            }
            return null
        }
        // ---- эвристика ----
        if (v.maePct <= H_CLOSE_MAE && v.upPct <= H_CLOSE_UP && v.dslPct > H_CLOSE_DSL) {
            return Decision(Action.CLOSE_EARLY, 0.6,
                "позиция тонет (up ${r1(v.upPct)}%, пузо ${r1(v.maePct)}%), " +
                    "до стопа ещё ${r1(v.dslPct)}% — резать раньше стопа")
        }
        if (v.mfePct >= H_TIGHT_MFE && giveback >= H_TIGHT_GIVEBACK) {
            return Decision(Action.TIGHTEN_SL, 0.55,
                "от пика ${r1(v.mfePct)}% отдано ${r1(giveback)} п.п. — " +
                    "подтянуть стоп к безубытку")
        }
        if (v.upPct >= H_TP_UP && v.dtpPct >= H_TP_DTP && giveback <= H_TP_GIVEBACK) {
            return Decision(Action.TAKE_PROFIT, 0.5,
                "прибыль ${r1(v.upPct)}% при далёкой цели (${r1(v.dtpPct)}%) — " +
                    "зафиксировать у текущих уровней")
        }
        return null
    }

    private fun maybePropose(key: String, b: PosBook, v: TrajectoryTracker.SnapView) {
        if (v.event != "tick" && v.event != "open") return
        val feats = featuresOf(v)
        val pHold = PositionAdvisorScorer.score(feats)
        val d = decide(v, pHold) ?: return
        // кулдаун на (позиция, действие); R300: force-решения (премиса
        // мертва) кулдаун не задерживает — каждая минута такой позиции убыток
        if (!d.force) {
            val last = b.lastProposalAt[d.action]
            if (last != null && v.nowMs - last < COOLDOWN_MS) return
        }
        // один неразрешённый призрак выхода на позицию
        if (d.action == Action.CLOSE_EARLY && b.closeGhostId != null) return
        val id = "a${v.nowMs}_${++seq}"
        b.lastProposalAt[d.action] = v.nowMs
        proposalsTotal++
        AdvisorLog.append(AdvisorLog.proposalLine(
            id = id, ts = v.nowMs, eng = v.engine, pid = v.pid, sym = v.symbol,
            side = v.side, action = actionCode(d.action), conf = d.conf,
            pHold = pHold, px = v.px, reason = d.reason))
        if (d.action == Action.CLOSE_EARLY) {
            ghosts[id] = Ghost(id, key, v.symbol, v.side, v.px, v.upPct, v.nowMs)
            b.closeGhostId = id
        }
        val prop = Proposal(id, v.engine, v.pid, v.symbol, v.side, d.action,
            d.conf, pHold, v.px, d.reason, v.nowMs)
        recent.add(prop)
        while (recent.size > MAX_RECENT) recent.removeAt(0)
        // R293 «ПОЛНОМОЧИЯ»: если оператор дал полномочия (флаг движка ON
        // после зелёного жюри), контроллер исполнит предложение с проверкой
        // железных инвариантов; OFF — вызов мгновенно возвращается (тень).
        runCatching { AdvisorPowers.onProposal(prop) }
    }

    private fun writeOutcome(g: Ghost, by: String, px: Double, upPct: Double, nowMs: Long) {
        val delta = upPct - g.up0
        AdvisorLog.append(AdvisorLog.outcomeLine(g.id, by, px, delta, nowMs))
        noteOutcome(delta)
    }

    private fun noteOutcome(delta: Double) {
        resolved++
        sumDelta += delta
        when {
            delta <= -RIGHT_BAND -> right++
            delta >= RIGHT_BAND -> wrong++
            else -> neutral++
        }
    }

    // ------------------------------------------------------------------
    // Витрина для UI
    // ------------------------------------------------------------------

    @Synchronized
    fun recentProposals(): List<Proposal> = recent.toList().asReversed()

    fun scorecard(): Scorecard {
        val rw = right + wrong
        return Scorecard(
            proposalsTotal = proposalsTotal,
            ghostOpen = ghosts.size,
            resolved = resolved,
            right = right, wrong = wrong, neutral = neutral,
            avgDelta = if (resolved > 0) sumDelta / resolved else 0.0,
            accuracy = if (rw > 0) right * 100.0 / rw else 0.0,
            modelTag = if (PositionAdvisorScorer.modelLoaded)
                PositionAdvisorScorer.modelTag else "",
        )
    }

    /** Тестовый сброс (JVM-тесты). */
    @Synchronized
    internal fun resetForTests() {
        books.clear(); ghosts.clear(); recent.clear()
        proposalsTotal = 0; resolved = 0; right = 0; wrong = 0; neutral = 0
        sumDelta = 0.0; seq = 0; attached = false
    }

    // ---- утилиты ----

    internal fun actionCode(a: Action): String = when (a) {
        Action.CLOSE_EARLY -> "C"; Action.TIGHTEN_SL -> "T"; Action.TAKE_PROFIT -> "P" }

    private fun pct(v: Double): String = "${(v * 100).toInt()}%"
    private fun r1(v: Double): String = "%.1f".format(v)
}
