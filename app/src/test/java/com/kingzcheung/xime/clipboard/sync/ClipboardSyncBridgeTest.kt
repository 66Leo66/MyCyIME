package com.kingzcheung.xime.clipboard.sync

import android.app.Application
import android.content.ClipData
import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.kingzcheung.xime.clipboard.ClipboardManager
import com.kingzcheung.xime.clipboard.sync.wetype.WeTypeError
import com.kingzcheung.xime.plugin.core.api.ClipboardProfile
import com.kingzcheung.xime.plugin.core.api.ClipboardSyncPlugin
import com.kingzcheung.xime.plugin.core.model.PluginContext
import com.kingzcheung.xime.settings.IncognitoState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ClipboardSyncBridgeTest {
    private class Media : ClipboardSyncPlugin, ClipboardImageSyncCapable {
        override val maxImageBytes = 1024
        override val pushConnected = MutableStateFlow(true)
        var notifyRemote: () -> Unit = {}
        var pulls = 0
        var copies = 0
        var failNext: Exception? = null
        var remote: ClipboardProfile? = null
        var duringPull: (() -> Unit)? = null
        override fun onLoad(context: PluginContext) {}
        override fun onUnload() {}
        override fun startPush(onRemoteUpdate: () -> Unit) { notifyRemote = onRemoteUpdate }
        override suspend fun checkPushAlive() = pushConnected.value
        override fun onLocalCopy() { copies++ }
        override suspend fun push(profile: ClipboardProfile) = true
        override suspend fun pull(): ClipboardProfile? = null
        override suspend fun testConnection(): String? = null
        override suspend fun pushImage(image: SyncedImage) = true
        override suspend fun acknowledgeItem(hash: String) {
            if (remote?.hash == hash) remote = null
        }
        override suspend fun pullItem(): SyncedClipboardItem? {
            pulls++
            failNext?.let {
                failNext = null
                throw it
            }
            duringPull?.invoke()
            return remote?.let { SyncedClipboardItem.Text(it) }
        }
    }

    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val clipboard get() = app.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
    private fun exercise(
        connected: Boolean = true,
        pluginId: String = WeTypeDevices.ID,
        block: TestScope.(ClipboardSyncBridge, Media) -> Unit,
    ) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val media = Media().apply { pushConnected.value = connected }
        val manager = mock<ClipboardManager>()
        doAnswer { call ->
            clipboard.setPrimaryClip(ClipData.newPlainText(ClipboardManager.RECEIVED_CLIP_LABEL, call.getArgument<String>(0)))
        }.whenever(manager).copyReceivedToSystemClipboard(any())
        val bridge = ClipboardSyncBridge(app, manager, media, pluginId, foregroundPollIntervalMs = 15_000, nowMs = { currentTime })
        try {
            bridge.start()
            runCurrent()
            block(bridge, media)
        } finally {
            IncognitoState.manual = false
            bridge.release()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test fun unreadableIdentityDoesNotErasePairingOrCreateANewDevice() = runTest {
        val prefs = app.getSharedPreferences("wetype_device_pairing", Context.MODE_PRIVATE)
        prefs.edit().putString("identity_v1", "enc:unreadable")
            .putString("group_cache_v1", "enc:cached").apply()
        WeTypeDevices.initialize(app)
        assertTrue(WeTypeDevices.hasIdentity.value)
        assertFalse(WeTypeDevices.isReadyForSync())
        val failure = runCatching { WeTypeDevices.client.ensureIdentity("replacement") }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty().contains("刷新设备"))
        assertEquals("enc:unreadable", prefs.getString("identity_v1", null))
        assertEquals("enc:cached", prefs.getString("group_cache_v1", null))
    }

    @Test fun hiddenFallbackWritesSystemClipboardAndStopsOnReconnect() = exercise(connected = false) { _, media ->
        media.remote = ClipboardProfile.fromText("电脑复制的文字")
        advanceTimeBy(15_000)
        assertEquals(0, media.pulls) // Give the initial WebSocket connection a chance first.
        runCurrent()
        assertEquals(1, media.pulls)
        assertEquals("电脑复制的文字", clipboard.primaryClip?.getItemAt(0)?.text)
        assertNull(media.remote)
        assertEquals(0, media.copies)
        advanceTimeBy(15_000)
        runCurrent()
        assertEquals(2, media.pulls)
        media.pushConnected.value = true
        advanceTimeBy(60_000)
        assertEquals(2, media.pulls)
    }

    @Test fun hiddenFallbackCancelsOnQuickReconnectAndStop() = exercise { bridge, media ->
        media.pushConnected.value = false
        advanceTimeBy(5_000)
        media.pushConnected.value = true
        advanceTimeBy(60_000)
        assertEquals(0, media.pulls)
        media.pushConnected.value = false
        runCurrent()
        assertEquals(1, media.pulls)
        bridge.stop()
        advanceTimeBy(60_000)
        assertEquals(1, media.pulls)
    }

    @Test fun hidingKeyboardDoesNotStopFallbackOrBypassRateLimit() = exercise { bridge, media ->
        bridge.setKeyboardVisible(true)
        runCurrent()
        media.pushConnected.value = false
        runCurrent()
        assertEquals(1, media.pulls)
        bridge.setKeyboardVisible(false)
        media.failNext = WeTypeError.Http(429)
        advanceTimeBy(15_000)
        runCurrent()
        assertEquals(2, media.pulls)
        advanceTimeBy(60_000)
        assertEquals(2, media.pulls)
        runCurrent()
        assertEquals(3, media.pulls)
    }

    @Test fun reconnectCancelsFailedFallbackButKeepsRemoteNotifications() = exercise(connected = false) { _, media ->
        media.failNext = java.io.IOException("offline")
        advanceTimeBy(15_000)
        runCurrent()
        assertEquals(1, media.pulls)
        media.pushConnected.value = true
        advanceTimeBy(60_000)
        assertEquals(1, media.pulls)
        media.notifyRemote()
        runCurrent()
        assertEquals(2, media.pulls)
    }

    @Test fun hiddenFallbackRechecksPrivacyAfterDownload() = exercise(connected = false) { _, media ->
        media.remote = ClipboardProfile.fromText("remote")
        media.duringPull = { IncognitoState.manual = true }
        advanceTimeBy(15_000)
        runCurrent()
        assertEquals(1, media.pulls)
        assertNull(clipboard.primaryClip)
        assertNotNull(media.remote)
    }

    @Test fun hiddenFallbackRespectsPrivacyAndNewerLocalCopy() = exercise { _, media ->
        IncognitoState.manual = true
        media.pushConnected.value = false
        advanceTimeBy(30_000)
        runCurrent()
        assertEquals(0, media.pulls)
        IncognitoState.manual = false
        media.remote = ClipboardProfile.fromText("older remote")
        media.duringPull = {
            media.duringPull = null
            clipboard.setPrimaryClip(ClipData.newPlainText("local", "new local"))
        }
        advanceTimeBy(15_000)
        runCurrent()
        assertEquals(1, media.pulls)
        assertEquals("new local", clipboard.primaryClip?.getItemAt(0)?.text)
        advanceTimeBy(15_000)
        runCurrent()
        assertEquals("new local", clipboard.primaryClip?.getItemAt(0)?.text)
    }

    @Test fun otherPluginsStillPollOnlyWhileVisible() = exercise(connected = false, pluginId = "other") { bridge, media ->
        advanceTimeBy(60_000)
        assertEquals(0, media.pulls)
        bridge.setKeyboardVisible(true)
        runCurrent()
        assertEquals(1, media.pulls)
    }

    @Test fun idleDisconnectPollsAndReconnectionStopsPolling() = exercise { bridge, media ->
        bridge.setKeyboardVisible(true)
        runCurrent()
        media.pushConnected.value = false
        runCurrent()
        assertEquals(1, media.pulls)
        advanceTimeBy(15_000)
        runCurrent()
        assertEquals(2, media.pulls)
        media.pushConnected.value = true
        runCurrent()
        advanceTimeBy(60_000)
        assertEquals(2, media.pulls)
    }

    @Test fun resubscriptionReleasesOfflineBackoffButNotRateLimit() = exercise { bridge, media ->
        media.pushConnected.value = false
        media.failNext = java.io.IOException("offline")
        media.notifyRemote()
        runCurrent()
        assertEquals(1, media.pulls)
        media.pushConnected.value = true
        media.notifyRemote()
        runCurrent()
        assertEquals(2, media.pulls)

        media.failNext = WeTypeError.Http(429)
        media.notifyRemote()
        runCurrent()
        assertEquals(3, media.pulls)
        media.pushConnected.value = false
        runCurrent()
        media.pushConnected.value = true
        media.notifyRemote()
        bridge.pullOnce()
        advanceTimeBy(60_000)
        assertEquals(3, media.pulls)
        runCurrent()
        assertEquals(4, media.pulls)
    }

    @Test fun verifiedDeviceGroupWakesPendingSyncButNotRateLimitedRequests() = exercise(connected = false) { bridge, media ->
        media.failNext = WeTypeError.Http(400, "API 34")
        media.notifyRemote()
        runCurrent()
        assertEquals(1, media.pulls)
        WeTypeDevices.connectionVerified.tryEmit(Unit)
        runCurrent()
        assertEquals(2, media.pulls)
        WeTypeDevices.connectionVerified.tryEmit(Unit)
        runCurrent()
        assertEquals("testing connectivity alone should not fetch clipboard data", 2, media.pulls)

        media.failNext = WeTypeError.Http(429, "API 34")
        media.notifyRemote()
        runCurrent()
        WeTypeDevices.connectionVerified.tryEmit(Unit)
        advanceTimeBy(60_000)
        assertEquals(3, media.pulls)
        runCurrent()
        assertEquals(4, media.pulls)
        bridge.stop()
        WeTypeDevices.connectionVerified.tryEmit(Unit)
        advanceTimeBy(60_000)
        assertEquals(4, media.pulls)
    }

    @Test fun failedPushNotificationPullRetriesWhileHidden() = exercise { _, media ->
        media.failNext = java.io.IOException("offline")
        media.notifyRemote()
        runCurrent()
        advanceTimeBy(10_000)
        assertEquals(1, media.pulls)
        runCurrent()
        assertEquals(2, media.pulls)
        advanceTimeBy(60_000)
        assertEquals(2, media.pulls)
    }

    @Test fun incognitoImageStaysPrivateAfterReopeningAndRestartingSync() = exercise { bridge, media ->
        IncognitoState.manual = true
        clipboard.setPrimaryClip(ClipData("image", arrayOf("image/png"), ClipData.Item(Uri.parse("content://test/photo"))))
        bridge.setKeyboardVisible(true)
        runCurrent()
        assertTrue(clipboard.primaryClipDescription!!.timestamp > 0L)
        bridge.setKeyboardVisible(false)
        bridge.stop()
        IncognitoState.manual = false
        bridge.start()
        bridge.setKeyboardVisible(true)
        runCurrent()
        assertEquals(0, media.copies)
        assertEquals(clipboard.primaryClipDescription!!.timestamp,
            app.getSharedPreferences(ClipboardManager.PREFS_NAME, Context.MODE_PRIVATE)
                .getLong(ClipboardManager.PRIVATE_REVISION, -1))
    }
}
