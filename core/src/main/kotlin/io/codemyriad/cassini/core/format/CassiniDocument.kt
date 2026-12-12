package io.codemyriad.cassini.core.format

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.time.Instant
import java.util.Locale
import java.util.UUID

/**
 * [CassiniDocument.state] as a type. [code] is the string the reader reports. [UNREADABLE] is reported only by
 * [CassiniDocument.readChecked]: an I/O error, which [CassiniDocument.read] reports as plain audio.
 */
enum class DocumentState(val code: String) {
    PLAIN_AUDIO("plain-audio"),
    UNKNOWN_FORMAT("unknown-cassini-format"),
    INVALID_METADATA("invalid-cassini-metadata"),
    UNVERIFIED("unverified"),
    STALE_AUDIO("stale-audio"),
    OK("ok"),
    UNREADABLE("unreadable"),
    ;

    companion object {
        fun of(code: String): DocumentState = entries.first { it.code == code }
    }
}

/** The portable document is authoritative; Transcript is only a selected viewer projection. */
data class CassiniDocument(
    val state: String, val manifest: JSONObject? = null,
    val variants: List<Variant> = emptyList(), val comments: List<String> = emptyList(),
    val warnings: List<String> = emptyList(),
) {
    val documentState: DocumentState get() = DocumentState.of(state)
    data class Variant(val id: String, val descriptor: JSONObject, val body: String?, val transcript: Transcript?, val error: String? = null)
    val defaultId get() = variants.firstOrNull { it.descriptor.optBoolean("default") }?.id ?: variants.firstOrNull()?.id

    /** The reference Player's `when` requires a readable supported manifest before considering DATE. */
    val meetingTime: MeetingTime? get() = when (documentState) {
        DocumentState.OK, DocumentState.UNVERIFIED, DocumentState.STALE_AUDIO ->
            if (manifest != null) MeetingTime.resolve(manifest, comments) else null
        else -> null
    }
    val title get() = manifest?.optJSONObject("meeting")?.optString("title").orEmpty()
    fun selected(id: String?) = variants.firstOrNull { it.id == (id ?: defaultId) }
    fun speakerLabel(id: String): String? {
        val speakers = manifest?.optJSONArray("speakers") ?: return null
        for (i in 0 until speakers.length()) speakers.getJSONObject(i).let { if (it.optString("id") == id) return it.optString("label") }
        return null
    }

    /** An explicit unnamed provenance overrides any display label in an imported file. */
    fun speakerProvenance(id: String): String? {
        val speakers = manifest?.optJSONArray("speakers") ?: return null
        return (0 until speakers.length()).map { speakers.getJSONObject(it) }
            .firstOrNull { it.optString("id") == id }?.optString("provenance")?.ifEmpty { null }
    }

    private val originalColourIndices: Map<String, Int> by lazy {
        variants.firstOrNull { it.transcript != null }?.transcript?.words?.speakersByFirstSpeech()
            ?.withIndex()?.associate { it.value to it.index }.orEmpty()
    }

    /** Old files use the first readable variant, never the currently selected variant's order. */
    fun speakerColourIndex(id: String): Long? {
        val speakers = manifest?.optJSONArray("speakers") ?: return null
        return (0 until speakers.length()).firstOrNull { speakers.getJSONObject(it).optString("id") == id }?.let { i ->
            val original = (originalColourIndices[id] ?: i).toLong()
            speakers.getJSONObject(i).optionalInteger("colourIndex") ?: original
        }
    }

    companion object {
        const val FORMAT = "org.cassini.portable-meeting/1"
        private const val MANIFEST_PREFIX = "CASSINI_PAYLOAD_"
        private val integrityKeys = setOf("matchPolicy", "opusAudioSha256", "sampleRate", "channels", "sampleCount", "durationMs")
        private val refKeys = setOf("prefix", "mime", "encoding", "chunkCount", "sha256", "rawBytes", "gzipBytes")
        private val idPattern = Regex("[a-z0-9][a-z0-9-]{0,31}")
        private val fields = linkedMapOf("mime" to "MIME", "encoding" to "ENCODING", "chunkCount" to "CHUNK_COUNT",
            "sha256" to "SHA256", "rawBytes" to "RAW_BYTES", "gzipBytes" to "GZIP_BYTES")
        fun read(bytes: ByteArray) = read { ByteArrayInputStream(bytes) }
        /** Streams [file]; without [verify] only the headers are read and the audio stays unverified. */
        fun read(file: File, verify: Boolean = true) = read(verify) { file.inputStream().buffered() }

        /**
         * [read], except that a file that cannot be opened or read is [DocumentState.UNREADABLE], with the error in
         * [warnings], instead of plain audio. A read error later in the audio leaves the document unverified, as in
         * [read].
         */
        fun readChecked(file: File, verify: Boolean = true): CassiniDocument {
            try {
                file.inputStream().use { it.read(ByteArray(OggOpus.HEAD_BYTES)) }
            } catch (error: java.io.IOException) {
                val message = error.message ?: error.javaClass.name
                return CassiniDocument(DocumentState.UNREADABLE.code, warnings = listOf(message))
            }
            return read(file, verify)
        }

        /** Validates the envelope and manifest without decoding transcript bodies or reading audio packets. */
        fun readMetadata(file: File): CassiniDocument = read(verify = false, metadataOnly = true) {
            file.inputStream().buffered()
        }

        private fun read(verify: Boolean = true, metadataOnly: Boolean = false, open: () -> InputStream): CassiniDocument {
            // Audio corruption must not conceal an otherwise intact manifest/transcript.
            val (head, tagPacket) = try { open().use(OggOpus::headers) } catch (_: Exception) { return CassiniDocument("plain-audio") }
            val comments = try { readComments(tagPacket) } catch (_: Exception) { return CassiniDocument("invalid-cassini-metadata") }
            val tags = linkedMapOf<String, String>()
            val duplicates = mutableListOf<String>()
            comments.forEach { comment ->
                val equals = comment.indexOf('=')
                if (equals > 0) {
                    val name = comment.substring(0, equals).uppercase(Locale.ROOT)
                    if (tags.put(name, comment.substring(equals + 1)) != null &&
                        (name == "CASSINI_FORMAT" || name.startsWith(MANIFEST_PREFIX) || name.startsWith("CASSINI_TX_"))) duplicates += name
                }
            }
            val format = tags["CASSINI_FORMAT"] ?: return CassiniDocument("plain-audio", comments = comments)
            if (duplicates.isNotEmpty()) return CassiniDocument("invalid-cassini-metadata", comments = comments, warnings = duplicates)
            if (format != FORMAT) return CassiniDocument("unknown-cassini-format", comments = comments)
            val warnings = mutableListOf<String>()
            val manifest: JSONObject
            try {
                require(tags["CASSINI_PROFILE"] == "ogg-opus" && tags["CASSINI_PAYLOAD_MIME"] == CassiniPayload.MIME)
                require(tags["CASSINI_PAYLOAD_SCHEMA"] == "https://format.gocassini.com/schema/cassini-portable-meeting-manifest-v1.schema.json")
                manifest = CassiniPayload.json(payload(tags, manifestRef(tags)))
                validateManifest(manifest)
            } catch (error: Exception) {
                return CassiniDocument("invalid-cassini-metadata", comments = comments, warnings = listOf(error.message.orEmpty()))
            }
            val descriptors = manifest.getJSONArray("transcripts")
            val variants = (0 until descriptors.length()).map { i ->
                val descriptor = descriptors.getJSONObject(i)
                val id = descriptor.getString("id")
                val ref = descriptor.getJSONObject("payloadRef")
                val prefix = ref.getString("prefix").uppercase(Locale.ROOT)
                fields.forEach { (field, suffix) ->
                    if (tags[prefix + suffix] != ref.get(field).toString()) warnings += "tag-manifest-disagreement: $prefix$suffix"
                }
                if (metadataOnly) return@map Variant(id, descriptor, null, null)
                try {
                    require(ref.keys().asSequence().toSet() == refKeys && descriptor.getString("format") == "cassini.words.v1")
                    require(ref.getString("mime") == CassiniPayload.WORD_MIME)
                    val body = payload(tags, ref)
                    Variant(id, descriptor, body, Transcript.fromJson(body))
                } catch (error: Exception) { Variant(id, descriptor, null, null, error.message ?: "Unavailable transcript") }
            }
            val default = variants.firstOrNull { it.descriptor.optBoolean("default") }?.id ?: variants.first().id
            if (tags["CASSINI_TRANSCRIPT_IDS"] != variants.map { it.id }.sorted().joinToString(",")) warnings += "tag-manifest-disagreement: CASSINI_TRANSCRIPT_IDS"
            if (tags["CASSINI_TRANSCRIPT_DEFAULT"] != default) warnings += "tag-manifest-disagreement: CASSINI_TRANSCRIPT_DEFAULT"
            val integrity = manifest.getJSONObject("integrity")
            val audio = manifest.getJSONObject("audio")
            val mirrors = mapOf("SAMPLE_RATE" to "sampleRate", "CHANNELS" to "channels", "SAMPLE_COUNT" to "sampleCount", "DURATION_MS" to "durationMs",
                "MATCH_POLICY" to "matchPolicy", "OPUS_SHA256" to "opusAudioSha256")
            mirrors.forEach { (suffix, field) ->
                if (tags["CASSINI_AUDIO_$suffix"] != integrity.opt(field)?.toString()) warnings += "tag-manifest-disagreement: CASSINI_AUDIO_$suffix"
            }
            var state = "unverified"
            if (verify && integrity.keys().asSequence().toSet() == integrityKeys && integrity.optString("matchPolicy") == "exact-opus-audio-v1" && warnings.isEmpty()) {
                try {
                    val stream = open().use(OggOpus::scan)
                    require(stream.head.contentEquals(head))
                    val digest = stream.digest()
                    val shapeMatches = number(audio, "sampleRate") == 48000L && number(audio, "channels") == stream.channels.toLong() &&
                        number(audio, "sampleCount") == stream.sampleCount && number(audio, "durationMs") == stream.durationMs &&
                        number(manifest.getJSONObject("meeting"), "durationMs") == stream.durationMs &&
                        listOf("sampleRate", "channels", "sampleCount", "durationMs").all { number(integrity, it) == number(audio, it) }
                    state = if (digest == integrity.getString("opusAudioSha256") && shapeMatches) "ok" else "stale-audio"
                } catch (_: Exception) { warnings += "audio-verification-unavailable" }
            }
            return CassiniDocument(state, manifest, variants, comments, warnings)
        }
        private fun validateManifest(m: JSONObject) {
            require(m.getString("kind") == "cassini-portable-meeting" && number(m, "version") == 1L && m.getString("profile") == "ogg-opus")
            val meeting = m.getJSONObject("meeting")
            nonempty(meeting, "id"); nonempty(meeting, "title"); number(meeting, "durationMs")
            require(meeting.getString("createdAtUtc").endsWith('Z')); Instant.parse(meeting.getString("createdAtUtc"))
            val audio = m.getJSONObject("audio")
            require(audio.getString("container") == "ogg" && audio.getString("codec") == "opus" && number(audio, "sampleRate") == 48000L)
            require(number(audio, "channels") in 1..2); number(audio, "sampleCount"); number(audio, "durationMs")
            val integrity = m.getJSONObject("integrity")
            nonempty(integrity, "matchPolicy"); require(integrity.getString("opusAudioSha256").matches(Regex("[0-9a-f]{64}")))
            for (key in listOf("sampleRate", "channels", "sampleCount", "durationMs")) number(integrity, key)
            val speakers = m.getJSONArray("speakers"); val speakerIds = mutableSetOf<String>()
            for (i in 0 until speakers.length()) { val s = speakers.getJSONObject(i); nonempty(s, "id"); nonempty(s, "label"); require(speakerIds.add(s.getString("id"))) }
            val entries = m.getJSONArray("transcripts"); require(entries.length() in 1..128)
            val ids = mutableSetOf<String>(); val prefixes = mutableSetOf<String>()
            for (i in 0 until entries.length()) {
                val tx = entries.getJSONObject(i); val id = tx.getString("id")
                require(idPattern.matches(id) && ids.add(id)); nonempty(tx, "format")
                if (tx.has("default")) require(tx.get("default") is Boolean)
                val ref = tx.getJSONObject("payloadRef"); val prefix = ref.getString("prefix").uppercase(Locale.ROOT)
                require(prefix.matches(Regex("CASSINI_TX_[A-Z0-9_]+_PAYLOAD_")) && prefixes.add(prefix))
                nonempty(ref, "mime"); nonempty(ref, "encoding"); nonempty(ref, "sha256")
                require(number(ref, "chunkCount") in 1..4096); number(ref, "rawBytes"); number(ref, "gzipBytes")
            }
        }
        private fun nonempty(o: JSONObject, key: String) { require(o.get(key) is String && o.getString(key).isNotEmpty()) }
        fun number(o: JSONObject, key: String): Long {
            val value = o.get(key); require(value is Number)
            val n = value.toDouble(); require(n.isFinite() && n >= 0 && n <= 9007199254740991.0 && n % 1 == 0.0)
            return value.toLong()
        }
        private fun decimal(value: String?): Long {
            require(value != null && value.matches(Regex("0|[1-9][0-9]*")))
            return value.toLong().also { require(it in 0..9007199254740991L) }
        }
        private fun manifestRef(tags: Map<String, String>): JSONObject = JSONObject().put("prefix", MANIFEST_PREFIX).also { ref ->
            fields.forEach { (key, suffix) ->
                val tag = tags[MANIFEST_PREFIX + suffix] ?: error("Missing manifest descriptor")
                ref.put(key, if (key in listOf("chunkCount", "rawBytes", "gzipBytes")) decimal(tag) else tag)
            }
        }
        private fun payload(tags: Map<String, String>, ref: JSONObject): String {
            require(ref.getString("encoding") == CassiniPayload.ENCODING)
            val prefix = ref.getString("prefix").uppercase(Locale.ROOT)
            val count = number(ref, "chunkCount"); require(count in 1..4096)
            val chunks = (0 until count.toInt()).map { tags[prefix + it.toString().padStart(3, '0')] ?: error("Missing chunk $prefix$it") }
            return CassiniPayload.decode(chunks, number(ref, "rawBytes"), number(ref, "gzipBytes"), ref.getString("sha256"))
        }
        fun readComments(packet: ByteArray): List<String> {
            require(packet.size <= OggOpus.MAX_HEADER_BYTES)
            var pos = 8
            fun bytes(): ByteArray {
                require(pos + 4 <= packet.size)
                val size = OggOpus.u32(packet, pos); pos += 4
                require(size >= 0 && size <= packet.size - pos)
                return packet.copyOfRange(pos, pos + size).also { pos += size }
            }
            bytes() // Vendor is descriptive, never authoritative.
            require(pos + 4 <= packet.size)
            val count = OggOpus.u32(packet, pos); pos += 4; require(count in 0..20000)
            return List(count) { CassiniPayload.utf8(bytes()) }
        }
        fun tagsPacket(comments: List<String>): ByteArray {
            val out = ByteArrayOutputStream(); out.write("OpusTags".toByteArray())
            fun length(n: Int) { val b = ByteArray(4); OggOpus.put32(b, 0, n); out.write(b) }
            val vendor = "cassini-android/0.3".toByteArray(); length(vendor.size); out.write(vendor); length(comments.size)
            comments.forEach { val bytes = it.toByteArray(Charsets.UTF_8); length(bytes.size); out.write(bytes) }
            return out.toByteArray()
        }

        /** Adds a variant while retaining existing descriptors, bodies, extensions and unrelated tags. */
        @Suppress("LongParameterList") // Existing sealing boundary plus explicit D95 recording/packaging instants.
        fun create(
            audioBytes: ByteArray,
            transcript: Transcript,
            title: String,
            processing: JSONObject,
            existing: CassiniDocument? = null,
            speakerLabels: Map<String, String> = emptyMap(),
            recordedAtUtc: Instant? = null,
            createdAtUtc: Instant = Instant.now(),
            colourIndices: Map<String, Long> = emptyMap(),
            moments: List<MarkedMoment>? = null,
            writingDown: WritingDownFacts? = null,
            clearCohereWritingDown: Boolean = false,
        ): ByteArray {
            val (comments, digest) = seal(
                OggOpus.scan(ByteArrayInputStream(audioBytes)),
                transcript,
                title,
                processing,
                existing,
                speakerLabels,
                recordedAtUtc = recordedAtUtc,
                createdAtUtc = createdAtUtc,
                colourIndices = colourIndices,
                moments = moments,
                writingDown = writingDown,
                clearCohereWritingDown = clearCohereWritingDown,
            )
            val out = ByteArrayOutputStream()
            require(OggOpus.rewrite(ByteArrayInputStream(audioBytes), tagsPacket(comments), out).digest() == digest)
            return out.toByteArray().also { verify(read(it), transcript) }
        }

        /**
         * Streams [audio] into [target] behind the new tags and verifies the written file from disk. [extensions] is
         * the `x` of a document that can not take a new variant (stale audio): a fresh manifest carries it verbatim
         * (coordination D53.2, "never drop"); with [existing] its own `x` stays and [extensions] is not used.
         */
        @Suppress("LongParameterList") // Streaming counterpart of the byte-array sealing boundary.
        fun create(
            audio: File,
            transcript: Transcript,
            title: String,
            processing: JSONObject,
            existing: CassiniDocument?,
            speakerLabels: Map<String, String>,
            target: File,
            extensions: JSONObject? = null,
            recordedAtUtc: Instant? = null,
            createdAtUtc: Instant = Instant.now(),
            colourIndices: Map<String, Long> = emptyMap(),
            moments: List<MarkedMoment>? = null,
            writingDown: WritingDownFacts? = null,
            clearCohereWritingDown: Boolean = false,
        ): CassiniDocument {
            val stream = OggOpus.scan(audio)
            val (comments, digest) = seal(
                stream,
                transcript,
                title,
                processing,
                existing,
                speakerLabels,
                extensions,
                recordedAtUtc,
                createdAtUtc,
                colourIndices,
                moments,
                writingDown,
                clearCohereWritingDown,
            )
            writeWithTags(audio, comments, digest, target)
            return read(target).also { verify(it, transcript) }
        }

        /** Fill a trusted own capture start on export, retaining identity, audio and variant bodies. */
        fun withRecordedAtUtc(source: File, existing: CassiniDocument, start: Instant, target: File): CassiniDocument {
            require(existing.documentState == DocumentState.OK && existing.manifest != null)
            require(existing.meetingTime?.source != MeetingTime.UTC)
            val manifest = JSONObject(existing.manifest.toString())
            manifest.getJSONObject("meeting").put("recordedAtUtc", start.toString())
            return copyTimeMetadata(source, existing, manifest, target, start.toString())
        }

        /**
         * D112 (L-87): writes the meeting start a person set ([startedAt], RFC 3339 with their offset, [StartedAt]) into
         * the file, so it travels with the `.opus` and every Cassini app reads it (MAPPING.md): manifest
         * `meeting.startedAt` (A4), `meeting.recordedAtUtc` (the same instant, which the pinned reader takes first),
         * `meeting.recordedAtLocal` (its wall-clock part), the DATE tag and the `CASSINI_RECORDED_AT_*` mirrors. A
         * Library v2 `x["codemyriad.io"].meeting` already in the file gets `startedAt` and `startedAtSource: "user"`;
         * Android, which keeps no Library v2 session, never creates that object. `createdAtUtc`, the meeting id, the
         * title, the audio and every transcript body stay as they are.
         */
        fun withStartedAt(source: File, existing: CassiniDocument, startedAt: String, target: File): CassiniDocument {
            require(existing.documentState == DocumentState.OK && existing.manifest != null)
            val start = requireNotNull(StartedAt.parse(startedAt)) { "Invalid start" }
            val value = StartedAt.format(start)
            val utc = start.toInstant().toString()
            val local = StartedAt.localPart(start)
            val manifest = JSONObject(existing.manifest.toString())
            manifest.getJSONObject("meeting").put(MeetingTime.STARTED, value).put("recordedAtUtc", utc)
                .put("recordedAtLocal", local)
            manifest.optJSONObject("x")?.optJSONObject(MeetingTime.UX_NAMESPACE)?.optJSONObject("meeting")
                ?.put(MeetingTime.STARTED, value)?.put("startedAtSource", "user")
            val timeTags = setOf("DATE", "CASSINI_RECORDED_AT_UTC", "CASSINI_RECORDED_AT_LOCAL", "CASSINI_STARTED_AT")
            val kept = existing.comments.filterNot {
                isManifestComment(it) || it.substringBefore('=').uppercase(Locale.ROOT) in timeTags
            }
            val tags = kept + listOf("DATE=$value", "CASSINI_RECORDED_AT_UTC=$utc", "CASSINI_RECORDED_AT_LOCAL=$local")
            val comments = tags + CassiniPayload.encode(MANIFEST_PREFIX, CassiniPayload.MIME, manifest.toString()).second
            var written = false
            try {
                val digest = manifest.getJSONObject("integrity").getString("opusAudioSha256")
                writeWithTags(source, comments, digest, target)
                val sealed = read(target)
                require(sealed.state == existing.state && same(sealed.manifest, manifest)) { "Dated manifest differs" }
                require(sealed.variants.map { it.id to it.body } == existing.variants.map { it.id to it.body })
                require(sealed.meetingTime == MeetingTime(MeetingTime.STARTED, value)) { "Start does not read back" }
                written = true
                return sealed
            } finally {
                if (!written) target.delete()
            }
        }

        /**
         * D116 (D-1289): writes [moments] into `x["codemyriad.io"].meeting.moments` (migrating any pre-D116
         * `passthrough.moments` and leaving `x["gocassini.com"].notes`, transcript bodies, variants, tags and audio
         * untouched). Absence is preserved when [moments] is empty.
         */
        fun withMoments(
            source: File,
            existing: CassiniDocument,
            moments: List<MarkedMoment>,
            target: File,
            newId: () -> String = { UUID.randomUUID().toString() },
        ): CassiniDocument {
            require(existing.documentState == DocumentState.OK && existing.manifest != null)
            val manifest = JSONObject(existing.manifest.toString())
            MarkedMoments.apply(manifest, moments, newId)
            val digest = manifest.getJSONObject("integrity").getString("opusAudioSha256")
            val kept = existing.comments.filterNot(::isManifestComment)
            val comments = kept + CassiniPayload.encode(MANIFEST_PREFIX, CassiniPayload.MIME, manifest.toString()).second
            var written = false
            try {
                writeWithTags(source, comments, digest, target)
                val sealed = read(target)
                require(sealed.state == "ok" && same(sealed.manifest, manifest)) { "Moments manifest differs" }
                require(sealed.variants.map { it.id to it.body } == existing.variants.map { it.id to it.body })
                written = true
                return sealed
            } finally {
                if (!written) target.delete()
            }
        }

        private fun copyTimeMetadata(
            source: File,
            existing: CassiniDocument,
            manifest: JSONObject,
            target: File,
            utc: String?,
        ): CassiniDocument {
            val date = utc ?: manifest.getJSONObject("meeting").getString("createdAtUtc")
            val comments = existing.comments.filterNot {
                val name = it.substringBefore('=').uppercase(Locale.ROOT)
                isManifestComment(it) || name in setOf("DATE", "CASSINI_RECORDED_AT_UTC", "CASSINI_RECORDED_AT_LOCAL")
            } + listOfNotNull("DATE=$date", utc?.let { "CASSINI_RECORDED_AT_UTC=$it" },
                (manifest.getJSONObject("meeting").opt("recordedAtLocal") as? String)?.takeIf { it.isNotEmpty() }
                    ?.let { "CASSINI_RECORDED_AT_LOCAL=$it" }) +
                CassiniPayload.encode(MANIFEST_PREFIX, CassiniPayload.MIME, manifest.toString()).second
            try {
                // Check packet preservation against the actual audio, retaining the manifest's original trust claim.
                writeWithTags(source, comments, OggOpus.scan(source).digest(), target)
                val written = read(target)
                require(written.state == existing.state && same(written.manifest, manifest))
                require(written.variants.map { it.id to it.body } == existing.variants.map { it.id to it.body })
                return written
            } catch (error: Throwable) {
                target.delete()
                throw error
            }
        }

        /** Assign once, before any label or transcript-order edit; never overwrite a stored slot. */
        private fun fixSpeakerSlots(speakers: JSONArray, originalSlots: Map<String, Int>) {
            for (i in 0 until speakers.length()) {
                val speaker = speakers.getJSONObject(i)
                if (speaker.optionalInteger("colourIndex") == null) {
                    val index = originalSlots[speaker.getString("id")] ?: i
                    speaker.put("colourIndex", index)
                }
            }
        }

        /** Copies [source]'s audio packet for packet behind [comments]; the audio must still hash to [digest]. */
        private fun writeWithTags(source: File, comments: List<String>, digest: String, target: File) =
            require(OggOpus.rewrite(source, tagsPacket(comments), target).digest() == digest)

        /**
         * Renames speakers, fixing any legacy missing colour slots before the edit and clearing an explicit
         * unnamed marker on the renamed speaker. [background] sets or clears background voices ([SpeakerBackground],
         * D112). Bodies, variants and unrelated metadata/tags are retained.
         */
        fun relabel(
            source: File,
            existing: CassiniDocument,
            labels: Map<String, String>,
            target: File,
            background: Map<String, Boolean> = emptyMap(),
        ): CassiniDocument {
            require(existing.state == "ok" && existing.manifest != null)
            val manifest = JSONObject(existing.manifest.toString())
            val speakers = manifest.getJSONArray("speakers")
            fixSpeakerSlots(speakers, existing.originalColourIndices)
            val byId = (0 until speakers.length()).associate { speakers.getJSONObject(it).let { s -> s.getString("id") to s } }
            labels.forEach { (id, label) ->
                require(label.isNotBlank()) { "Blank label" }
                val speaker = byId[id] ?: throw IllegalArgumentException("Unknown speaker $id")
                speaker.put("label", label.trim())
                if (speaker.optString("provenance") == "unnamed") speaker.remove("provenance")
            }
            background.keys.forEach { id -> require(id in byId) { "Unknown speaker $id" } }
            SpeakerBackground.apply(manifest, background)
            val digest = manifest.getJSONObject("integrity").getString("opusAudioSha256")
            val comments = existing.comments.filterNot { isManifestTag(it.substringBefore('=').uppercase(Locale.ROOT)) } +
                CassiniPayload.encode(MANIFEST_PREFIX, CassiniPayload.MIME, manifest.toString()).second
            try {
                writeWithTags(source, comments, digest, target)
                val sealed = read(target)
                require(sealed.state == "ok" && same(sealed.manifest, manifest)) { "Relabelled document does not read back" }
                require(sealed.variants.map { it.id to it.body } == existing.variants.map { it.id to it.body })
                return sealed
            } catch (error: Throwable) { target.delete(); throw error }
        }

        /**
         * Makes [variantId] the default transcript, so every reader opens the file on it (the spec selects the first
         * descriptor with `default: true`): its descriptor gets `default: true`, a descriptor that had `default: true`
         * gets `false`, and `CASSINI_TRANSCRIPT_DEFAULT` names it, where it stands. Bodies, variants and their order,
         * `x`, unknown members, other tags and the audio stay as they are; the manifest tags are re-encoded. The
         * written file must read back identical apart from those flags, with [variantId] as its default.
         */
        fun setDefault(source: File, existing: CassiniDocument, variantId: String, target: File): CassiniDocument {
            require(existing.state == "ok" && existing.manifest != null)
            require(existing.variants.any { it.id == variantId && it.transcript != null }) {
                "Unknown or unreadable variant"
            }
            val manifest = JSONObject(existing.manifest.toString())
            val descriptors = manifest.getJSONArray("transcripts")
            for (i in 0 until descriptors.length()) {
                val descriptor = descriptors.getJSONObject(i)
                when {
                    descriptor.getString("id") == variantId -> descriptor.put("default", true)
                    descriptor.optBoolean("default") -> descriptor.put("default", false)
                }
            }
            val digest = manifest.getJSONObject("integrity").getString("opusAudioSha256")
            val tag = "CASSINI_TRANSCRIPT_DEFAULT"
            fun isDefaultTag(comment: String) = comment.substringBefore('=').uppercase(Locale.ROOT) == tag
            val kept = existing.comments.filterNot(::isManifestComment)
            val tagged = if (kept.any(::isDefaultTag)) {
                kept.map { if (isDefaultTag(it)) "$tag=$variantId" else it }
            } else {
                kept + "$tag=$variantId"
            }
            val manifestTags = CassiniPayload.encode(MANIFEST_PREFIX, CassiniPayload.MIME, manifest.toString()).second
            val comments = tagged + manifestTags
            var written = false
            try {
                writeWithTags(source, comments, digest, target)
                val sealed = read(target)
                require(sealed.state == "ok" && same(sealed.manifest, manifest)) {
                    "The new default does not read back"
                }
                require(sealed.variants.map { it.id to it.body } == existing.variants.map { it.id to it.body })
                require(sealed.defaultId == variantId && sealed.warnings.isEmpty()) {
                    "The default tag and flag disagree"
                }
                written = true
                return sealed
            } finally {
                if (!written) target.delete()
            }
        }

        /**
         * Renames the meeting only: sets `meeting.title` and the `TITLE` tag to the trimmed [title]. The first
         * `TITLE` tag is replaced where it stands (a plain Ogg Opus import may carry one that differs from the
         * manifest), further ones are dropped, and one is added when there is none. Bodies, variants, unknown members,
         * other tags and the audio stay as they are, and the manifest tags are re-encoded. The written file must read
         * back identical apart from the title.
         */
        fun retitle(source: File, existing: CassiniDocument, title: String, target: File): CassiniDocument {
            require(existing.state == "ok" && existing.manifest != null)
            val clean = title.trim()
            require(clean.isNotEmpty()) { "Blank title" }
            val manifest = JSONObject(existing.manifest.toString())
            manifest.getJSONObject("meeting").put("title", clean)
            val digest = manifest.getJSONObject("integrity").getString("opusAudioSha256")
            val titled = withTitle(existing.comments.filterNot(::isManifestComment), clean)
            val manifestTags = CassiniPayload.encode(MANIFEST_PREFIX, CassiniPayload.MIME, manifest.toString()).second
            val comments = titled + manifestTags
            var written = false
            try {
                writeWithTags(source, comments, digest, target)
                val sealed = read(target)
                require(sealed.state == "ok" && same(sealed.manifest, manifest)) { "Retitled manifest differs" }
                require(sealed.variants.map { it.id to it.body } == existing.variants.map { it.id to it.body })
                require(sealed.comments.filterNot(::isManifestComment) == titled) { "Retitled tags do not read back" }
                written = true
                return sealed
            } finally {
                if (!written) target.delete()
            }
        }

        /** [comments] with the first `TITLE` tag set to [title] in place, later ones dropped, or one appended. */
        private fun withTitle(comments: List<String>, title: String): List<String> {
            fun isTitle(comment: String) = comment.substringBefore('=').uppercase(Locale.ROOT) == "TITLE"
            val first = comments.indexOfFirst(::isTitle)
            if (first < 0) return comments + "TITLE=$title"
            return comments.filterIndexed { i, comment -> i == first || !isTitle(comment) }
                .map { if (isTitle(it)) "TITLE=$title" else it }
        }

        private fun isManifestComment(comment: String) =
            isManifestTag(comment.substringBefore('=').uppercase(Locale.ROOT))
        private fun isManifestTag(name: String) = name in fields.values.map { MANIFEST_PREFIX + it } || name.matches(Regex("CASSINI_PAYLOAD_[0-9]+"))
        /** Order-insensitive structural equality; Android's org.json has no `similar`. */
        private fun same(a: Any?, b: Any?): Boolean = when {
            a is JSONObject && b is JSONObject -> a.keys().asSequence().toSet() == b.keys().asSequence().toSet() && a.keys().asSequence().all { same(a.get(it), b.get(it)) }
            a is JSONArray && b is JSONArray -> a.length() == b.length() && (0 until a.length()).all { same(a.get(it), b.get(it)) }
            a is Number && b is Number -> a.toString() == b.toString() || a.toDouble() == b.toDouble()
            else -> a == b
        }
        private fun verify(sealed: CassiniDocument, transcript: Transcript) =
            require(sealed.state == "ok" && sealed.selected(null)?.transcript == transcript)

        // Preserve the reviewed verbatim encoder; D95 adds metadata without refactoring the format writer.
        @Suppress("LongParameterList", "CyclomaticComplexMethod", "LongMethod")
        private fun seal(
            stream: OggOpus.Info,
            transcript: Transcript,
            title: String,
            processing: JSONObject,
            existing: CassiniDocument?,
            speakerLabels: Map<String, String>,
            extensions: JSONObject? = null,
            recordedAtUtc: Instant? = null,
            createdAtUtc: Instant = Instant.now(),
            colourIndices: Map<String, Long> = emptyMap(),
            moments: List<MarkedMoment>? = null,
            writingDown: WritingDownFacts? = null,
            clearCohereWritingDown: Boolean = false,
        ): Pair<List<String>, String> {
            val digest = stream.digest()
            require(existing == null || existing.state == "ok") // Never rebind stale transcripts to different audio.
            val now = createdAtUtc.toString()
            val manifest = existing?.manifest?.let { JSONObject(it.toString()) } ?: JSONObject()
                .put("kind", "cassini-portable-meeting").put("version", 1).put("profile", "ogg-opus")
                .put("meeting", JSONObject().put("id", "mtg_${UUID.randomUUID()}").put("title", title.ifBlank { "Recording" })
                    .put("createdAtUtc", now).put("durationMs", stream.durationMs))
                .put("audio", JSONObject().put("container", "ogg").put("codec", "opus").put("sampleRate", 48000)
                    .put("channels", stream.channels).put("sampleCount", stream.sampleCount).put("durationMs", stream.durationMs))
                .put("integrity", JSONObject().put("matchPolicy", "exact-opus-audio-v1").put("opusAudioSha256", digest)
                    .put("sampleRate", 48000).put("channels", stream.channels).put("sampleCount", stream.sampleCount).put("durationMs", stream.durationMs))
                .put("speakers", JSONArray()).put("transcripts", JSONArray())
                .apply { if (extensions != null) put("x", JSONObject(extensions.toString())) }
            // A start the person set (D112) is never replaced by the capture clock.
            val keptStart = existing?.meetingTime?.source
            if (recordedAtUtc != null && keptStart != MeetingTime.UTC && keptStart != MeetingTime.STARTED) {
                manifest.getJSONObject("meeting").put("recordedAtUtc", recordedAtUtc.toString())
            }
            val descriptors = manifest.getJSONArray("transcripts")
            val id = if (descriptors.length() == 0) "words" else "words-${UUID.randomUUID().toString().take(8)}"
            for (i in 0 until descriptors.length()) descriptors.getJSONObject(i).put("default", false)
            val prefix = "CASSINI_TX_${id.uppercase(Locale.ROOT).replace('-', '_')}_PAYLOAD_"
            val (ref, bodyTags) = CassiniPayload.encode(prefix, CassiniPayload.WORD_MIME, transcript.json())
            descriptors.put(JSONObject().put("id", id).put("format", "cassini.words.v1").put("default", true)
                .put("language", transcript.language).put("wordCount", transcript.words.size).put("createdAtUtc", now).put("payloadRef", ref))
            val speakers = manifest.getJSONArray("speakers")
            fixSpeakerSlots(speakers, existing?.originalColourIndices.orEmpty())
            val known = (0 until speakers.length()).map { speakers.getJSONObject(it).getString("id") }.toSet()
            val storedSlots = (0 until speakers.length()).map {
                speakers.getJSONObject(it).optionalInteger("colourIndex")!!
            }
            val usedSlots = (storedSlots + colourIndices.values).toMutableSet()
            var nextColour = storedSlots.maxOrNull()?.let { if (it == MAX_SAFE_INTEGER) 0 else it + 1 } ?: 0L
            transcript.words.speakersByFirstSpeech().filterNot { it in known }.forEach {
                while (nextColour in usedSlots) nextColour = if (nextColour == MAX_SAFE_INTEGER) 0 else nextColour + 1
                val slot = colourIndices[it] ?: nextColour
                require(slot in 0..MAX_SAFE_INTEGER) { "Invalid speaker colour index" }
                usedSlots += slot
                nextColour = maxOf(nextColour, if (slot == MAX_SAFE_INTEGER) 0 else slot + 1)
                speakers.put(JSONObject().put("id", it).put("label", speakerLabels[it] ?: it).put("colourIndex", slot))
            }
            val provenance = manifest.optJSONObject("provenance") ?: JSONObject().also { manifest.put("provenance", it) }
            val speech = provenance.optJSONObject("speechToText") ?: JSONObject().also { provenance.put("speechToText", it) }
            speech.put(id, processing)
            // This document-wide record describes cross-track crosstalk auditing, not
            // clustering a mixed recording. Preserve an imported audit exactly as supplied.
            if (existing == null) provenance.put("attribution", JSONObject().put("ran", false).put("mode", "single-source")
                .put("reason", "Single mixed recording; no separate speaker tracks")
                .put("wordsMeasured", 0).put("wordsFlagged", 0).put("wordsDropped", 0))
            val comments = (existing?.comments ?: readComments(stream.tags)).filterNot {
                val name = it.substringBefore('=').uppercase(Locale.ROOT)
                name == "CASSINI_FORMAT" || name == "CASSINI_PROFILE" || name == "CASSINI_PAYLOAD_SCHEMA" ||
                    isManifestTag(name) ||
                    name in setOf(
                        "CASSINI_TRANSCRIPT_IDS",
                        "CASSINI_TRANSCRIPT_DEFAULT",
                        "CASSINI_DECODE_HINT",
                        "CASSINI_SPEAKER_COUNT",
                        "CASSINI_MEETING_ID",
                        "CASSINI_CREATED_AT",
                    ) ||
                    name in setOf("CASSINI_RECORDED_AT_UTC", "CASSINI_RECORDED_AT_LOCAL", "DATE") ||
                    name in setOf(
                        "CASSINI_AUDIO_SAMPLE_RATE",
                        "CASSINI_AUDIO_CHANNELS",
                        "CASSINI_AUDIO_SAMPLE_COUNT",
                        "CASSINI_AUDIO_DURATION_MS",
                        "CASSINI_AUDIO_MATCH_POLICY",
                        "CASSINI_AUDIO_OPUS_SHA256",
                    )
            }.toMutableList()
            comments += listOf("CASSINI_FORMAT=$FORMAT", "CASSINI_PROFILE=ogg-opus",
                "CASSINI_PAYLOAD_SCHEMA=https://format.gocassini.com/schema/cassini-portable-meeting-manifest-v1.schema.json",
                "CASSINI_TRANSCRIPT_IDS=${(0 until descriptors.length()).map { descriptors.getJSONObject(it).getString("id") }.sorted().joinToString(",")}",
                "CASSINI_TRANSCRIPT_DEFAULT=$id", "CASSINI_SPEAKER_COUNT=${speakers.length()}",
                "CASSINI_MEETING_ID=${manifest.getJSONObject("meeting").getString("id")}", "CASSINI_CREATED_AT=${manifest.getJSONObject("meeting").getString("createdAtUtc")}",
                "CASSINI_DECODE_HINT=Concatenate CASSINI_PAYLOAD_000..N for the manifest; for a transcript body concatenate CASSINI_TX_<ID>_PAYLOAD_000..N. Each chunk set: base64url decode, gzip decompress, parse UTF-8 JSON.")
            mapOf("SAMPLE_RATE" to "48000", "CHANNELS" to stream.channels.toString(), "SAMPLE_COUNT" to stream.sampleCount.toString(),
                "DURATION_MS" to stream.durationMs.toString(), "MATCH_POLICY" to "exact-opus-audio-v1", "OPUS_SHA256" to digest)
                .forEach { (key, value) -> comments += "CASSINI_AUDIO_$key=$value" }
            if (existing == null && comments.none { it.substringBefore('=').equals("TITLE", true) }) comments += "TITLE=${manifest.getJSONObject("meeting").getString("title")}" 
            val meeting = manifest.getJSONObject("meeting")
            val start = MeetingTime.resolve(manifest, existing?.comments.orEmpty())
            val started = start?.takeIf { it.source == MeetingTime.STARTED }?.value
            val utc = start?.takeIf { it.source == MeetingTime.UTC }?.value
                ?: (meeting.opt("recordedAtUtc") as? String)?.takeIf { started != null }
            if (utc != null) comments += "CASSINI_RECORDED_AT_UTC=$utc"
            (meeting.opt("recordedAtLocal") as? String)?.takeIf { it.isNotEmpty() }?.let {
                comments += "CASSINI_RECORDED_AT_LOCAL=$it"
            }
            val date = started ?: utc ?: start?.takeIf { it.source == MeetingTime.DATE }?.value
            comments += "DATE=${date ?: meeting.getString("createdAtUtc")}"
            if (moments != null) MarkedMoments.apply(manifest, moments)
            if (writingDown != null) {
                RecordingDetails.applyWritingDown(manifest, writingDown)
            } else if (clearCohereWritingDown) {
                RecordingDetails.clearCohereWritingDown(manifest)
            }
            comments += bodyTags
            comments += CassiniPayload.encode(MANIFEST_PREFIX, CassiniPayload.MIME, manifest.toString()).second
            return comments to digest
        }
    }
}
