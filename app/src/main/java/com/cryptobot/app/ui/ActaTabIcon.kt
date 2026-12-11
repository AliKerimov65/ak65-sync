package com.cryptobot.app.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Loop
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import com.cryptobot.app.engine.ActaBotManager
import kotlinx.coroutines.delay

// ═══ R227: живая иконка вкладки АЦТА (две стрелки по кругу) ═══
// ВРАЩАЕТСЯ, когда хотя бы один АЦТА-бот (включая автозапуск дирижёром R226 —
// его боты живут в том же ActaBotManager) имеет монету в работе (RUNNING);
// ЗЕЛЕНЕЕТ, когда есть открытая позиция. Состояние читается из публичных
// StateFlow менеджера; покадровый опрос — пульс 1с (StateFlow.value не
// триггерит рекомпозицию сам по себе).

private val ActaTabGreen = Color(0xFF66BB6A)

@Composable
fun ActaTabIcon() {
    val context = LocalContext.current
    val manager = remember { ActaBotManager.get(context) }
    val bots by manager.bots.collectAsState()
    var pulse by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) { delay(1000); pulse++ }
    }
    @Suppress("UNUSED_EXPRESSION") pulse   // пульс — триггер перечтения состояний
    val anyRunning = bots.any { manager.statesOf(it.id)?.value?.status == "RUNNING" }
    val anyPosition = bots.any { manager.statesOf(it.id)?.value?.pos != null }
    val spin = rememberInfiniteTransition(label = "actaTabSpin")
    val angle by spin.animateFloat(
        initialValue = 0f, targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(1600, easing = LinearEasing)),
        label = "actaTabSpinAngle")
    Icon(
        imageVector = Icons.Filled.Loop,
        contentDescription = "АЦТА",
        tint = if (anyPosition) ActaTabGreen else Color.Unspecified,
        modifier = Modifier.graphicsLayer { rotationZ = if (anyRunning) angle else 0f }
    )
}
