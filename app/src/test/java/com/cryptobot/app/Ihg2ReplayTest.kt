package com.cryptobot.app

import com.cryptobot.app.data.Candle
import com.cryptobot.app.engine.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * R373 РЕПЛЕЙ: настоящий движок Ihg2Engine гоняется по реальной часовой
 * истории (Binance klines, прокси Bybit-инструментов — прямой доступ к
 * api.bybit.com из песочницы закрыт). Мозг здесь — НАИВНЫЙ скриптовый
 * heartbeat по уставу R373 (EMA12/26 + Wilder ADX(14) → поза → сетка одной
 * стороны в тренде, двусторонняя в диапазоне, флип на развороте). Это НЕ
 * доказательство альфы боевого мозга — это доказательство механики
 * «руки и ноги» на реальных данных: выставление, филы, TP, циклы, флипы,
 * стражи. Экономика наивного мозга — честный ориентир, не более.
 *
 * Данные: /var/tmp/cb-build/replay/<SYM>_1h.csv (kolonки Binance klines).
 * Если файлов нет — сьют пропускается (Assume), чтобы не ломать прогон.
 */
class Ihg2ReplayTest {

    private data class Bar(val ts: Long, val o: Double, val h: Double,
                           val l: Double, val c: Double, val v: Double)

    private fun load(file: File): List<Bar> {
        if (!file.isFile) return emptyList()
        return file.readLines().drop(1).mapNotNull { line ->
            val p = line.split(",")
            runCatching {
                Bar(p[0].toLong(), p[1].toDouble(), p[2].toDouble(),
                    p[3].toDouble(), p[4].toDouble(), p[5].toDouble())
            }.getOrNull()
        }.sortedBy { it.ts }
    }

    /** Wilder ADX(14) по закрытым барам; null пока мало данных. */
    private fun adx14(bars: List<Bar>): Double? {
        if (bars.size < 29) return null
        val n = 14
        var tr = 0.0; var pdm = 0.0; var ndm = 0.0
        for (i in 1..n) {
            val (cur, prev) = bars[i] to bars[i - 1]
            tr += maxOf(cur.h - cur.l, kotlin.math.abs(cur.h - prev.c),
                kotlin.math.abs(cur.l - prev.c))
            val up = cur.h - prev.h; val dn = prev.l - cur.l
            pdm += if (up > dn && up > 0) up else 0.0
            ndm += if (dn > up && dn > 0) dn else 0.0
        }
        var adx: Double? = null
        for (i in n + 1 until bars.size) {
            val (cur, prev) = bars[i] to bars[i - 1]
            tr = tr - tr / n + maxOf(cur.h - cur.l, kotlin.math.abs(cur.h - prev.c),
                kotlin.math.abs(cur.l - prev.c))
            val up = cur.h - prev.h; val dn = prev.l - cur.l
            pdm = pdm - pdm / n + if (up > dn && up > 0) up else 0.0
            ndm = ndm - ndm / n + if (dn > up && dn > 0) dn else 0.0
            val pdi = if (tr > 0) 100.0 * pdm / tr else 0.0
            val ndi = if (tr > 0) 100.0 * ndm / tr else 0.0
            val dx = if (pdi + ndi > 0) 100.0 * kotlin.math.abs(pdi - ndi) / (pdi + ndi) else 0.0
            adx = if (adx == null) dx else (adx!! * (n - 1) + dx) / n
        }
        return adx
    }

    private fun ema(values: List<Double>, period: Int): Double {
        val k = 2.0 / (period + 1)
        var e = values.first()
        for (v in values.drop(1)) e = v * k + e * (1 - k)
        return e
    }

    private data class RepStats(
        var placedSeen: MutableSet<Long> = mutableSetOf(),
        var filledSeen: MutableSet<Long> = mutableSetOf(),
        var peakEq: Double = Double.MIN_VALUE,
        var maxDd: Double = 0.0,
        var flips: Int = 0,
        var scissorsTicks: Int = 0,
        var bleedSeen: Boolean = false,
        var gates: MutableMap<String, Int> = mutableMapOf(),
        var whys: MutableMap<String, Int> = mutableMapOf(),
    )

