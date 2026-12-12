package com.kingzcheung.xime.clipboard.sync

/** Coalesce push and foreground requests. Only push notifications may run while hidden. */
internal class MediaPullRequests {
    private var background = false
    private var foreground = false

    fun request(fromPush: Boolean) {
        if (fromPush) background = true else foreground = true
    }

    fun pending(visible: Boolean): Boolean = background || (visible && foreground)

    /** Returns the permission for the current attempt. New requests during I/O stay queued. */
    fun take(visible: Boolean): Boolean? {
        if (!pending(visible)) return null
        return background.also { clear() }
    }

    fun clear() {
        background = false
        foreground = false
    }
}

/** Delay to the next poll. Connection changes wake an idle worker through the push flow. */
internal fun fallbackDelay(now: Long, lastPullAt: Long, interval: Long, visible: Boolean, connected: Boolean): Long? =
    when {
        !visible || connected || interval <= 0 -> null
        lastPullAt == Long.MIN_VALUE -> 0L
        else -> (interval - (now - lastPullAt)).coerceAtLeast(0L)
    }
