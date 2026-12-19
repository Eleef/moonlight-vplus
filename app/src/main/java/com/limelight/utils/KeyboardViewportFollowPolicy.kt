package com.limelight.utils

/**
 * Pure policy and viewport math for shifting the stream upward when either the
 * system soft keyboard (IME) or the app's built-in virtual keyboard is docked
 * at the bottom, and keeping the active mouse cursor inside the unobstructed
 * top viewport as it moves.
 */
object KeyboardViewportFollowPolicy {

    fun isAppKeyboardDocked(
        visible: Boolean,
        isMini: Boolean,
        bottomGapPx: Float,
        maxDockedGapPx: Float,
    ): Boolean {
        if (!visible || isMini) return false
        return bottomGapPx <= maxDockedGapPx
    }

    fun computeAppKeyboardOcclusionPx(
        visible: Boolean,
        isMini: Boolean,
        containerHeightPx: Float,
        contentTopY: Float,
        contentBottomY: Float,
        maxDockedGapPx: Float,
    ): Float {
        if (!visible || isMini || containerHeightPx <= 0f) return 0f
        val bottomGap = (containerHeightPx - contentBottomY).coerceAtLeast(0f)
        if (!isAppKeyboardDocked(visible, isMini, bottomGap, maxDockedGapPx)) return 0f
        return (containerHeightPx - contentTopY).coerceIn(0f, containerHeightPx)
    }

    fun computeEdgeFollowOffsetY(
        streamBaseTop: Float,
        streamScaledHeight: Float,
        parentHeight: Float,
        occlusionPx: Float,
        cursorNormalizedY: Float,
        currentOffsetY: Float,
        marginPx: Float,
    ): Float {
        if (occlusionPx <= 0f || streamScaledHeight <= 0f || parentHeight <= 0f) return 0f
        val visibleBottom = (parentHeight - occlusionPx).coerceIn(0f, parentHeight)
        val streamBaseBottom = streamBaseTop + streamScaledHeight
        val minOffsetY = minOf(0f, visibleBottom - streamBaseBottom)
        if (minOffsetY >= 0f) return 0f

        val clampedCurrent = currentOffsetY.coerceIn(minOffsetY, 0f)
        val effectiveMargin = marginPx.coerceIn(0f, visibleBottom * 0.25f)
        val safeTop = effectiveMargin
        val safeBottom = (visibleBottom - effectiveMargin).coerceAtLeast(safeTop)

        val normY = cursorNormalizedY.coerceIn(0f, 1f)
        val cursorBaseY = streamBaseTop + normY * streamScaledHeight
        val cursorScreenY = cursorBaseY + clampedCurrent

        val target = when {
            cursorScreenY > safeBottom -> safeBottom - cursorBaseY
            cursorScreenY < safeTop -> safeTop - cursorBaseY
            else -> clampedCurrent
        }
        return target.coerceIn(minOffsetY, 0f)
    }
}

class KeyboardViewportFollowState {
    var cursorNormalizedY: Float? = null
        private set
    var currentOffsetY: Float = 0f
        private set

    fun onAbsolutePointerY(yInStream: Float, streamHeight: Float) {
        if (streamHeight <= 0f) return
        cursorNormalizedY = (yInStream / streamHeight).coerceIn(0f, 1f)
    }

    fun onRelativePointerDeltaY(deltaY: Float, streamHeight: Float) {
        if (streamHeight <= 0f || deltaY == 0f) return
        val base = cursorNormalizedY ?: 0.5f
        cursorNormalizedY = (base + deltaY / streamHeight).coerceIn(0f, 1f)
    }

    fun updateOffset(
        streamBaseTop: Float,
        streamScaledHeight: Float,
        parentHeight: Float,
        occlusionPx: Float,
        marginPx: Float,
    ): Float {
        val next = KeyboardViewportFollowPolicy.computeEdgeFollowOffsetY(
            streamBaseTop = streamBaseTop,
            streamScaledHeight = streamScaledHeight,
            parentHeight = parentHeight,
            occlusionPx = occlusionPx,
            cursorNormalizedY = cursorNormalizedY ?: 0.5f,
            currentOffsetY = currentOffsetY,
            marginPx = marginPx,
        )
        currentOffsetY = next
        return next
    }

    fun resetOffset() {
        currentOffsetY = 0f
    }

    fun resetAll() {
        cursorNormalizedY = null
        currentOffsetY = 0f
    }
}
