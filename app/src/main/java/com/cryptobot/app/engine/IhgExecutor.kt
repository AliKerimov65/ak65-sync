package com.cryptobot.app.engine

import com.cryptobot.app.bybit.BybitApi
import com.cryptobot.app.data.Side
import kotlinx.coroutines.launch

// ═══════════════ R366 (К2): EXECUTOR — LIVE-действия контура IHG-2 ═══════════════
// Выделено из IhgBotManager (god object, аудит А2). Единственный класс контура,
// который ХОДИТ НА БИРЖУ: исполнение действий ядра (PostOnly/рыночные/закрытия),
// поток исполнений и фандинга, сверка позиций/ордеров/кошелька, страховочный
// стоп Ф8, снятие ордеров I2-. Решений не принимает — исполняет то, что пришло
// от ядра/политики; SIM-режим сюда не попадает (действия СИМ живут в Ihg2Engine).

/** Исполнитель IHG-2 (LIVE). */
internal class IhgExecutor(private val mgr: IhgBotManager) {

    /** Снятие всех ордеров контура I2- по символу (после закрытия позиций). */
    internal suspend fun cancelAllOurOrders(symbol: String) {
        val api = BybitApi(mgr.prefs.apiKey, mgr.prefs.apiSecret, mgr.prefs.environment)
        api.openOrdersDetailed(symbol)
            .filter { it.second.startsWith("I2-") }
            .forEach { (oid, _) -> runCatching { api.cancelOrder(symbol, oid) } }
    }

    /**
     * Ф8: опциональный страховочный стоп позиций на бирже при остановке
     * live-бота (stopLossOnStopPct > 0; по умолчанию выключен). При оживлении
     * бот стоп НЕ снимает молча — напоминание в журнале.
     */
    internal fun applyStopLossOnStop(engine: Ihg2Engine) {
        val cfg = mgr._bots.value.firstOrNull { it.id == engine.config.id } ?: return
        if (!engine.config.liveMode) return
        val st = engine.state.value
        val pct = if (cfg.stopLossOnStopAtrMult > 0.0) {
            if (st.atrPct <= 0.0) {
                mgr.pushEvent("⚠ ${cfg.symbol}: страховочный SL по ATR не установлен — " +
                    "фактический ATR быстрого ТФ отсутствует")
                return
            }
            (cfg.stopLossOnStopAtrMult * st.atrPct).coerceIn(1.0, 10.0)
        } else cfg.stopLossOnStopPct
        if (pct <= 0.0) return
        val sym = engine.config.symbol
        val fills = st.legs.filter { it.status == Ihg2LegStatus.FILLED }
        if (fills.isEmpty()) return
        mgr.scope.launch {
            val api = BybitApi(mgr.prefs.apiKey, mgr.prefs.apiSecret, mgr.prefs.environment)
            val tick = mgr.runtimes[engine.config.id]?.instr?.tickSize ?: 0.0
            for (side in IhgLegSide.entries) {
                val prices = fills.filter { it.side == side && it.fillPrice > 0 }
                    .map { it.fillPrice }
                if (prices.isEmpty()) continue
                val sideTxt = if (side == IhgLegSide.LONG) "ЛОНГ" else "ШОРТ"
                val raw = ihgStopLossOnStop(side, prices, pct) ?: continue
                val slText = if (tick > 0) BybitApi.formatByStep(raw, tick)
                    else java.math.BigDecimal(raw).setScale(8, java.math.RoundingMode.HALF_UP)
                        .stripTrailingZeros().toPlainString()
                runCatching {
                    api.setTradingStop(sym, stopLoss = slText.toDouble(), takeProfit = null,
                        side = if (side == IhgLegSide.LONG) Side.BUY else Side.SELL)
                }.onSuccess {
                    mgr.pushEvent("🛑 $sym: страховочный стоп $sideTxt установлен на бирже @ $slText " +
                        "(Ф8). При оживлении бот его НЕ снимает — если не нужен, снимите в Bybit вручную")
                }.onFailure {
                    mgr.pushEvent("⚠ $sym: не удалось установить страховочный стоп $sideTxt — ${it.message} (Ф8)")
                }
            }
        }
    }

