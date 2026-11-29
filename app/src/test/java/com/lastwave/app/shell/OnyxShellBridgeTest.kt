package com.lastwave.app.shell

import com.google.common.truth.Truth.assertThat
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class OnyxShellBridgeTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun createDummyApk(name: String, payloadSeed: String): File {
        val file = tempFolder.newFile(name)
        val rng = java.util.Random(payloadSeed.hashCode().toLong())
        ZipOutputStream(FileOutputStream(file)).use { zos ->
            zos.putNextEntry(ZipEntry("classes.dex"))
            val body = ("dex\n035\u0000" + payloadSeed.repeat(600)).toByteArray(Charsets.UTF_8)
            zos.write(body)
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
            val randomPad = ByteArray(24 * 1024).also { rng.nextBytes(it) }
            zos.write(randomPad)
            zos.closeEntry()
        }
        return file
    }

    @Test
    fun stageAndActivate_locksReadOnlyAndBootsNewPayload() {
        val root = tempFolder.newFolder("onyx_runtime_1")
        val apk = createDummyApk("v1.3.1.apk", "payload-131-")
        val sha = OnyxShellBridge.computeSha256Hex(apk)

        assertThat(OnyxShellBridge.hasValidClassesDex(apk)).isTrue()

        val ok = OnyxShellBridge.stageOrActivatePayloadInRoot(
            root,
            apk,
            "1.3.1",
            sha,
            "https://api.github.com/repos/leothefleo49/Onyx-Music/releases/latest",
            "com.lastwave.app.LastWaveApplication",
            "com.lastwave.app.MainShellActivity",
            true,
        )
        assertThat(ok).isTrue()

        val bootedPath = OnyxShellBridge.initializeForRuntimeRoot(root)
        assertThat(bootedPath).isNotNull()
        assertThat(OnyxShellBridge.isPayloadActive()).isTrue()
        assertThat(OnyxShellBridge.getActiveAppVersion("1.3.0")).isEqualTo("1.3.1")
        assertThat(File(bootedPath!!).canWrite()).isFalse()

        // Confirm healthy boot keeps payload active across subsequent restarts
        OnyxShellBridge.markBootHealthy()
        repeat(4) {
            val pathAgain = OnyxShellBridge.initializeForRuntimeRoot(root)
            assertThat(pathAgain).isNotNull()
            assertThat(OnyxShellBridge.getActiveAppVersion("1.3.0")).isEqualTo("1.3.1")
            OnyxShellBridge.markBootHealthy()
        }
    }

    @Test
    fun crashLoopWatchdog_autoRollsBackToPreviousKnownGoodPayload() {
        val root = tempFolder.newFolder("onyx_runtime_2")

        // 1. Install and confirm healthy v1.3.1
        val apk1 = createDummyApk("v1.3.1.apk", "good-131-")
        val sha1 = OnyxShellBridge.computeSha256Hex(apk1)
        assertThat(
            OnyxShellBridge.stageOrActivatePayloadInRoot(root, apk1, "1.3.1", sha1, "", "", "", true),
        ).isTrue()
        assertThat(OnyxShellBridge.initializeForRuntimeRoot(root)).isNotNull()
        OnyxShellBridge.markBootHealthy()

        // 2. Upgrade to crashing v1.3.2 (saves v1.3.1 into previous/)
        val apk2 = createDummyApk("v1.3.2.apk", "crash-132-")
        val sha2 = OnyxShellBridge.computeSha256Hex(apk2)
        assertThat(
            OnyxShellBridge.stageOrActivatePayloadInRoot(root, apk2, "1.3.2", sha2, "", "", "", true),
        ).isTrue()

        val statusBeforeCrash = OnyxShellBridge.getStatusForRoot(root)
        assertThat(statusBeforeCrash.hasPreviousPayload).isTrue()
        assertThat(statusBeforeCrash.previousPayloadVersion).isEqualTo("1.3.1")

        // 3. Simulate MAX_BOOT_ATTEMPTS (2) failed startups without markBootHealthy()
        assertThat(OnyxShellBridge.initializeForRuntimeRoot(root)).isNotNull()
        assertThat(OnyxShellBridge.getActiveAppVersion("1.3.0")).isEqualTo("1.3.2")
        assertThat(OnyxShellBridge.initializeForRuntimeRoot(root)).isNotNull()
        assertThat(OnyxShellBridge.getActiveAppVersion("1.3.0")).isEqualTo("1.3.2")

        // 4. Third startup automatically quarantines v1.3.2 and rolls back to v1.3.1!
        val rolledBackPath = OnyxShellBridge.initializeForRuntimeRoot(root)
        assertThat(rolledBackPath).isNotNull()
        assertThat(OnyxShellBridge.getActiveAppVersion("1.3.0")).isEqualTo("1.3.1")
        assertThat(OnyxShellBridge.consumeLastRollbackReason()).contains("1.3.2")
    }

    @Test
    fun stagedPayload_promotesAutomaticallyOnNextColdBoot() {
        val root = tempFolder.newFolder("onyx_runtime_3")
        val apk = createDummyApk("v1.4.0.apk", "staged-140-")
        val sha = OnyxShellBridge.computeSha256Hex(apk)

        // Stage while music is playing (activateImmediately = false)
        assertThat(
            OnyxShellBridge.stageOrActivatePayloadInRoot(root, apk, "1.4.0", sha, "", "", "", false),
        ).isTrue()
        val status = OnyxShellBridge.getStatusForRoot(root)
        assertThat(status.hasStagedPayload).isTrue()
        assertThat(status.stagedPayloadVersion).isEqualTo("1.4.0")

        // Next cold boot promotes automatically
        val path = OnyxShellBridge.initializeForRuntimeRoot(root)
        assertThat(path).isNotNull()
        assertThat(OnyxShellBridge.getActiveAppVersion("1.3.0")).isEqualTo("1.4.0")
    }

    @Test
    fun manualRollbackAndResetToBundledShell_workCleanly() {
        val root = tempFolder.newFolder("onyx_runtime_4")
        val apk1 = createDummyApk("v1.3.1.apk", "manual-131-")
        val apk2 = createDummyApk("v1.3.2.apk", "manual-132-")

        OnyxShellBridge.stageOrActivatePayloadInRoot(root, apk1, "1.3.1", OnyxShellBridge.computeSha256Hex(apk1), "", "", "", true)
        OnyxShellBridge.stageOrActivatePayloadInRoot(root, apk2, "1.3.2", OnyxShellBridge.computeSha256Hex(apk2), "", "", "", true)

        assertThat(OnyxShellBridge.rollbackToPreviousPayloadInRoot(root)).isTrue()
        assertThat(OnyxShellBridge.initializeForRuntimeRoot(root)).isNotNull()
        assertThat(OnyxShellBridge.getActiveAppVersion("1.3.0")).isEqualTo("1.3.1")

        OnyxShellBridge.resetToBundledShellInRoot(root)
        assertThat(OnyxShellBridge.initializeForRuntimeRoot(root)).isNull()
        assertThat(OnyxShellBridge.isPayloadActive()).isFalse()
        assertThat(OnyxShellBridge.getActiveAppVersion("1.3.0")).isEqualTo("1.3.0")
    }
}
