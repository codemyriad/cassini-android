package io.codemyriad.cassini.summary

import android.database.sqlite.SQLiteException
import android.util.Log
import io.codemyriad.cassini.AppGraph
import io.codemyriad.cassini.core.llm.TierSelection
import io.codemyriad.cassini.engine.llm.LlamaSession
import io.codemyriad.cassini.engine.llm.SummarySession
import io.codemyriad.cassini.ui.note.SummaryStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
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
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

internal data class SavedSummary(val body: String, val stale: Boolean)

internal class MeetingSummaries(private val graph: AppGraph) {
    val models = SummaryModels(graph)
    val status = MutableStateFlow<Map<String, SummaryStatus>>(emptyMap())
    private val jobs = mutableMapOf<String, Job>()
    internal var runtime: SummaryRuntime = PhoneRuntime(graph)

    @Volatile
    private var active: Job? = null
    val busy: Boolean get() = active != null

    fun saved(id: String) = flow {
        val dao = graph.awaitCatalogue().database.summaries()
        emitAll(
            dao.changes(id).distinctUntilChanged().map { version ->
                version?.body?.let { SavedSummary(it, dao.input(id, graph::speakerLabel)?.digest != version.digest) }
            },
        )
    }.flowOn(graph.dispatchers.io)

    // Persist before the processing service can stop. A cached process may be frozen or killed.
    suspend fun enqueue(id: String) = withContext(graph.dispatchers.io) {
        if (!graph.config.summaryPreview || !runtime.installed()) return@withContext
        graph.awaitCatalogue().database.summaries().enqueue(id)
        Unit
    }

    suspend fun resumePending() = withContext(graph.dispatchers.io) {
        if (!graph.config.summaryPreview || !graph.maySummarize()) return@withContext
        if (runtime.select() == null && runtime.hasSupportedModel()) return@withContext
        val dao = graph.awaitCatalogue().database.summaries()
        for (id in dao.pending()) {
            val previous = synchronized(this@MeetingSummaries) { jobs[id] }
            if (previous?.isCancelled == true) previous.join()
            start(id, automatic = true)
        }
    }

    private class UserCancel : CancellationException()

    @Synchronized
    fun cancel(id: String) {
        jobs[id]?.cancel(UserCancel())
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
        if (!graph.config.summaryPreview || id in jobs) return
        val job = graph.appScope.launch(graph.dispatchers.io, start = CoroutineStart.LAZY) {
            try {
                if (automatic && !graph.visibility.visible.value) return@launch
                if (automatic && graph.awaitCatalogue().database.summaries().saved(id)?.pending != true) return@launch
                if (automatic && !runtime.installed()) {
                    graph.awaitCatalogue().database.summaries().finish(id)
                    return@launch
                }
                graph.processing.blocksSummaries.first { !it }
                runWhenIdle(id, automatic)
            } catch (cancelled: UserCancel) {
                withContext(NonCancellable) { graph.awaitCatalogue().database.summaries().finish(id) }
                throw cancelled
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
                fail(id, automatic)
            } catch (_: LinkageError) {
                fail(id, automatic)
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

    private suspend fun runWhenIdle(id: String, automatic: Boolean) {
        val dao = graph.awaitCatalogue().database.summaries()
        models.lock.withLock {
            val context = currentCoroutineContext()
            active = context.job
            try {
                context.ensureActive()
                if (automatic && (!graph.visibility.visible.value || !graph.maySummarize())) return@withLock
                if (generate(id, automatic)) {
                    context.ensureActive()
                    dao.finish(id)
                }
            } finally {
                active = null
                // Native calls can throw on stop. Preserve the cancellation cause for cleanup.
                context.ensureActive()
            }
        }
    }

    private suspend fun fail(id: String, automatic: Boolean) {
        currentCoroutineContext().ensureActive()
        // Only interrupted work should resume on the next foreground transition.
        if (automatic) {
            try {
                graph.awaitCatalogue().database.summaries().finish(id)
            } catch (error: SQLiteException) {
                Log.e("MeetingSummaries", "Cannot clear pending summary", error)
            }
        }
        status.update { it + (id to SummaryStatus.FAILED) }
    }

    /** False keeps automatic work pending for the next idle retry. */
    private suspend fun generate(id: String, automatic: Boolean): Boolean {
        val catalogue = graph.awaitCatalogue()
        val context = currentCoroutineContext()
        val pipeline = SummaryPipeline(catalogue.database.summaries(), graph::speakerLabel, graph.config.clock) {
            context.ensureActive()
        }
        val tier = runtime.verifiedTier()
        return if (tier == null) {
            val installed = runtime.installed()
            val defer = automatic && installed && runtime.hasSupportedModel()
            if (!defer) {
                val reason = if (installed) SummaryStatus.LIMITED else SummaryStatus.MISSING
                status.update { it + (id to reason) }
            }
            !defer
        } else {
            val input = pipeline.prepare(id, automatic) ?: return true
            context.ensureActive()
            graph.yieldEmbeddingSession()
            status.update { it + (id to SummaryStatus.RUNNING) }
            val model = phoneModels.single { it.id == tier.tier.model.id }
            val root = graph.paths.modelRoot
            context.ensureActive()
            suspendCancellableCoroutine { continuation ->
                runtime.session(tier.modelId).use { session ->
                    continuation.invokeOnCancellation { session.stop() }
                    session.load(model.path(root, model.artifacts.single().name), tier.launch())
                    context.ensureActive()
                    pipeline.run(id, input, tier, model.sourceSha256, session)
                }
                continuation.resume(Unit)
            }
            context.ensureActive()
            catalogue.documents.retitle(id)
            true
        }
    }
}

/** Retry on foreground and queue recovery. Bound probes for memory changes that have no event. */
internal suspend fun AppGraph.retryPendingSummaries() = withContext(dispatchers.io) {
    val pending = awaitCatalogue().database.summaries().pendingIds()
    combine(
        pending,
        visibility.visible,
        processing.blocksSummaries,
        summaries.status,
    ) { requested, visible, blocked, states ->
        requested.takeIf { visible && !blocked && SummaryStatus.RUNNING !in states.values }
    }.distinctUntilChanged().collectLatest { waiting ->
        if (waiting.isNullOrEmpty()) return@collectLatest
        summaries.resumePending()
        for (interval in RETRY_DELAYS_MS) {
            config.summaryDelay(interval)
            summaries.resumePending()
        }
    }
}

@Suppress("MagicNumber") // Bounded retry schedule after the immediate probe.
private val RETRY_DELAYS_MS = listOf(5_000L, 15_000L, 60_000L)

internal interface SummaryRuntime {
    fun installed(): Boolean
    suspend fun hasSupportedModel(): Boolean
    suspend fun select(): TierSelection.Local?
    suspend fun verifiedTier(): TierSelection.Local?
    fun session(model: String): SummarySession
}

internal class PhoneRuntime(private val graph: AppGraph) : SummaryRuntime {

    override fun installed() = phoneModels.any { it.ready(graph.paths.modelRoot) }

    override fun session(model: String) = LlamaSession(model)

    override suspend fun verifiedTier(): TierSelection.Local? {
        val tier = select()?.takeIf { graph.maySummarize() } ?: return null
        val model = phoneModels.single { it.id == tier.tier.model.id }
        runInterruptible { graph.modelCheck.require(model, graph.paths.modelRoot) }
        return tier.takeIf { graph.maySummarize() && select()?.tier == tier.tier }
    }

    override suspend fun hasSupportedModel() = graph.summaries.models.tiers().hasSupportedModel

    override suspend fun select() = graph.summaries.models.tiers().select()
}
