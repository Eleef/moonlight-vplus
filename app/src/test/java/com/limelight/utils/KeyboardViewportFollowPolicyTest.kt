package com.limelight.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyboardViewportFollowPolicyTest {

    @Test
    fun dockedAppKeyboardReportsOcclusionAndFloatedOrMiniReturnsZero() {
        val containerHeight = 1080f
        val maxGap = 60f

        // Full-size docked near bottom (bottomGap = 12px)
        val dockedOcclusion = KeyboardViewportFollowPolicy.computeAppKeyboardOcclusionPx(
            visible = true,
            isMini = false,
            containerHeightPx = containerHeight,
            contentTopY = 668f,
            contentBottomY = 1068f,
            maxDockedGapPx = maxGap,
        )
        assertEquals(412f, dockedOcclusion, 0.01f)

        // Dragged up (floating, bottomGap = 220px > 60px)
        val floatingOcclusion = KeyboardViewportFollowPolicy.computeAppKeyboardOcclusionPx(
            visible = true,
            isMini = false,
            containerHeightPx = containerHeight,
            contentTopY = 460f,
            contentBottomY = 860f,
            maxDockedGapPx = maxGap,
        )
        assertEquals(0f, floatingOcclusion, 0.01f)

        // Mini mode never triggers bottom-dock shift
        val miniOcclusion = KeyboardViewportFollowPolicy.computeAppKeyboardOcclusionPx(
            visible = true,
            isMini = true,
            containerHeightPx = containerHeight,
            contentTopY = 768f,
            contentBottomY = 1068f,
            maxDockedGapPx = maxGap,
        )
        assertEquals(0f, miniOcclusion, 0.01f)

        // Hidden keyboard returns zero
        val hiddenOcclusion = KeyboardViewportFollowPolicy.computeAppKeyboardOcclusionPx(
            visible = false,
            isMini = false,
            containerHeightPx = containerHeight,
            contentTopY = 668f,
            contentBottomY = 1068f,
            maxDockedGapPx = maxGap,
        )
        assertEquals(0f, hiddenOcclusion, 0.01f)
    }

    @Test
    fun cursorNearTopDoesNotShiftViewportWhenKeyboardOpens() {
        val state = KeyboardViewportFollowState()
        // Cursor at top 10% of 1000px screen
        state.onAbsolutePointerY(100f, 1000f)

        val offset = state.updateOffset(
            streamBaseTop = 0f,
            streamScaledHeight = 1000f,
            parentHeight = 1000f,
            occlusionPx = 400f,
            marginPx = 24f,
        )
        assertEquals(0f, offset, 0.01f)
    }

    @Test
    fun cursorBehindKeyboardShiftsViewportUpAndClampsAtStreamBottom() {
        val state = KeyboardViewportFollowState()
        // Cursor at y = 800 (occluded by 400px bottom keyboard; visibleBottom = 600, safeBottom = 576)
        state.onAbsolutePointerY(800f, 1000f)

        val offset1 = state.updateOffset(
            streamBaseTop = 0f,
            streamScaledHeight = 1000f,
            parentHeight = 1000f,
            occlusionPx = 400f,
            marginPx = 24f,
        )
        // Should shift up by 576 - 800 = -224
        assertEquals(-224f, offset1, 0.01f)

        // Moving cursor all the way to bottom (y = 990) clamps shift to -400 (stream bottom meets keyboard top)
        state.onAbsolutePointerY(990f, 1000f)
        val offset2 = state.updateOffset(
            streamBaseTop = 0f,
            streamScaledHeight = 1000f,
            parentHeight = 1000f,
            occlusionPx = 400f,
            marginPx = 24f,
        )
        assertEquals(-400f, offset2, 0.01f)
    }

    @Test
    fun movingCursorBackUpPullsViewportDownSmoothlyAndRestoresOnDismiss() {
        val state = KeyboardViewportFollowState()
        // Start shifted all the way up (-400)
        state.onAbsolutePointerY(990f, 1000f)
        assertEquals(
            -400f,
            state.updateOffset(0f, 1000f, 1000f, 400f, 24f),
            0.01f,
        )

        // Move cursor to y = 600 -> cursorScreenY = 600 - 400 = 200, comfortably inside [24, 576] -> stays at -400
        state.onAbsolutePointerY(600f, 1000f)
        assertEquals(
            -400f,
            state.updateOffset(0f, 1000f, 1000f, 400f, 24f),
            0.01f,
        )

        // Move cursor up to y = 300 -> cursorScreenY = 300 - 400 = -100 < safeTop(24) -> pulls down to 24 - 300 = -276
        state.onAbsolutePointerY(300f, 1000f)
        assertEquals(
            -276f,
            state.updateOffset(0f, 1000f, 1000f, 400f, 24f),
            0.01f,
        )

        // Move cursor to top edge y = 10 -> pulls all the way back to 0
        state.onAbsolutePointerY(10f, 1000f)
        assertEquals(
            0f,
            state.updateOffset(0f, 1000f, 1000f, 400f, 24f),
            0.01f,
        )

        // Relative delta pushes cursor down and shifts again
        state.onRelativePointerDeltaY(700f, 1000f)
        val shifted = state.updateOffset(0f, 1000f, 1000f, 400f, 24f)
        assertTrue(shifted < -100f)

        // Dismiss keyboard (occlusionPx = 0) resets offset cleanly to 0
        assertEquals(
            0f,
            state.updateOffset(0f, 1000f, 1000f, 0f, 24f),
            0.01f,
        )
        assertEquals(0f, state.currentOffsetY, 0.01f)
        assertFalse(KeyboardViewportFollowPolicy.isAppKeyboardDocked(false, false, 0f, 60f))
    }
}
