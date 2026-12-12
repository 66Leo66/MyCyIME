package com.kingzcheung.xime.clipboard.sync.wetype

import java.math.BigInteger
import java.security.SecureRandom

/**
 * Pure-Kotlin SEC 2 `secp128r1` (OID 1.3.132.0.28) elliptic curve math for WeType ECDH.
 *
 * Android's BoringSSL/Conscrypt omits 128-bit curves, so implementing the prime-field
 * curve directly avoids bundling OpenSSL native binaries across ABIs.
 */
internal object Secp128r1 {
    val P = BigInteger("FFFFFFFDFFFFFFFFFFFFFFFFFFFFFFFF", 16)
    val A = BigInteger("FFFFFFFDFFFFFFFFFFFFFFFFFFFFFFFC", 16)
    val B = BigInteger("E87579C11079F43DD824993C2CEE5ED3", 16)
    val GX = BigInteger("161FF7528B899B2D0C28607CA52C5B86", 16)
    val GY = BigInteger("CF5AC8395BAFEB13C02DA292DDED7A83", 16)
    val N = BigInteger("FFFFFFFE0000000075A30D1B9038A115", 16)

    private val TWO = BigInteger.valueOf(2)
    private val THREE = BigInteger.valueOf(3)

    data class Point(val x: BigInteger, val y: BigInteger)

    val G = Point(GX, GY)

    fun isValidPrivateScalar(d: BigInteger): Boolean =
        d >= BigInteger.ONE && d < N

    fun generatePrivateScalar(random: SecureRandom = SecureRandom()): BigInteger {
        val bytes = ByteArray(16)
        while (true) {
            random.nextBytes(bytes)
            val candidate = BigInteger(1, bytes)
            if (isValidPrivateScalar(candidate)) return candidate
        }
    }

    fun isOnCurve(x: BigInteger, y: BigInteger): Boolean {
        if (x.signum() < 0 || x >= P || y.signum() < 0 || y >= P) return false
        val lhs = y.multiply(y).mod(P)
        val rhs = x.multiply(x).mod(P).multiply(x).add(A.multiply(x)).add(B).mod(P)
        return lhs == rhs
    }

    fun publicPoint(privateScalar: BigInteger): Point {
        require(isValidPrivateScalar(privateScalar)) { "secp128r1 private scalar out of range" }
        return multiply(privateScalar, G)
            ?: throw IllegalStateException("secp128r1 public point at infinity")
    }

    fun encodeUncompressed(point: Point): ByteArray {
        val out = ByteArray(33)
        out[0] = 0x04
        toFixed16(point.x, out, 1)
        toFixed16(point.y, out, 17)
        return out
    }

    fun decodeUncompressed(bytes: ByteArray): Point {
        require(bytes.size == 33 && bytes[0] == 0x04.toByte()) { "invalid uncompressed secp128r1 point" }
        val x = BigInteger(1, bytes.copyOfRange(1, 17))
        val y = BigInteger(1, bytes.copyOfRange(17, 33))
        require(isOnCurve(x, y)) { "secp128r1 point not on curve" }
        return Point(x, y)
    }

    fun publicKeyHex(privateScalar: BigInteger): String =
        encodeUncompressed(publicPoint(privateScalar)).toHexUpper()

    fun privateScalarToHex(privateScalar: BigInteger): String {
        require(isValidPrivateScalar(privateScalar)) { "secp128r1 private scalar out of range" }
        val out = ByteArray(16)
        toFixed16(privateScalar, out, 0)
        return out.toHexLower()
    }

    fun privateScalarFromHex(hex: String): BigInteger {
        require(hex.length == 32) { "secp128r1 private key must be 16 bytes" }
        val d = BigInteger(1, hex.hexToBytes())
        require(isValidPrivateScalar(d)) { "secp128r1 private scalar out of range" }
        return d
    }

    /** Returns the 16-byte big-endian X coordinate of `privateScalar * peerPublic`. */
    fun ecdhSharedX(privateScalar: BigInteger, peerPublicHex: String): ByteArray {
        require(isValidPrivateScalar(privateScalar)) { "secp128r1 private scalar out of range" }
        val peerBytes = peerPublicHex.hexToBytes()
        val peerPoint = decodeUncompressed(peerBytes)
        val shared = multiply(privateScalar, peerPoint)
            ?: throw IllegalArgumentException("ECDH resulted in point at infinity")
        val out = ByteArray(16)
        toFixed16(shared.x, out, 0)
        return out
    }

    internal fun multiply(scalar: BigInteger, base: Point): Point? {
        var r0: Point? = null
        var r1: Point? = base
        for (bit in scalar.bitLength() - 1 downTo 0) {
            if (scalar.testBit(bit)) {
                r0 = add(r0, r1)
                r1 = double(r1)
            } else {
                r1 = add(r0, r1)
                r0 = double(r0)
            }
        }
        return r0
    }

    private fun double(p: Point?): Point? {
        if (p == null || p.y.signum() == 0) return null
        val numerator = THREE.multiply(p.x).mod(P).multiply(p.x).add(A).mod(P)
        val denominator = TWO.multiply(p.y).mod(P)
        val lambda = numerator.multiply(denominator.modInverse(P)).mod(P)
        val xr = lambda.multiply(lambda).subtract(TWO.multiply(p.x)).mod(P)
        val yr = lambda.multiply(p.x.subtract(xr)).subtract(p.y).mod(P)
        return Point(xr, yr)
    }

    private fun add(p: Point?, q: Point?): Point? {
        if (p == null) return q
        if (q == null) return p
        if (p.x == q.x) {
            return if (p.y.add(q.y).mod(P).signum() == 0) null else double(p)
        }
        val numerator = q.y.subtract(p.y).mod(P)
        val denominator = q.x.subtract(p.x).mod(P)
        val lambda = numerator.multiply(denominator.modInverse(P)).mod(P)
        val xr = lambda.multiply(lambda).subtract(p.x).subtract(q.x).mod(P)
        val yr = lambda.multiply(p.x.subtract(xr)).subtract(p.y).mod(P)
        return Point(xr, yr)
    }

    private fun toFixed16(value: BigInteger, dest: ByteArray, offset: Int) {
        val raw = value.toByteArray()
        val srcStart = if (raw.size > 16 && raw[0] == 0.toByte()) raw.size - 16 else 0
        val copyLen = raw.size - srcStart
        require(copyLen in 1..16) { "field element exceeds 16 bytes" }
        System.arraycopy(raw, srcStart, dest, offset + (16 - copyLen), copyLen)
    }
}
