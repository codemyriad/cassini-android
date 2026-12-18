package io.codemyriad.zirmeto.data.notes

import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import io.codemyriad.zirmeto.core.asr.CohereFinalProfile
import io.codemyriad.zirmeto.core.format.DocumentState
import io.codemyriad.zirmeto.core.format.OggOpus
import io.codemyriad.zirmeto.core.format.Transcript
import io.codemyriad.zirmeto.core.format.WritingDownFacts
import io.codemyriad.zirmeto.core.format.ZirmetoDocument
import io.codemyriad.zirmeto.core.format.ZirmetoPayload
import io.codemyriad.zirmeto.core.library.AudioKind
import io.codemyriad.zirmeto.core.library.NoteFacts
import io.codemyriad.zirmeto.core.library.NoteStatus
import io.codemyriad.zirmeto.core.library.VariantKind
import io.codemyriad.zirmeto.core.models.TranscriptStyle
import io.codemyriad.zirmeto.data.db.NoteCache
import io.codemyriad.zirmeto.data.db.offMain
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayOutputStream
import java.io.File

/** D127 over verified audio, two identical words bodies and the real import, selection and cache paths. */
@RunWith(RobolectricTestRunner::class)
class EmptyResultImportTest {
    @get:Rule val folder = TemporaryFolder()
    private lateinit var h: NotesHarness

    @Before fun setUp() {
        h = NotesHarness(folder)
    }

    @After fun tearDown() = h.close()

    private val cases by lazy {
        val policy = File(checkNotNull(System.getProperty("zirmeto.coherePolicy")))
        val rows = JSONObject(policy.readText()).getJSONArray("emptyResultCases")
        (0 until rows.length()).map(rows::getJSONObject).associateBy { it.getString("id") }
    }

    private suspend fun importCase(case: JSONObject): String {
        val label = case.getString("id")
        val file = folder.newFile("$label.opus").apply { writeBytes(sample(case)) }
        val resolver = ApplicationProvider.getApplicationContext<android.content.Context>().contentResolver
        val source = ImportSource.of(resolver)
        val importer = ImportRepository(h.db, h.paths, h.dispatchers, h.locks, h.documents, source, FakeProbe())
        val outcome = importer.import(Uri.fromFile(file))
        assertTrue("$label $outcome", outcome is ImportOutcome.Created)
        val id = (outcome as ImportOutcome.Created).noteId
        assertEquals(AudioKind.DOCUMENT, h.row(id).audioKind)
        assertEquals(label, DocumentState.OK, h.row(id).documentState)
        assertNull(h.db.jobs().job(id))
        return id
    }

    @Test fun everyEmptyResultCaseSurvivesImportSelectionAndReopen() = runTest {
        assertEquals(17, cases.size)
        for ((label, case) in cases) {
            val id = importCase(case)
            val selected = case.getString("selectedId")
            val initial = h.readFile(id)
            val expected = case.getJSONObject("expected")
            val expectedStyle = expected.opt("style") as? String
            assertEquals(case.getString("defaultId"), initial.defaultId)
            assertEquals(label, expectedStyle, initial.transcriptStyle(selected)?.wire)
            if (selected != initial.defaultId) assertTrue(h.notes.selectVariant(id, selected))
            h.restart()
            assertEquals(RefreshOutcome.Fresh, h.notes.refreshIfStale(id))
            val variants = h.db.cache().variants(id)
            assertEquals(2, variants.size)
            assertTrue(variants.all { it.readable && it.wordCount == 0 })
            val row = h.notes.library().first().single { it.id == id }
            assertEquals(selected, row.selectedVariant)
            val document = checkNotNull(h.documents.read(id))
            assertEquals(label, expectedStyle, document.transcriptStyle(selected)?.wire)
            val state = NoteStatus.of(NoteFacts(row.audioKind, row.documentState, placeholder = row.placeholder))
            val completed = expected.getString("state") == "completedNoSpeech"
            assertEquals(label, if (completed) NoteStatus.TRANSCRIBED else NoteStatus.AUDIO_ONLY, state)
            assertEquals(label, !completed, row.placeholder)
            assertNull(h.db.jobs().job(id))
        }
        assertTrue(h.documents.refreshInvalidatedMetadata().isEmpty())
    }

    @Test fun anOldImportedEmptyCacheIsReclassifiedOnce() = runTest {
        val id = importCase(cases.getValue("native-unbound"))
        val old = h.db.cache().variants(id).map { it.copy(kind = VariantKind.TRANSCRIBED) }
        h.db.cache().replaceCache(NoteCache(h.row(id), old, emptyList(), emptyList(), ""))
        h.restart()
        assertEquals(listOf(id), h.documents.refreshInvalidatedMetadata())
        assertTrue(h.notes.library().first().single().placeholder)
        assertTrue(h.documents.refreshInvalidatedMetadata().isEmpty())
        assertNull(h.db.jobs().job(id))
    }

