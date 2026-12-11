package com.cryptobot.app.rescue

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.cryptobot.app.bybit.BybitApi
import com.cryptobot.app.bybit.BybitPortfolio
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val RcGreen = Color(0xFF3FB950)
private val RcRed = Color(0xFFF85149)
private val RcOrange = Color(0xFFD29922)
// R96: акцент «Спасателя» — фирменный оранжевый Bybit (вкладка в гамме биржи)
private val RcBlue = com.cryptobot.app.ui.BybitTheme.Yellow
private val RcMuted = Color(0xFF8B949E)
private val rcTimeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

/**
 * R92 «Спасатель» §7: блок в карточке позиции — компактная строка-индикатор
 * и разворачиваемая панель (анализ ≤ 2 с на кэше; авто-обновление 60 с, пока
 * развёрнута). Действия — только через диалог подтверждения с числами;
 * для позиций под управлением ботов приложения — режим «только анализ».
 */
@Composable
fun RescueBlock(
    api: BybitApi,
    row: BybitPortfolio.PositionRow,
    equity: Double,
    freeMargin: Double,
    managedBy: String,
    testnet: Boolean,
    stoppedIhgNote: Boolean = false,   // Ф4: по символу есть остановленный IHG-бот
) {
    val advisor = remember(row.symbol) { RescueAdvisor(api, testnet) }
    val scope = rememberCoroutineScope()
    var expanded by remember { mutableStateOf(false) }
    var report by remember { mutableStateOf<RescueReport?>(null) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var pendingAction by remember { mutableStateOf<RescueAction?>(null) }
    var flipConfirmStage by remember { mutableStateOf(0) }   // 0 — нет; 1 — первое подтверждено
    var actionResult by remember { mutableStateOf<String?>(null) }

    suspend fun load() {
        loading = true; error = null
        runCatching { advisor.analyze(row, equity, freeMargin, managedBy, stoppedIhgNote) }
            .onSuccess { report = it }
            .onFailure { error = it.message ?: "анализ недоступен" }
        loading = false
    }

    // авто-обновление панели каждые 60 с, пока развёрнута
    LaunchedEffect(expanded, row.markPrice) {
        if (!expanded) return@LaunchedEffect
        if (report == null) load()
        while (isActive && expanded) {
            delay(60_000L)
            load()
        }
    }

    // компактная строка-индикатор
    Row(verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
        modifier = Modifier.fillMaxWidth()) {
        val r = report
        if (r != null) {
            val c = when { r.phs >= 65 -> RcGreen; r.phs >= 45 -> RcBlue; r.phs >= 30 -> RcOrange; else -> RcRed }
            Text("🛟 Здоровье ${r.phs}/100 · ${r.phsLabel}", color = c,
                fontWeight = FontWeight.Bold, fontSize = 12.sp)
        } else {
            Text("🛟 Спасатель — анализ и план спасения", color = RcMuted, fontSize = 12.sp)
        }
        TextButton(onClick = { expanded = !expanded }) {
            Text(if (expanded) "Скрыть ▾" else "Спасатель ▸", color = RcBlue, fontSize = 12.sp)
        }
    }

    if (expanded) {
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 4.dp))
        error?.let { Text("⚠ $it", color = RcOrange, fontSize = 11.sp) }
        actionResult?.let { Text("✅ $it", color = RcGreen, fontSize = 11.sp) }
        report?.let { r ->
            val phsColor = when { r.phs >= 65 -> RcGreen; r.phs >= 45 -> RcBlue; r.phs >= 30 -> RcOrange; else -> RcRed }
            // шкала здоровья
            LinearProgressIndicator(
                progress = { r.phs / 100f },
                modifier = Modifier.fillMaxWidth().height(6.dp),
                color = phsColor, trackColor = RcMuted.copy(alpha = 0.25f),
            )
            Text("Анализ ${rcTimeFmt.format(Date(r.atMs))} · режим ${r.regimeRu} · " +
                "ATR(1h) ${RescueAnalyzer.fmtPx(r.atr1hAbs)}" +
                (if (r.testnet) " · TESTNET" else ""), color = RcMuted, fontSize = 10.sp)
            if (r.analysisOnly)
                Text("🤖 Позицией управляет ${r.managedBy} — режим «только анализ», " +
                    "действия отключены во избежание конфликта с движком", color = RcOrange, fontSize = 10.sp)

            // разложение факторов
            Spacer(Modifier.height(4.dp))
            r.factors.forEach { f ->
                val mark = if (f.value > 0.1) "+" else if (f.value < -0.1) "−" else "0"
                val mc = if (f.value > 0.1) RcGreen else if (f.value < -0.1) RcRed else RcMuted
                Row(Modifier.fillMaxWidth()) {
                    Text(mark, color = mc, fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(end = 6.dp))
                    Column {
                        Text("${f.name} — ${RescueAnalyzer.fmtSigned2(f.value)}", fontSize = 11.sp,
                            fontWeight = FontWeight.Bold)
                        Text(f.note, color = RcMuted, fontSize = 10.sp)
                    }
                }
            }

            // блок рынка
            Spacer(Modifier.height(4.dp))
            Text("Рынок:", fontWeight = FontWeight.Bold, fontSize = 11.sp)
            r.marketLines.forEach { Text("• $it", color = RcMuted, fontSize = 10.sp) }
            Text("Безубыток нетто (комиссии+фандинг): ${RescueAnalyzer.fmtPx(r.breakevenNet)}",
                fontSize = 11.sp, fontWeight = FontWeight.Bold)

            // вероятности целей
            if (r.targets.isNotEmpty()) {
                Spacer(Modifier.height(2.dp))
                r.targets.forEach { t ->
                    Text("${t.label} ${RescueAnalyzer.fmtPx(t.price)}: ${(t.prob * 100).toInt()}% " +
                        "за ~${t.medianHours.toInt()} ч (n=${t.n}); в похожем режиме " +
                        "${(t.condProb * 100).toInt()}% (n=${t.condN})" +
                        if (t.rough) " — мало данных" else "",
                        color = if (t.label.contains("Ликвидация") || t.label.contains("Стоп")) RcRed
                            else MaterialTheme.colorScheme.onSurface,
                        fontSize = 10.sp)
                }
            }

            // сценарии
            Spacer(Modifier.height(6.dp))
            r.scenarios.forEach { sc ->
                ScenarioCard(sc, r.analysisOnly, onRun = { pendingAction = it })
                Spacer(Modifier.height(4.dp))
            }

            // плашка честности
            r.honestyNotes.forEach { Text(it, color = RcMuted, fontSize = 9.sp) }
        }
    }

    // диалог подтверждения действия (для разворота — двойной)
    pendingAction?.let { act ->
        val isFlip = act is RescueAction.Flip
        val needSecond = isFlip && flipConfirmStage == 0
        AlertDialog(
            onDismissRequest = { pendingAction = null; flipConfirmStage = 0 },
            title = { Text(if (needSecond) "⚠ ${act.confirmTitle}" else act.confirmTitle,
                fontWeight = FontWeight.Bold, fontSize = 15.sp) },
            text = {
                Column {
                    act.confirmLines.forEach { Text("• $it", fontSize = 12.sp) }
                    if (isFlip && flipConfirmStage == 1)
                        Text("ПОСЛЕДНЕЕ подтверждение: позиция будет закрыта и открыта встречная.",
                            color = RcRed, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    if (act is RescueAction.Average)
                        Text("Усреднение удваивает и риск — при сломе уровня убыток придёт по двойному объёму.",
                            color = RcRed, fontSize = 11.sp)
                }
            },
            confirmButton = {
                Button(
                    colors = if (act is RescueAction.CloseAll || isFlip)
                        ButtonDefaults.buttonColors(containerColor = RcRed)
                    else ButtonDefaults.buttonColors(),
                    onClick = {
                        if (needSecond) { flipConfirmStage = 1; return@Button }
                        val a = act
                        pendingAction = null; flipConfirmStage = 0
                        scope.launch {
                            actionResult = null
                            runCatching { advisor.execute(row, a) }
                                .onSuccess { actionResult = it; report = null; load() }
                                .onFailure { actionResult = "⚠ не исполнено: ${it.message}" }
                        }
                    }) { Text(if (needSecond) "Продолжить" else "Выполнить", fontSize = 12.sp) }
            },
            dismissButton = {
                TextButton(onClick = { pendingAction = null; flipConfirmStage = 0 }) {
                    Text("Отложить")
                }
            })
    }
}

