package com.scout.v2ray

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.scout.v2ray.engine.NetworkResolver
import com.scout.v2ray.engine.ScoutForegroundService
import com.scout.v2ray.engine.SmartScoutEngine
import com.scout.v2ray.model.CountryBucket
import com.scout.v2ray.model.RegionHealth
import com.scout.v2ray.model.VpnNode
import kotlin.system.exitProcess

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerForActivityResult(ActivityResultContracts.RequestPermission()) {}.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (ScoutForegroundService.engineInstance == null) {
            ScoutForegroundService.engineInstance = SmartScoutEngine(applicationContext)
        }
        val engine = ScoutForegroundService.engineInstance!!

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                ScoutMainScreen(
                    engine = engine,
                    onStartBackgroundScan = { speed, bsOnly ->
                        val intent = Intent(this, ScoutForegroundService::class.java).apply {
                            action = ScoutForegroundService.ACTION_START
                            putExtra(ScoutForegroundService.EXTRA_SPEED, speed)
                            putExtra(ScoutForegroundService.EXTRA_BS_ONLY, bsOnly)
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)
                    },
                    onStopBackgroundScan = {
                        startService(Intent(this, ScoutForegroundService::class.java).apply { action = ScoutForegroundService.ACTION_STOP })
                    },
                    onKillApp = {
                        stopService(Intent(this, ScoutForegroundService::class.java))
                        finishAndRemoveTask()
                        exitProcess(0)
                    }
                )
            }
        }
    }
}
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScoutMainScreen(
    engine: SmartScoutEngine,
    onStartBackgroundScan: (Float, Boolean) -> Unit,
    onStopBackgroundScan: () -> Unit,
    onKillApp: () -> Unit
) {
    val buckets by engine.buckets.collectAsState()
    val statusText by engine.statusText.collectAsState()
    val isScanning by engine.isScanning.collectAsState()
    val logs by NetworkResolver.logs.collectAsState()

    var targetSpeed by remember { mutableFloatStateOf(95f) }
    var showLogs by remember { mutableStateOf(true) }
    var showScriptDialog by remember { mutableStateOf(false) }
    var scriptInputText by remember { mutableStateOf(engine.getScriptText()) }
    var activeScriptLabel by remember { mutableStateOf(engine.getActiveScriptName()) }
    var pendingExportNodes by remember { mutableStateOf<List<VpnNode>>(emptyList()) }

    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current

    val openScriptLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Throwable) {}
            if (engine.bindExternalScriptUri(uri)) {
                scriptInputText = engine.getScriptText()
                activeScriptLabel = engine.getActiveScriptName()
                Toast.makeText(context, "Внешний модуль подключен!", Toast.LENGTH_SHORT).show()
            } else Toast.makeText(context, "Ошибка чтения файла", Toast.LENGTH_SHORT).show()
        }
    }

    val exportScriptLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null && engine.exportScriptToUri(uri)) Toast.makeText(context, "Скрипт сохранен!", Toast.LENGTH_LONG).show()
    }

    val exportNodesLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null && pendingExportNodes.isNotEmpty()) {
            try {
                context.contentResolver.openOutputStream(uri)?.bufferedWriter()?.use { w -> pendingExportNodes.forEach { w.write(it.rawUri + "\n") } }
                Toast.makeText(context, "Сохранено ${pendingExportNodes.size} серверов в файл!", Toast.LENGTH_LONG).show()
            } catch (_: Throwable) { Toast.makeText(context, "Ошибка записи файла", Toast.LENGTH_SHORT).show() }
        }
    }

    if (showScriptDialog) {
        AlertDialog(
            onDismissRequest = { showScriptDialog = false },
            title = { Text("Модуль поиска (scout_script.js)", fontSize = 15.sp, fontWeight = FontWeight.Bold) },
            text = {
                Column {
                    Text("Активен: $activeScriptLabel", fontSize = 11.sp, color = Color(0xFF81C784))
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(onClick = { exportScriptLauncher.launch("scout_script.js") }, modifier = Modifier.weight(1f)) {
                            Text("Выгрузить JS", fontSize = 11.sp)
                        }
                        OutlinedButton(onClick = { openScriptLauncher.launch(arrayOf("*/*")) }, modifier = Modifier.weight(1f)) {
                            Text("Загрузить JS", fontSize = 11.sp)
                        }
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    OutlinedTextField(
                        value = scriptInputText,
                        onValueChange = { scriptInputText = it },
                        modifier = Modifier.fillMaxWidth().height(200.dp),
                        textStyle = TextStyle(fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    engine.saveScriptText(scriptInputText)
                    activeScriptLabel = engine.getActiveScriptName()
                    showScriptDialog = false
                    Toast.makeText(context, "Скрипт применен!", Toast.LENGTH_SHORT).show()
                }) { Text("Применить") }
            },
            dismissButton = { TextButton(onClick = { showScriptDialog = false }) { Text("Закрыть") } }
        )
    }
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("V2Ray Smart Scout Pro", fontWeight = FontWeight.Bold, fontSize = 17.sp)
                        Text(statusText, fontSize = 11.sp, color = Color(0xFF90CAF9))
                    }
                },
                actions = {
                    IconButton(onClick = {
                        scriptInputText = engine.getScriptText()
                        activeScriptLabel = engine.getActiveScriptName()
                        showScriptDialog = true
                    }) { Icon(Icons.Default.Code, contentDescription = "Модуль", tint = Color(0xFF64B5F6)) }
                    IconButton(onClick = { showLogs = !showLogs }) {
                        Icon(Icons.Default.Terminal, contentDescription = "Логи", tint = if (showLogs) Color(0xFF81C784) else Color.Gray)
                    }
                    IconButton(onClick = onKillApp) {
                        Icon(Icons.Default.PowerSettingsNew, contentDescription = "Выход", tint = Color(0xFFEF5350))
                    }
                }
            )
        }
    ) { padding ->
        Column(modifier = Modifier.padding(padding).fillMaxSize().padding(horizontal = 12.dp)) {
            Card(shape = RoundedCornerShape(14.dp), colors = CardDefaults.cardColors(containerColor = Color(0xFF1E222A)), modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Порог скорости: ${targetSpeed.toInt()} Мбит/с", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        Spacer(modifier = Modifier.weight(1f))
                        Text(if (targetSpeed >= 90f) "Wi-Fi 100M" else "4G / Резерв", fontSize = 11.sp, color = Color(0xFF81C784))
                    }
                    Slider(value = targetSpeed, onValueChange = { targetSpeed = it }, valueRange = 20f..110f)

                    if (!isScanning) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    NetworkResolver.clearLogs()
                                    NetworkResolver.log("🛡️ Старт краулера ТОЛЬКО БС-шлюзов...")
                                    onStartBackgroundScan(targetSpeed, true)
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF7B1FA2)),
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(10.dp)
                            ) {
                                Icon(Icons.Default.Shield, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Только БС", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }
                            Button(
                                onClick = {
                                    NetworkResolver.clearLogs()
                                    NetworkResolver.log("🌍 Старт глубокого поиска (Мир + БС)...")
                                    onStartBackgroundScan(targetSpeed, false)
                                },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(10.dp)
                            ) {
                                Icon(Icons.Default.Public, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Общий поиск", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    } else {
                        Button(
                            onClick = { onStopBackgroundScan() },
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFD32F2F)),
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Icon(Icons.Default.Stop, contentDescription = null)
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Остановить поиск (сохранить найденное)", fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
            if (isScanning) {
                Spacer(modifier = Modifier.height(6.dp))
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            AnimatedVisibility(visible = showLogs) {
                Card(shape = RoundedCornerShape(10.dp), colors = CardDefaults.cardColors(containerColor = Color(0xFF0D1117)), modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
                    Column(modifier = Modifier.padding(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Полный журнал (${logs.size} строк)", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color(0xFF58A6FF))
                            Spacer(modifier = Modifier.weight(1f))
                            Text(
                                text = "Копировать весь лог",
                                fontSize = 11.sp,
                                color = Color(0xFF81C784),
                                modifier = Modifier.clickable {
                                    clipboard.setText(AnnotatedString(NetworkResolver.getFullLogText()))
                                    Toast.makeText(context, "Скопировано ${logs.size} строк лога", Toast.LENGTH_SHORT).show()
                                }
                            )
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                        val logScroll = rememberScrollState()
                        LaunchedEffect(logs.size) { logScroll.scrollTo(logScroll.maxValue) }
                        Box(modifier = Modifier.fillMaxWidth().height(95.dp).verticalScroll(logScroll)) {
                            Text(
                                text = if (logs.isEmpty()) "Выберите «Только БС» или «Общий поиск»..." else logs.takeLast(80).joinToString("\n"),
                                fontSize = 10.sp, lineHeight = 13.sp, fontFamily = FontFamily.Monospace, color = Color(0xFFC9D1D9)
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
                items(buckets, key = { it.countryCode }) { bucket ->
                    CountryAccordionCard(
                        bucket = bucket,
                        onCopySingle = { node ->
                            clipboard.setText(AnnotatedString(node.rawUri))
                            Toast.makeText(context, "Скопирован ${node.protocol} (${node.pingMs} мс)", Toast.LENGTH_SHORT).show()
                        },
                        onCopyFullBucket = {
                            val fullList = engine.getAllNodesForBucket(bucket.countryCode).ifEmpty { bucket.nodes }
                            val safeList = fullList.take(1500)
                            clipboard.setText(AnnotatedString(safeList.joinToString("\n") { it.rawUri }))
                            val note = if (fullList.size > 1500) " (ТОП-1500; все — через «В файл .txt»)" else ""
                            Toast.makeText(context, "Скопировано ${safeList.size} серверов$note", Toast.LENGTH_LONG).show()
                        },
                        onSaveBucketToFile = {
                            val fullList = engine.getAllNodesForBucket(bucket.countryCode).ifEmpty { bucket.nodes }
                            pendingExportNodes = fullList
                            exportNodesLauncher.launch("servers_${bucket.countryCode.lowercase()}.txt")
                        }
                    )
                }
            }
        }
    }
}
@Composable
fun CountryAccordionCard(
    bucket: CountryBucket,
    onCopySingle: (VpnNode) -> Unit,
    onCopyFullBucket: () -> Unit,
    onSaveBucketToFile: () -> Unit
) {
    var expanded by remember { mutableStateOf(bucket.health == RegionHealth.WHITE_LIST_BS) }

    val indicatorColor = when (bucket.health) {
        RegionHealth.WHITE_LIST_BS -> Color(0xFFAB47BC)
        RegionHealth.EXCELLENT -> Color(0xFF4CAF50)
        RegionHealth.MODERATE -> Color(0xFFFFB300)
        RegionHealth.DEGRADED -> Color(0xFFE53935)
        RegionHealth.FALLBACK -> Color(0xFF29B6F6)
    }

    Card(shape = RoundedCornerShape(12.dp), colors = CardDefaults.cardColors(containerColor = Color(0xFF1A1D24))) {
        Column {
            Row(
                modifier = Modifier.fillMaxWidth().background(indicatorColor.copy(alpha = 0.16f)).clickable { expanded = !expanded }.padding(14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(modifier = Modifier.size(12.dp).clip(CircleShape).background(indicatorColor))
                Spacer(modifier = Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text("${bucket.flag} ${bucket.countryName}", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    Text("До ${bucket.maxSpeedMbps.toInt()} Мбит • Мин. ${bucket.minPing} мс • Нагрузка ~${bucket.avgLoadPercent}%", fontSize = 11.sp, color = Color.LightGray)
                }
                Surface(color = indicatorColor.copy(alpha = 0.25f), shape = RoundedCornerShape(8.dp)) {
                    Text("ТОП ${bucket.nodes.size}", modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp), fontSize = 12.sp, fontWeight = FontWeight.Bold, color = indicatorColor)
                }
                Spacer(modifier = Modifier.width(6.dp))
                Icon(imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore, contentDescription = null)
            }

            AnimatedVisibility(visible = expanded) {
                Column(modifier = Modifier.padding(10.dp)) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = onCopyFullBucket, modifier = Modifier.weight(1f), shape = RoundedCornerShape(8.dp)) {
                            Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(14.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("В буфер (до 1500)", fontSize = 11.sp)
                        }
                        OutlinedButton(onClick = onSaveBucketToFile, modifier = Modifier.weight(1f), shape = RoundedCornerShape(8.dp)) {
                            Icon(Icons.Default.SaveAlt, contentDescription = null, modifier = Modifier.size(14.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("В файл .txt (Все)", fontSize = 11.sp)
                        }
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    bucket.nodes.forEach { node ->
                        val loadColor = when {
                            node.loadPercent <= 35 -> Color(0xFF81C784)
                            node.loadPercent <= 65 -> Color(0xFFFFD54F)
                            else -> Color(0xFFE57373)
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp).background(Color(0xFF232730), RoundedCornerShape(8.dp)).padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("${node.protocol} • ${node.resolvedIp}", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, modifier = Modifier.weight(1f, fill = false))
                                    if (node.isBlackoutVerified) {
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text("🔥 ГЛУШИЛКА OK", fontSize = 10.sp, color = Color(0xFF69F0AE), fontWeight = FontWeight.Bold)
                                    } else if (node.isAiReady) {
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text("🤖 ИИ", fontSize = 10.sp, color = Color(0xFF64B5F6), fontWeight = FontWeight.Bold)
                                    }
                                }
                                Text("⚡ ~${node.estimatedMbps.toInt()} Мбит | ⏱ ${node.pingMs} мс | Нагр. ${node.loadPercent}%", fontSize = 11.sp, color = loadColor, maxLines = 1)
                                Text("Облако: ${node.ispName} • SNI: ${node.sni}", fontSize = 10.sp, color = Color.Gray, maxLines = 1)
                            }
                            IconButton(onClick = { onCopySingle(node) }) {
                                Icon(Icons.Default.ContentCopy, contentDescription = "Копировать", modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}
