# Local LLM summaries: tiers, prompt and titles

D-1461 brings the Wave 0 local LLM contract of cassini-ux (`contract/LOCAL-LLM-TIERS.md` and
`contract/local-llm-tiers.json`, vendored in [`third_party/cassini-ux`](../third_party/cassini-ux/README.md)) to
Android. The harness is plain Kotlin in `:core` (`io.codemyriad.cassini.core.llm`), a port of the reference harness
in `codemyriad/cassini-summary-llm` (`bin/summary_harness.py`, `bin/fast_title.py`, `bin/transcript_compress.py` at
`9243820`). Android runs the harness in process through the CPU-only llama.cpp JNI library.
The separate `:llama` CMake project isolates its ggml symbols from transcribe.cpp. Run `scripts/setup.sh` first.

## Automatic draft titles

Every build names newly transcribed meetings locally during adoption, including crash recovery.
This step needs no model, summary, network or library history. Android counts adjacent pairs of audible
words in the selected transcript, ignoring background voices. Speaker changes, punctuation and English
and Italian conversational fillers break a pair. The two most frequent recurring pairs with no shared
words win, with ties in transcript order and the original spelling preserved (D-1527 and D-1528).
With no repeated pair, the app uses the room name when available and the ISO recording day.
If both are unknown, the existing name stays. Packaging time never supplies a recording date.

## Optional title model in normal builds

A normal build offers one optional download in Settings › Transcription: `qwen3.5-0.8b-q4_k_m` (D-1535), pinned as
`ModelCatalog.TITLE_REFINEMENT`. It is in no `ModelPart`, so no consent, plan or transcription ever fetches it. Only
its own Download button does, through the verified and resumable `ModelRepository` install that Semantic search uses
(D119.1). The row shows the download size (520 MB) and the installed size (533 MB), and Remove deletes the files.

After a transcription, `TitleRefinement` (`:core`) sends one `title-v2-hybrid` request with the opening and closing of
the transcript. There is no summary, no projector (`mmproj`) and no thinking. A candidate passes only if it meets the
title rules and each of its specific words and numbers occurs in the transcript (an inflection of a word also counts).
If no candidate passes, or the prompt does not fit the context, the note keeps its draft title. A missing model or an
interruption also leaves the draft in place. Titles that a user set, imported or restored never reach the model.

`TitleRefinement.TIER` holds the floors: 1.5 GiB of available RAM before the download and again before each run, and
free space for the installed file, the compressed file and the download slack before the download, less the bytes that
an interrupted download kept. The real weights peaked at about 0.9 GiB of resident memory (4096-token context, q8_0 KV)
through `libcassini_llama` on x86_64. The shared catalog does not list the model, so it is never selected for a summary.
A Gemma model that is already installed is reused for titles if the title model is not installed. The scheduling,
cancellation and crash rules of "Meeting and storage" below apply to titles too.

## Summaries: debug preview only

Summary UI, summary model import and summary generation are off by default. Release builds keep them off.
For development on a scratch library, build with `./gradlew -PsummaryPreview=true :app:assembleDebug`.
Do not enable this by default until the shared layouts and remaining copy are approved, the dist weights
are pinned in MODELS.md, and portable title ownership survives a round trip.
The shared D123 actions and resource warnings come from the pinned cassini-ux catalog.
Other preview messages are provisional.

### Install a summary model

In the preview, Settings › Transcription lists the two Gemma phone files and their sizes instead of the title model.
An installed model enables automatic summaries and the additional title pass after each summary. Use the model menu
to remove the weights. A saved summary stays readable after removal. A normal build does not offer these files. It
lists one only if its files are already on the phone, and only to remove them.

The Cassini dist manifest has no compressed pins for the Gemma models as of 15 December 2026.
Until publication, use Import with the exact GGUF from the reference harness.
The app checks the decoded length and SHA-256 from the upstream Git LFS object before installation.

