package com.cryptobot.app.capsule

import com.cryptobot.app.data.Candle
import com.cryptobot.app.engine.SimFillModel
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** Б3 AEGIS: перенос grok-workspace engine.ts на чистый JVM без UI/REST. */
object B3Logic {
    const val TP_R = 1.4
    const val MIN_NET_R = 0.4
    const val MAX_STOP_PCT = 0.0055
    const val MAX_OPEN_DEFAULT = 2
    const val TAKER_FEE = 0.00055
    const val STOP_COOLDOWN_MS = 8L * 60_000L

    enum class Side(val dir: Int) { LONG(1), SHORT(-1) }
    enum class Action { LONG, SHORT, WAIT, BLOCK }
    enum class Setup { SWEEP, PULLBACK }
    enum class Severity { INFO, WARN, BLOCK, BLOCK_LONG, BLOCK_SHORT }
    enum class Gate { CLEAN, NOISE, BLOCK }

    data class Flag(val id: String, val severity: Severity, val weight: Int,
                    val title: String, val detail: String)
    data class Rules(val tickSize: Double, val qtyStep: Double, val minQty: Double,
                     val maxMktQty: Double, val minNotional: Double)
    data class FastRow(
        val symbol: String, val last: Double, val bid: Double, val ask: Double,
        val change24h: Double, val turnover: Double, val funding: Double,
        val nextFundingTs: Long, val spreadBps: Double, val markDevBps: Double,
        val rangePos: Double, val bookImb: Double, val takerFee: Double = TAKER_FEE,
        val rules: Rules,
    )
    data class BookLevel(val price: Double, val size: Double)
    data class TapeTrade(val t: Long, val price: Double, val size: Double, val buy: Boolean)
    data class OiPoint(val t: Long, val oi: Double)
    data class SymbolPack(
        val quote: FastRow, val m1: List<Candle>, val m5: List<Candle>,
        val bids: List<BookLevel>, val asks: List<BookLevel>,
        val trades: List<TapeTrade>, val oi: List<OiPoint>,
    )
    data class AccountContext(
        val equity: Double, val riskPct: Double, val maxLev: Double,
        val dayPnl: Double, val dailyLossLimit: Double, val cooldownUntil: Long,
        val openSymbols: List<String>, val openCount: Int, val maxOpen: Int,
    )
    data class Diagnostics(
        val atrBps: Double, val hurdleBps: Double, val bias: String,
        val tapeBuyPct: Double, val oiDeltaPct: Double?, val spreadBps: Double,
        val markDevBps: Double, val fundingPct: Double, val fundingMins: Double,
        val rangePosPct: Double, val stopBps: Double = 0.0,
    )
    data class Signal(
        val action: Action, val setup: Setup? = null, val setupLabel: String = "",
        val reason: String, val candleAt: Long = 0L, val entry: Double = 0.0,
        val stop: Double = 0.0, val takeProfit: Double = 0.0, val qty: Double = 0.0,
        val notional: Double = 0.0, val leverage: Double = 0.0,
        val riskUsd: Double = 0.0, val feeUsd: Double = 0.0,
        val netTpUsd: Double = 0.0, val netR: Double = 0.0, val score: Int = 0,
        val timeStopMin: Int = 0, val flags: List<Flag>, val diag: Diagnostics,
    )
    data class GateScore(val risk: Int, val gate: Gate, val tags: List<String>)
    data class Wick(val upperR: Double, val lowerR: Double, val bodyR: Double, val closePos: Double)
    data class Sweep(val side: Side, val extreme: Double, val at: Long,
                     val reclaim: Double, val quality: Double)
    data class Pullback(val side: Side, val stop: Double, val at: Long)
    data class TradeNums(
        val entry: Double, val stop: Double, val takeProfit: Double, val qty: Double,
        val notional: Double, val leverage: Double, val riskUsd: Double,
        val feeUsd: Double, val netTpUsd: Double, val netR: Double, val stopBps: Double,
    )
    data class Built(val ok: Boolean, val half: Boolean = false,
                     val trade: TradeNums? = null, val reason: String = "")
    data class Excursion(val mfeR: Double, val maeR: Double, val lastProgressMs: Long)

