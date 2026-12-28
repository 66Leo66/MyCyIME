package com.kingzcheung.xime.update

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/** MyCyIME 在 GitHub 发布的 Android 正式版。 */
data class AppRelease(
    val version: String,
    val tag: String,
    val pageUrl: String,
    /** 这台设备该装的安装包（同版本类型、同架构）；发布里没有时为 null，只能去发布页。 */
    val asset: AppReleaseAsset?,
    /**
     * 这一版和中间跳过的各版的发布说明（Release 正文，即 docs/<x.y.z>.md），新的在前；
     * 只收比现在装的新的版本，见 [AppUpdateCatalog.latest] 的 current。取不到时为空。
     */
    val notes: List<ReleaseNote> = emptyList(),
    /** 同架构的另一种版本：装着完整版时是轻量版，装着轻量版时是完整版；发布里没有时为 null。用户可以改下这一个。 */
    val otherEdition: AppReleaseAsset? = null,
) {
    /** 改下另一种版本（轻量版 ↔ 完整版）。 */
    fun switchEdition(): AppRelease = copy(asset = otherEdition, otherEdition = asset)
}

data class AppReleaseAsset(
    val name: String,
    val url: String,
    val sizeBytes: Long,
    val sha256: String?,
)

/** The fork has a dedicated signer and publishes APKs only on GitHub. */
object AppUpdateCatalog {
    private const val REPO = "66Leo66/MyCyIME"
    const val RELEASES_API = "https://api.github.com/repos/$REPO/releases?per_page=30"
    const val RELEASES_PAGE = "https://github.com/$REPO/releases"

    /** 安装包名带 -full 的是完整版（内置模型）。 */
    fun isFullEdition(asset: AppReleaseAsset): Boolean = apkName.find(asset.name)?.groupValues?.get(2) == "-full"

    /**
     * F-Droid 和用它仓库的客户端。从这些商店装的包由商店推送更新：F-Droid 收录规则不许应用绕过商店自己下载安装新版，
     * 应用里就不查也不下。
     */
    private val STORE_INSTALLERS = setOf(
        "org.fdroid.fdroid",
        "org.fdroid.basic",
        "org.fdroid.fdroid.privileged",
        "com.looker.droidify",
        "com.machiav3lli.fdroid",
    )

    fun isStoreInstaller(installer: String?): Boolean = installer in STORE_INSTALLERS

    private val androidTag = Regex("""^v?(\d+\.\d+\.\d+(?:\.\d+)?)$""")
    private val apkName = Regex("""^MyCyIME-(\d+\.\d+\.\d+(?:\.\d+)?)(-full)?-([a-zA-Z0-9_-]+)\.apk$""")
    private val json = Json { ignoreUnknownKeys = true }

    fun parseVersion(text: String): List<Int> =
        Regex("""^v?(\d+(?:\.\d+)*)""").find(text.trim())?.groupValues?.get(1)
            ?.split('.')?.map { it.toIntOrNull() ?: 0 } ?: emptyList()

    fun compareVersions(a: String, b: String): Int {
        val x = parseVersion(a)
        val y = parseVersion(b)
        for (i in 0 until maxOf(x.size, y.size)) {
            val diff = x.getOrElse(i) { 0 }.compareTo(y.getOrElse(i) { 0 })
            if (diff != 0) return diff
        }
        return 0
    }

    fun isNewer(candidate: String, current: String): Boolean =
        parseVersion(candidate).isNotEmpty() && compareVersions(candidate, current) > 0

    /**
     * 先查的那边（国内魔搭、海外 GitHub）给的最新版不比装着的新时，还要再查另一边（A81）：魔搭 releases.json 只在发版后同步，
     * 同步晚了或漏了，国内用户原来一直被告知「已是最新」，GitHub 上的新版查不到。两边都查到时取版本大的。
     */
    fun needsOtherSource(found: AppRelease?, current: String): Boolean = found == null || !isNewer(found.version, current)

