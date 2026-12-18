package com.cryptobot.app.engine

import com.cryptobot.app.Platform

import com.cryptobot.app.data.Prefs

/** Один путь снимка IHG-3; запись подтверждается commit, legacy отвергается. */
class Ihg3Persister() {
    private val prefs = Platform.prefs()

    /** Последний барьер: дефект сериализации не должен отменять coroutine всего бота. */
    fun save(state: Ihg3State): Boolean =
        runCatching { prefs.saveIhg3State(state.botId, ihg3StateToJson(state)) }.getOrDefault(false)

    fun load(config: Ihg3Config): Ihg3State? = prefs.loadIhg3State(config.id)?.let { raw ->
        runCatching { ihg3StateFromJson(raw, config.paperEquityUsdt) }.getOrNull()
    }

    fun wasRunning(config: Ihg3Config): Boolean =
        prefs.loadIhg3State(config.id)?.let(::ihg3RunningFlag) == true

    fun delete(botId: String) = prefs.deleteIhg3State(botId)
}
