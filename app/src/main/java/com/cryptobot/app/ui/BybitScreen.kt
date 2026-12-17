package com.cryptobot.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.cryptobot.app.bybit.BybitApi
import com.cryptobot.app.bybit.BybitEnv
import com.cryptobot.app.bybit.BybitPortfolio
import com.cryptobot.app.data.Prefs
import com.cryptobot.app.data.PrefsAndroid
import com.cryptobot.app.engine.ActaBotManager
import com.cryptobot.app.engine.Ihg3Manager
import com.cryptobot.app.engine.ihg3ManagedMark
import com.cryptobot.app.rescue.RescueBlock
import com.cryptobot.app.scout.ScoutBlock
import com.cryptobot.app.scout.ScoutWatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// R96: вкладка оформлена в фирменной гамме Bybit (оранжевый #F7A707 на
// графите); зелёный/красный оставлены только как торговая семантика ПнЛ
private val BpGreen = BybitTheme.Green
private val BpRed = BybitTheme.Red
private val BpOrange = Color(0xFFD29922)
private val BpBlue = BybitTheme.Yellow
private val BpMuted = BybitTheme.Muted

private val bpTimeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

/**
 * R51: вкладка «Bybit» — портфель аккаунта в режиме наблюдения (read-only,
 * торговых действий здесь нет). Эквити/маржа/монеты из wallet-balance,
 * открытые позиции с плавающим ПнЛ и ROE, худшие сверху. Опрос каждые 10 с,
 * пока вкладка видима; кнопка ручного обновления.
 */
