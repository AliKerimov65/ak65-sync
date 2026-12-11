package com.cryptobot.app.engine

// ═══════════════ IHG-2 — НЕЙРОСЕТЬ (R301: активная, с первого тика) ═══════════════
// Наследница ликвидированного регулятора: автопилот (шаг/размер ноги/компенсатор),
// тюнер (EWMA-контексты на закрытых циклах), плюс полномочия R301 — дистанция
// тейка, раздвижка (переякоривание пустых сторон), выход из ножниц, паузы сторон
// по радару манипуляций. R304: контур райдера упразднён — сбор тренда целиком
// на полномочиях ноги/шага/тейка (TREND_LEG_MUL, WIDE_STEP, TP_TREND_MUL).
// Решения уходят в ядро командами Ihg2Cmd,
// ядро применяет их сквозь жёсткие клампы (экономический пол неприкосновенен).
//
// Чистая JVM-логика: без андроида, без часов — всё время приходит параметром.

/** Контекст обучения: сторона × согласие с трендом × волатильность. */
data class Ihg2BrainKey(val side: IhgLegSide, val align: Int, val atrHigh: Boolean,
    val strategy: String = "DIR",
    /** R363: exploration-циклы (SIM-холодный старт, edge не доказан) учатся в
     *  отдельных вёдрах — Wilson-статистика эксплуатации не размывается. */
    val exploration: Boolean = false)

/** EWMA-ведро статистики контекста (наследие тюнера R97). */
data class Ihg2BrainBucket(
    var n: Int = 0,
    var win: Double = 0.5,        // EWMA доля побед
    var avgNet: Double = 0.0,     // EWMA нетто цикла, USDT
    var avgNetHour: Double = 0.0, // нетто, нормированное на время жизни цикла
    var avgPain: Double = 0.0,    // EWMA пиковой боли (≤0), USDT
)

class Ihg2Brain(private var config: IhgConfig) {

    /** R305: ребинд конфигурации без потери опыта — настройки карточки правятся
     *  на ходу и перехватываются при стоп/старте; мозг живёт по СВЕЖЕЙ
     *  конфигурации, накопленные ведра EWMA не трогаются. */
    fun updateConfig(c: IhgConfig) { config = c }

    /** Мозг владеет рыночным заданием своей монеты. Сканер лишь исполняет
     *  возвращённый контракт; stopped flat намеренно возвращает null. */
    fun scanTask(
        st: Ihg2State,
        nowMs: Long,
        previous: IhgScanTaskSpec? = null,
        feedReady: Boolean = false,
        bootstrapping: Boolean = false,
    ): IhgScanTaskSpec? = IhgScanTaskPlanner.build(
        config, st, nowMs, previous, feedReady, bootstrapping)

    companion object {
        const val ALPHA = 0.25               // скорость EWMA (тюнер)
        const val MIN_N = 8                  // минимум циклов в ведре для доверия
        const val WIN_LO = 0.40              // ниже — контекст проигрышный
        const val MAX_BUCKETS = 128
        const val CMD_GAP_MS = 60_000L       // антиспам: один класс команды раз в минуту
        const val STUCK_PCT = 2.0            // зависшая сторона: минус % эквити
        const val STUCK_AGE_MS = 6 * 3_600_000L
        const val COUNTER_LEG_MUL = 1.4      // компенсатор: усиление противоположной ноги
        const val TREND_LEG_MUL = 1.25       // нога по тренду
        const val AGAINST_LEG_MUL = 0.6      // нога против тренда
        const val TIGHT_STEP = 0.8           // сужение шага (под водой, тихо)
        const val WIDE_STEP = 1.15           // раздвижка шага (тренд, масса в плюсе)
        const val TP_TREND_MUL = 1.3         // дать трендовой корзине бежать
        const val TP_NEUTRAL_MUL = 1.1
        const val EP_RING = 60               // R312-В: глубина эпизодической памяти
        const val STUCK_LADDER_STRETCH = 1.5 // R312-Б: шаг зависшей стороны растянут (чинит доза, не сетка)
        const val PAUSE_RENEW_MS = 5 * 60_000L  // R315-А: продление аренды паузы (ядро держит 10)
        const val OPEN_SAMPLE_MS = 15 * 60_000L // открытый риск: время, не частота тиков
        const val CONSUMED_RING = 256       // исполненные паспорта не запускаются повторно на том же баре
        const val MAX_GRID_REANCHORS = 4     // предел перестановок одной planId-кампании
    }

    private val buckets = LinkedHashMap<Ihg2BrainKey, Ihg2BrainBucket>()
    private val seenCycles = LinkedHashSet<String>()
    private val lastCmdMs = HashMap<String, Long>()
    // R312-В: эпизодическая память — кольцо решений с причинами (персист "ep"):
    // мозг помнит, ЧТО он решил и ЗАЧЕМ, а не только EWMA-ведра
    private val episodes = ArrayDeque<String>()   // "ms|акт|причина"
    private val lastLadderSig = HashMap<String, String>()   // антиспам эпизодов лестницы
    // R342: полный план живёт до собственного TTL, а не до конца текущей свечи.
    // Перед каждым продлением Entry Core заново проверяет все вето и нетто-EV.
    private val activeDecisions = HashMap<IhgLegSide, Ihg2EntryDecision>()
    private var activeCampaignPlan: Ihg2CampaignPlan? = null
    // R370 П6а: последняя виденная ревизия вердикта ядра о плане (рост =
    // ядро/TCN обработали SetCampaignPlan; снимок ядра — источник истины).
    private var lastSeenPlanVer = 0L
    private val consumedDecisions = LinkedHashSet<String>()
    private val lastPauseRenewMs = HashMap<String, Long>()   // R315-А: трекер продлений аренд пауз
    var learnedCycles = 0
        private set
    var learnedOpenSamples = 0
        private set
    var hourlyOpenNet = 0.0
        private set
    private var hourlyOpenPain = 0.0
    private var openSampleMs = 0L
    private var openSampleEquity = 0.0
    private var openSampleRealized = 0.0
    private var openSampleMirror = 0.0

    // ── обучение на закрытых циклах (единицах правды ядра) ──

