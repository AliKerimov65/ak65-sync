package com.cryptobot.app.headless

import com.cryptobot.app.Platform
import com.cryptobot.app.capsule.B1Capsule
import com.cryptobot.app.capsule.B2Capsule
import com.cryptobot.app.capsule.B3Capsule
import com.cryptobot.app.capsule.B4Capsule
import com.cryptobot.app.data.JsonKvStore
import com.cryptobot.app.data.Prefs
import com.cryptobot.app.data.TrafficMeter
import com.cryptobot.app.engine.ActaBotManager
import com.cryptobot.app.engine.ActaBrainManager
import com.cryptobot.app.engine.Ihg3Manager
import com.cryptobot.app.engine.Ihg1Manager
import com.cryptobot.app.engine.ScannerOrderEngine
import java.io.File
import java.time.Instant

/**
 * R421/R422 «ENGINE-CORE»: headless-раннер ВСЕХ контуров — сервер 24/7,
 * смартфон становится пультом. SIM-only: приватные ключи Bybit не нужны
 * (контуры читают публичные данные mainnet), состояние — JSON-файлы
 * в <workDir>/state, лог — stdout (systemd journal) + log/headless.log,
 * журналы движков (advisor/trajectory) — <workDir>/journal.
 *
 * Паритет с Android-версией по построению: те же контуры, те же
 * Prefs-ключи, тот же Bybit REST/WS клиент. Поведение не менялось —
 * меняется только платформа хранения и точка входа.
 *
 * Скаут (ScoutWatcher) на сервере не стартует: его сайзинг требует
 * приватные read-only ключи, которых на SIM-сервере нет по доктрине.
 */
private fun logLine(logDir: File, msg: String) {
    val line = "${Instant.now()} $msg"
    println(line)
    runCatching {
        logDir.mkdirs()
        File(logDir, "headless.log").appendText(line + "\n")
    }
}

fun main(args: Array<String>) {
    val workDir = File(args.firstOrNull() ?: "/opt/cryptobot")
    val stateDir = File(workDir, "state")
    val logDir = File(workDir, "log")

    // Один Prefs/JsonKvStore на весь сервер: отдельные кэши одного plain.json
    // могли вернуть удалённое legacy-состояние после записи новой конфигурации.
    val sharedPrefs = Prefs(
        JsonKvStore(File(stateDir, "secure.json")),
        JsonKvStore(File(stateDir, "plain.json")),
    )
    Platform.prefsFactory = { sharedPrefs }
    // Журналы движков (advisor.jsonl / trajectory.jsonl / модель советника)
    val journalDir = File(workDir, "journal").apply { mkdirs() }
    Platform.filesDir = journalDir
    // IHG-зеркало для WalletMirror — тот же провайдер, что на Android
    Platform.ihgPeek = {
        Ihg3Manager.peek()?.simPortfolio?.value?.let { sp ->
            Platform.IhgPeekSnap(sp.equity, sp.available, sp.marginUsed, sp.positions, sp.tsMs)
        }
    }

    val prefs = Platform.prefs()
    TrafficMeter.init()
    // Рынок всегда MAINNET (R416): setEnvironment внутри пингует MAINNET жёстко.
    // prefs.environment (торговая среда) на headless не используется: контуры
    // SIM-only, приватных вызовов нет, вся публичная лента и так MAINNET.
    // Явный MAINNET здесь — чтобы лог не печатал дефолтный TESTNET из свежего
    // plain.json и не вводил в заблуждение при разборе инцидентов.
    com.cryptobot.app.bybit.LivePriceFeed.setEnvironment(com.cryptobot.app.bybit.BybitEnv.MAINNET)

    logLine(logDir, "HEADLESS-СТАРТ workDir=${workDir.absolutePath} контуры Б1=${prefs.b1CapsuleEnabled} Б2=${prefs.b2cEnabled} Б3=${prefs.b3cEnabled} Б4=${prefs.b4cEnabled} рынок=MAINNET (SIM-only)")

    B1Capsule.ensureLoop()
    B2Capsule.ensureLoop()
    B3Capsule.ensureLoop()
    B4Capsule.ensureLoop()
    // Оркестраторы: восстановление только живого риска (семантика TradingService)
    runCatching { ScannerOrderEngine.get().resumeTracking() }
        .onFailure { logLine(logDir, "ВНИМАНИЕ: ScannerOrderEngine.resumeTracking упал: ${it.javaClass.simpleName}: ${it.message}") }
    runCatching { Ihg3Manager.get().resumeIfNeeded() }
        .onFailure { logLine(logDir, "ВНИМАНИЕ: Ihg3Manager.resumeIfNeeded упал: ${it.javaClass.simpleName}: ${it.message}") }
    runCatching { Ihg1Manager.get().resumeIfNeeded() }
        .onFailure { logLine(logDir, "ВНИМАНИЕ: Ihg1Manager.resumeIfNeeded упал: ${it.javaClass.simpleName}: ${it.message}") }
    runCatching { ActaBotManager.get().resumeIfNeeded() }
        .onFailure { logLine(logDir, "ВНИМАНИЕ: ActaBotManager.resumeIfNeeded упал: ${it.javaClass.simpleName}: ${it.message}") }
    // R271: контур дирижёра — автостарт по настройке (семантика TradingService)
    if (prefs.brainAutostart) runCatching { ActaBrainManager.get() }
        .onFailure { logLine(logDir, "ВНИМАНИЕ: ActaBrainManager.get упал: ${it.javaClass.simpleName}: ${it.message}") }

    // R422 «ПУЛЬТ»: мини-панель на 127.0.0.1:8080 (наружу — Cloudflare Tunnel)
    runCatching { PanelServer.start(workDir) { msg -> logLine(logDir, msg) } }
        .onFailure { logLine(logDir, "ВНИМАНИЕ: панель не поднялась: ${it.javaClass.simpleName}: ${it.message}") }

    Runtime.getRuntime().addShutdownHook(Thread {
        logLine(logDir, "HEADLESS-СТОП (shutdown hook)")
    })

    logLine(logDir, "HEADLESS-ГОТОВ: контуры запущены, процесс дежурит")
    kotlinx.coroutines.runBlocking { kotlinx.coroutines.awaitCancellation() }
}
