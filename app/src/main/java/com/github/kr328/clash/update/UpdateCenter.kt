package com.github.kr328.clash.update

import android.content.Context
import androidx.core.content.pm.PackageInfoCompat
import com.github.kr328.clash.BuildConfig
import com.github.kr328.clash.design.store.UiStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * Process-wide in-app updater:
 *   - checks latest-android.json (GitHub Release asset by default, BuildConfig.UPDATE_MANIFEST_URL)
 *   - compares versionCode (monotonic), downloads the APK to filesDir/updates
 *   - verifies size + SHA-256, checks the APK signing certificate against the installed app
 *   - hands the verified APK to the Android system installer (user confirmation required)
 */
object UpdateCenter {
    private const val USER_AGENT_PREFIX = "MihomoExit"
    private const val MAX_MANIFEST_BYTES = 256 * 1024
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val AUTO_CHECK_INTERVAL_MS = 30 * 60 * 1000L
    private const val MAX_APK_BYTES = 300L * 1024 * 1024

    private class DownloadTooLargeException(message: String) : IOException(message)

    private val installInProgress = java.util.concurrent.atomic.AtomicBoolean(false)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(UpdateState())
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var initialized = false

    private var checkJob: Job? = null
    private var downloadJob: Job? = null

    fun init(context: Context) {
        val ctx = context.applicationContext
        if (initialized && appContext === ctx) return
        appContext = ctx
        val (code, name) = readInstalledVersion(ctx)
        _state.value = UpdateState(currentVersionCode = code, currentVersionName = name)
        // A process killed mid-download leaves a `*.part` behind; drop stale partial files.
        try {
            File(ctx.filesDir, "updates").listFiles()?.forEach { file ->
                if (file.name.endsWith(".part")) deleteQuietly(file)
            }
        } catch (e: Exception) {
            // housekeeping only
        }
        initialized = true
    }

    private fun requireContext(): Context =
        appContext ?: throw IllegalStateException("UpdateCenter not initialized")

    private fun readInstalledVersion(context: Context): Pair<Int, String> {
        return try {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            PackageInfoCompat.getLongVersionCode(info).toInt() to (info.versionName ?: "")
        } catch (e: Exception) {
            (BuildConfig.BASE_VERSION_CODE + BuildConfig.BUILD_NUMBER) to ""
        }
    }

    private fun updatesDir(context: Context): File =
        File(context.filesDir, "updates").apply { mkdirs() }

    private fun isBusy(phase: UpdatePhase): Boolean =
        phase == UpdatePhase.Checking || phase == UpdatePhase.Downloading || phase == UpdatePhase.Verifying

    fun manifestUrl(): String = BuildConfig.UPDATE_MANIFEST_URL

    fun resolveApkUrl(manifest: UpdateManifest): String =
        UpdateLogic.resolveApkUrl(BuildConfig.UPDATE_MANIFEST_URL, manifest)

