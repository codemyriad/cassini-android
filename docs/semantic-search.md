# Semantic passage search (D119)

This document describes how Android implements cassini-ux [`contract/SEMANTIC-SEARCH.md`](../third_party/cassini-ux/contract/SEMANTIC-SEARCH.md) (D119, D-1382). The D119.1 contract, model pins and offline vectors are vendored in `third_party/cassini-ux/`. `third_party/cassini-ux/UPSTREAM.json` pins each file, and `scripts/check-ux-pin.py` checks the pins in CI.

## Where the code is

- `:core` `io.codemyriad.cassini.core.search`: the platform-free recipe. `PassageChunker` is the `turn-1` chunker, `EmbeddingRecipe` holds the r2 prompts, the 256d int8 codes and the exact cosine, `EmbedKey` is the cache key, and `HybridSearch` does filtering and k = 60 reciprocal rank fusion with exact rational scores. `SpeakerMergeReplay` replays D24 `speakerMerges`. `SemanticSearchVectorTest` runs every case of `vectors/semantic-search/cases.json`, and CI also runs the vendored `verify.py`.
- `:data` `io.codemyriad.cassini.data.search`: `PassageIndex` is the derived cache, and `PassageSearch` provides `refresh` and `searchPassages(query, speaker?, dateFrom?, dateTo?, recordingId?)`.
- `:app` `PassageIndexing`: the background indexing loop that `AppGraph` starts in the app process.

## Android-specific choices

- **Source transcript and merges.** Android records a speaker merge as a new MERGED variant derived from the previous one. `SpeakerMerges.apply` keeps the words in the same order. Passages come from the TRANSCRIBED variant at the end of the selected variant's `derivedFrom` chain, so boundaries, original speaker IDs and word positions stay anchored to the transcript. At query time, the selected variant's words give each original speaker its current ID (pairing equal word indices). Undo means selecting an earlier variant. Merges and undo take effect on the next query without re-indexing. The background flags of the selected variant's speakers, Trash and the recorded date (`recordingTime()`, as the Library date filter uses it) are also read per query.
- **Payload digest.** `payloadSHA256` is the SHA-256 of the source variant's cached words (original speaker, start, end and verbatim text, length-prefixed, in flat order). Room's word cache is derived from the document in the same transaction as its signature. The digest changes exactly when words, speaker IDs or timing change. A new title or signature alone only updates the stored source signature.
- **Lexical engine.** The lexical list uses the same FTS4 `unicode61 remove_diacritics=1` tokenizer and `SearchQuery.fts` rules as the Library search, on one row per passage. Relevance is Okapi BM25 (k1 = 1.2, b = 0.75) computed from `matchinfo(..., 'pcnalx')`. Android's framework SQLite does not guarantee FTS5, so the index uses FTS4.
- **Storage.** The index is `cacheDir/search/passages.db` (`AppPaths.searchIndex`). It is private app storage, excluded from every backup rule and outside the notes and their `.opus` documents. A file with another schema, or one that fails to open or query, is deleted and rebuilt from the catalogue. Passages are published per recording in one transaction, and a recording's complete vector set is published in another. Both check that the note still has the document the rows came from. Search serves only generations whose source signature matches the current document and source variant. Dense codes are compared only when their EmbedKey matches the installed model.
- **Indexing.** The app has no WorkManager. `PassageIndexing` refreshes the index when a note's document, selection or Trash state changes (`passageVersionsFlow`, after 2 s of quiet), and again when a block clears. Inference runs only while `InferenceGuard` allows it: no transcription, diarization, model download or recording is running, memory is not low, and the thermal state is below `THERMAL_STATUS_SEVERE`. The guard is checked before every passage. When it fails, the session is released and the refresh returns `SUSPENDED`. Inference is serialized (batch size one) between indexing and queries.

## Download and inference

Settings › Speakers › On-device models offers the shared `embeddinggemma-2-text-int8` bundle. Downloading it is optional. Cassini verifies all three compressed and decoded files before publishing the installation marker. The row shows progress, supports cancel and asks for confirmation before removal.

The app uses SentencePiece BPE and the bundled CPU ONNX Runtime. One call encodes one sequence with an all-ones attention mask and empty image, video and audio feature matrices. The graph opens by filename beside its external weights. The r2 recipe quantizes its `sentence_embedding` output. Speech jobs acquire their model lease and drain the embedding session before running.

Library Search shows the best ranked passage per recording, followed by any remaining word or title matches. Removing the bundle restores ordinary Library search. Passage indexing observes installation and removal as well as transcript changes.
