package com.music.bitchord.ui.components

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.halilibo.richtext.markdown.Markdown
import com.halilibo.richtext.ui.RichTextStyle
import com.halilibo.richtext.ui.material3.RichText
import com.music.bitchord.R
import com.music.bitchord.data.AppUpdateChecker
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.stats.Backup
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.materials.ExperimentalHazeMaterialsApi
import dev.chrisbanes.haze.materials.HazeMaterials
import kotlinx.coroutines.launch
import java.io.File

/** UIAlertController's own metrics: fixed narrow width, 14pt corner, 44pt rows. */
internal val ALERT_WIDTH = 270.dp
internal val ALERT_CORNER = 14.dp
internal val ACTION_HEIGHT = 44.dp

/**
 * The dim behind the alert. Flat on purpose — the glass is the card, and
 * blurring the wallpaper *behind* it too leaves nothing for the card to be
 * frosted against, which is what made this read as a grey box before.
 */
internal val SCRIM_COLOR = Color.Black.copy(alpha = 0.28f)

private val DOWNLOAD_ROW_HEIGHT = 4.dp

/** How much of the card's height the release notes are allowed to fill before scrolling. */
private val NOTES_MAX_HEIGHT = 220.dp
private val MIGRATION_MAX_HEIGHT = 270.dp

sealed interface MigrationBackupState {
    data object Idle : MigrationBackupState
    data object Saving : MigrationBackupState
    data class Verified(val fileName: String) : MigrationBackupState
    data class Failed(val message: String) : MigrationBackupState
}

/**
 * Once-per-launch nudge that a newer build is on GitHub Releases — the top
 * bar's [Icons.Rounded.Upgrade][androidx.compose.material.icons.rounded.Upgrade]
 * icon is the quiet, always-there version of this; this is the one-time,
 * hard-to-miss version shown the moment the check comes back.
 *
 * Shaped like an iOS system alert, which is the same lineage as the rest of the
 * app's Apple Music styling: frosted card, hairline rules, full-width actions
 * stacked under the message rather than a Material button pair in the corner.
 *
 * The update round trip happens here rather than in a browser: Download pulls
 * the release's APK into the app cache (progress fills the hairline under the
 * message), then Install hands it to the system installer. Where the release
 * carries no APK at all, the actions fall back to opening the releases page.
 *
 * Sits over the whole app as an overlay rather than an Android [Dialog][androidx.compose.ui.window.Dialog]
 * so its glass can sample the same [HazeState] the rest of the app's frosted
 * surfaces use, the way [FrostedTopBar] and [MiniPlayer] already do.
 */
