package io.codemyriad.cassini

import androidx.test.platform.app.InstrumentationRegistry
import io.codemyriad.cassini.core.llm.LlamaLaunch
import io.codemyriad.cassini.core.llm.LlmMessage
import io.codemyriad.cassini.core.llm.LlmRequest
import io.codemyriad.cassini.engine.llm.LlamaSession
import io.codemyriad.cassini.test.CiSmoke
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.FutureTask
import kotlin.concurrent.thread

@CiSmoke
class LlamaSessionDeviceTest {
    @Test fun loadDecodeStopAndRelease() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val file = File.createTempFile("stories", ".gguf", instrumentation.targetContext.cacheDir)
        try {
            exercise(file)
        } finally {
            file.delete()
        }
    }

    private fun exercise(file: File) {
        file.writeBytes(tinyLlama())
        val launch = LlamaLaunch(ctxSize = 16_384, kvCache = "q8_0", flashAttn = true, thinkingBudget = 0)
        val request = LlmRequest(listOf(LlmMessage.user("Once upon a time")), maxTokens = 8)
        LlamaSession("stories").use { session ->
            session.load(file.path, launch)
            assertTrue(session.countTokens("Once upon a time") > 0)
            val result = session.complete(request)
            assertTrue(result.promptTokens > 0)
            assertEquals(request.maxTokens, result.completionTokens)
            assertEquals("a".repeat(request.maxTokens), result.content)
            session.pauseDecodeForTest()
            val reached = FutureTask {
                try {
                    session.awaitDecodeForTest()
                } finally {
                    session.stop()
                }
            }
            thread { reached.run() }
            try {
                assertThrows(IllegalStateException::class.java) { session.complete(request) }
            } finally {
                assertTrue(reached.get())
            }
            assertThrows(IllegalStateException::class.java) { session.complete(request) }
        }
        LlamaSession("stories").use { session ->
            session.stop()
            assertThrows(IllegalStateException::class.java) { session.load(file.path, launch) }
        }
    }
}
