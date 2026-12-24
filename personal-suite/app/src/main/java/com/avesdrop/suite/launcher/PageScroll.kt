package com.avesdrop.suite.launcher

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.FlingBehavior
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs

private const val SNAP_FLING_VELOCITY = 800f // px/s

/**
 * The home screen's two vertical states: 0 = home (big clock, dock), 1 = snapped (clock in a top bar, widgets below).
 * [progress] follows the finger while dragging, and settles on 0 or 1 on release.
 */
class HomeSnapController(private val scope: CoroutineScope) {

    var progress by mutableFloatStateOf(0f)
        private set

    private var job: Job? = null

    /** Moves by [delta] (a fraction of the snap distance) and returns how much of it was used. */
    fun dragBy(delta: Float): Float {
        job?.cancel()
        val old = progress
        progress = (old + delta).coerceIn(0f, 1f)
        return progress - old
    }

    fun release(velocityY: Float) {
        settle(
            when {
                velocityY < -SNAP_FLING_VELOCITY -> 1
                velocityY > SNAP_FLING_VELOCITY -> 0
                else -> if (progress >= 0.5f) 1 else 0
            }
        )
    }

    /** Animates to 0 (home) or 1 (snapped). */
    fun settle(target: Int) {
        val to = target.coerceIn(0, 1).toFloat()
        job?.cancel()
        job = scope.launch {
            animate(progress, to, animationSpec = tween(220)) { value, _ -> progress = value }
        }
    }
}

/**
 * Vertical gestures on the home screen, even when the touch starts on an Android widget (a View).
 * Watches in the Initial pass, so taps still reach widgets; once a vertical drag is recognised it consumes the
 * gesture, which cancels the widget's touch.
 *
 * - Home: dragging up follows the finger into the snapped state; it settles on release (fling speed counts).
 * - Snapped: dragging scrolls the widgets in [scroll]; dragging down past their top brings the home state back.
 * Pair the content with `verticalScroll(scroll, enabled = false)`.
 */
fun Modifier.homeScroll(
    snap: HomeSnapController,
    scroll: ScrollState,
    fling: FlingBehavior,
    scope: CoroutineScope,
): Modifier = pointerInput(snap, scroll) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        val tracker = VelocityTracker()
        tracker.addPointerInputChange(down)
        val slop = viewConfiguration.touchSlop
        val distance = size.height * 0.35f // finger travel for a full snap
        var totalX = 0f
        var totalY = 0f
        var dragging = false

        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val change = event.changes.firstOrNull { it.id == down.id } ?: break
            if (!change.pressed) break
            tracker.addPointerInputChange(change)
            val delta = change.positionChange()

            if (!dragging) {
                totalX += delta.x
                totalY += delta.y
                if (abs(totalY) > slop && abs(totalY) > abs(totalX)) {
                    dragging = true
                } else if (abs(totalX) > slop) {
                    break // horizontal gesture: not ours
                }
            }
            if (dragging) {
                change.consume()
                var amount = -delta.y // positive = finger moving up
                if (amount > 0f && snap.progress < 1f) amount -= snap.dragBy(amount / distance) * distance
                if (amount != 0f && snap.progress >= 1f) amount -= scroll.dispatchRawDelta(amount)
                if (amount < 0f && snap.progress > 0f && scroll.value == 0) snap.dragBy(amount / distance)
            }
        }

        if (dragging) {
            val velocity = tracker.calculateVelocity().y
            if (snap.progress > 0f && snap.progress < 1f) {
                snap.release(velocity)
            } else if (snap.progress >= 1f) {
                scope.launch { scroll.scroll { with(fling) { performFling(-velocity) } } }
            }
        }
    }
}
