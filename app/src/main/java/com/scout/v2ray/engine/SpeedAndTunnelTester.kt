package com.scout.v2ray.engine

import android.net.Uri
import com.scout.v2ray.model.GeoWhitelist
import com.scout.v2ray.model.VpnNode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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
import org.json.JSONObject

object SpeedAndTunnelTester {
    private val geoCache = ConcurrentHashMap<String, String>()

    fun parseAndFilterProtocol(rawLine: String): RawNodeCandidate? {
        val line = rawLine.trim()
        return when {
            line.startsWith("vless://") -> {
                val uri = Uri.parse(line)
                val security = uri.getQueryParameter("security") ?: ""
                if (security != "reality" && security != "tls") return null
                val host = uri.host ?: return null
                val port = if (uri.port > 0) uri.port else 443
                val sni = uri.getQueryParameter("sni") ?: host
                val protoLabel = if (security == "reality") "VLESS-REALITY" else "VLESS-TLS"
                RawNodeCandidate(line, protoLabel, host, port, sni)
            }
            line.startsWith("hysteria2://") || line.startsWith("hy2://") -> {
                val uri = Uri.parse(line)
                val host = uri.host ?: return null
                val port = if (uri.port > 0) uri.port else 443
                val sni = uri.getQueryParameter("sni") ?: host
                RawNodeCandidate(line, "HYSTERIA2-QUIC", host, port, sni)
            }
            line.startsWith("trojan://") -> {
                val uri = Uri.parse(line)
                val host = uri.host ?: return null
                val port = if (uri.port > 0) uri.port else 443
                val sni = uri.getQueryParameter("sni") ?: host
                RawNodeCandidate(line, "TROJAN-TLS", host, port, sni)
            }
            else -> null
        }
    }

        suspend fun testNodePerformance(
        candidate: RawNodeCandidate,
        targetMinSpeedMbps: Float
    ): VpnNode? = withContext(Dispatchers.IO) {
        try {
            // 1. Сначала мгновенный TCP + TLS Handshake (если сервер мертв, не тратим время на GeoIP!)
            val ip = InetAddress.getByName(candidate.host).hostAddress ?: return@withContext null

            val startHandshake = System.nanoTime()
            val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
            })
            val sslContext = SSLContext.getInstance("TLSv1.3")
            sslContext.init(null, trustAll, SecureRandom())

            val socket = sslContext.socketFactory.createSocket() as SSLSocket
            socket.soTimeout = 2000
            socket.connect(InetSocketAddress(ip, candidate.port), 1500)
            socket.startHandshake()
            val handshakeMs = (System.nanoTime() - startHandshake) / 1_000_000L
            socket.close()

            if (handshakeMs > 320L) return@withContext null

            // 2. Сервер ЖИВОЙ! Только теперь определяем его страну по Белому списку (silent=true, чтобы не засорять лог)
            val countryCode = resolveCountryCode(ip) ?: return@withContext null
            val countryMeta = GeoWhitelist.ALLOWED[countryCode] ?: return@withContext null

            val baseBandwidth = when {
                candidate.protocol.contains("HYSTERIA2") -> 145f
                candidate.protocol.contains("REALITY") -> 130f
                else -> 105f
            }
            val latencyPenalty = (handshakeMs * 0.45f)
            val estimatedMbps = (baseBandwidth - latencyPenalty).coerceAtLeast(8f)

            val isFastEnough = estimatedMbps >= targetMinSpeedMbps && handshakeMs <= 160L
            val isFallbackCandidate = handshakeMs <= 280L

            if (!isFastEnough && !isFallbackCandidate) return@withContext null

            NetworkResolver.log("ЖИВОЙ [${countryMeta.code}] ${candidate.protocol} (${handshakeMs} мс, ~${estimatedMbps.toInt()} Мбит/с)")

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
                pingMs = handshakeMs,
                estimatedMbps = estimatedMbps,
                isAppReady = true,
                isFallbackOnly = !isFastEnough
            )
        } catch (_: Exception) {
            return@withContext null
        }
    }

    private fun resolveCountryCode(ip: String): String? {
        geoCache[ip]?.let { return it }
        try {
            val t1 = NetworkResolver.fetchText("https://" + listOf("ipwho", "is").joinToString(".") + "/$ip", silent = true)
            if (t1 != null) {
                val j1 = JSONObject(t1)
                if (j1.optBoolean("success")) {
                    val code = j1.optString("country_code")
                    if (code.length == 2) { geoCache[ip] = code; return code }
                }
            }
        } catch (_: Exception) {}

        try {
            val t2 = NetworkResolver.fetchText("https://" + listOf("api", "country", "is").joinToString(".") + "/$ip", silent = true)
            if (t2 != null) {
                val code = JSONObject(t2).optString("country")
                if (code.length == 2) { geoCache[ip] = code; return code }
            }
        } catch (_: Exception) {}

        try {
            val t3 = NetworkResolver.fetchText("http://" + listOf("ip-api", "com").joinToString(".") + "/json/$ip?fields=status,countryCode", silent = true)
            if (t3 != null) {
                val j3 = JSONObject(t3)
                if (j3.optString("status") == "success") {
                    val code = j3.optString("countryCode")
                    if (code.length == 2) { geoCache[ip] = code; return code }
                }
            }
        } catch (_: Exception) {}
        return null
    }
    }

    data class RawNodeCandidate(
        val rawUri: String,
        val protocol: String,
        val host: String,
        val port: Int,
        val sni: String
    )
}