    /** 两边查到的里版本大的；同版本留先查的那边（它的线路对这台设备更快）。 */
    fun <T> newerOf(first: Pair<AppRelease, T>?, second: Pair<AppRelease, T>?): Pair<AppRelease, T>? = when {
        first == null -> second
        second == null -> first
        compareVersions(second.first.version, first.first.version) > 0 -> second
        else -> first
    }

    /**
     * 发布列表里版本号最大的 Android 正式版。[full] 是否完整版（内置模型），[abis] 设备支持的架构，按偏好排序；
     * 安装包按这两项挑，找不到时退到 universal，再没有就只给发布页。同架构的另一种版本放在 [AppRelease.otherEdition]，
     * 用户想换（完整版换轻量版省空间，或反过来）时可以改下它。
     * 给了 [current]（现在装的版本）时，[AppRelease.notes] 收齐比它新、到最新这一版为止的各版说明，让用户更新前先看改了什么。
     */
    fun latest(releasesJson: String, full: Boolean, abis: List<String>, current: String? = null): AppRelease? {
        val releases = json.parseToJsonElement(releasesJson) as? JsonArray ?: return null
        val parsed = releases.mapNotNull { (it as? JsonObject)?.let { release -> parseRelease(release, full, abis) } }
        val newest = parsed.maxWithOrNull { a, b -> compareVersions(a.version, b.version) } ?: return null
        if (current == null) return newest
        val notes = parsed
            .filter { isNewer(it.version, current) && compareVersions(it.version, newest.version) <= 0 }
            .flatMap { it.notes }
            .distinctBy { it.version }
            .sortedWith { a, b -> compareVersions(b.version, a.version) }
        return newest.copy(notes = notes)
    }

    private fun parseRelease(release: JsonObject, full: Boolean, abis: List<String>): AppRelease? {
        if (release.flag("draft") || release.flag("prerelease")) return null
        val tag = release.text("tag_name") ?: return null
        val version = androidTag.find(tag)?.groupValues?.get(1) ?: return null
        val page = "$RELEASES_PAGE/tag/$tag"
        val assets = runCatching { release["assets"]?.jsonArray }.getOrNull().orEmpty()
            .mapNotNull { it as? JsonObject }
            .mapNotNull { asset ->
                val name = asset.text("name") ?: return@mapNotNull null
                val match = apkName.find(name) ?: return@mapNotNull null
                if (match.groupValues[1] != version) return@mapNotNull null
                val url = "$RELEASES_PAGE/download/$tag/$name"
                if (asset.text("browser_download_url") != url) return@mapNotNull null
                val sha = asset.text("digest")?.takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:")?.lowercase()
                Triple(match.groupValues[2] == "-full", match.groupValues[3], AppReleaseAsset(name, url, asset.number("size") ?: 0L, sha))
            }
        fun pick(edition: Boolean): AppReleaseAsset? = (abis + "universal").firstNotNullOfOrNull { abi ->
            assets.firstOrNull { it.first == edition && it.second == abi }?.third
        }
        val note = release.text("body")?.trim()?.takeIf { it.isNotEmpty() }?.let { ReleaseNote(version, it) }
        return AppRelease(version, tag, page, pick(full), listOfNotNull(note), pick(!full))
    }

    private fun JsonObject.text(key: String): String? =
        runCatching { this[key]?.jsonPrimitive?.contentOrNull }.getOrNull()

    private fun JsonObject.flag(key: String): Boolean =
        runCatching { this[key]?.jsonPrimitive?.booleanOrNull }.getOrNull() ?: false

    private fun JsonObject.number(key: String): Long? =
        runCatching { this[key]?.jsonPrimitive?.longOrNull }.getOrNull()

    /** 下载目录里留下的安装包名对应的版本；用来清掉已经装上的旧包。 */
    fun versionOfApk(fileName: String): String? =
        apkName.matchEntire(fileName.removeSuffix(".part"))?.groupValues?.get(1)
}
