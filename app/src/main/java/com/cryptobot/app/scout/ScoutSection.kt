package com.cryptobot.app.scout

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.BorderStroke
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.cryptobot.app.bybit.BybitApi
import com.cryptobot.app.bybit.BybitPortfolio
import com.cryptobot.app.data.Prefs
import com.cryptobot.app.ui.AppNavBus
import com.cryptobot.app.ui.BybitCard
import com.cryptobot.app.ui.BybitTheme
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val ScGreen = Color(0xFF3FB950)
private val ScRed = Color(0xFFF85149)
private val ScOrange = Color(0xFFD29922)
// R96: акцент раздела — фирменный оранжевый Bybit (вкладка в гамме биржи)
private val ScBlue = BybitTheme.Yellow
private val ScMuted = BybitTheme.Muted
private val scTimeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

/**
 * R92 «Оценка монеты» §7: кнопка в портфеле Bybit, диалог выбора тикера
 * (поиск + топ-50 по обороту) и карточка «Паспорт монеты». Функция
 * наблюдательная: торговых действий не выполняет.
 */
@Composable
fun ScoutBlock(prefs: Prefs, api: BybitApi) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val advisor = remember { ScoutAdvisor(api, prefs.environment == com.cryptobot.app.bybit.BybitEnv.TESTNET) }
    var showDialog by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var stage by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var report by remember { mutableStateOf<ScoutReport?>(null) }
    var riskSel by remember { mutableIntStateOf(1) }       // 0=0.5% 1=0.75% 2=1.0%
    val riskPcts = listOf(0.005, 0.0075, 0.01)

    // R96: независимое наблюдение — состояние фонового цикла ScoutWatcher
    val watchRunning by ScoutWatcher.isRunning.collectAsState()
    val watchPhase by ScoutWatcher.sweepPhase.collectAsState()
    val watchLastAt by ScoutWatcher.lastSweepAt.collectAsState()
    val watchError by ScoutWatcher.lastError.collectAsState()
    val watchStatuses by ScoutWatcher.statuses.collectAsState()
    val watchAlerts by ScoutWatcher.alerts.collectAsState()
    var watchEnabled by remember { mutableStateOf(prefs.scoutWatchEnabled) }
    var intervalMin by remember { mutableIntStateOf(prefs.scoutWatchIntervalMin) }
    var topN by remember { mutableIntStateOf(prefs.scoutWatchTopN) }
    var watchlist by remember { mutableStateOf(prefs.scoutWatchlist) }

    fun run(symbol: String) {
        scope.launch {
            busy = true; error = null; stage = "запуск…"
            runCatching { advisor.evaluate(symbol, riskPcts[riskSel]) { stage = it } }
                .onSuccess { report = it }
                .onFailure { error = it.message ?: "ошибка оценки" }
            busy = false
        }
    }

    BybitCard("🔍 Оценка монеты — наблюдение и паспорт") {

        // ---------- R96: АЛЕРТЫ пойманных точек входа ----------
        if (watchAlerts.isNotEmpty()) {
            Row(horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()) {
                Text("🚨 Поймана точка входа (${watchAlerts.size})",
                    color = BybitTheme.Yellow, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                TextButton(onClick = { ScoutWatcher.clearAlerts(context) }) {
                    Text("очистить", color = ScMuted, fontSize = 11.sp)
                }
            }
            watchAlerts.forEach { a ->
                EntryAlertCard(a,
                    onOpen = { run(a.symbol) },
                    onDismiss = { ScoutWatcher.dismissAlert(context, a.id) })
                Spacer(Modifier.height(6.dp))
            }
            Spacer(Modifier.height(4.dp))
        }

        // ---------- R96: независимая периодическая оценка ----------
        Row(verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.weight(1f)) {
                Text("🛰 Независимая оценка — каждые $intervalMin мин",
                    fontWeight = FontWeight.Bold, fontSize = 12.sp)
                Text("watchlist + топ-$topN по обороту; сайзинг от фактического " +
                    "портфеля; алерт при вердикте «входить сейчас»",
                    color = ScMuted, fontSize = 10.sp)
            }
            Switch(checked = watchEnabled,
                onCheckedChange = { watchEnabled = it; prefs.scoutWatchEnabled = it },
                colors = SwitchDefaults.colors(
                    checkedTrackColor = BybitTheme.Yellow,
                    checkedThumbColor = Color(0xFF17181E)))
        }
        Spacer(Modifier.height(4.dp))
        // периодичность
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Период:", color = ScMuted, fontSize = 11.sp,
                modifier = Modifier.align(Alignment.CenterVertically))
            listOf(5, 15, 30, 60).forEach { m ->
                if (intervalMin == m)
                    Button(onClick = {}, modifier = Modifier.height(30.dp),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp, vertical = 0.dp)) {
                        Text("${m}м", fontSize = 11.sp) }
                else OutlinedButton(onClick = {
                        intervalMin = m; prefs.scoutWatchIntervalMin = m },
                    modifier = Modifier.height(30.dp),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp, vertical = 0.dp)) {
                    Text("${m}м", fontSize = 11.sp) }
            }
        }
        Spacer(Modifier.height(4.dp))
        // глубина топа по обороту
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Топ оборота:", color = ScMuted, fontSize = 11.sp,
                modifier = Modifier.align(Alignment.CenterVertically))
            listOf(0, 3, 5, 10).forEach { n ->
                if (topN == n)
                    Button(onClick = {}, modifier = Modifier.height(30.dp),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp, vertical = 0.dp)) {
                        Text(if (n == 0) "выкл" else "$n", fontSize = 11.sp) }
                else OutlinedButton(onClick = { topN = n; prefs.scoutWatchTopN = n },
                    modifier = Modifier.height(30.dp),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp, vertical = 0.dp)) {
                    Text(if (n == 0) "выкл" else "$n", fontSize = 11.sp) }
            }
        }
        Spacer(Modifier.height(6.dp))
        OutlinedTextField(
            value = watchlist,
            onValueChange = {
                watchlist = it.uppercase().filter { c -> c.isLetterOrDigit() || c == ',' }
                prefs.scoutWatchlist = watchlist
            },
            label = { Text("Watchlist (через запятую)") },
            singleLine = true, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier.fillMaxWidth()) {
            Text(
                when {
                    watchRunning -> watchPhase ?: "оценка…"
                    watchLastAt > 0 -> "Последний проход ${scTimeFmt.format(Date(watchLastAt))} · монет: ${watchStatuses.size}"
                    else -> "Прохода ещё не было — цикл стартует с приложением"
                },
                color = ScMuted, fontSize = 10.sp, modifier = Modifier.weight(1f))
            TextButton(onClick = { scope.launch { ScoutWatcher.runSweep(context) } },
                enabled = !watchRunning) {
                Text(if (watchRunning) "Оценка…" else "Проверить сейчас", color = ScBlue)
            }
        }
        if (watchRunning)
            LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 2.dp),
                color = BybitTheme.Yellow)
        watchError?.let { Text("⚠ $it", color = ScOrange, fontSize = 11.sp) }
        // статусы монет под наблюдением
        watchStatuses.forEach { st ->
            Row(horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth()) {
                Text(st.symbol, fontWeight = FontWeight.Bold, fontSize = 11.sp)
                Text(
                    if (st.error.isNotEmpty()) "⚠ ${st.error}"
                    else {
                        val vd = when (st.verdict) {
                            ScoutVerdict.ENTER_NOW.name -> "входить сейчас"
                            ScoutVerdict.WAIT_PULLBACK.name -> "ждать отката"
                            ScoutVerdict.WAIT_BREAKOUT.name -> "ждать пробоя"
                            ScoutVerdict.NO_ENTRY.name -> "не входить"
                            else -> "—"
                        }
                        val dir = when (st.direction) { 1 -> " · ЛОНГ"; -1 -> " · ШОРТ"; else -> "" }
                        "${st.rating}/100 · $vd$dir"
                    },
                    color = when {
                        st.error.isNotEmpty() -> ScOrange
                        st.verdict == ScoutVerdict.ENTER_NOW.name -> ScGreen
                        st.verdict == ScoutVerdict.NO_ENTRY.name -> ScMuted
                        else -> ScOrange
                    },
                    fontSize = 11.sp)
            }
            Spacer(Modifier.height(2.dp))
        }

        // ---------- R92: ручной паспорт монеты ----------
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier.fillMaxWidth()) {
            Text("Ручной паспорт: рейтинг 0–100 из 8 факторов, вердикт «сейчас/ждать», " +
                "план с целями, размер и плечо от портфеля, сценарии в USDT.",
                color = ScMuted, fontSize = 11.sp, modifier = Modifier.weight(1f))
            TextButton(onClick = { showDialog = true }, enabled = !busy) {
                Text(if (busy) "Оценка…" else "Оценить монету", color = ScBlue)
            }
        }
        if (busy) {
            LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 4.dp),
                color = BybitTheme.Yellow)
            Text(stage, color = ScMuted, fontSize = 11.sp)
        }
        error?.let { Text("⚠ $it", color = ScOrange, fontSize = 12.sp) }
        report?.let { r ->
            Spacer(Modifier.height(6.dp))
            PassportCard(r, riskSel, { riskSel = it; run(r.symbol) }, riskPcts,
                onRefresh = { run(r.symbol) })
        }
    }

    if (showDialog) {
        ScoutSymbolDialog(api, onDismiss = { showDialog = false },
            onPick = { sym -> showDialog = false; run(sym) })
    }
}

