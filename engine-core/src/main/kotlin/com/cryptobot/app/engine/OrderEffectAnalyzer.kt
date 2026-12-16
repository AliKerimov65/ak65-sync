package com.cryptobot.app.engine

import com.cryptobot.app.data.ScannerOrder
import com.cryptobot.app.data.ScannerOrderMode
import com.cryptobot.app.data.ScannerOrderStatus
import kotlin.math.abs

/**
 * R28→R76: движок анализа эффективности ордеров сканера — аудит жизненного
 * цикла каждого ордера (от открытия до закрытия) на предмет сбоев и верности
 * ТЕКУЩЕГО алгоритма блоков (R86: три блока): лестница Блока 1 — устав R377
 * (TP1 1R 50% → стоп в БЕЗУБЫТОК+комиссии → TP2 пул 50%, TP3 упразднён), сетапы
 * Блока 2 (S1/S2/S3: узкий стоп, фикс по сетапу, раннер S2) и Блока 3
 * (R1/R2/R3: OTE-вход 50% ноги разворота, R135). R208: у Б1 биржевая
 * стоп-страховка возвращена (1.3× за модельным SL); у Б2/Б3 R117 жив —
 * стоп один, модельный.
 *
 * R76: тайм-стопы удалены из движка — коды A3/A4 (PAST_FIRST/SECOND_DEADLINE),
 * C3/C4 (TIME_STOP_TRAP/NEAR_SL), C5 (DEADLINE_MATH) и C11 (PROBE_THEN_SL)
 * сняты с дежурства вместе со счётчиками Summary (escapeClosed,
 * probesRejected, probeThenLossCount); исторические ордера со статусом
 * CLOSED_TIME по-прежнему разбираются в общих счётчиках (timeClosed).
 *
 * Находки двух уровней:
 *  - FAIL — нарушен инвариант алгоритма (баг, требует исправления);
 *  - WARN — подозрительный/неэффективный исход (кандидат на доработку).
 *
 * R29: итоговая сводка — каждый ЧАС (SUMMARY_WINDOW_MS), все параметры
 * торговли: исходы по типам закрытия, достижение TP1/TP2/TP3, profit factor,
 * матожидание, комиссии, время жизни, MFE/MAE.
 * Чистая логика без Android-зависимостей — полностью покрыта unit-тестами.
 */
object OrderEffectAnalyzer {

    const val SUMMARY_WINDOW_MS = 3_600_000L         // R29: итоги каждый 1 час
    const val FAST_LOSS_MIN = 15.0                   // «быстрый убыток», мин
    const val SL_SLIPPAGE_PCT = 0.15                 // проскальзывание за жёсткий SL, %
    const val MAX_STORED_FINDINGS = 200
    // R61 (ТЗ v2.0 §11.5): находки старше 7 суток — «архив»: не участвуют
    // в счётчиках отчёта, выводятся компактной секцией
    const val ARCHIVE_AGE_MS = 7L * 24 * 3_600_000L

    enum class Severity { INFO, WARN, FAIL }

    /** Находка аудита: код машиночитаемый, text — по-русски для журнала/UI. */
    data class Finding(
        val orderId: String,
        val symbol: String,
        val severity: Severity,
        val code: String,
        val text: String,
        val atMs: Long,
    )

    /** Итоговая сводка окна (R29: 1 ч, все параметры торговли). */
    data class Summary(
        val windowStartMs: Long,
        val windowEndMs: Long,
        val opened: Int,
        val closed: Int,
        val wins: Int,
        val losses: Int,
        val netPnl: Double,
        val failCount: Int,
        val warnCount: Int,
        val topFindings: List<Finding>,
        val verdict: String,
        // ---- R29: расширение до всех параметров (дефолты — обратная совместимость JSON) ----
        val scratches: Int = 0,          // закрыты в ноль (|нетто| ≤ 0.005 USDT)
        val profitFactor: Double = 0.0,  // валовая прибыль / валовой убыток
        val expectancyUsdt: Double = 0.0,// матожидание нетто на закрытый ордер
        val feesUsdt: Double = 0.0,      // комиссии окна
        val avgLifetimeMin: Double = 0.0,// среднее время жизни закрытых, мин
        val slClosed: Int = 0,           // закрыто по стопу
        val timeClosed: Int = 0,         // закрыто по часам
        val trailClosed: Int = 0,        // закрыто трейлингом
        val tp3Closed: Int = 0,          // закрыто на TP3
        val liqClosed: Int = 0,          // ликвидации
        val reachedTp1: Int = 0,         // цена достигала TP1 (по экстремумам)
        val reachedTp2: Int = 0,
        val reachedTp3: Int = 0,
        val avgMfePct: Double = 0.0,     // средний макс. благоприятный ход, %
        val avgMaePct: Double = 0.0,     // средний макс. неблагоприятный ход, %
        // ---- R50: валовые суммы окна — честный PF суточного журнала EffectJournal
        val grossWinUsdt: Double = 0.0,  // сумма прибыльных нетто (>= 0)
        val grossLossUsdt: Double = 0.0, // сумма убыточных нетто, положительная величина (>= 0)
        // ---- R98 (Ж-3) ----
        val missedEntries: Int = 0,      // не состоявшиеся входы окна (лимит снят/отменён без фила)
    )

    // ---------- маркеры журнала событий (теги ScannerOrderEngine) ----------

    private fun List<String>.anyHas(key: String) = any { it.contains(key) }
    private fun hasTp1Fill(o: ScannerOrder) = o.events.anyHas("✅ TP1") || o.tpStage >= 1
    private fun hasTp2Fill(o: ScannerOrder) = o.events.anyHas("✅ TP2") || o.tpStage >= 2

