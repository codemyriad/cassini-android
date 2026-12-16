package io.codemyriad.zirmeto.whistle

import android.content.Context
import android.os.Build
import android.os.Bundle
import androidx.annotation.RequiresApi
import io.codemyriad.zirmeto.core.checkpoint.RecognitionState
import io.codemyriad.zirmeto.core.checkpoint.WhistleCachedSegment
import io.codemyriad.zirmeto.engine.job.Recognizer
import io.codemyriad.zirmeto.engine.job.RecognizerFactory
import io.codemyriad.zirmeto.engine.whistle.WhistleRecognizer
import io.codemyriad.zirmeto.engine.whistle.WhistleReplay
import io.codemyriad.zirmeto.engine.whistle.WhistleResult
import io.codemyriad.zirmeto.engine.whistle.WhistleSegmentStore
import io.codemyriad.zirmeto.engine.whistle.WhistleTransport

/** The job seam over the isolated worker; the durable job supplies its exact pinned source-prefix replay. */
@RequiresApi(Build.VERSION_CODES.Q)
class WhistleRecognizers(
    private val context: Context,
    private val replay: WhistleReplay,
    private val segmentStore: WhistleSegmentStore? = null,
    private val onWorkerFinished: (Bundle) -> Unit = {},
    private val onWorkerSegment: (Bundle) -> Unit = {},
) : RecognizerFactory {
    override fun open(restored: RecognitionState?, callbacks: Recognizer.Callbacks): Recognizer =
        WhistleRecognizer(
            restored,
            callbacks,
            replay,
            { segment ->
                val worker = WhistleWorker(context, RATE) {
                    onWorkerSegment(it)
                    segment(
                        WhistleResult(
                            start = it.getLong("start"),
                            end = it.getLong("end"),
                            json = requireNotNull(it.getByteArray("json")),
                            pcmSha256 = it.getString("pcmSha256").orEmpty(),
                        ),
                    )
                }
                object : WhistleTransport {
                    override fun seedCache(entries: List<WhistleCachedSegment>) = worker.seedCache(entries)
                    override fun accept(samples: FloatArray, count: Int) = worker.accept(samples, count)
                    override fun finish() {
                        onWorkerFinished(worker.finish())
                    }
                    override fun close() = worker.close()
                }
            },
            segmentStore = segmentStore,
        )

    companion object {
        private const val RATE = 16000
    }
}
