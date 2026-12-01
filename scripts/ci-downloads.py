#!/usr/bin/env python3
"""D66: bounded network-only bootstrap; compilation, analysis and tests are never retried."""

import argparse
import datetime
import email.utils
import hashlib
import json
import math
import os
import re
import shutil
import time
import urllib.error
import urllib.request
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
ATTEMPTS = 4
RETRYABLE_STATUS_CODES = frozenset({429, 500, 502, 503, 504})
MAX_RETRY_AFTER = 120
GITHUB_AUTH_PREFIXES = (
    'https://api.github.com/',
    'https://github.com/',
    'https://raw.githubusercontent.com/',
    'https://codeload.github.com/',
)


def _header_value(headers, name):
    if not headers:
        return None
    if hasattr(headers, 'get'):
        value = headers.get(name)
        if value is not None:
            return value
    target = name.lower()
    if hasattr(headers, 'items'):
        for key, value in headers.items():
            if key.lower() == target:
                return value
    return None


def retry_after_seconds(headers, *, now=None):
    raw = _header_value(headers, 'Retry-After')
    if raw is None:
        return None
    text = str(raw).strip()
    if not text:
        return None
    try:
        seconds = float(text)
    except ValueError:
        seconds = None
    if seconds is not None:
        if not math.isfinite(seconds) or seconds < 0:
            return None
        return min(math.ceil(seconds), MAX_RETRY_AFTER)
    try:
        target = email.utils.parsedate_to_datetime(text)
    except (TypeError, ValueError):
        return None
    if target is None:
        return None
    if target.tzinfo is None:
        target = target.replace(tzinfo=datetime.timezone.utc)
    current = now() if now is not None else datetime.datetime.now(datetime.timezone.utc)
    if current.tzinfo is None:
        current = current.replace(tzinfo=datetime.timezone.utc)
    delta = math.ceil((target - current).total_seconds())
    return max(0, min(delta, MAX_RETRY_AFTER))


def network(operation, *, wait=time.sleep, now=None):
    for attempt in range(1, ATTEMPTS + 1):
        retry_after = None
        try:
            return operation()
        except urllib.error.HTTPError as error:
            if error.code not in RETRYABLE_STATUS_CODES or attempt == ATTEMPTS:
                raise
            retry_after = retry_after_seconds(error.headers, now=now)
        except (urllib.error.URLError, TimeoutError, ConnectionError):
            if attempt == ATTEMPTS:
                raise
        delay = retry_after if retry_after is not None else 15 * 2 ** (attempt - 1)
        print(f'D66 API download retry {attempt}/{ATTEMPTS - 1} after {delay}s', flush=True)
        wait(delay)


def sha(path):
    digest = hashlib.sha256()
    with path.open('rb') as source:
        while block := source.read(65536):
            digest.update(block)
    return digest.hexdigest()


def github_token():
    return os.environ.get('CASSINI_GITHUB_TOKEN') or os.environ.get('GITHUB_TOKEN')


def github_request(url, accept=None):
    headers = {'Accept': accept} if accept else {}
    request = urllib.request.Request(url, headers=headers)
    token = github_token()
    if token and url.startswith(GITHUB_AUTH_PREFIXES):
        # urllib deliberately omits these headers on redirected requests to the asset CDN.
        request.add_unredirected_header('Authorization', 'Bearer ' + token)
    return request


def request_for_url(url):
    if github_token() and url.startswith(GITHUB_AUTH_PREFIXES):
        return github_request(url)
    return url


def github_asset(repo, tag, name, target, checksum, *, size=None):
    if target.exists():
        if sha(target) != checksum:
            raise ValueError('Cached API download SHA-256 mismatch')
        return
    metadata_url = f'https://api.github.com/repos/{repo}/releases/tags/{tag}'

    def metadata():
        request = github_request(metadata_url, 'application/vnd.github+json')
        with urllib.request.urlopen(request, timeout=60) as response:
            return json.loads(response.read(2 * 1024 * 1024))

    release = network(metadata)
    asset, = [item for item in release['assets'] if item['name'] == name]
    if asset.get('digest') not in {None, 'sha256:' + checksum}:
        raise ValueError('Release metadata differs from the committed SHA-256 pin')
    api_url = f'https://api.github.com/repos/{repo}/releases/assets/{int(asset["id"])}?download=1'
    target.parent.mkdir(parents=True, exist_ok=True)
    partial = target.with_name(target.name + f'.{os.getpid()}.part')

    def download():
        request = github_request(api_url, 'application/octet-stream')
        count = 0
        with urllib.request.urlopen(request, timeout=60) as response, partial.open('wb') as output:
            while block := response.read(65536):
                count += len(block)
                if count > (size if size is not None else 512 * 1024 * 1024):
                    raise ValueError('API download exceeds pinned size or distribution bound')
                output.write(block)
        if (size is not None and count != size) or sha(partial) != checksum:
            raise ValueError('API download size/SHA-256 mismatch')
        partial.replace(target)

    print(f'D66 fetching pinned {repo}/{tag}/{name} through the official release API', flush=True)
    try:
        network(download)
    finally:
        partial.unlink(missing_ok=True)


