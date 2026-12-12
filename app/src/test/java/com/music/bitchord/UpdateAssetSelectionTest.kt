package com.music.bitchord

import com.music.bitchord.data.AppUpdateChecker
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UpdateAssetSelectionTest {

    private val release = Json.parseToJsonElement(
        """
        {"assets":[
          {"name":"BitChord-v1.9.1.apk","browser_download_url":"https://x/universal","state":"uploaded","digest":"sha256:${"a".repeat(64)}","size":100},
          {"name":"BitChord-v1.9.1_arm64-v8a.apk","browser_download_url":"https://x/arm64","state":"uploaded","digest":"sha256:${"b".repeat(64)}","size":70},
          {"name":"BitChord-v1.9.1_armeabi-v7a.apk","browser_download_url":"https://x/arm","state":"uploaded","digest":"sha256:${"c".repeat(64)}","size":60},
          {"name":"BitChordTV-v1.9.1.apk","browser_download_url":"https://x/tv","state":"uploaded","digest":"sha256:${"d".repeat(64)}","size":90}
        ]}
        """.trimIndent(),
    ).jsonObject

    @Test
    fun `the device ABI split wins over the universal APK`() {
        val asset = AppUpdateChecker.selectUpdateApk(release, listOf("arm64-v8a", "armeabi-v7a"), "BitChord-")
        assertEquals("BitChord-v1.9.1_arm64-v8a.apk", asset?.name)
        assertEquals("https://x/arm64", asset?.url)
        assertEquals("b".repeat(64), asset?.sha256)
        assertEquals(70L, asset?.size)
    }

    @Test
    fun `the universal APK is the fallback when no ABI matches`() {
        val asset = AppUpdateChecker.selectUpdateApk(release, listOf("x86_64"), "BitChord-")
        assertEquals("BitChord-v1.9.1.apk", asset?.name)
    }

    @Test
    fun `the TV APK is never selected by the phone prefix`() {
        val asset = AppUpdateChecker.selectUpdateApk(release, listOf("arm64-v8a"), "BitChord-")
        assertEquals("BitChord-v1.9.1_arm64-v8a.apk", asset?.name)
        assertNull(AppUpdateChecker.selectUpdateApk(release, emptyList(), "NoSuchPrefix-"))
    }

    @Test
    fun `a different or unreadable package is refused, never thrown`() {
        assertEquals(true, AppUpdateChecker.isExpectedPackage("com.music.bitchord", "com.music.bitchord"))
        // A dev build offered the release APK.
        assertEquals(false, AppUpdateChecker.isExpectedPackage("com.music.bitchord", "com.dev.bitchord"))
        assertEquals(false, AppUpdateChecker.isExpectedPackage(null, "com.music.bitchord"))
    }

    @Test
    fun `release notes strip github, discord, promo links and adapt BitChord branding`() {
        val raw = """
            ## What's New
            - Improved lossless audio playback in BitChord
            - Fixed Bit Chord TV queue sync
            - Technical note: package com.music.bitchord stays unchanged
            - Join our Discord: https://discord.gg/example
            - Full changelog: https://github.com/kushagrasinghx/BitChord/compare/v1.9.0...v1.10.1
            - Support the developer on https://buymeacoffee.com/example

            ## Support
            Donate via https://ko-fi.com/example
        """.trimIndent()

        val cleaned = AppUpdateChecker.sanitizeWhatsNew(raw)
        val expected = """
            ## What's New
            - Improved lossless audio playback in BASA
            - Fixed BASA TV queue sync
            - Technical note: package com.music.bitchord stays unchanged
        """.trimIndent()
        assertEquals(expected, cleaned)
    }

    @Test
    fun `fallback BASA selector matches device ABI and excludes TV and Wear APKs`() {
        val basaRelease = Json.parseToJsonElement(
            """
            {"assets":[
              {"name":"BASA-Wear-prod-release.apk","browser_download_url":"https://x/wear","state":"uploaded","digest":"sha256:${"e".repeat(64)}","size":50},
              {"name":"BASA-TV-prod-arm64-v8a-release.apk","browser_download_url":"https://x/tv","state":"uploaded","digest":"sha256:${"d".repeat(64)}","size":80},
              {"name":"BASA-prod-universal-release.apk","browser_download_url":"https://x/universal","state":"uploaded","digest":"sha256:${"a".repeat(64)}","size":100},
              {"name":"BASA-prod-arm64-v8a-release.apk","browser_download_url":"https://x/arm64","state":"uploaded","digest":"sha256:${"b".repeat(64)}","size":70}
            ]}
            """.trimIndent(),
        ).jsonObject

        val phoneArm64 = AppUpdateChecker.selectBasaFallbackApk(
            basaRelease,
            listOf("arm64-v8a", "armeabi-v7a"),
            isTv = false,
        )
        assertEquals("BASA-prod-arm64-v8a-release.apk", phoneArm64?.name)

        val phoneFallback = AppUpdateChecker.selectBasaFallbackApk(
            basaRelease,
            listOf("x86"),
            isTv = false,
        )
        assertEquals("BASA-prod-universal-release.apk", phoneFallback?.name)

        val tvArm64 = AppUpdateChecker.selectBasaFallbackApk(
            basaRelease,
            listOf("arm64-v8a"),
            isTv = true,
        )
        assertEquals("BASA-TV-prod-arm64-v8a-release.apk", tvArm64?.name)
    }

    @Test
    fun `signing certificate and versionCode compatibility checks enforce update safety`() {
        val permCert = setOf("73aa1de4a75a063582a88763f7e75a0eb4003a3e09bba87a6fc0e7991a5424fe")
        val otherCert = setOf("065ddec43d266f68f6e7aed4575ecd6b34b1e3116dcf287ba8fd81b4e1bbb076")

        assertEquals(true, AppUpdateChecker.hasMatchingSigningCertificate(permCert, permCert))
        assertEquals(false, AppUpdateChecker.hasMatchingSigningCertificate(permCert, otherCert))
        assertEquals(false, AppUpdateChecker.hasMatchingSigningCertificate(emptySet(), permCert))

        assertEquals(true, AppUpdateChecker.isCompatibleVersionCode(44L, 43L))
        assertEquals(true, AppUpdateChecker.isCompatibleVersionCode(44L, 44L))
        assertEquals(false, AppUpdateChecker.isCompatibleVersionCode(42L, 43L))
    }
}
