package io.codemyriad.cassini.data.db

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.TypeConverters

/**
 * The Room catalogue (docs/architecture.md, section 3.3), opened by absolute path at `AppPaths.database` through
 * [CassiniDatabaseOpener]. Version 2 adds the derived D95 recording time; version 3 adds the file-derived
 * speaker colour slot; version 4 adds the per-device stars (`note_stars`, L-34); version 5 adds the start a person
 * set (`notes.started_at`, D112 / L-87) and an import's last-saved time (`notes.source_modified_at`); version 6
 * adds the file-derived background-voice flag of a speaker (`speakers.background`, D112 / L-86). Each
 * explicit migration preserves authoritative rows and jobs, invalidating legacy document signatures for off-main
 * startup re-derivation, with a MigrationTestHelper test.
 * Destructive fallback migrations are forbidden: a database that cannot be opened is set aside and the catalogue
 * is rebuilt from the files.
 */
@Database(
    entities = [
        NoteEntity::class,
        VariantEntity::class,
        SpeakerEntity::class,
        WordEntity::class,
        NoteTextEntity::class,
        NoteFtsEntity::class,
        JobEntity::class,
        NoteVoiceLinkEntity::class,
        NoteStarEntity::class,
        NoteMomentEntity::class,
        NoteSummary::class,
    ],
    version = CassiniDatabase.VERSION,
    exportSchema = true,
)
@TypeConverters(Converters::class)
abstract class CassiniDatabase : RoomDatabase() {
    companion object {
        const val VERSION = 9
        private const val SUMMARIES_VERSION = 8
        private const val MOMENTS_VERSION = 7

        val MIGRATION_7_8 = object : androidx.room.migration.Migration(MOMENTS_VERSION, SUMMARIES_VERSION) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE note_summaries (note_id TEXT NOT NULL PRIMARY KEY, titleSource TEXT NOT NULL, " +
                        "body TEXT, digest TEXT, model TEXT, weights TEXT, prompt TEXT, " +
                        "pending INTEGER NOT NULL DEFAULT 0, " +
                        "FOREIGN KEY(note_id) REFERENCES notes(id) ON DELETE CASCADE)",
                )
                // Older builds never tracked who named a recording. Preserve all existing titles.
                db.execSQL("INSERT INTO note_summaries(note_id, titleSource) SELECT id, 'user' FROM notes")
            }
        }

        val MIGRATION_8_9 = object : androidx.room.migration.Migration(SUMMARIES_VERSION, VERSION) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE note_summaries ADD COLUMN attempts INTEGER NOT NULL DEFAULT 0")
            }
        }

        /** Schema 3: the file-derived speaker colour slot. */
        private const val SPEAKER_COLOUR_VERSION = 3

        /** Schema 4: the per-device stars. */
        private const val STARS_VERSION = 4

        /** Schema 5: the start a person set and an import's last-saved time. */
        private const val STARTED_AT_VERSION = 5

        /** Schema 6: the file-derived background-voice flag of a speaker. */
        private const val BACKGROUND_VOICE_VERSION = 6

        /**
         * Schema 7 (D116 / D-1290): portable marked moments (`note_moments`). Existing documents have their cached
         * signatures cleared so startup derives any moments already stored in their `.opus` files off-main.
         */
        val MIGRATION_6_7 = object : androidx.room.migration.Migration(BACKGROUND_VOICE_VERSION, MOMENTS_VERSION) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `note_moments` (`note_id` TEXT NOT NULL, `id` TEXT NOT NULL, " +
                        "`at_ms` INTEGER NOT NULL, `label` TEXT, `extra_json` TEXT, " +
                        "PRIMARY KEY(`note_id`, `id`), FOREIGN KEY(`note_id`) REFERENCES `notes`(`id`) " +
                        "ON UPDATE NO ACTION ON DELETE CASCADE )",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_note_moments_note_id_at_ms` " +
                        "ON `note_moments` (`note_id`, `at_ms`)",
                )
                db.execSQL("ALTER TABLE notes ADD COLUMN moments_dirty INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE notes SET document_signature = NULL WHERE audio_kind = 'DOCUMENT'")
            }
        }

        /**
         * Schema 6: background voices are a file fact like the colour slot. The column starts false, and the document
         * signatures are cleared so startup derives the speakers, the searchable body and the preview from the files
         * again.
         */
        val MIGRATION_5_6 = object : androidx.room.migration.Migration(STARTED_AT_VERSION, BACKGROUND_VOICE_VERSION) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE speakers ADD COLUMN background INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE notes SET document_signature = NULL WHERE audio_kind = 'DOCUMENT'")
            }
        }

        /**
         * Schema 5 adds `started_at` and `source_modified_at` and supersedes the document date reader rules (D112):
         * invalidate cached document signatures so startup refresh re-derives `recorded_at` and `created_at` from each
         * file without touching authoritative rows or jobs.
         */
        val MIGRATION_4_5 = object : androidx.room.migration.Migration(STARS_VERSION, STARTED_AT_VERSION) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE notes ADD COLUMN started_at TEXT")
                db.execSQL("ALTER TABLE notes ADD COLUMN source_modified_at INTEGER")
                db.execSQL("UPDATE notes SET document_signature = NULL WHERE audio_kind = 'DOCUMENT'")
            }
        }

        /** Stars are new per-device state: an empty table, every existing row untouched. */
        val MIGRATION_3_4 = object : androidx.room.migration.Migration(SPEAKER_COLOUR_VERSION, STARS_VERSION) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `note_stars` (`note_id` TEXT NOT NULL, `starred_at` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`note_id`), FOREIGN KEY(`note_id`) REFERENCES `notes`(`id`) " +
                        "ON UPDATE NO ACTION ON DELETE CASCADE )",
                )
            }
        }

        /** Colour is a file fact; refresh derived rows without touching authoritative notes or jobs. */
        val MIGRATION_2_3 = object : androidx.room.migration.Migration(2, SPEAKER_COLOUR_VERSION) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE speakers ADD COLUMN colour_index INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE notes SET document_signature = NULL WHERE audio_kind = 'DOCUMENT'")
            }
        }

        /** Preserve authoritative rows/jobs; old document-time caches must be derived again from the file. */
        val MIGRATION_1_2 = object : androidx.room.migration.Migration(1, 2) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE notes ADD COLUMN recorded_at TEXT")
                db.execSQL("ALTER TABLE notes ADD COLUMN capture_started_at INTEGER")
                db.execSQL("ALTER TABLE notes ADD COLUMN capture_audio_sha256 TEXT")
                db.execSQL("ALTER TABLE notes ADD COLUMN legacy_capture_candidate INTEGER")
                // Only an own non-document row's created_at still means capture start, never a cached seal time.
                db.execSQL(
                    "UPDATE notes SET capture_started_at = created_at " +
                        "WHERE origin = 'RECORDED' AND audio_kind != 'DOCUMENT'",
                )
                // V1 adopt retained the capture clock; rebuild used createdAtUtc. Resolve against the file off-main.
                db.execSQL(
                    "UPDATE notes SET legacy_capture_candidate = created_at " +
                        "WHERE origin = 'RECORDED' AND audio_kind = 'DOCUMENT' AND document_state = 'OK'",
                )
                db.execSQL("UPDATE notes SET document_signature = NULL WHERE audio_kind = 'DOCUMENT'")
            }
        }
    }

    abstract fun summaries(): SummaryDao
    abstract fun notes(): NoteDao
    abstract fun cache(): CacheDao
    abstract fun jobs(): JobDao
    abstract fun voiceLinks(): VoiceLinkDao
}
