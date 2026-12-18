package io.codemyriad.zirmeto.core.format

import io.codemyriad.zirmeto.core.asr.CohereFinalProfile
import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.core.models.TranscriptStyle
import io.codemyriad.zirmeto.core.speakers.DefaultLabels
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Schema-compliant transcription attempt facts written into `x["codemyriad.io"].meeting.recordingDetails.writingDown`
 * (`meeting.schema.json`, D-1352).
 */
data class WritingDownFacts(
    val wallDurationMs: Long,
    val resumed: Boolean,
    val recognitionProfile: CohereFinalProfile,
    val diarizationRan: Boolean,
    val speakersFound: Int,
    val diarizationFailed: Boolean = false,
    val transcriptStyle: TranscriptStyle? = null,
)

/**
 * Persists `recordingDetails.writingDown` (including `recognitionProfile`) inside the portable document's
 * `x["codemyriad.io"].meeting` object (D-1352, GNOME `capture_facts.py` / `x-schema.json` / `meeting.schema.json`).
 *
 * - Never migrates existing transcripts in place.
 * - Leaves `x["codemyriad.io"]` untouched when [facts] is null or when an existing object has `schema != 1`.
 * - Preserves all existing fields in `meeting`, `recordingDetails`, and `writingDown`.
 */
object RecordingDetails {
    private const val X_DOMAIN = MeetingTime.UX_NAMESPACE
    private const val X_SCHEMA = 1L
    private const val KEY_RECORDING_DETAILS = "recordingDetails"
    private const val KEY_WRITING_DOWN = "writingDown"
    private const val KEY_RECOGNITION_PROFILE = "recognitionProfile"
    private const val KEY_SPEAKER_SEPARATION = "speakerSeparation"
    private const val MAX_SPEAKERS = 1000

    private val UUID_PATTERN =
        Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
    private val LOCAL_PREFIX_PATTERN = Regex("(\\d{4}-\\d{2}-\\d{2})T(\\d{2}):(\\d{2}).*")

    private fun ux(manifest: JSONObject?) = manifest?.optJSONObject("x")?.optJSONObject(X_DOMAIN)
        ?.takeIf { (it.opt("schema") as? Number)?.toLong() == X_SCHEMA }

    /** The meeting alone is authoritative for the file default, even when a stale map says otherwise. */
    fun style(manifest: JSONObject?, id: String, defaultId: String?): TranscriptStyle? {
        val domain = ux(manifest)
        val raw = if (id == defaultId) {
            domain?.optJSONObject("meeting")?.optJSONObject(KEY_RECORDING_DETAILS)
                ?.optJSONObject(KEY_WRITING_DOWN)?.opt("transcriptStyle")
        } else {
            domain?.optJSONObject("transcriptStyles")?.opt(id)
        }
        return TranscriptStyle.parse(raw as? String)
    }

    /** Called on a private manifest copy. Read every old value before replacing the default mirror. */
    fun mirror(manifest: JSONObject, previous: ZirmetoDocument?, newDefault: String, selected: TranscriptStyle?) {
        val domain = ux(manifest) ?: return
        val oldDefault = previous?.defaultId
        val descriptors = manifest.getJSONArray("transcripts")
        val styles = JSONObject()
        if (descriptors.length() > 1) {
            for (index in 0 until descriptors.length()) {
                val id = descriptors.getJSONObject(index).getString("id")
                val value = if (id == newDefault) selected else style(previous?.manifest, id, oldDefault)
                if (value != null) styles.put(id, value.wire)
            }
        }
        domain.put("transcriptStyles", styles.takeIf { it.length() > 0 })
        val meeting = domain.optJSONObject("meeting") ?: return
        if (selected == null) {
            meeting.optJSONObject(KEY_RECORDING_DETAILS)?.optJSONObject(KEY_WRITING_DOWN)?.remove("transcriptStyle")
        } else {
            meeting.child(KEY_RECORDING_DETAILS).child(KEY_WRITING_DOWN).put("transcriptStyle", selected.wire)
        }
    }


    /** Reads `x["codemyriad.io"].meeting.recordingDetails.writingDown.recognitionProfile`, or null if absent. */
    fun recognitionProfile(manifest: JSONObject?): String? {
        val ux = manifest?.optJSONObject("x")?.optJSONObject(X_DOMAIN)
            ?.takeIf { (it.opt("schema") as? Number)?.toLong() == X_SCHEMA }
            ?: return null
        val raw = ux.optJSONObject("meeting")
            ?.optJSONObject(KEY_RECORDING_DETAILS)
            ?.optJSONObject(KEY_WRITING_DOWN)
            ?.opt(KEY_RECOGNITION_PROFILE)
        return (raw as? String)?.trim()?.ifEmpty { null }
    }

    /** Writes schema-compliant [facts] into `x["codemyriad.io"].meeting.recordingDetails.writingDown` in place. */
    fun applyWritingDown(manifest: JSONObject, facts: WritingDownFacts?) {
        if (facts == null) return
        val x = manifest.optJSONObject("x")
        val existingUx = x?.optJSONObject(X_DOMAIN)
        when {
            existingUx != null && (existingUx.opt("schema") as? Number)?.toLong() == X_SCHEMA -> {
                val meeting = existingUx.optJSONObject("meeting") ?: JSONObject().also { existingUx.put("meeting", it) }
                val details = meeting.optJSONObject(KEY_RECORDING_DETAILS)
                    ?: JSONObject().also { meeting.put(KEY_RECORDING_DETAILS, it) }
                details.put(KEY_WRITING_DOWN, JSONObject().also { writeFacts(it, facts) })
            }
            existingUx == null -> {
                val container = x ?: JSONObject().also { manifest.put("x", it) }
                container.put(X_DOMAIN, buildSchemaOneUx(manifest, facts))
            }
        }
    }

