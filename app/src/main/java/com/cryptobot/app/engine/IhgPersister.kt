package com.cryptobot.app.engine

import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

// ═══════════════ R366 (К2): PERSISTER — один путь записи снимков IHG-2 ═══════════════
// Выделено из IhgBotManager (god object, аудит А2; дефект М3 «два пути записи»).
// Единственная точка записи состояния ядра: commit() с проверкой результата и
// громким троттлированным сигналом при отказе диска. Чтение снимка для
// восстановления ядра и опыта политики — тоже здесь: одна схема, один класс.

/** Персист IHG-2. Готовое (ready) ядро персистится; недособранное НИКОГДА не
 *  затирает живой снимок (гонка vc324, урок 47.68). */
internal class IhgPersister(private val mgr: IhgBotManager) {

    /** R304: троттлинг предупреждений об отказе диска (на бота). */
    private val persistWarnAtMs = ConcurrentHashMap<String, Long>()
    internal fun removeWarn(id: String) { persistWarnAtMs.remove(id) }

    /** R304: единая точка персиста состояния ядра — commit() с проверкой
     *  результата и громким троттлированным сигналом в журнал при отказе диска.
     *  force — только из stopBot: осознанная остановка обязана записать run:false. */
    internal fun persistEngine(id: String, engine: Ihg2Engine, nowMs: Long,
                               force: Boolean = false) {
        // R305: недособранное ядро (старт ещё идёт) НЕ персистится никогда —
        // пустое состояние не имеет права затирать живой снимок (гонка vc324).
        if (!force && mgr.runtimes[id]?.ready != true) return
        runCatching {
            val ok = mgr.prefs.saveIhg2State(id, ihg2StateToJson(engine.exportState(), nowMs))
            if (!ok) {
                val last = persistWarnAtMs[id] ?: 0L
                if (nowMs - last >= PERSIST_WARN_GAP_MS) {
                    persistWarnAtMs[id] = nowMs
                    mgr.pushEvent("🚨 ${engine.config.symbol}: снимок состояния НЕ сохранён (commit=false) · " +
                        "при перезапуске реализованное восстановится по потоку сделок")
                }
            }
        }
    }

    /** Экспорт опыта политики (мозг) — рядом со снимком ядра, тот же класс. */
    internal fun persistBrain(id: String) {
        runCatching { mgr.policies[id]?.let { mgr.prefs.saveIhg2Brain(id, it.exportJson()) } }
    }

    /** Метка «осознанно остановлен» в существующем снимке БЕЗ перезаписи
     *  состояния (снимок пустого недособранного ядра никогда не пишется). */
    internal fun markSnapshotStopped(id: String) {
        val json = mgr.prefs.loadIhg2State(id) ?: return
        runCatching {
            val o = JSONObject(json)
            o.put("run", false)
            mgr.prefs.saveIhg2State(id, o.toString())
        }
    }

    /** Восстановление состояния ядра и опыта политики из снимка при старте
     *  (R304: сверка с аккумулятором потока сделок — он переживает отказы диска
     *  чаще снимка). Возвращает true, если ядро приняло снимок. */
    internal fun restoreState(config: IhgConfig, engine: Ihg2Engine,
                              policy: Ihg2PolicyCenter): Boolean {
        val snapJson = mgr.prefs.loadIhg2State(config.id)
        var restoredState = snapJson?.let { ihg2StateFromJson(it) }
        if (restoredState != null) {
            // R304: сверка снимка с потоком сделок — дельта-аккумулятор пишется на
            // каждом денежном событии и переживает отказы диска чаще снимка
            val snap = restoredState.realizedPnl
            val accum = mgr.prefs.ihg2RealizedAccumOrNull(config.id)
            when {
                accum == null -> mgr.prefs.setIhg2RealizedAccum(config.id, snap)
                accum > snap + 0.01 -> {
                    mgr.pushEvent("♻ ${config.symbol}: снимок диска отстал — реализованное " +
                        "восстановлено по потоку сделок ${"%+.2f".format(snap)} → " +
                        "${"%+.2f".format(accum)} USDT")
                    restoredState = restoredState.copy(realizedPnl = accum)
                }
                snap > accum + 0.01 -> mgr.prefs.setIhg2RealizedAccum(config.id, snap)
            }
        }
        val restored = restoredState?.takeIf { engine.restoreState(it) } != null
        mgr.prefs.loadIhg2Brain(config.id)?.let { json ->
            runCatching { policy.importJson(json) }
        }
        if (restored) {
            val snapAge = snapJson?.let { ihg2SnapshotTsMs(it) }?.let { ts ->
                if (ts > 0L) {
                    val ageMin = (System.currentTimeMillis() - ts) / 60000L
                    "снимок от ${java.text.SimpleDateFormat("dd.MM HH:mm:ss", java.util.Locale.US).format(java.util.Date(ts))} (возраст $ageMin мин)"
                } else "снимок старого формата"
            } ?: "снимок"
            mgr.pushEvent("💾 ${config.symbol}: состояние IHG-2 восстановлено ($snapAge) — " +
                "ног в корзине: ${engine.state.value.legs.count { it.status == Ihg2LegStatus.FILLED }}, " +
                "реализ. ПнЛ ${"%+.2f".format(engine.state.value.realizedPnl)} USDT")
        }
        return restored
    }

    private companion object {
        /** R304: минимальный интервал между предупреждениями об отказе диска (на бота). */
        const val PERSIST_WARN_GAP_MS = 600_000L
    }
}
