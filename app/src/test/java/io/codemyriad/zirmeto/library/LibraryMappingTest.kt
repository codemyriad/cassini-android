package io.codemyriad.zirmeto.library

import io.codemyriad.zirmeto.core.audio.RecordingSpace
import io.codemyriad.zirmeto.core.format.DocumentState
import io.codemyriad.zirmeto.core.library.AudioKind
import io.codemyriad.zirmeto.core.library.JobKind
import io.codemyriad.zirmeto.core.library.JobState
import io.codemyriad.zirmeto.core.library.Origin
import io.codemyriad.zirmeto.core.models.ModelPart
import io.codemyriad.zirmeto.data.db.SearchRow
import io.codemyriad.zirmeto.data.db.SpeakerEntity
import io.codemyriad.zirmeto.data.db.VariantEntity
import io.codemyriad.zirmeto.engine.job.BatteryLine
import io.codemyriad.zirmeto.engine.job.DownloadProgress
import io.codemyriad.zirmeto.engine.job.DraftState
import io.codemyriad.zirmeto.engine.job.JobPhase
import io.codemyriad.zirmeto.engine.job.ProgressHeadline
import io.codemyriad.zirmeto.engine.job.RunningProgress
import io.codemyriad.zirmeto.engine.job.Step
import io.codemyriad.zirmeto.engine.job.TimeLeft
import io.codemyriad.zirmeto.processing.InstallState
import io.codemyriad.zirmeto.processing.ProcessingState
import io.codemyriad.zirmeto.processing.QueuedNote
import io.codemyriad.zirmeto.processing.RunningJob
import io.codemyriad.zirmeto.recording.CaptureFormat
import io.codemyriad.zirmeto.recording.RecordingPause
import io.codemyriad.zirmeto.recording.RecordingState
import io.codemyriad.zirmeto.ui.components.Highlighted
import io.codemyriad.zirmeto.ui.components.NoteStatusUi
import io.codemyriad.zirmeto.ui.format.DayLabel
import io.codemyriad.zirmeto.ui.format.ModelPartUi
import io.codemyriad.zirmeto.ui.format.TimeLeftUi
import io.codemyriad.zirmeto.ui.library.ProgressBannerUi
import io.codemyriad.zirmeto.ui.library.ProgressLine
import io.codemyriad.zirmeto.ui.library.RecordingPillUi
import io.codemyriad.zirmeto.ui.note.DocumentKindUi
import io.codemyriad.zirmeto.ui.note.NoteAction
import io.codemyriad.zirmeto.ui.note.TranscribeRowUi
import kotlinx.collections.immutable.persistentListOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime

/** The Library's pure mapping (features.md section 1): status chips, day groups, previews, banner inputs, sheet. */
class LibraryMappingTest {
    private val context = RowContext()

    @Test fun rankedPassagesKeepMarkedExcerptsAndShowDenseText() {
        val note = docRow("words", DocumentState.OK)
        val rows = listOf(
            SearchRow(note, "…a \u0002match\u0003 here…", note.title),
            SearchRow(note.copy(id = "dense"), "same idea", ""),
        ).onEach { it.passage = true }
        val results = LibraryMapping.results(rows, context, NOW, java.time.ZoneOffset.UTC)
        assertEquals(listOf("words", "dense"), results.map { it.id })
        assertEquals(Highlighted("a match here", persistentListOf(2..6), true, true), results.first().preview)
        assertEquals(Highlighted("same idea"), results.last().preview)
    }

    @Test fun aReadablePlaceholderHasAudioOnlyStatusUnlessALocalJobTakesPrecedence() {
        val pending = docRow("awaiting", DocumentState.OK, words = 0).copy(placeholder = true)
        assertEquals(NoteStatusUi.AudioOnly, LibraryMapping.status(pending, context))
        assertEquals(NoteStatusUi.Queued, LibraryMapping.status(pending.copy(jobState = JobState.QUEUED), context))
    }

    @Test fun listRowsDropTheStoredQuoteWhileSearchKeepsItsMatchedSnippet() {
        val stored = docRow("quote", DocumentState.OK).copy(preview = "A stored transcript quote")
        assertNull(LibraryMapping.row(stored, context, java.time.ZoneOffset.UTC).preview)
        val hit = LibraryMapping.Hit(day = DayLabel.Today, snippet = Highlighted("A matching snippet"))
        assertEquals(hit.snippet, LibraryMapping.row(stored, context, java.time.ZoneOffset.UTC, hit).preview)
    }

