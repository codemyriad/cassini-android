package io.codemyriad.zirmeto.core.format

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
