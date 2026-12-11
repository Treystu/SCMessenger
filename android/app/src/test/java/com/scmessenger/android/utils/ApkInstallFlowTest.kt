package com.scmessenger.android.utils

import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * C-03 (owner ruling 2026-12-10: IMPLEMENT): the APK-share hash
 * verification must actually RUN on the receive path. Before this wiring,
 * InstallPayload.verifyApkSha256 / ApkShareManager.verifyApkFileSha256 had
 * zero callers. These tests pin ApkInstallFlow — the receive path
 * JoinMeshScreen routes install payloads to: a downloaded APK is offered
 * for install only when its SHA-256 matches the payload's pinned hash;
 * a mismatch (or a payload with no hash) blocks.
 */
class ApkInstallFlowTest {

    private val apkBytes = "fake-but-deterministic-apk-bytes-for-hash-pinning".toByteArray()

    private fun tempDir(): File = Files.createTempDirectory("apk-install-flow").toFile()

    private fun payloadWithHashOf(bytes: ByteArray): InstallPayload =
        InstallPayload(
            apkUrl = "http://192.168.0.136:8080/scmessenger.apk",
            versionName = "0.4.1",
            versionCode = 401,
            sha256Hex = sha256HexOf(ByteArrayInputStream(bytes))
        )

    @Test
    fun `downloaded apk matching the payload hash verifies`() {
        val dir = tempDir()
        val file = File(dir, "downloaded.apk").apply { writeBytes(apkBytes) }
        val result = ApkInstallFlow.verifyDownloadedApk(payloadWithHashOf(apkBytes), file)
        assertEquals(ApkVerificationResult.Verified, result)
    }

    @Test
    fun `hash mismatch blocks the install offer`() {
        val dir = tempDir()
        val tampered = "tampered-apk-bytes".toByteArray()
        val file = File(dir, "downloaded.apk").apply { writeBytes(tampered) }
        // Payload pins the hash of the UNTAMPERED bytes.
        val result = ApkInstallFlow.verifyDownloadedApk(payloadWithHashOf(apkBytes), file)
        assertEquals(ApkVerificationResult.HashMismatch, result)
    }

    @Test
    fun `payload without a hash cannot verify and blocks`() {
        val dir = tempDir()
        val file = File(dir, "downloaded.apk").apply { writeBytes(apkBytes) }
        val payload = InstallPayload(
            apkUrl = "http://192.168.0.136:8080/scmessenger.apk",
            versionName = "0.4.1",
            versionCode = 401,
            sha256Hex = null
        )
        assertEquals(
            ApkVerificationResult.NoHashPinned,
            ApkInstallFlow.verifyDownloadedApk(payload, file)
        )
    }

    @Test
    fun `missing or empty download is unreadable`() {
        val dir = tempDir()
        val payload = payloadWithHashOf(apkBytes)
        assertTrue(
            ApkInstallFlow.verifyDownloadedApk(payload, File(dir, "nope.apk"))
                is ApkVerificationResult.Unreadable
        )
        val empty = File(dir, "empty.apk").apply { writeBytes(ByteArray(0)) }
        assertTrue(
            ApkInstallFlow.verifyDownloadedApk(payload, empty)
                is ApkVerificationResult.Unreadable
        )
    }

    @Test
    fun `fetch and verify runs the full receive path and verifies a good download`() {
        val dir = tempDir()
        val outcome = ApkInstallFlow.fetchAndVerify(
            payloadWithHashOf(apkBytes),
            dir
        ) { ByteArrayInputStream(apkBytes) }
        assertNull(outcome.downloadError)
        assertEquals(ApkVerificationResult.Verified, outcome.result)
        assertNotNull(outcome.file)
        assertTrue(outcome.file!!.readBytes().contentEquals(apkBytes))
    }

    @Test
    fun `fetch and verify blocks a tampered download`() {
        val dir = tempDir()
        val outcome = ApkInstallFlow.fetchAndVerify(
            payloadWithHashOf(apkBytes),
            dir
        ) { ByteArrayInputStream("attacker-substituted-bytes".toByteArray()) }
        assertNull(outcome.downloadError)
        assertEquals(ApkVerificationResult.HashMismatch, outcome.result)
    }

    @Test
    fun `fetch reports a download error instead of a verification result`() {
        val dir = tempDir()
        val outcome = ApkInstallFlow.fetchAndVerify(
            payloadWithHashOf(apkBytes),
            dir
        ) { throw java.io.IOException("connection refused") }
        assertNotNull(outcome.downloadError)
        assertNull(outcome.result)
        assertNull(outcome.file)
    }
}
