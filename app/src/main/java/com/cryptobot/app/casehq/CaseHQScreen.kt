package com.cryptobot.app.casehq

import android.annotation.SuppressLint
import android.content.Context
import android.util.Log
import android.webkit.WebView
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.launch
import java.io.File

/**
 * R354/R361: экран Case HQ — штаб дела (Kerimov v. Bybit) внутри приложения.
 *
 * R361: бандл грузится через loadDataWithBaseURL с origin
 * https://appassets.androidplatform.net/casehq/ — тот же origin, что и у R354
 * (WebViewAssetLoader), поэтому Web Storage/IndexedDB «Ответов» дела сохраняются.
 * Источник: сначала скачанный filesDir/casehq/casehq.html, если свежего нет —
 * бандл из assets, зашитый в APK. Отказ от перехвата shouldInterceptRequest
 * устраняет уход WebView в DNS (net::ERR_NAME_NOT_RESOLVED на релизных
 * сборках с R8, когда перехват не срабатывал).
 *
 * Обновление контента: тот же маршрут публикации, что и версии приложения
 * (casehq.json на vomirek.com/GitHub/jsdelivr, SHA-256 обязателен). Экран при
 * открытии молча проверяет канал (троттл 1 ч) и, если вышла новая версия,
 * качает и перезагружает WebView; ручная кнопка — без троттла, с текстом статуса.
 *
 * Данные дела живут только в Web Storage этого origin и никуда не отправляются;
 * бэкап — «Экспорт JSON» внутри Case HQ. Торговая логика бота экран не трогает.
 */

/**
 * R361: читаем бандл (свежий скачанный имеет приоритет над asset из APK) и грузим
 * через loadDataWithBaseURL с origin https://appassets.androidplatform.net/casehq/.
 * Web Storage «Ответов» (localStorage/IndexedDB) привязан к origin base URL и
 * сохраняется между сессиями, как и при перехвате WebViewAssetLoader (R354).
 * Отказ от перехвата устраняет DNS-обращение WebView к appassets… (net::
 * ERR_NAME_NOT_RESOLVED на релизных сборках с R8) — данные грузятся напрямую.
 */
private const val CASEHQ_BASE_URL = "https://appassets.androidplatform.net/casehq/"

private fun readBundle(context: Context): String? = try {
    val fresh = File(context.filesDir, "casehq/casehq.html")
    when {
        fresh.exists() && fresh.length() > 10_240L -> fresh.readText()
        else -> context.assets.open("casehq/casehq.html").bufferedReader().use { it.readText() }
    }
} catch (e: Exception) {
    Log.w("CaseHQScreen", "bundle read failed: ${e.message}")
    null
}

private fun loadCaseHQBundle(wv: WebView) {
    val html = readBundle(wv.context)
    if (html != null) {
        wv.loadDataWithBaseURL(CASEHQ_BASE_URL, html, "text/html", "utf-8", null)
    } else {
        wv.loadData(
            "<html><body style='background:#0d1117;color:#c9d1d9;font-family:sans-serif'>" +
                "<h3>Case HQ</h3><p>Бандл контента недоступен. Проверьте обновление (круговая стрелка сверху).</p></body></html>",
            "text/html", "utf-8",
        )
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun CaseHQScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var webView by remember { mutableStateOf<WebView?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    var reloadTick by remember { mutableStateOf(0) }

    val versionLine = remember(reloadTick) {
        val cv = CaseHQUpdater.currentContentVersion(context)
        if (cv > 0) "контент v$cv" else "контент из сборки (v2.3.2)"
    }

    /** Проверка канала; inAuto — молчаливая (без текста статуса при ошибках). */
    suspend fun checkAndApply(inAuto: Boolean) {
        if (!inAuto) status = "проверка канала…"
        when (val r = CaseHQUpdater.fetchManifest()) {
            is CaseHQUpdater.CheckResult.Available -> {
                val cur = CaseHQUpdater.currentContentVersion(context)
                when {
                    !CaseHQUpdater.isNewer(r.manifest, cur) -> {
                        if (!inAuto) status = "актуально (v$cur)"
                    }
                    else -> {
                        if (!inAuto) status = "загрузка v${r.manifest.contentVersion}…"
                        var lastPct = -1
                        when (val d = CaseHQUpdater.download(context, r.manifest) { pct ->
                            if (pct != lastPct) { lastPct = pct
                                if (!inAuto) status = "загрузка v${r.manifest.contentVersion}: $pct%" }
                        }) {
                            is CaseHQUpdater.DownloadResult.Ok -> {
                                status = "обновлено до v${d.version}"
                                reloadTick++
                                webView?.post { webView?.let { loadCaseHQBundle(it) } }
                            }
                            is CaseHQUpdater.DownloadResult.Error ->
                                if (!inAuto) status = "ошибка: ${d.message}"
                            else -> Unit
                        }
                    }
                }
            }
            is CaseHQUpdater.CheckResult.UpToDate ->
                if (!inAuto) status = "актуально"
            is CaseHQUpdater.CheckResult.Error ->
                if (!inAuto) status = "ошибка: ${r.message}"
        }
    }

    // Автопроверка при открытии вкладки (троттл 1 ч, молчаливая).
    LaunchedEffect(Unit) {
        val now = System.currentTimeMillis()
        if (now - lastAutoCheckMs > AUTO_CHECK_PERIOD_MS) {
            lastAutoCheckMs = now
            runCatching { checkAndApply(inAuto = true) }
        }
    }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "Case HQ · $versionLine",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.weight(1f))
            IconButton(onClick = { scope.launch { runCatching { checkAndApply(inAuto = false) } } }) {
                Icon(Icons.Filled.Refresh, contentDescription = "Проверить обновление контента")
            }
        }
        status?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(horizontal = 12.dp),
            )
            Spacer(Modifier.height(2.dp))
        }
        Box(Modifier.fillMaxSize()) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    WebView(ctx).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true   // localStorage/IndexedDB «Ответов»
                        settings.allowFileAccess = false
                        loadCaseHQBundle(this)
                        webView = this
                    }
                },
                update = { /* перезагрузка — через loadCaseHQBundle из checkAndApply */ },
            )
        }
    }
}

/** Троттл автопроверки контента (1 ч), как AUTO_INTERVAL_MS у обновлений приложения. */
private var lastAutoCheckMs = 0L
private const val AUTO_CHECK_PERIOD_MS = 3_600_000L
