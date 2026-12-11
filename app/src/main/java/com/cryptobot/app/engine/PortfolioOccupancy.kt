package com.cryptobot.app.engine

import com.cryptobot.app.bybit.BybitApi
import org.json.JSONObject

/** Биржевая занятость строится по symbol позиций и активных ордеров, never по orderId. */
internal fun occupiedExchangeSymbols(positionSymbols: List<String>, openOrders: List<JSONObject>): Set<String> =
    (positionSymbols.filter { it.isNotBlank() } + openOrders.map { it.optString("symbol") }
        .filter { it.isNotBlank() }).toSet()

/**
 * R164 (Э1): РЕЕСТР ЗАНЯТОСТИ ПОРТФЕЛЯ.
 *
 * Монета ЗАНЯТА, если по ней: открытая позиция или висящий ордер любого
 * IHG-бота; активная SG-миссия; позиция/ордер работающего АЦТА-бота; активный
 * ордер авто-исполнения сканера; позиция/ордер на бирже вне приложения
 * (биржевая сверка). Ошибка биржевой сверки трактуется как «занято»
 * (fail-closed), повтор сверки — каждые 5 минут. Контуры регистрируют
 * провайдеров через [register]; потребители — [occupantOf] / [describe].
 * Реестр только информирует: деньги и позиции контуров остаются раздельными.
 */
object PortfolioOccupancy {

    data class Occupant(val contour: String, val detail: String)

    private const val REFRESH_MS = 5 * 60_000L   // период биржевой сверки (и повтор после ошибки)

    private val providers =
        java.util.concurrent.CopyOnWriteArrayList<() -> Map<String, Occupant>>()

    fun register(provider: () -> Map<String, Occupant>) {
        if (!providers.contains(provider)) providers.add(provider)
    }

    // ── Биржевая сверка (позиции/ордера вне контуров приложения) ──
    @Volatile var exchangeArmed = false            // есть API-ключи — сверка вооружена
    @Volatile private var exchangeOccupied: Set<String> = emptySet()
    @Volatile private var lastAttemptMs = 0L
    @Volatile private var lastSuccessMs = 0L
    @Volatile var exchangeCheckFailed = false
        private set

    /** Сверка с биржей: открытые позиции и ордера. Троттлинг 5 мин;
     *  ошибка → fail-closed (занято) до следующей удачной сверки. */
    suspend fun refreshExchange(api: BybitApi) {
        val now = System.currentTimeMillis()
        if (now - lastAttemptMs < REFRESH_MS) return
        lastAttemptMs = now
        try {
            val pos = api.positions().filter { it.size > 0 }.map { it.symbol }
            // openOrders() возвращает orderId, а не символы. Нужен полный ответ и строгий
            // fail-closed: ошибка ордеров не должна маскироваться пустым списком.
            val orders = api.openOrdersFull("", orderFilter = null)
            exchangeOccupied = occupiedExchangeSymbols(pos, orders)
            lastSuccessMs = now
            exchangeCheckFailed = false
        } catch (e: Exception) {
            exchangeCheckFailed = true   // fail-closed: ошибка сверки = занято (Э1)
        }
    }

    /** Кто занял монету (null — свободна). Приоритет: внутренние контуры
     *  (точная атрибуция), затем биржевая сверка. */
    fun occupantOf(symbol: String): Occupant? {
        providers.forEach { p ->
            runCatching { p() }.getOrNull()?.get(symbol)?.let { return it }
        }
        if (exchangeArmed) {
            if (exchangeCheckFailed || lastSuccessMs == 0L)
                return Occupant("БИРЖА·СВЕРКА",
                    "сверка с биржей не выполнена — fail-closed, повтор каждые 5 мин")
            if (symbol in exchangeOccupied)
                return Occupant("БИРЖА", "позиция/ордер на бирже вне контуров приложения")
        }
        return null
    }

    /** Одной строкой: «КОНТУР: деталь» или null, если монета свободна. */
    fun describe(symbol: String): String? =
        occupantOf(symbol)?.let { it.contour + ": " + it.detail }
}
