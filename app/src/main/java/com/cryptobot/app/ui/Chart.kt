package com.cryptobot.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.unit.dp
import com.cryptobot.app.data.Candle
import com.cryptobot.app.indicators.Indicators
import kotlin.math.max
import kotlin.math.min

private val UpColor = Color(0xFF26A69A)
private val DownColor = Color(0xFFEF5350)
private val GridColor = Color(0xFF2D333B)
private val EmaFastColor = Color(0xFF58A6FF)
private val EmaSlowColor = Color(0xFFD29922)
private val AxisColor = Color(0xFF8B949E)

/**
 * Профессиональный свечной график:
 *  - свечи OHLC с тенями;
 *  - наложение EMA(21) и EMA(50);
 *  - нижняя панель объёмов;
 *  - опциональная панель RSI(14) с зонами 30/70;
 *  - ценовая сетка с подписями;
 *  - кроссхейр по нажатию: OHLC выбранной свечи.
 */
@Composable
fun CandleChart(
    candles: List<Candle>,
    modifier: Modifier = Modifier,
    showRsi: Boolean = true,
    maxCandles: Int = 120,
    onSelect: ((Candle) -> Unit)? = null,
) {
    val visible = candles.takeLast(maxCandles)
    if (visible.size < 5) return

    val closes = visible.map { it.close }
    val ema21 = Indicators.emaSeries(closes, 21)
    val ema50 = Indicators.emaSeries(closes, 50)
    val rsiSeries = if (showRsi) rsiSeriesOf(closes, 14) else emptyList()

    var selectedIdx = androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<Int?>(null) }

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(if (showRsi) 340.dp else 260.dp)
            .pointerInput(visible) {
                detectTapGestures { offset ->
                    val idx = ((offset.x / size.width) * visible.size).toInt()
                        .coerceIn(0, visible.size - 1)
                    selectedIdx.value = idx
                    onSelect?.invoke(visible[idx])
                }
            }
    ) {
        val w = size.width
        val priceH = size.height * (if (showRsi) 0.52f else 0.70f)
        val volTop = priceH + 6
        val volH = size.height * 0.14f
        val rsiTop = volTop + volH + 6
        val rsiH = size.height - rsiTop

        val hi = visible.maxOf { it.high }
        val lo = visible.minOf { it.low }
        val range = (hi - lo).takeIf { it > 0 } ?: 1.0
        val pad = range * 0.06
        val hiP = hi + pad
        val loP = lo - pad
        val rangeP = hiP - loP

        fun yOf(price: Double) = (priceH * (1.0 - (price - loP) / rangeP)).toFloat()
        fun xOf(i: Int) = w * (i + 0.5f) / visible.size
        val bodyW = max(2f, w / visible.size * 0.62f)

        // --- ценовая сетка ---
        val gridLines = 5
        for (g in 0..gridLines) {
            val price = loP + rangeP * g / gridLines
            val y = yOf(price)
            drawLine(GridColor, Offset(0f, y), Offset(w, y), 1f)
            drawContext.canvas.nativeCanvas.drawText(
                formatPrice(price), 4f, y - 4f,
                android.graphics.Paint().apply {
                    color = android.graphics.Color.GRAY
                    textSize = 22f
                }
            )
        }

        // --- свечи ---
        visible.forEachIndexed { i, c ->
            val x = xOf(i)
            val color = if (c.close >= c.open) UpColor else DownColor
            drawLine(color, Offset(x, yOf(c.high)), Offset(x, yOf(c.low)), 2f)
            val top = yOf(max(c.open, c.close))
            val bottom = yOf(min(c.open, c.close))
            drawRect(color, Offset(x - bodyW / 2, top), Size(bodyW, max(2f, bottom - top)))
        }

        // --- EMA overlay ---
        fun drawEma(series: List<Double>, color: Color) {
            val path = Path()
            var started = false
            series.forEachIndexed { i, v ->
                if (v <= 0) return@forEachIndexed
                val x = xOf(i); val y = yOf(v)
                if (!started) { path.moveTo(x, y); started = true } else path.lineTo(x, y)
            }
            drawPath(path, color, style = Stroke(width = 2.5f))
        }
        drawEma(ema21, EmaFastColor)
        drawEma(ema50, EmaSlowColor)

        // --- объёмы ---
        val maxVol = visible.maxOf { it.volume }.takeIf { it > 0 } ?: 1.0
        drawLine(GridColor, Offset(0f, volTop), Offset(w, volTop), 1f)
        visible.forEachIndexed { i, c ->
            val x = xOf(i)
            val h = (volH * (c.volume / maxVol)).toFloat()
            val color = if (c.close >= c.open) UpColor.copy(alpha = 0.55f) else DownColor.copy(alpha = 0.55f)
            drawRect(color, Offset(x - bodyW / 2, volTop + volH - h), Size(bodyW, h))
        }

        // --- RSI панель ---
        if (showRsi && rsiSeries.isNotEmpty()) {
            fun yRsi(v: Double) = (rsiTop + rsiH * (1.0 - v / 100.0)).toFloat()
            drawLine(GridColor, Offset(0f, rsiTop), Offset(w, rsiTop), 1f)
            // зоны 30/70
            drawRect(EmaFastColor.copy(alpha = 0.06f), Offset(0f, yRsi(70.0)), Size(w, yRsi(30.0) - yRsi(70.0)))
            drawLine(GridColor, Offset(0f, yRsi(70.0)), Offset(w, yRsi(70.0)), 1f)
            drawLine(GridColor, Offset(0f, yRsi(30.0)), Offset(w, yRsi(30.0)), 1f)
            drawContext.canvas.nativeCanvas.drawText(
                "RSI 70", 4f, yRsi(70.0) - 2f,
                android.graphics.Paint().apply { color = android.graphics.Color.GRAY; textSize = 20f })
            drawContext.canvas.nativeCanvas.drawText(
                "RSI 30", 4f, yRsi(30.0) - 2f,
                android.graphics.Paint().apply { color = android.graphics.Color.GRAY; textSize = 20f })
            val path = Path()
            var started = false
            rsiSeries.forEachIndexed { i, v ->
                if (v.isNaN()) return@forEachIndexed
                val x = xOf(i); val y = yRsi(v)
                if (!started) { path.moveTo(x, y); started = true } else path.lineTo(x, y)
            }
            drawPath(path, Color(0xFFBC8CFF), style = Stroke(width = 2.5f))
        }

        // --- кроссхейр ---
        selectedIdx.value?.let { idx ->
            if (idx in visible.indices) {
                val c = visible[idx]
                val x = xOf(idx)
                drawLine(AxisColor.copy(alpha = 0.6f), Offset(x, 0f), Offset(x, size.height), 1.5f)
                val y = yOf(c.close)
                drawLine(AxisColor.copy(alpha = 0.6f), Offset(0f, y), Offset(w, y), 1.5f)
                val txt = "O ${formatPrice(c.open)}  H ${formatPrice(c.high)}  L ${formatPrice(c.low)}  C ${formatPrice(c.close)}"
                drawContext.canvas.nativeCanvas.drawText(
                    txt, 10f, 26f,
                    android.graphics.Paint().apply {
                        color = android.graphics.Color.WHITE
                        textSize = 26f
                        isFakeBoldText = true
                    }
                )
            }
        }
    }
}