    /** Экстремум достигал уровня target (long — maxSeen, short — minSeen). */
    private fun extremeReached(o: ScannerOrder, target: Double): Boolean =
        if (o.isLong) o.maxSeenPrice > 0 && o.maxSeenPrice >= target
        else o.minSeenPrice > 0 && o.minSeenPrice <= target

    /**
     * R44: достижение цели по экстремумам ПРИ ТЕКУЩИХ уровнях TP (tp-скоп).
     * Усреднение R36 подтягивает TP1/TP2/TP3 (R63: сдвиг на Δ входа), а lifetime-экстремумы
     * maxSeen/minSeen относятся к ПРЕЖНИМ целям — сравнение с ними давало
     * ложный FAIL MISSED_TP1 («старый максимум достигал новый, пересчитанный
     * TP1» — кейсы BEAM/ACE из итогов 1 ч). Приоритет: tpMaxSeen/tpMinSeen
     * (скоп сбрасывается при усреднении); для ордеров без усреднений —
     * lifetime-экстремумы (legacy-совместимость); после усреднения без
     * tp-скопа (старое приложение) — недоказуемо, FAIL не ставим.
     */
    private fun tpScopeReached(o: ScannerOrder, target: Double): Boolean {
        val hasTpScope = o.tpMaxSeen > 0 || o.tpMinSeen > 0
        return when {
            hasTpScope -> if (o.isLong) o.tpMaxSeen >= target
            else o.tpMinSeen > 0 && o.tpMinSeen <= target
            o.avgAdds == 0 -> extremeReached(o, target)
            else -> false
        }
    }

    /**
     * Полный аудит одного ордера. Для активных [now] — текущее время,
     * для закрытых игнорируется (точка отсчёта — closedAt).
     */
    fun analyze(o: ScannerOrder, now: Long = 0L): List<Finding> {
        val out = mutableListOf<Finding>()
        fun fail(code: String, text: String) {
            out.add(Finding(o.id, o.symbol, Severity.FAIL, code, text,
                if (o.isActive) now else o.closedAt))
        }
        fun warn(code: String, text: String) {
            out.add(Finding(o.id, o.symbol, Severity.WARN, code, text,
                if (o.isActive) now else o.closedAt))
        }

        if (o.isActive) analyzeActive(o, now, ::fail, ::warn)
        // R79: лимит так и не исполнен — сделки не было, аудитить нечего
        // (иначе ложные находки вида «цена достигала TP1» по ордеру без позиции)
        else if (o.entryFilled) analyzeClosed(o, ::fail, ::warn)
        return out
    }

    // ---------- Активный ордер: живые инварианты ----------

    private fun analyzeActive(o: ScannerOrder, now: Long,
                              fail: (String, String) -> Unit,
                              warn: (String, String) -> Unit) {
        // A1 (R76): после TP1 стоп обязан быть перенесён в БЕЗУБЫТОК — цена входа
        if (o.tpStage >= 1 && !o.beMoved)
            fail("BE_MISSING", "TP1 исполнен (ступень ${o.tpStage}), но стоп не перенесён " +
                "в безубыток (цена входа, R76)")
        // A2: закрытая доля обязана соответствовать ступени лестницы:
        // Блок 1 — устав R377 (50/50, TP3 упразднён); Блок 2 — S1/S3 полный фикс (1.0), S2 — 50% + раннер.
        val allowedFrac = run {
            val f1 = o.tp1Frac
            val f2 = o.tp1Frac + o.tp2Frac
            mutableListOf(0.0, f1, f2, 1.0)
        }
        // R80: доля, СИНХРОНИЗИРОВАННАЯ с фактом биржи (событие
        // «⚠ синхронизация: биржа закрыла…»), — не нарушение инварианта,
        // а учтённое внешнее/частичное закрытие: книги честны, FAIL не ставим
        if (o.tpStage in 0..2 && allowedFrac.none { abs(o.closedFraction - it) <= 0.02 } &&
            !o.events.anyHas("синхронизация: биржа закрыла"))
            fail("FRACTION_MISMATCH",
                "ступень ${o.tpStage}, но закрыто ${(o.closedFraction * 100).toInt()}% " +
                    "(ожидалось ${allowedFrac.joinToString(" или ") { (it * 100).toInt().toString() }}%)")
        // A5: цена достигала TP1, фиксации не было.
        // R44: экстремумы TP-скопа (при текущих уровнях) — усреднение
        // пересчитывает цели, lifetime-экстремумы давали ложный FAIL
        val tp1 = o.tp1Price
        if (tp1 != null && tp1 > 0 && o.tpStage == 0 && tpScopeReached(o, tp1))
            fail("MISSED_TP1",
                "цена достигала TP1 $tp1 (экстремум зафиксирован), фиксации ступени TP1 не было")
        // A6 (R71): trailArmed допустим: B1 — трала нет (устав R377: TP1→БЕ,
        // TP2→пул — финал); S2 — после фикса 50% (ступень ≥1); S1 — с +0.3% (любая
        // ступень до TP). Иное — повреждение состояния.
        val trailStageOk = when (o.trailMode) {
            "IGNITION" -> true               // R281: трал скальпера Б2 с +0.25% (любая ступень)
            "S1_TRAIL" -> true               // legacy
            "S2_RUNNER" -> o.tpStage >= 1
            "LOWS_1H" -> o.tpStage >= 2
            "R3_TRAIL" -> o.tpStage >= 1      // legacy R86: пивот-трал вооружался с TP1
            "TP3_TRAIL" -> o.tpStage >= 2     // R95: REAL — с филла TP2, PAPER — с касания TP3
            else -> o.tpStage >= 2
        }
        if (o.trailArmed && !trailStageOk)
            fail("TRAIL_ARM_STATE",
                "трейлинг вооружён (trailArmed, режим ${o.trailMode}), но ступень " +
                    "${o.tpStage} недопустима для этого режима (§5.4/§7.4)")
    }

