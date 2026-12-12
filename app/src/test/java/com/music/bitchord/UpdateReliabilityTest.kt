package com.music.bitchord

import com.music.bitchord.data.AppUpdateChecker
import com.music.bitchord.data.AppUpdateChecker.DownloadState
import com.music.bitchord.data.AppUpdateChecker.FailureReason
import com.music.bitchord.data.AppUpdateChecker.IncompatibleRecord
import com.music.bitchord.data.AppUpdateChecker.SigningIdentity
import com.music.bitchord.data.AppUpdateService
import com.music.bitchord.data.stats.Backup
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

class UpdateReliabilityTest {

    private val permCert = "73aa1de4a75a063582a88763f7e75a0eb4003a3e09bba87a6fc0e7991a5424fe"
    private val v183EphemeralCert = "97a621023d2c51670291578914a91ec65b33b3835869ed0cfd9f1b9153c4b7f5"
    private val v1101EphemeralCert = "065ddec43d266f68f6e7aed4575ecd6b34b1e3116dcf287ba8fd81b4e1bbb076"
    private val futureRotatedCert = "a".repeat(64)

    @After
    fun resetState() {
        AppUpdateChecker.resetDownload()
    }

    @Test
    fun `version comparison detects upgrades and suppresses already-installed versions`() {
        assertTrue(AppUpdateChecker.isVersionNewer("1.10.2", "1.8.3"))
        assertTrue(AppUpdateChecker.isVersionNewer("1.10.3", "1.10.2"))
        assertTrue(AppUpdateChecker.isVersionNewer("1.10.3", "1.10.3-beta2"))

        assertFalse(AppUpdateChecker.isVersionNewer("1.10.3", "1.10.3"))
        assertFalse(AppUpdateChecker.isVersionNewer("1.10.2", "1.10.3"))
        assertFalse(AppUpdateChecker.isVersionNewer("1.10.3-beta2", "1.10.3"))
    }

    @Test
    fun `cached update filenames parse cleanly for cleanup after install`() {
        assertEquals("1.10.3", AppUpdateChecker.parseCachedVersionFromFilename("basa-1.10.3.apk"))
        assertEquals("1.10.3", AppUpdateChecker.parseCachedVersionFromFilename("basa-1.10.3.apk.ready"))
        assertEquals("1.10.3", AppUpdateChecker.parseCachedVersionFromFilename("basa-1.10.3.apk.part"))
        assertEquals("1.10.3-beta1", AppUpdateChecker.parseCachedVersionFromFilename("basa-1.10.3-beta1.apk"))
        assertNull(AppUpdateChecker.parseCachedVersionFromFilename("other-file.bin"))
        assertNull(AppUpdateChecker.parseCachedVersionFromFilename("basa-.apk"))
    }

    @Test
    fun `signing verification accepts permanent key and valid Android v3 lineage while rejecting mismatched certs`() {
        val permIdentity = SigningIdentity(
            currentSigners = setOf(permCert),
            lineageHistory = listOf(permCert),
            hasMultipleSigners = false,
        )
        val v183Identity = SigningIdentity(
            currentSigners = setOf(v183EphemeralCert),
            lineageHistory = listOf(v183EphemeralCert),
            hasMultipleSigners = false,
        )
        val v1101Identity = SigningIdentity(
            currentSigners = setOf(v1101EphemeralCert),
            lineageHistory = listOf(v1101EphemeralCert),
            hasMultipleSigners = false,
        )

        // Scenario 1 & 2: perm -> perm succeeds on all API levels
        assertTrue(AppUpdateChecker.isSigningCompatible(permIdentity, permIdentity, supportsLineage = true))
        assertTrue(AppUpdateChecker.isSigningCompatible(permIdentity, permIdentity, supportsLineage = false))

        // Scenario 3: ephemeral v1.8.3 / v1.10.1 -> permanent v1.10.2/3 must require migration
        assertFalse(AppUpdateChecker.isSigningCompatible(v183Identity, permIdentity, supportsLineage = true))
        assertFalse(AppUpdateChecker.isSigningCompatible(v1101Identity, permIdentity, supportsLineage = true))

        // Future legitimate Android v3/v3.1 rotation starting from permanent key
        val validlyRotatedArchive = SigningIdentity(
            currentSigners = setOf(futureRotatedCert),
            lineageHistory = listOf(permCert, futureRotatedCert),
            hasMultipleSigners = false,
        )
        assertTrue(AppUpdateChecker.isSigningCompatible(permIdentity, validlyRotatedArchive, supportsLineage = true))
        assertFalse(AppUpdateChecker.isSigningCompatible(permIdentity, validlyRotatedArchive, supportsLineage = false))

        // Unrelated lineage or revoked rollback key must never be accepted
        val unrelatedLineage = SigningIdentity(
            currentSigners = setOf(futureRotatedCert),
            lineageHistory = listOf(v1101EphemeralCert, futureRotatedCert),
            hasMultipleSigners = false,
        )
        assertFalse(AppUpdateChecker.isSigningCompatible(permIdentity, unrelatedLineage, supportsLineage = true))

        val rotatedInstalled = SigningIdentity(
            currentSigners = setOf(futureRotatedCert),
            lineageHistory = listOf(permCert, futureRotatedCert),
            hasMultipleSigners = false,
        )
        assertFalse(AppUpdateChecker.isSigningCompatible(rotatedInstalled, permIdentity, supportsLineage = true))
    }