    /** Поглощает каждую запись один раз. recordId устойчив; для legacy — составной
     *  ключ, поэтому одинаковый cycleId разных циклов больше не стирает опыт. */
    fun learn(st: Ihg2State) {
        for (c in st.cycles) {
            val identity = if (c.recordId.isNotBlank()) "rid:${c.recordId}"
                else "${c.side.name}:${c.cycleId}:${c.openMs}:${c.closeMs}"
            // Старые снимки мозга хранили только numeric cycleId. Применяем этот
            // фильтр лишь к legacy-записям без recordId: новые монотонные записи
            // с уникальным recordId никогда не поглощаются чужим старым номером.
            val consumedByLegacyId = c.recordId.isBlank() && c.cycleId.toString() in seenCycles
            if (consumedByLegacyId || !rememberSeenCycle(identity)) continue
            val hasEntryContext = c.entryRegime.isNotBlank() || c.entryAtrPct > 0.0 || c.entryTrendDir != 0
            val align = alignOf(c.side, if (hasEntryContext) c.entryTrendDir else st.trendDir)
            val atrHigh = (if (hasEntryContext) c.entryAtrPct else st.atrPct) > IhgDoctrine.ATR_PCT_DEFAULT * 1.3
            // R363: exploration-цикл уходит в своё ведро — эксплуатационная
            // статистика (bucketOf с exploration=false) его не видит.
            val key = Ihg2BrainKey(c.side, align, atrHigh, c.strategy, c.entryExploration)
            val b = buckets.getOrPut(key) {
                if (buckets.size >= MAX_BUCKETS) buckets.remove(buckets.keys.first())
                Ihg2BrainBucket()
            }
            val a = if (b.n == 0) 1.0 else ALPHA
            b.win += a * ((if (c.net > 0) 1.0 else 0.0) - b.win)
            b.avgNet += a * (c.net - b.avgNet)
            val lifetimeMs = (c.closeMs - c.openMs).coerceAtLeast(15 * 60_000L)
            val netPerHour = c.net * 3_600_000.0 / lifetimeMs
            b.avgNetHour += a * (netPerHour - b.avgNetHour)
            b.avgPain += a * (c.maxFloatMinus - b.avgPain)
            b.n++
            learnedCycles++
            // R312-В: исход цикла — эпизод памяти (чем кончилось решение)
            rememberEp(c.closeMs, "ИСХОД",
                "цикл ${c.side.ru()} закрыт: нетто ${"%.2f".format(c.net)} USDT, " +
                "ног ${c.legs}, боль ${"%.2f".format(c.maxFloatMinus)}")
        }
    }

    /** Открытый риск обучается по нетто-эквити на равных временных отрезках.
     *  Закрытый результат вычитается, чтобы один цикл не учился дважды. */
    private fun learnOpenRisk(st: Ihg2State, nowMs: Long) {
        val equity = st.netEquity()
        if (!equity.isFinite() || equity <= 0.0) return
        if (openSampleMs <= 0L || nowMs < openSampleMs) {
            openSampleMs = nowMs
            openSampleEquity = equity
            openSampleRealized = st.realizedPnl
            openSampleMirror = st.mirrorEquity
            return
        }
        // Появление/исчезновение внешнего зеркала меняет базу эквити: такое окно
        // нельзя смешивать, начинаем новое без ложного торгового результата.
        if ((openSampleMirror > 0.0) != (st.mirrorEquity > 0.0)) {
            openSampleMs = nowMs; openSampleEquity = equity
            openSampleRealized = st.realizedPnl; openSampleMirror = st.mirrorEquity
            return
        }
        val elapsed = nowMs - openSampleMs
        if (elapsed < OPEN_SAMPLE_MS) return
        val openDelta = (equity - openSampleEquity) -
            (st.mirrorEquity - openSampleMirror) - (st.realizedPnl - openSampleRealized)
        val perHour = openDelta * 3_600_000.0 / elapsed
        val a = if (learnedOpenSamples == 0) 1.0 else ALPHA
        hourlyOpenNet += a * (perHour - hourlyOpenNet)
        hourlyOpenPain += a * (minOf(0.0, openDelta) - hourlyOpenPain)
        learnedOpenSamples++
        openSampleMs = nowMs
        openSampleEquity = equity
        openSampleRealized = st.realizedPnl
        openSampleMirror = st.mirrorEquity
    }

    // ── оценка обстановки → команды ядру ──

