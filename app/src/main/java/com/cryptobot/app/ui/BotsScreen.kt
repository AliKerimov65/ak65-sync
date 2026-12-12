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
import androidx.compose.foundation.Canvas
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.BorderStroke
import com.cryptobot.app.bybit.BybitApi
import com.cryptobot.app.bybit.BybitEnv
import com.cryptobot.app.bybit.BybitPortfolio
import com.cryptobot.app.rescue.RescueAction
import com.cryptobot.app.rescue.RescueAnalyzer
import com.cryptobot.app.rescue.RescueReport
import com.cryptobot.app.rescue.RescueScenario
import com.cryptobot.app.rescue.S7Calc
import com.cryptobot.app.data.Prefs
import com.cryptobot.app.engine.IhgBotManager
import com.cryptobot.app.engine.IhgTaskScanner
import com.cryptobot.app.engine.IhgConfig
import com.cryptobot.app.engine.Ihg2Leg
import com.cryptobot.app.engine.Ihg2LegStatus
import com.cryptobot.app.engine.Ihg2State
import com.cryptobot.app.engine.IhgNeuralUiState
import com.cryptobot.app.engine.ihg2LegMarginBase
import com.cryptobot.app.engine.IhgLegSide
import com.cryptobot.app.engine.IhgPosture
import com.cryptobot.app.engine.ActaBotManager
import com.cryptobot.app.engine.IhgCreationVerdict
import com.cryptobot.app.engine.IhgDeleteMode
import com.cryptobot.app.engine.ihgCreationVerdict
import com.cryptobot.app.engine.ihgBuildCreationConfig
import com.cryptobot.app.engine.ihgCreationConfigError
import com.cryptobot.app.engine.ihgDeleteMode
import com.cryptobot.app.engine.ihg2StateFromJson
import com.cryptobot.app.engine.ihgStoppedCardModel
import com.cryptobot.app.engine.ScannerOrderEngine
import com.cryptobot.app.data.ScannerOrderMode
import com.cryptobot.app.service.TradingService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import kotlin.math.max

private val BotGreen = Color(0xFF3FB950)
private val BotRed = Color(0xFFF85149)
private val BotOrange = Color(0xFFD29922)
private val BotBlue = Color(0xFF58A6FF)
private val BotMuted = Color(0xFF8B949E)
private val BotPurple = Color(0xFFBC8CFF)

private fun fNum(s: String): Double? = s.replace(",", ".").toDoubleOrNull()

private fun pf(v: Double): String = java.util.Locale.US.let {
    when {
        v >= 1000 -> String.format(it, "%,.1f", v); v >= 10 -> String.format(it, "%.2f", v)
        v >= 0.1 -> String.format(it, "%.4f", v); else -> String.format(it, "%.6f", v)
    }
}

private fun dzB(v: Double): Double = if (kotlin.math.abs(v) < 0.005) 0.0 else v
private fun signedUsd(v: Double): String = String.format(java.util.Locale.US, "%+.2f", dzB(v))
private fun pnlColor(v: Double): Color = when {
    dzB(v) > 0 -> BotGreen; dzB(v) < 0 -> BotRed; else -> BotMuted
}

@Composable
private fun BotCardBlock(
    title: String,
    summary: String = "",
    myKey: String = "",
    openKey: String? = null,
    onToggle: ((String?) -> Unit)? = null,
    accent: Color = BotBlue,
    content: @Composable () -> Unit,
) {
    // R130: раздел-аккордеон — шапка с основными показателями видна всегда;
    // onToggle != null → тело раскрывается по нажатию, открытие закрывает
    // предыдущий раздел (единый openKey на вкладке)
    val expanded = onToggle == null || openKey == myKey
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().then(
                    if (onToggle != null)
                        Modifier.clickable { onToggle(if (openKey == myKey) null else myKey) }
                    else Modifier)) {
                Column(Modifier.weight(1f)) {
                    Text(title, fontWeight = FontWeight.Bold, color = accent)
                    if (summary.isNotEmpty())
                        Text(summary, color = BotMuted,
                            style = MaterialTheme.typography.labelSmall)
                }
                if (onToggle != null)
                    Text(if (expanded) "▾" else "▸", color = accent,
                        fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.titleMedium)
            }
            if (expanded) {
                Spacer(Modifier.height(8.dp))
                content()
            }
        }
    }
}

@Composable
private fun NumField(label: String, value: String, onChange: (String) -> Unit, hint: String = "") {
    OutlinedTextField(
        value = value,
        onValueChange = { onChange(it.filter { c -> c.isDigit() || c == '.' || c == ',' }) },
        label = { Text(label) },
        placeholder = { if (hint.isNotEmpty()) Text(hint, color = BotMuted) },
        modifier = Modifier.fillMaxWidth(), singleLine = true
    )
}

