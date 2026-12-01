package com.scout.v2ray.engine

import android.content.Context
import android.net.Uri
import android.webkit.WebView
import com.scout.v2ray.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class SmartScoutEngine(private val context: Context) {
    private val prefs = context.getSharedPreferences("scout_modular_v3", Context.MODE_PRIVATE)
    private val internalScriptFile = File(context.filesDir, "scout_script.js")

    private val _buckets = MutableStateFlow<List<CountryBucket>>(emptyList())
    val buckets: StateFlow<List<CountryBucket>> = _buckets

    private val _statusText = MutableStateFlow("Готов (Внешний модуль scout_script.js)")
    val statusText: StateFlow<String> = _statusText

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning

    val defaultScriptTemplate = """
var CONFIG = {
    workers: 32,
    maxPerFile: 200,
    maxQueue: 5000,
    queries: ["vless+reality+sub", "hysteria2+subscription", "v2ray+bypass+russia", "vless+workers+sub", "vless+yandex+reality"],
    repos: [
        "whoahaow/rjsxrd", "barry-far/V2ray-Configs", "Epodonios/v2ray-configs",
        "yebekhe/TelegramV2rayCollector", "soroushmirzaei/telegram-configs-collector",
        "peasoft/NoMoreWalls", "mfuu/v2ray", "Leon406/SubCrawler", "NiREvil/vless",
        "Kwinshadow/TelegramV2rayCollector", "vpei/Free-Node-Merge", "ZywChannel/free",
        "Andrejewild/bypass-whitelist", "RKPchannel/RKP_bypass_configs"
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
        "https://jsdelivr.net",
        "https://jsdelivr.net",
        "https://jsdelivr.net",
        "https://jsdelivr.net",
        "https://jsdelivr.net"
    ]
};
function getScoutConfig() { return JSON.stringify(CONFIG); }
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
                prefs.edit().putString("external_script_uri", uri.toString()).putString("script_label", uri.lastPathSegment ?: "script.js").apply()
                true
            } else false
        } catch (_: Throwable) { false }
    }

    fun exportScriptToUri(uri: Uri): Boolean {
        return try {
            context.contentResolver.openOutputStream(uri)?.bufferedWriter()?.use { it.write(getScriptText()) }
            true
        } catch (_: Throwable) { false }
    }

    private data class RuntimeConfig(val workers: Int, val maxPerFile: Int, val maxQueue: Int, val repos: List<String>, val streams: List<String>, val searchUrls: List<String>)

    private suspend fun callJsFunction(scriptCode: String, jsCall: String): String = withContext(Dispatchers.Main) {
        val deferred = CompletableDeferred<String>()
        try {
            val webView = WebView(context)
            webView.settings.javaScriptEnabled = true
            webView.evaluateJavascript("$scriptCode\n;$jsCall;") { res -> deferred.complete(res ?: "{}"); webView.destroy() }
        } catch (_: Throwable) { deferred.complete("{}") }
        val raw = withTimeoutOrNull(3500L) { deferred.await() } ?: "{}"
        if (raw.startsWith("\"") && raw.endsWith("\"")) try { JSONObject("{\"v\":$raw}").getString("v") } catch (_: Exception) { raw } else raw
    }

    private suspend fun loadRuntimeFromScript(scriptCode: String): RuntimeConfig {
        val cfgJson = callJsFunction(scriptCode, "getScoutConfig()")
        val urlsJson = callJsFunction(scriptCode, "buildSearchUrls()")
        return try {
            val obj = JSONObject(cfgJson)
            fun readArr(key: String): List<String> {
                val arr = obj.optJSONArray(key) ?: return emptyList()
                return (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
            }
            val searchList = try {
                val arr = JSONArray(urlsJson)
                (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
            } catch (_: Exception) { emptyList() }
            RuntimeConfig(
                obj.optInt("workers", 32).coerceIn(8, 120),
                obj.optInt("maxPerFile", 200).coerceIn(20, 2000),
                obj.optInt("maxQueue", 5000).coerceIn(500, 25000),
                readArr("repos"), readArr("streams"), searchList
            )
        } catch (_: Exception) { RuntimeConfig(32, 200, 5000, emptyList(), emptyList(), emptyList()) }
    }

    private fun evaluateNodeRules(input: SpeedAndTunnelTester.NodeDecisionInput): SpeedAndTunnelTester.NodeDecisionOutput {
        val code = input.countryCode.uppercase()
        if (code in setOf("CN", "IR", "KP", "TM", "BY")) return SpeedAndTunnelTester.NodeDecisionOutput(false, false, false, true)
        val sni = input.sni.lowercase()
        val isp = input.isp.lowercase()
        val uri = input.rawUri.lowercase()
        val isRuCloud = listOf("yandex", "vk", "mail.ru", "selectel", "timeweb", "edgecenter", "cloud.ru", "miran", "aeza").any { isp.contains(it) }
        val hasBsTag = uri.contains("relay") || uri.contains("bridge") || uri.contains("бс") || uri.contains("обход")

        if (code == "RU") {
            return if (isRuCloud || hasBsTag) SpeedAndTunnelTester.NodeDecisionOutput(true, true, true, false)
            else SpeedAndTunnelTester.NodeDecisionOutput(false, false, false, true)
        }

        val hasWhiteSni = listOf("yandex", "vk.com", "mail.ru", "dzen.ru", "sber", "gosuslugi", "ozon", "wildberries", "mts", "megafon", "beeline", "tele2", "rt.ru").any { sni.contains(it) }
        val isCdn = input.transport in setOf("ws", "grpc", "xhttp")
        val isBs = hasWhiteSni || isCdn || hasBsTag
        val isAi = listOf("hetzner", "ovh", "digitalocean", "leaseweb", "aeza", "vultr", "linode", "akamai", "scaleway", "contabo", "ionos", "oracle", "amazon", "google", "cloudflare").any { isp.contains(it) } || input.protocol.contains("REALITY")
        val isFast = (input.estimatedMbps >= (input.targetMinSpeedMbps * 0.55f) && input.pingMs <= 280L) || input.pingMs <= 180L
        return SpeedAndTunnelTester.NodeDecisionOutput(true, isBs, isAi, !isFast)
    }
    fun startScan(targetSpeedMbps: Float, scope: CoroutineScope) {
        if (_isScanning.value) return
        scope.launch(Dispatchers.IO) {
            _isScanning.value = true
            _buckets.value = emptyList()
            _statusText.value = "Загрузка правил из внешнего модуля..."

            val cfg = loadRuntimeFromScript(getScriptText())
            NetworkResolver.log("Модуль [${getActiveScriptName()}]: ${cfg.streams.size} потоков, ${cfg.repos.size} репо (${cfg.workers} воркеров)")

            val testQueue = Channel<SpeedAndTunnelTester.RawNodeCandidate>(capacity = cfg.maxQueue)
            val seenNodes = ConcurrentHashMap.newKeySet<String>()
            val foundNodes = ConcurrentHashMap<String, VpnNode>()
            val visitedUrls = ConcurrentHashMap.newKeySet<String>()
            val queuedCounter = AtomicInteger(0)
            val filesProcessed = AtomicInteger(0)
            val linkRegex = Regex("""(vless|hysteria2|hy2|trojan)://[^\s"'<>]+""")

            fun streamFile(url: String, label: String = "", limit: Int = cfg.maxPerFile) {
                if (!visitedUrls.add(url)) return
                var added = 0
                val ok = NetworkResolver.streamLinesWithMirrors(url) { line ->
                    if (added >= limit || queuedCounter.get() >= cfg.maxQueue) return@streamLinesWithMirrors
                    for (m in linkRegex.findAll(line)) {
                        if (added >= limit) break
                        val parsed = SpeedAndTunnelTester.parseAndFilterProtocol(m.value.replace("&amp;", "&").trim())
                        if (parsed != null && seenNodes.add("${parsed.host}:${parsed.port}")) {
                            if (testQueue.trySend(parsed).isSuccess) { queuedCounter.incrementAndGet(); added++ }
                        }
                    }
                }
                if (ok) {
                    filesProcessed.incrementAndGet()
                    if (added > 0) NetworkResolver.log("${if (label.isNotBlank()) "[$label] " else ""}+$added нод: ${url.substringAfter("://").take(35)}")
                }
            }

            val testersJob = launch {
                List(cfg.workers) {
                    launch {
                        for (cand in testQueue) {
                            val node = SpeedAndTunnelTester.testNodePerformance(cand, targetSpeedMbps, isBlackoutMode = false) { evaluateNodeRules(it) }
                            if (node != null) {
                                foundNodes["${node.host}:${node.port}"] = node
                                updateBucketsLive(foundNodes.values.toList(), isFinal = false)
                                _statusText.value = "Найдено ${foundNodes.size} живых (потоков: ${filesProcessed.get()})..."
                            }
                        }
                    }
                }.joinAll()
            }

            val scoutJob = launch {
                val repos = ConcurrentHashMap.newKeySet<String>().apply { addAll(cfg.repos) }
                coroutineScope {
                    val sJob = async { cfg.streams.map { u -> async { streamFile(u) } }.awaitAll() }
                    val qJob = async {
                        cfg.searchUrls.map { u ->
                            async {
                                NetworkResolver.fetchText(u)?.let { body ->
                                    extractRepoNamesFromHtml(body).take(12).forEach { repos.add(it) }
                                    extractSubscriptionFileUrls(body).take(10).forEach { streamFile(it, "Search") }
                                }
                            }
                        }.awaitAll()
                    }
                    awaitAll(sJob, qJob)
                }
                val ghCdn = "https://" + listOf("gcore", "jsdelivr", "net").joinToString(".") + "/gh"
                val ghRaw = "https://" + listOf("raw", "githubusercontent", "com").joinToString(".")
                coroutineScope {
                    repos.take(45).map { repo ->
                        async {
                            val readme = NetworkResolver.fetchText("$ghCdn/$repo@main/README.md") ?: NetworkResolver.fetchText("$ghCdn/$repo@master/README.md") ?: NetworkResolver.fetchText("$ghRaw/$repo/main/README.md")
                            readme?.let { txt -> extractSubscriptionFileUrls(txt).take(10).map { sub -> async { streamFile(sub) } }.awaitAll() }
                        }
                    }.awaitAll()
                }
                testQueue.close()
            }

            scoutJob.join()
            testersJob.join()
            updateBucketsLive(foundNodes.values.toList(), isFinal = true)
            _statusText.value = if (foundNodes.isEmpty()) "Потоков: ${filesProcessed.get()}. Живых туннелей нет." else "Готово! Найдено ${foundNodes.size} живых серверов."
            _isScanning.value = false
        }
    }

    private fun extractSubscriptionFileUrls(text: String): List<String> =
        Regex("""https?://[^\s"'<>()\[\]]+""").findAll(text).map { it.value.trimEnd('.', ',', ';') }.filter { url ->
            val l = url.lowercase()
            (l.contains("githubusercontent") || l.contains("jsdelivr") || l.contains("gitlab") || l.contains("gist") || l.contains("workers.dev") || l.contains("pages.dev")) &&
                    (l.endsWith(".txt") || l.contains("sub") || l.contains("reality") || l.contains("hysteria") || l.contains("vless") || l.contains("bypass") || l.contains("white") || l.contains("raw")) &&
                    !l.endsWith(".png") && !l.endsWith(".jpg") && !l.endsWith(".svg") && !l.endsWith(".md")
        }.distinct().toList()

    private fun extractRepoNamesFromHtml(html: String): List<String> {
        val blacklist = setOf("features", "topics", "trending", "collections", "events", "sponsors", "login", "signup", "search", "settings", "about", "pricing", "orgs", "apps")
        return Regex("""href="/([a-zA-Z0-9_.-]+/[a-zA-Z0-9_.-]+)"""")
            .findAll(html).mapNotNull { it.groupValues.drop(1).firstOrNull() }
            .filter { !blacklist.contains(it.substringBefore("/").lowercase()) && !it.contains(".") }.distinct().toList()
    }

    private fun updateBucketsLive(nodes: List<VpnNode>, isFinal: Boolean) {
        val result = mutableListOf<CountryBucket>()
        val bsNodes = nodes.filter { it.isBypassBs }.sortedWith(compareBy({ it.countryCode != "RU" }, { it.countryName }, { -it.priorityScore }))
        if (bsNodes.isNotEmpty()) {
            result.add(CountryBucket("BS_ALL", "Режим БС (Пробив глушилок / RU-Облако)", "🛡️", bsNodes.take(50), RegionHealth.WHITE_LIST_BS, bsNodes.minOf { it.pingMs }, bsNodes.maxOf { it.estimatedMbps }, bsNodes.map { it.loadPercent }.average().toInt()))
        }
        val normalNodes = nodes.filter { !it.isBypassBs && !it.isFallbackOnly }
        val countryBuckets = normalNodes.groupBy { it.countryCode }.mapNotNull { (code, list) ->
            val f = list.firstOrNull() ?: return@mapNotNull null
            val s = list.sortedByDescending { it.priorityScore }
            val minP = s.minOf { it.pingMs }
            val avgL = s.map { it.loadPercent }.average().toInt()
            val h = when { s.size >= 3 && minP < 115L && avgL <= 45 -> RegionHealth.EXCELLENT; s.size >= 1 && minP < 175L -> RegionHealth.MODERATE; else -> RegionHealth.DEGRADED }
            CountryBucket(code, f.countryName, f.flag, s, h, minP, s.maxOf { it.estimatedMbps }, avgL)
        }.sortedWith(compareBy({ it.health.ordinal }, { it.minPing }))
        result.addAll(countryBuckets)

        val fallback = nodes.filter { it.isFallbackOnly }
        if (countryBuckets.isEmpty() || (isFinal && normalNodes.size < 3)) {
            val pool = (normalNodes + fallback).distinctBy { it.host + it.port }.sortedBy { it.pingMs }.take(30)
            if (pool.isNotEmpty()) result.add(CountryBucket("SOS", "Резерв связи", "🆘", pool, RegionHealth.FALLBACK, pool.minOf { it.pingMs }, pool.maxOf { it.estimatedMbps }, pool.map { it.loadPercent }.average().toInt()))
        }
        _buckets.value = result
    }
}
