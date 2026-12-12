package com.kingzcheung.xime.clipboard.sync.wetype

import java.io.ByteArrayOutputStream

/**
 * Lightweight proto2 wire codec + raw Snappy decompressor for the WeType clipboard protocol.
 * Field numbers mirror `wx-ime-protocol/proto/wetype.proto` (Apache-2.0, mkdir700/wx-ime-sdk).
 */
internal class ProtoWriter {
    private val out = ByteArrayOutputStream()

    fun writeVarintField(fieldNumber: Int, value: Long?) {
        if (value == null) return
        writeTag(fieldNumber, 0)
        writeRawVarint64(value)
    }

    fun writeInt32Field(fieldNumber: Int, value: Int?) {
        if (value == null) return
        writeTag(fieldNumber, 0)
        writeRawVarint64(value.toLong())
    }

    fun writeUInt32Field(fieldNumber: Int, value: Int?) {
        if (value == null) return
        writeTag(fieldNumber, 0)
        writeRawVarint64(value.toLong() and 0xFFFF_FFFFL)
    }

    fun writeBoolField(fieldNumber: Int, value: Boolean?) {
        if (value == null) return
        writeTag(fieldNumber, 0)
        writeRawVarint64(if (value) 1L else 0L)
    }

    fun writeBytesField(fieldNumber: Int, value: ByteArray?) {
        if (value == null) return
        writeTag(fieldNumber, 2)
        writeRawVarint64(value.size.toLong())
        out.write(value)
    }

    fun writeStringField(fieldNumber: Int, value: String?) {
        if (value == null) return
        writeBytesField(fieldNumber, value.toByteArray(Charsets.UTF_8))
    }

    fun toByteArray(): ByteArray = out.toByteArray()

    private fun writeTag(fieldNumber: Int, wireType: Int) {
        writeRawVarint64(((fieldNumber shl 3) or wireType).toLong())
    }

    private fun writeRawVarint64(initial: Long) {
        var v = initial
        while (true) {
            if ((v and 0x7FL.inv()) == 0L) {
                out.write(v.toInt())
                return
            }
            out.write((v.toInt() and 0x7F) or 0x80)
            v = v ushr 7
        }
    }
}

internal class ProtoReader(private val data: ByteArray, private val start: Int = 0, private val end: Int = data.size) {
    private var pos = start

    fun forEachField(onField: ProtoReader.(fieldNumber: Int, wireType: Int) -> Unit) {
        while (pos < end) {
            val tag = readVarint64()
            val fieldNumber = (tag ushr 3).toInt()
            val wireType = (tag and 0x07L).toInt()
            require(fieldNumber > 0) { "invalid protobuf field number" }
            val before = pos
            this.onField(fieldNumber, wireType)
            if (pos == before) skipField(wireType)
        }
    }

    fun readVarint64(): Long {
        var result = 0L
        var shift = 0
        while (shift < 64) {
            require(pos < end) { "truncated protobuf varint" }
            val b = data[pos++].toInt() and 0xFF
            result = result or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) return result
            shift += 7
        }
        throw IllegalArgumentException("malformed protobuf varint")
    }

    fun readInt32(): Int = readVarint64().toInt()
    fun readBool(): Boolean = readVarint64() != 0L

    fun readBytes(): ByteArray {
        val len = readVarint64()
        require(len >= 0 && len <= (end - pos).toLong()) { "truncated protobuf length-delimited field" }
        val size = len.toInt()
        val slice = data.copyOfRange(pos, pos + size)
        pos += size
        return slice
    }

    fun readString(): String = readBytes().toString(Charsets.UTF_8)

    fun skipField(wireType: Int) {
        when (wireType) {
            0 -> readVarint64()
            1 -> {
                require(pos + 8 <= end) { "truncated fixed64 field" }
                pos += 8
            }
            2 -> {
                val len = readVarint64()
                require(len >= 0 && len <= (end - pos).toLong()) { "truncated length-delimited field" }
                pos += len.toInt()
            }
            5 -> {
                require(pos + 4 <= end) { "truncated fixed32 field" }
                pos += 4
            }
            else -> throw IllegalArgumentException("unsupported protobuf wire type $wireType")
        }
    }
}

