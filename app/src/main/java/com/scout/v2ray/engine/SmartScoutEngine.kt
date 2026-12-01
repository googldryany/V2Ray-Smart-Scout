package com.scout.v2ray.engine

import android.content.Context
import android.net.Uri
import android.os.Environment
import com.scout.v2ray.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class SmartScoutEngine(private val context: Context) {
    private val prefs = context.getSharedPreferences("scout_local_db_prefs", Context.MODE_PRIVATE)

    private val _buckets = MutableStateFlow<List<CountryBucket>>(emptyList())
    val buckets: StateFlow<List<CountryBucket>> = _buckets

    private val _statusText = MutableStateFlow("Готов к работе с локальной базой")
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

    private val initialTemplateDb = """
        # ЛОКАЛЬНАЯ БАЗА ИСТОЧНИКОВ V2RAY SMART SCOUT
        WORKERS=80
        MAX_PER_FILE=250
        MAX_QUEUE=12000

        QUERY=vless+reality+sub
        QUERY=hysteria2+subscription
        QUERY=v2ray+bypass+russia
        QUERY=vless+workers+sub
        QUERY=v2ray+free+nodes+2026

        REPO=whoahaow/rjsxrd
        REPO=barry-far/V2ray-Configs
        REPO=Epodonios/v2ray-configs
        REPO=yebekhe/TelegramV2rayCollector
        REPO=soroushmirzaei/telegram-configs-collector
        REPO=peasoft/NoMoreWalls
        REPO=mfuu/v2ray
        REPO=Leon406/SubCrawler
        REPO=NiREvil/vless
        REPO=Kwinshadow/TelegramV2rayCollector
        REPO=vpei/Free-Node-Merge
        REPO=ZywChannel/free

        STREAM=$ghCdn/whoahaow/rjsxrd@main/github/v2ray/url
        STREAM=$ghCdn/whoahaow/rjsxrd@main/github/v2ray/bypass
        STREAM=$ghCdn/barry-far/V2ray-Configs@main/Sub1.txt
        STREAM=$ghCdn/barry-far/V2ray-Configs@main/Sub2.txt
        STREAM=$ghCdn/barry-far/V2ray-Configs@main/Splitted-By-Protocol/vless.txt
        STREAM=$ghCdn/barry-far/V2ray-Configs@main/Splitted-By-Protocol/hysteria2.txt
        STREAM=$ghCdn/yebekhe/TelegramV2rayCollector@main/sub/normal/reality
        STREAM=$ghCdn/yebekhe/TelegramV2rayCollector@main/sub/normal/hysteria2
        STREAM=$ghCdn/soroushmirzaei/telegram-configs-collector@main/protocols/reality
        STREAM=$ghCdn/soroushmirzaei/telegram-configs-collector@main/protocols/hysteria
        STREAM=$ghCdn/Surfboardv2ray/TGParse@main/splitted/reality
        STREAM=$ghCdn/Surfboardv2ray/TGParse@main/splitted/hysteria2
        STREAM=$ghCdn/MrMohebi/xray-proxy-grabber-telegram@master/collected-proxies/row-url/all.txt
        STREAM=$ghCdn/ALIILAPRO/v2rayNG-Config@main/sub.txt
        STREAM=$ghCdn/peasoft/NoMoreWalls@master/list_raw.txt
        STREAM=$ghCdn/mfuu/v2ray@master/v2ray
        STREAM=$ghCdn/Pawdroid/Free-servers@main/sub
        STREAM=$ghCdn/freefq/free@master/v2
    """.trimIndent()
    private fun resolvePublicDbFile(): File {
        val docsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
        val appFolder = File(docsDir, "V2RaySmartScout")
        return try {
            if (!appFolder.exists()) appFolder.mkdirs()
            val file = File(appFolder, "sources_db.txt")
            if (!file.exists()) {
                file.writeText(initialTemplateDb)
            }
            file
        } catch (_: Exception) {
            val fallbackFile = File(context.getExternalFilesDir(null) ?: context.filesDir, "sources_db.txt")
            if (!fallbackFile.exists()) fallbackFile.writeText(initialTemplateDb)
            fallbackFile
        }
    }

    init {
        resolvePublicDbFile()
    }

    fun getDatabasePath(): String {
        val customUriStr = prefs.getString("external_db_uri", null)
        return if (!customUriStr.isNullOrBlank()) {
            "Выбранный файл: ${Uri.parse(customUriStr).lastPathSegment ?: customUriStr}"
        } else {
            resolvePublicDbFile().absolutePath
        }
    }

    fun importExternalFileUri(uri: Uri): Boolean {
        return try {
            val content = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            if (!content.isNullOrBlank()) {
                resolvePublicDbFile().writeText(content)
                prefs.edit().putString("external_db_uri", uri.toString()).apply()
                true
            } else false
        } catch (_: Exception) {
            false
        }
    }

    fun getLocalDatabaseText(): String {
        val customUriStr = prefs.getString("external_db_uri", null)
        if (!customUriStr.isNullOrBlank()) {
            try {
                val fresh = context.contentResolver.openInputStream(Uri.parse(customUriStr))?.bufferedReader()?.use { it.readText() }
                if (!fresh.isNullOrBlank()) return fresh
            } catch (_: Exception) {}
        }
        val f = resolvePublicDbFile()
        return if (f.exists()) f.readText() else initialTemplateDb
    }

    fun saveLocalDatabaseText(rawText: String) {
        prefs.edit().remove("external_db_uri").apply()
        resolvePublicDbFile().writeText(rawText.trim())
    }

    private data class ParsedDatabase(
        val workers: Int,
        val maxPerFile: Int,
        val maxQueue: Int,
        val queries: List<String>,
        val repos: List<String>,
        val streams: List<String>
    )

    private fun parseLocalDatabase(): ParsedDatabase {
        val localText = getLocalDatabaseText()
        val lines = localText.lines()
            .map { it.trim() }
            .filter { it.isNotBlank() && !it.startsWith("#") }

        var workers = 80
        var maxPerFile = 250
        var maxQueue = 12000
        val queries = linkedSetOf<String>()
        val repos = linkedSetOf<String>()
        val streams = linkedSetOf<String>()

        for (line in lines) {
            when {
                line.startsWith("WORKERS=", true) ->
                    workers = line.substringAfter("=").trim().toIntOrNull()?.coerceIn(10, 150) ?: workers
                line.startsWith("MAX_PER_FILE=", true) ->
                    maxPerFile = line.substringAfter("=").trim().toIntOrNull()?.coerceIn(50, 2000) ?: maxPerFile
                line.startsWith("MAX_QUEUE=", true) ->
                    maxQueue = line.substringAfter("=").trim().toIntOrNull()?.coerceIn(500, 30000) ?: maxQueue
                line.startsWith("QUERY=", true) ->
                    queries.add(line.substringAfter("=").trim())
                line.startsWith("REPO=", true) ->
                    repos.add(line.substringAfter("=").trim())
                line.startsWith("STREAM=", true) ->
                    streams.add(line.substringAfter("=").trim())
                line.startsWith("http://") || line.startsWith("https://") ->
                    streams.add(line)
                line.contains("/") && !line.contains(" ") ->
                    repos.add(line)
            }
        }
        return ParsedDatabase(workers, maxPerFile, maxQueue, queries.toList(), repos.toList(), streams.toList())
    }
    fun startScan(targetSpeedMbps: Float, scope: CoroutineScope) {
        if (_isScanning.value) return
        scope.launch(Dispatchers.IO) {
            _isScanning.value = true
            _buckets.value = emptyList()
            _statusText.value = "Чтение локального файла базы..."

            val db = parseLocalDatabase()
            NetworkResolver.log("Файл прочитан: ${db.streams.size} потоков, ${db.repos.size} репо, ${db.queries.size} запросов (${db.workers} воркеров)")

            val testQueue = Channel<SpeedAndTunnelTester.RawNodeCandidate>(capacity = db.maxQueue)
            val seenNodes = ConcurrentHashMap.newKeySet<String>()
            val foundNodes = ConcurrentHashMap<String, VpnNode>()
            val visitedUrls = ConcurrentHashMap.newKeySet<String>()
            val queuedCounter = AtomicInteger(0)
            val filesProcessed = AtomicInteger(0)

            fun streamSubscriptionFile(url: String, label: String = "", limit: Int = db.maxPerFile) {
                if (!visitedUrls.add(url)) return
                var addedFromFile = 0
                val success = NetworkResolver.streamLinesWithMirrors(url) { line ->
                    if (addedFromFile >= limit || queuedCounter.get() >= db.maxQueue) return@streamLinesWithMirrors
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
                val workersList = List(db.workers) {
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
                discoveredRepos.addAll(db.repos)

                coroutineScope {
                    val streamsJob = async {
                        db.streams.map { seedUrl -> async { streamSubscriptionFile(seedUrl) } }.awaitAll()
                    }
                    val ghSearchJob = async {
                        db.queries.map { query ->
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
