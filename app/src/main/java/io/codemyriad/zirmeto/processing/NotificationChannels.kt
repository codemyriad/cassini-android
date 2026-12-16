package io.codemyriad.zirmeto.processing

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import io.codemyriad.zirmeto.R
import io.codemyriad.zirmeto.inAppLanguage

/**
 * The notification channels (architecture 5.10): [RECORDING], [PROCESSING] and [RECORDER] (the recorder sync) are
 * LOW, [RESULTS] is DEFAULT and silent. [RESULTS] carries the transcription results and the recording alerts, and
 * its name says both. Created at every process start, which also renames them after a language change. The names
 * come from [inAppLanguage], so they follow the app language on every API level.
 */
object NotificationChannels {
    const val RECORDING = "zirmeto.recording"
    const val PROCESSING = "zirmeto.processing"
    const val RESULTS = "zirmeto.results"
    const val RECORDER = "zirmeto.recorder"

    fun create(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val names = context.inAppLanguage()
        val results = NotificationChannel(
            RESULTS,
            names.getString(R.string.notif_channel_results),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            setSound(null, null)
            enableVibration(false)
        }
        manager.createNotificationChannels(
            listOf(
                NotificationChannel(
                    RECORDING,
                    names.getString(R.string.recording_channel),
                    NotificationManager.IMPORTANCE_LOW,
                ),
                NotificationChannel(
                    PROCESSING,
                    names.getString(R.string.notif_channel_processing),
                    NotificationManager.IMPORTANCE_LOW,
                ),
                results,
                NotificationChannel(
                    RECORDER,
                    names.getString(R.string.recorder_channel),
                    NotificationManager.IMPORTANCE_LOW,
                ),
            ),
        )
    }
}
