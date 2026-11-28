package com.scout.v2ray.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.dnsoverhttps.DnsOverHttps
import java.net.InetAddress
import java.util.concurrent.TimeUnit

object NetworkResolver {
    private val sharedPool = ConnectionPool(10, 30, TimeUnit.SECONDS)

    private val baseClient = OkHttpClient.Builder()
        .connectionPool(sharedPool)
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    // Резервный DoH через Google (dns.google работает по 8.8.8.8 без привязки к 1.1.1.1)
    private val googleDoh = DnsOverHttps.Builder()
        .client(baseClient)
        .url("https://dns.google".toHttpUrl())
        .bootstrapDnsHosts(
            InetAddress.getByName("8.8.8.8"),
            InetAddress.getByName("8.8.4.4")
        )
        .build()

    // Гибридный DNS: сначала системный DNS текущей сети (Wi-Fi/4G), при сбое -> Google DoH
    private val adaptiveDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            return try {
                Dns.SYSTEM.lookup(hostname)
            } catch (_: Exception) {
                googleDoh.lookup(hostname)
            }
        }
    }

    val smartClient: OkHttpClient = baseClient.newBuilder()
        .dns(adaptiveDns)
        .followRedirects(true)
        .build()

    // Слушатель смены сетей: сбрасывает залипшие сокеты при переключении Wi-Fi <-> 4G или смене роутера
    fun registerNetworkWatcher(context: Context) {
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    sharedPool.evictAll()
                }

                override fun onLost(network: Network) {
                    sharedPool.evictAll()
                }

                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    // Сеть сменила транспорт (например, Wi-Fi -> Cellular)
                }
            })
        } catch (_: Exception) {
        }
    }

    // Скачивание без VPN: сначала бьем в незаблокированные в РФ CDN-зеркала (Gcore/jsDelivr)
    fun fetchWithMirrors(originalUrl: String): String? {
        val candidates = buildMirrorList(originalUrl)
        for (url in candidates) {
            try {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "Mozilla/5.0 (Linux; Android 16; Mobile) AppleWebKit/537.36")
                    .header("Cache-Control", "no-cache")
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
                // Мгновенный переход к следующему зеркалу без зависания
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
                // Зеркала Gcore и jsDelivr доступны из РФ напрямую без VPN
                list.add("https://jsdelivr.net")
                list.add("https://jsdelivr.net")
                list.add("https://jsdelivr.net")
            }
        }
        // Прямой адрес ставим последним на случай, если VPN уже включен
        list.add(url)
        return list
    }
}
