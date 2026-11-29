package com.scout.v2ray.engine

import android.content.Context
import com.scout.v2ray.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import java.net.URLEncoder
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
    private val ghApi = "https://" + listOf("api", "github", "com").joinToString(".")
    private val ghRaw = "https://" + listOf("raw", "githubusercontent", "com").joinToString(".")
    private val ghCdn = "https://" + listOf("gcore", "jsdelivr", "net").joinToString(".") + "/gh"

    private val linkRegex = Regex("""(vless|hysteria2|hy2|trojan)://[^\s"'<>]+""")

    fun startScan(targetSpeedMbps: Float, scope: CoroutineScope) {
        if (_isScanning.value) return
        scope.launch(Dispatchers.IO) {
            _isScanning.value = true
            _buckets.value = emptyList()
            _statusText.value = "Фаза 1: Поиск источников, БС-мостов и списков..."

            // Очередь на 2500 кандидатов для глубокого просеивания больших баз
            val testQueue = Channel<SpeedAndTunnelTester.RawNodeCandidate>(capacity = 2500)
            val seenNodes = ConcurrentHashMap.newKeySet<String>()
            val foundNodes = ConcurrentHashMap<String, VpnNode>()
            val visitedUrls = ConcurrentHashMap.newKeySet<String>()
            val queuedCounter = AtomicInteger(0)
            val filesProcessed = AtomicInteger(0)

            // Потоковый обработчик файла (переваривает файлы до 500 МБ без переполнения памяти)
            fun streamSubscriptionFile(url: String) {
                if (!visitedUrls.add(url)) return
                var addedFromFile = 0
                val success = NetworkResolver.streamLinesWithMirrors(url) { line ->
                    if (queuedCounter.get() >= 2500) return@streamLinesWithMirrors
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
                        NetworkResolver.log("+$addedFromFile туннелей из потока: ${url.substringAfter("://").take(38)}")
                    }
                }
            }

            // 35 параллельных воркеров проверки: мгновенно тестируют и поднимают лучшие наверх экрана!
            val testersJob = launch {
                val workers = List(35) {
                    launch {
                        for (candidate in testQueue) {
                            val node = SpeedAndTunnelTester.testNodePerformance(candidate, targetSpeedMbps)
                            if (node != null) {
                                foundNodes["${node.host}:${node.port}"] = node
                                updateBucketsLive(foundNodes.values.toList(), isFinal = false)
                                _statusText.value = "Найдено ${foundNodes.size} живых (проверено потоков: ${filesProcessed.get()})..."
                            }
                        }
                    }
                }
                workers.joinAll()
            }

            // Мозг-разведчик: ищет обычные списки + специальные списки для обхода БС / белых списков
            val scoutJob = launch {
                val searchTopics = listOf(
                    "vless+reality+sub",
                    "hysteria2+subscription",
                    "v2ray+bypass+russia",
                    "vless+whitelist+cdn"
                )
                val discoveredRepos = ConcurrentHashMap.newKeySet<String>()

                // Проверенные репозитории с поддержкой обхода белых списков (БС) и свежими нодами
                discoveredRepos.add("whoahaow/rjsxrd")
                discoveredRepos.add("barry-far/V2ray-Configs")
                discoveredRepos.add("Epodonios/v2ray-configs")
                discoveredRepos.add("yebekhe/TelegramV2rayCollector")
                discoveredRepos.add("soroushmirzaei/telegram-configs-collector")

                coroutineScope {
                    searchTopics.map { query ->
                        async {
                            val html = NetworkResolver.fetchText("$ghWeb/search?q=$query&type=repositories&s=updated&o=desc")
                            if (html != null) {
                                extractRepoNamesFromHtml(html).take(6).forEach { discoveredRepos.add(it) }
                            }
                        }
                    }.awaitAll()

                    async {
                        try {
                            val q = URLEncoder.encode("vless reality hysteria2", "UTF-8")
                            val apiJson = NetworkResolver.fetchText("$ghApi/search/repositories?q=$q&sort=updated&order=desc&per_page=8")
                            if (apiJson != null) {
                                val items = JSONObject(apiJson).optJSONArray("items")
                                if (items != null) {
                                    for (i in 0 until items.length()) {
                                        val name = items.getJSONObject(i).optString("full_name")
                                        if (name.isNotBlank()) discoveredRepos.add(name)
                                    }
                                }
                            }
                        } catch (_: Exception) {}
                    }.await()
                }

                NetworkResolver.log("Обнаружено ${discoveredRepos.size} активных баз. Извлекаем ссылки на потоки...")

                coroutineScope {
                    discoveredRepos.take(18).map { repo ->
                        async {
                            val readmeText = NetworkResolver.fetchText("$ghCdn/$repo@main/README.md")
                                ?: NetworkResolver.fetchText("$ghCdn/$repo@master/README.md")
                                ?: NetworkResolver.fetchText("$ghRaw/$repo/main/README.md")

                            if (readmeText != null) {
                                val extractedSubs = extractSubscriptionFileUrls(readmeText)
                                NetworkResolver.log("Из [$repo] взято ${extractedSubs.size} ссылок на потоки")
                                extractedSubs.take(6).map { subUrl ->
                                    async { streamSubscriptionFile(subUrl) }
                                }.awaitAll()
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
                        lower.contains("pages.dev")
                val isSubFile = lower.endsWith(".txt") ||
                        lower.contains("sub") ||
                        lower.contains("reality") ||
                        lower.contains("hysteria") ||
                        lower.contains("vless") ||
                        lower.contains("bypass") ||
                        lower.contains("white") ||
                        lower.contains("base64") ||
                        lower.contains("merge")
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

        // Эшелон 1: Специальная вкладка «🛡️ Режим БС (Белые списки / CDN-мосты)»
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

        // Эшелон 2: Страны из Белого списка (отсортированы по нагрузке, пингу и скорости)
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

        // Эшелон 3: «🆘 Резерв связи» (если элитных серверов мало или совсем нет)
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
    
