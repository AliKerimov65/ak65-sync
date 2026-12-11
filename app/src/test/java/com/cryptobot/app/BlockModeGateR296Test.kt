package com.cryptobot.app

import com.cryptobot.app.engine.BlockModeGate
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R296 «РЕЖИМ БЛОКА: СИМУЛЯЦИЯ/LIVE».
 *
 * Матрица гейта: LIVE только при ПОЛНОМ наборе условий:
 * мастер ON + ключи + блок в списке + не «небезопасное хранение».
 * forceMode (тень) проверяется местом вызова: рождение со shadow
 * всегда PAPER до гейта (см. ScannerOrderEngine), поэтому здесь
 * дополнительно фиксируем контракт «гейт не отменяет тень».
 */
class BlockModeGateR296Test {

    @Test
    fun masterOff_neverLive() {
        assertFalse(
            BlockModeGate.liveAllowed(
                masterLive = false, hasKeys = true, insecureStorage = false,
                liveBlocks = setOf("B1", "B2", "B3", "B4"), block = "B1",
            ),
        )
    }

    @Test
    fun masterOn_blockNotInList_paper() {
        assertFalse(
            BlockModeGate.liveAllowed(
                masterLive = true, hasKeys = true, insecureStorage = false,
                liveBlocks = setOf("B1"), block = "B2",
            ),
        )
    }

    @Test
    fun masterOn_emptyList_nothingLive() {
        assertFalse(
            BlockModeGate.liveAllowed(
                masterLive = true, hasKeys = true, insecureStorage = false,
                liveBlocks = emptySet(), block = "B1",
            ),
        )
    }

    @Test
    fun fullSet_live() {
        assertTrue(
            BlockModeGate.liveAllowed(
                masterLive = true, hasKeys = true, insecureStorage = false,
                liveBlocks = setOf("B3"), block = "B3",
            ),
        )
    }

    @Test
    fun noKeys_neverLive() {
        assertFalse(
            BlockModeGate.liveAllowed(
                masterLive = true, hasKeys = false, insecureStorage = false,
                liveBlocks = setOf("B1"), block = "B1",
            ),
        )
    }

    @Test
    fun insecureStorage_neverLive() {
        assertFalse(
            BlockModeGate.liveAllowed(
                masterLive = true, hasKeys = true, insecureStorage = true,
                liveBlocks = setOf("B1"), block = "B1",
            ),
        )
    }

    @Test
    fun blockName_caseInsensitive() {
        assertTrue(
            BlockModeGate.liveAllowed(
                masterLive = true, hasKeys = true, insecureStorage = false,
                liveBlocks = setOf("B1"), block = "b1",
            ),
        )
    }

    @Test
    fun oneBlockLive_othersStayPaper() {
        val set = setOf("B2")
        fun live(b: String) = BlockModeGate.liveAllowed(
            masterLive = true, hasKeys = true, insecureStorage = false,
            liveBlocks = set, block = b,
        )
        assertFalse(live("B1"))
        assertTrue(live("B2"))
        assertFalse(live("B3"))
        assertFalse(live("B4"))
    }

    @Test
    fun shadowContract_forceModeBypassesGate() {
        // Контракт движка: теневое рождение (forceMode = PAPER) решает режим
        // ДО гейта, поэтому даже при полном наборе условий тень остаётся
        // симуляцией. Здесь фиксируем это на уровне договора: гейт может
        // вернуть true, но вызывающий код обязан применить forceMode первым.
        val gateSaysLive = BlockModeGate.liveAllowed(
            masterLive = true, hasKeys = true, insecureStorage = false,
            liveBlocks = setOf("B1"), block = "B1",
        )
        assertTrue(gateSaysLive)
        // forceMode=PAPER имеет приоритет: mode = forceMode ?: (gate ? REAL : PAPER)
        val forceMode: String? = "PAPER" // теневое рождение
        val finalMode = forceMode ?: if (gateSaysLive) "REAL" else "PAPER"
        assertTrue(finalMode == "PAPER")
    }
}
