package com.scout.v2ray.model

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
    val jitterMs: Long,         // Разброс пинга (показатель перегрузки сервера)
    val loadPercent: Int,       // Оценка текущей нагрузки на сервер (0-100%)
    val estimatedMbps: Float,
    val isAiReady: Boolean,     // Чистый дата-центр для нативных ИИ-приложений
    val isBypassBs: Boolean,    // Подходит для обхода фильтров БС / белых списков
    val isFallbackOnly: Boolean
) {
    val priorityScore: Float
        get() = (estimatedMbps * 2.5f) -
                (pingMs * 0.7f) -
                (jitterMs * 1.5f) +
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

    val ALLOWED = mapOf(
        "NL" to CountryMeta("NL", "Нидерланды", "🇳🇱"),
        "DE" to CountryMeta("DE", "Германия", "🇩🇪"),
        "FI" to CountryMeta("FI", "Финляндия", "🇫🇮"),
        "SE" to CountryMeta("SE", "Швеция", "🇸🇪"),
        "EE" to CountryMeta("EE", "Эстония", "🇪🇪"),
        "LV" to CountryMeta("LV", "Латвия", "🇱🇻"),
        "PL" to CountryMeta("PL", "Польша", "🇵🇱"),
        "TR" to CountryMeta("TR", "Турция", "🇹🇷"),
        "KZ" to CountryMeta("KZ", "Казахстан", "🇰🇿"),
        "AE" to CountryMeta("AE", "ОАЭ", "🇦🇪"),
        "CH" to CountryMeta("CH", "Швейцария", "🇨🇭"),
        "AT" to CountryMeta("AT", "Австрия", "🇦🇹"),
        "GB" to CountryMeta("GB", "Великобритания", "🇬🇧")
    )
}
