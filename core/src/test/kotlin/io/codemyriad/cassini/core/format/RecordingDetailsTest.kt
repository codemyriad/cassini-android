package io.codemyriad.cassini.core.format

import io.codemyriad.cassini.core.asr.CohereFinal
import io.codemyriad.cassini.core.asr.CohereFinalProfile
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingDetailsTest {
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
                recognitionProfile = CohereFinalProfile.CONTEXT_FINAL,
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
        assertEquals(CohereFinal.PROFILE, wd.getString("recognitionProfile"))
        val sep = wd.getJSONObject("speakerSeparation")
        assertEquals("completed", sep.getString("status"))
        assertEquals(2, sep.getInt("speakersFound"))
        assertEquals(false, sep.getBoolean("reused"))
        assertNull(sep.opt("reason"))
    }
}
