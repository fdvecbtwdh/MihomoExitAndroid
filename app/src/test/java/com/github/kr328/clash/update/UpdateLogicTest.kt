package com.github.kr328.clash.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class UpdateLogicTest {
    private val shaAbc = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    private val shaEmpty = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"

    private fun manifestJson(
        versionCode: Int = 211042,
        versionName: String = "2.11.39-build.3",
        apk: String = "mihomoexit-android-2.11.39-build.3.apk",
        apkUrl: String = "https://example.com/releases/download/android-v2.11.39-build.3/mihomoexit-android-2.11.39-build.3.apk",
        size: Long = 3,
        sha256: String = shaAbc,
        minSdk: Int = 21,
        changelog: String = "- fix things\n- improve stuff",
    ): String = """
        {
          "versionCode": $versionCode,
          "versionName": "$versionName",
          "tag": "android-v$versionName",
          "apk": "$apk",
          "apkUrl": "$apkUrl",
          "size": $size,
          "sha256": "$sha256",
          "minSdk": $minSdk,
          "commit": "deadbeef",
          "runUrl": "https://example.com/run/1",
          "publishedAt": "2026-12-27T00:00:00Z",
          "changelog": "$changelog",
          "unknownField": {"ignored": true}
        }
    """.trimIndent()

    @Test
    fun parsesValidManifest() {
        val manifest = UpdateManifestParser.parse(manifestJson(sha256 = shaAbc.uppercase()))
        assertEquals(211042, manifest.versionCode)
        assertEquals("2.11.39-build.3", manifest.versionName)
        assertEquals("mihomoexit-android-2.11.39-build.3.apk", manifest.apk)
        assertEquals(3L, manifest.size)
        assertEquals(shaAbc, manifest.sha256) // normalized to lowercase
        assertEquals(21, manifest.minSdk)
        assertTrue(manifest.changelog.contains("fix things"))
        assertEquals("deadbeef", manifest.commit)
    }

    @Test
    fun acceptsManifestWithoutApkUrlAndWithoutChangelog() {
        val json = """{"versionCode": 1, "versionName": "x", "apk": "a.apk", "sha256": "$shaEmpty"}"""
        val manifest = UpdateManifestParser.parse(json)
        assertEquals("", manifest.apkUrl)
        assertEquals("", manifest.changelog)
        assertEquals(0L, manifest.size)
    }

    @Test
    fun rejectsInvalidManifests() {
        fun fails(text: String) {
            try {
                UpdateManifestParser.parse(text)
                throw AssertionError("expected UpdateManifestException for: $text")
            } catch (e: UpdateManifestException) {
                // expected
            }
        }
        fails("")
        fails("not json")
        fails(manifestJson(versionCode = 0))
        fails(manifestJson(versionCode = -5))
        fails(manifestJson(versionName = " "))
        fails(manifestJson(sha256 = "abc"))
        fails(manifestJson(sha256 = "z".repeat(64)))
        fails(manifestJson(size = -1))
        fails(manifestJson(apk = "../evil.apk"))
        fails(manifestJson(apk = "sub/dir.apk"))
        fails(manifestJson(apk = "evil..apk"))
        fails(manifestJson(apk = ".hidden.apk"))
        fails(manifestJson(apk = "no-extension.bin"))
        fails(manifestJson(apkUrl = "ftp://example.com/a.apk"))
        fails(manifestJson(apkUrl = "javascript:alert(1)"))
        fails(manifestJson(minSdk = 0))
    }

    @Test
    fun comparesVersionCodesMonotonically() {
        val manifest = UpdateManifestParser.parse(manifestJson(versionCode = 211042))
        assertTrue(UpdateLogic.isUpdateAvailable(211041, manifest))
        assertFalse(UpdateLogic.isUpdateAvailable(211042, manifest))
        assertFalse(UpdateLogic.isUpdateAvailable(211043, manifest))
    }

    @Test
    fun resolvesApkUrlWithFallbackNextToManifest() {
        val withUrl = UpdateManifestParser.parse(manifestJson())
        assertEquals(withUrl.apkUrl, UpdateLogic.resolveApkUrl("https://example.com/x/latest-android.json", withUrl))

        val noUrl = UpdateManifestParser.parse(
            """{"versionCode": 2, "versionName": "v2", "apk": "new.apk", "sha256": "$shaEmpty"}"""
        )
        assertEquals(
            "https://github.com/fdvecbtwdh/MihomoExitAndroid/releases/latest/download/new.apk",
            UpdateLogic.resolveApkUrl(
                "https://github.com/fdvecbtwdh/MihomoExitAndroid/releases/latest/download/latest-android.json",
                noUrl
            )
        )
        assertEquals(
            "http://10.0.2.2:18080/new.apk",
            UpdateLogic.resolveApkUrl("http://10.0.2.2:18080/latest-android.json", noUrl)
        )
        assertEquals("new.apk", UpdateLogic.resolveApkUrl("latest-android.json", noUrl))
    }

    @Test
    fun computesSha256() {
        assertEquals(shaEmpty, UpdateLogic.sha256Hex(ByteArray(0)))
        assertEquals(shaAbc, UpdateLogic.sha256Hex("abc".toByteArray()))
        assertTrue(UpdateLogic.isSha256Hex(shaAbc))
        assertTrue(UpdateLogic.isSha256Hex(shaAbc.uppercase()))
        assertFalse(UpdateLogic.isSha256Hex("abc"))
        assertFalse(UpdateLogic.isSha256Hex("g".repeat(64)))
    }

    private fun tempFile(content: ByteArray): File =
        File.createTempFile("update-test", ".apk").apply {
            writeBytes(content)
            deleteOnExit()
        }

    @Test
    fun verifiesDownloadedFileSizeAndChecksum() {
        val ok = UpdateLogic.verifyDownloadedFile(tempFile("abc".toByteArray()), shaAbc, 3)
        assertTrue(ok.ok)
        assertEquals(VerifyFailure.None, ok.failure)

        val wrongSize = UpdateLogic.verifyDownloadedFile(tempFile("ab".toByteArray()), shaAbc, 3)
        assertFalse(wrongSize.ok)
        assertEquals(VerifyFailure.SizeMismatch, wrongSize.failure)

        val wrongSha = UpdateLogic.verifyDownloadedFile(tempFile("abd".toByteArray()), shaAbc, 3)
        assertFalse(wrongSha.ok)
        assertEquals(VerifyFailure.ChecksumMismatch, wrongSha.failure)

        // Partial file (truncated download) must never verify.
        val partial = UpdateLogic.verifyDownloadedFile(tempFile("ab".toByteArray()), shaAbc, 0)
        assertFalse(partial.ok)
        assertEquals(VerifyFailure.ChecksumMismatch, partial.failure)

        val missing = UpdateLogic.verifyDownloadedFile(File("Z:/definitely/missing/file.apk"), shaAbc, 3)
        assertFalse(missing.ok)
        assertEquals(VerifyFailure.Missing, missing.failure)

        // Invalid expected hash rejects even an otherwise matching file.
        val invalidExpected = UpdateLogic.verifyDownloadedFile(tempFile("abc".toByteArray()), "not-a-hash", 0)
        assertFalse(invalidExpected.ok)
        assertEquals(VerifyFailure.ChecksumMismatch, invalidExpected.failure)
    }

    @Test
    fun stateMachineCheckTransitions() {
        val start = UpdateState(currentVersionCode = 211040, currentVersionName = "2.11.39-build.1")
        val checking = reduceUpdateState(start, UpdateEvent.CheckStarted)
        assertEquals(UpdatePhase.Checking, checking.phase)
        assertNull(checking.progress)

        val manifest = UpdateManifestParser.parse(manifestJson())
        val available = reduceUpdateState(checking, UpdateEvent.CheckSucceeded(manifest, available = true))
        assertEquals(UpdatePhase.Available, available.phase)
        assertEquals(manifest, available.manifest)

        val upToDate = reduceUpdateState(
            checking,
            UpdateEvent.CheckSucceeded(manifest, available = false)
        )
        assertEquals(UpdatePhase.UpToDate, upToDate.phase)
        assertEquals(manifest, upToDate.manifest)

        val failed = reduceUpdateState(checking, UpdateEvent.CheckFailed(UpdateError.Parse, "bad json"))
        assertEquals(UpdatePhase.Failed, failed.phase)
        assertEquals(UpdateError.Parse, failed.error)
        assertEquals("bad json", failed.errorDetail)
    }

    @Test
    fun stateMachineDownloadVerifyInstallTransitions() {
        val manifest = UpdateManifestParser.parse(manifestJson())
        val available = UpdateState(
            phase = UpdatePhase.Available,
            manifest = manifest,
            error = UpdateError.Cancelled,
        )

        val started = reduceUpdateState(available, UpdateEvent.DownloadStarted)
        assertEquals(UpdatePhase.Downloading, started.phase)
        assertEquals(0, started.progress)
        assertNull(started.error)

        assertEquals(42, reduceUpdateState(started, UpdateEvent.DownloadProgress(42)).progress)
        assertEquals(100, reduceUpdateState(started, UpdateEvent.DownloadProgress(250)).progress)
        assertEquals(0, reduceUpdateState(started, UpdateEvent.DownloadProgress(-10)).progress)

        val verifying = reduceUpdateState(started, UpdateEvent.Verifying)
        assertEquals(UpdatePhase.Verifying, verifying.phase)
        assertNull(verifying.progress)

        val verified = reduceUpdateState(verifying, UpdateEvent.Verified("/tmp/update.apk"))
        assertEquals(UpdatePhase.ReadyToInstall, verified.phase)
        assertEquals("/tmp/update.apk", verified.apkPath)

        val needsPermission = reduceUpdateState(verified, UpdateEvent.InstallNeedsPermission)
        assertEquals(UpdatePhase.NeedsPermission, needsPermission.phase)
        assertEquals("/tmp/update.apk", needsPermission.apkPath)

        val launched = reduceUpdateState(needsPermission, UpdateEvent.InstallerLaunched)
        assertEquals(UpdatePhase.ReadyToInstall, launched.phase)
        assertNull(launched.error)

        val signatureRefused = reduceUpdateState(verified, UpdateEvent.InstallRefusedSignature)
        assertEquals(UpdatePhase.Failed, signatureRefused.phase)
        assertEquals(UpdateError.SignatureMismatch, signatureRefused.error)

        val launchFailed = reduceUpdateState(verified, UpdateEvent.InstallLaunchFailed("no activity"))
        assertEquals(UpdateError.InstallLaunch, launchFailed.error)

        val checksumFailed = reduceUpdateState(
            started,
            UpdateEvent.DownloadFailed(UpdateError.ChecksumMismatch, "expected a got b")
        )
        assertEquals(UpdatePhase.Failed, checksumFailed.phase)
        assertEquals(UpdateError.ChecksumMismatch, checksumFailed.error)
        assertNull(checksumFailed.progress)

        // Cancelling a download returns to "available" (retry possible) and drops progress.
        val cancelled = reduceUpdateState(started, UpdateEvent.Cancelled)
        assertEquals(UpdatePhase.Available, cancelled.phase)
        assertEquals(UpdateError.Cancelled, cancelled.error)
        assertNull(cancelled.progress)
        assertEquals(manifest, cancelled.manifest)

        // Cancelling without a known manifest falls back to idle.
        val cancelledIdle = reduceUpdateState(UpdateState(), UpdateEvent.Cancelled)
        assertEquals(UpdatePhase.Idle, cancelledIdle.phase)
        assertEquals(UpdateError.Cancelled, cancelledIdle.error)
    }

    @Test
    fun reusesVerifiedApkOnlyWhenManifestAndFileStillMatch() {
        val manifest = UpdateManifestParser.parse(manifestJson(size = 3, sha256 = shaAbc))
        val path = "/tmp/update.apk"

        assertTrue(UpdateLogic.canReuseVerifiedApk(path, manifest, manifest, actualSize = 3, exists = true))
        // Different size on disk (file truncated/replaced) -> must not reuse.
        assertFalse(UpdateLogic.canReuseVerifiedApk(path, manifest, manifest, actualSize = 2, exists = true))
        // Missing file -> must not reuse.
        assertFalse(UpdateLogic.canReuseVerifiedApk(path, manifest, manifest, actualSize = 3, exists = false))
        // No previously verified path -> must not reuse.
        assertFalse(UpdateLogic.canReuseVerifiedApk("", manifest, manifest, actualSize = 3, exists = true))
        // No previous manifest -> must not reuse.
        assertFalse(UpdateLogic.canReuseVerifiedApk(path, null, manifest, actualSize = 3, exists = true))
        // Manifest changed (new build) -> must not reuse.
        val newer = UpdateManifestParser.parse(manifestJson(versionCode = 211043, sha256 = shaAbc))
        assertFalse(UpdateLogic.canReuseVerifiedApk(path, manifest, newer, actualSize = 3, exists = true))
        // Same version but different sha256 -> must not reuse.
        val otherHash = UpdateManifestParser.parse(manifestJson(versionCode = 211042, sha256 = shaEmpty))
        assertFalse(UpdateLogic.canReuseVerifiedApk(path, manifest, otherHash, actualSize = 3, exists = true))
        // size == 0 in manifest means "size not checked".
        val noSize = UpdateManifestParser.parse(manifestJson(size = 0, sha256 = shaAbc))
        assertTrue(UpdateLogic.canReuseVerifiedApk(path, noSize, noSize, actualSize = 12345, exists = true))
    }
}