    // ---------- Закрытый ордер: посмертный аудит ----------

    private fun analyzeClosed(o: ScannerOrder,
                              fail: (String, String) -> Unit,
                              warn: (String, String) -> Unit) {
        val lifeMin = if (o.closedAt > o.createdAt && o.createdAt > 0)
            (o.closedAt - o.createdAt) / 60_000.0 else 0.0
        val legacy = o.tp1Price == null || o.tp1Price <= 0

        // C1 (R71): трейлинг-стоп без армирования — трал обязан включаться
        // только по правилу режима (B1: после TP2; S2: после фикса 50%;
        // S1: после +0.3%)
        if (o.events.anyHas("ТРЕЙЛИНГ-СТОП") && !o.trailArmed)
            fail("TRAIL_ARM_STATE",
                "трейлинг-стоп сработал без армирования (trailArmed=false, режим " +
                    "${o.trailMode}) — нарушение §5.4/§7.4")
        // C2: цена достигала TP1, но фиксации не было (упущенная прибыль → убыток)
        if (!legacy && o.tpStage == 0 && !hasTp1Fill(o) &&
            tpScopeReached(o, o.tp1Price!!) &&
            (o.status == ScannerOrderStatus.CLOSED_SL ||
                o.status == ScannerOrderStatus.CLOSED_TIME))
            fail("MISSED_TP1",
                "цена достигала TP1 ${o.tp1Price}, фиксации не было — итог ${o.status}")
        // C6: быстрый убыток — вход против импульса
        if (o.netPnl < -0.005 && lifeMin in 0.01..FAST_LOSS_MIN)
            warn("FAST_LOSS",
                "убыток за ${lifeMin.toInt()} мин — вход против импульса/поздний вход")
        // C7: цена достигала TP2, а закрылись без прибыли
        if (!legacy && o.tp2Price != null && o.netPnl <= 0 &&
            tpScopeReached(o, o.tp2Price!!) && !hasTp2Fill(o))
            warn("GAVE_BACK", "цена достигала TP2 ${o.tp2Price}, сделка закрыта без прибыли")
        // C8: ликвидация — буфер/плечо на проверку.
        // R61 (F-11, ТЗ v2.0 §13.2): расширенный контекст — плечо, маржа,
        // стоп модели в %, расстояние до liqPrice в ATR15m, режим, время
        // жизни. R208: у Б1 жёсткий аварийный уровень — биржевая страховка
        // 1.3× за модельным стопом (ликвидация за ней, LIQ_BUFFER×1.5);
        // у Б2/Б3 — один модельный стоп (R117, ликвидация за ним).
        // Спред исторически не персистится — н/д.
        if (o.status == ScannerOrderStatus.LIQUIDATED) {
            val hardPct = if (o.entryPrice > 0 && o.stopLoss > 0)
                abs(o.entryPrice - o.stopLoss) / o.entryPrice * 100.0 else 0.0
            val liqAtr = if (o.liqPrice != null && o.atr15mAbs > 0)
                abs(o.entryPrice - o.liqPrice) / o.atr15mAbs else -1.0
            warn("LIQUIDATED",
                "ликвидация: плечо ${o.leverage}x, маржа ${"%.2f".format(o.marginUsdt)} USDT, " +
                    "жёсткий стоп ${"%.2f".format(hardPct)}% от входа, " +
                    (if (liqAtr >= 0) "liqPrice в ${"%.2f".format(liqAtr)}×ATR15m от входа, "
                    else "liqPrice не записан, ") +
                    "режим ${o.mode}" +
                    (if (o.mode == ScannerOrderMode.REAL)
                        " (R117: ликвидация за модельным стопом — проверить буфер LIQ_BUFFER и плечо)"
                    else " (paper-симуляция по liqPrice)") +
                    ", жизнь ${lifeMin.toInt()} мин — проверить буфер и плечо")
        }
        // C9 (R71; R117 — сверка со стопом МОДЕЛИ): закрытие хуже модельного
        // стопа — проскальзывание. Рыночный выход приложения (Б1 — по закрытию
        // 1H, Б2 — тиковый, Б3 — по mark price) легально даёт фил хуже уровня
        // в пределах полосы волатильности (по ATR15m на момент планирования);
        // сбоем считается только выход за полосу.
        if (o.status == ScannerOrderStatus.CLOSED_SL && o.stopLoss > 0 &&
            o.closePrice > 0) {
            val beyond = if (o.isLong) o.stopLoss - o.closePrice
            else o.closePrice - o.stopLoss
            val slipBand = if (o.atr15mAbs > 0) 1.5 * o.atr15mAbs else 0.0
            val threshold = maxOf(o.stopLoss * SL_SLIPPAGE_PCT / 100.0,
                slipBand)
            if (beyond > threshold)
                warn("SL_SLIPPAGE",
                    "закрытие хуже стопа модели на ${"%.3f".format(beyond)} " +
                        "(сверх полосы проскальзывания ${"%.3f".format(threshold)})")
        }
        // C10: ошибка размещения/трекинга
        if (o.status == ScannerOrderStatus.ERROR)
            warn("ORDER_ERROR", "статус ERROR: ${o.note.ifBlank { "без пояснения" }}")
    }

    // ---------- Сводка окна (R29: каждый час, все параметры) ----------

