package com.cryptobot.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import com.cryptobot.app.engine.Ihg1EventType
import com.cryptobot.app.engine.Ihg1Side
import com.cryptobot.app.engine.Ihg1State
import kotlin.math.abs

private val Ihg1ChartGreen = Color(0xFF2EBD85)
private val Ihg1ChartRed = Color(0xFFF6465D)
private val Ihg1ChartBlue = Color(0xFF58A6FF)
private val Ihg1ChartGold = Color(0xFFF7A600)
private val Ihg1ChartMuted = Color(0xFF8B949E)
private val Ihg1ChartWhite = Color(0xFFE6EDF3)
private val Ihg1ChartBg = Color(0xFF121212)
private val Ihg1ChartGrid = Color(0x14FFFFFF)

/** Минутный график карточки IHG1: данные только из серверного состояния, своих запросов нет. */
@Composable
fun Ihg1MinuteChart(state: Ihg1State, modifier: Modifier = Modifier) {
    val candles = state.chartCandles.takeLast(96)
    Column(modifier.fillMaxWidth()) {
        Text("1м · последние 96 баров · P0 · GRID · средние цены и TP сторон",
            color = Ihg1ChartMuted, style = MaterialTheme.typography.labelSmall)
        Text("G — GRID · T — TP стороны · ↑/↓ — trailing · M — ручное закрытие",
            color = Ihg1ChartMuted, style = MaterialTheme.typography.labelSmall)
        Spacer(Modifier.height(4.dp))
        if (candles.size < 2 || state.lastPrice <= 0) {
            Box(Modifier.fillMaxWidth().height(190.dp), contentAlignment = Alignment.Center) {
                Text("Жду минутные бары с VPS…", color = Ihg1ChartMuted,
                    style = MaterialTheme.typography.bodySmall)
            }
            return@Column
        }
        val firstMs = candles.first().startTime
        val lastMs = candles.last().startTime + 60_000L
        val markers = state.tradeEvents.filter {
            it.atMs in (firstMs - 60_000L)..(lastMs + 60_000L) && it.price > 0
        }.takeLast(24)
        val levels = mutableListOf(state.lastPrice)
        candles.forEach { levels += it.high; levels += it.low }
        if (state.anchorPrice > 0) levels += state.anchorPrice
        state.orders.filter { it.activeEntry || it.activeTakeProfit || it.openPosition }.forEach {
            if (it.limitPrice > 0) levels += it.limitPrice
            if (it.fillPrice > 0) levels += it.fillPrice
        }
        Ihg1Side.entries.forEach { side -> state.avg(side).takeIf { it > 0 }?.let { levels += it } }
        markers.forEach { levels += it.price }
        val minP = levels.minOrNull() ?: return@Column
        val maxP = levels.maxOrNull() ?: return@Column
        Canvas(Modifier.fillMaxWidth().height(230.dp)) {
            drawRect(Ihg1ChartBg)
            val left = 8f; val right = size.width - 72f; val top = 8f; val bottom = size.height - 20f
            val range = (maxP - minP).coerceAtLeast(minP * 0.0001)
            fun y(p: Double) = bottom - ((p - minP) / range * (bottom - top)).toFloat()
            repeat(5) { i ->
                val yy = top + (bottom - top) * i / 4f
                drawLine(Ihg1ChartGrid, Offset(left, yy), Offset(right, yy))
                val p = maxP - range * i / 4.0
                drawIntoCanvas {
                    it.nativeCanvas.drawText(ihg1ChartPrice(p), right + 6f, yy + 4f,
                        android.graphics.Paint().apply { color = Ihg1ChartMuted.toArgb(); textSize = 22f })
                }
            }
            val slot = (right - left) / candles.size
            val bodyW = (slot * 0.62f).coerceAtLeast(1.5f)
            candles.forEachIndexed { i, c ->
                val x = left + slot * i + slot / 2f
                val color = if (c.close >= c.open) Ihg1ChartGreen else Ihg1ChartRed
                drawLine(color, Offset(x, y(c.high)), Offset(x, y(c.low)), strokeWidth = 1.2f)
                val y1 = y(maxOf(c.open, c.close)); val y2 = y(minOf(c.open, c.close))
                drawRect(color, Offset(x - bodyW / 2f, y1), Size(bodyW, (y2 - y1).coerceAtLeast(1.2f)))
            }
            fun line(price: Double, color: Color, dashed: Boolean = false, width: Float = 2f) {
                if (price <= 0) return
                drawLine(color, Offset(left, y(price)), Offset(right, y(price)), strokeWidth = width,
                    pathEffect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(10f, 7f)) else null)
            }
            state.activeOrders().forEach {
                line(it.limitPrice, if (it.side == Ihg1Side.LONG) Ihg1ChartGreen else Ihg1ChartRed, dashed = true)
            }
            Ihg1Side.entries.forEach { side ->
                line(state.avg(side), Ihg1ChartGold, dashed = true, width = 1.6f)
                state.takeProfit(side)?.let { line(it.limitPrice, Ihg1ChartGold, width = 2.4f) }
            }
            line(state.anchorPrice, Ihg1ChartWhite, dashed = true, width = 1.5f)
            line(state.lastPrice, Ihg1ChartBlue, width = 2.5f)
            markers.forEachIndexed { index, event ->
                val nearest = candles.indices.minByOrNull { abs(candles[it].startTime - event.atMs) }
                    ?: return@forEachIndexed
                val x = left + slot * nearest + slot / 2f
                val color = when (event.type) {
                    Ihg1EventType.GRID_ENTRY, Ihg1EventType.HEDGE_ENTRY ->
                        if (event.side == Ihg1Side.LONG) Ihg1ChartGreen else Ihg1ChartRed
                    Ihg1EventType.SIDE_TP, Ihg1EventType.MANUAL_CLOSE -> Ihg1ChartGold
                    else -> Ihg1ChartBlue
                }
                val label = when (event.type) {
                    Ihg1EventType.GRID_ENTRY -> "G"
                    Ihg1EventType.HEDGE_ENTRY -> "H"
                    Ihg1EventType.TRAIL_UP -> "↑"
                    Ihg1EventType.TRAIL_DOWN -> "↓"
                    Ihg1EventType.SIDE_TP -> "T"
                    Ihg1EventType.MANUAL_CLOSE -> "M"
                }
                val yy = y(event.price).coerceIn(top + 12f, bottom - 12f) + if (index % 2 == 0) -7f else 7f
                drawCircle(color, radius = 10f, center = Offset(x, yy))
                drawIntoCanvas {
                    it.nativeCanvas.drawText(label, x - 5f, yy + 4f,
                        android.graphics.Paint().apply {
                            this.color = Ihg1ChartBg.toArgb(); textSize = 17f; isFakeBoldText = true
                        })
                }
            }
            drawIntoCanvas {
                it.nativeCanvas.drawText(ihg1ChartPrice(state.lastPrice), right + 6f, y(state.lastPrice) - 5f,
                    android.graphics.Paint().apply {
                        color = Ihg1ChartBlue.toArgb(); textSize = 23f; isFakeBoldText = true
                    })
            }
        }
    }
}

private fun ihg1ChartPrice(v: Double): String = when {
    v >= 1000 -> "%.1f".format(v)
    v >= 10 -> "%.2f".format(v)
    v >= 0.1 -> "%.4f".format(v)
    else -> "%.8f".format(v)
}
