package io.codemyriad.cassini.adapters

import android.util.Log
import io.codemyriad.cassini.AppGraph
import io.codemyriad.cassini.core.models.ModelCatalog
import io.codemyriad.cassini.core.models.ModelDescriptor
import io.codemyriad.cassini.data.models.ModelRepository
import io.codemyriad.cassini.engine.cohere.TranscribeNative
import io.codemyriad.cassini.engine.cohere.TranscribeRuntime
import io.codemyriad.cassini.processing.CohereNanoInstall
import io.codemyriad.cassini.processing.CohereNanoStore
import java.io.File

/**
 * [CohereNanoStore] over the app's [ModelRepository] (D-1341): the same verified, resumable downloads from the model
 * host as every model, into `<modelRoot>/models/<id>/<sourceSha256>/`, and the arm64 transcribe.cpp runtime.
 */
class RepositoryCohereNanoStore(
    private val models: ModelRepository,
    private val modelRoot: File,
    private val runtime: TranscribeRuntime = TranscribeNative,
) : CohereNanoStore {
    override val runtimeAvailable: Boolean get() = runtime.available

    override fun ready(model: ModelDescriptor): Boolean = model.ready(modelRoot)

    override fun usableBytes(): Long = modelRoot.usableSpace

    override fun installBlocking(model: ModelDescriptor, progress: (Long, Boolean) -> Unit) =
        models.installModelBlocking(model, progress)

    override fun <T> session(block: () -> T): T = models.installSession(ModelCatalog.COHERE_NANO, block)

    companion object {
        /** The app's [CohereNanoInstall] over [store], or over [models] when null (tests pass a fake store). */
        fun install(store: CohereNanoStore?, graph: AppGraph): CohereNanoInstall {
            val files = store ?: RepositoryCohereNanoStore(graph.models, graph.paths.modelRoot)
            return CohereNanoInstall(files, graph.appScope, graph.dispatchers.io) { message, error ->
                Log.w(TAG, message, error)
            }
        }

        private const val TAG = "CohereNano"
    }
}