    @Test fun rowsOfNotesNotRecordedHereAreImported() {
        val zone = java.time.ZoneOffset.UTC
        val row = docRow("doc", DocumentState.OK, words = 10, speakers = 2)
        assertFalse(LibraryMapping.row(row, context, zone).imported)
        assertFalse(LibraryMapping.row(row.copy(origin = Origin.RECOVERED), context, zone).imported)
        assertTrue(LibraryMapping.row(row.copy(origin = Origin.IMPORTED_DOCUMENT), context, zone).imported)
        assertTrue(LibraryMapping.row(row.copy(origin = Origin.IMPORTED_AUDIO), context, zone).imported)
    }

    @Test fun rowEtaBelongsOnlyToTheRunningMeetingAndChangesAtMinuteBoundaries() {
        val running = RowContext(runningNoteId = "running", transcriptionMinutes = 4)
        val activeRow = docRow("running", DocumentState.OK)
        val otherRow = docRow("other", DocumentState.OK)
        val zone = java.time.ZoneOffset.UTC
        assertEquals(4L, LibraryMapping.row(activeRow, running, zone).transcriptionMinutes)
        assertNull(LibraryMapping.row(otherRow, running, zone).transcriptionMinutes)
        assertNull(LibraryMapping.badgeMinutes(TimeLeftUi.Calculating))
        assertNull(LibraryMapping.badgeMinutes(TimeLeftUi.Finishing))
        assertEquals(0L, LibraryMapping.badgeMinutes(TimeLeftUi.Range(1, 59_999)))
        assertEquals(1L, LibraryMapping.badgeMinutes(TimeLeftUi.Range(1, 60_000)))
        assertEquals(2L, LibraryMapping.badgeMinutes(TimeLeftUi.Range(1, 60_001)))
        assertEquals(2L, LibraryMapping.badgeMinutes(TimeLeftUi.Range(1, 119_999)))
    }

    @Test fun mixedUtcAndFloatingLabelsSortByRecordingTimeInLibraryAndSearch() {
        val zone = java.time.ZoneId.of("UTC")
        val now = java.time.Instant.parse("2026-11-12T12:00:00Z")
        val rows = listOf(
            docRow("unknown", DocumentState.OK).copy(recordedAt = null, createdAt = Long.MAX_VALUE),
            docRow("old-local", DocumentState.OK).copy(
                recordedAt = "2026-11-01T10:00:00",
                createdAt = java.time.Instant.parse("2026-11-10T12:00:00Z").toEpochMilli(),
            ),
            docRow("utc", DocumentState.OK).copy(recordedAt = "2026-11-09T12:00:00Z"),
            docRow("new-local", DocumentState.OK).copy(recordedAt = "2026-11-09T13:00:00", createdAt = 0),
        )
        val expected = listOf("new-local", "utc", "old-local", "unknown")
        val sections = LibraryMapping.sections(rows, context, now, zone)
        assertEquals(expected, sections.flatMap { it.rows }.map { it.id })
        assertEquals(
            listOf(
                DayLabel.Date(LocalDate.of(2026, 11, 9), false),
                DayLabel.Date(LocalDate.of(2026, 11, 1), false),
                DayLabel.Unknown,
            ),
            sections.map { it.label },
        )
        val results = LibraryMapping.results(rows.map { SearchRow(it, "", it.title) }, context, now, zone)
        assertEquals(expected, results.map { it.id })
        assertEquals("2026-11-09T13:00:00", results.first().recordedLabel)
    }

