package io.codemyriad.zirmeto.data.notes

import io.codemyriad.zirmeto.core.format.ZirmetoDocument
import io.codemyriad.zirmeto.core.format.Transcript
import io.codemyriad.zirmeto.core.format.Word
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.Instant

/** Android's JSONObject.NULL differs from Maven org.json: exercise the actual mobile implementation. */
@RunWith(RobolectricTestRunner::class)
class RecordedTimeMirrorsTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun aJsonNullLocalTimeNeverBecomesALiteralNullMirrorOnAppendOrUtcBackfill() {
        val transcript = Transcript(listOf(Word("S1", 0, 100, "Welcome")), "en")
        val bytes = ZirmetoDocument.create(fixtureOpus.readBytes(), transcript, "Meeting", JSONObject())
        val original = ZirmetoDocument.read(bytes)
        val meeting = checkNotNull(original.manifest).getJSONObject("meeting")
        meeting.put("recordedAtLocal", JSONObject.NULL)
        // Demonstrate the Android-specific precondition; a host org.json test would miss this regression.
        assertEquals("null", meeting.optString("recordedAtLocal"))
        val appendedBytes = ZirmetoDocument.create(bytes, transcript, "Ignored", JSONObject(), original)
        val appended = ZirmetoDocument.read(appendedBytes)
        assertFalse(appended.comments.any { it.startsWith("CASSINI_RECORDED_AT_LOCAL=") })
        val source = folder.newFile("source.opus").also { it.writeBytes(appendedBytes) }
        val target = folder.newFile("backfilled.opus")
        val at = Instant.parse("2026-11-11T12:00:00Z")
        val backfilled = ZirmetoDocument.withRecordedAtUtc(source, appended, at, target)
        assertFalse(backfilled.comments.any { it.startsWith("CASSINI_RECORDED_AT_LOCAL=") })
        assertEquals(at, backfilled.meetingTime?.instant)
    }
}
