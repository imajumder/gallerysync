package com.galleriesync.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.galleriesync.GallerySyncApp
import com.galleriesync.core.AuthSession
import com.galleriesync.core.ErrorCodes
import com.galleriesync.core.StoreFailure
import com.galleriesync.data.ConnectionSettings
import com.galleriesync.data.RunLog
import com.galleriesync.data.SyncPreferences
import com.galleriesync.media.AccessLevel
import com.galleriesync.media.MediaStoreSource
import com.galleriesync.pairing.PairingPayload
import com.galleriesync.queue.QueueStage
import com.galleriesync.sync.ConnectionProbe
import com.galleriesync.sync.SessionProvider
import com.galleriesync.sync.SupabaseApi
import com.galleriesync.work.SyncScheduling
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

// --- onboarding ---------------------------------------------------------------------------------

@Composable
fun OnboardingScreen(
    initial: ConnectionSettings?,
    scanned: PairingPayload?,
    onScanQr: () -> Unit,
    onSaved: (ConnectionSettings, AuthSession) -> Unit,
    onCancel: () -> Unit,
) {
    val scope = rememberCoroutineScope()

    var projectUrl by remember { mutableStateOf(initial?.projectUrl.orEmpty()) }
    var publishableKey by remember { mutableStateOf(initial?.publishableKey.orEmpty()) }
    var email by remember { mutableStateOf(initial?.email.orEmpty()) }
    var password by remember { mutableStateOf(initial?.password.orEmpty()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    // A scanned QR fills the three fields it carries; the password stays the
    // user's to type, so a photographed code is not an account.
    LaunchedEffect(scanned) {
        if (scanned != null) {
            projectUrl = scanned.url
            publishableKey = scanned.key
            email = scanned.email
        }
    }

    val complete = projectUrl.isNotBlank() && publishableKey.isNotBlank() &&
        email.isNotBlank() && password.isNotBlank()

    Screen(title = if (initial?.isComplete == true) "Project settings" else "Connect your project") {
        Text(
            "GallerySync uses your own free Supabase project. Paste its URL and publishable " +
                "key, then the account you created for the phone. Nothing is sent anywhere else.",
            style = MaterialTheme.typography.bodyMedium,
        )
        Spacer(Modifier.height(16.dp))

        Field(projectUrl, { projectUrl = it }, "Project URL", "https://abcdefgh.supabase.co")
        Field(publishableKey, { publishableKey = it }, "Publishable key", "sb_publishable_…")
        Field(email, { email = it }, "Email", "you@example.com")
        Field(password, { password = it }, "Password", "", secret = true)

        error?.let {
            Spacer(Modifier.height(8.dp))
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
        }

        Spacer(Modifier.height(20.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                enabled = complete && !busy,
                onClick = {
                    busy = true
                    error = null

                    val settings = ConnectionSettings(
                        projectUrl = normaliseUrl(projectUrl),
                        publishableKey = publishableKey.trim(),
                        email = email.trim(),
                        password = password,
                        deviceId = initial?.deviceId ?: defaultDeviceId(),
                    )

                    scope.launch {
                        var api: SupabaseApi? = null
                        try {
                            api = SupabaseApi(settings.projectUrl, settings.publishableKey)
                            // The only honest test of these fields: a real sign-in.
                            onSaved(settings, api.signIn(settings.email, settings.password))
                        } catch (failure: StoreFailure) {
                            error = explain(failure.info.code)
                        } catch (exception: Exception) {
                            error = "Could not reach the project. Check the URL and your connection."
                        } finally {
                            api?.close()
                            busy = false
                        }
                    }
                },
            ) { Text(if (busy) "Checking…" else "Sign in and save") }

            if (busy) {
                CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
            }
        }

        Spacer(Modifier.height(8.dp))
        TextButton(onClick = onScanQr) { Text("Scan the QR from the Windows app") }

        if (initial?.isComplete == true) {
            TextButton(onClick = onCancel) { Text("Cancel") }
        }

        Spacer(Modifier.height(16.dp))
        Text(
            "The key starts with sb_publishable_. A service_role or sb_secret_ key is refused: " +
                "it would let anyone who reads the app reach every row in the project.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

// --- permissions --------------------------------------------------------------------------------

@Composable
fun PermissionsScreen(access: AccessLevel, onChanged: () -> Unit, onContinue: () -> Unit) {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { onChanged() }

    Screen(title = "Photo access") {
        Text(
            "GallerySync only needs to read the photos you already take. It never edits or " +
                "deletes anything on the phone.",
            style = MaterialTheme.typography.bodyMedium,
        )
        Spacer(Modifier.height(16.dp))

        when (access) {
            AccessLevel.FULL -> {
                Status("Full library access", positive = true)
                Text(
                    "New camera photos will be picked up automatically.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(Modifier.height(20.dp))
                Button(onClick = onContinue) { Text("Continue") }
            }

            AccessLevel.SELECTED -> {
                Warning(
                    "Only the photos you selected can be synced. A photo taken later will not " +
                        "be included, and the app cannot see it at all - not even to tell you it " +
                        "exists. Choose “Allow all” unless you want to re-pick photos regularly.",
                )
                Spacer(Modifier.height(16.dp))
                Button(onClick = { launcher.launch(requiredPermissions()) }) { Text("Allow all photos") }
                Spacer(Modifier.height(8.dp))
                TextButton(onClick = onContinue) { Text("Continue with the selection") }
                TextButton(onClick = { openAppSettings(context) }) { Text("Open app settings") }
                Text(
                    "Android only offers the photo dialog once per launch; if tapping “Allow all " +
                        "photos” does nothing, change it in app settings.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            AccessLevel.NONE -> {
                Warning("Without photo access there is nothing to sync.")
                Spacer(Modifier.height(16.dp))
                Button(onClick = { launcher.launch(requiredPermissions()) }) { Text("Grant access") }
                Spacer(Modifier.height(8.dp))
                TextButton(onClick = { openAppSettings(context) }) { Text("Open app settings") }
            }
        }
    }
}

// --- battery ------------------------------------------------------------------------------------

@Composable
fun BatteryScreen(ignoring: Boolean, onDone: () -> Unit) {
    val context = LocalContext.current

    Screen(title = "Keep syncing in the background") {
        Text(
            "Android stops background work it thinks you are not using. Tell it not to stop " +
                "GallerySync, otherwise the photo you just took waits until you open the app.",
            style = MaterialTheme.typography.bodyMedium,
        )
        Spacer(Modifier.height(16.dp))

        Card {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Samsung (One UI)", style = MaterialTheme.typography.titleSmall)
                Text(
                    "1. Settings → Battery → Background usage limits\n" +
                        "2. Turn off “Put unused apps to sleep”\n" +
                        "3. Under “Never sleeping apps”, add GallerySync\n" +
                        "4. Settings → Apps → GallerySync → Battery → Unrestricted\n" +
                        "5. Turn off “Adaptive battery” if it still gets delayed",
                    style = MaterialTheme.typography.bodySmall,
                )
                TextButton(onClick = {
                    openUrl(context, "https://dontkillmyapp.com/samsung")
                }) { Text("Other phones: dontkillmyapp.com") }
            }
        }

        Spacer(Modifier.height(16.dp))
        if (ignoring) {
            Status("Battery optimisation is off for GallerySync", positive = true)
        } else {
            Warning("Battery optimisation is still on for GallerySync.")
        }

        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { openBatterySettings(context) }) { Text("Open battery settings") }
            TextButton(onClick = onDone) { Text("Done") }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            "You can change this later; the status screen keeps a reminder while it is on.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

// --- sync settings ------------------------------------------------------------------------------

@Composable
fun SettingsScreen(initial: SyncPreferences, onSaved: (SyncPreferences) -> Unit, onCancel: () -> Unit) {
    var preferences by remember { mutableStateOf(initial) }

    Screen(title = "Sync settings") {
        Toggle("Only sync on Wi-Fi", preferences.wifiOnly) { preferences = preferences.copy(wifiOnly = it) }
        Toggle("Only sync while charging", preferences.onlyWhileCharging) {
            preferences = preferences.copy(onlyWhileCharging = it)
        }

        Spacer(Modifier.height(16.dp))
        Text("Folders to watch", style = MaterialTheme.typography.titleSmall)
        Text(
            "The camera roll is always included. Everything else is opt-in.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Toggle("Screenshots", preferences.includeScreenshots) {
            preferences = preferences.copy(includeScreenshots = it)
        }
        Toggle("WhatsApp images", preferences.includeWhatsApp) {
            preferences = preferences.copy(includeWhatsApp = it)
        }
        Toggle("Downloads", preferences.includeDownloads) {
            preferences = preferences.copy(includeDownloads = it)
        }

        Spacer(Modifier.height(16.dp))
        Toggle("Include photos from before setup", preferences.backfillBeforeSetup) {
            preferences = preferences.copy(backfillBeforeSetup = it)
        }
        Text(
            "Off by default: only photos taken after setup sync. Turning it on rescans the " +
                "library from the beginning (already-synced photos are deduplicated by hash).",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Spacer(Modifier.height(20.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { onSaved(preferences) }) { Text("Save") }
            TextButton(onClick = onCancel) { Text("Cancel") }
        }
    }
}

// --- status -------------------------------------------------------------------------------------

@Composable
fun StatusScreen(
    app: GallerySyncApp,
    access: AccessLevel,
    optimised: Boolean,
    onEditProject: () -> Unit,
    onOpenPermissions: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var counts by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    var failedRows by remember { mutableIntStateOf(0) }
    var last by remember { mutableStateOf(app.runLog.last()) }
    var usage by remember { mutableIntStateOf(app.setup.lastUsageBytes.toInt()) }
    var requestedAt by remember { mutableStateOf(0L) }
    var probe by remember { mutableStateOf<String?>(null) }

    // Read once, not in the composition body: sealed preferences open through
    // the Keystore, and this screen recomposes every two seconds.
    val settings = remember { app.credentials.load() }

    LaunchedEffect(Unit) {
        while (true) {
            counts = app.queue.counts()
            failedRows = app.queue.failedCount()
            last = app.runLog.last()
            usage = app.setup.lastUsageBytes.toInt()
            delay(2_000)
        }
    }

    fun count(stage: String) = counts[stage] ?: 0

    Screen(title = "GallerySync") {
        statusLine(settings, access)

        Spacer(Modifier.height(16.dp))
        Card {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                CountRow("Queued on the phone", count(QueueStage.LOCAL))
                CountRow("Ready to upload", count(QueueStage.PENDING))
                CountRow("Uploaded, waiting for the laptop", count(QueueStage.UPLOADED))
                CountRow("Synced (laptop has them)", count(QueueStage.SYNCED))
                CountRow("Skipped", count(QueueStage.SKIPPED))
                CountRow("Failed (will be retried)", failedRows)
                CountRow("Cloud buffer used", 0, detail = formatBytes(usage.toLong().coerceAtLeast(0)))
            }
        }

        if (access == AccessLevel.SELECTED) {
            Spacer(Modifier.height(16.dp))
            Warning(
                "Selected photos only: photos taken from now on are invisible to the app, so " +
                    "they will not sync until you re-pick them.",
            )
        }

        if (optimised) {
            Spacer(Modifier.height(16.dp))
            Warning(
                "Battery optimisation is on for GallerySync. Background sync may be delayed " +
                    "until you open the app.",
            )
        }

        Spacer(Modifier.height(16.dp))
        val entry = last
        Text(
            when {
                entry == null -> "No run has finished yet."
                entry.code == ErrorCodes.PROJECT_PAUSED ->
                    "Last run ${ago(entry.finishedAtMs)}: the project looks paused. Open the " +
                        "Supabase dashboard, press “Resume project”, then sync now."

                entry.code == ErrorCodes.STORAGE_QUOTA ->
                    "Last run ${ago(entry.finishedAtMs)}: the cloud buffer is almost full. " +
                        "The laptop has to sync before more photos can go up."

                entry.code != null ->
                    "Last run ${ago(entry.finishedAtMs)}: ${explain(entry.code)} (${entry.code})" +
                        if (entry.retried) " It will be retried automatically." else ""

                else -> buildString {
                    append("Last run ${ago(entry.finishedAtMs)}: ${entry.uploaded} uploaded")
                    if (entry.failed > 0) append(", ${entry.failed} could not be sent")
                    if (entry.skipped > 0) append(", ${entry.skipped} skipped")
                    append(if (entry.retried) "; more to come automatically." else ".")
                }
            },
            style = MaterialTheme.typography.bodyMedium,
        )

        probe?.let {
            Spacer(Modifier.height(8.dp))
            Text(it, style = MaterialTheme.typography.bodySmall)
        }

        Spacer(Modifier.height(20.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    SyncScheduling.runNow(context, app.settings.load())
                    requestedAt = System.currentTimeMillis()
                },
            ) { Text("Sync now") }
            TextButton(onClick = onOpenSettings) { Text("Sync settings") }
        }

        // The run is queued, not started: without this the button looks inert.
        if (requestedAt > 0 && (last?.finishedAtMs ?: 0L) < requestedAt) {
            Spacer(Modifier.height(8.dp))
            Text(
                "Sync requested - waiting for the run to finish.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = onEditProject) { Text("Project settings") }
            if (access != AccessLevel.FULL) {
                TextButton(onClick = onOpenPermissions) { Text("Change photo access") }
            }
        }

        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(
                enabled = settings?.isComplete == true,
                onClick = {
                    probe = "Testing upload, read and delete…"
                    scope.launch {
                        val saved = app.credentials.load() ?: return@launch
                        val api = SupabaseApi(saved.projectUrl, saved.publishableKey)
                        try {
                            val session = SessionProvider(api, saved, app.session).session()
                            probe = ConnectionProbe(api).run(session)
                        } catch (failure: StoreFailure) {
                            probe = explain(failure.info.code)
                        } catch (exception: Exception) {
                            probe = "The test failed: ${exception.message}"
                        } finally {
                            api.close()
                        }
                    }
                },
            ) { Text("Test the connection") }

            TextButton(onClick = {
                val share = Intent(Intent.ACTION_SEND)
                    .setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, app.runLog.exportText())
                context.startActivity(Intent.createChooser(share, "Export the GallerySync log"))
            }) { Text("Export log") }
        }
    }
}

// --- shared pieces ------------------------------------------------------------------------------

@Composable
private fun Screen(title: String, content: @Composable () -> Unit) {
    Column(
        Modifier
            .fillMaxSize()
            // The app targets API 37 and draws edge to edge: without this the
            // title sits under the clock and the keyboard covers the password.
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
    ) {
        Text(title, style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(16.dp))
        content()
    }
}

@Composable
private fun Field(
    value: String,
    onChange: (String) -> Unit,
    label: String,
    placeholder: String,
    secret: Boolean = false,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        placeholder = { if (placeholder.isNotEmpty()) Text(placeholder) },
        singleLine = true,
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(
            keyboardType = if (secret) KeyboardType.Password else KeyboardType.Text,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 12.dp),
    )
}

@Composable
private fun Toggle(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun Warning(text: String) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
        Text(text, Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun Status(text: String, positive: Boolean) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = if (positive) {
                MaterialTheme.colorScheme.secondaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceVariant
            },
        ),
    ) {
        Text(text, Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun CountRow(label: String, value: Int, detail: String? = null) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        Text(detail ?: value.toString(), style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun statusLine(settings: ConnectionSettings?, access: AccessLevel) {
    val project = settings?.projectUrl?.removePrefix("https://")?.removeSuffix("/") ?: "not configured"
    Text(
        buildString {
            append(project)
            append("\n")
            append(settings?.email.orEmpty())
            append("\n")
            append(
                when (access) {
                    AccessLevel.FULL -> "Photo access: full library"
                    AccessLevel.SELECTED -> "Photo access: selected photos"
                    AccessLevel.NONE -> "Photo access: none"
                },
            )
        },
        style = MaterialTheme.typography.bodyMedium,
    )
}

// --- device facts -------------------------------------------------------------------------------

/** The permissions to ask for on this Android version, in one dialog where the OS allows it. */
internal fun requiredPermissions(): Array<String> {
    val media = when {
        Build.VERSION.SDK_INT >= 34 -> arrayOf(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
        )
        Build.VERSION.SDK_INT >= 33 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES)
        else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    return if (Build.VERSION.SDK_INT >= 33) {
        media + Manifest.permission.POST_NOTIFICATIONS
    } else {
        media
    }
}

internal fun isIgnoringBatteryOptimizations(context: Context): Boolean {
    val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
    return power.isIgnoringBatteryOptimizations(context.packageName)
}

private fun openBatterySettings(context: Context) {
    runCatching {
        context.startActivity(
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }
}

private fun openAppSettings(context: Context) {
    runCatching {
        context.startActivity(
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", context.packageName, null),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }
}

private fun openUrl(context: Context, url: String) {
    runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

/** A pasted URL usually arrives as `abc.supabase.co/`; the request builder needs a scheme. */
internal fun normaliseUrl(raw: String): String {
    val trimmed = raw.trim().trimEnd('/')
    return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) trimmed else "https://$trimmed"
}

private fun defaultDeviceId(): String =
    Build.MODEL.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').ifBlank { "android" }

/** §7 codes are what the code branches on; this is what the user reads. */
internal fun explain(code: String?): String = when (code) {
    null -> "Everything is up to date."
    ErrorCodes.CONFIG -> "The project URL or key is missing or looks wrong."
    ErrorCodes.AUTH_INVALID -> "The email or password was refused. Sign in again in project settings."
    ErrorCodes.AUTH_EXPIRED -> "The session expired; the next run will renew it."
    ErrorCodes.AUTH_MISSING -> "The publishable key is missing from the request. Check project settings."
    ErrorCodes.FORBIDDEN ->
        "The project refused the request. Either the key belongs to another project, or " +
            "supabase/setup.sql has not been run."

    ErrorCodes.SCHEMA -> "The project has no photos table. Run supabase/setup.sql in the SQL editor."
    ErrorCodes.UNREACHABLE -> "The project could not be reached. Check the connection or the URL."
    ErrorCodes.PROJECT_PAUSED -> "The project is paused."
    ErrorCodes.CONFLICT -> "Already queued."
    ErrorCodes.TOO_LARGE -> "A photo is over the 50 MiB ceiling and was skipped."
    ErrorCodes.STORAGE_QUOTA -> "The project's storage is full."
    ErrorCodes.RATE_LIMITED -> "The project asked us to slow down."
    ErrorCodes.NOT_FOUND -> "A queued photo is no longer on the phone."
    ErrorCodes.HASH_MISMATCH -> "A photo changed while it was being read."
    ErrorCodes.STATE -> "A queue row was in an unexpected state; the next run repairs it."
    ErrorCodes.SERVER -> "The project returned an error; it will be retried."
    else -> "Unexpected error."
}

private fun ago(atMs: Long): String {
    val minutes = TimeUnit.MILLISECONDS.toMinutes(System.currentTimeMillis() - atMs)
    if (minutes < 1) return "just now"
    if (minutes < 60) return "$minutes min ago"
    return Instant.ofEpochMilli(atMs)
        .atZone(ZoneId.systemDefault())
        .format(DateTimeFormatter.ofPattern("d MMM HH:mm"))
}

private fun formatBytes(bytes: Long): String = when {
    bytes < 0 -> "unknown"
    bytes < 1024 * 1024 -> "${bytes / 1024} KiB"
    bytes < 1024L * 1024 * 1024 -> String.format("%.1f MiB", bytes / (1024.0 * 1024.0))
    else -> String.format("%.2f GiB", bytes / (1024.0 * 1024 * 1024))
}
