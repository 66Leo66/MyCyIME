package com.kingzcheung.xime.clipboard.sync.wetype

import org.json.JSONObject
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * WeType (微信输入法) clipboard sync protocol primitives, ported from `mkdir700/wx-ime-sdk`
 * (`wx-ime-protocol`, Apache License 2.0).
 */
internal object WeTypeProtocol {
    const val HOST = "https://wetype.weixin.qq.com"
    const val VERSION = "3.5.4.57423"
    const val PLATFORM = 1
    const val SIGN_SALT = "aI0wC6qT1nB3nN5r"
    const val MAX_CONTROL_BYTES = 2 * 1024 * 1024

    const val CMD_REQUEST_CODE = 30
    const val CMD_JOIN = 31
    const val CMD_CONFIRM_BIND = 32
    const val CMD_RELEASE_BIND = 33
    const val CMD_GROUP = 34
    const val CMD_SEND_CLIPBOARD = 36
    const val CMD_FETCH_BIND = 38
    const val CMD_POLL_CODE = 40
    const val CMD_COS_CREDENTIALS = 60

    const val TEXT_INLINE = 1
    const val TEXT_COS = 2
    const val IMAGE_INLINE = 5
    const val IMAGE_COS = 6

    const val DEFAULT_TEXT_INLINE_BYTES = 256 * 1024
    const val MAX_TEXT_BYTES = 1024 * 1024
    const val MAX_IMAGE_BYTES = 16 * 1024 * 1024

    const val STATUS_NOT_IN_GROUP = 10020

    // key_expiry belongs to this handshake, not the device or its pairing. Only interpret
    // recognizable Unix timestamps; an absent/unknown value still allows reactive recovery.
    fun sessionExpiryMs(value: Long?): Long = when (val stamp = value ?: 0L) {
        in 1_000_000_000L..9_999_999_999L -> stamp * 1_000L
        in 1_000_000_000_000L..9_999_999_999_999L -> stamp
        else -> Long.MAX_VALUE
    }

    sealed class Endpoint(val path: String) {
        data object Timestamp : Endpoint("/timestamp")
        data object Ecdh : Endpoint("/oauth_pubkey_v2")
        data object Register : Endpoint("/gen_uin_v2")
        data class Api(val command: Int) : Endpoint("/api_v2")
    }

    /** AES-256-ECB control channel key; never expose bytes in `toString()`. */
    class ControlKey(private val keyBytes: ByteArray) {
        init {
            require(keyBytes.size == 32) { "WeType control key must be 32 bytes" }
        }

        val suffix: String
            get() = String(keyBytes, 28, 4, Charsets.US_ASCII)

        fun seal(plain: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"))
            return cipher.doFinal(plain)
        }

        fun open(ciphertext: ByteArray): ByteArray {
            require(ciphertext.isNotEmpty() && ciphertext.size % 16 == 0) { "invalid ciphertext length" }
            val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"))
            return cipher.doFinal(ciphertext)
        }

        fun wipe() {
            keyBytes.fill(0)
        }

        override fun toString(): String = "ControlKey([REDACTED])"

        companion object {
            fun bootstrap(): ControlKey =
                ControlKey("G7E1C8B0D7D7E4L3J2U9D6W0B2M8Q6O5".toByteArray(Charsets.US_ASCII))
        }
    }

    /** Device ECDH secp128r1 identity key. */
    class IdentityKey(private val scalarHex: String) {
        private val scalar = Secp128r1.privateScalarFromHex(scalarHex)

        val privateHex: String get() = scalarHex

        fun publicHex(): String = Secp128r1.publicKeyHex(scalar)

        fun publicKeySha256(): String = sha256Hex(publicHex().toByteArray(Charsets.US_ASCII))