    /** MFE/MAE закрытого ордера в % от входа (по экстремумам; null — нет данных). */
    private fun mfePct(o: ScannerOrder): Double? {
        if (o.entryPrice <= 0) return null
        return if (o.isLong) {
            if (o.maxSeenPrice > 0) (o.maxSeenPrice - o.entryPrice) / o.entryPrice * 100.0 else null
        } else {
            if (o.minSeenPrice > 0) (o.entryPrice - o.minSeenPrice) / o.entryPrice * 100.0 else null
        }
    }

    private fun maePct(o: ScannerOrder): Double? {
        if (o.entryPrice <= 0) return null
        return if (o.isLong) {
            if (o.minSeenPrice > 0) (o.minSeenPrice - o.entryPrice) / o.entryPrice * 100.0 else null
        } else {
            if (o.maxSeenPrice > 0) (o.entryPrice - o.maxSeenPrice) / o.entryPrice * 100.0 else null
        }
    }

    /**
     * Итоговая сводка окна [windowStartMs, windowEndMs): открытые/закрытые,
     * исходы по типам закрытия, достижение целей, profit factor, матожидание,
     * комиссии, время жизни, MFE/MAE, статистика выносов — все параметры
     * торговли (R29) + находки за окно и вердикт о верности алгоритма.
     */
    fun summarize(
        orders: List<ScannerOrder>,
        findings: List<Finding>,
        windowStartMs: Long,
        windowEndMs: Long,
    ): Summary {
        val opened = orders.count { it.createdAt in windowStartMs until windowEndMs }
        // R98 (Ж-3): «закрыто» — только СОСТОЯВШИЕСЯ сделки (entryFilled, R79);
        // неисполненные лимиты (CLOSED_EXPIRED / отмена без фила) — отдельным
        // счётчиком «не состоявшиеся входы», сделками не считаются.
        val closedOrders = orders.filter {
            !it.isActive && it.entryFilled && it.closedAt in windowStartMs until windowEndMs
        }
        val missedEntries = orders.count {
            !it.isActive && !it.entryFilled && it.closedAt in windowStartMs until windowEndMs
        }
        val wins = closedOrders.count { it.netPnl > 0 }
        val losses = closedOrders.size - wins
        val net = closedOrders.sumOf { it.netPnl }
        val inWindow = findings.filter { it.atMs in windowStartMs until windowEndMs }
        val fails = inWindow.count { it.severity == Severity.FAIL }
        val warns = inWindow.count { it.severity == Severity.WARN }
        val top = inWindow.sortedWith(
            compareByDescending<Finding> { it.severity }.thenByDescending { it.atMs })
            .take(6)   // сначала FAIL, затем WARN; внутри — свежие первыми
        val verdict = when {
            fails > 0 -> "СБОЙ АЛГОРИТМА: $fails критич. — требуется доработка"
            warns > 0 -> "штатно, но $warns подозрит. — кандидаты на улучшение"
            closedOrders.isEmpty() && opened == 0 -> "нет сделок за окно"
            else -> "алгоритм отработал штатно, сбоев нет"
        }
        // ---- R29: все параметры окна ----
        val scratches = closedOrders.count { abs(it.netPnl) <= 0.005 }
        val grossWin = closedOrders.filter { it.netPnl > 0 }.sumOf { it.netPnl }
        val grossLoss = closedOrders.filter { it.netPnl < 0 }.sumOf { -it.netPnl }
        val profitFactor = when {
            grossLoss > 0 -> grossWin / grossLoss
            grossWin > 0 -> Double.POSITIVE_INFINITY
            else -> 0.0
        }
        val expectancy = if (closedOrders.isNotEmpty()) net / closedOrders.size else 0.0
        val fees = closedOrders.sumOf { it.fees }
        val lifetimes = closedOrders.filter { it.closedAt > it.createdAt && it.createdAt > 0 }
            .map { (it.closedAt - it.createdAt) / 60_000.0 }
        val avgLife = if (lifetimes.isNotEmpty()) lifetimes.average() else 0.0
        val slClosed = closedOrders.count { it.status == ScannerOrderStatus.CLOSED_SL }
        val timeClosed = closedOrders.count { it.status == ScannerOrderStatus.CLOSED_TIME }
        val liqClosed = closedOrders.count { it.status == ScannerOrderStatus.LIQUIDATED }
        val trailClosed = closedOrders.count { it.events.anyHas("ТРЕЙЛИНГ-СТОП") }
        val tp3Closed = closedOrders.count { it.events.anyHas("✅ TP3") }
        // R44: достижение целей — по экстремумам TP-скопа (точно после
        // усреднений; lifetime-экстремумы завышали счётчики)
        val reachedTp1 = closedOrders.count {
            val t = it.tp1Price; t != null && t > 0 && tpScopeReached(it, t)
        }
        val reachedTp2 = closedOrders.count {
            val t = it.tp2Price; t != null && t > 0 && tpScopeReached(it, t)
        }
        val reachedTp3 = closedOrders.count {
            it.takeProfit > 0 && tpScopeReached(it, it.takeProfit)
        }
        val mfes = closedOrders.mapNotNull { mfePct(it) }
        val maes = closedOrders.mapNotNull { maePct(it) }
        val avgMfe = if (mfes.isNotEmpty()) mfes.average() else 0.0
        val avgMae = if (maes.isNotEmpty()) maes.average() else 0.0
        return Summary(windowStartMs, windowEndMs, opened, closedOrders.size,
            wins, losses, net, fails, warns, top, verdict,
            grossWinUsdt = grossWin, grossLossUsdt = grossLoss,
            scratches = scratches, profitFactor = profitFactor,
            expectancyUsdt = expectancy, feesUsdt = fees, avgLifetimeMin = avgLife,
            slClosed = slClosed, timeClosed = timeClosed, trailClosed = trailClosed,
            tp3Closed = tp3Closed, liqClosed = liqClosed,
            reachedTp1 = reachedTp1, reachedTp2 = reachedTp2, reachedTp3 = reachedTp3,
            avgMfePct = avgMfe, avgMaePct = avgMae, missedEntries = missedEntries)
    }

