package com.cryptobot.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * R96: вкладка «Bybit» оформлена в фирменной гамме биржи — брендовый
 * оранжевый Bybit на тёмном (чёрно-графитовом) фоне. Значения цветов
 * бренда сверены с официальным логотипом (brandcolorcode.com/bybit:
 * Orange #F7A707, Black #000000). Палитра — только для вкладки Bybit;
 * общая тема приложения не трогается. Семантика ПнЛ (зелёный/красный)
 * сохранена — она не брендовая, а торговая.
 */
object BybitTheme {
    /** Фирменный оранжевый Bybit (логотип). */
    val Yellow = Color(0xFFF7A707)
    /** Приглушённый оранжевый — для вторичных акцентов и рамок. */
    val YellowDim = Color(0xFFB97E05)
    /** Фон вкладки — почти чёрный (графит). */
    val Bg = Color(0xFF0B0C0E)
    /** Поверхность карточек — тёмный графит в духе приложения Bybit. */
    val Surface = Color(0xFF17181E)
    /** Более светлая поверхность (строки, чипы). */
    val SurfaceVar = Color(0xFF22242C)
    /** Основной текст на поверхности. */
    val OnSurface = Color(0xFFE8E9EC)
    /** Вторичный текст. */
    val Muted = Color(0xFF9BA0A8)
    /** Торговая семантика (не бренд): прибыль/убыток. */
    val Green = Color(0xFF3FB950)
    val Red = Color(0xFFF85149)
}

/**
 * Карточка вкладки Bybit: как [CardBlock], но в гамме Bybit —
 * графитовая поверхность, заголовок фирменным оранжевым.
 */
@Composable
fun BybitCard(title: String, content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        colors = CardDefaults.cardColors(containerColor = BybitTheme.Surface)
    ) {
        Column(Modifier.padding(14.dp)) {
            Text(title, fontWeight = FontWeight.Bold, color = BybitTheme.Yellow)
            Spacer(Modifier.height(8.dp))
            content()
        }
    }
}