    @Test
    fun `multi-signer packages require exact certificate set match`() {
        val multiA = SigningIdentity(setOf(permCert, futureRotatedCert), emptyList(), hasMultipleSigners = true)
        val singlePerm = SigningIdentity(setOf(permCert), listOf(permCert), hasMultipleSigners = false)

        assertTrue(AppUpdateChecker.isSigningCompatible(multiA, multiA, supportsLineage = true))
        assertFalse(AppUpdateChecker.isSigningCompatible(multiA, singlePerm, supportsLineage = true))
    }

    @Test
    fun `incompatible update record prevents repeat downloads while resetting when user migrates or version advances`() {
        val record = IncompatibleRecord(
            version = "1.10.3",
            apkSha256 = "f".repeat(64),
            apkUrl = "https://example.com/BASA-prod-arm64-v8a-release.apk",
            releaseUrl = "https://example.com/release",
            apkFileName = "BASA-prod-arm64-v8a-release.apk",
            installedDigests = setOf(v183EphemeralCert),
            incomingDigests = setOf(permCert),
        )

        // Same version, asset hash, and installed cert -> restores MigrationRequired without re-downloading
        assertTrue(record.matches("1.10.3", "f".repeat(64), setOf(v183EphemeralCert)))
        // Same version, different asset hash -> re-verify rather than assuming mismatch
        assertFalse(record.matches("1.10.3", "e".repeat(64), setOf(v183EphemeralCert)))
        // Newer release -> re-check (could carry lineage or fix)
        assertFalse(record.matches("1.10.4", "f".repeat(64), setOf(v183EphemeralCert)))
        // Installed cert changed after manual reinstall -> incompatibility resolved
        assertFalse(record.matches("1.10.3", "f".repeat(64), setOf(permCert)))

        val migrationState = record.toMigrationState()
        assertEquals("1.10.3", migrationState.version)
        assertEquals(setOf(permCert), migrationState.incomingDigests)
    }

    @Test
    fun `permission denial keeps verified cached APK ready for retry without re-download`() {
        val cached = File.createTempFile("basa-update-test", ".apk")
        try {
            AppUpdateChecker.onInstallPermissionDenied(cached)
            val state = AppUpdateChecker.download.value as? DownloadState.Failed
            assertNotNull(state)
            assertEquals(FailureReason.INSTALL_PERMISSION, state?.reason)
            assertEquals(cached, state?.cachedFile)
        } finally {
            cached.delete()
        }
    }

    @Test
    fun `backup external storage validation rejects app-private roots and authorities`() {
        val privateRoots = listOf(
            "/data/user/0/com.music.bitchord/files",
            "/data/user/0/com.music.bitchord/cache",
            "/storage/emulated/0/Android/data/com.music.bitchord/files",
        )
        assertTrue(Backup.isAppPrivatePath("/data/user/0/com.music.bitchord/files/backup.json", privateRoots))
        assertTrue(Backup.isAppPrivatePath("/storage/emulated/0/Android/data/com.music.bitchord/files/backup.json", privateRoots))
        assertFalse(Backup.isAppPrivatePath("/storage/emulated/0/Download/basa-backup.json", privateRoots))

        assertTrue(Backup.isAppPrivateAuthority("com.music.bitchord.fileprovider", "com.music.bitchord"))
        assertTrue(Backup.isAppPrivateAuthority("com.music.bitchord", "com.music.bitchord"))
        assertFalse(Backup.isAppPrivateAuthority("com.android.externalstorage.documents", "com.music.bitchord"))
        assertFalse(Backup.isAppPrivateAuthority("com.android.providers.downloads.documents", "com.music.bitchord"))
    }

