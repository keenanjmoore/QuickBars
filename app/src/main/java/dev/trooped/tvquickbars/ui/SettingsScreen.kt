package dev.trooped.tvquickbars.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.QrCode
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import dev.trooped.tvquickbars.BuildConfig
import dev.trooped.tvquickbars.R
import dev.trooped.tvquickbars.background.BackgroundHaConnectionManager
import dev.trooped.tvquickbars.background.HAStateStore
import dev.trooped.tvquickbars.data.AppIdProvider
import dev.trooped.tvquickbars.ha.ConnectionState
import dev.trooped.tvquickbars.ha.HomeAssistantClient
import dev.trooped.tvquickbars.ha.ValidationResult
import dev.trooped.tvquickbars.persistence.AppPrefs
import dev.trooped.tvquickbars.persistence.SecurePrefsManager
import dev.trooped.tvquickbars.services.HAConnectionService
import dev.trooped.tvquickbars.services.QuickBarService
import dev.trooped.tvquickbars.utils.AppUpdateManager
import dev.trooped.tvquickbars.utils.DemoModeManager
import dev.trooped.tvquickbars.utils.GitHubReleaseInfo
import dev.trooped.tvquickbars.utils.PermissionUtils
import dev.trooped.tvquickbars.utils.PlusStatusManager
import dev.trooped.tvquickbars.utils.TokenTransferHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Socket

