# D-1317 residual inventory

The filename scan returned zero paths. This inventory covers every matching line of the text scan.
Line numbers include all occurrences on that line. Re-run both commands in the PR description at the reviewed revision.
The audit itself uses category names so it adds no entries to the scan.

| Key | Why it remains | Owner and removal trigger |
| --- | --- | --- |
| Repo | Live repository, checkout, issue, release, revision or source reference | Silvio switches consumers after manual repository moves. Coordinate the recorder and web viewer paths with Marco. |
| CI | Byte-pinned shared screenshot workflow, app inventory, PR markers and source checks | Silvio repins from shared UX after the shared tools and all consumers change together. |
| UX | Byte-pinned source copy, v5 lookup key, schema, cache preimage or generated mapping | Shared UX and Android maintainers move together when the corresponding contract and fixtures change. Never patch pinned bytes locally. |
| Base | Historical source paths for the reviewed 0.1.0 diff, checkpoint identity or published FIR digest | Android maintainers retire only with the corresponding historical regression test. |
| AAR | Actual upstream fork tag, release URL or native build receipt | Runtime owners replace only with a verified new upstream release and matching source and binary hashes. |
| Dist | Distribution host, host policy, D54 User-Agent, exact notice, manifest or tests | Chris and Android maintainers move these together after mirroring and verifying hashes, notices, redirects and resume. |
| Bluetooth | Existing recorder firmware broadcasts the legacy name. The Android chooser and the paired device list must both recognise it. | Android maintainers remove the legacy prefix and its tests only when no supported firmware broadcasts that prefix. |
| Opus | Published v1 payload, schema, tag, digest, document state, vendor, extension, fixture, conformance tool or corresponding regression check | Chris, Marco and Silvio switch the writer only after every supported reader passes D124. Keep archive reading, stable v1 identifiers and tests for the lifetime of v1 support. |
| History | Package name, file name, signing key name or dated record from before the rename. These are facts about published builds and the release key that Zirmeto still uses. | Android maintainers keep them. A rename would make them false. |

## Verification

The Android PR and shared UX PR are linked in the PR description with tested commits and Actions results.
The recording identity tests cover both comment orders, single-family diagnostics, display payloads,
missing chunks, edit cleanup, speaker provenance, timings, multilingual text and audio integrity.
The conformance tests also run the independent reference reader.
The UX pin checker, generated resource checks, native link checks, unit tests, screenshot verification, lint
and debug APK inspection cover the remaining categories.

## Text matches

