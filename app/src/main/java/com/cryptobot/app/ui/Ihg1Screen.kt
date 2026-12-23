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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.cryptobot.app.bybit.BybitApi
import com.cryptobot.app.bybit.BybitEnv
import com.cryptobot.app.engine.*
import com.cryptobot.app.remote.RemotePanel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID

private val BotGreen = Color(0xFF3FB950)
private val BotRed = Color(0xFFF85149)
private val BotOrange = Color(0xFFD29922)
private val BotBlue = Color(0xFF58A6FF)
private val BotMuted = Color(0xFF8B949E)
private val BotPurple = Color(0xFFBC8CFF)
private fun pnlColor(v: Double): Color = if (v > 0.004) BotGreen else if (v < -0.004) BotRed else BotMuted

@Composable
fun Ihg1Screen() {
    val manager = remember { Ihg1Manager.get() }
    val bots by manager.bots.collectAsState()
    val allEvents by manager.botEvents.collectAsState()
    val portfolio by manager.simPortfolio.collectAsState()
    val scanner by manager.scanner().status.collectAsState()
    var createOpen by remember { mutableStateOf(false) }
    val states by produceState<List<Ihg1State>>(emptyList(), bots) {
        val flows = bots.mapNotNull { manager.statesOf(it.id) }
        if (flows.isEmpty()) value = emptyList() else combine(flows) { it.toList() }.collect { value = it }
    }
    LazyColumn(Modifier.fillMaxSize().padding(vertical = 6.dp)) {
        item {
            Ihg1Section("IHG1 · НЕЗАВИСИМЫЙ КОНТУР", "Adaptive Hedge Grid · VPS · SIM", BotOrange) {
                Text("Равные ATR-уровни · FLAT recenter · Trailing Up/Down · knife/spread filter", color = BotMuted,
                    style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(6.dp))
                Text("Запущено ${states.count { it.running }} из ${states.size} · позиции ${states.sumOf { it.openOrders().size }} · " +
                    "заявки ${states.sumOf { it.activeOrders().size }}", color = BotBlue, style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(6.dp))
                Text("Одинаковая монета допускается в IHG и IHG1. Конфиги, заявки, PnL, журналы и persistence не смешиваются.",
                    color = BotGreen, style = MaterialTheme.typography.bodySmall)
            }
        }
        item { ServerConnectionCard() }
        item { Ihg1Stats(states, portfolio) }
        item {
            Ihg1Section("Сканер IHG1", "Собственные задания · запросы ${scanner.totalRequests}", BotBlue) {
                if (scanner.tasks.isEmpty()) Text("Нет активных заданий · трафик 0", color = BotMuted)
                scanner.tasks.forEach { row ->
                    Text("${row.task.symbol} · ${row.task.phase} · ${row.requests} req" +
                        if (row.lastError.isNotBlank()) " · ${row.lastError}" else "",
                        color = if (row.lastError.isBlank()) BotMuted else BotRed, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        items(bots, key = { it.id }) { config -> Ihg1BotCard(config, manager, allEvents[config.id] ?: emptyList()) }
        item {
            Ihg1Section("＋ Новый бот IHG1", "Независимая SIM-сессия · старт только вручную", BotGreen,
                expanded = createOpen, onToggle = { createOpen = !createOpen }) {
                Ihg1Create { createOpen = false }
            }
        }
        item { Spacer(Modifier.height(24.dp)) }
    }
}

@Composable
private fun Ihg1Stats(states: List<Ihg1State>, portfolio: Ihg1Portfolio) {
    val rounds = states.flatMap { it.recentRounds }
    val profit = rounds.filter { it.netPnl > 0 }.sumOf { it.netPnl }
    val loss = -rounds.filter { it.netPnl < 0 }.sumOf { it.netPnl }
    val pf = if (loss > 0) "%.2f".format(profit / loss) else if (profit > 0) "∞" else "—"
    val realized = states.sumOf { it.realizedPnl }; val floating = states.sumOf { it.floatingPnl }
    val liquidation = states.sumOf { it.liquidationPnl() }
    Ihg1Section("Результативность IHG1", "Нетто после комиссий, проскальзывания и funding", BotPurple) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Ihg1Tile("Реализовано", "${money(realized)} USDT", pnlColor(realized), Modifier.weight(1f))
            Ihg1Tile("Плавающий", money(floating), pnlColor(floating), Modifier.weight(1f))
            Ihg1Tile("Ликвидация*", money(liquidation), pnlColor(liquidation), Modifier.weight(1f))
        }
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Ihg1Tile("PF", pf, if (loss > 0 && profit / loss >= 1.3) BotGreen else BotOrange, Modifier.weight(1f))
            Ihg1Tile("Закрытия", rounds.size.toString(), BotBlue, Modifier.weight(1f))
            Ihg1Tile("Сегодня", money(states.sumOf { it.dayNetPnl }), pnlColor(states.sumOf { it.dayNetPnl }), Modifier.weight(1f))
            Ihg1Tile("Маржа", "%.2f".format(portfolio.marginUsed), BotOrange, Modifier.weight(1f))
        }
        Spacer(Modifier.height(6.dp))
        Text("* Оценка realized + PnL закрытия всех открытых сторон taker прямо сейчас. " +
            "У каждой стороны один reduce-only TP: безубыточность после издержек ± ATR-шаг × множитель.",
            color = BotMuted, style = MaterialTheme.typography.bodySmall)
        Text("Комиссии %.4f · funding %+.4f USDT · LIVE закрыт".format(states.sumOf { it.feesPaid }, states.sumOf { it.fundingPnl }),
            color = BotMuted, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun Ihg1BotCard(config: Ihg1Config, manager: Ihg1Manager, events: List<String>) {
    val state by manager.statesOf(config.id)!!.collectAsState()
    var settings by remember { mutableStateOf(false) }
    var journal by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun command(action: String) {
        scope.launch {
            busy = true
            message = RemotePanel.post("/api/ihg1", mapOf("action" to action, "id" to config.id))
                .fold({ "Команда $action выполнена на VPS" }, { it.message ?: "Ошибка команды" })
            busy = false
        }
    }
    Card(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, if (state.running) BotGreen.copy(alpha = 0.5f) else BotMuted.copy(alpha = 0.25f))) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(config.symbol, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
                    Text("IHG1 · ${state.phase} · ${if (state.running) "RUNNING" else "STOPPED"}",
                        color = if (state.running) BotGreen else BotMuted, style = MaterialTheme.typography.bodySmall)
                }
                Surface(color = BotOrange.copy(alpha = 0.12f), shape = MaterialTheme.shapes.small) {
                    Text("SIM ${config.leverage}×", Modifier.padding(horizontal = 8.dp, vertical = 4.dp), color = BotOrange)
                }
            }
            Spacer(Modifier.height(8.dp))
            Text("Цена ${price(state.lastPrice)} · P0 ${price(state.anchorPrice)}",
                color = BotBlue, style = MaterialTheme.typography.bodySmall)
            Text("ATR ${"%.3f".format(state.baseStepPct)}% · шаг сетки " +
                (if (state.gridStepPct > 0) "${"%.3f".format(state.gridStepPct)}%" else "legacy до flat"),
                color = BotBlue, style = MaterialTheme.typography.bodySmall)
            Text("N ${state.sessionLevels}/${config.levels} · маржа ноги ${money(state.sessionMarginPerLeg.takeIf { it > 0 } ?: config.marginPerLegUsdt)} USDT",
                color = BotMuted, style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(8.dp))
            Ihg1MinuteChart(state)
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Ihg1Tile("Нетто", money(state.realizedPnl), pnlColor(state.realizedPnl), Modifier.weight(1f))
                Ihg1Tile("Плавающий", money(state.floatingPnl), pnlColor(state.floatingPnl), Modifier.weight(1f))
                Ihg1Tile("Ликвидация", money(state.liquidationPnl()), pnlColor(state.liquidationPnl()), Modifier.weight(1f))
            }
            Spacer(Modifier.height(8.dp))
            Ihg1SideBlock(state, Ihg1Side.LONG, config)
            Spacer(Modifier.height(6.dp))
            Ihg1SideBlock(state, Ihg1Side.SHORT, config)
            state.riskBlocks.forEach { Text(it, color = BotOrange, style = MaterialTheme.typography.bodySmall) }
            if (state.tickError.isNotBlank()) Text(state.tickError, color = BotRed, style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (state.running) OutlinedButton(onClick = { command("stop") }, enabled = !busy) { Text("СТОП") }
                else Button(onClick = { command("start") }, enabled = !busy) { Text("СТАРТ") }
                OutlinedButton(onClick = { command("refresh") }, enabled = !busy && state.running) { Text("Обновить") }
                OutlinedButton(onClick = { command("close") }, enabled = !busy) { Text("Закрыть корзину") }
                OutlinedButton(onClick = { settings = !settings }) { Text("Настройки") }
                OutlinedButton(onClick = { command("remove") }, enabled = !busy && state.openOrders().isEmpty()) { Text("Удалить") }
            }
            if (message.isNotBlank()) Text(message, color = BotMuted, style = MaterialTheme.typography.bodySmall)
            if (settings) {
                Spacer(Modifier.height(8.dp)); Ihg1Editor(config) { message = it }
            }
            Text(if (journal) "▾ Журнал IHG1" else "▸ Журнал IHG1", color = BotBlue,
                modifier = Modifier.clickable { journal = !journal }.padding(vertical = 8.dp))
            if (journal) events.takeLast(40).reversed().forEach {
                Text(it, color = BotMuted, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun Ihg1SideBlock(state: Ihg1State, side: Ihg1Side, config: Ihg1Config) {
    val open = state.openOrders(side); val active = state.activeOrders(side)
    val blocked = state.sideBlocked(side, config.maxUnrealizedLossPct)
    Column {
        Text("${side.name} · qty ${state.qty(side)} · avg ${price(state.avg(side))} · PnL ${money(state.floating(side))}" +
            if (blocked) " · РИСК-СТОП НОВЫХ" else "",
            color = if (blocked) BotOrange else if (side == Ihg1Side.LONG) BotGreen else BotRed,
            fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall)
        state.takeProfit(side)?.let { tp ->
            Text("TP ВСЕЙ СТОРОНЫ @ ${price(tp.limitPrice)} · qty ${tp.qty} · нетто ≈ ${money(state.sideNetAt(side, tp.limitPrice))} USDT",
                color = BotGreen, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall)
        }
        if (open.isNotEmpty()) {
            Text("Позиции: " + open.take(12).joinToString(" · ") {
                "${it.kind.name.take(1)}${it.level}@${price(it.fillPrice)}"
            } + if (open.size > 12) " · +${open.size - 12}" else "", color = BotMuted, style = MaterialTheme.typography.labelSmall)
        }
        if (active.isNotEmpty()) {
            Text("Заявки: " + active.take(12).joinToString(" · ") {
                "${it.kind.name.take(1)}${it.level}@${price(it.limitPrice)}"
            } + if (active.size > 12) " · +${active.size - 12}" else "", color = BotMuted, style = MaterialTheme.typography.labelSmall)
        }
    }
}

private class Ihg1Draft(original: Ihg1Config) {
    var symbol by mutableStateOf(original.symbol)
    var equity by mutableStateOf(original.paperEquityUsdt.toString())
    var margin by mutableStateOf(original.marginPerLegUsdt.toString())
    var leverage by mutableStateOf(original.leverage.toString())
    var levels by mutableStateOf(original.levels.toString())
    var atrPeriod by mutableStateOf(original.atrPeriod.toString())
    var atrSpan by mutableStateOf(original.atrEmaSpan.toString())
    var stepScale by mutableStateOf(original.stepScale.toString())
    var minStep by mutableStateOf(original.minStepPct.toString())
    var maxStep by mutableStateOf(original.maxStepPct.toString())
    var refresh by mutableStateOf(original.stepRefreshMinutes.toString())
    var trailUp by mutableStateOf(original.trailingUpEnabled)
    var trailDown by mutableStateOf(original.trailingDownEnabled)
    var knifeMult by mutableStateOf(original.knifeAtrMult.toString())
    var knifeSpread by mutableStateOf(original.knifeSpreadPct.toString())
    var maxLoss by mutableStateOf(original.maxUnrealizedLossPct.toString())
    var sideTarget by mutableStateOf(original.takeProfitAtrMult.toString())
    fun config(id: String): Ihg1Config = Ihg1Config(
        id = id, symbol = symbol.trim().uppercase(), paperEquityUsdt = equity.num(1000.0),
        marginPerLegUsdt = margin.num(50.0), leverage = leverage.num(10.0).toInt(), levels = levels.num(5.0).toInt(),
        atrPeriod = atrPeriod.num(14.0).toInt(), atrEmaSpan = atrSpan.num(20.0).toInt(), stepScale = stepScale.num(0.8),
        minStepPct = minStep.num(0.15), maxStepPct = maxStep.num(1.5), stepRefreshMinutes = refresh.num(60.0).toInt(),
        trailingUpEnabled = trailUp, trailingDownEnabled = trailDown, knifeAtrMult = knifeMult.num(2.0),
        knifeSpreadPct = knifeSpread.num(0.15), maxUnrealizedLossPct = maxLoss.num(20.0),
        takeProfitAtrMult = sideTarget.num(0.5), algorithm = IHG1_ALGORITHM,
    ).normalized()
}

@Composable
private fun Ihg1Fields(draft: Ihg1Draft, includeSymbol: Boolean, availableSymbols: List<String> = emptyList()) {
    if (includeSymbol) {
        OutlinedTextField(value = draft.symbol, onValueChange = { draft.symbol = it.uppercase().filter { c -> c.isLetterOrDigit() } },
            label = { Text("Символ USDT-перпа Bybit") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
        val matches = availableSymbols.filter { it.startsWith(draft.symbol) && it != draft.symbol }.take(8)
        if (matches.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState())) {
            matches.forEach { OutlinedButton(onClick = { draft.symbol = it }) { Text(it) } }
        }
    }
    Text("Номинал ноги = маржа × плечо. Уровень i = P0 ± i×step: интервалы равные, дальняя нога N = N×step. Перецентровка и смена шага — только при полном flat; открытые позиции и TP не перестраиваются.",
        color = BotMuted, style = MaterialTheme.typography.bodySmall)
    Text("TP один на всю сторону: безубыточность после комиссий, taker/slippage и funding ± ATR-шаг × множитель. Дистанция не зависит от маржи и числа ног.",
        color = BotMuted, style = MaterialTheme.typography.bodySmall)
    Ihg1Num("SIM-эквити, USDT", draft.equity) { draft.equity = it }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.weight(1f)) { Ihg1Num("Маржа ноги", draft.margin) { draft.margin = it } }
        Box(Modifier.weight(1f)) { Ihg1Num("Плечо ×", draft.leverage) { draft.leverage = it } }
        Box(Modifier.weight(1f)) { Ihg1Num("N/сторона", draft.levels) { draft.levels = it } }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.weight(1f)) { Ihg1Num("ATR period", draft.atrPeriod) { draft.atrPeriod = it } }
        Box(Modifier.weight(1f)) { Ihg1Num("EMA span", draft.atrSpan) { draft.atrSpan = it } }
        Box(Modifier.weight(1f)) { Ihg1Num("Step scale", draft.stepScale) { draft.stepScale = it } }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.weight(1f)) { Ihg1Num("Min step %", draft.minStep) { draft.minStep = it } }
        Box(Modifier.weight(1f)) { Ihg1Num("Max step %", draft.maxStep) { draft.maxStep = it } }
        Box(Modifier.weight(1f)) { Ihg1Num("Refresh, мин", draft.refresh) { draft.refresh = it } }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Trailing Up", Modifier.weight(1f), color = BotMuted); Switch(draft.trailUp, { draft.trailUp = it })
        Text("Down", color = BotMuted); Switch(draft.trailDown, { draft.trailDown = it })
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.weight(1f)) { Ihg1Num("Knife ATR ×", draft.knifeMult) { draft.knifeMult = it } }
        Box(Modifier.weight(1f)) { Ihg1Num("Спред %", draft.knifeSpread) { draft.knifeSpread = it } }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.weight(1f)) { Ihg1Num("Стоп новых при убытке %", draft.maxLoss) { draft.maxLoss = it } }
        Box(Modifier.weight(1f)) { Ihg1Num("TP стороны, × ATR", draft.sideTarget) { draft.sideTarget = it } }
    }
}

