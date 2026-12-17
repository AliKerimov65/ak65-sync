package com.cryptobot.app.engine

/**
 * R296 «РЕЖИМ БЛОКА: СИМУЛЯЦИЯ/LIVE»: единственная точка решения о месте
 * исполнения ордера контура AlgoTrading. Чистая функция (JVM-тесты).
 *
 * До R296 решение принимал ОДИН глобальный рубильник liveTradingEnabled:
 * Live включался сразу для всего контура. Теперь у каждого блока свой
 * переключатель (Prefs.liveBlocks), а глобальный рубильник остаётся верхним
 * гейтом безопасности. Боевой ордер рождается только когда ИСТИНЫ все
 * условия: мастер Live + ключи есть + хранилище безопасно + блок разрешён.
 *
 * Не смешивать с осью участия в маршрутизации (routerB3Mode/routerB4Mode):
 * блок может торговать в контуре бумажно или боево — это независимые оси.
 * Теневые решения маршрутизатора (forceMode=PAPER) остаются симуляцией
 * всегда и этим гейтом не регулируются.
 */
object BlockModeGate {

    /** true = ордеру блока [block] разрешён боевой режим (REAL на Bybit). */
    fun liveAllowed(
        masterLive: Boolean,
        hasKeys: Boolean,
        insecureStorage: Boolean,
        liveBlocks: Set<String>,
        block: String,
    ): Boolean =
        masterLive && hasKeys && !insecureStorage && block.uppercase() in liveBlocks
}
