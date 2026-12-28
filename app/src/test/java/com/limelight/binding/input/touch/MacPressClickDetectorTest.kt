package com.limelight.binding.input.touch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MacPressClickDetectorTest {
    @Test
    fun fingertipLandingFlatteningDuringSettleWindowDoesNotTrigger() {
        val detector = MacPressClickDetector()
        detector.onDown(eventTimeMs = 100L, pressure = 1f, contactSize = 0.025f)

        // Finger settles onto screen within 60ms, contact size doubles.
        assertNull(detector.update(eventTimeMs = 120L, pressure = 1f, contactSize = 0.045f))
        assertNull(detector.update(eventTimeMs = 150L, pressure = 1f, contactSize = 0.055f))
        // After settle window, staying at settled size should not trigger.
        assertNull(detector.update(eventTimeMs = 200L, pressure = 1f, contactSize = 0.056f))
        assertNull(detector.update(eventTimeMs = 260L, pressure = 1f, contactSize = 0.058f))
    }

    @Test
    fun slidingWithGrowingContactSizeNeverTriggersClick() {
        val detector = MacPressClickDetector()
        detector.onDown(eventTimeMs = 100L, pressure = 1f, contactSize = 0.04f)
        detector.update(eventTimeMs = 160L, pressure = 1f, contactSize = 0.04f)

        var t = 180L
        var size = 0.045f
        repeat(10) {
            detector.onPointerMoved(eventTimeMs = t, pressure = 1f, contactSize = size)
            assertNull(detector.update(eventTimeMs = t, pressure = 1f, contactSize = size))
            t += 16L
            size += 0.01f
        }
    }

    @Test
    fun briefSpikeShorterThanHoldDebounceDoesNotTrigger() {
        val detector = MacPressClickDetector()
        detector.onDown(eventTimeMs = 100L, pressure = 1f, contactSize = 0.04f)
        assertNull(detector.update(eventTimeMs = 170L, pressure = 1f, contactSize = 0.04f))

        // Spike above threshold for 20ms then drop back.
        assertNull(detector.update(eventTimeMs = 200L, pressure = 1f, contactSize = 0.09f))
        assertNull(detector.update(eventTimeMs = 220L, pressure = 1f, contactSize = 0.09f))
        assertNull(detector.update(eventTimeMs = 230L, pressure = 1f, contactSize = 0.04f))
    }

    @Test
    fun deliberateStationaryFirmPressTriggersAndReleases() {
        val detector = MacPressClickDetector()
        detector.onDown(eventTimeMs = 100L, pressure = 1f, contactSize = 0.04f)
        assertNull(detector.update(eventTimeMs = 170L, pressure = 1f, contactSize = 0.04f))

        // Press firmly and hold >= 45ms.
        assertNull(detector.update(eventTimeMs = 200L, pressure = 1f, contactSize = 0.085f))
        assertEquals(true, detector.update(eventTimeMs = 250L, pressure = 1f, contactSize = 0.085f))

        // Relax finger below release threshold.
        assertEquals(false, detector.update(eventTimeMs = 310L, pressure = 1f, contactSize = 0.045f))
    }

    @Test
    fun slideThenPauseThenFirmPressStillWorks() {
        val detector = MacPressClickDetector()
        detector.onDown(eventTimeMs = 100L, pressure = 1f, contactSize = 0.04f)
        detector.onPointerMoved(eventTimeMs = 180L, pressure = 1f, contactSize = 0.05f)
        assertNull(detector.update(eventTimeMs = 180L, pressure = 1f, contactSize = 0.05f))

        // Within 120ms stationary guard after slide -> blocked.
        assertNull(detector.update(eventTimeMs = 250L, pressure = 1f, contactSize = 0.10f))

        // After pausing >= 120ms and pressing firmly for >= 45ms -> triggers.
        assertNull(detector.update(eventTimeMs = 310L, pressure = 1f, contactSize = 0.10f))
        assertEquals(true, detector.update(eventTimeMs = 360L, pressure = 1f, contactSize = 0.10f))
    }
}
