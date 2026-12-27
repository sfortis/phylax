package com.asksakis.freegate.auth

import kotlinx.coroutines.sync.Mutex
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * The Frigate login on one server address.
 *
 * [mutex] lets one login run at a time per address, so an attempt that hangs on an
 * unreachable LAN address does not hold up the login on the external one.
 */
internal class LoginState(private val now: () -> Long) {

    val mutex = Mutex()

    @Volatile var token: String? = null
        private set
    @Volatile private var issuedAtMs = 0L
    @Volatile private var retryAtMs = 0L

    fun succeeded(token: String) {
        issuedAtMs = now()
        retryAtMs = 0L
        this.token = token
    }

    /**
     * Records why a login failed. An unreachable server ([IOException]) has refused nothing.
     * Right after a network switch the first attempt often fails that way, and a cooldown
     * here would send the page load that follows to the login form.
     *
     * A timeout is the exception. The callers that waited for [mutex] meanwhile would each
     * wait for their own timeout, one after the other, so they share this result instead.
     */
    fun failed(cause: Throwable) {
        val cooldownMs = when (cause) {
            is InterruptedIOException -> TIMEOUT_COOLDOWN_MS
            is IOException -> 0L
            else -> LOGIN_RETRY_COOLDOWN_MS
        }
        retryAtMs = now() + cooldownMs
    }

    fun isFresh(): Boolean = token != null && now() - issuedAtMs < TOKEN_REFRESH_AFTER_MS

    fun isCoolingDown(): Boolean = now() < retryAtMs

    private companion object {
        /** Refresh the token proactively once a day. Frigate defaults to 24h. */
        val TOKEN_REFRESH_AFTER_MS = TimeUnit.HOURS.toMillis(20)

        /**
         * How long a failed login suppresses the next attempt. One minute matches the
         * WebSocket's own reconnect backoff ceiling, so the listener still retries on
         * roughly every reconnect cycle while high-frequency callers stop hammering an
         * endpoint that has already refused them.
         */
        val LOGIN_RETRY_COOLDOWN_MS = TimeUnit.MINUTES.toMillis(1)

        /** Only long enough to answer the callers that already waited for the timeout. */
        const val TIMEOUT_COOLDOWN_MS = 2_000L
    }
}

/**
 * One [LoginState] per server address. The WebView sends a session cookie only to the host
 * that set it, so a login on the internal URL does not cover the external URL of the same
 * server.
 */
internal class LoginStates(private val now: () -> Long = System::currentTimeMillis) {

    private val byAddress = ConcurrentHashMap<String, LoginState>()

    operator fun get(baseUrl: String): LoginState =
        byAddress.getOrPut(baseUrl.trimEnd('/')) { LoginState(now) }

    fun clear() = byAddress.clear()
}
