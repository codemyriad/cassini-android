package io.codemyriad.cassini.core.asr

import io.codemyriad.cassini.core.format.Transcript
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/**
 * Fixture pins and offline language labeling conformance tests for D-1352: the
 * `codemyriad/cassini-gnome@c555771345984cd1cd4d2a4b66906658ea5324e9` fixtures as cassini-ux promoted them into
 * `vectors/transcription-parity/cohere-final-v1/` (D-1353), vendored in `third_party/cassini-ux` (D-1357).
 * The fixtures' span grouping and candidate acceptance cases belong to the retired `cohere-final-v1` selective context
 * profile (D-1394) and are no longer exercised; the language labeling cases still apply to `cohere-vad-final-v1`.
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

}
