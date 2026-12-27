package com.github.kr328.clash.update

import java.io.File
import java.security.MessageDigest

// Pure update logic (version comparison, SHA-256 verification, state machine) so it can be
// unit-tested on the JVM without Android/network.

enum class UpdatePhase {
    Idle,
    Checking,
    UpToDate,
    Available,
    NeedsPermission,
    Downloading,
    Verifying,
    ReadyToInstall,
    Failed,
}

enum class UpdateError {
    Network,
    Parse,
    Unsupported,
    Download,
    SizeMismatch,
    ChecksumMismatch,
    SignatureMismatch,
    InstallLaunch,
    Storage,
    Cancelled,
}

data class UpdateState(
    val phase: UpdatePhase = UpdatePhase.Idle,
    val currentVersionCode: Int = 0,
    val currentVersionName: String = "",
    val manifest: UpdateManifest? = null,
    val progress: Int? = null,
    val error: UpdateError? = null,
    val errorDetail: String = "",
    val apkPath: String = "",
)

enum class VerifyFailure {
    None,
    Missing,
    SizeMismatch,
    ChecksumMismatch,
}

data class VerifyOutcome(
    val ok: Boolean,
    val failure: VerifyFailure,
    val actualSize: Long = 0,
    val actualSha256: String = "",
)

object UpdateLogic {
    fun isUpdateAvailable(currentVersionCode: Int, manifest: UpdateManifest): Boolean =
        manifest.versionCode > currentVersionCode

    /**
     * APK URL: use the explicit `apkUrl` from the manifest when present, otherwise resolve it
     * next to the manifest URL (works for `.../releases/latest/download/latest-android.json`
     * and for a local test server directory).
     */
    fun resolveApkUrl(manifestUrl: String, manifest: UpdateManifest): String {
        if (manifest.apkUrl.isNotBlank()) return manifest.apkUrl
        val dir = manifestUrl.substringBeforeLast('/', missingDelimiterValue = "")
        return if (dir.isEmpty()) manifest.apk else "$dir/${manifest.apk}"
    }

    /**
     * True when an already verified APK (from a previous download) can be reused after a re-check:
     * the manifest still describes the same version/hash and the file on disk still matches the
     * declared size. Avoids re-downloading an APK that was already verified in this process.
     */
    fun canReuseVerifiedApk(
        apkPath: String,
        previousManifest: UpdateManifest?,
        manifest: UpdateManifest,
        actualSize: Long,
        exists: Boolean,
    ): Boolean =
        apkPath.isNotBlank() && exists && previousManifest != null &&
            previousManifest.versionCode == manifest.versionCode &&
            previousManifest.sha256 == manifest.sha256 &&
            (manifest.size <= 0 || actualSize == manifest.size)

    fun isSha256Hex(value: String): Boolean =
        value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

    fun sha256Hex(data: ByteArray): String = toHex(MessageDigest.getInstance("SHA-256").digest(data))

    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return toHex(digest.digest())
    }

    private fun toHex(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val value = b.toInt() and 0xff
            out.append("0123456789abcdef"[value ushr 4])
            out.append("0123456789abcdef"[value and 0x0f])
        }
        return out.toString()
    }

    /**
     * Verifies a completely downloaded file before it may be renamed/installed.
     * Size (when > 0) and SHA-256 must both match; partial files must never pass.
     */
    fun verifyDownloadedFile(file: File, expectedSha256: String, expectedSize: Long): VerifyOutcome {
        if (!file.isFile) return VerifyOutcome(false, VerifyFailure.Missing)
        val actualSize = file.length()
        if (expectedSize > 0 && actualSize != expectedSize) {
            return VerifyOutcome(false, VerifyFailure.SizeMismatch, actualSize)
        }
        val actualSha256 = try {
            sha256Hex(file)
        } catch (e: Exception) {
            return VerifyOutcome(false, VerifyFailure.Missing, actualSize)
        }
        val expected = expectedSha256.trim().lowercase()
        if (!isSha256Hex(expected) || actualSha256 != expected) {
            return VerifyOutcome(false, VerifyFailure.ChecksumMismatch, actualSize, actualSha256)
        }
        return VerifyOutcome(true, VerifyFailure.None, actualSize, actualSha256)
    }
}

