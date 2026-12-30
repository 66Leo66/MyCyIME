package com.kingzcheung.xime.clipboard.sync.wetype

import com.kingzcheung.xime.clipboard.sync.SyncedClipboardItem
import com.kingzcheung.xime.clipboard.sync.SyncedImage
import com.kingzcheung.xime.plugin.core.api.ClipboardProfile
import com.kingzcheung.xime.plugin.core.sync.ClipboardSyncSession
import com.kingzcheung.xime.plugin.core.sync.SyncClipboardPort
import com.kingzcheung.xime.plugin.core.sync.SyncClipboardSnapshot
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WeTypeClientSyncTest {

    /** Minimal simulated WeType server supporting handshake, registration, pairing, inline/COS clipboard. */
    private class FakeWeTypeServer(
        var nowMs: Long = 1_750_000_000_000L,
    ) : WeTypeHttpTransport {
        private val serverIdentity = WeTypeProtocol.IdentityKey("00000000000000000000000000000002")
        var sessionKey: WeTypeProtocol.ControlKey? = null
        var nextUin = 1001L
        var groupId = 55L
        var paired = false
        var joinPollsBeforeComplete = 1
        var issuePollsBeforeJoiner = 1
        val apiFailures = ArrayDeque<Int>()
        val apiCalls = mutableListOf<Int>()
        var requireFreshSession = false
        var loseSendReceipt = false
        var keyExpiry: Long? = nowMs / 1000L + 3600L
        var registrations = 0
        var cosDownloadFailure: Int? = null
        var ecdhCount = 0
        var releasedCodes = mutableListOf<String>()
        var cosObjects = linkedMapOf<String, ByteArray>()
        val receivedMessages = mutableListOf<Pair<Int, ByteArray>>()
        var serverClipboard: WeTypeWire.ClipboardMsg? = null
        private var versionCounter = 1L

        private val peerDevice = WeTypeWire.BoundInfo(
            uin = 2002L,
            device = WeTypeWire.GroupDevice(name = "MacBook Pro", platform = 3, supportFileTransfer = true),
        )

        fun setRemoteText(text: String, expireAtSec: Long = nowMs / 1000L + 600L) {
            serverClipboard = WeTypeWire.ClipboardMsg(
                version = ++versionCounter,
                type = WeTypeProtocol.TEXT_INLINE,
                expireAt = expireAtSec,
                binaryData = text.toByteArray(Charsets.UTF_8),
                fromUin = 2002L,
                traceId = "remote-$versionCounter",
            )
        }

        fun setRemoteCosText(text: String) {
            val url = "https://wetype-test.cos.ap-shanghai.myqcloud.com/text/${++versionCounter}?sign=ok"
            cosObjects[url] = text.toByteArray(Charsets.UTF_8)
            serverClipboard = WeTypeWire.ClipboardMsg(
                version = versionCounter,
                type = WeTypeProtocol.TEXT_COS,
                expireAt = nowMs / 1000L + 600L,
                binaryData = url.toByteArray(Charsets.UTF_8),
                fromUin = 2002L,
                traceId = "cos-$versionCounter",
            )
        }

        fun setRemoteImage(plaintext: ByteArray = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4)) {
            val key = WeTypeProtocol.ImageKey.generate()
            val url = "https://wetype-test.cos.ap-shanghai.myqcloud.com/img/${++versionCounter}?sign=ok"
            cosObjects[url] = key.apply(plaintext)
            val refJson = WeTypeProtocol.ImageReference.create(plaintext, url, key).encode()
            serverClipboard = WeTypeWire.ClipboardMsg(
                version = versionCounter,
                type = WeTypeProtocol.IMAGE_COS,
                expireAt = nowMs / 1000L + 600L,
                binaryData = refJson,
                fromUin = 2002L,
                traceId = "img-$versionCounter",
            )
        }

        override suspend fun postControl(url: String, headers: Map<String, String>, body: ByteArray): WeTypeHttpReply {
            return when {
                url.endsWith("/timestamp") -> {
                    val ts = ProtoWriter().apply { writeVarintField(1, nowMs) }.toByteArray()
                    WeTypeHttpReply(200, "1", ts)
                }
                url.endsWith("/oauth_pubkey_v2") -> {
                    ecdhCount++
                    val plain = WeTypeProtocol.ControlKey.bootstrap().open(body)
                    var clientPub = ""
                    ProtoReader(plain).forEachField { f, w ->
                        if (f == 1 && w == 2) clientPub = readString()
                        if (f == 2 && w == 2 && readString().isEmpty()) requireFreshSession = false
                    }
                    sessionKey = serverIdentity.agree(clientPub)
                    val resp = ProtoWriter().apply {
                        writeInt32Field(1, 0)
                        writeStringField(2, serverIdentity.publicHex())
                        keyExpiry?.let { writeVarintField(3, it) }
                        writeStringField(4, "reg-token-xyz")
                    }.toByteArray()
                    WeTypeHttpReply(200, "1", WeTypeProtocol.ControlKey.bootstrap().seal(resp))
                }
                url.endsWith("/gen_uin_v2") -> {
                    registrations++
                    val key = requireNotNull(sessionKey)
                    key.open(body) // verify encrypted with agreed key
                    val resp = ProtoWriter().apply {
                        writeInt32Field(1, 0)
                        writeVarintField(2, nextUin)
                    }.toByteArray()
                    WeTypeHttpReply(200, "1", key.seal(resp))
                }
                url.endsWith("/api_v2") -> {
                    val command = headers.getValue("Kb-SubCmdId").toInt()
                    apiCalls += command
                    // Simulate a server rejecting a cached session without a Kb-ErrCode header.
                    if (requireFreshSession) return WeTypeHttpReply(400, null, ByteArray(0))
                    apiFailures.removeFirstOrNull()?.let { return WeTypeHttpReply(it, "1", ByteArray(0), errorCode = -42) }
                    val key = requireNotNull(sessionKey)
                    val envelope = key.open(body)
                    var uin = 0L
                    var cmd = 0
                    var inner = ByteArray(0)
                    ProtoReader(envelope).forEachField { f, w ->
                        when {
                            f == 2 && w == 0 -> uin = readVarint64()
                            f == 3 && w == 0 -> cmd = readInt32()
                            f == 5 && w == 2 -> inner = readBytes()
                        }
                    }
                    val bizBody = handleCommand(cmd, uin, inner)
                    if (cmd == WeTypeProtocol.CMD_SEND_CLIPBOARD && loseSendReceipt) {
                        return WeTypeHttpReply(400, null, ByteArray(0))
                    }
                    val baseResp = ProtoWriter().apply {
                        writeInt32Field(2, 0)
                        writeBytesField(6, bizBody)
                    }.toByteArray()
                    WeTypeHttpReply(200, "1", key.seal(baseResp))
                }
                else -> WeTypeHttpReply(404, "1", ByteArray(0))
            }
        }

        private fun handleCommand(cmd: Int, uin: Long, payload: ByteArray): ByteArray = when (cmd) {
            WeTypeProtocol.CMD_JOIN -> ProtoWriter().apply {
                writeInt32Field(1, 0)
                writeStringField(2, "bind-join-1")
                writeUInt32Field(3, 0)
                writeBytesField(4, WeTypeWire.Device("MacBook Pro", 3).encode())
            }.toByteArray()

            WeTypeProtocol.CMD_FETCH_BIND -> {
                val state = if (joinPollsBeforeComplete > 0) {
                    joinPollsBeforeComplete--
                    0
                } else {
                    paired = true
                    1
                }
                ProtoWriter().apply {
                    writeInt32Field(1, 0)
                    writeUInt32Field(2, state)
                }.toByteArray()
            }

            WeTypeProtocol.CMD_REQUEST_CODE -> ProtoWriter().apply {
                writeInt32Field(1, 0)
                writeStringField(2, "042689")
            }.toByteArray()

            WeTypeProtocol.CMD_POLL_CODE -> {
                if (issuePollsBeforeJoiner > 0) {
                    issuePollsBeforeJoiner--
                    ProtoWriter().apply { writeUInt32Field(1, 0) }.toByteArray()
                } else {
                    ProtoWriter().apply {
                        writeUInt32Field(1, 1)
                        writeStringField(2, "bind-issue-1")
                        writeBytesField(4, WeTypeWire.Device("iPhone", 2).encode())
                    }.toByteArray()
                }
            }

            WeTypeProtocol.CMD_CONFIRM_BIND -> {
                paired = true
                ProtoWriter().apply {
                    writeInt32Field(1, 0)
                    writeVarintField(2, groupId)
                    writeBytesField(3, encodeBoundInfo(peerDevice))
                }.toByteArray()
            }

            WeTypeProtocol.CMD_RELEASE_BIND -> {
                ProtoReader(payload).forEachField { f, w ->
                    if (f == 3 && w == 2) releasedCodes += readString()
                }
                ByteArray(0)
            }

            WeTypeProtocol.CMD_GROUP -> {
                if (!paired) {
                    ProtoWriter().apply { writeInt32Field(2, WeTypeProtocol.STATUS_NOT_IN_GROUP) }.toByteArray()
                } else {
                    val selfBound = WeTypeWire.BoundInfo(
                        uin = uin,
                        device = WeTypeWire.GroupDevice(name = "CyIME Test", platform = 1),
                    )
                    val groupBytes = ProtoWriter().apply {
                        writeVarintField(1, groupId)
                        writeBytesField(2, encodeBoundInfo(selfBound))
                        writeBytesField(2, encodeBoundInfo(peerDevice))
                        serverClipboard?.let { writeBytesField(3, it.encode()) }
                    }.toByteArray()
                    ProtoWriter().apply {
                        writeBytesField(1, groupBytes)
                        writeInt32Field(2, 0)
                    }.toByteArray()
                }
            }

            WeTypeProtocol.CMD_COS_CREDENTIALS -> {
                val url = "https://wetype-upload.cos.ap-guangzhou.myqcloud.com/clip/large?sign=put"
                ProtoWriter().apply {
                    writeStringField(4, url)
                    writeStringField(5, url)
                    writeVarintField(6, 2048L)
                }.toByteArray()
            }

            WeTypeProtocol.CMD_SEND_CLIPBOARD -> {
                var msg: WeTypeWire.ClipboardMsg? = null
                ProtoReader(payload).forEachField { f, w ->
                    if (f == 3 && w == 2) msg = WeTypeWire.ClipboardMsg.decode(readBytes())
                }
                val received = requireNotNull(msg)
                receivedMessages += (received.type!! to received.binaryData!!)
                ProtoWriter().apply {
                    writeInt32Field(1, 0)
                    writeVarintField(2, ++versionCounter)
                }.toByteArray()
            }

            else -> error("unexpected cmd $cmd")
        }

        private fun encodeBoundInfo(info: WeTypeWire.BoundInfo): ByteArray {
            val dev = requireNotNull(info.device)
            val devBytes = ProtoWriter().apply {
                writeStringField(1, dev.name)
                writeUInt32Field(2, dev.platform)
                writeBoolField(5, dev.supportFileTransfer)
            }.toByteArray()
            return ProtoWriter().apply {
                writeVarintField(1, info.uin)
                writeBytesField(2, devBytes)
            }.toByteArray()
        }

        override suspend fun putCos(url: String, body: ByteArray): Int {
            cosObjects[url] = body
            return 200
        }

        override suspend fun getCos(url: String, maxBytes: Int): ByteArray {
            cosDownloadFailure?.let { throw WeTypeError.CosHttp(it) }
            return cosObjects[url] ?: error("COS object missing for $url")
        }
    }

    @Test
    fun registrationAndJoinPairingFlowWorksEndToEnd() = runBlocking {
        val server = FakeWeTypeServer()
        val store = InMemoryStateStore()
        val client = WeTypeClient(store = store, transport = server, nowMs = { 1_750_000_000_000L })

        client.ensureIdentity("CyIME Test")
        val join = client.startJoin("123456")
        assertEquals("MacBook Pro", join.peerName)
        assertEquals(1001L, store.state!!.uin)

        assertEquals(WeTypeJoinPollResult.Pending, client.pollJoin(join))
        val paired = client.pollJoin(join) as WeTypeJoinPollResult.Paired
        assertEquals(55L, paired.group.id)
        assertEquals(2, paired.group.devices.size)
    }

    @Test
    fun issuerPairingFlowAndCancelWorkEndToEnd() = runBlocking {
        val server = FakeWeTypeServer()
        val store = InMemoryStateStore()
        val client = WeTypeClient(store = store, transport = server, nowMs = { 1_750_000_000_000L })

        client.ensureIdentity("CyIME Test")
        val issue = client.requestPairingCode()
        assertEquals("042689", issue.code)

        assertEquals(WeTypeIssuePollResult.AwaitingPeer, client.pollIssuedCode(issue))
        val confirm = client.pollIssuedCode(issue) as WeTypeIssuePollResult.ConfirmationRequired
        assertEquals("iPhone", confirm.peerName)

        val group = client.confirmIssuedPairing(confirm.bindId)
        assertEquals(55L, group.id)

        client.cancelPairing(code = "042689")
        assertEquals(listOf("042689"), server.releasedCodes)
    }

    @Test
    fun pushSupportsInlineAndCosLargeTextAndPullHandlesCosAndImageSkip() = runBlocking {
        val server = FakeWeTypeServer().apply { paired = true }
        val store = InMemoryStateStore()
        val client = WeTypeClient(store = store, transport = server, nowMs = { 1_750_000_000_000L })
        client.ensureIdentity("CyIME Test")

        // 1) Inline text push
        client.sendText("短文本同步测试")
        assertEquals(WeTypeProtocol.TEXT_INLINE, server.receivedMessages.last().first)
        assertEquals("短文本同步测试", server.receivedMessages.last().second.toString(Charsets.UTF_8))

        // 2) Large text (> 256 KiB) uploads via COS
        val largeText = "A".repeat(300 * 1024)
        client.sendText(largeText)
        assertEquals(WeTypeProtocol.TEXT_COS, server.receivedMessages.last().first)
        val uploadedUrl = server.receivedMessages.last().second.toString(Charsets.UTF_8)
        assertEquals(largeText, server.cosObjects[uploadedUrl]?.toString(Charsets.UTF_8))

        // 3) Pull COS text
        val remoteLarge = "远端大文本" + "B".repeat(260 * 1024)
        server.setRemoteCosText(remoteLarge)
        val pulled = client.pollClipboardText()
        assertNotNull(pulled)
        assertEquals(remoteLarge, pulled!!.text)
        client.acknowledge(pulled.hash)

        // 4) Remote image is skipped gracefully without throwing
        server.setRemoteImage()
        assertNull(client.pollClipboardText())
        assertNull("skipped image version is marked consumed", store.state!!.pending)
    }

    @Test
    fun sessionReinitializesAutomaticallyAfter401() = runBlocking {
        val server = FakeWeTypeServer().apply { paired = true }
        val store = InMemoryStateStore()
        val client = WeTypeClient(store = store, transport = server, nowMs = { 1_750_000_000_000L })
        client.ensureIdentity("CyIME Test")
        client.initialize()
        assertEquals(1, server.ecdhCount)

        server.apiFailures.addLast(401)
        val group = client.fetchGroup()
        assertNotNull(group)
        assertEquals("client must re-handshake once on 401", 2, server.ecdhCount)
    }

    @Test
    fun group400RenewsWithoutCachedHintAndPreservesIdentityAndReceipts() = runBlocking {
        val server = FakeWeTypeServer().apply { paired = true; keyExpiry = null }
        val store = InMemoryStateStore()
        val client = WeTypeClient(store = store, transport = server, nowMs = { server.nowMs })
        client.ensureIdentity("CyIME Test")
        server.setRemoteText("pending")
        val pending = client.pollClipboardText()!!
        val identity = store.state!!
        server.nowMs += 3_600_000
        server.requireFreshSession = true
        assertNull(WeTypeTransport(client).testConnection())
        assertEquals(2, server.ecdhCount)
        assertEquals(1, server.registrations)
        assertEquals(identity.uin, store.state!!.uin)
        assertEquals(identity.deviceCode, store.state!!.deviceCode)
        assertEquals(pending.hash, client.pollClipboardText()!!.hash)
        client.acknowledge(pending.hash)

        server.setRemoteText("after idle")
        server.requireFreshSession = true
        assertEquals("after idle", client.pollClipboardText()!!.text)
        assertEquals(3, server.ecdhCount)
        assertEquals(identity.consumed + (server.groupId to identity.pending!!.version), store.state!!.consumed)
        assertEquals(1, server.registrations)
    }

    @Test
    fun persistentGroup400StopsAfterOneRetryAndDoesNotUnpair() = runBlocking {
        val server = FakeWeTypeServer().apply { paired = true }
        val observed = mutableListOf<WeTypeGroup?>()
        val client = WeTypeClient(store = InMemoryStateStore(), transport = server,
            nowMs = { server.nowMs }, onGroupObserved = { observed += it })
        client.ensureIdentity("CyIME Test")
        val group = client.fetchGroup()
        server.apiFailures.addAll(listOf(400, 400))
        val failure = runCatching { client.fetchGroup(refreshSession = true) }.exceptionOrNull() as WeTypeError.Http
        assertEquals(400, failure.status)
        assertEquals("API 34", failure.stage)
        assertEquals(-42, failure.errorCode)
        assertTrue(failure.message.orEmpty().contains("已重建会话"))
        assertEquals(3, server.apiCalls.size)
        assertEquals(3, server.ecdhCount)
        assertEquals(listOf(group), observed)
        assertEquals(group, client.fetchGroup())
        assertEquals(4, server.ecdhCount)
        assertEquals(1, server.registrations)
    }

    @Test
    fun groupRecoveryDoesNotRetryOtherBadRequestsOrOverrideRateLimiting() = runBlocking {
        val server = FakeWeTypeServer().apply { paired = true }
        val client = WeTypeClient(store = InMemoryStateStore(), transport = server, nowMs = { server.nowMs })
        client.ensureIdentity("CyIME Test")
        server.apiFailures.addLast(400)
        val failure = runCatching { client.pollIssuedCode(WeTypeIssueSession("123456")) }.exceptionOrNull()
        assertTrue(failure is WeTypeError.Http && failure.status == 400 && !failure.afterSessionRefresh)
        assertEquals(listOf(WeTypeProtocol.CMD_POLL_CODE), server.apiCalls)
        server.apiFailures.addAll(listOf(400, 429))
        val limited = runCatching { client.fetchGroup() }.exceptionOrNull() as WeTypeError.Http
        assertEquals(429, limited.status)
        assertEquals(2, server.ecdhCount)
        assertEquals(3, server.apiCalls.size)
        assertEquals(1, server.registrations)
    }

    @Test
    fun group400DuringSendRetriesTheCheckButNeverThePublication() = runBlocking {
        val server = FakeWeTypeServer().apply { paired = true; loseSendReceipt = true }
        val client = WeTypeClient(store = InMemoryStateStore(), transport = server, nowMs = { server.nowMs })
        client.ensureIdentity("CyIME Test")
        client.initialize()
        server.requireFreshSession = true
        val error = runCatching { client.sendText("only once") }.exceptionOrNull()
        assertTrue(error is WeTypeError.OutcomeUnknown && error.http?.status == 400)
        assertEquals(2, server.ecdhCount)
        assertEquals(1, server.apiCalls.count { it == WeTypeProtocol.CMD_SEND_CLIPBOARD })
        assertEquals(1, server.receivedMessages.size)
        assertEquals(1, server.registrations)
    }

    @Test
    fun expiryRenewsOnlyTheSessionUsingServerTime() = runBlocking {
        for (unit in listOf(1L, 1000L)) {
            val server = FakeWeTypeServer().apply { paired = true; keyExpiry = (nowMs / 1000 + 3600) * unit }
            val store = InMemoryStateStore()
            val client = WeTypeClient(store = store, transport = server, nowMs = { server.nowMs - 120_000 })
            client.ensureIdentity("CyIME Test")
            val group = client.fetchGroup()
            val identity = store.state!!
            server.nowMs += 1_800_000
            assertEquals(group, client.fetchGroup())
            assertEquals(1, server.ecdhCount)
            server.nowMs += 1_801_000
            server.keyExpiry = null
            assertEquals(group, client.fetchGroup())
            assertEquals("renew before using the expired key", 2, server.ecdhCount)
            client.sendText("after idle")
            assertEquals(2, server.ecdhCount)
            assertEquals(1, server.registrations)
            assertEquals(identity.uin, store.state!!.uin)
            assertEquals(identity.deviceCode, store.state!!.deviceCode)
            assertEquals(1, server.receivedMessages.size)
        }
    }

    @Test
    fun rejectedSessionDoesNotUnpairOrRetryIndefinitely() = runBlocking {
        val server = FakeWeTypeServer().apply { paired = true }
        val observed = mutableListOf<WeTypeGroup?>()
        val client = WeTypeClient(store = InMemoryStateStore(), transport = server,
            nowMs = { server.nowMs }, onGroupObserved = { observed += it })
        client.ensureIdentity("CyIME Test")
        val group = client.fetchGroup()
        server.apiFailures.addAll(listOf(403, 403))
        val failure = runCatching { client.fetchGroup() }.exceptionOrNull() as WeTypeError.Http
        assertEquals(403, failure.status)
        assertEquals(2, server.ecdhCount)
        assertEquals(listOf(group), observed)
        assertEquals(group, client.fetchGroup())
        assertEquals("do not reuse a twice-rejected session", 3, server.ecdhCount)
        server.apiFailures.addLast(429)
        val limited = runCatching { client.fetchGroup() }.exceptionOrNull() as WeTypeError.Http
        assertEquals(429, limited.status)
        assertEquals(3, server.ecdhCount)
        assertEquals(listOf(group, group), observed)
        server.paired = false
        assertNull(client.fetchGroup())
        assertNull(observed.last())
        assertEquals(1, server.registrations)
    }

    @Test
    fun manualRefreshRecoversWithoutRegistrationOrDiscardingReceipts() = runBlocking {
        val server = FakeWeTypeServer().apply { paired = true; keyExpiry = null }
        val store = InMemoryStateStore()
        val client = WeTypeClient(store = store, transport = server, nowMs = { server.nowMs })
        client.ensureIdentity("CyIME Test")
        server.setRemoteText("pending")
        val receipt = client.pollClipboardText()!!
        server.apiFailures.addLast(502)
        val failure = WeTypeTransport(client).testConnection().orEmpty()
        assertTrue(failure.contains("HTTP 502"))
        assertTrue(failure.contains("API 34"))
        assertTrue(failure.contains("Kb-ErrCode=-42"))
        assertEquals(1, server.ecdhCount)
        assertNotNull(client.fetchGroup(refreshSession = true))
        assertEquals(2, server.ecdhCount)
        assertEquals(1, server.registrations)
        assertEquals(receipt.hash, client.pollClipboardText()!!.hash)
        client.acknowledge(receipt.hash)
        assertNull(client.pollClipboardText())
    }

    @Test
    fun cosForbiddenIsNotADeviceSessionFailure() = runBlocking {
        val server = FakeWeTypeServer().apply { paired = true; cosDownloadFailure = 403 }
        val client = WeTypeClient(store = InMemoryStateStore(), transport = server, nowMs = { server.nowMs })
        client.ensureIdentity("CyIME Test")
        server.setRemoteCosText("cloud text")
        val error = runCatching { client.pollClipboardText() }.exceptionOrNull()
        assertTrue(error is WeTypeError.CosHttp && error.status == 403)
        server.cosDownloadFailure = null
        assertEquals("cloud text", client.pollClipboardText()!!.text)
        assertEquals(1, server.ecdhCount)
        assertEquals(1, server.registrations)
    }

    @Test
    fun clipboardSyncSessionIntegratesWithWeTypeTransportWithoutEchoLoop() = runBlocking {
        val server = FakeWeTypeServer().apply { paired = true }
        val store = InMemoryStateStore()
        val client = WeTypeClient(store = store, transport = server, nowMs = { 1_750_000_000_000L })
        client.ensureIdentity("CyIME Test")
        val transport = WeTypeTransport(client)

        var clip = SyncClipboardSnapshot("初始文本", revision = 1L)
        val port = object : SyncClipboardPort {
            override fun read(): SyncClipboardSnapshot = clip
            override fun writeIfUnchanged(expected: SyncClipboardSnapshot, text: String): Boolean {
                if (clip != expected) return false
                clip = SyncClipboardSnapshot(text, revision = clip.revision + 1L)
                return true
            }
        }
        val errors = mutableListOf<Exception>()
        val session = ClipboardSyncSession(
            plugin = transport,
            clipboard = port,
            now = { 10_000L },
            reportFailure = { errors += it },
            maxTextBytes = WeTypeProtocol.MAX_TEXT_BYTES,
        )

        // Local copy pushes to WeType server
        clip = SyncClipboardSnapshot("手机复制给电脑", revision = 2L)
        session.localChanged(clip)
        session.pump { false }
        assertTrue(errors.isEmpty())
        assertEquals(1, server.receivedMessages.size)
        assertEquals("手机复制给电脑", server.receivedMessages[0].second.toString(Charsets.UTF_8))

        // Remote copy pulls into local clipboard and acknowledges
        server.setRemoteText("电脑复制给手机")
        session.pump { true }
        assertTrue(errors.isEmpty())
        assertEquals("电脑复制给手机", clip.text)
        assertNull("pending receipt acknowledged", store.state!!.pending)

        // Subsequent pump does NOT echo the received text back to server
        session.localChanged(clip)
        session.pump { true }
        assertEquals("must not echo pulled text back to server", 1, server.receivedMessages.size)
        assertNull(transport.testConnection())
    }

    @Test
    fun imageSyncSupportsEncryptedSendPullPendingReplayAckAndLoopGuard() = runBlocking {
        val server = FakeWeTypeServer().apply { paired = true }
        val store = InMemoryStateStore()
        val imageCache = InMemoryWeTypeImageCache()
        val client = WeTypeClient(
            store = store,
            transport = server,
            imageCache = imageCache,
            nowMs = { 1_750_000_000_000L },
        )
        client.ensureIdentity("CyIME Test")
        val transport = WeTypeTransport(client)

        // 1) Send PNG image: encrypted with AES-128-CTR to COS + IMAGE_COS JSON reference published.
        val samplePng = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x10, 0x20, 0x30, 0x40, 0x50, 0x60, 0x70, 0x80.toByte(),
        )
        val sampleSha = ClipboardProfile.sha256Hex(samplePng)
        assertTrue(transport.pushImage(SyncedImage(samplePng, "image/png", sampleSha)))
        assertEquals(WeTypeProtocol.IMAGE_COS, server.receivedMessages.last().first)
        val publishedRef = WeTypeProtocol.ImageReference.decode(server.receivedMessages.last().second)
        val uploadedCipher = requireNotNull(server.cosObjects[publishedRef.url])
        assertArrayEquals("COS ciphertext must decrypt to original PNG", samplePng, publishedRef.decrypt(uploadedCipher))

        // 2) Receive JPEG image from peer: download from COS, decrypt, verify MD5, persist pending in cache.
        val remoteJpg = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(),
            0x01, 0x02, 0x03, 0x04, 0x05, 0x06,
        )
        server.setRemoteImage(remoteJpg)
        val pulled = transport.pullItem() as SyncedClipboardItem.Image
        assertEquals("image/jpeg", pulled.image.mimeType)
        assertArrayEquals(remoteJpg, pulled.image.bytes)
        assertEquals("MacBook Pro", pulled.image.source)
        assertNotNull(store.state!!.pending)
        assertTrue(store.state!!.pending!!.isImage)

        // 3) Reopen client before ack replays cached pending image cleanly.
        val reopened = WeTypeClient(store = store, transport = server, imageCache = imageCache, nowMs = { 1_750_000_000_000L })
        val replayed = reopened.pollClipboardItem() as SyncedClipboardItem.Image
        assertArrayEquals(remoteJpg, replayed.image.bytes)

        // 4) Echo-loop guard: pushing the same received image hash must not re-upload.
        val beforeCount = server.receivedMessages.size
        assertTrue(transport.pushImage(pulled.image))
        assertEquals("received image must not echo back", beforeCount, server.receivedMessages.size)

        // 5) Acknowledge commits cursor, removes pending cache entry, and prevents replay.
        transport.acknowledgeItem(pulled.image.sha256)
        assertNull(store.state!!.pending)
        val reopenedAfterAck = WeTypeClient(store = store, transport = server, imageCache = imageCache, nowMs = { 1_750_000_000_000L })
        assertNull(reopenedAfterAck.pollClipboardItem())

        // A deliberate copy after the received clip is a new clipboard revision.
        transport.onLocalCopy()
        assertTrue(transport.pushImage(pulled.image))
        assertEquals(beforeCount + 1, server.receivedMessages.size)
    }
}
