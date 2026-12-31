package dev.indla.island.ui.island

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector4D
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.TwoWayConverter
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.indla.island.model.IslandItem
import dev.indla.island.model.IslandMode
import dev.indla.island.model.IslandUiState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Damping ~0.8 and low-medium stiffness: settles without bounce-back. */
/** Growing overshoots a touch, like the real island; shrinking settles without a bounce. */
private val GrowSpring = spring<IslandRect>(dampingRatio = 0.74f, stiffness = 420f)
private val ShrinkSpring = spring<IslandRect>(dampingRatio = 0.92f, stiffness = 520f)
private const val FADE_OUT_MS = 90
private const val CONTENT_DELAY_MS = 70L
private const val FADE_IN_MS = 200
/** New content settles in from slightly smaller while it fades in. */
private const val CONTENT_START_SCALE = 0.94f
private const val SLIDE_DP = 28f
private const val LIFT_DP = 10f
/** How far an expanded stack's card travels on a page turn, and how small the next one starts. */
private const val PAGE_LIFT_DP = 22f
private const val DECK_START_SCALE = 0.95f

/** The cards behind a stacked island: lighter the further back, so the layers read on black. */
private val DeckColors = listOf(Color(0xFF3A3A3C), Color(0xFF242426))

private val RectConverter = TwoWayConverter<IslandRect, AnimationVector4D>(
    convertToVector = { AnimationVector4D(it.left + it.width / 2, it.top, it.width, it.height) },
    convertFromVector = { v ->
        // Radius follows the height so the pill never pinches mid-morph; cards cap at 30 dp.
        IslandRect(v.v1 - v.v3 / 2, v.v2, v.v3, v.v4, minOf(v.v4 / 2, IslandLayout.EXPANDED_RADIUS))
    },
)

/**
 * The island. One spring animates a single shape between states; everything per-frame happens
 * in draw and layer lambdas, so nothing recomposes while it moves. Content of the previous state
 * fades out before a shrink, and new content fades in ~80 ms after the shape starts moving.
 *
 * @param hitRegistry receives the bounds of interactive spots (the overlay's hit window uses it).
 * @param drawReplyHint draw the reply placeholder; the overlay's hit window draws the real field.
 * @param backdropBlur a real blur window sits behind the expanded card, so the tint can be lighter.
 */
