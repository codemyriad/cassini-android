# Shared UX inputs

The upstream repository, revision and byte digests are recorded in [UPSTREAM.json](UPSTREAM.json).
D-1551 pins the brand tokens to `ccae1d24579680fada07497f77f8017c1a8d01f0`.
D-1317 pins the D124 catalog, mobile checkpoints, identity recordings
and shared contracts to `aa6a1aa4d63e3b8b57ec3a4fe08fdee4a312c5e7`. D-1614 updates the
D112 speaker catalog to `d7793a3e1256299f0eec66ed68578253ed6e5bf5` for the
draft and saved speaker captions. Keep upstream keys
stable and translate resource identifiers in the generators. Run
`python3 -I scripts/check-ux-pin.py` and the string and brand generators with
`--check` after updating.

Two independent engine contracts retain their own revisions.

* Transcription parity uses `0c0b938f4eaaab048b07dd9f29fbde0dd6b5332b`.
  Later revisions retired the three Cohere final fixtures under D-1390. Move the
  contract and all checksummed inputs with the Android engine change.
* The local LLM hardware catalog uses `60778129f138a148c622dc8569ca57b2a0ff8f00`.
  D-1475 changes model names, disk budgets and KV cache policies. Update it with
  the matching tier selection logic and tests.
