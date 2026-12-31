package dev.indla.island.service.overlay

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.os.Build
import android.util.Log
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import android.view.accessibility.AccessibilityEvent
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.IntOffset
import androidx.core.content.ContextCompat
import dagger.hilt.android.AndroidEntryPoint
import dev.indla.island.data.OverlayKeeper
import dev.indla.island.data.SettingsRepository
import dev.indla.island.data.icons.IconStore
import dev.indla.island.engine.IslandEngine
import dev.indla.island.model.Environment
import dev.indla.island.model.IslandAppearance
import dev.indla.island.model.IslandMode
import dev.indla.island.model.IslandUiState
import dev.indla.island.model.ItemKind
import dev.indla.island.model.LiveContent
import dev.indla.island.model.MediaCommand
import dev.indla.island.model.SystemEvent
import dev.indla.island.ui.island.HitRegistry
import dev.indla.island.ui.island.IslandHitCallbacks
import dev.indla.island.ui.island.IslandHitLayer
import dev.indla.island.ui.island.IslandLayout
import dev.indla.island.ui.island.IslandRect
import dev.indla.island.ui.island.IslandSurface
import dev.indla.island.ui.island.LocalIconStore
import dev.indla.island.ui.island.Transparency
import javax.inject.Inject
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Draws the island over the status bar. A normal TYPE_APPLICATION_OVERLAY renders below the
 * status bar and can't sit on the cutout, so this uses TYPE_ACCESSIBILITY_OVERLAY.
 *
 * Two windows, so nothing is resized per frame:
 * 1. Render window: fixed at the largest size, not touchable, transparent. Compose morphs the
 *    island inside it on the GPU.
 * 2. Hit window: invisible, sized to the island's resting bounds, updated once per state change.
 *    It catches taps and swipes; everything else passes through. It becomes focusable only while
 *    the reply box is open, so the keyboard can attach.
 * Plus a blur window under both, moved to the expanded card's bounds once the card settles.
 */
@AndroidEntryPoint
class IslandAccessibilityService : AccessibilityService() {
    @Inject lateinit var engine: IslandEngine
    @Inject lateinit var settings: SettingsRepository
    @Inject lateinit var icons: IconStore

    private val scope = MainScope()
    private var owner: OverlayLifecycleOwner? = null
    private val registry = HitRegistry()
    private lateinit var windowManager: WindowManager
    private lateinit var keyguard: KeyguardManager

    private var renderView: ComposeView? = null
    private var hitHost: HitHostView? = null
    private val renderParams = baseParams(LayoutParams.FLAG_NOT_TOUCHABLE or LayoutParams.FLAG_NOT_FOCUSABLE)
    private val hitParams = baseParams(hitFlags(touchable = false, focusable = false))

    private val metrics = mutableStateOf<ScreenMetrics?>(null)
    /** Live offset while the user drags the island in position-edit mode, in dp. */
    private val dragOffset = mutableStateOf<Offset?>(null)
    private val hitOrigin = mutableStateOf(IntOffset.Zero)
    private val reduceTransparency = mutableStateOf(false)
    private val blurShown = mutableStateOf(false)
    private var imePackages: Set<String> = emptySet()
    private var lastMode = IslandMode.REST
    private var lastContent: Any? = null
    private var shadeFromEvents = false
    private var blurJob: Job? = null
    private var windowsJob: Job? = null
    private val booster by lazy {
        RefreshRateBooster(this, scope) { rate ->
            val view = renderView ?: return@RefreshRateBooster
            renderParams.preferredRefreshRate = rate
            runCatching { windowManager.updateViewLayout(view, renderParams) }
        }
    }
    private var blur: BlurWindow? = null
    private var systemEvents: SystemEventMonitor? = null
    private var lastNight: Boolean? = null
    private val copies = CopyWatcher { engine.onSystemEvent(it) }
    private val biometrics by lazy { BiometricWatcher { showAuthGlance(it) } }
    private val controls by lazy { ControlPress(this, scope) }