    fun nextFundingTs(now: Long, intervalH: Int): Long {
        val step = max(1, intervalH) * 3_600_000L
        return ceil((now + 1L).toDouble() / step).toLong() * step
    }

    fun scoreFast(spreadBps: Double, markDevBps: Double, funding: Double,
                  rangePos: Double, change24h: Double, bookImb: Double,
                  nextFundingTs: Long, now: Long): GateScore {
        var risk = 0
        val tags = mutableListOf<String>()
        if (spreadBps >= 9) { risk += 36; tags += "широкий спред" }
        else if (spreadBps >= 5) { risk += 14; tags += "спред" }
        if (markDevBps >= 7) { risk += 32; tags += "mark ≠ last" }
        else if (markDevBps >= 3.5) { risk += 10; tags += "разрыв mark" }
        val af = abs(funding)
        if (af >= 0.001) { risk += 30; tags += "funding экстремум" }
        else if (af >= 0.0004) { risk += 12; tags += "funding" }
        val mins = (nextFundingTs - now) / 60_000.0
        if (mins <= 7) { risk += 28; tags += "окно funding" } else if (mins <= 15) risk += 8
        if (rangePos >= 0.985 || rangePos <= 0.015) { risk += 12; tags += "край суток" }
        if (abs(change24h) >= 0.15) { risk += 8; tags += "перегрев 24ч" }
        if (bookImb >= 8 || (bookImb > 0 && bookImb <= 0.125)) { risk += 12; tags += "перекос касания" }
        risk = risk.coerceIn(0, 100)
        val gate = if (risk >= 56 || spreadBps >= 9 || markDevBps >= 7) Gate.BLOCK
        else if (risk >= 28) Gate.NOISE else Gate.CLEAN
        return GateScore(risk, gate, tags.take(3))
    }

    fun suitability(row: FastRow): Double {
        val thin = if (row.turnover < 8_000_000) 22.0 else if (row.turnover < 20_000_000) 8.0 else 0.0
        val scored = scoreFast(row.spreadBps, row.markDevBps, row.funding, row.rangePos,
            row.change24h, row.bookImb, row.nextFundingTs, System.currentTimeMillis())
        return scored.risk + row.spreadBps * 1.5 + thin
    }

    fun emaSeries(values: List<Double>, period: Int): DoubleArray {
        val out = DoubleArray(values.size)
        if (values.isEmpty()) return out
        val k = 2.0 / (period + 1.0)
        var e = values[0]
        for (i in values.indices) {
            val v = values[i]
            e = if (i == 0) v else v * k + e * (1.0 - k)
            out[i] = e
        }
        return out
    }

    private fun ema(values: List<Double>, period: Int): Double =
        emaSeries(values, period).lastOrNull() ?: Double.NaN

    fun atr(candles: List<Candle>, period: Int = 14): Double {
        if (candles.isEmpty()) return 0.0
        if (candles.size < period + 1) return candles.map { it.high - it.low }.average()
        val trs = (1 until candles.size).map { i ->
            val c = candles[i]; val prev = candles[i - 1]
            max(c.high - c.low, max(abs(c.high - prev.close), abs(c.low - prev.close)))
        }
        var a = trs.take(period).average()
        for (i in period until trs.size) a = (a * (period - 1) + trs[i]) / period
        return a
    }

    fun splitForming(candles: List<Candle>, interval: Long, now: Long): Pair<List<Candle>, Candle?> {
        if (candles.isEmpty()) return emptyList<Candle>() to null
        val last = candles.last()
        return if (now < last.startTime + interval) candles.dropLast(1) to last
        else candles to null
    }