    /**
     * Главный такт нейросети. Сенсоры: снимок ядра, совет сонара (−1/0/+1),
     * прекурсор радара манипуляций (−1/0/+1 — ожидаемое направление выноса).
     * Возвращает команды; каждый класс не чаще CMD_GAP_MS и только при смене цели.
     */
    fun evaluate(st: Ihg2State, sonarDir: Int, radarPrecursor: Int, nowMs: Long,
                 directionGuidance: IhgDirectionGuidance? = null): List<Ihg2Cmd> {
        learn(st)
        learnOpenRisk(st, nowMs)
        val out = mutableListOf<Ihg2Cmd>()
        val eq = equityOf(st)
        if (eq <= 0) return out
        // Фиксируем исполненные паспорта до выбора режима (exactly-once
        // consumed-учёт не зависит от дальнейших переключений режимов).
        st.legs.filter { it.status == Ihg2LegStatus.FILLED && it.decisionId.isNotBlank() }
            .forEach { rememberConsumed(it.decisionId) }
        // R340: режим рынка — решение мозга. Ядро лишь исполняет и ограничивает риск.
        val marketRegime = Ihg2EntryCore.classifyRegime(st, config)
        if (marketRegime.name != st.regime)
            out += Ihg2Cmd.SetRegime(marketRegime, "структура/HTF/волатильность: режим $marketRegime")

        // 1) Размер ноги по тренду (директива Али: в тренде нога растёт, против — тает)
        for (side in IhgLegSide.entries) {
            val align = alignOf(side, st.trendDir)
            var target = when {
                align > 0 -> TREND_LEG_MUL
                align < 0 -> AGAINST_LEG_MUL
                else -> 1.0
            }
            // контекст проигрышный по опыту — режем ещё
            val b = bucketOf(side, align, st)
            if (b != null && b.n >= MIN_N && b.win < WIN_LO) target *= 0.8
            if (b != null && b.n >= MIN_N && b.avgNetHour < 0.0) target *= 0.9
            if (learnedOpenSamples >= 4 && hourlyOpenNet < 0.0) target *= 0.85
            // 2) Компенсатор зависшей стороны: противоположная нога усиливается
            val opp = opposite(side)
            if (isStuck(st, opp, eq, nowMs)) target = maxOf(target, COUNTER_LEG_MUL)
            val cur = if (side == IhgLegSide.LONG) st.brainLegMulL else st.brainLegMulS
            if (kotlin.math.abs(target - cur) >= 0.05 &&
                allow("leg${side.name}", nowMs)) {
                out += Ihg2Cmd.SetLegMul(side, target, when {
                    target >= COUNTER_LEG_MUL -> "компенсатор: усиливаю ${side.ru()} против зависшей стороны"
                    align > 0 -> "тренд с нами: нога ${side.ru()} ×${"%.2f".format(target)}"
                    align < 0 -> "против тренда: нога ${side.ru()} ×${"%.2f".format(target)}"
                    else -> "нейтраль: нога ${side.ru()} ×${"%.2f".format(target)}"
                })
            }
        }

        // 3) Шаг решётки (автопилот §1): под водой в тишине — сужаем,
        //    подтверждённый тренд с прибыльной массой — раздвигаем
        run {
            val underwater = filledUnderwater(st)
            val quiet = st.atrPct <= IhgDoctrine.ATR_PCT_DEFAULT * 0.8
            // R313: «тренд» = подтверждённая структура, не ADX
            val trendy = st.structConf >= 2 && st.trendDir != 0
            val massWin = st.floatL + st.floatS > 0
            val target = when {
                underwater && quiet -> TIGHT_STEP
                trendy && massWin -> WIDE_STEP
                else -> 1.0
            }
            if (kotlin.math.abs(target - st.brainStepMul) >= 0.05 && allow("step", nowMs)) {
                out += Ihg2Cmd.SetStepMul(target, when {
                    target < 1.0 -> "тишина и корзина под водой: сужаю шаг ×$TIGHT_STEP"
                    target > 1.0 -> "тренд подтверждён, масса в плюсе: раздвигаю шаг ×$WIDE_STEP"
                    else -> "шаг возвращаю к базе"
                })
            }
        }

        // 4) Дистанция тейка: доминирующая корзина по тренду — даём бежать
        run {
            val dom = if (st.frzL >= st.frzS) IhgLegSide.LONG else IhgLegSide.SHORT
            val domAlign = alignOf(dom, st.trendDir)
            val target = when {
                domAlign > 0 -> TP_TREND_MUL
                domAlign == 0 -> TP_NEUTRAL_MUL
                else -> 1.0   // против тренда — берём быстро у экономического пола
            }
            if (kotlin.math.abs(target - st.brainTpMul) >= 0.05 && allow("tp", nowMs)) {
                out += Ihg2Cmd.SetTpMul(target, if (target > 1.0)
                    "доминирующая корзина по тренду: тейк ×$target"
                else "тейк у экономического пола: быстрый оборот")
            }
        }

        // 5) R364: машина ножниц/замка удалена из ядра и снимка — парного
        //    развода больше нет; корзины закрываются только своими тейками/стопами.

        // 6) R315-А: Паузы сторон по ПОДТВЕРЖДЁННОМУ прогнозу радара (predictDir,
        //    TTL 45 мин — сырой 120-минутный прекурсор упразднён как защёлка).
        //    Пауза — чистая функция ТЕКУЩЕГО прогноза: смена полюса снимает
        //    противоположную сторону, тишина снимает обе, ядро держит аренду
        //    10 минут с молчаливым продлением (защёлка невозможна по построению).
        //    R315-D: класс манипуляций под байесовским вето исходов (R314)
        //    паузу НЕ ставит — недоказанному сигналу нет власти над входами.
        if (radarPrecursor != 0) {
            val victim = if (radarPrecursor > 0) IhgLegSide.SHORT else IhgLegSide.LONG
            val saved = opposite(victim)
            val victimPaused = if (victim == IhgLegSide.LONG) st.brainPausedL else st.brainPausedS
            val savedPaused = if (saved == IhgLegSide.LONG) st.brainPausedL else st.brainPausedS
            val veto = if (victim == IhgLegSide.LONG) st.outVetoL else st.outVetoS
            if (!victimPaused && !veto && allow("pause${victim.name}", nowMs)) {
                out += Ihg2Cmd.PauseSide(victim, true,
                    "радар: подтверждён вынос ${if (radarPrecursor > 0) "вверх" else "вниз"} — пауза ${victim.ru()}")
            } else if (victimPaused) {
                // молчаливое продление аренды ~раз в 5 минут, пока прогноз жив
                val lastRen = lastPauseRenewMs[victim.name] ?: 0L
                if (nowMs - lastRen >= PAUSE_RENEW_MS) {
                    lastPauseRenewMs[victim.name] = nowMs
                    out += Ihg2Cmd.PauseSide(victim, true,
                        "продление паузы ${victim.ru()}", renew = true)
                }
            }
            if (savedPaused && allow("pause${saved.name}", nowMs)) {
                out += Ihg2Cmd.PauseSide(saved, false,
                    "радар: угроза сменила полюс — ${saved.ru()} в работе")
            }
        } else {
            for (side in IhgLegSide.entries) {
                val paused = if (side == IhgLegSide.LONG) st.brainPausedL else st.brainPausedS
                if (paused && allow("pause${side.name}", nowMs)) {
                    out += Ihg2Cmd.PauseSide(side, false, "радар чист: ${side.ru()} снова в работе")
                }
            }
        }

        // 6.5) R316-А: режим ВЫХОДА зависшей стороны. Корзина под водой
        //    ≥ STUCK_PCT эквити и старше STUCK_AGE_MS — цель меняется с
        //    урожая на освобождение маржи: тейк к экономическому полу.
        //    Терминальный режим: обратно не отключается, снимает его только
        //    закрытие корзины в ядре — иначе плавающий у порога давал бы
        //    мигание тейка туда-сюда
        for (side in IhgLegSide.entries) {
            val ex = if (side == IhgLegSide.LONG) st.exitModeL else st.exitModeS
            if (!ex && isStuck(st, side, eq, nowMs) && allow("exit${side.name}", nowMs)) {
                val fl = if (side == IhgLegSide.LONG) st.floatL else st.floatS
                out += Ihg2Cmd.SetExitMode(side, true,
                    "корзина ${side.ru()} зависла (${"%.1f".format(fl)} USDT), " +
                    "цель — выход: тейк к безубытку+комиссии")
            }
        }

        // 7) R318+R340: реализация убытка — тоже решение мозга. Менеджер и
        // PIM больше не запускают REDUCE/AMORTIZE самостоятельно. Дозы без
        // полноценного EntryDecision упразднены: никакого нового автономного усреднения.
        for (side in IhgLegSide.entries) {
            if (st.s7Shield) continue
            val fossil = if (side == IhgLegSide.LONG) st.fossilL else st.fossilS
            val isLong = side == IhgLegSide.LONG
            val dirFor = if (isLong) 1 else -1
            val win = st.chartCandles.takeLast(Ihg2Policy.AMORT_BARS)
            val atrAbs = st.atrPct / 100.0 * st.lastPrice
            val amortWindow = fossil && win.size >= 10 && atrAbs > 0 &&
                Ihg2Policy.amortizeWindow(isLong, st.lastPrice, win.maxOf { it.high },
                    win.minOf { it.low }, atrAbs)
            if (amortWindow && allow("amort${side.name}", nowMs)) {
                out += Ihg2Cmd.Amortize(side,
                    "фоссил ${side.ru()}: ломтик по благоприятной цене, убыток реализуем честно")
                continue   // амортизация и REDUCE в одном такте взаимоисключаемы
            }
            val exitMode = if (isLong) st.exitModeL else st.exitModeS
            val bothMinus = st.floatL < 0 && st.floatS < 0
            if (isStuck(st, side, eq, nowMs) && radarPrecursor != dirFor &&
                (fossil || exitMode || bothMinus) && allow("reduce${side.name}", nowMs)) {
                out += Ihg2Cmd.Reduce(side, Ihg2Engine.REDUCE_FRACTION,
                    "зависшая корзина ${side.ru()}: сокращаю риск и реализую часть убытка")
            }
        }

        // 8) Единая многоуровневая кампания — безусловная доктрина R367:
        // legacy-ветка одиночных лестниц упразднена вместе с флагом.
        evaluateGridCampaign(st, marketRegime, directionGuidance,
            radarPrecursor, nowMs, out)

        // R312-В: все прочие команды — в эпизодическую память (они уже
        // прорежены антиспамом allow(); лестницы пишутся выше по смене)
        out.forEach { c ->
            if (c !is Ihg2Cmd.SetLadder && c !is Ihg2Cmd.SetCampaignPlan &&
                !(c is Ihg2Cmd.PauseSide && c.renew))
                rememberEp(nowMs, cmdName(c), cmdWhy(c))
        }

        return out
    }

