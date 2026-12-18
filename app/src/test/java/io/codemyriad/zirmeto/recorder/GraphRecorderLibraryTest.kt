package io.codemyriad.zirmeto.recorder

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.codemyriad.zirmeto.AppGraph
import io.codemyriad.zirmeto.core.asr.CohereFinalProfile
import io.codemyriad.zirmeto.core.format.OggOpus
import io.codemyriad.zirmeto.core.format.Transcript
import io.codemyriad.zirmeto.core.format.Word
import io.codemyriad.zirmeto.core.format.WritingDownFacts
import io.codemyriad.zirmeto.core.format.ZirmetoDocument
import io.codemyriad.zirmeto.core.library.JobState
import io.codemyriad.zirmeto.core.models.TranscriptStyle
import io.codemyriad.zirmeto.data.AppPaths
import io.codemyriad.zirmeto.data.ZirmetoDispatchers
import io.codemyriad.zirmeto.data.db.NoteCache
import io.codemyriad.zirmeto.data.models.ModelFetcher
import io.codemyriad.zirmeto.data.notes.recordingTime
import io.codemyriad.zirmeto.testing.NoUncaughtCoroutines
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant

/** The library port of the recorder sync over a real graph: import, the consent wait, and no transcript yet. */
@RunWith(RobolectricTestRunner::class)
class GraphRecorderLibraryTest {
    @get:Rule(order = Int.MIN_VALUE)
    val uncaught = NoUncaughtCoroutines()

    @get:Rule val folder = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var graph: AppGraph

    @After fun tearDown() = graph.close()

    @Test fun aDownloadedWavBecomesANoteThatWaitsForModelConsent() = runBlocking {
        val paths = AppPaths(folder.newFolder(), folder.newFolder(), modelRoot = folder.newFolder())
        graph = AppGraph(
            context,
            AppGraph.Config(
                paths = paths,
                dispatchers = ZirmetoDispatchers(Dispatchers.IO, Dispatchers.Default, Dispatchers.Unconfined),
                fetcher = ModelFetcher { _, _, _ -> fail("No model is fetched in this test") },
                network = { false },
            ),
        )
        val library = GraphRecorderLibrary(graph) { "Speaker $it" }
        val wav = File(folder.newFolder(), "REC_0001.wav.part").apply { writeBytes(wav(16_000)) }

        val created = withTimeout(TIMEOUT_MS) { library.import(wav, "REC_0001.wav") }
        assertTrue(created is LibraryImport.Created)
        val noteId = (created as LibraryImport.Created).noteId
        val notes = graph.awaitCatalogue().notes
        assertEquals("REC_0001", notes.note(noteId).first()!!.note.title)
        assertEquals(LibraryImport.Existing(noteId), library.import(wav, "REC_0001.wav"))

        // No transcript and no job yet: a sync that found the note again asks for the transcription.
        assertTrue(library.needsTranscription(noteId))
        library.transcribe(noteId)
        assertEquals(JobState.NEEDS_CONSENT, graph.awaitCatalogue().jobs.job(noteId)?.state)
        // A job exists now: no second request.
        assertFalse(library.needsTranscription(noteId))
        assertFalse(library.needsTranscription("missing"))
        assertEquals(emptyMap<String, RecorderTranscript>(), library.transcripts(listOf(noteId, "missing")))
    }

    @Test fun transcriptsRefreshDroppedWordCacheAndFallBackToAReadableVariant() = runBlocking {
        val paths = AppPaths(folder.newFolder(), folder.newFolder(), modelRoot = folder.newFolder())
        graph = AppGraph(
            context,
            AppGraph.Config(
                paths = paths,
                dispatchers = ZirmetoDispatchers(Dispatchers.IO, Dispatchers.Default, Dispatchers.Unconfined),
                fetcher = ModelFetcher { _, _, _ -> fail("No model is fetched in this test") },
                network = { false },
            ),
        )
        val library = GraphRecorderLibrary(graph) { "Speaker $it" }
        val opus = sealedDocument("Standup", listOf("Hello", "world"))
        val imported = withTimeout(TIMEOUT_MS) { library.import(opus, "Standup.opus") } as LibraryImport.Created
        val noteId = imported.noteId

        // Evicting the cached word rows must re-derive them from document.opus instead of producing an empty CWX.
        val cache = graph.awaitCatalogue().database.cache()
        cache.dropWords(noteId)
        val refreshed = library.transcripts(listOf(noteId)).getValue(noteId)
        assertEquals(listOf("Hello", "world"), refreshed.cwx.words.map { it.text })

        // If selectedVariant names an unreadable variant (and no variant is marked default), fall back to the first
        // readable variant, matching NoteRepository.selectedVariant.
        val details = graph.awaitCatalogue().notes.note(noteId).first()!!
        val good = details.variants.single().copy(isDefault = false, ordinal = 1)
        val unreadable = good.copy(variantId = "broken", ordinal = 0, readable = false, isDefault = false)
        val words = cache.words(noteId, good.variantId)
        cache.replaceCache(
            NoteCache(
                note = details.note.copy(selectedVariant = "broken"),
                variants = listOf(unreadable, good),
                speakers = details.speakers,
                words = words,
                body = "Hello world",
            ),
        )
        val fallback = library.transcripts(listOf(noteId)).getValue(noteId)
        assertEquals(good.variantId, fallback.variantId)
        assertEquals(listOf("Hello", "world"), fallback.cwx.words.map { it.text })
    }

