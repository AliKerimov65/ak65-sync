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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.cryptobot.app.remote.RemotePanel
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

private val RcGreen = Color(0xFF3FB950)
private val RcRed = Color(0xFFF85149)
private val RcOrange = Color(0xFFD29922)
private val RcBlue = Color(0xFF58A6FF)
private val RcMuted = Color(0xFF8B949E)

private fun rcFmt(v: Double): String = String.format(java.util.Locale.US, "%.2f", v)
private fun rcSigned(v: Double): String = (if (v >= 0) "+" else "") + rcFmt(v)
private fun rcColor(v: Double): Color = if (v >= 0) RcGreen else RcRed
private fun rcLabel(id: String): String = when (id) {
    "b1" -> "Б1 · Pump/Dump Reversal"
    "b2" -> "Б2 · Фейд выноса"
    "b3" -> "Б3 · Свип-снайпер"
    else -> "Б4 · Лимитник"
}
private fun rcChip(id: String): String = when (id) {
    "b1" -> "Б1 · Pump/Dump"
    "b2" -> "Б2 · Фейд выноса"
    "b3" -> "Б3 · Свип-снайпер"
    else -> "Б4 · Лимитник"
}
private fun rcStrings(a: JSONArray?): List<String> {
    if (a == null) return emptyList()
    return (0 until a.length()).map { a.optString(it) }
}