@Composable
fun AppUpdateOverlayHost(
    update: AppUpdateChecker.UpdateInfo,
    hazeState: HazeState,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val downloadState by AppUpdateChecker.download.collectAsStateWithLifecycle()
    var pendingInstallFile by remember { mutableStateOf<File?>(null) }
    var migrationBackupState by remember { mutableStateOf<MigrationBackupState>(MigrationBackupState.Idle) }
    val scope = rememberCoroutineScope()

    val migrationBackupLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { target ->
        if (target == null) return@rememberLauncherForActivityResult
        migrationBackupState = MigrationBackupState.Saving
        scope.launch {
            migrationBackupState = Backup.exportAndVerifyExternal(context, target).fold(
                onSuccess = { verified ->
                    MigrationBackupState.Verified(verified.displayName ?: Backup.suggestedName())
                },
                onFailure = { error ->
                    MigrationBackupState.Failed(
                        error.message ?: context.getString(R.string.unknown_error),
                    )
                },
            )
        }
    }

    val installApkLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val file = pendingInstallFile
        pendingInstallFile = null
        if (file != null) {
            val completed = AppUpdateChecker.onPackageInstallerResult(context, file, result.resultCode)
            if (completed) {
                onDismiss()
            }
        }
    }

    val installPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        val file = pendingInstallFile
        if (file != null) {
            if (AppUpdateChecker.canRequestPackageInstalls(context)) {
                when (val prep = AppUpdateChecker.prepareInstallIntent(context, file, forActivityResult = true)) {
                    is AppUpdateChecker.InstallLaunchResult.Launch -> {
                        val launched = runCatching { installApkLauncher.launch(prep.intent) }
                        if (launched.isFailure) {
                            pendingInstallFile = null
                            AppUpdateChecker.setDownloadState(
                                AppUpdateChecker.DownloadState.Failed(
                                    message = launched.exceptionOrNull()?.message ?: "Unable to open the system package installer.",
                                    reason = AppUpdateChecker.FailureReason.INSTALL_FAILED,
                                    cachedFile = file,
                                ),
                            )
                        }
                    }
                    AppUpdateChecker.InstallLaunchResult.Blocked -> {
                        pendingInstallFile = null
                    }
                }
            } else {
                pendingInstallFile = null
                AppUpdateChecker.onInstallPermissionDenied(file)
            }
        }
    }

    fun launchValidatedInstall(file: File) {
        when (val prep = AppUpdateChecker.prepareInstallIntent(context, file, forActivityResult = true)) {
            is AppUpdateChecker.InstallLaunchResult.Launch -> {
                pendingInstallFile = file
                val launched = runCatching { installApkLauncher.launch(prep.intent) }
                if (launched.isFailure) {
                    pendingInstallFile = null
                    AppUpdateChecker.setDownloadState(
                        AppUpdateChecker.DownloadState.Failed(
                            message = launched.exceptionOrNull()?.message ?: "Unable to open the system package installer.",
                            reason = AppUpdateChecker.FailureReason.INSTALL_FAILED,
                            cachedFile = file,
                        ),
                    )
                }
            }
            AppUpdateChecker.InstallLaunchResult.Blocked -> {
                if (!AppUpdateChecker.canRequestPackageInstalls(context)) {
                    pendingInstallFile = file
                    val opened = runCatching {
                        installPermissionLauncher.launch(AppUpdateChecker.getInstallPermissionIntent(context))
                    }
                    if (opened.isFailure) {
                        pendingInstallFile = null
                        AppUpdateChecker.onInstallPermissionDenied(file)
                    }
                }
            }
        }
    }

    UpdateAvailableDialog(
        version = update.version,
        notes = update.notes,
        hazeState = hazeState,
        onDismiss = onDismiss,
        onDownload = {
            val currentMigration = downloadState as? AppUpdateChecker.DownloadState.MigrationRequired
            if (currentMigration != null && currentMigration.version == update.version) {
                return@UpdateAvailableDialog
            }
            if (update.apkUrl != null) {
                AppUpdateChecker.startDownload(context)
            } else {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(update.releaseUrl)))
                onDismiss()
            }
        },
        onCancelDownload = {
            AppUpdateChecker.cancelDownload(context)
        },
        onInstall = {
            val installFile = (downloadState as? AppUpdateChecker.DownloadState.Ready)?.file
                ?: (downloadState as? AppUpdateChecker.DownloadState.Failed)?.cachedFile
            installFile?.let(::launchValidatedInstall)
        },
        onOpenInstallPermission = {
            val cached = (downloadState as? AppUpdateChecker.DownloadState.Failed)?.cachedFile
                ?: (downloadState as? AppUpdateChecker.DownloadState.Ready)?.file
            pendingInstallFile = cached
            val opened = runCatching {
                installPermissionLauncher.launch(AppUpdateChecker.getInstallPermissionIntent(context))
            }
            if (opened.isFailure && cached != null) {
                pendingInstallFile = null
                AppUpdateChecker.onInstallPermissionDenied(cached)
            }
        },
        onOpenReleasePage = {
            AppUpdateChecker.resetDownload()
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(update.releaseUrl)))
            onDismiss()
        },
        onMinimize = onDismiss,
        onBackupData = {
            migrationBackupLauncher.launch(Backup.suggestedName())
        },
        onDownloadCompatibleVersion = {
            val migration = downloadState as? AppUpdateChecker.DownloadState.MigrationRequired
            val targetUrl = migration?.apkUrl ?: update.apkUrl ?: update.releaseUrl
            if (targetUrl.isNotBlank()) {
                runCatching {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl)))
                }
            }
        },
        onRemindMigrationLater = {
            val migration = downloadState as? AppUpdateChecker.DownloadState.MigrationRequired
            if (migration != null) {
                AppUpdateChecker.suppressMigrationAutoPopup(context, migration)
            }
            onDismiss()
        },
        migrationBackupState = migrationBackupState,
    )
}

