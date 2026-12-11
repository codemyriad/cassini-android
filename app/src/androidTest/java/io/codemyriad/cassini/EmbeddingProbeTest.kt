package io.codemyriad.cassini

import androidx.test.platform.app.InstrumentationRegistry
import io.codemyriad.cassini.core.models.ModelCatalog
import io.codemyriad.cassini.core.models.ModelCheck
import io.codemyriad.cassini.core.search.EmbeddingRecipe
import io.codemyriad.cassini.core.search.LibraryRelevance
import io.codemyriad.cassini.core.search.PromptTokenizer
import io.codemyriad.cassini.engine.search.EmbeddingNative
import io.codemyriad.cassini.test.NeedsModels
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

/** gocassini probe_golden.json, commit 6828ceb360603bf4adaa2f21125b06d3c35d5b17. */
class EmbeddingProbeTest {
    @NeedsModels
    @Test fun androidRuntimeMatchesTheFourReferenceEmbeddings() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as CassiniApplication
        val graph = app.graph
        val root = graph.paths.modelRoot
        val model = ModelCatalog.SEMANTIC_SEARCH
        if (!model.ready(root)) {
            graph.models.installSession { graph.models.installModelBlocking(model) { _, _ -> } }
        }
        ModelCheck().require(model, root)
        val asset = instrumentation.context.assets.open("probe_golden.json")
        val golden = asset.bufferedReader().use { JSONObject(it.readText()) }
        assertEquals(model.sourceSha256, golden.getString("revision"))
        val processor = EmbeddingNative.openTokenizer(model.path(root, "tokenizer.model"))
        try {
            val tokenizer = PromptTokenizer { EmbeddingNative.encode(processor, it.toByteArray(Charsets.UTF_8)) }
            val session = EmbeddingNative.openSession(model.path(root, "model_quantized.onnx"))
            try {
                checkReferences(golden, tokenizer, session)
                checkLibraryRetrieval(tokenizer, session)
            } finally {
                EmbeddingNative.closeSession(session)
            }
        } finally {
            EmbeddingNative.closeTokenizer(processor)
        }
    }

    private fun checkLibraryRetrieval(tokenizer: PromptTokenizer, session: Long) {
        fun codes(prompt: String): ByteArray {
            val ids = requireNotNull(EmbeddingRecipe.inputIds(tokenizer, prompt))
            return requireNotNull(EmbeddingRecipe.quantize(EmbeddingNative.embed(session, ids)))
        }

        val schedule = codes(EmbeddingRecipe.passagePrompt("schedule"))
        val train = codes(EmbeddingRecipe.passagePrompt("The train leaves the station."))
        fun checkQuery(query: String, passage: ByteArray, expected: Boolean) {
            val queryCode = codes(requireNotNull(EmbeddingRecipe.queryPrompt(query)))
            val score = EmbeddingRecipe.cosine(queryCode, passage)
            val minimum = LibraryRelevance.minimumForQuery(queryCode)
            val norm = EmbeddingRecipe.squaredNorm(passage, 0)
            val accepted = LibraryRelevance.accepts(score, minimum, passage, 0, norm)
            assertEquals("$query (cosine $score)", expected, accepted)
        }

        checkQuery("timetable", schedule, true)
        checkQuery("railway timetable", train, true)
        for (query in listOf("qzx", "asdfghjkl", "dentist appointment toothache")) {
            checkQuery(query, schedule, false)
            checkQuery(query, train, false)
        }
    }

    private fun checkReferences(golden: JSONObject, tokenizer: PromptTokenizer, session: Long) {
        val texts = golden.getJSONArray("texts")
        assertEquals(4, texts.length())
        for (i in 0 until texts.length()) {
            val prompt = golden.getString("prompt") + texts.getString(i)
            val ids = requireNotNull(EmbeddingRecipe.inputIds(tokenizer, prompt))
            val expected = golden.getJSONArray("ids").getJSONArray(i)
            assertArrayEquals("tokens for probe $i", LongArray(expected.length()) { expected.getLong(it) }, ids)
            val output = EmbeddingNative.embed(session, ids)
            val reference = golden.getJSONArray("vectors").getJSONArray(i)
            assertEquals(reference.length(), output.size)
            val dot = output.indices.sumOf { output[it] * reference.getDouble(it) }
            val outputSquaredNorm = output.sumOf { it.toDouble() * it }
            val referenceSquaredNorm = output.indices.sumOf { index ->
                val value = reference.getDouble(index)
                value * value
            }
            val cosine = dot / sqrt(outputSquaredNorm * referenceSquaredNorm)
            assertTrue("probe $i cosine $cosine", cosine >= 0.9995)
        }
    }
}
