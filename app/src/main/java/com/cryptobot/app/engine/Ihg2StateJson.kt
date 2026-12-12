package com.cryptobot.app.engine

// ═══════════════ IHG-2 — СЕРИАЛИЗАЦИЯ СНИМКА (JSON, переживает перезапуск) ═══════════════
// R364: ВЕРСИОННАЯ СХЕМА. Снимок несёт ключ "v"; снимки без версии или с
// v < SCHEMA_VERSION ЖЁСТКО отвергаются (fromJson вернёт null) — миграционных
// хвостов и молчаливого чтения мёртвых полей (ножницы/замок/котёл до R364)
// больше нет, устройство стартует с чистого состояния. Неизвестные ключи
// по-прежнему игнорируются (вперёд-совместимость).
// R367: схема 2→3 — recovery-автомат и S7-телеметрия (ключи rec/s7d/s7liq/
// s7stable) удалены из модели; старые снимки v2 отвергаются тем же жёстким
// каналом. Ручной S7-контур R319 (mtl/mts/s7sh) сохранён.
// R304: (1) санитайзер fin() — NaN/Infinity больше не роняют запись молча;
// (2) метка времени "ts" — при восстановлении журнал печатает возраст снимка.

/** Версия схемы снимка. Инкремент при любом несовместимом изменении полей. */
const val IHG2_SNAPSHOT_SCHEMA_VERSION = 3

/** Санитайзер чисел снимка: нефинитное значение заменяется нулём — запись
 *  не падает, а дефект становится видимым (0 вместо молчаливой потери файла). */
private fun fin(v: Double): Double = if (v.isFinite()) v else 0.0

private fun ihg2LegToJson(l: Ihg2Leg): org.json.JSONObject = org.json.JSONObject().apply {
    put("id", l.id); put("side", l.side.name); put("st", l.status.name)
    put("lp", fin(l.limitPrice)); put("qty", fin(l.qty)); put("fp", fin(l.fillPrice))
    put("pm", l.placedMs); put("fm", l.filledMs)
    put("fe", fin(l.feesEntry)); put("fa", fin(l.fundingAlloc)); put("cy", l.cycleId)
    put("lk", l.linkId); put("oid", l.orderId); put("ex", l.execId); put("ad", l.adopted)
    put("did", l.decisionId); put("esu", l.setup); put("etr", l.trigger)
    put("inv", fin(l.invalidation)); put("tgt", fin(l.target)); put("exp", l.expiresAtMs)
    put("rq", fin(l.riskQty)); put("pr", fin(l.probability))
    put("ev", fin(l.expectedValueNet)); put("eco", fin(l.estimatedCosts))
    put("etd", l.entryTrendDir); put("eatr", fin(l.entryAtrPct)); put("ereg", l.entryRegime)
    put("author", l.author); put("eexpl", l.entryExploration)   // R363
}

private fun ihg2LegFromJson(o: org.json.JSONObject): Ihg2Leg = Ihg2Leg(
    id = o.optLong("id", 0L),
    side = IhgLegSide.valueOf(o.getString("side")),
    status = Ihg2LegStatus.valueOf(o.optString("st", "PLACED")),
    limitPrice = o.optDouble("lp", 0.0),
    qty = o.optDouble("qty", 0.0),
    fillPrice = o.optDouble("fp", 0.0),
    placedMs = o.optLong("pm", 0L), filledMs = o.optLong("fm", 0L),
    feesEntry = o.optDouble("fe", 0.0), fundingAlloc = o.optDouble("fa", 0.0),
    cycleId = o.optLong("cy", 0L),
    linkId = o.optString("lk", ""), orderId = o.optString("oid", ""),
    execId = o.optString("ex", ""), adopted = o.optBoolean("ad", false),
    decisionId = o.optString("did", ""), setup = o.optString("esu", ""),
    trigger = o.optString("etr", ""), invalidation = o.optDouble("inv", 0.0),
    target = o.optDouble("tgt", 0.0), expiresAtMs = o.optLong("exp", 0L),
    riskQty = o.optDouble("rq", 0.0), probability = o.optDouble("pr", 0.0),
    expectedValueNet = o.optDouble("ev", 0.0), estimatedCosts = o.optDouble("eco", 0.0),
    entryTrendDir = o.optInt("etd", 0), entryAtrPct = o.optDouble("eatr", 0.0),
    entryRegime = o.optString("ereg", ""),
    author = o.optString("author", ""),   // R363: legacy-ноги без автора
    entryExploration = o.optBoolean("eexpl", false),
)

