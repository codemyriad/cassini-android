package io.codemyriad.cassini.core.format

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.math.abs

/**
 * One marked moment (cassini-ux D116, D-1289): a timestamp on the meeting timeline that travels with the `.opus`
 * file in `x["codemyriad.io"].meeting.moments`. [id] is a UUID string (blank only when read from legacy data without
 * an id; writers always assign a UUID). [label] is optional and never a placeholder default. [extraJson] preserves
 * unknown JSON properties (`additionalProperties: true`) verbatim across round trips.
 */
data class MarkedMoment(
    val id: String,
    val atMs: Long,
    val label: String? = null,
    val extraJson: String? = null,
) {
    init {
        require(atMs >= 0L) { "atMs must be non-negative: $atMs" }
    }
}

/** Result of attempting to add a marked moment with the D116 1 s dedupe rule. */
data class MarkResult(
    val added: Boolean,
    val moments: List<MarkedMoment>,
)

/**
 * Portable marked moments (cassini-ux D116, D-1289; supersedes D53.1 for marked moments).
 *
 * Rules:
 * - Sorted ascending by `atMs` (ties preserve existing order).
 * - 1 s dedupe rule on write: skip adding if `|existing.atMs - atMs| < 1000` ms (`1000` ms is accepted).
 * - Writers always emit a non-empty UUID `id` and omit `label` when none was given (never placeholder defaults).
 * - Readers accept missing `id` (assigned on next write) and treat legacy iOS placeholders as no label.
 * - Writers always write under `x["codemyriad.io"].meeting.moments` and never `passthrough`; readers also accept
 *   pre-D116 `x["codemyriad.io"].passthrough.moments` when `meeting.moments` is absent and migrate it on next write.
 * - Meetings without `moments` preserve absence (never normalized to `[]`).
 * - Legacy `x["gocassini.com"].notes` (D32) stays untouched.
 */
object MarkedMoments {
    const val KEY = "moments"
    const val DEDUPE_WINDOW_MS = 1_000L

    private const val X_DOMAIN = "codemyriad.io"
    private const val X_SCHEMA = 1L
    private const val LEGACY_PLACEHOLDER = "Marked moment"
    private val LEGACY_MOMENT_AT = Regex("^Moment at \\d+:\\d{2}(?::\\d{2})?$")
    private val KNOWN_KEYS = setOf("id", "atMs", "label")
    private val PREFIX_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd'--'HH.mm'-'").withZone(ZoneOffset.UTC)
    private val UUID_PATTERN = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

    /** Strips blank/whitespace-only labels and legacy iOS placeholder strings; preserves user labels. */
    fun normalizeLabel(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        if (trimmed == LEGACY_PLACEHOLDER || LEGACY_MOMENT_AT.matches(trimmed)) return null
        return trimmed
    }

    /** Inserts a moment at [atMs] unless an existing moment is within [DEDUPE_WINDOW_MS] (strictly `< 1000` ms). */
    fun mark(
        existing: List<MarkedMoment>,
        atMs: Long,
        id: String = UUID.randomUUID().toString(),
        label: String? = null,
        extraJson: String? = null,
    ): MarkResult {
        val clampedAtMs = atMs.coerceAtLeast(0L)
        val sorted = existing.sortedBy { it.atMs }
        if (sorted.any { abs(it.atMs - clampedAtMs) < DEDUPE_WINDOW_MS }) {
            return MarkResult(added = false, moments = sorted)
        }
        val created = MarkedMoment(
            id = id.ifBlank { UUID.randomUUID().toString() },
            atMs = clampedAtMs,
            label = normalizeLabel(label),
            extraJson = extraJson,
        )
        return MarkResult(added = true, moments = (sorted + created).sortedBy { it.atMs })
    }

    /** Removes the moment with [id]; unknown ids are a no-op. */
    fun remove(existing: List<MarkedMoment>, id: String): List<MarkedMoment> =
        existing.filterNot { it.id == id }

    /** Reads marked moments from [manifest]'s `x["codemyriad.io"]` (schema 1), accepting `passthrough.moments`. */
    fun of(manifest: JSONObject?): List<MarkedMoment> {
        val ux = uxObject(manifest) ?: return emptyList()
        val array = ux.optJSONObject("meeting")?.optJSONArray(KEY)
            ?: ux.optJSONObject("passthrough")?.optJSONArray(KEY)
            ?: return emptyList()
        return parseArray(array)
    }