    @Test fun dateAndClockAlwaysUseTheSameOddOrPosixZone() {
        val instant = java.time.Instant.parse("2026-11-11T00:30:00Z")
        val cases = listOf(
            Triple("Etc/GMT+3", LocalDate.of(2026, 11, 10), LocalTime.of(21, 30)),
            Triple("GMT+05:45", LocalDate.of(2026, 11, 11), LocalTime.of(6, 15)),
            Triple("EST5EDT", LocalDate.of(2026, 11, 10), LocalTime.of(19, 30)),
            Triple("Pacific/Chatham", LocalDate.of(2026, 11, 11), LocalTime.of(14, 15)),
        )
        val source = docRow("clock", DocumentState.OK).copy(recordedAt = instant.toString())
        for ((name, date, clock) in cases) {
            val zone = java.time.ZoneId.of(name)
            val row = LibraryMapping.row(source, context, zone)
            assertEquals(name, clock, row.time)
            val section = LibraryMapping.sections(listOf(source), context, NOW, zone).single()
            assertEquals(name, DayLabel.Date(date, false), section.label)
            val literal = source.copy(recordedAt = "2026-11-11T00:30:00")
            assertEquals(literal.recordedAt, LibraryMapping.row(literal, context, zone).recordedLabel)
        }
    }

    @Test fun recordingDatesNeverUseTheSealTimeAsDisplayFallback() {
        val unknown = docRow("unknown", DocumentState.OK).copy(recordedAt = null)
        val local = docRow("local", DocumentState.OK).copy(recordedAt = "2026-10-07T23:59:00")
        val known = docRow("known", DocumentState.OK).copy(recordedAt = "2026-10-08T07:00:00Z")
        val sections = LibraryMapping.sections(listOf(unknown, known, local), context, NOW, ROME)
        assertEquals(listOf(DayLabel.Today, DayLabel.Yesterday, DayLabel.Unknown), sections.map { it.label })
        assertEquals(LocalTime.of(9, 0), sections.first().rows.single().time)
        assertEquals("2026-10-07T23:59:00", sections[1].rows.single().recordedLabel)
        assertEquals(DayLabel.Unknown, LibraryMapping.recordingDay(null, NOW, ROME))
        val actions = LibraryMapping.actions(details(unknown), null, NOW, ROME, false)
        assertEquals(DayLabel.Unknown, actions.recordedDay)
        val localActions = LibraryMapping.actions(details(local), null, NOW, ROME, false)
        assertEquals("2026-10-07T23:59:00", localActions.recordedLabel)
    }

    @Test
    fun statusChipForEveryRow() {
        val cases = listOf(
            libraryRow("rec", audioKind = AudioKind.LIVE_CAPTURE) to NoteStatusUi.Recording,
            libraryRow("tx", jobState = JobState.RUNNING) to NoteStatusUi.Transcribing,
            libraryRow("q", jobState = JobState.QUEUED) to NoteStatusUi.Queued,
            libraryRow("p", jobState = JobState.PAUSED, doneMs = 760_000) to NoteStatusUi.Paused(760_000),
            libraryRow("f", jobState = JobState.FAILED) to NoteStatusUi.Failed,
            libraryRow("u", audioKind = AudioKind.UNPLAYABLE) to NoteStatusUi.Unplayable,
            docRow("r", DocumentState.UNREADABLE) to NoteStatusUi.Unreadable,
            docRow("m", DocumentState.INVALID_METADATA) to NoteStatusUi.Unreadable,
            docRow("n", DocumentState.UNKNOWN_FORMAT) to NoteStatusUi.NewerFormat,
            docRow("t", DocumentState.OK, words = 40, speakers = 3) to
                NoteStatusUi.Transcribed(3, 40),
            docRow("s", DocumentState.STALE_AUDIO, words = 0, speakers = 0) to
                NoteStatusUi.Transcribed(0, 0),
            libraryRow("a") to NoteStatusUi.AudioOnly,
            libraryRow("c", jobState = JobState.NEEDS_CONSENT) to NoteStatusUi.AudioOnly,
            // A live capture that is not the active one (recovery has not run yet) is not "Recording".
            libraryRow("old", audioKind = AudioKind.LIVE_CAPTURE) to NoteStatusUi.AudioOnly,
        )
        val active = RowContext(activeNoteId = "rec")
        for ((row, status) in cases) assertEquals(row.id, status, LibraryMapping.status(row, active))
    }

