package com.mangatranslator.browser

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.SystemClock
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import androidx.webkit.ProxyConfig as WebKitProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.dnsoverhttps.DnsOverHttps
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Shared networking stack for [BrowserActivity] and [ReaderActivity]:
 *  - Configures **DNS-over-HTTPS (DoH)** via OkHttp `DnsOverHttps` (with direct bootstrap IPs).
 *  - Configures **HTTP / SOCKS5 Proxy** on both `OkHttpClient` and `WebView` (`ProxyController`).
 *  - Intercepts safe `GET` requests from `WebViewClient.shouldInterceptRequest` when DoH is enabled.
 *
 * Logging uses tag [TAG] and strictly avoids printing raw cookies, API keys, or auth headers.
 */
object BrowserNetworkManager {

    const val TAG = "MTNetwork"

    private const val CONNECT_TIMEOUT_SEC = 8L
    private const val READ_TIMEOUT_SEC = 15L
    private const val CALL_TIMEOUT_SEC = 22L
    private const val MAX_FETCH_BYTES = InlineWebProtocol.MAX_IMAGE_BYTES

    private val sharedConnectionPool = okhttp3.ConnectionPool(5, 5, TimeUnit.MINUTES)
    private val sharedDispatcher = okhttp3.Dispatcher()
    private val baseClient: OkHttpClient = OkHttpClient.Builder()
        .connectionPool(sharedConnectionPool)
        .dispatcher(sharedDispatcher)
        .connectTimeout(CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
        .readTimeout(READ_TIMEOUT_SEC, TimeUnit.SECONDS)
        .callTimeout(CALL_TIMEOUT_SEC, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    @Volatile private var currentSettings: NetworkSettings = NetworkSettings()
    @Volatile private var cachedClient: OkHttpClient? = null
    @Volatile private var cachedClientKey: String = ""
    @Volatile private var systemVpnActive: Boolean = false
    private val vpnMonitorRegistered = AtomicBoolean(false)
    private val vpnBypassLogged = AtomicBoolean(false)
    private val trackedVpnNetworks = ConcurrentHashMap.newKeySet<Network>()

    fun getSettings(): NetworkSettings = currentSettings

    fun isSystemVpnActive(): Boolean = systemVpnActive

    /**
     * Registers a lightweight process-wide VPN transport monitor and immediately refreshes the
     * current VPN state so Chromium handles networking natively whenever a system VPN (`tun0`)
     * is active.
     */
    fun refreshVpnState(context: Context): Boolean {
        val appCtx = context.applicationContext
        val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm == null) {
            systemVpnActive = false
            return false
        }

        if (vpnMonitorRegistered.compareAndSet(false, true)) {
            runCatching {
                val request = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build()
                cm.registerNetworkCallback(request, object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        trackedVpnNetworks.add(network)
                        updateVpnFlag(true)
                    }

                    override fun onLost(network: Network) {
                        trackedVpnNetworks.remove(network)
                        updateVpnFlag(checkActiveVpn(cm))
                    }
                })
            }.onFailure { e ->
                vpnMonitorRegistered.set(false)
                Log.w(TAG, "Unable to register VPN monitor: ${e.message}")
            }
        }

