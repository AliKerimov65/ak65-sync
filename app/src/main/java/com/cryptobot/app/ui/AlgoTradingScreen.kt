package com.cryptobot.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.cryptobot.app.bybit.BybitApi
import com.cryptobot.app.bybit.BybitEnv
import com.cryptobot.app.bybit.LivePriceFeed
import com.cryptobot.app.data.Candle
import com.cryptobot.app.data.Prefs
import com.cryptobot.app.data.PrefsAndroid
import com.cryptobot.app.engine.ScannerAuditor
import com.cryptobot.app.engine.ScannerOrderEngine
import com.cryptobot.app.engine.ScannerPerfStats
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val AtGreen = Color(0xFF3FB950)
private val AtRed = Color(0xFFF85149)
private val AtOrange = Color(0xFFD29922)
private val AtBlue = Color(0xFF58A6FF)
private val AtMuted = Color(0xFF8B949E)

private fun fmt2(v: Double): String =
    java.util.Locale.US.let { String.format(it, "%.2f", v) }

private fun fmtSigned2(v: Double): String =
    (if (v >= 0) "+" else "") + fmt2(v)

// R386: произвольная точность для настроек капсулы Б3 (fmt из Screens.kt приватен)
private fun fmt(v: Double, d: Int = 2): String =
    java.util.Locale.US.let { String.format(it, "%.${d}f", v) }

private fun fmtPct0(v: Double): String =
    String.format(Locale.US, "%.0f%%", v)

private fun pfText(pf: Double?): String = when {
    pf == null -> "—"
    pf == Double.POSITIVE_INFINITY -> "∞"
    else -> fmt2(pf)
}

/**
 * R401 «ЗАЧИСТКА»: вкладка AlgoTrading — пульт капсул Б1–Б4. Структура:
 *  ① «📈 Результативность (PRO)» — суммарные и по-капсульные метрики из
 *     накопителей CapsuleCum + кошелёк WalletMirror;
 *  ② четыре кнопки блоков — аккордеон, содержимое = капсульная секция
 *     своего блока ([BlockSection]): рубильник СИМ/БОЙ, состояние прохода,
 *     позиции с живым PnL, журнал капсулы;
 *  ③ строка статуса СИМ/БОЙ + часы UTC;
 *  ④ аудит журнала ордеров движка-наследия; ⑤ анализ MFE/MAE.
 * Маршрутизатор, общий сканер, карточки сигналов, мозги, ML-надстройка и
 * настройки спящего движка демонтированы R401 — на торговлю капсул они не
 * влияли (зомби-витрина). Каждая капсула автономна: свой датчик, мозг,
 * SIM-исполнитель, журнал (кольцо 400), своя сводка трафика.
 */