    @Test fun aTranscriptWithoutWordsProducesAZeroWordSidecarAndPushes() = runBlocking {
        val paths = AppPaths(folder.newFolder(), folder.newFolder(), modelRoot = folder.newFolder())
        graph = AppGraph(
            context,
            AppGraph.Config(
                paths = paths,
                dispatchers = ZirmetoDispatchers(Dispatchers.IO, Dispatchers.Default, Dispatchers.Unconfined),
                fetcher = ModelFetcher { _, _, _ -> fail("No model is fetched in this test") },
                network = { false },
            ),
        )
        val library = GraphRecorderLibrary(graph) { "Speaker $it" }
        // A silent recording whose transcription finished with no words: encodes a 0-word CWX1 sidecar ("No speech").
        val opus = sealedDocument("REC_0031", emptyList(), TranscriptStyle.CLEAN)
        val noteId = (withTimeout(TIMEOUT_MS) { library.import(opus, "REC_0031.opus") } as LibraryImport.Created).noteId

        val noSpeech = library.transcripts(listOf(noteId)).getValue(noteId)
        assertTrue(noSpeech.cwx.words.isEmpty())
        assertTrue(noSpeech.cwx.speakers.isEmpty())
        assertFalse(library.needsTranscription(noteId))
        val row = graph.awaitCatalogue().notes.library().first().single { it.id == noteId }
        val info = RecorderNotes.info(row)
        assertEquals(NoteSyncInfo("REC_0031", null, transcribed = false, noSpeech = true), info)
        assertEquals(setOf(noteId), RecorderNotes.pushable(mapOf(noteId to info)))

        val placeholder = sealedDocument("Awaiting", emptyList())
        val pending = (library.import(placeholder, "Awaiting.opus") as LibraryImport.Created).noteId
        val pendingRow = graph.awaitCatalogue().notes.library().first().single { it.id == pending }
        val pendingInfo = RecorderNotes.info(pendingRow)
        assertEquals(NoteSyncInfo("Awaiting", null, transcribed = false, noSpeech = false), pendingInfo)
        assertTrue(RecorderNotes.pushable(mapOf(pending to pendingInfo)).isEmpty())
        assertTrue(library.transcripts(listOf(pending)).isEmpty())
        assertFalse(library.needsTranscription(pending))
    }

    @Test fun aSilentDefaultDoesNotSendAnEarlierVersionsWordsToTheRecorder() = runBlocking {
        val paths = AppPaths(folder.newFolder(), folder.newFolder(), modelRoot = folder.newFolder())
        graph = AppGraph(
            context,
            AppGraph.Config(
                paths = paths,
                dispatchers = ZirmetoDispatchers(Dispatchers.IO, Dispatchers.Default, Dispatchers.Unconfined),
                fetcher = ModelFetcher { _, _, _ -> fail("No model is fetched in this test") },
                network = { false },
            ),
        )
        val library = GraphRecorderLibrary(graph) { "Speaker $it" }
        val opus = sealedDocument("REC_0032", listOf("Earlier"))
        val previous = ZirmetoDocument.read(opus)
        val empty = ZirmetoDocument.create(
            opus.readBytes(),
            Transcript(emptyList()),
            "REC_0032",
            JSONObject().put("engine", "Cohere"),
            previous,
            writingDown = WritingDownFacts(
                wallDurationMs = 50,
                resumed = false,
                recognitionProfile = CohereFinalProfile.VAD_FINAL,
                diarizationRan = false,
                speakersFound = 0,
                transcriptStyle = TranscriptStyle.CLEAN,
            ),
        )
        opus.writeBytes(empty)
        val current = ZirmetoDocument.read(opus)
        assertEquals(TranscriptStyle.CLEAN, current.transcriptStyle())
        val imported = withTimeout(TIMEOUT_MS) { library.import(opus, "REC_0032.opus") } as LibraryImport.Created
        val id = imported.noteId
        val notes = graph.awaitCatalogue().notes
        assertNull(notes.note(id).first()!!.note.selectedVariant)
        assertFalse(library.needsTranscription(id))
        val shown = library.transcripts(listOf(id)).getValue(id)
        assertEquals(current.defaultId, shown.variantId)
        assertTrue(shown.cwx.words.isEmpty())
        assertTrue(notes.selectVariant(id, checkNotNull(previous.defaultId)))
        val earlier = library.transcripts(listOf(id)).getValue(id)
        assertEquals(listOf("Earlier"), earlier.cwx.words.map { it.text })
    }