@Composable
fun IslandSurface(
    state: IslandUiState,
    layout: IslandLayout,
    modifier: Modifier = Modifier,
    hitRegistry: HitRegistry? = null,
    reduceTransparency: Boolean = false,
    drawReplyHint: Boolean = true,
    backdropBlur: Boolean = false,
) {
    val target = layout.rectFor(state)
    val shape = remember { Animatable(target, RectConverter) }
    val contentAlpha = remember { Animatable(1f) }
    /** Horizontal slide (dp) of content when the island switches to another item. */
    val contentShift = remember { Animatable(0f) }
    val contentScale = remember { Animatable(1f) }
    /** Vertical lift (dp) when the pill switches items. */
    val contentLift = remember { Animatable(0f) }
    /** A short spring "pop" of the whole island when something new arrives. */
    val pulse = remember { Animatable(1f) }
    val scope = rememberCoroutineScope()
    var shown by remember { mutableStateOf(state) }
    val latest by rememberUpdatedState(state)
    val key = contentKey(state)

    LaunchedEffect(key, target) {
        val changed = contentKey(shown) != key
        val shrinking = target.width * target.height < shape.value.width * shape.value.height - 1f
        if (changed && shrinking) contentAlpha.animateTo(0f, tween(FADE_OUT_MS))
        // Launched outside this effect so a retarget keeps the running spring's velocity.
        scope.launch { shape.animateTo(target, if (shrinking) ShrinkSpring else GrowSpring) }
        if (changed) {
            // Same state, different item (a swipe, or the island returning to a live activity):
            // the new content slides in from the side instead of only fading.
            val switching = shown.mode == latest.mode && shown.current != null && latest.current != null &&
                shown.current?.key != latest.current?.key
            // A page turn in a stack moves like a deck: the card lifts away in the swipe's direction
            // while it fades, and the next one rises into place from the other side.
            val turn = if (switching && shown.currentIndex == latest.currentIndex) latest.pageTurn else 0
            val deck = if (latest.mode == IslandMode.EXPANDED) PAGE_LIFT_DP else LIFT_DP
            if (turn != 0) launch { contentLift.animateTo(-turn * deck, tween(CONTENT_DELAY_MS.toInt(), easing = FastOutLinearInEasing)) }
            if (!shrinking) contentAlpha.animateTo(0f, tween(CONTENT_DELAY_MS.toInt()))
            else delay(CONTENT_DELAY_MS)
            val from = shown.current?.stack
            val to = latest.current?.stack
            // Within one stack, pages run oldest to newest; between items, list order.
            val forward = if (from != null && to != null && from.missed == to.missed && shown.currentIndex == latest.currentIndex) {
                to.index >= from.index
            } else {
                latest.items.indexOfFirst { it.key == latest.current?.key } >=
                    latest.items.indexOfFirst { it.key == shown.current?.key }
            }
            shown = latest
            if (turn != 0) {
                contentLift.snapTo(turn * deck)
                contentScale.snapTo(DECK_START_SCALE)
                launch { contentLift.animateTo(0f, spring(dampingRatio = 0.82f, stiffness = Spring.StiffnessMediumLow)) }
                launch { contentScale.animateTo(1f, spring(dampingRatio = 0.85f, stiffness = Spring.StiffnessMediumLow)) }
            } else if (switching && latest.mode == IslandMode.EXPANDED) {
                contentShift.snapTo(if (forward) SLIDE_DP else -SLIDE_DP)
                launch { contentShift.animateTo(0f, spring(dampingRatio = 0.8f, stiffness = Spring.StiffnessMediumLow)) }
            } else if (switching) {
                // In the pill the content flanks the camera: sliding sideways would carry it under
                // the camera, so the new item lifts in instead.
                contentLift.snapTo(if (forward) LIFT_DP else -LIFT_DP)
                launch { contentLift.animateTo(0f, spring(dampingRatio = 0.75f, stiffness = Spring.StiffnessMedium)) }
            } else {
                contentScale.snapTo(CONTENT_START_SCALE)
                launch { contentScale.animateTo(1f, spring(dampingRatio = 0.85f, stiffness = Spring.StiffnessMediumLow)) }
            }
            contentAlpha.animateTo(1f, tween(FADE_IN_MS, easing = LinearOutSlowInEasing))
        } else {
            shown = latest
            contentShift.snapTo(0f)
            contentLift.snapTo(0f)
            contentScale.snapTo(1f)
            if (contentAlpha.value < 1f) contentAlpha.animateTo(1f, tween(FADE_IN_MS))
        }
    }

    // Same content, new values (a download tick, a song position, a stack's newest page count):
    // draw them at once. Only a different item or state goes through the fade above.
    LaunchedEffect(state) {
        if (contentKey(shown) == key) shown = state
    }

    // Pop when a new item takes the island (not on every update, not while expanded).
    var poppedKey by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(state.current?.key, state.mode) {
        val k = state.current?.key
        if (k != null && k != poppedKey && state.mode != IslandMode.EXPANDED && state.currentIndex == 0) {
            try {
                pulse.animateTo(1.07f, tween(110))
                pulse.animateTo(1f, spring(dampingRatio = 0.45f, stiffness = Spring.StiffnessMedium))
            } finally {
                if (pulse.value != 1f) pulse.snapTo(1f)
            }
        } else if (pulse.value != 1f) {
            pulse.snapTo(1f)
        }
        poppedKey = k
    }

    val visibility by animateFloatAsState(if (state.visible) 1f else 0f, tween(160), label = "visibility")
    // Once faded out (full-screen video, the shade, landscape), compose nothing: no waveform,
    // ticking timer or spinner keeps drawing frames nobody can see.
    val gone by remember { derivedStateOf { visibility == 0f } }
    // With the resting pill off, the shape shrinks onto the camera and then fades away; it comes
    // back instantly when something new arrives, so the morph still starts from the camera.
    val hiddenRest = state.mode == IslandMode.REST && !state.showsRestPill
    val shapeAlpha by animateFloatAsState(
        if (hiddenRest) 0f else 1f,
        if (hiddenRest) tween(durationMillis = 180, delayMillis = 220) else snap(),
        label = "shapeAlpha",
    )
    val bubbleScale by animateFloatAsState(
        if (state.mode == IslandMode.SPLIT && state.visible) 1f else 0f,
        spring(dampingRatio = 0.7f, stiffness = Spring.StiffnessMediumLow),
        label = "bubble",
    )
    val appearance = state.appearance
    val accent = Color(appearance.accentArgb)
    val intensity = appearance.glassIntensity.coerceIn(0f, 1f)
    val tint by animateFloatAsState(
        when {
            // Solid black by default: the expanded card matches the pill and the camera.
            !appearance.glassCard || reduceTransparency -> 1f
            backdropBlur -> 0.5f + 0.3f * intensity
            else -> 0.78f + 0.17f * intensity
        },
        tween(220),
        label = "tint",
    )
    val attached = layout.attachedToTop
    val edge = remember { GlassEdge() }
    // A stack is a deck: up to two cards peek out under the island, one over the other.
    val stackLayers = state.current?.stack?.takeIf { state.mode != IslandMode.REST }?.let { minOf(it.size - 1, 2) } ?: 0
    val deck by animateFloatAsState(
        stackLayers.toFloat(),
        spring(dampingRatio = 0.7f, stiffness = Spring.StiffnessMediumLow),
        label = "deck",
    )

    Box(
        modifier.fillMaxSize().graphicsLayer {
            alpha = visibility
            scaleX = pulse.value
            scaleY = pulse.value
            // Grow from the camera, not from the window's centre.
            transformOrigin = TransformOrigin(
                (layout.centerX.dp.toPx() / size.width).coerceIn(0f, 1f),
                (layout.top.dp.toPx() / size.height).coerceIn(0f, 1f),
            )
        },
    ) {
        if (gone && !state.visible) return@Box
        Canvas(Modifier.fillMaxSize()) {
            val r = shape.value
            // 0 while a pill, 1 once it's a card: the pill is solid black so it merges with
            // the camera hole; the card becomes dark frosted glass with a lit edge.
            val glass = ((r.height - layout.restHeight) / 56f).coerceIn(0f, 1f)
            if (shapeAlpha <= 0.01f) return@Canvas
            // Back to front, so each card sits over the one behind it.
            for (i in 2 downTo 1) {
                val reveal = (deck - (i - 1)).coerceIn(0f, 1f)
                if (reveal <= 0f) continue
                val inset = maxOf(r.width * 0.07f, 9f) * i
                val drop = (if (glass > 0.5f) 7f else 4.5f) * i * reveal
                drawIsland(
                    IslandRect(r.left + inset, r.top + drop, r.width - 2 * inset, r.height, r.radius),
                    attached,
                    DeckColors[i - 1].copy(alpha = reveal * shapeAlpha),
                )
            }
            drawIsland(r, attached, Color.Black.copy(alpha = (1f - (1f - tint) * glass) * shapeAlpha))
            if (glass > 0.01f && appearance.glassCard) {
                val px = r.toPx(this)
                drawIslandOutline(r, attached, edge.brush(Size(px.width, px.height), 0.55f * glass), px.topLeft)
            }
            if (state.positionEditing) {
                drawIsland(r, attached, accent, stroke = Stroke(width = 2.dp.toPx()))
            }
        }

        if (bubbleScale > 0.01f) {
            val bubbleRegistry = if (state.mode == IslandMode.SPLIT) hitRegistry else null
            state.secondary?.let { Bubble(it, layout.bubble(), bubbleScale, accent, bubbleRegistry, HitRegistry.BUBBLE) }
            state.tertiary?.let { Bubble(it, layout.bubbleLeft(), bubbleScale, accent, bubbleRegistry, HitRegistry.BUBBLE_LEFT) }
        }

        val shownRect = layout.rectFor(shown)
        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer {
                    alpha = contentAlpha.value
                    this.shape = IslandClip(shape.value, attached)
                    clip = true
                },
        ) {
            Box(
                Modifier.fillMaxSize().graphicsLayer {
                    translationX = contentShift.value.dp.toPx()
                    translationY = contentLift.value.dp.toPx()
                    scaleX = contentScale.value
                    scaleY = contentScale.value
                    // Settle in toward the camera, where the shape grows from.
                    transformOrigin = TransformOrigin(
                        (layout.centerX.dp.toPx() / size.width).coerceIn(0f, 1f),
                        (layout.top.dp.toPx() / size.height).coerceIn(0f, 1f),
                    )
                },
            ) {
                Box(
                    Modifier
                        .offset(shownRect.left.dp, shownRect.top.dp)
                        .requiredSize(shownRect.width.dp, shownRect.height.dp),
                ) {
                    IslandContent(shown, layout, shownRect, accent, hitRegistry, drawReplyHint)
                }
            }
        }
    }
}

