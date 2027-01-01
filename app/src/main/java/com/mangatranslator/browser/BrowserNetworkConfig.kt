package com.mangatranslator.browser

import android.content.SharedPreferences
import java.net.URI

/**
 * Supported DNS-over-HTTPS (DoH) providers for bypassing ISP DNS poisoning/blocking.
 * Bootstrap IPs are hardcoded for preset providers so resolving the DoH endpoint itself
 * does not depend on the ISP's DNS resolver.
 */
enum class DohProvider(
    val displayName: String,
    val url: String,
    val bootstrapIps: List<String>
) {
    OFF("Tắt (mặc định)", "", emptyList()),
    CLOUDFLARE(
        "Cloudflare (1.1.1.1)",
        "https://cloudflare-dns.com/dns-query",
        listOf("1.1.1.1", "1.0.0.1")
    ),
    GOOGLE(
        "Google (8.8.8.8)",
        "https://dns.google/dns-query",
        listOf("8.8.8.8", "8.8.4.4")
    ),
    ADGUARD(
        "AdGuard DNS",
        "https://dns.adguard-dns.com/dns-query",
        listOf("94.140.14.14", "94.140.15.15")
    ),
    CUSTOM("Tùy chỉnh (URL)", "", emptyList());

    companion object {
        fun fromPref(raw: String?): DohProvider =
            values().firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: OFF
    }
}

enum class ProxyScheme(val label: String, val rulePrefix: String) {
    HTTP("HTTP", "http"),
    SOCKS5("SOCKS5", "socks5");

    companion object {
        fun fromPref(raw: String?): ProxyScheme =
            values().firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: HTTP
    }
}

data class ProxyConfig(
    val enabled: Boolean = false,
    val scheme: ProxyScheme = ProxyScheme.HTTP,
    val host: String = "",
    val port: Int = 0
)

data class NetworkSettings(
    val dohProvider: DohProvider = DohProvider.CLOUDFLARE,
    val customDohUrl: String = "",
    val proxy: ProxyConfig = ProxyConfig()
)

/**
 * Pure-JVM configuration, validation, and SharedPreferences helpers for embedded browser networking.
 */
object BrowserNetworkConfig {

    const val PREF_DOH_PROVIDER = "browser_doh_provider"
    const val PREF_DOH_CUSTOM_URL = "browser_doh_custom_url"
    const val PREF_PROXY_ENABLED = "browser_proxy_enabled"
    const val PREF_PROXY_SCHEME = "browser_proxy_scheme"
    const val PREF_PROXY_HOST = "browser_proxy_host"
    const val PREF_PROXY_PORT = "browser_proxy_port"

    private val HOST_REGEX = Regex("^[a-zA-Z0-9.-]+$|^\\[[0-9a-fA-F:]+]$")

    fun load(prefs: SharedPreferences): NetworkSettings {
        val provider = DohProvider.fromPref(prefs.getString(PREF_DOH_PROVIDER, DohProvider.CLOUDFLARE.name))
        val customUrl = prefs.getString(PREF_DOH_CUSTOM_URL, "")?.trim().orEmpty()
        val proxyEnabled = prefs.getBoolean(PREF_PROXY_ENABLED, false)
        val proxyScheme = ProxyScheme.fromPref(prefs.getString(PREF_PROXY_SCHEME, ProxyScheme.HTTP.name))
        val proxyHost = prefs.getString(PREF_PROXY_HOST, "")?.trim().orEmpty()
        val proxyPort = prefs.getInt(PREF_PROXY_PORT, 0)
        return NetworkSettings(
            dohProvider = provider,
            customDohUrl = customUrl,
            proxy = ProxyConfig(proxyEnabled, proxyScheme, proxyHost, proxyPort)
        )
    }

    fun save(prefs: SharedPreferences, settings: NetworkSettings) {
        prefs.edit()
            .putString(PREF_DOH_PROVIDER, settings.dohProvider.name)
            .putString(PREF_DOH_CUSTOM_URL, settings.customDohUrl.trim())
            .putBoolean(PREF_PROXY_ENABLED, settings.proxy.enabled)
            .putString(PREF_PROXY_SCHEME, settings.proxy.scheme.name)
            .putString(PREF_PROXY_HOST, settings.proxy.host.trim())
            .putInt(PREF_PROXY_PORT, settings.proxy.port)
            .apply()
    }

    /** Strictly validates an HTTPS DoH endpoint URL (rejects non-HTTPS, blanks, spaces, or missing host). */
    fun isValidDohUrl(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) return false
        return try {
            val uri = URI(trimmed)
            uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrBlank()
        } catch (_: Exception) {
            false
        }
    }

    /** Returns the active DoH URL to use, or null when DoH is disabled or invalid. */
    fun resolveDohUrl(settings: NetworkSettings): String? = when (settings.dohProvider) {
        DohProvider.OFF -> null
        DohProvider.CUSTOM -> settings.customDohUrl.trim().takeIf { isValidDohUrl(it) }
        else -> settings.dohProvider.url
    }

    /**
     * Determines whether OkHttp should intercept WebView GET requests with DoH.
     * Automatically returns `false` when a system VPN (`tun0`/TRANSPORT_VPN) is active so native
     * Chromium handles subresources, cookies, and routing directly over the VPN tunnel.
     */
    fun shouldInterceptWithDoh(settings: NetworkSettings, isSystemVpnActive: Boolean): Boolean {
        if (isSystemVpnActive) return false
        return resolveDohUrl(settings) != null
    }

    fun isValidProxy(config: ProxyConfig): Boolean {
        val host = config.host.trim()
        if (host.isEmpty() || host.length > 253) return false
        if (!HOST_REGEX.matches(host)) return false
        if (config.port !in 1..65535) return false
        return true
    }

    /** Builds a WebKit ProxyController rule string (e.g. `socks5://127.0.0.1:1080`), or null if invalid/disabled. */
    fun buildProxyRule(config: ProxyConfig): String? {
        if (!config.enabled || !isValidProxy(config)) return null
        return "${config.scheme.rulePrefix}://${config.host.trim()}:${config.port}"
    }

    /** Builds a safe human-readable network mode summary for logs & UI (never logs credentials). */
    fun summary(settings: NetworkSettings, isSystemVpnActive: Boolean = false): String {
        val dohPart = when {
            isSystemVpnActive && resolveDohUrl(settings) != null -> "DoH=BYPASSED(VPN)"
            settings.dohProvider == DohProvider.OFF -> "DoH=OFF"
            settings.dohProvider == DohProvider.CUSTOM -> if (isValidDohUrl(settings.customDohUrl)) "DoH=CUSTOM" else "DoH=CUSTOM(invalid)"
            else -> "DoH=${settings.dohProvider.name}"
        }
        val vpnPart = if (isSystemVpnActive) " | VPN=ON" else ""
        val proxyPart = buildProxyRule(settings.proxy)?.let { "Proxy=$it" } ?: "Proxy=OFF"
        return "$dohPart | $proxyPart$vpnPart"
    }

    /** Normalizes a user-typed address bar string into a valid URL or Google search query. */
    fun normalizeInputToUrl(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return "about:blank"
        if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) {
            return trimmed
        }
        val looksLikeHost = !trimmed.contains(' ') && trimmed.contains('.')
        return if (looksLikeHost) {
            "https://$trimmed"
        } else {
            val encoded = java.net.URLEncoder.encode(trimmed, "UTF-8")
            "https://www.google.com/search?q=$encoded"
        }
    }
}
