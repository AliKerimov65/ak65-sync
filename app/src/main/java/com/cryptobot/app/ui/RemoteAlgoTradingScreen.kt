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
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
    "b2" -> "Б2 · VWAP/EMA Pullback"
    "b3" -> "Б3 · AEGIS Scalper"
    else -> "Б4 · Лимитник"
}
private fun rcChip(id: String): String = when (id) {
    "b1" -> "Б1 · Pump/Dump"
    "b2" -> "Б2 · VWAP/EMA Pullback"
    "b3" -> "Б3 · AEGIS Scalper"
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
        if (id == "b2") B2VwapEmaControls(c)
        if (id == "b3") B3AegisControls(c)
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


private fun rcPrice(v: Double): String {
    val a = kotlin.math.abs(v)
    val digits = when { a >= 100.0 -> 2; a >= 1.0 -> 4; a >= 0.01 -> 6; else -> 8 }
    return String.format(java.util.Locale.US, "%.${digits}f", v)
}

private fun rcInput(v: Double): String =
    if (v == 0.0) "0" else String.format(java.util.Locale.US, "%.2f", v)

private fun rcDuration(seconds: Long): String =
    String.format(java.util.Locale.US, "%02d:%02d", (seconds / 60).coerceAtLeast(0), (seconds % 60).coerceAtLeast(0))

/** Ручные параметры Б2 хранятся и применяются только на VPS; открытый qty задним числом не меняется. */
@Composable
private fun B2VwapEmaControls(c: JSONObject) {
    val scope = rememberCoroutineScope()
    var slots by remember { mutableStateOf(c.optInt("maxOpen", 4).coerceIn(1, 4)) }
    var equity by remember { mutableStateOf(rcInput(c.optDouble("equityManual", 1000.0))) }
    var margin by remember { mutableStateOf(rcInput(c.optDouble("marginPerTrade", 0.0))) }
    var message by remember { mutableStateOf("") }
    var messageError by remember { mutableStateOf(false) }
    var closingId by remember { mutableStateOf("") }
    androidx.compose.runtime.LaunchedEffect(c.optInt("maxOpen", 4)) {
        slots = c.optInt("maxOpen", 4).coerceIn(1, 4)
    }
    androidx.compose.runtime.LaunchedEffect(c.optDouble("equityManual", 1000.0)) {
        equity = rcInput(c.optDouble("equityManual", 1000.0))
    }
    androidx.compose.runtime.LaunchedEffect(c.optDouble("marginPerTrade", 0.0)) {
        margin = rcInput(c.optDouble("marginPerTrade", 0.0))
    }

    Spacer(Modifier.height(8.dp))
    Text(c.optString("strategy", "VWAP/EMA21 pullback · закрытые 1m"), color = RcBlue,
        fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall)
    Text(c.optString("scanText", "Сканер ожидает первый проход"), color = RcMuted,
        style = MaterialTheme.typography.labelSmall)
    Text("Эквити сейчас: ${rcFmt(c.optDouble("equityCurrent"))} USDT · риск 0,5% · расчётное плечо 5×",
        color = RcMuted, style = MaterialTheme.typography.bodySmall)
    Text("Номинал новой позиции ограничен риском, 2× эквити и маржей ×5. Открытая позиция после сохранения не пересчитывается.",
        color = RcMuted, style = MaterialTheme.typography.labelSmall)
    if (c.optBoolean("dailyHalt")) Text("Дневной стоп 3% активен: новые входы закрыты, MANAGE продолжается.",
        color = RcRed, style = MaterialTheme.typography.bodySmall)
    val pauseLeft = c.optLong("pauseUntil") - System.currentTimeMillis()
    if (pauseLeft > 0L) Text("Пауза входов: ещё ${(pauseLeft + 59_999L) / 60_000L} мин",
        color = RcOrange, style = MaterialTheme.typography.bodySmall)

    Spacer(Modifier.height(6.dp))
    Text("Слоты контура · ${c.optInt("freeSlots")} свободно из $slots", color = RcMuted,
        style = MaterialTheme.typography.labelSmall)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        (1..4).forEach { n ->
            FilterChip(selected = slots == n, onClick = { slots = n },
                modifier = Modifier.weight(1f), label = { Text("$n") })
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(value = equity, onValueChange = { equity = it.filter { ch -> ch.isDigit() || ch == '.' || ch == ',' } },
            modifier = Modifier.weight(1f), singleLine = true,
            label = { Text("SIM-эквити, USDT") })
        OutlinedTextField(value = margin, onValueChange = { margin = it.filter { ch -> ch.isDigit() || ch == '.' || ch == ',' } },
            modifier = Modifier.weight(1f), singleLine = true,
            label = { Text("Маржа/позиция") })
    }
    Text("Маржа 0 = без отдельного margin-cap. Это не плечо и не умножение прибыли.",
        color = RcMuted, style = MaterialTheme.typography.labelSmall)
    Button(onClick = {
        val eq = equity.replace(',', '.').toDoubleOrNull()
        val mg = margin.replace(',', '.').toDoubleOrNull()
        when {
            eq == null || !eq.isFinite() || eq <= 0.0 -> {
                message = "Эквити должен быть больше нуля"; messageError = true
            }
            mg == null || !mg.isFinite() || mg < 0.0 -> {
                message = "Маржа должна быть нулём или положительным числом"; messageError = true
            }
            else -> scope.launch {
                val result = RemotePanel.post("/api/b2", mapOf(
                    "action" to "set", "equity" to eq.toString(),
                    "margin" to mg.toString(), "slots" to slots.toString()))
                messageError = result.isFailure
                message = if (result.isFailure) result.exceptionOrNull()?.message ?: "Ошибка сохранения"
                else "Эквити, маржа и $slots слот(а) сохранены на VPS"
            }
        }
    }, modifier = Modifier.fillMaxWidth()) { Text("Сохранить настройки Б2 на VPS") }
    if (message.isNotBlank()) Text(message, color = if (messageError) RcRed else RcGreen,
        style = MaterialTheme.typography.labelSmall)

    Spacer(Modifier.height(8.dp))
    Text("Открытые монеты · ${c.optJSONArray("openList")?.length() ?: 0}", color = RcBlue,
        fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall)
    val open = c.optJSONArray("openList")
    if (open == null || open.length() == 0) {
        Text("Открытых монет нет. MANAGE продолжает работу независимо от поиска новых сигналов.",
            color = RcMuted, style = MaterialTheme.typography.labelSmall)
    } else {
        for (i in 0 until open.length()) {
            val o = open.optJSONObject(i) ?: continue
            val id = o.optString("id")
            val side = o.optString("side")
            val net = o.optDouble("net")
            Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(o.optString("symbol"), modifier = Modifier.weight(1f),
                            fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleSmall)
                        Text(side, color = if (side == "LONG") RcGreen else RcRed,
                            fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall)
                    }
                    Text("Нетто с учётом оценки выхода: ${rcSigned(net)} USDT",
                        color = rcColor(net), fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.bodySmall)
                    Row {
                        Text("Вход ${rcPrice(o.optDouble("entry"))}", modifier = Modifier.weight(1f),
                            color = RcMuted, style = MaterialTheme.typography.labelSmall)
                        Text("Сейчас ${rcPrice(o.optDouble("price"))}",
                            color = RcMuted, style = MaterialTheme.typography.labelSmall)
                    }
                    Row {
                        Text("SL ${rcPrice(o.optDouble("sl"))}", modifier = Modifier.weight(1f),
                            color = RcRed, style = MaterialTheme.typography.labelSmall)
                        Text("TP ${rcPrice(o.optDouble("tp"))}",
                            color = RcGreen, style = MaterialTheme.typography.labelSmall)
                    }
                    Text("Qty ${rcPrice(o.optDouble("qty"))} · номинал ${rcFmt(o.optDouble("notional"))} USDT · маржа ${rcFmt(o.optDouble("margin"))} USDT",
                        color = RcMuted, style = MaterialTheme.typography.labelSmall)
                    Text("MFE ${rcFmt(o.optDouble("mfeR"))}R · MAE ${rcFmt(o.optDouble("maeR"))}R · " +
                        "time-stop через ${rcDuration(o.optLong("timeLeftSec"))} · цена ${o.optLong("priceAgeSec")} с назад",
                        color = RcMuted, style = MaterialTheme.typography.labelSmall)
                    Button(onClick = {
                        scope.launch {
                            closingId = id
                            val result = RemotePanel.post("/api/b2", mapOf("action" to "close", "id" to id))
                            messageError = result.isFailure
                            message = if (result.isFailure) result.exceptionOrNull()?.message ?: "Ошибка закрытия"
                            else "${o.optString("symbol")}: команда закрытия выполнена на VPS"
                            closingId = ""
                        }
                    }, enabled = closingId.isBlank(), modifier = Modifier.fillMaxWidth()) {
                        Text(if (closingId == id) "Закрытие на VPS…" else "Закрыть монету на VPS")
                    }
                }
            }
        }
    }
}