    // ---------------- R91: независимая эффективность блоков ----------------

    /** R91: статистика одного блока — стратегии оцениваются НЕЗАВИСИМО. */
    data class BlockStats(
        val block: String,              // "B1" | "B2" | "B3" | "B4" (R294-Б)
        val closed: Int,
        val wins: Int,
        val losses: Int,
        val scratches: Int,             // |нетто| ≤ 0.005 USDT (как в Summary)
        val netPnl: Double,
        val profitFactor: Double,       // ∞ — прибыль без убыточных
        val expectancyUsdt: Double,
        val winRatePct: Double,
        val slClosed: Int,
        val tpClosed: Int,              // CLOSED_TP (трейлинг — подмножество, см. trailClosed)
        val trailClosed: Int,
        val manualClosed: Int,
        val timeClosed: Int,
        val liqClosed: Int,
        val reachedTp1: Int,
        val reachedTp2: Int,
        val reachedTp3: Int,
        val avgLifetimeMin: Double,
        val verdict: String,
    )

    /**
     * R91: НЕЗАВИСИМАЯ эффективность блоков — каждый блок оценивается по
     * своим закрытым сделкам (entryFilled; R79: неисполненные лимиты — не
     * сделки и в статистику результата не входят). Блоки без сделок
     * включаются с нулями — карточка честно показывает «мало данных».
     * Чистая функция — покрыта unit-тестами.
     */
    fun perBlockStats(orders: List<ScannerOrder>): List<BlockStats> {
        val deals = orders.filter { !it.isActive && it.entryFilled }
        // R294-Б: Б4 включён в независимую оценку (слепое пятно жюри закрыто:
        // капы мозгов и вердикты получают честный замер ВЫНОС-ЛИМИТА)
        return listOf("B1", "B2", "B3", "B4").map { blk ->
            val cl = deals.filter { it.block == blk }
            val wins = cl.count { it.netPnl > 0.005 }
            val scratches = cl.count { abs(it.netPnl) <= 0.005 }
            val losses = cl.size - wins - scratches
            val net = cl.sumOf { it.netPnl }
            val grossWin = cl.filter { it.netPnl > 0 }.sumOf { it.netPnl }
            val grossLoss = cl.filter { it.netPnl < 0 }.sumOf { -it.netPnl }
            val pf = when {
                grossLoss > 0 -> grossWin / grossLoss
                grossWin > 0 -> Double.POSITIVE_INFINITY
                else -> 0.0
            }
            val expectancy = if (cl.isNotEmpty()) net / cl.size else 0.0
            val wr = if (cl.isNotEmpty()) wins * 100.0 / cl.size else 0.0
            val lifetimes = cl.filter { it.closedAt > it.createdAt && it.createdAt > 0 }
                .map { (it.closedAt - it.createdAt) / 60_000.0 }
            val trail = cl.count { it.events.anyHas("ТРЕЙЛИНГ-СТОП") }
            val verdict = when {
                cl.size < 3 -> "мало данных (${cl.size} закрытых) — оценка преждевременна"
                expectancy > 0 && pf >= 1.3 -> "стратегия блока эффективна"
                expectancy > 0 -> "матожидание положительное, эффективность умеренная"
                else -> "матожидание отрицательное — пересмотреть параметры блока"
            }
            BlockStats(blk, cl.size, wins, losses, scratches, net, pf, expectancy, wr,
                slClosed = cl.count { it.status == ScannerOrderStatus.CLOSED_SL },
                tpClosed = cl.count { it.status == ScannerOrderStatus.CLOSED_TP },
                trailClosed = trail,
                manualClosed = cl.count { it.status == ScannerOrderStatus.CLOSED_MANUAL },
                timeClosed = cl.count { it.status == ScannerOrderStatus.CLOSED_TIME },
                liqClosed = cl.count { it.status == ScannerOrderStatus.LIQUIDATED },
                reachedTp1 = cl.count {
                    val t = it.tp1Price; t != null && t > 0 && tpScopeReached(it, t) },
                reachedTp2 = cl.count {
                    val t = it.tp2Price; t != null && t > 0 && tpScopeReached(it, t) },
                reachedTp3 = cl.count { it.tp3Price > 0 && tpScopeReached(it, it.tp3Price) },
                avgLifetimeMin = if (lifetimes.isNotEmpty()) lifetimes.average() else 0.0,
                verdict = verdict)
        }
    }

    /** Живой аудит всех активных ордеров (для шапки сканера). */
    fun liveHealth(orders: List<ScannerOrder>, now: Long): List<Finding> =
        orders.filter { it.isActive }.flatMap { analyze(it, now) }

    // ---------- R44: рекомендации, влияние на результат, полный отчёт ----------

