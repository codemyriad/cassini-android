# Measuring Cohere on Android

The CPU implementation lives in [Zirmeto Inference](../third_party/zirmeto-inference/README.md).
The APK still uses the sherpa-onnx AAR for Parakeet Ultra. Cohere uses a separate
session behind the existing `TranscribeNative` interface.

## Paired phone results

These are real AWS Device Farm runs with the same four-thread setting for both
sessions. The reference was the arm64 runtime from `6757ad4`. The candidate
used the shared CPU kernels from `8d1df36`. Both ran the same
Cohere Transcribe 2 Nano Q4_K_M weights, transcribe.cpp 0.6.0 and mixed-script
alignment policy. Each timed pair produced identical UTF-8 words and start
and end times in milliseconds. There were 54 timed pairs in total.

| Device | Android API | CPU path | Pairs per clip | Reference total | Candidate total | Elapsed time saved |
| --- | ---: | --- | ---: | ---: | ---: | ---: |
| Pixel 8 | 35 | ASIMDDP | 8 | 40.30 s | 18.45 s | 54.2% |
| Galaxy A15 5G (SM-A156U1) | 34 | ASIMDDP | 6 | 66.64 s | 29.16 s | 56.2% |
| Galaxy S9+ (SM-G965U) | 26 | Baseline NEON | 4 | 38.82 s | 35.64 s | 8.2% |

Totals sum every timed call on the handset. Compare the two columns within
each row. Rows contain different amounts of audio. The medians below are
milliseconds per clip, shown as reference → shared.

| Device | 2.50 s Clean | 5.64 s Verbatim | 15.84 s Clean |
| --- | ---: | ---: | ---: |
| Pixel 8 | 570 → 270 | 1,145 → 543 | 3,291 → 1,456 |
| Galaxy A15 5G | 1,182 → 528 | 2,558 → 1,135 | 7,350 → 3,188 |
| Galaxy S9+ | 1,001 → 932 | 2,270 → 2,094 | 6,438 → 5,883 |

The opt-in test uses the public Italian parity fixture, its first 40,000
samples and `fixtures/audio/fleurs-it-short.wav`. The three inputs produce
3, 9 and 27 words. Each clip has an untimed warm-up in each session. The
test alternates which session runs first to limit drift. The timer wraps
`run` and `words` and includes JNI copies. Download, integrity checks, model
loading, VAD, language labeling and the rest of the app are outside it.
The two newer devices reported thermal status 0 throughout. The older API
has no thermal status. These runs measure warm inference on three phones.
They do not measure battery use, word error rate or sustained thermal behavior.

## Reproduce the comparison

Run `scripts/setup.sh` first. The model-free check uses the NDK and
`qemu-aarch64` or `qemu-aarch64-static`. It runs the C adapter and compares
the optimized CPU kernels against the baseline. Emulation checks correctness.
Use a real arm64 handset for timing.

```sh
scripts/cohere-cpu-check.sh test
scripts/cohere-cpu-check.sh benchmark
ZIRMETO_APK=app/build/outputs/apk/debug/app-arm64-v8a-debug.apk \
ZIRMETO_TEST_APK=app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk \
scripts/device-smoke.sh \
  --class 'io.codemyriad.zirmeto.CohereInferenceDeviceTest#pairedInference' \
  --arg coherePairs=6 --arg cohereThreads=4 --arg cohereCancel=true
```

The device script runs direct adb instrumentation with `downloadModels=true`.
It can download the public GGUF on the test phone. The decoded 334,728,224-byte
file must have SHA-256 `96685bb54510d43e6cd7c729d02931a232466721cc4de3cec5d5d4f3438bcf81`.
Use a dedicated debug installation. The script keeps app data.

With `cohereCancel=true`, the test runs the longest clip once more on each
session after all timed pairs. It requests cancellation after 35 ms and reports
the actual request time and delay until JNI returned in microseconds. Only
status 13 (aborted) has a `returnAfterUs` measurement. A run that completed
before the abort took effect has status 0. No wall-time threshold gates the test.

Ordinary jobs now signal native cancellation when the coroutine is discarded,
including on Start over. Stop and keep progress still finishes the current
span so it can write a checkpoint. Recording preemption also signals the
native session. Parakeet keeps its existing sherpa-onnx lifecycle.

Add `--arg cohereMeasureChecks=true` to benchmark verification separately.
The `modelChecks` array compares two preflight operations on warm storage.
Each of six iterations times a full `WeightVerification.verifyFileSha256`
of the GGUF followed by a fresh `ModelCheck.require` and `ModelDescriptor.ready`
on the installed revision. On a Pixel 8 (API 35), the medians were 344.49 ms
and 1.31 ms respectively. Both timings exclude downloading, the installer's
checks, opening the native session and recognizing speech.

To isolate the batch path when there is no segment cache, run

```sh
ZIRMETO_MEASURE=1 ./gradlew :engine:testDebugUnitTest --tests '*CohereCacheMeasurementTest' --rerun --info
```

The JVM test processes sixteen eight-second spans with fixed decoder output.
It compares a read-only cache backed by a missing directory to the empty
cache, which skips hashing the samples. It checks equivalent results and
reports nine alternating timing pairs after three warm-ups. A Ryzen 7 5800H
ran the two paths in 12.23 ms and 4.36 ms respectively (median). This
measures sample handling and finalization on the host. It excludes ASR.

`benchmark` builds an extra portable reference into the instrumentation APK
only. A fresh run compares the same JNI and session glue with and without the
optimized kernels. To compare against a particular historical release as
above, retain that revision's reference APK. Keep the fixture and native
method signatures compatible. The candidate is always the application APK.
The test emits `cohere-paired-v1` JSON with microsecond timings, counts and
thermal samples between the handset qualification markers. The Device Farm
qualification script accepts the same test class, `--skip-build`,
`--no-whistle`, `--no-parakeet` and the two `--arg` options.
