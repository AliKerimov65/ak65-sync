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
import com.cryptobot.app.bybit.LivePriceFeed
import com.cryptobot.app.data.Prefs
import com.cryptobot.app.data.PrefsAndroid
import com.cryptobot.app.engine.ActaBotManager
import com.cryptobot.app.engine.BotsPerfSummary
import com.cryptobot.app.engine.Ihg3Manager
import com.cryptobot.app.engine.ScannerPerfStats
import com.cryptobot.app.service.TradingService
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
    val context = LocalContext.current
    val prefs = remember { PrefsAndroid.from(context) }

    val gridManager = remember { Ihg3Manager.get() }
    val actaManager = remember { ActaBotManager.get() }
    val gridBots by gridManager.bots.collectAsState()
    val actaBots by actaManager.bots.collectAsState()
    val gridEnginesVer = gridBots
    val scannerEngine = remember { com.cryptobot.app.engine.ScannerOrderEngine.get() }
    val scannerOrders by scannerEngine.orders.collectAsState()
    val remoteStatus by RemotePanel.status.collectAsState()
    val remoteConnection by RemotePanel.connection.collectAsState()
    val dashboardScope = rememberCoroutineScope()
    // R388 «ФИНАЛЬНЫЙ ДЕМОНТАЖ»: ScannerLoop изъят — сканирование ведут
    // капсулы Б1–Б4; строка «Сканирование рынка» показывает архивный статус.

    // Лёгкий тик для опроса не-Flow признаков (TradingService.isAlive, статусы ботов)
    val tick by produceState(0) {
        while (true) { kotlinx.coroutines.delay(3000); value = value + 1 }
    }
    @Suppress("UNUSED_EXPRESSION") tick
    val serviceAlive = if (com.cryptobot.app.Platform.serverViewerMode)
        remoteConnection.online else TradingService.isAlive
    val ihgRunning = gridBots.count { gridManager.statesOf(it.id)?.value?.running == true }
    val actaRunning = actaBots.count { actaManager.statesOf(it.id)?.value?.status == "RUNNING" }

    // Суммарные комиссии ботов (IHG + АЦТА)
    val botsFees by produceState<Double?>(null, gridBots, actaBots, gridEnginesVer) {
        val flows: List<kotlinx.coroutines.flow.Flow<Double>> =
            gridBots.mapNotNull { gridManager.statesOf(it.id) }.map { f -> f.map { it.feesPaid } } +
            actaBots.mapNotNull { actaManager.statesOf(it.id) }.map { f -> f.map { it.feesTotal } }
        if (flows.isNotEmpty()) {
            kotlinx.coroutines.flow.combine(flows) { it.sum() }.collect { value = it }
        } else value = null
    }

    val activeScanner = if (com.cryptobot.app.Platform.serverViewerMode)
        remoteStatus?.contours?.get("scan")?.optInt("ordersActive") ?: 0
    else scannerOrders.count {
        it.status == com.cryptobot.app.data.ScannerOrderStatus.WORKING ||
            it.status == com.cryptobot.app.data.ScannerOrderStatus.SENT ||
            it.status == com.cryptobot.app.data.ScannerOrderStatus.PENDING_ENTRY
    }

    // R90: карточка результативности — блоками по вкладкам (AlgoTrading, Боты,
    // АЦТА) + «Всего», у каждого блока скопы «сутки» (с 00:00 UTC) и «итого».
    // IHG/АЦТА — живые StateFlow состояния движков (дневные и lifetime
    // накопители персистятся движками); сканер — скопы «Сегодня»/«Всего»
    // ScannerPerfStats (накопитель вытесненных + живое окно ордеров), та же
    // методика, что в шапке AlgoTrading.
    val ihgStates by produceState<List<com.cryptobot.app.engine.Ihg3State>>(
        emptyList(), gridBots, gridEnginesVer) {
        val flows = gridBots.mapNotNull { cfg -> gridManager.statesOf(cfg.id) }
        if (flows.isNotEmpty()) {
            kotlinx.coroutines.flow.combine(flows) { it.toList() }.collect { value = it }
        } else value = emptyList()
    }
    val actaStates by produceState<List<com.cryptobot.app.data.ActaState>>(
        emptyList(), actaBots) {
        val flows = actaBots.mapNotNull { cfg -> actaManager.statesOf(cfg.id) }
        if (flows.isNotEmpty()) {
            kotlinx.coroutines.flow.combine(flows) { it.toList() }.collect { value = it }
        } else value = emptyList()
    }
    // tick — пересчёт правила свежести суток (какой день UTC «сейчас»).
    val perfBlocks = remember(ihgStates, actaStates, scannerOrders, tick) {
        val now = System.currentTimeMillis()
        val perf = ScannerPerfStats.compute(
            if (com.cryptobot.app.Platform.serverViewerMode) emptyList() else scannerOrders,
            prefs.loadScannerPerfCum(), now)
        listOf(
            // R388: сканер демонтирован — «работает» больше не светим
            BotsPerfSummary.scannerBlock(perf.today, perf.total, false),
            BotsPerfSummary.ihgBlock(ihgStates, now),
            BotsPerfSummary.actaBlock(actaStates, now),
        )
    }

    LazyColumn(Modifier.fillMaxSize().padding(vertical = 8.dp)) {
        item {
            CardBlock("Сервис ботов") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (serviceAlive) Text(if (com.cryptobot.app.Platform.serverViewerMode) "● РАБОТАЕТ НА VPS" else "● РАБОТАЕТ",
                        color = Green, fontWeight = FontWeight.Bold)
                    else Text("○ Нет связи", color = Muted, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.weight(1f))
                    Text(
                        when {
                            prefs.environment == BybitEnv.TESTNET -> "TESTNET"
                            prefs.environment == BybitEnv.DEMO -> "ДЕМО-СЧЁТ"
                            prefs.liveTradingEnabled -> "MAINNET LIVE"
                            else -> "СИМУЛЯЦИЯ"
                        },
                        color = when {
                            prefs.environment == BybitEnv.TESTNET -> Orange
                            prefs.environment == BybitEnv.DEMO -> Blue
                            prefs.liveTradingEnabled -> Red
                            else -> Blue
                        },
                        fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.height(6.dp))
                Text("Движок единый и находится на VPS: IHG, АЦТА и капсулы Б1–Б4. " +
                    "Телефон — вьювер и пульт; остановка здесь останавливает только опрос, не торговлю.",
                    color = Muted, style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = {
                            if (com.cryptobot.app.Platform.serverViewerMode) {
                                RemotePanel.setPolling(true)
                                dashboardScope.launch { RemotePanel.refreshNow() }
                            } else TradingService.start(context)
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Green)
                    ) { Text("Запустить") }
                    OutlinedButton(onClick = {
                        if (com.cryptobot.app.Platform.serverViewerMode) RemotePanel.setPolling(false)
                        else TradingService.stop(context)
                    }) { Text("Остановить") }
                }
            }
        }
        item {
            CardBlock("Боты") {
                InfoRow("IHG (вкладка «Боты»)",
                    if (gridBots.isEmpty()) "нет ботов" else "${gridBots.size} бот(а) · работают $ihgRunning")
                InfoRow("АЦТА (вкладка «АЦТА»)",
                    if (actaBots.isEmpty()) "нет ботов" else "${actaBots.size} бот(а) · работают $actaRunning")
                InfoRow("AlgoTrading — активных ордеров", "$activeScanner")
                InfoRow("Сканирование рынка",
                    "ведут капсулы Б1–Б4 (общий сканер демонтирован, R388)")
                InfoRow("Комиссии ботов (накопл.)",
                    botsFees?.let { "−${fmt(it)} USDT" } ?: "—", Muted)
            }
        }
        // R384 «УЧЁТ ТРАФИКА»: каждый контур-потребитель сети отдельной
        // строкой — видно, кто сколько интернета ест (замер TrafficMeter)
        item {
            val trafficRows = remember(tick, remoteStatus) {
                if (com.cryptobot.app.Platform.serverViewerMode)
                    remoteStatus?.traffic?.map {
                        com.cryptobot.app.data.TrafficMeter.Row(it.id, it.label, it.upBytes,
                            it.downBytes, it.calls, it.lastAtMs)
                    } ?: emptyList()
                else com.cryptobot.app.data.TrafficMeter.snapshotAll()
            }
            val trafficSince = remember(tick) { com.cryptobot.app.data.TrafficMeter.sinceMs() }
            CardBlock("📡 Учёт трафика (по контурам)") {
                if (trafficRows.isEmpty()) {
                    Text("Замеров пока нет — строки появятся после первых " +
                        "сетевых запросов контуров.",
                        color = Muted, style = MaterialTheme.typography.bodySmall)
                } else {
                    val totalDown = trafficRows.sumOf { it.downBytes }
                    val totalUp = trafficRows.sumOf { it.upBytes }
                    val totalCalls = trafficRows.sumOf { it.calls }
                    val totalAll = totalDown + totalUp
                    Text("Всего с ${fmtTime(trafficSince)}: " +
                        "↓ ${fmtBytes(totalDown)} · ↑ ${fmtBytes(totalUp)} · вызовов $totalCalls",
                        fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(4.dp))
                    trafficRows.forEach { r ->
                        // R386: нулевые контуры ВИДИМЫ серым (АЦТА/IHG без
                        // ботов = нулевой трафик — это норма, а не пропажа);
                        // у WS-ленты счётчик — фреймы, а не REST-вызовы
                        val callsLabel = if (r.id == com.cryptobot.app.data.TrafficMeter.WS)
                            "фреймов" else "вызовов"
                        if (r.calls == 0L) {
                            Row {
                                Text(r.label, Modifier.weight(1f), color = Muted,
                                    style = MaterialTheme.typography.bodySmall)
                                Text("нет трафика", color = Muted,
                                    style = MaterialTheme.typography.labelSmall)
                            }
                            Spacer(Modifier.height(3.dp))
                            return@forEach
                        }
                        val share = if (totalAll > 0) r.totalBytes * 100.0 / totalAll else 0.0
                        Row {
                            Text(r.label, Modifier.weight(1f),
                                style = MaterialTheme.typography.bodySmall)
                            Text("↓ ${fmtBytes(r.downBytes)} · ↑ ${fmtBytes(r.upBytes)}",
                                style = MaterialTheme.typography.bodySmall)
                        }
                        Row {
                            Text("${r.calls} $callsLabel" +
                                (if (r.lastAtMs > 0) " · последний ${fmtTime(r.lastAtMs)}" else ""),
                                Modifier.weight(1f), color = Muted,
                                style = MaterialTheme.typography.labelSmall)
                            Text(fmt(share, 1) + "%", color = Blue,
                                fontWeight = FontWeight.Bold,
                                style = MaterialTheme.typography.labelSmall)
                        }
                        Spacer(Modifier.height(3.dp))
                    }
                    // Сброс — двухтаповый (без диалога): тап → подтверждение → тап
                    var resetArm by remember { mutableStateOf(false) }
                    TextButton(enabled = !com.cryptobot.app.Platform.serverViewerMode, onClick = {
                        if (resetArm) {
                            com.cryptobot.app.data.TrafficMeter.reset()
                            resetArm = false
                        } else resetArm = true
                    }) {
                        Text(if (resetArm) "❗ Точно сбросить? Нажмите ещё раз"
                             else "🧹 Сбросить счётчики",
                            color = if (resetArm) Orange else Red,
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
                Text("Объёмы — распакованные ответы (gzip снят сетевым слоем): " +
                    "проводной трафик обычно в несколько раз меньше. Доли между " +
                    "контурами сопоставимы — по ним видно, кто ест сеть. " +
                    "Запрос = URL + заголовки (оценка), ответ = точный размер JSON.",
                    color = Muted, style = MaterialTheme.typography.labelSmall)
            }
        }
        // R386 «ЖУРНАЛЫ КАПСУЛ»: последние записи капсул Б1/Б2/Б3 прямо на
        // Главной — полные журналы и рубильники живут на вкладках блоков в
        // AlgoTrading; здесь — оперативный срез «что сейчас делают капсулы»
        item {
            val jB1 = remember(tick, remoteStatus) {
                if (com.cryptobot.app.Platform.serverViewerMode)
                    remoteStatus?.contours?.get("b1")?.optJSONArray("journal")?.let { a -> (0 until a.length()).map { a.optString(it) } }?.takeLast(3) ?: emptyList()
                else com.cryptobot.app.capsule.B1Capsule.journal().take(3) }
            val jB2 = remember(tick, remoteStatus) {
                if (com.cryptobot.app.Platform.serverViewerMode)
                    remoteStatus?.contours?.get("b2")?.optJSONArray("journal")?.let { a -> (0 until a.length()).map { a.optString(it) } }?.takeLast(3) ?: emptyList()
                else com.cryptobot.app.capsule.B2Capsule.journal().take(3) }
            val jB3 = remember(tick, remoteStatus) {
                if (com.cryptobot.app.Platform.serverViewerMode)
                    remoteStatus?.contours?.get("b3")?.optJSONArray("journal")?.let { a -> (0 until a.length()).map { a.optString(it) } }?.takeLast(3) ?: emptyList()
                else com.cryptobot.app.capsule.B3Capsule.journal().take(3) }
            val jB4 = remember(tick, remoteStatus) {
                if (com.cryptobot.app.Platform.serverViewerMode)
                    remoteStatus?.contours?.get("b4")?.optJSONArray("journal")?.let { a -> (0 until a.length()).map { a.optString(it) } }?.takeLast(3) ?: emptyList()
                else com.cryptobot.app.capsule.B4Capsule.journal().take(3) }
            CardBlock("📒 Журналы капсул") {
                Text("Последние записи автономных контуров. Полные журналы, " +
                    "открытые монеты и рубильники — AlgoTrading → кнопка блока.",
                    color = Muted, style = MaterialTheme.typography.labelSmall)
                Spacer(Modifier.height(4.dp))
                listOf("Б1 «Снайпер»" to jB1, "Б2 «Скальпер»" to jB2,
                    "Б3 «Разворот»" to jB3, "Б4 «Лимитник»" to jB4).forEach { (name, lines) ->
                    Text(name, fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.bodySmall)
                    if (lines.isEmpty()) {
                        Text("— записей пока нет —", color = Muted,
                            style = MaterialTheme.typography.labelSmall)
                    } else lines.forEach { line ->
                        Text(line, fontFamily = FontFamily.Monospace,
                            color = when {
                                "СТОП" in line || "СНЯТИЕ" in line || "❌" in line -> Red
                                "TP" in line || "ТРАЛ" in line || "✅" in line -> Green
                                "ВХОД" in line || "ЗАЯВКА" in line -> Blue
                                else -> Muted
                            },
                            style = MaterialTheme.typography.labelSmall)
                    }
                    Spacer(Modifier.height(4.dp))
                }
            }
        }
        // R90: результативность — блоки вкладок (сутки / итого) + «Всего» (Bybit)
        item {
            BotsPerfCard(perfBlocks)
        }
        item {
            CardBlock("Управление") {
                Text("AlgoTrading — сканер точек входа (три блока: антиманипуляция, " +
                    "скальпер, разворотный скальпер): сигналы, ордера, риск-гейты и аудит.",
                    style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(4.dp))
                Text("«Боты» — бесконечный хеджированный бот (IHG): создание, циклы конвейера сторон, автонаблюдение.",
                    style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(4.dp))
                Text("«АЦТА» — адаптивный циклический алгоритм: циклы, режимы, журнал решений.",
                    style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(4.dp))
                Text("«Bybit» — портфель аккаунта в режиме наблюдения.",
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
    var liveEnabled by remember { mutableStateOf(prefs.liveTradingEnabled) }
    var liveConfirm by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf(false) }
    var keyCheckResult by remember { mutableStateOf<String?>(null) }
    var keyCheckOk by remember { mutableStateOf(false) }
    var keyChecking by remember { mutableStateOf(false) }
    var panelToken by remember { mutableStateOf("") }
    var panelTokenVisible by remember { mutableStateOf(false) }
    var hasPanelToken by remember { mutableStateOf(prefs.panelToken.isNotBlank()) }
    val settingsScope = rememberCoroutineScope()
    // Признак того, что ключи лежат в незашифрованном fallback-хранилище
    // (EncryptedSharedPreferences недоступен на устройстве). При незащищённом
    // хранилище LIVE запрещён — см. гейт ниже.
    val insecureStorage = prefs.insecureStorage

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
        CardBlock("API-ключи Bybit (шифруются на устройстве)") {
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
            Text("Создайте ключ с правами только на торговлю (без вывода средств). См. урок №8.",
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
                                    "что ключ активен, без белого списка IP, и права «Чтение и запись» включены."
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
                        LivePriceFeed.setEnvironment(sug)
                        envSuggest = null
                        keyCheckOk = true
                        keyCheckResult = "Среда переключена на «${sug.title}» — ключ уже проверен и действителен. Нажмите «Сохранить»."
                    },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = Green)
                ) { Text("Переключить на «${sug.title}»") }
            }
        }

        CardBlock("Режим торговли") {
            Text("Среда Bybit — у каждой среды СВОИ API-ключи!",
                color = Muted, style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                BybitEnv.entries.forEach { e ->
                    val selected = e == env
                    OutlinedButton(
                        onClick = { env = e; envSuggest = null; keyCheckOk = false },
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.outlinedButtonColors(
                            containerColor = if (selected) Blue.copy(alpha = 0.18f) else Color.Transparent
                        )
                    ) {
                        Text(e.title, color = if (selected) Blue else Muted,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal)
                    }
                }
            }
            Spacer(Modifier.height(4.dp))
            Text(env.hint, color = if (env == BybitEnv.DEMO) Orange else Muted,
                style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Реальная торговля (LIVE)")
                Spacer(Modifier.weight(1f)); Switch(liveEnabled, { liveEnabled = it },
                    enabled = !com.cryptobot.app.Platform.serverViewerMode)
            }
            if (liveEnabled && !keyCheckOk) {
                Spacer(Modifier.height(4.dp))
                Text("⛔ LIVE не активируется: сначала нажмите «Проверить ключи на Bybit» и " +
                    "дождитесь «ключ ДЕЙСТВИТЕЛЕН» для выбранной среды «${env.title}».",
                    color = Orange, style = MaterialTheme.typography.bodySmall)
            }
            if (liveEnabled && insecureStorage) {
                Spacer(Modifier.height(4.dp))
                Text("⛔ LIVE запрещён: ключи хранятся в НЕзашифрованном хранилище " +
                    "(на устройстве недоступен Android Keystore). Включите LIVE только после " +
                    "восстановления шифрованного хранилища.",
                    color = Red, style = MaterialTheme.typography.bodySmall)
            }
            if (liveEnabled && env == BybitEnv.MAINNET) {
                Spacer(Modifier.height(6.dp))
                Text("⚠ Вы включаете торговлю реальными деньгами. Убедитесь, что протестировали бота на testnet минимум 2 недели.",
                    color = Orange)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(liveConfirm, { liveConfirm = it })
                    Text("Я понимаю риск полной потери средств", style = MaterialTheme.typography.bodySmall)
                }
            }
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
                            LivePriceFeed.setEnvironment(env)
                            // P0-7b: LIVE только после успешной проверки ключа в выбранной среде
                            // и никогда — при незашифрованном хранилище
                            prefs.liveTradingEnabled = liveEnabled && keyCheckOk && !insecureStorage &&
                                (env != BybitEnv.MAINNET || liveConfirm)
                            saved = true
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Сохранить") }
                    if (saved) {
                        Text("Сохранено.", color = Green)
                        if (liveEnabled && !prefs.liveTradingEnabled)
                            Text("⚠ LIVE НЕ активирован: нет успешной проверки ключа для среды «${env.title}»" +
                                (if (env == BybitEnv.MAINNET && !liveConfirm) " или подтверждения риска" else "") +
                                ".", color = Orange, style = MaterialTheme.typography.bodySmall)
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

        // ── R162: энергосбережение и криминалистика перезапусков ──
        CardBlock("🔋 Энергосбережение и живучесть") {
            BatteryForensicsBlock()
        }

        // ── R158: инструкция по сбору и единому экспорту журналов ──
        CardBlock("📖 Инструкция: сбор и экспорт журналов") {
            JournalExportInstruction()
        }

        // ── R147: раздел «Журналы» — персональный журнал каждого бота ──
        CardBlock("📒 Журналы ботов") {
            JournalsSection()
        }
        }
    }
}