    /** Parses a JSON array of moment objects into ascending-sorted [MarkedMoment]s. */
    fun parseArray(array: JSONArray): List<MarkedMoment> {
        val parsed = ArrayList<MarkedMoment>(array.length())
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val atMs = item.optionalInteger("atMs") ?: continue
            val id = (item.opt("id") as? String)?.trim().orEmpty()
            val label = normalizeLabel(item.opt("label") as? String)
            val extra = extractExtra(item)
            parsed += MarkedMoment(id = id, atMs = atMs, label = label, extraJson = extra)
        }
        return parsed.sortedBy { it.atMs }
    }

    /**
     * Writes [moments] into [manifest]'s `x["codemyriad.io"].meeting.moments` in place.
     *
     * - When `x["codemyriad.io"]` exists at schema > 1, it is left untouched.
     * - Migrates and removes any legacy `passthrough.moments` (dropping `passthrough` if empty).
     * - Preserves absence when [moments] is empty (never writes `[]` and never creates `x["codemyriad.io"]`).
     * - When [moments] is non-empty and `x["codemyriad.io"]` is absent, constructs a valid schema-1 object
     *   conforming to `x-schema.json` so moments travel with `.opus` files across all Cassini apps.
     */
    fun apply(
        manifest: JSONObject,
        moments: List<MarkedMoment>,
        newId: () -> String = { UUID.randomUUID().toString() },
    ) {
        val x = manifest.optJSONObject("x")
        val existingUx = x?.optJSONObject(X_DOMAIN)
        if (existingUx != null) {
            if ((existingUx.opt("schema") as? Number)?.toLong() != X_SCHEMA) return
            existingUx.optJSONObject("passthrough")?.let { passthrough ->
                passthrough.remove(KEY)
                if (passthrough.length() == 0) existingUx.remove("passthrough")
            }
            val meeting = existingUx.optJSONObject("meeting") ?: JSONObject().also { existingUx.put("meeting", it) }
            if (moments.isEmpty()) {
                meeting.remove(KEY)
            } else {
                meeting.put(KEY, toJsonArray(moments, newId))
            }
            return
        }
        if (moments.isEmpty()) return
        val container = x ?: JSONObject().also { manifest.put("x", it) }
        val ux = buildSchemaOneUx(manifest, toJsonArray(moments, newId))
        container.put(X_DOMAIN, ux)
    }

    /** Serializes [moments] to a sorted JSONArray, assigning UUIDs for blank ids and omitting null/placeholder labels. */
    fun toJsonArray(
        moments: List<MarkedMoment>,
        newId: () -> String = { UUID.randomUUID().toString() },
    ): JSONArray {
        val array = JSONArray()
        moments.sortedBy { it.atMs }.forEach { moment ->
            val obj = moment.extraJson?.let { raw ->
                try {
                    JSONObject(raw)
                } catch (_: Exception) {
                    JSONObject()
                }
            } ?: JSONObject()
            val id = moment.id.trim().ifEmpty { newId() }
            obj.put("id", id)
            obj.put("atMs", moment.atMs)
            val label = normalizeLabel(moment.label)
            if (label != null) obj.put("label", label) else obj.remove("label")
            array.put(obj)
        }
        return array
    }

    private fun uxObject(manifest: JSONObject?): JSONObject? =
        manifest?.optJSONObject("x")?.optJSONObject(X_DOMAIN)
            ?.takeIf { (it.opt("schema") as? Number)?.toLong() == X_SCHEMA }

    private fun extractExtra(item: JSONObject): String? {
        var extra: JSONObject? = null
        val keys = item.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key !in KNOWN_KEYS) {
                val target = extra ?: JSONObject().also { extra = it }
                target.put(key, item.get(key))
            }
        }
        return extra?.toString()
    }

    /** Builds a minimal `x-schema.json` schema-1 `x["codemyriad.io"]` object from [manifest] carrying [moments]. */
    private fun buildSchemaOneUx(manifest: JSONObject, moments: JSONArray): JSONObject {
        val meeting = manifest.optJSONObject("meeting")
        val rawId = meeting?.optString("id").orEmpty().removePrefix("mtg_")
        val sessionId = if (UUID_PATTERN.matches(rawId)) rawId else UUID.randomUUID().toString()
        val title = meeting?.optString("title")?.trim()?.ifEmpty { null } ?: "Recording"
        val namePrefix = deriveNamePrefix(meeting)
        val speakers = projectSpeakers(manifest.optJSONArray("speakers"))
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
            .put(KEY, moments)
        return JSONObject()
            .put("schema", 1)
            .put("sessionId", sessionId)
            .put("origin", "Recording")
            .put("namePrefix", namePrefix)
            .put("revision", 1)
            .put("meeting", uxMeeting)
    }

    private fun deriveNamePrefix(meeting: JSONObject?): String {
        val local = meeting?.optString("recordedAtLocal").orEmpty()
        if (local.length >= 16 && local[4] == '-' && local[7] == '-' && local[10] == 'T' && local[13] == ':') {
            val date = local.substring(0, 10)
            val hh = local.substring(11, 13)
            val mm = local.substring(14, 16)
            val candidate = "$date--$hh.$mm-"
            if (candidate.matches(Regex("^[0-9]{4}-[0-9]{2}-[0-9]{2}--[0-9]{2}\\.[0-9]{2}-$"))) {
                return candidate
            }
        }
        val utc = meeting?.optString("recordedAtUtc")?.ifEmpty { null }
            ?: meeting?.optString("createdAtUtc")?.ifEmpty { null }
        val instant = utc?.let {
            try {
                Instant.parse(it)
            } catch (_: Exception) {
                null
            }
        } ?: Instant.EPOCH
        return PREFIX_FORMAT.format(instant)
    }

    private fun projectSpeakers(manifestSpeakers: JSONArray?): JSONArray {
        val out = JSONArray()
        if (manifestSpeakers == null) return out
        for (i in 0 until manifestSpeakers.length()) {
            val sp = manifestSpeakers.optJSONObject(i) ?: continue
            val id = sp.optString("id").ifEmpty { continue }
            val provenance = sp.optString("provenance").takeIf {
                it in setOf("user", "recognised", "unnamed", "source")
            } ?: "user"
            val label = sp.optString("label").ifEmpty { id }
            val colourIndex = sp.optionalInteger("colourIndex") ?: i.toLong()
            val entry = JSONObject()
                .put("id", id)
                .put("name", if (provenance == "unnamed") JSONObject.NULL else label)
                .put("provenance", provenance)
                .put("colourIndex", colourIndex)
            if (sp.opt(SpeakerBackground.KEY) == true) entry.put(SpeakerBackground.KEY, true)
            out.put(entry)
        }
        return out
    }
}

/** The marked moments of this document ([MarkedMoments]). */
val CassiniDocument.markedMoments: List<MarkedMoment> get() = MarkedMoments.of(manifest)
