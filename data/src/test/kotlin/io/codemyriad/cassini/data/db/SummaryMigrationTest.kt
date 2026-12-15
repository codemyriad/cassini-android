package io.codemyriad.cassini.data.db

import androidx.room.testing.MigrationTestHelper
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SummaryMigrationTest {
    @get:Rule val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        CassiniDatabase::class.java,
    )

    @Test fun protectsLegacyTitlesAndPurgesDerivedContentWithTheMeeting() {
        helper.createDatabase("summary", 7).use { db ->
            db.execSQL(
                "INSERT INTO notes (id,title,created_at,added_at,origin,audio_file,audio_kind,duration_ms," +
                    "position_ms,title_dirty,document_warnings,trust_acknowledged,document_signature,updated_at) VALUES " +
                    "('doc','Keep',1,2,'IMPORTED_DOCUMENT','document.opus','DOCUMENT',3,0,0,'[]',0,'old',5)",
            )
        }
        helper.runMigrationsAndValidate("summary", 8, true, CassiniDatabase.MIGRATION_7_8).use { db ->
            db.query("SELECT titleSource, attempts FROM note_summaries WHERE note_id = 'doc'").use {
                assertTrue(it.moveToFirst())
                assertEquals("user", it.getString(0))
                assertEquals(0, it.getInt(1))
            }
            db.execSQL("PRAGMA foreign_keys = ON")
            db.execSQL("DELETE FROM notes WHERE id = 'doc'")
            db.query("SELECT COUNT(*) FROM note_summaries").use {
                assertTrue(it.moveToFirst())
                assertEquals(0, it.getInt(0))
            }
        }
    }
}
