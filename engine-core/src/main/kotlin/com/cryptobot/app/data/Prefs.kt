package com.cryptobot.app.data

import com.cryptobot.app.bybit.BybitEnv

/**
 * Хранилище настроек и API-ключей.
 * Ключи Bybit шифруются через Android Keystore (EncryptedSharedPreferences) —
 * сборка бэкендов живёт в PrefsAndroid (app-модуль); на сервере — JsonKvStore.
 * Секрет никогда не покидает устройство/сервер.
 *
 * R421 «ENGINE-CORE»: класс перенесён в JVM-модуль, тело не изменено —
 * поля secure/plain теперь типа KvStore (API идентичен SharedPreferences).
 */
class Prefs(
    private val secure: KvStore,
    private val plain: KvStore,
) {

    /**
     * true — Android Keystore сломан и API-ключи хранятся БЕЗ шифрования
     * (plain fallback). При этом флаге LIVE-торговля запрещена.
     */
    var insecureStorage: Boolean
        get() = plain.getBoolean("insecure_storage", false)
        set(v) = plain.edit().putBoolean("insecure_storage", v).apply()

    // ---- API keys (encrypted) ----
    var apiKey: String
        get() = secure.getString("api_key", "") ?: ""
        set(v) = secure.edit().putString("api_key", v.filter { !it.isWhitespace() }).apply()

    var apiSecret: String
        get() = secure.getString("api_secret", "") ?: ""
        set(v) = secure.edit().putString("api_secret", v.filter { !it.isWhitespace() }).apply()

    /** Токен серверного пульта Б2 — только в зашифрованном хранилище телефона. */
    var panelToken: String
        get() = secure.getString("panel_token", "") ?: ""
        set(v) = secure.edit().putString("panel_token", v.filter { !it.isWhitespace() }).apply()

    // ---- Trading environment (MAINNET / DEMO / TESTNET) ----
    /**
     * Среда Bybit. У каждой среды свои API-ключи: ключ MAINNET не работает на
     * DEMO/TESTNET и наоборот (retCode=10003). Хранится строкой; при первом
     * чтении выполняется миграция со старого булева флага testnet.
     */
    var environment: BybitEnv
        get() {
            val s = plain.getString("environment", null)
            if (s != null) return runCatching { BybitEnv.valueOf(s) }.getOrDefault(BybitEnv.TESTNET)
            val env = if (plain.getBoolean("testnet", true)) BybitEnv.TESTNET else BybitEnv.MAINNET
            plain.edit().putString("environment", env.name).apply()
            return env
        }
        set(v) = plain.edit()
            .putString("environment", v.name)
            .putBoolean("testnet", v == BybitEnv.TESTNET) // совместимость со старым флагом
            .apply()

    // ---- Engine config ----
    var liveTradingEnabled: Boolean
        get() = plain.getBoolean("live_enabled", false)
        set(v) = plain.edit().putBoolean("live_enabled", v).apply()

    /** R296 «РЕЖИМ БЛОКА»: блоки контура AlgoTrading ("B1".."B4"), которым
     *  РАЗРЕШЁН боевой режим исполнения (Live на аккаунте Bybit). Пусто =
     *  вся система в симуляции (дефолт безопасный). Верхние гейты:
     *  liveTradingEnabled + ключи + безопасное хранилище (BlockModeGate). */
    var liveBlocks: Set<String>
        get() = plain.getStringSet("live_blocks", emptySet()) ?: emptySet()
        set(v) = plain.edit().putStringSet("live_blocks", v).apply()

    /**
     * Персистентная подсказка режима позиций аккаунта (P0-9):
     * true — хедж (positionIdx 1/2), false — односторонний (idx 0), null — неизвестно.
     * Заполняется BybitApi после детекта/flip-retry; переживает reloadConfig.
     */
    var hedgeModeHint: Boolean?
        get() = when (plain.getString("hedge_mode_hint", null)) {
            "true" -> true
            "false" -> false
            else -> null
        }
        set(v) = plain.edit().putString("hedge_mode_hint", v?.toString()).apply()

    // ---- Кэш ставок комиссий (FeeLedger, P1-12) ----

    /** Сохранённые ставки: Triple(taker, maker, timestampMs) или null. */
    fun loadFeeRate(category: String, symbol: String): Triple<Double, Double, Long>? {
        val s = plain.getString("fee_${category}_${symbol.uppercase()}", null) ?: return null
        val p = s.split(",")
        if (p.size != 3) return null
        val taker = p[0].toDoubleOrNull() ?: return null
        val maker = p[1].toDoubleOrNull() ?: return null
        val ts = p[2].toLongOrNull() ?: return null
        return Triple(taker, maker, ts)
    }

    fun saveFeeRate(category: String, symbol: String, taker: Double, maker: Double) {
        plain.edit().putString("fee_${category}_${symbol.uppercase()}",
            "$taker,$maker,${System.currentTimeMillis()}").apply()
    }

    // ---- Боты вкладки «Боты»: v4.27.0 — классический грид заменён на IHG.
    // Конфиги/состояния — см. секцию IHG ниже; здесь остаются общие журнал,
    // флаг «боты работали» и аккумулятор результативности (история сохраняется).

    // R49: журнал с метками времени — суточный цикл (TTL 24ч, чистка при
    // добавлении и при загрузке; см. engine/JournalCycle.kt). Формат хранения:
    // JSONArray из {"ts": epochMs, "s": "HH:mm:ss  текст"}; строки старого
    // формата при загрузке получают метку по времени суток (legacyTs).

    // R153: единое хранение всех журналов — суточный цикл (TTL 24ч через
    // JournalCycle), записи старше суток перезаписываются новыми
    private fun saveEventsKey(key: String, events: List<Pair<Long, String>>) {
        val arr = org.json.JSONArray()
        events.take(com.cryptobot.app.engine.JournalCycle.MAX_ENTRIES).forEach { (ts, s) ->
            arr.put(org.json.JSONObject().put("ts", ts).put("s", s))
        }
        plain.edit().putString(key, arr.toString()).apply()
    }

    private fun loadEventsKey(key: String, nowMs: Long): List<Pair<Long, String>> = runCatching {
        val arr = org.json.JSONArray(plain.getString(key, "[]") ?: "[]")
        val list = (0 until arr.length()).map { i ->
            when (val el = arr.get(i)) {
                is org.json.JSONObject -> el.optLong("ts", nowMs) to el.optString("s")
                else -> com.cryptobot.app.engine.JournalCycle.legacyTs(el.toString(), nowMs) to el.toString()
            }
        }
        com.cryptobot.app.engine.JournalCycle.prune(list, nowMs)
    }.getOrDefault(emptyList())

    fun saveGridEventsTs(events: List<Pair<Long, String>>) = saveEventsKey("grid_events", events)
    fun loadGridEventsTs(nowMs: Long = System.currentTimeMillis()): List<Pair<Long, String>> =
        loadEventsKey("grid_events", nowMs)

    // R147: персональные журналы ботов — тот же формат, ключ по id бота
    fun saveBotEventsTs(botId: String, events: List<Pair<Long, String>>) =
        saveEventsKey("grid_events_" + botId, events)
    fun loadBotEventsTs(botId: String, nowMs: Long = System.currentTimeMillis()): List<Pair<Long, String>> =
        loadEventsKey("grid_events_" + botId, nowMs)

    // R153: журнал АЦТА-ботов — суточный цикл, переживает перезапуск
    fun saveActaEventsTs(events: List<Pair<Long, String>>) = saveEventsKey("acta_events", events)
    fun loadActaEventsTs(nowMs: Long = System.currentTimeMillis()): List<Pair<Long, String>> =
        loadEventsKey("acta_events", nowMs)

    // R165: контурный журнал AlgoTrading — суточный цикл, кольцевой буфер 2000
    fun saveAlgoContourEventsTs(events: List<Pair<Long, String>>) = saveEventsKey("algo_contour_events", events)
    fun loadAlgoContourEventsTs(nowMs: Long = System.currentTimeMillis()): List<Pair<Long, String>> =
        loadEventsKey("algo_contour_events", nowMs)

    // ═══════════════ R319 «СЛОН» — ручной контур S7 «Выход из ножниц» ═══════════════
    // Отдельный журнал S7 (решение пользователя: свой контур — свой журнал)
    fun saveS7EventsTs(events: List<Pair<Long, String>>) = saveEventsKey("s7_events", events)
    fun loadS7EventsTs(nowMs: Long = System.currentTimeMillis()): List<Pair<Long, String>> =
        loadEventsKey("s7_events", nowMs)

    // План S7 по монете (JSON-строка S7Plan; пусто — контура нет)
    fun saveS7Plan(botId: String, json: String) =
        plain.edit().putString("s7_plan_" + botId, json).apply()
    fun loadS7Plan(botId: String): String? =
        plain.getString("s7_plan_" + botId, null)?.takeIf { it.isNotBlank() }
    fun clearS7Plan(botId: String) = plain.edit().remove("s7_plan_" + botId).apply()

    // Пороги S7, редактируемые с панели (дефолты — замеренные значения R319)
    var s7ReachPct: Double
        get() = plain.getFloat("s7_reach_pct", 1.0f).toDouble()
        set(v) = plain.edit().putFloat("s7_reach_pct", v.toFloat()).apply()
    var s7AdversePct: Double
        get() = plain.getFloat("s7_adverse_pct", 5.0f).toDouble()
        set(v) = plain.edit().putFloat("s7_adverse_pct", v.toFloat()).apply()
    var s7PainPct: Double
        get() = plain.getFloat("s7_pain_pct", 2.5f).toDouble()
        set(v) = plain.edit().putFloat("s7_pain_pct", v.toFloat()).apply()

    /** R166 (П3): дневные счётчики 📗 АЛГО · КОНТУР — переживают снятие процесса. */
    var algoContourDayStamp: Long
        get() = plain.getLong("algo_contour_day_stamp", 0L)
        set(v) = plain.edit().putLong("algo_contour_day_stamp", v).apply()
    var algoContourDayPasses: Int
        get() = plain.getInt("algo_contour_day_passes", 0)
        set(v) = plain.edit().putInt("algo_contour_day_passes", v).apply()
    var algoContourDaySignals: Int
        get() = plain.getInt("algo_contour_day_signals", 0)
        set(v) = plain.edit().putInt("algo_contour_day_signals", v).apply()
    var algoContourDayFires: Int
        get() = plain.getInt("algo_contour_day_fires", 0)
        set(v) = plain.edit().putInt("algo_contour_day_fires", v).apply()

    // R164 (Э4): контурный журнал АЦТА — суточный цикл, кольцевой буфер 2000
    fun saveActaContourEventsTs(events: List<Pair<Long, String>>) = saveEventsKey("acta_contour_events", events)
    fun loadActaContourEventsTs(nowMs: Long = System.currentTimeMillis()): List<Pair<Long, String>> =
        loadEventsKey("acta_contour_events", nowMs)

    // R164 (Э3): доля чистого плюса сделки АЦТА, перечисляемая в фонд выкупа SG-лидера (25/50/75%)
    var actaProfitSharePct: Int
        get() = plain.getInt("acta_profit_share_pct", 50).let { if (it in intArrayOf(25, 50, 75)) it else 50 }
        set(v) = plain.edit().putInt("acta_profit_share_pct", v).apply()

    // R164 (Э3): счётчик «перечислено в фонды спасения» (всего, USDT)
    var actaRescueFundTotal: Double
        get() = (plain.getString("acta_rescue_fund_total", "0") ?: "0").toDoubleOrNull() ?: 0.0
        set(v) = plain.edit().putString("acta_rescue_fund_total", "%.4f".format(java.util.Locale.US, v)).apply()

    // R153: журнал сканера ордеров — суточный цикл, переживает перезапуск
    fun saveScanEventsTs(events: List<Pair<Long, String>>) = saveEventsKey("scan_events", events)
    fun loadScanEventsTs(nowMs: Long = System.currentTimeMillis()): List<Pair<Long, String>> =
        loadEventsKey("scan_events", nowMs)


    var gridBotsWereRunning: Boolean
        get() = plain.getBoolean("grid_bots_running", false)
        set(v) = plain.edit().putBoolean("grid_bots_running", v).apply()
    // R180 Ц3: ihgFullHedgeMigrated (R77) и ihgCountertrendOfferedR97 (R97) удалены —
    // миграции флага §5.4.3 упразднены вместе с полем (жёсткий гейт безусловен)
    /** R172: версия однократной миграции конфигов ботов к актуальной концепции
     *  (0 = не выполнялась; 1 = дефолты «Конвейер прибыли», v5.3.59). */
    var ihgConceptMigrationV: Int
        get() = plain.getInt("ihg_concept_migration_v", 0)
        set(v) = plain.edit().putInt("ihg_concept_migration_v", v).apply()

    // ---- R101: встроенный сканер данных IHG (единственный источник рыночных ----
    // ---- данных бота; период 5с..1ч, автонастройка по запросу бота) ----

    /** Период загрузки сканера IHG, секунды (5..3600; дефолт 15). В режиме
     *  автонастройки — верхняя граница: фактический период запрашивает бот. */
    var ihgFeedIntervalSec: Int
        get() = plain.getInt("ihg_feed_interval_sec", 15).coerceIn(5, 3600)
        set(v) = plain.edit().putInt("ihg_feed_interval_sec", v.coerceIn(5, 3600)).apply()
    /** Автонастройка периода по запросу бота (дефолт ВКЛ): активная торговля —
     *  5с, все на паузе — 30с, нет работающих — 5 мин; не выше заданного. */
    var ihgFeedAutoPeriod: Boolean
        get() = plain.getBoolean("ihg_feed_auto_period", true)
        set(v) = plain.edit().putBoolean("ihg_feed_auto_period", v).apply()
    /** R114: автонастройка ТАЙМФРЕЙМА сканирования по запросу бота (дефолт ВКЛ):
     *  бот просит быстрый ТФ, на котором k·ATR/P живёт в коридоре шага
     *  (ATR ∝ √ТФ); трендовый ТФ = 4× быстрого. Ручные выборы ниже — базовые. */
    var ihgFeedAutoTf: Boolean
        get() = plain.getBoolean("ihg_feed_auto_tf", true)
        set(v) = plain.edit().putBoolean("ihg_feed_auto_tf", v).apply()
    /** Быстрый ТФ, минуты (5/15/30; дефолт 15): ATR-шаг, ADX-fast, RSI, паттерны. */
    var ihgFeedFastTfMin: Int
        get() = plain.getInt("ihg_feed_fast_tf", 15).let { if (it in intArrayOf(5, 15, 30)) it else 15 }
        set(v) = plain.edit().putInt("ihg_feed_fast_tf", v).apply()
    /** Трендовый ТФ, минуты (30/60/240; дефолт 60): ADX-тренд, EMA200, Б4. */
    var ihgFeedTrendTfMin: Int
        get() = plain.getInt("ihg_feed_trend_tf", 60).let { if (it in intArrayOf(30, 60, 240)) it else 60 }
        set(v) = plain.edit().putInt("ihg_feed_trend_tf", v).apply()
    /** Волатильностный ТФ, минуты (240/720; дефолт 720=12ч): перцентиль ATR, volPause. */
    var ihgFeedVolTfMin: Int
        get() = plain.getInt("ihg_feed_vol_tf", 720).let { if (it in intArrayOf(240, 720)) it else 720 }
        set(v) = plain.edit().putInt("ihg_feed_vol_tf", v).apply()


    // ---- Аккумулятор результативности грид-ботов (R14) ----
    // Реализованный ПнЛ ВСЕХ грид-ботов: «всего» и «за текущие сутки»
    // (локальная дата устройства, сброс в 00:00 по переходу dayKey).

    var gridStatsAllPnl: Double
        get() = java.lang.Double.longBitsToDouble(
            plain.getLong("grid_stats_all_pnl", java.lang.Double.doubleToLongBits(0.0)))
        set(v) = plain.edit().putLong("grid_stats_all_pnl",
            java.lang.Double.doubleToLongBits(v)).apply()

    /** Ключ текущих суток «yyyyMMdd» (локальная дата); пусто — статистики ещё не было. */
    var gridStatsDayKey: String
        get() = plain.getString("grid_stats_day_key", "") ?: ""
        set(v) = plain.edit().putString("grid_stats_day_key", v).apply()

    var gridStatsDayPnl: Double
        get() = java.lang.Double.longBitsToDouble(
            plain.getLong("grid_stats_day_pnl", java.lang.Double.doubleToLongBits(0.0)))
        set(v) = plain.edit().putLong("grid_stats_day_pnl",
            java.lang.Double.doubleToLongBits(v)).apply()

    /**
     * Дельта реализованного ПнЛ грид-бота (может быть отрицательной —
     * внешний стоп/защитное закрытие): суммируется во «всего» и «за сутки».
     */
    fun addGridRealizedDelta(delta: Double) {
        val today = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US)
            .format(java.util.Date())
        gridStatsAllPnl += delta
        if (gridStatsDayKey != today) { gridStatsDayKey = today; gridStatsDayPnl = 0.0 }
        gridStatsDayPnl += delta
        // R104: дневная история реализованного ПнЛ — база окон «5 дней» / «7 дней»
        // и динамики (сравнение с предыдущим равным периодом). Храним 40 суток.
        val h = org.json.JSONObject(gridStatsHistoryJson.ifEmpty { "{}" })
        h.put(today, h.optDouble(today, 0.0) + delta)
        val keys = h.keys().asSequence().toList().sorted()
        if (keys.size > 40) keys.take(keys.size - 40).forEach { h.remove(it) }
        gridStatsHistoryJson = h.toString()
    }

    // ---- R104: дневная история и окна результативности IHG ----

    /** JSON-словарь «yyyyMMdd» → реализ. ПнЛ суток (локальная дата устройства). */
    var gridStatsHistoryJson: String
        get() = plain.getString("grid_stats_history", "") ?: ""
        set(v) = plain.edit().putString("grid_stats_history", v).apply()

    /** Дневная история реализованного ПнЛ (ключ — локальная дата «yyyyMMdd»). */
    fun gridStatsHistory(): Map<String, Double> {
        val raw = gridStatsHistoryJson
        if (raw.isEmpty()) return emptyMap()
        val o = runCatching { org.json.JSONObject(raw) }.getOrNull() ?: return emptyMap()
        val out = LinkedHashMap<String, Double>()
        o.keys().forEach { k -> out[k] = o.optDouble(k, 0.0) }
        return out
    }

    /**
     * R106: полное обнуление статистики результативности IHG (команда из окна
     * «Результативность IHG»): «всего», «сутки», дневная история окон 5/7.
     * Стартовая точка отсчёта — текущие сутки. Баланс портфеля НЕ трогаем —
     * это живые данные биржи, а не статистика.
     */
    fun resetGridStats() {
        val today = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US)
            .format(java.util.Date())
        gridStatsAllPnl = 0.0
        gridStatsDayKey = today
        gridStatsDayPnl = 0.0
        gridStatsHistoryJson = ""
    }

    /** Сумма реализ. ПнЛ за последние [days] суток, включая сегодня. */
    fun gridStatsWindowPnl(days: Int): Double = gridStatsWindow(days, 0)

    /** Сумма за предыдущие [days] суток (сдвиг на days назад) — база динамики. */
    fun gridStatsPrevWindowPnl(days: Int): Double = gridStatsWindow(days, days)

    private fun gridStatsWindow(days: Int, offsetDays: Int): Double {
        val h = gridStatsHistory()
        if (h.isEmpty()) return 0.0
        val fmt = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US)
        val cal = java.util.Calendar.getInstance()
        cal.add(java.util.Calendar.DAY_OF_YEAR, -(offsetDays + days - 1))
        var sum = 0.0
        var has = false
        repeat(days) {
            val v = h[fmt.format(cal.time)]
            if (v != null) { sum += v; has = true }
            cal.add(java.util.Calendar.DAY_OF_YEAR, 1)
        }
        return if (has) sum else 0.0
    }

    /** Есть ли данные истории за предыдущее окно [days] суток (для подписи динамики). */
    fun gridStatsPrevWindowHasData(days: Int): Boolean {
        val h = gridStatsHistory()
        if (h.isEmpty()) return false
        val fmt = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US)
        val cal = java.util.Calendar.getInstance()
        cal.add(java.util.Calendar.DAY_OF_YEAR, -(days + days - 1))
        repeat(days) {
            if (h.containsKey(fmt.format(cal.time))) return true
            cal.add(java.util.Calendar.DAY_OF_YEAR, 1)
        }
        return false
    }

    // ---- R104: последний известный баланс портфеля Bybit (кошелёк UTA) ----
    // Обновляется менеджером IHG при старте бота и в цикле сверки (не чаще 60с);
    // нужен карточке «Результативность IHG» для связи «позиции ботов ↔ портфель».

    var ihgWalletEquityUsdt: Double
        get() = java.lang.Double.longBitsToDouble(
            plain.getLong("ihg_wallet_equity", java.lang.Double.doubleToLongBits(0.0)))
        set(v) = plain.edit().putLong("ihg_wallet_equity",
            java.lang.Double.doubleToLongBits(v)).apply()

    var ihgWalletEquityMs: Long
        get() = plain.getLong("ihg_wallet_equity_ms", 0L)
        set(v) = plain.edit().putLong("ihg_wallet_equity_ms", v).apply()

    /** R162: пульс процесса — менеджер пишет каждые ~30 с из цикла цен; на старте
     *  по возрасту пульса криминалистика отличает снятие системой от штатного
     *  запуска (краш определяется отдельно — по наличию last_crash.txt). */
    var lastHeartbeatMs: Long
        get() = plain.getLong("last_heartbeat_ms", 0L)
        set(v) = plain.edit().putLong("last_heartbeat_ms", v).apply()

    /** R162: последний вердикт криминалистики перезапуска (показ в «Настройке»). */
    var lastRestartVerdict: String
        get() = plain.getString("last_restart_verdict", "") ?: ""
        set(v) = plain.edit().putString("last_restart_verdict", v).apply()

    /** R166 (П4): версия приложения на момент прошлого запуска — криминалистика
     *  отличает установку обновления (процесс снят пакетным менеджером) от OOM. */
    var lastRunVersionName: String
        get() = plain.getString("last_run_version_name", "") ?: ""
        set(v) = plain.edit().putString("last_run_version_name", v).apply()

    // ---- IHG-3 persistence: schema v1, старые миры не мигрируются ----
    fun saveIhg3State(id: String, json: String): Boolean =
        plain.edit().putString("ihg3_state_$id", json).commit()

    fun loadIhg3State(id: String): String? = plain.getString("ihg3_state_$id", null)

    fun deleteIhg3State(id: String) { plain.edit().remove("ihg3_state_$id").apply() }

    fun purgeLegacyIhgKeys() {
        val dead = plain.all.keys.filter {
            it.startsWith("ihg_state_") || it.startsWith("ihg2_") ||
                it == "ihg_bots" || it.startsWith("ihg_feed_") || it == "ihg_concept_migration_v"
        }
        if (dead.isEmpty()) return
        val e = plain.edit(); dead.forEach { e.remove(it) }; e.apply()
    }

    fun loadIhgBots(): List<com.cryptobot.app.engine.Ihg3Config> {
        val json = plain.getString("ihg3_bots", "[]") ?: "[]"
        return runCatching {
            val arr = org.json.JSONArray(json)
            (0 until arr.length()).map { i ->
                com.cryptobot.app.engine.ihg3ConfigFromJson(arr.getJSONObject(i))
            }
        }.getOrDefault(emptyList())
    }

    fun saveIhgBots(bots: List<com.cryptobot.app.engine.Ihg3Config>) {
        val arr = org.json.JSONArray()
        bots.forEach { arr.put(com.cryptobot.app.engine.ihg3ConfigToJson(it)) }
        plain.edit().putString("ihg3_bots", arr.toString()).apply()
    }

    // ---- IHG1: отдельный контур, ключи намеренно не пересекаются с IHG3 ----
    fun saveIhg1State(id: String, json: String): Boolean =
        plain.edit().putString("ihg1_state_$id", json).commit()

    fun loadIhg1State(id: String): String? = plain.getString("ihg1_state_$id", null)

    fun deleteIhg1State(id: String) { plain.edit().remove("ihg1_state_$id").apply() }

    fun loadIhg1Bots(): List<com.cryptobot.app.engine.Ihg1Config> {
        val json = plain.getString("ihg1_bots", "[]") ?: "[]"
        return runCatching {
            val arr = org.json.JSONArray(json)
            (0 until arr.length()).map { i ->
                com.cryptobot.app.engine.ihg1ConfigFromJson(arr.getJSONObject(i))
            }
        }.getOrDefault(emptyList())
    }

    fun saveIhg1Bots(bots: List<com.cryptobot.app.engine.Ihg1Config>) {
        val arr = org.json.JSONArray()
        bots.forEach { arr.put(com.cryptobot.app.engine.ihg1ConfigToJson(it)) }
        plain.edit().putString("ihg1_bots", arr.toString()).apply()
    }

    /** Есть ли устаревшие классические грид-боты (алгоритм до v4.27.0). */
    fun legacyGridBotsExist(): Boolean =
        !(plain.getString("grid_bots", "[]") ?: "[]").let { it.isBlank() || it == "[]" }

    /**
     * Миграция v4.27.0: классический грид заменён на IHG — старые конфиги и
     * состояния сеток удаляются (совместимости состояний нет: у сетки были
     * границы диапазона, у IHG — конвейер без границ).
     */
    fun clearLegacyGridBots() {
        val keys = plain.all.keys.filter { it == "grid_bots" || it.startsWith("grid_state_") }
        val e = plain.edit()
        keys.forEach { e.remove(it) }
        e.putBoolean("grid_bots_running", false).apply()
    }

    // ---- АЦТА (адаптивный циклический алгоритм) persistence ----

    fun loadActaBots(): List<com.cryptobot.app.data.ActaConfig> {
        val json = plain.getString("acta_bots", "[]") ?: "[]"
        return runCatching {
            val arr = org.json.JSONArray(json)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                com.cryptobot.app.data.ActaConfig(
                    id = o.getString("id"),
                    symbol = o.getString("symbol"),
                    riskPct = o.optDouble("riskPct", 0.0075).coerceIn(0.005, 0.01),
                    rangeModuleOn = o.optBoolean("rangeModuleOn", false),
                    paperMode = o.optBoolean("paperMode", true),
                    targetPnlUsdt = o.optDouble("targetPnlUsdt", 0.0).takeIf { it > 0 },
                    plan = com.cryptobot.app.data.ActaTradePlan.fromJson(o.optJSONObject("plan")),
                )
            }
        }.getOrDefault(emptyList())
    }

    fun saveActaBots(bots: List<com.cryptobot.app.data.ActaConfig>) {
        val arr = org.json.JSONArray()
        bots.forEach { b ->
            arr.put(org.json.JSONObject().apply {
                put("id", b.id); put("symbol", b.symbol)
                put("riskPct", b.riskPct); put("rangeModuleOn", b.rangeModuleOn)
                put("paperMode", b.paperMode)
                put("targetPnlUsdt", b.targetPnlUsdt ?: 0.0)
                if (b.plan != null) put("plan", b.plan.toJson())
            })
        }
        plain.edit().putString("acta_bots", arr.toString()).apply()
    }

    var actaBotsWereRunning: Boolean
        get() = plain.getBoolean("acta_bots_running", false)
        set(v) = plain.edit().putBoolean("acta_bots_running", v).apply()

    /**
     * Снимок рантайм-состояния движка АЦТА (kill-switch'и, кулдауны, адаптированные
     * параметры, счётчики, журнал циклов для EV/адаптации) — перезапуск процесса
     * не должен «забывать» защитные блокировки или серию стопов (спецификация §2).
     */
    fun loadActaSnap(id: String): org.json.JSONObject? {
        val s = plain.getString("acta_snap_$id", null) ?: return null
        return runCatching { org.json.JSONObject(s) }.getOrNull()
    }

    fun saveActaSnap(id: String, snap: org.json.JSONObject) {
        plain.edit().putString("acta_snap_$id", snap.toString()).apply()
    }

    fun clearActaSnap(id: String) {
        plain.edit().remove("acta_snap_$id").apply()
    }

    // ---- Журнал ручных ордеров (Сканер → открытие по сигналу) ----

    /**
     * Добавить запись в журнал ручных ордеров с меткой «dd.MM HH:mm:ss».
     * Новые записи первыми, хранится максимум 100.
     */
    fun appendManualTradeLog(message: String) {
        val stamp = java.text.SimpleDateFormat("dd.MM HH:mm:ss", java.util.Locale.getDefault())
            .format(java.util.Date())
        val arr = org.json.JSONArray()
        arr.put("$stamp  $message")
        loadManualTradeLog().take(99).forEach { arr.put(it) }
        plain.edit().putString("manual_trade_log", arr.toString()).apply()
    }

    fun loadManualTradeLog(): List<String> = runCatching {
        val arr = org.json.JSONArray(plain.getString("manual_trade_log", "[]") ?: "[]")
        (0 until arr.length()).map { arr.getString(it) }
    }.getOrDefault(emptyList())

    // ---- Трекер ордеров Сканера (ScannerOrderEngine) ----

    /** Персистентность ордеров сканера (JSON, максимум 50 — режет движок). */
    fun saveScannerOrders(orders: List<com.cryptobot.app.data.ScannerOrder>) {
        // R282: org.json.put(name, double) бросает «Forbidden numeric value:
        // Infinity/NaN» на нефинитных значениях — исключение всплывало в
        // clockSweep движка (watchdog 02.10 21:17) и прерывало свип целиком.
        // Страховка: нефинитное значение просто не пишется (load читает
        // optDouble с дефолтом 0.0) — ордер сохраняется, свип живёт.
        fun org.json.JSONObject.putFinite(name: String, v: Double) {
            if (v.isFinite()) put(name, v)
        }
        val arr = org.json.JSONArray()
        orders.forEach { o ->
            arr.put(org.json.JSONObject().apply {
                put("id", o.id); put("symbol", o.symbol)
                put("side", o.side.name); put("source", o.source.name)
                put("mode", o.mode.name); put("leverage", o.leverage)
                putFinite("marginUsdt", o.marginUsdt); putFinite("qty", o.qty)
                put("qtyText", o.qtyText); putFinite("entryPrice", o.entryPrice)
                putFinite("stopLoss", o.stopLoss); putFinite("takeProfit", o.takeProfit)
                put("status", o.status.name); put("createdAt", o.createdAt)
                put("closedAt", o.closedAt); putFinite("closePrice", o.closePrice)
                putFinite("grossPnl", o.grossPnl); putFinite("netPnl", o.netPnl)
                putFinite("fees", o.fees)
                putFinite("makerFeeRate", o.makerFeeRate); putFinite("takerFeeRate", o.takerFeeRate)
                put("orderId", o.orderId); put("note", o.note)
                put("leverageRequested", o.leverageRequested)
                put("liqPrice", o.liqPrice?.takeIf { it.isFinite() } ?: org.json.JSONObject.NULL)
                putFinite("slPct", o.slPct); putFinite("tpPct", o.tpPct)
                put("riskNote", o.riskNote ?: org.json.JSONObject.NULL)
                put("tp1Price", o.tp1Price?.takeIf { it.isFinite() } ?: org.json.JSONObject.NULL)
                put("tp2Price", o.tp2Price?.takeIf { it.isFinite() } ?: org.json.JSONObject.NULL)
                put("tpStage", o.tpStage); putFinite("closedFraction", o.closedFraction)
                putFinite("realizedPnl", o.realizedPnl); put("beMoved", o.beMoved)
                put("signalTfMin", o.signalTfMin)   // R76: тайм-фрейм слежения сигнала (5/15/30)
                putFinite("trailExtreme", o.trailExtreme)
                put("momentumExtended", o.momentumExtended)
                putFinite("atr15mAbs", o.atr15mAbs)
                putFinite("maxSeenPrice", o.maxSeenPrice) // R28
                putFinite("minSeenPrice", o.minSeenPrice) // R28
                put("softProbes", o.softProbes)     // legacy (R71: всегда 0)
                put("hardProbes", o.hardProbes)     // legacy (R71: всегда 0)
                put("avgAdds", o.avgAdds)           // legacy (R71: усреднение удалено)
                put("trailArmed", o.trailArmed)
                putFinite("tpMaxSeen", o.tpMaxSeen)       // экстремумы при текущих TP (аудит)
                putFinite("tpMinSeen", o.tpMinSeen)
                put("tp1OrderId", o.tp1OrderId)     // биржевые лимитные TP (REAL)
                put("tp2OrderId", o.tp2OrderId)
                put("entryScore", o.entryScore)
                put("tpFeasNote", o.tpFeasNote ?: "")
                // ---- R71: архитектура блоков (R86: три блока) ----
                put("block", o.block); put("setupId", o.setupId)
                put("entryClass", o.entryClass)
                putFinite("levelPrice", o.levelPrice)
                putFinite("sweepExtremum", o.sweepExtremum)
                putFinite("fundingAtEntry", o.fundingAtEntry)
                putFinite("riskUsdt", o.riskUsdt)
                putFinite("tp3Price", o.tp3Price)
                putFinite("tp1Frac", o.tp1Frac); putFinite("tp2Frac", o.tp2Frac)
                putFinite("tp3Frac", o.tp3Frac)
                putFinite("postTp1Stop", o.postTp1Stop)
                put("trailMode", o.trailMode)
                put("b4Profile", o.b4Profile)   // R294-Б: профиль Б4 (ДЕФ/БАЗА/АТАКА) для атрибуции
                putFinite("atr1hAbs", o.atr1hAbs)
                put("tp3OrderId", o.tp3OrderId)
                putFinite("entryLimitPrice", o.entryLimitPrice)
                put("entryDeadlineMs", o.entryDeadlineMs)
                put("entryOrderId", o.entryOrderId)
                put("signalId", o.signalId)               // R98 (Ж-2): сигнал-источник
                put("lastExchCheckMs", o.lastExchCheckMs)
                put("entryFilled", o.entryFilled)   // R79
                put("lastPaperBarMs", o.lastPaperBarMs)   // R80
                put("timeStopMs", o.timeStopMs)           // R86: тайм-стоп Б3 (дедлайн)
                put("timeStopDurMs", o.timeStopDurMs)     // R86: длительность тайм-стопа
                put("timeStopExtended", o.timeStopExtended) // R86: продление использовано
                putFinite("atrTfAbs", o.atrTfAbs)               // R86: ATR ТФ (пивот-трал)
                put("workingSinceMs", o.workingSinceMs)   // R91: старт жизни позиции (автокоррекция TP)
                put("tpTightenedHours", o.tpTightenedHours) // R91: применённые часы автокоррекции
                val ev = org.json.JSONArray()
                o.events.takeLast(50).forEach { ev.put(it) }
                put("events", ev)
            })
        }
        plain.edit().putString("scanner_orders", arr.toString()).apply()
    }

    fun loadScannerOrders(): List<com.cryptobot.app.data.ScannerOrder> = runCatching {
        val arr = org.json.JSONArray(plain.getString("scanner_orders", "[]") ?: "[]")
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            val evArr = o.optJSONArray("events")
            com.cryptobot.app.data.ScannerOrder(
                id = o.getString("id"),
                symbol = o.getString("symbol"),
                side = runCatching {
                    com.cryptobot.app.data.ScannerOrderSide.valueOf(o.optString("side", "LONG"))
                }.getOrDefault(com.cryptobot.app.data.ScannerOrderSide.LONG),
                source = runCatching {
                    com.cryptobot.app.data.ScannerOrderSource.valueOf(o.optString("source", "MANUAL"))
                }.getOrDefault(com.cryptobot.app.data.ScannerOrderSource.MANUAL),
                mode = runCatching {
                    com.cryptobot.app.data.ScannerOrderMode.valueOf(o.optString("mode", "PAPER"))
                }.getOrDefault(com.cryptobot.app.data.ScannerOrderMode.PAPER),
                leverage = o.optInt("leverage", 1),
                marginUsdt = o.optDouble("marginUsdt", 0.0),
                qty = o.optDouble("qty", 0.0),
                qtyText = o.optString("qtyText", ""),
                entryPrice = o.optDouble("entryPrice", 0.0),
                stopLoss = o.optDouble("stopLoss", 0.0),
                takeProfit = o.optDouble("takeProfit", 0.0),
                status = runCatching {
                    com.cryptobot.app.data.ScannerOrderStatus.valueOf(o.optString("status", "ERROR"))
                }.getOrDefault(com.cryptobot.app.data.ScannerOrderStatus.ERROR),
                createdAt = o.optLong("createdAt", 0L),
                closedAt = o.optLong("closedAt", 0L),
                closePrice = o.optDouble("closePrice", 0.0),
                grossPnl = o.optDouble("grossPnl", 0.0),
                netPnl = o.optDouble("netPnl", 0.0),
                fees = o.optDouble("fees", 0.0),
                makerFeeRate = o.optDouble("makerFeeRate", 0.0002),
                takerFeeRate = o.optDouble("takerFeeRate", 0.00055),
                orderId = o.optString("orderId", ""),
                note = o.optString("note", ""),
                leverageRequested = o.optInt("leverageRequested",
                    o.optInt("leverage", 1)),
                liqPrice = if (o.has("liqPrice") && !o.isNull("liqPrice"))
                    o.optDouble("liqPrice") else null,
                slPct = o.optDouble("slPct", 0.0),
                tpPct = o.optDouble("tpPct", 0.0),
                riskNote = if (o.has("riskNote") && !o.isNull("riskNote"))
                    o.optString("riskNote") else null,
                tp1Price = if (o.has("tp1Price") && !o.isNull("tp1Price"))
                    o.optDouble("tp1Price") else null,
                tp2Price = if (o.has("tp2Price") && !o.isNull("tp2Price"))
                    o.optDouble("tp2Price") else null,
                tpStage = o.optInt("tpStage", 0),
                closedFraction = o.optDouble("closedFraction", 0.0),
                realizedPnl = o.optDouble("realizedPnl", 0.0),
                beMoved = o.optBoolean("beMoved", false),
                signalTfMin = o.optInt("signalTfMin", 15),
                trailExtreme = o.optDouble("trailExtreme", 0.0),
                momentumExtended = o.optBoolean("momentumExtended", false),
                atr15mAbs = o.optDouble("atr15mAbs", 0.0),
                maxSeenPrice = o.optDouble("maxSeenPrice", 0.0),   // R28
                minSeenPrice = o.optDouble("minSeenPrice", 0.0),   // R28
                softProbes = o.optInt("softProbes", 0),            // legacy (R71: всегда 0)
                hardProbes = o.optInt("hardProbes", 0),            // legacy (R71: всегда 0)
                avgAdds = o.optInt("avgAdds", 0),                  // legacy (R71: усреднение удалено)
                trailArmed = o.optBoolean("trailArmed", false),
                tpMaxSeen = o.optDouble("tpMaxSeen", 0.0),
                tpMinSeen = o.optDouble("tpMinSeen", 0.0),
                tp1OrderId = o.optString("tp1OrderId", ""),
                tp2OrderId = o.optString("tp2OrderId", ""),
                entryScore = o.optInt("entryScore", -1),
                tpFeasNote = o.optString("tpFeasNote", "").ifBlank { null },
                // ---- R71: архитектура блоков (R86: три блока) ----
                block = o.optString("block", "B1"),
                setupId = o.optString("setupId", "L1"),
                entryClass = o.optString("entryClass", "IDEAL"),
                levelPrice = o.optDouble("levelPrice", 0.0),
                sweepExtremum = o.optDouble("sweepExtremum", 0.0),
                fundingAtEntry = o.optDouble("fundingAtEntry", 0.0),
                riskUsdt = o.optDouble("riskUsdt", 0.0),
                tp3Price = o.optDouble("tp3Price", 0.0),
                tp1Frac = o.optDouble("tp1Frac", 0.40),
                tp2Frac = o.optDouble("tp2Frac", 0.35),
                tp3Frac = o.optDouble("tp3Frac", 0.25),
                postTp1Stop = o.optDouble("postTp1Stop", 0.0),
                trailMode = o.optString("trailMode", "NONE"),
                b4Profile = o.optString("b4Profile", ""),   // R294-Б
                atr1hAbs = o.optDouble("atr1hAbs", 0.0),
                tp3OrderId = o.optString("tp3OrderId", ""),
                entryLimitPrice = o.optDouble("entryLimitPrice", 0.0),
                entryDeadlineMs = o.optLong("entryDeadlineMs", 0L),
                entryOrderId = o.optString("entryOrderId", ""),
                signalId = o.optString("signalId", ""),     // R98 (Ж-2)
                lastExchCheckMs = o.optLong("lastExchCheckMs", 0L),
                // R79: у legacy-записей поля нет — восстанавливаем по статусу/заметке:
                // CLOSED_EXPIRED всегда без фила; CLOSED_MANUAL с заметкой про
                // лимит входа — ручная/внешняя отмена НЕисполненного лимита
                entryFilled = if (o.has("entryFilled")) o.optBoolean("entryFilled", true)
                else !(o.optString("status") == "CLOSED_EXPIRED" ||
                    (o.optString("status") == "CLOSED_MANUAL" &&
                        o.optString("note").contains("лимит входа"))),
                lastPaperBarMs = o.optLong("lastPaperBarMs", 0L),   // R80
                timeStopMs = o.optLong("timeStopMs", 0L),           // R86
                timeStopDurMs = o.optLong("timeStopDurMs", 0L),     // R86
                timeStopExtended = o.optBoolean("timeStopExtended", false), // R86
                atrTfAbs = o.optDouble("atrTfAbs", 0.0),            // R86
                workingSinceMs = o.optLong("workingSinceMs", 0L),   // R91
                tpTightenedHours = o.optInt("tpTightenedHours", 0), // R91
                events = if (evArr != null)
                    (0 until evArr.length()).map { evArr.getString(it) } else emptyList(),
            )
        }
    }.getOrDefault(emptyList())

    // ---- Авто-исполнение сигналов сканера ----

    var scannerAutoExecEnabled: Boolean
        get() = plain.getBoolean("scanner_auto_exec", false)
        set(v) = plain.edit().putBoolean("scanner_auto_exec", v).apply()

    /** Фикс. маржа ордера, USDT; 0 = авто от риска на сделку (§8.2). */
    var scannerAutoExecMarginUsdt: Double
        get() = java.lang.Double.longBitsToDouble(
            plain.getLong("scanner_auto_margin", java.lang.Double.doubleToLongBits(0.0)))
        set(v) = plain.edit().putLong("scanner_auto_margin",
            java.lang.Double.doubleToLongBits(v)).apply()

    // ---- Риск-движок сканера v3 (ScannerRisk) ----

    /** Кулдаун символа после SL/ликвидации, минут; 0 = выкл. */
    var scannerSymbolCooldownMin: Int
        get() = plain.getInt("scanner_symbol_cooldown_min", 30)
        set(v) = plain.edit().putInt("scanner_symbol_cooldown_min", v).apply()

    /** Пауза после двух стопов подряд по symbol+side, минут; 0 = выкл. */
    var scannerDoubleLossCooldownMin: Int
        get() = plain.getInt("scanner_double_loss_cooldown_min", 120)
        set(v) = plain.edit().putInt("scanner_double_loss_cooldown_min", v).apply()

    // ---- R91: НЕЗАВИСИМЫЕ риск-гейты блоков (кулдауны — свои у каждого блока) ----
    // Общие scannerSymbolCooldownMin/scannerDoubleLossCooldownMin выше оставлены
    // для обратной совместимости; движок использует профильные значения блока.
    // Дефолты — BlockProfiles.GATES_* (Б1/Б3 позиционные 30/120, Б2 скальпер 10/60).

    /** R91: кулдаун после стопа по символу для Блока 1, минут; 0 = выкл. */
    var scannerB1SlCooldownMin: Int
        get() = plain.getInt("scanner_b1_sl_cooldown_min",
            com.cryptobot.app.engine.BlockProfiles.GATES_B1.slCooldownMinDef)
        set(v) = plain.edit().putInt("scanner_b1_sl_cooldown_min", v).apply()

    /** R91: пауза после двух стопов подряд по символу для Блока 1, минут; 0 = выкл. */
    var scannerB1DoubleLossCooldownMin: Int
        get() = plain.getInt("scanner_b1_double_loss_cooldown_min",
            com.cryptobot.app.engine.BlockProfiles.GATES_B1.doubleLossCooldownMinDef)
        set(v) = plain.edit().putInt("scanner_b1_double_loss_cooldown_min", v).apply()

    /** R91: кулдаун после стопа по символу для Блока 2, минут; 0 = выкл. */
    var scannerB2SlCooldownMin: Int
        get() = plain.getInt("scanner_b2_sl_cooldown_min",
            com.cryptobot.app.engine.BlockProfiles.GATES_B2.slCooldownMinDef)
        set(v) = plain.edit().putInt("scanner_b2_sl_cooldown_min", v).apply()

    /** R91: пауза после двух стопов подряд по символу для Блока 2, минут; 0 = выкл. */
    var scannerB2DoubleLossCooldownMin: Int
        get() = plain.getInt("scanner_b2_double_loss_cooldown_min",
            com.cryptobot.app.engine.BlockProfiles.GATES_B2.doubleLossCooldownMinDef)
        set(v) = plain.edit().putInt("scanner_b2_double_loss_cooldown_min", v).apply()

    /** R91: кулдаун после стопа по символу для Блока 3, минут; 0 = выкл. */
    var scannerB3SlCooldownMin: Int
        get() = plain.getInt("scanner_b3_sl_cooldown_min",
            com.cryptobot.app.engine.BlockProfiles.GATES_B3.slCooldownMinDef)
        set(v) = plain.edit().putInt("scanner_b3_sl_cooldown_min", v).apply()

    /** R91: пауза после двух стопов подряд по символу для Блока 3, минут; 0 = выкл. */
    var scannerB3DoubleLossCooldownMin: Int
        get() = plain.getInt("scanner_b3_double_loss_cooldown_min",
            com.cryptobot.app.engine.BlockProfiles.GATES_B3.doubleLossCooldownMinDef)
        set(v) = plain.edit().putInt("scanner_b3_double_loss_cooldown_min", v).apply()

    /** R91: кулдаун после стопа для блока (B1/B2/B3). */
    fun slCooldownMinForBlock(block: String): Int = when (block) {
        "B2" -> scannerB2SlCooldownMin; "B3" -> scannerB3SlCooldownMin
        else -> scannerB1SlCooldownMin
    }

    /** R91: пауза после двух стопов подряд для блока (B1/B2/B3). */
    fun doubleLossCooldownMinForBlock(block: String): Int = when (block) {
        "B2" -> scannerB2DoubleLossCooldownMin; "B3" -> scannerB3DoubleLossCooldownMin
        else -> scannerB1DoubleLossCooldownMin
    }

    /** Лимит суммарной маржи активных ордеров, % эквити; 0 = выкл.
     *  R93: это портфельный предохранитель (не суточный лимит) — единственный
     *  общий гейт трёх независимых блоков. Суточные стопы (ручной haltDay USDT,
     *  −2R блока, −2% системы, лимиты сетапов/день) удалены в R93. */
    var scannerExposureCapPct: Double
        get() = java.lang.Double.longBitsToDouble(
            plain.getLong("scanner_exposure_cap_pct",
                java.lang.Double.doubleToLongBits(50.0)))
        set(v) = plain.edit().putLong("scanner_exposure_cap_pct",
            java.lang.Double.doubleToLongBits(v)).apply()

    // ---- R28: движок анализа эффективности ордеров (итоги каждые 3 ч) ----

    /** Метка последней итоговой сводки анализа эффективности. */
    var effectSummaryAtMs: Long
        get() = plain.getLong("effect_summary_at", 0L)
        set(v) = plain.edit().putLong("effect_summary_at", v).apply()

    fun saveEffectFindings(
        list: List<com.cryptobot.app.engine.OrderEffectAnalyzer.Finding>) {
        val arr = org.json.JSONArray()
        list.takeLast(com.cryptobot.app.engine.OrderEffectAnalyzer.MAX_STORED_FINDINGS)
            .forEach { f ->
                arr.put(org.json.JSONObject().apply {
                    put("orderId", f.orderId); put("symbol", f.symbol)
                    put("severity", f.severity.name); put("code", f.code)
                    put("text", f.text); put("atMs", f.atMs)
                })
            }
        plain.edit().putString("effect_findings", arr.toString()).apply()
    }

    fun loadEffectFindings(): List<com.cryptobot.app.engine.OrderEffectAnalyzer.Finding> =
        runCatching {
            val arr = org.json.JSONArray(plain.getString("effect_findings", "[]") ?: "[]")
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                com.cryptobot.app.engine.OrderEffectAnalyzer.Finding(
                    orderId = o.optString("orderId"), symbol = o.optString("symbol"),
                    severity = runCatching {
                        com.cryptobot.app.engine.OrderEffectAnalyzer.Severity
                            .valueOf(o.optString("severity", "WARN"))
                    }.getOrDefault(com.cryptobot.app.engine.OrderEffectAnalyzer.Severity.WARN),
                    code = o.optString("code"), text = o.optString("text"),
                    atMs = o.optLong("atMs", 0L))
            }
        }.getOrDefault(emptyList())

    // ---- R46: накопитель результативности сканера «Всего» ----
    // Живое окно истории ограничено MAX_ORDERS=50; вытесненные ордера
    // сворачиваются движком в этот кумулятивный счётчик (fold-on-prune),
    // чтобы блок «Всего с момента работы бота» оставался честным.
    fun loadScannerPerfCum(): com.cryptobot.app.engine.ScannerPerfStats.CumPerf =
        plain.getString("scanner_perf_cum", null)?.let {
            runCatching {
                com.cryptobot.app.engine.ScannerPerfStats.CumPerf.fromJson(org.json.JSONObject(it))
            }.getOrNull()
        } ?: com.cryptobot.app.engine.ScannerPerfStats.CumPerf()

    fun saveScannerPerfCum(c: com.cryptobot.app.engine.ScannerPerfStats.CumPerf) =
        plain.edit().putString("scanner_perf_cum", c.toJson().toString()).apply()

    fun saveEffectSummary(s: com.cryptobot.app.engine.OrderEffectAnalyzer.Summary) =
        plain.edit().putString("effect_summary",
            com.cryptobot.app.engine.EffectJournal.toJson(s).toString()).apply()

    // ---- R50: суточный журнал почасовых сводок (TTL 24 ч, кап 24) ----
    fun saveEffectJournal(list: List<com.cryptobot.app.engine.OrderEffectAnalyzer.Summary>) =
        plain.edit().putString("effect_journal",
            com.cryptobot.app.engine.EffectJournal.listToString(list)).apply()

    fun loadEffectJournal(nowMs: Long = System.currentTimeMillis()):
        List<com.cryptobot.app.engine.OrderEffectAnalyzer.Summary> =
        com.cryptobot.app.engine.EffectJournal.listFromString(
            plain.getString("effect_journal", null), nowMs)

    fun loadEffectSummary(): com.cryptobot.app.engine.OrderEffectAnalyzer.Summary? =
        runCatching {
            com.cryptobot.app.engine.EffectJournal.fromJson(
                org.json.JSONObject(plain.getString("effect_summary", null) ?: return null))
        }.getOrNull()

    /** Фоновый авто-скан рынка сканером (периодический scanForSignals). */
    var scannerAutoScanEnabled: Boolean
        get() = plain.getBoolean("scanner_auto_scan_enabled", true)
        set(v) = plain.edit().putBoolean("scanner_auto_scan_enabled", v).apply()

    /** Период фонового авто-скана, минут. R120: ручная лестница 5с…1ч
     *  (ScannerPeriodAdvisor.PERIODS_MS / 60000); действует в режиме MANUAL,
     *  в AUTO период вычисляется по запросу бота (scannerAutoScanPeriodMode). */
    var scannerAutoScanIntervalMin: Float
        get() = plain.getFloat("scanner_auto_scan_min", 1.0f)
        set(v) = plain.edit().putFloat("scanner_auto_scan_min", v).apply()

    /** R61 (U-3, ТЗ v2.0 §14.4): пуш-уведомления о сильных сигналах
     *  (score ≥ 75 + тайминг «оптимум», не чаще 1 раза в 5 мин на символ). */
    var scannerPushEnabled: Boolean
        get() = plain.getBoolean("scanner_push_enabled", true)
        set(v) = plain.edit().putBoolean("scanner_push_enabled", v).apply()

    /** R63: режим фильтра тренда BTC 1h — HARD (вето против тренда, доктрина
     *  R13) | SOFT (штраф скора −15; дефолт R63 — реверс-сканер обязан видеть
     *  контр-режимные развороты) | OFF (выкл). */
    var scannerBtcFilterMode: String   // HARD | SOFT | OFF
        get() = plain.getString("scanner_btc_filter_mode", "SOFT") ?: "SOFT"
        set(v) = plain.edit().putString("scanner_btc_filter_mode", v).apply()

    // ---- R21: профессиональный сканер ----

    /** Глубина сканирования: сколько пар проходят глубокий K-line анализ за проход. */
    var scannerScanDepth: Int
        get() = plain.getInt("scanner_scan_depth", 300)   // R58: глубина 300–500 (было 120)
        set(v) = plain.edit().putInt("scanner_scan_depth", v).apply()

    // ---- R71: архитектура блоков (ТЗ «антиманипуляция» §6–§8; R86: + Блок 3) ----

    /** Авто-исполнение Блока 1 «Антиманипуляция» (вход против выноса). */
    var scannerB1AutoEnabled: Boolean
        get() = plain.getBoolean("scanner_b1_auto", false)
        set(v) = plain.edit().putBoolean("scanner_b1_auto", v).apply()

    /** Авто-исполнение Блока 2 «Скальпер» (вход по выносу, импульс). */
    var scannerB2AutoEnabled: Boolean
        get() = plain.getBoolean("scanner_b2_auto", false)
        set(v) = plain.edit().putBoolean("scanner_b2_auto", v).apply()

    /** R265 «ЗАМЕР»: персист счётчиков судьбы лимитных входов и калибровочного
     *  замера глубины Б1 (38/50%, аудит Б1 — только учёт, без смены параметров). */
    var b1FillStatsJson: String
        get() = plain.getString("b1_fill_stats_json", "") ?: ""
        set(v) = plain.edit().putString("b1_fill_stats_json", v).apply()

    /** R360 «SIM-КАПИТАЛ»: база сайзинга PAPER-исполнения без API-ключей.
     *  Живой баланс в SIM не читается (fetchEquity = 0) — без этой настройки
     *  риск-план отклонял ВСЕ сигналы ВСЕХ блоков («нулевой риск-бюджет»,
     *  журнал 06.12: 1725/1760 пропусков). 0 = выкл (фолбэк на живой баланс). */
    var scannerSimEquityUsdt: Double
        get() = java.lang.Double.longBitsToDouble(
            plain.getLong("scanner_sim_equity_usdt",
                java.lang.Double.doubleToLongBits(1000.0)))
        set(v) = plain.edit().putLong("scanner_sim_equity_usdt",
            java.lang.Double.doubleToLongBits(v.coerceIn(0.0, 1_000_000.0))).apply()

    /** R360 «ПОЛНЫЙ СБРОС»: версия, на которой последний раз выполнялся
     *  одноразовый сброс статистики ALGO-контура (0 = никогда). */
    var algoStatsResetDoneVersion: Int
        get() = plain.getInt("algo_stats_reset_done_version", 0)
        set(v) = plain.edit().putInt("algo_stats_reset_done_version", v).apply()

    /** R360: удаление ВСЕХ статистических ключей ALGO-контура. НЕ трогает
     *  настройки риска, API-ключи, позиции/ордера и чужие контуры (ACTA/IHG). */
    fun clearAlgoStatsKeys() {
        plain.edit()
            .remove("algo_contour_events")
            .remove("scan_events")
            .remove("effect_findings")
            .remove("effect_summary")
            .remove("effect_journal")
            .remove("effect_summary_at")
            .remove("b1_fill_stats_json")
            .remove("scanner_phases_json")
            .remove("scout_watch_states_json")
            .remove("algo_contour_day_stamp")
            .remove("algo_contour_day_passes")
            .remove("algo_contour_day_signals")
            .remove("algo_contour_day_fires")
            .apply()
    }

    // ---- R284 «ЕДИНЫЙ КОНТУР»: умный маршрутизатор Б1–Б4 ----
    // Сканер — датчик (не решает); маршрутизатор решает и учится на опыте
    // (CellTable). Ползунок «макс. авто-запусков за проход» (R73) УПРАЗДНЁН —
    // число слотов K вычисляется: DD-стоп дня / риск на сделку. TpMagnet (R95)
    // упразднён: динамическое притягивание тейков противоречило измеренным
    // профилям выходов атласа R283; защита стопа при тренд-флипе сохранена
    // (TrendForecast, R135/R136).

    /** Единый контур: решения входов у маршрутизатора (score-автозапуск выкл). */
    var unifiedContourEnabled: Boolean
        get() = plain.getBoolean("unified_contour_enabled", true)
        set(v) = plain.edit().putBoolean("unified_contour_enabled", v).apply()

    // ---------------- R293 «ПОЛНОМОЧИЯ» ----------------
    // Торговые полномочия советника R292 по движкам. ЖЕЛЕЗНО: OFF по
    // умолчанию; включение — только после зелёного жюри ghost-отчёта
    // (AdvisorPowers.gateOpen) и явной команды оператора (свитч в UI).
    // ВЫКЛ — советник снова чистая тень (предложения только в журнале).

    /** Полномочия над ордерами контура (ScannerOrderEngine). Этап 1 R293. */
    var advisorPowersContourEnabled: Boolean
        get() = plain.getBoolean("advisor_powers_contour", false)
        set(v) = plain.edit().putBoolean("advisor_powers_contour", v).apply()

    /** Полномочия над сеткой IHG. Этап 2 (механика сетки — отдельный релиз). */
    var advisorPowersIhgEnabled: Boolean
        get() = plain.getBoolean("advisor_powers_ihg", false)
        set(v) = plain.edit().putBoolean("advisor_powers_ihg", v).apply()

    /** Полномочия над АЦТА. Этап 2 (механика АЦТА — отдельный релиз). */
    var advisorPowersActaEnabled: Boolean
        get() = plain.getBoolean("advisor_powers_acta", false)
        set(v) = plain.edit().putBoolean("advisor_powers_acta", v).apply()

    /** Флаг полномочий по имени движка (единая точка для контроллера). */
    fun advisorPowersEnabled(engine: String): Boolean = when (engine) {
        "CONTOUR" -> advisorPowersContourEnabled
        "IHG" -> advisorPowersIhgEnabled
        "ACTA" -> advisorPowersActaEnabled
        else -> false
    }

    // ---- R382 «Б1-КАПСУЛА»: свои ключи капсулы (ни к чему чужому) ----

    /** РУБИЛЬНИК капсулы Б1: Вкл — свой цикл сканирования; Выкл — ноль нагрузки. */
    var b1CapsuleEnabled: Boolean
        get() = plain.getBoolean("b1c_enabled", true)
        set(v) = plain.edit().putBoolean("b1c_enabled", v).apply()

    /** SIM-эквити капсулы, USDT (свой сайзинг, не от контура). */
    var b1cSimEquity: Double
        get() = java.lang.Double.longBitsToDouble(
            plain.getLong("b1c_sim_equity", java.lang.Double.doubleToLongBits(1000.0)))
        set(v) = plain.edit().putLong("b1c_sim_equity",
            java.lang.Double.doubleToRawLongBits(v)).apply()

    /** Свои позиции капсулы (JSON). */
    var b1cPositions: String
        get() = plain.getString("b1c_positions", "[]") ?: "[]"
        set(v) = plain.edit().putString("b1c_positions", v).apply()

    /** Свой журнал капсулы (JSON-кольцо). */
    var b1cJournal: String
        get() = plain.getString("b1c_journal", "[]") ?: "[]"
        set(v) = plain.edit().putString("b1c_journal", v).apply()

    /** Нетто дня капсулы, USDT. */
    var b1cTodayNet: Double
        get() = java.lang.Double.longBitsToDouble(
            plain.getLong("b1c_today_net", java.lang.Double.doubleToLongBits(0.0)))
        set(v) = plain.edit().putLong("b1c_today_net",
            java.lang.Double.doubleToRawLongBits(v)).apply()

    /** Закрыто сделок капсулы за день. */
    var b1cClosedToday: Int
        get() = plain.getInt("b1c_closed_today", 0)
        set(v) = plain.edit().putInt("b1c_closed_today", v).apply()

    /** Новая эпоха Б1 Pump/Dump: состояние, журнал и дневные счётчики отделены от legacy. */
    var b1cPumpState: String
        get() = plain.getString("b1c_pump_state", "{}") ?: "{}"
        set(v) = plain.edit().putString("b1c_pump_state", v).apply()

    var b1cPumpJournal: String
        get() = plain.getString("b1c_pump_journal", "[]") ?: "[]"
        set(v) = plain.edit().putString("b1c_pump_journal", v).apply()

    var b1cPumpTodayNet: Double
        get() = java.lang.Double.longBitsToDouble(
            plain.getLong("b1c_pump_today_net", java.lang.Double.doubleToLongBits(0.0)))
        set(v) = plain.edit().putLong("b1c_pump_today_net",
            java.lang.Double.doubleToRawLongBits(v)).apply()

    var b1cPumpClosedToday: Int
        get() = plain.getInt("b1c_pump_closed_today", 0)
        set(v) = plain.edit().putInt("b1c_pump_closed_today", v).apply()

    /** R389: лимит одновременно открытых позиций капсулы Б1 (ручной 1..5). */
    var b1cMaxOpen: Int
        get() = plain.getInt("b1c_max_open", 3)
        set(v) = plain.edit().putInt("b1c_max_open", v.coerceIn(1, 5)).apply()

    /** R389: риск на сделку капсулы Б1, % SIM-эквити (0.25–2.0). */
    var b1cRiskPct: Double
        get() = java.lang.Double.longBitsToDouble(
            plain.getLong("b1c_risk_pct", java.lang.Double.doubleToLongBits(1.0)))
        set(v) = plain.edit().putLong("b1c_risk_pct",
            java.lang.Double.doubleToRawLongBits(v.coerceIn(0.1, 2.0))).apply()

    /** Риск новой Pump/Dump-эпохи: старый процент риска не наследуется. */
    var b1cPumpRiskPct: Double
        get() = java.lang.Double.longBitsToDouble(
            plain.getLong("b1c_pump_risk_pct", java.lang.Double.doubleToLongBits(0.5)))
        set(v) = plain.edit().putLong("b1c_pump_risk_pct",
            java.lang.Double.doubleToRawLongBits(v.coerceIn(0.1, 2.0))).apply()

    // ---- R389: состояние карточек-аккордеонов (свернуто/развёрнуто) ----

    /** Rазвёрнута ли карточка-аккордеон с ключом [key] (дефолт [def]). */
    fun accordionExpanded(key: String, def: Boolean): Boolean =
        plain.getBoolean("acc_" + key, def)

    /** Запомнить состояние карточки-аккордеона (переживает навигацию/перезапуск). */
    fun setAccordionExpanded(key: String, v: Boolean) {
        plain.edit().putBoolean("acc_" + key, v).apply()
    }

    // ---- R385 «Б2-КАПСУЛА»: свои ключи капсулы Блока 2 «Скальпер» ----

    /** РУБИЛЬНИК капсулы Б2: Вкл — свой цикл; Выкл — ноль нагрузки. */
    var b2cEnabled: Boolean
        get() = plain.getBoolean("b2c_enabled", true)
        set(v) = plain.edit().putBoolean("b2c_enabled", v).apply()

    /** Лимит одновременно открытых монет капсулы Б2 (ручной выбор 1..4). */
    var b2cMaxOpen: Int
        get() = plain.getInt("b2c_max_open", 4).coerceIn(1, 4)
        set(v) = plain.edit().putInt("b2c_max_open", v.coerceIn(1, 4)).apply()

    /** Ручная маржа новой позиции Б2, USDT; 0 — без отдельного margin-cap.
     *  Номинал всё равно ограничен риском 0,5% и 2× equity; плечо расчётное 5×. */
    var b2cMarginManualUsdt: Double
        get() = java.lang.Double.longBitsToDouble(
            plain.getLong("b2c_margin_manual", java.lang.Double.doubleToLongBits(0.0)))
        set(v) = plain.edit().putLong("b2c_margin_manual",
            java.lang.Double.doubleToRawLongBits(v.coerceIn(0.0, 1_000_000_000.0))).apply()

    /** Дневной риск Б2 и паузы/blacklist, переживающие restart. */
    var b2cRiskState: String
        get() = plain.getString("b2c_risk_state", "{}") ?: "{}"
        set(v) = plain.edit().putString("b2c_risk_state", v).apply()

    /** Лимит депозита: true — авто от кошелька Bybit (мост под LIVE);
     *  false — ручной [b2cDepositManualUsdt]. */
    var b2cDepositAuto: Boolean
        get() = plain.getBoolean("b2c_deposit_auto", false)
        set(v) = plain.edit().putBoolean("b2c_deposit_auto", v).apply()

    /** Ручной лимит депозита капсулы Б2, USDT (сайзинг риска 0.5%). */
    var b2cDepositManualUsdt: Double
        get() = java.lang.Double.longBitsToDouble(
            plain.getLong("b2c_deposit_manual", java.lang.Double.doubleToLongBits(1000.0)))
        set(v) = plain.edit().putLong("b2c_deposit_manual",
            java.lang.Double.doubleToRawLongBits(v)).apply()

    /** Свои позиции капсулы Б2 (JSON). */
    var b2cPositions: String
        get() = plain.getString("b2c_positions", "[]") ?: "[]"
        set(v) = plain.edit().putString("b2c_positions", v).apply()

    /** Свои лимитные заявки на ретест (JSON). */
    var b2cPending: String
        get() = plain.getString("b2c_pending", "[]") ?: "[]"
        set(v) = plain.edit().putString("b2c_pending", v).apply()

    /** Свой журнал капсулы Б2 (JSON-кольцо). */
    var b2cJournal: String
        get() = plain.getString("b2c_journal", "[]") ?: "[]"
        set(v) = plain.edit().putString("b2c_journal", v).apply()

    /** Ключ UTC-дня счётчиков капсулы Б2 (epoch-day). */
    var b2cDayKey: Long
        get() = plain.getLong("b2c_day_key", 0L)
        set(v) = plain.edit().putLong("b2c_day_key", v).apply()

    /** Нетто дня капсулы Б2, USDT. */
    var b2cTodayNet: Double
        get() = java.lang.Double.longBitsToDouble(
            plain.getLong("b2c_today_net", java.lang.Double.doubleToLongBits(0.0)))
        set(v) = plain.edit().putLong("b2c_today_net",
            java.lang.Double.doubleToRawLongBits(v)).apply()

    /** Закрыто сделок капсулы Б2 за день. */
    var b2cClosedToday: Int
        get() = plain.getInt("b2c_closed_today", 0)
        set(v) = plain.edit().putInt("b2c_closed_today", v).apply()

    /** Прибыльных закрытий капсулы Б2 за день (WR). */
    var b2cWinsToday: Int
        get() = plain.getInt("b2c_wins_today", 0)
        set(v) = plain.edit().putInt("b2c_wins_today", v).apply()

    /** B2 v2: постоянный реестр закрытых сделок (JSON, кольцо 2000). */
    var b2cTradeLedger: String
        get() = plain.getString("b2c_trade_ledger", "[]") ?: "[]"
        set(v) = plain.edit().putString("b2c_trade_ledger", v).apply()

    /** B2 v2: versioned event-ID/state persistence; одно событие = один вход. */
    var b2cEvents: String
        get() = plain.getString("b2c_events", "{\"v\":1,\"items\":[]}") ?: "{\"v\":1,\"items\":[]}"
        set(v) = plain.edit().putString("b2c_events", v).apply()

    /** B2 v2: cooldown после закрытия переживает restart. */
    var b2cCooldowns: String
        get() = plain.getString("b2c_cooldowns", "{\"v\":1,\"items\":[]}") ?: "{\"v\":1,\"items\":[]}"
        set(v) = plain.edit().putString("b2c_cooldowns", v).apply()

    // ---- R386 «Б3-КАПСУЛА»: состояние капсулы Блока 3 «Разворотный скальпер» ----

    /** Рубильник капсулы Б3 (дефолт ВКЛ — SIM-замер сетапов R1/R2/R3). */
    var b3cEnabled: Boolean
        get() = plain.getBoolean("b3c_enabled", true)
        set(v) = plain.edit().putBoolean("b3c_enabled", v).apply()

    /** AEGIS: одновременно открытых скальпов (ручной 1–2, дефолт 2). */
    var b3cMaxOpen: Int
        get() = plain.getInt("b3c_max_open", 2).coerceIn(1, 2)
        set(v) = plain.edit().putInt("b3c_max_open", v.coerceIn(1, 2)).apply()

    /** Риск на скальп, доля equity: 0.003 = 0,3%. */
    var b3cRiskPct: Double
        get() = java.lang.Double.longBitsToDouble(
            plain.getLong("b3c_aegis_risk", java.lang.Double.doubleToLongBits(0.003)))
        set(v) = plain.edit().putLong("b3c_aegis_risk",
            java.lang.Double.doubleToRawLongBits(v.coerceIn(0.0015, 0.008))).apply()

    /** Ручной потолок эффективного плеча; перед ENTRY сверяется с лимитом инструмента Bybit. */
    var b3cMaxLeverage: Double
        get() = java.lang.Double.longBitsToDouble(
            plain.getLong("b3c_max_leverage", java.lang.Double.doubleToLongBits(4.0)))
        set(v) = plain.edit().putLong("b3c_max_leverage",
            java.lang.Double.doubleToRawLongBits(v.coerceIn(1.0, 100.0))).apply()

    /** Дневной стоп AEGIS, доля стартового equity: 0.015 = 1,5%. */
    var b3cDailyLossPct: Double
        get() = java.lang.Double.longBitsToDouble(
            plain.getLong("b3c_daily_loss", java.lang.Double.doubleToLongBits(0.015)))
        set(v) = plain.edit().putLong("b3c_daily_loss",
            java.lang.Double.doubleToRawLongBits(v)).apply()

    /** Паузы после стопа и маркер алгоритма, переживающие restart. */
    var b3cRiskState: String
        get() = plain.getString("b3c_risk_state", "{}") ?: "{}"
        set(v) = plain.edit().putString("b3c_risk_state", v).apply()

    /** true — лимит депозита капсулы Б3 авто (кошелёк Bybit через WalletMirror);
     *  false — ручной [b3cDepositManualUsdt]. */
    var b3cDepositAuto: Boolean
        get() = plain.getBoolean("b3c_deposit_auto", false)
        set(v) = plain.edit().putBoolean("b3c_deposit_auto", v).apply()

    /** Ручной лимит депозита капсулы Б3, USDT. */
    var b3cDepositManualUsdt: Double
        get() = java.lang.Double.longBitsToDouble(
            plain.getLong("b3c_deposit_manual", java.lang.Double.doubleToLongBits(1000.0)))
        set(v) = plain.edit().putLong("b3c_deposit_manual",
            java.lang.Double.doubleToRawLongBits(v)).apply()

    /** Свои позиции капсулы Б3 (JSON). */
    var b3cPositions: String
        get() = plain.getString("b3c_positions", "[]") ?: "[]"
        set(v) = plain.edit().putString("b3c_positions", v).apply()

    /** Свои лимитные заявки OTE капсулы Б3 (JSON). */
    var b3cPending: String
        get() = plain.getString("b3c_pending", "[]") ?: "[]"
        set(v) = plain.edit().putString("b3c_pending", v).apply()

    /** Свой журнал капсулы Б3 (JSON-кольцо). */
    var b3cJournal: String
        get() = plain.getString("b3c_journal", "[]") ?: "[]"
        set(v) = plain.edit().putString("b3c_journal", v).apply()

    /** Ключ UTC-дня счётчиков капсулы Б3 (epoch-day). */
    var b3cDayKey: Long
        get() = plain.getLong("b3c_day_key", 0L)
        set(v) = plain.edit().putLong("b3c_day_key", v).apply()

    /** Нетто дня капсулы Б3, USDT. */
    var b3cTodayNet: Double
        get() = java.lang.Double.longBitsToDouble(
            plain.getLong("b3c_today_net", java.lang.Double.doubleToLongBits(0.0)))
        set(v) = plain.edit().putLong("b3c_today_net",
            java.lang.Double.doubleToRawLongBits(v)).apply()

    /** Закрыто сделок капсулы Б3 за день. */
    var b3cClosedToday: Int
        get() = plain.getInt("b3c_closed_today", 0)
        set(v) = plain.edit().putInt("b3c_closed_today", v).apply()

    /** Прибыльных закрытий капсулы Б3 за день (WR). */
    var b3cWinsToday: Int
        get() = plain.getInt("b3c_wins_today", 0)
        set(v) = plain.edit().putInt("b3c_wins_today", v).apply()

    /** Раздельная статистика дня по сетапам R1/R2/R3 (JSON {"R1":[closed,wins,net]}). */
    var b3cSetupStats: String
        get() = plain.getString("b3c_setup_stats", "{}") ?: "{}"
        set(v) = plain.edit().putString("b3c_setup_stats", v).apply()

    /** Метки лимитов эмиссии сетапов Б3 (JSON {"R1|SYM": ts}, §8.2). */
    var b3cEmissions: String
        get() = plain.getString("b3c_emissions", "{}") ?: "{}"
        set(v) = plain.edit().putString("b3c_emissions", v).apply()

    /** B3 v2: активные события RETURNED/ACCEPTED, резервирующие слоты (JSON). */
    var b3cCandidates: String
        get() = plain.getString("b3c_candidates", "[]") ?: "[]"
        set(v) = plain.edit().putString("b3c_candidates", v).apply()

    /** B3 v2: постоянный реестр закрытых SIM-сделок (JSON, до 2000 записей). */
    var b3cTradeLedger: String
        get() = plain.getString("b3c_trade_ledger", "[]") ?: "[]"
        set(v) = plain.edit().putString("b3c_trade_ledger", v).apply()

    /** B3 v2: терминальные event-ID против повторной эмиссии и журнального спама. */
    var b3cEventHistory: String
        get() = plain.getString("b3c_event_history", "[]") ?: "[]"
        set(v) = plain.edit().putString("b3c_event_history", v).apply()

    // ---- R387 «Б4-КАПСУЛА»: состояние капсулы Блока 4 «Лимитник» ----

    /** Рубильник капсулы Б4 (дефолт ВКЛ — SIM-замер по ячейкам группа×сторона). */
    var b4cEnabled: Boolean
        get() = plain.getBoolean("b4c_enabled", true)
        set(v) = plain.edit().putBoolean("b4c_enabled", v).apply()

    /** Лимит одновременно открытых монет капсулы Б4 (ручной 1–5, дефолт 1). */
    var b4cMaxOpen: Int
        get() = plain.getInt("b4c_max_open", 1)
        set(v) = plain.edit().putInt("b4c_max_open", v.coerceIn(1, 5)).apply()

    /** Риск на сделку капсулы Б4, % лимита депозита (дефолт 0.5 — план R284). */
    var b4cRiskPct: Double
        get() = java.lang.Double.longBitsToDouble(
            plain.getLong("b4c_risk_pct", java.lang.Double.doubleToLongBits(0.5)))
        set(v) = plain.edit().putLong("b4c_risk_pct",
            java.lang.Double.doubleToRawLongBits(v.coerceIn(0.1, 2.0))).apply()

    /** true — лимит депозита капсулы Б4 авто (кошелёк Bybit через WalletMirror);
     *  false — ручной [b4cDepositManualUsdt]. */
    var b4cDepositAuto: Boolean
        get() = plain.getBoolean("b4c_deposit_auto", false)
        set(v) = plain.edit().putBoolean("b4c_deposit_auto", v).apply()

    /** Ручной лимит депозита капсулы Б4, USDT. */
    var b4cDepositManualUsdt: Double
        get() = java.lang.Double.longBitsToDouble(
            plain.getLong("b4c_deposit_manual", java.lang.Double.doubleToLongBits(1000.0)))
        set(v) = plain.edit().putLong("b4c_deposit_manual",
            java.lang.Double.doubleToRawLongBits(v)).apply()

    /** Свои позиции капсулы Б4 (JSON). */
    var b4cPositions: String
        get() = plain.getString("b4c_positions", "[]") ?: "[]"
        set(v) = plain.edit().putString("b4c_positions", v).apply()

    /** Свои отдыхающие лимиты капсулы Б4 (JSON). */
    var b4cPending: String
        get() = plain.getString("b4c_pending", "[]") ?: "[]"
        set(v) = plain.edit().putString("b4c_pending", v).apply()

    /** Свой журнал капсулы Б4 (JSON-кольцо). */
    var b4cJournal: String
        get() = plain.getString("b4c_journal", "[]") ?: "[]"
        set(v) = plain.edit().putString("b4c_journal", v).apply()

    /** Постоянный реестр закрытых сделок Б4: отдельно от диагностики сканера. */
    var b4cTradeLedger: String
        get() = plain.getString("b4c_trade_ledger", "[]") ?: "[]"
        set(v) = plain.edit().putString("b4c_trade_ledger", v).apply()

    /** Ключ UTC-дня счётчиков капсулы Б4 (epoch-day). */
    var b4cDayKey: Long
        get() = plain.getLong("b4c_day_key", 0L)
        set(v) = plain.edit().putLong("b4c_day_key", v).apply()

    /** Нетто дня капсулы Б4, USDT. */
    var b4cTodayNet: Double
        get() = java.lang.Double.longBitsToDouble(
            plain.getLong("b4c_today_net", java.lang.Double.doubleToLongBits(0.0)))
        set(v) = plain.edit().putLong("b4c_today_net",
            java.lang.Double.doubleToRawLongBits(v)).apply()

    /** Закрыто сделок капсулы Б4 за день. */
    var b4cClosedToday: Int
        get() = plain.getInt("b4c_closed_today", 0)
        set(v) = plain.edit().putInt("b4c_closed_today", v).apply()

    /** Прибыльных закрытий капсулы Б4 за день (WR). */
    var b4cWinsToday: Int
        get() = plain.getInt("b4c_wins_today", 0)
        set(v) = plain.edit().putInt("b4c_wins_today", v).apply()

    /** Раздельная статистика дня по ячейкам «группа|сторона» (JSON {"PD|L":[closed,wins,net]}). */
    var b4cCellStats: String
        get() = plain.getString("b4c_cell_stats", "{}") ?: "{}"
        set(v) = plain.edit().putString("b4c_cell_stats", v).apply()

    /** R403 «АНТИНОЖ»: JSON "SYMBOL" → {f: серия провалов модели, u: карантин до ms}. */
    var b4cKnifeJson: String
        get() = plain.getString("b4c_knife_json", "{}") ?: "{}"
        set(v) = plain.edit().putString("b4c_knife_json", v).apply()

    /** vc418 F2 «АНТИДОГОН»: JSON "SYMBOL" → кулдаун до ms после минуса стадии 0. */
    var b4cCooldownJson: String
        get() = plain.getString("b4c_cooldown_json", "{}") ?: "{}"
        set(v) = plain.edit().putString("b4c_cooldown_json", v).apply()

    /** vc418 F2 «АНТИДОГОН»: JSON "SYMBOL" → дневной нетто (сброс в rollDay). */
    var b4cDayNetJson: String
        get() = plain.getString("b4c_daynet_json", "{}") ?: "{}"
        set(v) = plain.edit().putString("b4c_daynet_json", v).apply()

    // ---- R413 «ДИВИЗОР НАПРАВЛЕНИЯ»: надстройка над гейтами входа Б1–Б4 ----

    /** Рубильник надстройки направления (дефолт ВКЛ): вход капсулы только в
     *  сторону согласия 1H/4H EMA20 (DirectionEngine); разнобой — стоп обеим. */
    var directionFilterEnabled: Boolean
        get() = plain.getBoolean("direction_filter_enabled", true)
        set(v) = plain.edit().putBoolean("direction_filter_enabled", v).apply()

    // ---- R391: накопительная (за всё время) статистика капсул для PRO-карточки ----
    // JSON CapsuleCum: net/closed/wins/gw/gl/ls/mls/tp1..3/sym{}/hist[]

    /** Накопительная статистика капсулы Б1 (JSON CapsuleCum). */
    var b1cCum: String
        get() = plain.getString("b1c_cum", "{}") ?: "{}"
        set(v) = plain.edit().putString("b1c_cum", v).apply()

    /** Накопительная статистика новой Б1 Pump/Dump-эпохи; legacy b1c_cum сохранён отдельно. */
    var b1cPumpCum: String
        get() = plain.getString("b1c_pump_cum", "{}") ?: "{}"
        set(v) = plain.edit().putString("b1c_pump_cum", v).apply()

    /** Накопительная статистика капсулы Б2 (JSON CapsuleCum). */
    var b2cCum: String
        get() = plain.getString("b2c_cum", "{}") ?: "{}"
        set(v) = plain.edit().putString("b2c_cum", v).apply()

    /** Накопительная статистика капсулы Б3 (JSON CapsuleCum). */
    var b3cCum: String
        get() = plain.getString("b3c_cum", "{}") ?: "{}"
        set(v) = plain.edit().putString("b3c_cum", v).apply()

    /** Накопительная статистика капсулы Б4 (JSON CapsuleCum). */
    var b4cCum: String
        get() = plain.getString("b4c_cum", "{}") ?: "{}"
        set(v) = plain.edit().putString("b4c_cum", v).apply()

    // ---- R384 «УЧЁТ ТРАФИКА»: накопители по-контурного счётчика сети ----

    /** JSON-карта контур → [upBytes, downBytes, calls] (TrafficMeter). */
    var trafficTotals: String
        get() = plain.getString("traffic_totals", "{}") ?: "{}"
        set(v) = plain.edit().putString("traffic_totals", v).apply()

    /** Момент старта учёта трафика (или последнего сброса кнопкой). */
    var trafficSinceMs: Long
        get() = plain.getLong("traffic_since_ms", 0L)
        set(v) = plain.edit().putLong("traffic_since_ms", v).apply()

    /** Риск на сделку контура, % депозита (план R284: 0.5). */
    var routerRiskPct: Double
        get() = java.lang.Double.longBitsToDouble(
            plain.getLong("router_risk_pct", java.lang.Double.doubleToLongBits(0.5)))
        set(v) = plain.edit().putLong("router_risk_pct",
            java.lang.Double.doubleToLongBits(v.coerceIn(0.1, 2.0))).apply()

    /** Режим Блока 3: "OBSERVE" (наблюдение) | "TRADE" (после опыта ячеек). */
    var routerB3Mode: String
        get() = plain.getString("router_b3_mode", "OBSERVE") ?: "OBSERVE"
        set(v) = plain.edit().putString("router_b3_mode",
            if (v.uppercase() == "TRADE") "TRADE" else "OBSERVE").apply()

    // R403: профиль выходов Б4 (router_b4_profile) УПРАЗДНЁН — лестница
    // выходов теперь строится от дистанции стопа (TP1 0.97R / TP2 1.94R),
    // переключатель ДЕФ/БАЗА/АТАКА снят из UI и кода.

    /** R288 (П5): волатильный пол стопа Б4 — минимальная дистанция в ×ATR5м
     *  (стоп не уже max(0.05%, mult×ATR5м) от входа — защита размера позиции
     *  от взрыва qty на микро-стопе при рождении события тиком). */
    var routerB4MinStopAtrMult: Double
        get() = java.lang.Double.longBitsToDouble(
            plain.getLong("router_b4_min_stop_atr_mult", java.lang.Double.doubleToLongBits(0.5)))
        set(v) = plain.edit().putLong("router_b4_min_stop_atr_mult",
            java.lang.Double.doubleToLongBits(v.coerceIn(0.0, 2.0))).apply()

    /** R288 (П7): раннер-бокс Б4 после фикса TP1, минут (до TP1 — тайм-бокс
     *  профиля 60–90 мин). Решение 1 аудита (vc355): 0 больше не означает
     *  «раннер без дедлайна» — применяется фолбэк
     *  ScannerRisk.B4_RUNNER_BOX_FALLBACK_MIN (300 мин). */
    var routerB4RunnerBoxMin: Int
        get() = plain.getInt("router_b4_runner_box_min", 300)
        set(v) = plain.edit().putInt("router_b4_runner_box_min",
            v.coerceIn(0, 1440)).apply()

    // R403: кеп трекинга стопа Б4 (router_b4_track_k) УПРАЗДНЁН — заявка
    // рождается на возврате (реклейме), экстремум заморожен, трекинга нет.

    /** R268 «ИМПУЛЬС-РАДАР»: персист карточек радара листингов/импульсов
     *  (только рекомендации; авто-действий нет; источники — ПАМЯТЬ R179-Д). */
    var impulseRadarJson: String
        get() = plain.getString("impulse_radar_json", "") ?: ""
        set(v) = plain.edit().putString("impulse_radar_json", v).apply()

    // ---- R96: независимая оценка монет (ScoutWatcher, вкладка Bybit) ----

    /** Фоновое наблюдение «Оценки монеты»: периодические оценки + алерты. */
    var scoutWatchEnabled: Boolean
        get() = plain.getBoolean("scout_watch_enabled", true)
        set(v) = plain.edit().putBoolean("scout_watch_enabled", v).apply()

    /** Периодичность независимой оценки, минут (1..1440). */
    var scoutWatchIntervalMin: Int
        get() = plain.getInt("scout_watch_interval_min", 15)
        set(v) = plain.edit().putInt("scout_watch_interval_min", v).apply()

    /** Watchlist тикеров через запятую (добавляется к топ-N по обороту). */
    var scoutWatchlist: String
        get() = plain.getString("scout_watchlist", "BTCUSDT,ETHUSDT,SOLUSDT")
            ?: "BTCUSDT,ETHUSDT,SOLUSDT"
        set(v) = plain.edit().putString("scout_watchlist", v).apply()

    /** Сколько топ-монет по обороту 24 ч добавлять к наблюдению (0 — выкл). */
    var scoutWatchTopN: Int
        get() = plain.getInt("scout_watch_topn", 5)
        set(v) = plain.edit().putInt("scout_watch_topn", v).apply()

    /** Минимальный рейтинг CRS для алерта точки входа (0..100). */
    var scoutWatchMinRating: Int
        get() = plain.getInt("scout_watch_min_rating", 60)
        set(v) = plain.edit().putInt("scout_watch_min_rating", v).apply()

    /** Риск на сделку для рекомендации размера в алерте (доля эквити). */
    var scoutWatchRiskPct: Double
        get() = java.lang.Double.longBitsToDouble(
            plain.getLong("scout_watch_risk_pct",
                java.lang.Double.doubleToLongBits(0.0075)))
        set(v) = plain.edit().putLong("scout_watch_risk_pct",
            java.lang.Double.doubleToLongBits(v)).apply()

    /** JSON активных алертов точек входа (переживают перезапуск). */
    var scoutWatchAlertsJson: String
        get() = plain.getString("scout_watch_alerts_json", "") ?: ""
        set(v) = plain.edit().putString("scout_watch_alerts_json", v).apply()

    /** JSON статусов наблюдения (дедуп алертов после перезапуска). */
    var scoutWatchStatesJson: String
        get() = plain.getString("scout_watch_states_json", "") ?: ""
        set(v) = plain.edit().putString("scout_watch_states_json", v).apply()

    /** Риск на сделку Блока 1, % капитала блока (§8.2: 0.5–1.0). */
    var scannerB1RiskPct: Double
        get() = java.lang.Double.longBitsToDouble(
            plain.getLong("scanner_b1_risk_pct",
                java.lang.Double.doubleToLongBits(0.75)))
        set(v) = plain.edit().putLong("scanner_b1_risk_pct",
            java.lang.Double.doubleToLongBits(v)).apply()

    /** Риск на сделку Блока 2, % капитала блока (§8.2: 0.3–0.5).
     *  R281 «ИГНИЦИЯ»: дефолт 0.5 — верх концепт-диапазона, риск замера контура. */
    var scannerB2RiskPct: Double
        get() = java.lang.Double.longBitsToDouble(
            plain.getLong("scanner_b2_risk_pct",
                java.lang.Double.doubleToLongBits(0.5)))
        set(v) = plain.edit().putLong("scanner_b2_risk_pct",
            java.lang.Double.doubleToLongBits(v)).apply()

    /** Доля капитала Блока 1, % от выделенного на сканер (§8.2: 60–70).
     *  R93: блоки независимы — у каждого СВОЯ доля, сумма не нормируется
     *  (суммарную маржу страхует общий лимит экспозиции). Диапазон 0–100. */
    var scannerB1CapitalSharePct: Double
        get() = java.lang.Double.longBitsToDouble(
            plain.getLong("scanner_b1_share",
                java.lang.Double.doubleToLongBits(65.0)))
        set(v) = plain.edit().putLong("scanner_b1_share",
            java.lang.Double.doubleToLongBits(v.coerceIn(0.0, 100.0))).apply()

    /** R93: доля капитала Блока 2, % от выделенного на сканер (дефолт 15%).
     *  До R93 Б2 получал «остаток» от Б1/Б3 — теперь доля собственная. */
    var scannerB2CapitalSharePct: Double
        get() = java.lang.Double.longBitsToDouble(
            plain.getLong("scanner_b2_share",
                java.lang.Double.doubleToLongBits(15.0)))
        set(v) = plain.edit().putLong("scanner_b2_share",
            java.lang.Double.doubleToLongBits(v.coerceIn(0.0, 100.0))).apply()

    /** Максимум плеча сигнальных ордеров (кап сверху на деривацию от стопа). */
    var scannerMaxSignalLeverage: Int
        get() = plain.getInt("scanner_max_signal_leverage", 10)
        set(v) = plain.edit().putInt("scanner_max_signal_leverage", v.coerceIn(1, 25)).apply()

    /** Фазовая машина монет (§8.1): JSON-карта symbol → CoinPhase. */
    var scannerPhasesJson: String
        get() = plain.getString("scanner_phases_json", "") ?: ""
        set(v) = plain.edit().putString("scanner_phases_json", v).apply()

    /** Кэш перцентилей глубин выносов (SweepStats): JSON-карта symbol → DepthStats. */
    var scannerSweepStatsJson: String
        get() = plain.getString("scanner_sweep_stats_json", "") ?: ""
        set(v) = plain.edit().putString("scanner_sweep_stats_json", v).apply()

    /** Метка пересчёта перцентилей (TTL 24 ч, §10 — пересчёт регулярный). */
    var scannerSweepStatsAtMs: Long
        get() = plain.getLong("scanner_sweep_stats_at", 0L)
        set(v) = plain.edit().putLong("scanner_sweep_stats_at", v).apply()

    // ---- R72: ручной порог score и ручной буфер SL ----

    // ---- R178: балльные пороги score (R72/R93) УПРАЗДНЕНЫ ----
    // Архитектура Б1-Б3 с чистого листа: авто-вход по прямым условиям блоков
    // (объём/каскад/funding/RR нетто), score остался сортировкой сигналов.
    // Ключи scanner_score_thr*/scanner_b*_score_thr* в SharedPreferences
    // осиротели — нигде не читаются.

    /**
     * R72: ручной буфер SL Блока 1. Выкл (дефолт) — по ТЗ §5.3:
     * max(p80 выносов, 0.4×ATR1h). Вкл — фиксированный [scannerB1SlManualPct]%
     * за экстремумом выноса. R117: страховочный стоп удалён, стоп один.
     */
    var scannerB1SlManualMode: Boolean
        get() = plain.getBoolean("scanner_b1_sl_manual", false)
        set(v) = plain.edit().putBoolean("scanner_b1_sl_manual", v).apply()

    // R93: общий кап дистанции SL (scannerMaxSlDistPct, R73) УДАЛЁН — он резал
    // стопы по чужой мерке (скриншот R93: стопы 25–28% при капе 15%).
    // R118: блочные стратегические капы (TwoBlockEngine.slCapPct) тоже удалены —
    // аудит: экономика сделки от ширины стопа не зависит (риск фиксирован
    // сайзингом, RR Б3 конструируется 1.5R нетто), кап лишь резал авто-входы.

    /** Ручной буфер SL за экстремумом выноса, % (0.3–2.5). */
    var scannerB1SlManualPct: Double
        get() = java.lang.Double.longBitsToDouble(
            plain.getLong("scanner_b1_sl_manual_pct",
                java.lang.Double.doubleToLongBits(0.8)))
        set(v) = plain.edit().putLong("scanner_b1_sl_manual_pct",
            java.lang.Double.doubleToLongBits(v.coerceIn(0.3, 2.5))).apply()

    // ---- R76: таймфрейм слежения сканера и регулируемые лимиты позиций ----

    /** R76: режим таймфрейма слежения сканера — "AUTO" (автовыбор по
     *  эффективности слежения, ScannerTfStats) | "5" | "15" | "30" минут.
     *  R99 (Т-4): LEGACY — единый переключатель заменён парой per-блок
     *  (scannerTfB2Mode/scannerTfB3Mode); ключ сохранён как источник
     *  миграции дефолтов для старых установок. */
    var scannerTfMode: String
        get() = plain.getString("scanner_tf_mode", "AUTO") ?: "AUTO"
        set(v) = plain.edit().putString("scanner_tf_mode",
            if (v.uppercase() in setOf("AUTO", "5", "15", "30")) v.uppercase() else "AUTO").apply()

    /** R99 (Т-4): режим ТФ Блока 2 (S1/S3) — "AUTO" | "5" | "15" | "30".
     *  Дефолт наследует legacy-выбор scannerTfMode (миграция 4.91→4.92). */
    var scannerTfB2Mode: String
        get() = plain.getString("scanner_tf_b2_mode", null) ?: scannerTfMode
        set(v) = plain.edit().putString("scanner_tf_b2_mode",
            if (v.uppercase() in setOf("AUTO", "5", "15", "30")) v.uppercase() else "AUTO").apply()

    /** R99 (Т-4): режим ТФ Блока 3 (R1–R3, ReversalCore) — "AUTO" | "5" | "15" | "30".
     *  Дефолт наследует legacy-выбор scannerTfMode (миграция 4.91→4.92). */
    var scannerTfB3Mode: String
        get() = plain.getString("scanner_tf_b3_mode", null) ?: scannerTfMode
        set(v) = plain.edit().putString("scanner_tf_b3_mode",
            if (v.uppercase() in setOf("AUTO", "5", "15", "30")) v.uppercase() else "AUTO").apply()

    /** R99 (Т-4): ТФ, выбранный автоматикой Блока 2 сейчас (для UI; валиден при AUTO). */
    var scannerTfB2AutoCurrent: Int
        get() = plain.getInt("scanner_tf_b2_auto_current", -1)
            .takeIf { it > 0 } ?: scannerTfAutoCurrent
        set(v) = plain.edit().putInt("scanner_tf_b2_auto_current", v).apply()

    /** R99 (Т-4): метка последнего автопереключения ТФ Блока 2 (гистерезис). */
    var scannerTfB2AutoPickMs: Long
        get() = plain.getLong("scanner_tf_b2_auto_pick_ms", -1L)
            .takeIf { it >= 0 } ?: scannerTfAutoPickMs
        set(v) = plain.edit().putLong("scanner_tf_b2_auto_pick_ms", v).apply()

    /** R99 (Т-4): ТФ, выбранный автоматикой Блока 3 сейчас (для UI; валиден при AUTO). */
    var scannerTfB3AutoCurrent: Int
        get() = plain.getInt("scanner_tf_b3_auto_current", -1)
            .takeIf { it > 0 } ?: scannerTfAutoCurrent
        set(v) = plain.edit().putInt("scanner_tf_b3_auto_current", v).apply()

    /** R99 (Т-4): метка последнего автопереключения ТФ Блока 3 (гистерезис). */
    var scannerTfB3AutoPickMs: Long
        get() = plain.getLong("scanner_tf_b3_auto_pick_ms", -1L)
            .takeIf { it >= 0 } ?: scannerTfAutoPickMs
        set(v) = plain.edit().putLong("scanner_tf_b3_auto_pick_ms", v).apply()

    // ---- R120: таймфрейм Блока 1 (старшие ТФ) и режим периода авто-сканирования ----

    /** R120: режим ТФ Блока 1 (антиманипуляция, §6.2) — "15" (дефолт с R378:
     *  доктрина Ali 08.12 — манипуляции отрабатываются на коротких ТФ) |
     *  "60" | "240" | "720" | "AUTO". */
    var scannerTfB1Mode: String
        get() = plain.getString("scanner_tf_b1_mode", "15") ?: "15"
        set(v) = plain.edit().putString("scanner_tf_b1_mode",
            if (v.uppercase() in setOf("AUTO", "15", "60", "240", "720")) v.uppercase() else "15").apply()

    /** R120: ТФ, выбранный автоматикой Блока 1 сейчас (для UI; валиден при AUTO). */
    var scannerTfB1AutoCurrent: Int
        get() = plain.getInt("scanner_tf_b1_auto_current", 15)
        set(v) = plain.edit().putInt("scanner_tf_b1_auto_current", v).apply()

    /** R120: метка последнего автопереключения ТФ Блока 1 (гистерезис). */
    var scannerTfB1AutoPickMs: Long
        get() = plain.getLong("scanner_tf_b1_auto_pick_ms", 0L)
        set(v) = plain.edit().putLong("scanner_tf_b1_auto_pick_ms", v).apply()

    /** R120: режим периода авто-сканирования — "MANUAL" (ручная лестница
     *  5с…1ч из карточки сканера) | "AUTO" (автонастройка ПО ЗАПРОСУ БОТА:
     *  горячие окна входа → непрерывный проход, наблюдение → 1 м,
     *  ордера → 3 м, пусто → 15 м; ScannerPeriodAdvisor). */
    var scannerAutoScanPeriodMode: String
        get() = plain.getString("scanner_auto_scan_period_mode", "MANUAL") ?: "MANUAL"
        set(v) = plain.edit().putString("scanner_auto_scan_period_mode",
            if (v.uppercase() == "AUTO") "AUTO" else "MANUAL").apply()

    /** R76: JSON со статистикой эффективности по таймфреймам (ScannerTfStats). */
    var scannerTfStatsJson: String
        get() = plain.getString("scanner_tf_stats_json", "") ?: ""
        set(v) = plain.edit().putString("scanner_tf_stats_json", v).apply()

    /** R76: метка последнего автопереключения ТФ (гистерезис, анти-метель). */
    var scannerTfAutoPickMs: Long
        get() = plain.getLong("scanner_tf_auto_pick_ms", 0L)
        set(v) = plain.edit().putLong("scanner_tf_auto_pick_ms", v).apply()

    /** R76: ТФ, выбранный автоматикой сейчас (для UI; валиден при AUTO). */
    var scannerTfAutoCurrent: Int
        get() = plain.getInt("scanner_tf_auto_current", 15)
        set(v) = plain.edit().putInt("scanner_tf_auto_current", v).apply()

    /** R76: максимум одновременных позиций Блока 1 (§8.2 дефолт 3; 1–8). */
    var scannerB1MaxPositions: Int
        get() = plain.getInt("scanner_b1_max_positions", 3)
        set(v) = plain.edit().putInt("scanner_b1_max_positions", v.coerceIn(1, 8)).apply()

    /** R76: максимум одновременных позиций Блока 2 (§8.2 дефолт 5; 1–10). */
    var scannerB2MaxPositions: Int
        get() = plain.getInt("scanner_b2_max_positions", 5)
        set(v) = plain.edit().putInt("scanner_b2_max_positions", v.coerceIn(1, 10)).apply()

    // ---- R86: Блок 3 «Разворотный скальпер» (ТЗ §2.6–§2.7, §8.2) ----

    // R287: scannerB3AutoEnabled УПРАЗДНЁН — допуск Б3 = routerB3Mode
    // (TRADE/OBSERVE), единый стоп-кран на вкладке Блока 3; читатели переведены

    /** R98 (Ж-1): снятие лимита входа Блока 3 без фила, минут (30–240, дефолт 120).
     *  У Блока 1 остаётся 30 мин (§6.5); дедлайн Б3 = min(эта настройка, тайм-стоп). */
    var scannerB3EntryExpiryMin: Int
        get() = plain.getInt("scanner_b3_entry_expiry_min", 120)
        set(v) = plain.edit().putInt("scanner_b3_entry_expiry_min",
            v.coerceIn(30, 240)).apply()

    /** R98 (В-1): множитель тайм-стопа Блока 3 (1.0–3.0, дефолт 1.5):
     *  дедлайн = min(множитель × ожидаемая отработка, 6 ч). */
    var scannerB3TimeStopMult: Double
        get() = java.lang.Double.longBitsToDouble(
            plain.getLong("scanner_b3_ts_mult",
                java.lang.Double.doubleToLongBits(1.5)))
        set(v) = plain.edit().putLong("scanner_b3_ts_mult",
            java.lang.Double.doubleToLongBits(v.coerceIn(1.0, 3.0))).apply()

    /** R98 (В-1): порог «плоскости» тайм-стопа Блока 3, в R (0.2–0.5, дефолт 0.3):
     *  |pnl| < порога к дедлайну → выход; pnl > +порога без TP1 → стоп к безубытку. */
    var scannerB3TimeStopFlatR: Double
        get() = java.lang.Double.longBitsToDouble(
            plain.getLong("scanner_b3_ts_flat_r",
                java.lang.Double.doubleToLongBits(0.3)))
        set(v) = plain.edit().putLong("scanner_b3_ts_flat_r",
            java.lang.Double.doubleToLongBits(v.coerceIn(0.2, 0.5))).apply()

    /** R98 (В-1): однократное продление тайм-стопа Блока 3 — множитель от
     *  ожидаемой отработки: 0.0 = выкл, 0.5 или 1.0 (дефолт 0.5). */
    var scannerB3TimeStopExtMult: Double
        get() = java.lang.Double.longBitsToDouble(
            plain.getLong("scanner_b3_ts_ext",
                java.lang.Double.doubleToLongBits(0.5)))
        set(v) = plain.edit().putLong("scanner_b3_ts_ext",
            java.lang.Double.doubleToLongBits(when {
                v < 0.25 -> 0.0; v < 0.75 -> 0.5; else -> 1.0 })).apply()

    /** Риск на сделку Блока 3, % капитала блока (ТЗ §2.6: 0.5–1.0, дефолт 0.75). */
    var scannerB3RiskPct: Double
        get() = java.lang.Double.longBitsToDouble(
            plain.getLong("scanner_b3_risk_pct",
                java.lang.Double.doubleToLongBits(0.75)))
        set(v) = plain.edit().putLong("scanner_b3_risk_pct",
            java.lang.Double.doubleToLongBits(v.coerceIn(0.5, 1.0))).apply()

    /** Доля капитала Блока 3, % от выделенного на сканер (ТЗ: дефолт 20%).
     *  R93: собственная независимая доля блока, диапазон 0–100. */
    var scannerB3CapitalSharePct: Double
        get() = java.lang.Double.longBitsToDouble(
            plain.getLong("scanner_b3_share",
                java.lang.Double.doubleToLongBits(20.0)))
        set(v) = plain.edit().putLong("scanner_b3_share",
            java.lang.Double.doubleToLongBits(v.coerceIn(0.0, 100.0))).apply()

    /** R86: максимум одновременных позиций Блока 3 (ТЗ §8.2 дефолт 2; 1–6). */
    var scannerB3MaxPositions: Int
        get() = plain.getInt("scanner_b3_max_positions", 2)
        set(v) = plain.edit().putInt("scanner_b3_max_positions", v.coerceIn(1, 6)).apply()

    /** R86: метки последних эмиссий сетапов Б3 (лимиты R1 1/4ч, R2 1/2ч; JSON "R1|SYM"→ms). */
    var scannerB3RateJson: String
        get() = plain.getString("scanner_b3_rate_json", "") ?: ""
        set(v) = plain.edit().putString("scanner_b3_rate_json", v).apply()

    /** R86: кэш legStats Блока 3 (TTL 6ч; JSON "SYM|TF"→{hold,range,at}, ScannerTfStats.leg*). */
    var scannerLegStatsJson: String
        get() = plain.getString("scanner_legstats_json", "") ?: ""
        set(v) = plain.edit().putString("scanner_legstats_json", v).apply()

    // ---- Автообновление приложения (R209) ----

    /** Автопроверка обновлений при запуске и каждый час внутри сессии (троттл 1 ч, R243; дефолт вкл). */
    var updateAutoCheck: Boolean
        get() = plain.getBoolean("update_auto_check", true)
        set(v) = plain.edit().putBoolean("update_auto_check", v).apply()

    /** Метка последней проверки манифеста версии. */
    var updateLastCheckMs: Long
        get() = plain.getLong("update_last_check_ms", 0L)
        set(v) = plain.edit().putLong("update_last_check_ms", v).apply()

    /** versionCode, чей баннер пользователь скрыл (до следующей версии). */
    var updateDismissedCode: Int
        get() = plain.getInt("update_dismissed_code", 0)
        set(v) = plain.edit().putInt("update_dismissed_code", v).apply()

    /** R243: автоскачивание найденного обновления без тапа (дефолт вкл). */
    var updateAutoDownload: Boolean
        get() = plain.getBoolean("update_auto_download", true)
        set(v) = plain.edit().putBoolean("update_auto_download", v).apply()

    /** R243: автозапуск системного установщика после скачивания, один раз на
     *  versionCode (дефолт вкл). Финальное подтверждение — системный диалог ОС. */
    var updateAutoInstall: Boolean
        get() = plain.getBoolean("update_auto_install", true)
        set(v) = plain.edit().putBoolean("update_auto_install", v).apply()

    /** R243: versionCode, для которого установщик уже запускался автоматически. */
    var updateAutoInstalledCode: Int
        get() = plain.getInt("update_auto_installed_code", 0)
        set(v) = plain.edit().putInt("update_auto_installed_code", v).apply()

    // R364: «ОБЩИЙ КОТЁЛ ТАЯНИЯ» R244 упразднён — ножницы/таяние удалены из
    // ядра IHG-2 целиком; аксессоры и ключи котла сняты безвозвратно.

    /** URL манифеста версии (канал обновлений). Смена — только осознанно:
     *  чужой манифест не пройдёт ни по SHA-256, ни по подписи APK у системы.
     *  vc339: первичный канал — vomirek.com; GitHub остаётся резервом
     *  (перебор зеркал в UpdateChecker.fetchManifest). */
    var updateManifestUrl: String
        get() = plain.getString("update_manifest_url",
            "https://vomirek.com/cryptobot/version.json")
            ?: "https://vomirek.com/cryptobot/version.json"
        set(v) = plain.edit().putString("update_manifest_url", v).apply()

    // ---- R210 (7.5.0): собственный сканер-поставщик Блока 2 ----
    /** LEGACY (R385): петля B2SignalProvider изъята в capsule/B2Capsule;
     *  ключи b2_provider_* осиротели, оставлены для чистой миграции. */
    var b2ProviderEnabled: Boolean
        get() = plain.getBoolean("b2_provider_enabled", true)
        set(v) = plain.edit().putBoolean("b2_provider_enabled", v).apply()

    /** Период проходов поставщика Б2, секунды (30–300, дефолт 60). */
    var b2ProviderIntervalSec: Int
        get() = plain.getInt("b2_provider_interval_sec", 60)
        set(v) = plain.edit().putInt("b2_provider_interval_sec", v).apply()

    /** Одноразовая миграция 239: сброс отравленной статистики Б2 выполнен. */
    var b2StatsReset239Done: Boolean
        get() = plain.getBoolean("b2_stats_reset_239_done", false)
        set(v) = plain.edit().putBoolean("b2_stats_reset_239_done", v).apply()

    // ── R220-Э4: облачный аналитик (опционально, fail-closed; по умолчанию
    // ВЫКЛЮЧЕН и endpoint пуст → ноль сетевых вызовов) ──
    // R301: облачная петля Криптогуру, uplink НЕВИДИМКИ и облачный аналитик
    // ликвидированы вместе с теневым контуром — ключи удалены безвозвратно.


    // ── R226 «АЦТА-ДИРИЖЁР»: настройка и состояние мета-контура ──
    // По умолчанию ВКЛЮЧЕН в симуляции («под ключ» — после установки работает
    // сразу); live — только осознанным переключателем в шапке карточки.
    var brainEnabled: Boolean
        get() = plain.getBoolean("brain_enabled", true)
        set(v) = plain.edit().putBoolean("brain_enabled", v).apply()

    var brainLive: Boolean
        get() = plain.getBoolean("brain_live", false)
        set(v) = plain.edit().putBoolean("brain_live", v).apply()

    // R276: ТЗ «не более трёх монет»; дефолт 2, потолок 3
    var brainSlots: Int
        get() = plain.getInt("brain_slots", 2)
        set(v) = plain.edit().putInt("brain_slots", v).apply()

    var brainKazna: Double
        get() = java.lang.Double.longBitsToDouble(plain.getLong("brain_kazna", 0L))
        set(v) = plain.edit().putLong("brain_kazna", java.lang.Double.doubleToLongBits(v)).apply()

    var brainKaznaDayKey: String
        get() = plain.getString("brain_kazna_day_key", "") ?: ""
        set(v) = plain.edit().putString("brain_kazna_day_key", v).apply()

    var brainKaznaDayPnl: Double
        get() = java.lang.Double.longBitsToDouble(plain.getLong("brain_kazna_day_pnl", 0L))
        set(v) = plain.edit().putLong("brain_kazna_day_pnl", java.lang.Double.doubleToLongBits(v)).apply()

    var brainRiskMul: Double
        get() = java.lang.Double.longBitsToDouble(
            plain.getLong("brain_risk_mul", java.lang.Double.doubleToLongBits(1.0)))
        set(v) = plain.edit().putLong("brain_risk_mul", java.lang.Double.doubleToLongBits(v)).apply()

    var brainConsecLosses: Int
        get() = plain.getInt("brain_consec_losses", 0)
        set(v) = plain.edit().putInt("brain_consec_losses", v).apply()

    // R276: тормоз серии убытков (1→×0.75, 2→×0.5, 3→пауза 60 мин, 5→пауза до 00:00 UTC)
    var brainPauseUntil: Long
        get() = plain.getLong("brain_pause_until", 0L)
        set(v) = plain.edit().putLong("brain_pause_until", v).apply()

    var brainCyclesTotal: Int
        get() = plain.getInt("brain_cycles_total", 0)
        set(v) = plain.edit().putInt("brain_cycles_total", v).apply()

    var brainCyclesWon: Int
        get() = plain.getInt("brain_cycles_won", 0)
        set(v) = plain.edit().putInt("brain_cycles_won", v).apply()

    var brainWasRunning: Boolean
        get() = plain.getBoolean("brain_was_running", false)
        set(v) = plain.edit().putBoolean("brain_was_running", v).apply()

    var brainEpisodesJson: String
        get() = plain.getString("brain_episodes", "[]") ?: "[]"
        set(v) = plain.edit().putString("brain_episodes", v).apply()

    /** R276: автозапуск мозга с приложением — контур поднимается вместе
     *  с TradingService; одновременно в работе не более трёх монет (ТЗ). */
    var brainAutostart: Boolean
        get() = plain.getBoolean("brain_autostart", true)
        set(v) = plain.edit().putBoolean("brain_autostart", v).apply()

    // R276: ЩИТ — окно 20 кампаний: WR<35% и сумма<0 → риск 0.5% + порог сканера 2.0
    var brainShieldOn: Boolean
        get() = plain.getBoolean("brain_shield_on", false)
        set(v) = plain.edit().putBoolean("brain_shield_on", v).apply()

    var brainStatsResetAtMs: Long
        get() = plain.getLong("brain_stats_reset_at", 0L)
        private set(v) = plain.edit().putLong("brain_stats_reset_at", v).apply()

    /**
     * Обнуляет только внутренние результаты и обучение мозга. Не трогает конфиги,
     * снимки кампаний, brainWasRunning, позиции, ордера и биржевой баланс.
     */
    fun resetActaBrainStatistics() {
        val dayKey = (System.currentTimeMillis() / 86_400_000L).toString()
        plain.edit()
            .putLong("brain_kazna", java.lang.Double.doubleToLongBits(0.0))
            .putString("brain_kazna_day_key", dayKey)
            .putLong("brain_kazna_day_pnl", java.lang.Double.doubleToLongBits(0.0))
            .putLong("brain_risk_mul", java.lang.Double.doubleToLongBits(1.0))
            .putInt("brain_consec_losses", 0)
            .putLong("brain_pause_until", 0L)
            .putInt("brain_cycles_total", 0)
            .putInt("brain_cycles_won", 0)
            .putString("brain_episodes", "[]")
            .putBoolean("brain_shield_on", false)
            .putLong("brain_stats_reset_at", System.currentTimeMillis())
            .putInt("brain_stats_architecture", 1)
            .apply()
    }

    /** Одноразовая миграция результатов на полный ledger; идемпотентна после перезапуска. */
    fun migrateActaBrainStatisticsIfNeeded(): Boolean {
        if (plain.getInt("brain_stats_architecture", 0) >= 1) return false
        resetActaBrainStatistics()
        return true
    }

    // R276: зачистка ключей снятых модулей (антиспираль R229/R263, ЗЕРКАЛО R246, ОРАКУЛ R248/R251)
    fun clearBrainLegacyKeys() {
        plain.edit()
            .remove("brain_cooldown_until")
            .remove("brain_mirror_on")
            .remove("brain_oracle_on")
            .remove("brain_vetoes")
            .remove("brain_ev_gate_pause_until")
            .apply()
        // перезапись реестра без dirOverride (R276: поле снято из ActaConfig)
        saveActaBots(loadActaBots())
    }

    /**
     * R422 «ПЕРЕНОС КОНФИГОВ»: импорт ключей plain-хранилища (миграция
     * телефон→сервер). Пишет только поддерживаемые типы; blocklist отсекает
     * секреты/среду/LIVE-рубильники (задаёт вызывающий). Возвращает число
     * записанных ключей. Одна транзакция commit — атомарный flush JsonKvStore.
     */
    fun importPlain(entries: Map<String, Any?>, blocklist: Set<String>): Int {
        val e = plain.edit()
        var n = 0
        for ((k, v) in entries) {
            if (k in blocklist) continue
            when (v) {
                is String -> e.putString(k, v)
                is Boolean -> e.putBoolean(k, v)
                is Int -> e.putInt(k, v)
                is Long -> e.putLong(k, v)
                is Float -> e.putFloat(k, v)
                is Double -> e.putFloat(k, v.toFloat())
                is Set<*> -> @Suppress("UNCHECKED_CAST") e.putStringSet(k, v as Set<String>)
                null -> e.putString(k, null)
                else -> continue
            }
            n++
        }
        e.commit()
        return n
    }
}
