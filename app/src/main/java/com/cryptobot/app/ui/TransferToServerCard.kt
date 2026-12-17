package com.cryptobot.app.ui

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.cryptobot.app.data.PrefsAndroid
import com.cryptobot.app.engine.ActaBotManager
import com.cryptobot.app.engine.Ihg3Manager
import com.cryptobot.app.service.TradingService
import org.json.JSONArray
import org.json.JSONObject

private val BotOrange = androidx.compose.ui.graphics.Color(0xFFD29922)
private val BotMuted = androidx.compose.ui.graphics.Color(0xFF8B949E)
private val BotRed = androidx.compose.ui.graphics.Color(0xFFF85149)

/**
 * R422 «ПЕРЕНОС НА СЕРВЕР»: экспорт конфигов телефона (engine_prefs → JSON
 * для импорта в пульт) и снятие телефона с дежурства (все контуры OFF,
 * IHG/АЦТА остановлены, сервис погашен). Сервер после импорта — единственный
 * двигатель; телефон — пульт.
 */
@Composable
fun TransferToServerCard() {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var exportInfo by remember { mutableStateOf<ExportInfo?>(null) }
    var confirmOff by remember { mutableStateOf(false) }
    var offDone by remember { mutableStateOf(false) }

    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = androidx.compose.foundation.BorderStroke(1.dp, BotOrange.copy(alpha = 0.35f)),
    ) {
        Column(Modifier.padding(14.dp)) {
            Text("ПЕРЕНОС НА СЕРВЕР", color = BotOrange, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                style = MaterialTheme.typography.labelMedium, letterSpacing = 1.1.sp)
            Spacer(Modifier.height(6.dp))
            Text(
                "1) Экспорт → скопируй JSON → вставь в пульт (a65.aniigb.ru → Импорт) → перезапуск движка. " +
                    "2) Когда сервер поднял твоих ботов — «Снять с дежурства».",
                color = BotMuted, style = MaterialTheme.typography.bodySmall,
            )
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    val res = buildExportJson(context)
                    val bytes = res.json.toByteArray(Charsets.UTF_8).size
                    val copied = bytes <= EXPORT_TOTAL_LIMIT &&
                        runCatching { clipboard.setText(AnnotatedString(res.json)) }.isSuccess
                    exportInfo = ExportInfo.of(res, copied)
                }) { Text("Экспорт конфигов") }
                OutlinedButton(
                    onClick = { confirmOff = true },
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = BotRed),
                ) { Text(if (offDone) "Снят ✓" else "Снять с дежурства") }
            }
        }
    }

    exportInfo?.let { info ->
        AlertDialog(
            onDismissRequest = { exportInfo = null },
            confirmButton = {
                TextButton(onClick = {
                    runCatching { clipboard.setText(AnnotatedString(info.json)) }
                }) { Text("Скопировать снова") }
            },
            dismissButton = { TextButton(onClick = { exportInfo = null }) { Text("Готово") } },
            title = { Text(if (info.copied) "JSON скопирован в буфер" else "Буфер не принял JSON") },
            text = {
                Column(Modifier.fillMaxWidth().heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                    Text(
                        "Ключей: ${info.keys} · размер: ${info.kilobytes} КБ · " +
                            "контрольный хвост: ${info.tail}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Spacer(Modifier.height(6.dp))
                    if (info.copied) {
                        Text(
                            "Вставь в пульт (a65.aniigb.ru → Перенос → Импорт). " +
                                "Число imported в ответе пульта должно совпасть с числом ключей — " +
                                "если меньше, буфер обрезал текст: нажми «Скопировать снова».",
                            color = BotMuted, style = MaterialTheme.typography.bodySmall,
                        )
                    } else {
                        Text(
                            "Даже после фильтра журналов JSON слишком велик для буфера. " +
                                "Не вставляй обрезанный текст в пульт — репортуй КриптоГуру.",
                            color = BotRed, style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    if (info.skipped.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "Не перенесено (журналы/история/состояния):",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Text(
                            info.skipped.joinToString("\n"),
                            fontFamily = FontFamily.Monospace, fontSize = 10.sp,
                            color = BotMuted,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "Это правильно: сервер стартует с чистого листа — без истории, " +
                                "дневного нетто и позиций телефона. Настройки и состав ботов перенесены.",
                            color = BotMuted, style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        info.preview,
                        fontFamily = FontFamily.Monospace, fontSize = 10.sp,
                        color = BotMuted,
                    )
                }
            },
        )
    }

    if (confirmOff) AlertDialog(
        onDismissRequest = { confirmOff = false },
        confirmButton = {
            TextButton(onClick = {
                retirePhone(context)
                offDone = true
                confirmOff = false
            }) { Text("Да, снять", color = BotRed) }
        },
        dismissButton = { TextButton(onClick = { confirmOff = false }) { Text("Отмена") } },
        title = { Text("Снять телефон с дежурства?") },
        text = {
            Text("Все контуры (Б1–Б4, дирижёр) выключатся, IHG и АЦТА боты остановятся, " +
                "торговый сервис погаснет. Торговлю продолжит сервер. Обратно — теми же тумблерами.")
        },
    )
}

/** Лёгкая сводка экспорта: полный текст живёт только в буфере, в UI — статистика. */
private class ExportInfo(
    val json: String, val keys: Int, val kilobytes: Int, val tail: String,
    val preview: String, val copied: Boolean, val skipped: List<String>,
) {
    companion object {
        fun of(res: ExportResult, copied: Boolean): ExportInfo {
            val json = res.json
            val keys = runCatching { JSONObject(json).getJSONObject("plain").length() }.getOrDefault(0)
            val tail = runCatching {
                val md = java.security.MessageDigest.getInstance("MD5").digest(json.toByteArray(Charsets.UTF_8))
                md.takeLast(4).joinToString("") { "%02x".format(it) }
            }.getOrDefault("—")
            val preview = if (json.length <= 400) json else json.take(400) + "…"
            val skippedLines = res.skipped.take(6).map { "\u2022 " + it.key + " — " + it.kilobytes + " КБ" }
            return ExportInfo(json, keys, json.toByteArray(Charsets.UTF_8).size / 1024, tail, preview, copied, skippedLines)
        }
    }
}

/** Пропускаемое при экспорте: журналы/история/состояния — серверу нужны настройки, не прошлое телефона. */
private val EXPORT_DENY = listOf(
    "journal", "events", "history", "manual_trade_log",
    "scanner_orders", "scanner_perf", "scanner_phases",
    "fill_stats", "ihg3_state_", "grid_state_", "acta_snap", "s7_plan",
    "scout_watch", "knife", "cooldown", "daynet", "impulse_radar",
    "snap", "wallet", "effect_", "stats",
)

/** Лимит одного значения: настройки больше 64 КБ не бывают — это журнал. */
private const val EXPORT_VALUE_LIMIT = 64_000

/** Лимит итогового JSON для буфера Android (Binder ~1 МБ). */
private const val EXPORT_TOTAL_LIMIT = 900_000

private data class Skipped(val key: String, val kilobytes: Int)

private data class ExportResult(val json: String, val skipped: List<Skipped>)

/** Экспорт plain-хранилища (engine_prefs). Секреты (secure_prefs) НЕ выгружаются никогда.
 *  Журналы/история/состояния НЕ переносятся: сервер начинает с чистого листа,
 *  дневное нетто и кулдауны телефона наследовать нельзя. */
private fun buildExportJson(context: Context): ExportResult {
    val sp = context.getSharedPreferences("engine_prefs", Context.MODE_PRIVATE)
    val plain = JSONObject()
    val skipped = ArrayList<Skipped>()
    sp.all.toSortedMap().forEach { (k, v) ->
        val low = k.lowercase()
        val sizeKb = when (v) {
            is String -> v.length / 1024
            is Set<*> -> v.sumOf { it.toString().length } / 1024
            else -> 0
        }
        if (EXPORT_DENY.any { low.contains(it) } || sizeKb * 1024 > EXPORT_VALUE_LIMIT) {
            if (sizeKb > 0) skipped.add(Skipped(k, sizeKb))
            return@forEach
        }
        when (v) {
            is String -> plain.put(k, v)
            is Boolean -> plain.put(k, v)
            is Int -> plain.put(k, v)
            is Long -> plain.put(k, v)
            is Float -> plain.put(k, v.toDouble())
            is Set<*> -> plain.put(k, JSONArray(v.filterIsInstance<String>()))
            else -> { /* пропускаем неизвестное */ }
        }
    }
    val json = JSONObject()
        .put("v", 1)
        .put("exportedAtMs", System.currentTimeMillis())
        .put("plain", plain)
        .toString()
    return ExportResult(json, skipped.sortedByDescending { it.kilobytes })
}

/** Гашение телефона: контуры OFF, IHG/АЦТА стоп, торговый сервис стоп. */
private fun retirePhone(context: Context) {
    runCatching {
        val prefs = PrefsAndroid.from(context)
        prefs.b1CapsuleEnabled = false
        prefs.b2cEnabled = false
        prefs.b3cEnabled = false
        prefs.b4cEnabled = false
        prefs.brainEnabled = false
    }
    runCatching {
        val ihg = Ihg3Manager.get()
        ihg.bots.value.forEach { bot -> runCatching { ihg.stopBot(bot.id) } }
    }
    runCatching { ActaBotManager.get().stopAll() }
    runCatching { context.stopService(Intent(context, TradingService::class.java)) }
}
