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
    private var serverId: String? = null
    private var followedAtMs = 0L

    fun follow(target: DeepLinkRouter.Target, serverId: String?) {
        this.target = target
        this.serverId = serverId
        followedAtMs = now()
    }

    /**
     * The last followed link, or null when there is none, when it is too old to open again,
     * or when it belongs to a server other than [serverId].
     */
    fun recent(serverId: String?): DeepLinkRouter.Target? =
        target?.takeIf { serverId == this.serverId && now() - followedAtMs < REOPEN_WINDOW_MS }

    private companion object {
        /** Long enough for an unreachable address to time out and the other one to take over. */
        const val REOPEN_WINDOW_MS = 60_000L
    }
}
