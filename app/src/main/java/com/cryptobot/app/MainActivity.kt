package com.cryptobot.app

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountBalanceWallet
import androidx.compose.material.icons.filled.Analytics
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material.icons.filled.Loop
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material.icons.filled.TrendingUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.collectAsState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.cryptobot.app.ui.AlgoTradingScreen
import com.cryptobot.app.ui.DashboardScreen
import com.cryptobot.app.ui.SettingsScreen
import com.cryptobot.app.updates.UpdateBanner
import com.cryptobot.app.updates.UpdateBus
import com.cryptobot.app.updates.UpdateController
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext

private val DarkScheme = darkColorScheme(
    primary = Color(0xFF58A6FF),
    secondary = Color(0xFF3FB950),
    tertiary = Color(0xFFD29922),
    background = Color(0xFF0E1117),
    surface = Color(0xFF161B22),
    surfaceVariant = Color(0xFF21262D),
    error = Color(0xFFF85149),
    onBackground = Color(0xFFE6EDF3),
    onSurface = Color(0xFFE6EDF3),
)

class MainActivity : ComponentActivity() {

    private val notifPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 33) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        // Просим исключить приложение из оптимизации батареи (критично для фоновой торговли)
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (!Platform.serverViewerMode && !pm.isIgnoringBatteryOptimizations(packageName)) {
            runCatching {
                startActivity(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                        .setData(Uri.parse("package:$packageName"))
                )
            }
        }
        setContent {
            MaterialTheme(colorScheme = DarkScheme) {
                Root()
            }
        }
    }
}

// R354: 7 вкладок — добавлен «Дело» (Case HQ: штаб дела Kerimov v. Bybit,
// контент грузится из asset либо скачанного бандла; торговую логику не трогает).
// Подписи сокращены, чтобы все вкладки помещались в нижний бар без обрезания
// (шрифт 10sp, maxLines = 1 — см. Root).
// R68: вкладка «Сканер» удалена — её настройки перенесены на AlgoTrading.
private enum class Tab(val title: String, val icon: androidx.compose.ui.graphics.vector.ImageVector) {
    DASHBOARD("Главная", Icons.Filled.Dashboard),
    ALGOTRADING("AlgoTrading", Icons.Filled.TrendingUp),   // R65: бот по ТЗ v2.0 вместо «Анализ»
    BOTS("Боты", Icons.Filled.SmartToy),
    ACTA("АЦТА", Icons.Filled.Loop),
    BYBIT("Bybit", Icons.Filled.AccountBalanceWallet),
    CASE("Дело", Icons.Filled.Folder),                     // R354: Case HQ
    ADVISOR("Советник", Icons.Filled.Lightbulb),           // R407: Advisor Pro (Trend + Pump/Dump)
    SETTINGS("Настройки", Icons.Filled.Settings)
}

@Composable
fun Root() {
    var tab by remember { mutableStateOf(Tab.DASHBOARD) }
    // R209: автообновление — контроллер баннера; автопроверка при запуске и
    // каждый час внутри сессии (R243, отключается в настройках; троттл в maybeAutoCheck).
    // Баннер рисуется поверх контента вкладки.
    val context = LocalContext.current
    val updateScope = rememberCoroutineScope()
    val updateCtl = remember { UpdateController(context).also { UpdateBus.controller = it } }
    LaunchedEffect(Unit) {
        while (true) {
            updateCtl.maybeAutoCheck(updateScope)   // R243: троттл 1 ч внутри
            kotlinx.coroutines.delay(UpdateController.AUTO_INTERVAL_MS)
        }
    }
    // Внешний запрос вкладки (R92: из паспорта «Оценки монеты» — на «АЦТА»).
    // R101: канал предзаполнения IHG из сканера сигналов (R61) зачищен —
    // бот IHG связан исключительно со встроенным сканером данных.
    val navRequest by com.cryptobot.app.ui.AppNavBus.requestedTab
    LaunchedEffect(navRequest) {
        navRequest?.let { name ->
            Tab.entries.firstOrNull { it.title == name }?.let { tab = it }
            com.cryptobot.app.ui.AppNavBus.requestedTab.value = null
        }
    }
    // R31: если прошлый сеанс завершился крашем — показать сохранённый стек-трейс
    // один раз, поверх главного экрана (файл удаляется при чтении).
    var crashReport by remember { mutableStateOf(CryptoBotApp.consumeCrashReport()) }
    crashReport?.let { report ->
        val clipboard = LocalClipboardManager.current
        AlertDialog(
            onDismissRequest = { crashReport = null },
            title = { Text("Приложение завершилось с ошибкой") },
            text = {
                Column(Modifier.heightIn(max = 340.dp).verticalScroll(rememberScrollState())) {
                    Text("Пришлите этот отчёт разработчику — по нему находится точная строка сбоя:",
                        style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(8.dp))
                    SelectionContainer {
                        Text(report, style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace, fontSize = 10.sp)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    clipboard.setText(AnnotatedString(report))
                    crashReport = null
                }) { Text("Скопировать и закрыть") }
            },
            dismissButton = {
                TextButton(onClick = { crashReport = null }) { Text("Закрыть") }
            }
        )
    }
    Scaffold(
        modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background),
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                val itemColors = NavigationBarItemDefaults.colors(
                    selectedIconColor = MaterialTheme.colorScheme.primary,
                    selectedTextColor = MaterialTheme.colorScheme.primary,
                    unselectedIconColor = Color(0xFF8B949E),
                    unselectedTextColor = Color(0xFF8B949E),
                )
                // 6 вкладок в одном баре: компактные подписи (10sp, одна строка, без переноса),
                // чтобы текст не обрезался и не переносился («Дашбо рд» / «Инфин ити»)
                Tab.entries.forEach { t ->
                    NavigationBarItem(selected = tab == t, onClick = { tab = t },
                        icon = {
                            if (t == Tab.ACTA) {
                                // R227: живая иконка АЦТА — вращается, когда у АЦТА-ботов
                                // (вкл. автозапуск дирижёра) есть монета в работе (RUNNING),
                                // и зеленеет при открытой позиции
                                com.cryptobot.app.ui.ActaTabIcon()
                            } else Icon(t.icon, null)
                        },
                        label = {
                            Text(t.title, maxLines = 1, softWrap = false, fontSize = 10.sp)
                        },
                        colors = itemColors)
                }
            }
        }
    ) { padding ->
        Column(Modifier.padding(padding)) {
            // R209: баннер обновления поверх контента вкладки
            UpdateBanner(updateCtl, updateScope)
            androidx.compose.foundation.layout.Box(Modifier.weight(1f)) {
                when (tab) {
                Tab.DASHBOARD -> DashboardScreen()
                Tab.ALGOTRADING -> AlgoTradingScreen()
                Tab.BOTS -> com.cryptobot.app.ui.BotsScreen()
                    Tab.ACTA -> com.cryptobot.app.ui.ActaScreen()
                Tab.BYBIT -> com.cryptobot.app.ui.BybitScreen()
                Tab.CASE -> com.cryptobot.app.casehq.CaseHQScreen()   // R354
                Tab.ADVISOR -> com.cryptobot.app.ui.AdvisorScreen()   // R407
                Tab.SETTINGS -> SettingsScreen()
                }
            }
        }
    }
}
