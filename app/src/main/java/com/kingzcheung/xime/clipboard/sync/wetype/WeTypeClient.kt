package com.kingzcheung.xime.clipboard.sync.wetype

import com.kingzcheung.xime.clipboard.sync.SyncedClipboardItem
import com.kingzcheung.xime.clipboard.sync.SyncedImage
import com.kingzcheung.xime.plugin.core.api.ClipboardProfile
import com.kingzcheung.xime.plugin.core.sync.ClipboardPushOutcomeUnknown
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class WeTypeDevice(
    val uin: Long,
    val name: String,
    val platform: Int,
    val supportsFileTransfer: Boolean = false,
) {
    val platformLabel: String
        get() = when (platform) {
            1 -> "Android"
            2 -> "iOS"
            3, 5 -> "macOS"
            4, 6 -> "Windows"
            7 -> "HarmonyOS"
            else -> "其他设备"
        }
}

data class WeTypeGroup(
    val id: Long,
    val devices: List<WeTypeDevice>,
)

data class WeTypeSendReceipt(
    val groupId: Long,
    val version: Long,
    val traceId: String,
)

data class PendingWeTypeClipboard(
    val groupId: Long,
    val version: Long,
    val fromUin: Long,
    val sourceName: String,
    val traceId: String,
    val text: String = "",
    val hash: String,
    val isImage: Boolean = false,
    val imageCacheKey: String? = null,
    val imageMime: String? = null,
    val imageSize: Int = 0,
)

/** Backing cache for unacknowledged received images so multi-MB bytes are never placed in SharedPreferences. */
interface WeTypeImageCache {
    fun write(key: String, bytes: ByteArray)
    fun read(key: String, maxBytes: Int): ByteArray?
    fun delete(key: String)
    fun clear()
}

class InMemoryWeTypeImageCache : WeTypeImageCache {
    private val map = ConcurrentHashMap<String, ByteArray>()
    override fun write(key: String, bytes: ByteArray) {
        map[key] = bytes.copyOf()
    }

    override fun read(key: String, maxBytes: Int): ByteArray? =
        map[key]?.takeIf { it.size <= maxBytes }?.copyOf()

    override fun delete(key: String) {
        map.remove(key)
    }

    override fun clear() {
        map.clear()
    }
}

class DiskWeTypeImageCache(private val directory: File) : WeTypeImageCache {
    private fun safeFile(key: String): File {
        val sanitized = key.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return File(directory, sanitized)
    }

    override fun write(key: String, bytes: ByteArray) {
        directory.mkdirs()
        val target = safeFile(key)
        val tmp = File(directory, "${target.name}.tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(target)) {
            target.writeBytes(bytes)
            tmp.delete()
        }
    }

    override fun read(key: String, maxBytes: Int): ByteArray? {
        val file = safeFile(key)
        if (!file.isFile) return null
        val len = file.length()
        if (len <= 0L || len > maxBytes.toLong()) return null
        return runCatching { file.readBytes() }.getOrNull()
    }

    override fun delete(key: String) {
        runCatching { safeFile(key).delete() }
    }

    override fun clear() {
        runCatching { directory.listFiles()?.forEach { it.delete() } }
    }
}

data class WeTypeIdentityState(
    val format: Int = 1,
    val deviceName: String,
    val privateKeyHex: String,
    val deviceCode: String,
    val uuid: String,
    val uin: Long = 0L,
    val serverKey: String = "",
    val consumed: Map<Long, Long> = emptyMap(),
    val pending: PendingWeTypeClipboard? = null,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("format", format)
        put("device_name", deviceName)
        put("private_key_hex", privateKeyHex)
        put("device_code", deviceCode)
        put("uuid", uuid)
        put("uin", uin)
        put("server_key", serverKey)
        val consumedObj = JSONObject()
        consumed.forEach { (k, v) -> consumedObj.put(k.toString(), v) }
        put("consumed", consumedObj)
        if (pending != null) {
            put("pending", JSONObject().apply {
                put("group_id", pending.groupId)
                put("version", pending.version)
                put("from_uin", pending.fromUin)
                put("source_name", pending.sourceName)
                put("trace_id", pending.traceId)
                put("text", pending.text)
                put("hash", pending.hash)
                put("is_image", pending.isImage)
                if (pending.imageCacheKey != null) put("image_cache_key", pending.imageCacheKey)
                if (pending.imageMime != null) put("image_mime", pending.imageMime)
                if (pending.imageSize > 0) put("image_size", pending.imageSize)
            })
        } else {
            put("pending", JSONObject.NULL)
        }
    }

    companion object {
        fun createNew(deviceName: String): WeTypeIdentityState {
            val trimmed = deviceName.trim()
            require(trimmed.isNotEmpty() && trimmed.toByteArray(Charsets.UTF_8).size <= 128) {
                "设备名称需为 1–128 字节"
            }
            val key = WeTypeProtocol.IdentityKey.generate()
            return WeTypeIdentityState(
                format = 1,
                deviceName = trimmed,
                privateKeyHex = key.privateHex,
                deviceCode = WeTypeProtocol.generateDeviceCode(),
                uuid = UUID.randomUUID().toString(),
            )
        }

        fun fromJson(json: JSONObject): WeTypeIdentityState {
            val format = json.optInt("format", 0)
            require(format == 1) { "不支持的身份数据版本" }
            val deviceName = json.getString("device_name")
            val privateKeyHex = json.getString("private_key_hex")
            val deviceCode = json.getString("device_code")
            val uuid = json.getString("uuid")
            require(deviceName.isNotBlank() && deviceName.toByteArray(Charsets.UTF_8).size <= 128) { "设备名称无效" }
            require(WeTypeProtocol.isValidDeviceCode(deviceCode)) { "设备标识校验失败" }
            WeTypeProtocol.IdentityKey(privateKeyHex)
            UUID.fromString(uuid)

            val consumed = linkedMapOf<Long, Long>()
            json.optJSONObject("consumed")?.let { obj ->
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val groupId = key.toLongOrNull() ?: continue
                    val version = obj.optLong(key, 0L)
                    if (groupId > 0L && version > 0L) consumed[groupId] = version
                }
            }
            val pending = json.optJSONObject("pending")?.let { p ->
                val groupId = p.optLong("group_id", 0L)
                val version = p.optLong("version", 0L)
                val fromUin = p.optLong("from_uin", 0L)
                val isImage = p.optBoolean("is_image", false)
                val text = p.optString("text", "")
                val hash = p.optString("hash", "")
                val imageCacheKey = p.optString("image_cache_key", "").ifEmpty { null }
                val imageMime = p.optString("image_mime", "").ifEmpty { null }
                val imageSize = p.optInt("image_size", 0)
                val valid = groupId > 0 && version > 0 && fromUin > 0 && hash.isNotEmpty() &&
                    if (isImage) (imageCacheKey != null && imageSize > 0) else text.isNotEmpty()
                if (valid) {
                    PendingWeTypeClipboard(
                        groupId = groupId,
                        version = version,
                        fromUin = fromUin,
                        sourceName = p.optString("source_name", "微信输入法"),
                        traceId = p.optString("trace_id", ""),
                        text = text,
                        hash = hash,
                        isImage = isImage,
                        imageCacheKey = imageCacheKey,
                        imageMime = imageMime,
                        imageSize = imageSize,
                    )
                } else null
            }
            return WeTypeIdentityState(
                format = format,
                deviceName = deviceName,
                privateKeyHex = privateKeyHex,
                deviceCode = deviceCode,
                uuid = uuid,
                uin = json.optLong("uin", 0L),
                serverKey = json.optString("server_key", ""),
                consumed = consumed,
                pending = pending,
            )
        }
    }
}