/** Raw Snappy block decoder (`Kb-CompressionType: 2`). */
internal object SnappyDecoder {
    fun decompress(input: ByteArray, maxBytes: Int): ByteArray {
        var inPos = 0
        var uncompressedLen = 0L
        var shift = 0
        while (true) {
            require(inPos < input.size && shift < 35) { "invalid snappy length varint" }
            val b = input[inPos++].toInt() and 0xFF
            uncompressedLen = uncompressedLen or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) break
            shift += 7
        }
        require(uncompressedLen in 0..maxBytes.toLong()) { "snappy decompressed size exceeds limit" }
        val out = ByteArray(uncompressedLen.toInt())
        var outPos = 0

        fun readLE(count: Int): Int {
            require(inPos + count <= input.size) { "truncated snappy stream" }
            var v = 0
            for (i in 0 until count) {
                v = v or ((input[inPos++].toInt() and 0xFF) shl (8 * i))
            }
            return v
        }

        while (inPos < input.size) {
            val tag = input[inPos++].toInt() and 0xFF
            when (tag and 0x03) {
                0 -> {
                    val code = tag ushr 2
                    val litLen = when {
                        code < 60 -> code + 1
                        code == 60 -> readLE(1) + 1
                        code == 61 -> readLE(2) + 1
                        code == 62 -> readLE(3) + 1
                        else -> {
                            val raw = readLE(4).toLong() and 0xFFFF_FFFFL
                            require(raw < maxBytes.toLong()) { "snappy literal length overflow" }
                            (raw + 1L).toInt()
                        }
                    }
                    require(litLen > 0 && inPos + litLen <= input.size && outPos + litLen <= out.size) {
                        "snappy literal out of bounds"
                    }
                    System.arraycopy(input, inPos, out, outPos, litLen)
                    inPos += litLen
                    outPos += litLen
                }
                1 -> {
                    val copyLen = ((tag ushr 2) and 0x07) + 4
                    val offset = ((tag and 0xE0) shl 3) or readLE(1)
                    copyFromOutput(out, outPos, offset, copyLen)
                    outPos += copyLen
                }
                2 -> {
                    val copyLen = (tag ushr 2) + 1
                    val offset = readLE(2)
                    copyFromOutput(out, outPos, offset, copyLen)
                    outPos += copyLen
                }
                3 -> {
                    val copyLen = (tag ushr 2) + 1
                    val rawOffset = readLE(4).toLong() and 0xFFFF_FFFFL
                    require(rawOffset in 1..outPos.toLong()) { "snappy copy-4 offset out of bounds" }
                    copyFromOutput(out, outPos, rawOffset.toInt(), copyLen)
                    outPos += copyLen
                }
            }
        }
        require(outPos == out.size) { "snappy output truncated" }
        return out
    }

    private fun copyFromOutput(out: ByteArray, outPos: Int, offset: Int, length: Int) {
        require(offset > 0 && offset <= outPos && outPos + length <= out.size) { "snappy copy out of bounds" }
        var dst = outPos
        var src = outPos - offset
        repeat(length) {
            out[dst++] = out[src++]
        }
    }
}

// ── Wire Messages (matching wetype.proto) ──

internal object WeTypeWire {
    data class Timestamp(val milliseconds: Long? = null) {
        companion object {
            fun decode(bytes: ByteArray): Timestamp {
                var ms: Long? = null
                ProtoReader(bytes).forEachField { f, w ->
                    if (f == 1 && w == 0) ms = readVarint64()
                }
                return Timestamp(ms)
            }
        }
    }

    data class EcdhRequest(
        val publicKey: String? = null,
        val previousServerKey: String? = null,
        val needUin: Boolean? = null,
        val deviceCode: String? = null,
        val uin: Long? = null,
        val uinToken: String? = null,
        val deviceToken: String? = null,
        val deviceInfo: String? = null,
        val deviceName: String? = null,
    ) {
        fun encode(): ByteArray = ProtoWriter().apply {
            writeStringField(1, publicKey)
            writeStringField(2, previousServerKey)
            writeBoolField(3, needUin)
            writeStringField(4, deviceCode)
            writeVarintField(5, uin)
            writeStringField(6, uinToken)
            writeStringField(7, deviceToken)
            writeStringField(8, deviceInfo)
            writeStringField(9, deviceName)
        }.toByteArray()
    }

