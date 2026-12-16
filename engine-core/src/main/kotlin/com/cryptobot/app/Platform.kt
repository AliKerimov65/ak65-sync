package com.cryptobot.app

import com.cryptobot.app.data.Prefs

/**
 * R421 «ENGINE-CORE»: платформенный мост. Ядро (капсулы, зеркала) ничего
 * не знает про Android Context — оно получает платформенные сервисы
 * через этот объект, а платформа регистрирует их при старте:
 *   Android: CryptoBotApp.onCreate -> PrefsAndroid.from(context) + ihgPeek
 *   Server:  HeadlessMain          -> JsonKvStore-файлы, ihgPeek = null
 */
object Platform {

    /** Снимок зеркала IHG для WalletMirror (app-поставщик Ihg3Manager). */
    data class IhgPeekSnap(
        val equity: Double,
        val available: Double,
        val marginUsed: Double,
        val positions: Int,
        val tsMs: Long,
    )

    @Volatile var prefsFactory: (() -> Prefs)? = null

    /** Поставщик снимка IHG-зеркала; на сервере до портирования IHG — null. */
    @Volatile var ihgPeek: (() -> IhgPeekSnap?)? = null

    fun prefs(): Prefs =
        prefsFactory?.invoke() ?: error("Platform.prefsFactory не инициализирован (нет регистрации платформы)")
}