    // ── LIVE: поток исполнений и фандинга ──

    internal suspend fun pollExecutions(engine: Ihg2Engine, rt: IhgBotManager.Runtime) {
        val api = BybitApi(mgr.prefs.apiKey, mgr.prefs.apiSecret, mgr.prefs.environment)
        val sym = engine.config.symbol
        // Исполнения: с перекрытием 2с (дедуп по execId внутри ядра)
        val execs = api.executions(sym, sinceMs = rt.lastExecTs - 2_000L)
        var maxTs = rt.lastExecTs
        for (e in execs.sortedBy { it.execTimeMs }) {
            if (e.execTimeMs > maxTs) maxTs = e.execTimeMs
            if (!e.orderLinkId.startsWith("I2-")) continue   // чужие ордера не трогаем
            engine.onLiveFill(e.orderLinkId, e.price, e.qty, e.fee, e.execTimeMs, e.execId)
            if (e.orderLinkId.endsWith("-E"))
                mgr.radarOf(sym).onFill(e.execTimeMs, if (e.side == Side.BUY) 1 else -1)
        }
        rt.lastExecTs = maxTs
        // Фандинг: группировка по метке окна; "Buy" → лонг, "Sell" → шорт,
        // неизвестная сторона — пропорционально номиналам сторон
        val fund = api.fundingLog(sym, sinceMs = rt.lastFundingTs)
        if (fund.isNotEmpty()) {
            val st = engine.state.value
            val notL = st.qtyL * st.lastPrice
            val notS = st.qtyS * st.lastPrice
            fund.groupBy { it.first }.toSortedMap().forEach { (ts, rows) ->
                var amtL = 0.0; var amtS = 0.0
                for ((_, change, sideTxt) in rows) {
                    when (sideTxt) {
                        "Buy" -> amtL += change
                        "Sell" -> amtS += change
                        else -> {
                            val tot = notL + notS
                            if (tot > 0) { amtL += change * notL / tot; amtS += change * notS / tot }
                            else { amtL += change / 2; amtS += change / 2 }
                        }
                    }
                }
                engine.onFunding(amtL, amtS, ts)
                if (ts > rt.lastFundingTs) rt.lastFundingTs = ts
            }
        }
    }

    // ── LIVE: сверка с биржей (позиции, ордера, кошелёк) ──

