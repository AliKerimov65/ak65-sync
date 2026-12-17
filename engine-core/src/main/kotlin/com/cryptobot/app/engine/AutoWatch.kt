package com.cryptobot.app.engine

import com.cryptobot.app.scanner.SignalStore

/**
 * R91: АВТОНАБЛЮДЕНИЕ АВТО-ВХОДА — независимый контур решений по каждому
 * блоку (замена схемы «авто-вход только в момент рождения сигнала»).
 *
 * Аудит R91: раньше движок исполнял сигнал ОДИН РАЗ при появлении
 * (processedSignals-дедуп); сигнал жил в сторе до часа, но когда цена ПОЗЖЕ
 * заходила в зону лимитного входа — «действий на авто-вход не было».
 * Теперь каждый проход сканера и каждые 30 с (сторожок) все актуальные
 * сигналы переоцениваются по ЖИВОЙ цене, и при соблюдении условий блока
 * выполняется запуск.
 *
 * Модуль ЧИСТЫЙ (без IO): движок передаёт снимок сигнала + живую цену,
 * получает решение; префсы, памп-фильтр, мьютекс символа и троттлинг —
 * на стороне движка (ScannerOrderEngine).
 */
object AutoWatch {

    /** R388: константа переехала сюда из удалённого TwoBlockEngine —
     *  ИДЕАЛЬНО Б3: цена ≤ 0.3×ATR(ТФ) от зоны ретеста. */
    const val B3_RETEST_ZONE_ATR = 0.3

    /** Состояние наблюдения по сигналу — публикуется в UI (карточка сигнала). */
    enum class WatchState { WATCHING, READY, TRIGGERED, REJECTED }

    /** Статус наблюдения для UI: состояние + пояснение + ордер (после входа). */
    data class WatchStatus(
        val state: WatchState,
        val detail: String,
        val atMs: Long,
        val orderId: String = "",
    )

    /** Снимок сигнала для чистой оценки (поля EntrySignal, без зависимости от сканера). */
    data class Input(
        val id: String,
        val symbol: String,
        val isLong: Boolean,
        val block: String,              // "B1" | "B2" | "B3"
        // R166 (П5): класс входа на эмиссии — «EARLY» переводит контур в отложенный режим
        // (resting-ордер не ставится; огонь только из живой зоны лимита)
        val entryClass: String = "IDEAL",
        val marketEntry: Boolean,
        val entryLimit: Double,
        val stopLoss: Double,
        val tp1: Double,
        val atr1h: Double,
        // R117: ATR рабочего ТФ блока — зона авто-входа Б3 считается по
        // СОБСТВЕННОЙ полосе ИДЕАЛЬНО стратегии (0.3×ATR ТФ, §2.4)
        val atrTf: Double = 0.0,
        val validUntilMs: Long,
        val autoAllowed: Boolean,
        val firstBlockReason: String,   // первая причина запрета авто-входа (для пояснения)
        // R91: вся лестница — гейт живого R:R ВЗВЕШЕННЫЙ по долям ступеней
        // (§6.5: норма Б1 относится к лестнице устава R377 (50/50), а не к одному TP1)
        val tp2: Double = 0.0,
        val tp3: Double = 0.0,
        val tp1Frac: Double = 1.0,
        val tp2Frac: Double = 0.0,
        val tp3Frac: Double = 0.0,
        // R272 (столп 3): экстремум ПЕРВОГО выноса — линия тик-инвалидации Б1:
        // второй прокол пробил её → манипуляция продолжается, наблюдение
        // отменяется по ТИКУ, не дожидаясь закрытия бара за стопом модели
        val sweepExtremum: Double = 0.0,
    )

    /** Решение контура наблюдения. */
    sealed class Decision {
        /** Условия блока соблюдены — запускать авто-вход. */
        data class Fire(val reason: String) : Decision()

        /** Условия ещё не наступили — продолжаем наблюдение (пояснение для UI). */
        data class Wait(val detail: String) : Decision()