@Composable
fun AlgoTradingScreen() {
    val context = LocalContext.current
    val prefs = remember { PrefsAndroid.from(context) }
    val engine = remember { ScannerOrderEngine.get(context) }
    val orders by engine.orders.collectAsState()

    // R401 «ЗАЧИСТКА»: датчики сканирования живут в капсулах Б1–Б4
    // (B1Capsule/B2Capsule/B3Capsule/B4Capsule). Маршрутизатор, общий
    // сканер и SignalStore демонтированы R401.
    // R382: ТФ Блока 1 удалён с экрана — капсула Б1 имеет свой датчик (15м)
    // R382: дефолт Б2 — вкладка Б1 изъята (капсула)
    var openBlock by remember { mutableStateOf("B1") }

    // R401: тикер обновления капсульной шапки (10 с)
    val signalsTick by produceState(0) {
        while (true) { delay(10_000); value = value + 1 }
    }

    val liveMode = prefs.liveTradingEnabled && prefs.apiKey.isNotBlank() &&
        !prefs.insecureStorage
    val active = orders.filter { it.isActive }
    val closed = orders.filter { !it.isActive }
    val nowMs = System.currentTimeMillis()

    // R391: капсульная шапка результативности читает накопители CapsuleCum;
    // perf старого движка оставлен ТОЛЬКО для архивной строки внизу карточки
    val perf = remember(orders) {
        ScannerPerfStats.compute(orders, prefs.loadScannerPerfCum(), nowMs)
    }

    // Аудит эффективности и исполнения (рекомендации для доработки)
    // R388 «ФИНАЛЬНЫЙ ДЕМОНТАЖ»: аудит сканера (воронка прохода) удалён
    // вместе со ScannerLoop — воронки больше нет; остаются аудит
    // результативности, исполнения и сторож Б3 по живому журналу ордеров
    val auditItems = remember(orders) {
        ScannerAuditor.auditEffectiveness(closed) +
            ScannerAuditor.auditExecution(closed) +
            ScannerAuditor.auditB3AutoLoss(closed)
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 8.dp)) {

        // ---------- ШАПКА РЕЗУЛЬТАТИВНОСТИ (PRO) ----------
        CardBlock("📈 Результативность (PRO)") {
            // R290 «ВИТРИНА»: кошелёк аккаунта — единое зеркало (read-only;
            // первичный источник — зеркало IHG 60с, запасной — прямой опрос)
            val walletSnap by com.cryptobot.app.engine.WalletMirror.snap.collectAsState()
            LaunchedEffect(Unit) { com.cryptobot.app.engine.WalletMirror.attach() }
            val nowW = System.currentTimeMillis()
            walletSnap?.let { w ->
                val wFresh = w.isFresh(nowW)
                Row {
                    Text("🏦 Кошелёк: ${fmt2(w.equity)} USDT",
                        color = if (wFresh) AtBlue else AtMuted,
                        fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.weight(1f))
                    Text(if (wFresh) "замер " + java.text.SimpleDateFormat("HH:mm:ss",
                        java.util.Locale.US).format(java.util.Date(w.tsMs))
                        else "замер протух", color = if (wFresh) AtMuted else AtOrange,
                        style = MaterialTheme.typography.bodySmall)
                }
                if (w.available > 0 || w.marginUsed > 0)
                    Text("свободно ${fmt2(w.available)} USDT · маржа ${fmt2(w.marginUsedPct)}%" +
                        (if (w.posN > 0) " · позиций ${w.posN}" else "") +
                        " · ${w.source}", color = AtMuted,
                        style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(4.dp))
            } ?: Text("🏦 Кошелёк: замер ещё не поступал — появится после первого " +
                "опроса (нужны ключи Bybit и сеть)", color = AtMuted,
                style = MaterialTheme.typography.bodySmall)
            // ---------- R391: РЕЗУЛЬТАТИВНОСТЬ КАПСУЛ ----------
            // Источник — накопители CapsuleCum (b?cCum) + живые счётчики
            // капсул; обновление — тик signalsTick (10 с). Наследие старого
            // контура (телеметрия/советник/«по блокам») из карточки изъято —
            // капсулы автономны и не пользуются советником.
            val capIds = listOf("B1", "B2", "B3", "B4")
            val cumStats = remember(signalsTick) {
                capIds.map { com.cryptobot.app.capsule.CapsuleCum.load(prefs, it) } }
            val dayNet = com.cryptobot.app.capsule.B1Capsule.todayNet +
                com.cryptobot.app.capsule.B2Capsule.todayNet +
                com.cryptobot.app.capsule.B3Capsule.todayNet +
                com.cryptobot.app.capsule.B4Capsule.todayNet
            val dayClosed = com.cryptobot.app.capsule.B1Capsule.closedToday +
                com.cryptobot.app.capsule.B2Capsule.closedToday +
                com.cryptobot.app.capsule.B3Capsule.closedToday +
                com.cryptobot.app.capsule.B4Capsule.closedToday
            val openNow = com.cryptobot.app.capsule.B1Capsule.positions.size +
                com.cryptobot.app.capsule.B2Capsule.positions.size +
                com.cryptobot.app.capsule.B3Capsule.positions.size +
                com.cryptobot.app.capsule.B4Capsule.positions.size
            // R396/R398: у Б2/Б3 заявок больше нет (вход маркетом)
            val pendNow = com.cryptobot.app.capsule.B4Capsule.pendings.size
            val tNet = cumStats.sumOf { it.net }
            val tClosed = cumStats.sumOf { it.closed }
            val tWins = cumStats.sumOf { it.wins }
            val tGw = cumStats.sumOf { it.grossWin }
            val tGl = cumStats.sumOf { it.grossLoss }
            val tPf: Double? = when {
                tGl < 0.0 -> tGw / -tGl
                tGw > 0.0 -> Double.POSITIVE_INFINITY
                else -> null
            }
            val curve = remember(cumStats) {
                cumStats.flatMap { it.hist }.sortedBy { it.first }
                    .runningFold(0.0) { acc, e -> acc + e.second }.drop(1)
            }
            Spacer(Modifier.height(4.dp))
            if (tClosed == 0 && dayClosed == 0) {
                Text("Капсульных сделок пока нет — метрики появятся после " +
                    "первых закрытий Б1–Б4", color = AtMuted,
                    style = MaterialTheme.typography.bodySmall)
            } else {
                if (curve.size >= 2) {
                    EquitySparkline(curve)
                    Spacer(Modifier.height(4.dp))
                }
                Row {
                    Text("СЕГОДНЯ (UTC): ${fmtSigned2(dayNet)} USDT",
                        color = if (dayNet >= 0) AtGreen else AtRed,
                        fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.weight(1f))
                    Text("закрыто $dayClosed", color = AtMuted,
                        style = MaterialTheme.typography.bodySmall)
                }
                Spacer(Modifier.height(2.dp))
                Row {
                    Text("ВСЕГО: ${fmtSigned2(tNet)} USDT",
                        color = if (tNet >= 0) AtGreen else AtRed,
                        fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.weight(1f))
                    Text("PF ${pfText(tPf)}",
                        color = when {
                            tPf == null -> AtMuted
                            tPf < 1.0 -> AtRed
                            tPf < 1.3 -> AtOrange
                            else -> AtGreen
                        }, fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.bodySmall)
                }
                if (tClosed > 0) {
                    val tWr = tWins * 100.0 / tClosed
                    val tAvgW = if (tWins > 0) tGw / tWins else null
                    val tAvgL = if (tClosed - tWins > 0) tGl / (tClosed - tWins) else null
                    val tPayoff = if (tAvgW != null && tAvgL != null && tAvgL < 0.0)
                        tAvgW / -tAvgL else null
                    Text("Закрыто $tClosed · WR ${fmtPct0(tWr)} · " +
                        "матожидание ${fmtSigned2(tNet / tClosed)} USDT" +
                        (tPayoff?.let { " · payoff ${fmt2(it)}" } ?: ""),
                        color = AtMuted, style = MaterialTheme.typography.bodySmall)
                    Text("ср.выигрыш ${tAvgW?.let { fmtSigned2(it) } ?: "—"} / " +
                        "ср.проигрыш ${tAvgL?.let { fmtSigned2(it) } ?: "—"} · " +
                        "макс. серия убытков ${cumStats.maxOf { it.maxLossStreak }}",
                        color = AtMuted, style = MaterialTheme.typography.bodySmall)
                    Text("Досягаемость: TP1 ${fmtPct0(cumStats.sumOf { it.tp1 } * 100.0 / tClosed)} · " +
                        "TP2 ${fmtPct0(cumStats.sumOf { it.tp2 } * 100.0 / tClosed)} · " +
                        "TP3 ${fmtPct0(cumStats.sumOf { it.tp3 } * 100.0 / tClosed)}",
                        color = AtMuted, style = MaterialTheme.typography.bodySmall)
                    val best = cumStats.filter { it.bestSym != null }.maxByOrNull { it.bestNet }
                    val worst = cumStats.filter { it.worstSym != null }.minByOrNull { it.worstNet }
                    val bw = buildString {
                        if (best?.bestSym != null)
                            append("лучший ${best.bestSym} ${fmtSigned2(best.bestNet)}")
                        if (worst?.worstSym != null) {
                            if (isNotEmpty()) append(" · ")
                            append("худший ${worst.worstSym} ${fmtSigned2(worst.worstNet)}")
                        }
                    }
                    if (bw.isNotEmpty())
                        Text(bw, color = AtMuted, style = MaterialTheme.typography.bodySmall)
                }
                Text("В работе: $openNow позиций + $pendNow заявок (Б1–Б4)",
                    color = AtBlue, style = MaterialTheme.typography.bodySmall)
            }
            // R391 «АНТИ-ДУБЛЬ»: снимок занятых слотов «монета|направление»
            val expo = com.cryptobot.app.capsule.CapsuleExposure.snapshot()
            Text("🔒 Анти-дубль R391: " +
                if (expo.isEmpty()) "все слоты свободны"
                else "занято ${expo.size}: " +
                    expo.entries.joinToString(" · ") { "${it.key}→${it.value}" },
                color = AtMuted, style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(6.dp))
            Text("По капсулам:", color = AtMuted, fontWeight = FontWeight.Bold,
                style = MaterialTheme.typography.bodySmall)
            capIds.forEachIndexed { i, cap ->
                val cs = cumStats[i]
                val dNet: Double
                val dClosed: Int
                val inWork: Int
                val inPend: Int
                when (cap) {
                    "B1" -> { dNet = com.cryptobot.app.capsule.B1Capsule.todayNet
                        dClosed = com.cryptobot.app.capsule.B1Capsule.closedToday
                        inWork = com.cryptobot.app.capsule.B1Capsule.positions.size
                        inPend = 0 }
                    "B2" -> { dNet = com.cryptobot.app.capsule.B2Capsule.todayNet
                        dClosed = com.cryptobot.app.capsule.B2Capsule.closedToday
                        inWork = com.cryptobot.app.capsule.B2Capsule.positions.size
                        inPend = 0 }
                    "B3" -> { dNet = com.cryptobot.app.capsule.B3Capsule.todayNet
                        dClosed = com.cryptobot.app.capsule.B3Capsule.closedToday
                        inWork = com.cryptobot.app.capsule.B3Capsule.positions.size
                        inPend = 0 }
                    else -> { dNet = com.cryptobot.app.capsule.B4Capsule.todayNet
                        dClosed = com.cryptobot.app.capsule.B4Capsule.closedToday
                        inWork = com.cryptobot.app.capsule.B4Capsule.positions.size
                        inPend = com.cryptobot.app.capsule.B4Capsule.pendings.size }
                }
                Row {
                    Text(capsuleLabel(cap), color = AtMuted,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f))
                    Text("${fmtSigned2(cs.net)} USDT",
                        color = if (cs.net >= 0) AtGreen else AtRed,
                        fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.bodySmall)
                }
                Text("сегодня ${fmtSigned2(dNet)} · закрыто всего ${cs.closed}" +
                    (if (cs.closed > 0) " · WR ${fmtPct0(cs.winRate)}" else "") +
                    (if (dClosed > 0) " · сегодня закрыто $dClosed" else "") +
                    " · в работе $inWork" + (if (inPend > 0) " + $inPend заявок" else ""),
                    color = AtMuted, style = MaterialTheme.typography.bodySmall)
            }
            // Архив старого контура (до капсульной архитектуры R382–R387):
            // история прежнего движка — справочно, в метрики капсул не входит
            if (perf.total.closed > 0) {
                Spacer(Modifier.height(4.dp))
                Text("Архив старого контура: ${fmtSigned2(perf.total.pnl)} USDT · " +
                    "закрыто ${perf.total.closed} · WR ${fmtPct0(perf.total.winRate)} " +
                    "— история прежнего движка, в капсульные метрики не входит",
                    color = AtMuted, style = MaterialTheme.typography.bodySmall)
            }
        }
        // ---------- R284: ЧЕТЫРЕ БЛОКА ЕДИНОГО КОНТУРА (аккордеон) ----------
        AccordionCardBlock("🧩 Блоки стратегий — капсулы (R401)", expandedInit = true) {
            Text("Каждый блок — автономная капсула: свой датчик, мозг, " +
                "SIM-исполнитель, журнал и рубильник СИМ/БОЙ на своей вкладке. " +
                "Кнопка открывает содержимое своего блока.",
                color = AtMuted, style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(4.dp))
            // R94: веса 1f — все ТРИ кнопки всегда видны на любой ширине
            // (до фикса ряд без весов уходил за край экрана и Блок 3 терялся)
            Row(Modifier.fillMaxWidth()) {
                // R383 «ВКЛАДКА Б1»: кнопка Б1 возвращена — вкладка капсульная
                FilterChip(selected = openBlock == "B1", onClick = { openBlock = "B1" },
                    modifier = Modifier.weight(1f),
                    label = { Text("Б1 · Капсула",
                        style = MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.Center, maxLines = 2,
                        modifier = Modifier.fillMaxWidth()) })
                Spacer(Modifier.width(6.dp))
                FilterChip(selected = openBlock == "B2", onClick = { openBlock = "B2" },
                    modifier = Modifier.weight(1f),
                    label = { Text("Б2 · Фейд выноса" + (if ("B2" in prefs.liveBlocks) " 🔴" else ""),
                        style = MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.Center, maxLines = 2,
                        modifier = Modifier.fillMaxWidth()) })
                Spacer(Modifier.width(6.dp))
                FilterChip(selected = openBlock == "B3", onClick = { openBlock = "B3" },
                    modifier = Modifier.weight(1f),
                    label = { Text("Б3 · Свип-снайпер" + (if ("B3" in prefs.liveBlocks) " 🔴" else ""),
                        style = MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.Center, maxLines = 2,
                        modifier = Modifier.fillMaxWidth()) })
                Spacer(Modifier.width(6.dp))
                FilterChip(selected = openBlock == "B4", onClick = { openBlock = "B4" },
                    modifier = Modifier.weight(1f),
                    label = { Text("Б4 · Лимитник" + (if ("B4" in prefs.liveBlocks) " 🔴" else ""),
                        style = MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.Center, maxLines = 2,
                        modifier = Modifier.fillMaxWidth()) })
            }
        }

        // ---------- Содержимое ОТКРЫТОГО блока (R93: независимый раздел) ----------
        BlockSection(openBlock)

        // ---------- R401 «ЗАЧИСТКА»: статус контура (витрина маршрутизатора
        // демонтирована — её ячейки/ML/лимиты были зомби спящего движка) ----------
        Text(
            if (liveMode) "Live-допуск открыт: блоки с переключателем БОЙ торгуют на Bybit, остальные — симуляция"
            else "Все блоки в симуляции: нет ключей, небезопасное хранилище или мастер Live выключен",
            color = if (liveMode) AtRed else AtBlue,
            style = MaterialTheme.typography.bodySmall)
        val utcClock = remember {
            java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).apply {
                timeZone = java.util.TimeZone.getTimeZone("UTC") } }
        Text("Сейчас ${utcClock.format(java.util.Date(nowMs))} UTC",
            color = AtMuted, style = MaterialTheme.typography.bodySmall)
        Spacer(Modifier.height(4.dp))

        // R147: журнал движка ордеров переехал в Настройки → «Журналы ботов».

        // ---------- Аудит контура ----------
        // R388: интегральный аудит по живому журналу ордеров — эффективность,
        // исполнение, причины закрытий по блокам (аудит воронки сканера
        // демонтирован вместе со ScannerLoop)
        AccordionCardBlock("🧭 Аудит контура — эффективность и исполнение (R388)") {
            if (auditItems.isEmpty()) {
                Text("Данных для аудита пока нет — появятся после первых закрытых " +
                    "ордеров контура (живой журнал)",
                    color = AtMuted, style = MaterialTheme.typography.bodySmall)
            } else {
                auditItems.forEach { item ->
                    val (icon, color) = when (item.level) {
                        ScannerAuditor.Level.OK -> "✅" to AtGreen
                        ScannerAuditor.Level.WARN -> "⚠️" to AtOrange
                        ScannerAuditor.Level.CRIT -> "🔴" to AtRed
                    }
                    Spacer(Modifier.height(3.dp))
                    Text("$icon [${item.area}] ${item.text}", color = color,
                        style = MaterialTheme.typography.bodySmall)
                    item.recommendation?.let {
                        Text("   → Рекомендация: $it", color = AtMuted,
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

/**
 * R401 «ЗАЧИСТКА»: вкладка блока = капсула. Наследие единого контура
 * (карточки мозгов, лента решений маршрутизатора, события датчика,
 * настройки спящего движка) демонтировано вместе с маршрутизатором —
 * у каждого блока своя капсульная секция: рубильник, состояние,
 * позиции с живым PnL, журнал.
 */
@Composable
private fun BlockSection(block: String) {
    val context = LocalContext.current
    val prefs = remember { PrefsAndroid.from(context) }
    when (block) {
        "B1" -> B1CapsuleSection(prefs)
        "B2" -> B2CapsuleSection(prefs)
        "B3" -> B3CapsuleSection(prefs)
        "B4" -> B4CapsuleSection(prefs)
    }
}

/** Кривая ПнЛ (кумулятивный нетто закрытых живого окна) — про-функция шапки. */
@Composable
private fun EquitySparkline(curve: List<Double>) {
    val color = if (curve.last() >= 0) AtGreen else AtRed
    Canvas(Modifier.fillMaxWidth().height(56.dp)) {
        val w = size.width
        val h = size.height
        val lo = curve.min()
        val hi = curve.max()
        val range = ((hi - lo).takeIf { it > 0 } ?: 1.0)
        val path = Path()
        curve.forEachIndexed { i, v ->
            val x = w * i / (curve.size - 1).coerceAtLeast(1)
            val y = (h * 0.92f) - ((v - lo) / range * h * 0.84f).toFloat()
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        if (lo < 0 && hi > 0) {
            val y0 = (h * 0.92f) - ((0.0 - lo) / range * h * 0.84f).toFloat()
            drawLine(Color(0xFF2D333B), androidx.compose.ui.geometry.Offset(0f, y0),
                androidx.compose.ui.geometry.Offset(w, y0), 1f)
        }
        drawPath(path, color = color,
            style = androidx.compose.ui.graphics.drawscope.Stroke(3f))
    }
}

// ---------- R383 «ВКЛАДКА Б1»: полная капсульная вкладка Блока 1 ----------
// Всё, что касается контура Б1: рубильник, состояние прохода, карточки
// открытых монет с живым PnL, полный журнал капсулы.
@Composable
private fun B1CapsuleSection(prefs: com.cryptobot.app.data.Prefs) {
    val cap = com.cryptobot.app.capsule.B1Capsule
    var enabled by remember { mutableStateOf(prefs.b1CapsuleEnabled) }
    // обновление снимка капсулы раз в 5 с (состояние — @Volatile поля)
    val tick by produceState(0) { while (true) { delay(5_000); value += 1 } }
    val positions = remember(tick, enabled) { cap.positions }
    val prices = remember(tick, enabled) { cap.lastPrices }
    val passInfo = remember(tick, enabled) { cap.lastPassInfo }
    val todayNet = remember(tick, enabled) { cap.todayNet }
    val closedToday = remember(tick, enabled) { cap.closedToday }
    val equity = remember(tick, enabled) { prefs.b1cSimEquity }
    // R389: настройки Б1 — состояние для карточки «⚙️ Настройки капсулы»
    var b1MaxOpen by remember { mutableStateOf(prefs.b1cMaxOpen) }
    var b1RiskPct by remember { mutableStateOf(prefs.b1cRiskPct) }
    var b1Equity by remember { mutableStateOf(prefs.b1cSimEquity) }
    // R388 «КАРТОЧКА МОНЕТЫ»: нажатие на открытую монету — график 1м + уровни
    var coinCard by remember { mutableStateOf<CoinCardParams?>(null) }

    // R389: все карточки вкладок капсул — аккордеоны с памятью состояния (Prefs)
    AccordionCardBlock("🛰 Б1-КАПСУЛА — автономный контур · SIM",
        expandedInit = true, persistKey = "b1_head") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Свой датчик (15m, топ-30 поля боя) · свой мозг «Снайпер» " +
                    "(глубокий свип EQL + возврат + объём ≥1.5×SMA, RR до пула ≥3, " +
                    "пол риска ≥3×комиссии) · свой журнал · советник не подключён",
                    color = AtMuted, style = MaterialTheme.typography.bodySmall)
            }
            Switch(enabled, {
                enabled = it; prefs.b1CapsuleEnabled = it
                if (it) cap.ensureLoop(com.cryptobot.app.CryptoBotApp.instance)
            })
        }
        Spacer(Modifier.height(4.dp))
        Text(if (enabled) "РУБИЛЬНИК: ВКЛ — $passInfo"
            else "РУБИЛЬНИК: ВЫКЛ — датчик и мозг остановлены, нагрузка ноль",
            color = if (enabled) AtGreen else AtMuted,
            fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall)
    }

    // R413: тумблер надстройки направления (общий для Б1–Б4)
    DirectionFilterCard(prefs, tick)

    // R389 «НАСТРОЙКИ Б1»: карточка настроек капсулы (шаблон — карточки Б2/Б4)
    AccordionCardBlock("⚙️ Настройки капсулы",
        expandedInit = false, persistKey = "b1_set") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Открытых монет одновременно: $b1MaxOpen (1–5)",
                color = AtMuted, style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f))
            TextButton(onClick = {
                val next = if (b1MaxOpen >= 5) 1 else b1MaxOpen + 1
                b1MaxOpen = next; prefs.b1cMaxOpen = next
            }) { Text("Изменить", color = AtBlue, style = MaterialTheme.typography.bodySmall) }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Риск на сделку: ${fmt(b1RiskPct, 2)}% SIM-эквити (0.25–2.0)",
                color = AtMuted, style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f))
            TextButton(onClick = {
                val opts = listOf(0.25, 0.5, 0.75, 1.0, 1.5, 2.0)
                val idx = opts.indexOfFirst { it >= b1RiskPct - 1e-9 }
                    .let { if (it < 0) 3 else it }
                val next = opts[(idx + 1) % opts.size]
                b1RiskPct = next; prefs.b1cRiskPct = next
            }) { Text("Изменить", color = AtBlue, style = MaterialTheme.typography.bodySmall) }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("SIM-эквити капсулы: ${fmt2(b1Equity)} USDT",
                color = AtMuted, style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f))
            TextButton(onClick = {
                val opts = listOf(100.0, 250.0, 500.0, 1000.0, 2500.0, 5000.0, 10000.0)
                val idx = opts.indexOfFirst { it >= b1Equity }.let { if (it < 0) 3 else it }
                val next = opts[(idx + 1) % opts.size]
                b1Equity = next; prefs.b1cSimEquity = next
            }) { Text("Изменить", color = AtBlue, style = MaterialTheme.typography.bodySmall) }
        }
        Text("Механика «Снайпера» — уставная (не настраивается): ТФ 15м, " +
            "RR до пула ≥3, пол риска ≥3×комиссии, TP1 1R (50%) → стоп в БУ.",
            color = AtMuted, style = MaterialTheme.typography.bodySmall)
    }

    AccordionCardBlock("📊 Состояние капсулы",
        expandedInit = true, persistKey = "b1_state") {
        Text("Нетто дня: ${fmtSigned2(todayNet)} USDT",
            color = if (todayNet >= 0) AtGreen else AtRed,
            fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall)
        Text("Закрыто сегодня: $closedToday · эквити SIM ${fmt2(equity)} USDT · " +
            "риск/сделку ${fmt(prefs.b1cRiskPct, 2)}% · слоты " +
            "${positions.size}/${prefs.b1cMaxOpen}",
            color = AtMuted, style = MaterialTheme.typography.bodySmall)
    }

    // ---------- Карточки открытых монет (как было ранее у Б1) ----------
    AccordionCardBlock("💼 Открытые монеты (${positions.size})",
        expandedInit = true, persistKey = "b1_pos") {
        if (positions.isEmpty()) {
            Text("Нет открытых позиций — капсула ждёт глубокий свип EQL " +
                "с возвратом за уровень.",
                color = AtMuted, style = MaterialTheme.typography.bodySmall)
        } else {
            positions.forEach { p ->
                val price = prices[p.symbol] ?: 0.0
                val unreal = if (price > 0)
                    (price - p.entry) * p.qty * p.fracLeft -
                        p.qty * p.fracLeft * (p.entry + price) * 0.055 / 100.0
                else 0.0
                val stageTxt = if (p.stage >= 1)
                    "после TP1 · стоп в БУ+комса · осталось ${(p.fracLeft * 100).toInt()}%"
                else "полный объём · до TP1"
                Column(Modifier.fillMaxWidth().clickable {
                    // R388: карточка монеты — 1м-график, уровни, живой PnL
                    coinCard = CoinCardParams(
                        capsule = "Б1 · Капсула",
                        symbol = p.symbol, longSide = true,
                        entry = p.entry, sl = p.sl, tp1 = p.tp1, tp2 = p.tp2,
                        qtyText = "×${fmt2(p.qty * p.fracLeft)} (остаток)",
                        infoLines = listOf(stageTxt + (if (p.realized != 0.0)
                            " · зафиксировано ${fmtSigned2(p.realized)} USDT" else "")),
                        fmtP = { v -> cap.fmtP(v) },
                        pnlOf = { px -> (px - p.entry) * p.qty * p.fracLeft -
                            p.qty * p.fracLeft * (p.entry + px) * 0.055 / 100.0 + p.realized })
                }) {
                    Text("${p.symbol} ЛОНГ ×${fmt2(p.qty * p.fracLeft)}",
                        fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.bodySmall)
                    Text("вход ${cap.fmtP(p.entry)} · SL ${cap.fmtP(p.sl)} · " +
                        "TP1 ${cap.fmtP(p.tp1)} · TP2 ${cap.fmtP(p.tp2)}",
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall)
                    Text(stageTxt +
                        (if (p.realized != 0.0) " · зафиксировано ${fmtSigned2(p.realized)} USDT" else ""),
                        color = AtMuted, style = MaterialTheme.typography.bodySmall)
                    if (price > 0) {
                        val dSl = (price - p.sl) / p.sl * 100.0
                        val dTp = (p.tp2 - price) / price * 100.0
                        Text("цена ${cap.fmtP(price)} · PnL ${fmtSigned2(unreal)} USDT · " +
                            "до SL ${fmt2(dSl)}% · до TP2 ${fmt2(dTp)}%",
                            fontFamily = FontFamily.Monospace,
                            color = if (unreal >= 0) AtGreen else AtRed,
                            style = MaterialTheme.typography.bodySmall)
                    } else {
                        Text("живой цены пока нет — появится после прохода датчика",
                            color = AtMuted, style = MaterialTheme.typography.bodySmall)
                    }
                    Spacer(Modifier.height(6.dp))
                }
            }
        }
    }

    // ---------- R389: единый журнал капсул (выпадающий список Б1–Б4 + экспорт) ----------
    CapsuleJournalCard(defaultCapsule = "B1", tick = tick)

    // R388: диалог карточки монеты (открывается нажатием на позицию выше)
    coinCard?.let { CoinCardDialog(it) { coinCard = null } }
}