@Composable
fun SettingsScreen(
    fragment: Fragment,
    resumeTick: Int,
    autoCheckUpdate: Boolean = false
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    val surfaceColor = colorResource(id = R.color.md_theme_surface)
    val surfaceContainer = colorResource(id = R.color.md_theme_surfaceContainer)
    val surfaceHigh = colorResource(id = R.color.md_theme_surfaceContainerHigh)
    val onSurface = colorResource(id = R.color.md_theme_onSurface)
    val onSurfaceVar = colorResource(id = R.color.md_theme_onSurfaceVariant)
    val primary = colorResource(id = R.color.md_theme_primary)
    val primaryContainer = colorResource(id = R.color.md_theme_primaryContainer)
    val onPrimaryContainer = colorResource(id = R.color.md_theme_onPrimaryContainer)
    val outline = colorResource(id = R.color.md_theme_outline)
    val errorColor = colorResource(id = R.color.md_theme_error)

    var haUrl by remember { mutableStateOf(formatDisplayUrl(SecurePrefsManager.getHAUrl(ctx))) }
    var persistentEnabled by remember { mutableStateOf(AppPrefs.isPersistentConnectionEnabled(ctx)) }
    var toastOnTrigger by remember { mutableStateOf(AppPrefs.isShowToastOnEntityTriggerEnabled(ctx)) }
    var overlayGranted by remember { mutableStateOf(Settings.canDrawOverlays(ctx)) }
    var a11yEnabled by remember { mutableStateOf(isA11yServiceEnabled(ctx)) }

    var opacityPct by remember { mutableIntStateOf((AppPrefs.getDefaultPipOpacity(ctx) * 100).toInt()) }
    var pipSize by remember { mutableStateOf(AppPrefs.getDefaultPipSize(ctx)) }
    var pipSuppressed by remember { mutableStateOf(AppPrefs.isPipSleepingOrPaused(ctx)) }
    var cinemaDnd by remember { mutableStateOf(AppPrefs.isDndEnabled(ctx)) }
    var quietHours by remember { mutableStateOf(AppPrefs.isQuietHoursEnabled(ctx)) }
    var autoDock by remember { mutableStateOf(AppPrefs.isAutoDockEnabled(ctx)) }
    var maxSlots by remember { mutableIntStateOf(AppPrefs.getPipMaxSlots(ctx)) }

    val connState by HAStateStore.connection.collectAsState()
    val isPlus by PlusStatusManager.isPlus.collectAsState()
    val appId = remember { AppIdProvider.get(ctx) }
    val versionName = remember { BuildConfig.VERSION_NAME }

    // Dialog states
    var inputDialogMode by remember { mutableStateOf<String?>(null) } // "url" | "token"
    var inputDraft by remember { mutableStateOf("") }
    var showTokenMethodDialog by remember { mutableStateOf(false) }
    var qrSession by remember { mutableStateOf<Pair<String, Bitmap>?>(null) }
    var tokenHelper by remember { mutableStateOf<TokenTransferHelper?>(null) }
    var infoDialog by remember { mutableStateOf<Pair<String, String>?>(null) }
    var releaseDialog by remember { mutableStateOf<GitHubReleaseInfo?>(null) }
    var showRateConfirm by remember { mutableStateOf(false) }
    var busyMessage by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(resumeTick) {
        haUrl = formatDisplayUrl(SecurePrefsManager.getHAUrl(ctx))
        overlayGranted = Settings.canDrawOverlays(ctx)
        a11yEnabled = isA11yServiceEnabled(ctx)
        opacityPct = (AppPrefs.getDefaultPipOpacity(ctx) * 100).toInt()
        pipSize = AppPrefs.getDefaultPipSize(ctx)
        pipSuppressed = AppPrefs.isPipSleepingOrPaused(ctx)
        cinemaDnd = AppPrefs.isDndEnabled(ctx)
        quietHours = AppPrefs.isQuietHoursEnabled(ctx)
        autoDock = AppPrefs.isAutoDockEnabled(ctx)
        maxSlots = AppPrefs.getPipMaxSlots(ctx)
    }

    DisposableEffect(Unit) {
        onDispose {
            tokenHelper?.stopServer()
            tokenHelper = null
        }
    }

    fun triggerUpdateCheck(autoInstallIfNewer: Boolean) {
        scope.launch {
            Toast.makeText(ctx, "Checking GitHub Releases…", Toast.LENGTH_SHORT).show()
            val rel = AppUpdateManager.fetchLatestGitHubRelease()
            if (rel == null) {
                Toast.makeText(ctx, "Could not reach GitHub Releases", Toast.LENGTH_LONG).show()
                return@launch
            }
            if (AppUpdateManager.compareSemVer(rel.versionName, versionName) <= 0) {
                infoDialog = "Up to Date" to "You are already running kjm Quickbars v$versionName (latest: ${rel.tagName})."
                return@launch
            }
            if (autoInstallIfNewer && !rel.apkUrl.isNullOrBlank()) {
                Toast.makeText(ctx, "Downloading ${rel.tagName}…", Toast.LENGTH_SHORT).show()
                val res = runCatching { AppUpdateManager.downloadAndLaunchInstall(ctx, rel.apkUrl, rel.tagName) }
                if (res.isFailure) {
                    Toast.makeText(ctx, "Installer launch failed: ${res.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
                } else if (res.getOrNull() == null) {
                    Toast.makeText(ctx, "Download failed", Toast.LENGTH_LONG).show()
                }
            } else {
                releaseDialog = rel
            }
        }
    }

    LaunchedEffect(autoCheckUpdate) {
        if (autoCheckUpdate) {
            triggerUpdateCheck(autoInstallIfNewer = false)
        }
    }

    MaterialTheme(
        colorScheme = MaterialTheme.colorScheme.copy(
            surface = surfaceColor,
            background = surfaceColor,
            onSurface = onSurface,
            onSurfaceVariant = onSurfaceVar,
            primary = primary,
            primaryContainer = primaryContainer,
            onPrimaryContainer = onPrimaryContainer,
            surfaceContainer = surfaceContainer,
            outline = outline,
            error = errorColor
        )
    ) {
        Surface(modifier = Modifier.fillMaxSize(), color = surfaceColor) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 52.dp, vertical = 20.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Text(
                    text = "Settings",
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = onSurface,
                    modifier = Modifier.align(Alignment.CenterHorizontally)
                )

                // 1. Connection & Pairing
                SettingsSectionCard(title = "Connection & Pairing", containerColor = surfaceContainer, outline = outline) {
                    InfoRow(
                        icon = Icons.Default.Sync,
                        title = "Home Assistant URL",
                        subtitle = haUrl,
                        onSurface = onSurface,
                        onSurfaceVar = onSurfaceVar,
                        primary = primary
                    )
                    ActionButtonRow(
                        primary = primary,
                        primaryContainer = primaryContainer,
                        onPrimaryContainer = onPrimaryContainer
                    ) {
                        TvButton(
                            text = "Update URL",
                            primary = primary,
                            containerColor = primaryContainer,
                            contentColor = onPrimaryContainer,
                            modifier = Modifier.weight(1f)
                        ) {
                            inputDraft = SecurePrefsManager.getHAUrl(ctx) ?: ""
                            inputDialogMode = "url"
                        }
                        TvButton(
                            text = "Update Token",
                            primary = primary,
                            containerColor = primaryContainer,
                            contentColor = onPrimaryContainer,
                            modifier = Modifier.weight(1f)
                        ) {
                            showTokenMethodDialog = true
                        }
                        TvButton(
                            text = "Test Connection",
                            primary = primary,
                            containerColor = surfaceHigh,
                            contentColor = primary,
                            modifier = Modifier.weight(1f)
                        ) {
                            val url = SecurePrefsManager.getHAUrl(ctx)
                            val token = SecurePrefsManager.getHAToken(ctx)
                            if (url.isNullOrBlank() || token.isNullOrBlank()) {
                                Toast.makeText(ctx, "URL or Token not set", Toast.LENGTH_SHORT).show()
                            } else {
                                busyMessage = "Testing connection to Home Assistant…"
                                scope.launch {
                                    val result = HomeAssistantClient.validateCredentials(url, token)
                                    busyMessage = null
                                    when (result) {
                                        is ValidationResult.Success ->
                                            infoDialog = "Connection Test" to "Connection Successful! Your Home Assistant server is connected."
                                        is ValidationResult.Error ->
                                            infoDialog = connectionErrorText(result.reason)
                                    }
                                }
                            }
                        }
                    }

                    HorizontalDivider(color = outline.copy(alpha = 0.25f))

                    TvSwitchRow(
                        icon = Icons.Default.Sync,
                        title = "Persistent Background Connection",
                        subtitle = "Maintains WebSocket connection after boot for kjm Quickbars, PiP cameras, and TV notifications.",
                        checked = persistentEnabled,
                        primary = primary,
                        onSurface = onSurface,
                        onSurfaceVar = onSurfaceVar
                    ) { next ->
                        persistentEnabled = next
                        if (DemoModeManager.isInDemoMode && next) {
                            AppPrefs.setPersistentConnectionEnabled(ctx, true)
                            Toast.makeText(ctx, "Visually enabled in Demo Mode.", Toast.LENGTH_SHORT).show()
                        } else {
                            AppPrefs.setPersistentConnectionEnabled(ctx, next)
                            val appCtx = ctx.applicationContext
                            val svc = Intent(appCtx, HAConnectionService::class.java)
                            if (next) {
                                runCatching { ContextCompat.startForegroundService(appCtx, svc) }
                                    .onFailure { BackgroundHaConnectionManager.start(appCtx) }
                            } else {
                                appCtx.stopService(svc)
                                BackgroundHaConnectionManager.stop()
                            }
                        }
                    }

                    HorizontalDivider(color = outline.copy(alpha = 0.25f))

                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Default.Settings, contentDescription = null, tint = primary, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(12.dp))
                        Column {
                            Text("kjm Quickbars App ID", style = MaterialTheme.typography.bodyMedium, color = onSurface)
                            Text(
                                text = appId,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = onSurfaceVar
                            )
                        }
                    }
                }

                // 2. TV PiP Controls, Diagnostics & OTA
                SettingsSectionCard(title = "TV PiP Controls, Diagnostics & OTA", containerColor = surfaceContainer, outline = outline) {
                    val connLabel = connState::class.simpleName ?: "Unknown"
                    Text(
                        text = "WS: $connLabel  •  A11y: ${if (QuickBarService.serviceInstance != null) "Bound" else "Unbound"}  •  Reconnects: ${BackgroundHaConnectionManager.getWsReconnectCount()}  •  TTFF: ${HAStateStore.lastTtffMs} ms",
                        style = MaterialTheme.typography.bodySmall,
                        color = primary
                    )
                    ActionButtonRow(primary, primaryContainer, onPrimaryContainer) {
                        TvButton(
                            text = "Opacity: $opacityPct%",
                            primary = primary,
                            containerColor = surfaceHigh,
                            contentColor = onSurface,
                            modifier = Modifier.weight(1f)
                        ) {
                            val steps = listOf(0.50f, 0.65f, 0.80f, 0.90f, 1.00f)
                            val cur = AppPrefs.getDefaultPipOpacity(ctx)
                            val next = steps.firstOrNull { it > cur + 0.04f } ?: steps.first()
                            val pct = (next * 100).toInt()
                            AppPrefs.setDefaultPipOpacity(ctx, next)
                            BackgroundHaConnectionManager.applyLiveOpacityToActivePips(next)
                            BackgroundHaConnectionManager.callService(
                                "input_number",
                                "set_value",
                                "input_number.quickbars_pip_opacity",
                                JSONObject().put("value", pct)
                            )
                            BackgroundHaConnectionManager.publishTelemetryNow(ctx, trigger = "settings_ui")
                            opacityPct = pct
                        }
                        TvButton(
                            text = "Size: ${pipSize.uppercase()}",
                            primary = primary,
                            containerColor = surfaceHigh,
                            contentColor = onSurface,
                            modifier = Modifier.weight(1f)
                        ) {
                            val sizeSteps = listOf("small", "medium", "large", "xl", "fullscreen")
                            val cur = AppPrefs.getDefaultPipSize(ctx)
                            val next = sizeSteps[(sizeSteps.indexOf(cur) + 1) % sizeSteps.size]
                            val haOpt = when (next) {
                                "small" -> "Small"
                                "medium" -> "Medium"
                                "large" -> "Large"
                                "xl" -> "Extra Large"
                                else -> "Fullscreen"
                            }
                            AppPrefs.setDefaultPipSize(ctx, next)
                            BackgroundHaConnectionManager.applyLiveSizeToActivePips(next)
                            BackgroundHaConnectionManager.callService(
                                "input_select",
                                "select_option",
                                "input_select.quickbars_pip_size",
                                JSONObject().put("option", haOpt)
                            )
                            BackgroundHaConnectionManager.publishTelemetryNow(ctx, trigger = "settings_ui")
                            pipSize = next
                        }
                        TvButton(
                            text = "Max Slots: $maxSlots",
                            primary = primary,
                            containerColor = surfaceHigh,
                            contentColor = onSurface,
                            modifier = Modifier.weight(1f)
                        ) {
                            val next = (AppPrefs.getPipMaxSlots(ctx) % 4) + 1
                            AppPrefs.setPipMaxSlots(ctx, next)
                            BackgroundHaConnectionManager.publishTelemetryNow(ctx, trigger = "settings_ui")
                            maxSlots = next
                        }
                    }

                    ActionButtonRow(primary, primaryContainer, onPrimaryContainer) {
                        TvButton(
                            text = if (pipSuppressed) "Popups: PAUSED" else "Popups: ACTIVE",
                            primary = primary,
                            containerColor = surfaceHigh,
                            contentColor = if (pipSuppressed) errorColor else onSurface,
                            modifier = Modifier.weight(1f)
                        ) {
                            val cur = AppPrefs.isPipSleepingOrPaused(ctx)
                            if (cur) {
                                AppPrefs.setPipPaused(ctx, false)
                                AppPrefs.setPipSleepUntilEpochMs(ctx, 0L)
                                BackgroundHaConnectionManager.callService("input_boolean", "turn_on", "input_boolean.quickbars_pip_enabled")
                                pipSuppressed = false
                            } else {
                                AppPrefs.setPipPaused(ctx, true)
                                BackgroundHaConnectionManager.handleRemoteFocus("close_all")
                                BackgroundHaConnectionManager.callService("input_boolean", "turn_off", "input_boolean.quickbars_pip_enabled")
                                pipSuppressed = true
                            }
                            BackgroundHaConnectionManager.publishTelemetryNow(ctx, trigger = "settings_ui")
                        }
                        TvButton(
                            text = "Cinema DND: ${if (cinemaDnd) "ON" else "OFF"}",
                            primary = primary,
                            containerColor = surfaceHigh,
                            contentColor = onSurface,
                            modifier = Modifier.weight(1f)
                        ) {
                            val next = !AppPrefs.isDndEnabled(ctx)
                            AppPrefs.setDndEnabled(ctx, next)
                            BackgroundHaConnectionManager.callService(
                                "input_boolean",
                                if (next) "turn_on" else "turn_off",
                                "input_boolean.quickbars_cinema_dnd"
                            )
                            BackgroundHaConnectionManager.publishTelemetryNow(ctx, trigger = "settings_ui")
                            cinemaDnd = next
                        }
                        TvButton(
                            text = "Quiet Hours: ${if (quietHours) "ON" else "OFF"}",
                            primary = primary,
                            containerColor = surfaceHigh,
                            contentColor = onSurface,
                            modifier = Modifier.weight(1f)
                        ) {
                            val next = !AppPrefs.isQuietHoursEnabled(ctx)
                            AppPrefs.setQuietHoursConfig(ctx, next, AppPrefs.getQuietHoursStartHour(ctx), AppPrefs.getQuietHoursEndHour(ctx))
                            BackgroundHaConnectionManager.callService(
                                "input_boolean",
                                if (next) "turn_on" else "turn_off",
                                "input_boolean.quickbars_quiet_hours_bedrooms"
                            )
                            BackgroundHaConnectionManager.publishTelemetryNow(ctx, trigger = "settings_ui")
                            quietHours = next
                        }
                    }

                    ActionButtonRow(primary, primaryContainer, onPrimaryContainer) {
                        TvButton(
                            text = "Auto-Dock: ${if (autoDock) "ON" else "OFF"}",
                            primary = primary,
                            containerColor = surfaceHigh,
                            contentColor = onSurface,
                            modifier = Modifier.weight(1f)
                        ) {
                            val next = !AppPrefs.isAutoDockEnabled(ctx)
                            AppPrefs.setAutoDockEnabled(ctx, next)
                            BackgroundHaConnectionManager.callService(
                                "input_boolean",
                                if (next) "turn_on" else "turn_off",
                                "input_boolean.quickbars_auto_dock"
                            )
                            BackgroundHaConnectionManager.publishTelemetryNow(ctx, trigger = "settings_ui")
                            autoDock = next
                        }
                        TvButton(
                            text = "Local Self-Test",
                            primary = primary,
                            containerColor = surfaceHigh,
                            contentColor = primary,
                            modifier = Modifier.weight(1f)
                        ) {
                            scope.launch {
                                val report = runLocalSelfTestReport(ctx)
                                infoDialog = "kjm Quickbars Local Self-Test" to report
                            }
                        }
                        TvButton(
                            text = "Check Updates (v$versionName)",
                            primary = primary,
                            containerColor = primaryContainer,
                            contentColor = onPrimaryContainer,
                            modifier = Modifier.weight(1f)
                        ) {
                            triggerUpdateCheck(autoInstallIfNewer = false)
                        }
                    }
                }

                // 3. Permissions
                SettingsSectionCard(title = "Permissions", containerColor = surfaceContainer, outline = outline) {
                    TvNavRow(
                        icon = if (overlayGranted) Icons.Default.CheckCircle else Icons.Default.Warning,
                        iconTint = if (overlayGranted) primary else errorColor,
                        title = "Display over other apps",
                        subtitle = if (overlayGranted) "Enabled" else "Click to enable",
                        primary = primary,
                        onSurface = onSurface,
                        onSurfaceVar = onSurfaceVar
                    ) {
                        if (!PermissionUtils.canDrawOverlays(ctx)) {
                            PermissionUtils.showOverlayPermissionDialog(fragment, onCancel = {
                                overlayGranted = Settings.canDrawOverlays(ctx)
                            })
                        } else {
                            Toast.makeText(ctx, "Show over other apps permission already granted", Toast.LENGTH_SHORT).show()
                        }
                    }
                    HorizontalDivider(color = outline.copy(alpha = 0.25f))
                    TvNavRow(
                        icon = if (a11yEnabled) Icons.Default.CheckCircle else Icons.Default.Warning,
                        iconTint = if (a11yEnabled) primary else errorColor,
                        title = "Accessibility Service",
                        subtitle = if (a11yEnabled) "Enabled" else "Click to enable",
                        primary = primary,
                        onSurface = onSurface,
                        onSurfaceVar = onSurfaceVar
                    ) {
                        if (!PermissionUtils.isAccessibilityServiceEnabled(ctx)) {
                            fragment.activity?.let { act ->
                                PermissionUtils.showAccessibilityPermissionDialog(act, onCancel = {
                                    a11yEnabled = isA11yServiceEnabled(ctx)
                                })
                            }
                        } else {
                            Toast.makeText(ctx, "Accessibility permission already granted", Toast.LENGTH_SHORT).show()
                        }
                    }
                }

                // 4. Backup & Restore
                SettingsSectionCard(title = "Backup & Restore", containerColor = surfaceContainer, outline = outline) {
                    Text(
                        text = "Back up or restore your entities, kjm Quickbars, and trigger keys.",
                        style = MaterialTheme.typography.bodySmall,
                        color = onSurfaceVar
                    )
                    ActionButtonRow(primary, primaryContainer, onPrimaryContainer) {
                        TvButton(
                            text = "Create Backup",
                            primary = primary,
                            containerColor = primaryContainer,
                            contentColor = onPrimaryContainer,
                            modifier = Modifier.weight(1f)
                        ) {
                            ctx.startActivity(Intent(ctx, BackupActivity::class.java).putExtra("restore_mode", false))
                        }
                        TvButton(
                            text = "Restore From Backup",
                            primary = primary,
                            containerColor = surfaceHigh,
                            contentColor = primary,
                            modifier = Modifier.weight(1f)
                        ) {
                            ctx.startActivity(Intent(ctx, BackupActivity::class.java).putExtra("restore_mode", true))
                        }
                    }
                }

                // 5. Advanced, Support & About
                SettingsSectionCard(title = "Advanced & About", containerColor = surfaceContainer, outline = outline) {
                    TvSwitchRow(
                        icon = Icons.Default.NotificationsActive,
                        title = "Show Toast on Entity Triggers",
                        subtitle = "Shows a small toast when a camera or entity is triggered via a Trigger Key.",
                        checked = toastOnTrigger,
                        primary = primary,
                        onSurface = onSurface,
                        onSurfaceVar = onSurfaceVar
                    ) { next ->
                        toastOnTrigger = next
                        AppPrefs.setShowToastOnEntityTriggerEnabled(ctx, next)
                    }

                    HorizontalDivider(color = outline.copy(alpha = 0.25f))

                    ActionButtonRow(primary, primaryContainer, onPrimaryContainer) {
                        TvButton(
                            text = if (isPlus) "kjm Quickbars Plus: Active" else "kjm Quickbars Plus",
                            primary = primary,
                            containerColor = surfaceHigh,
                            contentColor = primary,
                            modifier = Modifier.weight(1f)
                        ) {
                            ctx.startActivity(Intent(ctx, UpgradeActivity::class.java))
                        }
                        TvButton(
                            text = "Rate & Review",
                            primary = primary,
                            containerColor = surfaceHigh,
                            contentColor = onSurface,
                            modifier = Modifier.weight(1f)
                        ) {
                            showRateConfirm = true
                        }
                    }

                    Text(
                        text = "kjm Quickbars v$versionName (${BuildConfig.VERSION_CODE}) — Home Assistant controls & live PiP for Android TV",
                        style = MaterialTheme.typography.bodySmall,
                        color = onSurfaceVar
                    )
                }

                Spacer(Modifier.height(16.dp))
            }
        }

        // URL / Manual Token Edit Dialog
        inputDialogMode?.let { mode ->
            AlertDialog(
                onDismissRequest = { inputDialogMode = null },
                title = { Text(if (mode == "url") "Update Home Assistant URL" else "Update Access Token") },
                text = {
                    OutlinedTextField(
                        value = inputDraft,
                        onValueChange = { inputDraft = it },
                        singleLine = true,
                        label = { Text(if (mode == "url") "URL or IP Address" else "Long-lived access token") },
                        modifier = Modifier.fillMaxWidth()
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        val trimmed = inputDraft.trim()
                        inputDialogMode = null
                        if (trimmed.isEmpty()) {
                            Toast.makeText(ctx, "Please enter a value", Toast.LENGTH_SHORT).show()
                            return@TextButton
                        }
                        busyMessage = "Testing connection…"
                        scope.launch {
                            if (mode == "url") {
                                val tok = SecurePrefsManager.getHAToken(ctx)
                                if (tok.isNullOrBlank()) {
                                    busyMessage = null
                                    Toast.makeText(ctx, "Token not set", Toast.LENGTH_SHORT).show()
                                    return@launch
                                }
                                when (val res = HomeAssistantClient.validateWithFallback(trimmed, tok)) {
                                    is ValidationResult.Success -> {
                                        busyMessage = null
                                        SecurePrefsManager.saveHAUrl(ctx, trimmed)
                                        haUrl = formatDisplayUrl(trimmed)
                                        restartBackgroundIfActive(ctx)
                                        Toast.makeText(ctx, "Home Assistant URL updated", Toast.LENGTH_SHORT).show()
                                    }
                                    is ValidationResult.Error -> {
                                        busyMessage = null
                                        infoDialog = connectionErrorText(res.reason)
                                    }
                                }
                            } else {
                                val url = SecurePrefsManager.getHAUrl(ctx)
                                if (url.isNullOrBlank()) {
                                    busyMessage = null
                                    Toast.makeText(ctx, "URL not set", Toast.LENGTH_SHORT).show()
                                    return@launch
                                }
                                when (val res = HomeAssistantClient.validateCredentials(url, trimmed)) {
                                    is ValidationResult.Success -> {
                                        busyMessage = null
                                        SecurePrefsManager.saveHAToken(ctx, trimmed)
                                        restartBackgroundIfActive(ctx)
                                        Toast.makeText(ctx, "Token validated and saved!", Toast.LENGTH_SHORT).show()
                                    }
                                    is ValidationResult.Error -> {
                                        busyMessage = null
                                        infoDialog = connectionErrorText(res.reason)
                                    }
                                }
                            }
                        }
                    }) { Text("Save") }
                },
                dismissButton = {
                    TextButton(onClick = { inputDialogMode = null }) { Text("Cancel") }
                }
            )
        }

        // Token update choice dialog
        if (showTokenMethodDialog) {
            AlertDialog(
                onDismissRequest = { showTokenMethodDialog = false },
                title = { Text("Update Access Token") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        TvButton("Enter Manually", primary, primaryContainer, onPrimaryContainer, Modifier.fillMaxWidth()) {
                            showTokenMethodDialog = false
                            inputDraft = ""
                            inputDialogMode = "token"
                        }
                        TvButton("Paste from Phone (QR Code)", primary, surfaceHigh, primary, Modifier.fillMaxWidth()) {
                            showTokenMethodDialog = false
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                                val helper = TokenTransferHelper(ctx)
                                val ip = helper.getLocalIpAddress()
                                if (ip == null) {
                                    Toast.makeText(ctx, "Could not determine IP address", Toast.LENGTH_SHORT).show()
                                } else {
                                    val url = "http://$ip:8765"
                                    val bmp = helper.generateQRCode(url)
                                    tokenHelper = helper
                                    qrSession = url to bmp
                                    helper.startTokenTransfer(tokenOnlyMode = true) { _, tok ->
                                        qrSession = null
                                        helper.stopServer()
                                        tokenHelper = null
                                        if (tok.isNotBlank()) {
                                            val curUrl = SecurePrefsManager.getHAUrl(ctx) ?: return@startTokenTransfer
                                            busyMessage = "Validating token…"
                                            scope.launch {
                                                val res = HomeAssistantClient.validateCredentials(curUrl, tok)
                                                busyMessage = null
                                                when (res) {
                                                    is ValidationResult.Success -> {
                                                        SecurePrefsManager.saveHAToken(ctx, tok)
                                                        restartBackgroundIfActive(ctx)
                                                        infoDialog = "Token Updated" to "Your Home Assistant access token has been validated and saved."
                                                    }
                                                    is ValidationResult.Error -> infoDialog = connectionErrorText(res.reason)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showTokenMethodDialog = false }) { Text("Cancel") }
                }
            )
        }

        // QR Code Dialog
        qrSession?.let { (url, bmp) ->
            AlertDialog(
                onDismissRequest = {
                    tokenHelper?.stopServer()
                    tokenHelper = null
                    qrSession = null
                },
                title = { Text("Update Access Token") },
                text = {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = "QR code",
                            modifier = Modifier.size(200.dp)
                        )
                        Spacer(Modifier.height(12.dp))
                        Text(url, style = MaterialTheme.typography.bodyMedium, color = primary)
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        tokenHelper?.stopServer()
                        tokenHelper = null
                        qrSession = null
                    }) { Text("Cancel") }
                }
            )
        }

        // Release update confirmation dialog
        releaseDialog?.let { rel ->
            AlertDialog(
                onDismissRequest = { releaseDialog = null },
                title = { Text("Update Available: ${rel.tagName}") },
                text = { Text("${rel.notes}\n\nDownload and install ${rel.tagName} now?") },
                confirmButton = {
                    TextButton(onClick = {
                        releaseDialog = null
                        val apkUrl = rel.apkUrl
                        if (apkUrl.isNullOrBlank()) {
                            rel.htmlUrl?.let { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(it))) }
                        } else {
                            scope.launch {
                                Toast.makeText(ctx, "Downloading ${rel.tagName}…", Toast.LENGTH_SHORT).show()
                                val res = runCatching { AppUpdateManager.downloadAndLaunchInstall(ctx, apkUrl, rel.tagName) }
                                if (res.isFailure) {
                                    Toast.makeText(ctx, "Installer launch failed: ${res.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
                                } else if (res.getOrNull() == null) {
                                    Toast.makeText(ctx, "Download failed", Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                    }) { Text("Install Update") }
                },
                dismissButton = {
                    TextButton(onClick = { releaseDialog = null }) { Text("Later") }
                }
            )
        }

        // Rate confirmation
        if (showRateConfirm) {
            AlertDialog(
                onDismissRequest = { showRateConfirm = false },
                title = { Text("Rate & review kjm Quickbars?") },
                text = { Text("This opens Google Play so you can leave a rating or review.") },
                confirmButton = {
                    TextButton(onClick = {
                        showRateConfirm = false
                        openPlayStore(ctx)
                    }) { Text("Open Google Play") }
                },
                dismissButton = {
                    TextButton(onClick = { showRateConfirm = false }) { Text("Cancel") }
                }
            )
        }

        // Generic Info / Test Dialog
        infoDialog?.let { (title, msg) ->
            AlertDialog(
                onDismissRequest = { infoDialog = null },
                title = { Text(title) },
                text = { Text(msg) },
                confirmButton = {
                    TextButton(onClick = { infoDialog = null }) { Text("OK") }
                }
            )
        }

        // Progress overlay dialog
        busyMessage?.let { msg ->
            AlertDialog(
                onDismissRequest = {},
                title = { Text("Validating") },
                text = { Text(msg) },
                confirmButton = {}
            )
        }
    }
}

@Composable
private fun SettingsSectionCard(
    title: String,
    containerColor: Color,
    outline: Color,
    content: @Composable ColumnScope.() -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = containerColor),
        border = BorderStroke(1.dp, outline.copy(alpha = 0.35f)),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            content()
        }
    }
}

