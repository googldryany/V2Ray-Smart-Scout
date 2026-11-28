package com.scout.v2ray

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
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
                    onStartBackgroundScan = { speed ->
                        val intent = Intent(this, ScoutForegroundService::class.java).apply {
                            action = ScoutForegroundService.ACTION_START
                            putExtra(ScoutForegroundService.EXTRA_SPEED, speed)
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            startForegroundService(intent)
                        } else {
                            startService(intent)
                        }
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
    onStartBackgroundScan: (Float) -> Unit,
    onKillApp: () -> Unit
) {
    val buckets by engine.buckets.collectAsState()
    val statusText by engine.statusText.collectAsState()
    val isScanning by engine.isScanning.collectAsState()
    val logs by NetworkResolver.logs.collectAsState()

    var targetSpeed by remember { mutableFloatStateOf(95f) }
    var showLogs by remember { mutableStateOf(true) }

    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("V2Ray Smart Scout", fontWeight = FontWeight.Bold, fontSize = 18.sp)
                        Text(statusText, fontSize = 12.sp, color = Color(0xFF90CAF9))
                    }
                },
                actions = {
                    IconButton(onClick = { showLogs = !showLogs }) {
                        Icon(
                            Icons.Default.Terminal,
                            contentDescription = "Логи",
                            tint = if (showLogs) Color(0xFF81C784) else Color.Gray
                        )
                    }
                    IconButton(onClick = onKillApp) {
                        Icon(
                            Icons.Default.PowerSettingsNew,
                            contentDescription = "Закрыть полностью",
                            tint = Color(0xFFEF5350)
                        )
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .padding(horizontal = 12.dp)
        ) {
            Card(
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF1E222A)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "Порог скорости канала: ${targetSpeed.toInt()} Мбит/с",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Spacer(modifier = Modifier.weight(1f))
                        Text(
                            text = if (targetSpeed >= 90f) "Wi-Fi 100M" else "4G / Резерв",
                            fontSize = 11.sp,
                            color = Color(0xFF81C784)
                        )
                    }
                    Slider(
                        value = targetSpeed,
                        onValueChange = { targetSpeed = it },
                        valueRange = 20f..110f
                    )
                    Button(
                        onClick = {
                            NetworkResolver.clearLogs()
                            NetworkResolver.log("Запуск фоновой разведки (порог ${targetSpeed.toInt()} Мбит/с)...")
                            onStartBackgroundScan(targetSpeed)
                        },
                        enabled = !isScanning,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Icon(Icons.Default.Radar, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(if (isScanning) "Работает в фоне (можно свернуть)..." else "Найти живые серверы")
                    }
                }
            }

            if (isScanning) {
                Spacer(modifier = Modifier.height(6.dp))
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            AnimatedVisibility(visible = showLogs) {
                Card(
                    shape = RoundedCornerShape(10.dp),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF0D1117)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp)
                ) {
                    Column(modifier = Modifier.padding(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = "Полный журнал (${logs.size} строк)",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color(0xFF58A6FF)
                            )
                            Spacer(modifier = Modifier.weight(1f))
                            Text(
                                text = "Копировать весь лог",
                                fontSize = 11.sp,
                                color = Color(0xFF81C784),
                                modifier = Modifier.clickable {
                                    val fullText = NetworkResolver.getFullLogText()
                                    clipboard.setText(AnnotatedString(fullText))
                                    Toast.makeText(context, "Скопировано ${logs.size} строк лога", Toast.LENGTH_SHORT).show()
                                }
                            )
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                        val logScroll = rememberScrollState()
                        LaunchedEffect(logs.size) {
                            logScroll.scrollTo(logScroll.maxValue)
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(110.dp)
                                .verticalScroll(logScroll)
                        ) {
                            Text(
                                text = if (logs.isEmpty()) "Нажмите «Найти живые серверы» для старта..." else logs.takeLast(80).joinToString("\n"),
                                fontSize = 10.sp,
                                lineHeight = 13.sp,
                                fontFamily = FontFamily.Monospace,
                                color = Color(0xFFC9D1D9)
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(bottom = 24.dp)
            ) {
                items(buckets, key = { it.countryCode }) { bucket ->
                    CountryAccordionCard(
                        bucket = bucket,
                        onCopySingle = { node ->
                            clipboard.setText(AnnotatedString(node.rawUri))
                            Toast.makeText(context, "Скопирован ${node.protocol} (${node.pingMs} мс)", Toast.LENGTH_SHORT).show()
                        },
                        onCopyCountryAll = { list ->
                            val bundle = list.joinToString("\n") { it.rawUri }
                            clipboard.setText(AnnotatedString(bundle))
                            Toast.makeText(context, "Скопировано ${list.size} серверов (${bucket.countryName})", Toast.LENGTH_SHORT).show()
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
    onCopyCountryAll: (List<VpnNode>) -> Unit
) {
    var expanded by remember { mutableStateOf(bucket.health == RegionHealth.FALLBACK) }

    val indicatorColor = when (bucket.health) {
        RegionHealth.EXCELLENT -> Color(0xFF4CAF50)
        RegionHealth.MODERATE -> Color(0xFFFFB300)
        RegionHealth.DEGRADED -> Color(0xFFE53935)
        RegionHealth.FALLBACK -> Color(0xFF29B6F6)
    }

    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF1A1D24))
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(indicatorColor.copy(alpha = 0.14f))
                    .clickable { expanded = !expanded }
                    .padding(14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(12.dp)
                        .clip(CircleShape)
                        .background(indicatorColor)
                )
                Spacer(modifier = Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "${bucket.flag} ${bucket.countryName}",
                        fontWeight = FontWeight.Bold,
                        fontSize = 15.sp
                    )
                    Text(
                        text = "До ${bucket.maxSpeedMbps.toInt()} Мбит/с • Мин. пинг ${bucket.minPing} мс",
                        fontSize = 11.sp,
                        color = Color.LightGray
                    )
                }
                Surface(
                    color = indicatorColor.copy(alpha = 0.25f),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text(
                        text = "${bucket.nodes.size} шт.",
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = indicatorColor
                    )
                }
                Spacer(modifier = Modifier.width(6.dp))
                Icon(
                    imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = null
                )
            }

            AnimatedVisibility(visible = expanded) {
                Column(modifier = Modifier.padding(10.dp)) {
                    OutlinedButton(
                        onClick = { onCopyCountryAll(bucket.nodes) },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Копировать все (${bucket.nodes.size}) для v2ray", fontSize = 12.sp)
                    }

                    Spacer(modifier = Modifier.height(6.dp))

                    bucket.nodes.forEach { node ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp)
                                .background(Color(0xFF232730), RoundedCornerShape(8.dp))
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "${node.protocol} • ${node.host}",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1
                                )
                                Text(
                                    text = "⚡ ~${node.estimatedMbps.toInt()} Мбит/с  |  ⏱ ${node.pingMs} мс  |  SNI: ${node.sni}",
                                    fontSize = 11.sp,
                                    color = Color(0xFF81C784),
                                    maxLines = 1
                                )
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