    /** Единая многоуровневая кампания. До первого FILLED уровни удерживаются,
     *  пока цена не ушла благоприятно больше одного шага. После исполнения мозг
     *  пересчитывает только остаток: FILLED-lineage, общий стоп и TP неизменны. */
    private fun evaluateGridCampaign(
        st: Ihg2State,
        marketRegime: Ihg2Regime,
        directionGuidance: IhgDirectionGuidance?,
        radarPrecursor: Int,
        nowMs: Long,
        out: MutableList<Ihg2Cmd>,
    ) {
        // R370 П6а «ЗРЯЧИЙ МОЗГ»: движок — источник истины о живом плане.
        // planVer растёт на каждой обработке SetCampaignPlan ядром: если
        // ядро/TCN обнулили план (REQUOTE, риск-гейт), мозг узнаёт об этом
        // следующим тактом и строит СВЕЖИЙ план немедленно, а не HOLD'ит
        // труп до TTL (дефект 08.12: 0 ордеров при живом «уход меньше шага»).
        // Зеркально: после рестарта мозг пуст, а ядро восстановило живой
        // план из своего снимка — мозг адоптирует его (lineage сохраняется).
        val enginePlan = st.activeCampaignPlan
        val enginePlanVer = st.campaignPlanVer
        var revokedByCore = false
        if (enginePlanVer > lastSeenPlanVer) {
            lastSeenPlanVer = enginePlanVer
            val own = activeCampaignPlan
            when {
                enginePlan == null && own != null -> {
                    activeCampaignPlan = null
                    revokedByCore = true
                }
                enginePlan != null && own == null -> activeCampaignPlan = enginePlan
                enginePlan != null && own != null && enginePlan.planId != own.planId ->
                    activeCampaignPlan = enginePlan
            }
        }
        val previous = activeCampaignPlan
        val barMs = st.fastCandles.lastOrNull()?.startTime ?: nowMs
        val marketRevision = "$barMs:${marketRegime.name}"
        val candidates = mutableListOf<Ihg2EntryDecision>()
        val reasons = mutableListOf<String>()
        if (revokedByCore) reasons += "ядро/TCN отозвали план — свежий пересчёт обеих сторон"
        var reanchorUsed = false
        val directionFailed = directionGuidance?.failClosed == true
        for (side in IhgLegSide.entries) {
            val filled = st.legs.filter {
                it.side == side && it.status == Ihg2LegStatus.FILLED && it.decisionId.isNotBlank()
            }
            val priorSide = previous?.decisions?.filter { it.side == side }.orEmpty()
            if (filled.isNotEmpty()) {
                if (priorSide.isEmpty()) {
                    reasons += "${side.ru()} MANAGE: legacy-корзина без нового усреднения"
                    continue
                }
                val filledIds = filled.map { it.decisionId }.toSet()
                val filledPassports = priorSide.filter { it.decisionId in filledIds }
                if (filledPassports.size != filledIds.size) {
                    candidates += priorSide
                    reasons += "${side.ru()} MANAGE: неполный lineage, новый averaging запрещён"
                    continue
                }
                val remainder = priorSide.filter { it.decisionId !in filledIds }
                val capacity = (IhgDoctrine.MAX_LEGS_PER_SIDE.coerceIn(1, 8) - filledPassports.size)
                    .coerceAtLeast(0)
                if (capacity == 0) {
                    candidates += priorSide
                    reasons += "${side.ru()} MANAGE: все уровни исполнены, веду общий TP"
                    continue
                }
                val dwellFrom = previous?.lastReanchorMs?.takeIf { it > 0L }
                    ?: previous?.createdMs ?: nowMs
                val due = previous != null && previous.marketRevision != marketRevision &&
                    nowMs - dwellFrom >= IhgScanTaskPlanner.TF_DWELL_MS &&
                    previous.reanchorCount < MAX_GRID_REANCHORS
                if (!due) {
                    candidates += priorSide
                    reasons += "${side.ru()} MANAGE: ${filledPassports.size} FILLED; " +
                        "остаток сохраняю до разрешённого reanchor"
                    continue
                }
                if (directionFailed) {
                    candidates += filledPassports
                    reasons += "${side.ru()} PROTECT: direction TCN fail-closed; остаток снят"
                    continue
                }
                val align = alignOf(side, st.trendDir)
                val evaluated = Ihg2EntryCore.evaluateHedgeGridDecisions(st, config, side,
                    marketRegime, bucketOf(side, align, st, "HEDGE"), radarPrecursor, nowMs)
                val fresh = evaluated.mapNotNull { it.decision }
                val anchor = filledPassports.first()
                val riskReference = remainder.ifEmpty { filledPassports }
                val requotedEvaluations = fresh.take(capacity).map { candidate ->
                    Ihg2EntryCore.requoteGridDecision(st, config, side, marketRegime,
                        candidate, anchor, riskReference, radarPrecursor, nowMs)
                }
                val requoted = requotedEvaluations.mapNotNull { it.decision }
                val consumed = fresh.any { it.decisionId in consumedDecisions }
                if (!consumed && requoted.size == capacity) {
                    candidates += filledPassports
                    candidates += requoted
                    reanchorUsed = true
                    reasons += "${side.ru()} REANCHOR: ${filledPassports.size} FILLED неизменны, " +
                        "$capacity уровней остатка пересчитаны без расширения риска"
                } else {
                    candidates += filledPassports
                    reasons += requotedEvaluations.firstOrNull { it.decision == null }?.reason
                        ?: evaluated.firstOrNull()?.reason
                        ?: "${side.ru()} REQUOTE: остаток снят до нового расчёта"
                }
                continue
            }
            if (directionFailed) {
                reasons += "${side.ru()} PROTECT: direction TCN fail-closed"
                continue
            }
            // R359: кампания после первого FILLED целостна — пустая противоположная
            // сторона не переякоривается по уходу цены раньше dwell: иначе дальний
            // краевой fill (edge-anchor) сразу жёг бы лимит MAX_GRID_REANCHORS
            // «пустыми» перестановками и снимала бы живую hedge-сторону.
            val siblingFilled = st.legs.any {
                it.side != side && it.status == Ihg2LegStatus.FILLED && it.decisionId.isNotBlank()
            }
            // R369 П3в: пустая сетка перестраивается не только на закрытом баре,
            // но и по дрейфу цены ≥ 0,30 ATR от опоры плана (mid-bar импульс);
            // FILLED-корзины по-прежнему под dwell-защитой, лимит reanchor тот же.
            val driftPulse = run {
                val ref = priorSide.firstOrNull()?.triggerPrice ?: 0.0
                val atrFrac = st.atrPct / 100.0
                ref > 0.0 && atrFrac > 0.0 && st.lastPrice > 0.0 &&
                    kotlin.math.abs(st.lastPrice - ref) / ref >= 0.30 * atrFrac
            }
            val favorableMove = previous != null && priorSide.isNotEmpty() && !siblingFilled &&
                (previous.marketRevision != marketRevision || driftPulse) &&
                shouldReanchorEmptyGrid(side, priorSide, st)
            val capReached = (previous?.reanchorCount ?: 0) >= MAX_GRID_REANCHORS
            if (priorSide.isNotEmpty() && (!favorableMove || capReached)) {
                val keptEvaluations = priorSide.map { decision ->
                    Ihg2EntryCore.revalidateDecision(st, config, side, marketRegime,
                        decision, radarPrecursor, nowMs)
                }
                // R367: consumed-паспорт не повторяется и в HOLD-ветке — исполненный
                // уровень закрывшейся корзины отпадает, остаток перепроверяется
                // (движок тот же контракт декларирует в canEnter).
                val kept = keptEvaluations.mapNotNull { it.decision }
                    .filter { it.decisionId !in consumedDecisions }
                if (kept.size == priorSide.size) {
                    candidates += kept
                    reasons += if (favorableMove)
                        "${side.ru()} HOLD: лимит $MAX_GRID_REANCHORS reanchor исчерпан"
                    else "${side.ru()} HOLD: уход меньше шага; уровни, TTL и нетто-EV перепроверены"
                    continue
                }
                if (favorableMove && capReached) {
                    reasons += keptEvaluations.firstOrNull { it.decision == null }?.reason
                        ?: "${side.ru()} REVOKED: лимит reanchor исчерпан"
                    continue
                }
            }
            val align = alignOf(side, st.trendDir)
            val evaluated = Ihg2EntryCore.evaluateHedgeGridDecisions(st, config, side,
                marketRegime, bucketOf(side, align, st, "HEDGE"), radarPrecursor, nowMs)
            val fresh = evaluated.mapNotNull { it.decision }
            val consumed = fresh.any { it.decisionId in consumedDecisions }
            if (fresh.isNotEmpty() && !consumed) {
                candidates += fresh
                if (favorableMove && !capReached) reanchorUsed = true
                reasons += if (favorableMove && !capReached)
                    "${side.ru()} REANCHOR: благоприятный уход больше 1 шага, пустая сетка перестроена"
                else evaluated.first().reason
            } else {
                if (consumed) reasons += "${side.ru()} CONSUMED: жду следующий закрытый бар"
                else reasons += evaluated.firstOrNull()?.reason ?: "${side.ru()} REQUOTE"
            }
        }
        val why = reasons.joinToString(" · ")
        val preferred = directionGuidance?.takeUnless {
            it.failClosed || nowMs < it.createdMs || nowMs >= it.validUntilMs
        }?.primary
        val plan = Ihg2CampaignPlanner.build(config, st, nowMs, marketRevision,
            previous, candidates, preferred, why, reanchor = reanchorUsed)
        activeCampaignPlan = plan
        val hasFilled = plan?.decisions?.any { d ->
            st.legs.any { it.status == Ihg2LegStatus.FILLED && it.decisionId == d.decisionId }
        } == true
        val phase = when {
            plan == null && (directionFailed || st.s7Shield || st.domeLevel >= 3) -> Ihg2CampaignPhase.PROTECT
            plan == null -> Ihg2CampaignPhase.REQUOTE
            hasFilled -> Ihg2CampaignPhase.MANAGE
            plan.primary == IhgLegSide.SHORT -> Ihg2CampaignPhase.PLAN_SHORT
            else -> Ihg2CampaignPhase.PLAN_LONG
        }
        val next = when {
            // R359: голый «отрицательную сделку не открываю» сутками не говорил,
            // КАКОЙ барьер режет вход — теперь первый барьер виден в журнале.
            plan == null -> "пересчитываю шаг и LONG/SHORT на следующих закрытых данных; " +
                "отрицательную сделку не открываю" +
                reasons.firstOrNull()?.let { " [барьер: ${it.take(110)}]" }.orEmpty()
            hasFilled && reanchorUsed -> "FILLED не трогаю; остаток переставлен к общему TP без расширения риска"
            hasFilled -> "веду корзину к общему TP; оставшиеся уровни только в пределах одобренного риска"
            else -> "жду касания ${plan.decisions.size} согласованных уровней; primary=${plan.primary?.ru() ?: "нет"}"
        }
        val signature = "${plan?.planId}:${plan?.revision}:${phase.name}:${why.hashCode()}"
        if (signature != lastLadderSig["campaign"]) {
            lastLadderSig["campaign"] = signature
            rememberEp(nowMs, "КАМПАНИЯ", "$phase · $next · $why")
        }
        out += Ihg2Cmd.SetCampaignPlan(plan, phase, next, why)
    }

