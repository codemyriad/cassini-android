package io.codemyriad.zirmeto.core.format

import io.codemyriad.zirmeto.core.asr.CohereFinalProfile
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RecordingDetailsTest {
    @Test fun sharedPortableCasesRefreshOnlyAuthoritativeStyles() {
        val root = File(System.getProperty("zirmeto.uxVendor", "../third_party/zirmeto-ux")!!)
        val cases = JSONObject(File(root, "vectors/transcription-parity/cohere-policy-vectors.json").readText())
            .getJSONArray("portableCases")
        for (index in 0 until cases.length()) {
            val case = cases.getJSONObject(index)
            val expected = case.getJSONObject("expected")
            val ids = expected.keys().asSequence().toList()
            val details = JSONObject().put("writingDown", case.getJSONObject("writingDown"))
            val domain = JSONObject().put("schema", 1).put("transcriptStyles", case.optJSONObject("transcriptStyles"))
                .put("meeting", JSONObject().put("recordingDetails", details))
            val descriptors = ids.map {
                JSONObject().put("id", it).put("payloadRef", JSONObject().put("sha256", "a".repeat(64)))
            }
            val manifest = JSONObject().put("x", JSONObject().put("codemyriad.io", domain))
                .put("transcripts", JSONArray(descriptors))
            var current = case.getString("defaultId")
            for (next in listOf(current) + ids) {
                val variants = ids.map {
                    ZirmetoDocument.Variant(it, JSONObject().put("default", it == current), null, null)
                }
                val previous = ZirmetoDocument("ok", JSONObject(manifest.toString()), variants)
                PortableStyles.mirror(manifest, previous, next)
                current = next
                for (id in ids) {
                    val want = expected.opt(id) as? String
                    assertEquals(want, RecordingDetails.style(manifest, id, current)?.wire)
                    val map = domain.optJSONObject("transcriptStyles")
                    assertEquals(want.takeIf { ids.size > 1 }, map?.opt(id))
                }
            }
        }
    }

    @Test
    fun applyWritingDownWritesSchemaCompliantWritingDownAndSpeakersArray() {
        val manifest = JSONObject()
            .put("meeting", JSONObject().put("id", "mtg_11111111-1111-1111-1111-111111111111").put("title", "Schema"))
            .put(
                "speakers",
                JSONArray()
                    .put(
                        JSONObject()
                            .put("id", "spk_1")
                            .put("label", "Alice")
                            .put("provenance", "user")
                            .put("colourIndex", 0),
                    )
                    .put(
                        JSONObject()
                            .put("id", "spk_2")
                            .put("label", "Speaker 2")
                            .put("provenance", "unnamed")
                            .put("colourIndex", 1),
                    ),
            )

        RecordingDetails.applyWritingDown(
            manifest,
            WritingDownFacts(
                wallDurationMs = 850L,
                resumed = false,
                recognitionProfile = CohereFinalProfile.VAD_FINAL,
                diarizationRan = true,
                speakersFound = 2,
                diarizationFailed = false,
            ),
        )

        val ext = manifest.getJSONObject("x").getJSONObject("codemyriad.io")
        assertEquals(1, ext.getInt("schema"))

        val meeting = ext.getJSONObject("meeting")
        val speakers = meeting.get("speakers")
        assertTrue("meeting.speakers must be a JSONArray", speakers is JSONArray)
        val arr = speakers as JSONArray
        assertEquals(2, arr.length())

        val first = arr.getJSONObject(0)
        assertEquals("spk_1", first.getString("id"))
        assertEquals("Alice", first.getString("name"))
        assertEquals("user", first.getString("provenance"))
        assertEquals(0, first.getInt("colourIndex"))

        val second = arr.getJSONObject(1)
        assertEquals("spk_2", second.getString("id"))
        assertTrue("unnamed speaker must have JSON null name", second.isNull("name"))
        assertEquals("unnamed", second.getString("provenance"))
        assertEquals("Speaker 2", second.getString("label"))

        val wd = meeting.getJSONObject("recordingDetails").getJSONObject("writingDown")
        assertEquals(850L, wd.getLong("wallDurationMs"))
        assertEquals(false, wd.getBoolean("resumed"))
        assertEquals("cohere-vad-final-v1", wd.getString("recognitionProfile"))
        val sep = wd.getJSONObject("speakerSeparation")
        assertEquals("completed", sep.getString("status"))
        assertEquals(2, sep.getInt("speakersFound"))
        assertEquals(false, sep.getBoolean("reused"))
        assertNull(sep.opt("reason"))
    }

    @Test
    fun applyWritingDownReplacesStaleFieldsAndClearRemovesCohereWritingDownOnly() {
        val manifest = JSONObject()
            .put("meeting", JSONObject().put("id", "mtg_11111111-1111-1111-1111-111111111111").put("title", "Retest"))
            .put("speakers", JSONArray())

        RecordingDetails.applyWritingDown(
            manifest,
            WritingDownFacts(
                wallDurationMs = 500L,
                resumed = false,
                recognitionProfile = CohereFinalProfile.VAD_FINAL,
                diarizationRan = false,
                speakersFound = 0,
            ),
        )
        val meeting = manifest.getJSONObject("x").getJSONObject("codemyriad.io").getJSONObject("meeting")
        // A note transcribed before D-1394 may still name the retired selective context profile.
        meeting.getJSONObject("recordingDetails").getJSONObject("writingDown")
            .put("staleField", "remove-me")
            .put("recognitionProfile", "cohere-final-v1")
        assertEquals("cohere-final-v1", RecordingDetails.recognitionProfile(manifest))
        meeting.put("moments", JSONArray().put(JSONObject().put("atMs", 100)))

        // Re-applying Cohere writingDown replaces the writingDown object (no stale fields survive).
        RecordingDetails.applyWritingDown(
            manifest,
            WritingDownFacts(
                wallDurationMs = 900L,
                resumed = true,
                recognitionProfile = CohereFinalProfile.VAD_FINAL,
                diarizationRan = true,
                speakersFound = 1,
            ),
        )
        val replaced = meeting.getJSONObject("recordingDetails").getJSONObject("writingDown")
        assertTrue(!replaced.has("staleField"))
        assertEquals("cohere-vad-final-v1", replaced.getString("recognitionProfile"))
        assertEquals(900L, replaced.getLong("wallDurationMs"))

        // Re-transcribing with a non-Cohere engine clears stale Cohere writingDown while keeping moments intact.
        RecordingDetails.clearCohereWritingDown(manifest)
        assertNull(RecordingDetails.recognitionProfile(manifest))
        assertNull(meeting.optJSONObject("recordingDetails"))
        assertEquals(1, meeting.getJSONArray("moments").length())
    }
}
