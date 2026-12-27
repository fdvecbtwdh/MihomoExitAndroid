package com.github.kr328.clash.update

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.net.URI

/**
 * Payload of `latest-android.json` published as a GitHub Release asset by the
 * "Build Android Debug (MihomoExit)" workflow (see .github/workflows/android-build.yml).
 */
@Serializable
data class UpdateManifest(
    val versionCode: Int = 0,
    val versionName: String = "",
    val tag: String = "",
    val apk: String = "",
    val apkUrl: String = "",
    val size: Long = 0,
    val sha256: String = "",
    val minSdk: Int = 21,
    val commit: String = "",
    val runUrl: String = "",
    val publishedAt: String = "",
    val changelog: String = "",
)

class UpdateManifestException(message: String) : Exception(message)

object UpdateManifestParser {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = false
    }

    private val SHA256_REGEX = Regex("^[0-9a-fA-F]{64}$")
    private val APK_NAME_REGEX = Regex("^[A-Za-z0-9._-]+\\.apk$")

    fun isHttpUrl(value: String): Boolean {
        return try {
            val uri = URI(value)
            (uri.scheme.equals("http", true) || uri.scheme.equals("https", true)) &&
                !uri.host.isNullOrEmpty()
        } catch (e: Exception) {
            false
        }
    }

    /** Parses and validates an update manifest; throws [UpdateManifestException] when invalid. */
    fun parse(text: String): UpdateManifest {
        val raw = text.trim()
        if (raw.isEmpty()) throw UpdateManifestException("empty response")

        val manifest = try {
            json.decodeFromString(UpdateManifest.serializer(), raw)
        } catch (e: Exception) {
            throw UpdateManifestException("invalid json: ${e.message}")
        }

        if (manifest.versionCode <= 0) throw UpdateManifestException("invalid versionCode")
        if (manifest.versionName.isBlank()) throw UpdateManifestException("invalid versionName")
        if (!SHA256_REGEX.matches(manifest.sha256)) throw UpdateManifestException("invalid sha256")
        if (manifest.apk.length > 120 || !APK_NAME_REGEX.matches(manifest.apk) ||
            manifest.apk.contains("..") || manifest.apk.startsWith(".")
        ) {
            throw UpdateManifestException("invalid apk file name")
        }
        if (manifest.size < 0) throw UpdateManifestException("invalid size")
        if (manifest.apkUrl.isNotBlank() && !isHttpUrl(manifest.apkUrl)) {
            throw UpdateManifestException("invalid apkUrl")
        }
        if (manifest.minSdk < 1) throw UpdateManifestException("invalid minSdk")

        return manifest.copy(
            versionName = manifest.versionName.trim(),
            sha256 = manifest.sha256.lowercase(),
            apk = manifest.apk.trim(),
            apkUrl = manifest.apkUrl.trim(),
        )
    }
}
