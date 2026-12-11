@file:Suppress("MagicNumber") // SQL column and bind positions, and the FTS4 matchinfo('pcnalx') layout.

package io.codemyriad.cassini.data.search

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import androidx.annotation.WorkerThread
import io.codemyriad.cassini.core.search.EmbeddingRecipe
import io.codemyriad.cassini.core.search.Passage
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ln

/**
 * The derived, disposable D119 passage cache of one library (`contract/SEMANTIC-SEARCH.md`, "Cache lifecycle"): a
 * private SQLite file under the app's cache directory, outside the notes, their `.opus` documents and the backup.
 * Nothing in it is authoritative. A file that cannot be opened, has another schema, or fails a query is deleted and
 * rebuilt from the catalogue.
 *
 * Per recording it keeps the EmbedKey of the published generation, the transcript payload it came from, the
 * `turn-1` passages (with their FTS4 index, the lexical list) and, once a complete set is published, the 256 signed
 * codes of every dense passage. Current speaker merges, background voices, visibility and dates are never stored:
 * search resolves them from the catalogue at query time.
 *
 * Every method blocks: call it off the main thread. One instance serializes its own calls.
 */
@Suppress("TooManyFunctions") // one method per cache operation: publish, query, evict
class PassageIndex(private val file: File) : Closeable {
    private var database: SQLiteDatabase? = null

    /** Bumped on every publish or eviction; the dense snapshot is reloaded when it changes. */
    @Volatile internal var generation = 0L
        private set
    private var dense: DenseSnapshot? = null
    private var loadedAt = -1L

    /** The published generation of one recording. */
    data class Published(
        val noteId: String,
        val embedKey: String,
        val payloadSha256: String,
        val sourceSignature: String,
        val vectorsComplete: Boolean,
    )

    /**
     * A lexical candidate: one passage of the generation [embedKey] and its BM25 relevance (larger ranks higher).
     * Search keeps it only while [embedKey] is the generation it validated against the catalogue.
     */
    data class LexicalHit(
        val noteId: String,
        val ordinal: Int,
        val speaker: String,
        val embedKey: String,
        val score: Double,
        val snippet: String,
    )

    /** One passage of one published generation: a refresh that replaces the generation retires the key. */
    data class RowKey(val noteId: String, val ordinal: Int, val embedKey: String)

    /** A passage row as search returns it. */
    data class Row(
        val noteId: String,
        val ordinal: Int,
        val speaker: String,
        val turnId: Int,
        val positions: List<Int>,
        val startMs: Long,
        val endMs: Long,
        val text: String,
    )

    /**
     * Every published dense code, packed [EmbeddingRecipe.DIMENSIONS] bytes per passage, with the identity, source
     * speaker, EmbedKey and squared norm of each. Scanning it is the brute-force cosine (38.4 MB at 150k passages).
     */
    class DenseSnapshot(
        val noteIds: Array<String>,
        val ordinals: IntArray,
        val speakers: Array<String>,
        val embedKeys: Array<String>,
        val codes: ByteArray,
        val norms: IntArray,
    ) {
        val size: Int get() = ordinals.size
    }