@Composable
private fun Ihg1Create(onDone: () -> Unit) {
    val draft = remember { Ihg1Draft(Ihg1Config("", "BTCUSDT")) }
    val scope = rememberCoroutineScope(); var busy by remember { mutableStateOf(false) }; var error by remember { mutableStateOf("") }
    var symbols by remember { mutableStateOf<List<String>>(emptyList()) }
    LaunchedEffect(Unit) {
        symbols = runCatching { BybitApi("", "", BybitEnv.MAINNET).tickers("linear")
            .map { it.symbol }.filter { it.endsWith("USDT") }.distinct().sorted() }.getOrDefault(emptyList())
    }
    Ihg1Fields(draft, true, symbols)
    Text("Дубликат проверяется только внутри IHG1. Та же монета в IHG не блокируется. LIVE отсутствует.",
        color = BotMuted, style = MaterialTheme.typography.bodySmall)
    if (error.isNotBlank()) Text(error, color = BotRed)
    Button(onClick = {
        val config = draft.config("ihg1-" + UUID.randomUUID().toString().take(8))
        scope.launch {
            busy = true
            val result = RemotePanel.post("/api/ihg1", mapOf("action" to "add"), ihg1ConfigToJson(config))
            busy = false; result.onSuccess { onDone() }; error = result.exceptionOrNull()?.message ?: ""
        }
    }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text(if (busy) "СОЗДАНИЕ…" else "СОЗДАТЬ IHG1 НА VPS") }
}