/**
 * R385 «Б2-КАПСУЛА»: вкладка Блока 2 «Скальпер» — целиком капсульная
 * (шаблон — вкладка Б1, урок vc377: капсулирование ≠ удаление UI).
 */
@Composable
private fun B2CapsuleSection(prefs: com.cryptobot.app.data.Prefs) {
    val cap = com.cryptobot.app.capsule.B2Capsule
    var enabled by remember { mutableStateOf(prefs.b2cEnabled) }
    val tick by produceState(0) { while (true) { delay(5_000); value += 1 } }
    val positions = remember(tick, enabled) { cap.positions }
    val prices = remember(tick, enabled) { cap.lastPrices }
    val priceTimes = remember(tick, enabled) { cap.lastPriceTimes }
    val tradeLedger = remember(tick, enabled) { cap.tradeLedger() }
    val uiScope = rememberCoroutineScope()
    val passInfo = remember(tick, enabled) { cap.lastPassInfo }
    val todayNet = remember(tick, enabled) { cap.todayNet }
    val closedToday = remember(tick, enabled) { cap.closedToday }
    val winsToday = remember(tick, enabled) { cap.winsToday }
    var maxOpen by remember { mutableStateOf(prefs.b2cMaxOpen) }
    var depAuto by remember { mutableStateOf(prefs.b2cDepositAuto) }
    var depManual by remember { mutableStateOf(prefs.b2cDepositManualUsdt) }
    val deposit = remember(tick, depAuto, depManual) { cap.depositLimit(prefs) }
    val depMode = remember(tick, depAuto) { cap.depositModeLabel(prefs) }
    val nowMs = System.currentTimeMillis()
    var coinCard by remember { mutableStateOf<CoinCardParams?>(null) }

    AccordionCardBlock("🛰 Б2-КАПСУЛА — Скальп-фейд · SIM", expandedInit = true, persistKey = "b2_head") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("B2 v2 · REST-only Bybit V5 · SWEEP→RECLAIM→ACCEPTED→ENTRY→MANAGE→EXIT · " +
                    "ложный вынос Donchian-36 на закрытых 5m и возврат в канал. Вход только по " +
                    "свежей REST-котировке через taker-fill с повторными correct-side/anti-chase/" +
                    "stop/net-RR проверками. MANAGE каждые 20 с независимо от слотов и вселенной; " +
                    "TP1 1R 50%→BE издержек, TP2 у противоположной ликвидности, инвалидация фейда, " +
                    "MFE-стагнация 15 мин и disaster-cap 60 мин. Нетто включает gap/slippage, " +
                    "maker/taker fees и funding. Не более 3 позиций одной стороны.",
                    color = AtMuted, style = MaterialTheme.typography.bodySmall)
            }
            Switch(enabled, {
                enabled = it; prefs.b2cEnabled = it
                if (it) cap.ensureLoop(com.cryptobot.app.CryptoBotApp.instance)
            })
        }
        Spacer(Modifier.height(4.dp))
        Text(if (enabled) "РУБИЛЬНИК: ВКЛ — $passInfo"
            else "РУБИЛЬНИК: ВЫКЛ — датчик и мозг остановлены, нагрузка ноль",
            color = if (enabled) AtGreen else AtMuted,
            fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall)
        Text("LIVE заблокирован. Ноль сделок теперь диагностируется воронкой: проход, scanned, " +
            "каждый reject, последний сигнал и ENTRY. Прибыльность не заявляется до чистой SIM-эпохи.",
            color = AtMuted, style = MaterialTheme.typography.bodySmall)
    }

    DirectionFilterCard(prefs, tick)

    AccordionCardBlock("⚙️ Настройки капсулы", expandedInit = false, persistKey = "b2_set") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Открытых монет одновременно: $maxOpen (1–5)",
                color = AtMuted, style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f))
            TextButton(onClick = {
                val next = if (maxOpen >= 5) 1 else maxOpen + 1
                maxOpen = next; prefs.b2cMaxOpen = next
            }) { Text("Изменить", color = AtBlue, style = MaterialTheme.typography.bodySmall) }
        }
        Text("При полном лимите DISCOVERY останавливается, MANAGE продолжается. " +
            "Позиции резервируют слоты; event-ID и cooldown сохраняются после restart.",
            color = AtMuted, style = MaterialTheme.typography.labelSmall)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Лимит депозита: ${fmt2(deposit)} USDT ($depMode)",
                    color = AtMuted, style = MaterialTheme.typography.bodySmall)
                Text("авто — от кошелька Bybit (для будущего LIVE); риск/сделку 0.5% лимита",
                    color = AtMuted, style = MaterialTheme.typography.bodySmall)
            }
            Switch(depAuto, { depAuto = it; prefs.b2cDepositAuto = it })
        }
        if (!depAuto) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Ручной лимит: ${fmt2(depManual)} USDT",
                    color = AtMuted, style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f))
                TextButton(onClick = {
                    val opts = listOf(100.0, 250.0, 500.0, 1000.0, 2500.0, 5000.0, 10000.0)
                    val idx = opts.indexOfFirst { it >= depManual }.let { if (it < 0) 3 else it }
                    val next = opts[(idx + 1) % opts.size]
                    depManual = next; prefs.b2cDepositManualUsdt = next
                }) { Text("Изменить", color = AtBlue, style = MaterialTheme.typography.bodySmall) }
            }
        }
    }

    AccordionCardBlock("📊 Состояние капсулы", expandedInit = true, persistKey = "b2_state") {
        Text("Нетто дня (UTC): ${fmtSigned2(todayNet)} USDT",
            color = if (todayNet >= 0) AtGreen else AtRed,
            fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall)
        Text("Закрыто сегодня: $closedToday" +
            (if (closedToday > 0) " · WR ${(winsToday * 100) / closedToday}%" else "") +
            " · депозит ${fmt2(deposit)} USDT · риск/сделку 0.5% · слоты ${positions.size}/$maxOpen",
            color = AtMuted, style = MaterialTheme.typography.bodySmall)
        Text(passInfo, fontFamily = FontFamily.Monospace,
            color = AtMuted, style = MaterialTheme.typography.bodySmall)
    }

    AccordionCardBlock("💼 Открытые монеты (${positions.size})", expandedInit = true, persistKey = "b2_pos") {
        if (positions.isEmpty()) {
            Text("Нет открытых позиций. Это не «мёртвое молчание»: фактический проход и причины " +
                "отсева видны выше; рабочие события не подменяются искусственными сделками.",
                color = AtMuted, style = MaterialTheme.typography.bodySmall)
        } else {
            positions.forEach { pos ->
                val price = prices[pos.symbol] ?: 0.0
                val ageSec = priceTimes[pos.symbol]?.let { ((nowMs - it) / 1000L).coerceAtLeast(0L) }
                val dir = if (pos.longSide) 1.0 else -1.0
                val unreal = if (price > 0.0)
                    (price - pos.entry) * dir * pos.qty -
                        pos.initQty * pos.entry * 0.055 / 100.0 -
                        pos.qty * price * 0.055 / 100.0 + pos.realizedNet + pos.fundingNet
                else pos.realizedNet + pos.fundingNet
                val stagnantMin = ((nowMs - pos.lastProgressMs) / 60_000L).coerceAtLeast(0L)
                val capLeftMin = ((3_600_000L - (nowMs - pos.bornMs)) / 60_000L).coerceAtLeast(0L)
                val stageTxt = if (pos.stage >= 1)
                    "после TP1 · BE ${cap.fmtP(pos.sl)} · TP2 ${cap.fmtP(pos.tp2)}"
                else "полный объём · TP1 ${cap.fmtP(pos.tp1)} (1R) · TP2 ${cap.fmtP(pos.tp2)}"
                Column {
                    Column(Modifier.fillMaxWidth().clickable {
                        coinCard = CoinCardParams(
                            capsule = "Б2 v2 · SCALP-FADE · REST-only",
                            symbol = pos.symbol, longSide = pos.longSide,
                            entry = pos.entry, sl = pos.sl, tp1 = pos.tp1, tp2 = pos.tp2,
                            qtyText = "×${fmt2(pos.qty)} (из ${fmt2(pos.initQty)})",
                            infoLines = listOf("$stageTxt · без нового MFE $stagnantMin мин · " +
                                "disaster-cap через $capLeftMin мин", "event ${pos.eventId}"),
                            fmtP = { v -> cap.fmtP(v) },
                            pnlOf = { px -> (px - pos.entry) * dir * pos.qty -
                                pos.initQty * pos.entry * 0.055 / 100.0 -
                                pos.qty * px * 0.055 / 100.0 + pos.realizedNet + pos.fundingNet },
                            restOnly = true)
                    }) {
                        Text("${pos.symbol} ${if (pos.longSide) "ЛОНГ" else "ШОРТ"} ×${fmt2(pos.qty)}",
                            fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall)
                        Text("вход ${cap.fmtP(pos.entry)} (taker fill) · SL ${cap.fmtP(pos.sl)} " +
                            "(${fmt2(pos.riskPct)}%)", fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.bodySmall)
                        Text("$stageTxt · MFE ${fmt(pos.mfeR, 2)}R / MAE ${fmt(pos.maeR, 2)}R · " +
                            "без прогресса $stagnantMin мин · funding ${fmtSigned2(pos.fundingNet)}",
                            color = AtMuted, style = MaterialTheme.typography.bodySmall)
                        if (price > 0.0) {
                            Text("REST ${cap.fmtP(price)} · возраст ${ageSec ?: "—"} с · " +
                                "PnL нетто ${fmtSigned2(unreal)} USDT",
                                fontFamily = FontFamily.Monospace,
                                color = if (unreal >= 0.0) AtGreen else AtRed,
                                style = MaterialTheme.typography.bodySmall)
                        } else {
                            Text("Свежая REST-цена появится на активном MANAGE-тике",
                                color = AtMuted, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val notional = pos.qty * pos.entry
                        val pctDep = if (deposit > 0.0) notional / deposit * 100.0 else 0.0
                        val riskLeft = kotlin.math.abs(pos.entry - pos.sl) * pos.qty
                        Text("размер ${fmt2(notional)} USDT (${fmt(pctDep, 1)}% депозита) · " +
                            "до стопа −${fmt2(riskLeft)} USDT (план)",
                            fontFamily = FontFamily.Monospace,
                            color = AtMuted, style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.weight(1f))
                        TextButton(onClick = {
                            uiScope.launch {
                                val ok = cap.manualClose(prefs, pos.id)
                                android.widget.Toast.makeText(
                                    com.cryptobot.app.CryptoBotApp.instance,
                                    if (ok) "${pos.symbol}: закрыто по свежей REST-цене (SIM taker)"
                                    else "${pos.symbol}: не закрыто — REST недоступен или позиция уже закрыта",
                                    android.widget.Toast.LENGTH_SHORT).show()
                            }
                        }) { Text("✖ Закрыть", color = AtRed, style = MaterialTheme.typography.bodySmall) }
                    }
                    Spacer(Modifier.height(6.dp))
                }
            }
        }
    }

    AccordionCardBlock("📒 Реестр сделок B2 v2 (${tradeLedger.size})", expandedInit = false, persistKey = "b2_ledger") {
        if (tradeLedger.isEmpty()) {
            Text("Закрытых сделок B2 v2 пока нет. Event-ID, R, MFE/MAE, fees, funding, latency " +
                "и причина выхода сохраняются отдельно от журнала сканера.",
                color = AtMuted, style = MaterialTheme.typography.bodySmall)
        } else {
            tradeLedger.take(30).forEach { line ->
                Text(line, fontFamily = FontFamily.Monospace,
                    color = AtMuted, style = MaterialTheme.typography.bodySmall)
            }
        }
    }

    CapsuleJournalCard(defaultCapsule = "B2", tick = tick)
    coinCard?.let { CoinCardDialog(it) { coinCard = null } }
}

/**
 * R407 «Б3 V2 — REST-СВИП-СНАЙПЕР»: вкладка Блока 3. REST-only датчик,
 * события/кандидаты, структурные TP1/TP2, MFE/MAE и стагнация, постоянный
 * ledger, ручное закрытие по свежей REST-цене и настройки риска/ТФ.
 */
@Composable
private fun B3CapsuleSection(prefs: com.cryptobot.app.data.Prefs) {
    val cap = com.cryptobot.app.capsule.B3Capsule
    var enabled by remember { mutableStateOf(prefs.b3cEnabled) }
    val tick by produceState(0) { while (true) { delay(5_000); value += 1 } }
    val positions = remember(tick, enabled) { cap.positions }
    val candidates = remember(tick, enabled) { cap.activeCandidates }
    val prices = remember(tick, enabled) { cap.lastPrices }
    val tradeLedger = remember(tick, enabled) { cap.tradeLedger() }
    val uiScope = rememberCoroutineScope()
    val passInfo = remember(tick, enabled) { cap.lastPassInfo }
    val todayNet = remember(tick, enabled) { cap.todayNet }
    val closedToday = remember(tick, enabled) { cap.closedToday }
    val winsToday = remember(tick, enabled) { cap.winsToday }
    val tfLabel = remember(tick, enabled) { cap.tfLabelNow }
    val setupStats = remember(tick, enabled) { cap.setupStatsLines(prefs) }
    var maxOpen by remember { mutableStateOf(prefs.b3cMaxOpen) }
    var depAuto by remember { mutableStateOf(prefs.b3cDepositAuto) }
    var depManual by remember { mutableStateOf(prefs.b3cDepositManualUsdt) }
    val deposit = remember(tick, depAuto, depManual) { cap.depositLimit(prefs) }
    val depMode = remember(tick, depAuto) { cap.depositModeLabel(prefs) }
    val nowMs = System.currentTimeMillis()
    // R388 «КАРТОЧКА МОНЕТЫ»: нажатие на открытую монету — график 1м + уровни
    var coinCard by remember { mutableStateOf<CoinCardParams?>(null) }

    AccordionCardBlock("🛰 Б3-КАПСУЛА — Разворотный скальпер · SIM",
        expandedInit = true, persistKey = "b3_head") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("B3 v2 · строго REST Bybit V5, без WebSocket · крипто-юнивёрс топ-80 · " +
                    "ТФ $tfLabel · событие ARMED→PIERCING→RETURNED→ACCEPTED→ENTRY→MANAGE→EXIT · " +
                    "исторический свип 1H только вооружает свежий retest · единый quality gate " +
                    "объёма/фитиля/глубины/funding · вход после acceptance на правильной стороне " +
                    "уровня · стоп за фактическим экстремумом · TP у противоположной ликвидности, " +
                    "50%→Б/У, 30%→структурный раннер · MFE/MAE и стагнация вместо календарного " +
                    "тайм-стопа · честные SIM-филы, fees/funding и постоянный ledger · " +
                    "позиции+кандидаты резервируют слоты: при полном лимите DISCOVERY OFF, MANAGE продолжается",
                    color = AtMuted, style = MaterialTheme.typography.bodySmall)
            }
            Switch(enabled, {
                enabled = it; prefs.b3cEnabled = it
                if (it) cap.ensureLoop(com.cryptobot.app.CryptoBotApp.instance)
            })
        }
        Spacer(Modifier.height(4.dp))
        Text(if (enabled) "РУБИЛЬНИК: ВКЛ — $passInfo"
            else "РУБИЛЬНИК: ВЫКЛ — датчик и мозг остановлены, нагрузка ноль",
            color = if (enabled) AtGreen else AtMuted,
            fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall)
        Text("LIVE заблокирован. Контур работает только в SIM и начинает чистую " +
            "эпоху B3 v2; решение о LIVE возможно лишь после положительной SIM-эпохи и команды Ali.",
            color = AtMuted, style = MaterialTheme.typography.bodySmall)
    }

    // R413: тумблер надстройки направления (общий для Б1–Б4)
    DirectionFilterCard(prefs, tick)

    AccordionCardBlock("⚙️ Настройки капсулы",
        expandedInit = false, persistKey = "b3_set") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Открытых монет одновременно: $maxOpen (1–5)",
                color = AtMuted, style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f))
            TextButton(onClick = {
                val next = if (maxOpen >= 5) 1 else maxOpen + 1
                maxOpen = next; prefs.b3cMaxOpen = next
            }) { Text("Изменить", color = AtBlue, style = MaterialTheme.typography.bodySmall) }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Риск на сделку: ${fmt(prefs.scannerB3RiskPct, 2)}% лимита (0.5–1.0)",
                color = AtMuted, style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f))
            TextButton(onClick = {
                val opts = listOf(0.5, 0.75, 1.0)
                val idx = opts.indexOfFirst { it >= prefs.scannerB3RiskPct - 1e-9 }
                    .let { if (it < 0) 1 else it }
                prefs.scannerB3RiskPct = opts[(idx + 1) % opts.size]
            }) { Text("Изменить", color = AtBlue, style = MaterialTheme.typography.bodySmall) }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Рабочий ТФ: ${prefs.scannerTfB3Mode} (AUTO shadow — торговый базовый 15м, не переключает)",
                color = AtMuted, style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f))
            TextButton(onClick = {
                val opts = listOf("AUTO", "5", "15", "30", "60", "240", "720")
                val idx = opts.indexOf(prefs.scannerTfB3Mode).let { if (it < 0) 0 else it }
                prefs.scannerTfB3Mode = opts[(idx + 1) % opts.size]
            }) { Text("Изменить", color = AtBlue, style = MaterialTheme.typography.bodySmall) }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Стагнация: ×${fmt(prefs.scannerB3TimeStopMult, 1)} × 6 баров ТФ (потолок 6ч) · " +
                "выход при отсутствии нового MFE; старые флэт/продление в B3 v2 не действуют",
                color = AtMuted, style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f))
            TextButton(onClick = {
                val opts = listOf(1.0, 1.5, 2.0, 3.0)
                val idx = opts.indexOfFirst { it >= prefs.scannerB3TimeStopMult - 1e-9 }
                    .let { if (it < 0) 1 else it }
                prefs.scannerB3TimeStopMult = opts[(idx + 1) % opts.size]
            }) { Text("Множ.", color = AtBlue, style = MaterialTheme.typography.bodySmall) }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Лимит депозита: ${fmt2(deposit)} USDT ($depMode)",
                    color = AtMuted, style = MaterialTheme.typography.bodySmall)
                Text("авто — от кошелька Bybit (для будущего LIVE)",
                    color = AtMuted, style = MaterialTheme.typography.bodySmall)
            }
            Switch(depAuto, { depAuto = it; prefs.b3cDepositAuto = it })
        }
        if (!depAuto) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Ручной лимит: ${fmt2(depManual)} USDT",
                    color = AtMuted, style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f))
                TextButton(onClick = {
                    val opts = listOf(100.0, 250.0, 500.0, 1000.0, 2500.0, 5000.0, 10000.0)
                    val idx = opts.indexOfFirst { it >= depManual }.let { if (it < 0) 3 else it }
                    val next = opts[(idx + 1) % opts.size]
                    depManual = next; prefs.b3cDepositManualUsdt = next
                }) { Text("Изменить", color = AtBlue, style = MaterialTheme.typography.bodySmall) }
            }
        }
    }

    AccordionCardBlock("📊 Состояние капсулы",
        expandedInit = true, persistKey = "b3_state") {
        Text("Нетто дня (UTC): ${fmtSigned2(todayNet)} USDT",
            color = if (todayNet >= 0) AtGreen else AtRed,
            fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall)
        Text("Закрыто сегодня: $closedToday" +
            (if (closedToday > 0) " · WR ${(winsToday * 100) / closedToday}%" else "") +
            " · депозит ${fmt2(deposit)} USDT · риск/сделку " +
            "${fmt(prefs.scannerB3RiskPct, 2)}% · слоты " +
            "${positions.size + candidates.size}/$maxOpen (позиции ${positions.size} + кандидаты ${candidates.size}) · ТФ $tfLabel",
            color = AtMuted, style = MaterialTheme.typography.bodySmall)
        if (setupStats.isNotEmpty()) {
            Spacer(Modifier.height(2.dp))
            setupStats.forEach { line ->
                Text(line, fontFamily = FontFamily.Monospace,
                    color = AtMuted, style = MaterialTheme.typography.bodySmall)
            }
        }
    }

    AccordionCardBlock("💼 Открытые монеты (${positions.size})",
        expandedInit = true, persistKey = "b3_pos") {
        if (positions.isEmpty()) {
            Text("Нет открытых позиций. При свободных слотах REST-датчик ждёт " +
                "качественный свип, свежий retest и acceptance; при полном лимите поиск отключён.",
                color = AtMuted, style = MaterialTheme.typography.bodySmall)
        } else {
            positions.forEach { pos ->
                val price = prices[pos.symbol] ?: 0.0
                val dir = if (pos.longSide) 1.0 else -1.0
                val unreal = if (price > 0.0)
                    (price - pos.entry) * dir * pos.qty -
                        pos.initQty * pos.entry * 0.055 / 100.0 -
                        pos.qty * price * 0.055 / 100.0 +
                        pos.realizedNet + pos.fundingNet
                else pos.realizedNet + pos.fundingNet
                val stagnantMin = ((nowMs - pos.lastProgressMs) / 60_000L).coerceAtLeast(0)
                val stageTxt = when {
                    pos.stage >= 2 -> "структурный раннер ${(pos.qty / pos.initQty * 100).toInt()}% · " +
                        "стоп ${cap.fmtP(pos.sl)} · без нового MFE $stagnantMin мин"
                    pos.stage == 1 && pos.tp2 <= 0.0 ->
                        "после TP1 · структурный раннер ${(pos.qty / pos.initQty * 100).toInt()}% · " +
                            "Б/У ${cap.fmtP(pos.sl)} · без нового MFE $stagnantMin мин"
                    pos.stage == 1 -> "после TP1 · Б/У ${cap.fmtP(pos.sl)} · осталось " +
                        "${(pos.qty / pos.initQty * 100).toInt()}% → TP2 ${cap.fmtP(pos.tp2)}"
                    else -> "полный объём · защитный стоп ${cap.fmtP(pos.sl)} · " +
                        "без нового MFE $stagnantMin мин"
                }
                Column {
                    Column(Modifier.fillMaxWidth().clickable {
                        coinCard = CoinCardParams(
                            capsule = "Б3 v2 · REST-only [${pos.setup.name}]",
                            symbol = pos.symbol, longSide = pos.longSide,
                            entry = pos.entry, sl = pos.sl,
                            tp1 = pos.tp1, tp2 = pos.tp2,
                            qtyText = "×${fmt2(pos.qty)} (из ${fmt2(pos.initQty)})",
                            infoLines = listOf(stageTxt + " · TF ${pos.tfMin}м" +
                                (if (pos.realizedNet != 0.0)
                                    " · зафиксировано ${fmtSigned2(pos.realizedNet)} USDT" else "")),
                            fmtP = { v -> cap.fmtP(v) },
                            pnlOf = { px -> (px - pos.entry) * dir * pos.qty -
                                pos.initQty * pos.entry * 0.055 / 100.0 -
                                pos.qty * px * 0.055 / 100.0 +
                                pos.realizedNet + pos.fundingNet },
                            restOnly = true)
                    }) {
                        Text("${pos.symbol} ${if (pos.longSide) "ЛОНГ" else "ШОРТ"} " +
                            "[${pos.setup.name}] ×${fmt2(pos.qty)} · TF ${pos.tfMin}м",
                            fontWeight = FontWeight.Bold,
                            style = MaterialTheme.typography.bodySmall)
                        Text("вход ${cap.fmtP(pos.entry)} (taker fill) · SL ${cap.fmtP(pos.sl)} · " +
                            "структурный TP1 ${cap.fmtP(pos.tp1)}" +
                            (if (pos.tp2 > 0.0) " · TP2 ${cap.fmtP(pos.tp2)}" else " · TP2 нет"),
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.bodySmall)
                        Text(stageTxt + " · MFE ${fmt(pos.mfeR, 2)}R / MAE ${fmt(pos.maeR, 2)}R" +
                            " · funding ${fmtSigned2(pos.fundingNet)}" +
                            (if (pos.realizedNet != 0.0)
                                " · зафиксировано ${fmtSigned2(pos.realizedNet)} USDT" else ""),
                            color = AtMuted, style = MaterialTheme.typography.bodySmall)
                        if (price > 0.0) {
                            Text("REST-цена ${cap.fmtP(price)} · PnL нетто ${fmtSigned2(unreal)} USDT",
                                fontFamily = FontFamily.Monospace,
                                color = if (unreal >= 0.0) AtGreen else AtRed,
                                style = MaterialTheme.typography.bodySmall)
                        } else {
                            Text("REST-цена появится на следующем активном тике",
                                color = AtMuted, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val notional = pos.qty * pos.entry
                        val pctDep = if (deposit > 0.0) notional / deposit * 100.0 else 0.0
                        val riskLeft = kotlin.math.abs(pos.entry - pos.sl) * pos.qty
                        Text("размер ${fmt2(notional)} USDT (${fmt(pctDep, 1)}% депозита)" +
                            " · до стопа −${fmt2(riskLeft)} USDT (план)",
                            fontFamily = FontFamily.Monospace,
                            color = AtMuted, style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.weight(1f))
                        TextButton(onClick = {
                            uiScope.launch {
                                val ok = cap.manualClose(prefs, pos.id)
                                android.widget.Toast.makeText(
                                    com.cryptobot.app.CryptoBotApp.instance,
                                    if (ok) "${pos.symbol}: закрыто по свежей REST-цене (SIM taker)"
                                    else "${pos.symbol}: не закрыто — REST недоступен или позиция уже закрыта",
                                    android.widget.Toast.LENGTH_SHORT).show()
                            }
                        }) {
                            Text("✖ Закрыть", color = AtRed,
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                }
            }
        }
    }

    AccordionCardBlock("📒 Реестр сделок B3 v2 (${tradeLedger.size})",
        expandedInit = false, persistKey = "b3_ledger") {
        if (tradeLedger.isEmpty()) {
            Text("Закрытых сделок B3 v2 пока нет. Event-ID, TF, R, MFE/MAE, fees и funding " +
                "сохраняются в постоянном реестре.",
                color = AtMuted, style = MaterialTheme.typography.bodySmall)
        } else {
            tradeLedger.take(30).forEach { line ->
                Text(line, fontFamily = FontFamily.Monospace,
                    color = AtMuted, style = MaterialTheme.typography.bodySmall)
            }
        }
    }

    // ---------- R389: единый журнал капсул (выпадающий список Б1–Б4 + экспорт) ----------
    CapsuleJournalCard(defaultCapsule = "B3", tick = tick)
    // R388: диалог карточки монеты (открывается нажатием на позицию выше)
    coinCard?.let { CoinCardDialog(it) { coinCard = null } }
}


/** R387 «Б4-КАПСУЛА»: секция вкладки Блока 4 «Лимитник» (замер R283). */
@Composable
private fun B4CapsuleSection(prefs: com.cryptobot.app.data.Prefs) {
    val cap = com.cryptobot.app.capsule.B4Capsule
    var enabled by remember { mutableStateOf(prefs.b4cEnabled) }
    val tick by produceState(0) { while (true) { delay(5_000); value += 1 } }
    val positions = remember(tick, enabled) { cap.positions }
    val pendings = remember(tick, enabled) { cap.pendings }
    val passInfo = remember(tick, enabled) { cap.lastPassInfo }
    val todayNet = remember(tick, enabled) { cap.todayNet }
    val closedToday = remember(tick, enabled) { cap.closedToday }
    val winsToday = remember(tick, enabled) { cap.winsToday }
    val universeSz = remember(tick, enabled) { cap.universeNow.size }
    val liveSweeps = remember(tick, enabled) { cap.liveSweepsInfo() }
    val cellStats = remember(tick, enabled) { cap.cellStatsLines(prefs) }
    val tradeLedger = remember(tick, enabled) { cap.tradeLedger() }
    var maxOpen by remember { mutableStateOf(prefs.b4cMaxOpen) }
    var depAuto by remember { mutableStateOf(prefs.b4cDepositAuto) }
    var depManual by remember { mutableStateOf(prefs.b4cDepositManualUsdt) }
    val deposit = remember(tick, depAuto, depManual) { cap.depositLimit(prefs) }
    val depMode = remember(tick, depAuto) { cap.depositModeLabel(prefs) }
    val nowMs = System.currentTimeMillis()
    // R388 «КАРТОЧКА МОНЕТЫ»: нажатие на открытую монету — график 1м + уровни
    var coinCard by remember { mutableStateOf<CoinCardParams?>(null) }

    AccordionCardBlock("🎯 Б4-КАПСУЛА — Лимитник на пулах ликвидности · SIM",
        expandedInit = true, persistKey = "b4_head") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("B4 v2 · MANAGE всегда ведёт позиции и лимиты; DISCOVERY работает " +
                    "только при свободном слоте (сейчас вселенная $universeSz). Свип → " +
                    "60 с acceptance → один maker-лимит на пуле. Чек-листы: направление " +
                    "1H/4H, funding, спред, дистанция/стоп, портфельная концентрация и " +
                    "достижимость противоположной ликвидности ≥0.97R. TP1/TP2 — " +
                    "структурные пулы, а не множители стопа. Выходы: инвалидация реклейма, " +
                    "защитный стоп/дизастер, смена старшего ТФ, стагнация без нового MFE. " +
                    "Раннер ведётся структурным трейлингом. Нетто включает maker/taker, " +
                    "проскальзывание и funding; сделки хранятся отдельно от журнала сканера.",
                    color = AtMuted, style = MaterialTheme.typography.bodySmall)
            }
            Switch(enabled, {
                enabled = it; prefs.b4cEnabled = it
                if (it) cap.ensureLoop(com.cryptobot.app.CryptoBotApp.instance)
            })
        }
        Spacer(Modifier.height(4.dp))
        Text(if (enabled) "РУБИЛЬНИК: ВКЛ — $passInfo"
            else "РУБИЛЬНИК: ВЫКЛ — дозор и мозг остановлены, нагрузка ноль",
            color = if (enabled) AtGreen else AtMuted,
            fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall)
        Text("Контур SIM-only: маршрутизатор/ячейки/ML/диспетчер исключены (R387) — " +
            "капсула торгует каждое живое событие в пределах слотов и копит замер " +
            "по ячейкам «группа × сторона».",
            color = AtMuted, style = MaterialTheme.typography.bodySmall)
    }

    // R413: тумблер надстройки направления (общий для Б1–Б4)
    DirectionFilterCard(prefs, tick)

    AccordionCardBlock("⚙️ Настройки капсулы",
        expandedInit = false, persistKey = "b4_set") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Открытых монет одновременно: $maxOpen (1–5)",
                color = AtMuted, style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f))
            TextButton(onClick = {
                val next = if (maxOpen >= 5) 1 else maxOpen + 1
                maxOpen = next; prefs.b4cMaxOpen = next
            }) { Text("Изменить", color = AtBlue, style = MaterialTheme.typography.bodySmall) }
        }
        Text("При полном резерве DISCOVERY останавливается; MANAGE продолжается. " +
            "Дополнительно действует жёсткий предел: не более 3 позиций одной стороны.",
            color = AtMuted, style = MaterialTheme.typography.labelSmall)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Риск на сделку: ${fmt(prefs.b4cRiskPct, 2)}% лимита (0.1–2.0)",
                color = AtMuted, style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f))
            TextButton(onClick = {
                val opts = listOf(0.25, 0.5, 0.75, 1.0)
                val idx = opts.indexOfFirst { it >= prefs.b4cRiskPct - 1e-9 }
                    .let { if (it < 0) 1 else it }
                prefs.b4cRiskPct = opts[(idx + 1) % opts.size]
            }) { Text("Изменить", color = AtBlue, style = MaterialTheme.typography.bodySmall) }
        }
        Text("✅ Влияет на объём позиции: объём = риск% × депозит ÷ дистанция стопа. " +
            "Широкий стоп сам ужимает объём — риск в USDT постоянен. 0.5% — рабочая норма.",
            color = AtMuted, style = MaterialTheme.typography.labelSmall)
        Column {
            Text("B4 v2: TP1 — ближайший противоположный пул ликвидности (не ближе " +
                "0.97R); TP2 — следующий пул, если он есть. Без подходящей цели входа нет.",
                color = AtMuted, style = MaterialTheme.typography.bodySmall)
            Text("После TP1 фиксируется 50%, стоп уходит в Б/У; остаток ведётся " +
                "структурным трейлингом. Календарного тайм-бокса больше нет: выход " +
                "по стагнации учитывает время последнего нового MFE.",
                color = AtMuted, style = MaterialTheme.typography.labelSmall)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Стагнация раннера после TP1: ${prefs.routerB4RunnerBoxMin} мин " +
                "без нового MFE (0 → 300)",
                color = AtMuted, style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f))
            TextButton(onClick = {
                val opts = listOf(60, 120, 300, 600)
                val idx = opts.indexOf(prefs.routerB4RunnerBoxMin).let { if (it < 0) 2 else it }
                prefs.routerB4RunnerBoxMin = opts[(idx + 1) % opts.size]
            }) { Text("Бокс", color = AtBlue, style = MaterialTheme.typography.bodySmall) }
        }
        Text("Это не календарный срок жизни: каждый новый максимум благоприятного " +
            "движения перезапускает отсчёт. Стоп, инвалидация и трейлинг остаются активны.",
            color = AtMuted, style = MaterialTheme.typography.labelSmall)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Волатильный пол стопа: ${fmt(prefs.routerB4MinStopAtrMult, 2)}×ATR5м (0–2)",
                color = AtMuted, style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f))
            TextButton(onClick = {
                val opts = listOf(0.3, 0.5, 0.75, 1.0)
                val idx = opts.indexOfFirst { it >= prefs.routerB4MinStopAtrMult - 1e-9 }
                    .let { if (it < 0) 1 else it }
                prefs.routerB4MinStopAtrMult = opts[(idx + 1) % opts.size]
            }) { Text("Изменить", color = AtBlue, style = MaterialTheme.typography.bodySmall) }
        }
        Text("⚠️ Минимальная глубина стопа у бешеных монет (эффективный пол = " +
            "max(1.2%, это значение × ATR5м)): глубже стоп — меньше объём, тот же " +
            "риск USDT, но меньше смертей в шуме. У спокойных монет перекрыт полом " +
            "1.2%. Рекомендация: 0.5.",
            color = AtMuted, style = MaterialTheme.typography.labelSmall)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Лимит депозита: ${fmt2(deposit)} USDT ($depMode)",
                    color = AtMuted, style = MaterialTheme.typography.bodySmall)
                Text("авто — от кошелька Bybit (для будущего LIVE)",
                    color = AtMuted, style = MaterialTheme.typography.bodySmall)
            }
            Switch(depAuto, { depAuto = it; prefs.b4cDepositAuto = it })
        }
        Text("✅ База расчёта риска и долей позиции. Для SIM — ручной; авто " +
            "включать только при переходе к LIVE.",
            color = AtMuted, style = MaterialTheme.typography.labelSmall)
        if (!depAuto) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Ручной лимит: ${fmt2(depManual)} USDT",
                    color = AtMuted, style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f))
                TextButton(onClick = {
                    val opts = listOf(100.0, 250.0, 500.0, 1000.0, 2500.0, 5000.0, 10000.0)
                    val idx = opts.indexOfFirst { it >= depManual }.let { if (it < 0) 3 else it }
                    val next = opts[(idx + 1) % opts.size]
                    depManual = next; prefs.b4cDepositManualUsdt = next
                }) { Text("Изменить", color = AtBlue, style = MaterialTheme.typography.bodySmall) }
            }
        }
    }

    AccordionCardBlock("📊 Состояние капсулы",
        expandedInit = true, persistKey = "b4_state") {
        Text("Нетто дня (UTC): ${fmtSigned2(todayNet)} USDT",
            color = if (todayNet >= 0) AtGreen else AtRed,
            fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall)
        Text("Закрыто сегодня: $closedToday" +
            (if (closedToday > 0) " · WR ${(winsToday * 100) / closedToday}%" else "") +
            " · депозит ${fmt2(deposit)} USDT · риск/сделку " +
            "${fmt(prefs.b4cRiskPct, 2)}% · слоты ${positions.size + pendings.size}/$maxOpen",
            color = AtMuted, style = MaterialTheme.typography.bodySmall)
        if (cellStats.isNotEmpty()) {
            Spacer(Modifier.height(2.dp))
            Text("Ячейки «группа|сторона» (день):",
                color = AtMuted, style = MaterialTheme.typography.bodySmall)
            cellStats.forEach { line ->
                Text(line, fontFamily = FontFamily.Monospace,
                    color = AtMuted, style = MaterialTheme.typography.bodySmall)
            }
        }
        if (liveSweeps.isNotEmpty()) {
            Spacer(Modifier.height(2.dp))
            Text("Живые проколы дозора (${liveSweeps.size}):",
                color = AtMuted, style = MaterialTheme.typography.bodySmall)
            liveSweeps.take(6).forEach { line ->
                Text(line, fontFamily = FontFamily.Monospace,
                    color = AtOrange, style = MaterialTheme.typography.bodySmall)
            }
        }
    }

    if (pendings.isNotEmpty()) {
        AccordionCardBlock("⏳ Отдыхающие лимиты на пулах (${pendings.size})",
            expandedInit = true, persistKey = "b4_pen") {
            pendings.forEach { po ->
                val ttlMin = ((po.expireMs - nowMs) / 60_000L).coerceAtLeast(0)
                Column {
                    Text("${po.symbol} ${if (po.longSide) "ЛОНГ" else "ШОРТ"} " +
                        "[${po.group}|${po.levelType.name}] лимит @ ${cap.fmtP(po.entry)}",
                        fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.bodySmall)
                    Text("SL ${cap.fmtP(po.sl)}" +
                        (if (kotlin.math.abs(po.sl - po.entry * (1.0 -
                            (if (po.longSide) 1 else -1) * po.slPct0 / 100.0)) > 1e-12)
                            " (подтянут за экстремумом, старт ${fmt(po.slPct0)}%)"
                         else " (${fmt(po.slPct0)}%)") +
                        " · TP1 ${cap.fmtP(po.tp1)}" +
                        (if (po.tp2 > 0) " · TP2 ${cap.fmtP(po.tp2)}" else "") +
                        " · снятие через $ttlMin мин",
                        fontFamily = FontFamily.Monospace,
                        color = AtMuted, style = MaterialTheme.typography.bodySmall)
                    Text("профиль ${po.profile} · риск ${fmt2(po.riskUsdt)} USDT",
                        color = AtMuted, style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(6.dp))
                }
            }
        }
    }

    AccordionCardBlock("💼 Открытые монеты (${positions.size})",
        expandedInit = true, persistKey = "b4_pos") {
        if (positions.isEmpty()) {
            Text("Нет открытых позиций — капсула ждёт свипа уровня пула и " +
                "ВОЗВРАТА цены за уровень (реклейм R403): лимит ставится после " +
                "подтверждённого возврата, maker-only.",
                color = AtMuted, style = MaterialTheme.typography.bodySmall)
        } else {
            positions.forEach { pos ->
                val price = com.cryptobot.app.bybit.LivePriceFeed.priceIfFresh(pos.symbol)
                val dir = if (pos.longSide) 1.0 else -1.0
                val entryFee = if (pos.entryMaker) 0.02 else 0.055
                val unreal = if (price > 0)
                    (price - pos.entry) * dir * pos.qty -
                        pos.qty * (pos.entry * entryFee + price * 0.055) / 100.0 +
                        pos.realizedNet + pos.fundingNet
                else pos.realizedNet + pos.fundingNet
                val stagnantMin = ((nowMs - pos.lastProgressMs) / 60_000L).coerceAtLeast(0)
                val stageTxt = if (pos.stage == 1)
                    "после TP1 · структурный трейлинг · раннер ${(pos.qty / pos.initQty * 100).toInt()}%" +
                        (if (pos.tp2 > 0) " → TP2 ${cap.fmtP(pos.tp2)}" else "") +
                        " · без нового MFE $stagnantMin мин"
                else "полный объём · до структурного TP1 · защитный стоп ${cap.fmtP(pos.sl)}" +
                    " · без нового MFE $stagnantMin мин"
                Column {
                    Column(Modifier.fillMaxWidth().clickable {
                        // R388: карточка монеты — 1м-график, уровни, живой PnL
                        coinCard = CoinCardParams(
                            capsule = "Б4 · Лимитник [${pos.group}|${pos.profile}]",
                            symbol = pos.symbol, longSide = pos.longSide,
                            entry = pos.entry, sl = pos.sl,
                            tp1 = pos.tp1, tp2 = pos.tp2,
                            qtyText = "×${fmt2(pos.qty)} (из ${fmt2(pos.initQty)})",
                            infoLines = listOf(stageTxt + (if (pos.realizedNet != 0.0)
                                " · зафиксировано ${fmtSigned2(pos.realizedNet)} USDT" else "")),
                            fmtP = { v -> cap.fmtP(v) },
                            pnlOf = { px -> (px - pos.entry) * dir * pos.qty -
                                pos.qty * (pos.entry * entryFee + px * 0.055) / 100.0 +
                                pos.realizedNet + pos.fundingNet })
                    }) {
                        Text("${pos.symbol} ${if (pos.longSide) "ЛОНГ" else "ШОРТ"} " +
                            "[${pos.group}|${pos.profile}] ×${fmt2(pos.qty)}",
                            fontWeight = FontWeight.Bold,
                            style = MaterialTheme.typography.bodySmall)
                        Text("вход ${cap.fmtP(pos.entry)} " +
                            "(maker, R403)" +
                            " · SL ${cap.fmtP(pos.sl)}" +
                            (if (pos.beMoved) " (Б/У)" else " · 5м-закрытие + кеп 1.48R") +
                            " · TP1 ${cap.fmtP(pos.tp1)}" +
                            (if (pos.tp2 > 0) " · TP2 ${cap.fmtP(pos.tp2)}" else ""),
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.bodySmall)
                        Text(stageTxt + " · MFE ${fmt(pos.mfeR, 2)}R / MAE ${fmt(pos.maeR, 2)}R" +
                            (if (pos.realizedNet != 0.0)
                                " · зафиксировано ${fmtSigned2(pos.realizedNet)} USDT" else ""),
                            color = AtMuted, style = MaterialTheme.typography.bodySmall)
                        if (price > 0) {
                            Text("цена ${cap.fmtP(price)} · PnL нетто ${fmtSigned2(unreal)} USDT",
                                fontFamily = FontFamily.Monospace,
                                color = if (unreal >= 0) AtGreen else AtRed,
                                style = MaterialTheme.typography.bodySmall)
                        } else {
                            Text("живой цены пока нет — появится после тика ленты",
                                color = AtMuted, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    // R403: размер позиции / доля депозита / плановый риск + ручное закрытие
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val notional = pos.qty * pos.entry
                        val pctDep = if (deposit > 0) notional / deposit * 100.0 else 0.0
                        val riskLeft = kotlin.math.abs(pos.entry - pos.sl) * pos.qty
                        Text("размер ${fmt2(notional)} USDT (${fmt(pctDep, 1)}% депозита)" +
                            " · до стопа −${fmt2(riskLeft)} USDT (план)",
                            fontFamily = FontFamily.Monospace,
                            color = AtMuted, style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.weight(1f))
                        TextButton(onClick = {
                            val ok = cap.manualClose(prefs, pos.id)
                            android.widget.Toast.makeText(
                                com.cryptobot.app.CryptoBotApp.instance,
                                if (ok) "${pos.symbol}: ручное закрытие отправлено (маркет)"
                                else "${pos.symbol}: не удалось закрыть — нет живой цены",
                                android.widget.Toast.LENGTH_SHORT).show()
                        }) {
                            Text("✖ Закрыть", color = AtRed,
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                }
            }
        }
    }

    AccordionCardBlock("📒 Реестр сделок B4 v2 (${tradeLedger.size})",
        expandedInit = false, persistKey = "b4_ledger") {
        if (tradeLedger.isEmpty()) {
            Text("Закрытых сделок пока нет. Реестр не вытесняется сообщениями сканера.",
                color = AtMuted, style = MaterialTheme.typography.bodySmall)
        } else {
            tradeLedger.take(30).forEach { line ->
                Text(line, fontFamily = FontFamily.Monospace,
                    color = AtMuted, style = MaterialTheme.typography.bodySmall)
            }
        }
    }

    // ---------- R389: единый журнал капсул (выпадающий список Б1–Б4 + экспорт) ----------
    CapsuleJournalCard(defaultCapsule = "B4", tick = tick)

    // R388: диалог карточки монеты (открывается нажатием на позицию выше)
    coinCard?.let { CoinCardDialog(it) { coinCard = null } }
}


/**
 * R413 «ДИВИЗОР НАПРАВЛЕНИЯ»: тумблер надстройки 1H/4H EMA20 — общая
 * карточка во всех капсульных вкладках (Б1–Б4). Рубильник единый
 * (Prefs.directionFilterEnabled), статус — кэш DirectionEngine.
 */
@Composable
private fun DirectionFilterCard(prefs: com.cryptobot.app.data.Prefs, tick: Int) {
    var enabled by remember { mutableStateOf(prefs.directionFilterEnabled) }
    val status = remember(tick, enabled) {
        com.cryptobot.app.engine.DirectionEngine.statusLine(
            System.currentTimeMillis())
    }
    AccordionCardBlock("🧭 Надстройка направления 1H/4H EMA20 (R413)",
        expandedInit = false, persistKey = "dir_filter") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Вход капсулы — только в сторону согласия старших ТФ: " +
                    "закрытые бары 1H и 4H выше своих EMA20 → ЛОНГ, ниже → ШОРТ, " +
                    "разнобой → стоп обеим сторонам. Замер R412 (39 символов): " +
                    "WR ~60%, гросс +22.9 бпс (ноябрь) / +32.1 бпс (декабрь, OOS) — " +
                    "первый подтверждённый эдж проекта. Нет данных → гейт " +
                    "прозрачен (fail-open), капсула торгует как раньше.",
                    color = AtMuted, style = MaterialTheme.typography.bodySmall)
            }
            Switch(enabled, {
                enabled = it; prefs.directionFilterEnabled = it
            })
        }
        Spacer(Modifier.height(4.dp))
        Text(if (enabled) "РУБИЛЬНИК: ВКЛ — $status"
            else "РУБИЛЬНИК: ВЫКЛ — капсулы торгуют без гейта направления",
            color = if (enabled) AtGreen else AtMuted,
            fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall)
    }
}

