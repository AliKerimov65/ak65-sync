package com.cryptobot.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.cryptobot.app.engine.BotsPerfSummary

/**
 * R88: палитра Bybit для карточки результативности на главной странице.
 * Фирменный оранжево-золотой акцент (#F7A600) на глубоком тёмном фоне,
 * биржевые зелёный/красный для PnL, приглушённый серый для вторичного текста.
 */
private val BybitGold = Color(0xFFF7A600)
private val BybitGreen = Color(0xFF0ECB81)
private val BybitRed = Color(0xFFF6465D)
private val BybitText = Color(0xFFEAECEF)
private val BybitMuted = Color(0xFF848E9C)
private val BybitCardBg = Color(0xFF12161F)
private val BybitDivider = Color(0xFF2B3139)

private fun pnlColor(v: Double): Color = when {
    v > 0.004999 -> BybitGreen
    v < -0.004999 -> BybitRed
    else -> BybitMuted
}

/**
 * R90: карточка «Результативность ботов» — блоками по вкладкам (AlgoTrading,
 * Боты, АЦТА) + строка «Всего». У каждого блока два скопа: «СУТКИ» (с 00:00
 * UTC) и «ИТОГО» (за всё время работы). Данные — готовые блоки
 * [BotsPerfSummary.BlockRow] (агрегация в DashboardScreen); компонент чисто
 * презентационный.
 */
@Composable
fun BotsPerfCard(blocks: List<BotsPerfSummary.BlockRow>) {
    val total = BotsPerfSummary.totalOf(blocks)
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = BybitCardBg),
        border = BorderStroke(1.dp, BybitGold.copy(alpha = 0.35f)),
    ) {
        Column(Modifier.padding(14.dp)) {
            // ── Шапка карточки ──
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "РЕЗУЛЬТАТИВНОСТЬ БОТОВ",
                    color = BybitGold,
                    fontWeight = FontWeight.Bold,
                    style = MaterialTheme.typography.bodyMedium,
                    letterSpacing = 1.1.sp,
                )
                Spacer(Modifier.weight(1f))
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = BybitGold.copy(alpha = 0.12f),
                ) {
                    Text(
                        "NET · USDT",
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        color = BybitGold,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            HorizontalDivider(color = BybitGold.copy(alpha = 0.25f), thickness = 1.dp)

            // ── Подписи колонок скопов ──
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Spacer(Modifier.weight(1f))
                Text(
                    "СУТКИ",
                    modifier = Modifier.width(96.dp),
                    color = BybitMuted,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.8.sp,
                    textAlign = TextAlign.End,
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    "ИТОГО",
                    modifier = Modifier.width(96.dp),
                    color = BybitMuted,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.8.sp,
                    textAlign = TextAlign.End,
                )
            }

            blocks.forEachIndexed { i, block ->
                BlockPerfRow(block)
                if (i != blocks.lastIndex) {
                    HorizontalDivider(color = BybitDivider, thickness = 0.7.dp)
                }
            }

            // ── Строка «Всего» ──
            Spacer(Modifier.height(10.dp))
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = BybitGold.copy(alpha = 0.07f),
                border = BorderStroke(1.dp, BybitGold.copy(alpha = 0.20f)),
            ) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "ВСЕГО",
                            color = BybitGold,
                            fontWeight = FontWeight.Bold,
                            style = MaterialTheme.typography.bodyMedium,
                            letterSpacing = 0.8.sp,
                        )
                        Spacer(Modifier.weight(1f))
                        StatCell(
                            pnl = total.todayPnl,
                            deals = total.todayDeals,
                            wins = total.todayWins,
                            emphasize = true,
                        )
                        Spacer(Modifier.width(10.dp))
                        StatCell(
                            pnl = total.totalPnl,
                            deals = total.totalDeals,
                            wins = total.totalWins,
                            emphasize = true,
                        )
                    }
                    Spacer(Modifier.height(3.dp))
                    Text(
                        "сумма по всем вкладкам · ${total.blocks} " +
                            BotsPerfSummary.plural(total.blocks, "блок", "блока", "блоков"),
                        color = BybitMuted,
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }

            // ── Сноска ──
            Spacer(Modifier.height(8.dp))
            Text(
                "Сутки — с 00:00 UTC · нетто после комиссий и фандинга",
                color = BybitMuted.copy(alpha = 0.8f),
                style = MaterialTheme.typography.labelSmall,
            )
        }
    }
}

/** Блок вкладки: статус-точка, название, подпись · две колонки скопов. */
@Composable
private fun BlockPerfRow(block: BotsPerfSummary.BlockRow) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(7.dp)
                        .background(
                            if (block.running) BybitGreen else BybitMuted.copy(alpha = 0.5f),
                            CircleShape,
                        )
                )
                Spacer(Modifier.width(7.dp))
                Text(
                    block.title,
                    color = BybitText,
                    fontWeight = FontWeight.SemiBold,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            Spacer(Modifier.height(2.dp))
            Text(
                block.subtitle,
                color = BybitMuted,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        StatCell(pnl = block.todayPnl, deals = block.todayDeals, wins = block.todayWins)
        Spacer(Modifier.width(10.dp))
        StatCell(pnl = block.totalPnl, deals = block.totalDeals, wins = block.totalWins)
    }
}

/** Колонка скопа: PnL крупно, под ним «N сделок · WR x%». */
@Composable
private fun StatCell(pnl: Double, deals: Int, wins: Int, emphasize: Boolean = false) {
    Column(Modifier.width(96.dp), horizontalAlignment = Alignment.End) {
        Text(
            BotsPerfSummary.fmtPnl(pnl),
            color = pnlColor(pnl),
            fontWeight = FontWeight.Bold,
            style = if (emphasize) MaterialTheme.typography.bodyLarge
                else MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.End,
        )
        Text(
            "${BotsPerfSummary.dealsText(deals)} · WR ${BotsPerfSummary.fmtWr(wins, deals)}",
            color = BybitMuted,
            style = MaterialTheme.typography.labelSmall,
            textAlign = TextAlign.End,
        )
    }
}
