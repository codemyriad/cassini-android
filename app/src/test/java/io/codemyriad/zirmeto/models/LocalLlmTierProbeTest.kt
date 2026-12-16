package io.codemyriad.zirmeto.models

import android.app.ActivityManager
import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import io.codemyriad.zirmeto.core.llm.TierSelection
import io.codemyriad.zirmeto.data.AppPaths
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowStatFs
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

/** D-1461: the phone probe reads MemoryInfo and StatFs on the IO dispatcher and applies the phone tier policy. */
@RunWith(RobolectricTestRunner::class)
class LocalLlmTierProbeTest {
    @get:Rule val folder = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()

    private fun device(totalGib: Double, availGib: Double, freeDiskGib: Double): AppPaths {
        memory(totalGib, availGib)
        val paths = AppPaths(folder.newFolder(), folder.newFolder())
        freeDisk(paths.modelRoot, freeDiskGib)
        return paths
    }

    private fun memory(totalGib: Double, availGib: Double) {
        val memory = ActivityManager.MemoryInfo().apply {
            totalMem = (totalGib * GIB).toLong()
            availMem = (availGib * GIB).toLong()
        }
        shadowOf(context.getSystemService(ActivityManager::class.java)).setMemoryInfo(memory)
    }

    /** ShadowStatFs counts 4 KiB blocks as Int: 40 GiB is about 10.5 million blocks. */
    private fun freeDisk(directory: File, freeDiskGib: Double) {
        val blocks = (freeDiskGib * GIB / STATFS_BLOCK).toInt()
        ShadowStatFs.registerStats(directory, blocks * 2, blocks, blocks)
    }

    /** Counts dispatches so the test proves the probe ran on the given dispatcher, not inline on the caller. */
    private class CountingDispatcher : CoroutineDispatcher() {
        val dispatches = AtomicInteger()
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            dispatches.incrementAndGet()
            block.run()
        }
        override fun isDispatchNeeded(context: CoroutineContext) = true
    }

    @Test fun eightGigabytePhoneGetsTierOneOffTheCallerThread() = runTest {
        val io = CountingDispatcher()
        val probe = LocalLlmTierProbe(context, device(totalGib = 7.4, availGib = 4.2, freeDiskGib = 40.0), io)
        val memory = probe.probe()
        assertEquals(7.4, memory.totalRamGib, 0.01)
        assertEquals(4.2, checkNotNull(memory.availRamGib), 0.01)
        assertEquals(40.0, memory.freeDiskGib, 0.01)
        val selection = probe.select() as TierSelection.Local
        assertEquals("low-ram", selection.tier.id)
        assertEquals("q8_0", selection.kvCache)
        assertTrue(io.dispatches.get() >= 2)
    }

    @Test fun twelveGigabytePhoneMayUseTierTwo() = runTest {
        val probe =
            LocalLlmTierProbe(context, device(totalGib = 11.2, availGib = 8.0, freeDiskGib = 40.0), Dispatchers.IO)
        assertEquals("balanced", (probe.select() as TierSelection.Local).tier.id)
    }

    @Test fun shortOfStorageOrMemoryDisablesTheLocalModel() = runTest {
        val noDisk =
            LocalLlmTierProbe(context, device(totalGib = 11.2, availGib = 8.0, freeDiskGib = 2.0), Dispatchers.IO)
        assertEquals(TierSelection.Unavailable(TierSelection.Reason.TOO_CONSTRAINED), noDisk.select())
        val busy =
            LocalLlmTierProbe(context, device(totalGib = 7.4, availGib = 2.0, freeDiskGib = 40.0), Dispatchers.IO)
        assertEquals(TierSelection.Unavailable(TierSelection.Reason.TOO_CONSTRAINED), busy.select())
    }

    /** D-1473: a 12 GB phone short of storage for Tier 2 weights keeps a local model at Tier 1. */
    @Test fun twelveGigabytePhoneShortOfStorageDowngradesToTierOne() = runTest {
        val probe =
            LocalLlmTierProbe(context, device(totalGib = 11.2, availGib = 9.0, freeDiskGib = 5.0), Dispatchers.IO)
        assertEquals(5.0, probe.probe().freeDiskGib, 0.01)
        val selection = probe.select() as TierSelection.Local
        assertEquals("low-ram", selection.tier.id)
        assertEquals("gemma-4-e2b-it-iq4_xs-q8_0", selection.modelId)
    }

    /** Before the first download the model directory does not exist: free space comes from its nearest parent. */
    @Test fun missingModelDirectoryReadsFreeSpaceFromItsNearestParent() = runTest {
        memory(totalGib = 11.2, availGib = 9.0)
        val root = folder.newFolder()
        val paths = AppPaths(root, folder.newFolder(), modelRoot = File(root, "models/llm"))
        assertFalse(paths.modelRoot.exists())
        freeDisk(root, 4.0)
        val probe = LocalLlmTierProbe(context, paths, Dispatchers.IO)
        assertEquals(4.0, probe.probe().freeDiskGib, 0.01)
        assertEquals("low-ram", (probe.select() as TierSelection.Local).tier.id)
        assertFalse("probing never creates the directory", paths.modelRoot.exists())
    }

    @Test fun refusedMemoryInspectionNeverRecommendsATier() = runTest {
        val paths = device(totalGib = 11.2, availGib = 8.0, freeDiskGib = 40.0)
        val refusing = object : ContextWrapper(context) {
            override fun getSystemService(
                name: String
            ): Any = throw SecurityException("Lab capability inspection refused")
        }
        val probe = LocalLlmTierProbe(refusing, paths, Dispatchers.IO)
        assertEquals(TierSelection.Unavailable(TierSelection.Reason.UNKNOWN_MEMORY), probe.select())
    }

    private companion object {
        const val GIB = 1024.0 * 1024.0 * 1024.0
        const val STATFS_BLOCK = 4096
    }
}
