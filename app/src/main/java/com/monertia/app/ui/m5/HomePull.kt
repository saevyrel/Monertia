package com.monertia.app.ui.m5

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.nestedscroll.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.app.ui.m5.theme.M5Motion
import com.monertia.app.ui.m5.theme.M5Prefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

internal const val FILL_THRESHOLD = .62f
private val waveEase = Easing { t -> t * t * (3f - 2f * t) }

internal class HomePull(
    private val scope: CoroutineScope,
    val keep: Boolean,
    private val retained: MutableState<Boolean> = mutableStateOf(false),
    private val glinted: MutableState<Boolean> = mutableStateOf(false),
    private val learned: MutableState<Boolean> = mutableStateOf(false)
) : NestedScrollConnection {
    var height = 0
    var hero by mutableIntStateOf(0)
    var anchor by mutableFloatStateOf(.5f)
    var fraction by mutableFloatStateOf(if (keep && retained.value) 1f else 0f)
        private set
    var subtle by mutableStateOf(false)
    /** True while the retained hero is visibly folding away. */
    var folding by mutableStateOf(false)
        private set
    /** Bottom retraction must not paint a second arc at the amount row. */
    var foldingFromBottom by mutableStateOf(false)
        private set
    private var settling: Job? = null
    private var dragging = false
    private var returning = false
    var allowPull = true
    val pinned by derivedStateOf { retained.value && keep && !subtle && fraction == 1f }
    val canFill get() = keep && !subtle && !retained.value && fraction == 0f && !dragging && !returning
    var armed by mutableStateOf(false)
        private set
    var hold by mutableStateOf(false)
        private set
    var bottomDrag by mutableStateOf(false)
        private set
    var ready by mutableStateOf(false)
        private set
    private var crossed = false
    val teach get() = hold && !learned.value
    var showButton by mutableStateOf(false)
    var resistance by mutableFloatStateOf(0f)
        private set
    var touchX by mutableFloatStateOf(.5f)
        private set
    var glint by mutableFloatStateOf(0f)
        private set
    private var timer: Job? = null
    private var glintJob: Job? = null

    private fun stopGlint() {
        glintJob?.cancel()
        glint = 0f
    }

    private fun playGlint() {
        if (glinted.value || !pinned) return
        glinted.value = true
        glintJob = scope.launch {
            animate(0f, 1f, animationSpec = tween(720, easing = CubicBezierEasing(0f, 0f, .58f, 1f))) { p, _ ->
                glint = p
            }
            glint = 0f
        }
    }


    fun disarm() {
        timer?.cancel()
        armed = false
        hold = false
        bottomDrag = false
        ready = false
        crossed = false
        resistance = 0f
        showButton = false
    }

    /** Interrupt a transient rim, cue, or second-stage gesture while retaining a settled fill. */
    fun cancelTransient() {
        timer?.cancel()
        settling?.cancel()
        disarm()
        stopGlint()
        dragging = false
        returning = false
        folding = false
        foldingFromBottom = false
        fraction = if (keep && retained.value && !subtle) 1f else 0f
    }

    fun startPush(atBottom: Boolean, x: Float) {
        if (!pinned) return
        disarm()
        stopGlint()
        hold = !atBottom
        bottomDrag = atBottom
        touchX = x
        resistance = .18f
    }

    fun push(distance: Float, threshold: Float, second: Boolean = false) {
        val progress = distance.coerceAtLeast(0f) / threshold
        ready = progress >= 1f && (hold || second)
        if (ready) crossed = true
        resistance = 1.15f - exp(-1.9f * progress)
    }

    fun releaseAmount(still: Boolean) {
        if (!hold || !pinned) return
        if (ready) {
            learned.value = true
            fold(touchX)
        } else {
            val offer = still && !crossed
            disarm()
            showButton = offer
        }
    }

    fun bottomRelease(second: Boolean = armed) {
        if (!pinned) return
        if (second) return fold(touchX, fromBottom = true)
        disarm()
        armed = true
        resistance = 1f
        timer = scope.launch {
            launch {
                animate(0f, 1f, animationSpec = tween(335, easing = LinearEasing)) { t, _ ->
                    resistance = exp(-5f * t) * cos(9f * t)
                }
                resistance = 0f
            }
            delay(1500)
            disarm()
        }
    }

    fun fold(x: Float = .5f, fromBottom: Boolean = false) {
        if (!pinned) return
        anchor = x.coerceIn(.225f, .775f)
        disarm()
        stopGlint()
        folding = true
        foldingFromBottom = fromBottom
        // The settled choice is cleared immediately. The separate folding flag keeps
        // the hero/rim visible while the 410ms visual return finishes.
        retained.value = false
        resistance = 1f
        returnHome()
    }

    // Keyboard and accessibility actions share the same endpoints as touch.
    fun toggle(): Boolean {
        when {
            pinned -> fold()
            canFill -> {
                anchor = .5f
                retained.value = true
                settling = scope.launch { move(1f, 520); playGlint() }
            }
            else -> return false
        }
        return true
    }

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        if (source != NestedScrollSource.UserInput || available.y <= 0 || height == 0) return Offset.Zero
        if (!allowPull || (keep && !subtle && retained.value)) return Offset.Zero
        settling?.cancel()
        returning = false
        dragging = true
        fraction = (fraction + available.y / dragDistance()).coerceAtMost(if (subtle) .095f else 1f)
        return Offset(0f, available.y)
    }

    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
        if (source != NestedScrollSource.UserInput || available.y >= 0 || fraction == 0f) return Offset.Zero
        if (!dragging) {
            if (!retained.value) returnHome()
            return Offset.Zero
        }
        val distance = dragDistance()
        val used = available.y.coerceAtLeast(-fraction * distance)
        fraction = (fraction + used / distance).coerceAtLeast(0f)
        return Offset(0f, used)
    }

    private fun dragDistance() = height * if (subtle) 1.25f else .31f

    private suspend fun move(target: Float, duration: Int) {
        animate(fraction, target, animationSpec = tween(duration, easing = waveEase)) { v, _ -> fraction = v }
    }

    private fun returnHome() {
        if (returning) return
        settling?.cancel()
        val keepSurface = folding && keep && !subtle && fraction > 0f
        if (!keepSurface) {
            retained.value = false
            folding = false
            foldingFromBottom = false
        }
        returning = true
        settling = scope.launch {
            move(0f, 410)
            if (keepSurface) {
                retained.value = false
                folding = false
                foldingFromBottom = false
                resistance = 0f
            }
            returning = false
        }
    }

    override suspend fun onPreFling(available: Velocity): Velocity {
        if (!dragging) return Velocity.Zero
        dragging = false
        retained.value = keep && !subtle && fraction >= FILL_THRESHOLD
        if (fraction <= 0f) return Velocity.Zero
        settling = scope.launch {
            if (subtle) { move(0f, 150); return@launch }
            if (fraction >= FILL_THRESHOLD) {
                move(1f, (100 + 360 * (1 - fraction)).toInt())
                if (keep) {
                    playGlint()
                    return@launch
                }
                delay(330)
            }
            move(0f, (220 + 410 * fraction).toInt())
        }
        return Velocity(0f, available.y)
    }

    // Only the settled choice survives navigation, interruptions and a lifecycle pause.
    fun reset() {
        disarm()
        stopGlint()
        settling?.cancel()
        dragging = false
        returning = false
        folding = false
        foldingFromBottom = false
        allowPull = true
        resistance = 0f
        fraction = if (keep && retained.value && !subtle) 1f else 0f
    }
}

