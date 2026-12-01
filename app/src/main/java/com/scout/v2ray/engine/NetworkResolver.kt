package com.scout.v2ray.engine

import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.InetAddress
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

object NetworkResolver {
    private val allLogsBuffer = CopyOnWriteArrayList<String>()
    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs

    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    private const val MAX_STREAM_BYTES = 100L * 1024L * 1024L

    fun log(msg: String) {
        val entry = "[${timeFormat.format(Date())}] $msg"
        allLogsBuffer.add(entry)
        _logs.value = allLogsBuffer.toList()
    }

    fun getFullLogText(): String = allLogsBuffer.joinToString("\n")

    fun clearLogs() {
        allLogsBuffer.clear()
        _logs.value = emptyList()
    }

    private fun buildFreshBrowserClient(): OkHttpClient {
        val ipv4Dns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                val all = Dns.SYSTEM.lookup(hostname)
                val v4 = all.filterIsInstance<Inet4Address>()
                return v4.ifEmpty { all }
            }
        }

        return OkHttpClient.Builder()
            .connectionPool(ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
            .dns(ipv4Dns)
            .connectTimeout(2500, TimeUnit.MILLISECONDS)
            .readTimeout(6000, TimeUnit.MILLISECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    fun fetchText(url: String, silent: Boolean = false): String? {
        val client = buildFreshBrowserClient()
        for (targetUrl in buildMirrorList(url)) {
            val shortName = targetUrl.substringAfter("://").take(42)
            try {
                val req = Request.Builder()
                    .url(targetUrl)
                    .header("User-Agent", "Mozilla/5.0 (Linux; Android 16; K) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36")
                    .header("Cache-Control", "no-cache")
                    .build()

                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val body = resp.body?.string() ?: ""
                        if (body.length > 20) {
                            if (!silent) log("OK (${resp.code}) [$shortName...] -> ${body.length} байт")
                            return body
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
        return null
    }

    fun streamLinesWithMirrors(url: String, onLine: (String) -> Unit): Boolean {
        val client = buildFreshBrowserClient()
        for (targetUrl in buildMirrorList(url)) {
            val shortName = targetUrl.substringAfter("://").take(42)
            try {
                val req = Request.Builder()
                    .url(targetUrl)
                    .header("User-Agent", "Mozilla/5.0 (Linux; Android 16; K) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36")
                    .header("Cache-Control", "no-cache")
                    .build()

                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val stream = resp.body?.byteStream() ?: return@use
                        val reader = BufferedReader(InputStreamReader(stream, Charsets.UTF_8), 32 * 1024)
                        var bytesRead = 0L
                        var line: String?
                        while (reader.readLine().also { line = it } != null) {
                            val current = line ?: continue
                            bytesRead += current.length
                            if (bytesRead > MAX_STREAM_BYTES) break
                            if (current.isNotBlank()) {
                                if (!current.contains("://") && current.length in 60..2000 && !current.contains("<")) {
                                    try {
                                        val decoded = String(Base64.decode(current.trim(), Base64.DEFAULT))
                                        decoded.lines().forEach { onLine(it) }
                                    } catch (_: Exception) {
                                        onLine(current)
                                    }
                                } else {
                                    onLine(current)
                                }
                            }
                        }
                        log("Поток [$shortName...] -> ${bytesRead / 1024} КБ")
                        return true
                    }
                }
            } catch (_: Exception) {
            }
        }
        return false
    }

    private fun buildMirrorList(url: String): List<String> {
        val list = mutableListOf(url)
        if (url.contains("://githubusercontent.com")) {
            val path = url.substringAfter("://githubusercontent.com")
            val parts = path.split("/", limit = 4)
            if (parts.size == 4) {
                val (user, repo, branch, file) = parts
                val gcore = listOf("gcore", "jsdelivr", "net").joinToString(".")
                list.add("https://$gcore/gh/$user/$repo@$branch/$file")
            }
        }
        return list
    }
}