// ---------------------------------------------------------------------------
// R388 «КАРТОЧКА МОНЕТЫ»: профессиональная карточка открытой позиции капсулы —
// открывается нажатием на монету в «💼 Открытые монеты» любой капсулы
// (Б1–Б4). Минутный график Bybit (200×1м) с уровнями входа/SL/TP и живой
// ценой, живой PnL нетто (формула своей капсулы — паритет с SIM-исполнителем),
// дистанции до уровней и стадия сделки. Данные: REST /v5/market/kline (1m)
// + WS-тикер LivePriceFeed.
// ---------------------------------------------------------------------------

/** Параметры карточки монеты (универсальные — у каждой капсулы свой тип позиции). */
private class CoinCardParams(
    val capsule: String,                 // "Б1 · Капсула" и т.п.
    val symbol: String,
    val longSide: Boolean,
    val entry: Double,
    val sl: Double,
    val tp1: Double,
    val tp2: Double = 0.0,
    val tp3: Double = 0.0,
    val qtyText: String,                 // отформатированный объём/стадия объёма
    val infoLines: List<String> = emptyList(),  // стадия, тайм-бокс, сетап…
    val fmtP: (Double) -> String,        // ценовой форматтер своей капсулы
    val pnlOf: (Double) -> Double,       // PnL нетто от живой цены (формула капсулы)
    val restOnly: Boolean = false,       // B3 v2: не создавать WS-подписку даже в диалоге
)