private fun cycleToJson(c: Ihg2CycleRecord): org.json.JSONObject = org.json.JSONObject().apply {
    put("side", c.side.name); put("cy", c.cycleId)
    put("om", c.openMs); put("cm", c.closeMs); put("n", c.legs)
    put("g", fin(c.gross)); put("f", fin(c.fees)); put("fu", fin(c.funding))
    put("net", fin(c.net)); put("mm", fin(c.maxFloatMinus))
    put("ea", fin(c.entryAvg)); put("cp", fin(c.closePrice)); put("strategy", c.strategy)
    put("rid", c.recordId); put("etd", c.entryTrendDir); put("eatr", fin(c.entryAtrPct))
    put("ereg", c.entryRegime); put("exit", c.exitReason)
    put("author", c.author); put("eexpl", c.entryExploration)   // R363
}

private fun cycleFromJson(o: org.json.JSONObject): Ihg2CycleRecord = Ihg2CycleRecord(
    side = IhgLegSide.valueOf(o.getString("side")),
    cycleId = o.optLong("cy", 0L),
    openMs = o.optLong("om", 0L), closeMs = o.optLong("cm", 0L),
    legs = o.optInt("n", 0),
    gross = o.optDouble("g", 0.0), fees = o.optDouble("f", 0.0),
    funding = o.optDouble("fu", 0.0), net = o.optDouble("net", 0.0),
    maxFloatMinus = o.optDouble("mm", 0.0),
    entryAvg = o.optDouble("ea", 0.0), closePrice = o.optDouble("cp", 0.0),
    strategy = o.optString("strategy", "DIR"),
    recordId = o.optString("rid", ""), entryTrendDir = o.optInt("etd", 0),
    entryAtrPct = o.optDouble("eatr", 0.0), entryRegime = o.optString("ereg", ""),
    exitReason = o.optString("exit", ""),
    author = o.optString("author", ""),   // R363: legacy-циклы без автора
    entryExploration = o.optBoolean("eexpl", false),
)

/** Сборка снимка в JSON. [nowMs] — метка времени записи ("ts"): по ней при
 *  восстановлении журнал печатает возраст снимка (R304: честная видимость
 *  свежести данных после перезапуска/обновления). */
