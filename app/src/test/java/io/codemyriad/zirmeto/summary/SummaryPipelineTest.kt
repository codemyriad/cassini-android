package io.codemyriad.zirmeto.summary

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.codemyriad.zirmeto.core.UserFacingException
import io.codemyriad.zirmeto.core.format.DocumentState
import io.codemyriad.zirmeto.core.library.AudioKind
import io.codemyriad.zirmeto.core.library.Origin
import io.codemyriad.zirmeto.core.llm.LlmBackend
import io.codemyriad.zirmeto.core.llm.LlmCompletion
import io.codemyriad.zirmeto.core.llm.LlmRequest
import io.codemyriad.zirmeto.core.llm.LocalLlmTiers
import io.codemyriad.zirmeto.core.llm.PhoneTierPolicy
import io.codemyriad.zirmeto.core.llm.TierSelection
import io.codemyriad.zirmeto.core.models.Artifact
import io.codemyriad.zirmeto.core.models.ModelDescriptor
import io.codemyriad.zirmeto.data.db.NoteCache
import io.codemyriad.zirmeto.data.db.NoteEntity
import io.codemyriad.zirmeto.data.db.SpeakerEntity
import io.codemyriad.zirmeto.data.db.VariantEntity
import io.codemyriad.zirmeto.data.db.WordEntity
import io.codemyriad.zirmeto.data.db.ZirmetoDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SummaryPipelineTest {
    @get:Rule val folder = TemporaryFolder()
    private val db = Room.inMemoryDatabaseBuilder(
        ApplicationProvider.getApplicationContext(),
        ZirmetoDatabase::class.java,
    ).allowMainThreadQueries().build()
    private val dao = db.summaries()
    private val tier = PhoneTierPolicy.select(LocalLlmTiers.bundled(), 8.0, 5.0, 12.0) as TierSelection.Local
    private var stopped = false
    private val pipeline = SummaryPipeline(dao, { "Speaker $it" }, { 42L }) {
        if (stopped) throw CancellationException()
    }

    @Before fun seed() {
        val note = NoteEntity(
            "id", "Original", createdAt = 1, addedAt = 2, origin = Origin.RECORDED,
            audioFile = "file", audioKind = AudioKind.DOCUMENT, documentState = DocumentState.OK, updatedAt = 3,
        )
        val variant = VariantEntity("id", "v", 0, true, wordCount = 1)
        val text = "We decided to start the Orion billing migration on Friday."
        val word = WordEntity("id", "v", 0, 0, 100, "a", text)
        val speaker = SpeakerEntity("id", "v", "a", 0, "Alex", false)
        db.cache().replaceCacheBlocking(NoteCache(note, listOf(variant), listOf(speaker), listOf(word), text))
    }

    @After fun close() = db.close()

    private fun generate(onInstant: () -> Unit = {}, onRefine: () -> Unit = {}, onSummary: () -> Unit = {}) {
        val input = requireNotNull(pipeline.prepare("id"))
        val backend = object : LlmBackend {
            var step = 0
            override fun complete(request: LlmRequest): LlmCompletion = when (step++) {
                0 -> LlmCompletion(
                    """{"best_title":"Orion billing migration","title_candidates":["Orion billing migration"]}""",
                ).also { onInstant() }
                1 -> {
                    onSummary()
                    LlmCompletion(SUMMARY)
                }
                else -> LlmCompletion(
                    """{"candidates":["Orion Stripe billing cutover","Weekly Sync","Daily Standup"]}""",
                ).also { onRefine() }
            }
        }
        pipeline.run("id", input, tier, "weights", backend)
    }

    @Test fun oversizedTitlePromptKeepsDraft() {
        assertTrue(dao.claimDraft("id"))
        val draft = dao.saved("id")
        val backend = object : LlmBackend {
            override fun countTokens(text: String) = tier.ctxSize
            override fun complete(request: LlmRequest): LlmCompletion = error("No room for inference")
        }
        pipeline.refineDraft("id", requireNotNull(pipeline.prepare("id")), tier, backend)
        assertEquals("Original", db.notes().noteBlocking("id")?.title)
        assertEquals(draft, dao.saved("id"))
    }

    @Test fun installedTitleOnlyUsesOneRequestAndLeavesSummaryEmpty() {
        var requests = 0
        val backend = object : LlmBackend {
            override fun complete(request: LlmRequest) = LlmCompletion("Orion billing migration").also { requests++ }
        }
        pipeline.refineDraft("id", requireNotNull(pipeline.prepare("id")), tier, backend)
        assertEquals(1, requests)
        assertEquals("Orion billing migration", db.notes().noteBlocking("id")?.title)
        assertNull(dao.saved("id")?.body)
    }

    @Test fun automaticTitlesAndVerifiedSummaryRoundTrip() {
        dao.enqueue("id")
        dao.beginAttempt("id")
        generate(
            onRefine = {
                assertTrue(dao.pending().isEmpty())
                assertEquals(0, dao.saved("id")?.attempts)
            },
            onSummary = { assertEquals(1, dao.saved("id")?.attempts) },
        )
        val saved = requireNotNull(dao.saved("id"))
        assertEquals(SUMMARY, saved.body)
        assertEquals("strict-v3", saved.prompt)
        assertEquals("weights", saved.weights)
        assertEquals(tier.modelId, saved.model)
        assertEquals(pipeline.prepare("id")?.digest, saved.digest)
        assertEquals("Orion Stripe billing cutover", db.notes().noteBlocking("id")?.title)
        assertEquals("Orion Stripe billing cutover", runBlocking { db.notes().text("id")?.title })
    }

    @Test fun editDuringGenerationSurvivesRefinementAndSkipsOnlyTitleStages() {
        generate { runBlocking { db.notes().rename("id", "Personal", true, 5) } }
        assertEquals("Personal", db.notes().noteBlocking("id")?.title)
        assertEquals("user", dao.saved("id")?.titleSource)
        assertEquals(SUMMARY, dao.saved("id")?.body)
        dao.enqueue("id")
        assertEquals(listOf("id"), dao.pending())
        val input = requireNotNull(pipeline.prepare("id"))
        assertTrue(input.userTitle)
        var calls = 0
        val backend = object : LlmBackend {
            override fun complete(request: LlmRequest) = LlmCompletion(SUMMARY).also { calls++ }
        }
        pipeline.run("id", input, tier, "new weights", backend)
        assertEquals(1, calls)
        assertEquals("new weights", dao.saved("id")?.weights)
        assertEquals("Personal", db.notes().noteBlocking("id")?.title)
    }

    @Test fun speakerRenameAfterInstantTitleKeepsVerifiedBodyWithOriginalDigest() {
        val original = requireNotNull(pipeline.prepare("id"))
        generate(onRefine = { throw AssertionError("Unexpected refinement") }) {
            assertEquals("Orion billing migration", db.notes().noteBlocking("id")?.title)
            db.openHelper.writableDatabase.execSQL("UPDATE speakers SET label = 'Morgan'")
        }
        val saved = requireNotNull(dao.saved("id"))
        assertEquals(SUMMARY, saved.body)
        assertEquals(original.digest, saved.digest)
        assertTrue(saved.digest != requireNotNull(pipeline.prepare("id")).digest)
        assertEquals("Orion billing migration", db.notes().noteBlocking("id")?.title)
    }

    @Test fun transcriptEditBeforeInstantTitleSuppressesBothTitlesButKeepsBody() {
        val original = requireNotNull(pipeline.prepare("id"))
        generate(onInstant = { db.openHelper.writableDatabase.execSQL("UPDATE words SET text = 'Changed'") })
        assertEquals("Original", db.notes().noteBlocking("id")?.title)
        assertEquals(SUMMARY, dao.saved("id")?.body)
        assertEquals(original.digest, dao.saved("id")?.digest)
    }

    @Test fun trashDuringGenerationRejectsVerifiedBody() {
        generate { runBlocking { db.notes().trash("id", 5) } }
        assertNull(dao.saved("id")?.body)
    }

    @Test fun refinementFailureKeepsVerifiedSummaryAndInstantTitle() {
        generate(onRefine = { error("Native decode failed") })
        assertEquals(SUMMARY, dao.saved("id")?.body)
        assertEquals("Orion billing migration", db.notes().noteBlocking("id")?.title)
    }

    @Test fun cancelledRequestNeverPublishesItsAnswer() {
        assertThrows(CancellationException::class.java) { generate { stopped = true } }
        assertNull(dao.saved("id")?.body)
    }

    @Test fun exactPinRequiredBeforeModelBecomesVisible() {
        val hash = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        val model = ModelDescriptor("test", hash, listOf(Artifact("tiny", 3, hash)))
        for (text in listOf("ab", "bad")) {
            assertThrows(UserFacingException::class.java) {
                importVerified(model, folder.root, text.byteInputStream()) {}
            }
            assertFalse(model.ready(folder.root))
        }
        importVerified(model, folder.root, "abc".byteInputStream()) {}
        assertTrue(model.ready(folder.root))
    }

    private companion object {
        val SUMMARY = """
            # Meeting Summary
            ## Overview
            Orion billing migration.
            ## Key Points
            Stripe cutover.
            ## Decisions
            Start Friday.
            ## Action Items
            None.
            ## Open Questions
            None.
            ## Next Step
            None.
        """.trimIndent()
    }
}
