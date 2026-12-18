package com.limelight.binding.input.touch

import android.view.MotionEvent
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Multi-finger trackpad gesture recognizer for macOS-style three-finger swipes.
 *
 * Uses centroid displacement, dp-normalized thresholds, an axial angle cone (±33.7°),
 * and per-finger direction coherence (libinput-style) to avoid false triggers from
 * staggered finger touchdowns, palm brushes, or pinch/spread motions.
 *
 * Once three contacts are claimed, this detector owns the full gesture sequence until
 * every finger lifts (or the stream cancels), preventing stray clicks or scrolls.
 */
internal class MacThreeFingerGestureDetector(
    density: Float,
    private val cancelHostTouches: () -> Unit,
    private val onSwipe: (Direction) -> Unit,
    private val onTap: () -> Unit
) {
    enum class Direction {
        UP,
        DOWN,
        LEFT,
        RIGHT
    }

    private val swipeThresholdPx = SWIPE_THRESHOLD_DP * density
    private val perFingerMinPx = swipeThresholdPx * PER_FINGER_MIN_RATIO
    private val oppositeVetoPx = swipeThresholdPx * OPPOSITE_VETO_RATIO
    private val tapSlopPx = TAP_SLOP_DP * density

    private var active = false
    private var triggered = false
    private var downTime = 0L
    private var startCentroidX = 0f
    private var startCentroidY = 0f
    private var maxCentroidDist = 0f
    private val trackedPointerIds = IntArray(3)
    private val startX = FloatArray(3)
    private val startY = FloatArray(3)
    private var baselineCaptured = false

    fun isActive(): Boolean = active

    fun cancel() {
        active = false
        triggered = false
        baselineCaptured = false
        maxCentroidDist = 0f
    }

    /**
     * Attempts to claim a gesture when 3 fingers touch down.
     * Returns true if this detector now owns the event.
     */
    fun tryStart(event: MotionEvent): Boolean {
        if (active) return handleOwnedEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_POINTER_DOWN && event.pointerCount == 3) {
            active = true
            triggered = false
            downTime = event.eventTime
            maxCentroidDist = 0f
            captureBaseline(event)
            cancelHostTouches()
            return true
        }
        return false
    }

    /**
     * Handles subsequent events while this detector owns the gesture.
     * Returns true if the event was consumed.
     */
    fun handleOwnedEvent(event: MotionEvent): Boolean {
        if (!active) return false

        when (event.actionMasked) {
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.pointerCount == 3 && !baselineCaptured) {
                    captureBaseline(event)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (!triggered && baselineCaptured && event.pointerCount == 3) {
                    evaluateMove(event)
                }
            }
            MotionEvent.ACTION_UP -> {
                val isCanceled =
                    android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU &&
                        (event.flags and MotionEvent.FLAG_CANCELED) != 0
                if (!triggered && !isCanceled &&
                    maxCentroidDist <= tapSlopPx &&
                    event.eventTime - downTime in 0L..TAP_MAX_DURATION_MS
                ) {
                    onTap()
                }
                cancel()
            }
            MotionEvent.ACTION_CANCEL -> {
                cancel()
            }
        }
        return true
    }

    private fun captureBaseline(event: MotionEvent) {
        if (event.pointerCount < 3) return
        var sumX = 0f
        var sumY = 0f
        for (i in 0 until 3) {
            trackedPointerIds[i] = event.getPointerId(i)
            val x = event.getX(i)
            val y = event.getY(i)
            startX[i] = x
            startY[i] = y
            sumX += x
            sumY += y
        }
        startCentroidX = sumX / 3f
        startCentroidY = sumY / 3f
        baselineCaptured = true
    }

    private fun evaluateMove(event: MotionEvent) {
        var sumX = 0f
        var sumY = 0f
        val dxPerFinger = FloatArray(3)
        val dyPerFinger = FloatArray(3)

        for (i in 0 until 3) {
            val idx = event.findPointerIndex(trackedPointerIds[i])
            if (idx < 0) return
            val x = event.getX(idx)
            val y = event.getY(idx)
            sumX += x
            sumY += y
            dxPerFinger[i] = x - startX[i]
            dyPerFinger[i] = y - startY[i]
        }

        val cx = sumX / 3f
        val cy = sumY / 3f
        val dx = cx - startCentroidX
        val dy = cy - startCentroidY
        val dist = hypot(dx, dy)
        if (dist > maxCentroidDist) {
            maxCentroidDist = dist
        }
        if (dist < swipeThresholdPx) return

        val absDx = abs(dx)
        val absDy = abs(dy)
        val direction = when {
            absDx >= absDy * AXIS_CONE_RATIO -> if (dx > 0f) Direction.RIGHT else Direction.LEFT
            absDy >= absDx * AXIS_CONE_RATIO -> if (dy > 0f) Direction.DOWN else Direction.UP
            else -> return // Diagonal / ambiguous angle
        }

        // Verify per-finger direction coherence (at least 2/3 aligned, 0 opposing)
        var alignedCount = 0
        for (i in 0 until 3) {
            val projected = when (direction) {
                Direction.RIGHT -> dxPerFinger[i]
                Direction.LEFT -> -dxPerFinger[i]
                Direction.DOWN -> dyPerFinger[i]
                Direction.UP -> -dyPerFinger[i]
            }
            if (projected < -oppositeVetoPx) return
            if (projected >= perFingerMinPx) alignedCount++
        }
        if (alignedCount < 2) return

        triggered = true
        onSwipe(direction)
    }

    companion object {
        private const val SWIPE_THRESHOLD_DP = 42f
        private const val TAP_SLOP_DP = 16f
        private const val TAP_MAX_DURATION_MS = 280L
        private const val AXIS_CONE_RATIO = 1.5f
        private const val PER_FINGER_MIN_RATIO = 0.55f
        private const val OPPOSITE_VETO_RATIO = 0.35f
    }
}
