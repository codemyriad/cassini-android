package io.codemyriad.zirmeto.data.notes

import io.codemyriad.zirmeto.core.format.Transcript
import io.codemyriad.zirmeto.core.format.ZirmetoDocument
import io.codemyriad.zirmeto.data.db.offMain
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class DraftTitleTest {
    @get:Rule val folder = TemporaryFolder()
    private lateinit var h: NotesHarness

    @Before fun setUp() {
        h = NotesHarness(folder)
    }

    @After fun tearDown() = h.close()

    private fun seal(id: String, audio: File, words: Transcript, title: String, existing: ZirmetoDocument? = null) = offMain {
        h.documents.sealBlocking(id, audio, words, title, JSONObject().put("engine", "test"), existing, emptyMap())
    }

    @Test fun unsupportedTranscriptLanguageFallsBackToRecordingDay() = runTest {
        h.plainNote("a")
        val words = transcript("The solar panels. The solar panels.").copy(language = "fr")
        seal("a", File(h.dir("a"), "capture.opus"), words, "Recording")
        h.notes.adoptSealed("a")
        assertEquals("2023-11-14", h.row("a").title)
        assertEquals("2023-11-14", h.readFile("a").title)
    }

    @Test fun adoptDraftsWithoutModelsAndRenameWinsBeforeTheNextAdopt() = runTest {
        h.plainNote("a")
        val words = transcript("Cloud costs. cloud costs.", turn = 2).copy(language = "en-GB")
        seal("a", File(h.dir("a"), "capture.opus"), words, "Recording")
        h.notes.adoptSealed("a")
        assertEquals("Cloud costs", h.row("a").title)
        assertEquals("Cloud costs", h.db.notes().text("a")?.title)
        assertEquals("Cloud costs", h.readFile("a").title)
        assertEquals("auto", h.titleSource("a"))
        h.documents.deleteAdoptedWork("a")
        seal("a", h.document("a"), transcript("hello"), "Cloud costs", existing = h.documents.read("a"))
        h.notes.rename("a", "Personal")
        h.notes.adoptSealed("a")
        assertEquals("Personal", h.row("a").title)
        assertEquals("Personal", h.readFile("a").title)
        assertEquals("user", h.titleSource("a"))
    }
}