    /**
     * Checks the manifest; returns the manifest when a newer versionCode is available.
     * Always runs the network/disk work on Dispatchers.IO so callers on the main thread
     * (startup auto-check) do not hit NetworkOnMainThreadException.
     */
    suspend fun checkNow(context: Context): UpdateManifest? = withContext(Dispatchers.IO) {
        init(context)
        val ctx = requireContext()
        val previous = _state.value
        _state.update { reduceUpdateState(it, UpdateEvent.CheckStarted) }
        try {
            val body = httpGetText(manifestUrl())
            val manifest = UpdateManifestParser.parse(body)
            val (currentCode, _) = readInstalledVersion(ctx)
            if (manifest.minSdk > android.os.Build.VERSION.SDK_INT) {
                _state.update {
                    reduceUpdateState(
                        it,
                        UpdateEvent.CheckFailed(
                            UpdateError.Unsupported,
                            "minSdk ${manifest.minSdk} > ${android.os.Build.VERSION.SDK_INT}"
                        )
                    )
                }
                return@withContext null
            }
            if (UpdateLogic.isUpdateAvailable(currentCode, manifest)) {
                _state.update {
                    reduceUpdateState(it, UpdateEvent.CheckSucceeded(manifest, available = true))
                }
                cleanupDownloads(ctx, keep = manifest.apk)
                // Re-checking while a verified APK for the same manifest is still on disk should not
                // force a re-download: restore ReadyToInstall when the file still matches.
                val local = File(updatesDir(ctx), manifest.apk)
                if (UpdateLogic.canReuseVerifiedApk(
                        previous.apkPath,
                        previous.manifest,
                        manifest,
                        local.length(),
                        local.isFile && File(previous.apkPath).isFile,
                    )
                ) {
                    _state.update { reduceUpdateState(it, UpdateEvent.Verified(previous.apkPath)) }
                }
                manifest
            } else {
                _state.update {
                    reduceUpdateState(it, UpdateEvent.CheckSucceeded(manifest, available = false))
                }
                cleanupDownloads(ctx, keep = null)
                null
            }
        } catch (e: UpdateManifestException) {
            _state.update {
                reduceUpdateState(it, UpdateEvent.CheckFailed(UpdateError.Parse, e.message ?: ""))
            }
            null
        } catch (e: IOException) {
            _state.update {
                reduceUpdateState(it, UpdateEvent.CheckFailed(UpdateError.Network, e.message ?: "IO error"))
            }
            null
        } catch (e: Exception) {
            _state.update {
                reduceUpdateState(it, UpdateEvent.CheckFailed(UpdateError.Network, e.message ?: e.javaClass.simpleName))
            }
            null
        }
    }

    /**
     * Startup check: skipped when the user disabled it, when checked recently, or while busy.
     * Returns the manifest when an update is available (caller may show a prompt).
     */
    suspend fun autoCheckIfDue(context: Context): UpdateManifest? {
        val ctx = context.applicationContext
        init(ctx)
        val uiStore = UiStore(ctx)
        if (!uiStore.autoCheckUpdate) return null
        if (isBusy(_state.value.phase)) return null
        val now = System.currentTimeMillis()
        val last = uiStore.autoCheckUpdateLast
        if (last in 1..now && now - last < AUTO_CHECK_INTERVAL_MS) return null
        val manifest = checkNow(ctx)
        // Only remember the attempt when the check actually completed (manifest fetched, whether an
        // update is available or not); a network failure may be retried on the next app start.
        if (_state.value.phase != UpdatePhase.Failed) {
            uiStore.autoCheckUpdateLast = now
        }
        return manifest
    }

    fun triggerCheck(context: Context) {
        val ctx = context.applicationContext
        init(ctx)
        if (isBusy(_state.value.phase)) return
        checkJob?.cancel()
        checkJob = scope.launch {
            checkNow(ctx)
        }
    }

    fun triggerDownload(context: Context) {
        val ctx = context.applicationContext
        init(ctx)
        val current = _state.value
        val manifest = current.manifest ?: return
        if (!UpdateLogic.isUpdateAvailable(current.currentVersionCode, manifest)) return
        if (isBusy(current.phase)) return
        downloadJob?.cancel()
        downloadJob = scope.launch {
            runDownload(ctx, manifest)
        }
    }

    fun cancelDownload() {
        val job = downloadJob
        if (job != null && job.isActive) {
            job.cancel()
        }
    }

    fun triggerInstall(context: Context) {
        val ctx = context.applicationContext
        init(ctx)
        val current = _state.value
        if (current.phase != UpdatePhase.ReadyToInstall && current.phase != UpdatePhase.NeedsPermission) return
        scope.launch { installDownloaded(ctx) }
    }

