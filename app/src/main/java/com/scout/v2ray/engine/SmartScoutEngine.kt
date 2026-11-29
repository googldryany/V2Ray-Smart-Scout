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

    private val _statusText = MutableStateFlow("Готов к мировой разведке")
    val statusText: StateFlow<String> = _statusText

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning

    private val ghWeb = "https://" + listOf("github", "com").joinToString(".")
    private val ghApi = "https://" + listOf("api", "github", "com").joinToString(".")
    private val ghRaw = "https://" + listOf("raw", "githubusercontent", "com").joinToString(".")
    private val ghCdn = "https://" + listOf("gcore", "jsdelivr", "net").joinToString(".") + "/gh"
    private val gistWeb = "https://" + listOf("gist", "github", "com").joinToString(".")
    private val gitlabApi = "https://" + listOf("gitlab", "com").joinToString(".") + "/api/v4/projects"

    private val linkRegex = Regex("""(vless|hysteria2|hy2|trojan)://[^\s"'<>]+""")

    // Мировой пул агрегаторов (включая глобальные пулы и репосты со всего мира)
    private val globalWorldStreams = listOf(
        "$ghCdn/whoahaow/rjsxrd@main/github/v2ray/url",
        "$ghCdn/whoahaow/rjsxrd@main/github/v2ray/bypass",
        "$ghCdn/barry-far/V2ray-Configs@main/Sub1.txt",
        "$ghCdn/barry-far/V2ray-Configs@main/Sub2.txt",
        "$ghCdn/Epodonios/v2ray-configs@main/All_Configs_Sub.txt",
        "$ghCdn/mahdibland/V2RayAggregator@master/sub/sub_merge.txt",
        "$ghCdn/yebekhe/TelegramV2rayCollector@main/sub/normal/reality",
        "$ghCdn/yebekhe/TelegramV2rayCollector@main/sub/normal/hysteria2",
        "$ghCdn/soroushmirzaei/telegram-configs-collector@main/protocols/reality",
        "$ghCdn/soroushmirzaei/telegram-configs-collector@main/protocols/hysteria",
        "$ghCdn/Surfboardv2ray/TGParse@main/splitted/reality",
        "$ghCdn/Surfboardv2ray/TGParse@main/splitted/hysteria2",
        "$ghCdn/MrMohebi/xray-proxy-grabber-telegram@master/collected-proxies/row-url/all.txt",
        "$ghCdn/ALIILAPRO/v2rayNG-Config@main/sub.txt",
        "$ghCdn/peasoft/NoMoreWalls@master/list_raw.txt",
        "$ghCdn/mfuu/v2ray@master/v2ray",
        "$ghCdn/Pawdroid/Free-servers@main/sub",
        "$ghCdn/freefq/free@master/v2"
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

    private fun getCustomSourcesList(): List<String> {
        return getCustomSourcesText().lines().filter { it.isNotBlank() }
    }
        fun startScan(targetSpeedMbps: Float, scope: CoroutineScope) {
        if (_isScanning.value) return
        scope.launch(Dispatchers.IO) {
            _isScanning.value = true
            _buckets.value = emptyList()
            _statusText.value = "Фаза 1: Мировой сбор (свои + открытые + зеркала)..."

            val testQueue = Channel<SpeedAndTunnelTester.RawNodeCandidate>(capacity = 3500)
            val seenNodes = ConcurrentHashMap.newKeySet<String>()
            val foundNodes = ConcurrentHashMap<String, VpnNode>()
            val visitedUrls = ConcurrentHashMap.newKeySet<String>()
            val queuedCounter = AtomicInteger(0)
            val filesProcessed = AtomicInteger(0)

            fun streamSubscriptionFile(url: String, label: String = "") {
                if (!visitedUrls.add(url)) return
                var addedFromFile = 0
                val success = NetworkResolver.streamLinesWithMirrors(url) { line ->
                    if (queuedCounter.get() >= 3500) return@streamLinesWithMirrors
                    for (match in linkRegex.findAll(line)) {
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
                        NetworkResolver.log("$tag+$addedFromFile туннелей: ${url.substringAfter("://").take(36)}")
                    }
                }
            }

            // 40 параллельных воркеров проверки
            val testersJob = launch {
                val workers = List(40) {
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
                if (customUrls.isNotEmpty()) {
                    NetworkResolver.log("Загружаем ${customUrls.size} пользовательских источников...")
                }

                val discoveredRepos = ConcurrentHashMap.newKeySet<String>()
                discoveredRepos.addAll(
                    listOf(
                        "whoahaow/rjsxrd",
                        "barry-far/V2ray-Configs",
                        "Epodonios/v2ray-configs",
                        "yebekhe/TelegramV2rayCollector",
                        "soroushmirzaei/telegram-configs-collector",
                        "aviamastersgh/vpn-free-russia",
                        "Edsel-Rahimi/Ariston",
                        "cbusifabcap/daily_free_vpn",
                        "peasoft/NoMoreWalls",
                        "mfuu/v2ray"
                    )
                )

                coroutineScope {
                    // 0. Высший приоритет: личные ссылки пользователя
                    val customJob = async {
                        customUrls.map { u ->
                            async { streamSubscriptionFile(u, "СВОЙ") }
                        }.awaitAll()
                    }

                    // 1. Глобальные мировые потоки и репосты
                    val worldJob = async {
                        globalWorldStreams.map { seedUrl ->
                            async { streamSubscriptionFile(seedUrl) }
                        }.awaitAll()
                    }

                    // 2. Поиск по веб-страницам GitHub (свежие базы и БС-мосты)
                    val ghSearchJob = async {
                        val searchTopics = listOf(
                            "vless+reality+sub",
                            "hysteria2+subscription",
                            "v2ray+bypass+russia",
                            "vless+workers+sub"
                        )
                        searchTopics.map { query ->
                            async {
                                val html = NetworkResolver.fetchText("$ghWeb/search?q=$query&type=repositories&s=updated&o=desc")
                                if (html != null) {
                                    extractRepoNamesFromHtml(html).take(8).forEach { discoveredRepos.add(it) }
                                }
                            }
                        }.awaitAll()
                    }

                    // 3. Публичные Gist API (свежие приватные/публичные вбросы ключей по миру)
                    val gistApiJob = async {
                        try {
                            val gistsJson = NetworkResolver.fetchText("$ghApi/gists/public?per_page=30")
                            if (gistsJson != null) {
                                val arr = JSONArray(gistsJson)
                                for (i in 0 until arr.length()) {
                                    val filesObj = arr.getJSONObject(i).optJSONObject("files") ?: continue
                                    val keys = filesObj.keys()
                                    while (keys.hasNext()) {
                                        val fObj = filesObj.optJSONObject(keys.next()) ?: continue
                                        val fname = fObj.optString("filename").lowercase()
                                        val rawUrl = fObj.optString("raw_url")
                                        if (rawUrl.isNotBlank() && (fname.contains("v2ray") || fname.contains("vless") || fname.contains("sub") || fname.contains("reality"))) {
                                            streamSubscriptionFile(rawUrl, "Gist")
                                        }
                                    }
                                }
                            }
                        } catch (_: Exception) {}

                        val gistHtml = NetworkResolver.fetchText("$gistWeb/search?q=vless+reality&s=updated")
                        if (gistHtml != null) {
                            extractSubscriptionFileUrls(gistHtml).take(8).map { gistUrl ->
                                async { streamSubscriptionFile(gistUrl, "GistWeb") }
                            }.awaitAll()
                        }
                    }

                    // 4. Резервный хостинг GitLab API
                    val gitlabJob = async {
                        try {
                            val glJson = NetworkResolver.fetchText("$gitlabApi?search=v2ray&order_by=last_activity_at&per_page=6")
                            if (glJson != null) {
                                val regexWeb = Regex(""""web_url":"(https://[^"]+)"""")
                                regexWeb.findAll(glJson).take(5).forEach { m ->
                                    val projectUrl = m.groupValues
                                    streamSubscriptionFile("$projectUrl/-/raw/main/sub.txt", "GitLab")
                                    streamSubscriptionFile("$projectUrl/-/raw/main/README.md", "GitLab")
                                }
                            }
                        } catch (_: Exception) {}
                    }

                    awaitAll(customJob, worldJob, ghSearchJob, gistApiJob, gitlabJob)
                }

                NetworkResolver.log("Мировая разведка нашла ${discoveredRepos.size} активных баз. Читаем README...")

                coroutineScope {
                    discoveredRepos.take(24).map { repo ->
                        async {
                            val readmeText = NetworkResolver.fetchText("$ghCdn/$repo@main/README.md")
                                ?: NetworkResolver.fetchText("$ghCdn/$repo@master/README.md")
                                ?: NetworkResolver.fetchText("$ghRaw/$repo/main/README.md")

                            if (readmeText != null) {
                                val extractedSubs = extractSubscriptionFileUrls(readmeText)
                                if (extractedSubs.isNotEmpty()) {
                                    extractedSubs.take(6).map { subUrl ->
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
                val isUsefulHost = lower.contains("githubusercontent") ||
                        lower.contains("jsdelivr") ||
                        lower.contains("gitlab") ||
                        lower.contains("gist") ||
                        lower.contains("workers.dev") ||
                        lower.contains("pages.dev") ||
                        lower.contains("codeberg") ||
                        lower.contains("rentry") ||
                        lower.contains("pastebin")
                val isSubFile = lower.endsWith(".txt") ||
                        lower.contains("sub") ||
                        lower.contains("reality") ||
                        lower.contains("hysteria") ||
                        lower.contains("vless") ||
                        lower.contains("bypass") ||
                        lower.contains("white") ||
                        lower.contains("base64") ||
                        lower.contains("merge") ||
                        lower.contains("raw")
                val notImageOrDoc = !lower.endsWith(".png") &&
                        !lower.endsWith(".jpg") &&
                        !lower.endsWith(".svg") &&
                        !lower.endsWith(".md") &&
                        !lower.endsWith(".apk")
                isUsefulHost && isSubFile && notImageOrDoc
            }
            .distinct()
            .toList()
    }

    private fun extractRepoNamesFromHtml(html: String): List<String> {
        val regex = Regex("""href="/([a-zA-Z0-9_.-]+/[a-zA-Z0-9_.-]+)"""")
        val blacklist = setOf("features", "topics", "trending", "collections", "events", "sponsors", "login", "signup", "search", "settings", "about", "pricing", "orgs", "apps")
        return regex.findAll(html)
            .map { it.groupValues }
            .filter { path ->
                val owner = path.substringBefore("/").lowercase()
                !blacklist.contains(owner) && !path.contains(".")
            }
            .distinct()
            .toList()
    }

    private fun updateBucketsLive(nodes: List<VpnNode>, isFinal: Boolean) {
        val resultBuckets = mutableListOf<CountryBucket>()

        val bsNodes = nodes.filter { it.isBypassBs }
            .sortedByDescending { it.priorityScore }
            .take(25)

        if (bsNodes.isNotEmpty()) {
            resultBuckets.add(
                CountryBucket(
                    countryCode = "BS_MODE",
                    countryName = "Режим БС (Белые списки / CDN)",
                    flag = "🛡️",
                    nodes = bsNodes,
                    health = RegionHealth.WHITE_LIST_BS,
                    minPing = bsNodes.minOf { it.pingMs },
                    maxSpeedMbps = bsNodes.maxOf { it.estimatedMbps },
                    avgLoadPercent = bsNodes.map { it.loadPercent }.average().toInt()
                )
            )
        }

        val eliteNodes = nodes.filter { !it.isFallbackOnly }
        val countryBuckets = eliteNodes.groupBy { it.countryCode }.mapNotNull { (code, list) ->
            val meta = GeoWhitelist.ALLOWED[code] ?: return@mapNotNull null
            val sorted = list.sortedByDescending { it.priorityScore }
            val minPing = sorted.minOf { it.pingMs }
            val maxSpeed = sorted.maxOf { it.estimatedMbps }
            val avgLoad = sorted.map { it.loadPercent }.average().toInt()

            val health = when {
                sorted.size >= 3 && minPing < 110L && avgLoad <= 45 -> RegionHealth.EXCELLENT
                sorted.size >= 1 && minPing < 165L -> RegionHealth.MODERATE
                else -> RegionHealth.DEGRADED
            }

            CountryBucket(
                countryCode = code,
                countryName = meta.name,
                flag = meta.flag,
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
                .take(20)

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

            private fun extractSubscriptionFileUrls(text: String): List<String> {
        val urlRegex = Regex("""https?://[^\s"'<>()\[\]]+""")
        return urlRegex.findAll(text)
            .map { it.value.trimEnd('.', ',', ';') }
            .filter { url ->
                val lower = url.lowercase()
                val isUsefulHost = lower.contains("githubusercontent") ||
                        lower.contains("jsdelivr") ||
                        lower.contains("gitlab") ||
                        lower.contains("gist") ||
                        lower.contains("workers.dev") ||
                        lower.contains("pages.dev") ||
                        lower.contains("codeberg") ||
                        lower.contains("rentry") ||
                        lower.contains("pastebin")
                val isSubFile = lower.endsWith(".txt") ||
                        lower.contains("sub") ||
                        lower.contains("reality") ||
                        lower.contains("hysteria") ||
                        lower.contains("vless") ||
                        lower.contains("bypass") ||
                        lower.contains("white") ||
                        lower.contains("base64") ||
                        lower.contains("merge") ||
                        lower.contains("raw")
                val notImageOrDoc = !lower.endsWith(".png") &&
                        !lower.endsWith(".jpg") &&
                        !lower.endsWith(".svg") &&
                        !lower.endsWith(".md") &&
                        !lower.endsWith(".apk")
                isUsefulHost && isSubFile && notImageOrDoc
            }
            .distinct()
            .toList()
    }

    private fun extractRepoNamesFromHtml(html: String): List<String> {
        val regex = Regex("""href="/([a-zA-Z0-9_.-]+/[a-zA-Z0-9_.-]+)"""")
        val blacklist = setOf("features", "topics", "trending", "collections", "events", "sponsors", "login", "signup", "search", "settings", "about", "pricing", "orgs", "apps")
        return regex.findAll(html)
            .map { it.groupValues }
            .filter { path ->
                val owner = path.substringBefore("/").lowercase()
                !blacklist.contains(owner) && !path.contains(".")
            }
            .distinct()
            .toList()
    }

    private fun updateBucketsLive(nodes: List<VpnNode>, isFinal: Boolean) {
        val resultBuckets = mutableListOf<CountryBucket>()

        val bsNodes = nodes.filter { it.isBypassBs }
            .sortedByDescending { it.priorityScore }
            .take(25)

        if (bsNodes.isNotEmpty()) {
            resultBuckets.add(
                CountryBucket(
                    countryCode = "BS_MODE",
                    countryName = "Режим БС (Белые списки / CDN)",
                    flag = "🛡️",
                    nodes = bsNodes,
                    health = RegionHealth.WHITE_LIST_BS,
                    minPing = bsNodes.minOf { it.pingMs },
                    maxSpeedMbps = bsNodes.maxOf { it.estimatedMbps },
                    avgLoadPercent = bsNodes.map { it.loadPercent }.average().toInt()
                )
            )
        }

        val eliteNodes = nodes.filter { !it.isFallbackOnly }
        val countryBuckets = eliteNodes.groupBy { it.countryCode }.mapNotNull { (code, list) ->
            val meta = GeoWhitelist.ALLOWED[code] ?: return@mapNotNull null
            val sorted = list.sortedByDescending { it.priorityScore }
            val minPing = sorted.minOf { it.pingMs }
            val maxSpeed = sorted.maxOf { it.estimatedMbps }
            val avgLoad = sorted.map { it.loadPercent }.average().toInt()

            val health = when {
                sorted.size >= 3 && minPing < 110L && avgLoad <= 45 -> RegionHealth.EXCELLENT
                sorted.size >= 1 && minPing < 165L -> RegionHealth.MODERATE
                else -> RegionHealth.DEGRADED
            }

            CountryBucket(
                countryCode = code,
                countryName = meta.name,
                flag = meta.flag,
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
                .take(20)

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

            private fun extractSubscriptionFileUrls(text: String): List<String> {
        val urlRegex = Regex("""https?://[^\s"'<>()\[\]]+""")
        return urlRegex.findAll(text)
            .map { it.value.trimEnd('.', ',', ';') }
            .filter { url ->
                val lower = url.lowercase()
                val isUsefulHost = lower.contains("githubusercontent") ||
                        lower.contains("jsdelivr") ||
                        lower.contains("gitlab") ||
                        lower.contains("gist") ||
                        lower.contains("workers.dev") ||
                        lower.contains("pages.dev") ||
                        lower.contains("codeberg") ||
                        lower.contains("rentry") ||
                        lower.contains("pastebin")
                val isSubFile = lower.endsWith(".txt") ||
                        lower.contains("sub") ||
                        lower.contains("reality") ||
                        lower.contains("hysteria") ||
                        lower.contains("vless") ||
                        lower.contains("bypass") ||
                        lower.contains("white") ||
                        lower.contains("base64") ||
                        lower.contains("merge") ||
                        lower.contains("raw")
                val notImageOrDoc = !lower.endsWith(".png") &&
                        !lower.endsWith(".jpg") &&
                        !lower.endsWith(".svg") &&
                        !lower.endsWith(".md") &&
                        !lower.endsWith(".apk")
                isUsefulHost && isSubFile && notImageOrDoc
            }
            .distinct()
            .toList()
    }

    private fun extractRepoNamesFromHtml(html: String): List<String> {
        val regex = Regex("""href="/([a-zA-Z0-9_.-]+/[a-zA-Z0-9_.-]+)"""")
        val blacklist = setOf("features", "topics", "trending", "collections", "events", "sponsors", "login", "signup", "search", "settings", "about", "pricing", "orgs", "apps")
        return regex.findAll(html)
            .map { it.groupValues }
            .filter { path ->
                val owner = path.substringBefore("/").lowercase()
                !blacklist.contains(owner) && !path.contains(".")
            }
            .distinct()
            .toList()
    }

    private fun updateBucketsLive(nodes: List<VpnNode>, isFinal: Boolean) {
        val resultBuckets = mutableListOf<CountryBucket>()

        val bsNodes = nodes.filter { it.isBypassBs }
            .sortedByDescending { it.priorityScore }
            .take(25)

        if (bsNodes.isNotEmpty()) {
            resultBuckets.add(
                CountryBucket(
                    countryCode = "BS_MODE",
                    countryName = "Режим БС (Белые списки / CDN)",
                    flag = "🛡️",
                    nodes = bsNodes,
                    health = RegionHealth.WHITE_LIST_BS,
                    minPing = bsNodes.minOf { it.pingMs },
                    maxSpeedMbps = bsNodes.maxOf { it.estimatedMbps },
                    avgLoadPercent = bsNodes.map { it.loadPercent }.average().toInt()
                )
            )
        }

        val eliteNodes = nodes.filter { !it.isFallbackOnly }
        val countryBuckets = eliteNodes.groupBy { it.countryCode }.mapNotNull { (code, list) ->
            val meta = GeoWhitelist.ALLOWED[code] ?: return@mapNotNull null
            val sorted = list.sortedByDescending { it.priorityScore }
            val minPing = sorted.minOf { it.pingMs }
            val maxSpeed = sorted.maxOf { it.estimatedMbps }
            val avgLoad = sorted.map { it.loadPercent }.average().toInt()

            val health = when {
                sorted.size >= 3 && minPing < 110L && avgLoad <= 45 -> RegionHealth.EXCELLENT
                sorted.size >= 1 && minPing < 165L -> RegionHealth.MODERATE
                else -> RegionHealth.DEGRADED
            }

            CountryBucket(
                countryCode = code,
                countryName = meta.name,
                flag = meta.flag,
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
                .take(20)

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

            private fun extractSubscriptionFileUrls(text: String): List<String> {
        val urlRegex = Regex("""https?://[^\s"'<>()\[\]]+""")
        return urlRegex.findAll(text)
            .map { it.value.trimEnd('.', ',', ';') }
            .filter { url ->
                val lower = url.lowercase()
                val isUsefulHost = lower.contains("githubusercontent") ||
                        lower.contains("jsdelivr") ||
                        lower.contains("gitlab") ||
                        lower.contains("gist") ||
                        lower.contains("workers.dev") ||
                        lower.contains("pages.dev") ||
                        lower.contains("codeberg") ||
                        lower.contains("rentry") ||
                        lower.contains("pastebin")
                val isSubFile = lower.endsWith(".txt") ||
                        lower.contains("sub") ||
                        lower.contains("reality") ||
                        lower.contains("hysteria") ||
                        lower.contains("vless") ||
                        lower.contains("bypass") ||
                        lower.contains("white") ||
                        lower.contains("base64") ||
                        lower.contains("merge") ||
                        lower.contains("raw")
                val notImageOrDoc = !lower.endsWith(".png") &&
                        !lower.endsWith(".jpg") &&
                        !lower.endsWith(".svg") &&
                        !lower.endsWith(".md") &&
                        !lower.endsWith(".apk")
                isUsefulHost && isSubFile && notImageOrDoc
            }
            .distinct()
            .toList()
    }

    private fun extractRepoNamesFromHtml(html: String): List<String> {
        val regex = Regex("""href="/([a-zA-Z0-9_.-]+/[a-zA-Z0-9_.-]+)"""")
        val blacklist = setOf("features", "topics", "trending", "collections", "events", "sponsors", "login", "signup", "search", "settings", "about", "pricing", "orgs", "apps")
        return regex.findAll(html)
            .map { it.groupValues }
            .filter { path ->
                val owner = path.substringBefore("/").lowercase()
                !blacklist.contains(owner) && !path.contains(".")
            }
            .distinct()
            .toList()
    }

    private fun updateBucketsLive(nodes: List<VpnNode>, isFinal: Boolean) {
        val resultBuckets = mutableListOf<CountryBucket>()

        val bsNodes = nodes.filter { it.isBypassBs }
            .sortedByDescending { it.priorityScore }
            .take(25)

        if (bsNodes.isNotEmpty()) {
            resultBuckets.add(
                CountryBucket(
                    countryCode = "BS_MODE",
                    countryName = "Режим БС (Белые списки / CDN)",
                    flag = "🛡️",
                    nodes = bsNodes,
                    health = RegionHealth.WHITE_LIST_BS,
                    minPing = bsNodes.minOf { it.pingMs },
                    maxSpeedMbps = bsNodes.maxOf { it.estimatedMbps },
                    avgLoadPercent = bsNodes.map { it.loadPercent }.average().toInt()
                )
            )
        }

        val eliteNodes = nodes.filter { !it.isFallbackOnly }
        val countryBuckets = eliteNodes.groupBy { it.countryCode }.mapNotNull { (code, list) ->
            val meta = GeoWhitelist.ALLOWED[code] ?: return@mapNotNull null
            val sorted = list.sortedByDescending { it.priorityScore }
            val minPing = sorted.minOf { it.pingMs }
            val maxSpeed = sorted.maxOf { it.estimatedMbps }
            val avgLoad = sorted.map { it.loadPercent }.average().toInt()

            val health = when {
                sorted.size >= 3 && minPing < 110L && avgLoad <= 45 -> RegionHealth.EXCELLENT
                sorted.size >= 1 && minPing < 165L -> RegionHealth.MODERATE
                else -> RegionHealth.DEGRADED
            }

            CountryBucket(
                countryCode = code,
                countryName = meta.name,
                flag = meta.flag,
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
                .take(20)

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
