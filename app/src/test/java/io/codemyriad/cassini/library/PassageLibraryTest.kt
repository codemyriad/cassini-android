package io.codemyriad.cassini.library

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import io.codemyriad.cassini.AppGraph
import io.codemyriad.cassini.core.format.CassiniDocument
import io.codemyriad.cassini.core.format.Transcript
import io.codemyriad.cassini.core.format.Word
import io.codemyriad.cassini.core.library.SearchFilters
import io.codemyriad.cassini.core.library.SearchQuery
import io.codemyriad.cassini.core.models.ModelCatalog
import io.codemyriad.cassini.core.models.ModelCheck
import io.codemyriad.cassini.data.AppPaths
import io.codemyriad.cassini.data.CassiniDispatchers
import io.codemyriad.cassini.data.db.SearchRow
import io.codemyriad.cassini.data.notes.ImportOutcome
import io.codemyriad.cassini.search.TrackingEmbeddingRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.io.RandomAccessFile
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
class PassageLibraryTest {
    @get:Rule val folder = TemporaryFolder()
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val native = TrackingEmbeddingRuntime()
    private lateinit var graph: AppGraph

    @Before fun setUp() {
        val paths = AppPaths(folder.newFolder(), folder.newFolder(), modelRoot = folder.newFolder())
        val model = ModelCatalog.SEMANTIC_SEARCH
        val directory = model.directory(paths.modelRoot)
        check(directory.mkdirs())
        model.artifacts.forEach { artifact ->
            RandomAccessFile(File(directory, artifact.name), "rw").use { it.setLength(artifact.size) }
        }
        File(directory, model.markerFile).writeText(model.markerValue)
        val check = ModelCheck { file -> model.artifacts.single { it.name == file.name }.sha256 }
        val dispatchers = CassiniDispatchers(Dispatchers.IO, Dispatchers.Default, Dispatchers.Unconfined)
        val config = AppGraph.Config(
            paths,
            dispatchers = dispatchers,
            modelCheck = check,
            embeddingRuntime = { native },
        )
        graph = AppGraph(context, config)
        runBlocking { graph.ready.await() }
    }

    @After fun close() = graph.close()

    @Test fun speechLeaseClosesOpenSessionBeforeRunningTheJob() = runBlocking {
        val model = requireNotNull(graph.installedPassages.current())
        val ids = model.tokenizer.encode("question")
        model.embed(ids)
        graph.withSpeechModels {
            assertTrue(graph.models.inUse.value)
            assertEquals(1, native.closes)
            assertThrows(IllegalStateException::class.java) { model.embed(ids) }
        }
        model.embed(ids)
        assertEquals(2, native.opens)
    }

    @Test fun searchEmitsWordsBeforeInferenceThenMergesOnlyEligiblePassages() = runBlocking {
        val catalogue = graph.awaitCatalogue()
        val words = importDocument("Team", "release")
        val dense = importDocument("Agenda", "schedule")
        importDocument("Unstarred", "schedule")
        catalogue.notes.setStarred(words, true)
        catalogue.notes.setStarred(dense, true)
        val title = catalogue.notes.createRecording("Release notes", 1_000, "opus")
        catalogue.notes.setStarred(title, true)
        catalogue.passages.refresh()
        val firstRows = CountDownLatch(1)
        val embeddings = AtomicInteger()
        native.onEmbed = {
            embeddings.incrementAndGet()
            check(firstRows.await(10, TimeUnit.SECONDS)) { "Inference waited on word results" }
        }
        val emissions = mutableListOf<List<SearchRow>>()
        val ports = GraphLibraryPorts(graph, context)
        val results = ports.search("release", SearchFilters(starred = true), ZoneOffset.UTC, LocalDate.EPOCH)
        withTimeout(30_000) {
            results.take(3).collect { rows ->
                emissions += rows
                firstRows.countDown()
                if (emissions.size == 2) catalogue.notes.setStarred(title, false)
            }
        }
        val lexical = emissions.first()
        assertFalse(lexical.any { it.passage })
        assertEquals(setOf(words, title), lexical.map { it.row.id }.toSet())
        val fused = emissions[1]
        assertEquals(listOf(words, title, dense), fused.map { it.row.id })
        assertTrue(SearchQuery.MATCH_START in fused.first().snippet)
        assertEquals(lexical.single { it.row.id == words }.snippet, fused.first().snippet)
        assertEquals("schedule", fused.last().snippet)
        assertEquals(listOf(words, dense), emissions.last().map { it.row.id })
        assertEquals(1, embeddings.get())
    }