@Composable
internal fun rememberHomePull(retained: MutableState<Boolean>): HomePull {
    val scope = rememberCoroutineScope()
    val keep = M5Prefs.keepPull
    val glinted = rememberSaveable { mutableStateOf(false) }
    val learned = rememberSaveable { mutableStateOf(false) }
    val pull = remember(keep, retained) { HomePull(scope, keep, retained, glinted, learned) }
    DisposableEffect(pull) { onDispose { pull.reset() } }
    return pull
}

private fun Offset.cancelPush(slop: Float, lateral: Float) =
    y < -slop || abs(x) > maxOf(lateral, abs(y) * 1.15f)

@Composable
internal fun Modifier.pullBackground(pull: HomePull, scroll: ScrollState, env: M6MotionEnv): Modifier {
    val c = LocalM5Colors.current
    val (a, b, end) = Triple(c.soft, c.hero, c.glow)
    val mode = env.activeMode()
    LaunchedEffect(pull, mode) {
        pull.subtle = mode != M5Motion.FULL
        pull.reset()
    }
    LaunchedEffect(pull, scroll.canScrollForward, scroll.canScrollBackward) {
        if (scroll.canScrollForward && pull.armed) pull.disarm()
        if (scroll.canScrollBackward) pull.showButton = false
    }
    val input = if (!env.animate) Modifier else Modifier.nestedScroll(pull).pointerInput(pull, mode) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            // A new pointer interrupts an in-flight fold, matching the prototype
            // interrupt handler and preventing a stale half-fold from lingering.
            val interrupted = pull.folding || (!pull.pinned && pull.fraction > 0f)
            if (interrupted) pull.cancelTransient()
            val x = down.position.x / size.width
            pull.allowPull = !scroll.canScrollBackward && down.type == PointerType.Touch && !down.isConsumed
            if (pull.fraction == 0f) pull.anchor = x.coerceIn(.225f, .775f)
            if (interrupted) {
                // The current pointer belongs to ordinary scrolling after the
                // transient animation has been canceled.
                pull.allowPull = false
                return@awaitEachGesture
            }
            if (!pull.pinned) {
                // An interrupted or multi-finger pull must never latch on a later fling.
                while (true) {
                    val change = awaitPointerEvent(PointerEventPass.Initial).changes.singleOrNull()
                    if (change == null || change.id != down.id || (!change.pressed && change.isConsumed && pull.fraction > 0f)) {
                        if (!pull.pinned) pull.reset()
                        pull.allowPull = false
                        break
                    }
                    if (!change.pressed) break
                }
                return@awaitEachGesture
            }
            // Keep the temporary cue alive through pointer-down. Its child click
            // consumes the gesture on release, while the timeout handles an idle
            // cue. Clearing it here would make the visible button disappear before
            // its click callback can run.
            // Count only a fresh drag that starts at the boundary. Never convert a fling
            // or the end of a regular scroll into a request to close the gradient.
            if (scroll.canScrollForward || down.type != PointerType.Touch) {
                if (pull.armed) pull.disarm()
                return@awaitEachGesture
            }
            val slop = 9.dp.toPx()
            val threshold = 64.dp.toPx()
            var second = false
            var released = false
            try {
                while (true) {
                    val change = awaitPointerEvent(PointerEventPass.Initial).changes.singleOrNull() ?: break
                    if (change.id != down.id || change.isConsumed || pull.hold || !pull.pinned || scroll.canScrollForward) break
                    val delta = down.position - change.position
                    if (!pull.bottomDrag) {
                        if (delta.getDistance() < slop) {
                            if (!change.pressed) break
                            continue
                        }
                        if (delta.y < abs(delta.x)) break
                        second = pull.armed
                        pull.startPush(atBottom = true, x)
                    }
                    if (delta.cancelPush(slop, 32.dp.toPx())) break
                    change.consume()
                    pull.push(delta.y, threshold, second)
                    if (!change.pressed) {
                        if (delta.y >= threshold) {
                            released = true
                            pull.bottomRelease(second)
                        }
                        break
                    }
                }
            } finally {
                if (!released && (pull.bottomDrag || pull.armed)) pull.disarm()
            }
        }
    }
    return this.then(input).onSizeChanged { pull.height = it.height }.drawBehind {
        val h = pull.hero.toFloat()
        if (h == 0f) return@drawBehind
        val f = if (env.animate) pull.fraction else 0f
        val w = size.width
        val y = h + (maxOf(h, size.height + 36.dp.toPx()) - h) * f
        val bow = sin(PI * f).toFloat() * size.height * .123f
        val edge = y - bow * .42f
        val peak = edge + bow
        val r = 34.dp.toPx() * (1 - f)
        val x = pull.anchor * w
        val front = Path().apply {
            lineTo(0f, edge - r)
            quadraticBezierTo(0f, edge, r, edge)
            cubicTo(r + (x-r)*.42f, edge, x*.68f, peak, x, peak)
            cubicTo(x + (w-x)*.32f, peak, w-r-(w-r-x)*.42f, edge, w-r, edge)
            quadraticBezierTo(w, edge, w, edge-r)
            lineTo(w, 0f)
            close()
        }
        translate(top = -scroll.value.toFloat() * (1-f)) {
            val extent = w*.45f + y*.893f
            val span = Offset(extent*.225f, extent*.4465f)
            val center = Offset(w/2, y/2)
            drawPath(front, Brush.linearGradient(0f to a,.40f to b,1f to end, start=center-span, end=center+span))
        }
    }
}