@Composable
private fun ScenarioCard(sc: RescueScenario, analysisOnly: Boolean,
                         onRun: (RescueAction) -> Unit) {
    val border = if (sc.recommended) RcBlue else RcMuted.copy(alpha = 0.4f)
    androidx.compose.material3.Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
        border = androidx.compose.foundation.BorderStroke(1.dp, border),
    ) {
        Column(Modifier.padding(8.dp)) {
            Row(horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth()) {
                Text((if (sc.recommended) "★ " else "") + "${sc.code} · ${sc.title}",
                    fontWeight = FontWeight.Bold, fontSize = 12.sp,
                    color = if (sc.recommended) RcBlue else MaterialTheme.colorScheme.onSurface)
                sc.expectedUsdt?.let {
                    Text(BybitPortfolio.fmtSigned(it) + " USDT",
                        color = if (it >= 0) RcGreen else RcRed, fontSize = 11.sp,
                        fontWeight = FontWeight.Bold)
                }
            }
            Text(sc.summary, color = RcMuted, fontSize = 10.sp)
            sc.steps.forEach { Text("• $it", fontSize = 11.sp) }
            if (sc.probText.isNotEmpty()) Text(sc.probText, color = RcMuted, fontSize = 10.sp)
            sc.warn?.let { Text("⚠ $it", color = RcRed, fontSize = 10.sp) }
            sc.action?.let { act ->
                Spacer(Modifier.height(4.dp))
                if (analysisOnly) {
                    Text("Действия отключены — позицией управляет бот", color = RcMuted, fontSize = 10.sp)
                } else {
                    OutlinedButton(onClick = { onRun(act) }) {
                        Text("Выполнить", fontSize = 11.sp)
                    }
                }
            }
        }
    }
}