/** A black circle beside the pill showing another item: a ring, art, a call, an avatar. */
@Composable
private fun Bubble(item: IslandItem, rect: IslandRect, scale: Float, accent: Color, registry: HitRegistry?, id: String) {
    Box(
        Modifier
            .offset(rect.left.dp, rect.top.dp)
            .size(rect.width.dp)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                this.shape = androidx.compose.foundation.shape.CircleShape
                clip = true
            }
            .hitRegion(registry, id),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) { drawCircle(Color.Black) }
        BubbleContent(item, rect.width.dp, accent)
    }
}

/**
 * What makes the content crossfade. A live activity only counts its stable part (a new track, a
 * call answered), so a download tick or a timer second updates in place instead of reloading.
 */
private fun contentKey(state: IslandUiState): Any {
    val item = state.current
    val content: Any? = if (item?.live != null) listOf(item.kind, item.title, item.live?.stableKey) else item?.contentHash
    return listOf(state.mode, item?.key, content, state.replyOpen, state.quickActionsOpen)
}

private data class PxRect(val topLeft: Offset, val width: Float, val height: Float, val radius: Float)

private fun IslandRect.toPx(density: Density) = with(density) {
    PxRect(Offset(left.dp.toPx(), top.dp.toPx()), width.dp.toPx(), height.dp.toPx(), radius.dp.toPx())
}

