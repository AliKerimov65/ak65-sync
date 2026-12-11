package com.cryptobot.app.engine

/**
 * R292 «СОВЕТЧИК ПОСЛЕ ВХОДА» — этап A моста AnalyticsSense (дизайн 04.10 в plan.md).
 *
 * Единый блок-агностичный мост между аналитическими модулями (Аудит контура,
 * Анализ алгоритма, Аналитика блока — ScannerAuditor / OrderEffectAnalyzer)
 * и нейроконтуром. Три потребителя, ОДИН источник истины: оператор в UI и
 * советник видят один и тот же вердикт, расхождений нет.
 *
 *   1) orderFlags(orderId)  — живые коды находок ордера → extras снимков R291
 *      и вектор признаков советника (этап B: счётчики по версионированному
 *      словарю FLAG_DICT — смена правил анализатора ≠ скрытая смена признаков);
 *   2) contourContext()     — факты контура (активные, закрытые за час, WR часа)
 *      + сводка живого аудита (FAIL/WARN сейчас) → контекст снимков и советника;
 *   3) blockVerdicts()      — вердикты блоков (матожидание/WR/PF) → вход отбора
 *      и динамических капов мозгов R294 и жюри champion-challenger R293.
 *
 * Мост НИЧЕГО не вычисляет сам по бирже и не дублирует сенсоры IHG/АЦТА:
 * провайдеры подключает адаптер (ScannerOrderEngine) к своим живым данным.
 * Все чтения кэшируются на TTL_MS (вычисления дешевы, ≤ MAX_ORDERS ордеров,
 * но дёргать анализ каждые 20 секунд без нужды незачем).
 *
 * Нулевые торговые полномочия: мост только читает.
 */
object AnalyticsSense {

    /** Версия словаря кодов находок. Меняется ТОЛЬКО вместе с FLAG_DICT —
     *  оффлайн-обучение советника сверяет версию словаря с версией признаков. */
    const val FLAG_DICT_V = 1

    /** Словарь кодов находок v1 (порядок фиксирован — это индексы признаков). */
    val FLAG_DICT = listOf(
        "BE_MISSING",         // TP1 исполнен, стоп не в безубытке
        "FRACTION_MISMATCH",  // дробные ступени не сходятся с объёмом
        "MISSED_TP1",         // цена достигала TP1, фиксации не было
        "TRAIL_ARM_STATE",    // рассинхрон состояния трейлинга
        "FAST_LOSS",          // быстрый убыток после входа
        "GAVE_BACK",          // достигали TP2, закрыты без прибыли
        "LIQUIDATED",         // ликвидация
        "SL_SLIPPAGE",        // проскальзывание стопа
        "ORDER_ERROR",        // статус ERROR
    )

    /** Факты контура (поток ордеров), без фантазий — только то, что измерено. */
    data class ContourContext(
        val activeOrders: Int,
        val closedLastHour: Int,
        val winRateLastHour: Double,  // % побед среди закрытых за час (0 если нет закрытых)
    )

    /** R294-Б: структурированная сводка эффективности блока (источник —
     *  OrderEffectAnalyzer.perBlockStats). Кормит жюри R293 и панель
     *  оператора. Ключи мапы: "B1".."B4". */
    data class BlockPerf(
        val deals: Int,
        val expectancyUsdt: Double,
        val profitFactor: Double,
        val winRatePct: Double,
    )

    // ---- провайдеры (подключает адаптер движка; по умолчанию — пусто) ----

    @Volatile private var liveFindingsProvider:
        () -> List<OrderEffectAnalyzer.Finding> = { emptyList() }
    @Volatile private var contourContextProvider:
        () -> ContourContext = { ContourContext(0, 0, 0.0) }
    @Volatile private var blockVerdictsProvider:
        () -> Map<String, String> = { emptyMap() }
    @Volatile private var blockPerfProvider:
        () -> Map<String, BlockPerf> = { emptyMap() }

    fun wire(
        liveFindings: () -> List<OrderEffectAnalyzer.Finding>,
        contourContext: () -> ContourContext,
        verdicts: () -> Map<String, String>,
        blockPerf: () -> Map<String, BlockPerf> = { emptyMap() },
    ) {
        liveFindingsProvider = liveFindings
        contourContextProvider = contourContext
        blockVerdictsProvider = verdicts
        blockPerfProvider = blockPerf
        cacheTs = 0L // сброс кэша при переподключении
    }

