package com.cryptobot.app

import com.cryptobot.app.data.Candle
import com.cryptobot.app.engine.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class Ihg3V2Test {
    private val t0 = 1_800_000_000_000L
    private val rules = Ihg3Rules(tickSize = 0.01, qtyStep = 0.001, minQty = 0.001, minNotional = 5.0)
    private val config = Ihg3Config("b", "BTCUSDT", paperEquityUsdt = 1000.0,
        marginPerLegUsdt = 10.0, leverage = 5, levels = 4, maxLossUsdt = 1000.0)

    private fun series(now: Long, interval: Long, count: Int = 80, close: Double = 100.0,
        range: Double = 1.0): List<Candle> = (0 until count).map { i ->
        Candle(now - (count - i) * interval, close, close + range, close - range, close, 1000.0)
    }
    private fun band15m(now: Long, close: Double = 100.0) = series(now, 900_000L, close = close)
    private fun snap(price: Double, now: Long, fifteen: List<Candle> = band15m(now)) = Ihg3Snapshot(
        botId = "b", symbol = "BTCUSDT", price = price, priceAtMs = now, markPrice = price,
        rules = rules, turnover24h = 100_000_000.0, bid = price - 0.01, ask = price + 0.01,
        bookDepthUsdt = 2_000_000.0, bookAtMs = now,
        candles1m = series(now, 60_000L, range = 0.02), candles15m = fifteen,
        candles1h = series(now, 3_600_000L), candles4h = series(now, 14_400_000L))
    private fun started(cfg: Ihg3Config = config): Ihg3Engine = Ihg3Engine(cfg, rules).also {
        it.start(); it.onSnapshot(snap(100.0, t0), t0)
    }
    private fun openLeg(side: Ihg3Side = Ihg3Side.LONG, qty: Double = 1.0, fill: Double = 100.0,
        tp: Double = 101.0, status: Ihg3LegStatus = Ihg3LegStatus.TP_PLACED) = Ihg3Leg(
        "leg-${side.name}-$status", "1", side, 2, 1, qty, fill, tp, status,
        t0 - 60_000L, t0 - 60_000L, fill.takeIf { status != Ihg3LegStatus.PLACED } ?: 0.0,
        t0 - 60_000L, entryFee = fill * qty * IHG3_MAKER)
    private fun restoredState(legs: List<Ihg3Leg>) = Ihg3State(
        botId = "b", symbol = "BTCUSDT", equity = 1000.0, dayStartEquity = 1000.0,
        dayKeyUtc = t0 / 86_400_000L, algorithm = IHG3_ALGORITHM, legs = legs,
        anchorL = 96.0, anchorS = 104.0, disasterL = 95.0, disasterS = 105.0,
        bandCenter = 100.0, bandAtr = 2.0, sessionLevels = 4, sessionMargin = 1000.0,
        sessionLeverage = 5, generation = 1)
    private fun restored(state: Ihg3State, cfg: Ihg3Config): Ihg3Engine = Ihg3Engine(cfg, rules, state).also {
        it.start(); it.onSnapshot(snap(100.0, t0), t0)
    }
    private fun closedRound(id: String = "old-round", pnl: Double = 8.0) = Ihg3Round(
        id, Ihg3Side.LONG, 101.0, t0, pnl, qty = 1.0, entryFees = 0.02, exitFee = 0.05)
    private fun statisticsState(epoch: Int = 0): Ihg3State {
        val open = openLeg()
        val pending = openLeg(status = Ihg3LegStatus.PLACED).copy(id = "pending")
        val closed = openLeg(status = Ihg3LegStatus.CLOSED).copy(id = "closed")
        return restoredState(listOf(open, pending, closed)).copy(
            running = true, stopping = true, phase = Ihg3Phase.T3,
            equity = 1042.0, realizedPnl = 42.0, feesPaid = 3.5, fundingPnl = -0.5,
            floatingPnl = -2.0, marginUsed = 20.0, dayNetPnl = -7.0, dayDeals = 4, dayWins = 3,
            basketBaseRealized = 30.0, basketBaseRoundCount = 1,
            recentRounds = listOf(closedRound()),
            tradeEvents = listOf(Ihg3TradeEvent("old-event", Ihg3Side.LONG,
                Ihg3TradeEventType.BASKET_TP, 101.0, 1.0, t0, netPnl = 8.0)),
            counterfactuals = listOf(Ihg3Counterfactual(t0, Ihg3Side.SHORT, 100.0, 1.0, "test")),
            sessionConfigJson = "session-risk", sessionLegMargin = 10.0, sessionBaseQty = 0.1,
            riskLongUsdt = 20.0, riskShortUsdt = 30.0,
            riskBudgetLongUsdt = 40.0, riskBudgetShortUsdt = 50.0,
            allowedLongLevels = listOf(1, 2), allowedShortLevels = listOf(3, 4),
            statisticsEpoch = epoch)
    }

    @Test
    fun `LINEAR строит равные абсолютные интервалы`() {
        val levels = IhgFloatingGrid.levels(90.0, 110.0, 4, "LINEAR")
        assertEquals(listOf(90.0, 95.0, 100.0, 105.0, 110.0), levels)
    }

    @Test
    fun `AUTO-RISK только уменьшает ногу и не превышает maxLoss полной сетки`() {
        val cfg = config.copy(marginPerLegUsdt = 500.0, leverage = 25, levels = 7, maxLossUsdt = 100.0)
        val plan = Ihg3Risk.plan(cfg, 96.0, 104.0, 95.0, 105.0, 100.0, rules)
        assertTrue(plan.legMargin < 500.0)
        assertTrue(plan.allowedLong.isNotEmpty())
        assertTrue(plan.riskLong <= 100.0)
        assertTrue(plan.riskShort <= 100.0)
        assertEquals(100.0, cfg.maxLossUsdt, 0.0)
    }

    @Test
    fun `MANUAL-RISK сохраняет ближайшие уровни и отклоняет избыточные`() {
        val cfg = config.copy(marginPerLegUsdt = 500.0, leverage = 25, levels = 7,
            maxLossUsdt = 100.0, autoRiskSizing = false)
        val plan = Ihg3Risk.plan(cfg, 96.0, 104.0, 95.0, 105.0, 100.0, rules)
        assertEquals(500.0, plan.legMargin, 0.0)
        assertTrue(plan.allowedLong.size < 7 || plan.allowedShort.size < 7)
        assertTrue(plan.riskLong <= 100.0)
        assertTrue(plan.riskShort <= 100.0)
    }

    @Test
    fun `риск-гейт до fill не пропускает новую экспозицию после MAX_BOT_LOSS`() {
        val open = openLeg(tp = 110.0)
        val pending = openLeg(tp = 0.0, status = Ihg3LegStatus.PLACED).copy(id = "pending")
        val engine = restored(restoredState(listOf(open, pending)), config.copy(maxLossUsdt = 1.0))
        engine.onSnapshot(snap(90.0, t0 + 2_000), t0 + 2_000)
        val state = engine.state.value
        assertFalse(state.running)
        assertTrue(state.migrationNote.contains("MAX_BOT_LOSS"))
        assertTrue(state.tradeEvents.none { it.type == Ihg3TradeEventType.ENTRY || it.type == Ihg3TradeEventType.ADD })
        assertTrue(state.legs.none { it.openPosition })
    }

    @Test
    fun `FLAT_ONLY не двигает диапазон при открытой позиции`() {
        val engine = started()
        val entry = engine.state.value.legs.filter { it.side == Ihg3Side.LONG && it.activeEntry }.maxBy { it.limitPrice }
        engine.onSnapshot(snap(entry.limitPrice, t0 + 2_000), t0 + 2_000)
        assertTrue(engine.state.value.openGridLegs(Ihg3Side.LONG).isNotEmpty())
        val before = engine.state.value
        engine.onSnapshot(snap(100.0, t0 + 4_000, band15m(t0 + 900_000, 110.0)), t0 + 4_000)
        assertEquals(before.anchorL, engine.state.value.anchorL, 0.0)
        assertEquals(before.anchorS, engine.state.value.anchorS, 0.0)
        assertTrue(engine.state.value.riskBlocks.any { it.contains("FOLLOW FLAT_ONLY") })
    }

    @Test
    fun `trailing активируется на TP фиксирует максимум и выходит по откату`() {
        val engine = started(config.copy(trailingExit = true, trailingPct = 1.0))
        val entry = engine.state.value.legs.filter { it.side == Ihg3Side.LONG && it.activeEntry }.maxBy { it.limitPrice }
        engine.onSnapshot(snap(entry.limitPrice, t0 + 2_000), t0 + 2_000)
        engine.onSnapshot(snap(entry.tpPrice, t0 + 4_000), t0 + 4_000)
        val armed = engine.state.value.legs.single { it.id == entry.id }
        assertTrue(armed.trailingArmed)
        assertTrue(armed.openPosition)
        val peak = entry.tpPrice * 1.02
        engine.onSnapshot(snap(peak, t0 + 6_000), t0 + 6_000)
        val trailed = engine.state.value.legs.single { it.id == entry.id }
        assertEquals(peak, trailed.trailingExtreme, 1e-9)
        engine.onSnapshot(snap(peak * 0.985, t0 + 8_000), t0 + 8_000)
        assertFalse(engine.state.value.legs.single { it.id == entry.id }.openPosition)
        assertTrue(engine.state.value.recentRounds.any { it.reason.startsWith("TRAILING_TP") })
    }

    @Test
    fun `campaign TP drawdown и ценовой стоп останавливают без автоперезапуска`() {
        val tpState = restoredState(emptyList()).copy(realizedPnl = 12.0)
        val tp = restored(tpState, config.copy(campaignTakeProfitUsdt = 10.0))
        tp.onSnapshot(snap(100.0, t0 + 2_000), t0 + 2_000)
        assertFalse(tp.state.value.running)
        assertTrue(tp.state.value.migrationNote.contains("CAMPAIGN_TP"))

        val ddState = restoredState(emptyList()).copy(realizedPnl = -6.0, campaignPeakPnl = 10.0)
        val dd = restored(ddState, config.copy(maxDrawdownUsdt = 5.0))
        dd.onSnapshot(snap(100.0, t0 + 2_000), t0 + 2_000)
        assertFalse(dd.state.value.running)
        assertTrue(dd.state.value.migrationNote.contains("MAX_DRAWDOWN"))

        val price = started(config.copy(stopAbovePrice = 101.0))
        price.onSnapshot(snap(102.0, t0 + 2_000), t0 + 2_000)
        assertFalse(price.state.value.running)
        assertTrue(price.state.value.migrationNote.contains("PRICE_STOP_ABOVE"))
    }

    @Test
    fun `новые параметры и риск-план восстанавливаются из JSON`() {
        val cfg = config.copy(gridSpacing = "LINEAR", baseQtyPerLeg = 0.25, autoRiskSizing = false,
            directionAuto = true, followMode = "OFF", followUpLimit = 110.0, followDownLimit = 90.0,
            trailingExit = true, trailingPct = 0.8, reinvest = true,
            campaignTakeProfitUsdt = 20.0, maxDrawdownUsdt = 8.0,
            stopAbovePrice = 108.0, stopBelowPrice = 92.0, stopInNeutral = true).normalized()
        assertEquals(cfg, ihg3ConfigFromJson(ihg3ConfigToJson(cfg)))
        val state = restoredState(emptyList()).copy(sessionConfigJson = ihg3ConfigToJson(cfg).toString(),
            sessionLegMargin = 12.0, sessionBaseQty = 0.2, riskLongUsdt = 30.0, riskShortUsdt = 40.0,
            riskBudgetLongUsdt = 50.0, riskBudgetShortUsdt = 60.0,
            allowedLongLevels = listOf(1, 2), allowedShortLevels = listOf(2, 3),
            riskSizingNote = "test", campaignPeakPnl = 9.0, basketBaseRoundCount = 2,
            autoTargetMode = "SHORT", autoEntriesAllowed = false, autoDirectionReason = "AUTO WAIT test")
        val restored = ihg3StateFromJson(ihg3StateToJson(state))
        assertEquals(state, restored)
        val leg = openLeg().copy(trailingArmed = true, trailingExtreme = 103.0, trailingStopPrice = 102.0)
        assertEquals(leg, ihg3StateFromJson(ihg3StateToJson(restoredState(listOf(leg)))).legs.single())
    }

    @Test
    fun `reinvest использует сохранённый плюс корзины в следующем риск-плане`() {
        val cfg = config.copy(reinvest = true)
        val state = restoredState(emptyList()).copy(anchorL = 0.0, anchorS = 0.0,
            disasterL = 0.0, disasterS = 0.0, reinvestCreditUsdt = 100.0)
        val engine = restored(state, cfg)
        engine.onSnapshot(snap(100.0, t0 + 2_000), t0 + 2_000)
        assertEquals(11.0, engine.state.value.sessionLegMargin, 1e-9)
        assertEquals(0.0, engine.state.value.reinvestCreditUsdt, 0.0)
    }

    @Test
    fun `советник read-only предлагает AUTO-RISK без исполнения и секретов`() {
        val engine = started(config.copy(marginPerLegUsdt = 500.0, leverage = 25, maxLossUsdt = 100.0))
        val advice = Ihg3Advisor.analyze(engine.config, engine.state.value, snap(100.0, t0))
        val json = advice.toJson()
        assertFalse(json.getBoolean("executionAllowed"))
        assertTrue(advice.proposedConfig.autoRiskSizing)
        assertEquals("FLAT_ONLY", advice.proposedConfig.followMode)
        assertFalse(json.toString().contains("IHG_AI_API_KEY"))
        assertTrue(json.optDouble("riskLong") <= 100.0)
    }

    @Test
    fun `конфигурация открытой сессии не меняется до flat`() {
        val engine = started()
        val entry = engine.state.value.legs.filter { it.side == Ihg3Side.LONG && it.activeEntry }.maxBy { it.limitPrice }
        engine.onSnapshot(snap(entry.limitPrice, t0 + 2_000), t0 + 2_000)
        val before = ihg3ConfigFromJson(JSONObject(engine.state.value.sessionConfigJson))
        engine.updateConfig(config.copy(levels = 12, gridSpacing = "LINEAR"))
        val after = ihg3ConfigFromJson(JSONObject(engine.state.value.sessionConfigJson))
        assertEquals(before, after)
        assertEquals(12, engine.config.levels)
        assertEquals(4, engine.state.value.sessionLevels)
    }

    @Test
    fun `миграция очищает статистику один раз и сохраняет торговый учёт и риск`() {
        val legacy = statisticsState(epoch = 0)
        val engine = Ihg3Engine(config, rules, legacy)
        val state = engine.state.value
        assertEquals(IHG3_STATISTICS_EPOCH, state.statisticsEpoch)
        assertEquals(legacy.realizedPnl, state.statisticsBaseRealized, 0.0)
        assertEquals(legacy.feesPaid, state.statisticsBaseFeesPaid, 0.0)
        assertEquals(legacy.fundingPnl, state.statisticsBaseFundingPnl, 0.0)
        assertTrue(state.statisticsResetMs > 0)
        assertEquals(0.0, state.statisticsRealizedPnl(), 0.0)
        assertEquals(0.0, state.statisticsFeesPaid(), 0.0)
        assertEquals(0.0, state.statisticsFundingPnl(), 0.0)
        assertTrue(state.recentRounds.isEmpty())
        assertTrue(state.tradeEvents.isEmpty())
        assertTrue(state.counterfactuals.isEmpty())
        assertEquals(legacy.legs.filter { it.activeEntry || it.openPosition }, state.legs)
        assertEquals(legacy.equity, state.equity, 0.0)
        assertEquals(legacy.realizedPnl, state.realizedPnl, 0.0)
        assertEquals(legacy.basketBaseRealized, state.basketBaseRealized, 0.0)
        assertEquals(legacy.dayNetPnl, state.dayNetPnl, 0.0)
        assertEquals(legacy.floatingPnl, state.floatingPnl, 0.0)
        assertEquals(legacy.marginUsed, state.marginUsed, 0.0)
        assertEquals(legacy.sessionConfigJson, state.sessionConfigJson)
        assertEquals(legacy.riskLongUsdt, state.riskLongUsdt, 0.0)
        assertEquals(legacy.riskShortUsdt, state.riskShortUsdt, 0.0)
        assertEquals(legacy.running, state.running)
        assertEquals(0, state.dayDeals)
        assertEquals(0, state.dayWins)

        val withNewRound = state.copy(realizedPnl = 50.0,
            recentRounds = listOf(closedRound("new-round", 8.0)))
        val restored = Ihg3Engine(config, rules,
            ihg3StateFromJson(ihg3StateToJson(withNewRound))).state.value
        assertEquals(1, restored.recentRounds.size)
        assertEquals(legacy.realizedPnl, restored.statisticsBaseRealized, 0.0)
        assertEquals(8.0, restored.statisticsRealizedPnl(), 0.0)
    }

    @Test
    fun `ручная очистка не меняет жизненный цикл открытую ногу и resting заявку`() {
        val before = statisticsState(epoch = IHG3_STATISTICS_EPOCH)
        val engine = Ihg3Engine(config, rules, before)
        val initial = engine.state.value
        engine.clearStatistics(t0 + 1_000L)
        val after = engine.state.value
        assertEquals(initial.running, after.running)
        assertEquals(initial.stopping, after.stopping)
        assertEquals(initial.phase, after.phase)
        assertEquals(before.legs.filter { it.activeEntry || it.openPosition }, after.legs)
        assertTrue(after.legs.any { it.id == "pending" && it.activeEntry })
        assertTrue(after.legs.any { it.openPosition })
        assertEquals(before.equity, after.equity, 0.0)
        assertEquals(before.realizedPnl, after.realizedPnl, 0.0)
        assertEquals(before.basketBaseRealized, after.basketBaseRealized, 0.0)
        assertEquals(before.dayNetPnl, after.dayNetPnl, 0.0)
        assertEquals(before.sessionLegMargin, after.sessionLegMargin, 0.0)
        assertEquals(before.sessionBaseQty, after.sessionBaseQty, 0.0)
        assertEquals(before.allowedLongLevels, after.allowedLongLevels)
        assertEquals(before.allowedShortLevels, after.allowedShortLevels)
        assertEquals(t0 + 1_000L, after.statisticsResetMs)

        engine.clearStatistics(t0 + 2_000L)
        val repeated = engine.state.value
        assertEquals(after.statisticsBaseRealized, repeated.statisticsBaseRealized, 0.0)
        assertEquals(after.legs, repeated.legs)
        assertTrue(repeated.recentRounds.isEmpty())
        assertEquals(t0 + 2_000L, repeated.statisticsResetMs)
    }

    @Test
    fun `после ручной очистки новый TP снова создаёт запись и PnL эпохи`() {
        val engine = started()
        val entry = engine.state.value.legs.filter { it.side == Ihg3Side.LONG && it.activeEntry }.maxBy { it.limitPrice }
        engine.onSnapshot(snap(entry.limitPrice, t0 + 2_000), t0 + 2_000)
        assertTrue(engine.state.value.legs.single { it.id == entry.id }.openPosition)
        val rawBefore = engine.state.value.realizedPnl
        engine.clearStatistics(t0 + 3_000L)
        assertEquals(0.0, engine.state.value.statisticsRealizedPnl(), 0.0)
        assertTrue(engine.state.value.recentRounds.isEmpty())
        engine.onSnapshot(snap(entry.tpPrice, t0 + 4_000), t0 + 4_000)
        val state = engine.state.value
        assertEquals(1, state.recentRounds.size)
        assertEquals(state.realizedPnl - rawBefore, state.statisticsRealizedPnl(), 1e-9)
        assertTrue(state.statisticsRealizedPnl() > 0.0)
        assertTrue(state.recentRounds.single().netPnl > 0.0)
    }

    @Test
    fun `старый JSON получает нулевую эпоху а новые baseline поля сериализуются`() {
        val state = statisticsState(epoch = IHG3_STATISTICS_EPOCH).copy(
            statisticsBaseRealized = 35.0, statisticsBaseFeesPaid = 2.0,
            statisticsBaseFundingPnl = -0.25, statisticsResetMs = t0)
        val encoded = ihg3StateToJson(state)
        assertEquals(state, ihg3StateFromJson(encoded))
        val legacy = JSONObject(encoded).apply {
            remove("statisticsEpoch"); remove("statisticsBaseRealized")
            remove("statisticsBaseFeesPaid"); remove("statisticsBaseFundingPnl"); remove("statisticsResetMs")
        }
        val parsed = ihg3StateFromJson(legacy.toString())
        assertEquals(0, parsed.statisticsEpoch)
        assertEquals(0.0, parsed.statisticsBaseRealized, 0.0)
    }

    private fun timedSeries(now: Long, interval: Long, closes: List<Double>): List<Candle> =
        closes.mapIndexed { i, close ->
            Candle(now - (closes.size - i) * interval, close, close + 0.1, close - 0.1, close, 1000.0)
        }

    private fun autoSnap(price: Double, now: Long, oneHour: List<Double>, fourHour: List<Double>,
        fifteen: List<Candle> = band15m(now)) = snap(price, now, fifteen).copy(
        candles1h = timedSeries(now, 3_600_000L, oneHour),
        candles4h = timedSeries(now, 14_400_000L, fourHour))

    private val rising1h get() = (1..30).map { 100.0 + it }
    private val rising4h get() = (1..30).map { 100.0 + it * 2 }
    private val falling1h get() = (1..30).map { 200.0 - it }
    private val falling4h get() = (1..30).map { 200.0 - it * 2 }

    @Test
    fun `AUTO LONG и SHORT требуют подтверждение двумя закрытыми 1H`() {
        val band = IhgFloatingGrid.band(band15m(t0), 2.0)
        val long = IhgAutoDirection.decide(timedSeries(t0, 3_600_000L, rising1h),
            timedSeries(t0, 14_400_000L, rising4h), t0, band, 100.0)
        assertEquals("LONG", long.targetMode)
        assertTrue(long.entriesAllowed)
        val short = IhgAutoDirection.decide(timedSeries(t0, 3_600_000L, falling1h),
            timedSeries(t0, 14_400_000L, falling4h), t0, band, 100.0)
        assertEquals("SHORT", short.targetMode)
        assertTrue(short.entriesAllowed)
        val unconfirmedCloses = (0 until 20).map { 200.0 - it } + listOf(300.0)
        val wait = IhgAutoDirection.decide(timedSeries(t0, 3_600_000L, unconfirmedCloses),
            timedSeries(t0, 14_400_000L, rising4h), t0, band, 100.0)
        assertEquals("NEUTRAL", wait.targetMode)
        assertFalse(wait.entriesAllowed)
        assertTrue(wait.reason.contains("подтверждения"))
    }

    @Test
    fun `AUTO разнобой разрешает RANGE а нехватка данных fail-closed WAIT`() {
        val band = IhgFloatingGrid.band(band15m(t0), 2.0)
        val range = IhgAutoDirection.decide(timedSeries(t0, 3_600_000L, rising1h),
            timedSeries(t0, 14_400_000L, falling4h), t0, band, 100.0)
        assertEquals("NEUTRAL", range.targetMode)
        assertTrue(range.entriesAllowed)
        val outside = IhgAutoDirection.decide(timedSeries(t0, 3_600_000L, rising1h),
            timedSeries(t0, 14_400_000L, falling4h), t0, band, 110.0)
        assertFalse(outside.entriesAllowed)
        val missing = IhgAutoDirection.decide(emptyList(), emptyList(), t0, band, 100.0)
        assertEquals("NEUTRAL", missing.targetMode)
        assertFalse(missing.entriesAllowed)
        assertTrue(missing.reason.contains("недостаточно"))
    }

    @Test
    fun `AUTO меняет фактическую сессию только на flat и сохраняет открытый риск`() {
        val engine = Ihg3Engine(config.copy(directionAuto = true), rules)
        engine.start()
        engine.onSnapshot(autoSnap(100.0, t0, rising1h, rising4h), t0)
        assertEquals("LONG", engine.state.value.gridMode)
        assertTrue(engine.state.value.legs.filter { it.activeEntry }.all { it.side == Ihg3Side.LONG })
        val entry = engine.state.value.legs.filter { it.activeEntry }.maxBy { it.limitPrice }
        engine.onSnapshot(autoSnap(entry.limitPrice, t0 + 2_000, rising1h, rising4h), t0 + 2_000)
        assertTrue(engine.state.value.legs.any { it.openPosition })
        val before = engine.state.value
        engine.onSnapshot(autoSnap(100.0, t0 + 4_000, falling1h, falling4h), t0 + 4_000)
        val after = engine.state.value
        assertEquals("SHORT", after.autoTargetMode)
        assertEquals(before.gridMode, after.gridMode)
        assertEquals(before.sessionConfigJson, after.sessionConfigJson)
        assertEquals(before.riskLongUsdt, after.riskLongUsdt, 0.0)
        assertEquals(before.riskShortUsdt, after.riskShortUsdt, 0.0)
        before.legs.filter { it.openPosition }.forEach { original ->
            val current = after.legs.single { it.id == original.id }
            assertTrue(current.openPosition)
            assertEquals(original.fillPrice, current.fillPrice, 0.0)
            assertEquals(original.qty, current.qty, 0.0)
        }
        assertTrue(after.autoDirectionReason.contains("до flat"))
    }

    @Test
    fun `AUTO после естественного TP применяет новое направление на новообразованном flat`() {
        val engine = Ihg3Engine(config.copy(directionAuto = true), rules)
        engine.start()
        engine.onSnapshot(autoSnap(100.0, t0, rising1h, rising4h), t0)
        val entry = engine.state.value.legs.filter { it.activeEntry }.maxBy { it.limitPrice }
        engine.onSnapshot(autoSnap(entry.limitPrice, t0 + 2_000, rising1h, rising4h), t0 + 2_000)
        assertTrue(engine.state.value.legs.single { it.id == entry.id }.openPosition)
        engine.onSnapshot(autoSnap(entry.tpPrice, t0 + 4_000, falling1h, falling4h), t0 + 4_000)
        val state = engine.state.value
        assertFalse(state.legs.single { it.id == entry.id }.openPosition)
        assertEquals("SHORT", state.gridMode)
        assertEquals("SHORT", state.autoTargetMode)
        assertTrue(state.legs.filter { it.activeEntry }.all { it.side == Ihg3Side.SHORT })
    }

    @Test
    fun `AUTO WAIT отменяет resting и запрещает fill даже при касании лимита`() {
        val engine = Ihg3Engine(config.copy(directionAuto = true), rules)
        engine.start()
        engine.onSnapshot(autoSnap(100.0, t0, rising1h, rising4h), t0)
        val entry = engine.state.value.legs.filter { it.activeEntry }.maxBy { it.limitPrice }
        engine.onSnapshot(autoSnap(entry.limitPrice, t0 + 2_000, emptyList(), emptyList()), t0 + 2_000)
        val state = engine.state.value
        assertFalse(state.autoEntriesAllowed)
        assertTrue(state.legs.none { it.openPosition })
        assertTrue(state.legs.none { it.activeEntry })
        assertTrue(state.tradeEvents.none { it.type == Ihg3TradeEventType.ENTRY || it.type == Ihg3TradeEventType.ADD })
    }

    @Test
    fun `ИИ советник возвращает полный проект diff и не повышает риск`() {
        val state = Ihg3State(botId = "b", symbol = "BTCUSDT", equity = 1000.0)
        val advice = Ihg3Advisor.analyze(config, state, autoSnap(100.0, t0, rising1h, rising4h))
        val proposed = advice.proposedConfig
        assertTrue(proposed.directionAuto)
        assertEquals("LONG", proposed.gridMode)
        assertTrue(proposed.autoRiskSizing)
        assertEquals("FLAT_ONLY", proposed.followMode)
        assertEquals(config.maxLossUsdt, proposed.maxLossUsdt, 0.0)
        assertEquals(config.dailyLossPct, proposed.dailyLossPct, 0.0)
        assertEquals(config.leverage, proposed.leverage)
        assertEquals(config.paperEquityUsdt, proposed.paperEquityUsdt, 0.0)
        assertTrue(proposed.marginPerLegUsdt <= config.marginPerLegUsdt)
        assertTrue(proposed.baseQtyPerLeg <= config.baseQtyPerLeg)
        assertEquals(proposed, ihg3ConfigFromJson(ihg3ConfigToJson(proposed)))
        val json = advice.toJson()
        assertFalse(json.getBoolean("executionAllowed"))
        assertTrue(json.getBoolean("proposalValid"))
        assertTrue(json.getString("regimeReason").isNotBlank())
        assertTrue(json.getJSONArray("changes").length() > 0)
        assertTrue(json.getJSONObject("proposedConfig").has("stopInNeutral"))
        assertTrue(json.getJSONObject("proposedConfig").has("directionAuto"))
    }

    private fun gcxConfig(mode: String) = config.copy(gridStyle = "GCX", gridMode = mode,
        directionAuto = false, bandAtrMult = 0.25, maxLossUsdt = 1000.0).normalized()

    @Test
    fun `GCX LONG создаёт стартовую позицию из marketable уровней с taker комиссией`() {
        val engine = started(gcxConfig("LONG"))
        val state = engine.state.value
        val initial = state.legs.filter { it.gcxInitial }
        assertEquals(IHG3_GCX_ALGORITHM, state.algorithm)
        assertTrue(state.gcxInitialized)
        assertTrue(initial.isNotEmpty())
        assertTrue(initial.all { it.openPosition && it.side == Ihg3Side.LONG })
        initial.forEach {
            assertEquals(it.fillPrice * it.qty * IHG3_TAKER, it.entryFee, 1e-9)
            assertTrue(it.fillPrice > 100.0)
        }
        assertTrue(state.legs.any { it.activeEntry && !it.gcxInitial })
        assertNull(state.lockSide)
    }

    @Test
    fun `GCX SHORT зеркален а Neutral не создаёт стартовую позицию`() {
        val short = started(gcxConfig("SHORT")).state.value
        val initial = short.legs.filter { it.gcxInitial }
        assertTrue(initial.isNotEmpty())
        assertTrue(initial.all { it.openPosition && it.side == Ihg3Side.SHORT })
        initial.forEach {
            assertEquals(it.fillPrice * it.qty * IHG3_TAKER, it.entryFee, 1e-9)
            assertTrue(it.fillPrice < 100.0)
        }
        val neutral = started(gcxConfig("NEUTRAL")).state.value
        assertTrue(neutral.legs.none { it.openPosition })
        assertTrue(neutral.legs.none { it.gcxInitial })
        assertTrue(neutral.legs.any { it.activeEntry && it.side == Ihg3Side.LONG })
        assertTrue(neutral.legs.any { it.activeEntry && it.side == Ihg3Side.SHORT })
    }

    @Test
    fun `GCX стартовая позиция создаётся один раз а диапазон не переносится`() {
        val engine = started(gcxConfig("LONG"))
        val initial = engine.state.value.legs.filter { it.gcxInitial }
        val before = engine.state.value
        val highestTp = initial.maxOf { it.tpPrice }
        engine.onSnapshot(snap(highestTp, t0 + 2_000), t0 + 2_000)
        val after = engine.state.value
        assertTrue(initial.all { id -> after.legs.single { it.id == id.id }.openPosition.not() })
        assertEquals(initial.size, after.tradeEvents.count { it.type == Ihg3TradeEventType.ENTRY || it.type == Ihg3TradeEventType.ADD })
        assertTrue(after.legs.none { it.gcxInitial && it.openPosition })
        assertEquals(before.anchorL, after.anchorL, 0.0)
        assertEquals(before.anchorS, after.anchorS, 0.0)
        assertTrue(after.recentRounds.isNotEmpty())
        assertTrue(after.recentRounds.all { it.component == "GRID" })
        assertNull(after.lockSide)
    }

    @Test
    fun `GCX защитный стоп закрывает риск без автоперезапуска и hedge`() {
        val engine = started(gcxConfig("LONG").copy(stopBelowPrice = 99.0))
        assertTrue(engine.state.value.legs.any { it.openPosition })
        engine.onSnapshot(snap(98.0, t0 + 2_000), t0 + 2_000)
        val state = engine.state.value
        assertFalse(state.running)
        assertTrue(state.migrationNote.contains("PRICE_STOP_BELOW"))
        assertTrue(state.legs.none { it.openPosition })
        assertTrue(state.recentRounds.all { it.component != "HEDGE" })
        assertNull(state.lockSide)
    }

    @Test
    fun `GCX советник показывает стартовую позицию нетто и не повышает риск`() {
        val state = Ihg3State(botId = "b", symbol = "BTCUSDT", equity = 1000.0)
        val cfg = gcxConfig("LONG")
        val advice = Ihg3Advisor.analyze(cfg, state, snap(100.0, t0))
        assertTrue(advice.proposalValid)
        assertTrue(advice.entriesAllowed)
        val preview = requireNotNull(advice.gcx)
        assertTrue(preview.initialOrders > 0)
        assertTrue(preview.initialNotionalUsdt > 0)
        assertTrue(preview.minCycleNetUsdt > 0)
        assertEquals("OFF", advice.proposedConfig.followMode)
        assertFalse(advice.proposedConfig.directionAuto)
        assertEquals(cfg.maxLossUsdt, advice.proposedConfig.maxLossUsdt, 0.0)
        assertEquals(cfg.leverage, advice.proposedConfig.leverage)
        assertFalse(advice.toJson().getBoolean("executionAllowed"))
        assertEquals(advice.proposedConfig, ihg3ConfigFromJson(ihg3ConfigToJson(advice.proposedConfig)))
    }

    @Test
    fun `GCX сериализует стартовый признак и однократную инициализацию`() {
        val cfg = gcxConfig("LONG")
        assertEquals(cfg, ihg3ConfigFromJson(ihg3ConfigToJson(cfg)))
        val engine = started(cfg)
        val restored = ihg3StateFromJson(ihg3StateToJson(engine.state.value))
        assertTrue(restored.gcxInitialized)
        assertTrue(restored.legs.filter { it.gcxInitial }.isNotEmpty())
        assertEquals(engine.state.value, restored)
        val oldJson = JSONObject(ihg3ConfigToJson(cfg).toString()).apply { remove("gridStyle") }
        assertEquals("GCX", ihg3ConfigFromJson(oldJson).gridStyle)
    }

    @Test
    fun `старая открытая сессия сохраняет LEGACY до flat и затем переходит на GCX`() {
        val open = openLeg(tp = 101.0)
        val old = restoredState(listOf(open)).copy(gridMode = "LONG")
        val engine = Ihg3Engine(gcxConfig("LONG"), rules, old)
        engine.start()
        engine.onSnapshot(snap(100.0, t0), t0) // restore-gap: только сверка
        engine.onSnapshot(snap(100.0, t0 + 2_000), t0 + 2_000)
        val preserved = engine.state.value.legs.single { it.id == open.id }
        assertTrue(preserved.openPosition)
        assertEquals(open.fillPrice, preserved.fillPrice, 0.0)
        assertEquals(IHG3_ALGORITHM, engine.state.value.algorithm)
        engine.onSnapshot(snap(preserved.tpPrice, t0 + 4_000), t0 + 4_000)
        val afterTp = engine.state.value
        assertFalse("leg=${afterTp.legs.single { it.id == open.id }}, tick=${afterTp.tickError}, " +
            "scenario=${afterTp.scenario}, rounds=${afterTp.recentRounds}",
            afterTp.legs.single { it.id == open.id }.openPosition)
        engine.onSnapshot(snap(100.0, t0 + 6_000), t0 + 6_000)
        assertEquals("afterTpOpen=${afterTp.legs.filter { it.openPosition }}, afterTpRunning=${afterTp.running}, " +
            "configStyle=${engine.config.gridStyle}, configAlgorithm=${engine.config.algorithm}, tick=${engine.state.value.tickError}, " +
            "scenario=${engine.state.value.scenario}, riskBlocks=${engine.state.value.riskBlocks}",
            IHG3_GCX_ALGORITHM, engine.state.value.algorithm)
        assertTrue(engine.state.value.legs.any { it.gcxInitial && it.openPosition })
    }

    @Test
    fun `GCX риск плана учитывает taker стартовых уровней`() {
        val base = config.copy(gridMode = "LONG", bandAtrMult = 0.25)
        val band = Ihg3Gcx.band(band15m(t0), 100.0, 0.25)!!
        val disasterL = band.lower - 0.5 * band.atr
        val disasterS = band.upper + 0.5 * band.atr
        val gcx = Ihg3Risk.plan(base.copy(gridStyle = "GCX"), band.lower, band.upper,
            disasterL, disasterS, 100.0, rules)
        val legacy = Ihg3Risk.plan(base.copy(gridStyle = "LEGACY"), band.lower, band.upper,
            disasterL, disasterS, 100.0, rules)
        val initialLevel = Ihg3Risk.levels(base, band.lower, band.upper).first { it >= 100.0 }
        val qty = Ihg3Grid.roundDown(base.marginPerLegUsdt * base.leverage / initialLevel, rules.qtyStep)
        val makerOnly = Ihg3Risk.positionRisk(Ihg3Side.LONG, initialLevel, qty, disasterL)
        val actualTaker = Ihg3Risk.positionRisk(Ihg3Side.LONG,
            SimFillModel.takerFill(true, 100.0).price, qty, disasterL, entryTaker = true)
        assertEquals(legacy.budgetLong - makerOnly + actualTaker, gcx.budgetLong, 1e-9)
        assertNotEquals(makerOnly, actualTaker, 0.0)
    }

}