    fun evaluateScalp(pack: SymbolPack, account: AccountContext, now: Long): Signal {
        val row = pack.quote
        val (m1, forming) = splitForming(pack.m1, 60_000L, now)
        val m5 = splitForming(pack.m5, 300_000L, now).first
        val flags = mutableListOf<Flag>()
        val hurdlePct = minStopPct(row.takerFee)
        val atrAbs = atr(m1)
        val atrBps = if (row.last > 0) atrAbs / row.last * 10_000 else 0.0
        val tape = tapeStats(pack.trades)
        val oiDelta = oiDeltaPct(pack.oi, m1, row.last)
        val bias = biasOf(m5)
        val fundingMins = (row.nextFundingTs - now) / 60_000.0
        fun diagBase(stopBps: Double = 0.0) = Diagnostics(atrBps, hurdlePct * 10_000,
            when (bias) { Side.LONG -> "лонг"; Side.SHORT -> "шорт"; else -> "флэт" },
            tape.buyPct, oiDelta, row.spreadBps, row.markDevBps, row.funding * 100,
            fundingMins, row.rangePos * 100, stopBps)
        fun finish(action: Action, reason: String, extra: Signal? = null): Signal {
            val score = flags.sumOf { it.weight }.coerceIn(0, 100)
            return Signal(action, reason = reason, score = score, flags = flags.toList(), diag = diagBase(),
                setup = extra?.setup, setupLabel = extra?.setupLabel ?: "",
                candleAt = extra?.candleAt ?: 0L, entry = extra?.entry ?: 0.0,
                stop = extra?.stop ?: 0.0, takeProfit = extra?.takeProfit ?: 0.0,
                qty = extra?.qty ?: 0.0, notional = extra?.notional ?: 0.0,
                leverage = extra?.leverage ?: 0.0, riskUsd = extra?.riskUsd ?: 0.0,
                feeUsd = extra?.feeUsd ?: 0.0, netTpUsd = extra?.netTpUsd ?: 0.0,
                netR = extra?.netR ?: 0.0, timeStopMin = extra?.timeStopMin ?: 0)
        }
        fun tradeSignal(side: Side, setup: Setup, candleAt: Long, timeStop: Int,
                        built: Built, reason: String): Signal {
            val t = built.trade!!
            return Signal(if (side == Side.LONG) Action.LONG else Action.SHORT, setup,
                if (setup == Setup.SWEEP) if (side == Side.LONG) "Прокол минимума закрыт" else "Прокол максимума закрыт"
                else if (side == Side.LONG) "Откат к EMA" else "Отскок к EMA",
                reason + if (built.half) " Риск урезан вдвое: фон шумный." else "",
                candleAt, t.entry, t.stop, t.takeProfit, t.qty, t.notional, t.leverage,
                t.riskUsd, t.feeUsd, t.netTpUsd, t.netR,
                flags.sumOf { it.weight }.coerceIn(0, 100), timeStop, flags.toList(), diagBase(t.stopBps))
        }

        if (m1.size < 30 || m5.size < 20) {
            flags += flag("data", Severity.BLOCK, 40, "Мало свечей", "Для скальпа нужно хотя бы 30 минутных баров.")
            return finish(Action.BLOCK, "История свечей ещё не собралась — вход закрыт.")
        }
        if (pack.bids.size < 4 || pack.asks.size < 4)
            flags += flag("book", Severity.BLOCK, 36, "Стакан пустой", "Без глубины нельзя отличить спуф от настоящей ликвидности.")
        if (tape.count < 5)
            flags += flag("tape", Severity.BLOCK, 30, "Нет ленты", "Манипуляцию не видно — скальп без сделок запрещён.")
        if (row.spreadBps >= 9) flags += flag("spread", Severity.BLOCK, 40, "Спред шире скальпа",
            "${"%.1f".format(row.spreadBps)} б.п. между бидом и аском съедают цель.")
        else if (row.spreadBps >= 5) flags += flag("spread-warn", Severity.WARN, 12, "Спред заметный",
            "${"%.1f".format(row.spreadBps)} б.п. — цель должна быть шире.")
        if (row.markDevBps >= 7) flags += flag("mark", Severity.BLOCK, 36, "Last оторван от mark",
            "${"%.1f".format(row.markDevBps)} б.п. — типичный след импульсной манипуляции ценой.")
        else if (row.markDevBps >= 3.5) flags += flag("mark-warn", Severity.WARN, 10, "Разъезд mark",
            "${"%.1f".format(row.markDevBps)} б.п. между last и mark.")
        if (abs(row.funding) >= 0.001) flags += flag("funding-x", Severity.BLOCK, 34, "Экстремальный funding",
            "Толпа перекошена. Это режим выноса, не скальпа.")
        else if (row.funding >= 0.0004) flags += flag("fund-long", Severity.BLOCK_LONG, 16, "Лонги платят",
            "Не скальпируем лонг против толпы в лонге.")
        else if (row.funding <= -0.0004) flags += flag("fund-short", Severity.BLOCK_SHORT, 16, "Шорты платят",
            "Не скальпируем шорт против толпы в шорте.")
        if (fundingMins <= 7) flags += flag("fund-window", Severity.BLOCK, 32, "Окно расчёта funding",
            "Последние минуты перед funding — любимое время прокола.")
        else if (fundingMins <= 15) flags += flag("fund-soon", Severity.WARN, 8, "Скоро funding",
            "До расчёта ${max(0.0, floor(fundingMins)).toInt()} мин.")
        if (forming != null && atrAbs > 0) {
            val w = wick(forming); val range = forming.high - forming.low
            if (range > atrAbs * 2.3 || (range > atrAbs * 1.7 && max(w.upperR, w.lowerR) > 0.5))
                flags += flag("live-wick", Severity.BLOCK, 38, "Прокол ещё печатается",
                    "Свеча не закрыта. Входить сейчас — значит стать ликвидностью для выноса.")
        }
        val wallBid = findWall(pack.bids, row.last); val wallAsk = findWall(pack.asks, row.last)
        if (wallBid != null && wallBid.first <= 18 && wallBid.second >= 8)
            flags += flag("wall-bid", Severity.BLOCK_SHORT, 18, "Стена на бидах",
                "Уровень в ${wallBid.first.toInt()} б.п. в ${wallBid.second.toInt()}× крупнее медианы. Шорт в стену не берём.")
        else if (wallBid != null && wallBid.first <= 35 && wallBid.second >= 6)
            flags += flag("wall-bid-w", Severity.WARN, 8, "Крупный бид", "${wallBid.first.toInt()} б.п. от цены.")
        if (wallAsk != null && wallAsk.first <= 18 && wallAsk.second >= 8)
            flags += flag("wall-ask", Severity.BLOCK_LONG, 18, "Стена на асках",
                "Уровень в ${wallAsk.first.toInt()} б.п. в ${wallAsk.second.toInt()}× крупнее медианы. Лонг в стену не берём.")
        else if (wallAsk != null && wallAsk.first <= 35 && wallAsk.second >= 6)
            flags += flag("wall-ask-w", Severity.WARN, 8, "Крупный аск", "${wallAsk.first.toInt()} б.п. от цены.")
        val near = nearNotional(pack.bids, pack.asks, row.last, 12)
        if (near.first < 800 && near.second < 800) flags += flag("thin", Severity.BLOCK, 30, "Тонкий стакан",
            "В 12 б.п. от цены мало денег — стоп вынесут одной заявкой.")
        else if (near.first > 0 && near.second / near.first >= 5.5)
            flags += flag("vac-bid", Severity.BLOCK_LONG, 16, "Пусто под ценой", "Биды тонкие. Лонговый стоп висит в воздухе.")
        else if (near.second > 0 && near.first / near.second >= 5.5)
            flags += flag("vac-ask", Severity.BLOCK_SHORT, 16, "Пусто над ценой", "Аски тонкие. Шортовый стоп висит в воздухе.")
        if (tape.count >= 8 && tape.spanMs >= 8_000) {
            val move = abs(tape.moveBps)
            if (tape.buyPct >= 76 && move >= 10) flags += flag("climax-buy", Severity.BLOCK_LONG, 16, "Кульминация покупок", "Лента уже выкупила ход. Догонять нечего.")
            if (tape.buyPct <= 24 && move >= 10) flags += flag("climax-sell", Severity.BLOCK_SHORT, 16, "Кульминация продаж", "Удары в бид уже прошли. Шорт здесь — догон.")
            if (tape.buyPct >= 74 && move < 4) flags += flag("absorb-buy", Severity.BLOCK_LONG, 14, "Покупки поглощают", "Агрессия в ленте есть, цены нет. Классический развод.")
            if (tape.buyPct <= 26 && move < 4) flags += flag("absorb-sell", Severity.BLOCK_SHORT, 14, "Продажи поглощают", "Бьют в бид, а цена стоит. Шортить это нельзя.")
        } else if (tape.count >= 8 && abs(tape.moveBps) >= 12) {
            if (tape.buyPct >= 78) flags += flag("climax-buy", Severity.BLOCK_LONG, 16, "Кульминация покупок", "Короткий вынос покупок. Догонять нечего.")
            if (tape.buyPct <= 22) flags += flag("climax-sell", Severity.BLOCK_SHORT, 16, "Кульминация продаж", "Короткий вынос продаж. Шорт здесь — догон.")
        }
        if (oiDelta != null && oiDelta <= -2.5 && atrBps > 0) {
            val move = priceMoveOver(m1, pack.oi.firstOrNull()?.t ?: now, row.last)
            if (abs(move) >= 0.003) flags += flag("cascade", Severity.BLOCK, 36, "Каскад ликвидаций",
                "OI падает, цена летит. Это уже вынос, не точка входа.")
        } else if (oiDelta != null && oiDelta >= 1.6) {
            val move = priceMoveOver(m1, pack.oi.firstOrNull()?.t ?: now, row.last)
            if (abs(move) < 0.0014) flags += flag("oi-trap", Severity.WARN, 14, "OI растёт без хода",
                "Позицию набирают в диапазоне. Импульсный скальп пропускаем.")
        }
        val chop = wickChop(m1)
        if (chop >= 4) flags += flag("chop", Severity.WARN, 14, "Серия проколов",
            "Несколько свечей с длинными тенями. Рынок охотится на стопы.")
        if (atrAbs > 0 && atrBps + 2 < hurdlePct * 10_000)
            flags += flag("fee-vol", Severity.WARN, 8, "Волатильность ниже комиссии",
                "ATR ${atrBps.toInt()} б.п., а стоп должен быть хотя бы ${(hurdlePct * 10_000).toInt()} б.п.")
        if (account.dayPnl <= account.dailyLossLimit)
            flags += flag("day", Severity.BLOCK, 50, "Дневной лимит", "Дальше скальп только увеличивает просадку. До завтра вход закрыт.")
        if (account.cooldownUntil > now) {
            val left = kotlin.math.ceil((account.cooldownUntil - now) / 60_000.0).toInt()
            flags += flag("cool", Severity.BLOCK, 24, "Пауза после стопа", "На этой монете ещё $left мин. Повторный вынос пропускаем.")
        }
        flags.firstOrNull { it.severity == Severity.BLOCK }?.let { return finish(Action.BLOCK, it.detail) }
        if (row.symbol in account.openSymbols) return finish(Action.WAIT, "По этой монете уже есть бумажная позиция.")
        if (account.openCount >= account.maxOpen) return finish(Action.WAIT, "Лимит открытых скальпов достигнут. Новый только после выхода.")

        val sweep = detectSweep(m1)
        if (sweep != null && !sideBlocked(flags, sweep.side)) {
            val chase = chaseBps(sweep.side, sweep.reclaim, sideEntry(row, sweep.side))
            val against = bias != null && bias != sweep.side
            val qualityOk = !against || sweep.quality >= 0.62
            val chopOk = chop < 4 || sweep.quality >= 0.6
            if (chase <= max(12.0, atrBps * 0.7) && qualityOk && chopOk && flags.none { it.id == "cascade" }) {
                val built = buildTrade(row, account, sweep.side,
                    sweep.extreme - sweep.side.dir * atrAbs * 0.05, flags.sumOf { it.weight })
                if (built.ok) return tradeSignal(sweep.side, Setup.SWEEP, sweep.at, 10, built,
                    "Стоп-охота уже закрылась обратно в диапазон. Входим против прокола, стоп за его край.")
                if (built.reason.isNotBlank()) flags += flag("fee", Severity.WARN, 6, "Математика скальпа", built.reason)
            }
        }
        if (flags.none { it.id == "oi-trap" || it.id == "chop" } && bias != null) {
            val pull = detectPullback(m1, bias, atrAbs)
            if (pull != null && !sideBlocked(flags, pull.side) && !extremeChase(row, pull.side)) {
                val built = buildTrade(row, account, pull.side, pull.stop, flags.sumOf { it.weight })
                if (built.ok) return tradeSignal(pull.side, Setup.PULLBACK, pull.at, 8, built,
                    "5m и 1m смотрят в одну сторону, свеча вернулась к средней и закрылась по тренду.")
                if (built.reason.isNotBlank() && flags.none { it.id == "fee" })
                    flags += flag("fee", Severity.WARN, 6, "Математика скальпа", built.reason)
            }
        }
        val top = flags.maxByOrNull { it.weight }
        return finish(Action.WAIT, top?.detail ?: "Чистого скальпа нет: ни закрытого прокола, ни отката к средней по тренду.")
    }


