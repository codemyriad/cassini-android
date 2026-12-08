package io.codemyriad.cassini.data.models

import android.util.Log
import io.codemyriad.cassini.core.models.ModelCatalog
import io.codemyriad.cassini.core.models.ModelDescriptor
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/** D86: reclaim the retired model only after the replacement has its durable verified marker. */
internal fun removeRetiredParakeet(root: File) =
    removeRetired(root, ModelCatalog.PARAKEET, ModelCatalog.LEGACY_PARAKEET_DIST_ID)

/** D-1226: the Silero v4 detector, once the v6.3 detector has its durable verified marker. */
internal fun removeRetiredDetector(root: File) = removeRetired(root, ModelCatalog.VAD, ModelCatalog.LEGACY_VAD_DIST_ID)

/**
 * D117: deletes the installs of [models] under [root], each marker first, so a model is never left looking ready with
 * part of its files gone. Throws the first [IOException]; what is already deleted stays deleted.
 */
internal fun removeModels(root: File, models: List<ModelDescriptor>) {
    for (model in models) {
        val directory = model.directory(root)
        val marker = File(directory, model.markerFile)
        if (marker.exists() && !marker.delete()) throw IOException("Could not delete ${model.id}'s marker")
        deleteTree(directory.toPath())
    }
}

private fun removeRetired(root: File, replacement: ModelDescriptor, retiredId: String) {
    try {
        if (!replacement.ready(root)) return
        deleteTree(File(root, "${ModelDescriptor.MODELS_DIRECTORY}/$retiredId").toPath())
    } catch (error: IOException) {
        // A valid replacement stays usable; refresh retries any leftover cleanup.
        Log.w("RetiredModels", "Could not remove retired $retiredId install", error)
    }
}

/** Deletes [top] and everything under it, if it exists. No FOLLOW_LINKS: a symlink inside never removes its target. */
private fun deleteTree(top: Path) {
    if (!Files.exists(top, LinkOption.NOFOLLOW_LINKS)) return
    Files.walkFileTree(
        top,
        object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.delete(file)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, error: IOException?): FileVisitResult {
                if (error != null) throw error
                Files.delete(dir)
                return FileVisitResult.CONTINUE
            }
        },
    )
}
