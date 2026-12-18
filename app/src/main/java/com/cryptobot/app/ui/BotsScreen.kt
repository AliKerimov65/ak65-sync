package com.cryptobot.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
    OutlinedTextField(value = value, onValueChange = { onChange(it.filter { c -> c.isDigit() || c == '.' || c == ',' }) },
        label = { Text(label) }, modifier = Modifier.fillMaxWidth(), singleLine = true)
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
            BotCardBlock("＋ Новый IHG-3 бот", "Bounded Grid 3+1 · AdvisorGate · только SIM", "create",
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
                    Text("Bounded Grid 3+1 + AdvisorGate · движок на VPS · команды с телефона", color = BotMuted,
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
    val net = states.sumOf { it.realizedPnl }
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
            Text("Изменение эквити (realized + floating): ${usd(net + floating)} USDT",
                color = pnlColor(net + floating), fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(6.dp))
            Text("Комиссии %.2f · funding %.2f USDT".format(states.sumOf { it.feesPaid }, states.sumOf { it.fundingPnl }),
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
    BotCardBlock("Состояние ядра IHG-3", "BOUNDED_GRID_3_1_ADVISOR · 3 grid-ноги + runner · закрытые 1h",
        "kernel", "kernel", { }, BotBlue) {
        Text("Работают ${states.count { it.running }}/${states.size} · ошибки такта $errors · " +
            if (scannerStatus.trafficZero) "сканер T4 · трафик 0" else "заданий ${scannerStatus.tasks.size}",
            color = if (errors > 0) BotRed else BotMuted)
        Text("Три равные grid-ноги имеют отдельный TP на один шаг и общую границу A±3,5d. " +
            "Четвёртый элемент — runner только после пробоя и retest; AdvisorGate запрещает новые входы против сильного тренда.",
            color = BotMuted, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun Ihg3BotCard(config: Ihg3Config, manager: Ihg3Manager, events: List<String>) {
    val scope = rememberCoroutineScope()
    var commandError by remember(config.id) { mutableStateOf("") }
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
    val atr = snapshot?.let { Ihg3DirectionEngine.atr(Ihg3DirectionEngine.closed(it.candles15m, 900_000L, tick)) } ?: 0.0
    Card(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, when {
            state.tickError.isNotBlank() -> BotRed
            fresh -> BotGreen.copy(alpha = 0.38f)
            else -> BotBlue.copy(alpha = 0.25f)
        })) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(config.symbol, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleLarge)
                    Text((if (fresh) "● РАБОТАЕТ" else if (state.running) "● ЖДУ ЖИВОЙ ТИК" else "○ ОСТАНОВЛЕН") +
                        " · ${state.phase.name} · SIM", color = if (fresh) BotGreen else BotOrange,
                        style = MaterialTheme.typography.labelSmall)
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text(pf(price), color = if (age in 0..15_000L) BotBlue else BotRed,
                        fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.titleMedium)
                    Text(if (age >= 0) "тик ${ageText(age)} назад" else "цены нет", color = BotMuted,
                        style = MaterialTheme.typography.labelSmall)
                }
            }
            if (state.tickError.isNotBlank()) Text("СБОЙ ТАКТА: ${state.tickError}", color = BotRed,
                style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Ihg3MetricTile("Нетто", usd(state.realizedPnl), pnlColor(state.realizedPnl), Modifier.weight(1f))
                Ihg3MetricTile("Плавающий", usd(state.floatingPnl), pnlColor(state.floatingPnl), Modifier.weight(1f))
                Ihg3MetricTile("PF", ihg3ProfitFactorText(state), BotPurple, Modifier.weight(1f))
                Ihg3MetricTile("Ноги", "${state.legs.count { it.openPosition }}/${state.legs.count { it.activeEntry }}",
                    BotBlue, Modifier.weight(1f))
            }
            Spacer(Modifier.height(8.dp))
            Text(ihg3GovernorText(state.governor) + " · D=${state.advisorScore} · ADX ${"%.1f".format(state.advisorAdx)}",
                color = BotMuted, style = MaterialTheme.typography.bodySmall)
            Text("Риск R=${"%.2f".format(config.campaignRiskPct)}% · grid ${"%.0f".format((1.0 - config.runnerRiskShare) * 100)}% R · " +
                "runner ${"%.0f".format(config.runnerRiskShare * 100)}% R · маржа ${"%.2f".format(state.marginUsed)} USDT · " +
                "эквити ${"%.2f".format(state.equity + state.floatingPnl)} USDT",
                color = BotMuted, style = MaterialTheme.typography.bodySmall)
            Text(if (config.gridTargetNetTpUsdt > 0)
                "Цель grid: ≥${"%.2f".format(config.gridTargetNetTpUsdt)} USDT нетто на ногу · плечо ${config.leverage}×"
                else "Размер grid по R · целевой TP ноги не задан · плечо ${config.leverage}×",
                color = BotMuted, style = MaterialTheme.typography.bodySmall)
            if (state.runner != null) Text("Runner ${state.runner!!.side} · ${state.runner!!.status} · граница ${pf(state.runner!!.boundary)}",
                color = BotBlue, style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val action = if (state.running) "stop" else "start"
                if (!state.running) Button(onClick = {
                    scope.launch {
                        commandError = RemotePanel.post("/api/ihg", mapOf("action" to action, "id" to config.id))
                            .exceptionOrNull()?.message ?: ""
                    }
                }) { Text("СТАРТ НА VPS") }
                else OutlinedButton(onClick = {
                    scope.launch {
                        commandError = RemotePanel.post("/api/ihg", mapOf("action" to action, "id" to config.id))
                            .exceptionOrNull()?.message ?: ""
                    }
                }) { Text("СТОП НА VPS") }
                OutlinedButton(enabled = state.legs.none { it.openPosition }, onClick = {
                    scope.launch {
                        commandError = RemotePanel.post("/api/ihg", mapOf("action" to "remove", "id" to config.id))
                            .exceptionOrNull()?.message ?: ""
                    }
                }) { Text("Удалить") }
            }
            if (commandError.isNotBlank()) Text(commandError, color = BotRed,
                style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(10.dp))
            HorizontalDivider(color = BotBlue.copy(alpha = 0.16f))
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("График", "Обзор", "Ноги", "Риск", "Параметры", "Журнал").forEach { tab ->
                    FilterChip(selected = section == tab, onClick = { section = tab },
                        label = { Text(tab, style = MaterialTheme.typography.labelMedium) })
                }
            }
            Spacer(Modifier.height(10.dp))
            when (section) {
                "Обзор" -> {
                    Text("СКАНЕР МОНЕТЫ", color = BotBlue, fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.labelMedium)
                    Spacer(Modifier.height(6.dp))
                    IhgCoinScannerPanel(config.id)
                    Spacer(Modifier.height(8.dp))
                    Text("Комиссии ${"%.4f".format(state.feesPaid)} USDT · funding ${"%.4f".format(state.fundingPnl)} USDT · " +
                        "закрытых корзин ${state.recentRounds.size}",
                        color = BotMuted, style = MaterialTheme.typography.bodySmall)
                }
                "График" -> {
                    Text("Отдельные входы и TP каждой grid-ноги, границы и runner. Дополнительного трафика график не создаёт.",
                        color = BotMuted, style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(6.dp))
                    IhgGridChart(state, config)
                }
                "Ноги" -> {
                    Ihg3Side.entries.forEach { side ->
                        Ihg3SideCard(state, side, atr, config)
                        Spacer(Modifier.height(8.dp))
                    }
                    Ihg3RunnerCard(state.runner)
                }
                "Риск" -> {
                    Text("AdvisorGate · закрытые 1h", color = BotBlue,
                        fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodyMedium)
                    Text(ihg3GovernorText(state.governor) + " · D=${state.advisorScore} · ADX ${"%.1f".format(state.advisorAdx)}",
                        color = BotMuted, style = MaterialTheme.typography.bodySmall)
                    Text("Риск кампании ${"%.2f".format(config.campaignRiskPct)}% equity: " +
                        "grid ${"%.0f".format((1.0 - config.runnerRiskShare) * 100)}% R, " +
                        "runner ${"%.0f".format(config.runnerRiskShare * 100)}% R. " +
                        "Дневной стоп ${"%.2f".format(config.dailyLossPct)}% · time-box ${config.maxCycleHours} ч.",
                        color = BotMuted, style = MaterialTheme.typography.bodySmall)
                    Text("Grid-граница A±3,5d: pending снимаются, открытые grid-ноги закрываются taker. " +
                        "Смена AdvisorGate не закрывает открытый риск.",
                        color = BotMuted, style = MaterialTheme.typography.bodySmall)
                    if (config.gridTargetNetTpUsdt > 0)
                        Text("Целевой TP ≥${"%.2f".format(config.gridTargetNetTpUsdt)} USDT нетто на ногу. " +
                            "Если он не помещается в R, новый цикл запрещён с указанием требуемого риска; объём скрыто не уменьшается.",
                            color = BotMuted, style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(6.dp))
                    if (state.riskBlocks.isEmpty()) Text("Активных запретов нового цикла нет", color = BotGreen)
                    else state.riskBlocks.forEach { Text("• $it", color = BotOrange, style = MaterialTheme.typography.bodySmall) }
                    if (state.migrationNote.isNotBlank()) Text(state.migrationNote, color = BotOrange,
                        style = MaterialTheme.typography.labelSmall)
                    Text("Повторный grid: ${if (state.quarantineUntilMs > tick) ageText(state.quarantineUntilMs - tick) else "разрешён после проверки консолидации"} · " +
                        "шторм: ${if (state.stormUntilMs > tick) ageText(state.stormUntilMs - tick) else "нет"}",
                        color = BotMuted, style = MaterialTheme.typography.bodySmall)
                }
                "Параметры" -> {
                    Text("Сохранение на VPS без сброса открытых ног и истории. Уровней всегда 3; объём уже открытых ног не пересчитывается.",
                        color = BotMuted, style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(6.dp))
                    Ihg3ConfigEditor(config, manager)
                }
                "Журнал" -> {
                    if (events.isEmpty()) Text("Событий пока нет", color = BotMuted)
                    else events.takeLast(20).asReversed().forEach {
                        Text(it, color = BotMuted, style = MaterialTheme.typography.bodySmall)
                        Spacer(Modifier.height(4.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun Ihg3SideCard(state: Ihg3State, side: Ihg3Side, atr: Double, config: Ihg3Config) {
    val grid = state.activeLegs(side).filter { it.level < Ihg3Grid.GRID_LEVELS }
    val open = grid.filter { it.openPosition }
    val anchor = if (side == Ihg3Side.LONG) state.anchorL else state.anchorS
    val disaster = if (side == Ihg3Side.LONG) state.disasterL else state.disasterS
    val qty = open.sumOf { it.qty }
    val avg = if (qty > 0) open.sumOf { it.fillPrice * it.qty } / qty else 0.0
    val floating = open.sumOf {
        (if (side == Ihg3Side.LONG) state.lastPrice - it.fillPrice else it.fillPrice - state.lastPrice) * it.qty
    }
    val plannedRisk = grid.sumOf { it.riskUsdt }
    val riskBudget = state.equity * config.campaignRiskPct / 100.0 * (1.0 - config.runnerRiskShare)
    val requiredCampaignR = if (state.equity > 0)
        plannedRisk / (state.equity * (1.0 - config.runnerRiskShare)) * 100.0 else 0.0
    Surface(color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.25f), shape = MaterialTheme.shapes.medium) {
        Column(Modifier.padding(10.dp)) {
            Text("GRID ${if (side == Ihg3Side.LONG) "LONG" else "SHORT"} · 3 уровня", fontWeight = FontWeight.Bold,
                color = if (side == Ihg3Side.LONG) BotGreen else BotRed)
            Text("якорь ${pf(anchor)} · граница ${pf(disaster)} · ближайший вход ${ihg3NearestText(state, side, atr)}",
                color = BotMuted, style = MaterialTheme.typography.labelSmall)
            Text("Grid Q ${"%.8f".format(qty)} · avg ${pf(avg)} · плавающий ${usd(floating)} USDT",
                color = pnlColor(floating), style = MaterialTheme.typography.bodySmall)
            Text("TP отдельный у каждой ноги на один шаг; общего basket TP/BE нет.",
                color = BotMuted, style = MaterialTheme.typography.labelSmall)
            if (grid.isNotEmpty())
                Text("Риск границы grid ${"%.2f".format(plannedRisk)} USDT · бюджет ${"%.2f".format(riskBudget)} USDT · " +
                    "требуемый R ${"%.2f".format(requiredCampaignR)}%",
                    color = BotMuted, style = MaterialTheme.typography.labelSmall)
            grid.sortedBy { it.level }.forEach { leg ->
                val entry = if (leg.openPosition) leg.fillPrice else leg.limitPrice
                val notional = entry * leg.qty
                val margin = notional / config.leverage.coerceAtLeast(1)
                val expectedNet = Ihg3Grid.economicRoundNet(side, entry, leg.tpPrice, leg.qty)
                Text("L${leg.level + 1} · ${leg.status} · вход ${pf(entry)}" +
                    " · TP ${pf(leg.tpPrice)} · Q ${"%.8f".format(leg.qty)}" +
                    if (leg.entryFee > 0) " · fee ${"%.4f".format(leg.entryFee)}" else "",
                    color = if (leg.openPosition) BotGold() else BotMuted, style = MaterialTheme.typography.labelSmall)
                Text("номинал ${"%.2f".format(notional)} USDT · маржа ${"%.2f".format(margin)} USDT · " +
                    "TP нетто ≈${"%.2f".format(expectedNet)} USDT · риск доли ${"%.2f".format(leg.riskUsdt)} USDT",
                    color = BotMuted, style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

@Composable
private fun Ihg3RunnerCard(runner: Ihg3Runner?) {
    Surface(color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.25f), shape = MaterialTheme.shapes.medium) {
        Column(Modifier.padding(10.dp)) {
            Text("RUNNER · 4-й элемент", fontWeight = FontWeight.Bold, color = BotBlue)
            if (runner == null) {
                Text("Не вооружён. Появится только после границы, подтверждённого пробоя 15m и retest/удержания 1m.",
                    color = BotMuted, style = MaterialTheme.typography.bodySmall)
            } else {
                val stage = when (runner.status) {
                    Ihg3RunnerStatus.WAIT_CLOSE -> "жду закрытие 15m за границей"
                    Ihg3RunnerStatus.WAIT_RETEST -> "жду retest и удержание на закрытом 1m"
                    Ihg3RunnerStatus.OPEN -> "открыт · после +d BE+fees, после +2d trailing"
                }
                Text("${runner.side} · $stage", color = if (runner.side == Ihg3Side.LONG) BotGreen else BotRed,
                    style = MaterialTheme.typography.bodySmall)
                Text("граница ${pf(runner.boundary)} · шаг ${pf(runner.step)} · Q ${"%.8f".format(runner.qty)}" +
                    if (runner.entryPrice > 0) " · вход ${pf(runner.entryPrice)} · стоп ${pf(runner.stopPrice)}" else "",
                    color = BotMuted, style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

private fun BotGold() = Color(0xFFF7A600)

private class Ihg3Draft(private val original: Ihg3Config) {
    var symbol by mutableStateOf(original.symbol)
    var equity by mutableStateOf(original.paperEquityUsdt.toString())
    var leverage by mutableStateOf(original.leverage.toString())
    var campaignRisk by mutableStateOf(original.campaignRiskPct.toString())
    var targetTp by mutableStateOf(original.gridTargetNetTpUsdt.toString())
    var runnerShare by mutableStateOf((original.runnerRiskShare * 100.0).toString())
    var step by mutableStateOf(original.stepAtrMult.toString())
    var stop by mutableStateOf(original.stopAtrMult.toString())
    var trail by mutableStateOf(original.tpAtrMult.toString())
    var hours by mutableStateOf(original.maxCycleHours.toString())
    var daily by mutableStateOf(original.dailyLossPct.toString())
    var gross by mutableStateOf(original.grossMarginPct.toString())
    var symbolMargin by mutableStateOf(original.symbolMarginPct.toString())
    fun config(id: String): Ihg3Config = original.copy(
        id = id, symbol = symbol.trim().uppercase(), paperMode = true,
        paperEquityUsdt = equity.num(1000.0), leverage = leverage.num(5.0).toInt(),
        levels = Ihg3Grid.GRID_LEVELS, legEquityPct = 0.25,
        campaignRiskPct = campaignRisk.num(0.25), runnerRiskShare = runnerShare.num(30.0) / 100.0,
        gridTargetNetTpUsdt = targetTp.num(0.0),
        stepAtrMult = step.num(0.5), stopAtrMult = stop.num(1.5), tpAtrMult = trail.num(1.0),
        maxCycleHours = hours.num(24.0).toInt(), dailyLossPct = daily.num(1.0),
        grossMarginPct = gross.num(35.0), symbolMarginPct = symbolMargin.num(20.0),
        algorithm = IHG3_ALGORITHM,
    ).normalized()
}
private fun String.num(fallback: Double) = replace(",", ".").toDoubleOrNull() ?: fallback

@Composable
private fun Ihg3Fields(draft: Ihg3Draft, includeSymbol: Boolean, availableSymbols: List<String> = emptyList()) {
    if (includeSymbol) {
        OutlinedTextField(
            value = draft.symbol,
            onValueChange = { draft.symbol = it.uppercase().filter { c -> c.isLetterOrDigit() } },
            label = { Text("Символ USDT-перпа Bybit") }, placeholder = { Text("BTCUSDT") },
            modifier = Modifier.fillMaxWidth(), singleLine = true)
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
    Text("Фиксировано: 3 grid-ноги с отдельным TP + runner после пробоя/retest. Цель TP задаёт объём; R ограничивает риск без скрытого уменьшения ноги.",
        color = BotMuted, style = MaterialTheme.typography.bodySmall)
    Spacer(Modifier.height(6.dp))
    NumField("SIM-эквити, USDT", draft.equity) { draft.equity = it }
    NumField("Целевой TP ноги нетто, USDT (0 = по R)", draft.targetTp) { draft.targetTp = it }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.weight(1f)) { NumField("Плечо × (максимум Bybit)", draft.leverage) { draft.leverage = it } }
        Box(Modifier.weight(1f)) { NumField("Риск кампании R, % (SIM до 100)", draft.campaignRisk) { draft.campaignRisk = it } }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.weight(1f)) { NumField("Runner, % R (10–50)", draft.runnerShare) { draft.runnerShare = it } }
        Box(Modifier.weight(1f)) { NumField("Grid шаг × ATR15", draft.step) { draft.step = it } }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.weight(1f)) { NumField("Runner стоп × ATR15", draft.stop) { draft.stop = it } }
        Box(Modifier.weight(1f)) { NumField("Runner trail × ATR15", draft.trail) { draft.trail = it } }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.weight(1f)) { NumField("Time-box, часы", draft.hours) { draft.hours = it } }
        Box(Modifier.weight(1f)) { NumField("Дневной стоп, %", draft.daily) { draft.daily = it } }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.weight(1f)) { NumField("Маржа флота, %", draft.gross) { draft.gross = it } }
        Box(Modifier.weight(1f)) { NumField("Маржа символа, %", draft.symbolMargin) { draft.symbolMargin = it } }
    }
}

@Composable
private fun CreateIhg3Card(manager: Ihg3Manager, onDone: () -> Unit) {
    val draft = remember { Ihg3Draft(Ihg3Config("", "BTCUSDT")) }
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
    Text("Начните вводить монету — появятся подсказки инструментов Bybit. Бот создаётся на сервере с выбранными риском и ATR-параметрами; до ручного СТАРТА задание сканера не создаётся.",
        color = BotMuted, style = MaterialTheme.typography.bodySmall)
    Text("AdvisorGate на закрытых 1h разрешает стороны. LIVE заблокирован до положительной SIM-эпохи.",
        color = BotMuted, style = MaterialTheme.typography.bodySmall)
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
    }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
        Text(if (busy) "СОЗДАНИЕ НА СЕРВЕРЕ…" else "СОЗДАТЬ SIM-БОТА НА VPS")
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
                .fold({ "Сохранено на сервере · состояние бота не сброшено" }, { it.message ?: "Ошибка сохранения" })
        }
    }, modifier = Modifier.fillMaxWidth()) { Text("Сохранить параметры на VPS") }
    if (message.isNotBlank()) Text(message, color = BotMuted)
}

