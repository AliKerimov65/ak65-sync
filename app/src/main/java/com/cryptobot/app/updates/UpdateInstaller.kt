package com.cryptobot.app.updates

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * R209: Загрузчик и установщик обновления.
 * - Качает apkUrl в cacheDir/updates/update.apk с колбэком прогресса (0..100).
 * - Если URL оканчивается на .b64 — потоковое base64-декодирование (транспорт для
 *   каналов, где бинарник недоступен напрямую; sha256 всегда считается по ФИНАЛЬНЫМ байтам APK).
 * - После скачивания — строгая проверка SHA-256 против манифеста. Несовпадение = файл удалён, ошибка.
 * - Установка: FileProvider + ACTION_VIEW (REQUEST_INSTALL_PACKAGES; при отсутствии разрешения —
 *   ACTION_MANAGE_UNKNOWN_APP_SOURCES). Подпись контролирует сама ОС (тот же ключ — иначе отказ).
 *
 * R243 (разбор бага «обновление не скачивается», доказан пробами живых endpoint'ов):
 * filebin отдаёт бинарник ТОЛЬКО UA curl (302→S3); любой другой UA (Java/okhttp)
 * получает HTTP 200 с HTML-страницей просмотра (~5 КБ) — приложение качало HTML.
 * Поэтому: UA «curl/8.0» на всех запросах; РУЧНАЯ цепочка редиректов (301/302/303/
 * 307/308, ≤5 хопов) вместо надежды на conscrypt; 3 попытки с отступом; контент-гвард
 * «HTML вместо APK»; зеркала перебирает UpdateController (apkMirrors манифеста).
 */
object UpdateInstaller {

    private const val TAG = "UpdateInstaller"
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val BUF = 64 * 1024

    sealed class DownloadResult {
        data class Ok(val file: File) : DownloadResult()
        data class Error(val message: String) : DownloadResult()
    }

    private fun updatesDir(context: Context): File =
        File(context.cacheDir, "updates").apply { mkdirs() }

    fun targetFile(context: Context): File = File(updatesDir(context), "update.apk")

    /** Очистка старых загрузок. */
    fun cleanup(context: Context) {
        try {
            updatesDir(context).listFiles()?.forEach { it.delete() }
        } catch (_: Exception) {
        }
    }

    /**
     * Скачивание с прогрессом. onProgress вызывается на Dispatchers.IO.
     */
    suspend fun download(
        context: Context,
        url: String,
        expectedSha256: String,
        onProgress: (Int) -> Unit,
    ): DownloadResult = withContext(Dispatchers.IO) {
        if (!UpdateChecker.isValidSha256(expectedSha256)) {
            return@withContext DownloadResult.Error("некорректная контрольная сумма манифеста")
        }
        if (!UpdateChecker.isHttpsUrl(url)) {
            return@withContext DownloadResult.Error("загрузка: разрешён только HTTPS")
        }
        val outFile = targetFile(context)
        val tmpFile = File(updatesDir(context), "update.tmp")
        try {
            cleanup(context)
            // R243: до 3 попыток с отступом; каждая — ручная цепочка редиректов
            var lastErr = "ошибка загрузки"
            for (attempt in 1..3) {
                if (attempt > 1) try { Thread.sleep(if (attempt == 2) 2_000L else 5_000L) } catch (_: Exception) {}
                val r = downloadOnce(url, expectedSha256, tmpFile, onProgress)
                if (r is DownloadResult.Ok) {
                    if (!tmpFile.renameTo(outFile)) {
                        tmpFile.copyTo(outFile, overwrite = true)
                        tmpFile.delete()
                    }
                    return@withContext r
                }
                lastErr = (r as DownloadResult.Error).message
                Log.w(TAG, "download attempt $attempt failed: $lastErr")
            }
            tmpFile.delete()
            DownloadResult.Error(lastErr)
        } catch (e: Exception) {
            tmpFile.delete()
            Log.w(TAG, "download failed: ${e.message}")
            DownloadResult.Error("загрузка: сеть (${e.javaClass.simpleName})")
        }
    }

    /** R243: одна попытка загрузки — ручная цепочка редиректов (≤5 хопов),
     *  UA curl (filebin иначе отдаёт HTML-страницу), контент-гвард «HTML вместо
     *  APK», sha256 и минимальный размер — как прежде. */
    private fun downloadOnce(
        url: String,
        expectedSha256: String,
        tmpFile: File,
        onProgress: (Int) -> Unit,
    ): DownloadResult {
        if (!UpdateChecker.isValidSha256(expectedSha256)) {
            return DownloadResult.Error("некорректная контрольная сумма манифеста")
        }
        if (!UpdateChecker.isHttpsUrl(url)) {
            return DownloadResult.Error("загрузка: разрешён только HTTPS")
        }
        var cur = url
        var hops = 0
        while (hops <= 5) {
            if (!UpdateChecker.isHttpsUrl(cur)) {
                return DownloadResult.Error("загрузка: перенаправление не на HTTPS")
            }
            val conn = (URL(cur).openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = false   // R243: цепочку ведём вручную
                setRequestProperty("User-Agent", "curl/8.0")   // filebin: бинарник только curl-UA
            }
            try {
                val code = conn.responseCode
                if (code in 301..303 || code == 307 || code == 308) {
                    val loc = conn.getHeaderField("Location")
                        ?: return DownloadResult.Error("загрузка: HTTP $code без Location")
                    cur = URL(URL(cur), loc).toExternalForm()
                    hops++
                    continue
                }
                if (code != 200) return DownloadResult.Error("загрузка: HTTP $code")
                val total = conn.contentLengthLong // -1 если unknown
                val isB64 = cur.substringBefore('?').endsWith(".b64", ignoreCase = true) ||
                    url.substringBefore('?').endsWith(".b64", ignoreCase = true)

                val rawIn = conn.inputStream.buffered(BUF)
                val inStream = if (isB64) {
                    android.util.Base64InputStream(rawIn, android.util.Base64.DEFAULT)
                } else rawIn

                val digest = MessageDigest.getInstance("SHA-256")
                var readTotal = 0L
                var lastPct = -1
                var head = ""
                FileOutputStream(tmpFile).use { out ->
                    val buf = ByteArray(BUF)
                    while (true) {
                        val n = inStream.read(buf)
                        if (n <= 0) break
                        if (head.length < 16) head += String(buf, 0, minOf(n, 16 - head.length))
                        out.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        readTotal += n
                        if (total > 0 && !isB64) {
                            val pct = ((readTotal * 100) / total).toInt().coerceIn(0, 99)
                            if (pct != lastPct) { lastPct = pct; onProgress(pct) }
                        } else if (isB64) {
                            // для .b64 точный total заранее неизвестен — грубая индикация по МБ
                            val pct = ((readTotal / (512 * 1024)) * 10).toInt().coerceIn(0, 95)
                            if (pct != lastPct) { lastPct = pct; onProgress(pct) }
                        }
                    }
                    out.flush()
                }
                // R384 «УЧЁТ ТРАФИКА»: скачанный APK — контур «Система»
                com.cryptobot.app.data.TrafficMeter.record(
                    com.cryptobot.app.data.TrafficMeter.SYS, 300L, readTotal)
                onProgress(100)

                // R243: контент-гвард — хост отдал HTML-страницу вместо APK (filebin
                // так отвечает любому не-curl UA: HTTP 200, ~5 КБ разметки)
                if (head.trimStart().startsWith("<")) {
                    tmpFile.delete()
                    return DownloadResult.Error("загрузка: хост отдал HTML вместо APK")
                }
                val sha = digest.digest().joinToString("") { "%02x".format(it) }
                if (!sha.equals(expectedSha256, ignoreCase = true)) {
                    tmpFile.delete()
                    Log.w(TAG, "sha256 mismatch: got=$sha want=$expectedSha256")
                    return DownloadResult.Error("контрольная сумма не совпала")
                }
                if (readTotal < 100_000) { // APK не может быть меньше 100 КБ — защита от мусора
                    tmpFile.delete()
                    return DownloadResult.Error("файл повреждён")
                }
                return DownloadResult.Ok(tmpFile)
            } finally {
                conn.disconnect()
            }
        }
        return DownloadResult.Error("загрузка: слишком много редиректов")
    }

    /** true, если приложению разрешено устанавливать APK (Android 8+). */
    fun canInstall(context: Context): Boolean =
        context.packageManager.canRequestPackageInstalls()

    /** Открыть системные настройки разрешения установки из этого источника. */
    fun openInstallPermissionSettings(context: Context) {
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    /** Запуск системного установщика поверх текущей версии (та же подпись обязательна). */
    fun install(context: Context, file: File) {
        val uri: Uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file,
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}
