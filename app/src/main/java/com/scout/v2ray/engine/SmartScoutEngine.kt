package com.scout.v2ray.engine

import android.content.Context
import android.util.Base64
import com.scout.v2ray.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

class SmartScoutEngine(private val context: Context) {
    private val _buckets = MutableStateFlow<List<CountryBucket>>(emptyList())
    val buckets: StateFlow<List<CountryBucket>> = _buckets

    private val _statusText = MutableStateFlow("Готов к мультисетевому поиску")
    val statusText: StateFlow<String> = _statusText

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning

    // Сборка доменов из частей для защиты от обрезания мобильным браузером
    private val ghApi = "https://" + "://github.com"
    private val ghRaw = "https://" + "raw" + ".githubusercontent.com"
    private val ghCdn = "https://" + "gcore.jsdelivr.net" + "/gh"
    private val tgWeb = "https://" + "t.me" + "/s/"
    private val ddgSearch = "https://" + "://duckduckgo.com" + "/html/?q="

    private val telegramChannels = listOf(
        "v2ray_configs_pool",
        "ConfigsHUB",
        "PrivateVPNs",
        "vless_vmess",
        "V2RayRoot",
        "OutlineVpnOfficial",
        "FreeV2rayVPN"
    )

    private val botUpdatedRepos = listOf(
        "barry-far/V2ray-Configs",
        "Epodonios/v2ray-configs",
        "mahdibland/V2RayAggregator",
        "yebekhe/TelegramV2rayCollector",
        "soroushmirzaei/telegram-configs-collector",
        "Surfboardv2ray/TGParse",
        "peasoft/NoMoreWalls",
        "mfuu/v2ray"
    )

    fun startScan(targetSpeedMbps: Float, scope: CoroutineScope) {
        if (_isScanning.value) return
        scope.launch(Dispatchers.IO) {
            _isScanning.value = true
            _buckets.value = emptyList()
            _statusText.value = "Фаза 1: Глубокий поиск по всем сетям..."

            val linkMentions = ConcurrentHashMap<String, Int>()
            val candidateMap = ConcurrentHashMap<String, SpeedAndTunnelTester.RawNodeCandidate>()
            var respondedSources = 0

            fun registerExtractedContent(sourceName: String, content: String?) {
                if (content.isNullOrBlank()) return
                val links = extractLinks(content)
                if (links.isNotEmpty()) {
                    respondedSources++
                    var validCount = 0
                    for (link in links) {
                        val parsed = SpeedAndTunnelTester.parseAndFilterProtocol(link)
                        if (parsed != null) {
                            val key = "${parsed.host}:${parsed.port}"
                            candidateMap.putIfAbsent(key, parsed)
                            linkMentions[key] = (linkMentions[key] ?: 0) + 1
                            validCount++
                        }
                    }
                    if (validCount > 0) {
                        NetworkResolver.log("+$validCount туннелей из [$sourceName]")
                    }
                }
            }

            coroutineScope {
                val webJob = async {
                    val queries = listOf(
                        "\"vless://\" \"reality\" \"security=reality\"",
                        "\"hysteria2://\" \"sni=\"",
                        "site:://github.com \"vless://\" \"reality\"",
                        "site:gitlab.com \"vless://\" \"reality\""
                    )
                    for (q in queries) {
                        val encoded = URLEncoder.encode(q, "UTF-8")
                        val html = NetworkResolver.fetchText("$ddgSearch$encoded")
                        registerExtractedContent("WebSearch", html)
                        val pageUrls = extractWebResultLinks(html ?: "")
                        pageUrls.take(5).map { pageUrl ->
                            async {
                                registerExtractedContent("WebPage", NetworkResolver.fetchText(pageUrl))
                            }
                        }.awaitAll()
                    }
                }

                val tgJob = async {
                    telegramChannels.map { channel ->
                        async {
                            val html = NetworkResolver.fetchText("$tgWeb$channel")
                            registerExtractedContent("TG:@$channel", html)
                        }
                    }.awaitAll()
                }

                val botReposJob = async {
                    botUpdatedRepos.map { repo ->
                        async {
                            val fileUrls = discoverRepoFiles(repo)
                            fileUrls.take(3).map { fileUrl ->
                                async {
                                    registerExtractedContent(repo.substringAfter("/"), NetworkResolver.fetchText(fileUrl))
                                }
                            }.awaitAll()
                        }
                    }.awaitAll()
                }

                val freshGhJob = async {
                    val freshRepos = searchFreshGithubRepos()
                    freshRepos.map { repo ->
                        async {
                            val fileUrls = discoverRepoFiles(repo)
                            fileUrls.take(2).map { fileUrl ->
                                async {
                                    registerExtractedContent("Fresh:${repo.substringAfter("/")}", NetworkResolver.fetchText(fileUrl))
                                }
                            }.awaitAll()
                        }
                    }.awaitAll()
                }

                awaitAll(webJob, tgJob, botReposJob, freshGhJob)
            }
            if (candidateMap.isEmpty()) {
                _statusText.value = "Источников ответило: $respondedSources. Подходящих туннелей не найдено."
                _isScanning.value = false
                return@launch
            }

            val prioritizedCandidates = candidateMap.entries
                .sortedByDescending { linkMentions[it.key] ?: 1 }
                .map { it.value }
                .take(260)

            NetworkResolver.log("Всего уникальных туннелей: ${candidateMap.size}. Проверяем ТОП-${prioritizedCandidates.size}...")
            _statusText.value = "Стресс-тест ${prioritizedCandidates.size} отобранных туннелей..."

            val foundNodes = ConcurrentHashMap<String, VpnNode>()
            val semaphore = kotlinx.coroutines.sync.Semaphore(28)

            coroutineScope {
                prioritizedCandidates.map { candidate ->
                    async {
                        semaphore.acquire()
                        try {
                            val node = SpeedAndTunnelTester.testNodePerformance(candidate, targetSpeedMbps)
                            if (node != null) {
                                foundNodes["${node.host}:${node.port}"] = node
                                updateBucketsLive(foundNodes.values.toList(), isFinal = false)
                            }
                        } finally {
                            semaphore.release()
                        }
                    }
                }.awaitAll()
            }

            updateBucketsLive(foundNodes.values.toList(), isFinal = true)
            _statusText.value = "Готово! Найдено ${foundNodes.size} живых серверов из $respondedSources источников."
            _isScanning.value = false
        }
    }

