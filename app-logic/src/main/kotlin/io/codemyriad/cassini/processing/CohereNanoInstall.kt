package io.codemyriad.cassini.processing

import io.codemyriad.cassini.core.Failure
import io.codemyriad.cassini.core.UserFacingException
import io.codemyriad.cassini.core.models.ArtifactFetcher
import io.codemyriad.cassini.core.models.ModelCatalog
import io.codemyriad.cassini.core.models.ModelDescriptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.IOException

/** Cohere Transcribe 2 Nano's row in Settings (D-1341). */
sealed interface CohereNanoStatus {
    /** Not read yet. */
    data object Checking : CohereNanoStatus

    /** The phone cannot run it: no arm64 transcribe.cpp runtime in this build. Nothing is offered. */
    data object Unavailable : CohereNanoStatus

    data object NotDownloaded : CohereNanoStatus

    data class Downloading(val percent: Int) : CohereNanoStatus

    data class Verifying(val percent: Int) : CohereNanoStatus

    data object Ready : CohereNanoStatus

    /** The last install failed with [failure]; the row offers Download again. */
    data class Failed(val failure: Failure) : CohereNanoStatus
}

/** The files and runtime [CohereNanoInstall] works with; `:app` implements it over `ModelRepository`. Blocking, IO. */
interface CohereNanoStore {
    /** Whether the arm64 transcribe.cpp library loads in this process. */
    val runtimeAvailable: Boolean

    fun ready(model: ModelDescriptor): Boolean

    /** Free bytes where the models are installed. */
    fun usableBytes(): Long

    /** Installs [model] verified (its compressed and decoded SHA-256), as `ModelRepository.installModelBlocking`. */
    fun installBlocking(model: ModelDescriptor, progress: (Long, Boolean) -> Unit)

    /** One install run as one download session (one manifest read). */
    fun <T> session(block: () -> T): T = block()
}

/**
 * The explicit download of Cohere Transcribe 2 Nano from Settings (D-1341). It is optional and separate from the
 * consented download (`ModelPart`): pressing Download on its row is the consent, and nothing else ever fetches it.
 * The Silero VAD v6.3 detector comes with it, best effort, so its jobs cut by speech as Parakeet's do. Each file is
 * verified twice by the fetcher (the compressed download, then the decoded file) before its marker is written, so a
 * cancelled or failed install leaves no half-installed model (bug class 16).
 */
class CohereNanoInstall(
    private val store: CohereNanoStore,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val warn: (String, Throwable?) -> Unit = { _, _ -> },
) {
    private val state = MutableStateFlow<CohereNanoStatus>(CohereNanoStatus.Checking)
    val status: StateFlow<CohereNanoStatus> = state.asStateFlow()

    @Volatile private var running: Job? = null

    /** Reads the installed state again; an install in flight keeps its progress. */
    suspend fun refresh(): CohereNanoStatus {
        val read = withContext(io) { readState() }
        if (running?.isActive != true) {
            // A failure stays shown until a new install, unless the model turns out to be installed.
            val shown = state.value
            if (shown !is CohereNanoStatus.Failed || read == CohereNanoStatus.Ready) state.value = read
        }
        return state.value
    }

    /** Whether new meetings may use the model: installed and runnable. Blocking, IO. */
    fun readyBlocking(): Boolean = store.runtimeAvailable && store.ready(ModelCatalog.COHERE_NANO)

    /** Starts the download unless it is running, done or impossible on this phone. Returns the install, if any. */
    fun install(): Job? {
        val current = running
        val shown = state.value
        return when {
            current?.isActive == true -> current
            shown == CohereNanoStatus.Unavailable || shown == CohereNanoStatus.Ready -> null
            else -> start()
        }
    }

    private fun start(): Job {
        state.value = CohereNanoStatus.Downloading(0)
        return scope.launch {
            try {
                runInterruptible(io) { installBlocking() }
                state.value = readState()
            } catch (cancelled: CancellationException) {
                state.value = withContext(io + NonCancellable) { readState() }
                throw cancelled
            } catch (failed: UserFacingException) {
                warn("Cohere Transcribe 2 Nano install failed: ${failed.failure}", failed)
                val cancelled = failed.failure == Failure.CANCELLED
                state.value = if (cancelled) readState() else CohereNanoStatus.Failed(failed.failure)
            } catch (failed: IOException) {
                warn("Cohere Transcribe 2 Nano install failed", failed)
                val space = ArtifactFetcher.localFailure(failed) == Failure.SPACE
                state.value = CohereNanoStatus.Failed(if (space) Failure.SPACE else Failure.DOWNLOAD)
            }
        }.also { running = it }
    }

    /** Stops a download in flight; its verified `.part` progress is kept for the next one. */
    fun cancel() {
        running?.cancel()
    }

    private fun readState(): CohereNanoStatus = when {
        !store.runtimeAvailable -> CohereNanoStatus.Unavailable
        store.ready(ModelCatalog.COHERE_NANO) -> CohereNanoStatus.Ready
        else -> CohereNanoStatus.NotDownloaded
    }

    private fun installBlocking() {
        val model = ModelCatalog.COHERE_NANO
        val detector = ModelCatalog.VAD.takeUnless(store::ready)
        val needed = model.installBytes + (detector?.installBytes ?: 0L) + ArtifactFetcher.SLACK_BYTES
        if (store.usableBytes() < needed) throw UserFacingException(Failure.SPACE, "needs $needed bytes")
        store.session {
            if (detector != null) installDetector(detector)
            val total = model.downloadBytes.coerceAtLeast(1)
            store.installBlocking(model) { bytes, verifying ->
                val percent = (bytes.coerceIn(0, total) * PERCENT / total).toInt()
                state.value = if (verifying) CohereNanoStatus.Verifying(percent) else CohereNanoStatus.Downloading(percent)
            }
        }
    }

    /** The detector is best effort: without it the recording is cut at quiet points. A cancel still stops the run. */
    private fun installDetector(detector: ModelDescriptor) {
        try {
            store.installBlocking(detector) { _, _ -> }
        } catch (failed: UserFacingException) {
            if (failed.failure == Failure.CANCELLED) throw failed
            warn("Speech detector skipped: ${failed.failure}", failed)
        } catch (failed: IOException) {
            if (Thread.currentThread().isInterrupted) {
                throw UserFacingException(Failure.CANCELLED).apply { initCause(failed) }
            }
            warn("Speech detector skipped", failed)
        }
    }

    private companion object {
        const val PERCENT = 100L
    }
}