private fun rsiSeriesOf(closes: List<Double>, period: Int): List<Double> {
    if (closes.size < period + 2) return emptyList()
    val out = MutableList(closes.size) { Double.NaN }
    var gain = 0.0; var loss = 0.0
    for (i in 1..period) {
        val d = closes[i] - closes[i - 1]
        if (d >= 0) gain += d else loss -= d
    }
    var avgGain = gain / period
    var avgLoss = loss / period
    out[period] = if (avgLoss == 0.0) 100.0 else 100.0 - 100.0 / (1.0 + avgGain / avgLoss)
    for (i in period + 1 until closes.size) {
        val d = closes[i] - closes[i - 1]
        avgGain = (avgGain * (period - 1) + maxOf(d, 0.0)) / period
        avgLoss = (avgLoss * (period - 1) + maxOf(-d, 0.0)) / period
        out[i] = if (avgLoss == 0.0) 100.0 else 100.0 - 100.0 / (1.0 + avgGain / avgLoss)
    }
    return out
}

fun formatPrice(v: Double): String = when {
    v >= 1000 -> "%,.0f".format(v)
    v >= 10 -> "%.2f".format(v)
    v >= 0.1 -> "%.4f".format(v)
    else -> "%.6f".format(v)
}


// ==================== ОВЕРЛЕИ ГРИД-БОТА ====================

/** Горизонтальная линия уровня на графике. */
data class ChartLevel(
    val price: Double,
    val color: Color,
    val widthPx: Float = 2f,
    val dashed: Boolean = false,
    val label: String = "",
)

/** Точка-маркер сигнала на свече (по startTime бара). */
data class ChartMarker(
    val ts: Long,          // startTime бара (должен совпадать с ТФ графика)
    val price: Double,
    val isLong: Boolean,   // true — ЛОНГ (треугольник снизу), false — ШОРТ (сверху)
)

/**
 * Реальный свечной график Bybit с наложением уровней грид-бота:
 * границы сетки, уровни, открытые ноги (вход + цель закрытия) и живая цена.
 * [markers] — точки последних сигналов (сигнальный бот v2).
 */
