package io.codemyriad.cassini.data.search

import io.codemyriad.cassini.core.format.Word
import io.codemyriad.cassini.core.library.VariantKind
import io.codemyriad.cassini.core.search.EmbeddingRecipe
import io.codemyriad.cassini.core.search.PromptTokenizer
import io.codemyriad.cassini.core.search.SpeakerRef
import io.codemyriad.cassini.data.db.CassiniDatabase
import io.codemyriad.cassini.data.db.NoteCache
import io.codemyriad.cassini.data.db.NoteEntity
import io.codemyriad.cassini.data.db.ScratchCatalogue
import io.codemyriad.cassini.data.db.cache
import io.codemyriad.cassini.data.db.note
import io.codemyriad.cassini.data.db.writeGarbage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * D119 passage search over a scratch catalogue (`contract/SEMANTIC-SEARCH.md`): `turn-1` passages of the source
 * transcript, current merges / undo / background / Trash resolved per query, filters before ranking, generation
 * keys, and dense fusion with a deterministic fake model.
 */
@RunWith(RobolectricTestRunner::class)
class PassageSearchTest {
    @get:Rule val folder = TemporaryFolder()
    private lateinit var catalogue: ScratchCatalogue
    private lateinit var db: CassiniDatabase
    private lateinit var indexFile: File
    private lateinit var index: PassageIndex
    private var model: FakeModel? = null
    private var mayInfer = true
    private val guard = InferenceGuard { mayInfer }
    private lateinit var search: PassageSearch

    @Before fun setUp() {
        catalogue = ScratchCatalogue(folder)
        db = catalogue.open().database
        indexFile = File(catalogue.paths.cache, "search/passages.db")
        index = PassageIndex(indexFile)
        search = PassageSearch(db.notes(), db.cache(), index, { model }, Dispatchers.IO)
    }

    @After fun tearDown() {
        index.close()
        db.close()
    }

    private fun words(vararg turns: Pair<String, String>): List<Word> {
        var at = 0L
        return turns.flatMap { (speaker, text) ->
            text.split(' ').map { word -> Word(speaker, at, at + 400, word).also { at += 500 } }
        }
    }

    private fun insert(row: NoteEntity, cache: NoteCache) = runBlocking {
        db.notes().insert(row)
        db.cache().replaceCache(cache)
    }

    private fun query(
        text: String,
        speaker: SpeakerRef? = null,
        from: LocalDate? = null,
        to: LocalDate? = null,
        recording: String? = null,
    ) = runBlocking { search.searchPassages(text, speaker, from, to, recording, guard = guard, zone = ZoneOffset.UTC) }

    private fun refresh() = runBlocking { search.refresh(guard) }

    @Test fun lexicalPassagesKeepOriginalSpeakersAndWordPositions() {
        val row = note("a")
        val transcript = words("S1" to "the delivery slips", "S2" to "why", "S1" to "budget review.")
        insert(row, cache(row, listOf("v1" to transcript)))
        assertEquals(PassageSearch.Refresh.DONE, refresh())
        val hits = query("delivery")
        assertEquals(1, hits.size)
        val hit = hits.single()
        assertEquals("a" to 0, hit.recordingId to hit.ordinal)
        assertEquals("the delivery slips", hit.text)
        assertEquals("the \u0002delivery\u0003 slips", hit.snippet)
        assertEquals(listOf(0, 1, 2), hit.positions)
        assertEquals(listOf(0), hit.turnIds)
        assertEquals("S1", hit.speaker)
        assertEquals("1/61", hit.score.toString())
        // The returning speaker starts another turn: a passage of its own with its own first index.
        assertEquals(listOf(4), query("budget").single().turnIds)
        assertTrue(query(" \t").isEmpty())
    }

    @Test fun passageSnippetStartsNearALateAccentInsensitivePrefixMatch() {
        val row = note("long")
        val text = "opening " + "filler ".repeat(58) + "café " + "closing ".repeat(20).trimEnd()
        insert(row, cache(row, listOf("v1" to words("S1" to text))))
        refresh()
        val hit = query("caf").single()
        val excerpt = requireNotNull(hit.snippet)
        assertTrue(hit.text.startsWith("opening "))
        assertTrue(excerpt.startsWith("…"))
        assertTrue("\u0002café\u0003" in excerpt)
        assertFalse("opening" in excerpt)
    }

