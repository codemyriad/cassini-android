package io.codemyriad.cassini.search

import android.util.Log
import io.codemyriad.cassini.data.search.InferenceGuard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine

/**
 * Keeps the D119 passage index in step with the library in the background of the app process ([refresh] is
 * `PassageSearch.refresh`). Each change of [library] (a transcript, a merge or undo, Trash, a removal) or of [blocked]
 * (transcription, diarization or a model download in progress, serious heat) restarts one refresh once the library
 * has been quiet for [settleMs]. The app has no WorkManager (no work runs after the process ends), so this is the
 * indexing worker: the refresh runs on the IO dispatcher of `PassageSearch`, and [guard] stops inference before ASR
 * or diarization starts, under memory pressure or serious heat. A suspended refresh resumes when [blocked] clears.
 */
internal class PassageIndexing(
    private val refresh: suspend (InferenceGuard) -> Unit,
    private val library: Flow<*>,
    private val blocked: Flow<Boolean>,
    private val guard: InferenceGuard,
    private val settleMs: Long = SETTLE_MS,
) {
    @Suppress("TooGenericExceptionCaught") // a failed pass is logged; the next library change tries again
    suspend fun run() {
        combine(library, blocked) { _, isBlocked -> isBlocked }.collectLatest {
            delay(settleMs)
            try {
                refresh(guard)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w(TAG, "Passage index refresh failed; the next library change tries again", error)
            }
        }
    }

    private companion object {
        const val TAG = "PassageIndexing"
        const val SETTLE_MS = 2_000L
    }
}