    /** Called when an activity resumes: continues the install flow after the user granted permission. */
    fun onForegroundResumed(context: Context) {
        val ctx = context.applicationContext
        init(ctx)
        if (_state.value.phase == UpdatePhase.NeedsPermission &&
            UpdateInstaller.canRequestPackageInstalls(ctx)
        ) {
            scope.launch { installDownloaded(ctx) }
        }
    }

    private suspend fun runDownload(context: Context, manifest: UpdateManifest) {
        val dir = updatesDir(context)
        val apkFile = File(dir, manifest.apk)
        val partFile = File(dir, manifest.apk + ".part")
        try {
            _state.update { reduceUpdateState(it, UpdateEvent.DownloadStarted) }
            deleteQuietly(partFile)
            deleteQuietly(apkFile)

            val url = resolveApkUrl(manifest)
            downloadToFile(url, partFile, manifest.size) { bytes, total ->
                if (total > 0) {
                    val percent = ((bytes * 100) / total).toInt().coerceIn(0, 100)
                    _state.update { s ->
                        if (s.phase == UpdatePhase.Downloading && s.progress != percent) {
                            reduceUpdateState(s, UpdateEvent.DownloadProgress(percent))
                        } else {
                            s
                        }
                    }
                }
            }

            _state.update { reduceUpdateState(it, UpdateEvent.Verifying) }
            val outcome = withContext(Dispatchers.IO) {
                UpdateLogic.verifyDownloadedFile(partFile, manifest.sha256, manifest.size)
            }
            if (!outcome.ok) {
                deleteQuietly(partFile)
                val error = when (outcome.failure) {
                    VerifyFailure.SizeMismatch -> UpdateError.SizeMismatch
                    VerifyFailure.ChecksumMismatch -> UpdateError.ChecksumMismatch
                    else -> UpdateError.Download
                }
                _state.update {
                    reduceUpdateState(
                        it,
                        UpdateEvent.DownloadFailed(
                            error,
                            "size=${outcome.actualSize} sha256=${outcome.actualSha256}"
                        )
                    )
                }
                return
            }
            if (!partFile.renameTo(apkFile)) {
                deleteQuietly(partFile)
                _state.update {
                    reduceUpdateState(it, UpdateEvent.DownloadFailed(UpdateError.Storage, "rename failed"))
                }
                return
            }
            _state.update { reduceUpdateState(it, UpdateEvent.Verified(apkFile.absolutePath)) }
            installDownloaded(context)
        } catch (e: CancellationException) {
            deleteQuietly(partFile)
            withContext(NonCancellable) {
                _state.update { reduceUpdateState(it, UpdateEvent.Cancelled) }
            }
            throw e
        } catch (e: DownloadTooLargeException) {
            deleteQuietly(partFile)
            _state.update {
                reduceUpdateState(it, UpdateEvent.DownloadFailed(UpdateError.SizeMismatch, e.message ?: ""))
            }
        } catch (e: Exception) {
            deleteQuietly(partFile)
            _state.update {
                reduceUpdateState(
                    it,
                    UpdateEvent.DownloadFailed(UpdateError.Download, e.message ?: e.javaClass.simpleName)
                )
            }
        } finally {
            downloadJob = null
        }
    }