/**
 * R96: карточка алерта «поймана точка входа» — рекомендации от фактического
 * состояния портфеля: сторона и тип входа, стоп, три тейка, размер/маржа/
 * плечо, досягаемость и оценочное время отработки.
 */
@Composable
private fun EntryAlertCard(a: EntryAlert, onOpen: () -> Unit, onDismiss: () -> Unit) {
    val dirTxt = if (a.isLong) "LONG" else "SHORT"
    val dirColor = if (a.isLong) ScGreen else ScRed
    Card(colors = CardDefaults.cardColors(containerColor = BybitTheme.SurfaceVar),
        border = BorderStroke(1.dp, BybitTheme.YellowDim),
        modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(10.dp)) {
            Row(horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()) {
                Text("$dirTxt ${a.symbol}", color = dirColor,
                    fontWeight = FontWeight.Bold, fontSize = 14.sp)
                Text("${a.rating}/100 · качество ${a.quality}",
                    color = BybitTheme.Yellow, fontWeight = FontWeight.Bold, fontSize = 12.sp)
            }
            Text("Поймана ${scTimeFmt.format(Date(a.atMs))} · тип входа: ${a.entryTypeRu}" +
                (if (a.testnet) " · TESTNET" else ""),
                color = ScMuted, fontSize = 10.sp)
            Spacer(Modifier.height(4.dp))
            Text("Вход ${ScoutAnalyzer.fmtPx(a.entryPrice)} · стоп ${ScoutAnalyzer.fmtPx(a.stopLoss)} " +
                "(−${ScoutAnalyzer.fmt2(a.stopPct * 100)}%)", fontSize = 12.sp)
            Text("TP1 ${ScoutAnalyzer.fmtPx(a.tp1)} (R:R ${ScoutAnalyzer.fmt2(a.rr1)}) · " +
                "TP2 ${ScoutAnalyzer.fmtPx(a.tp2)} (${ScoutAnalyzer.fmt2(a.rr2)}) · " +
                "TP3 ${ScoutAnalyzer.fmtPx(a.tp3)} (${ScoutAnalyzer.fmt2(a.rr3)})", fontSize = 12.sp)
            Text("Досягаемость TP1: ${(a.probTp1 * 100).toInt()}% · отработка " +
                ScoutAlerts.fmtHours(a.medianHoursTp1) +
                " · вся лестница " + ScoutAlerts.fmtHours(a.medianHoursTp3) +
                " (P ${(a.probTp3 * 100).toInt()}%)",
                color = BybitTheme.Yellow, fontSize = 11.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(2.dp))
            Text("Рекомендация: номинал ${ScoutAnalyzer.fmt2(a.notional)} USDT · маржа " +
                "${ScoutAnalyzer.fmt2(a.margin)} USDT · плечо ${a.leverage}× " +
                "(ликвидация ${ScoutAnalyzer.fmt2(a.liqDistAtr)}×ATR) · риск " +
                "${ScoutAnalyzer.fmt2(a.riskUsdt)} USDT " +
                "(${ScoutAnalyzer.fmt3(a.riskPctEff * 100)}% эквити)", fontSize = 11.sp)
            if (a.existingPosition)
                Text("⚠ По монете есть открытая позиция — рекомендация в режиме «добавка»",
                    color = ScOrange, fontSize = 10.sp)
            if (a.note.isNotEmpty())
                Text("⚠ ${a.note}", color = ScOrange, fontSize = 10.sp)
            Spacer(Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onOpen) { Text("📖 Паспорт", fontSize = 11.sp) }
                TextButton(onClick = onDismiss) { Text("скрыть", color = ScMuted, fontSize = 11.sp) }
            }
        }
    }
}

