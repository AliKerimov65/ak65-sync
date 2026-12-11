package com.cryptobot.app.casehq

import android.content.Context
import android.util.Log
import com.cryptobot.app.updates.UpdateChecker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * R354: контент-канал Case HQ — «живое дело» (Kerimov v. Bybit) внутри приложения.
 *
 * Протокол зеркалаирует канал обновлений приложения (R209/R243/R353), но вместо APK
 * раздаёт один HTML-бандл штаба дела (casehq.html, ~65 КБ):
 *   GET casehq.json (три зеркала, 2 попытки каждое) -> сравнение contentVersion ->
 *   -> скачивание htmlUrl -> ОБЯЗАТЕЛЬНЫЙ SHA-256 -> атомарный rename в filesDir/casehq/.
 *
 * Жёсткие правила перенесены из UpdateChecker/UpdateInstaller:
 *  - манифест без корректного SHA-256 (64 hex) отклоняется;
 *  - только явный HTTPS, включая каждый redirect (≤5 хопов, цепочка вручную);
 *  - UA «curl/8.0» (иначе ряд хостов отдаёт HTML-страницу вместо файла);
 *  - несовпадение sha256 -> tmp удалён, ошибка;
 *  - контент дела НЕ связан с торговой логикой: ни один класс бота casehq не вызывает.
 *
 * Fallback: пока свежая версия не скачана (или сеть слепа) — WebView показывает
 * бандл из assets/casehq/casehq.html, зашитый в APK. Удаление приложения стирает
 * и данные «Ответов» (Web Storage на origin appassets) — бэкап = экспорт JSON внутри Case HQ.
 */
object CaseHQUpdater {

    private const val TAG = "CaseHQUpdater"
    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val BUF = 64 * 1024
    private const val MAX_REDIRECTS = 5

    /** Минимальный размер бандла — защита от мусора/обрезков (реальный ~65 КБ). */
    private const val MIN_HTML_BYTES = 10_240L

    // R361: канал переведён на публичный ak65-sync (как канал APK в R357):
    // cryptobot-updates — PRIVATE (устройство видит 404), vomirek недоступен
    // для публикаций из рабочего контура. Порядок: raw → jsdelivr → vomirek.
    private const val DEFAULT_MANIFEST_URL =
        "https://raw.githubusercontent.com/AliKerimov65/ak65-sync/main/casehq.json"
    private const val FALLBACK_MANIFEST_URL =
        "https://cdn.jsdelivr.net/gh/AliKerimov65/ak65-sync@main/casehq.json"
    private const val MIRROR_MANIFEST_URL =
        "https://vomirek.com/cryptobot/casehq.json"

    data class ContentManifest(
        val contentVersion: Int,
        val htmlUrl: String,
        val htmlSha256: String,
        val notes: String,
        val publishedAt: String,
    )

    sealed class CheckResult {
        object UpToDate : CheckResult()
        data class Available(val manifest: ContentManifest) : CheckResult()
        data class Error(val message: String) : CheckResult()
    }

    sealed class DownloadResult {
        data class Ok(val version: Int) : DownloadResult()
        data class Error(val message: String) : DownloadResult()
    }

    // ---------------- Файлы контента ----------------

    private fun contentDir(context: Context): File =
        File(context.filesDir, "casehq").apply { mkdirs() }

    /** Скачанный свежий бандл. null, если ещё не обновлялись — тогда WebView берёт asset. */
    fun downloadedHtml(context: Context): File? {
        val f = File(contentDir(context), "casehq.html")
        return f.takeIf { it.exists() && it.length() >= MIN_HTML_BYTES }
    }

    private fun metaFile(context: Context): File = File(contentDir(context), "meta.json")

    /** Версия скачанного контента; 0 = нет (показываем asset). */
    fun currentContentVersion(context: Context): Int = try {
        val f = metaFile(context)
        if (f.exists()) JSONObject(f.readText()).optInt("contentVersion", 0) else 0
    } catch (e: Exception) {
        Log.w(TAG, "meta read failed: ${e.message}")
        0
    }

