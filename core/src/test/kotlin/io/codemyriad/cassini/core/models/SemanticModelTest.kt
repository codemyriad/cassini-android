package io.codemyriad.cassini.core.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class SemanticModelTest {
    @Test fun sharedInt8BundleIsAnIndependentDownload() {
        val model = ModelCatalog.SEMANTIC_SEARCH
        assertEquals("embeddinggemma-2-text-int8", model.id)
        assertEquals(288733465L, model.downloadBytes)
        assertEquals(318909106L, model.artifactBytes)
        val filenames = listOf("model_quantized.onnx", "model_quantized.onnx_data", "tokenizer.model")
        assertEquals(filenames, model.artifacts.map { it.name })
        assertFalse(model in ModelPart.entries.flatMap { it.models })
    }
}