        fun agree(serverPublicHex: String): ControlKey {
            val secret = Secp128r1.ecdhSharedX(scalar, serverPublicHex)
            return try {
                ControlKey(secret.toHexUpper().toByteArray(Charsets.US_ASCII))
            } finally {
                secret.fill(0)
            }
        }

        override fun toString(): String = "IdentityKey([REDACTED])"

        companion object {
            fun generate(random: SecureRandom = SecureRandom()): IdentityKey =
                IdentityKey(Secp128r1.privateScalarToHex(Secp128r1.generatePrivateScalar(random)))
        }
    }

    /** AES-128-CTR image object key (IV equals key bytes). */
    class ImageKey(private val keyBytes: ByteArray) {
        init {
            require(keyBytes.size == 16) { "image key must be 16 bytes" }
        }

        fun base64(): String = Base64.getEncoder().encodeToString(keyBytes)

        fun apply(data: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/CTR/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(keyBytes))
            return cipher.doFinal(data)
        }

        fun wipe() {
            keyBytes.fill(0)
        }

        override fun toString(): String = "ImageKey([REDACTED])"

        companion object {
            fun generate(random: SecureRandom = SecureRandom()): ImageKey {
                val bytes = ByteArray(16)
                random.nextBytes(bytes)
                return ImageKey(bytes)
            }
        }
    }

    /** Verified type-6 (`IMAGE_COS`) JSON payload describing an encrypted COS image object. */
    class ImageReference(
        val url: String,
        val md5: String,
        private val key: ImageKey,
    ) {
        fun encode(): ByteArray = JSONObject()
            .put("version", 1)
            .put("path", url)
            .put("md5", md5)
            .put("key", key.base64())
            .toString()
            .toByteArray(Charsets.UTF_8)

        fun decrypt(ciphertext: ByteArray): ByteArray {
            val plain = key.apply(ciphertext)
            if (md5Hex(plain) != md5) {
                throw IllegalArgumentException("image plaintext MD5 mismatch")
            }
            return plain
        }

        fun wipe() = key.wipe()

        override fun toString(): String = "ImageReference(md5=$md5)"

        companion object {
            fun create(plaintext: ByteArray, downloadUrl: String, key: ImageKey): ImageReference =
                ImageReference(
                    url = validateCosUrl(downloadUrl),
                    md5 = md5Hex(plaintext),
                    key = key,
                )

            fun decode(bytes: ByteArray): ImageReference {
                val obj = JSONObject(bytes.toString(Charsets.UTF_8))
                val version = obj.optInt("version", -1)
                val path = obj.optString("path", "")
                val md5 = obj.optString("md5", "").lowercase()
                val keyB64 = obj.optString("key", "")
                require(version == 1 && md5.length == 32 && md5.all { it in '0'..'9' || it in 'a'..'f' }) {
                    "invalid image reference version or MD5"
                }
                val keyBytes = try {
                    Base64.getDecoder().decode(keyB64)
                } catch (_: Exception) {
                    throw IllegalArgumentException("invalid image key base64")
                }
                require(keyBytes.size == 16) { "invalid image key length" }
                return ImageReference(
                    url = validateCosUrl(path),
                    md5 = md5,
                    key = ImageKey(keyBytes),
                )
            }
        }
    }

    /** Detects common image MIME types from magic bytes; returns null if unrecognized. */
    fun detectImageMime(bytes: ByteArray): String? {
        if (bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte() &&
            bytes[4] == 0x0D.toByte() && bytes[5] == 0x0A.toByte() &&
            bytes[6] == 0x1A.toByte() && bytes[7] == 0x0A.toByte()
        ) return "image/png"
        if (bytes.size >= 3 &&
            bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()
        ) return "image/jpeg"
        if (bytes.size >= 6 &&
            bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == '8'.code.toByte() &&
            (bytes[4] == '7'.code.toByte() || bytes[4] == '9'.code.toByte()) &&
            bytes[5] == 'a'.code.toByte()
        ) return "image/gif"
        if (bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte()
        ) return "image/webp"
        return null
    }

    data class RequestContext(
        val timestampMs: Long,
        val traceId: String,
        val task: Long,
        val uin: Long,
        val registrationToken: String = "",
    )

    class Packet(val headers: Map<String, String>, val body: ByteArray) {
        override fun toString(): String = "Packet(headers=${headers.size}, bytes=${body.size})"
    }

    fun encodePacket(
        endpoint: Endpoint,
        plain: ByteArray,
        key: ControlKey?,
        context: RequestContext,
    ): Packet {
        val body = key?.seal(plain) ?: plain
        val headers = linkedMapOf(
            "Kb-OsType" to "1",
            "Kb-Version" to VERSION,
            "Kb-SystemVersion" to "34",
            "Kb-PackageType" to "2",
            "Kb-TimeStamp" to context.timestampMs.toString(),
            "Kb-BodyMd5" to md5Hex(body).uppercase(),
            "Kb-TraceId" to context.traceId,
            "Kb-TaskId" to context.task.toString(),
            "Kb-Scene" to "1",
            "Kb-CompressionType" to "1",
            "Content-Type" to "application/octet-stream",
            "Use_DebugNet" to "0",
        )
        val signOrder = mutableListOf("Kb-OsType", "Kb-Version", "Kb-Scene")
        when (endpoint) {
            Endpoint.Timestamp -> Unit
            Endpoint.Ecdh -> {
                headers["Kb-Uin"] = context.uin.toString()
                headers["Kb-DeviceCodeRestrictionV2"] = "1"
                signOrder += listOf("Kb-TimeStamp", "Kb-BodyMd5", "Kb-TraceId", "Kb-TaskId")
            }
            Endpoint.Register -> {
                headers["Kb-GenUinToken"] = context.registrationToken
                headers["Kb-DeviceCodeRestrictionV2"] = "1"
                signOrder += listOf("Kb-TimeStamp", "Kb-BodyMd5", "Kb-GenUinToken", "Kb-TraceId", "Kb-TaskId")
            }
            is Endpoint.Api -> {
                requireNotNull(key) { "API session key missing" }
                headers["Kb-Uin"] = context.uin.toString()
                headers["Kb-CmdId"] = "4814"
                headers["Kb-SubCmdId"] = endpoint.command.toString()
                headers["Kb-SharedKeySuffix"] = key.suffix
                signOrder += listOf(
                    "Kb-CmdId", "Kb-SubCmdId", "Kb-TimeStamp", "Kb-BodyMd5",
                    "Kb-Uin", "Kb-TraceId", "Kb-TaskId",
                )
            }
        }
        if (endpoint !is Endpoint.Timestamp) {
            val signInput = buildString {
                signOrder.forEach { append(headers.getValue(it)) }
                append(SIGN_SALT)
            }
            headers["Kb-Sign"] = sha256Hex(signInput.toByteArray(Charsets.UTF_8)).uppercase()
        }
        return Packet(headers, body)
    }

    fun decodePacket(
        cipher: ByteArray,
        key: ControlKey?,
        compression: String?,
        maxBytes: Int = MAX_CONTROL_BYTES,
    ): ByteArray {
        require(cipher.size <= maxBytes) { "control response exceeds size limit" }
        val plain = key?.open(cipher) ?: cipher
        return when (compression.orEmpty().ifEmpty { "1" }) {
            "0", "1" -> plain
            "2" -> SnappyDecoder.decompress(plain, maxBytes)
            else -> throw IllegalArgumentException("unsupported response compression type")
        }
    }

    fun envelope(
        uin: Long,
        command: Int,
        deviceInfo: String,
        timestampMs: Long,
        body: ByteArray,
    ): ByteArray {
        val items = listOf(
            "vid" to uin.toString(),
            "app_ver" to VERSION,
            "platform" to "1",
            "device" to deviceInfo,
            "channelid" to "",
            "client_timestamp" to timestampMs.toString(),
        ).map { (k, v) -> WeTypeWire.HeaderItem(k, v) }
        return WeTypeWire.BaseRequest(
            uin = uin,
            subcommand = command,
            header = WeTypeWire.Header(items),
            body = body,
        ).encode()
    }

    fun businessBody(raw: ByteArray): ByteArray {
        val base = WeTypeWire.BaseResponse.decode(raw)
        val body = base.body ?: throw IllegalStateException("business response body missing")
        return if (base.compression == 2 && body.isNotEmpty()) {
            SnappyDecoder.decompress(body, MAX_CONTROL_BYTES)
        } else {
            body
        }
    }

    fun deviceInfo(deviceName: String): String =
        "UniClipboard;research;standalone;$deviceName;sdk 34;PHONE"

    fun generateDeviceCode(): String {
        val suffix = UUID.randomUUID().toString().replace("-", "").take(12)
        val prefix = "AND" + "UniClipboard;research".take(17) + suffix
        val checksum = md5Hex((prefix + SIGN_SALT).toByteArray(Charsets.US_ASCII)).uppercase()
        return prefix + checksum
    }

    fun isValidDeviceCode(code: String): Boolean {
        if (code.length != 64 || !code.startsWith("AND")) return false
        if (code.any { it.code > 127 }) return false
        val expected = md5Hex((code.substring(0, 32) + SIGN_SALT).toByteArray(Charsets.US_ASCII)).uppercase()
        return code.substring(32) == expected
    }

    fun validatePairingCode(raw: String): String {
        val trimmed = raw.trim()
        require(trimmed.length == 6 && trimmed.all { it in '0'..'9' }) {
            "配对码必须是 6 位数字"
        }
        return trimmed
    }

    fun validateCosUrl(raw: String): String {
        val uri = try {
            URI(raw)
        } catch (_: Exception) {
            throw IllegalArgumentException("无效的 COS 地址")
        }
        val host = uri.host?.lowercase().orEmpty()
        val portValid = uri.port == -1 || uri.port == 443
        require(
            uri.scheme.equals("https", ignoreCase = true) &&
                uri.userInfo == null &&
                portValid &&
                host.endsWith(".myqcloud.com") &&
                host.length > ".myqcloud.com".length &&
                uri.fragment == null
        ) { "COS 地址域名校验失败" }
        return raw
    }

    fun randomHex(byteCount: Int, random: SecureRandom = SecureRandom()): String {
        val bytes = ByteArray(byteCount)
        random.nextBytes(bytes)
        return bytes.toHexLower()
    }

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).toHexLower()

    fun md5Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(bytes).toHexLower()
}

internal fun ByteArray.toHexLower(): String {
    val chars = CharArray(size * 2)
    val alphabet = "0123456789abcdef"
    for (i in indices) {
        val v = this[i].toInt() and 0xFF
        chars[i * 2] = alphabet[v ushr 4]
        chars[i * 2 + 1] = alphabet[v and 0x0F]
    }
    return String(chars)
}

internal fun ByteArray.toHexUpper(): String {
    val chars = CharArray(size * 2)
    val alphabet = "0123456789ABCDEF"
    for (i in indices) {
        val v = this[i].toInt() and 0xFF
        chars[i * 2] = alphabet[v ushr 4]
        chars[i * 2 + 1] = alphabet[v and 0x0F]
    }
    return String(chars)
}

internal fun String.hexToBytes(): ByteArray {
    require(length % 2 == 0) { "hex string length must be even" }
    val out = ByteArray(length / 2)
    for (i in out.indices) {
        val hi = Character.digit(this[i * 2], 16)
        val lo = Character.digit(this[i * 2 + 1], 16)
        require(hi >= 0 && lo >= 0) { "invalid hex character" }
        out[i] = ((hi shl 4) or lo).toByte()
    }
    return out
}
