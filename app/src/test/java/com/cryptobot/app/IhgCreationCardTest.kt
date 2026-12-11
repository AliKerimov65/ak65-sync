package com.cryptobot.app

import com.cryptobot.app.engine.IhgConfig
import com.cryptobot.app.engine.IhgCreationDraft
import com.cryptobot.app.engine.ihgBuildCreationConfig
import com.cryptobot.app.engine.ihgConfigFromJson
import com.cryptobot.app.engine.ihgConfigToJson
import com.cryptobot.app.engine.ihgCreationConfigError
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IhgCreationCardTest {

    @Test
    fun `мастер создаёт только автоматический risk-cap без механических настроек`() {
        val cfg = ihgBuildCreationConfig(IhgCreationDraft(
            id = "newbot1", symbol = " btcusdt ", paperMode = false,
            paperEquityUsdt = 1200.0,
            legEquityPct = 1.25, leverage = 4, maxLeverage = 30,
            targetPnlUsdt = 25.0, targetAction = 1,
            stopLossOnStopPct = 2.4, stopLossOnStopAtrMult = 2.0,
        ))

        assertEquals("BTCUSDT", cfg.symbol)
        assertTrue(cfg.autoLegSizing)
        assertEquals(10.0, cfg.legMarginUsdt, 0.0) // дефолт, не настройка мастера
        assertEquals(1.25, cfg.legEquityPct, 0.0)
        assertEquals(4, cfg.leverage)
        assertEquals(0.0, cfg.budgetUsdt, 0.0)
        assertEquals(0, cfg.sideMode)
        assertEquals(25.0, cfg.targetPnlUsdt!!, 0.0)
        assertEquals(1, cfg.targetAction)
        assertEquals(2.4, cfg.stopLossOnStopPct, 0.0)
        assertEquals(2.0, cfg.stopLossOnStopAtrMult, 0.0)
    }

    @Test
    fun `создание заранее отклоняет номинал ниже минимума Bybit`() {
        val small = ihgBuildCreationConfig(IhgCreationDraft(
            id = "small", symbol = "BTCUSDT", paperEquityUsdt = 100.0,
            legEquityPct = 0.1, leverage = 5,
        ))
        val normal = small.copy(paperEquityUsdt = 1000.0, legEquityPct = 1.0)

        assertTrue(ihgCreationConfigError(small)!!.contains("5 USDT"))
        assertNull(ihgCreationConfigError(normal))
    }

    @Test
    fun `минимальный номинал LIVE проверяется по подтверждённому UTA`() {
        val cfg = ihgBuildCreationConfig(IhgCreationDraft(
            id = "live", symbol = "ETHUSDT", paperMode = false,
            legEquityPct = 0.1, leverage = 1,
        ))

        assertTrue(ihgCreationConfigError(cfg, liveEquityUsdt = 100.0)!!.contains("5 USDT"))
        assertNull(ihgCreationConfigError(cfg, liveEquityUsdt = 10000.0))
    }

    @Test
    fun `полный конфиг переживает JSON roundtrip без потери полей карточки`() {
        val original = IhgConfig(
            id = "round1", symbol = "SOLUSDT",
            leverage = 7, maxLeverage = 50,
            autoLegSizing = false,
            legEquityPct = 2.0, legMarginUsdt = 17.0, paperEquityUsdt = 2000.0,
            grossMarginPct = 31.0, symbolMarginPct = 18.0,
            dailyLossPct = 9.0,
            targetPnlUsdt = 44.0, paperMode = false,
            stopLossOnStopPct = 2.5, stopLossOnStopAtrMult = 2.0,
            budgetUsdt = 750.0, sideMode = 2, targetAction = 2,
            neuralLiveEnabled = true, neuralLiveModelVersion = "tcn-v9",
        )

        val restored = ihgConfigFromJson(ihgConfigToJson(original))

        assertEquals(original, restored)
        assertEquals(2, restored.sideMode)
        assertEquals(750.0, restored.budgetUsdt, 0.0)
        assertEquals(2.5, restored.stopLossOnStopPct, 0.0)
        assertEquals(2.0, restored.stopLossOnStopAtrMult, 0.0)
        assertTrue(restored.neuralLiveEnabled)
        assertEquals("tcn-v9", restored.neuralLiveModelVersion)
    }

    @Test
    fun `legacy снапшот получает прежние дефолты и безопасные новые поля`() {
        val restored = ihgConfigFromJson(JSONObject()
            .put("id", "legacy")
            .put("symbol", "BTCUSDT"))

        assertTrue(restored.autoLegSizing)
        assertEquals(1.5, restored.legEquityPct, 0.0)
        assertEquals(0, restored.sideMode)
        assertEquals(0.0, restored.budgetUsdt, 0.0)
        assertEquals(0.0, restored.stopLossOnStopPct, 0.0)
        assertEquals(0.0, restored.stopLossOnStopAtrMult, 0.0)
        assertTrue(restored.paperMode)
    }
}