@Composable
internal fun Modifier.foldAmount(pull: HomePull, scroll: ScrollState, mode: M5Motion): Modifier {
    if (mode != M5Motion.FULL || scroll.canScrollBackward || !pull.keep) return this
    val action = if (pull.pinned) "收起首页渐变" else "铺满首页渐变"
    val amount = semantics(mergeDescendants = true) {
        customActions = listOf(CustomAccessibilityAction(action) { pull.toggle() })
    }.onKeyEvent { e ->
        if (e.key == Key.Enter || e.key == Key.Spacebar || e.key == Key.DirectionCenter) {
            if (e.type == KeyEventType.KeyUp) pull.toggle()
            true
        } else false
    }.focusable()
    if (!pull.pinned && !pull.folding) return amount
    return amount.amountLight(pull).pointerInput(pull) {
        awaitEachGesture {
            val down = awaitFirstDown()
            if (pull.folding) {
                pull.cancelTransient()
                return@awaitEachGesture
            }
            if (down.type != PointerType.Touch) return@awaitEachGesture
            // A new attempt on the amount row dismisses the one-shot cue. The
            // cue's own button is outside this pointer handler and remains
            // clickable until its release.
            if (pull.showButton) pull.showButton = false
            val slop = 9.dp.toPx()
            val longPress = withTimeoutOrNull(320L) {
                while (true) {
                    val c = awaitPointerEvent().changes.singleOrNull()
                        ?: return@withTimeoutOrNull false
                    if (c.id != down.id || !c.pressed || c.isConsumed ||
                        (c.position - down.position).getDistance() >= slop) {
                        return@withTimeoutOrNull false
                    }
                }
                false
            } ?: true
            if (!longPress || !pull.pinned || scroll.canScrollBackward || pull.bottomDrag) return@awaitEachGesture
            pull.startPush(atBottom = false, down.position.x / size.width)
            try {
                while (true) {
                    val c = awaitPointerEvent(PointerEventPass.Initial).changes.singleOrNull() ?: break
                    val delta = down.position - c.position
                    if (c.id != down.id || c.isConsumed || !pull.hold || delta.cancelPush(slop, 32.dp.toPx())) break
                    c.consume()
                    pull.push(delta.y, 46.dp.toPx())
                    if (!c.pressed) {
                        pull.releaseAmount(delta.getDistance() < slop)
                        break
                    }
                }
            } finally {
                if (pull.hold) pull.disarm()
            }
        }
    }
}
