package com.kingzcheung.xime.clipboard.sync.wetype

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Minimal socket abstraction so WebSocket sessions can be tested deterministically on JVM. */
internal interface WeTypeWsSocket {
    fun sendBinary(bytes: ByteArray): Boolean
    fun close(code: Int = 1000, reason: String = "bye")
}

internal interface WeTypeWsSocketListener {
    fun onOpen(socket: WeTypeWsSocket)
    fun onBinaryMessage(bytes: ByteArray)
    fun onClosed(reason: String)
    fun onFailure(error: Throwable)
}

internal interface WeTypeWsFactory {
    fun open(url: String, subprotocol: String, listener: WeTypeWsSocketListener): WeTypeWsSocket
}

internal class OkHttpWeTypeWsFactory : WeTypeWsFactory {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .pingInterval(30, TimeUnit.SECONDS)
        .build()

    override fun open(url: String, subprotocol: String, listener: WeTypeWsSocketListener): WeTypeWsSocket {
        val request = Request.Builder()
            .url(url)
            .header("Sec-WebSocket-Protocol", subprotocol)
            .build()
        lateinit var wrapper: WeTypeWsSocket
        val ws = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                listener.onOpen(wrapper)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                listener.onBinaryMessage(bytes.toByteArray())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                listener.onClosed(reason.ifEmpty { "code=$code" })
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                listener.onFailure(t)
            }
        })
        wrapper = object : WeTypeWsSocket {
            override fun sendBinary(bytes: ByteArray): Boolean = ws.send(bytes.toByteString())
            override fun close(code: Int, reason: String) {
                ws.close(code, reason)
            }
        }
        return wrapper
    }
}

/**
 * Single live WebSocket session to WeType (`wss://wetype.weixin.qq.com/`, `wxws_pb`).
 *
 * Lifecycle: connect -> `/timestamp` -> `/oauth_pubkey_v2` (ECDH) -> `subscribe (8074/1)` ->
 * 25s heartbeat (`4814/1`). On close/error, the session is discarded and rebuilt by the caller.
 */