    @Test
    fun groupsByLocalDayNewestFirst() {
        val rows = listOf(
            libraryRow("today2", createdAt = daysAgo(0, 9, 30)),
            libraryRow("today1", createdAt = daysAgo(0, 0, 5)),
            libraryRow("yesterday", createdAt = daysAgo(1, 23, 50)),
            libraryRow("monday", createdAt = daysAgo(3)),
            libraryRow("lastYear", createdAt = daysAgo(400)),
        )
        val sections = LibraryMapping.sections(rows, context, NOW, ROME)
        assertEquals(
            listOf(
                DayLabel.Today,
                DayLabel.Yesterday,
                DayLabel.Date(LocalDate.of(2026, 10, 5), withYear = false),
                DayLabel.Date(LocalDate.of(2025, 9, 3), withYear = true),
            ),
            sections.map { it.label },
        )
        assertEquals(listOf("today2", "today1"), sections[0].rows.map { it.id })
        assertEquals(LocalTime.of(9, 30), sections[0].rows[0].time)
        assertNull("day sections carry the day in the header", sections[0].rows[0].day)
    }

    @Test
    fun runningAndRecordingRows() {
        val rec = libraryRow("rec", audioKind = AudioKind.LIVE_CAPTURE)
        val running = libraryRow("run", jobState = JobState.RUNNING)
        val live = RowContext(activeNoteId = "rec", recordingElapsedMs = 1_447_000, runningNoteId = "run")
        val recRow = LibraryMapping.row(rec, live, ROME)
        assertEquals(1_447_000L, recRow.durationMs)
        assertFalse(recRow.highlighted)
        assertTrue(LibraryMapping.row(running, live, ROME).highlighted)
    }

    @Test
    fun searchResultsHighlightTitleAndSnippet() {
        val row = libraryRow("a", createdAt = daysAgo(1))
        val results = LibraryMapping.results(
            listOf(
                SearchRow(row, snippet = "…the \u0002delivery\u0003 slips…", titleSnippet = "Call with supplier"),
                SearchRow(libraryRow("b"), snippet = "no markers here", titleSnippet = "\u0002Invoice\u0003 March"),
            ),
            context,
            NOW,
            ROME,
        )
        assertEquals(listOf("b", "a"), results.map { it.id })
        val first = results.single { it.id == "a" }
        assertEquals(DayLabel.Yesterday, first.day)
        assertEquals(Highlighted("the delivery slips", persistentListOf(4..11), true, true), first.preview)
        assertTrue(first.titleRanges.isEmpty())
        val second = results.single { it.id == "b" }
        assertEquals("Invoice March", second.title)
        assertEquals(listOf(0..6), second.titleRanges)
        assertNull("a title-only match shows no snippet", second.preview)
        assertEquals(DayLabel.Today, second.day)
    }

    @Test
    fun storedPreviewKeepsItsEllipsesAndCutsTheFallbackAtAWord() {
        assertEquals(
            Highlighted("so the delivery slips", leadingEllipsis = true, trailingEllipsis = true),
            LibraryMapping.storedPreview("…so the delivery slips…"),
        )
        assertEquals(Highlighted("Short transcript."), LibraryMapping.storedPreview("Short transcript."))
        assertNull(LibraryMapping.storedPreview(null))
        assertNull(LibraryMapping.storedPreview(""))
        val body = ("sample ".repeat(30)).take(160)
        val cut = LibraryMapping.storedPreview(body)!!
        assertTrue(cut.trailingEllipsis)
        assertFalse(cut.text.endsWith(" "))
        assertTrue(cut.text.length < 160 && body.startsWith(cut.text))
        assertTrue(cut.text.endsWith("sample"))
    }

