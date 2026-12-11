package com.scmessenger.android.utils

import java.io.File
import java.io.InputStream
import java.net.URL

/**
 * C-03 (FOR-REAL census, owner ruling 2026-12-10: IMPLEMENT): the receive
 * side of APK sharing.
 *
 * Before this wiring, the hash verification built by the perfection pass
 * ([InstallPayload.verifyApkSha256] / [ApkShareManager.verifyApkFileSha256])
 * had ZERO callers: the emit side (ApkShareDialog) published the installed
 * APK's real SHA-256 in the install payload QR, but nothing on any receive
 * path ever checked a downloaded APK against it.
 *
 * This flow is that receive path. JoinMeshScreen routes any scanned /
 * pasted / shared string that parses as an install payload here instead of
 * the invite path: the APK is downloaded from the payload URL, verified
 * against the payload's pinned hash with BOTH verification functions (they
 * must agree), and only a [ApkVerificationResult.Verified] outcome may be
 * offered for install. A mismatch — or a payload carrying no hash to pin
 * against — blocks the install offer and surfaces a visible failure state.
 */
sealed interface ApkVerificationResult {
    /** Hash verified by both checks; the file may be offered for install. */
    data object Verified : ApkVerificationResult

    /** The downloaded file's hash differs from the payload's pinned hash. */
    data object HashMismatch : ApkVerificationResult

    /** The payload carries no SHA-256, so there is nothing to pin against. */
    data object NoHashPinned : ApkVerificationResult

    /** The downloaded file is missing, empty, or could not be hashed. */
    data class Unreadable(val detail: String?) : ApkVerificationResult
}

/** Outcome of a full fetch-and-verify pass. */
data class ApkFetchOutcome(
    val file: File?,
    val result: ApkVerificationResult?,
    val downloadError: String? = null
)

object ApkInstallFlow {

    /** File name the downloaded APK is stored under in the shared dir. */
    const val DOWNLOADED_APK_NAME = "scmessenger-install.apk"

    /**
     * Verify [downloadedFile] against [payload]'s pinned hash. Both
     * verification entry points run and must agree: the payload-level pin
     * check ([InstallPayload.verifyApkSha256] over the file's computed
     * hash) and the manager's file-level verifier
     * ([ApkShareManager.verifyApkFileSha256]). Any disagreement, mismatch,
     * missing hash, or unreadable file blocks the install offer.
     */
    fun verifyDownloadedApk(payload: InstallPayload, downloadedFile: File): ApkVerificationResult {
        if (!downloadedFile.exists() || downloadedFile.length() == 0L) {
            return ApkVerificationResult.Unreadable("downloaded file missing or empty")
        }
        if (payload.sha256Hex == null) {
            return ApkVerificationResult.NoHashPinned
        }
        val actualHash = try {
            ApkShareManager.computeSha256Hex(downloadedFile)
        } catch (e: Exception) {
            return ApkVerificationResult.Unreadable(e.message)
        }
        if (!payload.verifyApkSha256(actualHash)) {
            return ApkVerificationResult.HashMismatch
        }
        if (!ApkShareManager.verifyApkFileSha256(downloadedFile, payload.sha256Hex)) {
            return ApkVerificationResult.HashMismatch
        }
        return ApkVerificationResult.Verified
    }

    /**
     * Download the payload's APK into [destDir] (the FileProvider-shared
     * dir, so the verified file can be handed to the installer) and verify
     * it. [openStream] is injectable for tests; production opens the
     * payload's (LAN, in the farm profile) HTTP URL.
     */
    fun fetchAndVerify(
        payload: InstallPayload,
        destDir: File,
        openStream: (String) -> InputStream = { url -> URL(url).openStream() }
    ): ApkFetchOutcome {
        val destFile = File(destDir, DOWNLOADED_APK_NAME)
        return try {
            destDir.mkdirs()
            openStream(payload.apkUrl).use { input ->
                destFile.outputStream().use { output -> input.copyTo(output) }
            }
            ApkFetchOutcome(file = destFile, result = verifyDownloadedApk(payload, destFile))
        } catch (e: Exception) {
            ApkFetchOutcome(file = null, result = null, downloadError = e.message)
        }
    }
}
