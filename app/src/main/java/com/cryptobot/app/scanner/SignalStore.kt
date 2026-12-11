package com.cryptobot.app.scanner

import com.cryptobot.app.data.Side
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs

// ---------------------------------------------------------------------------
// R388 «ФИНАЛЬНЫЙ ДЕМОНТАЖ»: типы сигнальной модели спасены сюда из удалённого
// TwoBlockEngine.kt — это АРХИВНАЯ модель карточек сигналов (SignalStore,
// SignalStorePersist, лента решений маршрутизатора, B4LimitBlock, аудит).
// Производителя новых сигналов больше нет; модель хранит историю и читается UI.
// ---------------------------------------------------------------------------

enum class SignalBlock(val ruName: String) {
    B1("Блок 1 · Антиманипуляция"),
    B2("Блок 2 · Скальпер"),
    B3("Блок 3 · Разворотный скальпер"),  // R86
    B4("Блок 4 · Лимитник"),              // R284: лимит на пуле (маршрутизатор)
}

enum class SetupId(val ruName: String) {
    L1("L1 · свип уровня"),
    L2("L2 · повторный свип"),
    L3("L3 · каскад"),
    S1("S1 · импульсный скальп выноса (ИГНИЦИЯ)"),  // R281: единственный живой сетап Б2
    // R279/R281: сетапы S2/S3 закрыты измеренным вердиктом и удалены из движка;
    // значения enum сохранены для чтения истории ордеров (setupId хранится строкой)
    S2("S2 · ночной тренд-скальп (закрыт R279)"),
    S3("S3 · скальп второй волны (закрыт R279)"),
    R1("R1 · ранний разворот (RSI-див + CHoCH)"),   // R86, ТЗ §2.2
    R2("R2 · подтверждённый разворот (CHoCH+BOS)"), // R86, ТЗ §2.2
    R3("R3 · вторая волна (свип → CHoCH против)"),  // R86, ТЗ §2.2
    L4("L4 · лимит на пуле (Б4)"),                  // R284: измеренный вход лимитом на уровне
}

/** Класс точки входа (§6.4, §7.3). WAIT — возврат есть, условия ИДЕАЛЬНО не собраны (ждём ретеста). */
enum class EntryClass(val ruName: String) {
    EARLY("РАНО"),
    IDEAL("ИДЕАЛЬНО"),
    WAIT("ЖДЁМ РЕТЕСТ"),
    LATE("ПОЗДНО"),
}

/** Сигнал точки входа (единая модель трёх блоков; замена ReversalSignal). */
data class EntrySignal(
    val id: String,                 // dedup-ключ: блок|символ|сторона|сетап|уровень|бар
    val symbol: String,
    val side: Side,                 // BUY = лонг, SELL = шорт
    val block: SignalBlock,
    val setup: SetupId,
    val entryClass: EntryClass,
    val levelType: LevelType,
    val levelPrice: Double,         // L — уровень пула ликвидности
    val sweepExtremum: Double,      // экстремум выноса
    val pierceTimeMs: Long,
    val returnTimeMs: Long,         // 0 — возврат не подтверждён (скальп/РАНО)
    val depthPct: Double,           // глубина выноса за уровень, %
    val p50: Double, val p80: Double, val p90: Double,  // перцентили монеты, %
    val atr1h: Double, val atrTf: Double,   // ATR рабочего ТФ слежения (5/15/30, R76)
    val entryLimit: Double,         // цена лимитного входа (B1 — ретест-зона; B2 S1 — может быть маркет)
    val marketEntry: Boolean,       // R212: всегда false — все входы лимитом (F9); лимит снимается через 30 мин
    val stopLoss: Double,           // SL модели (1H-закрытие за ним — выход, §6.6)
    val tp1: Double, val tp2: Double, val tp3: Double,   // B2: tp2/tp3 = 0
    val tp1Frac: Double, val tp2Frac: Double, val tp3Frac: Double, // 0.40/0.35/0.25 (B1); B2: 1/0/0 или 0.5 + раннер
    val rrTp1: Double,
    val rrLadder: Double = 0.0,     // R81: R:R лестницы 40/35/25 (взвешенная цель; Б1)
    val funding: Double,
    val signalTfMin: Int = 15,      // R76: таймфрейм слежения, породивший сигнал (5/15/30)
    val trailMode: TrailMode,
    val phase: Int,                 // фаза монеты 0–3 (§8.1)
    val score: Int,                 // сортировка/пуши (класс + контекст)
    val validUntilMs: Long,         // годность сигнала
    val autoAllowed: Boolean,       // все гейты §6.5/§7.4 пройдены
    val blockReasons: List<String>, // почему авто-вход запрещён (для карточки)
    val recs: List<String>,         // все рекомендации ТЗ для исполнения (RU)
    val createdAtMs: Long,
    val description: String,
    // ---- R86: Блок 3 «Разворотный скальпер» (0 — не задано; старые снапшоты читаются с дефолтами) ----
    val expectedHoldMs: Long = 0L,      // ожидаемая отработка, мс (медиана длительности ног × ТФ)
    val expectedRangePct: Double = 0.0, // целевой ход, % (медиана амплитуды ног)
    val timeStopMs: Long = 0L,          // ДЛИТЕЛЬНОСТЬ тайм-стопа Б3 от входа, мс; 0 — без тайм-стопа
    // ---- R294-Б: Б4 «ВЫНОС-ЛИМИТ» — профиль риск-лестницы ("" — не Б4/legacy) ----
    val b4Profile: String = "",         // имя профиля (ДЕФ/БАЗА/АТАКА) для атрибуции
) {
    val isLong: Boolean get() = side == Side.BUY
    val riskPct: Double get() =
        if (entryLimit > 0) abs(entryLimit - stopLoss) / entryLimit * 100.0 else 0.0
    val tp1Pct: Double get() =
        if (entryLimit > 0) abs(tp1 - entryLimit) / entryLimit * 100.0 else 0.0
}

