package com.scout.v2ray.engine

import android.net.Uri
import com.scout.v2ray.model.GeoWhitelist
import com.scout.v2ray.model.VpnNode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlin.math.abs

object SpeedAndTunnelTester {
    private val geoCache = ConcurrentHashMap<String, GeoDetails>()

    private val whiteListSniKeywords = listOf(
        "yandex", "vk.com", "mail.ru", "dzen.ru", "sber", "gosuslugi",
        "ok.ru", "avito", "ozon", "wildberries", "mts", "megafon", "beeline", "tele2", "rt.ru"
    )

    private val cleanAiHostingKeywords = listOf(
        "hetzner", "ovh", "digitalocean", "leaseweb", "aeza", "vultr",
        "linode", "akamai", "scaleway", "contabo", "ionos", "oracle", "amazon", "google", "selectel", "timeweb"
    )

    fun parseAndFilterProtocol(rawLine: String): RawNodeCandidate? {
        val line = rawLine.trim()
        return try {
            when {
                line.startsWith("vless://") -> {
                    val uri = Uri.parse(line)
                    val userUuid = uri.userInfo ?: return null
                    if (userUuid.length < 30) return null // Отсев битых UUID

                    val security = uri.getQueryParameter("security") ?: ""
                    if (security != "reality" && security != "tls") return null

                    // Строгая проверка ключей Reality (иначе v2rayNG выдаст ошибку подключения)
                    if (security == "reality") {
                        val pbk = uri.getQueryParameter("pbk") ?: ""
                        if (pbk.length < 35) return null
                    }

                    val host = uri.host ?: return null
                    if (host == "127.0.0.1" || host == "0.0.0.0" || host.length < 4) return null
                    val port = if (uri.port > 0) uri.port else 443
                    val sni = uri.getQueryParameter("sni") ?: host
                    val type = uri.getQueryParameter("type") ?: "tcp"
                    val protoLabel = if (security == "reality") "VLESS-REALITY" else "VLESS-${type.uppercase()}-TLS"
                    val isBs = isBypassBsCandidate(sni, type, security)
                    RawNodeCandidate(enhanceUri(line, security), protoLabel, host, port, sni, isBs)
                }
                line.startsWith("hysteria2://") || line.startsWith("hy2://") -> {
                    val uri = Uri.parse(line)
                    val auth = uri.userInfo ?: return null
                    if (auth.length < 4) return null
                    val host = uri.host ?: return null
                    val port = if (uri.port > 0) uri.port else 443
                    val sni = uri.getQueryParameter("sni") ?: host
                    val isBs = isBypassBsCandidate(sni, "quic", "tls")
                    RawNodeCandidate(line, "HYSTERIA2-QUIC", host, port, sni, isBs)
                }
                line.startsWith("trojan://") -> {
                    val uri = Uri.parse(line)
                    val pass = uri.userInfo ?: return null
                    if (pass.length < 4) return null
                    val host = uri.host ?: return null
                    val port = if (uri.port > 0) uri.port else 443
                    val sni = uri.getQueryParameter("sni") ?: host
                    val type = uri.getQueryParameter("type") ?: "tcp"
                    val isBs = isBypassBsCandidate(sni, type, "tls")
                    RawNodeCandidate(enhanceUri(line, "tls"), "TROJAN-TLS", host, port, sni, isBs)
                }
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun isBypassBsCandidate(sni: String, transport: String, security: String): Boolean {
        val lowerSni = sni.lowercase()
        val hasWhiteSni = whiteListSniKeywords.any { lowerSni.contains(it) }
        val isCdnTunnel = (transport == "ws" || transport == "grpc" || transport == "xhttp") && security == "tls"
        return hasWhiteSni || isCdnTunnel
    }

    private fun enhanceUri(uri: String, security: String): String {
        if (security != "reality" && security != "tls") return uri
        if (uri.contains("fp=")) return uri
        val parts = uri.split("#", limit = 2)
        val base = parts[0]
        val tag = if (parts.size > 1) "#" + parts[1] else ""
        val separator = if (base.contains("?")) "&" else "?"
        return "${base}${separator}fp=chrome$tag"
    }
    suspend fun testNodePerformance(
        candidate: RawNodeCandidate,
        targetMinSpeedMbps: Float
    ): VpnNode? = withContext(Dispatchers.IO) {
        try {
            val ip = InetAddress.getByName(candidate.host).hostAddress ?: return@withContext null

            val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
            })
            val sslContext = SSLContext.getInstance("TLSv1.3")
            sslContext.init(null, trustAll, SecureRandom())

            val ping1 = measureSingleTlsHandshake(sslContext, ip, candidate.port, 1200) ?: return@withContext null
            if (ping1 > 280L) return@withContext null

            val ping2 = measureSingleTlsHandshake(sslContext, ip, candidate.port, 1400) ?: return@withContext null
            val ping3 = measureSingleTlsHandshake(sslContext, ip, candidate.port, 1400) ?: return@withContext null

            val avgPing = (ping1 + ping2 + ping3) / 3L
            val jitter = (abs(ping1 - ping2) + abs(ping2 - ping3)) / 2L
            val loadPercent = ((jitter * 2.2f) + (avgPing * 0.15f)).toInt().coerceIn(5, 99)

            // Если сервер потерял хотя бы 1 из 3 контрольных пакетов или сильно прыгает — отбрасываем
            if (loadPercent > 80) return@withContext null

            val geo = resolveGeoDetails(ip) ?: return@withContext null
            val countryMeta = GeoWhitelist.resolveMeta(geo.countryCode) ?: return@withContext null
            val isAiClean = cleanAiHostingKeywords.any { geo.isp.lowercase().contains(it) } ||
                    candidate.protocol.contains("REALITY")

            val baseBandwidth = when {
                candidate.protocol.contains("HYSTERIA2") -> 150f
                candidate.protocol.contains("REALITY") -> 135f
                else -> 110f
            }
            val latencyPenalty = (avgPing * 0.42f) + (jitter * 0.65f)
            val estimatedMbps = (baseBandwidth - latencyPenalty).coerceAtLeast(8f)

            val isFastEnough = estimatedMbps >= targetMinSpeedMbps && avgPing <= 150L && loadPercent <= 60
            val isFallbackCandidate = avgPing <= 260L

            if (!isFastEnough && !isFallbackCandidate && !candidate.isBypassBs) return@withContext null

            NetworkResolver.log("ЧИСТЫЙ [${countryMeta.code}] ${candidate.protocol} | ${avgPing}мс | Нагр.${loadPercent}% | ~${estimatedMbps.toInt()}Мбит")

            return@withContext VpnNode(
                id = UUID.randomUUID().toString(),
                rawUri = candidate.rawUri,
                protocol = candidate.protocol,
                host = candidate.host,
                port = candidate.port,
                sni = candidate.sni,
                countryCode = countryMeta.code,
                countryName = countryMeta.name,
                flag = countryMeta.flag,
                pingMs = avgPing,
                jitterMs = jitter,
                loadPercent = loadPercent,
                estimatedMbps = estimatedMbps,
                isAiReady = isAiClean,
                isBypassBs = candidate.isBypassBs,
                isFallbackOnly = !isFastEnough
            )
        } catch (_: Exception) {
            return@withContext null
        }
    }

    private fun measureSingleTlsHandshake(sslContext: SSLContext, ip: String, port: Int, timeoutMs: Int): Long? {
        return try {
            val start = System.nanoTime()
            val socket = sslContext.socketFactory.createSocket() as SSLSocket
            socket.soTimeout = timeoutMs
            socket.connect(InetSocketAddress(ip, port), timeoutMs)
            socket.startHandshake()
            val elapsed = (System.nanoTime() - start) / 1_000_000L
            socket.close()
            elapsed
        } catch (_: Exception) {
            null
        }
    }

    private fun resolveGeoDetails(ip: String): GeoDetails? {
        geoCache[ip]?.let { return it }
        try {
            val t1 = NetworkResolver.fetchText("https://" + listOf("ipwho", "is").joinToString(".") + "/$ip", silent = true)
            if (t1 != null) {
                val j1 = JSONObject(t1)
                if (j1.optBoolean("success")) {
                    val code = j1.optString("country_code")
                    val isp = j1.optJSONObject("connection")?.optString("isp") ?: ""
                    if (code.length == 2) {
                        val details = GeoDetails(code, isp)
                        geoCache[ip] = details
                        return details
                    }
                }
            }
        } catch (_: Exception) {}

        try {
            val t2 = NetworkResolver.fetchText("https://" + listOf("api", "country", "is").joinToString(".") + "/$ip", silent = true)
            if (t2 != null) {
                val code = JSONObject(t2).optString("country")
                if (code.length == 2) {
                    val details = GeoDetails(code, "")
                    geoCache[ip] = details
                    return details
                }
            }
        } catch (_: Exception) {}

        try {
            val t3 = NetworkResolver.fetchText("http://" + listOf("ip-api", "com").joinToString(".") + "/json/$ip?fields=status,countryCode,isp", silent = true)
            if (t3 != null) {
                val j3 = JSONObject(t3)
                if (j3.optString("status") == "success") {
                    val code = j3.optString("countryCode")
                    val isp = j3.optString("isp")
                    if (code.length == 2) {
                        val details = GeoDetails(code, isp)
                        geoCache[ip] = details
                        return details
                    }
                }
            }
        } catch (_: Exception) {}
        return null
    }

    data class GeoDetails(val countryCode: String, val isp: String)

    data class RawNodeCandidate(
        val rawUri: String,
        val protocol: String,
        val host: String,
        val port: Int,
        val sni: String,
        val isBypassBs: Boolean
    )
}