    /**
     * R44: характер сбоя и конкретная рекомендация по исправлению — по коду
     * находки. Первая часть — природа/причина сбоя, вторая — что именно
     * менять (параметр/механизм). null — код без классификации (не штатно).
     */
    fun recommendationFor(code: String, o: ScannerOrder? = null): Pair<String, String>? = when (code) {
        // R61 (F-4, ТЗ v2.0 §11.4): ветвление по режиму ордера — безусловный
        // текст «исправлено в R44» был неверен для paper-ордеров и для
        // real-ордеров с неразмещённым лимитом
        "MISSED_TP1" -> when {
            o != null && o.mode == ScannerOrderMode.PAPER -> Pair(
                "упущенная фиксация в paper-режиме: касание TP1 не поймано ни WS-тиком, ни 1m-бэкстопом R80 (high/low закрытых баров)",
                "с R80 paper-ордера дообрабатывают закрытые 1m-бары каждые 30 с — касание внутри бара фиксируется. Если находка повторилась НА ВЕРСИИ ≥4.71: проверить события лестницы в журнале ордера и живость clock-watchdog (30 с); находка старше версии 4.71 — историческая")
            o != null && o.mode == ScannerOrderMode.REAL && o.tp1OrderId.isEmpty() -> Pair(
                "биржевой TP1 не был размещён (tp1OrderId пуст) — фикс остался на маркет-логике поллинга 6 с и опоздал",
                "проверить размещение reduce-only лимитов: события «📌 биржевые TP» / «⚠️ биржевые TP не размещены» в журнале ордера и ретраи placeRestingTps (кулдаун 60 с)")
            o != null && o.mode == ScannerOrderMode.REAL -> Pair(
                "филл биржевого TP1 потерян в учёте: лимит исполнился на бирже, но позиция закрылась в том же 6-с окне поллинга — сверка positionSize не успела зафиксировать ступень",
                "исправлено в R61 (F-1): при исчезновении позиции филлы TP1/TP2 восстанавливаются из execution/list биржи по orderId лимитов; при недоступности executions закрытие помечается «оценка»")
            else -> Pair(
                "упущенная фиксация: цена касалась TP1 между поллингами (~6 с) и " +
                    "уходила на откат — рыночный фикс приложения опаздывал",
                "R44 (биржевые лимиты) + R61 (восстановление филлов из execution/list). " +
                    "Если находка повторится — проверить событие «📌 биржевые TP» " +
                    "в журнале ордера и событие «♻ восстановление из исполнений биржи»")
        }
        "SL_SLIPPAGE" -> Pair(
            "проскальзывание на сломе структуры: выход по стопу модели " +
                "исполняется маркетом в стакане — фил хуже уровня " +
                "сверх полосы волатильности",
            "штатная цена мгновенного выхода на реальном сломе; снижается " +
                "только уменьшением плеча/объёма на символах с тонким стаканом. " +
                "Рост частоты находок — сигнал понизить лимит плеча сканера")
        "FAST_LOSS" -> Pair(
            "вход против импульса или поздний вход: убыток за первые 15 минут",
            "усилить входной фильтр: подтверждение направления на 15m и запрет " +
                "входа в первые минуты после памп-свечи")
        "GAVE_BACK" -> Pair(
            "отданная прибыль: цена достигала TP2, но фиксации TP1/TP2 не было",
            "R44 (биржевые лимиты TP1/TP2) + R61 (F-1: восстановление филлов при " +
                "финализации; F-3: сброс экстремумов при подтяжке TP автонаблюдением — " +
                "ложные GAVE_BACK на сдвинутых уровнях устранены). Если повторится — " +
                "проверить размещение лимитов (событие «📌 биржевые TP»)")
        "LIQUIDATED" -> Pair(
            "ликвидация: буфер до ликвидации исчерпан — плечо/маржа под уровень " +
                "риска не соответствуют волатильности",
            "поднять буфер ликвидации (LIQ_BUFFER) и/или понизить максимальное " +
                "плечо для символов с ATR15m выше медианы рынка")
        "ORDER_ERROR" -> Pair(
            "сбой размещения/трекинга: сеть, биржа или валидация",
            "смотреть поле note ордера; при повторяющихся сбоях одного типа — " +
                "добавить классификатор ошибки и повторное размещение")
        "BE_MISSING" -> Pair(
            "нарушение инварианта лестницы: после TP1 стоп обязан стоять в " +
                "безубытке — на цене входа (R76)",
            "критично: проверить ветку TP1 движка (перенос стопа) и сверку " +
                "биржевого SL (событие «🔁 биржевой SL восстановлен»)")
        "FRACTION_MISMATCH" -> Pair(
            "нарушение инварианта лестницы: закрытая доля не соответствует " +
                "ступени",
            "критично: проверить сверку positionSize и идемпотентность " +
                "частичных закрытий после краша/рестарта")
        "TRAIL_ARM_STATE" -> Pair(
            "повреждение состояния трала: армирование/срабатывание вне правила " +
                "режима (R95: TP3_TRAIL — с TP2/касания TP3; S2 — после фикса 50%; " +
                "S1 — после +0.3%; legacy LOWS_1H — после TP2)",
            "критично: проверить ветки армирования движка (TP3 для TP3_TRAIL, " +
                "TP для S2_RUNNER, +0.25% для IGNITION, +0.3% для legacy S1_TRAIL) и персист trailArmed")
        else -> null
    }

    /**
     * R44: грубая оценка влияния находки на результат, USDT (по данным
     * ордера): MISSED_TP1 — недополученная прибыль ступени TP1 плюс
     * фактический минус сделки; GAVE_BACK — отданная прибыль ступени TP2;
     * SL_SLIPPAGE — ухудшение выхода против жёсткого уровня на остаток;
     * убыточные исходы — фактический убыток; null — не оценивается.
     */
    fun impactUsdt(o: ScannerOrder, code: String): Double? {
        val dir = if (o.isLong) 1.0 else -1.0
        return when (code) {
            "MISSED_TP1" -> {
                val tp1 = o.tp1Price ?: return null
                if (tp1 <= 0 || o.entryPrice <= 0) return null
                val missed = dir * (tp1 - o.entryPrice) * o.qty * ScannerRisk.TP1_FRAC
                missed + if (o.netPnl < 0) -o.netPnl else 0.0
            }
            "GAVE_BACK" -> {
                val tp2 = o.tp2Price ?: return null
                if (tp2 <= 0 || o.entryPrice <= 0) return null
                dir * (tp2 - o.entryPrice) * o.qty * ScannerRisk.TP2_FRAC
            }
            "SL_SLIPPAGE" -> {
                if (o.closePrice <= 0 || o.stopLoss <= 0) return null
                val beyond = if (o.isLong) o.stopLoss - o.closePrice
                else o.closePrice - o.stopLoss
                if (beyond > 0) beyond * o.qty * (1.0 - o.closedFraction) else null
            }
            "FAST_LOSS", "LIQUIDATED" ->
                if (o.netPnl < 0) -o.netPnl else null
            else -> null
        }
    }

