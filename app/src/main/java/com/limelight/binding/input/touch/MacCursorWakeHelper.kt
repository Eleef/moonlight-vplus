package com.limelight.binding.input.touch

import com.limelight.nvstream.NvConnection

/**
 * Tracks keyboard/IME input so touch interactions can immediately wake a macOS
 * host cursor hidden by NSCursor.setHiddenUntilMouseMoves during typing.
 */
internal object MacCursorWakeHelper {
    @Volatile
    private var cursorHiddenByTyping = false

    @Volatile
    private var lastWakeTimeMs = 0L

    fun notifyKeyboardInput() {
        cursorHiddenByTyping = true
    }

    fun wakeIfNeeded(conn: NvConnection, force: Boolean = false) {
        if (!cursorHiddenByTyping && !force) return
        val nowMs = System.nanoTime() / 1_000_000L
        if (nowMs - lastWakeTimeMs < MIN_WAKE_INTERVAL_MS) return
        cursorHiddenByTyping = false
        lastWakeTimeMs = nowMs
        // Zero-net-displacement relative nudge triggers macOS CGEventMouseMoved
        // to restore cursor visibility without shifting the pointer position.
        conn.sendMouseMove(WAKE_DELTA, 0)
        conn.sendMouseMove((-WAKE_DELTA).toShort(), 0)
    }

    private const val WAKE_DELTA: Short = 2
    private const val MIN_WAKE_INTERVAL_MS = 120L
}