@Composable
private fun InfoRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onSurface: Color,
    onSurfaceVar: Color,
    primary: Color
) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Icon(icon, contentDescription = null, tint = primary, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(12.dp))
        Column {
            Text(title, style = MaterialTheme.typography.bodyMedium, color = onSurface)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = onSurfaceVar)
        }
    }
}

@Composable
private fun ActionButtonRow(
    primary: Color,
    primaryContainer: Color,
    onPrimaryContainer: Color,
    content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content
    )
}

@Composable
private fun TvButton(
    text: String,
    primary: Color,
    containerColor: Color,
    contentColor: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    Button(
        onClick = onClick,
        modifier = modifier.onFocusChanged { focused = it.isFocused },
        border = if (focused) BorderStroke(2.dp, primary) else null,
        colors = ButtonDefaults.buttonColors(containerColor = containerColor, contentColor = contentColor),
        shape = RoundedCornerShape(12.dp)
    ) {
        Text(text, maxLines = 1)
    }
}

@Composable
private fun TvSwitchRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    checked: Boolean,
    primary: Color,
    onSurface: Color,
    onSurfaceVar: Color,
    onToggle: (Boolean) -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .onFocusChanged { focused = it.isFocused }
            .clickable { onToggle(!checked) },
        color = Color.Transparent,
        border = if (focused) BorderStroke(2.dp, primary) else null,
        shape = RoundedCornerShape(12.dp)
    ) {
        Row(
            modifier = Modifier.padding(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(icon, contentDescription = null, tint = primary, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyMedium, color = onSurface)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = onSurfaceVar)
            }
            Spacer(Modifier.width(12.dp))
            Switch(checked = checked, onCheckedChange = null)
        }
    }
}