        /** Модель отменена — наблюдение завершено (сигнал остаётся для ручного старта). */
        data class Reject(val reason: String) : Decision()
    }

    /**
     * Допуск цены в зону лимитного входа — СВОЙ у каждого блока (R117).
     *  Б3 «Разворотный скальпер»: полоса ИДЕАЛЬНО своей стратегии §2.4 —
     *    max(0.3×ATR(ТФ блока), 0.05% входа). Аудит R117: прежний общий допуск
     *    0.05×ATR1h был в 1.5–3 раза УЖЕ полосы ИДЕАЛЬНО (ТФ Б3 = 5/15/30 мин)
     *    — сигнал класса ИДЕАЛЬНО висел в «ждём зону» и авто-вход не
     *    срабатывал. Теперь класс ИДЕАЛЬНО ⇒ запуск (при прочих живых гейтах).
     *  Б2: прежний max(0.05×ATR1h, 0.05% входа).
     *  Б1 (R134): лимит теперь глубокий (50% ноги выноса) — полоса ПОСТАНОВКИ
     *    resting-лимита расширена до max(0.5×ATR1h, 0.05%): ордер встаёт в
     *    стакан ЗАРАНЕЕ и ловит быстрый прокол к входу. Экономика сделки
     *    определяется ценой ЛИМИТА, а не живой ценой в момент постановки.
     */
    fun zoneTolerance(block: String, entryLimit: Double, atr1h: Double,
                      atrTf: Double = 0.0): Double =
        if (block == "B3" && atrTf > 0)
            maxOf(B3_RETEST_ZONE_ATR * atrTf,
                entryLimit * 0.0005)
        else if (block == "B1") maxOf(1.0 * atr1h, entryLimit * 0.0005)
        // R134; R208 (RC+1): зона 0.5→1.0×ATR1h — глубокий лимит 50% ноги при
        // узкой зоне получал филы преимущественно при adverse selection
        // (аудит Б1, находка P0-1)
        else maxOf(0.05 * atr1h, entryLimit * 0.0005)

