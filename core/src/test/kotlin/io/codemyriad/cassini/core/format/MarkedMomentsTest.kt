package io.codemyriad.cassini.core.format

import io.codemyriad.cassini.core.export.ExportTranscript
import io.codemyriad.cassini.core.export.MarkdownCopy
import io.codemyriad.cassini.core.export.MarkdownExport
import io.codemyriad.cassini.core.export.MarkdownNote
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * D116 (D-1289, D-1290) portable marked moments: runs every shared cassini-ux vector (`mark-moment.json`,
 * `marked-moments.opus`, `marked-moments-passthrough.opus`) plus new-document and Markdown-exclusion checks.
 */
class MarkedMomentsTest {
    @get:Rule val folder = TemporaryFolder()

    private val conformance = File(
        System.getProperty("cassini.conformance", "../third_party/cassini-format/spec/conformance")!!,
    )
    private val vendor = File(System.getProperty("cassini.uxVendor", "../third_party/cassini-ux")!!)

    private fun roundTrip(name: String) = File(vendor, "vectors/library-vectors/round-trip/$name")

    private fun okDocument(): File {
        val vector = File(conformance, "opus/016-two-transcripts.opus")
        assertTrue("Missing $vector: run git submodule update --init", vector.isFile)
        return vector.copyTo(File(folder.root, "016.opus"))
    }

    @Test fun passesEverySharedMarkMomentVector() {
        val spec = JSONObject(roundTrip("mark-moment.json").readText())
        assertEquals(MarkedMoments.DEDUPE_WINDOW_MS, spec.getLong("dedupeWindowMs"))

        val markCases = spec.getJSONArray("markCases")
        for (i in 0 until markCases.length()) {
            val c = markCases.getJSONObject(i)
            val name = c.getString("name")
            val existing = MarkedMoments.parseArray(c.getJSONArray("existing"))
            val insert = c.getJSONObject("insert")
            val result = MarkedMoments.mark(
                existing = existing,
                atMs = insert.getLong("atMs"),
                id = insert.getString("id"),
                label = insert.opt("label") as? String,
            )
            assertEquals("markCase $name added", c.getBoolean("expectedAdded"), result.added)
            val expected = MarkedMoments.parseArray(c.getJSONArray("expectedMoments"))
            assertEquals("markCase $name moments", expected, result.moments)
        }

        val normCases = spec.getJSONArray("readerNormalizationCases")
        for (i in 0 until normCases.length()) {
            val c = normCases.getJSONObject(i)
            val name = c.getString("name")
            val input = c.getJSONObject("input")
            val parsed = MarkedMoments.parseArray(JSONArray().put(input)).single()
            val expectedLabel = if (c.isNull("expectedLabel")) null else c.getString("expectedLabel")
            assertEquals("normCase $name label", expectedLabel, parsed.label)
            assertEquals(
                "normCase $name requiresId",
                c.getBoolean("requiresIdAssignmentOnWrite"),
                parsed.id.isEmpty(),
            )
        }

        val removeCases = spec.getJSONArray("removeCases")
        for (i in 0 until removeCases.length()) {
            val c = removeCases.getJSONObject(i)
            val name = c.getString("name")
            val existing = MarkedMoments.parseArray(c.getJSONArray("existing"))
            val actual = MarkedMoments.remove(existing, c.getString("removeId"))
            val expected = MarkedMoments.parseArray(c.getJSONArray("expectedMoments"))
            assertEquals("removeCase $name", expected, actual)
        }
    }

