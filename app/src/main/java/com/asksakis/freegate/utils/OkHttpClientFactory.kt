package com.asksakis.freegate.utils

import android.content.Context
import android.util.Base64
import android.util.Log
import androidx.preference.PreferenceManager
import com.asksakis.freegate.auth.CloudflareAccess
import com.asksakis.freegate.auth.CredentialsStore
import com.asksakis.freegate.ha.HaIngress
import com.asksakis.freegate.ha.HaInternalRequest
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/**
 * Builds OkHttp clients for Frigate traffic.
 *
 * TLS posture depends on the URL: private/LAN hosts (RFC1918, loopback, link-local,
 * .local/.lan) keep the permissive "trust-all + any-hostname" behavior that lets users
 * connect to self-signed Frigate instances. Public hosts fall back to the platform trust
 * store and standard hostname verification when [strictTls] is set — otherwise we stay
 * permissive because Frigate is commonly exposed with self-signed certs even externally.
 *
 * Client certificates (mTLS) are always applied if configured.
 *
 * **Caching:** one base client is built per unique TLS key and reused across callers.
 * Callers apply their own timeouts/ping intervals via `newBuilder()` on the base,
 * keeping a single shared dispatcher, connection pool, and TLS context.
 */
object OkHttpClientFactory {

    private const val TAG = "OkHttpClientFactory"

    data class Timeouts(
        val connectSeconds: Long = 15,
        val readSeconds: Long = 15,
        val pingSeconds: Long = 0, // 0 = disabled
    )

    private data class CacheKey(val permissiveTls: Boolean, val certAlias: String?)

    private val cache = ConcurrentHashMap<CacheKey, OkHttpClient>()

    /**
     * Build a client for [baseUrl]. [strictTls] explicit override wins; otherwise the user
     * `strict_tls_external` preference decides for public hosts. Private/LAN URLs are
     * always trust-all (self-signed Frigate is the common case there).
     */
    fun build(
        baseUrl: String,
        clientCertManager: ClientCertManager,
        timeouts: Timeouts = Timeouts(),
        strictTls: Boolean? = null,
    ): OkHttpClient {
        val context = clientCertManager.appContext
        val effectiveStrict = strictTls
            ?: PreferenceManager.getDefaultSharedPreferences(context)
                .getBoolean("strict_tls_external", false)
        val permissiveTls = !(effectiveStrict && !UrlUtils.isPrivateIpUrl(baseUrl))
        val certAlias = clientCertManager.getSavedAlias()
        val key = CacheKey(permissiveTls, certAlias)
        val base = cache[key] ?: buildAndMaybeCache(key, certAlias, clientCertManager)

        val builder = base.newBuilder()
            .connectTimeout(timeouts.connectSeconds, TimeUnit.SECONDS)
            .readTimeout(timeouts.readSeconds, TimeUnit.SECONDS)
        if (timeouts.pingSeconds > 0) {
            builder.pingInterval(timeouts.pingSeconds, TimeUnit.SECONDS)
        }
        return builder.build()
    }

    /**
     * Build a client for a WebSocket upgrade to [baseUrl]. Network interceptors never run
     * for an upgrade, so [CrossHostCookieGuard] cannot protect its cookies, and OkHttp
     * would keep them on a redirect to any host. This client follows only same-host
     * redirects ([SameHostRedirects]). It is also the only client that adds the Cloudflare
     * Access cookie to an upgrade, so a WebSocket built any other way never carries it.
     */
    fun buildWebSocket(
        baseUrl: String,
        clientCertManager: ClientCertManager,
        timeouts: Timeouts = Timeouts(),
    ): OkHttpClient = build(baseUrl, clientCertManager, timeouts).newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .addInterceptor(CloudflareAccess.WebSocketCookieInterceptor)
        .addInterceptor(SameHostRedirects)
        .build()

    /** Drop cached clients. Call when mTLS state (cert alias) changes. */
    fun invalidate() {
        cache.clear()
    }

    /**
     * Build the base client for [key] and cache it, unless it is not the client the user
     * configured.
     *
     * A saved certificate alias whose key will not load right now yields a client with no
     * client certificate at all. KeyChain refuses while the device is still locked after a
     * reboot, which is exactly when the boot receiver and the revive alarm start the
     * listener. Caching that client would hand it to every later call in this process, so
     * mTLS would stay broken long after the key became readable, while the camera view kept
     * working because the WebView asks KeyChain again on every request. Leaving it uncached
     * costs one KeyChain lookup per call for as long as the failure lasts, and none once it
     * succeeds.
     */
    private fun buildAndMaybeCache(
        key: CacheKey,
        certAlias: String?,
        clientCertManager: ClientCertManager,
    ): OkHttpClient {
        val keyManagers = clientCertManager.buildKeyManagers()
        val client = buildBase(key, keyManagers, clientCertManager)
        if (certAlias == null || keyManagers != null) {
            cache[key] = client
        } else {
            Log.w(TAG, "Client certificate '$certAlias' is configured but unavailable; not caching this client")
        }
        return client
    }

