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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.cryptobot.app.engine.ActaBrainManager
import com.cryptobot.app.remote.RemotePanel
import kotlinx.coroutines.launch

private val BrainTeal = Color(0xFF4DB6AC)
private val BrainGreen = Color(0xFF66BB6A)
private val BrainOrange = Color(0xFFFFA726)
private val BrainBlue = Color(0xFF64B5F6)
private val BrainMuted = Color(0xFF9E9E9E)
private val BrainRed = Color(0xFFE57373)

private fun brainPf(v: Double): String = (if (v >= 0) "+" else "") + "%.2f".format(v)

/** Карточка серверного дирижёра АЦТА. Все мутации отправляются на VPS. */
@Composable
fun ActaBrainCard() {
    val brain = remember { ActaBrainManager.get() }
    val ui by brain.ui.collectAsState()
    var enabled by remember { mutableStateOf(ui.enabled) }
    var autostart by remember { mutableStateOf(true) }
    var slots by remember { mutableStateOf(ui.slots.coerceIn(1, 3)) }
    var showReset by remember { mutableStateOf(false) }
    var commandError by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val serverStatus by RemotePanel.status.collectAsState()
    val remoteBrain = serverStatus?.contours?.get("brain")?.optJSONObject("remote")

    LaunchedEffect(ui.enabled) { enabled = ui.enabled }
    LaunchedEffect(ui.slots) { slots = ui.slots.coerceIn(1, 3) }
    LaunchedEffect(remoteBrain?.optBoolean("autostart", true)) {
        autostart = remoteBrain?.optBoolean("autostart", true) ?: true
    }

    fun command(params: Map<String, String>) {
        scope.launch {
            commandError = RemotePanel.post("/api/brain", params)
                .exceptionOrNull()?.message ?: ""
        }
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
    ) {
        Column(Modifier.padding(12.dp)) {
            Text("🧭 МОЗГ АЦТА · серверный мета-контур",
                fontWeight = FontWeight.Bold, color = BrainTeal)
            Spacer(Modifier.height(2.dp))
            Text("Сканер топ-40 монет Bybit каждые 30 сек, гигиена " +
                "(спред ≤0.05%, |фандинг| ≤0.1%/8ч, ±15 мин вокруг funding-начисления — вне входа), " +
                "режим подтверждён гистерезисом, направление — ScalpSignals. " +
                "План: стоп 1.56 ATR за круглым уровнем, TP1 1.48 ATR перед ним, эдж TP1 ≥1.5× издержек; " +
                "остаток ведёт трейлинг. Мозг принимает alpha-решение на VPS, серверный движок исполняет план. " +
                "Выходы: стоп → TP1 50% → безубыток кампании → трейлинг → тайм-стоп. " +
                "Слоты 1–3, не более двух в одну сторону. Базовый риск 0.75% депозита; " +
                "серия убытков снижает риск и включает паузы. Fail-closed: ошибка данных/сети — запуска нет.",
                color = BrainMuted, style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text("Запуск на VPS", color = BrainGreen, modifier = Modifier.weight(1f))
                Switch(checked = enabled, onCheckedChange = {
                    enabled = it
                    command(mapOf("action" to "set", "enabled" to if (it) "1" else "0"))
                })
            }
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text("Режим на VPS: СИМУЛЯЦИЯ (paper)", color = BrainBlue, modifier = Modifier.weight(1f))
            }
            Text("LIVE закрыт до положительной SIM-эпохи и отдельного решения Ali.",
                color = BrainMuted, style = MaterialTheme.typography.bodySmall)
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text("Автозапуск на сервере", color = BrainGreen, modifier = Modifier.weight(1f))
                Switch(checked = autostart, onCheckedChange = {
                    autostart = it
                    command(mapOf("action" to "set", "autostart" to if (it) "1" else "0"))
                })
            }
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text("Монет одновременно (не более трёх):",
                    color = BrainTeal, modifier = Modifier.weight(1f))
                listOf(1, 2, 3).forEach { n ->
                    Text("  $n  ", color = if (slots == n) Color.White else BrainMuted,
                        fontWeight = if (slots == n) FontWeight.Bold else FontWeight.Normal,
                        modifier = Modifier.clickable {
                            slots = n
                            command(mapOf("action" to "set", "slots" to n.toString()))
                        })
                }
            }
            if (commandError.isNotBlank()) {
                Text(commandError, color = BrainRed, style = MaterialTheme.typography.bodySmall)
            }
            Spacer(Modifier.height(6.dp))
            Text("Фаза: " + ui.phase + (if (ui.phaseDetail.isNotBlank()) " — " + ui.phaseDetail else ""),
                color = BrainTeal, style = MaterialTheme.typography.bodySmall)
            if (ui.shieldOn) {
                Text("🛡 ЩИТ АКТИВЕН: окно кампаний показало провал — риск снижен, гейт эджа усилен.",
                    color = BrainOrange, style = MaterialTheme.typography.bodySmall)
            }
            if (ui.pauseLeftMs > 0) {
                Text("Пауза запусков: " + (ui.pauseLeftMs / 60000) + " мин",
                    color = BrainRed, style = MaterialTheme.typography.bodySmall)
            }
            ui.active.forEach { Text("▸ $it", color = BrainGreen, style = MaterialTheme.typography.bodySmall) }
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text("Казна: " + brainPf(ui.kazna) + " USDT [сим] · сегодня " + brainPf(ui.dayPnl) +
                    " · кампаний " + ui.cyclesTotal + " (побед " + ui.cyclesWon + ")" +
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
            if (ui.candidates.isNotEmpty()) {
                Text("Кандидаты: " + ui.candidates.joinToString(" · "),
                    color = BrainMuted, style = MaterialTheme.typography.bodySmall)
            }
            if (ui.scannerError.isNotBlank()) {
                Text("Сканер VPS: " + ui.scannerError,
                    color = BrainOrange, style = MaterialTheme.typography.bodySmall)
            }
            if (ui.scannerNote.isNotBlank()) {
                Text("Гейты сканера: " + ui.scannerNote,
                    color = BrainMuted, style = MaterialTheme.typography.bodySmall)
            }
            ui.lastEpisodes.forEach { Text("· $it", color = BrainMuted, style = MaterialTheme.typography.bodySmall) }
            if (showReset) {
                AlertDialog(
                    onDismissRequest = { showReset = false },
                    title = { Text("Обнулить результаты мозга на VPS?") },
                    text = {
                        Text("Будут обнулены только внутренняя статистика, серии, паузы и старые эпизоды " +
                            "обучения на сервере. Открытые позиции и ордера не закрываются, " +
                            "биржевой баланс не изменяется.")
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            command(mapOf("action" to "reset"))
                            showReset = false
                        }) { Text("Обнулить на сервере", color = BrainRed) }
                    },
                    dismissButton = { TextButton(onClick = { showReset = false }) { Text("Отмена") } }
                )
            }
        }
    }
}
