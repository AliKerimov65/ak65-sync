package com.cryptobot.app.engine

/**
 * R91: ПРОФИЛИ БЛОКОВ — единая точка правды о независимых стратегиях Б1/Б2/Б3.
 *
 * Доктрина R91: стратегии блоков в корне расходятся и настраиваются на
 * взаимодополнение по текущему рынку, поэтому ВСЯ цепочка «сканер → риск-гейты
 * → расчёт SL/TP → исполнение → сопровождение» у каждого блока СВОЯ и не
 * зависит от соседних: стопы одного блока не ставят паузу другому, лимиты
 * позиций считаются внутри блока, лестница целей и правила выхода — свои.
 *
 * Здесь — только ЧИСТЫЕ данные и функции (без IO): профили используются
 * движком ордеров, автонаблюдением, риск-гейтами и юнит-тестами.
 */
object BlockProfiles {

    /** Профиль лестницы целей и сопровождения позиции блока. */
    data class LadderProfile(
        val block: String,
        val nameRu: String,
        /** Доли закрытия на TP1/TP2/TP3 (сумма = 1.0 для блоков с полной лестницей). */
        val tp1Frac: Double, val tp2Frac: Double, val tp3Frac: Double,
        /** R91: ступень TP3 — финальная цель ВСЕХ блоков, у которых она задана доктриной. */
        val hasTp3: Boolean,
        /** Перевод стопа в безубыток после исполнения TP1. */
        val beAfterTp1: Boolean,
        /** Минимальный ВЗВЕШЕННЫЙ R:R лестницы для авто-входа из автонаблюдения (R91;
         *  R134: для лимитных входов — по цене ЛИМИТА, для маркет-входов — по живой цене). */
        val minRrAuto: Double,
        /** Горизонт досягаемости целей, часов — база почасовой автокоррекции TP (R91). */
        val horizonHours: Double,
        /** Человекочитаемое правило трала/выхода остатка после последней фиксации. */
        val exitRuleRu: String,
    )

    /** Профиль независимых риск-гейтов блока (R91). */
    data class RiskGateProfile(
        val block: String,
        /** Дефолт лимита одновременных позиций (§8.2, регулируется настройкой). */
        val maxPositionsDef: Int,
        /** Дефолт кулдауна после стопа по символу, мин (свой у каждого блока). */
        val slCooldownMinDef: Int,
        /** Дефолт паузы после двух стопов подряд по символу, мин (свой у каждого блока). */
        val doubleLossCooldownMinDef: Int,
        // R93: дневной стоп блока (dailyStopR, −2R §8.2) УДАЛЁН. R284: суточный
        // лимит един для контура — DD-стоп дня −5% UTC и слоты K у маршрутизатора.
    )

    // ---------- Блок 1 «Антиманипуляция» ----------
    // R377 «Б1-ГЕОМЕТРИЯ»: возврат в диапазон после выноса ликвидности; вход —
    // ретест освобождённого уровня; цели — 1R (50%) и противоположный пул
    // (50%); горизонт сделки до 8 часов (feas 480 мин).
    val LADDER_B1 = LadderProfile(
        block = "B1", nameRu = "Блок 1 · Антиманипуляция",
        tp1Frac = B1Charter.TP1_FRAC, tp2Frac = B1Charter.TP2_FRAC, tp3Frac = B1Charter.TP3_FRAC,
        hasTp3 = false, beAfterTp1 = true,
        minRrAuto = B1Charter.RR_GEO_LADDER_MIN, // R377: санити-пол; экономический гейт — RR до пула ≥ RR_GEO_MIN в buildB1
        horizonHours = 8.0,
        exitRuleRu = "после TP1 (1R, 50%) — безубыток+комиссии; раннер 50% закрывается противоположным пулом (устав R377)",
    )

    // ---------- Блок 2 «Скальпер» ----------
    // Быстрый сетап S1/S2/S3: одна близкая цель (S2 — фикс 50% + раннер),
    // узкий тиковый стоп; горизонт — до часа (feas 60 мин).
    val LADDER_B2 = LadderProfile(
        block = "B2", nameRu = "Блок 2 · Скальпер",
        tp1Frac = 1.0, tp2Frac = 0.0, tp3Frac = 0.0,
        hasTp3 = false,                            // доктрина Б2 TP3 не задаёт — цель одна
        beAfterTp1 = true,                         // S2: остаток после фикса 50% → Б/У
        minRrAuto = 1.0,                           // вход в зоне ≈ плановому (при рождении ≥ 1.2, §7.4)
        horizonHours = 1.0,
        exitRuleRu = "S1 — трал после +0.3% дистанцией 0.15%; S2 — фикс 50% на TP, остаток Б/У + трал 0.3%; S3 — без трала",
    )

