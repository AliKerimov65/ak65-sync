package com.cryptobot.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.cryptobot.app.bybit.BybitApi
import com.cryptobot.app.bybit.BybitEnv
import com.cryptobot.app.data.ActaConfig
import com.cryptobot.app.data.ActaCycleRec
import com.cryptobot.app.data.ActaState
import com.cryptobot.app.data.Prefs
import com.cryptobot.app.data.PrefsAndroid
import com.cryptobot.app.data.Side
import com.cryptobot.app.engine.ActaBotManager
import com.cryptobot.app.engine.BotsPerfSummary
import com.cryptobot.app.service.TradingService
import com.cryptobot.app.remote.RemotePanel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.UUID

private val ActaGreen = Color(0xFF3FB950)
private val ActaRed = Color(0xFFF85149)
private val ActaOrange = Color(0xFFF0883E)
private val ActaBlue = Color(0xFF58A6FF)
private val ActaMuted = Color(0xFF8B949E)
private val ActaPurple = Color(0xFFBC8CFF)
private val ActaTeal = Color(0xFF39C5CF)

private fun fNumA(s: String): Double? = s.replace(',', '.').toDoubleOrNull()

/** Dead-zone у нуля: |v| < 0.005 показываем как 0.00, чтобы не выводить «-0.00». */
private fun dzA(v: Double): Double = if (kotlin.math.abs(v) < 0.005) 0.0 else v

private fun trimQtyA(v: Double): String =
    java.math.BigDecimal(v.toString()).stripTrailingZeros().toPlainString()

private fun pfA(v: Double): String = when {
    v >= 1000 -> "%,.1f".format(v); v >= 10 -> "%.2f".format(v)
    v >= 0.1 -> "%.4f".format(v); else -> "%.6f".format(v)
}

// ============================== ВКЛАДКА «АЦТА» ==============================

@Composable
fun ActaScreen() {
    val context = LocalContext.current
    val prefs = remember { PrefsAndroid.from(context) }
    val manager = remember { ActaBotManager.get() }
    val bots by manager.bots.collectAsState()
    var creating by remember { mutableStateOf(false) }
    // R92: предзаполнение формы из паспорта «Оценки монеты» (вкладка Bybit)
    val actaPrefill by AppNavBus.actaPrefill
    LaunchedEffect(actaPrefill) { if (actaPrefill != null) creating = true }
    // R225 «ЖИВОЙ ПУЛЬТ»: секундный пульс — возрасты тиков/сигналов дышат без
    // перезахода на вкладку (R311: контур IHG-2 вернулся домой, во вкладку «БОТЫ»)
    var uiPulse by remember { mutableStateOf(0L) }
    LaunchedEffect(Unit) { while (true) { delay(1_000); uiPulse++ } }

    LazyColumn(
        Modifier.fillMaxSize().padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        item {
            Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
                Text("🔄 АЦТА — адаптивный циклический алгоритм",
                    fontWeight = FontWeight.Bold, color = ActaTeal)
                Text("Циклы SCAN → REGIME GATE → SIGNAL → RISK → EXECUTE → MANAGE → CLOSE → " +
                    "LEARN → COOLDOWN. Одна пара — одна позиция (прямой хедж запрещён). " +
                    "Рабочий ТФ 5m, решения на закрытых барах; режимы: TREND / SQUEEZE→пробой / " +
                    "RANGE / CHOP / HIGH_RISK. Риск 0.5–1% депозита на цикл, maker-first, " +
                    "комиссии из API. Отказ от сделки — полноценный исход цикла.",
                    color = ActaMuted, style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(4.dp))
                OutlinedButton(onClick = { creating = !creating }) {
                    Text(if (creating) "Скрыть форму" else "➕ Новый АЦТА-бот", color = ActaBlue)
                }
            }
        }
        // R226 «АЦТА-ДИРИЖЁР»: мета-контур — шапка с Запуск и Симуляция/Live
        item { ActaBrainCard(prefs) }
        // R132: живое окно результативности АЦТА — в шапке вкладки
        item { ActaLivePerfCard(manager) }
        // R225 «ЖИВОЙ ПУЛЬТ»: раздел «Активность» — живой контур АЦТА-ботов
        item { ActaActivityCard(manager, uiPulse) }
        if (creating) {
            // R132 (аудит Д6): паспорт «Оценки монеты» реально предзаполняет форму
            item { ActaCreateForm(prefs, manager, prefill = actaPrefill, onDone = { creating = false }) }
        }
        items(bots, key = { it.id }) { config ->
            val flow = remember(config.id) { manager.statesOf(config.id) }
            ActaBotCard(config, flow, manager)
        }
    }
}