@OptIn(ExperimentalHazeMaterialsApi::class)
@Composable
fun UpdateAvailableDialog(
    version: String,
    notes: String?,
    hazeState: HazeState,
    onDismiss: () -> Unit,
    onDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    onInstall: () -> Unit,
    onOpenReleasePage: () -> Unit = {},
    onMinimize: () -> Unit = onDismiss,
    onBackupData: () -> Unit = {},
    onOpenInstallPermission: () -> Unit = {},
    onDownloadCompatibleVersion: () -> Unit = onOpenReleasePage,
    onRemindMigrationLater: () -> Unit = onDismiss,
    migrationBackupState: MigrationBackupState = MigrationBackupState.Idle,
    modifier: Modifier = Modifier,
) {
    val reduceDynamicBlur by AppSettings.reduceDynamicBlur.collectAsStateWithLifecycle()
    val state by AppUpdateChecker.download.collectAsStateWithLifecycle()
    val shape = RoundedCornerShape(ALERT_CORNER)

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(SCRIM_COLOR)
            // Tapping the scrim reads the same as Remind Me Later / Minimise — nothing
            // about this update is mandatory, so backing out of it should be as
            // easy as getting into it. Mid-download it closes the sheet;
            // the download keeps going in the background and the top-bar icon reopens this.
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
                onClick = onMinimize,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .width(ALERT_WIDTH)
                .clip(shape)
                .then(
                    if (reduceDynamicBlur) {
                        Modifier.background(MaterialTheme.colorScheme.surface)
                    } else {
                        Modifier.optimizedHazeEffect(
                            state = hazeState,
                            style = HazeMaterials.regular(MaterialTheme.colorScheme.surface),
                        )
                    },
                )
                // Swallows the tap before it reaches the scrim behind, so
                // touching the card itself never dismisses it.
                .clickable(
                    indication = null,
                    interactionSource = remember { MutableInteractionSource() },
                    onClick = {},
                ),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 19.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = stringResource(R.string.software_update),
                        style = MaterialTheme.typography.bodyLarge.copy(
                            fontSize = 17.sp,
                            fontWeight = FontWeight.W600,
                        ),
                        color = MaterialTheme.colorScheme.onSurface,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().align(Alignment.Center),
                    )
                    IconButton(
                        onClick = onMinimize,
                        modifier = Modifier
                            .size(24.dp)
                            .align(Alignment.CenterEnd),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = stringResource(R.string.minimise),
                            tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
                Text(
                    text = when (val current = state) {
                        is AppUpdateChecker.DownloadState.Downloading ->
                            stringResource(R.string.update_downloading_body, version)
                        is AppUpdateChecker.DownloadState.Ready ->
                            stringResource(R.string.update_ready_body, version)
                        is AppUpdateChecker.DownloadState.MigrationRequired ->
                            stringResource(R.string.update_migration_body, version)
                        is AppUpdateChecker.DownloadState.Failed -> when (current.reason) {
                            AppUpdateChecker.FailureReason.INSTALL_PERMISSION ->
                                stringResource(R.string.install_permission_body, version)
                            AppUpdateChecker.FailureReason.INSTALL_CANCELLED ->
                                stringResource(R.string.install_cancelled_body, version)
                            AppUpdateChecker.FailureReason.INSTALL_FAILED ->
                                stringResource(R.string.install_failed_body, version)
                            AppUpdateChecker.FailureReason.INCOMPATIBLE_UPDATE ->
                                stringResource(R.string.update_incompatible_body, version)
                            AppUpdateChecker.FailureReason.TRANSIENT ->
                                stringResource(R.string.update_failed_body, version)
                        }
                        else ->
                            stringResource(R.string.update_available_body, version)
                    },
                    modifier = Modifier.padding(top = 4.dp),
                    style = MaterialTheme.typography.bodyMedium.copy(
                        fontSize = 13.sp,
                        lineHeight = 17.sp,
                    ),
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center,
                )

                // The download's progress, drawn as a thin fill across a
                // hairline track — same weight as [AlertRule], so it reads as
                // part of the card rather than a widget bolted onto it.
                val downloading = state as? AppUpdateChecker.DownloadState.Downloading
                val failed = state as? AppUpdateChecker.DownloadState.Failed
                if (downloading != null || (failed != null && failed.reason == AppUpdateChecker.FailureReason.TRANSIENT)) {
                    Box(
                        Modifier
                            .padding(top = 12.dp)
                            .fillMaxWidth()
                            .height(DOWNLOAD_ROW_HEIGHT)
                            .clip(RoundedCornerShape(DOWNLOAD_ROW_HEIGHT / 2))
                            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.14f)),
                    ) {
                        if (downloading != null && downloading.fraction > 0f) {
                            Box(
                                Modifier
                                    .fillMaxWidth(downloading.fraction)
                                    .height(DOWNLOAD_ROW_HEIGHT)
                                    .clip(RoundedCornerShape(DOWNLOAD_ROW_HEIGHT / 2))
                                    .background(MaterialTheme.colorScheme.primary),
                            )
                        }
                    }
                    if (downloading != null) {
                        val percent = (downloading.fraction * 100).toInt().coerceIn(0, 100)
                        Text(
                            text = "$percent%",
                            modifier = Modifier.padding(top = 4.dp),
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                            ),
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                            textAlign = TextAlign.Center,
                        )
                    }
                }
                if (failed != null) {
                    Text(
                        text = failed.message,
                        modifier = Modifier.padding(top = 8.dp),
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                        ),
                        color = if (failed.reason == AppUpdateChecker.FailureReason.INSTALL_CANCELLED) {
                            MaterialTheme.colorScheme.onSurface.copy(alpha = 0.78f)
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                        textAlign = TextAlign.Center,
                    )
                }

                if (state is AppUpdateChecker.DownloadState.MigrationRequired) {
                    AlertRule(modifier = Modifier.padding(top = 12.dp))
                    Column(
                        modifier = Modifier
                            .padding(top = 10.dp)
                            .heightIn(max = MIGRATION_MAX_HEIGHT)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        Text(
                            text = stringResource(R.string.update_migration_explanation),
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontSize = 12.sp,
                                lineHeight = 16.sp,
                            ),
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.88f),
                        )
                        Text(
                            text = stringResource(R.string.update_migration_what_stays),
                            modifier = Modifier.padding(top = 8.dp),
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontSize = 11.sp,
                                lineHeight = 15.sp,
                            ),
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.78f),
                        )
                        Text(
                            text = stringResource(R.string.update_migration_what_excluded),
                            modifier = Modifier.padding(top = 4.dp),
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontSize = 11.sp,
                                lineHeight = 15.sp,
                            ),
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f),
                        )
                        when (val backup = migrationBackupState) {
                            MigrationBackupState.Idle -> Unit
                            MigrationBackupState.Saving -> Text(
                                text = stringResource(R.string.backing_up_data),
                                modifier = Modifier.padding(top = 8.dp),
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.W600,
                                ),
                                color = MaterialTheme.colorScheme.primary,
                            )
                            is MigrationBackupState.Verified -> Text(
                                text = stringResource(R.string.backup_verified_status, backup.fileName),
                                modifier = Modifier.padding(top = 8.dp),
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.W600,
                                    lineHeight = 15.sp,
                                ),
                                color = MaterialTheme.colorScheme.primary,
                            )
                            is MigrationBackupState.Failed -> Text(
                                text = backup.message,
                                modifier = Modifier.padding(top = 8.dp),
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontSize = 11.sp,
                                    lineHeight = 15.sp,
                                ),
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        Text(
                            text = if (migrationBackupState is MigrationBackupState.Verified) {
                                stringResource(R.string.update_migration_steps_after_backup)
                            } else {
                                stringResource(R.string.update_migration_steps_before_backup)
                            },
                            modifier = Modifier.padding(top = 8.dp),
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontSize = 11.sp,
                                lineHeight = 15.sp,
                            ),
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f),
                        )
                    }
                } else if (!notes.isNullOrBlank()) {
                    // The release's own notes, rendered as Markdown rather than
                    // dumped as raw text — headings, bullet lists and bold for
                    // the changelog.
                    AlertRule(modifier = Modifier.padding(top = 12.dp))
                    Text(
                        text = stringResource(R.string.whats_new),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 12.dp),
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontSize = 12.sp,
                            fontWeight = FontWeight.W600,
                        ),
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                        textAlign = TextAlign.Start,
                    )
                    Box(
                        modifier = Modifier
                            .padding(top = 4.dp)
                            .heightIn(max = NOTES_MAX_HEIGHT)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
                            RichText(style = RichTextStyle.Default) {
                                Markdown(notes)
                            }
                        }
                    }
                }
            }

            AlertRule()
            when (val current = state) {
                is AppUpdateChecker.DownloadState.Downloading -> {
                    AlertAction(label = stringResource(R.string.minimise), emphasised = true, onClick = onMinimize)
                    AlertRule()
                    AlertAction(label = stringResource(R.string.cancel), emphasised = false, onClick = onCancelDownload)
                }
                is AppUpdateChecker.DownloadState.Ready -> {
                    AlertAction(label = stringResource(R.string.install_now), emphasised = true, onClick = onInstall)
                    AlertRule()
                    AlertAction(label = stringResource(R.string.later), emphasised = false, onClick = onDismiss)
                }
                is AppUpdateChecker.DownloadState.MigrationRequired -> {
                    val isVerified = migrationBackupState is MigrationBackupState.Verified
                    val isSaving = migrationBackupState is MigrationBackupState.Saving
                    AlertAction(
                        label = stringResource(R.string.back_up_data),
                        emphasised = !isVerified,
                        enabled = !isSaving,
                        onClick = onBackupData,
                    )
                    AlertRule()
                    AlertAction(
                        label = stringResource(R.string.download_compatible_version),
                        emphasised = isVerified,
                        onClick = onDownloadCompatibleVersion,
                    )
                    AlertRule()
                    AlertAction(
                        label = stringResource(R.string.remind_me_later),
                        emphasised = false,
                        onClick = onRemindMigrationLater,
                    )
                }
                is AppUpdateChecker.DownloadState.Failed -> {
                    when (current.reason) {
                        AppUpdateChecker.FailureReason.INSTALL_PERMISSION -> {
                            AlertAction(
                                label = stringResource(R.string.allow_install_permission),
                                emphasised = true,
                                onClick = onOpenInstallPermission,
                            )
                            AlertRule()
                            AlertAction(label = stringResource(R.string.later), emphasised = false, onClick = onDismiss)
                        }
                        AppUpdateChecker.FailureReason.INSTALL_CANCELLED -> {
                            AlertAction(label = stringResource(R.string.install_now), emphasised = true, onClick = onInstall)
                            AlertRule()
                            AlertAction(label = stringResource(R.string.later), emphasised = false, onClick = onDismiss)
                        }
                        AppUpdateChecker.FailureReason.INSTALL_FAILED -> {
                            if (current.cachedFile != null) {
                                AlertAction(label = stringResource(R.string.install_now), emphasised = true, onClick = onInstall)
                                AlertRule()
                                AlertAction(label = stringResource(R.string.try_again), emphasised = false, onClick = onDownload)
                                AlertRule()
                                AlertAction(label = stringResource(R.string.cancel), emphasised = false, onClick = onDismiss)
                            } else {
                                AlertAction(label = stringResource(R.string.try_again), emphasised = true, onClick = onDownload)
                                AlertRule()
                                AlertAction(label = stringResource(R.string.cancel), emphasised = false, onClick = onDismiss)
                            }
                        }
                        AppUpdateChecker.FailureReason.INCOMPATIBLE_UPDATE -> {
                            AlertAction(
                                label = stringResource(R.string.download_compatible_version),
                                emphasised = true,
                                onClick = onDownloadCompatibleVersion,
                            )
                            AlertRule()
                            AlertAction(label = stringResource(R.string.later), emphasised = false, onClick = onDismiss)
                        }
                        AppUpdateChecker.FailureReason.TRANSIENT -> {
                            AlertAction(label = stringResource(R.string.try_again), emphasised = true, onClick = onDownload)
                            AlertRule()
                            AlertAction(label = stringResource(R.string.cancel), emphasised = false, onClick = onDismiss)
                        }
                    }
                }
                else -> {
                    AlertAction(label = stringResource(R.string.download_now), emphasised = true, onClick = onDownload)
                    AlertRule()
                    AlertAction(label = stringResource(R.string.remind_me_later), emphasised = false, onClick = onDismiss)
                }
            }
        }
    }
}

