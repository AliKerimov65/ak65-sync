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
    var exportJson by remember { mutableStateOf<String?>(null) }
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
                Button(onClick = { exportJson = buildExportJson(context) }) { Text("Экспорт конфигов") }
                OutlinedButton(
                    onClick = { confirmOff = true },
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = BotRed),
                ) { Text(if (offDone) "Снят ✓" else "Снять с дежурства") }
            }
        }
    }

    exportJson?.let { json ->
        AlertDialog(
            onDismissRequest = { exportJson = null },
            confirmButton = {
                TextButton(onClick = {
                    clipboard.setText(AnnotatedString(json))
                    exportJson = null
                }) { Text("Скопировать") }
            },
            dismissButton = { TextButton(onClick = { exportJson = null }) { Text("Закрыть") } },
            title = { Text("JSON для пульта") },
            text = {
                Text(json, fontFamily = FontFamily.Monospace, fontSize = 10.sp,
                    modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp)
                        .verticalScroll(rememberScrollState()))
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

/** Экспорт plain-хранилища (engine_prefs). Секреты (secure_prefs) НЕ выгружаются никогда. */
private fun buildExportJson(context: Context): String {
    val sp = context.getSharedPreferences("engine_prefs", Context.MODE_PRIVATE)
    val plain = JSONObject()
    sp.all.toSortedMap().forEach { (k, v) ->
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
    return JSONObject()
        .put("v", 1)
        .put("exportedAtMs", System.currentTimeMillis())
        .put("plain", plain)
        .toString()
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
