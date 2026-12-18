package io.codemyriad.zirmeto.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import io.codemyriad.zirmeto.ui.format.FIXED_ZONE
import io.codemyriad.zirmeto.ui.format.ProvideFixedFormat
import io.codemyriad.zirmeto.ui.note.NoteEvent
import io.codemyriad.zirmeto.ui.note.NoteMode
import io.codemyriad.zirmeto.ui.note.NoteScreen
import io.codemyriad.zirmeto.ui.note.NoteUiState
import io.codemyriad.zirmeto.ui.theme.SpeakerTone
import io.codemyriad.zirmeto.ui.theme.ZirmetoColors
import io.codemyriad.zirmeto.ui.theme.ZirmetoTheme
import io.codemyriad.zirmeto.ui.theme.speaker
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.Locale

/**
 * Behaviour and semantics of the transcript and the player (docs/design/ui.md sections 6 and 11): word taps, the
 * recomposition scope of the active word, speaker labels as buttons, the suggestion card's header, the slider's
 * description and steps, and the player buttons.
 *
 * Accessibility Test Framework checks (`enableAccessibilityChecks()`) do not run under Robolectric (P2 finding, see
 * ScaffoldScreenshotTest); the P10 device flow tests run them on the emulator. The transcript words are not link
 * nodes: the paragraph maps a tap position to a word (see TurnParagraph). Native graphics give the text
 * its real geometry, which the word taps need.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w390dp-h844dp-xhdpi")
class TranscriptSemanticsTest {
    @get:Rule val rule = createComposeRule()

    private fun setThemed(content: @Composable () -> Unit) {
        rule.setContent {
            ZirmetoTheme(darkTheme = false) {
                ProvideFixedFormat(locale = Locale.ENGLISH, is24Hour = true, zone = FIXED_ZONE, content = content)
            }
        }
    }

    @Test fun aTapOnAWordReportsItsIndex() {
        val taps = mutableListOf<Int>()
        val words = TranscriptFixtures.paolo
        setThemed {
            Box(Modifier.width(350.dp)) {
                TurnParagraph(
                    words = words,
                    activeIndex = TranscriptFixtures.PAOLO_ACTIVE,
                    onWordTap = { taps += it },
                    modifier = Modifier.testTag(PARAGRAPH),
                )
            }
        }
        val paragraph = rule.onNodeWithTag(PARAGRAPH)
        val layout = paragraph.textLayout()
        val starts = wordStarts(words)
        val tapped = listOf(0, TranscriptFixtures.PAOLO_ACTIVE, 12, words.lastIndex)
        for (index in tapped) {
            val centre = layout.getBoundingBox(starts[index] + words[index].text.length / 2).center
            paragraph.performTouchInput { click(centre) }
        }
        rule.runOnIdle { assertEquals(tapped, taps) }
        // A tap on the space after word 3 reaches one of its two neighbours.
        val space = layout.getBoundingBox(starts[3] + words[3].text.length).center
        paragraph.performTouchInput { click(space) }
        rule.runOnIdle {
            assertEquals(tapped.size + 1, taps.size)
            assertTrue("space tap went to ${taps.last()}", taps.last() in 3..4)
        }
        // The words are not links: the paragraph has no child node for each word.
        assertEquals(0, paragraph.linkCount())
        assertTrue(paragraph.fetchSemanticsNode().children.isEmpty())
    }

    @Test fun aTapOnASpaceReachesTheNearerWord() {
        val taps = mutableListOf<Int>()
        val words = TranscriptFixtures.paolo
        setThemed {
            Box(Modifier.width(350.dp)) {
                TurnParagraph(words, null, onWordTap = { taps += it }, modifier = Modifier.testTag(PARAGRAPH))
            }
        }
        val paragraph = rule.onNodeWithTag(PARAGRAPH)
        val layout = paragraph.textLayout()
        val starts = wordStarts(words)
        val space = layout.getBoundingBox(starts[3] + words[3].text.length)
        assertEquals(layout.getLineForOffset(starts[3]), layout.getLineForOffset(starts[4]))
        paragraph.performTouchInput { click(Offset(space.left + 1f, space.center.y)) }
        paragraph.performTouchInput { click(Offset(space.right - 1f, space.center.y)) }
        rule.runOnIdle { assertEquals(listOf(3, 4), taps) }
    }

    /**
     * D-1483: Mandarin words of a mixed-language transcript sit side by side without spaces, and a tap anywhere on a
     * character (both halves, every line of a wrapped paragraph) reaches the word that holds it, not its neighbour.
     */
    @Test fun aTapOnAMandarinCharacterReachesItsOwnWordWithoutSpaces() {
        val words = mixedScriptWords()
        val taps = mutableListOf<Int>()
        setThemed {
            Column {
                Box(Modifier.width(350.dp)) {
                    TurnParagraph(words, null, { taps += it }, Modifier.testTag(PARAGRAPH))
                }
                Box(Modifier.width(90.dp)) {
                    TurnParagraph(words, null, { taps += it }, Modifier.testTag(OTHER))
                }
            }
        }
        assertEquals("lunch. Um, 我今天吃了一碗面,很好吃。 That's enough.", turnText(words))
        val starts = wordStarts(words)
        val expected = mutableListOf<Int>()
        for (tag in listOf(PARAGRAPH, OTHER)) {
            val node = rule.onNodeWithTag(tag)
            val layout = node.textLayout()
            if (tag == OTHER) {
                val han = (2..11).map { layout.getLineForOffset(starts[it]) }
                assertTrue("the narrow paragraph wraps inside the Mandarin words", han.first() < han.last())
            }
            for (index in 2..11) {
                for (offset in starts[index] until starts[index] + words[index].text.length) {
                    val box = layout.getBoundingBox(offset)
                    node.performTouchInput { click(Offset(box.left + box.width / 4f, box.center.y)) }
                    node.performTouchInput { click(Offset(box.right - box.width / 4f, box.center.y)) }
                    expected += listOf(index, index)
                }
            }
        }
        rule.runOnIdle { assertEquals(expected, taps) }
    }

    @Test fun aSingleCharacterAtASoftWrapHighlightsOnlyThatCharacter() = checkWrappedWord("春")

    @Test fun aMandarinWordAtASoftWrapHighlightsAllItsCharacters() = checkWrappedWord("春夏")

    @Test fun aSupplementaryHanCharacterAtASoftWrapStaysTogether() = checkWrappedWord("𠮷")

    /** Repeated unspaced units make the last word depend on the actual font and density (D-1483). */
    private fun checkWrappedWord(unit: String) {
        val words = List(16) { WordUi(unit, it * 300L) }.toImmutableList()
        var active by mutableStateOf<Int?>(null)
        lateinit var colors: ZirmetoColors
        setThemed {
            colors = ZirmetoTheme.colors
            Box(Modifier.width(110.dp).background(colors.surface)) {
                TurnParagraph(words, active, {}, Modifier.testTag(PARAGRAPH))
            }
        }
        val node = rule.onNodeWithTag(PARAGRAPH)
        val layout = node.textLayout()
        val end = layout.getLineStart(1)
        assertEquals("the first line ends between words", 0, end % unit.length)
        val index = wordAt(words, end - 1)
        assertTrue("several words fit on the first line", index > 0)
        val first = layout.getBoundingBox(wordStarts(words)[index])
        val last = layout.getBoundingBox(turnText(words).offsetByCodePoints(end, -1))
        active = index
        rule.waitForIdle()
        val pixels = node.captureToImage().toPixelMap()
        val y = first.center.y.toInt()
        val fill = (0 until pixels.width).filter { x -> pixels[x, y] == colors.highlight }
        val outset = with(rule.density) { 3.dp.toPx() }
        assertTrue("the first character is highlighted", fill.any { it >= first.left && it < first.right })
        assertTrue("the last character is highlighted", fill.any { it >= last.left && it < last.right })
        assertTrue("the highlight stays on the last word", fill.first() >= first.left - outset - 1f)
    }

    @Test fun onlyNeighbouringHanOrKanaWordsLoseTheirSpace() {
        fun sep(a: String, b: String, suffix: String = "", prefix: String = "") =
            wordSeparator(WordUi(a, 0, suffix = suffix), WordUi(b, 1, prefix = prefix))
        assertEquals("", sep("刚刚,", "呃,"))
        assertEquals("", sep("カメラ", "です"))
        assertEquals("", sep("コーヒー", "を"))
        assertEquals("", sep("𠮷", "野"))
        assertEquals("", sep("家", "𠮷"))
        assertEquals(" ", sep("lunch.", "我"))
        assertEquals(" ", sep("面。", "Then"))
        assertEquals(" ", sep("space", "旁"))
        assertEquals(" ", sep("2024", "年"))
        assertEquals(" ", sep("한국", "사람"))
        assertEquals(" ", sep("我", "好", suffix = ")"))
        assertEquals(" ", sep("我", "好", prefix = "(Ben: "))
        assertEquals(" ", sep("Hello,", "world."))
    }

    @Test fun aPressShowsItsWordOnlyAfterTheTapTimeout() {
        val words = TranscriptFixtures.paolo
        setThemed {
            Box(Modifier.width(350.dp)) {
                TurnParagraph(words, null, onWordTap = {}, modifier = Modifier.testTag(PARAGRAPH))
            }
        }
        val paragraph = rule.onNodeWithTag(PARAGRAPH)
        val layout = paragraph.textLayout()
        val start = wordStarts(words)[12]
        val box = layout.getBoundingBox(start)
        // In the word's 3 dp outset, left of its first glyph: the background unless the word is pressed.
        val probe = Offset(box.left - with(rule.density) { 1.5.dp.toPx() }, box.center.y)
        fun colour(): Color = paragraph.captureToImage().toPixelMap()[probe.x.toInt(), probe.y.toInt()]
        rule.mainClock.autoAdvance = false
        val background = colour()
        paragraph.performTouchInput { down(box.center) }
        rule.mainClock.advanceTimeBy(TAP_TIMEOUT_MS / 2)
        assertEquals("pressed before the tap timeout", background, colour())
        rule.mainClock.advanceTimeBy(TAP_TIMEOUT_MS)
        assertNotEquals("not pressed after the tap timeout", background, colour())
        paragraph.performTouchInput { up() }
        rule.mainClock.advanceTimeBy(TAP_TIMEOUT_MS)
        assertEquals("pressed after the release", background, colour())
    }

    @Test fun aNewActiveWordKeepsTheLayoutAndReportsItsLine() {
        val words = TranscriptFixtures.paolo
        val lines = mutableListOf<Float>()
        var active by mutableStateOf(0)
        setThemed {
            Box(Modifier.width(350.dp)) {
                TurnParagraph(
                    words = words,
                    activeIndex = active,
                    onWordTap = {},
                    modifier = Modifier.testTag(PARAGRAPH),
                    onActiveLine = { lines += it },
                )
            }
        }
        val paragraph = rule.onNodeWithTag(PARAGRAPH)
        val before = paragraph.textLayout()
        val last = wordStarts(words)[words.lastIndex]
        assertTrue("the paragraph wraps", before.getLineForOffset(last) > 0)
        rule.runOnIdle { lines.clear() }
        active = words.lastIndex
        rule.waitForIdle()
        val after = paragraph.textLayout()
        // The same annotated text: the active word adds no span.
        assertEquals(before.layoutInput.text, after.layoutInput.text)
        // One report of the new line, from the effect. A new text layout would report it a second time.
        rule.runOnIdle { assertEquals(listOf(after.getLineTop(after.getLineForOffset(last))), lines) }
    }

    /** The acceptance walk reads [ActiveWordStart] to see that the playing word is highlighted. */
    @Test fun onlyTheReadParagraphWithTheActiveWordReportsItsStart() {
        val words = TranscriptFixtures.paolo
        var active by mutableStateOf<Int?>(TranscriptFixtures.PAOLO_ACTIVE)
        setThemed {
            Column {
                TurnParagraph(words, active, onWordTap = {}, modifier = Modifier.testTag(PARAGRAPH))
                TurnParagraph(words, null, onWordTap = {}, modifier = Modifier.testTag(OTHER))
                TurnParagraph(words, 2, onWordTap = {}, modifier = Modifier.testTag(DRAFT), mode = TurnMode.Draft)
            }
        }
        fun start(tag: String) = rule.onNodeWithTag(tag).fetchSemanticsNode().config.getOrNull(ActiveWordStart)
        assertEquals(words[TranscriptFixtures.PAOLO_ACTIVE].startMs, start(PARAGRAPH))
        assertEquals(null, start(OTHER))
        assertEquals(null, start(DRAFT))
        active = 3
        rule.waitForIdle()
        assertEquals(words[3].startMs, start(PARAGRAPH))
        active = null
        rule.waitForIdle()
        assertEquals(null, start(PARAGRAPH))
    }

    @Test fun aDraftParagraphHasNoLinks() {
        setThemed {
            TurnParagraph(
                words = TranscriptFixtures.draftAfterCard,
                activeIndex = null,
                onWordTap = {},
                modifier = Modifier.testTag(PARAGRAPH),
                mode = TurnMode.Draft,
                unsettledFrom = TranscriptFixtures.DRAFT_UNSETTLED_FROM,
            )
        }
        assertEquals(0, rule.onNodeWithTag(PARAGRAPH).linkCount())
    }

    @Test fun movingTheActiveWordRecomposesOnlyTheTurnsThatHoldIt() {
        val turns = listOf(TranscriptFixtures.giulia, TranscriptFixtures.paolo, TranscriptFixtures.speaker3)
        val counts = IntArray(turns.size)
        var active by mutableStateOf(0 to 2)
        val onTap: (Int) -> Unit = {}
        setThemed {
            LazyColumn {
                items(turns.size, key = { it }) { index ->
                    val probe: () -> Unit = remember(index) { { counts[index] += 1 } }
                    CompositionLocalProvider(LocalTurnParagraphProbe provides probe) {
                        TurnParagraph(turns[index], if (active.first == index) active.second else null, onTap)
                    }
                }
            }
        }
        rule.runOnIdle {
            assertEquals(listOf(1, 1, 1), counts.toList())
            counts.fill(0)
            active = 1 to TranscriptFixtures.PAOLO_ACTIVE
        }
        rule.runOnIdle {
            assertEquals("old and new turn only", listOf(1, 1, 0), counts.toList())
            counts.fill(0)
            active = 1 to TranscriptFixtures.PAOLO_ACTIVE + 1
        }
        rule.runOnIdle { assertEquals("the same turn only", listOf(0, 1, 0), counts.toList()) }
    }

    @Test fun aTurnHeaderIsAButtonNamedForTheSpeaker() {
        var clicks = 0
        setThemed {
            Column(Modifier.width(350.dp)) {
                TurnHeader("Paolo Ferri", SpeakerTone.Two, 701_000, auto = true, onClick = { clicks++ })
                TurnHeader("Speaker 3", SpeakerTone.Unnamed, 740_000, auto = false, onClick = null)
            }
        }
        val paolo = rule.onNode(hasContentDescription("Paolo Ferri, named automatically, at 11 minutes 41 seconds"))
        paolo.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        assertEquals("Name this speaker", paolo.clickLabel())
        paolo.assertTouchAtLeast48().performClick()
        rule.runOnIdle { assertEquals(1, clicks) }
        // Renaming not allowed: still described, but not a button.
        rule.onNode(hasContentDescription("Speaker 3, at 12 minutes 20 seconds")).assertHasNoClickAction()
        // The visible line adds no second description.
        rule.onAllNodesWithContentDescription("Paolo Ferri", substring = true).assertCountEquals(1)
    }

    @Test fun theSuggestionHeaderIsA48dpButtonAboveTheQuestion() {
        val events = mutableListOf<String>()
        setThemed {
            Box(Modifier.width(350.dp)) {
                SuggestionCard(
                    speaker = "Speaker 2",
                    tone = SpeakerTone.Unnamed,
                    timeMs = 1_742_000,
                    name = "Luca",
                    onYes = { events += "yes" },
                    onNo = { events += "no" },
                    onSpeaker = { events += "speaker" },
                )
            }
        }
        val header = rule.onNode(hasContentDescription("Speaker 2, at 29 minutes 2 seconds"))
        header.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        assertEquals("Name this speaker", header.clickLabel())
        header.assertTouchAtLeast48()
        // A tap on the visible speaker line, 18 dp from the card's top, opens the Name sheet.
        header.performTouchInput { click(Offset(40.dp.toPx(), 18.dp.toPx())) }
        rule.onNodeWithText("Yes, Luca").assertTouchAtLeast48().performClick()
        rule.onNodeWithText("Not Luca").assertTouchAtLeast48().performClick()
        rule.runOnIdle { assertEquals(listOf("speaker", "yes", "no"), events) }
        rule.onNodeWithText("Is this Luca?").assertExists()
    }

    @Test fun theSliderIsPositionWithTenSecondSteps() {
        val seeks = mutableListOf<Long>()
        setThemed { ZirmetoSlider(704_000, 1_430_000, onSeek = { seeks += it }) }
        val slider = rule.onNodeWithContentDescription("Position")
        slider.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "11:44 of 23:50"))
        slider.assert(
            SemanticsMatcher.expectValue(
                SemanticsProperties.ProgressBarRangeInfo,
                ProgressBarRangeInfo(704_000f, 0f..1_430_000f, steps = 142),
            ),
        )
        slider.assertTouchAtLeast48()
        val setProgress = slider.fetchSemanticsNode().config[SemanticsActions.SetProgress]
        rule.runOnIdle { setProgress.action?.invoke(714_000f) }
        assertEquals(listOf(714_000L), seeks)
    }

    @Test fun thePlayerButtonsAreDescribedAndBigEnough() {
        val events = mutableListOf<String>()
        var playing by mutableStateOf(true)
        setThemed {
            PlaybackBar(
                positionMs = 704_000,
                durationMs = 1_430_000,
                playing = playing,
                onSeek = {},
                onSkipBack = { events += "back" },
                onSkipForward = { events += "forward" },
                onPlayPause = { events += "play" },
            )
        }
        rule.onNode(SemanticsMatcher.expectValue(SemanticsProperties.IsTraversalGroup, true))
            .assert(hasContentDescription("Playback"))
        rule.onNodeWithContentDescription("Pause")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Playing"))
            .assertTouchAtLeast48()
            .performClick()
        rule.onNodeWithContentDescription("Back 10 seconds")
            .assertHasClickAction()
            .assertTouchAtLeast48()
            .performClick()
        rule.onNodeWithContentDescription("Forward 10 seconds").assertTouchAtLeast48().performClick()
        rule.runOnIdle {
            assertEquals(listOf("play", "back", "forward"), events)
            playing = false
        }
        rule.onNodeWithContentDescription("Play")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Paused"))
    }

    @Test fun searchMatchesKeepTheWordsTappable() {
        val taps = mutableListOf<Int>()
        val words = TranscriptFixtures.paolo
        val match = TranscriptFixtures.matchesOf(words, "delivery").first()
        setThemed {
            TurnParagraph(
                words = words,
                activeIndex = null,
                onWordTap = { taps += it },
                modifier = Modifier.testTag(PARAGRAPH),
                matches = TurnMatches(persistentListOf(match), current = 0),
            )
        }
        val paragraph = rule.onNodeWithTag(PARAGRAPH)
        val middle = (match.first + match.last) / 2
        val centre = paragraph.textLayout().getBoundingBox(middle).center
        paragraph.performTouchInput { click(centre) }
        rule.runOnIdle { assertEquals(listOf(wordAt(words, middle)), taps) }
    }

    @Test fun chipPrefixesWordsAndSuffixesSeekToTheChipEvenWhenItWraps() {
        val words = chipWords()
        val taps = mutableListOf<Int>()
        setThemed {
            Column {
                Box(Modifier.width(350.dp)) {
                    TurnParagraph(words, null, { taps += it }, Modifier.testTag(PARAGRAPH))
                }
                Box(Modifier.width(100.dp)) {
                    TurnParagraph(words, null, { taps += it }, Modifier.testTag(OTHER))
                }
            }
        }
        val starts = wordStarts(words)
        val expected = mutableListOf<Int>()
        for (tag in listOf(PARAGRAPH, OTHER)) {
            val node = rule.onNodeWithTag(tag)
            val layout = node.textLayout()
            if (tag == OTHER) {
                assertTrue(layout.getLineForOffset(starts[1] - words[1].prefix.length) > layout.getLineForOffset(0))
            }
            val offsets = listOf(
                starts[1] - words[1].prefix.length,
                starts[1] - 3,
                starts[1],
                starts[2],
                starts[2] + words[2].text.length,
            )
            for (offset in offsets) node.performTouchInput { click(layout.getBoundingBox(offset).center) }
            expected += listOf(1, 1, 1, 2, 2)
            if (tag == PARAGRAPH) {
                val gap = layout.getBoundingBox(starts[1] - words[1].prefix.length - 1)
                node.performTouchInput { click(Offset(gap.left + 1f, gap.center.y)) }
                node.performTouchInput { click(Offset(gap.right - 1f, gap.center.y)) }
                expected += listOf(0, 1)
            }
        }
        rule.runOnIdle { assertEquals(expected, taps) }
    }

    @Test fun chipSpacesAreTintedAndActiveAndPressedColoursOverrideTheChip() {
        val words = chipWords()
        var active by mutableStateOf<Int?>(null)
        lateinit var colors: ZirmetoColors
        setThemed {
            colors = ZirmetoTheme.colors
            Box(Modifier.width(350.dp).background(colors.surface)) {
                TurnParagraph(words, active, {}, Modifier.testTag(PARAGRAPH))
            }
        }
        val node = rule.onNodeWithTag(PARAGRAPH)
        val layout = node.textLayout()
        val starts = wordStarts(words)
        val gap = layout.getBoundingBox(starts[1] + words[1].text.length).center
        val image = node.captureToImage().toPixelMap()
        assertEquals(colors.speaker(SpeakerTone.Two).tint, image[gap.x.toInt(), gap.y.toInt()])
        fun contains(index: Int, color: Color): Boolean {
            val pixels = node.captureToImage().toPixelMap()
            val box = layout.getPathForRange(starts[index], starts[index] + words[index].text.length).getBounds()
            return (box.top.toInt() until box.bottom.toInt()).any { y ->
                (box.left.toInt() until box.right.toInt()).any { x -> pixels[x, y] == color }
            }
        }
        active = 1
        rule.waitForIdle()
        assertTrue("active chip glyphs use highlightInk", contains(1, colors.highlightInk))
        assertTrue("active chip uses highlight", contains(1, colors.highlight))
        assertEquals("playback keeps the text layout", layout.layoutInput.text, node.textLayout().layoutInput.text)
        rule.mainClock.autoAdvance = false
        node.performTouchInput { down(layout.getBoundingBox(starts[2]).center) }
        rule.mainClock.advanceTimeUntil(timeoutMillis = 1000) { contains(2, colors.accentTint) }
        assertTrue("pressed chip uses accentTint inside its word", contains(2, colors.accentTint))
        node.performTouchInput { up() }
    }

    @Test fun readInlineSuggestionHeaderRespectsRenamable() = inlineHeader(NoteMode.Reading)

    @Test fun draftInlineSuggestionHeaderRespectsRenamable() =
        inlineHeader(NoteMode.Paused(doneMs = 1000, totalMs = 2000, hasCheckpoint = true))

    private fun inlineHeader(mode: NoteMode) {
        val events = mutableListOf<NoteEvent>()
        var renamable by mutableStateOf(true)
        val turn = TurnUi(
            "row",
            "ada",
            SpeakerNameUi.Named("Ada"),
            SpeakerTone.One,
            0,
            words = chipWords(),
            inlineSuggestions = persistentListOf(
                InlineSuggestionUi("ben", "Speaker 2", SpeakerTone.Two, 1000, SuggestionUi("v", "Ben")),
            ),
        )
        setThemed {
            NoteScreen(
                NoteUiState("note", "Test", mode = mode, turns = persistentListOf(turn.copy(renamable = renamable))),
                onEvent = { events += it },
            )
        }
        val header = rule.onNode(hasContentDescription("Speaker 2", substring = true))
        header.assertHasClickAction().performClick()
        rule.runOnIdle {
            assertEquals(listOf(NoteEvent.SpeakerTap("ben")), events)
            renamable = false
        }
        header.assertHasNoClickAction()
    }

    private fun chipWords() = persistentListOf(
        WordUi("Opening", 0),
        WordUi("Sounds", 1000, prefix = "(Ben: ", interjectionTone = SpeakerTone.Two),
        WordUi("good.", 1500, suffix = ")", interjectionTone = SpeakerTone.Two),
        WordUi("Next.", 2000),
    )

    /** A synthetic mixed English and Mandarin turn, as the patched Cohere runtime times it (D-1483). */
    private fun mixedScriptWords() = listOf(
        "lunch.", "Um,", "我", "今天", "吃", "了", "一", "碗", "面,", "很", "好", "吃。", "That's", "enough.",
    ).mapIndexed { index, text -> WordUi(text, 2_000L + index * 300L) }.toImmutableList()

    private fun wordAt(words: List<WordUi>, offset: Int): Int = wordStarts(words).indexOfLast { it <= offset }

    private fun SemanticsNodeInteraction.textLayout(): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        val _ = fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(results)
        return results.single()
    }

    private fun SemanticsNodeInteraction.linkCount(): Int =
        fetchSemanticsNode().children.count { it.config.contains(SemanticsProperties.LinkTestMarker) }

    private fun SemanticsNodeInteraction.clickLabel(): String? =
        fetchSemanticsNode().config.getOrNull(SemanticsActions.OnClick)?.label

    private fun SemanticsNodeInteraction.assertTouchAtLeast48() = assertTouchAtLeast48(rule.density)

    private companion object {
        const val PARAGRAPH = "paragraph"
        const val OTHER = "other"
        const val DRAFT = "draft"
        const val TAP_TIMEOUT_MS = 100L // android.view.ViewConfiguration.getTapTimeout()
    }
}
