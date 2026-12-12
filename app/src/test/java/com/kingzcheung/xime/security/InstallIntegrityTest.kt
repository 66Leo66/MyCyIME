package com.kingzcheung.xime.security

import org.junit.Assert.assertEquals
import org.junit.Test

class InstallIntegrityTest {

    private val official = InstallIntegrity.OFFICIAL_CERTS.first()
    private val other = "0".repeat(64)

    @Test fun onlyForkSigningLineageIsRecognized() {
        assertEquals("https://github.com/66Leo66/MyCyIME/releases", InstallIntegrity.DOWNLOAD_URL)
        assertEquals(InstallIntegrity.Result.FOREIGN, InstallIntegrity.classify(
            listOf("e0d419cbfc7715e0be5bd98e7e5a26ab7d147a67b15d0961797197e6c76c05e2"), emptyList()))
    }

    @Test
    fun authorKeyIsOfficial() {
        assertEquals(InstallIntegrity.Result.OFFICIAL, InstallIntegrity.classify(listOf(official), listOf(official)))
        assertEquals(InstallIntegrity.Result.OFFICIAL, InstallIntegrity.classify(listOf(official.uppercase()), emptyList()))
    }

    @Test
    fun resignedPackageIsForeign() {
        assertEquals(InstallIntegrity.Result.FOREIGN, InstallIntegrity.classify(listOf(other), listOf(other)))
    }

    @Test
    fun extraSignerNextToAuthorKeyIsForeign() {
        assertEquals(InstallIntegrity.Result.FOREIGN, InstallIntegrity.classify(listOf(official, other), emptyList()))
    }

    @Test
    fun rotatedFromAuthorKeyIsOfficial() {
        assertEquals(InstallIntegrity.Result.OFFICIAL, InstallIntegrity.classify(listOf(other), listOf(official, other)))
    }

    @Test
    fun unreadableSignatureDoesNotWarn() {
        assertEquals(InstallIntegrity.Result.UNKNOWN, InstallIntegrity.classify(emptyList(), emptyList()))
    }
}
