package com.sany.iptv

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.dnsoverhttps.DnsOverHttps
import java.net.InetAddress
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** ISP bypass transport for SANY extension repository/catalogue requests. */
object SanyNetworkBypasses {
    private const val PREFS = "sany_network_bypasses"
    private const val CLONES = "clone_sites"
    private val rawGithub = Regex("^https://raw\\.githubusercontent\\.com/([A-Za-z0-9-]+)/([A-Za-z0-9_.-]+)/(.+)$")

    // Reuse transport resources. Rebuilding OkHttp clients for every provider request
    // leaves old dispatchers, connection pools and HTTP/2 readers alive during bursts.
    private val dohBootstrapClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(okhttp3.ConnectionPool(2, 2, TimeUnit.MINUTES))
            .build()
    }
    @Volatile private var configuredCloudClient: OkHttpClient? = null
    @Volatile private var configuredInsecureClient: OkHttpClient? = null
    @Volatile private var cloudConfigKey: String? = null
    @Volatile private var insecureConfigKey: String? = null
    @Volatile private var repositoryClient: OkHttpClient? = null
    @Volatile private var repositoryConfigKey: String? = null

    fun githubProxyEnabled(context: Context) = context.getSharedPreferences(PREFS, 0).getBoolean("github_proxy", true)
    fun dohEnabled(context: Context) = context.getSharedPreferences(PREFS, 0).getBoolean("doh_enabled", true)
    fun dohProvider(context: Context) = context.getSharedPreferences(PREFS, 0).getString("doh_provider", "Cloudflare") ?: "Cloudflare"

    fun cloneMappings(context: Context): Map<String, String> {
        val raw = context.getSharedPreferences(PREFS, 0).getString(CLONES, "{}") ?: "{}"
        return runCatching {
            val json = JSONObject(raw)
            buildMap {
                val keys = json.keys()
                while (keys.hasNext()) {
                    val host = keys.next().lowercase().trim()
                    val base = json.optString(host).trim().trimEnd('/')
                    if (host.isNotBlank() && base.startsWith("https://")) put(host, base)
                }
            }
        }.getOrDefault(emptyMap())
    }

    fun saveClone(context: Context, hostInput: String, mirrorInput: String): Boolean {
        val host = hostInput.trim().lowercase()
        val mirror = mirrorInput.trim().trimEnd('/')
        if (!host.matches(Regex("^[a-z0-9.-]+$")) || !mirror.startsWith("https://") || mirror.contains("@") || mirror.contains(" ")) return false
        val prefs = context.getSharedPreferences(PREFS, 0)
        val json = runCatching { JSONObject(prefs.getString(CLONES, "{}") ?: "{}") }.getOrElse { JSONObject() }
        json.put(host, mirror)
        prefs.edit().putString(CLONES, json.toString()).apply()
        return true
    }

    fun rewriteUrl(context: Context, input: String): String {
        var url = input
        if (githubProxyEnabled(context)) {
            val match = rawGithub.find(url)
            if (match != null) {
                val (owner, repo, rawPath) = match.destructured
                // Raw GitHub URLs commonly use refs/heads/<branch>/...; jsDelivr expects @<branch>/...
                val path = when {
                    rawPath.startsWith("refs/heads/") -> rawPath.removePrefix("refs/heads/")
                    rawPath.startsWith("refs/tags/") -> rawPath.removePrefix("refs/tags/")
                    else -> rawPath
                }
                url = "https://cdn.jsdelivr.net/gh/$owner/$repo@$path"
            }
        }
        val parsed = runCatching { url.toHttpUrl() }.getOrNull() ?: return url
        val mirror = cloneMappings(context)[parsed.host.lowercase()] ?: return url
        val path = parsed.encodedPath + (parsed.encodedQuery?.let { "?$it" } ?: "")
        return mirror + if (path == "/") "" else path
    }


    /**
     * Apply SANY's DoH choice to CloudStream's shared NiceHttp clients.
     * CloudStream providers and its own Media3 player both consume app.baseClient.
     */
    @Synchronized
    fun configureCloudStream(context: Context) {
        val key = "${dohEnabled(context)}:${dohProvider(context)}"
        val current = com.lagradost.cloudstream3.app.baseClient
        if (current !== configuredCloudClient || cloudConfigKey != key) {
            // Bound queued HTTP work so provider homepages cannot exhaust the app heap
            // by opening dozens of simultaneous HTTP/2 response streams.
            current.dispatcher.maxRequests = minOf(current.dispatcher.maxRequests, 24)
            current.dispatcher.maxRequestsPerHost = minOf(current.dispatcher.maxRequestsPerHost, 6)
            val configured = client(context, current)
            com.lagradost.cloudstream3.app.baseClient = configured
            configuredCloudClient = configured
            cloudConfigKey = key
        }

        val insecureCurrent = com.lagradost.cloudstream3.insecureApp.baseClient
        if (insecureCurrent !== configuredInsecureClient || insecureConfigKey != key) {
            insecureCurrent.dispatcher.maxRequests = minOf(insecureCurrent.dispatcher.maxRequests, 12)
            insecureCurrent.dispatcher.maxRequestsPerHost = minOf(insecureCurrent.dispatcher.maxRequestsPerHost, 4)
            val configured = client(context, insecureCurrent)
            com.lagradost.cloudstream3.insecureApp.baseClient = configured
            configuredInsecureClient = configured
            insecureConfigKey = key
        }
    }

    fun client(
        context: Context,
        baseClient: OkHttpClient = OkHttpClient(),
        connectTimeoutMs: Long = 8_000,
        readTimeoutMs: Long = 20_000
    ): OkHttpClient {
        val builder = baseClient.newBuilder()
            .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
        if (dohEnabled(context)) {
            val (endpoint, ips) = when (dohProvider(context)) {
                "Google" -> "https://dns.google/dns-query" to listOf("8.8.8.8", "8.8.4.4")
                "Quad9" -> "https://dns.quad9.net/dns-query" to listOf("9.9.9.9", "149.112.112.112")
                else -> "https://cloudflare-dns.com/dns-query" to listOf("1.1.1.1", "1.0.0.1")
            }
            val dohDns = DnsOverHttps.Builder().client(dohBootstrapClient)
                .url(endpoint.toHttpUrl())
                .bootstrapDnsHosts(ips.map { InetAddress.getByName(it) })
                .build()
            builder.dns(dohDns)
        } else {
            builder.dns(okhttp3.Dns.SYSTEM)
        }
        builder.connectionPool(okhttp3.ConnectionPool(4, 2, TimeUnit.MINUTES))
        return builder.build()
    }

    @Synchronized
    private fun sharedRepositoryClient(context: Context): OkHttpClient {
        val key = "${dohEnabled(context)}:${dohProvider(context)}"
        repositoryClient?.takeIf { repositoryConfigKey == key }?.let { return it }
        return client(context).also {
            repositoryClient = it
            repositoryConfigKey = key
        }
    }

    fun execute(context: Context, url: String): Response {
        val request = Request.Builder().url(rewriteUrl(context, url))
            .header("User-Agent", "SANY-IPTV-Extensions/1.0")
            .header("Accept", "application/json, application/zip, application/octet-stream").build()
        val response = sharedRepositoryClient(context).newCall(request).execute()
        if (!response.isSuccessful || !response.request.url.isHttps) {
            val code = response.code
            response.close()
            error("Repository request failed: HTTP $code")
        }
        return response
    }
}