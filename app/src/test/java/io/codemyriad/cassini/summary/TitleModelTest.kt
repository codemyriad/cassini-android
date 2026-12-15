package io.codemyriad.cassini.summary

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import io.codemyriad.cassini.AppGraph
import io.codemyriad.cassini.core.format.DocumentState
import io.codemyriad.cassini.core.library.AudioKind
import io.codemyriad.cassini.core.library.Origin
import io.codemyriad.cassini.core.llm.LlamaLaunch
import io.codemyriad.cassini.core.llm.LlmCompletion
import io.codemyriad.cassini.core.llm.LlmRequest
import io.codemyriad.cassini.core.llm.LocalLlmTiers
import io.codemyriad.cassini.core.models.ModelCheck
import io.codemyriad.cassini.core.models.ModelDescriptor
import io.codemyriad.cassini.data.AppPaths
import io.codemyriad.cassini.data.CassiniDispatchers
import io.codemyriad.cassini.data.db.NoteCache
import io.codemyriad.cassini.data.db.NoteEntity
import io.codemyriad.cassini.data.db.SpeakerEntity
import io.codemyriad.cassini.data.db.VariantEntity
import io.codemyriad.cassini.data.db.WordEntity
import io.codemyriad.cassini.data.models.ModelFetcher
import io.codemyriad.cassini.engine.llm.SummarySession
import io.codemyriad.cassini.models.PhoneMemory
import io.codemyriad.cassini.processing.AppVisibility
import io.codemyriad.cassini.testing.NoUncaughtCoroutines
import io.codemyriad.cassini.ui.theme.CassiniTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.CopyOnWriteArrayList

