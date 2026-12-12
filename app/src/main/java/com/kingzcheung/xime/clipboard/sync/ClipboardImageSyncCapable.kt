package com.kingzcheung.xime.clipboard.sync

import com.kingzcheung.xime.plugin.core.api.ClipboardProfile

/**
 * Decrypted image payload exchanged with an image-capable clipboard sync transport (e.g. WeType).
 */
class SyncedImage(
    val bytes: ByteArray,
    val mimeType: String,
    val sha256: String,
    val source: String? = null,
) {
    override fun toString(): String = "SyncedImage(mime=$mimeType, bytes=${bytes.size}, sha256=${sha256.take(12)})"
}

sealed interface SyncedClipboardItem {
    data class Text(val profile: ClipboardProfile) : SyncedClipboardItem
    data class Image(val image: SyncedImage) : SyncedClipboardItem
}

/**
 * Optional capability implemented by clipboard sync plugins that support both text and images
 * over a single remote clipboard slot.
 */
interface ClipboardImageSyncCapable {
    val maxImageBytes: Int
    val pushConnected: kotlinx.coroutines.flow.StateFlow<Boolean>
    val isPushActive: Boolean get() = pushConnected.value
    fun onLocalCopy() {}
    suspend fun warmUp() {}
    fun startPush(onRemoteUpdate: () -> Unit) {}
    fun stopPush() {}
    suspend fun checkPushAlive(): Boolean = false
    suspend fun pushImage(image: SyncedImage): Boolean
    suspend fun pullItem(): SyncedClipboardItem?
    suspend fun acknowledgeItem(hash: String)
}