private fun roundRect(px: PxRect, attached: Boolean): RoundRect {
    val corner = CornerRadius(px.radius)
    val top = if (attached) CornerRadius.Zero else corner
    return RoundRect(
        left = px.topLeft.x,
        top = px.topLeft.y,
        right = px.topLeft.x + px.width,
        bottom = px.topLeft.y + px.height,
        topLeftCornerRadius = top,
        topRightCornerRadius = top,
        bottomRightCornerRadius = corner,
        bottomLeftCornerRadius = corner,
    )
}

private fun DrawScope.drawIsland(r: IslandRect, attached: Boolean, color: Color, stroke: Stroke? = null) {
    val px = r.toPx(this)
    if (px.width <= 0f || px.height <= 0f) return
    val path = Path().apply { addRoundRect(roundRect(px, attached)) }
    if (stroke == null) drawPath(path, color) else drawPath(path, color, style = stroke)
}

private fun DrawScope.drawIslandOutline(
    r: IslandRect,
    attached: Boolean,
    brush: androidx.compose.ui.graphics.Brush,
    origin: Offset,
) {
    val px = r.toPx(this)
    val path = Path().apply { addRoundRect(roundRect(px, attached)) }
    // The shader works in shape-local space, so draw it translated to the shape's origin.
    path.translate(Offset(-origin.x, -origin.y))
    translate(origin.x, origin.y) {
        drawPath(path, brush, style = Stroke(width = 1.dp.toPx()))
    }
}

/** Clips content to the island's current (animating) shape. */
private class IslandClip(private val rect: IslandRect, private val attached: Boolean) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline =
        Outline.Rounded(roundRect(rect.toPx(density), attached))
}
