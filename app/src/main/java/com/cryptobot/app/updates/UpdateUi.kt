package com.cryptobot.app.updates

import android.content.Context
import android.util.Log
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.cryptobot.app.data.Prefs
import com.cryptobot.app.data.PrefsAndroid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * R209: Контроллер автообновления + баннер поверх контента вкладок.
 *
 * Жизненный цикл: авто-проверка при запуске и каждый час внутри сессии (R243,
 * отключаемо в настройках) -> AVAILABLE (баннер «Скачать/Скрыть») -> DOWNLOADING
 * (прогресс) -> READY («Установить»). R243: АВТОскачивание при найденной версии
 * (updateAutoDownload) и АВТОзапуск системного установщика один раз на версию
 * (updateAutoInstall) — финальное подтверждение всегда за пользователем: это
 * диалог ОС, обойти его без root невозможно. Установку и контроль подписи
 * выполняет системный установщик Android; клиент проверяет SHA-256 из манифеста.
 * «Скрыть» гасит баннер до следующего versionCode (updateDismissedCode).
 * Ошибки авто-проверки тихие (не мешают работе); ошибки ручной проверки/загрузки
 * показываются в баннере и в настройках.
 */
class UpdateController(private val context: Context) {

    enum class Phase { IDLE, CHECKING, AVAILABLE, DOWNLOADING, READY, ERROR }

    var phase by mutableStateOf(Phase.IDLE); private set
    var manifest by mutableStateOf<UpdateChecker.Manifest?>(null); private set
    var progress by mutableIntStateOf(0); private set
    var errorMsg by mutableStateOf(""); private set
    var lastCheckText by mutableStateOf<String?>(null); private set

    private val prefs = PrefsAndroid.from(context)

    fun autoCheckEnabled(): Boolean = prefs.updateAutoCheck

    /** Авто-проверка при старте: троттл 6 часов, ошибки молчат. */
    fun maybeAutoCheck(scope: CoroutineScope) {
        if (!prefs.updateAutoCheck) return
        if (System.currentTimeMillis() - prefs.updateLastCheckMs < AUTO_INTERVAL_MS) return
        if (phase != Phase.IDLE) return
        check(scope, manual = false)
    }

    fun check(scope: CoroutineScope, manual: Boolean) {
        if (phase == Phase.CHECKING || phase == Phase.DOWNLOADING) return
        phase = Phase.CHECKING
        scope.launch {
            prefs.updateLastCheckMs = System.currentTimeMillis()
            when (val r = UpdateChecker.fetchManifest(prefs.updateManifestUrl)) {
                is UpdateChecker.CheckResult.Available -> {
                    if (UpdateChecker.isNewer(r.manifest)) {
                        manifest = r.manifest
                        lastCheckText = "Доступна версия ${r.manifest.versionName} " +
                            "(установлена ${UpdateChecker.currentVersionName()})"
                        val dismissed = prefs.updateDismissedCode == r.manifest.versionCode && !manual
                        phase = if (dismissed) Phase.IDLE else Phase.AVAILABLE
                        // R243: автоскачивание — версия найдена и не скрыта: качаем сразу,
                        // без тапа (скрытые версии автоскачивание уважает)
                        if (!dismissed && prefs.updateAutoDownload) download(scope)
                    } else {
                        phase = Phase.IDLE
                        lastCheckText = "Установлена последняя версия " +
                            UpdateChecker.currentVersionName()
                    }
                }
                is UpdateChecker.CheckResult.UpToDate -> {
                    phase = Phase.IDLE
                    lastCheckText = "Установлена последняя версия " +
                        UpdateChecker.currentVersionName()
                }
                is UpdateChecker.CheckResult.Error -> {
                    lastCheckText = "Ошибка проверки: ${r.message}"
                    if (manual) { phase = Phase.ERROR; errorMsg = r.message }
                    else phase = Phase.IDLE
                }
            }
        }
    }