    private fun discoverRepoFiles(repoFullName: String): List<String> {
        val urls = mutableListOf<String>()
        try {
            val apiText = NetworkResolver.fetchText("$ghApi/repos/$repoFullName/contents") ?: return emptyList()
            val arr = JSONArray(apiText)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val name = obj.optString("name")
                val type = obj.optString("type")
                if (type == "file" && (name.contains("sub", true) || name.contains("reality", true) || name.contains("vless", true) || name.endsWith(".txt"))) {
                    urls.add("$ghCdn/$repoFullName@main/$name")
                    urls.add("$ghRaw/$repoFullName/main/$name")
                } else if (type == "dir" && (name.equals("sub", true) || name.equals("splitted", true) || name.equals("protocols", true))) {
                    val subText = NetworkResolver.fetchText("$ghApi/repos/$repoFullName/contents/$name")
                    if (subText != null) {
                        val subArr = JSONArray(subText)
                        for (j in 0 until subArr.length()) {
                            val subName = subArr.getJSONObject(j).optString("name")
                            if (subName.contains("reality", true) || subName.contains("hysteria", true) || subName.contains("all", true) || subName.contains("merge", true)) {
                                urls.add("$ghCdn/$repoFullName@main/$name/$subName")
                                urls.add("$ghRaw/$repoFullName/main/$name/$subName")
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
        return urls.distinct()
    }

    private fun searchFreshGithubRepos(): List<String> {
        val repos = mutableListOf<String>()
        try {
            val query = URLEncoder.encode("vless reality hysteria2", "UTF-8")
            val jsonText = NetworkResolver.fetchText("$ghApi/search/repositories?q=$query&sort=updated&order=desc&per_page=8")
                ?: return emptyList()
            val items = JSONObject(jsonText).optJSONArray("items") ?: return emptyList()
            for (i in 0 until items.length()) {
                val fullName = items.getJSONObject(i).optString("full_name")
                if (fullName.isNotBlank()) repos.add(fullName)
            }
        } catch (_: Exception) {
        }
        return repos
    }

    private fun extractWebResultLinks(html: String): List<String> {
        val regex = Regex("""https?://(gist\.github\.com|gitlab\.com|rentry\.co|telegra\.ph|pastebin\.com)/[^\s"'<>]+""")
        return regex.findAll(html).map { it.value }.distinct().toList()
    }

    private fun updateBucketsLive(nodes: List<VpnNode>, isFinal: Boolean) {
        val eliteNodes = nodes.filter { !it.isFallbackOnly }
        val fallbackNodes = nodes.filter { it.isFallbackOnly }

        val grouped = eliteNodes.groupBy { it.countryCode }.mapNotNull { (code, list) ->
            val meta = GeoWhitelist.ALLOWED[code] ?: return@mapNotNull null
            val sorted = list.sortedByDescending { it.priorityScore }
            val minPing = sorted.minOf { it.pingMs }
            val maxSpeed = sorted.maxOf { it.estimatedMbps }

            val health = when {
                sorted.size >= 4 && minPing < 95L -> RegionHealth.EXCELLENT
                sorted.size >= 2 || minPing < 150L -> RegionHealth.MODERATE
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
                aliveRatio = 1f
            )
        }.sortedWith(compareBy({ it.health.ordinal }, { it.minPing })).toMutableList()

        if (grouped.isEmpty() || (isFinal && eliteNodes.size < 3)) {
            val emergencyPool = (eliteNodes + fallbackNodes)
                .distinctBy { it.host + it.port }
                .sortedBy { it.pingMs }
                .take(15)

            if (emergencyPool.isNotEmpty()) {
                grouped.add(
                    CountryBucket(
                        countryCode = "SOS",
                        countryName = "Резерв связи (Последняя инстанция)",
                        flag = "🆘",
                        nodes = emergencyPool,
                        health = RegionHealth.FALLBACK,
                        minPing = emergencyPool.minOf { it.pingMs },
                        maxSpeedMbps = emergencyPool.maxOf { it.estimatedMbps },
                        aliveRatio = 0.5f
                    )
                )
            }
        }
        _buckets.value = grouped
    }

    private fun extractLinks(raw: String): List<String> {
        val decoded = try {
            if (!raw.contains("://") && !raw.contains("<html") && raw.length > 40) {
                String(Base64.decode(raw.trim(), Base64.DEFAULT))
            } else raw
        } catch (_: Exception) {
            raw
        }
        val regex = Regex("""(vless|hysteria2|hy2|trojan)://[^\s"'<>]+""")
        return regex.findAll(decoded)
            .map { it.value.replace("&amp;", "&").trim() }
            .toList()
    }
}
