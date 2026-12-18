# Cross-App Transcription Parity Contract (`D-1353`)

Status: **binding Wave 0 contract** for **GNOME**, **macOS**, **iOS**, **Android**, and **Nextcloud**.

This contract is the single source of truth for deterministic speech-to-text transcription across all Zirmeto apps. Given the **same recording** and the **same settings** (STT model, recognition profile, transcript style, and speaker/diarization options), every app MUST produce the **same final saved transcript**:

- `cassini.words.v1` ordered `(text, startMs, endMs, speaker)` records
- final document `language` (BCP-47 / ISO-639-1 code or `"und"`)
- turn grouping and inline-reply rendering (`D84`, [`vectors/interjections/`](../vectors/interjections/))
- `recordingDetails.writingDown` metadata (`contract/meeting.schema.json`), including `recognitionProfile` and `transcriptStyle` when applicable

Provisional live words, progress messages, wall-clock timings, JSON whitespace, and local file paths are **not** conformance outputs.

This document promotes the pinned `cassini-gnome@c5557713` `docs/cohere-final.md` contract into `codemyriad/cassini-ux` and extends it into one unified 6-stage pipeline contract covering **Whistle**, **Parakeet Ultra int8 v2**, and **Cohere Transcribe 2 Nano (`Q4_K_M`)**. Shared offline policy vectors and golden fixtures live in [`vectors/transcription-parity/`](../vectors/transcription-parity/).

---

## 1. Stage 1 — Canonical Audio Decode & 16 kHz Mono Float32 PCM Resampling

Every recognizer, VAD, and diarizer operates on canonical **16,000 Hz mono IEEE-754 float32 PCM** in `[-1.0, 1.0]` (little-endian when serialized or hashed as `pcmF32Sha256`).

### 1.1 Container & Codec Decode Rules
- **RIFF/WAVE (PCM16LE / PCM24 / float32):**
  - Decode signed 16-bit integer samples as `float32(s16 / 32768.0)`.
  - Ignore unknown RIFF chunks cleanly (e.g., `JUNK`, `LIST`, `fact`); read exact `data` payload length rather than trailing bytes.
  - Truncated frames at EOF (incomplete sample/channel frame) are discarded without padding garbage.
- **Ogg Opus (`.opus`, including Zirmeto `.opus` files and Android `OpusCapture`):**
  - Decode at Opus native 48,000 Hz, honoring `pre_skip` (trimming leading decoder delay) and final granule position (trimming trailing padding).
  - Never apply extra normalization, automatic gain control (AGC), or noise suppression before recognition.
- **Core Audio Format (`.caf`, iOS capture):**
  - Read committed PCM16LE frames (`cafPcm16LeFrames`) strictly within the finalized or verified `availableThroughFrame` length (`contract/HEAD-START-TRANSCRIPTION.md` §5).
- **M4A / AAC (`.m4a`, Android API 26–28 capture, imported audio):**
  - Trim encoder priming delay and trailing padding reported by the container/codec (`elst` / `MediaCodec` presentation timestamps).
  - Because AAC/M4A and raw hardware captures may carry DC offsets, Stage 2's VAD high-pass filter (`silero-input-hpf-butter2-100hz-v1`) is mandatory before VAD.

### 1.2 Channel Mixing
- Multi-channel tracks are downmixed to mono **before** resampling by arithmetic mean across channels: `mono[i] = (ch0[i] + ch1[i] + ... + ch{C-1}[i]) / C` (stereo: `(L + R) / 2`), computed in float64 or exact float32 average without clipping.
- Separate physical tracks (`microphone`/`me`, `system`/`others`, browser `remote` tracks) are **never** mixed together before recognition; each track is decoded, segmented, and transcribed independently.

### 1.3 Resampling to 16 kHz
- **16,000 Hz input:** pass through unchanged (zero resampling).
- **48,000 Hz input (canonical capture rate):** decimate 3:1 using the fixed 97-tap Kaiser-windowed sinc filter **`cassini-fir-48k-16k-v1`** ([`vectors/whistle/fir-48k-16k.json`](../vectors/whistle/fir-48k-16k.json)):
  - `y[k] = sum_{n=0..96} h[n] * x[3k + 48 - n]`, with `x` outside `[0, len(x))` treated as `0.0`, for `k = 0 .. ceil(len(x)/3) - 1`.
  - Accumulate in **binary64** (`float64`) in ascending tap order `n = 0..96`, then round `y[k]` to **float32**.
  - Streaming/seekable chunk readers MUST retain the 48-sample left and right FIR halo (`>= 49` 48 kHz samples behind a growing writer head on GNOME, `>= 48` on macOS/iOS) so chunked reads match whole-file resampling bit-for-bit.
  - Conformance tolerance against `vectors/whistle/pipeline-resampled-16k.f32`: `max |y - golden| <= 1e-6`.
