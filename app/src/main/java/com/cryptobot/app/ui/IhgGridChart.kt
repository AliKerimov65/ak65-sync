package com.cryptobot.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import com.cryptobot.app.data.Candle
import com.cryptobot.app.engine.*

private val GcGreen = Color(0xFF2EBD85)
private val GcRed = Color(0xFFF6465D)
private val GcBlue = Color(0xFF58A6FF)
private val GcGold = Color(0xFFF7A600)
private val GcMuted = Color(0xFF8B949E)
private val GcBg = Color(0xFF121212)
private val GcGrid = Color(0x14FFFFFF)

/** Нативный график питается только снимком сканера: собственных запросов нет. */
@Composable
fun IhgGridChart(state: Ihg3State, config: Ihg3Config, modifier: Modifier = Modifier) {
    val candles = state.chartCandles.takeLast(96)
    Column(modifier.fillMaxWidth()) {
        Text("1м · лента сканера · входы/TP/позиции", color = GcMuted, style = MaterialTheme.typography.labelSmall)
        Spacer(Modifier.height(4.dp))
        if (candles.size < 2 || state.lastPrice <= 0) {
            Box(Modifier.fillMaxWidth().height(210.dp), contentAlignment = androidx.compose.ui.Alignment.Center) {
                Text("Жду бары из задания сканера…", color = GcMuted, style = MaterialTheme.typography.bodySmall)
            }
            return@Column
        }
        val levels = mutableListOf(state.lastPrice)
        state.legs.filter { it.activeEntry || it.openPosition }.forEach {
            levels += it.limitPrice; if (it.tpPrice > 0) levels += it.tpPrice; if (it.fillPrice > 0) levels += it.fillPrice
        }
        candles.forEach { levels += it.high; levels += it.low }
        val minP = levels.minOrNull() ?: return@Column
        val maxP = levels.maxOrNull() ?: return@Column
        Canvas(Modifier.fillMaxWidth().height(230.dp)) {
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
            state.legs.filter { it.openPosition }.forEach {
                line(it.fillPrice, if (it.side == Ihg3Side.LONG) GcGreen else GcRed, width = 3f)
                line(it.tpPrice, GcGold, dashed = true)
            }
            line(state.lastPrice, GcBlue, width = 2.5f)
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
