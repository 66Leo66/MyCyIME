package com.kingzcheung.xime.clipboard.sync

import android.content.ClipData
import android.content.Context
import android.content.ClipboardManager as AndroidClipboardManager
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import com.kingzcheung.xime.clipboard.CopiedImageSource
import com.kingzcheung.xime.clipboard.VerificationCodeSmsReceiver
import com.kingzcheung.xime.clipboard.ClipboardManager
import com.kingzcheung.xime.clipboard.copiedImageSources
import com.kingzcheung.xime.clipboard.sync.wetype.WeTypeError
import com.kingzcheung.xime.plugin.core.api.ClipboardProfile
import com.kingzcheung.xime.plugin.core.api.ClipboardSyncPlugin
import com.kingzcheung.xime.plugin.core.sync.ClipboardSyncSession
import com.kingzcheung.xime.plugin.core.sync.SyncClipboardPort
import com.kingzcheung.xime.plugin.core.sync.SyncClipboardSnapshot
import com.kingzcheung.xime.util.FileLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Main owns clipboard/state; only plugin HTTP runs on IO. No input-command path is involved. */
class ClipboardSyncBridge(
    context: Context,
    private val clipboardManager: ClipboardManager,
    private val plugin: ClipboardSyncPlugin,
    val pluginId: String = "",
    foregroundPollIntervalMs: Long = 0,
    private val maxTextBytes: Int = 0,
    /** 其他同步服务（WebDAV 等）的自动拉取间隔，用户在设置里选（#45），默认 30 秒。 */
    pullIntervalMs: Long = DEFAULT_PULL_INTERVAL_MS,
    /** 键盘开着时按 [pullIntervalMs] 一直拉（#45），默认关。 */
    keepPulling: Boolean = false,
    private val nowMs: () -> Long = SystemClock::elapsedRealtime,
) {
    private val systemClipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as AndroidClipboardManager
    private val appContext = context.applicationContext
    // Notify once when a healthy connection starts failing; the session backs off silently afterwards.
    private var failing = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val pollInterval = foregroundPollMs(foregroundPollIntervalMs, pluginId == WindowsDevices.ID, keepPulling, pullIntervalMs)
    private val openThrottle = clampPullInterval(pullIntervalMs)
    private var visible = false
    private var requested = false
    private var worker: Job? = null
    private var pollingWatch: Job? = null
    private var session: ClipboardSyncSession? = null
    private var lastPullAt = Long.MIN_VALUE
    /** 上次和对方成功来往（推出去或拉回来）的时间。 */
    private var lastContactAt = Long.MIN_VALUE
    private var visibilityGeneration = 0L
    private val mesh = pluginId == WindowsDevices.ID
    private val imagePlugin = plugin as? ClipboardImageSyncCapable
    private val backgroundFallback = imagePlugin != null && pluginId == WeTypeDevices.ID
    private var startedAt = 0L
    private val polling get() = pollInterval > 0 && (!mesh || WindowsDevices.needsPolling.value) &&
        (imagePlugin?.isPushActive != true)

    /** 只有微信输入法断线时在后台轮询。启动时先给 WebSocket 一个间隔建立连接，打开键盘仍可立即拉取。 */
    private fun pollDelay(): Long? {
        if ((!visible && !backgroundFallback) || !polling) return null
        val since = when {
            lastPullAt != Long.MIN_VALUE -> lastPullAt
            visible -> return 0L
            else -> startedAt
        }
        return (pollInterval - (nowMs() - since)).coerceAtLeast(0L)
    }

    private data class PendingImagePush(val revision: Long, val image: SyncedImage)
    private var pendingImage: PendingImagePush? = null
    private var imageLoadJob: Job? = null
    private var pushCheckJob: Job? = null
    private val pulls = MediaPullRequests()
    private val privacy by lazy { appContext.getSharedPreferences(ClipboardManager.PREFS_NAME, Context.MODE_PRIVATE) }
    private var lastObservedImageRevision = Long.MIN_VALUE
    private var lastObservedTextRevision = Long.MIN_VALUE
    private var mediaRetryAt = 0L
    private var rateLimitedUntil = 0L
    private var mediaRetryDelay = MEDIA_INITIAL_RETRY_MS
    private var localChangeGeneration = 0L

    private val port = object : SyncClipboardPort {
        /** 上次读到的那一条。每次拉取要前后比对几次剪贴板：复制时间（只看描述，不算读取）没变就用它，不再读内容（用户 11-01 嫌读剪贴板太多）。 */
        private var lastRead: SyncClipboardSnapshot? = null

        override fun read(): SyncClipboardSnapshot {
            val stamp = try { systemClipboard.primaryClipDescription?.timestamp ?: 0L } catch (_: SecurityException) {
                return SyncClipboardSnapshot(null, 0, sensitive = true)
            }
            lastRead?.takeIf { stamp != 0L && it.revision == stamp }?.let { return it }
            val clip = try { systemClipboard.primaryClip } catch (_: SecurityException) {
                // Switching away from the default IME can revoke clipboard access.
                return SyncClipboardSnapshot(null, 0, sensitive = true)
            }
            val description = clip?.description
            val text = if (clip != null && clip.itemCount > 0) clip.getItemAt(0).text?.toString() else null
            // A copy made while the keyboard was private (password field, incognito) stays on this phone,
            // like one the system marks sensitive: history may keep it hidden (#95), sync never sends it.
            // 「允许其他设备连接本机」 already follows the same rule.
            return SyncClipboardSnapshot(text, description?.timestamp ?: 0,
                description?.extras?.getBoolean("android.content.extra.IS_SENSITIVE", false) == true ||
                    description?.label == VerificationCodeSmsReceiver.CLIP_LABEL ||
                    isPrivate() ||
                    // 通讯录插件开着时，联系人的名字、号码不发到别的设备。
                    com.kingzcheung.xime.contacts.ContactSuggestions.isContactText(text)).also { lastRead = it }
        }
        override fun writeIfUnchanged(expected: SyncClipboardSnapshot, text: String): Boolean {
            if (read() != expected) return false
            clipboardManager.copyReceivedToSystemClipboard(text)
            return read().text == text
        }
    }
    private val listener = AndroidClipboardManager.OnPrimaryClipChangedListener {
        // Use the system event, not delayed database history inserts or edits.
        observeLocalClipboard(fromListener = true)
        wake.trySend(Unit)
    }

    private fun observeLocalClipboard(fromListener: Boolean = false) {
        // Preserve the Windows relay and text plugins' own change and retry handling.
        if (imagePlugin == null) {
            val snapshot = port.read()
            noteLocal(snapshot)
            session?.localChanged(snapshot)
            return
        }
        val desc = try { systemClipboard.primaryClipDescription } catch (_: SecurityException) { return }
        val stamp = desc?.timestamp ?: 0L
        val sensitive = desc?.extras?.getBoolean("android.content.extra.IS_SENSITIVE", false) == true || isPrivate()
        // Remember the revision, never the contents. This also survives a bridge or process restart.
        if (sensitive && stamp != 0L) privacy.edit().putLong(ClipboardManager.PRIVATE_REVISION, stamp).apply()
        val suppress = desc == null || sensitive || (stamp == 0L && !fromListener) ||
            privacy.getLong(ClipboardManager.PRIVATE_REVISION, Long.MIN_VALUE) == stamp
        if (!suppress && stamp != 0L && (stamp == lastObservedImageRevision || stamp == lastObservedTextRevision)) return
        if (desc?.label == ClipboardManager.RECEIVED_CLIP_LABEL ||
            desc?.label == ClipboardManager.RECEIVED_IMAGE_CLIP_LABEL ||
            desc?.label == ClipboardManager.INTERNAL_IMAGE_CLIP_LABEL) return

        imageLoadJob?.cancel()
        imageLoadJob = null
        pendingImage = null
        localChangeGeneration++
        session?.localChanged(SyncClipboardSnapshot(null, stamp, sensitive = suppress))
        if (suppress) return
        imagePlugin.onLocalCopy()
        val hasImageMime = (0 until desc.mimeTypeCount).any {
            val mime = desc.getMimeType(it)
            mime.startsWith("image/") || mime == "text/uri-list" || mime == "*/*"
        }
        if (hasImageMime) {
            val clip = try { systemClipboard.primaryClip } catch (_: SecurityException) { return } ?: return
            if (clip.description.timestamp != stamp) return
            lastObservedImageRevision = stamp
            queueLocalImageRead(clip, stamp, imagePlugin.maxImageBytes)
        } else {
            lastObservedTextRevision = stamp
            session?.localChanged(port.read())
        }
    }

    private fun extractPrimaryImageUri(clip: ClipData): Uri? {
        if (clip.itemCount <= 0) return null
        val desc = clip.description
        val imageMime = (0 until desc.mimeTypeCount).map { desc.getMimeType(it) }
            .firstOrNull { it.startsWith("image/") }
        val sources = copiedImageSources((0 until clip.itemCount).mapNotNull { index ->
            val entry = clip.getItemAt(index)
            (entry.uri ?: entry.intent?.data)?.takeIf { it.scheme == "content" }?.let { uri ->
                CopiedImageSource(uri.toString(), runCatching { appContext.contentResolver.getType(uri) }.getOrNull())
            }
        }, imageMime)
        return sources.firstOrNull()?.uri?.let(Uri::parse)
    }

    private fun queueLocalImageRead(clip: ClipData, revision: Long, maxBytes: Int) {
        val generation = localChangeGeneration
        imageLoadJob = scope.launch {
            // MIME resolution can call another app's provider. Keep it off the IME thread.
            val uri = withContext(Dispatchers.IO) { runCatching { extractPrimaryImageUri(clip) }.getOrNull() }
            val payload = uri?.let {
                withContext(Dispatchers.IO) {
                    runCatching { ClipboardImageSyncCodec.readAndNormalize(appContext, it, maxBytes) }.getOrNull()
                }
            }
            if (generation != localChangeGeneration || currentClipTimestamp() != revision) return@launch
            if (payload != null) pendingImage = PendingImagePush(revision, payload)
            else if (uri == null) session?.localChanged(port.read()) // wildcard text clip
        }.also { job -> job.invokeOnCompletion { wake.trySend(Unit) } }
    }

    private fun currentClipTimestamp(): Long =
        try { systemClipboard.primaryClipDescription?.timestamp ?: 0L } catch (_: SecurityException) { 0L }

    /** No exception payloads: they may include a signed URL or clipboard data. */
    private fun failureCode(error: Exception): String {
        val cause = (error as? WeTypeError.OutcomeUnknown)?.http ?: error
        val status = when (cause) {
            is WeTypeError.Http -> cause.status
            is WeTypeError.CosHttp -> cause.status
            else -> null
        }
        if (status == 429) rateLimitedUntil = nowMs() + MEDIA_RATE_LIMIT_RETRY_MS
        return when (cause) {
            is WeTypeError.Http -> "${cause.stage}/HTTP-${cause.status}" + cause.errorCode?.let { "/Kb-ErrCode=$it" }.orEmpty() +
                if (cause.afterSessionRefresh) "/after-refresh" else ""
            is WeTypeError.CosHttp -> "COS/HTTP-${cause.status}"
            is WeTypeError.Business -> "API ${cause.command}/status-${cause.status}"
            is WindowsSecureTransport.TransferFailure -> "${cause.javaClass.simpleName}/HTTP-${cause.status}"
            else -> cause.javaClass.simpleName
        }
    }

    private fun mediaFailed(error: Exception) {
        Log.w("ClipboardSync", "[$pluginId] media sync failed (${failureCode(error)})")
        mediaRetryAt = maxOf(nowMs() + mediaRetryDelay, rateLimitedUntil)
        mediaRetryDelay = (mediaRetryDelay * 2).coerceAtMost(MAX_TIMER_MS)
    }

    private fun mediaSucceeded() {
        mediaRetryAt = 0L
        mediaRetryDelay = MEDIA_INITIAL_RETRY_MS
        failing = false
        lastContactAt = nowMs()
    }

    private fun isPrivate() = com.kingzcheung.xime.settings.IncognitoState.active ||
        com.kingzcheung.xime.settings.SettingsPreferences.isIncognito(appContext)

    private suspend fun pumpMediaChannel() {
        val media = imagePlugin ?: return
        val now = nowMs()
        val imgCopy = pendingImage
        if (imgCopy != null) {
            if (now < mediaRetryAt) return
            if (imgCopy.revision != 0L && currentClipTimestamp() != imgCopy.revision) {
                pendingImage = null
                return
            }
            try {
                check(media.pushImage(imgCopy.image)) { "图片推送未被接收" }
                if (pendingImage == imgCopy) pendingImage = null
                mediaSucceeded()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (error is WeTypeError.OutcomeUnknown && pendingImage == imgCopy) pendingImage = null
                mediaFailed(error)
                return
            }
        }
        if (pendingImage != null || session?.hasPendingPush == true || imageLoadJob?.isActive == true ||
            nowMs() < mediaRetryAt) return
        val request = pulls.take(visible)
        if (request == null && pollDelay() != 0L) return
        val allowBackground = request ?: backgroundFallback
        val requestVisibility = visibilityGeneration
        lastPullAt = nowMs()
        if (isPrivate()) return
        val before = port.read()
        if (before.sensitive) return
        val beforeStamp = currentClipTimestamp()
        val requestGen = localChangeGeneration
        suspend fun canApply(hash: String): Boolean {
            if (localChangeGeneration != requestGen || currentClipTimestamp() != beforeStamp) {
                // WeType replays unacknowledged items. Never overwrite a newer local copy on the next poll.
                if (pluginId == WeTypeDevices.ID) media.acknowledgeItem(hash)
                return false
            }
            return !isPrivate() && (allowBackground || (visible && visibilityGeneration == requestVisibility))
        }
        try {
            val item = media.pullItem() ?: run { mediaSucceeded(); return }
            when (item) {
                is SyncedClipboardItem.Text -> {
                    val remote = item.profile
                    val limit = maxTextBytes.takeIf { it > 0 } ?: Int.MAX_VALUE
                    val bytes = remote.text.toByteArray(Charsets.UTF_8)
                    require(
                        remote.type == "text" && !remote.hasData && remote.dataName == null &&
                            remote.text.isNotBlank() && !remote.text.contains('\u0000') &&
                            bytes.size <= limit && remote.hash == ClipboardProfile.sha256Hex(bytes)
                    ) { "远端剪贴板校验失败" }
                    if (!canApply(remote.hash)) return
                    if (before.text != remote.text) {
                        if (!port.writeIfUnchanged(before, remote.text)) return
                    }
                    media.acknowledgeItem(remote.hash)
                    mediaSucceeded()
                }
                is SyncedClipboardItem.Image -> {
                    val img = item.image
                    if (!canApply(img.sha256)) return
                    val label = img.source?.takeIf { it.isNotBlank() }?.let { "来自 $it" } ?: "同步图片"
                    val saved = clipboardManager.images.receiveSyncedImage(img.bytes, img.mimeType, img.sha256, label)
                    // Saving the file suspends. Keep a newer local copy if one arrived meanwhile.
                    if (!canApply(img.sha256)) return
                    clipboardManager.copyReceivedImageToSystemClipboard(saved)
                    lastObservedImageRevision = currentClipTimestamp()
                    media.acknowledgeItem(img.sha256)
                    mediaSucceeded()
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (request != null && requestGen == localChangeGeneration) pulls.request(fromPush = request)
            mediaFailed(error)
        }
    }

    /** Gives this copy its order number (a received one keeps the sender's). */
    private fun noteLocal(snapshot: SyncClipboardSnapshot) {
        val text = snapshot.text
        if (!mesh || snapshot.sensitive || text.isNullOrBlank()) return
        ClipboardClock.noteLocal(ClipboardProfile.fromText(text).hash, snapshot.revision)
        // 跨网络同步（网盘）：本机复制的也传上去；收到的那条它自己会跳过。
        ClipboardRelayChannel.localCopied(text, snapshot.revision)
    }

    fun start() {
        if (worker != null) return
        startedAt = nowMs()
        session = ClipboardSyncSession(plugin, port, nowMs, reportFailure = failure@{ error ->
            if (error is WindowsSecureTransport.SyncPaused) return@failure
            // Do not log clipboard text, URL, credentials or exception payloads.
            val transfer = error as? WindowsSecureTransport.TransferFailure
            Log.w("ClipboardSync", "[$pluginId] sync attempt failed (${failureCode(error)})")
            if (pluginId == WindowsDevices.ID && !failing) {
                val msg = transfer?.message ?: LanSyncDiagnostics.toastMessage(error, WindowsDevices.paired.value?.origin)
                Toast.makeText(appContext, msg, Toast.LENGTH_LONG).show()
            }
            failing = true
        }, maxTextBytes = maxTextBytes.takeIf { it > 0 } ?: Int.MAX_VALUE,
            allowPush = { (plugin as? WindowsSecureTransport)?.let { it.sendAllowed || it.hasOthers } != false },
            reportSuccess = { failing = false; lastContactAt = nowMs() },
            // 推送失败只在 30 秒、2 分钟、10 分钟后各重试一次，之后等下次亮屏打开键盘或复制新内容。
            retryDelaysMs = if (mesh) longArrayOf(30_000, 120_000, 600_000) else null)
        systemClipboard.addPrimaryClipChangedListener(listener)
        if (mesh) {
            // 收起键盘时也要能收到对方推来的内容。先开接收端口：后面网盘那一步出错也不能让局域网同步跟着停。
            DeviceHost.setReceiving(true)
            try { ClipboardRelayChannel.attach(appContext, clipboardManager) }
            catch (e: Exception) { FileLogger.w("ClipboardSync", "relay attach failed (${e.javaClass.simpleName})") }
            noteLocal(port.read())
            WindowsDevices.onCatchUp = { pullOnce() }
            pollingWatch = scope.launch { WindowsDevices.needsPolling.collect { wake.trySend(Unit) } }
        } else if (imagePlugin != null) {
            // 优先建立 WebSocket 实时推送通道；断线时自动指数退避重连，并降级为低频 HTTP 轮询。
            pollingWatch = scope.launch {
                fun resumeSync() {
                    session?.retryNow()
                    mediaRetryAt = 0L
                    mediaRetryDelay = MEDIA_INITIAL_RETRY_MS
                    wake.trySend(Unit)
                }
                // Only release the offline backoff. A settings check must not request
                // clipboard contents or bypass the server's independent HTTP 429 delay.
                if (backgroundFallback) launch {
                    WeTypeDevices.connectionVerified.collect { resumeSync() }
                }
                imagePlugin.pushConnected.collect { connected ->
                    if (connected) resumeSync() else wake.trySend(Unit)
                }
            }
            imagePlugin.startPush {
                scope.launch {
                    pulls.request(fromPush = true)
                    wake.trySend(Unit)
                }
            }
        }
        worker = scope.launch {
            while (isActive) {
                val now = nowMs()
                val explicitPull = visible && requested
                requested = false
                if (imagePlugin != null) {
                    if (explicitPull) pulls.request(fromPush = false)
                    if (now >= rateLimitedUntil) session?.pump { false }
                    if (nowMs() >= rateLimitedUntil) pumpMediaChannel()
                } else {
                    val foreground = explicitPull || pollDelay() == 0L
                    val requestVisibility = visibilityGeneration
                    if (foreground) lastPullAt = now
                    session?.pump { foreground && visible && visibilityGeneration == requestVisibility &&
                        (plugin as? WindowsSecureTransport)?.receiveAllowed != false }
                }
                val textBackoff = session?.retryInMs ?: 0L
                val mediaBackoff = if (imagePlugin != null) {
                    (maxOf(mediaRetryAt, rateLimitedUntil) - nowMs()).coerceAtLeast(0L)
                } else 0L
                val backoff = maxOf(textBackoff, mediaBackoff)
                val wait = when {
                    imagePlugin != null -> when {
                        session?.hasPendingPush == true || pendingImage != null -> maxOf(5_000L, backoff)
                        imageLoadJob?.isActive == true -> null // completion sends wake
                        pulls.pending(visible) -> mediaBackoff.coerceAtLeast(1L)
                        else -> pollDelay()?.coerceAtLeast(mediaBackoff)
                    }
                    backoff > MAX_TIMER_MS -> null
                    visible && polling -> maxOf(pollInterval, backoff)
                    session?.hasPendingPush == true -> maxOf(5_000L, backoff)
                    else -> null
                }
                if (wait == null) wake.receive() else withTimeoutOrNull(wait) { wake.receive() }
            }
        }
    }

    fun setKeyboardVisible(shown: Boolean) {
        if (visible == shown) return
        visible = shown
        visibilityGeneration++
        if (shown) {
            val now = nowMs()
            // 键盘收起时系统常把输入法冻住，复制的监听可能没送到（#360「平时不咋同步」）。
            // 打开键盘时补看一眼：只看复制时间，换了才读内容；已经看过的同一条不会重复推。
            observeLocalClipboard()
            if (mesh) {
                // 亮屏或换网络后第一次打开键盘报到一次：拉一次最新，没推出去的再推一次。平时靠对方推送。
                // 另外上次联系上已过一分钟也报到一次：电脑推来时手机正被冻着就会失败，重试几次后不再推。
                val due = WindowsDevices.setKeyboardShown(true)
                if (meshCatchUpDue(due, failing, lastContactAt, now)) { session?.retryNow(); requested = true }
            } else if (imagePlugin != null) {
                // 优先检测 WebSocket 推送通道是否存活；仅在降级为 HTTP 轮询且超过节流间隔时补拉一次，避免频繁请求。
                pushCheckJob?.cancel()
                pushCheckJob = scope.launch {
                    val pushLive = withContext(Dispatchers.IO) {
                        runCatching { imagePlugin.checkPushAlive() }.getOrDefault(false)
                    }
                    if (!pushLive && visible) {
                        val checkNow = nowMs()
                        if (checkNow >= mediaRetryAt &&
                            (lastPullAt == Long.MIN_VALUE || checkNow - lastPullAt >= FALLBACK_OPEN_THROTTLE_MS)
                        ) {
                            requested = true
                            wake.trySend(Unit)
                        }
                    }
                }
            }
            // 其他同步服务（WebDAV 等）：打开键盘时距上次拉取满所选间隔（默认 30 秒）才再拉。
            else if (pollInterval > 0 || lastPullAt == Long.MIN_VALUE || now - lastPullAt >= openThrottle) requested = true
        } else if (mesh) WindowsDevices.setKeyboardShown(false)
        if (mesh) ClipboardRelayChannel.setKeyboardVisible(shown)
        wake.trySend(Unit)
    }

    /** Explicit refresh bypasses the automatic visibility throttle. */
    fun pullOnce() { session?.retryNow(); mediaRetryAt = 0L; requested = true; wake.trySend(Unit) }

    fun usesPlugin(instance: ClipboardSyncPlugin): Boolean = plugin === instance

    fun stop() {
        // 同步关掉或重建：键盘显示的标记一并清掉，免得之后在后台一直找电脑。
        if (visible && mesh) { visible = false; WindowsDevices.setKeyboardShown(false) }
        if (mesh && worker != null) { WindowsDevices.onCatchUp = null; DeviceHost.setReceiving(false); ClipboardRelayChannel.detach() }
        imagePlugin?.stopPush()
        pushCheckJob?.cancel()
        pushCheckJob = null
        pulls.clear()
        imageLoadJob?.cancel()
        imageLoadJob = null
        pendingImage = null
        pollingWatch?.cancel()
        pollingWatch = null
        session?.close()
        session = null
        worker?.cancel()
        worker = null
        systemClipboard.removePrimaryClipChangedListener(listener)
    }

    fun release() { stop(); scope.cancel() }

    private companion object {
        /** A wait this long means the session waits for an event, not a timer. */
        const val MAX_TIMER_MS = 24 * 60 * 60 * 1_000L
        /** Minimum gap between fallback HTTP pulls triggered by keyboard popups when WS is down. */
        const val FALLBACK_OPEN_THROTTLE_MS = 5_000L
        /** Polite initial backoff on fallback HTTP failures. */
        const val MEDIA_INITIAL_RETRY_MS = 10_000L
        /** Longer cooldown when server responds with HTTP 429 rate-limit. */
        const val MEDIA_RATE_LIMIT_RETRY_MS = 60_000L
    }
}

/** 其他同步服务的自动拉取间隔可选值（秒，#45）；默认 30 秒和以前一样。 */
internal val PULL_INTERVAL_CHOICES_S = intArrayOf(5, 10, 30, 60)
internal const val DEFAULT_PULL_INTERVAL_MS = 30_000L

internal fun clampPullInterval(ms: Long): Long = ms.coerceIn(5_000, 60_000)

/**
 * 键盘开着时定时拉取的间隔，0 表示不定时拉。插件自己声明了间隔（电脑同步固定 2 秒）照旧用它；
 * 其他服务只有用户打开「键盘开着时一直拉取」才按所选间隔拉。电脑同步不受这两个设置影响。
 */
internal fun foregroundPollMs(pluginPollMs: Long, mesh: Boolean, keepPulling: Boolean, pullIntervalMs: Long): Long = when {
    pluginPollMs > 0 -> pluginPollMs.coerceIn(2_000, 60_000)
    !mesh && keepPulling -> clampPullInterval(pullIntervalMs)
    else -> 0
}

/** 距上次联系上多久，打开键盘时再找对方补一次。 */
internal const val MESH_QUIET_CATCH_UP_MS = 60_000L

/**
 * 打开键盘时要不要找对方补一次（拉最新、补推没推出去的）。亮屏、换网络后照旧补（[eventDue]）；
 * 另外上次是通的、但已经 [MESH_QUIET_CATCH_UP_MS] 没联系，也补一次。上次就没连上（多半不在同一网络）
 * 时不补，等亮屏或换网络，免得每次打开键盘都白连一次。
 */
internal fun meshCatchUpDue(eventDue: Boolean, failing: Boolean, lastContactAt: Long, now: Long): Boolean =
    eventDue || (!failing && (lastContactAt == Long.MIN_VALUE || now - lastContactAt >= MESH_QUIET_CATCH_UP_MS))
