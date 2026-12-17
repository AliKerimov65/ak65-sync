package com.cryptobot.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.cryptobot.app.bybit.BybitApi
import com.cryptobot.app.bybit.BybitEnv
import com.cryptobot.app.bybit.ErrorClassifier
import com.cryptobot.app.data.Prefs
import com.cryptobot.app.data.PrefsAndroid
import com.cryptobot.app.engine.ActaBotManager
import com.cryptobot.app.engine.BotsPerfSummary
import com.cryptobot.app.engine.Ihg3Manager
import com.cryptobot.app.remote.RemotePanel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.material3.LinearProgressIndicator
import com.cryptobot.app.updates.UpdateBus
import com.cryptobot.app.updates.UpdateChecker
import com.cryptobot.app.updates.UpdateController
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val Green = Color(0xFF3FB950)
private val Red = Color(0xFFF85149)
private val Orange = Color(0xFFD29922)
private val Blue = Color(0xFF58A6FF)
private val Muted = Color(0xFF8B949E)

/** Dead-zone у нуля: |v| < 0.005 показываем как 0.00, чтобы не выводить «-0.00» из-за погрешностей float. */
private fun dz(v: Double): Double = if (kotlin.math.abs(v) < 0.005) 0.0 else v

private fun fmt(v: Double, d: Int = 2) = java.util.Locale.US.let { String.format(it, "%.${d}f", dz(v)) }

private fun fmtTime(ts: Long): String =
    if (ts <= 0) "—" else SimpleDateFormat("HH:mm:ss dd.MM", Locale.getDefault()).format(Date(ts))

/** R384: человекочитаемый объём трафика (Б → КБ → МБ → ГБ). */
private fun fmtBytes(v: Long): String = when {
    v < 1024L -> "$v Б"
    v < 1024L * 1024 -> String.format(Locale.US, "%.1f КБ", v / 1024.0)
    v < 1024L * 1024 * 1024 -> String.format(Locale.US, "%.2f МБ", v / 1048576.0)
    else -> String.format(Locale.US, "%.2f ГБ", v / 1073741824.0)
}

@Composable
fun CardBlock(title: String, content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(Modifier.padding(14.dp)) {
            Text(title, fontWeight = FontWeight.Bold, color = Blue)
            Spacer(Modifier.height(8.dp))
            content()
        }
    }
}

/**
 * R135 (запрос пользователя): карточка-аккордеон — основные разделы экранов
 * сворачиваются/разворачиваются по тапу на заголовок. Шапка результативности
 * остаётся обычной [CardBlock] (всегда открыта).
 * R389: [persistKey] — состояние запоминается в Prefs («acc_<key>») и
 * переживает навигацию и перезапуск приложения; null — как раньше (remember).
 */
@Composable
fun AccordionCardBlock(title: String, expandedInit: Boolean = false,
                       persistKey: String? = null,
                       content: @Composable () -> Unit) {
    val context = LocalContext.current
    val accPrefs = remember(persistKey) { if (persistKey != null) PrefsAndroid.from(context) else null }
    var expanded by remember(persistKey) {
        mutableStateOf(accPrefs?.accordionExpanded(persistKey!!, expandedInit) ?: expandedInit)
    }
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(Modifier.fillMaxWidth().clickable {
                expanded = !expanded
                if (persistKey != null) accPrefs?.setAccordionExpanded(persistKey, expanded)
            },
                verticalAlignment = Alignment.CenterVertically) {
                Text(title, fontWeight = FontWeight.Bold, color = Blue,
                    modifier = Modifier.weight(1f))
                Text(if (expanded) "▾ свернуть" else "▸ развернуть",
                    color = Blue, style = MaterialTheme.typography.bodySmall)
            }
            if (expanded) {
                Spacer(Modifier.height(8.dp))
                content()
            }
        }
    }
}

// ============================== ДАШБОРД ==============================

/**
 * R75: Главная переработана после удаления старого торгового движка v1–v3
 * (TradingEngine: стратегии GRID/DCA/CYCLICAL/TREND_MOMENTUM, старый
 * риск-менеджер, журнал). Движок торговал тем же аккаунтом параллельно с
 * каноническими ботами и мешал им — удалён полностью вместе со вкладкой
 * «Сигнал» (RSI-бот v2). Теперь здесь — честная сводка: сервис, боты по
 * актуальным ТЗ (IHG, АЦТА, сканер AlgoTrading — три блока, R86), комиссии.
 */
