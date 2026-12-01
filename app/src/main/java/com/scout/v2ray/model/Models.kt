package com.scout.v2ray.model

import java.util.Locale

enum class RegionHealth {
    WHITE_LIST_BS, // 🛡️ Режим БС (Белые списки / SNI РФ / CDN-мосты)
    EXCELLENT,     // 🟢 Свободный канал, минимальный джиттер, ИИ-Ready
    MODERATE,      // 🟡 Средняя нагрузка
    DEGRADED,      // 🔴 Перегружен
    FALLBACK       // 🆘 Резерв связи (последняя инстанция)
}

data class VpnNode(
    val id: String,
    val rawUri: String,
    val protocol: String,
    val host: String,
    val port: Int,
    val sni: String,
    val countryCode: String,
    val countryName: String,
    val flag: String,
    val pingMs: Long,
    val jitterMs: Long,
    val loadPercent: Int,
    val estimatedMbps: Float,
    val isAiReady: Boolean,
    val isBypassBs: Boolean,
    val isFallbackOnly: Boolean
) {
    val priorityScore: Float
        get() = (estimatedMbps * 2.5f) -
                (pingMs * 0.7f) -
                (jitterMs * 1.5f) -
                (loadPercent * 0.4f) +
                (if (isAiReady) 35f else 0f) +
                (if (protocol.contains("REALITY")) 30f else 10f)
}

data class CountryBucket(
    val countryCode: String,
    val countryName: String,
    val flag: String,
    val nodes: List<VpnNode>,
    val health: RegionHealth,
    val minPing: Long,
    val maxSpeedMbps: Float,
    val avgLoadPercent: Int
)

object GeoWhitelist {
    data class CountryMeta(val code: String, val name: String, val flag: String)

    // Исключаем только страны с жесткой цензурой внутри самого сервера
    private val BLOCKED_EXIT_COUNTRIES = setOf("RU", "CN", "IR", "KP", "TM", "BY")

    fun resolveMeta(rawCode: String): CountryMeta? {
        val code = rawCode.uppercase(Locale.ROOT).trim()
        if (code.length != 2 || BLOCKED_EXIT_COUNTRIES.contains(code)) return null

        // Автоматически генерируем эмодзи-флаг и русское название для ЛЮБОЙ страны мира
        val firstChar = Character.codePointAt(code, 0) - 0x41 + 0x1F1E6
        val secondChar = Character.codePointAt(code, 1) - 0x41 + 0x1F1E6
        val flagEmoji = String(Character.toChars(firstChar)) + String(Character.toChars(secondChar))

        val ruName = Locale("", code).getDisplayCountry(Locale("ru"))
            .replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale("ru")) else it.toString() }
            .ifBlank { code }

        return CountryMeta(code, ruName, flagEmoji)
    }
}