@Composable
private fun SegRow(label: String, options: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    Column {
        Text(label, color = BotMuted, style = MaterialTheme.typography.bodySmall)
        Spacer(Modifier.height(4.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            options.forEachIndexed { i, opt ->
                OutlinedButton(
                    onClick = { onSelect(i) },
                    colors = ButtonDefaults.outlinedButtonColors(
                        containerColor = if (selected == i) BotBlue.copy(alpha = 0.3f) else Color.Transparent
                    ),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(
                        horizontal = 10.dp, vertical = 6.dp)
                ) { Text(opt, style = MaterialTheme.typography.bodySmall) }
            }
        }
    }
}

/** Выбор монеты: текстовое поле с выпадающим списком фьючерсов Bybit (по обороту). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SymbolPicker(symbol: String, onSymbol: (String) -> Unit, options: List<String>) {
    var expanded by remember { mutableStateOf(false) }
    val q = symbol.trim().uppercase()
    val filtered = options.filter { it.contains(q) }.take(15)
    ExposedDropdownMenuBox(
        expanded = expanded && filtered.isNotEmpty(),
        onExpandedChange = { expanded = it }
    ) {
        OutlinedTextField(
            value = symbol,
            onValueChange = { onSymbol(it.uppercase()); expanded = true },
            label = { Text("Символ (USDT-перп Bybit) — выбор из списка") },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded && filtered.isNotEmpty()) },
            modifier = Modifier.menuAnchor(MenuAnchorType.PrimaryEditable).fillMaxWidth(),
            singleLine = true
        )
        ExposedDropdownMenu(
            expanded = expanded && filtered.isNotEmpty(),
            onDismissRequest = { expanded = false }
        ) {
            filtered.forEach { s ->
                DropdownMenuItem(text = { Text(s) }, onClick = { onSymbol(s); expanded = false })
            }
        }
    }
}

@Composable
private fun StatChip(label: String, value: String, color: Color, modifier: Modifier = Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, color = BotMuted, style = MaterialTheme.typography.bodySmall)
        Text(value, color = color, fontWeight = FontWeight.Bold,
            style = MaterialTheme.typography.bodySmall)
    }
}

// ============================== ВКЛАДКА «БОТЫ» (IHG) ==============================

@Composable
fun BotsScreen() {
    val context = LocalContext.current
    val prefs = remember { Prefs(context) }
    val manager = remember { IhgBotManager.get(context) }
    val bots by manager.bots.collectAsState()
    var uiTick by remember { mutableStateOf(0L) }
    LaunchedEffect(Unit) {
        while (true) { delay(1_000); uiTick++ }
    }

    var showCreate by remember { mutableStateOf(false) }
    // R130: аккордеон вкладки — открытие раздела автоматически закрывает предыдущий
    var openSection by remember { mutableStateOf<String?>(null) }

    LazyColumn(Modifier.fillMaxSize().padding(vertical = 8.dp)) {
        item {
            uiTick.let { }
            IhgStatsHeader(manager, prefs)
        }
        // R311 «НЕЙРОСЕТЬ ДОМА»: живая работа нейросети IHG-2 — дома, во вкладке «БОТЫ»
        item {
            uiTick.let { }
            IhgNeuralWorkCard(manager)
        }
        // R101: встроенный сканер данных IHG — ДО карточки создания бота;
        // единственный источник рыночных данных ботов IHG
        item {
            uiTick.let { }
            IhgTaskScannerCard(openSection) { openSection = it }
        }
        item {
            BotCardBlock("Торговые боты (Infinity Hedge Grid)",
                summary = "ботов: ${bots.size}" +
                    (if (bots.isEmpty()) " — нажмите, чтобы создать первого"
                     else " — нажмите для управления"),
                myKey = "bots", openKey = openSection, onToggle = { openSection = it }) {
                Text(
                    "IHG-2: SIM или LIVE выбирается при создании. Мозг с первого тика " +
                    "оценивает режим рынка и управляет новыми решениями: сторона, setup, " +
                    "подтверждение, объём, инвалидация, цель и TTL. Без свежего решения, " +
                    "прошедшего риск-рельсы и нетто-EV, нового ордера нет. Старые корзины " +
                    "сопровождаются контурами выхода, REDUCE и S7. Результат оценивается " +
                    "по нетто-эквити после издержек. Рыночные данные поставляет сканер IHG: " +
                    "цена, funding, свечи трёх ТФ, стакан, поток и открытый интерес.",
                    color = BotMuted, style = MaterialTheme.typography.bodySmall
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(onClick = { showCreate = !showCreate },
                        colors = ButtonDefaults.buttonColors(containerColor = BotGreen)) {
                        Text(if (showCreate) "Скрыть" else "+ Создать бота")
                    }
                    if (bots.isNotEmpty()) {
                        OutlinedButton(onClick = { manager.stopAll() }) { Text("Стоп всех") }
                    }
                }
            }
        }

        if (showCreate) {
            item {
                CreateIhgCard(prefs, manager) {
                    showCreate = false
                }
            }
        }

        items(bots, key = { it.id }) { bot ->
            uiTick.let { }
            IhgBotCard(bot, manager, openSection) { openSection = it }
        }

    }
}

// ============================== R311 «НЕЙРОСЕТЬ ДОМА» ==============================

/** R311: блок «нейросеть в работе» перенесён из контура АЦТА домой, во вкладку
 *  «БОТЫ» — здесь живут её боты, её данные и её мозг (IhgBotManager). Одна строка
 *  на бота: режим СИМ/LIVE, закрытые циклы, котёл таяния, выданные дозы (R310) и
 *  живая заметка мозга — чем нейросеть занята прямо сейчас. */
@Composable
private fun IhgNeuralWorkCard(manager: IhgBotManager) {
    val bots by manager.bots.collectAsState()
    val states by produceState<List<Ihg2State>>(emptyList(), bots) {
        val flows = bots.mapNotNull { cfg -> manager.statesOf(cfg.id) }
        if (flows.isNotEmpty()) {
            kotlinx.coroutines.flow.combine(flows) { it.toList() }.collect { value = it }
        } else value = emptyList()
    }
    Card(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(Modifier.padding(14.dp)) {
            Text("🧠 IHG-2 — нейросеть в работе (управляет шагом, тейком, ногой)",
                fontWeight = FontWeight.Bold, color = BotPurple,
                style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(4.dp))
            if (bots.isEmpty()) {
                Text("Ботов нет — создайте первого ниже; здесь будет видна работа " +
                    "нейросети: решения, циклы, котёл таяния, дозы.",
                    color = BotMuted, style = MaterialTheme.typography.bodySmall)
            } else {
                bots.forEach { cfg ->
                    val st = states.firstOrNull { it.id == cfg.id }
                    if (st == null) {
                        Text("○ ${cfg.symbol}: не запущен", color = BotMuted,
                            style = MaterialTheme.typography.bodySmall)
                    } else {
                        val mode = if (st.liveMode) "LIVE" else "СИМ"
                        val doses = st.dosesL + st.dosesS
                        Text("${if (st.running) "●" else "○"} ${cfg.symbol} · $mode · " +
                            "циклов ${st.cyclesClosedL + st.cyclesClosedS}" +
                            (if (doses > 0) " · доз Л${st.dosesL}/Ш${st.dosesS}" else ""),
                            color = if (st.running) BotGreen else BotMuted,
                            fontWeight = FontWeight.Bold,
                            style = MaterialTheme.typography.bodySmall)
                        if (st.brainNote.isNotEmpty())
                            Text("🧠 ${st.brainNote}", color = BotMuted,
                                style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

// ============================== ШАПКА «РЕЗУЛЬТАТИВНОСТЬ» ==============================

@Composable
private fun IhgStatsHeader(manager: IhgBotManager, prefs: Prefs) {
    val bots by manager.bots.collectAsState()
    val enginesVer by manager.enginesVersion.collectAsState()
    val wallet by manager.walletEquity.collectAsState()
    // R149: виртуальный портфель симулятора — зеркало Bybit из менеджера
    // (опрос 60с, read-only): эквити, свободная/задействованная маржа,
    // открытые позиции рынка. Симулятор считает размеры и маржа-гейт от него.
    val hasApiKeys = prefs.apiKey.isNotBlank() && prefs.apiSecret.isNotBlank()
    val simPf by manager.simPortfolio.collectAsState()
    val hasAnyPaperBot = bots.any { it.paperMode }
    LaunchedEffect(hasApiKeys, hasAnyPaperBot) {
        if (hasApiKeys && hasAnyPaperBot) manager.ensureSimPortfolioMirror()
    }
    val walletSim = simPf?.equity ?: 0.0
    val walletSimMs = simPf?.tsMs ?: 0L
    val walletSimMode = wallet <= 0.0 && walletSim > 0.0
    val walletEff = if (wallet > 0.0) wallet else walletSim
    val walletMs = if (wallet > 0.0) prefs.ihgWalletEquityMs else walletSimMs
    val exchMap by manager.exchangePos.collectAsState()

    var floating = 0.0
    var posMargin = 0.0           // симуляция: маржа, связанная в позициях корзин
    var posNotional = 0.0         // симуляция: номинал позиций по текущей цене
    var exchMargin = 0.0          // биржа Bybit — маржа позиций ботов (сверка)
    var exchNotional = 0.0        // биржа Bybit — номинал позиций ботов
    var exchUPnl = 0.0            // биржа Bybit — плавающий брутто позиций
    var hasLiveBots = false
    var hasPaperBots = false
    var trades = 0
    var wins = 0
    var losses = 0
    var feesPaid = 0.0
    var funding = 0.0
    var firstStartMs = Long.MAX_VALUE
    for (bot in bots) {
        val st by remember(bot.id, enginesVer) {
            manager.statesOf(bot.id) ?: MutableStateFlow(Ihg2State(bot.id))
        }.collectAsState()
        floating += st.floatL + st.floatS
        if (bot.paperMode) {
            hasPaperBots = true
            if (st.lastPrice > 0) {
                val notional = st.legs.filter {
                    it.status == Ihg2LegStatus.FILLED && it.qty > 0 }
                    .sumOf { it.qty * st.lastPrice }
                posNotional += notional
                if (bot.leverage > 0) posMargin += notional / bot.leverage
            }
        } else {
            // позиции живого бота — биржа Bybit (агрегат сверки), не лоты ядра
            hasLiveBots = true
            val ep = exchMap[bot.symbol]
            val mk = if (ep != null && ep.mark > 0) ep.mark else st.lastPrice
            if (ep != null && ep.syncMs > 0 && mk > 0) {
                if (ep.longQty > 0) {
                    exchNotional += ep.longQty * mk
                    exchMargin += ep.longQty * mk /
                        (if (ep.longLev > 0) ep.longLev
                         else bot.leverage.toDouble()).coerceAtLeast(1.0)
                    exchUPnl += ep.longUPnl
                }
                if (ep.shortQty > 0) {
                    exchNotional += ep.shortQty * mk
                    exchMargin += ep.shortQty * mk /
                        (if (ep.shortLev > 0) ep.shortLev
                         else bot.leverage.toDouble()).coerceAtLeast(1.0)
                    exchUPnl += ep.shortUPnl
                }
            }
        }
        val t = st.cyclesClosedL + st.cyclesClosedS
        val w = st.cyclesWonL + st.cyclesWonS
        trades += t; wins += w; losses += (t - w)
        feesPaid += st.feesPaidTotal
        funding += st.fundingPaid
        if (st.startMs > 0 && st.startMs < firstStartMs) firstStartMs = st.startMs
    }

    // ── Периоды: живые / сутки / 5 дней / 7 дней / всего (R104) ──
    val today = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US)
        .format(java.util.Date())
    val day = if (prefs.gridStatsDayKey == today) prefs.gridStatsDayPnl else 0.0
    val all = prefs.gridStatsAllPnl
    val hist = prefs.gridStatsHistory()
    val w5 = prefs.gridStatsWindowPnl(5)
    val w7 = prefs.gridStatsWindowPnl(7)
    val p5 = prefs.gridStatsPrevWindowPnl(5)
    val p7 = prefs.gridStatsPrevWindowPnl(7)
    val hasP5 = prefs.gridStatsPrevWindowHasData(5)
    val hasP7 = prefs.gridStatsPrevWindowHasData(7)
    val yCal = java.util.Calendar.getInstance()
        .apply { add(java.util.Calendar.DAY_OF_YEAR, -1) }
    val yKey = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US)
        .format(yCal.time)
    val yesterday = hist[yKey]
    val daysTotal = when {
        firstStartMs != Long.MAX_VALUE ->
            ((System.currentTimeMillis() - firstStartMs) / 86_400_000L).toInt() + 1
        hist.isNotEmpty() -> hist.size
        else -> 0
    }
    val avgDay = if (daysTotal > 0) all / daysTotal else 0.0

    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        colors = CardDefaults.cardColors(containerColor = BybitTheme.Surface)
    ) {
        Column(Modifier.padding(14.dp)) {
            // ── R106: заголовок + обнуление всей статистики ──
            var resetAsk by remember { mutableStateOf(false) }
            Row(Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                Text("📊 Результативность IHG", fontWeight = FontWeight.Bold,
                    color = BybitTheme.Yellow)
                TextButton(onClick = { resetAsk = true }) {
                    Text("Обнулить", color = BybitTheme.Muted,
                        style = MaterialTheme.typography.bodySmall)
                }
            }
            if (resetAsk) {
                AlertDialog(
                    onDismissRequest = { resetAsk = false },
                    title = { Text("Обнулить статистику IHG?") },
                    text = {
                        Text("Будет очищена ВСЯ статистика результативности: " +
                            "реализованный ПнЛ («всего», сутки, окна 5/7 дней), " +
                            "дневная история и бары, сделки и WR, комиссии, фандинг, " +
                            "MaxDD и время в режимах — у всех IHG-ботов, включая " +
                            "остановленных. Стартовое время отсчёта — текущий момент.\n\n" +
                            "Открытые позиции, ордера, якорь и обучение " +
                            "автокоррекции НЕ затрагиваются.")
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            manager.resetAllStats()
                            resetAsk = false
                        }) { Text("Обнулить", color = BybitTheme.Red) }
                    },
                    dismissButton = {
                        TextButton(onClick = { resetAsk = false }) { Text("Отмена") }
                    })
            }
            Spacer(Modifier.height(6.dp))

            // ── Баланс: портфель Bybit ↔ открытые ботом позиции ──
            Text("БАЛАНС", color = BybitTheme.YellowDim,
                style = MaterialTheme.typography.labelSmall)
            Spacer(Modifier.height(4.dp))
            if (walletEff > 0) {
                val wAge = (System.currentTimeMillis() - walletMs).coerceAtLeast(0L)
                Text("Портфель Bybit (UTA): ${"%.2f".format(walletEff)} USDT" +
                    (if (walletSimMode)
                        " · зеркало для симулятора · обновлён ${ageTxt(wAge)} (опрос 60с)"
                     else " · обновлён ${ageTxt(wAge)}"),
                    color = BybitTheme.OnSurface,
                    style = MaterialTheme.typography.bodySmall)
            } else {
                Text("Портфель Bybit (UTA): нет данных" +
                    (if (hasApiKeys) " — зеркало опрашивается каждые 60с"
                     else " — нет API-ключей"),
                    color = BybitTheme.Muted, style = MaterialTheme.typography.bodySmall)
            }
            // R116 блок 2: «В позициях ботов (симуляция)» заменено раздельными
            // строками — биржа Bybit (сверка агрегатов) и симуляция (лоты).
            if (hasLiveBots)
                Text("Позиции ботов (биржа Bybit): маржа ${"%.2f".format(exchMargin)} USDT · " +
                    "номинал ${"%.2f".format(exchNotional)} USDT" +
                    (if (exchNotional > 0) " · плав. брутто ${"%+.2f".format(exchUPnl)} USDT" else ""),
                    color = BybitTheme.OnSurface, style = MaterialTheme.typography.bodySmall)
            if (hasPaperBots)
                Text("Позиции ботов (симуляция): маржа ${"%.2f".format(posMargin)} USDT · " +
                    "номинал ${"%.2f".format(posNotional)} USDT",
                    color = BybitTheme.OnSurface, style = MaterialTheme.typography.bodySmall)
            if (!hasLiveBots && !hasPaperBots)
                Text("Позиции ботов: боты не запущены",
                    color = BybitTheme.Muted, style = MaterialTheme.typography.bodySmall)
            Text("Плавающий нетто позиций: ${signedUsd(floating)} USDT",
                color = pnlColor(floating), style = MaterialTheme.typography.bodySmall)
            if (walletEff > 0) {
                val share = (exchMargin + posMargin) / walletEff * 100.0
                val shareColor = when {
                    share > 50.0 -> BybitTheme.Red
                    share > 25.0 -> BybitTheme.YellowDim
                    else -> BybitTheme.Green
                }
                Text("Доля портфеля в позициях ботов: ${"%.1f".format(share)}%",
                    color = shareColor, fontWeight = FontWeight.Bold,
                    style = MaterialTheme.typography.bodySmall)
            }

            // ── R149: виртуальный портфель — зеркало Bybit для симулятора ──
            simPf?.let { sp ->
                if (hasPaperBots) {
                    Spacer(Modifier.height(6.dp))
                    Text("🏦 ВИРТУАЛЬНЫЙ ПОРТФЕЛЬ — ЗЕРКАЛО BYBIT + БОТЫ (симулятор)",
                        color = BybitTheme.YellowDim,
                        style = MaterialTheme.typography.labelSmall)
                    Spacer(Modifier.height(2.dp))
                    val ve = manager.simVirtEquity()
                    if (ve != null) {
                        Text("вирт. эквити ${"%.2f".format(ve.equity)} USDT · свободно " +
                            "${"%.2f".format(ve.available)} USDT · обновлён " +
                            ageTxt((System.currentTimeMillis() - ve.tsMs)
                                .coerceAtLeast(0L)) + " назад (60с)",
                            color = BybitTheme.OnSurface,
                            style = MaterialTheme.typography.bodySmall)
                        Text("= зеркало ${"%.2f".format(ve.mirrorEquity)} + реализ. ботов " +
                            signedUsd(ve.realized) + " + плав. ботов " + signedUsd(ve.floating) +
                            " · маржа рынка ${"%.2f".format(sp.marginUsed)}" +
                            " + ботов ${"%.2f".format(ve.marginBots)} USDT",
                            color = BybitTheme.Muted,
                            style = MaterialTheme.typography.bodySmall)
                    } else {
                        Text("эквити ${"%.2f".format(sp.equity)} USDT · свободно " +
                            "${"%.2f".format(sp.available)} USDT · маржа рынка " +
                            "${"%.2f".format(sp.marginUsed)} USDT · обновлён " +
                            ageTxt((System.currentTimeMillis() - sp.tsMs)
                                .coerceAtLeast(0L)) + " назад (60с)",
                            color = BybitTheme.OnSurface,
                            style = MaterialTheme.typography.bodySmall)
                    }
                    if (sp.positions.isEmpty()) {
                        Text("открытых позиций на бирже нет — симулятор работает от чистого депозита",
                            color = BybitTheme.Muted,
                            style = MaterialTheme.typography.bodySmall)
                    } else {
                        sp.positions.take(6).forEach { p ->
                            Text("  ${p.symbol} ${if (p.isLong) "LONG" else "SHORT"} " +
                                "${p.size} · ср ${p.entryPrice} → ${p.markPrice} · " +
                                "плав. ${signedUsd(p.uPnl)} USDT · ROE " +
                                "${"%+.1f".format(p.roePct)}%",
                                color = pnlColor(p.uPnl),
                                style = MaterialTheme.typography.bodySmall)
                        }
                        if (sp.positions.size > 6)
                            Text("  … ещё ${sp.positions.size - 6} поз.",
                                color = BybitTheme.Muted,
                                style = MaterialTheme.typography.bodySmall)
                    }
                    Text("симулятор считает размер ног и маржа-гейт от ЭТОГО реального портфеля (R149)",
                        color = BybitTheme.Muted,
                        style = MaterialTheme.typography.labelSmall)
                }
            }

            Spacer(Modifier.height(10.dp))

            // ── Живые: плавающий нетто (полная ширина) ──
            PerfTile(
                label = "ЖИВЫЕ · плавающий нетто после комиссий и фандинга",
                value = signedUsd(floating) + " USDT",
                valueColor = pnlColor(floating),
                dynText = if (bots.isEmpty()) "нет ботов" else
                    "обновляется каждый тик сканера IHG · ботов: ${bots.size}",
                dynColor = BybitTheme.Muted,
                modifier = Modifier.fillMaxWidth(),
                big = true)
            Spacer(Modifier.height(6.dp))

            // ── Периоды 2×2: сутки / 5 дней / 7 дней / всего ──
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                val (dTxt, dCol) = perfDyn(day, yesterday ?: 0.0, yesterday != null, "вчера")
                PerfTile("СУТКИ", signedUsd(day) + " USDT", pnlColor(day),
                    dTxt, dCol, Modifier.weight(1f))
                val (w5Txt, w5Col) = perfDyn(w5, p5, hasP5, "пред. 5 дн")
                PerfTile("5 ДНЕЙ", signedUsd(w5) + " USDT", pnlColor(w5),
                    w5Txt, w5Col, Modifier.weight(1f))
            }
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                val (w7Txt, w7Col) = perfDyn(w7, p7, hasP7, "пред. 7 дн")
                PerfTile("7 ДНЕЙ", signedUsd(w7) + " USDT", pnlColor(w7),
                    w7Txt, w7Col, Modifier.weight(1f))
                PerfTile("ВСЕГО", signedUsd(all) + " USDT", pnlColor(all),
                    if (daysTotal > 0) "в среднем ${signedUsd(avgDay)}/сутки · $daysTotal дн"
                    else "с момента работы бота",
                    BybitTheme.Muted, Modifier.weight(1f))
            }
            Spacer(Modifier.height(4.dp))
            Text("сутки/окна — реализ. ПнЛ (нетто), локальная дата устройства; " +
                "динамика — сравнение с предыдущим равным периодом; " +
                "дневная история накапливается с v4.97.0",
                color = BybitTheme.Muted, style = MaterialTheme.typography.bodySmall)

            // ── Динамика по дням: бары реализ. ПнЛ за 14 суток ──
            if (hist.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text("ДИНАМИКА ПО ДНЯМ · 14 СУТОК", color = BybitTheme.YellowDim,
                    style = MaterialTheme.typography.labelSmall)
                Spacer(Modifier.height(4.dp))
                PerfHistoryBars(hist)
            }

            // ── Сводка исполнения ──
            Spacer(Modifier.height(8.dp))
            if (trades > 0) {
                val wr = if (wins + losses > 0) wins * 100.0 / (wins + losses) else 0.0
                Text("сделок $trades · WR ${"%.0f".format(wr)}% · комиссии " +
                    "−${"%.2f".format(feesPaid)} USDT" +
                    if (funding != 0.0) " · фандинг ${"%+.2f".format(funding)}" else "",
                    color = BybitTheme.Muted, style = MaterialTheme.typography.bodySmall)
            } else {
                Text("сделок пока нет · сутки = реализ. ПнЛ с 00:00",
                    color = BybitTheme.Muted, style = MaterialTheme.typography.bodySmall)
            }

            // ── годовая экстраполяция суточного реализованного ПнЛ ──
            if (bots.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                if (day != 0.0)
                    Text("годовые (лин. экстраполяция суток): ${"%+.1f".format(day * 365)} USDT",
                        color = BybitTheme.Muted, style = MaterialTheme.typography.bodySmall)
                ExpandableNote("⚠ Положительный реализованный ПнЛ циклов НЕ гарантирует " +
                    "положительный итог портфеля — итог зависит от плавающего ПнЛ открытых " +
                    "корзин, комиссий и фандинга.", BybitTheme.Yellow,
                    MaterialTheme.typography.bodySmall)
            }

        }
    }
}

/** R148: длинный пояснительный текст — по умолчанию 2 строки, раскрытие по тапу. */
@Composable
private fun ExpandableNote(text: String, color: Color,
                           style: androidx.compose.ui.text.TextStyle =
                               MaterialTheme.typography.labelSmall) {
    var open by remember { mutableStateOf(false) }
    Column(Modifier.clickable(
        indication = null,
        interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    ) { open = !open }) {
        Text(text, color = color, style = style,
            maxLines = if (open) Int.MAX_VALUE else 2,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        if (!open && text.length > 90)
            Text("подробнее ▸", color = BotBlue, style = MaterialTheme.typography.labelSmall)
    }
}

/** R104: плитка периода результативности в гамме Bybit (значение + динамика). */
@Composable
private fun PerfTile(label: String, value: String, valueColor: Color,
                     dynText: String, dynColor: Color, modifier: Modifier = Modifier,
                     big: Boolean = false) {
    Card(colors = CardDefaults.cardColors(containerColor = BybitTheme.SurfaceVar),
        modifier = modifier) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
            Text(label, color = BybitTheme.Muted,
                style = MaterialTheme.typography.labelSmall)
            Spacer(Modifier.height(2.dp))
            Text(value, color = valueColor, fontWeight = FontWeight.Bold,
                style = if (big) MaterialTheme.typography.headlineSmall
                        else MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(2.dp))
            Text(dynText, color = dynColor, style = MaterialTheme.typography.bodySmall)
        }
    }
}

/**
 * R104: динамика периода — дельта против предыдущего равного периода.
 * Возвращает подпись («▲ +x · +n% vs …») и торговый цвет (зелёный/красный).
 */
private fun perfDyn(cur: Double, prev: Double, hasPrev: Boolean,
                    prevLabel: String): Pair<String, Color> {
    if (!hasPrev) return "$prevLabel: нет данных" to BybitTheme.Muted
    val d = cur - prev
    val arrow = if (d >= 0) "▲" else "▼"
    val pct = if (kotlin.math.abs(prev) > 0.009)
        " · ${"%+.0f".format(d / kotlin.math.abs(prev) * 100)}%" else ""
    return "$arrow ${signedUsd(d)}$pct vs $prevLabel" to
        if (d >= 0) BybitTheme.Green else BybitTheme.Red
}