    @Test fun setRecordingStartIfAbsentPopulatesDateUnknownNoteWithoutOverwritingExistingStart() = runBlocking {
        val paths = AppPaths(folder.newFolder(), folder.newFolder(), modelRoot = folder.newFolder())
        graph = AppGraph(
            context,
            AppGraph.Config(
                paths = paths,
                dispatchers = ZirmetoDispatchers(Dispatchers.IO, Dispatchers.Default, Dispatchers.Unconfined),
                fetcher = ModelFetcher { _, _, _ -> fail("No model is fetched in this test") },
                network = { false },
            ),
        )
        val library = GraphRecorderLibrary(graph) { "Speaker $it" }
        val wav = File(folder.newFolder(), "REC_0001.wav.part").apply { writeBytes(wav(16_000)) }
        val created = withTimeout(TIMEOUT_MS) { library.import(wav, "REC_0001.wav") } as LibraryImport.Created
        val noteId = created.noteId

        val initialRow = graph.awaitCatalogue().notes.library().first().single { it.id == noteId }
        assertNull(initialRow.recordingTime())

        library.setRecordingStartIfAbsent(noteId, "2026-11-25T09:15:44+01:00")
        val updatedRow = graph.awaitCatalogue().notes.library().first().single { it.id == noteId }
        assertEquals("2026-11-25T09:15:44+01:00", updatedRow.startedAt)
        assertNotNull(updatedRow.recordingTime())

        library.setRecordingStartIfAbsent(noteId, "2026-11-26T12:00:00+01:00")
        val preservedRow = graph.awaitCatalogue().notes.library().first().single { it.id == noteId }
        assertEquals("2026-11-25T09:15:44+01:00", preservedRow.startedAt)
    }

    private fun sealedDocument(title: String, words: List<String>, style: TranscriptStyle? = null): File {
        val dir = folder.newFolder()
        val raw = File(dir, "raw.opus")
        val head = "OpusHead".toByteArray() + byteArrayOf(1, 1, 0x38, 1, -128, -69, 0, 0, 0, 0, 0)
        val tags = ZirmetoDocument.tagsPacket(listOf("ENCODER=test"))
        val packets = (0 until 8).map { idx -> byteArrayOf(0xF8.toByte(), idx.toByte(), 1) }
        raw.writeBytes(OggOpus.mux(OggOpus.Stream(head, tags, packets, 8 * 960L, true), tags, 0xCA55))
        val out = File(dir, "sealed.opus")
        val transcript = Transcript(words.mapIndexed { idx, w -> Word("S1", idx * 400L, idx * 400L + 300L, w) })
        ZirmetoDocument.create(
            raw,
            transcript,
            title,
            JSONObject().put("engine", "test"),
            null,
            mapOf("S1" to "Ada"),
            out,
            createdAtUtc = Instant.parse("2026-11-25T10:00:00Z"),
            writingDown = style?.let {
                WritingDownFacts(50, false, CohereFinalProfile.VAD_FINAL, false, 0, transcriptStyle = it)
            },
        )
        return out
    }

    /** A 16 kHz mono 16-bit PCM WAV of [samples] samples of a quiet tone. */
    private fun wav(samples: Int): ByteArray {
        val data = samples * 2
        val buffer = ByteBuffer.allocate(44 + data).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put("RIFF".toByteArray()).putInt(36 + data).put("WAVE".toByteArray())
        buffer.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(16_000).putInt(32_000)
            .putShort(2).putShort(16)
        buffer.put("data".toByteArray()).putInt(data)
        repeat(samples) { buffer.putShort(((it % 32) * 100).toShort()) }
        return buffer.array()
    }

    private companion object {
        const val TIMEOUT_MS = 20_000L
    }
}