    @Test fun mergeAndUndoTakeEffectOnTheNextQueryWithoutReindexing() {
        val source = words("S1" to "alpha plan", "S2" to "beta plan", "S1" to "gamma plan")
        val merged = source.map { if (it.speaker == "S2") it.copy(speaker = "S1") else it }
        val row = note("a").copy(documentSignature = "sig-1")
        val base = cache(row, listOf("v1" to source, "v2" to merged), selected = "v2")
        val variants = base.variants.map {
            when (it.variantId) {
                "v2" -> it.copy(kind = VariantKind.MERGED, derivedFrom = "v1", isDefault = true)
                else -> it.copy(isDefault = false)
            }
        }
        insert(row, base.copy(variants = variants))
        refresh()
        val s1 = SpeakerRef("a", "S1")
        val all = query("plan", speaker = s1)
        assertEquals(listOf(0, 1, 2), all.map { it.ordinal }.sorted())
        // Passages stay anchored to the source transcript: three turns, original speakers kept.
        assertEquals(listOf("S1", "S2", "S1"), all.sortedBy { it.ordinal }.map { it.sourceSpeaker })
        assertTrue(all.all { it.speaker == "S1" })
        assertTrue(query("plan", speaker = SpeakerRef("a", "S2")).isEmpty())

        // Undo: the person selects the source variant again. No refresh runs in between.
        runBlocking { db.notes().selectVariant("a", "v1", "alpha plan beta plan gamma plan", null, 2_000) }
        assertEquals(listOf(0, 2), query("plan", speaker = s1).map { it.ordinal }.sorted())
        assertEquals(listOf(1), query("plan", speaker = SpeakerRef("a", "S2")).map { it.ordinal })
    }

    @Test fun creatingAMergeAfterIndexingKeepsPassagesSearchableWithoutRefresh() {
        val source = words("S1" to "alpha plan", "S2" to "beta plan", "S1" to "gamma plan")
        val row = note("a").copy(documentSignature = "sig-1")
        insert(row, cache(row, listOf("v1" to source)))
        refresh()
        assertEquals(listOf(0, 2), query("plan", speaker = SpeakerRef("a", "S1")).map { it.ordinal }.sorted())

        // mergeSpeakers rewrites the document (a new signature) and selects the merged variant; the TRANSCRIBED
        // source is untouched. No refresh runs before the next query.
        val merged = source.map { if (it.speaker == "S2") it.copy(speaker = "S1") else it }
        val next = row.copy(documentSignature = "sig-2")
        val base = cache(next, listOf("v1" to source, "v2" to merged), selected = "v2")
        val variants = base.variants.map {
            when (it.variantId) {
                "v2" -> it.copy(kind = VariantKind.MERGED, derivedFrom = "v1", isDefault = true)
                else -> it.copy(isDefault = false)
            }
        }
        runBlocking { db.cache().replaceCache(base.copy(variants = variants)) }
        val hits = query("plan", speaker = SpeakerRef("a", "S1"))
        assertEquals(listOf(0, 1, 2), hits.map { it.ordinal }.sorted())
        assertEquals(listOf("S1", "S2", "S1"), hits.sortedBy { it.ordinal }.map { it.sourceSpeaker })
        assertTrue(query("plan", speaker = SpeakerRef("a", "S2")).isEmpty())
        // The same answer once a refresh has recorded the new signature (without republishing).
        val before = index.published().getValue("a")
        refresh()
        assertEquals(before.embedKey, index.published().getValue("a").embedKey)
        assertEquals(3, query("plan", speaker = SpeakerRef("a", "S1")).size)
    }

    @Test fun aRefreshBetweenRankingAndRowsNeverServesAnotherGenerationsPassage() {
        val row = note("a").copy(documentSignature = "sig-1")
        val first = words("S1" to "plan alpha", "S2" to "beta words")
        val second = words("S1" to "unrelated", "S2" to "plan again")
        insert(row, cache(row, listOf("v1" to first)))
        refresh()
        var signature = 1
        fun replace() = runBlocking {
            signature++
            val text = if (signature % 2 == 0) second else first
            db.cache().replaceCache(cache(row.copy(documentSignature = "sig-$signature"), listOf("v1" to text)))
            search.refresh(guard)
        }
        // The gate opens exactly once, after "plan" ranked ordinal 0 of the first generation.
        var interleaved = 0
        search.afterRanking = { if (interleaved++ == 0) replace() }
        val hits = query("plan")
        assertEquals(2, interleaved)
        assertEquals(listOf(Triple(1, "plan again", "S2")), hits.map { Triple(it.ordinal, it.text, it.speaker) })

        // A refresh before every row read: rankings are retried, then their rows dropped, never mixed.
        search.afterRanking = { replace() }
        val dropped = query("plan")
        assertTrue(dropped.toString(), dropped.isEmpty())
        search.afterRanking = {}
        assertEquals(1, query("plan").size)
    }