enum class TrailMode(val ruName: String) {
    NONE("без трала"),
    // R281 «ИГНИЦИЯ»: трал измеренного контура Б2 (плечо +0.25% → 0.08% от пика).
    // Legacy-строка "S1_TRAIL" (0.3/0.15) остаётся только в старых ордерах —
    // исполнительные ветки движков читают обе (миграция персиста, не заплатка).
    IGNITION("трал после +0.25%, дистанция 0.08%"),
    S2_RUNNER("после TP: 50% фикс, Б/У + трал"),
    LOWS_1H("(legacy R76–R94) после TP2 — трал по лоям 1H"),
    R3_TRAIL("(legacy R86–R94) после TP1: 50% фикс, Б/У + трал по пивотам ТФ"),
    // R95: единая доктрина выхода для Б1 и Б3 — касание TP3 активирует
    // скользящий стоп-ордер (следование за ценой, закрытие по лучшей цене);
    // трал по лоям 1H после TP2 удалён запросом пользователя.
    TP3_TRAIL("после TP3 — скользящий стоп-ордер (R95)"),
}

/**
 * Хранилище АКТУАЛЬНЫХ сигналов сканера (R71, ТЗ «сканер точек
 * входа — антиманипуляция») между проходами. Заменяет пивотную модель
 * ReversalSignal: сигнал — это заявка с условиями действия из ТЗ, она живёт,
 * пока не наступило одно из событий инвалидации:
 *
 *  1. Годность — истёк validUntilMs сигнала (Блок 1: 3ч от подтверждённого
 *     возврата, §6.4; Блок 2: окно сетапа 15–45 мин, §7.3);
 *  2. Слом модели — живая цена пробила МОДЕЛЬНЫЙ стоп (R117: SL-страховка
 *     удалена, линия инвалидации одна — стоп модели стратегии):
 *     прокол модельного SL тиком НЕ инвалидирует сигнал Блока 1 (§6.6:
 *     повторный свип — действий нет; инвалидация — закрытием 1H, её отслеживает
 *     движок на следующем проходе через пересчёт фазы);
 *  3. Цель — цена достигла TP1 без нас: идея отработала, повторный вход —
 *     погоня (§6.4 класс ПОЗДНО → вход запрещён);
 *  4. Погоня — цена ушла от лимитного входа дальше 1.0×ATR1h в сторону
 *     сделки (порог ПОЗДНО §6.4);
 *  5. Перевыпуск — свежий сигнал того же symbol|side|block с новым событием
 *     свипа заменяет старый (структура обновилась).
 *
 * Потокобезопасность: CopyOnWriteArrayList + синхронизация на объекте —
 * читатели (UI) никогда не блокируются, писатель (проход сканера) один.
 */
