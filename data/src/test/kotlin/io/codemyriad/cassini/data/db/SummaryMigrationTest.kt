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

    private fun createNote(version: Int) {
        helper.createDatabase("summary", version).use { db ->
            db.execSQL(
                "INSERT INTO notes (id,title,created_at,added_at,origin,audio_file,audio_kind,duration_ms," +
                    "position_ms,title_dirty,document_warnings,trust_acknowledged,document_signature,updated_at) VALUES " +
                    "('doc','Keep',1,2,'IMPORTED_DOCUMENT','document.opus','DOCUMENT',3,0,0,'[]',0,'old',5)",
            )
            if (version == 8) {
                db.execSQL(
                    "INSERT INTO note_summaries (note_id,titleSource,body,pending) VALUES ('doc','auto','Saved',1)",
                )
            }
        }
    }

    @Test fun preservesPendingSummaryAndTitleOwnershipFromVersionEight() {
        createNote(8)
        helper.runMigrationsAndValidate("summary", 9, true, CassiniDatabase.MIGRATION_8_9).use { db ->
            db.query("SELECT titleSource, body, pending, attempts FROM note_summaries WHERE note_id = 'doc'").use {
                assertTrue(it.moveToFirst())
                assertEquals("auto", it.getString(0))
                assertEquals("Saved", it.getString(1))
                assertEquals(1, it.getInt(2))
                assertEquals(0, it.getInt(3))
            }
        }
    }

    @Test fun protectsLegacyTitlesAndPurgesDerivedContentWithTheMeeting() {
        createNote(7)
        helper.runMigrationsAndValidate(
            "summary",
            9,
            true,
            CassiniDatabase.MIGRATION_7_8,
            CassiniDatabase.MIGRATION_8_9,
        ).use { db ->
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
