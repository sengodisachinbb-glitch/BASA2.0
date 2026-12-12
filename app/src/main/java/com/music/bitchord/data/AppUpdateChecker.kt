package com.music.bitchord.data

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import com.music.bitchord.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.util.Locale

/**
 * BASA ships as a sideloaded APK off GitHub Releases rather than through
 * a store, so there's nothing to push an update notice on its own — this
 * polls the repo's "latest release" once per launch and compares its tag
 * against the running build.
 *
 * The update itself is also handled here: the release's `.apk` asset is
 * downloaded in the background via [AppUpdateService], verified against its
 * published SHA-256 / size / package name, and handed to the system package
 * installer so the whole round trip stays inside the app.
 */
object AppUpdateChecker {

    data class UpdateInfo(
        val version: String,
        val releaseUrl: String,
        val apkUrl: String?,
        /** SHA-256 GitHub published for the asset, without the `sha256:` prefix. */
        val apkSha256: String? = null,
        val apkSize: Long? = null,
        /** The release's own Markdown body, shown as this update's "what's new". */
        val notes: String?,
    )

    internal data class UpdateAsset(
        val name: String,
        val url: String,
        val sha256: String?,
        val size: Long?,
    )

    const val CACHE_SUBDIR = "updates"

    fun getReleaseApiUrl(): String? {
        val repo = com.music.bitchord.data.settings.AppSettings.getEffectiveUpdateRepo()
        if (repo.isBlank() || repo.contains("YOUR_GITHUB_USERNAME", ignoreCase = true)) {
            return null
        }
        return "https://api.github.com/repos/$repo/releases/latest"
    }

    private val json = Json { ignoreUnknownKeys = true }

    private val _available = MutableStateFlow<UpdateInfo?>(null)
    val available = _available.asStateFlow()

    /** Where this update's APK download currently stands, for the dialog's progress row. */
    sealed interface DownloadState {
        data object Idle : DownloadState
        data class Downloading(val fraction: Float) : DownloadState
        data class Ready(val file: File) : DownloadState
        data class Failed(val message: String) : DownloadState
    }

    private val _download = MutableStateFlow<DownloadState>(DownloadState.Idle)
    val download = _download.asStateFlow()

    /** Triggered when an update notification or intent requests showing the update dialog. */
    private val _showDialogTrigger = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val showDialogTrigger = _showDialogTrigger.asSharedFlow()

    fun triggerShowUpdateDialog() {
        _showDialogTrigger.tryEmit(Unit)
    }

    /** Set from the UI thread when the user cancels; polled between network reads. */
    @Volatile
    private var downloadCancelled = false

    fun isDownloadCancelled(): Boolean = downloadCancelled

    fun setDownloadCancelled(cancelled: Boolean) {
        downloadCancelled = cancelled
    }

    fun setDownloadState(state: DownloadState) {
        _download.value = state
    }