object SignalStore {

    /** Потолок возраста сигнала ПО БЛОКУ (аудит v4.86, А1): годность Б1 = 3 ч
     *  (B1_VALID_AFTER_RETURN_MS), Б3 = до 6 ч (timeStopMs) — единый 1-часовой
     *  стор убивал их задолго до validUntilMs и лишал AutoWatch окна ретеста.
     *  Б2 — 2 ч (максимум по S2). Потолок — страховка; основной срок — validUntilMs. */
    /**
     * R121 (Д-4): потолок масштабирован ТФ сигнала. После R120 годность Б1 на
     * 4H/12H = 12/36 ч, а фиксированные 3.5 ч убивали сигнал задолго до
     * validUntilMs (AutoWatch терял окно ретеста); у Б2 окно S1 = (2×ТФ+5) мин
     * и на старших ТФ превышает 2ч10м. На 1H/15м значения прежние.
     */
    fun maxAgeMs(block: SignalBlock, signalTfMin: Int = 60): Long = when (block) {
        SignalBlock.B1 -> maxOf(3L * 3_600_000L + 30L * 60_000L,   // 3.5 ч (1H)
            maxOf(1, signalTfMin / 60) * 3L * 3_600_000L + 30L * 60_000L)
        SignalBlock.B2 -> maxOf(2L * 3_600_000L + 10L * 60_000L,   // 2 ч 10 мин
            (2L * signalTfMin + 20L) * 60_000L)
        SignalBlock.B3 -> 6L * 3_600_000L + 30L * 60_000L   // 6.5 ч
        SignalBlock.B4 -> 2L * 3_600_000L + 30L * 60_000L   // R284: 2.5 ч (тайм-бокс 90м + лимит 30м)
    }

    /** Погоня: цена ушла от входа дальше 1.0×ATR1h — сигнал инвалидируется (§6.4 ПОЗДНО). */
    const val CHASE_ATR_MULT = 1.0

    private val items = CopyOnWriteArrayList<EntrySignal>()

    /** Текущее содержимое (снимок, отсортирован по score). */
    val signals: List<EntrySignal>
        get() = items.sortedByDescending { it.score }

    /**
     * Главная точка: слить свежий проход сканера с живыми сигналами.
     *
     * @param fresh     сигналы, эмитированные текущим проходом сканера
     * @param live      живая цена по символу (0/отсутствует — ценовые проверки пропускаются)
     * @param nowMs     текущее время
     * @return актуальный список после слияния (сортировка по score)
     */
    @Synchronized
    fun update(
        fresh: List<EntrySignal>,
        live: Map<String, Double>,
        nowMs: Long,
    ): List<EntrySignal> {
        // Шаг 1: вычесть мёртвое из текущего хранилища.
        items.removeAll { !isActual(it, live[it.symbol] ?: 0.0, nowMs) }
        // Шаг 2: свежие сигналы — добавить; перевыпуск symbol|side|block заменяет старое.
        fresh.forEach { sig ->
            items.removeAll {
                it.symbol == sig.symbol && it.side == sig.side && it.block == sig.block
            }
            // Не воскрешаем мгновенно мёртвый сигнал (структура уже сломана живой ценой).
            if (isActual(sig, live[sig.symbol] ?: 0.0, nowMs)) items += sig
        }
        return signals
    }

    /** Точечная инвалидация по живой цене (можно звать между проходами). */
    @Synchronized
    fun prune(live: Map<String, Double>, nowMs: Long) {
        items.removeAll { !isActual(it, live[it.symbol] ?: 0.0, nowMs) }
    }

    @Synchronized
    fun clear() = items.clear()

    /**
     * Восстановление снапшота после перезапуска приложения: загружаются только
     * ещё актуальные сигналы (годность/стоп/цель/погоня — по известным живым
     * ценам). Конфликт symbol|side|block решается в пользу более свежего
     * события свипа (в т.ч. уже лежащего в памяти).
     */
    @Synchronized
    fun restore(
        saved: List<EntrySignal>,
        live: Map<String, Double>,
        nowMs: Long,
    ): List<EntrySignal> {
        saved.forEach { sig ->
            if (!isActual(sig, live[sig.symbol] ?: 0.0, nowMs)) return@forEach
            val existing = items.firstOrNull {
                it.symbol == sig.symbol && it.side == sig.side && it.block == sig.block
            }
            if (existing == null || existing.pierceTimeMs < sig.pierceTimeMs) {
                items.removeAll {
                    it.symbol == sig.symbol && it.side == sig.side && it.block == sig.block
                }
                items += sig
            }
        }
        return signals
    }

