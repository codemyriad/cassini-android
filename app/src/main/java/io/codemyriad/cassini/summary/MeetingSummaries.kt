package io.codemyriad.cassini.summary

import io.codemyriad.cassini.AppGraph
import io.codemyriad.cassini.core.llm.LlmHardware
import io.codemyriad.cassini.core.llm.LocalLlmTiers
import io.codemyriad.cassini.core.llm.PhoneTierPolicy
import io.codemyriad.cassini.core.llm.TierSelection
import io.codemyriad.cassini.engine.llm.LlamaSession
import io.codemyriad.cassini.ui.note.SummaryStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.resume

internal class MeetingSummaries(private val graph: AppGraph) {
    val models = SummaryModels(graph)
    val status = MutableStateFlow<Map<String, SummaryStatus>>(emptyMap())
    private val jobs = mutableMapOf<String, Job>()
    private val catalog by lazy { LocalLlmTiers.bundled() }

    @Volatile
    private var active: Job? = null
    val busy: Boolean get() = active != null

    fun saved(id: String) = flow {
        val dao = graph.awaitCatalogue().database.summaries()
        emitAll(
            dao.changes(id).distinctUntilChanged().map { version ->
                version?.body?.takeIf { dao.input(id, graph::speakerLabel)?.digest == version.digest }
            },
        )
    }.flowOn(graph.dispatchers.io)

    @Synchronized
    fun cancel(id: String) {
        jobs[id]?.cancel()
    }

    @Synchronized
    fun pressure() {
        jobs.values.toList().forEach { it.cancel() }
    }

    suspend fun yieldToSpeech() {
        active?.let {
            it.cancel()
            it.join()
        }
    }

    @Synchronized
    fun start(id: String, automatic: Boolean = false) {
        if (id in jobs) return
        val job = graph.appScope.launch(graph.dispatchers.io, start = CoroutineStart.LAZY) {
            try {
                if (automatic && phoneModels.none { it.ready(graph.paths.modelRoot) }) return@launch
                status.update { it + (id to SummaryStatus.RUNNING) }
                graph.processing.hasForegroundWork.first { !it }
                models.lock.withLock { generate(id, automatic) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
                currentCoroutineContext().ensureActive()
                status.update { it + (id to SummaryStatus.FAILED) }
            } catch (_: LinkageError) {
                currentCoroutineContext().ensureActive()
                status.update { it + (id to SummaryStatus.FAILED) }
            }
        }
        jobs[id] = job
        job.invokeOnCompletion {
            synchronized(this) {
                jobs.remove(id)
                status.update { if (it[id] == SummaryStatus.RUNNING) it - id else it }
            }
        }
        job.start()
    }

    private suspend fun select(): TierSelection.Local? {
        val memory = graph.localLlmTier.probe()
        val hardware = LlmHardware(memory.availRamGib, null, memory.freeDiskGib)
        val cap = PhoneTierPolicy.maxRank(catalog, memory.totalRamGib)
        return catalog.tiers.asSequence().filter { it.rank <= cap }
            .filter { tier -> phoneModels.any { it.id == tier.model.id && it.ready(graph.paths.modelRoot) } }
            .mapNotNull { catalog.choose(it.id, hardware) }
            .firstOrNull { !it.exceedsHardware }
            // Phone KV follows the base catalog setting even on tablets (Wave 9).
            ?.let { it.copy(modelId = it.tier.model.id, kvCache = it.tier.model.kvCache) }
    }

    @Suppress("ReturnCount") // Do not load native weights after a failed resource check.
    private suspend fun generate(id: String, automatic: Boolean) {
        val catalogue = graph.awaitCatalogue()
        val context = currentCoroutineContext()
        val pipeline = SummaryPipeline(catalogue.database.summaries(), graph::speakerLabel, graph.config.clock) {
            context.ensureActive()
        }
        val input = pipeline.prepare(id, automatic) ?: return
        active = context.job
        try {
            graph.yieldEmbeddingSession()
            val tier = select()
            if (tier == null || !graph.maySummarize()) {
                val missing = phoneModels.none { it.ready(graph.paths.modelRoot) }
                status.update { it + (id to if (missing) SummaryStatus.MISSING else SummaryStatus.LIMITED) }
                return
            }
            val model = phoneModels.single { it.id == tier.tier.model.id }
            val root = graph.paths.modelRoot
            runInterruptible { graph.modelCheck.require(model, root) }
            if (!graph.maySummarize() || select()?.tier != tier.tier) {
                status.update { it + (id to SummaryStatus.LIMITED) }
                return
            }
            suspendCancellableCoroutine { continuation ->
                LlamaSession(tier.modelId).use { session ->
                    continuation.invokeOnCancellation { session.stop() }
                    session.load(model.path(root, model.artifacts.single().name), tier.launch())
                    pipeline.run(id, input, tier, model.sourceSha256, session)
                }
                continuation.resume(Unit)
            }
        } finally {
            active = null
        }
        catalogue.documents.retitle(id)
    }
}
