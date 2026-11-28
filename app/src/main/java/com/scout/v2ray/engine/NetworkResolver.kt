package com.scout.v2ray.engine

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.Inet4Address
import java.net.InetAddress
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

object NetworkResolver {
    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs

    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    fun log(msg: String) {
        val entry = "[${timeFormat.format(Date())}] $msg"
        _logs.value = (_logs.value + entry).takeLast(120)
    }

    fun clearLogs() {
        _logs.value = emptyList()
    }

    // Создает абсолютно чистый клиент под текущую активную сеть (не зависит от смены MAC, IP, Wi-Fi или 4G)
    private fun buildFreshBrowserClient(): OkHttpClient {
        val ipv4Dns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                val all = Dns.SYSTEM.lookup(hostname)
                val v4 = all.filterIsInstance<Inet4Address>()
                return v4.ifEmpty { all }
            }
        }

        return OkHttpClient.Builder()
            .connectionPool(ConnectionPool(0, 1, TimeUnit.MILLISECONDS)) // Никаких залипших сокетов от старых сетей
            .dns(ipv4Dns)
            .connectTimeout(7, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    fun fetchText(url: String): String? {
        val client = buildFreshBrowserClient()
        for (targetUrl in buildMirrorList(url)) {
            val shortName = targetUrl.substringAfter("://").take(42)
            try {
                // Полный набор заголовков реального Chrome, чтобы GitHub и CDN не отбивали запрос
                val req = Request.Builder()
                    .url(targetUrl)
                    .header("User-Agent", "Mozilla/5.0 (Linux; Android 16; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36")
                    .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,text/plain;q=0.8,*/*;q=0.7")
                    .header("Accept-Language", "ru-RU,ru;q=0.9,en-US;q=0.8,en;q=0.7")
                    .header("Sec-Ch-Ua", "\"Chromium\";v=\"131\", \"Not_A Brand\";v=\"24\"")
                    .header("Sec-Ch-Ua-Mobile", "?1")
                    .header("Sec-Ch-Ua-Platform", "\"Android\"")
                    .header("Sec-Fetch-Dest", "document")
                    .header("Sec-Fetch-Mode", "navigate")
                    .header("Sec-Fetch-Site", "none")
                    .header("Cache-Control", "no-cache")
                    .build()

                client.newCall(req).execute().use { resp ->
                    val code = resp.code
                    if (resp.isSuccessful) {
                        val body = resp.body?.string() ?: ""
                        if (body.length > 30) {
                            log("OK ($code) [$shortName...] -> ${body.length} байт")
                            return body
                        } else {
                            log("ПУСТО ($code) [$shortName...]")
                        }
                    } else {
                        log("ОТКАЗ HTTP $code [$shortName...]")
                    }
                }
            } catch (e: Exception) {
                log("СБОЙ [${e.javaClass.simpleName}: ${e.message?.take(45)}] -> $shortName...")
            }
        }
        return null
    }

    private fun buildMirrorList(url: String): List<String> {
        val list = mutableListOf(url) // Сначала прямой URL (раз в браузере он открывается мгновенно)
        if (url.contains("://githubusercontent.com")) {
            val path = url.substringAfter("://githubusercontent.com")
            val parts = path.split("/", limit = 4)
            if (parts.size == 4) {
                val (user, repo, branch, file) = parts
                list.add("https://jsdelivr.net")
                list.add("https://jsdelivr.net")
                list.add("https://jsdelivr.net")
            }
        }
        return list
    }
}