    data class EcdhResponse(
        val status: Int? = null,
        val publicKey: String? = null,
        val keyExpiry: Long? = null,
        val genUinToken: String? = null,
        val flag5: Boolean? = null,
    ) {
        companion object {
            fun decode(bytes: ByteArray): EcdhResponse {
                var status: Int? = null
                var publicKey: String? = null
                var keyExpiry: Long? = null
                var genUinToken: String? = null
                var flag5: Boolean? = null
                ProtoReader(bytes).forEachField { f, w ->
                    when {
                        f == 1 && w == 0 -> status = readInt32()
                        f == 2 && w == 2 -> publicKey = readString()
                        f == 3 && w == 0 -> keyExpiry = readVarint64()
                        f == 4 && w == 2 -> genUinToken = readString()
                        f == 5 && w == 0 -> flag5 = readBool()
                    }
                }
                return EcdhResponse(status, publicKey, keyExpiry, genUinToken, flag5)
            }
        }
    }

    data class UinRequest(
        val deviceCode: String? = null,
        val serverKey: String? = null,
        val uin: Long? = null,
        val uuid: String? = null,
        val deviceToken: String? = null,
    ) {
        fun encode(): ByteArray = ProtoWriter().apply {
            writeStringField(1, deviceCode)
            writeStringField(2, serverKey)
            writeVarintField(3, uin)
            writeStringField(4, uuid)
            writeStringField(5, deviceToken)
        }.toByteArray()
    }

    data class UinResponse(val status: Int? = null, val uin: Long? = null) {
        companion object {
            fun decode(bytes: ByteArray): UinResponse {
                var status: Int? = null
                var uin: Long? = null
                ProtoReader(bytes).forEachField { f, w ->
                    when {
                        f == 1 && w == 0 -> status = readInt32()
                        f == 2 && w == 0 -> uin = readVarint64()
                    }
                }
                return UinResponse(status, uin)
            }
        }
    }

    data class HeaderItem(val key: String? = null, val value: String? = null) {
        fun encode(): ByteArray = ProtoWriter().apply {
            writeStringField(1, key)
            writeStringField(2, value)
        }.toByteArray()
    }

    data class Header(val items: List<HeaderItem> = emptyList()) {
        fun encode(): ByteArray = ProtoWriter().apply {
            items.forEach { writeBytesField(1, it.encode()) }
        }.toByteArray()
    }

    data class BaseRequest(
        val uin: Long? = null,
        val subcommand: Int? = null,
        val header: Header? = null,
        val body: ByteArray? = null,
    ) {
        fun encode(): ByteArray = ProtoWriter().apply {
            writeVarintField(2, uin)
            writeUInt32Field(3, subcommand)
            writeBytesField(4, header?.encode())
            writeBytesField(5, body)
        }.toByteArray()
    }

    data class BaseResponse(val field2: Int? = null, val compression: Int? = null, val body: ByteArray? = null) {
        companion object {
            fun decode(bytes: ByteArray): BaseResponse {
                var field2: Int? = null
                var compression: Int? = null
                var body: ByteArray? = null
                ProtoReader(bytes).forEachField { f, w ->
                    when {
                        f == 2 && w == 0 -> field2 = readInt32()
                        f == 3 && w == 0 -> compression = readInt32()
                        f == 6 && w == 2 -> body = readBytes()
                    }
                }
                return BaseResponse(field2, compression, body)
            }
        }
    }

    data class Device(val name: String? = null, val platform: Int? = null) {
        fun encode(): ByteArray = ProtoWriter().apply {
            writeStringField(1, name)
            writeUInt32Field(2, platform)
        }.toByteArray()

        companion object {
            fun decode(bytes: ByteArray): Device {
                var name: String? = null
                var platform: Int? = null
                ProtoReader(bytes).forEachField { f, w ->
                    when {
                        f == 1 && w == 2 -> name = readString()
                        f == 2 && w == 0 -> platform = readInt32()
                    }
                }
                return Device(name, platform)
            }
        }
    }