    @WorkerThread
    @Synchronized
    fun published(): Map<String, Published> = guarded {
        it.rawQuery(
            "SELECT note_id, embed_key, payload_sha256, source_signature, vectors_complete FROM recordings",
            null,
        ).use { cursor ->
            buildMap {
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0)
                    val complete = cursor.getInt(4) != 0
                    put(id, Published(id, cursor.getString(1), cursor.getString(2), cursor.getString(3), complete))
                }
            }
        }
    }

    /**
     * Atomically replaces the passages of [noteId] with [passages], the generation [embedKey] of transcript
     * [payloadSha256], without vectors. [stillCurrent] is checked inside the transaction: when the recording is gone
     * or its key moved on, nothing is written and false is returned.
     */
    @WorkerThread
    @Synchronized
    @Suppress("LongParameterList") // one generation: identity, its key fields and its rows
    fun publishPassages(
        noteId: String,
        embedKey: String,
        payloadSha256: String,
        sourceSignature: String,
        passages: List<Passage>,
        stillCurrent: () -> Boolean,
    ): Boolean = guarded { db ->
        transaction(db) {
            if (!stillCurrent()) return@transaction false
            deleteRows(db, noteId)
            db.insertOrThrow(
                "recordings",
                null,
                ContentValues().apply {
                    put("note_id", noteId)
                    put("embed_key", embedKey)
                    put("payload_sha256", payloadSha256)
                    put("source_signature", sourceSignature)
                    put("vectors_complete", 0)
                },
            )
            db.compileStatement(
                "INSERT INTO passages(note_id, ordinal, speaker, turn_id, positions, start_ms, end_ms, text, dense) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            ).use { insert ->
                db.compileStatement("INSERT INTO passage_fts(docid, text) VALUES (?, ?)").use { fts ->
                    for (passage in passages) {
                        insert.clearBindings()
                        insert.bindString(1, noteId)
                        insert.bindLong(2, passage.ordinal.toLong())
                        insert.bindString(3, passage.speaker)
                        insert.bindLong(4, passage.turns.single().toLong())
                        insert.bindBlob(5, encodePositions(passage.positions))
                        insert.bindLong(6, passage.startMs)
                        insert.bindLong(7, passage.endMs)
                        insert.bindString(8, passage.text)
                        insert.bindLong(9, if (passage.dense) 1 else 0)
                        val rowId = insert.executeInsert()
                        fts.bindLong(1, rowId)
                        fts.bindString(2, passage.text)
                        fts.executeInsert()
                    }
                }
            }
            true
        }.also { if (it) generation++ }
    }

    /** Records that the source of [noteId] has [sourceSignature] while its payload (and so its key) is unchanged. */
    @WorkerThread
    @Synchronized
    fun touch(noteId: String, embedKey: String, sourceSignature: String) {
        guarded { db ->
            db.execSQL(
                "UPDATE recordings SET source_signature = ? WHERE note_id = ? AND embed_key = ?",
                arrayOf(sourceSignature, noteId, embedKey),
            )
        }
    }

    /**
     * Ordinal and text of every dense passage of [noteId] whose generation is still [embedKey], for inference.
     * Empty when the generation moved on.
     */
    @WorkerThread
    @Synchronized
    fun densePassages(noteId: String, embedKey: String): List<Pair<Int, String>> = guarded { db ->
        db.rawQuery(
            "SELECT p.ordinal, p.text FROM passages p JOIN recordings r ON r.note_id = p.note_id " +
                "WHERE p.note_id = ? AND r.embed_key = ? AND p.dense = 1 ORDER BY p.ordinal",
            arrayOf(noteId, embedKey),
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getInt(0) to cursor.getString(1)) } }
    }

    /**
     * Publishes the complete vector set of generation [embedKey] of [noteId] at once: every code in [codes] (by
     * ordinal; a passage without a code has no dense search) and the complete flag. Refused (false) when the
     * recording's generation is no longer [embedKey] or [stillCurrent] fails inside the transaction.
     */
    @WorkerThread
    @Synchronized
    fun publishVectors(
        noteId: String,
        embedKey: String,
        codes: Map<Int, ByteArray>,
        stillCurrent: () -> Boolean,
    ): Boolean = guarded { db ->
        require(codes.values.all { it.size == EmbeddingRecipe.DIMENSIONS }) { "codes of the wrong length" }
        transaction(db) {
            val same = db.rawQuery(
                "SELECT 1 FROM recordings WHERE note_id = ? AND embed_key = ?",
                arrayOf(noteId, embedKey),
            ).use { it.moveToFirst() }
            if (!same || !stillCurrent()) return@transaction false
            db.execSQL("UPDATE passages SET code = NULL WHERE note_id = ?", arrayOf(noteId))
            db.compileStatement("UPDATE passages SET code = ? WHERE note_id = ? AND ordinal = ?").use { update ->
                for ((ordinal, code) in codes) {
                    update.bindBlob(1, code)
                    update.bindString(2, noteId)
                    update.bindLong(3, ordinal.toLong())
                    update.executeUpdateDelete()
                }
            }
            db.execSQL("UPDATE recordings SET vectors_complete = 1 WHERE note_id = ?", arrayOf(noteId))
            true
        }.also { if (it) generation++ }
    }

    /** Evicts every recording not in [keep] (removed from the library). Trashed recordings are kept: Restore. */
    @WorkerThread
    @Synchronized
    fun retain(keep: Set<String>) {
        guarded { db ->
            val gone = db.rawQuery("SELECT note_id FROM recordings", null).use { cursor ->
                buildList { while (cursor.moveToNext()) cursor.getString(0).takeIf { it !in keep }?.let(::add) }
            }
            if (gone.isEmpty()) return@guarded
            transaction(db) { gone.forEach { deleteRows(db, it) } }
            generation++
        }
    }

    /** Discards one recording's generation, for example after its source could not be read. */
    @WorkerThread
    @Synchronized
    fun evict(noteId: String) {
        guarded { db -> transaction(db) { deleteRows(db, noteId) } }
        generation++
    }

    /**
     * Passages matching the FTS4 expression [match] (`SearchQuery.fts`, the Library's lexical rules), each with its
     * Okapi BM25 relevance from `matchinfo(passage_fts, 'pcnalx')` (k1 = 1.2, b = 0.75, IDF `ln(1 + (N - n + 0.5) /
     * (n + 0.5))`, so every hit scores above zero).
     */
    @WorkerThread
    @Synchronized
    fun lexical(match: String): List<LexicalHit> = guarded { db ->
        db.rawQuery(
            "SELECT p.note_id, p.ordinal, p.speaker, r.embed_key, matchinfo(passage_fts, 'pcnalx'), " +
                "snippet(passage_fts, char(2), char(3), '…', 0, 15) FROM passage_fts " +
                "JOIN passages p ON p.rowid = passage_fts.docid JOIN recordings r ON r.note_id = p.note_id " +
                "WHERE passage_fts MATCH ?",
            arrayOf(match),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val hit = LexicalHit(
                        noteId = cursor.getString(0),
                        ordinal = cursor.getInt(1),
                        speaker = cursor.getString(2),
                        embedKey = cursor.getString(3),
                        score = bm25(cursor.getBlob(4)),
                        snippet = cursor.getString(5),
                    )
                    add(hit)
                }
            }
        }
    }

    /** The dense codes of every complete generation, reloaded only after a publish or an eviction. */
    @WorkerThread
    @Synchronized
    fun denseSnapshot(): DenseSnapshot = guarded { db ->
        dense?.takeIf { loadedAt == generation } ?: loadDense(db).also {
            dense = it
            loadedAt = generation
        }
    }

    /**
     * The rows of [keys] whose recording still has the published generation the key names. A row whose generation
     * was replaced or evicted since it was ranked is absent, never answered with the new generation's passage.
     */
    @WorkerThread
    @Synchronized
    fun rows(keys: List<RowKey>): Map<RowKey, Row> = guarded { db ->
        val out = HashMap<RowKey, Row>()
        for (key in keys) {
            val (noteId, ordinal, embedKey) = key
            db.rawQuery(
                "SELECT p.speaker, p.turn_id, p.positions, p.start_ms, p.end_ms, p.text FROM passages p " +
                    "JOIN recordings r ON r.note_id = p.note_id " +
                    "WHERE p.note_id = ? AND p.ordinal = ? AND r.embed_key = ?",
                arrayOf(noteId, ordinal.toString(), embedKey),
            ).use { cursor ->
                if (cursor.moveToFirst()) {
                    out[key] = Row(
                        noteId, ordinal, cursor.getString(0), cursor.getInt(1), decodePositions(cursor.getBlob(2)),
                        cursor.getLong(3), cursor.getLong(4), cursor.getString(5),
                    )
                }
            }
        }
        out
    }

    @Synchronized
    override fun close() {
        database?.close()
        database = null
        dense = null
    }

    private fun loadDense(db: SQLiteDatabase): DenseSnapshot {
        val noteIds = ArrayList<String>()
        val ordinals = ArrayList<Int>()
        val speakers = ArrayList<String>()
        val keys = ArrayList<String>()
        val codes = java.io.ByteArrayOutputStream()
        db.rawQuery(
            "SELECT p.note_id, p.ordinal, p.speaker, r.embed_key, p.code FROM passages p " +
                "JOIN recordings r ON r.note_id = p.note_id WHERE r.vectors_complete = 1 AND p.code IS NOT NULL",
            null,
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val code = cursor.getBlob(4)
                if (code.size != EmbeddingRecipe.DIMENSIONS) continue
                noteIds += cursor.getString(0)
                ordinals += cursor.getInt(1)
                speakers += cursor.getString(2)
                keys += cursor.getString(3)
                codes.write(code)
            }
        }
        val packed = codes.toByteArray()
        return DenseSnapshot(
            noteIds.toTypedArray(),
            ordinals.toIntArray(),
            speakers.toTypedArray(),
            keys.toTypedArray(),
            packed,
            IntArray(ordinals.size) { EmbeddingRecipe.squaredNorm(packed, it * EmbeddingRecipe.DIMENSIONS) },
        )
    }

    private fun deleteRows(db: SQLiteDatabase, noteId: String) {
        db.execSQL(
            "DELETE FROM passage_fts WHERE docid IN (SELECT rowid FROM passages WHERE note_id = ?)",
            arrayOf(noteId),
        )
        db.execSQL("DELETE FROM passages WHERE note_id = ?", arrayOf(noteId))
        db.execSQL("DELETE FROM recordings WHERE note_id = ?", arrayOf(noteId))
    }

    /**
     * Runs [block] on the open database. A corrupt or unreadable file is discarded and the call retried once on an
     * empty cache, which the next refresh fills again from the catalogue (a second failure propagates).
     */
    @Suppress("SwallowedException") // the cache is disposable: the failure is answered by rebuilding it
    private fun <T> guarded(block: (SQLiteDatabase) -> T): T = try {
        block(open())
    } catch (_: SQLiteException) {
        discard()
        block(open())
    }

    private fun <T> transaction(db: SQLiteDatabase, block: () -> T): T {
        db.beginTransaction()
        try {
            return block().also { db.setTransactionSuccessful() }
        } finally {
            db.endTransaction()
        }
    }

    /** The open database; a file of another schema (or none) is replaced by an empty one of [SCHEMA]. */
    private fun open(): SQLiteDatabase = database ?: run {
        file.parentFile?.let { parent -> check(parent.isDirectory || parent.mkdirs()) { "cannot create $parent" } }
        val existing = SQLiteDatabase.openOrCreateDatabase(file, null)
        if (existing.version == SCHEMA) {
            existing.also { database = it }
        } else {
            existing.close()
            deleteFiles()
            create()
        }
    }

    private fun create(): SQLiteDatabase {
        val db = SQLiteDatabase.openOrCreateDatabase(file, null)
        transaction(db) {
            db.execSQL(
                "CREATE TABLE recordings (note_id TEXT PRIMARY KEY NOT NULL, embed_key TEXT NOT NULL, " +
                    "payload_sha256 TEXT NOT NULL, source_signature TEXT NOT NULL, vectors_complete INTEGER NOT NULL)",
            )
            db.execSQL(
                "CREATE TABLE passages (rowid INTEGER PRIMARY KEY AUTOINCREMENT, note_id TEXT NOT NULL, " +
                    "ordinal INTEGER NOT NULL, speaker TEXT NOT NULL, turn_id INTEGER NOT NULL, positions BLOB NOT NULL, " +
                    "start_ms INTEGER NOT NULL, end_ms INTEGER NOT NULL, text TEXT NOT NULL, dense INTEGER NOT NULL, " +
                    "code BLOB, UNIQUE(note_id, ordinal))",
            )
            // The same tokenizer as the Library's note_fts, so lexical passage hits follow the Library search rules.
            db.execSQL("CREATE VIRTUAL TABLE passage_fts USING fts4(text, tokenize=unicode61 \"remove_diacritics=1\")")
            db.version = SCHEMA
        }
        database = db
        return db
    }

    private fun discard() {
        close()
        deleteFiles()
        generation++
    }

    private fun deleteFiles() {
        SQLiteDatabase.deleteDatabase(file)
    }

    internal companion object {
        /** Bump to discard every cache built with an older layout. */
        const val SCHEMA = 1

        private const val K1 = 1.2
        private const val B = 0.75
        private const val HALF = 0.5

        fun encodePositions(positions: List<Int>): ByteArray =
            ByteBuffer.allocate(positions.size * Int.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
                .also { buffer -> positions.forEach(buffer::putInt) }.array()

        fun decodePositions(bytes: ByteArray): List<Int> {
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            return List(bytes.size / Int.SIZE_BYTES) { buffer.getInt() }
        }

        /** Okapi BM25 over one column from an FTS4 `matchinfo(..., 'pcnalx')` blob (native byte order). */
        fun bm25(blob: ByteArray): Double {
            val ints = ByteBuffer.wrap(blob).order(ByteOrder.nativeOrder()).asIntBuffer()
            fun at(i: Int): Long = ints.get(i).toLong() and 0xffffffffL
            val phrases = at(0).toInt()
            val columns = at(1).toInt()
            val documents = at(2).toDouble()
            val average = at(3).toDouble()
            val length = at(3 + columns).toDouble()
            val hits = 3 + 2 * columns
            var score = 0.0
            for (phrase in 0 until phrases) {
                val base = hits + 3 * phrase * columns
                val frequency = at(base).toDouble()
                val containing = at(base + 2).toDouble()
                if (frequency == 0.0) continue
                val idf = ln(1 + (documents - containing + HALF) / (containing + HALF))
                val norm = if (average > 0) 1 - B + B * length / average else 1.0
                score += idf * frequency * (K1 + 1) / (frequency + K1 * norm)
            }
            return score
        }
    }
}
