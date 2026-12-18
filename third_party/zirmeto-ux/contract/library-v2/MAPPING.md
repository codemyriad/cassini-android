# meeting.json ↔ Library v2 Zirmeto file (S-12 §3, with the §11 answers)

Schema: `x-schema.json` (`x["codemyriad.io"]`, `schema: 1`). Its member types are `$ref`s into
`../meeting.schema.json`, so the two can't drift. "Qn" refers to the answers in S-12 §11.

## Field table

| meeting.json member | Zirmeto file location | Notes |
|---|---|---|
| `id` | `x["codemyriad.io"].sessionId` | Verbatim. Not the manifest `meeting.id` (that stays `mtg_<opusAudioSha256>`). |
| (folder prefix `Recording-`/`Received-`) | `x["codemyriad.io"].origin` | `Received` iff `received` is an object. |
| `revision` | `x["codemyriad.io"].revision` | See "Ordering and revision" (Q9). |
| `namePrefix` (optional v2 member, Q11) | `x["codemyriad.io"].namePrefix` | Chosen once by `names.py`, never recomputed. |
| `namePrefixSource` (optional v2 member, Q12) | `x["codemyriad.io"].namePrefixSource` | `recorded` \| `legacy-device-tz` \| `date-tag` \| `import-time`. Present ⇄ present, absent ⇄ absent; never in passthrough (see the rebuild rule). |
| `published` (optional v2 member, Q11) | nowhere | Session-local: the file existing is the fact. |
| `version` | `x["codemyriad.io"].meeting.version` | |
| `title` | `x….meeting.title` verbatim (may be null) | Manifest `meeting.title`, `TITLE` tag and the file name use the **displayed** title instead. |
| `titleSource`, optional `titleGeneration` | `x….meeting.titleSource`, `x….meeting.titleGeneration` | D38.4, D123. Generated titles never replace `automaticTitle` or a user title. |
| (session.json `title`, or a received file's original title) | `x["codemyriad.io"].automaticTitle` | Q1. Captured at first publish and updated whenever the automatic name changes. A blank rename restores it without a session folder. |
| `summary` (optional, D123) | `x….meeting.summary` verbatim | [Verified Markdown and provenance](../LOCAL-LLM-TIERS.md#portable-summaries-and-titles-d123) travel together. Absent stays absent. Preserve unknown members. As for moments below, accept legacy `passthrough.summary` only when absent in meeting and move it to meeting on next write. Strip with private data. A matching private summary takes precedence over public `summary.md` for display only. Leave public provenance and attachment unchanged. |
| `notes` | `x["gocassini.com"].notes` | D13, Q13: the same objects in the same order, unknown note members kept. Key omitted when `notes` is `[]`, so absent means `[]`. Other `gocassini.com` members are carried forward. |
| `speakers` (id, name, provenance, colourIndex, nameCleared, background, unknowns) | `x….meeting.speakers` verbatim | Also projected into manifest `speakers` (below). `background: true` (D112 / L-86) rides verbatim here so it survives `.opus` export/import; absent means not a background voice. |
| `speakerMerges` | `x….meeting.speakerMerges` verbatim, ordered | Absent stays absent. Q2. |
| `transcript.status`, `.model`, `.reference`, unknowns | `x….meeting.transcript` verbatim | The words themselves live in the default `words` transcript (Q14). |
| `etaMinutes`, `error` | `x….meeting.etaMinutes`, `.error` | Transient, so they reach the file only with the next journaled operation (Q9). |
| `quoteOverride` | `x….meeting.quoteOverride` | |
| `received` | `x….meeting.received` | `sha256` stays the original file's hash (UX4 duplicate check). |
| `recordingDetails` | `x….meeting.recordingDetails` | Absent stays absent. In the coordination schema, not yet in GNOME's vendored copy. |
| `startedAt`, `startedAtSource` (optional v1 members, D112 / L-87) | `x….meeting.startedAt`, `x….meeting.startedAtSource` verbatim | Paired (`startedAtSource: "user"`). Absent stays absent; never in `passthrough`. Also projected into `DATE`, manifest `meeting.startedAt` and `meeting.recordedAtLocal` (below). Never renames the file (`namePrefix` stays as chosen once). |
| `moments` (optional v1 member, D116 / D-1289) | `x….meeting.moments` verbatim | Portable marked moments (`[{id, atMs, label?}]`), sorted ascending by `atMs` (1 s dedupe rule on write), unknown fields on each item preserved. Writers MUST always emit a non-empty UUID string `id` (used as the key for remove/addressing) and omit `label` when the person gave none (never writing defaults like `"Marked moment"` or `"Moment at m:ss"`). Readers MUST accept a missing `id` (assigning a UUID on next write) and treat legacy iOS placeholder labels as no label. Absent stays absent. Writers NEVER place `moments` in `passthrough`; readers accept `passthrough.moments` from pre-D116 builds and migrate it into `meeting.moments` on next write (see mixed-version rule below). Legacy `x["gocassini.com"].notes` (D32) stays untouched. Carried in `.opus` export (stripped only on export without private data, which deletes all of `x`); kept out of Markdown (`.md`) and other text/subtitle exports. |
| any other top-level member | `x["codemyriad.io"].passthrough.<name>` | As-is, including integers above 2^53. |
| (unknown track offsets mixed at 0) | `x["gocassini.com"].recovery.offsetsAssumedZero: true` | Q7: the only home (D19). Never written in `x["codemyriad.io"]`. Conversion keeps an existing marker. |
| (session.json tracks, §4.3 spans) | `x["codemyriad.io"].tracks` | Provisional until step 3. |

## Manifest members and tags (projection, not stored state)

- `meeting.title` = `TITLE` = the displayed title. That is the first non-empty of: `meeting.title`, then
  `automaticTitle`, then a received file's original name stem, then the catalog's `library.untitled`. The catalog
  string is stored in the writing app's language at first publish; a later locale change doesn't rename the file
  (Q6b). The file name is `names.py` applied to the same string.
- `DATE`, `meeting.startedAt` and `meeting.recordedAtLocal`:
  - When `meeting.json` carries `startedAt` (`startedAtSource: "user"`, D112 / L-87), it is projected to:
    - Vorbis `DATE` = `startedAt` (`YYYY-MM-DDTHH:MM:SS±HH:MM`, seconds floored, Q8);
    - manifest `meeting.startedAt` = `startedAt` (aligned with A4);
    - manifest `meeting.recordedAtLocal` = the local wall-clock part of `startedAt` (`YYYY-MM-DDTHH:MM:SS`, no offset, no zone, no fraction).
  - Otherwise, for an own recording with a known start, `DATE` = the recording start with its UTC offset (seconds floored), `meeting.startedAt` = the same value, and `meeting.recordedAtLocal` = its local wall-clock part (D19).
  - When the start is unknown (`namePrefixSource: "import-time"` and no `startedAt` with `startedAtSource: "user"`), writers **omit** `DATE`, manifest `meeting.startedAt`, and `meeting.recordedAtLocal` (superseding S-12 §11 step-3a #8; publish/import time is never written into `DATE`). Readers also ignore any legacy synthesized `DATE` / `meeting.startedAt` / `meeting.recordedAtLocal` when `namePrefixSource == "import-time"` and `startedAtSource != "user"`.
  - `meeting.createdAtUtc` = publish time (format rule); it is never overwritten with the meeting start and never read as the meeting date.
  - Received files keep their own `DATE` / `recordedAtLocal` / `createdAtUtc` until the person sets a date and time, at which point `startedAt` (`startedAtSource: "user"`), `DATE`, manifest `meeting.startedAt` and `meeting.recordedAtLocal` are updated in place via a journaled edit (leaving `namePrefix`, `namePrefixSource`, `received` and `meeting.createdAtUtc` unchanged; setting a date never renames the file).
- `speakers[]` (Q2) = one entry per **original** speaker id the transcript uses, with `label` set to the name after
  resolving `speakerMerges`, so merged ids share a label. An unnamed speaker gets the catalog label ("Speaker N")
  in the writing app's language. An app that sees `name: null` in our `x` re-localizes it for display.
  `CASSINI_SPEAKER_COUNT` = the entry count. Background speakers (`background: true` in `x….meeting.speakers`,
  D112 / L-86) **remain in manifest `speakers[]`** with their resolved `label` unchanged, because transcript bodies
  keep all turns and playback/timeline/audio do not change. Zirmeto readers read `background: true` from
  `x….meeting.speakers` and leave background speakers out of the header names row, Library card names, Search,
  text/subtitle exports and Copy, folding their consecutive turns into `"{n} background voices hidden"`.
  Merge, undo and background-voice toggles rewrite only the manifest `speakers` and `x`, never a transcript body.
  `.opus` export preserves `x….meeting.speakers` verbatim (including `background: true` and the speaker's kept
  `name`), while non-`.opus` exports (Markdown, Plain text, SRT, WebVTT) and Copy omit background speakers' turns.
- `transcripts` = the default `words` entry. Its body keeps the original speaker ids and is never rewritten for a
  merge (D24). Before transcription completes it is the empty body from §3; it is never an empty array.
- **Transcript style (D127).** Carry `recordingDetails.writingDown.transcriptStyle` with the default words in `x["codemyriad.io"].meeting.recordingDetails.writingDown`. For multiple versions also write `x["codemyriad.io"].transcriptStyles`, keyed by exact manifest transcript id, e.g. `{"t1":"clean","t2":"verbatim"}`. Include every known style, omit unknown entries and omit an empty map. Keep this sibling of `meeting` in the file through sync and re-export. For the **file default**, read only the meeting field. An older writer can replace the default words while preserving a stale map. If the field is absent, leave the style unspecified. Refresh or remove the default map entry accordingly on save. For other ids use only the map and leave missing styles unspecified. Before switching defaults capture the old default’s style by id, then mirror the new default’s value or absence. Update or remove only the affected id on replacement or deletion. Commit the map, default metadata and bodies together. Export without private data still strips all of `x`.
- Provenance, other transcripts, attachments, unknown members and tags: carried forward unchanged (§6).

## Source of truth for the words (Q14)

In v2 the file's default `words` transcript is the truth. `transcript.json` stays in the session folder only as
the transcription working copy until the transcript is committed into the file. If the two differ and no journal
entry is pending, readers trust the file. `transcript.reference` is still carried verbatim, for the round trip.

## Files without our `x` (Q15)

A Nextcloud or hand-copied file is identified by its `opusAudioSha256` until we first edit it. That first edit of
any kind (rename, title, notes, moments, speakers) is one journaled operation. It creates a `Received-<uuid>` session and
adds `x["codemyriad.io"]` at `revision: 1`, with `received` filled from the file. Notes-only and moments-only edits go the same way.

### Portable transcript styles before a Library write-down (D127)

A recorder can know the decoder style without having a Library session or a complete native
`writingDown` record. Never create a partial `x["codemyriad.io"]`, invent session identity,
or fill in unknown duration, resume or separation facts. A **native write-down** is a
transcription of the default words with a complete Library schema 1 `writingDown`
record, including the actual duration, resume and speaker separation facts. Creating a
Received session, changing the default or adding another version does not itself supply one.

* **With a native write-down**, the presence of `x["codemyriad.io"].meeting.recordingDetails.writingDown`
  selects the Library mapping above for **all** ids. A missing style stays unspecified even
  when an older writer left shared data. All five Zirmeto writers, including Nextcloud,
  maintain these D127 fields on adopted files. Leave unrelated extension members untouched.
  Carry future Library schemas opaquely.
* **Without one**, always use `x["gocassini.com"]`, including when a native app changes
  the default or adds a version. Use `recordingDetails.writingDown` directly in this domain
  and the same `transcriptStyles` map rule. A first rename that just creates a Received
  session preserves the shared data verbatim.
* **In the selected domain**, write `transcriptStylePayloads[id]` equal to that transcript's
  existing `payloadRef.sha256` for every known style, including a single default. Omit an empty
  bindings map. Write the known default's `writingDown.transcriptStyle` with
  `writingDown.transcriptId` (the exact default id). Remove both when unspecified.
  Read the default only from that field, never from a map. Require the exact id and a matching
  body digest before showing **or carrying** any bound style. Missing, malformed or stale
  bindings mean unspecified. For a pre-binding Library record only (no bindings map and
  no style id), apply the original Library rule above. This also covers a Library map of
  alternate styles when neither a write-down nor shared bindings exist.
* **On write**, resolve surviving versions before changing the default or bodies.
  For a switch, put the former default's style in the map by id and mirror the new default's
  exact id and style or remove both. Stay in the shared domain until a native write-down.
  Committing that write-down moves all known styles to the Library domain and removes the
  shared style fields and bindings. Preserve notes, recovery and unrelated members in both
  domains. Update bindings when deliberately re-encoding unchanged words. A replacement,
  even with the same id, requires its actual new decoder style or omission. Never retag
  stale data with a new digest. Commit all changes with the words. Removing private data
  removes both domains. See the [reader and writer cases](../../vectors/transcription-parity/README.md#cohere-style-conformance).

#### Empty results and recordings awaiting transcription

An empty timed body can mean the recorder has yet to run transcription (D12) or a
completed job returned no words (D127). Clean, for example, can omit every word.
On open or import, when **all** timed bodies are empty, use the selected version
to distinguish the two cases.

1. Apply the usual audio and body integrity checks first. Preserve existing
   damage handling, outstanding writes and explicit local job states.
2. If the file contains `x["codemyriad.io"]`, require integer schema 1 and
   `x["codemyriad.io"].meeting.transcript.status` equal to
   [`done`](../meeting.schema.json). A Nextcloud-only file needs no Library record.
3. In the D127 domain selected above, require a known style for the selected id
   and a matching `transcriptStylePayloads[id]` for its verified body digest.
   The default also requires `writingDown.transcriptId` equal to the exact default
   id. For an alternate, use its exact map entry. **Never** use the pre-binding
   Library fallback to prove completion. Empty versions can share a digest.

With that evidence keep the completed no-speech result, version and style.
Otherwise retain D12's `none` behavior for valid empty placeholders. Keep manual
retry available. Merely opening the file starts no work.

When exporting a D12 placeholder for unfinished work, clear the default
`transcriptStyle`, `transcriptId`, style map entry and digest binding from the
export, even if the body digest is unchanged. Preserve valid alternate versions.
Do not change a prior saved result in the source Library.

## Rebuilding meeting.json from a file

```
meeting.json = { "id": x.sessionId, "revision": x.revision, "namePrefix": x.namePrefix,
                 "notes": x["gocassini.com"].notes or [], **x.meeting, **x.passthrough }
if "namePrefixSource" in x: meeting.json["namePrefixSource"] = x.namePrefixSource
```
`namePrefixSource` round-trips by presence. If meeting.json has it, `x.namePrefixSource` holds the same value. If
meeting.json lacks it (for example a legacy v1 meeting converted before Q12), `x` lacks it too, and the rebuild
doesn't add it. It never goes into `passthrough`, and the schema rejects it there.
Plus `published: true` when a session folder exists. A key in both `meeting` and `passthrough` is invalid.
Writers split the other way: the members `x.meeting` lists go into `meeting`. Everything else except `id`,
`revision`, `notes`, `namePrefix`, `namePrefixSource` and `published` goes into `passthrough`.

**D123:** Apply the same migration below to `summary` and `titleGeneration`. Reject duplicates before rebuilding. Discard stale stage markers per [title writes](../LOCAL-LLM-TIERS.md#title-writes).

**Mixed-version compatibility (`passthrough.moments`, D116):** pre-D116 Mac and GNOME builds do not include `moments` in their known `meeting` key list, so when such a build edits a meeting that has `moments`, it writes them under `x["codemyriad.io"].passthrough.moments`. To prevent those edits from making the file unreadable to D116 apps, `x-schema.json` intentionally does **not** ban `moments` from `passthrough` for readers. D116 readers accept `passthrough.moments` (when `meeting.moments` is absent) as `meeting.json`'s `moments` via the rebuild rule above, and the next D116 write moves `moments` into `x["codemyriad.io"].meeting.moments` (never back into `passthrough`, dropping `passthrough` if empty). A file carrying `moments` in both `meeting` and `passthrough` at once remains invalid.

**Equality (§9.7)** is JSON-value equality over the v1 members (Q11): object member order is ignored, array order is
significant, numbers are compared exactly. meeting.json is written compact, so byte equality isn't required.

## Ordering and revision (Q9)

- Arrays keep their order: notes, moments (sorted ascending by `atMs`), speakers, speakerMerges (history order matters for undo) and passthrough values.
- Every journaled operation (§7) writes the file and meeting.json at the same new `revision`.
- meeting.json may run ahead of the file without a journal entry, because transient writes (`etaMinutes`,
  queued/running status, `error`) bump only meeting.json. They reach the file with the next journaled operation, and
  at the latest when transcription finishes or fails.
- The file is never ahead of meeting.json without a pending journal entry. Recovery replays the journal, and the
  higher revision wins.

## What stays only in the session folder

- **session.json** (capture-owned, never rewritten by the app): `createdAt` and `startedAtUtcOffsetMinutes`
  (surface only as DATE / recordedAtLocal / namePrefix), `source`, `state`, `problemKind`, `events`, raw track
  entries (`ended`, `gapFrames`, …; their placement facts are copied into `tracks`), and `title` (mirrored into
  `automaticTitle`).
- **speaker-turns.json** (D24 cache, never exported), `.meeting.lock`, the WAV/Opus spans themselves, and
  `published`.
- **transcript.json**: the working copy until it is committed (Q14).