interface WeTypeStateStore {
    fun load(): WeTypeIdentityState?
    fun save(state: WeTypeIdentityState)
    fun clear()
}

data class WeTypeHttpReply(
    val code: Int,
    val compression: String?,
    val body: ByteArray,
    val errorCode: Int? = null,
)

interface WeTypeHttpTransport {
    suspend fun postControl(url: String, headers: Map<String, String>, body: ByteArray): WeTypeHttpReply
    suspend fun putCos(url: String, body: ByteArray): Int
    suspend fun getCos(url: String, maxBytes: Int): ByteArray
}

internal class OkHttpWeTypeTransport : WeTypeHttpTransport {
    private val controlClient = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false) // Never transparently replay a publication after a lost response.
        .callTimeout(25, TimeUnit.SECONDS)
        .build()

    private val cosClient = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .callTimeout(40, TimeUnit.SECONDS)
        .build()

    override suspend fun postControl(
        url: String,
        headers: Map<String, String>,
        body: ByteArray,
    ): WeTypeHttpReply = withContext(Dispatchers.IO) {
        val reqBuilder = Request.Builder()
            .url(url)
            .post(body.toRequestBody("application/octet-stream".toMediaType()))
        headers.forEach { (k, v) ->
            if (!k.equals("Content-Type", ignoreCase = true)) reqBuilder.header(k, v)
        }
        controlClient.newCall(reqBuilder.build()).execute().use { resp ->
            val raw = if (resp.isSuccessful) readBounded(resp.body.source(), WeTypeProtocol.MAX_CONTROL_BYTES) else ByteArray(0)
            WeTypeHttpReply(resp.code, resp.header("Kb-CompressionType"), raw, resp.header("Kb-ErrCode")?.toIntOrNull())
        }
    }

    override suspend fun putCos(url: String, body: ByteArray): Int = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(url)
            .put(body.toRequestBody("application/octet-stream".toMediaType()))
            .build()
        cosClient.newCall(req).execute().use { it.code }
    }

    override suspend fun getCos(url: String, maxBytes: Int): ByteArray = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(url).get().build()
        cosClient.newCall(req).execute().use { resp ->
            if (resp.code != 200) throw WeTypeError.CosHttp(resp.code)
            val contentLength = resp.body.contentLength()
            if (contentLength > maxBytes.toLong()) throw WeTypeError.Invalid("远端文本超出大小限制")
            val raw = readBounded(resp.body.source(), maxBytes)
            if (raw.isEmpty()) throw WeTypeError.Invalid("远端文本内容为空")
            raw
        }
    }

    private fun readBounded(source: okio.BufferedSource?, maxBytes: Int): ByteArray {
        if (source == null) return ByteArray(0)
        val buffer = Buffer()
        val limit = maxBytes.toLong()
        while (buffer.size <= limit) {
            val toRead = minOf(8192L, limit + 1L - buffer.size)
            val read = source.read(buffer, toRead)
            if (read == -1L) break
        }
        if (buffer.size > limit) throw WeTypeError.Invalid("服务端响应超出大小限制")
        return buffer.readByteArray()
    }
}

sealed class WeTypeError(message: String) : IllegalStateException(message) {
    class NotConfigured : WeTypeError("尚未初始化微信输入法身份")
    class NotPaired : WeTypeError("尚未配对其他设备")
    class Http(
        val status: Int,
        val stage: String = "API",
        val errorCode: Int? = null,
        val afterSessionRefresh: Boolean = false,
    ) : WeTypeError(
        "微信输入法服务请求失败（$stage，HTTP $status${errorCode?.let { "，Kb-ErrCode=$it" }.orEmpty()}）" +
            if (afterSessionRefresh) "，已重建会话并重试，未清除本机身份" else ""
    )
    class CosHttp(val status: Int) : WeTypeError("微信输入法云存储请求失败（HTTP $status）")
    class Business(val command: Int, val status: Int) : WeTypeError(businessMessage(command, status))
    class OutcomeUnknown(val http: Http? = null) : WeTypeError(
        "发送结果未确认，请在对端检查后再重试" + (http?.let { "（${it.stage}，HTTP ${it.status}）" } ?: "")
    ), ClipboardPushOutcomeUnknown
    class Invalid(detail: String) : WeTypeError(detail)

    companion object {
        private fun businessMessage(command: Int, status: Int): String = when {
            command == WeTypeProtocol.CMD_JOIN -> "配对码无效、已过期或当前设备已在配对组中（$status）"
            command == WeTypeProtocol.CMD_GROUP && status == WeTypeProtocol.STATUS_NOT_IN_GROUP -> "当前尚未加入配对组"
            else -> "微信输入法服务拒绝了请求（cmd=$command, status=$status）"
        }
    }
}

data class WeTypeJoinSession(
    val bindId: String,
    val peerName: String,
    val peerPlatform: Int,
)

sealed interface WeTypeJoinPollResult {
    data object Pending : WeTypeJoinPollResult
    data class Paired(val group: WeTypeGroup, val peerName: String) : WeTypeJoinPollResult
    data object Cancelled : WeTypeJoinPollResult
}

data class WeTypeIssueSession(val code: String)

sealed interface WeTypeIssuePollResult {
    data object AwaitingPeer : WeTypeIssuePollResult
    data class ConfirmationRequired(
        val bindId: String,
        val peerName: String,
        val peerPlatform: Int,
    ) : WeTypeIssuePollResult
    data object CodeUnavailable : WeTypeIssuePollResult
}

/**
 * Stateful WeType clipboard & pairing protocol client.
 *
 * Mirrors `wx-ime-sdk`'s session handshake (`/timestamp` -> `/oauth_pubkey_v2` -> `/gen_uin_v2`),
 * encrypted `/api_v2` RPCs, pairing transactions, and durable clipboard version tracking.
 */