    // ---------------- Инвалидация ----------------

    private fun isActual(sig: EntrySignal, livePrice: Double, nowMs: Long): Boolean {
        // 1. Годность сигнала (окно сетапа из ТЗ) + потолок возраста ПО БЛОКУ (А1).
        if (sig.validUntilMs > 0 && nowMs > sig.validUntilMs) return false
        if (nowMs - sig.createdAtMs > maxAgeMs(sig.block, sig.signalTfMin)) return false
        if (livePrice <= 0.0) return true  // нет живой цены — ценовые проверки off
        val isLong = sig.side == Side.BUY
        // 2. Слом модели: пробит МОДЕЛЬНЫЙ стоп стратегии (R117).
        val hard = sig.stopLoss
        if (hard > 0 && isLong && livePrice <= hard) return false
        if (hard > 0 && !isLong && livePrice >= hard) return false
        // 3. Цель TP1 достигнута без нас — идея отработала.
        if (sig.tp1 > 0) {
            if (isLong && livePrice >= sig.tp1) return false
            if (!isLong && livePrice <= sig.tp1) return false
        }
        // 4. Погоня: ушли дальше CHASE_ATR_MULT×ATR1h от входа в сторону сделки.
        // R275 «ПОГОНЯ»: гейт НЕПРИМЕНИМ к Б1 (resting-лимитная доктрина).
        // Доказательство исчерпания R274 по определению наступает, когда цена
        // уже ушла за уровень ≥0.3×ATR, а вход Б1 — глубокий лимит R134 (50%
        // ноги выноса): дистанция живой цены от входа в момент доказательства
        // = 0.5×глубина + дисплейсмент > 1.0×ATR практически при любой
        // типичной глубине выноса (p50 1.2% при ATR1h ~0.4%) — сигнал
        // РОЖДАЛСЯ мёртвым: update() отбрасывал его («не воскрешаем мгновенно
        // мёртвый»), он не попадал ни в ленту, ни в журнал (newSigs считаются
        // из merged), ни в onNewSignals (авто-вход читает merged) — контур
        // выглядел мёртвым при исправном доказательстве (жалоба штаба 30.09:
        // «ни одного сигнала после обновления — так не может быть по
        // природе»; штаб прав, это конструктивный конфликт контуров, не
        // природа). «Погоня запрещена» (§6.4) для Б1 исполняется
        // конструктивно без этого гейта: маркет-входа нет вовсе, лимит ждёт
        // возврата цены 30 мин и честно экспирирует (§6.5), AutoWatch №6
        // ЖДЁТ возврата, а не гонится. Для Б2/Б3 (вход маркетом у уровня)
        // гейт сохранён полностью.
        // R282: ИГНИЦИЯ (Б2) — та же resting-лимитная доктрина, что Б1:
        // заявка СТОИТ на пробитом уровне и ждёт ретест 30 мин (R281).
        // Пробой импульсом ≥1×ATR1h — норма контура (тело ≥1×ATR5m,
        // дисплейсмент), поэтому chase-гейт убивал сигнал при уходе цены и
        // воскрешал при возврате → флап «новый сигнал» ×3 за 68 с (MRVL,
        // журнал 02.10) и дёргание AutoWatch. «Погони» здесь нет по
        // конструкции: маркет-входа нет, лимит экспирирует сам.
        if (sig.block != SignalBlock.B1 && sig.trailMode != TrailMode.IGNITION) {
            val entryRef = if (sig.entryLimit > 0) sig.entryLimit else sig.levelPrice
            if (entryRef > 0 && sig.atr1h > 0) {
                val chaseAbs = CHASE_ATR_MULT * sig.atr1h
                if (isLong && livePrice - entryRef > chaseAbs) return false
                if (!isLong && entryRef - livePrice > chaseAbs) return false
            }
        }
        return true
    }
}