@Composable
fun CandleChartWithLevels(
    candles: List<Candle>,
    levels: List<ChartLevel>,
    modifier: Modifier = Modifier,
    maxCandles: Int = 120,
    livePrice: Double = 0.0,
    markers: List<ChartMarker> = emptyList(),
) {
    val visible = candles.takeLast(maxCandles)
    if (visible.size < 5) return

    Canvas(modifier = modifier.fillMaxWidth().height(300.dp)) {
        val w = size.width
        val h = size.height
        val priceH = h * 0.78f
        val volTop = priceH + 4
        val volH = h - volTop

        var hi = visible.maxOf { it.high }
        var lo = visible.minOf { it.low }
        levels.forEach { if (it.price > 0) { hi = max(hi, it.price); lo = min(lo, it.price) } }
        if (livePrice > 0) { hi = max(hi, livePrice); lo = min(lo, livePrice) }
        val range = (hi - lo).takeIf { it > 0 } ?: 1.0
        val pad = range * 0.06
        val top = hi + pad
        val bottom = lo - pad
        fun y(p: Double): Float = ((priceH * (1.0 - (p - bottom) / (top - bottom)))).toFloat()

        val step = w / visible.size
        val bodyW = step * 0.7f

        // ценовая сетка
        val gridPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.parseColor("#8B949E"); textSize = 24f
        }
        for (i in 0..4) {
            val p = bottom + (top - bottom) * i / 4
            val gy = y(p)
            drawLine(GridColor, Offset(0f, gy), Offset(w, gy), strokeWidth = 1f)
            drawContext.canvas.nativeCanvas.drawText(
                com.cryptobot.app.ui.formatPrice(p), 6f, gy - 4f, gridPaint)
        }

        // свечи
        visible.forEachIndexed { i, c ->
            val x = i * step + step / 2
            val col = if (c.close >= c.open) UpColor else DownColor
            drawLine(col, Offset(x, y(c.high)), Offset(x, y(c.low)), strokeWidth = 2f)
            val bodyTop = y(max(c.open, c.close))
            val bodyBot = y(min(c.open, c.close))
            drawRect(col, Offset(x - bodyW / 2, bodyTop),
                Size(bodyW, (bodyBot - bodyTop).coerceAtLeast(1.5f)))
        }

        // уровни (границы, сетка, ноги)
        levels.forEach { lv ->
            if (lv.price <= 0) return@forEach
            // защита от max<min в coerceIn при очень малой высоте графика (priceH <= 0)
            val ly = y(lv.price).coerceIn(0f, priceH.coerceAtLeast(0f))
            val eff = if (lv.dashed)
                androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(14f, 10f), 0f)
                else null
            drawLine(lv.color, Offset(0f, ly), Offset(w, ly),
                strokeWidth = lv.widthPx, pathEffect = eff)
            if (lv.label.isNotEmpty()) {
                val lp = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                    color = lv.color.hashCode(); textSize = 24f; isFakeBoldText = true
                }
                // coerceIn(20f, priceH-4f) бросает при priceH-4f < 20f (низкий график) — проверяем диапазон
                val labelY = if (priceH - 4f > 20f) (ly - 6f).coerceIn(20f, priceH - 4f)
                    else (ly - 6f).coerceAtLeast(0f)
                drawContext.canvas.nativeCanvas.drawText(
                    lv.label, w - 8f - lp.measureText(lv.label), labelY, lp)
            }
        }

        // живая цена — метка справа
        if (livePrice > 0) {
            val py = y(livePrice).coerceIn(0f, priceH.coerceAtLeast(0f))
            drawLine(Color(0xFF58A6FF), Offset(0f, py), Offset(w, py),
                strokeWidth = 2.5f,
                pathEffect = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(8f, 6f), 0f))
            val pp = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = android.graphics.Color.parseColor("#58A6FF"); textSize = 28f; isFakeBoldText = true
            }
            val txt = com.cryptobot.app.ui.formatPrice(livePrice)
            drawRect(Color(0xFF0E1117), Offset(w - 10f - pp.measureText(txt), py - 20f),
                Size(pp.measureText(txt) + 8f, 30f))
            drawContext.canvas.nativeCanvas.drawText(txt, w - 6f - pp.measureText(txt), py + 4f, pp)
        }

        // точки-маркеры сигналов (привязка к свече по startTime)
        markers.forEach { m ->
            val idx = visible.indexOfFirst { it.startTime == m.ts }
                .takeIf { it >= 0 }
                ?: visible.indexOfLast { it.startTime <= m.ts }.takeIf { it >= 0 }
                ?: return@forEach
            val x = idx * step + step / 2
            val col = if (m.isLong) UpColor else DownColor
            val my = y(m.price).coerceIn(0f, priceH.coerceAtLeast(0f))
            val dy = if (m.isLong) 18f else -18f
            val tri = Path().apply {
                if (m.isLong) {
                    moveTo(x, my + dy + 14f); lineTo(x - 10f, my + dy + 30f)
                    lineTo(x + 10f, my + dy + 30f); close()
                } else {
                    moveTo(x, my + dy - 14f); lineTo(x - 10f, my + dy - 30f)
                    lineTo(x + 10f, my + dy - 30f); close()
                }
            }
            drawPath(tri, col)
            drawCircle(Color.White, 3.5f, Offset(x, my + dy + (if (m.isLong) 24f else -24f)))
        }

        // объёмы
        val maxVol = visible.maxOf { it.volume }.takeIf { it > 0 } ?: 1.0
        visible.forEachIndexed { i, c ->
            val x = i * step + step / 2
            val vh = ((c.volume / maxVol) * volH).toFloat()
            val col = if (c.close >= c.open) UpColor.copy(alpha = 0.5f) else DownColor.copy(alpha = 0.5f)
            drawRect(col, Offset(x - bodyW / 2, volTop + volH - vh), Size(bodyW, vh))
        }
    }
}