@Composable
fun BybitScreen() {
    val context = LocalContext.current
    val prefs = remember { PrefsAndroid.from(context) }
    val hasKeys = remember { prefs.apiKey.isNotBlank() }
    // R96: фоновое независимое наблюдение «Оценки монеты» (идемпотентно)
    remember {
        if (!com.cryptobot.app.Platform.serverViewerMode) ScoutWatcher.ensureLoop()
        true
    }
    val envName = remember {
        if (prefs.environment == BybitEnv.TESTNET) "TESTNET" else "MAINNET"
    }

    data class Snap(
        val overview: BybitPortfolio.Overview? = null,
        val rows: List<BybitPortfolio.PositionRow> = emptyList(),
        val updatedAt: Long = 0L,
        val loading: Boolean = false,
        val failed: Boolean = false,
    )

    var snap by remember { mutableStateOf(Snap()) }

    // R92: общий клиент API — опрос портфеля, «Оценка монеты» и «Спасатель»
    val testnet = prefs.environment == BybitEnv.TESTNET
    val api = remember(prefs.apiKey, prefs.apiSecret, prefs.environment) {
        BybitApi(prefs.apiKey, prefs.apiSecret, prefs.environment)
    }

    // R92: позиции под управлением ботов/сканера — для них «Спасатель» работает
    // в режиме «только анализ» (не трогаем чужие позиции)
    val actaMgr = remember { ActaBotManager.get() }
    val ihgMgr = remember { Ihg3Manager.get() }
    val actaBots by actaMgr.bots.collectAsState()
    val ihgBots by ihgMgr.bots.collectAsState()
    val managedSymbols: Map<String, String> = run {
        val m = mutableMapOf<String, String>()
        actaBots.forEach { cfg ->
            if (actaMgr.statesOf(cfg.id)?.value?.status == "RUNNING") m[cfg.symbol] = "АЦТА-бот"
        }
        // Ф4 (СПАС-1): симметрия с АЦТА — символ держит только РАБОТАЮЩИЙ бот;
        // остановленный ("") позицию не блокирует — «Спасатель» доступен
        ihgBots.forEach { cfg ->
            val running = ihgMgr.statesOf(cfg.id)?.value?.running == true
            m.putIfAbsent(cfg.symbol, ihg3ManagedMark(running))   // Ф4: только работающий держит символ
        }
        prefs.loadScannerOrders().filter { it.isActive }
            .forEach { m.putIfAbsent(it.symbol, "сканер (AlgoTrading)") }
        m
    }

    LaunchedEffect(hasKeys) {
        if (!hasKeys) return@LaunchedEffect
        while (isActive) {
            snap = snap.copy(loading = true)
            val ov = api.walletOverview()
            val pos = runCatching { api.positions("linear") }.getOrElse { emptyList() }
            val marks = runCatching {
                api.tickers("linear").associate { it.symbol to it.lastPrice }
            }.getOrElse { emptyMap() }
            snap = if (ov != null) Snap(
                overview = ov,
                rows = BybitPortfolio.positionRows(pos, marks),
                updatedAt = System.currentTimeMillis(),
                loading = false, failed = false)
            else snap.copy(loading = false, failed = true)
            delay(10_000L)
        }
    }

    // R96: фон вкладки — графитовый (гамма Bybit)
    Box(Modifier.fillMaxSize().background(BybitTheme.Bg)) {
    LazyColumn(Modifier.fillMaxSize().padding(vertical = 8.dp)) {

        if (!hasKeys) {
            item {
                BybitCard("💼 Портфель Bybit") {
                    Text("API-ключи не заданы. Укажите ключи в «Настройках» — " +
                        "вкладка покажет портфель в режиме наблюдения " +
                        "(торговых действий здесь нет).", color = BpMuted)
                }
            }
            return@LazyColumn
        }

        item {
            BybitCard("💼 Портфель Bybit · $envName") {
                val ov = snap.overview
                if (ov == null) {
                    Text(if (snap.failed) "⚠ не удалось получить данные — " +
                        "проверьте ключи/сеть, повтор через 10 с"
                    else "Загрузка…", color = if (snap.failed) BpOrange else BpMuted)
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()) {
                        Column {
                            Text("Эквити", color = BpMuted, fontSize = 12.sp)
                            Text("${BybitPortfolio.fmt(ov.totalEquity)} USDT",
                                fontWeight = FontWeight.Bold, fontSize = 22.sp,
                                color = BybitTheme.Yellow)
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Text("Доступно: ${BybitPortfolio.fmt(ov.totalAvailable)} USDT",
                                color = BpMuted, fontSize = 12.sp)
                            Text("Маржа: ${BybitPortfolio.fmt(ov.totalMarginUsed)} USDT " +
                                "(${BybitPortfolio.fmt(ov.marginUsagePct, 1)}%)",
                                color = if (ov.marginUsagePct > 50) BpOrange else BpMuted,
                                fontSize = 12.sp)
                            if (ov.imRatePct > 0)
                                Text("IM ${BybitPortfolio.fmt(ov.imRatePct, 1)}% · " +
                                    "MM ${BybitPortfolio.fmt(ov.mmRatePct, 1)}%",
                                    color = BpMuted, fontSize = 11.sp)
                        }
                    }
                }
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth()) {
                    Text(if (snap.updatedAt > 0)
                        "Обновлено ${bpTimeFmt.format(Date(snap.updatedAt))} · каждые 10 с"
                    else "", color = BpMuted, fontSize = 11.sp)
                    TextButton(onClick = { snap = snap.copy(updatedAt = 0L) }) {
                        // ручное обновление: сброс метки виден мгновенно; цикл и так раз в 10 с
                        Text(if (snap.loading) "Обновление…" else "Обновить", color = BpBlue)
                    }
                }
            }
        }

        // R92: «Оценка монеты» — пред-торговый паспорт инструмента
        if (snap.overview != null) {
            item { ScoutBlock(prefs, api) }
        }

        val rows = snap.rows
        if (rows.isNotEmpty()) {
            val t = BybitPortfolio.totals(rows)
            item {
                BybitCard("Позиции (${rows.size}) · Σ " +
                    "${BybitPortfolio.fmtSigned(t.uPnl)} USDT") {
                    Text("Номинал ${BybitPortfolio.fmt(t.notional)} USDT · маржа ~" +
                        "${BybitPortfolio.fmt(t.margin)} USDT",
                        color = BpMuted, fontSize = 12.sp)
                }
            }
            items(rows) { r ->
                PositionCard(r, api, snap.overview, managedSymbols[r.symbol] ?: "", testnet,
                    stoppedIhgNote = managedSymbols[r.symbol].isNullOrEmpty() &&
                        ihgBots.any { it.symbol == r.symbol })
            }
        } else if (snap.overview != null) {
            item {
                BybitCard("Позиции") {
                    Text("Открытых позиций нет.", color = BpMuted)
                }
            }
        }

        val coins = snap.overview?.coins.orEmpty()
        if (coins.isNotEmpty()) {
            item {
                BybitCard("Монеты (${coins.size})") {
                    coins.forEach { c ->
                        Row(horizontalArrangement = Arrangement.SpaceBetween,
                            modifier = Modifier.fillMaxWidth()) {
                            Text(c.coin, fontWeight = FontWeight.Bold)
                            Text("${BybitPortfolio.fmt(c.equity, 4)} ≈ " +
                                "${BybitPortfolio.fmt(c.usdValue)} USD",
                                color = BpMuted, fontSize = 12.sp)
                        }
                        Spacer(Modifier.height(2.dp))
                    }
                }
            }
        }

        item {
            Text("Режим наблюдения: вкладка ничего не открывает и не закрывает.",
                color = BpMuted, fontSize = 11.sp,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
        }
    }
    }   // Box гаммы Bybit (R96)
}

