package com.gpo.pilipala

import android.animation.ValueAnimator
import android.app.Activity
import android.app.PictureInPictureUiState
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.inspector.WindowInspector
import androidx.compose.animation.core.Animatable
import androidx.compose.material3.MotionScheme
import androidx.compose.ui.platform.AndroidUiDispatcher
import com.gpo.pilipala.ui.theme.YoinMotionRole
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import java.lang.ref.WeakReference
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.dp
import androidx.core.splashscreen.SplashScreen
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.splashscreen.SplashScreenViewProvider
import androidx.lifecycle.lifecycleScope
import androidx.navigation3.runtime.rememberNavBackStack
import com.gpo.pilipala.core.account.Account
import com.gpo.pilipala.core.net.BiliClient
import com.gpo.pilipala.feature.media.ImageViewerHost
import com.gpo.pilipala.feature.player.PipSignals
import com.gpo.pilipala.feature.video.AppShortcuts
import com.gpo.pilipala.feature.player.PlaybackService
import com.gpo.pilipala.feature.feeds.FeedStore
import com.gpo.pilipala.feature.widget.FeedWidget
import com.gpo.pilipala.feature.widget.WatchWidget
import com.gpo.pilipala.navigation.LinkResolver
import com.gpo.pilipala.ui.shell.ShellRequests
import com.gpo.pilipala.navigation.AppNavHost
import com.gpo.pilipala.navigation.LinkRouter
import com.gpo.pilipala.navigation.Navigator
import com.gpo.pilipala.navigation.Route
import com.gpo.pilipala.ui.components.LocalSnackbarHost
import com.gpo.pilipala.ui.launch.LocalSplashHandoff
import com.gpo.pilipala.ui.launch.SplashHandoff
import com.gpo.pilipala.ui.launch.SplashHandoffOverlay
import com.gpo.pilipala.ui.theme.PiliTheme
import kotlinx.coroutines.channels.Channel
import com.gpo.pilipala.core.settings.AppSettings
import androidx.compose.runtime.snapshotFlow
import com.gpo.pilipala.ui.theme.ThemeSettings
import com.gpo.pilipala.ui.theme.WallpaperSeeds
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.math.abs
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.gpo.pilipala.core.source.Sources
import com.gpo.pilipala.core.source.VideoSource
import com.gpo.pilipala.ui.theme.YoinMotion
import com.gpo.pilipala.yt.YtApp
import com.gpo.pilipala.yt.YtLinks

class MainActivity : ComponentActivity() {
    /** [resume]: from the media notification — the playing page may already be on top. */
    private class DeepLink(val route: Route, val resume: Boolean, val shortcut: Boolean = false)

    private val deepLinks = Channel<DeepLink>(Channel.UNLIMITED)

    /** Feed ids from the feed widget's header. */
    private val feedOpens = Channel<String>(Channel.UNLIMITED)

    /** Compose has laid out its first frame: the splash may go. */
    private var firstLayout = false

    private var handoff: SplashHandoff? = null
    private var giveUp: Runnable? = null