    @Test
    fun transcriptionBannerInputs() {
        assertNull(LibraryMapping.progress(ProcessingState(loading = false)))
        val progress = RunningProgress(
            headline = ProgressHeadline.FINDING_WORDS_AND_SPEAKERS,
            rangeStartMs = 0,
            rangeEndMs = 0,
            percent = 62,
            step = Step.WORDS_AND_VOICES,
            matchingSkipped = false,
            timeLeft = TimeLeft.Range(360_000, 540_000),
            doneMs = 1,
            totalMs = 2,
            battery = BatteryLine.Unavailable,
            words = 10,
            lowMemory = false,
        )
        val queue = listOf(QueuedNote("q1", "Next"))
        val transcribing = ProcessingState(
            loading = false,
            running = RunningJob("n1", "Weekly", JobPhase.Transcribing(progress, emptyDraft())),
            queue = queue,
        )
        assertEquals(
            ProgressBannerUi("n1", "Weekly", 62, 0.62f, ProgressLine.TimeLeft(TimeLeftUi.Range(360_000, 540_000)), 1),
            LibraryMapping.progress(transcribing),
        )
        val waiting = transcribing.copy(
            running = RunningJob("n1", "Weekly", JobPhase.WaitingForPrevious),
            queue = emptyList(),
        )
        assertEquals(ProgressLine.Waiting, LibraryMapping.progress(waiting)!!.line)
        assertEquals(0, LibraryMapping.progress(waiting)!!.queued)
        val starting = waiting.copy(running = RunningJob("n1", "Weekly", JobPhase.Starting))
        assertEquals(ProgressLine.TimeLeft(TimeLeftUi.Calculating), LibraryMapping.progress(starting)!!.line)
        val download = DownloadProgress(ModelPart.SPEECH, 46, 100, verifying = false)
        val downloading = waiting.copy(running = RunningJob("n1", "Weekly", JobPhase.Downloading(download)))
        assertEquals(ProgressLine.Downloading(ModelPartUi.SPEECH, 46), LibraryMapping.progress(downloading)!!.line)
        val checking = waiting.copy(
            running = RunningJob("n1", "Weekly", JobPhase.Downloading(download.copy(doneBytes = 80, verifying = true))),
        )
        assertEquals(ProgressLine.Checking(80), LibraryMapping.progress(checking)!!.line)

        val standalone = ProcessingState(
            loading = false,
            install = InstallState.Installing(
                parts = setOf(ModelPart.SPEAKERS),
                progress = download.copy(part = ModelPart.SPEAKERS),
                standalone = true,
                waiters = 1,
            ),
            downloading = true,
        )
        val banner = LibraryMapping.progress(standalone)!!
        assertNull("a standalone download opens Settings", banner.noteId)
        assertNull("\"Downloading models\"", banner.title)
        assertEquals(ProgressLine.Downloading(ModelPartUi.SPEAKERS, 46), banner.line)
    }

    @Test fun standaloneBeforeTheFirstByteNamesTheRequestedPart() {
        for (part in ModelPart.entries) {
            val state = ProcessingState(
                loading = false,
                install = InstallState.Installing(setOf(part), null, true, 1),
                downloading = true,
            )
            val expected = ModelPartUi.valueOf(part.name)
            assertEquals(ProgressLine.Downloading(expected, 0), LibraryMapping.progress(state)?.line)
        }
    }

    private fun emptyDraft() = DraftState(
        words = emptyList(),
        labels = emptyMap(),
        automatic = emptySet(),
        suggestions = emptyList(),
        tentativeFromMs = 0,
        namingOpen = true,
    )

    @Test
    fun recordingCard() {
        assertNull(LibraryMapping.recordingPill(RecordingState.Idle))
        val active = RecordingState.Active(
            noteId = "rec",
            title = "",
            defaultTitle = "Voice note 8 Oct, 08:14",
            format = CaptureFormat.OPUS,
            sampleRateHz = 48_000,
            elapsedMs = 1_447_000,
            pause = null,
            space = RecordingSpace(1),
            warning = null,
        )
        assertEquals(RecordingPillUi("Voice note 8 Oct, 08:14", 1_447_000, false), LibraryMapping.recordingPill(active))
        assertEquals(
            RecordingPillUi("Standup", 1_447_000, true),
            LibraryMapping.recordingPill(active.copy(title = "Standup", pause = RecordingPause.USER)),
        )
    }

    /** L-11 (D99): which audio row and whether the text formats show, and why not. */
    @Test
    fun actionsSheetExportSet() {
        val plain = details(libraryRow("p"))
        val plainUi = LibraryMapping.actions(plain, null, NOW, ROME, voiceModelReady = true)
        assertFalse(plainUi.textExportEnabled)
        assertFalse(plainUi.transcriptUnreadable)

        val unreadable = details(docRow("u", DocumentState.UNREADABLE))
        val unreadableUi = LibraryMapping.actions(unreadable, null, NOW, ROME, voiceModelReady = true)
        assertFalse(unreadableUi.textExportEnabled)
        assertTrue("an unreadable transcript says so, not 'no transcript yet'", unreadableUi.transcriptUnreadable)

        // Imported audio without a Zirmeto file offers Original audio; queued or running counts as audio-only.
        val imported = plain.copy(note = plain.note.copy(origin = Origin.IMPORTED_AUDIO))
        val importedUi = LibraryMapping.actions(imported, null, NOW, ROME, voiceModelReady = true)
        assertEquals(DocumentKindUi.Plain("m4a", imported = true), importedUi.documentKind)
        for (state in JobState.entries) {
            val queued = LibraryMapping.actions(imported.copy(job = jobOf("p", state)), null, NOW, ROME, true)
            assertFalse(state.name, queued.textExportEnabled)
        }
    }

