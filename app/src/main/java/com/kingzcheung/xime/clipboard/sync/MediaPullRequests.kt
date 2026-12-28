package com.kingzcheung.xime.clipboard.sync

/** Coalesce explicit requests. Timed fallback is evaluated separately, so reconnect cancels it. */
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