    private fun shouldReanchorEmptyGrid(
        side: IhgLegSide,
        priorSide: List<Ihg2EntryDecision>,
        st: Ihg2State,
    ): Boolean {
        val reference = priorSide.firstOrNull()?.triggerPrice?.takeIf { it.isFinite() && it > 0.0 }
            ?: return false
        val levelStep = priorSide.map { it.limitPrice }.sorted().zipWithNext()
            .map { (a, b) -> b - a }.filter { it.isFinite() && it > 0.0 }.minOrNull()
        val fallbackStep = reference * (st.atrPct / 100.0).coerceAtLeast(0.0) *
            maxOf(0.35, IhgDoctrine.STEP_K)
        val step = (levelStep ?: fallbackStep).takeIf { it.isFinite() && it > 0.0 }
            ?: return false
        val dir = if (side == IhgLegSide.LONG) 1.0 else -1.0
        return dir * (st.lastPrice - reference) > step
    }

    /** Имя команды для эпизодической памяти. */
    private fun cmdName(c: Ihg2Cmd): String = when (c) {
        is Ihg2Cmd.SetLegMul -> "НОГА"
        is Ihg2Cmd.SetStepMul -> "ШАГ"
        is Ihg2Cmd.SetTpMul -> "ТЕЙК"
        is Ihg2Cmd.Reanchor -> "ЯКОРЬ"
        is Ihg2Cmd.PauseSide -> "ПАУЗА"
        is Ihg2Cmd.ApplyDose -> "ДОЗА"
        is Ihg2Cmd.SetExitMode -> "ВЫХОД"
        is Ihg2Cmd.SetLadder -> "ПЛАН ВХОДА"
        is Ihg2Cmd.SetCampaignPlan -> "КАМПАНИЯ"
        is Ihg2Cmd.SetRegime -> "РЕЖИМ"
        is Ihg2Cmd.Reduce -> "REDUCE"
        is Ihg2Cmd.Amortize -> "АМОРТИЗАЦИЯ"
    }