    @Test fun meaningOnlySearchEmitsThePassageAsItsFirstResult() = runBlocking {
        val note = importDocument("Agenda", "schedule")
        graph.awaitCatalogue().passages.refresh()

        val ports = GraphLibraryPorts(graph, context)
        val rows = withTimeout(30_000) {
            ports.search("timetable", SearchFilters(), ZoneOffset.UTC, LocalDate.EPOCH).first()
        }
        assertEquals(listOf(note), rows.map { it.row.id })
        assertTrue(rows.single().passage)
    }

    @Test fun manyMatchingTurnsKeepOtherRecordingsInLibraryResults() = runBlocking {
        val turns = List(60) { i -> Word("S${i % 2}", i * 100L, i * 100L + 90, "release") }
        val meeting = importDocument("Team", turns)
        val agenda = importDocument("Agenda", "schedule")
        val passages = graph.awaitCatalogue().passages
        passages.refresh()

        val topPassages = passages.searchPassages("release")
        assertEquals(50, topPassages.size)
        assertTrue(topPassages.all { it.recordingId == meeting })
        val rows = withTimeout(30_000) {
            GraphLibraryPorts(graph, context).search("release", SearchFilters(), ZoneOffset.UTC, LocalDate.EPOCH)
                .first { results -> results.any { it.passage } }
        }
        assertEquals(listOf(meeting, agenda), rows.map { it.row.id })
        assertTrue(SearchQuery.MATCH_START in rows.first().snippet)
        assertEquals("schedule", rows.last().snippet)
    }

    @Test fun weakMeaningOnlyCandidateLeavesTheLibraryEmpty() = runBlocking {
        // The pinned r2 passage and query codes score 0.689, above the absolute floor.
        native.output = modelOutput(
            "+AIL9/X/BAH+yvrs+gMBDAv6AvP99fcP9/cDB+9F+wP++RP78A4ID/UC+QD8Af34/AAECPwb8g7+/QsKBAH09Pv/DP4FBQ8LCQj2" +
                "5PoK/vj8Df/9Av0FBfEPDxz9AP8VAQsM/wX5+RQD/fzzAP0TkfMH+38LBQ4N/h8MAP39+PL5BAr5/vkC8w8AFvj6Af8L6wL4Bwz+" +
                "6fr+BBL8/gD0/fzx/Ab6Df4M/gTwBe4LAgb1/AUC7OMD9f0C9vTyCgb3/Qb8EgUGBgECBQoK8AX7DBH9EPz38vYI9hsIDPQJCAf7" +
                "7BkA/AoF/vfxDwDdGv8BAQgN//vz/P4HBgQS//AI/w==",
        )
        importDocument("Agenda", "schedule")
        graph.awaitCatalogue().passages.refresh()
        native.output = modelOutput(
            "CRYN+fcQCfwDzv0B8fAA+xgD/v338v/28QUV+fNFGvwB9xL9BP4K9wUC9wv8Cfv45wYI+/QT+//rDvAUE/74FPIJ/hH/Cxv9F/7x" +
                "8PMJ9P4B/fT+8Qb/CuYJEhsQC/Dz8wYB/vv79wkUBvz8+O0KmAMI838LDBH78Rj48/UACPwACQEE9f4EBhz/Fwb6AvL9BRv09O4E" +
                "9Qjx9wD5DP0ECvQSAAHy+QcC/Q/uBfEF+BD79/sK+gANCAIL++r1AuXy9+72/ggIAP39+AL9BwIIBQIKA/4J9AXv/iT1BAcTB/ny" +
                "FRIP/BEDAAf6C/30FAoP9/UECQj18AsRCwT3AggFDQ==",
        )
        val rows = GraphLibraryPorts(graph, context)
            .search("qzx", SearchFilters(), ZoneOffset.UTC, LocalDate.EPOCH).first()
        assertTrue(rows.isEmpty())
    }

    private fun modelOutput(encodedPrefix: String): (Int) -> Float {
        val codes = Base64.getDecoder().decode(encodedPrefix)
        return { i -> if (i < codes.size) codes[i].toFloat() else 0f }
    }

    private suspend fun importDocument(title: String, word: String): String =
        importDocument(title, listOf(Word("S1", 0, 500, word)))

    private suspend fun importDocument(title: String, words: List<Word>): String {
        val clip = File(checkNotNull(System.getProperty("cassini.fixtures")), "audio/fleurs-it-short.opus")
        val document = File(folder.root, "$title.opus")
        CassiniDocument.create(
            clip,
            Transcript(words),
            title,
            JSONObject(),
            null,
            emptyMap(),
            document,
        )
        return (graph.awaitCatalogue().imports.import(Uri.fromFile(document)) as ImportOutcome.Created).noteId
    }
}
