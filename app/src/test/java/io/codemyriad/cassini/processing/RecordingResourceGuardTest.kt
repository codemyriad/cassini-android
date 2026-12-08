package io.codemyriad.cassini.processing

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Deterministic offline tests for [RecordingResourceGuard] CPU/memory/thermal/battery backoff policy (D-1337). */
class RecordingResourceGuardTest {
    private val healthy = RecordingResourceSnapshot(
        thermalThrottled = false,
        powerSaveMode = false,
        lowMemory = false,
        isLowRamDevice = false,
        availableRamBytes = 2L * 1024L * 1024L * 1024L,
        lowMemoryThresholdBytes = 200L * 1024L * 1024L,
    )

    @Test fun healthyDeviceAllowsLivePreview() {
        assertFalse(RecordingResourceGuard.shouldBackOff(healthy))
    }

    @Test fun thermalThrottlingBacksOff() {
        assertTrue(RecordingResourceGuard.shouldBackOff(healthy.copy(thermalThrottled = true)))
    }

    @Test fun powerSaveModeBacksOff() {
        assertTrue(RecordingResourceGuard.shouldBackOff(healthy.copy(powerSaveMode = true)))
    }

    @Test fun lowMemoryAndLowRamDeviceBackOff() {
        assertTrue(RecordingResourceGuard.shouldBackOff(healthy.copy(lowMemory = true)))
        assertTrue(RecordingResourceGuard.shouldBackOff(healthy.copy(isLowRamDevice = true)))
    }

    @Test fun availableRamBelowFloorBacksOff() {
        val belowFloor = healthy.copy(
            availableRamBytes = RecordingResourceGuard.MIN_AVAILABLE_RAM_BYTES - 1L,
            lowMemoryThresholdBytes = 0L,
        )
        assertTrue(RecordingResourceGuard.shouldBackOff(belowFloor))

        val atFloor = healthy.copy(
            availableRamBytes = RecordingResourceGuard.MIN_AVAILABLE_RAM_BYTES,
            lowMemoryThresholdBytes = 0L,
        )
        assertFalse(RecordingResourceGuard.shouldBackOff(atFloor))
    }

    @Test fun availableRamBelowThresholdHeadroomBacksOff() {
        val threshold = 400L * 1024L * 1024L
        val required = threshold / 2L * 3L // 600 MiB
        assertTrue(
            RecordingResourceGuard.shouldBackOff(
                healthy.copy(availableRamBytes = required - 1L, lowMemoryThresholdBytes = threshold),
            ),
        )
        assertFalse(
            RecordingResourceGuard.shouldBackOff(
                healthy.copy(availableRamBytes = required, lowMemoryThresholdBytes = threshold),
            ),
        )
    }
}