    @Test
    fun `реплей устава R373 на реальной часовой истории`() {
        val dir = File(System.getProperty("replay.dir") ?: "/var/tmp/cb-build/replay")
        val symbols = listOf("BTCUSDT", "DOGEUSDT", "HYPEUSDT")
        val data = symbols.associateWith { load(File(dir, "${it}_1h.csv")) }
        assumeTrue("реплей-данные не скачаны — сьют пропущен",
            data.values.all { it.size >= 500 })

        val report = StringBuilder()
        report.appendLine("# РЕПЛЕЙ R373 «РУКИ И НОГИ» — реальная часовая история (Binance klines)")
        report.appendLine()

        var totalCycles = 0
        var totalFilled = 0
        val failures = mutableListOf<String>()
        for (sym in symbols) {
            val bars = data.getValue(sym)
            val cfg = IhgConfig(
                id = "replay-$sym", symbol = sym, paperEquityUsdt = 10_000.0,
                autoLegSizing = false, legMarginUsdt = 100.0,
            )
            val st = RepStats()
            val e = Ihg2Engine(cfg) { }
            e.activate()

            var regime = Ihg2Regime.FLAT
            var plan: Ihg2CampaignPlan? = null
            var planAnchor = 0.0
            var planRegime = Ihg2Regime.FLAT
            var revision = 0

            fun stateFor(b: Bar, recent: List<Bar>, atrPct: Double) =
                ihg2RangeState(b.ts).copy(
                    id = cfg.id, equity0 = 10_000.0,
                    regime = regime.name, lastPrice = b.c,
                    adx = adx14(recent) ?: 15.0, atrPct = atrPct,
                    fastCandles = recent.takeLast(36).map {
                        Candle(it.ts, it.o, it.h, it.l, it.c, it.v)
                    },
                    htfCandles = recent.takeLast(30).map {
                        Candle(it.ts, it.o, it.h, it.l, it.c, it.v)
                    },
                )

            fun buildPlan(b: Bar, recent: List<Bar>, atrPct: Double): Ihg2CampaignPlan? {
                if (regime == Ihg2Regime.FLAT) return null
                val step = (atrPct / 100.0 * 0.5).coerceIn(0.003, 0.02)
                val px = b.c
                fun dec(side: IhgLegSide, k: Int): Ihg2EntryDecision {
                    val sgn = if (side == IhgLegSide.LONG) -1.0 else 1.0
                    val limit = px * (1 + sgn * k * step)
                    return ihg2TestDecision(
                        side = side, nowMs = b.ts, limitPrice = limit,
                        regime = regime, riskQty = (1_000.0 / px),
                        ttlMs = 8 * 3_600_000L,
                        decisionId = "$sym-${side.name}-r$revision-L$k",
                        expectedValueNet = 0.35,
                        targetPrice = px * (1 - sgn * 2.2 * step),
                        invalidationPrice = px * (1 + sgn * 4.0 * step),
                    ).copy(setup = Ihg2EntryCore.HEDGE_SETUP,
                        trigger = "REPLAY_GRID", triggerPrice = px,
                        // зона — относительная (фикстура даёт ±0.5 абс., что
                        // для низкоценовых активов уходит в минус → Г6)
                        zoneLow = limit * (1 - 0.5 * step),
                        zoneHigh = limit * (1 + 0.5 * step),
                        estimatedCosts = 0.05)
                }
                val sides: List<IhgLegSide> = when (IhgCharter.postureFor(regime)) {
                    IhgPosture.LONG_ONLY -> listOf(IhgLegSide.LONG)
                    IhgPosture.SHORT_ONLY -> listOf(IhgLegSide.SHORT)
                    IhgPosture.HEDGE_TACTICAL -> listOf(IhgLegSide.LONG, IhgLegSide.SHORT)
                    IhgPosture.FLAT -> return null
                }
                val decisions = sides.flatMap { s -> (1..3).map { k -> dec(s, k) } }
                return Ihg2CampaignPlanner.build(
                    cfg, stateFor(b, recent, atrPct), b.ts, "replay-${revision++}",
                    plan, decisions,
                    preferredPrimary = sides.first(), why = "реплей: сетка $regime",
                )
            }

            val warmup = 40
            for (i in warmup until bars.size) {
                val recent = bars.subList(0, i + 1)
                val b = bars[i]
                val atrPct = run {
                    val w = recent.takeLast(15)
                    if (w.size < 2) 1.0 else {
                        var s = 0.0
                        for (j in 1 until w.size) {
                            val (cur, prev) = w[j] to w[j - 1]
                            s += maxOf(cur.h - cur.l, kotlin.math.abs(cur.h - prev.c),
                                kotlin.math.abs(cur.l - prev.c))
                        }
                        s / (w.size - 1) / b.c * 100.0
                    }
                }
                val adx = adx14(recent) ?: 15.0
                val closes = recent.takeLast(60).map { it.c }
                val trend = if (closes.size >= 30)
                    (if (ema(closes, 12) > ema(closes, 26)) 1 else -1) else 0
                val newRegime = when {
                    adx >= 22.0 && trend > 0 -> Ihg2Regime.TREND_UP
                    adx >= 22.0 && trend < 0 -> Ihg2Regime.TREND_DOWN
                    else -> Ihg2Regime.RANGE
                }

                e.updateContext(adx, atrPct, 0.0, 0L, trend, 2, trend,
                    0.0,
                    recent.takeLast(36).map { Candle(it.ts, it.o, it.h, it.l, it.c, it.v) },
                    recent.takeLast(30).map { Candle(it.ts, it.o, it.h, it.l, it.c, it.v) })

                // Наивный мозг R373: флип режима → новый план; дрейф цены
                // дальше 2 шагов от якоря → перевыпуск; иначе heartbeat.
                val drifted = planAnchor > 0 &&
                    kotlin.math.abs(b.c - planAnchor) / planAnchor >
                        2.0 * (atrPct / 100.0 * 0.5).coerceIn(0.003, 0.02)
                if (newRegime != planRegime || plan == null || drifted) {
                    if (newRegime != planRegime && planRegime != Ihg2Regime.FLAT) st.flips++
                    regime = newRegime
                    plan = buildPlan(b, recent, atrPct)
                    planAnchor = b.c
                    planRegime = newRegime
                } else {
                    regime = newRegime
                }
                val s0 = e.state.value
                e.applyBrain(listOf(
                    Ihg2Cmd.SetRegime(regime, "реплей: режим $regime"),
                    Ihg2Cmd.SetCampaignPlan(plan,
                        if (plan == null) Ihg2CampaignPhase.PROTECT
                        else if (s0.campaign.activePlan == null) Ihg2CampaignPhase.PLAN_LONG
                        else Ihg2CampaignPhase.REQUOTE,
                        "реплей: heartbeat", "реплей: план $regime"),
                ), b.ts)

                // Внутрисвечной путь: 4 тика по направлению свечи.
                val path = if (b.c >= b.o)
                    listOf(b.o, b.h, b.l, b.c) else listOf(b.o, b.l, b.h, b.c)
                path.forEachIndexed { ti, px -> e.onPrice(px, b.ts + ti) }

                // --- телеметрия ---
                val s = e.state.value
                s.legs.forEach { leg ->
                    if (leg.status == Ihg2LegStatus.PLACED) st.placedSeen += leg.id
                    if (leg.status == Ihg2LegStatus.FILLED) st.filledSeen += leg.id
                }
                var unrl = 0.0
                s.legs.filter { it.status == Ihg2LegStatus.FILLED }.forEach { leg ->
                    unrl += if (leg.side == IhgLegSide.LONG)
                        leg.qty * (b.c - leg.fillPrice) else leg.qty * (leg.fillPrice - b.c)
                }
                val eq = 10_000.0 + s.realizedPnl + unrl
                if (eq > st.peakEq) st.peakEq = eq
                val dd = (st.peakEq - eq) / st.peakEq
                if (dd > st.maxDd) st.maxDd = dd
                listOf(s.brainEntryWhyL, s.brainEntryWhyS).forEach { why ->
                    if (why.contains("устав·Г7")) st.scissorsTicks++
                    val gate = Regex("устав·Г\\d+").find(why)?.value
                    if (gate != null) st.gates[gate] = (st.gates[gate] ?: 0) + 1
                    if (why.isNotBlank()) st.whys[why] = (st.whys[why] ?: 0) + 1
                }
                if (s.events.any { it.contains("кровотечение") }) st.bleedSeen = true
            }

            val fin = e.state.value
            val days = (bars.last().ts - bars.first().ts) / 86_400_000.0
            val cycles = fin.cyclesClosedL + fin.cyclesClosedS
            totalCycles += cycles
            totalFilled += st.filledSeen.size
            report.appendLine("## $sym — ${bars.size} баров, ${"%.1f".format(days)} дн")
            report.appendLine("- поставлено уровней: ${st.placedSeen.size}, филов: ${st.filledSeen.size}, " +
                "циклов закрыто: $cycles (L${fin.cyclesClosedL}/S${fin.cyclesClosedS}), " +
                "циклов/день: ${"%.2f".format(cycles / days)}")
            report.appendLine("- флипов режима: ${st.flips}, тиков под стражей Г7: ${st.scissorsTicks}, " +
                "кровотечение хеджа замечено: ${if (st.bleedSeen) "да" else "нет"}")
            report.appendLine("- realized PnL (после издержек СИМ): ${"%.2f".format(fin.realizedPnl)} USDT, " +
                "max DD по эквити: ${"%.2f".format(st.maxDd * 100)}%")
            report.appendLine("- гейты устава по тактам: " +
                (st.gates.entries.sortedBy { it.key }.joinToString { "${it.key}×${it.value}" }
                    .ifEmpty { "ни один не сработал" }))
            report.appendLine("- топ причин (полные тексты):")
            st.whys.entries.sortedByDescending { it.value }.take(5).forEach { (w, c) ->
                report.appendLine("  - ×$c — $w")
            }
            report.appendLine()

            if (st.filledSeen.isEmpty()) failures += "$sym: ни одного фила"
            if (10_000.0 + fin.realizedPnl <= 0) failures += "$sym: эквити в нуле"
        }
        File(dir, "REPLAY_REPORT.md").writeText(report.toString())
        println(report.toString())
        if (totalCycles <= 0) failures += "ни один символ не закрыл цикл"
        assertTrue(failures.joinToString("; "), failures.isEmpty())
    }
}
