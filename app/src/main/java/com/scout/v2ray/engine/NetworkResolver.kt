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

    // Лимит на один поток: 500 МБ (построчно, без загрузки всего файла в ОЗУ)
    private const val MAX_STREAM_BYTES = 500L * 1024L * 1024L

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
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }
        fun fetchText(url: String, silent: Boolean = false): String? {
        val client = buildFreshBrowserClient()
        for (targetUrl in buildMirrorList(url)) {
            val shortName = targetUrl.substringAfter("://").take(45)
            try {
                val req = Request.Builder()
                    .url(targetUrl)
                    .header("User-Agent", "Mozilla/5.0 (Linux; Android 16; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36")
                    .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,text/plain;q=0.8,*/*;q=0.7")
                    .header("Accept-Language", "ru-RU,ru;q=0.9,en-US;q=0.8,en;q=0.7")
                    .header("Cache-Control", "no-cache")
                    .build()

                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val body = resp.body?.string() ?: ""
                        if (body.length > 20) {
                            if (!silent) log("OK (${resp.code}) [$shortName...] -> ${body.length} байт")
                            return body
                        }
                    } else {
                        if (!silent) log("HTTP ${resp.code} [$shortName...]")
                    }
                }
            } catch (e: Exception) {
                if (!silent) log("СБОЙ [${e.javaClass.simpleName}] -> $shortName...")
            }
        }
        return null
    }

    // Потоковое чтение тяжелых списков до 500 МБ построчно (защита от OutOfMemoryError)
    fun streamLinesWithMirrors(url: String, onLine: (String) -> Unit): Boolean {
        val client = buildFreshBrowserClient()
        for (targetUrl in buildMirrorList(url)) {
            val shortName = targetUrl.substringAfter("://").take(45)
            try {
                val req = Request.Builder()
                    .url(targetUrl)
                    .header("User-Agent", "Mozilla/5.0 (Linux; Android 16; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36")
                    .header("Accept", "text/plain,*/*")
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
                            if (bytesRead > MAX_STREAM_BYTES) {
                                log("Достигнут лимит 500 МБ на [$shortName...], поток закрыт")
                                break
                            }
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
                        log("Поток завершен [$shortName...] -> прочитано ${bytesRead / 1024} КБ")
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
                val cdn = listOf("cdn", "jsdelivr", "net").joinToString(".")
                list.add("https://$gcore/gh/$user/$repo@$branch/$file")
                list.add("https://$cdn/gh/$user/$repo@$branch/$file")
            }
        }
        return list
    }
}
