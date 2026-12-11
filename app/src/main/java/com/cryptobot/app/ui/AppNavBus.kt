package com.cryptobot.app.ui

import androidx.compose.runtime.mutableStateOf

/**
 * Шина навигации/предзаполнения между экранами.
 * R101: канал предзаполнения IHG из сканера сигналов (R61) удалён — бот IHG
 * связан исключительно с персональными заданиями IhgTaskScanner;
 * запрос вкладки (requestedTab) и предзаполнение АЦТА (R92) сохранены.
 */
object AppNavBus {
    /** Запрошенная вкладка нижней навигации по её заголовку (null — нет запроса). */
    val requestedTab = mutableStateOf<String?>(null)

    /** R92: предзаполнение формы АЦТА-бота из паспорта «Оценки монеты» (null — нет). */
    val actaPrefill = mutableStateOf<com.cryptobot.app.scout.ActaPrefill?>(null)
}