    @Test fun roundTripsMarkedMomentsVectorAndKeepsLegacyNotesAndMarkdownSeparate() {
        val opus = roundTrip("marked-moments.opus")
        val expected = JSONObject(roundTrip("marked-moments.expected.json").readText())
        val expectedMoments = MarkedMoments.parseArray(
            expected.getJSONObject("rebuiltMeetingJson").getJSONArray("moments"),
        )

        val doc = CassiniDocument.read(opus)
        assertEquals(DocumentState.OK, doc.documentState)
        assertEquals(expected.getInt("momentsCount"), doc.markedMoments.size)
        assertEquals(expectedMoments, doc.markedMoments)

        // Rewrite via withMoments and verify everything survives verbatim (including futureMeta and gocassini.com.notes).
        val target = File(folder.root, "roundtrip.opus")
        val rewritten = CassiniDocument.withMoments(opus, doc, doc.markedMoments, target)
        assertEquals(DocumentState.OK, rewritten.documentState)
        assertEquals(expectedMoments, rewritten.markedMoments)

        val ux = rewritten.manifest!!.getJSONObject("x").getJSONObject("codemyriad.io")
        assertFalse("moments never written to passthrough", ux.optJSONObject("passthrough")?.has("moments") == true)
        val rawMoments = ux.getJSONObject("meeting").getJSONArray("moments")
        assertEquals("ios", rawMoments.getJSONObject(2).getJSONObject("futureMeta").getString("source"))
        assertFalse("omitted label stays absent", rawMoments.getJSONObject(1).has("label"))

        // Legacy x["gocassini.com"].notes stays untouched.
        val legacyNotes = rewritten.manifest.getJSONObject("x")
            .getJSONObject("gocassini.com").getJSONArray("notes")
        assertEquals(1, legacyNotes.length())
        assertEquals("Legacy note stays in gocassini.com", legacyNotes.getJSONObject(0).getString("text"))

        // Markdown export keeps marked moments out while exporting legacy notes.
        val sampleWords = listOf(
            Word(speaker = "spk-1", startMs = 0, endMs = 1000, text = "Welcome"),
            Word(speaker = "spk-2", startMs = 4500, endMs = 5500, text = "Marked"),
            Word(speaker = "spk-1", startMs = 14000, endMs = 15000, text = "Ship"),
        )
        val md = MarkdownExport.write(
            ExportTranscript(
                title = rewritten.title,
                durationMs = rewritten.manifest.getJSONObject("meeting").getLong("durationMs"),
                words = sampleWords,
                labels = mapOf("spk-1" to "Sam", "spk-2" to "Robin"),
            ),
            dateLine = "2026-12-08",
            copy = MarkdownCopy(
                speakersLine = "Speakers: %s",
                transcriptHeading = "Transcript",
                notesHeading = "Notes",
                overLine = "over %s",
                speakerList = { it.joinToString(", ") },
            ),
            notes = listOf(MarkdownNote(2000, "Legacy note stays in gocassini.com")),
        )
        assertTrue("legacy note is in Markdown", "Legacy note stays in gocassini.com" in md)
        assertFalse("marked moment label Kickoff excluded from Markdown", "Kickoff" in md)
        assertFalse("marked moment label Action item excluded from Markdown", "Action item" in md)
    }

