package io.codemyriad.cassini.search

import io.codemyriad.cassini.data.search.InferenceGuard
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The D119 background indexing loop on virtual time: settle, restart on change, resume after a block, survive errors. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class PassageIndexingTest {
    @Test fun refreshesOnceAfterTheLibrarySettlesAndAgainWhenABlockClears() = runTest {
        val library = MutableStateFlow(0)
        val blocked = MutableStateFlow(false)
        val guard = InferenceGuard { !blocked.value }
        val seen = ArrayList<Boolean>()
        val job = launch {
            PassageIndexing({ seen += it.mayInfer() }, library, blocked, guard, settleMs = 100).run()
        }
        runCurrent()
        // A burst of library changes inside the settle time gives one refresh.
        library.value = 1
        advanceTimeBy(50)
        library.value = 2
        advanceTimeBy(99)
        runCurrent()
        assertEquals(emptyList<Boolean>(), seen)
        advanceTimeBy(2)
        runCurrent()
        assertEquals(listOf(true), seen)

        blocked.value = true
        advanceTimeBy(101)
        runCurrent()
        blocked.value = false
        advanceTimeBy(101)
        runCurrent()
        assertEquals(listOf(true, false, true), seen)
        job.cancel()
    }

    @Test fun aFailedRefreshDoesNotStopIndexing() = runTest {
        val library = MutableStateFlow(0)
        var calls = 0
        val job = launch {
            PassageIndexing({
                calls++
                check(calls != 1) { "disk full" }
            }, library, MutableStateFlow(false), InferenceGuard.ALWAYS, settleMs = 10).run()
        }
        advanceTimeBy(11)
        runCurrent()
        library.value = 1
        advanceTimeBy(11)
        runCurrent()
        assertEquals(2, calls)
        job.cancel()
    }
}
