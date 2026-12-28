package com.kingzcheung.xime.plugin.core.sync

import com.kingzcheung.xime.plugin.core.api.ClipboardProfile
import com.kingzcheung.xime.plugin.core.api.ClipboardSyncPlugin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Clipboard I/O and session state belong to one host dispatcher; transport may suspend on IO. */
data class SyncClipboardSnapshot(val text: String?, val revision: Long, val sensitive: Boolean = false)

interface SyncClipboardPort {
    fun read(): SyncClipboardSnapshot
    /** Recheck immediately before writing. Android cannot provide an OS-wide atomic compare/set. */
    fun writeIfUnchanged(expected: SyncClipboardSnapshot, text: String): Boolean
}

/** The peer may have accepted this copy. Only a new local copy may send it again. */
interface ClipboardPushOutcomeUnknown

/** One serial pump; at most the latest local copy is retained across network failures. */
class ClipboardSyncSession(
    private val plugin: ClipboardSyncPlugin,
    private val clipboard: SyncClipboardPort,
    private val now: () -> Long,
    private val reportFailure: (Exception) -> Unit = {},
    private val maxTextBytes: Int = Int.MAX_VALUE,
    private val allowPush: () -> Boolean = { true },
    private val reportSuccess: () -> Unit = {},
    /**
     * Fixed retry waits instead of the doubling backoff. After the last one the session waits for an
     * event (a new copy or [retryNow]) instead of a timer, so an absent peer costs no wakeups.
     */
    private val retryDelaysMs: LongArray? = null,
) {
    private var pending: SyncClipboardSnapshot? = null
    private var lastObserved: SyncClipboardSnapshot? = null
    private var selfWritten: SyncClipboardSnapshot? = null
    private var generation = 0L
    private var active = true
    // Push and pull share one backoff: an offline peer doubles the wait up to a day, not every few seconds.
    private var retryDelay = FIRST_RETRY_MS
    private var retryAt = 0L
    private var failures = 0
    private var pumping = false
    val hasPendingPush: Boolean get() = pending != null
    /** Milliseconds until automatic network attempts resume; zero when not backing off. */
    val retryInMs: Long get() = (retryAt - now()).coerceAtLeast(0L)

    /** An explicit user refresh tries once now; a further failure keeps growing the backoff. */
    fun retryNow() { retryAt = 0L }

    private fun failed(error: Exception) {
        val fixed = retryDelaysMs
        if (fixed != null) {
            retryAt = fixed.getOrNull(failures)?.let { now() + it } ?: Long.MAX_VALUE
            failures++
        } else {
            retryAt = now() + retryDelay
            retryDelay = (retryDelay * 2).coerceAtMost(MAX_RETRY_MS)
        }
        reportFailure(error)
    }

    private fun succeeded() {
        retryAt = 0L; retryDelay = FIRST_RETRY_MS; failures = 0
        reportSuccess()
    }

    fun localChanged(snapshot: SyncClipboardSnapshot) {
        if (!active) return
        if (snapshot == lastObserved) return
        lastObserved = snapshot
        generation++
        if (!allowPush()) { pending = null; return }
        if (snapshot.sensitive || snapshot.text.isNullOrBlank()) { pending = null; return }
        if (snapshot == selfWritten) { pending = null; return }
        selfWritten = null
        pending = snapshot
        // A new copy replaces stale retries but does not bypass the active backoff.
    }

    fun close() { active = false; pending = null; generation++ }

    suspend fun pump(shouldPull: () -> Boolean) {
        check(!pumping) { "Clipboard sync must have one serial pump" }
        pumping = true
        try {
            if (!active) return
            // A receive-only connection must not get stuck retrying a forbidden upload.
            if (!allowPush()) pending = null
            val copy = pending
            if (copy != null) {
                if (clipboard.read() != copy) { pending = null }
                else {
                    if (now() < retryAt) return
                    val profile = ClipboardProfile.fromText(copy.text!!, "CyIME-Android")
                    if (profile.size > maxTextBytes || profile.text.contains('\u0000')) {
                        pending = null
                        reportFailure(IllegalArgumentException("文本超出同步服务支持的范围"))
                        return
                    }
                    try {
                        check(plugin.push(profile)) { "剪贴板推送未被接收" }
                        currentCoroutineContext().ensureActive()
                        if (!active) return
                        if (pending == copy) pending = null
                        succeeded()
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (error: Exception) {
                        if (error is ClipboardPushOutcomeUnknown) {
                            if (pending == copy) pending = null
                            reportFailure(error)
                        } else failed(error)
                        return
                    }
                }
            }
            if (pending != null || !shouldPull() || !active || now() < retryAt) return
            val before = clipboard.read()
            if (before.sensitive) return
            val requestGeneration = generation
            try {
                val remote = plugin.pull() ?: run { succeeded(); return }
                currentCoroutineContext().ensureActive()
                if (!active || !shouldPull() || generation != requestGeneration || clipboard.read() != before) return
                val bytes = remote.text.toByteArray(Charsets.UTF_8)
                require(remote.type == "text" && !remote.hasData && remote.dataName == null &&
                    remote.text.isNotBlank() && !remote.text.contains('\u0000') && bytes.size <= maxTextBytes &&
                    remote.hash == ClipboardProfile.sha256Hex(bytes)) { "远端剪贴板校验失败" }
                if (before.text != remote.text) {
                    if (!clipboard.writeIfUnchanged(before, remote.text)) {
                        return
                    }
                    selfWritten = clipboard.read()
                    lastObserved = selfWritten
                    if (pending == selfWritten) pending = null // Also tolerate synchronous host notifications.
                }
                plugin.acknowledgePull(remote.hash)
                succeeded()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { failed(error) }
        } finally { pumping = false }
    }
}

private const val FIRST_RETRY_MS = 5_000L
private const val MAX_RETRY_MS = 24 * 60 * 60 * 1_000L
