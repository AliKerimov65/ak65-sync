package com.cryptobot.app.engine

import com.cryptobot.app.data.ScannerOrder
import com.cryptobot.app.data.ScannerOrderStatus

/**
 * R66→R76: аудит сканера и эффективности бота с РЕКОМЕНДАЦИЯМИ для доработки —
 * отдельный блок вкладки AlgoTrading. Перенастроен на текущий сканер (R86: три блока);
 * алгоритм R76: таймфреймы слежения 5/15/30 мин (с автовыбором), безубыток
 * после TP1, тайм-стопы удалены.
 *
 * Два независимых разреза:
 *  - [auditScanner]: здоровье конвейера сканирования — честная воронка
 *    (тикеры → ликвидные → глубокий анализ → сетапы → сигналы, включая ступень
 *    «отсеяно гейтами авто-входа» R76), гистограмма причин отказов жёстких
 *    гейтов, диагноз «почему тихо» с рекомендациями;
 *  - [auditEffectiveness]: итоги торговли — PF/винрейт/матожидание, серии
 *    «вынос→SL» (история), быстрые потери, досягаемость TP1, затяжные
 *    убыточные сделки — каждая находка сопровождается конкретной
 *    рекомендацией.
 *
 * Чистая JVM-логика без Android-зависимостей — покрыта unit-тестами.
 *
 * R286: рекомендации переведены на единый контур (R284) — советы по
 * упразднённым настройкам (ручной порог score, суточные лимиты блоков,
 * почасовая автокоррекция TP) заменены контурными механизмами: карантин
 * ячеек маршрутизатора, слоты K, дневной стоп −5% UTC, ML-вето.
 */
object ScannerAuditor {

    enum class Level { OK, WARN, CRIT }

    data class AuditItem(
        val level: Level,
        val area: String,            // «Сканер» | «Эффективность»
        val text: String,
        val recommendation: String? = null,
    )

    /** Снимок воронки последнего прохода (+ настройка глубины для сверки). */
    data class FunnelStats(
        val totalScanned: Int,
        val afterLiquidity: Int,
        val attempted: Int,
        val setups: Int,
        val signals: Int,
        val depthSetting: Int,
    )

    // ---------------- Аудит сканера ----------------

    fun auditScanner(f: FunnelStats, rejections: List<String>): List<AuditItem> {
        val out = mutableListOf<AuditItem>()
        val area = "Сканер"

        if (f.attempted <= 0) {
            out += AuditItem(Level.CRIT, area,
                "Глубокий анализ не выполнялся (0 пар за проход)",
                "Проверьте сеть и настройку глубины — без глубокого анализа сигналов не будет")
            return out
        }
        // Фактическая глубина против настройки (честность R64)
        if (f.afterLiquidity < f.depthSetting)
            out += AuditItem(Level.WARN, area,
                "Ликвидных пар ${f.afterLiquidity} < настройки глубины ${f.depthSetting} — " +
                    "фактическая глубина ограничена рынком (фильтр оборота ≥ 2M USDT)",
                "Это честный предел рынка: повышать настройку выше числа ликвидных пар бессмысленно")
        else
            out += AuditItem(Level.OK, area,
                "Глубина соответствует настройке: ${f.attempted} пар из ${f.depthSetting}")

        // Конверсия сетапов в сигналы
        when {
            f.setups > 0 && f.signals == 0 ->
                out += AuditItem(Level.WARN, area,
                    "Сетапы найдены (${f.setups}), но сигналов 0 — ворота отсекают всех кандидатов",
                    "Проверьте режим фильтра BTC 1h (механика Блока 1) — возможно, фильтрация избыточно строга")
            f.signals == 0 ->
                out += AuditItem(Level.OK, area,
                    "Свип-разворотов на рынке нет — «тишина» честна, это норма реверс-стратегии")
            else ->
                out += AuditItem(Level.OK, area,
                    "Конверсия прохода: ${f.attempted} пар → ${f.setups} сетапов → ${f.signals} сигналов")
        }

        // Гистограмма причин отказов — доминирующая причина с рекомендацией
        if (rejections.isNotEmpty()) {
            val top = rejections
                .groupBy { reasonOf(it) }
                .mapValues { it.value.size }
                .maxByOrNull { it.value }
            if (top != null && top.value >= 3) {
                val share = top.value.toDouble() / rejections.size
                val rec = when {
                    top.key.contains("BTC") ->
                        "Доминируют отказы по фильтру BTC 1h (${pct(share)} отказов) — " +
                            "рассмотрите режим SOFT (штраф вместо вето) или OFF на вкладке AlgoTrading"
                    top.key.contains("score", true) || top.key.contains("скор", true) ->
                        "Доминируют отказы по score (${pct(share)}) — балльных порогов нет: " +
                            "score лишь сортировка сигналов, отказ ставят гейты качества события (штатно)"
                    top.key.contains("состарился") ->
                        "Доминируют «свип состарился» (${pct(share)}) — рынок медленный; " +
                            "короче интервал авто-сканирования ловит свежие свипы"
                    top.key.contains("ловушк", true) ->
                        "Доминируют отказы-«ловушки» (${pct(share)}) — антиманипуляционные " +
                            "фильтры работают штатно, менять не требуется"
                    else -> null
                }
                out += AuditItem(
                    if (rec != null && top.key.contains("BTC")) Level.WARN else Level.OK,
                    area,
                    "Топ-причина отказов: «${top.key}» — ${top.value} из ${rejections.size}",
                    rec)
            }
        }
        return out
    }

