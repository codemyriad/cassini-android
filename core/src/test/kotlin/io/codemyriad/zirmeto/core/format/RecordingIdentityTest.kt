package io.codemyriad.zirmeto.core.format

import org.json.JSONArray
import org.json.JSONObject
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

    private fun withManifest(doc: ZirmetoDocument, change: (JSONObject) -> Unit): List<String> {
        val manifest = JSONObject(doc.manifest.toString()).also(change)
        val prefix = doc.comments.single { it.contains("_FORMAT=") }.substringBefore('_') + "_PAYLOAD_"
        return doc.comments.filterNot { it.startsWith(prefix) && !it.startsWith(prefix + "SCHEMA=") } +
            ZirmetoPayload.encode(prefix, ZirmetoPayload.MIME, manifest.toString()).second
    }

    @Test fun displayPayloadSurvivesRetitleAndExportFromEitherFamily() {
        val body = """{"blocks":[{"text":"Bonjour, José!"}]}"""
        val outputPrefix = "CASSINI_TX_DISPLAY_PAYLOAD_"
        for (doc in listOf(modern, ZirmetoDocument.read(fixture("legacy")))) {
            val family = doc.comments.single { it.contains("_FORMAT=") }.substringBefore('_')
            val prefix = family + "_TX_DISPLAY_PAYLOAD_"
            val (ref, tags) = ZirmetoPayload.encode(prefix, "application/vnd.cassini.transcript-readable+json", body)
            val comments = withManifest(doc) {
                val display = JSONObject().put("id", "display").put("role", "display")
                    .put("format", "transcript.display.v1").put("sourceTranscriptId", "main")
                    .put("payloadRef", ref.put("prefix", prefix.lowercase()))
                it.put("readableTranscripts", JSONArray().put(display))
            }
            val file = mixed(comments + tags)
            val original = ZirmetoDocument.read(file)
            val renamed = ZirmetoDocument.retitle(file, original, "Edited", folder.newFile())
            val exported = ZirmetoDocument.create(
                file.readBytes(),
                requireNotNull(original.selected(null)?.transcript),
                "Export",
                JSONObject(),
                original,
            )
            for (result in listOf(renamed, ZirmetoDocument.read(exported))) {
                val entry = requireNotNull(result.manifest).getJSONArray("readableTranscripts").getJSONObject(0)
                val written = entry.getJSONObject("payloadRef")
                assertEquals(outputPrefix, written.getString("prefix"))
                val kept = result.comments.filter { it.startsWith(outputPrefix) }
                assertEquals(tags.map { it.replaceFirst(prefix, outputPrefix) }, kept)
                val chunks = List(written.getInt("chunkCount")) { index ->
                    val key = outputPrefix + index.toString().padStart(3, '0') + "="
                    kept.single { it.startsWith(key) }.substringAfter('=')
                }
                val decoded = ZirmetoPayload.decode(
                    chunks,
                    written.getLong("rawBytes"),
                    written.getLong("gzipBytes"),
                    written.getString("sha256"),
                )
                assertEquals(body, decoded)
            }
            val incomplete = mixed(comments + tags.dropLast(1))
            val damaged = ZirmetoDocument.read(incomplete)
            val cleaned = ZirmetoDocument.retitle(incomplete, damaged, "Edited", folder.newFile())
            assertFalse(requireNotNull(cleaned.manifest).has("readableTranscripts"))
            assertFalse(cleaned.comments.any { it.startsWith(outputPrefix) })
        }
    }

    @Test fun modernOnlyReportsStaleAudio() {
        val digest = "0".repeat(64)
        val tags = withManifest(modern) { it.getJSONObject("integrity").put("opusAudioSha256", digest) }
            .map { if (it.startsWith("ZIRMETO_AUDIO_OPUS_SHA256=")) "ZIRMETO_AUDIO_OPUS_SHA256=$digest" else it }
        assertEquals(DocumentState.STALE_AUDIO.code, ZirmetoDocument.read(mixed(tags)).state)
    }

    @Test fun modernOnlyReportsUnknownMajorVersion() {
        val tags = modern.comments.map {
            if (it.startsWith("ZIRMETO_FORMAT=")) it.substringBeforeLast('/') + "/2" else it
        }
        assertEquals(DocumentState.UNKNOWN_FORMAT.code, ZirmetoDocument.read(mixed(tags)).state)
    }

    @Test fun modernOnlyRetainsMirrorWarning() {
        val tags = modern.comments.filterNot { it.startsWith("ZIRMETO_TRANSCRIPT_DEFAULT=") }
        val doc = ZirmetoDocument.read(mixed(tags))
        assertEquals(DocumentState.UNVERIFIED.code, doc.state)
        assertTrue("tag-manifest-disagreement: ZIRMETO_TRANSCRIPT_DEFAULT" in doc.warnings)
        assertEquals(modern.selected(null)?.body, doc.selected(null)?.body)
    }

    @Test fun modernOnlyKeepsSupportedVariantAlongsideUnsupportedFormat() {
        val tags = withManifest(modern) {
            val entries = it.getJSONArray("transcripts")
            val extra = JSONObject(entries.getJSONObject(0).toString()).put("id", "extra")
                .put("format", "future.v2").put("default", false)
            extra.getJSONObject("payloadRef").put("prefix", "ZIRMETO_TX_EXTRA_PAYLOAD_")
            entries.put(extra)
        }.map { if (it.startsWith("ZIRMETO_TRANSCRIPT_IDS=")) "ZIRMETO_TRANSCRIPT_IDS=extra,main" else it }
        val extra = tags.filter { it.startsWith("ZIRMETO_TX_MAIN_") }.map { it.replaceFirst("_MAIN_", "_EXTRA_") }
        val doc = ZirmetoDocument.read(mixed(tags + extra))
        assertEquals("ok", doc.state)
        assertEquals(modern.selected(null)?.body, doc.selected(null)?.body)
        assertTrue(doc.variants.single { it.id == "extra" }.error != null)
    }
}
