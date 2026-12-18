package io.codemyriad.zirmeto.models

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import io.codemyriad.zirmeto.core.models.SpeechModel
import io.codemyriad.zirmeto.data.AppPaths
import io.codemyriad.zirmeto.data.ZirmetoDispatchers
import io.codemyriad.zirmeto.data.models.ModelFetcher
import io.codemyriad.zirmeto.data.models.ModelRepository
import io.codemyriad.zirmeto.data.settings.SettingsRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
class ParakeetRecommendationTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun failedPlatformInspectionHidesTheOfferAndResumeStillRechecks() = runTest {
        val probes = AtomicInteger()
        val context = object : ContextWrapper(ApplicationProvider.getApplicationContext<Context>()) {
            override fun getSystemService(name: String): Any? {
                probes.incrementAndGet()
                throw SecurityException("Lab capability inspection refused")
            }
        }
        val paths = AppPaths(folder.newFolder("root"), folder.newFolder("cache"))
        val settingsJob = Job()
        val settings = SettingsRepository.create(paths, CoroutineScope(Dispatchers.IO + settingsJob))
        val models = ModelRepository(
            paths,
            settings,
            ZirmetoDispatchers(),
            ModelFetcher { _, _, _ -> error("No download") },
        )
        val reports = Channel<ParakeetRecommendationState>()
        try {
            models.refresh()
            settings.recordWhistleCompleted("first")
            val recommendation = ParakeetRecommendation(
                context,
                paths,
                models,
                settings,
                CompletableDeferred(true),
                Dispatchers.IO,
            )
            val collector = launch { recommendation.state.collect { reports.send(it) } }
            try {
                assertFalse(reports.receive().visible)
                recommendation.refresh()
                assertFalse(reports.receive().visible)
                assertEquals(2, probes.get())
            } finally {
                collector.cancelAndJoin()
            }
            val unavailable = ParakeetRecommendation(
                context,
                paths,
                models,
                settings,
                CompletableDeferred(false),
                Dispatchers.IO,
            )
            assertFalse(unavailable.state.first().visible)
            assertEquals("Whistle unavailable: no suggestion inspection or misleading body", 2, probes.get())
            settings.setSpeechModel(SpeechModel.COHERE_NANO)
            assertFalse(recommendation.state.first().visible)
            assertEquals("A prior Whistle note must not trigger an offer while Cohere is selected", 2, probes.get())
            settings.setSpeechModel(SpeechModel.INCLUDED)
            assertFalse(recommendation.state.first().visible)
            assertEquals("Explicitly returning to Whistle rechecks eligibility", 3, probes.get())
        } finally {
            settingsJob.cancelAndJoin()
            reports.close()
        }
    }
}