- **Other sample rates (imported audio, e.g., 8 kHz, 22.05 kHz, 44.1 kHz):** resample deterministically to 16 kHz mono float32 using a linear-phase anti-aliased resampler with zero random dithering, honoring track duration `ceil(N_in * 16000 / rate_in)` without altering channel-mean order.

### 1.4 Silent Track Exclusion (`D56`)
- A track entry with fewer than **32 non-zero 32 ms frames** is excluded from recognition and speaker separation, and its `session.json` track id is recorded in `recordingDetails.writingDown.silentTracks` (omitted when empty). The track remains in the published mixdown and `offsetsAssumedZero` ignores silent tracks.
- **Exact source-frame measurement geometry (measured *before* downmix and *before* resampling, matching `cassini-gnome@c5557713`):**
  - Frame length: `floor(rate * 32 / 1000)` sample frames of one physical file at the rate it is stored (WAV) or decoded (compacted Opus: 48 kHz) — e.g., `1536` at 48 kHz, `512` at 16 kHz, `1411` at 44.1 kHz.
  - Frames are **complete and non-overlapping**, starting at each file's first sample. Any trailing partial frame (`< floor(rate * 32 / 1000)` sample frames) is **not** counted.
  - A frame is non-zero when **any sample on any channel is `!= 0`** (constant DC and opposite-phase stereo `+v / -v` both count as non-zero because measurement precedes channel averaging and FIR resampling).
  - Verdict is per track entry: a rotated entry's physical span files are each framed from their own first sample (discarding each file's trailing partial frame) and their complete non-zero frame counts are summed, stopping early once `32` non-zero frames are found. An empty track (0 samples) is silent; an unreadable file keeps the track rather than hiding it as silent.

---

## 2. Stage 2 — VAD & Speech-Gate Segmentation

### 2.1 Pinned Silero VAD Model (`D11.1`, `D11.6`)
- Asset: `silero_vad.onnx` **v6.3** from `snakers4/silero-vad` commit `63d4a2a7bfce8cd9bb39ed8fa0afcb5236d73e01`.
- Exact size: `2,204,103` bytes.
- Exact SHA-256: `f6f4407b41e05e277e7f5cfd9b9ae957b1dfe763c6076a934734c0b448e09b31` (see `contract/MODELS.md`).
- ONNX Runtime executes Silero with 1 intra-op and 1 inter-op thread and telemetry disabled (`ORT_DISABLE_TELEMETRY=1`).

### 2.2 VAD-Only 100 Hz High-Pass Filter (`D26.1`)
- Filter identifier: **`silero-input-hpf-butter2-100hz-v1`** ([`vectors/dc/README.md`](../vectors/dc/README.md)).
- Exact binary64 Direct Form I coefficients at 16 kHz (never recomputed at runtime):
  - `b0 =  0.9726138984998437`
  - `b1 = -1.9452277969996874`
  - `b2 =  0.9726138984998437`
  - `a1 = -1.9444776577670935`
  - `a2 =  0.9459779362322813`
- Per-sample recurrence in binary64, evaluated left-to-right, no FMA, no vDSP biquad:
  ```text
  y = b0*x + b1*x1 + b2*x2 - a1*y1 - a2*y2
  if -1e-25 < y < 1e-25: y = 0.0   # denormal guard
  x2 = x1; x1 = x; y2 = y1; y1 = y
  out = float32(y)
  ```