    private fun fmtRep(v: Double, d: Int = 2): String =
        String.format(java.util.Locale.US, "%.${d}f", v)
    private fun fmtRepSigned(v: Double): String =
        String.format(java.util.Locale.US, "%+.2f", v)
    private fun fmtRepTime(ms: Long): String =
        java.text.SimpleDateFormat("dd.MM.yyyy HH:mm:ss", java.util.Locale("ru"))
            .format(java.util.Date(ms))
    private fun fmtRepTimeShort(ms: Long): String =
        java.text.SimpleDateFormat("dd.MM HH:mm", java.util.Locale("ru"))
            .format(java.util.Date(ms))

    /** Текстовый блок одной находки для отчёта: суть, характер, влияние,
     *  рекомендация. */
    private fun appendFindingBlock(sb: StringBuilder, f: Finding,
                                   o: ScannerOrder?) {
        val sev = when (f.severity) {
            Severity.FAIL -> "🔴 КРИТИЧНО"
            Severity.WARN -> "🟡 ПОДОЗРИТЕЛЬНО"
            Severity.INFO -> "ℹ️ СВЕДЕНИЯ"
        }
        sb.appendLine("• [$sev] ${f.symbol} — ${f.code}")
        sb.appendLine("  Суть: ${f.text}")
        val rec = recommendationFor(f.code, o)   // R61: ветвление по режиму ордера
        if (rec != null) {
            sb.appendLine("  Характер: ${rec.first}")
            sb.appendLine("  Рекомендация: ${rec.second}")
        }
        val impact = o?.let { impactUsdt(it, f.code) }
        if (impact != null && impact > 0.0)
            sb.appendLine("  Влияние на результат: ≈ −${fmtRep(impact)} USDT")
        sb.appendLine("  Время: ${fmtRepTime(f.atMs)}")
    }

