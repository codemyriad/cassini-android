package io.codemyriad.cassini.engine.job

import io.codemyriad.cassini.core.Failure
import io.codemyriad.cassini.core.ProcessingPaused
import io.codemyriad.cassini.core.UserFacingException
import io.codemyriad.cassini.core.audio.PcmSource
import io.codemyriad.cassini.core.speakers.Match
import io.codemyriad.cassini.core.speakers.PrintWindow
import io.codemyriad.cassini.core.speakers.VoiceMatcher
import io.codemyriad.cassini.core.speakers.Voiceprints
import kotlinx.coroutines.CancellationException

enum class RecordingInference { OFF, ASR, DIARIZATION, NAMING }

/** Session-local, provisional automatic labels. Finalization matches the current enrolments again. */
class RecordingVoiceMatcher(
    private val voices: JobVoices,
    private val extractor: PrintExtractor,
    private val canName: () -> Boolean = { true },
) {
    private val attempted = mutableMapOf<String, Double>()
    private val embeddings = mutableMapOf<String, FloatArray>()
    private var disabled = false

    @Suppress("TooGenericExceptionCaught") // A failed optional CAM++ pass must leave Sortformer and ASR running.
    fun labels(audio: PcmSource, windows: Map<String, List<PrintWindow>>, active: () -> Unit): Map<String, String> {
        if (disabled || windows.isEmpty()) return emptyMap()
        return try {
            match(audio, windows, active)
        } catch (_: NamingShed) {
            emptyMap()
        } catch (error: Exception) {
            disableOrRethrow(error)
        } catch (_: OutOfMemoryError) {
            disabled = true
            emptyMap()
        }
    }

    private fun disableOrRethrow(error: Exception): Map<String, String> {
        val cancelled = error is UserFacingException && error.failure == Failure.CANCELLED
        if (error is CancellationException || error is ProcessingPaused || cancelled) throw error
        disabled = true
        return emptyMap()
    }

    private fun match(audio: PcmSource, windows: Map<String, List<PrintWindow>>, active: () -> Unit): Map<String, String> {
        val model = JobProvenance.PRINT_MODEL
        if (voices.peopleBlocking().none { it.model == model }) return emptyMap()
        val seconds = windows.mapValues { (_, spans) ->
            spans.sumOf { it.endSample - it.startSample }.toDouble() / audio.sampleRate
        }
        val pending = windows.filterKeys { id ->
            val minimum = attempted[id]?.plus(RETRY_SECONDS) ?: Voiceprints.MIN_SECONDS_PER_SPEAKER
            seconds.getValue(id) >= minimum
        }
        if (pending.isNotEmpty()) {
            val prints = extractor.computeLive(audio, pending) {
                active()
                if (!canName()) throw NamingShed()
            }
            for (id in pending.keys) attempted[id] = seconds.getValue(id)
            prints.forEach { (id, print) -> embeddings[id] = print.first }
        }
        val saved = voices.peopleBlocking()
        val names = saved.associate { it.id to it.name }
        return VoiceMatcher.match(embeddings, saved, model, Voiceprints.THRESHOLDS.getValue(model))
            .filterValues { it.state == Match.State.AUTO }.mapValues { names.getValue(it.value.voiceId) }
    }

    private class NamingShed : RuntimeException()

    private companion object {
        const val RETRY_SECONDS = 10.0
    }
}