/** R104: бары дневного реализ. ПнЛ за последние 14 суток (Canvas, гамма Bybit). */
@Composable
private fun PerfHistoryBars(hist: Map<String, Double>) {
    val fmt = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US)
    val cal = java.util.Calendar.getInstance()
    cal.add(java.util.Calendar.DAY_OF_YEAR, -13)
    val vals = DoubleArray(14)
    for (i in 0..13) {
        vals[i] = hist[fmt.format(cal.time)] ?: 0.0
        cal.add(java.util.Calendar.DAY_OF_YEAR, 1)
    }
    Canvas(Modifier.fillMaxWidth().height(52.dp)) {
        val midY = size.height / 2f
        drawLine(BybitTheme.Muted.copy(alpha = 0.35f), Offset(0f, midY),
            Offset(size.width, midY), strokeWidth = 1.dp.toPx())
        val maxAbs = vals.maxOf { kotlin.math.abs(it) }.takeIf { it > 0 } ?: 1.0
        val slot = size.width / vals.size
        val barW = slot * 0.62f
        vals.forEachIndexed { i, v ->
            if (v != 0.0) {
                val h = (kotlin.math.abs(v) / maxAbs * (midY - 2.dp.toPx()))
                    .toFloat().coerceAtLeast(1.dp.toPx())
                drawRect(
                    color = if (v >= 0) BybitTheme.Green else BybitTheme.Red,
                    topLeft = Offset(i * slot + (slot - barW) / 2f,
                        if (v >= 0) midY - h else midY),
                    size = Size(barW, h))
            }
        }
    }
}

// ============================== СОЗДАНИЕ IHG-БОТА ==============================

/** Заголовок секции мастера создания (R35). */
@Composable
private fun CfgSection(title: String) {
    Spacer(Modifier.height(10.dp))
    Text(title, color = BotBlue, fontWeight = FontWeight.Bold,
        style = MaterialTheme.typography.bodySmall)
    Spacer(Modifier.height(6.dp))
}

/** Пояснение-подсказка под параметром (R35). */
@Composable
private fun CfgHint(text: String, color: Color = BotMuted) {
    Spacer(Modifier.height(3.dp))
    Text(text, color = color, style = MaterialTheme.typography.bodySmall)
}

/** R203: сворачиваемый блок описаний мастера создания — единый паттерн «▸/▾». */
@Composable
private fun CfgSpoiler(title: String, content: @Composable () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Spacer(Modifier.height(3.dp))
    Column(Modifier.fillMaxWidth().clickable { open = !open }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (open) "▾ " else "▸ ", color = BotMuted,
                style = MaterialTheme.typography.bodySmall)
            Text(title, color = BotBlue, fontWeight = FontWeight.Bold,
                style = MaterialTheme.typography.bodySmall)
        }
        if (open) {
            Spacer(Modifier.height(2.dp))
            content()
        }
    }
}

private fun tfLabelUi(tfMin: Int): String =
    if (tfMin < 60) "${tfMin}м" else "${tfMin / 60}ч"

private fun ageTxt(ageMs: Long): String = when {
    ageMs < 0 -> "—"
    ageMs < 60_000 -> "${ageMs / 1_000}с назад"
    ageMs < 3_600_000 -> "${ageMs / 60_000}м назад"
    else -> "${ageMs / 3_600_000}ч назад"
}

@Composable
private fun CreateIhgCard(prefs: Prefs, manager: IhgBotManager, onDone: () -> Unit) {
    var symbol by remember { mutableStateOf("BTCUSDT") }
    var liveMode by remember { mutableStateOf(false) }
    var paperEquity by remember { mutableStateOf("1000") }
    var legEquityPct by remember { mutableStateOf("1.0") }
    var leverage by remember { mutableStateOf(5) }
    var maxLev by remember { mutableStateOf(25) }
    var targetPnl by remember { mutableStateOf("") }
    var targetActionIdx by remember { mutableStateOf(0) }
    var protectiveStop by remember { mutableStateOf(true) }
    var liveConfirm by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var symbolOptions by remember { mutableStateOf<List<String>>(emptyList()) }
    var walletBal by remember { mutableStateOf<Double?>(null) }
    var exchPositions by remember {
        mutableStateOf<List<com.cryptobot.app.data.PositionInfo>>(emptyList()) }
    var adoptIdx by remember { mutableStateOf(0) } // 0=не выбрано, 1=отказ, 2=адопция
    var adoptConfirm by remember { mutableStateOf(false) }

    val appCtx = com.cryptobot.app.CryptoBotApp.instance
    val symUpper = symbol.trim().uppercase()

    LaunchedEffect(symUpper, liveMode) {
        val api = BybitApi("", "", BybitEnv.MAINNET)
        if (symbolOptions.isEmpty()) {
            symbolOptions = runCatching {
                api.tickers("linear").filter { it.symbol.endsWith("USDT") }
                    .sortedByDescending { it.turnover24h }.map { it.symbol }
            }.getOrDefault(emptyList())
        }
        adoptIdx = 0
        exchPositions = emptyList()
        walletBal = null
        if (symUpper.isNotBlank()) {
            runCatching { api.maxLeverage(symUpper) }.getOrNull()?.let { ml ->
                if (ml > 0) maxLev = ml
            }
            if (liveMode && prefs.apiKey.isNotBlank()) {
                val authApi = BybitApi(prefs.apiKey, prefs.apiSecret, prefs.environment)
                runCatching { authApi.positions() }.getOrNull()?.let { list ->
                    exchPositions = list.filter { it.symbol == symUpper && it.size > 0.0 }
                }
                runCatching { authApi.walletBalanceUsdt() }.getOrNull()?.let {
                    if (it > 0.0) walletBal = it
                }
            }
        }
    }

    val ihgBots by manager.bots.collectAsState()
    val scannerOrders by ScannerOrderEngine.get(appCtx).orders.collectAsState()
    val activeScannerOrder = scannerOrders.firstOrNull { it.symbol == symUpper && it.isActive }
    val actaRunningSyms = ActaBotManager.get(appCtx).runningSymbols()
    val exchLong = exchPositions.filter { it.side == com.cryptobot.app.data.Side.BUY }.sumOf { it.size }
    val exchShort = exchPositions.filter { it.side == com.cryptobot.app.data.Side.SELL }.sumOf { it.size }
    val verdict = ihgCreationVerdict(
        symbol = symUpper,
        newPaper = !liveMode,
        ihgSymbols = ihgBots.map { it.symbol }.toSet(),
        actaRunningSymbols = actaRunningSyms,
        scannerRealActive = activeScannerOrder?.mode == ScannerOrderMode.REAL,
        scannerPaperActive = activeScannerOrder?.mode == ScannerOrderMode.PAPER,
        exchLong = exchLong, exchShort = exchShort,
    )
    val dupBot = ihgBots.firstOrNull { it.symbol == symUpper }
    val enginesVerW by manager.enginesVersion.collectAsState()
    val dupStateFlow = remember(dupBot?.id, enginesVerW) { dupBot?.let { manager.statesOf(it.id) } }
    val dupState by (dupStateFlow?.collectAsState()
        ?: remember { mutableStateOf(Ihg2State(id = dupBot?.id ?: "")) })
    val lock = manager.portfolioLockInfo()
    val riskEquity = if (!liveMode) fNum(paperEquity) else walletBal

    fun doCreate() {
        val equity = fNum(paperEquity)
        if (!liveMode && (equity == null || equity <= 0.0)) {
            error = "Виртуальный эквити должен быть больше нуля"; return
        }
        val pct = fNum(legEquityPct)
        if (pct == null || pct !in 0.1..10.0) {
            error = "Доля эквити на новую позицию: от 0,1% до 10%"; return
        }
        val target = if (targetPnl.isBlank()) null else fNum(targetPnl)
        if (!targetPnl.isBlank() && (target == null || target <= 0.0)) {
            error = "Цель нетто-эквити должна быть больше нуля или поле оставьте пустым"; return
        }
        if (liveMode && prefs.apiKey.isBlank()) {
            error = "Для LIVE задайте API-ключи Read+Trade в настройках Bybit"; return
        }
        if (liveMode && !liveConfirm) {
            error = "Подтвердите запуск реальной торговли"; return
        }
        val cfg = ihgBuildCreationConfig(com.cryptobot.app.engine.IhgCreationDraft(
            id = UUID.randomUUID().toString().take(8),
            symbol = symUpper,
            paperMode = !liveMode,
            paperEquityUsdt = equity ?: 1000.0,
            legEquityPct = pct,
            leverage = leverage,
            maxLeverage = maxLev,
            targetPnlUsdt = target,
            targetAction = if (target != null) targetActionIdx else 0,
            stopLossOnStopPct = 0.0,
            stopLossOnStopAtrMult = if (liveMode && protectiveStop) 2.0 else 0.0,
        ))
        ihgCreationConfigError(cfg, if (liveMode) walletBal ?: 0.0 else 0.0)?.let {
            error = it; return
        }
        if (!manager.addBot(cfg)) {
            error = "Бот по ${cfg.symbol} уже существует — одна монета = один бот"
            return
        }
        TradingService.start(appCtx)
        manager.startBot(cfg.id)
        onDone()
    }

    BotCardBlock("Новый IHG-бот", summary = "мозг решает · оператор задаёт границы") {
        CfgSection("1 · Режим работы")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth()) {
            Surface(
                modifier = Modifier.weight(1f).clickable { liveMode = false; liveConfirm = false },
                shape = MaterialTheme.shapes.medium,
                color = if (!liveMode) BotBlue.copy(alpha = 0.14f)
                    else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.25f),
                border = BorderStroke(if (!liveMode) 2.dp else 1.dp,
                    if (!liveMode) BotBlue else BotMuted.copy(alpha = 0.35f)),
            ) {
                Column(Modifier.padding(10.dp)) {
                    Text("СИМУЛЯЦИЯ", fontWeight = FontWeight.Bold,
                        color = if (!liveMode) BotBlue else BotMuted,
                        style = MaterialTheme.typography.bodySmall)
                    Text("Виртуальный портфель и исполнение по рыночным данным. " +
                        "Реальные ордера не отправляются.",
                        color = BotMuted, style = MaterialTheme.typography.labelSmall)
                }
            }
            Surface(
                modifier = Modifier.weight(1f).clickable { liveMode = true },
                shape = MaterialTheme.shapes.medium,
                color = if (liveMode) BybitTheme.Yellow.copy(alpha = 0.12f)
                    else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.25f),
                border = BorderStroke(if (liveMode) 2.dp else 1.dp,
                    if (liveMode) BybitTheme.Yellow else BotMuted.copy(alpha = 0.35f)),
            ) {
                Column(Modifier.padding(10.dp)) {
                    Text("LIVE", fontWeight = FontWeight.Bold,
                        color = if (liveMode) BybitTheme.Yellow else BotMuted,
                        style = MaterialTheme.typography.bodySmall)
                    Text("Реальные ордера Bybit. Нужны Hedge Mode, UTA и ключ Read+Trade.",
                        color = BotMuted, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
        if (!liveMode) {
            Spacer(Modifier.height(6.dp))
            NumField("Виртуальный эквити, USDT", paperEquity, { paperEquity = it }, "1000")
            CfgHint("Капитал только для симуляции. Зеркало Bybit используется для сверки, " +
                "не для выставления реальных ордеров.")
        }

        CfgSection("2 · Инструмент")
        SymbolPicker(symbol, { symbol = it; error = null }, symbolOptions)
        CfgHint("USDT-перпетуалы Bybit по обороту за 24 часа. Одна монета = один IHG-бот.")
        when (val v = verdict) {
            is IhgCreationVerdict.Block -> {
                Spacer(Modifier.height(4.dp))
                Text("⛔ " + v.reason, color = BotRed, fontWeight = FontWeight.Bold,
                    style = MaterialTheme.typography.bodySmall)
                if (v.reason.startsWith("IHG-бот") && dupBot != null && !dupState.running &&
                    dupState.legs.any { it.status == Ihg2LegStatus.FILLED }) {
                    CfgHint("У существующего бота есть позиции без активного управления. " +
                        "Откройте его карточку ниже и используйте «Оживить позиции».", BotOrange)
                }
            }
            is IhgCreationVerdict.WarnExchange -> CfgHint(
                "На бирже уже есть позиция по $symUpper. Выберите отказ или адопцию ниже.", BotOrange)
            else -> {
                if (activeScannerOrder?.mode == ScannerOrderMode.PAPER)
                    CfgHint("Paper-ордер сканера по $symUpper не конфликтует с этим ботом.")
                if (!liveMode && (symUpper in actaRunningSyms ||
                        activeScannerOrder?.mode == ScannerOrderMode.REAL))
                    CfgHint("По $symUpper работает живой контур. SIM ему не мешает; " +
                        "создание LIVE по той же монете будет заблокировано.")
            }
        }
        if (liveMode && exchPositions.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            exchPositions.forEach { p ->
                Card(colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))) {
                    Column(Modifier.padding(10.dp)) {
                        Text((if (p.side == com.cryptobot.app.data.Side.BUY) "ЛОНГ" else "ШОРТ") +
                            " ${p.size} ${p.symbol} · плечо ${"%.0f".format(p.leverage)}x",
                            fontWeight = FontWeight.Bold,
                            color = if (p.side == com.cryptobot.app.data.Side.BUY) BotGreen else BotRed,
                            style = MaterialTheme.typography.bodySmall)
                        Text("вход ${pf(p.entryPrice)} · марк ${pf(p.markPrice)} · " +
                            "плавающий PnL ${"%+.2f".format(p.unrealisedPnl)} USDT",
                            color = if (p.unrealisedPnl >= 0) BotGreen else BotRed,
                            style = MaterialTheme.typography.bodySmall)
                        Text("ликвидация ${if (p.liqPrice > 0) pf(p.liqPrice) else "—"} · " +
                            "SL ${if (p.stopLoss > 0) pf(p.stopLoss) else "—"} / " +
                            "TP ${if (p.takeProfit > 0) pf(p.takeProfit) else "—"}",
                            color = BotMuted, style = MaterialTheme.typography.bodySmall)
                    }
                }
                Spacer(Modifier.height(4.dp))
            }
            SegRow("Существующая позиция", listOf("Отказ", "Принять под управление"),
                adoptIdx - 1) { adoptIdx = it + 1 }
            CfgHint(when (adoptIdx) {
                1 -> "Создание отменено. Закройте позицию сами или выберите адопцию."
                2 -> "Адопция: сверка передаст позицию в общий учёт бота. Новых автономных " +
                    "доз усреднения не будет; дальнейшие действия выполняются по решениям мозга."
                else -> "Нужен явный выбор: отказ или принятие позиции под управление."
            }, if (adoptIdx == 1) BotRed else BotOrange)
        } else if (liveMode && prefs.apiKey.isBlank()) {
            CfgHint("Позиции и UTA не проверены: API-ключи не заданы. LIVE будет заблокирован.", BotOrange)
        }
        CfgHint("До запуска монета не сканируется. После запуска мозг создаст отдельное " +
            "задание IHG-сканера с собственными периодами и таймфреймами.")

        CfgSpoiler("Как принимается торговое решение") {
            CfgHint("Мозг определяет режим, сторону, setup, зону, триггер, объём, инвалидацию, " +
                "цель и срок жизни плана. Новый ордер возможен только по свежему решению, " +
                "прошедшему риск-рельсы и проверку нетто-EV после издержек. UNCERTAIN, " +
                "недостаток данных или касание цены без подтверждения не открывают позицию. " +
                "Старые корзины продолжают сопровождаться отдельными контурами выхода и S7.", BotBlue)
        }

        CfgSection("3 · Капитал и ограничения")
        if (liveMode) CfgHint("База риск-расчётов — подтверждённый эквити UTA" +
            (walletBal?.let { ": ${"%.2f".format(it)} USDT" } ?: "; будет сверен при запуске") + ".")
        NumField("Потолок маржи новой позиции, % эквити", legEquityPct,
            { legEquityPct = it }, "1.0")
        CfgHint("Это верхняя граница, а не обязательный объём. Мозг может уменьшить позицию " +
            "по риску до инвалидации, волатильности, ликвидности и общему портфельному лимиту.")
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Плечо ${leverage.coerceIn(1, maxLev.coerceAtLeast(1))}x",
                style = MaterialTheme.typography.bodySmall,
                color = if (leverage > 10) BotOrange else BotBlue)
            Spacer(Modifier.weight(1f))
            Text("максимум Bybit ${maxLev}x", color = BotMuted,
                style = MaterialTheme.typography.bodySmall)
        }
        if (maxLev > 1) {
            Slider(value = leverage.coerceIn(1, maxLev).toFloat(),
                onValueChange = { leverage = it.toInt().coerceIn(1, maxLev) },
                valueRange = 1f..maxLev.toFloat(), steps = (maxLev - 2).coerceAtLeast(0))
        }
        riskEquity?.takeIf { it > 0.0 }?.let { eq ->
            val marginCap = eq * ((fNum(legEquityPct) ?: 0.0) / 100.0)
            CfgHint("Потолок сейчас: маржа ≈ ${"%.2f".format(marginCap)} USDT, " +
                "номинал ≈ ${"%.2f".format(marginCap * leverage)} USDT. " +
                "Плечо меняет маржу и ликвидационный риск, не качество прогноза.")
        }
        Spacer(Modifier.height(6.dp))
        if (lock.blocked) CfgHint("Портфельное ограничение: просадка ${lock.side} уже " +
            "${"%.1f".format(lock.sideDef)} USDT. Снижение капитала или доли позиции " +
            "не снимает существующий риск автоматически.", BotOrange)

        CfgSection("4 · Завершение и защита")
        NumField("Цель по нетто-эквити, USDT (необязательно)", targetPnl,
            { targetPnl = it }, "пусто = без цели")
        CfgHint("Сверяются реализованный и плавающий PnL, открытый funding и издержки " +
            "от текущего якоря. Это не цель прибыли на каждую сделку.")
        if ((fNum(targetPnl) ?: 0.0) > 0.0) {
            Spacer(Modifier.height(6.dp))
            SegRow("После достижения цели",
                listOf("Остановить", "Новая отметка", "Закрыть и удалить"), targetActionIdx) {
                targetActionIdx = it
            }
            CfgHint(when (targetActionIdx) {
                1 -> "Цель снимается, якорь нетто-эквити переносится, работа продолжается."
                2 -> "Позиции закрываются тейкером, ордера отзываются, бот удаляется."
                else -> "Бот останавливается; существующие TP на бирже остаются."
            }, if (targetActionIdx == 2) BotOrange else BotMuted)
        }
        if (liveMode) {
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(checked = protectiveStop, onCheckedChange = { protectiveStop = it })
                Spacer(Modifier.width(6.dp))
                Text("Страховочный стоп при остановке бота",
                    style = MaterialTheme.typography.bodySmall)
            }
            CfgHint(if (protectiveStop)
                "При остановке SL рассчитывается как 2×ATR фактического быстрого ТФ. " +
                    "Предварительное сканирование монеты не требуется."
                else "При обычной остановке дополнительный страховочный SL не выставляется.")
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(checked = liveConfirm, onCheckedChange = { liveConfirm = it })
                Spacer(Modifier.width(6.dp))
                Text("Подтверждаю реальные ордера и риск потери средств",
                    color = BotOrange, style = MaterialTheme.typography.bodySmall)
            }
        }

        error?.let {
            Spacer(Modifier.height(6.dp))
            Text(it, color = BotRed, style = MaterialTheme.typography.bodySmall)
        }
        (verdict as? IhgCreationVerdict.Block)?.let { v ->
            CfgHint("Кнопка неактивна: " + v.reason, BotOrange)
        }
        if (verdict is IhgCreationVerdict.WarnExchange && adoptIdx != 2)
            CfgHint("Кнопка неактивна: выберите действие по существующей позиции.", BotOrange)
        Spacer(Modifier.height(8.dp))
        Button(
            onClick = {
                when (val v = verdict) {
                    is IhgCreationVerdict.Block -> { error = v.reason; return@Button }
                    is IhgCreationVerdict.WarnExchange -> {
                        if (adoptIdx != 2) {
                            error = "Выберите отказ или принятие позиции под управление"
                            return@Button
                        }
                        adoptConfirm = true
                        return@Button
                    }
                    else -> doCreate()
                }
            },
            enabled = verdict !is IhgCreationVerdict.Block &&
                (verdict !is IhgCreationVerdict.WarnExchange || adoptIdx == 2),
            colors = ButtonDefaults.buttonColors(containerColor = BotGreen),
            modifier = Modifier.fillMaxWidth()
        ) { Text(if (liveMode) "Создать и запустить LIVE" else "Создать и запустить SIM") }
        if (adoptConfirm) {
            AlertDialog(
                onDismissRequest = { adoptConfirm = false },
                title = { Text("Принять позицию под управление?") },
                text = { Text("По $symUpper на бирже: ЛОНГ $exchLong, ШОРТ $exchShort. " +
                    "Позиция войдёт в общий учёт и риск-лимиты бота. Новых автономных доз " +
                    "усреднения не будет. Выходы и защитные действия выполняются по решениям " +
                    "мозга и правилам LIVE-исполнения. Продолжить?") },
                confirmButton = {
                    TextButton(onClick = { adoptConfirm = false; doCreate() }) {
                        Text("Принять и запустить")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { adoptConfirm = false }) { Text("Отмена") }
                },
            )
        }
        Spacer(Modifier.height(4.dp))
        CfgHint("После запуска мозг работает с первого тика, но сделка появляется только " +
            "при подтверждённом плане. Прибыль и положительное EV не гарантируются.")
    }
}

