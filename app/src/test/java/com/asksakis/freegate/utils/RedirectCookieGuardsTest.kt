package com.asksakis.freegate.utils

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The two servers listen on the same machine on different ports. The tests for another host
 * reach the second server as `127.0.0.1` and the origin as `localhost`, which OkHttp treats
 * as different hosts.
 */
class RedirectCookieGuardsTest {

    private lateinit var origin: MockWebServer
    private lateinit var other: MockWebServer

    @Before
    fun setUp() {
        origin = MockWebServer().apply { start() }
        other = MockWebServer().apply { start() }
    }

    @After
    fun tearDown() {
        origin.shutdown()
        other.shutdown()
    }

    private fun redirectTo(location: String) = MockResponse().setResponseCode(302).setHeader("Location", location)

    private fun get(client: OkHttpClient, path: String) = client.newCall(
        Request.Builder()
            .url(origin.url(path).newBuilder().host("localhost").build())
            .header("Cookie", "frigate_token=secret")
            .build(),
    ).execute().use { it.code }

    private val httpClient = OkHttpClient.Builder().addNetworkInterceptor(CrossHostCookieGuard).build()
    private val wsStyleClient = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .addInterceptor(SameHostRedirects)
        .build()

    @Test
    fun `cookie is removed on a redirect to another host`() {
        origin.enqueue(redirectTo(other.url("/landing").newBuilder().host("127.0.0.1").build().toString()))
        other.enqueue(MockResponse())

        assertEquals(200, get(httpClient, "/api/stats"))
        origin.takeRequest()
        assertNull(other.takeRequest().getHeader("Cookie"))
    }

    @Test
    fun `cookie stays on a redirect to the same host`() {
        origin.enqueue(redirectTo("/api/stats/"))
        origin.enqueue(MockResponse())

        assertEquals(200, get(httpClient, "/api/stats"))
        origin.takeRequest()
        assertEquals("frigate_token=secret", origin.takeRequest().getHeader("Cookie"))
    }

    @Test
    fun `cookie is removed on a redirect to another port of the same host`() {
        origin.enqueue(redirectTo(other.url("/landing").newBuilder().host("localhost").build().toString()))
        other.enqueue(MockResponse())

        assertEquals(200, get(httpClient, "/api/stats"))
        origin.takeRequest()
        assertNull(other.takeRequest().getHeader("Cookie"))
    }

    @Test
    fun `redirect to another port of the same host is not followed`() {
        origin.enqueue(redirectTo(other.url("/ws").newBuilder().host("localhost").build().toString()))

        assertEquals(302, get(wsStyleClient, "/ws"))
        assertEquals(0, other.requestCount)
    }

    @Test
    fun `same-host redirect is followed with the cookie`() {
        origin.enqueue(redirectTo("/ws/"))
        origin.enqueue(MockResponse())

        assertEquals(200, get(wsStyleClient, "/ws"))
        origin.takeRequest()
        assertEquals("frigate_token=secret", origin.takeRequest().getHeader("Cookie"))
    }

    @Test
    fun `redirect to another host is not followed`() {
        origin.enqueue(redirectTo(other.url("/ws").newBuilder().host("127.0.0.1").build().toString()))

        assertEquals(302, get(wsStyleClient, "/ws"))
        assertEquals(0, other.requestCount)
    }

    @Test
    fun `http to https upgrade on the same host is safe on any port`() {
        assertTrue(isSafeHop("http://frigate.lan/api".toHttpUrl(), "https://frigate.lan/api".toHttpUrl()))
        assertTrue(isSafeHop("http://frigate.lan:8971/api".toHttpUrl(), "https://frigate.lan/api".toHttpUrl()))
    }

    @Test
    fun `https hop to another port, a downgrade or another host is not safe`() {
        assertFalse(isSafeHop("https://frigate.lan/api".toHttpUrl(), "https://frigate.lan:8443/api".toHttpUrl()))
        assertFalse(isSafeHop("https://frigate.lan/api".toHttpUrl(), "http://frigate.lan/api".toHttpUrl()))
        assertFalse(isSafeHop("http://frigate.lan/api".toHttpUrl(), "https://other.lan/api".toHttpUrl()))
    }
}