| Path | Key | Lines |
| --- | --- | --- |
| `.github/ISSUE_TEMPLATE/bug_report.yml` | Repo | 10 |
| `.github/ISSUE_TEMPLATE/config.yml` | Repo | 4, 7 |
| `.github/screenshot-refresh/apps.json` | CI | 7, 11, 12, 13, 18, 29, 47, 51, 64 |
| `.github/workflows/screenshot-refresh.yml` | CI | 1, 2 |
| `.gitmodules` | Repo | 3 |
| `AGENTS.md` | Repo | 4, 9 |
| `CHANGELOG.md` | Dist | 107, 108, 123 |
| `CHANGELOG.md` | Repo | 309, 310, 311, 312, 313, 314, 315, 316, 317, 318, 319, 320, 321, 322, 323, 324 |
| `CHANGELOG.md` | History | 5, 13, 17, 40, 60, 64, 86, 99, 114, 117, 145, 241 |
| `CONTRIBUTING.md` | Repo | 21, 209 |
| `PRIVACY.md` | Dist | 55, 65, 69, 73 |
| `PRIVACY.md` | Repo | 75, 149 |
| `README.md` | Dist | 3 |
| `README.md` | Repo | 5, 30, 70, 77 |
| `SECURITY.md` | Repo | 7, 23, 29 |
| `SECURITY.md` | Dist | 50, 52, 56 |
| `SECURITY.md` | AAR | 62 |
| `THIRD_PARTY_NOTICES.md` | AAR | 7, 10, 16 |
| `THIRD_PARTY_NOTICES.md` | Dist | 70 |
| `app/src/androidTest/java/io/codemyriad/zirmeto/EmbeddingProbeTest.kt` | Repo | 18 |
| `app/src/androidTest/java/io/codemyriad/zirmeto/acceptance/AcceptanceWalkTest.kt` | Opus | 681 |
| `app/src/androidTest/java/io/codemyriad/zirmeto/flows/ModelDownloadDeviceTest.kt` | Dist | 64, 160 |
| `app/src/main/assets/licenses/PRIVACY.md` | Dist | 55, 65, 69, 73 |
| `app/src/main/assets/licenses/PRIVACY.md` | Repo | 75, 149 |
| `app/src/main/assets/licenses/THIRD_PARTY_NOTICES.md` | AAR | 7, 10, 16 |
| `app/src/main/assets/licenses/THIRD_PARTY_NOTICES.md` | Dist | 70 |
| `app/src/main/assets/licenses/model-distribution/NOTICE.txt` | Dist | 1, 2, 21, 24, 27, 48, 52, 77, 93, 111, 128, 167, 207, 208, 217, 232 |
| `app/src/main/assets/licenses/native-dependencies.json` | AAR | 4, 11, 18 |
| `app/src/main/java/io/codemyriad/zirmeto/AppGraph.kt` | Dist | 1190, 1196 |
| `app/src/main/java/io/codemyriad/zirmeto/licenses/LicenseTexts.kt` | Dist | 22 |
| `app/src/main/java/io/codemyriad/zirmeto/recorder/RecorderCompanion.kt` | Bluetooth | 31 |
| `app/src/test/java/io/codemyriad/zirmeto/AppGraphTest.kt` | Dist | 82, 83 |
| `app/src/test/java/io/codemyriad/zirmeto/LicenseAssetsTest.kt` | Dist | 46 |
| `app/src/test/java/io/codemyriad/zirmeto/licenses/LicensesViewModelTest.kt` | Dist | 120 |
| `app/src/test/java/io/codemyriad/zirmeto/recorder/RecorderAndroidAdaptersTest.kt` | Bluetooth | 63 |
| `config/detekt/baseline.xml` | Opus | 28, 58, 70, 71, 72, 115, 127, 128, 133, 134, 135, 503, 504, 1020, 1449, 1458 |
| `core/src/main/kotlin/io/codemyriad/zirmeto/core/asr/SpeechFeed.kt` | Repo | 11, 29 |
| `core/src/main/kotlin/io/codemyriad/zirmeto/core/export/ReadingTurns.kt` | Repo | 40 |
| `core/src/main/kotlin/io/codemyriad/zirmeto/core/export/VttWriter.kt` | Repo | 10 |
| `core/src/main/kotlin/io/codemyriad/zirmeto/core/format/MarkedMoments.kt` | Opus | 45 |
| `core/src/main/kotlin/io/codemyriad/zirmeto/core/format/OggOpus.kt` | Opus | 45 |
| `core/src/main/kotlin/io/codemyriad/zirmeto/core/format/Transcript.kt` | Opus | 27, 47 |
| `core/src/main/kotlin/io/codemyriad/zirmeto/core/format/ZirmetoDocument.kt` | Opus | 19, 20, 161, 192, 193, 194, 235, 252, 451, 741, 764 |
| `core/src/main/kotlin/io/codemyriad/zirmeto/core/format/ZirmetoPayload.kt` | Opus | 16, 17 |
| `core/src/main/kotlin/io/codemyriad/zirmeto/core/llm/LocalLlmTiers.kt` | UX | 144 |
| `core/src/main/kotlin/io/codemyriad/zirmeto/core/llm/Stopwords.kt` | Repo | 3 |
| `core/src/main/kotlin/io/codemyriad/zirmeto/core/llm/SummaryPrompt.kt` | Repo | 21 |
| `core/src/main/kotlin/io/codemyriad/zirmeto/core/llm/TitleRules.kt` | Repo | 7 |
| `core/src/main/kotlin/io/codemyriad/zirmeto/core/llm/TitleSketch.kt` | Repo | 8 |
| `core/src/main/kotlin/io/codemyriad/zirmeto/core/llm/TranscriptCompressor.kt` | Repo | 13 |
| `core/src/main/kotlin/io/codemyriad/zirmeto/core/llm/TranscriptText.kt` | Repo | 6 |
| `core/src/main/kotlin/io/codemyriad/zirmeto/core/models/DistManifest.kt` | Dist | 21 |
| `core/src/main/kotlin/io/codemyriad/zirmeto/core/models/ModelCatalog.kt` | Dist | 68, 78 |
| `core/src/main/kotlin/io/codemyriad/zirmeto/core/search/PassageChunker.kt` | Opus | 60 |
| `core/src/test/kotlin/io/codemyriad/zirmeto/core/asr/CohereFinalTest.kt` | Repo | 13 |
| `core/src/test/kotlin/io/codemyriad/zirmeto/core/asr/SpeechFeedTest.kt` | Repo | 46 |
| `core/src/test/kotlin/io/codemyriad/zirmeto/core/asr/TranscriptionModeVectorTest.kt` | UX | 16 |
| `core/src/test/kotlin/io/codemyriad/zirmeto/core/asr/TranscriptionParityVectorTest.kt` | UX | 319 |
| `core/src/test/kotlin/io/codemyriad/zirmeto/core/audio/ImportTypesTest.kt` | UX | 29 |
| `core/src/test/kotlin/io/codemyriad/zirmeto/core/checkpoint/CheckpointStateTest.kt` | Opus | 93 |
| `core/src/test/kotlin/io/codemyriad/zirmeto/core/checkpoint/HeadStartPrefixVectorTest.kt` | UX | 72 |
| `core/src/test/kotlin/io/codemyriad/zirmeto/core/checkpoint/LongRunMeasurementTest.kt` | Opus | 94 |
| `core/src/test/kotlin/io/codemyriad/zirmeto/core/export/MarkdownExportTest.kt` | Repo | 231 |
| `core/src/test/kotlin/io/codemyriad/zirmeto/core/format/DocumentStateTest.kt` | Opus | 16, 17 |
| `core/src/test/kotlin/io/codemyriad/zirmeto/core/format/MarkedMomentsTest.kt` | Opus | 97, 109, 111, 113, 136, 138 |
| `core/src/test/kotlin/io/codemyriad/zirmeto/core/format/RecordingIdentityTest.kt` | Opus | 52, 60, 65, 79, 83 |
| `core/src/test/kotlin/io/codemyriad/zirmeto/core/format/SpeakerColourIndexTest.kt` | Opus | 162, 164 |
| `core/src/test/kotlin/io/codemyriad/zirmeto/core/format/StartedAtTest.kt` | Opus | 201, 202 |
| `core/src/test/kotlin/io/codemyriad/zirmeto/core/format/TranscriptTest.kt` | Opus | 18, 25, 39 |
| `core/src/test/kotlin/io/codemyriad/zirmeto/core/format/WordBodyBudgetTest.kt` | Opus | 54 |
| `core/src/test/kotlin/io/codemyriad/zirmeto/core/format/ZirmetoDocumentRetitleTest.kt` | Opus | 43, 44, 141, 188 |
| `core/src/test/kotlin/io/codemyriad/zirmeto/core/format/ZirmetoDocumentSetDefaultTest.kt` | Opus | 43, 44, 71, 94, 119, 131 |
| `core/src/test/kotlin/io/codemyriad/zirmeto/core/format/ZirmetoDocumentTest.kt` | Opus | 79, 106, 110, 113, 121, 122, 147, 155, 157, 158, 173, 192, 194, 232, 237, 265, 266, 267, 268, 285 |
| `core/src/test/kotlin/io/codemyriad/zirmeto/core/library/SearchCatalogTest.kt` | Repo | 13 |
| `core/src/test/kotlin/io/codemyriad/zirmeto/core/llm/HarnessParity.kt` | Repo | 8 |
| `core/src/test/kotlin/io/codemyriad/zirmeto/core/models/ArtifactFetcherCompletionTest.kt` | Dist | 181 |
| `core/src/test/kotlin/io/codemyriad/zirmeto/core/models/ArtifactFetcherTest.kt` | Dist | 412, 419, 556 |
| `core/src/test/kotlin/io/codemyriad/zirmeto/core/models/DistManifestTest.kt` | Dist | 55, 112, 114 |
| `core/src/test/kotlin/io/codemyriad/zirmeto/core/models/ModelCatalogTest.kt` | Dist | 71, 84, 92, 132, 135, 136 |
| `core/src/test/kotlin/io/codemyriad/zirmeto/core/models/RedirectPolicyTest.kt` | Dist | 14, 28, 34, 51, 52, 53, 70, 71, 81, 82, 86, 87 |
| `core/src/test/resources/checkpoint/golden-v1/checkpoint.json` | Base | 1 |
| `core/src/test/resources/interjections/README.md` | Repo | 5, 11, 30, 44 |
| `core/src/test/resources/interjections/README.md` | Opus | 7 |
| `core/src/test/resources/interjections/UPSTREAM.json` | Repo | 2 |
| `core/src/test/resources/interjections/acknowledgment.expected.json` | Repo | 4 |
| `core/src/test/resources/interjections/acknowledgment.words.json` | Opus | 2 |
| `core/src/test/resources/interjections/brief-reply.expected.json` | Repo | 4 |
| `core/src/test/resources/interjections/brief-reply.words.json` | Opus | 2 |
| `core/src/test/resources/interjections/competing.expected.json` | Repo | 4 |
| `core/src/test/resources/interjections/competing.words.json` | Opus | 2 |
| `core/src/test/resources/interjections/monologue.expected.json` | Repo | 4 |
| `core/src/test/resources/interjections/monologue.words.json` | Opus | 2 |
| `core/src/test/resources/interjections/overlapping-turns.expected.json` | Repo | 4 |
| `core/src/test/resources/interjections/overlapping-turns.words.json` | Opus | 2 |
| `core/src/test/resources/interjections/seam-gap.expected.json` | Repo | 4 |
| `core/src/test/resources/interjections/seam-gap.words.json` | Opus | 2 |
| `core/src/test/resources/llm/harness-parity.json` | Repo | 2 |
| `core/src/test/resources/markdown/UPSTREAM.json` | Repo | 2 |
| `core/src/test/resources/model-host/manifest-2026-11-27.json` | Dist | 4, 509, 527, 545, 563, 581, 599, 617, 635, 653, 671, 689, 707, 725, 743, 761, 779, 797, 815, 833, 851, 869, 887, 905, 923, 941, 959, 977, 995, 1013, 1031, 1049, 1067, 1085, 1103, 1121, 1139, 1157, 1175, 1193, 1211, 1229, 1247, 1265, 1283, 1301, 1319 |
| `core/src/test/resources/search/UPSTREAM.json` | Repo | 2 |
| `core/src/test/resources/whistle/fir-48k-16k.json` | Base | 3 |
| `data/src/androidTest/kotlin/io/codemyriad/zirmeto/data/WordCacheDeviceTest.kt` | Opus | 32 |
| `data/src/main/kotlin/io/codemyriad/zirmeto/data/db/Entities.kt` | Opus | 182 |
| `data/src/main/kotlin/io/codemyriad/zirmeto/data/notes/CatalogueRepository.kt` | Opus | 246 |
| `data/src/main/kotlin/io/codemyriad/zirmeto/data/notes/DocumentRepository.kt` | Opus | 846 |
| `data/src/test/kotlin/io/codemyriad/zirmeto/data/db/StartedAtMigrationTest.kt` | Opus | 196, 199 |
| `data/src/test/kotlin/io/codemyriad/zirmeto/data/models/ModelFetcherNetworkTest.kt` | Dist | 151, 201 |
| `data/src/test/kotlin/io/codemyriad/zirmeto/data/notes/CatalogueRebuildTest.kt` | Repo | 288 |
| `data/src/test/kotlin/io/codemyriad/zirmeto/data/notes/DocumentRepositoryTest.kt` | Opus | 148, 261, 576, 709 |
| `data/src/test/kotlin/io/codemyriad/zirmeto/data/notes/ImportRepositoryTest.kt` | Opus | 152 |
| `data/src/test/kotlin/io/codemyriad/zirmeto/data/notes/RecordedTimeMirrorsTest.kt` | Opus | 31, 36 |
| `docs/README.md` | Repo | 21 |
| `docs/architecture.md` | Repo | 49, 1067, 1097, 1098 |
| `docs/architecture.md` | Dist | 62, 801, 802, 804 |
| `docs/architecture.md` | Opus | 310, 378, 633, 738, 1015 |
| `docs/architecture.md` | AAR | 965 |
| `docs/architecture.md` | History | 53 |
| `docs/backup.md` | History | 130 |
| `docs/benchmarks/app-unit-test-jit.md` | Repo | 93 |
| `docs/data-formats.md` | Repo | 171, 200, 297, 299 |
| `docs/data-formats.md` | Opus | 175, 176, 186, 190, 221, 222 |
| `docs/data-formats.md` | Dist | 196 |
| `docs/design/features.md` | Repo | 325 |
| `docs/design/features.md` | Opus | 447 |
| `docs/design/phase2-d1039.md` | UX | 11 |
| `docs/design/phase2-d1048.md` | Repo | 6 |
| `docs/development.md` | Repo | 12, 517, 527, 531 |
| `docs/development.md` | Opus, Repo | 305, 455 |
| `docs/development.md` | Opus | 450, 513, 514, 657 |
| `docs/development.md` | Dist | 532, 636 |
| `docs/local-llm.md` | Repo | 6 |
| `docs/native-runtime.md` | AAR, Dist | 7 |
| `docs/native-runtime.md` | AAR | 21, 60, 97 |
| `docs/notes/2026-10-12-pre-release-0.2.0.md` | Opus | 96, 97, 98 |
| `docs/notes/2026-10-12-pre-release-0.2.0.md` | Repo | 99 |
| `docs/notes/2026-10-12-pre-release-0.2.0.md` | History | 3, 13, 18, 50, 51, 53, 54, 56, 64, 67, 68, 82, 85, 106, 115, 118 |
| `docs/notes/2026-11-04-pre-release-0.4.0.md` | Opus | 71, 72, 73 |
| `docs/notes/2026-11-04-pre-release-0.4.0.md` | Repo | 74 |
| `docs/notes/2026-11-04-pre-release-0.4.0.md` | History | 3, 15, 17, 18, 26, 59, 60, 67, 91 |
| `docs/notes/feasibility.md` | Opus | 9 |
| `docs/notes/feasibility.md` | Repo | 15, 31, 35 |
| `docs/notes/pixel8-results.md` | Opus | 28 |
| `docs/notes/pixel8-results.md` | Repo | 197 |
| `docs/recorder-sync.md` | Bluetooth | 50, 63 |
| `docs/release.md` | Dist | 188 |
| `docs/release.md` | Repo | 199, 200, 201, 204 |
| `docs/release.md` | History | 78, 80, 81, 86, 87, 100, 104, 105, 106, 124, 125, 128, 243 |
| `docs/review/android-ci-d82.md` | Repo | 3, 34, 58, 93, 94, 95, 96 |
| `docs/review/android-flake-api29-heap.md` | Repo | 3 |
| `docs/review/ci-memory-evidence.md` | Repo | 3, 4 |
| `docs/transcript-rendering.md` | Repo | 3 |
| `docs/transcription-parity.md` | Opus | 3 |
| `engine/src/main/kotlin/io/codemyriad/zirmeto/engine/asr/Parakeet.kt` | Repo | 19 |
| `engine/src/test/kotlin/io/codemyriad/zirmeto/engine/cohere/CohereGoldenParityTest.kt` | Repo | 19 |
| `engine/src/test/kotlin/io/codemyriad/zirmeto/engine/cohere/CohereGoldenParityTest.kt` | Opus | 56 |
| `engine/src/test/kotlin/io/codemyriad/zirmeto/engine/job/ModelInstallerTest.kt` | Dist | 59, 194, 200, 224 |
| `engine/src/test/kotlin/io/codemyriad/zirmeto/engine/job/TranscriptionJobTest.kt` | Opus | 768, 795, 797, 806 |
| `fixtures/README.md` | Repo | 11 |
| `native/m2/README.md` | AAR | 14 |
| `scripts/README.md` | Repo | 58 |
| `scripts/check-import-types.py` | UX | 17 |
| `scripts/check-portable-document.mjs` | Repo | 9 |
| `scripts/check-runner-selection.py` | Repo | 56, 65, 139, 140 |
| `scripts/check-screenshot-refresh.py` | Repo | 26 |
| `scripts/check-verbatim.sh` | Base | 47, 56, 57 |
| `scripts/check-verbatim.sh` | Dist | 87 |
| `scripts/ci-models.json` | Dist | 2, 19, 30, 41, 52, 72, 92, 112 |
| `scripts/device-kill-resume.sh` | Repo | 18, 203, 206 |
| `scripts/device-kill-resume.sh` | Opus | 202 |
| `scripts/fetch-ci-models.py` | Dist | 8 |
| `scripts/fetch-diarization-models.py` | Dist | 15 |
| `scripts/generate-brand-colors.py` | UX | 32 |
| `scripts/generate-d96-strings.py` | UX | 41 |
| `scripts/generate-phase1-strings.py` | UX | 85 |
| `scripts/generate-phase2-strings.py` | UX | 96, 150 |
| `scripts/native-dependencies.json` | AAR | 4, 11, 18 |
| `scripts/pr-shots.py` | CI | 2, 23 |
| `tests/ci/test_daily_test_release.py` | Repo | 71, 207, 372, 382, 398, 411, 423, 431, 443 |
| `tests/pr_shots/test_pr_shots.py` | CI | 65 |
| `third_party/zirmeto-ux/UPSTREAM.json` | Repo | 2 |
| `third_party/zirmeto-ux/brand/tokens.json` | UX | 2, 4 |
| `third_party/zirmeto-ux/cohere/strings.json` | UX | 2514, 2528, 2549, 4197, 4482, 4707, 19883, 22628, 22671, 29001, 29035, 35013, 35571, 35759, 35773 |
| `third_party/zirmeto-ux/contract/HARMONY.md` | UX | 126, 128, 253, 264, 267, 276, 294, 305, 307, 385, 435, 474, 486 |
| `third_party/zirmeto-ux/contract/LIBRARY-RULES.md` | UX | 61, 69 |
| `third_party/zirmeto-ux/contract/LOCAL-LLM-TIERS.md` | UX | 3, 46 |
| `third_party/zirmeto-ux/contract/MODELS.md` | UX | 9, 30, 42, 69, 93, 94, 95, 99, 128 |
| `third_party/zirmeto-ux/contract/SEMANTIC-SEARCH.md` | UX | 7 |
| `third_party/zirmeto-ux/contract/STATUS-BADGES.md` | UX | 69 |
| `third_party/zirmeto-ux/contract/TRANSCRIPTION-PARITY.md` | UX | 3, 5, 7, 14, 27, 42, 51, 86, 118, 122, 137, 184, 208, 218, 219, 231, 236, 246, 248, 256 |
| `third_party/zirmeto-ux/contract/import-types.json` | UX | 2, 5 |
| `third_party/zirmeto-ux/contract/local-llm-tiers.json` | UX | 2 |
| `third_party/zirmeto-ux/d112/strings.json` | UX | 2514, 2528, 2549, 4197, 4482, 4707, 19883, 22628, 22671, 29001, 29035, 35013, 35571, 35759, 35773 |
| `third_party/zirmeto-ux/phase2/strings.json` | UX | 2514, 2528, 2549, 4197, 4482, 4707, 19883, 22628, 22671, 29001, 29035, 35013, 35571, 35759, 35773 |
| `third_party/zirmeto-ux/semantic/strings.json` | UX | 2514, 2528, 2549, 4197, 4482, 4707, 19883, 22628, 22671, 29001, 29035, 35013, 35571, 35759, 35773 |
| `third_party/zirmeto-ux/strings.json` | UX | 2514, 2528, 2549, 4197, 4482, 4707, 19883, 22628, 22671, 29001, 29035, 35013, 35571, 35759, 35773 |
| `third_party/zirmeto-ux/strings/strings.json` | UX | 2514, 2528, 2549, 4197, 4482, 4707, 19883, 22628, 22671, 29001, 29035, 35013, 35571, 35759, 35773 |
| `third_party/zirmeto-ux/vectors/head-start/mobile-prefix-checkpoint-vectors.json` | UX | 2, 75, 754 |
| `third_party/zirmeto-ux/vectors/head-start/transcription-mode-vectors.json` | UX | 2 |
| `third_party/zirmeto-ux/vectors/library-vectors/round-trip/marked-moments-passthrough.expected.json` | UX | 42, 98 |
| `third_party/zirmeto-ux/vectors/library-vectors/round-trip/marked-moments.expected.json` | UX | 13, 54, 75 |
| `third_party/zirmeto-ux/vectors/library-vectors/round-trip/marked-moments.md` | UX | 20 |
| `third_party/zirmeto-ux/vectors/semantic-search/README.md` | UX | 5 |
| `third_party/zirmeto-ux/vectors/transcription-parity/README.md` | UX | 3, 9, 11, 13 |
| `third_party/zirmeto-ux/vectors/transcription-parity/cohere-final-v1/italian-final.json` | UX | 14 |
| `third_party/zirmeto-ux/vectors/transcription-parity/cohere-policy-vectors.json` | UX | 2 |
| `third_party/zirmeto-ux/vectors/transcription-parity/formatting-and-language-vectors.json` | UX | 2 |
| `third_party/zirmeto-ux/vectors/transcription-parity/parakeet-policy-vectors.json` | UX | 2 |
| `third_party/zirmeto-ux/vectors/transcription-parity/vad-and-silence-vectors.json` | UX | 2 |
| `third_party/zirmeto-ux/vectors/transcription-parity/whistle-policy-vectors.json` | UX | 2, 7, 46, 115, 142, 237, 312, 394 |
| `third_party/zirmeto-ux/wave5/strings.json` | UX | 2514, 2528, 2549, 4197, 4482, 4707, 19883, 22628, 22671, 29001, 29035, 35013, 35571, 35759, 35773 |
| `tools/asr-eval/README.md` | Opus | 23 |
| `tools/model-host/README.md` | Dist, Repo | 3 |
| `tools/model-host/README.md` | Dist | 9, 10, 23, 25 |
| `ui/src/main/kotlin/io/codemyriad/zirmeto/ui/licenses/LicensesScreen.kt` | Repo | 42 |
| `ui/src/main/kotlin/io/codemyriad/zirmeto/ui/theme/Color.kt` | Repo | 117 |
| `ui/src/test/kotlin/io/codemyriad/zirmeto/ui/theme/BrandTokenSyncTest.kt` | Repo | 24 |
| `ui/src/test/kotlin/io/codemyriad/zirmeto/ui/theme/BrandTokenSyncTest.kt` | UX | 31 |
| `ui/src/test/resources/transfer/UPSTREAM.json` | Repo | 2 |