    @Test fun migratesPreD116PassthroughMomentsOnWrite() {
        val opus = roundTrip("marked-moments-passthrough.opus")
        val expected = JSONObject(roundTrip("marked-moments-passthrough.expected.json").readText())
        val injectedIds = expected.getJSONArray("injectedMomentIds")
        var nextIdx = 0
        val idGen = { injectedIds.getString(nextIdx++) }

        val doc = CassiniDocument.read(opus)
        assertEquals(DocumentState.OK, doc.documentState)
        assertEquals(3, doc.markedMoments.size)
        assertEquals("", doc.markedMoments[0].id)
        assertNull("legacy 'Marked moment' label stripped on read", doc.markedMoments[1].label)
        assertEquals("Follow-up", doc.markedMoments[2].label)

        val migratedFile = File(folder.root, "migrated.opus")
        val migrated = CassiniDocument.withMoments(opus, doc, doc.markedMoments, migratedFile, newId = idGen)
        assertEquals(DocumentState.OK, migrated.documentState)

        val actualUx = migrated.manifest!!.getJSONObject("x").getJSONObject("codemyriad.io")
        val expectedUx = expected.getJSONObject("migratedX")
        assertEquals(expectedUx.getJSONObject("passthrough").toString(), actualUx.getJSONObject("passthrough").toString())
        assertFalse(actualUx.getJSONObject("passthrough").has("moments"))

        val writtenMoments = actualUx.getJSONObject("meeting").getJSONArray("moments")
        val expectedMoments = expectedUx.getJSONObject("meeting").getJSONArray("moments")
        assertEquals(expectedMoments.length(), writtenMoments.length())
        for (i in 0 until expectedMoments.length()) {
            assertEquals(
                "migrated moment $i",
                expectedMoments.getJSONObject(i).toString().length,
                writtenMoments.getJSONObject(i).toString().length,
            )
            assertEquals(expectedMoments.getJSONObject(i).getString("id"), writtenMoments.getJSONObject(i).getString("id"))
            assertEquals(expectedMoments.getJSONObject(i).getLong("atMs"), writtenMoments.getJSONObject(i).getLong("atMs"))
        }
        assertFalse("placeholder label omitted on write", writtenMoments.getJSONObject(1).has("label"))
        assertEquals("legacy-ios", writtenMoments.getJSONObject(0).getJSONObject("futureMeta").getString("origin"))

        // Survives another round trip unchanged.
        val secondFile = File(folder.root, "migrated-2.opus")
        val second = CassiniDocument.withMoments(migratedFile, migrated, migrated.markedMoments, secondFile)
        assertEquals(migrated.markedMoments, second.markedMoments)
    }

    @Test fun createsValidSchemaOneUxOnNewDocumentAndPreservesAbsenceWhenEmpty() {
        val source = okDocument()
        val existing = CassiniDocument.read(source)
        assertEquals(DocumentState.OK, existing.documentState)
        assertTrue(existing.markedMoments.isEmpty())

        // Empty moments on a document without x["codemyriad.io"] must NOT create x["codemyriad.io"].
        val emptyTarget = File(folder.root, "empty.opus")
        val stillEmpty = CassiniDocument.withMoments(source, existing, emptyList(), emptyTarget)
        assertNull(stillEmpty.manifest!!.optJSONObject("x")?.optJSONObject("codemyriad.io"))

        // Adding moments creates a valid schema-1 x["codemyriad.io"].meeting.moments.
        val moment = MarkedMoment(id = "40000000-0000-4000-8000-000000000001", atMs = 2500L)
        val withOneTarget = File(folder.root, "with-one.opus")
        val withOne = CassiniDocument.withMoments(source, existing, listOf(moment), withOneTarget)
        assertEquals(listOf(moment), withOne.markedMoments)
        val ux = withOne.manifest!!.getJSONObject("x").getJSONObject("codemyriad.io")
        assertEquals(1, ux.getInt("schema"))
        assertEquals("Recording", ux.getString("origin"))
        assertTrue(ux.getJSONObject("meeting").has("moments"))

        // Removing all moments removes the moments key (never normalises to []).
        val removedTarget = File(folder.root, "removed.opus")
        val removed = CassiniDocument.withMoments(withOneTarget, withOne, emptyList(), removedTarget)
        assertTrue(removed.markedMoments.isEmpty())
        assertFalse(
            removed.manifest!!.getJSONObject("x").getJSONObject("codemyriad.io")
                .getJSONObject("meeting").has("moments"),
        )
    }

    @Test fun leavesFutureSchemaTwoUxUntouched() {
        val manifest = JSONObject().put(
            "x",
            JSONObject().put("codemyriad.io", JSONObject().put("schema", 2).put("future", "keep")),
        )
        assertTrue(MarkedMoments.of(manifest).isEmpty())
        MarkedMoments.apply(manifest, listOf(MarkedMoment("40000000-0000-4000-8000-000000000002", 1000L)))
        assertEquals(2, manifest.getJSONObject("x").getJSONObject("codemyriad.io").getInt("schema"))
        assertEquals("keep", manifest.getJSONObject("x").getJSONObject("codemyriad.io").getString("future"))
    }
}
