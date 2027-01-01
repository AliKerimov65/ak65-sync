package com.cryptobot.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.cryptobot.app.bybit.BybitApi
import com.cryptobot.app.bybit.BybitEnv
import com.cryptobot.app.bybit.BybitPortfolio
import com.cryptobot.app.data.Prefs
import com.cryptobot.app.data.PrefsAndroid
import com.cryptobot.app.engine.*
import com.cryptobot.app.remote.RemotePanel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.UUID
import kotlin.math.abs

private val BotGreen = Color(0xFF3FB950)
private val BotRed = Color(0xFFF85149)
private val BotOrange = Color(0xFFD29922)
private val BotBlue = Color(0xFF58A6FF)
private val BotMuted = Color(0xFF8B949E)
private val BotPurple = Color(0xFFBC8CFF)

private fun pf(v: Double): String = when {
    v >= 1000 -> String.format(java.util.Locale.US, "%,.1f", v)
    v >= 10 -> String.format(java.util.Locale.US, "%.2f", v)
    v >= 0.1 -> String.format(java.util.Locale.US, "%.4f", v)
    else -> String.format(java.util.Locale.US, "%.8f", v)
}
private fun usd(v: Double): String = String.format(java.util.Locale.US, "%+.2f", if (abs(v) < 0.005) 0.0 else v)
private fun pnlColor(v: Double): Color = if (v > 0.004) BotGreen else if (v < -0.004) BotRed else BotMuted
private fun ageText(ms: Long): String = when { ms < 0 -> "—"; ms < 60_000 -> "${ms / 1000}с"; else -> "${ms / 60_000}м" }

@Composable
private fun BotCardBlock(title: String, summary: String = "", myKey: String = "", openKey: String? = null,
    onToggle: ((String?) -> Unit)? = null, accent: Color = BotBlue, content: @Composable () -> Unit) {
    val expanded = onToggle == null || openKey == myKey
    Card(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().then(
                if (onToggle != null) Modifier.clickable { onToggle(if (expanded) null else myKey) } else Modifier)) {
                Column(Modifier.weight(1f)) {
                    Text(title, fontWeight = FontWeight.Bold, color = accent)
                    if (summary.isNotEmpty()) Text(summary, color = BotMuted, style = MaterialTheme.typography.labelSmall)
                }
                if (onToggle != null) Text(if (expanded) "▾" else "▸", color = accent)
            }
            if (expanded) { Spacer(Modifier.height(8.dp)); content() }
        }
    }
}

@Composable
private fun NumField(label: String, value: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = { onChange(it.filter { c -> c.isDigit() || c == '.' || c == ',' }) },
        label = { Text(label) },
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        shape = RoundedCornerShape(12.dp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedContainerColor = IhgPanel, unfocusedContainerColor = IhgPanel,
            focusedBorderColor = IhgAccent, unfocusedBorderColor = IhgStroke,
            focusedTextColor = IhgText, unfocusedTextColor = IhgText,
            focusedLabelColor = IhgAccent, unfocusedLabelColor = BotMuted,
            cursorColor = IhgAccent,
        ),
    )
}

@Composable
private fun StatChip(label: String, value: String, color: Color, modifier: Modifier = Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, color = BotMuted, style = MaterialTheme.typography.labelSmall)
        Text(value, color = color, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
fun BotsScreen() {
    val context = LocalContext.current
    val manager = remember { Ihg3Manager.get() }
    val bots by manager.bots.collectAsState()
    val allEvents by manager.botEvents.collectAsState()
    val portfolio by manager.simPortfolio.collectAsState()
    var scannerOpen by remember { mutableStateOf<String?>(null) }
    var createOpen by remember { mutableStateOf(false) }
    val states by produceState<List<Ihg3State>>(emptyList(), bots) {
        val flows = bots.mapNotNull { manager.statesOf(it.id) }
        if (flows.isEmpty()) value = emptyList() else combine(flows) { it.toList() }.collect { value = it }
    }
    LazyColumn(Modifier.fillMaxSize().padding(vertical = 6.dp)) {
        item { Ihg3CommandHeader(states) }
        item { ServerConnectionCard() }
        item { Ihg3WalletMirrorCard() }
        item { Ihg3BotPortfolioCard(portfolio, states) }
        item { Ihg3StatsHeader(states) }
        item { Ihg3KernelCard(states, manager) }
        item { IhgTaskScannerCard(scannerOpen) { scannerOpen = it } }
        item {
            Text("РАБОЧИЕ ОКНА МОНЕТ", color = BotMuted, fontWeight = FontWeight.Bold,
                style = MaterialTheme.typography.labelMedium, letterSpacing = 1.1.sp,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp))
        }
        items(bots, key = { it.id }) { config ->
            Ihg3BotCard(config, manager, allEvents[config.id] ?: emptyList())
        }
        item {
            BotCardBlock("＋ Новый IHG-3 бот", "GCX Fixed Grid · автонастройка до старта · только SIM", "create",
                if (createOpen) "create" else null, { createOpen = !createOpen }, BotGreen) {
                CreateIhg3Card(manager) { createOpen = false }
            }
        }
        item { Spacer(Modifier.height(24.dp)) }
    }
}