    /** Тестовый сброс (JVM-тесты): мост возвращается к пустым провайдерам. */
    internal fun resetForTests() {
        wire({ emptyList() }, { ContourContext(0, 0, 0.0) }, { emptyMap() }, { emptyMap() })
    }

    // ---- кэш (TTL) ----

    private const val TTL_MS = 60_000L
    @Volatile private var cacheTs = 0L
    @Volatile private var cacheFindings: List<OrderEffectAnalyzer.Finding> = emptyList()
    @Volatile private var cacheContext: ContourContext = ContourContext(0, 0, 0.0)
    @Volatile private var cacheVerdicts: Map<String, String> = emptyMap()
    @Volatile private var cachePerf: Map<String, BlockPerf> = emptyMap()

    @Synchronized private fun refresh(nowMs: Long) {
        if (nowMs - cacheTs < TTL_MS) return
        cacheFindings = runCatching { liveFindingsProvider() }.getOrDefault(emptyList())
        cacheContext = runCatching { contourContextProvider() }
            .getOrDefault(ContourContext(0, 0, 0.0))
        cacheVerdicts = runCatching { blockVerdictsProvider() }.getOrDefault(emptyMap())
        cachePerf = runCatching { blockPerfProvider() }.getOrDefault(emptyMap())
        cacheTs = nowMs
    }

    // ---- потребитель 1: коды находок ордера ----

    /** Живые коды находок ордера (порядок стабилен: FAIL → WARN → INFO, далее по словарю). */
    fun orderFlags(orderId: String, nowMs: Long = System.currentTimeMillis()): List<String> {
        refresh(nowMs)
        val mine = cacheFindings.filter { it.orderId == orderId }
        val rank = { c: String -> FLAG_DICT.indexOf(c).let { if (it < 0) Int.MAX_VALUE else it } }
        return mine.sortedWith(
            compareBy<OrderEffectAnalyzer.Finding> { -it.severity.ordinal }
                .thenBy { rank(it.code) }).map { it.code }
    }

    /** Этап B: счётчики кодов по версионированному словарю (длина = FLAG_DICT.size). */
    fun flagsVec(orderId: String, nowMs: Long = System.currentTimeMillis()): DoubleArray {
        val codes = orderFlags(orderId, nowMs)
        val v = DoubleArray(FLAG_DICT.size)
        codes.forEach { c ->
            val i = FLAG_DICT.indexOf(c)
            if (i >= 0) v[i] += 1.0
        }
        return v
    }

    /** Худшая важность среди находок ордера: 0 — нет, 1 — INFO, 2 — WARN, 3 — FAIL. */
    fun flagSeverityMax(orderId: String, nowMs: Long = System.currentTimeMillis()): Int {
        refresh(nowMs)
        var m = 0
        cacheFindings.forEach {
            if (it.orderId == orderId) {
                val s = when (it.severity) {
                    OrderEffectAnalyzer.Severity.INFO -> 1
                    OrderEffectAnalyzer.Severity.WARN -> 2
                    OrderEffectAnalyzer.Severity.FAIL -> 3
                }
                if (s > m) m = s
            }
        }
        return m
    }

    // ---- потребитель 2: контекст контура ----

    fun contourContext(nowMs: Long = System.currentTimeMillis()): ContourContext {
        refresh(nowMs)
        return cacheContext
    }

    /** FAIL сейчас (из кэша живого аудита). */
    fun healthFails(nowMs: Long = System.currentTimeMillis()): Int {
        refresh(nowMs)
        return cacheFindings.count { it.severity == OrderEffectAnalyzer.Severity.FAIL }
    }

    /** WARN сейчас (из кэша живого аудита). */
    fun healthWarns(nowMs: Long = System.currentTimeMillis()): Int {
        refresh(nowMs)
        return cacheFindings.count { it.severity == OrderEffectAnalyzer.Severity.WARN }
    }

    // ---- потребитель 3: вердикты блоков (R293 жюри / R294 капы мозгов) ----

    fun blockVerdicts(nowMs: Long = System.currentTimeMillis()): Map<String, String> {
        refresh(nowMs)
        return cacheVerdicts
    }

    // ---- потребитель 4 (R294-Б): структурированная эффективность блоков ----

    /** Структурированная сводка по блокам ("B1".."B4") для капов мозгов и жюри. */
    fun blockPerf(nowMs: Long = System.currentTimeMillis()): Map<String, BlockPerf> {
        refresh(nowMs)
        return cachePerf
    }
}