    @Test fun aBoundAlternateNeverCompletesItsEmptySibling() = runTest {
        val id = importCase(cases.getValue("sibling-only"))
        assertTrue(h.notes.library().first().single().placeholder)
        assertTrue(h.notes.selectVariant(id, "t2"))
        assertFalse(h.notes.library().first().single().placeholder)
        assertEquals(TranscriptStyle.VERBATIM, h.readFile(id).transcriptStyle())
        assertTrue(h.notes.selectVariant(id, "t1"))
        h.restart()
        assertTrue(h.notes.library().first().single().placeholder)
        assertNull(h.readFile(id).transcriptStyle())
        assertEquals(TranscriptStyle.VERBATIM, h.readFile(id).transcriptStyle("t2"))
        assertNull(h.db.jobs().job(id))
    }

    @Test fun aBrokenBodyIsNotAnEmptyResultOrAPendingRecording() {
        val audio = sample(cases.getValue("native-bound"))
        val tags = ZirmetoDocument.read(audio).comments.map {
            if (it.startsWith("CASSINI_TX_T1_PAYLOAD_000=")) it.substringBefore('=') + "=invalid" else it
        }
        val damaged = ByteArrayOutputStream().apply {
            OggOpus.rewrite(audio.inputStream(), ZirmetoDocument.tagsPacket(tags), this)
        }
        val document = ZirmetoDocument.read(damaged.toByteArray())
        assertTrue(document.selected("t1")?.error != null)
        assertNull(document.completedEmptyIds)
        assertFalse(document.hasStalePlaceholderStyle)
    }

    @Test fun exportingAnUnfinishedDefaultStripsOnlyItsStyleFromTheCopy() = runTest {
        val id = importCase(cases.getValue("native-failed"))
        val before = h.document(id).readBytes()
        val out = folder.newFile("export.opus")
        assertTrue(h.documents.exportCopy(id, Uri.fromFile(out)) is ExportOutcome.Saved)
        assertArrayEquals(before, h.document(id).readBytes())
        val copy = ZirmetoDocument.read(out)
        assertEquals(DocumentState.OK, copy.documentState)
        val library = checkNotNull(copy.manifest).getJSONObject("x").getJSONObject("codemyriad.io")
        val meeting = library.getJSONObject("meeting")
        val writing = meeting.getJSONObject("recordingDetails").getJSONObject("writingDown")
        assertEquals("failed", meeting.getJSONObject("transcript").getString("status"))
        assertFalse(writing.has("transcriptId"))
        assertFalse(writing.has("transcriptStyle"))
        assertFalse(library.getJSONObject("transcriptStyles").has("t1"))
        assertFalse(library.getJSONObject("transcriptStylePayloads").has("t1"))
        assertEquals("verbatim", library.getJSONObject("transcriptStyles").getString("t2"))
        val hash = copy.selected("t2")!!.descriptor.getJSONObject("payloadRef").getString("sha256")
        assertEquals(hash, library.getJSONObject("transcriptStylePayloads").getString("t2"))
    }

    @Test fun successfulStyledRetryRecordsOnlyTheNewResult() = runTest {
        for (status in listOf("failed", "queued", "running")) verifyCompletedRetry(status)
    }

    private suspend fun verifyCompletedRetry(status: String) {
        val failed = JSONObject(cases.getValue("native-failed").toString())
        failed.put("id", "retry-$status")
        val original = failed.getJSONObject("x").getJSONObject("codemyriad.io")
        original.put("sessionId", "8b7d3c2e-5f1a-4c9e-9a6b-1d2e3f4a5b6c")
        original.put("origin", "Recording").put("revision", 7).put("namePrefix", "2026-10-30--18.02-")
        val previous = original.getJSONObject("meeting")
        previous.put("version", 1).put("titleSource", "user").put("speakers", JSONArray())
        previous.put("quoteOverride", JSONObject.NULL).put("received", JSONObject.NULL)
        previous.getJSONObject("transcript").put("status", status).put("reference", JSONObject.NULL)
        val error = JSONObject().put("id", "transcribe-failed").put("action", "Try again")
        previous.put("error", if (status == "failed") error else JSONObject.NULL)
        previous.put("etaMinutes", if (status == "failed") JSONObject.NULL else 3)
        previous.put("title", "Keep this title")
        val id = importCase(failed)
        val bytes = ZirmetoDocument.create(
            h.document(id).readBytes(),
            Transcript(emptyList()),
            "Retry",
            JSONObject().put("engine", "Cohere"),
            h.readFile(id),
            writingDown = WritingDownFacts(
                50,
                false,
                CohereFinalProfile.VAD_FINAL,
                false,
                0,
                transcriptStyle = TranscriptStyle.CLEAN,
            ),
        )
        val document = ZirmetoDocument.read(bytes)
        assertEquals(TranscriptStyle.CLEAN, document.transcriptStyle())
        assertEquals(setOf(document.defaultId), document.completedEmptyIds)
        val library = checkNotNull(document.manifest).getJSONObject("x").getJSONObject("codemyriad.io")
        val meeting = library.getJSONObject("meeting")
        assertEquals("done", meeting.getJSONObject("transcript").getString("status"))
        assertEquals(JSONObject.NULL, meeting.get("error"))
        assertEquals(JSONObject.NULL, meeting.get("etaMinutes"))
        assertEquals("Keep this title", meeting.getString("title"))
        val saved = checkNotNull(h.readFile(id).manifest).getJSONObject("x").getJSONObject("codemyriad.io")
        val source = saved.getJSONObject("meeting")
        assertEquals(status, source.getJSONObject("transcript").getString("status"))
        if (status == "failed") {
            assertEquals("transcribe-failed", source.getJSONObject("error").getString("id"))
        } else {
            assertEquals(3, source.getInt("etaMinutes"))
        }
    }

