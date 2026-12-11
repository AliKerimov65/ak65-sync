package com.cryptobot.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.cryptobot.app.engine.IhgScanMode
import com.cryptobot.app.engine.IhgTaskScanner
import kotlinx.coroutines.launch

private val ScanGreen = Color(0xFF3FB950)
private val ScanRed = Color(0xFFF85149)
private val ScanOrange = Color(0xFFD29922)
private val ScanBlue = Color(0xFF58A6FF)
private val ScanMuted = Color(0xFF8B949E)

/** Новая карточка отдельного сканера IHG: только задания мозга, без рыночного
 *  ScannerLoop, глобального периода и глобальных таймфреймов. */
@Composable
fun IhgTaskScannerCard(openKey: String?, onToggle: (String?) -> Unit) {
    val context = LocalContext.current
    val scanner = remember { IhgTaskScanner.get(context) }
    val status by scanner.status.collectAsState()
    val expanded = openKey == "ihg-task-scanner"
    val active = status.tasks.count { it.spec.mode != IhgScanMode.PROTECT }
    val errors = status.tasks.count { it.lastError.isNotBlank() }
    val summary = if (status.tasks.isEmpty()) "заданий нет"
    else "заданий: ${status.tasks.size} · активных: $active" +
        (if (errors > 0) " · ошибок: $errors" else "")

    LaunchedEffect(Unit) { scanner.ensureRunning() }
    Card(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, ScanBlue.copy(alpha = 0.24f)),
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().clickable {
                    onToggle(if (expanded) null else "ihg-task-scanner")
                }) {
                Text("Сканер IHG · задания мозга", color = ScanBlue,
                    fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.weight(1f))
                Text(if (expanded) "▾" else "▸", color = ScanBlue,
                    style = MaterialTheme.typography.titleMedium)
            }
            Text(summary, color = if (errors > 0) ScanOrange else ScanMuted,
                style = MaterialTheme.typography.bodySmall)
            if (!expanded) return@Column

            Spacer(Modifier.height(8.dp))
            Text("Одна монета — одно независимое задание. Мозг задаёт режим, периоды " +
                "и таймфреймы. Сканер исполняет только эти задания; остановленная монета " +
                "без позиции и pending удаляется. Общий рыночный сканер не используется.",
                color = ScanMuted, style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(8.dp))
            if (status.tasks.isEmpty()) {
                Text("После запуска IHG-бота здесь появится его персональное задание.",
                    color = ScanMuted, style = MaterialTheme.typography.bodySmall)
            } else {
                status.tasks.forEach { task ->
                    IhgScanTaskRow(scanner, task)
                    Spacer(Modifier.height(6.dp))
                }
            }
        }
    }
}