    /** Ключ группировки причины отказа: текст до первой скобки/двоеточия с числами. */
    private fun reasonOf(line: String): String =
        line.substringAfter("🚫 ").substringAfter(": ")
            .replace(Regex("\\d+([.,]\\d+)?"), "N")
            .substringBefore(" | ").take(60).trim()

    // ---------------- Аудит эффективности ----------------

    /** Минимум закрытых для статистических выводов. */
    const val MIN_CLOSED = 6

    fun auditEffectiveness(closed: List<ScannerOrder>): List<AuditItem> {
        val area = "Эффективность"
        val hist = closed.filter { it.closedAt > 0 }
            .filter { o -> o.events.none { ev -> ev.contains("(оценка)") } }
            .sortedByDescending { it.closedAt }
            .take(30)   // окно последних закрытых ордеров
        val n = hist.size
        if (n < MIN_CLOSED)
            return listOf(AuditItem(Level.OK, area,
                "Закрытых ордеров $n (< $MIN_CLOSED) — выборка мала, аудит будет точнее после $MIN_CLOSED+ закрытий"))

        val out = mutableListOf<AuditItem>()
        val wins = hist.count { it.netPnl > 0 }
        val winRate = wins.toDouble() / n
        val winSum = hist.filter { it.netPnl > 0 }.sumOf { it.netPnl }
        val lossSum = -hist.filter { it.netPnl < 0 }.sumOf { it.netPnl }
        val pf = if (lossSum > 0) winSum / lossSum else Double.POSITIVE_INFINITY
        val expectancy = (winSum - lossSum) / n
        // R71: анти-вынос эскалация удалена (§6.6) — счётчики проб у новых
        // ордеров всегда 0; метрика «вынос→SL» жива только для истории.
        val probeSl = hist.count {
            it.status == ScannerOrderStatus.CLOSED_SL && it.softProbes + it.hardProbes >= 3 }
        val probeSlRate = probeSl.toDouble() / n
        val fastLossRate = hist.count {
            it.status == ScannerOrderStatus.CLOSED_SL &&
                it.closedAt - it.createdAt < 15 * 60_000L }.toDouble() / n
        val tp1Hits = hist.count { o ->
            val tp1 = o.tp1Price
            when {
                tp1 == null || tp1 <= 0 -> o.closedFraction >= ScannerRisk.TP1_FRAC - 0.05
                o.avgAdds == 0 && (o.tpMaxSeen > 0 || o.tpMinSeen > 0) ->
                    if (o.isLong) o.tpMaxSeen >= tp1 else o.tpMinSeen > 0 && o.tpMinSeen <= tp1
                o.avgAdds == 0 && (o.maxSeenPrice > 0 || o.minSeenPrice > 0) ->
                    if (o.isLong) o.maxSeenPrice >= tp1
                    else o.minSeenPrice > 0 && o.minSeenPrice <= tp1
                else -> o.closedFraction >= ScannerRisk.TP1_FRAC - 0.05
            }
        }
        val tp1Rate = tp1Hits.toDouble() / n

        // 1. Главный вердикт: PF и матожидание
        when {
            pf < 1.0 ->
                out += AuditItem(Level.CRIT, area,
                    "Бот в минусе: profit factor ${fmtPf(pf)}, матожидание ${fmt(expectancy)} USDT на сделку",
                    "Переведите BTC-фильтр Блока 1 в HARD и/или включите ML-вето в панели " +
                        "контура; просевшие ячейки маршрутизатор уведёт в карантин сам")
            pf < 1.3 ->
                out += AuditItem(Level.WARN, area,
                    "Запас прочности мал: profit factor ${fmtPf(pf)}, винрейт ${pct(winRate)}",
                    "Риск на сделку задаёт маршрутизатор (общий процент в панели контура); " +
                        "дайте ячейкам набрать опыт — отбор идёт по замеренному матожиданию")
            else ->
                out += AuditItem(Level.OK, area,
                    "Статистика здорова: profit factor ${fmtPf(pf)}, винрейт ${pct(winRate)}, " +
                        "матожидание +${fmt(expectancy)} USDT")
        }
        // 2. Серии «вынос→SL»
        if (probeSlRate >= 0.4)
            out += AuditItem(Level.WARN, area,
                "Серии «вынос→SL» в ${pct(probeSlRate)} закрытий — стопы стояли в зоне охоты манипуляторов",
                "Метрика историческая (ордера до R71): тиковый прокол модельного стопа " +
                    "позицию не закрывает (§6.6); с R117 стоп один — модельный")
        // 3. Быстрые потери
        if (fastLossRate >= 0.35)
            out += AuditItem(Level.WARN, area,
                "Быстрые стопы (< 15 мин) в ${pct(fastLossRate)} закрытий — вход против импульса",
                "Отбор усилится сам: ячейки с отрицательным матожиданием уходят в карантин " +
                    "маршрутизатора; можно включить ML-вето в панели контура")
        // 4. Досягаемость TP1
        if (tp1Rate <= 0.3)
            out += AuditItem(Level.WARN, area,
                "TP1 достигается лишь в ${pct(tp1Rate)} закрытий — цели далеки от текущего рынка",
                "Цели профилей замерены на дистрибутивах рынка (R283); дождитесь свежих " +
                    "сетапов — отбор точек входа ведёт маршрутизатор по ячейкам опыта")
        // 5. Затяжные убыточные сделки (R76: тайм-стопов нет — позиция живёт
        // по стопу и целям; жизнь > 8 ч в минусе — признак слабой точки входа)
        val slowLoss = hist.count { o ->
            o.netPnl < 0 && o.closedAt - o.createdAt > 8 * 3_600_000L }
        if (slowLoss >= 3)
            out += AuditItem(Level.WARN, area,
                "Затяжные убыточные сделки (> 8 ч): $slowLoss из $n — точки входа отыгрываются медленно",
                "Смените таймфрейм блока (настройки сканера; режим «Авто» выберет " +
                    "ТФ по эффективности закрытых сделок «блок×ТФ»)")
        return out
    }

