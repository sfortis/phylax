package com.asksakis.freegate.utils

import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Response

// Callers add the Frigate session cookie to the request itself, and OkHttp keeps a Cookie
// header on every redirect it follows. It removes only the Authorization header when a
// redirect leaves the host. The two interceptors below keep session cookies on the host
// they were meant for.

/**
 * True when a request may carry its cookies from [from] to [to]. The hop must stay on the
 * same host and must not drop from https to http. It must also keep the port, except for an
 * upgrade from http to https: server rules often move such a request to another port, and
 * the cookies already travelled unencrypted on the http hop.
 */
internal fun isSafeHop(from: HttpUrl, to: HttpUrl): Boolean {
    if (!to.host.equals(from.host, ignoreCase = true)) return false
    if (from.isHttps && !to.isHttps) return false
    return to.port == from.port || (!from.isHttps && to.isHttps)
}

/**
 * Network interceptor that removes the Cookie header from a redirect hop that leaves the
 * host of the original request or drops from https to http. It sees every hop of an HTTP
 * call, but OkHttp never runs network interceptors for a WebSocket upgrade, so WebSocket
 * clients use [SameHostRedirects] instead.
 */
internal object CrossHostCookieGuard : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.header("Cookie") == null) return chain.proceed(request)
        if (isSafeHop(chain.call().request().url, request.url)) return chain.proceed(request)
        return chain.proceed(request.newBuilder().removeHeader("Cookie").build())
    }
}

/**
 * Application interceptor for a client with redirects turned off. It follows a redirect
 * only when it stays on the same host and does not drop from https to http. Any other
 * redirect is returned unfollowed, so the caller sees the 3xx answer.
 */
internal object SameHostRedirects : Interceptor {
    private const val MAX_REDIRECTS = 5

    override fun intercept(chain: Interceptor.Chain): Response {
        var request = chain.request()
        var response = chain.proceed(request)
        repeat(MAX_REDIRECTS) {
            val target = safeTarget(response) ?: return response
            response.close()
            request = request.newBuilder().url(target).build()
            response = chain.proceed(request)
        }
        return response
    }

    private fun safeTarget(response: Response): HttpUrl? {
        if (!response.isRedirect) return null
        val from = response.request.url
        val to = response.header("Location")?.let(from::resolve) ?: return null
        return to.takeIf { isSafeHop(from, it) }
    }
}
