package io.codemyriad.zirmeto.data.notes

import android.database.SQLException
import android.util.AtomicFile
import android.util.Log
import androidx.room.withTransaction
import io.codemyriad.zirmeto.core.checkpoint.CheckpointState
import io.codemyriad.zirmeto.core.library.AudioKind
import io.codemyriad.zirmeto.core.library.JobKind
import io.codemyriad.zirmeto.core.library.JobState
import io.codemyriad.zirmeto.core.library.Origin
import io.codemyriad.zirmeto.core.library.PauseReason
import io.codemyriad.zirmeto.core.models.TranscriptStyle
import io.codemyriad.zirmeto.data.AppPaths
import io.codemyriad.zirmeto.data.NoteIds
import io.codemyriad.zirmeto.data.NoteLocks
import io.codemyriad.zirmeto.data.Sha256
import io.codemyriad.zirmeto.data.ZirmetoDispatchers
import io.codemyriad.zirmeto.data.checkpoint.WordLogFile
import io.codemyriad.zirmeto.data.db.JobEntity
import io.codemyriad.zirmeto.data.db.NoteEntity
import io.codemyriad.zirmeto.data.db.ZirmetoDatabase
import io.codemyriad.zirmeto.data.voices.VoiceRepository
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** The title of a note rebuilt from plain audio: "Recovered recording <d MMM>" for its recording time. */
fun interface RecoveredTitle {
    fun of(createdAt: Long): String

    companion object {
        /** The English title; the app passes one built from its string resources. */
        fun english(zone: ZoneId = ZoneId.systemDefault()): RecoveredTitle {
            val date = DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH).withZone(zone)
            return RecoveredTitle { "Recovered recording ${date.format(Instant.ofEpochMilli(it))}" }
        }
    }
}

/**
 * Rebuilds the Room catalogue from the note directories and voice files (docs/architecture.md, sections 3.1, 4.8
 * step 1 and 4.9) when the database was set aside as corrupt, or when a note directory with audio has no row (a
 * missing or emptied database, or a rebuild that stopped partway).
 *
 * For each `notes/<id>/` without a row:
 * - `document.opus` gives a DOCUMENT row with every cache row, verified once (RECORDED when the Opus vendor is
 *   zirmeto-android, else IMPORTED_DOCUMENT; the title is `meeting.title`);
 * - otherwise `capture.*` or `source.*` gives a RECOVERED row titled "Recovered recording <d MMM>": a capture that
 *   did not end cleanly is repaired, and the row is PLAIN, or UNPLAYABLE when nothing plays;
 * - a `work/checkpoint.json` that decodes gives a PAUSED job with reason INTERRUPTED (`reconcileOnStart` validates
 *   it later). The checkpoint is read first, and the row and its job are written in one transaction: otherwise a
 *   crash between them leaves a row without a job, the next rebuild skips the note and `reconcileOnStart` deletes
 *   the checkpoint as orphaned work;
 * - then a `work/sealed` marker is finished by [SealedAdopter.of], which also removes the job row.
 *
 * Then `VoiceRepository.syncLinks` rebuilds `note_voice_links` from `voices/notes/<noteId>.json` and deletes the
 * voice files of notes that have neither a row nor a directory. The rebuild is idempotent (notes that have a row are
 * left alone), never deletes audio, and a storage error in one directory does not stop the others. What only Room
 * held is lost: a rename not yet written into a document, trash state, playback positions and the queue.
 */
