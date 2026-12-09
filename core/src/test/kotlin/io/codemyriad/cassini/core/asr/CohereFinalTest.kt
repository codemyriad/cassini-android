package io.codemyriad.cassini.core.asr

import io.codemyriad.cassini.core.format.Transcript
import io.codemyriad.cassini.core.format.Word
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/**
 * Portable policy vectors and offline language labeling conformance tests for D-1352: the
 * `codemyriad/cassini-gnome@c555771345984cd1cd4d2a4b66906658ea5324e9` fixtures as cassini-ux promoted them into
 * `vectors/transcription-parity/cohere-final-v1/` (D-1353), vendored in `third_party/cassini-ux` (D-1357).
 */
class CohereFinalTest {
    private fun fixtureDir(): File {
        val dir = File("../third_party/cassini-ux/vectors/transcription-parity/cohere-final-v1")
        assertTrue("Pinned cassini-ux cohere-final-v1 vectors missing at $dir", dir.isDirectory)
        return dir
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun pinnedFixturesMatchUpstreamManifest() {
        // The D-1353 vectors promote the cassini-gnome@c5557713 fixtures byte for byte into cassini-ux (D-1357).
        val vendor = File("../third_party/cassini-ux")
        val files = JSONObject(File(vendor, "UPSTREAM.json").readText()).getJSONObject("files")
        for (name in listOf("policy.json", "italian.wav", "italian-final.json")) {
            val entry = files.getJSONObject("vectors/transcription-parity/cohere-final-v1/$name")
            val actual = sha256(File(fixtureDir(), name).readBytes())
            assertEquals("Fixture $name hash mismatch", entry.getString("sha256"), actual)
        }

        val formatting = File(vendor, "vectors/transcription-parity/formatting-and-language-vectors.json")
        val lidPin = JSONObject(formatting.readText()).getString("lidAssetSha256")
        assertEquals(CohereLanguage.PIN, lidPin)
        val lidBytes = CohereLanguage::class.java
            .getResourceAsStream(CohereLanguage.RESOURCE_PATH)!!
            .use { it.readBytes() }
        assertEquals("Bundled lid.176.ftz hash mismatch", lidPin, sha256(lidBytes))
    }

    @Test
    fun policyGroupVectorsMatchExactly() {
        val vectors = JSONObject(File(fixtureDir(), "policy.json").readText())
        assertEquals(CohereFinal.PROFILE, vectors.getString("profile"))
        val groups = vectors.getJSONArray("groups")
        for (i in 0 until groups.length()) {
            val c = groups.getJSONObject(i)
            val name = c.getString("name")
            val spans = parseSpans(c.getJSONArray("spans"))
            val presence = if (c.has("presence") && !c.isNull("presence")) {
                val arr = c.getJSONArray("presence")
                List(arr.length()) { idx ->
                    val pair = arr.getJSONArray(idx)
                    SampleRange(pair.getLong(0), pair.getLong(1))
                }
            } else {
                null
            }
            val ownership = if (c.has("ownershipWindows") && !c.isNull("ownershipWindows")) {
                val arr = c.getJSONArray("ownershipWindows")
                List(arr.length()) { idx ->
                    val pair = arr.getJSONArray(idx)
                    val end = if (pair.isNull(1)) null else pair.getDouble(1)
                    OwnershipWindow(pair.getDouble(0), end)
                }
            } else {
                null
            }
            val context = CohereTrackContext(
                offsetMs = c.optDouble("offsetMs", 0.0),
                presence = presence,
                ownershipWindows = ownership,
                multiFile = c.optBoolean("multiFile", false),
            )
            val expectedLengths = c.getJSONArray("lengths").let { arr -> List(arr.length()) { arr.getInt(it) } }
            val actualLengths = CohereFinal.groups(spans, context).map { it.size }
            assertEquals("Group policy case '$name'", expectedLengths, actualLengths)
        }
    }

    @Test
    fun policyCandidateVectorsMatchExactly() {
        val vectors = JSONObject(File(fixtureDir(), "policy.json").readText())
        val candidate = vectors.getJSONObject("candidate")
        val parts = parseSpans(candidate.getJSONArray("spans"))
        val offsetMs = candidate.getDouble("offsetMs")
        val cases = candidate.getJSONArray("cases")
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val name = c.getString("name")
            val wordsArr = c.getJSONArray("words")
            val words = List(wordsArr.length()) { idx ->
                val w = wordsArr.getJSONArray(idx)
                Word("source", w.getLong(0), w.getLong(1), w.getString(2))
            }
            assertEquals("Candidate case '$name'", c.getBoolean("accept"), CohereFinal.accept(words, parts, offsetMs))
        }
    }

    @Test
    fun repetitionAndWordRateBounds() {
        val parts = listOf(CohereSpan(0, 16_000), CohereSpan(24_000, 40_000))
        fun ok(tokens: List<String>): Boolean =
            CohereFinal.accept(tokens.map { Word("source", 0, 100, it) }, parts, 0.0)

        assertTrue(ok(List(7) { "no" }))
        assertFalse(ok(List(8) { "no" }))
        assertTrue(ok(listOf("a", "b", "a", "b", "a", "b")))
        assertFalse(ok(listOf("a", "b", "a", "b", "a", "b", "a", "b")))
        assertTrue(ok((0 until 20).map { it.toString() }))
        assertFalse(ok((0 until 21).map { it.toString() }))
    }

    @Test
    fun ownershipOnIndividualPhysicalSpanPreventsMerge() {
        val parts = listOf(CohereSpan(0, 16_000), CohereSpan(24_000, 40_000))
        val context = CohereTrackContext(physicalSpanHasOwnership = true)
        assertEquals(listOf(listOf(parts[0]), listOf(parts[1])), CohereFinal.groups(parts, context))
    }

    @Test
    fun policyLanguageVectorsMatchInBothTrackOrders() {
        val vectors = JSONObject(File(fixtureDir(), "policy.json").readText())
        val cases = vectors.getJSONArray("language")
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val tracksArr = c.getJSONArray("tracks")
            val tracks = List(tracksArr.length()) { tracksArr.getString(it) }
            val expected = c.getString("label")
            for (reverse in listOf(false, true)) {
                val evidence = CohereLanguage.Evidence()
                val indices = if (reverse) tracks.indices.reversed() else tracks.indices
                for (t in indices) {
                    evidence.addTexts(t, tracks[t].split(" "))
                }
                assertEquals("Language case $i (reverse=$reverse)", expected, evidence.finish())
            }
        }
    }

    @Test
    fun damagedLanguageModelDegradesToUndWithoutThrowing() {
        val evidence = CohereLanguage.Evidence { null }
        evidence.addTexts(0, listOf("Buongiorno a tutti oggi parliamo della nostra prossima riunione"))
        assertEquals(Transcript.UNDETERMINED, evidence.finish())
    }

    @Test
    fun languageFilterIgnoresLongTokensLabelsAndEos() {
        val evidence = CohereLanguage.Evidence()
        val tooLong = "a".repeat(129)
        evidence.addTexts(0, listOf(tooLong, "__label__en", "</s>", "Ciao"))
        // Only 1 surviving token ("Ciao") < 4 -> abstains with "und".
        assertEquals(Transcript.UNDETERMINED, evidence.finish())
    }

    private fun parseSpans(arr: org.json.JSONArray): List<CohereSpan> =
        List(arr.length()) { idx ->
            val pair = arr.getJSONArray(idx)
            CohereSpan(pair.getLong(0), pair.getLong(1))
        }
}