// ---------- R147: раздел «Журналы» в Настройках ----------
/** Задание журнала: фиксировать КАЖДОЕ событие функций бота (входы, тейки,
 *  усреднения, рецентровки, автонастройку шага, стопы, блоки,
 *  Спасателя, ошибки биржи) с метками времени за сутки — полные данные для
 *  последующего анализа. Журналы с вкладок удалены (R147), всё собрано здесь:
 *  просмотр по каждому боту отдельно + сохранение/отправка в файл. */
@Composable
private fun JournalsSection() {
    val context = LocalContext.current
    val ihg = remember { com.cryptobot.app.engine.Ihg3Manager.get() }
    val acta = remember { com.cryptobot.app.engine.ActaBotManager.get() }
    val scanner = remember { com.cryptobot.app.engine.ScannerOrderEngine.get() }
    val ihgBots by ihg.bots.collectAsState()
    val botEvents by ihg.botEvents.collectAsState()
    val sharedEvents by ihg.events.collectAsState()
    val actaBots by acta.bots.collectAsState()
    val actaEvents by acta.events.collectAsState()
    // R164 (Э4): контурный журнал АЦТА — хронология, след сделок, денежный след
    val contourEvents by com.cryptobot.app.engine.ActaContourJournal.events.collectAsState()
    val contourPrefs = remember { com.cryptobot.app.data.PrefsAndroid.from(context) }
    // R165: контурный журнал AlgoTrading (проходы, сигналы, авто-решения, ордера)
    val algoContourEvents by com.cryptobot.app.engine.AlgoContourJournal.events.collectAsState()
    val scanEvents by scanner.events.collectAsState()
    val exportScope = rememberCoroutineScope()
    var allExporting by remember { mutableStateOf(false) }
    // R158: единый экспорт — ВСЕ журналы одним файлом (снимок для анализа Криптогуру)
    Button(onClick = {
        exportScope.launch {
            allExporting = true
            try {
                shareTextWriterAsFile(context, "Сводный_журнал_CryptoBot") { writer ->
                    writeAllJournalsExport(writer, context, ihg, acta, scanEvents)
                }
            } finally {
                allExporting = false
            }
        }
    }, enabled = !allExporting, modifier = Modifier.fillMaxWidth()) {
        Text(if (allExporting) "ЭКСПОРТ…" else "📤 ЭКСПОРТ ВСЕХ ЖУРНАЛОВ ОДНИМ ФАЙЛОМ")
    }
    Text("Собирает в один файл: журнал каждого IHG-бота, " +
        "общий журнал IHG, журналы всех АЦТА-ботов, контурный журнал АЦТА (R164), контурный журнал AlgoTrading (R165) и журнал сканера ордеров — с полными " +
        "метками даты/времени. Это снимок: записи не удаляются, торговля не прерывается. " +
        "Выгрузка идёт файлом — копия всегда сохраняется в «Загрузки/CryptoBot» (R159).",
        color = Muted, style = MaterialTheme.typography.bodySmall)
    Spacer(Modifier.height(8.dp))
    Text("Каждый журнал фиксирует ВСЕ действия функций своего бота с метками времени: " +
        "входы, тейки, усреднения, рецентровки, автонастройку, стопы, блоки " +
        "и Спасателя. Суточный режим с перезаписью: записи старше 24 часов удаляются " +
        "автоматически, журналы переживают перезапуск приложения (R153). " +
        "«📤 В файл» у строки выгружает один журнал; для полного анализа — единый экспорт одним файлом (кнопка выше, R158). «📗 АЦТА · КОНТУР» — журнал независимого контура АЦТА (R164): хронология запусков/стопов/отказов занятости, полный след сделок (сигнал → вето/вход с R:R → выход с нетто) и денежный след переводов в фонды спасения SG-лидера; суточный цикл, буфер 2000 записей. «📗 АЛГО · КОНТУР» — журнал контура AlgoTrading (R165): каждый проход сканера с воронкой и отвалами фидов, новые сигналы с R:R, отказы гейтов, цепочка авто-исполнения (отказ/готов/вход), зеркало всех событий движка ордеров, ошибки проходов; суточный цикл, буфер 2000 записей.",
        color = Muted, style = MaterialTheme.typography.bodySmall)
    Spacer(Modifier.height(6.dp))
    if (ihgBots.isEmpty() && actaBots.isEmpty() && scanEvents.isEmpty())
        Text("Записей пока нет — журналы появятся после создания ботов.",
            color = Muted, style = MaterialTheme.typography.bodySmall)
    ihgBots.forEach { cfg ->
        JournalEntryRow("IHG · " + cfg.symbol,
            botEvents[cfg.id] ?: emptyList()) { ihg.exportBotJournal(cfg.id) }
    }
    if (sharedEvents.isNotEmpty())
        JournalEntryRow("IHG · Общий (события без привязки к боту)", sharedEvents.asReversed()) {
            ihg.exportJournal()
        }
    actaBots.forEach { cfg ->
        JournalEntryRow("АЦТА · " + cfg.symbol,
            actaEvents.filter { it.contains(cfg.symbol + ":") }) { acta.exportBotJournal(cfg.id) }
    }
    // R164 (Э4): «📗 АЦТА · КОНТУР» — задачи З1–З3, экспорт З4 (кнопка 📤 у строки)
    JournalEntryRow("📗 АЦТА · КОНТУР", contourEvents) {
        com.cryptobot.app.engine.ActaContourJournal.export()
    }
    // R164 (Э3): профит-контур — доля плюса в фонд выкупа SG-лидера + счётчики
    run {
        var shareSel by remember { mutableStateOf(contourPrefs.actaProfitSharePct) }
        Text("Профит-контур АЦТА (R164): " + shareSel + "% чистого нетто каждой закрытой " +
            "в плюс сделки → фонд выкупа текущего SG-лидера. Перечислено всего: " +
            "%.2f".format(contourPrefs.actaRescueFundTotal) + " USDT · за сегодня: " +
            "%.2f".format(com.cryptobot.app.engine.ActaContourJournal.dayTransferredNow()) + " USDT.",
            color = Muted, style = MaterialTheme.typography.bodySmall)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(25, 50, 75).forEach { pct ->
                val sel = shareSel == pct
                TextButton(onClick = { shareSel = pct; contourPrefs.actaProfitSharePct = pct }) {
                    Text((if (sel) "● " else "○ ") + pct + "%",
                        color = if (sel) Blue else Muted, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
    // R165: «📗 АЛГО · КОНТУР» — проходы, сигналы, отказы гейтов, авто-решения,
    // зеркало событий движка ордеров; экспорт кнопкой 📤 у строки
    JournalEntryRow("📗 АЛГО · КОНТУР", algoContourEvents) {
        com.cryptobot.app.engine.AlgoContourJournal.export()
    }
    if (scanEvents.isNotEmpty())
        JournalEntryRow("Сканер ордеров · общий", scanEvents) {
            "Журнал сканера ордеров · экспорт " +
                java.text.SimpleDateFormat("dd.MM.yyyy HH:mm:ss", java.util.Locale.getDefault())
                    .format(java.util.Date()) + "\n" + scanEvents.asReversed().joinToString("\n")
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


/** R162: статус оптимизации батареи + последний вердикт криминалистики перезапусков.
 *  Почасовые перезапуски 13.09 шли БЕЗ краш-диалога → признак снятия процесса
 *  системой (OOM-killer/энергосбережение), а не падения кода; исключение из
 *  оптимизации батареи — основная мера против таких снятий. */
@Composable
private fun BatteryForensicsBlock() {
    val st = MaterialTheme.typography.bodySmall
    val context = LocalContext.current
    val pm = context.getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager
    val battFree = remember { pm.isIgnoringBatteryOptimizations(context.packageName) }
    val verdict = remember { PrefsAndroid.from(context).lastRestartVerdict }
    if (verdict.isNotBlank()) {
        Text("Последний старт: " + verdict, color = Orange, style = st)
        Spacer(Modifier.height(6.dp))
    }
    Text(
        if (battFree)
            "✅ Оптимизация батареи для приложения ВЫКЛЮЧЕНА — система не должна снимать процесс в фоне."
        else
            "⚠ Оптимизация батареи ВКЛЮЧЕНА — система может убивать процесс в фоне: тики пропускаются, " +
                "позиции остаются без управления. Это главная мера против почасовых перезапусков.",
        color = if (battFree) Green else Red, style = st)
    if (!battFree) {
        Spacer(Modifier.height(6.dp))
        Button(onClick = {
            runCatching {
                context.startActivity(android.content.Intent(
                    android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData(android.net.Uri.parse("package:" + context.packageName)))
            }.onFailure {
                runCatching {
                    context.startActivity(android.content.Intent(
                        android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                }
            }
        }, modifier = Modifier.fillMaxWidth()) {
            Text("ОТКЛЮЧИТЬ ОПТИМИЗАЦИЮ БАТАРЕИ")
        }
    }
    Spacer(Modifier.height(6.dp))
    Text("Криминалистика: каждый старт процесса фиксируется (пульс, краш-отчёт, батарея) и попадает " +
        "в сводный экспорт — раздел «🧭 ДИАГНОСТИКА ПЕРЕЗАПУСКОВ» (R162).",
        color = Muted, style = st)
}

/** R158: инструкция по сбору и экспорту всех журналов одним файлом —
 *  закреплена в Настройках над разделом журналов (приказ пользователя). */
@Composable
private fun JournalExportInstruction() {
    val st = MaterialTheme.typography.bodySmall
    Text("ЗАЧЕМ: сводный файл — полная картина работы всех ботов за последние 24 часа. " +
        "По нему Криптогуру считает каждого бота отдельно: круги, комиссии, замки.",
        color = Muted, style = st)
    Spacer(Modifier.height(6.dp))
    Text("КАК СОБРАТЬ И ОТПРАВИТЬ — 5 шагов:", fontWeight = FontWeight.Bold, style = st)
    Text("1. Дайте ботам поработать: журналы пишутся непрерывно и хранят последние 24 часа " +
        "(суточный цикл с перезаписью). Лучшие моменты для снимка — утро и вечер.",
        color = Muted, style = st)
    Text("2. Откройте раздел «📒 Журналы ботов» — он ниже на этом же экране.",
        color = Muted, style = st)
    Text("3. Нажмите «📤 ЭКСПОРТ ВСЕХ ЖУРНАЛОВ ОДНИМ ФАЙЛОМ» — кнопка в начале раздела.",
        color = Muted, style = st)
    Text("4. В системном диалоге выберите, куда отправить файл: «Сохранить на Диск», «Файлы», " +
        "мессенджер или почта. Копия файла всегда сохраняется в «Загрузки/CryptoBot» — " +
        "оттуда его можно переслать как документ.",
        color = Muted, style = st)
    Text("5. Пришлите файл Криптогуру. Отдельные «📤 В файл» у каждого журнала для этого " +
        "больше не нужны.", color = Muted, style = st)
    Spacer(Modifier.height(6.dp))
    Text("ЧТО ОКАЖЕТСЯ В ФАЙЛЕ:", fontWeight = FontWeight.Bold, style = st)
    Text("• журнал каждого IHG-бота: входы, тейки, усреднения, рецентровки, автонастройка шага, " +
        "стопы и блоки — все действия с метками времени;", color = Muted, style = st)
    Text("• общий журнал IHG, журналы всех АЦТА-ботов и журнал сканера ордеров.",
        color = Muted, style = st)
    Text("• диагностика перезапусков (R162): вердикт каждого старта процесса — падение / " +
        "снятие системой / штатный запуск, статус оптимизации батареи и последний краш-отчёт, если был.",
        color = Muted, style = st)
    Spacer(Modifier.height(6.dp))
    Text("ВАЖНО:", fontWeight = FontWeight.Bold, style = st)
    Text("• Экспорт — это снимок: записи не удаляются и не меняются, торговлю не прерывает.",
        color = Muted, style = st)
    Text("• Раздел без записей попадёт в файл с пометкой «записей пока нет» — это нормально.",
        color = Muted, style = st)
    Text("• Если диалог отправки не открылся — файл уже лежит в «Загрузки/CryptoBot»: " +
        "отправьте его оттуда как документ (R159).", color = Muted, style = st)
}

/** R158: потоковая сборка сводного файла. Большие IHG-журналы пишутся
 *  напрямую в назначение и не объединяются в одну строку. */
private fun writeAllJournalsExport(
    out: java.io.Writer,
    context: android.content.Context,
    ihg: com.cryptobot.app.engine.Ihg3Manager,
    acta: com.cryptobot.app.engine.ActaBotManager,
    scanEvents: List<String>,
) {
    val dfFull = java.text.SimpleDateFormat("dd.MM.yyyy HH:mm:ss", java.util.Locale.getDefault())
    out.appendLine("══════════════════════════════════════════════════")
    out.appendLine("СВОДНЫЙ ЖУРНАЛ CRYPTOBOT · ВСЕ БОТЫ ОДНИМ ФАЙЛОМ")
    out.appendLine("Версия приложения: " + com.cryptobot.app.BuildConfig.VERSION_NAME)
    out.appendLine("Экспорт: " + dfFull.format(java.util.Date()))
    out.appendLine("Режим хранения: суточный цикл с перезаписью — последние 24 часа (R153).")
    out.appendLine("Состав: журналы всех IHG-ботов ·")
    out.appendLine("общий журнал IHG · журналы всех АЦТА-ботов · 📗 контур АЦТА (R164) · 📗 алго-контур (R165) · журнал сканера ордеров ·")
    out.appendLine("диагностика перезапусков (R162).")
    out.appendLine("══════════════════════════════════════════════════")
    val ihgBots = ihg.bots.value
    if (ihgBots.isEmpty()) {
        out.appendLine()
        out.appendLine("── IHG-БОТЫ: не созданы — раздел пуст ──")
    }
    ihgBots.forEach { cfg ->
        out.appendLine()
        out.appendLine("╔══ IHG · " + cfg.symbol + " · ОБЩИЙ ЖУРНАЛ ══")
        ihg.writeBotJournal(cfg.id, out)
    }
    out.appendLine()
    out.appendLine("╔══ IHG · ОБЩИЙ ЖУРНАЛ (события без привязки к боту) ══")
    if (ihg.events.value.isEmpty()) out.appendLine("— записей пока нет —")
    else ihg.writeJournal(out)
    val actaBots = acta.bots.value
    out.appendLine()
    if (actaBots.isEmpty()) out.appendLine("── АЦТА-БОТЫ: не созданы — раздел пуст ──")
    actaBots.forEach { cfg ->
        out.appendLine("╔══ АЦТА · " + cfg.symbol + " ══")
        out.appendLine(acta.exportBotJournal(cfg.id).trimEnd())
        out.appendLine()
    }
    out.appendLine("╔══ 📗 АЦТА · КОНТУР (R164) ══")
    out.appendLine(com.cryptobot.app.engine.ActaContourJournal.export().trimEnd())
    out.appendLine()
    out.appendLine("╔══ 📗 АЛГО · КОНТУР (R165) ══")
    out.appendLine(com.cryptobot.app.engine.AlgoContourJournal.export().trimEnd())
    out.appendLine()
    out.appendLine("╔══ СКАНЕР ОРДЕРОВ · ОБЩИЙ ЖУРНАЛ ══")
    out.appendLine("Журнал сканера ордеров · экспорт " + dfFull.format(java.util.Date()))
    if (scanEvents.isEmpty()) out.appendLine("— записей пока нет —")
    scanEvents.asReversed().forEach { out.appendLine(it) }
    out.appendLine()
    out.appendLine("╔══ 🧭 ДИАГНОСТИКА ПЕРЕЗАПУСКОВ (R162) ══")
    runCatching {
        val dir = context.getExternalFilesDir(null) ?: context.filesDir
        val ff = java.io.File(dir, "restart_forensics.txt")
        if (ff.exists() && ff.length() > 0L) {
            ff.bufferedReader().use { reader -> reader.forEachLine { out.appendLine(it) } }
        } else out.appendLine("— записей пока нет —")
        val cf = java.io.File(dir, "last_crash.txt")
        if (cf.exists()) {
            out.appendLine()
            out.appendLine("── НЕЗАКРЫТЫЙ КРАШ-ОТЧЁТ (last_crash.txt) ──")
            val prefix = cf.bufferedReader().use { reader ->
                val buf = CharArray(4000)
                val n = reader.read(buf)
                if (n > 0) String(buf, 0, n) else ""
            }
            out.appendLine(prefix.trimEnd())
        }
        val pm = context.getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager
        out.appendLine()
        out.appendLine("Оптимизация батареи сейчас: " +
            if (pm.isIgnoringBatteryOptimizations(context.packageName)) "ВЫКЛЮЧЕНА ✅"
            else "ВКЛЮЧЕНА ⚠ — система может снимать процесс в фоне")
    }.onFailure { out.appendLine("⚠ диагностика недоступна: " + (it.message ?: "?")) }
    out.appendLine()
    out.appendLine("═════════════════ КОНЕЦ СВОДНОГО ЖУРНАЛА ═════════════════")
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
