package com.cryptobot.app.bybit

/**
 * Три изолированные среды Bybit. У каждой среды СВОИ API-ключи:
 * ключ, созданный в одной среде, на другой не работает (retCode=10003).
 *
 * MAINNET — реальный аккаунт (api.bybit.com)
 * DEMO    — реальный аккаунт в режиме «Демо-торговля» (api-demo.bybit.com)
 * TESTNET — тестовая площадка testnet.bybit.com (api-testnet.bybit.com)
 */
enum class BybitEnv(
    val restUrl: String,
    val wsPublicLinearUrl: String,
    val title: String,
    val shortName: String,
    val hint: String,
) {
    MAINNET(
        "https://api.bybit.com",
        "wss://stream.bybit.com/v5/public/linear",
        "Реальный рынок",
        "MAINNET",
        "Ключ создан в обычном режиме на bybit.com (реальные средства)"
    ),
    DEMO(
        "https://api-demo.bybit.com",
        "wss://stream-demo.bybit.com/v5/public/linear",
        "Демо-счёт",
        "DEMO",
        "Ключ создан на bybit.com в режиме «Демо-торговля» (виртуальные средства)"
    ),
    TESTNET(
        "https://api-testnet.bybit.com",
        "wss://stream-testnet.bybit.com/v5/public/linear",
        "Testnet",
        "TESTNET",
        "Ключ создан на testnet.bybit.com (тестовая площадка)"
    );
}
