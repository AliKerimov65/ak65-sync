package com.cryptobot.app

import com.cryptobot.app.engine.IHG2_SNAPSHOT_SCHEMA_VERSION
import com.cryptobot.app.engine.Ihg2Leg
import com.cryptobot.app.engine.Ihg2LegStatus
import com.cryptobot.app.engine.Ihg2Regime
import com.cryptobot.app.engine.Ihg2State
import com.cryptobot.app.engine.IhgLegSide
import com.cryptobot.app.engine.ihg2StateFromJson
import com.cryptobot.app.engine.ihg2StateToJson
import com.cryptobot.app.ui.ihgHtfDirection
import com.cryptobot.app.ui.ihgLatestDecisionLeg
import com.cryptobot.app.ui.ihgRegimeRoute
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IhgCoinCardTest {

    @Test
    fun `график вызывается без якорей шага и позиции на чистом старте`() {
        val source = File("src/main/java/com/cryptobot/app/ui/BotsScreen.kt").readText()
        val call = "            IhgGridChart(state, config)"

        assertEquals(1, source.split(call).size - 1)
        assertFalse(source.contains(
            "if ((state.anchorL > 0 || state.anchorS > 0) && state.stepG > 0)"))
        assertTrue(source.contains("R343: график доступен с чистого старта"))
    }

    @Test
    fun `чистая карточка не выдумывает план и показывает точный WAIT после рестарта`() {
        val fresh = Ihg2State(id = "card",
            brainEntryWhyL = "цена не у подтверждённой границы; середина RANGE запрещена",
            brainEntryWhyS = "нет достоверного ATR по закрытым свечам",
        )

        assertNull(ihgLatestDecisionLeg(fresh, IhgLegSide.LONG))
        assertNull(ihgLatestDecisionLeg(fresh, IhgLegSide.SHORT))
        val restored = ihg2StateFromJson(ihg2StateToJson(fresh, nowMs = 1234L))!!
        assertEquals(fresh.brainEntryWhyL, restored.brainEntryWhyL)
        assertEquals(fresh.brainEntryWhyS, restored.brainEntryWhyS)
    }

    @Test
    fun `legacy снимок без версии жёстко отвергается а версионный даёт пустые WAIT`() {
        // R364: снимок без ключа "v" не читается вообще (чистый старт персиста).
        assertNull(ihg2StateFromJson(JSONObject()
            .put("id", "legacy")
            .put("start", 777L)
            .put("seq", 9L)
            .toString()))

        // снимок текущей версии читается: WAIT-поля пустые, остальное целое
        val restored = ihg2StateFromJson(JSONObject()
            .put("v", IHG2_SNAPSHOT_SCHEMA_VERSION)
            .put("id", "legacy")
            .put("start", 777L)
            .put("seq", 9L)
            .toString())!!

        assertEquals("", restored.brainEntryWhyL)
        assertEquals("", restored.brainEntryWhyS)
        assertEquals(777L, restored.startMs)
        assertEquals(9L, restored.seq)
    }

    @Test
    fun `панель выбирает последний реальный паспорт и игнорирует legacy лоты`() {
        val legacy = Ihg2Leg(id = 1, side = IhgLegSide.LONG, limitPrice = 99.0,
            qty = 2.0, placedMs = 900)
        val older = Ihg2Leg(id = 2, side = IhgLegSide.LONG, limitPrice = 100.0,
            qty = 1.0, placedMs = 1000, decisionId = "LONG-old", setup = "RANGE_LOW_RETEST")
        val newer = Ihg2Leg(id = 3, side = IhgLegSide.LONG, status = Ihg2LegStatus.FILLED,
            limitPrice = 101.0, fillPrice = 101.0, qty = 1.5, placedMs = 2000,
            decisionId = "LONG-new", setup = "TREND_PULLBACK", trigger = "RECLAIM",
            invalidation = 99.0, target = 105.0, expectedValueNet = 0.25)
        val otherSide = Ihg2Leg(id = 4, side = IhgLegSide.SHORT, limitPrice = 102.0,
            qty = 1.0, placedMs = 3000, decisionId = "SHORT-plan")
        val state = Ihg2State(id = "card",legs = listOf(legacy, newer, otherSide, older))

        assertEquals("LONG-new", ihgLatestDecisionLeg(state, IhgLegSide.LONG)!!.decisionId)
        assertEquals("SHORT-plan", ihgLatestDecisionLeg(state, IhgLegSide.SHORT)!!.decisionId)
        assertNull(ihgLatestDecisionLeg(Ihg2State(id = "card",legs = listOf(legacy)), IhgLegSide.LONG))
    }

    @Test
    fun `маршруты карточки соответствуют веткам Entry Core`() {
        assertTrue(ihgRegimeRoute(Ihg2Regime.TREND_UP.name).contains("ЛОНГ по откату"))
        assertTrue(ihgRegimeRoute(Ihg2Regime.TREND_UP.name).contains("окне разворота"))
        assertTrue(ihgRegimeRoute(Ihg2Regime.TREND_DOWN.name).contains("ШОРТ по откату"))
        assertTrue(ihgRegimeRoute(Ihg2Regime.RANGE.name).contains("середина диапазона запрещена"))
        assertTrue(ihgRegimeRoute(Ihg2Regime.UNCERTAIN.name).contains("только полный план"))
        assertTrue(ihgRegimeRoute(Ihg2Regime.FLAT.name).contains("самостоятельного сетапа нет"))
        assertEquals("вверх", ihgHtfDirection(1))
        assertEquals("вниз", ihgHtfDirection(-1))
        assertEquals("нейтрально", ihgHtfDirection(0))
    }

    @Test
    fun `устаревшие сеточные прогнозы и распространение настроек удалены из карточки`() {
        val source = File("src/main/java/com/cryptobot/app/ui/BotsScreen.kt").readText()

        assertFalse(source.contains("SideConveyorCard"))
        assertFalse(source.contains("Такие настройки — всем ботам"))
        assertFalse(source.contains("сетка ждёт цикла"))
        assertFalse(source.contains("сетка добывает"))
        assertTrue(source.contains("Engine независимо проверяет паспорт"))
        assertTrue(source.contains("Итоговый объём может"))
    }
}