// ============================== ЖИВОЕ ОКНО РЕЗУЛЬТАТИВНОСТИ (R132) ==============================

/** R132: живое окно результативности АЦТА в шапке вкладки — агрегат по всем
 *  ботам (сутки UTC / итого), плавающий PnL открытых циклов, PF нетто, комиссии
 *  и funding. Обновляется потоками состояний движков (каждый тик). */
@Composable
private fun ActaLivePerfCard(manager: ActaBotManager) {
    val bots by manager.bots.collectAsState()
    val states by produceState<List<ActaState>>(emptyList(), bots) {
        val flows = bots.mapNotNull { cfg -> manager.statesOf(cfg.id) }
        if (flows.isNotEmpty()) {
            kotlinx.coroutines.flow.combine(flows) { it.toList() }.collect { value = it }
        } else value = emptyList()
    }
    val now = System.currentTimeMillis()
    val block = BotsPerfSummary.actaBlock(states, now)
    val running = states.count { it.status == "RUNNING" }
    val totalDeals = states.sumOf { it.deals }
    val gWin = states.sumOf { it.grossWinSum }
    val gLoss = states.sumOf { it.grossLossSum }
    val pf = if (gLoss > 0) gWin / gLoss else 0.0
    val pfText = when {
        totalDeals == 0 -> "—"
        gLoss > 0 -> "%.2f".format(dzA(pf))
        gWin > 0 -> "≥10"
        else -> "—"
    }
    val fees = states.sumOf { it.feesTotal }
    val funding = states.sumOf { it.fundingTotal }
    val floating = states.sumOf { st ->
        st.pos?.let { p ->
            if (st.lastPrice > 0 && p.entry > 0)
                (if (p.side == Side.BUY) (st.lastPrice - p.entry) * p.qty
                 else (p.entry - st.lastPrice) * p.qty)
            else 0.0
        } ?: 0.0
    }
    val openPos = states.count { it.pos != null }
    val pendings = states.count { it.pending != null }
    // ── R225: PRO-метрики — только из честных источников: накопительные счётчики
    // движков (матожидание/payoff/доли) + телеметрия циклов LEARN (кривая нетто →
    // просадка/серия/удержание; журнал капнут 60 циклами на бота — честно помечено)
    val dealCycles = states.flatMap { it.cycles }.filter { it.action == "DEAL" }
        .sortedBy { it.tsClose }
    var eqPeak = Double.NEGATIVE_INFINITY
    var eqCum = 0.0
    var maxDd = 0.0
    dealCycles.forEach { c ->
        eqCum += c.pnlNet
        if (eqCum > eqPeak) eqPeak = eqCum
        val dd = eqCum - eqPeak
        if (dd < maxDd) maxDd = dd
    }
    var streak = 0
    for (i in dealCycles.indices.reversed()) {
        val w = dealCycles[i].pnlNet > 0
        if (streak == 0) streak = if (w) 1 else -1
        else if ((dealCycles[i].pnlNet > 0) == (streak > 0)) streak += if (w) 1 else -1
        else break
    }
    val expectancy = if (totalDeals > 0) block.totalPnl / totalDeals else 0.0
    val avgWin = if (block.totalWins > 0) gWin / block.totalWins else 0.0
    val totalLosses = totalDeals - block.totalWins
    val avgLoss = if (totalLosses > 0) gLoss / totalLosses else 0.0
    val payoff = if (avgLoss > 0.0) avgWin / avgLoss else 0.0
    val feeSharePro = if (gWin > 0.0) fees / gWin * 100.0 else 0.0
    val makerTot = states.sumOf { it.makerEntries } + states.sumOf { it.takerEntries }
    val makerSharePro = if (makerTot > 0) states.sumOf { it.makerEntries } * 100.0 / makerTot else 0.0
    val avgHoldBars = if (dealCycles.isNotEmpty()) dealCycles.sumOf { it.holdBars } / dealCycles.size else 0

    Card(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("📈 Результативность АЦТА (PRO) — живое окно",
                    fontWeight = FontWeight.Bold, color = ActaTeal)
                Spacer(Modifier.weight(1f))
                if (bots.isNotEmpty())
                    Text(if (running > 0) "● работают $running/${bots.size}"
                         else "○ остановлены (${bots.size})",
                        color = if (running > 0) ActaGreen else ActaMuted,
                        style = MaterialTheme.typography.bodySmall)
            }
            if (bots.isEmpty()) {
                Text("Пока нет АЦТА-ботов — создайте первого ниже; окно оживёт с первым тиком.",
                    color = ActaMuted, style = MaterialTheme.typography.bodySmall)
            } else {
                Spacer(Modifier.height(6.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    ActaChip("Сегодня (UTC)", BotsPerfSummary.fmtPnl(block.todayPnl),
                        if (block.todayPnl >= 0) ActaGreen else ActaRed)
                    ActaChip("сделки", "${block.todayDeals} · win ${block.todayWins}", ActaMuted)
                    ActaChip("WR сутки", BotsPerfSummary.fmtWr(block.todayWins, block.todayDeals), ActaMuted)
                }
                Spacer(Modifier.height(4.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    ActaChip("Итого", BotsPerfSummary.fmtPnl(block.totalPnl),
                        if (block.totalPnl >= 0) ActaGreen else ActaRed)
                    ActaChip("сделки", "${block.totalDeals} · win ${block.totalWins}", ActaMuted)
                    ActaChip("WR", BotsPerfSummary.fmtWr(block.totalWins, block.totalDeals), ActaMuted)
                    ActaChip("PF нетто", pfText,
                        if (gLoss > 0 && pf >= 1.5) ActaGreen
                        else if (gLoss > 0 && pf >= 1.0) ActaOrange else ActaMuted)
                }
                Spacer(Modifier.height(6.dp))
                Text("PRO — по закрытым сделкам и телеметрии циклов LEARN (журнал 60/бота):",
                    color = ActaMuted, style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(4.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    ActaChip("Матожидание",
                        if (totalDeals > 0) BotsPerfSummary.fmtPnl(expectancy) else "—",
                        if (expectancy > 0) ActaGreen else if (expectancy < 0) ActaRed else ActaMuted)
                    ActaChip("Payoff",
                        if (payoff > 0.0) "%.2f".format(payoff) else "—",
                        if (payoff >= 1.5) ActaGreen else if (payoff >= 1.0) ActaOrange else ActaMuted)
                    ActaChip("Макс. просадка",
                        if (dealCycles.isNotEmpty()) BotsPerfSummary.fmtPnl(maxDd) else "—",
                        if (maxDd < 0.0) ActaRed else ActaMuted)
                    ActaChip("Серия",
                        when { streak > 0 -> "${streak}W"; streak < 0 -> "${-streak}L"; else -> "—" },
                        if (streak > 0) ActaGreen else if (streak < 0) ActaRed else ActaMuted)
                }
                Spacer(Modifier.height(4.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    ActaChip("Доля комиссий",
                        if (gWin > 0.0) "%.1f%%".format(feeSharePro) + " добычи" else "—",
                        if (feeSharePro > 40.0) ActaRed else if (feeSharePro > 20.0) ActaOrange else ActaMuted)
                    ActaChip("Maker-входы",
                        if (makerTot > 0) "%.0f%%".format(makerSharePro) else "—", ActaMuted)
                    ActaChip("Ср. удержание",
                        if (dealCycles.isNotEmpty()) "$avgHoldBars бар." else "—", ActaMuted)
                }
                Spacer(Modifier.height(4.dp))
                Text("Плавающее: ${BotsPerfSummary.fmtPnl(floating)} USDT " +
                    "($openPos поз., $pendings орд.) • комиссии −${"%.2f".format(dzA(fees))}" +
                    " • funding ${"%.2f".format(dzA(-funding))} USDT",
                    color = when {
                        floating > 0 -> ActaGreen
                        floating < 0 -> ActaRed
                        else -> ActaMuted
                    }, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

// ============================== R225 «ЖИВОЙ ПУЛЬТ»: РАЗДЕЛ «АКТИВНОСТЬ» ==============================

/** Возраст события: «5 с назад» / «3 мин назад» / «2 ч назад» / «4 дн назад». */
private fun ageText(ms: Long, nowMs: Long): String {
    if (ms <= 0L) return "—"
    val s = ((nowMs - ms) / 1_000L).coerceAtLeast(0L)
    return when {
        s < 60L -> "$s с назад"
        s < 3_600L -> "${s / 60} мин назад"
        s < 86_400L -> "${s / 3_600} ч назад"
        else -> "${s / 86_400} дн назад"
    }
}

/** R225 «ЖИВОЙ ПУЛЬТ»: раздел «Активность» в шапке АЦТА — живой контур работы
 *  АЦТА-ботов (режим, стадия цикла, свежесть тика, позиция/ордер каждого) и хвост
 *  журнала контура. R311 «НЕЙРОСЕТЬ ДОМА»: блок IHG-2 отсюда убран — нейросеть
 *  IHG живёт во вкладке «БОТЫ» вместе со своими ботами и данными; пульс 1 с. */
@Composable
private fun ActaActivityCard(manager: ActaBotManager, pulse: Long) {
    val bots by manager.bots.collectAsState()
    val states by produceState<List<ActaState>>(emptyList(), bots) {
        val flows = bots.mapNotNull { cfg -> manager.statesOf(cfg.id) }
        if (flows.isNotEmpty()) {
            kotlinx.coroutines.flow.combine(flows) { it.toList() }.collect { value = it }
        } else value = emptyList()
    }
    val journal by manager.events.collectAsState()
    pulse.let { }      // секундный пульс — возрасты/свежесть пересчитываются
    val nowMs = System.currentTimeMillis()

    Card(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(Modifier.padding(14.dp)) {
            Text("⚡ Активность — живой контур", fontWeight = FontWeight.Bold, color = ActaTeal)
            Spacer(Modifier.height(6.dp))

            // ── контур АЦТА-ботов: кто что делает прямо сейчас ──
            if (bots.isEmpty()) {
                Text("АЦТА-ботов пока нет — контур оживёт с первым созданным ботом.",
                    color = ActaMuted, style = MaterialTheme.typography.bodySmall)
            } else {
                bots.forEach { cfg ->
                    val st = states.firstOrNull { it.id == cfg.id }
                    val tickAge = if (st != null && st.lastTick > 0) nowMs - st.lastTick else Long.MAX_VALUE
                    val live = st != null && st.status == "RUNNING" && tickAge < 120_000L
                    val posSide = st?.pos?.side
                    val pendSide = st?.pending?.side
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(if (live) "●" else "○",
                            color = if (live) ActaGreen else ActaMuted,
                            style = MaterialTheme.typography.bodySmall)
                        Text(" ${cfg.symbol}",
                            color = MaterialTheme.colorScheme.onSurface,
                            fontWeight = FontWeight.Bold,
                            style = MaterialTheme.typography.bodySmall)
                        if (st != null && st.regime.isNotEmpty())
                            Text(" · ${st.regime}${if (st.regimeBars > 0) " ${st.regimeBars}б" else ""}",
                                color = ActaPurple, style = MaterialTheme.typography.bodySmall)
                        Spacer(Modifier.weight(1f))
                        Text(when {
                            st == null -> "не запущен"
                            st.status != "RUNNING" -> "остановлен"
                            posSide != null -> (if (posSide == Side.BUY) "позиция ЛОНГ" else "позиция ШОРТ")
                            pendSide != null -> (if (pendSide == Side.BUY) "ордер ЛОНГ" else "ордер ШОРТ")
                            st.lastTick > 0 -> "тик ${ageText(st.lastTick, nowMs)}"
                            else -> "ждёт тик"
                        }, color = when {
                            st == null || st.status != "RUNNING" -> ActaMuted
                            posSide != null -> ActaGreen
                            pendSide != null -> ActaOrange
                            else -> ActaMuted
                        }, style = MaterialTheme.typography.bodySmall)
                    }
                    if (st != null && st.message.isNotEmpty())
                        Text(st.message, color = ActaMuted, style = MaterialTheme.typography.bodySmall)
                }
            }

            // ── хвост журнала контура (новейшие сверху) ──
            if (journal.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text("Журнал контура:", color = ActaMuted, style = MaterialTheme.typography.bodySmall)
                journal.take(3).forEach {
                    Text(it, color = ActaMuted, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

// ============================== ФОРМА СОЗДАНИЯ ==============================

@Composable
private fun ActaCreateForm(prefs: Prefs, manager: ActaBotManager,
                           prefill: com.cryptobot.app.scout.ActaPrefill? = null,
                           onDone: () -> Unit) {
    val scope = rememberCoroutineScope()
    // R92: стартовые значения — из паспорта «Оценки монеты», если форма открыта оттуда
    var symbol by remember { mutableStateOf(prefill?.symbol ?: "") }
    var riskSel by remember {
        mutableStateOf(prefill?.riskPct?.let { rp ->
            listOf(0.005, 0.0075, 0.01).indexOfFirst { kotlin.math.abs(it - rp) < 1e-9 }
                .takeIf { it >= 0 }
        } ?: 1)
    }          // 0=0.5% 1=0.75% 2=1%
    var rangeOn by remember { mutableStateOf(false) }
    var liveMode by remember { mutableStateOf(false) }
    var liveConfirm by remember { mutableStateOf(false) }
    var targetPnl by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var allSymbols by remember { mutableStateOf<List<String>>(emptyList()) }
    var equityInfo by remember { mutableStateOf("") }

    androidx.compose.runtime.LaunchedEffect(Unit) {
        val api = BybitApi("", "", BybitEnv.MAINNET)
        runCatching { allSymbols = api.tickers("linear").map { it.symbol }.sorted() }
        if (prefs.apiKey.isNotBlank()) {
            runCatching {
                val bal = BybitApi(prefs.apiKey, prefs.apiSecret, prefs.environment).walletBalanceUsdt()
                if (bal > 0) equityInfo = "Депозит (UNIFIED): ${"%.2f".format(bal)} USDT — риск считается от него"
            }
        }
    }

    Card(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(Modifier.padding(14.dp)) {
            Text("Новый АЦТА-бот", fontWeight = FontWeight.Bold, color = ActaTeal)
            Spacer(Modifier.height(8.dp))

            OutlinedTextField(
                value = symbol,
                onValueChange = { symbol = it.uppercase().filter { c -> c.isLetterOrDigit() } },
                label = { Text("Символ (например XPLUSDT)") },
                modifier = Modifier.fillMaxWidth(), singleLine = true
            )
            val symMatches = remember(symbol, allSymbols) {
                if (symbol.length < 2 || allSymbols.isEmpty()) emptyList()
                else allSymbols.filter { it.startsWith(symbol) }.take(8)
            }
            if (symMatches.isNotEmpty() && symbol !in allSymbols) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    symMatches.take(4).forEach { s ->
                        OutlinedButton(onClick = { symbol = s }) {
                            Text(s, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
            Spacer(Modifier.height(6.dp))

            Text("Риск на цикл (от депозита, стоп = 1.56×ATR — вне магнита, R233)", fontWeight = FontWeight.Bold,
                color = ActaPurple, style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("0.5%" to 0, "0.75%" to 1, "1.0%" to 2).forEach { (label, idx) ->
                    if (riskSel == idx) Button(onClick = {}, modifier = Modifier.weight(1f)) { Text(label) }
                    else OutlinedButton(onClick = { riskSel = idx }, modifier = Modifier.weight(1f)) { Text(label) }
                }
            }
            Text("Размер позиции вычисляется от риска и ATR-стопа (§6 спецификации): " +
                "номинал = депозит × риск% / стоп%. Плечо — следствие расчёта, потолок 10x. " +
                (if (equityInfo.isNotEmpty()) equityInfo
                 else "Без API-ключей paper-депозит = 1000 USDT."),
                color = ActaMuted, style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(6.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("RANGE-модуль (боковик, mean-reversion)",
                        style = MaterialTheme.typography.bodySmall)
                    Text("По умолчанию выключен (§4.3): только maker, выход при смене режима",
                        color = ActaMuted, style = MaterialTheme.typography.bodySmall)
                }
                Switch(rangeOn, { rangeOn = it })
            }
            Spacer(Modifier.height(4.dp))
            OutlinedTextField(
                value = targetPnl, onValueChange = { targetPnl = it.filter { c -> c.isDigit() || c == '.' || c == ',' } },
                label = { Text("Целевой ПнЛ бота, USDT (необязательно)") },
                modifier = Modifier.fillMaxWidth(), singleLine = true
            )
            Spacer(Modifier.height(8.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(if (liveMode) "РЕАЛЬНАЯ торговля (Bybit)" else "Симуляция (paper)",
                        color = if (liveMode) ActaRed else ActaBlue, fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.bodySmall)
                    Text(if (liveMode) "Maker-first лимиты; стоп на бирже reduce-only"
                         else "Полная логика без реальных ордеров; maker-вход моделируется проходом цены сквозь лимит",
                        color = ActaMuted, style = MaterialTheme.typography.bodySmall)
                }
                Switch(liveMode, { liveMode = it }, enabled = false)
            }
            if (liveMode) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(liveConfirm, { liveConfirm = it })
                    Text("Подтверждаю риск реальной торговли", style = MaterialTheme.typography.bodySmall)
                }
            }

            error?.let { Text(it, color = ActaRed) }
            Spacer(Modifier.height(8.dp))
            Button(
                onClick = {
                    error = when {
                        symbol.isBlank() -> "Укажите символ"
                        allSymbols.isNotEmpty() && symbol !in allSymbols ->
                            "Символ $symbol не найден среди фьючерсных пар Bybit"
                        liveMode && !liveConfirm -> "Подтвердите риск реальной торговли"
                        liveMode && prefs.apiKey.isBlank() -> "Для реальной торговли задайте API-ключи в Настройках"
                        else -> null
                    }
                    if (error != null) return@Button
                    val riskPct = listOf(0.005, 0.0075, 0.01)[riskSel]
                    scope.launch {
                        val body = org.json.JSONObject()
                            .put("symbol", symbol).put("riskPct", riskPct * 100.0)
                            .put("rangeModuleOn", rangeOn).put("paperMode", true)
                            .put("targetPnlUsdt", fNumA(targetPnl) ?: 0.0)
                        val added = RemotePanel.post("/api/acta", mapOf("action" to "add"), body)
                        if (added.isFailure) {
                            error = added.exceptionOrNull()?.message ?: "Сервер отклонил создание"
                            return@launch
                        }
                        // Новый идентификатор присваивает сервер; свежий состав уже
                        // зеркалится post() → старт по symbol запрещён, поэтому берём id.
                        val cfg = ActaBotManager.get().bots.value.firstOrNull { it.symbol == symbol }
                        if (cfg == null) {
                            error = "Бот создан, но снимок состава ещё не получен — нажмите Старт в карточке"
                            return@launch
                        }
                        val started = RemotePanel.post("/api/acta", mapOf("action" to "start", "id" to cfg.id))
                        error = started.exceptionOrNull()?.message
                        if (started.isSuccess) onDone()
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text("Создать и запустить") }
        }
    }
}

// ============================== КАРТОЧКА БОТА ==============================

@Composable
private fun ActaBotCard(config: ActaConfig, flow: StateFlow<ActaState>?, manager: ActaBotManager) {
    val state = (flow?.collectAsState()?.value) ?: ActaState(id = config.id)
    val scope = rememberCoroutineScope()
    var commandError by remember(config.id) { mutableStateOf("") }
    val price = state.lastPrice
    val posPnl = state.pos?.let { p ->
        if (price > 0 && p.entry > 0)
            (if (p.side == Side.BUY) (price - p.entry) * p.qty else (p.entry - price) * p.qty)
        else 0.0
    } ?: 0.0

    // Вычисляемый статус: «РАБОТАЕТ» зелёным только при реально разрешённых входах
    val blockReason: String? = when {
        state.status != "RUNNING" -> null
        state.haltDay || state.portfolioHalt -> "стоп-день: дневной лимит убытка 2.5%"
        state.quarantineUntil > System.currentTimeMillis() -> "карантин пары (EV<0 на 20 циклах)"
        else -> null
    }

    // PF из накопительных счётчиков движка (grossWinSum/grossLossSum по DEAL-записям,
    // не зависит от капнутого журнала циклов): «—» пока сделок нет; «≥10» вместо
    // ложного «99.00», когда только выигрыши.
    val pfText = when {
        state.deals == 0 -> "—"
        state.grossLossSum > 0 -> "%.2f".format(dzA(state.grossWinSum / state.grossLossSum))
        state.grossWinSum > 0 -> "≥10"
        else -> "—"
    }

    Card(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("🔄 ${config.symbol}", fontWeight = FontWeight.Bold, color = ActaTeal)
                Spacer(Modifier.weight(1f))
                Text(
                    when {
                        blockReason != null -> "⏸ ВХОДЫ ЗАБЛОКИРОВАНЫ: $blockReason"
                        state.status == "RUNNING" -> "● РАБОТАЕТ"
                        state.status == "STOPPED" -> "○ ОСТАНОВЛЕН"
                        else -> "○"
                    },
                    color = when {
                        blockReason != null -> ActaOrange
                        state.status == "RUNNING" -> ActaGreen
                        else -> ActaMuted
                    },
                    fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall
                )
            }
            Text(
                "АЦТА • риск ${"%.2f".format(config.riskPct * 100)}%/цикл • " +
                    (if (config.paperMode) "СИМУЛЯЦИЯ" else "РЕАЛЬНЫЙ") +
                    " • режим: ${state.regime} (${state.regimeBars} бар.)" +
                    " • taker ${"%.3f".format(state.takerFeePct)}%${if (state.feeRatesLive) " (биржа)" else " (VIP0)"}" +
                    (if (state.equityUsdt > 0) " • депозит ${"%.0f".format(state.equityUsdt)}" else ""),
                color = if (config.paperMode) ActaBlue else ActaRed,
                style = MaterialTheme.typography.bodySmall
            )
            Spacer(Modifier.height(6.dp))

            // KPI-панель (§8: PF нетто, доля комиссий, maker-доля — KPI, а не детали)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                ActaChip("Нетто", "${"%.2f".format(state.realizedNet)}",
                    if (state.realizedNet >= 0) ActaGreen else ActaRed)
                ActaChip("PF нетто", if (state.deals > 0) "%.2f".format(state.profitFactor) else "—",
                    if (state.profitFactor >= 1.5) ActaGreen else if (state.profitFactor >= 1.0) ActaOrange else ActaMuted)
                ActaChip("Сделок", "${state.deals} (win ${state.wins})", ActaMuted)
                ActaChip("Сегодня", "${state.dayDeals}", ActaMuted)
            }
            Spacer(Modifier.height(4.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                ActaChip("Комиссии", "−${"%.2f".format(dzA(state.feesTotal))}",
                    if (state.feeShare > 0.20) ActaRed else ActaMuted)
                ActaChip("Доля комис.", if (state.grossProfitPos > 0) "%.0f%%".format(state.feeShare * 100) else "—",
                    if (state.feeShare > 0.20) ActaRed else ActaGreen)
                ActaChip("Maker-входы", "${"%.0f".format(state.makerShare * 100)}%",
                    if (state.makerShare >= 0.7) ActaGreen else ActaOrange)
                ActaChip("Циклов до адапт.", "${30 - state.cyclesSinceAdapt}", ActaMuted)
            }
            if (state.fundingTotal != 0.0)
                Text("Funding: ${"%.2f".format(-state.fundingTotal)} USDT",
                    color = ActaMuted, style = MaterialTheme.typography.bodySmall)

            // ---- Минутный график M1 с уровнями позиции ----
            if (state.chartCandles.size >= 30) {
                Spacer(Modifier.height(6.dp))
                val levels = mutableListOf<ChartLevel>()
                state.pos?.let { p ->
                    val isLong = p.side == Side.BUY
                    val entryC = if (isLong) ActaGreen else ActaRed
                    levels += ChartLevel(p.entry, entryC, 3f, label = "вход ${pfA(p.entry)}")
                    if (p.stopPct != 0.0) {
                        val sl = if (isLong) p.entry * (1 - p.stopPct / 100) else p.entry * (1 + p.stopPct / 100)
                        levels += ChartLevel(sl, ActaRed, 2f, dashed = true,
                            label = (if (p.stopPct > 0) "стоп " else "БУ+ ") + pfA(sl))
                    }
                    if (!p.tp1Done) {
                        val tp = if (isLong) p.entry * (1 + p.tp1Pct / 100) else p.entry * (1 - p.tp1Pct / 100)
                        levels += ChartLevel(tp, ActaGreen, 2f, dashed = true, label = "TP1 ${pfA(tp)}")
                    } else if (p.peak > 0 && p.trailPct > 0) {
                        val tr = if (isLong) p.peak * (1 - p.trailPct / 100) else p.peak * (1 + p.trailPct / 100)
                        levels += ChartLevel(tr, ActaOrange, 2f, dashed = true, label = "трейл ${pfA(tr)}")
                    }
                }
                state.pending?.let { p ->
                    levels += ChartLevel(p.limitPrice, ActaOrange, 2f, dashed = true,
                        label = "лимит ${pfA(p.limitPrice)}")
                }
                Text("M1 • ${config.symbol}", color = ActaMuted, style = MaterialTheme.typography.bodySmall)
                CandleChartWithLevels(state.chartCandles, levels, maxCandles = 120, livePrice = price)
            }

            // ---- Позиция: P&L по текущей позиции и итого ----
            state.pos?.let { p ->
                Spacer(Modifier.height(6.dp))
                val isLong = p.side == Side.BUY
                val g = if (price > 0 && p.entry > 0)
                    (if (isLong) (price - p.entry) / p.entry * 100 else (p.entry - price) / p.entry * 100) else 0.0
                val exitFee = p.qty * price * state.takerFeePct / 100
                val entryFee = p.qty * p.entry * (if (p.entryMaker) state.makerFeePct else state.takerFeePct) / 100
                val floatNet = posPnl - exitFee - entryFee
                val posC = if (posPnl >= 0) ActaGreen else ActaRed
                Text(
                    "${if (isLong) "🟢 ЛОНГ" else "🔴 ШОРТ"} ${p.cycleId} • ${trimQtyA(p.qty)} @ ${pfA(p.entry)}" +
                        (if (price > 0) " → ${pfA(price)}" else "") + " • ${p.module}",
                    color = posC, fontWeight = FontWeight.Bold,
                    style = MaterialTheme.typography.bodySmall)
                Text(
                    "P&L позиции: ${"%+.2f".format(posPnl)} USDT (${"%+.2f".format(g)}%) • " +
                        "≈нетто после комиссий ${"%+.2f".format(floatNet)} USDT",
                    color = posC, style = MaterialTheme.typography.bodySmall)
                Text(
                    "стоп −${"%.2f".format(p.stopPct)}%" +
                        (if (!p.tp1Done) " • TP1 +${"%.2f".format(p.tp1Pct)}% (50%)"
                         else " • TP1 взят, трейл ${"%.2f".format(p.trailPct)}% от пика ${pfA(p.peak)}"),
                    color = ActaMuted, style = MaterialTheme.typography.bodySmall)
                val total = state.realizedNet + floatNet
                Text(
                    "ИТОГО: реализовано ${"%+.2f".format(state.realizedNet)} + плавающее ${"%+.2f".format(floatNet)} = " +
                        "${"%+.2f".format(total)} USDT",
                    color = if (total >= 0) ActaGreen else ActaRed, fontWeight = FontWeight.Bold,
                    style = MaterialTheme.typography.bodySmall)
            }
            state.pending?.let { p ->
                Spacer(Modifier.height(4.dp))
                Text(if (p.taker) "⏳ эскалация: ТЕЙКЕР-${if (p.side == Side.BUY) "ЛОНГ" else "ШОРТ"} " +
                    "(market) — ждём подтверждение биржи"
                else "⏳ maker-лимит ${if (p.side == Side.BUY) "ЛОНГ" else "ШОРТ"} @ ${pfA(p.limitPrice)} " +
                    "(${p.module}) — ждёт исполнения ≤2 баров",
                    color = ActaOrange, style = MaterialTheme.typography.bodySmall)
            }

            // R85 (Б5): активные блокировки со счётчиками/таймерами — строка от движка
            if (state.blocksText.isNotEmpty())
                Text("⛔ Блокировки: ${state.blocksText}", color = ActaOrange,
                    style = MaterialTheme.typography.bodySmall)
            // R85 (Б6): последний отказ — видно, ЧТО именно не даёт войти
            if (state.lastReject.isNotEmpty() && state.pos == null)
                Text("Последний отказ: ${state.lastReject}", color = ActaOrange,
                    style = MaterialTheme.typography.bodySmall)

            // Адаптированные параметры (§5)
            Text("Параметры: трейл ${"%.2f".format(state.params.trailMult)}×ATR • " +
                "порог ±${"%.2f".format(state.params.thrIn)} • " +
                "риск ${"%.2f".format(state.params.riskPct * 100)}%",
                color = ActaPurple, style = MaterialTheme.typography.bodySmall)
            if (state.lastAdaptNote.isNotEmpty())
                Text(state.lastAdaptNote, color = ActaMuted, style = MaterialTheme.typography.bodySmall)

            if (state.message.isNotEmpty()) {
                Spacer(Modifier.height(2.dp))
                Text(state.message, color = ActaMuted, style = MaterialTheme.typography.bodySmall)
            }

            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    val action = if (state.status == "RUNNING") "stop" else "start"
                    scope.launch {
                        commandError = RemotePanel.post("/api/acta", mapOf("action" to action, "id" to config.id))
                            .exceptionOrNull()?.message ?: ""
                    }
                }) { Text(if (state.status == "RUNNING") "Стоп" else "Старт", color = ActaBlue) }
                OutlinedButton(enabled = state.pos == null, onClick = {
                    scope.launch {
                        commandError = RemotePanel.post("/api/acta", mapOf("action" to "remove", "id" to config.id))
                            .exceptionOrNull()?.message ?: ""
                    }
                }) { Text("Удалить", color = ActaRed) }
            }
            if (commandError.isNotBlank()) Text(commandError, color = ActaRed,
                style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun ActaChip(label: String, value: String, color: Color, modifier: Modifier = Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, color = ActaMuted, style = MaterialTheme.typography.bodySmall)
        Text(value, color = color, fontWeight = FontWeight.Bold,
            style = MaterialTheme.typography.bodySmall)
    }
}