/** Диалог выбора тикера: поиск-автодополнение + топ-50 по обороту 24 ч. */
@Composable
private fun ScoutSymbolDialog(api: BybitApi, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    var query by remember { mutableStateOf("") }
    var symbols by remember { mutableStateOf<List<Pair<String, Double>>>(emptyList()) } // символ → оборот
    LaunchedEffect(Unit) {
        runCatching {
            symbols = api.tickers("linear")
                .map { it.symbol to it.turnover24h }
                .sortedByDescending { it.second }
        }
    }
    val matches = remember(query, symbols) {
        val q = query.uppercase()
        if (q.length >= 2) symbols.filter { it.first.startsWith(q) }.take(50)
        else symbols.take(50)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } },
        title = { Text("Оценить монету", fontWeight = FontWeight.Bold) },
        text = {
            Column {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it.uppercase().filter { c -> c.isLetterOrDigit() } },
                    label = { Text("Тикер (например BTCUSDT)") },
                    singleLine = true, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(6.dp))
                Text(if (query.length < 2) "Топ-50 по обороту 24 ч:" else "Совпадения:",
                    color = ScMuted, fontSize = 11.sp)
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp)) {
                    items(matches) { (sym, turn) ->
                        TextButton(onClick = { onPick(sym) }, modifier = Modifier.fillMaxWidth()) {
                            Row(horizontalArrangement = Arrangement.SpaceBetween,
                                modifier = Modifier.fillMaxWidth()) {
                                Text(sym, fontWeight = FontWeight.Bold)
                                Text(ScoutAnalyzer.fmtMoney(turn), color = ScMuted, fontSize = 11.sp)
                            }
                        }
                    }
                }
            }
        })
}