    internal suspend fun syncEngine(engine: Ihg2Engine, rt: IhgBotManager.Runtime) {
        val api = BybitApi(mgr.prefs.apiKey, mgr.prefs.apiSecret, mgr.prefs.environment)
        val sym = engine.config.symbol
        val nowMs = System.currentTimeMillis()
        // Позиции сторон → карточка + Спасатель + адопция
        val pos = api.positions().filter { it.symbol == sym }
        var ep = IhgExchPos(symbol = sym, mark = engine.state.value.lastPrice, syncMs = nowMs)
        for (p in pos) {
            if (p.size <= 0) continue
            val isLong = p.side == Side.BUY
            ep = if (isLong) ep.copy(longQty = p.size, longAvg = p.entryPrice,
                longUPnl = p.unrealisedPnl, longLiq = p.liqPrice, longLev = p.leverage,
                longSl = p.stopLoss, longTp = p.takeProfit)
            else ep.copy(shortQty = p.size, shortAvg = p.entryPrice,
                shortUPnl = p.unrealisedPnl, shortLiq = p.liqPrice, shortLev = p.leverage,
                shortSl = p.stopLoss, shortTp = p.takeProfit)
            // адопция: позиция на бирже есть, корзина ядра пуста — синтез ноги
            val side = if (isLong) IhgLegSide.LONG else IhgLegSide.SHORT
            if (engine.state.value.legs.none {
                    it.status == Ihg2LegStatus.FILLED && it.side == side })
                engine.adoptLivePosition(side, p.size, p.entryPrice, nowMs)
        }
        rt.exchLiqL = ep.longLiq; rt.exchLiqS = ep.shortLiq
        rt.exchSlL = ep.longSl; rt.exchSlS = ep.shortSl
        rt.exchTpL = ep.longTp; rt.exchTpS = ep.shortTp
        mgr._exchangePos.value = mgr._exchangePos.value + (sym to ep)
        // Кошелёк → зеркало эквити LIVE
        runCatching { api.walletUsdtPair() }.getOrNull()?.let { (bal, eq) ->
            mgr.noteWalletEquity(eq)
            if (eq > 0) engine.setMirror(eq, bal)
        }
        // Ордера: ack наших, отзыв сирот I2-, воскрешение пропавших TP
        val open = runCatching { api.openOrdersDetailed(sym) }.getOrDefault(emptyList())
        val openByLink = open.associate { it.second to it.first }
        val st = engine.state.value
        // ack выставленных входов/TP, у которых ещё нет orderId
        for (leg in st.legs.filter { it.status == Ihg2LegStatus.PLACED && it.orderId.isEmpty() }) {
            openByLink[leg.linkId]?.let { engine.onOrderAck(leg.linkId, it) }
        }
        if (st.tpLinkL.isNotEmpty() && st.tpOrderIdL.isEmpty())
            openByLink[st.tpLinkL]?.let { engine.onOrderAck(st.tpLinkL, it) }
        if (st.tpLinkS.isNotEmpty() && st.tpOrderIdS.isEmpty())
            openByLink[st.tpLinkS]?.let { engine.onOrderAck(st.tpLinkS, it) }
        // сироты I2- (ядро их не знает) — отзыв
        val knownLinks = st.legs.map { it.linkId }.toSet() +
            setOf(st.tpLinkL, st.tpLinkS).filter { it.isNotEmpty() }
        open.filter { it.second.startsWith("I2-") && it.second !in knownLinks }
            .forEach { (oid, link) ->
                runCatching { api.cancelOrder(sym, oid) }
                mgr.pushEvent("🧹 $sym: отозван ордер-сирота $link (ядро его не знает)")
            }
        // TP пропал с биржи, а позиция жива → ядро перевыставит на тике
        if (st.tpOrderIdL.isNotEmpty() && open.none { it.first == st.tpOrderIdL } && st.qtyL > 0)
            engine.onPlaceFailed(st.tpLinkL, "TP ЛОНГ исчез с биржи")
        if (st.tpOrderIdS.isNotEmpty() && open.none { it.first == st.tpOrderIdS } && st.qtyS > 0)
            engine.onPlaceFailed(st.tpLinkS, "TP ШОРТ исчез с биржи")
        // персист после сверки
        mgr.persister.persistEngine(engine.config.id, engine, nowMs)
        mgr.persister.persistBrain(engine.config.id)
    }

    // ── исполнение действий ядра на бирже (LIVE) ──