    @Test fun aLocalUnstyledCompletionSurvivesRenameAndVersionSelectionButNotAnExternalReplacement() = runTest {
        val id = importCase(cases.getValue("no-evidence"))
        val source = h.readFile(id)
        val body = Transcript(emptyList())
        val step = JSONObject().put("engine", "Parakeet")
        val sealed = offMain {
            h.documents.sealBlocking(id, h.document(id), body, source.title, step, source, emptyMap())
        }
        assertEquals(AdoptOutcome.Adopted(DocumentState.OK), h.notes.adoptSealed(id))
        h.notes.rename(id, "Silence")
        h.awaitBackground()
        h.restart()
        assertFalse(h.notes.library().first().single().placeholder)
        assertTrue(h.notes.selectVariant(id, "t1"))
        assertTrue(h.notes.library().first().single().placeholder)
        assertTrue(h.notes.selectVariant(id, checkNotNull(sealed.defaultId)))
        assertFalse(h.notes.library().first().single().placeholder)
        val other = folder.newFile("replacement.opus")
        ZirmetoDocument.retitle(h.document(id), h.readFile(id), "Different file", other)
        other.copyTo(h.document(id), overwrite = true)
        h.notes.refreshIfStale(id)
        assertTrue(h.notes.library().first().single().placeholder)
    }

    /** Replace the seed's body tags with the exact t1 and t2 bytes from the shared policy. */
    private fun sample(case: JSONObject): ByteArray {
        val audio = documentBytes(Transcript(emptyList(), "und"), case.getString("id"))
        val seed = ZirmetoDocument.read(audio)
        val manifest = checkNotNull(seed.manifest)
        val descriptors = JSONArray()
        val tags = seed.comments.filterNot {
            (it.startsWith("CASSINI_PAYLOAD_") && !it.startsWith("CASSINI_PAYLOAD_SCHEMA=")) ||
                it.startsWith("CASSINI_TX_") || it.startsWith("CASSINI_TRANSCRIPT_")
        }.toMutableList()
        val default = case.getString("defaultId")
        tags += "CASSINI_TRANSCRIPT_IDS=t1,t2"
        tags += "CASSINI_TRANSCRIPT_DEFAULT=$default"
        val speech = JSONObject()
        val body = """{"format":"cassini.words.v1","language":"und","wordCount":0,"items":[]}"""
        for (id in listOf("t1", "t2")) {
            val prefix = "CASSINI_TX_${id.uppercase()}_PAYLOAD_"
            val (ref, fields) = ZirmetoPayload.encode(prefix, ZirmetoPayload.WORD_MIME, body)
            assertEquals(case.getJSONObject("payloads").getString(id), ref.getString("sha256"))
            tags += fields
            val descriptor = JSONObject(seed.variants.single().descriptor.toString())
                .put("id", id).put("default", id == default).put("payloadRef", ref)
            descriptors.put(descriptor)
            speech.put(id, JSONObject().put("engine", "unavailable-off-device"))
        }
        manifest.getJSONObject("provenance").put("speechToText", speech)
        manifest.put("x", case.getJSONObject("x")).put("transcripts", descriptors)
        tags += ZirmetoPayload.encode("CASSINI_PAYLOAD_", ZirmetoPayload.MIME, manifest.toString()).second
        return ByteArrayOutputStream().apply {
            OggOpus.rewrite(audio.inputStream(), ZirmetoDocument.tagsPacket(tags), this)
        }.toByteArray()
    }
}