@Composable
private fun TvNavRow(
    icon: ImageVector,
    iconTint: Color,
    title: String,
    subtitle: String,
    primary: Color,
    onSurface: Color,
    onSurfaceVar: Color,
    onClick: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .onFocusChanged { focused = it.isFocused }
            .clickable { onClick() },
        color = Color.Transparent,
        border = if (focused) BorderStroke(2.dp, primary) else null,
        shape = RoundedCornerShape(12.dp)
    ) {
        Row(
            modifier = Modifier.padding(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(icon, contentDescription = null, tint = iconTint, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyMedium, color = onSurface)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = onSurfaceVar)
            }
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = onSurfaceVar)
        }
    }
}

private fun formatDisplayUrl(raw: String?): String {
    if (raw.isNullOrBlank()) return "Not Set"
    return raw.replace("https://", "").replace("http://", "").ifBlank { "Not Set" }
}

private fun isA11yServiceEnabled(ctx: Context): Boolean {
    val serviceId = "${ctx.packageName}/${QuickBarService::class.java.canonicalName}"
    return runCatching {
        Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            ?.contains(serviceId) == true
    }.getOrDefault(false)
}

private fun restartBackgroundIfActive(ctx: Context) {
    val appCtx = ctx.applicationContext
    if (AppPrefs.isPersistentConnectionEnabled(appCtx) || BackgroundHaConnectionManager.isRunning()) {
        BackgroundHaConnectionManager.stop()
        BackgroundHaConnectionManager.start(appCtx)
    }
}