fun ihg2StateToJson(st: Ihg2State, nowMs: Long = System.currentTimeMillis()): String {
    val o = org.json.JSONObject()
    o.put("v", IHG2_SNAPSHOT_SCHEMA_VERSION)   // R364: версионная схема
    o.put("id", st.id); o.put("run", st.running)
    o.put("ts", nowMs)
    o.put("eq0", fin(st.equity0)); o.put("rp", fin(st.realizedPnl)); o.put("fp", fin(st.fundingPaid))
    o.put("fpt", fin(st.feesPaidTotal))
    o.put("lp", fin(st.lastPrice)); o.put("sg", fin(st.stepG))
    o.put("adx", fin(st.adx)); o.put("atr", fin(st.atrPct))
    o.put("fr8", fin(st.fundingRate8h)); o.put("nfm", st.nextFundingMs)
    o.put("anL", fin(st.anchorL)); o.put("anS", fin(st.anchorS))
    o.put("tpL", fin(st.tpL)); o.put("tpS", fin(st.tpS))
    o.put("cyL", st.cycleIdL); o.put("cyS", st.cycleIdS)
    o.put("coL", st.cOpenMsL); o.put("coS", st.cOpenMsS)
    o.put("cnL", st.cLegsL); o.put("cnS", st.cLegsS)
    o.put("cfL", fin(st.cFeesL)); o.put("cfS", fin(st.cFeesS))
    o.put("cfuL", fin(st.cFundingL)); o.put("cfuS", fin(st.cFundingS))
    o.put("cmmL", fin(st.cMaxMinusL)); o.put("cmmS", fin(st.cMaxMinusS))
    o.put("ccL", st.cyclesClosedL); o.put("ccS", st.cyclesClosedS)
    o.put("cnEtL", fin(st.cyclesNetL)); o.put("cnEtS", fin(st.cyclesNetS))
    o.put("cwL", st.cyclesWonL); o.put("cwS", st.cyclesWonS)
    o.put("dk", st.dayKeyUtc); o.put("dp", fin(st.dayPnl))
    o.put("dd", st.dayDeals); o.put("dw", st.dayWins)
    o.put("lfw", st.lastFundingWindowTs)
    // R364: поля ножниц/котла/парных циклов удалены из схемы навсегда.
    // R301: режим, зеркало, тренд, LIVE-ссылки TP
    o.put("live", st.liveMode)
    o.put("me", fin(st.mirrorEquity)); o.put("ma", fin(st.mirrorAvailable))
    o.put("td", st.trendDir)
    o.put("reg", st.regime); o.put("tbr", st.trendBrakeOn)   // R305: тренд-режим
    o.put("tbs", st.trendBrakeSide)                         // R315-В
    o.put("tpl", st.trendPulls)                              // R306: подтяжки якоря
    o.put("dsl", st.dosesL); o.put("dss", st.dosesS)         // R310-Г: бюджет доз корзин
    o.put("ldl", st.lastDoseMsL); o.put("lds", st.lastDoseMsS) // R312-Д: кулдаун доз
    o.put("sc", st.structConf)                                  // R313: согласованность структуры
    o.put("rvl", st.revLLevel); o.put("rvtl", st.revLUntilMs)   // R313: окно разворота ЛОНГ
    o.put("rvs", st.revSLevel); o.put("rvts", st.revSUntilMs)   // R313: окно разворота ШОРТ
    val se = org.json.JSONArray(); st.structMarks.forEach { se.put(it) }; o.put("se", se)
    // R314: учёт исходов (бакеты, досье в полёте, аудит, подсказки мозгу)
    val os = org.json.JSONObject(); st.outStats.forEach { (k, v) -> os.put(k, v) }; o.put("os", os)
    val op = org.json.JSONArray(); st.outPending.forEach { op.put(it) }; o.put("op", op)
    o.put("oam", st.outLastAuditMs)
    o.put("ohl", st.outHintL); o.put("ohs", st.outHintS)
    o.put("tplL", st.tpLinkL); o.put("tplS", st.tpLinkS)
    o.put("tpoL", st.tpOrderIdL); o.put("tpoS", st.tpOrderIdS)
    // R301: нейросеть (транзит управления)
    o.put("bStep", fin(st.brainStepMul)); o.put("bTp", fin(st.brainTpMul))
    o.put("bLegL", fin(st.brainLegMulL)); o.put("bLegS", fin(st.brainLegMulS))
    o.put("bPauseL", st.brainPausedL); o.put("bPauseS", st.brainPausedS)
        o.put("bPLU", st.brainPauseLUntilMs); o.put("bPSU", st.brainPauseSUntilMs)
        o.put("ovl", st.outVetoL); o.put("ovs", st.outVetoS)
        // R316: режим ВЫХОДА, HTF-направление, кулдаун и счёт REDUCE
        o.put("exl", st.exitModeL); o.put("exs", st.exitModeS)
        o.put("htd", st.htfDir)
        o.put("rdl", st.lastReduceMsL); o.put("rds", st.lastReduceMsS)
        o.put("rcl", st.reduceCountL); o.put("rcs", st.reduceCountS)
        // R317: портфельный купол (переживает рестарт до первого такта)
        o.put("dml", st.domeLevel); o.put("dmd", st.domeDir)
        // R319: ручной тейк сторон и щит S7 «СЛОН» (переживают рестарт —
        // контур пользователя не имеет права теряться со снятием процесса)
        o.put("mtl", fin(st.manualTpL)); o.put("mts", fin(st.manualTpS))
        o.put("s7sh", st.s7Shield)
    // R318 + R340: opt*-дефолты делают старые снапшоты безопасными
    o.put("fsl", st.fossilL); o.put("fss", st.fossilS); o.put("adf", fin(st.atrDayFrac))
    o.put("reul", st.reentryBlockUntilL); o.put("reus", st.reentryBlockUntilS)
    o.put("redl", st.reentryBlockDirL); o.put("reds", st.reentryBlockDirS)
    o.put("fbl", st.fossilsBornL); o.put("fbs", st.fossilsBornS)
    o.put("acl", st.amortCountL); o.put("acs", st.amortCountS)
    o.put("aul", fin(st.amortUsdtL)); o.put("aus", fin(st.amortUsdtS))
    o.put("dea", fin(st.dayEquityAnchor)); o.put("dab", fin(st.dayAnchorBase)); o.put("nea", fin(st.netEquityAnchor)); o.put("nep", fin(st.netEquityPeak))
    o.put("inl", st.invalidationLinkL); o.put("ins", st.invalidationLinkS)
    o.put("cll", st.closeLinkL); o.put("cls", st.closeLinkS)
    o.put("cql", fin(st.closeQtyL)); o.put("cqs", fin(st.closeQtyS))
    o.put("bActs", st.brainActs)
    o.put("bWhyL", st.brainEntryWhyL); o.put("bWhyS", st.brainEntryWhyS)
    o.put("start", st.startMs)
    o.put("seq", st.seq)
    // R346: кампания и дедуп исполнений переживают рестарт.
    // R367: recovery-автомат и S7-телеметрия из схемы удалены.
    o.put("camp", st.campaignId); o.put("campSeq", st.campaignSeq)
    o.put("campStart", st.campaignStartMs); o.put("campR0", fin(st.campaignRealized0))
    o.put("campLast", fin(st.lastCampaignNet)); o.put("crSeq", st.cycleRecordSeq)
    o.put("lpm", st.lastPriceMs)
    st.activeCampaignPlan?.let { o.put("campPlan", ihg2CampaignPlanToJson(it)) }
    o.put("campPhase", st.campaignPhase.name)
    o.put("campNext", st.campaignNextAction)
    o.put("campVer", st.campaign.planVer)   // R370 П6а
    val xe = org.json.JSONArray(); st.seenExecIds.forEach { xe.put(it) }; o.put("xids", xe)
    val la = org.json.JSONArray(); st.legs.forEach { la.put(ihg2LegToJson(it)) }
    o.put("legs", la)
    val ca = org.json.JSONArray(); st.cycles.forEach { ca.put(cycleToJson(it)) }
    o.put("cyc", ca)
    val ea = org.json.JSONArray(); st.events.forEach { ea.put(it) }
    o.put("ev", ea)
    return o.toString()
}

