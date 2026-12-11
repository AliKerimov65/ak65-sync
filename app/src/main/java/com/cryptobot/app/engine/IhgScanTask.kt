package com.cryptobot.app.engine

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.sqrt

/** Режим единственного задания сканера конкретного IHG-бота. */
enum class IhgScanMode { BOOTSTRAP, ACTIVE, PAUSED, PROTECT }

/**
 * Полное задание мозга для одной монеты. Сетевой исполнитель не выбирает
 * периоды и таймфреймы сам: он только выполняет этот immutable-контракт.
 * revision и identity реестра защищают снимок от поздних ответов старого задания.
 */
data class IhgScanTaskSpec(
    val botId: String,
    val symbol: String,
    val revision: Long = 1L,
    val mode: IhgScanMode = IhgScanMode.BOOTSTRAP,
    val pricePeriodMs: Long = 5_000L,
    val sensorPeriodMs: Long = 60_000L,
    val candle1mPeriodMs: Long = 10_000L,
    val fastTfMin: Int = 15,
    val trendTfMin: Int = 60,
    val volTfMin: Int = 720,
    val tfChangedAtMs: Long = 0L,
    val tfCandidateMin: Int = 0,
    val tfCandidateSinceMs: Long = 0L,
    val warmupUntilMs: Long = 0L,
    val tfLadder: List<Int> = emptyList(),
    val barsPerTf: Map<Int, Int> = emptyMap(),
    val refreshMsPerTf: Map<Int, Long> = emptyMap(),
    val maxAgeMsPerTf: Map<Int, Long> = emptyMap(),
) {
    fun effectiveTfLadder(): List<Int> =
        (tfLadder.ifEmpty { listOf(fastTfMin, trendTfMin, volTfMin) })
            .filter { it > 0 }.distinct().sorted()

    fun barsFor(tfMin: Int): Int = (barsPerTf[tfMin] ?: when (tfMin) {
        fastTfMin -> 80
        trendTfMin -> 300
        volTfMin -> 200
        else -> 80
    }).coerceIn(36, 1000)

    fun readyBarsFor(tfMin: Int): Int = minOf(barsFor(tfMin), when (tfMin) {
        fastTfMin -> 40
        trendTfMin -> 205
        volTfMin -> 60
        else -> 36
    })

    fun refreshMsFor(tfMin: Int): Long = refreshMsPerTf[tfMin]
        ?: (tfMin * 60_000L).coerceAtLeast(5_000L)

    fun maxAgeMsFor(tfMin: Int): Long = maxAgeMsPerTf[tfMin]
        ?: (tfMin * 60_000L * 3L / 2L).coerceAtLeast(5_000L)
}

internal data class IhgScanFeedSeries(val bars: Int, val lastBarCloseMs: Long)

/** Freshness привязана к закрытию бара, а не ко времени сетевого ответа. */
internal fun ihgScanFeedReady(
    spec: IhgScanTaskSpec,
    snapshotRevision: Long,
    price: Double,
    candles1mCount: Int,
    series: Map<Int, IhgScanFeedSeries>,
    nowMs: Long,
): Boolean {
    if (snapshotRevision != spec.revision || nowMs < spec.warmupUntilMs ||
        price <= 0.0 || candles1mCount <= 0) return false
    return spec.effectiveTfLadder().all { tf ->
        val item = series[tf] ?: return@all false
        item.bars >= spec.readyBarsFor(tf) && item.lastBarCloseMs > 0L &&
            item.lastBarCloseMs <= nowMs + 1_000L &&
            nowMs - item.lastBarCloseMs <= spec.maxAgeMsFor(tf)
    }
}

/** Чистая политика мозга: жизненный цикл, каденсы и выбор ТФ одной монеты. */
internal object IhgScanTaskPlanner {
    const val TF_CANDIDATE_HOLD_MS = 5 * 60_000L
    const val TF_DWELL_MS = 15 * 60_000L

