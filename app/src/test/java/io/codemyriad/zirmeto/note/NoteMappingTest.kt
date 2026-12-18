package io.codemyriad.zirmeto.note

import io.codemyriad.zirmeto.core.asr.ProgressAnchor
import io.codemyriad.zirmeto.core.library.AudioKind
import io.codemyriad.zirmeto.core.library.JobState
import io.codemyriad.zirmeto.core.library.Origin
import io.codemyriad.zirmeto.core.library.VariantKind
import io.codemyriad.zirmeto.engine.job.BatteryLine
import io.codemyriad.zirmeto.engine.job.JobPhase
import io.codemyriad.zirmeto.engine.job.ProgressHeadline
import io.codemyriad.zirmeto.engine.job.RunningProgress
import io.codemyriad.zirmeto.engine.job.Step
import io.codemyriad.zirmeto.engine.job.TimeLeft
import io.codemyriad.zirmeto.processing.NoteJobState
import io.codemyriad.zirmeto.ui.components.TrackAnchor
import io.codemyriad.zirmeto.ui.note.NoteMode
import io.codemyriad.zirmeto.ui.note.ProvenanceUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The Document info texts and the progress card that NoteMapping derives (features.md sections 3.1 and 6). */
class NoteMappingTest {
    @Test fun stoppingMakesOnlyTheExistingStopControlBusy() {
        val row = job(JobState.RUNNING)
        val details = documentNote().copy(job = row)
        val phase = NoteJobState(row, ahead = 0, phase = JobPhase.Stopping())
        val card = requireNotNull(NoteMapping.card(JobPhase.Stopping()))
        val mode = NoteMapping.mode(details, phase, card) as NoteMode.Processing
        assertEquals(card, mode.card)
        assertEquals(true, mode.stopBusy)
        val restarted = NoteMapping.mode(details, phase.copy(phase = JobPhase.Starting), card) as NoteMode.Processing
        assertEquals(false, restarted.stopBusy)
    }

    @Test fun subtitlePreservesALocalLabelAndDoesNotInventUnknownTime() {
        val note = documentNote().note
        val now = io.codemyriad.zirmeto.library.NOW
        val zone = io.codemyriad.zirmeto.library.ROME
        val unknown = NoteMapping.subtitle(note.copy(recordedAt = null), now, zone)
        assertEquals(io.codemyriad.zirmeto.ui.format.DayLabel.Unknown, unknown.day)
        val local = NoteMapping.subtitle(note.copy(recordedAt = "2026-10-07T23:59:00"), now, zone)
        assertEquals("2026-10-07T23:59:00", local.recordedLabel)
    }

    @Test fun provenanceMarksEveryNoteNotRecordedHere() {
        val details = documentNote()
        val note = details.note
        val variant = details.variants.single()
        assertNull(NoteMapping.provenance(note, variant))
        assertNull(NoteMapping.provenance(note.copy(origin = Origin.RECOVERED), variant))
        val plain = note.copy(origin = Origin.IMPORTED_AUDIO, audioKind = AudioKind.PLAIN)
        assertEquals(ProvenanceUi.IMPORTED, NoteMapping.provenance(plain, null))
        // Imported audio transcribed on this phone keeps Imported without the attribution.
        val transcribedHere = note.copy(origin = Origin.IMPORTED_AUDIO)
        assertEquals(ProvenanceUi.IMPORTED, NoteMapping.provenance(transcribedHere, variant))
    }

    @Test fun anImportedZirmetoFileWithItsOwnTranscriptWasTranscribedElsewhere() {
        val details = documentNote()
        val variant = details.variants.single()
        val added = java.time.Instant.parse(requireNotNull(variant.createdAtUtc)).toEpochMilli()
        val note = details.note.copy(origin = Origin.IMPORTED_DOCUMENT, addedAt = added + 1)
        assertEquals(ProvenanceUi.IMPORTED_OTHER_DEVICE, NoteMapping.provenance(note, variant))
        val undated = variant.copy(createdAtUtc = null)
        assertEquals(ProvenanceUi.IMPORTED_OTHER_DEVICE, NoteMapping.provenance(note, undated))
        // A variant written here after the import, an empty transcript (D12) or an unreadable one is not.
        assertEquals(ProvenanceUi.IMPORTED, NoteMapping.provenance(note.copy(addedAt = added), variant))
        assertEquals(ProvenanceUi.IMPORTED, NoteMapping.provenance(note, variant.copy(wordCount = 0)))
        val silent = variant.copy(wordCount = 0, kind = VariantKind.NO_SPEECH)
        assertEquals(ProvenanceUi.IMPORTED_OTHER_DEVICE, NoteMapping.provenance(note, silent))
        assertEquals(ProvenanceUi.IMPORTED, NoteMapping.provenance(note.copy(addedAt = added), silent))
        assertEquals(ProvenanceUi.IMPORTED, NoteMapping.provenance(note, variant.copy(readable = false)))
        assertEquals(ProvenanceUi.IMPORTED, NoteMapping.provenance(note, variant.copy(createdAtUtc = "not a time")))
        assertEquals(ProvenanceUi.IMPORTED, NoteMapping.provenance(note, null))
        val now = io.codemyriad.zirmeto.library.NOW
        val subtitle = NoteMapping.subtitle(note, now, io.codemyriad.zirmeto.library.ROME, variant)
        assertEquals(ProvenanceUi.IMPORTED_OTHER_DEVICE, subtitle.provenance)
    }

    @Test
    fun documentInfoNamesTheSpeechModel() {
        assertEquals("Parakeet Ultra, INT8", NoteMapping.modelName("moondream/parakeet-ultra INT8"))
        assertEquals("Parakeet Ultra", NoteMapping.modelName("moondream/parakeet-ultra"))
        assertEquals("moondream/parakeet-ultra-2 INT8", NoteMapping.modelName("moondream/parakeet-ultra-2 INT8"))
        // The model of 0.2.0 and earlier development builds is a model like any other (D51).
        assertEquals("nvidia/parakeet-tdt-0.6b-v3 INT8", NoteMapping.modelName("nvidia/parakeet-tdt-0.6b-v3 INT8"))
        assertEquals("a model this app does not know", "whisper-large", NoteMapping.modelName("whisper-large"))
        assertEquals("nvidia/parakeet-tdt-0.6b-v30", NoteMapping.modelName("nvidia/parakeet-tdt-0.6b-v30"))
    }

    @Test
    fun theCardCarriesTheAnchorOfTheTrack() {
        val progress = RunningProgress(
            headline = ProgressHeadline.FINDING_WORDS,
            rangeStartMs = 52_000,
            rangeEndMs = 80_000,
            percent = 20,
            step = Step.WORDS_AND_VOICES,
            matchingSkipped = false,
            timeLeft = TimeLeft.Calculating,
            doneMs = 54_000,
            totalMs = 260_000,
            battery = BatteryLine.Unavailable,
            words = 120,
            lowMemory = false,
            anchor = ProgressAnchor(0.2f, 0.3f, 52_000f, 16_200),
        )
        assertEquals(TrackAnchor(0.2f, 0.3f, 52_000f, 16_200), NoteMapping.card(progress).anchor)
        assertNull(NoteMapping.card(progress.copy(anchor = null)).anchor)
    }
}
