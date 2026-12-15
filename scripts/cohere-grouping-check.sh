#!/usr/bin/env bash
# Host check of the Cohere v2 CTC word grouping that the app's runtime uses (D-1483): print the word texts that the
# transcribe.cpp source in .tools/transcribe/source (patched by scripts/fetch-transcribe-source.sh) aligns for each
# text, with an automatic-language hint, as one JSON array per text. Words without CTC labels are left out, as
# align_row leaves them out. Only the model's tokenizer is read, so any Cohere Transcribe 2 GGUF works; it is not part
# of the repository.
#
#   scripts/cohere-grouping-check.sh <model.gguf> '𠮷野家 English' ...
#
# The rows of core/src/test/resources/asr/cohere-supplementary-han.json come from this check; CohereWordsTest feeds
# them through CohereWords.fromRun. It needs cmake and a C++17 compiler, not the Android NDK.
set -euo pipefail
cd "$(dirname "$0")/.."
[ $# -ge 2 ] || { echo "usage: $0 <model.gguf> <text>..." >&2; exit 2; }
source=$PWD/.tools/transcribe/source
[ -f "$source/src/arch/cohere_v2/text.cpp" ] || ./scripts/fetch-transcribe-source.sh
build=$PWD/.tools/transcribe/grouping-check
mkdir -p "$build"
if [ ! -f "$build/ggml/src/libggml-base.a" ] || [ "$build/ggml/src/libggml-base.a" -ot "$source/.archive-sha256" ]; then
    cmake -S "$source/ggml" -B "$build/ggml" -DCMAKE_BUILD_TYPE=Release -DGGML_NATIVE=OFF -DGGML_OPENMP=OFF \
        -DBUILD_SHARED_LIBS=OFF -DGGML_BUILD_TESTS=OFF -DGGML_BUILD_EXAMPLES=OFF >/dev/null
    cmake --build "$build/ggml" --target ggml-base -j4 >/dev/null
fi
cat > "$build/driver.cpp" <<'CPP'
#include "gguf.h"
#include "text.h"

#include <cstdio>
#include <string>

namespace transcribe {
void log_msg(transcribe_log_level, const char *, ...) {}
}  // namespace transcribe

using namespace transcribe::cohere_v2;

static void json_string(const std::string & s) {
    std::putchar('"');
    for (char c : s) {
        if (c == '"' || c == '\\') {
            std::putchar('\\');
        }
        std::putchar(c);
    }
    std::putchar('"');
}

int main(int argc, char ** argv) {
    gguf_init_params params{ true, nullptr };
    gguf_context *   gguf = gguf_init_from_file(argv[1], params);
    TextProcessor    text;
    if (gguf == nullptr || text.load(gguf) != TRANSCRIBE_OK) {
        std::fprintf(stderr, "cannot read the tokenizer of %s\n", argv[1]);
        return 1;
    }
    for (int a = 2; a < argc; ++a) {
        std::vector<CtcWord> words;
        bool                 label_error = false;
        text.map_to_ctc_labels(argv[a], "auto", words, label_error);
        std::putchar('[');
        bool first = true;
        for (const CtcWord & w : words) {
            if (w.labels.empty()) {
                continue;
            }
            if (!first) {
                std::fputs(", ", stdout);
            }
            first = false;
            json_string(w.text);
        }
        std::puts(label_error ? "]  (label error)" : "]");
    }
    return 0;
}
CPP
c++ -std=c++17 -O1 -I"$source/src/arch/cohere_v2" -I"$source/src" -I"$source/include" -I"$source/ggml/include" \
    "$build/driver.cpp" "$source/src/arch/cohere_v2/text.cpp" "$build/ggml/src/libggml-base.a" -lpthread -lm \
    -o "$build/driver"
"$build/driver" "$@"
