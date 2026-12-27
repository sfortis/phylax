package com.asksakis.freegate.notifications

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkPresenceTest {

    private val presence = NetworkPresence<String> { it != IMS }

    @Test
    fun `losing Wi-Fi while mobile data is up is not offline`() {
        presence.available("wifi")
        presence.available("mobile")

        assertFalse(presence.lost("wifi"))
    }

    @Test
    fun `losing the last network is offline until another one appears`() {
        presence.available("wifi")

        assertTrue(presence.lost("wifi"))
        presence.available("mobile")
        assertFalse(presence.isOffline())
    }

    @Test
    fun `a network without Internet access does not count`() {
        presence.available("wifi")
        presence.available(IMS)

        assertTrue(presence.lost("wifi"))
    }

    private companion object {
        const val IMS = "ims"
    }
}
