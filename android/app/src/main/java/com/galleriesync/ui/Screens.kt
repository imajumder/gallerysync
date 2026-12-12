package com.galleriesync.ui

import android.Manifest
import android.content.Context
import android.graphics.BitmapFactory
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galleriesync.BuildConfig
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
import com.galleriesync.queue.QueuedPhoto
import com.galleriesync.update.UpdateCheck
import com.galleriesync.sync.ConnectionProbe
import com.galleriesync.sync.SessionProvider
import com.galleriesync.sync.SupabaseApi
import com.galleriesync.sync.SyncProgress
import com.galleriesync.ui.components.AppHeader
import com.galleriesync.ui.components.EmptyState
import com.galleriesync.ui.components.Field
import com.galleriesync.ui.components.InfoCard
import com.galleriesync.ui.components.ListRow
import com.galleriesync.ui.components.PrimaryButton
import com.galleriesync.ui.components.ScreenScaffold
import com.galleriesync.ui.components.SecondaryButton
import com.galleriesync.ui.components.SlimProgress
import com.galleriesync.ui.components.StatGrid
import com.galleriesync.ui.components.StatusPill
import com.galleriesync.ui.components.SwitchRow
import com.galleriesync.ui.components.TextAction
import com.galleriesync.ui.components.Tone
import com.galleriesync.ui.components.WarningCard
import com.galleriesync.ui.theme.Motion
import com.galleriesync.work.Quota
import com.galleriesync.work.SharedIntake
import com.galleriesync.work.SyncScheduling
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
    onOpenGuide: () -> Unit,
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

    ScreenScaffold(
        title = if (initial?.isComplete == true) "Project settings" else "Connect your project",
        subtitle = "Your own free Supabase project. Nothing is sent anywhere else.",
    ) {
        TextAction("New to Supabase? Create your project", onClick = onOpenGuide)
        Spacer(Modifier.height(8.dp))

        Field(projectUrl, { projectUrl = it }, "Project URL", "https://abcdefgh.supabase.co")
        Spacer(Modifier.height(10.dp))
        Field(publishableKey, { publishableKey = it }, "Publishable key", "sb_publishable_…")
        Spacer(Modifier.height(10.dp))
        Field(email, { email = it }, "Email", "you@example.com")
        Spacer(Modifier.height(10.dp))
        Field(password, { password = it }, "Password", "", secret = true)

        error?.let {
            Spacer(Modifier.height(12.dp))
            WarningCard(it)
        }

        Spacer(Modifier.height(20.dp))
        PrimaryButton(
            text = if (busy) "Checking…" else "Sign in and save",
            enabled = complete,
            busy = busy,
            modifier = Modifier.fillMaxWidth(),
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
        )

        Spacer(Modifier.height(4.dp))
        SecondaryButton(
            text = "Scan the QR from the Windows app",
            onClick = onScanQr,
            modifier = Modifier.fillMaxWidth(),
        )

        if (initial?.isComplete == true) {
            TextAction("Cancel", onClick = onCancel)
        }

        Spacer(Modifier.height(12.dp))
        Text(
            "The key starts with sb_publishable_. A service_role or sb_secret_ key is refused: " +
                "it would let anyone who reads the app reach every row in the project.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

// --- setup guide --------------------------------------------------------------------------------

/**
 * The friendly version of the README: four steps, the exact dashboard links and
 * the project's own setup SQL on the clipboard. It exists so the first run does
 * not begin with a long text and a blank "Project URL" field.
 */
@Composable
fun SetupGuideScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }

    val setupSql = remember {
        runCatching { context.assets.open("setup.sql").bufferedReader().use { it.readText() } }.getOrDefault("")
    }

    ScreenScaffold(
        title = "Create your backend",
        subtitle = "About five minutes with Supabase - free, no card needed.",
        onBack = onBack,
    ) {
        GuideStep(
            number = 1,
            title = "Create the project",
            body = "Sign up or sign in at supabase.com and create a project. Any name and region; " +
                "keep the database password somewhere safe.",
        ) {
            TextAction("Open Supabase", onClick = { openUrl(context, "https://supabase.com/dashboard") })
        }

        GuideStep(
            number = 2,
            title = "Run the setup SQL",
            body = "Copy the SQL, open the SQL editor, paste it and press Run. It should say " +
                "“Success. No rows returned”.",
        ) {
            PrimaryButton(
                if (copied) "Copied" else "Copy setup SQL",
                enabled = setupSql.isNotEmpty(),
                onClick = {
                    clipboard.setText(AnnotatedString(setupSql))
                    copied = true
                },
                modifier = Modifier.fillMaxWidth(),
            )
            TextAction("Open the SQL editor", onClick = {
                openUrl(context, "https://supabase.com/dashboard/project/_/sql/new")
            })
        }

        GuideStep(
            number = 3,
            title = "Create your account",
            body = "In Authentication → Users, add a user with an email and password. This is the " +
                "account both apps sign in with - not your Supabase login.",
        ) {
            TextAction("Open Authentication", onClick = {
                openUrl(context, "https://supabase.com/dashboard/project/_/auth/users")
            })
        }

        GuideStep(
            number = 4,
            title = "Copy the URL and key",
            body = "In Project Settings → API. The key starts with sb_publishable_ - never paste " +
                "the secret or service_role key.",
        ) {
            TextAction("Open API settings", onClick = {
                openUrl(context, "https://supabase.com/dashboard/project/_/settings/api")
            })
        }

        Spacer(Modifier.height(8.dp))
        PrimaryButton("I have them - connect", onClick = onBack, modifier = Modifier.fillMaxWidth())
    }
}

