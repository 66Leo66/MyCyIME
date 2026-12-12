package com.kingzcheung.xime.security

import android.content.Context
import android.content.pm.PackageManager
import com.kingzcheung.xime.BuildConfig
import java.security.MessageDigest

/** Identify the MyCyIME release signer. Android still enforces installation and update signatures. */
object InstallIntegrity {
    internal val OFFICIAL_CERTS = setOf(
        "e68713acf71a3c08f06f85203f122b31070aca93cf2c0b50698cd136dd74a17c",
    )
    const val DOWNLOAD_URL = com.kingzcheung.xime.update.AppUpdateCatalog.RELEASES_PAGE

    enum class Result {
        /** 作者签名。 */
        OFFICIAL,
        /** 别的签名：提示用户。 */
        FOREIGN,
        /** 个别系统读不出签名：不提示，宁可漏报也不误报。 */
        UNKNOWN,
        /** debug 包不检查：贡献者自己编的调试包本来就是自己的签名。 */
        SKIPPED,
    }

    @Volatile
    private var cached: Result? = null

    /** 第一次调用要读包信息，放后台线程；之后直接返回缓存。 */
    fun check(context: Context): Result {
        cached?.let { return it }
        val result = if (BuildConfig.DEBUG) Result.SKIPPED else readSigners(context).let { signers ->
            if (signers == null) Result.UNKNOWN else classify(signers.first, signers.second)
        }
        cached = result
        return result
    }

    /**
     * [current] 是现在给包签名的证书；[history] 是单签名时系统记下的轮换历史（含现在这把）。
     * 多签名时每一把都要是作者的；单签名时现在这把或它轮换前的任一把是作者的就算官方。
     */
    internal fun classify(current: List<String>, history: List<String>): Result {
        if (current.isEmpty()) return Result.UNKNOWN
        if (current.all { it.lowercase() in OFFICIAL_CERTS }) return Result.OFFICIAL
        if (current.size == 1 && history.any { it.lowercase() in OFFICIAL_CERTS }) return Result.OFFICIAL
        return Result.FOREIGN
    }

    private fun readSigners(context: Context): Pair<List<String>, List<String>>? = runCatching {
        val info = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        val signing = info.signingInfo ?: return null
        val current = signing.apkContentsSigners.orEmpty().map { sha256(it.toByteArray()) }
        val history = if (signing.hasMultipleSigners()) emptyList()
        else signing.signingCertificateHistory.orEmpty().map { sha256(it.toByteArray()) }
        current to history
    }.getOrNull()

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
