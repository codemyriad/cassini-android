package io.codemyriad.zirmeto.core.models

import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.UserFacingException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.security.MessageDigest

/** Installed speech models use sizes. Other models still require a hash before the first native load. */
class ModelCheckTest {
    @get:Rule val folder = TemporaryFolder()

    private val encoder = ByteArray(10_000) { (it * 7).toByte() }
    private val tokens = "a 0\nb 1\n".toByteArray()

    private fun sha256(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private val model = ModelDescriptor(
        "test-model",
        "c".repeat(64),
        listOf(
            Artifact("encoder.onnx", encoder.size.toLong(), sha256(encoder)),
            Artifact("tokens.txt", tokens.size.toLong(), sha256(tokens)),
        ),
    )

    private val hashed = mutableListOf<String>()
    private val check = ModelCheck { file ->
        hashed += file.name
        ArtifactFetcher.digest(file)
    }

    private fun install(root: File): File = model.directory(root).apply {
        mkdirs()
        File(this, "encoder.onnx").writeBytes(encoder)
        File(this, "tokens.txt").writeBytes(tokens)
        File(this, model.markerFile).writeText(model.markerValue)
    }

    private fun installSpeech(speech: ModelDescriptor): File = speech.directory(folder.root).apply {
        mkdirs()
        speech.artifacts.forEach { artifact ->
            RandomAccessFile(File(this, artifact.name), "rw").use { it.setLength(artifact.size) }
        }
        File(this, speech.markerFile).writeText(speech.markerValue)
    }

    @Test fun installedSpeechAcceptsSameSizeChangesButChecksEveryFileOnReopen() {
        val sizes = ModelCheck { error("Speech weights were hashed again") }
        for (speech in listOf(ModelCatalog.COHERE_NANO, ModelCatalog.PARAKEET)) {
            val home = installSpeech(speech)
            sizes.require(speech, folder.root)
            val last = File(home, speech.artifacts.last().name)
            RandomAccessFile(last, "rw").use { it.write(1) }
            sizes.require(speech, folder.root)
            RandomAccessFile(last, "rw").use { it.setLength(it.length() - 1) }
            val failure = assertThrows(UserFacingException::class.java) { sizes.require(speech, folder.root) }
            assertEquals(Failure.VERIFY, failure.failure)
            assertFalse(File(home, speech.markerFile).exists())
            assertFalse(last.exists())
            assertFalse(speech.ready(folder.root))
        }
    }

    @Test fun aMissingOrStaleSpeechMarkerNeverAuthorizesTheSizeCheck() {
        for (speech in listOf(ModelCatalog.COHERE_NANO, ModelCatalog.PARAKEET)) {
            val marker = File(installSpeech(speech), speech.markerFile)
            marker.delete()
            val missing = assertThrows(UserFacingException::class.java) { check.require(speech, folder.root) }
            assertEquals(Failure.MODEL, missing.failure)
            marker.writeText("a".repeat(speech.markerValue.length))
            val stale = assertThrows(UserFacingException::class.java) { check.require(speech, folder.root) }
            assertEquals(Failure.MODEL, stale.failure)
        }
        assertTrue(hashed.isEmpty())
    }

    @Test fun aLinkedSpeechFileCannotBorrowTheMarkerOrDeleteItsTarget() {
        val speech = ModelCatalog.COHERE_NANO
        val weights = File(installSpeech(speech), speech.artifacts.single().name)
        val target = File(folder.root, "external.gguf")
        Files.move(weights.toPath(), target.toPath())
        Files.createSymbolicLink(weights.toPath(), target.toPath())
        assertFalse(speech.ready(folder.root))
        val failure = assertThrows(UserFacingException::class.java) { check.require(speech, folder.root) }
        assertEquals(Failure.VERIFY, failure.failure)
        assertTrue(target.isFile)
        assertTrue(hashed.isEmpty())
    }

    @Test fun interruptedSpeechCheckDoesNotRemoveTheInstall() {
        val speech = ModelCatalog.PARAKEET
        installSpeech(speech)
        val cancelled = try {
            Thread.currentThread().interrupt()
            assertThrows(UserFacingException::class.java) { check.require(speech, folder.root) }
        } finally {
            Thread.interrupted()
        }
        assertEquals(Failure.CANCELLED, cancelled.failure)
        assertTrue(speech.ready(folder.root))
        assertTrue(hashed.isEmpty())
    }

    @Test fun anIntactModelIsHashedOnceAProcess() {
        val root = folder.root
        install(root)
        check.require(model, root)
        check.require(model, root)
        assertEquals(listOf("encoder.onnx", "tokens.txt"), hashed)
        assertTrue(check.passed(model, root))
    }

    @Test fun aDamagedFileLosesTheMarkerAndTheFileAndFailsTheCheck() {
        val root = folder.root
        val home = install(root)
        // Same size, other bytes: the marker and the sizes still say installed.
        File(home, "encoder.onnx").writeBytes(encoder.copyOf().also { it[0] = (it[0] + 1).toByte() })
        assertTrue(model.ready(root))
        try {
            check.require(model, root)
            fail("A damaged model must not reach the native runtime")
        } catch (error: UserFacingException) {
            assertEquals(Failure.VERIFY, error.failure)
        }
        assertFalse(File(home, model.markerFile).exists())
        assertFalse(File(home, "encoder.onnx").exists())
        assertTrue("an intact file stays", File(home, "tokens.txt").isFile)
        assertFalse(model.ready(root))
        assertFalse(check.passed(model, root))

        // Installed again, the model passes.
        install(root)
        check.require(model, root)
        assertTrue(check.passed(model, root))
    }

    /** Review of #41: a file that cannot be read is damaged, not a storage error that repeats for ever. */
    @Test fun anUnreadableFileLosesTheMarkerAndTheFileAndFailsTheCheck() {
        val root = folder.root
        val home = install(root)
        var unreadable = true
        val reading = ModelCheck { file ->
            if (unreadable && file.name == "encoder.onnx") throw IOException("read failed: EIO (I/O error)")
            ArtifactFetcher.digest(file)
        }
        try {
            reading.require(model, root)
            fail("An unreadable model must not reach the native runtime")
        } catch (error: UserFacingException) {
            assertEquals(Failure.VERIFY, error.failure)
        }
        assertFalse(File(home, model.markerFile).exists())
        assertFalse(File(home, "encoder.onnx").exists())
        assertTrue(File(home, "tokens.txt").isFile)
        assertFalse(model.ready(root))

        // Installed again on good blocks, the model passes.
        unreadable = false
        install(root)
        reading.require(model, root)
        assertTrue(reading.passed(model, root))
    }

    @Test fun aCancelDuringTheCheckLeavesTheModelAlone() {
        val root = folder.root
        val home = install(root)
        val cancelled = ModelCheck { throw UserFacingException(Failure.CANCELLED) }
        try {
            cancelled.require(model, root)
            fail("A cancel ends the check")
        } catch (error: UserFacingException) {
            assertEquals(Failure.CANCELLED, error.failure)
        }
        assertTrue("a cancel is not damage", model.ready(root))
        assertTrue(File(home, "encoder.onnx").isFile)
        assertFalse(cancelled.passed(model, root))
    }

    @Test fun aModelWithoutItsMarkerIsLeftToTheSeam() {
        val root = folder.root
        File(install(root), model.markerFile).delete()
        check.require(model, root)
        assertTrue("nothing is hashed for a model that is not installed", hashed.isEmpty())
        assertFalse(check.passed(model, root))
    }
}