/** Б3 AEGIS: настройки хранятся на VPS; открытый qty и фактическое плечо задним числом не меняются. */
@Composable
private fun B3AegisControls(c: JSONObject) {
    val scope = rememberCoroutineScope()
    var slots by remember { mutableStateOf(c.optInt("maxOpen", 2).coerceIn(1, 2)) }
    var equity by remember { mutableStateOf(rcInput(c.optDouble("equityManual", 10000.0))) }
    var risk by remember { mutableStateOf(rcInput(c.optDouble("riskPct", 0.3))) }
    var leverage by remember { mutableStateOf(rcInput(c.optDouble("maxLeverage", 4.0))) }
    var dailyLoss by remember { mutableStateOf(c.optDouble("dailyLossPct", 1.5)) }
    var message by remember { mutableStateOf("") }
    var messageError by remember { mutableStateOf(false) }
    var closingId by remember { mutableStateOf("") }
    androidx.compose.runtime.LaunchedEffect(c.optInt("maxOpen", 2)) { slots = c.optInt("maxOpen", 2).coerceIn(1, 2) }
    androidx.compose.runtime.LaunchedEffect(c.optDouble("equityManual", 10000.0)) { equity = rcInput(c.optDouble("equityManual", 10000.0)) }
    androidx.compose.runtime.LaunchedEffect(c.optDouble("riskPct", 0.3)) { risk = rcInput(c.optDouble("riskPct", 0.3)) }
    androidx.compose.runtime.LaunchedEffect(c.optDouble("maxLeverage", 4.0)) { leverage = rcInput(c.optDouble("maxLeverage", 4.0)) }
    androidx.compose.runtime.LaunchedEffect(c.optDouble("dailyLossPct", 1.5)) { dailyLoss = c.optDouble("dailyLossPct", 1.5) }

    Spacer(Modifier.height(8.dp))
    Text(c.optString("strategy", "AEGIS · sweep + EMA pullback"), color = RcBlue,
        fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall)
    Text(c.optString("scanText", "Сканер ожидает первый проход"), color = RcMuted,
        style = MaterialTheme.typography.labelSmall)
    Text("Эквити сейчас: ${rcFmt(c.optDouble("equityCurrent"))} USDT · день ${rcSigned(c.optDouble("todayNet"))} USDT · " +
        "лимит ${rcFmt(c.optDouble("dailyLossLimit"))} USDT", color = RcMuted,
        style = MaterialTheme.typography.bodySmall)
    Text("Вход по ask/bid с taker-моделью · полный TP 1,4R · cooldown после стопа 8 минут. " +
        "Плечо ограничивает номинал, но не умножает прибыль при неизменном qty.",
        color = RcMuted, style = MaterialTheme.typography.labelSmall)
    if (c.optBoolean("dailyHalt")) Text("Дневной стоп активен: новые входы закрыты, MANAGE продолжается.",
        color = RcRed, style = MaterialTheme.typography.bodySmall)

    Text("Слоты · ${c.optInt("freeSlots")} свободно из $slots", color = RcMuted,
        style = MaterialTheme.typography.labelSmall)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        (1..2).forEach { n -> FilterChip(selected = slots == n, onClick = { slots = n },
            modifier = Modifier.weight(1f), label = { Text("$n") }) }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(value = equity, onValueChange = { equity = it.filter { ch -> ch.isDigit() || ch == '.' || ch == ',' } },
            modifier = Modifier.weight(1f), singleLine = true, label = { Text("SIM-эквити, USDT") })
        OutlinedTextField(value = risk, onValueChange = { risk = it.filter { ch -> ch.isDigit() || ch == '.' || ch == ',' } },
            modifier = Modifier.weight(1f), singleLine = true, label = { Text("Риск, %") })
    }
    OutlinedTextField(value = leverage, onValueChange = { leverage = it.filter { ch -> ch.isDigit() || ch == '.' || ch == ',' } },
        modifier = Modifier.fillMaxWidth(), singleLine = true,
        label = { Text("Потолок плеча, × (лимит Bybit проверяется)") })
    Text("Дневной стоп", color = RcMuted, style = MaterialTheme.typography.labelSmall)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        listOf(1.0 to "−1%", 1.5 to "−1,5%", 2.0 to "−2%").forEach { (value, label) ->
            FilterChip(selected = kotlin.math.abs(dailyLoss - value) < 0.01, onClick = { dailyLoss = value },
                modifier = Modifier.weight(1f), label = { Text(label) })
        }
    }
    Button(onClick = {
        val eq = equity.replace(',', '.').toDoubleOrNull()
        val rp = risk.replace(',', '.').toDoubleOrNull()
        val lev = leverage.replace(',', '.').toDoubleOrNull()
        when {
            eq == null || !eq.isFinite() || eq <= 0.0 -> { message = "Эквити должен быть больше нуля"; messageError = true }
            rp == null || !rp.isFinite() || rp < 0.15 || rp > 0.8 -> { message = "Риск должен быть 0,15–0,80%"; messageError = true }
            lev == null || !lev.isFinite() || lev < 1.0 || lev > 100.0 -> { message = "Плечо должно быть 1–100×"; messageError = true }
            else -> scope.launch {
                val result = RemotePanel.post("/api/b3", mapOf("action" to "set", "equity" to eq.toString(),
                    "risk" to rp.toString(), "leverage" to lev.toString(),
                    "dailyLoss" to dailyLoss.toString(), "slots" to slots.toString()))
                messageError = result.isFailure
                message = if (result.isFailure) result.exceptionOrNull()?.message ?: "Ошибка сохранения"
                else "Настройки AEGIS сохранены на VPS"
            }
        }
    }, modifier = Modifier.fillMaxWidth()) { Text("Сохранить настройки Б3 на VPS") }
    if (message.isNotBlank()) Text(message, color = if (messageError) RcRed else RcGreen,
        style = MaterialTheme.typography.labelSmall)

    Spacer(Modifier.height(8.dp))
    Text("Открытые монеты · ${c.optJSONArray("openList")?.length() ?: 0}", color = RcBlue,
        fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall)
    val open = c.optJSONArray("openList")
    if (open == null || open.length() == 0) {
        Text("Открытых монет нет. Фильтр не создаёт сделку без закрытого sweep/pullback.",
            color = RcMuted, style = MaterialTheme.typography.labelSmall)
    } else {
        for (i in 0 until open.length()) {
            val o = open.optJSONObject(i) ?: continue
            val id = o.optString("id"); val side = o.optString("side"); val net = o.optDouble("net")
            Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(o.optString("symbol"), modifier = Modifier.weight(1f),
                            fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleSmall)
                        Text("$side · ${o.optString("setup")}", color = if (side == "LONG") RcGreen else RcRed,
                            fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall)
                    }
                    Text("Нетто с оценкой выхода: ${rcSigned(net)} USDT", color = rcColor(net),
                        fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall)
                    Row {
                        Text("Вход ${rcPrice(o.optDouble("entry"))}", modifier = Modifier.weight(1f),
                            color = RcMuted, style = MaterialTheme.typography.labelSmall)
                        Text("Сейчас ${rcPrice(o.optDouble("price"))}", color = RcMuted,
                            style = MaterialTheme.typography.labelSmall)
                    }
                    Row {
                        Text("SL ${rcPrice(o.optDouble("sl"))}", modifier = Modifier.weight(1f),
                            color = RcRed, style = MaterialTheme.typography.labelSmall)
                        Text("TP ${rcPrice(o.optDouble("tp"))}", color = RcGreen,
                            style = MaterialTheme.typography.labelSmall)
                    }
                    Text("Qty ${rcPrice(o.optDouble("qty"))} · номинал ${rcFmt(o.optDouble("notional"))} USDT · " +
                        "маржа ${rcFmt(o.optDouble("margin"))} USDT · плечо ${rcFmt(o.optDouble("leverage"))}×",
                        color = RcMuted, style = MaterialTheme.typography.labelSmall)
                    Text("MFE ${rcFmt(o.optDouble("mfeR"))}R · MAE ${rcFmt(o.optDouble("maeR"))}R · " +
                        "шум ${o.optInt("score")} · time-stop ${rcDuration(o.optLong("timeLeftSec"))} · " +
                        "цена ${o.optLong("priceAgeSec")} с назад", color = RcMuted,
                        style = MaterialTheme.typography.labelSmall)
                    Button(onClick = {
                        scope.launch {
                            closingId = id
                            val result = RemotePanel.post("/api/b3", mapOf("action" to "close", "id" to id))
                            messageError = result.isFailure
                            message = if (result.isFailure) result.exceptionOrNull()?.message ?: "Ошибка закрытия"
                            else "${o.optString("symbol")}: команда закрытия выполнена на VPS"
                            closingId = ""
                        }
                    }, enabled = closingId.isBlank(), modifier = Modifier.fillMaxWidth()) {
                        Text(if (closingId == id) "Закрытие на VPS…" else "Закрыть монету на VPS")
                    }
                }
            }
        }
    }
}