@Composable
private fun CoinCardDialog(p: CoinCardParams, onDismiss: () -> Unit) {
    val context = LocalContext.current
    // B3 v2 не создаёт WS-подписку: её живой ценой служит последний REST-бар.
    val wsPrice by if (p.restOnly) remember { mutableStateOf(0.0) }
        else LivePriceFeed.subscribe(p.symbol).collectAsState()
    // Минутные свечи Bybit: первичная загрузка + обновление каждые 15 с
    val chartApi = remember { BybitApi("", "", BybitEnv.MAINNET) }
    val candles by produceState<List<Candle>>(emptyList(), p.symbol) {
        suspend fun fetch(): List<Candle> =
            runCatching { chartApi.klines(p.symbol, "1", 200) }.getOrDefault(emptyList())
        value = fetch()
        while (true) { delay(15_000); value = fetch() }
    }
    val live = if (p.restOnly) candles.lastOrNull()?.close ?: 0.0
        else if (wsPrice > 0) wsPrice else LivePriceFeed.priceIfFresh(p.symbol)
    val pnl = if (live > 0) p.pnlOf(live) else null
    val dir = if (p.longSide) 1.0 else -1.0

    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = { TextButton(onClick = onDismiss) { Text("Закрыть") } },
        title = {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(if (p.longSide) "🟢 ЛОНГ ${p.symbol}" else "🔴 ШОРТ ${p.symbol}",
                        fontWeight = FontWeight.Bold,
                        color = if (p.longSide) AtGreen else AtRed,
                        style = MaterialTheme.typography.titleSmall)
                    Spacer(Modifier.weight(1f))
                    Text(p.capsule, color = AtBlue,
                        style = MaterialTheme.typography.bodySmall)
                }
                if (live > 0) {
                    val chgPct = (live - p.entry) / p.entry * 100.0 * dir
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(p.fmtP(live), fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            style = MaterialTheme.typography.titleSmall)
                        Spacer(Modifier.width(8.dp))
                        Text(fmtSigned2(chgPct) + "% от входа",
                            color = if (chgPct >= 0) AtGreen else AtRed,
                            style = MaterialTheme.typography.bodySmall)
                        pnl?.let {
                            Spacer(Modifier.weight(1f))
                            Text("PnL ${fmtSigned2(it)} USDT",
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                color = if (it >= 0) AtGreen else AtRed,
                                style = MaterialTheme.typography.titleSmall)
                        }
                    }
                }
            }
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                // ---- Минутный график с уровнями ----
                if (candles.size >= 5) {
                    SignalMiniChart(candles,
                        entry = p.entry, stopLoss = p.sl,
                        tp1 = p.tp1, tp2 = p.tp2, tp3 = p.tp3,
                        livePrice = live, heightDp = 220, cap = 200)
                    Text("График 1м (Bybit, ${candles.size} свечей): вход — синий, " +
                        "SL — красный, TP — зелёные, живая цена — белая линия",
                        color = AtMuted, style = MaterialTheme.typography.bodySmall)
                } else {
                    Text("⏳ загрузка минутного графика Bybit…",
                        color = AtMuted, style = MaterialTheme.typography.bodySmall)
                }
                Spacer(Modifier.height(6.dp))
                // ---- Уровни и дистанции от живой цены ----
                Text("вход ${p.fmtP(p.entry)} · ${p.qtyText}",
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall)
                Text("SL ${p.fmtP(p.sl)}" +
                    if (live > 0) " · до него ${fmt2((live - p.sl) / p.sl * 100.0 * dir)}%"
                    else "",
                    fontFamily = FontFamily.Monospace, color = AtRed,
                    style = MaterialTheme.typography.bodySmall)
                listOf("TP1" to p.tp1, "TP2" to p.tp2, "TP3" to p.tp3)
                    .filter { it.second > 0 }.forEach { (nm, v) ->
                        Text("$nm ${p.fmtP(v)}" +
                            if (live > 0) " · до него ${fmt2((v - live) / live * 100.0 * dir)}%"
                            else "",
                            fontFamily = FontFamily.Monospace, color = AtGreen,
                            style = MaterialTheme.typography.bodySmall)
                    }
                // R-множитель текущего положения
                if (live > 0 && p.sl > 0 && p.entry > 0) {
                    val risk = (p.entry - p.sl) * dir
                    if (risk > 0) {
                        val rNow = (live - p.entry) * dir / risk
                        Text("Текущее положение: ${fmtSigned2(rNow)}R " +
                            "(риск входа ${fmt2(risk / p.entry * 100.0)}%)",
                            color = if (rNow >= 0) AtGreen else AtRed,
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (p.infoLines.isNotEmpty()) {
                    Spacer(Modifier.height(4.dp))
                    p.infoLines.forEach {
                        Text(it, color = AtMuted,
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (live <= 0)
                    Text("Живая цена пока не поступила (WS Bybit подключается)…",
                        color = AtMuted, style = MaterialTheme.typography.bodySmall)
            }
        })
}


// ---------------------------------------------------------------------------
// R389 «ЕДИНЫЙ ЖУРНАЛ КАПСУЛ»: одна карточка журнала на вкладке капсулы с
// выпадающим списком Б1–Б4 (по умолчанию — журнал своей вкладки) и выгрузкой:
// «💾 В файл» — сохранить копию в «Загрузки/CryptoBot», «📤 Отправить» —
// копия + системный диалог отправки (паттерн shareMlTrainingDataset, R288 П11).
// Снимок: записи не удаляются, торговля не прерывается.
// ---------------------------------------------------------------------------

/** Журнал капсулы по её коду ("B1".."B4") — новейшие записи первыми. */
private fun journalOfCapsule(c: String): List<String> = when (c) {
    "B1" -> com.cryptobot.app.capsule.B1Capsule.journal()
    "B2" -> com.cryptobot.app.capsule.B2Capsule.journal()
    "B3" -> com.cryptobot.app.capsule.B3Capsule.journal()
    else -> com.cryptobot.app.capsule.B4Capsule.journal()
}

/** Человекочитаемое имя капсулы для селектора журнала. */
private fun capsuleLabel(c: String): String = when (c) {
    "B1" -> "Б1 · Снайпер"
    "B2" -> "Б2 · Фейд выноса"
    "B3" -> "Б3 · Свип-снайпер"
    else -> "Б4 · Лимитник"
}

/** R389: единая карточка журнала капсул — аккордеон с памятью состояния. */
@Composable
private fun CapsuleJournalCard(defaultCapsule: String, tick: Int) {
    val context = LocalContext.current
    var sel by remember { mutableStateOf(defaultCapsule) }
    var menuOpen by remember { mutableStateOf(false) }
    var exporting by remember { mutableStateOf(false) }
    val lines = remember(tick, sel) { journalOfCapsule(sel) }

    AccordionCardBlock("📒 Журнал капсул",
        expandedInit = false, persistKey = "journal_" + defaultCapsule.lowercase()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box {
                TextButton(onClick = { menuOpen = true }) {
                    Text(capsuleLabel(sel) + " ▾", color = AtBlue,
                        fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.bodySmall)
                }
                DropdownMenu(expanded = menuOpen,
                    onDismissRequest = { menuOpen = false }) {
                    listOf("B1", "B2", "B3", "B4").forEach { c ->
                        DropdownMenuItem(
                            text = { Text(capsuleLabel(c) +
                                if (c == defaultCapsule) " (эта вкладка)" else "") },
                            onClick = { sel = c; menuOpen = false })
                    }
                }
            }
            Spacer(Modifier.weight(1f))
            Text("записей: ${lines.size}", color = AtMuted,
                style = MaterialTheme.typography.bodySmall)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = {
                exporting = true
                try { exportCapsuleJournal(context, sel, share = false) }
                finally { exporting = false }
            }, enabled = !exporting) {
                Text("💾 В файл", style = MaterialTheme.typography.bodySmall)
            }
            OutlinedButton(onClick = {
                exporting = true
                try { exportCapsuleJournal(context, sel, share = true) }
                finally { exporting = false }
            }, enabled = !exporting) {
                Text(if (exporting) "Экспорт…" else "📤 Отправить",
                    style = MaterialTheme.typography.bodySmall)
            }
        }
        Text("«💾 В файл» сохраняет журнал в «Загрузки/CryptoBot»; «📤 Отправить» " +
            "— то же + диалог отправки (мессенджер/почта/диск). Снимок: записи " +
            "не удаляются, торговля не прерывается.",
            color = AtMuted, style = MaterialTheme.typography.labelSmall)
        Spacer(Modifier.height(6.dp))
        if (lines.isEmpty()) {
            Text("Пока пусто — записи появятся с первым проходом/сделкой капсулы.",
                color = AtMuted, style = MaterialTheme.typography.bodySmall)
        } else {
            lines.take(60).forEach { line ->
                Text(line, fontFamily = FontFamily.Monospace,
                    color = when {
                        "СТОП" in line || "СНЯТИЕ" in line || "ОШИБКА" in line ||
                            "❌" in line -> AtRed
                        "TP" in line || "ТРАЛ" in line || "✅" in line -> AtGreen
                        "ВХОД" in line || "ЗАЯВКА" in line -> AtBlue
                        else -> AtMuted
                    },
                    style = MaterialTheme.typography.bodySmall)
            }
            if (lines.size > 60)
                Text("… показаны последние 60 из ${lines.size} — полный журнал " +
                    "через «💾 В файл»",
                    color = AtMuted, style = MaterialTheme.typography.labelSmall)
        }
    }
}

