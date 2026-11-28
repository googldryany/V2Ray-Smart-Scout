package com.scout.v2ray.engine

import android.content.Context
import android.util.Base64
import com.scout.v2ray.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

class SmartScoutEngine(private val context: Context) {
    private val _buckets = MutableStateFlow<List<CountryBucket>>(emptyList())
    val buckets: StateFlow<List<CountryBucket>> = _buckets

    private val _statusText = MutableStateFlow("Готов к автономному поиску")
    val statusText: StateFlow<String> = _statusText

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning

    // Сборка доменов без точек в исходнике (защита от искажения буфером телефона)
    private val ghWeb = "https://" + listOf("github", "com").joinToString(".")
    private val ghApi = "https://" + listOf("api", "github", "com").joinToString(".")
    private val ghRaw = "https://" + listOf("raw", "githubusercontent", "com").joinToString(".")
    private val ghCdn = "https://" + listOf("gcore", "jsdelivr", "net").joinToString(".") + "/gh"

    fun startScan(targetSpeedMbps: Float, scope: CoroutineScope) {
        if (_isScanning.value) return
        scope.launch(Dispatchers.IO) {
            _isScanning.value = true
            _buckets.value = emptyList()
            _statusText.value = "Мозг ищет актуальные точки раздачи..."

            // Потоковый канал: как только ссылка найдена, она сразу уходит на проверку скорости!
            val testQueue = Channel<SpeedAndTunnelTester.RawNodeCandidate>(capacity = 500)
            val seenNodes = ConcurrentHashMap.newKeySet<String>()
            val foundNodes = ConcurrentHashMap<String, VpnNode>()
            val visitedPages = ConcurrentHashMap.newKeySet<String>()
            var harvestedFilesCount = 0

            // Функция-анализатор: вытаскивает из любой страницы либо готовые VPN-ключи, либо ссылки на файлы подписок
            suspend fun processDiscoveredUrl(url: String, depth: Int = 0) {
                if (!visitedPages.add(url) || depth > 2) return
                val content = NetworkResolver.fetchText(url) ?: return

                // 1. Проверяем, есть ли на этой странице готовые VPN-туннели
                val directLinks = extractVpnLinks(content)
                if (directLinks.isNotEmpty()) {
                    harvestedFilesCount++
                    var queued = 0
                    for (raw in directLinks) {
                        val parsed = SpeedAndTunnelTester.parseAndFilterProtocol(raw)
                        if (parsed != null && seenNodes.add("${parsed.host}:${parsed.port}")) {
                            testQueue.trySend(parsed)
                            queued++
                        }
                    }
                    if (queued > 0) {
                        NetworkResolver.log("База +$queued туннелей из: ${url.substringAfter("://").take(38)}")
                    }
                }

                // 2. Если это страница описания (README или веб-поиск) — извлекаем из нее ссылки на сами файлы подписок
                if (depth < 2) {
                    val subFileUrls = extractSubscriptionFileUrls(content)
                    for (subUrl in subFileUrls.take(8)) {
                        processDiscoveredUrl(subUrl, depth + 1)
                    }
                }
            }

            // ВОРКЕРЫ ПРОВЕРКИ (Consumer): работают параллельно с поиском и сразу выводят лучшие на экран!
            val testersJob = launch {
                val workers = List(22) {
                    launch {
                        for (candidate in testQueue) {
                            val node = SpeedAndTunnelTester.testNodePerformance(candidate, targetSpeedMbps)
                            if (node != null) {
                                foundNodes["${node.host}:${node.port}"] = node
                                updateBucketsLive(foundNodes.values.toList(), isFinal = false)
                                _statusText.value = "Найдено ${foundNodes.size} живых (поиск продолжается...)"
                            }
                        }
                    }
                }
                workers.joinAll()
            }

            // МОЗГ-РАЗВЕДЧИК (Producer): сам ищет свежие репозитории, читает их README и забирает реальные ссылки на подписки
            val scoutJob = launch {
                val searchTopics = listOf("vless+reality+sub", "hysteria2+subscription", "v2ray+configs+reality")
                val discoveredRepos = ConcurrentHashMap.newKeySet<String>()

                // Шаг А: Находим живые репозитории через веб-поиск GitHub и API
                coroutineScope {
                    searchTopics.map { query ->
                        async {
                            val html = NetworkResolver.fetchText("$ghWeb/search?q=$query&type=repositories&s=updated&o=desc")
                            if (html != null) {
                                extractRepoNamesFromHtml(html).take(6).forEach { discoveredRepos.add(it) }
                            }
                        }
                    }.awaitAll()

                    // Добавляем свежие через API (сортировка по последнему обновлению)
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

                NetworkResolver.log("Мозг обнаружил ${discoveredRepos.size} активных репозиториев. Читаем их README...")

                // Шаг Б: Читаем README.md каждого найденного репозитория — там авторы всегда кладут точные ссылки на подписки!
                coroutineScope {
                    discoveredRepos.take(15).map { repo ->
                        async {
                            val readmeCdn = "$ghCdn/$repo@main/README.md"
                            val readmeMaster = "$ghCdn/$repo@master/README.md"
                            val readmeRaw = "$ghRaw/$repo/main/README.md"

                            val readmeText = NetworkResolver.fetchText(readmeCdn)
                                ?: NetworkResolver.fetchText(readmeMaster)
                                ?: NetworkResolver.fetchText(readmeRaw)

                            if (readmeText != null) {
                                val extractedSubs = extractSubscriptionFileUrls(readmeText)
                                NetworkResolver.log("Из README [$repo] добыто ${extractedSubs.size} ссылок на списки")
                                extractedSubs.take(5).map { subUrl ->
                                    async { processDiscoveredUrl(subUrl, depth = 1) }
                                }.awaitAll()
                            }
                        }
                    }.awaitAll()
                }

                // Закрываем очередь, когда все найденные ссылки обработаны
                testQueue.close()
            }

            scoutJob.join()
            testersJob.join()

            updateBucketsLive(foundNodes.values.toList(), isFinal = true)
            _statusText.value = if (foundNodes.isEmpty()) {
                "Проверено файлов: $harvestedFilesCount. Живых туннелей сейчас не найдено."
            } else {
                "Готово! Найдено ${foundNodes.size} живых серверов (из $harvestedFilesCount списков)."
            }
            _isScanning.value = false
        }
    }
    // Извлекает из README или HTML-страницы прямые ссылки на файлы с подписками (.txt, sub, reality, hysteria, base64)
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
            .map { it.groupValues[1] }
            .filter { path ->
                val owner = path.substringBefore("/").lowercase()
                !blacklist.contains(owner) && !path.contains(".")
            }
            .distinct()
            .toList()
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

    private fun extractVpnLinks(raw: String): List<String> {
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
