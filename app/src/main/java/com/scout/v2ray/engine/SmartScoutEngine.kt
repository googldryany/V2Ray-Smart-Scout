package com.scout.v2ray.engine

import android.content.Context
import android.util.Base64
import com.scout.v2ray.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

class SmartScoutEngine(private val context: Context) {
    private val _buckets = MutableStateFlow<List<CountryBucket>>(emptyList())
    val buckets: StateFlow<List<CountryBucket>> = _buckets

    private val _statusText = MutableStateFlow("Готов к живому поиску")
    val statusText: StateFlow<String> = _statusText

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning

    // Базовые проверенные источники (резерв, если API поиска упрется в лимит)
    private val seedSources = listOf(
        "https://githubusercontent.com",
        "https://githubusercontent.com",
        "https://githubusercontent.com",
        "https://githubusercontent.com",
        "https://githubusercontent.com",
        "https://githubusercontent.com",
        "https://githubusercontent.com",
        "https://githubusercontent.com",
        "https://githubusercontent.com",
        "https://githubusercontent.com"
    )

    fun startScan(targetSpeedMbps: Float, scope: CoroutineScope) {
        if (_isScanning.value) return
        scope.launch(Dispatchers.IO) {
            _isScanning.value = true
            _buckets.value = emptyList()
            _statusText.value = "Поиск свежих репозиториев в сети..."

            // 1. Живой поиск новых репозиториев через GitHub API
            val dynamicSources = discoverFreshRepositories()
            val allSources = (dynamicSources + seedSources).distinct()

            _statusText.value = "Найдено ${allSources.size} источников. Скачивание списков..."

            val candidateQueue = mutableListOf<SpeedAndTunnelTester.RawNodeCandidate>()
            val seenUris = mutableSetOf<String>()
            var activeSourcesCount = 0

            // 2. Параллельный обход всех источников через IPv4 + CDN зеркала
            coroutineScope {
                allSources.map { url ->
                    async {
                        val content = NetworkResolver.fetchText(url)
                        if (content != null) {
                            val links = extractLinks(content)
                            if (links.isNotEmpty()) {
                                synchronized(seenUris) {
                                    activeSourcesCount++
                                    for (link in links) {
                                        if (seenUris.add(link)) {
                                            SpeedAndTunnelTester.parseAndFilterProtocol(link)?.let {
                                                candidateQueue.add(it)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }.awaitAll()
            }

            if (candidateQueue.isEmpty()) {
                _statusText.value = "Источников ответило: $activeSourcesCount. Ссылок не найдено."
                _isScanning.value = false
                return@launch
            }

            val toTest = candidateQueue.shuffled().take(250)
            _statusText.value = "Из $activeSourcesCount источников взято ${toTest.size} туннелей. Тест..."

            // 3. Многопоточный стресс-тест скорости и пинга с мгновенным выводом на экран
            val foundNodes = ConcurrentHashMap<String, VpnNode>()
            val semaphore = kotlinx.coroutines.sync.Semaphore(25)

            coroutineScope {
                toTest.map { candidate ->
                    async {
                        semaphore.acquire()
                        try {
                            val node = SpeedAndTunnelTester.testNodePerformance(candidate, targetSpeedMbps)
                            if (node != null) {
                                foundNodes[node.host + ":" + node.port] = node
                                updateBucketsLive(foundNodes.values.toList(), isFinal = false)
                            }
                        } finally {
                            semaphore.release()
                        }
                    }
                }.awaitAll()
            }

            updateBucketsLive(foundNodes.values.toList(), isFinal = true)
            _statusText.value = "Готово! Найдено ${foundNodes.size} живых серверов."
            _isScanning.value = false
        }
    }

    // Живой поиск актуальных репозиториев с подписками через API
    private fun discoverFreshRepositories(): List<String> {
        val discovered = mutableListOf<String>()
        try {
            val apiUrl = "https://github.com"
            val jsonText = NetworkResolver.fetchText(apiUrl) ?: return emptyList()
            val items = JSONObject(jsonText).optJSONArray("items") ?: return emptyList()

            val commonPaths = listOf(
                "main/sub/normal/reality",
                "main/sub/normal/hysteria2",
                "main/All_Configs_Sub.txt",
                "main/Sub1.txt",
                "master/sub/sub_merge.txt"
            )

            for (i in 0 until items.length()) {
                val repoFullName = items.getJSONObject(i).optString("full_name")
                if (repoFullName.isNotBlank()) {
                    for (path in commonPaths) {
                        discovered.add("https://githubusercontent.com")
                    }
                }
            }
        } catch (_: Exception) {
        }
        return discovered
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
            if (!raw.contains("://") && !raw.contains("<html")) {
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
