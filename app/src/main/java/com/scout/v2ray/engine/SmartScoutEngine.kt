package com.scout.v2ray.engine

import android.content.Context
import android.net.Uri
import android.webkit.WebView
import com.scout.v2ray.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class SmartScoutEngine(private val context: Context) {
    private val prefs = context.getSharedPreferences("scout_modular_v1", Context.MODE_PRIVATE)
    private val internalScriptFile = File(context.filesDir, "scout_script.js")

    private val _buckets = MutableStateFlow<List<CountryBucket>>(emptyList())
    val buckets: StateFlow<List<CountryBucket>> = _buckets

    private val _statusText = MutableStateFlow("Готов (Модульный движок)")
    val statusText: StateFlow<String> = _statusText

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning

    // Внешний исполняемый скрипт поиска (источники + методы фильтрации и извлечения)
    val defaultScriptTemplate = """
// ============================================================
// ВНЕШНИЙ МОДУЛЬ ПОИСКА И ФИЛЬТРАЦИИ V2RAY SMART SCOUT
// Можно править на телефоне и подключать без пересборки APK!
// ============================================================

var CONFIG = {
    workers: 80,
    maxPerFile: 200,
    maxQueue: 6000,
    queries: [
        "vless+reality+sub",
        "hysteria2+subscription",
        "v2ray+bypass+russia",
        "vless+workers+sub",
        "v2ray+free+nodes+2026"
    ],
    repos: [
        "whoahaow/rjsxrd",
        "barry-far/V2ray-Configs",
        "Epodonios/v2ray-configs",
        "yebekhe/TelegramV2rayCollector",
        "soroushmirzaei/telegram-configs-collector",
        "peasoft/NoMoreWalls",
        "mfuu/v2ray",
        "Leon406/SubCrawler",
        "NiREvil/vless",
        "Kwinshadow/TelegramV2rayCollector",
        "vpei/Free-Node-Merge",
        "ZywChannel/free"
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
        "https://jsdelivr.net"
    ]
};

// Метод 1: Возвращает конфигурацию в ядро приложения
function getScoutConfig() {
    return JSON.stringify(CONFIG);
}

// Метод 2: Пользовательский фильтр отбора строк перед проверкой скорости
function filterLineHook(line) {
    if (!line) return "";
    var l = line.trim();
    if (l.indexOf("vless://") === 0 || l.indexOf("hysteria2://") === 0 || l.indexOf("hy2://") === 0 || l.indexOf("trojan://") === 0) {
        return l;
    }
    return "";
}
    """.trimIndent()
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
                val name = uri.lastPathSegment ?: "external_script.js"
                prefs.edit().putString("external_script_uri", uri.toString()).putString("script_label", name).apply()
                true
            } else false
        } catch (_: Throwable) {
            false
        }
    }

    fun exportScriptToUri(uri: Uri): Boolean {
        return try {
            context.contentResolver.openOutputStream(uri)?.bufferedWriter()?.use {
                it.write(getScriptText())
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    private data class RuntimeConfig(
        val workers: Int,
        val maxPerFile: Int,
        val maxQueue: Int,
        val queries: List<String>,
        val repos: List<String>,
        val streams: List<String>
    )

    // Безопасное выполнение внешнего JS-модуля через встроенный WebView (работает на Главном потоке)
    private suspend fun evaluateScriptConfig(scriptCode: String): RuntimeConfig = withContext(Dispatchers.Main) {
        val deferred = CompletableDeferred<String>()
        try {
            val webView = WebView(context)
            webView.settings.javaScriptEnabled = true
            val wrappedJs = "$scriptCode\n;getScoutConfig();"
            webView.evaluateJavascript(wrappedJs) { result ->
                deferred.complete(result ?: "{}")
                webView.destroy()
            }
        } catch (t: Throwable) {
            NetworkResolver.log("Ошибка JS-движка: ${t.message}")
            deferred.complete("{}")
        }

        val rawResult = withTimeoutOrNull(4000L) { deferred.await() } ?: "{}"
        parseJsonConfig(rawResult)
    }

    private fun parseJsonConfig(rawJsonString: String): RuntimeConfig {
        return try {
            val unescaped = if (rawJsonString.startsWith("\"") && rawJsonString.endsWith("\"")) {
                JSONObject("{\"v\":$rawJsonString}").getString("v")
            } else rawJsonString

            val obj = JSONObject(unescaped)
            val workers = obj.optInt("workers", 80).coerceIn(10, 150)
            val maxPerFile = obj.optInt("maxPerFile", 200).coerceIn(30, 2000)
            val maxQueue = obj.optInt("maxQueue", 6000).coerceIn(500, 25000)

            fun readArr(key: String): List<String> {
                val arr = obj.optJSONArray(key) ?: return emptyList()
                return (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
            }

            RuntimeConfig(
                workers = workers,
                maxPerFile = maxPerFile,
                maxQueue = maxQueue,
                queries = readArr("queries"),
                repos = readArr("repos"),
                streams = readArr("streams")
            )
        } catch (e: Exception) {
            NetworkResolver.log("Ошибка разбора CONFIG в скрипте: ${e.message}")
            RuntimeConfig(80, 200, 6000, emptyList(), emptyList(), emptyList())
        }
    }
    private val ghWeb = "https://" + listOf("github", "com").joinToString(".")
    private val ghApi = "https://" + listOf("api", "github", "com").joinToString(".")
    private val ghRaw = "https://" + listOf("raw", "githubusercontent", "com").joinToString(".")
    private val ghCdn = "https://" + listOf("gcore", "jsdelivr", "net").joinToString(".") + "/gh"
    private val gistWeb = "https://" + listOf("gist", "github", "com").joinToString(".")
    private val gitlabApi = "https://" + listOf("gitlab", "com").joinToString(".") + "/api/v4/projects"
    private val linkRegex = Regex("""(vless|hysteria2|hy2|trojan)://[^\s"'<>]+""")

    fun startScan(targetSpeedMbps: Float, scope: CoroutineScope) {
        if (_isScanning.value) return
        scope.launch(Dispatchers.IO) {
            _isScanning.value = true
            _buckets.value = emptyList()
            _statusText.value = "Исполнение внешнего модуля поиска..."

            val scriptCode = getScriptText()
            val cfg = evaluateScriptConfig(scriptCode)
            NetworkResolver.log("Модуль [${getActiveScriptName()}]: ${cfg.streams.size} потоков, ${cfg.repos.size} репо, ${cfg.queries.size} запросов (${cfg.workers} воркеров)")

            val testQueue = Channel<SpeedAndTunnelTester.RawNodeCandidate>(capacity = cfg.maxQueue)
            val seenNodes = ConcurrentHashMap.newKeySet<String>()
            val foundNodes = ConcurrentHashMap<String, VpnNode>()
            val visitedUrls = ConcurrentHashMap.newKeySet<String>()
            val queuedCounter = AtomicInteger(0)
            val filesProcessed = AtomicInteger(0)

            fun streamSubscriptionFile(url: String, label: String = "", limit: Int = cfg.maxPerFile) {
                if (!visitedUrls.add(url)) return
                var addedFromFile = 0
                val success = NetworkResolver.streamLinesWithMirrors(url) { line ->
                    if (addedFromFile >= limit || queuedCounter.get() >= cfg.maxQueue) return@streamLinesWithMirrors
                    for (match in linkRegex.findAll(line)) {
                        if (addedFromFile >= limit) break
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
                val workersList = List(cfg.workers) {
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
                workersList.joinAll()
            }

            val scoutJob = launch {
                val discoveredRepos = ConcurrentHashMap.newKeySet<String>()
                discoveredRepos.addAll(cfg.repos)

                coroutineScope {
                    val streamsJob = async {
                        cfg.streams.map { seedUrl -> async { streamSubscriptionFile(seedUrl) } }.awaitAll()
                    }
                    val ghSearchJob = async {
                        cfg.queries.map { query ->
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
                            val gistsJson = NetworkResolver.fetchText("$ghApi/gists/public?per_page=50")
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
                                            streamSubscriptionFile(rawUrl, "Gist")
                                        }
                                    }
                                }
                            }
                        } catch (_: Exception) {}
                        val gistHtml = NetworkResolver.fetchText("$gistWeb/search?q=vless+reality&s=updated")
                        if (gistHtml != null) {
                            extractSubscriptionFileUrls(gistHtml).take(10).map { gistUrl ->
                                async { streamSubscriptionFile(gistUrl, "GistWeb") }
                            }.awaitAll()
                        }
                    }
                    val gitlabJob = async {
                        try {
                            val glJson = NetworkResolver.fetchText("$gitlabApi?search=v2ray&order_by=last_activity_at&per_page=10")
                            if (glJson != null) {
                                val regexWeb = Regex(""""web_url":"(https://[^"]+)"""")
                                regexWeb.findAll(glJson).take(8).forEach { m ->
                                    val projectUrl = m.groupValues.drop(1).firstOrNull() ?: ""
                                    if (projectUrl.isNotBlank()) {
                                        streamSubscriptionFile("$projectUrl/-/raw/main/sub.txt", "GitLab")
                                        streamSubscriptionFile("$projectUrl/-/raw/main/README.md", "GitLab")
                                    }
                                }
                            }
                        } catch (_: Exception) {}
                    }
                    awaitAll(streamsJob, ghSearchJob, gistApiJob, gitlabJob)
                }

                NetworkResolver.log("Разведка нашла ${discoveredRepos.size} активных баз. Читаем README...")

                coroutineScope {
                    discoveredRepos.take(45).map { repo ->
                        async {
                            val readmeText = NetworkResolver.fetchText("$ghCdn/$repo@main/README.md")
                                ?: NetworkResolver.fetchText("$ghCdn/$repo@master/README.md")
                                ?: NetworkResolver.fetchText("$ghRaw/$repo/main/README.md")

                            if (readmeText != null) {
                                val extractedSubs = extractSubscriptionFileUrls(readmeText)
                                if (extractedSubs.isNotEmpty()) {
                                    extractedSubs.take(10).map { subUrl ->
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
