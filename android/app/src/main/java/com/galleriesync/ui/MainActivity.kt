package com.galleriesync.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.galleriesync.GallerySyncApp
import com.galleriesync.data.ConnectionSettings
import com.galleriesync.data.Watermark
import com.galleriesync.media.AccessLevel
import com.galleriesync.media.MediaStoreSource
import com.galleriesync.pairing.PairingPayload
import com.galleriesync.ui.theme.GallerySyncTheme
import com.galleriesync.ui.theme.Motion
import com.galleriesync.work.SharedIntake
import com.galleriesync.work.SyncScheduling
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * One activity, a handful of screens, and no navigation library: setup is a
 * short linear path whose only interesting property is that every screen reads
 * what it shows from persisted state, so a rotation or a process death lands
 * the user back where the facts say they should be.
 */
class MainActivity : ComponentActivity() {

    /**
     * Bumped in [onResume]. Every permission and battery decision is made in
     * system Settings, so a screen must re-read those facts when the user comes
     * back; without this, granting access and returning still shows "no photo
     * access" until the process restarts.
     */
    private var resumeCount = mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            GallerySyncTheme {
                Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
                    GallerySyncRoot(activity = this, resumeCount = resumeCount.intValue)
                }
            }
        }

        handleShare(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShare(intent)
    }

    override fun onResume() {
        super.onResume()
        resumeCount.intValue++
    }

    /**
     * A photo or video shared into the app is copied to the cache first: the
     * URI grant belongs to this intent, not to a worker that may run after the
     * activity is gone. The worker then treats it like any other item.
     */
    private fun handleShare(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val mimeType = intent.type ?: return
        if (!mimeType.startsWith("image/") && !mimeType.startsWith("video/")) return

        @Suppress("DEPRECATION")
        val uri = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM) ?: return

        val app = application as GallerySyncApp
        lifecycleScope.launch {
            val item = withContext(Dispatchers.IO) { SharedIntake.copy(this@MainActivity, uri) } ?: return@launch

            SyncScheduling.runShared(this@MainActivity, app.settings.load(), listOf(item))
            Toast.makeText(this@MainActivity, "Queued - syncing in the background", Toast.LENGTH_SHORT).show()
        }
    }
}

enum class Step { ONBOARDING, GUIDE, PERMISSIONS, BATTERY, SETTINGS, QUEUE, STATUS }