    data class CodeRequest(val uin: Long? = null, val platform: Int? = null, val device: Device? = null) {
        fun encode(): ByteArray = ProtoWriter().apply {
            writeVarintField(1, uin)
            writeUInt32Field(2, platform)
            writeBytesField(3, device?.encode())
        }.toByteArray()
    }

    data class CodeResponse(val status: Int? = null, val code: String? = null) {
        companion object {
            fun decode(bytes: ByteArray): CodeResponse {
                var status: Int? = null
                var code: String? = null
                ProtoReader(bytes).forEachField { f, w ->
                    when {
                        f == 1 && w == 0 -> status = readInt32()
                        f == 2 && w == 2 -> code = readString()
                    }
                }
                return CodeResponse(status, code)
            }
        }
    }

    data class BindRequest(
        val uin: Long? = null,
        val platform: Int? = null,
        val code: String? = null,
        val device: Device? = null,
    ) {
        fun encode(): ByteArray = ProtoWriter().apply {
            writeVarintField(1, uin)
            writeUInt32Field(2, platform)
            writeStringField(3, code)
            writeBytesField(5, device?.encode())
        }.toByteArray()
    }

    data class BindResponse(
        val status: Int? = null,
        val bindId: String? = null,
        val state: Int? = null,
        val device: Device? = null,
    ) {
        companion object {
            fun decode(bytes: ByteArray): BindResponse {
                var status: Int? = null
                var bindId: String? = null
                var state: Int? = null
                var device: Device? = null
                ProtoReader(bytes).forEachField { f, w ->
                    when {
                        f == 1 && w == 0 -> status = readInt32()
                        f == 2 && w == 2 -> bindId = readString()
                        f == 3 && w == 0 -> state = readInt32()
                        f == 4 && w == 2 -> device = Device.decode(readBytes())
                    }
                }
                return BindResponse(status, bindId, state, device)
            }
        }
    }

    data class FetchBindRequest(val uin: Long? = null, val platform: Int? = null, val bindId: String? = null) {
        fun encode(): ByteArray = ProtoWriter().apply {
            writeVarintField(1, uin)
            writeUInt32Field(2, platform)
            writeStringField(3, bindId)
        }.toByteArray()
    }

    data class FetchBindResponse(val status: Int? = null, val state: Int? = null) {
        companion object {
            fun decode(bytes: ByteArray): FetchBindResponse {
                var status: Int? = null
                var state: Int? = null
                ProtoReader(bytes).forEachField { f, w ->
                    when {
                        f == 1 && w == 0 -> status = readInt32()
                        f == 2 && w == 0 -> state = readInt32()
                    }
                }
                return FetchBindResponse(status, state)
            }
        }
    }

    data class PollCodeRequest(val uin: Long? = null, val platform: Int? = null, val code: String? = null) {
        fun encode(): ByteArray = ProtoWriter().apply {
            writeVarintField(1, uin)
            writeUInt32Field(2, platform)
            writeStringField(3, code)
        }.toByteArray()
    }

    data class PollCodeResponse(
        val state: Int? = null,
        val bindId: String? = null,
        val field3: Int? = null,
        val device: Device? = null,
    ) {
        companion object {
            fun decode(bytes: ByteArray): PollCodeResponse {
                var state: Int? = null
                var bindId: String? = null
                var field3: Int? = null
                var device: Device? = null
                ProtoReader(bytes).forEachField { f, w ->
                    when {
                        f == 1 && w == 0 -> state = readInt32()
                        f == 2 && w == 2 -> bindId = readString()
                        f == 3 && w == 0 -> field3 = readInt32()
                        f == 4 && w == 2 -> device = Device.decode(readBytes())
                    }
                }
                return PollCodeResponse(state, bindId, field3, device)
            }
        }
    }

    data class ConfirmBindResponse(
        val status: Int? = null,
        val groupId: Long? = null,
        val peer: BoundInfo? = null,
    ) {
        companion object {
            fun decode(bytes: ByteArray): ConfirmBindResponse {
                var status: Int? = null
                var groupId: Long? = null
                var peer: BoundInfo? = null
                ProtoReader(bytes).forEachField { f, w ->
                    when {
                        f == 1 && w == 0 -> status = readInt32()
                        f == 2 && w == 0 -> groupId = readVarint64()
                        f == 3 && w == 2 -> peer = BoundInfo.decode(readBytes())
                    }
                }
                return ConfirmBindResponse(status, groupId, peer)
            }
        }
    }