private suspend fun runLocalSelfTestReport(ctx: Context): String = withContext(Dispatchers.IO) {
    val haUrl = SecurePrefsManager.getHAUrl(ctx)?.trim().orEmpty()
    val wsConnected = HAStateStore.connection.value is ConnectionState.Connected
    val host = runCatching {
        val u = if (haUrl.contains("://")) haUrl else "http://$haUrl"
        Uri.parse(u).host
    }.getOrNull()

    val rtspReachable = if (!host.isNullOrBlank()) {
        val t0 = SystemClock.elapsedRealtime()
        val ok = runCatching {
            Socket().use { it.connect(InetSocketAddress(host, 8554), 1500) }
            true
        }.getOrDefault(false)
        val dt = SystemClock.elapsedRealtime() - t0
        if (ok) "PASS (${dt}ms @ $host:8554)" else "FAIL (unreachable @ $host:8554)"
    } else "SKIP (no HA host)"

    val hwAvc = runCatching {
        val list = android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS)
        list.codecInfos.any { info ->
            !info.isEncoder && info.isHardwareAccelerated &&
                info.supportedTypes.any { it.equals("video/avc", ignoreCase = true) }
        }
    }.getOrDefault(false)

    buildString {
        appendLine("• HA WebSocket: ${if (wsConnected) "PASS (Connected)" else "FAIL (${HAStateStore.connection.value})"}")
        appendLine("• go2rtc RTSP (8554): $rtspReachable")
        appendLine("• Accessibility Service: ${if (QuickBarService.serviceInstance != null) "PASS (Bound)" else "FAIL (Unbound)"}")
        appendLine("• HW H.264 Decoder: ${if (hwAvc) "PASS" else "WARN (SW only)"}")
        append("• Last Stream TTFF: ${HAStateStore.lastTtffMs} ms")
    }
}

