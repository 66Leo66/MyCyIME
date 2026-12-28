package com.kingzcheung.xime.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateCatalogTest {

    private fun asset(name: String, size: Long = 100, digest: String? = "sha256:ABCDEF") =
        """{"name":"$name","size":$size,"browser_download_url":"https://github.com/66Leo66/MyCyIME/releases/download/x/$name"${digest?.let { ",\"digest\":\"$it\"" } ?: ""}}"""

    private fun release(tag: String, vararg assets: String, draft: Boolean = false, prerelease: Boolean = false) =
        """{"tag_name":"$tag","draft":$draft,"prerelease":$prerelease,"html_url":"https://github.com/66Leo66/MyCyIME/releases/tag/$tag","assets":[${assets.joinToString(",").replace("/download/x/", "/download/$tag/")}]}"""

    @Test fun forkVersionsAreComparedNumericallyAndOnlyExactForkApksAreOffered() {
        val apk = "MyCyIME-1.16.11.10-arm64-v8a.apk"
        val list = "[" + release("v1.16.11.9") + "," + release("v1.16.11.10",
            asset("CyIME-1.16.11.10-arm64-v8a.apk"), asset("MyCyIME-1.16.11.9-arm64-v8a.apk"), asset(apk)) + "]"
        val result = AppUpdateCatalog.latest(list, false, listOf("arm64-v8a"), "1.16.11.9")!!
        assertEquals("1.16.11.10", result.version)
        assertEquals("https://github.com/66Leo66/MyCyIME/releases/download/v1.16.11.10/$apk", result.asset!!.url)
        assertEquals("1.16.11.10", AppUpdateCatalog.versionOfApk("$apk.part"))
        assertNull(AppUpdateCatalog.latest(list.replace("66Leo66/MyCyIME", "Cyletix/CyIME"), false, listOf("arm64-v8a"))!!.asset)
    }

    // Same mix as the real list: a draft, a Windows release, the models release and older Android releases.
    private val releases = "[" + listOf(
        release("1.15.6", asset("MyCyIME-1.15.6-arm64-v8a.apk"), asset("MyCyIME-1.15.6-full-arm64-v8a.apk"), draft = true),
        release("windows-2026.10.30", asset("MyCyIME-Windows-Setup-2026.10.30-258D9681.exe")),
        release("1.14.156", asset("MyCyIME-1.14.156-arm64-v8a.apk", 121031364), asset("MyCyIME-1.14.156-full-arm64-v8a.apk", 708584112)),
        release("models", asset("cyime_gloss-v12.tsv")),
        release("1.14.72", asset("MyCyIME-1.14.72-arm64-v8a.apk"), asset("MyCyIME-1.14.73-full-arm64-v8a.apk")),
        release("1.20.0", asset("MyCyIME-1.20.0-arm64-v8a.apk"), prerelease = true),
    ).joinToString(",") + "]"

    @Test
    fun picksNewestPublishedAndroidRelease() {
        val latest = AppUpdateCatalog.latest(releases, full = false, abis = listOf("arm64-v8a", "armeabi-v7a"))!!
        assertEquals("1.14.156", latest.version)
        assertEquals("MyCyIME-1.14.156-arm64-v8a.apk", latest.asset!!.name)
        assertEquals(121031364L, latest.asset!!.sizeBytes)
        assertEquals("abcdef", latest.asset!!.sha256)
        assertEquals("https://github.com/66Leo66/MyCyIME/releases/tag/1.14.156", latest.pageUrl)
    }

    @Test
    fun fullEditionGetsFullApk() {
        val latest = AppUpdateCatalog.latest(releases, full = true, abis = listOf("arm64-v8a"))!!
        assertEquals("MyCyIME-1.14.156-full-arm64-v8a.apk", latest.asset!!.name)
    }

    @Test
    fun otherEditionIsOfferedForTheSameAbi() {
        // 1.15.109 的真实资产：轻量 arm64、32 位、完整 arm64。
        val list = "[" + release("1.15.109", asset("MyCyIME-1.15.109-arm64-v8a.apk", 78303167),
            asset("MyCyIME-1.15.109-armeabi-v7a.apk", 75404995), asset("MyCyIME-1.15.109-full-arm64-v8a.apk", 520304978)) + "]"
        val full = AppUpdateCatalog.latest(list, full = true, abis = listOf("arm64-v8a", "armeabi-v7a", "armeabi"))!!
        assertEquals("MyCyIME-1.15.109-full-arm64-v8a.apk", full.asset!!.name)
        assertEquals("MyCyIME-1.15.109-arm64-v8a.apk", full.otherEdition!!.name)
        assertTrue(AppUpdateCatalog.isFullEdition(full.asset!!))
        assertFalse(AppUpdateCatalog.isFullEdition(full.otherEdition!!))
        val switched = full.switchEdition()
        assertEquals("MyCyIME-1.15.109-arm64-v8a.apk", switched.asset!!.name)
        assertEquals(78303167L, switched.asset!!.sizeBytes)
        assertEquals(full, switched.switchEdition())

        val lite = AppUpdateCatalog.latest(list, full = false, abis = listOf("arm64-v8a", "armeabi-v7a", "armeabi"))!!
        assertEquals("MyCyIME-1.15.109-arm64-v8a.apk", lite.asset!!.name)
        assertEquals("MyCyIME-1.15.109-full-arm64-v8a.apk", lite.otherEdition!!.name)

        // 32 位设备：只有轻量 32 位包，没有另一种可换。
        val armv7 = AppUpdateCatalog.latest(list, full = false, abis = listOf("armeabi-v7a", "armeabi"))!!
        assertEquals("MyCyIME-1.15.109-armeabi-v7a.apk", armv7.asset!!.name)
        assertNull(armv7.otherEdition)
    }

    @Test
    fun noMatchingAbiLeavesOnlyThePage() {
        val latest = AppUpdateCatalog.latest(releases, full = false, abis = listOf("x86_64"))!!
        assertEquals("1.14.156", latest.version)
        assertNull(latest.asset)
    }

    @Test
    fun universalIsTheFallback() {
        val list = "[" + release("1.3.12", asset("MyCyIME-1.3.12-arm64-v8a.apk"), asset("MyCyIME-1.3.12-universal.apk")) + "]"
        assertEquals("MyCyIME-1.3.12-universal.apk", AppUpdateCatalog.latest(list, false, listOf("x86_64"))!!.asset!!.name)
    }

    @Test
    fun debugApksAreNotOffered() {
        val list = "[" + release("1.16.1", asset("MyCyIME-1.16.1-debug-arm64-v8a.apk")) + "]"
        assertNull(AppUpdateCatalog.latest(list, false, listOf("arm64-v8a"))!!.asset)
    }

    @Test
    fun missingDigestStillOffersTheApk() {
        val list = "[" + release("1.16.1", asset("MyCyIME-1.16.1-arm64-v8a.apk", digest = null)) + "]"
        assertNull(AppUpdateCatalog.latest(list, false, listOf("arm64-v8a"))!!.asset!!.sha256)
    }

    @Test
    fun noReleasesAtAll() {
        assertNull(AppUpdateCatalog.latest("[]", false, listOf("arm64-v8a")))
        assertNull(AppUpdateCatalog.latest("""{"message":"Not Found"}""", false, listOf("arm64-v8a")))
    }

    @Test
    fun versionsCompareNumerically() {
        assertTrue(AppUpdateCatalog.isNewer("1.14.156", "1.14.95"))
        assertTrue(AppUpdateCatalog.isNewer("1.15.0", "1.14.156"))
        assertFalse(AppUpdateCatalog.isNewer("1.14.156", "1.15.10"))
        assertFalse(AppUpdateCatalog.isNewer("1.15.10", "1.15.10"))
        assertTrue(AppUpdateCatalog.isNewer("1.15.11", "1.15.10-nightly"))
        assertFalse(AppUpdateCatalog.isNewer("models", "1.0.0"))
    }

    @Test
    fun apkFileVersion() {
        assertEquals("1.14.156", AppUpdateCatalog.versionOfApk("MyCyIME-1.14.156-full-arm64-v8a.apk"))
        assertEquals("1.14.156", AppUpdateCatalog.versionOfApk("MyCyIME-1.14.156-arm64-v8a.apk.part"))
        assertNull(AppUpdateCatalog.versionOfApk("other.apk"))
    }

    @Test
    fun fdroidInstallsAreStoreManaged() {
        assertTrue(AppUpdateCatalog.isStoreInstaller("org.fdroid.fdroid"))
        assertTrue(AppUpdateCatalog.isStoreInstaller("org.fdroid.basic"))
        assertTrue(AppUpdateCatalog.isStoreInstaller("com.looker.droidify"))
        // GitHub 包手动装、adb 装（没有安装来源）、谷歌商店：照旧在应用里检查更新。
        assertFalse(AppUpdateCatalog.isStoreInstaller(null))
        assertFalse(AppUpdateCatalog.isStoreInstaller("com.google.android.packageinstaller"))
        assertFalse(AppUpdateCatalog.isStoreInstaller("com.android.shell"))
    }

    private fun noted(tag: String, body: String?, vararg assets: String, prerelease: Boolean = false) =
        """{"tag_name":"$tag","draft":false,"prerelease":$prerelease,"html_url":"https://github.com/66Leo66/MyCyIME/releases/tag/$tag",""" +
            (body?.let { "\"body\":${kotlinx.serialization.json.JsonPrimitive(it)}," } ?: "") +
            """"assets":[${assets.joinToString(",").replace("/download/x/", "/download/$tag/")}]}"""

    // 1.15.103 has no note, 1.15.104 is a prerelease, the Windows release has its own note.
    private val notedReleases = "[" + listOf(
        noted("1.15.104", "# CyIME 1.15.104\n\n- pre", asset("MyCyIME-1.15.104-arm64-v8a.apk"), prerelease = true),
        noted("windows-2026.11.19", "Windows note"),
        noted("1.15.102", "# CyIME 1.15.102\r\n\r\n- **九键**。修好了。\r\n", asset("MyCyIME-1.15.102-arm64-v8a.apk")),
        noted("1.15.103", null, asset("MyCyIME-1.15.103-arm64-v8a.apk")),
        noted("1.15.101", "# CyIME 1.15.101\n\n- current", asset("MyCyIME-1.15.101-arm64-v8a.apk")),
        noted("1.15.100", "# CyIME 1.15.100\n\n- older", asset("MyCyIME-1.15.100-arm64-v8a.apk")),
    ).joinToString(",") + "]"

    @Test
    fun notesCoverEverySkippedVersionNewestFirst() {
        val latest = AppUpdateCatalog.latest(notedReleases, false, listOf("arm64-v8a"), current = "1.15.100")!!
        assertEquals("1.15.103", latest.version)
        // 1.15.103 has no body; 1.15.104 is a prerelease; 1.15.100 is the installed one.
        assertEquals(listOf("1.15.102", "1.15.101"), latest.notes.map { it.version })
        assertTrue(latest.notes.first().markdown.startsWith("# CyIME 1.15.102"))
    }

    @Test
    fun notesStopAtTheInstalledVersion() {
        val latest = AppUpdateCatalog.latest(notedReleases, false, listOf("arm64-v8a"), current = "1.15.102")!!
        assertTrue(latest.notes.isEmpty())
        assertEquals("1.15.103", latest.version)
    }

    @Test
    fun manifestWithoutBodiesGivesNoNotes() {
        val latest = AppUpdateCatalog.latest(releases, false, listOf("arm64-v8a"), current = "1.14.0")!!
        assertEquals("1.14.156", latest.version)
        assertTrue(latest.notes.isEmpty())
    }

    @Test
    fun noteEntriesWithoutApksDoNotChangeTheOfferedRelease() {
        // Releases without APKs can still contribute intervening notes.
        val manifest = "[" + listOf(
            noted("1.15.102", "# CyIME 1.15.102\n\n- new", asset("MyCyIME-1.15.102-arm64-v8a.apk")),
            noted("1.15.101", "# CyIME 1.15.101\n\n- mid"),
        ).joinToString(",") + "]"
        val latest = AppUpdateCatalog.latest(manifest, false, listOf("arm64-v8a"), current = "1.15.100")!!
        assertEquals("MyCyIME-1.15.102-arm64-v8a.apk", latest.asset!!.name)
        assertEquals(listOf("1.15.102", "1.15.101"), latest.notes.map { it.version })
        assertEquals("1.15.102", AppUpdateCatalog.latest(manifest, false, listOf("arm64-v8a"))!!.version)
    }

    /** A81：先查的魔搭给的是旧版（同步晚了）时要再查 GitHub，取版本大的。 */
    @Test
    fun staleFirstSourceFallsThroughToTheOther() {
        val stale = AppUpdateCatalog.latest("[" + release("1.16.8", asset("CyIME-1.16.8-arm64-v8a.apk")) + "]",
            full = false, abis = listOf("arm64-v8a"))!!
        val fresh = AppUpdateCatalog.latest("[" + release("1.16.11", asset("CyIME-1.16.11-arm64-v8a.apk")) + "]",
            full = false, abis = listOf("arm64-v8a"))!!
        assertTrue(AppUpdateCatalog.needsOtherSource(stale, "1.16.9"))
        assertTrue(AppUpdateCatalog.needsOtherSource(null, "1.16.9"))
        assertFalse(AppUpdateCatalog.needsOtherSource(fresh, "1.16.9"))
        assertEquals("1.16.11", AppUpdateCatalog.newerOf(stale to true, fresh to false)!!.first.version)
        assertEquals(false, AppUpdateCatalog.newerOf(stale to true, fresh to false)!!.second)
        // 同版本留先查的那边
        assertEquals(true, AppUpdateCatalog.newerOf(fresh to true, fresh to false)!!.second)
        assertEquals("1.16.8", AppUpdateCatalog.newerOf(stale to true, null)!!.first.version)
    }
}
