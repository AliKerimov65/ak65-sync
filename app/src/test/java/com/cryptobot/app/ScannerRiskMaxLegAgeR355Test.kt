package com.cryptobot.app

import com.cryptobot.app.engine.ScannerRisk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Решение 1 архитектурного аудита 01.12.2026 (vc355, отмена доктрины
 * R200 «NONSTOP»/R110 приказом Ali 05.12.2026): у КАЖДОЙ ноги ОБЯЗАТЕЛЕН
 * максимальный срок жизни — жёсткий дедлайн возраста позиции от фила.
 *
 * Покрытие: политика maxLegAgeMs — потолки по блокам (Б1 сутки / Б2 6 ч /
 * Б3 12 ч / Б4 24 ч бэкстоп), неизвестный блок без дедлайна, фолбэк
 * раннер-бокса Б4 при выключенной настройке (300 мин > 0 — раннер НИКОГДА
 * не остаётся без дедлайна после TP1).
 */
class ScannerRiskMaxLegAgeR355Test {

    @Test
    fun b1_has_24h_cap() {
        assertEquals(24L * 60L * 60_000L, ScannerRisk.maxLegAgeMs("B1"))
    }

    @Test
    fun b2_has_6h_cap() {
        assertEquals(6L * 60L * 60_000L, ScannerRisk.maxLegAgeMs("B2"))
    }

    @Test
    fun b3_has_12h_cap() {
        assertEquals(12L * 60L * 60_000L, ScannerRisk.maxLegAgeMs("B3"))
    }

    @Test
    fun b4_backstop_never_zero() {
        // Б4 в норме живёт боксами R284/R288 (≈6.5 ч), 24 ч — только бэкстоп
        // на патологию (legacy-ордер без timeStopMs), но НЕ 0: ноль вернул бы
        // блок в отменённую доктрину «нога без дедлайна».
        assertEquals(24L * 60L * 60_000L, ScannerRisk.maxLegAgeMs("B4"))
        assertTrue(ScannerRisk.maxLegAgeMs("B4") > 6L * 60L * 60_000L)
    }

    @Test
    fun unknown_block_has_no_deadline() {
        assertEquals(0L, ScannerRisk.maxLegAgeMs("B9"))
        assertEquals(0L, ScannerRisk.maxLegAgeMs(""))
    }

    @Test
    fun b4_runner_box_fallback_positive() {
        // Решение 1: настройка routerB4RunnerBoxMin=0 больше не оставляет
        // раннер Б4 после TP1 без дедлайна — фолбэк обязан быть положительным.
        assertTrue(ScannerRisk.B4_RUNNER_BOX_FALLBACK_MIN > 0)
    }
}
