#!/usr/bin/env bash
# Download the pinned transcribe.cpp source (MIT, with ggml) and unpack it into .tools/transcribe/source, where the
# Gradle externalNativeBuild compiles libcassini_transcribe.so for arm64-v8a: the runtime of the optional Cohere
# Transcribe 2 Nano model (D-1341). Without it the build still succeeds and the app offers that model as unavailable.
set -euo pipefail
cd "$(dirname "$0")/.."
. scripts/native-common.sh
url=$(pin transcribe.cpp url)
sha=$(pin transcribe.cpp sha256)
work=.tools/transcribe
archive=$work/source.tar.gz
mkdir -p "$work"
if ! printf '%s  %s\n' "$sha" "$archive" | sha256sum --check --status >/dev/null 2>&1; then
    curl --fail --location --retry 3 --silent --show-error "$url" -o "$archive.part"
    printf '%s  %s\n' "$sha" "$archive.part" | sha256sum --check --quiet
    mv "$archive.part" "$archive"
fi
# Unpacked beside its final place and renamed, so an existing source directory is complete; the stamp records the
# archive it came from, so a changed pin unpacks the new source.
stamp=$work/source/.archive-sha256
if [ ! -f "$work/source/include/transcribe.h" ] || [ "$(cat "$stamp" 2>/dev/null)" != "$sha" ]; then
    rm -rf "$work/source" "$work/source.partial"
    mkdir -p "$work/source.partial"
    tar xzf "$archive" -C "$work/source.partial" --strip-components=1
    printf '%s\n' "$sha" > "$work/source.partial/.archive-sha256"
    mv "$work/source.partial" "$work/source"
fi
printf 'transcribe.cpp source ready in %s\n' "$work/source"
