package com.scmessenger.android.utils

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File

/**
 * Regression fix (2026-09-09 recurrence pass): shareDiagnosticsBundle in
 * DiagnosticsScreen performed cache-dir file I/O, FileProvider URI resolution
 * and startActivity inline on the composition thread, with no exception
 * containment. The device logs show the deterministic crash:
 *
 *   java.lang.IllegalArgumentException: Failed to find configured root that
 *   contains /data/data/com.scmessenger.android/cache/scmessenger_diagnostics_bundle.txt
 *     at androidx.core.content.FileProvider$SimplePathStrategy.getUriForFile
 *     at com.scmessenger.android.ui.screens.DiagnosticsScreenKt.shareDiagnosticsBundle
 *
 * FileProvider selects a root by canonical-path ancestry over the entries in
 * res/xml/file_paths.xml. The crash happens when no declared root is an
 * ancestor of the file (e.g. the installed build predates the cache-path
 * entry, or the cache dir resolves outside the declared root). That must
 * degrade to a user-visible failure, never an uncaught exception.
 *
 * Contract for every caller:
 *  - all I/O runs on Dispatchers.IO,
 *  - this function never throws: failures are reported through the returned
 *    [DiagnosticsShareResult] so the UI can show an error instead of crashing.
 *  - resolution order: cache-path root ("cache") then files-path root
 *    ("logs"), mirroring file_paths.xml exactly.
 */
object DiagnosticsShareController {

    /** cache-path entry name in res/xml/file_paths.xml. */
    internal const val CACHE_ROOT_NAME = "cache"

    /** files-path entry name in res/xml/file_paths.xml. */
    internal const val FILES_ROOT_NAME = "logs"

    /** File name used for the bundle in both fallback locations. */
    internal const val BUNDLE_FILE_NAME = "scmessenger_diagnostics_bundle.txt"

    /** File name used for the raw diagnostics log attachment (FIELD-LOG CURE L1). */
    internal const val LOG_FILE_NAME = "mesh_diagnostics.log"

    /** Authority configured for the FileProvider in AndroidManifest.xml. */
    internal const val FILE_PROVIDER_AUTHORITY_SUFFIX = ".fileprovider"

    sealed class DiagnosticsShareResult {
        /** Share sheet launched; the OS owns the rest. */
        object Started : DiagnosticsShareResult()

        /** Writing the bundle or resolving a content URI failed. */
        data class Failed(val reason: String) : DiagnosticsShareResult()
    }

