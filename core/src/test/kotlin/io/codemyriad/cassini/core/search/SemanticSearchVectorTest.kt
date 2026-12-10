package io.codemyriad.cassini.core.search

import io.codemyriad.cassini.core.format.Word
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalDate

/**
 * Every case of the vendored cassini-ux D119 vectors (`vectors/semantic-search/cases.json`, pinned in
 * `third_party/cassini-ux/UPSTREAM.json`): `turn-1` chunking with the fixture token oracle, int8 quantization,
 * exact cosines, filtered hybrid RRF over three meeting snapshots, and EmbedKey digests.
 */
class SemanticSearchVectorTest {
    private val cases: JSONObject = run {
        val file = File(System.getProperty("cassini.uxVendor"), "vectors/semantic-search/cases.json")
        assertTrue("Missing vendored vectors at $file", file.isFile)
        JSONObject(file.readText(Charsets.UTF_8))
    }

    @Test fun chunking() {
        val all = cases.getJSONArray("chunking")
        assertEquals(3, all.length())
        for (case in all.objects()) {
            val name = case.getString("name")
            val prefixCost = case.getInt("prefixCost")
            val costs = case.getJSONObject("wordCosts")
            val oracle = PassageTokens { text -> 2 + prefixCost + text.split(" ").sumOf { costs.optInt(it, 1) } }
            val items = case.optJSONArray("items")?.objects()?.map {
                Word(it.getString("speaker"), it.getLong("startMs"), it.getLong("endMs"), it.getString("text"))
            }
            val actual = PassageChunker.chunk(items, oracle)
            val expected = case.getJSONArray("expected").objects()
            assertEquals(name, expected.size, actual.size)
            expected.zip(actual).forEachIndexed { ordinal, (want, got) ->
                assertEquals(name, ordinal, got.ordinal)
                assertEquals(name, want.getString("speaker"), got.speaker)
                assertEquals(name, want.getJSONArray("turns").ints(), got.turns)
                assertEquals(name, want.getJSONArray("positions").ints(), got.positions)
                assertEquals(name, want.getString("text"), got.text)
                assertEquals(name, want.getLong("start"), got.startMs)
                assertEquals(name, want.getLong("end"), got.endMs)
                assertEquals(name, want.getBoolean("dense"), got.dense)
            }
        }
    }

    @Test fun quantization() {
        val all = cases.getJSONArray("vectors").objects()
        assertTrue(all.isNotEmpty())
        for (case in all) {
            val row = FloatArray(EmbeddingRecipe.OUTPUT_DIMENSIONS)
            val input = case.getJSONObject("input")
            input.keys().forEach { row[it.toInt()] = input.getDouble(it).toFloat() }
            val codes = EmbeddingRecipe.quantize(row)
            if (case.isNull("codes")) {
                assertNull(codes)
            } else {
                val expected = ByteArray(EmbeddingRecipe.DIMENSIONS)
                val sparse = case.getJSONObject("codes")
                sparse.keys().forEach { expected[it.toInt()] = sparse.getInt(it).toByte() }
                assertArrayEquals(expected, codes)
            }
        }
    }

    @Test fun cosines() {
        val all = cases.getJSONArray("cosines").objects()
        assertTrue(all.isNotEmpty())
        for (case in all) {
            val score = EmbeddingRecipe.cosine(expand(case.getJSONArray("a")), expand(case.getJSONArray("b")))
            assertEquals(case.toString(), case.getDouble("score"), score, 1e-12)
        }
    }

    @Test fun queries() {
        val rows = cases.getJSONArray("rows").objects()
        val passages = rows.map {
            ScoredPassage(
                PassageId(it.getString("recording_id"), it.getInt("ordinal")),
                it.getString("speaker"),
                it.optDoubleOrNull("lexical"),
                it.optDoubleOrNull("dense"),
            )
        }
        // Visibility and the recorded date are per row in the fixture; speakers come from the selected snapshot.
        val rowOf = passages.zip(rows).toMap()
        val snapshots = cases.getJSONObject("meetings")
        val all = cases.getJSONArray("queries").objects()
        assertTrue(all.size >= 9)
        for (case in all) {
            val meetings = snapshots.getJSONObject(case.optString("snapshot", "current"))
            val speakersOf = meetings.keys().asSequence().associateWith { id ->
                val meeting = meetings.getJSONObject(id)
                val speakers = meeting.getJSONArray("speakers").objects()
                val merges = meeting.optJSONArray("speakerMerges")?.objects().orEmpty()
                    .map { SpeakerMergeReplay.Merge(it.getString("from"), it.getString("into")) }
                SpeakerMergeReplay.resolve(speakers.map { it.getString("id") }, merges) to
                    speakers.filter { it.optBoolean("background") }.mapTo(HashSet()) { it.getString("id") }
            }
            val stateOf = { passage: ScoredPassage ->
                val row = rowOf.getValue(passage)
                val (resolved, background) = speakersOf[passage.id.recordingId] ?: (emptyMap<String, String>() to emptySet<String>())
                RecordingState(
                    visible = row.getBoolean("visible"),
                    date = row.optStringOrNull("date")?.let(LocalDate::parse),
                    resolved = resolved,
                    background = background,
                )
            }
            val filters = case.getJSONObject("filters")
            val speaker = filters.optJSONObject("speaker")
            val actual = HybridSearch.search(
                case.getString("query"),
                passages,
                stateOf,
                PassageFilters(
                    speaker = speaker?.let { SpeakerRef(it.getString("recording_id"), it.getString("id")) },
                    dateFrom = filters.optStringOrNull("date_from")?.let(LocalDate::parse),
                    dateTo = filters.optStringOrNull("date_to")?.let(LocalDate::parse),
                    recordingId = filters.optStringOrNull("recording_id"),
                ),
            ).map { listOf(it.id.recordingId, it.id.ordinal, it.score.toString()) }
            val expected = case.getJSONArray("expected").let { results ->
                (0 until results.length()).map { i ->
                    val result = results.getJSONArray(i)
                    listOf(result.getString(0), result.getInt(1), result.getString(2))
                }
            }
            assertEquals(case.toString(), expected, actual)
        }
    }

    @Test fun embedKeys() {
        val all = cases.getJSONArray("keys").objects()
        assertEquals(5, all.size)
        for (case in all) {
            val fields = case.getJSONArray("fields").let { array -> (0 until array.length()).map(array::getString) }
            assertEquals(case.getString("digest"), EmbedKey.digest(fields))
            assertEquals(case.getString("digest"), EmbedKey.of(fields[0], fields[1], fields[2], fields[3]))
        }
    }

    private fun expand(runs: JSONArray): ByteArray {
        val values = runs.arrays().flatMap { run -> List(run.getInt(1)) { run.getInt(0).toByte() } }
        assertEquals(EmbeddingRecipe.DIMENSIONS, values.size)
        return values.toByteArray()
    }

    private fun JSONArray.objects(): List<JSONObject> = (0 until length()).map(::getJSONObject)

    private fun JSONArray.arrays(): List<JSONArray> = (0 until length()).map(::getJSONArray)

    private fun JSONArray.ints(): List<Int> = (0 until length()).map(::getInt)

    private fun JSONObject.optDoubleOrNull(name: String): Double? = if (isNull(name)) null else getDouble(name)

    private fun JSONObject.optStringOrNull(name: String): String? = if (isNull(name)) null else getString(name)
}
