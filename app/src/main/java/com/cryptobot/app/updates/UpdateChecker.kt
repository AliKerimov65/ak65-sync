package com.cryptobot.app.updates

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * R209: Проверка обновлений приложения по манифесту version.json (канал GitHub raw).
 * Манифест — публичный JSON; бинарник APK подписан тем же ключом (cert c36825fa…be14),
 * установка возможна только поверх той же подписи + SHA-256 контроль на клиенте.
 *
 * Ничего не придумываем: протокол = GET version.json -> сравнение versionCode ->
 * скачивание apkUrl -> проверка sha256 -> стандартный ACTION_VIEW установщик.
 */
object UpdateChecker {

    private const val TAG = "UpdateChecker"
    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 8_000

    data class Manifest(
        val versionCode: Int,
        val versionName: String,
        val apkUrl: String,
        val sha256: String,
        val notes: String,
        val minVersionCode: Int,
        val publishedAt: String,
        val apkMirrors: List<String> = emptyList(),   // R243: запасные источники APK (.b64/.bin)
    )

    sealed class CheckResult {
        object UpToDate : CheckResult()
        data class Available(val manifest: Manifest) : CheckResult()
        data class Error(val message: String) : CheckResult()
    }

    /** Текущая версия приложения (versionCode). */
    fun currentVersionCode(): Int = com.cryptobot.app.BuildConfig.VERSION_CODE
    fun currentVersionName(): String = com.cryptobot.app.BuildConfig.VERSION_NAME

    /** vc339/R357: первичный канал обновлений — собственный хостинг пользователя
     *  vomirek.com (каталог /cryptobot/). Резервные зеркала манифеста с R357
     *  переведены на публичный нейтральный репозиторий ak65-sync (свежий, без
     *  истории; старый cryptobot-updates остаётся приватным и не публикуется).
     *  raw.githubusercontent в ряде сетей РФ душится провайдерами; jsdelivr —
     *  тот же репозиторий через CDN. */
    private const val DEFAULT_MANIFEST_URL =
        "https://vomirek.com/cryptobot/version.json"
    private const val FALLBACK_MANIFEST_URL =
        "https://raw.githubusercontent.com/AliKerimov65/ak65-sync/main/version.json"
    private const val MIRROR_MANIFEST_URL =
        "https://cdn.jsdelivr.net/gh/AliKerimov65/ak65-sync@main/version.json"
    /** R357: legacy-адреса (приватный cryptobot-updates). Любой сохранённый преф
     *  со старым URL расширяем до актуального списка, иначе такая установка
     *  опросила бы только мёртвый старый адрес. */
    private const val LEGACY_FALLBACK_MANIFEST_URL =
        "https://raw.githubusercontent.com/AliKerimov65/cryptobot-updates/main/version.json"
    private const val LEGACY_MIRROR_MANIFEST_URL =
        "https://cdn.jsdelivr.net/gh/AliKerimov65/cryptobot-updates@main/version.json"
    private const val MAX_REDIRECTS = 5

    /** Криптографическая проверка обязательна: пустой/неформатный хэш не пропускаем. */
    internal fun isValidSha256(value: String): Boolean =
        value.matches(Regex("^[0-9a-fA-F]{64}$"))

    /** Разрешаем только явный HTTPS с непустым хостом, включая каждый redirect. */
    internal fun isHttpsUrl(raw: String): Boolean = runCatching {
        val url = URL(raw)
        url.protocol.equals("https", ignoreCase = true) && url.host.isNotBlank()
    }.getOrDefault(false)

