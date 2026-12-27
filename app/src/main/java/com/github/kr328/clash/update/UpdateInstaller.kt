package com.github.kr328.clash.update

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import java.io.File
import java.security.MessageDigest

/**
 * System-installer integration for self-update: signature check, "install unknown apps"
 * permission and handing the verified APK to the system package installer through FileProvider.
 * (Android always requires the user to confirm the install in the system UI.)
 */
object UpdateInstaller {
    fun canRequestPackageInstalls(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                context.packageManager.canRequestPackageInstalls()
            } catch (e: Exception) {
                false
            }
        } else {
            true
        }
    }

    /**
     * True when the APK archive is for this very package (same package name) and is signed by the
     * same certificate(s) as the installed app. Prevents handing an unrelated (or re-targeted) APK
     * with the same signing key to the system installer.
     */
    fun signatureMatches(context: Context, apkFile: File): Boolean {
        return try {
            if (!apkFile.isFile) return false
            val pm = context.packageManager
            val flags = signingFlags()
            val archive = pm.getPackageArchiveInfo(apkFile.absolutePath, flags) ?: return false
            if (archive.packageName != context.packageName) return false
            val installed = pm.getPackageInfo(context.packageName, flags) ?: return false
            val archiveSigs = signaturesOf(archive)
            val installedSigs = signaturesOf(installed)
            archiveSigs.isNotEmpty() && installedSigs.isNotEmpty() && archiveSigs == installedSigs
        } catch (e: Exception) {
            false
        }
    }

    /** versionCode declared inside the APK archive, or -1 when it cannot be read. */
    fun archiveVersionCode(context: Context, apkFile: File): Int {
        return try {
            if (!apkFile.isFile) return -1
            val archive = context.packageManager.getPackageArchiveInfo(apkFile.absolutePath, 0) ?: return -1
            PackageInfoCompat.getLongVersionCode(archive).toInt()
        } catch (e: Exception) {
            -1
        }
    }

    private fun signingFlags(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }

    private fun signaturesOf(info: PackageInfo): Set<String> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = info.signingInfo ?: return emptySet()
            val signatures = if (signingInfo.hasMultipleSigners()) {
                signingInfo.apkContentsSigners
            } else {
                signingInfo.signingCertificateHistory
            }
            return signatures?.map { sha256(it.toByteArray()) }?.toSet() ?: emptySet()
        }
        @Suppress("DEPRECATION")
        val signatures = info.signatures
        return signatures?.map { sha256(it.toByteArray()) }?.toSet() ?: emptySet()
    }

    private fun sha256(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val out = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xff
            out.append("0123456789abcdef"[v ushr 4])
            out.append("0123456789abcdef"[v and 0x0f])
        }
        return out.toString()
    }

    /** Opens the system package installer for [apkFile] via FileProvider. Must run on main thread. */
    fun launchInstaller(context: Context, apkFile: File): Boolean {
        return try {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (e: Exception) {
            false
        }
    }

    /** Opens the per-app "Install unknown apps" settings page. Must run on main thread. */
    fun launchUnknownSourcesSettings(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        return try {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).apply {
                if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (e: Exception) {
            try {
                val fallback = Intent(Settings.ACTION_SECURITY_SETTINGS).apply {
                    if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(fallback)
                true
            } catch (e2: Exception) {
                false
            }
        }
    }
}