/** R389: выгрузка журнала капсулы файлом (копия в «Загрузки/CryptoBot» всегда,
 *  системный диалог отправки — при [share]). */
private fun exportCapsuleJournal(context: android.content.Context,
                                 capsule: String, share: Boolean) {
    val lines = journalOfCapsule(capsule)
    val label = capsuleLabel(capsule)
    if (lines.isEmpty()) {
        android.widget.Toast.makeText(context,
            "Журнал $label пока пуст — записи появятся после проходов капсулы",
            android.widget.Toast.LENGTH_LONG).show()
        return
    }
    val df = java.text.SimpleDateFormat("dd.MM.yyyy HH:mm:ss", java.util.Locale.getDefault())
    val text = buildString {
        appendLine("═══════════════════════════════════════════")
        appendLine("ЖУРНАЛ КАПСУЛЫ · $label · CryptoBot v" +
            com.cryptobot.app.BuildConfig.VERSION_NAME)
        appendLine("Экспорт: " + df.format(java.util.Date()) +
            " · записей: ${lines.size} (кольцо 400, новейшие первыми)")
        appendLine("═══════════════════════════════════════════")
        lines.forEach { appendLine(it) }
        appendLine("═════════════════ КОНЕЦ ЖУРНАЛА ═════════════════")
    }
    val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss",
        java.util.Locale.getDefault()).format(java.util.Date())
    val fname = "Журнал_" + capsule + "_CryptoBot_" + stamp + ".txt"
    val dir = java.io.File(context.cacheDir, "journal_exports")
    dir.mkdirs()
    val file = java.io.File(dir, fname)
    file.writeText(text)
    // Копия в общедоступное место — файл остаётся у пользователя в любом случае
    var savedCopy = false
    if (android.os.Build.VERSION.SDK_INT >= 29) {
        savedCopy = runCatching {
            val values = android.content.ContentValues().apply {
                put(android.provider.MediaStore.Downloads.DISPLAY_NAME, fname)
                put(android.provider.MediaStore.Downloads.MIME_TYPE, "text/plain")
                put(android.provider.MediaStore.Downloads.RELATIVE_PATH,
                    android.os.Environment.DIRECTORY_DOWNLOADS + "/CryptoBot")
            }
            val dst = context.contentResolver.insert(
                android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("MediaStore insert вернул null")
            context.contentResolver.openOutputStream(dst)?.use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
            } ?: error("нет потока записи")
            true
        }.getOrDefault(false)
    } else {
        savedCopy = runCatching {
            val ext = context.getExternalFilesDir("journal_exports") ?: error("нет внешнего хранилища")
            java.io.File(ext, fname).writeText(text)
            true
        }.getOrDefault(false)
    }
    var shared = false
    if (share) {
        val uri = androidx.core.content.FileProvider.getUriForFile(
            context, "com.cryptobot.app.fileprovider", file)
        val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(android.content.Intent.EXTRA_SUBJECT,
                "Журнал $label · CryptoBot v" + com.cryptobot.app.BuildConfig.VERSION_NAME)
            putExtra(android.content.Intent.EXTRA_STREAM, uri)
            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching {
            context.startActivity(android.content.Intent.createChooser(send,
                "Сохранить/отправить журнал $label"))
            shared = true
        }
    }
    val msg = when {
        shared && savedCopy -> "Журнал $label выгружен — копия в «Загрузки/CryptoBot»"
        shared -> "Журнал $label выгружен"
        savedCopy -> "Файл сохранён в «Загрузки/CryptoBot»"
        else -> "Не удалось выгрузить журнал $label"
    }
    android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_LONG).show()
}