    /** Причина команды для эпизодической памяти. */
    private fun cmdWhy(c: Ihg2Cmd): String = when (c) {
        is Ihg2Cmd.SetLegMul -> c.why
        is Ihg2Cmd.SetStepMul -> c.why
        is Ihg2Cmd.SetTpMul -> c.why
        is Ihg2Cmd.Reanchor -> c.why
        is Ihg2Cmd.PauseSide -> c.why
        is Ihg2Cmd.ApplyDose -> c.why
        is Ihg2Cmd.SetExitMode -> c.why
        is Ihg2Cmd.SetLadder -> c.why
        is Ihg2Cmd.SetCampaignPlan -> c.why
        is Ihg2Cmd.SetRegime -> c.why
        is Ihg2Cmd.Reduce -> c.why
        is Ihg2Cmd.Amortize -> c.why
    }

    /** R312-В: запомнить решение (кольцо EP_RING). */
    private fun rememberEp(nowMs: Long, act: String, why: String) {
        episodes.addFirst("$nowMs|$act|${why.take(140)}")
        while (episodes.size > EP_RING) episodes.removeLast()
    }

    /** Эпизодическая память наружу (диагностика/карточка): свежие первыми. */
    fun episodesSnapshot(): List<String> = episodes.toList()

    /** Строка карточки: что мозг держит сейчас. */
    fun note(st: Ihg2State): String {
        val parts = mutableListOf<String>()
        // R343: карточка показывает решения новой архитектуры, а не legacy-множители.
        if (st.brainPausedL) parts += "ЛОНГ на паузе"
        if (st.brainPausedS) parts += "ШОРТ на паузе"
        st.activeCampaignPlan?.let { parts += "кампания r${it.revision} · ${it.decisions.size} уровней" }
        parts += st.campaignNextAction
        val base = if (parts.isEmpty()) hedgePhase(st) else "${hedgePhase(st)} · ${parts.joinToString(" · ")}"
        val open = if (learnedOpenSamples > 0)
            " · открытый ${"%+.3f".format(hourlyOpenNet)} USDT/ч" else ""
        return "$base · опыт $learnedCycles циклов / $learnedOpenSamples окон$open"
    }

