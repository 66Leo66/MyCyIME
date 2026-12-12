package com.kingzcheung.xime.clipboard.sync.wetype

import org.bouncycastle.asn1.sec.SECNamedCurves
import org.bouncycastle.crypto.agreement.ECDHBasicAgreement
import org.bouncycastle.crypto.generators.ECKeyPairGenerator
import org.bouncycastle.crypto.params.ECDomainParameters
import org.bouncycastle.crypto.params.ECKeyGenerationParameters
import org.bouncycastle.crypto.params.ECPrivateKeyParameters
import org.bouncycastle.crypto.params.ECPublicKeyParameters
import org.bouncycastle.math.ec.FixedPointCombMultiplier
import org.bouncycastle.util.BigIntegers
import java.math.BigInteger
import java.security.SecureRandom

/** WeType requires this legacy curve and fixed-width encoding. Keep it local to this protocol. */
internal object Secp128r1 {
    private val domain = ECDomainParameters(SECNamedCurves.getByName("secp128r1"))

    fun generatePrivateScalar(random: SecureRandom): BigInteger {
        val generator = ECKeyPairGenerator()
        generator.init(ECKeyGenerationParameters(domain, random))
        return (generator.generateKeyPair().private as ECPrivateKeyParameters).d
    }

    fun privateScalarFromHex(hex: String): BigInteger {
        require(hex.length == 32)
        return domain.validatePrivateScalar(BigInteger(1, hex.hexToBytes()))
    }

    fun privateScalarToHex(scalar: BigInteger): String =
        BigIntegers.asUnsignedByteArray(16, domain.validatePrivateScalar(scalar)).toHexLower()

    fun publicKeyHex(scalar: BigInteger): String =
        FixedPointCombMultiplier().multiply(domain.g, domain.validatePrivateScalar(scalar))
            .getEncoded(false).toHexUpper()

    fun ecdhSharedX(privateScalar: BigInteger, peerPublicHex: String): ByteArray {
        require(peerPublicHex.length == 66 && peerPublicHex.startsWith("04"))
        val peer = ECPublicKeyParameters(domain.curve.decodePoint(peerPublicHex.hexToBytes()), domain)
        val agreement = ECDHBasicAgreement()
        agreement.init(ECPrivateKeyParameters(privateScalar, domain))
        return BigIntegers.asUnsignedByteArray(16, agreement.calculateAgreement(peer))
    }
}