    /**
     * Оценка сигнала по живой цене. Порядок проверок — от терминальных
     * (отмена модели) к рабочим (ожидание зоны). Независимость блоков:
     * нормы R:R и класс входа берутся из профиля СВОЕГО блока.
     */
    fun evaluate(inp: Input, livePrice: Double, nowMs: Long): Decision {
        val dir = if (inp.isLong) 1.0 else -1.0

        // 1. Гейты ТЗ на уровне сигнала. R273 «ЕДИНОНАЧАЛИЕ»: для Б1 —
        // недостижимый инвариант (единый контур отбора эмитирует только
        // подтверждённые сигналы с autoAllowed=true); рабочая проверка
        // контуров Б2/Б3 (их доктрина R81 видимости кандидатов сохранена).
        if (!inp.autoAllowed)
            return Decision.Reject("авто-вход запрещён гейтами блока: " +
                inp.firstBlockReason.ifBlank { "условия ТЗ не пройдены" })

        // 2. Годность сигнала
        if (nowMs > inp.validUntilMs)
            return Decision.Reject("сигнал истёк (годность до момента входа не продлена)")

        // 3. Живая цена обязана присутствовать
        if (livePrice <= 0)
            return Decision.Wait("ожидание живой цены ${inp.symbol}")

        // 4. Стоп МОДЕЛИ пробит — модель отменена (линия инвалидации одна —
        //    модельный стоп стратегии, как в SignalStore; R208: биржевая
        //    страховка Б1 1.3× стоит ЗА ним и логику отмены модели не меняет)
        if (inp.stopLoss > 0 && (livePrice - inp.stopLoss) * dir <= 0)
            return Decision.Reject("стоп модели ${fmtP(inp.stopLoss)} пробит — модель отменена")

        // 4б. R272 (столп 3): второй прокол пробил экстремум ПЕРВОГО выноса —
        //    манипуляция продолжается. Линия ВЫШЕ стопа модели (стоп глубже за
        //    буфером): снятие по тику не даёт поставить/держать лимит в коридоре
        //    активного второго прохода (не дожидаясь закрытия бара).
        if (inp.block == "B1" && inp.sweepExtremum > 0 &&
            (livePrice - inp.sweepExtremum) * dir <= 0)
            return Decision.Reject("второй прокол пробил экстремум первого выноса " +
                "${fmtP(inp.sweepExtremum)} — манипуляция продолжается, наблюдение отменено по тику (R272)")

        // 5. TP1 уже взят без нас — поздно
        if (inp.tp1 > 0 && (livePrice - inp.tp1) * dir >= 0)
            return Decision.Reject("цель TP1 ${fmtP(inp.tp1)} уже достигнута без позиции")

        // 6. Погоня: цена ушла в сторону сделки дальше CHASE_ATR_MULT×ATR1h —
        //    ждём возврата в зону (как в SignalStore.isActual)
        val entry = inp.entryLimit
        if (entry > 0 && inp.atr1h > 0 &&
            (livePrice - entry) * dir > SignalStore.CHASE_ATR_MULT * inp.atr1h)
            return Decision.Wait("цена ушла от входа ${fmtP(entry)} — ждём возврата, погони нет")

        // 7. R135 (запрос пользователя): ЛИМИТНЫЙ вход — НЕМЕДЛЕННАЯ постановка
        //    resting-ордера, пока время входа не наступило: активный сигнал →
        //    лимит ждёт в стакане и ловит прокол к входу (снятие по экспирации
        //    — в движке). Если цена ПРОШЛА за вход без нас (dev < −tol) — ждём
        //    возврата: лимит там маркетабелен (taker), запрещён доктриной.
        val zoneTol = zoneTolerance(inp.block, entry, inp.atr1h, inp.atrTf)
        val dev = if (entry > 0) (livePrice - entry) * dir else 0.0
        if (!inp.marketEntry && entry > 0 && dev < -zoneTol)
            return Decision.Wait("цена ушла за лимит входа ${fmtP(entry)} без нас — " +
                "ждём возврата к лимиту (сейчас ${fmtP(livePrice)})")
        // R212 (F3): страж маркетабельности — живая цена уже ЗА лимитом (буфер
        // проторговки paper-филла 0.02%): новый ордер был бы taker в момент
        // постановки → не ставим, ждём переэмиссии со свежим уровнем. Чёрн
        // 21.09: филлы за 1–3 с в устаревший лимит, стопы за 4–37 с после него.
        if (!inp.marketEntry && entry > 0 && dev < -entry * 0.0002)
            return Decision.Wait("цена ${fmtP(livePrice)} уже за лимитом ${fmtP(entry)} — " +
                "лимит маркетабелен, новый ордер не ставится; ждём переэмиссии сигнала (R212-F3)")
        val restingEarly = !inp.marketEntry && entry > 0 && dev > zoneTol
        // R166 (П5): «РАНО» — отложенный вход: ордер resting НЕ ставится; огонь возможен
        // только из живой зоны лимита (проверки 4–8 ниже уже идут по живой цене)
        if (inp.entryClass == "EARLY") {
            if (inp.marketEntry || entry <= 0) return Decision.Wait("класс «РАНО» при рыночном входе — " +
                "авто-вход ждёт переэмиссии сигнала с подтверждённым уровнем (R166 П5)")
            if (restingEarly) return Decision.Wait("класс «РАНО»: цена " + fmtP(livePrice) +
                " ещё не вернулась в зону лимита " + fmtP(entry) + " — отложенный вход ждёт (R166 П5)")
        }

        // 8. Живой R:R ЛЕСТНИЦЫ (взвешенный долями ступеней) — независимая
        //    норма блока (R91): §6.5 задаёт норму для лестницы устава (Б1 — R377 50/50),
        //    одиночный TP1 её не отражает — гейт по TP1 блокировал бы Б1
        // R134: для ЛИМИТНЫХ входов RR оценивается по цене ЛИМИТА — экономика
        // сделки фиксирована ордером; живой RR от цены ВЫШЕ входа занижен и
        // ошибочно резал постановку глубокого лимита Б1 (скрин-аудит: план
        // 0.64 по лимиту vs 0.25 по живой). Для маркет-входов (Б2 S1) —
        // по живой цене, как прежде.
        val rrRef = if (inp.marketEntry || entry <= 0) livePrice else entry
        val risk = (rrRef - inp.stopLoss) * dir
        if (inp.stopLoss > 0 && risk <= 0)
            return Decision.Reject("стоп ${fmtP(inp.stopLoss)} за ценой входа — структура сломана")
        val rr = ladderRr(inp, rrRef, risk, dir)
        // R377 «Б1-ГЕОМЕТРИЯ» (устав B1Charter): экономический гейт Б1 живёт
        // в buildB1 (RR до противоположного пула ≥ RR_GEO_MIN при рождении
        // сигнала — нет геометрии, нет сделки). Здесь — санити-пол лестницы
        // 50%×1R + 50%×пул: конструктивно ≥ 1.25, пол ловит только сломанную
        // геометрию. Геометрического капа дистанции стопа нет: USDT-риск
        // ограничен сайзингом ScannerRisk (двойной счёт риска упразднён R375).
        if (inp.block == "B1") {
            if (rr < B1Charter.RR_GEO_LADDER_MIN)
                return Decision.Wait("R:R лестницы ${"%.2f".format(rr)} < санити-пола " +
                    "${B1Charter.RR_GEO_LADDER_MIN} — геометрия сделки сломана (устав R377)")
        } else {
            val rrMin = BlockProfiles.minRrAuto(inp.block)
            if (rr < rrMin)
                return Decision.Wait("R:R лестницы ${if (inp.marketEntry) "по живой цене" else "по лимиту"} " +
                    "${"%.2f".format(rr)} < нормы блока $rrMin — ждём улучшения цены входа")
        }

        // 9. Все условия соблюдены
        return Decision.Fire(
            if (inp.marketEntry) "рыночный вход: условия блока соблюдены (R:R ${"%.2f".format(rr)})"
            else if (restingEarly) "сигнал активен, время входа не наступило — " +
                "resting-лимит @ ${fmtP(entry)} выставлен заранее (R135; R:R по лимиту ${"%.2f".format(rr)})"
            else if (inp.entryClass == "EARLY") "класс «РАНО» подтверждён живой ценой: " +
                "${fmtP(livePrice)} пришла в зону лимита ${fmtP(entry)} " +
                "(R:R ${"%.2f".format(rr)}) — отложенный авто-вход (R166 П5)"
            else "цена ${fmtP(livePrice)} в зоне лимитного входа ${fmtP(entry)} " +
                "(R:R ${"%.2f".format(rr)}) — авто-вход")
    }

