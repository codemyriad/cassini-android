package io.codemyriad.cassini.data

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Robolectric fetches its android-all jars itself, from repo1.maven.org unless told otherwise, and GitHub-hosted
 * runners get HTTP 429 there (D-1258). The root build.gradle.kts passes the Google mirror to every Test task; this
 * proves the property reaches the forked test JVM that Robolectric reads it from.
 */
class RobolectricMirrorTest {
    @Test
    fun robolectricDownloadsFromGoogleMavenCentralMirror() {
        assertEquals(
            "https://maven-central.storage-download.googleapis.com/maven2/",
            System.getProperty("robolectric.dependency.repo.url"),
        )
    }
}