    data class ReleaseBindRequest(
        val uin: Long? = null,
        val platform: Int? = null,
        val code: String? = null,
        val bindId: String? = null,
    ) {
        fun encode(): ByteArray = ProtoWriter().apply {
            writeVarintField(1, uin)
            writeUInt32Field(2, platform)
            writeStringField(3, code)
            writeStringField(4, bindId)
        }.toByteArray()
    }

    data class GroupDevice(
        val name: String? = null,
        val platform: Int? = null,
        val bindTime: Long? = null,
        val clientVersion: String? = null,
        val supportFileTransfer: Boolean? = null,
        val originName: String? = null,
    ) {
        companion object {
            fun decode(bytes: ByteArray): GroupDevice {
                var name: String? = null
                var platform: Int? = null
                var bindTime: Long? = null
                var clientVersion: String? = null
                var supportFileTransfer: Boolean? = null
                var originName: String? = null
                ProtoReader(bytes).forEachField { f, w ->
                    when {
                        f == 1 && w == 2 -> name = readString()
                        f == 2 && w == 0 -> platform = readInt32()
                        f == 3 && w == 0 -> bindTime = readVarint64()
                        f == 4 && w == 2 -> clientVersion = readString()
                        f == 5 && w == 0 -> supportFileTransfer = readBool()
                        f == 6 && w == 2 -> originName = readString()
                    }
                }
                return GroupDevice(name, platform, bindTime, clientVersion, supportFileTransfer, originName)
            }
        }
    }

    data class BoundInfo(val uin: Long? = null, val device: GroupDevice? = null) {
        companion object {
            fun decode(bytes: ByteArray): BoundInfo {
                var uin: Long? = null
                var device: GroupDevice? = null
                ProtoReader(bytes).forEachField { f, w ->
                    when {
                        f == 1 && w == 0 -> uin = readVarint64()
                        f == 2 && w == 2 -> device = GroupDevice.decode(readBytes())
                    }
                }
                return BoundInfo(uin, device)
            }
        }
    }

    data class ClipboardMsg(
        val version: Long? = null,
        val type: Int? = null,
        val data: String? = null,
        val expireAt: Long? = null,
        val expiration: Long? = null,
        val binaryData: ByteArray? = null,
        val fromUin: Long? = null,
        val extraInfo: ByteArray? = null,
        val traceId: String? = null,
    ) {
        fun encode(): ByteArray = ProtoWriter().apply {
            writeVarintField(1, version)
            writeUInt32Field(2, type)
            writeStringField(3, data)
            writeVarintField(4, expireAt)
            writeVarintField(5, expiration)
            writeBytesField(6, binaryData)
            writeVarintField(7, fromUin)
            writeBytesField(8, extraInfo)
            writeStringField(9, traceId)
        }.toByteArray()

        companion object {
            fun decode(bytes: ByteArray): ClipboardMsg {
                var version: Long? = null
                var type: Int? = null
                var data: String? = null
                var expireAt: Long? = null
                var expiration: Long? = null
                var binaryData: ByteArray? = null
                var fromUin: Long? = null
                var extraInfo: ByteArray? = null
                var traceId: String? = null
                ProtoReader(bytes).forEachField { f, w ->
                    when {
                        f == 1 && w == 0 -> version = readVarint64()
                        f == 2 && w == 0 -> type = readInt32()
                        f == 3 && w == 2 -> data = readString()
                        f == 4 && w == 0 -> expireAt = readVarint64()
                        f == 5 && w == 0 -> expiration = readVarint64()
                        f == 6 && w == 2 -> binaryData = readBytes()
                        f == 7 && w == 0 -> fromUin = readVarint64()
                        f == 8 && w == 2 -> extraInfo = readBytes()
                        f == 9 && w == 2 -> traceId = readString()
                    }
                }
                return ClipboardMsg(version, type, data, expireAt, expiration, binaryData, fromUin, extraInfo, traceId)
            }
        }
    }