    fun buildTrade(row: FastRow, account: AccountContext, side: Side, rawStop: Double, score: Int): Built {
        val entry = SimFillModel.takerFill(side == Side.LONG, sideEntry(row, side)).price
        if (entry <= 0.0 || !rawStop.isFinite()) return Built(false, reason = "Нет цены входа.")
        val hurdle = minStopPct(row.takerFee)
        var stop = if (side == Side.LONG) floorToStep(rawStop, row.rules.tickSize)
        else ceilToStep(rawStop, row.rules.tickSize)
        var dist = (entry - stop) * side.dir
        if (dist <= 0.0) return Built(false, reason = "Стоп оказался не с той стороны цены.")
        val distPct = dist / entry
        if (distPct > MAX_STOP_PCT) return Built(false, reason =
            "Стоп ${(distPct * 10_000).toInt()} б.п. — это уже не скальп, а качели. Пропуск.")
        if (distPct + 1e-9 < hurdle) return Built(false, reason =
            "Стоп ${(distPct * 10_000).toInt()} б.п. уже круга комиссий (${(hurdle * 10_000).toInt()} б.п.). Тейкер заберёт сделку.")
        val half = score >= 34
        val riskPct = account.riskPct * if (half) 0.5 else 1.0
        val equity = max(0.0, account.equity)
        var qty = if (dist > 0.0) equity * riskPct / dist else 0.0
        qty = floorToStep(qty, row.rules.qtyStep)
        val levCap = if (entry > 0.0) equity * account.maxLev / entry else 0.0
        qty = min(qty, floorToStep(levCap, row.rules.qtyStep))
        qty = min(qty, row.rules.maxMktQty)
        var notional = qty * entry
        if (qty < row.rules.minQty || notional < row.rules.minNotional)
            return Built(false, reason = "Расчётный объём меньше минимального лота биржи.")
        dist = (entry - stop) * side.dir
        val tpDist = dist * TP_R
        val rawTp = entry + side.dir * tpDist
        val takeProfit = if (side == Side.LONG) floorToStep(rawTp, row.rules.tickSize)
        else ceilToStep(rawTp, row.rules.tickSize)
        notional = qty * entry
        val feeOnTp = notional * row.takerFee + qty * takeProfit * row.takerFee
        val feeOnStop = notional * row.takerFee + qty * abs(stop) * row.takerFee
        val gross = tpDist * qty
        val riskUsd = dist * qty
        val trueRisk = riskUsd + feeOnStop
        val netTpUsd = gross - feeOnTp
        val netR = if (trueRisk > 0) netTpUsd / trueRisk else 0.0
        if (netR < MIN_NET_R) return Built(false, reason =
            "После двух комиссий тейкера R≈${"%.2f".format(netR)}. Ниже $MIN_NET_R сделку не берём.")
        val leverage = if (equity > 0) notional / equity else 0.0
        val liqRoom = if (leverage > 0) 1.0 / leverage - 0.005 else 1.0
        if (liqRoom < distPct * 3) return Built(false, reason =
            "Ликвидация слишком близко к стопу. Плечо для этого скальпа не годится.")
        return Built(true, half, TradeNums(entry, stop, takeProfit, qty, notional, leverage,
            riskUsd, feeOnTp, netTpUsd, netR, distPct * 10_000))
    }