    /**
     * Взвешенный R:R лестницы от живой цены: Σ fracᵢ×(TPᵢ−цена)×dir / риск.
     * Ступени без цены/доли не участвуют (Б2 — одна цель, вес = frac TP1).
     */
    fun ladderRr(inp: Input, livePrice: Double, risk: Double, dir: Double): Double =
        ladderRr(inp.tp1, inp.tp2, inp.tp3, inp.tp1Frac, inp.tp2Frac, inp.tp3Frac,
            livePrice, risk, dir)

    /** Перегрузка по полям — для карточки сигнала (UI) и тестов. */
    fun ladderRr(tp1: Double, tp2: Double, tp3: Double,
                 f1: Double, f2: Double, f3: Double,
                 livePrice: Double, risk: Double, dir: Double): Double {
        if (risk <= 0) return 0.0
        var w = 0.0
        if (tp1 > 0 && f1 > 0) w += f1 * (tp1 - livePrice) * dir
        if (tp2 > 0 && f2 > 0) w += f2 * (tp2 - livePrice) * dir
        if (tp3 > 0 && f3 > 0) w += f3 * (tp3 - livePrice) * dir
        return w / risk
    }

    private fun fmtP(v: Double): String =
        if (v >= 100) "%.2f".format(v) else if (v >= 1) "%.4f".format(v) else "%.6f".format(v)
}
