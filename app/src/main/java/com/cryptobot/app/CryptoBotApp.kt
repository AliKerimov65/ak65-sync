package com.cryptobot.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import com.cryptobot.app.data.Prefs
import com.cryptobot.app.service.TradingService

class CryptoBotApp : Application() {

    companion object {
        lateinit var instance: CryptoBotApp
            private set

        /** Имя файла последнего краша (app-private external, доступен из Termux/файлового менеджера). */
        const val CRASH_FILE = "last_crash.txt"

        /** Файл последнего краша или null. */
        fun crashFile(): java.io.File =
            java.io.File(instance.getExternalFilesDir(null) ?: instance.filesDir, CRASH_FILE)

        /**
         * R31: прочитать и УДАЛИТЬ сохранённый краш-репорт (показывается один раз
         * на главном экране после перезапуска). null — краша не было.
         */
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
        // R427 «Б2-ВЬЮВЕР»: флаг строго ДО первого менеджера — старые телефонные
        // состояния не имеют права восстановить торговый цикл.
        Platform.serverViewerMode = true
        instance = this
        // R421 «ENGINE-CORE»: регистрация платформы для JVM-ядра (капсулы/зеркала)
        Platform.prefsFactory = { com.cryptobot.app.data.PrefsAndroid.from(applicationContext) }
        Platform.ihgPeek = {
            com.cryptobot.app.engine.Ihg3Manager.peek()?.simPortfolio?.value?.let { sp ->
                Platform.IhgPeekSnap(sp.equity, sp.available, sp.marginUsed, sp.positions, sp.tsMs)
            }
        }
        // R422: каталог журналов движков и пуш-канал скаута — Android-реализации
        Platform.filesDir = applicationContext.filesDir
        Platform.scoutPush = { alert ->
            com.cryptobot.app.scout.ScoutPush.notify(applicationContext, alert)
        }
        installCrashHandler()   // R31: до любой работы — ловим всё
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel("signals", "Торговые сигналы", NotificationManager.IMPORTANCE_HIGH)
        )
        // R96: алерты «Оценки монеты» — пойманные точки входа (вкладка Bybit)
        nm.createNotificationChannel(
            NotificationChannel("scout_entries", "Скаут: точки входа",
                NotificationManager.IMPORTANCE_HIGH)
        )
        // Б2: телефонный скаут не дежурит; сервер — единственный двигатель.
        if (!Platform.serverViewerMode) com.cryptobot.app.scout.ScoutWatcher.ensureLoop()
        val prefs = Platform.prefs()
        if (Platform.serverViewerMode) {
            prefs.gridBotsWereRunning = false
            prefs.actaBotsWereRunning = false
            prefs.liveTradingEnabled = false
            prefs.brainLive = false
            runCatching { stopService(android.content.Intent(this, TradingService::class.java)) }
            runCatching { com.cryptobot.app.service.WatchdogWorker.unschedule(this) }
            com.cryptobot.app.remote.RemotePanel.init(this)
        }
        // R384 «УЧЁТ ТРАФИКА»: по-контурный счётчик сети — накопители с диска
        // + петля персиста (раз в 30 с при изменениях)
        com.cryptobot.app.data.TrafficMeter.init()
        // R162: криминалистика перезапуска — ДО любых восстановлений, пока свежи
        // артефакты предыдущего процесса (пульс, краш-файл)
        runCatching { forensicsOnStart(prefs) }
        // Поток живых цен должен соответствовать выбранной среде Bybit
        com.cryptobot.app.bybit.LivePriceFeed.setEnvironment(prefs.environment)
        // R75: обвязка глобальных колбэков BybitApi переехала сюда из удалённого
        // старого торгового движка v1–v3 (TradingEngine):
        //  - персистентность подсказки режима позиций (хедж/односторонний);
        //  - фатальная ошибка ключа (retCode=10003) → LIVE выключается.
        com.cryptobot.app.bybit.BybitApi.persistedHedgeModeHint = prefs.hedgeModeHint
        com.cryptobot.app.bybit.BybitApi.hedgeModeHintPersistor = { prefs.hedgeModeHint = it }
        com.cryptobot.app.bybit.BybitApi.fatalEventListener =
            com.cryptobot.app.bybit.BybitApi.FatalEventListener { retCode, _, _ ->
                if (retCode == 10003) prefs.liveTradingEnabled = false
            }
        // Если до завершения процесса работали боты — поднимаем сервис обратно.
        // В Б2 shouldRestore дополнительно закрыт флагом serverViewerMode.
        if (TradingService.shouldRestore(prefs)) {
            TradingService.start(this)
        }
        // R401 «ЗАЧИСТКА»: восстановление снапшота сигналов удалено вместе
        // с SignalStore/SignalStorePersist — общий сканер демонтирован,
        // карточек сигналов больше нет (капсулы автономны).
        // R66: снапшоты результатов сканирования с 5м-графиком (TTL 1 ч, R72)
        // восстанавливаем при старте — вкладка AlgoTrading показывает их сразу
        // R401 «ЗАЧИСТКА»: маршрутизатор (дремлющий архив опыта) демонтирован
        // вместе с общим сканером — входящих событий у него не было.
        // R385 «Б2-КАПСУЛА»: автономный контур Блока 2 «Скальпер» — свой
        // датчик (5м ИГНИЦИЯ)/мозг/исполнитель/журнал/рубильник; наследник
        // B2SignalProvider (R210), общий сканер и движок ордеров не участвуют
        if (!Platform.serverViewerMode) {
            com.cryptobot.app.capsule.B2Capsule.ensureLoop()
            // R382 «Б1-КАПСУЛА»: автономный контур Блока 1 — свой датчик/мозг/
            // журнал/рубильник, никаких связей с общим сканером и движком ордеров
            com.cryptobot.app.capsule.B1Capsule.ensureLoop()
            // R386 «Б3-КАПСУЛА»: автономный контур Блока 3 «Разворотный скальпер»
            // (R1/R2/R3, ReversalCore) — свой датчик/мозг/исполнитель/журнал/
            // рубильник; R280: авто-вход REAL заблокирован, SIM копит замер
            com.cryptobot.app.capsule.B3Capsule.ensureLoop()
            // R387 «Б4-КАПСУЛА»: автономный контур Блока 4 «Лимитник» (замер
            // R283) — свой тиковый дозор свипов/мозг/исполнитель/журнал/рубильник;
            // ScannerLoop снят с дежурства, WS-шланг вселенной упразднён
            com.cryptobot.app.capsule.B4Capsule.ensureLoop()
        }
    }

    /**
     * R162: криминалистика перезапусков. На старте процесса различаем четыре сценария:
     *  - есть last_crash.txt → ПАДЕНИЕ (необработанное исключение; стек покажет диалог);
     *  - версия сменилась с прошлого запуска → ОБНОВЛЕНИЕ APK (R166 П4): процесс
     *    снят пакетным менеджером при инсталляции — это НЕ OOM/энергосбережение;
     *  - краша нет, но пульс (менеджер пишет каждые ~30 с) был жив ≤3 мин назад →
     *    процесс СНЯТ СИСТЕМОЙ (OOM-killer/энергосбережение) — код не падал;
     *  - иначе → первый запуск либо штатное давнее завершение.
     * Вердикт пишется в Prefs (карточка «Энергосбережение и живучесть» в «Настройке»)
     * и строкой в restart_forensics.txt, который попадает в сводный экспорт журналов.
     */
    private fun forensicsOnStart(prefs: Prefs) {
        val now = System.currentTimeMillis()
        val lastHb = prefs.lastHeartbeatMs
        val ageSec = if (lastHb > 0) (now - lastHb) / 1000 else -1L
        val crashed = crashFile().exists()
        val pm = getSystemService(POWER_SERVICE) as android.os.PowerManager
        val battFree = pm.isIgnoringBatteryOptimizations(packageName)
        // R166 (П4): смена версии между пульсом и стартом — установка APK:
        // пакетный менеджер снимает процесс при обновлении, это НЕ OOM
        val ver = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrDefault("?")
        val prevVer = prefs.lastRunVersionName
        val updated = prevVer.isNotBlank() && prevVer != "?" && ver != "?" && prevVer != ver
        val verdict = when {
            crashed -> "🔴 ПАДЕНИЕ: предыдущий процесс умер с исключением — стек в last_crash.txt (показан диалогом)"
            updated -> "🔄 ОБНОВЛЕНИЕ APK: v" + prevVer + " → v" + ver +
                " — прежний процесс снят установщиком, а не системой/ОЗУ (R166)"
            ageSec in 0..180 -> "⚠ СНЯТИЕ СИСТЕМОЙ: пульс был жив " + ageSec +
                " с до старта, краш-отчёта нет — процесс убит системой/нехваткой ОЗУ, а не падением кода"
            else -> "ℹ СТАРТ: первый запуск или штатное давнее завершение (пульс старше 3 мин либо отсутствует)"
        }
        prefs.lastRestartVerdict = verdict
        prefs.lastRunVersionName = ver
        val ts = java.text.SimpleDateFormat("dd.MM.yyyy HH:mm:ss", java.util.Locale.US)
            .format(java.util.Date(now))
        val line = ts + " | v" + ver + " | " + verdict + " | батарея: " +
            (if (battFree) "оптимизация ВЫКЛ ✅" else "оптимизация ВКЛ ⚠")
        val f = java.io.File(getExternalFilesDir(null) ?: filesDir, "restart_forensics.txt")
        val old = if (f.exists()) f.readText() else ""
        f.writeText((old + line).lines().filter { it.isNotBlank() }.takeLast(200)
            .joinToString("\n") + "\n")
    }

    /**
     * R31: глобальный перехват необработанных исключений.
     * До того как система убьёт процесс, полный стек-трейс пишется в
     * [CRASH_FILE]; при следующем запуске отчёт показывается диалогом на
     * главном экране (MainActivity), чтобы пользователь мог прислать его
     * разработчику. После записи управление передаётся прежнему обработчику
     * (системное поведение краша сохраняется).
     */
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
                    .append("CryptoBot — Bybit Auto, версия ").append(ver).append('\n')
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
