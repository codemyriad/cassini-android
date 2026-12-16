package io.codemyriad.zirmeto.core.format

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RecordingIdentityTest {
    @get:Rule val folder = TemporaryFolder()

    private fun fixture(name: String) =
        File(System.getProperty("zirmeto.uxVendor"), "vectors/library-vectors/round-trip/identity-$name.opus")

    private val source = fixture("zirmeto")
    private val modern = ZirmetoDocument.read(source)
    private val edited = ZirmetoDocument.read(fixture("edited"))

    private fun mixed(tags: List<String>): File = folder.newFile().also {
        OggOpus.rewrite(source, ZirmetoDocument.tagsPacket(tags), it)
    }

    @Test fun bothGenerationsKeepTheSameMeetingAndAudio() {
        val legacy = ZirmetoDocument.read(fixture("legacy"))
        assertEquals(legacy.selected(null)?.body, modern.selected(null)?.body)
        for (doc in listOf(legacy, modern, edited)) {
            assertEquals("ok", doc.state)
            val manifest = requireNotNull(doc.manifest)
            val digest = manifest.getJSONObject("integrity").getString("opusAudioSha256")
            assertEquals(OggOpus.scan(source).digest(), digest)
            assertEquals("mtg_$digest", manifest.getJSONObject("meeting").getString("id"))
            assertEquals("2026-11-23T14:36:00+01:00", doc.meetingTime?.value)
            assertEquals("Sam", doc.speakerLabel("spk-1"))
            val extension = manifest.getJSONObject("x").getJSONObject("codemyriad.io")
            val speakers = extension.getJSONObject("meeting").getJSONArray("speakers")
            assertEquals("user", speakers.getJSONObject(0).getString("provenance"))
            val words = requireNotNull(doc.selected(null)?.transcript).words
            assertEquals(1000L, words.first().startMs)
            assertEquals(8000L, words.last().endMs)
            val body = requireNotNull(doc.selected(null)?.body)
            assertTrue(body.contains("Bonjour, ça va ?"))
            assertTrue(body.contains(if (doc === edited) "Buongiorno, José!" else "Ciao, José!"))
        }
    }

    @Test fun priorityFallbackAndRewriteIgnoreCommentOrder() {
        for (tags in listOf(edited.comments + modern.comments, modern.comments + edited.comments)) {
            val file = mixed(tags + listOf("cAsSiNi_PRIVATE=x", "Zirmeto_PRIVATE=y", "ARTIST=Sam"))
            val doc = ZirmetoDocument.read(file)
            assertEquals("Project sync", doc.title)
            val result = ZirmetoDocument.retitle(file, doc, "Edited", folder.newFile())
            assertEquals("ok", result.state)
            assertEquals(modern.selected(null)?.body, result.selected(null)?.body)
            assertFalse(result.comments.any { it.startsWith("ZIRMETO_", true) || it.contains("PRIVATE=") })
            assertTrue(result.comments.contains("ARTIST=Sam"))
            assertTrue(result.comments.contains("CASSINI_FORMAT=" + ZirmetoDocument.FORMAT))
            val damaged = tags.filterNot { it.startsWith("ZIRMETO_TX_MAIN_PAYLOAD_000=") }
            val fallback = ZirmetoDocument.read(mixed(damaged))
            assertEquals("Revised schedule", fallback.title)
            assertEquals(edited.selected(null)?.body, fallback.selected(null)?.body)
            val incomplete = damaged.filterNot { it.startsWith("CASSINI_PAYLOAD_000=") }
            assertFalse(ZirmetoDocument.read(mixed(incomplete)).variants.any { it.body != null })
        }
    }
}
