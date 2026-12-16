package com.cryptobot.app.bybit

import com.cryptobot.app.data.PositionInfo
import com.cryptobot.app.data.Side
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs

/**
 * R51 (указание: «вкладку Обучение заменить на Bybit — интегрировать мой
 * портфель Bybit для наблюдения»): чистая JVM-модель портфеля аккаунта.
 * Парсинг ответа /v5/account/wallet-balance и агрегация позиций вынесены
 * сюда из BybitApi/UI — формулы (ROE, дистанция до ликвидации, итоги)
 * покрыты unit-тестами напрямую.
 *
 * Наблюдение read-only: модуль не содержит ничего, влияющего на торговлю.
 */
object BybitPortfolio {

    /** Снимок кошелька: сводка аккаунта + монеты с ненулевым эквити. */
    data class Overview(
        val totalEquity: Double,        // USDT-эквивалент всего аккаунта
        val totalAvailable: Double,     // доступно (может быть 0 у старых ответов)
        val totalMarginUsed: Double,    // задействованная начальная маржа
        val imRatePct: Double,          // ставка начальной маржи, % (0 — нет данных)
        val mmRatePct: Double,          // ставка поддерживающей маржи, %
        val coins: List<CoinRow>,
    ) {
        /** Доля задействованной маржи от эквити, % (0 при пустом эквити). */
        val marginUsagePct: Double
            get() = if (totalEquity > 0) totalMarginUsed / totalEquity * 100.0 else 0.0
    }

    data class CoinRow(
        val coin: String,
        val equity: Double,
        val available: Double,
        val usdValue: Double,           // эквивалент в USD (из ответа биржи)
        val unrealisedPnl: Double,
    )

    /** Строка позиции с рыночной ценой и производными метриками. */
    data class PositionRow(
        val symbol: String,
        val isLong: Boolean,
        val size: Double,
        val entryPrice: Double,
        val markPrice: Double,          // lastPrice тикера; fallback — цена входа
        val uPnl: Double,
        val leverage: Double,
        val liqPrice: Double,           // 0 — биржа не вернула
        // R92: биржевая защита позиции (для «Спасателя» и учёта открытого риска)
        val stopLoss: Double = 0.0,     // биржевой SL (0 — не установлен)
        val takeProfit: Double = 0.0,   // биржевой TP (0 — не установлен)
        val trailingStop: Double = 0.0, // дистанция нативного трейлинга (0 — нет)
        val createdTime: Long = 0L,     // время открытия позиции (мс; 0 — неизвестно)
    ) {
        val notional: Double get() = size * markPrice
        /** Оценка задействованной маржи позиции: номинал / плечо. */
        val margin: Double get() = if (leverage > 0) notional / leverage else 0.0
        /** ROE — доходность на маржу, %. */
        val roePct: Double get() = if (margin > 0) uPnl / margin * 100.0 else 0.0
        /** Дистанция от рыночной до ликвидации, % цены (всегда ≥ 0; 0 — нет данных). */
        val liqDistPct: Double
            get() = if (liqPrice > 0 && markPrice > 0)
                abs(markPrice - liqPrice) / markPrice * 100.0 else 0.0
        /** Просадка буфера: true — до ликвидации меньше [thresholdPct]%. */
        fun liqClose(thresholdPct: Double = 10.0): Boolean =
            liqPrice > 0 && liqDistPct < thresholdPct
    }

    /** Итоги по позициям: суммарный плавающий ПнЛ / номинал / маржа. */
    data class Totals(val uPnl: Double, val notional: Double, val margin: Double)

    /**
     * Разбор одного элемента list ответа wallet-balance (аккаунт UNIFIED).
     * Монеты с нулевым эквити отбрасываются, остальные — по убыванию usdValue.
     * Поля снабжены дефолтами: частичный ответ не роняет экран.
     */
    fun parseWallet(account: JSONObject): Overview {
        fun num(o: JSONObject, vararg keys: String): Double {
            for (k in keys) {
                val v = o.optString(k, "").toDoubleOrNull()
                if (v != null) return v
            }
            return 0.0
        }
        val coinsArr = account.optJSONArray("coin")
        val coins = if (coinsArr != null) (0 until coinsArr.length())
            .map { coinsArr.getJSONObject(it) }
            .map { c ->
                CoinRow(
                    coin = c.optString("coin"),
                    equity = num(c, "equity", "walletBalance"),
                    available = num(c, "availableToWithdraw", "availableBalance"),
                    usdValue = num(c, "usdValue"),
                    unrealisedPnl = num(c, "unrealisedPnl"),
                )
            }
            .filter { it.equity > 0 }
            .sortedByDescending { it.usdValue }
        else emptyList()
        return Overview(
            totalEquity = num(account, "totalEquity"),
            totalAvailable = num(account, "totalAvailableBalance"),
            totalMarginUsed = num(account, "totalInitialMargin"),
            // Ставки приходят долями (0.1 = 10%)
            imRatePct = num(account, "accountIMRate") * 100.0,
            mmRatePct = num(account, "accountMMRate") * 100.0,
            coins = coins,
        )
    }

    /**
     * Позиции биржи → строки наблюдения с рыночными ценами [marks]
     * (symbol → lastPrice; нет тикера — цена входа, чтобы не делить на ноль).
     * Сортировка: худшие по ПнЛ сверху (единый принцип R50).
     */
    fun positionRows(positions: List<PositionInfo>,
                     marks: Map<String, Double>): List<PositionRow> =
        positions.map { p ->
            PositionRow(
                symbol = p.symbol,
                isLong = p.side == Side.BUY,
                size = p.size,
                entryPrice = p.entryPrice,
                markPrice = marks[p.symbol]?.takeIf { it > 0 } ?: p.entryPrice,
                uPnl = p.unrealisedPnl,
                leverage = p.leverage,
                liqPrice = p.liqPrice,
                stopLoss = p.stopLoss,
                takeProfit = p.takeProfit,
                trailingStop = p.trailingStop,
                createdTime = p.createdTime,
            )
        }.sortedBy { it.uPnl }

    fun totals(rows: List<PositionRow>): Totals = Totals(
        uPnl = rows.sumOf { it.uPnl },
        notional = rows.sumOf { it.notional },
        margin = rows.sumOf { it.margin },
    )

    // ---------------- форматтеры наблюдения (локаль US, без группировки) ----------------

    fun fmt(v: Double, digits: Int = 2): String =
        String.format(Locale.US, "%.${digits}f", v)

    /** Со знаком и без −0.00. */
    fun fmtSigned(v: Double, digits: Int = 2): String {
        val d = if (abs(v) < 0.5 * Math.pow(10.0, -digits.toDouble())) 0.0 else v
        return (if (d >= 0) "+" else "") + fmt(d, digits)
    }

    fun fmtPrice(v: Double): String = when {
        v >= 1000 -> String.format(Locale.US, "%,.1f", v)
        v >= 1 -> fmt(v, 3)
        else -> fmt(v, 6)
    }
}
