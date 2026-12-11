package com.cryptobot.app.engine

/**
 * R365 «ОДИН POLICY» — Этап 2 реанимации контура IHG-2 (аудит 07.12.2026,
 * корневое решение К1): ДВА МОЗГА на один движок упразднены как архитектурная
 * форма. Единственный модуль политики производит Ihg2Cmd; Ihg2Brain (правила +
 * EWMA-ведра) и IhgNeuralCenter (TCN) существуют только как его внутренние
 * компоненты. IhgBotManager больше не собирает решения из двух источников
 * ad-hoc — он зовёт decide() и исполняет результат.
 *
 * ═══════════ СПЕЦИФИКАЦИЯ ПРИОРИТЕТОВ (единственный документ) ═══════════
 * Каждый такт политики исполняется СТРОГО в этом порядке:
 *
 *   ADVISORS (советники — только советы и скейлеры внутри клампов; сами
 *   ничего не исполняют и ордеров не создают):
 *     A1. Сонар (IhgSonar.council, 5 голосов) → sonarDir.
 *     A2. Радар манипуляций: только ПОДТВЕРЖДЁННЫЙ прогноз (R315-А: триггер-
 *         фоллов + TTL 45 мин; сырой прекурсор защёлкивал паузы — упразднён
 *         на входе) → radarPrecursor. Вето радара в accept-гейтах нет
 *         (vc363: advisory-тег RADAR-ADVISORY, hit rate меряется досье).
 *     A3. TCN direction (directionFirst): shadow-оценка LONG/SHORT до
 *         Entry Core. SIM — всегда; LIVE — только при ручном допуске
 *         validated+executionValidated модели (neuralLiveEnabled).
 *   POLICY (правила + EWMA, Ihg2Brain.evaluate):
 *     единственный производитель предложений Ihg2Cmd из состояния ядра
 *     и советов A1–A3. Обучение вёдер (learn/learnOpenRisk) — внутри evaluate,
 *     идемпотентно по cycleId.
 *   ADVISOR-SCORING (IhgNeuralCenter.orchestrate):
 *     скоринг/отклонение кандидатов политики ВНУТРИ клампов конфига;
 *     SetLegMul/SetStepMul/SetTpMul — скейлеры; exit-команды открытых сторон.
 *     SIM: сбой inference — fail-closed (новые входы закрыты, safety-команды
 *     проходят). LIVE без ручного допуска — bypass: команды политики
 *     проходят неизменными.
 *   GOVERNOR (IhgRiskGovernor.enforce, вызывается внутри orchestrate) —
 *     финальный риск-гейт, последнее слово по каждой команде.
 *
 * Неприкосновенно для всех слоёв: экономический пол ядра
 * (TP ≥ 4×(maker+taker), Решение 4), доктринальные клампы IhgDoctrine
 * (brain*Mul), исполнимость решений ядра (decisionValid / decisionExecutable,
 * R362).
 *
 * Правило шва: команды рождаются ТОЛЬКО в decide(). Консоль советника
 * (uiState / ledger / LIVE-допуск / rollback) — чтение состояния и
 * конфигурация, а не производство команд; для остановленных ботов менеджер
 * читает консоль напрямую из общего IhgNeuralCenter (тот же инстанс).
 * Атрибуция автора (vc363) сохраняется: author каждого EntryDecision
 * доезжает до записи цикла и authorStats ядра.
 */
class Ihg2PolicyCenter(
    val botId: String,
    val symbol: String,
    private val brain: Ihg2Brain,
    private val neural: IhgNeuralCenter,
) {

    /** ЕДИНСТВЕННАЯ точка рождения команд контура. Порядок слоёв — по
     *  спецификации в шапке файла; менять только с переписыванием спецификации. */
    fun decide(
        cfg: IhgConfig,
        st: Ihg2State,
        snap: IhgTaskScanner.Snapshot?,
        radar: IhgRadar,
        nowMs: Long,
    ): List<Ihg2Cmd> {
        // A1: совет сонара (5 голосов) — направление, не вето
        val councilDir = if (snap != null && snap.fastCandles.isNotEmpty())
            IhgSonar.council(st.adx, st.trendDir, snap.fastCandles,
                st.fundingRate8h, snap.cvdSlope, snap.oiChgPct).dir
        else 0
        // A2: мозгу — только ПОДТВЕРЖДЁННЫЙ прогноз радара (R315-А)
        val radarPrecursor = radar.predictDir(nowMs)
        // A3: TCN direction-совет (SIM всегда; LIVE — ручной допуск)
        val direction = if (cfg.paperMode || cfg.neuralLiveEnabled)
            neural.directionFirst(cfg, st, nowMs) else null
        // P: правиловая политика + EWMA-ведра (learn — внутри, идемпотентно)
        val proposed = brain.evaluate(st, councilDir, radarPrecursor, nowMs,
            direction)
        // ADVISOR-SCORING + GOVERNOR: TCN в клампах, IhgRiskGovernor — финал
        return neural.orchestrate(cfg, st, proposed, nowMs)
    }

    // ── наблюдение фактов (event ledger; решений здесь не рождается) ──

    fun observe(cfg: IhgConfig, st: Ihg2State, nowMs: Long) =
        neural.observeState(cfg, st, nowMs)

    // ── консоль советника (чтение/конфигурация, не команды) ──

    fun uiState(cfg: IhgConfig): IhgNeuralUiState = neural.uiState(cfg)

    fun enableLiveNeural(cfg: IhgConfig, version: String,
                         nowMs: Long = System.currentTimeMillis()): IhgConfig =
        neural.enableLive(cfg, version, nowMs)

    fun disableLiveNeural(cfg: IhgConfig,
                          nowMs: Long = System.currentTimeMillis()): IhgConfig =
        neural.disableLive(cfg, nowMs)

    fun rollbackNeuralSim(): String? = neural.rollbackSim()

    fun writeNeuralLedger(out: Appendable, jsonl: Boolean = false) {
        if (jsonl) neural.writeJsonl(botId, symbol, out)
        else neural.writeText(botId, symbol, out)
    }

    fun exportNeuralLedger(jsonl: Boolean = false): String =
        buildString { writeNeuralLedger(this, jsonl) }

    // ── правиловое ядро политики (делегация; решения — только через decide) ──

    /** Персональное задание сканера — чистое планирование мозга. */
    fun scanTask(
        st: Ihg2State,
        nowMs: Long,
        previous: IhgScanTaskSpec? = null,
        feedReady: Boolean = false,
        bootstrapping: Boolean = false,
    ): IhgScanTaskSpec? = brain.scanTask(st, nowMs, previous, feedReady, bootstrapping)

    /** R305: ребинд конфигурации без потери EWMA-опыта. */
    fun updateConfig(c: IhgConfig) = brain.updateConfig(c)

    fun exportJson(): String = brain.exportJson()

    fun importJson(json: String?) = brain.importJson(json)

    fun pulse(st: Ihg2State): String = brain.pulse(st)

    fun note(st: Ihg2State): String = brain.note(st)

    fun episodesSnapshot(): List<String> = brain.episodesSnapshot()

    companion object {
        /** Защитное задание сканера для ОСТАНОВЛЕННОГО бота с сохранённым
         *  снимком риска: планирование — чистая функция мозга, живого центра
         *  (и советников) не требует. */
        fun protectiveScanTask(cfg: IhgConfig, state: Ihg2State, nowMs: Long): IhgScanTaskSpec? =
            Ihg2Brain(cfg)
                .scanTask(state, nowMs, previous = null, feedReady = false)
    }
}
