package com.cryptobot.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.cryptobot.app.engine.Ihg3ScanStatus
import com.cryptobot.app.engine.Ihg3Scanner
import com.cryptobot.app.remote.RemotePanel
import kotlinx.coroutines.launch

private val ScanGreen = Color(0xFF3FB950)
private val ScanRed = Color(0xFFF85149)
private val ScanOrange = Color(0xFFD29922)
private val ScanBlue = Color(0xFF58A6FF)
private val ScanMuted = Color(0xFF8B949E)

@Composable
fun IhgTaskScannerCard(openKey: String?, onToggle: (String?) -> Unit) {
    val context = LocalContext.current
    val scanner = remember { Ihg3Scanner.get() }
    val status by scanner.status.collectAsState()
    val expanded = openKey == "ihg-task-scanner"
    val errors = status.tasks.count { it.lastError.isNotBlank() }
    Card(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, ScanBlue.copy(alpha = 0.24f))) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().clickable { onToggle(if (expanded) null else "ihg-task-scanner") }) {
                Text("Сканер IHG-3 · серверные задания", color = ScanBlue, fontWeight = FontWeight.Bold)
                Spacer(Modifier.weight(1f)); Text(if (expanded) "▾" else "▸", color = ScanBlue)
            }
            Text(if (status.trafficZero) "T4 · заданий нет · сетевой трафик 0"
                else "заданий ${status.tasks.size} · запросов ${status.totalRequests}" +
                    if (errors > 0) " · ошибок $errors" else "",
                color = if (errors > 0) ScanRed else ScanMuted, style = MaterialTheme.typography.bodySmall)
            if (!expanded) return@Column
            Spacer(Modifier.height(8.dp))
            Text("Задание рождается только ручным стартом на VPS. CVD/OI/12ч не собираются. " +
                "При остановке сервер удаляет задание; после перезапуска сервиса восстанавливается только живой риск. " +
                "Цена, состав задания и кнопка серверного обновления находятся в окне соответствующей монеты.",
                color = ScanMuted, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
fun IhgCoinScannerPanel(botId: String) {
    val context = LocalContext.current
    val scanner = remember { Ihg3Scanner.get() }
    val status by scanner.status.collectAsState()
    val task = status.tasks.firstOrNull { it.task.botId == botId }
    if (task == null) {
        Surface(color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.28f),
            shape = MaterialTheme.shapes.medium) {
            Text("T4 · задание отсутствует · трафик по монете 0. После ручного СТАРТА здесь появятся цена и состав задания.",
                modifier = Modifier.padding(10.dp), color = ScanMuted,
                style = MaterialTheme.typography.bodySmall)
        }
    } else {
        Ihg3ScanRow(scanner, task)
    }
}

@Composable
private fun Ihg3ScanRow(scanner: Ihg3Scanner, task: Ihg3ScanStatus) {
    val snapshot by scanner.snapshotFlow(task.task.botId).collectAsState()
    val scope = rememberCoroutineScope()
    var refresh by remember { mutableStateOf(false) }
    Surface(color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.28f),
        shape = MaterialTheme.shapes.medium,
        border = BorderStroke(1.dp, if (task.lastError.isBlank()) ScanBlue.copy(alpha = 0.22f) else ScanRed)) {
        Column(Modifier.padding(10.dp)) {
            Row { Text(task.task.symbol, fontWeight = FontWeight.Bold); Spacer(Modifier.weight(1f))
                Text(task.task.phase.name, color = ScanGreen, fontWeight = FontWeight.Bold) }
            Text(task.task.description, color = ScanMuted, style = MaterialTheme.typography.labelSmall)
            Text(if (snapshot == null) "первый снимок ожидается" else
                "${scanPrice(snapshot!!.price)} · возраст ${scanAge(System.currentTimeMillis() - snapshot!!.priceAtMs)} · funding ${"%+.3f".format(snapshot!!.fundingRate8h * 100)}%/8ч",
                color = if (snapshot == null) ScanOrange else ScanGreen,
                fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
            Text("бары 1м/15м/1ч/4ч: ${snapshot?.candles1m?.size ?: 0}/${snapshot?.candles15m?.size ?: 0}/" +
                "${snapshot?.candles1h?.size ?: 0}/${snapshot?.candles4h?.size ?: 0} · запросов ${task.requests}",
                color = ScanMuted, style = MaterialTheme.typography.labelSmall)
            if (task.lastError.isNotBlank()) Text(task.lastError, color = ScanRed, style = MaterialTheme.typography.bodySmall)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                OutlinedButton(enabled = !refresh && !task.inFlight, onClick = { scope.launch {
                    refresh = true
                    try {
                        RemotePanel.post("/api/ihg", mapOf("action" to "refresh", "id" to task.task.botId))
                    } finally { refresh = false }
                } }) { Text(if (refresh || task.inFlight) "Обновление…" else "Обновить монету") }
            }
        }
    }
}

private fun scanAge(ageMs: Long): String = when {
    ageMs < 0 -> "—"; ageMs < 60_000 -> "${ageMs / 1000}с"; else -> "${ageMs / 60_000}м"
}
private fun scanPrice(v: Double): String = when {
    v <= 0 -> "—"; v >= 1000 -> "%.1f".format(v); v >= 1 -> "%.4f".format(v); else -> "%.8f".format(v)
}