@Composable
private fun IhgScanTaskRow(scanner: IhgTaskScanner, task: IhgTaskScanner.TaskStatus) {
    val spec = task.spec
    val snap = scanner.snapshot(spec.botId)
    val nowMs = System.currentTimeMillis()
    val scope = rememberCoroutineScope()
    var scanning by remember(spec.botId) { mutableStateOf(false) }
    val priceFresh = snap != null && snap.priceAtMs > 0L &&
        nowMs - snap.priceAtMs <= spec.pricePeriodMs * 3L
    val actualFast = snap?.fastTfMin?.takeIf { it > 0 } ?: spec.fastTfMin
    val actualTrend = snap?.trendTfMin?.takeIf { it > 0 } ?: spec.trendTfMin
    val actualVol = snap?.volTfMin?.takeIf { it > 0 } ?: spec.volTfMin
    val updating = snap == null || snap.revision != spec.revision

    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.28f),
        border = BorderStroke(1.dp, when {
            task.lastError.isNotBlank() -> ScanRed.copy(alpha = 0.55f)
            spec.mode == IhgScanMode.PROTECT -> ScanOrange.copy(alpha = 0.55f)
            else -> ScanBlue.copy(alpha = 0.22f)
        }),
    ) {
        Column(Modifier.padding(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(spec.symbol, fontWeight = FontWeight.Bold,
                    style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.weight(1f))
                Text(scanModeLabel(spec.mode), color = scanModeColor(spec.mode),
                    fontWeight = FontWeight.Bold, style = MaterialTheme.typography.labelSmall)
            }
            Text("rev ${spec.revision} · цена ${scanPeriod(spec.pricePeriodMs)} · " +
                "1м ${scanPeriod(spec.candle1mPeriodMs)} · сенсоры ${scanPeriod(spec.sensorPeriodMs)}" +
                (if (task.inFlight) " · загрузка…" else ""),
                color = ScanMuted, style = MaterialTheme.typography.labelSmall)
            Text(
                if (snap == null) "Первый снимок ещё не получен"
                else "${scanPrice(snap.price)} · ${scanAge(nowMs - snap.priceAtMs)} · " +
                    "funding ${"%+.3f".format(snap.fundingRate8h * 100.0)}%/8ч",
                color = if (snap == null || !priceFresh) ScanOrange else ScanGreen,
                fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
            Text("ТФ ${scanTf(actualFast)}/${scanTf(actualTrend)}/${scanTf(actualVol)} · бары " +
                "${snap?.fastCandles?.size ?: 0}/${snap?.trendCandles?.size ?: 0}/" +
                "${snap?.volCandles?.size ?: 0} · 1м ${snap?.candles1m?.size ?: 0}",
                color = if (snap != null && snap.fastCandles.size >= IhgTaskScanner.FAST_MIN &&
                    snap.trendCandles.size >= IhgTaskScanner.TREND_MIN &&
                    snap.volCandles.size >= IhgTaskScanner.VOL_MIN) ScanMuted else ScanOrange,
                style = MaterialTheme.typography.bodySmall)
            Text("Сенсоры: ${if ((snap?.sensorAtMs ?: 0L) > 0L) scanAge(nowMs - snap!!.sensorAtMs) else "ожидание"}" +
                " · стакан ${scanSigned(snap?.bookImb)} · CVD ${scanSigned(snap?.cvdSlope)}" +
                " · OI ${scanSigned(snap?.oiChgPct)}%",
                color = ScanMuted, style = MaterialTheme.typography.labelSmall)
            if (updating || nowMs < spec.warmupUntilMs) {
                Text(if (updating) "Снимок предыдущей ревизии; ждём актуальный ответ"
                else "Прогрев нового таймфрейма до ${scanAge(spec.warmupUntilMs - nowMs)}",
                    color = ScanOrange, style = MaterialTheme.typography.labelSmall)
            }
            if (spec.tfCandidateMin > 0) {
                Text("Кандидат мозга на быстрый ТФ: ${scanTf(spec.tfCandidateMin)}; " +
                    "подтверждение и dwell ещё не завершены",
                    color = ScanMuted, style = MaterialTheme.typography.labelSmall)
            }
            if (task.lastError.isNotBlank()) {
                Text(task.lastError, color = ScanRed, style = MaterialTheme.typography.bodySmall)
            }
            Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(enabled = !scanning && !task.inFlight, onClick = {
                    scope.launch {
                        scanning = true
                        try { scanner.refreshTaskNow(spec.botId, full = true) }
                        finally { scanning = false }
                    }
                }) { Text(if (scanning || task.inFlight) "Обновление…" else "Обновить монету") }
            }
        }
    }
}

private fun scanModeLabel(mode: IhgScanMode): String = when (mode) {
    IhgScanMode.BOOTSTRAP -> "ПРОГРЕВ"
    IhgScanMode.ACTIVE -> "АКТИВНА"
    IhgScanMode.PAUSED -> "ПАУЗА"
    IhgScanMode.PROTECT -> "ЗАЩИТА"
}

private fun scanModeColor(mode: IhgScanMode): Color = when (mode) {
    IhgScanMode.ACTIVE -> ScanGreen
    IhgScanMode.PROTECT -> ScanOrange
    else -> ScanBlue
}

private fun scanPeriod(ms: Long): String = when {
    ms < 60_000L -> "${ms / 1_000L}с"
    ms % 60_000L == 0L -> "${ms / 60_000L}м"
    else -> "${ms / 60_000L}м ${(ms % 60_000L) / 1_000L}с"
}

private fun scanTf(tfMin: Int): String = if (tfMin < 60) "${tfMin}м" else "${tfMin / 60}ч"

private fun scanAge(ageMs: Long): String = when {
    ageMs < 0L -> "—"
    ageMs < 60_000L -> "${ageMs / 1_000L}с"
    ageMs < 3_600_000L -> "${ageMs / 60_000L}м"
    else -> "${ageMs / 3_600_000L}ч"
}

private fun scanPrice(value: Double): String = when {
    value <= 0.0 -> "—"
    value >= 1_000.0 -> "%.1f".format(value)
    value >= 1.0 -> "%.4f".format(value)
    else -> "%.6f".format(value)
}

private fun scanSigned(value: Double?): String =
    if (value == null) "—" else "%+.3f".format(value)
