package com.kingzcheung.xime.clipboard.sync.wetype

import com.kingzcheung.xime.clipboard.sync.ClipboardImageSyncCapable
import com.kingzcheung.xime.clipboard.sync.SyncedClipboardItem
import com.kingzcheung.xime.clipboard.sync.SyncedImage
import com.kingzcheung.xime.plugin.core.api.ClipboardProfile
import com.kingzcheung.xime.plugin.core.api.ClipboardSyncPlugin
import com.kingzcheung.xime.plugin.core.model.PluginContext
import kotlinx.coroutines.CancellationException

/**
 * `ClipboardSyncPlugin` + [ClipboardImageSyncCapable] adapter backed by [WeTypeClient].
 *
 * Bridges CyIME's `ClipboardSyncBridge` push/pull/ack lifecycle with WeType's
 * cross-device text and image clipboard protocol while preventing echo loops.
 */
class WeTypeTransport(
    private val client: WeTypeClient,
) : ClipboardSyncPlugin, ClipboardImageSyncCapable {

    override val maxImageBytes: Int = WeTypeProtocol.MAX_IMAGE_BYTES

    override val pushConnected get() = client.pushConnected

    // Received clips carry an internal label. A genuine new copy, even of identical
    // content, starts a new revision and must be eligible for upload again.
    override fun onLocalCopy() = resetLoopGuard()

    override suspend fun warmUp() {
        client.warmUp()
    }

    override fun startPush(onRemoteUpdate: () -> Unit) {
        client.startPushStream(onRemoteUpdate)
    }

    override fun stopPush() {
        client.stopPushStream()
    }

    override suspend fun checkPushAlive(): Boolean = client.checkPushAlive()

    @Volatile
    private var lastPulledTextHash: String? = null

    @Volatile
    private var lastPulledImageSha256: String? = null

    override fun onLoad(context: PluginContext) {}

    override fun onUnload() {
        resetLoopGuard()
    }

    fun resetLoopGuard() {
        lastPulledTextHash = null
        lastPulledImageSha256 = null
    }

    override suspend fun push(profile: ClipboardProfile): Boolean {
        if (profile.hash == lastPulledTextHash) return true
        client.sendText(profile.text)
        return true
    }

    override suspend fun pushImage(image: SyncedImage): Boolean {
        if (image.sha256 == lastPulledImageSha256) return true
        client.sendImage(image.bytes)
        return true
    }

    override suspend fun pull(): ClipboardProfile? {
        val remote = client.pollClipboardText() ?: return null
        // ClipboardSyncSession rejects blank or NUL-containing text; acknowledge & skip cleanly.
        if (remote.text.isBlank() || remote.text.contains('\u0000')) {
            client.acknowledge(remote.hash)
            return null
        }
        lastPulledTextHash = remote.hash
        return remote
    }

    override suspend fun pullItem(): SyncedClipboardItem? {
        return when (val item = client.pollClipboardItem()) {
            is SyncedClipboardItem.Text -> {
                if (item.profile.text.isBlank() || item.profile.text.contains('\u0000')) {
                    client.acknowledge(item.profile.hash)
                    null
                } else {
                    lastPulledTextHash = item.profile.hash
                    item
                }
            }
            is SyncedClipboardItem.Image -> {
                lastPulledImageSha256 = item.image.sha256
                item
            }
            null -> null
        }
    }

    override suspend fun acknowledgePull(hash: String) {
        lastPulledTextHash = hash
        client.acknowledge(hash)
    }

    override suspend fun acknowledgeItem(hash: String) {
        client.acknowledge(hash)
    }

    override suspend fun testConnection(): String? = try {
        val group = client.fetchGroup()
        val own = client.currentState()?.uin ?: 0L
        when {
            group == null -> "尚未配对设备，请先通过 6 位配对码完成配对"
            own == 0L || group.devices.none { it.uin == own } -> "本机不在当前配对组中，请重新配对"
            group.devices.none { it.uin != own } -> "配对组中暂无其他设备，请先配对另一台设备"
            else -> null
        }
    } catch (c: CancellationException) {
        throw c
    } catch (e: Exception) {
        e.message ?: "无法连接微信输入法剪贴板服务"
    }
}
