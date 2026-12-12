package com.kingzcheung.xime.clipboard.sync.wetype

/**
 * WebSocket binary Protobuf framing for WeType (`wss://wetype.weixin.qq.com/`,
 * `Sec-WebSocket-Protocol: wxws_pb`), compatible with `viewv/minime` (MPL-2.0).
 */
internal object WeTypeWsCodec {
    const val WS_URL = "wss://wetype.weixin.qq.com/"
    const val SUBPROTOCOL = "wxws_pb"
    const val WS_HOST = "wetype.weixin.qq.com"

    const val CMD_SYNC = 4814
    const val CMD_SYNC_START = 8074
    const val SUB_HEARTBEAT = 1
    const val SUB_SUBSCRIBE = 1

    const val TASK_TIMESTAMP = 0L
    const val TASK_HANDSHAKE = 0x7FFF_FFFEL
    const val TASK_GEN_UIN = 0x7FFF_FFFDL

    const val PUSH_EVENT_BIND_CONFIRM = 1
    const val PUSH_EVENT_BIND_SUCCESS = 2
    const val PUSH_EVENT_CLIPBOARD = 4
    const val PUSH_EVENT_UNBIND = 6
    const val PUSH_EVENT_CLIPBOARD_VERSION = 7
    const val PUSH_EVENT_GROUP_CHANGED = 10

    enum class SignKind { DH, UIN, API }

    data class WsResponse(
        val taskId: Long,
        val isNotify: Boolean,
        val status: Int,
        val headers: Map<String, String>,
        val body: ByteArray,
    )

    data class PushEvent(
        val event: Int,
        val groupId: Long,
        val clipboard: WeTypeWire.ClipboardMsg? = null,
    )

    fun encodeRequestFrame(
        path: String,
        task: Long,
        body: ByteArray,
        signKind: SignKind,
        cmd: Int,
        sub: Int,
        key: WeTypeProtocol.ControlKey,
        timestampMs: Long,
        traceId: String,
        uin: Long,
        registrationToken: String = "",
        compression: Int = 0,
    ): ByteArray {
        val osType = "1"
        val appVer = WeTypeProtocol.VERSION
        val sysVer = "34"
        val pkgType = "2"
        val scene = "1"
        val ts = timestampMs.toString()
        val md5 = WeTypeProtocol.md5Hex(body).uppercase()
        val taskStr = task.toString()
        val uinStr = uin.toString()

        val signParts = when (signKind) {
            SignKind.DH -> listOf(osType, appVer, scene, ts, md5, traceId, taskStr)
            SignKind.UIN -> listOf(osType, appVer, scene, ts, md5, registrationToken, traceId, taskStr)
            SignKind.API -> listOf(osType, appVer, scene, cmd.toString(), sub.toString(), ts, md5, uinStr, traceId, taskStr)
        }
        val sign = WeTypeProtocol.sha256Hex(
            (signParts.joinToString("") + WeTypeProtocol.SIGN_SALT).toByteArray(Charsets.UTF_8)
        ).uppercase()

        val headers = mutableListOf<Pair<String, String>>()
        headers += "Kb-Uin" to if (signKind == SignKind.UIN) "0" else uinStr
        if (signKind == SignKind.UIN && registrationToken.isNotEmpty()) {
            headers += "Kb-GenUinToken" to registrationToken
        }
        if (signKind == SignKind.API) {
            headers += "Kb-SharedKeySuffix" to key.suffix
            headers += "Kb-CmdId" to cmd.toString()
            headers += "Kb-SubCmdId" to sub.toString()
        }
        headers += listOf(
            "Kb-DeviceCodeRestrictionV2" to "1",
            "Kb-OsType" to osType,
            "Kb-Version" to appVer,
            "Kb-SystemVersion" to sysVer,
            "Kb-PackageType" to pkgType,
            "Use_DebugNet" to "0",
            "Kb-TimeStamp" to ts,
            "Kb-BodyMd5" to md5,
            "Kb-TraceId" to traceId,
            "Kb-TaskId" to taskStr,
            "Kb-Scene" to scene,
            "Kb-Sign" to sign,
            "Content-Length" to body.size.toString(),
            "Kb-CompressionType" to compression.toString(),
            "Content-Type" to "application/octet-stream",
            "HOST" to WS_HOST,
        )

        val inner = ProtoWriter().apply {
            writeStringField(1, "POST")
            writeStringField(3, path)
            writeStringField(4, "")
            headers.forEach { (k, v) ->
                val item = ProtoWriter().apply {
                    writeStringField(1, k)
                    writeStringField(2, v)
                }.toByteArray()
                writeBytesField(5, item)
            }
            writeBytesField(6, body)
        }.toByteArray()

        return ProtoWriter().apply {
            writeVarintField(1, 0L)
            writeVarintField(2, 0L)
            writeVarintField(3, task)
            writeVarintField(4, 0L)
            writeBytesField(5, inner)
        }.toByteArray()
    }

    fun decodeResponseFrame(frame: ByteArray): WsResponse {
        var taskId = 0L
        var tagBytes: ByteArray? = null
        var innerBytes: ByteArray? = null
        ProtoReader(frame).forEachField { f, w ->
            when {
                f == 2 && w == 0 -> taskId = readVarint64()
                f == 3 && w == 2 -> tagBytes = readBytes()
                f == 4 && w == 2 -> innerBytes = readBytes()
            }
        }
        val isNotify = tagBytes?.toString(Charsets.US_ASCII) == "notify"
        var status = 0
        val headers = linkedMapOf<String, String>()
        var body = ByteArray(0)
        innerBytes?.let { inner ->
            ProtoReader(inner).forEachField { f, w ->
                when {
                    f == 2 && w == 0 -> status = readInt32()
                    f == 4 && w == 2 -> {
                        var k = ""
                        var v = ""
                        ProtoReader(readBytes()).forEachField { hf, hw ->
                            when {
                                hf == 1 && hw == 2 -> k = readString()
                                hf == 2 && hw == 2 -> v = readString()
                            }
                        }
                        if (k.isNotEmpty()) headers[k] = v
                    }
                    f == 5 && w == 2 -> body = readBytes()
                }
            }
        }
        return WsResponse(taskId, isNotify, status, headers, body)
    }

    fun decodePushEvent(
        response: WsResponse,
        sessionKey: WeTypeProtocol.ControlKey,
    ): PushEvent? {
        if (response.body.isEmpty()) return null
        val compression = response.headers["Kb-CompressionType"] ?: response.headers["kb-compressiontype"]
        val plain = WeTypeProtocol.decodePacket(
            cipher = response.body,
            key = sessionKey,
            compression = compression?.takeIf { it != "0" },
            maxBytes = WeTypeProtocol.MAX_CONTROL_BYTES,
        )
        var event = 0
        var bodyBytes: ByteArray? = null
        ProtoReader(plain).forEachField { f, w ->
            when {
                f == 1 && w == 0 -> event = readInt32()
                f == 4 && w == 2 -> bodyBytes = readBytes()
            }
        }
        val inner = bodyBytes ?: return PushEvent(event, 0L, null)
        var groupId = 0L
        var clipBytes: ByteArray? = null
        ProtoReader(inner).forEachField { f, w ->
            when {
                f == 1 && w == 0 -> groupId = readVarint64()
                f == 2 && w == 2 -> clipBytes = readBytes()
            }
        }
        val clip = if (event == PUSH_EVENT_CLIPBOARD) clipBytes?.let { WeTypeWire.ClipboardMsg.decode(it) } else null
        return PushEvent(event, groupId, clip)
    }
}
