package com.cryptobot.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager

/** Android-клиент: viewer и пульт VPS. Торговых фоновых циклов здесь нет. */
class CryptoBotApp : Application() {

    companion object {
        lateinit var instance: CryptoBotApp
            private set

        const val CRASH_FILE = "last_crash.txt"

        fun crashFile(): java.io.File =
            java.io.File(instance.getExternalFilesDir(null) ?: instance.filesDir, CRASH_FILE)

        fun consumeCrashReport(): String? = runCatching {
            val f = crashFile()
            if (!f.exists()) return null
            val txt = f.readText()
            f.delete()
            txt.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    override fun onCreate() {
        super.onCreate()
        // Флаг строго до первого менеджера: общее engine-core переводится в режим
        // зеркала, а старые телефонные состояния не восстанавливают торговлю.
        Platform.serverViewerMode = true
        instance = this
        Platform.prefsFactory = { com.cryptobot.app.data.PrefsAndroid.from(applicationContext) }
        Platform.ihgPeek = {
            com.cryptobot.app.engine.Ihg3Manager.peek()?.simPortfolio?.value?.let { sp ->
                Platform.IhgPeekSnap(sp.equity, sp.available, sp.marginUsed, sp.positions, sp.tsMs)
            }
        }
        Platform.filesDir = applicationContext.filesDir
        Platform.scoutPush = { alert ->
            com.cryptobot.app.scout.ScoutPush.notify(applicationContext, alert)
        }
        installCrashHandler()

        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel("signals", "Торговые сигналы", NotificationManager.IMPORTANCE_HIGH)
        )
        nm.createNotificationChannel(
            NotificationChannel("scout_entries", "Скаут: точки входа", NotificationManager.IMPORTANCE_HIGH)
        )

        val prefs = Platform.prefs()
        prefs.gridBotsWereRunning = false
        prefs.actaBotsWereRunning = false
        prefs.liveTradingEnabled = false
        prefs.brainLive = false

        // Read-only аккаунт Bybit использует те же безопасные платформенные колбэки.
        com.cryptobot.app.bybit.BybitApi.persistedHedgeModeHint = prefs.hedgeModeHint
        com.cryptobot.app.bybit.BybitApi.hedgeModeHintPersistor = { prefs.hedgeModeHint = it }
        com.cryptobot.app.bybit.BybitApi.fatalEventListener =
            com.cryptobot.app.bybit.BybitApi.FatalEventListener { retCode, _, _ ->
                if (retCode == 10003) prefs.liveTradingEnabled = false
            }
        com.cryptobot.app.remote.RemotePanel.init(this)
    }

    private fun installCrashHandler() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, err ->
            runCatching {
                val ver = runCatching {
                    val pi = packageManager.getPackageInfo(packageName, 0)
                    "${pi.versionName} (${androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(pi)})"
                }.getOrDefault("?")
                val ts = java.text.SimpleDateFormat("dd.MM.yyyy HH:mm:ss", java.util.Locale.US)
                    .format(java.util.Date())
                val sb = StringBuilder()
                    .append("CryptoBot — серверный viewer, версия ").append(ver).append('\n')
                    .append("Время: ").append(ts).append('\n')
                    .append("Поток: ").append(thread.name).append("\n\n")
                    .append(android.util.Log.getStackTraceString(err))
                crashFile().writeText(sb.toString())
                android.util.Log.e("CryptoBotCrash", sb.toString())
            }
            prev?.uncaughtException(thread, err) ?: kotlin.system.exitProcess(10)
        }
    }
}