    fun build(
        config: IhgConfig,
        st: Ihg2State,
        nowMs: Long,
        previous: IhgScanTaskSpec?,
        feedReady: Boolean,
        bootstrapping: Boolean = false,
    ): IhgScanTaskSpec? {
        val hasRisk = st.qtyL > 0.0 || st.qtyS > 0.0 || st.legs.any {
            (it.status == Ihg2LegStatus.FILLED && it.qty > 0.0) ||
                it.status == Ihg2LegStatus.PLACED
        } || st.closeLinkL.isNotBlank() || st.closeLinkS.isNotBlank()

        if (!bootstrapping && !st.running && !hasRisk) return null

        val mode = when {
            bootstrapping -> IhgScanMode.BOOTSTRAP
            !st.running -> IhgScanMode.PROTECT
            previous == null || (previous.mode == IhgScanMode.BOOTSTRAP && !feedReady) ||
                (previous.mode == IhgScanMode.PROTECT && !feedReady) -> IhgScanMode.BOOTSTRAP
            st.brainPausedL && st.brainPausedS -> IhgScanMode.PAUSED
            else -> IhgScanMode.ACTIVE
        }

        val periods = when (mode) {
            IhgScanMode.BOOTSTRAP -> Triple(5_000L, 15_000L, 5_000L)
            IhgScanMode.ACTIVE -> Triple(5_000L, 60_000L, 10_000L)
            IhgScanMode.PAUSED -> Triple(30_000L, 120_000L, 30_000L)
            IhgScanMode.PROTECT -> Triple(10_000L, 30_000L, 30_000L)
        }

        var fastTf = previous?.fastTfMin?.takeIf { it in FAST_TFS } ?: 15
        var trendTf = previous?.trendTfMin ?: trendForFast(fastTf)
        var changedAt = previous?.tfChangedAtMs ?: nowMs
        var candidate = 0
        var candidateSince = 0L
        var warmupUntil = previous?.warmupUntilMs ?: 0L

        // В bootstrap/protect ТФ не меняется: сначала полный тёплый снимок.
        // Переключение возможно только в ACTIVE после независимого
        // подтверждения кандидата и dwell.
        if (mode == IhgScanMode.ACTIVE && previous != null && feedReady &&
            nowMs >= warmupUntil && st.atrPct > 0.0) {
            val desired = desiredFastTf(st.atrPct, fastTf)
            if (desired == fastTf) {
                candidate = 0
                candidateSince = 0L
            } else {
                candidate = desired
                candidateSince = if (previous.tfCandidateMin == desired && previous.tfCandidateSinceMs > 0L)
                    previous.tfCandidateSinceMs else nowMs
                val confirmed = nowMs - candidateSince >= TF_CANDIDATE_HOLD_MS
                val dwellPassed = nowMs - changedAt >= TF_DWELL_MS
                if (confirmed && dwellPassed) {
                    fastTf = desired
                    trendTf = trendForFast(fastTf)
                    changedAt = nowMs
                    warmupUntil = nowMs + fastTf * 60_000L
                    candidate = 0
                    candidateSince = 0L
                }
            }
        }

        val volTf = previous?.volTfMin?.takeIf { it in VOL_TFS } ?: 720
        val ladder = listOf(fastTf, trendTf, volTf).distinct().sorted()
        val bars = ladder.associateWith { tf ->
            when (tf) {
                fastTf -> 80
                trendTf -> 300
                volTf -> 200
                else -> 80
            }
        }
        val refresh = ladder.associateWith { tf -> (tf * 60_000L).coerceAtLeast(5_000L) }
        val maxAge = ladder.associateWith { tf -> refresh.getValue(tf) * 3L / 2L }
        val base = IhgScanTaskSpec(
            botId = config.id,
            symbol = config.symbol,
            revision = previous?.revision ?: 1L,
            mode = mode,
            pricePeriodMs = periods.first,
            sensorPeriodMs = periods.second,
            candle1mPeriodMs = periods.third,
            fastTfMin = fastTf,
            trendTfMin = trendTf,
            volTfMin = volTf,
            tfChangedAtMs = changedAt,
            tfCandidateMin = candidate,
            tfCandidateSinceMs = candidateSince,
            warmupUntilMs = warmupUntil,
            tfLadder = ladder,
            barsPerTf = bars,
            refreshMsPerTf = refresh,
            maxAgeMsPerTf = maxAge,
        )
        if (previous == null || base == previous) return base
        return base.copy(revision = (previous.revision + 1L).coerceAtLeast(1L))
    }

    /** ATR масштабируется как √ТФ. Новый ТФ предлагается только вне рабочего
     *  коридора шага и только если он реально приближает шаг к его центру.
     *  Геометрия (шаг/коридор) — доктрина IhgDoctrine, не ручка UI. */
    internal fun desiredFastTf(atrPct: Double, currentTf: Int): Int {
        val currentStep = IhgDoctrine.STEP_K * atrPct
        if (!currentStep.isFinite() || currentStep <= 0.0) return currentTf
        if (currentStep >= IhgDoctrine.G_MIN_PCT &&
            currentStep <= IhgDoctrine.G_MAX_PCT) return currentTf
        val target = sqrt(IhgDoctrine.G_MIN_PCT * IhgDoctrine.G_MAX_PCT)
        fun projected(tf: Int): Double = currentStep * sqrt(tf.toDouble() / currentTf.toDouble())
        val best = FAST_TFS.minBy { tf -> abs(ln(projected(tf) / target)) }
        return if (abs(ln(projected(best) / target)) + 1e-9 <
            abs(ln(projected(currentTf) / target))) best else currentTf
    }

    fun trendForFast(fastMin: Int): Int = when (fastMin) {
        1 -> 15
        5 -> 30
        15 -> 60
        else -> 240
    }

    val FAST_TFS = intArrayOf(1, 5, 15, 30, 60)
    val VOL_TFS = intArrayOf(240, 720)
}

/**
 * Чистый реестр владения заданиями. identity меняется при каждой новой версии
 * и при повторном создании после удаления; сетевой ответ публикуется только
 * при точном совпадении identity. Доступен JVM-тестам без Android.
 */
internal class IhgScanTaskRegistry {
    private data class Entry(val spec: IhgScanTaskSpec, val identity: Long)
    private val entries = LinkedHashMap<String, Entry>()
    private var identitySeq = 0L

    @Synchronized fun upsert(spec: IhgScanTaskSpec): Long {
        val old = entries[spec.botId]
        if (old?.spec == spec) return old.identity
        val identity = ++identitySeq
        entries[spec.botId] = Entry(spec, identity)
        return identity
    }

    @Synchronized fun remove(botId: String) { entries.remove(botId) }

    @Synchronized fun retainOnly(botIds: Set<String>) {
        entries.keys.retainAll(botIds)
    }

    @Synchronized fun identityOf(spec: IhgScanTaskSpec): Long? =
        entries[spec.botId]?.takeIf { it.spec == spec }?.identity

    @Synchronized fun isCurrent(botId: String, identity: Long): Boolean =
        entries[botId]?.identity == identity

    @Synchronized fun spec(botId: String): IhgScanTaskSpec? = entries[botId]?.spec

    @Synchronized fun specs(): List<IhgScanTaskSpec> = entries.values.map { it.spec }

    @Synchronized fun size(): Int = entries.size
}
