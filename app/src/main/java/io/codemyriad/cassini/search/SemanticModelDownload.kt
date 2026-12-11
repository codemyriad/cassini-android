package io.codemyriad.cassini.search

import io.codemyriad.cassini.core.Failure
import io.codemyriad.cassini.core.UserFacingException
import io.codemyriad.cassini.core.models.ArtifactFetcher
import io.codemyriad.cassini.core.models.ModelCatalog
import io.codemyriad.cassini.data.models.ModelRepository
import io.codemyriad.cassini.engine.job.DownloadError
import io.codemyriad.cassini.engine.job.ModelInstaller
import io.codemyriad.cassini.ui.R
import io.codemyriad.cassini.ui.settings.ModelStatusUi
import io.codemyriad.cassini.ui.settings.SemanticModelUi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException

class SemanticModelDownload(
    private val repository: ModelRepository,
    private val root: File,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val online: () -> Boolean,
    private val retire: () -> Unit,
) {
    private val model = ModelCatalog.SEMANTIC_SEARCH
    private val state = MutableStateFlow(row(ModelStatusUi.Checking))
    val status = state.asStateFlow()
    private val files = Mutex()
    private var operation: Job? = null

    private fun row(status: ModelStatusUi, error: Int? = null): SemanticModelUi {
        val bytes = if (status == ModelStatusUi.Ready) model.artifactBytes else model.downloadBytes
        return SemanticModelUi(status, bytes, error)
    }

    private fun read() = row(if (model.ready(root)) ModelStatusUi.Ready else ModelStatusUi.NotDownloaded)

    suspend fun refresh() = withContext(io) {
        files.withLock {
            val current = read()
            if (state.value.error == null || state.value.status != current.status) state.value = current
        }
    }

    @Synchronized
    fun download() {
        if (operation?.isCompleted == false || state.value.status == ModelStatusUi.Ready) return
        operation = scope.launch(io) {
            files.withLock {
                try {
                    runInterruptible { install() }
                    state.value = read()
                } catch (cancelled: CancellationException) {
                    state.value = withContext(NonCancellable) { read() }
                    throw cancelled
                } catch (failed: UserFacingException) {
                    state.value = if (failed.failure == Failure.CANCELLED) read() else failure(failed)
                } catch (failed: IOException) {
                    state.value = failure(failed)
                }
            }
        }
    }

    private fun install() {
        if (model.ready(root)) return
        state.value = row(ModelStatusUi.Downloading(0))
        if (root.usableSpace < model.installBytes + ArtifactFetcher.SLACK_BYTES) {
            throw UserFacingException(Failure.SPACE)
        }
        if (!online()) throw UserFacingException(Failure.DOWNLOAD)
        repository.installSession {
            repository.installModelBlocking(model) { bytes, verifying ->
                val percent = (bytes.coerceIn(0, model.downloadBytes) * PERCENT / model.downloadBytes).toInt()
                val progress = if (verifying) ModelStatusUi.Checking else ModelStatusUi.Downloading(percent)
                state.value = row(progress).copy(cancellable = true)
            }
        }
    }

    @Synchronized
    fun cancel() {
        if (state.value.cancellable) operation?.cancel()
    }

    @Synchronized
    fun remove() {
        if (operation?.isCompleted == false || state.value.status != ModelStatusUi.Ready) return
        operation = scope.launch(io) {
            files.withLock {
                state.value = row(ModelStatusUi.Checking)
                retire()
                val dir = model.directory(root)
                // Withdraw the verified marker before removing any data file.
                val removed = File(dir, model.markerFile).delete() && dir.deleteRecursively()
                state.value = read().copy(error = R.string.ui_semantic_remove_failed.takeUnless { removed })
            }
        }
    }

    private fun failure(error: Throwable): SemanticModelUi {
        val timeout = generateSequence(error) { it.cause }.any { it is SocketTimeoutException }
        val message = when {
            timeout -> R.string.ui_semantic_download_timed_out
            else -> when (ModelInstaller.downloadError(error, online)) {
                DownloadError.NOT_ENOUGH_STORAGE -> R.string.ui_semantic_download_no_space
                DownloadError.NO_CONNECTION -> R.string.ui_semantic_download_offline
                else -> R.string.ui_semantic_download_failed
            }
        }
        return row(ModelStatusUi.NotDownloaded, message)
    }

    private companion object {
        const val PERCENT = 100
    }
}
