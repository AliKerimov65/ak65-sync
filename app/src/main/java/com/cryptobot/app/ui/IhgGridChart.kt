package com.cryptobot.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.cryptobot.app.bybit.BybitApi
import com.cryptobot.app.bybit.BybitEnv
import com.cryptobot.app.data.Candle
import com.cryptobot.app.data.Prefs
import com.cryptobot.app.engine.IhgConfig
import com.cryptobot.app.engine.IhgLegSide
import com.cryptobot.app.engine.Ihg2LegStatus
import com.cryptobot.app.engine.Ihg2State
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.min

// ═══ R126/R129/R201 + 7.2.0 (R206): живой график карточки IHG — НАТИВНЫЙ
// движок (Compose Canvas). WebView-зеркало УПРАЗДНЕНО: на части устройств
// WebView ненадёжен (чёрный экран), а наблюдаемость по доктрине R200-В2 не
// имеет права зависеть от хрупкого компонента. Полный функциональный паритет:
// свечи выбранного ТФ (публичный API Bybit /v5/market/kline), правая шкала
// цен с сеткой, ▬ позиции сторон (объём · средняя), - - до 3 живых ордеров
// каждой стороны в очереди (вход/тейк), ◆Т — метка закрытого круга (тейк),
// — текущая цена. Автообновление 5 с (ТФ ≤ 5м) / 15 с.

private val GcGreen = Color(0xFF2EBD85)   // Bybit up
private val GcRed = Color(0xFFF6465D)     // Bybit down
private val GcBlue = Color(0xFF58A6FF)
private val GcGold = Color(0xFFF7A600)    // золото Bybit — метки кругов
private val GcMuted = Color(0xFF8B949E)
private val GcBg = Color(0xFF121212)      // тёмный фон «как на бирже»
private val GcGrid = Color(0x14FFFFFF)    // сетка ~rgba(255,255,255,0.08)

/** Формат цены на графике. */
private fun gcFmtPrice(v: Double): String = when {
    v >= 1000 -> String.format(java.util.Locale.US, "%,.1f", v)
    v >= 10 -> String.format(java.util.Locale.US, "%.2f", v)
    v >= 0.1 -> String.format(java.util.Locale.US, "%.4f", v)
    else -> String.format(java.util.Locale.US, "%.6f", v)
}

private sealed class GcState {
    object Loading : GcState()
    data class Data(val candles: List<Candle>) : GcState()
    data class Error(val msg: String) : GcState()
}

/**
 * R126/R129 + 7.2.0 (R206): ЖИВОЙ график карточки IHG-бота — нативный движок:
 *  - свечи выбранного ТФ (1м/3м/5м/15м/30м/1ч; по умолчанию 1м) из публичного
 *    API Bybit, автообновление 5с/15с;
 *  - позиции сторон «как на бирже» ▬ — агрегат объёма и средней из сверки
 *    позиций Bybit (R125; paper — агрегат ног движка);
 *  - до 3 ближайших ЖИВЫХ ордеров каждой стороны - - (вход или тейк позиции);
 *  - ◆Т — метка закрытого круга ноги (тейк) из истории recentRounds;
 *  - текущая цена — синяя линия с меткой на правой шкале.
 */
@Composable
fun IhgGridChart(state: Ihg2State, config: IhgConfig, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val api = remember { BybitApi("", "", BybitEnv.MAINNET) }
    var retry by remember { mutableIntStateOf(0) }
    var tfMin by remember { mutableIntStateOf(1) }   // R129: ТФ 1/3/5/15/30/60; дефолт 1м
    // R310-В2: на 1м график питается от ленты ядра (те же бары, что видят
    // нейросеть и радар) — параллельный опрос Bybit не нужен и упраздняется
    val engineFeed = tfMin == 1 && state.chartCandles.size >= 30
    val gc by produceState<GcState>(GcState.Loading, config.symbol, tfMin, retry, engineFeed) {
        if (engineFeed) return@produceState
        suspend fun fetch(): GcState =
            runCatching { api.klines(config.symbol, tfMin.toString(), 96) }.fold(
                onSuccess = { list ->
                    if (list.isEmpty()) GcState.Error("нет данных") else GcState.Data(list)
                },
                onFailure = { GcState.Error(it.message ?: "ошибка сети") })
        value = fetch()
        while (true) {
            delay(if (tfMin <= 5) 5_000 else 15_000)   // R126/R129: живое обновление
            value = fetch()
        }
    }

    Column(modifier.fillMaxWidth()) {
        // R129: переключатель таймфрейма (ручной, сохранён; дефолт 1м)
        Row(modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly) {
            listOf(1 to "1м", 3 to "3м", 5 to "5м", 15 to "15м", 30 to "30м", 60 to "1ч")
                .forEach { (tf, label) ->
                    TextButton(onClick = { tfMin = tf }) {
                        Text(label, style = MaterialTheme.typography.bodySmall,
                            fontWeight = if (tf == tfMin) FontWeight.Bold else null,
                            color = if (tf == tfMin) GcBlue else GcMuted)
                    }
                }
        }
        if (!engineFeed) when (val s = gc) {
            GcState.Loading -> Text("⏳ загрузка живого графика (публичный API Bybit)…",
                color = GcMuted, style = MaterialTheme.typography.bodySmall)
            is GcState.Error -> {
                Text("график недоступен: ${s.msg}",
                    color = GcMuted, style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { retry++ }) {
                    Text("Повторить", style = MaterialTheme.typography.bodySmall)
                }
            }
            is GcState.Data -> GcProChart(state, s.candles, tfMin,
                "свечи: публичный API Bybit")
        }
        // R310-В2: зеркало Bybit на карточке — бары ленты ядра поверх опроса
        if (engineFeed) GcProChart(state, state.chartCandles, tfMin,
            "свечи 1м: лента ядра — зеркало Bybit")
    }
}

