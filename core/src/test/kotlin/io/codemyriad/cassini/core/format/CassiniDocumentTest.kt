package io.codemyriad.cassini.core.format

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class CassiniDocumentTest {
    @Test fun publishedConformanceVectors() {
        val directory = File(System.getProperty("cassini.conformance", "../third_party/cassini-format/spec/conformance")!!)
        assertTrue("Cassini conformance vectors are missing at $directory. Run git submodule update --init.", directory.isDirectory)
        val vectors = JSONObject(File(directory, "index.json").readText()).getJSONArray("vectors")
        val failures = mutableListOf<String>()
        for (i in 0 until vectors.length()) {
            val vector = vectors.getJSONObject(i); val expected = vector.getJSONObject("expect")
            val doc = CassiniDocument.read(File(directory, vector.getString("file")).readBytes())
            val id = vector.getString("id")
            if (expected.getString("state") != doc.state && !(expected.getString("state") == "unverified" && doc.state == "ok")) failures += "$id: expected ${expected.getString("state")}, got ${doc.state} ${doc.warnings}"
            expected.optJSONArray("transcriptIds")?.let { ids -> assertEquals(id, (0 until ids.length()).map { ids.getString(it) }, doc.variants.map { it.id }) }
            expected.optString("defaultTranscriptId").takeIf { it.isNotEmpty() }?.let { assertEquals(id, it, doc.defaultId) }
            expected.optJSONObject("wordCounts")?.let { counts ->
                assertEquals(id, counts.keys().asSequence().associateWith { counts.getInt(it) }, doc.variants.filter { it.transcript != null }.associate { it.id to it.transcript!!.words.size })
            }
            if (expected.has("meetingStart")) {
                val start = doc.meetingTime
                if (expected.isNull("meetingStart")) {
                    assertNull(id, start)
                } else {
                    val want = expected.getJSONObject("meetingStart")
                    assertEquals(id, want.getString("source"), start?.source)
                    assertEquals(id, want.getString("value"), start?.value)
                }
            }
            if (doc.manifest == null) assertTrue(id, doc.variants.isEmpty())
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    @Test fun speakerResealKeepsWritingDownUntilANonCohereTranscriptionClearsIt() {
        val words = Transcript(listOf(Word("spk_1", 0, 10, "Hello"), Word("spk_2", 10, 20, "there")), "en")
        val facts = WritingDownFacts(50, false, io.codemyriad.cassini.core.asr.CohereFinalProfile.VAD_FINAL, true, 2)
        val original = CassiniDocument.create(silence(), words, "Meeting", JSONObject(), writingDown = facts)
        val existing = CassiniDocument.read(original)
        fun meeting(doc: CassiniDocument) = doc.manifest!!.getJSONObject("x").getJSONObject(MeetingTime.UX_NAMESPACE)
            .getJSONObject("meeting")

        val merged = Transcript(words.words.map { it.copy(speaker = "spk_1") }, "en")
        val bytes = CassiniDocument.create(original, merged, "Meeting", JSONObject(), existing)
        val resealed = CassiniDocument.read(bytes)
        assertEquals(
            meeting(existing).getJSONObject("recordingDetails").getJSONObject("writingDown").toString(),
            meeting(resealed).getJSONObject("recordingDetails").getJSONObject("writingDown").toString(),
        )
        val next = CassiniDocument.create(
            bytes,
            merged,
            "Meeting",
            JSONObject(),
            resealed,
            clearCohereWritingDown = true,
        )
        assertNull(meeting(CassiniDocument.read(next)).optJSONObject("recordingDetails")?.optJSONObject("writingDown"))
    }

    @Test fun recordingStartSurvivesSealingAndAppending() {
        val start = java.time.Instant.parse("2026-11-11T12:00:00Z")
        val transcript = Transcript(listOf(Word("spk_1", 0, 20, "Hello")), "en")
        val bytes = CassiniDocument.create(
            silence(),
            transcript,
            "Meeting",
            JSONObject(),
            recordedAtUtc = start,
            createdAtUtc = start.plusSeconds(540),
        )
        val doc = CassiniDocument.read(bytes)
        assertEquals(start, doc.meetingTime?.instant)
        assertEquals("2026-11-11T12:09:00Z", doc.manifest!!.getJSONObject("meeting").getString("createdAtUtc"))
        assertTrue(doc.comments.contains("CASSINI_RECORDED_AT_UTC=$start"))
        assertTrue(doc.comments.contains("DATE=$start"))
        assertFalse(doc.manifest.getJSONObject("meeting").has("recordedAtLocal"))
        val appended = CassiniDocument.create(
            bytes,
            transcript,
            "Again",
            JSONObject(),
            doc,
            recordedAtUtc = start.plusSeconds(900),
        )
        val next = CassiniDocument.read(appended)
        assertEquals(doc.meetingTime, next.meetingTime)
        assertEquals(
            doc.manifest.getJSONObject("meeting").toString(),
            next.manifest!!.getJSONObject("meeting").toString(),
        )
        assertEquals(OggOpus.read(bytes).digest(), OggOpus.read(appended).digest())
        val unknownBytes = CassiniDocument.create(silence(), transcript, "Unknown", JSONObject(), createdAtUtc = start)
        val unknown = CassiniDocument.read(unknownBytes)
        assertNull(unknown.meetingTime)
        assertTrue(unknown.comments.contains("DATE=$start"))
    }

    @Test fun localMirrorsFollowTheManifestOnFreshSealAppendAndUtcBackfill() {
        val label = "2026-11-09T10:31:48"
        val words = Transcript(listOf(Word("spk_1", 0, 20, "Hello")), "en")
        val tags = CassiniDocument.tagsPacket(listOf("CASSINI_RECORDED_AT_LOCAL=$label"))
        val input = OggOpus.mux(OggOpus.read(silence()), tags)
        val bytes = CassiniDocument.create(input, words, "Meeting", JSONObject())
        val doc = CassiniDocument.read(bytes)
        assertFalse(doc.comments.any { it.startsWith("CASSINI_RECORDED_AT_LOCAL=") })
        doc.manifest!!.getJSONObject("meeting").put("recordedAtLocal", label)
        val appended = CassiniDocument.read(CassiniDocument.create(bytes, words, "Ignored", JSONObject(), doc))
        assertTrue(appended.comments.contains("CASSINI_RECORDED_AT_LOCAL=$label"))
        val dir = kotlin.io.path.createTempDirectory("recorded-mirror-").toFile()
        try {
            val source = File(dir, "source.opus").also { it.writeBytes(bytes) }
            val target = File(dir, "export.opus")
            val start = java.time.Instant.parse("2026-11-09T09:31:48Z")
            val result = CassiniDocument.withRecordedAtUtc(source, doc, start, target)
            assertEquals(label, result.manifest!!.getJSONObject("meeting").getString("recordedAtLocal"))
            assertTrue(result.comments.contains("CASSINI_RECORDED_AT_LOCAL=$label"))
            assertTrue(result.comments.contains("CASSINI_RECORDED_AT_UTC=$start"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun appendDoesNotReplaceAValidDateFallbackWithAnInvalidUtcField() {
        val start = java.time.Instant.parse("2026-11-11T12:00:00Z")
        val words = Transcript(listOf(Word("spk_1", 0, 20, "Hello")), "en")
        val bytes = CassiniDocument.create(
            silence(),
            words,
            "Legacy meeting",
            JSONObject(),
            recordedAtUtc = start,
            createdAtUtc = start.plusSeconds(540),
        )
        val original = CassiniDocument.read(bytes)
        original.manifest!!.getJSONObject("meeting").put("recordedAtUtc", "not-a-UTC-instant")
        assertEquals(MeetingTime.DATE, original.meetingTime?.source)
        val appended = CassiniDocument.create(bytes, words, "Ignored", JSONObject(), original)
        val next = CassiniDocument.read(appended)
        assertEquals(original.meetingTime, next.meetingTime)
        assertEquals(start, next.meetingTime?.instant)
        assertTrue(next.comments.contains("DATE=$start"))
        assertFalse(next.comments.any { it.startsWith("CASSINI_RECORDED_AT_UTC=") })
    }

    @Test fun damagedOrUnknownManifestsNeverPromoteDateTagsToMeetingTime() {
        val words = Transcript(listOf(Word("spk_1", 0, 20, "Hello")), "en")
        val original = CassiniDocument.read(CassiniDocument.create(silence(), words, "Meeting", JSONObject()))
        val dated = original.comments.filterNot { it.startsWith("DATE=") } + "DATE=2026-11-11T12:00:00Z"
        val unknown = dated.map {
            if (it.startsWith("CASSINI_FORMAT=")) "CASSINI_FORMAT=org.cassini.portable-meeting/9" else it
        }
        val damaged = dated.filterNot { it.startsWith("CASSINI_PAYLOAD_000=") }
        for ((tags, state) in listOf(unknown to "unknown-cassini-format", damaged to "invalid-cassini-metadata")) {
            val read = CassiniDocument.read(OggOpus.mux(OggOpus.read(silence()), CassiniDocument.tagsPacket(tags)))
            assertEquals(state, read.state)
            assertNull(read.manifest)
            assertNull(read.meetingTime)
        }
        assertNull(CassiniDocument("plain-audio", comments = listOf("DATE=2026-11-11T12:00:00Z")).meetingTime)
    }

    @Test fun metadataProfileKeepsOpaqueVariantsUndecodedAndDoesNotReadAudio() {
        val words = Transcript(listOf(Word("unassigned", 0, 20, "Hello")), "en")
        val first = CassiniDocument.create(silence(), words, "Meeting", JSONObject())
        val both = CassiniDocument.create(first, words, "Meeting", JSONObject(), CassiniDocument.read(first))
        val document = CassiniDocument.read(both)
        val comments = document.comments.map {
            if (it.substringBefore('=').matches(Regex("CASSINI_TX_.*_PAYLOAD_[0-9]+"))) {
                it.substringBefore('=') + "=opaque!"
            } else {
                it
            }
        }
        val opaque = OggOpus.mux(OggOpus.read(both), CassiniDocument.tagsPacket(comments))
        assertTrue(CassiniDocument.read(opaque).variants.all { it.error != null })
        val audioPage = (0..opaque.size - 4).last { opaque.copyOfRange(it, it + 4).contentEquals("OggS".toByteArray()) }
        val file = java.nio.file.Files.createTempFile("metadata-", ".opus").toFile()
        try {
            val headersOnly = opaque.copyOf(audioPage)
            file.writeBytes(headersOnly)
            val metadata = CassiniDocument.readMetadata(file)
            assertEquals("unverified", metadata.state)
            assertEquals(2, metadata.variants.size)
            assertEquals(document.manifest.toString(), metadata.manifest.toString())
            assertTrue(metadata.variants.all { it.body == null && it.transcript == null && it.error == null })
            assertArrayEquals(headersOnly, file.readBytes())
            val missing = comments.filterNot { it.startsWith("CASSINI_PAYLOAD_000=") }
            file.writeBytes(OggOpus.mux(OggOpus.read(both), CassiniDocument.tagsPacket(missing)))
            assertEquals("invalid-cassini-metadata", CassiniDocument.readMetadata(file).state)
        } finally {
            file.delete()
        }
    }

    private fun silence(): ByteArray {
        val head = "OpusHead".toByteArray() + byteArrayOf(1, 1, 0, 0, -128, -69, 0, 0, 0, 0, 0)
        return OggOpus.mux(OggOpus.Stream(head, CassiniDocument.tagsPacket(listOf("X_CUSTOM=keep=me")),
            listOf(byteArrayOf(-8, -1, -2)), 960, true), CassiniDocument.tagsPacket(listOf("X_CUSTOM=keep=me")))
    }
    @Test fun retiredAsrProvenanceSurvivesAnInt8Retranscription() {
        val transcript = Transcript(listOf(Word("spk_1", 0, 20, "Before.")), "it")
        val provenance = JSONObject().put("model", "nvidia/parakeet-tdt-0.6b-v3 FP32")
            .put("x-segmentation", "live 5 s steps with 1 s recorded overlap, 0.5 s synthetic tail, seams spliced at an aligned word")
        val bytes = CassiniDocument.create(silence(), transcript, "Old live note", provenance)
        val original = CassiniDocument.read(bytes)
        val nextBytes = CassiniDocument.create(
            bytes,
            transcript.copy(words = listOf(Word("spk_1", 0, 20, "After."))),
            "Ignored",
            JSONObject().put("model", "nvidia/parakeet-tdt-0.6b-v3 INT8"),
            original,
        )
        val next = CassiniDocument.read(nextBytes)
        assertEquals("ok", next.state)
        assertEquals(2, next.variants.size)
        assertEquals(original.variants[0].body, next.variants[0].body)
        assertEquals(original.manifest!!.getJSONObject("provenance").getJSONObject("speechToText").getJSONObject(original.variants[0].id).toString(),
            next.manifest!!.getJSONObject("provenance").getJSONObject("speechToText").getJSONObject(original.variants[0].id).toString())
        assertEquals(OggOpus.read(bytes).digest(), OggOpus.read(nextBytes).digest())
    }
    @Test fun newDocumentSealsAudioAndAppendedVariantPreservesExtensions() {
        val transcript = Transcript(listOf(Word("spk_1", 0, 20, "Hi")), "it")
        val bytes = CassiniDocument.create(silence(), transcript, "Italian sample", JSONObject().put("engine", "sherpa-onnx"))
        val original = CassiniDocument.read(bytes)
        assertEquals("ok", original.state); assertEquals(transcript, original.selected(null)?.transcript)
        assertTrue(original.comments.contains("X_CUSTOM=keep=me"))
        val withPrivate = original.copy(comments = original.comments + listOf("CASSINI_AUDIO_FUTURE=keep", "CASSINI_PAYLOAD_FUTURE=keep"))
        original.manifest!!.put("extension", JSONObject().put("keep", true))
        original.manifest.getJSONArray("speakers").getJSONObject(0).put("pronouns", "they")
        val next = CassiniDocument.read(CassiniDocument.create(bytes, transcript.copy(language = "en"), "Ignored", JSONObject(), withPrivate))
        assertEquals("ok", next.state); assertEquals(2, next.variants.size)
        assertTrue(next.comments.contains("CASSINI_AUDIO_FUTURE=keep")); assertTrue(next.comments.contains("CASSINI_PAYLOAD_FUTURE=keep"))
        assertTrue(next.manifest!!.getJSONObject("extension").getBoolean("keep"))
        assertEquals("they", next.manifest.getJSONArray("speakers").getJSONObject(0).getString("pronouns"))
        assertEquals(original.variants[0].body, next.variants[0].body)
        assertEquals(OggOpus.read(bytes).digest(), OggOpus.read(CassiniDocument.create(bytes, transcript, "Again", JSONObject(), original)).digest())
    }
    private fun relabelled(bytes: ByteArray, labels: Map<String, String>): Pair<CassiniDocument, CassiniDocument> {
        val dir = kotlin.io.path.createTempDirectory().toFile()
        try {
            val source = File(dir, "a.opus").apply { writeBytes(bytes) }
            val before = CassiniDocument.read(source)
            return before to CassiniDocument.relabel(source, before, labels, File(dir, "b.opus"))
        } finally { dir.deleteRecursively() }
    }
    private fun tags(doc: CassiniDocument, filter: (String) -> Boolean) = doc.comments.filter { filter(it.substringBefore('=')) }
    @Test fun relabelChangesOnlyTheLabels() {
        val transcript = Transcript(listOf(Word("spk_1", 0, 20, "Hi"), Word("spk_2", 20, 40, "Hi")), "it")
        val bytes = CassiniDocument.create(silence(), transcript, "Two", JSONObject().put("engine", "sherpa-onnx"))
        val base = CassiniDocument.read(bytes)
        base.manifest!!.put("x", JSONObject().put("keep", true)).getJSONArray("speakers").getJSONObject(0).put("pronouns", "she")
        val (before, after) = relabelled(CassiniDocument.create(bytes, transcript, "Ignored", JSONObject(), base), mapOf("spk_1" to "  Anna "))
        assertEquals("ok", after.state); assertTrue(after.warnings.isEmpty())
        assertEquals("Anna", after.speakerLabel("spk_1")); assertEquals("spk_2", after.speakerLabel("spk_2"))
        assertEquals("she", after.manifest!!.getJSONArray("speakers").getJSONObject(0).getString("pronouns"))
        assertTrue(after.manifest.getJSONObject("x").getBoolean("keep"))
        assertEquals(before.manifest!!.getJSONObject("meeting").toString(), after.manifest.getJSONObject("meeting").toString())
        assertEquals(before.manifest.getJSONObject("integrity").toString(), after.manifest.getJSONObject("integrity").toString())
        assertEquals(before.variants.map { it.id to it.body }, after.variants.map { it.id to it.body })
        assertEquals(tags(before) { !it.startsWith("CASSINI_PAYLOAD_") }, tags(after) { !it.startsWith("CASSINI_PAYLOAD_") })
        assertEquals(tags(before) { it == "CASSINI_PAYLOAD_SCHEMA" || it == "CASSINI_PAYLOAD_MIME" }, tags(after) { it == "CASSINI_PAYLOAD_SCHEMA" || it == "CASSINI_PAYLOAD_MIME" })
        assertNotEquals(tags(before) { it == "CASSINI_PAYLOAD_SHA256" }, tags(after) { it == "CASSINI_PAYLOAD_SHA256" })
        assertNotEquals(tags(before) { it == "CASSINI_PAYLOAD_RAW_BYTES" }, tags(after) { it == "CASSINI_PAYLOAD_RAW_BYTES" })
        before.manifest.getJSONArray("speakers").getJSONObject(0).put("label", "Anna")
        assertEquals(before.manifest.toString(), after.manifest.toString())
    }
    @Test fun relabelRejectsUnknownSpeakersAndBlankLabels() {
        val transcript = Transcript(listOf(Word("spk_1", 0, 20, "Hi")), "en")
        val bytes = CassiniDocument.create(silence(), transcript, "One", JSONObject())
        for (labels in listOf(mapOf("spk_9" to "Anna"), mapOf("spk_1" to "  "))) {
            try { relabelled(bytes, labels); fail("$labels") } catch (_: IllegalArgumentException) {}
        }
    }
    @Test fun relabelConformanceVectorWithUnknownMembers() {
        val file = File(System.getProperty("cassini.conformance", "../third_party/cassini-format/spec/conformance")!!, "opus/014-unknown-manifest-member.opus")
        assertTrue("Cassini conformance vector is missing: $file. Run git submodule update --init.", file.isFile)
        val (before, after) = relabelled(file.readBytes(), mapOf("spk_a" to "Anna"))
        assertEquals("ok", after.state); assertEquals("Anna", after.speakerLabel("spk_a"))
        assertEquals(before.speakerLabel("spk_b"), after.speakerLabel("spk_b"))
        assertTrue(after.manifest!!.has("cassiniFutureField"))
        assertEquals(before.manifest!!.getJSONArray("speakers").getJSONObject(0).get("pronouns").toString(),
            after.manifest.getJSONArray("speakers").getJSONObject(0).get("pronouns").toString())
        assertEquals(before.variants.map { it.id to it.body }, after.variants.map { it.id to it.body })
        assertEquals(before.manifest.getJSONObject("integrity").getString("opusAudioSha256"), after.manifest.getJSONObject("integrity").getString("opusAudioSha256"))
    }
    @Test fun strictPayloadRejectsDuplicatesTrailingGzipAndBadLengths() {
        for (text in listOf("{\"x\":1,\"x\":2}", "{\"a\":{\"x\":1,\"x\":2}}", "{\"x\":NaN}", "{\"x\":01}", "{'x':1}")) {
            try { CassiniPayload.json(text); fail(text) } catch (_: IllegalArgumentException) {} catch (_: org.json.JSONException) {}
        }
        val (ref, tags) = CassiniPayload.encode("TEST_", CassiniPayload.MIME, "{\"ok\":true}")
        val chunk = tags.last().substringAfter('=')
        assertEquals("{\"ok\":true}", CassiniPayload.decode(listOf(chunk), ref.getLong("rawBytes"), ref.getLong("gzipBytes"), ref.getString("sha256")))
        val compressed = java.util.Base64.getUrlDecoder().decode(chunk)
        val extra = java.util.Base64.getUrlEncoder().encodeToString(compressed + compressed)
        try { CassiniPayload.decode(listOf(extra), ref.getLong("rawBytes"), compressed.size * 2L, ref.getString("sha256")); fail() } catch (_: IllegalArgumentException) {}
    }
    @Test fun truncatedAudioKeepsReadableMetadata() {
        val bytes = CassiniDocument.create(silence(), Transcript(emptyList()), "Truncated", JSONObject())
        val doc = CassiniDocument.read(bytes.copyOf(bytes.size - 1))
        assertEquals("unverified", doc.state)
        assertNotNull(doc.selected(null)?.transcript)
    }
    @Test fun crcFailureKeepsTranscriptButDoesNotVerifyAudio() {
        val bytes = CassiniDocument.create(silence(), Transcript(emptyList()), "CRC", JSONObject())
        val changed = bytes.copyOf(); changed[22] = (changed[22].toInt() xor 1).toByte()
        val doc = CassiniDocument.read(changed)
        assertEquals("unverified", doc.state); assertNotNull(doc.selected(null)?.transcript)
    }
}
