package com.scout.v2ray.engine

import android.content.Context
import com.scout.v2ray.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class SmartScoutEngine(private val context: Context) {
    private val _buckets = MutableStateFlow<List<CountryBucket>>(emptyList())
    val buckets: StateFlow<List<CountryBucket>> = _buckets

    private val _statusText = MutableStateFlow("Готов к автономной разведке")
    val statusText: StateFlow<String> = _statusText

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning

    private val ghWeb = "https://" + listOf("github", "com").joinToString(".")
    private val ghRaw = "https://" + listOf("raw", "githubusercontent", "com").joinToString(".")
    private val ghCdn = "https://" + listOf("gcore", "jsdelivr", "net").joinToString(".") + "/gh"
    private val gistWeb = "https://" + listOf("gist", "github", "com").joinToString(".")
    private val gitlabApi = "https://" + listOf("gitlab", "com").joinToString(".") + "/api/v4/projects"

    private val linkRegex = Regex("""(vless|hysteria2|hy2|trojan)://[^\s"'<>]+""")

    private val directSeedStreams = listOf(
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
        "$ghCdn/ALIILAPRO/v2rayNG-Config@main/sub.txt"
    )
        fun startScan(targetSpeedMbps: Float, scope: CoroutineScope) {
        if (_isScanning.value) return
        scope.launch(Dispatchers.IO) {
            _isScanning.value = true
            _buckets.value = emptyList()
            _statusText.value = "Фаза 1: Разведка GitHub, GitLab, Gist и БС-мостов..."

            val testQueue = Channel<SpeedAndTunnelTester.RawNodeCandidate>(capacity = 3000)
            val seenNodes = ConcurrentHashMap.newKeySet<String>()
            val foundNodes = ConcurrentHashMap<String, VpnNode>()
            val visitedUrls = ConcurrentHashMap.newKeySet<String>()
            val queuedCounter = AtomicInteger(0)
            val filesProcessed = AtomicInteger(0)

            fun streamSubscriptionFile(url: String) {
                if (!visitedUrls.add(url)) return
                var addedFromFile = 0
                val success = NetworkResolver.streamLinesWithMirrors(url) { line ->
                    if (queuedCounter.get() >= 3000) return@streamLinesWithMirrors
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
                        NetworkResolver.log("+$addedFromFile туннелей: ${url.substringAfter("://").take(40)}")
                    }
                }
            }

            val testersJob = launch {
                val workers = List(38) {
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
                        "cbusifabcap/daily_free_vpn"
                    )
                )

                coroutineScope {
                    val seedsJob = async {
                        directSeedStreams.map { seedUrl ->
                            async { streamSubscriptionFile(seedUrl) }
                        }.awaitAll()
                    }

                    val ghSearchJob = async {
                        val searchTopics = listOf(
                            "vless+reality+sub",
                            "hysteria2+subscription",
                            "v2ray+bypass+russia",
                            "vless+whitelist+cdn"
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

                    val gistJob = async {
                        val gistHtml = NetworkResolver.fetchText("$gistWeb/search?q=vless+reality&s=updated")
                        if (gistHtml != null) {
                            extractSubscriptionFileUrls(gistHtml).take(8).map { gistUrl ->
                                async { streamSubscriptionFile(gistUrl) }
                            }.awaitAll()
                        }
                    }

                    val gitlabJob = async {
                        try {
                            val glJson = NetworkResolver.fetchText("$gitlabApi?search=v2ray&order_by=last_activity_at&per_page=6")
                            if (glJson != null) {
                                val regexWeb = Regex(""""web_url":"(https://[^"]+)"""")
                                regexWeb.findAll(glJson).take(5).forEach { m ->
                                    val projectUrl = m.groupValues
                                    streamSubscriptionFile("$projectUrl/-/raw/main/sub.txt")
                                    streamSubscriptionFile("$projectUrl/-/raw/main/README.md")
                                }
                            }
                        } catch (_: Exception) {}
                    }

                    awaitAll(seedsJob, ghSearchJob, gistJob, gitlabJob)
                }

                NetworkResolver.log("Разведка нашла ${discoveredRepos.size} активных баз. Читаем их README...")

                coroutineScope {
                    discoveredRepos.take(22).map { repo ->
                        async {
                            val readmeText = NetworkResolver.fetchText("$ghCdn/$repo@main/README.md")
                                ?: NetworkResolver.fetchText("$ghCdn/$repo@master/README.md")
                                ?: NetworkResolver.fetchText("$ghRaw/$repo/main/README.md")

                            if (readmeText != null) {
                                val extractedSubs = extractSubscriptionFileUrls(readmeText)
                                if (extractedSubs.isNotEmpty()) {
                                    NetworkResolver.log("Из [$repo] добыто ${extractedSubs.size} ссылок на потоки")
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

        _buckets.value = resultBuckets
    }
}