// ============================== КАРТОЧКА РАБОТАЮЩЕГО IHG-БОТА ==============================

@Composable
private fun IhgBotCard(config: IhgConfig, manager: IhgBotManager,
                       openKey: String?, onToggle: (String?) -> Unit) {
    val enginesVer by manager.enginesVersion.collectAsState()
    val stateFlow = remember(config.id, enginesVer) { manager.statesOf(config.id) }
    val state by (stateFlow?.collectAsState() ?: remember { mutableStateOf(Ihg2State(config.id)) })

    // Персональное задание мозга и снимок именно этого botId, а не общий символьный поток.
    val scanner = remember { IhgTaskScanner.get(com.cryptobot.app.CryptoBotApp.instance) }
    val feedStatus by scanner.status.collectAsState()
    val scanTask = feedStatus.tasks.firstOrNull { it.spec.botId == config.id }
    val scanSpec = scanTask?.spec
    val snap = scanner.snapshot(config.id)
    val fastLbl = tfLabelUi(snap?.fastTfMin?.takeIf { it > 0 } ?: scanSpec?.fastTfMin ?: 15)
    val trendLbl = tfLabelUi(snap?.trendTfMin?.takeIf { it > 0 } ?: scanSpec?.trendTfMin ?: 60)
    val price = state.lastPrice
    val floatingPnl = state.floatL + state.floatS
    // R310-А: показ — ВИРТУАЛЬНОЕ эквити (база + реализ + плав ЭТОГО бота);
    // превью ноги (equitySize) — от базы сайзинга ядра (без плавающего).
    // R369 П1/П2: база учитывает ручной SIM-эквити (приоритет над зеркалом),
    // источник базы показывается явно — размер ордера перестаёт быть «чёрным ящиком».
    val equityBaseUi = when {
        !config.paperMode -> if (state.mirrorEquity > 0.0) state.mirrorEquity else state.equity0
        config.simEquityOverrideUsdt > 0.0 -> config.simEquityOverrideUsdt
        state.mirrorEquity > 0.0 -> state.mirrorEquity
        else -> state.equity0
    }
    val equitySrc = when {
        !config.paperMode -> "UTA Bybit"
        config.simEquityOverrideUsdt > 0.0 -> "ручной SIM"
        state.mirrorEquity > 0.0 -> "зеркало Bybit"
        else -> "paper-старт"
    }
    val equitySize = equityBaseUi + state.realizedPnl
    val equity = if (config.paperMode) equitySize + floatingPnl
        else if (state.mirrorEquity > 0.0) state.mirrorEquity
        else state.equity0 + state.realizedPnl
    val filledLegs = state.legs.filter { it.status == Ihg2LegStatus.FILLED && it.qty > 0 }
    val placedLegs = state.legs.filter { it.status == Ihg2LegStatus.PLACED }
    val longs = filledLegs.count { it.side == IhgLegSide.LONG }
    val shorts = filledLegs.count { it.side == IhgLegSide.SHORT }

    val statusColor = if (state.running) BotGreen else BotRed
    val statusText = if (state.running) "РАБОТАЕТ" else "ОСТАНОВЛЕН"

    // аккордеон карточек + фирменная гамма Bybit для LIVE-режима
    val myKey = "bot:${config.id}"
    val expanded = openKey == myKey
    val liveAccent = !config.paperMode
    val accent = if (liveAccent) BybitTheme.Yellow else BotBlue
    // R343: направление цены — от предыдущего бара, не от якоря старой сетки.
    val previousPrice = state.chartCandles.takeIf { it.size >= 2 }
        ?.get(state.chartCandles.lastIndex - 1)?.close ?: 0.0

    Card(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        border = if (liveAccent)
            BorderStroke(1.dp, BybitTheme.YellowDim.copy(alpha = 0.55f)) else null,
        colors = CardDefaults.cardColors(containerColor =
            if (liveAccent) BybitTheme.Surface else MaterialTheme.colorScheme.surface)
    ) {
        Column(Modifier.padding(14.dp)) {
            // ── Заголовок (шапка аккордеона — нажатие раскрывает/сворачивает) ──
            Row(verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().clickable {
                    onToggle(if (expanded) null else myKey)
                }) {
                Text(config.symbol, fontWeight = FontWeight.Bold,
                    color = if (liveAccent) BybitTheme.Yellow
                        else MaterialTheme.colorScheme.onSurface)
                if (price > 0) {
                    val direction = when {
                        previousPrice <= 0.0 || price == previousPrice -> 0
                        price > previousPrice -> 1
                        else -> -1
                    }
                    Spacer(Modifier.padding(4.dp))
                    Text((if (direction > 0) "▲ " else if (direction < 0) "▼ " else "· ") + pf(price),
                        color = if (direction > 0) BotGreen else if (direction < 0) BotRed else BotMuted,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodyMedium)
                }
                Spacer(Modifier.weight(1f))
                Text(if (config.paperMode) "СИМУЛЯЦИЯ" else "LIVE",
                    color = if (config.paperMode) BotBlue else BybitTheme.Yellow,
                    style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold)
                Spacer(Modifier.padding(4.dp))
                Text(statusText, color = statusColor, style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Bold)
                Spacer(Modifier.padding(4.dp))
                Text(if (expanded) "▾" else "▸", color = accent,
                    fontWeight = FontWeight.Bold,
                    style = MaterialTheme.typography.titleMedium)
            }
            // основные показатели в шапке — видны и в сложенном виде
            Text("нетто ${signedUsd(state.netPnl())} USDT · реализ. кэш " +
                "${signedUsd(state.realizedPnl)} USDT · ноги Л$longs/Ш$shorts · " +
                "входов ждёт ${placedLegs.size}",
                color = BotMuted, style = MaterialTheme.typography.labelSmall)
            // R301: нейросеть активна с первого тика — её строка видна всегда
            if (state.brainNote.isNotBlank()) {
                Spacer(Modifier.height(2.dp))
                Text("🧠 " + state.brainNote, color = BotBlue,
                    style = MaterialTheme.typography.bodySmall)
            }
            // последнее событие ядра (R372 UI-1: событие-дубль brainNote
            // из brainSay не рендерим — одна и та же строка дважды = мусор)
            state.events.firstOrNull()?.takeIf {
                it.isNotBlank() && it != "🧠 ${state.brainNote}"
            }?.let { ev ->
                Spacer(Modifier.height(2.dp))
                Text(ev, color = if (ev.startsWith("⚠") || ev.startsWith("⛔")) BotOrange
                    else BotMuted, style = MaterialTheme.typography.bodySmall)
            }
            // причина последнего отказа запуска — постоянно на карточке
            val failWhy = remember(enginesVer) { manager.startFailReasonOf(config.id) }
            if (!state.running && !failWhy.isNullOrBlank()) {
                Spacer(Modifier.height(4.dp))
                Text("⛔ Последний запуск не удался: $failWhy", color = BotRed,
                    style = MaterialTheme.typography.bodySmall)
            }
            // тело карточки — раскрывается по нажатию на шапку (аккордеон)
            if (expanded) {
            // ── состояние связи со сканером IHG (единственный источник данных) ──
            run {
                val ageMs = if (snap != null && snap!!.priceAtMs > 0)
                    System.currentTimeMillis() - snap!!.priceAtMs else -1L
                val fresh = snap != null && scanSpec != null && ageMs >= 0 &&
                    ageMs <= scanSpec.pricePeriodMs * 3L && snap.revision == scanSpec.revision
                Spacer(Modifier.height(4.dp))
                Text("🛰 Сканер IHG: " + when {
                    scanSpec == null && !state.running ->
                        "задание снято — открытой позиции и pending нет"
                    snap != null -> "rev ${snap.revision} · снимок ${ageTxt(ageMs)} · бары " +
                        "${snap.fastCandles.size}/${snap.trendCandles.size} " +
                        "($fastLbl/$trendLbl) · funding ${"%+.3f".format(snap.fundingRate8h * 100)}%/8ч"
                    else -> "персональный снимок ${config.symbol} ещё не загружен"
                }, color = if (fresh || (scanSpec == null && !state.running)) BotMuted else BotOrange,
                    style = MaterialTheme.typography.bodySmall)
                if (!fresh && (scanSpec != null || state.running))
                    Text("⚠ данные сканера отсутствуют или устарели — бот работает по последнему " +
                        "снимку; состояние загрузки — в карточке сканера выше",
                        color = BotOrange, style = MaterialTheme.typography.bodySmall)
            }
            // ── маржа в работе (R364: ножницы и котёл удалены из ядра/снимка) ──
            run {
                if (state.frzL > 0.0 || state.frzS > 0.0) {
                    Spacer(Modifier.height(2.dp))
                    Text("🧊 Маржа в работе: ЛОНГ ${"%.1f".format(state.frzL)} USDT · " +
                        "ШОРТ ${"%.1f".format(state.frzS)} USDT",
                        color = BotMuted, style = MaterialTheme.typography.bodySmall)
                }
            }
            // ── R343: фактический маршрут Entry Core, без режима механической сетки ──
            Spacer(Modifier.height(5.dp))
            Text("Маршрут мозга: ${ihgRegimeRoute(state.regime)}",
                color = BotBlue, fontWeight = FontWeight.Bold,
                style = MaterialTheme.typography.bodySmall)
            Text("HTF ${ihgHtfDirection(state.htfDir)} · уверенность структуры ${state.structConf}" +
                (if (state.atrPct > 0) " · ATR ${"%.3f".format(state.atrPct)}%" else "") +
                (if (state.adx > 0) " · ADX ${"%.0f".format(state.adx)}" else ""),
                color = BotMuted, style = MaterialTheme.typography.bodySmall)
            // ── Реальные риск-рамки Entry Core и Engine. Это потолки, не обещание объёма. ──
            run {
                val levCap = config.maxLeverage.coerceAtLeast(1)
                var levDrag by remember(config.id) { mutableStateOf<Float?>(null) }
                var marginDrag by remember(config.id, config.autoLegSizing) { mutableStateOf<Float?>(null) }
                val levShow = (levDrag?.toInt() ?: config.leverage).coerceIn(1, levCap)
                val marginCap = ihg2LegMarginBase(config.autoLegSizing, config.legEquityPct,
                    config.legMarginUsdt, equitySize)
                val hasOpenPos = filledLegs.isNotEmpty() || state.qtyL > 0 || state.qtyS > 0
                Spacer(Modifier.height(6.dp))
                Text("🛡 Риск-рамки новых входов", fontWeight = FontWeight.Bold,
                    style = MaterialTheme.typography.bodySmall, color = BotBlue)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Плечо ${levShow}x" + (if (levDrag != null && levShow != config.leverage)
                        " (отпустите — применится)" else ""),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (levShow > 25) BotRed else if (levShow > 5) BotOrange else BotGreen)
                    Spacer(Modifier.weight(1f))
                    Text("максимум Bybit ${levCap}x",
                        color = BotMuted, style = MaterialTheme.typography.bodySmall)
                }
                if (levCap > 1) {
                    Slider(value = levShow.toFloat(),
                        onValueChange = { levDrag = it.coerceIn(1f, levCap.toFloat()) },
                        onValueChangeFinished = {
                            val v = levDrag?.toInt()
                            levDrag = null
                            if (v != null && v != config.leverage) manager.setLeverage(config.id, v)
                        },
                        valueRange = 1f..levCap.toFloat(),
                        steps = (levCap - 2).coerceAtLeast(0))
                }
                if (hasOpenPos)
                    Text("⚠ Смена плеча на Bybit пересчитает маржу и ликвидацию живой позиции",
                        color = BotOrange, style = MaterialTheme.typography.bodySmall)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(onClick = { manager.setSizingMode(config.id, true) }) {
                        Text("Потолок · % эквити",
                            color = if (config.autoLegSizing) BotGreen else BotMuted,
                            fontWeight = if (config.autoLegSizing) FontWeight.Bold else FontWeight.Normal,
                            style = MaterialTheme.typography.bodySmall)
                    }
                    Spacer(Modifier.padding(2.dp))
                    OutlinedButton(onClick = { manager.setSizingMode(config.id, false) }) {
                        Text("Потолок · фикс USDT",
                            color = if (!config.autoLegSizing) BotGreen else BotMuted,
                            fontWeight = if (!config.autoLegSizing) FontWeight.Bold else FontWeight.Normal,
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (config.autoLegSizing) {
                    val pctShow = (marginDrag ?: config.legEquityPct.toFloat()).coerceIn(0.5f, 5.0f)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("потолок маржи на вход", style = MaterialTheme.typography.bodySmall,
                            color = BotBlue)
                        Spacer(Modifier.weight(1f))
                        Text("${"%.1f".format(pctShow)}% эквити",
                            color = if (marginDrag != null) BotOrange else BotMuted,
                            style = MaterialTheme.typography.bodySmall)
                    }
                    Slider(value = pctShow,
                        onValueChange = { marginDrag = it },
                        onValueChangeFinished = {
                            val v = marginDrag
                            marginDrag = null
                            if (v != null && v.toDouble() != config.legEquityPct)
                                manager.setLegSizing(config.id, true, v.toDouble(), config.legMarginUsdt)
                        },
                        valueRange = 0.5f..5.0f, steps = 44)
                } else {
                    val usdtShow = (marginDrag ?: config.legMarginUsdt.toFloat()).coerceIn(5f, 200f)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("потолок маржи на вход", style = MaterialTheme.typography.bodySmall,
                            color = BotBlue)
                        Spacer(Modifier.weight(1f))
                        Text("${"%.0f".format(usdtShow)} USDT",
                            color = if (marginDrag != null) BotOrange else BotMuted,
                            style = MaterialTheme.typography.bodySmall)
                    }
                    Slider(value = usdtShow,
                        onValueChange = { marginDrag = it },
                        onValueChangeFinished = {
                            val v = marginDrag
                            marginDrag = null
                            if (v != null && v.toDouble() != config.legMarginUsdt)
                                manager.setLegSizing(config.id, false, config.legEquityPct, v.toDouble())
                        },
                        valueRange = 5f..200f, steps = 38)
                }
                Text("рамка ≈ ${"%.2f".format(marginCap)} USDT маржи / " +
                    "${"%.2f".format(marginCap * levShow)} USDT номинала " +
                    "(база: эквити ${"%.2f".format(equitySize)} USDT · $equitySrc). " +
                    "Итоговый объём может быть меньше: его ограничивают риск до инвалидации, " +
                    "ATR, ликвидность и портфельные лимиты.",
                    color = BotMuted, style = MaterialTheme.typography.bodySmall)
                // R369 П1: ручной SIM-эквити — альтернатива зеркалу портфеля Bybit.
                if (config.paperMode) {
                    var eqOvTxt by remember(config.id, config.simEquityOverrideUsdt) {
                        mutableStateOf(if (config.simEquityOverrideUsdt > 0.0)
                            "%.0f".format(config.simEquityOverrideUsdt) else "")
                    }
                    Spacer(Modifier.height(4.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("⚖ Эквити SIM", style = MaterialTheme.typography.bodySmall,
                            color = BotBlue, fontWeight = FontWeight.Bold)
                        Spacer(Modifier.weight(1f))
                        Text(if (config.simEquityOverrideUsdt > 0.0)
                            "ручной — зеркало отключено" else "зеркало портфеля Bybit",
                            color = if (config.simEquityOverrideUsdt > 0.0) BotOrange else BotMuted,
                            style = MaterialTheme.typography.bodySmall)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = eqOvTxt,
                            onValueChange = { eqOvTxt = it.filter { c -> c.isDigit() || c == '.' || c == ',' } },
                            label = { Text("Свой эквити, USDT (пусто = зеркало)",
                                style = MaterialTheme.typography.bodySmall) },
                            placeholder = { Text("10000", color = BotMuted) },
                            modifier = Modifier.weight(1f), singleLine = true)
                        Spacer(Modifier.padding(4.dp))
                        OutlinedButton(onClick = {
                            val v = eqOvTxt.replace(",", ".").toDoubleOrNull() ?: 0.0
                            manager.setSimEquityOverride(config.id, if (v > 0.0) v else 0.0)
                        }) { Text("OK", style = MaterialTheme.typography.bodySmall) }
                    }
                }
            }
            Text(
                "лоты сторон: лонг $longs / шорт $shorts в позиции · ордеров входа " +
                    "ждёт ${placedLegs.size} · эквити ${"%.2f".format(equity)} USDT" +
                    (if (config.paperMode && state.mirrorAvailable > 0)
                        " · свободно зеркала ${"%.2f".format(state.mirrorAvailable)} USDT" else ""),
                color = BotMuted, style = MaterialTheme.typography.bodySmall
            )
            ExchangePositionsBlock(state, config, manager)
            // ── время работы + статистика ядра ──
            if (state.startMs > 0) {
                val durMs = (System.currentTimeMillis() - state.startMs).coerceAtLeast(0L)
                val fmtT = java.text.SimpleDateFormat("dd.MM HH:mm", java.util.Locale.getDefault())
                Text(
                    "старт ${fmtT.format(java.util.Date(state.startMs))} · в работе " +
                        "${durMs / 3_600_000}ч ${(durMs / 60_000) % 60}м · циклы Л" +
                        "${state.cyclesClosedL}/Ш${state.cyclesClosedS} · корзины сейчас " +
                        "Л${state.cLegsL}+Ш${state.cLegsS} ног",
                    color = BotMuted, style = MaterialTheme.typography.bodySmall
                )
            }

            // ── R343: график доступен с чистого старта, без позиции и legacy-якорей ──
            Spacer(Modifier.height(8.dp))
            IhgGridChart(state, config)
            // ── Спасатель-наблюдатель — выпадающая панель S0–S6 ──
            Spacer(Modifier.height(4.dp))
            IhgRescueObserverPanel(config, state, manager)
            // ── R319 «СЛОН»: S7 «Выход из ножниц» — ручной контур ──
            IhgS7Panel(config, state, manager)
            Spacer(Modifier.height(8.dp))

            // ── ПнЛ ──
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                StatChip("Нетто ПнЛ", signedUsd(state.netPnl()), pnlColor(state.netPnl()))
                StatChip("Реализ. кэш", signedUsd(state.realizedPnl), pnlColor(state.realizedPnl))
                val t = state.cyclesClosedL + state.cyclesClosedS
                val w = state.cyclesWonL + state.cyclesWonS
                StatChip("Сделок", "$t (WR " +
                    "${if (t > 0) "%.0f".format(w * 100.0 / t) else "—"}%)", BotBlue)
            }
            Spacer(Modifier.height(6.dp))
            // ── доходность по направлениям — раздельный контроль сторон ──
            SidePnlRow(state)
            Spacer(Modifier.height(4.dp))
            // расшифровка плавающего нетто (% задейств. маржи / % эквити) и экспозиция
            run {
                val deployed = filledLegs.filter { it.fillPrice > 0 }
                    .sumOf { it.qty * it.fillPrice } / config.leverage.coerceAtLeast(1)
                val notional = if (price > 0) filledLegs.sumOf { it.qty } * price else 0.0
                if (deployed > 0) {
                    Text("плавающий = ${"%+.1f".format(floatingPnl / deployed * 100)}% задейств. маржи" +
                        (if (equity > 0) " / ${"%+.1f".format(floatingPnl / equity * 100)}% эквити" else ""),
                        color = pnlColor(floatingPnl), style = MaterialTheme.typography.bodySmall)
                    Text("экспозиция Σ ${"%.2f".format(notional)} USDT · задейств. маржа " +
                        "${"%.2f".format(deployed)} USDT · эфф. плечо ×${"%.1f".format(notional / deployed)}",
                        color = BotMuted, style = MaterialTheme.typography.bodySmall)
                }
            }
            Text(
                "комиссии −${"%.4f".format(state.feesPaidTotal)} USDT · фандинг " +
                    "${"%+.4f".format(state.fundingPaid)} USDT (− уплачен / + получен) · сегодня " +
                    "${"%+.2f".format(state.dayNetPnl)} USDT нетто (сделок ${state.dayDeals}, побед ${state.dayWins})",
                color = BotMuted, style = MaterialTheme.typography.bodySmall
            )
            // ── целевая прибыль и действие после достижения ──
            config.targetPnlUsdt?.let { target ->
                val done = state.netPnlSinceAnchor().coerceAtLeast(0.0)
                Text("🎯 Цель +${"%.2f".format(target)} USDT: выполнено " +
                    "${"%.2f".format(done.coerceAtMost(target))} из ${"%.2f".format(target)} · после: " +
                    when (config.targetAction) {
                        1 -> "перезапуск (цель банкуется, работа продолжается)"
                        2 -> "полное закрытие (позиции тейкером, отзыв ВСЕХ ордеров)"
                        else -> "стоп бота (TP позиций остаются на бирже)"
                    },
                    color = BotBlue, style = MaterialTheme.typography.bodySmall)
                // действие по цели меняется прямо в карточке монеты — на ходу
                SegRow("Действие после достижения цели (на ходу)",
                    listOf("Стоп бота", "Перезапуск", "Полное закрытие"), config.targetAction) {
                    manager.setTargetAction(config.id, it)
                }
            }

            // ── R343: фактические решения мозга, WAIT и паспорта исполнения ──
            if (state.startMs > 0) {
                Spacer(Modifier.height(10.dp))
                NeuralPanel(config, manager)
                Spacer(Modifier.height(6.dp))
                BrainPanel(state)
            }

            // ── Кнопки ──
            Spacer(Modifier.height(10.dp))
            // блок «позиции без активного управления» для остановленного бота:
            // данные — из персистентного снимка (движок может отсутствовать в памяти)
            val ctx = LocalContext.current
            val stoppedModel = remember(config.id, state.running, enginesVer) {
                if (state.running) null
                else {
                    val snapSt = Prefs(ctx).loadIhg2State(config.id)
                        ?.let { ihg2StateFromJson(it) } ?: state
                    ihgStoppedCardModel(snapSt,
                        tpOnExchange = snapSt.legs.filter { it.status == Ihg2LegStatus.FILLED }
                            .let { open ->
                                if (open.isEmpty()) null
                                else (open.none { it.side == IhgLegSide.LONG } ||
                                        snapSt.tpOrderIdL.isNotEmpty() || snapSt.tpL > 0) &&
                                    (open.none { it.side == IhgLegSide.SHORT } ||
                                        snapSt.tpOrderIdS.isNotEmpty() || snapSt.tpS > 0)
                            })
                }
            }
            var reviveConfirm by remember(config.id) { mutableStateOf(false) }
            var deleteConfirm by remember(config.id) { mutableStateOf(false) }
            if (stoppedModel != null) {
                val m = stoppedModel!!
                Spacer(Modifier.height(4.dp))
                Text("Позиций без активного управления: ${m.positionsCount} " +
                    "(плавающий ≈ ${"%+.2f".format(m.floatingUsdt)} USDT по последней цене; " +
                    "TP на бирже: " + when (m.tpOnExchange) {
                        true -> "да"; false -> "нет"; null -> "неизвестно"
                    } + ")",
                    color = BotOrange, style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Bold)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (state.running) {
                    OutlinedButton(onClick = { manager.stopBot(config.id) }) { Text("Стоп") }
                } else {
                    Button(onClick = {
                        if (stoppedModel != null) reviveConfirm = true
                        else {
                            TradingService.start(com.cryptobot.app.CryptoBotApp.instance)
                            manager.startBot(config.id)
                        }
                    }, colors = ButtonDefaults.buttonColors(containerColor = BotGreen)) {
                        Text(if (stoppedModel != null) "Оживить позиции" else "Старт")
                    }
                }
                OutlinedButton(onClick = {
                    // удаление бота с позициями — только через диалог
                    val hasPos = filledLegs.isNotEmpty() || stoppedModel != null
                    if (ihgDeleteMode(hasPos) == IhgDeleteMode.DIALOG) deleteConfirm = true
                    else manager.removeBot(config.id)
                },
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = BotRed)) { Text("Удалить") }
            }
            // диалог оживления — что именно произойдёт
            if (reviveConfirm) {
                AlertDialog(
                    onDismissRequest = { reviveConfirm = false },
                    title = { Text("Оживить позиции?") },
                    text = {
                        Text("1) Бот перезапустится с сохранённым состоянием (ноги, якоря, " +
                            "статистика, нейросеть).\n2) Позиции подхватятся сверкой с биржей; " +
                            "отсутствующие TP будут выставлены заново.\n3) Управление позицией " +
                            "сразу принимает нейросеть IHG-2.\n4) Если при остановке выставлялся " +
                            "страховочный стоп позиций — он остаётся на бирже; снимите его " +
                            "в Bybit вручную, если не нужен.")
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            reviveConfirm = false
                            TradingService.start(com.cryptobot.app.CryptoBotApp.instance)
                            manager.startBot(config.id)
                        }) { Text("Оживить") }
                    },
                    dismissButton = {
                        TextButton(onClick = { reviveConfirm = false }) { Text("Отмена") }
                    },
                )
            }
            // диалог удаления бота с позициями — три ветки
            if (deleteConfirm) {
                val m = stoppedModel
                val posInfo = if (m != null)
                    "Позиций без активного управления: ${m.positionsCount} " +
                        "(плавающий ≈ ${"%+.2f".format(m.floatingUsdt)} USDT)."
                else "Позиций в работе: ${filledLegs.size} " +
                    "(плавающий ≈ ${"%+.2f".format(floatingPnl)} USDT)."
                AlertDialog(
                    onDismissRequest = { deleteConfirm = false },
                    title = { Text("Удалить бота с позициями?") },
                    text = {
                        Text("$posInfo\n\nВыберите судьбу позиций:\n• «Закрыть тейкером» — " +
                            "все ордера снимаются (включая TP), позиции закрываются рынком " +
                            "перед удалением;\n• «Оставить с TP» — TP остаются на бирже, " +
                            "позиции доживут под защитой тейков без управления ботом.")
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            deleteConfirm = false
                            manager.removeBotWithTakerClose(config.id)
                        }) { Text("Закрыть тейкером и удалить", color = BotRed) }
                    },
                    dismissButton = {
                        Column {
                            TextButton(onClick = {
                                deleteConfirm = false
                                manager.removeBot(config.id)
                            }) { Text("Удалить, оставив позиции с TP на бирже") }
                            TextButton(onClick = { deleteConfirm = false }) { Text("Отмена") }
                        }
                    },
                )
            }
            if (!config.paperMode) {
                Spacer(Modifier.height(4.dp))
                Text("Стоп/удаление отзывает входы и усреднения IHG; TP открытых позиций " +
                    "ОСТАЮТСЯ на бирже (позиции под защитой тейков); сами позиции НЕ " +
                    "закрываются — управляйте ими в Bybit.",
                    color = BotMuted, style = MaterialTheme.typography.bodySmall)
            }
            }
        }
    }
}
/**
 * Доходность по направлениям — 🟢 ЛОНГ и 🔴 ШОРТ раздельно: реализованный
 * нетто циклов стороны, плавающий нетто, закрытые циклы/победы и корзина.
 */
