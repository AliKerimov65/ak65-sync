package com.cryptobot.app.engine

import com.cryptobot.app.data.Prefs

/**
 * R360 «ПОЛНЫЙ СБРОС СТАТИСТИКИ КОНТУРА ALGO».
 *
 * Контур уходит в SIM-переквалификацию (после фикса SIM-капитала): все
 * измерительные агрегаты обязаны начаться с чистого листа, иначе старая
 * (сентябрьская, убыточная) статистика отравит дайджесты и будущие замеры.
 *
 * Одноразовая версионная миграция — образец: migrateActaBrainStatisticsIfNeeded
 * (запись «СБРОС_СТАТИСТИКИ» в журнале АЦТА). Сброс НЕ трогает: ордера/позиции
 * (это состояние, а не статистика), настройки риска и блоков, API-ключи,
 * казну/статистику чужих контуров (ACTA, IHG).
 *
 * Покрывает: журнал контура + дневные счётчики (AlgoContourJournal),
 * журнал движка авто-исполнения (scan_events), аудит эффективности ордеров
 * (effect_*), замер судьбы лимитных входов Б1 (B1FillStats), фазы монет
 * (scanner_phases_json), дедуп-статусы наблюдения (scout_watch_states_json).
 * R401: диспетчер капитала и EV-кэш клеток демонтированы вместе с
 * маршрутизатором — их сброс изъят.
 */
object AlgoStatsReset {

    const val RESET_VERSION = 360

    /**
     * Выполнить сброс, если текущая установленная версия ниже [RESET_VERSION].
     * Идемпотентно: повторные вызовы — немедленный возврат. Вызывать ДО
     * загрузки буферов (attach журнала / restore B1FillStats в init движка).
     *
     * @return true, если сброс реально выполнен (для тестов/логики старта).
     */
    @Synchronized
    fun runIfNeeded(prefs: Prefs): Boolean {
        if (prefs.algoStatsResetDoneVersion >= RESET_VERSION) return false
        prefs.algoStatsResetDoneVersion = RESET_VERSION

        // 1) персистентные ключи статистики
        prefs.clearAlgoStatsKeys()

        // 2) внутрипроцессные зеркала (движок мог ещё не инициализироваться —
        //    тогда чистка здесь ни к чему не приведёт, а restore() на старте
        //    просто прочитает уже пустые ключи)
        runCatching { B1FillStats.reset() }
        runCatching { AlgoContourJournal.clearAll() }

        // 3) аудируемая отметка (после clearAll — строка переживёт сброс)
        AlgoContourJournal.log("СБРОС_СТАТИСТИКИ", "—",
            "одноразовая миграция R360: журналы контура/движка, дневные счётчики, " +
            "effect-аудит, B1FillStats, фазы монет, scout-состояния обнулены; " +
            "позиции, настройки риска и API-ключи не затронуты")
        return true
    }
}
