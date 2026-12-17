package com.cryptobot.app.engine

// ═══ R307 «СВЕЖЕСТЬ И АНОМАЛИИ»: КНИГА СВЕЖЕСТИ СИГНАЛОВ ═══
// Каждый канал данных контура получает метку времени последнего живого
// обновления и свой TTL. Вето входа срабатывает только по каналу, который
// БЫЛ жив и просрочился: неподключённый канал вето не даёт (иначе бумажные
// прогоны без части каналов встали бы навсегда). Вето управляет только
// ВХОДАМИ — выходы и сопровождение позиции работают на любых данных.

enum class SignalKind(val ttlMs: Long, val ru: String) {
    TICK(10_000L, "цена"),            // WS-тик / REST-фолбэк (страж 6 с в менеджере)
    SPREAD(60_000L, "спред"),         // bid/ask из WS
    BAR_1M(660_000L, "свечи 1m"),     // хвост 1m для радара аномалий (TTL по каденсу решений: 2 бара 5m)
    BAR_5M(660_000L, "свечи 5m"),     // рабочий таймфрейм решений
    BAR_15M(1_800_000L, "свечи 15m"), // трендовый контекст признаков
    FUNDING(300_000L, "funding"),     // ставка/время funding из тикера
}

class SignalFreshness {
    private val stamps = java.util.EnumMap<SignalKind, Long>(SignalKind::class.java)

    fun touch(kind: SignalKind, nowMs: Long) { stamps[kind] = nowMs }

    fun ageMs(kind: SignalKind, nowMs: Long): Long? = stamps[kind]?.let { nowMs - it }

    fun touched(kind: SignalKind): Boolean = stamps.containsKey(kind)

    /** null — всё свежо; иначе русская причина по первому просроченному каналу. */
    fun veto(kinds: List<SignalKind>, nowMs: Long): String? {
        for (k in kinds) {
            val t = stamps[k] ?: continue          // канал не подключён — не судим
            val age = nowMs - t
            if (age > k.ttlMs)
                return "канал «" + k.ru + "» молчит " + (age / 1000) +
                    "с (TTL " + (k.ttlMs / 1000) + "с) — вход до свежих данных запрещён"
        }
        return null
    }

    companion object {
        /** Каналы, обязательные для решения о ВХОДЕ. */
        val ENTRY_KINDS = listOf(
            SignalKind.FUNDING, SignalKind.BAR_5M, SignalKind.BAR_15M, SignalKind.BAR_1M)
    }
}
