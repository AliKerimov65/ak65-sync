package com.cryptobot.app.ui

import android.annotation.SuppressLint
import android.util.Log
import android.webkit.WebView
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView

/**
 * R407 «СОВЕТНИК»: вкладка Advisor Pro (Bybit Trend + Pump/Dump-сканер) внутри
 * приложения. Бандл зашит в APK: assets/advisor/advisor.html (та же страница,
 * что и веб-версия; источник истины — канон веб-проекта).
 *
 * Грузим через loadDataWithBaseURL с origin
 * https://appassets.androidplatform.net/advisor/ — тот же приём, что и R361
 * CaseHQ: Web Storage (выбранный символ, localStorage 'advisor-symbol')
 * привязан к origin и переживает сессии; перехват shouldInterceptRequest не
 * используем, чтобы WebView не уходил в DNS (net::ERR_NAME_NOT_RESOLVED на
 * релизных сборках с R8).
 *
 * Данные рынка страница тянет САМА с публичного api.bybit.com (v5) из WebView
 * — нужен только интернет (разрешение у приложения есть). Торговую логику
 * капсул экран не трогает; это витрина-советник, сигналы не исполняются.
 */
private const val ADVISOR_BASE_URL = "https://appassets.androidplatform.net/advisor/"

private fun loadAdvisorBundle(wv: WebView) {
    val html = try {
        wv.context.assets.open("advisor/advisor.html").bufferedReader().use { it.readText() }
    } catch (e: Exception) {
        Log.w("AdvisorScreen", "bundle read failed: ${e.message}")
        null
    }
    if (html != null) {
        wv.loadDataWithBaseURL(ADVISOR_BASE_URL, html, "text/html", "utf-8", null)
    } else {
        wv.loadData(
            "<html><body style='background:#0d1117;color:#c9d1d9;font-family:sans-serif'>" +
                "<h3>Advisor Pro</h3><p>Бандл страницы не найден в сборке.</p></body></html>",
            "text/html", "utf-8",
        )
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun AdvisorScreen() {
    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { ctx ->
            WebView(ctx).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                loadAdvisorBundle(this)
            }
        },
    )
}
