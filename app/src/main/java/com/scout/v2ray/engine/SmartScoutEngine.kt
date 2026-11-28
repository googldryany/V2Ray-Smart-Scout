package com.scout.v2ray.engine

import android.content.Context
import android.util.Base64
import com.scout.v2ray.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class SmartScoutEngine(private val context: Context) {
    private val prefs = context.getSharedPreferences("scout_reputation", Context.MODE_PRIVATE)

    private val _buckets = MutableStateFlow<List<CountryBucket>>(emptyList())
    val buckets: StateFlow<List<CountryBucket>> = _buckets

    private val _statusText = MutableStateFlow("Готов к разведке")
    val statusText: StateFlow<String> = _statusText

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning

    // Мульти-источники: GitHub Raw + Публичные Telegram-агрегаторы (через веб-превью t.me/s/)
    private val sources = listOf(
        "https://githubusercontent.com",
        "https://githubusercontent.com",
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

    private var scanJob: Job? = null

    fun startScan(targetSpeedMbps: Float, scope: CoroutineScope) {
        if (_isScanning.value) return
        scanJob = scope.launch(Dispatchers.IO) {
            _isScanning.value = true
            _buckets.value = emptyList()
            _statusText.value = "Разведка источников через DoH..."

            val foundNodes = ConcurrentHashMap<String, VpnNode>()
            val countryFails = ConcurrentHashMap<String, AtomicInteger>()
            val countryTotals = ConcurrentHashMap<String, AtomicInteger>()

            // Сортируем источники по историческому рейтингу КПД
            val prioritizedSources = sources.sortedByDescending { prefs.getInt(it, 10) }

            val candidateQueue = mutableListOf<SpeedAndTunnelTester.RawNodeCandidate>()
            val seenUris = mutableSetOf<String>()

            // Этап 1: Параллельный сбор сырых ссылок из живых источников
            coroutineScope {
                val fetchJobs = prioritizedSources.map { url ->
                    async {
                        val content = NetworkResolver.fetchWithMirrors(url)
                        if (content != null) {
                            val links = extractLinks(content)
                            synchronized(seenUris) {
                                var added = 0
                                for (link in links) {
                                    if (seenUris.add(link)) {
                                        SpeedAndTunnelTester.parseAndFilterProtocol(link)?.let {
                                            candidateQueue.add(it)
                                            added++
                                        }
                                    }
                                }
                                // Повышаем репутацию источника, если дал свежие ссылки
                                prefs.edit().putInt(url, if (added > 0) 20 else 5).apply()
                            }
                        } else {
                            // Понижаем репутацию мертвого источника (404/блок)
                            prefs.edit().putInt(url, 1).apply()
                        }
                    }
                }
                fetchJobs.awaitAll()
            }

            if (candidateQueue.isEmpty()) {
                _statusText.value = "Источники временно недоступны. Проверьте сеть."
                _isScanning.value = false
                return@launch
            }

            // Перемешиваем и ограничиваем выборку до 250 самых свежих кандидатов для скорости
            val toTest = candidateQueue.shuffled().take(250)
            _statusText.value = "Отобрано ${toTest.size} туннелей с геомаскировкой. Стресс-тест..."

            // Этап 2: Потоковый многопоточный тест с мгновенным обновлением UI (Streaming UI)
            val semaphore = kotlinx.coroutines.sync.Semaphore(24)
            coroutineScope {
                toTest.map { candidate ->
                    async {
                        semaphore.acquire()
                        try {
                            val node = SpeedAndTunnelTester.testNodePerformance(candidate, targetSpeedMbps)
                            if (node != null) {
                                countryTotals.computeIfAbsent(node.countryCode) { AtomicInteger(0) }.incrementAndGet()
                                foundNodes[node.host + ":" + node.port] = node
                                updateBucketsLive(foundNodes.values.toList(), countryTotals, countryFails)
                            }
                        } finally {
                            semaphore.release()
                        }
                    }
                }.awaitAll()
            }

            updateBucketsLive(foundNodes.values.toList(), countryTotals, countryFails, isFinal = true)
            _statusText.value = "Готово! Найдено ${foundNodes.size} рабочих туннелей."
            _isScanning.value = false
        }
    }

    private fun updateBucketsLive(
        nodes: List<VpnNode>,
        totals: Map<String, AtomicInteger>,
        fails: Map<String, AtomicInteger>,
        isFinal: Boolean = false
    ) {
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

        // Если элитных серверов мало или совсем нет -> добавляем вкладку «🆘 Резерв связи»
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

        // Регулярка вытягивает ссылки как из обычных текстов, так и из HTML-разметки Telegram t.me/s/
        val regex = Regex("""(vless|hysteria2|hy2|trojan)://[^\s"'<>]+""")
        return regex.findAll(decoded)
            .map { it.value.replace("&amp;", "&").trim() }
            .toList()
    }
}
