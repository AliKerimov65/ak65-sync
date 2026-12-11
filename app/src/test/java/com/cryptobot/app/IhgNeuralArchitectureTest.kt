package com.cryptobot.app

import com.cryptobot.app.engine.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class IhgNeuralArchitectureTest {
    private val t0 = 1_791_500_000_000L

    private fun feature(id: String = "f1", symbol: String = "BTCUSDT", ms: Long = t0,
                        seed: Int = 1): IhgFeatureSnapshot {
        val rnd = java.util.Random(seed.toLong())
        val values = FloatArray(IhgNeuralSpec.FEATURES * IhgNeuralSpec.TIMES) {
            ((rnd.nextDouble() - 0.5) * 0.2).toFloat()
        }
        return IhgFeatureSnapshot(id, "bot-$symbol", symbol, IhgLegSide.LONG, "TEST",
            ms, ms, 1_000.0, 16, values)
    }

    private fun sample(id: String, campaign: String, symbol: String, featureMs: Long,
                       closeMs: Long, net: Double?, fill: Double = 1.0): IhgLearningSample {
        val f = feature("fs-$id", symbol, featureMs, id.hashCode())
        return IhgLearningSample("sample-$id", campaign, "decision-$id", symbol,
            IhgLegSide.LONG, "TEST", f, featureMs, closeMs, 1.0,
            fillLabel = fill, netLabel = net, netPerHourLabel = net?.div(2.0),
            maeLabel = if (net == null) null else 0.2, mfeLabel = if (net == null) null else 0.3,
            adverseLabel = if (net == null) null else if (net < 0) 1.0 else 0.0,
            holdLabel = if (net == null) null else 0.4)
    }

    @Test
    fun `feature snapshot отклоняет look-ahead`() {
        val f = feature()
        assertThrows(IllegalArgumentException::class.java) {
            f.copy(candlesEndMs = f.createdMs + 1)
        }
    }

    @Test
    fun `признаки используют ATR в процентах и фактический market timestamp`() {
        val market = ihg2RangeState(t0).copy(lastPrice = 100.0, atrPct = 2.0,
            campaign = com.cryptobot.app.engine.Ihg2CampaignState(lastPriceMs = t0 - 1_000L))
        val decision = ihg2TestDecision(IhgLegSide.LONG, t0, 99.0,
            regime = Ihg2Regime.RANGE, riskQty = 1.0, targetPrice = 103.0)
        val snapshot = IhgNeuralFeatures.snapshot(market, "BTCUSDT", decision, t0)
        assertEquals(t0 - 1_000L, snapshot.candlesEndMs)
        assertEquals(0.5, snapshot.values[13 * IhgNeuralSpec.TIMES].toDouble(), 1e-6)
        assertEquals(2.0, snapshot.values[14 * IhgNeuralSpec.TIMES].toDouble(), 1e-6)
        val futureTimestamp = market.copy(campaign = market.campaign.copy(lastPriceMs = t0 + 1_000L))
        val safe = IhgNeuralFeatures.snapshot(futureTimestamp, "BTCUSDT", decision, t0)
        assertTrue(safe.candlesEndMs <= t0)
    }

    @Test
    fun `ONNX и JVM raw inference совпадают на детерминированном cold TCN`() {
        val weights = IhgTcnWeights.cold(734_821L)
        val bytes = IhgOnnxCodec.write(weights)
        val onnx = IhgOnnxInference(bytes)
        try {
            repeat(4) { n ->
                val input = feature("parity-$n", seed = 20 + n).tensor()
                val expected = IhgTcnForward.raw(input, weights)
                val actual = onnx.raw(input)
                assertEquals(IhgNeuralSpec.OUTPUTS, actual.size)
                for (i in expected.indices) {
                    assertEquals("raw[$i] sample=$n", expected[i].toDouble(),
                        actual[i].toDouble(), 0.0002)
                }
            }
            val extreme = Array(IhgNeuralSpec.FEATURES) { f ->
                FloatArray(IhgNeuralSpec.TIMES) { t -> if ((f + t) % 2 == 0) 1_000.0f else -1_000.0f }
            }
            val expected = IhgTcnForward.raw(extreme, weights)
            val actual = onnx.raw(extreme)
            for (i in expected.indices) {
                assertEquals("extreme raw[$i]", expected[i].toDouble(), actual[i].toDouble(), 0.0002)
            }
        } finally { onnx.close() }
    }

    @Test
    fun `dataset append и восстановление идемпотентны`() {
        val dir = Files.createTempDirectory("ihg-dataset").toFile()
        val file = File(dir, "dataset.jsonl")
        val store = IhgDatasetStore(file)
        val row = sample("1", "campaign-1", "BTCUSDT", t0, t0 + 1000, 2.0)
        assertTrue(store.appendOnce(row))
        assertFalse(store.appendOnce(row))
        assertEquals(1, store.version)
        val changed = store.markLearned(listOf(row.sampleId), "tcn-test")
        assertEquals(1, changed.size)
        assertTrue(store.markLearned(listOf(row.sampleId), "tcn-other").isEmpty())
        val restored = IhgDatasetStore(file)
        assertEquals(1, restored.version)
        assertEquals("tcn-test", restored.all().single().learnedByModel)
        assertFalse(restored.appendOnce(row))
    }

    @Test
    fun `trainer разделяет кампании и соблюдает embargo`() {
        val rows = mutableListOf<IhgLearningSample>()
        for (c in 0 until 12) {
            val close = t0 + c * 240_000L
            for (j in 0 until 3) {
                val net = if ((c + j) % 3 == 0) -1.0 - j else 1.0 + j
                rows += sample("$c-$j", "campaign-$c", if (c % 2 == 0) "BTCUSDT" else "ETHUSDT",
                    close - 120_000L + j * 1000, close + j * 1000, net)
            }
        }
        val result = IhgTcnTrainer.train(rows, IhgTrainingConfig(epochs = 2))
        val trainCampaigns = result.trainData.map { it.campaignKey }.toSet()
        val calibrationCampaigns = result.calibrationData.map { it.campaignKey }.toSet()
        val validationCampaigns = result.validationData.map { it.campaignKey }.toSet()
        assertTrue(trainCampaigns.intersect(calibrationCampaigns).isEmpty())
        assertTrue(trainCampaigns.intersect(validationCampaigns).isEmpty())
        assertTrue(calibrationCampaigns.intersect(validationCampaigns).isEmpty())
        assertTrue(result.validationData.isNotEmpty())
        assertTrue(result.metrics.finite())
        if (result.calibrationData.isNotEmpty()) {
            val boundary = result.calibrationData.minOf { it.featureMs }
            assertTrue(result.trainData.all { it.closeMs + 60_000L < boundary })
        }
        val validationBoundary = result.validationData.minOf { it.featureMs }
        assertTrue(result.calibrationData.all { it.closeMs + 60_000L < validationBoundary })
    }

    @Test
    fun `legacy LIVE config остаётся bypass а ручная версия сохраняется`() {
        val legacy = ihgConfigFromJson(JSONObject().put("id", "live").put("symbol", "BTCUSDT")
            .put("paperMode", false))
        assertFalse(legacy.neuralLiveEnabled)
        assertEquals("", legacy.neuralLiveModelVersion)
        val pinned = legacy.copy(neuralLiveEnabled = true, neuralLiveModelVersion = "tcn-7")
        val restored = ihgConfigFromJson(ihgConfigToJson(pinned))
        assertTrue(restored.neuralLiveEnabled)
        assertEquals("tcn-7", restored.neuralLiveModelVersion)
        val center = IhgNeuralCenter(Files.createTempDirectory("ihg-live-gate").toFile())
        assertThrows(IllegalArgumentException::class.java) {
            center.enableLive(legacy, IhgNeuralSpec.COLD_VERSION)
        }
    }

    @Test
    fun `SIM lifecycle проходит от TCN кандидата до campaign sample без повтора после restart`() {
        val root = Files.createTempDirectory("ihg-lifecycle").toFile()
        val config = IhgConfig(id = "sim-neural", symbol = "BTCUSDT", paperMode = true)
        val center = IhgNeuralCenter(root)
        val market = ihg2RangeState(t0).copy(id = config.id, running = true,
            equity0 = 1_000.0, mirrorEquity = 0.0, mirrorAvailable = 1_000.0,
            startMs = t0 - 60_000L)
        val decision = ihg2TestDecision(IhgLegSide.LONG, t0, 99.0,
            regime = Ihg2Regime.RANGE, riskQty = 1.0, targetPrice = 103.0)
        val proposed = listOf(
            Ihg2Cmd.SetRegime(Ihg2Regime.RANGE, "тест"),
            Ihg2Cmd.SetLadder(IhgLegSide.LONG, listOf(decision), "тест"))
        val commands = center.orchestrate(config, market, proposed, t0)
        val approved = commands.filterIsInstance<Ihg2Cmd.SetLadder>()
            .flatMap { it.decisions }.single()
        assertEquals(0.25, approved.riskQty, 1e-9)
        assertEquals(0.25, approved.expectedValueNet, 1e-9)
        assertEquals(0.025, approved.estimatedCosts, 1e-9)
        assertEquals(0.5, commands.filterIsInstance<Ihg2Cmd.SetLegMul>().single().mul, 1e-9)

        val engine = Ihg2Engine(config)
        assertTrue(engine.activate())
        engine.applyBrain(commands, t0)
        engine.onPrice(99.2, t0 + 500)       // сначала ядро выставляет SIM limit
        engine.onPrice(99.0, t0 + 1_000)     // следующий тик исполняет касание
        center.observeState(config, engine.state.value, t0 + 1_000)
        assertTrue(engine.state.value.legs.any { it.status == Ihg2LegStatus.FILLED })
        engine.onPrice(110.0, t0 + 2_000)
        val closed = engine.state.value
        assertEquals(0L, closed.campaignId)
        center.observeState(config, closed, t0 + 2_000)
        center.observeState(config, closed, t0 + 3_000)
        assertEquals(1, center.uiState(config).samples)
        val ledger = center.exportJsonl(config.id, config.symbol)
        assertTrue(ledger.contains(IhgLedgerTypes.CANDIDATE))
        assertTrue(ledger.contains(IhgLedgerTypes.MODEL_OUTPUT))
        assertTrue(ledger.contains(IhgLedgerTypes.FILLED))
        assertTrue(ledger.contains(IhgLedgerTypes.CAMPAIGN_CLOSED))
        assertTrue(ledger.contains(IhgLedgerTypes.LEARNING_SAMPLE_ADDED))

        val recovered = IhgNeuralCenter(root)
        recovered.observeState(config, closed, t0 + 4_000)
        assertEquals(1, recovered.uiState(config).samples)
    }

    @Test
    fun `выставленный но неисполненный ордер даёт один fill-only пример`() {
        val root = Files.createTempDirectory("ihg-unfilled").toFile()
        val config = IhgConfig(id = "sim-unfilled", symbol = "BTCUSDT", paperMode = true)
        val center = IhgNeuralCenter(root)
        val market = ihg2RangeState(t0).copy(id = config.id, running = true,
            equity0 = 1_000.0, mirrorEquity = 0.0, mirrorAvailable = 1_000.0,
            startMs = t0 - 60_000L)
        val decision = ihg2TestDecision(IhgLegSide.LONG, t0, 99.0,
            regime = Ihg2Regime.RANGE, riskQty = 1.0, ttlMs = 1_000L, targetPrice = 103.0)
        val commands = center.orchestrate(config, market, listOf(
            Ihg2Cmd.SetRegime(Ihg2Regime.RANGE, "тест"),
            Ihg2Cmd.SetLadder(IhgLegSide.LONG, listOf(decision), "тест")), t0)
        val engine = Ihg2Engine(config)
        assertTrue(engine.activate())
        engine.applyBrain(commands, t0)
        engine.onPrice(99.2, t0)
        val placed = engine.state.value
        assertTrue(placed.legs.any { it.status == Ihg2LegStatus.PLACED })
        center.observeState(config, placed, t0)
        center.observeState(config, placed, t0 + 2_000L)
        center.observeState(config, placed, t0 + 3_000L)
        assertEquals(1, center.uiState(config).samples)
        assertEquals(0, center.uiState(config).campaigns)
        assertEquals(0, center.uiState(config).symbols)
        assertTrue(center.exportText(config.id, config.symbol).contains("FILL_ONLY"))

        val recovered = IhgNeuralCenter(root)
        recovered.observeState(config, placed, t0 + 4_000L)
        assertEquals(1, recovered.uiState(config).samples)
        val lateLeg = placed.legs.single().copy(status = Ihg2LegStatus.FILLED,
            filledMs = t0 + 5_000L, execId = "late-exec")
        recovered.observeState(config, placed.copy(legs = listOf(lateLeg), qtyL = lateLeg.qty,
            campaign = placed.campaign.copy(lastPriceMs = t0 + 5_000L)), t0 + 5_000L)
        val corrected = IhgDatasetStore(File(root, "dataset.jsonl")).all().single()
        assertEquals(1.0, corrected.fillLabel ?: 0.0, 1e-9)
        assertEquals(1, recovered.uiState(config).samples)
    }

    @Test
    fun `NOFILL не заменяет закрытые кампании в пороге обучения`() {
        val rows = (0 until 30).map { i ->
            sample("nofill-$i", "NOFILL:$i", if (i % 2 == 0) "BTCUSDT" else "ETHUSDT",
                t0 + i * 1_000L, t0 + i * 1_000L + 500L, null, fill = 0.0)
        }
        val error = assertThrows(IllegalArgumentException::class.java) {
            IhgTcnTrainer.train(rows, IhgTrainingConfig(epochs = 1))
        }
        assertTrue(error.message.orEmpty().contains("closed campaigns"))
    }

    private fun saveValidatedModel(root: File, version: String): IhgTcnModel {
        val weights = IhgTcnWeights.cold(91L).copyDeep()
        weights.w1.fill(0.0f); weights.w2.fill(0.0f); weights.wo.fill(0.0f)
        weights.b1.fill(0.0f); weights.b2.fill(0.0f); weights.bo.fill(0.0f)
        weights.bo[0] = 3.0f   // высокая pNet только для детерминированного тестового допуска
        weights.bo[4] = 1.0f   // положительный ожидаемый net/hour
        weights.bo[7] = 3.0f   // высокая вероятность fill
        weights.bo[8] = -3.0f  // низкий adverse selection
        weights.bo[9] = 3.0f
        val model = IhgTcnModel(weights, IhgModelMeta(version = version, status = "VALIDATED",
            trained = true, validated = true, executionValidated = true, createdMs = t0))
        IhgModelRegistry(root).save(model)
        return model
    }

    private fun neuralMarket(config: IhgConfig, nowMs: Long): Ihg2State =
        ihg2RangeState(nowMs).copy(id = config.id, running = true, liveMode = !config.paperMode,
            equity0 = 1_000.0, mirrorEquity = 0.0, mirrorAvailable = 1_000.0,
            startMs = nowMs - 60_000L)

    private fun ledgerEvents(center: IhgNeuralCenter, config: IhgConfig): List<JSONObject> =
        center.exportJsonl(config.id, config.symbol).lineSequence().filter { it.isNotBlank() }
            .map { JSONObject(it) }.toList()

    @Test
    fun `LIVE использует только вручную закреплённую validated ONNX модель`() {
        val root = Files.createTempDirectory("ihg-live-onnx").toFile()
        val version = "live-validated"
        saveValidatedModel(root, version)
        val center = IhgNeuralCenter(root)
        val legacy = IhgConfig(id = "live-manual", symbol = "BTCUSDT", paperMode = false)
        val decision = ihg2TestDecision(IhgLegSide.LONG, t0, 99.0,
            regime = Ihg2Regime.RANGE, riskQty = 1.0, targetPrice = 103.0)
        val proposed = listOf(Ihg2Cmd.SetLadder(IhgLegSide.LONG, listOf(decision), "тест"))
        assertEquals(proposed, center.orchestrate(legacy, neuralMarket(legacy, t0), proposed, t0))

        val coldPinned = legacy.copy(neuralLiveEnabled = true,
            neuralLiveModelVersion = IhgNeuralSpec.COLD_VERSION)
        val coldResult = center.orchestrate(coldPinned, neuralMarket(coldPinned, t0),
            proposed + Ihg2Cmd.ApplyDose(IhgLegSide.LONG, "risk"), t0)
        assertTrue(coldResult.filterIsInstance<Ihg2Cmd.SetLadder>().single().decisions.isEmpty())
        assertTrue(coldResult.filterIsInstance<Ihg2Cmd.ApplyDose>().isEmpty())

        val pinned = center.enableLive(legacy, version, t0)
        val result = center.orchestrate(pinned, neuralMarket(pinned, t0), proposed, t0)
        assertEquals(1, result.filterIsInstance<Ihg2Cmd.SetLadder>().single().decisions.size)
        val ledger = center.exportJsonl(pinned.id, pinned.symbol)
        assertTrue(ledger.contains("\"engine\":\"ONNX\""))
        assertFalse(ledger.contains(IhgLedgerTypes.NN_INFERENCE_FAILED))
        assertFalse(ledger.contains("JVM_SIM_FALLBACK"))

        saveValidatedModel(root, "sim-only-next")
        IhgModelRegistry(root).promoteSim("sim-only-next")
        assertEquals(version, pinned.neuralLiveModelVersion)
        assertEquals(version, center.uiState(pinned).modelVersion)
    }

    @Test
    fun `сбой ONNX в LIVE блокирует входы но сохраняет safety команды`() {
        val root = Files.createTempDirectory("ihg-live-broken-onnx").toFile()
        val version = "live-broken-onnx"
        saveValidatedModel(root, version)
        val broken = byteArrayOf(1, 2, 3, 4, 5)
        File(root, "models/$version.onnx").writeBytes(broken)
        // Хэш соответствует повреждённым байтам: проверяется именно сбой создания ONNX session,
        // а не более ранний integrity check.
        val manifestFile = File(root, "registry.json")
        val manifest = JSONObject(manifestFile.readText())
        manifest.getJSONObject("hashes").put(version, IhgOnnxCodec.sha256(broken))
        manifestFile.writeText(manifest.toString())

        val center = IhgNeuralCenter(root)
        val legacy = IhgConfig(id = "live-fail-closed", symbol = "BTCUSDT", paperMode = false)
        val pinned = center.enableLive(legacy, version, t0)
        val direction = center.directionFirst(pinned, neuralMarket(pinned, t0), t0)
        assertTrue(direction.failClosed)
        assertNull(direction.primary)
        val decision = ihg2TestDecision(IhgLegSide.LONG, t0, 99.0,
            regime = Ihg2Regime.RANGE, riskQty = 1.0, targetPrice = 103.0)
        val ladder = Ihg2Cmd.SetLadder(IhgLegSide.LONG, listOf(decision), "тест")
        val exit = Ihg2Cmd.SetExitMode(IhgLegSide.LONG, true, "safety exit")
        val dose = Ihg2Cmd.ApplyDose(IhgLegSide.LONG, "risk add")
        val result = center.orchestrate(pinned, neuralMarket(pinned, t0),
            listOf(ladder, exit, dose), t0)
        assertTrue(result.filterIsInstance<Ihg2Cmd.SetLadder>().single().decisions.isEmpty())
        assertEquals(exit, result.filterIsInstance<Ihg2Cmd.SetExitMode>().single())
        assertTrue(result.filterIsInstance<Ihg2Cmd.ApplyDose>().isEmpty())
        val ledger = center.exportJsonl(pinned.id, pinned.symbol)
        assertTrue(ledger.contains(IhgLedgerTypes.NN_INFERENCE_FAILED))
        assertFalse(ledger.contains("JVM_SIM_FALLBACK"))
        assertFalse(center.uiState(pinned).lastError.isBlank())
    }

    @Test
    fun `LIVE закрытие кампании не создаёт dataset и не запускает обучение`() {
        val root = Files.createTempDirectory("ihg-live-no-learning").toFile()
        val version = "live-no-learning"
        saveValidatedModel(root, version)
        val center = IhgNeuralCenter(root)
        val legacy = IhgConfig(id = "live-observe-only", symbol = "BTCUSDT", paperMode = false)
        val config = center.enableLive(legacy, version, t0)
        val decision = ihg2TestDecision(IhgLegSide.LONG, t0, 99.0,
            regime = Ihg2Regime.RANGE, riskQty = 1.0, targetPrice = 103.0)
        val commands = center.orchestrate(config, neuralMarket(config, t0), listOf(
            Ihg2Cmd.SetLadder(IhgLegSide.LONG, listOf(decision), "тест")), t0)
        val approved = commands.filterIsInstance<Ihg2Cmd.SetLadder>()
            .flatMap { it.decisions }.single()
        val leg = Ihg2Leg(id = 1L, side = IhgLegSide.LONG, status = Ihg2LegStatus.FILLED,
            limitPrice = approved.limitPrice, qty = approved.riskQty, fillPrice = approved.limitPrice,
            placedMs = t0, filledMs = t0 + 1_000L, orderId = "live-order", execId = "live-exec",
            decisionId = approved.decisionId, setup = approved.setup, trigger = approved.trigger,
            invalidation = approved.invalidation, target = approved.target,
            expiresAtMs = approved.expiresAtMs, riskQty = approved.riskQty)
        val open = neuralMarket(config, t0).copy(legs = listOf(leg), qtyL = leg.qty,
            campaign = Ihg2CampaignState(campaignId = 7L, campaignSeq = 7L,
                campaignStartMs = t0, lastPriceMs = t0 + 1_000L))
        center.observeState(config, open, t0 + 1_000L)
        val cycle = Ihg2CycleRecord(side = IhgLegSide.LONG, cycleId = 1L, openMs = t0,
            closeMs = t0 + 2_000L, legs = 1, gross = 2.0, fees = 0.2, funding = 0.0,
            net = 1.8, maxFloatMinus = -0.1, recordId = "live-cycle-1", exitReason = "TP")
        val closed = open.copy(legs = emptyList(), qtyL = 0.0, cycles = listOf(cycle),
            campaign = open.campaign.copy(campaignId = 0L, lastCampaignNet = cycle.net,
                lastPriceMs = t0 + 2_000L))
        center.observeState(config, closed, t0 + 2_000L)
        center.observeState(config, closed, t0 + 3_000L)
        assertEquals(0, center.uiState(config).samples)
        assertFalse(center.uiState(config).training)
        val types = ledgerEvents(center, config).map { it.getString("type") }
        assertTrue(IhgLedgerTypes.CAMPAIGN_CLOSED in types)
        assertFalse(IhgLedgerTypes.LEARNING_SAMPLE_ADDED in types)
        assertFalse(IhgLedgerTypes.TRAINING_STARTED in types)
    }

    @Test
    fun `TCN управляет dose а cold start не увеличивает риск`() {
        val validatedRoot = Files.createTempDirectory("ihg-dose-validated").toFile()
        val version = "sim-dose-validated"
        saveValidatedModel(validatedRoot, version)
        IhgModelRegistry(validatedRoot).promoteSim(version)
        val validatedCenter = IhgNeuralCenter(validatedRoot)
        val validatedConfig = IhgConfig(id = "sim-dose-ok", symbol = "BTCUSDT", paperMode = true)
        val coldRoot = Files.createTempDirectory("ihg-dose-cold").toFile()
        val coldCenter = IhgNeuralCenter(coldRoot)
        val coldConfig = IhgConfig(id = "sim-dose-cold", symbol = "BTCUSDT", paperMode = true)

        fun openState(config: IhgConfig): Ihg2State {
            val leg = Ihg2Leg(id = 1L, side = IhgLegSide.LONG, status = Ihg2LegStatus.FILLED,
                limitPrice = 99.0, qty = 1.0, fillPrice = 99.0, placedMs = t0 - 10_000L,
                filledMs = t0 - 9_000L, decisionId = "OPEN-${config.id}", setup = "BOS_RETEST",
                trigger = "MICRO_BOS", riskQty = 1.0)
            return neuralMarket(config, t0).copy(legs = listOf(leg), qtyL = 1.0, avgL = 99.0,
                campaign = Ihg2CampaignState(campaignId = 1L, campaignStartMs = t0 - 10_000L,
                    lastPriceMs = t0))
        }
        fun proposals() = listOf(Ihg2Cmd.ApplyDose(IhgLegSide.LONG, "dose test"))

        val approved = validatedCenter.orchestrate(validatedConfig, openState(validatedConfig),
            proposals(), t0)
        assertEquals(1, approved.filterIsInstance<Ihg2Cmd.ApplyDose>().size)
        val approvedLedger = validatedCenter.exportJsonl(validatedConfig.id, validatedConfig.symbol)
        assertTrue(approvedLedger.contains("\"command\":\"APPLY_DOSE\""))

        val rejected = coldCenter.orchestrate(coldConfig, openState(coldConfig), proposals(), t0)
        assertTrue(rejected.filterIsInstance<Ihg2Cmd.ApplyDose>().isEmpty())
        val rejectedLedger = coldCenter.exportJsonl(coldConfig.id, coldConfig.symbol)
        assertTrue(rejectedLedger.contains("COLD_START"))
        assertTrue(rejectedLedger.contains("\"verdict\":\"REJECTED\""))
    }

    @Test
    fun `TCN включает режим выхода только после трёх неблагоприятных тактов`() {
        val root = Files.createTempDirectory("ihg-neural-exit").toFile()
        val version = "sim-exit-validated"
        val model = saveValidatedModel(root, version)
        model.weights.bo[0] = -3.0f
        model.weights.bo[4] = -1.0f
        model.weights.bo[8] = 3.0f
        IhgModelRegistry(root).save(model)
        IhgModelRegistry(root).promoteSim(version)
        val center = IhgNeuralCenter(root)
        val config = IhgConfig(id = "sim-neural-exit", symbol = "BTCUSDT", paperMode = true)
        val leg = Ihg2Leg(id = 1L, side = IhgLegSide.LONG, status = Ihg2LegStatus.FILLED,
            limitPrice = 99.0, qty = 1.0, fillPrice = 99.0, placedMs = t0 - 10_000L,
            filledMs = t0 - 9_000L, decisionId = "OPEN-EXIT", setup = "BOS_RETEST",
            trigger = "MICRO_BOS", riskQty = 1.0)
        val open = neuralMarket(config, t0).copy(legs = listOf(leg), qtyL = 1.0, avgL = 99.0,
            campaign = Ihg2CampaignState(campaignId = 1L, campaignStartMs = t0 - 10_000L,
                lastPriceMs = t0))
        val first = center.orchestrate(config, open, emptyList(), t0)
        val second = center.orchestrate(config, open, emptyList(), t0 + 5_000L)
        val third = center.orchestrate(config, open, emptyList(), t0 + 10_000L)
        assertTrue(first.filterIsInstance<Ihg2Cmd.SetExitMode>().isEmpty())
        assertTrue(second.filterIsInstance<Ihg2Cmd.SetExitMode>().isEmpty())
        val exit = third.filterIsInstance<Ihg2Cmd.SetExitMode>().single()
        assertEquals(IhgLegSide.LONG, exit.side)
        assertTrue(exit.on)
        assertTrue(center.exportJsonl(config.id, config.symbol).contains("EXIT_MODE"))
    }

    @Test
    fun `partial fill не становится NOFILL и не дублирует события после restart`() {
        val root = Files.createTempDirectory("ihg-partial-restart").toFile()
        val config = IhgConfig(id = "sim-partial", symbol = "BTCUSDT", paperMode = true)
        val center = IhgNeuralCenter(root)
        val decision = ihg2TestDecision(IhgLegSide.LONG, t0, 99.0,
            regime = Ihg2Regime.RANGE, riskQty = 1.0, ttlMs = 1_000L, targetPrice = 103.0)
        val commands = center.orchestrate(config, neuralMarket(config, t0), listOf(
            Ihg2Cmd.SetLadder(IhgLegSide.LONG, listOf(decision), "тест")), t0)
        val approved = commands.filterIsInstance<Ihg2Cmd.SetLadder>()
            .flatMap { it.decisions }.single()
        val partialLeg = Ihg2Leg(id = 1L, side = IhgLegSide.LONG, status = Ihg2LegStatus.PLACED,
            limitPrice = approved.limitPrice, qty = approved.riskQty / 2.0,
            fillPrice = approved.limitPrice, placedMs = t0, orderId = "sim-order",
            execId = "partial-exec-1", decisionId = approved.decisionId, setup = approved.setup,
            trigger = approved.trigger, invalidation = approved.invalidation, target = approved.target,
            expiresAtMs = approved.expiresAtMs, riskQty = approved.riskQty)
        val partial = neuralMarket(config, t0).copy(legs = listOf(partialLeg), qtyL = partialLeg.qty,
            campaign = Ihg2CampaignState(campaignId = 9L, campaignSeq = 9L,
                campaignStartMs = t0, lastPriceMs = t0 + 500L))
        center.observeState(config, partial, t0 + 500L)
        center.observeState(config, partial, t0 + 2_000L)
        assertEquals(0, center.uiState(config).samples)

        val recovered = IhgNeuralCenter(root)
        recovered.observeState(config, partial, t0 + 3_000L)
        assertEquals(0, recovered.uiState(config).samples)
        val filledLeg = partialLeg.copy(status = Ihg2LegStatus.FILLED, qty = approved.riskQty,
            filledMs = t0 + 4_000L, execId = "partial-exec-2")
        val filled = partial.copy(legs = listOf(filledLeg), qtyL = filledLeg.qty,
            campaign = partial.campaign.copy(lastPriceMs = t0 + 4_000L))
        recovered.observeState(config, filled, t0 + 4_000L)
        val cycle = Ihg2CycleRecord(side = IhgLegSide.LONG, cycleId = 1L, openMs = t0,
            closeMs = t0 + 5_000L, legs = 1, gross = 1.0, fees = 0.25, funding = 0.0,
            net = 0.75, maxFloatMinus = -0.2, recordId = "partial-cycle-1", exitReason = "TP")
        val closed = filled.copy(legs = emptyList(), qtyL = 0.0, cycles = listOf(cycle),
            campaign = filled.campaign.copy(campaignId = 0L, lastCampaignNet = cycle.net,
                lastPriceMs = t0 + 5_000L))
        recovered.observeState(config, closed, t0 + 5_000L)
        recovered.observeState(config, closed, t0 + 6_000L)
        assertEquals(1, recovered.uiState(config).samples)
        val restoredAgain = IhgNeuralCenter(root)
        restoredAgain.observeState(config, closed, t0 + 7_000L)
        assertEquals(1, restoredAgain.uiState(config).samples)
        val rows = IhgDatasetStore(File(root, "dataset.jsonl")).all()
        assertEquals(1, rows.size)
        assertEquals(0.75, rows.single().netLabel ?: 0.0, 1e-9)
        val types = ledgerEvents(restoredAgain, config).map { it.getString("type") }
        assertEquals(1, types.count { it == IhgLedgerTypes.ORDER })
        assertEquals(1, types.count { it == IhgLedgerTypes.PARTIAL_FILL })
        assertEquals(1, types.count { it == IhgLedgerTypes.FILLED })
        assertEquals(1, types.count { it == IhgLedgerTypes.LEARNING_SAMPLE_ADDED })
        assertFalse(types.contains(IhgLedgerTypes.NN_INFERENCE_FAILED))
    }


    @Test
    fun `restart восстанавливает approved riskQty campaign lineage и веса samples`() {
        val root = Files.createTempDirectory("ihg-restart-weights").toFile()
        val config = IhgConfig(id = "sim-restart-weights", symbol = "BTCUSDT", paperMode = true)
        val center = IhgNeuralCenter(root)
        val market = neuralMarket(config, t0).copy(brainLegMulL = 1.0, brainLegMulS = 0.5)
        val longCandidate = ihg2TestDecision(IhgLegSide.LONG, t0, 99.0,
            regime = Ihg2Regime.RANGE, riskQty = 1.0, targetPrice = 103.0)
        val shortCandidate = ihg2TestDecision(IhgLegSide.SHORT, t0, 101.0,
            regime = Ihg2Regime.RANGE, riskQty = 1.0, targetPrice = 97.0)
        val commands = center.orchestrate(config, market, listOf(
            Ihg2Cmd.SetLadder(IhgLegSide.LONG, listOf(longCandidate), "тест"),
            Ihg2Cmd.SetLadder(IhgLegSide.SHORT, listOf(shortCandidate), "тест")), t0)
        val approved = commands.filterIsInstance<Ihg2Cmd.SetLadder>().flatMap { it.decisions }
        val long = approved.single { it.side == IhgLegSide.LONG }
        val short = approved.single { it.side == IhgLegSide.SHORT }
        assertEquals(0.25, long.riskQty, 1e-9)
        assertEquals(0.5, short.riskQty, 1e-9)

        fun filledLeg(id: Long, d: com.cryptobot.app.engine.Ihg2EntryDecision) = Ihg2Leg(
            id = id, side = d.side, status = Ihg2LegStatus.FILLED,
            limitPrice = d.limitPrice, qty = d.riskQty, fillPrice = d.limitPrice,
            placedMs = t0, filledMs = t0 + 1_000L, orderId = "order-$id",
            execId = "exec-$id", decisionId = d.decisionId, setup = d.setup,
            trigger = d.trigger, invalidation = d.invalidation, target = d.target,
            expiresAtMs = d.expiresAtMs, riskQty = d.riskQty)
        val open = market.copy(legs = listOf(filledLeg(1L, long), filledLeg(2L, short)),
            qtyL = long.riskQty, qtyS = short.riskQty,
            campaign = Ihg2CampaignState(campaignId = 12L, campaignSeq = 12L,
                campaignStartMs = t0, lastPriceMs = t0 + 1_000L))
        center.observeState(config, open, t0 + 1_000L)
        val orderFeatures = ledgerEvents(center, config)
            .filter { it.getString("type") == IhgLedgerTypes.ORDER }
            .associate { it.getString("decisionId") to it.getString("featureSnapshotId") }

        val cycles = listOf(
            Ihg2CycleRecord(side = IhgLegSide.LONG, cycleId = 1L, openMs = t0,
                closeMs = t0 + 2_000L, legs = 1, gross = 5.0, fees = 0.5, funding = 0.0,
                net = 4.5, maxFloatMinus = -0.2, recordId = "weight-cycle-long", exitReason = "TP"),
            Ihg2CycleRecord(side = IhgLegSide.SHORT, cycleId = 2L, openMs = t0,
                closeMs = t0 + 2_000L, legs = 1, gross = 5.0, fees = 0.5, funding = 0.0,
                net = 4.5, maxFloatMinus = -0.2, recordId = "weight-cycle-short", exitReason = "TP"))
        val closed = open.copy(legs = emptyList(), qtyL = 0.0, qtyS = 0.0, cycles = cycles,
            campaign = open.campaign.copy(campaignId = 0L, lastCampaignNet = 9.0,
                lastPriceMs = t0 + 2_000L))
        val recovered = IhgNeuralCenter(root)
        recovered.observeState(config, closed, t0 + 2_000L)

        val rows = IhgDatasetStore(File(root, "dataset.jsonl")).all()
            .filter { it.netLabel != null }.associateBy { it.decisionId }
        assertEquals(2, rows.size)
        assertEquals(1.0 / 3.0, rows.getValue(long.decisionId).weight, 1e-9)
        assertEquals(2.0 / 3.0, rows.getValue(short.decisionId).weight, 1e-9)
        assertEquals(3.0, rows.getValue(long.decisionId).netLabel ?: 0.0, 1e-9)
        assertEquals(6.0, rows.getValue(short.decisionId).netLabel ?: 0.0, 1e-9)
        assertEquals(orderFeatures.getValue(long.decisionId), rows.getValue(long.decisionId).feature.id)
        assertEquals(orderFeatures.getValue(short.decisionId), rows.getValue(short.decisionId).feature.id)
        val campaignKey = "${config.id}:Campaign:12"
        val events = ledgerEvents(recovered, config)
        assertEquals(2, events.count { it.getString("type") == IhgLedgerTypes.EXIT })
        events.filter { it.getString("type") == IhgLedgerTypes.EXIT }.forEach {
            assertEquals(campaignKey, it.getString("campaignId"))
        }
        val close = events.single { it.getString("type") == IhgLedgerTypes.CAMPAIGN_CLOSED }
        assertEquals(campaignKey, close.getString("campaignId"))
        assertEquals(2, close.getJSONObject("payload").getInt("samples"))

        val restoredAgain = IhgNeuralCenter(root)
        restoredAgain.observeState(config, closed, t0 + 3_000L)
        assertEquals(2, restoredAgain.uiState(config).samples)
        assertEquals(2, IhgDatasetStore(File(root, "dataset.jsonl")).all().count { it.netLabel != null })
        assertEquals(1, ledgerEvents(restoredAgain, config).count {
            it.getString("type") == IhgLedgerTypes.CAMPAIGN_CLOSED })
    }

    @Test
    fun `EntryCore WAIT журналируется по обеим сторонам включая LIVE bypass`() {
        val root = Files.createTempDirectory("ihg-entry-waits").toFile()
        val center = IhgNeuralCenter(root)
        val sim = IhgConfig(id = "sim-entry-waits", symbol = "BTCUSDT", paperMode = true)
        val simProposed = listOf(
            Ihg2Cmd.SetLadder(IhgLegSide.LONG, emptyList(), "LONG WAIT: нет сетапа"),
            Ihg2Cmd.SetLadder(IhgLegSide.SHORT, emptyList(), "SHORT WAIT: нет сетапа"))
        center.orchestrate(sim, neuralMarket(sim, t0), simProposed, t0)
        center.orchestrate(sim, neuralMarket(sim, t0 + 1_000L), simProposed, t0 + 1_000L)
        val simWaits = ledgerEvents(center, sim).filter {
            it.getString("type") == IhgLedgerTypes.DECISION &&
                it.getJSONObject("payload").optString("stage") == "ENTRY_CORE"
        }
        assertEquals(2, simWaits.size)
        assertEquals(setOf("LONG", "SHORT"), simWaits.map {
            it.getJSONObject("payload").getString("side")
        }.toSet())
        assertTrue(simWaits.all { it.getJSONObject("payload").getString("verdict") == "WAIT" })

        val live = IhgConfig(id = "live-entry-waits", symbol = "BTCUSDT", paperMode = false)
        val liveProposed = listOf(
            Ihg2Cmd.SetLadder(IhgLegSide.LONG, emptyList(), "LONG LIVE WAIT"),
            Ihg2Cmd.SetLadder(IhgLegSide.SHORT, emptyList(), "SHORT LIVE WAIT"))
        assertEquals(liveProposed, center.orchestrate(live, neuralMarket(live, t0), liveProposed, t0))
        val liveWaits = ledgerEvents(center, live).filter {
            it.getString("type") == IhgLedgerTypes.DECISION &&
                it.getJSONObject("payload").optString("stage") == "ENTRY_CORE"
        }
        assertEquals(2, liveWaits.size)
        assertEquals(setOf("LONG", "SHORT"), liveWaits.map {
            it.getJSONObject("payload").getString("side")
        }.toSet())
    }

    @Test
    fun `direction shadow не проходит пороги реальных кампаний и символов`() {
        val rows = (0 until 30).map { i ->
            val side = if (i % 2 == 0) IhgLegSide.LONG else IhgLegSide.SHORT
            val base = sample("shadow-threshold-$i", "DIRECTION:threshold-${i / 2}",
                if (i % 4 < 2) "BTCUSDT" else "ETHUSDT",
                t0 + i * 1_000L, t0 + i * 1_000L + 500L, if (i % 3 == 0) -0.2 else 0.3)
            base.copy(side = side, setup = IHG_DIRECTION_SHADOW, weight = 0.20,
                feature = base.feature.copy(side = side))
        }
        val error = assertThrows(IllegalArgumentException::class.java) {
            IhgTcnTrainer.train(rows, IhgTrainingConfig(epochs = 1))
        }
        assertTrue(error.message.orEmpty().contains("closed campaigns"))
    }

    @Test
    fun `LONG и SHORT одной direction группы не разделяются временным split`() {
        val rows = mutableListOf<IhgLearningSample>()
        for (c in 0 until 12) {
            val close = t0 + c * 240_000L
            val symbol = if (c % 2 == 0) "BTCUSDT" else "ETHUSDT"
            rows += sample("real-$c", "campaign-$c", symbol, close - 120_000L, close,
                if (c % 3 == 0) -0.5 else 0.8)
            val shadowClose = close + 60_000L
            val campaign = "DIRECTION:shared-$c"
            val long = sample("shadow-long-$c", campaign, symbol,
                shadowClose - 120_000L, shadowClose, if (c % 2 == 0) 0.4 else -0.4)
            rows += long.copy(setup = IHG_DIRECTION_SHADOW, weight = 0.20)
            val short = sample("shadow-short-$c", campaign, symbol,
                shadowClose - 120_000L, shadowClose, if (c % 2 == 0) -0.2 else 0.3)
            rows += short.copy(side = IhgLegSide.SHORT, setup = IHG_DIRECTION_SHADOW,
                weight = 0.20, feature = short.feature.copy(side = IhgLegSide.SHORT))
        }
        val result = IhgTcnTrainer.train(rows,
            IhgTrainingConfig(minSamples = 30, minCampaigns = 8, minSymbols = 2, epochs = 1))
        val shadowRows = (result.trainData + result.calibrationData + result.validationData)
            .filter { it.setup == IHG_DIRECTION_SHADOW }
        assertTrue(shadowRows.isNotEmpty())
        shadowRows.groupBy { it.campaignKey }.forEach { (campaign, pair) ->
            assertEquals("группа $campaign разорвана или неполна", 2, pair.size)
            assertEquals(setOf(IhgLegSide.LONG, IhgLegSide.SHORT), pair.map { it.side }.toSet())
        }
    }

    @Test
    fun `legacy 10-output модель даёт direction до EntryCore и сохраняет JVM ONNX parity`() {
        val root = Files.createTempDirectory("ihg-direction-parity").toFile()
        val version = "legacy-10-output-validated"
        val model = saveValidatedModel(root, version)
        IhgModelRegistry(root).promoteSim(version)
        val legacyJson = JSONObject(model.meta.toJson().toString()).apply { remove("schema") }
        assertEquals(IhgNeuralSpec.SCHEMA, IhgModelMeta.fromJson(legacyJson).schema)
        assertEquals(IhgNeuralSpec.OUTPUTS, model.weights.bo.size)
        assertEquals(IhgNeuralSpec.SCHEMA, IhgModelRegistry(root).load(version).meta.schema)

        val center = IhgNeuralCenter(root)
        val config = IhgConfig(id = "sim-direction-parity", symbol = "BTCUSDT", paperMode = true)
        val guidance = center.directionFirst(config, neuralMarket(config, t0), t0)
        assertFalse(guidance.failClosed)
        assertNotNull(guidance.primary)
        assertNotNull(guidance.long)
        assertNotNull(guidance.short)
        assertEquals("ONNX", guidance.long?.engine)
        assertEquals("ONNX", guidance.short?.engine)

        val events = ledgerEvents(center, config)
        val features = events.filter {
            it.getString("type") == IhgLedgerTypes.FEATURES &&
                it.getJSONObject("payload").optString("purpose") == "DIRECTION"
        }
        assertEquals(2, features.size)
        assertEquals(setOf("LONG", "SHORT"), features.map {
            it.getJSONObject("payload").getString("side")
        }.toSet())
        features.forEach { event ->
            val payload = event.getJSONObject("payload")
            val snapshot = IhgFeatureSnapshot.fromJson(payload.getJSONObject("feature"))
            val expected = IhgTcnForward.output(snapshot, model.weights)
            val actual = if (snapshot.side == IhgLegSide.LONG) guidance.long!! else guidance.short!!
            assertEquals(expected.pNetPositive, actual.pNetPositive, 1e-9)
            assertEquals(expected.expectedNet, actual.expectedNet, 1e-9)
            assertEquals(expected.pFill, actual.pFill, 1e-9)
            assertEquals(expected.pAdverseSelection, actual.adverseSelection, 1e-9)
        }
        assertEquals(2, events.count {
            it.getString("type") == IhgLedgerTypes.MODEL_OUTPUT &&
                it.getJSONObject("payload").optString("purpose") == "DIRECTION"
        })
        assertEquals(2, events.count {
            it.getString("type") == IhgLedgerTypes.DECISION &&
                it.getJSONObject("payload").optString("purpose") == "DIRECTION"
        })
    }

    @Test
    fun `direction shadow размечается после горизонта с издержками и без дублей restart`() {
        val root = Files.createTempDirectory("ihg-direction-outcomes").toFile()
        val version = "sim-direction-outcomes"
        saveValidatedModel(root, version)
        IhgModelRegistry(root).promoteSim(version)
        val config = IhgConfig(id = "sim-direction-outcomes", symbol = "BTCUSDT", paperMode = true)
        val center = IhgNeuralCenter(root)
        val initial = neuralMarket(config, t0).copy(
            campaign = Ihg2CampaignState(lastPriceMs = t0))
        center.directionFirst(config, initial, t0)
        center.directionFirst(config, initial.copy(
            campaign = initial.campaign.copy(lastPriceMs = t0 + 60_000L)), t0 + 60_000L)
        assertEquals(0, IhgDatasetStore(File(root, "dataset.jsonl")).all().size)

        // Restart до горизонта: pending track восстанавливается из FEATURES.
        val recovered = IhgNeuralCenter(root)
        val horizon = t0 + 15 * 60_000L
        val observed = neuralMarket(config, horizon).copy(lastPrice = 101.2,
            campaign = Ihg2CampaignState(lastPriceMs = horizon))
        recovered.directionFirst(config, observed, horizon)
        val rows = IhgDatasetStore(File(root, "dataset.jsonl")).all()
        assertEquals(2, rows.size)
        assertEquals(setOf(IhgLegSide.LONG, IhgLegSide.SHORT), rows.map { it.side }.toSet())
        assertEquals(1, rows.map { it.campaignKey }.distinct().size)
        assertTrue(rows.all { it.setup == IHG_DIRECTION_SHADOW && it.weight == 0.20 })
        assertTrue(rows.all { it.fillLabel == null })
        assertTrue(rows.all { it.closeMs == horizon })
        assertEquals(2, recovered.uiState(config).samples)
        assertEquals(0, recovered.uiState(config).campaigns)
        assertEquals(0, recovered.uiState(config).symbols)

        val events = ledgerEvents(recovered, config)
        rows.forEach { row ->
            val sampleEvent = events.single {
                it.getString("type") == IhgLedgerTypes.LEARNING_SAMPLE_ADDED &&
                    it.getJSONObject("payload").optString("sampleId") == row.sampleId
            }.getJSONObject("payload")
            val trackKey = sampleEvent.getString("trackKey")
            val featureEvent = events.single {
                it.getString("type") == IhgLedgerTypes.FEATURES &&
                    it.getJSONObject("payload").optString("trackKey") == trackKey &&
                    it.getJSONObject("payload").optString("side") == row.side.name
            }.getJSONObject("payload")
            val qty = featureEvent.getDouble("riskQty")
            val entry = sampleEvent.getDouble("entryPrice")
            val exit = sampleEvent.getDouble("exitPrice")
            val direction = if (row.side == IhgLegSide.LONG) 1.0 else -1.0
            val expectedCosts = qty * (entry + exit) *
                (IhgDoctrine.TAKER_FEE + Ihg2EntryCore.SLIPPAGE_FRAC)
            assertEquals(expectedCosts, sampleEvent.getDouble("costs"), 1e-9)
            assertEquals(direction * (exit - entry) * qty - expectedCosts,
                row.netLabel ?: 0.0, 1e-9)
        }

        // Повторный restart не создаёт вторую копию уже размеченной пары.
        val restoredAgain = IhgNeuralCenter(root)
        restoredAgain.directionFirst(config, observed, horizon)
        assertEquals(2, IhgDatasetStore(File(root, "dataset.jsonl")).all().size)
        assertEquals(2, restoredAgain.uiState(config).samples)
    }

    @Test
    fun `невыставленный отклонённый кандидат не становится NOFILL`() {
        val root = Files.createTempDirectory("ihg-unplaced-no-label").toFile()
        val version = "reject-fill"
        saveValidatedModel(root, version)
        val registry = IhgModelRegistry(root)
        val model = registry.load(version)
        model.weights.bo[7] = -3.0f
        registry.save(model)
        registry.promoteSim(version)
        val config = IhgConfig(id = "sim-unplaced", symbol = "BTCUSDT", paperMode = true)
        val center = IhgNeuralCenter(root)
        val decision = ihg2TestDecision(IhgLegSide.LONG, t0, 99.0,
            regime = Ihg2Regime.RANGE, riskQty = 1.0, ttlMs = 1_000L, targetPrice = 103.0)
        val rejected = center.orchestrate(config, neuralMarket(config, t0),
            listOf(Ihg2Cmd.SetLadder(IhgLegSide.LONG, listOf(decision), "тест")), t0)
        assertTrue(rejected.filterIsInstance<Ihg2Cmd.SetLadder>().single().decisions.isEmpty())
        center.orchestrate(config, neuralMarket(config, t0 + 2_000L), emptyList(), t0 + 2_000L)
        assertEquals(0, center.uiState(config).samples)
        assertTrue(IhgDatasetStore(File(root, "dataset.jsonl")).all().isEmpty())
    }

    @Test
    fun `legacy VALIDATED не блокирует SIM exploration и не проходит LIVE`() {
        val root = Files.createTempDirectory("ihg-legacy-execution").toFile()
        val version = "legacy-direction-only"
        saveValidatedModel(root, version)
        val registry = IhgModelRegistry(root)
        val loaded = registry.load(version)
        val legacy = loaded.copy(meta = loaded.meta.copy(executionValidated = false))
        registry.save(legacy)
        registry.promoteSim(version)
        val config = IhgConfig(id = "sim-legacy", symbol = "BTCUSDT", paperMode = true)
        val center = IhgNeuralCenter(root)
        val decision = ihg2TestDecision(IhgLegSide.LONG, t0, 99.0,
            regime = Ihg2Regime.RANGE, riskQty = 1.0, targetPrice = 103.0)
        val commands = center.orchestrate(config, neuralMarket(config, t0),
            listOf(Ihg2Cmd.SetLadder(IhgLegSide.LONG, listOf(decision), "тест")), t0)
        val approved = commands.filterIsInstance<Ihg2Cmd.SetLadder>().single().decisions.single()
        assertTrue(approved.exploration)
        assertFalse(center.uiState(config).executionValidated)
        assertEquals("DIRECTION_VALIDATED", center.uiState(config).status)
        assertTrue(center.uiState(config).availableVersions.contains(version))
        assertTrue(center.uiState(config).liveVersions.isEmpty())
        assertThrows(IllegalArgumentException::class.java) {
            center.enableLive(config.copy(paperMode = false), version, t0)
        }
    }

    @Test
    fun `миграция использует ORDER и FILLED как доказательства fill меток`() {
        val root = Files.createTempDirectory("ihg-label-migration").toFile()
        fun row(id: String, setup: String, fill: Double?) = sample(id, "NOFILL:$id", "BTCUSDT",
            t0, t0 + 1_000L, null, fill ?: 0.0).copy(
            sampleId = id, decisionId = id.removePrefix("FILL:bot:"), setup = setup,
            fillLabel = fill, feature = feature("feature-$id", ms = t0).copy(botId = "bot"))
        val rows = listOf(
            row("direction-legacy", IHG_DIRECTION_SHADOW, 1.0),
            row("FILL:bot:unplaced", Ihg2EntryCore.HEDGE_SETUP, 0.0),
            row("FILL:bot:placed", Ihg2EntryCore.HEDGE_SETUP, 0.0),
            row("FILL:bot:late", Ihg2EntryCore.HEDGE_SETUP, 0.0),
        )
        File(root, "dataset.jsonl").bufferedWriter().use { writer ->
            rows.forEach { writer.write(it.toJson().toString()); writer.newLine() }
        }
        val ledgerDir = File(root, "bots/bot/ledger").apply { mkdirs() }
        val events = listOf(
            IhgLedgerEvent("order-placed", "bot", "BTCUSDT", t0, IhgLedgerTypes.ORDER,
                decisionId = "placed"),
            IhgLedgerEvent("filled-late", "bot", "BTCUSDT", t0, IhgLedgerTypes.FILLED,
                decisionId = "late"),
        )
        File(ledgerDir, "bot.jsonl").bufferedWriter().use { writer ->
            events.forEach { writer.write(it.toJson().toString()); writer.newLine() }
        }
        IhgNeuralCenter(root)
        val migrated = IhgDatasetStore(File(root, "dataset.jsonl")).all().associateBy { it.sampleId }
        assertNull(migrated.getValue("direction-legacy").fillLabel)
        assertNull(migrated.getValue("FILL:bot:unplaced").fillLabel)
        assertEquals(0.0, migrated.getValue("FILL:bot:placed").fillLabel ?: -1.0, 1e-9)
        assertEquals(1.0, migrated.getValue("FILL:bot:late").fillLabel ?: 0.0, 1e-9)
        assertTrue(File(root, "dataset.pre-execution-migration.jsonl.bak").exists())
        assertTrue(File(root, "dataset.execution-migration.json").exists())
    }

    @Test
    fun `execution метрики требуют реальные HEDGE ордера и оба класса`() {
        val weights = IhgTcnWeights.cold(17L)
        val rows = listOf(
            sample("fill-long", "NOFILL:1", "BTCUSDT", t0, t0 + 1000, null, 1.0)
                .copy(setup = Ihg2EntryCore.HEDGE_SETUP),
            sample("fill-short", "NOFILL:2", "ETHUSDT", t0, t0 + 1000, null, 0.0)
                .copy(setup = Ihg2EntryCore.HEDGE_SETUP),
        )
        val metrics = IhgTcnTrainer.evaluate(weights, rows)
        assertEquals(2, metrics.fillSamples)
        assertEquals(1, metrics.fillPositive)
        assertEquals(1, metrics.fillNegative)
        assertEquals(2, metrics.fillSymbols)
        assertTrue(metrics.executionFinite(2))
        val shadow = IhgTcnTrainer.evaluate(weights,
            rows.map { it.copy(setup = IHG_DIRECTION_SHADOW) })
        assertEquals(0, shadow.fillSamples)
        assertFalse(shadow.executionFinite(1))
    }

    @Test
    fun `training snapshot ограничен и не разрывает кампании`() {
        val root = Files.createTempDirectory("ihg-training-window").toFile()
        val store = IhgDatasetStore(File(root, "dataset.jsonl"))
        for (campaign in 0 until 270) {
            for (part in 0 until 2) {
                store.appendOnce(sample("$campaign-$part", "campaign-$campaign",
                    if (campaign % 2 == 0) "BTCUSDT" else "ETHUSDT", t0,
                    t0 + campaign * 1_000L + part, 1.0))
            }
        }
        val snapshot = store.trainingSnapshot()
        val campaigns = snapshot.groupBy { it.campaignKey }
        assertEquals(256, campaigns.size)
        assertEquals(512, snapshot.size)
        assertTrue(campaigns.values.all { it.size == 2 })
        assertTrue("campaign-269" in campaigns)
        assertFalse("campaign-0" in campaigns)
        assertEquals(540, store.stats().samples)
        assertEquals(270, store.stats().campaigns)
    }

}