@Composable
private fun SidePnlRow(state: Ihg2State) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        SidePnlCard(true, state, Modifier.weight(1f))
        SidePnlCard(false, state, Modifier.weight(1f))
    }
}

@Composable
private fun SidePnlCard(isLong: Boolean, state: Ihg2State, modifier: Modifier = Modifier) {
    val realized = if (isLong) state.cyclesNetL else state.cyclesNetS
    val floating = if (isLong) state.floatL else state.floatS
    val closed = if (isLong) state.cyclesClosedL else state.cyclesClosedS
    val won = if (isLong) state.cyclesWonL else state.cyclesWonS
    val basket = if (isLong) state.cLegsL else state.cLegsS
    val frozen = if (isLong) state.frzL else state.frzS
    val paused = if (isLong) state.brainPausedL else state.brainPausedS
    val color = if (isLong) BotGreen else BotRed
    Card(modifier, colors = CardDefaults.cardColors(containerColor = color.copy(alpha = 0.07f))) {
        Column(Modifier.padding(8.dp)) {
            Text((if (isLong) "🟢 ЛОНГ" else "🔴 ШОРТ") + (if (paused) " · 🧠 пауза входов" else ""),
                color = color, fontWeight = FontWeight.Bold,
                style = MaterialTheme.typography.bodySmall)
            Text("реализ. ${signedUsd(realized)} USDT",
                color = pnlColor(realized), style = MaterialTheme.typography.labelSmall)
            Text("плав. ${signedUsd(floating)} USDT" +
                (if (frozen > 0) " · маржа ${"%.1f".format(frozen)}" else ""),
                color = pnlColor(floating), style = MaterialTheme.typography.labelSmall)
            Text("циклы $closed (побед $won) · корзина $basket ног",
                color = BotMuted, style = MaterialTheme.typography.labelSmall)
        }
    }
}

