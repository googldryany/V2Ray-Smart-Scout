package com.scout.v2ray.engine

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.dnsoverhttps.DnsOverHttps
import java.net.InetAddress
import java.util.concurrent.TimeUnit

object NetworkResolver {
    private val bootstrapClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    // Встроенный DNS-over-HTTPS для обхода подмены DNS провайдером
    private val dohDns = DnsOverHttps.Builder()
        .client(bootstrapClient)
        .url("https://1.1.1".toHttpUrl())
        .bootstrapDnsHosts(InetAddress.getByName("1.1.1.1"), InetAddress.getByName("8.8.8.8"))
        .build()

    val smartClient: OkHttpClient = bootstrapClient.newBuilder()
        .dns(dohDns)
        .followRedirects(true)
        .build()

    // Каскадное скачивание: если прямой GitHub заблокирован или 404 -> пробуем CDN зеркало jsDelivr
    fun fetchWithMirrors(originalUrl: String): String? {
        val candidates = buildMirrorList(originalUrl)
        for (url in candidates) {
            try {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "Mozilla/5.0 (Android 16; Mobile)")
                    .build()
                smartClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val body = resp.body?.string()
                        if (!body.isNullOrBlank() && body.length > 50) {
                            return body
                        }
                    }
                }
            } catch (_: Exception) {
                // Переходим к следующему зеркалу
            }
        }
        return null
    }

    private fun buildMirrorList(url: String): List<String> {
        val list = mutableListOf(url)
        // Автоматическая генерация CDN-зеркала для GitHub Raw
        if (url.contains("://githubusercontent.com")) {
            val path = url.substringAfter("://githubusercontent.com")
            val parts = path.split("/", limit = 4)
            if (parts.size == 4) {
                val (user, repo, branch, file) = parts
                list.add("https://jsdelivr.net")
                list.add("https://jsdelivr.net")
            }
        }
        return list
    }
}