@Composable
private fun Ihg1Editor(config: Ihg1Config, onMessage: (String) -> Unit) {
    val draft = remember(config) { Ihg1Draft(config) }; val scope = rememberCoroutineScope()
    Ihg1Fields(draft, false)
    Button(onClick = {
        scope.launch {
            onMessage(RemotePanel.post("/api/ihg1", mapOf("action" to "update", "id" to config.id),
                ihg1ConfigToJson(draft.config(config.id))).fold({ "Сохранено на VPS · открытый sizing не пересчитан" },
                { it.message ?: "Ошибка сохранения" }))
        }
    }, modifier = Modifier.fillMaxWidth()) { Text("Сохранить настройки IHG1") }
}

@Composable
private fun Ihg1Section(title: String, subtitle: String, accent: Color, expanded: Boolean = true,
    onToggle: (() -> Unit)? = null, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()
                .then(if (onToggle != null) Modifier.clickable { onToggle() } else Modifier)) {
                Column(Modifier.weight(1f)) {
                    Text(title, color = accent, fontWeight = FontWeight.Bold)
                    Text(subtitle, color = BotMuted, style = MaterialTheme.typography.labelSmall)
                }
                if (onToggle != null) Text(if (expanded) "▾" else "▸", color = accent)
            }
            if (expanded) { Spacer(Modifier.height(8.dp)); content() }
        }
    }
}

@Composable
private fun Ihg1Tile(label: String, value: String, color: Color, modifier: Modifier = Modifier) {
    Surface(modifier, color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.28f), shape = MaterialTheme.shapes.medium) {
        Column(Modifier.padding(horizontal = 6.dp, vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(label.uppercase(), color = BotMuted, style = MaterialTheme.typography.labelSmall,
                textAlign = TextAlign.Center, maxLines = 1)
            Text(value, color = color, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center, maxLines = 1)
        }
    }
}

@Composable
private fun Ihg1Num(label: String, value: String, onChange: (String) -> Unit) {
    OutlinedTextField(value = value, onValueChange = { onChange(it.filter { c -> c.isDigit() || c == '.' || c == ',' }) },
        label = { Text(label, maxLines = 2) }, modifier = Modifier.fillMaxWidth(), singleLine = true)
}

private fun String.num(fallback: Double) = replace(",", ".").toDoubleOrNull() ?: fallback
private fun money(v: Double): String = "%+.4f".format(v)
private fun price(v: Double): String = if (v >= 1) "%.4f".format(v) else "%.8f".format(v)
