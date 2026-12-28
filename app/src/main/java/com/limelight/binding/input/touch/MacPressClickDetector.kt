package com.limelight.binding.input.touch

/**
 * Capacitive-screen firm-press detector tuned for Mac trackpad mode.
 *
 * Compared to DS5 touchpad pressure detection, phone trackpad usage involves frequent
 * finger landings and single-finger cursor slides where contact size naturally grows
 * 20–40% as the fingertip flattens. This detector enforces:
 * 1. An initial settle window after touch-down where the baseline adapts upward.
 * 2. A stationary guard so active cursor slides never trigger a press/click.
 * 3. Higher pressure/size deltas plus a continuous hold debounce to filter spikes.
 */
internal class MacPressClickDetector {
    private enum class Source { NONE, DEEP_PRESS, PRESSURE, CONTACT_SIZE }

    private var downTimeMs = -1L
    private var lastMoveTimeMs = -1L
    private var baselinePressure = -1f
    private var baselineSize = -1f
    private var candidateSinceMs = -1L
    private var candidateSource = Source.NONE
    private var activeSource = Source.NONE
    private var pressed = false

    fun onDown(eventTimeMs: Long, pressure: Float, contactSize: Float) {
        reset()
        downTimeMs = eventTimeMs
        lastMoveTimeMs = eventTimeMs
        if (isUsablePressure(pressure)) {
            baselinePressure = pressure
        }
        if (contactSize > 0f) {
            baselineSize = contactSize
        }
    }

    fun onPointerMoved(eventTimeMs: Long, pressure: Float, contactSize: Float) {
        if (pressed) return
        lastMoveTimeMs = eventTimeMs
        candidateSinceMs = -1L
        candidateSource = Source.NONE
        adaptBaselineDuringMotion(pressure, contactSize)
    }

    fun update(
        eventTimeMs: Long,
        pressure: Float,
        contactSize: Float,
        isDeepPress: Boolean = false
    ): Boolean? {
        if (downTimeMs < 0L) {
            onDown(eventTimeMs, pressure, contactSize)
            return null
        }

        if (!pressed) {
            // Allow the fingertip pad to settle on screen before arming firm-press.
            if (eventTimeMs - downTimeMs < SETTLE_WINDOW_MS) {
                adaptBaselineUpward(pressure, contactSize)
                candidateSinceMs = -1L
                candidateSource = Source.NONE
                return null
            }

            // Never trigger a firm press while the finger is sliding or just finished sliding.
            if (lastMoveTimeMs > downTimeMs && eventTimeMs - lastMoveTimeMs < STATIONARY_GUARD_MS) {
                adaptBaselineDuringMotion(pressure, contactSize)
                candidateSinceMs = -1L
                candidateSource = Source.NONE
                return null
            }

            // Initialize baselines if early frames reported 0 or flat 1.0 pressure.
            if (baselinePressure < 0f && isUsablePressure(pressure)) {
                baselinePressure = pressure
            }
            if (baselineSize < 0f && contactSize > 0f) {
                baselineSize = contactSize
            }

            val detectedSource = when {
                isDeepPress -> Source.DEEP_PRESS
                isPressureTriggered(pressure) -> Source.PRESSURE
                isSizeTriggered(contactSize) -> Source.CONTACT_SIZE
                else -> Source.NONE
            }

            if (detectedSource == Source.NONE) {
                candidateSinceMs = -1L
                candidateSource = Source.NONE
                // Slowly track downward baseline drift when resting lightly.
                if (isUsablePressure(pressure) && baselinePressure > 0f && pressure < baselinePressure) {
                    baselinePressure = pressure
                }
                if (contactSize > 0f && baselineSize > 0f && contactSize < baselineSize) {
                    baselineSize = contactSize
                }
                return null
            }

            if (candidateSinceMs < 0L || candidateSource != detectedSource) {
                candidateSinceMs = eventTimeMs
                candidateSource = detectedSource
                return null
            }

            if (eventTimeMs - candidateSinceMs >= HOLD_MS) {
                pressed = true
                activeSource = detectedSource
                candidateSinceMs = -1L
                candidateSource = Source.NONE
                return true
            }
            return null
        }

        val released = when (activeSource) {
            Source.DEEP_PRESS -> !isDeepPress
            Source.PRESSURE ->
                isUsablePressure(pressure) &&
                    baselinePressure > 0f &&
                    pressure <= baselinePressure + PRESSURE_RELEASE_DELTA
            Source.CONTACT_SIZE ->
                contactSize > 0f &&
                    baselineSize > 0f &&
                    contactSize <= maxOf(baselineSize + SIZE_RELEASE_DELTA, baselineSize * SIZE_RELEASE_RATIO)
            Source.NONE -> true
        }
        if (released) {
            pressed = false
            activeSource = Source.NONE
            return false
        }
        return null
    }

    fun reset() {
        downTimeMs = -1L
        lastMoveTimeMs = -1L
        baselinePressure = -1f
        baselineSize = -1f
        candidateSinceMs = -1L
        candidateSource = Source.NONE
        activeSource = Source.NONE
        pressed = false
    }

    private fun isUsablePressure(pressure: Float): Boolean =
        pressure > 0f && pressure != 1f

    private fun adaptBaselineUpward(pressure: Float, contactSize: Float) {
        if (isUsablePressure(pressure)) {
            baselinePressure = if (baselinePressure < 0f) pressure else maxOf(baselinePressure, pressure)
        }
        if (contactSize > 0f) {
            baselineSize = if (baselineSize < 0f) contactSize else maxOf(baselineSize, contactSize)
        }
    }

    private fun adaptBaselineDuringMotion(pressure: Float, contactSize: Float) {
        if (isUsablePressure(pressure)) {
            baselinePressure = if (baselinePressure < 0f) pressure else baselinePressure * 0.6f + pressure * 0.4f
        }
        if (contactSize > 0f) {
            baselineSize = if (baselineSize < 0f) contactSize else baselineSize * 0.6f + contactSize * 0.4f
        }
    }

    private fun isPressureTriggered(pressure: Float): Boolean {
        if (!isUsablePressure(pressure) || baselinePressure <= 0f) return false
        return pressure >= MIN_ABSOLUTE_PRESSURE &&
            pressure >= maxOf(baselinePressure + PRESSURE_DELTA, baselinePressure * PRESSURE_RATIO)
    }

    private fun isSizeTriggered(contactSize: Float): Boolean {
        if (contactSize <= 0f || baselineSize <= 0f) return false
        return contactSize >= maxOf(baselineSize + SIZE_DELTA, baselineSize * SIZE_PRESS_RATIO)
    }

    companion object {
        internal const val SETTLE_WINDOW_MS = 60L
        internal const val STATIONARY_GUARD_MS = 120L
        internal const val HOLD_MS = 45L
        private const val MIN_ABSOLUTE_PRESSURE = 0.45f
        private const val PRESSURE_DELTA = 0.22f
        private const val PRESSURE_RATIO = 1.45f
        private const val PRESSURE_RELEASE_DELTA = 0.10f
        private const val SIZE_DELTA = 0.035f
        private const val SIZE_PRESS_RATIO = 1.55f
        private const val SIZE_RELEASE_DELTA = 0.015f
        private const val SIZE_RELEASE_RATIO = 1.25f
    }
}