    fun minStopPct(takerFee: Double): Double {
        val fee = if (takerFee > 0) takerFee else 0.0006
        val maxFeeToRisk = (TP_R - MIN_NET_R) / (1.0 + MIN_NET_R)
        return 2.0 * fee / maxFeeToRisk
    }

    fun sideEntry(row: FastRow, side: Side): Double =
        if (side == Side.LONG) if (row.ask > 0) row.ask else row.last
        else if (row.bid > 0) row.bid else row.last

    private fun sideBlocked(flags: List<Flag>, side: Side): Boolean = flags.any {
        it.severity == Severity.BLOCK ||
            (side == Side.LONG && it.severity == Severity.BLOCK_LONG) ||
            (side == Side.SHORT && it.severity == Severity.BLOCK_SHORT)
    }

    private fun extremeChase(row: FastRow, side: Side): Boolean =
        (side == Side.LONG && row.rangePos > 0.96) || (side == Side.SHORT && row.rangePos < 0.04)

    fun detectSweep(closed: List<Candle>): Sweep? {
        for (back in 1..2) {
            val i = closed.size - back
            if (i < 14) return null
            val c = closed[i]
            val prev = closed.subList(i - 12, i)
            val swingLow = prev.minOf { it.low }; val swingHigh = prev.maxOf { it.high }
            val w = wick(c)
            if (c.low < swingLow && c.close > swingLow && w.lowerR >= 0.48 &&
                w.closePos >= 0.45 && w.lowerR >= w.upperR)
                return Sweep(Side.LONG, c.low, c.startTime, c.close, w.lowerR)
            if (c.high > swingHigh && c.close < swingHigh && w.upperR >= 0.48 &&
                w.closePos <= 0.55 && w.upperR > w.lowerR)
                return Sweep(Side.SHORT, c.high, c.startTime, c.close, w.upperR)
        }
        return null
    }