    // ---------- Блок 3 «Разворотный скальпер» ----------
    // Разворот после каскада ликвидаций: цели в R от риска; раннер 20% —
    // трал по пивотам ТФ; горизонт — ожидаемое удержание сигнала (≤ 8 ч).
    // R388: константы ступеней переехали сюда из удалённого TwoBlockEngine.
    const val B3_TP1_FRAC = 0.50
    const val B3_TP2_FRAC = 0.30
    const val B3_TP3_FRAC = 0.20             // раннер 20% — трал по пивотам ТФ
    const val B3_TP1_R = 1.5                 // TP1 = 1.5R нетто (50%, стоп → Б/У)
    val LADDER_B3 = LadderProfile(
        block = "B3", nameRu = "Блок 3 · Разворотный скальпер",
        tp1Frac = B3_TP1_FRAC, tp2Frac = B3_TP2_FRAC,
        tp3Frac = B3_TP3_FRAC,
        hasTp3 = true,                             // R91: TP3 — финал раннера (ориентир min(3.5R, 1.5×ожид. хода), R119)
        beAfterTp1 = true,                         // §2.5: после TP1 стоп → Б/У
        minRrAuto = B3_TP1_R,                      // 1.5R — норма ДОСТИЖИМОГО TP1 (R119: min(1.5R, ½ ожид. хода))
        horizonHours = 8.0,
        exitRuleRu = "после TP1 — безубыток; касание TP3 активирует скользящий стоп-ордер: следование за ценой, закрытие по лучшей цене (R95)",
    )

    // ---------- Блок 4 «Лимитник» (R284, замер R283) ----------
    // Вход лимитом ТОЧНО на уровне пула (98.7% сквозных исполнений); профиль
    // ДЕФ: 50%@0.6% + 50%@1.6%, горизонт — тайм-бокс 90 мин; стоп — закрытие
    // 5м за экстремумом свипа. Решения входа — у маршрутизатора (R284).
    val LADDER_B4 = LadderProfile(
        block = "B4", nameRu = "Блок 4 · Лимитник",
        tp1Frac = 0.5, tp2Frac = 0.5, tp3Frac = 0.0,
        hasTp3 = false, beAfterTp1 = false,
        minRrAuto = 0.0,                     // легаси R:R-гейт не применяется — решает маршрутизатор
        horizonHours = 1.5,
        exitRuleRu = "ДЕФ: TP1 50%@0.6% · TP2 50%@1.6% · тайм-бокс 90 мин; стоп = закрытие 5м за экстремумом свипа ×1.0005 (R284; профиль — в настройках блока)",
    )

    /** Лестница блока; неизвестный блок → профиль Б1 (консервативный). */
    fun ladder(block: String): LadderProfile = when (block) {
        "B2" -> LADDER_B2; "B3" -> LADDER_B3; "B4" -> LADDER_B4; else -> LADDER_B1
    }

    // ---------- Независимые риск-гейты (R91) ----------
    // Кулдауны — СВОИ у каждого блока: скальпер Б2 работает на быстрых
    // сетапах и остывает быстрее; Б1/Б3 — позиционные, паузы длиннее.
    val GATES_B1 = RiskGateProfile(
        block = "B1", maxPositionsDef = ScannerRisk.B1_MAX_POSITIONS,
        slCooldownMinDef = 30, doubleLossCooldownMinDef = 120,
    )
    val GATES_B2 = RiskGateProfile(
        block = "B2", maxPositionsDef = ScannerRisk.B2_MAX_POSITIONS,
        slCooldownMinDef = 10, doubleLossCooldownMinDef = 60,
    )
    val GATES_B3 = RiskGateProfile(
        block = "B3", maxPositionsDef = ScannerRisk.B3_MAX_POSITIONS,
        slCooldownMinDef = 30, doubleLossCooldownMinDef = 120,
    )

    // R284: у Б4 лимит контура (K слотов) вместо легаси лимита позиций;
    // кулдауны не применяются — просевшие ячейки уходят в карантин маршрутизатора.
    val GATES_B4 = RiskGateProfile(
        block = "B4", maxPositionsDef = 10,
        slCooldownMinDef = 0, doubleLossCooldownMinDef = 0,
    )

    /** Риск-гейты блока; неизвестный блок → профиль Б1. */
    fun gates(block: String): RiskGateProfile = when (block) {
        "B2" -> GATES_B2; "B3" -> GATES_B3; "B4" -> GATES_B4; else -> GATES_B1
    }

    /** Минимальный живой R:R до TP1 для авто-входа из автонаблюдения (R91). */
    fun minRrAuto(block: String): Double = ladder(block).minRrAuto
}
