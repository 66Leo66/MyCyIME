package com.kingzcheung.xime.rime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RimeColdStartFastPathTest {
    private fun healthy(
        deploymentDone: Boolean = true,
        storedHashNotEmpty: Boolean = true,
        apkStamp: String = "20261627:1766000000000",
        deployedApkStamp: String = "20261627:1766000000000",
        osFingerprint: String = "samsung/e3qzcx/e3q:16/BP2A/1",
        deployedOsFingerprint: String = "samsung/e3qzcx/e3q:16/BP2A/1",
        defaultCustomMigrated: Boolean = true,
        hasInstallMarker: Boolean = false,
        activeBuildHealthy: Boolean = true,
        hasRequiredArtifacts: Boolean = true,
        compiledCoversEnabled: Boolean = true,
        changedSinceHash: String = "none",
        cellDictPending: Boolean = false,
        candidateModelPending: Boolean = false,
        japaneseDictPending: Boolean = false,
    ): Boolean = RimeConfigHelper.shouldUseColdStartFastPath(
        deploymentDone = deploymentDone,
        storedHashNotEmpty = storedHashNotEmpty,
        apkStamp = apkStamp,
        deployedApkStamp = deployedApkStamp,
        osFingerprint = osFingerprint,
        deployedOsFingerprint = deployedOsFingerprint,
        defaultCustomMigrated = defaultCustomMigrated,
        hasInstallMarker = hasInstallMarker,
        activeBuildHealthy = activeBuildHealthy,
        hasRequiredArtifacts = hasRequiredArtifacts,
        compiledCoversEnabled = compiledCoversEnabled,
        changedSinceHash = changedSinceHash,
        cellDictPending = cellDictPending,
        candidateModelPending = candidateModelPending,
        japaneseDictPending = japaneseDictPending,
    )

    @Test fun allowsFastPathWhenAllInvariantsHold() {
        assertTrue(healthy())
    }

    @Test fun blocksFastPathOnApkOrOsUpdateOrPendingMigration() {
        assertFalse(healthy(apkStamp = "20261628:1766000099999"))
        assertFalse(healthy(apkStamp = ""))
        assertFalse(healthy(deployedApkStamp = ""))
        assertFalse(healthy(osFingerprint = "samsung/e3qzcx/e3q:16/BP2A/2"))
        assertFalse(healthy(deployedOsFingerprint = ""))
        assertFalse(healthy(defaultCustomMigrated = false))
    }

    @Test fun blocksFastPathWhenDeploymentIncompleteOrDirty() {
        assertFalse(healthy(deploymentDone = false))
        assertFalse(healthy(storedHashNotEmpty = false))
        assertFalse(healthy(hasInstallMarker = true))
        assertFalse(healthy(activeBuildHealthy = false))
        assertFalse(healthy(hasRequiredArtifacts = false))
        assertFalse(healthy(compiledCoversEnabled = false))
        assertFalse(healthy(changedSinceHash = "default.custom.yaml"))
        assertFalse(healthy(changedSinceHash = "unknown"))
    }

    @Test fun blocksFastPathWhenDictionariesOrModelsArePendingInstall() {
        assertFalse(healthy(cellDictPending = true))
        assertFalse(healthy(candidateModelPending = true))
        assertFalse(healthy(japaneseDictPending = true))
    }
}
