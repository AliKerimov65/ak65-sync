package com.cryptobot.app.scout

/**
 * R96: пуш-уведомления о пойманных точках входа «Оценки монеты»
 * (канал «scout_entries», создаётся в CryptoBotApp). При отключённых
 * уведомлениях/отсутствии разрешения — тихий пропуск; внутри алерта уже
 * есть дедуп кулдауном (ScoutAlerts), здесь троттлинга нет.
 */
object ScoutPush {

    const val CHANNEL = "scout_entries"

    fun notify(context: android.content.Context, a: EntryAlert) {
        runCatching {
            val nm = androidx.core.app.NotificationManagerCompat.from(context)
            if (!nm.areNotificationsEnabled()) return
            if (android.os.Build.VERSION.SDK_INT >= 33 &&
                androidx.core.content.ContextCompat.checkSelfPermission(context,
                    android.Manifest.permission.POST_NOTIFICATIONS) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED) return
            val dirTxt = if (a.isLong) "LONG" else "SHORT"
            val px = { v: Double -> ScoutAnalyzer.fmtPx(v) }
            val short = "вход ${px(a.entryPrice)} · стоп ${px(a.stopLoss)} · " +
                "TP1 ${px(a.tp1)} · риск ${ScoutAnalyzer.fmt2(a.riskUsdt)} USDT"
            val full = buildString {
                append("Тип входа: ${a.entryTypeRu}; стоп −")
                append(ScoutAnalyzer.fmt2(a.stopPct * 100)).append("%\n")
                append("Тейки: TP1 ").append(px(a.tp1)).append(" (R:R ")
                append(ScoutAnalyzer.fmt2(a.rr1)).append(") · TP2 ").append(px(a.tp2))
                append(" · TP3 ").append(px(a.tp3)).append('\n')
                append("Размер: номинал ").append(ScoutAnalyzer.fmt2(a.notional))
                append(" USDT · маржа ").append(ScoutAnalyzer.fmt2(a.margin))
                append(" USDT · плечо ").append(a.leverage).append("×\n")
                append("Досягаемость TP1: ${(a.probTp1 * 100).toInt()}% · отработка ")
                append(ScoutAlerts.fmtHours(a.medianHoursTp1))
                append("; вся лестница ").append(ScoutAlerts.fmtHours(a.medianHoursTp3))
                if (a.existingPosition) append("\n⚠ По монете есть позиция — добавка")
                if (a.note.isNotEmpty()) append("\n⚠ ").append(a.note)
            }
            val n = androidx.core.app.NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("🎯 Точка входа: ${a.symbol} $dirTxt (${a.rating}/100)")
                .setContentText(short)
                .setStyle(androidx.core.app.NotificationCompat.BigTextStyle().bigText(full))
                .setPriority(androidx.core.app.NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .build()
            nm.notify(a.id.hashCode(), n)
        }
    }
}
