package com.kingzcheung.xime.clipboard.sync

import android.app.Application
import android.content.ClipData
import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.kingzcheung.xime.clipboard.ClipboardManager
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
import org.mockito.kotlin.mock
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
        var failNext = false
        override fun onLoad(context: PluginContext) {}
        override fun onUnload() {}
        override fun startPush(onRemoteUpdate: () -> Unit) { notifyRemote = onRemoteUpdate }
        override suspend fun checkPushAlive() = pushConnected.value
        override fun onLocalCopy() { copies++ }
        override suspend fun push(profile: ClipboardProfile) = true
        override suspend fun pull(): ClipboardProfile? = null
        override suspend fun testConnection(): String? = null
        override suspend fun pushImage(image: SyncedImage) = true
        override suspend fun acknowledgeItem(hash: String) {}
        override suspend fun pullItem(): SyncedClipboardItem? {
            pulls++
            if (failNext) {
                failNext = false
                error("offline")
            }
            return null
        }
    }

    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private fun exercise(block: TestScope.(ClipboardSyncBridge, Media) -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val media = Media()
        val bridge = ClipboardSyncBridge(app, mock(), media, foregroundPollIntervalMs = 15_000, nowMs = { currentTime })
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

    @Test fun failedPushNotificationPullRetriesWhileHidden() = exercise { _, media ->
        media.failNext = true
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
        val clipboard = app.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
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