    /** R305: пульс нейросети — периодическая строка в журнал и карточку:
     *  режим, состав корзин, плавающие, дистанции до TP, предохранитель. */
    fun pulse(st: Ihg2State): String {
        val regimeTxt = when (st.regime) {
            "TREND_UP" -> "ТРЕНД-ВВЕРХ · ЛОНГ по откату + тактический ШОРТ-хедж"
            "TREND_DOWN" -> "ТРЕНД-ВНИЗ · ШОРТ по откату + тактический ЛОНГ-хедж"
            "RANGE" -> "ДИАПАЗОН · границы + парные HEDGE-котировки"
            "UNCERTAIN" -> "UNCERTAIN · разворот или ограниченный HEDGE с жёстким стопом"
            else -> "LEGACY-FLAT · жду решение мозга"
        }
        val tpL = if (st.tpL > 0.0 && st.lastPrice > 0.0)
            " · до TP Л ${"%.2f".format((st.tpL / st.lastPrice - 1.0) * 100.0)}%" else ""
        val tpS = if (st.tpS > 0.0 && st.lastPrice > 0.0)
            " · до TP Ш ${"%.2f".format((1.0 - st.tpS / st.lastPrice) * 100.0)}%" else ""
        val brake = if (st.trendBrakeOn) " · 🧯 предохранитель тренда активен" else ""
        val pulls = if (st.trendPulls > 0) " · 🧲 подтяжек якоря ${st.trendPulls}" else ""
        return "$regimeTxt · ADX ${"%.0f".format(st.adx)} · ноги Л${st.cLegsL}/Ш${st.cLegsS}" +
            " · нетто ${"%+.2f".format(st.netPnl())} USDT" +
            " · плавающий ${"%+.2f".format(st.floatL)} / ${"%+.2f".format(st.floatS)} USDT" +
            "$tpL$tpS$brake$pulls · ${note(st)}"
    }

    // ── персист опыта (переживает перезапуск) ──

    fun exportJson(): String {
        val root = org.json.JSONObject()
        root.put("learned", learnedCycles)
        root.put("openN", learnedOpenSamples)
        root.put("openHour", hourlyOpenNet)
        root.put("openPain", hourlyOpenPain)
        root.put("openMs", openSampleMs)
        root.put("openEq", openSampleEquity)
        root.put("openReal", openSampleRealized)
        root.put("openMir", openSampleMirror)
        val ls = org.json.JSONObject(); lastLadderSig.forEach { (k, v) -> ls.put(k, v) }
        root.put("ls", ls)
        val sc = org.json.JSONArray(); seenCycles.forEach { sc.put(it) }
        root.put("seen", sc)
        val arr = org.json.JSONArray()
        for ((k, b) in buckets) {
            arr.put(org.json.JSONObject().apply {
                put("side", k.side.name); put("align", k.align); put("atr", k.atrHigh)
                put("strategy", k.strategy); put("expl", k.exploration)   // R363
                put("n", b.n); put("win", b.win); put("net", b.avgNet)
                put("neth", b.avgNetHour); put("pain", b.avgPain)
            })
        }
        root.put("b", arr)
        // R312-В: эпизодическая память переживает рестарт
        val ep = org.json.JSONArray(); episodes.forEach { ep.put(it) }
        root.put("ep", ep)
        // R342: паспорта активных EntryDecision переживают рестарт процесса.
        val plans = org.json.JSONArray()
        activeDecisions.values.forEach { plans.put(entryToJson(it)) }
        root.put("plans", plans)
        // R370 П6б: план кампании в снимке мозга БОЛЬШЕ НЕ ХРАНИТСЯ — до R370
        // отозванный ядром план-труп переживал рестарт и HOLD'ился до TTL.
        // Живой план мозг адоптирует из снимка ядра по planVer (П6а).
        root.put("planVer", lastSeenPlanVer)
        val consumed = org.json.JSONArray(); consumedDecisions.forEach { consumed.put(it) }
        root.put("consumed", consumed)
        return root.toString()
    }