    @Test fun backgroundVoicesTrashAndRemovalAreExcludedBeforeRanking() {
        val row = note("a")
        val base = cache(row, listOf("v1" to words("S1" to "plan one", "S2" to "plan two")))
        insert(row, base.copy(speakers = base.speakers.map { it.copy(background = it.speakerId == "S2") }))
        val other = note("b")
        insert(other, cache(other, listOf("v1" to words("S1" to "plan three"))))
        refresh()
        val hits = query("plan")
        assertEquals(listOf("a" to 0, "b" to 0), hits.map { it.recordingId to it.ordinal })
        // Background passages take no rank: both remaining hits are rank 1 and 2, not 1 and 3.
        assertEquals(listOf("1/61", "1/62"), hits.map { it.score.toString() })

        runBlocking { db.notes().trash("a", 5_000) }
        assertEquals(listOf("b"), query("plan").map { it.recordingId })
        runBlocking { db.notes().untrash("a", 6_000) }
        assertEquals(listOf("a", "b"), query("plan").map { it.recordingId })

        runBlocking { db.notes().delete("a") }
        refresh()
        assertEquals(setOf("b"), index.published().keys)
    }

    @Test fun filtersAreInclusiveAndAppliedBeforeRanking() {
        val day8 = note("a").copy(recordedAt = "recordedAtLocal=2026-12-08T10:00:00")
        insert(day8, cache(day8, listOf("v1" to words("S1" to "plan alpha"))))
        val day9 = note("b").copy(recordedAt = "recordedAtLocal=2026-12-09T10:00:00")
        insert(day9, cache(day9, listOf("v1" to words("S2" to "plan beta"))))
        val undated = note("c").copy(documentState = null)
        insert(undated, cache(undated, listOf("v1" to words("S1" to "plan gamma"))))
        refresh()
        val d8 = LocalDate.of(2026, 12, 8)
        val d9 = LocalDate.of(2026, 12, 9)
        assertEquals(listOf("a"), query("plan", from = d8, to = d8).map { it.recordingId })
        assertEquals(listOf("1/61"), query("plan", from = d9).map { it.score.toString() })
        assertTrue(query("plan", from = d9, to = d8).isEmpty())
        assertEquals(listOf("b"), query("plan", recording = "b").map { it.recordingId })
        assertTrue(query("plan", speaker = SpeakerRef("b", "S1")).isEmpty())
        assertTrue(query("plan", speaker = SpeakerRef("a", "S1"), recording = "b").isEmpty())
        assertEquals(3, query("plan").size)
    }

    @Test fun aChangedTranscriptIsNeverServedFromThePreviousGeneration() {
        val row = note("a").copy(documentSignature = "sig-1")
        insert(row, cache(row, listOf("v1" to words("S1" to "old words"))))
        refresh()
        assertEquals(1, query("old").size)
        val next = row.copy(documentSignature = "sig-2")
        runBlocking { db.cache().replaceCache(cache(next, listOf("v1" to words("S1" to "new words")))) }
        assertTrue(query("old").isEmpty())
        assertTrue(query("new").isEmpty())
        refresh()
        assertTrue(query("old").isEmpty())
        assertEquals(1, query("new").size)
    }

    @Test fun denseCandidatesFuseWithLexicalOnesAndNeedTheCurrentModel() {
        val row = note("a")
        insert(row, cache(row, listOf("v1" to words("S1" to "the automobile broke", "S2" to "lunch was fine"))))
        refresh()
        assertTrue("no model: lexical only", query("car").isEmpty())

        model = FakeModel("rev-1")
        assertEquals(PassageSearch.Refresh.DONE, refresh())
        val hits = query("car")
        assertEquals("a" to 0, hits.first().recordingId to hits.first().ordinal)
        assertEquals(2, hits.size) // every dense candidate is ranked, negative or low cosines included
        assertEquals("1/61", hits.first().score.toString())

        // Lexical and dense agree on "lunch": 1/61 + 1/61.
        assertEquals("2/61", query("lunch").first().score.toString())

        // Suspension can reuse the cached query code. A different query needs inference.
        mayInfer = false
        assertEquals("2/61", query("lunch").first().score.toString())
        assertTrue(query("car").isEmpty())

        // A new model revision: until its generation is published, its codes are never compared with older ones.
        mayInfer = true
        model = FakeModel("rev-2")
        assertTrue(query("car").isEmpty())
        refresh()
        assertEquals(2, query("car").size)
    }

