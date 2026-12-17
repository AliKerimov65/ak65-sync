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

    /**
     * Android работает только как вьювер серверного движка (R427, Б2).
     * Устанавливается приложением ДО создания любого менеджера: локальные
     * торговые циклы, восстановление риска и фоновые капсулы в этом режиме
     * запрещены. На VPS всегда false.
     */
    @Volatile var serverViewerMode: Boolean = false

    /** Снимок зеркала IHG для WalletMirror (app-поставщик Ihg3Manager). */
    data class IhgPeekSnap(
        val equity: Double,
        val available: Double,
        val marginUsed: Double,
        val positions: Int,
        val tsMs: Long,
    )

    @Volatile var prefsFactory: (() -> Prefs)? = null

    /** Поставщик снимка IHG-зеркала; null — зеркало пустое. */
    @Volatile var ihgPeek: (() -> IhgPeekSnap?)? = null

    /**
     * Каталог внутренних файлов движка (журналы advisor.jsonl / trajectory.jsonl,
     * модель советника). Android: context.filesDir; Server: <workDir>/journal.
     */
    @Volatile var filesDir: java.io.File? = null

    fun requireFilesDir(): java.io.File =
        filesDir ?: error("Platform.filesDir не инициализирован (нет регистрации платформы)")

    /** Пуш-уведомление скаута (Android-реализация; на сервере null — алерт живёт в StateFlow). */
    @Volatile var scoutPush: ((com.cryptobot.app.scout.EntryAlert) -> Unit)? = null

    /**
     * Kill-switch обновлений (R209): UpdateChecker (app) зеркалит сюда состояние
     * из манифеста; движки читают. На сервере всегда false/0 (обновлений нет).
     */
    @Volatile var killSwitchActive: Boolean = false
    @Volatile var killSwitchMinCode: Int = 0

    fun prefs(): Prefs =
        prefsFactory?.invoke() ?: error("Platform.prefsFactory не инициализирован (нет регистрации платформы)")
}