sealed class UpdateEvent {
    object CheckStarted : UpdateEvent()
    data class CheckSucceeded(val manifest: UpdateManifest, val available: Boolean) : UpdateEvent()
    data class CheckFailed(val error: UpdateError, val detail: String) : UpdateEvent()
    object DownloadStarted : UpdateEvent()
    data class DownloadProgress(val percent: Int) : UpdateEvent()
    object Verifying : UpdateEvent()
    data class Verified(val apkPath: String) : UpdateEvent()
    data class DownloadFailed(val error: UpdateError, val detail: String) : UpdateEvent()
    object InstallNeedsPermission : UpdateEvent()
    object InstallRefusedSignature : UpdateEvent()
    data class InstallLaunchFailed(val detail: String) : UpdateEvent()
    object InstallerLaunched : UpdateEvent()
    object Cancelled : UpdateEvent()
}

/** Pure state transitions for the in-app updater. */
fun reduceUpdateState(state: UpdateState, event: UpdateEvent): UpdateState = when (event) {
    UpdateEvent.CheckStarted -> state.copy(
        phase = UpdatePhase.Checking,
        progress = null,
        error = null,
        errorDetail = "",
    )

    is UpdateEvent.CheckSucceeded -> if (event.available) state.copy(
        phase = UpdatePhase.Available,
        manifest = event.manifest,
        progress = null,
        error = null,
        errorDetail = "",
        apkPath = "",
    ) else state.copy(
        phase = UpdatePhase.UpToDate,
        manifest = event.manifest,
        progress = null,
        error = null,
        errorDetail = "",
        apkPath = "",
    )

    is UpdateEvent.CheckFailed -> state.copy(
        phase = UpdatePhase.Failed,
        progress = null,
        error = event.error,
        errorDetail = event.detail,
    )

    UpdateEvent.DownloadStarted -> state.copy(
        phase = UpdatePhase.Downloading,
        progress = 0,
        error = null,
        errorDetail = "",
        apkPath = "",
    )

    is UpdateEvent.DownloadProgress -> state.copy(
        phase = UpdatePhase.Downloading,
        progress = event.percent.coerceIn(0, 100),
    )

    UpdateEvent.Verifying -> state.copy(
        phase = UpdatePhase.Verifying,
        progress = null,
    )

    is UpdateEvent.Verified -> state.copy(
        phase = UpdatePhase.ReadyToInstall,
        progress = null,
        error = null,
        errorDetail = "",
        apkPath = event.apkPath,
    )

    is UpdateEvent.DownloadFailed -> state.copy(
        phase = UpdatePhase.Failed,
        progress = null,
        error = event.error,
        errorDetail = event.detail,
    )

    UpdateEvent.InstallNeedsPermission -> state.copy(
        phase = UpdatePhase.NeedsPermission,
        progress = null,
        error = null,
        errorDetail = "",
    )

    UpdateEvent.InstallRefusedSignature -> state.copy(
        phase = UpdatePhase.Failed,
        progress = null,
        error = UpdateError.SignatureMismatch,
        errorDetail = "",
    )

    is UpdateEvent.InstallLaunchFailed -> state.copy(
        phase = UpdatePhase.Failed,
        progress = null,
        error = UpdateError.InstallLaunch,
        errorDetail = event.detail,
    )

    UpdateEvent.InstallerLaunched -> state.copy(
        phase = UpdatePhase.ReadyToInstall,
        progress = null,
        error = null,
        errorDetail = "",
    )

    UpdateEvent.Cancelled -> state.copy(
        phase = if (state.manifest != null) UpdatePhase.Available else UpdatePhase.Idle,
        progress = null,
        error = UpdateError.Cancelled,
        errorDetail = "",
        apkPath = "",
    )
}
