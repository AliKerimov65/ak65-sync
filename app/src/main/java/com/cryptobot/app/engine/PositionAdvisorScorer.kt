package com.cryptobot.app.engine

import kotlin.math.exp
import org.json.JSONObject

/**
 * R292 «СОВЕТЧИК ПОСЛЕ ВХОДА» — GBDT-скорер ПОСЛЕ входа (теневой советник,
 * НЕ суверен). Дополняет MlScorer (который оценивает момент ВХОДА в роутере):
 * здесь оценивается ОТКРЫТАЯ позиция раз в минуту по признакам траектории
 * R291 + коды находок AnalyticsSense (этап B).
 *
 * Рамки доктрины те же, что у MlScorer:
 *  - советник ТОЛЬКО предлагает (ТЕНЬ), исполнение — не его слой (R293);
 *  - инференс на устройстве из JSON-пакета деревьев, формат идентичен
 *    MlScorer (совместим с экспортом sklearn/LightGBM тем же экспортёром);
 *  - переобучение оффлайн на trajectory.jsonl (метки: first-hit TP-раньше-SL
 *    в окне 60 мин / форвард up_60 выше барьера);
 *  - champion-challenger: продвижение в БОЙ только через ghost-отчёт R293.
 *
 * Метка модели: P(удержание благоприятно) — вероятность, что держать позицию
 * лучше, чем выйти сейчас. Низкая вероятность → теневое предложение выхода.
 *
 * Признаки (порядок фиксирован FEATURES; индексы 15..23 — словарь
 * AnalyticsSense.FLAG_DICT v1, версия сверяется при обучении):
 *  up, mfe, mae, giveback, age_log, dtp, dsl, tvol, mu, side, lev, fr,
 *  eng(0=IHG,1=CONTOUR,2=ACTA), paper(0/1), blk(0=нет,1..4=Б1..Б4),
 *  f_* — счётчики кодов находок ордера.
 */
object PositionAdvisorScorer {

    val FEATURES: List<String> = listOf(
        "up", "mfe", "mae", "giveback", "age_log", "dtp", "dsl", "tvol",
        "mu", "side", "lev", "fr", "eng", "paper", "blk",
    ) + AnalyticsSense.FLAG_DICT.map { "f_" + it.lowercase() }

    const val FEATURES_V = 1

    /** Узел дерева: f — индекс признака (−1 = лист), t — порог, l/r — дети, v — лист. */
    private data class Node(val f: Int, val t: Double, val l: Int, val r: Int, val v: Double)

    private var trees: List<List<Node>> = emptyList()
    private var baseMargin: Double = 0.0
    @Volatile var modelLoaded: Boolean = false
        private set
    @Volatile var modelTag: String = ""
        private set

    val treeCount: Int get() = trees.size

    /** P(удержание благоприятно | признаки); null — модель не загружена. */
    fun score(feats: DoubleArray): Double? {
        if (!modelLoaded || feats.size != FEATURES.size) return null
        var m = baseMargin
        for (tree in trees) {
            var idx = 0
            var guard = 0
            while (guard++ < 64) {
                val n = tree.getOrNull(idx) ?: break
                if (n.f < 0) { m += n.v; break }
                idx = if (feats.getOrElse(n.f) { 0.0 } <= n.t) n.l else n.r
                if (idx < 0) break
            }
        }
        return 1.0 / (1.0 + exp(-m))
    }

    /**
     * Загрузка JSON-пакета (формат MlScorer): {"tag":"...", "base":0.0,
     *  "dict_v":1, "features_v":1,
     *  "trees":[{"nodes":[{"f":0,"t":1.2,"l":1,"r":2,"v":0}, ...]}, ...]}.
     * Несовпадение версий словаря/признаков — отказ (скрытая смена признаков
     * хуже отсутствия модели). Битый пакет — молча отказ, работает эвристика.
     */
    fun loadModel(json: String): Boolean {
        if (json.isBlank()) { unload(); return false }
        return runCatching {
            val root = JSONObject(json)
            if (root.optInt("features_v", FEATURES_V) != FEATURES_V) return false
            if (root.optInt("dict_v", AnalyticsSense.FLAG_DICT_V) != AnalyticsSense.FLAG_DICT_V)
                return false
            val arr = root.getJSONArray("trees")
            val ts = mutableListOf<List<Node>>()
            for (i in 0 until arr.length()) {
                val ns = arr.getJSONObject(i).getJSONArray("nodes")
                val nodes = mutableListOf<Node>()
                for (j in 0 until ns.length()) {
                    val o = ns.getJSONObject(j)
                    nodes += Node(o.optInt("f", -1), o.optDouble("t"),
                        o.optInt("l", -1), o.optInt("r", -1), o.optDouble("v"))
                }
                if (nodes.isNotEmpty()) ts += nodes
            }
            if (ts.isEmpty()) error("пустой пакет деревьев")
            trees = ts
            baseMargin = root.optDouble("base", 0.0)
            modelTag = root.optString("tag", "gbdt-advisor")
            modelLoaded = true
            true
        }.getOrElse {
            unload()
            false
        }
    }

    private fun unload() {
        modelLoaded = false
        trees = emptyList()
        modelTag = ""
    }
}