| File | SHA-256 |
| --- | --- |
| [gemma-4-E2B-it-IQ4_XS.gguf](https://huggingface.co/unsloth/gemma-4-E2B-it-GGUF/blob/main/gemma-4-E2B-it-IQ4_XS.gguf) | `c149620926221669c4941ae6dac259953cc729c48e4a4edb69e9807b782fd1e3` |
| [gemma-4-E4B-it-Q4_K_M.gguf](https://huggingface.co/unsloth/gemma-4-E4B-it-GGUF/blob/main/gemma-4-E4B-it-Q4_K_M.gguf) | `85a896a047553e842f25297ee5b031d64ff30147d9c4af17b1e4b394cd1fab87` |

For each publication, check the manifest pair and add the compressed artifact to the corresponding
`ModelDescriptor` in `SummaryModels.kt`. Download then uses the normal dist-only installer.
It resumes partial transfers by HTTP Range and checks both digests. The app never fetches weights from Hugging Face.
The APK has no model weights for summaries.

## Meeting and storage

Open Summary above the transcript to start, cancel, regenerate or copy a summary.
The phone uses one model at a time. Speech processing takes priority. A recording start, memory trim
or severe thermal status cancels generation. Manual requests show Preparing with Cancel while waiting for
resources or verifying the model. An interrupted manual request shows Interrupted. Room keeps both manual and automatic
requests pending across interruptions and process restarts. A tap during automatic preparation joins
the request and shows a memory warning if the model no longer fits. The app checks pending work on foreground entry, when the queue
clears and when pending notes change. If memory is short, it checks again after delays of 5, 15 and
60 seconds. After that it waits for another event. Memory trims during generation use the same increasing
cooldowns across reloads. A fourth interruption suspends retries until the next foreground transition. Deferred requests leave passage indexing alone.
Cancel clears the pending request, even while the model is stopping or the dialog shows Interrupted.
A note without usable transcript text returns to idle. A held transcription queue does not block summaries.
If the transcript or its speaker labels change, the app keeps the verified summary with a warning,
even if the change comes during generation. It skips any title update based on the old transcript.
Choose Regenerate to use the current text and names.
The app does not run a server. Android uses the base KV setting of each phone tier (currently q8_0)
even where the older bundled selector suggests f16. Both phone models have a zero thinking budget.
Sliding-window layers use a bounded cache. On arm64, the kernel capability bits select the baseline,
dot-product or dot-product plus i8mm library before loading llama.cpp. Only one variant loads.

Room version 8 adds `note_summaries`. It keeps the verified Markdown, strict-v3 prompt identifier,
model ID, weights SHA-256 and SHA-256 of the speaker-labelled text of the selected transcript.
Room version 9 adds the attempt count, initially zero. Room increments it before native load.
A clean stop resets it. After two consecutive unclean exits, startup clears the request and shows failure. A manual retry starts a new count.
Saving a verified body clears the request in the same transaction, before optional title refinement.
Each publication checks the input again in a transaction. The note and its search title change together.
A user rename protects the title at both stages. Imported names (including ZIP entries and external recorder
filenames) and titles recovered from sealed documents receive the same protection. Fallback names remain
eligible for generated titles. Protected titles still allow automatic summaries.
The input repeats the speaker label at sentence boundaries and every 40 words so a single question or date
does not protect a whole lecture from compression.
Migration protects all existing titles because earlier
versions did not track ownership. A purge deletes the summary with the note.
The portable document rewrite still projects a generated title as a user title.
Other apps and catalogue rebuilds cannot recover its ownership. Summaries are local to the catalogue.
Neither the complete portable Opus artifact nor the word-body JSON export carries the summary.

## Tier selection

`LocalLlmTiers.bundled()` reads the catalog. The `:core` build copies it verbatim from `third_party/cassini-ux` into
the module resources. Never edit it here: update cassini-ux and bump the pin. `LocalLlmTiersTest` checks the copy, its
SHA-256 and its commit.

`LocalLlmTiers.select` follows the contract. It walks the tiers from the highest rank down and takes the first where
free disk is at least `min_disk_gib` and either free RAM is at least `min_free_ram_gib` or free VRAM is at least
`min_vram_gib`. When a GPU qualifies the tier, KV precision (`f16` or `q8_0`) is checked against VRAM, otherwise
against free RAM. Below Tier 1 there is no local model (`TierSelection.Unavailable`). `choose` applies a user's
override from Settings: downward freely, upward only with `exceedsHardware` set, so Settings shows a memory warning.

On Android, `LocalLlmTierProbe` (`:app`) reads `ActivityManager.MemoryInfo` (`totalMem`, `availMem`) and the `StatFs`
free space of the model directory on the IO dispatcher. `PhoneTierPolicy` then decides:

- Phones default to Tier 1 (`low-ram`: Gemma 4 E2B IQ4_XS, `q8_0` KV cache, flash attention).
- Tier 2 (`balanced`) is allowed only on 12 GB devices. `totalMem` leaves out memory that the kernel reserves, so a
  12 GB phone reports about 11.0 to 11.6 GiB. The policy therefore uses 11 GiB as the threshold.
- Tier 3 (`near-luna`) is a desktop tier. It is never selected automatically on a phone.
- Within that cap the contract's walk applies to `availMem` and free storage. A busy phone moves down a tier, or gets
  no local model below the Tier 1 floor (3.5 GiB free RAM, 3.5 GiB free storage). Free memory changes all the time,
  so probe again before each summary. The disk minimum applies only to models that still need installation.
  Settings and the runtime check installed files against the phone cap and available RAM.

`TierSelection.Local.launch()` gives the llama.cpp settings: `-c <ctx>`, `-ctk q8_0 -ctv q8_0` (left out for `f16`),
`-fa on`, and explicit reasoning control. Thinking budget 0 means `--reasoning off --reasoning-budget 0` and
`chat_template_kwargs: {"enable_thinking": false}`. A positive budget N means
`--reasoning on --reasoning-budget N --reasoning-format deepseek`, and the harness requests `max_tokens + N`.

## Summary (`strict-v3`)

`SummaryPrompt.compile` extracts the speaker roster in order of first appearance and detects the language (English,
Italian, French, German, Spanish or Portuguese). It passes the transcript untouched when it fits
`ctx_size - max_output_tokens - prompt_overhead`. The overhead is measured with the actual roster. If the
backend has no tokenizer, the token count is the UTF-8 byte length, which never undercounts. Only an overflowing
transcript is compressed. `TranscriptCompressor` protects decisions, reversals, questions, owners and dates. It
compresses English and Italian only. For other languages, or when the protected turns alone overflow, it throws
`BudgetExceededException` instead of dropping content.

`SummaryHarness.summarize` sends one `strict-v3` request: the 7-heading `Template:` block, the exact speaker roster,
the reversal and cancellation rule and the explicit-only Action Items rule, at temperature 0 with no repeat penalty.
`SummaryVerifier` strips reasoning blocks and code fences and checks:

- all 7 headings, once each and in order, with non-empty bodies and at least one section that is not `None.`
- no truncation (`finish_reason=length`)
- no repetition loop: 4 or more identical lines of at least 24 characters (blank lines, headings and `None.` do not
  count), or a 4 to 24 word span repeated 3 times back to back
- no template placeholder echoed back

A summary that passes returns at once. Otherwise exactly one repair request lists the failures, with
`repeat_penalty` 1.12 only for a loop. The repaired summary is kept only when it passes or has fewer problems.

## Titles

Stage 1 (`MeetingTitles.instant`) is optional. It names the meeting from a sketch of at most 800 tokens: the roster,
the opening, the closing and the turns with the most topic terms. `SummaryHarness.run` delivers that title before the
summary request starts. If the sketch does not fit, the summary still runs. Stage 2 (`MeetingTitles.refine`) asks for
three JSON candidates from the verified summary, in the transcript's language. It sends the `meeting_titles`
`response_format` and falls back to a plain-text list. It keeps the candidate with the most specific words that
passes the anti-generic check, which knows the scripts and the generic words of each language. When no candidate
passes, it keeps the Stage 1 title. When there is none, `refined` is null and the app keeps its own localized default
name. It never uses an English placeholder.

## Tests

`LocalLlmTiersTest`, `SummaryHarnessTest` and `MeetingTitlesTest` (`:core`) run offline, without network, model
files or sleeps. They compare the prompts, verifier, sanitizer, sketch, compressor and tier choices with outputs
of the reference harness, saved in `core/src/test/resources/llm/harness-parity.json`. `LocalLlmTierProbeTest`
(`:app`, Robolectric) covers the phone probe.

### Native smoke test

Run `scripts/device-smoke.sh --class io.codemyriad.cassini.LlamaSessionDeviceTest` on an x86_64 emulator
or arm64 device. The CI smoke suite also runs this test. It builds a one-layer GGUF in temporary
storage, loads the JNI library with a 16K context and q8_0 KV, tokenizes a prompt and checks the exact
completion. It waits for the native abort callback during decode, stops the session from another thread and checks
that decode fails. It also checks stop before another completion or load, then releases the session.
It does not validate Gemma quality, the phone memory budget or cancellation during a live Gemma decode.