/**
 * «Биржевая правда» — позиции сторон. LIVE — агрегат Bybit из снимка сверки
 * менеджера; СИМ — зеркало того же принципа из состояния ядра (R301: исполненные
 * входы стороны сливаются в одну позицию с усреднённой ценой, как на бирже).
 */
@Composable
private fun ExchangePositionsBlock(
    state: Ihg2State, config: IhgConfig, manager: IhgBotManager,
) {
    Spacer(Modifier.height(3.dp))
    if (!config.paperMode) {
        val exchMap by manager.exchangePos.collectAsState()
        val ep = exchMap[config.symbol]
        if (ep == null || ep.syncMs <= 0) {
            Text("🏦 Позиции на бирже (Bybit): ожидание первой сверки…",
                color = BotMuted, style = MaterialTheme.typography.bodySmall)
            return
        }
        val ageS = ((System.currentTimeMillis() - ep.syncMs) / 1000).coerceAtLeast(0)
        Text("🏦 Позиции на бирже (Bybit, сверка ${ageS}с назад):",
            color = BotMuted, style = MaterialTheme.typography.bodySmall)
        if (ep.longQty <= 0 && ep.shortQty <= 0) {
            Text("· открытых позиций нет — мозг оценивает условия входа",
                color = BotMuted, style = MaterialTheme.typography.bodySmall)
        } else {
            if (ep.longQty > 0)
                ExchPosLine(true, ep.longQty, ep.longAvg, ep.longUPnl, ep.longLiq, state.qtyL,
                    ep.longSl, ep.longTp)
            if (ep.shortQty > 0)
                ExchPosLine(false, ep.shortQty, ep.shortAvg, ep.shortUPnl, ep.shortLiq, state.qtyS,
                    ep.shortSl, ep.shortTp)
        }
    } else {
        // СИМ: агрегат ядра — тот же принцип «много входов стороны = одна
        // позиция с усреднённой ценой», маржа и лимиты — от зеркала портфеля
        Text("🏦 Позиция (симуляция — зеркало биржевой механики):",
            color = BotMuted, style = MaterialTheme.typography.bodySmall)
        if (state.qtyL <= 0 && state.qtyS <= 0) {
            Text("· открытых позиций нет — мозг оценивает условия входа",
                color = BotMuted, style = MaterialTheme.typography.bodySmall)
        } else {
            if (state.qtyL > 0) PaperPosLine(true, state.qtyL, state.avgL, state.lastPrice, state.tpL)
            if (state.qtyS > 0) PaperPosLine(false, state.qtyS, state.avgS, state.lastPrice, state.tpS)
        }
    }
}

