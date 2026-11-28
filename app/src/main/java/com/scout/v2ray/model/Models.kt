package com.scout.v2ray.model

enum class RegionHealth {
    EXCELLENT, // 🟢 Много свободных каналов, высокая скорость
    MODERATE,  // 🟡 Средняя нагрузка
    DEGRADED,  // 🔴 Канал перегружен или под блоком
    FALLBACK   // 🆘 Резерв связи (последняя инстанция)
}

data class VpnNode(
    val id: String,
    val rawUri: String,
    val protocol: String,       // VLESS-REALITY, HYSTERIA2, TROJAN-TLS
    val host: String,
    val port: Int,
    val sni: String,
    val countryCode: String,
    val countryName: String,
    val flag: String,
    val pingMs: Long,
    val estimatedMbps: Float,
    val isAppReady: Boolean,    // Поддержка полноценого туннелирования для нативных приложений
    val isFallbackOnly: Boolean
) {
    // Чем выше score, тем выше сервер в топе своей страны
    val priorityScore: Float
        get() = (estimatedMbps * 2.5f) - (pingMs * 0.8f) + (if (protocol.contains("REALITY")) 40f else 15f)
}

data class CountryBucket(
    val countryCode: String,
    val countryName: String,
    val flag: String,
    val nodes: List<VpnNode>,
    val health: RegionHealth,
    val minPing: Long,
    val maxSpeedMbps: Float,
    val aliveRatio: Float
)

object GeoWhitelist {
    data class CountryMeta(val code: String, val name: String, val flag: String)

    // Белый список дружественных/нейтральных хабов с лучшей связностью до РФ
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
