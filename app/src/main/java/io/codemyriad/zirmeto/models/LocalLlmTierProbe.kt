package io.codemyriad.zirmeto.models

import android.app.ActivityManager
import android.content.Context
import android.os.StatFs
import android.util.Log
import io.codemyriad.zirmeto.core.llm.LocalLlmTiers
import io.codemyriad.zirmeto.core.llm.PhoneTierPolicy
import io.codemyriad.zirmeto.core.llm.TierSelection
import io.codemyriad.zirmeto.data.AppPaths
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.File

/** What the phone reported: `MemoryInfo.totalMem` and `availMem`, and free space where model weights go. */
data class PhoneMemory(val totalRamGib: Double, val availRamGib: Double?, val freeDiskGib: Double)

/**
 * D-1461: picks the local LLM tier for this phone from the bundled zirmeto-ux catalog (`contract/local-llm-tiers.json`).
 * Probes `ActivityManager.MemoryInfo` and `StatFs` of the model directory on [io], never on the main thread, and
 * applies [PhoneTierPolicy]: Tier 1 by default, Tier 2 only on 12 GB devices, downgraded or disabled when free memory
 * or storage is short. Probe again before each summary: free memory changes with every app the user opens.
 */
class LocalLlmTierProbe(
    private val context: Context,
    private val paths: AppPaths,
    private val io: CoroutineDispatcher,
    private val catalog: () -> LocalLlmTiers = LocalLlmTiers::bundled,
) {
    private val tiers by lazy { catalog() }

    suspend fun probe(): PhoneMemory = withContext(io) {
        val memory = try {
            context.getSystemService(ActivityManager::class.java)?.let { manager ->
                ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (@Suppress("TooGenericExceptionCaught") error: Exception) {
            // An unknown capability must never become a recommendation: no RAM figure means no local tier.
            Log.w(TAG, "Cannot read device memory for the local LLM tier", error)
            null
        }
        PhoneMemory(
            totalRamGib = (memory?.totalMem ?: 0L).toGib(),
            availRamGib = memory?.availMem?.toGib(),
            freeDiskGib = freeBytes(paths.modelRoot).toGib(),
        )
    }

    /** The tier for the phone right now, or [TierSelection.Unavailable] (transcript-only or cloud summaries). */
    suspend fun select(): TierSelection {
        val memory = probe()
        return withContext(
            io
        ) { PhoneTierPolicy.select(tiers, memory.totalRamGib, memory.availRamGib, memory.freeDiskGib) }
    }

    private fun freeBytes(directory: File): Long {
        val existing = generateSequence(directory.absoluteFile) { it.parentFile }.firstOrNull { it.exists() } ?: return 0L
        return try {
            StatFs(existing.path).availableBytes
        } catch (error: IllegalArgumentException) {
            Log.w(TAG, "Cannot read free space for local LLM weights", error)
            0L
        }
    }

    private fun Long.toGib(): Double = this / BYTES_PER_GIB

    private companion object {
        const val TAG = "LocalLlmTier"
        const val BYTES_PER_GIB = 1024.0 * 1024.0 * 1024.0
    }
}
