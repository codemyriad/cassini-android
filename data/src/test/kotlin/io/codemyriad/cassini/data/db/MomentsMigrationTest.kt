package io.codemyriad.cassini.data.db

import androidx.room.testing.MigrationTestHelper
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Schema 7 (cassini-ux D116 / D-1290): portable marked moments table, with document caches re-derived off-main. */
@RunWith(RobolectricTestRunner::class)
class MomentsMigrationTest {
    @get:Rule val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        CassiniDatabase::class.java,
    )

    @Test fun addsNoteMomentsTableCascadesWithNoteAndRefreshesOnlyDocumentCaches() {
        helper.createDatabase("moments-migration", 6).use { db ->
            val columns = "id,title,created_at,added_at,origin,audio_file,audio_kind,duration_ms," +
                "position_ms,title_dirty,document_warnings,trust_acknowledged,document_signature,updated_at"
            db.execSQL(
                "INSERT INTO notes ($columns) VALUES " +
                    "('doc','Keep',1,2,'IMPORTED_DOCUMENT','document.opus','DOCUMENT',3,0,0,'[]',0,'old',5)",
            )
            db.execSQL(
                "INSERT INTO notes ($columns) VALUES " +
                    "('audio','Audio',6,7,'RECORDED','capture.opus','PLAIN',8,0,0,'[]',0,'keep',10)",
            )
        }
        helper.runMigrationsAndValidate("moments-migration", 7, true, CassiniDatabase.MIGRATION_6_7).use { db ->
            db.query("SELECT title, document_signature, moments_dirty FROM notes ORDER BY id").use { rows ->
                assertTrue(rows.moveToFirst())
                assertEquals("Audio", rows.getString(0))
                assertEquals("keep", rows.getString(1))
                assertEquals(0, rows.getInt(2))
                assertTrue(rows.moveToNext())
                assertEquals("Keep", rows.getString(0))
                assertTrue("document caches are invalidated for startup moment derivation", rows.isNull(1))
                assertEquals(0, rows.getInt(2))
            }
            db.query("SELECT COUNT(*) FROM note_moments").use { rows ->
                assertTrue(rows.moveToFirst())
                assertEquals(0, rows.getInt(0))
            }
            db.execSQL(
                "INSERT INTO note_moments (note_id, id, at_ms, label, extra_json) " +
                    "VALUES ('doc', '10000000-0000-4000-8000-000000000001', 4500, 'Kickoff', NULL)",
            )
            db.execSQL("PRAGMA foreign_keys = ON")
            db.execSQL("DELETE FROM notes WHERE id = 'doc'")
            db.query("SELECT COUNT(*) FROM note_moments").use { rows ->
                assertTrue(rows.moveToFirst())
                assertEquals("marked moments cascade with their note", 0, rows.getInt(0))
            }
        }
    }
}
