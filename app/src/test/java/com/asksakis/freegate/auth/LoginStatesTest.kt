package com.asksakis.freegate.auth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

class LoginStatesTest {

    private var clock = 1_000L
    private val logins = LoginStates { clock }

    @Test
    fun `a login on the internal URL does not cover the external URL`() {
        logins[INTERNAL].succeeded("token")

        assertTrue(logins[INTERNAL].isFresh())
        assertFalse(logins[EXTERNAL].isFresh())
        assertNull(logins[EXTERNAL].token)
    }

    @Test
    fun `a refused login on one address does not delay the other`() {
        logins[INTERNAL].failed(REFUSED)

        assertTrue(logins[INTERNAL].isCoolingDown())
        assertFalse(logins[EXTERNAL].isCoolingDown())
    }

    @Test
    fun `a trailing slash is the same address`() {
        logins["$INTERNAL/"].succeeded("token")

        assertEquals("token", logins[INTERNAL].token)
    }

    @Test
    fun `a login goes stale before the 24 hour Frigate session ends`() {
        logins[INTERNAL].succeeded("token")

        clock += TimeUnit.HOURS.toMillis(19)
        assertTrue(logins[INTERNAL].isFresh())
        clock += TimeUnit.HOURS.toMillis(1)
        assertFalse(logins[INTERNAL].isFresh())
    }

    @Test
    fun `the cooldown ends after a minute or with a successful login`() {
        logins[INTERNAL].failed(REFUSED)
        clock += TimeUnit.MINUTES.toMillis(1)
        assertFalse(logins[INTERNAL].isCoolingDown())

        logins[INTERNAL].failed(REFUSED)
        logins[INTERNAL].succeeded("token")
        assertFalse(logins[INTERNAL].isCoolingDown())
    }

    @Test
    fun `an unreachable server does not start the cooldown`() {
        logins[EXTERNAL].failed(ConnectException("unreachable"))

        assertFalse(logins[EXTERNAL].isCoolingDown())
    }

    @Test
    fun `a timeout holds back only the callers that waited for it`() {
        logins[EXTERNAL].failed(SocketTimeoutException("connect timed out"))

        assertTrue(logins[EXTERNAL].isCoolingDown())
        clock += TimeUnit.SECONDS.toMillis(2)
        assertFalse(logins[EXTERNAL].isCoolingDown())
    }

    @Test
    fun `clear forgets every address`() {
        logins[INTERNAL].succeeded("token")
        logins[EXTERNAL].failed(REFUSED)

        logins.clear()

        assertFalse(logins[INTERNAL].isFresh())
        assertFalse(logins[EXTERNAL].isCoolingDown())
    }

    private companion object {
        const val INTERNAL = "https://192.168.1.10:8971"
        const val EXTERNAL = "https://frigate.example.com"
        val REFUSED = IllegalStateException("Login HTTP 401")
    }
}