/** 7.10.0 (R224): до 3 ближайших ЖИВЫХ ориентиров стороны — выставленные входы
 *  ног и единый ТП позиции стороны (присутствует на бирже). */
private fun gcNearestOrders(state: Ihg2State, side: IhgLegSide, price: Double): List<Triple<Double, String, IhgLegSide>> {
    if (price <= 0) return emptyList()
    val c = ArrayList<Pair<Double, String>>()
    state.legs.forEach { l ->
        if (l.side != side) return@forEach
        if (l.status == Ihg2LegStatus.PLACED && l.limitPrice > 0)
            c += l.limitPrice to "вход"
    }
    val posTp = if (side == IhgLegSide.LONG) state.tpL else state.tpS
    if (posTp > 0) c += posTp to "тейк позиции"
    return c.sortedBy { abs(it.first - price) }.take(3)
        .map { Triple(it.first, it.second, side) }
}

/** 7.2.0 (R206): профессиональный нативный график — единственный движок. */
@Composable
private fun GcProChart(state: Ihg2State, candlesAll: List<Candle>, tfMin: Int,
                       srcLabel: String) {
    val candles = chartWindow(candlesAll, 90)
    val price = state.lastPrice.takeIf { it > 0 } ?: candles.lastOrNull()?.close ?: 0.0
    val ordL = gcNearestOrders(state, IhgLegSide.LONG, price)
    val ordS = gcNearestOrders(state, IhgLegSide.SHORT, price)

    // Y-диапазон: свечи + позиции сторон + ближайшие ордера + метки кругов
    val extra = mutableListOf<Double>()
    if (state.avgL > 0) extra += state.avgL
    if (state.avgS > 0) extra += state.avgS
    ordL.forEach { extra += it.first }
    ordS.forEach { extra += it.first }
    state.cycles.forEach { if (it.closePrice > 0) extra += it.closePrice }
    // R312-Г: исполненные ноги корзин тоже влияют на Y-диапазон (видны на графике)
    state.legs.forEach { if (it.status == Ihg2LegStatus.FILLED && it.fillPrice > 0)
        extra += it.fillPrice }
    // R313-Г: метки структуры (свипы/CHoCH) тоже влияют на Y-диапазон
    state.structMarks.forEach { m ->
        val p = m.split('|')
        if (p.size == 3) p[2].toDoubleOrNull()?.let { if (it > 0) extra += it }
    }
    // R415: уровни ПЛАНА тоже влияют на Y-диапазон — сетка видна целиком,
    // даже когда ни одна нога ещё не выставлена («ожидает касания»)
    state.activeCampaignPlan?.decisions?.forEach { if (it.limitPrice > 0) extra += it.limitPrice }
    val (rMin, rMax) = chartRange(candles, extra.filter { it > 0 })

    Canvas(Modifier.fillMaxWidth().height(256.dp)) {
        val w = size.width
        val h = size.height
        // R312-Г: снизу — шкала времени (HH:mm), над ней панель объёма
        val timeH = 16.dp.toPx()
        // R310-В2: панель объёма снизу (как в АЦТА и на Bybit)
        val volH = h * 0.13f
        val priceH = h - volH - timeH
        drawRect(GcBg, topLeft = Offset.Zero, size = size)
        val axisW = 58.dp.toPx()                       // правая полоса шкалы цен
        val chartW = (w - axisW).coerceAtLeast(40f)

        fun textPaint(color: Color, size: Float = 24f) = android.graphics.Paint().apply {
            textSize = size; this.color = color.toArgb(); isAntiAlias = true
        }

        // ── правая шкала цен: 4 горизонтальных уровня с подписями ──
        if (rMax > rMin) {
            val gp = textPaint(GcMuted, 22f)
            for (i in 0..4) {
                val pv = rMin + (rMax - rMin) * i / 4.0
                val y = priceToY(pv, rMin, rMax, priceH)
                drawLine(GcGrid, Offset(0f, y), Offset(chartW, y), strokeWidth = 1f)
                drawIntoCanvas { cv ->
                    cv.nativeCanvas.drawText(gcFmtPrice(pv), chartW + 6f, y + 8f, gp)
                }
            }
        }

        // ── свечи выбранного ТФ ──
        val step = candleStep(candles.size, chartW)
        val bodyW = step * 0.6f
        val wickW = 1.dp.toPx()
        candles.forEachIndexed { i, cnd ->
            val cx = i * step + step / 2f
            if (cx > chartW) return@forEachIndexed
            val col = if (cnd.close >= cnd.open) GcGreen else GcRed
            drawLine(col, Offset(cx, priceToY(cnd.high, rMin, rMax, priceH)),
                Offset(cx, priceToY(cnd.low, rMin, rMax, priceH)), strokeWidth = wickW)
            val yO = priceToY(cnd.open, rMin, rMax, priceH)
            val yC = priceToY(cnd.close, rMin, rMax, priceH)
            drawRect(col.copy(alpha = 0.9f),
                topLeft = Offset(cx - bodyW / 2f, min(yO, yC)),
                size = Size(bodyW, kotlin.math.max(abs(yC - yO), 1f)))
        }

        // ── R310-В2: объёмы баров (нормировка по максимуму окна) ──
        drawLine(GcGrid, Offset(0f, priceH), Offset(w, priceH), strokeWidth = 1f)
        val maxVol = candles.maxOfOrNull { it.volume } ?: 0.0
        if (maxVol > 0) {
            candles.forEachIndexed { i, cnd ->
                val cx = i * step + step / 2f
                if (cx > chartW) return@forEachIndexed
                val col = if (cnd.close >= cnd.open) GcGreen else GcRed
                val bh = ((cnd.volume / maxVol).toFloat() * (volH - 6f))
                if (bh > 0f) drawRect(col.copy(alpha = 0.45f),
                    topLeft = Offset(cx - bodyW / 2f, h - timeH - bh),
                    size = Size(bodyW, bh))
            }
        }

        // ── R312-Г: нижняя шкала времени (HH:mm, 4 метки по окну баров) ──
        if (candles.isNotEmpty() && step > 0f) {
            val tp = textPaint(GcMuted, 20f)
            val fmt = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
            val marks = 4
            drawLine(GcGrid, Offset(0f, h - timeH), Offset(w, h - timeH), strokeWidth = 1f)
            for (m in 0 until marks) {
                val bi = (candles.size - 1) * m / (marks - 1)
                val cx = bi * step + step / 2f
                if (cx > chartW) continue
                val label = fmt.format(java.util.Date(candles[bi].startTime))
                drawIntoCanvas { cv ->
                    cv.nativeCanvas.drawText(label,
                        (cx - tp.measureText(label) / 2f).coerceIn(0f, chartW - tp.measureText(label)),
                        h - 3f, tp)
                }
            }
        }

        // ── позиции сторон «как на бирже» (R125): агрегат объёма и средней ──
        fun exchPosLine(qty: Double, avg: Double, side: IhgLegSide) {
            if (qty <= 0 || avg <= 0) return
            val col = if (side == IhgLegSide.LONG) GcGreen else GcRed
            val yp = priceToY(avg, rMin, rMax, priceH).coerceIn(8f, priceH - 8f)
            drawLine(col.copy(alpha = 0.28f), Offset(0f, yp), Offset(chartW, yp),
                strokeWidth = 5.dp.toPx())   // широкая подложка
            drawLine(col, Offset(0f, yp), Offset(chartW, yp),
                strokeWidth = 1.6.dp.toPx()) // яркое ядро
            drawIntoCanvas { cv ->
                val p = textPaint(col, 26f)
                val txt = (if (side == IhgLegSide.LONG) "L позиция " else "S позиция ") +
                    gcFmtPrice(qty) + " · ср " + gcFmtPrice(avg)
                cv.nativeCanvas.drawText(txt, chartW - p.measureText(txt) - 6f, yp - 8f, p)
            }
        }
        exchPosLine(state.qtyL, state.avgL, IhgLegSide.LONG)
        exchPosLine(state.qtyS, state.avgS, IhgLegSide.SHORT)

        // ── до 3 ближайших живых ордеров каждой стороны ──
        val dash = PathEffect.dashPathEffect(floatArrayOf(10f, 8f))
        fun orderLine(ord: Triple<Double, String, IhgLegSide>, rank: Int) {
            val col = if (ord.third == IhgLegSide.LONG) GcGreen else GcRed
            val y = priceToY(ord.first, rMin, rMax, priceH).coerceIn(8f, priceH - 8f)
            drawLine(col.copy(alpha = when (rank) { 1 -> 0.9f; 2 -> 0.6f; else -> 0.4f }),
                Offset(0f, y), Offset(chartW, y),
                strokeWidth = (if (rank == 1) 1.4f else 1.0f).dp.toPx(),
                pathEffect = dash)
            drawIntoCanvas { cv ->
                val p = textPaint(col, if (rank == 1) 26f else 22f)
                val txt = (if (ord.third == IhgLegSide.LONG) "L" else "S") + " " + ord.second +
                    (if (rank > 1) " $rank" else "") + " " + gcFmtPrice(ord.first)
                cv.nativeCanvas.drawText(txt, 6f,
                    if (rank == 1) y - 6f else y + 22f * (rank - 1), p)
            }
        }
        ordL.forEachIndexed { i, o -> orderLine(o, i + 1) }
        ordS.forEachIndexed { i, o -> orderLine(o, i + 1) }

        // ── R415: уровни ПЛАНА, ещё не материализованные в ноги.
        //    Раньше «план жив · ожидает касания» был слепым пятном: ни линий,
        //    ни влияния на Y-диапазон. Теперь каждый уровень виден сразу ──
        val liveDecisionIds = state.legs.filter {
            it.status == Ihg2LegStatus.PLACED || it.status == Ihg2LegStatus.FILLED
        }.map { it.decisionId }.toSet()
        state.activeCampaignPlan?.decisions.orEmpty()
            .filter { it.limitPrice > 0 && it.decisionId !in liveDecisionIds }
            .forEachIndexed { i, d ->
                val col = (if (d.side == IhgLegSide.LONG) GcGreen else GcRed).copy(alpha = 0.5f)
                val y = priceToY(d.limitPrice, rMin, rMax, priceH).coerceIn(8f, priceH - 8f)
                drawLine(col, Offset(0f, y), Offset(chartW, y),
                    strokeWidth = 1.dp.toPx(), pathEffect = dash)
                drawIntoCanvas { cv ->
                    val p = textPaint(col, 20f)
                    val txt = (if (d.side == IhgLegSide.LONG) "L" else "S") +
                        " план ${i + 1} · " + gcFmtPrice(d.limitPrice)
                    cv.nativeCanvas.drawText(txt, chartW - p.measureText(txt) - 6f, y + 20f, p)
                }
            }

        // ── ◆Т — метки закрытых циклов (тейки) из кольца циклов ядра ──
        if (candles.isNotEmpty()) {
            val t0 = candles.first().startTime
            val t1 = candles.last().startTime
            state.cycles.forEach { r ->
                if (r.closePrice <= 0) return@forEach
                if (r.closeMs < t0 || r.closeMs > t1 + 600_000L) return@forEach
                var bi = 0
                var bd = Long.MAX_VALUE
                candles.forEachIndexed { i, cnd ->
                    val d = abs(cnd.startTime - r.closeMs)
                    if (d < bd) { bd = d; bi = i }
                }
                val cx = bi * step + step / 2f
                if (cx > chartW) return@forEach
                val cy = priceToY(r.closePrice, rMin, rMax, priceH).coerceIn(10f, priceH - 10f)
                val col = if (r.net >= 0) GcGold else GcRed
                drawCircle(col, radius = 9f, center = Offset(cx, cy))
                drawIntoCanvas { cv ->
                    val p = textPaint(Color(0xFF121212), 20f)
                    cv.nativeCanvas.drawText("Т", cx - p.measureText("Т") / 2f, cy + 7f, p)
                }
            }
        }

        // ── R312-Г: ▲/▼ — ИСПОЛНЕННЫЕ НОГИ корзин (каждая, по своей цене).
        //    Раньше рисовались только открытия ЗАКРЫТЫХ циклов — живых ног на
        //    графике не было, сетка работала незримо (претензия Али 08.10) ──
        if (candles.isNotEmpty()) {
            val t0 = candles.first().startTime
            val t1 = candles.last().startTime
            state.legs.forEach { l ->
                if (l.status != Ihg2LegStatus.FILLED || l.fillPrice <= 0 || l.filledMs <= 0)
                    return@forEach
                if (l.filledMs < t0 || l.filledMs > t1 + tfMin * 120_000L) return@forEach
                var bi = 0
                var bd = Long.MAX_VALUE
                candles.forEachIndexed { i, cnd ->
                    val d = abs(cnd.startTime - l.filledMs)
                    if (d < bd) { bd = d; bi = i }
                }
                val cx = bi * step + step / 2f
                if (cx > chartW) return@forEach
                val cy = priceToY(l.fillPrice, rMin, rMax, priceH).coerceIn(8f, priceH - 8f)
                val col = if (l.side == IhgLegSide.LONG) GcGreen else GcRed
                val path = Path()
                if (l.side == IhgLegSide.LONG) {   // ▲ под ценой входа ноги
                    path.moveTo(cx, cy + 8f); path.lineTo(cx - 6f, cy + 20f)
                    path.lineTo(cx + 6f, cy + 20f); path.close()
                } else {                           // ▼ над ценой входа ноги
                    path.moveTo(cx, cy - 8f); path.lineTo(cx - 6f, cy - 20f)
                    path.lineTo(cx + 6f, cy - 20f); path.close()
                }
                drawPath(path, col)
            }
        }

        // ── R313-Г: ◆ — метки СТРУКТУРЫ рынка (авторитет направления вместо ADX):
        //    свипы ликвидности (циан/янтарь) и смена характера CHoCH (зелёный/красный).
        //    Раньше манипулятивный вынос был невидим: ADX на пике низа кричал «вниз»,
        //    а график молчал — теперь структура рисует сам момент ловушки ──
        if (candles.isNotEmpty()) {
            val t0 = candles.first().startTime
            val t1 = candles.last().startTime
            state.structMarks.forEach { m ->
                val p = m.split('|')
                if (p.size != 3) return@forEach
                val ms = p[0].toLongOrNull() ?: return@forEach
                val kind = p[1]
                val mPrice = p[2].toDoubleOrNull() ?: return@forEach
                if (mPrice <= 0) return@forEach
                if (ms < t0 || ms > t1 + tfMin * 120_000L) return@forEach
                var bi = 0
                var bd = Long.MAX_VALUE
                candles.forEachIndexed { i, cnd ->
                    val d = abs(cnd.startTime - ms)
                    if (d < bd) { bd = d; bi = i }
                }
                val cx = bi * step + step / 2f
                if (cx > chartW) return@forEach
                val below = kind == "SWEEP_L" || kind == "CHOCH_UP"
                val col = when (kind) {
                    "SWEEP_L" -> Color(0xFF22D3EE)    // циан — вынос вниз + возврат
                    "SWEEP_S" -> Color(0xFFF59E0B)    // янтарь — вынос вверх + возврат
                    "CHOCH_UP" -> GcGreen             // смена характера вверх
                    else -> GcRed                     // CHOCH_DOWN
                }
                val cy = (priceToY(mPrice, rMin, rMax, priceH) +
                    if (below) 14f else -14f).coerceIn(8f, priceH - 8f)
                val path = Path()
                path.moveTo(cx, cy - 9f); path.lineTo(cx + 7f, cy)
                path.lineTo(cx, cy + 9f); path.lineTo(cx - 7f, cy); path.close()
                drawPath(path, col)
            }
        }

        // ── текущая цена ──
        if (price > 0) {
            val y = priceToY(price, rMin, rMax, priceH)
            drawLine(GcBlue, Offset(0f, y), Offset(w, y), strokeWidth = 1.5.dp.toPx())
            drawIntoCanvas { cv ->
                val p = textPaint(GcBlue, 24f)
                cv.nativeCanvas.drawText(gcFmtPrice(price), chartW + 6f, y - 6f, p)
            }
        }
    }
    val tfLabel = if (tfMin >= 60) "${tfMin / 60}ч" else "${tfMin}м"
    Text(
        "$tfLabel · ${candles.size} баров · $srcLabel · столбики объёма · " +
            "▬ позиция стороны (объём · средняя) · - - до 3 ордеров L/S (вход/тейк) · " +
            "▲/▼ — исполненные ноги · ◆Т — закрытый круг (тейк) · ◆ — свип/смена структуры · — цена · снизу время",
        color = GcMuted, style = MaterialTheme.typography.labelSmall)
}