    suspend fun check(context: Context? = null) = withContext(Dispatchers.IO) {
        val apiUrl = getReleaseApiUrl() ?: return@withContext
        runCatching {
            val request = Request.Builder().url(apiUrl).build()
            val body = Http.client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) null else response.body?.string()
            } ?: return@runCatching
            val release = json.parseToJsonElement(body) as? JsonObject ?: return@runCatching
            val tag = release["tag_name"]?.jsonPrimitive?.contentOrNull ?: return@runCatching
            val url = release["html_url"]?.jsonPrimitive?.contentOrNull ?: ""
            val abis = Build.SUPPORTED_ABIS.toList()
            val isTv = BuildConfig.UPDATE_APK_PREFIX.contains("TV", ignoreCase = true)
            val asset = selectUpdateApk(release, abis, BuildConfig.UPDATE_APK_PREFIX)
                ?: selectBasaFallbackApk(release, abis, isTv)
            val rawNotes = release["body"]?.jsonPrimitive?.contentOrNull
            val notes = sanitizeWhatsNew(rawNotes)
            val latest = tag.removePrefix("v")
            if (isNewer(latest, BuildConfig.VERSION_NAME) && asset != null) {
                _available.value = UpdateInfo(
                    version = latest,
                    releaseUrl = url,
                    apkUrl = asset.url,
                    apkSha256 = asset.sha256,
                    apkSize = asset.size,
                    notes = notes,
                )
                if (context != null && !AppUpdateService.isRunning) {
                    val dir = File(context.cacheDir, CACHE_SUBDIR)
                    val target = File(dir, "basa-$latest.apk")
                    val readyMarker = File(dir, "basa-$latest.apk.ready")
                    if (target.exists() && readyMarker.exists() && target.length() > 0) {
                        _download.value = DownloadState.Ready(target)
                    }
                }
            }
        }
    }

    /**
     * Cleans up release notes to only extract "What's New" content (features and changelog),
     * stripping out GitHub repo/PR/commit links, Discord support details, banners, and
     * BitChord references.
     */
    fun sanitizeWhatsNew(rawNotes: String?): String? {
        if (rawNotes.isNullOrBlank()) return null

        val lines = rawNotes.lines()
        val keptLines = mutableListOf<String>()
        var skippingSection = false

        for (line in lines) {
            val trimmed = line.trim()

            // Detect section headers that should be excluded entirely
            if (trimmed.startsWith("#")) {
                val headerText = trimmed.trimStart('#').trim().lowercase()
                if (headerText.startsWith("install") ||
                    headerText.startsWith("download") ||
                    headerText.startsWith("desktop") ||
                    headerText.startsWith("asset") ||
                    headerText.startsWith("contributor") ||
                    headerText.startsWith("support") ||
                    headerText.startsWith("donate") ||
                    headerText.startsWith("sponsor") ||
                    headerText.startsWith("community") ||
                    headerText.startsWith("social") ||
                    headerText.startsWith("follow") ||
                    headerText.contains("buy me a coffee") ||
                    headerText.contains("discord") ||
                    headerText.contains("github")
                ) {
                    skippingSection = true
                    continue
                } else {
                    skippingSection = false
                }
            }

            if (skippingSection) continue

            // Strip markdown images (e.g. ![BitChord banner](...))
            if (trimmed.startsWith("![") && trimmed.contains("](") && trimmed.endsWith(")")) {
                continue
            }

            // Strip Discord links, server invites, or support channel lines
            if (trimmed.contains("discord.gg", ignoreCase = true) ||
                trimmed.contains("discord.com/invite", ignoreCase = true) ||
                trimmed.contains("discord.com/", ignoreCase = true) ||
                trimmed.contains("support channel", ignoreCase = true) ||
                trimmed.equals("discord", ignoreCase = true)
            ) {
                continue
            }

            // Strip GitHub links, commit diffs, PR changelog details, and promotional/social links
            if (trimmed.contains("github.com", ignoreCase = true) ||
                trimmed.startsWith("Full list of changes", ignoreCase = true) ||
                trimmed.startsWith("Full changelog", ignoreCase = true) ||
                trimmed.contains("pull request", ignoreCase = true) ||
                trimmed.contains("git commit", ignoreCase = true) ||
                trimmed.contains("buymeacoffee.com", ignoreCase = true) ||
                trimmed.contains("ko-fi.com", ignoreCase = true) ||
                trimmed.contains("patreon.com", ignoreCase = true) ||
                trimmed.contains("paypal.me", ignoreCase = true) ||
                trimmed.contains("paypal.com", ignoreCase = true) ||
                trimmed.contains("liberapay.com", ignoreCase = true) ||
                trimmed.contains("opencollective.com", ignoreCase = true) ||
                trimmed.contains("twitter.com/", ignoreCase = true) ||
                trimmed.contains("x.com/", ignoreCase = true) ||
                trimmed.contains("t.me/", ignoreCase = true) ||
                trimmed.contains("telegram.me/", ignoreCase = true) ||
                trimmed.contains("reddit.com/r/", ignoreCase = true) ||
                trimmed.contains("shields.io", ignoreCase = true) ||
                trimmed.contains("support the developer", ignoreCase = true) ||
                trimmed.contains("support this project", ignoreCase = true) ||
                trimmed.contains("buy me a coffee", ignoreCase = true) ||
                trimmed.contains("join our discord", ignoreCase = true) ||
                trimmed.contains("join the discord", ignoreCase = true) ||
                trimmed.contains("follow me on", ignoreCase = true) ||
                trimmed.contains("star the repo", ignoreCase = true) ||
                trimmed.contains("star on github", ignoreCase = true) ||
                trimmed.contains("become a sponsor", ignoreCase = true)
            ) {
                continue
            }

            // Strip installation or OS section lines if appearing without a header
            if (trimmed.startsWith("**Android", ignoreCase = true) ||
                trimmed.startsWith("**iOS", ignoreCase = true) ||
                trimmed.startsWith("**macOS", ignoreCase = true) ||
                trimmed.startsWith("**Windows", ignoreCase = true) ||
                trimmed.startsWith("**Linux", ignoreCase = true)
            ) {
                continue
            }

            // Strip standalone binary / archive filenames
            if (trimmed.endsWith(".apk", ignoreCase = true) ||
                trimmed.endsWith(".apk`", ignoreCase = true) ||
                trimmed.endsWith(".dmg", ignoreCase = true) ||
                trimmed.endsWith(".dmg`", ignoreCase = true) ||
                trimmed.endsWith(".exe", ignoreCase = true) ||
                trimmed.endsWith(".deb", ignoreCase = true) ||
                trimmed.endsWith(".rpm", ignoreCase = true)
            ) {
                continue
            }

            // Remove inline markdown links or bare URLs pointing to GitHub, Discord, or promo/social sites
            var cleanLine = line
                .replace(Regex("""\[([^\]]+)\]\(https?://(?:github\.com|discord\.(?:gg|com)|buymeacoffee\.com|ko-fi\.com|patreon\.com|paypal\.(?:com|me)|liberapay\.com|opencollective\.com|twitter\.com|x\.com|t\.me|telegram\.me)[^)]*\)""", RegexOption.IGNORE_CASE), "$1")
                .replace(Regex("""\(\s*https?://(?:github\.com|discord\.(?:gg|com)|buymeacoffee\.com|ko-fi\.com|patreon\.com|paypal\.(?:com|me)|liberapay\.com|opencollective\.com|twitter\.com|x\.com|t\.me|telegram\.me)\S*\s*\)""", RegexOption.IGNORE_CASE), "")
                .replace(Regex("""https?://(?:github\.com|discord\.(?:gg|com)|buymeacoffee\.com|ko-fi\.com|patreon\.com|paypal\.(?:com|me)|liberapay\.com|opencollective\.com|twitter\.com|x\.com|t\.me|telegram\.me)\S*""", RegexOption.IGNORE_CASE), "")

            // Adapt BitChord product branding to BASA without modifying package names or file paths
            cleanLine = cleanLine
                .replace(Regex("""(?<![./_])\bBit\s*Chord\b(?![./_])""", RegexOption.IGNORE_CASE), "BASA")

            keptLines.add(cleanLine)
        }

        val result = keptLines.joinToString("\n")
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()

        return if (result.isBlank()) null else result
    }

    /**
     * Wipes any APK left over from an old run. Preserves an in-progress or completed
     * download matching the current available version so background updates survive restarts.
     */
    suspend fun clearCache(context: Context) = withContext(Dispatchers.IO) {
        if (AppUpdateService.isRunning) return@withContext
        val dir = File(context.cacheDir, CACHE_SUBDIR)
        val files = dir.listFiles() ?: return@withContext
        val latest = _available.value?.version
        for (file in files) {
            if (latest != null && file.name == "basa-$latest.apk" && file.length() > 0) {
                val marker = File(dir, "basa-$latest.apk.ready")
                if (marker.exists()) {
                    if (verifyDownloadedApk(context, file) == null) {
                        _download.value = DownloadState.Ready(file)
                        continue
                    } else {
                        marker.delete()
                    }
                }
            }
            if (latest != null && file.name == "basa-$latest.apk.ready") {
                continue
            }
            file.delete()
        }
    }

    /**
     * Pick this device's APK: its own ABI split first, then the universal file.
     * Every asset's published digest and size travel with it so the download
     * can be verified before the installer sees it.
     */
    internal fun selectUpdateApk(
        release: JsonObject,
        supportedAbis: List<String>,
        prefix: String,
    ): UpdateAsset? {
        val apks = release["assets"]?.jsonArray
            ?.mapNotNull { it as? JsonObject }
            ?.mapNotNull { asset ->
                val name = asset["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val url = asset["browser_download_url"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val ours = name.startsWith(prefix, ignoreCase = true) &&
                    name.endsWith(".apk", ignoreCase = true) &&
                    asset["state"]?.jsonPrimitive?.contentOrNull == "uploaded"
                if (!ours) return@mapNotNull null
                val digest = asset["digest"]?.jsonPrimitive?.contentOrNull
                    ?.removePrefix("sha256:")
                    ?.takeIf { it.length == 64 }
                val size = asset["size"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
                UpdateAsset(name, url, digest, size)
            }
            .orEmpty()

        supportedAbis.forEach { abi ->
            apks.firstOrNull { it.name.substringBeforeLast('.').endsWith("_$abi", ignoreCase = true) }
                ?.let { return it }
        }
        return apks.firstOrNull { asset ->
            asset.name.substringBeforeLast('.').substringAfter(prefix).none { it == '_' }
        }
    }

    /**
     * Fallback asset matcher for BASA releases whose APK naming embeds architecture or
     * "universal" differently from `<prefix>vX.Y.Z_<abi>.apk` (e.g. Gradle's default
     * `BASA-prod-arm64-v8a-release.apk`).
     */
    internal fun selectBasaFallbackApk(
        release: JsonObject,
        supportedAbis: List<String>,
        isTv: Boolean,
    ): UpdateAsset? = runCatching {
        val assets = release["assets"]?.jsonArray
            ?.mapNotNull { it as? JsonObject }
            ?: emptyList()

        val uploadedApks = assets.filter { asset ->
            val name = asset["name"]?.jsonPrimitive?.contentOrNull ?: ""
            name.endsWith(".apk", ignoreCase = true) &&
                !name.contains("wear", ignoreCase = true) &&
                name.contains("-tv", ignoreCase = true) == isTv &&
                asset["state"]?.jsonPrimitive?.contentOrNull == "uploaded"
        }

        val basaApks = uploadedApks.filter { asset ->
            (asset["name"]?.jsonPrimitive?.contentOrNull ?: "").contains("basa", ignoreCase = true)
        }

        fun pickByAbiOrUniversal(pool: List<JsonObject>): JsonObject? {
            for (abi in supportedAbis) {
                pool.firstOrNull { asset ->
                    (asset["name"]?.jsonPrimitive?.contentOrNull ?: "").contains(abi, ignoreCase = true)
                }?.let { return it }
            }
            return pool.firstOrNull { asset ->
                (asset["name"]?.jsonPrimitive?.contentOrNull ?: "").contains("universal", ignoreCase = true)
            } ?: pool.firstOrNull()
        }

        val targetAsset = pickByAbiOrUniversal(basaApks) ?: pickByAbiOrUniversal(uploadedApks)

        targetAsset?.let { asset ->
            val name = asset["name"]?.jsonPrimitive?.contentOrNull ?: return@let null
            val url = asset["browser_download_url"]?.jsonPrimitive?.contentOrNull ?: return@let null
            val digest = asset["digest"]?.jsonPrimitive?.contentOrNull
                ?.removePrefix("sha256:")
                ?.takeIf { it.length == 64 }
            val size = asset["size"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
            UpdateAsset(name, url, digest, size)
        }
    }.getOrNull()

    /**
     * Starts the background update service so the download runs in a foreground service
     * with wake lock, continuing even if the app closes or the mobile sleeps.
     */
    fun startDownload(context: Context) {
        val info = _available.value ?: return
        val url = info.apkUrl ?: return
        downloadCancelled = false
        _download.value = DownloadState.Downloading(0f)
        val intent = Intent(context, AppUpdateService::class.java).apply {
            action = AppUpdateService.ACTION_START
            putExtra(AppUpdateService.EXTRA_URL, url)
            putExtra(AppUpdateService.EXTRA_VERSION, info.version)
            info.apkSha256?.let { putExtra(AppUpdateService.EXTRA_SHA256, it) }
            info.apkSize?.let { putExtra(AppUpdateService.EXTRA_SIZE, it) }
        }
        ContextCompat.startForegroundService(context, intent)
    }

    /**
     * Backward-compatible coroutine helper that triggers the background download service.
     */
    suspend fun downloadApk(context: Context) {
        startDownload(context)
    }

    /** Stops an in-flight download and cancels the background update service. */
    @JvmOverloads
    fun cancelDownload(context: Context? = null) {
        downloadCancelled = true
        _download.value = DownloadState.Idle
        context?.let { ctx ->
            val intent = Intent(ctx, AppUpdateService::class.java).apply {
                action = AppUpdateService.ACTION_CANCEL
            }
            ctx.startService(intent)
        }
    }

    /** Back to square one after a failure, so the dialog offers Download again. */
    fun resetDownload() {
        _download.value = DownloadState.Idle
    }

    /**
     * Builds the Intent to hand a downloaded APK to the system package installer.
     */
    fun getInstallIntent(context: Context, file: File): Intent {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            return Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
                .setData(Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        return Intent(Intent.ACTION_INSTALL_PACKAGE)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
            .putExtra(Intent.EXTRA_RETURN_RESULT, true)
            .addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_ACTIVITY_NEW_TASK,
            )
    }

    /**
     * Hands a downloaded APK to the system installer after verifying package identity,
     * versionCode monotonicity, and signing certificate compatibility.
     */
    fun installApk(context: Context, file: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            val opened = runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
                        .setData(Uri.parse("package:${context.packageName}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }.isSuccess
            if (!opened) {
                _download.value = DownloadState.Failed(
                    "Enable \"Install unknown apps\" permission for BASA to install updates.",
                )
            }
            return
        }
        val compatibilityError = verifyDownloadedApk(context, file)
        if (compatibilityError != null) {
            file.delete()
            File(file.parentFile, "${file.name}.ready").delete()
            _download.value = DownloadState.Failed(compatibilityError)
            return
        }
        val started = runCatching {
            val intent = getInstallIntent(context, file)
            context.startActivity(intent)
        }
        if (started.isFailure) {
            _download.value = DownloadState.Failed(
                started.exceptionOrNull()?.message ?: "Unable to open the system package installer.",
            )
        }
    }

    /**
     * Validates that [file] is a readable APK matching the installed package ID,
     * has a non-downgrading versionCode, and shares at least one signing certificate
     * SHA-256 digest with the currently installed app. Returns null if compatible.
     */
    internal fun verifyDownloadedApk(context: Context, file: File): String? {
        if (!file.exists() || file.length() <= 0L) {
            return "Downloaded APK file is missing or empty."
        }
        val pm = context.packageManager
        @Suppress("DEPRECATION")
        val signingFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        val archive = runCatching { pm.getPackageArchiveInfo(file.absolutePath, signingFlag) }.getOrNull()
        if (!isExpectedPackage(archive?.packageName, context.packageName)) {
            return "Downloaded APK is not ${context.packageName}."
        }
        val installed = runCatching { pm.getPackageInfo(context.packageName, signingFlag) }.getOrNull()
        if (installed != null) {
            val archiveCode = PackageInfoCompat.getLongVersionCode(archive!!)
            val installedCode = PackageInfoCompat.getLongVersionCode(installed)
            if (!isCompatibleVersionCode(archiveCode, installedCode)) {
                return "Downloaded update (versionCode $archiveCode) is older than the installed version ($installedCode)."
            }
            val archiveCerts = signingCertificateDigests(archive)
            val installedCerts = signingCertificateDigests(installed)
            if (!hasMatchingSigningCertificate(archiveCerts, installedCerts)) {
                return "Update signing certificate does not match the installed app. Back up your data, uninstall this build, and install the new release manually."
            }
        }
        return null
    }

    internal fun signingCertificateDigests(info: PackageInfo?): Set<String> {
        if (info == null) return emptySet()
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = info.signingInfo ?: return emptySet()
            if (signingInfo.hasMultipleSigners()) {
                signingInfo.apkContentsSigners
            } else {
                signingInfo.signingCertificateHistory
            }
        } else {
            @Suppress("DEPRECATION")
            info.signatures
        } ?: return emptySet()

        return signatures.mapNotNull { sig ->
            runCatching {
                MessageDigest.getInstance("SHA-256")
                    .digest(sig.toByteArray())
                    .joinToString("") { "%02x".format(Locale.ROOT, it) }
            }.getOrNull()
        }.toSet()
    }

    /** Whether [archiveDigests] and [installedDigests] share at least one signing certificate SHA-256. */
    internal fun hasMatchingSigningCertificate(
        archiveDigests: Set<String>,
        installedDigests: Set<String>,
    ): Boolean = archiveDigests.isNotEmpty() &&
        installedDigests.isNotEmpty() &&
        archiveDigests.any { it in installedDigests }

    /** Whether [archiveVersionCode] can update [installedVersionCode] without a downgrade. */
    internal fun isCompatibleVersionCode(archiveVersionCode: Long, installedVersionCode: Long): Boolean =
        archiveVersionCode >= installedVersionCode

    /** Whether a downloaded APK's package is the one installed; an unreadable archive is not. */
    internal fun isExpectedPackage(archivePackage: String?, ownPackage: String): Boolean =
        archivePackage != null && archivePackage == ownPackage

    /** A version split into its numeric dotted parts and whether it carries a "-suffix" (e.g. "-beta2"). */
    private data class ParsedVersion(val parts: List<Int>, val isPreRelease: Boolean)

    private fun parseVersion(raw: String): ParsedVersion {
        val dash = raw.indexOf('-')
        val base = if (dash >= 0) raw.substring(0, dash) else raw
        return ParsedVersion(base.split(".").map { it.toIntOrNull() ?: 0 }, dash >= 0)
    }

    /**
     * Numeric, dot-separated comparison — "1.10" outranks "1.9" — with one
     * extra rule: a "-betaN" build (see the debug build type's
     * `versionNameSuffix` in app/build.gradle.kts) is treated as older than a
     * plain release of the same numbers, since the beta by definition predates
     * the tag it was testing toward. Without this, a beta and the release it
     * matches compare equal and testers never get nudged onto the real build.
     */
    private fun isNewer(latest: String, current: String): Boolean {
        val l = parseVersion(latest)
        val c = parseVersion(current)
        for (i in 0 until maxOf(l.parts.size, c.parts.size)) {
            val a = l.parts.getOrElse(i) { 0 }
            val b = c.parts.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        return c.isPreRelease && !l.isPreRelease
    }
}
