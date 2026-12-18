package io.codemyriad.zirmeto.data.notes

import io.codemyriad.zirmeto.core.export.ReadingText
import io.codemyriad.zirmeto.core.format.DocumentState
import io.codemyriad.zirmeto.core.format.Word
import io.codemyriad.zirmeto.core.format.ZirmetoDocument
import io.codemyriad.zirmeto.core.format.backgroundSpeakers
import io.codemyriad.zirmeto.core.format.markedMoments
import io.codemyriad.zirmeto.core.library.AudioKind
import io.codemyriad.zirmeto.core.library.Origin
import io.codemyriad.zirmeto.core.library.PreviewText
import io.codemyriad.zirmeto.core.library.VariantKind
import io.codemyriad.zirmeto.core.speakers.DefaultLabels
import io.codemyriad.zirmeto.core.speakers.SpeakerStats
import io.codemyriad.zirmeto.data.db.NoteCache
import io.codemyriad.zirmeto.data.db.NoteEntity
import io.codemyriad.zirmeto.data.db.NoteMomentEntity
import io.codemyriad.zirmeto.data.db.SpeakerEntity
import io.codemyriad.zirmeto.data.db.VariantEntity
import io.codemyriad.zirmeto.data.db.WordEntity
import org.json.JSONObject
import java.util.UUID

/**
 * Builds every cache row of a note from its document (docs/architecture.md, sections 3.1 and 3.3): the derived
 * columns of the note row, the variants, the speakers (`SpeakerStats`), the word cache, the searchable body and the
 * Library preview. Pure: the repository writes the result in one transaction with the document signature.
 */
internal object DocumentDerivation {
    /**
     * The cache of [row] from [document], the file version with [signature]. `notes.title` is authoritative and kept;
     * `title_dirty` is set when the document has a manifest whose title differs. [select] replaces the selected
     * variant (adopt, merge); otherwise the row's selection is kept while it names a readable variant.
     */
    @Suppress("LongParameterList") // pure derivation from row + document + signature + caller options
    fun derive(
        row: NoteEntity,
        document: ZirmetoDocument,
        signature: String?,
        now: Long,
        select: String? = null,
        clearMomentsDirty: Boolean = false,
        localResults: Set<String> = emptySet(),
    ): NoteCache {
        // Readable variants as (id, words), in manifest order.
        val readable = document.variants.mapNotNull { variant -> variant.transcript?.let { variant.id to it.words } }
        val selected = (select ?: row.selectedVariant)?.takeIf { id -> readable.any { it.first == id } }
        val shown = readable.firstOrNull { it.first == (selected ?: document.defaultId) } ?: readable.firstOrNull()
        val shownWords = shown?.second.orEmpty()
        val labels = speakerLabels(shownWords, document)
        val bounded = wordEndsBoundedByAudio(document)
        // Background voices (D112 / L-86) stay out of the searchable body and the preview.
        val background = document.backgroundSpeakers
        val heard = if (background.isEmpty()) shownWords else shownWords.filter { it.speaker !in background }
        val meeting = document.manifest?.optJSONObject("meeting")
        val capture = row.captureProvenance(document)
        val time = row.recordingTime(document, capture.start?.let(java.time.Instant::ofEpochMilli))
        val keepLocalMoments = row.momentsDirty && !clearMomentsDirty
        val note = row.copy(
            recordedAt = time?.cacheValue,
            captureStartedAt = capture.start,
            captureAudioSha256 = capture.audioSha256,
            legacyCaptureCandidate = capture.legacyCandidate,
            // The start the person set orders the note (D112); the cache keeps what the file states.
            createdAt = (row.userStart() ?: time)?.instant?.toEpochMilli() ?: document.packagingInstant()?.toEpochMilli()
                ?: row.createdAt,
            audioFile = NoteFiles.DOCUMENT,
            audioKind = AudioKind.DOCUMENT,
            durationMs = meeting?.optLong("durationMs", row.durationMs) ?: row.durationMs,
            documentState = document.documentState,
            documentError = errorOf(document),
            documentWarnings = document.warnings,
            documentSignature = signature,
            meetingId = meeting?.optString("id")?.ifEmpty { null } ?: row.meetingId,
            selectedVariant = selected,
            preview = PreviewText.of(heard, row.positionMs, labels, bounded)?.display,
            titleDirty = document.manifest != null && document.title != row.title,
            momentsDirty = keepLocalMoments,
            updatedAt = now,
        )
        return NoteCache(
            note = note,
            variants = variantRows(row, document, localResults),
            speakers = readable.flatMap { (id, words) -> speakerRows(row.id, document, id, words, background) },
            words = readable.flatMap { (id, words) ->
                words.mapIndexed { index, word ->
                    WordEntity(row.id, id, index, word.startMs, word.endMs, word.speaker, word.text)
                }
            },
            body = ReadingText.body(heard, { labels[it] ?: it }, bounded),
            moments = momentRows(row.id, document, keepLocalMoments),
        )
    }

    private fun speakerLabels(words: List<Word>, document: ZirmetoDocument): Map<String, String> =
        words.map { it.speaker }.distinct().withIndex().associate { (ordinal, id) ->
            id to (DefaultLabels.stored(id, document.speakerLabel(id)) ?: "Speaker ${ordinal + 1}")
        }

