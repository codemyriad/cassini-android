package io.codemyriad.cassini.processing

import android.app.ActivityManager
import android.content.Context
import android.os.PowerManager

/**
 * Point-in-time resource snapshot evaluated before starting or continuing recording-time live transcription
 * (D-1337). Kept as pure data so backoff policy can be verified deterministically without Android services.
 */
data class RecordingResourceSnapshot(
    val thermalThrottled: Boolean = false,
    val powerSaveMode: Boolean = false,
    val lowMemory: Boolean = false,
    val isLowRamDevice: Boolean = false,
    val availableRamBytes: Long = Long.MAX_VALUE,
    val lowMemoryThresholdBytes: Long = 0L,
)

/**
 * CPU / memory / thermal / battery-saver backoff guard for recording-time live transcription (D-1337).
 *
 * Backs off cleanly (never dropping audio or failing capture) when:
 * - device thermal status is at or above `PowerManager.THERMAL_STATUS_SEVERE`,
 * - Android Battery Saver (`PowerManager.isPowerSaveMode`) is active,
 * - the OS flags low memory or the device is a low-RAM device, or
 * - available RAM headroom falls below [MIN_AVAILABLE_RAM_BYTES] or below
 *   `lowMemoryThresholdBytes * HEADROOM_NUMERATOR / HEADROOM_DENOMINATOR`.
 */
object RecordingResourceGuard {
    /** Minimum free RAM headroom required to keep live preview running (256 MiB). */
    const val MIN_AVAILABLE_RAM_BYTES: Long = 256L * 1024L * 1024L

    /** Back off at 1.5x the OS low-memory threshold before Android begins killing background work. */
    private const val HEADROOM_NUMERATOR = 3L
    private const val HEADROOM_DENOMINATOR = 2L

    /** True when live preview should back off to protect capture durability, thermals, and battery. */
    fun shouldBackOff(snapshot: RecordingResourceSnapshot): Boolean {
        val thresholdHeadroom = if (snapshot.lowMemoryThresholdBytes > 0L) {
            snapshot.lowMemoryThresholdBytes / HEADROOM_DENOMINATOR * HEADROOM_NUMERATOR
        } else {
            0L
        }
        val requiredRam = maxOf(MIN_AVAILABLE_RAM_BYTES, thresholdHeadroom)
        return snapshot.thermalThrottled ||
            snapshot.powerSaveMode ||
            snapshot.lowMemory ||
            snapshot.isLowRamDevice ||
            snapshot.availableRamBytes < requiredRam
    }

    /** Samples Android's `ActivityManager` and `PowerManager` and evaluates [shouldBackOff]. */
    fun isConstrained(context: Context, thermalThrottled: Boolean): Boolean {
        val app = context.applicationContext
        val activity = app.getSystemService(ActivityManager::class.java)
        val memInfo = activity?.let { ActivityManager.MemoryInfo().also(it::getMemoryInfo) }
        val power = app.getSystemService(PowerManager::class.java)
        val snapshot = RecordingResourceSnapshot(
            thermalThrottled = thermalThrottled,
            powerSaveMode = power?.isPowerSaveMode == true,
            lowMemory = memInfo?.lowMemory == true,
            isLowRamDevice = activity?.isLowRamDevice == true,
            availableRamBytes = memInfo?.availMem ?: Long.MAX_VALUE,
            lowMemoryThresholdBytes = memInfo?.threshold ?: 0L,
        )
        return shouldBackOff(snapshot)
    }
}
