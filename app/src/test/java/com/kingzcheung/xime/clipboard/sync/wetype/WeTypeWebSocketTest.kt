package com.kingzcheung.xime.clipboard.sync.wetype

import com.kingzcheung.xime.clipboard.sync.SyncedClipboardItem
import com.kingzcheung.xime.plugin.core.api.ClipboardProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class WeTypeWebSocketTest {

    private class FakeWeTypeWsServer(
        private val nowMs: Long = 1_750_000_000_000L,
    ) : WeTypeWsFactory {
        private val serverIdentity = WeTypeProtocol.IdentityKey("00000000000000000000000000000003")
        var sessionKey: WeTypeProtocol.ControlKey? = null
        var subscribed = false
        val wsCmds = mutableListOf<Pair<Int, Int>>()
        val sentClipboards = mutableListOf<String>()
        var serverClipboard: WeTypeWire.ClipboardMsg? = null
        var activeListener: WeTypeWsSocketListener? = null
        var activeSubprotocol: String? = null
        var silent = false
        var dropSendReply = false
        var keyExpiry: Long? = null
        private var version = 10L

        override fun open(url: String, subprotocol: String, listener: WeTypeWsSocketListener): WeTypeWsSocket {
            activeSubprotocol = subprotocol
            activeListener = listener
            val socket = object : WeTypeWsSocket {
                override fun sendBinary(bytes: ByteArray): Boolean {
                    if (!silent) handleClientFrame(bytes, listener)
                    return true
                }

                override fun close(code: Int, reason: String) {
                    listener.onClosed(reason)
                }
            }
            listener.onOpen(socket)
            return socket
        }

        fun disconnectFromServer() {
            activeListener?.onClosed("server drop")
        }

        fun pushEvent4(groupId: Long, clip: WeTypeWire.ClipboardMsg) {
            val key = requireNotNull(sessionKey)
            val body = ProtoWriter().apply {
                writeVarintField(1, groupId)
                writeBytesField(2, clip.encode())
            }.toByteArray()
            val info = ProtoWriter().apply {
                writeInt32Field(1, WeTypeWsCodec.PUSH_EVENT_CLIPBOARD)
                writeBytesField(4, body)
            }.toByteArray()
            val frame = encodeOuterResponse(task = 0L, isNotify = true, status = 200, body = key.seal(info))
            activeListener?.onBinaryMessage(frame)
        }

        fun pushEvent7(groupId: Long) {
            val key = requireNotNull(sessionKey)
            val body = ProtoWriter().apply { writeVarintField(1, groupId) }.toByteArray()
            val info = ProtoWriter().apply {
                writeInt32Field(1, WeTypeWsCodec.PUSH_EVENT_CLIPBOARD_VERSION)
                writeBytesField(4, body)
            }.toByteArray()
            val frame = encodeOuterResponse(task = 0L, isNotify = true, status = 200, body = key.seal(info))
            activeListener?.onBinaryMessage(frame)
        }

        private fun handleClientFrame(frame: ByteArray, listener: WeTypeWsSocketListener) {
            var task = 0L
            var innerBytes = ByteArray(0)
            ProtoReader(frame).forEachField { f, w ->
                when {
                    f == 3 && w == 0 -> task = readVarint64()
                    f == 5 && w == 2 -> innerBytes = readBytes()
                }
            }
            var path = ""
            val headers = linkedMapOf<String, String>()
            var body = ByteArray(0)
            ProtoReader(innerBytes).forEachField { f, w ->
                when {
                    f == 3 && w == 2 -> path = readString()
                    f == 5 && w == 2 -> {
                        var k = ""
                        var v = ""
                        ProtoReader(readBytes()).forEachField { hf, hw ->
                            when {
                                hf == 1 && hw == 2 -> k = readString()
                                hf == 2 && hw == 2 -> v = readString()
                            }
                        }
                        headers[k] = v
                    }
                    f == 6 && w == 2 -> body = readBytes()
                }
            }

            when (path) {
                "/timestamp" -> {
                    val ts = ProtoWriter().apply { writeVarintField(1, nowMs) }.toByteArray()
                    listener.onBinaryMessage(encodeOuterResponse(task, isNotify = false, status = 200, body = ts))
                }
                "/oauth_pubkey_v2" -> {
                    val plain = WeTypeProtocol.ControlKey.bootstrap().open(body)
                    var clientPub = ""
                    ProtoReader(plain).forEachField { f, w ->
                        if (f == 1 && w == 2) clientPub = readString()
                    }
                    sessionKey = serverIdentity.agree(clientPub)
                    val rsp = ProtoWriter().apply {
                        writeInt32Field(1, 0)
                        writeStringField(2, serverIdentity.publicHex())
                        keyExpiry?.let { writeVarintField(3, it) }
                    }.toByteArray()
                    listener.onBinaryMessage(
                        encodeOuterResponse(task, isNotify = false, status = 200, body = WeTypeProtocol.ControlKey.bootstrap().seal(rsp))
                    )
                }
                "/api_v2" -> {
                    val key = requireNotNull(sessionKey)
                    val cmd = headers["Kb-CmdId"]?.toInt() ?: 0
                    val sub = headers["Kb-SubCmdId"]?.toInt() ?: 0
                    wsCmds += cmd to sub
                    val envelope = key.open(body)
                    var uin = 0L
                    var innerPayload = ByteArray(0)
                    ProtoReader(envelope).forEachField { f, w ->
                        when {
                            f == 2 && w == 0 -> uin = readVarint64()
                            f == 5 && w == 2 -> innerPayload = readBytes()
                        }
                    }
                    val bizBody = when {
                        cmd == WeTypeWsCodec.CMD_SYNC_START && sub == WeTypeWsCodec.SUB_SUBSCRIBE -> {
                            subscribed = true
                            ByteArray(0)
                        }
                        cmd == WeTypeWsCodec.CMD_SYNC && sub == WeTypeWsCodec.SUB_HEARTBEAT -> ByteArray(0)
                        cmd == WeTypeWsCodec.CMD_SYNC && sub == WeTypeProtocol.CMD_GROUP -> encodeGroupResponse(uin)
                        cmd == WeTypeWsCodec.CMD_SYNC && sub == WeTypeProtocol.CMD_SEND_CLIPBOARD -> {
                            var msg: WeTypeWire.ClipboardMsg? = null
                            ProtoReader(innerPayload).forEachField { f, w ->
                                if (f == 3 && w == 2) msg = WeTypeWire.ClipboardMsg.decode(readBytes())
                            }
                            sentClipboards += requireNotNull(msg?.binaryData).toString(Charsets.UTF_8)
                            if (dropSendReply) {
                                listener.onClosed("lost receipt")
                                return
                            }
                            ProtoWriter().apply {
                                writeInt32Field(1, 0)
                                writeVarintField(2, ++version)
                            }.toByteArray()
                        }
                        else -> ByteArray(0)
                    }
                    val baseResp = ProtoWriter().apply {
                        writeInt32Field(2, 0)
                        writeBytesField(6, bizBody)
                    }.toByteArray()
                    listener.onBinaryMessage(
                        encodeOuterResponse(task, isNotify = false, status = 200, body = key.seal(baseResp))
                    )
                }
            }
        }

        private fun encodeGroupResponse(ownUin: Long): ByteArray {
            fun bound(uin: Long, name: String, platform: Int): ByteArray {
                val dev = ProtoWriter().apply {
                    writeStringField(1, name)
                    writeUInt32Field(2, platform)
                }.toByteArray()
                return ProtoWriter().apply {
                    writeVarintField(1, uin)
                    writeBytesField(2, dev)
                }.toByteArray()
            }
            val groupBytes = ProtoWriter().apply {
                writeVarintField(1, 88L)
                writeBytesField(2, bound(ownUin, "CyIME", 1))
                writeBytesField(2, bound(2002L, "Windows PC", 6))
                serverClipboard?.let { writeBytesField(3, it.encode()) }
            }.toByteArray()
            return ProtoWriter().apply {
                writeBytesField(1, groupBytes)
                writeInt32Field(2, 0)
            }.toByteArray()
        }

        private fun encodeOuterResponse(task: Long, isNotify: Boolean, status: Int, body: ByteArray): ByteArray {
            val inner = ProtoWriter().apply {
                writeInt32Field(2, status)
                writeBytesField(5, body)
            }.toByteArray()
            return ProtoWriter().apply {
                writeVarintField(2, task)
                if (isNotify) writeStringField(3, "notify")
                writeBytesField(4, inner)
            }.toByteArray()
        }
    }

    @Test
    fun handshakeTimeoutIsATransportFailureNotSupervisorCancellation() = runTest {
        val server = FakeWeTypeWsServer().apply { silent = true }
        val ws = WeTypeWebSocketSession(server, onPush = {}, onClosed = {})
        val state = WeTypeIdentityState.createNew("CyIME").copy(uin = 1001L)
        val error = runCatching { ws.connectAndSubscribe(state) }.exceptionOrNull()
        assertTrue("setup must be retryable: $error", error is Exception && error !is CancellationException)
        assertFalse(ws.isConnected)
    }

    @Test
    fun idleHeartbeatTimeoutClosesConnectionButParentCancellationDoesNot() = runTest {
        val server = FakeWeTypeWsServer()
        val closed = mutableListOf<String>()
        val ws = WeTypeWebSocketSession(server, onPush = {}, onClosed = { closed += it })
        try {
            ws.connectAndSubscribe(WeTypeIdentityState.createNew("CyIME").copy(uin = 1001L))
            server.silent = true
            assertEquals(null, withTimeoutOrNull(100) { ws.checkAliveIfIdle(0) })
            assertTrue(ws.isConnected)
            assertFalse(ws.checkAliveIfIdle(0))
            assertFalse(ws.isConnected)
            assertEquals(1, closed.size)
        } finally {
            ws.close()
        }
    }

    @Test
    fun expiredWebSocketIsNotUsedAfterSleep() = runTest {
        var now = 1_750_000_000_000L
        val server = FakeWeTypeWsServer(now).apply { keyExpiry = now / 1000 + 3600 }
        val ws = WeTypeWebSocketSession(server, nowMs = { now }, onPush = {}, onClosed = {})
        try {
            ws.connectAndSubscribe(WeTypeIdentityState.createNew("CyIME").copy(uin = 1001L))
            now += 3_601_000
            assertFalse(ws.checkAliveIfIdle())
            assertFalse(ws.isConnected)
            assertEquals("only the initial subscription", 1, server.wsCmds.size)
        } finally {
            ws.close()
        }
    }

    @Test
    fun lostSendReceiptDoesNotReplayOverHttp() = runBlocking {
        val server = FakeWeTypeWsServer().apply { dropSendReply = true }
        val httpHits = AtomicInteger()
        val http = object : WeTypeHttpTransport {
            override suspend fun postControl(url: String, headers: Map<String, String>, body: ByteArray): WeTypeHttpReply {
                httpHits.incrementAndGet()
                error("must not try HTTPS after sending")
            }
            override suspend fun putCos(url: String, body: ByteArray): Int = error("unexpected upload")
            override suspend fun getCos(url: String, maxBytes: Int): ByteArray = error("unexpected download")
        }
        val store = InMemoryStateStore(WeTypeIdentityState.createNew("CyIME").copy(uin = 1001L))
        val client = WeTypeClient(store = store, transport = http, wsFactory = server)
        client.startPushStream {}
        try {
            withTimeout(5_000) { client.pushConnected.first { it } }
            val error = runCatching { client.sendText("only once") }.exceptionOrNull()
            assertTrue(error is WeTypeError.OutcomeUnknown)
            assertEquals(listOf("only once"), server.sentClipboards)
            assertEquals(0, httpHits.get())
        } finally {
            client.stopPushStream()
        }
    }

    @Test
    fun websocketConnectsSubscribesReceivesPushesRoutesRpcAndFallsBackOnDrop() = runBlocking {
        val wsServer = FakeWeTypeWsServer()
        val httpHits = AtomicInteger(0)
        val httpFallback = object : WeTypeHttpTransport {
            private val serverId = WeTypeProtocol.IdentityKey("00000000000000000000000000000004")
            private var httpKey: WeTypeProtocol.ControlKey? = null
            override suspend fun postControl(url: String, headers: Map<String, String>, body: ByteArray): WeTypeHttpReply {
                httpHits.incrementAndGet()
                return when {
                    url.endsWith("/timestamp") -> WeTypeHttpReply(
                        200, "1", ProtoWriter().apply { writeVarintField(1, 1_750_000_000_000L) }.toByteArray()
                    )
                    url.endsWith("/oauth_pubkey_v2") -> {
                        val plain = WeTypeProtocol.ControlKey.bootstrap().open(body)
                        var pub = ""
                        ProtoReader(plain).forEachField { f, w -> if (f == 1 && w == 2) pub = readString() }
                        httpKey = serverId.agree(pub)
                        val rsp = ProtoWriter().apply {
                            writeInt32Field(1, 0)
                            writeStringField(2, serverId.publicHex())
                        }.toByteArray()
                        WeTypeHttpReply(200, "1", WeTypeProtocol.ControlKey.bootstrap().seal(rsp))
                    }
                    url.endsWith("/api_v2") -> {
                        val key = requireNotNull(httpKey)
                        val groupBytes = ProtoWriter().apply {
                            writeVarintField(1, 88L)
                            writeBytesField(2, ProtoWriter().apply {
                                writeVarintField(1, 1001L)
                                writeBytesField(2, ProtoWriter().apply { writeStringField(1, "CyIME"); writeUInt32Field(2, 1) }.toByteArray())
                            }.toByteArray())
                            writeBytesField(2, ProtoWriter().apply {
                                writeVarintField(1, 2002L)
                                writeBytesField(2, ProtoWriter().apply { writeStringField(1, "Windows PC"); writeUInt32Field(2, 6) }.toByteArray())
                            }.toByteArray())
                            writeBytesField(3, WeTypeWire.ClipboardMsg(
                                version = 99L,
                                type = WeTypeProtocol.TEXT_INLINE,
                                expireAt = 1_750_000_600L,
                                binaryData = "降级 HTTP 拉取成功".toByteArray(Charsets.UTF_8),
                                fromUin = 2002L,
                                traceId = "http-99",
                            ).encode())
                        }.toByteArray()
                        val biz = ProtoWriter().apply {
                            writeBytesField(1, groupBytes)
                            writeInt32Field(2, 0)
                        }.toByteArray()
                        val baseResp = ProtoWriter().apply { writeInt32Field(2, 0); writeBytesField(6, biz) }.toByteArray()
                        WeTypeHttpReply(200, "1", key.seal(baseResp))
                    }
                    else -> WeTypeHttpReply(404, "1", ByteArray(0))
                }
            }

            override suspend fun putCos(url: String, body: ByteArray): Int = 200
            override suspend fun getCos(url: String, maxBytes: Int): ByteArray = ByteArray(0)
        }

        val httpServerKey = WeTypeProtocol.IdentityKey("00000000000000000000000000000004").publicHex()
        val store = InMemoryStateStore(
            WeTypeIdentityState.createNew("CyIME").copy(uin = 1001L, serverKey = httpServerKey)
        )
        val connectedSignal = CompletableDeferred<Unit>()
        val pushSignal = CompletableDeferred<Unit>()
        val pushCount = AtomicInteger(0)

        val client = WeTypeClient(
            store = store,
            transport = httpFallback,
            wsFactory = wsServer,
            nowMs = { 1_750_000_000_000L },
            onPushConnectionChanged = { live -> if (live) connectedSignal.complete(Unit) },
        )
        val transport = WeTypeTransport(client)

        transport.startPush {
            if (pushCount.incrementAndGet() >= 2) pushSignal.complete(Unit)
        }
        withTimeout(5_000L) { connectedSignal.await() }
        assertEquals(WeTypeWsCodec.SUBPROTOCOL, wsServer.activeSubprotocol)
        assertTrue(wsServer.subscribed)
        assertTrue(transport.isPushActive)

        // 1) Server pushes text via event 4 -> arrives with ZERO HTTP requests!
        wsServer.pushEvent4(
            groupId = 88L,
            clip = WeTypeWire.ClipboardMsg(
                version = 12L,
                type = WeTypeProtocol.TEXT_INLINE,
                binaryData = "来自 PC 的实时推送".toByteArray(Charsets.UTF_8),
                fromUin = 2002L,
                traceId = "ws-12",
            ),
        )
        withTimeout(5_000L) { pushSignal.await() }
        val pushedText = transport.pullItem() as SyncedClipboardItem.Text
        assertEquals("来自 PC 的实时推送", pushedText.profile.text)
        assertEquals("zero HTTP control calls while WS is live", 0, httpHits.get())
        transport.acknowledgeItem(pushedText.profile.hash)

        // 2) Outbound push routes through live WS (still zero HTTP calls)
        assertTrue(transport.push(ClipboardProfile.fromText("手机发给电脑")))
        assertEquals(listOf("手机发给电脑"), wsServer.sentClipboards)
        assertEquals(0, httpHits.get())

        // 3) Server pushes event 7 (version notification for inline image) -> WS CMD_GROUP fetches it!
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 9, 8, 7)
        wsServer.serverClipboard = WeTypeWire.ClipboardMsg(
            version = 13L,
            type = WeTypeProtocol.IMAGE_INLINE,
            expireAt = 1_750_000_600L,
            binaryData = png,
            fromUin = 2002L,
            traceId = "ws-img-13",
        )
        wsServer.pushEvent7(88L)
        val pulledImg = transport.pullItem() as SyncedClipboardItem.Image
        assertEquals("image/png", pulledImg.image.mimeType)
        assertArrayEquals(png, pulledImg.image.bytes)
        assertEquals(0, httpHits.get())
        transport.acknowledgeItem(pulledImg.image.sha256)

        // 4) Server disconnects without a local stop: fall back, then resubscribe.
        try {
            wsServer.disconnectFromServer()
            withTimeout(5_000) { client.pushConnected.first { !it } }
            assertEquals("WS must not overwrite the HTTP handshake hint", httpServerKey, store.state!!.serverKey)
            val fallbackItem = transport.pullItem() as SyncedClipboardItem.Text
            assertEquals("降级 HTTP 拉取成功", fallbackItem.profile.text)
            assertTrue("HTTP fallback must be used when WS is down", httpHits.get() > 0)
            withTimeout(10_000) { client.pushConnected.first { it } }
            assertEquals(2, wsServer.wsCmds.count { it.first == WeTypeWsCodec.CMD_SYNC_START })
        } finally {
            transport.stopPush()
        }
    }
}