def base36(number):
    result = ''
    while number:
        number, digit = divmod(number, 36)
        result = '0123456789abcdefghijklmnopqrstuvwxyz'[digit] + result
    return result or '0'


def read_properties(path):
    properties = {}
    for line in path.read_text().splitlines():
        key, separator, value = line.partition('=')
        if separator:
            properties[key] = value.replace('\\:', ':')
    return properties


def validate_layout(properties):
    for key in ['distributionBase', 'zipStoreBase']:
        if properties[key] != 'GRADLE_USER_HOME':
            raise ValueError('Unsupported wrapper distribution/cache layout')
    for key in ['distributionPath', 'zipStorePath']:
        if properties[key] != 'wrapper/dists':
            raise ValueError('Unsupported wrapper distribution/cache layout')


def gradle_info(kind='project'):
    if kind == 'native':
        pin = input_pin('nativeGradle')
        name, version, checksum, url, tag = (pin[key] for key in ['name', 'version', 'sha256', 'url', 'tag'])
    else:
        properties = read_properties(ROOT / 'gradle/wrapper/gradle-wrapper.properties')
        validate_layout(properties)
        url = properties['distributionUrl']
        match = re.fullmatch(
            r'https://(?:services|downloads)\.gradle\.org/distributions/(gradle-([0-9.]+)-bin)\.zip', url,
        )
        if not match:
            raise ValueError('Unsupported wrapper distribution/cache layout')
        name, version = match.groups()
        tag = 'v' + version
        checksum = properties.get('distributionSha256Sum', '')
    if not re.fullmatch('[0-9a-f]{64}', checksum):
        raise ValueError('A committed Gradle distribution SHA-256 pin is required')
    # One exact key; no restore-prefix fallback to a different distribution or checksum.
    cache = Path(os.environ.get('CASSINI_CI_DOWNLOAD_CACHE', ROOT / '.tools/ci-download-cache'))
    return dict(name=name, version=version, checksum=checksum, url=url, tag=tag,
                cache_key=f'cassini-gradle-zip-v1-{version}-{checksum}', archive=cache / (name + '.zip'))


def gradle_output(kind='project'):
    info = gradle_info(kind)
    with Path(os.environ['GITHUB_OUTPUT']).open('a') as output:
        for key, value in {'key': info['cache_key'], 'path': info['archive']}.items():
            output.write(f'{key}={value}\n')


def prepare_gradle(kind='project'):
    info = gradle_info(kind)
    archive = info['archive']
    # Verifies restored ZIPs even when setup-gradle also restored an installed wrapper distribution.
    github_asset('gradle/gradle-distributions', info['tag'], archive.name, archive, info['checksum'])
    home = Path(os.environ.get('GRADLE_USER_HOME', Path.home() / '.gradle'))
    # MD5/base36 is Gradle PathAssembler's URL directory key, not an integrity check.
    key = base36(int(hashlib.md5(info['url'].encode(), usedforsecurity=False).hexdigest(), 16))
    target = home / 'wrapper/dists' / info['name'] / key / archive.name
    target.parent.mkdir(parents=True, exist_ok=True)
    if target.exists():
        if sha(target) != info['checksum']:
            raise ValueError('Existing wrapper ZIP SHA-256 mismatch')
    else:
        partial = target.with_name(target.name + f'.{os.getpid()}.part')
        try:
            shutil.copyfile(archive, partial)
            if sha(partial) != info['checksum']:
                raise ValueError('Staged wrapper ZIP SHA-256 mismatch')
            partial.replace(target)
        finally:
            partial.unlink(missing_ok=True)
    print(f'Verified Gradle ZIP staged in wrapper cache: {info["checksum"]}', flush=True)


def unpack_native(archive, output):
    with zipfile.ZipFile(archive) as source:
        required = {'jni/arm64-v8a/libonnxruntime.so', 'jni/x86_64/libonnxruntime.so', 'headers/onnxruntime_c_api.h'}
        if not required.issubset(source.namelist()):
            raise ValueError('Pinned ORT archive lacks required headers or ABIs')
        for member in source.infolist():
            path = Path(member.filename)
            selected = member.filename.startswith(('headers/', 'jni/arm64-v8a/', 'jni/x86_64/'))
            if not selected or member.is_dir():
                continue
            if path.is_absolute() or '..' in path.parts:
                raise ValueError('Unsafe ORT archive path')
            target = output / path
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(source.read(member))


def input_pin(name):
    return json.loads((ROOT / 'scripts/ci-download-pins.json').read_text())[name]


