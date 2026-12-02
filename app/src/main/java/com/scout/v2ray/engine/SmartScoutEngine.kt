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
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class SmartScoutEngine(private val context: Context) {
    private val prefs = context.getSharedPreferences("scout_modular_v8", Context.MODE_PRIVATE)
    private val internalScriptFile = File(context.filesDir, "scout_script.js")
    private val offlineCacheFile = File(context.filesDir, "offline_candidates_cache.txt")

    private val _buckets = MutableStateFlow<List<CountryBucket>>(emptyList())
    val buckets: StateFlow<List<CountryBucket>> = _buckets

    private val _statusText = MutableStateFlow("Готов (Раздельный поиск + Стоп)")
    val statusText: StateFlow<String> = _statusText

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning

    private var activeScanJob: Job? = null

    val defaultScriptTemplate = """
var CONFIG = {
    workers: 40,
    maxPerFile: 8000,
    maxQueue: 35000,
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
    queries: [
        "white+cidr+ru", "white+sni+ru", "vless+white+list+russia", "vless+ru+relay",
        "vless+yandex+reality", "vless+vk+cloud", "vless+timeweb", "vless+selectel",
        "vless+ddos-guard", "v2ray+bypass+russia", "vless+reality+sub+2026", "hysteria2+russia+whitelist"
    ],
    repos: [
        "igareck/vpn-configs-for-russia", "whoahaow/rjsxrd", "Andrejewild/bypass-whitelist",
        "RKPchannel/RKP_bypass_configs", "indelingDanil/MyAppVPN-sub", "happ-tmn/happ-tmn-sub",
        "aviamastersgh/vpn-free-russia", "Romaxa55/MegaV_Public", "Stintik-123/StintikVPN",
        "BROadmin/BROray", "0xRadikal/Free-v2ray-Configs", "peasoft/NoMoreWalls",
        "Leon406/SubCrawler", "NiREvil/vless", "Kwinshadow/TelegramV2rayCollector",
        "ZywChannel/free", "mfuu/v2ray", "Edsel-Rahimi/Ariston", "cbusifabcap/daily_free_vpn"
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
    fun stopScan() {
        activeScanJob?.cancel()
        activeScanJob = null
        _isScanning.value = false
        val bsTotal = _buckets.value.firstOrNull { it.countryCode == "BS_REAL" }?.nodes?.size ?: 0
        val allTotal = _buckets.value.sumOf { it.nodes.size }
        _statusText.value = "⏹ Остановлено! Сохранено: БС $bsTotal | Всего $allTotal"
        NetworkResolver.log("⏹ Поиск остановлен пользователем. Найденные серверы сохранены на экране.")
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
        } catch (_: Throwable) {
            "RU"
        }
    }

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

    private data class RuntimeConfig(
        val workers: Int, val maxPerFile: Int, val maxQueue: Int,
        val whitePrefixes: List<String>, val whiteIsps: List<String>, val blockedCountries: Set<String>,
        val repos: List<String>, val streams: List<String>, val searchUrls: List<String>
    )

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

    private suspend fun loadRuntimeFromScript(scriptCode: String, regionCode: String): RuntimeConfig {
        val cfgJson = callJsFunction(scriptCode, "getScoutConfig()")
        val urlsJson = callJsFunction(scriptCode, "buildSearchUrls()")
        return try {
            val obj = JSONObject(cfgJson)
            fun readArr(o: JSONObject?, key: String): List<String> {
                val arr = o?.optJSONArray(key) ?: return emptyList()
                return (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
            }
            val prefMap = obj.optJSONObject("whitePrefixesByCountry")
            val ispMap = obj.optJSONObject("whiteIspsByCountry")

            val searchList = try {
                val arr = JSONArray(urlsJson)
                (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
            } catch (_: Exception) { emptyList() }

            RuntimeConfig(
                obj.optInt("workers", 40).coerceIn(8, 120),
                obj.optInt("maxPerFile", 8000).coerceIn(50, 20000),
                obj.optInt("maxQueue", 35000).coerceIn(500, 60000),
                readArr(prefMap, regionCode),
                readArr(ispMap, regionCode),
                readArr(obj, "blockedExitCountries").map { it.uppercase() }.toSet(),
                readArr(obj, "repos"),
                readArr(obj, "streams"),
                searchList
            )
        } catch (_: Exception) {
            RuntimeConfig(40, 8000, 35000, emptyList(), emptyList(), setOf("CN", "IR", "KP", "TM", "BY"), emptyList(), emptyList(), emptyList())
        }
    }

    private fun detectBlackoutMode(): Boolean {
        val directCheck = NetworkResolver.fetchText("https://" + listOf("github", "com").joinToString(".") + "/robots.txt", silent = true, timeoutMs = 2800)
        return directCheck == null
    }

    private fun evaluateNodeRules(
        input: SpeedAndTunnelTester.NodeDecisionInput,
        cfg: RuntimeConfig,
        currentRegion: String,
        bsOnlyMode: Boolean
    ): SpeedAndTunnelTester.NodeDecisionOutput {
        val code = input.countryCode.uppercase()
        if (cfg.blockedCountries.contains(code)) {
            return SpeedAndTunnelTester.NodeDecisionOutput(false, false, false, true)
        }

        val isp = input.isp.lowercase()
        val ip = input.resolvedIp

        val isWhitePrefix = cfg.whitePrefixes.any { ip.startsWith(it) }
        val isWhiteIsp = cfg.whiteIsps.any { isp.contains(it) }
        val isRealBsBreakthrough = isWhitePrefix || isWhiteIsp || input.isBlackoutMode

        // Если включен режим «ТОЛЬКО БС-ПРОБИВ» — отсекаем любой узел, не являющийся белым облаком!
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
                _buckets.value = emptyList()

                val regionCode = detectCurrentRegionCode()
                val modeTitle = if (bsOnlyMode) "ТОЛЬКО БС-ПРОБИВ" else "ОБЩИЙ ПОИСК (МИР + БС)"
                _statusText.value = "[$regionCode] $modeTitle: проверка сети..."

                val isBlackout = detectBlackoutMode()
                if (isBlackout) {
                    NetworkResolver.log("⚠️ РЕГИОН [$regionCode]: ГЛУШИЛКА МОБ. СЕТИ! Режим: $modeTitle")
                } else {
                    NetworkResolver.log("✅ РЕГИОН [$regionCode]: Штатная сеть. Режим: $modeTitle")
                }

                val cfg = loadRuntimeFromScript(getScriptText(), regionCode)
                val testQueue = Channel<SpeedAndTunnelTester.RawNodeCandidate>(capacity = cfg.maxQueue)
                val seenNodes = ConcurrentHashMap.newKeySet<String>()
                val foundNodes = ConcurrentHashMap<String, VpnNode>()
                val visitedUrls = ConcurrentHashMap.newKeySet<String>()
                val newCacheUris = ConcurrentHashMap.newKeySet<String>()
                val queuedCounter = AtomicInteger(0)
                val filesProcessed = AtomicInteger(0)
                val linkRegex = Regex("""(vless|hysteria2|hy2|trojan)://[^\s"'<>]+""")

                fun enqueueRawLine(line: String, saveToCache: Boolean): Boolean {
                    var addedAny = false
                    for (m in linkRegex.findAll(line)) {
                        val cleanUri = m.value.replace("&amp;", "&").trim()
                        val parsed = SpeedAndTunnelTester.parseAndFilterProtocol(cleanUri)
                        if (parsed != null && seenNodes.add("${parsed.host}:${parsed.port}")) {
                            if (saveToCache && newCacheUris.size < 8000) newCacheUris.add(cleanUri)
                            if (testQueue.trySend(parsed).isSuccess) {
                                queuedCounter.incrementAndGet()
                                addedAny = true
                            }
                        }
                    }
                    return addedAny
                }

                fun streamFile(url: String, label: String = "", limit: Int = cfg.maxPerFile) {
                    if (!visitedUrls.add(url)) return
                    var added = 0
                    val ok = NetworkResolver.streamLinesWithMirrors(url, isBlackoutMode = isBlackout) { line ->
                        if (added >= limit || queuedCounter.get() >= cfg.maxQueue) return@streamLinesWithMirrors
                        if (enqueueRawLine(line, saveToCache = true)) added++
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
                                if (!isActive) break
                                val node = SpeedAndTunnelTester.testNodePerformance(cand, targetSpeedMbps, isBlackout) {
                                    evaluateNodeRules(it, cfg, regionCode, bsOnlyMode)
                                }
                                if (node != null) {
                                    foundNodes["${node.host}:${node.port}"] = node
                                    updateBucketsLive(foundNodes.values.toList(), isBlackout = isBlackout)
                                    val bsCount = foundNodes.values.count { it.isBypassBs }
                                    _statusText.value = if (bsOnlyMode) {
                                        "🛡️ БС-поиск: найдено $bsCount живых БС-мостов..."
                                    } else {
                                        "🌍 Поиск: БС $bsCount | Всего живых ${foundNodes.size}..."
                                    }
                                }
                            }
                        }
                    }.joinAll()
                }

                val scoutJob = launch {
                    if (offlineCacheFile.exists()) {
                        try {
                            val cachedLines = offlineCacheFile.readLines()
                            var fromCache = 0
                            for (cLine in cachedLines) {
                                if (queuedCounter.get() >= cfg.maxQueue) break
                                if (enqueueRawLine(cLine, saveToCache = false)) fromCache++
                            }
                            if (fromCache > 0) NetworkResolver.log("[ОФЛАЙН-КЭШ] Поднято $fromCache узлов из локальной памяти")
                        } catch (_: Throwable) {}
                    }

                    val repos = ConcurrentHashMap.newKeySet<String>().apply { addAll(cfg.repos) }
                    coroutineScope {
                        val sJob = async { cfg.streams.map { u -> async { streamFile(u) } }.awaitAll() }
                        val qJob = async {
                            cfg.searchUrls.map { u ->
                                async {
                                    val targetUrl = if (isBlackout && !u.contains("yandex")) {
                                        "https://yandex.ru" + URLEncoder.encode(u, "UTF-8")
                                    } else u
                                    NetworkResolver.fetchText(targetUrl, timeoutMs = 5500)?.let { body ->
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
                        repos.take(55).map { repo ->
                            async {
                                val rawUrl = "$ghRaw/$repo/main/README.md"
                                val yandexReadme = "https://yandex.ru" + URLEncoder.encode(rawUrl, "UTF-8")
                                val readme = if (isBlackout) {
                                    NetworkResolver.fetchText("$ghCdn/$repo@main/README.md", timeoutMs = 4500)
                                        ?: NetworkResolver.fetchText(yandexReadme, timeoutMs = 5500)
                                } else {
                                    NetworkResolver.fetchText("$ghCdn/$repo@main/README.md", timeoutMs = 4500)
                                        ?: NetworkResolver.fetchText("$ghCdn/$repo@master/README.md", timeoutMs = 4500)
                                        ?: NetworkResolver.fetchText(rawUrl, timeoutMs = 4500)
                                }
                                readme?.let { txt -> extractSubscriptionFileUrls(txt).take(10).map { sub -> async { streamFile(sub) } }.awaitAll() }
                            }
                        }.awaitAll()
                    }
                    testQueue.close()
                }

                scoutJob.join()
                testersJob.join()

                if (newCacheUris.size >= 50) {
                    try {
                        offlineCacheFile.writeText(newCacheUris.joinToString("\n"))
                    } catch (_: Throwable) {}
                }

                updateBucketsLive(foundNodes.values.toList(), isBlackout = isBlackout)
                val bsTotal = foundNodes.values.count { it.isBypassBs }
                _statusText.value = if (foundNodes.isEmpty()) {
                    "[$regionCode] Потоков: ${filesProcessed.get()}. Живых туннелей не найдено."
                } else {
                    "[$regionCode] Готово! БС-пробив: $bsTotal | Обычных: ${foundNodes.size - bsTotal}"
                }
            } finally {
                _isScanning.value = false
            }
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

    private fun updateBucketsLive(nodes: List<VpnNode>, isBlackout: Boolean) {
        val result = mutableListOf<CountryBucket>()

        val bsNodes = nodes.filter { it.isBypassBs }
            .sortedWith(compareBy({ it.isFallbackOnly }, { it.pingMs }, { -it.priorityScore }))
        if (bsNodes.isNotEmpty()) {
            val title = if (isBlackout) {
                "БС-ПРОБИВ (Проверено вживую через глушилку!)"
            } else {
                "БС-ПРОБИВ (Белые облака / Готовы к глушилкам)"
            }
            result.add(
                CountryBucket(
                    countryCode = "BS_REAL",
                    countryName = title,
                    flag = "🛡️",
                    nodes = bsNodes,
                    health = RegionHealth.WHITE_LIST_BS,
                    minPing = bsNodes.minOf { it.pingMs },
                    maxSpeedMbps = bsNodes.maxOf { it.estimatedMbps },
                    avgLoadPercent = bsNodes.map { it.loadPercent }.average().toInt()
                )
            )
        }

        val fastNormalNodes = nodes.filter { !it.isBypassBs && !it.isFallbackOnly }
        val countryBuckets = fastNormalNodes.groupBy { it.countryCode }.mapNotNull { (code, list) ->
            val f = list.firstOrNull() ?: return@mapNotNull null
            val s = list.sortedWith(compareBy({ it.pingMs }, { -it.priorityScore }))
            val minP = s.minOf { it.pingMs }
            val avgL = s.map { it.loadPercent }.average().toInt()
            val h = when {
                s.size >= 3 && minP < 115L && avgL <= 45 -> RegionHealth.EXCELLENT
                else -> RegionHealth.MODERATE
            }
            CountryBucket(code, f.countryName, f.flag, s, h, minP, s.maxOf { it.estimatedMbps }, avgL)
        }.sortedWith(compareBy({ it.health.ordinal }, { it.minPing }))
        result.addAll(countryBuckets)

        val slowReserveNodes = nodes.filter { !it.isBypassBs && it.isFallbackOnly }
            .sortedBy { it.pingMs }
        if (slowReserveNodes.isNotEmpty()) {
            result.add(
                CountryBucket(
                    countryCode = "SLOW_RESERVE",
                    countryName = "Перегруженные / Медленные (В запас на будущее)",
                    flag = "🔴",
                    nodes = slowReserveNodes,
                    health = RegionHealth.DEGRADED,
                    minPing = slowReserveNodes.minOf { it.pingMs },
                    maxSpeedMbps = slowReserveNodes.maxOf { it.estimatedMbps },
                    avgLoadPercent = slowReserveNodes.map { it.loadPercent }.average().toInt()
                )
            )
        }

        _buckets.value = result
    }
}