    // ---------------- R91: аудит авто-исполнения (контур автонаблюдения) ----------------

    /**
     * R91: аудит контура АВТОНАБЛЮДЕНИЯ авто-входа — воронка статусов
     * наблюдения по актуальным сигналам (WATCHING/READY/TRIGGERED/REJECTED)
     * с рекомендациями. Чистая функция от снимка статусов движка.
     * Ч-7 (R98): [contourOn] — честность при выключенном контуре: без флага
     * пустой снимок ложно утверждал, что «контур оценивает каждый проход».
     */
    fun auditAutoExec(statuses: Collection<AutoWatch.WatchStatus>,
                      contourOn: Boolean = true): List<AuditItem> {
        val area = "Авто-исполнение"
        if (!contourOn)
            return listOf(AuditItem(Level.OK, area,
                "Контур авто-исполнения выключен (мастер-выключатель сканера) — " +
                    "автонаблюдение сигналов не ведётся; запуск — только ручной из карточки сигнала"))
        if (statuses.isEmpty())
            return listOf(AuditItem(Level.OK, area,
                "Сигналов в автонаблюдении нет — контур оценивает каждый проход " +
                    "сканера и каждые 30 с, вход выполнится при соблюдении условий блока"))
        val out = mutableListOf<AuditItem>()
        val triggered = statuses.count { it.state == AutoWatch.WatchState.TRIGGERED }
        val ready = statuses.count { it.state == AutoWatch.WatchState.READY }
        val watching = statuses.count { it.state == AutoWatch.WatchState.WATCHING }
        val rejected = statuses.count { it.state == AutoWatch.WatchState.REJECTED }
        out += AuditItem(Level.OK, area,
            "Воронка наблюдения: $watching наблюдаются, $ready готовы, " +
                "$triggered авто-входов, $rejected отклонены (модель отменена)")
        if (triggered > 0)
            out += AuditItem(Level.OK, area,
                "Авто-вход выполнен по $triggered сигнал(ам) — запуск при соблюдении " +
                    "условий блока работает (R91)")
        // доминирующая причина отказов — кандидат на пересмотр рынка/настроек
        val rejReasons = statuses.filter { it.state == AutoWatch.WatchState.REJECTED }
            .groupBy { it.detail.substringBefore(":").take(40) }
            .maxByOrNull { it.value.size }
        if (rejected >= 3 && rejReasons != null)
            out += AuditItem(Level.WARN, area,
                "Топ-причина отмены моделей: «${rejReasons.key}» — ${rejReasons.value} из $rejected",
                "Массовая отмена моделей — признак сменившегося рынка; проверьте " +
                    "таймфрейм слежения и BTC-фильтр, либо дождитесь свежих сетапов")
        val readyHeld = statuses.filter {
            it.state == AutoWatch.WatchState.READY && it.detail.contains("отказ") }
        if (readyHeld.size >= 2)
            out += AuditItem(Level.WARN, area,
                "Условия соблюдены, но вход отклонён риск-гейтами у ${readyHeld.size} сигналов",
                "Причина — в деталях статуса на карточке сигнала: чаще всего занятые " +
                    "слоты K, дневной стоп −5% UTC или мьютекс символа — штатная защита " +
                    "диспетчера капитала контура")
        return out
    }

