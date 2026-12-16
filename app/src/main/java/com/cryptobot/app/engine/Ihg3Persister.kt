package com.cryptobot.app.engine

import android.content.Context
import com.cryptobot.app.data.Prefs
import com.cryptobot.app.data.PrefsAndroid

/** Один путь снимка IHG-3; запись подтверждается commit, legacy отвергается. */
class Ihg3Persister(context: Context) {
    private val prefs = PrefsAndroid.from(context.applicationContext)

    /** Последний барьер: дефект сериализации не должен отменять coroutine всего бота. */
    fun save(state: Ihg3State): Boolean =
        runCatching { prefs.saveIhg3State(state.botId, ihg3StateToJson(state)) }.getOrDefault(false)

    fun load(config: Ihg3Config): Ihg3State? = prefs.loadIhg3State(config.id)?.let { raw ->
        runCatching { ihg3StateFromJson(raw, config.paperEquityUsdt) }.getOrNull()
    }

    fun delete(botId: String) = prefs.deleteIhg3State(botId)
}