@Composable
fun DashboardScreen() {
    val gridManager = remember { Ihg3Manager.get() }
    val actaManager = remember { ActaBotManager.get() }
    val gridBots by gridManager.bots.collectAsState()
    val actaBots by actaManager.bots.collectAsState()
    val remoteStatus by RemotePanel.status.collectAsState()
    val remoteConnection by RemotePanel.connection.collectAsState()
    val dashboardScope = rememberCoroutineScope()
    val tick by produceState(0) {
        while (true) { kotlinx.coroutines.delay(3000); value = value + 1 }
    }
    @Suppress("UNUSED_EXPRESSION") tick

    val ihgRunning = gridBots.count { gridManager.statesOf(it.id)?.value?.running == true }
    val actaRunning = actaBots.count { actaManager.statesOf(it.id)?.value?.status == "RUNNING" }
    val botsFees by produceState<Double?>(null, gridBots, actaBots) {
        val flows: List<kotlinx.coroutines.flow.Flow<Double>> =
            gridBots.mapNotNull { gridManager.statesOf(it.id) }.map { f -> f.map { it.feesPaid } } +
            actaBots.mapNotNull { actaManager.statesOf(it.id) }.map { f -> f.map { it.feesTotal } }
        if (flows.isNotEmpty()) {
            kotlinx.coroutines.flow.combine(flows) { it.sum() }.collect { value = it }
        } else value = null
    }
    val ihgStates by produceState<List<com.cryptobot.app.engine.Ihg3State>>(emptyList(), gridBots) {
        val flows = gridBots.mapNotNull { cfg -> gridManager.statesOf(cfg.id) }
        if (flows.isNotEmpty()) {
            kotlinx.coroutines.flow.combine(flows) { it.toList() }.collect { value = it }
        } else value = emptyList()
    }
    val actaStates by produceState<List<com.cryptobot.app.data.ActaState>>(emptyList(), actaBots) {
        val flows = actaBots.mapNotNull { cfg -> actaManager.statesOf(cfg.id) }
        if (flows.isNotEmpty()) {
            kotlinx.coroutines.flow.combine(flows) { it.toList() }.collect { value = it }
        } else value = emptyList()
    }

    val capsuleRows = listOf("b1", "b2", "b3", "b4").map {
        remoteStatus?.contours?.get(it) ?: org.json.JSONObject()
    }
    val activePositions = capsuleRows.sumOf { it.optInt("positions") }
    val algoBlock = remember(remoteStatus) {
        val day = (remoteStatus?.nowMs ?: 0L) / 86_400_000L
        fun winsToday(c: org.json.JSONObject): Int {
            val hist = c.optJSONObject("cum")?.optJSONArray("hist") ?: return 0
            var n = 0
            for (i in 0 until hist.length()) {
                val h = hist.optJSONArray(i) ?: continue
                if (h.optLong(0) / 86_400_000L == day && h.optDouble(1) > 0.0) n++
            }
            return n
        }
        BotsPerfSummary.BlockRow(
            key = "scanner", title = "AlgoTrading", subtitle = "капсулы Б1–Б4 · VPS",
            running = capsuleRows.any { it.optBoolean("enabled") }, sources = capsuleRows.size,
            todayDeals = capsuleRows.sumOf { it.optInt("closedToday") },
            todayWins = capsuleRows.sumOf { winsToday(it) },
            todayPnl = capsuleRows.sumOf { it.optDouble("todayNet") },
            totalDeals = capsuleRows.sumOf { it.optJSONObject("cum")?.optInt("closed") ?: 0 },
            totalWins = capsuleRows.sumOf { it.optJSONObject("cum")?.optInt("wins") ?: 0 },
            totalPnl = capsuleRows.sumOf { it.optJSONObject("cum")?.optDouble("net") ?: 0.0 },
        )
    }
    val perfBlocks = remember(ihgStates, actaStates, algoBlock, tick) {
        listOf(algoBlock, BotsPerfSummary.ihgBlock(ihgStates, System.currentTimeMillis()),
            BotsPerfSummary.actaBlock(actaStates, System.currentTimeMillis()))
    }

    LazyColumn(Modifier.fillMaxSize().padding(vertical = 8.dp)) {
        item {
            CardBlock("Серверный торговый контур") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(if (remoteConnection.online) "● VPS НА СВЯЗИ" else "○ НЕТ СВЯЗИ С VPS",
                        color = if (remoteConnection.online) Green else Orange, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.weight(1f))
                    Text("MAINNET · SIM", color = Blue, fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.height(6.dp))
                Text("IHG, АЦТА и капсулы Б1–Б4 исполняются только на VPS. Телефон показывает " +
                    "серверные снимки и отправляет команды; закрытие приложения торговлю не останавливает.",
                    color = Muted, style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(onClick = { dashboardScope.launch { RemotePanel.refreshNow() } },
                        colors = ButtonDefaults.buttonColors(containerColor = Green)) { Text("Обновить") }
                    OutlinedButton(onClick = { RemotePanel.setPolling(!remoteConnection.polling) }) {
                        Text(if (remoteConnection.polling) "Пауза опроса" else "Возобновить опрос")
                    }
                }
                if (!remoteConnection.polling) {
                    Text("Автоопрос приостановлен. Серверный движок продолжает работать.",
                        color = Orange, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        item {
            CardBlock("Боты на VPS") {
                InfoRow("IHG (вкладка «Боты»)",
                    if (gridBots.isEmpty()) "нет ботов" else "${gridBots.size} бот(а) · работают $ihgRunning")
                InfoRow("АЦТА (вкладка «АЦТА»)",
                    if (actaBots.isEmpty()) "нет ботов" else "${actaBots.size} бот(а) · работают $actaRunning")
                InfoRow("AlgoTrading — открытые позиции", "$activePositions")
                InfoRow("Сканирование рынка", "серверные капсулы Б1–Б4 и сканер IHG")
                InfoRow("Комиссии ботов (накопл.)", botsFees?.let { "−${fmt(it)} USDT" } ?: "—", Muted)
            }
        }
        item {
            val trafficRows = remoteStatus?.traffic ?: emptyList()
            CardBlock("📡 Сетевой трафик VPS") {
                if (remoteStatus == null) {
                    Text("Ожидание снимка сервера…", color = Muted,
                        style = MaterialTheme.typography.bodySmall)
                } else if (trafficRows.isEmpty()) {
                    Text("Сервер пока не передал замеры трафика.", color = Muted,
                        style = MaterialTheme.typography.bodySmall)
                } else {
                    val totalDown = trafficRows.sumOf { it.downBytes }
                    val totalUp = trafficRows.sumOf { it.upBytes }
                    val totalCalls = trafficRows.sumOf { it.calls }
                    val totalAll = totalDown + totalUp
                    Text("Снимок ${fmtTime(remoteStatus!!.nowMs)}: ↓ ${fmtBytes(totalDown)} · " +
                        "↑ ${fmtBytes(totalUp)} · вызовов $totalCalls",
                        fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(4.dp))
                    trafficRows.forEach { r ->
                        val callsLabel = if (r.id == com.cryptobot.app.data.TrafficMeter.WS) "фреймов" else "вызовов"
                        Row {
                            Text(r.label, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                            Text("↓ ${fmtBytes(r.downBytes)} · ↑ ${fmtBytes(r.upBytes)}",
                                style = MaterialTheme.typography.bodySmall)
                        }
                        Row {
                            Text("${r.calls} $callsLabel" +
                                (if (r.lastAtMs > 0) " · последний ${fmtTime(r.lastAtMs)}" else ""),
                                Modifier.weight(1f), color = Muted, style = MaterialTheme.typography.labelSmall)
                            val share = if (totalAll > 0) r.totalBytes * 100.0 / totalAll else 0.0
                            Text(fmt(share, 1) + "%", color = Blue, fontWeight = FontWeight.Bold,
                                style = MaterialTheme.typography.labelSmall)
                        }
                        Spacer(Modifier.height(3.dp))
                    }
                    Text("Это серверные накопители, а не трафик телефона. Объёмы — распакованные " +
                        "ответы; проводной трафик обычно меньше.", color = Muted,
                        style = MaterialTheme.typography.labelSmall)
                }
            }
        }
        item {
            CardBlock("📒 Серверные журналы капсул") {
                Text("Последние записи из снимка VPS. Полные доступные журналы и рубильники — AlgoTrading.",
                    color = Muted, style = MaterialTheme.typography.labelSmall)
                Spacer(Modifier.height(4.dp))
                listOf("b1" to "Б1 «Снайпер»", "b2" to "Б2 «Скальпер»",
                    "b3" to "Б3 «Разворот»", "b4" to "Б4 «Лимитник»").forEach { (id, name) ->
                    val lines = remoteStatus?.contours?.get(id)?.optJSONArray("journal")?.let { a ->
                        (0 until a.length()).map { a.optString(it) }
                    }?.takeLast(3) ?: emptyList()
                    Text(name, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall)
                    if (lines.isEmpty()) Text("— записей пока нет —", color = Muted,
                        style = MaterialTheme.typography.labelSmall)
                    else lines.forEach { line ->
                        Text(line, fontFamily = FontFamily.Monospace,
                            color = when {
                                "СТОП" in line || "СНЯТИЕ" in line || "❌" in line -> Red
                                "TP" in line || "ТРАЛ" in line || "✅" in line -> Green
                                "ВХОД" in line || "ЗАЯВКА" in line -> Blue
                                else -> Muted
                            }, style = MaterialTheme.typography.labelSmall)
                    }
                    Spacer(Modifier.height(4.dp))
                }
            }
        }
        item { BotsPerfCard(perfBlocks) }
        item {
            CardBlock("Управление") {
                Text("AlgoTrading — серверные капсулы Б1–Б4: состояние, результативность, рубильники и журналы.",
                    style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(4.dp))
                Text("«Боты» — IHG-3 на VPS: создание и настройка монет, старт/стоп, сканер, риск и корзины.",
                    style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(4.dp))
                Text("«АЦТА» — серверные циклы и дирижёр: состав ботов, режимы, позиции и журнал решений.",
                    style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(4.dp))
                Text("«Bybit» — отдельный read-only просмотр аккаунта; ключи на VPS не передаются.",
                    style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String, valueColor: Color = MaterialTheme.colorScheme.onSurface) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Text(label, color = Muted)
        Spacer(Modifier.weight(1f))
        Text(value, color = valueColor, fontWeight = FontWeight.Medium)
    }
}


// ============================== НАСТРОЙКИ ==============================

@Composable
fun SettingsScreen() {
    val context = LocalContext.current
    val prefs = remember { PrefsAndroid.from(context) }

    var apiKey by remember { mutableStateOf(prefs.apiKey) }
    // P0-7: сохранённый секрет НЕ подгружаем в state (не светим его даже в памяти UI):
    // пустое поле = «оставить сохранённый», ввод = замена.
    var apiSecret by remember { mutableStateOf("") }
    var hasSavedSecret by remember { mutableStateOf(prefs.apiSecret.isNotBlank()) }
    var secretVisible by remember { mutableStateOf(false) }
    var env by remember { mutableStateOf(prefs.environment) }
    var envSuggest by remember { mutableStateOf<BybitEnv?>(null) }
    var saved by remember { mutableStateOf(false) }
    var keyCheckResult by remember { mutableStateOf<String?>(null) }
    var keyCheckOk by remember { mutableStateOf(false) }
    var keyChecking by remember { mutableStateOf(false) }
    var panelToken by remember { mutableStateOf("") }
    var panelTokenVisible by remember { mutableStateOf(false) }
    var hasPanelToken by remember { mutableStateOf(prefs.panelToken.isNotBlank()) }
    val settingsScope = rememberCoroutineScope()

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 8.dp)) {
        CardBlock("Серверный движок · пульт A65") {
            val connection by RemotePanel.connection.collectAsState()
            Text("https://a65.aniigb.ru · токен хранится в зашифрованном secure_prefs. " +
                "Телефонные торговые циклы выключены; экраны получают снимки VPS каждые 5 секунд.",
                color = Muted, style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(6.dp))
            OutlinedTextField(
                value = panelToken,
                onValueChange = { panelToken = it.filter { c -> !c.isWhitespace() } },
                label = { Text("Токен пульта") },
                placeholder = { if (hasPanelToken) Text("•••••••• сохранён", color = Muted) },
                visualTransformation = if (panelTokenVisible) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = { TextButton(onClick = { panelTokenVisible = !panelTokenVisible }) {
                    Text(if (panelTokenVisible) "Скрыть" else "Показать")
                } },
                modifier = Modifier.fillMaxWidth(), singleLine = true)
            Spacer(Modifier.height(6.dp))
            Button(onClick = {
                if (panelToken.isNotBlank()) {
                    prefs.panelToken = panelToken.trim()
                    panelToken = ""
                    hasPanelToken = true
                }
                RemotePanel.reconfigure()
            }, enabled = panelToken.isNotBlank() || hasPanelToken, modifier = Modifier.fillMaxWidth()) {
                Text(if (hasPanelToken && panelToken.isBlank()) "Проверить подключение" else "Сохранить и подключить")
            }
            Spacer(Modifier.height(4.dp))
            Text(if (connection.online) "● Сервер на связи · uptime ${connection.uptimeSec / 60} мин"
                else "○ Нет связи" + (if (connection.error.isNotBlank()) " · ${connection.error}" else ""),
                color = if (connection.online) Green else Orange, style = MaterialTheme.typography.bodySmall)
        }
        CardBlock("API-ключи Bybit · только просмотр аккаунта") {
            OutlinedTextField(
                apiKey.filter { !it.isWhitespace() }.also { if (it != apiKey) apiKey = it },
                { apiKey = it.filter { c -> !c.isWhitespace() }; keyCheckOk = false },
                label = { Text("API Key") },
                supportingText = { Text("символов: ${apiKey.length}") },
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    keyboardType = androidx.compose.ui.text.input.KeyboardType.Password
                ),
                modifier = Modifier.fillMaxWidth(), singleLine = true)
            Spacer(Modifier.height(6.dp))
            OutlinedTextField(
                apiSecret.filter { !it.isWhitespace() }.also { if (it != apiSecret) apiSecret = it },
                { apiSecret = it.filter { c -> !c.isWhitespace() }; keyCheckOk = false },
                label = { Text("API Secret") },
                placeholder = { if (hasSavedSecret) Text("•••••••• сохранён", color = Muted) },
                supportingText = {
                    Text(if (hasSavedSecret) "Секрет сохранён на устройстве — введите новый, только если меняете ключ"
                         else "Секрет не сохранён")
                },
                // P0-7: реальное маскирование ввода (keyboardType.Password менял только клавиатуру)
                visualTransformation = if (secretVisible) VisualTransformation.None
                    else PasswordVisualTransformation(),
                trailingIcon = {
                    TextButton(onClick = { secretVisible = !secretVisible }) {
                        Text(if (secretVisible) "Скрыть" else "Показать",
                            style = MaterialTheme.typography.bodySmall)
                    }
                },
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    keyboardType = androidx.compose.ui.text.input.KeyboardType.Password
                ),
                modifier = Modifier.fillMaxWidth(), singleLine = true)
            Spacer(Modifier.height(6.dp))
            Text("Ключ нужен только вкладке Bybit и зеркалу портфеля. Рекомендуется право «только чтение», без торговли и вывода. На VPS ключи не отправляются.",
                color = Muted, style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = {
                    // Сохраняем введённые ключи и проверяем их на бирже.
                    // Пустое поле секрета = используем уже сохранённый (ввод = замена).
                    prefs.apiKey = apiKey.trim()
                    val secretEff = apiSecret.trim().ifBlank { prefs.apiSecret }
                    if (apiSecret.isNotBlank()) { prefs.apiSecret = apiSecret.trim(); hasSavedSecret = true }
                    prefs.environment = env
                    keyChecking = true; keyCheckResult = null; envSuggest = null
                    settingsScope.launch {
                        // Диагностика по каждой из трёх сред: сначала публичный пинг
                        // (без подписи) — отличает «сеть блокирует» от «ключ отклонён»,
                        // затем подписанный запрос проверки ключа.
                        val order = listOf(env) + BybitEnv.entries.filter { it != env }
                        val report = StringBuilder()
                        var okEnv: BybitEnv? = null
                        var okMsg = ""
                        for (e in order) {
                            val api = com.cryptobot.app.bybit.BybitApi(
                                apiKey.trim(), secretEff, e
                            )
                            val ping = runCatching { api.serverTime() }
                            if (ping.isFailure) {
                                val why = com.cryptobot.app.bybit.BybitApi
                                    .explainNetworkError(ping.exceptionOrNull()!!)
                                report.append("✕ ${e.title}: НЕТ СВЯЗИ — $why\n")
                                continue
                            }
                            val r = runCatching { api.checkApiKey() }
                            if (r.isSuccess) {
                                okEnv = e; okMsg = r.getOrThrow()
                                report.append("✓ ${e.title}: связь есть, ключ ДЕЙСТВИТЕЛЕН\n")
                                break
                            } else {
                                val why = com.cryptobot.app.bybit.BybitApi
                                    .explainNetworkError(r.exceptionOrNull()!!)
                                report.append("✕ ${e.title}: связь есть, но запрос ключа не прошёл — $why\n")
                            }
                        }
                        keyChecking = false
                        when {
                            okEnv == env -> {
                                keyCheckOk = true
                                keyCheckResult = okMsg + "\n" + report.toString().trim()
                            }
                            okEnv != null -> {
                                // Ключ валиден, но в ДРУГОЙ среде — предлагаем переключить в 1 тап
                                keyCheckOk = false
                                envSuggest = okEnv
                                keyCheckResult = "Ключ не подходит к среде «${env.title}», " +
                                    "но ДЕЙСТВИТЕЛЕН в среде «${okEnv.title}».\n" + report.toString().trim()
                            }
                            else -> {
                                keyCheckOk = false
                                keyCheckResult = report.toString().trim() +
                                    "\n\nЕсли на всех средах «НЕТ СВЯЗИ» — запросы не доходят до Bybit: " +
                                    "проверьте интернет, отключите антивирус/AdGuard или включите VPN " +
                                    "(в РФ возможна фильтрация доменов биржи провайдером). " +
                                    "Если связь есть, но ключ отклонён — проверьте в кабинете Bybit, " +
                                    "что ключ активен, без белого списка IP, и право чтения аккаунта включено."
                            }
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                enabled = !keyChecking && apiKey.isNotBlank() && (apiSecret.isNotBlank() || hasSavedSecret)
            ) { Text(if (keyChecking) "Проверка (3 среды)…" else "Проверить ключи на Bybit") }
            keyCheckResult?.let {
                Spacer(Modifier.height(6.dp))
                Text((if (keyCheckOk) "✓ " else "") + it,
                    color = if (keyCheckOk) Green else Red,
                    style = MaterialTheme.typography.bodySmall)
            }
            envSuggest?.let { sug ->
                Spacer(Modifier.height(6.dp))
                Button(
                    onClick = {
                        env = sug
                        prefs.environment = sug
                        envSuggest = null
                        keyCheckOk = true
                        keyCheckResult = "Среда переключена на «${sug.title}» — ключ уже проверен и действителен. Нажмите «Сохранить»."
                    },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = Green)
                ) { Text("Переключить на «${sug.title}»") }
            }
        }

        CardBlock("Режим торгового контура") {
            Text("Bybit MAINNET · SIM · движок на VPS", color = Blue,
                fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(4.dp))
            Text("LIVE закрыт до положительной SIM-эпохи и отдельного решения Ali. " +
                "Телефонный LIVE-переключатель упразднён. Настройки ниже относятся только " +
                "к read-only просмотру аккаунта и не передаются на сервер.",
                color = Muted, style = MaterialTheme.typography.bodySmall)
        }

        run {
            Card(Modifier.fillMaxWidth().padding(12.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(Modifier.padding(14.dp)) {
                    Button(
                        onClick = {
                            prefs.apiKey = apiKey.trim()
                            // Пустое поле секрета = оставить сохранённый (ввод = замена)
                            if (apiSecret.isNotBlank()) { prefs.apiSecret = apiSecret.trim(); hasSavedSecret = true }
                            prefs.environment = env
                            // Настройки read-only аккаунта не управляют серверным контуром.
                            prefs.liveTradingEnabled = false
                            saved = true
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Сохранить") }
                    if (saved) {
                        Text("Сохранено.", color = Green)

                    }
                    Spacer(Modifier.height(8.dp))
                    val versionName = remember {
                        runCatching {
                            val pm = context.packageManager
                            val pi = if (android.os.Build.VERSION.SDK_INT >= 33)
                                pm.getPackageInfo(context.packageName, android.content.pm.PackageManager.PackageInfoFlags.of(0))
                            else @Suppress("DEPRECATION") pm.getPackageInfo(context.packageName, 0)
                            pi.versionName
                        }.getOrDefault("?")
                    }
                    Text("CryptoBot v$versionName • Автоматическая торговля сопряжена с риском полной потери средств.",
                        color = Muted, style = MaterialTheme.typography.bodySmall)
                }
            }

        // ── R209: автообновление приложения ──
        CardBlock("🔄 Обновления") {
            val ctl = UpdateBus.controller
            var autoCheck by remember { mutableStateOf(prefs.updateAutoCheck) }
            Text("Установлена версия ${UpdateChecker.currentVersionName()} " +
                "(${UpdateChecker.currentVersionCode()})",
                style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Автопроверка при запуске и каждый час (R243)",
                    Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                Switch(autoCheck, { autoCheck = it; prefs.updateAutoCheck = it })
            }
            var autoDl by remember { mutableStateOf(prefs.updateAutoDownload) }
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Автоскачивание обновления (R243)",
                    Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                Switch(autoDl, { autoDl = it; prefs.updateAutoDownload = it })
            }
            var autoInst by remember { mutableStateOf(prefs.updateAutoInstall) }
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Автозапуск установщика — подтверждение одним тапом в диалоге ОС " +
                    "(полностью без участия Android не позволяет)",
                    Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                Switch(autoInst, { autoInst = it; prefs.updateAutoInstall = it })
            }
            Spacer(Modifier.height(4.dp))
            OutlinedButton(
                onClick = { ctl?.check(settingsScope, manual = true) },
                enabled = ctl?.phase != UpdateController.Phase.CHECKING &&
                    ctl?.phase != UpdateController.Phase.DOWNLOADING) {
                Text(if (ctl?.phase == UpdateController.Phase.CHECKING)
                    "Проверка…" else "Проверить сейчас")
            }
            ctl?.lastCheckText?.let {
                Spacer(Modifier.height(4.dp))
                Text(it, color = Muted, style = MaterialTheme.typography.bodySmall)
            }
            when (ctl?.phase) {
                UpdateController.Phase.AVAILABLE -> {
                    Spacer(Modifier.height(6.dp))
                    Button(onClick = { ctl?.download(settingsScope) }) {
                        Text("Скачать ${ctl?.manifest?.versionName ?: "обновление"}")
                    }
                }
                UpdateController.Phase.DOWNLOADING -> {
                    Spacer(Modifier.height(6.dp))
                    Text("Загрузка: ${ctl?.progress ?: 0}%",
                        color = Muted, style = MaterialTheme.typography.bodySmall)
                    LinearProgressIndicator(
                        progress = { (ctl?.progress ?: 0) / 100f },
                        modifier = Modifier.fillMaxWidth().height(6.dp))
                }
                UpdateController.Phase.READY -> {
                    Spacer(Modifier.height(6.dp))
                    Button(onClick = { ctl?.install() }) {
                        Text("Установить ${ctl?.manifest?.versionName ?: ""}")
                    }
                }
                else -> {}
            }
        }

        CardBlock("📖 Инструкция: экспорт серверных журналов") {
            JournalExportInstruction()
        }

        // ── R147: раздел «Журналы» — персональный журнал каждого бота ──
        CardBlock("📒 Журналы ботов") {
            JournalsSection()
        }
        }
    }
}


// ---------- Серверные журналы в Настройках ----------
@Composable
private fun JournalsSection() {
    val context = LocalContext.current
    val ihg = remember { Ihg3Manager.get() }
    val acta = remember { ActaBotManager.get() }
    val remoteStatus by RemotePanel.status.collectAsState()
    val ihgBots by ihg.bots.collectAsState()
    val botEvents by ihg.botEvents.collectAsState()
    val sharedEvents by ihg.events.collectAsState()
    val actaBots by acta.bots.collectAsState()
    val exportScope = rememberCoroutineScope()
    var allExporting by remember { mutableStateOf(false) }

    Button(onClick = {
        exportScope.launch {
            allExporting = true
            try {
                shareTextWriterAsFile(context, "Снимок_серверных_журналов_CryptoBot") { writer ->
                    writeAllJournalsExport(writer, ihg, acta, remoteStatus)
                }
            } finally { allExporting = false }
        }
    }, enabled = !allExporting && remoteStatus != null, modifier = Modifier.fillMaxWidth()) {
        Text(if (allExporting) "ЭКСПОРТ…" else "📤 ЭКСПОРТ СЕРВЕРНОГО СНИМКА")
    }
    Text("В файл попадают только данные, уже полученные с VPS: журналы IHG и АЦТА, " +
        "циклы АЦТА и журналы капсул Б1–Б4. Локальные архивы телефона не подмешиваются. " +
        "Экспорт не меняет состояние сервера и не прерывает торговлю.",
        color = Muted, style = MaterialTheme.typography.bodySmall)
    Spacer(Modifier.height(8.dp))
    if (ihgBots.isEmpty() && actaBots.isEmpty() && remoteStatus == null) {
        Text("Снимок ещё не получен — проверьте подключение к серверу.",
            color = Muted, style = MaterialTheme.typography.bodySmall)
    }
    ihgBots.forEach { cfg ->
        JournalEntryRow("IHG · " + cfg.symbol, botEvents[cfg.id] ?: emptyList()) {
            ihg.exportBotJournal(cfg.id)
        }
    }
    if (sharedEvents.isNotEmpty()) {
        JournalEntryRow("IHG · Общий", sharedEvents.asReversed()) { ihg.exportJournal() }
    }
    actaBots.forEach { cfg ->
        JournalEntryRow("АЦТА · " + cfg.symbol,
            acta.events.value.filter { it.contains(cfg.symbol + ":") }) {
            acta.exportBotJournal(cfg.id)
        }
    }
    listOf("b1" to "Б1", "b2" to "Б2", "b3" to "Б3", "b4" to "Б4").forEach { (id, label) ->
        val lines = remoteStatus?.contours?.get(id)?.optJSONArray("journal")?.let { a ->
            (0 until a.length()).map { a.optString(it) }
        } ?: emptyList()
        JournalEntryRow("AlgoTrading · $label", lines.asReversed()) {
            lines.joinToString("\n")
        }
    }
}

/** Одна строка журнала: название, счётчик, просмотр (раскрытие), выгрузка в файл. */
@Composable
private fun JournalEntryRow(
    title: String,
    lines: List<String>,
    streamExport: ((java.io.Writer) -> Unit)? = null,
    export: () -> String,
) {
    val context = LocalContext.current
    val exportScope = rememberCoroutineScope()
    var exporting by remember { mutableStateOf(false) }
    var open by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(title + " (" + lines.size + ")", Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold)
        TextButton(onClick = { open = !open }) {
            Text(if (open) "Скрыть" else "Открыть", style = MaterialTheme.typography.bodySmall)
        }
        TextButton(onClick = {
            val base = "Журнал_" + title.map { ch -> if (ch.isLetterOrDigit()) ch else '_' }
                .joinToString("").take(50)
            exportScope.launch {
                exporting = true
                try {
                    if (streamExport != null) shareTextWriterAsFile(context, base, streamExport)
                    else shareTextAsFile(context, base, export)
                } finally {
                    exporting = false
                }
            }
        }, enabled = !exporting) {
            Text(if (exporting) "Экспорт…" else "📤 В файл", style = MaterialTheme.typography.bodySmall)
        }
    }
    if (open) {
        if (lines.isEmpty())
            Text("— записей пока нет —", color = Muted, style = MaterialTheme.typography.bodySmall)
        lines.take(150).forEach { e ->
            Text(e, color = Muted, style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.padding(vertical = 1.dp))
        }
        if (lines.size > 150)
            Text("… показаны последние 150 из " + lines.size + " — полный журнал через «📤 В файл»",
                color = Muted, style = MaterialTheme.typography.labelSmall)
    }
    Spacer(Modifier.height(2.dp))
}


/** Инструкция по выгрузке серверных журналов, уже доступных во viewer. */
@Composable
private fun JournalExportInstruction() {
    val st = MaterialTheme.typography.bodySmall
    Text("ЗАЧЕМ: снимок журналов VPS нужен для разбора решений, сделок, комиссий и отказов " +
        "без доступа к торговым ключам и без остановки движка.", color = Muted, style = st)
    Spacer(Modifier.height(6.dp))
    Text("КАК ВЫГРУЗИТЬ:", fontWeight = FontWeight.Bold, style = st)
    Text("1. Убедитесь, что карточка «Серверный движок · пульт A65» показывает связь.",
        color = Muted, style = st)
    Text("2. Нажмите «Обновить» на Главной или дождитесь очередного опроса VPS.",
        color = Muted, style = st)
    Text("3. В разделе «Журналы ботов» нажмите «ЭКСПОРТ СЕРВЕРНОГО СНИМКА».",
        color = Muted, style = st)
    Text("4. Отправьте полученный файл КриптоГуру. Копия сохраняется в «Загрузки/CryptoBot».",
        color = Muted, style = st)
    Spacer(Modifier.height(6.dp))
    Text("Объём соответствует снимку API: это не непрерывный архив телефона и не выгрузка " +
        "файлов VPS. Для более свежего анализа обновите снимок непосредственно перед экспортом.",
        color = Muted, style = st)
}

/** Потоковая сборка только из server-viewer состояния, без локальных execution-журналов. */
private fun writeAllJournalsExport(
    out: java.io.Writer,
    ihg: Ihg3Manager,
    acta: ActaBotManager,
    status: RemotePanel.ServerStatus?,
) {
    val dfFull = SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.getDefault())
    out.appendLine("══════════════════════════════════════════════════")
    out.appendLine("CRYPTOBOT · СНИМОК СЕРВЕРНЫХ ЖУРНАЛОВ")
    out.appendLine("Версия viewer: " + com.cryptobot.app.BuildConfig.VERSION_NAME)
    out.appendLine("Экспорт: " + dfFull.format(Date()))
    out.appendLine("Время снимка VPS: " + (status?.nowMs?.let { dfFull.format(Date(it)) } ?: "нет снимка"))
    out.appendLine("Источник: https://a65.aniigb.ru · локальные архивы не включены")
    out.appendLine("══════════════════════════════════════════════════")

    out.appendLine("\n╔══ IHG · ОБЩИЙ ЖУРНАЛ ══")
    if (ihg.events.value.isEmpty()) out.appendLine("— записей пока нет —") else ihg.writeJournal(out)
    ihg.bots.value.forEach { cfg ->
        out.appendLine("\n╔══ IHG · ${cfg.symbol} ══")
        ihg.writeBotJournal(cfg.id, out)
    }
    acta.bots.value.forEach { cfg ->
        out.appendLine("\n╔══ АЦТА · ${cfg.symbol} ══")
        out.appendLine(acta.exportBotJournal(cfg.id).trimEnd())
    }
    listOf("b1" to "Б1", "b2" to "Б2", "b3" to "Б3", "b4" to "Б4").forEach { (id, label) ->
        out.appendLine("\n╔══ ALGOTRADING · $label ══")
        val a = status?.contours?.get(id)?.optJSONArray("journal")
        if (a == null || a.length() == 0) out.appendLine("— записей пока нет —")
        else for (i in 0 until a.length()) out.appendLine(a.optString(i))
    }
    out.appendLine("\n═════════════════ КОНЕЦ СНИМКА ═════════════════")
}


/** R159: выгрузка журнала ФАЙЛОМ вместо текста интента. Причина: сводный журнал
 *  за сутки превышает системный лимит текстового EXTRA_TEXT (~1 МБ) — диалог
 *  отправки отвечал «нет приложения для отправки». Теперь: текст пишется в файл,
 *  копия всегда сохраняется в общедоступное место, отправка — по content-URI. */
private suspend fun shareTextAsFile(
    context: android.content.Context,
    baseName: String,
    text: () -> String,
) {
    shareTextWriterAsFile(context, baseName) { writer -> writer.write(text()) }
}

/** Сериализация и копирование выполняются только в Dispatchers.IO;
 *  системный диалог и Toast остаются в main thread. */
private suspend fun shareTextWriterAsFile(
    context: android.content.Context,
    baseName: String,
    writeContent: (java.io.Writer) -> Unit,
) {
    try {
        val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss",
            java.util.Locale.getDefault()).format(java.util.Date())
        val fname = baseName + "_" + stamp + ".txt"
        val file = java.io.File(java.io.File(context.cacheDir, "journal_exports"), fname)
        val savedCopy = withContext(Dispatchers.IO) {
            file.parentFile?.mkdirs()
            file.bufferedWriter(Charsets.UTF_8).use(writeContent)
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                runCatching {
                    val values = android.content.ContentValues().apply {
                        put(android.provider.MediaStore.Downloads.DISPLAY_NAME, fname)
                        put(android.provider.MediaStore.Downloads.MIME_TYPE, "text/plain")
                        put(android.provider.MediaStore.Downloads.RELATIVE_PATH,
                            android.os.Environment.DIRECTORY_DOWNLOADS + "/CryptoBot")
                    }
                    val dst = context.contentResolver.insert(
                        android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        ?: error("MediaStore insert вернул null")
                    context.contentResolver.openOutputStream(dst)?.use { out ->
                        file.inputStream().use { input -> input.copyTo(out) }
                    } ?: error("нет потока записи")
                    true
                }.getOrDefault(false)
            } else {
                runCatching {
                    val ext = context.getExternalFilesDir("journal_exports")
                        ?: error("нет внешнего хранилища")
                    file.copyTo(java.io.File(ext, fname), overwrite = true)
                    true
                }.getOrDefault(false)
            }
        }
        withContext(Dispatchers.Main) {
            val uri = androidx.core.content.FileProvider.getUriForFile(
                context, "com.cryptobot.app.fileprovider", file)
            val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(android.content.Intent.EXTRA_SUBJECT,
                    baseName + " · CryptoBot v" + com.cryptobot.app.BuildConfig.VERSION_NAME)
                putExtra(android.content.Intent.EXTRA_STREAM, uri)
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            var shared = false
            runCatching {
                context.startActivity(android.content.Intent.createChooser(send,
                    "Сохранить/отправить журнал"))
                shared = true
            }
            val msg = when {
                shared && savedCopy -> "Файл сохранён: Загрузки/CryptoBot/" + fname
                savedCopy -> "Диалог не открылся — файл в Загрузки/CryptoBot/" + fname
                else -> "Файл сохранён в памяти приложения: " + file.absolutePath
            }
            android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_LONG).show()
        }
    } catch (t: Throwable) {
        if (t is kotlinx.coroutines.CancellationException) throw t
        withContext(Dispatchers.Main) {
            android.widget.Toast.makeText(context,
                "Экспорт не выполнен: " + (t.message ?: t.javaClass.simpleName),
                android.widget.Toast.LENGTH_LONG).show()
        }
    }
}