    fun detectPullback(closed: List<Candle>, bias: Side, atrAbs: Double): Pullback? {
        if (atrAbs <= 0.0) return null
        val closes = closed.map { it.close }
        val fast = ema(closes, 9); val slow = ema(closes, 21)
        val c = closed.lastOrNull() ?: return null
        if (!fast.isFinite() || !slow.isFinite()) return null
        val w = wick(c)
        if (bias == Side.LONG) {
            val tagged = c.low <= fast * 1.0008 && c.close >= fast && c.close > slow
            val held = c.close > c.open && w.bodyR >= 0.35 && w.closePos >= 0.55
            if (tagged && held && c.close - slow < atrAbs * 1.5) {
                val swing = closed.takeLast(8).minOf { it.low }
                return Pullback(Side.LONG, swing - atrAbs * 0.05, c.startTime)
            }
        } else {
            val tagged = c.high >= fast * 0.9992 && c.close <= fast && c.close < slow
            val held = c.close < c.open && w.bodyR >= 0.35 && w.closePos <= 0.45
            if (tagged && held && slow - c.close < atrAbs * 1.5) {
                val swing = closed.takeLast(8).maxOf { it.high }
                return Pullback(Side.SHORT, swing + atrAbs * 0.05, c.startTime)
            }
        }
        return null
    }

