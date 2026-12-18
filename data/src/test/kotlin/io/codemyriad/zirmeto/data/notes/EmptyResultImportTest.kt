package io.codemyriad.zirmeto.data.notes

import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import io.codemyriad.zirmeto.core.asr.CohereFinalProfile
import io.codemyriad.zirmeto.core.format.DocumentState
import io.codemyriad.zirmeto.core.format.MeetingTime
import io.codemyriad.zirmeto.core.format.OggOpus
import io.codemyriad.zirmeto.core.format.Transcript
import io.codemyriad.zirmeto.core.format.WritingDownFacts
import io.codemyriad.zirmeto.core.format.ZirmetoDocument
import io.codemyriad.zirmeto.core.format.ZirmetoPayload
import io.codemyriad.zirmeto.core.format.hasUnfinishedDefault
import io.codemyriad.zirmeto.core.format.markedMoments
import io.codemyriad.zirmeto.core.library.AudioKind
import io.codemyriad.zirmeto.core.library.JobKind
import io.codemyriad.zirmeto.core.library.JobState
import io.codemyriad.zirmeto.core.library.NoteFacts
import io.codemyriad.zirmeto.core.library.NoteStatus
import io.codemyriad.zirmeto.core.library.VariantKind
import io.codemyriad.zirmeto.core.models.TranscriptStyle
import io.codemyriad.zirmeto.data.db.JobEntity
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
        verifyCarriedExport("native-failed")
    }

    @Test fun pendingEditsOnAdoptedExportKeepBoundAlternate() = runTest {
        verifyCarriedExport("adopted-failed")
    }

    @Test fun pendingEditsOnSharedExportKeepBoundAlternate() = runTest {
        verifyCarriedExport("sibling-only")
    }

    private suspend fun verifyCarriedExport(name: String) {
        val id = importCase(cases.getValue(name))
        val before = h.document(id).readBytes()
        val plain = folder.newFile("plain.opus")
        assertTrue(h.documents.exportCopy(id, Uri.fromFile(plain)) is ExportOutcome.Saved)
        assertArrayEquals(before, h.document(id).readBytes())
        verifyCarriedAlternate(ZirmetoDocument.read(plain), name)

        // A paused job keeps edits pending in Room. Staging rewrites the manifest once per edit.
        h.db.jobs().insert(JobEntity(id, 1, JobKind.TRANSCRIBE_AGAIN, JobState.PAUSED, enqueuedAt = 1, updatedAt = 1))
        val start = "2026-11-23T14:36:00+01:00"
        assertEquals(RenameOutcome.Renamed, h.notes.rename(id, "Quarterly review"))
        assertTrue(h.notes.setStartedAt(id, start))
        assertTrue(h.notes.markMoment(id, 2_500L))
        h.awaitBackground()
        val out = folder.newFile("copy.opus")
        assertTrue(h.documents.exportCopy(id, Uri.fromFile(out)) is ExportOutcome.Saved)
        assertArrayEquals(before, h.document(id).readBytes())
        val copy = ZirmetoDocument.read(out)
        assertEquals("Quarterly review", copy.title)
        assertEquals(MeetingTime(MeetingTime.STARTED, start), copy.meetingTime)
        assertEquals(listOf(2_500L), copy.markedMoments.map { it.atMs })
        verifyCarriedAlternate(copy, name)
    }

    private fun verifyCarriedAlternate(copy: ZirmetoDocument, name: String) {
        assertEquals(DocumentState.OK, copy.documentState)
        assertEquals("t1", copy.defaultId)
        assertNull(copy.transcriptStyle("t1"))
        val x = checkNotNull(copy.manifest).getJSONObject("x")
        if (name == "sibling-only") {
            assertEquals(TranscriptStyle.VERBATIM, copy.transcriptStyle("t2"))
        } else {
            val meeting = x.getJSONObject("codemyriad.io").getJSONObject("meeting")
            assertEquals("failed", meeting.getJSONObject("transcript").getString("status"))
            assertEquals(emptySet<String>(), copy.completedEmptyIds)
        }
        val claims = x.getJSONObject(if (name == "native-failed") "codemyriad.io" else "gocassini.com")
        val writing = if (name == "native-failed") {
            claims.getJSONObject("meeting").getJSONObject("recordingDetails").getJSONObject("writingDown")
        } else {
            claims.optJSONObject("recordingDetails")?.optJSONObject("writingDown")
        }
        assertFalse(writing?.has("transcriptStyle") == true)
        assertFalse(writing?.has("transcriptId") == true)
        assertFalse(claims.getJSONObject("transcriptStyles").has("t1"))
        assertFalse(claims.getJSONObject("transcriptStylePayloads").has("t1"))
        val hash = copy.selected("t2")!!.descriptor.getJSONObject("payloadRef").getString("sha256")
        assertEquals("verbatim", claims.getJSONObject("transcriptStyles").getString("t2"))
        assertEquals(hash, claims.getJSONObject("transcriptStylePayloads").getString("t2"))
    }

    @Test fun selectingAnotherVersionBeforeRenameAndRetryKeepsItsVerifiedStyle() = runTest {
        for (case in listOf("native-failed", "adopted-failed")) {
            val id = importCase(cases.getValue(case))
            val original = h.document(id).readBytes()
            assertTrue(h.notes.selectVariant(id, "t2"))
            assertArrayEquals(original, h.document(id).readBytes())
            assertEquals("t2", h.row(id).selectedVariant)
            assertEquals(RenameOutcome.Renamed, h.notes.rename(id, "Still working"))
            h.awaitBackground()
            assertEquals("t2", h.row(id).selectedVariant)
            val retried = finishSilentRetry(id)
            assertEquals(TranscriptStyle.CLEAN, retried.transcriptStyle())
            assertEquals(TranscriptStyle.VERBATIM, retried.transcriptStyle("t2"))
            assertNull(retried.transcriptStyle("t1"))
            verifyCarriedAlternate(h.readFile(id), case)

            val renamed = h.document(id).readBytes()
            assertTrue(h.notes.selectVariant(id, "t1"))
            assertArrayEquals(renamed, h.document(id).readBytes())
            assertEquals("t1", h.row(id).selectedVariant)
            verifyCarriedAlternate(h.readFile(id), case)
            assertEquals(TranscriptStyle.VERBATIM, finishSilentRetry(id).transcriptStyle("t2"))
        }
    }

    private suspend fun finishSilentRetry(id: String): ZirmetoDocument {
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
        return ZirmetoDocument.read(bytes)
    }

    @Test fun ordinaryRenameOfUnfinishedRecordingKeepsBoundAlternateHidden() = runTest {
        val id = importCase(cases.getValue("native-failed"))
        assertEquals(RenameOutcome.Renamed, h.notes.rename(id, "New name"))
        h.awaitBackground()
        val renamed = h.readFile(id)
        assertEquals("New name", renamed.title)
        verifyCarriedAlternate(renamed, "native-failed")
        assertTrue(h.notes.library().first().single().placeholder)
        assertNull(h.db.jobs().job(id))
    }

    @Test fun ordinaryRenameNeverRebindsAStaleAlternate() = runTest {
        val failed = JSONObject(cases.getValue("native-failed").toString())
        failed.getJSONObject("x").getJSONObject("codemyriad.io")
            .getJSONObject("transcriptStylePayloads").put("t2", "0".repeat(64))
        val id = importCase(failed)
        assertEquals(RenameOutcome.Renamed, h.notes.rename(id, "New name"))
        h.awaitBackground()
        val renamed = h.readFile(id)
        assertEquals("New name", renamed.title)
        val native = checkNotNull(renamed.manifest).getJSONObject("x").getJSONObject("codemyriad.io")
        assertFalse(native.has("transcriptStyles"))
        assertFalse(native.has("transcriptStylePayloads"))
    }

    @Test fun aSpokenAlternateKeepsTheOrdinaryMixedDocumentRules() {
        for (name in listOf("native-failed", "adopted-failed")) {
            val case = JSONObject(cases.getValue(name).toString())
            val source = folder.newFile().apply { writeBytes(sample(case, spokenAlternate = true)) }
            val original = ZirmetoDocument.read(source)
            val renamed = ZirmetoDocument.retitle(source, original, "New name", folder.newFile())
            assertNull(renamed.completedEmptyIds)
            assertFalse(renamed.hasStalePlaceholderStyle)
            assertFalse(renamed.hasUnfinishedDefault)
            assertTrue(renamed.selected("t1")!!.transcript!!.words.isEmpty())
            assertEquals(1, renamed.selected("t2")!!.transcript!!.words.size)
            assertEquals(TranscriptStyle.CLEAN, renamed.transcriptStyle("t1"))
            assertEquals(TranscriptStyle.VERBATIM, renamed.transcriptStyle("t2"))
        }
    }

    @Test fun successfulStyledRetryPreservesTheAlternateButNotTheFailedDefault() = runTest {
        for (status in listOf("failed", "queued", "running")) verifyCompletedRetry(status)
        verifyCompletedRetry("failed", "adopted-failed")
    }

    private suspend fun verifyCompletedRetry(status: String, fixture: String = "native-failed") {
        val failed = JSONObject(cases.getValue(fixture).toString())
        failed.put("id", "retry-$fixture-$status")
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
        val document = finishSilentRetry(id)
        assertFalse(document.hasUnfinishedDefault)
        assertEquals(TranscriptStyle.CLEAN, document.transcriptStyle())
        assertEquals(setOf(document.defaultId, "t2"), document.completedEmptyIds)
        assertEquals(TranscriptStyle.VERBATIM, document.transcriptStyle("t2"))
        assertNull(document.transcriptStyle("t1"))
        val x = checkNotNull(document.manifest).getJSONObject("x")
        val library = x.getJSONObject("codemyriad.io")
        assertFalse(library.getJSONObject("transcriptStyles").has("t1"))
        assertFalse(library.getJSONObject("transcriptStylePayloads").has("t1"))
        assertFalse(x.optJSONObject("gocassini.com")?.has("transcriptStyles") == true)
        assertFalse(x.optJSONObject("gocassini.com")?.has("transcriptStylePayloads") == true)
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

    /** Use the exact shared bytes unless the mixed-body test supplies a spoken alternate. */
    private fun sample(case: JSONObject, spokenAlternate: Boolean = false): ByteArray {
        val alternate = if (spokenAlternate) {
            transcript("Words").copy(language = "und")
        } else {
            Transcript(emptyList(), "und")
        }
        val audio = documentBytes(alternate, case.getString("id"))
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
            val spoken = spokenAlternate && id == "t2"
            val payload = if (spoken) alternate.json() else body
            val (ref, fields) = ZirmetoPayload.encode(prefix, ZirmetoPayload.WORD_MIME, payload)
            if (spoken) {
                val x = case.getJSONObject("x")
                val domain = x.optJSONObject("gocassini.com") ?: x.getJSONObject("codemyriad.io")
                domain.getJSONObject("transcriptStylePayloads").put(id, ref.getString("sha256"))
            } else {
                assertEquals(case.getJSONObject("payloads").getString(id), ref.getString("sha256"))
            }
            tags += fields
            val descriptor = JSONObject(seed.variants.single().descriptor.toString())
                .put("wordCount", if (spoken) 1 else 0)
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
