package com.cryptobot.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import com.cryptobot.app.engine.*
import kotlin.math.abs

private val GcGreen = Color(0xFF43E58B)
private val GcRed = Color(0xFFF27D85)
private val GcBlue = Color(0xFF77A7FF)
private val GcGold = Color(0xFFF0B90B)
private val GcMuted = Color(0xFF93A7AA)
private val GcWhite = Color(0xFFF2F5F4)
private val GcBg = Color(0xFF071619)
private val GcGrid = Color(0x14FFFFFF)

/** Нативный график питается только снимком сканера: собственных запросов нет. */
@Composable
fun IhgGridChart(state: Ihg3State, config: Ihg3Config, modifier: Modifier = Modifier) {
    val candles = state.chartCandles.takeLast(96)
    Column(modifier.fillMaxWidth()) {
        Text("1m · LOG grid · плавающие L/U · TP · breakout", color = GcMuted,
            style = MaterialTheme.typography.labelSmall)
        Text("В/+ вход · TP выход · L hedge · B корзина · M ручное",
            color = GcMuted, style = MaterialTheme.typography.labelSmall)
        Spacer(Modifier.height(4.dp))
        if (candles.size < 2 || state.lastPrice <= 0) {
            Box(Modifier.fillMaxWidth().height(210.dp).background(GcBg, RoundedCornerShape(14.dp)),
                contentAlignment = androidx.compose.ui.Alignment.Center) {
                Text("Жду бары из задания сканера…", color = GcMuted, style = MaterialTheme.typography.bodySmall)
            }
            return@Column
        }
        val firstMs = candles.first().startTime
        val lastMs = candles.last().startTime + 60_000L
        val markers = state.tradeEvents.filter { it.atMs in (firstMs - 60_000L)..(lastMs + 60_000L) }.takeLast(24)
        val levels = mutableListOf(state.lastPrice)
        state.legs.filter { it.activeEntry || it.openPosition }.forEach {
            levels += it.limitPrice
            if (it.tpPrice > 0) levels += it.tpPrice
            if (it.fillPrice > 0) levels += it.fillPrice
        }
        if (state.anchorL > 0) levels += state.anchorL
        if (state.anchorS > 0) levels += state.anchorS
        if (state.disasterL > 0) levels += state.disasterL
        if (state.disasterS > 0) levels += state.disasterS
        state.openLockLeg(state.lockSide ?: Ihg3Side.LONG)?.let {
            if (it.fillPrice > 0) levels += it.fillPrice
            if (it.tpPrice > 0) levels += it.tpPrice
        }
        markers.forEach { if (it.price > 0) levels += it.price }
        candles.forEach { levels += it.high; levels += it.low }
        val minP = levels.minOrNull() ?: return@Column
        val maxP = levels.maxOrNull() ?: return@Column
        Canvas(Modifier.fillMaxWidth().height(230.dp).clip(RoundedCornerShape(14.dp))) {
            drawRect(GcBg)
            val left = 8f; val right = size.width - 72f; val top = 8f; val bottom = size.height - 20f
            val range = (maxP - minP).coerceAtLeast(minP * 0.0001)
            fun y(p: Double) = bottom - ((p - minP) / range * (bottom - top)).toFloat()
            repeat(5) { i ->
                val yy = top + (bottom - top) * i / 4f
                drawLine(GcGrid, Offset(left, yy), Offset(right, yy))
                val p = maxP - range * i / 4.0
                drawIntoCanvas { it.nativeCanvas.drawText(gcPrice(p), right + 6f, yy + 4f,
                    android.graphics.Paint().apply { color = GcMuted.toArgb(); textSize = 22f }) }
            }
            val slot = (right - left) / candles.size
            val bodyW = (slot * 0.62f).coerceAtLeast(1.5f)
            candles.forEachIndexed { i, c ->
                val x = left + slot * i + slot / 2f
                val color = if (c.close >= c.open) GcGreen else GcRed
                drawLine(color, Offset(x, y(c.high)), Offset(x, y(c.low)), strokeWidth = 1.2f)
                val y1 = y(maxOf(c.open, c.close)); val y2 = y(minOf(c.open, c.close))
                drawRect(color, Offset(x - bodyW / 2f, y1), Size(bodyW, (y2 - y1).coerceAtLeast(1.2f)))
            }
            fun line(price: Double, color: Color, dashed: Boolean = false, width: Float = 2f) {
                if (price <= 0) return
                drawLine(color, Offset(left, y(price)), Offset(right, y(price)), strokeWidth = width,
                    pathEffect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(10f, 7f)) else null)
            }
            state.legs.filter { it.activeEntry }.forEach { line(it.limitPrice,
                if (it.side == Ihg3Side.LONG) GcGreen else GcRed, dashed = true) }
            state.legs.filter { it.openPosition && it.tpPrice > 0 }.forEach { leg ->
                line(leg.tpPrice, if (leg.isLock) GcBlue else GcGold,
                    dashed = true, width = 2.2f)
            }
            line(state.anchorL, GcWhite, dashed = true, width = 1.4f)
            line(state.anchorS, GcWhite, dashed = true, width = 1.4f)
            line(state.disasterL, GcRed, width = 1.8f)
            line(state.disasterS, GcRed, width = 1.8f)
            state.lockEntry.takeIf { it > 0 }?.let { line(it, GcBlue, dashed = true, width = 2.2f) }
            line(state.lastPrice, GcBlue, width = 2.5f)
            markers.forEachIndexed { index, event ->
                val nearest = candles.indices.minByOrNull { abs(candles[it].startTime - event.atMs) } ?: return@forEachIndexed
                val x = left + slot * nearest + slot / 2f
                val color = when (event.type) {
                    Ihg3TradeEventType.ENTRY, Ihg3TradeEventType.ADD -> if (event.side == Ihg3Side.LONG) GcGreen else GcRed
                    Ihg3TradeEventType.BASKET_TP, Ihg3TradeEventType.LOCK_TP,
                    Ihg3TradeEventType.BASKET_CLOSE -> GcGold
                    Ihg3TradeEventType.LOCK_ENTRY -> GcBlue
                    else -> GcWhite
                }
                val label = when (event.type) {
                    Ihg3TradeEventType.ENTRY -> "В"
                    Ihg3TradeEventType.ADD -> "+"
                    Ihg3TradeEventType.BASKET_TP -> "TP"
                    Ihg3TradeEventType.LOCK_ENTRY -> "L"
                    Ihg3TradeEventType.LOCK_TP -> "TP"
                    Ihg3TradeEventType.BASKET_CLOSE -> "B"
                    Ihg3TradeEventType.MANUAL_CLOSE -> "M"
                    Ihg3TradeEventType.INVALIDATION -> "X"
                    Ihg3TradeEventType.DISASTER -> "D"
                    Ihg3TradeEventType.TIMEOUT -> "T"
                }
                val yy = y(event.price).coerceIn(top + 12f, bottom - 12f) + if (index % 2 == 0) -7f else 7f
                drawCircle(color, radius = 10f, center = Offset(x, yy))
                drawIntoCanvas {
                    it.nativeCanvas.drawText(label, x - if (label.length > 1) 9f else 4f, yy + 4f,
                        android.graphics.Paint().apply {
                            this.color = GcBg.toArgb(); textSize = if (label.length > 1) 15f else 18f; isFakeBoldText = true
                        })
                }
            }
            drawIntoCanvas {
                it.nativeCanvas.drawText(gcPrice(state.lastPrice), right + 6f, y(state.lastPrice) - 5f,
                    android.graphics.Paint().apply { color = GcBlue.toArgb(); textSize = 23f; isFakeBoldText = true })
            }
        }
    }
}

private fun gcPrice(v: Double): String = when {
    v >= 1000 -> "%.1f".format(v); v >= 10 -> "%.2f".format(v); v >= 0.1 -> "%.4f".format(v); else -> "%.8f".format(v)
}