    private fun buildBase(
        key: CacheKey,
        keyManagers: Array<javax.net.ssl.KeyManager>?,
        clientCertManager: ClientCertManager,
    ): OkHttpClient {
        val builder = OkHttpClient.Builder()

        if (key.permissiveTls) {
            val trustAll = arrayOf<X509TrustManager>(TrustAllManager)
            val ssl = SSLContext.getInstance("TLS").apply {
                init(keyManagers, trustAll, SecureRandom())
            }
            builder.sslSocketFactory(ssl.socketFactory, trustAll[0])
            builder.hostnameVerifier(HostnameVerifier { _, _ -> true })
        } else if (keyManagers != null) {
            val defaultTm = SystemDefaultTrustManager
            val ssl = SSLContext.getInstance("TLS").apply {
                init(keyManagers, arrayOf(defaultTm), SecureRandom())
            }
            builder.sslSocketFactory(ssl.socketFactory, defaultTm)
        }
        // else: strict + no mTLS → use OkHttp platform defaults (no override).

        builder.addInterceptor(BasicAuthInterceptor(clientCertManager.appContext))
        // Cloudflare Access (e.g. a Cloudflare Tunnel with email one-time PIN): reuse the
        // session the user signed in to in the WebView, and report its login redirect as
        // a 401 instead of following it to an HTML login page. Added before the Home
        // Assistant interceptor so that one never sees the login redirect: it would read
        // the 401 as a stale ingress session and keep fetching new ones.
        builder.addInterceptor(CloudflareAccess.LoginRedirectInterceptor)
        // Home Assistant panel URLs: rewrite to ingress and add the session cookie (#25).
        builder.addInterceptor(HaIngress.interceptor(clientCertManager.appContext))
        // Keep the session cookies that callers set on the host they asked for.
        builder.addNetworkInterceptor(CrossHostCookieGuard)
        builder.addNetworkInterceptor(HaIngress.cookieGuard(clientCertManager.appContext))
        builder.addNetworkInterceptor(CloudflareAccess.CookieInterceptor)

        return builder.build()
    }

    /**
     * Preemptive HTTP Basic Auth for requests headed at the user's own Frigate
     * deployment. When a reverse proxy in front of Frigate gates the API with
     * Basic Auth, our background WebSocket / snapshot / login calls would fail
     * with 401 — they have no way to handle a challenge round-trip. Stamping
     * the header up front (only when the URL host matches one the user has
     * configured here, and only when they've stored credentials) means the
     * same user/password works for both proxy auth and Frigate's own login.
     *
     * Credentials and configured URLs are read fresh on every request via
     * SharedPreferences, so changes in Settings take effect without rebuilding
     * the client.
     */
    private class BasicAuthInterceptor(private val appContext: Context) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): okhttp3.Response {
            val request = chain.request()
            // Calls to Home Assistant itself must not carry the Frigate credentials.
            if (request.tag(HaInternalRequest::class.java) != null) return chain.proceed(request)
            val header = authHeaderFor(request.url)
                ?: return chain.proceed(request)
            return chain.proceed(request.newBuilder().header("Authorization", header).build())
        }

        private fun authHeaderFor(url: HttpUrl): String? {
            val store = CredentialsStore.getInstance(appContext)
            val user = store.getUsername() ?: return null
            val pass = store.getPassword() ?: return null
            if (!urlMatchesConfiguredHost(url)) return null
            val encoded = Base64.encodeToString("$user:$pass".toByteArray(), Base64.NO_WRAP)
            return "Basic $encoded"
        }

        private fun urlMatchesConfiguredHost(url: HttpUrl): Boolean {
            val prefs = PreferenceManager.getDefaultSharedPreferences(appContext)
            val hosts = listOfNotNull(
                prefs.getString("internal_url", null),
                prefs.getString("external_url", null),
            ).mapNotNull { it.toHttpUrlOrNull()?.host?.lowercase() }
            return url.host.lowercase() in hosts
        }
    }

    private object TrustAllManager : X509TrustManager {
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        // Empty by design — "trust-all" mode accepts every chain without validation.
        @Suppress("EmptyFunctionBlock")
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) { /* no-op */ }
        @Suppress("EmptyFunctionBlock")
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) { /* no-op */ }
    }

    private val SystemDefaultTrustManager: X509TrustManager by lazy {
        val factory = javax.net.ssl.TrustManagerFactory.getInstance(
            javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm()
        )
        factory.init(null as java.security.KeyStore?)
        factory.trustManagers.first { it is X509TrustManager } as X509TrustManager
    }
}