def pinned_file(pin, target, *, wait=time.sleep):
    if target.exists():
        if sha(target) != pin['sha256']:
            raise ValueError('Cached pinned input SHA-256 mismatch')
        return
    urls = [pin['url'], *pin.get('mirrors', ())]
    body = None
    for index, url in enumerate(urls):
        def fetch(current=url):
            with urllib.request.urlopen(request_for_url(current), timeout=60) as response:
                return response.read(pin.get('size', 512 * 1024 * 1024) + 1)

        try:
            body = network(fetch, wait=wait)
            break
        except (urllib.error.URLError, TimeoutError, ConnectionError) as error:
            if index == len(urls) - 1:
                raise
            print(f'D66 pinned download fallback from {url} ({error}) to {urls[index + 1]}', flush=True)
    if ((pin.get('size') is not None and len(body) != pin['size'])
            or len(body) > 512 * 1024 * 1024 or hashlib.sha256(body).hexdigest() != pin['sha256']):
        raise ValueError('Pinned input size/SHA-256 mismatch')
    target.parent.mkdir(parents=True, exist_ok=True)
    partial = target.with_name(target.name + f'.{os.getpid()}.part')
    try:
        partial.write_bytes(body)
        partial.replace(target)
    finally:
        partial.unlink(missing_ok=True)


def prepare_detekt():
    pin = input_pin('kotlinCompiler')
    target = (ROOT / '.tools/ci-maven' / pin['group'].replace('.', '/') / pin['artifact']
              / pin['version'] / pin['name'])
    github_asset(pin['repo'], pin['tag'], pin['name'], target, pin['sha256'], size=pin['size'])
    # Publish metadata last, after the pinned JAR and POM are both verified.
    pinned_file(pin['pom'], target.with_suffix('.pom'))


def prepare_native(output):
    pin = input_pin('ort')
    archive = output.parent / pin['name']
    github_asset(pin['repo'], pin['tag'], pin['name'], archive, pin['sha256'], size=pin['size'])
    unpack_native(archive, output)
    sources = output.parent / 'cmake-inputs'
    for source in [input_pin('kissfft'), *input_pin('nativeNestedSources')]:
        pinned_file(source, sources / source['name'])
    # The pinned upstream CMake declarations support these local filenames.
    names = {'json', 'kaldi-native-fbank', 'kaldi-decoder', 'openfst', 'simple-sentencepiece', 'hclust-cpp'}
    for pin in json.loads((ROOT / 'scripts/native-dependencies.json').read_text()):
        if pin['name'] not in names:
            continue
        match = re.fullmatch(r'https://github.com/([^/]+/[^/]+)/archive/(.+)\.tar\.gz', pin['url'])
        if not match:
            raise ValueError('Unexpected pinned native source URL')
        repo, ref = match.groups()
        source = dict(url=f'https://codeload.github.com/{repo}/tar.gz/{ref}', sha256=pin['sha256'])
        filename = pin['name'] + '-' + pin['version'].removeprefix('v') + '.tar.gz'
        pinned_file(source, sources / filename)


def pin_native_wrapper(path):
    pin = input_pin('nativeGradle')
    properties = read_properties(path)
    validate_layout(properties)
    if properties['distributionUrl'] != pin['url']:
        raise ValueError('Upstream wrapper differs from the pinned source distribution')
    existing = properties.get('distributionSha256Sum')
    if existing is not None and existing != pin['sha256']:
        raise ValueError('Upstream wrapper checksum differs from the committed pin')
    if existing is None:
        with path.open('a') as output:
            output.write('\ndistributionSha256Sum=' + pin['sha256'] + '\n')


def prepare_actionlint():
    version = os.environ['ACTIONLINT_VERSION']
    checksum = os.environ['ACTIONLINT_SHA256']
    if not re.fullmatch(r'[0-9]+\.[0-9]+\.[0-9]+', version) or not re.fullmatch('[0-9a-f]{64}', checksum):
        raise ValueError('Committed actionlint version and SHA-256 pin are required')
    name = f'actionlint_{version}_linux_amd64.tar.gz'
    github_asset('rhysd/actionlint', 'v' + version, name, Path(os.environ['RUNNER_TEMP']) / name, checksum)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('stage', choices=['gradle-key', 'gradle', 'detekt', 'native', 'native-wrapper', 'actionlint'])
    parser.add_argument('--output', type=Path)
    parser.add_argument('--kind', choices=['project', 'native'], default='project')
    args = parser.parse_args()
    if args.stage == 'actionlint':
        prepare_actionlint()
    elif args.stage == 'native-wrapper':
        if args.output is None:
            parser.error('native-wrapper requires --output pointing to the upstream properties')
        pin_native_wrapper(args.output)
    elif args.stage == 'native':
        if args.output is None:
            parser.error('native requires --output')
        prepare_native(args.output)
    elif args.stage == 'gradle-key':
        gradle_output(args.kind)
    elif args.stage == 'gradle':
        prepare_gradle(args.kind)
    else:
        prepare_detekt()


if __name__ == '__main__':
    main()
