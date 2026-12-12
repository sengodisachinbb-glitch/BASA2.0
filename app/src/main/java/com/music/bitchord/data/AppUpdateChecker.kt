package com.music.bitchord.data

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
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
        val apkFileName: String? = null,
    )

    internal data class UpdateAsset(
        val name: String,
        val url: String,
        val sha256: String?,
        val size: Long?,
    )

    const val CACHE_SUBDIR = "updates"
    private const val PREFS_NAME = "basa_update_state"
    private const val PREF_INCOMPAT_VERSION = "incompat_version"
    private const val PREF_INCOMPAT_SHA256 = "incompat_sha256"
    private const val PREF_INCOMPAT_APK_URL = "incompat_apk_url"
    private const val PREF_INCOMPAT_RELEASE_URL = "incompat_release_url"
    private const val PREF_INCOMPAT_APK_NAME = "incompat_apk_name"
    private const val PREF_INCOMPAT_INSTALLED_CERTS = "incompat_installed_certs"
    private const val PREF_INCOMPAT_INCOMING_CERTS = "incompat_incoming_certs"
    private const val PREF_DISMISSED_MIGRATION_KEY = "dismissed_migration_key"

    enum class FailureReason {
        TRANSIENT,
        INSTALL_PERMISSION,
        INSTALL_CANCELLED,
        INSTALL_FAILED,
        INCOMPATIBLE_UPDATE,
    }

    internal data class SigningIdentity(
        val currentSigners: Set<String>,
        val lineageHistory: List<String>,
        val hasMultipleSigners: Boolean,
    )

    internal data class IncompatibleRecord(
        val version: String,
        val apkSha256: String,
        val apkUrl: String?,
        val releaseUrl: String,
        val apkFileName: String?,
        val installedDigests: Set<String>,
        val incomingDigests: Set<String>,
    ) {
        fun matches(
            candidateVersion: String,
            candidateSha256: String?,
            currentInstalledDigests: Set<String>,
        ): Boolean {
            if (installedDigests.isEmpty() || currentInstalledDigests.isEmpty()) return false
            if (installedDigests != currentInstalledDigests) return false
            if (version != candidateVersion) return false
            if (apkSha256.isNotEmpty() && !candidateSha256.isNullOrBlank()) {
                return apkSha256.equals(candidateSha256, ignoreCase = true)
            }
            return true
        }

        fun toMigrationState(): DownloadState.MigrationRequired =
            DownloadState.MigrationRequired(
                version = version,
                installedDigests = installedDigests,
                incomingDigests = incomingDigests,
                apkUrl = apkUrl,
                releaseUrl = releaseUrl,
                apkFileName = apkFileName,
            )
    }

    internal sealed interface VerificationResult {
        data object Compatible : VerificationResult
        data class SigningMismatch(
            val installedDigests: Set<String>,
            val incomingDigests: Set<String>,
        ) : VerificationResult

        data class Invalid(
            val message: String,
            val reason: FailureReason,
        ) : VerificationResult
    }

    sealed interface InstallLaunchResult {
        data class Launch(val intent: Intent) : InstallLaunchResult
        data object Blocked : InstallLaunchResult
    }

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
        data class Failed(
            val message: String,
            val reason: FailureReason = FailureReason.TRANSIENT,
            val cachedFile: File? = null,
        ) : DownloadState

        data class MigrationRequired(
            val version: String,
            val installedDigests: Set<String>,
            val incomingDigests: Set<String>,
            val apkUrl: String?,
            val releaseUrl: String,
            val apkFileName: String?,
        ) : DownloadState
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
                val info = UpdateInfo(
                    version = latest,
                    releaseUrl = url,
                    apkUrl = asset.url,
                    apkSha256 = asset.sha256,
                    apkSize = asset.size,
                    notes = notes,
                    apkFileName = asset.name,
                )
                _available.value = info
                if (context != null) {
                    clearIncompatibleIfResolved(context, BuildConfig.VERSION_NAME)
                    val migration = restoreIncompatibleIfMatches(context, info)
                    if (migration != null) {
                        _download.value = migration
                    } else if (!AppUpdateService.isRunning) {
                        val dir = File(context.cacheDir, CACHE_SUBDIR)
                        val target = File(dir, "basa-$latest.apk")
                        val readyMarker = File(dir, "basa-$latest.apk.ready")
                        if (target.exists() && readyMarker.exists() && target.length() > 0) {
                            when (val verified = verifyDownloadedApkDetailed(context, target)) {
                                VerificationResult.Compatible -> {
                                    _download.value = DownloadState.Ready(target)
                                }
                                is VerificationResult.SigningMismatch -> {
                                    recordIncompatibleUpdate(
                                        context = context,
                                        version = latest,
                                        apkSha256 = asset.sha256,
                                        apkUrl = asset.url,
                                        releaseUrl = url,
                                        apkFileName = asset.name,
                                        installedDigests = verified.installedDigests,
                                        incomingDigests = verified.incomingDigests,
                                    )
                                }
                                is VerificationResult.Invalid -> {
                                    target.delete()
                                    readyMarker.delete()
                                }
                            }
                        }
                    }
                }
            } else {
                _available.value = null
                if (!AppUpdateService.isRunning && _download.value !is DownloadState.Downloading) {
                    _download.value = DownloadState.Idle
                }
                if (context != null) {
                    cleanupAlreadyInstalledState(context)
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
     * Wipes any APK left over from an old run or already-installed version.
     * Preserves a valid downloaded update matching the latest available newer version
     * so background downloads survive process restarts cleanly.
     */
    suspend fun clearCache(context: Context) = withContext(Dispatchers.IO) {
        if (AppUpdateService.isRunning) return@withContext
        val dir = File(context.cacheDir, CACHE_SUBDIR)
        val files = dir.listFiles() ?: return@withContext
        val latest = _available.value?.version
        val keepVersion = latest?.takeIf { isNewer(it, BuildConfig.VERSION_NAME) }
        for (file in files) {
            val fileVersion = parseCachedVersionFromFilename(file.name)
            val matchesKeepVersion = keepVersion != null && fileVersion == keepVersion
            if (!matchesKeepVersion) {
                file.delete()
                continue
            }
            if (file.name == "basa-$keepVersion.apk") {
                val marker = File(dir, "basa-$keepVersion.apk.ready")
                if (file.length() > 0L && marker.exists()) {
                    when (val verified = verifyDownloadedApkDetailed(context, file)) {
                        VerificationResult.Compatible -> {
                            _download.value = DownloadState.Ready(file)
                            continue
                        }
                        is VerificationResult.SigningMismatch -> {
                            val info = _available.value
                            recordIncompatibleUpdate(
                                context = context,
                                version = keepVersion,
                                apkSha256 = info?.apkSha256,
                                apkUrl = info?.apkUrl,
                                releaseUrl = info?.releaseUrl.orEmpty(),
                                apkFileName = info?.apkFileName,
                                installedDigests = verified.installedDigests,
                                incomingDigests = verified.incomingDigests,
                            )
                            continue
                        }
                        is VerificationResult.Invalid -> {
                            marker.delete()
                            file.delete()
                        }
                    }
                } else {
                    marker.delete()
                    file.delete()
                }
            } else if (file.name == "basa-$keepVersion.apk.ready") {
                val apkFile = File(dir, "basa-$keepVersion.apk")
                if (!apkFile.exists() || apkFile.length() <= 0L) {
                    file.delete()
                }
            } else if (file.name == "basa-$keepVersion.apk.part") {
                // Keep partial download only when its version is still newer and not already incompatible.
                val currentDownload = _download.value
                if (currentDownload is DownloadState.MigrationRequired) {
                    file.delete()
                }
            } else {
                file.delete()
            }
        }
    }

    /**
     * Called when resuming to foreground or after an update completes so any
     * stale notice/notification for the already-installed version is dismissed.
     */
    fun syncWithInstalledVersion(context: Context) {
        val currentAvailable = _available.value
        if (currentAvailable != null && !isNewer(currentAvailable.version, BuildConfig.VERSION_NAME)) {
            cleanupAlreadyInstalledState(context)
            return
        }
        clearIncompatibleIfResolved(context, BuildConfig.VERSION_NAME)
        val ready = _download.value as? DownloadState.Ready
        if (ready != null && (!ready.file.exists() || ready.file.length() <= 0L)) {
            File(ready.file.parentFile, "${ready.file.name}.ready").delete()
            _download.value = DownloadState.Idle
        }
    }

    /**
     * Called on first launch of a higher versionCode so leftover installer APKs,
     * notifications, and prior migration warnings are cleaned up automatically.
     */
    fun cleanupAfterSuccessfulUpdate(context: Context) {
        cleanupAlreadyInstalledState(context)
        prefs(context).edit().clear().apply()
    }

    private fun cleanupAlreadyInstalledState(context: Context) {
        _available.value = null
        if (!AppUpdateService.isRunning && _download.value !is DownloadState.Downloading) {
            _download.value = DownloadState.Idle
        }
        AppUpdateService.cancelNotification(context)
        val dir = File(context.cacheDir, CACHE_SUBDIR)
        runCatching {
            dir.listFiles()?.forEach { file ->
                if (!AppUpdateService.isRunning) {
                    file.delete()
                }
            }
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
        if (!isNewer(info.version, BuildConfig.VERSION_NAME)) {
            cleanupAlreadyInstalledState(context)
            return
        }
        val currentState = _download.value
        if (currentState is DownloadState.MigrationRequired && currentState.version == info.version) {
            return
        }
        restoreIncompatibleIfMatches(context, info)?.let { migration ->
            _download.value = migration
            return
        }
        val url = info.apkUrl ?: return
        if (AppUpdateService.isRunning) return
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

    /** Returns whether Android allows BASA to request package installation. */
    fun canRequestPackageInstalls(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context.packageManager.canRequestPackageInstalls()

    /** Builds the Intent to open Android's "Install unknown apps" permission screen for BASA. */
    fun getInstallPermissionIntent(context: Context): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
            .setData(Uri.parse("package:${context.packageName}"))

    /**
     * Builds the Intent to hand a downloaded APK to the system package installer.
     * Pass [forActivityResult] = true when launching from an ActivityResultLauncher
     * so Android returns [Activity.RESULT_OK] / [Activity.RESULT_CANCELED] reliably.
     */
    @JvmOverloads
    fun getInstallIntent(context: Context, file: File, forActivityResult: Boolean = false): Intent {
        if (!canRequestPackageInstalls(context)) {
            return getInstallPermissionIntent(context).apply {
                if (!forActivityResult) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        return Intent(Intent.ACTION_INSTALL_PACKAGE)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
            .putExtra(Intent.EXTRA_RETURN_RESULT, true)
            .apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (!forActivityResult) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
    }

    /**
     * Validates [file] and returns a launchable installer Intent for ActivityResult-based
     * installation, or transitions state to [DownloadState.MigrationRequired] / [DownloadState.Failed]
     * when blocked. Preserves [file] on permission denial or user cancellation.
     */
    fun prepareInstallIntent(
        context: Context,
        file: File,
        forActivityResult: Boolean = true,
    ): InstallLaunchResult {
        if (!canRequestPackageInstalls(context)) {
            _download.value = DownloadState.Failed(
                message = "Allow \"Install unknown apps\" for BASA in Settings, then try installing again.",
                reason = FailureReason.INSTALL_PERMISSION,
                cachedFile = file,
            )
            return InstallLaunchResult.Blocked
        }
        when (val result = verifyDownloadedApkDetailed(context, file)) {
            VerificationResult.Compatible -> {
                _download.value = DownloadState.Ready(file)
                return InstallLaunchResult.Launch(getInstallIntent(context, file, forActivityResult))
            }
            is VerificationResult.SigningMismatch -> {
                val info = _available.value
                recordIncompatibleUpdate(
                    context = context,
                    version = info?.version ?: parseCachedVersionFromFilename(file.name).orEmpty(),
                    apkSha256 = info?.apkSha256,
                    apkUrl = info?.apkUrl,
                    releaseUrl = info?.releaseUrl.orEmpty(),
                    apkFileName = info?.apkFileName,
                    installedDigests = result.installedDigests,
                    incomingDigests = result.incomingDigests,
                )
                return InstallLaunchResult.Blocked
            }
            is VerificationResult.Invalid -> {
                file.delete()
                File(file.parentFile, "${file.name}.ready").delete()
                _download.value = DownloadState.Failed(result.message, result.reason)
                return InstallLaunchResult.Blocked
            }
        }
    }

    /** Updates state when the user denied "Install unknown apps" permission, keeping [file] cached. */
    fun onInstallPermissionDenied(file: File) {
        _download.value = DownloadState.Failed(
            message = "Install permission was denied. Allow \"Install unknown apps\" for BASA in Settings to install this update.",
            reason = FailureReason.INSTALL_PERMISSION,
            cachedFile = file,
        )
    }

    /**
     * Processes the result from Android's system package installer launched via ActivityResultLauncher.
     * Returns true if installation succeeded and the update UI should close.
     */
    fun onPackageInstallerResult(context: Context, file: File, resultCode: Int): Boolean {
        return when (resultCode) {
            Activity.RESULT_OK -> {
                cleanupAfterSuccessfulUpdate(context)
                true
            }
            Activity.RESULT_CANCELED -> {
                if (file.exists() && file.length() > 0L) {
                    _download.value = DownloadState.Failed(
                        message = "Installation was cancelled. Your downloaded update is still ready to install.",
                        reason = FailureReason.INSTALL_CANCELLED,
                        cachedFile = file,
                    )
                } else {
                    _download.value = DownloadState.Failed(
                        message = "Installation was cancelled.",
                        reason = FailureReason.TRANSIENT,
                    )
                }
                false
            }
            else -> {
                if (file.exists() && file.length() > 0L) {
                    when (val recheck = verifyDownloadedApkDetailed(context, file)) {
                        is VerificationResult.SigningMismatch -> {
                            val info = _available.value
                            recordIncompatibleUpdate(
                                context = context,
                                version = info?.version ?: parseCachedVersionFromFilename(file.name).orEmpty(),
                                apkSha256 = info?.apkSha256,
                                apkUrl = info?.apkUrl,
                                releaseUrl = info?.releaseUrl.orEmpty(),
                                apkFileName = info?.apkFileName,
                                installedDigests = recheck.installedDigests,
                                incomingDigests = recheck.incomingDigests,
                            )
                        }
                        else -> {
                            _download.value = DownloadState.Failed(
                                message = "The Android package installer could not finish the update (code $resultCode). You can retry installing or re-download.",
                                reason = FailureReason.INSTALL_FAILED,
                                cachedFile = file,
                            )
                        }
                    }
                } else {
                    _download.value = DownloadState.Failed(
                        message = "The Android package installer could not finish the update (code $resultCode).",
                        reason = FailureReason.TRANSIENT,
                    )
                }
                false
            }
        }
    }

    /**
     * Hands a downloaded APK to the system installer after verifying package identity,
     * versionCode monotonicity, and signing certificate compatibility.
     */
    fun installApk(context: Context, file: File) {
        if (!canRequestPackageInstalls(context)) {
            val opened = runCatching {
                context.startActivity(
                    getInstallPermissionIntent(context).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }.isSuccess
            if (!opened) {
                _download.value = DownloadState.Failed(
                    message = "Enable \"Install unknown apps\" permission for BASA to install updates.",
                    reason = FailureReason.INSTALL_PERMISSION,
                    cachedFile = file,
                )
            }
            return
        }
        when (val result = prepareInstallIntent(context, file, forActivityResult = false)) {
            is InstallLaunchResult.Launch -> {
                val started = runCatching { context.startActivity(result.intent) }
                if (started.isFailure) {
                    _download.value = DownloadState.Failed(
                        message = started.exceptionOrNull()?.message ?: "Unable to open the system package installer.",
                        reason = FailureReason.INSTALL_FAILED,
                        cachedFile = file,
                    )
                }
            }
            InstallLaunchResult.Blocked -> Unit
        }
    }

    /**
     * Validates [file] against installed package ID, monotonic versionCode, and
     * Android signing identity / v3 lineage compatibility. Returns null if compatible.
     */
    internal fun verifyDownloadedApk(context: Context, file: File): String? =
        when (val result = verifyDownloadedApkDetailed(context, file)) {
            VerificationResult.Compatible -> null
            is VerificationResult.SigningMismatch ->
                "Update signing certificate does not match the installed app. Back up your data, uninstall this build, and install the new release manually."
            is VerificationResult.Invalid -> result.message
        }

    internal fun verifyDownloadedApkDetailed(context: Context, file: File): VerificationResult {
        if (!file.exists() || file.length() <= 0L) {
            return VerificationResult.Invalid(
                message = "Downloaded APK file is missing or empty.",
                reason = FailureReason.TRANSIENT,
            )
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
            return VerificationResult.Invalid(
                message = "Downloaded APK is not ${context.packageName}.",
                reason = FailureReason.INCOMPATIBLE_UPDATE,
            )
        }
        val installed = runCatching { pm.getPackageInfo(context.packageName, signingFlag) }.getOrNull()
        if (installed != null) {
            val archiveCode = PackageInfoCompat.getLongVersionCode(archive!!)
            val installedCode = PackageInfoCompat.getLongVersionCode(installed)
            if (!isCompatibleVersionCode(archiveCode, installedCode)) {
                return VerificationResult.Invalid(
                    message = "Downloaded update (versionCode $archiveCode) is older than the installed version ($installedCode).",
                    reason = FailureReason.INCOMPATIBLE_UPDATE,
                )
            }
            val installedIdentity = signingIdentity(installed)
            val archiveIdentity = signingIdentity(archive)
            if (!isSigningCompatible(
                    installed = installedIdentity,
                    archive = archiveIdentity,
                    supportsLineage = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P,
                )
            ) {
                return VerificationResult.SigningMismatch(
                    installedDigests = installedIdentity.currentSigners,
                    incomingDigests = archiveIdentity.currentSigners,
                )
            }
        }
        return VerificationResult.Compatible
    }

    internal fun signingIdentity(info: PackageInfo?): SigningIdentity {
        if (info == null) return SigningIdentity(emptySet(), emptyList(), hasMultipleSigners = false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = info.signingInfo
                ?: return SigningIdentity(emptySet(), emptyList(), hasMultipleSigners = false)
            val multiple = signingInfo.hasMultipleSigners()
            val current = signingInfo.apkContentsSigners.toSha256List()
            val history = if (multiple) emptyList() else signingInfo.signingCertificateHistory.toSha256List()
            return SigningIdentity(
                currentSigners = current.toSet(),
                lineageHistory = if (history.isNotEmpty()) history else current,
                hasMultipleSigners = multiple,
            )
        }
        @Suppress("DEPRECATION")
        val legacy = info.signatures.toSha256List()
        return SigningIdentity(
            currentSigners = legacy.toSet(),
            lineageHistory = legacy,
            hasMultipleSigners = legacy.size > 1,
        )
    }

    private fun Array<Signature>?.toSha256List(): List<String> =
        this?.mapNotNull { sig ->
            runCatching {
                MessageDigest.getInstance("SHA-256")
                    .digest(sig.toByteArray())
                    .joinToString("") { "%02x".format(Locale.ROOT, it) }
            }.getOrNull()
        }.orEmpty()

    internal fun signingCertificateDigests(info: PackageInfo?): Set<String> =
        signingIdentity(info).currentSigners

    /**
     * Checks whether [archive] can upgrade [installed] under Android PackageManager rules:
     * - Multiple signers require exact certificate set equality.
     * - Single signer matches directly when [installed] and [archive] share the active signer.
     * - On Android 9+ ([supportsLineage] == true), also accepts a valid v3/v3.1
     *   SigningCertificateLineage where [archive.lineageHistory] chains cleanly from
     *   [installed]'s active signer up to [archive]'s active signer.
     */
    internal fun isSigningCompatible(
        installed: SigningIdentity,
        archive: SigningIdentity,
        supportsLineage: Boolean = true,
    ): Boolean {
        if (installed.currentSigners.isEmpty() || archive.currentSigners.isEmpty()) return false
        if (installed.hasMultipleSigners || archive.hasMultipleSigners) {
            return installed.currentSigners == archive.currentSigners
        }
        val installedActive = installed.currentSigners.singleOrNull() ?: return false
        val archiveActive = archive.currentSigners.singleOrNull() ?: return false
        if (installedActive == archiveActive) return true
        if (!supportsLineage) return false
        return archive.lineageHistory.size > 1 &&
            archive.lineageHistory.last() == archiveActive &&
            installedActive in archive.lineageHistory
    }

    /** Whether [archiveDigests] and [installedDigests] share at least one signing certificate SHA-256. */
    internal fun hasMatchingSigningCertificate(
        archiveDigests: Set<String>,
        installedDigests: Set<String>,
    ): Boolean = archiveDigests.isNotEmpty() &&
        installedDigests.isNotEmpty() &&
        archiveDigests.any { it in installedDigests }

    internal fun recordIncompatibleUpdate(
        context: Context,
        version: String,
        apkSha256: String?,
        apkUrl: String?,
        releaseUrl: String,
        apkFileName: String?,
        installedDigests: Set<String>,
        incomingDigests: Set<String>,
    ) {
        val migration = DownloadState.MigrationRequired(
            version = version,
            installedDigests = installedDigests,
            incomingDigests = incomingDigests,
            apkUrl = apkUrl,
            releaseUrl = releaseUrl,
            apkFileName = apkFileName,
        )
        prefs(context).edit()
            .putString(PREF_INCOMPAT_VERSION, version)
            .putString(PREF_INCOMPAT_SHA256, apkSha256.orEmpty())
            .putString(PREF_INCOMPAT_APK_URL, apkUrl)
            .putString(PREF_INCOMPAT_RELEASE_URL, releaseUrl)
            .putString(PREF_INCOMPAT_APK_NAME, apkFileName)
            .putString(PREF_INCOMPAT_INSTALLED_CERTS, installedDigests.sorted().joinToString(","))
            .putString(PREF_INCOMPAT_INCOMING_CERTS, incomingDigests.sorted().joinToString(","))
            .apply()

        val dir = File(context.cacheDir, CACHE_SUBDIR)
        runCatching { dir.listFiles()?.forEach { it.delete() } }
        _download.value = migration
    }

    internal fun restoreIncompatibleIfMatches(
        context: Context,
        info: UpdateInfo,
    ): DownloadState.MigrationRequired? {
        val record = readIncompatibleRecord(context) ?: return null
        val currentInstalled = installedSigningDigests(context)
        if (!record.matches(info.version, info.apkSha256, currentInstalled)) {
            return null
        }
        return record.copy(
            apkUrl = info.apkUrl ?: record.apkUrl,
            releaseUrl = info.releaseUrl.ifBlank { record.releaseUrl },
            apkFileName = info.apkFileName ?: record.apkFileName,
        ).toMigrationState()
    }

    internal fun isMigrationPromptSuppressed(
        context: Context,
        migration: DownloadState.MigrationRequired,
    ): Boolean {
        val stored = prefs(context).getString(PREF_DISMISSED_MIGRATION_KEY, null) ?: return false
        return stored == migrationKey(migration.version, migration.installedDigests)
    }

    fun suppressMigrationAutoPopup(
        context: Context,
        migration: DownloadState.MigrationRequired,
    ) {
        prefs(context).edit()
            .putString(PREF_DISMISSED_MIGRATION_KEY, migrationKey(migration.version, migration.installedDigests))
            .apply()
    }

    private fun clearIncompatibleIfResolved(context: Context, installedVersion: String) {
        val record = readIncompatibleRecord(context) ?: return
        val currentInstalled = installedSigningDigests(context)
        val versionInstalled = !isNewer(record.version, installedVersion)
        val certChanged = currentInstalled.isNotEmpty() &&
            record.installedDigests.isNotEmpty() &&
            currentInstalled != record.installedDigests
        if (versionInstalled || certChanged) {
            prefs(context).edit()
                .remove(PREF_INCOMPAT_VERSION)
                .remove(PREF_INCOMPAT_SHA256)
                .remove(PREF_INCOMPAT_APK_URL)
                .remove(PREF_INCOMPAT_RELEASE_URL)
                .remove(PREF_INCOMPAT_APK_NAME)
                .remove(PREF_INCOMPAT_INSTALLED_CERTS)
                .remove(PREF_INCOMPAT_INCOMING_CERTS)
                .remove(PREF_DISMISSED_MIGRATION_KEY)
                .apply()
        }
    }

    private fun readIncompatibleRecord(context: Context): IncompatibleRecord? {
        val p = prefs(context)
        val version = p.getString(PREF_INCOMPAT_VERSION, null)?.takeIf { it.isNotBlank() } ?: return null
        val installed = p.getString(PREF_INCOMPAT_INSTALLED_CERTS, null)
            ?.split(',')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.toSet()
            .orEmpty()
        if (installed.isEmpty()) return null
        val incoming = p.getString(PREF_INCOMPAT_INCOMING_CERTS, null)
            ?.split(',')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.toSet()
            .orEmpty()
        return IncompatibleRecord(
            version = version,
            apkSha256 = p.getString(PREF_INCOMPAT_SHA256, null).orEmpty(),
            apkUrl = p.getString(PREF_INCOMPAT_APK_URL, null),
            releaseUrl = p.getString(PREF_INCOMPAT_RELEASE_URL, null).orEmpty(),
            apkFileName = p.getString(PREF_INCOMPAT_APK_NAME, null),
            installedDigests = installed,
            incomingDigests = incoming,
        )
    }

    private fun installedSigningDigests(context: Context): Set<String> {
        @Suppress("DEPRECATION")
        val signingFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        val installed = runCatching { context.packageManager.getPackageInfo(context.packageName, signingFlag) }.getOrNull()
        return signingIdentity(installed).currentSigners
    }

    private fun migrationKey(version: String, installedDigests: Set<String>): String =
        "$version:${installedDigests.sorted().joinToString(",")}"

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    internal fun parseCachedVersionFromFilename(fileName: String): String? {
        if (!fileName.startsWith("basa-")) return null
        val rest = fileName.removePrefix("basa-")
        return when {
            rest.endsWith(".apk.ready") -> rest.removeSuffix(".apk.ready")
            rest.endsWith(".apk.part") -> rest.removeSuffix(".apk.part")
            rest.endsWith(".apk") -> rest.removeSuffix(".apk")
            else -> null
        }?.takeIf { it.isNotEmpty() }
    }

    internal fun isVersionNewer(latest: String, current: String): Boolean = isNewer(latest, current)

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
