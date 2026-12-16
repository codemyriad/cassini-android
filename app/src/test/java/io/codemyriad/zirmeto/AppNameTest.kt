package io.codemyriad.zirmeto

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * The product name (coordination decision D45): the Play release launcher shows "Zirmeto", in every language,
 * while debug builds show "Zirmeto debug" under `io.codemyriad.zirmeto.debug` so device checks install beside the
 * user's app. Sentences keep the short form "Zirmeto".
 */
@RunWith(RobolectricTestRunner::class)
class AppNameTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val expectedLauncherLabel: String = if (BuildConfig.DEBUG) "Zirmeto debug" else "Zirmeto"
    private val expectedApplicationId: String =
        if (BuildConfig.DEBUG) "io.codemyriad.zirmeto.debug" else "io.codemyriad.zirmeto"

    @Test fun theLauncherLabelMatchesTheBuildType() {
        assertEquals(expectedLauncherLabel, context.applicationInfo.loadLabel(context.packageManager).toString())
        assertEquals("Zirmeto", context.getString(R.string.app_name))
        assertEquals("Open Zirmeto to resume.", context.getString(R.string.notif_paused_public))
        val mainManifest = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File("src/main/AndroidManifest.xml")).documentElement
        val application = mainManifest.getElementsByTagName("application").item(0) as Element
        assertEquals("@string/app_name", application.getAttribute("android:label"))
    }

    @Test
    @Config(qualifiers = "it")
    fun theItalianLauncherShowsTheSameName() {
        assertEquals(expectedLauncherLabel, context.applicationInfo.loadLabel(context.packageManager).toString())
        assertEquals("Zirmeto", context.getString(R.string.app_name))
        assertEquals("Apri Zirmeto per riprendere.", context.getString(R.string.notif_paused_public))
    }

    @Test fun theApplicationIdMatchesTheBuildType() {
        assertEquals(expectedApplicationId, BuildConfig.APPLICATION_ID)
        assertEquals(expectedApplicationId, context.packageName)
    }
}
