package io.codemyriad.cassini.data.search

import androidx.annotation.WorkerThread
import io.codemyriad.cassini.core.format.Word
import io.codemyriad.cassini.core.library.SearchQuery
import io.codemyriad.cassini.core.library.VariantKind
import io.codemyriad.cassini.core.search.EmbedKey
import io.codemyriad.cassini.core.search.EmbeddingRecipe
import io.codemyriad.cassini.core.search.FusedPassage
import io.codemyriad.cassini.core.search.HybridSearch
import io.codemyriad.cassini.core.search.LibraryRelevance
import io.codemyriad.cassini.core.search.PassageChunker
import io.codemyriad.cassini.core.search.PassageFilters
import io.codemyriad.cassini.core.search.PassageId
import io.codemyriad.cassini.core.search.PassageTokens
import io.codemyriad.cassini.core.search.PromptTokenizer
import io.codemyriad.cassini.core.search.RecordingState
import io.codemyriad.cassini.core.search.RrfScore
import io.codemyriad.cassini.core.search.ScoredPassage
import io.codemyriad.cassini.core.search.SpeakerRef
import io.codemyriad.cassini.data.db.CacheDao
import io.codemyriad.cassini.data.db.LibraryRow
import io.codemyriad.cassini.data.db.NoteDao
import io.codemyriad.cassini.data.db.PassageSourceRow
import io.codemyriad.cassini.data.db.VariantEntity
import io.codemyriad.cassini.data.db.WordEntity
import io.codemyriad.cassini.data.notes.recordingTime
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.time.LocalDate
import java.time.ZoneId

/**
 * The installed EmbeddingGemma 2 text model (D119). [modelRevision] is the installed tier's immutable catalog
 * `source_sha256`; [tokenizer] is its pinned SentencePiece BPE model, usable without the inference session.
 */
interface PassageEmbedder {
    val modelRevision: String
    val tokenizer: PromptTokenizer

    /**
     * The 768d float32 `sentence_embedding` of one sequence of [inputIds] (BOS ... EOS, no padding: batch size one).
     * Opens the inference session on first use. Never on the main thread.
     */
    @WorkerThread
    fun embed(inputIds: LongArray): FloatArray

    /** A query can keep the session warm briefly for the next edit. */
    fun embedQuery(inputIds: LongArray): FloatArray = embed(inputIds)

    /** Releases the inference session's memory, if open, so ASR or diarization can start. */
    fun release()
}

/** The installed, verified embedding model; null while there is none (lexical search only). */
fun interface PassageEmbedders {
    @WorkerThread
    fun current(): PassageEmbedder?

    companion object {
        /** Lexical-only search without an installed bundle. */
        val NONE = PassageEmbedders { null }
    }
}

/**
 * Whether inference may run now: no transcription, diarization or recording in progress, no memory pressure, and
 * a thermal state below serious. Checked before every passage and query embedding.
 */
fun interface InferenceGuard {
    fun mayInfer(): Boolean

    companion object {
        val ALWAYS = InferenceGuard { true }
    }
}

/** One result of [PassageSearch.searchPassages]. */
data class PassageHit(
    val libraryRow: LibraryRow,
    val recordingId: String,
    val ordinal: Int,
    val score: RrfScore,
    /** The current speaker after merges (the ID a `speaker` filter names). */
    val speaker: String,
    /** The original speaker ID of the passage's words. */
    val sourceSpeaker: String,
    /** The flat index of the first item of the source turn (`turn-1`: one turn). */
    val turnIds: List<Int>,
    /** Flat `items[]` indices of the passage's words: the Note screen seeks to the first. */
    val positions: List<Int>,
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val snippet: String? = null,
    val cosine: Double? = null,
)

