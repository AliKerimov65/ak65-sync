package com.cryptobot.app.headless

import com.cryptobot.app.Platform
import com.cryptobot.app.capsule.B2Capsule
import com.cryptobot.app.capsule.B3Capsule
import com.cryptobot.app.capsule.B4Capsule
import com.cryptobot.app.data.JsonKvStore
import com.cryptobot.app.data.Prefs
import com.cryptobot.app.data.TrafficMeter
import java.io.File
import java.time.Instant

/**
 * R421 «ENGINE-CORE»: headless-раннер контуров Б2/Б3/Б4 — сервер 24/7,
 * смартфон становится пультом. SIM-only: приватные ключи Bybit не нужны
 * (контуры читают публичные данные mainnet), состояние — JSON-файлы
 * в <workDir>/state, лог — stdout (systemd journal) + log/headless.log.
 *
 * Паритет с Android-версией по построению: те же капсулы, те же
 * Prefs-ключи, тот же Bybit REST/WS клиент. Поведение не менялось —
 * меняется только платформа хранения и точка входа.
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

    Platform.prefsFactory = {
        Prefs(
            JsonKvStore(File(stateDir, "secure.json")),
            JsonKvStore(File(stateDir, "plain.json")),
        )
    }
    Platform.ihgPeek = null // IHG-оркестратор — следующая итерация переноса

    val prefs = Platform.prefs()
    TrafficMeter.init()
    // Рынок всегда MAINNET (R416): setEnvironment внутри пингует MAINNET жёстко.
    // prefs.environment (торговая среда) на headless не используется: контуры
    // SIM-only, приватных вызовов нет, вся публичная лента и так MAINNET.
    // Явный MAINNET здесь — чтобы лог не печатал дефолтный TESTNET из свежего
    // plain.json и не вводил в заблуждение при разборе инцидентов.
    com.cryptobot.app.bybit.LivePriceFeed.setEnvironment(com.cryptobot.app.bybit.BybitEnv.MAINNET)

    logLine(logDir, "HEADLESS-СТАРТ workDir=${workDir.absolutePath} контуры Б2=${prefs.b2cEnabled} Б3=${prefs.b3cEnabled} Б4=${prefs.b4cEnabled} рынок=MAINNET (SIM-only)")

    B2Capsule.ensureLoop()
    B3Capsule.ensureLoop()
    B4Capsule.ensureLoop()

    Runtime.getRuntime().addShutdownHook(Thread {
        logLine(logDir, "HEADLESS-СТОП (shutdown hook)")
    })

    logLine(logDir, "HEADLESS-ГОТОВ: контуры запущены, процесс дежурит")
    kotlinx.coroutines.runBlocking { kotlinx.coroutines.awaitCancellation() }
}