    @Test
    fun `backup file schema round-trips typed settings accurately without credentials`() {
        val sample = Backup.BackupFile(
            versionName = "1.10.2",
            exportedAt = "2026-12-13T00:00:00Z",
            settings = mapOf(
                "audio_quality" to Backup.PrefValue.of("LOSSLESS")!!,
                "lyrics_offset_ms" to Backup.PrefValue.of(150L)!!,
                "crossfade_enabled" to Backup.PrefValue.of(true)!!,
            ),
        )
        val json = Json { encodeDefaults = true }
        val encoded = json.encodeToString(Backup.BackupFile.serializer(), sample)
        val out = ByteArrayOutputStream()
        out.write(encoded.toByteArray())
        val decoded = json.decodeFromString(Backup.BackupFile.serializer(), ByteArrayInputStream(out.toByteArray()).bufferedReader().readText())

        assertEquals("bitchord", decoded.app)
        assertEquals("1.10.2", decoded.versionName)
        assertEquals("LOSSLESS", decoded.settings["audio_quality"]?.decoded())
        assertEquals(150L, decoded.settings["lyrics_offset_ms"]?.decoded())
        assertEquals(true, decoded.settings["crossfade_enabled"]?.decoded())
    }

    @Test
    fun `interrupted download preserves partial bytes and resumes cleanly over HTTP 206 with full SHA-256 check`() {
        val fullPayload = ("BASA_APK_PAYLOAD_" + "0123456789ABCDEF".repeat(128)).toByteArray()
        val expectedSha256 = java.security.MessageDigest.getInstance("SHA-256")
            .digest(fullPayload)
            .joinToString("") { "%02x".format(java.util.Locale.ROOT, it) }
        val splitPoint = fullPayload.size / 2

        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Length", fullPayload.size)
                .setBody(Buffer().write(fullPayload.copyOfRange(0, splitPoint)))
                .setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(206)
                .setHeader("Content-Range", "bytes $splitPoint-${fullPayload.size - 1}/${fullPayload.size}")
                .setHeader("Content-Length", fullPayload.size - splitPoint)
                .setBody(Buffer().write(fullPayload.copyOfRange(splitPoint, fullPayload.size))),
        )
        server.start()

        val partFile = File.createTempFile("basa-resume-test", ".apk.part")
        partFile.delete()
        val client = OkHttpClient()
        try {
            val url = server.url("/BASA-prod-arm64-v8a-release.apk").toString()
            // First attempt drops halfway -> throws size mismatch / incomplete stream, OR partial IO failure
            val firstFailure = runCatching {
                AppUpdateService.downloadAndVerifyHash(
                    client = client,
                    url = url,
                    partFile = partFile,
                    expectedSha256 = expectedSha256,
                    expectedSize = fullPayload.size.toLong(),
                    shouldContinue = { true },
                    onProgress = { _, _, _ -> },
                )
            }
            assertTrue(firstFailure.isFailure)

            // Retry with a real partial .part left by a mid-stream network drop
            partFile.writeBytes(fullPayload.copyOfRange(0, splitPoint))
            AppUpdateService.downloadAndVerifyHash(
                client = client,
                url = url,
                partFile = partFile,
                expectedSha256 = expectedSha256,
                expectedSize = fullPayload.size.toLong(),
                shouldContinue = { true },
                onProgress = { _, _, _ -> },
            )
            assertTrue(partFile.exists())
            assertEquals(fullPayload.size.toLong(), partFile.length())
            assertEquals(expectedSha256, AppUpdateService.sha256File(partFile))
            val resumedReq = server.takeRequest()
            val secondReq = server.takeRequest()
            assertNull(resumedReq.getHeader("Range"))
            assertEquals("bytes=$splitPoint-", secondReq.getHeader("Range"))
        } finally {
            partFile.delete()
            server.shutdown()
        }
    }

    @Test
    fun `tampered or mismatched SHA-256 download deletes corrupted part file`() {
        val payload = "corrupted-apk-bytes".toByteArray()
        val wrongSha = "0".repeat(64)
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(payload)))
        server.start()

        val partFile = File.createTempFile("basa-badsha-test", ".apk.part")
        try {
            val result = runCatching {
                AppUpdateService.downloadAndVerifyHash(
                    client = OkHttpClient(),
                    url = server.url("/bad.apk").toString(),
                    partFile = partFile,
                    expectedSha256 = wrongSha,
                    expectedSize = payload.size.toLong(),
                    shouldContinue = { true },
                    onProgress = { _, _, _ -> },
                )
            }
            assertTrue(result.isFailure)
            assertFalse("Corrupted part file must be deleted on hash mismatch", partFile.exists())
        } finally {
            partFile.delete()
            server.shutdown()
        }
    }
}
