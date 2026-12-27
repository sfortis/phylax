package com.asksakis.freegate.ui.home

import com.asksakis.freegate.notifications.DeepLinkRouter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FollowedDeepLinkTest {

    private var clock = 5_000L
    private val followed = FollowedDeepLink { clock }
    private val review = DeepLinkRouter.Target.Review("1700000000.1-abc")

    @Test
    fun `a link opens again when the address changes soon after the tap`() {
        followed.follow(review, "home")
        clock += 59_000

        assertEquals(review, followed.recent("home"))
    }

    @Test
    fun `an old link does not open again`() {
        followed.follow(review, "home")
        clock += 60_000

        assertNull(followed.recent("home"))
    }

    @Test
    fun `a link of another server does not open`() {
        followed.follow(review, "home")

        assertNull(followed.recent("cabin"))
    }
}
