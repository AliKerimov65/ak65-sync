package com.cryptobot.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.cryptobot.app.remote.RemotePanel
import kotlinx.coroutines.launch

private val ServerGreen = Color(0xFF3FB950)
private val ServerBlue = Color(0xFF58A6FF)
private val ServerOrange = Color(0xFFD29922)
private val ServerRed = Color(0xFFF85149)
private val ServerMuted = Color(0xFF8B949E)

/** Б2: индикатор единственного движка — VPS; занимает место старой карточки переноса. */
@Composable
fun ServerConnectionCard() {
    val connection by RemotePanel.connection.collectAsState()
    val scope = rememberCoroutineScope()
    Card(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, (if (connection.online) ServerGreen else ServerOrange).copy(alpha = 0.45f)),
    ) {
        Column(Modifier.padding(14.dp)) {
            Row {
                Column(Modifier.weight(1f)) {
                    Text("СЕРВЕРНЫЙ ДВИЖОК · A65", color = ServerBlue, fontWeight = FontWeight.Bold)
                    Text("VPS · Bybit MAINNET · SIM · опрос 5 с", color = ServerMuted,
                        style = MaterialTheme.typography.bodySmall)
                }
                Text(if (connection.online) "● НА СВЯЗИ" else "○ НЕТ СВЯЗИ",
                    color = if (connection.online) ServerGreen else ServerRed,
                    fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall)
            }
            Spacer(Modifier.height(6.dp))
            Text(when {
                connection.connecting -> "Получение снимка сервера…"
                connection.online -> "Uptime ${connection.uptimeSec / 3600} ч ${(connection.uptimeSec % 3600) / 60} мин · " +
                    "снимок ${ageServer(System.currentTimeMillis() - connection.lastSuccessMs)} назад"
                else -> "Команды и состояние — только с сервера. Телефонный движок выключен."
            }, color = ServerMuted, style = MaterialTheme.typography.bodySmall)
            if (connection.error.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(connection.error, color = ServerRed, style = MaterialTheme.typography.bodySmall)
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)) {
                Button(onClick = { scope.launch { RemotePanel.refreshNow() } }, enabled = !connection.connecting) {
                    Text("Обновить")
                }
                OutlinedButton(onClick = { RemotePanel.setPolling(!connection.polling) }) {
                    Text(if (connection.polling) "Пауза опроса" else "Возобновить")
                }
            }
        }
    }
}

private fun ageServer(ms: Long): String = when {
    ms < 0 -> "—"
    ms < 60_000 -> "${ms / 1000} с"
    else -> "${ms / 60_000} мин"
}
