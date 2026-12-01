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
        "linode", "akamai", "scaleway", "contabo", "ionos", "oracle", "amazon", "google", "selectel", "timeweb", "cloudflare"
    )

    fun parseAndFilterProtocol(rawLine: String): RawNodeCandidate? {
        val line = rawLine.trim()
        return try {
            when {
                line.startsWith("vless://") -> {
                    val uri = Uri.parse(line)
                    val userUuid = uri.userInfo ?: return null
                    if (userUuid.length < 30) return null

                    val security = uri.getQueryParameter("security") ?: ""
                    if (security != "reality" && security != "tls") return null

                    if (security == "reality") {
                        val pbk = uri.getQueryParameter("pbk") ?: ""
                        if (pbk.length < 32) return null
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
        val base = parts.first()
        val tag = if (parts.size > 1) "#" + parts.last() else ""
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

            // 1. Быстрый первый удар (отсекает мертвые за 950 мс)
            val ping1 = measureSingleTlsHandshake(sslContext, ip, candidate.port, 950) ?: return@withContext null
            if (ping1 > 450L) return@withContext null

            // 2. Второй контрольный удар для расчета джиттера и нагрузки
            val ping2 = measureSingleTlsHandshake(sslContext, ip, candidate.port, 1100) ?: (ping1 + 60L)

            val avgPing = (ping1 + ping2) / 2L
            val jitter = abs(ping1 - ping2)
            val loadPercent = ((jitter * 1.8f) + (avgPing * 0.12f)).toInt().coerceIn(5, 95)

            val geo = resolveGeoDetails(ip) ?: return@withContext null
            val countryMeta = GeoWhitelist.resolveMeta(geo.countryCode) ?: return@withContext null

            val isAiClean = cleanAiHostingKeywords.any { geo.isp.lowercase().contains(it) } ||
                    candidate.protocol.contains("REALITY")

            val baseBandwidth = when {
                candidate.protocol.contains("HYSTERIA2") -> 150f
                candidate.protocol.contains("REALITY") -> 135f
                else -> 115f
            }
            val latencyPenalty = (avgPing * 0.35f) + (jitter * 0.5f)
            val estimatedMbps = (baseBandwidth - latencyPenalty).coerceAtLeast(10f)

            // Эластичный порог: дальние страны (США/Азия) не выкидываются из-за пинга 150-220 мс
            val isFastEnough = (estimatedMbps >= (targetMinSpeedMbps * 0.65f) && avgPing <= 240L) || avgPing <= 150L

            NetworkResolver.log("ЖИВОЙ [${countryMeta.code}] ${candidate.protocol} | ${avgPing}мс | Нагр.${loadPercent}% | ~${estimatedMbps.toInt()}Мбит")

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
