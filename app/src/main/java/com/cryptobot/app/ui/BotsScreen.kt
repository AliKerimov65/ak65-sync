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
            BotCardBlock("＋ Новый IHG-3 бот", "хедж-грид · только SIM до приёмки", "create",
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
                    Text("Хедж-грид Bybit · движок на VPS · команды с телефона", color = BotMuted,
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
    BotCardBlock("Состояние ядра IHG-3", "BASKET-HEDGE · Position Governor · 14 сценариев · ноль скрытых сбоев",
        "kernel", "kernel", { }, BotBlue) {
        Text("Работают ${states.count { it.running }}/${states.size} · ошибки такта $errors · " +
            if (scannerStatus.trafficZero) "сканер T4 · трафик 0" else "заданий ${scannerStatus.tasks.size}",
            color = if (errors > 0) BotRed else BotMuted)
        Text("Одна агрегированная позиция на сторону и один версионный TP от all-in BE. " +
            "Защита предшествует fills; слепой 1:1 lock запрещён; мартингейла нет.",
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
            Text(ihg3GovernorText(state.governor) + ihg3StasisText(state, System.currentTimeMillis()),
                color = BotMuted, style = MaterialTheme.typography.bodySmall)
            Text("Сценарий: ${state.scenario} · маржа ${"%.2f".format(state.marginUsed)} USDT · " +
                "gross ${"%.2f".format(state.grossExposure())} · net ${"%.2f".format(state.netExposure())} · " +
                "эквити ${"%.2f".format(state.equity + state.floatingPnl)} USDT",
                color = BotMuted, style = MaterialTheme.typography.bodySmall)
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
                    Text("Общий BE/TP и постоянные метки входов, доборов и выходов. Дополнительного трафика график не создаёт.",
                        color = BotMuted, style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(6.dp))
                    IhgGridChart(state, config)
                }
                "Ноги" -> Ihg3Side.entries.forEach { side ->
                    Ihg3SideCard(state, side, atr)
                    if (side != Ihg3Side.entries.last()) Spacer(Modifier.height(8.dp))
                }
                "Риск" -> {
                    Text("База знаний КриптоГуру · ${Ihg3ScenarioLibrary.templates.size} сценариев", color = BotOrange,
                        fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodyMedium)
                    Text("Активен: ${state.scenario}", color = BotBlue, style = MaterialTheme.typography.bodySmall)
                    Ihg3ScenarioLibrary.template(state.scenarioCode).checklist.forEach {
                        Text("✓ $it", color = BotMuted, style = MaterialTheme.typography.labelSmall)
                    }
                    Spacer(Modifier.height(6.dp))
                    if (state.riskBlocks.isEmpty()) Text("Активных запретов нового цикла нет", color = BotGreen)
                    else state.riskBlocks.forEach { Text("• $it", color = BotOrange, style = MaterialTheme.typography.bodySmall) }
                    if (state.migrationNote.isNotBlank()) Text(state.migrationNote, color = BotOrange,
                        style = MaterialTheme.typography.labelSmall)
                    Text("Карантин: ${if (state.quarantineUntilMs > tick) ageText(state.quarantineUntilMs - tick) else "нет"} · " +
                        "шторм: ${if (state.stormUntilMs > tick) ageText(state.stormUntilMs - tick) else "нет"}",
                        color = BotMuted, style = MaterialTheme.typography.bodySmall)
                    state.counterfactuals.takeLast(5).asReversed().forEach {
                        Spacer(Modifier.height(5.dp))
                        Text("${it.side} · ${it.reason}\n${if (it.outcome.isEmpty()) "исход через 1ч ожидается" else it.outcome}",
                            color = BotMuted, style = MaterialTheme.typography.labelSmall)
                    }
                }
                "Параметры" -> {
                    Text("Параметры сохраняются на VPS без остановки: доборы, общий TP и история корзин сохраняются",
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
private fun Ihg3SideCard(state: Ihg3State, side: Ihg3Side, atr: Double) {
    val open = state.openLegs(side); val pending = state.activeLegs(side).filter { it.activeEntry }
    val anchor = if (side == Ihg3Side.LONG) state.anchorL else state.anchorS
    val disaster = if (side == Ihg3Side.LONG) state.disasterL else state.disasterS
    Surface(color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.25f), shape = MaterialTheme.shapes.medium) {
        Column(Modifier.padding(10.dp)) {
            Text(if (side == Ihg3Side.LONG) "LONG" else "SHORT", fontWeight = FontWeight.Bold,
                color = if (side == Ihg3Side.LONG) BotGreen else BotRed)
            Text("якорь ${pf(anchor)} · ${if (open.isNotEmpty()) "ЗАМОРОЖЕН" else "пустая сетка может переякориться"}",
                color = BotMuted, style = MaterialTheme.typography.labelSmall)
            Text("Q ${"%.8f".format(state.qty(side))} · avg ${pf(state.avg(side))} · " +
                "плавающий ${usd(state.floating(side))}", color = pnlColor(state.floating(side)),
                style = MaterialTheme.typography.bodySmall)
            Text("all-in BE ${pf(state.breakeven(side))} · общий reduceOnly TP ${pf(state.takeProfit(side))}",
                color = BotGold(), style = MaterialTheme.typography.bodySmall)
            Text("консервативное нетто при TP ${usd(state.takeProfitNet(side))} USDT · версия TP v${state.tpVersion(side)}",
                color = if (state.qty(side) > 0 && state.takeProfitNet(side) > 0) BotGreen else BotMuted,
                style = MaterialTheme.typography.labelSmall)
            Text("ближайший вход: ${ihg3NearestText(state, side, atr)} · дизастер ${pf(disaster)}",
                color = BotMuted, style = MaterialTheme.typography.labelSmall)
            (pending + open).sortedBy { it.level }.forEach { leg ->
                Text("L${leg.level + 1} · ${leg.status} · ${if (leg.openPosition) "добор" else "вход"} ${pf(leg.limitPrice)}" +
                    if (leg.fillPrice > 0) " · фил ${pf(leg.fillPrice)} · fee ${"%.4f".format(leg.entryFee)}" else "",
                    color = if (leg.openPosition) BotGold() else BotMuted, style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

private fun BotGold() = Color(0xFFF7A600)

private class Ihg3Draft(config: Ihg3Config) {
    var symbol by mutableStateOf(config.symbol)
    var equity by mutableStateOf(config.paperEquityUsdt.toString())
    var leverage by mutableStateOf(config.leverage.toString())
    var levels by mutableStateOf(config.levels.toString())
    var legPct by mutableStateOf(config.legEquityPct.toString())
    var step by mutableStateOf(config.stepAtrMult.toString())
    var stop by mutableStateOf(config.stopAtrMult.toString())
    var hours by mutableStateOf(config.maxCycleHours.toString())
    var daily by mutableStateOf(config.dailyLossPct.toString())
    var gross by mutableStateOf(config.grossMarginPct.toString())
    var symbolMargin by mutableStateOf(config.symbolMarginPct.toString())
    fun config(id: String): Ihg3Config = Ihg3Config(id = id, symbol = symbol.trim().uppercase(), paperMode = true,
        paperEquityUsdt = equity.num(1000.0), leverage = leverage.num(5.0).toInt(), levels = levels.num(4.0).toInt(),
        legEquityPct = legPct.num(1.5), stepAtrMult = step.num(1.0), stopAtrMult = stop.num(1.5),
        maxCycleHours = hours.num(24.0).toInt(), dailyLossPct = daily.num(10.0),
        grossMarginPct = gross.num(35.0), symbolMarginPct = symbolMargin.num(20.0)).normalized()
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
    NumField("SIM-эквити, USDT", draft.equity) { draft.equity = it }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.weight(1f)) { NumField("Плечо 1–25", draft.leverage) { draft.leverage = it } }
        Box(Modifier.weight(1f)) { NumField("Уровни 2–8", draft.levels) { draft.levels = it } }
    }
    NumField("Нога, % эквити", draft.legPct) { draft.legPct = it }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.weight(1f)) { NumField("Шаг × ATR", draft.step) { draft.step = it } }
        Box(Modifier.weight(1f)) { NumField("Дизастер × ATR", draft.stop) { draft.stop = it } }
    }
    NumField("Тайм-стоп цикла, часы", draft.hours) { draft.hours = it }
    NumField("Дневной стоп, %", draft.daily) { draft.daily = it }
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
    Text("Начните вводить монету — появятся подсказки инструментов Bybit. Бот создаётся на сервере; до ручного СТАРТА на VPS задание сканера не создаётся.",
        color = BotMuted, style = MaterialTheme.typography.bodySmall)
    Text("LIVE заблокирован до положительной SIM-эпохи.",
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