@Composable
private fun GuideStep(
    number: Int,
    title: String,
    body: String,
    extra: @Composable ColumnScope.() -> Unit = {},
) {
    InfoCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(26.dp)
                    .background(MaterialTheme.colorScheme.primary, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    number.toString(),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onPrimary,
                )
            }
            Spacer(Modifier.width(10.dp))
            Text(title, style = MaterialTheme.typography.titleMedium)
        }
        Text(
            body,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        extra()
    }
    Spacer(Modifier.height(10.dp))
}

// --- permissions --------------------------------------------------------------------------------

@Composable
fun PermissionsScreen(access: AccessLevel, onChanged: () -> Unit, onContinue: () -> Unit) {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { onChanged() }

    ScreenScaffold(
        title = "Photo access",
        subtitle = "GallerySync only reads the photos you already take. It never edits or deletes anything on the phone.",
        step = 1,
    ) {
        when (access) {
            AccessLevel.FULL -> {
                StatusPill("Full library", Tone.SUCCESS)
                Spacer(Modifier.height(12.dp))
                Text("New camera photos are picked up automatically.", style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(20.dp))
                PrimaryButton("Continue", onClick = onContinue, modifier = Modifier.fillMaxWidth())
            }

            AccessLevel.SELECTED -> {
                StatusPill("Selected photos only", Tone.WARNING)
                Spacer(Modifier.height(12.dp))
                WarningCard(
                    "A photo taken later will not be included, and the app cannot see it at " +
                        "all - not even to tell you it exists. Choose “Allow all” unless you want " +
                        "to re-pick photos regularly.",
                    tone = Tone.WARNING,
                )
                Spacer(Modifier.height(16.dp))
                PrimaryButton(
                    "Allow all photos",
                    onClick = { launcher.launch(requiredPermissions()) },
                    modifier = Modifier.fillMaxWidth(),
                )
                TextAction("Continue with the selection", onClick = onContinue)
                TextAction("Open app settings", onClick = { openAppSettings(context) })
                Text(
                    "Android only offers the photo dialog once per launch; if tapping “Allow all " +
                        "photos” does nothing, change it in app settings.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            AccessLevel.NONE -> {
                StatusPill("No access", Tone.DANGER)
                Spacer(Modifier.height(12.dp))
                Text("Without photo access there is nothing to sync.", style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(16.dp))
                PrimaryButton(
                    "Grant access",
                    onClick = { launcher.launch(requiredPermissions()) },
                    modifier = Modifier.fillMaxWidth(),
                )
                TextAction("Open app settings", onClick = { openAppSettings(context) })
            }
        }
    }
}

// --- battery ------------------------------------------------------------------------------------

@Composable
fun BatteryScreen(ignoring: Boolean, onDone: () -> Unit) {
    val context = LocalContext.current

    ScreenScaffold(
        title = "Keep syncing",
        subtitle = "Android stops background work it thinks you are not using. Tell it not to stop GallerySync.",
        step = 2,
    ) {
        StatusPill(
            if (ignoring) "Battery optimisation is off" else "Battery optimisation is on",
            if (ignoring) Tone.SUCCESS else Tone.WARNING,
        )

        Spacer(Modifier.height(16.dp))
        InfoCard(title = "Samsung (One UI)") {
            Text(
                "1. Settings → Battery → Background usage limits\n" +
                    "2. Turn off “Put unused apps to sleep”\n" +
                    "3. Under “Never sleeping apps”, add GallerySync\n" +
                    "4. Settings → Apps → GallerySync → Battery → Unrestricted\n" +
                    "5. Turn off “Adaptive battery” if it still gets delayed",
                style = MaterialTheme.typography.bodySmall,
            )
            TextAction("Other phones: dontkillmyapp.com", onClick = {
                openUrl(context, "https://dontkillmyapp.com/samsung")
            })
        }

        Spacer(Modifier.height(20.dp))
        PrimaryButton(
            "Open battery settings",
            onClick = { openBatterySettings(context) },
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(4.dp))
        TextAction("Done", onClick = onDone)
        Text(
            "You can change this later; the status screen keeps a reminder while it is on.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

// --- sync settings ------------------------------------------------------------------------------

@Composable
fun SettingsScreen(
    app: GallerySyncApp,
    initial: SyncPreferences,
    onSaved: (SyncPreferences) -> Unit,
    onCancel: () -> Unit,
) {
    var preferences by remember { mutableStateOf(initial) }
    var showFrom by remember { mutableStateOf(false) }
    var showTo by remember { mutableStateOf(false) }
    val fromPicker = rememberDatePickerState(initialSelectedDateMillis = preferences.backfillFromMs.takeIf { it > 0 })
    val toPicker = rememberDatePickerState(initialSelectedDateMillis = preferences.backfillToMs.takeIf { it > 0 })

    val savedSettings = remember { app.credentials.load() }
    var deviceName by remember { mutableStateOf(savedSettings?.deviceId.orEmpty()) }

    ScreenScaffold(title = "Sync settings", subtitle = "When and what GallerySync picks up.") {
        InfoCard(title = "Conditions") {
            SwitchRow("Only sync on Wi-Fi", preferences.wifiOnly) {
                preferences = preferences.copy(wifiOnly = it)
            }
            SwitchRow("Only sync while charging", preferences.onlyWhileCharging) {
                preferences = preferences.copy(onlyWhileCharging = it)
            }
        }

        Spacer(Modifier.height(12.dp))
        InfoCard(title = "Folders") {
            Text(
                "The camera roll is always included. Everything else is opt-in.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            SwitchRow("Screenshots", preferences.includeScreenshots) {
                preferences = preferences.copy(includeScreenshots = it)
            }
            SwitchRow("WhatsApp images", preferences.includeWhatsApp) {
                preferences = preferences.copy(includeWhatsApp = it)
            }
            SwitchRow("Downloads", preferences.includeDownloads) {
                preferences = preferences.copy(includeDownloads = it)
            }
            SwitchRow(
                "Videos",
                preferences.includeVideos,
                description = "From the same folders. The free plan's 50 MB upload limit still applies.",
            ) {
                preferences = preferences.copy(includeVideos = it)
            }
        }

        Spacer(Modifier.height(12.dp))
        InfoCard(title = "History") {
            SwitchRow("Include photos from before setup", preferences.backfillBeforeSetup) {
                preferences = preferences.copy(backfillBeforeSetup = it)
            }
            Text(
                "Off by default: only photos taken after setup sync. Turning it on rescans " +
                    "the library from the beginning (already-synced photos are deduplicated by hash).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (preferences.backfillBeforeSetup) {
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    TextAction("From: ${dayLabel(preferences.backfillFromMs)}", onClick = { showFrom = true })
                    TextAction("To: ${dayLabel(preferences.backfillToMs)}", onClick = { showTo = true })
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        InfoCard(title = "Battery") {
            Text(
                "Automatic syncs stay away below:",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(15, 30, 50).forEach { floor ->
                    FilterChip(
                        selected = preferences.batteryFloor == floor,
                        onClick = { preferences = preferences.copy(batteryFloor = floor) },
                        label = { Text("$floor%") },
                    )
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        InfoCard(title = "This device") {
            Field(deviceName, { deviceName = it }, "Device name", "samsung-m35")
            if (savedSettings != null && deviceName.trim().isNotEmpty() && deviceName.trim() != savedSettings.deviceId) {
                TextAction("Save name", onClick = {
                    app.credentials.save(savedSettings.copy(deviceId = deviceName.trim().take(64)))
                })
            }
        }

        Spacer(Modifier.height(20.dp))
        PrimaryButton("Save", onClick = { onSaved(preferences) }, modifier = Modifier.fillMaxWidth())
        TextAction("Cancel", onClick = onCancel)

        if (showFrom) {
            DatePickerDialog(
                onDismissRequest = { showFrom = false },
                confirmButton = {
                    TextButton(onClick = {
                        preferences = preferences.copy(backfillFromMs = fromPicker.selectedDateMillis ?: 0)
                        showFrom = false
                    }) { Text("OK") }
                },
            ) { DatePicker(state = fromPicker) }
        }

        if (showTo) {
            DatePickerDialog(
                onDismissRequest = { showTo = false },
                confirmButton = {
                    TextButton(onClick = {
                        preferences = preferences.copy(backfillToMs = toPicker.selectedDateMillis ?: 0)
                        showTo = false
                    }) { Text("OK") }
                },
            ) { DatePicker(state = toPicker) }
        }
    }
}

/** "Any" for an unset bound, otherwise the local date. */
private fun dayLabel(epochMs: Long): String = if (epochMs <= 0) {
    "Any"
} else {
    java.time.Instant.ofEpochMilli(epochMs)
        .atZone(java.time.ZoneId.systemDefault())
        .format(java.time.format.DateTimeFormatter.ofPattern("d MMM yyyy"))
}

// --- queue manager ------------------------------------------------------------------------------

/**
 * What the counts on the status screen are made of, with the two actions that
 * matter: retry a row now, or drop it. The gallery originals are never touched.
 */
@Composable
fun QueueScreen(app: GallerySyncApp, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var rows by remember { mutableStateOf<List<QueuedPhoto>>(emptyList()) }

    LaunchedEffect(Unit) {
        while (true) {
            rows = app.queue.all()
            delay(2_000)
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .padding(horizontal = 24.dp, vertical = 20.dp),
    ) {
        AppHeader(
            title = "Queue",
            subtitle = "Everything this phone still owes the cloud.",
            onBack = onBack,
        )

        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            TextAction("Sync now", onClick = {
                SyncScheduling.runNow(context, app.settings.load())
            })
            TextAction("Clear finished", onClick = {
                scope.launch { app.queue.clearTerminal() }
            })
        }
        Spacer(Modifier.height(12.dp))

        if (rows.isEmpty()) {
            EmptyState("Nothing queued", "Photos and videos appear here as they are picked up.")
            return@Column
        }

        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(rows, key = { it.contentHash }) { row ->
                InfoCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        QueueThumbnail(row.uri, row.mimeType)
                        Spacer(Modifier.width(12.dp))
                        Text(
                            row.displayName.ifBlank { row.contentHash.take(12) },
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        buildString {
                            append(stageLabel(row.state))
                            append(" · ").append(formatBytes(row.byteSize))
                            row.lastError?.let { append(" · ").append(it) }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (row.lastError != null) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        TextAction("Retry now", onClick = {
                            scope.launch {
                                app.queue.clearError(row.contentHash)
                                SyncScheduling.runNow(context, app.settings.load())
                            }
                        })
                        TextAction("Remove", tone = Tone.DANGER, onClick = {
                            scope.launch { app.queue.remove(row.contentHash) }
                        })
                    }
                }
            }
        }
    }
}

/**
 * A small preview decoded from the row's own URI, bounded by its header first
 * so a 50 MB file is never read into memory. Videos keep an empty tile: a frame
 * per row would cost more than it tells.
 */
@Composable
private fun QueueThumbnail(uri: String, mimeType: String) {
    val context = LocalContext.current
    var image by remember(uri) { mutableStateOf<ImageBitmap?>(null) }

    LaunchedEffect(uri, mimeType) {
        if (mimeType.startsWith("video/")) return@LaunchedEffect

        image = withContext(Dispatchers.IO) {
            runCatching {
                val parsed = Uri.parse(uri)
                fun open() = if (parsed.scheme == "file") {
                    java.io.File(parsed.path!!).inputStream()
                } else {
                    context.contentResolver.openInputStream(parsed)
                }

                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                open()?.use { BitmapFactory.decodeStream(it, null, bounds) } ?: return@runCatching null

                var sample = 1
                while (bounds.outWidth / sample > 192 || bounds.outHeight / sample > 192) sample *= 2

                open()?.use {
                    BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
                }?.asImageBitmap()
            }.getOrNull()
        }
    }

    Box(
        Modifier
            .size(44.dp)
            .clip(MaterialTheme.shapes.small)
            .background(MaterialTheme.colorScheme.surfaceVariant),
    ) {
        image?.let {
            Image(it, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        }
    }
}

private fun stageLabel(state: String): String = when (state) {
    QueueStage.LOCAL -> "On the phone"
    QueueStage.PENDING -> "Ready to upload"
    QueueStage.UPLOADED -> "Uploaded"
    QueueStage.SYNCED -> "Synced"
    QueueStage.SKIPPED -> "Skipped"
    else -> state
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
    onOpenQueue: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var counts by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    var failedRows by remember { mutableIntStateOf(0) }
    var last by remember { mutableStateOf(app.runLog.last()) }
    var usage by remember { mutableIntStateOf(app.setup.lastUsageBytes.toInt()) }
    var requestedAt by remember { mutableStateOf(0L) }
    var probe by remember { mutableStateOf<String?>(null) }
    var showQueue by remember { mutableStateOf(false) }
    var update by remember { mutableStateOf<String?>(null) }

    // At most one GitHub API call a day; the answer is cached in SetupStore.
    LaunchedEffect(Unit) {
        update = UpdateCheck.latest(app.setup, BuildConfig.VERSION_NAME)
    }

    // Read once, not in the composition body: sealed preferences open through
    // the Keystore, and this screen recomposes every two seconds.
    val settings = remember { app.credentials.load() }

    // The system photo picker: send specific photos or videos now, whatever
    // the watermark says. The bytes are copied before a worker can run.
    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(20),
    ) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            val items = withContext(Dispatchers.IO) { uris.mapNotNull { SharedIntake.copy(context, it) } }
            if (items.isEmpty()) return@launch
            SyncScheduling.runShared(context, app.settings.load(), items)
            Toast.makeText(context, "Queued - syncing in the background", Toast.LENGTH_SHORT).show()
        }
    }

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

    val quotaTone = when {
        usage >= Quota.CAPACITY * 90 / 100 -> Tone.DANGER
        usage >= Quota.CAPACITY * 70 / 100 -> Tone.WARNING
        else -> Tone.ACCENT
    }

    ScreenScaffold(
        title = "GallerySync",
        brand = true,
        action = {
            PrimaryButton(
                "Sync now",
                compact = true,
                busy = requestedAt > 0 && (last?.finishedAtMs ?: 0L) < requestedAt,
                onClick = {
                    SyncScheduling.runNow(context, app.settings.load())
                    requestedAt = System.currentTimeMillis()
                },
            )
        },
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            StatusPill(
                when (access) {
                    AccessLevel.FULL -> "Full library"
                    AccessLevel.SELECTED -> "Selected photos"
                    AccessLevel.NONE -> "No access"
                },
                when (access) {
                    AccessLevel.FULL -> Tone.SUCCESS
                    AccessLevel.SELECTED -> Tone.WARNING
                    AccessLevel.NONE -> Tone.DANGER
                },
            )
            if (optimised) StatusPill("Battery optimisation on", Tone.WARNING)
            if (app.setup.isHeld()) StatusPill("Paused", Tone.WARNING)
        }

        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            if (app.setup.isHeld()) {
                TextAction("Resume sync", onClick = {
                    app.setup.paused = false
                    app.setup.snoozedUntilMs = 0
                    SyncScheduling.runNow(context, app.settings.load())
                })
            } else {
                TextAction("Pause", onClick = { app.setup.paused = true })
                TextAction("Snooze 1 hour", onClick = {
                    app.setup.snoozedUntilMs = System.currentTimeMillis() + 60 * 60 * 1000
                })
            }
        }

        // What the upload half is doing right now, straight from the worker.
        val running by SyncProgress.running.collectAsState()
        running?.let { progress ->
            Spacer(Modifier.height(12.dp))
            InfoCard {
                Text(
                    if (progress.fileName.isEmpty()) "Starting…" else "Uploading ${progress.fileName}",
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(8.dp))
                LinearProgressIndicator(
                    progress = {
                        if (progress.total > 0) progress.done.toFloat() / progress.total else 0f
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    "${progress.done} of ${progress.total}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Spacer(Modifier.height(16.dp))
        StatGrid(
            listOf(
                "Queued" to (count(QueueStage.LOCAL) + count(QueueStage.PENDING)).toString(),
                "Uploaded" to count(QueueStage.UPLOADED).toString(),
                "Synced" to count(QueueStage.SYNCED).toString(),
                "Buffer" to "${Quota.percent(usage.toLong().coerceAtLeast(0))}%",
            ),
        )

        Spacer(Modifier.height(12.dp))
        InfoCard {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Cloud buffer", style = MaterialTheme.typography.titleMedium)
                Text(
                    formatBytes(usage.toLong().coerceAtLeast(0)) + " of 1 GB",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(10.dp))
            SlimProgress(
                fraction = usage.coerceAtLeast(0).toFloat() / Quota.CAPACITY,
                tone = quotaTone,
            )
            Text(
                "The laptop clears this as it syncs. At 90% the phone pauses uploads.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Spacer(Modifier.height(12.dp))
        InfoCard {
            Text(
                "LAST RUN",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(4.dp))
            // The sentence changes when a run finishes: a short cross-fade is
            // the feedback that the screen noticed, without a spinner.
            AnimatedContent(
                targetState = lastRunLine(last),
                transitionSpec = {
                    fadeIn(tween(Motion.STANDARD_MS, easing = Motion.easing)) togetherWith
                        fadeOut(tween(Motion.FAST_MS))
                },
                label = "lastRun",
            ) { line ->
                Text(line, style = MaterialTheme.typography.bodyMedium)
            }
            if (requestedAt > 0 && (last?.finishedAtMs ?: 0L) < requestedAt) {
                Text(
                    "Sync requested - waiting for the run to finish.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            probe?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

        if (last?.code == ErrorCodes.PROJECT_PAUSED) {
            Spacer(Modifier.height(12.dp))
            WarningCard(
                "The project looks paused. Open the Supabase dashboard, press “Resume project”, then sync now.",
                tone = Tone.WARNING,
            )
        }

        if (access == AccessLevel.SELECTED) {
            Spacer(Modifier.height(12.dp))
            WarningCard(
                "Selected photos only: photos taken from now on are invisible to the app, so " +
                    "they will not sync until you re-pick them.",
                tone = Tone.WARNING,
            )
        }

        Spacer(Modifier.height(8.dp))
        TextAction(if (showQueue) "Hide queue" else "Show queue", onClick = { showQueue = !showQueue })
        AnimatedVisibility(showQueue) {
            InfoCard(title = "Queue") {
                ListRow("On the phone", count(QueueStage.LOCAL).toString())
                ListRow("Ready to upload", count(QueueStage.PENDING).toString())
                ListRow("Waiting for the laptop", count(QueueStage.UPLOADED).toString())
                ListRow("Synced", count(QueueStage.SYNCED).toString())
                ListRow("Skipped", count(QueueStage.SKIPPED).toString())
                ListRow("Failed (will retry)", failedRows.toString())
                TextAction("Manage queue", onClick = onOpenQueue)
            }
        }

        update?.let { version ->
            Spacer(Modifier.height(4.dp))
            TextAction(
                "$version is available - open the release",
                onClick = {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(UpdateCheck.RELEASES_PAGE)))
                },
            )
        }

        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            TextAction("Sync settings", onClick = onOpenSettings)
            TextAction("Project", onClick = onEditProject)
            if (access != AccessLevel.FULL) {
                TextAction("Photo access", onClick = onOpenPermissions)
            }
        }

        Spacer(Modifier.height(4.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            TextAction(
                "Send photos now",
                onClick = {
                    picker.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo),
                    )
                },
            )
        }

        Spacer(Modifier.height(4.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            TextAction(
                "Test the connection",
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
            )
            TextAction("Export log", onClick = {
                val share = Intent(Intent.ACTION_SEND)
                    .setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, app.runLog.exportText())
                context.startActivity(Intent.createChooser(share, "Export the GallerySync log"))
            })
        }
    }
}

/** The last run in one sentence; the code is the cause, the sentence is the meaning. */
private fun lastRunLine(entry: RunLog.Entry?): String {
    if (entry == null) return "No run has finished yet."

    val whenText = ago(entry.finishedAtMs)
    return when {
        entry.code == ErrorCodes.STORAGE_QUOTA ->
            "Last run $whenText: the cloud buffer is almost full. The laptop has to sync first."

        entry.code != null ->
            "Last run $whenText: ${explain(entry.code)} (${entry.code})" +
                if (entry.retried) " It will be retried automatically." else ""

        else -> buildString {
            append("Last run $whenText: ${entry.uploaded} uploaded")
            if (entry.failed > 0) append(", ${entry.failed} could not be sent")
            if (entry.skipped > 0) append(", ${entry.skipped} skipped")
            append(if (entry.retried) "; more to come automatically." else ".")
        }
    }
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
        media + Manifest.permission.READ_MEDIA_VIDEO + Manifest.permission.POST_NOTIFICATIONS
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

    ErrorCodes.SCHEMA ->
        "The project's schema is behind this app. Run supabase/setup.sql, or the latest " +
            "migration in supabase/migrations, in the SQL editor."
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
    bytes < 1024 * 1024 -> "${bytes / 1024} KiB"
    bytes < 1024L * 1024 * 1024 -> String.format("%.1f MiB", bytes / (1024.0 * 1024.0))
    else -> String.format("%.2f GB", bytes / (1024.0 * 1024 * 1024))
}