@Composable
private fun PassportCard(r: ScoutReport, riskSel: Int, onRisk: (Int) -> Unit,
                         riskPcts: List<Double>, onRefresh: () -> Unit) {
    val ratingColor = when {
        r.rating >= 65 -> ScGreen; r.rating >= 45 -> ScOrange; else -> ScRed
    }
    // Шапка: тикер, цена, рейтинг, вердикт
    Row(horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Column {
            Text(r.symbol, fontWeight = FontWeight.Bold, fontSize = 16.sp)
            Text("${ScoutAnalyzer.fmtPx(r.price)} · ${r.regimeRu} · ATR(1h) ${ScoutAnalyzer.fmt2(r.atr1hPct)}%",
                color = ScMuted, fontSize = 11.sp)
        }
        Column(horizontalAlignment = Alignment.End) {
            Text("${r.rating}/100", color = ratingColor, fontWeight = FontWeight.Bold, fontSize = 20.sp)
            Text("качество ${r.quality}", color = ScMuted, fontSize = 11.sp)
        }
    }
    Spacer(Modifier.height(4.dp))
    val dirText = when (r.direction) { 1 -> "ЛОНГ"; -1 -> "ШОРТ"; else -> "СТОРОНА НЕ ВЫБРАНА" }
    val dirColor = when (r.direction) { 1 -> ScGreen; -1 -> ScRed; else -> ScMuted }
    Text("$dirText · ${r.verdict.ru}", color = dirColor, fontWeight = FontWeight.Bold, fontSize = 14.sp)
    Text(r.verdictDetail, color = MaterialTheme.colorScheme.onSurface, fontSize = 12.sp)
    Text("⏱ ${r.cancelCondition}", color = ScMuted, fontSize = 11.sp)
    Text("Обновлено ${scTimeFmt.format(Date(r.atMs))} · история ${r.dataWindowHours} баров 1h",
        color = ScMuted, fontSize = 10.sp)
    if (r.existingPosition)
        Text("⚠ По монете есть открытая позиция — сайзинг в режиме «добавка»; " +
            "перспектива позиции — в «Спасателе»", color = ScOrange, fontSize = 11.sp)

    // Факторы
    Spacer(Modifier.height(6.dp))
    Text("Факторы рейтинга:", fontWeight = FontWeight.Bold, fontSize = 12.sp)
    r.factors.forEach { f ->
        val mark = if (f.value > 0.1) "+" else if (f.value < -0.1) "−" else "0"
        val mc = if (f.value > 0.1) ScGreen else if (f.value < -0.1) ScRed else ScMuted
        Row(Modifier.fillMaxWidth()) {
            Text(mark, color = mc, fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(end = 6.dp))
            Column {
                Text("${f.name} — ${ScoutAnalyzer.fmtSigned2(f.value)} (вес ${(f.weight * 100).toInt()}%)",
                    fontSize = 11.sp, fontWeight = FontWeight.Bold)
                Text(f.note, color = ScMuted, fontSize = 10.sp)
            }
        }
        Spacer(Modifier.height(2.dp))
    }

    // План
    r.plan?.let { p ->
        Spacer(Modifier.height(6.dp))
        Text("План входа (${p.entryType.ru}):", fontWeight = FontWeight.Bold, fontSize = 12.sp)
        Text("Вход ${ScoutAnalyzer.fmtPx(p.entryPrice)} · стоп ${ScoutAnalyzer.fmtPx(p.stopLoss)} " +
            "(−${ScoutAnalyzer.fmt2(p.stopPct * 100)}%)", fontSize = 12.sp)
        Text("TP1 ${ScoutAnalyzer.fmtPx(p.tp1)} (R:R ${ScoutAnalyzer.fmt2(p.rrNet1)}) · " +
            "TP2 ${ScoutAnalyzer.fmtPx(p.tp2)} (${ScoutAnalyzer.fmt2(p.rrNet2)}) · " +
            "TP3 ${ScoutAnalyzer.fmtPx(p.tp3)} (${ScoutAnalyzer.fmt2(p.rrNet3)})", fontSize = 12.sp)
        p.notes.forEach { Text(it, color = ScMuted, fontSize = 10.sp) }
    }

    // Вероятности и тайминг
    if (r.targets.isNotEmpty()) {
        Spacer(Modifier.height(6.dp))
        Text("Вероятности по истории монеты:", fontWeight = FontWeight.Bold, fontSize = 12.sp)
        r.targets.forEach { t ->
            Text("${t.label} ${ScoutAnalyzer.fmtPx(t.price)} (${ScoutAnalyzer.fmtSigned2(t.distPct)}%): " +
                "${(t.prob * 100).toInt()}% за ~${t.medianHours.toInt()} ч (n=${t.n})" +
                "; в похожем режиме ${(t.condProb * 100).toInt()}% (n=${t.condN})" +
                if (t.rough) " — мало данных, оценка грубая" else "",
                color = if (t.label == "Стоп") ScRed else MaterialTheme.colorScheme.onSurface,
                fontSize = 11.sp)
        }
    }

    // Размер и плечо
    r.sizing?.let { s ->
        Spacer(Modifier.height(6.dp))
        Text("Размер позиции и плечо (от портфеля):", fontWeight = FontWeight.Bold, fontSize = 12.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("0.5%" to 0, "0.75%" to 1, "1.0%" to 2).forEach { (label, idx) ->
                if (riskSel == idx) Button(onClick = {}, modifier = Modifier.weight(1f)) { Text(label, fontSize = 11.sp) }
                else OutlinedButton(onClick = { onRisk(idx) }, modifier = Modifier.weight(1f)) { Text(label, fontSize = 11.sp) }
            }
        }
        Text("Риск ${ScoutAnalyzer.fmt2(s.riskUsdt)} USDT (${ScoutAnalyzer.fmt3(s.riskPctEff * 100)}% эквити)" +
            (if (s.halvedByExposure) " — урезан вдвое за одностороннюю экспозицию" else ""),
            fontSize = 11.sp)
        if (s.valid)
            Text("Номинал ${ScoutAnalyzer.fmt2(s.notional)} USDT · объём ${ScoutAnalyzer.fmt3(s.qty)} · " +
                "плечо ${s.leverageRec}× (ликвидация ${ScoutAnalyzer.fmt2(s.liqDistAtrRec)}×ATR)",
                fontSize = 12.sp, fontWeight = FontWeight.Bold)
        s.leverageRows.forEach { lv ->
            Text("${lv.leverage}×: маржа ${ScoutAnalyzer.fmt2(lv.margin)} USDT · ликвидация " +
                "${ScoutAnalyzer.fmt2(lv.liqDistPct)}% (${ScoutAnalyzer.fmt2(lv.liqDistAtr)}×ATR)" +
                (if (lv.recommended) " — рекомендовано" else ""),
                color = if (lv.recommended) ScGreen else ScMuted, fontSize = 10.sp)
        }
        Text("Открытый риск портфеля: ${ScoutAnalyzer.fmt2(s.heatBeforePct)}% → " +
            "${ScoutAnalyzer.fmt2(s.heatAfterPct)}% эквити (лимит 6%) · маржа после: " +
            "${ScoutAnalyzer.fmt2(s.marginAfterPct)}% (лимит 50%)", color = ScMuted, fontSize = 10.sp)
        s.problems.forEach { Text("⚠ $it", color = ScOrange, fontSize = 10.sp) }
    }

    // Сценарии
    if (r.scenarios.isNotEmpty()) {
        Spacer(Modifier.height(6.dp))
        Text("Сценарии перспективы:", fontWeight = FontWeight.Bold, fontSize = 12.sp)
        r.scenarios.forEach { sc ->
            val c = if (sc.resultUsdt >= 0) ScGreen else ScRed
            Text("${sc.title}: ${BybitPortfolio.fmtSigned(sc.resultUsdt)} USDT",
                color = c, fontWeight = FontWeight.Bold, fontSize = 12.sp)
            Text("${sc.probText} · ${sc.timeText}. ${sc.note}", color = ScMuted, fontSize = 10.sp)
        }
    }

    // Честность + действия
    Spacer(Modifier.height(6.dp))
    r.notes.forEach { Text(it, color = ScMuted, fontSize = 10.sp) }
    Spacer(Modifier.height(4.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = {
            AppNavBus.actaPrefill.value = ActaPrefill(r.symbol, riskPcts[riskSel])
            AppNavBus.requestedTab.value = "АЦТА"
        }) { Text("🤖 В АЦТА-бота", fontSize = 11.sp) }
        OutlinedButton(onClick = onRefresh) { Text("🔄 Обновить", fontSize = 11.sp) }
    }
}

/** Предзаполнение формы АЦТА-бота из паспорта монеты. */
data class ActaPrefill(val symbol: String, val riskPct: Double)
