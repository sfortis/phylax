package com.asksakis.freegate.auth

import android.content.Context
import android.util.Log
import android.webkit.CookieManager
import com.asksakis.freegate.utils.ClientCertManager
import com.asksakis.freegate.utils.OkHttpClientFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URL

/**
 * Authenticates against Frigate's `/api/login` and distributes the resulting
 * `frigate_token` cookie to both the Android WebView cookie store (for the WebView UI)
 * and any out-of-band consumer via [getCookieHeader] (for the notification WebSocket).
 *
 * Single point of truth for the session — re-login happens on demand or after a 401.
 */
class FrigateAuthManager private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val credentials = CredentialsStore.getInstance(appContext)
    private val clientCertManager = ClientCertManager.getInstance(appContext)
    private val logins = LoginStates()

    /**
     * Ensure a fresh token exists for [baseUrl]. Returns true on success. Forces a
     * fresh login if [force] is set (e.g. after a 401). Safe to call from any thread.
     */
    suspend fun ensureLoggedIn(baseUrl: String, force: Boolean = false): Boolean =
        withContext(Dispatchers.IO) {
            if (!credentials.hasCredentials()) {
                // No credentials configured: this is either a no-auth Frigate or
                // the user hasn't filled them in yet. Either way, returning false
                // here makes the caller's retry loop block forever — instead
                // return true so the WS / config calls fire WITHOUT a cookie.
                // Frigate without auth answers them; Frigate with auth will 401
                // and surface that to the user via the normal failure path.
                Log.d(TAG, "No credentials configured; proceeding without login")
                return@withContext true
            }
            val login = logins[baseUrl]
            login.mutex.withLock {
                if (!force && login.isFresh()) return@withLock true
                if (!force && login.isCoolingDown()) {
                    // A deployment whose auth is done by a reverse proxy has no working
                    // /api/login, so every caller would otherwise POST it again on its own
                    // cadence: the stats poller alone retried twelve times a minute while
                    // the app was open. The cooldown keeps one attempt per minute; anything
                    // that genuinely warrants an immediate retry (a 401 from a consumer, a
                    // profile swap, edited credentials) clears it via [invalidate].
                    Log.d(TAG, "Login retry suppressed; previous attempt failed recently")
                    return@withLock false
                }
                runCatching { performLogin(baseUrl) }
                    .onSuccess { login.succeeded(it) }
                    .onFailure { e ->
                        login.failed(e)
                        Log.e(TAG, "Frigate login failed: ${e.message}")
                    }
                    .isSuccess
            }
        }

    /**
     * Cookie header value for out-of-band HTTP/WS calls, or null when no session is
     * available at all.
     *
     * The session this class established on [baseUrl] is preferred. When there is none, the
     * `frigate_token` the WebView holds for it is used instead. A user who signed in on
     * Frigate's own login page inside the app never hands us credentials to log in with, so
     * without this fallback the WebSocket presents nothing, collects 401s and reports
     * "Sign-in needed" while the camera view works perfectly (issue #25).
     *
     * The borrowed cookie expires on Frigate's own schedule and is only refreshed when the
     * user opens the app again, so credentials in Settings remain the only way to keep
     * notifications working through long stretches in the background.
     */
    fun getCookieHeader(baseUrl: String): String? =
        (logins[baseUrl].token ?: webViewToken(baseUrl))?.let { "$TOKEN_PREFIX$it" }

    /**
     * Read `frigate_token` out of the WebView cookie store. [CookieManager] hands back the
     * whole `name=value; name=value` line for the host, so the token is picked out of it.
     * Wrapped because the call can throw while the system WebView package is being updated,
     * and a missing cookie is a normal outcome rather than an error.
     */
    private fun webViewToken(baseUrl: String): String? {
        val raw = runCatching { CookieManager.getInstance().getCookie(baseUrl) }
            .onFailure { Log.w(TAG, "WebView cookie store unavailable: ${it.message}") }
            .getOrNull() ?: return null
        return raw.split(';')
            .asSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith(TOKEN_PREFIX) }
            ?.removePrefix(TOKEN_PREFIX)
            ?.takeIf { it.isNotEmpty() }
            ?.also { Log.d(TAG, "Using the WebView session for out-of-band calls") }
    }

    /**
     * Clear the cached tokens of every address. The next consumer that needs auth will
     * re-login, without waiting out the failure cooldown: every caller of this reacts to
     * something that makes an immediate retry meaningful (a 401 response, a profile swap,
     * credentials the user just edited).
     */
    fun invalidate() {
        logins.clear()
    }

    private fun performLogin(baseUrl: String): String {
        val loginUrl = loginUrl(baseUrl)
        val body = JSONObject()
            .put("user", credentials.getUsername())
            .put("password", credentials.getPassword())
            .toString()
            .toRequestBody(JSON_MEDIA)

        // The page load waits for this call, so an address that drops packets must fail fast.
        // Reading gets longer: Frigate hashes the password, which is slow on a small server.
        val client = OkHttpClientFactory.build(
            baseUrl,
            clientCertManager,
            OkHttpClientFactory.Timeouts(connectSeconds = 5, readSeconds = 10),
        )
        val req = Request.Builder()
            .url(loginUrl)
            .post(body)
            .header("User-Agent", "FrigateViewer/1.0 AuthManager")
            .build()

        Log.d(TAG, "POST $loginUrl")
        client.newCall(req).execute().use { response ->
            check(response.isSuccessful) { "Login HTTP ${response.code}" }
            val setCookie = response.headers("Set-Cookie")
            val raw = setCookie.firstOrNull { it.startsWith("frigate_token=") }
                ?: error("No frigate_token in Set-Cookie")
            val token = parseCookieValue(raw, "frigate_token")
                ?: error("frigate_token Set-Cookie line couldn't be parsed: $raw")
            // CookieManager can throw while the system WebView package is being updated. The
            // token is still good for the background callers.
            runCatching { installCookie(baseUrl, raw) }
                .onFailure { Log.w(TAG, "WebView cookie store unavailable: ${it.message}") }
            return token
        }
    }

    private fun loginUrl(baseUrl: String): String {
        val normalized = baseUrl.trimEnd('/')
        return "$normalized/api/login"
    }

    private fun parseCookieValue(setCookieLine: String, name: String): String? {
        val prefix = "$name="
        val token = setCookieLine.split(';').firstOrNull()?.trim() ?: return null
        if (!token.startsWith(prefix)) return null
        return token.removePrefix(prefix)
    }

    private fun installCookie(baseUrl: String, cookieLine: String) {
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        // Pass the full Set-Cookie line through so Frigate's own attributes
        // (Max-Age, HttpOnly, SameSite, Secure) survive — re-emitting only
        // `Path=/` strips flags that some Frigate auth-proxy versions check
        // before honouring the cookie on the very next request, which we'd
        // otherwise observe as an immediate redirect back to /login.
        cm.setCookie(baseUrl, cookieLine)
        cm.flush()
        // The attributes are what mattered when a re-emitted cookie was rejected, so they
        // stay. The value never appears: this line reaches shared log bundles, and a session
        // token is the one thing in them that could let someone in.
        val attributes = cookieLine.substringAfter(';', "").trim().ifEmpty { "none" }
        Log.d(TAG, "Installed frigate_token for $baseUrl (attributes: $attributes)")
    }

    companion object {
        private const val TAG = "FrigateAuthManager"
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private const val TOKEN_PREFIX = "frigate_token="

        @Volatile
        private var INSTANCE: FrigateAuthManager? = null

        fun getInstance(context: Context): FrigateAuthManager =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: FrigateAuthManager(context).also { INSTANCE = it }
            }
    }
}
