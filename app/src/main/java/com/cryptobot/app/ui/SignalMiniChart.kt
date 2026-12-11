package com.cryptobot.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.unit.dp
import com.cryptobot.app.data.Candle
import kotlin.math.max
import kotlin.math.min

private val McUp = Color(0xFF3FB950)
private val McDown = Color(0xFFF85149)
private val McEntry = Color(0xFF58A6FF)
private val McSl = Color(0xFFF85149)
private val McTp = Color(0xFF3FB950)
private val McGrid = Color(0xFF2D333B)
private val McLive = Color(0xFFE6EDF3)

/**
 * R76: компактный свечной график сигнала (3м в карточке сигнала):
 * свечи OHLC + уровни: вход (синяя), стоп (красная), TP1–TP3 (зелёные)
 * и живая цена (сплошная линия). R117: «страховочный» уровень удалён —
 * стоп один, модельный. Без панелей RSI/объёма — миниатюра для карточки.
 */
@Composable
fun SignalMiniChart(
    candles: List<Candle>,
    entry: Double,
    stopLoss: Double,
    tp1: Double,
    tp2: Double,
    tp3: Double,
    livePrice: Double = 0.0,
    modifier: Modifier = Modifier,
    heightDp: Int = 140,
    cap: Int = SignalChartCap,   // R388: карточка монеты просит 200×1м
) {
    val visible = candles.takeLast(cap)
    if (visible.size < 5) return
    // Диапазон цен: свечи + все уровни (уровни обязаны попасть в кадр)
    var hi = visible.maxOf { it.high }
    var lo = visible.minOf { it.low }
    listOf(entry, stopLoss, tp1, tp2, tp3, livePrice).filter { it > 0 }.forEach {
        hi = max(hi, it); lo = min(lo, it)
    }
    val pad = ((hi - lo).takeIf { it > 0 } ?: 1.0) * 0.05
    val hiP = hi + pad
    val loP = lo - pad
    val rangeP = hiP - loP

    Canvas(modifier.fillMaxWidth().height(heightDp.dp)) {
        val w = size.width
        val h = size.height
        fun yOf(p: Double) = (h * (1.0 - (p - loP) / rangeP)).toFloat()
        fun xOf(i: Int) = w * (i + 0.5f) / visible.size
        val bodyW = max(2f, w / visible.size * 0.6f)

        // сетка — 3 горизонтали
        for (g in 0..3) {
            val y = h * g / 3f
            drawLine(McGrid, Offset(0f, y), Offset(w, y), 1f)
        }
        // свечи
        visible.forEachIndexed { i, c ->
            val x = xOf(i)
            val color = if (c.close >= c.open) McUp else McDown
            drawLine(color, Offset(x, yOf(c.high)), Offset(x, yOf(c.low)), 2f)
            val top = yOf(max(c.open, c.close))
            val bottom = yOf(min(c.open, c.close))
            drawRect(color, Offset(x - bodyW / 2, top),
                androidx.compose.ui.geometry.Size(bodyW, max(2f, bottom - top)))
        }
        // уровни (пунктир)
        val dash = PathEffect.dashPathEffect(floatArrayOf(10f, 8f))
        fun level(p: Double, color: Color, stroke: Float = 2.5f) {
            if (p <= 0) return
            drawLine(color, Offset(0f, yOf(p)), Offset(w, yOf(p)), stroke,
                pathEffect = dash)
        }
        level(stopLoss, McSl, 3f)
        level(entry, McEntry, 3f)
        level(tp1, McTp); level(tp2, McTp); level(tp3, McTp)
        // живая цена — сплошная линия поверх
        if (livePrice > 0) {
            drawLine(McLive, Offset(0f, yOf(livePrice)), Offset(w, yOf(livePrice)), 2.5f)
        }
    }
}

/** Кап свечей мини-графика сигнала (3м ≈ 5 часов обзора). */
private const val SignalChartCap = 100