    fun biasOf(closed: List<Candle>): Side? {
        if (closed.size < 21) return null
        val closes = closed.map { it.close }
        val fast = ema(closes, 9); val slow = ema(closes, 21); val last = closes.last()
        if (fast > slow && last > slow) return Side.LONG
        if (fast < slow && last < slow) return Side.SHORT
        return null
    }

    fun hasPotential(m1Raw: List<Candle>, m5Raw: List<Candle>, now: Long): Boolean {
        val m1 = splitForming(m1Raw, 60_000L, now).first
        val m5 = splitForming(m5Raw, 300_000L, now).first
        if (m1.size < 30 || m5.size < 20) return false
        if (detectSweep(m1) != null) return true
        val bias = biasOf(m5) ?: return false
        return detectPullback(m1, bias, atr(m1)) != null
    }

    private fun chaseBps(side: Side, reclaim: Double, entry: Double): Double {
        if (reclaim <= 0.0) return 99.0
        val moved = (entry - reclaim) * side.dir
        return moved / reclaim * 10_000
    }

    private fun wickChop(closed: List<Candle>): Int = closed.takeLast(8).count {
        val w = wick(it); max(w.upperR, w.lowerR) >= 0.62
    }

    fun findWall(levels: List<BookLevel>, mid: Double): Pair<Double, Double>? {
        if (mid <= 0.0) return null
        val near = levels.filter { it.price > 0 && it.size > 0 && abs(it.price - mid) / mid * 10_000 <= 35 }
        if (near.size < 6) return null
        val scored = near.map { it.price * it.size to abs(it.price - mid) / mid * 10_000 }
            .sortedByDescending { it.first }
        val top = scored.first(); val peers = scored.drop(1).take(5)
        val base = median(peers.map { it.first }); val sum = scored.sumOf { it.first }
        if (base <= 0.0 || sum <= 0.0) return null
        val ratio = top.first / base; val share = top.first / sum
        return if (ratio >= 6 && share >= 0.32 && top.second <= 28) top.second to ratio else null
    }

