package com.cryptobot.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.cryptobot.app.Platform
import com.cryptobot.app.data.Prefs
import com.cryptobot.app.engine.ActaBrainManager
import com.cryptobot.app.remote.RemotePanel
import kotlinx.coroutines.launch

// ═══ R276 «ЕДИНЫЙ МОЗГ»: карточка мета-контура в шапке вкладки АЦТА ═══
// Переключатели «Запуск» и «Симуляция/Live» — сразу в шапке («под ключ»:
// по умолчанию Запуск ON + Симуляция). Цвета локальные — палитра вкладки.

private val BrainTeal = Color(0xFF4DB6AC)
private val BrainGreen = Color(0xFF66BB6A)
private val BrainOrange = Color(0xFFFFA726)
private val BrainBlue = Color(0xFF64B5F6)
private val BrainMuted = Color(0xFF9E9E9E)
private val BrainRed = Color(0xFFE57373)

private fun brainPf(v: Double): String = (if (v >= 0) "+" else "") + "%.2f".format(v)

@Composable
fun ActaBrainCard(prefs: Prefs) {
    val brainContext = LocalContext.current
    val brain = remember { ActaBrainManager.get() }
    val ui by brain.ui.collectAsState()
    var enabled by remember { mutableStateOf(prefs.brainEnabled) }
    var live by remember { mutableStateOf(prefs.brainLive) }
    var autostart by remember { mutableStateOf(prefs.brainAutostart) }
    var slots by remember { mutableStateOf(prefs.brainSlots.coerceIn(1, 3)) }   // R276: потолок 3
    var showReset by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val serverStatus by RemotePanel.status.collectAsState()
    val remoteBrain = serverStatus?.contours?.get("brain")?.optJSONObject("remote")
    if (Platform.serverViewerMode) {
        LaunchedEffect(ui.enabled) { enabled = ui.enabled }
        LaunchedEffect(ui.slots) { slots = ui.slots.coerceIn(1, 3) }
        LaunchedEffect(remoteBrain?.optBoolean("autostart", true)) {
            autostart = remoteBrain?.optBoolean("autostart", true) ?: true
        }
        LaunchedEffect(Unit) { live = false }
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
    ) {
        Column(Modifier.padding(12.dp)) {
            Text("🧭 МОЗГ АЦТА — автономный мета-контур (R276)",
                fontWeight = FontWeight.Bold, color = BrainTeal)
            Spacer(Modifier.height(2.dp))
            Text("Единая концепция: сканер топ-40 монет Bybit каждые 30 сек, гигиена " +
                "(спред ≤0.05%, |фандинг| ≤0.1%/8ч, ±15 мин вокруг funding-начисления — вне входа), " +
                "режим подтверждён гистерезисом (R228), направление — ScalpSignals (порог 0.45), " +
                "план R233: стоп 1.56 ATR за круглым уровнем, TP1 1.48 ATR перед ним, " +
                "эдж TP1 ≥1.5× издержек; фиксированной второй цели нет, остаток ведёт трейлинг. " +
                "Мозг — единственный владелец alpha-решения, движок исполняет сохранённый план. " +
                "Выходы: стоп → TP1 50% → безубыток всей кампании → трейлинг → тайм-стоп. " +
                "В казну и обучение один раз уходит полный итог: вход, TP1, остаток, комиссии и funding. " +
                "прибыль остаётся в общем депозите. Слоты 1–3 (ТЗ: не более трёх монет), " +
                "не более двух в одну сторону. Риск-каркас: база 0.75% депозита; серия убытков: " +
                "×0.75 → ×0.5 → пауза 60 мин (3 подряд) → пауза до 00:00 UTC (5 подряд), " +
                "профит серию сбрасывает. Стоп-день мозга −1.5% депозита: запусков нет до конца " +
                "суток, открытые кампании доводит движок. ЩИТ: окно 20 кампаний — винрейт <35% " +
                "и сумма <0 → риск 0.5% + гейт эджа 2.0; выход при винрейте ≥45% или сумме ≥0. " +
                "Таймауты R228: арм 120 сек, вход 30 мин, карантин монеты 60 мин. " +
                "Fail-closed: любая ошибка данных/сети — запуска нет.",
                color = BrainMuted, style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text("Запуск", color = BrainGreen, modifier = Modifier.weight(1f))
                Switch(checked = enabled, onCheckedChange = {
                    enabled = it
                    if (Platform.serverViewerMode) scope.launch {
                        RemotePanel.post("/api/brain", mapOf("action" to "set", "enabled" to if (it) "1" else "0"))
                    } else prefs.brainEnabled = it
                })
            }
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text(if (live) "Режим: LIVE — реальные сделки" else "Режим: СИМУЛЯЦИЯ (paper)",
                    color = if (live) BrainOrange else BrainBlue, modifier = Modifier.weight(1f))
                Switch(checked = live, enabled = !Platform.serverViewerMode, onCheckedChange = {
                    live = it; prefs.brainLive = it
                })
            }
            if (live) Text("⚠ LIVE: сделки реальные — нужны торговые ключи Bybit. Пробной сделки нет: " +
                "ключ, спецификация и комиссии проверяются до старта, а учёт идёт только по фактическим executions.",
                color = BrainOrange, style = MaterialTheme.typography.bodySmall)
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text("Автозапуск с приложением",
                    color = BrainGreen, modifier = Modifier.weight(1f))
                Switch(checked = autostart, onCheckedChange = {
                    autostart = it
                    if (Platform.serverViewerMode) scope.launch {
                        RemotePanel.post("/api/brain", mapOf("action" to "set", "autostart" to if (it) "1" else "0"))
                    } else prefs.brainAutostart = it
                })
            }
            // R276: потолок слотов — ТЗ «не более трёх монет»; выбор 1/2/3
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text("Монет одновременно (не более трёх):",
                    color = BrainTeal, modifier = Modifier.weight(1f))
                listOf(1, 2, 3).forEach { n ->
                    Text(
                        "  $n  ",
                        color = if (slots == n) Color.White else BrainMuted,
                        fontWeight = if (slots == n) FontWeight.Bold else FontWeight.Normal,
                        modifier = Modifier.clickable {
                            slots = n
                            if (Platform.serverViewerMode) scope.launch {
                                RemotePanel.post("/api/brain", mapOf("action" to "set", "slots" to n.toString()))
                            } else prefs.brainSlots = n
                        }
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
            Text("Фаза: " + ui.phase + (if (ui.phaseDetail.isNotBlank()) " — " + ui.phaseDetail else ""),
                color = BrainTeal, style = MaterialTheme.typography.bodySmall)
            if (ui.shieldOn)
                Text("🛡 ЩИТ АКТИВЕН (R276): окно 20 кампаний доказало провал — риск 0.5%, " +
                    "гейт эджа сканера 2.0; выход при винрейте ≥45% или сумме окна ≥0",
                    color = BrainOrange, style = MaterialTheme.typography.bodySmall)
            if (ui.pauseLeftMs > 0)
                Text("Пауза запусков (тормоз серии): " + (ui.pauseLeftMs / 60000) + " мин",
                    color = BrainRed, style = MaterialTheme.typography.bodySmall)
            ui.active.forEach {
                Text("▸ " + it, color = BrainGreen, style = MaterialTheme.typography.bodySmall)
            }
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text("Казна: " + brainPf(ui.kazna) + " USDT" + (if (!live) " [сим]" else "") +
                    " · сегодня " + brainPf(ui.dayPnl) + " · кампаний " + ui.cyclesTotal +
                    " (побед " + ui.cyclesWon + ")" +
                    (if (ui.riskMul < 1.0) " · риск ×" + "%.2f".format(ui.riskMul) else "") +
                    (if (ui.consecLosses > 0) " · серия убытков " + ui.consecLosses else ""),
                    color = if (ui.kazna >= 0) BrainGreen else BrainRed,
                    style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                TextButton(onClick = { showReset = true }) { Text("Обнулить") }
            }
            if (ui.statsResetAtMs > 0) {
                val resetAt = java.text.SimpleDateFormat("dd.MM.yyyy HH:mm", java.util.Locale.getDefault())
                    .format(java.util.Date(ui.statsResetAtMs))
                Text("Внутренняя статистика обнулена: $resetAt",
                    color = BrainMuted, style = MaterialTheme.typography.bodySmall)
            }
            if (ui.candidates.isNotEmpty())
                Text("Кандидаты: " + ui.candidates.joinToString(" · "),
                    color = BrainMuted, style = MaterialTheme.typography.bodySmall)
            if (ui.scannerError.isNotBlank())
                Text("Сканер: " + ui.scannerError,
                    color = BrainOrange, style = MaterialTheme.typography.bodySmall)
            if (ui.scannerNote.isNotBlank())
                Text("Гейты сканера: " + ui.scannerNote,
                    color = BrainMuted, style = MaterialTheme.typography.bodySmall)
            ui.lastEpisodes.forEach {
                Text("· " + it, color = BrainMuted, style = MaterialTheme.typography.bodySmall)
            }
            if (showReset) {
                AlertDialog(
                    onDismissRequest = { showReset = false },
                    title = { Text("Обнулить результаты мозга?") },
                    text = {
                        Text("Будут обнулены только казна, дневной итог, серии убытков, риск-множитель, " +
                            "паузы, счётчики кампаний, ЩИТ и старые эпизоды обучения. " +
                            "Открытые позиции и ордера не закрываются и не отменяются, биржевой баланс не изменяется, " +
                            "восстановление текущих кампаний сохраняется.")
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            if (Platform.serverViewerMode) scope.launch {
                                RemotePanel.post("/api/brain", mapOf("action" to "reset"))
                            } else brain.resetStatistics()
                            showReset = false
                        }) { Text("Обнулить статистику", color = BrainRed) }
                    },
                    dismissButton = {
                        TextButton(onClick = { showReset = false }) { Text("Отмена") }
                    })
            }
        }
    }
}