- **Strict scope:** Applied **only** to samples handed to Silero VAD (filtering each 512-sample frame *before* joining Silero's 64-sample context). The recognizer input (Whistle, Parakeet, Cohere), diarizer, voiceprint extractor, and stored audio files MUST receive the **unfiltered** canonical 16 kHz float32 waveform.
- **State lifecycle:** One filter + VAD recurrent state per track per job. Zeroed on track start / VAD reset; carried continuously across frames, chunks, and recognition windows for the entire track. **Never** reset at segment boundaries.

### 2.3 `SpeechGate` State Machine & Half-Open Sample Intervals
Exact state machine pinned to `cassini-gnome@c5557713` (`src/cassini_talk/speech_pipeline.py`, `SpeechGate` + `segment_ranges`, at `RATE = 16000`):
- **Frame geometry:** **512 samples** (32 ms at 16 kHz) per whole VAD frame; Silero recurrent context: **64 samples** prepended per frame. Trailing samples fewer than 512 remain in `tail` until enough samples arrive or `flush()` is called.
- **Thresholds & onset hysteresis (idle → active):**
  - While idle (`active == false`), a frame is voiced iff `prob >= 0.50`.
  - Append each idle frame to the **preroll ring buffer** (`maxlen = 10` frames = `5,120` samples = 320 ms) and its boolean `voiced` to the **3-frame vote window** (`maxlen = 3`).
  - Onset triggers as soon as `sum(votes) >= 2` (2-of-3 voiced votes): set `active = true`, seed the open segment with the entire current preroll buffer (`duration = len(pre) * 512`, `segmentStart = cursor - duration`, automatically `>= 0` and non-overlapping with any prior segment), and clear both `pre` and `votes`.
- **Active continuation & quiet counter:**
  - While active (`active == true`), a frame is voiced iff `prob >= 0.35`, and `duration += 512` on every whole frame.
  - On every active frame (including the onset frame), update `quiet = 0 if voiced else quiet + 1`, with `quietSamples = quiet * 512`.
- **Whole-frame termination rules** (evaluated after each whole 512-sample frame while active, in priority order; because `duration` and `quietSamples` advance in 512-sample steps, thresholds trigger on the first whole frame meeting or exceeding the sample threshold):
  1. **Silence (`reason = "silence"`):** `quietSamples >= 9600` (first triggers at **19** consecutive quiet frames = `9,728` samples / 608 ms; 18 quiet frames = `9,216` samples stays active).
  2. **Duration pause (`reason = "durationPause"`):** `duration >= maxSamples - 16000` (`>= 224,000` samples for `maxSeconds = 15`, first triggering at **438** frames = `224,256` samples) **and** `quietSamples >= 2048` (**4** consecutive quiet frames = `2,048` samples / 128 ms).
  3. **Duration limit (`reason = "durationLimit"`):** `duration >= maxSamples` (`>= 240,000` samples for `maxSeconds = 15`, first triggering at **469** frames = `240,128` samples).
  - On any termination, emit the half-open interval `[segmentStart, segmentStart + duration)` with `reason`, and reset `active = false`, `quiet = 0` (`pre` and `votes` start empty for the next idle period).
- **End-of-track `flush()` behavior:**
  - If `active == true`: append any remaining partial `tail` (`0 .. 511` samples) and emit `[segmentStart, segmentStart + duration + len(tail))` with `reason = "flush"`.
  - If `active == false`: emit nothing (discard any buffered `pre` and `tail` samples).
  - Reset detector and gate state before the next track.
- All emitted segment intervals `[startSample, endSample)` are **half-open** integer sample intervals at 16 kHz in ascending order on the track timeline.
- **Mobile `sherpa-onnx` `SpeechFeed` consolidation note:** iOS and Android Parakeet currently run `sherpa-onnx`'s bundled `SpeechFeed` wrapper over the same v6.3 ONNX weights (`f6f4407b...`) at threshold `0.30` across 28 s incremental windows. The consolidation tickets (`D-1353` follow-ups) audit and align mobile segmentation against the shared `SpeechGate` vectors (`vectors/transcription-parity/vad-and-silence-vectors.json`) so desktop, mobile, and server produce matching spans.

---

## 3. Stage 3 — Model-Specific Decode & Post-Processing Rules

All models run with telemetry disabled (`NEEDLE_TELEMETRY=0`, `DO_NOT_TRACK=1`, `ORT_DISABLE_TELEMETRY=1`) and **never** condition decoding on OS/device locale, live draft text, previous segment language, or wall-clock budgets.

### 3.1 Whistle (`whistle.cact` + `needle` 3.3.0)
- **Pinned identity (`contract/MODELS.md`):** `whistle.cact` SHA-256 `b6e02f048568ac5d01a2042556c658061e699acbc0aa2a1439f52f3d461dffeb`, engine `needle` 3.3.0 (`93e88ede867e4311c39151285e74df513e4b835b`).
- **Chunking:** Decode each `SpeechGate` segment `[startSample, endSample)` independently on the unfiltered 16 kHz float32 PCM.
- **Decode options:** `language = None`, `word_timestamps = true`.
- **Timestamp placement:** Segment-relative word timestamps `(relStartMs, relEndMs)` are placed onto the session timeline via Stage 4 (`D55` placement from `frame(offsetMs, 16000) + startSample`) and clamped to `[max(0, segStartMs), min(segmentEndMs, audioEndMs)]` (`contract/HEAD-START-TRANSCRIPTION.md` §4.4).
- **Live-to-final equivalence:** Recording-time head-start precomputation caches only raw segment-relative outputs in `cassini.recognition-cache.v2` keyed by `(modelIdentity, pcmF32Sha256, sampleCount)` (`contract/HEAD-START-TRANSCRIPTION.md` §4). Post-Stop finalization re-applies placement, clamping, presence/ownership filtering, and G10/R71 fallback identically whether the segment came from cache or cold decode.
- **Reference goldens:** [`vectors/whistle/pipeline-golden.json`](../vectors/whistle/pipeline-golden.json) and `vectors/transcription-parity/whistle-policy-vectors.json`.

### 3.2 Parakeet Ultra int8 v2 (`parakeet-ultra-0.6b-int8-v2`)
- **Pinned identity (`contract/MODELS.md`):** `parakeet-ultra-0.6b-int8-v2`, `source_sha256` `50c15b94ea9cb1c2f8dbcdcbc0f15b450169154deeb206923cb5388f60892366`, runtime `codemyriad/sherpa-onnx` (`0c2ee3f3f5f16bb06d234a0f98632810296ba0eb`, tag `v1.13.7-cassini-parakeet-ultra-v1`).
- **Windowing & overlap/dedup:**
  - Desktop & server decode each `SpeechGate` segment `[startSample, endSample)` (capped at 15 s) with no cross-segment overlap.
  - Mobile incremental windowing (28 s windows with overlap) MUST deduplicate boundary words deterministically by requiring both identical non-empty normalized text and **temporal overlap/alignment evidence** (not midpoint proximity alone, so distinct rapid repetitions such as `"yes"` / `"yes"` never collapse) within the overlap seam tolerance, and MUST merge retained words in **stable timeline order `(startMs, endMs)`** so recovered interior words land in chronological position and match batch decoding.
- **Token-to-word timestamp placement (`D16`, [`vectors/parakeet/parakeet-pipeline-golden.json`](../vectors/parakeet/parakeet-pipeline-golden.json)):**
  - A SentencePiece token beginning with `U+2581` (`▁`) or `U+0020` (` `) starts a new word (leading marker stripped). Leading tokens before the first marker start word 0.
  - Native engine token `ts` and `dur` are IEEE-754 `float32` values promoted to binary64 before multiplication/addition (portable reference implementations MUST coerce `ts` and `dur` through float32 before binary64 arithmetic).
  - `relStartMs = round_half_away_from_zero(float64(float32(first_piece.ts)) * 1000.0)` in binary64.
  - `relEndMs = max(round_half_away_from_zero((float64(float32(p.ts)) + float64(float32(p.dur))) * 1000.0))` over pieces `p` in the word that contain at least one Unicode letter (`L*`) or number (`N*`). Trailing punctuation pieces stay attached to the word's `text` but **never** extend `relEndMs`. If a word has no letter/number piece, fall back to the max across all its pieces; always enforce `relEndMs >= relStartMs`.
  - Add segment start in floor ms (`(frame(offsetMs, 16000) + startSample) * 1000 // 16000`) and clamp per Stage 4.
- **Diarization & speaker assignment (`D24`, [`vectors/diarization/`](../vectors/diarization/)):**
  - Assign words to diarization turns using exact `vectors/diarization/assign-vectors.json` rules (union overlapping/touching turns per speaker, max overlap sum with first-encountered tie break, nearest union turn on zero overlap, D24 inconclusive-group fallback when `< 2` candidate voices receive words).
- **Reference goldens:** [`vectors/parakeet/parakeet-pipeline-golden.json`](../vectors/parakeet/parakeet-pipeline-golden.json) and `vectors/transcription-parity/parakeet-policy-vectors.json`.

### 3.3 Cohere Transcribe 2 Nano `Q4_K_M` (`cohere-vad-final-v1`)
Promoted from `cassini-gnome@c5557713` `docs/cohere-final.md` as the cross-app single source of truth.

- **Pinned identity (`contract/MODELS.md`):**
  - Model tag: `cohere-transcribe-2-nano-q4km-v1@96685bb54510d43e6cd7c729d02931a232466721cc4de3cec5d5d4f3438bcf81`
  - Runtime: `handy-computer/transcribe.cpp` `0.6.0` (`fcdf11ce393741db1bf7a84c9d3b6d74c6684866`, MIT) + bundled `ggml` `1.1.0` (MIT), CPU, native decoder with explicit style (D127), `word_timestamps = true`, **`language = null`**.
- **Single canonical profile (`D120`, `D-1390`):** Record `cohere-vad-final-v1` in `recordingDetails.writingDown.recognitionProfile`. Keep Stage 2 `SpeechGate` spans unchanged, decode each span once (or reuse its validated raw cache entry), then apply Stage 4 placement/clamping/presence filtering, offline `lid.176.ftz` final language labeling, and D47 quote normalization. No cross-span context joining, joined-candidate acceptance/rejection, or extra Stop-time context re-decode.
- **Preferences and saved transcripts:** Remove the experimental selective-context toggle. Missing, unknown, or retired profile preferences resolve to the canonical profile for new transcription attempts. Existing saved transcripts and their historical recognition metadata remain unchanged; explicit retranscription uses the canonical profile.
- **Reference vectors:** [`vectors/transcription-parity/cohere-policy-vectors.json`](../vectors/transcription-parity/cohere-policy-vectors.json) pins profile selection, unchanged span boundaries and style behavior.

#### Transcript style (D127, D-1588)

- Show `settings.transcriptStyle` with `.clean`, `.verbatim` and `.help` in transcription settings whenever the selected engine supports it. Keep this independent of D-1525. Persist either explicit choice across restarts, upgrades and model switches. Keep the selected model. With no choice, use Clean. Show `.upgrade` once to upgrading users of the old implicit Verbatim default when Cohere is first active, before their first affected job. Skip the notice for explicit choices.
- Snapshot the effective style at job creation, before recording-time work, and persist it in job state. Use it through Stop, every span, fallback, pause and crash resume. A preference change affects only new jobs, including explicit retranscription. A pre-upgrade unfinished Verbatim-only job continues as Verbatim. Discard unverifiable cached work.
- Pass `TRANSCRIBE_TRANSCRIPT_STYLE_CLEAN` for `clean` or `TRANSCRIBE_TRANSCRIPT_STYLE_VERBATIM` for `verbatim`. Both retain punctuation, capitalization and word timings. Clean tries to skip fillers, false starts and repetitions. Verbatim tries to retain them. No cleanup pass, second decode or summary model.
- Commit words and `recordingDetails.writingDown.transcriptStyle` atomically on success, including default Clean. Use the actual decoder setting alongside the unchanged profile. Preserve the prior words and metadata on cancel, failure or preference change. Omit style on new results from unsupported engines. In transcript details show the selected version’s saved value using the shared labels. Absence means unspecified, even for historical Cohere results. Never fill it from preferences or defaults. Preserve through reopen, sync and [portable round trips](library-v2/MAPPING.md).
- A successful job can return zero words. Preserve the saved version and style. On open and import of all-empty files, require a matching digest and exact version id, plus a completed status if the file carries a Library record. Follow the [D12 and D127 empty-result rules](library-v2/MAPPING.md#empty-results-and-recordings-awaiting-transcription) and replay `emptyResultCases` before treating a valid placeholder as completed.
- **Factory rollout** — Each of `cassini-gnome`, `cassini-mac`, `cassini-ios`, `cassini-android` and Nextcloud’s `gocassini` recorder must pin the landed contract and replay the [style cases](../vectors/transcription-parity/README.md#cohere-style-conformance) against its shipping decoder and persistence layer. Shared placement, cache, language, and formatting vectors remain applicable.

---

## 4. Stage 4 & Stage 5 — Placement, Clamping, Language Labeling, Quote Normalization & Metadata

### 4.1 Deterministic Timeline Placement & Clamping (`D55`, `G11`, `D63`)
- **Track origin frame (`D55`):**
  - `origin = frame(offsetMs, 16000)` computed in IEEE binary64 as `x = offsetMs * 16000 / 1000`, rounded **half away from zero** (never `floor(x + 0.5)`).
  - Unknown (`null`) track offset uses `0` with `recordingDetails.writingDown.offsetsAssumedZero = true` (`D19`, `D55`); capture metadata is never rewritten to invent alignment.
- **Session word timestamp:**
  - `sessionMs = (origin + trackSample) * 1000 // 16000` (floor division, so a word never precedes its audio).
  - Bound each word to its recognition segment and recording end (`contract/HEAD-START-TRANSCRIPTION.md` §4.4): `segmentEndMs = baseMs + sampleCount * 1000 // 16000`, `clampEndMs = min(segmentEndMs, audioEndMs)` when `audioEndMs` is known (else `segmentEndMs`). Clamp `startMs` to `[max(0, baseMs), clampEndMs]` and `endMs` to `[startMs, clampEndMs]`.
- **Presence & source-ownership filtering (`D52.2`, `D63` #3):**
  - A word's midpoint in 16 kHz session samples is `8 * (startMs + endMs)`.
  - Drop any word whose midpoint lies outside the track's present-or-unknown ranges or outside its source ownership windows, **before** counting VAD words for fallback.
- **Low-speech fallback (`G10` / `R71` / `D63` #1):**
  - The 15 s / 10-word fallback test pools all audible tracks of one speaker id (an R64 overlap lane is its own speaker) and operates on *selected* post-presence words.
- **Ordering & speaker attribution:**
  - Microphone/local words are `me`, native system words are `others`, browser remote tracks are `track-<trackId>`, received Opus without track identities is `track-original`.
  - Final `cassini.words.v1` items are sorted by `(startMs, endMs)` with stable tie-breaking preserving session track order. Every item MUST contain exactly one non-empty word with **no whitespace** (`D84`, `vectors/interjections/README.md`).
- **Offline `D24` speaker diarization group eligibility (`D121`, `D-1408`, [`vectors/diarization/`](../vectors/diarization/)):**
  - `groupTracks` marks a browser `remote` group eligible for offline D24 speaker diarization **only** when it is a **lone, unnamed remote group**: `remote_group_count == 1` across the session layout (counting D56 silent `remote` groups as part of the layout) **and** no track in the group carries a capture-supplied `participantName` (non-empty) or `labelSource: "dom"`.
  - Skip offline diarization (`eligible: false`) whenever the session has `>= 2` distinct `remote` groups (multi-stream SFU capture, named or unnamed) **or** a `remote` group carries a DOM `participantName` / `labelSource: "dom"` (including 1:1 calls).
  - Keep `system` (`others`), whole-tab (`tab`, `media`, `application`), `received`, and sole room `microphone` (`me` alone) `eligible: true`.
  - When no eligible group remains, `recordingDetails.writingDown.speakerSeparation` MUST record `{"status": "skipped", "reason": "notApplicable"}`.
  - Saved-voice CAM++ extraction on non-`me` groups is unchanged by this skip rule.

### 4.2 Stage 5 — Offline `lid.176.ftz` Language Labeling
- **Timing:** Runs on **emitted words after any fallback and before display formatting / D47 quote normalization**. Never fed back to ASR; no language whitelisting, re-ranking, or OS locale hints.
- **Pinned asset:** Unmodified fastText `lid.176.ftz` (CC BY-SA 3.0, Facebook AI Research), SHA-256 `8f3472cfe8738a7b6099e8e999c3cbfae0dcd15696aac7d7738a8039db603e83`.
- **Tokenization & blocking (per track, order of interleaving tracks is irrelevant):**
  - Split each emitted word's `text` on Unicode whitespace.
  - Ignore any token with `len(token) > 128` Unicode scalars, exact token `"</s>"`, or prefix `"__label__"`.
  - Group remaining tokens per track into disjoint blocks of **32 tokens**, plus a final remainder block if its length is **`>= 4`** tokens (remainders `< 4` tokens are not scored).
- **Scoring:**
  - Signed-byte FNV-1a hash (`2166136261`, prime `16777619`, byte `b` mapped to signed `b if b < 128 else b - 256`), 2–4 Unicode-scalar character ngrams over `"<" + token + ">"` mod `2,000,000`, dequantized float32 vectors, binary64 mean embedding, hierarchical Huffman sigmoid path probability with threshold **`>= 0.8`**.
- **Document label aggregation & abstention:**
  - Collect the set of confident block labels across all tracks.
  - Emit the sole confident label if and only if **all** confident blocks agree (`len(labels) == 1`); otherwise emit **`"und"`** (covering zero confident blocks, short utterances `< 4` tokens, low-confidence blocks, and mixed-language disagreements).
  - **Degradation rule:** A missing or corrupt `lid.176.ftz` asset (including SHA-256 mismatch) MUST degrade metadata cleanly to `"und"` and **never** discard words or fail transcription.

### 4.3 Stage 6 — Write-Time D47 Quote Normalization & Turn Grouping
- **D47 / D38.5 quote normalization (applied at write time, per consecutive speaker run):**
  - Within each consecutive run of one `speaker` id, straight double quotes (`"`, `U+0022`) pair in reading order: odd occurrences become opening curly quote `“` (`U+201C`), even occurrences become closing curly quote `”` (`U+201D`).
  - Pairing **never** crosses a speaker turn boundary.
  - If a speaker run has an odd number of straight double quotes, the final unpaired `"` is **removed**.
  - If removing an orphan quote leaves an item empty or whitespace-only, that item is **dropped** from the emitted word list.
  - Existing curly quotes (`“`, `”`, `‘`, `’`) and apostrophes (`'`) remain verbatim.
- **Turn grouping & inline replies (`D84`):**
  - All readers render stored `cassini.words.v1` verbatim using the shared Nextcloud viewer rules pinned in [`vectors/interjections/`](../vectors/interjections/) (400 ms rejoin seam vs 450 ms split, 150 ms overlap threshold for `"over"`, 60 s continuation gap, no display-time text rewriting).
- **Metadata (`recordingDetails.writingDown` in `contract/meeting.schema.json`):**
  - Record `wallDurationMs`, `resumed`, `speakerSeparation`, optional `speechSegments`, `offsetsAssumedZero`, `silentTracks`, and optional `transcriptStyle` (§3.3) and `recognitionProfile` (e.g., `"cohere-vad-final-v1"` for Cohere). No existing saved transcript is migrated in place.

---

## 5. Cold vs Warm / Live-Cache Equivalence

As required by [`contract/HEAD-START-TRANSCRIPTION.md`](HEAD-START-TRANSCRIPTION.md) (`D109`, `D111`) and `cohere-vad-final-v1`:

1. **`recordOnly` → manual transcription**, **`afterStop`**, and **`transcribeWhileRecording`** MUST write identical final `cassini.words.v1` items and `language` given the same source tracks, placement, ownership/presence masks, speaker settings, model bytes, profile and effective transcript style.
2. **Worker pause/restart and cache faults:** Partial raw cache, full raw cache, corrupt/truncated cache, or stale model/format cache (`format != "cassini.recognition-cache.v2"`) MUST all converge to the exact same saved transcript as a cold batch decode.
3. **Raw cache boundary:** A raw cache hit replaces **only** Stage 3 model inference, keyed by exact `(modelIdentity, pcmF32Sha256, sampleCount)` (and runtime version), plus mandatory Cohere style per [head-start §4.2](HEAD-START-TRANSCRIPTION.md#42-modelidentity-and-key-derivation). Stage 4 placement, clamping, presence/ownership filtering, Stage 5 language labeling, and Stage 6 quote normalization ALWAYS run on finalization.
4. **No wall-clock dependence:** No wall-clock timeout or progress throttle may alter segment selection, fallback, or output words.

---

## 6. Divergence Tracing & Cross-Architecture Policy

When two apps (or two CPU architectures, e.g., `arm64` vs `x86_64`) disagree on a recording or golden vector, **never** silently relax a golden or guess at the cause. Run the **6-stage diff protocol** in strict order and report the **first** diverging stage:

| Stage | Name | Artifact compared | Exact / Tolerance rule |
|---|---|---|---|
| **1** | **PCM** | Canonical 16 kHz mono float32 waveform (`pcmF32Sha256` & sample array) | `len(a) == len(b)` exact; `max \|a[i] - b[i]\| <= 1e-6` (`cassini-fir-48k-16k-v1`). Exact SHA-256 match on identical 16 kHz WAV input. |
| **2** | **VAD** | Filtered VAD input (`silero-input-hpf-butter2-100hz-v1`) & `SpeechGate` spans `[(startSample, endSample, reason)]` | Spans exact on same Silero v6.3 + `SpeechGate`. On cross-arch (`arm64` vs `x86_64`) ONNX/ggml kernels, flag any span boundary shift `> 1` VAD frame (`512` samples / `32 ms`) as a blocker; log any 1-frame shift explicitly. |
| **3** | **Raw decode** | Per-segment raw words `[(text, relStartMs, relEndMs)]` before placement | Words and punctuation **exact** (except documented `*-text-exceptions.json` entries). Cross-arch `ggml`/ONNX kernel tolerance: **`<= 10 ms`** (1 acoustic frame) on raw word `relStartMs`/`relEndMs` boundaries between `arm64` and `x86_64` once Stage 1–2 match; words, punctuation, spans, speakers, and language MUST remain exact. |
| **4** | **Placement** | Placed, clamped, presence-filtered, speaker-assigned `(text, startMs, endMs, speaker)` | **Exact** given identical Stage 3 inputs (`D55` binary64 rounding, `D24` diarization assignment, `D63` presence mask). Any discrepancy is a bug. |
| **5** | **Label** | Final document `language` from offline `lid.176.ftz` | **Exact** given identical Stage 4 words. Any discrepancy is a bug. |
| **6** | **Formatting** | Post-D47 `cassini.words.v1` items, turn grouping (`D84`), and `recordingDetails.writingDown` | **Exact** given identical Stage 4–5 inputs. Any discrepancy is a bug. |

`vectors/transcription-parity/reference.py` implements `diff_stages()` for automated 6-stage divergence reporting.

---

## 7. Cross-App Consolidation Audit Matrix

Each of the 5 parallel app consolidation tickets audits its implementation against this matrix and records divergences by Stage (1–6):

| Requirement / Stage | GNOME (`cassini-gnome`) | macOS (`cassini-mac`) | iOS (`cassini-ios`) | Android (`cassini-android`) | Nextcloud |
|---|---|---|---|---|---|
| **Stage 1: 16 kHz mono PCM + `cassini-fir-48k-16k-v1`** | Reference (WAV/Opus/GStreamer + FIR) | Verify WAV/Opus/M4A + FIR (`<= 1e-6`) | Verify CAF/Opus/M4A + FIR (`<= 1e-6`) | Verify Opus/AAC/M4A + resampler | Verify server ffmpeg/Opus decode + 16 kHz |
| **Stage 2: Silero v6.3 + 100 Hz HPF + `SpeechGate`** | Reference (`f6f4407b...`, 0.50/0.35) | Audit HPF + `SpeechGate` parity | Audit `SpeechFeed` (0.30) vs `SpeechGate` | Audit `SpeechFeed` (0.30) vs `SpeechGate` | Audit server VAD v6.3 + HPF + spans |
| **Stage 3a: Whistle (`needle` 3.3.0)** | Reference (`vectors/whistle/`) | Audit exact words + exceptions | Audit Whistle bundle + `SpeechGate` | Audit Whistle bundle + `SpeechGate` | N/A (server uses Parakeet / Cohere) |
| **Stage 3b: Parakeet Ultra int8 v2** | Reference (`vectors/parakeet/`) | Audit token-to-word & `D16` rounding | Audit 28 s overlap/dedup + `D16` | Audit 28 s overlap/dedup + `D16` | Audit server `sherpa-onnx` + `D16` |
| **Stage 3c: Cohere Nano `Q4_K_M` (`cohere-vad-final-v1`)** | Canonical VAD-span policy (`D120`) | Audit `transcribe.cpp` 0.6.0 + policy | Audit `transcribe.cpp` 0.6.0 + policy | Audit `transcribe.cpp` 0.6.0 + policy | Audit server `transcribe.cpp` + policy |
| **Stage 4: `D55` placement, clamping, presence, `D24` diarization** | Reference | Audit `TrackPlacement` + `D24` | Audit `D55` + `D24` | Audit `D55` + `Sortformer`/`D24` | Audit Go `diarize` + `D55` |
| **Stage 5: Offline `lid.176.ftz` (`8f3472cf...`)** | Reference (`cohere_language.py`) | Audit FNV-1a + 32-token blocks + `und` | Audit FNV-1a + 32-token blocks + `und` | Audit FNV-1a + 32-token blocks + `und` | Audit FNV-1a + 32-token blocks + `und` |
| **Stage 6: D47 quotes, D84 turns, `writingDown` metadata** | Reference | Audit write-time quotes + `recognitionProfile` | Audit write-time quotes + `recognitionProfile` | Audit write-time quotes + `recognitionProfile` | Audit viewer truth (`D84`) + `recognitionProfile` |
| **Cold vs Warm / Live-Cache Equivalence** | Audit `cassini.recognition-cache.v2` | Audit `cassini.recognition-cache.v2` | Audit CAF prefix checkpoint | Audit Opus prefix checkpoint | N/A (batch server job) |
| **Shared Vector Pin (`vectors/transcription-parity/`)** | Vendor & run in CI | Vendor & run in CI | Vendor & run in CI | Vendor & run in CI | Vendor & run in CI |