    private fun momentRows(noteId: String, document: ZirmetoDocument, keepLocalMoments: Boolean): List<NoteMomentEntity>? =
        if (keepLocalMoments) {
            null
        } else {
            document.manifest?.let {
                document.markedMoments.mapIndexed { index, moment ->
                    val stableId = moment.id.ifBlank {
                        UUID.nameUUIDFromBytes("zirmeto-moment:$noteId:$index:${moment.atMs}".toByteArray()).toString()
                    }
                    NoteMomentEntity(noteId, stableId, moment.atMs, moment.label, moment.extraJson)
                }
            }
        }

    /** The document's own error: the I/O error of an unreadable file, or why its metadata is invalid. */
    private fun errorOf(document: ZirmetoDocument): String? = when (document.documentState) {
        DocumentState.UNREADABLE, DocumentState.INVALID_METADATA -> document.warnings.firstOrNull()
        else -> null
    }

    private fun variantRows(row: NoteEntity, document: ZirmetoDocument, localResults: Set<String>): List<VariantEntity> {
        val completed = if (row.origin == Origin.IMPORTED_DOCUMENT) {
            document.completedEmptyIds?.plus(localResults)
        } else {
            null
        }
        return document.variants.mapIndexed { ordinal, variant ->
            variantRow(row.id, document, variant, ordinal, completed)
        }
    }

    private fun variantRow(
        noteId: String,
        document: ZirmetoDocument,
        variant: ZirmetoDocument.Variant,
        ordinal: Int,
        completed: Set<String>?,
    ): VariantEntity {
        val words = variant.transcript?.words
        val processing = processingOf(document, variant.id)
        return VariantEntity(
            noteId = noteId,
            variantId = variant.id,
            ordinal = ordinal,
            isDefault = variant.id == document.defaultId,
            createdAtUtc = variant.descriptor.optString("createdAtUtc").ifEmpty { null },
            language = variant.transcript?.language ?: variant.descriptor.optString("language"),
            kind = when {
                completed != null -> if (variant.id in completed) VariantKind.NO_SPEECH else VariantKind.PLACEHOLDER
                processing?.has(MERGES) == true -> VariantKind.MERGED
                else -> VariantKind.TRANSCRIBED
            },
            derivedFrom = processing?.optString(DERIVED_FROM)?.ifEmpty { null },
            wordCount = words?.size ?: variant.descriptor.optInt("wordCount"),
            speakerCount = words?.mapTo(HashSet()) { it.speaker }?.size ?: 0,
            speakersToldApart = processing?.has(DIARIZATION) == true,
            inferenceMs = processing?.takeIf { it.has(INFERENCE_MS) }?.optLong(INFERENCE_MS),
            wordEndsBoundedByAudio = wordEndsBoundedByAudio(document),
            readable = words != null,
            error = variant.error,
        )
    }

    private fun speakerRows(
        noteId: String,
        document: ZirmetoDocument,
        variantId: String,
        words: List<Word>,
        background: Set<String>,
    ): List<SpeakerEntity> =
        SpeakerStats.of(words, wordEndsBoundedByAudio(document)).values.map { stat ->
            val label = document.speakerLabel(stat.speakerId) ?: stat.speakerId
            val placeholder = document.speakerProvenance(stat.speakerId) == "unnamed" || DefaultLabels.isDefault(stat.speakerId, label)
            SpeakerEntity(
                noteId = noteId,
                variantId = variantId,
                speakerId = stat.speakerId,
                ordinal = stat.ordinal,
                colourIndex = document.speakerColourIndex(stat.speakerId) ?: stat.ordinal.toLong(),
                label = label,
                isPlaceholder = placeholder,
                placeholderNumber = if (placeholder) placeholderNumber(label) ?: (stat.ordinal + 1) else null,
                speakingMs = stat.speakingMs,
                wordCount = stat.wordCount,
                turnCount = stat.turnCount,
                firstMs = stat.firstMs,
                sampleStartMs = stat.sample?.startMs,
                sampleEndMs = stat.sample?.endMs,
                background = stat.speakerId in background,
            )
        }

    /** The number of a placeholder label such as "Speaker 3"; null for a raw speaker id or a blank label. */
    private fun placeholderNumber(label: String): Int? =
        DefaultLabels.PREFIXES.firstNotNullOfOrNull { prefix ->
            if (label.startsWith(prefix)) label.removePrefix(prefix).toIntOrNull() else null
        }

    /** Only the literal JSON boolean true attests measured ends, as in the viewer. */
    fun wordEndsBoundedByAudio(document: ZirmetoDocument): Boolean =
        document.manifest?.optJSONObject("provenance")?.optJSONObject("wordTimings")?.opt("endsBoundedByAudio") == true

    /** The provenance record of one variant: `provenance.speechToText.<variantId>`. */
    fun processingOf(document: ZirmetoDocument, variantId: String): JSONObject? =
        document.manifest?.optJSONObject("provenance")?.optJSONObject("speechToText")?.optJSONObject(variantId)

    private const val MERGES = "x-speakerMerges"
    private const val DERIVED_FROM = "x-derivedFromTranscript"
    private const val DIARIZATION = "x-speakerDiarization"
    private const val INFERENCE_MS = "x-inferenceMs"
}
