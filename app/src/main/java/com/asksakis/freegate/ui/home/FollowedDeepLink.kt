package com.asksakis.freegate.ui.home

import android.os.SystemClock
import com.asksakis.freegate.notifications.DeepLinkRouter

/**
 * Remembers the notification link that was opened last, for a short time.
 *
 * The server address can change just after a tap, for example when the phone wakes up away
 * from home. The page then loads again from the new address, and without this memory it
 * would open the start page instead of the review the user tapped (issue #46).
 */
internal class FollowedDeepLink(private val now: () -> Long = SystemClock::elapsedRealtime) {

    private var target: DeepLinkRouter.Target? = null
    private var followedAtMs = 0L

    fun follow(target: DeepLinkRouter.Target) {
        this.target = target
        followedAtMs = now()
    }

    /** The last followed link, or null when there is none or it is too old to open again. */
    fun recent(): DeepLinkRouter.Target? = target?.takeIf { now() - followedAtMs < REOPEN_WINDOW_MS }

    fun clear() {
        target = null
    }

    private companion object {
        /** Long enough for an unreachable address to time out and the other one to take over. */
        const val REOPEN_WINDOW_MS = 60_000L
    }
}