/**
 * D119 local semantic passage search (`contract/SEMANTIC-SEARCH.md`) over the catalogue's cached transcripts:
 * [refresh] keeps the derived [PassageIndex] in step with the library, [searchPassages] answers
 * `search_passages(query, speaker?, date_from?, date_to?, recording_id?)` with passage-level hybrid lexical/dense
 * reciprocal rank fusion.
 *
 * Passages come from the **source** transcript of the selected variant: Android records a speaker merge as a new
 * variant derived from the previous one (`SpeakerMerges.apply`, words in the same order), so the source is the
 * TRANSCRIBED variant at the end of the `derivedFrom` chain and the selected variant's words give each original
 * speaker its current ID. Merges, undo (selecting an earlier variant), background voices, Trash and dates are
 * resolved from the catalogue on every query; cached passages keep their original speakers and word positions.
 */
@Suppress("TooManyFunctions") // refresh and search with their per-recording steps: publish, freshness, ranking
class PassageSearch(
    private val notes: NoteDao,
    private val cache: CacheDao,
    private val index: PassageIndex,
    private val embedders: PassageEmbedders,
    private val io: CoroutineDispatcher,
) {
    /** How a [refresh] ended. */
    enum class Refresh { DONE, SUSPENDED }

    val generation: Long get() = index.generation

    private val refreshing = Mutex()

    /** Inference is serialized: one session, batch size one, shared by indexing and queries. */
    private val inference = Any()

    private data class QueryCode(val text: String, val revision: String, val codes: ByteArray)

    private data class DenseQuery(val codes: ByteArray, val revision: String, val minimum: Double?)

    // Successful queries can be reranked during a speech job without opening the inference session.
    private var cachedQuery: QueryCode? = null

    /** What a note's speaker resolution depends on: its document version, source variant and selected variant. */
    private data class Resolution(val signature: String?, val root: String, val selected: String)

    private val resolutions = HashMap<String, Pair<Resolution, Map<String, String>>>()

    /** The payload digest of a note's source variant, read at query time under one source signature. */
    private val digests = HashMap<String, Pair<String, String>>()

    /**
     * Brings the index in step with the library: evicts removed notes, publishes the `turn-1` passages of every
     * note whose EmbedKey changed, then embeds the passages of incomplete generations while [guard] allows. Returns
     * [Refresh.SUSPENDED] when the guard stopped inference (the session is released); call again when it clears.
     */
    suspend fun refresh(guard: InferenceGuard = InferenceGuard.ALWAYS): Refresh = refreshing.withLock {
        withContext(io) {
            index.retain(notes.ids().toHashSet())
            val sources = notes.passageSources()
            val variants = cache.liveVariants().groupBy { it.noteId }
            val embedder = embedders.current()
            val revision = embedder?.modelRevision ?: NO_MODEL
            val tokens = if (embedder == null) {
                PassageTokens.WORDS_ONLY
            } else {
                if (!guard.mayInfer()) {
                    synchronized(inference) { embedder.release() }
                    return@withContext Refresh.SUSPENDED
                }
                val context = currentCoroutineContext()
                val prompted = EmbeddingRecipe.passageTokens(embedder.tokenizer)
                PassageTokens { text ->
                    context.ensureActive()
                    prompted.count(text)
                }
            }
            val published = index.published()
            val current = ArrayList<Pair<String, String>>()
            for (source in sources) {
                currentCoroutineContext().ensureActive()
                val key = publish(source, variants[source.row.id].orEmpty(), published[source.row.id], revision, tokens)
                if (key != null) current += source.row.id to key
            }
            if (embedder == null) return@withContext Refresh.DONE
            try {
                embed(embedder, current, guard)
            } finally {
                synchronized(inference) { embedder.release() }
            }
        }
    }

    /**
     * `search_passages`: the passages for [query] (ASCII-trimmed; empty gives no rows), filtered **before** ranking
     * by [speaker] (a current speaker of one recording), the inclusive local recorded dates [dateFrom]..[dateTo]
     * (a recording without a date fails a date filter) and [recordingId], best first. [limit] applies after fusion.
     * With [libraryRelevance], keep each recording’s best passage and best word match before applying [limit].
     * Dense candidates join when [guard] allows inference and a verified model is installed.
     */
    @Suppress("LongParameterList") // the shared search_passages signature plus the limit, guard and zone
    suspend fun searchPassages(
        query: String,
        speaker: SpeakerRef? = null,
        dateFrom: LocalDate? = null,
        dateTo: LocalDate? = null,
        recordingId: String? = null,
        limit: Int = DEFAULT_LIMIT,
        guard: InferenceGuard = InferenceGuard.ALWAYS,
        zone: ZoneId = ZoneId.systemDefault(),
        libraryRelevance: Boolean = false,
        eligible: (LibraryRow, String) -> Boolean = { _, _ -> true },
    ): List<PassageHit> = withContext(io) {
        val trimmed = PassageChunker.trimAscii(query)
        val filters = PassageFilters(speaker, dateFrom, dateTo, recordingId)
        if (trimmed.isEmpty() || HybridSearch.reversed(filters)) return@withContext emptyList()
        val code = queryCode(trimmed, guard)?.let {
            val minimum = if (libraryRelevance) LibraryRelevance.minimumForQuery(it.codes) else null
            DenseQuery(it.codes, it.revision, minimum)
        }
        // A refresh that replaces a ranked generation before its rows are read voids the attempt: rank again.
        repeat(ATTEMPTS - 1) {
            val attempt = rank(trimmed, filters, limit, code, zone, libraryRelevance, eligible)
            if (attempt.consistent) return@withContext attempt.hits
        }
        rank(trimmed, filters, limit, code, zone, libraryRelevance, eligible).hits
    }

    /** One ranking over one validated view of the index; [consistent] is false when a ranked row was replaced. */
    private class Attempt(val hits: List<PassageHit>, val consistent: Boolean)

    /** Called between ranking and reading the ranked rows; tests use it to interleave a refresh. */
    internal var afterRanking: suspend () -> Unit = {}

    @Suppress("LongParameterList") // The ranking inputs and the Library’s extra visibility filters.
    private suspend fun rank(
        query: String,
        filters: PassageFilters,
        limit: Int,
        code: DenseQuery?,
        zone: ZoneId,
        libraryRelevance: Boolean,
        eligible: (LibraryRow, String) -> Boolean,
    ): Attempt {
        val sources = notes.passageSources().associateBy { it.row.id }
        val variants = cache.liveVariants().groupBy { it.noteId }
        val background = notes.backgroundSpeakers().groupBy({ it.noteId }, { it.speakerId })
        val published = index.published()
        synchronized(digests) { digests.keys.retainAll(sources.keys) }
        // Only generations of the current source transcript are served; dense codes also need the current model.
        val fresh = HashMap<String, PassageIndex.Published>()
        val states = HashMap<String, RecordingState>()
        for ((id, source) in sources) {
            val selected = source.row.selectedVariant
            val root = selected?.let { rootOf(it, variants[id].orEmpty()) }
            val generation = published[id]?.takeIf { root != null && isFresh(source, root, variants[id].orEmpty(), it) }
            if (selected != null && root != null && generation != null) {
                fresh[id] = generation
                states[id] = RecordingState(
                    visible = true,
                    date = source.row.recordingTime()?.day(zone),
                    resolved = resolution(id, Resolution(source.documentSignature, root, selected)),
                    background = background[id].orEmpty().toHashSet(),
                )
            }
        }
        // Every candidate belongs to the validated generation of its recording: its key is carried to the rows.
        val snippets = HashMap<PassageId, String>()
        val candidates = lexicalCandidates(query, fresh, snippets)
        if (code != null) addDense(code, fresh, states, filters, candidates)
        val selected = eligibleCandidates(candidates.values, sources, states, eligible)
        val fused = if (libraryRelevance) {
            libraryPassages(HybridSearch.search(query, selected, states, filters), snippets.keys, limit)
        } else {
            HybridSearch.search(query, selected, states, filters, limit)
        }
        afterRanking()
        val keys = fused.map { result ->
            val noteId = result.id.recordingId
            PassageIndex.RowKey(noteId, result.id.ordinal, fresh.getValue(noteId).embedKey)
        }
        val rows = index.rows(keys)
        val hits = fused.zip(keys).mapNotNull { (result, key) ->
            val row = rows[key] ?: return@mapNotNull null
            PassageHit(
                libraryRow = sources.getValue(row.noteId).row,
                recordingId = row.noteId,
                ordinal = row.ordinal,
                score = result.score,
                speaker = states.getValue(row.noteId).resolve(row.speaker),
                sourceSpeaker = row.speaker,
                turnIds = listOf(row.turnId),
                positions = row.positions,
                startMs = row.startMs,
                endMs = row.endMs,
                text = row.text,
                snippet = snippets[result.id],
                cosine = candidates.getValue(result.id).dense,
            )
        }
        return Attempt(hits, hits.size == fused.size)
    }

    private fun libraryPassages(
        ranked: List<FusedPassage>,
        lexical: Set<PassageId>,
        limit: Int,
    ): List<FusedPassage> {
        val seen = HashSet<String>()
        val seenLexical = HashSet<String>()
        return ranked.asSequence().filter { hit ->
            val recording = hit.id.recordingId
            val first = seen.add(recording)
            val firstLexical = hit.id in lexical && seenLexical.add(recording)
            first || firstLexical
        }.take(limit).toList()
    }

    private fun lexicalCandidates(
        query: String,
        fresh: Map<String, PassageIndex.Published>,
        snippets: MutableMap<PassageId, String>,
    ): HashMap<PassageId, ScoredPassage> {
        val candidates = HashMap<PassageId, ScoredPassage>()
        SearchQuery.fts(query)?.let(index::lexical)?.forEach { hit ->
            if (hit.embedKey == fresh[hit.noteId]?.embedKey) {
                val id = PassageId(hit.noteId, hit.ordinal)
                snippets[id] = hit.snippet
                candidates[id] = ScoredPassage(id, hit.speaker, hit.score, null)
            }
        }
        return candidates
    }

    /**
     * Whether [generation] holds the passages of the current words of [root]. A matching signature proves it without
     * reading words. Otherwise (a merge, rename or other document rewrite that no refresh has recorded yet) the
     * root's cached words are digested once per signature and compared with the generation's payload: rewrites
     * that leave the source transcript alone keep its passages searchable.
     */
    private suspend fun isFresh(
        source: PassageSourceRow,
        root: String,
        variants: List<VariantEntity>,
        generation: PassageIndex.Published,
    ): Boolean {
        val signature = signatureOf(source, root)
        if (generation.sourceSignature == signature) return true
        val id = source.row.id
        val known = synchronized(digests) { digests[id] }?.takeIf { it.first == signature }?.second
        val digest = known ?: completeWords(id, root, variants)?.let(::payloadOf)?.also { digest ->
            // Remembered only when the document it was read under is still the current one.
            if (notes.note(id)?.documentSignature == source.documentSignature) {
                synchronized(digests) { digests[id] = signature to digest }
            }
        }
        return digest == generation.payloadSha256
    }

    private fun eligibleCandidates(
        candidates: Collection<ScoredPassage>,
        sources: Map<String, PassageSourceRow>,
        states: Map<String, RecordingState>,
        eligible: (LibraryRow, String) -> Boolean,
    ): List<ScoredPassage> = candidates.filter { passage ->
        val id = passage.id.recordingId
        eligible(sources.getValue(id).row, states.getValue(id).resolve(passage.speaker))
    }

    /** Brute-force cosine of the query codes against the eligible codes of the current model. */
    private fun addDense(
        query: DenseQuery,
        fresh: Map<String, PassageIndex.Published>,
        states: Map<String, RecordingState>,
        filters: PassageFilters,
        candidates: MutableMap<PassageId, ScoredPassage>,
    ) {
        val (code, revision, minimum) = query
        // Codes of a generation built by another model or transcript, or of another generation than the validated
        // one, are never compared.
        val keys = fresh.filterValues { it.embedKey == EmbedKey.of(it.payloadSha256, revision) }
            .mapValues { it.value.embedKey }
        val snapshot = index.denseSnapshot()
        for (i in 0 until snapshot.size) {
            val noteId = snapshot.noteIds[i]
            val id = PassageId(noteId, snapshot.ordinals[i])
            val current = snapshot.embedKeys[i] == keys[noteId]
            if (current && HybridSearch.eligible(ScoredPassage(id, snapshot.speakers[i], null, 0.0), states[noteId], filters)) {
                val offset = i * EmbeddingRecipe.DIMENSIONS
                val norm = snapshot.norms[i]
                val cosine = EmbeddingRecipe.cosine(code, snapshot.codes, offset, norm)
                val wordHit = candidates[id]
                if (wordHit != null || minimum == null || LibraryRelevance.accepts(cosine, minimum, snapshot.codes, offset, norm)) {
                    candidates[id] = wordHit?.copy(dense = cosine) ?: ScoredPassage(id, snapshot.speakers[i], null, cosine)
                }
            }
        }
    }

    /**
     * The query's codes and the model revision that produced them; null without a model, for an over-budget query
     * (lexical search alone) or a rejected output.
     */
    private fun queryCode(query: String, guard: InferenceGuard): QueryCode? {
        val model = embedders.current() ?: return null
        return synchronized(inference) {
            val cached = cachedQuery?.takeIf { it.text == query && it.revision == model.modelRevision }
            when {
                cached != null -> cached
                guard.mayInfer() -> {
                    val ids = EmbeddingRecipe.queryPrompt(query)?.let { EmbeddingRecipe.inputIds(model.tokenizer, it) }
                    ids?.let(model::embedQuery)?.let(EmbeddingRecipe::quantize)?.let { codes ->
                        QueryCode(query, model.modelRevision, codes).also { cachedQuery = it }
                    }
                }
                else -> null
            }
        }
    }

    /** Publishes the passages of [source] when its EmbedKey changed; the current key, or null without a transcript. */
    private suspend fun publish(
        source: PassageSourceRow,
        variants: List<VariantEntity>,
        published: PassageIndex.Published?,
        revision: String,
        tokens: PassageTokens,
    ): String? {
        val id = source.row.id
        val selected = source.row.selectedVariant
        if (selected == null && published != null) index.evict(id)
        val root = selected?.let { rootOf(it, variants) } ?: return null
        val signature = signatureOf(source, root)
        val unchanged = published?.takeIf { it.sourceSignature == signature }
        val words = if (unchanged == null) completeWords(id, root, variants) else null
        val payload = unchanged?.payloadSha256 ?: words?.let(::payloadOf)
        return payload?.let { digest ->
            EmbedKey.of(digest, revision).also { key ->
                when {
                    published?.embedKey == key && unchanged != null -> Unit
                    published?.embedKey == key -> index.touch(id, key, signature)
                    else -> {
                        val items = (words ?: cache.words(id, root)).map {
                            Word(it.speaker, it.startMs, it.endMs, it.text)
                        }
                        val passages = PassageChunker.chunk(items, tokens)
                        index.publishPassages(id, key, digest, signature, passages) {
                            isCurrent(id, source.documentSignature)
                        }
                    }
                }
            }
        }
    }

    /** The words of variant [root], or null while its word cache is partial (it is derived again first). */
    private suspend fun completeWords(noteId: String, root: String, variants: List<VariantEntity>): List<WordEntity>? {
        val expected = variants.firstOrNull { it.variantId == root }?.wordCount
        return cache.words(noteId, root).takeIf { it.size == expected }
    }

    private suspend fun embed(
        embedder: PassageEmbedder,
        current: List<Pair<String, String>>,
        guard: InferenceGuard,
    ): Refresh {
        val complete = index.published().filterValues { it.vectorsComplete }.mapValues { it.value.embedKey }
        for ((noteId, key) in current) {
            if (complete[noteId] == key) continue
            val passages = index.densePassages(noteId, key)
            val codes = HashMap<Int, ByteArray>()
            for ((ordinal, text) in passages) {
                currentCoroutineContext().ensureActive()
                if (!guard.mayInfer()) {
                    return Refresh.SUSPENDED
                }
                val prompt = EmbeddingRecipe.passagePrompt(text)
                val output = synchronized(inference) {
                    EmbeddingRecipe.inputIds(embedder.tokenizer, prompt)?.let(embedder::embed)
                }
                output?.let(EmbeddingRecipe::quantize)?.let { codes[ordinal] = it }
            }
            index.publishVectors(noteId, key, codes) { notes.noteBlocking(noteId) != null }
        }
        return Refresh.DONE
    }

    /** Closes the index file. For the graph's close; the app keeps one instance per process. */
    fun close() = index.close()

    /** The current speaker of every original speaker of [root] in [selected]: words keep their order across merges. */
    private suspend fun resolution(noteId: String, key: Resolution): Map<String, String> {
        val cached = synchronized(resolutions) { resolutions[noteId] }?.takeIf { it.first == key }?.second
        return when {
            key.root == key.selected -> emptyMap()
            cached != null -> cached
            else -> cache.speakerResolution(noteId, key.root, key.selected).groupBy({ it.source }, { it.resolved })
                .mapValues { (_, targets) -> targets.min() }
                .also { map -> synchronized(resolutions) { resolutions[noteId] = key to map } }
        }
    }

    /** The note still exists with the document the passages were read from (checked inside the publish). */
    @WorkerThread
    private fun isCurrent(noteId: String, signature: String?): Boolean =
        notes.noteBlocking(noteId)?.let { it.documentSignature == signature } == true

    internal companion object {
        /** The model revision of a lexical-only generation (no verified model installed). */
        const val NO_MODEL = "none"
        const val DEFAULT_LIMIT = 50

        /** Rankings per query before the rows of a concurrently refreshed generation are dropped instead. */
        const val ATTEMPTS = 3

        /**
         * The TRANSCRIBED source of [selected]: follow `derivedFrom` through merged variants (stops at a missing
         * link or a cycle, which then counts as the source).
         */
        fun rootOf(selected: String, variants: List<VariantEntity>): String {
            val byId = variants.associateBy { it.variantId }
            val seen = HashSet<String>()
            var current = selected
            var parent: String? = selected
            while (parent != null && seen.add(parent)) {
                current = parent
                val variant = byId[current]
                parent = variant?.derivedFrom?.takeIf { variant.kind == VariantKind.MERGED && it in byId }
            }
            return current
        }

        /** What the published passages were read from: the document version and the source variant. */
        fun signatureOf(source: PassageSourceRow, root: String): String = "${source.documentSignature}\n$root"

        /**
         * The payload digest of the source transcript as the catalogue caches it: SHA-256 over every word's original
         * speaker, start, end and verbatim text, in flat order, length-prefixed. It changes exactly when the words,
         * speaker IDs or timing change (a rename or a new title does not re-embed).
         */
        fun payloadOf(words: List<WordEntity>): String {
            val bytes = ByteArrayOutputStream()
            DataOutputStream(bytes).use { out ->
                out.writeInt(words.size)
                for (word in words) {
                    out.writeUtf8(word.speaker)
                    out.writeLong(word.startMs)
                    out.writeLong(word.endMs)
                    out.writeUtf8(word.text)
                }
            }
            return MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray())
                .joinToString("") { "%02x".format(it.toInt() and BYTE_MASK) }
        }

        private fun DataOutputStream.writeUtf8(text: String) {
            val raw = text.toByteArray(Charsets.UTF_8)
            writeInt(raw.size)
            write(raw)
        }

        private const val BYTE_MASK = 0xff
    }
}