class WeTypeClient internal constructor(
    private val store: WeTypeStateStore,
    private val transport: WeTypeHttpTransport = OkHttpWeTypeTransport(),
    private val imageCache: WeTypeImageCache = InMemoryWeTypeImageCache(),
    private val wsFactory: WeTypeWsFactory? = OkHttpWeTypeWsFactory(),
    private val host: String = WeTypeProtocol.HOST,
    private val wsUrl: String = WeTypeWsCodec.WS_URL,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val onGroupObserved: (WeTypeGroup?) -> Unit = {},
    private val onPushConnectionChanged: (Boolean) -> Unit = {},
) {
    constructor(
        store: WeTypeStateStore,
        transport: WeTypeHttpTransport = OkHttpWeTypeTransport(),
        imageCache: WeTypeImageCache = InMemoryWeTypeImageCache(),
        host: String = WeTypeProtocol.HOST,
        nowMs: () -> Long = System::currentTimeMillis,
        onGroupObserved: (WeTypeGroup?) -> Unit = {},
        onPushConnectionChanged: (Boolean) -> Unit = {},
    ) : this(store, transport, imageCache, OkHttpWeTypeWsFactory(), host, WeTypeWsCodec.WS_URL, nowMs, onGroupObserved, onPushConnectionChanged)

    private val mutex = Mutex()
    private val pushScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var state: WeTypeIdentityState? = store.load()
    private var sessionKey: WeTypeProtocol.ControlKey? = null
    private var keyExpiryMs = Long.MAX_VALUE
    private var clockOffsetMs: Long = 0L
    private var taskCounter: Long = 1L

    @Volatile
    private var activeWs: WeTypeWebSocketSession? = null
    private var pushLoopJob: Job? = null
    private val wsReconnectWake = Channel<Unit>(Channel.CONFLATED)

    @Volatile
    private var pushCallback: (() -> Unit)? = null

    @Volatile
    private var lastWsAttemptMs: Long = 0L

    @Volatile
    private var lastKnownGroup: WeTypeGroup? = null

    private val connection = MutableStateFlow(false)
    val pushConnected = connection.asStateFlow()

    private fun reportConnection(connected: Boolean) {
        connection.value = connected
        onPushConnectionChanged(connected)
    }

    fun currentState(): WeTypeIdentityState? = state

    fun startPushStream(onRemoteUpdate: () -> Unit) {
        pushCallback = onRemoteUpdate
        val factory = wsFactory ?: return
        if (pushLoopJob?.isActive == true) return
        pushLoopJob = pushScope.launch {
            var backoffMs = WS_RECONNECT_INITIAL_MS
            while (isActive) {
                val current = mutex.withLock { state ?: store.load().also { state = it } }
                if (current == null || current.uin <= 0L) {
                    withTimeoutOrNull(WS_IDLE_WAIT_MS) { wsReconnectWake.receive() }
                    continue
                }
                lastWsAttemptMs = nowMs()
                val disconnected = Channel<String>(Channel.CONFLATED)
                val ws = WeTypeWebSocketSession(
                    factory = factory,
                    url = wsUrl,
                    nowMs = nowMs,
                    onPush = { event -> pushScope.launch { handlePushEvent(event) } },
                    onClosed = { reason -> disconnected.trySend(reason) },
                )
                val connectedAt = try {
                    ws.connectAndSubscribe(current)
                    mutex.withLock {
                        val latest = requireStateLocked()
                        if (!isActive || latest.uin != current.uin || !ws.isConnected) {
                            throw WeTypeError.Invalid("推送连接已失效")
                        }
                        // The socket has its own session. Never persist its server key as the
                        // previous HTTP key, even if the socket finishes connecting last.
                        clearHttpSessionLocked()
                        clockOffsetMs = ws.clockOffsetMs
                        activeWs = ws
                    }
                    reportConnection(true)
                    // Catch up once on connect/reconnect in case peer copied while offline.
                    pushCallback?.invoke()
                    nowMs()
                } catch (c: CancellationException) {
                    ws.close("cancelled")
                    throw c
                } catch (_: Exception) {
                    ws.close("connect failed")
                    reportConnection(false)
                    withTimeoutOrNull(backoffMs) { wsReconnectWake.receive() }
                    backoffMs = (backoffMs * 2L).coerceAtMost(WS_RECONNECT_MAX_MS)
                    continue
                }

                // Wait until the WebSocket closes or the supervisor is cancelled.
                try {
                    disconnected.receive()
                } finally {
                    val wasActive = mutex.withLock {
                        val same = activeWs === ws
                        if (same) activeWs = null
                        same
                    }
                    ws.close("disconnected")
                    if (wasActive) reportConnection(false)
                }
                if (nowMs() - connectedAt >= WS_STABLE_RESET_MS) {
                    backoffMs = WS_RECONNECT_INITIAL_MS
                }
                withTimeoutOrNull(backoffMs) { wsReconnectWake.receive() }
                backoffMs = (backoffMs * 2L).coerceAtMost(WS_RECONNECT_MAX_MS)
            }
        }
    }

    fun stopPushStream() {
        pushCallback = null
        pushLoopJob?.cancel()
        pushLoopJob = null
        val ws = activeWs
        activeWs = null
        ws?.close("stopped")
        reportConnection(false)
    }

    /** Verifies live WS health when keyboard opens; nudges reconnect if disconnected and cooldown elapsed. */
    suspend fun checkPushAlive(): Boolean {
        val ws = activeWs
        if (ws != null && ws.isConnected) {
            if (ws.checkAliveIfIdle(WS_IDLE_HEARTBEAT_CHECK_MS)) return true
        }
        if (pushLoopJob?.isActive == true && nowMs() - lastWsAttemptMs >= WS_RECONNECT_INITIAL_MS) {
            wsReconnectWake.trySend(Unit)
        }
        return false
    }

    internal suspend fun handlePushEvent(event: WeTypeWsCodec.PushEvent) {
        when (event.event) {
            WeTypeWsCodec.PUSH_EVENT_CLIPBOARD -> {
                val clip = event.clipboard ?: return
                val staged = runCatching { ingestPushedClipboard(event.groupId, clip) }.getOrDefault(false)
                if (staged) pushCallback?.invoke()
            }
            WeTypeWsCodec.PUSH_EVENT_CLIPBOARD_VERSION -> {
                pushCallback?.invoke()
            }
            WeTypeWsCodec.PUSH_EVENT_BIND_CONFIRM,
            WeTypeWsCodec.PUSH_EVENT_BIND_SUCCESS,
            WeTypeWsCodec.PUSH_EVENT_UNBIND,
            WeTypeWsCodec.PUSH_EVENT_GROUP_CHANGED -> {
                runCatching { fetchGroup() }
            }
        }
    }

    private suspend fun ingestPushedClipboard(groupId: Long, msg: WeTypeWire.ClipboardMsg): Boolean {
        val pendingDownload = mutex.withLock {
            val s = state ?: store.load().also { state = it } ?: return false
            val own = s.uin
            val version = msg.version ?: 0L
            val fromUin = msg.fromUin ?: 0L
            val cursor = s.consumed[groupId] ?: 0L
            if (groupId <= 0L || version <= cursor || fromUin == 0L || fromUin == own) return false
            if (s.pending?.groupId == groupId && s.pending.version >= version) return false

            val payload = msg.binaryData ?: msg.data?.toByteArray(Charsets.UTF_8) ?: return false
            if (payload.isEmpty()) return false
            val sourceName = lastKnownGroup?.devices?.firstOrNull { it.uin == fromUin }?.name ?: "微信输入法"
            val traceId = msg.traceId?.takeIf { it.isNotEmpty() } ?: "ws-$version"

            when (msg.type) {
                WeTypeProtocol.TEXT_INLINE -> {
                    if (payload.size > WeTypeProtocol.MAX_TEXT_BYTES) return false
                    val text = decodeUtf8Strict(payload)
                    savePendingTextLocked(groupId, version, fromUin, sourceName, traceId, text)
                    return true
                }
                WeTypeProtocol.TEXT_COS -> {
                    val encryptedRef = runCatching { WeTypeProtocol.ImageReference.decode(payload) }.getOrNull()
                    if (encryptedRef != null) {
                        CosDownload.EncryptedText(groupId, version, fromUin, sourceName, traceId, encryptedRef)
                    } else {
                        val url = WeTypeProtocol.validateCosUrl(decodeUtf8Strict(payload))
                        CosDownload.Text(groupId, version, fromUin, sourceName, traceId, url)
                    }
                }
                WeTypeProtocol.IMAGE_INLINE -> {
                    if (payload.size > WeTypeProtocol.MAX_IMAGE_BYTES) return false
                    stageReceivedImageLocked(groupId, version, fromUin, sourceName, traceId, payload)
                    return true
                }
                WeTypeProtocol.IMAGE_COS -> {
                    val encryptedRef = runCatching { WeTypeProtocol.ImageReference.decode(payload) }.getOrNull()
                    if (encryptedRef != null) {
                        CosDownload.Image(groupId, version, fromUin, sourceName, traceId, encryptedRef)
                    } else {
                        val url = WeTypeProtocol.validateCosUrl(decodeUtf8Strict(payload))
                        CosDownload.PlainImage(groupId, version, fromUin, sourceName, traceId, url)
                    }
                }
                else -> {
                    advanceCursorLocked(groupId, version)
                    return false
                }
            }
        }
        return finishCosDownload(pendingDownload) != null
    }

    suspend fun ensureIdentity(deviceName: String): WeTypeIdentityState = mutex.withLock {
        val existing = state ?: store.load()
        if (existing != null) {
            state = existing
            return@withLock existing
        }
        val created = WeTypeIdentityState.createNew(deviceName)
        store.save(created)
        state = created
        created
    }

    suspend fun resetIdentity() = mutex.withLock {
        stopPushStream()
        clearHttpSessionLocked()
        clockOffsetMs = 0L
        taskCounter = 1L
        state = null
        lastKnownGroup = null
        store.clear()
        imageCache.clear()
        onGroupObserved(null)
    }

    suspend fun initialize(): WeTypeIdentityState = mutex.withLock {
        initializeLocked()
    }

    /** Pre-warms the ECDH session and HTTP/2 connection so the first keyboard popup pulls in 1 RTT. */
    suspend fun warmUp() = mutex.withLock {
        val current = state ?: store.load() ?: return@withLock
        if (current.uin <= 0L) return@withLock
        try {
            ensureSessionLocked()
        } catch (c: CancellationException) {
            throw c
        } catch (_: Exception) {
            // Best effort; the next operation will try again.
        }
    }

    suspend fun fetchGroup(refreshSession: Boolean = false): WeTypeGroup? = mutex.withLock {
        // Manual refresh is a way out even if the server rejected an old session with
        // an undocumented status. Never throw away the registered device to reconnect.
        if (refreshSession && activeWs?.isConnected != true) clearHttpSessionLocked()
        ensureSessionLocked()
        val wire = callGroupLocked(filter = 1)
        val group = wire?.let(::decodeGroup)
        onGroupObserved(group)
        group
    }

    suspend fun startJoin(rawCode: String): WeTypeJoinSession = mutex.withLock {
        val code = WeTypeProtocol.validatePairingCode(rawCode)
        ensureSessionLocked()
        val s = requireStateLocked()
        val req = WeTypeWire.BindRequest(
            uin = s.uin,
            platform = WeTypeProtocol.PLATFORM,
            code = code,
            device = WeTypeWire.Device(name = s.deviceName, platform = WeTypeProtocol.PLATFORM),
        )
        val resp = WeTypeWire.BindResponse.decode(apiLocked(WeTypeProtocol.CMD_JOIN, req.encode(), retryOnAuthError = false))
        checkBusiness(WeTypeProtocol.CMD_JOIN, resp.status)
        val bindId = resp.bindId?.takeIf { it.isNotEmpty() }
            ?: throw WeTypeError.Invalid("服务端未返回配对事务编号")
        val peer = resp.device ?: throw WeTypeError.Invalid("服务端未返回对端设备信息")
        val peerName = peer.name?.takeIf { it.isNotEmpty() } ?: "微信输入法设备"
        val peerPlatform = peer.platform ?: 0
        WeTypeJoinSession(bindId, peerName, peerPlatform)
    }

    suspend fun pollJoin(join: WeTypeJoinSession): WeTypeJoinPollResult = mutex.withLock {
        ensureSessionLocked()
        val s = requireStateLocked()
        val req = WeTypeWire.FetchBindRequest(
            uin = s.uin,
            platform = WeTypeProtocol.PLATFORM,
            bindId = join.bindId,
        )
        val resp = WeTypeWire.FetchBindResponse.decode(apiLocked(WeTypeProtocol.CMD_FETCH_BIND, req.encode(), retryOnAuthError = true))
        checkBusiness(WeTypeProtocol.CMD_FETCH_BIND, resp.status)
        when (resp.state) {
            0 -> WeTypeJoinPollResult.Pending
            1 -> {
                val wireGroup = callGroupLocked(filter = 1) ?: throw WeTypeError.NotPaired()
                val group = decodeGroup(wireGroup)
                if (group.devices.none { it.uin == s.uin }) {
                    throw WeTypeError.Invalid("配对完成但成员列表缺少本机")
                }
                onGroupObserved(group)
                WeTypeJoinPollResult.Paired(group, join.peerName)
            }
            2 -> WeTypeJoinPollResult.Cancelled
            else -> throw WeTypeError.Invalid("未知的配对状态（${resp.state}）")
        }
    }

    suspend fun requestPairingCode(): WeTypeIssueSession = mutex.withLock {
        ensureSessionLocked()
        val s = requireStateLocked()
        val req = WeTypeWire.CodeRequest(
            uin = s.uin,
            platform = WeTypeProtocol.PLATFORM,
            device = WeTypeWire.Device(name = s.deviceName, platform = WeTypeProtocol.PLATFORM),
        )
        val resp = WeTypeWire.CodeResponse.decode(apiLocked(WeTypeProtocol.CMD_REQUEST_CODE, req.encode(), retryOnAuthError = false))
        checkBusiness(WeTypeProtocol.CMD_REQUEST_CODE, resp.status)
        val code = WeTypeProtocol.validatePairingCode(resp.code ?: throw WeTypeError.Invalid("服务端未返回配对码"))
        WeTypeIssueSession(code)
    }

    suspend fun pollIssuedCode(issue: WeTypeIssueSession): WeTypeIssuePollResult = mutex.withLock {
        ensureSessionLocked()
        val s = requireStateLocked()
        val req = WeTypeWire.PollCodeRequest(
            uin = s.uin,
            platform = WeTypeProtocol.PLATFORM,
            code = issue.code,
        )
        val resp = WeTypeWire.PollCodeResponse.decode(apiLocked(WeTypeProtocol.CMD_POLL_CODE, req.encode(), retryOnAuthError = true))
        when (resp.state) {
            0 -> WeTypeIssuePollResult.AwaitingPeer
            1 -> {
                val bindId = resp.bindId?.takeIf { it.isNotEmpty() }
                    ?: throw WeTypeError.Invalid("缺少待确认的配对编号")
                val peer = resp.device ?: throw WeTypeError.Invalid("缺少请求加入的设备信息")
                val peerName = peer.name?.takeIf { it.isNotEmpty() } ?: "微信输入法设备"
                WeTypeIssuePollResult.ConfirmationRequired(bindId, peerName, peer.platform ?: 0)
            }
            2 -> WeTypeIssuePollResult.CodeUnavailable
            else -> throw WeTypeError.Invalid("未知的配对码状态（${resp.state}）")
        }
    }

    suspend fun confirmIssuedPairing(bindId: String): WeTypeGroup = mutex.withLock {
        ensureSessionLocked()
        val s = requireStateLocked()
        val req = WeTypeWire.FetchBindRequest(
            uin = s.uin,
            platform = WeTypeProtocol.PLATFORM,
            bindId = bindId,
        )
        val resp = WeTypeWire.ConfirmBindResponse.decode(apiLocked(WeTypeProtocol.CMD_CONFIRM_BIND, req.encode(), retryOnAuthError = false))
        checkBusiness(WeTypeProtocol.CMD_CONFIRM_BIND, resp.status)
        val wireGroup = callGroupLocked(filter = 1) ?: throw WeTypeError.NotPaired()
        val group = decodeGroup(wireGroup)
        if (resp.groupId != null && resp.groupId != group.id) {
            throw WeTypeError.Invalid("确认返回的设备组编号不一致")
        }
        if (group.devices.none { it.uin == s.uin }) {
            throw WeTypeError.Invalid("成员列表缺少本机")
        }
        onGroupObserved(group)
        group
    }

    suspend fun cancelPairing(code: String? = null, bindId: String? = null) = mutex.withLock {
        if (code == null && bindId == null) return@withLock
        val s = state ?: return@withLock
        if (s.uin == 0L || (sessionKey == null && activeWs?.isConnected != true)) return@withLock
        val req = WeTypeWire.ReleaseBindRequest(
            uin = s.uin,
            platform = WeTypeProtocol.PLATFORM,
            code = code,
            bindId = bindId,
        )
        runCatching { apiLocked(WeTypeProtocol.CMD_RELEASE_BIND, req.encode(), retryOnAuthError = false) }
    }

    suspend fun sendText(text: String): WeTypeSendReceipt {
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.isEmpty() || bytes.size > WeTypeProtocol.MAX_TEXT_BYTES) {
            throw WeTypeError.Invalid("文本长度需在 1 B 到 1 MiB 之间")
        }
        val groupId = mutex.withLock {
            ensureSessionLocked()
            pairedGroupIdLocked()
        }
        return if (bytes.size <= WeTypeProtocol.DEFAULT_TEXT_INLINE_BYTES) {
            publishMessage(groupId, WeTypeProtocol.TEXT_INLINE, bytes)
        } else {
            val downloadUrl = uploadCosObject(groupId, bytes)
            publishMessage(groupId, WeTypeProtocol.TEXT_COS, downloadUrl.toByteArray(Charsets.UTF_8))
        }
    }

    suspend fun sendImage(bytes: ByteArray): WeTypeSendReceipt {
        if (bytes.isEmpty() || bytes.size > WeTypeProtocol.MAX_IMAGE_BYTES) {
            throw WeTypeError.Invalid("图片大小需在 1 B 到 16 MiB 之间")
        }
        val groupId = mutex.withLock {
            ensureSessionLocked()
            pairedGroupIdLocked()
        }
        val key = WeTypeProtocol.ImageKey.generate()
        return try {
            val encrypted = key.apply(bytes)
            val downloadUrl = uploadCosObject(groupId, encrypted)
            val reference = WeTypeProtocol.ImageReference.create(bytes, downloadUrl, key)
            publishMessage(groupId, WeTypeProtocol.IMAGE_COS, reference.encode())
        } finally {
            key.wipe()
        }
    }

    /** Text-only poll helper kept for callers/tests that only handle text. */
    suspend fun pollClipboardText(): ClipboardProfile? {
        return when (val item = pollClipboardItem()) {
            is SyncedClipboardItem.Text -> item.profile
            is SyncedClipboardItem.Image -> {
                acknowledge(item.image.sha256)
                null
            }
            null -> null
        }
    }

    suspend fun pollClipboardItem(): SyncedClipboardItem? {
        val pendingDownload = mutex.withLock {
            ensureSessionLocked()
            val s = requireStateLocked()
            s.pending?.let { pending ->
                if (!pending.isImage) {
                    return SyncedClipboardItem.Text(ClipboardProfile.fromText(pending.text, pending.sourceName))
                }
                val cacheKey = pending.imageCacheKey
                val cached = cacheKey?.let { imageCache.read(it, WeTypeProtocol.MAX_IMAGE_BYTES) }
                if (cached != null && cached.size == pending.imageSize && WeTypeProtocol.sha256Hex(cached) == pending.hash) {
                    return SyncedClipboardItem.Image(
                        SyncedImage(
                            bytes = cached,
                            mimeType = pending.imageMime ?: WeTypeProtocol.detectImageMime(cached) ?: "image/png",
                            sha256 = pending.hash,
                            source = pending.sourceName,
                        )
                    )
                }
                // OS evicted temp cache file before acknowledgement: drop stale pending so we re-fetch cleanly.
                val cleared = s.copy(pending = null)
                store.save(cleared)
                state = cleared
            }
            val wireGroup = callGroupLocked(filter = 3)
            if (wireGroup == null) {
                onGroupObserved(null)
                return null
            }
            val group = decodeGroup(wireGroup)
            lastKnownGroup = group
            onGroupObserved(group)
            val own = s.uin
            if (group.devices.none { it.uin == own }) {
                throw WeTypeError.Invalid("剪贴板同步组缺少本机成员")
            }
            val msg = wireGroup.clipboard ?: return null
            val version = msg.version ?: 0L
            val fromUin = msg.fromUin ?: 0L
            val expireAt = msg.expireAt ?: 0L
            val cursor = s.consumed[group.id] ?: 0L
            val serverNow = serverTimestampLocked()
            if (version <= cursor || fromUin == 0L || fromUin == own || (expireAt > 0L && isExpired(expireAt, serverNow))) {
                return null
            }
            val source = group.devices.firstOrNull { it.uin == fromUin }
                ?: throw WeTypeError.Invalid("消息发送方不在当前配对组中")
            val traceId = msg.traceId?.takeIf { it.isNotEmpty() } ?: "poll-$version"
            val payload = msg.binaryData ?: msg.data?.toByteArray(Charsets.UTF_8)
                ?: throw WeTypeError.Invalid("剪贴板消息缺少内容载荷")

            when (msg.type) {
                WeTypeProtocol.TEXT_INLINE -> {
                    if (payload.size > WeTypeProtocol.MAX_TEXT_BYTES) {
                        throw WeTypeError.Invalid("收到的文本超出大小限制")
                    }
                    val text = decodeUtf8Strict(payload)
                    savePendingTextLocked(group.id, version, fromUin, source.name, traceId, text)
                    return SyncedClipboardItem.Text(ClipboardProfile.fromText(text, source.name))
                }
                WeTypeProtocol.TEXT_COS -> {
                    val encryptedRef = runCatching { WeTypeProtocol.ImageReference.decode(payload) }.getOrNull()
                    if (encryptedRef != null) {
                        CosDownload.EncryptedText(group.id, version, fromUin, source.name, traceId, encryptedRef)
                    } else {
                        val url = WeTypeProtocol.validateCosUrl(decodeUtf8Strict(payload))
                        CosDownload.Text(group.id, version, fromUin, source.name, traceId, url)
                    }
                }
                WeTypeProtocol.IMAGE_INLINE -> {
                    if (payload.size > WeTypeProtocol.MAX_IMAGE_BYTES) {
                        throw WeTypeError.Invalid("收到的图片超出大小限制")
                    }
                    return SyncedClipboardItem.Image(
                        stageReceivedImageLocked(group.id, version, fromUin, source.name, traceId, payload)
                    )
                }
                WeTypeProtocol.IMAGE_COS -> {
                    val encryptedRef = runCatching { WeTypeProtocol.ImageReference.decode(payload) }.getOrNull()
                    if (encryptedRef != null) {
                        CosDownload.Image(group.id, version, fromUin, source.name, traceId, encryptedRef)
                    } else {
                        val url = WeTypeProtocol.validateCosUrl(decodeUtf8Strict(payload))
                        CosDownload.PlainImage(group.id, version, fromUin, source.name, traceId, url)
                    }
                }
                else -> {
                    advanceCursorLocked(group.id, version)
                    return null
                }
            }
        }

        return finishCosDownload(pendingDownload)
    }

    private suspend fun finishCosDownload(pendingDownload: CosDownload): SyncedClipboardItem? {
        return when (pendingDownload) {
            is CosDownload.Text -> {
                val raw = transport.getCos(pendingDownload.url, WeTypeProtocol.MAX_TEXT_BYTES)
                val text = decodeUtf8Strict(raw)
                mutex.withLock {
                    savePendingTextLocked(
                        pendingDownload.groupId, pendingDownload.version, pendingDownload.fromUin,
                        pendingDownload.sourceName, pendingDownload.traceId, text,
                    )
                    SyncedClipboardItem.Text(ClipboardProfile.fromText(text, pendingDownload.sourceName))
                }
            }
            is CosDownload.EncryptedText -> {
                val raw = try {
                    val cipher = transport.getCos(pendingDownload.ref.url, WeTypeProtocol.MAX_TEXT_BYTES)
                    pendingDownload.ref.decrypt(cipher)
                } finally {
                    pendingDownload.ref.wipe()
                }
                val text = decodeUtf8Strict(raw)
                mutex.withLock {
                    savePendingTextLocked(
                        pendingDownload.groupId, pendingDownload.version, pendingDownload.fromUin,
                        pendingDownload.sourceName, pendingDownload.traceId, text,
                    )
                    SyncedClipboardItem.Text(ClipboardProfile.fromText(text, pendingDownload.sourceName))
                }
            }
            is CosDownload.Image -> {
                val plain = try {
                    val cipher = transport.getCos(pendingDownload.ref.url, WeTypeProtocol.MAX_IMAGE_BYTES)
                    pendingDownload.ref.decrypt(cipher)
                } finally {
                    pendingDownload.ref.wipe()
                }
                mutex.withLock {
                    SyncedClipboardItem.Image(
                        stageReceivedImageLocked(
                            pendingDownload.groupId, pendingDownload.version, pendingDownload.fromUin,
                            pendingDownload.sourceName, pendingDownload.traceId, plain,
                        )
                    )
                }
            }
            is CosDownload.PlainImage -> {
                val plain = transport.getCos(pendingDownload.url, WeTypeProtocol.MAX_IMAGE_BYTES)
                mutex.withLock {
                    SyncedClipboardItem.Image(
                        stageReceivedImageLocked(
                            pendingDownload.groupId, pendingDownload.version, pendingDownload.fromUin,
                            pendingDownload.sourceName, pendingDownload.traceId, plain,
                        )
                    )
                }
            }
        }
    }

    private fun stageReceivedImageLocked(
        groupId: Long,
        version: Long,
        fromUin: Long,
        sourceName: String,
        traceId: String,
        plain: ByteArray,
    ): SyncedImage {
        val sha256 = WeTypeProtocol.sha256Hex(plain)
        val mime = WeTypeProtocol.detectImageMime(plain) ?: "image/png"
        val cacheKey = "$groupId-$version-$sha256.img"
        imageCache.write(cacheKey, plain)
        savePendingImageLocked(groupId, version, fromUin, sourceName, traceId, cacheKey, mime, plain.size, sha256)
        return SyncedImage(bytes = plain, mimeType = mime, sha256 = sha256, source = sourceName)
    }

    suspend fun acknowledge(hash: String) = mutex.withLock {
        val s = state ?: return@withLock
        val pending = s.pending ?: return@withLock
        if (pending.hash != hash) return@withLock
        val updatedConsumed = s.consumed.toMutableMap().apply {
            val prev = this[pending.groupId] ?: 0L
            if (pending.version > prev) this[pending.groupId] = pending.version
        }
        val updated = s.copy(consumed = updatedConsumed, pending = null)
        store.save(updated)
        state = updated
        pending.imageCacheKey?.let { imageCache.delete(it) }
    }

    private sealed interface CosDownload {
        val groupId: Long
        val version: Long
        val fromUin: Long
        val sourceName: String
        val traceId: String

        data class Text(
            override val groupId: Long,
            override val version: Long,
            override val fromUin: Long,
            override val sourceName: String,
            override val traceId: String,
            val url: String,
        ) : CosDownload

        data class EncryptedText(
            override val groupId: Long,
            override val version: Long,
            override val fromUin: Long,
            override val sourceName: String,
            override val traceId: String,
            val ref: WeTypeProtocol.ImageReference,
        ) : CosDownload

        data class Image(
            override val groupId: Long,
            override val version: Long,
            override val fromUin: Long,
            override val sourceName: String,
            override val traceId: String,
            val ref: WeTypeProtocol.ImageReference,
        ) : CosDownload

        data class PlainImage(
            override val groupId: Long,
            override val version: Long,
            override val fromUin: Long,
            override val sourceName: String,
            override val traceId: String,
            val url: String,
        ) : CosDownload
    }

    private fun savePendingTextLocked(
        groupId: Long,
        version: Long,
        fromUin: Long,
        sourceName: String,
        traceId: String,
        text: String,
    ) {
        val s = requireStateLocked()
        val profile = ClipboardProfile.fromText(text, sourceName)
        val pending = PendingWeTypeClipboard(
            groupId = groupId,
            version = version,
            fromUin = fromUin,
            sourceName = sourceName,
            traceId = traceId,
            text = text,
            hash = profile.hash,
            isImage = false,
        )
        val updated = s.copy(pending = pending)
        store.save(updated)
        state = updated
    }

    private fun savePendingImageLocked(
        groupId: Long,
        version: Long,
        fromUin: Long,
        sourceName: String,
        traceId: String,
        cacheKey: String,
        mime: String,
        size: Int,
        sha256: String,
    ) {
        val s = requireStateLocked()
        val pending = PendingWeTypeClipboard(
            groupId = groupId,
            version = version,
            fromUin = fromUin,
            sourceName = sourceName,
            traceId = traceId,
            text = "",
            hash = sha256,
            isImage = true,
            imageCacheKey = cacheKey,
            imageMime = mime,
            imageSize = size,
        )
        val updated = s.copy(pending = pending)
        store.save(updated)
        state = updated
    }

    private fun advanceCursorLocked(groupId: Long, version: Long) {
        val s = requireStateLocked()
        val prev = s.consumed[groupId] ?: 0L
        if (version <= prev) return
        val updatedConsumed = s.consumed.toMutableMap().apply { this[groupId] = version }
        val updated = s.copy(consumed = updatedConsumed)
        store.save(updated)
        state = updated
    }

    private suspend fun uploadCosObject(groupId: Long, bytes: ByteArray): String {
        val credentials = mutex.withLock {
            ensureSessionLocked()
            val ext = JSONObject().put("log_fully_custom_path", serverTimestampLocked().toString()).toString()
            val req = WeTypeWire.CosRequest(uploadBiz = 6, ext = ext, method = 3)
            WeTypeWire.CosResponse.decode(apiLocked(WeTypeProtocol.CMD_COS_CREDENTIALS, req.encode(), retryOnAuthError = true))
        }
        val limitKib = credentials.sizeLimitKib?.takeIf { it > 0L }
            ?: throw WeTypeError.Invalid("服务端未返回 COS 上传大小限制")
        if (limitKib > Long.MAX_VALUE / 1024L || bytes.size.toLong() > limitKib * 1024L) {
            throw WeTypeError.Invalid("内容超出服务端 COS 上传限制")
        }
        val uploadUrl = WeTypeProtocol.validateCosUrl(
            credentials.uploadUrl ?: throw WeTypeError.Invalid("服务端未返回 COS 上传地址")
        )
        val downloadUrl = WeTypeProtocol.validateCosUrl(
            credentials.downloadUrl ?: throw WeTypeError.Invalid("服务端未返回 COS 下载地址")
        )
        val code = transport.putCos(uploadUrl, bytes)
        if (code != 200 && code != 201 && code != 204) throw WeTypeError.CosHttp(code)
        val currentGroup = mutex.withLock {
            ensureSessionLocked()
            pairedGroupIdLocked()
        }
        if (currentGroup != groupId) throw WeTypeError.Invalid("上传期间配对组已变化")
        return downloadUrl
    }

    private suspend fun publishMessage(groupId: Long, kind: Int, payload: ByteArray): WeTypeSendReceipt = mutex.withLock {
        ensureSessionLocked()
        val s = requireStateLocked()
        val currentGroup = pairedGroupIdLocked()
        if (currentGroup != groupId) throw WeTypeError.Invalid("发送前配对组已变化")
        val traceId = UUID.randomUUID().toString().replace("-", "")
        val req = WeTypeWire.SendClipboardRequest(
            uin = s.uin,
            platform = WeTypeProtocol.PLATFORM,
            msg = WeTypeWire.ClipboardMsg(
                type = kind,
                binaryData = payload,
                traceId = traceId,
            ),
            groupId = groupId,
        )
        val resp = try {
            val raw = apiLocked(WeTypeProtocol.CMD_SEND_CLIPBOARD, req.encode(), retryOnAuthError = false)
            WeTypeWire.SendClipboardResponse.decode(raw)
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            throw WeTypeError.OutcomeUnknown(e as? WeTypeError.Http)
        }
        if (resp.status == null) throw WeTypeError.OutcomeUnknown()
        checkBusiness(WeTypeProtocol.CMD_SEND_CLIPBOARD, resp.status)
        val version = resp.version?.takeIf { it > 0L } ?: throw WeTypeError.OutcomeUnknown()
        WeTypeSendReceipt(groupId, version, traceId)
    }

    private suspend fun pairedGroupIdLocked(): Long {
        val wireGroup = callGroupLocked(filter = 1) ?: run {
            onGroupObserved(null)
            throw WeTypeError.NotPaired()
        }
        val group = decodeGroup(wireGroup)
        onGroupObserved(group)
        val own = requireStateLocked().uin
        val hasSelf = group.devices.any { it.uin == own }
        val hasOther = group.devices.any { it.uin != own }
        if (!hasSelf || !hasOther) throw WeTypeError.NotPaired()
        return group.id
    }

    private fun clearHttpSessionLocked() {
        sessionKey?.wipe()
        sessionKey = null
        keyExpiryMs = Long.MAX_VALUE
    }

    private fun disconnectLocked(ws: WeTypeWebSocketSession) {
        ws.close("renew session")
        if (activeWs === ws) {
            activeWs = null
            reportConnection(false)
        }
    }

    private suspend fun ensureSessionLocked() {
        activeWs?.let { ws ->
            if (ws.isConnected && !ws.expired) return
            disconnectLocked(ws)
        }
        if (sessionKey == null || serverTimestampLocked() >= keyExpiryMs || (state?.uin ?: 0L) == 0L) {
            initializeLocked()
        }
    }

    private suspend fun initializeLocked(useCachedServerKey: Boolean = true): WeTypeIdentityState {
        clearHttpSessionLocked()
        val current = state ?: store.load() ?: throw WeTypeError.NotConfigured()
        state = current
        val identity = WeTypeProtocol.IdentityKey(current.privateKeyHex)

        val started = nowMs()
        val tsRaw = requestLocked(WeTypeProtocol.Endpoint.Timestamp, ByteArray(0), null, 0L, "")
        val serverMs = WeTypeWire.Timestamp.decode(tsRaw).milliseconds?.takeIf { it > 0L }
            ?: throw WeTypeError.Invalid("服务端未返回有效时间戳")
        val finished = nowMs()
        clockOffsetMs = serverMs - (started + finished) / 2L

        val ecdhReq = WeTypeWire.EcdhRequest(
            publicKey = identity.publicHex(),
            previousServerKey = if (useCachedServerKey) current.serverKey else "",
            needUin = current.uin == 0L,
            deviceCode = current.deviceCode,
            uin = if (current.uin != 0L) current.uin else null,
            uinToken = if (current.uin == 0L) "" else null,
            deviceToken = "",
            deviceInfo = WeTypeProtocol.deviceInfo(current.deviceName),
            deviceName = current.deviceName,
        )
        val bootstrap = WeTypeProtocol.ControlKey.bootstrap()
        val ecdhRaw = try {
            requestLocked(WeTypeProtocol.Endpoint.Ecdh, ecdhReq.encode(), bootstrap, 2147483646L, "")
        } finally {
            bootstrap.wipe()
        }
        val ecdhResp = WeTypeWire.EcdhResponse.decode(ecdhRaw)
        checkBusiness(0, ecdhResp.status)
        val serverKey = ecdhResp.publicKey?.takeIf { it.isNotEmpty() }
            ?: throw WeTypeError.Invalid("服务端未返回公钥")
        val agreed = identity.agree(serverKey)

        var uin = current.uin
        try {
            if (uin == 0L) {
                val regToken = ecdhResp.genUinToken?.takeIf { it.isNotEmpty() }
                    ?: throw WeTypeError.Invalid("服务端未返回注册令牌")
                val uinReq = WeTypeWire.UinRequest(
                    deviceCode = current.deviceCode,
                    serverKey = serverKey,
                    uin = null,
                    uuid = current.uuid,
                    deviceToken = "",
                )
                val uinRaw = requestLocked(WeTypeProtocol.Endpoint.Register, uinReq.encode(), agreed, 2147483645L, regToken)
                val uinResp = WeTypeWire.UinResponse.decode(uinRaw)
                checkBusiness(0, uinResp.status)
                uin = uinResp.uin?.takeIf { it > 0L } ?: throw WeTypeError.Invalid("服务端未返回设备 UIN")
            }
            val updated = current.copy(uin = uin, serverKey = serverKey)
            store.save(updated)
            state = updated
            keyExpiryMs = WeTypeProtocol.sessionExpiryMs(ecdhResp.keyExpiry)
            sessionKey = agreed
            return updated
        } catch (e: Exception) {
            if (sessionKey !== agreed) agreed.wipe()
            throw e
        }
    }

    private suspend fun callGroupLocked(filter: Int): WeTypeWire.Group? {
        val s = requireStateLocked()
        val req = WeTypeWire.GroupRequest(
            uin = s.uin,
            platform = WeTypeProtocol.PLATFORM,
            filter = filter,
            clipboardVersion = if ((filter and 2) != 0) 0L else null,
        )
        val resp = WeTypeWire.GroupResponse.decode(apiLocked(WeTypeProtocol.CMD_GROUP, req.encode(), retryOnAuthError = true))
        if (resp.status == WeTypeProtocol.STATUS_NOT_IN_GROUP && resp.group == null) return null
        checkBusiness(WeTypeProtocol.CMD_GROUP, resp.status)
        return resp.group ?: throw WeTypeError.Invalid("服务端未返回设备组信息")
    }

    private suspend fun apiLocked(command: Int, payload: ByteArray, retryOnAuthError: Boolean): ByteArray {
        val ws = activeWs
        if (ws != null && ws.isConnected && !ws.expired) {
            try {
                return ws.api(WeTypeWsCodec.CMD_SYNC, command, payload)
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                // A dropped receipt doesn't prove a write failed. Only replay safe reads.
                if (e is WeTypeError.Http && e.status == 429) throw e
                disconnectLocked(ws)
                if (!retryOnAuthError) throw e
            }
        }
        // The socket can close between the caller's session check and the actual RPC.
        ensureSessionLocked()
        try {
            return httpApiLocked(command, payload)
        } catch (e: Exception) {
            if (!retryOnAuthError || !shouldReinitSession(command, e)) throw e
            // A 400 is not proof of lost pairing. For the read-only group query, try
            // once without the previous key hint (older builds may have stored a WS key).
            initializeLocked(useCachedServerKey = !(e is WeTypeError.Http && e.status == 400))
            return httpApiLocked(command, payload, afterSessionRefresh = true)
        }
    }

    private suspend fun httpApiLocked(command: Int, payload: ByteArray, afterSessionRefresh: Boolean = false): ByteArray {
        val key = sessionKey ?: throw WeTypeError.Invalid("会话尚未初始化")
        val s = requireStateLocked()
        val envelope = WeTypeProtocol.envelope(
            uin = s.uin,
            command = command,
            deviceInfo = WeTypeProtocol.deviceInfo(s.deviceName),
            timestampMs = serverTimestampLocked(),
            body = payload,
        )
        val task = taskCounter++
        val plain = try {
            requestLocked(WeTypeProtocol.Endpoint.Api(command), envelope, key, task, "")
        } catch (e: Exception) {
            // Invalidate even on the last attempt or a command we must not replay.
            if (shouldReinitSession(command, e)) clearHttpSessionLocked()
            if (afterSessionRefresh && e is WeTypeError.Http) {
                throw WeTypeError.Http(e.status, e.stage, e.errorCode, afterSessionRefresh = true)
            }
            throw e
        }
        return WeTypeProtocol.businessBody(plain)
    }

    private suspend fun requestLocked(
        endpoint: WeTypeProtocol.Endpoint,
        plain: ByteArray,
        key: WeTypeProtocol.ControlKey?,
        task: Long,
        registrationToken: String,
    ): ByteArray {
        val s = requireStateLocked()
        val packet = WeTypeProtocol.encodePacket(
            endpoint = endpoint,
            plain = plain,
            key = key,
            context = WeTypeProtocol.RequestContext(
                timestampMs = serverTimestampLocked(),
                traceId = WeTypeProtocol.randomHex(8),
                task = task,
                uin = s.uin,
                registrationToken = registrationToken,
            ),
        )
        val reply = try {
            transport.postControl(host + endpoint.path, packet.headers, packet.body)
        } catch (c: CancellationException) {
            throw c
        } catch (e: WeTypeError) {
            throw e
        } catch (_: IOException) {
            throw WeTypeError.Invalid("无法连接到微信输入法服务")
        }
        if (reply.code !in 200..299) {
            val stage = when (endpoint) {
                WeTypeProtocol.Endpoint.Timestamp -> "校时"
                WeTypeProtocol.Endpoint.Ecdh -> "握手"
                WeTypeProtocol.Endpoint.Register -> "注册"
                is WeTypeProtocol.Endpoint.Api -> "API ${endpoint.command}"
            }
            throw WeTypeError.Http(reply.code, stage, reply.errorCode)
        }
        return WeTypeProtocol.decodePacket(reply.body, key, reply.compression, WeTypeProtocol.MAX_CONTROL_BYTES)
    }

    private fun shouldReinitSession(command: Int, error: Exception): Boolean = when (error) {
        is WeTypeError.Http -> error.status == 401 || error.status == 403 ||
            (command == WeTypeProtocol.CMD_GROUP && error.status == 400)
        is javax.crypto.BadPaddingException,
        is javax.crypto.IllegalBlockSizeException -> true
        else -> false
    }

    private fun requireStateLocked(): WeTypeIdentityState =
        state ?: throw WeTypeError.NotConfigured()

    private fun serverTimestampLocked(): Long = nowMs() + clockOffsetMs

    private fun checkBusiness(command: Int, status: Int?) {
        when (status) {
            0 -> Unit
            null -> throw WeTypeError.Invalid("服务端未返回业务状态码")
            else -> throw WeTypeError.Business(command, status)
        }
    }

    private fun decodeGroup(group: WeTypeWire.Group): WeTypeGroup {
        val id = group.groupId?.takeIf { it > 0L } ?: throw WeTypeError.Invalid("缺少设备组编号")
        val devices = group.devices.map { bound ->
            val uin = bound.uin?.takeIf { it > 0L } ?: throw WeTypeError.Invalid("缺少成员 UIN")
            val info = bound.device ?: throw WeTypeError.Invalid("缺少成员设备信息")
            WeTypeDevice(
                uin = uin,
                name = info.name ?: "未知设备",
                platform = info.platform ?: 0,
                supportsFileTransfer = info.supportFileTransfer ?: false,
            )
        }
        return WeTypeGroup(id, devices)
    }

    private fun isExpired(expireAtSeconds: Long, serverNowMs: Long): Boolean {
        if (expireAtSeconds <= 0L) return true
        if (serverNowMs <= 0L) return false
        return expireAtSeconds <= serverNowMs / 1000L
    }

    private fun decodeUtf8Strict(bytes: ByteArray): String {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            throw WeTypeError.Invalid("收到的剪贴板不是有效的 UTF-8 文本")
        }
    }

    companion object {
        private const val WS_RECONNECT_INITIAL_MS = 5_000L
        private const val WS_RECONNECT_MAX_MS = 300_000L
        private const val WS_STABLE_RESET_MS = 30_000L
        private const val WS_IDLE_WAIT_MS = 30_000L
        private const val WS_IDLE_HEARTBEAT_CHECK_MS = 15_000L
    }
}
