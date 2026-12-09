package io.codemyriad.cassini.core.format

import io.codemyriad.cassini.core.asr.CohereFinalProfile
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Persists `recordingDetails.writingDown.recognitionProfile` inside the portable document's
 * `x["codemyriad.io"].meeting` object (D-1352, GNOME `capture_facts.py` / `docs/cohere-final.md`).
 *
 * - Never migrates existing transcripts in place.
 * - Leaves `x["codemyriad.io"]` untouched when [profile] is null or when an existing object has `schema != 1`.
 * - Preserves all existing fields in `meeting`, `recordingDetails`, and `writingDown`.
 */
object RecordingDetails {
    private const val X_DOMAIN = MeetingTime.UX_NAMESPACE
    private const val X_SCHEMA = 1L
    private const val KEY_RECORDING_DETAILS = "recordingDetails"
    private const val KEY_WRITING_DOWN = "writingDown"
    private const val KEY_RECOGNITION_PROFILE = "recognitionProfile"

    private val UUID_PATTERN =
        Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
    private val LOCAL_PREFIX_PATTERN = Regex("(\\d{4}-\\d{2}-\\d{2})T(\\d{2}):(\\d{2}).*")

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

    /** Writes [profile] into `x["codemyriad.io"].meeting.recordingDetails.writingDown.recognitionProfile` in place. */
    fun applyRecognitionProfile(manifest: JSONObject, profile: CohereFinalProfile?) {
        if (profile == null) return
        val x = manifest.optJSONObject("x")
        val existingUx = x?.optJSONObject(X_DOMAIN)
        when {
            existingUx != null && (existingUx.opt("schema") as? Number)?.toLong() == X_SCHEMA -> {
                val meeting = existingUx.optJSONObject("meeting") ?: JSONObject().also { existingUx.put("meeting", it) }
                val details = meeting.optJSONObject(KEY_RECORDING_DETAILS)
                    ?: JSONObject().also { meeting.put(KEY_RECORDING_DETAILS, it) }
                val writingDown = details.optJSONObject(KEY_WRITING_DOWN)
                    ?: JSONObject().also { details.put(KEY_WRITING_DOWN, it) }
                writingDown.put(KEY_RECOGNITION_PROFILE, profile.id)
            }
            existingUx == null -> {
                val container = x ?: JSONObject().also { manifest.put("x", it) }
                container.put(X_DOMAIN, buildSchemaOneUx(manifest, profile.id))
            }
        }
    }

    private fun buildSchemaOneUx(manifest: JSONObject, profileId: String): JSONObject {
        val meeting = manifest.optJSONObject("meeting")
        val rawId = meeting?.optString("id").orEmpty().removePrefix("mtg_")
        val sessionId = if (UUID_PATTERN.matches(rawId)) rawId else UUID.randomUUID().toString()
        val title = meeting?.optString("title")?.trim()?.ifEmpty { null } ?: "Recording"
        val namePrefix = deriveNamePrefix(meeting)
        val speakers = projectSpeakers(manifest.optJSONArray("speakers"))
        val writingDown = JSONObject().put(KEY_RECOGNITION_PROFILE, profileId)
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

    private fun projectSpeakers(manifestSpeakers: JSONArray?): JSONObject {
        val out = JSONObject()
        if (manifestSpeakers == null) return out
        for (i in 0 until manifestSpeakers.length()) {
            val s = manifestSpeakers.optJSONObject(i)
            val id = s?.optString("id").orEmpty()
            if (id.isNotEmpty()) {
                val label = s?.optString("label").orEmpty().ifEmpty { id }
                out.put(id, JSONObject().put("label", label))
            }
        }
        return out
    }
}