    // Every finger, before any view: the mini bar tells a pinch from a tap even when the second
    // finger lands outside it (feature/sources/MiniBarMotion.kt).
    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        com.gpo.pilipala.feature.sources.MiniTouch.observe(ev)
        return super.dispatchTouchEvent(ev)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val splash = installSplashScreen()
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) window.isNavigationBarContrastEnforced = false
        val handoff = SplashHandoff(window).also { this.handoff = it }
        installHandoff(splash, handoff, savedInstanceState)
        lifecycleScope.launch {
            BiliClient.ensureBuvid()
            runCatching { Account.refresh() }
        }
        AppShortcuts.publishFixed(this)
        // Placed feed widgets: refetch when stale, keep the periodic refresh scheduled.
        FeedWidget.onAppOpen(applicationContext)
        lifecycleScope.launch {
            // A feed renamed, edited or deleted: placed widgets follow.
            FeedStore.feeds.drop(1).collect { FeedWidget.onFeedsChanged(applicationContext, it) }
        }
        lifecycleScope.launch {
            // Signed in, out or into another account: a placed widget swaps its 稍后再看 at once.
            Account.user.map { it?.mid }.distinctUntilChanged().drop(1).collect {
                WatchWidget.refresh(applicationContext)
            }
        }
        lifecycleScope.launch {
            // 外观 changed (深浅, 配色风格, 主色, 强调色) or the wallpaper's seeds moved: widgets repaint.
            combine(
                AppSettings.themeMode.state,
                AppSettings.dynamicColor.state,
                AppSettings.seedColor.state,
                ThemeSettings.accentSeed.state,
                ThemeSettings.colorStyle.state,
            ) { a, b, c, d, e -> listOf(a, b, c, d, e) }
                .combine(snapshotFlow { WallpaperSeeds.version.intValue }) { a, b -> a to b }
                .distinctUntilChanged().drop(1).collect {
                    WatchWidget.refresh(applicationContext)
                    FeedWidget.refresh(applicationContext)
                }
        }
        lifecycleScope.launch { snapshotFlow { PipSignals.entering }.collect { syncPipWindows() } }
        handleIntent(intent)
        setContent {
            val enabled by Sources.enabled.collectAsState()
            LaunchedEffect(enabled) { if (VideoSource.YouTube in enabled) YtApp.activate() }
            androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.fillMaxSize()) {
                AppRoot()
                // 继续播放's bar, above every page, for either source's player.
                PiliTheme { com.gpo.pilipala.feature.sources.MiniBarHost() }
            }
        }
    }

    @Composable
    private fun AppRoot() {
            val handoff = checkNotNull(handoff)
            PiliTheme {
                val snackbar = remember { SnackbarHostState() }
                val rootScope = androidx.compose.runtime.rememberCoroutineScope()
                val backStack = rememberNavBackStack(Route.Main)
                val navigator = remember(backStack) { Navigator(backStack) }
                LaunchedEffect(Unit) {
                    for (link in deepLinks) {
                        val top = backStack.lastOrNull()
                        if (link.resume && (top is Route.Video || top is Route.Bangumi)) continue
                        // A launcher shortcut for the page that is already open (the same video, 稍后再看 …).
                        if (link.shortcut && (top == link.route || (top is Route.Video && top.bvid == (link.route as? Route.Video)?.bvid))) continue
                        // Through the navigator, so the covered page is frozen for its later reveal.
                        navigator.push(link.route)
                    }
                }
                // A Bilibili page asked for from outside a page (the mini bar, a Mix row).
                LaunchedEffect(Unit) { for (route in com.gpo.pilipala.feature.sources.BiliLinks.pending) navigator.push(route) }
                // YouTube's pages go on the same stack: its navigator hands every push to this one.
                val ytNavigator = remember(backStack) { com.gpo.pilipala.yt.navigation.Navigator(backStack, this@MainActivity, host = navigator) }
                LaunchedEffect(Unit) { for (url in YtLinks.pending) ytNavigator.openUrl(url) }
                LaunchedEffect(Unit) {
                    for (id in feedOpens) {
                        // Back to the shell's 首页, which switches to the feed's tab.
                        navigator.popToMain()
                        ShellRequests.select(0)
                        FeedStore.requestFocus(id)
                    }
                }
                // The single owner of the bar icon colour: pages' wishes, else the app's light/dark.
                com.gpo.pilipala.ui.theme.ApplySystemBars(window, com.gpo.pilipala.ui.theme.LocalPiliDark.current)
                CompositionLocalProvider(
                    LocalSnackbarHost provides snackbar,
                    com.gpo.pilipala.ui.components.LocalToastScope provides rootScope,
                    LocalSplashHandoff provides handoff,
                    com.gpo.pilipala.yt.navigation.LocalNavigator provides ytNavigator,
                ) {
                    // The picture viewer: its own window above every page, sheet and dialog.
                    ImageViewerHost {
                        Box(Modifier.fillMaxSize().onGloballyPositioned { firstLayout = true }) {
                            AppNavHost(navigator)
                            SnackbarHost(
                                snackbar,
                                Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 96.dp),
                            )
                            SplashHandoffOverlay(handoff)
                        }
                    }
                }
            }
    }

    /**
     * The splash (霹雳啵, drawable/splash_icon) stays only until Compose has laid out its first
     * frame, and never past the icon's own length. On exit it waits for the icon to finish (the
     * last toe bean pops out at 875 ms), then hands over to [SplashHandoff]: from the launcher the mark
     * flies into the home header's avatar; off a link, shortcut, widget or notification it just
     * fades; with animations removed, or on a recreated activity, it is simply gone.
     */
    private fun installHandoff(splash: SplashScreen, handoff: SplashHandoff, savedInstanceState: Bundle?) {
        val created = SystemClock.uptimeMillis()
        val maxHold = resources.getInteger(R.integer.splash_icon_duration).toLong()
        splash.setKeepOnScreenCondition { !firstLayout && SystemClock.uptimeMillis() - created < maxHold }
        val launched = intent
        val fromLauncher = savedInstanceState == null &&
            launched?.action == Intent.ACTION_MAIN &&
            launched.hasCategory(Intent.CATEGORY_LAUNCHER) &&
            launched.data == null
        // Below 12 the compat splash draws inside this window, under the app's bar appearance.
        if (savedInstanceState == null && Build.VERSION.SDK_INT < Build.VERSION_CODES.S) handoff.coverBars()
        // Android 12+ calls the exit listener only for a splash it actually showed.
        giveUp = Runnable(handoff::abandonIfWaiting).also { window.decorView.postDelayed(it, SplashGiveUpMs) }
        splash.setOnExitAnimationListener { provider ->
            if (savedInstanceState != null || !ValueAnimator.areAnimatorsEnabled()) {
                handoff.skip(provider::remove)
                return@setOnExitAnimationListener
            }
            val decor = window.decorView
            decor.postDelayed({
                val icon = provider.iconView
                val hasIcon = icon.isAttachedToWindow && icon.width > 0
                val center = if (hasIcon) {
                    val at = IntArray(2).also(icon::getLocationInWindow)
                    Offset(at[0] + icon.width / 2f, at[1] + icon.height / 2f)
                } else {
                    Offset(decor.width / 2f, decor.height / 2f)
                }
                handoff.begin(
                    fly = fromLauncher,
                    iconCenter = center,
                    iconUnit = if (hasIcon) splashIconUnit(icon.width) else 0f,
                    windowSize = Size(decor.width.toFloat(), decor.height.toFloat()),
                    density = resources.displayMetrics.density,
                    remove = provider::remove,
                )
            }, remainingIconMs(provider))
        }
    }

    /**
     * px per unit of the icon's 108 viewport. Android 12+ sizes the icon view to the visible
     * 192dp circle (72 units) and draws the foreground 1.5x around it; the compat splash's
     * image view spans the whole 288dp foreground.
     */
    private fun splashIconUnit(iconPx: Int): Float =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) iconPx / 72f else iconPx / 108f

    /** What is left of the icon's animation (0 below 12, where the icon is static). */
    private fun remainingIconMs(provider: SplashScreenViewProvider): Long {
        val start = provider.iconAnimationStartMillis
        val duration = provider.iconAnimationDurationMillis
        if (start <= 0L || duration <= 0L) return 0L
        // The platform stamps the start as an Instant; read it on the clock it came from.
        val wall = System.currentTimeMillis()
        val now = if (abs(wall - start) < 60_000L) wall else SystemClock.uptimeMillis()
        return (start + duration - now).coerceIn(0L, duration)
    }

    /** Android 15+: the PiP flight has started (or was called off); the player drops its chrome at once. */
    override fun onPictureInPictureUiStateChanged(pipState: PictureInPictureUiState) {
        super.onPictureInPictureUiStateChanged(pipState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            if (pipState.isTransitioningToPip) {
                PipSignals.entering = true
            } else if (!isInPictureInPictureMode) {
                PipSignals.entering = false
            }
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: android.content.res.Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        PipSignals.entering = false
        syncPipWindows(isInPictureInPictureMode)
    }

    private val pipHidden = ArrayList<WeakReference<View>>()
    private var pipWindowsHidden = false
    private var pipEntered = false
    private var pipFade: Job? = null

    /**
     * Sheets, dialogs and popups are windows of their own, so the PiP window would carry them
     * along with the picture: they fade out as the flight starts and back in once the full
     * window is back, still open. Leaving PiP is reported as the expansion starts and nothing
     * says when it lands, so the fade-in waits [PipExpandMs]. Android 10+ (WindowInspector).
     */
    private fun syncPipWindows(inPip: Boolean = isInPictureInPictureMode) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val hide = PipSignals.entering || inPip
        val wasInPip = pipEntered
        if (inPip) pipEntered = true else if (!hide) pipEntered = false
        var added = false
        if (hide) {
            for (root in WindowInspector.getGlobalWindowViews()) {
                if (root === window.decorView || root.visibility != View.VISIBLE || !root.context.isOf(this)) continue
                if (pipHidden.none { it.get() === root }) {
                    pipHidden += WeakReference(root)
                    added = true
                }
            }
        }
        if (hide == pipWindowsHidden && !(hide && added)) return
        val views = pipHidden.mapNotNull { it.get()?.takeIf(View::isAttachedToWindow) }
        if (views.isEmpty()) {
            pipHidden.clear()
            pipWindowsHidden = false
            return
        }
        pipWindowsHidden = hide
        pipFade?.cancel()
        pipFade = lifecycleScope.launch(AndroidUiDispatcher.Main) {
            val alpha = Animatable(if (hide) views.maxOf { it.alpha } else views.minOf { it.alpha })
            val scheme = MotionScheme.standard()
            if (hide) {
                alpha.animateTo(0f, YoinMotion.fastEffectsSpec(YoinMotionRole.Standard, scheme)) {
                    views.forEach { it.alpha = minOf(it.alpha, value) }
                }
                views.forEach {
                    it.alpha = 0f
                    it.visibility = View.INVISIBLE
                }
            } else {
                if (wasInPip) delay(PipExpandMs)
                val live = views.filter(View::isAttachedToWindow)
                live.forEach {
                    it.alpha = alpha.value
                    it.visibility = View.VISIBLE
                }
                alpha.animateTo(1f, YoinMotion.defaultEffectsSpec(YoinMotionRole.Standard, scheme)) {
                    live.forEach { it.alpha = value }
                }
                live.forEach { it.alpha = 1f }
                pipHidden.clear()
            }
        }
    }

    private tailrec fun Context?.isOf(activity: Activity): Boolean = when (this) {
        activity -> true
        is ContextWrapper -> baseContext.isOf(activity)
        else -> false
    }

    override fun onResume() {
        super.onResume()
        if (!isInPictureInPictureMode) {
            PipSignals.entering = false
            syncPipWindows(inPip = false)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun onDestroy() {
        giveUp?.let(window.decorView::removeCallbacks)
        giveUp = null
        super.onDestroy()
    }

    private fun handleIntent(intent: Intent?) {
        if (intent == null) return
        // The YouTube player's notification, a YouTube link or a shared one: the YouTube part.
        if (YtLinks.handleResume(intent)) return
        val ytLink = when (intent.action) {
            Intent.ACTION_SEND -> YtLinks.firstLink(intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty())
            Intent.ACTION_VIEW -> intent.dataString?.takeIf(YtLinks::isYoutube)
            else -> null
        }
        if (ytLink != null) {
            handoff?.divert()
            YtLinks.pending.trySend(ytLink)
            return
        }
        // The feed widget's header: that feed's tab on the home page.
        intent.getStringExtra(FeedWidget.ExtraFeedId)?.takeIf { it.isNotEmpty() }?.let { id ->
            intent.removeExtra(FeedWidget.ExtraFeedId)
            handoff?.divert()
            feedOpens.trySend(id)
            return
        }
        // The widget's picker had no feed to offer: the editor.
        if (intent.getBooleanExtra(FeedWidget.ExtraNewFeed, false)) {
            intent.removeExtra(FeedWidget.ExtraNewFeed)
            handoff?.divert()
            deepLinks.trySend(DeepLink(Route.FeedEditor(), resume = false))
            return
        }
        // 分享 → PiliPaw: the first bilibili / b23.tv link in the text.
        if (intent.action == Intent.ACTION_SEND) {
            val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty()
            val link = LinkResolver.firstLink(text) ?: return
            handoff?.divert()
            routeExternal(link, resume = false)
            return
        }
        // The launcher, the live notification and the widget's open-the-app tap just bring the
        // app forward. Glance stamps a data-less intent with a glance-action: URI, which is no link.
        if (intent.action == Intent.ACTION_MAIN) return
        if (intent.data?.scheme == GlanceActionScheme) return
        val data = intent.dataString ?: return
        // A page is about to cover the home: the handoff fades instead of flying to its avatar.
        handoff?.divert()
        AppShortcuts.route(this, intent)?.let { route ->
            deepLinks.trySend(DeepLink(route, resume = false, shortcut = true))
            return
        }
        val resume = intent.getBooleanExtra(PlaybackService.EXTRA_RESUME, false)
        routeExternal(data, resume)
    }

    /** A link from outside: short links (b23.tv …) are expanded first, read-only. */
    private fun routeExternal(url: String, resume: Boolean) {
        val host = runCatching { android.net.Uri.parse(url).host.orEmpty() }.getOrDefault("")
        if (!LinkResolver.isShortHost(host)) {
            deepLinks.trySend(DeepLink(LinkRouter.route(url), resume))
            return
        }
        lifecycleScope.launch {
            deepLinks.trySend(DeepLink(LinkRouter.route(LinkResolver.expand(url)), resume))
        }
    }

    private companion object {
        const val GlanceActionScheme = "glance-action"

        /** No splash handed over by then (none was shown): the home stops waiting for one. */
        const val SplashGiveUpMs = 5_000L

        /** Leaving PiP: from the mode change to the window nearly landed full size (~420 ms on a Pixel). */
        const val PipExpandMs = 300L
    }
}
