package io.codemyriad.zirmeto.core.models

import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.UserFacingException
import io.codemyriad.zirmeto.core.requireUser
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * The installer checks all file hashes before it writes the marker. For the two downloaded speech models, check the
 * marker and file sizes on every open. This accepts same-size changes after installation and avoids reading hundreds
 * of megabytes before inference. Other models also get a full SHA-256 check once per process.
 *
 * On a mismatch, or a file that cannot be read, the marker and every damaged file are deleted, so the model shows as
 * missing and the next install downloads those files again, and [require] fails with [Failure.VERIFY]. A speech
 * model without its marker fails with [Failure.MODEL]. Other callers handle missing models at the native seam.
 * [digest] hashes a file (`ArtifactFetcher.digest`, which stops on interruption with [Failure.CANCELLED]).
 */
class ModelCheck(private val digest: (File) -> String = { ArtifactFetcher.digest(it) }) {
    private val passed: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** One model is hashed at a time: two seams that open together do not hash the same files twice. */
    private val lock = Any()

    /** A speech model can be removed or truncated even after an earlier successful check. */
    fun require(model: ModelDescriptor, modelRoot: File) {
        val home = model.directory(modelRoot)
        if (model == ModelCatalog.COHERE_NANO || model == ModelCatalog.PARAKEET) {
            requireUser(!Thread.currentThread().isInterrupted, Failure.CANCELLED)
            requireUser(model.hasMarker(modelRoot), Failure.MODEL)
            checkFiles(model, home, verifyHash = false)
            return
        }
        val key = home.absolutePath
        if (key in passed) return
        synchronized(lock) {
            val marker = File(home, model.markerFile)
            // Checked again under the lock: another seam may have hashed it meanwhile. No marker: not installed.
            if (key in passed || !marker.isFile) return@synchronized
            checkFiles(model, home, verifyHash = true)
            passed += key
        }
    }

    private fun checkFiles(model: ModelDescriptor, home: File, verifyHash: Boolean) {
        val damaged = model.artifacts.filterNot { artifact ->
            artifact.installedIn(home) && (!verifyHash || matchesHash(File(home, artifact.name), artifact))
        }
        requireUser(!Thread.currentThread().isInterrupted, Failure.CANCELLED)
        if (damaged.isNotEmpty()) {
            File(home, model.markerFile).delete()
            damaged.forEach { File(home, it.name).delete() }
            val names = damaged.joinToString { it.name }
            throw UserFacingException(Failure.VERIFY, "${model.directory} no longer matches its pins: $names")
        }
    }

    /**
     * Whether [file] has [artifact]'s SHA-256. A file that cannot be read (EIO from a bad flash block) is
     * damaged too; a cancel ([Failure.CANCELLED]) still ends the check.
     */
    private fun matchesHash(file: File, artifact: Artifact): Boolean = try {
        digest(file) == artifact.sha256
    } catch (_: IOException) {
        false
    }

    /** Whether [model] passed a full hash check in this process. Speech model size checks are never cached. */
    fun passed(model: ModelDescriptor, modelRoot: File): Boolean = model.directory(modelRoot).absolutePath in passed
}