@Composable
private fun Ihg3CommandHeader(states: List<Ihg3State>) {
    Card(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, BotBlue.copy(alpha = 0.35f))) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("IHG-3 · ЦЕНТР УПРАВЛЕНИЯ", color = BotBlue, fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.titleSmall, letterSpacing = 0.8.sp)
                    Text("GCX Fixed Grid для новых сессий · старый риск до flat · движок на VPS", color = BotMuted,
                        style = MaterialTheme.typography.bodySmall)
                }
                Surface(color = BotGreen.copy(alpha = 0.12f), shape = MaterialTheme.shapes.small) {
                    Text("SIM", Modifier.padding(horizontal = 10.dp, vertical = 4.dp), color = BotGreen,
                        fontWeight = FontWeight.Bold, style = MaterialTheme.typography.labelMedium)
                }
            }
            Spacer(Modifier.height(10.dp))
            Text("Запущено на VPS ${states.count { it.running }} из ${states.size} · " +
                "открыто ног ${states.sumOf { s -> s.legs.count { it.openPosition } }} · " +
                "сбои ${states.count { it.tickError.isNotBlank() }}",
                color = if (states.any { it.tickError.isNotBlank() }) BotRed else BotMuted,
                style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun Ihg3WalletMirrorCard() {
    val context = LocalContext.current
    val prefs = remember { PrefsAndroid.from(context) }
    val api = remember(prefs.apiKey, prefs.apiSecret, prefs.environment) {
        BybitApi(prefs.apiKey, prefs.apiSecret, prefs.environment)
    }
    var overview by remember { mutableStateOf<BybitPortfolio.Overview?>(null) }
    var updatedAt by remember { mutableStateOf(0L) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(prefs.apiKey, prefs.apiSecret, prefs.environment) {
        if (prefs.apiKey.isBlank()) return@LaunchedEffect
        while (isActive) {
            val result = api.walletOverview()
            if (result != null) {
                overview = result
                updatedAt = System.currentTimeMillis()
                failed = false
            } else failed = true
            delay(60_000L)
        }
    }
    BotCardBlock("Зеркало портфеля Bybit", "read-only · приватный баланс аккаунта · обновление 60 с", accent = BotBlue) {
        val w = overview
        if (prefs.apiKey.isBlank()) {
            Text("Для зеркала аккаунта нужны API-ключи с правом чтения. Публичному сканеру рынка они не нужны.",
                color = BotMuted, style = MaterialTheme.typography.bodySmall)
        } else if (w == null) {
            Text(if (failed) "Не удалось получить приватный баланс · повтор через 60 с" else "Получение баланса Bybit…",
                color = if (failed) BotOrange else BotMuted, style = MaterialTheme.typography.bodySmall)
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Ihg3MetricTile("Эквити", "%.2f USDT".format(w.totalEquity), BotBlue, Modifier.weight(1f))
                Ihg3MetricTile("Доступно", "%.2f".format(w.totalAvailable), BotGreen, Modifier.weight(1f))
                Ihg3MetricTile("Маржа", "%.2f%%".format(w.marginUsagePct),
                    if (w.marginUsagePct > 50) BotOrange else BotMuted, Modifier.weight(1f))
            }
            Spacer(Modifier.height(8.dp))
            Text("Источник: Bybit wallet-balance · ${if (updatedAt > 0) "обновлено ${ageText(System.currentTimeMillis() - updatedAt)} назад" else "ожидание замера"}" +
                if (failed) " · последний успешный снимок" else "",
                color = if (failed) BotOrange else BotMuted, style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable
private fun Ihg3BotPortfolioCard(portfolio: Ihg3Portfolio, states: List<Ihg3State>) {
    BotCardBlock("Портфель ботов", "SIM-эквити и риск только контура IHG-3", accent = BotPurple) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Ihg3MetricTile("Эквити", "%.2f USDT".format(portfolio.equity), BotPurple, Modifier.weight(1f))
            Ihg3MetricTile("Свободно", "%.2f".format(portfolio.available), BotBlue, Modifier.weight(1f))
            Ihg3MetricTile("В марже", "%.2f".format(portfolio.marginUsed), BotOrange, Modifier.weight(1f))
        }
        Spacer(Modifier.height(8.dp))
        Text("Позиции ${portfolio.positions} · монеты ${states.size} · " +
            "плавающий PnL ${usd(states.sumOf { it.floatingPnl })} USDT",
            color = pnlColor(states.sumOf { it.floatingPnl }), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun Ihg3MetricTile(label: String, value: String, color: Color, modifier: Modifier = Modifier) {
    Surface(modifier, color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.28f),
        shape = MaterialTheme.shapes.medium) {
        Column(Modifier.padding(horizontal = 8.dp, vertical = 9.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(label.uppercase(), color = BotMuted, style = MaterialTheme.typography.labelSmall,
                textAlign = TextAlign.Center, maxLines = 1)
            Spacer(Modifier.height(3.dp))
            Text(value, color = color, fontWeight = FontWeight.Bold,
                style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center, maxLines = 1)
        }
    }
}

@Composable
private fun Ihg3StatsHeader(states: List<Ihg3State>) {
    val rounds = states.flatMap { it.recentRounds }
    val wins = rounds.count { it.netPnl > 0 }
    val profit = rounds.filter { it.netPnl > 0 }.sumOf { it.netPnl }
    val loss = -rounds.filter { it.netPnl < 0 }.sumOf { it.netPnl }
    val profitFactor = if (loss > 0) profit / loss else if (profit > 0) Double.POSITIVE_INFINITY else 0.0
    val net = states.sumOf { it.statisticsRealizedPnl() }
    val floating = states.sumOf { it.floatingPnl }
    Card(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, BotPurple.copy(alpha = 0.35f))) {
        Column(Modifier.padding(14.dp)) {
            Text("РЕЗУЛЬТАТИВНОСТЬ", color = BotPurple, fontWeight = FontWeight.Bold,
                style = MaterialTheme.typography.labelLarge, letterSpacing = 1.sp)
            Text("Нетто после комиссий, проскальзывания и funding", color = BotMuted,
                style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.Bottom) {
                Column(Modifier.weight(1f)) {
                    Text("РЕАЛИЗОВАННЫЙ PNL", color = BotMuted, style = MaterialTheme.typography.labelSmall)
                    Text("${usd(net)} USDT", color = pnlColor(net), fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.headlineSmall)
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text("СЕГОДНЯ", color = BotMuted, style = MaterialTheme.typography.labelSmall)
                    Text(usd(states.sumOf { it.dayNetPnl }), color = pnlColor(states.sumOf { it.dayNetPnl }),
                        fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
                }
            }
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Ihg3MetricTile("PF", when { profitFactor.isInfinite() -> "∞"; rounds.isEmpty() -> "—"; else -> "%.2f".format(profitFactor) },
                    if (profitFactor >= 1.3) BotGreen else BotOrange, Modifier.weight(1f))
                Ihg3MetricTile("Win rate", if (rounds.isEmpty()) "—" else "%.1f%%".format(wins * 100.0 / rounds.size),
                    BotGreen, Modifier.weight(1f))
                Ihg3MetricTile("Корзины", rounds.size.toString(), BotBlue, Modifier.weight(1f))
                Ihg3MetricTile("Плавающий", usd(floating), pnlColor(floating), Modifier.weight(1f))
            }
            Spacer(Modifier.height(8.dp))
            Text("Реализованный + плавающий от точки очистки: ${usd(net + floating)} USDT",
                color = pnlColor(net + floating), fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(6.dp))
            Text("Комиссии %.2f · funding %.2f USDT".format(
                states.sumOf { it.statisticsFeesPaid() }, states.sumOf { it.statisticsFundingPnl() }),
                color = BotMuted, style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(6.dp))
            Text("Порог эпохи: EV ≥ +0.10R · PF ≥ 1.3 · n ≥ 100. " +
                if (rounds.size < 100) "Наблюдений ${rounds.size}/100; LIVE закрыт."
                else if (profitFactor < 1.3) "PF ниже порога; LIVE закрыт."
                else "PF и n пройдены; EV(R) требует отдельной проверки.",
                color = BotMuted, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun Ihg3KernelCard(states: List<Ihg3State>, manager: Ihg3Manager) {
    val scannerStatus by manager.scanner().status.collectAsState()
    val errors = states.count { it.tickError.isNotBlank() }
    BotCardBlock("Состояние ядра IHG-3", "GCX_FIXED_GRID_NO_HEDGE_V1 · прежние открытые сессии сохранены до flat",
        "kernel", "kernel", { }, BotBlue) {
        Text("Работают ${states.count { it.running }}/${states.size} · ошибки такта $errors · " +
            if (scannerStatus.trafficZero) "сканер T4 · трафик 0" else "заданий ${scannerStatus.tasks.size}",
            color = if (errors > 0) BotRed else BotMuted)
        Text("Новые сессии: фиксированный диапазон по закрытым 15m, стартовая LONG/SHORT-позиция с taker-учётом, " +
            "положительный нетто уровня и отсутствие delta-hedge. Защитные лимиты закрывают риск без автоперезапуска.",
            color = BotMuted, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun Ihg3BotCard(config: Ihg3Config, manager: Ihg3Manager, events: List<String>) {
    val scope = rememberCoroutineScope()
    var commandError by remember(config.id) { mutableStateOf("") }
    var confirmStatsClear by remember(config.id) { mutableStateOf(false) }
    var statsClearBusy by remember(config.id) { mutableStateOf(false) }
    val flow = remember(config.id, config) { manager.statesOf(config.id) } ?: return
    val engineState by flow.collectAsState()
    val scanner = remember { manager.scanner() }
    val snapshot by remember(config.id) { scanner.snapshotFlow(config.id) }.collectAsState()
    val tick by produceState(0L) { while (true) { value = System.currentTimeMillis(); delay(1000) } }
    var section by remember(config.id) { mutableStateOf("График") }
    val price = snapshot?.price?.takeIf { it > 0 } ?: engineState.lastPrice
    val priceMs = snapshot?.priceAtMs?.takeIf { it > 0 } ?: engineState.lastPriceMs
    val age = if (priceMs > 0) tick - priceMs else -1L
    val fresh = engineState.running && age in 0..15_000L
    val state = engineState.copy(lastPrice = price, lastPriceMs = priceMs,
        chartCandles = snapshot?.candles1m ?: engineState.chartCandles)
    val hasBasket = state.legs.any { it.activeEntry || it.openPosition }
    val basketNet = state.basketRealized() + state.floatingPnl - state.grossExposure(price) * IHG3_TAKER
    val status = when {
        state.tickError.isNotBlank() -> "ОШИБКА"
        state.stopping -> "STOPPING"
        state.recoveryLegacy -> "RECOVERY"
        fresh -> "RUNNING"
        state.running -> "ЖДУ ТИК"
        else -> "STOPPED"
    }
    val statusColor = when {
        state.tickError.isNotBlank() -> IhgCoral
        fresh -> IhgAccent
        state.running -> IhgAmber
        else -> IhgMuted
    }
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = IhgBg),
        border = BorderStroke(1.dp, if (state.tickError.isNotBlank()) IhgCoral else IhgStroke),
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(config.symbol, color = IhgText, fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.titleLarge)
                    Text("IHG · ${state.gridMode} · ${state.phase.name}", color = IhgAccent,
                        style = MaterialTheme.typography.labelMedium)
                }
                Surface(color = IhgAmber.copy(alpha = 0.13f), shape = RoundedCornerShape(10.dp)) {
                    Text("SIM ${config.leverage}×", color = IhgAmber, fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                        style = MaterialTheme.typography.titleSmall)
                }
            }
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.Bottom) {
                Column(Modifier.weight(1f)) {
                    Text(pf(price), color = if (age in 0..15_000L) IhgText else IhgCoral,
                        fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.titleLarge)
                    Text(if (age >= 0) "тик ${ageText(age)} назад · VPS" else "цены нет · VPS",
                        color = IhgMuted, style = MaterialTheme.typography.labelSmall)
                }
                Text("● $status", color = statusColor, fontWeight = FontWeight.Bold,
                    style = MaterialTheme.typography.labelMedium)
            }
            if (state.tickError.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(state.tickError, color = IhgCoral, maxLines = 3, style = MaterialTheme.typography.bodySmall)
            }
            Spacer(Modifier.height(12.dp))
            Surface(color = IhgPanel, shape = RoundedCornerShape(14.dp)) {
                Row(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
                    Ihg3Value("КОРЗИНА НЕТТО", usd(basketNet), ihgPnlColor(basketNet), Modifier.weight(1f))
                    val statisticsPnl = state.statisticsRealizedPnl()
                    Ihg3Value("НАКОПЛЕННЫЙ", usd(statisticsPnl), ihgPnlColor(statisticsPnl), Modifier.weight(1f))
                    Ihg3Value("НОГИ / ЗАЯВКИ",
                        "${state.legs.count { it.openPosition }} / ${state.legs.count { it.activeEntry }}",
                        IhgText, Modifier.weight(1f))
                }
            }
            Spacer(Modifier.height(8.dp))
            Surface(color = IhgPanel, shape = RoundedCornerShape(14.dp)) {
                Column(Modifier.fillMaxWidth().padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(if (state.algorithm == IHG3_GCX_ALGORITHM) "ФИКСИРОВАННЫЙ GCX-ДИАПАЗОН" else "ПЛАВАЮЩИЙ ДИАПАЗОН · LEGACY",
                            color = IhgMuted, modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelSmall)
                        Ihg3Badge(config.gridSpacing, IhgAccent)
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(Modifier.fillMaxWidth()) {
                        Ihg3Value("НИЖНЯЯ L", pf(state.anchorL), IhgAccent, Modifier.weight(1f), alignStart = true)
                        Ihg3Value(if (state.algorithm == IHG3_GCX_ALGORITHM) "ЦЕНТР L/U" else "ЦЕНТР EMA20",
                            pf(state.bandCenter), IhgText, Modifier.weight(1f), alignStart = true)
                        Ihg3Value("ВЕРХНЯЯ U", pf(state.anchorS), IhgCoral, Modifier.weight(1f), alignStart = true)
                    }
                    Spacer(Modifier.height(6.dp))
                    Text("ATR14 ${pf(state.bandAtr)} · N=${state.sessionLevels.takeIf { it > 0 } ?: config.levels} · " +
                        "маржа ${"%.2f".format(state.sessionMargin.takeIf { it > 0 } ?: config.paperEquityUsdt)} USDT",
                        color = IhgMuted, style = MaterialTheme.typography.labelSmall)
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(state.scenario, color = if (state.lockSide != null || tick < state.knifeUntilMs) IhgAmber else IhgMuted,
                maxLines = 2, style = MaterialTheme.typography.bodySmall)
            if (!state.running && state.migrationNote.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(state.migrationNote, color = IhgCoral, maxLines = 3, style = MaterialTheme.typography.bodySmall)
            }
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val action = if (state.running) "stop" else "start"
                Button(
                    onClick = {
                        scope.launch {
                            commandError = RemotePanel.post("/api/ihg", mapOf("action" to action, "id" to config.id))
                                .exceptionOrNull()?.message ?: ""
                        }
                    },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(containerColor = IhgAccent, contentColor = IhgBg),
                ) { Text(if (state.running) "СТОП" else "СТАРТ", fontWeight = FontWeight.Bold) }
                OutlinedButton(
                    enabled = hasBasket,
                    onClick = {
                        scope.launch {
                            commandError = RemotePanel.post("/api/ihg", mapOf("action" to "close", "id" to config.id))
                                .exceptionOrNull()?.message ?: ""
                        }
                    },
                    modifier = Modifier.weight(1f),
                    border = BorderStroke(1.dp, if (hasBasket) IhgCoral else IhgStroke),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = IhgCoral),
                ) { Text("Закрыть") }
                TextButton(
                    enabled = state.legs.none { it.openPosition },
                    onClick = {
                        scope.launch {
                            commandError = RemotePanel.post("/api/ihg", mapOf("action" to "remove", "id" to config.id))
                                .exceptionOrNull()?.message ?: ""
                        }
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = IhgMuted),
                ) { Text("Удалить") }
            }
            if (commandError.isNotBlank()) Text(commandError, color = IhgCoral,
                maxLines = 3, style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                listOf("График", "Ноги", "Риск", "ИИ", "Параметры", "Данные").forEach { tab ->
                    Ihg3Segment(tab, section == tab, { section = tab })
                }
            }
            Spacer(Modifier.height(12.dp))
            when (section) {
                "График" -> IhgGridChart(state, config)
                "Ноги" -> {
                    Ihg3Side.entries.forEach { side ->
                        Ihg3SideCard(state, side, config)
                        Spacer(Modifier.height(8.dp))
                    }
                    Ihg3LockCard(state)
                }
                "Риск" -> {
                    val components = state.basketRounds().groupBy { it.component }
                        .mapValues { (_, rounds) -> rounds.sumOf { it.netPnl } }
                    Surface(color = IhgPanel, shape = RoundedCornerShape(14.dp)) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                            Text("РИСК И ЛИКВИДАЦИЯ", color = IhgAmber, fontWeight = FontWeight.Bold,
                                style = MaterialTheme.typography.labelMedium)
                            Text("Оценка полного закрытия: ${usd(basketNet)} USDT", color = ihgPnlColor(basketNet),
                                style = MaterialTheme.typography.bodyMedium)
                            Text("Max loss ${config.maxLossUsdt} USDT · дневной ${config.dailyLossPct}%",
                                color = IhgText, style = MaterialTheme.typography.bodySmall)
                            Text("Worst-case полной сетки: LONG ${"%.2f".format(state.riskLongUsdt)} / SHORT ${"%.2f".format(state.riskShortUsdt)} USDT",
                                color = if (maxOf(state.riskLongUsdt, state.riskShortUsdt) > config.maxLossUsdt) IhgCoral else IhgAccent,
                                style = MaterialTheme.typography.bodySmall)
                            Text("Пик корзины ${usd(state.campaignPeakPnl)} · max DD ${config.maxDrawdownUsdt} · campaign TP ${config.campaignTakeProfitUsdt}",
                                color = IhgMuted, style = MaterialTheme.typography.bodySmall)
                            Text("Стоп-границы ${pf(state.disasterL)}…${pf(state.disasterS)}" +
                                if (state.algorithm == IHG3_GCX_ALGORITHM) " · без breakout-hedge" else " · 3 закрытые 1m",
                                color = IhgMuted, style = MaterialTheme.typography.bodySmall)
                            Text(if (state.algorithm == IHG3_GCX_ALGORITHM)
                                "Hedge отключён · стартовая позиция=${state.gcxInitialized} · " +
                                    (if (state.stopping) "STOPPING" else "ACTIVE")
                                else "Hedge ${state.lockSide ?: "нет"} · armed=${state.lockArmed} · 15m=${state.stable15m} · " +
                                    (if (state.stopping) "STOPPING" else if (state.recoveryLegacy) "RECOVERY" else "ACTIVE"),
                                color = IhgMuted, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text("PnL корзины по компонентам: " + listOf("GRID", "HEDGE", "STOP", "RECENTER").joinToString(" · ") {
                        "$it ${usd(components[it] ?: 0.0)}"
                    }, color = IhgMuted, style = MaterialTheme.typography.labelSmall)
                    Spacer(Modifier.height(8.dp))
                    if (state.riskBlocks.isEmpty()) Text("● Активных запретов нет", color = IhgAccent)
                    else state.riskBlocks.takeLast(8).forEach {
                        Text("• $it", color = IhgAmber, maxLines = 3, style = MaterialTheme.typography.bodySmall)
                    }
                    if (state.migrationNote.isNotBlank()) Text(state.migrationNote, color = IhgAmber,
                        maxLines = 3, style = MaterialTheme.typography.labelSmall)
                }
                "ИИ" -> Ihg3AdvisorPanel(config, manager, state)
                "Параметры" -> {
                    Text("Изменения применяются на VPS. Открытый риск задним числом не пересчитывается.",
                        color = IhgMuted, style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(8.dp))
                    Ihg3ConfigEditor(config, manager)
                }
                "Данные" -> {
                    IhgCoinScannerPanel(config.id)
                    Spacer(Modifier.height(8.dp))
                    Row(Modifier.fillMaxWidth()) {
                        Ihg3Value("PF", ihg3ProfitFactorText(state), IhgText, Modifier.weight(1f), alignStart = true)
                        Ihg3Value("КОМИССИИ", "%.4f".format(state.statisticsFeesPaid()), IhgText, Modifier.weight(1f), alignStart = true)
                        Ihg3Value("FUNDING", "%.4f".format(state.statisticsFundingPnl()), IhgText, Modifier.weight(1f), alignStart = true)
                    }
                    Spacer(Modifier.height(12.dp))
                    OutlinedButton(
                        onClick = { confirmStatsClear = true },
                        modifier = Modifier.fillMaxWidth(),
                        border = BorderStroke(1.dp, IhgStroke),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = IhgText),
                    ) { Text("Очистить статистику") }
                    Text("Удаляются только закрытые записи и журнал сделок. Позиции, заявки, equity и риск-лимиты сохраняются.",
                        color = IhgMuted, maxLines = 3, style = MaterialTheme.typography.labelSmall)
                    Spacer(Modifier.height(8.dp))
                    Text("ЖУРНАЛ · ${state.recentRounds.size} закрытых записей", color = IhgMuted,
                        style = MaterialTheme.typography.labelSmall)
                    Spacer(Modifier.height(6.dp))
                    if (events.isEmpty()) Text("Событий пока нет", color = IhgMuted)
                    else events.takeLast(8).asReversed().forEach {
                        Text(it, color = IhgMuted, maxLines = 3, style = MaterialTheme.typography.bodySmall)
                        Spacer(Modifier.height(5.dp))
                    }
                    if (confirmStatsClear) {
                        AlertDialog(
                            onDismissRequest = { if (!statsClearBusy) confirmStatsClear = false },
                            title = { Text("Очистить накопленную статистику?") },
                            text = {
                                Text("Начнётся новая аналитическая серия ${config.symbol}. Открытые позиции, активные заявки, equity, дневной убыток и риск-лимиты не изменятся. Бот не будет запущен или остановлен.",
                                    maxLines = 7)
                            },
                            confirmButton = {
                                TextButton(enabled = !statsClearBusy, onClick = {
                                    scope.launch {
                                        statsClearBusy = true
                                        commandError = RemotePanel.post("/api/ihg",
                                            mapOf("action" to "clear-stats", "id" to config.id))
                                            .exceptionOrNull()?.message ?: ""
                                        statsClearBusy = false
                                        if (commandError.isBlank()) confirmStatsClear = false
                                    }
                                }) { Text(if (statsClearBusy) "Очистка…" else "Подтвердить очистку") }
                            },
                            dismissButton = {
                                TextButton(enabled = !statsClearBusy,
                                    onClick = { confirmStatsClear = false }) { Text("Отмена") }
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun Ihg3AdvisorPanel(config: Ihg3Config, manager: Ihg3Manager, state: Ihg3State) {
    val botId = config.id
    val scope = rememberCoroutineScope()
    var busy by remember(botId) { mutableStateOf(false) }
    var saving by remember(botId) { mutableStateOf(false) }
    var error by remember(botId) { mutableStateOf("") }
    var message by remember(botId) { mutableStateOf("") }
    var advice by remember(botId) { mutableStateOf<JSONObject?>(null) }
    var draft by remember(botId, manager) { mutableStateOf<Ihg3Draft?>(null) }
    Surface(color = IhgPanel, shape = RoundedCornerShape(14.dp), border = BorderStroke(1.dp, IhgStroke)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("ИИ-КОНФИГУРАТОР · РУЧНОЕ СОХРАНЕНИЕ", color = IhgAccent, fontWeight = FontWeight.Bold,
                style = MaterialTheme.typography.labelMedium)
            Text("Локальный детерминированный расчёт предлагает полный проект. Внешняя LLM — только необязательное второе мнение. " +
                "Ничего не сохраняется и не исполняется без вашей отдельной команды.",
                color = IhgMuted, style = MaterialTheme.typography.bodySmall)
            if (config.directionAuto || state.autoTargetMode.isNotBlank()) {
                Text("Сейчас: фактически ${state.gridMode} · цель ${state.autoTargetMode.ifBlank { state.gridMode }} · " +
                    (if (state.autoEntriesAllowed) "входы разрешены" else "WAIT, входы запрещены"),
                    color = if (state.autoEntriesAllowed) IhgAccent else IhgAmber,
                    style = MaterialTheme.typography.bodySmall)
                if (state.autoDirectionReason.isNotBlank()) Text(state.autoDirectionReason,
                    color = IhgMuted, maxLines = 6, style = MaterialTheme.typography.bodySmall)
            }
            Button(enabled = !busy && !saving, onClick = {
                scope.launch {
                    busy = true; error = ""; message = ""
                    val result = RemotePanel.postForJson("/api/ihg", mapOf("action" to "advise", "id" to botId))
                    val received = result.getOrNull()?.optJSONObject("advice")
                    advice = received
                    draft = received?.optJSONObject("proposedConfig")?.let { proposed ->
                        runCatching {
                            Ihg3Draft(com.cryptobot.app.engine.ihg3ConfigFromJson(proposed)
                                .copy(id = config.id, symbol = config.symbol, paperMode = true))
                        }.getOrNull()
                    }
                    error = result.exceptionOrNull()?.message
                        ?: if (received == null || draft == null) "Сервер не вернул валидный полный проект" else ""
                    busy = false
                }
            }, colors = ButtonDefaults.buttonColors(containerColor = IhgAccent, contentColor = IhgBg)) {
                Text(if (busy) "РАСЧЁТ…" else "Настроить параметры с ИИ")
            }
            if (error.isNotBlank()) Text(error, color = IhgCoral, maxLines = 4,
                style = MaterialTheme.typography.bodySmall)
            advice?.let { a ->
                Text(a.optString("summary"), color = IhgText, maxLines = 8,
                    style = MaterialTheme.typography.bodyMedium)
                Text(a.optString("market"), color = IhgMuted, maxLines = 6,
                    style = MaterialTheme.typography.bodySmall)
                Text("AUTO ${a.optString("regimeMode", "NEUTRAL")} · " +
                    (if (a.optBoolean("entriesAllowed")) "входы разрешены" else "WAIT, новые входы запрещены"),
                    color = if (a.optBoolean("entriesAllowed")) IhgAccent else IhgAmber,
                    style = MaterialTheme.typography.bodySmall)
                Text(a.optString("regimeReason"), color = IhgMuted, maxLines = 7,
                    style = MaterialTheme.typography.bodySmall)
                Text("Риск после AUTO-RISK: LONG ${"%.2f".format(a.optDouble("riskLong"))} / " +
                    "SHORT ${"%.2f".format(a.optDouble("riskShort"))} USDT · проект " +
                    (if (a.optBoolean("proposalValid")) "численно валиден" else "только для просмотра"),
                    color = IhgAmber, maxLines = 4, style = MaterialTheme.typography.bodySmall)
                a.optJSONObject("gcx")?.let { g ->
                    Text("Предстартовый GCX-расчёт: стартовых ордеров ${g.optInt("initialOrders")} · " +
                        "Q ${"%.8f".format(g.optDouble("initialQty"))} · номинал ${"%.2f".format(g.optDouble("initialNotionalUsdt"))} USDT · " +
                        "маржа ${"%.2f".format(g.optDouble("initialMarginUsdt"))} USDT",
                        color = IhgText, maxLines = 5, style = MaterialTheme.typography.bodySmall)
                    Text("Минимальный нетто уровня ${"%.4f".format(g.optDouble("minCycleNetUsdt"))} USDT · ${g.optString("reason")}",
                        color = if (g.optBoolean("valid")) IhgAccent else IhgCoral,
                        maxLines = 5, style = MaterialTheme.typography.bodySmall)
                }
                jsonStrings(a, "changes").forEach {
                    Text("Было → Предложено: $it", color = IhgAccent, maxLines = 4,
                        style = MaterialTheme.typography.bodySmall)
                }
                jsonStrings(a, "warnings").forEach {
                    Text("Риск: $it", color = IhgCoral, maxLines = 6, style = MaterialTheme.typography.bodySmall)
                }
                jsonStrings(a, "suggestions").forEach {
                    Text("• $it", color = IhgMuted, maxLines = 6, style = MaterialTheme.typography.bodySmall)
                }
                a.optJSONObject("external")?.let { external ->
                    Text("Внешняя LLM: ${external.optString("status")}", color = IhgMuted,
                        style = MaterialTheme.typography.labelSmall)
                    external.optString("text").take(6_000).takeIf { it.isNotBlank() }?.let {
                        Text(it, color = IhgText, maxLines = 24, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            draft?.let { current ->
                Text("РЕДАКТИРУЕМЫЙ ПРОЕКТ · ЕЩЁ НЕ СОХРАНЁН", color = IhgAmber,
                    fontWeight = FontWeight.Bold, style = MaterialTheme.typography.labelMedium)
                Text("Проверьте и при необходимости измените любые параметры. При открытой корзине проект применится только после естественного flat.",
                    color = IhgMuted, maxLines = 4, style = MaterialTheme.typography.bodySmall)
                Ihg3Fields(current, includeSymbol = false)
                Button(enabled = !saving && !busy, onClick = {
                    val updated = current.config(config.id)
                    scope.launch {
                        saving = true; error = ""; message = ""
                        val result = RemotePanel.post("/api/ihg", mapOf("action" to "update", "id" to config.id),
                            com.cryptobot.app.engine.ihg3ConfigToJson(updated))
                        message = result.fold({ "Проект сохранён на VPS · бот не запускался и не останавливался" },
                            { it.message ?: "Ошибка сохранения" })
                        saving = false
                    }
                }, modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = IhgAccent, contentColor = IhgBg)) {
                    Text(if (saving) "СОХРАНЕНИЕ…" else "Сохранить на сервер", fontWeight = FontWeight.Bold)
                }
            }
            if (message.isNotBlank()) Text(message, color = IhgAccent, maxLines = 4,
                style = MaterialTheme.typography.bodySmall)
        }
    }
}

private fun jsonStrings(root: JSONObject, key: String): List<String> {
    val array = root.optJSONArray(key) ?: return emptyList()
    return (0 until array.length()).map { array.optString(it) }.filter { it.isNotBlank() }.take(12)
}

private val IhgBg = Color(0xFF0A1A1D)
private val IhgPanel = Color(0xFF10262A)
private val IhgSelected = Color(0xFF35474C)
private val IhgStroke = Color(0xFF294247)
private val IhgAccent = Color(0xFF43E58B)
private val IhgCoral = Color(0xFFF27D85)
private val IhgAmber = Color(0xFFF0B90B)
private val IhgText = Color(0xFFF2F5F4)
private val IhgMuted = Color(0xFF93A7AA)

private fun ihgPnlColor(value: Double): Color = when {
    value > 0.004 -> IhgAccent
    value < -0.004 -> IhgCoral
    else -> IhgMuted
}

@Composable
private fun Ihg3Badge(text: String, color: Color) {
    Surface(color = color.copy(alpha = 0.12f), shape = RoundedCornerShape(7.dp)) {
        Text(text, color = color, fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
            style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun Ihg3Value(label: String, value: String, color: Color, modifier: Modifier = Modifier,
    alignStart: Boolean = false) {
    Column(modifier, horizontalAlignment = if (alignStart) Alignment.Start else Alignment.CenterHorizontally) {
        Text(label, color = IhgMuted, maxLines = 1, style = MaterialTheme.typography.labelSmall)
        Spacer(Modifier.height(3.dp))
        Text(value, color = color, maxLines = 1, fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun Ihg3Segment(text: String, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = RoundedCornerShape(10.dp),
        color = if (selected) IhgSelected else IhgPanel,
        border = if (selected) null else BorderStroke(1.dp, IhgStroke),
    ) {
        Text(text, color = if (selected) IhgText else IhgMuted,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
            style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
private fun Ihg3SideCard(state: Ihg3State, side: Ihg3Side, config: Ihg3Config) {
    val grid = state.activeLegs(side).filter { !it.isLock }
    val open = grid.filter { it.openPosition }
    val qty = open.sumOf { it.qty }
    val avg = if (qty > 0) open.sumOf { it.fillPrice * it.qty } / qty else 0.0
    val floating = open.sumOf {
        (if (side == Ihg3Side.LONG) state.lastPrice - it.fillPrice else it.fillPrice - state.lastPrice) * it.qty
    }
    val n = state.sessionLevels.takeIf { it > 0 } ?: config.levels
    Surface(color = IhgPanel, shape = RoundedCornerShape(14.dp), border = BorderStroke(1.dp, IhgStroke)) {
        Column(Modifier.padding(10.dp)) {
            Text("GRID ${if (side == Ihg3Side.LONG) "LONG" else "SHORT"} · ${open.size}/$n ног",
                fontWeight = FontWeight.Bold, color = if (side == Ihg3Side.LONG) BotGreen else BotRed)
            Text("Диапазон ${pf(state.anchorL)}…${pf(state.anchorS)} · пробой ${pf(if (side == Ihg3Side.LONG) state.disasterL else state.disasterS)}",
                color = IhgMuted, style = MaterialTheme.typography.labelSmall)
            Text("Q ${"%.8f".format(qty)} · avg ${pf(avg)} · плавающий ${usd(floating)} USDT",
                color = pnlColor(floating), style = MaterialTheme.typography.bodySmall)
            grid.sortedBy { it.level }.forEach { leg ->
                val entry = if (leg.openPosition) leg.fillPrice else leg.limitPrice
                val notional = entry * leg.qty
                val margin = notional / (state.sessionLeverage.takeIf { it > 0 } ?: config.leverage)
                val expectedNet = if (state.algorithm == IHG3_GCX_ALGORITHM)
                    Ihg3Gcx.cycleNet(side, entry, leg.tpPrice, leg.qty, leg.gcxInitial)
                    else Ihg3Grid.economicRoundNet(side, entry, leg.tpPrice, leg.qty)
                Text("L${leg.level + 1} · ${leg.status}${if (leg.gcxInitial) " · TAKER СТАРТ" else ""} · вход ${pf(entry)} · TP ${pf(leg.tpPrice)} · Q ${"%.8f".format(leg.qty)}",
                    color = if (leg.openPosition) IhgAmber else IhgMuted, maxLines = 2, style = MaterialTheme.typography.labelSmall)
                Text("номинал ${"%.2f".format(notional)} · маржа ${"%.2f".format(margin)} USDT · " +
                    "TP нетто ≈${"%.2f".format(expectedNet)} USDT",
                    color = IhgMuted, style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

@Composable
private fun Ihg3LockCard(state: Ihg3State) {
    val side = state.lockSide
    val leg = side?.let { state.openLockLeg(it) }
    Surface(color = IhgPanel, shape = RoundedCornerShape(14.dp), border = BorderStroke(1.dp, IhgStroke)) {
        Column(Modifier.padding(10.dp)) {
            Text(if (state.algorithm == IHG3_GCX_ALGORITHM) "GCX · БЕЗ DELTA-HEDGE" else "DELTA-HEDGE · LEGACY",
                fontWeight = FontWeight.Bold, color = IhgAccent)
            if (state.algorithm == IHG3_GCX_ALGORITHM) {
                Text("Не используется. Убыточные серии taker hedge/unwind в новую сессию не переносятся; остаются только grid-TP и заданные защитные стопы.",
                    color = IhgMuted, maxLines = 4, style = MaterialTheme.typography.bodySmall)
            } else if (side == null || leg == null) {
                Text("Нет. После трёх 1m за порогом откроется только на чистый дисбаланс LONG−SHORT.",
                    color = IhgMuted, style = MaterialTheme.typography.bodySmall)
            } else {
                Text("$side · вход ${pf(state.lockEntry)} · остаток Q ${"%.8f".format(leg.qty)} · исходный Q ${"%.8f".format(state.lockPeakPct)}",
                    color = if (side == Ihg3Side.LONG) IhgAccent else IhgCoral,
                    style = MaterialTheme.typography.bodySmall)
                Text("armed=${state.lockArmed} · спокойных 15m=${state.stable15m} · " +
                    "выход reduce-only по 25% каждые 10 с после возврата в диапазон или четырёх 15m",
                    color = IhgMuted, style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

private fun BotGold() = Color(0xFFF7A600)

private class Ihg3Draft(private val original: Ihg3Config) {
    var symbol by mutableStateOf(original.symbol)
    var gridStyle by mutableStateOf(original.gridStyle)
    var gridMode by mutableStateOf(original.gridMode)
    var directionAuto by mutableStateOf(original.directionAuto)
    var equity by mutableStateOf(original.paperEquityUsdt.toString())
    var marginPerLeg by mutableStateOf(
        (original.marginPerLegUsdt.takeIf { it > 0 }
            ?: original.paperEquityUsdt / (2.0 * original.levels.coerceAtLeast(1))).toString())
    var baseQtyPerLeg by mutableStateOf(original.baseQtyPerLeg.toString())
    var autoRiskSizing by mutableStateOf(original.autoRiskSizing)
    var gridSpacing by mutableStateOf(original.gridSpacing)
    var leverage by mutableStateOf(original.leverage.toString())
    var levels by mutableStateOf(original.levels.toString())
    var bandAtr by mutableStateOf(original.bandAtrMult.toString())
    var breakoutAtr by mutableStateOf(original.breakoutAtrMult.toString())
    var activation by mutableStateOf(original.activationPrice.toString())
    var maxLoss by mutableStateOf(original.maxLossUsdt.toString())
    var dailyLoss by mutableStateOf(original.dailyLossPct.toString())
    var closeOnStop by mutableStateOf(original.closeOnStop)
    var followMode by mutableStateOf(original.followMode)
    var followUpLimit by mutableStateOf(original.followUpLimit.toString())
    var followDownLimit by mutableStateOf(original.followDownLimit.toString())
    var trailingExit by mutableStateOf(original.trailingExit)
    var trailingPct by mutableStateOf(original.trailingPct.toString())
    var reinvest by mutableStateOf(original.reinvest)
    var campaignTakeProfit by mutableStateOf(original.campaignTakeProfitUsdt.toString())
    var maxDrawdown by mutableStateOf(original.maxDrawdownUsdt.toString())
    var stopAbove by mutableStateOf(original.stopAbovePrice.toString())
    var stopBelow by mutableStateOf(original.stopBelowPrice.toString())
    var stopInNeutral by mutableStateOf(original.stopInNeutral)
    fun config(id: String): Ihg3Config = original.copy(
        id = id, symbol = symbol.trim().uppercase(), paperMode = true, gridMode = gridMode,
        directionAuto = directionAuto, paperEquityUsdt = equity.num(1000.0), marginPerLegUsdt = marginPerLeg.num(0.0),
        baseQtyPerLeg = baseQtyPerLeg.num(0.0), autoRiskSizing = autoRiskSizing, gridSpacing = gridSpacing,
        leverage = leverage.num(5.0).toInt(), levels = levels.num(8.0).toInt(),
        bandAtrMult = bandAtr.num(2.0), breakoutAtrMult = breakoutAtr.num(0.5),
        activationPrice = activation.num(0.0), maxLossUsdt = maxLoss.num(100.0),
        dailyLossPct = dailyLoss.num(1.0), closeOnStop = closeOnStop,
        followMode = followMode, followUpLimit = followUpLimit.num(0.0), followDownLimit = followDownLimit.num(0.0),
        trailingExit = trailingExit, trailingPct = trailingPct.num(0.5), reinvest = reinvest,
        campaignTakeProfitUsdt = campaignTakeProfit.num(0.0), maxDrawdownUsdt = maxDrawdown.num(0.0),
        stopAbovePrice = stopAbove.num(0.0), stopBelowPrice = stopBelow.num(0.0),
        stopInNeutral = stopInNeutral, gridStyle = gridStyle, algorithm = original.algorithm,
    ).normalized()
}
private fun String.num(fallback: Double) = replace(",", ".").toDoubleOrNull() ?: fallback

@Composable
private fun Ihg3Switch(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(label, modifier = Modifier.weight(1f), color = IhgMuted, style = MaterialTheme.typography.bodySmall)
        Switch(checked = checked, onCheckedChange = onChange,
            colors = SwitchDefaults.colors(checkedTrackColor = IhgAccent, checkedThumbColor = IhgBg,
                uncheckedTrackColor = IhgSelected, uncheckedThumbColor = IhgMuted))
    }
}

@Composable
private fun Ihg3Fields(draft: Ihg3Draft, includeSymbol: Boolean, availableSymbols: List<String> = emptyList()) {
    if (includeSymbol) {
        OutlinedTextField(
            value = draft.symbol,
            onValueChange = { draft.symbol = it.uppercase().filter { c -> c.isLetterOrDigit() } },
            label = { Text("Символ USDT-перпа Bybit") }, placeholder = { Text("BTCUSDT") },
            modifier = Modifier.fillMaxWidth(), singleLine = true, shape = RoundedCornerShape(12.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = IhgPanel, unfocusedContainerColor = IhgPanel,
                focusedBorderColor = IhgAccent, unfocusedBorderColor = IhgStroke,
                focusedTextColor = IhgText, unfocusedTextColor = IhgText,
                focusedLabelColor = IhgAccent, unfocusedLabelColor = IhgMuted, cursorColor = IhgAccent))
        val matches = remember(draft.symbol, availableSymbols) {
            val query = draft.symbol.trim().uppercase()
            if (query.isBlank()) emptyList()
            else availableSymbols.filter { it.startsWith(query) && it != query }.take(8)
        }
        if (matches.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                matches.forEach { symbol ->
                    OutlinedButton(onClick = { draft.symbol = symbol }) {
                        Text(symbol, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        Spacer(Modifier.height(6.dp))
    }
    Text(if (draft.gridStyle == "GCX")
        "GCX FIXED GRID: фактические экстремумы закрытых 15m + ATR-буфер. LONG/SHORT создают стартовую позицию " +
        "из marketable уровней с taker-издержками; диапазон не переносится, delta-hedge отсутствует. TP — соседний уровень с положительным нетто."
        else "Прежняя сессия: диапазон C=EMA20(15m), A=ATR14(15m), L=C−mA, U=C+mA. " +
        "Открытый риск сохраняется до естественного flat; новые сессии используют GCX.",
        color = IhgMuted, maxLines = 6, style = MaterialTheme.typography.bodySmall)
    Spacer(Modifier.height(6.dp))
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf("NEUTRAL", "LONG", "SHORT").forEach { mode ->
            Ihg3Segment(mode, draft.gridMode == mode, { draft.gridMode = mode }, Modifier.weight(1f))
        }
    }
    Ihg3Switch(if (draft.gridStyle == "GCX") "Необязательный AUTO-фильтр направления 1H/4H"
        else "AUTO-направление по закрытым 1H/4H с защитным WAIT", draft.directionAuto) {
        draft.directionAuto = it
    }
    if (draft.directionAuto) Text("Выбор LONG/SHORT/NEUTRAL выше — стартовый режим до первого AUTO-расчёта. " +
        "Смена фактической сессии только на flat; при нехватке данных новые входы запрещены. Это фильтр, а не доказанный прогноз прибыли.",
        color = IhgMuted, maxLines = 5, style = MaterialTheme.typography.bodySmall)
    else if (draft.gridStyle == "GCX") Text("Без AUTO-фильтра режим остаётся ручным; автонастройка рассчитывает диапазон, N, стартовую позицию и издержки, но не угадывает направление.",
        color = IhgMuted, maxLines = 4, style = MaterialTheme.typography.bodySmall)
    Spacer(Modifier.height(6.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf("LOG", "LINEAR").forEach { spacing ->
            Ihg3Segment(spacing, draft.gridSpacing == spacing, { draft.gridSpacing = spacing }, Modifier.weight(1f))
        }
    }
    Spacer(Modifier.height(6.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.weight(1f)) { NumField("Маржа SIM-сессии, USDT", draft.equity) { draft.equity = it } }
        Box(Modifier.weight(1f)) { NumField("Маржа ноги, USDT", draft.marginPerLeg) { draft.marginPerLeg = it } }
    }
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text("AUTO-RISK: уменьшать ногу до maxLoss (лимит не повышается)", modifier = Modifier.weight(1f),
            color = IhgMuted, style = MaterialTheme.typography.bodySmall)
        Switch(checked = draft.autoRiskSizing, onCheckedChange = { draft.autoRiskSizing = it },
            colors = SwitchDefaults.colors(checkedTrackColor = IhgAccent, checkedThumbColor = IhgBg,
                uncheckedTrackColor = IhgSelected, uncheckedThumbColor = IhgMuted))
    }
    NumField("Размер ноги в базовой монете (0=по марже)", draft.baseQtyPerLeg) { draft.baseQtyPerLeg = it }
    if (draft.baseQtyPerLeg.num(0.0) > 0) Text("Base qty имеет приоритет над маржой ноги; плечо используется для учёта маржи позиции.",
        color = IhgAmber, style = MaterialTheme.typography.bodySmall)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.weight(1f)) { NumField("Плечо × (максимум Bybit)", draft.leverage) { draft.leverage = it } }
        Box(Modifier.weight(1f)) { NumField("Интервалы N (2–20)", draft.levels) { draft.levels = it } }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.weight(1f)) { NumField(if (draft.gridStyle == "GCX") "ATR-буфер диапазона ×" else "Границы, ×ATR", draft.bandAtr) { draft.bandAtr = it } }
        Box(Modifier.weight(1f)) { NumField("Стоп за L/U, ×ATR", draft.breakoutAtr) { draft.breakoutAtr = it } }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.weight(1f)) { NumField("Цена активации (0=сразу)", draft.activation) { draft.activation = it } }
        Box(Modifier.weight(1f)) { NumField("Max loss бота, USDT", draft.maxLoss) { draft.maxLoss = it } }
    }
    NumField("Дневной лимит убытка, %", draft.dailyLoss) { draft.dailyLoss = it }
    Spacer(Modifier.height(6.dp))
    if (draft.gridStyle == "GCX") {
        draft.followMode = "OFF"
        Text("Диапазон FIXED/OFF: перенос и платное закрытие ради recenter отключены.",
            color = IhgMuted, style = MaterialTheme.typography.bodySmall)
    } else {
        Text("Follow диапазона: без принудительного закрытия позиций и без торговой комиссии за перенос.",
            color = IhgMuted, style = MaterialTheme.typography.bodySmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("OFF", "FLAT_ONLY").forEach { mode ->
                Ihg3Segment(mode, draft.followMode == mode, { draft.followMode = mode }, Modifier.weight(1f))
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.weight(1f)) { NumField("Follow вверх до цены (0=нет)", draft.followUpLimit) { draft.followUpLimit = it } }
            Box(Modifier.weight(1f)) { NumField("Follow вниз до цены (0=нет)", draft.followDownLimit) { draft.followDownLimit = it } }
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.weight(1f)) { NumField("Campaign TP, USDT (0=выкл)", draft.campaignTakeProfit) { draft.campaignTakeProfit = it } }
        Box(Modifier.weight(1f)) { NumField("Max drawdown корзины, USDT", draft.maxDrawdown) { draft.maxDrawdown = it } }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.weight(1f)) { NumField("Стоп выше цены (0=выкл)", draft.stopAbove) { draft.stopAbove = it } }
        Box(Modifier.weight(1f)) { NumField("Стоп ниже цены (0=выкл)", draft.stopBelow) { draft.stopBelow = it } }
    }
    NumField("Trailing откат, %", draft.trailingPct) { draft.trailingPct = it }
    Ihg3Switch("Trailing TP: активация на соседнем уровне, выход по откату", draft.trailingExit) { draft.trailingExit = it }
    Ihg3Switch("Reinvest положительного PnL в следующую flat-сессию", draft.reinvest) { draft.reinvest = it }
    Ihg3Switch("Neutral stop при выходе цены за L/U", draft.stopInNeutral) { draft.stopInNeutral = it }
    val legNotional = draft.marginPerLeg.num(0.0) * draft.leverage.num(0.0)
    val maxLossValue = draft.maxLoss.num(0.0)
    if (legNotional > 0 && maxLossValue > 0) {
        val adversePct = maxLossValue / legNotional * 100.0
        Spacer(Modifier.height(6.dp))
        Text("Max loss исчерпывается движением ${"%.3f".format(adversePct)}% против ОДНОЙ ноги без учёта издержек; при нескольких ногах — быстрее. " +
            if (adversePct < 1.0) "КРИТИЧНО: сетка будет останавливаться на обычном рыночном шуме. Увеличьте maxLoss или уменьшите маржу/плечо."
            else "Сопоставляйте лимит с числом ног и расстоянием до hedge.",
            color = if (adversePct < 1.0) IhgCoral else IhgMuted, style = MaterialTheme.typography.bodySmall)
    }
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text("При СТОП закрыть корзину сразу (иначе STOPPING до flat)", modifier = Modifier.weight(1f),
            color = IhgMuted, style = MaterialTheme.typography.bodySmall)
        Switch(checked = draft.closeOnStop, onCheckedChange = { draft.closeOnStop = it },
            colors = SwitchDefaults.colors(checkedTrackColor = IhgAccent, checkedThumbColor = IhgBg,
                uncheckedTrackColor = IhgSelected, uncheckedThumbColor = IhgMuted))
    }
}

@Composable
private fun CreateIhg3Card(manager: Ihg3Manager, onDone: () -> Unit) {
    val draft = remember { Ihg3Draft(Ihg3Config("", "BTCUSDT", gridStyle = "GCX")) }
    val scope = rememberCoroutineScope()
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var availableSymbols by remember { mutableStateOf<List<String>>(emptyList()) }
    LaunchedEffect(Unit) {
        availableSymbols = runCatching {
            BybitApi("", "", BybitEnv.MAINNET).tickers("linear")
                .map { it.symbol }.filter { it.endsWith("USDT") }.distinct().sorted()
        }.getOrDefault(emptyList())
    }
    Ihg3Fields(draft, includeSymbol = true, availableSymbols = availableSymbols)
    Text("Бот создаётся на VPS и не запускается до ручного СТАРТА. По монете должна быть только эта SIM-сессия. LIVE заблокирован.",
        color = IhgMuted, style = MaterialTheme.typography.bodySmall)
    if (error.isNotBlank()) Text(error, color = BotRed)
    Button(onClick = {
        val config = draft.config(UUID.randomUUID().toString().take(12))
        scope.launch {
            busy = true
            val result = RemotePanel.post("/api/ihg", mapOf("action" to "add"),
                com.cryptobot.app.engine.ihg3ConfigToJson(config))
            busy = false
            result.onSuccess { onDone() }
            error = result.exceptionOrNull()?.message ?: ""
        }
    }, enabled = !busy, modifier = Modifier.fillMaxWidth(),
        colors = ButtonDefaults.buttonColors(containerColor = IhgAccent, contentColor = IhgBg)) {
        Text(if (busy) "СОЗДАНИЕ НА СЕРВЕРЕ…" else "СОЗДАТЬ SIM-БОТА НА VPS", fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun Ihg3ConfigEditor(config: Ihg3Config, manager: Ihg3Manager) {
    val draft = remember(config) { Ihg3Draft(config) }
    val scope = rememberCoroutineScope()
    var message by remember(config.id) { mutableStateOf("") }
    Ihg3Fields(draft, includeSymbol = false)
    Button(onClick = {
        val updated = draft.config(config.id)
        scope.launch {
            message = RemotePanel.post("/api/ihg", mapOf("action" to "update", "id" to config.id),
                com.cryptobot.app.engine.ihg3ConfigToJson(updated))
                .fold({ "Сохранено на сервере · открытая сессия не пересчитана" }, { it.message ?: "Ошибка сохранения" })
        }
    }, modifier = Modifier.fillMaxWidth(),
        colors = ButtonDefaults.buttonColors(containerColor = IhgAccent, contentColor = IhgBg)) {
        Text("Сохранить параметры на VPS", fontWeight = FontWeight.Bold)
    }
    if (message.isNotBlank()) Text(message, color = BotMuted)
}