    fun download(scope: CoroutineScope) {
        val m = manifest ?: return
        if (phase == Phase.DOWNLOADING) return
        phase = Phase.DOWNLOADING
        progress = 0
        scope.launch {
            // R243: перебор источников — основной URL, затем зеркала манифеста
            val sources = listOf(m.apkUrl) + m.apkMirrors
            var lastErr = "ошибка загрузки"
            var done = false
            for ((idx, src) in sources.withIndex()) {
                if (idx > 0) { progress = 0; Log.i("UpdateController", "источник ${idx + 1}/${sources.size}: $src") }
                when (val r = UpdateInstaller.download(context, src, m.sha256) { p -> progress = p }) {
                    is UpdateInstaller.DownloadResult.Ok -> {
                        phase = Phase.READY
                        done = true
                        // R243: АВТОзапуск установщика один раз на versionCode (диалог
                        // подтверждения — системный, один тап; без root иначе нельзя)
                        if (prefs.updateAutoInstall &&
                            prefs.updateAutoInstalledCode != m.versionCode &&
                            UpdateInstaller.canInstall(context)) {
                            prefs.updateAutoInstalledCode = m.versionCode
                            UpdateInstaller.install(context, r.file)
                        }
                        break
                    }
                    is UpdateInstaller.DownloadResult.Error -> lastErr = r.message
                }
            }
            if (!done) {
                phase = Phase.ERROR
                errorMsg = if (sources.size > 1) "все источники недоступны (${sources.size}): $lastErr"
                    else lastErr
            }
        }
    }

    /** Установка: если разрешения нет — открываем системную настройку источника. */
    fun install() {
        val f = UpdateInstaller.targetFile(context)
        if (!f.exists()) { phase = Phase.AVAILABLE; return }
        if (UpdateInstaller.canInstall(context)) UpdateInstaller.install(context, f)
        else UpdateInstaller.openInstallPermissionSettings(context)
    }

    /** Скрыть баннер до следующей версии. */
    fun dismiss() {
        manifest?.let { prefs.updateDismissedCode = it.versionCode }
        if (phase != Phase.DOWNLOADING) phase = Phase.IDLE
    }

    companion object {
        const val AUTO_INTERVAL_MS = 1L * 3_600_000L   // R243: проверка раз в час
    }
}

/** Шина доступа к контроллеру из настроек (создаётся один раз в Root()). */
object UpdateBus {
    var controller: UpdateController? = null
}

@Composable
fun UpdateBanner(controller: UpdateController, scope: CoroutineScope) {
    val phase = controller.phase
    if (phase == UpdateController.Phase.IDLE || phase == UpdateController.Phase.CHECKING) return
    val m = controller.manifest
    val accent = MaterialTheme.colorScheme.primary
    Surface(color = Color(0xFF161B22)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
            when (phase) {
                UpdateController.Phase.AVAILABLE -> {
                    Text(
                        "Доступно обновление ${m?.versionName ?: ""} " +
                            "(установлена ${UpdateChecker.currentVersionName()})",
                        color = accent, style = MaterialTheme.typography.titleSmall)
                    if (!m?.notes.isNullOrBlank()) {
                        Spacer(Modifier.height(2.dp))
                        Text(m!!.notes, color = Color(0xFF8B949E),
                            style = MaterialTheme.typography.bodySmall, maxLines = 3)
                    }
                    Spacer(Modifier.height(4.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { controller.download(scope) }) { Text("Скачать") }
                        Spacer(Modifier.width(8.dp))
                        TextButton(onClick = { controller.dismiss() }) {
                            Text("Скрыть", color = Color(0xFF8B949E))
                        }
                    }
                }
                UpdateController.Phase.DOWNLOADING -> {
                    Text("Загрузка обновления… ${controller.progress}%",
                        color = accent, style = MaterialTheme.typography.titleSmall)
                    Spacer(Modifier.height(6.dp))
                    LinearProgressIndicator(
                        progress = { controller.progress / 100f },
                        modifier = Modifier.fillMaxWidth().height(6.dp),
                    )
                }
                UpdateController.Phase.READY -> {
                    Text("Обновление ${m?.versionName ?: ""} готово к установке",
                        color = Color(0xFF3FB950), style = MaterialTheme.typography.titleSmall)
                    Text("Скачано автоматически, подпись и целостность проверены (SHA-256). " +
                        "Если системный установщик не открылся сам — нажмите «Установить»; " +
                        "подтверждение в диалоге ОС — один тап (R243).",
                        color = Color(0xFF8B949E), style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(4.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { controller.install() }) { Text("Установить") }
                        Spacer(Modifier.width(8.dp))
                        TextButton(onClick = { controller.dismiss() }) {
                            Text("Позже", color = Color(0xFF8B949E))
                        }
                    }
                }
                UpdateController.Phase.ERROR -> {
                    Text("Обновление: ${controller.errorMsg}",
                        color = Color(0xFFF85149), style = MaterialTheme.typography.titleSmall)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = {
                            if (controller.manifest != null) controller.download(scope)
                            else controller.check(scope, manual = true)
                        }) { Text("Повторить") }
                        Spacer(Modifier.width(8.dp))
                        TextButton(onClick = { controller.dismiss() }) {
                            Text("Закрыть", color = Color(0xFF8B949E))
                        }
                    }
                }
                else -> {}
            }
        }
    }
}