    fun currentContentNote(context: Context): String = try {
        val f = metaFile(context)
        if (f.exists()) JSONObject(f.readText()).optString("notes", "") else ""
    } catch (e: Exception) { "" }

    internal fun isNewer(m: ContentManifest, currentVersion: Int): Boolean =
        m.contentVersion > currentVersion

    // ---------------- Манифест ----------------

    private fun openConnection(startUrl: String): HttpURLConnection {
        var current = startUrl
        var hops = 0
        while (hops <= MAX_REDIRECTS) {
            require(UpdateChecker.isHttpsUrl(current)) { "Разрешён только HTTPS" }
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = false
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "curl/8.0")
            }
            when (val code = conn.responseCode) {
                301, 302, 303, 307, 308 -> {
                    val location = conn.getHeaderField("Location")
                    conn.disconnect()
                    require(!location.isNullOrBlank()) { "HTTP $code без Location" }
                    current = URL(URL(current), location).toExternalForm()
                    hops++
                }
                else -> return conn
            }
        }
        throw IllegalStateException("Слишком много перенаправлений")
    }

    /**
     * Скачивает и парсит casehq.json с перебором зеркал
     * (vomirek.com → GitHub raw → jsdelivr), 2 попытки на зеркало.
     */
    suspend fun fetchManifest(manifestUrl: String = DEFAULT_MANIFEST_URL): CheckResult =
        withContext(Dispatchers.IO) {
            val candidates = when (manifestUrl) {
                DEFAULT_MANIFEST_URL ->
                    listOf(DEFAULT_MANIFEST_URL, FALLBACK_MANIFEST_URL, MIRROR_MANIFEST_URL)
                FALLBACK_MANIFEST_URL ->
                    listOf(FALLBACK_MANIFEST_URL, MIRROR_MANIFEST_URL, DEFAULT_MANIFEST_URL)
                else -> listOf(manifestUrl)
            }
            var lastErr = "сеть недоступна"
            for (cand in candidates) {
                for (attempt in 1..2) {
                    try {
                        val conn = openConnection(cand)
                        try {
                            val code = conn.responseCode
                            if (code != 200) { lastErr = "манифест: HTTP $code"; continue }
                            val body = conn.inputStream.bufferedReader(Charsets.UTF_8)
                                .use { it.readText() }
                            // R384 «УЧЁТ ТРАФИКА»: манифест штаба — контур «Система»
                            com.cryptobot.app.data.TrafficMeter.record(
                                com.cryptobot.app.data.TrafficMeter.SYS, cand.length + 300L,
                                body.toByteArray(Charsets.UTF_8).size.toLong())
                            val m = parse(body)
                            if (m != null) return@withContext CheckResult.Available(m)
                            lastErr = "некорректный манифест"
                        } finally {
                            conn.disconnect()
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "fetchManifest($cand, попытка $attempt) failed: ${e.message}")
                        lastErr = "манифест: сеть (${e.javaClass.simpleName})"
                    }
                }
            }
            CheckResult.Error(lastErr)
        }

    /** Парсер строгий, как в UpdateChecker: без валидного sha256 и HTTPS — null. */
    fun parse(body: String): ContentManifest? = try {
        val j = JSONObject(body)
        val cv = j.optInt("contentVersion", 0)
        val url = j.optString("htmlUrl", "")
        val sha = j.optString("htmlSha256", "").lowercase()
        if (cv <= 0 || !UpdateChecker.isHttpsUrl(url) || !UpdateChecker.isValidSha256(sha)) {
            null
        } else {
            ContentManifest(
                contentVersion = cv,
                htmlUrl = url,
                htmlSha256 = sha,
                notes = j.optString("notes", ""),
                publishedAt = j.optString("publishedAt", ""),
            )
        }
    } catch (e: Exception) {
        null
    }

    // ---------------- Загрузка контента ----------------

    /**
     * Качает htmlUrl во временный файл, сверяет SHA-256 по манифесту,
     * атомарно публикует в filesDir/casehq/casehq.html + пишет meta.json.
     */
    suspend fun download(
        context: Context,
        m: ContentManifest,
        onProgress: (Int) -> Unit,
    ): DownloadResult = withContext(Dispatchers.IO) {
        if (!UpdateChecker.isValidSha256(m.htmlSha256))
            return@withContext DownloadResult.Error("некорректная контрольная сумма манифеста")
        if (!UpdateChecker.isHttpsUrl(m.htmlUrl))
            return@withContext DownloadResult.Error("загрузка: разрешён только HTTPS")
        val dir = contentDir(context)
        val tmpFile = File(dir, "casehq.html.tmp")
        var lastErr = "ошибка загрузки"
        for (attempt in 1..3) {
            if (attempt > 1) try { Thread.sleep(if (attempt == 2) 2_000L else 5_000L) } catch (_: Exception) {}
            val r = downloadOnce(m.htmlUrl, m.htmlSha256, tmpFile, onProgress)
            if (r is DownloadResult.Ok) {
                val outFile = File(dir, "casehq.html")
                if (!tmpFile.renameTo(outFile)) {
                    tmpFile.copyTo(outFile, overwrite = true)
                    tmpFile.delete()
                }
                try {
                    metaFile(context).writeText(
                        JSONObject()
                            .put("contentVersion", m.contentVersion)
                            .put("notes", m.notes)
                            .put("publishedAt", m.publishedAt)
                            .put("installedAtMs", System.currentTimeMillis())
                            .toString()
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "meta write failed: ${e.message}")
                }
                return@withContext DownloadResult.Ok(m.contentVersion)
            }
            lastErr = (r as DownloadResult.Error).message
            Log.w(TAG, "download attempt $attempt failed: $lastErr")
        }
        tmpFile.delete()
        DownloadResult.Error(lastErr)
    }

    private fun downloadOnce(
        url: String,
        expectedSha256: String,
        tmpFile: File,
        onProgress: (Int) -> Unit,
    ): DownloadResult {
        var cur = url
        var hops = 0
        while (hops <= MAX_REDIRECTS) {
            if (!UpdateChecker.isHttpsUrl(cur))
                return DownloadResult.Error("загрузка: перенаправление не на HTTPS")
            val conn = (URL(cur).openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "curl/8.0")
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
                val total = conn.contentLengthLong
                val digest = MessageDigest.getInstance("SHA-256")
                var readTotal = 0L
                var lastPct = -1
                FileOutputStream(tmpFile).use { out ->
                    val buf = ByteArray(BUF)
                    val ins = conn.inputStream.buffered(BUF)
                    while (true) {
                        val n = ins.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        readTotal += n
                        if (total > 0) {
                            val pct = ((readTotal * 100) / total).toInt().coerceIn(0, 99)
                            if (pct != lastPct) { lastPct = pct; onProgress(pct) }
                        }
                    }
                    out.flush()
                }
                // R384 «УЧЁТ ТРАФИКА»: скачанный пакет штаба — контур «Система»
                com.cryptobot.app.data.TrafficMeter.record(
                    com.cryptobot.app.data.TrafficMeter.SYS, 300L, readTotal)
                onProgress(100)
                if (readTotal < MIN_HTML_BYTES) {
                    tmpFile.delete()
                    return DownloadResult.Error("файл повреждён (слишком мал)")
                }
                val sha = digest.digest().joinToString("") { "%02x".format(it) }
                if (!sha.equals(expectedSha256, ignoreCase = true)) {
                    tmpFile.delete()
                    Log.w(TAG, "sha256 mismatch: got=$sha want=$expectedSha256")
                    return DownloadResult.Error("контрольная сумма не совпала")
                }
                return DownloadResult.Ok(0)
            } finally {
                conn.disconnect()
            }
        }
        return DownloadResult.Error("загрузка: слишком много редиректов")
    }

    /** Адрес, который грузит WebView: скачанный бандл или asset-fallback. */
    fun effectiveUrl(context: Context): String = "https://appassets.androidplatform.net/casehq/casehq.html"
}