    /**
     * R44: полный текстовый отчёт «Анализ алгоритма» — для сохранения/
     * копирования и дальнейшей корректировки бота: шапка (версия, время),
     * сводка окна (все параметры торговли), живой аудит активных ордеров,
     * каждая находка с характером сбоя, оценкой влияния на результат и
     * конкретной рекомендацией, вердикт.
     */
    fun buildReport(
        orders: List<ScannerOrder>,
        findings: List<Finding>,
        summary: Summary?,
        live: List<Finding>,
        nowMs: Long,
        versionName: String,
        journal: List<Summary> = emptyList(),   // R50: суточный журнал почасовых итогов
    ): String {
        val byId = orders.associateBy { it.id }
        val sb = StringBuilder()
        sb.appendLine("═══ АНАЛИЗ АЛГОРИТМА СКАНЕРА — ПОЛНЫЙ ОТЧЁТ ═══")
        sb.appendLine("Версия приложения: $versionName")
        sb.appendLine("Сформировано: ${fmtRepTime(nowMs)}")
        sb.appendLine()
        if (summary != null) {
            val s = summary
            sb.appendLine("── ИТОГИ ЧАСА (${fmtRepTimeShort(s.windowStartMs)} — " +
                "${fmtRepTimeShort(s.windowEndMs)}) ──")
            sb.appendLine("Открыто: ${s.opened}; закрыто: ${s.closed} " +
                "(прибыльных ${s.wins}, убыточных ${s.losses}, в ноль ${s.scratches})")
            sb.appendLine("Исходы закрытий: по стопу ${s.slClosed}, по часам " +
                "${s.timeClosed} (история до R76), трейлинг ${s.trailClosed}, " +
                "на TP3 ${s.tp3Closed}, ликвидации ${s.liqClosed}")
            sb.appendLine("Достижение целей (по экстремумам при текущих TP): " +
                "TP1 — ${s.reachedTp1}, TP2 — ${s.reachedTp2}, TP3 — ${s.reachedTp3}")
            sb.appendLine("Нетто: ${fmtRepSigned(s.netPnl)} USDT; комиссии: " +
                "${fmtRep(s.feesUsdt)} USDT; матожидание: " +
                "${fmtRepSigned(s.expectancyUsdt)} USDT/сделку")
            sb.appendLine("Profit factor: " +
                (if (s.profitFactor == Double.POSITIVE_INFINITY) "∞"
                else fmtRep(s.profitFactor)) +
                "; среднее время жизни: ${fmtRep(s.avgLifetimeMin, 0)} мин; " +
                "MFE ср. ${fmtRepSigned(s.avgMfePct)}%, MAE ср. ${fmtRepSigned(s.avgMaePct)}%")
            sb.appendLine("Находки окна: критичных ${s.failCount}, подозрительных ${s.warnCount}")
            sb.appendLine("Вердикт: ${s.verdict}")
            sb.appendLine()
        }
        // R91: НЕЗАВИСИМАЯ эффективность блоков — своя статистика у каждой
        // стратегии (цели, выходы, причины закрытий, вердикт по блоку)
        run {
            val blocks = perBlockStats(orders)
            sb.appendLine("── ЭФФЕКТИВНОСТЬ БЛОКОВ — НЕЗАВИСИМАЯ ОЦЕНКА (R91) ──")
            blocks.forEach { b ->
                val name = when (b.block) {
                    "B1" -> "Блок 1 · Антиманипуляция"
                    "B2" -> "Блок 2 · Скальпер"
                    "B4" -> "Блок 4 · Лимитник"
                    else -> "Блок 3 · Разворотный скальпер"
                }
                sb.appendLine("$name: закрыто ${b.closed} " +
                    "(${b.wins}✓ / ${b.losses}✗ / ноль ${b.scratches}), " +
                    "WR ${fmtRep(b.winRatePct, 0)}%, нетто ${fmtRepSigned(b.netPnl)} USDT, PF " +
                    (if (b.profitFactor == Double.POSITIVE_INFINITY) "∞"
                    else fmtRep(b.profitFactor)) +
                    ", матожидание ${fmtRepSigned(b.expectancyUsdt)} USDT/сделку")
                sb.appendLine("   цели достигнуты: TP1 — ${b.reachedTp1}, TP2 — ${b.reachedTp2}, " +
                    "TP3 — ${b.reachedTp3}; выходы: стоп ${b.slClosed}, тейк ${b.tpClosed} " +
                    "(трейлинг ${b.trailClosed}), вручную ${b.manualClosed}, " +
                    "тайм-стоп ${b.timeClosed}, ликвидации ${b.liqClosed}; " +
                    "жизнь ср. ${fmtRep(b.avgLifetimeMin, 0)} мин")
                sb.appendLine("   вердикт: ${b.verdict}")
            }
            sb.appendLine()
        }
        // R50: суточный журнал — итоги каждого часа за 24 ч
        val j24 = EffectJournal.prune(journal, nowMs)
        if (j24.isNotEmpty()) {
            sb.appendLine("── ЖУРНАЛ АНАЛИЗА 24 ЧАСА (${j24.size} ч) ──")
            EffectJournal.rollup24(journal, nowMs)?.let { r ->
                sb.appendLine("СУТКИ: открыто ${r.opened}, закрыто ${r.closed} " +
                    "(прибыльных ${r.wins}, убыточных ${r.losses}), " +
                    "WR ${fmtRep(r.winRate, 0)}%, нетто ${fmtRepSigned(r.netPnl)} USDT, " +
                    "PF " + (if (r.profitFactor == null) "—"
                        else if (r.profitFactor == Double.POSITIVE_INFINITY) "∞"
                        else fmtRep(r.profitFactor)) +
                    ", матожидание ${fmtRepSigned(r.expectancyUsdt)} USDT/сделку, " +
                    "находок: критичных ${r.failCount}, подозрительных ${r.warnCount}")
            }
            j24.forEach { hs ->
                sb.appendLine("${fmtRepTimeShort(hs.windowStartMs)} — " +
                    "${fmtRepTimeShort(hs.windowEndMs)}: открыто ${hs.opened}, " +
                    "закрыто ${hs.closed} (${hs.wins}✓/${hs.losses}✗), нетто " +
                    "${fmtRepSigned(hs.netPnl)}, сбоев ${hs.failCount}/${hs.warnCount} — " +
                    hs.verdict)
            }
            sb.appendLine()
        }
        if (live.isNotEmpty()) {
            sb.appendLine("── ЖИВОЙ АУДИТ АКТИВНЫХ ОРДЕРОВ (${live.size}) ──")
            live.sortedWith(compareByDescending<Finding> { it.severity }
                .thenByDescending { it.atMs })
                .forEach { f ->
                    appendFindingBlock(sb, f, byId[f.orderId])
                    sb.appendLine()
                }
        }
        val sorted = findings.sortedWith(
            compareByDescending<Finding> { it.severity }.thenByDescending { it.atMs })
        // R61 (ТЗ v2.0 §11.5): находки старше 7 суток — «архив»: не участвуют
        // в счётчиках, выводятся отдельной компактной секцией (исторический
        // контекст мотивирующих кейсов прошлых правок — напр. DEADLINE_MATH
        // от 27.08, по которым сделан R45)
        val (fresh, archive) = sorted.partition { nowMs - it.atMs <= ARCHIVE_AGE_MS }
        if (fresh.isNotEmpty()) {
            sb.appendLine("── НАХОДКИ ПО ЗАКРЫТЫМ ОРДЕРАМ (${fresh.size}" +
                (if (archive.isNotEmpty()) ", архивных ${archive.size} — ниже" else "") +
                ") ──")
            fresh.forEach { f ->
                appendFindingBlock(sb, f, byId[f.orderId])
                sb.appendLine()
            }
        }
        if (archive.isNotEmpty()) {
            sb.appendLine("── АРХИВ НАХОДОК (старше 7 суток, ${archive.size}; " +
                "в счётчики не входят) ──")
            archive.forEach { f ->
                val sev = when (f.severity) {
                    Severity.FAIL -> "🔴"
                    Severity.WARN -> "🟡"
                    Severity.INFO -> "ℹ️"
                }
                sb.appendLine("• [$sev] ${f.symbol} — ${f.code}: ${f.text} " +
                    "(${fmtRepTime(f.atMs)})")
            }
            sb.appendLine()
        }
        if (summary == null && live.isEmpty() && fresh.isEmpty() && archive.isEmpty())
            sb.appendLine("Данных для анализа пока нет — сводка появится после " +
                "первого часа торговли сканера.")
        sb.appendLine("── КОНЕЦ ОТЧЁТА ──")
        sb.appendLine("Сформировано движком OrderEffectAnalyzer; рекомендации " +
            "предназначены для корректировки параметров бота.")
        return sb.toString().trimEnd()
    }
}