// Manual DI: the repositories take their collaborators explicitly.
@Suppress("LongParameterList")
class CatalogueRepository(
    private val database: ZirmetoDatabase,
    private val paths: AppPaths,
    private val dispatchers: ZirmetoDispatchers,
    private val locks: NoteLocks,
    private val documents: DocumentRepository,
    /** Finishes the voices of a sealed job and rebuilds `note_voice_links` from the voice files. */
    private val voices: VoiceRepository,
    private val probe: AudioProbe = AudioProbe.Extractor,
    private val recoveredTitle: RecoveredTitle = RecoveredTitle.english(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val notes = database.notes()
    private val jobs = database.jobs()
    private val adopter = SealedAdopter.of(documents, voices)

    /**
     * Rebuilds when the database at start was set aside ([setAside], from `ZirmetoDatabaseOpener`), and whenever a
     * note directory that holds audio has no row: a missing or emptied database, a rebuild that a crash or an error
     * stopped partway, or an import that died between its rename and its insert. A rebuild only adds what is missing,
     * so the next start finishes an unfinished one. Returns null when no rebuild was needed.
     */
    suspend fun rebuildIfNeeded(setAside: File?): RebuildReport? {
        val needed = setAside != null || uncatalogued().isNotEmpty()
        return if (needed) rebuild() else null
    }

    suspend fun rebuild(): RebuildReport {
        val known = notes.ids().toHashSet()
        val created = mutableListOf<String>()
        val adopted = mutableListOf<String>()
        val paused = mutableListOf<String>()
        val failed = mutableListOf<String>()
        for (dir in noteDirectories().filter { it.name !in known }) {
            val id = dir.name
            // One bad directory must not stop the others. Without a row it keeps its files and the next start tries it
            // again; with a row, `reconcileOnStart` handles what is left in its work directory.
            val added = attempt(dir) { catalogue(dir) }
            if (added == null) failed += id
            if (added == null || added == Added.NOTHING) continue
            created += id
            when (attempt(dir) { adoptSealed(id) }) {
                true -> adopted += id
                false -> if (added == Added.ROW_AND_JOB) paused += id
                null -> failed += id
            }
        }
        val links = voices.syncLinks()
        return RebuildReport(created, adopted, paused, links.links, links.deleted, failed)
    }

    private suspend fun noteDirectories(): List<File> = withContext(dispatchers.io) {
        paths.notes.listFiles().orEmpty().filter { it.isDirectory && NoteIds.isValid(it.name) }.sortedBy { it.name }
    }

    /** The note directories that hold audio (a document, a capture or an import) and have no row. */
    private suspend fun uncatalogued(): List<File> {
        val directories = noteDirectories()
        if (directories.isEmpty()) return emptyList()
        val known = notes.ids().toHashSet()
        return withContext(dispatchers.io) {
            directories.filter { dir ->
                dir.name !in known &&
                    dir.list().orEmpty().any { it == NoteFiles.DOCUMENT || NoteFiles.isPreviousAudio(it) }
            }
        }
    }

    private enum class Added { NOTHING, ROW, ROW_AND_JOB }

    /**
     * Adds the row of one note directory, with the PAUSED job of a checkpoint in the same transaction. NOTHING when
     * the directory holds no audio (an interrupted import, an empty folder).
     */
    private suspend fun catalogue(dir: File): Added {
        val id = dir.name
        val checkpoint = locks.withNoteLock(id, dispatchers.io) { readCheckpoint(paths.work(id)) }
        val job = checkpoint?.let { pausedJob(id, it, clock()) }
        val document = File(dir, NoteFiles.DOCUMENT)
        val documentRow = withContext(dispatchers.io) { if (document.isFile) documentRow(id, document) else null }
        if (documentRow != null) {
            documents.catalogueDocument(documentRow, job)
        } else {
            val plain = locks.withNoteLock(id, dispatchers.io) { plainRow(dir, clock()) } ?: return Added.NOTHING
            // A sealed output awaiting adopt carries the title the note had when the job sealed it.
            val recovered = documents.sealedTitle(id)
            database.withTransaction {
                notes.insert(recovered?.let { plain.copy(title = it) } ?: plain)
                if (recovered != null) database.summaries().protectImportedTitle(id)
                job?.let { jobs.insert(it.copy(seq = (jobs.maxSeq() ?: 0) + 1)) }
            }
        }
        return when {
            notes.note(id) == null -> Added.NOTHING
            job != null -> Added.ROW_AND_JOB
            else -> Added.ROW
        }
    }

    /** The row of a document note before its cache is derived; the document's manifest fills the title and time. */
    private fun documentRow(id: String, document: File): NoteEntity {
        val now = clock()
        val createdAt = document.lastModified()
        val vendor = AudioFiles.vendor(document)
        return NoteEntity(
            id = id,
            title = recoveredTitle.of(createdAt),
            createdAt = createdAt,
            addedAt = now,
            origin = if (APP_VENDORS.any { vendor?.startsWith(it) == true }) Origin.RECORDED else Origin.IMPORTED_DOCUMENT,
            audioFile = NoteFiles.DOCUMENT,
            audioKind = AudioKind.DOCUMENT,
            updatedAt = now,
        )
    }

    /** The row of a note whose audio is a capture or an imported file; null without one. Under the note's lock. */
    private fun plainRow(dir: File, now: Long): NoteEntity? {
        // Only one should exist; a capture comes first.
        val audio = dir.listFiles().orEmpty().filter { it.isFile && NoteFiles.isPreviousAudio(it.name) }
            .minByOrNull { it.name } ?: return null
        val modified = audio.lastModified()
        val capture = audio.name.startsWith(CAPTURE_PREFIX)
        val (kind, durationMs) = if (capture) {
            AudioFiles.finishCapture(audio, probe)
        } else {
            AudioFiles.inspectSource(audio, probe)
        }
        // A capture's file was last written when the recording ended; an import's when it was copied.
        val createdAt = if (capture) (modified - durationMs).coerceAtLeast(0) else modified
        return NoteEntity(
            id = dir.name,
            title = recoveredTitle.of(createdAt),
            createdAt = createdAt,
            addedAt = now,
            origin = Origin.RECOVERED,
            audioFile = audio.name,
            audioKind = kind,
            durationMs = durationMs,
            sourceSha256 = if (capture) null else sha256(audio),
            updatedAt = now,
        )
    }

    /** Finishes a sealed output; true when it was adopted (adopt also removes the PAUSED job). */
    private suspend fun adoptSealed(id: String): Boolean {
        val sealed = withContext(dispatchers.io) { File(paths.work(id), NoteFiles.SEALED_MARKER).isFile }
        return sealed && adopter.adopt(id) is AdoptOutcome.Adopted
    }

    /** `work/checkpoint.json` through `AtomicFile` (which falls back to an interrupted write's backup), or null. */
    private fun readCheckpoint(work: File): CheckpointState? {
        val file = File(work, CHECKPOINT)
        if (!file.isFile && !File(work, "$CHECKPOINT.bak").isFile) return null
        return try {
            val json = JSONObject(String(AtomicFile(file).readFully(), Charsets.UTF_8))
            CheckpointState.decode(json, WordLogFile.read(work, json))
        } catch (error: IOException) {
            Log.w(TAG, "Cannot read $file", error)
            null
        } catch (error: JSONException) {
            Log.w(TAG, "Cannot decode $file", error)
            null
        } catch (error: IllegalArgumentException) {
            Log.w(TAG, "Cannot decode $file", error)
            null
        }
    }

    private fun sha256(file: File): String? = try {
        Sha256.of(file)
    } catch (_: IOException) {
        null
    }

    private companion object {
        const val TAG = "CatalogueRepository"
        val APP_VENDORS = listOf("zirmeto-android", "cassini-android")
        const val CAPTURE_PREFIX = "capture."
        const val CHECKPOINT = "checkpoint.json"
    }
}

/** [block]'s result, or null after a storage error in [dir], which is logged. */
private suspend fun <T : Any> attempt(dir: File, block: suspend () -> T): T? = try {
    block()
} catch (error: IOException) {
    Log.w("CatalogueRepository", "Cannot catalogue $dir", error)
    null
} catch (error: SQLException) {
    Log.w("CatalogueRepository", "Cannot catalogue $dir", error)
    null
}

/** The PAUSED(INTERRUPTED) job of a saved [checkpoint] at [now]; its `seq` is set when it is written. */
private fun pausedJob(id: String, checkpoint: CheckpointState, now: Long) = JobEntity(
    speechIdentity = TranscriptStyle.parse(checkpoint.recognition.cohere?.transcriptStyle)?.jobIdentity ?: checkpoint.model,
    noteId = id,
    seq = 0,
    kind = if (checkpoint.source == NoteFiles.DOCUMENT) JobKind.TRANSCRIBE_AGAIN else JobKind.TRANSCRIBE,
    state = JobState.PAUSED,
    pauseReason = PauseReason.INTERRUPTED,
    doneMs = checkpoint.doneMs,
    totalMs = checkpoint.durationMs,
    words = checkpoint.recognition.chunks.words.size,
    enqueuedAt = now,
    updatedAt = now,
)
