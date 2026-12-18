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
    private const val KEY_RECORDING_DETAILS = "recordingDetails"
    private const val KEY_WRITING_DOWN = "writingDown"
    private const val KEY_RECOGNITION_PROFILE = "recognitionProfile"
    private const val KEY_SPEAKER_SEPARATION = "speakerSeparation"
    private const val MAX_SPEAKERS = 1000

    private val UUID_PATTERN =
        Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
    private val LOCAL_PREFIX_PATTERN = Regex("(\\d{4}-\\d{2}-\\d{2})T(\\d{2}):(\\d{2}).*")

    fun style(manifest: JSONObject?, id: String, defaultId: String?) =
        PortableStyles.styles(manifest, defaultId)[id]

    /** Reads `x["codemyriad.io"].meeting.recordingDetails.writingDown.recognitionProfile`, or null if absent. */
    fun recognitionProfile(manifest: JSONObject?): String? {
        val ux = manifest?.optJSONObject("x")?.optJSONObject(X_DOMAIN)
            ?.takeIf { it.isLibrarySchemaOne() }
            ?: return null
        val raw = ux.optJSONObject("meeting")
            ?.optJSONObject(KEY_RECORDING_DETAILS)
            ?.optJSONObject(KEY_WRITING_DOWN)
            ?.opt(KEY_RECOGNITION_PROFILE)
        return (raw as? String)?.trim()?.ifEmpty { null }
    }

    /** Writes schema-compliant [facts] into `x["codemyriad.io"].meeting.recordingDetails.writingDown` in place. */
    fun applyWritingDown(manifest: JSONObject, facts: WritingDownFacts?, completedEmpty: Boolean = false) {
        if (facts == null) return
        val x = manifest.optJSONObject("x")
        if (x == null && manifest.has("x")) return
        val existingUx = x?.optJSONObject(X_DOMAIN)
        when {
            existingUx != null && existingUx.isLibrarySchemaOne() -> {
                val meeting = existingUx.child("meeting")
                val details = meeting.child(KEY_RECORDING_DETAILS)
                details.put(KEY_WRITING_DOWN, JSONObject().also { writeFacts(it, facts) })
                if (completedEmpty) markCompleted(meeting)
            }
            x?.has(X_DOMAIN) != true -> {
                val container = x ?: JSONObject().also { manifest.put("x", it) }
                container.put(X_DOMAIN, buildSchemaOneUx(manifest, facts))
            }
        }
    }

    /** A freshly sealed empty result supersedes a placeholder, including a previous failed attempt. */
    private fun markCompleted(meeting: JSONObject) {
        val transcript = meeting.writableChild("transcript") ?: return
        transcript.put("status", "done")
        if (!transcript.has("reference")) transcript.put("reference", JSONObject.NULL)
        meeting.put("error", JSONObject.NULL)
        meeting.put("etaMinutes", JSONObject.NULL)
    }

    /** Clears stale Cohere `writingDown` when re-transcribing with a non-Cohere engine; preserves all other `x` data. */
    fun clearCohereWritingDown(manifest: JSONObject) {
        val meeting = manifest.optJSONObject("x")?.optJSONObject(X_DOMAIN)
            ?.takeIf { it.isLibrarySchemaOne() }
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

private val JSONObject.library get() = optJSONObject("x")?.optJSONObject(MeetingTime.UX_NAMESPACE)
    ?.takeIf { it.isLibrarySchemaOne() }

private val JSONObject.hasUnfinishedLibraryRecord: Boolean get() =
    optJSONObject("x")?.has(MeetingTime.UX_NAMESPACE) == true &&
        library?.optJSONObject("meeting")?.optJSONObject("transcript")?.opt("status") != "done"

/** Moving the default of an unfinished document would turn a saved silent alternate into the placeholder. */
val ZirmetoDocument.hasUnfinishedDefault: Boolean get() =
    allTranscriptsEmpty && manifest?.hasUnfinishedLibraryRecord == true

/** D127 style metadata across native Library and shared portable files. */
internal object PortableStyles {
    private const val KEY_RECORDING_DETAILS = "recordingDetails"
    private const val KEY_WRITING_DOWN = "writingDown"

    private const val SHARED = "gocassini.com"
    private const val STYLES = "transcriptStyles"
    private const val BINDINGS = "transcriptStylePayloads"
    private const val STYLE = "transcriptStyle"
    private const val ID = "transcriptId"
    private val digest = Regex("[0-9a-f]{64}")

    private val JSONObject.writing get() = optJSONObject(KEY_RECORDING_DETAILS)?.optJSONObject(KEY_WRITING_DOWN)

    private fun payloads(manifest: JSONObject?): Map<String, String> = buildMap {
        val entries = manifest?.optJSONArray("transcripts") ?: return@buildMap
        for (index in 0 until entries.length()) {
            val entry = entries.getJSONObject(index)
            val hash = entry.optJSONObject("payloadRef")?.opt("sha256") as? String
            if (hash != null && digest.matches(hash)) put(entry.getString("id"), hash)
        }
    }

    // Key presence, including a malformed value, prevents an older shared style from resurfacing.
    private val JSONObject.hasNativeWriting get() =
        optJSONObject("meeting")?.optJSONObject(KEY_RECORDING_DETAILS)?.has(KEY_WRITING_DOWN) == true

    /** An unfinished Library record proves no completion. A rewrite can still carry bound alternates. */
    fun styles(document: ZirmetoDocument, carryAlternates: Boolean = false): Map<String, TranscriptStyle> {
        val manifest = document.manifest
        val empty = document.allTranscriptsEmpty
        val unfinished = empty && manifest?.hasUnfinishedLibraryRecord == true
        if (unfinished && !carryAlternates) return emptyMap()
        val defaultId = document.defaultId
        val known = styles(manifest, defaultId, requireBinding = empty)
        // The unfinished default can have the same digest as a saved no-speech version.
        return if (unfinished) known.filterKeys { it != defaultId } else known
    }

    private fun source(manifest: JSONObject?): Pair<JSONObject?, JSONObject?> {
        val library = manifest?.library
        val shared = manifest?.optJSONObject("x")?.optJSONObject(SHARED)
        return if (library?.hasNativeWriting != true && shared?.has(BINDINGS) == true) {
            shared to shared.writing
        } else {
            library to library?.optJSONObject("meeting")?.writing
        }
    }

    /** Resolve against the original bodies before switching defaults or re-encoding words. */
    fun styles(
        manifest: JSONObject?,
        defaultId: String?,
        requireBinding: Boolean = false,
    ): Map<String, TranscriptStyle> {
        val (domain, writing) = source(manifest)
        val legacy = !requireBinding && domain?.has(BINDINGS) == false && writing?.has(ID) != true
        val bindings = domain?.optJSONObject(BINDINGS)
        val map = domain?.optJSONObject(STYLES)
        return buildMap {
            for ((id, hash) in payloads(manifest)) {
                if (!legacy && bindings?.opt(id) != hash) continue
                val raw = when {
                    id != defaultId -> map?.opt(id)
                    legacy || writing?.opt(ID) == id -> writing?.opt(STYLE)
                    else -> null
                }
                TranscriptStyle.parse(raw as? String)?.let { put(id, it) }
            }
        }
    }

    /** A staged D12 export clears only the default claims. Leave alternates, opaque schemas and the source alone. */
    fun placeholderCopy(document: ZirmetoDocument): JSONObject? {
        val id = document.defaultId
        if (id == null || !document.allTranscriptsEmpty || document.transcriptStyle(id) != null) return null
        val copy = JSONObject(document.manifest.toString())
        val library = copy.library
        val shared = copy.optJSONObject("x")?.optJSONObject(SHARED)
        val domains = listOf(library to library?.optJSONObject("meeting")?.writing, shared to shared?.writing)
        var changed = false
        for ((domain, writing) in domains) {
            if (domain == null) continue
            for (key in listOf(STYLE, ID)) if (writing?.remove(key) != null) changed = true
            for (key in listOf(STYLES, BINDINGS)) {
                val map = domain.optJSONObject(key) ?: continue
                if (map.remove(id) != null) changed = true
                if (map.length() == 0) domain.remove(key)
            }
        }
        return copy.takeIf { changed }
    }

    /** Private exports omit the entire extension container, including both style domains. */
    fun stripPrivateData(manifest: JSONObject) {
        manifest.remove("x")
    }

    /** A replacement must provide its own style, even when reusing an existing id. */
    fun mirror(
        manifest: JSONObject,
        previous: ZirmetoDocument?,
        newDefault: String,
        replacements: Map<String, TranscriptStyle?> = emptyMap(),
    ) {
        val hashes = payloads(manifest)
        val original = payloads(previous?.manifest)
        val old = previous?.let { styles(it, carryAlternates = true) }.orEmpty()
            .filter { (id, _) -> hashes[id] == original[id] }
        val known = (old + replacements)
            .filter { (id, value) -> id in hashes && value != null }
        val library = manifest.library
        val native = library?.optJSONObject("meeting")?.writing
        val x = manifest.optJSONObject("x")
        val shared = x?.optJSONObject(SHARED)
        if (library != null && library.hasNativeWriting) {
            shared?.writeStyles(shared.writing, emptyMap(), hashes, newDefault)
            shared?.pruneEmptyWriting()
            library.writeStyles(native, known, hashes, newDefault)
        } else {
            // A present private value of a different type is opaque. Never replace it with an object.
            if (shared == null && (x?.has(SHARED) ?: manifest.has("x"))) {
                library?.pruneLegacyStyles(old.filterKeys { it != newDefault && it !in replacements })
                return
            }
            library?.remove(STYLES)
            library?.remove(BINDINGS)
            if (shared == null && known.isEmpty()) return
            val domain = shared ?: manifest.child("x").child(SHARED)
            val writing = if (newDefault in known) {
                domain.writableChild(KEY_RECORDING_DETAILS)?.writableChild(KEY_WRITING_DOWN)
            } else {
                domain.writing
            }
            domain.writeStyles(writing, known, hashes, newDefault)
            domain.pruneEmptyWriting()
        }
    }

    // An opaque shared namespace cannot accept new facts. Prune stale fallback claims in place.
    private fun JSONObject.pruneLegacyStyles(survivors: Map<String, TranscriptStyle>) {
        for (key in listOf(STYLES, BINDINGS)) {
            val map = optJSONObject(key) ?: continue
            map.keys().asSequence().filterNot(survivors::containsKey).toList().forEach(map::remove)
            if (map.length() == 0) remove(key)
        }
    }

    private fun JSONObject.writeStyles(
        writing: JSONObject?,
        known: Map<String, TranscriptStyle?>,
        hashes: Map<String, String>,
        defaultId: String,
    ) {
        val writable = if (writing == null) known - defaultId else known
        val selected = writable[defaultId]
        writing?.put(STYLE, selected?.wire)
        writing?.put(ID, defaultId.takeIf { selected != null })
        val versions = writable.takeIf { hashes.size > 1 && it.isNotEmpty() }
        put(STYLES, versions?.let { JSONObject(it.mapValues { entry -> entry.value?.wire }) })
        put(BINDINGS, if (writable.isEmpty()) null else JSONObject(hashes.filterKeys { it in writable }))
    }

    private fun JSONObject.pruneEmptyWriting() {
        val details = optJSONObject(KEY_RECORDING_DETAILS) ?: return
        if (details.optJSONObject(KEY_WRITING_DOWN)?.length() == 0) details.remove(KEY_WRITING_DOWN)
        if (details.length() == 0) remove(KEY_RECORDING_DETAILS)
    }
}

private fun JSONObject.child(key: String) = optJSONObject(key) ?: JSONObject().also { put(key, it) }

private fun JSONObject.writableChild(key: String) = if (has(key)) optJSONObject(key) else child(key)