/** Метка времени снимка (0 — снимок старого формата, до R304). */
fun ihg2SnapshotTsMs(json: String): Long =
    runCatching { org.json.JSONObject(json).optLong("ts", 0L) }.getOrDefault(0L)

fun ihg2StateFromJson(json: String): Ihg2State? = runCatching {
    val o = org.json.JSONObject(json)
    // R364: жёсткий отказ от старых схем — снимок без версии или ниже текущей
    // не читается вообще (null → персист стартует с чистого состояния).
    if (o.optInt("v", 0) < IHG2_SNAPSHOT_SCHEMA_VERSION) return null
    Ihg2State(
        id = o.getString("id"),
        running = o.optBoolean("run", true),
        equity0 = o.optDouble("eq0", 1000.0),
        realizedPnl = o.optDouble("rp", 0.0),
        fundingPaid = o.optDouble("fp", 0.0),
        feesPaidTotal = o.optDouble("fpt", 0.0),
        lastPrice = o.optDouble("lp", 0.0),
        stepG = o.optDouble("sg", 0.0),
        adx = o.optDouble("adx", 0.0), atrPct = o.optDouble("atr", 0.0),
        fundingRate8h = o.optDouble("fr8", 0.0), nextFundingMs = o.optLong("nfm", 0L),
        anchorL = o.optDouble("anL", 0.0), anchorS = o.optDouble("anS", 0.0),
        tpL = o.optDouble("tpL", 0.0), tpS = o.optDouble("tpS", 0.0),
        cycleIdL = o.optLong("cyL", 0L), cycleIdS = o.optLong("cyS", 0L),
        cOpenMsL = o.optLong("coL", 0L), cOpenMsS = o.optLong("coS", 0L),
        cLegsL = o.optInt("cnL", 0), cLegsS = o.optInt("cnS", 0),
        cFeesL = o.optDouble("cfL", 0.0), cFeesS = o.optDouble("cfS", 0.0),
        cFundingL = o.optDouble("cfuL", 0.0), cFundingS = o.optDouble("cfuS", 0.0),
        cMaxMinusL = o.optDouble("cmmL", 0.0), cMaxMinusS = o.optDouble("cmmS", 0.0),
        cyclesClosedL = o.optInt("ccL", 0), cyclesClosedS = o.optInt("ccS", 0),
        cyclesNetL = o.optDouble("cnEtL", 0.0), cyclesNetS = o.optDouble("cnEtS", 0.0),
        cyclesWonL = o.optInt("cwL", 0), cyclesWonS = o.optInt("cwS", 0),
        dayKeyUtc = o.optLong("dk", -1L), dayPnl = o.optDouble("dp", 0.0),
        dayDeals = o.optInt("dd", 0), dayWins = o.optInt("dw", 0),
        // R364: ножницы/котёл/парные циклы из снимка удалены навсегда.
        lastFundingWindowTs = o.optLong("lfw", 0L),
        liveMode = o.optBoolean("live", false),
        mirrorEquity = o.optDouble("me", 0.0),
        mirrorAvailable = o.optDouble("ma", 0.0),
        trendDir = o.optInt("td", 0),
        regime = o.optString("reg", "FLAT"),
        trendBrakeOn = o.optBoolean("tbr", false),
        trendBrakeSide = o.optString("tbs", ""),
        trendPulls = o.optInt("tpl", 0),
        dosesL = o.optInt("dsl", 0), dosesS = o.optInt("dss", 0),
        lastDoseMsL = o.optLong("ldl", 0L), lastDoseMsS = o.optLong("lds", 0L),
        structConf = o.optInt("sc", 0),
        revLLevel = o.optDouble("rvl", 0.0), revLUntilMs = o.optLong("rvtl", 0L),
        revSLevel = o.optDouble("rvs", 0.0), revSUntilMs = o.optLong("rvts", 0L),
        structMarks = o.optJSONArray("se")?.let { arr ->
            (0 until arr.length()).map { arr.getString(it) } } ?: emptyList(),
        // R314: старые снимки без os/op/oam/ohl/ohs читаются с безопасными дефолтами
        outStats = o.optJSONObject("os")?.let { ob ->
            ob.keys().asSequence().associateWith { k -> ob.optString(k, "0,0") } } ?: emptyMap(),
        outPending = o.optJSONArray("op")?.let { arr ->
            (0 until arr.length()).map { arr.getString(it) } } ?: emptyList(),
        outLastAuditMs = o.optLong("oam", 0L),
        outHintL = o.optString("ohl", ""), outHintS = o.optString("ohs", ""),
        tpLinkL = o.optString("tplL", ""), tpLinkS = o.optString("tplS", ""),
        tpOrderIdL = o.optString("tpoL", ""), tpOrderIdS = o.optString("tpoS", ""),
        brainStepMul = o.optDouble("bStep", 1.0), brainTpMul = o.optDouble("bTp", 1.0),
        brainLegMulL = o.optDouble("bLegL", 1.0), brainLegMulS = o.optDouble("bLegS", 1.0),
        brainPausedL = o.optBoolean("bPauseL", false),
        brainPausedS = o.optBoolean("bPauseS", false),
        brainPauseLUntilMs = o.optLong("bPLU", 0L),
        brainPauseSUntilMs = o.optLong("bPSU", 0L),
        outVetoL = o.optBoolean("ovl", false), outVetoS = o.optBoolean("ovs", false),
        // R316: старые снимки без новых ключей читаются с безопасными дефолтами
        // (режим ВЫХОДА выключен, HTF-гейт неактивен, REDUCE не было)
        exitModeL = o.optBoolean("exl", false), exitModeS = o.optBoolean("exs", false),
        htfDir = o.optInt("htd", 0),
        lastReduceMsL = o.optLong("rdl", 0L), lastReduceMsS = o.optLong("rds", 0L),
        reduceCountL = o.optInt("rcl", 0), reduceCountS = o.optInt("rcs", 0),
        // R317: старые снимки без купола читаются штилем (гейт неактивен)
        domeLevel = o.optInt("dml", 0), domeDir = o.optInt("dmd", 0),
        // R319: старые снимки без S7 читаются с чистым контуром
        // (ручных тейков нет — авторесчёт; щит снят — бот в штатном режиме)
        manualTpL = o.optDouble("mtl", 0.0), manualTpS = o.optDouble("mts", 0.0),
        s7Shield = o.optBoolean("s7sh", false),
        fossilL = o.optBoolean("fsl", false), fossilS = o.optBoolean("fss", false),
        atrDayFrac = o.optDouble("adf", 0.0),
        reentryBlockUntilL = o.optLong("reul", 0L), reentryBlockUntilS = o.optLong("reus", 0L),
        reentryBlockDirL = o.optInt("redl", 0), reentryBlockDirS = o.optInt("reds", 0),
        fossilsBornL = o.optInt("fbl", 0), fossilsBornS = o.optInt("fbs", 0),
        amortCountL = o.optInt("acl", 0), amortCountS = o.optInt("acs", 0),
        amortUsdtL = o.optDouble("aul", 0.0), amortUsdtS = o.optDouble("aus", 0.0),
        dayEquityAnchor = o.optDouble("dea", 0.0),
        dayAnchorBase = o.optDouble("dab", 0.0),
        netEquityAnchor = o.optDouble("nea", 0.0), netEquityPeak = o.optDouble("nep", 0.0),
        invalidationLinkL = o.optString("inl", ""), invalidationLinkS = o.optString("ins", ""),
        closeLinkL = o.optString("cll", ""), closeLinkS = o.optString("cls", ""),
        closeQtyL = o.optDouble("cql", 0.0), closeQtyS = o.optDouble("cqs", 0.0),
        brainActs = o.optInt("bActs", 0),
        brainEntryWhyL = o.optString("bWhyL", ""),
        brainEntryWhyS = o.optString("bWhyS", ""),
        startMs = o.optLong("start", 0L),
        seq = o.optLong("seq", 0L),
        campaign = Ihg2CampaignState(
            campaignId = o.optLong("camp", 0L), campaignSeq = o.optLong("campSeq", 0L),
            campaignStartMs = o.optLong("campStart", 0L),
            campaignRealized0 = o.optDouble("campR0", 0.0),
            lastCampaignNet = o.optDouble("campLast", 0.0),
            cycleRecordSeq = o.optLong("crSeq", 0L),
            lastPriceMs = o.optLong("lpm", 0L),
            seenExecIds = o.optJSONArray("xids")?.let { arr ->
                (0 until arr.length()).map { arr.getString(it) } } ?: emptyList(),
            activePlan = ihg2CampaignPlanFromJson(o.optJSONObject("campPlan")),
            phase = runCatching {
                Ihg2CampaignPhase.valueOf(o.optString("campPhase", "PROTECT"))
            }.getOrDefault(Ihg2CampaignPhase.PROTECT),
            nextAction = o.optString("campNext", "жду первый план мозга"),
            planVer = o.optLong("campVer", 0L)),   // R370 П6а, legacy → 0
        legs = o.optJSONArray("legs")?.let { arr ->
            (0 until arr.length()).map { ihg2LegFromJson(arr.getJSONObject(it)) }
        } ?: emptyList(),
        cycles = o.optJSONArray("cyc")?.let { arr ->
            (0 until arr.length()).map { cycleFromJson(arr.getJSONObject(it)) }
        } ?: emptyList(),
        events = o.optJSONArray("ev")?.let { arr ->
            (0 until arr.length()).map { arr.getString(it) }
        } ?: emptyList(),
    )
}.getOrNull()
