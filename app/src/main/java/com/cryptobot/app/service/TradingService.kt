package com.cryptobot.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.cryptobot.app.MainActivity
import com.cryptobot.app.data.Prefs
import com.cryptobot.app.data.PrefsAndroid
import java.util.concurrent.TimeUnit

/**
 * Foreground Service — сердце автономности.
 * R75: единственный торговый контур приложения — боты по актуальным ТЗ:
 * IHG (вкладка «Боты»), АЦТА (вкладка «АЦТА») и сканер AlgoTrading (R86: три блока)
 * (вкладка AlgoTrading, ТЗ «антиманипуляция»). Старые движки (стратегий
 * v1–v3 и сигнальный RSI-бот v2) удалены полностью — они торговали тем же
 * аккаунтом параллельно и мешали каноническим алгоритмам.
 *
 * Дополнительная защита от «убийства» системой:
 *  - WatchdogWorker (WorkManager) поднимает сервис, если тот погиб;
 *  - BootReceiver перезапускает после перезагрузки/обновления приложения.
 */
class TradingService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (com.cryptobot.app.Platform.serverViewerMode) {
            isAlive = false
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_STOP -> {
                isAlive = false
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                WatchdogWorker.unschedule(this)
                return START_NOT_STICKY
            }
            else -> {
                startAsForeground()
                acquireWakeLock()
                isAlive = true
                // IHG/АЦТА-боты живут в том же сервисе — работают после закрытия UI
                // R305: исключение одного контура не должно ронять подъём остальных
                runCatching { com.cryptobot.app.engine.Ihg3Manager.get().resumeIfNeeded() }
                runCatching { com.cryptobot.app.engine.ActaBotManager.get().resumeIfNeeded() }
                // R271 (Б4): контур дирижёра — автостарт с сервисом при включённой
                // настройке (по умолчанию ON; одновременно не более двух монет)
                if (com.cryptobot.app.data.PrefsAndroid.from(this).brainAutostart)
                    com.cryptobot.app.engine.ActaBrainManager.get()
                // R34: ордера сканера — часовой сторож дедлайнов живёт в сервисе,
                // 15-минутный WatchdogWorker теперь добивает и просроченные тайм-стопы
                runCatching {
                    com.cryptobot.app.engine.ScannerOrderEngine.get().resumeTracking()
                }
                WatchdogWorker.schedule(this)
                return START_STICKY
            }
        }
    }

    private fun startAsForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(
            CHANNEL_ENGINE, "Торговый движок", NotificationManager.IMPORTANCE_LOW
        ))
        val pendingIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 1, Intent(this, TradingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ENGINE)
            .setContentTitle("CryptoBot активен")
            .setContentText("Движок торгует в фоне. Нажмите для открытия.")
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentIntent(pendingIntent)
            .addAction(0, "Остановить", stopIntent)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "cryptobot:engine").apply {
            setReferenceCounted(false)
            acquire(12 * 60 * 60 * 1000L) // 12 часов, продлевается рестартом сервиса
        }
    }

    override fun onDestroy() {
        isAlive = false
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "com.cryptobot.app.STOP"
        const val CHANNEL_ENGINE = "engine"
        const val NOTIF_ID = 1001

        /** Сервис жив (сторожу нужен простой признак вместо удалённого движка). */
        @Volatile var isAlive: Boolean = false
            private set

        fun start(context: Context) {
            if (com.cryptobot.app.Platform.serverViewerMode) return
            runCatching {
                val i = Intent(context, TradingService::class.java)
                if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i) else context.startService(i)
            } // из фона Android 12+ может отклонить запуск — Watchdog поднимет сервис позже
        }

        fun stop(context: Context) {
            context.startService(Intent(context, TradingService::class.java).setAction(ACTION_STOP))
        }

        /** Восстанавливать сервис только если пользователь явно запускал ботов (fail-closed). */
        fun shouldRestore(prefs: Prefs): Boolean =
            !com.cryptobot.app.Platform.serverViewerMode &&
                (prefs.gridBotsWereRunning || prefs.actaBotsWereRunning)
    }
}

/** Сторож: каждые 15 минут проверяет, что движок жив, и поднимает сервис при необходимости. */
class WatchdogWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        val prefs = PrefsAndroid.from(applicationContext)
        if (TradingService.shouldRestore(prefs) && !TradingService.isAlive) {
            TradingService.start(applicationContext)
        }
        return Result.success()
    }

    companion object {
        private const val WORK_NAME = "engine_watchdog"

        fun schedule(context: Context) {
            val req = PeriodicWorkRequestBuilder<WatchdogWorker>(15, TimeUnit.MINUTES).build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, req)
        }

        fun unschedule(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
        }
    }
}

/** Автозапуск после перезагрузки устройства или обновления приложения. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED ||
            intent.action == Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            val prefs = PrefsAndroid.from(context)
            if (TradingService.shouldRestore(prefs)) {
                TradingService.start(context)
            }
        }
    }
}