/** Б2: тот же порядок разделов AlgoTrading, но данные и рубильники принадлежат VPS. */
@Composable
fun RemoteAlgoTradingScreen() {
    val status by RemotePanel.status.collectAsState()
    val connection by RemotePanel.connection.collectAsState()
    val scope = rememberCoroutineScope()
    var openBlock by remember { mutableStateOf("b1") }
    val caps = listOf("b1", "b2", "b3", "b4")
    val contours = status?.contours ?: emptyMap()
    val rows = caps.map { contours[it] ?: JSONObject() }
    val dayNet = rows.sumOf { it.optDouble("todayNet") }
    val dayClosed = rows.sumOf { it.optInt("closedToday") }
    val openNow = rows.sumOf { it.optInt("positions") }
    val totalNet = rows.sumOf { it.optJSONObject("cum")?.optDouble("net") ?: 0.0 }
    val totalClosed = rows.sumOf { it.optJSONObject("cum")?.optInt("closed") ?: 0 }
    val totalWins = rows.sumOf { it.optJSONObject("cum")?.optInt("wins") ?: 0 }
    val grossWin = rows.sumOf { it.optJSONObject("cum")?.optDouble("grossWin") ?: 0.0 }
    val grossLoss = rows.sumOf { it.optJSONObject("cum")?.optDouble("grossLoss") ?: 0.0 }
    val pf = if (grossLoss < 0) grossWin / -grossLoss else if (grossWin > 0) Double.POSITIVE_INFINITY else null

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 8.dp)) {
        CardBlock("📈 Результативность (PRO)") {
            Text(if (connection.online) "● Серверный контур на связи · Bybit MAINNET · SIM"
                else "○ Нет связи с сервером — показан последний снимок",
                color = if (connection.online) RcGreen else RcOrange,
                style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(4.dp))
            Row {
                Text("СЕГОДНЯ (UTC): ${rcSigned(dayNet)} USDT", color = rcColor(dayNet),
                    fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.weight(1f))
                Text("закрыто $dayClosed", color = RcMuted, style = MaterialTheme.typography.bodySmall)
            }
            Row {
                Text("ВСЕГО: ${rcSigned(totalNet)} USDT", color = rcColor(totalNet),
                    fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.weight(1f))
                Text("PF " + (pf?.let { if (it.isInfinite()) "∞" else rcFmt(it) } ?: "—"),
                    color = if (pf == null) RcMuted else if (pf < 1.0) RcRed else if (pf < 1.3) RcOrange else RcGreen,
                    style = MaterialTheme.typography.bodySmall)
            }
            Text("Закрыто $totalClosed" + (if (totalClosed > 0)
                " · WR ${"%.0f".format(totalWins * 100.0 / totalClosed)} · матожидание ${rcSigned(totalNet / totalClosed)} USDT"
                else " · сделок пока нет"), color = RcMuted, style = MaterialTheme.typography.bodySmall)
            Text("В работе: $openNow позиций · все открытые риски остаются на VPS",
                color = RcBlue, style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(6.dp))
            caps.forEachIndexed { index, id ->
                val c = rows[index]
                val cum = c.optJSONObject("cum") ?: JSONObject()
                Row {
                    Text(rcLabel(id), Modifier.weight(1f), color = RcMuted,
                        style = MaterialTheme.typography.bodySmall)
                    Text("${rcSigned(cum.optDouble("net"))} USDT", color = rcColor(cum.optDouble("net")),
                        fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall)
                }
                Text("сегодня ${rcSigned(c.optDouble("todayNet"))} · закрыто всего ${cum.optInt("closed")}" +
                    " · в работе ${c.optInt("positions")}", color = RcMuted,
                    style = MaterialTheme.typography.bodySmall)
            }
        }

        AccordionCardBlock("🧩 Блоки стратегий · серверные капсулы", expandedInit = true) {
            Text("Каждый блок — автономная серверная капсула. Кнопка открывает её состояние, " +
                "рубильник и журнал; телефон не создаёт параллельный контур.",
                color = RcMuted, style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(4.dp))
            Row(Modifier.fillMaxWidth()) {
                caps.forEachIndexed { i, id ->
                    if (i > 0) Spacer(Modifier.width(6.dp))
                    FilterChip(selected = openBlock == id, onClick = { openBlock = id },
                        modifier = Modifier.weight(1f),
                        label = { Text(rcChip(id), style = MaterialTheme.typography.bodySmall,
                            textAlign = TextAlign.Center, maxLines = 2, modifier = Modifier.fillMaxWidth()) })
                }
            }
        }

        RemoteCapsuleSection(contours[openBlock] ?: JSONObject(), openBlock) { id, enabled ->
            scope.launch { RemotePanel.post("/api/toggle", mapOf("id" to id, "v" to if (enabled) "1" else "0")) }
        }

        Text("Все блоки в симуляции: серверный LIVE-рубильник закрыт до положительной SIM-эпохи",
            color = RcBlue, style = MaterialTheme.typography.bodySmall)
        AccordionCardBlock("🧭 Аудит серверного контура") {
            Text("Источник анализа — серверные журналы и накопители. Никакие телефонные " +
                "архивные ордера не подмешиваются в этот экран.", color = RcMuted,
                style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun RemoteCapsuleSection(c: JSONObject, id: String, onToggle: (String, Boolean) -> Unit) {
    var enabled by remember(id) { mutableStateOf(c.optBoolean("enabled")) }
    var error by remember(id) { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    androidx.compose.runtime.LaunchedEffect(c.optBoolean("enabled"), id) { enabled = c.optBoolean("enabled") }
    CardBlock(rcLabel(id) + " · серверная капсула") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(if (enabled) "Контур включён" else "Контур остановлен",
                    color = if (enabled) RcGreen else RcMuted, fontWeight = FontWeight.Bold,
                    style = MaterialTheme.typography.bodySmall)
                Text("SIM · решения и исполнение только на VPS", color = RcMuted,
                    style = MaterialTheme.typography.labelSmall)
            }
            Switch(checked = enabled, onCheckedChange = { value ->
                enabled = value
                scope.launch {
                    val result = RemotePanel.post("/api/toggle", mapOf("id" to id, "v" to if (value) "1" else "0"))
                    error = result.exceptionOrNull()?.message ?: ""
                    if (result.isFailure) enabled = !value
                }
            })
        }
        if (error.isNotBlank()) Text(error, color = RcRed, style = MaterialTheme.typography.bodySmall)
        Spacer(Modifier.height(6.dp))
        Text("Сегодня: ${rcSigned(c.optDouble("todayNet"))} USDT · закрыто ${c.optInt("closedToday")}" +
            " · открыто ${c.optInt("positions")}", color = rcColor(c.optDouble("todayNet")),
            style = MaterialTheme.typography.bodySmall)
        val cum = c.optJSONObject("cum") ?: JSONObject()
        Text("Всего: ${rcSigned(cum.optDouble("net"))} USDT · закрыто ${cum.optInt("closed")}" +
            " · побед ${cum.optInt("wins")} · TP1/TP2/TP3 ${cum.optInt("tp1")}/${cum.optInt("tp2")}/${cum.optInt("tp3")}",
            color = RcMuted, style = MaterialTheme.typography.bodySmall)
        if (id == "b1") B1PumpDumpControls(c)
        Spacer(Modifier.height(8.dp))
        Text("📒 Журнал капсулы", color = RcBlue, fontWeight = FontWeight.Bold,
            style = MaterialTheme.typography.bodySmall)
        val journal = rcStrings(c.optJSONArray("journal")).takeLast(60).asReversed()
        if (journal.isEmpty()) Text("Пока пусто — записи появятся с первым проходом капсулы.",
            color = RcMuted, style = MaterialTheme.typography.bodySmall)
        journal.forEach { line ->
            Text(line, fontFamily = FontFamily.Monospace,
                color = when {
                    "СТОП" in line || "СНЯТИЕ" in line || "ОШИБКА" in line || "❌" in line -> RcRed
                    "TP" in line || "ТРАЛ" in line || "✅" in line -> RcGreen
                    "ВХОД" in line || "ЗАЯВКА" in line || "ENTRY" in line -> RcBlue
                    else -> RcMuted
                }, style = MaterialTheme.typography.labelSmall)
        }
    }
}


@Composable
private fun B1PumpDumpControls(c: JSONObject) {
    val scope = rememberCoroutineScope()
    var slots by remember { mutableStateOf(c.optInt("maxOpen", 3).coerceIn(1, 5)) }
    var risk by remember { mutableStateOf(c.optDouble("riskPct", 0.5)) }
    var message by remember { mutableStateOf("") }
    androidx.compose.runtime.LaunchedEffect(c.optInt("maxOpen", 3)) {
        slots = c.optInt("maxOpen", 3).coerceIn(1, 5)
    }
    androidx.compose.runtime.LaunchedEffect(c.optDouble("riskPct", 0.5)) {
        risk = c.optDouble("riskPct", 0.5)
    }
    fun save() {
        scope.launch {
            val result = RemotePanel.post("/api/b1", mapOf(
                "action" to "set", "slots" to slots.toString(), "risk" to risk.toString()))
            message = if (result.isFailure) result.exceptionOrNull()?.message ?: "Ошибка сохранения" else "Настройки сохранены на VPS"
        }
    }
    Spacer(Modifier.height(8.dp))
    Text(c.optString("scanText", "Сканер ожидает проход"), color = RcBlue,
        style = MaterialTheme.typography.bodySmall)
    Text("Свободно слотов: ${c.optInt("freeSlots")} из $slots", color = RcMuted,
        style = MaterialTheme.typography.bodySmall)
    Spacer(Modifier.height(4.dp))
    Text("Слоты 1–5", color = RcMuted, style = MaterialTheme.typography.labelSmall)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        (1..5).forEach { n ->
            FilterChip(selected = slots == n, onClick = { slots = n; save() },
                modifier = Modifier.weight(1f), label = { Text("$n") })
        }
    }
    Text("Риск на позицию", color = RcMuted, style = MaterialTheme.typography.labelSmall)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        listOf(0.25, 0.5, 1.0).forEach { value ->
            FilterChip(selected = kotlin.math.abs(risk - value) < 0.001,
                onClick = { risk = value; save() }, modifier = Modifier.weight(1f),
                label = { Text("${if (value == 0.25) "0,25" else if (value == 0.5) "0,5" else "1"}%") })
        }
        TextButton(onClick = {
            scope.launch {
                val result = RemotePanel.post("/api/b1", mapOf("action" to "scan"))
                message = if (result.isFailure) result.exceptionOrNull()?.message ?: "Ошибка запуска" else "Сканирование запрошено"
            }
        }, modifier = Modifier.weight(1.5f)) { Text("Скан сейчас") }
    }
    if (message.isNotBlank()) Text(message, color = RcMuted, style = MaterialTheme.typography.labelSmall)
    val open = c.optJSONArray("openList")
    if (open != null && open.length() > 0) {
        Spacer(Modifier.height(6.dp))
        Text("Открытые кампании", color = RcBlue, fontWeight = FontWeight.Bold,
            style = MaterialTheme.typography.bodySmall)
        for (i in 0 until open.length()) {
            val o = open.optJSONObject(i) ?: continue
            Text("${o.optString("symbol")} · ${o.optString("side")} · ${rcSigned(o.optDouble("r"))}R · " +
                "SL ${rcFmt(o.optDouble("stop"))}" + if (o.optBoolean("trail")) " · TRAIL" else "",
                color = RcMuted, style = MaterialTheme.typography.labelSmall)
        }
    }
    val candidates = c.optJSONArray("candidateList")
    Spacer(Modifier.height(6.dp))
    Text("PUMP / DUMP · кандидаты и наблюдение", color = RcBlue, fontWeight = FontWeight.Bold,
        style = MaterialTheme.typography.bodySmall)
    if (candidates == null || candidates.length() == 0) {
        Text("Аномалий пока нет. Пустой часовой проход — штатный результат, искусственные сделки не создаются.",
            color = RcMuted, style = MaterialTheme.typography.labelSmall)
    } else {
        for (i in 0 until candidates.length()) {
            val o = candidates.optJSONObject(i) ?: continue
            Text("${o.optString("symbol")} · ${o.optString("type")} · " +
                "${rcSigned(o.optDouble("movePct"))}% · ${rcFmt(o.optDouble("volRatio"))}× · RSI ${rcFmt(o.optDouble("rsi"))}",
                color = if (o.optBoolean("strong")) RcOrange else RcMuted,
                style = MaterialTheme.typography.labelSmall)
            Text("${o.optString("stage")} · ${o.optString("reason")}", color = RcMuted,
                style = MaterialTheme.typography.labelSmall)
        }
    }
}