    @Test fun suspendedInstallKeepsLexicalSearchUntilTheModelCanOpen() {
        val row = note("a")
        insert(row, cache(row, listOf("v1" to words("S1" to "the automobile broke"))))
        refresh()
        val lexicalGeneration = search.generation
        val fake = FakeModel("rev-1")
        model = fake
        mayInfer = false
        assertEquals(PassageSearch.Refresh.SUSPENDED, refresh())
        assertEquals(lexicalGeneration, search.generation)
        assertEquals(1, fake.released)
        assertEquals("a", query("automobile").single().libraryRow.id)
        assertTrue(query("car").isEmpty())
        mayInfer = true
        assertEquals(PassageSearch.Refresh.DONE, refresh())
        val denseGeneration = search.generation
        assertTrue(denseGeneration > lexicalGeneration)
        refresh()
        assertEquals(denseGeneration, search.generation)
        assertEquals("a", query("car").single().libraryRow.id)
    }

    @Test fun indexingSuspendsAndReleasesTheSessionWhenTheGuardCloses() {
        val row = note("a")
        insert(row, cache(row, listOf("v1" to words("S1" to "one.", "S2" to "two.", "S1" to "three."))))
        val fake = FakeModel("rev-1", stopAfter = 1) { mayInfer = false }
        model = fake
        assertEquals(PassageSearch.Refresh.SUSPENDED, refresh())
        assertEquals(1, fake.released)
        assertFalse(index.published().getValue("a").vectorsComplete)
        mayInfer = true
        assertEquals(PassageSearch.Refresh.DONE, refresh())
        assertEquals(2, fake.released)
        assertTrue(index.published().getValue("a").vectorsComplete)
    }

    @Test fun indexingWatchesTranscriptsSelectionAndTrashButNotPlayback() = runBlocking {
        val row = note("a").copy(documentSignature = "sig-1")
        insert(row, cache(row, listOf("v1" to words("S1" to "plan"), "v2" to words("S1" to "plan"))))
        val versions = db.notes().passageVersionsFlow()
        val before = versions.first()
        db.notes().setPosition("a", 12_000)
        assertEquals(before, versions.first())
        db.notes().selectVariant("a", "v2", "plan", null, 2_000)
        val selected = versions.first()
        assertEquals("v2", selected.single().selectedVariant)
        db.notes().trash("a", 3_000)
        assertTrue(versions.first().single().trashed)
    }

    @Test fun aCorruptIndexIsDiscardedAndRebuilt() {
        val row = note("a")
        insert(row, cache(row, listOf("v1" to words("S1" to "plan"))))
        refresh()
        index.close()
        indexFile.writeGarbage()
        assertTrue(query("plan").isEmpty())
        refresh()
        assertEquals(1, query("plan").size)
    }

    /**
     * A deterministic stand-in for EmbeddingGemma 2: one token per lowercased word, synonyms share a token, and the
     * embedding counts tokens into 256 buckets (prompt prefixes included, as the real recipe encodes them).
     */
    private class FakeModel(
        override val modelRevision: String,
        private val stopAfter: Int = Int.MAX_VALUE,
        private val onStop: () -> Unit = {},
    ) : PassageEmbedder {
        var released = 0
        private var calls = 0
        private val synonyms = mapOf("automobile" to "car")

        override val tokenizer = PromptTokenizer { prompt ->
            prompt.split(' ').filter { it.isNotEmpty() }.map { word ->
                val token = word.lowercase().trimEnd('.', ':', '|')
                (Math.floorMod((synonyms[token] ?: token).hashCode(), 250) + 3).toLong()
            }.toLongArray()
        }

        override fun embed(inputIds: LongArray): FloatArray {
            if (++calls == stopAfter) onStop()
            val out = FloatArray(EmbeddingRecipe.OUTPUT_DIMENSIONS)
            for (id in inputIds) out[(id % EmbeddingRecipe.DIMENSIONS).toInt()] += 1f
            return out
        }

        override fun release() {
            released++
        }
    }
}
