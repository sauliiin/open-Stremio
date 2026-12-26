package com.mdblisthub.tv

import android.Manifest
import android.content.res.Configuration
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.edit
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mdblisthub.tv.core.ui.theme.HubTheme
import com.mdblisthub.tv.navigation.HubNavHost
import com.mdblisthub.tv.player.MediaCache
import com.mdblisthub.tv.ui.intro.IntroScreen
import com.mdblisthub.tv.update.AppUpdateManager
import com.mdblisthub.tv.update.AppUpdateOverlay
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * The single activity.
 *
 * A television app has no window management to speak of and one back stack, so
 * the whole interface is one activity and a Compose graph — which also means
 * the player never has to hand state across an activity boundary.
 */
class MainActivity : ComponentActivity() {

    private lateinit var appUpdateManager: AppUpdateManager
    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { }

    private var sampledFrames = 0
    private var slowFrames = 0
    private val artworkFrameListener = android.view.Window.OnFrameMetricsAvailableListener { _, frame, _ ->
        val duration = frame.getMetric(android.view.FrameMetrics.TOTAL_DURATION)
        if (duration > 0) {
            sampledFrames++
            if (duration > 50_000_000L) slowFrames++
            if (sampledFrames >= 60) {
                if (slowFrames >= 9) (application as HubApplication).artworkBudget.reduceWarmup()
                sampledFrames = 0
                slowFrames = 0
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        window.addOnFrameMetricsAvailableListener(
            artworkFrameListener, android.os.Handler(android.os.Looper.getMainLooper()),
        )

        val graph = (application as HubApplication).graph
        appUpdateManager = AppUpdateManager(this, GITHUB_REPOSITORY)

        setContent {
            val language by graph.uiPreferences.language
                .collectAsStateWithLifecycle(initialValue = graph.uiPreferences.startupLanguage())
            var introVisible by rememberSaveable {
                mutableStateOf(graph.uiPreferences.startupIntroEnabled())
            }

            LaunchedEffect(introVisible) {
                if (introVisible) {
                    graph.warmHomeArtworkDuringIntro()
                } else {
                    // Neither operation belongs on the critical path. The
                    // cache touches storage quota and SQLite, while the update
                    // check reads GitHub and may hash the installed APK.
                    delay(STARTUP_SETTLE_MS)
                    withContext(Dispatchers.IO) { MediaCache.warm(this@MainActivity) }
                    appUpdateManager.checkForUpdate()
                }
            }

            val activity = this
            val localeContext = remember(language) {
                val locale = Locale.forLanguageTag(language)
                val configuration = Configuration(resources.configuration).apply {
                    setLocale(locale)
                }
                activity.createConfigurationContext(configuration)
            }

            // `Locale.setDefault` is a process-wide write and belongs nowhere
            // near a composable body: composition can run more than once for a
            // single state change, and can be discarded entirely. An effect
            // keyed on the language runs it exactly once per real change.
            LaunchedEffect(language) {
                Locale.setDefault(Locale.forLanguageTag(language))
            }

            CompositionLocalProvider(
                LocalContext provides localeContext,
                LocalConfiguration provides localeContext.resources.configuration,
                // The locale-wrapped context above is a bare `ContextImpl` —
                // not an `Activity`, and not even a `ContextWrapper`, so
                // nothing downstream can walk back to the Activity through it.
                // That silently broke Google sign-in, which needs a real
                // Activity to launch the credential picker. Publishing the
                // Activity separately is what keeps both facts available:
                // strings come from the locale context, windows from here.
                LocalHostActivity provides activity,
                LocalIntroPlaying provides introVisible,
            ) {
                HubTheme {
                    // Keeps the remote away from the screen under the opening
                    // video. Blocked here rather than by giving the video the
                    // focus: the two would then trade it back and forth while
                    // Home loads, and whatever card Home happened to have
                    // ready would inherit it when the video left. System keys
                    // go through: volume, and Back, which skips the video.
                    Box(
                        Modifier.onPreviewKeyEvent { event ->
                            introVisible && !event.nativeKeyEvent.isSystem
                        },
                    ) {
                        HubNavHost(graph = graph)
                        AppUpdateOverlay(manager = appUpdateManager)
                        if (introVisible) {
                            IntroScreen(onFinished = { introVisible = false })
                        }
                    }
                }
            }
        }

        requestNotificationPermissionOnce()
    }

    override fun onResume() {
        super.onResume()
        if (::appUpdateManager.isInitialized) appUpdateManager.onHostResumed()
    }

    override fun onDestroy() {
        window.removeOnFrameMetricsAvailableListener(artworkFrameListener)
        if (::appUpdateManager.isInitialized) appUpdateManager.close()
        super.onDestroy()
    }

    private fun requestNotificationPermissionOnce() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val preferences = getSharedPreferences(NOTIFICATION_PREFERENCES, MODE_PRIVATE)
        if (preferences.getBoolean(NOTIFICATION_PERMISSION_REQUESTED, false)) return

        preferences.edit { putBoolean(NOTIFICATION_PERMISSION_REQUESTED, true) }
        notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private companion object {
        const val GITHUB_REPOSITORY = "sauliiin/open-Stremio"
        const val NOTIFICATION_PREFERENCES = "playback_notifications"
        const val NOTIFICATION_PERMISSION_REQUESTED = "permission_requested"
        const val STARTUP_SETTLE_MS = 1_500L
    }
}