    fun importJson(json: String?) {
        if (json.isNullOrBlank()) return
        try {
            val root = org.json.JSONObject(json)
            learnedCycles = root.optInt("learned", 0)
            learnedOpenSamples = root.optInt("openN", 0)
            hourlyOpenNet = root.optDouble("openHour", 0.0)
            hourlyOpenPain = root.optDouble("openPain", 0.0)
            openSampleMs = root.optLong("openMs", 0L)
            openSampleEquity = root.optDouble("openEq", 0.0)
            openSampleRealized = root.optDouble("openReal", 0.0)
            openSampleMirror = root.optDouble("openMir", 0.0)
            val ls = root.optJSONObject("ls")
            if (ls != null) ls.keys().forEach { k -> lastLadderSig[k] = ls.optString(k, "") }
            val sc = root.optJSONArray("seen")
            if (sc != null) for (i in 0 until sc.length()) rememberSeenCycle(sc.get(i).toString())
            val arr = root.optJSONArray("b")
            if (arr != null) for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val k = Ihg2BrainKey(IhgLegSide.valueOf(o.getString("side")),
                    o.optInt("align", 0), o.optBoolean("atr", false),
                    o.optString("strategy", "DIR"),
                    o.optBoolean("expl", false))   // R363: флаг exploration переживает рестарт
                buckets[k] = Ihg2BrainBucket(n = o.optInt("n", 0),
                    win = o.optDouble("win", 0.5), avgNet = o.optDouble("net", 0.0),
                    avgNetHour = o.optDouble("neth", 0.0),
                    avgPain = o.optDouble("pain", 0.0))
            }
            val ep = root.optJSONArray("ep")
            if (ep != null) {
                episodes.clear()
                for (i in 0 until ep.length()) episodes.addLast(ep.getString(i))
            }
            activeDecisions.clear()
            val plans = root.optJSONArray("plans")
            if (plans != null) for (i in 0 until plans.length()) {
                entryFromJson(plans.getJSONObject(i))?.let { activeDecisions[it.side] = it }
            }
            // R370 П6б: legacy-ключ campaignPlan сознательно игнорируется.
            lastSeenPlanVer = root.optLong("planVer", 0L)
            val consumed = root.optJSONArray("consumed")
            if (consumed != null) for (i in 0 until consumed.length())
                rememberConsumed(consumed.getString(i))
        } catch (_: Exception) { /* битый опыт не страшен: начнём чисто */ }
    }

    // ── внутренности ──

    private fun equityOf(st: Ihg2State): Double = st.netEquity()

    private fun alignOf(side: IhgLegSide, trendDir: Int): Int = when {
        trendDir == 0 -> 0
        side == IhgLegSide.LONG -> trendDir
        else -> -trendDir
    }

    private fun opposite(side: IhgLegSide) =
        if (side == IhgLegSide.LONG) IhgLegSide.SHORT else IhgLegSide.LONG

    private fun bucketOf(side: IhgLegSide, align: Int, st: Ihg2State,
                         strategy: String = "DIR"): Ihg2BrainBucket? {
        val atrHigh = st.atrPct > IhgDoctrine.ATR_PCT_DEFAULT * 1.3
        return buckets[Ihg2BrainKey(side, align, atrHigh, strategy)]
    }

    /** Большинство ног хотя бы одной корзины под водой. */
    private fun filledUnderwater(st: Ihg2State): Boolean {
        for (side in IhgLegSide.entries) {
            val f = st.legs.filter { it.side == side && it.status == Ihg2LegStatus.FILLED }
            if (f.size >= 2) {
                val under = f.count {
                    if (side == IhgLegSide.LONG) st.lastPrice < it.fillPrice
                    else st.lastPrice > it.fillPrice
                }
                if (under * 2 > f.size) return true
            }
        }
        return false
    }

    /** Зависшая сторона: плавающий минус глубже STUCK_PCT эквити дольше STUCK_AGE_MS. */
    private fun isStuck(st: Ihg2State, side: IhgLegSide, eq: Double, nowMs: Long): Boolean {
        val fl = if (side == IhgLegSide.LONG) st.floatL else st.floatS
        val openMs = if (side == IhgLegSide.LONG) st.cOpenMsL else st.cOpenMsS
        if (openMs <= 0) return false
        return fl <= -STUCK_PCT / 100.0 * eq && nowMs - openMs >= STUCK_AGE_MS
    }

    private fun rememberSeenCycle(id: String): Boolean {
        if (id in seenCycles) return false
        seenCycles.add(id)
        // Ядро хранит CYCLE_RING=50 исходов; 256 достаточно для защиты от повторов
        // после restart, но snapshot больше не растёт бессрочно.
        while (seenCycles.size > CONSUMED_RING) seenCycles.remove(seenCycles.first())
        return true
    }

    private fun rememberConsumed(id: String) {
        if (id.isBlank()) return
        consumedDecisions.remove(id)
        consumedDecisions.add(id)
        while (consumedDecisions.size > CONSUMED_RING)
            consumedDecisions.remove(consumedDecisions.first())
    }

    private fun hedgePhase(st: Ihg2State): String {
        val long = st.legs.any { it.side == IhgLegSide.LONG && it.status == Ihg2LegStatus.FILLED }
        val short = st.legs.any { it.side == IhgLegSide.SHORT && it.status == Ihg2LegStatus.FILLED }
        return when {
            long && short -> "ХЕДЖ-ПАРА: две ноги, веду выходы"
            long || short -> "ХЕДЖ-ОБОРОТ: ${if (long) "ЛОНГ" else "ШОРТ"} жив, ищу зеркальную ногу"
            else -> "ХЕДЖ-ПОИСК: парные котировки без усреднения"
        }
    }

    private fun entryToJson(d: Ihg2EntryDecision): org.json.JSONObject = org.json.JSONObject().apply {
        put("id", d.decisionId); put("side", d.side.name); put("regime", d.regime.name)
        put("setup", d.setup); put("trigger", d.trigger)
        put("zl", d.zoneLow); put("zh", d.zoneHigh); put("limit", d.limitPrice)
        put("tp", d.triggerPrice); put("inv", d.invalidation); put("target", d.target)
        put("qty", d.riskQty); put("exp", d.expiresAtMs); put("p", d.probabilityCalibrated)
        put("n", d.probabilitySamples); put("ev", d.expectedValueNet)
        put("cost", d.estimatedCosts); put("status", d.status.name); put("why", d.why)
        put("exploration", d.exploration)
    }

    private fun entryFromJson(o: org.json.JSONObject): Ihg2EntryDecision? = try {
        Ihg2EntryDecision(
            decisionId = o.getString("id"), side = IhgLegSide.valueOf(o.getString("side")),
            regime = Ihg2Regime.valueOf(o.getString("regime")),
            setup = o.getString("setup"), trigger = o.getString("trigger"),
            zoneLow = o.getDouble("zl"), zoneHigh = o.getDouble("zh"),
            limitPrice = o.getDouble("limit"), triggerPrice = o.getDouble("tp"),
            invalidation = o.getDouble("inv"), target = o.getDouble("target"),
            riskQty = o.getDouble("qty"), expiresAtMs = o.getLong("exp"),
            probabilityCalibrated = o.getDouble("p"), probabilitySamples = o.getInt("n"),
            expectedValueNet = o.getDouble("ev"), estimatedCosts = o.getDouble("cost"),
            status = Ihg2EntryStatus.valueOf(o.optString("status", Ihg2EntryStatus.APPROVED.name)),
            why = o.optString("why", ""),
            exploration = o.optBoolean("exploration", false),
        )
    } catch (_: Exception) { null }

    /** Антиспам класса команды; true — можно говорить. */
    private fun allow(key: String, nowMs: Long): Boolean {
        val last = lastCmdMs[key]
        if (last != null && nowMs - last < CMD_GAP_MS) return false
        lastCmdMs[key] = nowMs
        return true
    }

    private fun IhgLegSide.ru() = if (this == IhgLegSide.LONG) "ЛОНГ" else "ШОРТ"
}
