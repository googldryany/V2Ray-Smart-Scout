package com.scout.v2ray.engine

import android.content.Context
import android.net.Uri
import android.telephony.TelephonyManager
import android.webkit.WebView
import com.scout.v2ray.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class SmartScoutEngine(private val context: Context) {
    private val prefs = context.getSharedPreferences("scout_crawler_v10", Context.MODE_PRIVATE)
    private val internalScriptFile = File(context.filesDir, "scout_script.js")
    private val offlineCacheFile = File(context.filesDir, "offline_candidates_cache.txt")

    private val _buckets = MutableStateFlow<List<CountryBucket>>(emptyList())
    val buckets: StateFlow<List<CountryBucket>> = _buckets

    private val _statusText = MutableStateFlow("Готов (Рекурсивный краулер + Анти-фриз)")
    val statusText: StateFlow<String> = _statusText

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning

    private var activeScanJob: Job? = null
    private val fullFoundStorage = ConcurrentHashMap<String, VpnNode>()

    val defaultScriptTemplate = """
var CONFIG = {
    workers: 45,
    maxCrawlDepth: 2,
    maxReposToScan: 90,
    maxFilesPerRepo: 35,
    maxQueue: 60000,
    whitePrefixesByCountry: {
        "RU": [
            "188.225.", "5.35.", "85.193.", "176.57.", "91.210.", "72.56.", "147.45.", "109.73.", "94.241.", "82.146.", "212.233.",
            "51.250.", "84.201.", "158.160.", "130.193.", "62.84.", "213.180.", "77.88.", "5.255.", "93.158.", "178.154.",
            "95.163.", "213.219.", "89.208.", "185.169.", "185.86.", "90.156.", "128.140.", "195.211.", "185.16.", "79.137.",
            "188.93.", "92.53.", "185.104.", "178.208.", "81.177.", "45.133.", "87.228.", "176.114.", "37.48.", "217.26.", "84.38.",
            "185.178.", "91.215.", "95.129.", "185.215.", "193.32.", "77.220.", "186.2.",
            "37.230.", "185.157.", "85.208.", "168.113.", "176.123.", "94.139.", "46.17.", "194.87.", "195.133.", "185.22.", "45.141.", "91.107."
        ]
    },
    whiteIspsByCountry: {
        "RU": ["timeweb", "vk", "mail.ru", "yandex", "selectel", "ddos-guard", "cloud technologies", "cloud.ru", "edgecenter", "qrator", "miran", "beget", "firstvds", "reg.ru", "g-core", "rostelecom", "mts", "megafon", "beeline"]
    },
    blockedExitCountries: ["CN", "IR", "KP", "TM", "BY"],
    seedUrls: [
        "https://github.com",
        "https://github.com",
        "https://github.com",
        "https://github.com",
        "https://github.com",
        "https://github.com",
        "https://github.com",
        "https://github.com",
        "https://gitlab.com",
        "https://gitlab.com",
        "https://github.com",
        "https://t.me", "https://t.me", "https://t.me", "https://t.me"
    ],
    seedRepos: [
        "igareck/vpn-configs-for-russia", "whoahaow/rjsxrd", "Andrejewild/bypass-whitelist",
        "RKPchannel/RKP_bypass_configs", "indelingDanil/MyAppVPN-sub", "happ-tmn/happ-tmn-sub",
        "aviamastersgh/vpn-free-russia", "Romaxa55/MegaV_Public", "Stintik-123/StintikVPN",
        "BROadmin/BROray", "0xRadikal/Free-v2ray-Configs", "peasoft/NoMoreWalls",
        "Leon406/SubCrawler", "NiREvil/vless", "Kwinshadow/TelegramV2rayCollector",
        "ZywChannel/free", "mfuu/v2ray", "barry-far/V2ray-Configs", "Epodonios/v2ray-configs",
        "yebekhe/TelegramV2rayCollector", "soroushmirzaei/telegram-configs-collector",
        "Surfboardv2ray/TGParse", "MrMohebi/xray-proxy-grabber-telegram", "mahdibland/V2RayAggregator"
    ]
};
function getScoutConfig() { return JSON.stringify(CONFIG); }
    """.trimIndent()
    fun getAllNodesForBucket(countryCode: String): List<VpnNode> {
        val all = fullFoundStorage.values.toList()
        return when (countryCode) {
            "BS_REAL" -> all.filter { it.isBypassBs }.sortedWith(compareBy({ it.isFallbackOnly }, { it.pingMs }))
            "SLOW_RESERVE" -> all.filter { !it.isBypassBs && it.isFallbackOnly }.sortedBy { it.pingMs }
            else -> all.filter { !it.isBypassBs && !it.isFallbackOnly && it.countryCode == countryCode }.sortedBy { it.pingMs }
        }
    }

    fun stopScan() {
        activeScanJob?.cancel()
        activeScanJob = null
        _isScanning.value = false
        val bsTotal = fullFoundStorage.values.count { it.isBypassBs }
        val allTotal = fullFoundStorage.size
        _statusText.value = "⏹ Остановлено! Сохранено: БС $bsTotal | Всего $allTotal"
        NetworkResolver.log("⏹ Поиск остановлен. Все $allTotal серверов готовы к копированию.")
    }

    fun detectCurrentRegionCode(): String {
        return try {
            val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
            val netIso = tm?.networkCountryIso?.uppercase(Locale.ROOT)?.trim()
            val simIso = tm?.simCountryIso?.uppercase(Locale.ROOT)?.trim()
            when {
                !netIso.isNullOrBlank() && netIso.length == 2 -> netIso
                !simIso.isNullOrBlank() && simIso.length == 2 -> simIso
                else -> "RU"
            }
        } catch (_: Throwable) { "RU" }
    }

    fun getActiveScriptName(): String =
        prefs.getString("script_label", "Встроенный краулер (scout_script.js)") ?: "Встроенный краулер"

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
    private data class CrawlerConfig(
        val workers: Int, val maxCrawlDepth: Int, val maxReposToScan: Int, val maxFilesPerRepo: Int, val maxQueue: Int,
        val whitePrefixes: List<String>, val whiteIsps: List<String>, val blockedCountries: Set<String>,
        val seedUrls: List<String>, val seedRepos: List<String>
    )

    private suspend fun callJsConfig(scriptCode: String): String = withContext(Dispatchers.Main) {
        val deferred = CompletableDeferred<String>()
        try {
            val webView = WebView(context)
            webView.settings.javaScriptEnabled = true
            webView.evaluateJavascript("$scriptCode\n;getScoutConfig();") { res -> deferred.complete(res ?: "{}"); webView.destroy() }
        } catch (_: Throwable) { deferred.complete("{}") }
        val raw = withTimeoutOrNull(3500L) { deferred.await() } ?: "{}"
        if (raw.startsWith("\"") && raw.endsWith("\"")) try { JSONObject("{\"v\":$raw}").getString("v") } catch (_: Exception) { raw } else raw
    }

    private suspend fun loadRuntimeConfig(scriptCode: String, regionCode: String): CrawlerConfig {
        val cfgJson = callJsConfig(scriptCode)
        return try {
            val obj = JSONObject(cfgJson)
            fun readArr(o: JSONObject?, key: String): List<String> {
                val arr = o?.optJSONArray(key) ?: return emptyList()
                return (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
            }
            val prefMap = obj.optJSONObject("whitePrefixesByCountry")
            val ispMap = obj.optJSONObject("whiteIspsByCountry")
            CrawlerConfig(
                obj.optInt("workers", 45).coerceIn(10, 120),
                obj.optInt("maxCrawlDepth", 2).coerceIn(1, 3),
                obj.optInt("maxReposToScan", 90).coerceIn(10, 300),
                obj.optInt("maxFilesPerRepo", 35).coerceIn(5, 150),
                obj.optInt("maxQueue", 60000).coerceIn(1000, 150000),
                readArr(prefMap, regionCode),
                readArr(ispMap, regionCode),
                readArr(obj, "blockedExitCountries").map { it.uppercase() }.toSet(),
                readArr(obj, "seedUrls"),
                readArr(obj, "seedRepos")
            )
        } catch (_: Exception) {
            CrawlerConfig(45, 2, 90, 35, 60000, emptyList(), emptyList(), setOf("CN", "IR", "KP", "TM", "BY"), emptyList(), emptyList())
        }
    }

    private fun detectBlackoutMode(): Boolean {
        val directCheck = NetworkResolver.fetchText("https://" + listOf("github", "com").joinToString(".") + "/robots.txt", silent = true, timeoutMs = 2800)
        return directCheck == null
    }

    private fun evaluateNodeRules(
        input: SpeedAndTunnelTester.NodeDecisionInput,
        cfg: CrawlerConfig,
        currentRegion: String,
        bsOnlyMode: Boolean
    ): SpeedAndTunnelTester.NodeDecisionOutput {
        val code = input.countryCode.uppercase()
        if (cfg.blockedCountries.contains(code)) {
            return SpeedAndTunnelTester.NodeDecisionOutput(false, false, false, true)
        }
        val isp = input.isp.lowercase()
        val ip = input.resolvedIp
        val sni = input.sni.lowercase()
        val uri = input.rawUri.lowercase()

        val isWhitePrefix = cfg.whitePrefixes.any { ip.startsWith(it) }
        val isWhiteIsp = cfg.whiteIsps.any { isp.contains(it) }
        val hasBsKeyword = listOf("yandex", "vk.com", "mail.ru", "gosuslugi", "sber", "ozon", "wildberries", "whitelist", "white", "bypass", "relay", "bridge", "бс", "обход", "rus", "russia", "msk", "spb").any { sni.contains(it) || uri.contains(it) }
        val isRealBsBreakthrough = isWhitePrefix || isWhiteIsp || hasBsKeyword || input.isBlackoutMode

        if (bsOnlyMode && !isRealBsBreakthrough) {
            return SpeedAndTunnelTester.NodeDecisionOutput(false, false, false, true)
        }
        if (code == currentRegion && !isRealBsBreakthrough) {
            return SpeedAndTunnelTester.NodeDecisionOutput(false, false, false, true)
        }
        val isAi = listOf("hetzner", "ovh", "digitalocean", "leaseweb", "aeza", "vultr", "linode", "akamai", "scaleway", "contabo", "ionos", "oracle", "amazon", "google", "cloudflare").any { isp.contains(it) } || input.protocol.contains("REALITY") || isRealBsBreakthrough
        val isFast = (input.estimatedMbps >= (input.targetMinSpeedMbps * 0.55f) && input.pingMs <= 280L) || input.pingMs <= 180L || isRealBsBreakthrough
        return SpeedAndTunnelTester.NodeDecisionOutput(true, isRealBsBreakthrough, isAi, !isFast)
    }
    fun startScan(targetSpeedMbps: Float, scope: CoroutineScope, bsOnlyMode: Boolean = false) {
        if (_isScanning.value) return
        activeScanJob = scope.launch(Dispatchers.IO) {
            try {
                _isScanning.value = true
                fullFoundStorage.clear()
                _buckets.value = emptyList()

                val regionCode = detectCurrentRegionCode()
                val modeTitle = if (bsOnlyMode) "ТОЛЬКО БС-ПРОБИВ" else "ГЛУБОКИЙ ПОИСК (МИР + БС)"
                _statusText.value = "[$regionCode] $modeTitle: запуск краулера..."

                val isBlackout = detectBlackoutMode()
                NetworkResolver.log(if (isBlackout) "⚠️ ГЛУШИЛКА МОБ. СЕТИ! Включен пробив через Яндекс-шлюз + кэш" else "✅ Штатная сеть. Запуск глубокого обхода ресурсов")

                val cfg = loadRuntimeConfig(getScriptText(), regionCode)
                val testQueue = Channel<SpeedAndTunnelTester.RawNodeCandidate>(capacity = cfg.maxQueue)
                val seenNodes = ConcurrentHashMap.newKeySet<String>()
                val visitedUrls = ConcurrentHashMap.newKeySet<String>()
                val discoveredRepos = ConcurrentHashMap.newKeySet<String>().apply { addAll(cfg.seedRepos) }
                val newCacheUris = ConcurrentHashMap.newKeySet<String>()
                val queuedCounter = AtomicInteger(0)
                val linkRegex = Regex("""(vless|hysteria2|hy2|trojan)://[^\s"'<>]+""")

                fun enqueueRawLine(line: String, saveToCache: Boolean): Boolean {
                    var addedAny = false
                    for (m in linkRegex.findAll(line)) {
                        val cleanUri = m.value.replace("&amp;", "&").trim()
                        val parsed = SpeedAndTunnelTester.parseAndFilterProtocol(cleanUri)
                        if (parsed != null && seenNodes.add("${parsed.host}:${parsed.port}")) {
                            if (saveToCache && newCacheUris.size < 15000) newCacheUris.add(cleanUri)
                            if (testQueue.trySend(parsed).isSuccess) {
                                queuedCounter.incrementAndGet()
                                addedAny = true
                            }
                        }
                    }
                    return addedAny
                }

                val uiUpdaterJob = launch {
                    while (isActive) {
                        delay(1500L)
                        if (fullFoundStorage.isNotEmpty()) {
                            updateBucketsSnapshot(fullFoundStorage.values.toList(), isBlackout)
                            val bsCount = fullFoundStorage.values.count { it.isBypassBs }
                            _statusText.value = if (bsOnlyMode) "🛡️ БС-краулер: $bsCount БС (в очереди ${queuedCounter.get()})..." else "🌍 Краулер: БС $bsCount | Всего ${fullFoundStorage.size}..."
                        }
                    }
                }

                val testersJob = launch {
                    List(cfg.workers) {
                        launch {
                            for (cand in testQueue) {
                                if (!isActive) break
                                val node = SpeedAndTunnelTester.testNodePerformance(cand, targetSpeedMbps, isBlackout) {
                                    evaluateNodeRules(it, cfg, regionCode, bsOnlyMode)
                                }
                                if (node != null) fullFoundStorage["${node.host}:${node.port}"] = node
                            }
                        }
                    }.joinAll()
                }

                suspend fun crawlResourceRecursive(url: String, depth: Int) {
                    if (depth > cfg.maxCrawlDepth || queuedCounter.get() >= cfg.maxQueue) return
                    if (!visitedUrls.add(url)) return

                    var nodesFoundInDoc = 0
                    val nestedLinks = linkedSetOf<String>()

                    val ok = NetworkResolver.streamLinesWithMirrors(url, isBlackoutMode = isBlackout) { line ->
                        if (queuedCounter.get() >= cfg.maxQueue) return@streamLinesWithMirrors
                        if (enqueueRawLine(line, saveToCache = true)) nodesFoundInDoc++
                        if (depth < cfg.maxCrawlDepth) {
                            extractNestedUrls(line).forEach { nestedLinks.add(it) }
                            extractRepoNamesFromHtml(line).forEach { discoveredRepos.add(it) }
                        }
                    }

                    if (ok) {
                        if (nodesFoundInDoc > 0) NetworkResolver.log("[Глуб.$depth] +$nodesFoundInDoc нод: ${url.substringAfter("://").take(38)}")
                        if (nestedLinks.isNotEmpty() && depth < cfg.maxCrawlDepth) {
                            coroutineScope {
                                nestedLinks.take(20).map { nextUrl -> async { crawlResourceRecursive(nextUrl, depth + 1) } }.awaitAll()
                            }
                        }
                    }
                }

                val scoutJob = launch {
                    if (offlineCacheFile.exists()) {
                        try {
                            var fromCache = 0
                            for (cLine in offlineCacheFile.readLines()) {
                                if (queuedCounter.get() >= cfg.maxQueue) break
                                if (enqueueRawLine(cLine, saveToCache = false)) fromCache++
                            }
                            if (fromCache > 0) NetworkResolver.log("[ОФЛАЙН-КЭШ] Поднято $fromCache узлов")
                        } catch (_: Throwable) {}
                    }

                    coroutineScope {
                        cfg.seedUrls.map { seed ->
                            async {
                                val target = if (isBlackout && !seed.contains("yandex")) "https://yandex.ru" + URLEncoder.encode(seed, "UTF-8") else seed
                                crawlResourceRecursive(target, 0)
                            }
                        }.awaitAll()
                    }

                    NetworkResolver.log("Краулер нашел ${discoveredRepos.size} репозиториев. Обходим дерево всех файлов...")

                    val ghApi = "https://" + listOf("api", "github", "com").joinToString(".")
                    val ghCdn = "https://" + listOf("gcore", "jsdelivr", "net").joinToString(".") + "/gh"
                    coroutineScope {
                        discoveredRepos.take(cfg.maxReposToScan).map { repo ->
                            async {
                                val treeUrls = fetchAllRepoFileUrls(ghApi, ghCdn, repo, cfg.maxFilesPerRepo)
                                treeUrls.map { fileUrl -> async { crawlResourceRecursive(fileUrl, 1) } }.awaitAll()
                            }
                        }.awaitAll()
                    }
                    testQueue.close()
                }

                scoutJob.join()
                testersJob.join()
                uiUpdaterJob.cancel()

                if (newCacheUris.size >= 100) {
                    try { offlineCacheFile.writeText(newCacheUris.joinToString("\n")) } catch (_: Throwable) {}
                }

                updateBucketsSnapshot(fullFoundStorage.values.toList(), isBlackout)
                val bsTotal = fullFoundStorage.values.count { it.isBypassBs }
                _statusText.value = "[$regionCode] Готово! БС: $bsTotal | Всего: ${fullFoundStorage.size}"
            } finally {
                _isScanning.value = false
            }
        }
    }
    private fun fetchAllRepoFileUrls(ghApi: String, ghCdn: String, repo: String, maxFiles: Int): List<String> {
        val result = linkedSetOf<String>()
        result.add("$ghCdn/$repo@main/README.md")
        try {
            val treeJson = NetworkResolver.fetchText("$ghApi/repos/$repo/git/trees/main?recursive=1", silent = true, timeoutMs = 4000)
                ?: NetworkResolver.fetchText("$ghApi/repos/$repo/git/trees/master?recursive=1", silent = true, timeoutMs = 4000)
            if (treeJson != null) {
                val treeArr = JSONObject(treeJson).optJSONArray("tree")
                val branch = if (treeJson.contains("\"main\"")) "main" else "master"
                if (treeArr != null) {
                    for (i in 0 until treeArr.length()) {
                        if (result.size >= maxFiles) break
                        val item = treeArr.optJSONObject(i) ?: continue
                        if (item.optString("type") == "blob") {
                            val path = item.optString("path")
                            val lower = path.lowercase()
                            val isDataFile = lower.endsWith(".txt") || lower.endsWith(".json") || lower.endsWith(".yaml") ||
                                    lower.endsWith(".yml") || lower.endsWith(".conf") || lower.endsWith(".list") || !path.contains(".")
                            if (isDataFile && !lower.contains("license") && !lower.contains("gitignore")) {
                                result.add("$ghCdn/$repo@$branch/$path")
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {}
        return result.toList()
    }

    private fun extractNestedUrls(text: String): List<String> =
        Regex("""https?://[^\s"'<>()\[\]]+""").findAll(text).map { it.value.trimEnd('.', ',', ';') }.filter { url ->
            val l = url.lowercase()
            (l.contains("githubusercontent") || l.contains("jsdelivr") || l.contains("gitlab") ||
                    l.contains("gist") || l.contains("workers.dev") || l.contains("pages.dev") ||
                    l.contains("t.me/s/") || l.contains("rentry") || l.contains("pastebin") || l.contains("codeberg")) &&
                    !l.endsWith(".png") && !l.endsWith(".jpg") && !l.endsWith(".svg") && !l.endsWith(".apk") && !l.endsWith(".zip")
        }.distinct().toList()

    private fun extractRepoNamesFromHtml(html: String): List<String> {
        val blacklist = setOf("features", "topics", "trending", "collections", "events", "sponsors", "login", "signup", "search", "settings", "about", "pricing", "orgs", "apps")
        return Regex("""href="/([a-zA-Z0-9_.-]+/[a-zA-Z0-9_.-]+)"""")
            .findAll(html).mapNotNull { it.groupValues.drop(1).firstOrNull() }
            .filter { !blacklist.contains(it.substringBefore("/").lowercase()) && !it.contains(".") }.distinct().toList()
    }

    private fun updateBucketsSnapshot(nodes: List<VpnNode>, isBlackout: Boolean) {
        val result = mutableListOf<CountryBucket>()

        val allBs = nodes.filter { it.isBypassBs }
            .sortedWith(compareBy({ it.isFallbackOnly }, { it.pingMs }, { -it.priorityScore }))
        if (allBs.isNotEmpty()) {
            val title = if (isBlackout) "БС-ПРОБИВ (Проверено через глушилку • всего ${allBs.size})" else "БС-ПРОБИВ (Белые облака + SNI • всего ${allBs.size})"
            result.add(
                CountryBucket(
                    countryCode = "BS_REAL",
                    countryName = title,
                    flag = "🛡️",
                    nodes = allBs.take(250),
                    health = RegionHealth.WHITE_LIST_BS,
                    minPing = allBs.minOf { it.pingMs },
                    maxSpeedMbps = allBs.maxOf { it.estimatedMbps },
                    avgLoadPercent = allBs.map { it.loadPercent }.average().toInt()
                )
            )
        }

        val fastNormal = nodes.filter { !it.isBypassBs && !it.isFallbackOnly }
        val countryBuckets = fastNormal.groupBy { it.countryCode }.mapNotNull { (code, list) ->
            val f = list.firstOrNull() ?: return@mapNotNull null
            val s = list.sortedWith(compareBy({ it.pingMs }, { -it.priorityScore }))
            val minP = s.minOf { it.pingMs }
            val avgL = s.map { it.loadPercent }.average().toInt()
            val h = when {
                s.size >= 3 && minP < 115L && avgL <= 45 -> RegionHealth.EXCELLENT
                else -> RegionHealth.MODERATE
            }
            CountryBucket(code, "${f.countryName} (всего ${s.size})", f.flag, s.take(250), h, minP, s.maxOf { it.estimatedMbps }, avgL)
        }.sortedWith(compareBy({ it.health.ordinal }, { it.minPing }))
        result.addAll(countryBuckets)

        val slowReserve = nodes.filter { !it.isBypassBs && it.isFallbackOnly }.sortedBy { it.pingMs }
        if (slowReserve.isNotEmpty()) {
            result.add(
                CountryBucket(
                    countryCode = "SLOW_RESERVE",
                    countryName = "Перегруженные / Медленные (всего ${slowReserve.size})",
                    flag = "🔴",
                    nodes = slowReserve.take(250),
                    health = RegionHealth.DEGRADED,
                    minPing = slowReserve.minOf { it.pingMs },
                    maxSpeedMbps = slowReserve.maxOf { it.estimatedMbps },
                    avgLoadPercent = slowReserve.map { it.loadPercent }.average().toInt()
                )
            )
        }

        _buckets.value = result
    }
}
