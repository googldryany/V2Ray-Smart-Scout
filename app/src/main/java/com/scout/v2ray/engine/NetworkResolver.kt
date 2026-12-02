package com.scout.v2ray.engine

import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong

object NetworkResolver {
    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs
    private val logQueue = ConcurrentLinkedQueue<String>()
    private val lastUiEmitMs = AtomicLong(0L)

    fun clearLogs() {
        logQueue.clear()
        _logs.value = emptyList()
    }

    fun getFullLogText(): String = logQueue.joinToString("\n")

    fun log(msg: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        logQueue.add("[$time] $msg")
        while (logQueue.size > 250) {
            logQueue.poll()
        }
        val now = System.currentTimeMillis()
        if (now - lastUiEmitMs.get() >= 350L) {
            lastUiEmitMs.set(now)
            _logs.value = logQueue.toList()
        }
    }

    fun flushLogs() {
        _logs.value = logQueue.toList()
    }
    fun buildMirrorUrls(originalUrl: String, isBlackoutMode: Boolean = false): List<String> {
        val clean = originalUrl.trim()
        val mirrors = linkedSetOf<String>()

        if (!isBlackoutMode) {
            mirrors.add(clean)
        }

        if (clean.contains("://githubusercontent.com")) {
            val path = clean.substringAfter("://githubusercontent.com")
            val parts = path.split("/", limit = 4)
            if (parts.size >= 4) {
                val user = parts.first()
                val repo = parts.drop(1).first()
                val branch = parts.drop(2).first()
                val file = parts.drop(3).first()
                mirrors.add("https://jsdelivr.net")
                mirrors.add("https://jsdelivr.net")
            }
            try {
                val encoded = URLEncoder.encode(clean, "UTF-8")
                mirrors.add("https://yandex.ru")
            } catch (_: Exception) {}
            mirrors.add("https://gh-proxy.org")
        } else if (clean.contains("gcore.jsdelivr.net/gh/")) {
            mirrors.add(clean)
            mirrors.add(clean.replace("gcore.jsdelivr.net", "fastly.jsdelivr.net"))
            val rawEquivalent = clean
                .replace("https://jsdelivr.net", "https://://githubusercontent.com")
                .replace("@", "/")
            if (!isBlackoutMode) {
                mirrors.add(rawEquivalent)
            }
            try {
                val encoded = URLEncoder.encode(rawEquivalent, "UTF-8")
                mirrors.add("https://yandex.ru")
            } catch (_: Exception) {}
        } else {
            mirrors.add(clean)
            if (isBlackoutMode && !clean.contains("yandex")) {
                try {
                    val encoded = URLEncoder.encode(clean, "UTF-8")
                    mirrors.add("https://yandex.ru")
                } catch (_: Exception) {}
            }
        }
        return mirrors.toList()
    }

    fun fetchText(urlStr: String, silent: Boolean = false, timeoutMs: Int = 6000): String? {
        return try {
            val conn = URL(urlStr).openConnection() as HttpURLConnection
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", "v2rayNG/1.9.10")
            val code = conn.responseCode
            if (code in 200..299) {
                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                if (!silent) log("OK ($code) [${urlStr.substringAfter("://").take(42)}] -> ${body.length} байт")
                body
            } else {
                if (!silent) log("HTTP $code [${urlStr.substringAfter("://").take(42)}]")
                null
            }
        } catch (e: Exception) {
            if (!silent) log("СБОЙ [${e.javaClass.simpleName}] -> ${urlStr.substringAfter("://").take(42)}")
            null
        }
    }

    fun streamLinesWithMirrors(
        originalUrl: String,
        isBlackoutMode: Boolean = false,
        onLine: (String) -> Unit
    ): Boolean {
        val candidates = buildMirrorUrls(originalUrl, isBlackoutMode)
        val timeout = if (isBlackoutMode) 4500 else 6500

        for (candidate in candidates) {
            try {
                val conn = URL(candidate).openConnection() as HttpURLConnection
                conn.connectTimeout = timeout
                conn.readTimeout = timeout
                conn.instanceFollowRedirects = true
                conn.setRequestProperty("User-Agent", "v2rayNG/1.9.10")

                if (conn.responseCode in 200..299) {
                    val rawBytes = conn.inputStream.use { it.readBytes() }
                    if (rawBytes.isEmpty()) continue

                    val textContent = String(rawBytes, Charsets.UTF_8).trim()
                    val decodedContent = if (looksLikeBase64(textContent)) {
                        tryDecodeBase64(textContent) ?: textContent
                    } else {
                        textContent
                    }

                    BufferedReader(InputStreamReader(decodedContent.byteInputStream(Charsets.UTF_8))).use { reader ->
                        var line: String?
                        while (reader.readLine().also { line = it } != null) {
                            val trimmed = line?.trim() ?: continue
                            if (trimmed.isNotEmpty()) {
                                onLine(trimmed)
                            }
                        }
                    }
                    log("Поток завершен [${candidate.substringAfter("://").take(42)}] -> прочитано ${rawBytes.size / 1024} КБ")
                    return true
                }
            } catch (_: Exception) {
            }
        }
        return false
    }

    private fun looksLikeBase64(text: String): Boolean {
        if (text.length < 40) return false
        if (text.contains("://")) return false
        val sample = text.take(120).replace("\n", "").replace("\r", "")
        return sample.matches(Regex("^[A-Za-z0-9+/=_-]+$"))
    }

    private fun tryDecodeBase64(b64: String): String? {
        return try {
            val cleaned = b64.replace("\n", "").replace("\r", "").trim()
            val flags = if (cleaned.contains("-") || cleaned.contains("_")) Base64.URL_SAFE else Base64.DEFAULT
            val decoded = String(Base64.decode(cleaned, flags), Charsets.UTF_8)
            if (decoded.contains("://")) decoded else null
        } catch (_: Exception) {
            null
        }
    }
}
