# Shared Phase 1 contract

The catalog, tokens, Saturn marks (nav, mid), contracts and vectors come from
cassini-ux commit `692d5b63d3d0b105f27ead6674ea200f6835f216` (bumped from `5e0c34e` to `5e4f0bf` for L-10,
`docs/design/phase2-d1035.md`, then to the reviewed catalog `c28b724` for D-1075, where only the catalog and
`contract/HARMONY.md` changed bytes, then to `dd06a62` for D-1090, where only the catalog changed:
`about.licenceLine.phone` names "Codemyriad OÜ", `docs/design/phase2-d1090.md`, then to `277c654` for D-1100 / D105:
new first run and "transcribe" for the process, then to `160fb92` for D-1106 / D106: Settings, Backup, backup notice and model download, then to `e709094` for
D-1186: cassini-ux main with D113; the catalog bytes now equal the `60ac93d` copies of `phase2/` and `d112/`, and the
generated resources changed only their source-commit header, then to `8943f37` for D-1264: cassini-ux main with the
D-1095 L-68 permission prompt lines; only the catalog changed bytes, the separately pinned `wave5/`, `phase2/` and
`d112/` copies moved with it, and the generated resources changed only their source-commit header, then to `2cfb69f`
for D-1290: cassini-ux main with D116 / D-1289 Marked moments strings, contracts and round-trip vectors, then to
`ef7768f` for D-1347: cassini-ux main with D117 / D-1343 downloaded model removal; only the catalog and
`contract/HARMONY.md` changed bytes, and the separately pinned `wave5/`, `phase2/` and `d112/` copies moved with it, then to
`692d5b6` for D-1465: cassini-ux main with D118, D121 and D122; only the catalog, `contract/HARMONY.md`,
`contract/STATUS-BADGES.md` and `vectors/states/verify.py` changed bytes, all five catalog copies (`wave5/`, `phase2/`,
`d112/`, `cohere/`, `semantic/`) moved with it, and the generated resources changed only their source-commit header). `UPSTREAM.json`
records source paths and SHA-256 values. `scripts/check-ux-pin.py` verifies every
input, requires the Phase 1 inputs and rejects per-file commit drift.

`strings/strings.json` preserves the upstream directory layout for its vector
verifier. D-1495 pins this copy separately at `2ecd890454a1fdaa986607f90594e3a92ecc36af`
for the D123 summary actions and warnings in `scripts/generate-cohere-strings.py`.
The Phase 1 generator still reads `strings.json` at the bundle commit.

Run `python3 -I scripts/generate-phase1-strings.py` for the badge and phone
catalog resources, and `scripts/generate-d96-strings.py` for import/export copy.
Run `scripts/generate-brand-colors.py` for Kotlin and XML colour values. CI checks
all generated output and the state vectors. These are build/test inputs, not
runtime catalog assets. The mark is the canonical source for native rendering.

`contract/import-types.json` (L-25, D-1030) is a Phase 2 contract pinned at its own
cassini-ux commit, recorded in its `UPSTREAM.json` entry; `ImportTypesTest` and
`scripts/check-import-types.py` keep the app and the manifest in step with it
(`docs/design/phase2-d1030.md`).

The older Markdown, search and interjection conformance fixtures retain their
independent reference pins; this UI catalog update does not change those formats.

`wave5/strings.json` (D-975) was first the catalog at cassini-ux `31973ff9784fcc66c1c7993b903a336e8f2c1432`; D-1075
re-pinned it to `c28b724` and D-1090 to `dd06a62` in its own `UPSTREAM.json` entry. It supplies only the first-run hero and privacy-line resources
(`scripts/generate-wave5-strings.py`, `docs/design/phase2-d975.md`).

`phase2/strings.json` (L-67, D-1048) is the complete catalog pinned independently for phone meeting nouns.
`scripts/generate-phase2-strings.py` generates the affected Settings, Saved voices, transcription and shared-path
resources in all six languages. See `docs/design/phase2-d1048.md` and, for the D103 second pass (re-pinned at
`c28b724`), `docs/design/phase2-d1086.md`. D-1075 moved the Phase 1 and Wave 5 catalog pins to the same reviewed
`c28b724` catalog, and D-1090 moved all four catalog copies to `dd06a62` together, so every generated string resource
still comes from one catalog revision.

`d112/strings.json` (D-1168) was first the catalog at cassini-ux `60ac93da94ce433412c93d8e96a76c68503dcec3` (D-1171, D112 /
L-86); it moves with the bundle catalog (now `692d5b6`) in its own `UPSTREAM.json` entry. `scripts/generate-d112-strings.py` generates `d112.xml` in all six
languages: the Background voice switch, its folded transcript row and snackbars, and the speaker dialog's "Save"
(was "Save name", so `ui_sp_save` left `phase1.xml`).

`cohere/strings.json` (D-1341) was first the catalog at cassini-ux `9288b4a53cd25e29f5bca3aaad64c884ad5445c6` (D-1287 /
D-1338: the live Cohere Transcribe 2 Nano Q4_K_M pin); D-1465 re-pinned it to `692d5b6` in its own `UPSTREAM.json` entry. Its Cohere entries are
`status: "draft"` (awaiting copy review). `scripts/generate-cohere-strings.py` generates `cohere_nano.xml` in all six
languages: the model's name, its short description and the tradeoff line against Parakeet Ultra in Settings ›
Transcription.

`semantic/strings.json` (D-1382) was first the catalog at cassini-ux `60978f5ad0039207196f04ee837d083ea69ea6bf` (D119);
D-1465 re-pinned it to `692d5b6` in its own `UPSTREAM.json` entry. The same generator writes `semantic_search.xml`.

`vectors/transcription-parity/` (D-1357) is the D-1353 cross-app transcription parity vector set at cassini-ux
`0c0b938f4eaaab048b07dd9f29fbde0dd6b5332b`, each file pinned in its own `UPSTREAM.json` entry. It replaces the
`third_party/cassini-gnome/cohere-final-v1` pin: cassini-ux promoted those three fixtures unchanged into
`cohere-final-v1/`. `TranscriptionParityVectorTest`, `CohereFinalTest`, `CohereGoldenParityTest` and the
`CohereFinalParityDeviceTest` assets read it; `docs/transcription-parity.md` is the audit.
D-1465 kept this set at `0c0b938`: cassini-ux main has since retired `cohere-final-v1` (D-1390) and changed the
Cohere policy vectors, which Android still implements, so moving the pin needs the matching engine change.

`contract/LOCAL-LLM-TIERS.md` and `contract/local-llm-tiers.json` (D-1461) are the Wave 0 local LLM harness contract
and its 3-tier hardware catalog at cassini-ux `60778129f138a148c622dc8569ca57b2a0ff8f00` (#121), each pinned in its own
`UPSTREAM.json` entry. The `:core` build copies the catalog verbatim into its resources for `LocalLlmTiers.bundled()`;
`LocalLlmTiersTest` checks the copy and both pins. At cassini-ux `692d5b6` (D-1465) both files are byte-identical
to this pin, as are `contract/SEMANTIC-SEARCH.md`, `contract/MODELS.md` (D119.1 `embeddinggemma-2-text-int8`) and
`vectors/semantic-search/`. `docs/local-llm.md` describes the Android policy.
D-1478 checked the pins against cassini-ux main `9a53764`: D-1475 (`63d86a5`) has since changed both local LLM files
(model family names, disk sizes, the `near-luna` thinking budget, and no high-RAM `f16` KV promotion for
`balanced`), so moving that pin needs the matching `LocalLlmTiers` change; Android stays at `6077812` until then.