    data class Group(
        val groupId: Long? = null,
        val devices: List<BoundInfo> = emptyList(),
        val clipboard: ClipboardMsg? = null,
    ) {
        companion object {
            fun decode(bytes: ByteArray): Group {
                var groupId: Long? = null
                val devices = mutableListOf<BoundInfo>()
                var clipboard: ClipboardMsg? = null
                ProtoReader(bytes).forEachField { f, w ->
                    when {
                        f == 1 && w == 0 -> groupId = readVarint64()
                        f == 2 && w == 2 -> devices += BoundInfo.decode(readBytes())
                        f == 3 && w == 2 -> clipboard = ClipboardMsg.decode(readBytes())
                    }
                }
                return Group(groupId, devices, clipboard)
            }
        }
    }

    data class GroupRequest(
        val uin: Long? = null,
        val platform: Int? = null,
        val filter: Int? = null,
        val clipboardVersion: Long? = null,
        val currentTransferCode: String? = null,
    ) {
        fun encode(): ByteArray = ProtoWriter().apply {
            writeVarintField(1, uin)
            writeUInt32Field(2, platform)
            writeUInt32Field(3, filter)
            writeVarintField(4, clipboardVersion)
            writeStringField(6, currentTransferCode)
        }.toByteArray()
    }

    data class GroupResponse(
        val group: Group? = null,
        val status: Int? = null,
        val deviceRemarkName: String? = null,
    ) {
        companion object {
            fun decode(bytes: ByteArray): GroupResponse {
                var group: Group? = null
                var status: Int? = null
                var remark: String? = null
                ProtoReader(bytes).forEachField { f, w ->
                    when {
                        f == 1 && w == 2 -> group = Group.decode(readBytes())
                        f == 2 && w == 0 -> status = readInt32()
                        f == 3 && w == 2 -> remark = readString()
                    }
                }
                return GroupResponse(group, status, remark)
            }
        }
    }

    data class SendClipboardRequest(
        val uin: Long? = null,
        val platform: Int? = null,
        val msg: ClipboardMsg? = null,
        val groupId: Long? = null,
    ) {
        fun encode(): ByteArray = ProtoWriter().apply {
            writeVarintField(1, uin)
            writeUInt32Field(2, platform)
            writeBytesField(3, msg?.encode())
            writeVarintField(4, groupId)
        }.toByteArray()
    }

    data class SendClipboardResponse(val status: Int? = null, val version: Long? = null) {
        companion object {
            fun decode(bytes: ByteArray): SendClipboardResponse {
                var status: Int? = null
                var version: Long? = null
                ProtoReader(bytes).forEachField { f, w ->
                    when {
                        f == 1 && w == 0 -> status = readInt32()
                        f == 2 && w == 0 -> version = readVarint64()
                    }
                }
                return SendClipboardResponse(status, version)
            }
        }
    }

    data class CosRequest(val uploadBiz: Int? = null, val ext: String? = null, val method: Int? = null) {
        fun encode(): ByteArray = ProtoWriter().apply {
            writeUInt32Field(1, uploadBiz)
            writeStringField(2, ext)
            writeUInt32Field(3, method)
        }.toByteArray()
    }

    data class CosResponse(
        val bucket: String? = null,
        val key: String? = null,
        val region: String? = null,
        val downloadUrl: String? = null,
        val uploadUrl: String? = null,
        val sizeLimitKib: Long? = null,
    ) {
        companion object {
            fun decode(bytes: ByteArray): CosResponse {
                var bucket: String? = null
                var key: String? = null
                var region: String? = null
                var downloadUrl: String? = null
                var uploadUrl: String? = null
                var sizeLimitKib: Long? = null
                ProtoReader(bytes).forEachField { f, w ->
                    when {
                        f == 1 && w == 2 -> bucket = readString()
                        f == 2 && w == 2 -> key = readString()
                        f == 3 && w == 2 -> region = readString()
                        f == 4 && w == 2 -> downloadUrl = readString()
                        f == 5 && w == 2 -> uploadUrl = readString()
                        f == 6 && w == 0 -> sizeLimitKib = readVarint64()
                    }
                }
                return CosResponse(bucket, key, region, downloadUrl, uploadUrl, sizeLimitKib)
            }
        }
    }
}