/** D-1535: the opt-in title model in a normal build, from its Settings row to a published title. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-rUS-w390dp-h844dp-xhdpi")
class TitleModelTest {
    @get:Rule(order = Int.MIN_VALUE)
    val uncaught = NoUncaughtCoroutines()

    @get:Rule(order = 0)
    val folder = TemporaryFolder()

    @get:Rule(order = 1)
    val rule = createComposeRule()

    private lateinit var graph: AppGraph
    private val models get() = graph.summaries.models
    private val root get() = graph.paths.modelRoot
    private val fetched = CopyOnWriteArrayList<String>()
    private val session = RecordingSession()
    private val visibility = object : AppVisibility {
        override val visible = MutableStateFlow(false)
    }

    @Before fun setup() = runBlocking(Dispatchers.IO) {
        val config = AppGraph.Config(
            paths = AppPaths(folder.newFolder(), folder.newFolder(), modelRoot = folder.newFolder()),
            dispatchers = CassiniDispatchers(Dispatchers.IO, Dispatchers.Default, Dispatchers.Unconfined),
            fetcher = ModelFetcher { model, directory, progress ->
                fetched += model.id
                writeArtifact(model, directory)
                progress(model.downloadBytes, true)
            },
            network = { true },
            modelCheck = ModelCheck { titleModel.sourceSha256 },
            processing = AppGraph.ProcessingHooks(visibility = visibility),
        )
        // No -PsummaryPreview: this is what every normal build runs.
        assertFalse(config.summaryPreview)
        graph = AppGraph(ApplicationProvider.getApplicationContext(), config)
        models.probe = { PhoneMemory(totalRamGib = 5.5, availRamGib = 2.0, freeDiskGib = 4.0) }
        graph.summaries.runtime = object : SummaryRuntime by PhoneRuntime(graph) {
            override fun session(model: String) = session.also { it.model = model }
        }
        val note = NoteEntity(
            "id", "Original", createdAt = 1, addedAt = 2, origin = Origin.RECORDED,
            audioFile = "file", audioKind = AudioKind.DOCUMENT, documentState = DocumentState.OK, updatedAt = 3,
        )
        val text = "We decided to start the Orion billing migration on Friday."
        val cache = NoteCache(
            note,
            listOf(VariantEntity("id", "v", 0, true, wordCount = 1)),
            listOf(SpeakerEntity("id", "v", "a", 0, "Alex", false)),
            listOf(WordEntity("id", "v", 0, 0, 100, "a", text)),
            text,
        )
        graph.ready.await().database.cache().replaceCache(cache)
    }

    @After fun close() = graph.close()

    private fun writeArtifact(model: ModelDescriptor, directory: File) {
        directory.mkdirs()
        val file = model.artifacts.single()
        RandomAccessFile(File(directory, file.name), "rw").use { it.setLength(file.size) }
    }

    private suspend fun install() {
        models.install(titleModel)
        withTimeout(TIMEOUT) { models.state.first { it.operation == null && titleModel.id in it.installed } }
    }

    @Test fun nothingIsDownloadedUntilAskedAndWithoutTheModelTitlesStay() = runBlocking(Dispatchers.IO) {
        visibility.visible.value = true
        graph.summaries.enqueue("id")
        models.refresh()
        val db = graph.ready.await().database
        assertTrue(db.summaries().pending().isEmpty())
        assertTrue(fetched.isEmpty())
        assertNull(session.model)
        assertEquals("Original", db.notes().noteBlocking("id")?.title)
    }

    @Test fun explicitDownloadRefinesTheTitleWithTheLocalRuntimeThenRemoves() = runBlocking(Dispatchers.IO) {
        install()
        assertEquals(listOf(titleModel.id), fetched.toList())
        graph.summaries.enqueue("id")
        val db = graph.ready.await().database
        assertEquals(listOf("id"), db.summaries().pending())
        visibility.visible.value = true
        withTimeout(TIMEOUT) { db.summaries().pendingIds().first { it.isEmpty() } }
        assertEquals("Orion billing migration", db.notes().noteBlocking("id")?.title)
        assertEquals("auto", db.summaries().saved("id")?.titleSource)
        assertNull(db.summaries().saved("id")?.body)
        assertEquals(titleModel.id, session.model)
        assertEquals(titleModel.path(root, "qwen3.5-0.8b-q4_k_m.gguf"), session.path)
        assertEquals(0, session.launch?.thinkingBudget)
        assertEquals(listOf(0), session.requests.map { it.thinkingBudget })

        models.remove(titleModel)
        withTimeout(TIMEOUT) { models.state.first { it.operation == null && titleModel.id !in it.partial } }
        assertFalse(titleModel.directory(root).exists())
        assertFalse(graph.summaries.runtime.installed())
    }

    @Test fun importedRestoredAndEditedTitlesNeverReachTheModel() = runBlocking(Dispatchers.IO) {
        install()
        val db = graph.ready.await().database
        db.summaries().protectImportedTitle("id")
        graph.summaries.enqueue("id")
        visibility.visible.value = true
        withTimeout(TIMEOUT) { db.summaries().pendingIds().first { it.isEmpty() } }
        assertNull(session.model)
        assertEquals("Original", db.notes().noteBlocking("id")?.title)
        assertEquals("user", db.summaries().saved("id")?.titleSource)
    }

    @Test fun memoryAndDiskGateTheTitleModel() {
        fun tiers(ram: Double?, disk: Double, installed: Boolean = false, titlesOnly: Boolean = true) = PhoneTiers(
            LocalLlmTiers.bundled(),
            PhoneMemory(5.5, ram, disk),
            if (installed) setOf(titleModel.id) else emptySet(),
            titlesOnly,
        )
        assertEquals(setOf(titleModel.id), tiers(2.0, 4.0).eligible)
        assertEquals(setOf(titleModel.id), tiers(2.0, 0.9).diskLimited)
        assertTrue(tiers(2.0, 0.9).eligible.isEmpty())
        assertTrue(tiers(0.5, 4.0).eligible.isEmpty())
        assertTrue(tiers(null, 4.0).eligible.isEmpty())
        // Installed weights need RAM on every run, but no second download.
        assertEquals(titleModel.id, tiers(2.0, 0.1, installed = true).select()?.modelId)
        assertNull(tiers(0.5, 4.0, installed = true).select())
        // Never a summary model, however much memory is free.
        assertNull(tiers(12.0, 40.0, installed = true, titlesOnly = false).select())
    }

    @Test fun anInstalledSummaryModelIsReusedButTheTitleModelWins() {
        val gemma = phoneModels.first().id
        val memory = PhoneMemory(16.0, 10.0, 40.0)
        fun select(vararg installed: String) =
            PhoneTiers(LocalLlmTiers.bundled(), memory, installed.toSet(), titlesOnly = true).select()
        assertEquals(gemma, select(gemma)?.modelId)
        assertEquals(titleModel.id, select(gemma, titleModel.id)?.modelId)
    }

    @Test fun settingsRowShowsSizesDownloadsAndRemoves() {
        rule.setContent { CassiniTheme(darkTheme = false) { SummarySettings(models, preview = false) } }
        waitForText("Download")
        rule.onNodeWithText("Qwen3.5 0.8B").assertIsDisplayed()
        rule.onNodeWithText("520 MB download · 533 MB installed").assertIsDisplayed()
        rule.onAllNodesWithText("Import").assertCountEquals(0)
        rule.onAllNodesWithText("gemma", substring = true, ignoreCase = true).assertCountEquals(0)
        rule.onNodeWithText("Download").performClick()
        val options = "Options for Qwen3.5 0.8B"
        rule.waitUntil(TIMEOUT) { rule.onAllNodes(hasContentDescription(options)).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Ready").assertIsDisplayed()
        rule.onNodeWithContentDescription(options).performClick()
        rule.onNodeWithText("Remove…").performClick()
        rule.onNodeWithText("(533 MB)", substring = true).assertIsDisplayed()
        assertTrue(titleModel.ready(root))
        rule.onNodeWithText("Remove").performClick()
        waitForText("Download")
        assertFalse(titleModel.directory(root).exists())
    }

    @Test fun settingsRowExplainsWhyThePhoneCannotDownload() {
        models.probe = { PhoneMemory(5.5, 2.0, 0.5) }
        rule.setContent { CassiniTheme(darkTheme = false) { SummarySettings(models, preview = false) } }
        waitForText("Not enough storage space to download the title model.")
        rule.onAllNodesWithText("Download").assertCountEquals(0)
        models.probe = { PhoneMemory(3.5, 0.5, 4.0) }
        runBlocking { models.refresh() }
        waitForText("Not enough free memory to create titles right now.")
        rule.onAllNodesWithText("Download").assertCountEquals(0)
    }

    private fun waitForText(text: String) =
        rule.waitUntil(TIMEOUT) { rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

    private class RecordingSession : SummarySession {
        var model: String? = null
        var path: String? = null
        var launch: LlamaLaunch? = null
        val requests = CopyOnWriteArrayList<LlmRequest>()

        override fun load(path: String, launch: LlamaLaunch) {
            this.path = path
            this.launch = launch
        }

        override fun complete(request: LlmRequest): LlmCompletion {
            requests += request
            return LlmCompletion("""{"candidates": ["Apollo launch"], "best_title": "Orion billing migration"}""")
        }

        override fun stop() = Unit
        override fun close() = Unit
    }

    private companion object {
        const val TIMEOUT = 10_000L
    }
}
