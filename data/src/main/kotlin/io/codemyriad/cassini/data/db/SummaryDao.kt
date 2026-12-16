package io.codemyriad.cassini.data.db

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import io.codemyriad.cassini.data.notes.NoteTitles
import kotlinx.coroutines.flow.Flow
import java.security.MessageDigest

/** Kept outside the derived transcript cache so rebuilding it cannot revert title ownership. */
@Entity(
    tableName = "note_summaries",
    foreignKeys = [
        ForeignKey(
            entity = NoteEntity::class,
            parentColumns = ["id"],
            childColumns = ["note_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class NoteSummary(
    @PrimaryKey @ColumnInfo(name = "note_id") val noteId: String,
    val titleSource: String = "default",
    val body: String? = null,
    val digest: String? = null,
    val model: String? = null,
    val weights: String? = null,
    val prompt: String? = null,
    @ColumnInfo(defaultValue = "0") val pending: Boolean = false,
    @ColumnInfo(defaultValue = "0") val attempts: Int = 0,
)

enum class SummaryMatch { CURRENT, CHANGED, GONE }

data class SummaryInput(val text: String, val digest: String, val userTitle: Boolean)

data class SummaryWord(val speaker: String, val label: String, val number: Int?, val text: String)

data class SummaryVersion(val signature: String?, val variant: String?, val digest: String?, val body: String?)

private const val LIVE = " FROM notes n WHERE n.id = :id AND n.trashed_at IS NULL AND n.document_state = 'OK'"

@Suppress("TooManyFunctions") // Room queries and their transactional wrappers.
@Dao
abstract class SummaryDao {
    @Transaction
    open fun enqueue(id: String) {
        val old = saved(id) ?: NoteSummary(id)
        save(old.copy(pending = true))
    }

    @Query("SELECT note_id FROM note_summaries WHERE pending = 1")
    abstract fun pending(): List<String>

    @Query("SELECT note_id FROM note_summaries WHERE pending = 1 ORDER BY note_id")
    abstract fun pendingIds(): Flow<List<String>>

    // Commit before entering JNI. A process kill skips resetAttempts and leaves the count for startup.
    @Query("UPDATE note_summaries SET attempts = attempts + 1 WHERE note_id = :id AND pending = 1 AND attempts < 2")
    abstract fun beginAttempt(id: String): Int

    @Query("UPDATE note_summaries SET attempts = 0 WHERE note_id = :id AND attempts > 0")
    abstract fun resetAttempts(id: String)

    @Query("SELECT note_id FROM note_summaries WHERE pending = 1 AND attempts >= 2")
    protected abstract fun exhausted(): List<String>

    @Transaction
    open fun recoverFailures(): List<String> = exhausted().onEach { finish(it) }

    @Query("UPDATE note_summaries SET pending = 0, attempts = 0 WHERE note_id = :id AND pending = 1")
    abstract fun finish(id: String)

    @Query("SELECT * FROM note_summaries WHERE note_id = :id")
    abstract fun saved(id: String): NoteSummary?

    @Query(
        "SELECT n.document_signature AS signature, n.selected_variant AS variant, s.digest, s.body " +
            "FROM notes n LEFT JOIN note_summaries s ON n.id = s.note_id WHERE n.id = :id AND n.trashed_at IS NULL",
    )
    abstract fun changes(id: String): Flow<SummaryVersion?>

    @Query(
        "SELECT w.speaker, COALESCE(s.label, '') AS label, s.placeholder_number AS number, w.text " +
            "FROM words w LEFT JOIN speakers s ON s.note_id = w.note_id AND s.variant_id = w.variant_id " +
            "AND s.speaker_id = w.speaker WHERE w.note_id = :id AND COALESCE(s.background, 0) = 0 " +
            "AND w.variant_id = (SELECT ${Sql.SELECTED_VARIANT}$LIVE) ORDER BY w.idx",
    )
    protected abstract fun words(id: String): List<SummaryWord>

    @Transaction
    open fun input(id: String, speaker: (Int) -> String): SummaryInput? {
        val text = render(words(id), speaker)
        if (text.isBlank()) return null
        val bytes = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
        val digest = bytes.joinToString("") { "%02x".format(it) }
        return SummaryInput(text, digest, saved(id)?.titleSource == "user")
    }

    /** Imported and rebuilt documents can carry a title set on another device. */
    @Query("INSERT OR IGNORE INTO note_summaries(note_id, titleSource) VALUES (:id, 'user')")
    abstract fun protectImportedTitle(id: String)

    /** Called inside the cache replacement transaction, after re-reading the note. */
    @Transaction
    open fun claimDraft(id: String): Boolean {
        val old = saved(id) ?: NoteSummary(id)
        if (old.titleSource == "user") return false
        save(old.copy(titleSource = "auto"))
        return true
    }

    @Upsert
    protected abstract fun save(summary: NoteSummary)

    @Query("UPDATE notes SET title = :title, title_dirty = 1, updated_at = :now WHERE id = :id")
    protected abstract fun title(id: String, title: String, now: Long)

    @Query("UPDATE note_text SET title = :title WHERE note_id = :id")
    protected abstract fun searchTitle(id: String, title: String)

    /** Compare and publish in one transaction. A rename, merge, edit or deletion may race any stage. */
    @Transaction
    open fun publish(result: NoteSummary, candidate: String?, speaker: (Int) -> String, now: Long): SummaryMatch {
        val id = result.noteId
        val current = input(id, speaker) ?: return SummaryMatch.GONE
        // A verified body keeps its original digest for the stale warning. Titles must match the live transcript.
        val matches = current.digest == result.digest
        val old = saved(id) ?: NoteSummary(id)
        // A crash during optional title refinement must not regenerate a verified body.
        val next = if (result.body == null) {
            old
        } else {
            result.copy(titleSource = old.titleSource, pending = false, attempts = 0)
        }
        val clean = candidate?.let(NoteTitles::clean)?.takeIf { matches && !current.userTitle }
        if (clean != null) {
            title(id, clean, now)
            searchTitle(id, clean)
            save(next.copy(titleSource = "auto"))
        } else if (result.body != null) {
            save(next)
        }
        return if (matches) SummaryMatch.CURRENT else SummaryMatch.CHANGED
    }

    companion object {
        // The compressor keeps whole turns containing questions or dates. Bound even unpunctuated speech.
        private const val MAX_TURN_WORDS = 40

        internal fun render(words: List<SummaryWord>, speaker: (Int) -> String): String = buildString {
            var last: String? = null
            var count = 0
            val labels = mutableMapOf<String, String>()
            for (word in words) {
                if (word.text.isBlank()) continue
                if (last != word.speaker || count >= MAX_TURN_WORDS) {
                    count = 0
                    if (isNotEmpty()) appendLine()
                    val name = labels.getOrPut(word.speaker) {
                        word.number?.let(speaker) ?: word.label.ifBlank { speaker(labels.size + 1) }
                    }
                    append(name)
                    append(':')
                    last = word.speaker
                }
                val text = word.text.trim()
                append(' ').append(text)
                count++
                if (text.last() in ".?!。？！") last = null
            }
        }
    }
}
