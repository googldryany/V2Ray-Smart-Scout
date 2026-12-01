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
    private val prefs = context.getSharedPreferences("scout_modular_v2", Context.MODE_PRIVATE)
    private val internalScriptFile = File(context.filesDir, "scout_script.js")

    private val _buckets = MutableStateFlow<List<CountryBucket>>(emptyList())
    val buckets: StateFlow<List<CountryBucket>> = _buckets

    private val _statusText = MutableStateFlow("Готов (Внешний модуль scout_script.js)")
    val statusText: StateFlow<String> = _statusText

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning

    val defaultScriptTemplate = """
// =========================================================================
// ВНЕШНИЙ МОДУЛЬ ПОИСКА И ФИЛЬТРАЦИИ (scout_script.js)
// Редактируйте источники, методы поиска и правила отбора без пересборки APK!
// =========================================================================

var CONFIG = {
    workers: 32,
    maxPerFile: 200,
    maxQueue: 5000,
    queries: [
        "vless+reality+sub",
        "hysteria2+subscription",
        "v2ray+bypass+russia",
        "vless+workers+sub",
        "vless+yandex+reality",
        "v2ray+free+nodes+2026"
    ],
    repos: [
        "whoahaow/rjsxrd",
        "barry-far/V2ray-Configs",
        "Epodonios/v2ray-configs",
        "yebekhe/TelegramV2rayCollector",
        "soroushmirzaei/telegram-configs-collector",
        "peasoft/NoMoreWalls",
        "mfuu/v2ray",
        "Leon406/SubCrawler",
        "NiREvil/vless",
        "Kwinshadow/TelegramV2rayCollector",
        "vpei/Free-Node-Merge",
        "ZywChannel/free",
        "Andrejewild/bypass-whitelist",
        "RKPchannel/RKP_bypass_configs"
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
    ],
    // Белые SNI и облака РФ для пробития региональных БС-глушилок
    whiteSni: ["yandex", "vk.com", "mail.ru", "dzen.ru", "sber", "gosuslugi", "ozon", "wildberries", "mts", "megafon", "beeline", "tele2", "rt.ru"],
    ruClouds: ["yandex", "vk", "mail.ru", "selectel", "timeweb", "edgecenter", "cloud.ru", "miran", "aeza", "beget", "reg.ru"],
    aiClouds: ["hetzner", "ovh", "digitalocean", "leaseweb", "aeza", "vultr", "linode", "akamai", "scaleway", "contabo", "ionos", "oracle", "amazon", "google", "cloudflare"],
    blockedCountries: ["CN", "IR", "KP", "TM", "BY"]
};

// МЕТОД 1: Передача конфигурации в ядро
function getScoutConfig() {
    return JSON.stringify(CONFIG);
}

// МЕТОД 2: Генерация поисковых URL (можно добавлять свои поисковики и зеркала)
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

// МЕТОД 3: Оценка и классификация каждого живого сервера (настраивается под любой регион!)
function evaluateNode(n) {
    var code = (n.countryCode || "").toUpperCase();
    if (CONFIG.blockedCountries.indexOf(code) !== -1) {
        return JSON.stringify({ accept: false });
    }

    var sni = (n.sni || "").toLowerCase();
    var isp = (n.isp || "").toLowerCase();
    var uri = (n.rawUri || "").toLowerCase();

    var hasWhiteSni = CONFIG.whiteSni.some(function(k) { return sni.indexOf(k) !== -1; });
    var isRuCloud = CONFIG.ruClouds.some(function(k) { return isp.indexOf(k) !== -1; });
    var isCdn = (n.transport === "ws" || n.transport === "grpc" || n.transport === "xhttp");
    var hasBsTag = uri.indexOf("relay") !== -1 || uri.indexOf("bridge") !== -1 || uri.indexOf("бс") !== -1 || uri.indexOf("обход") !== -1;

    // Если входной сервер в РФ — берем ТОЛЬКО если это облачный БС-мост (Yandex/VK/Selectel и т.д.)
    if (code === "RU") {
        if (!isRuCloud && !hasBsTag) {
            return JSON.stringify({ accept: false });
        }
        return JSON.stringify({
            accept: true,
            isBypassBs: true,
            isAiReady: true,
            isFallbackOnly: false
        });
    }

    var isBypassBs = hasWhiteSni || isCdn || hasBsTag;
    var isAiReady = CONFIG.aiClouds.some(function(k) { return isp.indexOf(k) !== -1; }) || n.protocol.indexOf("REALITY") !== -1;
    var isFast = (n.estimatedMbps >= (n.targetMinSpeedMbps * 0.55) && n.pingMs <= 280) || n.pingMs <= 180;

    return JSON.stringify({
        accept: true,
        isBypassBs: isBypassBs,
        isAiReady: isAiReady,
        isFallbackOnly: !isFast
    });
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
        val raw = withTimeoutOrNull(3500L) { deferred.await() } ?: "{}"
        if (raw.startsWith("\"") && raw.endsWith("\"")) {
            try { JSONObject("{\"v\":$raw}").getString("v") } catch (_: Exception) { raw }
        } else raw
    }

    private suspend fun loadRuntimeFromScript(scriptCode: String): RuntimeConfig {
        val cfgJson = callJsFunction(scriptCode, "getScoutConfig()")
        val urlsJson = callJsFunction(scriptCode, "buildSearchUrls()")

        return try {
            val obj = JSONObject(cfgJson)
            val workers = obj.optInt("workers", 32).coerceIn(8, 120)
            val maxPerFile = obj.optInt("maxPerFile", 200).coerceIn(20, 2000)
            val maxQueue = obj.optInt("maxQueue", 5000).coerceIn(500, 25000)

            fun readArr(o: JSONObject, key: String): List<String> {
                val arr = o.optJSONArray(key) ?: return emptyList()
                return (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
            }

            val searchList = try {
                val arr = org.json.JSONArray(urlsJson)
                (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
            } catch (_: Exception) { emptyList() }

            RuntimeConfig(workers, maxPerFile, maxQueue, readArr(obj, "repos"), readArr(obj, "streams"), searchList)
        } catch (e: Exception) {
            NetworkResolver.log("Ошибка разбора CONFIG: ${e.message}")
            RuntimeConfig(32, 200, 5000, emptyList(), emptyList(), emptyList())
        }
    }
    private val ghRaw = "https://" + listOf("raw", "githubusercontent", "com").joinToString(".")
    private val ghCdn = "https://" + listOf("gcore", "jsdelivr", "net").joinToString(".") + "/gh"
    private val linkRegex = Regex("""(vless|hysteria2|hy2|trojan)://[^\s"'<>]+""")

    private fun evaluateNodeWithFallback(input: SpeedAndTunnelTester.NodeDecisionInput): SpeedAndTunnelTester.NodeDecisionOutput {
        val code = input.countryCode.uppercase()
        if (code in setOf("CN", "IR", "KP", "TM", "BY")) {
            return SpeedAndTunnelTester.NodeDecisionOutput(false, false, false, true)
        }
        val sni = input.sni.lowercase()
        val isp = input.isp.lowercase()
        val uri = input.rawUri.lowercase()
        val isRuCloud = listOf("yandex", "vk", "mail.ru", "selectel", "timeweb", "edgecenter", "cloud.ru", "miran", "aeza").any { isp.contains(it) }
        val hasBsTag = uri.contains("relay") || uri.contains("bridge") || uri.contains("бс") || uri.contains("обход")

        if (code == "RU") {
            return if (isRuCloud || hasBsTag) {
                SpeedAndTunnelTester.NodeDecisionOutput(true, isBypassBs = true, isAiReady = true, isFallbackOnly = false)
            } else {
                SpeedAndTunnelTester.NodeDecisionOutput(false, false, false, true)
            }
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

            val scriptCode = getScriptText()
            val cfg = loadRuntimeFromScript(scriptCode)
            NetworkResolver.log("Модуль [${getActiveScriptName()}]: ${cfg.streams.size} потоков, ${cfg.repos.size} репо, ${cfg.searchUrls.size} поисковых URL (${cfg.workers} воркеров)")

            val testQueue = Channel<SpeedAndTunnelTester.RawNodeCandidate>(capacity = cfg.maxQueue)
            val seenNodes = ConcurrentHashMap.newKeySet<String>()
            val foundNodes = ConcurrentHashMap<String, VpnNode>()
            val visitedUrls = ConcurrentHashMap.newKeySet<String>()
            val queuedCounter = AtomicInteger(0)
            val filesProcessed = AtomicInteger(0)

            fun streamSubscriptionFile(url: String, label: String = "", limit: Int = cfg.maxPerFile) {
                if (!visitedUrls.add(url)) return
                var addedFromFile = 0
                val success = NetworkResolver.streamLinesWithMirrors(url) { line ->
                    if (addedFromFile >= limit || queuedCounter.get() >= cfg.maxQueue) return@streamLinesWithMirrors
                    for (match in linkRegex.findAll(line)) {
                        if (addedFromFile >= limit) break
                        val cleanUri = match.value.replace("&amp;", "&").trim()
                        val parsed = SpeedAndTunnelTester.parseAndFilterProtocol(cleanUri)
                        if (parsed != null && seenNodes.add("${parsed.host}:${parsed.port}")) {
                            if (testQueue.trySend(parsed).isSuccess) {
                                queuedCounter.incrementAndGet()
                                addedFromFile++
                            }
                        }
                    }
                }
                if (success) {
                    filesProcessed.incrementAndGet()
                    if (addedFromFile > 0) {
                        val tag = if (label.isNotBlank()) "[$label] " else ""
                        NetworkResolver.log("$tag+$addedFromFile нод: ${url.substringAfter("://").take(36)}")
                    }
                }
            }

            val testersJob = launch {
                val workersList = List(cfg.workers) {
                    launch {
                        for (candidate in testQueue) {
                            val node = SpeedAndTunnelTester.testNodePerformance(candidate, targetSpeedMbps) { input ->
                                evaluateNodeWithFallback(input)
                            }
                            if (node != null) {
                                foundNodes["${node.host}:${node.port}"] = node
                                updateBucketsLive(foundNodes.values.toList(), isFinal = false)
                                _statusText.value = "Найдено ${foundNodes.size} живых (потоков: ${filesProcessed.get()})..."
                            }
                        }
                    }
                }
                workersList.joinAll()
            }

            val scoutJob = launch {
                val discoveredRepos = ConcurrentHashMap.newKeySet<String>()
                discoveredRepos.addAll(cfg.repos)

                coroutineScope {
                    val streamsJob = async {
                        cfg.streams.map { seedUrl -> async { streamSubscriptionFile(seedUrl) } }.awaitAll()
                    }
                    val searchUrlsJob = async {
                        cfg.searchUrls.map { sUrl ->
                            async {
                                val body = NetworkResolver.fetchText(sUrl)
                                if (body != null) {
                                    extractRepoNamesFromHtml(body).take(12).forEach { discoveredRepos.add(it) }
                                    extractSubscriptionFileUrls(body).take(10).forEach { sub ->
                                        streamSubscriptionFile(sub, "Search")
                                    }
                                }
                            }
                        }.awaitAll()
                    }
                    awaitAll(streamsJob, searchUrlsJob)
                }

                NetworkResolver.log("Разведка нашла ${discoveredRepos.size} активных баз. Читаем README...")

                coroutineScope {
                    discoveredRepos.take(45).map { repo ->
                        async {
                            val readmeText = NetworkResolver.fetchText("$ghCdn/$repo@main/README.md")
                                ?: NetworkResolver.fetchText("$ghCdn/$repo@master/README.md")
                                ?: NetworkResolver.fetchText("$ghRaw/$repo/main/README.md")

                            if (readmeText != null) {
                                val extractedSubs = extractSubscriptionFileUrls(readmeText)
                                if (extractedSubs.isNotEmpty()) {
                                    extractedSubs.take(10).map { subUrl ->
                                        async { streamSubscriptionFile(subUrl) }
                                    }.awaitAll()
                                }
                            }
                        }
                    }.awaitAll()
                }
                testQueue.close()
            }

            scoutJob.join()
            testersJob.join()

            updateBucketsLive(foundNodes.values.toList(), isFinal = true)
            _statusText.value = if (foundNodes.isEmpty()) {
                "Потоков обработано: ${filesProcessed.get()}. Живых туннелей сейчас не найдено."
            } else {
                "Готово! Найдено ${foundNodes.size} живых серверов (из ${filesProcessed.get()} потоков)."
            }
            _isScanning.value = false
        }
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
                    countryName = "Режим БС (RU-Облако + CDN по странам)",
                    flag = "🛡️",
                    nodes = allBsNodes.take(40),
                    health = RegionHealth.WHITE_LIST_BS,
                    minPing = allBsNodes.minOf { it.pingMs },
                    maxSpeedMbps = allBsNodes.maxOf { it.estimatedMbps },
                    avgLoadPercent = allBsNodes.map { it.loadPercent }.average().toInt()
                )
            )

            allBsNodes.groupBy { it.countryCode }.forEach { (code, bsList) ->
                if (bsList.isNotEmpty()) {
                    val first = bsList.first()
                    val sortedBs = bsList.sortedByDescending { it.priorityScore }
                    resultBuckets.add(
                        CountryBucket(
                            countryCode = "BS_$code",
                            countryName = "БС-мост: ${first.countryName}",
                            flag = "🛡️${first.flag}",
                            nodes = sortedBs,
                            health = RegionHealth.WHITE_LIST_BS,
                            minPing = sortedBs.minOf { it.pingMs },
                            maxSpeedMbps = sortedBs.maxOf { it.estimatedMbps },
                            avgLoadPercent = sortedBs.map { it.loadPercent }.average().toInt()
                        )
                    )
                }
            }
        }

        val eliteNodes = nodes.filter { !it.isFallbackOnly }
        val countryBuckets = eliteNodes.groupBy { it.countryCode }.mapNotNull { (code, list) ->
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
        if (countryBuckets.isEmpty() || (isFinal && eliteNodes.size < 3)) {
            val emergencyPool = (eliteNodes + fallbackNodes)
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
