# Local LLM summaries: tiers, prompt and titles

D-1461 brings the Wave 0 local LLM contract of cassini-ux (`contract/LOCAL-LLM-TIERS.md` and
`contract/local-llm-tiers.json`, vendored in [`third_party/cassini-ux`](../third_party/cassini-ux/README.md)) to
Android. The harness is plain Kotlin in `:core` (`io.codemyriad.cassini.core.llm`), a port of the reference harness
in `codemyriad/cassini-summary-llm` (`bin/summary_harness.py`, `bin/fast_title.py`, `bin/transcript_compress.py` at
`9243820`). The app has no on-device llama.cpp runtime yet: a runtime implements `LlmBackend` and plugs into
`SummaryHarness.run`. Until then nothing in the UI changes.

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
  so probe again before each summary.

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