    /**
     * R98 (В-3): сторож убыточности авто-входа Блока 3. Если винрейт блока
     * падает ниже 15% на выборке ≥ 15 закрытых сделок — авто-вход Б3
     * системно убыточен в текущем режиме рынка: WARN с рекомендацией
     * выключить свитч авто Б3 до смены режима.
     */
    fun auditB3AutoLoss(closed: List<ScannerOrder>): List<AuditItem> {
        val hist = closed.filter { it.isB3 && it.entryFilled && it.closedAt > 0 }
            .sortedByDescending { it.closedAt }.take(30)
        if (hist.size < 15) return emptyList()
        val wr = hist.count { it.netPnl > 0 }.toDouble() / hist.size
        if (wr >= 0.15) return emptyList()
        return listOf(AuditItem(Level.WARN, "Эффективность",
            "Винрейт Блока 3: ${pct(wr)} на ${hist.size} последних закрытиях — авто-вход убыточен",
            "Авто-вход Блока 3 убыточен — выключите свитч авто Б3 до смены режима рынка"))
    }

    // ---------------- R91: аудит исполнения (стопы, тейк-профиты, закрытия) ----------------

    /** Проскальзывание закрытия за жёсткий стоп, доля от цены (как в OrderEffectAnalyzer). */
    private const val SL_SLIP = 0.0015

