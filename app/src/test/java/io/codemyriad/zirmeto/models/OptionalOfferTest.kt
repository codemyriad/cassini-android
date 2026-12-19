package io.codemyriad.zirmeto.models

import io.codemyriad.zirmeto.core.models.ArtifactFetcher
import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.core.models.ModelDescriptor
import io.codemyriad.zirmeto.ui.models.OptionalModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile

class OptionalOfferTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun titleDownloadRequiresExperimentalUnlockAndTitleMode() {
        assertEquals(false, showTitleDownload(unlocked = false, summaryPreview = false))
        assertEquals(true, showTitleDownload(unlocked = true, summaryPreview = false))
        assertEquals(false, showTitleDownload(unlocked = true, summaryPreview = true))
        assertEquals(false, showTitleDownload(unlocked = false, summaryPreview = true))
    }

    private fun ready(model: ModelDescriptor) {
        val home = model.directory(folder.root).apply { mkdirs() }
        model.artifacts.forEach { file ->
            RandomAccessFile(File(home, file.name), "rw").use { it.setLength(file.size) }
        }
        File(home, model.markerFile).writeText(model.markerValue)
    }

    @Test fun nanoIncludesOnlyMissingDependenciesAndUsesItsOwnPreflight() {
        val vad = ModelCatalog.VAD
        val nano = ModelCatalog.COHERE_NANO
        val fresh = checkNotNull(optionalOffer(OptionalModel.NANO, folder.root))
        assertEquals(vad.downloadBytes + nano.downloadBytes, fresh.optionalBytes)
        assertEquals(vad.installBytes + nano.installBytes + ArtifactFetcher.SLACK_BYTES, fresh.requiredFreeBytes)
        ready(nano)
        assertEquals(vad.downloadBytes, optionalOffer(OptionalModel.NANO, folder.root)?.optionalBytes)
        ready(vad)
        assertNull(optionalOffer(OptionalModel.NANO, folder.root))
    }

    @Test fun titleDeductsKeptBytesFromSpaceButSearchUsesTheFullPeak() {
        val title = ModelCatalog.TITLE_REFINEMENT
        val search = ModelCatalog.SEMANTIC_SEARCH
        for (model in listOf(title, search)) {
            val home = model.directory(folder.root).apply { mkdirs() }
            File(home, "${model.artifacts.first().download!!.name}.part").writeBytes(ByteArray(1024))
        }
        val offer = checkNotNull(optionalOffer(OptionalModel.TITLE, folder.root))
        assertEquals(title.downloadBytes - 1024, offer.optionalBytes)
        assertEquals(title.installBytes + ArtifactFetcher.SLACK_BYTES - 1024, offer.requiredFreeBytes)
        val meaning = checkNotNull(optionalOffer(OptionalModel.SEARCH, folder.root))
        assertEquals(search.downloadBytes - 1024, meaning.optionalBytes)
        assertEquals(search.installBytes + ArtifactFetcher.SLACK_BYTES, meaning.requiredFreeBytes)
    }
}