@Composable
fun GallerySyncRoot(activity: ComponentActivity, resumeCount: Int = 0) {
    val context = LocalContext.current
    val app = context.applicationContext as GallerySyncApp

    var settings by remember { mutableStateOf(app.credentials.load()) }
    var access by remember { mutableStateOf(MediaStoreSource(context).accessLevel()) }
    var optimised by remember { mutableStateOf(!isIgnoringBatteryOptimizations(context)) }
    var step by remember { mutableStateOf(firstStep(app, settings, access)) }

    var scanning by remember { mutableStateOf(false) }
    var scanned by remember { mutableStateOf<PairingPayload?>(null) }
    val animate = remember { animationsEnabled(context) }
    val duration = if (animate) Motion.STANDARD_MS else 0

    // Returning from system Settings is the normal way a decision arrives:
    // re-read it, and start syncing if access was just granted.
    LaunchedEffect(resumeCount) {
        access = MediaStoreSource(context).accessLevel()
        optimised = !isIgnoringBatteryOptimizations(context)
        if (resumeCount > 0) app.startSyncIfReady()
    }

    // Setup is a detour, not a place to get stuck: status is home, and back
    // returns there once the project is configured. Before that, back exits.
    BackHandler(enabled = step != Step.STATUS && settings?.isComplete == true) {
        step = Step.STATUS
    }

    if (scanning) {
        QrScannerScreen(
            activity = activity,
            onResult = { text ->
                scanned = PairingPayload.parse(text)
                scanning = false
            },
            onCancel = { scanning = false },
        )
        return
    }

    AnimatedContent(
        targetState = step,
        transitionSpec = {
            val forward = targetState.ordinal > initialState.ordinal
            val enter = fadeIn(tween(duration, easing = Motion.easing)) +
                slideInHorizontally(tween(duration, easing = Motion.easing)) {
                    if (forward) it / 2 else -it / 2
                }
            val exit = fadeOut(tween(if (animate) Motion.FAST_MS else 0)) +
                slideOutHorizontally(tween(duration, easing = Motion.easing)) {
                    if (forward) -it / 2 else it / 2
                }
            enter togetherWith exit
        },
        label = "step",
    ) { current ->
        when (current) {
            Step.ONBOARDING -> OnboardingScreen(
                initial = settings,
                scanned = scanned,
                onScanQr = { scanning = true },
                onOpenGuide = { step = Step.GUIDE },
                onSaved = { saved, session ->
                    app.forgetProject()
                    app.credentials.save(saved)
                    app.session.save(session)
                    settings = saved
                    access = MediaStoreSource(context).accessLevel()
                    optimised = !isIgnoringBatteryOptimizations(context)
                    app.startSyncIfReady()
                    step = when {
                        access == AccessLevel.NONE -> Step.PERMISSIONS
                        !app.setup.batteryAcknowledged && optimised -> Step.BATTERY
                        else -> Step.STATUS
                    }
                },
                onCancel = { if (settings?.isComplete == true) step = Step.STATUS },
            )

            Step.GUIDE -> SetupGuideScreen(onBack = { step = Step.ONBOARDING })

            Step.PERMISSIONS -> PermissionsScreen(
                access = access,
                onChanged = {
                    access = MediaStoreSource(context).accessLevel()
                    app.startSyncIfReady()
                },
                onContinue = {
                    step = if (!app.setup.batteryAcknowledged && optimised) Step.BATTERY else Step.STATUS
                },
            )

            Step.BATTERY -> BatteryScreen(
                // Passed in rather than remembered here: the user changes this
                // in system Settings, and the only signal is onResume.
                ignoring = !optimised,
                onDone = {
                    app.setup.batteryAcknowledged = true
                    step = Step.STATUS
                },
            )

            Step.SETTINGS -> SettingsScreen(
                app = app,
                initial = app.settings.load(),
                onSaved = { preferences ->
                    val before = app.settings.load()
                    app.settings.save(preferences)

                    // Turning backfill on, or moving its bounds, means scanning
                    // from the beginning; the queue dedupes by hash, so nothing
                    // is re-sent.
                    val backfillChanged = before.backfillFromMs != preferences.backfillFromMs ||
                        before.backfillToMs != preferences.backfillToMs
                    if (preferences.backfillBeforeSetup &&
                        (!before.backfillBeforeSetup || backfillChanged)
                    ) {
                        app.watermark.set(Watermark())
                    }

                    app.startSyncIfReady()
                    step = Step.STATUS
                },
                onCancel = { step = Step.STATUS },
            )

            Step.QUEUE -> QueueScreen(app = app, onBack = { step = Step.STATUS })

            Step.STATUS -> StatusScreen(
                app = app,
                access = access,
                optimised = optimised,
                onEditProject = { step = Step.ONBOARDING },
                onOpenPermissions = { step = Step.PERMISSIONS },
                onOpenSettings = { step = Step.SETTINGS },
                onOpenQueue = { step = Step.QUEUE },
            )
        }
    }
}

/** Where a cold start belongs, decided from what is actually stored on the device. */
internal fun firstStep(app: GallerySyncApp, settings: ConnectionSettings?, access: AccessLevel): Step = when {
    settings?.isComplete != true -> Step.ONBOARDING
    access == AccessLevel.NONE -> Step.PERMISSIONS
    !app.setup.batteryAcknowledged -> Step.BATTERY
    else -> Step.STATUS
}
