package io.codemyriad.cassini.search

import io.codemyriad.cassini.core.models.ModelCheck
import io.codemyriad.cassini.core.search.EmbeddingRecipe
import io.codemyriad.cassini.engine.search.EmbeddingRuntime
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

internal class TrackingEmbeddingRuntime : EmbeddingRuntime {
    var opens = 0
    var closes = 0
    var tokenizersClosed = 0
    var output: (Int) -> Float = { 1f }
    var onEmbed: () -> Unit = {}

    override fun openTokenizer(path: String) = 1L
    override fun encode(handle: Long, utf8: ByteArray) = longArrayOf(123)
    override fun closeTokenizer(handle: Long) { tokenizersClosed++ }
    override fun openSession(path: String) = (++opens).toLong()
    override fun closeSession(session: Long) { closes++ }
    override fun embed(session: Long, ids: LongArray): FloatArray {
        onEmbed()
        return FloatArray(EmbeddingRecipe.OUTPUT_DIMENSIONS, output)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class InstalledPassageEmbeddersTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun queriesRenewTheIdleTimeoutAndRetirementInvalidatesOldHandles() = runTest {
        val native = TrackingEmbeddingRuntime()
        var installed = true
        var allowed = true
        val models = InstalledPassageEmbedders(folder.root, { installed }, { allowed }, this, ModelCheck()) { native }
        val model = requireNotNull(models.current())
        val ids = model.tokenizer.encode("question")
        val idle = InstalledPassageEmbedders.QUERY_IDLE_MS
        model.embedQuery(ids)
        advanceTimeBy(idle - 1)
        model.embedQuery(ids)
        advanceTimeBy(idle - 1)
        assertEquals(1, native.opens)
        assertEquals(0, native.closes)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(1, native.closes)
        allowed = false
        assertThrows(IllegalStateException::class.java) { model.embed(ids) }
        assertEquals(1, native.opens)
        allowed = true
        model.embed(ids)
        installed = false
        models.retire()
        assertNull(models.current())
        assertEquals(2, native.closes)
        assertEquals(1, native.tokenizersClosed)
        installed = true
        requireNotNull(models.current()).embed(ids)
        assertThrows(IllegalStateException::class.java) { model.tokenizer.encode("retired") }
        assertThrows(IllegalStateException::class.java) { model.embed(ids) }
        models.retire()
        assertEquals(3, native.closes)
    }
}
