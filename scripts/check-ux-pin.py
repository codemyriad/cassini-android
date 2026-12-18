#!/usr/bin/env python3
"""Check every vendored Phase 1 contract input against its recorded byte pin."""
import hashlib
import json
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
VENDOR = Path('third_party/zirmeto-ux')
# Phase 2 inputs pinned at their own zirmeto-ux commit. Each must name that commit explicitly; every other input
# shares the bundle commit. phase2/strings.json carries L-67 phone nouns (D-1048).
# wave5/strings.json (D-975) carries the D98 first-run hero and privacy-line copy;
# contract/import-types.json (D-1030) has its own contract pin. The bundle itself moved for L-10 (D-1035).
# vectors/head-start/* (D-1119 / D-1124) carry the D109 head-start transcription
# policy and mobile prefix checkpoint vectors.
# d112/strings.json (D-1168) carries the D112 Background voices and speaker row copy (zirmeto-ux D-1171).
# cohere/strings.json (D-1341) carries the draft Cohere Transcribe 2 Nano model row copy (zirmeto-ux D-1287, D-1338).
OWN_COMMIT = {
    'brand/tokens.json',  # D-1551 warm neutrals
    'strings/strings.json',  # D123 local summaries (D-1491)
    'd112/strings.json',
    'cohere/strings.json',
    'vectors/whistle/pipeline-resampled-16k.f32',
    'contract/library-v2/MAPPING.md',
    'semantic/strings.json',
    'contract/MODELS.md',
    'wave5/strings.json',
    'contract/import-types.json',
    'phase2/strings.json',
    'vectors/head-start/transcription-mode-vectors.json',
    'vectors/head-start/mobile-prefix-checkpoint-vectors.json',
    # D112 (L-87, D-1164): the Set date and time round-trip vectors of D-1171.
    'vectors/library-vectors/round-trip/user-started-at.opus',
    'vectors/library-vectors/round-trip/user-started-at.expected.json',
    'vectors/library-vectors/round-trip/legacy-import-time-date.opus',
    'vectors/library-vectors/round-trip/legacy-import-time-date.expected.json',
}
# D-1357: the D-1353 cross-app transcription parity contract vectors (TranscriptionParityVectorTest and the Cohere
# golden tests), replacing the ad-hoc third_party/zirmeto-gnome/cohere-final-v1 pin, and the contract they pin.
OWN_COMMIT |= {'contract/TRANSCRIPTION-PARITY.md'} | {
    f'vectors/transcription-parity/{name}' for name in (
        'README.md', 'SHA256SUMS', 'cohere-policy-vectors.json', 'formatting-and-language-vectors.json',
        'parakeet-policy-vectors.json', 'vad-and-silence-vectors.json', 'whistle-policy-vectors.json',
        'cohere-final-v1/policy.json', 'cohere-final-v1/italian.wav', 'cohere-final-v1/italian-final.json',
    )
}

# D-1382: the D119 semantic passage search contract and its offline vectors (SemanticSearchVectorTest), pinned at the
# zirmeto-ux D-1378 merge.
OWN_COMMIT |= {'contract/SEMANTIC-SEARCH.md'} | {
    f'vectors/semantic-search/{name}' for name in ('README.md', 'SHA256SUMS', 'cases.json', 'verify.py')
}


# D-1461: the Wave 0 local LLM tier catalog and harness contract (LocalLlmTiersTest, the bundled :core resource), pinned
# at the zirmeto-ux #121 merge.
OWN_COMMIT |= {'contract/LOCAL-LLM-TIERS.md', 'contract/local-llm-tiers.json'}

def check(root):
    pin = json.loads((root / VENDOR / 'UPSTREAM.json').read_text())
    if not re.fullmatch(r'[0-9a-f]{40}', pin['commit']):
        raise ValueError('Invalid UX commit')
    required = {"brand/tokens.json", "strings.json",
                "vectors/states/states-vectors.json", "contract/STATUS-BADGES.md", "contract/HARMONY.md"}
    if not required <= pin["files"].keys():
        raise ValueError("Required Phase 1 pin missing")
    for name, entry in pin['files'].items():
        if Path(name).is_absolute() or '..' in Path(name).parts:
            raise ValueError('Unsafe vendor path')
        if name in OWN_COMMIT:
            if not re.fullmatch(r'[0-9a-f]{40}', entry.get('commit', '')):
                raise ValueError(f'Separately pinned input needs its own commit: {name}')
        elif entry.get('commit', pin['commit']) != pin['commit']:
            raise ValueError('Phase 1 inputs must share one commit')
        raw = (root / VENDOR / name).read_bytes()
        if hashlib.sha256(raw).hexdigest() != entry['sha256']:
            raise ValueError(f'Vendored bytes drifted: {name}')


if __name__ == '__main__':
    check(ROOT)
