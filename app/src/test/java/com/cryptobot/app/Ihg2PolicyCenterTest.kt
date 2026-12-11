package com.cryptobot.app

import com.cryptobot.app.engine.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

/**
 * R365 «ОДИН POLICY» — единый центр политики контура IHG-2 (Этап 2, К1 аудита).
 * Контракт шва: команды Ihg2Cmd рождаются ТОЛЬКО в Ihg2PolicyCenter.decide;
 * порядок приоритетов ADVISORS → POLICY → ADVISOR-SCORING → GOVERNOR
 * зафиксирован спецификацией в шапке Ihg2PolicyCenter.
 */
class Ihg2PolicyCenterTest {
    private val t0 = 1_791_500_000_000L

    private fun centerFor(cfg: IhgConfig, root: java.io.File =
        Files.createTempDirectory("ihg-policy").toFile()): Ihg2PolicyCenter =
        Ihg2PolicyCenter(cfg.id, cfg.symbol, Ihg2Brain(cfg),
            IhgNeuralCenter(root))

    private fun market(cfg: IhgConfig, nowMs: Long): Ihg2State =
        ihg2RangeState(nowMs).copy(id = cfg.id, running = true, liveMode = !cfg.paperMode,
            equity0 = 1_000.0, mirrorEquity = 0.0, mirrorAvailable = 1_000.0,
            startMs = nowMs - 60_000L)

    @Test
    fun `decide - единый шов, детерминизм между двумя независимыми центрами`() {
        val cfg = IhgConfig(id = "sim-policy-det", symbol = "BTCUSDT", paperMode = true)
        val st = market(cfg, t0)
        val radar = IhgRadar(cfg.symbol) { }
        val c1 = centerFor(cfg)
        val c2 = centerFor(cfg)
        val out1 = c1.decide(cfg, st, null, radar, t0)
        val out2 = c2.decide(cfg, st, null, radar, t0)
        // Нет wall-clock и скрытого глобального состояния: одинаковый вход →
        // одинаковые команды у двух свежих центров (юнит-доктрина ядра).
        assertEquals(out1.toString(), out2.toString())
    }

    @Test
    fun `decide SIM привлекает TCN direction-советника, LIVE без допуска - нет`() {
        val simCfg = IhgConfig(id = "sim-policy-adv", symbol = "BTCUSDT", paperMode = true)
        val sim = centerFor(simCfg)
        sim.decide(simCfg, market(simCfg, t0), null, IhgRadar(simCfg.symbol) { },
            t0)
        // SIM: direction-канал вызван — shadow-пара FEATURES с purpose DIRECTION в ledger
        assertTrue(sim.exportNeuralLedger(jsonl = true).contains("\"purpose\":\"DIRECTION\""))

        val liveCfg = IhgConfig(id = "live-policy-adv", symbol = "ETHUSDT", paperMode = false)
        assertFalse(liveCfg.neuralLiveEnabled)
        val live = centerFor(liveCfg)
        live.decide(liveCfg, market(liveCfg, t0), null, IhgRadar(liveCfg.symbol) { },
            t0)
        // LIVE без ручного допуска: direction-советник НЕ привлекается (bypass)
        assertFalse(live.exportNeuralLedger(jsonl = true).contains("\"purpose\":\"DIRECTION\""))
    }

    @Test
    fun `консоль советника и персист мозга - через центр`() {
        val cfg = IhgConfig(id = "sim-policy-console", symbol = "BTCUSDT", paperMode = true)
        val c = centerFor(cfg)
        assertEquals("SIM ACTIVE", c.uiState(cfg).mode)
        // персист-делегация: экспорт → импорт в свежий центр → экспорт совпадает
        val json = c.exportJson()
        val restored = centerFor(cfg)
        restored.importJson(json)
        assertEquals(json, restored.exportJson())
    }

    @Test
    fun `protectiveScanTask - планирование без живого центра, stopped flat - null`() {
        val cfg = IhgConfig(id = "stopped-flat", symbol = "BTCUSDT", paperMode = true)
        val flat = ihg2RangeState(t0).copy(id = cfg.id)   // running=false, риска нет
        assertNull(Ihg2PolicyCenter.protectiveScanTask(cfg, flat, t0))

        // stopped с риском (выставленная нога) → защитное задание PROTECT
        val leg = Ihg2Leg(id = 1L, side = IhgLegSide.LONG, status = Ihg2LegStatus.PLACED,
            limitPrice = 99.0, qty = 1.0, placedMs = t0 - 60_000L, expiresAtMs = t0 + 60_000L)
        val risky = flat.copy(legs = listOf(leg))
        val spec = Ihg2PolicyCenter.protectiveScanTask(cfg, risky, t0)
        assertNotNull(spec)
        assertEquals(IhgScanMode.PROTECT, spec!!.mode)
    }
}
