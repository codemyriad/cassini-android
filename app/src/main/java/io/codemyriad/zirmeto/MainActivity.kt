package io.codemyriad.zirmeto

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.compose.ReportDrawnAfter
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.res.stringResource
import androidx.core.content.IntentCompat
import io.codemyriad.zirmeto.core.models.SpeechModel
import io.codemyriad.zirmeto.nav.DeepLink
import io.codemyriad.zirmeto.nav.DeepLinks
import io.codemyriad.zirmeto.nav.ImportGrantService
import io.codemyriad.zirmeto.nav.ZirmetoApp
import io.codemyriad.zirmeto.processing.ProcessingNotifications
import io.codemyriad.zirmeto.ui.theme.ZirmetoTheme
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import io.codemyriad.zirmeto.ui.R as UiR

/**
 * The app's only activity (docs/architecture.md section 6). It is an AppCompatActivity only for
 * `AppCompatDelegate.setApplicationLocales`; the UI is Compose. Deep links (notifications and ACTION_VIEW) arrive in
 * [onCreate] without saved state and in [onNewIntent] (the activity is `singleTop`); a handled intent is marked, so a
 * recreated activity does not open it again.
 */
class MainActivity : AppCompatActivity() {
    private val links = Channel<DeepLink>(Channel.BUFFERED)

    /** One flow for the activity's life: a new one would restart the collector in [ZirmetoApp]. */
    private val linkFlow = links.receiveAsFlow()

    private val ownAuthorities: Set<String> by lazy(LazyThreadSafetyMode.NONE) {
        DeepLinks.ownAuthorities(packageName) + manifestAuthorities()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val graph = (application as ZirmetoApplication).graph
        if (savedInstanceState == null) deliver(intent)
        setContent {
            ReportDrawnAfter { graph.ready.join() }
            ZirmetoTheme {
                ZirmetoApp(graph, linkFlow)
                StyleNotice(graph)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        deliver(intent)
    }

    private fun deliver(intent: Intent) {
        // Recents starts the task again with its first intent: an import or a notification must not run twice.
        val fromHistory = intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        if (fromHistory || intent.getBooleanExtra(DeepLinks.EXTRA_HANDLED, false)) return
        val link = DeepLinks.parse(
            action = intent.action,
            data = intent.dataString,
            open = intent.getStringExtra(ProcessingNotifications.EXTRA_OPEN),
            noteId = intent.getStringExtra(ProcessingNotifications.EXTRA_NOTE_ID),
            resume = intent.getBooleanExtra(ProcessingNotifications.EXTRA_RESUME, false),
            stream = if (intent.action == Intent.ACTION_SEND) sharedStream(intent) else null,
            ownPackage = packageName,
            ownAuthorities = ownAuthorities,
            type = intent.type,
        ) ?: return
        intent.putExtra(DeepLinks.EXTRA_HANDLED, true)
        // A file from another app: its read grant ends with this activity, so a service holds it for the import.
        if (link is DeepLink.Import) ImportGrantService.start(this, link.uri, link.mimeType) else links.trySend(link)
    }

    /** The audio file of an ACTION_SEND from another app's share sheet. */
    private fun sharedStream(intent: Intent): String? =
        IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.toString()

    /** Every provider authority declared in this variant's merged manifest, excluding the external-import test stub. */
    private fun manifestAuthorities(): Set<String> {
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val flags = PackageManager.PackageInfoFlags.of(PackageManager.GET_PROVIDERS.toLong())
            packageManager.getPackageInfo(packageName, flags)
        } else {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, PackageManager.GET_PROVIDERS)
        }
        return info.providers.orEmpty()
            .asSequence()
            .flatMap { it.authority.orEmpty().splitToSequence(';') }
            .filter { it.isNotEmpty() && !it.startsWith("testfiles.") }
            .toSet()
    }
}

@Composable
@Suppress("FunctionNaming")
private fun StyleNotice(graph: AppGraph) {
    val pending by graph.settings.styleNotice.collectAsState(false)
    if (!pending) return
    val speech by graph.speech.state.collectAsState(null)
    if (speech?.selected != SpeechModel.COHERE_NANO) return
    val scope = rememberCoroutineScope()
    val dismiss: () -> Unit = { scope.launch { graph.settings.dismissStyleNotice() } }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(UiR.string.ui_transcript_style)) },
        text = { Text(stringResource(UiR.string.ui_transcript_style_upgrade)) },
        confirmButton = {
            TextButton(onClick = dismiss) { Text(stringResource(UiR.string.ui_action_close)) }
        },
    )
}
