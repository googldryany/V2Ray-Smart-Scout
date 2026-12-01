package com.scout.v2ray.engine

import android.content.Context
import com.scout.v2ray.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class SmartScoutEngine(private val context: Context) {
    private val prefs = context.getSharedPreferences("scout_custom_sources", Context.MODE_PRIVATE)

    private val _buckets = MutableStateFlow<List<CountryBucket>>(emptyList())
    val buckets: StateFlow<List<CountryBucket>> = _buckets

    private val _statusText = MutableStateFlow("Готов к глобальному поиску")
    val statusText: StateFlow<String> = _statusText

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning

    private val ghWeb = "https://" + listOf("github", "com").joinToString(".")
    private val ghApi = "https://" + listOf("api", "github", "com").joinToString(".")
    private val ghRaw = "https://" + listOf("raw", "githubusercontent", "com").joinToString(".")
    private val ghCdn = "https://" + listOf("gcore", "jsdelivr", "net").joinToString(".") + "/gh"
    private val fastlyCdn = "https://" + listOf("fastly", "jsdelivr", "net").joinToString(".") + "/gh"
    private val gistWeb = "https://" + listOf("gist", "github", "com").joinToString(".")
    private val gitlabApi = "https://" + listOf("gitlab", "com").joinToString(".") + "/api/v4/projects"

    private val linkRegex = Regex("""(vless|hysteria2|hy2|trojan)://[^\s"'<>]+""")

    private val globalWorldStreams = listOf(
        "$ghCdn/whoahaow/rjsxrd@main/github/v2ray/url",
        "$ghCdn/whoahaow/rjsxrd@main/github/v2ray/bypass",
        "$ghCdn/barry-far/V2ray-Configs@main/Sub1.txt",
        "$ghCdn/barry-far/V2ray-Configs@main/Sub2.txt",
        "$ghCdn/barry-far/V2ray-Configs@main/Sub3.txt",
        "$ghCdn/barry-far/V2ray-Configs@main/Sub4.txt",
        "$ghCdn/barry-far/V2ray-Configs@main/Splitted-By-Protocol/vless.txt",
        "$ghCdn/barry-far/V2ray-Configs@main/Splitted-By-Protocol/hysteria2.txt",
        "$ghCdn/barry-far/V2ray-Configs@main/Splitted-By-Protocol/trojan.txt",
        "$ghCdn/Epodonios/v2ray-configs@main/Splitted-By-Protocol/vless.txt",
        "$ghCdn/Epodonios/v2ray-configs@main/Splitted-By-Protocol/trojan.txt",
        "$ghCdn/mahdibland/V2RayAggregator@master/sub/splitted/vless.txt",
        "$ghCdn/mahdibland/V2RayAggregator@master/sub/splitted/trojan.txt",
        "$ghCdn/yebekhe/TelegramV2rayCollector@main/sub/normal/reality",
        "$ghCdn/yebekhe/TelegramV2rayCollector@main/sub/normal/hysteria2",
        "$ghCdn/yebekhe/TelegramV2rayCollector@main/sub/normal/vless",
        "$ghCdn/yebekhe/TelegramV2rayCollector@main/sub/normal/trojan",
        "$ghCdn/soroushmirzaei/telegram-configs-collector@main/protocols/reality",
        "$ghCdn/soroushmirzaei/telegram-configs-collector@main/protocols/hysteria",
        "$ghCdn/soroushmirzaei/telegram-configs-collector@main/protocols/vless",
        "$ghCdn/soroushmirzaei/telegram-configs-collector@main/protocols/trojan",
        "$ghCdn/Surfboardv2ray/TGParse@main/splitted/reality",
        "$ghCdn/Surfboardv2ray/TGParse@main/splitted/hysteria2",
        "$ghCdn/Surfboardv2ray/TGParse@main/splitted/vless",
        "$ghCdn/MrMohebi/xray-proxy-grabber-telegram@master/collected-proxies/row-url/all.txt",
        "$ghCdn/ALIILAPRO/v2rayNG-Config@main/sub.txt",
        "$ghCdn/peasoft/NoMoreWalls@master/list_raw.txt",
        "$ghCdn/mfuu/v2ray@master/v2ray",
        "$ghCdn/Pawdroid/Free-servers@main/sub",
        "$ghCdn/freefq/free@master/v2",
        "$ghCdn/aiboboxx/v2rayfree@main/v2",
        "$ghCdn/ermaozi/get_subscribe@main/subscribe/v2ray.txt",
        "$ghCdn/w1770946466/Auto_proxy@main/Long_term_subscription_num",
        "$ghCdn/Leon406/SubCrawler@main/sub/share/vless",
        "$ghCdn/Leon406/SubCrawler@main/sub/share/tr",
        "$ghCdn/NiREvil/vless@main/sub/vless",
        "$ghCdn/Kwinshadow/TelegramV2rayCollector@main/sublinks/mix.txt",
        "$ghCdn/ZywChannel/free@main/sub",
        "$ghCdn/vpei/Free-Node-Merge@main/o/node.txt",
        "$ghCdn/hkaa0/permalink@main/proxy/V2ray",
        "$fastlyCdn/coldwater-10/V2Ray-Config@main/Splitted-By-Protocol/vless.txt",
        "$fastlyCdn/mahdibland/ShadowsocksAggregator@master/Eternity.txt"
    )

    fun getCustomSourcesText(): String = prefs.getString("user_urls", "") ?: ""

    fun saveCustomSourcesText(rawText: String) {
        val cleaned = rawText.lines()
            .map { it.trim() }
            .filter { it.startsWith("http://") || it.startsWith("https://") }
            .distinct()
            .joinToString("\n")
        prefs.edit().putString("user_urls", cleaned).apply()
    }

    private fun getCustomSourcesList(): List<String> =
        getCustomSourcesText().lines().filter { it.isNotBlank() }
    fun startScan(targetSpeedMbps: Float, scope: CoroutineScope) {
        if (_isScanning.value) return
        scope.launch(Dispatchers.IO) {
            _isScanning.value = true
            _buckets.value = emptyList()
            _statusText.value = "Фаза 1: Мировой прочес по всем странам (65+ баз)..."

            val testQueue = Channel<SpeedAndTunnelTester.RawNodeCandidate>(capacity = 12000)
            val seenNodes = ConcurrentHashMap.newKeySet<String>()
            val foundNodes = ConcurrentHashMap<String, VpnNode>()
            val visitedUrls = ConcurrentHashMap.newKeySet<String>()
            val queuedCounter = AtomicInteger(0)
            val filesProcessed = AtomicInteger(0)

            fun streamSubscriptionFile(url: String, label: String = "", maxPerFile: Int = 250) {
                if (!visitedUrls.add(url)) return
                var addedFromFile = 0
                val success = NetworkResolver.streamLinesWithMirrors(url) { line ->
                    if (addedFromFile >= maxPerFile || queuedCounter.get() >= 12000) return@streamLinesWithMirrors
                    for (match in linkRegex.findAll(line)) {
                        if (addedFromFile >= maxPerFile) break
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
                val workers = List(80) {
                    launch {
                        for (candidate in testQueue) {
                            val node = SpeedAndTunnelTester.testNodePerformance(candidate, targetSpeedMbps)
                            if (node != null) {
                                foundNodes["${node.host}:${node.port}"] = node
                                updateBucketsLive(foundNodes.values.toList(), isFinal = false)
                                _statusText.value = "Найдено ${foundNodes.size} живых (потоков: ${filesProcessed.get()})..."
                            }
                        }
                    }
                }
                workers.joinAll()
            }

            val scoutJob = launch {
                val customUrls = getCustomSourcesList()
                val discoveredRepos = ConcurrentHashMap.newKeySet<String>()
                discoveredRepos.addAll(
                    listOf(
                        "whoahaow/rjsxrd", "barry-far/V2ray-Configs", "Epodonios/v2ray-configs",
                        "yebekhe/TelegramV2rayCollector", "soroushmirzaei/telegram-configs-collector",
                        "aviamastersgh/vpn-free-russia", "Edsel-Rahimi/Ariston", "cbusifabcap/daily_free_vpn",
                        "peasoft/NoMoreWalls", "mfuu/v2ray", "Leon406/SubCrawler", "NiREvil/vless",
                        "Kwinshadow/TelegramV2rayCollector", "vpei/Free-Node-Merge", "ZywChannel/free"
                    )
                )

                coroutineScope {
                    val customJob = async {
                        customUrls.map { u -> async { streamSubscriptionFile(u, "СВОЙ", maxPerFile = 600) } }.awaitAll()
                    }
                    val worldJob = async {
                        globalWorldStreams.map { seedUrl -> async { streamSubscriptionFile(seedUrl, maxPerFile = 250) } }.awaitAll()
                    }
                    val ghSearchJob = async {
                        val searchTopics = listOf("vless+reality+sub", "hysteria2+subscription", "v2ray+bypass+russia", "vless+workers+sub", "v2ray+free+nodes+2026", "vless+cdn+whitelist")
                        searchTopics.map { query ->
                            async {
                                val html = NetworkResolver.fetchText("$ghWeb/search?q=$query&type=repositories&s=updated&o=desc")
                                if (html != null) {
                                    extractRepoNamesFromHtml(html).take(12).forEach { discoveredRepos.add(it) }
                                }
                            }
                        }.awaitAll()
                    }
                    val gistApiJob = async {
                        try {
                            val gistsJson = NetworkResolver.fetchText("$ghApi/gists/public?per_page=60")
                            if (gistsJson != null) {
                                val arr = JSONArray(gistsJson)
                                for (i in 0 until arr.length()) {
                                    val filesObj = arr.getJSONObject(i).optJSONObject("files") ?: continue
                                    val keys = filesObj.keys()
                                    while (keys.hasNext()) {
                                        val fObj = filesObj.optJSONObject(keys.next()) ?: continue
                                        val fname = fObj.optString("filename").lowercase()
                                        val rawUrl = fObj.optString("raw_url")
                                        if (rawUrl.isNotBlank() && (fname.contains("v2ray") || fname.contains("vless") || fname.contains("sub") || fname.contains("reality") || fname.contains("node"))) {
                                            streamSubscriptionFile(rawUrl, "Gist", maxPerFile = 350)
                                        }
                                    }
                                }
                            }
                        } catch (_: Exception) {}
                        val gistHtml = NetworkResolver.fetchText("$gistWeb/search?q=vless+reality&s=updated")
                        if (gistHtml != null) {
                            extractSubscriptionFileUrls(gistHtml).take(12).map { gistUrl ->
                                async { streamSubscriptionFile(gistUrl, "GistWeb", maxPerFile = 250) }
                            }.awaitAll()
                        }
                    }
                    val gitlabJob = async {
                        try {
                            val glJson = NetworkResolver.fetchText("$gitlabApi?search=v2ray&order_by=last_activity_at&per_page=12")
                            if (glJson != null) {
                                val regexWeb = Regex(""""web_url":"(https://[^"]+)"""")
                                regexWeb.findAll(glJson).take(10).forEach { m ->
                                    val projectUrl = m.groupValues.drop(1).firstOrNull() ?: ""
                                    if (projectUrl.isNotBlank()) {
                                        streamSubscriptionFile("$projectUrl/-/raw/main/sub.txt", "GitLab")
                                        streamSubscriptionFile("$projectUrl/-/raw/main/README.md", "GitLab")
                                    }
                                }
                            }
                        } catch (_: Exception) {}
                    }
                    awaitAll(customJob, worldJob, ghSearchJob, gistApiJob, gitlabJob)
                }

                NetworkResolver.log("Глобальная разведка нашла ${discoveredRepos.size} активных баз. Читаем README...")

                coroutineScope {
                    discoveredRepos.take(40).map { repo ->
                        async {
                            val readmeText = NetworkResolver.fetchText("$ghCdn/$repo@main/README.md")
                                ?: NetworkResolver.fetchText("$ghCdn/$repo@master/README.md")
                                ?: NetworkResolver.fetchText("$ghRaw/$repo/main/README.md")

                            if (readmeText != null) {
                                val extractedSubs = extractSubscriptionFileUrls(readmeText)
                                if (extractedSubs.isNotEmpty()) {
                                    extractedSubs.take(10).map { subUrl ->
                                        async { streamSubscriptionFile(subUrl, maxPerFile = 220) }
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
            .sortedWith(compareBy({ it.countryName }, { -it.priorityScore }))

        if (allBsNodes.isNotEmpty()) {
            resultBuckets.add(
                CountryBucket(
                    countryCode = "BS_ALL",
                    countryName = "Режим БС (Все страны по списку)",
                    flag = "🛡️",
                    nodes = allBsNodes.take(40),
                    health = RegionHealth.WHITE_LIST_BS,
                    minPing = allBsNodes.minOf { it.pingMs },
                    maxSpeedMbps = allBsNodes.maxOf { it.estimatedMbps },
                    avgLoadPercent = allBsNodes.map { it.loadPercent }.average().toInt()
                )
            )

            allBsNodes.groupBy { it.countryCode }.forEach { (code, bsList) ->
                if (bsList.size >= 2) {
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