    /**
     * Write [bundleText] to the diagnostics bundle file and launch the system
     * share sheet for it.
     *
     * FIELD-LOG CURE L1 (#830): when [logFile] (the raw mesh_diagnostics.log)
     * exists, it is copied into the shared root and attached ALONGSIDE the
     * bundle (ACTION_SEND_MULTIPLE), so the recipient gets the complete log
     * byte-for-byte in addition to the copy embedded in the bundle text. If
     * the log file exists but cannot be attached, the share FAILS VISIBLY
     * rather than presenting an incomplete export as complete. A missing
     * log file (no diagnostics recorded yet) shares the bundle alone — the
     * bundle text itself says so.
     *
     * Never throws. File I/O runs on Dispatchers.IO; only the short
     * startActivity call runs on the caller (main) thread.
     */
    suspend fun shareDiagnosticsBundle(
        context: Context,
        bundleText: String,
        logFile: File? = null
    ): DiagnosticsShareResult {
        val appContext = context.applicationContext
        return try {
            val shareTarget = withContext(Dispatchers.IO) {
                resolveShareTarget(appContext, bundleText)
            } ?: return DiagnosticsShareResult.Failed(
                reason = "Could not resolve a FileProvider root for the diagnostics bundle"
            )

            val logTarget = if (logFile != null && logFile.exists()) {
                withContext(Dispatchers.IO) {
                    resolveLogShareTarget(appContext, shareTarget, logFile)
                } ?: return DiagnosticsShareResult.Failed(
                    reason = "Could not attach the complete diagnostics log to the export"
                )
            } else {
                null
            }

            // FIELD-CURE E5: the previous version called startActivity on the
            // APPLICATION context without FLAG_ACTIVITY_NEW_TASK. Android
            // throws AndroidRuntimeException for that, the catch below turned
            // it into a silent Failed, and the share sheet never appeared —
            // the field-reported "export does not work". Fixes: launch from
            // the caller's context, NEW_TASK on the chooser (legal from any
            // context), and a ClipData entry so the read grant propagates to
            // the app the user picks in the chooser.
            val intent = if (logTarget != null) {
                Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                    type = "text/plain"
                    putParcelableArrayListExtra(
                        Intent.EXTRA_STREAM,
                        arrayListOf(shareTarget.uri, logTarget.uri)
                    )
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    clipData = android.content.ClipData.newRawUri(
                        "SCMessenger Diagnostics Bundle",
                        shareTarget.uri
                    ).apply {
                        addItem(android.content.ClipData.Item(logTarget.uri))
                    }
                    putExtra(Intent.EXTRA_SUBJECT, "SCMessenger Diagnostics Bundle")
                }
            } else {
                Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_STREAM, shareTarget.uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    clipData = android.content.ClipData.newRawUri(
                        "SCMessenger Diagnostics Bundle",
                        shareTarget.uri
                    )
                    putExtra(Intent.EXTRA_SUBJECT, "SCMessenger Diagnostics Bundle")
                }
            }
            val chooser = Intent.createChooser(intent, "Share Diagnostics Bundle").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(chooser)
            DiagnosticsShareResult.Started
        } catch (e: Exception) {
            // The share action must never take the app down: log and surface.
            Timber.e(e, "Diagnostics share failed")
            DiagnosticsShareResult.Failed(
                reason = e.message ?: e.javaClass.simpleName
            )
        }
    }

    /**
     * Copy the raw diagnostics log into the same shared root that served the
     * bundle and resolve its content URI. Returns null when the copy or the
     * URI resolution fails (the caller then fails the share visibly).
     */
    internal fun resolveLogShareTarget(
        context: Context,
        bundleTarget: ShareTarget,
        logFile: File
    ): ShareTarget? {
        val authority = context.packageName + FILE_PROVIDER_AUTHORITY_SUFFIX
        val dest = File(bundleTarget.file.parentFile, LOG_FILE_NAME)
        return try {
            dest.parentFile?.mkdirs()
            logFile.copyTo(dest, overwrite = true)
            val uri = FileProvider.getUriForFile(context, authority, dest)
            ShareTarget(file = dest, rootName = bundleTarget.rootName, uri = uri)
        } catch (e: Exception) {
            Timber.w(e, "Could not prepare diagnostics log attachment at %s", dest)
            null
        }
    }

    /**
     * Write the bundle and resolve a shareable content URI.
     *
     * Tries the cache root first (matches the historical on-device path), then
     * falls back to the files root. Returns null when neither root resolves,
     * which the caller reports as [DiagnosticsShareResult.Failed] instead of
     * crashing.
     */
    internal fun resolveShareTarget(context: Context, bundleText: String): ShareTarget? {
        // Dedicated shared/ subdirs: file_paths.xml exposes only */shared
        // to FileProvider (perfection pass 2026-12-08). The parentFile
        // mkdirs below creates the subdir on first use.
        val cacheFile = File(File(context.cacheDir, "shared"), BUNDLE_FILE_NAME)
        val filesFile = File(File(context.filesDir, "shared"), BUNDLE_FILE_NAME)
        val authority = context.packageName + FILE_PROVIDER_AUTHORITY_SUFFIX

        for (candidate in listOf(cacheFile to CACHE_ROOT_NAME, filesFile to FILES_ROOT_NAME)) {
            val (file, rootName) = candidate
            try {
                file.parentFile?.mkdirs()
                file.writeText(bundleText)
                val uri = FileProvider.getUriForFile(context, authority, file)
                return ShareTarget(file = file, rootName = rootName, uri = uri)
            } catch (e: IllegalArgumentException) {
                // Root not configured for this file location (or file outside
                // every declared root): try the next location instead of
                // propagating the crash.
                Timber.w(e, "FileProvider root %s rejected %s; trying next location", rootName, file)
                continue
            }
        }
        return null
    }

    /** A written bundle file plus its FileProvider-resolved content URI. */
    data class ShareTarget(
        val file: File,
        val rootName: String,
        val uri: android.net.Uri
    )
}
