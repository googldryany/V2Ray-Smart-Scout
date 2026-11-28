package com.scout.v2ray.engine

import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.dnsoverhttps.DnsOverHttps
import java.net.InetAddress
import java.util.concurrent.TimeUnit

object NetworkResolver {
    private val bootstrapClient = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(7, TimeUnit.SECONDS)
        .build()

    // Резервный DoH через AdGuard (стабильно работает в РФ без блокировок)
    private val adguardDoh = DnsOverHttps.Builder()
        .client(bootstrapClient)
        .url("https://adguard-dns.com".toHttpUrl())
        .bootstrapDnsHosts(
            InetAddress.getByName("94.140.14.14"),
            InetAddress.getByName("94.140.15.15")
        )
        .build()

    // Гибридный DNS: пробует AdGuard DoH -> при сбое мгновенно берет системный DNS роутера
    private val resilientDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            return try {
                adguardDoh.lookup(hostname)
            } catch (_: Exception) {
                Dns.SYSTEM.lookup(hostname)
            }
        }
    }

    val smartClient: OkHttpClient = bootstrapClient.newBuilder()
        .dns(resilientDns)
        .followRedirects(true)
        .build()

    // Каскадное скачивание через Gcore/Fastly CDN зеркала (проходят без VPN)
    fun fetchWithMirrors(originalUrl: String): String? {
        val candidates = buildMirrorList(originalUrl)
        for (url in candidates) {
            try {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "Mozilla/5.0 (Linux; Android 16) AppleWebKit/537.36")
                    .build()
                smartClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val body = resp.body?.string()
                        if (!body.isNullOrBlank() && body.length > 40) {
                            return body
                        }
                    }
                }
            } catch (_: Exception) {
                // Идем к следующему зеркалу
            }
        }
        return null
    }

    private fun buildMirrorList(url: String): List<String> {
        val list = mutableListOf<String>()
        if (url.contains("://githubusercontent.com")) {
            val path = url.substringAfter("://githubusercontent.com")
            val parts = path.split("/", limit = 4)
            if (parts.size == 4) {
                val (user, repo, branch, file) = parts
                // Gcore и jsDelivr ставим ПЕРВЫМИ, так как они открываются из РФ быстрее всего
                list.add("https://jsdelivr.net")
                list.add("https://jsdelivr.net")
                list.add("https://jsdelivr.net")
            }
        }
        list.add(url)
        return list
    }
}
