package com.scout.v2ray.engine

import android.content.Context
import android.net.Uri
import android.webkit.WebView
import com.scout.v2ray.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class SmartScoutEngine(private val context: Context) {
    private val prefs = context.getSharedPreferences("scout_modular_v3", Context.MODE_PRIVATE)
    private val internalScriptFile = File(context.filesDir, "scout_script.js")
    private val offlinePoolFile = File(context.filesDir, "offline_pool.txt")

    private val _buckets = MutableStateFlow<List<CountryBucket>>(emptyList())
    val buckets: StateFlow<List<CountryBucket>> = _buckets

    private val _statusText = MutableStateFlow("Готов (БС-пробив + Кэш глушилок)")
    val statusText: StateFlow<String> = _statusText

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning

    val defaultScriptTemplate = """
var CONFIG = {
    workers: 36,
    maxPerFile: 250,
    maxQueue: 8000,
    queries: [
        "vless+reality+sub",
        "v2ray+bypass+russia",
        "vless+yandex+reality",
        "hysteria2+subscription",
        "v2ray+configs+russia",
        "vless+whitelist+cdn"
    ],
    repos: [
        "whoahaow/rjsxrd",
        "igareck/vpn-configs-for-russia",
        "Andrejewild/bypass-whitelist",
        "RKPchannel/RKP_bypass_configs",
        "happ-tmn/happ-tmn-subscription",
        "indelingDanil/MyAppVPN-sub",
        "aviamastersgh/vpn-free-russia",
        "cbusifabcap/daily_free_vpn",
        "barry-far/V2ray-Configs",
        "yebekhe/TelegramV2rayCollector",
        "soroushmirzaei/telegram-configs-collector",
        "peasoft/NoMoreWalls",
        "Leon406/SubCrawler",
        "NiREvil/vless",
        "Kwinshadow/TelegramV2rayCollector"
    ],
    streams: [
        "https://jsdelivr.net",
        "https://jsdelivr.net",
        "https://jsdelivr.net",
        "https://jsdelivr.net",
        "https://jsdelivr.net",
        "https://jsdelivr.net",
        "https://jsdelivr.net",
        "https://jsdelivr.net",
        "https://jsdelivr.net",
        "https://jsdelivr.net",
        "https://jsdelivr.net",
        "https://jsdelivr.net",
        "https://jsdelivr.net",
        "https://jsdelivr.net"
    ]
};

function getScoutConfig() {
    return JSON.stringify(CONFIG);
}

function buildSearchUrls() {
    var urls = [
        "https://gitlab.com",
        "https://github.com",
        "https://github.com"
    ];
    for (var i = 0; i < CONFIG.queries.length; i++) {
        urls.push("https://github.com" + CONFIG.queries[i] + "&type=repositories&s=updated&o=desc");
    }
    return JSON.stringify(urls);
}
    """.trimIndent()
    fun getActiveScriptName(): String =
        prefs.getString("script_label", "Встроенный модуль (scout_script.js)") ?: "Встроенный модуль"

    fun getScriptText(): String {
        val uriStr = prefs.getString("external_script_uri", null)
        if (!uriStr.isNullOrBlank()) {
            try {
                val txt = context.contentResolver.openInputStream(Uri.parse(uriStr))?.bufferedReader()?.use { it.readText() }
                if (!txt.isNullOrBlank()) return txt
            } catch (_: Throwable) {}
        }
        return if (internalScriptFile.exists()) internalScriptFile.readText() else defaultScriptTemplate
    }

    fun saveScriptText(code: String) {
        prefs.edit().remove("external_script_uri").putString("script_label", "Локальный редактор").apply()
        internalScriptFile.writeText(code)
    }

    fun bindExternalScriptUri(uri: Uri): Boolean {
        return try {
            val txt = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            if (!txt.isNullOrBlank()) {
                internalScriptFile.writeText(txt)
                val name = uri.lastPathSegment ?: "external_script.js"
                prefs.edit().putString("external_script_uri", uri.toString()).putString("script_label", name).apply()
                true
            } else false
        } catch (_: Throwable) {
            false
        }
    }

    fun exportScriptToUri(uri: Uri): Boolean {
        return try {
            context.contentResolver.openOutputStream(uri)?.bufferedWriter()?.use {
                it.write(getScriptText())
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    private data class RuntimeConfig(
        val workers: Int,
        val maxPerFile: Int,
        val maxQueue: Int,
        val repos: List<String>,
        val streams: List<String>,
        val searchUrls: List<String>
    )

    private suspend fun callJsFunction(scriptCode: String, jsCall: String): String = withContext(Dispatchers.Main) {
        val deferred = CompletableDeferred<String>()
        try {
            val webView = WebView(context)
            webView.settings.javaScriptEnabled = true
            webView.evaluateJavascript("$scriptCode\n;$jsCall;") { result ->
                deferred.complete(result ?: "{}")
                webView.destroy()
            }
        } catch (_: Throwable) {
            deferred.complete("{}")
        }
        val raw = withTimeoutOrNull(3000L) { deferred.await() } ?: "{}"
        if (raw.startsWith("\"") && raw.endsWith("\"")) {
            try { JSONObject("{\"v\":$raw}").getString("v") } catch (_: Exception) { raw }
        } else raw
    }

    private suspend fun loadRuntimeFromScript(scriptCode: String): RuntimeConfig {
        val cfgJson = callJsFunction(scriptCode, "getScoutConfig()")
        val urlsJson = callJsFunction(scriptCode, "buildSearchUrls()")

        return try {
            val obj = JSONObject(cfgJson)
            val workers = obj.optInt("workers", 36).coerceIn(8, 120)
            val maxPerFile = obj.optInt("maxPerFile", 250).coerceIn(20, 2000)
            val maxQueue = obj.optInt("maxQueue", 8000).coerceIn(500, 25000)

            fun readArr(o: JSONObject, key: String): List<String> {
                val arr = o.optJSONArray(key) ?: return emptyList()
                return (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
            }

            val searchList = try {
                val arr = org.json.JSONArray(urlsJson)
                (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
            } catch (_: Exception) { emptyList() }

            RuntimeConfig(workers, maxPerFile, maxQueue, readArr(obj, "repos"), readArr(obj, "streams"), searchList)
        } catch (_: Exception) {
            RuntimeConfig(36, 250, 8000, emptyList(), emptyList(), emptyList())
        }
    }

    private val ghRaw = "https://" + listOf("raw", "githubusercontent", "com").joinToString(".")
    private val ghCdn = "https://" + listOf("gcore", "jsdelivr", "net").joinToString(".") + "/gh"
    private val linkRegex = Regex("""(vless|hysteria2|hy2|trojan)://[^\s"'<>]+""")

    private fun evaluateNodeRule(input: SpeedAndTunnelTester.NodeDecisionInput): SpeedAndTunnelTester.NodeDecisionOutput {
        val code = input.countryCode.uppercase()
        if (code in setOf("CN", "IR", "KP", "TM", "BY")) {
            return SpeedAndTunnelTester.NodeDecisionOutput(false, false, false, true)
        }
        val sni = input.sni.lowercase()
        val isp = input.isp.lowercase()
        val uri = input.rawUri.lowercase()

        // Признаки настоящего пробивного БС-моста (РосТуннель, RU-облако, белые SNI)
        val isRuRelayTag = uri.contains("ростуннель") || uri.contains("rjsxrd") || uri.contains("relay") ||
                uri.contains("bridge") || uri.contains("бс") || uri.contains("обход") || uri.contains("mobile") || uri.contains("white")
        val isRuCloud = listOf("yandex", "vk", "mail.ru", "selectel", "timeweb", "edgecenter", "cloud.ru", "miran", "aeza").any { isp.contains(it) }
        val hasWhiteSni = listOf("yandex", "vk.com", "mail.ru", "dzen.ru", "sber", "gosuslugi", "ozon", "wildberries", "mts", "megafon", "beeline", "tele2", "rt.ru").any { sni.contains(it) }

        if (code == "RU") {
            return if (isRuCloud || isRuRelayTag) {
                SpeedAndTunnelTester.NodeDecisionOutput(true, isBypassBs = true, isAiReady = true, isFallbackOnly = false)
            } else {
                SpeedAndTunnelTester.NodeDecisionOutput(false, false, false, true)
            }
        }

        // Если идет режим глушилок — любой откликнувшийся сервер считается пробивным БС-мостом!
        val isTrueBs = input.isBlackoutMode || isRuRelayTag || (hasWhiteSni && input.protocol.contains("REALITY"))
        val isAi = listOf("hetzner", "ovh", "digitalocean", "leaseweb", "aeza", "vultr", "linode", "akamai", "scaleway", "contabo", "ionos", "oracle", "amazon", "google", "cloudflare").any { isp.contains(it) } || input.protocol.contains("REALITY")
        val isFast = (input.estimatedMbps >= (input.targetMinSpeedMbps * 0.55f) && input.pingMs <= 280L) || input.pingMs <= 180L
        return SpeedAndTunnelTester.NodeDecisionOutput(true, isTrueBs, isAi, !isFast)
    }
    private fun extractSubscriptionFileUrls(text: String): List<String> {
        val urlRegex = Regex("""https?://[^\s"'<>()\[\]]+""")
        return urlRegex.findAll(text)
            .map { it.value.trimEnd('.', ',', ';') }
            .filter { url ->
                val lower = url.lowercase()
                val isUsefulHost = lower.contains("githubusercontent") || lower.contains("jsdelivr") ||
                        lower.contains("gitlab") || lower.contains("gist") || lower.contains("workers.dev") ||
                        lower.contains("pages.dev") || lower.contains("codeberg") || lower.contains("rentry") || lower.contains("pastebin")
                val isSubFile = lower.endsWith(".txt") || lower.contains("sub") || lower.contains("reality") ||
                        lower.contains("hysteria") || lower.contains("vless") || lower.contains("bypass") ||
                        lower.contains("white") || lower.contains("base64") || lower.contains("merge") || lower.contains("raw")
                val notImageOrDoc = !lower.endsWith(".png") && !lower.endsWith(".jpg") &&
                        !lower.endsWith(".svg") && !lower.endsWith(".md") && !lower.endsWith(".apk")
                isUsefulHost && isSubFile && notImageOrDoc
            }
            .distinct()
            .toList()
    }

    private fun extractRepoNamesFromHtml(html: String): List<String> {
        val regex = Regex("""href="/([a-zA-Z0-9_.-]+/[a-zA-Z0-9_.-]+)"""")
        val blacklist = setOf("features", "topics", "trending", "collections", "events", "sponsors", "login", "signup", "search", "settings", "about", "pricing", "orgs", "apps")
        return regex.findAll(html)
            .mapNotNull { it.groupValues.drop(1).firstOrNull() }
            .filter { path ->
                val owner = path.substringBefore("/").lowercase()
                !blacklist.contains(owner) && !path.contains(".")
            }
            .distinct()
            .toList()
    }

    private fun updateBucketsLive(nodes: List<VpnNode>, isFinal: Boolean) {
        val resultBuckets = mutableListOf<CountryBucket>()

        val allBsNodes = nodes.filter { it.isBypassBs }
            .sortedWith(compareBy({ it.countryCode != "RU" }, { it.countryName }, { -it.priorityScore }))

        if (allBsNodes.isNotEmpty()) {
            resultBuckets.add(
                CountryBucket(
                    countryCode = "BS_ALL",
                    countryName = "Режим БС (Пробив глушилок / RU-Облако)",
                    flag = "🛡️",
                    nodes = allBsNodes.take(50),
                    health = RegionHealth.WHITE_LIST_BS,
                    minPing = allBsNodes.minOf { it.pingMs },
                    maxSpeedMbps = allBsNodes.maxOf { it.estimatedMbps },
                    avgLoadPercent = allBsNodes.map { it.loadPercent }.average().toInt()
                )
            )
        }

        val normalNodes = nodes.filter { !it.isBypassBs && !it.isFallbackOnly }
        val countryBuckets = normalNodes.groupBy { it.countryCode }.mapNotNull { (code, list) ->
            val first = list.firstOrNull() ?: return@mapNotNull null
            val sorted = list.sortedByDescending { it.priorityScore }
            val minPing = sorted.minOf { it.pingMs }
            val maxSpeed = sorted.maxOf { it.estimatedMbps }
            val avgLoad = sorted.map { it.loadPercent }.average().toInt()

            val health = when {
                sorted.size >= 3 && minPing < 115L && avgLoad <= 45 -> RegionHealth.EXCELLENT
                sorted.size >= 1 && minPing < 175L -> RegionHealth.MODERATE
                else -> RegionHealth.DEGRADED
            }

            CountryBucket(
                countryCode = code,
                countryName = first.countryName,
                flag = first.flag,
                nodes = sorted,
                health = health,
                minPing = minPing,
                maxSpeedMbps = maxSpeed,
                avgLoadPercent = avgLoad
            )
        }.sortedWith(compareBy({ it.health.ordinal }, { it.minPing }))

        resultBuckets.addAll(countryBuckets)

        val fallbackNodes = nodes.filter { it.isFallbackOnly }
        if (countryBuckets.isEmpty() || (isFinal && normalNodes.size < 3)) {
            val emergencyPool = (normalNodes + fallbackNodes)
                .distinctBy { it.host + it.port }
                .sortedBy { it.pingMs }
                .take(30)

            if (emergencyPool.isNotEmpty()) {
                resultBuckets.add(
                    CountryBucket(
                        countryCode = "SOS",
                        countryName = "Резерв связи (Последняя инстанция)",
                        flag = "🆘",
                        nodes = emergencyPool,
                        health = RegionHealth.FALLBACK,
                        minPing = emergencyPool.minOf { it.pingMs },
                        maxSpeedMbps = emergencyPool.maxOf { it.estimatedMbps },
                        avgLoadPercent = emergencyPool.map { it.loadPercent }.average().toInt()
                    )
                )
            }
        }

        _buckets.value = resultBuckets
    }
}
