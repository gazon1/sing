package com.singularity.todo

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import com.singularity.todo.core.appearance.AppearanceSettingsRepository
import com.singularity.todo.core.auth.AuthGuard
import com.singularity.todo.core.settings.ThemeMode
import com.singularity.todo.core.ui.LocalHaptic
import com.singularity.todo.core.ui.components.PendingSyncProvider
import com.singularity.todo.core.ui.preview.noopClick
import com.singularity.todo.core.ui.text.LocalInternalLinkHandler
import com.singularity.todo.core.ui.text.TextLink
import com.singularity.todo.core.ui.theme.SingularityAccents
import com.singularity.todo.core.ui.theme.SingularityTheme
import com.singularity.todo.core.ui.theme.resolvedIsDark
import com.singularity.todo.feature.gate.presentation.screen.AppVersionGateScreen
import com.singularity.todo.feature.nav.LocalAppNavigator
import com.singularity.todo.feature.nav.Nav3State
import com.singularity.todo.feature.nav.NavCallbacks
import com.singularity.todo.feature.nav.Navigator
import com.singularity.todo.feature.nav.deeplink.DeepLinkTarget
import com.singularity.todo.feature.nav.internalLinkDestination
import com.singularity.todo.feature.nav.rememberNav3State
import com.singularity.todo.feature.whatsnew.presentation.screen.WhatsNewScreen
import org.koin.compose.koinInject

private const val UPDATE_URL = "https://github.com/gazon1/sing/releases"

/**
 * Android actual implementation of [App].
 *
 * Renders [AppVersionGateScreen] first — the gate checks [RemoteConfigPort]
 * and shows a blocked UI if the running version is too old. The gate handles
 * its own "Check Again" retry. When the gate passes, it renders [AppContent].
 *
 * @param deepLinkTarget When non-null, the app opens that screen on the tab the
 *   target names. Resolved from the incoming intent by the deep-link registry.
 */
@Composable
actual fun App(deepLinkTarget: DeepLinkTarget?) {
    val appearance: AppearanceSettingsRepository = koinInject()
    val themeMode by appearance.themeMode.collectAsState(initial = ThemeMode.System)
    val accentName by appearance.accentColor.collectAsState(initial = "blue")
    val accent = SingularityAccents.fromString(accentName)
    val fontSizeScale by appearance.fontSizeScale.collectAsState(initial = 1f)

    // Capture context and build intent at composition time — LocalContext.current is @Composable.
    val context = LocalContext.current
    val updateIntent = Intent(Intent.ACTION_VIEW, Uri.parse(UPDATE_URL))

    AppVersionGateScreen(
        onOpenUpdatePage = {
            @Suppress("BatteryLife")
            context.startActivity(updateIntent)
        },
        modifier =
            Modifier
                .fillMaxSize()
                // Surfaces every Modifier.testTag as an accessibility resource-id, which is how
                // external UI automation (Maestro, UIAutomator) addresses the TestTags registry.
                // Without it, Compose keeps test tags in an internal-only semantics property and
                // the whole TestTags catalogue is invisible outside the app.
                .semantics { testTagsAsResourceId = true },
        content = {
            AppContent(
                deepLinkTarget = deepLinkTarget,
                themeMode = themeMode,
                accent = accent,
                fontSizeScale = fontSizeScale,
            )
            // WhatsNew is rendered as an overlay — it observes RemoteConfigPort
            // internally and only appears when the server sets a non-null payload.
            WhatsNewScreen(
                // The dialog has no extra work on dismissal — the caller owns the result.
                onDismiss = noopClick,
                modifier = Modifier,
            )
        },
    )
}

@Composable
actual fun AppContent(
    deepLinkTarget: DeepLinkTarget?,
    themeMode: ThemeMode,
    accent: SingularityAccents,
    fontSizeScale: Float,
) {
    val state = rememberNav3State()
    val navigator = remember(state) { Navigator(state) }
    val navCallbacks =
        remember(navigator) {
            NavCallbacks(
                navigate = navigator::open,
                goBack = navigator::goBack,
                close = navigator::close,
            )
        }

    // The deep link sets the tab *and* the stack of that tab, so "back" returns to
    // the tab's own screen. `LaunchedEffect` keyed by the target also makes a repeated
    // intent with the same URI idempotent: the key does not change, the effect does
    // not re-run, the stack is not rebuilt twice.
    LaunchedEffect(deepLinkTarget, state) {
        if (deepLinkTarget != null) {
            state.openDeepLink(deepLinkTarget)
        }
    }

    // A tapped internal link opens the screen it names, in the app. The handler is
    // remembered so that the composition local's value does not change on every
    // recomposition — a link screen would otherwise be recomposed for nothing.
    val internalLinkHandler =
        remember(navCallbacks) {
            { link: TextLink.Internal ->
                val destination = internalLinkDestination(link.target)
                if (destination != null) navCallbacks.navigate(destination)
            }
        }

    // The system bars follow the app's theme, not the operating system's. The
    // flag comes from the same resolution the palette is built from, so the bars
    // and the painted palette cannot disagree: a user who forces light mode on a
    // dark phone gets light bars, not dark ones over a light app.
    //
    // The activity is reached through the context rather than injected, because
    // the edge-to-edge style is a property of the window the app is drawn in.
    // The effect is keyed by the polarity, so the window is touched when the
    // theme changes and not on every recomposition.
    val isDark = themeMode.resolvedIsDark()
    val context = LocalContext.current
    LaunchedEffect(context, isDark) {
        val activity = context.findActivity() ?: return@LaunchedEffect
        val style =
            if (isDark) {
                SystemBarStyle.dark(Color.TRANSPARENT)
            } else {
                SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
            }
        activity.enableEdgeToEdge(
            statusBarStyle = style,
            navigationBarStyle = style,
        )
    }

    SingularityTheme(themeMode = themeMode, accent = accent, fontSizeScale = fontSizeScale) {
        CompositionLocalProvider(
            LocalAppNavigator provides navCallbacks,
            LocalInternalLinkHandler provides internalLinkHandler,
            // One provider for the whole tree, so shared components can pulse haptics without
            // resolving the port — and without a preview guard. Default is NoOpHaptic, which is
            // also what desktop binds, so this line changes nothing there.
            LocalHaptic provides koinInject(),
        ) {
            AuthGuard(koinInject()) {
                PendingSyncProvider {
                    PlatformShell(state, navigator, navCallbacks)
                }
            }
        }
    }
}

/**
 * Android actual implementation of [PlatformShell].
 */
@Composable
actual fun PlatformShell(
    state: Nav3State,
    navigator: Navigator,
    navCallbacks: NavCallbacks,
) {
    // From the graph, not the host (#91) — see the desktop shell for the full story.
    val shellClock: kotlin.time.Clock = koinInject()
    val shellZone: com.singularity.todo.core.platform.TimeZoneProvider = koinInject()
    androidShellNav3Root(
        state = state,
        navigator = navigator,
        navCallbacks = navCallbacks,
        today =
            com.singularity.todo.core.platform
                .todayAt(shellClock, shellZone.current()),
    )
}

/**
 * Finds the activity the composition is hosted in.
 *
 * `LocalContext.current` is the activity itself in the common case, but it may be
 * a themed wrapper around it — so the chain is unwrapped rather than cast, and a
 * context that leads nowhere yields `null` rather than a crash.
 */
private tailrec fun Context.findActivity(): ComponentActivity? =
    when (this) {
        is ComponentActivity -> this
        is ContextWrapper -> baseContext.findActivity()
        else -> null
    }
