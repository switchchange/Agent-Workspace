package com.bubu.agentworkspace.ai.adapter

import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.net.URLDecoder
import java.util.concurrent.TimeUnit
import okhttp3.Authenticator
import okhttp3.Credentials
import okhttp3.OkHttpClient

/**
 * Builds an isolated [OkHttpClient] per agent instance (no shared connection pool
 * or proxy state across agents), optionally routing through a per-agent HTTP or
 * SOCKS proxy URL such as `http://127.0.0.1:8080`, `http://user:pass@host:8080`,
 * `socks5://127.0.0.1:1080`, or `127.0.0.1:8080`.
 */
object ProxyClientBuilder {

    fun build(
        proxyUrl: String? = null,
        proxyUsername: String? = null,
        proxyPassword: String? = null,
        readTimeoutSeconds: Long = 120L,
    ): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .readTimeout(readTimeoutSeconds, TimeUnit.SECONDS)
        parseProxy(proxyUrl)?.let { builder.proxy(it) }
        val (embeddedUser, embeddedPass) = parseProxyCredentials(proxyUrl)
        val effectiveUser = proxyUsername?.trim()?.takeIf { it.isNotEmpty() } ?: embeddedUser
        val effectivePass = proxyPassword?.takeIf { it.isNotEmpty() } ?: embeddedPass.orEmpty()
        if (!effectiveUser.isNullOrEmpty()) {
            builder.proxyAuthenticator(
                Authenticator { _, response ->
                    // Fail closed after one attempt so bad credentials never loop on HTTP 407.
                    if (response.request.header("Proxy-Authorization") != null) {
                        null
                    } else {
                        response.request.newBuilder()
                            .header("Proxy-Authorization", Credentials.basic(effectiveUser, effectivePass))
                            .build()
                    }
                },
            )
        }
        return builder.build()
    }

    fun parseProxy(raw: String?): Proxy? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        return runCatching {
            val withScheme = if ("://" in trimmed) trimmed else "http://$trimmed"
            val uri = URI(withScheme)
            val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
            val port = if (uri.port > 0) uri.port else 8080
            val type = if (uri.scheme.orEmpty().startsWith("socks", ignoreCase = true)) {
                Proxy.Type.SOCKS
            } else {
                Proxy.Type.HTTP
            }
            Proxy(type, InetSocketAddress.createUnresolved(host, port))
        }.getOrNull()
    }

    private fun parseProxyCredentials(raw: String?): Pair<String?, String?> {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null to null
        return runCatching {
            val withScheme = if ("://" in trimmed) trimmed else "http://$trimmed"
            val userInfo = URI(withScheme).rawUserInfo?.takeIf { it.isNotBlank() } ?: return null to null
            val idx = userInfo.indexOf(':')
            if (idx < 0) {
                URLDecoder.decode(userInfo, "UTF-8") to ""
            } else {
                val u = URLDecoder.decode(userInfo.substring(0, idx), "UTF-8")
                val p = URLDecoder.decode(userInfo.substring(idx + 1), "UTF-8")
                u to p
            }
        }.getOrDefault(null to null)
    }

    /** "HTTP 429 RESOURCE_EXHAUSTED: message" from provider JSON, never the key. */
    fun describeHttpError(code: Int, body: String): String {
        val detail = runCatching {
            val root = org.json.JSONObject(body)
            val err = root.optJSONObject("error")
            val status = err?.optString("status").orEmpty()
                .ifBlank { err?.optString("type").orEmpty() }
                .ifBlank { err?.optString("code").orEmpty() }
            val message = err?.optString("message").orEmpty()
                .ifBlank { root.optString("message") }
            listOf(status, message).filter { it.isNotBlank() }.joinToString(": ")
        }.getOrDefault("")
        val clean = detail.replace(Regex("(?i)(api[_-]?key|bearer)\\s*[:=]\\s*\\S+"), "$1=***")
            .take(300)
        return if (clean.isBlank()) "HTTP $code" else "HTTP $code $clean"
    }

    fun classifyHttpError(code: Int): String = when {
        code == 401 || code == 403 -> "http_401"
        code == 407 -> "proxy_auth_required"
        code == 429 -> "http_429"
        code in 400..499 -> "http_4xx"
        code >= 500 -> "http_5xx"
        else -> "http_error"
    }
}