    internal suspend fun executeActions(engine: Ihg2Engine, actions: List<Ihg2Action>) {
        if (actions.isEmpty()) return
        val api = BybitApi(mgr.prefs.apiKey, mgr.prefs.apiSecret, mgr.prefs.environment)
        val sym = engine.config.symbol
        val rt = mgr.runtimes[engine.config.id]
        val instr = rt?.instr
        for (a in actions) when (a) {
            is Ihg2Action.PlaceEntry -> {
                val qtyText = instr?.let { BybitApi.formatByStep(a.qty, it.qtyStep) }
                    ?: a.qty.toString()
                val priceText = instr?.let { BybitApi.formatByStep(a.price, it.tickSize) }
                    ?: a.price.toString()
                runCatching {
                    api.placeLimitPostOnly(sym,
                        if (a.side == IhgLegSide.LONG) Side.BUY else Side.SELL,
                        qtyText, priceText.toDouble(),
                        tickSize = instr?.tickSize ?: 0.0,
                        positionIdx = if (a.side == IhgLegSide.LONG) 1 else 2,
                        reduceOnly = false, orderLinkId = a.linkId)
                }.onSuccess { oid ->
                    if (oid.isNotEmpty()) engine.onOrderAck(a.linkId, oid)
                }.onFailure { engine.onPlaceFailed(a.linkId, it.message ?: "отказ биржи") }
            }
            is Ihg2Action.PlaceTp -> {
                val qtyText = instr?.let { BybitApi.formatByStep(a.qty, it.qtyStep) }
                    ?: a.qty.toString()
                val priceText = instr?.let { BybitApi.formatByStep(a.price, it.tickSize) }
                    ?: a.price.toString()
                runCatching {
                    api.placeLimitPostOnly(sym,
                        if (a.side == IhgLegSide.LONG) Side.BUY else Side.SELL,
                        qtyText, priceText.toDouble(),
                        tickSize = instr?.tickSize ?: 0.0,
                        positionIdx = if (a.side == IhgLegSide.LONG) 1 else 2,
                        reduceOnly = true, orderLinkId = a.linkId)
                }.onSuccess { oid ->
                    if (oid.isNotEmpty()) engine.onOrderAck(a.linkId, oid)
                }.onFailure { engine.onPlaceFailed(a.linkId, it.message ?: "отказ биржи") }
            }
            is Ihg2Action.CancelOid ->
                runCatching { api.cancelOrder(sym, a.orderId) }
            is Ihg2Action.MarketEntry -> {
                // R346: intent-before-send. Снимок с pending link/qty обязан попасть
                // на диск ДО сетевого вызова: рестарт не создаст второй такой ордер.
                if (a.linkId.endsWith("-7"))
                    mgr.persister.persistEngine(engine.config.id, engine, System.currentTimeMillis())
                // fill вернётся в onLiveFill по linkId; ACK экономикой не является
                val qtyText = instr?.let { BybitApi.formatByStep(a.qty, it.qtyStep) }
                    ?: a.qty.toString()
                runCatching {
                    api.placeMarketOrder(sym,
                        if (a.side == IhgLegSide.LONG) Side.BUY else Side.SELL,
                        qtyText, stopLoss = null, takeProfit = null,
                        positionIdx = if (a.side == IhgLegSide.LONG) 1 else 2,
                        orderLinkId = a.linkId)
                }.onSuccess { oid ->
                    if (oid.isNotEmpty()) engine.onOrderAck(a.linkId, oid)
                }.onFailure {
                    val definiteReject = it is BybitApi.ApiException && it.retCode > 0
                    if (a.linkId.endsWith("-7") && !definiteReject)
                        engine.onPlaceUnknown(a.linkId, it.message ?: "неизвестный исход")
                    else engine.onPlaceFailed(a.linkId, it.message ?: "отказ биржи")
                    mgr.pushEvent("⚠ $sym: S7/добор ${if (a.side == IhgLegSide.LONG) "ЛОНГ" else "ШОРТ"} — ${it.message}")
                }
            }
            is Ihg2Action.CloseSideMarket -> {
                // Единый guard непосредственно перед отправкой: поздний полный TP
                // отменяет выход, частичный TP оставляет только фактический остаток.
                val closeQty = engine.pendingCloseQty(a.side, a.linkId, a.qty)
                if (closeQty > 0.0) {
                    val qtyText = instr?.let { BybitApi.formatByStep(closeQty, it.qtyStep) }
                        ?: closeQty.toString()
                    runCatching {
                        api.closePosition(sym,
                            if (a.side == IhgLegSide.LONG) Side.BUY else Side.SELL,
                            qtyText,
                            positionIdx = if (a.side == IhgLegSide.LONG) 1 else 2,
                            orderLinkId = a.linkId)
                    }.onFailure {
                        engine.onPlaceFailed(a.linkId, it.message ?: "отказ биржи")
                        mgr.pushEvent("⚠ $sym: рыночное закрытие " +
                            "${if (a.side == IhgLegSide.LONG) "ЛОНГ" else "ШОРТ"} " +
                            "(${a.why}) — ${it.message}")
                    }
                }
            }
            is Ihg2Action.Notify -> mgr.pushEvent(a.text)
        }
    }
}
