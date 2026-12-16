# Local LLM Summarization & 3-Tier Hardware Selection

GNOME, macOS, iOS, Android, and `gocassini` share this contract for on-device meeting summarization and title generation. The machine-readable tier catalog lives in [`local-llm-tiers.json`](local-llm-tiers.json); the reference model-agnostic harness lives in `codemyriad/cassini-summary-llm` (`bin/summary_harness.py`).

## Design Principle (Swappable Models, Durable Harness)

Model weights improve rapidly (`Gemma 4`, `Qwen 3.5`, future `Qwen 4 Small`, `Gemma 5`). App code must **never** hardcode model-specific workarounds, windowed JSON slicing, or multi-pass rewrites that become obsolete as weights improve. Instead:

- **Swap weights via catalog:** updating or adding a model is a catalog update (`local-llm-tiers.json` + dist pin), not an app logic rewrite.
- **Keep the harness thin and contract-driven:** deterministic speaker roster extraction, context-adaptive compression, 7-heading + truncation + loop verification, zero-overhead happy path, and 2-stage progressive titles remain valuable across every model family.

## 3-Tier Hardware Auto-Selection

Each app probes available memory (`free_ram_gib`), optional discrete GPU **free** memory (`vram_gib`), and free storage (`free_disk_gib`), then walks `local-llm-tiers.json` in descending `rank` order and selects the highest tier where `free_disk_gib >= min_disk_gib` AND (`free_ram_gib >= min_free_ram_gib` OR `vram_gib >= min_vram_gib`). When a tier is GPU-backed (`vram_gib >= min_vram_gib`), KV-cache precision (`f16` vs `q8_0`) is checked against `vram_gib` rather than host `free_ram_gib` so 8 GB GPUs with plentiful host RAM keep `q8_0`:

| Tier (`id`) | Target Hardware | Default Model (`local-llm-tiers.json`) | KV Cache | Benchmarked Quality (`slice-v1`, dual-judged) |
|---|---|---|---|---|
| **Tier 3 (`near-luna`)** | Desktop / workstation (`>= 14.5 GiB` free RAM or `>= 12.0 GiB` free VRAM, `>= 12 GiB` free disk) | `gemma-4-26b-a4b-it-thinking` (MoE 4B active, `UD-IQ2_M`, `10.0 GiB` disk) | `q8_0` (`-fa on`) | **3.93 / 5** summary (`Faith 3.77 > Luna 3.73`, `Struct 4.9`) |
| **Tier 2 (`balanced`)** | 16 GB laptops (`>= 7.5 GiB` free RAM) or 8 GB GPUs (`>= 7.0 GiB` free VRAM), `>= 6 GiB` free disk | `gemma-4-e4b-it-q4_k_m-q8_0` (`-f16` when KV promotes to `f16`; `4.9 GiB` disk, `7.2–7.3 GiB` CPU RSS) | `f16` when backing memory `>= 10.5 GiB`; `q8_0` otherwise | **3.43 / 5** (`f16` KV, beats Haiku `3.37`, **4.31** title) / **3.32 / 5** (`q8_0` KV, **4.21** title) |
| **Tier 1 (`low-ram`)** | Phones & 8 GB laptops (`>= 3.5 GiB` free RAM, `>= 3.5 GiB` free disk) | `gemma-4-e2b-it-iq4_xs-q8_0` (`2.9 GiB` disk, `3.3 GiB` CPU RSS) | `q8_0` (`-fa on`) | **3.02 / 5** summary, **4.12 / 5** title, `6.7–10.1 t/s` on 4-core CPU |
| **Fallback** | Below Tier 1 RAM or disk floor | None (local LLM disabled; keep cloud/BYOK or transcript-only mode) | — | — |

Users may override the auto-selected tier in Settings (downward to save RAM/battery, or upward with an explicit memory warning).

## Model-Agnostic Harness Contract

1. **Transcript Compilation (Deterministic):**
   - Extract the canonical speaker roster in order of first appearance (Unicode and apostrophe aware) and detect the primary transcript language.
   - Pass the full transcript untouched whenever `estimated_tokens <= ctx_size - max_output_tokens - prompt_overhead`. Only invoke deterministic compression when the transcript exceeds the safe context budget.
2. **Grounded Single-Pass Summary (`greedy-grounded`):**
   - Use `temperature = 0.0`, `reasoning_budget_tokens = 0` for non-thinking models (or the tier's `thinking_budget` for thinking models).
   - Preserve all 7 headings verbatim and in exact order: `# Meeting Summary`, `## Overview`, `## Key Points`, `## Decisions`, `## Action Items`, `## Open Questions`, `## Next Step`.
   - Write body content in the primary language of the transcript; never invent facts, dates, or owners; write `None.` under any empty section.
3. **Zero-Overhead Verifier & Conditional Surgical Repair:**
   - Strip leaked `<think>` / `<thought>` blocks and outer Markdown code fences before verification.
   - Verify: (a) all 7 headings present exactly once in order with non-empty section bodies (at least one section other than `None.`), (b) `finish_reason != "length"` (no truncation), (c) no degenerate repetition loop (4+ identical non-trivial lines of `>= 24` chars — explicitly excluding blank lines, headings, and required `None.` empty-section markers — or 3+ consecutive back-to-back repetitions of a 4–24 word span).
   - **Happy path:** if verification passes, return immediately (0 extra calls).
   - **Repair path:** if verification fails, run at most **1** bounded repair pass stating the exact failure reasons (with `repeat_penalty = 1.12` when a repetition loop was detected).
4. **2-Stage Progressive Titles:**
   - **Stage 1 (instant):** emit a fast draft title from the opening sketch before summarization completes so the UI never displays a generic placeholder.
   - **Stage 2 (refined):** after summary completion, generate 3 candidate titles (JSON schema with plain-text fallback) in the transcript language and pick the highest-specificity candidate passing script-aware multilingual anti-generic validation.
5. **Lifecycle, Memory & Thermal Discipline:**
   - Always run local LLM inference off the UI thread.
   - Serialize local LLM inference with ASR and diarization; release model memory before starting active recording if memory is tight.
   - On a memory-pressure warning or serious/critical thermal transition, **both active generation and queued summarization** must yield/cancel promptly and release model and KV-cache memory; resume only after both memory and thermal conditions recover (aligning with `contract/SEMANTIC-SEARCH.md`).
   - Downloaded weights follow `contract/MODELS.md` (served only from `https://dist.gocassini.com` with dual compressed/decoded SHA-256 verification once published).