/**
 * Full-bleed action row. Tinted rather than filled, so the two read as equals
 * in weight and only the font differentiates the default action — the alert's
 * whole point is that neither choice is a trap.
 *
 * [destructive] is the one exception to that: an action that deletes something
 * is red in this lineage, because the point there *is* to break the symmetry.
 * It stays a plain row rather than a filled button, so it reads as a warning
 * and not as the thing to press.
 */
@Composable
internal fun AlertAction(
    label: String,
    emphasised: Boolean,
    onClick: () -> Unit,
    enabled: Boolean = true,
    destructive: Boolean = false,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(ACTION_HEIGHT)
            // iOS washes the whole row instead of drawing a ripple inside it.
            .background(
                if (pressed) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.09f) else Color.Transparent,
            )
            .clickable(
                enabled = enabled,
                indication = null,
                interactionSource = interactionSource,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge.copy(
                fontSize = 17.sp,
                fontWeight = if (emphasised) FontWeight.W600 else FontWeight.W400,
            ),
            color = (if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                .copy(alpha = if (enabled) 1f else 0.4f),
        )
    }
}

/** Hairline separator — [HorizontalDivider][androidx.compose.material3.HorizontalDivider]'s 1dp reads as a bar at this scale. */
@Composable
internal fun AlertRule(modifier: Modifier = Modifier) {
    Box(
        modifier
            .fillMaxWidth()
            .height(0.5.dp)
            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.14f)),
    )
}