@Composable
private fun PositionCard(
    r: BybitPortfolio.PositionRow,
    api: BybitApi,
    overview: BybitPortfolio.Overview?,
    managedBy: String,
    testnet: Boolean,
    stoppedIhgNote: Boolean = false,   // Ф4 (СПАС-1): остановленный IHG-бот по символу
) {
    val pnlColor = if (r.uPnl >= 0) BpGreen else BpRed
    BybitCard(r.symbol) {
        Row(horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier.fillMaxWidth()) {
            Text(if (r.isLong) "LONG ×${BybitPortfolio.fmt(r.leverage, 0)}"
            else "SHORT ×${BybitPortfolio.fmt(r.leverage, 0)}",
                color = if (r.isLong) BpGreen else BpRed,
                fontWeight = FontWeight.Bold)
            Text("${BybitPortfolio.fmt(r.size, 6)} шт · номинал " +
                "${BybitPortfolio.fmt(r.notional)} USDT",
                color = BpMuted, fontSize = 12.sp)
        }
        Spacer(Modifier.height(4.dp))
        Text("Вход ${BybitPortfolio.fmtPrice(r.entryPrice)} → " +
            BybitPortfolio.fmtPrice(r.markPrice),
            color = MaterialTheme.colorScheme.onSurface, fontSize = 13.sp)
        Spacer(Modifier.height(4.dp))
        Row(horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier.fillMaxWidth()) {
            Text("ПнЛ ${BybitPortfolio.fmtSigned(r.uPnl)} USDT " +
                "(ROE ${BybitPortfolio.fmtSigned(r.roePct, 1)}%)",
                color = pnlColor, fontWeight = FontWeight.Bold)
            if (r.liqPrice > 0)
                Text("ликв. ${BybitPortfolio.fmtPrice(r.liqPrice)} " +
                    "(${BybitPortfolio.fmt(r.liqDistPct, 1)}%)",
                    color = if (r.liqClose()) BpOrange else BpMuted, fontSize = 12.sp)
        }
        // R92: биржевая защита позиции (стоп/тейк на бирже), если установлена
        if (r.stopLoss > 0 || r.takeProfit > 0) {
            Spacer(Modifier.height(2.dp))
            Text("Биржевая защита: " +
                (if (r.stopLoss > 0) "SL ${BybitPortfolio.fmtPrice(r.stopLoss)}" else "SL нет") +
                (if (r.takeProfit > 0) " · TP ${BybitPortfolio.fmtPrice(r.takeProfit)}" else "") +
                (if (r.trailingStop > 0) " · трейлинг ${BybitPortfolio.fmtPrice(r.trailingStop)}" else ""),
                color = BpMuted, fontSize = 11.sp)
        }
        // R92: «Спасатель» — анализ и план спасения позиции
        if (overview != null) {
            Spacer(Modifier.height(4.dp))
            RescueBlock(
                api = api, row = r,
                equity = overview.totalEquity,
                freeMargin = (overview.totalEquity - overview.totalMarginUsed)
                    .coerceAtLeast(overview.totalAvailable),
                managedBy = managedBy, testnet = testnet,
                stoppedIhgNote = stoppedIhgNote,
            )
        }
    }
}