    /**
     * R91: аудит ИСПОЛНЕНИЯ — качество срабатывания стопов и тейк-профитов,
     * причины и результативность закрытий по блокам. Дополняет
     * [auditEffectiveness]: тот разрез — про статистику исходов, этот — про
     * МЕХАНИКУ исполнения (достижение целей без фиксации, проскальзывание
     * стопов, доминирующие причины закрытий, худший блок).
     */
    fun auditExecution(closed: List<ScannerOrder>): List<AuditItem> {
        val out = mutableListOf<AuditItem>()
        val hist = closed.filter { it.closedAt > 0 && it.entryFilled }
            .sortedByDescending { it.closedAt }.take(30)
        val n = hist.size
        if (n < MIN_CLOSED)
            return listOf(AuditItem(Level.OK, "Исполнение",
                "Закрытых сделок $n (< $MIN_CLOSED) — аудит исполнения будет точнее " +
                    "после $MIN_CLOSED+ закрытий"))

        // 1. Качество TP: цель достигалась по экстремумам, но закрытие без фиксации ступени
        val tpMissed = hist.count { o ->
            val tp1 = o.tp1Price
            tp1 != null && tp1 > 0 && o.tpStage == 0 && run {
                val reached = if (o.tpMaxSeen > 0 || o.tpMinSeen > 0)
                    (if (o.isLong) o.tpMaxSeen >= tp1 else o.tpMinSeen > 0 && o.tpMinSeen <= tp1)
                else (if (o.isLong) o.maxSeenPrice >= tp1
                else o.minSeenPrice > 0 && o.minSeenPrice <= tp1)
                reached
            }
        }
        if (tpMissed > 0) {
            val rate = tpMissed.toDouble() / n
            out += AuditItem(if (rate >= 0.2) Level.WARN else Level.OK, "Тейк-профиты",
                "TP1 достигался без фиксации ступени в $tpMissed из $n закрытий (${pct(rate)})",
                "R91: биржевые TP переведены на условные триггер-маркет ордера — исполнение " +
                    "гарантировано касанием цели; повторы таких случаев быть не должно")
        } else {
            out += AuditItem(Level.OK, "Тейк-профиты",
                "Достигнутый TP1 всегда завершался фиксацией ступени — исполнение целей штатно")
        }

        // 2. Проскальзывание стопов: закрытие заметно за стопом модели (R117)
        val slipped = hist.count { o ->
            o.status == ScannerOrderStatus.CLOSED_SL && o.stopLoss > 0 && o.closePrice > 0 &&
                (if (o.isLong) o.closePrice < o.stopLoss * (1 - SL_SLIP)
                else o.closePrice > o.stopLoss * (1 + SL_SLIP))
        }
        out += AuditItem(if (slipped > 0) Level.WARN else Level.OK, "Стопы",
            if (slipped > 0)
                "Проскальзывание за жёсткий стоп (> 0.15%) у $slipped из $n — тонкая ликвидность в момент выхода"
            else "Закрытия по стопу — без заметного проскальзывания за жёсткий уровень",
            if (slipped > 0)
                "Снизьте кап плеча сигнальных ордеров и/или исключайте низколиквидные монеты " +
                    "(фильтр оборота сканера уже ≥ 2M USDT)" else null)

        // 3. Причины закрытий — доминирующая с результативностью
        val byReason = hist.groupBy { o ->
            when (o.status) {
                ScannerOrderStatus.CLOSED_TP ->
                    if (o.events.any { it.contains("ТРЕЙЛИНГ-СТОП") }) "трейлинг" else "тейк-профит"
                ScannerOrderStatus.CLOSED_SL -> "стоп"
                ScannerOrderStatus.LIQUIDATED -> "ликвидация"
                ScannerOrderStatus.CLOSED_MANUAL -> "вручную"
                ScannerOrderStatus.CLOSED_TIME -> "тайм-стоп"
                else -> "прочее"
            }
        }
        val top = byReason.maxByOrNull { it.value.size }
        if (top != null) {
            val pnl = top.value.sumOf { it.netPnl }
            val share = top.value.size.toDouble() / n
            out += AuditItem(
                if (top.key == "стоп" && share >= 0.6) Level.WARN else Level.OK, "Закрытия",
                "Доминирующая причина закрытий: «${top.key}» — ${top.value.size} из $n " +
                    "(${pct(share)}), нетто причины ${fmt(pnl)} USDT",
                if (top.key == "стоп" && share >= 0.6)
                    "Две трети выходов по стопу — входы против импульса: ужесточите " +
                        "BTC-фильтр Блока 1 и/или включите ML-вето в панели контура" else null)
        }

        // 4. Худший блок по матожиданию — независимая оценка стратегий (R91)
        val blocks = OrderEffectAnalyzer.perBlockStats(hist)
            .filter { it.closed >= 3 }
        val worst = blocks.minByOrNull { it.expectancyUsdt }
        val best = blocks.maxByOrNull { it.expectancyUsdt }
        if (worst != null && best != null && blocks.size >= 2 &&
            worst.expectancyUsdt < 0 && best.expectancyUsdt > 0) {
            val nm = mapOf("B1" to "Блок 1", "B2" to "Блок 2", "B3" to "Блок 3", "B4" to "Блок 4")
            out += AuditItem(Level.WARN, "Закрытия",
                "Разброс стратегий: ${nm[best.block]} в плюсе " +
                    "(матожидание ${fmt(best.expectancyUsdt)} USDT), ${nm[worst.block]} в минусе " +
                    "(${fmt(worst.expectancyUsdt)} USDT)",
                "Маршрутизатор сам понижает допуск просевшего блока через карантин ячеек; " +
                    "при устойчивом минусе выключите допуск блока в его карточке — " +
                    "остальные продолжат работу")
        }
        return out
    }

    private fun pct(v: Double): String = "${(v * 100).toInt()}%"
    private fun fmt(v: Double): String =
        String.format(java.util.Locale.US, "%.2f", v)
    private fun fmtPf(v: Double): String =
        if (v == Double.POSITIVE_INFINITY) "∞" else fmt(v)
}