private fun openPlayStore(ctx: Context) {
    val pkg = "dev.trooped.tvquickbars"
    val candidates = listOf(
        Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$pkg")).setPackage("com.android.vending"),
        Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$pkg")),
        Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$pkg"))
    )
    for (i in candidates) {
        i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
        if (i.resolveActivity(ctx.packageManager) != null) {
            runCatching { ctx.startActivity(i); return }
        }
    }
    Toast.makeText(ctx, "Couldn't open Google Play", Toast.LENGTH_SHORT).show()
}

private fun connectionErrorText(reason: ConnectionState.Reason): Pair<String, String> = when (reason) {
    ConnectionState.Reason.CANNOT_RESOLVE_HOST -> "Host Not Found" to "Could not find Home Assistant at the specified address."
    ConnectionState.Reason.AUTH_FAILED -> "Authentication Failed" to "The token was rejected by Home Assistant. Check your Long-Lived Access Token."
    ConnectionState.Reason.BAD_TOKEN -> "Invalid Token Format" to "The provided token appears invalid. Use a Long-Lived Access Token."
    ConnectionState.Reason.SSL_HANDSHAKE -> "SSL Certificate Error" to "SSL handshake failed. Try HTTP for local connections."
    ConnectionState.Reason.TIMEOUT -> "Connection Timeout" to "Connection timed out. Verify IP and that Home Assistant is running."
    ConnectionState.Reason.NETWORK_IO -> "Network Error" to "A network error occurred while connecting to Home Assistant."
    ConnectionState.Reason.BAD_URL -> "Invalid URL" to "The provided URL appears invalid."
    ConnectionState.Reason.UNKNOWN -> "Unknown Error" to "An unknown error occurred connecting to Home Assistant."
}