    /** Системный redirect не используем: проверяем протокол каждого следующего URL. */
    private fun openManifestConnection(startUrl: String): HttpURLConnection {
        var current = startUrl
        var hops = 0
        while (hops <= MAX_REDIRECTS) {
            require(isHttpsUrl(current)) { "Разрешён только HTTPS" }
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
     * Скачивает и парсит манифест. Сеть — только Dispatchers.IO.
     * Перебор зеркал (vomirek.com → GitHub raw → jsdelivr), 2 попытки на зеркало,
     * UA curl — ошибки авто-проверки молчат, ручной — текст с этапом.
     *
     * R356: КОНСЕНСУС ПО МАКСИМУМУ — опрашиваются ВСЕ доступные источники, итог
     * отдаёт манифест с наибольшим versionCode (при равенстве — первый источник
     * в приоритете списка). Урок 05.12: живой, но ОТСТАЛЫЙ primary (vomirek не
     * успел обновиться) перекрывал более новый fallback на GitHub, и приложение
     * навсегда показывало «последняя версия». Теперь любое зеркало, опередившее
     * остальные, доставляет обновление без ручного вмешательства.
     */
    suspend fun fetchManifest(manifestUrl: String): CheckResult = withContext(Dispatchers.IO) {
        // vc339: перебор зеркал. Первичный канал — vomirek.com; legacy-адрес
        // (GitHub raw, мог остаться в сохранённом префе старых установок) тоже
        // расширяется до полного списка, чтобы не потерять резервные зеркала.
        val candidates = when (manifestUrl) {
            DEFAULT_MANIFEST_URL ->
                listOf(DEFAULT_MANIFEST_URL, FALLBACK_MANIFEST_URL, MIRROR_MANIFEST_URL)
            FALLBACK_MANIFEST_URL, LEGACY_FALLBACK_MANIFEST_URL ->
                listOf(FALLBACK_MANIFEST_URL, MIRROR_MANIFEST_URL, DEFAULT_MANIFEST_URL)
            MIRROR_MANIFEST_URL, LEGACY_MIRROR_MANIFEST_URL ->
                listOf(MIRROR_MANIFEST_URL, FALLBACK_MANIFEST_URL, DEFAULT_MANIFEST_URL)
            else -> listOf(manifestUrl)
        }
        var lastErr = "сеть недоступна"
        var best: Manifest? = null
        for (cand in candidates) {
            for (attempt in 1..2) {
                try {
                    val conn = openManifestConnection(cand)
                    try {
                        val code = conn.responseCode
                        if (code != 200) { lastErr = "манифест: HTTP $code"; continue }
                        val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                        // R384 «УЧЁТ ТРАФИКА»: манифест версии — контур «Система»
                        com.cryptobot.app.data.TrafficMeter.record(
                            com.cryptobot.app.data.TrafficMeter.SYS, cand.length + 300L,
                            body.toByteArray(Charsets.UTF_8).size.toLong())
                        val m = parse(body)
                        if (m == null) { lastErr = "некорректный манифест"; continue }
                        if (best == null || m.versionCode > best!!.versionCode) best = m
                    } finally {
                        conn.disconnect()
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "fetchManifest($cand, попытка $attempt) failed: ${e.message}")
                    lastErr = "манифест: сеть (${e.javaClass.simpleName})"
                }
            }
        }
        val chosen = best
        if (chosen != null) CheckResult.Available(chosen) else CheckResult.Error(lastErr)
    }

    /** R356: выбор актуального манифеста из набора зеркал — максимум versionCode,
     *  при равенстве побеждает первый в порядке приоритета списка. */
    internal fun selectNewest(manifests: List<Manifest>): Manifest? {
        var best: Manifest? = null
        for (m in manifests) if (best == null || m.versionCode > best!!.versionCode) best = m
        return best
    }

    fun parse(body: String): Manifest? = try {
        val j = JSONObject(body)
        val vc = j.optInt("versionCode", 0)
        val url = j.optString("apkUrl", "")
        val sha = j.optString("sha256", "").lowercase()
        val mirrors = j.optJSONArray("apkMirrors")?.let { arr ->
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
        } ?: emptyList()
        if (
            vc <= 0 ||
            !isHttpsUrl(url) ||
            !isValidSha256(sha) ||
            mirrors.any { !isHttpsUrl(it) }
        ) {
            null
        } else {
            Manifest(
                versionCode = vc,
                versionName = j.optString("versionName", ""),
                apkUrl = url,
                sha256 = sha,
                notes = j.optString("notes", ""),
                minVersionCode = j.optInt("minVersionCode", 0),
                publishedAt = j.optString("publishedAt", ""),
                apkMirrors = mirrors,
            )
        }
    } catch (e: Exception) {
        null
    }

    /** true, если манифест описывает более новую версию, чем установленная. */
    fun isNewer(m: Manifest): Boolean = m.versionCode > currentVersionCode()

    // ---------------- R300 «СТЕНА»: СТОП-КРАН ВЕРСИЙ ----------------

    /** R300: СТОП-КРАН. Манифест несёт minVersionCode — минимально допустимую
     *  версию клиента. Если установленная версия НИЖЕ — у старой сборки найден
     *  фатальный дефект (урок 05.10: версии до vc313 рождали «мёртвые» ордера
     *  Б4 по протухшим уровням): контур глохнет к событиям и движок не создаёт
     *  авто-ордера до обновления. Поле minVersionCode парсилось с R209, но
     *  нигде не исполнялось — инфраструктура стоп-крана ждала этого фикса.
     *  Fail-safe: манифест недоступен → состояние НЕ меняется (ни включение,
     *  ни снятие на слепой сети — только свежим манифестом). */
    @Volatile var killSwitchActive: Boolean = false
        private set
    @Volatile var killSwitchMinCode: Int = 0
        private set
    private var killCheckedAtMs: Long = 0L
    private const val KILL_CHECK_PERIOD_MS = 10 * 60_000L

    /** Плановое обновление стоп-крана из манифеста (троттлинг 10 мин;
     *  зовётся из ScannerLoop после прохода сканера). */
    suspend fun refreshKillSwitch(nowMs: Long) {
        if (nowMs - killCheckedAtMs < KILL_CHECK_PERIOD_MS) return
        killCheckedAtMs = nowMs
        when (val r = fetchManifest(DEFAULT_MANIFEST_URL)) {
            is CheckResult.Available -> {
                val kill = r.manifest.minVersionCode > currentVersionCode()
                killSwitchMinCode = r.manifest.minVersionCode
                com.cryptobot.app.Platform.killSwitchMinCode = killSwitchMinCode
                if (kill != killSwitchActive) {
                    killSwitchActive = kill
                    com.cryptobot.app.Platform.killSwitchActive = kill
                    Log.w(TAG, "R300 стоп-кран: active=$kill " +
                        "(minVersionCode=${r.manifest.minVersionCode}, наша=${currentVersionCode()})")
                }
            }
            else -> Unit   // сеть слепа — состояние сохраняется
        }
    }

    /** Тестовый крюк (JVM-тесты не ходят в сеть). */
    internal fun setKillSwitchForTests(active: Boolean, minCode: Int) {
        killSwitchActive = active; killSwitchMinCode = minCode
        com.cryptobot.app.Platform.killSwitchActive = active
        com.cryptobot.app.Platform.killSwitchMinCode = minCode
    }
}
