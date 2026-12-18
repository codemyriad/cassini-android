package io.codemyriad.zirmeto.core.format

import io.codemyriad.zirmeto.core.asr.CohereFinalProfile
import io.codemyriad.zirmeto.core.models.TranscriptStyle
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PortableStyleTest {
    private val root = File(System.getProperty("zirmeto.uxVendor", "../third_party/zirmeto-ux")!!)
    private val policy = JSONObject(File(root, "vectors/transcription-parity/cohere-policy-vectors.json").readText())

    private fun JSONObject.document(): ZirmetoDocument {
        val hashes = getJSONObject("payloads")
        val variants = hashes.keys().asSequence().map { id ->
            val descriptor = JSONObject().put("id", id).put("default", id == getString("defaultId"))
                .put("payloadRef", JSONObject().put("sha256", hashes.getString(id)))
            ZirmetoDocument.Variant(id, descriptor, null, null)
        }.toList()
        val manifest = JSONObject().put("x", getJSONObject("x"))
            .put("transcripts", JSONArray(variants.map { it.descriptor }))
        return ZirmetoDocument("ok", manifest, variants)
    }

    @Test fun readBoundAndLegacyVersions() {
        val cases = policy.getJSONArray("portableFileCases")
        for (index in 0 until cases.length()) {
            val case = cases.getJSONObject(index)
            val doc = case.document()
            val expected = case.getJSONObject("expected")
            for (id in expected.keys()) {
                assertEquals(case.getString("id"), expected.opt(id) as? String, doc.transcriptStyle(id)?.wire)
            }
        }
    }

    private fun nextcloud(): ZirmetoDocument {
        val cases = policy.getJSONArray("portableFileCases")
        val row = (0 until cases.length()).map(cases::getJSONObject).single { it.getString("id") == "nextcloud" }
        return JSONObject(row.toString()).document()
    }

    @Test fun nonIntegerSchemasAreOpaqueOnReadAndRewrite() {
        for (schema in listOf(1.5, 1.0, "1", true, JSONObject.NULL)) {
            val doc = nextcloud()
            val manifest = requireNotNull(doc.manifest)
            val facts = JSONObject().put("transcriptStyle", "verbatim").put("recognitionProfile", "private")
            val details = JSONObject().put("writingDown", facts)
            val meeting = JSONObject().put("recordingDetails", details).put("moments", JSONArray())
            val opaque = JSONObject().put("schema", schema).put("meeting", meeting)
            manifest.getJSONObject("x").put("codemyriad.io", opaque)
            val original = opaque.toString()
            assertEquals(TranscriptStyle.CLEAN, doc.transcriptStyle())
            assertEquals(null, RecordingDetails.recognitionProfile(manifest))
            RecordingDetails.clearCohereWritingDown(manifest)
            val write = WritingDownFacts(50, false, CohereFinalProfile.VAD_FINAL, false, 1)
            RecordingDetails.applyWritingDown(manifest, write)
            MarkedMoments.apply(manifest, emptyList())
            PortableStyles.mirror(manifest, doc, "t2")
            assertEquals(original, manifest.getJSONObject("x").getJSONObject("codemyriad.io").toString())
            assertEquals(TranscriptStyle.VERBATIM, RecordingDetails.style(manifest, "t2", "t2"))
        }
    }

    @Test fun nonObjectExtensionContainersSurviveANewDecode() {
        for (bad in listOf("private", 42, JSONArray(), JSONObject.NULL)) {
            for (key in listOf("x", "gocassini.com", "recordingDetails", "writingDown")) {
                val doc = nextcloud()
                val manifest = requireNotNull(doc.manifest)
                val x = manifest.getJSONObject("x")
                val shared = x.getJSONObject("gocassini.com")
                val container = when (key) {
                    "x" -> manifest
                    "gocassini.com" -> x
                    "recordingDetails" -> shared
                    else -> shared.getJSONObject("recordingDetails")
                }
                container.put(key, bad)
                PortableStyles.mirror(manifest, nextcloud(), "t2", mapOf("t2" to TranscriptStyle.CLEAN))
                assertEquals(bad, container.get(key))
                assertEquals(null, RecordingDetails.style(manifest, "t2", "t2"))
                if (key == "recordingDetails" || key == "writingDown") {
                    assertTrue(shared.optJSONObject("transcriptStylePayloads")?.has("t2") != true)
                    assertTrue(shared.optJSONObject("transcriptStyles")?.has("t2") != true)
                    assertEquals(TranscriptStyle.CLEAN, RecordingDetails.style(manifest, "t1", "t2"))
                }
                val facts = WritingDownFacts(50, false, CohereFinalProfile.VAD_FINAL, false, 1)
                RecordingDetails.applyWritingDown(manifest, facts)
                assertEquals(bad, container.get(key))
                MarkedMoments.apply(manifest, listOf(MarkedMoment("m1", 0)))
                assertEquals(bad, container.get(key))
            }
        }
    }

    @Test fun clearingTheDefaultPrunesOnlyEmptySharedContainers() {
        for (keepSibling in listOf(false, true)) {
            val doc = nextcloud()
            val manifest = requireNotNull(doc.manifest)
            val shared = manifest.getJSONObject("x").getJSONObject("gocassini.com")
            val details = shared.getJSONObject("recordingDetails")
            if (keepSibling) details.put("extra", "saved")
            PortableStyles.mirror(manifest, doc, "t2", mapOf("t2" to null))
            assertEquals(keepSibling, shared.has("recordingDetails"))
            assertTrue(!details.has("writingDown"))
            if (keepSibling) assertEquals("saved", details.getString("extra"))
            assertTrue(shared.has("transcriptStylePayloads"))
        }
    }

    @Test fun malformedNativeWritingDownBlocksSharedFallback() {
        for (bad in listOf("invalid", 0, JSONArray(), JSONObject.NULL)) {
            val doc = nextcloud()
            val manifest = requireNotNull(doc.manifest)
            val details = JSONObject().put("writingDown", bad)
            val native = JSONObject().put("schema", 1L).put("meeting", JSONObject().put("recordingDetails", details))
            manifest.getJSONObject("x").put("codemyriad.io", native)
            assertEquals(null, doc.transcriptStyle())
            assertEquals(null, doc.transcriptStyle("t2"))
            PortableStyles.mirror(manifest, doc, "t2")
            assertEquals(null, RecordingDetails.style(manifest, "t2", "t2"))
            assertEquals(bad, details.get("writingDown"))
            val shared = manifest.getJSONObject("x").optJSONObject("gocassini.com")
            assertTrue(shared?.has("transcriptStylePayloads") != true)
        }
    }

    @Test fun nativeNonDefaultBindingsRemainReadableWithoutSharedBindings() {
        val doc = nextcloud()
        val x = requireNotNull(doc.manifest).getJSONObject("x")
        val native = x.remove("gocassini.com") as JSONObject
        native.remove("recordingDetails")
        x.put("codemyriad.io", native.put("schema", 1).put("meeting", JSONObject()))
        assertEquals(null, doc.transcriptStyle())
        assertEquals(TranscriptStyle.VERBATIM, doc.transcriptStyle("t2"))
    }

    @Test fun anOpaqueSharedDomainCannotResurrectAnOldAlternate() {
        for (bound in listOf(false, true)) {
            val doc = nextcloud()
            val manifest = requireNotNull(doc.manifest)
            val x = manifest.getJSONObject("x")
            val native = x.remove("gocassini.com") as JSONObject
            native.remove("recordingDetails")
            if (!bound) native.remove("transcriptStylePayloads")
            x.put("codemyriad.io", native.put("schema", 1).put("meeting", JSONObject()))
            x.put("gocassini.com", JSONObject.NULL)
            PortableStyles.mirror(manifest, doc, "t1")
            assertEquals(TranscriptStyle.VERBATIM, doc.transcriptStyle("t2"))
            PortableStyles.mirror(manifest, doc, "t1", mapOf("t2" to null))
            assertEquals(null, doc.transcriptStyle("t2"))
            assertEquals(JSONObject.NULL, x.get("gocassini.com"))
        }
    }

    @Test fun writingSharedFactsLeavesUnknownLibraryDataUntouched() {
        for (unknown in listOf("private", JSONArray(), JSONObject.NULL)) {
            val doc = nextcloud()
            val manifest = requireNotNull(doc.manifest)
            val x = manifest.getJSONObject("x").put("codemyriad.io", unknown)
            val write = WritingDownFacts(50, false, CohereFinalProfile.VAD_FINAL, false, 1)
            RecordingDetails.applyWritingDown(manifest, write)
            MarkedMoments.apply(manifest, listOf(MarkedMoment("m1", 10)))
            PortableStyles.mirror(manifest, doc, "t2")
            assertEquals(unknown, x.get("codemyriad.io"))
            assertEquals(TranscriptStyle.VERBATIM, RecordingDetails.style(manifest, "t2", "t2"))
        }
    }

    @Test fun rewriteStylesWithTheirPayloads() {
        val cases = policy.getJSONArray("portableWriteCases")
        for (index in 0 until cases.length()) {
            val case = cases.getJSONObject(index)
            val before = case.getJSONObject("before")
            val copy = JSONObject(before.toString())
            applyAction(copy, before.document(), case.getJSONObject("action"))
            assertTrue("${case.getString("id")}: $copy", case.getJSONObject("after").similar(copy))
        }
    }

    private fun applyAction(copy: JSONObject, previous: ZirmetoDocument, action: JSONObject) {
        val x = copy.getJSONObject("x")
        val payloads = copy.getJSONObject("payloads")
        val id = action.optString("id")
        val op = action.getString("op")
        when (op) {
            "firstRename" -> x.put("codemyriad.io", JSONObject().put("schema", 1).put("meeting", JSONObject()))
            "switch" -> copy.put("defaultId", id)
            "remove" -> payloads.remove(id)
            "put", "reencode" -> payloads.put(id, action.getString("sha256"))
            "strip" -> {
                val manifest = requireNotNull(copy.document().manifest)
                PortableStyles.stripPrivateData(manifest)
                copy.put("x", manifest.optJSONObject("x") ?: JSONObject())
                return
            }
            else -> error(op)
        }
        action.optJSONObject("nativeWrite")?.let {
            x.getJSONObject("codemyriad.io").getJSONObject("meeting")
                .put("recordingDetails", JSONObject().put("writingDown", it))
        }
        val replacements = when (op) {
            "put" -> mapOf(id to TranscriptStyle.parse(action.optString("style")))
            "reencode" -> mapOf(id to previous.transcriptStyle(id))
            else -> emptyMap()
        }
        val manifest = requireNotNull(copy.document().manifest)
        PortableStyles.mirror(manifest, previous, copy.getString("defaultId"), replacements)
    }
}