@Composable
private fun ExchPosLine(
    isLong: Boolean, qty: Double, avg: Double, uPnl: Double, liq: Double, engQty: Double,
    sl: Double = 0.0, tp: Double = 0.0,
) {
    val color = if (isLong) BotGreen else BotRed
    Text((if (isLong) "🟢 ЛОНГ" else "🔴 ШОРТ") +
        ": ${fq(qty)} шт · средняя ${pf(avg)} · номинал ≈ ${"%.2f".format(qty * avg)} USDT",
        color = color, style = MaterialTheme.typography.bodySmall)
    // Сверка с учётом лотов движка (допуск 0.2% — пыль шага объёма)
    val match = qty <= 0 || kotlin.math.abs(engQty - qty) / qty <= 0.002
    Text("· плав. ${"%+.2f".format(uPnl)} USDT" +
        (if (liq > 0) " · ликвидация ≈ ${pf(liq)}" else "") +
        (if (sl > 0) " · SL ${pf(sl)}" else "") +
        (if (tp > 0) " · TP ${pf(tp)}" else "") +
        " · учёт лотов ${fq(engQty)} шт " + (if (match) "✓" else "⚠ Δ ${fq(kotlin.math.abs(engQty - qty))} шт"),
        color = if (match) BotMuted else BotRed,
        style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun PaperPosLine(isLong: Boolean, qty: Double, avg: Double, lastPrice: Double, posTp: Double) {
    if (qty <= 0) return
    val pnl = (if (isLong) lastPrice - avg else avg - lastPrice) * qty   // брутто
    val color = if (isLong) BotGreen else BotRed
    Text((if (isLong) "🟢 ЛОНГ" else "🔴 ШОРТ") +
        ": ${fq(qty)} шт · средняя ${pf(avg)} · номинал ≈ ${"%.2f".format(qty * avg)} USDT · " +
        "плав. брутто ${"%+.2f".format(pnl)}" +
        (if (posTp > 0) " · ТП позиции ${pf(posTp)}" else ""),
        color = color, style = MaterialTheme.typography.bodySmall)
}

/**
 * R343: панель мозга показывает только фактический маршрут, точные WAIT и
 * паспорта решений, которые реально прошли в Engine. Механических прогнозов
 * сеточного круга и обещаний будущей прибыли здесь нет.
 */
@Composable
private fun NeuralPanel(config: IhgConfig, manager: IhgBotManager) {
    // Диск и ONNX-хэши не трогаем main thread: Compose получает готовый снимок.
    val nnState by produceState<IhgNeuralUiState?>(initialValue = null, config.id, config) {
        while (true) {
            value = withContext(Dispatchers.IO) { manager.neuralState(config.id) }
            delay(2_000)
        }
    }
    val nn = nnState ?: return
    var showVersions by remember(config.id) { mutableStateOf(false) }
    var pendingLive by remember(config.id) { mutableStateOf<String?>(null) }
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(
        containerColor = if (nn.liveEnabled) BybitTheme.YellowDim.copy(alpha = 0.10f)
        else BotBlue.copy(alpha = 0.07f))) {
        Column(Modifier.padding(10.dp)) {
            Text("🧠 Temporal TCN · ${nn.architecture}", color = BotBlue,
                fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall)
            Text("${nn.status} · ${nn.mode} · ${nn.modelVersion}",
                color = if (nn.lastError.isNotBlank()) BotRed else MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.bodySmall)
            Text("общий SIM dataset: ${nn.samples} примеров · ${nn.campaigns} кампаний · " +
                "${nn.symbols} монет" + (if (nn.training) " · идёт обучение" else ""),
                color = BotMuted, style = MaterialTheme.typography.bodySmall)
            Text("execution OOS: ${nn.executionSamples} фактических HEDGE-ордеров · " +
                (if (nn.executionValidated) "допущена отдельно" else "ещё обучается; LIVE закрыт"),
                color = BotMuted, style = MaterialTheme.typography.labelSmall)
            Text("Валидация: ${nn.lastValidation}", color = BotMuted,
                style = MaterialTheme.typography.labelSmall)
            if (nn.lastError.isNotBlank())
                Text("⚠ ${nn.lastError}", color = BotRed, style = MaterialTheme.typography.bodySmall)
            if (config.paperMode) {
                Text("TCN управляет SIM с первого запуска. До отдельной execution-валидации " +
                    "действует ограниченное исследование ×0.25, не доказанное преимущество. " +
                    "Shadow не создаёт fill-меток; NOFILL возможен только после реального ORDER.",
                    color = BotMuted, style = MaterialTheme.typography.labelSmall)
                if (nn.availableVersions.size > 1) {
                    TextButton(onClick = { manager.rollbackNeuralSim(config.id) }) {
                        Text("↩ Откатить SIM к предыдущей версии")
                    }
                }
            } else {
                Text(if (nn.liveEnabled) "LIVE закреплён за выбранной вручную версией. " +
                    "Автоматического обучения и подмены модели нет."
                else "LIVE bypass: TCN не влияет на ордера. Автоматический перенос SIM → LIVE запрещён.",
                    color = if (nn.liveEnabled) BybitTheme.Yellow else BotMuted,
                    style = MaterialTheme.typography.labelSmall)
                if (nn.liveEnabled) {
                    OutlinedButton(onClick = { manager.setNeuralLive(config.id, null) }) {
                        Text("Отключить TCN от LIVE")
                    }
                } else {
                    TextButton(onClick = { showVersions = !showVersions }) {
                        Text(if (showVersions) "Скрыть версии" else "Выбрать validated-версию для LIVE")
                    }
                    if (showVersions) {
                        if (nn.liveVersions.isEmpty())
                            Text("Версий с direction+execution валидацией пока нет", color = BotOrange,
                                style = MaterialTheme.typography.bodySmall)
                        nn.liveVersions.forEach { version ->
                            TextButton(onClick = { pendingLive = version }) { Text(version) }
                        }
                    }
                }
            }
        }
    }
    pendingLive?.let { version ->
        AlertDialog(onDismissRequest = { pendingLive = null },
            title = { Text("Ручной допуск TCN в LIVE?") },
            text = { Text("Будет закреплена версия $version. Она начнёт влиять на новые " +
                "LIVE-решения этой монеты. Независимый риск-контур останется обязательным. " +
                "Это не подтверждение будущей прибыльности.") },
            confirmButton = { TextButton(onClick = {
                manager.setNeuralLive(config.id, version); pendingLive = null; showVersions = false
            }) { Text("Допустить в LIVE") } },
            dismissButton = { TextButton(onClick = { pendingLive = null }) { Text("Отмена") } })
    }
}

@Composable
private fun BrainPanel(state: Ihg2State) {
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = BotBlue.copy(alpha = 0.07f))
    ) {
        Column(Modifier.padding(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("🧠 Мозг IHG-2 · решения и исполнение", color = BotBlue,
                    fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.weight(1f))
                Text("команд ${state.brainActs}", color = BotMuted,
                    style = MaterialTheme.typography.bodySmall)
            }
            // R373: поза контура по уставу — план верхнего уровня всегда в лицо
            runCatching { IhgPosture.valueOf(state.posture) }.getOrNull()?.let { posture ->
                Spacer(Modifier.height(2.dp))
                Text("устав R373 · поза: ${posture.title} — ${posture.brief}",
                    color = BotBlue, style = MaterialTheme.typography.labelSmall)
            }
            if (state.brainNote.isNotBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(state.brainNote, color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.bodySmall)
            }
            Spacer(Modifier.height(4.dp))
            IhgCoinSidePlan(state, IhgLegSide.LONG)
            Spacer(Modifier.height(5.dp))
            IhgCoinSidePlan(state, IhgLegSide.SHORT)
            Spacer(Modifier.height(4.dp))
            Text("оценка каждые 5с · новый вход только из полного свежего плана · " +
                "Engine независимо проверяет паспорт, риск и исполнение",
                color = BotMuted, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun IhgCoinSidePlan(state: Ihg2State, side: IhgLegSide) {
    val isLong = side == IhgLegSide.LONG
    val sideName = if (isLong) "ЛОНГ" else "ШОРТ"
    val sideColor = if (isLong) BotGreen else BotRed
    val leg = ihgLatestDecisionLeg(state, side)
    val paused = if (isLong) state.brainPausedL else state.brainPausedS
    val why = (if (isLong) state.brainEntryWhyL else state.brainEntryWhyS).trim()
    // R372 UI-2: статус читается из ПЛАНА, а не из ног. Старая логика по ногам
    // врала «активного плана нет» при живом плане без выставленных уровней.
    val plan = state.campaign.activePlan
    val planSideLevels = plan?.decisions?.count { it.side == side } ?: 0
    val placedSide = state.legs.count {
        it.side == side && it.status == Ihg2LegStatus.PLACED && it.decisionId.isNotBlank()
    }
    val filledSide = state.legs.count { it.side == side && it.status == Ihg2LegStatus.FILLED }
    val planStatus = when {
        plan == null -> "плана нет"
        planSideLevels == 0 -> "стороны нет в плане r${plan.revision}"
        filledSide > 0 && placedSide > 0 ->
            "позиция $filledSide ног + выставлено $placedSide из $planSideLevels · план r${plan.revision}"
        filledSide > 0 -> "позиция по плану r${plan.revision} · ног $filledSide"
        placedSide > 0 -> "план r${plan.revision} жив · выставлено $placedSide из $planSideLevels"
        else -> "план r${plan.revision} жив · ожидает касания (0 из $planSideLevels)"
    }
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = sideColor.copy(alpha = 0.055f))
    ) {
        Column(Modifier.padding(8.dp)) {
            Text((if (isLong) "🟢 " else "🔴 ") + sideName + " · " + planStatus,
                color = sideColor, fontWeight = FontWeight.Bold,
                style = MaterialTheme.typography.bodySmall)
            if (paused)
                Text("входы стороны на паузе — решение мозга",
                    color = BotOrange, style = MaterialTheme.typography.bodySmall)
            if (leg == null) {
                Text("WAIT: " + why.ifBlank { "ожидание первого вердикта Entry Core" },
                    color = BotMuted, style = MaterialTheme.typography.bodySmall)
            } else {
                val placed = leg.status == Ihg2LegStatus.PLACED
                val entry = if (placed) leg.limitPrice else leg.fillPrice
                Text("${leg.setup} · ${leg.trigger}",
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.bodySmall)
                Text("вход ${pf(entry)} · инвалидация ${pf(leg.invalidation)} · цель ${pf(leg.target)}" +
                    " · объём ${fq(leg.qty)}",
                    color = BotMuted, style = MaterialTheme.typography.bodySmall)
                Text("оценка p ${"%.1f".format(leg.probability * 100)}% · EV плана " +
                    "${"%+.4f".format(leg.expectedValueNet)} USDT · издержки " +
                    "${"%.4f".format(leg.estimatedCosts)} USDT",
                    color = BotMuted, style = MaterialTheme.typography.bodySmall)
                if (placed) {
                    val left = leg.expiresAtMs - System.currentTimeMillis()
                    Text(if (left > 0) "срок плана: осталось ${ageTxt(left)}"
                        else "срок плана истёк — ожидание отзыва Engine",
                        color = if (left > 0) BotMuted else BotOrange,
                        style = MaterialTheme.typography.bodySmall)
                }
                Text("паспорт ${leg.decisionId}", color = BotMuted,
                    style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

/** R59: компактный формат количества монет. */
private fun fq(v: Double): String = when {
    v >= 1000 -> String.format(java.util.Locale.US, "%,.0f", v)
    v >= 1 -> String.format(java.util.Locale.US, "%.2f", v)
        .trimEnd('0').trimEnd('.')
    else -> java.math.BigDecimal(v.toString()).stripTrailingZeros().toPlainString().take(10)
}



// ═══════════════ R129: СПАСАТЕЛЬ-НАБЛЮДАТЕЛЬ — выпадающая панель карточки IHG ═══════════════
// Полная копия подхода вкладки Bybit (RescueBlock): индекс здоровья, факторы,
// рынок, вероятности целей и сценарии S0–S6. Отличие: данные — агрегат позиции
// стороны бота «как на бирже» (сверка 60с), цикл наблюдения 1 минута (R148), исполнение
// — через IhgBotManager.executeRescue; до выбора пользователя — НОЛЬ вмешательства.
@Composable
private fun IhgRescueObserverPanel(config: IhgConfig, state: Ihg2State, manager: IhgBotManager) {
    val reports by manager.rescueReports.collectAsState()
    val rescueModes by manager.rescueModes.collectAsState()
    val repL = reports["${config.id}:L"]
    val repS = reports["${config.id}:S"]
    val pimReports by manager.pimReports.collectAsState()   // R211-C
    val pimL = pimReports["${config.id}:L"]
    val pimS = pimReports["${config.id}:S"]
    val hasPos = state.qtyL > 0 || state.qtyS > 0
    if (!hasPos && repL == null && repS == null) return
    val scope = rememberCoroutineScope()
    var expanded by remember(config.id) { mutableStateOf(false) }
    var pending by remember { mutableStateOf<Pair<Boolean, RescueAction>?>(null) }
    var flipStage by remember { mutableStateOf(0) }
    var actionResult by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(expanded) { if (expanded) manager.refreshRescueFor(config.id) }

    val worst = listOfNotNull(repL, repS).minByOrNull { it.phs }
    val hc = when {
        worst == null -> BotMuted
        worst.phs >= 65 -> BotGreen; worst.phs >= 45 -> BotBlue
        worst.phs >= 30 -> BotOrange; else -> BotRed
    }
    Row(verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
        Text(
            (if (worst != null) "🛟 Спасатель · здоровье ${worst.phs}/100 · ${worst.phsLabel}"
            else "🛟 Спасатель — наблюдение (1 мин)"),
            color = hc, fontWeight = FontWeight.Bold,
            style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = { expanded = !expanded }) {
            Text(if (expanded) "Скрыть ▾" else "Спасатель ▸", color = BotBlue,
                style = MaterialTheme.typography.bodySmall)
        }
    }
    // R211-C: PIM-shadow — Monte-Carlo прогноз и рекомендация ветви (исполнения нет, волны D/E)
    if (pimL != null || pimS != null) {
        val pims = listOfNotNull(pimL, pimS)
        Text(
            "🧠 PIM (shadow): " + pims.joinToString("  ·  ") { p ->
                "${if (p.isLong) "Л" else "Ш"} pBe72 ${"%.0f".format(p.pBe72 * 100)}%" +
                    (if (p.pLiq72 > 0.01) "/ликв ${"%.0f".format(p.pLiq72 * 100)}%" else "") +
                    " · ${p.clazzRu} → ${p.branch}"
            },
            color = when {
                pims.any { it.branch == "REDUCE" } -> BotRed
                pims.any { it.branch == "WAIT" } -> BotOrange
                else -> BotBlue
            },
            style = MaterialTheme.typography.labelSmall)
    }
    if (!expanded) return

    actionResult?.let {
        Text(it, color = if (it.startsWith("⚠")) BotOrange else BotGreen,
            style = MaterialTheme.typography.bodySmall)
    }
    Text("наблюдение раз в 1 минуту · до выбора сценария бот работает без вмешательства",
        color = BotMuted, style = MaterialTheme.typography.labelSmall)

    listOf(true to repL, false to repS).forEach { (isLong, rep) ->
        val qty = if (isLong) state.qtyL else state.qtyS
        if (qty <= 0 && rep == null) return@forEach
        Spacer(Modifier.height(6.dp))
        Text(if (isLong) "🟢 Сторона ЛОНГ" else "🔴 Сторона ШОРТ",
            color = if (isLong) BotGreen else BotRed, fontWeight = FontWeight.Bold,
            style = MaterialTheme.typography.bodySmall)
        // R131: индикатор режима Спасателя + ручное переключение
        val atWork = rescueModes["${config.id}:${if (isLong) "L" else "S"}"] == true
        Row(verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier.fillMaxWidth()) {
            Text(
                if (atWork) "🟠 режим: В РАБОТЕ — исполняется выбранный сценарий"
                else "🟢 режим: НАБЛЮДЕНИЕ",
                color = if (atWork) BotOrange else BotGreen,
                fontWeight = FontWeight.Bold,
                style = MaterialTheme.typography.labelSmall)
            TextButton(onClick = { manager.toggleRescueModeManual(config.id, isLong) }) {
                Text(if (atWork) "→ в наблюдение" else "→ в работу",
                    color = BotBlue, style = MaterialTheme.typography.labelSmall)
            }
        }
        if (rep == null) {
            Text("· анализ готовится…", color = BotMuted,
                style = MaterialTheme.typography.bodySmall)
            return@forEach
        }
        val phsColor = when {
            rep.phs >= 65 -> BotGreen; rep.phs >= 45 -> BotBlue
            rep.phs >= 30 -> BotOrange; else -> BotRed
        }
        LinearProgressIndicator(
            progress = { rep.phs / 100f },
            modifier = Modifier.fillMaxWidth().height(6.dp),
            color = phsColor, trackColor = BotMuted.copy(alpha = 0.25f),
        )
        val tFmt = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
        Text("Анализ ${tFmt.format(java.util.Date(rep.atMs))} · режим ${rep.regimeRu} · " +
            "ATR(1h) ${RescueAnalyzer.fmtPx(rep.atr1hAbs)}",
            color = BotMuted, style = MaterialTheme.typography.labelSmall)
        rep.factors.forEach { f ->
            val mark = if (f.value > 0.1) "+" else if (f.value < -0.1) "−" else "0"
            val mc = if (f.value > 0.1) BotGreen else if (f.value < -0.1) BotRed else BotMuted
            Row(Modifier.fillMaxWidth()) {
                Text(mark, color = mc, fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(end = 6.dp),
                    style = MaterialTheme.typography.bodySmall)
                Column {
                    Text("${f.name} — ${RescueAnalyzer.fmtSigned2(f.value)}",
                        fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.bodySmall)
                    Text(f.note, color = BotMuted, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
        Spacer(Modifier.height(2.dp))
        Text("Рынок:", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall)
        rep.marketLines.forEach {
            Text("• $it", color = BotMuted, style = MaterialTheme.typography.labelSmall)
        }
        Text("Безубыток нетто (комиссии+фандинг): ${RescueAnalyzer.fmtPx(rep.breakevenNet)}",
            fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall)
        rep.targets.forEach { t ->
            Text("${t.label} ${RescueAnalyzer.fmtPx(t.price)}: ${(t.prob * 100).toInt()}% " +
                "за ~${t.medianHours.toInt()} ч (n=${t.n}); в похожем режиме " +
                "${(t.condProb * 100).toInt()}% (n=${t.condN})" +
                if (t.rough) " — мало данных" else "",
                color = if (t.label.contains("Ликвидация") || t.label.contains("Стоп")) BotRed
                    else MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.labelSmall)
        }
        Spacer(Modifier.height(4.dp))
        rep.scenarios.forEach { sc ->
            IhgScenarioCard(sc, config.paperMode, onRun = { pending = isLong to it })
            Spacer(Modifier.height(4.dp))
        }
        rep.honestyNotes.forEach {
            Text(it, color = BotMuted, style = MaterialTheme.typography.labelSmall)
        }
    }
    TextButton(onClick = { scope.launch { manager.refreshRescueFor(config.id) } }) {
        Text("Обновить анализ", color = BotBlue, style = MaterialTheme.typography.bodySmall)
    }

    // диалог подтверждения выбранного сценария (разворот — двойной)
    pending?.let { (isLong, act) ->
        val isFlip = act is RescueAction.Flip
        val needSecond = isFlip && flipStage == 0
        AlertDialog(
            onDismissRequest = { pending = null; flipStage = 0 },
            title = {
                Text((if (needSecond) "⚠ " else "") +
                    "${act.confirmTitle} (${if (isLong) "ЛОНГ" else "ШОРТ"})",
                    fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleSmall)
            },
            text = {
                Column {
                    act.confirmLines.forEach {
                        Text("• $it", style = MaterialTheme.typography.bodySmall)
                    }
                    if (isFlip && flipStage == 1)
                        Text("ПОСЛЕДНЕЕ подтверждение: сторона будет закрыта и открыта встречная.",
                            color = BotRed, fontWeight = FontWeight.Bold,
                            style = MaterialTheme.typography.bodySmall)
                    if (act is RescueAction.Average)
                        Text("Усреднение удваивает и риск — при сломе уровня убыток придёт по двойному объёму.",
                            color = BotRed, style = MaterialTheme.typography.labelSmall)
                    if (config.paperMode)
                        Text("Paper-режим: исполнение ВИРТУАЛЬНОЕ — движок применит " +
                            "сценарий к симуляции; после исполнения задачи Спасатель " +
                            "вернётся в наблюдение автоматически.",
                            color = BotOrange, style = MaterialTheme.typography.labelSmall)
                }
            },
            confirmButton = {
                Button(
                    colors = if (act is RescueAction.CloseAll || isFlip)
                        ButtonDefaults.buttonColors(containerColor = BotRed)
                    else ButtonDefaults.buttonColors(),
                    onClick = {
                        if (needSecond) { flipStage = 1; return@Button }
                        val a = act
                        pending = null; flipStage = 0
                        scope.launch {
                            actionResult = null
                            actionResult = runCatching {
                                manager.executeRescue(config.id, isLong, a)
                            }.getOrElse { "⚠ не исполнено: ${it.message}" }
                        }
                    }) { Text(if (needSecond) "Продолжить" else "Выполнить",
                        style = MaterialTheme.typography.bodySmall) }
            },
            dismissButton = {
                TextButton(onClick = { pending = null; flipStage = 0 }) { Text("Отложить") }
            })
    }
}

/** Карточка сценария S0–S6 в панели Спасателя-наблюдателя (копия вкладки Bybit). */
@Composable
private fun IhgScenarioCard(sc: RescueScenario, paperMode: Boolean,
                            onRun: (RescueAction) -> Unit) {
    val border = if (sc.recommended) BotBlue else BotMuted.copy(alpha = 0.4f)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
        border = BorderStroke(1.dp, border),
    ) {
        Column(Modifier.padding(8.dp)) {
            Row(horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth()) {
                Text((if (sc.recommended) "★ " else "") + "${sc.code} · ${sc.title}",
                    fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall,
                    color = if (sc.recommended) BotBlue else MaterialTheme.colorScheme.onSurface)
                sc.expectedUsdt?.let {
                    Text(BybitPortfolio.fmtSigned(it) + " USDT",
                        color = if (it >= 0) BotGreen else BotRed,
                        fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.bodySmall)
                }
            }
            Text(sc.summary, color = BotMuted, style = MaterialTheme.typography.labelSmall)
            sc.steps.forEach { Text("• $it", style = MaterialTheme.typography.bodySmall) }
            if (sc.probText.isNotEmpty())
                Text(sc.probText, color = BotMuted, style = MaterialTheme.typography.labelSmall)
            sc.warn?.let { Text("⚠ $it", color = BotRed, style = MaterialTheme.typography.labelSmall) }
            sc.action?.let { act ->
                Spacer(Modifier.height(4.dp))
                OutlinedButton(onClick = { onRun(act) }) {
                    Text(if (paperMode) "Выполнить (paper)" else "Выполнить",
                        style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}


// ═══════════════ R319 «СЛОН»: панель S7 «Выход из ножниц» — красная кнопка ═══════════════
// Живой холодный расчёт каждый тик (цена/средние/флоты/счёт, без индикаторов).
// Исполнение — ТОЛЬКО кнопкой пользователя; другие монеты не затрагиваются.
@Composable
private fun IhgS7Panel(config: IhgConfig, state: Ihg2State, manager: IhgBotManager) {
    val obsAll by manager.s7Obs.collectAsState()
    val plansAll by manager.s7Plans.collectAsState()
    val s7Journal by manager.s7Events.collectAsState()
    val obs = obsAll[config.id]
    val plan = plansAll[config.id]
    if (obs == null && plan == null && !state.s7Shield) return
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    var expanded by remember(config.id) { mutableStateOf(false) }
    var shotConfirm by remember { mutableStateOf(false) }
    var addDialog by remember { mutableStateOf(false) }
    var tpDialogSide by remember { mutableStateOf<Boolean?>(null) }   // null — закрыт
    var cancelConfirm by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    val coin = config.symbol.removeSuffix("USDT")

    Row(verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
        Text(
            "🐘 S7 «Выход из ножниц»" + when {
                plan != null && plan.shots > 0 -> " · В РАБОТЕ (выстрелов ${plan.shots})"
                state.s7Shield -> " · щит поднят"
                else -> " · наблюдение"
            },
            color = if (plan != null || state.s7Shield) BotOrange else BotMuted,
            fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = { expanded = !expanded }) {
            Text(if (expanded) "Скрыть ▾" else "S7 ▸", color = BotBlue,
                style = MaterialTheme.typography.bodySmall)
        }
    }
    if (!expanded) return

    result?.let {
        Text(it, color = if (it.startsWith("⚠") || it.startsWith("ОТКАЗ")) BotOrange else BotGreen,
            style = MaterialTheme.typography.labelSmall)
    }
    if (state.s7Shield)
        Text("🛡 щит S7: новые входы и авто-разводы ЭТОЙ монеты на паузе; " +
            "тейки живых корзин работают. Другие боты не затронуты.",
            color = BotOrange, style = MaterialTheme.typography.labelSmall)

    obs?.let { o ->
        val c = o.calc
        Text("цена ${RescueAnalyzer.fmtPx(o.price)} · ножницы ${"%.2f".format(o.scissorsPct)}% · " +
            "совместный флот ${"%+.2f".format(o.jointFloat)} USDT",
            style = MaterialTheme.typography.bodySmall)
        Text("ЛОНГ ${"%.4f".format(o.qtyL)} по ${RescueAnalyzer.fmtPx(o.avgL)} " +
            "(флот ${"%+.2f".format(o.floatL)}) · ШОРТ ${"%.4f".format(o.qtyS)} по " +
            "${RescueAnalyzer.fmtPx(o.avgS)} (флот ${"%+.2f".format(o.floatS)})",
            color = BotMuted, style = MaterialTheme.typography.labelSmall)
        Text("нога пилы: " + when {
            o.legDir > 0 -> "ВВЕРХ (флот лонга ${"%+.2f".format(o.legRateUsdtMin)} USDT/мин)"
            o.legDir < 0 -> "ВНИЗ (флот лонга ${"%+.2f".format(o.legRateUsdtMin)} USDT/мин)"
            else -> "данных мало — производная флота копится"
        } + " · цель: ${if (o.targetIsLong) "ЛОНГ" else "ШОРТ"}",
            color = BotBlue, style = MaterialTheme.typography.labelSmall)
        if (c.kNeeded > 0) {
            Text("k_нужн ${"%.2f".format(c.kNeeded)} · добор ${"%.4f".format(c.addQty)} $coin " +
                "(${"%.2f".format(c.addUsdt)} USDT, маржа ${"%.2f".format(c.addMargin)})",
                style = MaterialTheme.typography.bodySmall)
            Text("новая средняя ${RescueAnalyzer.fmtPx(c.avgAfter)} · " +
                "тейк безубытка ${RescueAnalyzer.fmtPx(c.breakevenTp)}",
                style = MaterialTheme.typography.bodySmall)
            Text("k_безоп ${"%.2f".format(c.kSafe)} · потеря при ходе против: " +
                "${"%.2f".format(c.lossAtAdverse)} USDT" +
                (if (o.liqDistPct > 0) " · до ликвидации ${"%.1f".format(o.liqDistPct)}%" else "") +
                " · свободно ${"%.0f".format(o.freeMargin)} из ${"%.0f".format(o.equity)}",
                color = BotMuted, style = MaterialTheme.typography.labelSmall)
        }
        // R319-Б: рекомендация выстрела появляется после 5 минут непрерывной
        // сверки условий — шумофильтр против тикового мерцания
        val waitingStable = c.kNeeded > 0 && !c.hardWall && o.stableMs < S7Calc.STABLE_MS
        Text(if (waitingStable)
            "сверка от шумов ${o.stableMs / 60000}:${"%02d".format((o.stableMs / 1000) % 60)} " +
                "из 5:00 — рекомендация и кнопка появятся после стабильности"
        else o.verdict, color = when {
            c.hardWall -> BotRed
            waitingStable -> BotMuted
            c.possible -> BotGreen
            c.kNeeded <= 0 -> BotMuted
            else -> BotOrange
        }, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall)
    }

    plan?.let { p ->
        if (p.shots > 0)
            Text("выстрел №${p.shots} по ${RescueAnalyzer.fmtPx(p.lastShotPrice)} · " +
                "тейк ${RescueAnalyzer.fmtPx(p.breakevenTp)} · ход к тейку " +
                "+${"%.2f".format(p.maxFavorablePct)}% / против −${"%.2f".format(p.maxAdversePct)}%",
                color = BotMuted, style = MaterialTheme.typography.labelSmall)
    }

    // ── кнопки контура ──
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        // R319-Б: направление прямо на кнопке; активна после сверки от шумов
        val canShoot = obs != null && obs.calc.kNeeded > 0 && !obs.calc.hardWall &&
            obs.stableMs >= S7Calc.STABLE_MS
        Button(
            colors = ButtonDefaults.buttonColors(containerColor = BotRed),
            enabled = canShoot,
            onClick = { shotConfirm = true }) {
            Text("🐘 ВЫСТРЕЛ" + (obs?.let {
                " В " + (if (it.targetIsLong) "ЛОНГ" else "ШОРТ") } ?: ""),
                style = MaterialTheme.typography.labelSmall)
        }
        // R319-Б: ДОБОР — полностью ручной инструмент (сторона+объём за
        // пользователем), активен всегда, пока есть живая корзина
        OutlinedButton(enabled = state.qtyL > 0 || state.qtyS > 0,
            onClick = { addDialog = true }) {
            Text("ДОБОР", style = MaterialTheme.typography.labelSmall)
        }
        OutlinedButton(enabled = state.qtyL > 0 || state.qtyS > 0,
            onClick = { tpDialogSide = if (state.qtyL > 0) true else false }) {
            Text("ТЕЙК", style = MaterialTheme.typography.labelSmall)
        }
        if (plan != null || state.s7Shield)
            OutlinedButton(onClick = { cancelConfirm = true }) {
                Text("ОТМЕНА", style = MaterialTheme.typography.labelSmall)
            }
    }
    // пороги S7 (редактируемые, переживают рестарт)
    S7ThresholdsRow(manager)
    // журнал S7 по монете (последние строки)
    val myJournal = s7Journal.filter { it.contains("${config.symbol}:") }.takeLast(4)
    if (myJournal.isNotEmpty()) {
        Spacer(Modifier.height(2.dp))
        myJournal.forEach { Text(it, color = BotMuted, style = MaterialTheme.typography.labelSmall) }
    }
    Row {
        TextButton(onClick = { clipboard.setText(AnnotatedString(manager.exportS7Journal())) }) {
            Text("Экспорт журнала S7", color = BotBlue, style = MaterialTheme.typography.labelSmall)
        }
    }

    // ── диалог ВЫСТРЕЛА ──
    if (shotConfirm) obs?.let { o ->
        val c = o.calc
        AlertDialog(
            onDismissRequest = { shotConfirm = false },
            title = { Text("🐘 ВЫСТРЕЛ S7 (${if (o.targetIsLong) "ЛОНГ" else "ШОРТ"})",
                fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleSmall) },
            text = {
                Column {
                    Text("• добор ${"%.4f".format(c.addQty)} $coin по рынку " +
                        "(${"%.2f".format(c.addUsdt)} USDT, маржа ${"%.2f".format(c.addMargin)})",
                        style = MaterialTheme.typography.bodySmall)
                    Text("• новая средняя ${RescueAnalyzer.fmtPx(c.avgAfter)}",
                        style = MaterialTheme.typography.bodySmall)
                    Text("• тейк всей корзины — безубыток ${RescueAnalyzer.fmtPx(c.breakevenTp)} " +
                        "(комиссии+фандинг учтены)", style = MaterialTheme.typography.bodySmall)
                    Text("• потеря при ходе против: ${"%.2f".format(c.lossAtAdverse)} USDT",
                        style = MaterialTheme.typography.bodySmall)
                    if (!c.possible)
                        Text("⚠ k=${"%.2f".format(c.kNeeded)} выше безопасного " +
                            "${"%.2f".format(c.kSafe)} — расчёт советует ждать цену " +
                            RescueAnalyzer.fmtPx(c.waitPrice) + ". Решение за вами.",
                            color = BotOrange, style = MaterialTheme.typography.labelSmall)
                    Text("Один полный выстрел, без траншей. Другие монеты не затрагиваются.",
                        color = BotMuted, style = MaterialTheme.typography.labelSmall)
                }
            },
            confirmButton = {
                Button(colors = ButtonDefaults.buttonColors(containerColor = BotRed),
                    onClick = {
                        shotConfirm = false
                        scope.launch {
                            result = null
                            result = runCatching { manager.executeS7Shot(config.id) }
                                .getOrElse { "⚠ не исполнено: ${it.message}" }
                        }
                    }) { Text("ВЫСТРЕЛ В " +
                        (if (o.targetIsLong) "ЛОНГ" else "ШОРТ"),
                        style = MaterialTheme.typography.bodySmall) }
            },
            dismissButton = {
                TextButton(onClick = { shotConfirm = false }) { Text("Отложить") }
            })
    }

    // ── диалог ДОБОРА ──
    if (addDialog) {
        // R319-Б: сторона и объём — решение пользователя; по умолчанию цель
        // холодного расчёта. Пустую сторону добрать нельзя (чип закрыт).
        var addLong by remember(config.id) {
            mutableStateOf(obs?.targetIsLong ?: (state.qtyL > 0))
        }
        var qtyTxt by remember { mutableStateOf("") }
        val qty = qtyTxt.replace(",", ".").toDoubleOrNull() ?: 0.0
        AlertDialog(
            onDismissRequest = { addDialog = false },
            title = { Text("🐘 ДОБОР (объём в $coin)",
                fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleSmall) },
            text = {
                Column {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(selected = addLong, onClick = { addLong = true },
                            enabled = state.qtyL > 0, label = { Text("ЛОНГ") })
                        FilterChip(selected = !addLong, onClick = { addLong = false },
                            enabled = state.qtyS > 0, label = { Text("ШОРТ") })
                    }
                    OutlinedTextField(value = qtyTxt, onValueChange = { qtyTxt = it },
                        label = { Text("Количество $coin") }, singleLine = true)
                    if (qty > 0) manager.s7AddPreview(config.id, addLong, qty).forEach {
                        Text("• $it", style = MaterialTheme.typography.bodySmall)
                    }
                    Text("Добор — ваш ручной инструмент: направление и размер за " +
                        "вами, ожидания посчитаны выше. Тейк безубытка вступит " +
                        "после филла. Первый добор сам поднимает щит контура.",
                        color = BotMuted, style = MaterialTheme.typography.labelSmall)
                }
            },
            confirmButton = {
                Button(colors = ButtonDefaults.buttonColors(containerColor = BotRed),
                    enabled = qty > 0,
                    onClick = {
                        addDialog = false
                        scope.launch {
                            result = null
                            result = runCatching {
                                manager.executeS7Add(config.id, addLong, qty) }
                                .getOrElse { "⚠ не исполнено: ${it.message}" }
                        }
                    }) { Text("Добрать " + (if (addLong) "ЛОНГ" else "ШОРТ"),
                        style = MaterialTheme.typography.bodySmall) }
            },
            dismissButton = {
                TextButton(onClick = { addDialog = false }) { Text("Отложить") }
            })
    }

    // ── диалог ручного ТЕЙКА (любое направление) ──
    tpDialogSide?.let { sideLong0 ->
        var isLong by remember { mutableStateOf(sideLong0) }
        var tpTxt by remember { mutableStateOf("") }
        val tp = tpTxt.replace(",", ".").toDoubleOrNull() ?: 0.0
        val net = if (tp > 0) manager.s7NetAt(config.id, isLong, tp) else null
        AlertDialog(
            onDismissRequest = { tpDialogSide = null },
            title = { Text("🐘 Ручной тейк",
                fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleSmall) },
            text = {
                Column {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(selected = isLong, onClick = { isLong = true },
                            label = { Text("ЛОНГ") })
                        FilterChip(selected = !isLong, onClick = { isLong = false },
                            label = { Text("ШОРТ") })
                    }
                    OutlinedTextField(value = tpTxt, onValueChange = { tpTxt = it },
                        label = { Text("Цена тейка") }, singleLine = true)
                    if (net != null)
                        Text("Нетто при закрытии по этой цене: " +
                            "${"%+.2f".format(net)} USDT",
                            color = if (net >= 0) BotGreen else BotRed,
                            fontWeight = FontWeight.Bold,
                            style = MaterialTheme.typography.bodySmall)
                    Text(S7Calc.LEG_STATS_LINE, color = BotMuted,
                        style = MaterialTheme.typography.labelSmall)
                    Text("Тейк можно ставить и ВЫШЕ (продолжение тренда), и НИЖЕ " +
                        "(осознанный убыток — ваш). Приоритет над авторесчётом до " +
                        "закрытия корзины.", color = BotMuted,
                        style = MaterialTheme.typography.labelSmall)
                }
            },
            confirmButton = {
                Button(enabled = tp > 0,
                    onClick = {
                        tpDialogSide = null
                        result = manager.executeS7SetTp(config.id, isLong, tp)
                    }) { Text("Поставить тейк", style = MaterialTheme.typography.bodySmall) }
            },
            dismissButton = {
                TextButton(onClick = { tpDialogSide = null }) { Text("Отложить") }
            })
    }

    // ── диалог ОТМЕНЫ ──
    if (cancelConfirm) AlertDialog(
        onDismissRequest = { cancelConfirm = false },
        title = { Text("Отмена контура S7", fontWeight = FontWeight.Bold,
            style = MaterialTheme.typography.titleSmall) },
        text = { Text("Щит снимается, ручные тейки возвращаются авторесчёту, " +
            "план сгорает. Открытые позиции НЕ трогаются.",
            style = MaterialTheme.typography.bodySmall) },
        confirmButton = {
            Button(onClick = {
                cancelConfirm = false
                result = manager.cancelS7(config.id)
            }) { Text("Отменить контур", style = MaterialTheme.typography.bodySmall) }
        },
        dismissButton = {
            TextButton(onClick = { cancelConfirm = false }) { Text("Оставить") }
        })
}

/** Пороги S7: досягаемость %, буфер противохода %, маркер боли %. */
@Composable
private fun S7ThresholdsRow(manager: IhgBotManager) {
    // R319-Б: поля автозаполнены действующими порогами — пустых окон нет
    fun trimNum(v: Double) =
        if (v == v.toLong().toDouble()) v.toLong().toString() else v.toString()
    val p0 = remember { manager.s7Params() }
    var reach by remember { mutableStateOf(trimNum(p0.reachPct)) }
    var adverse by remember { mutableStateOf(trimNum(p0.adversePct)) }
    var pain by remember { mutableStateOf(trimNum(p0.painPct)) }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(value = reach, onValueChange = { reach = it },
            label = { Text("досяг %") }, singleLine = true, modifier = Modifier.weight(1f))
        OutlinedTextField(value = adverse, onValueChange = { adverse = it },
            label = { Text("буфер %") }, singleLine = true, modifier = Modifier.weight(1f))
        OutlinedTextField(value = pain, onValueChange = { pain = it },
            label = { Text("боль %") }, singleLine = true, modifier = Modifier.weight(1f))
        TextButton(onClick = {
            // применяем и показываем вступившие в силу значения
            val r = reach.replace(",", ".").toDoubleOrNull() ?: 1.0
            val a = adverse.replace(",", ".").toDoubleOrNull() ?: 5.0
            val pn = pain.replace(",", ".").toDoubleOrNull() ?: 2.5
            manager.updateS7Params(r, a, pn)
            reach = trimNum(r); adverse = trimNum(a); pain = trimNum(pn)
        }) { Text("OK", color = BotBlue, style = MaterialTheme.typography.labelSmall) }
    }
}