    private suspend fun installDownloaded(context: Context) {
        // Guard against re-entry: a double tap or onForegroundResumed racing with a manual install
        // must not launch the system installer twice.
        if (!installInProgress.compareAndSet(false, true)) return
        try {
            val current = _state.value
            val manifest = current.manifest ?: return
            if (current.phase != UpdatePhase.ReadyToInstall && current.phase != UpdatePhase.NeedsPermission) return
            val apkFile = if (current.apkPath.isNotBlank()) {
                File(current.apkPath)
            } else {
                File(updatesDir(context), manifest.apk)
            }
            if (!apkFile.isFile || (manifest.size > 0 && apkFile.length() != manifest.size)) {
                _state.update {
                    reduceUpdateState(it, UpdateEvent.DownloadFailed(UpdateError.Storage, "apk missing or size changed"))
                }
                return
            }
            val archiveOk = withContext(Dispatchers.IO) {
                UpdateInstaller.signatureMatches(context, apkFile) &&
                    UpdateInstaller.archiveVersionCode(context, apkFile) == manifest.versionCode
            }
            if (!archiveOk) {
                _state.update { reduceUpdateState(it, UpdateEvent.InstallRefusedSignature) }
                return
            }
            if (!UpdateInstaller.canRequestPackageInstalls(context)) {
                _state.update { reduceUpdateState(it, UpdateEvent.InstallNeedsPermission) }
                return
            }
            val launched = withContext(Dispatchers.Main) {
                UpdateInstaller.launchInstaller(context, apkFile)
            }
            if (launched) {
                _state.update { reduceUpdateState(it, UpdateEvent.InstallerLaunched) }
            } else {
                _state.update {
                    reduceUpdateState(it, UpdateEvent.InstallLaunchFailed("no package installer activity"))
                }
            }
        } finally {
            installInProgress.set(false)
        }
    }

    private fun cleanupDownloads(context: Context, keep: String?) {
        try {
            val dir = updatesDir(context)
            dir.listFiles()?.forEach { file ->
                if (keep != null && file.name == keep) return@forEach
                deleteQuietly(file)
            }
        } catch (e: Exception) {
            // housekeeping only
        }
    }

    private fun deleteQuietly(file: File) {
        try {
            if (file.exists()) file.delete()
        } catch (e: Exception) {
            // ignore
        }
    }

    private fun userAgent(): String {
        val ctx = appContext
        val version = if (ctx != null) readInstalledVersion(ctx).second else ""
        return "$USER_AGENT_PREFIX/$version ${USER_AGENT_PREFIX}-Updater"
    }

    private fun openConnection(url: String, accept: String): HttpURLConnection {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.requestMethod = "GET"
        connection.instanceFollowRedirects = true
        connection.connectTimeout = CONNECT_TIMEOUT_MS
        connection.readTimeout = READ_TIMEOUT_MS
        connection.useCaches = false
        connection.setRequestProperty("User-Agent", userAgent())
        connection.setRequestProperty("Accept", accept)
        connection.setRequestProperty("Cache-Control", "no-cache")
        return connection
    }

    private fun httpGetText(url: String): String {
        val connection = openConnection(url, "application/json")
        try {
            val code = connection.responseCode
            if (code != 200) throw IOException("HTTP $code")
            val body = connection.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (out.size() < MAX_MANIFEST_BYTES) {
                    val read = input.read(buffer, 0, minOf(buffer.size, MAX_MANIFEST_BYTES - out.size()))
                    if (read < 0) break
                    out.write(buffer, 0, read)
                }
                out.toString("UTF-8")
            }
            return body
        } finally {
            connection.disconnect()
        }
    }

    private suspend fun downloadToFile(
        url: String,
        target: File,
        expectedSize: Long,
        onProgress: (bytes: Long, total: Long) -> Unit
    ) {
        val connection = openConnection(url, "application/octet-stream")
        try {
            val code = connection.responseCode
            if (code != 200) throw IOException("HTTP $code")
            val contentLength = connection.contentLengthLong
            if (expectedSize > 0 && contentLength > 0 && contentLength != expectedSize) {
                throw DownloadTooLargeException("content-length $contentLength != expected $expectedSize")
            }
            val total = if (expectedSize > 0) expectedSize else contentLength
            var written = 0L
            connection.inputStream.use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        written += read
                        if (written > MAX_APK_BYTES || (expectedSize > 0 && written > expectedSize)) {
                            throw DownloadTooLargeException("download exceeds expected size ($written bytes)")
                        }
                        output.write(buffer, 0, read)
                        onProgress(written, total)
                    }
                    output.flush()
                }
            }
        } finally {
            connection.disconnect()
        }
    }
}