internal class WeTypeWebSocketSession(
    private val factory: WeTypeWsFactory,
    private val url: String = WeTypeWsCodec.WS_URL,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val onPush: (WeTypeWsCodec.PushEvent) -> Unit,
    private val onClosed: (String) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<WeTypeWsCodec.WsResponse>>()
    private val taskCounter = AtomicLong(1L)
    private val closed = AtomicBoolean(false)
    private val opened = CompletableDeferred<WeTypeWsSocket>()

    @Volatile
    private var socket: WeTypeWsSocket? = null

    @Volatile
    private var sessionKey: WeTypeProtocol.ControlKey? = null

    @Volatile
    var clockOffsetMs: Long = 0L
        private set

    @Volatile
    private var keyExpiryMs = Long.MAX_VALUE
    val expired: Boolean get() = serverTimestamp() >= keyExpiryMs

    @Volatile
    private var uin: Long = 0L

    @Volatile
    private var deviceName: String = ""

    @Volatile
    private var subscribed: Boolean = false

    @Volatile
    private var lastActivityMs: Long = 0L

    private var heartbeatJob: Job? = null

    val isConnected: Boolean
        get() = !closed.get() && subscribed && sessionKey != null

    /** Connects, runs `/timestamp` + ECDH handshake, and subscribes to server push (`8074/1`). Returns new `serverKey`. */
    suspend fun connectAndSubscribe(
        state: WeTypeIdentityState,
        timeoutMs: Long = 15_000L,
    ): String {
        require(state.uin > 0L) { "WebSocket requires a registered UIN" }
        uin = state.uin
        deviceName = state.deviceName
        val identity = WeTypeProtocol.IdentityKey(state.privateKeyHex)

        val ws = factory.open(url, WeTypeWsCodec.SUBPROTOCOL, object : WeTypeWsSocketListener {
            override fun onOpen(socket: WeTypeWsSocket) {
                lastActivityMs = nowMs()
                opened.complete(socket)
            }

            override fun onBinaryMessage(bytes: ByteArray) {
                lastActivityMs = nowMs()
                handleIncomingFrame(bytes)
            }

            override fun onClosed(reason: String) {
                markClosed(reason)
            }

            override fun onFailure(error: Throwable) {
                opened.completeExceptionally(error)
                markClosed(error.message ?: error.javaClass.simpleName)
            }
        })
        socket = ws

        try {
            // Our own deadline is a failed connection attempt. A caller cancelling the
            // coroutine must still propagate to the supervisor without reconnecting.
            withTimeoutOrNull(timeoutMs) { opened.await() }
                ?: throw WeTypeError.Invalid("WebSocket 连接超时")
            val bootstrap = WeTypeProtocol.ControlKey.bootstrap()
            try {
                // 1) /timestamp
                val started = nowMs()
                val tsResp = sendRpc(
                    path = "/timestamp",
                    task = WeTypeWsCodec.TASK_TIMESTAMP,
                    body = ByteArray(0),
                    signKind = WeTypeWsCodec.SignKind.API,
                    cmd = 0,
                    sub = 0,
                    key = bootstrap,
                    timeoutMs = timeoutMs,
                )
                if (tsResp.status != 200) throw WeTypeError.Http(tsResp.status, "WS 校时")
                if (tsResp.body.isEmpty()) throw WeTypeError.Invalid("WebSocket 服务端时间戳为空")
                val tsPlain = runCatching { bootstrap.open(tsResp.body) }.getOrDefault(tsResp.body)
                val serverMs = WeTypeWire.Timestamp.decode(tsPlain).milliseconds?.takeIf { it > 1_500_000_000_000L }
                    ?: throw WeTypeError.Invalid("WebSocket 服务端时间戳无效")
                clockOffsetMs = serverMs - (started + nowMs()) / 2L

                // 2) /oauth_pubkey_v2 (ECDH)
                val ecdhReq = WeTypeWire.EcdhRequest(
                    publicKey = identity.publicHex(),
                    previousServerKey = state.serverKey,
                    needUin = false,
                    deviceCode = state.deviceCode,
                    uin = state.uin,
                    uinToken = null,
                    deviceToken = "",
                    deviceInfo = WeTypeProtocol.deviceInfo(state.deviceName),
                    deviceName = state.deviceName,
                )
                val ecdhResp = sendRpc(
                    path = "/oauth_pubkey_v2",
                    task = WeTypeWsCodec.TASK_HANDSHAKE,
                    body = bootstrap.seal(ecdhReq.encode()),
                    signKind = WeTypeWsCodec.SignKind.DH,
                    cmd = 0,
                    sub = 0,
                    key = bootstrap,
                    timeoutMs = timeoutMs,
                )
                if (ecdhResp.status != 200) throw WeTypeError.Http(ecdhResp.status, "WS 握手")
                val ecdhDecoded = WeTypeWire.EcdhResponse.decode(bootstrap.open(ecdhResp.body))
                if (ecdhDecoded.status != 0) {
                    throw WeTypeError.Business(0, ecdhDecoded.status ?: -1)
                }
                val serverKey = ecdhDecoded.publicKey?.takeIf { it.isNotEmpty() }
                    ?: throw WeTypeError.Invalid("WebSocket 服务端公钥缺失")
                keyExpiryMs = WeTypeProtocol.sessionExpiryMs(ecdhDecoded.keyExpiry)
                sessionKey = identity.agree(serverKey)

                // 3) Subscribe to push events (cmd 8074, sub 1)
                api(WeTypeWsCodec.CMD_SYNC_START, WeTypeWsCodec.SUB_SUBSCRIBE, ByteArray(0), timeoutMs)
                subscribed = true
                lastActivityMs = nowMs()
                startHeartbeat()
                return serverKey
            } finally {
                bootstrap.wipe()
            }
        } catch (e: Exception) {
            close("setup failed")
            throw e
        }
    }

    suspend fun api(cmd: Int, sub: Int, payload: ByteArray, timeoutMs: Long = 20_000L): ByteArray {
        if (expired) throw WeTypeError.Invalid("WebSocket 会话已过期")
        val key = sessionKey ?: throw WeTypeError.Invalid("WebSocket 会话未建立")
        val envelope = WeTypeProtocol.envelope(
            uin = uin,
            command = sub,
            deviceInfo = WeTypeProtocol.deviceInfo(deviceName),
            timestampMs = serverTimestamp(),
            body = payload,
        )
        val task = taskCounter.getAndIncrement()
        val resp = sendRpc(
            path = "/api_v2",
            task = task,
            body = key.seal(envelope),
            signKind = WeTypeWsCodec.SignKind.API,
            cmd = cmd,
            sub = sub,
            key = key,
            timeoutMs = timeoutMs,
        )
        if (resp.status != 200) {
            val code = resp.headers.entries.firstOrNull { it.key.equals("Kb-ErrCode", ignoreCase = true) }
                ?.value?.toIntOrNull()
            throw WeTypeError.Http(resp.status, "WS $cmd/$sub", code)
        }
        if (resp.body.isEmpty()) return ByteArray(0)
        val compression = resp.headers["Kb-CompressionType"] ?: resp.headers["kb-compressiontype"]
        val plain = WeTypeProtocol.decodePacket(resp.body, key, compression, WeTypeProtocol.MAX_CONTROL_BYTES)
        return WeTypeProtocol.businessBody(plain)
    }

    suspend fun heartbeat(timeoutMs: Long = 8_000L) {
        api(WeTypeWsCodec.CMD_SYNC, WeTypeWsCodec.SUB_HEARTBEAT, ByteArray(0), timeoutMs)
    }

    /** Verifies liveness with a quick heartbeat if the socket has been quiet longer than [idleThresholdMs]. */
    suspend fun checkAliveIfIdle(idleThresholdMs: Long = 15_000L): Boolean {
        if (!isConnected) return false
        if (!expired && nowMs() - lastActivityMs in 0 until idleThresholdMs) return true
        return try {
            heartbeat(timeoutMs = 4_000L)
            true
        } catch (c: CancellationException) {
            throw c
        } catch (_: Exception) {
            close("idle heartbeat failed")
            false
        }
    }

    fun close(reason: String = "closed") {
        markClosed(reason)
        runCatching { socket?.close(1000, reason) }
    }

    private fun startHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (isActive && !closed.get()) {
                delay(HEARTBEAT_INTERVAL_MS)
                if (closed.get()) break
                try {
                    heartbeat(timeoutMs = 8_000L)
                } catch (c: CancellationException) {
                    throw c
                } catch (e: Exception) {
                    Log.w(TAG, "WeType WS heartbeat failed (${e.javaClass.simpleName})")
                    close("heartbeat failed")
                    break
                }
            }
        }
    }

    private suspend fun sendRpc(
        path: String,
        task: Long,
        body: ByteArray,
        signKind: WeTypeWsCodec.SignKind,
        cmd: Int,
        sub: Int,
        key: WeTypeProtocol.ControlKey,
        timeoutMs: Long,
    ): WeTypeWsCodec.WsResponse {
        if (closed.get()) throw WeTypeError.Invalid("WebSocket 连接已关闭")
        val ws = socket ?: throw WeTypeError.Invalid("WebSocket 未打开")
        val frame = WeTypeWsCodec.encodeRequestFrame(
            path = path,
            task = task,
            body = body,
            signKind = signKind,
            cmd = cmd,
            sub = sub,
            key = key,
            timestampMs = serverTimestamp(),
            traceId = WeTypeProtocol.randomHex(8),
            uin = uin,
            compression = 0,
        )
        val deferred = CompletableDeferred<WeTypeWsCodec.WsResponse>()
        pending[task] = deferred
        return try {
            if (closed.get() || !ws.sendBinary(frame)) throw WeTypeError.Invalid("WebSocket 发送失败")
            withTimeoutOrNull(timeoutMs) { deferred.await() }
                ?: throw WeTypeError.Invalid("WebSocket 请求超时（$path，$cmd/$sub）")
        } finally {
            pending.remove(task)
        }
    }

    private fun handleIncomingFrame(bytes: ByteArray) {
        val resp = runCatching { WeTypeWsCodec.decodeResponseFrame(bytes) }.getOrNull() ?: return
        if (resp.isNotify) {
            val key = sessionKey ?: return
            val event = runCatching { WeTypeWsCodec.decodePushEvent(resp, key) }.getOrNull() ?: return
            onPush(event)
            return
        }
        pending.remove(resp.taskId)?.complete(resp)
    }

    private fun markClosed(reason: String) {
        if (!closed.compareAndSet(false, true)) return
        subscribed = false
        heartbeatJob?.cancel()
        heartbeatJob = null
        val err = WeTypeError.Invalid("WebSocket 连接中断")
        opened.completeExceptionally(err)
        pending.entries.toList().forEach { (k, d) ->
            pending.remove(k)
            d.completeExceptionally(err)
        }
        sessionKey?.wipe()
        sessionKey = null
        scope.cancel()
        onClosed(reason)
    }

    private fun serverTimestamp(): Long = nowMs() + clockOffsetMs

    companion object {
        private const val TAG = "WeTypeWS"
        const val HEARTBEAT_INTERVAL_MS = 25_000L
    }
}
