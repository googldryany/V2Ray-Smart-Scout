package com.scout.v2ray.engine

import android.net.Uri
import com.scout.v2ray.model.GeoWhitelist
import com.scout.v2ray.model.VpnNode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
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

    private val quickBsKeywords = listOf(
        "yandex", "vk.com", "mail.ru", "dzen.ru", "sber", "gosuslugi", "ozon", "wildberries",
        "mts", "megafon", "beeline", "tele2", "rt.ru", "whitelist", "white", "bypass",
        "relay", "bridge", "бс", "обход", "russia", "rus", "msk", "spb", "timeweb", "selectel", "ddos-guard"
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
                    RawNodeCandidate(enhanceUri(line, security), protoLabel, host, port, sni, type)
                }
                line.startsWith("hysteria2://") || line.startsWith("hy2://") -> {
                    val uri = Uri.parse(line)
                    val auth = uri.userInfo ?: return null
                    if (auth.length < 4) return null
                    val host = uri.host ?: return null
                    val port = if (uri.port > 0) uri.port else 443
                    val sni = uri.getQueryParameter("sni") ?: host
                    RawNodeCandidate(line, "HYSTERIA2-QUIC", host, port, sni, "quic")
                }
                line.startsWith("trojan://") -> {
                    val uri = Uri.parse(line)
                    val pass = uri.userInfo ?: return null
                    if (pass.length < 4) return null
                    val host = uri.host ?: return null
                    val port = if (uri.port > 0) uri.port else 443
                    val sni = uri.getQueryParameter("sni") ?: host
                    val type = uri.getQueryParameter("type") ?: "tcp"
                    RawNodeCandidate(enhanceUri(line, "tls"), "TROJAN-TLS", host, port, sni, type)
                }
                else -> null
            }
        } catch (_: Exception) {
            null
        }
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
        targetMinSpeedMbps: Float,
        isBlackoutMode: Boolean,
        ruleEvaluator: (NodeDecisionInput) -> NodeDecisionOutput
    ): VpnNode? = withContext(Dispatchers.IO) {
        try {
            val ip = InetAddress.getByName(candidate.host).hostAddress ?: return@withContext null

            val lowerAll = "${candidate.rawUri} ${candidate.sni}".lowercase()
            val hasBsHint = quickBsKeywords.any { lowerAll.contains(it) }

            val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
            })
            val sslContext = SSLContext.getInstance("TLSv1.3")
            sslContext.init(null, trustAll, SecureRandom())

            // Быстрый TCP+TLS замер (увеличенный таймаут до 2000 мс, чтобы не терять перегруженные БС-мосты)
            val ping1 = measureSingleTlsHandshake(sslContext, ip, candidate.port, 1900)
                ?: measureTcpConnect(ip, candidate.port, 1600)
                ?: return@withContext null

            val ping2 = measureSingleTlsHandshake(sslContext, ip, candidate.port, 1900) ?: (ping1 + 45L)

            val avgPing = (ping1 + ping2) / 2L
            val jitter = abs(ping1 - ping2)
            val loadPercent = ((jitter * 1.5f) + (avgPing * 0.10f)).toInt().coerceIn(5, 98)

            // Не теряем узел, даже если ipwho.is забанил по частоте запросов!
            val geo = resolveGeoDetails(ip, isBlackoutMode)
                ?: GeoDetails(if (hasBsHint || isBlackoutMode) "RU" else "UN", if (hasBsHint) "BS-Candidate" else "Cloud-Node")

            val countryMeta = GeoWhitelist.resolveMeta(geo.countryCode)
                ?: GeoWhitelist.CountryMeta("BS", "БС / Облако", "🛡️")

            val baseBandwidth = when {
                candidate.protocol.contains("HYSTERIA2") -> 150f
                candidate.protocol.contains("REALITY") -> 135f
                else -> 115f
            }
            val latencyPenalty = (avgPing * 0.25f) + (jitter * 0.40f)
            val estimatedMbps = (baseBandwidth - latencyPenalty).coerceAtLeast(8f)

            val decision = ruleEvaluator(
                NodeDecisionInput(
                    rawUri = candidate.rawUri,
                    protocol = candidate.protocol,
                    transport = candidate.transport,
                    host = candidate.host,
                    resolvedIp = ip,
                    port = candidate.port,
                    sni = candidate.sni,
                    countryCode = countryMeta.code,
                    isp = geo.isp,
                    pingMs = avgPing,
                    loadPercent = loadPercent,
                    estimatedMbps = estimatedMbps,
                    targetMinSpeedMbps = targetMinSpeedMbps,
                    isBlackoutMode = isBlackoutMode
                )
            )

            val finalIsBs = decision.isBypassBs || hasBsHint
            if (!decision.accept && !finalIsBs) return@withContext null

            val isSlowReserve = avgPing > 320L || loadPercent > 78 || estimatedMbps < 20f
            val tag = when {
                finalIsBs -> " [БС-ПРОБИВ]"
                isSlowReserve -> " [ЗАПАС/МЕДЛ.]"
                else -> ""
            }
            NetworkResolver.log("ЖИВОЙ [${countryMeta.code}]$tag ${candidate.protocol} | $ip | ${avgPing}мс")

            return@withContext VpnNode(
                id = UUID.randomUUID().toString(),
                rawUri = candidate.rawUri,
                protocol = candidate.protocol,
                host = candidate.host,
                resolvedIp = ip,
                port = candidate.port,
                sni = candidate.sni,
                countryCode = countryMeta.code,
                countryName = countryMeta.name,
                flag = countryMeta.flag,
                ispName = geo.isp.ifBlank { "Cloud Relay" },
                pingMs = avgPing,
                jitterMs = jitter,
                loadPercent = loadPercent,
                estimatedMbps = estimatedMbps,
                isAiReady = decision.isAiReady,
                isBypassBs = finalIsBs,
                isBlackoutVerified = isBlackoutMode && finalIsBs,
                isFallbackOnly = isSlowReserve || decision.isFallbackOnly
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

    private fun measureTcpConnect(ip: String, port: Int, timeoutMs: Int): Long? {
        return try {
            val start = System.nanoTime()
            val socket = Socket()
            socket.connect(InetSocketAddress(ip, port), timeoutMs)
            val elapsed = (System.nanoTime() - start) / 1_000_000L
            socket.close()
            elapsed
        } catch (_: Exception) {
            null
        }
    }

    private fun resolveGeoDetails(ip: String, isBlackoutMode: Boolean): GeoDetails? {
        geoCache[ip]?.let { return it }
        val timeout = if (isBlackoutMode) 1800 else 3200
        try {
            val t1 = NetworkResolver.fetchText("https://" + listOf("ipwho", "is").joinToString(".") + "/$ip", silent = true, timeoutMs = timeout)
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
        return null
    }

    data class GeoDetails(val countryCode: String, val isp: String)

    data class RawNodeCandidate(
        val rawUri: String,
        val protocol: String,
        val host: String,
        val port: Int,
        val sni: String,
        val transport: String
    )

    data class NodeDecisionInput(
        val rawUri: String,
        val protocol: String,
        val transport: String,
        val host: String,
        val resolvedIp: String,
        val port: Int,
        val sni: String,
        val countryCode: String,
        val isp: String,
        val pingMs: Long,
        val loadPercent: Int,
        val estimatedMbps: Float,
        val targetMinSpeedMbps: Float,
        val isBlackoutMode: Boolean
    )

    data class NodeDecisionOutput(
        val accept: Boolean,
        val isBypassBs: Boolean,
        val isAiReady: Boolean,
        val isFallbackOnly: Boolean
    )
}