    /** Clears stale Cohere `writingDown` when re-transcribing with a non-Cohere engine; preserves all other `x` data. */
    fun clearCohereWritingDown(manifest: JSONObject) {
        val meeting = manifest.optJSONObject("x")?.optJSONObject(X_DOMAIN)
            ?.takeIf { (it.opt("schema") as? Number)?.toLong() == X_SCHEMA }
            ?.optJSONObject("meeting")
        val details = meeting?.optJSONObject(KEY_RECORDING_DETAILS)
        val writingDown = details?.optJSONObject(KEY_WRITING_DOWN)
        if (writingDown?.has(KEY_RECOGNITION_PROFILE) == true) {
            details.remove(KEY_WRITING_DOWN)
            if (details.length() == 0) meeting.remove(KEY_RECORDING_DETAILS)
        }
    }

    private fun writeFacts(writingDown: JSONObject, facts: WritingDownFacts) {
        writingDown.put("wallDurationMs", maxOf(0L, facts.wallDurationMs))
        writingDown.put("resumed", facts.resumed)
        writingDown.put("transcriptStyle", facts.transcriptStyle?.wire)
        writingDown.put(KEY_RECOGNITION_PROFILE, facts.recognitionProfile.id)
        val separation = JSONObject()
        when {
            facts.diarizationRan -> {
                separation.put("status", "completed")
                separation.put("modelId", ModelCatalog.DIARIZATION.id)
                separation.put("modelRevision", ModelCatalog.diarizationModel.sha256)
                separation.put("speakersFound", facts.speakersFound.coerceIn(0, MAX_SPEAKERS))
                separation.put("reused", false)
            }
            facts.diarizationFailed -> {
                separation.put("status", "failed")
                separation.put("reason", "processingFailed")
            }
            else -> {
                separation.put("status", "skipped")
                separation.put("reason", "modelsNotInstalled")
            }
        }
        writingDown.put(KEY_SPEAKER_SEPARATION, separation)
    }

    private fun buildSchemaOneUx(manifest: JSONObject, facts: WritingDownFacts): JSONObject {
        val meeting = manifest.optJSONObject("meeting")
        val rawId = meeting?.optString("id").orEmpty().removePrefix("mtg_")
        val sessionId = if (UUID_PATTERN.matches(rawId)) rawId else UUID.randomUUID().toString()
        val title = meeting?.optString("title")?.trim()?.ifEmpty { null } ?: "Recording"
        val namePrefix = deriveNamePrefix(meeting)
        val speakers = projectSpeakers(manifest.optJSONArray("speakers"))
        val writingDown = JSONObject().also { writeFacts(it, facts) }
        val recordingDetails = JSONObject().put(KEY_WRITING_DOWN, writingDown)
        val uxMeeting = JSONObject()
            .put("version", 1)
            .put("title", title)
            .put("titleSource", "user")
            .put("speakers", speakers)
            .put("transcript", JSONObject().put("status", "done").put("reference", JSONObject.NULL))
            .put("etaMinutes", JSONObject.NULL)
            .put("error", JSONObject.NULL)
            .put("quoteOverride", JSONObject.NULL)
            .put("received", JSONObject.NULL)
            .put(KEY_RECORDING_DETAILS, recordingDetails)
        return JSONObject()
            .put("schema", 1)
            .put("sessionId", sessionId)
            .put("origin", "Recording")
            .put("namePrefix", namePrefix)
            .put("revision", 1)
            .put("meeting", uxMeeting)
    }

    private fun deriveNamePrefix(meeting: JSONObject?): String {
        val localMatch = LOCAL_PREFIX_PATTERN.matchEntire(meeting?.optString("recordedAtLocal").orEmpty())
        val utc = meeting?.optString("recordedAtUtc").orEmpty()
            .ifEmpty { meeting?.optString("createdAtUtc").orEmpty() }
        val match = localMatch ?: LOCAL_PREFIX_PATTERN.matchEntire(utc)
        return if (match != null) {
            val (date, hh, mm) = match.destructured
            "$date--$hh.$mm-"
        } else {
            "2000-01-01--00.00-"
        }
    }

    /** Projects manifest `speakers[]` into a schema-1 `meeting.speakers` array (`meeting.schema.json`). */
    private fun projectSpeakers(manifestSpeakers: JSONArray?): JSONArray {
        val out = JSONArray()
        if (manifestSpeakers == null) return out
        for (i in 0 until manifestSpeakers.length()) {
            val s = manifestSpeakers.optJSONObject(i)
            val id = s?.optString("id").orEmpty()
            if (id.isNotEmpty()) {
                val label = s?.optString("label").orEmpty().ifEmpty { id }
                val explicitProv = s?.optString("provenance").orEmpty()
                val unnamed = explicitProv == "unnamed" ||
                    (explicitProv.isEmpty() && DefaultLabels.isDefault(id, label))
                val provenance = when {
                    unnamed -> "unnamed"
                    explicitProv in VALID_PROVENANCES -> explicitProv
                    else -> "user"
                }
                val colourIndex = s?.optionalInteger("colourIndex") ?: i.toLong()
                out.put(
                    JSONObject()
                        .put("id", id)
                        .put("name", if (unnamed) JSONObject.NULL else label)
                        .put("provenance", provenance)
                        .put("colourIndex", colourIndex)
                        .put("label", label),
                )
            }
        }
        return out
    }

    private val VALID_PROVENANCES = setOf("user", "recognised", "unnamed", "source")
}

private fun JSONObject.child(key: String) = optJSONObject(key) ?: JSONObject().also { put(key, it) }