    fun nearNotional(bids: List<BookLevel>, asks: List<BookLevel>, mid: Double, bpsBand: Int): Pair<Double, Double> {
        fun sum(levels: List<BookLevel>) = levels.sumOf {
            if (it.price > 0 && mid > 0 && abs(it.price - mid) / mid * 10_000 <= bpsBand) it.price * it.size else 0.0
        }
        return sum(bids) to sum(asks)
    }

    data class TapeStats(val count: Int, val buyPct: Double, val moveBps: Double, val spanMs: Long)
    fun tapeStats(trades: List<TapeTrade>): TapeStats {
        val clean = trades.filter { it.price > 0 && it.size > 0 }.sortedBy { it.t }
        if (clean.isEmpty()) return TapeStats(0, 50.0, 0.0, 0L)
        val lastT = clean.last().t; val spanAll = lastT - clean.first().t
        val recent = if (spanAll >= 8_000) clean.filter { it.t >= lastT - 20_000 } else clean
        val window = if (recent.size >= 8) recent else clean
        var buy = 0.0; var sell = 0.0
        for (t in window) {
            val n = t.price * t.size
            if (t.buy) buy += n else sell += n
        }
        val first = window.first().price; val last = window.last().price
        val move = if (first > 0) (last - first) / first * 10_000 else 0.0
        val total = buy + sell
        return TapeStats(window.size, if (total > 0) buy / total * 100 else 50.0,
            move, window.last().t - window.first().t)
    }

    fun oiDeltaPct(oi: List<OiPoint>, m1: List<Candle>, last: Double): Double? {
        if (oi.size < 3) return null
        val ordered = oi.sortedBy { it.t }
        if (ordered.last().t - ordered.first().t < 90_000L) return null
        val a = ordered.first().oi; val b = ordered.last().oi
        if (a <= 0.0 || b <= 0.0 || priceAnchor(m1, ordered.first().t, last) <= 0.0) return null
        return (b - a) / a * 100.0
    }

    private fun priceMoveOver(m1: List<Candle>, since: Long, last: Double): Double {
        val anchor = priceAnchor(m1, since, last)
        return if (anchor > 0) (last - anchor) / anchor else 0.0
    }

    private fun priceAnchor(m1: List<Candle>, since: Long, last: Double): Double =
        m1.firstOrNull { it.startTime + 60_000L >= since }?.close ?: last

    fun wick(c: Candle): Wick {
        val range = max(c.high - c.low, 1e-12)
        val upper = c.high - max(c.open, c.close)
        val lower = min(c.open, c.close) - c.low
        return Wick(upper / range, lower / range, abs(c.close - c.open) / range, (c.close - c.low) / range)
    }

    fun fundingDelta(longSide: Boolean, qty: Double, markPrice: Double, rate: Double): Double =
        (if (longSide) -rate else rate) * qty * markPrice

    fun excursion(entry: Double, riskAbs: Double, longSide: Boolean, price: Double,
                  oldMfe: Double, oldMae: Double, oldProgressMs: Long, now: Long): Excursion {
        val dir = if (longSide) 1.0 else -1.0
        val r = if (riskAbs > 0.0) (price - entry) * dir / riskAbs else 0.0
        val mfe = max(oldMfe, r); val mae = min(oldMae, r)
        return Excursion(mfe, mae, if (mfe > oldMfe + 0.01) now else oldProgressMs)
    }

    fun floorToStep(v: Double, step: Double): Double =
        if (step > 0.0 && v.isFinite()) floor(v / step + 1e-9) * step else v
    fun ceilToStep(v: Double, step: Double): Double =
        if (step > 0.0 && v.isFinite()) -floorToStep(-v, step) else v

    private fun median(values: List<Double>): Double {
        if (values.isEmpty()) return 0.0
        val s = values.sorted(); val m = s.size / 2
        return if (s.size % 2 == 1) s[m] else (s[m - 1] + s[m]) / 2.0
    }

    private fun flag(id: String, severity: Severity, weight: Int, title: String, detail: String) =
        Flag(id, severity, weight, title, detail)
}