    override fun onServiceConnected() {
        // Each start and stop once in logcat: when the island vanishes, this says whether
        // Android unbound the service or only the island hid.
        Log.i(TAG, "service connected")
        windowManager = getSystemService(WindowManager::class.java)
        keyguard = getSystemService(KeyguardManager::class.java)
        imePackages = getSystemService(InputMethodManager::class.java)
            ?.enabledInputMethodList?.map { it.packageName }?.toSet().orEmpty()
        reduceTransparency.value = Transparency.reduced(this)
        metrics.value = ScreenMetrics.read(this, windowManager)
        val lifecycleOwner = OverlayLifecycleOwner().also { it.start() }
        owner = lifecycleOwner
        // A crash here makes Android mark the service as broken ("Not working") and stop binding
        // it until the app is reinstalled, so nothing at startup may throw.
        try {
            // Added first so it stays under the island's own windows.
            blur = runCatching { BlurWindow(this) { supported -> if (!supported) blurShown.value = false }.also { it.create() } }.getOrNull()
            addRenderWindow(lifecycleOwner)
            addHitWindow(lifecycleOwner)
        } catch (e: RuntimeException) {
            Log.e(TAG, "couldn't add the island windows", e)
            tearDown()
            return
        }
        OverlayKeeper.markRunning(this)
        lastNight = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        registerScreenReceiver()
        scope.launch {
            // Text events only while the Clipboard glance is on: they're frequent, so they cost
            // nothing when it's off.
            settings.settings.map { it.live.clipboard && it.enabled }.distinctUntilChanged().collect(::listenForCopies)
        }
        systemEvents = SystemEventMonitor(this) { engine.onSystemEvent(it) }.also { it.start() }
        updateEnvironment { it.copy(landscape = metrics.value?.landscape == true, locked = keyguard.isKeyguardLocked) }
        scheduleReadWindows()

        scope.launch {
            combine(engine.state, snapshotFlow { metrics.value to dragOffset.value }) { s, _ -> s }
                .collect(::onState)
        }
        engine.setOverlayConnected(true)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        when (event.eventType) {
            AccessibilityEvent.TYPE_ANNOUNCEMENT -> biometrics.onAnnouncement(event)
            AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED -> copies.onSelection(event)
            AccessibilityEvent.TYPE_VIEW_CLICKED, AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED -> copies.onAction(event)
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> scheduleReadWindows()
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                onWindowState(event)
                scheduleReadWindows()
            }
        }
    }

    private fun onWindowState(event: AccessibilityEvent) {
        val pkg = event.packageName?.toString() ?: return
        val cls = event.className?.toString().orEmpty()
        when {
            // Second opinion for skins whose shade isn't a full-height SystemUI window.
            pkg == SYSTEM_UI -> if (!keyguard.isKeyguardLocked && looksLikeShade(event)) {
                shadeFromEvents = true
                updateEnvironment { it.copy(shadeOpen = true) }
            }
            pkg in imePackages || cls.startsWith("android.inputmethodservice") -> Unit
            // Island's own blur dialog isn't "the app in front"; its settings screen is.
            pkg == packageName && cls.startsWith("android.") -> Unit
            cls in TRANSIENT_CLASSES -> Unit
            else -> {
                shadeFromEvents = false
                updateEnvironment { it.copy(foregroundPackage = pkg, shadeOpen = false) }
            }
        }
    }

    /**
     * Window changes arrive in bursts (an app launch fires a dozen); read the list once per burst
     * instead of once per event, since each read is a round trip to the system.
     */
    private fun scheduleReadWindows() {
        if (windowsJob?.isActive == true) return
        windowsJob = scope.launch {
            delay(WINDOWS_COALESCE_MS)
            readWindows()
        }
    }

    /**
     * The window list says what insets can't tell an overlay above the status bar: whether the
     * status bar is on screen (hidden = full-screen video or a game) and whether the shade is
     * pulled down (a SystemUI window covering most of the screen). Only window types and bounds
     * are read, never their content. This is framework-level, so it behaves the same on
     * One UI, HyperOS and OriginOS as on Pixel.
     */
    private fun readWindows() {
        val m = metrics.value ?: return
        val list = runCatching { windows }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return
        val screenW = m.widthDp * m.density
        val screenH = m.heightDp * m.density
        val bounds = android.graphics.Rect()
        var statusBar = false
        var shade = false
        for (w in list) {
            if (w.type != android.view.accessibility.AccessibilityWindowInfo.TYPE_SYSTEM) continue
            w.getBoundsInScreen(bounds)
            if (bounds.top <= 0 && bounds.width() >= screenW * 0.8f && bounds.height() in 1..(screenH / 6).toInt()) statusBar = true
            if (bounds.height() >= screenH / 2 && bounds.width() >= screenW * 0.8f) shade = true
        }
        // The lock screen is itself a full-height SystemUI window; it isn't the shade, and the
        // island belongs on it.
        val locked = keyguard.isKeyguardLocked
        if (locked) shadeFromEvents = false
        val fullscreen = !statusBar && !shade && !locked
        // Either signal hides the island: window shapes differ between OEM skins.
        updateEnvironment {
            it.copy(fullscreen = fullscreen, shadeOpen = !locked && (shade || shadeFromEvents), locked = locked)
        }
        if (debugLog) Log.d(TAG, "windows: statusBar=$statusBar shade=$shade -> ${engine.environment}")
    }

    /**
     * An unlock arrives while the lock screen is still leaving; for a moment the island can read
     * the screen as full screen or locked and drop the glance. Try again briefly until it shows.
     */
    private fun showAuthGlance(glance: LiveContent.System, attempt: Int = 0) {
        engine.onSystemEvent(glance)
        val s = engine.state.value
        val shown = s.visible && (s.current?.live as? LiveContent.System)?.event == glance.event
        Log.i(BIOMETRIC_TAG, "${glance.event} attempt ${attempt + 1}: shown=$shown, ${engine.environment}")
        if (!shown && attempt < AUTH_RETRIES) {
            scope.launch {
                delay(AUTH_RETRY_MS)
                showAuthGlance(glance, attempt + 1)
            }
        }
    }

    override fun onInterrupt() = Unit

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (renderView == null) return
        val night = newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        if (lastNight != null && lastNight != night) {
            engine.onSystemEvent(
                LiveContent.System(if (night) SystemEvent.DARK_MODE else SystemEvent.LIGHT_MODE, null, "On"),
            )
        }
        lastNight = night
        reduceTransparency.value = Transparency.reduced(this)
        val m = ScreenMetrics.read(this, windowManager)
        metrics.value = m
        updateRenderWindowSize()
        updateEnvironment { it.copy(landscape = m.landscape) }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        Log.i(TAG, "service unbound")
        tearDown()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        tearDown()
        scope.cancel()
        super.onDestroy()
    }

    // ---- Windows -------------------------------------------------------------------------------

    private fun addRenderWindow(lifecycleOwner: OverlayLifecycleOwner) {
        val view = ComposeView(this).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
            setContent {
                val state by engine.state.collectAsState()
                val layout = layoutFor(state.appearance) ?: return@setContent
                CompositionLocalProvider(LocalIconStore provides icons) {
                    IslandSurface(
                        state = state,
                        layout = layout,
                        hitRegistry = registry,
                        reduceTransparency = reduceTransparency.value,
                        drawReplyHint = false,
                        backdropBlur = blurShown.value,
                    )
                }
            }
        }
        lifecycleOwner.attach(view)
        watchFullscreen(view)
        renderParams.apply {
            width = LayoutParams.MATCH_PARENT
            title = "Island"
        }
        renderView = view
        updateRenderWindowSize(add = true)
    }

    private fun addHitWindow(lifecycleOwner: OverlayLifecycleOwner) {
        val host = HitHostView(this, onOutside = { engine.onOutsideTouch() }, onBack = { engine.onReplyCancelled() })
        val compose = ComposeView(this).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
            setContent {
                val state by engine.state.collectAsState()
                IslandHitLayer(state, registry, hitOrigin.value, callbacks)
            }
        }
        host.addView(compose, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        lifecycleOwner.attach(host)
        hitParams.apply {
            width = 1
            height = 1
            title = "Island touch"
            softInputMode = LayoutParams.SOFT_INPUT_ADJUST_NOTHING or LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
        }
        windowManager.addView(host, hitParams)
        hitHost = host
    }

    private fun updateRenderWindowSize(add: Boolean = false) {
        val view = renderView ?: return
        val m = metrics.value ?: return
        val layout = layoutFor(IslandAppearance()) ?: return
        // Tall enough for the biggest card (including readMore) plus the max downward position offset.
        val tallest = maxOf(
            maxOf(IslandLayout.AVATAR, IslandLayout.TEXT_ROW * (1 + IslandLayout.MAX_READ_ROWS)) + IslandLayout.GAP + IslandLayout.BUTTON_ROW,
            IslandLayout.MEDIA_ART + IslandLayout.GAP + IslandLayout.SCRUBBER + IslandLayout.MEDIA_CONTROLS,
        )
        val maxHeightDp = (layout.top + layout.bandHeight + tallest + IslandLayout.PADDING_BOTTOM + MAX_OFFSET_Y_DP)
            .coerceAtMost(m.heightDp)
        renderParams.height = (maxHeightDp * m.density).roundToInt()
        if (add) windowManager.addView(view, renderParams) else runCatching { windowManager.updateViewLayout(view, renderParams) }
    }

    private fun onState(state: IslandUiState) {
        val host = hitHost ?: return
        val m = metrics.value ?: return
        val pending = dragOffset.value
        if (pending != null && state.appearance.offsetXDp == pending.x && state.appearance.offsetYDp == pending.y) {
            dragOffset.value = null
        }
        val layout = layoutFor(state.appearance) ?: return

        if (state.mode == IslandMode.EXPANDED && lastMode != IslandMode.EXPANDED && state.visible) {
            host.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
        }
        val content = listOf(
            state.mode,
            state.current?.key,
            state.replyOpen,
            state.quickActionsOpen,
            state.visible,
            state.readMore,
            state.appearance.glassCard,
            state.appearance.sizeScale,
            state.appearance.offsetXDp,
            state.appearance.offsetYDp,
            state.appearance.preset,
            state.current?.lines?.size,
            state.current?.actions?.size,
            state.current?.live?.stableKey,
        )
        if (content != lastContent) {
            lastContent = content
            booster.boost()
            OverlayFrameStats.track(refreshRate())
            updateBlur(state, layout, m)
        }
        lastMode = state.mode

        val bounds: IslandRect? = when {
            !state.visible -> null
            // A glance over the open shade never takes the quick settings' touches.
            engine.environment.shadeOpen && state.current?.kind == ItemKind.SYSTEM -> null
            state.positionEditing && state.mode == IslandMode.REST -> layout.rest().grow(14f)
            // The resting pill opens what's in the notification panel; with no pill, rest
            // takes no touches and the status bar gets them all.
            state.mode == IslandMode.REST && state.showsRestPill && !engine.environment.shadeOpen -> layout.rest().grow(8f)
            state.mode == IslandMode.REST -> null
            state.mode == IslandMode.EXPANDED -> layout.expandedRect(state)
            state.mode == IslandMode.SPLIT -> layout.compact().union(layout.bubble()).let { u ->
                if (state.tertiary != null) u.union(layout.bubbleLeft()) else u
            }
            else -> layout.compact()
        }
        val d = m.density
        val touchable = bounds != null
        val focusable = touchable && state.replyOpen
        val x = bounds?.let { (it.left * d).roundToInt() } ?: 0
        val y = bounds?.let { (it.top * d).roundToInt() } ?: 0
        val w = bounds?.let { max(1, (it.width * d).roundToInt()) } ?: 1
        val h = bounds?.let { max(1, (it.height * d).roundToInt()) } ?: 1
        val flags = hitFlags(touchable, focusable)
        if (hitParams.x != x || hitParams.y != y || hitParams.width != w || hitParams.height != h || hitParams.flags != flags) {
            hitParams.x = x
            hitParams.y = y
            hitParams.width = w
            hitParams.height = h
            hitParams.flags = flags
            hitOrigin.value = IntOffset(x, y)
            runCatching { windowManager.updateViewLayout(host, hitParams) }
        }
    }

    /**
     * Blur only a settled card: hide it before any shrink, show it once the spring has landed,
     * so the blur window moves once per state change and never chases the animation.
     */
    private fun updateBlur(state: IslandUiState, layout: IslandLayout, m: ScreenMetrics) {
        blurJob?.cancel()
        val window = blur ?: return
        if (state.mode != IslandMode.EXPANDED || !state.visible || !state.appearance.glassCard ||
            reduceTransparency.value || !window.supported
        ) {
            window.hide()
            blurShown.value = false
            return
        }
        blurJob = scope.launch {
            delay(BLUR_SETTLE_MS)
            val r = layout.expandedRect(state)
            val d = m.density
            window.show(
                x = (r.left * d).roundToInt(),
                y = (r.top * d).roundToInt(),
                width = (r.width * d).roundToInt(),
                height = (r.height * d).roundToInt(),
                cornerPx = IslandLayout.EXPANDED_RADIUS * d,
                blurPx = (BLUR_RADIUS_DP * d).roundToInt(),
            )
            blurShown.value = true
        }
    }

    private fun layoutFor(appearance: IslandAppearance): IslandLayout? {
        val m = metrics.value ?: return null
        val drag = dragOffset.value
        val effective = if (drag != null) appearance.copy(offsetXDp = drag.x, offsetYDp = drag.y) else appearance
        return IslandLayout.compute(m.cutout, m.widthDp, m.statusBarDp, effective, m.heightDp)
    }

    private val callbacks = IslandHitCallbacks(
        onGesture = { gesture ->
            if (gesture == dev.indla.island.model.IslandGesture.LONG_PRESS) {
                hitHost?.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            }
            if (engine.state.value.mode == IslandMode.REST) onRestGesture(gesture) else engine.onGesture(gesture)
        },
        onRegionTap = { id, point ->
            hitHost?.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            val state = engine.state.value
            val action = HitRegistry.actionIndex(id)
            when {
                action != null -> engine.onActionTapped(action)
                id == HitRegistry.BUBBLE -> engine.onSelectItem(state.items.indexOf(state.secondary))
                id == HitRegistry.BUBBLE_LEFT -> engine.onSelectItem(state.items.indexOf(state.tertiary))
                id == HitRegistry.MEDIA_PREVIOUS -> engine.onMediaCommand(MediaCommand.Previous)
                id == HitRegistry.MEDIA_PLAY_PAUSE -> engine.onMediaCommand(MediaCommand.PlayPause)
                id == HitRegistry.MEDIA_NEXT -> engine.onMediaCommand(MediaCommand.Next)
                id == HitRegistry.MEDIA_SEEK -> seek(point)
                id == HitRegistry.QUICK_MUTE -> engine.onMuteApp()
                id == HitRegistry.QUICK_DISMISS || id == HitRegistry.PANEL_CLEAR -> engine.onDismissCurrent()
                id.startsWith(HitRegistry.OPEN_APP) -> {
                    // No controls offered to other apps: open it and press its own button.
                    val target = state.current?.packageName
                    val back = engine.environment.foregroundPackage
                    engine.onOpenCurrent()
                    val kind = when (id) {
                        HitRegistry.OPEN_APP + ":toggle" -> ControlPress.Kind.TOGGLE
                        HitRegistry.OPEN_APP + ":stop" -> ControlPress.Kind.STOP
                        else -> null
                    }
                    if (target != null && kind != null) controls.press(target, kind, back)
                }
                state.mode == IslandMode.REST -> onRestGesture(dev.indla.island.model.IslandGesture.TAP)
                else -> engine.onGesture(dev.indla.island.model.IslandGesture.TAP)
            }
        },
        onDrag = { delta ->
            val m = metrics.value
            if (m != null) {
                val a = engine.state.value.appearance
                val current = dragOffset.value ?: Offset(a.offsetXDp, a.offsetYDp)
                dragOffset.value = Offset(
                    (current.x + delta.x / m.density).coerceIn(-m.widthDp / 2, m.widthDp / 2),
                    (current.y + delta.y / m.density).coerceIn(-40f, 160f),
                )
            }
        },
        onDragEnd = {
            dragOffset.value?.let { offset ->
                scope.launch {
                    settings.updateAppearance { it.copy(offsetXDp = offset.x, offsetYDp = offset.y) }
                    if (dragOffset.value == offset) dragOffset.value = null
                }
            }
        },
        onReplySend = { engine.onReplySent(it) },
        onReplyCancel = { engine.onReplyCancelled() },
        onScrub = { down ->
            if (down) hitHost?.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            booster.boost()
            engine.onHold(down)
        },
    )

    /** A service has no display of its own; ask DisplayManager for the default one. */
    private fun refreshRate(): Float = getSystemService(android.hardware.display.DisplayManager::class.java)
        ?.getDisplay(android.view.Display.DEFAULT_DISPLAY)?.refreshRate ?: 60f

    private fun seek(point: Offset) {
        val media = engine.state.value.current?.live as? LiveContent.Media ?: return
        val bar = registry[HitRegistry.MEDIA_SEEK] ?: return
        if (bar.width <= 0f) return
        val fraction = ((point.x - bar.left) / bar.width).coerceIn(0f, 1f)
        engine.onMediaCommand(MediaCommand.SeekTo((media.durationMs * fraction).toLong()))
    }

    private fun listenForCopies(on: Boolean) {
        val info = serviceInfo ?: return
        val copyEvents = AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED or AccessibilityEvent.TYPE_VIEW_CLICKED or
            AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED
        info.eventTypes = if (on) info.eventTypes or copyEvents else info.eventTypes and copyEvents.inv()
        serviceInfo = info
    }

    /**
     * The resting pill: a tap opens what's in the notification panel; pulling down from it still
     * pulls down the panel itself, as the status bar under it would.
     */
    private fun onRestGesture(gesture: dev.indla.island.model.IslandGesture) {
        when (gesture) {
            dev.indla.island.model.IslandGesture.TAP -> {
                hitHost?.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                engine.onRestTap()
            }
            dev.indla.island.model.IslandGesture.SWIPE_DOWN -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
            else -> Unit
        }
    }

    // ---- Environment ---------------------------------------------------------------------------

    private fun updateEnvironment(transform: (Environment) -> Environment) {
        engine.updateEnvironment(transform(engine.environment))
    }

    private fun watchFullscreen(view: View) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            view.setOnApplyWindowInsetsListener { v, insets ->
                // The status bar source's visibility follows the focused app's request, which is
                // what full-screen video and games ask for. Inset size alone isn't enough: some
                // skins keep reporting the height while the bar is hidden.
                val hidden = !insets.isVisible(WindowInsets.Type.statusBars())
                if (debugLog) Log.d(TAG, "insets: status bar visible=${!hidden}")
                updateEnvironment { it.copy(fullscreen = hidden) }
                v.onApplyWindowInsets(insets)
            }
        } else {
            @Suppress("DEPRECATION")
            view.setOnSystemUiVisibilityChangeListener { flags ->
                updateEnvironment { it.copy(fullscreen = flags and View.SYSTEM_UI_FLAG_FULLSCREEN != 0) }
            }
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val locked = intent.action == Intent.ACTION_SCREEN_OFF || keyguard.isKeyguardLocked
            updateEnvironment { it.copy(locked = locked, shadeOpen = false) }
            if (intent.action == Intent.ACTION_USER_PRESENT) biometrics.onUnlocked()
        }
    }

    private fun registerScreenReceiver() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        // Exported: USER_PRESENT is sent by SystemUI (the lock screen), not the system itself,
        // and a non-exported receiver never hears it. All three are protected broadcasts, so no
        // other app can send them.
        ContextCompat.registerReceiver(this, screenReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
    }

    /**
     * SystemUI windows that are the notification shade. Measured on Pixel: the shade arrives as
     * a plain FrameLayout whose text carries the shade header (clock, signal); the volume panel,
     * power menu and dialogs have their own classes. Closing the shade re-announces the app
     * underneath, which clears the flag.
     */
    private fun looksLikeShade(event: AccessibilityEvent): Boolean {
        val cls = event.className?.toString().orEmpty()
        if (NOT_SHADE.any { it in cls }) return false
        val text = (event.text.joinToString(" ") + " " + (event.contentDescription ?: "")).lowercase()
        return cls == "android.widget.FrameLayout" || "Shade" in cls || "NotificationPanel" in cls ||
            CLOCK.containsMatchIn(text) || "notification" in text || "quick settings" in text
    }

    private fun tearDown() {
        if (renderView == null && hitHost == null && owner == null) return
        engine.setOverlayConnected(false)
        blurJob?.cancel()
        blurJob = null
        windowsJob?.cancel()
        windowsJob = null
        systemEvents?.stop()
        systemEvents = null
        blur?.destroy()
        blur = null
        runCatching { unregisterReceiver(screenReceiver) }
        renderView?.let {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                it.setOnApplyWindowInsetsListener(null)
            } else {
                @Suppress("DEPRECATION")
                it.setOnSystemUiVisibilityChangeListener(null)
            }
            runCatching { windowManager.removeViewImmediate(it) }
        }
        hitHost?.let { runCatching { windowManager.removeViewImmediate(it) } }
        renderView = null
        hitHost = null
        owner?.destroy()
        owner = null
    }

    /** Catches outside touches (collapse) and Back (close the reply box) for the hit window. */
    private class HitHostView(
        context: Context,
        private val onOutside: () -> Unit,
        private val onBack: () -> Unit,
    ) : FrameLayout(context) {
        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            if (ev.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                onOutside()
                return true
            }
            return super.dispatchTouchEvent(ev)
        }

        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                if (event.action == KeyEvent.ACTION_UP) onBack()
                return true
            }
            return super.dispatchKeyEvent(event)
        }
    }

    companion object {
        private const val SYSTEM_UI = "com.android.systemui"
        private const val TAG = "IslandOverlay"
        private const val BIOMETRIC_TAG = "IslandBiometric"
        private const val AUTH_RETRIES = 8
        private const val AUTH_RETRY_MS = 250L
        private const val BLUR_SETTLE_MS = 320L
        private const val WINDOWS_COALESCE_MS = 48L
        private const val BLUR_RADIUS_DP = 28f
        private const val MAX_OFFSET_Y_DP = 160f

        /** `adb shell setprop log.tag.IslandOverlay DEBUG` turns on detection logging. */
        private val debugLog get() = Log.isLoggable(TAG, Log.DEBUG)

        /** Toasts, popups and other apps' dialogs don't change which app is in front. */
        private val NOT_SHADE = listOf("Volume", "Dialog", "GlobalActions", "Toast", "Recents", "Keyguard")
        private val CLOCK = Regex("""\b\d{1,2}:\d{2}\b""")

        private val TRANSIENT_CLASSES = setOf("android.widget.Toast\$TN", "android.widget.PopupWindow")

        fun component(context: Context) = ComponentName(context, IslandAccessibilityService::class.java)

        private fun hitFlags(touchable: Boolean, focusable: Boolean): Int {
            var flags = LayoutParams.FLAG_LAYOUT_IN_SCREEN or LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                LayoutParams.FLAG_NOT_TOUCH_MODAL or LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                LayoutParams.FLAG_HARDWARE_ACCELERATED
            if (!focusable) flags = flags or LayoutParams.FLAG_NOT_FOCUSABLE
            if (!touchable) flags = flags or LayoutParams.FLAG_NOT_TOUCHABLE
            return flags
        }

        private fun baseParams(flags: Int) = LayoutParams(
            LayoutParams.WRAP_CONTENT,
            LayoutParams.WRAP_CONTENT,
            LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            flags or LayoutParams.FLAG_LAYOUT_IN_SCREEN or LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else {
                LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) setFitInsetsTypes(0)
        }

        private fun IslandRect.grow(by: Float) = IslandRect(left - by, top - by / 2, width + 2 * by, height + by, radius)

        private fun IslandRect.union(o: IslandRect): IslandRect {
            val l = minOf(left, o.left)
            val t = minOf(top, o.top)
            return IslandRect(l, t, maxOf(right, o.right) - l, maxOf(bottom, o.bottom) - t, radius)
        }
    }
}