    @Test
    fun actionsSheetRows() {
        val plain = details(libraryRow("p"))
        val plainUi = LibraryMapping.actions(plain, null, NOW, ROME, voiceModelReady = true)
        assertEquals(TranscribeRowUi.Transcribe, plainUi.transcribeRow)
        assertEquals(DocumentKindUi.Plain("m4a"), plainUi.documentKind)
        assertFalse(plainUi.textExportEnabled)
        assertEquals(DayLabel.Today, plainUi.recordedDay)

        val doc = details(docRow("d", DocumentState.OK)).copy(
            variants = listOf(
                VariantEntity(noteId = "d", variantId = "v1", ordinal = 0, isDefault = true, speakerCount = 2),
            ),
            speakers = listOf(
                SpeakerEntity("d", "v1", "s1", 0, label = "Luca", isPlaceholder = false),
                SpeakerEntity("d", "v1", "s2", 1, label = "Speaker 2", isPlaceholder = true, placeholderNumber = 2),
            ),
        )
        val docUi = LibraryMapping.actions(doc, null, NOW, ROME, voiceModelReady = true)
        assertEquals(TranscribeRowUi.TranscribeAgain(nextVersion = 2, namesCarry = true), docUi.transcribeRow)
        assertEquals(
            "names carry over only through voiceprints",
            TranscribeRowUi.TranscribeAgain(nextVersion = 2, namesCarry = false),
            LibraryMapping.actions(doc, null, NOW, ROME, voiceModelReady = false).transcribeRow,
        )
        for (state in listOf(DocumentState.UNVERIFIED, DocumentState.UNKNOWN_FORMAT)) {
            val refused = doc.copy(note = doc.note.copy(documentState = state))
            assertTrue(state.name, LibraryMapping.transcribeAgainRefused(refused))
            assertEquals(
                state.name,
                TranscribeRowUi.TranscribeAgainUnavailable,
                LibraryMapping.actions(refused, null, NOW, ROME, voiceModelReady = true).transcribeRow,
            )
        }
        assertFalse(LibraryMapping.transcribeAgainRefused(doc))
        assertEquals(DocumentKindUi.Document, docUi.documentKind)
        assertTrue(docUi.textExportEnabled)
        assertEquals(2, docUi.speakers)

        val states = mapOf(
            JobState.RUNNING to TranscribeRowUi.Stop,
            JobState.QUEUED to TranscribeRowUi.RemoveFromQueue,
            JobState.PAUSED to TranscribeRowUi.ResumeOrStartOver,
            JobState.FAILED to TranscribeRowUi.Transcribe,
        )
        for ((state, row) in states) {
            val job = plain.copy(job = jobOf("p", state))
            val ui = LibraryMapping.actions(job, null, NOW, ROME, voiceModelReady = true)
            assertEquals(state.name, row, ui.transcribeRow)
            assertNull(state.name, ui.busyRow)
            val stopping = LibraryMapping.actions(job, null, NOW, ROME, voiceModelReady = true, stopBusy = true)
            assertEquals(state.name, NoteAction.STOP.takeIf { state == JobState.RUNNING }, stopping.busyRow)
        }

        val unreadable = details(docRow("u", DocumentState.UNREADABLE))
        assertFalse(LibraryMapping.actions(unreadable, null, NOW, ROME, voiceModelReady = true).textExportEnabled)
        assertTrue(LibraryMapping.needsFreshConfirmation(unreadable))
        assertFalse(LibraryMapping.needsFreshConfirmation(doc))

        val recording = details(libraryRow("r", audioKind = AudioKind.LIVE_CAPTURE))
        assertTrue(LibraryMapping.actions(recording, "r", NOW, ROME, voiceModelReady = true).recording)
        assertEquals(JobKind.TRANSCRIBE, jobOf("x", JobState.QUEUED).kind)
    }
}
