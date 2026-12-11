package com.cryptobot.app.engine

import com.cryptobot.app.data.ScannerOrder

/**
 * R290 «ВИТРИНА»: чистое ядро обнуления статистики блока (обобщение R210
 * с Б2 на все блоки). Вынесено из ScannerOrderEngine ради юнит-тестов —
 * движок зовёт только эти функции, вся фильтрация здесь.
 * Гарантии R210 сохранены: удаляются ЗАКРЫТЫЕ ордера блока из живого окна,
 * счётчики «Блок×ТФ» и находки по этим ордерам; активные ордера, журналы
 * и общий накопитель результата НЕ затрагиваются.
 */
internal object BlockStatsPurge {

    /** id закрытых ордеров указанного блока (активные не трогаем никогда). */
    fun purgeIdsOf(orders: List<ScannerOrder>, block: String): Set<String> =
        orders.filter { it.block == block && !it.isActive }.map { it.id }.toSet()

    /** Префикс ключей счётчиков «Блок×ТФ» для фильтрации (формат ScannerTfStats:
     *  "${block.uppercase()}|$tf"). */
    fun tfKeyPrefix(block: String): String = "${block.uppercase()}|"
}