        val active = checkActiveVpn(cm)
        updateVpnFlag(active)
        return active
    }

    private fun checkActiveVpn(cm: ConnectivityManager): Boolean {
        if (trackedVpnNetworks.isNotEmpty()) return true
        return runCatching {
            val net = cm.activeNetwork ?: return@runCatching false
            cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }.getOrDefault(false)
    }

    private fun updateVpnFlag(active: Boolean) {
        val prev = systemVpnActive
        systemVpnActive = active
        if (prev != active) {
            vpnBypassLogged.set(false)
            Log.i(
                TAG,
                "System VPN changed active=$active -> ${BrowserNetworkConfig.summary(currentSettings, active)}"
            )
            // Rebuild OkHttp client on next call so DoH is bypassed/restored cleanly
            synchronized(this) { cachedClient = null; cachedClientKey = "" }
        }
    }

    fun flushCookies() {
        runCatching { CookieManager.getInstance().flush() }
            .onFailure { e -> Log.w(TAG, "CookieManager.flush failed: ${e.message}") }
    }

    @Synchronized
    fun applySettings(settings: NetworkSettings, mainExecutor: Executor? = null): OkHttpClient {
        currentSettings = settings
        val client = getOrBuildClient(settings)
        applyWebViewProxy(settings.proxy, mainExecutor)
        Log.i(TAG, "Applied network settings: ${BrowserNetworkConfig.summary(settings, systemVpnActive)}")
        return client
    }

    @Synchronized
    fun getClient(): OkHttpClient = getOrBuildClient(currentSettings)

    @Synchronized
    private fun getOrBuildClient(settings: NetworkSettings): OkHttpClient {
        val useDoh = BrowserNetworkConfig.shouldInterceptWithDoh(settings, systemVpnActive)
        val key = "${BrowserNetworkConfig.summary(settings, systemVpnActive)}|${settings.customDohUrl}|useDoh=$useDoh"
        val existing = cachedClient
        if (existing != null && cachedClientKey == key) return existing

        val proxyObj = buildJavaProxy(settings.proxy)
        val bootstrapBuilder = baseClient.newBuilder()
        if (proxyObj != null) {
            bootstrapBuilder.proxy(proxyObj)
        }
        val bootstrapClient = bootstrapBuilder.build()

        val finalBuilder = bootstrapClient.newBuilder()
        val dohUrl = if (useDoh) BrowserNetworkConfig.resolveDohUrl(settings) else null
        if (dohUrl != null) {
            val parsedUrl = dohUrl.toHttpUrlOrNull()
            if (parsedUrl != null) {
                val dnsBuilder = DnsOverHttps.Builder()
                    .client(bootstrapClient)
                    .url(parsedUrl)
                    .includeIPv6(false)
                val bootstrapIps = settings.dohProvider.bootstrapIps.mapNotNull { ip ->
                    runCatching { InetAddress.getByName(ip) }.getOrNull()
                }
                if (bootstrapIps.isNotEmpty()) {
                    dnsBuilder.bootstrapDnsHosts(bootstrapIps)
                }
                finalBuilder.dns(dnsBuilder.build())
                Log.i(TAG, "DoH client configured: host=${parsedUrl.host} bootstrap=${bootstrapIps.size} IPs")
            } else {
                Log.w(TAG, "Invalid DoH URL ignored: $dohUrl")
            }
        } else if (systemVpnActive && BrowserNetworkConfig.resolveDohUrl(settings) != null) {
            Log.i(TAG, "DoH bypassed for OkHttp client because system VPN is active")
        }

        val built = finalBuilder.build()
        cachedClient = built
        cachedClientKey = key
        return built
    }

    private fun buildJavaProxy(config: ProxyConfig): Proxy? {
        if (!config.enabled || !BrowserNetworkConfig.isValidProxy(config)) return null
        val type = when (config.scheme) {
            ProxyScheme.HTTP -> Proxy.Type.HTTP
            ProxyScheme.SOCKS5 -> Proxy.Type.SOCKS
        }
        return Proxy(type, InetSocketAddress.createUnresolved(config.host.trim(), config.port))
    }

    /**
     * Applies or clears a per-WebView proxy override via AndroidX WebKit [ProxyController].
     * Covers all WebView traffic (POST, WebSocket, SNI, images).
     * Always dispatches onto [mainExecutor] (or the main looper) when invoked from a worker thread.
     */
    fun applyWebViewProxy(config: ProxyConfig, mainExecutor: Executor? = null) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            if (config.enabled) {
                Log.w(TAG, "PROXY_OVERRIDE is not supported on this WebView version")
            }
            return
        }
        val executor = mainExecutor ?: Executor { cmd ->
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                cmd.run()
            } else {
                android.os.Handler(android.os.Looper.getMainLooper()).post(cmd)
            }
        }
        val applyBlock = Runnable {
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) return@Runnable
            val controller = ProxyController.getInstance()
            val rule = BrowserNetworkConfig.buildProxyRule(config)
            if (rule == null) {
                runCatching {
                    controller.clearProxyOverride(executor) {
                        Log.d(TAG, "WebView proxy override cleared")
                    }
                }.onFailure { e ->
                    Log.w(TAG, "clearProxyOverride failed: ${e.message}")
                }
                return@Runnable
            }
            runCatching {
                val wkConfig = WebKitProxyConfig.Builder()
                    .addProxyRule(rule)
                    .build()
                controller.setProxyOverride(wkConfig, executor) {
                    Log.i(TAG, "WebView proxy override active: $rule")
                }
            }.onFailure { e ->
                Log.e(TAG, "setProxyOverride failed for rule=$rule: ${e.message}", e)
            }
        }
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            applyBlock.run()
        } else {
            executor.execute(applyBlock)
        }
    }

    /**
     * Intercepts `GET` `http`/`https` requests from `WebViewClient.shouldInterceptRequest` ONLY
     * when DoH is enabled (or when explicitly requested). When Proxy-only or OFF, returns `null`
     * so Chromium handles requests natively with zero overhead.
     */
    fun interceptWebViewRequest(
        request: WebResourceRequest,
        cookieManager: CookieManager? = null,
        flushCookies: Boolean = true
    ): WebResourceResponse? {
        val settings = currentSettings
        if (systemVpnActive) {
            if (BrowserNetworkConfig.resolveDohUrl(settings) != null && vpnBypassLogged.compareAndSet(false, true)) {
                Log.i(TAG, "Bypassing DoH WebView interception while system VPN is active (using native Chromium)")
            }
            return null
        }
        if (!BrowserNetworkConfig.shouldInterceptWithDoh(settings, systemVpnActive)) return null
        if (!request.method.equals("GET", ignoreCase = true)) return null
        val uri = request.url ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        val urlStr = uri.toString()

        // Avoid intercepting known streaming media or favicon noise that WebView handles better natively
        val accept = request.requestHeaders?.entries
            ?.firstOrNull { it.key.equals("Accept", ignoreCase = true) }?.value.orEmpty()
        if (accept.startsWith("video/") || accept.startsWith("audio/")) return null

        val t0 = SystemClock.uptimeMillis()
        val reqBuilder = Request.Builder().url(urlStr).get()

        request.requestHeaders?.forEach { (k, v) ->
            if (!k.equals("Host", true) && !k.equals("Connection", true) &&
                !k.equals("Accept-Encoding", true) && !k.equals("Cookie", true)
            ) {
                reqBuilder.header(k, v)
            }
        }

        // Sync cookies from the active tab's CookieManager (never log raw cookie value)
        val cm = cookieManager ?: if (flushCookies) CookieManager.getInstance() else null
        val cookieHeader = if (cm != null) {
            runCatching { cm.getCookie(urlStr) }.getOrNull()
        } else null
        if (!cookieHeader.isNullOrEmpty()) {
            reqBuilder.header("Cookie", cookieHeader)
        }

        return try {
            val client = getClient()
            val callClient = if (request.isForMainFrame) {
                client.newBuilder()
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .build()
            } else {
                client
            }
            val response = callClient.newCall(reqBuilder.build()).execute()
            try {
                val code = response.code
                val elapsed = SystemClock.uptimeMillis() - t0
                if (request.isForMainFrame && code in 300..399) {
                    Log.d(TAG, "DoH GET [DOC] ${uri.host ?: "?"} -> HTTP $code redirect, handing to WebView (${elapsed}ms)")
                    runCatching { response.close() }
                    return null
                }

                // Persist Set-Cookie headers across the full redirect chain under each response's own URL
                if (cm != null) {
                    var anyCookieStored = false
                    var curResp: okhttp3.Response? = response
                    while (curResp != null) {
                        val respUrl = curResp.request.url.toString()
                        val setCookies = curResp.headers("Set-Cookie")
                        if (setCookies.isNotEmpty()) {
                            for (sc in setCookies) {
                                runCatching { cm.setCookie(respUrl, sc) }
                            }
                            anyCookieStored = true
                        }
                        curResp = curResp.priorResponse
                    }
                    if (anyCookieStored && flushCookies) {
                        runCatching { cm.flush() }
                    }
                }

                val body = response.body
                val rawContentType = response.header("Content-Type") ?: "application/octet-stream"
                val mimeType = rawContentType.substringBefore(';').trim().ifEmpty { "application/octet-stream" }
                val charset = Regex("charset=([^;\\s]+)", RegexOption.IGNORE_CASE)
                    .find(rawContentType)?.groupValues?.getOrNull(1)?.trim()

                val responseHeaders = linkedMapOf<String, String>()
                val headerKeyByLower = hashMapOf<String, String>()
                for (i in 0 until response.headers.size) {
                    val name = response.headers.name(i)
                    val lower = name.lowercase()
                    if (lower == "content-encoding" ||
                        lower == "content-length" ||
                        lower == "transfer-encoding" ||
                        lower == "set-cookie"
                    ) continue
                    val value = response.headers.value(i)
                    val existingKey = headerKeyByLower[lower]
                    if (existingKey == null) {
                        headerKeyByLower[lower] = name
                        responseHeaders[name] = value
                    } else {
                        val prev = responseHeaders[existingKey]
                        responseHeaders[existingKey] = if (prev.isNullOrEmpty()) value else "$prev, $value"
                    }
                }

                val safeHost = uri.host ?: "?"
                val isMainDoc = request.isForMainFrame
                if (isMainDoc || code >= 400) {
                    Log.d(TAG, "DoH GET ${if (isMainDoc) "[DOC]" else "[RES]"} $safeHost code=$code mime=$mimeType (${elapsed}ms)")
                }

                val stream = body?.byteStream() ?: ByteArrayInputStream(ByteArray(0))
                val reason = response.message.ifBlank { if (code in 200..299) "OK" else "HTTP $code" }
                WebResourceResponse(mimeType, charset, code, reason, responseHeaders, stream)
            } catch (e: Throwable) {
                runCatching { response.close() }
                throw e
            }
        } catch (e: IOException) {
            val elapsed = SystemClock.uptimeMillis() - t0
            Log.w(TAG, "DoH GET failed host=${uri.host} main=${request.isForMainFrame} (${elapsed}ms): ${e.javaClass.simpleName}: ${e.message}")
            if (request.isForMainFrame && e is javax.net.ssl.SSLException) {
                return buildSniBlockedResponse(uri.host ?: "")
            }
            null
        } catch (e: Throwable) {
            Log.e(TAG, "DoH intercept error host=${uri.host}: ${e.message}")
            null
        }
    }

    private fun escapeHtml(raw: String): String = raw
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&#39;")

    private fun buildSniBlockedResponse(host: String): WebResourceResponse {
        val safeHost = escapeHtml(host.ifBlank { "trang web" })
        val html = """
            <!doctype html>
            <html lang="vi">
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width,initial-scale=1">
              <style>
                * { box-sizing:border-box; }
                body {
                  margin:0; min-height:100vh; display:flex; align-items:center; justify-content:center;
                  background:#0C0C0E; color:#F4F4F5; font-family:system-ui,-apple-system,sans-serif; padding:24px;
                }
                .card {
                  width:100%; max-width:360px; background:#16161A; border:1px solid #26262C;
                  border-radius:16px; padding:24px 20px; text-align:center;
                }
                .badge {
                  width:36px; height:36px; border-radius:18px; margin:0 auto 14px;
                  background:#22E05252; border:1px solid #55E05252; color:#E05252;
                  display:flex; align-items:center; justify-content:center; font-size:17px; font-weight:700;
                }
                h2 { margin:0 0 8px; font-size:16.5px; font-weight:700; }
                .host {
                  display:inline-block; margin-bottom:12px; padding:4px 10px;
                  background:#1C1C21; border:1px solid #26262C; border-radius:8px;
                  color:#F4F4F5; font-size:12.5px; word-break:break-all;
                }
                p { margin:0 0 12px; color:#8E8E98; font-size:13.5px; line-height:1.5; }
                .hint {
                  margin:0; padding-top:12px; border-top:1px solid #232329;
                  color:#8E8E98; font-size:12.5px; line-height:1.5;
                }
                b { color:#F4F4F5; font-weight:600; }
              </style>
            </head>
            <body>
              <div class="card">
                <div class="badge">!</div>
                <h2>Không thể kết nối</h2>
                <div class="host">$safeHost</div>
                <p>Kết nối bảo mật tới trang này đã bị ngắt.</p>
                <p class="hint">Thử bật <b>Proxy</b> trong <b>Cài đặt → Kết nối mạng</b> hoặc dùng <b>VPN</b> (như 1.1.1.1).</p>
              </div>
            </body>
            </html>
        """.trimIndent()
        return WebResourceResponse(
            "text/html",
            "UTF-8",
            502,
            "TLS Handshake Failed",
            mapOf("Cache-Control" to "no-store"),
            ByteArrayInputStream(html.toByteArray(Charsets.UTF_8))
        )
    }

    /** Downloads raw image bytes for Reader Mode using the same DoH/Proxy [OkHttpClient]. */
    @Throws(IOException::class)
    fun fetchBytes(
        url: String,
        referer: String? = null,
        userAgent: String? = null,
        cookieHeader: String? = null
    ): ByteArray {
        val t0 = SystemClock.uptimeMillis()
        val builder = Request.Builder().url(url).get()
        if (!referer.isNullOrBlank()) builder.header("Referer", referer)
        if (!userAgent.isNullOrBlank()) builder.header("User-Agent", userAgent)
        if (!cookieHeader.isNullOrBlank()) builder.header("Cookie", cookieHeader)
        builder.header("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")

        getClient().newCall(builder.build()).execute().use { resp ->
            val host = runCatching { java.net.URI(url).host }.getOrNull() ?: "?"
            val elapsed = SystemClock.uptimeMillis() - t0
            if (!resp.isSuccessful) {
                Log.w(TAG, "fetchBytes failed host=$host code=${resp.code} (${elapsed}ms)")
                throw IOException("HTTP ${resp.code} downloading image from $host")
            }
            val body = resp.body ?: throw IOException("Empty body from $host")
            val contentLen = body.contentLength()
            if (contentLen > MAX_FETCH_BYTES.toLong()) {
                Log.w(TAG, "fetchBytes rejected oversized host=$host contentLength=$contentLen")
                throw IOException("Image too large ($contentLen bytes) from $host")
            }
            val bytes = readBytesBounded(body.byteStream(), MAX_FETCH_BYTES, host)
            Log.d(TAG, "fetchBytes OK host=$host bytes=${bytes.size} (${elapsed}ms)")
            return bytes
        }
    }

    /** Reads up to [maxBytes] from [input]; throws [IOException] if the stream exceeds the cap. */
    @Throws(IOException::class)
    internal fun readBytesBounded(input: java.io.InputStream, maxBytes: Int, sourceLabel: String = "stream"): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        input.use { stream ->
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) {
                    throw IOException("Response from $sourceLabel exceeded ${maxBytes}B limit")
                }
                out.write(buf, 0, n)
            }
        }
        return out.toByteArray()
    }

    /** Quick connectivity probe for the Network Settings "Test" button. */
    fun testConnectivity(targetUrl: String = "https://cloudflare.com/cdn-cgi/trace"): Pair<Boolean, String> {
        val t0 = SystemClock.uptimeMillis()
        return try {
            val req = Request.Builder().url(targetUrl).get().build()
            getClient().newCall(req).execute().use { resp ->
                val ms = SystemClock.uptimeMillis() - t0
                Log.i(TAG, "Connectivity test code=${resp.code} (${ms}ms) [${BrowserNetworkConfig.summary(currentSettings, systemVpnActive)}]")
                if (resp.isSuccessful) {
                    true to "OK (HTTP ${resp.code}, ${ms}ms)"
                } else {
                    false to "HTTP ${resp.code} (${ms}ms)"
                }
            }
        } catch (e: Exception) {
            val ms = SystemClock.uptimeMillis() - t0
            Log.w(TAG, "Connectivity test failed (${ms}ms): ${e.javaClass.simpleName}: ${e.message}")
            false to "${e.javaClass.simpleName}: ${e.message ?: "failed"} (${ms}ms)"
        }
    }
}
