package com.lagradost.cloudstream3.network

import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.app
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Response

/**
 * Host-side ABI compatibility for CloudStream extensions that instantiate
 * CloudflareKiller. The embedded CloudStream library module does not package
 * the Android app's WebView challenge resolver, so this host shim preserves
 * the public API and shared-client cookie access without pretending to solve
 * interactive Cloudflare challenges.
 */
class CloudflareKiller : Interceptor {
    companion object {
        const val TAG = "CloudflareKiller"
    }

    /** Most recently observed cookies, indexed by host, for plugin compatibility. */
    val savedCookies: MutableMap<String, Map<String, String>> = java.util.concurrent.ConcurrentHashMap()

    /** Returns the host client's user-agent and cookie-jar headers for [url]. */
    fun getCookieHeaders(url: String): Headers {
        val builder = Headers.Builder().set("user-agent", USER_AGENT)
        val httpUrl = url.toHttpUrlOrNull() ?: return builder.build()
        val cookies = runCatching {
            app.baseClient.cookieJar.loadForRequest(httpUrl)
                .associate { cookie -> cookie.name to cookie.value }
        }.getOrDefault(emptyMap())
        if (cookies.isNotEmpty()) {
            savedCookies[httpUrl.host] = cookies
            builder["Cookie"] = cookies.entries.joinToString("; ") { (name, value) -> "$name=$value" }
        }
        return builder.build()
    }

    /** Preserve the normal CloudStream request path and shared cookie jar. */
    override fun intercept(chain: Interceptor.Chain): Response =
        chain.proceed(chain.request())
}
