"""Only transient bootstrap downloads may repeat; failures of analysis/tests remain failures."""

import datetime
import hashlib
import importlib.util
import io
import json
import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest.mock import Mock, patch

SPEC = importlib.util.spec_from_file_location(
    'downloads', Path(__file__).resolve().parents[2] / 'scripts/ci-downloads.py',
)
DOWNLOADS = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(DOWNLOADS)

WHISTLE_SPEC = importlib.util.spec_from_file_location(
    'whistle_runtime', Path(__file__).resolve().parents[2] / 'scripts/build-whistle-runtime.py',
)
WHISTLE = importlib.util.module_from_spec(WHISTLE_SPEC)
WHISTLE_SPEC.loader.exec_module(WHISTLE)


class DownloadTests(unittest.TestCase):
    def test_cli_rejects_builds_tests_and_analysis_commands(self):
        for stage in ['build', 'test', 'ciTest', ':core:test']:
            result = subprocess.run(
                [sys.executable, str(Path(DOWNLOADS.__file__)), stage],
                text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, check=False,
            )
            self.assertEqual(result.returncode, 2)
            self.assertIn('invalid choice', result.stdout)

    def test_api_504_recovers_but_403_is_not_retried(self):
        error = DOWNLOADS.urllib.error.HTTPError('https://api.github.com', 504, 'gateway', {}, None)
        operation = Mock(side_effect=[error, b'good'])
        wait = Mock()
        self.assertEqual(DOWNLOADS.network(operation, wait=wait), b'good')
        wait.assert_called_once_with(15)
        error = DOWNLOADS.urllib.error.HTTPError('https://api.github.com', 403, 'forbidden', {}, None)
        operation = Mock(side_effect=error)
        with self.assertRaises(DOWNLOADS.urllib.error.HTTPError):
            DOWNLOADS.network(operation, wait=wait)
        operation.assert_called_once()

    def test_urlerror_socket_reset_recovers_within_cap(self):
        reset = DOWNLOADS.urllib.error.URLError(ConnectionResetError('reset by peer'))
        operation = Mock(side_effect=[reset, b'good'])
        wait = Mock()
        self.assertEqual(DOWNLOADS.network(operation, wait=wait), b'good')
        wait.assert_called_once_with(15)

    def test_persistent_api_failure_stops_at_cap_and_stays_failed(self):
        error = DOWNLOADS.urllib.error.HTTPError('https://api.github.com', 504, 'gateway', {}, None)
        operation = Mock(side_effect=error)
        wait = Mock()
        with patch('builtins.print') as log, self.assertRaises(DOWNLOADS.urllib.error.HTTPError):
            DOWNLOADS.network(operation, wait=wait)
        self.assertEqual(operation.call_count, 4)
        self.assertEqual([call.args[0] for call in wait.call_args_list], [15, 30, 60])
        self.assertEqual(log.call_count, 3)

    def test_job_token_is_never_forwarded_to_redirected_assets(self):
        with patch.dict(DOWNLOADS.os.environ, CASSINI_GITHUB_TOKEN='test-job-token'):
            request = DOWNLOADS.github_request('https://api.github.com/repos/vendor/repo', 'application/octet-stream')
            self.assertEqual(request.get_header('Authorization'), 'Bearer test-job-token')
            self.assertNotIn('Authorization', request.headers)
            redirected = DOWNLOADS.urllib.request.HTTPRedirectHandler().redirect_request(
                request, None, 302, 'redirect', {}, 'https://release-assets.githubusercontent.com/asset.zip',
            )
            self.assertIsNone(redirected.get_header('Authorization'))
            external = DOWNLOADS.github_request('https://example.invalid/asset.zip', 'application/octet-stream')
            self.assertIsNone(external.get_header('Authorization'))

    def test_actionlint_download_keeps_existing_workflow_pin(self):
        with tempfile.TemporaryDirectory() as tmp:
            with patch.dict(DOWNLOADS.os.environ, ACTIONLINT_VERSION='1.7.12', ACTIONLINT_SHA256='a' * 64,
                            RUNNER_TEMP=tmp):
                with patch.object(DOWNLOADS, 'github_asset') as fetch:
                    DOWNLOADS.prepare_actionlint()
            self.assertEqual(fetch.call_args.args[:3], ('rhysd/actionlint', 'v1.7.12',
                                                       'actionlint_1.7.12_linux_amd64.tar.gz'))
            self.assertEqual(fetch.call_args.args[4], 'a' * 64)

    def native_archive(self, path, extra=None):
        entries = {
            'headers/onnxruntime_c_api.h': b'header',
            'jni/arm64-v8a/libonnxruntime.so': b'arm',
            'jni/x86_64/libonnxruntime.so': b'x86',
            'jni/armeabi-v7a/libonnxruntime.so': b'excluded',
        }
        with zipfile.ZipFile(path, 'w') as archive:
            for name, body in {**entries, **(extra or {})}.items():
                archive.writestr(name, body)
        return entries

    def test_native_extracts_only_headers_and_supported_abis_idempotently(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            entries = self.native_archive(root / 'ort.zip')
            DOWNLOADS.unpack_native(root / 'ort.zip', root / 'out')
            DOWNLOADS.unpack_native(root / 'ort.zip', root / 'out')
            for name, body in entries.items():
                if 'armeabi-v7a' in name:
                    self.assertFalse((root / 'out' / name).exists())
                else:
                    self.assertEqual((root / 'out' / name).read_bytes(), body)

    def test_native_archive_cannot_escape_output(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.native_archive(root / 'ort.zip', {'headers/../../escape': b'bad'})
            with self.assertRaises(ValueError):
                DOWNLOADS.unpack_native(root / 'ort.zip', root / 'out')
            self.assertFalse((root / 'escape').exists())

    def test_api_download_uses_binary_endpoint_and_committed_hash(self):
        for valid in [True, False]:
            with tempfile.TemporaryDirectory() as tmp, self.subTest(valid=valid):
                target = Path(tmp) / 'input.zip'
                digest = hashlib.sha256(b'good').hexdigest()
                metadata = {'assets': [{'id': 123, 'name': 'input.zip', 'digest': 'sha256:' + digest}]}
                responses = [io.BytesIO(json.dumps(metadata).encode()), io.BytesIO(b'good' if valid else b'evil')]
                with patch.object(DOWNLOADS.urllib.request, 'urlopen', side_effect=responses) as fetch:
                    if valid:
                        DOWNLOADS.github_asset('official/repo', 'v1', 'input.zip', target, digest)
                        DOWNLOADS.github_asset('official/repo', 'v1', 'input.zip', target, digest)
                        self.assertEqual(target.read_bytes(), b'good')
                    else:
                        with self.assertRaises(ValueError):
                            DOWNLOADS.github_asset('official/repo', 'v1', 'input.zip', target, digest)
                        self.assertFalse(target.exists())
                        self.assertFalse(list(target.parent.glob('*.part')))
                    self.assertEqual(fetch.call_count, 2)
                    request = fetch.call_args_list[1].args[0]
                    self.assertEqual(request.get_header('Accept'), 'application/octet-stream')
                    self.assertEqual(request.full_url, 'https://api.github.com/repos/official/repo/releases/assets/123?download=1')

    def test_corrupt_cached_input_is_refused_without_network(self):
        with tempfile.TemporaryDirectory() as tmp:
            target = Path(tmp) / 'input.zip'
            target.write_bytes(b'corrupt')
            with patch.object(DOWNLOADS.urllib.request, 'urlopen') as fetch, self.assertRaises(ValueError):
                DOWNLOADS.github_asset('official/repo', 'v1', 'input.zip', target, '0' * 64)
            fetch.assert_not_called()

    def test_detekt_prefetch_preserves_published_module_and_metadata(self):
        pin = DOWNLOADS.input_pin('kotlinCompiler')
        with patch.object(DOWNLOADS, 'github_asset') as fetch, patch.object(DOWNLOADS, 'pinned_file') as pom:
            DOWNLOADS.prepare_detekt()
        target = fetch.call_args.args[3]
        expected = DOWNLOADS.ROOT / '.tools/ci-maven/org/jetbrains/kotlin/kotlin-compiler-embeddable/2.0.21'
        self.assertEqual(target, expected / pin['name'])
        self.assertEqual(fetch.call_args.args[4], pin['sha256'])
        self.assertEqual(fetch.call_args.kwargs['size'], 58272093)
        pom.assert_called_once_with(pin['pom'], target.with_suffix('.pom'))

    def test_changed_pom_is_refused_before_repository_publication(self):
        with tempfile.TemporaryDirectory() as tmp:
            target = Path(tmp) / 'compiler.pom'
            pin = dict(url='https://example.invalid/compiler.pom', size=4,
                       sha256=hashlib.sha256(b'good').hexdigest())
            with patch.object(DOWNLOADS.urllib.request, 'urlopen', return_value=io.BytesIO(b'evil')):
                with self.assertRaises(ValueError):
                    DOWNLOADS.pinned_file(pin, target)
            self.assertFalse(target.exists())

    def test_pinned_file_falls_back_to_mirror_on_edge_404_and_still_verifies_hash(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            body = b'<project/>'
            digest = hashlib.sha256(body).hexdigest()
            pin = dict(
                url='https://repo.maven.apache.org/maven2/compiler.pom',
                mirrors=['https://maven-central.storage-download.googleapis.com/maven2/compiler.pom'],
                size=len(body),
                sha256=digest,
            )
            edge_404 = DOWNLOADS.urllib.error.HTTPError(pin['url'], 404, 'Not Found', {}, None)
            wait = Mock()
            with patch.object(DOWNLOADS.urllib.request, 'urlopen', side_effect=[edge_404, io.BytesIO(body)]) as fetch:
                DOWNLOADS.pinned_file(pin, root / 'compiler.pom', wait=wait)
            self.assertEqual((root / 'compiler.pom').read_bytes(), body)
            self.assertEqual([call.args[0] for call in fetch.call_args_list], [pin['url'], pin['mirrors'][0]])
            wait.assert_not_called()

            # Tampered mirror bytes are still refused before publication.
            tampered = root / 'tampered.pom'
            with patch.object(DOWNLOADS.urllib.request, 'urlopen', side_effect=[edge_404, io.BytesIO(b'tampered!!')]):
                with self.assertRaises(ValueError):
                    DOWNLOADS.pinned_file(pin, tampered, wait=wait)
            self.assertFalse(tampered.exists())

            # When all mirrors fail, the final error surfaces.
            missing = root / 'missing.pom'
            mirror_404 = DOWNLOADS.urllib.error.HTTPError(pin['mirrors'][0], 404, 'Not Found', {}, None)
            with patch.object(DOWNLOADS.urllib.request, 'urlopen', side_effect=[edge_404, mirror_404]):
                with self.assertRaises(DOWNLOADS.urllib.error.HTTPError):
                    DOWNLOADS.pinned_file(pin, missing, wait=wait)
            self.assertFalse(missing.exists())

    def test_pinned_source_reuses_verified_file_without_network(self):
        with tempfile.TemporaryDirectory() as tmp:
            target = Path(tmp) / 'source.zip'
            target.write_bytes(b'original archive')
            pin = dict(url='https://example.invalid/source.zip', size=16,
                       sha256=hashlib.sha256(b'original archive').hexdigest())
            with patch.object(DOWNLOADS.urllib.request, 'urlopen', side_effect=AssertionError('offline')):
                DOWNLOADS.pinned_file(pin, target)
            self.assertEqual(target.read_bytes(), b'original archive')

    def test_gradle_info_is_keyed_by_committed_wrapper_checksum(self):
        info = DOWNLOADS.gradle_info()
        properties = DOWNLOADS.read_properties(DOWNLOADS.ROOT / 'gradle/wrapper/gradle-wrapper.properties')
        self.assertEqual(info['checksum'], properties['distributionSha256Sum'])
        self.assertEqual(info['cache_key'], f"cassini-gradle-zip-v1-{info['version']}-{info['checksum']}")
        self.assertEqual(info['archive'].name, properties['distributionUrl'].rsplit('/', 1)[1])

    def distribution(self, root):
        checksum = hashlib.sha256(b'pinned distribution').hexdigest()
        return dict(name='gradle-9.8.2-bin', version='9.8.2', tag='v9.8.2', checksum=checksum,
                    url='https://services.gradle.org/distributions/gradle-9.8.2-bin.zip',
                    archive=root / 'cache/gradle-9.8.2-bin.zip')

    def test_restored_cache_works_with_distribution_endpoints_offline(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            info = self.distribution(root)
            info['archive'].parent.mkdir()
            info['archive'].write_bytes(b'pinned distribution')
            with patch.dict(DOWNLOADS.os.environ, GRADLE_USER_HOME=str(root / 'gradle-home')):
                with patch.object(DOWNLOADS, 'gradle_info', return_value=info):
                    with patch.object(DOWNLOADS.urllib.request, 'urlopen', side_effect=AssertionError('offline')):
                        DOWNLOADS.prepare_gradle()
                        DOWNLOADS.prepare_gradle()
            target = root / 'gradle-home/wrapper/dists/gradle-9.8.2-bin/8wepis63pzuhrlfaiy04bagwu/gradle-9.8.2-bin.zip'
            self.assertEqual(target.read_bytes(), b'pinned distribution')

    def test_corrupt_distribution_cache_is_refused_even_with_installed_wrapper(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            info = self.distribution(root)
            info['archive'].parent.mkdir()
            info['archive'].write_bytes(b'corrupt distribution')
            home = root / 'gradle-home'
            wrapper = home / 'wrapper/dists/gradle-9.8.2-bin/8wepis63pzuhrlfaiy04bagwu'
            (wrapper / 'gradle-9.8.2/bin').mkdir(parents=True)
            (wrapper / 'gradle-9.8.2/bin/gradle').touch()
            (wrapper / 'gradle-9.8.2-bin.zip.ok').touch()
            with patch.dict(DOWNLOADS.os.environ, GRADLE_USER_HOME=str(home)):
                with patch.object(DOWNLOADS, 'gradle_info', return_value=info):
                    with patch.object(DOWNLOADS.urllib.request, 'urlopen') as fetch, self.assertRaises(ValueError):
                        DOWNLOADS.prepare_gradle()
                    fetch.assert_not_called()
            self.assertFalse((wrapper / 'gradle-9.8.2-bin.zip').exists())

    def native_properties(self, path):
        path.write_text(
            'distributionBase=GRADLE_USER_HOME\ndistributionPath=wrapper/dists\n'
            'distributionUrl=https\\://services.gradle.org/distributions/gradle-8.6-bin.zip\n'
            'zipStoreBase=GRADLE_USER_HOME\nzipStorePath=wrapper/dists\n',
        )

    def test_native_wrapper_adds_pin_idempotently_without_version_change(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / 'gradle-wrapper.properties'
            self.native_properties(path)
            DOWNLOADS.pin_native_wrapper(path)
            DOWNLOADS.pin_native_wrapper(path)
            properties = DOWNLOADS.read_properties(path)
            self.assertEqual(properties['distributionUrl'], DOWNLOADS.input_pin('nativeGradle')['url'])
            self.assertEqual(properties['distributionSha256Sum'], DOWNLOADS.input_pin('nativeGradle')['sha256'])
            self.assertEqual(path.read_text().count('distributionSha256Sum='), 1)

    def test_native_wrapper_refuses_existing_wrong_pin(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / 'gradle-wrapper.properties'
            self.native_properties(path)
            with path.open('a') as output:
                output.write('distributionSha256Sum=' + '0' * 64 + '\n')
            before = path.read_bytes()
            with self.assertRaises(ValueError):
                DOWNLOADS.pin_native_wrapper(path)
            self.assertEqual(path.read_bytes(), before)

    def test_native_cache_is_separate_and_checksum_addressed(self):
        native = DOWNLOADS.gradle_info('native')
        project = DOWNLOADS.gradle_info()
        self.assertEqual(native['version'], '8.6')
        self.assertEqual(native['tag'], 'v8.6.0')
        self.assertTrue(native['cache_key'].endswith(native['checksum']))
        self.assertNotEqual(native['cache_key'], project['cache_key'])

    def test_wrapper_without_sha256_pin_is_refused(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / 'gradle/wrapper').mkdir(parents=True)
            original = (DOWNLOADS.ROOT / 'gradle/wrapper/gradle-wrapper.properties').read_text()
            (root / 'gradle/wrapper/gradle-wrapper.properties').write_text(
                original.replace('distributionSha256Sum=', 'disabledPin='),
            )
            with patch.object(DOWNLOADS, 'ROOT', root), self.assertRaises((KeyError, ValueError)):
                DOWNLOADS.gradle_info()

    def test_http_429_respects_retry_after_seconds_and_caps_delay(self):
        err_short = DOWNLOADS.urllib.error.HTTPError(
            'https://huggingface.co/model.bin', 429, 'Too Many Requests', {'Retry-After': '7'}, None,
        )
        err_huge = DOWNLOADS.urllib.error.HTTPError(
            'https://huggingface.co/model.bin', 429, 'Too Many Requests', {'retry-after': '999'}, None,
        )
        err_invalid = DOWNLOADS.urllib.error.HTTPError(
            'https://huggingface.co/model.bin', 429, 'Too Many Requests', {'Retry-After': 'later'}, None,
        )
        operation = Mock(side_effect=[err_short, err_huge, err_invalid, b'ok'])
        wait = Mock()
        with patch('builtins.print'):
            self.assertEqual(DOWNLOADS.network(operation, wait=wait), b'ok')
        self.assertEqual([call.args[0] for call in wait.call_args_list], [7, DOWNLOADS.MAX_RETRY_AFTER, 60])

    def test_http_429_respects_retry_after_http_date(self):
        fixed_now = datetime.datetime(2026, 12, 1, 20, 0, 0, tzinfo=datetime.timezone.utc)
        err_date = DOWNLOADS.urllib.error.HTTPError(
            'https://api.github.com/repos/vendor/repo', 429, 'Too Many Requests',
            {'Retry-After': 'Tue, 01 Dec 2026 20:00:25 GMT'}, None,
        )
        operation = Mock(side_effect=[err_date, b'ok'])
        wait = Mock()
        with patch('builtins.print'):
            self.assertEqual(DOWNLOADS.network(operation, wait=wait, now=lambda: fixed_now), b'ok')
        wait.assert_called_once_with(25)

    def test_http_429_without_retry_after_uses_exponential_backoff_and_stops_at_cap(self):
        error = DOWNLOADS.urllib.error.HTTPError(
            'https://huggingface.co/model.bin', 429, 'Too Many Requests', {}, None,
        )
        operation = Mock(side_effect=error)
        wait = Mock()
        with patch('builtins.print') as log, self.assertRaises(DOWNLOADS.urllib.error.HTTPError):
            DOWNLOADS.network(operation, wait=wait)
        self.assertEqual(operation.call_count, 4)
        self.assertEqual([call.args[0] for call in wait.call_args_list], [15, 30, 60])
        self.assertEqual(log.call_count, 3)

    def test_github_token_applies_to_github_release_urls_and_never_non_github_hosts(self):
        with patch.dict(DOWNLOADS.os.environ, {'GITHUB_TOKEN': 'gh-release-token'}, clear=False):
            DOWNLOADS.os.environ.pop('CASSINI_GITHUB_TOKEN', None)
            release_req = DOWNLOADS.request_for_url(
                'https://github.com/codemyriad/sherpa-onnx/releases/download/v1/asset.aar',
            )
            self.assertEqual(release_req.get_header('Authorization'), 'Bearer gh-release-token')
            self.assertNotIn('Authorization', release_req.headers)
            redirected = DOWNLOADS.urllib.request.HTTPRedirectHandler().redirect_request(
                release_req, None, 302, 'redirect', {}, 'https://release-assets.githubusercontent.com/asset.aar',
            )
            self.assertIsNone(redirected.get_header('Authorization'))

            raw_req = DOWNLOADS.request_for_url('https://raw.githubusercontent.com/snakers4/silero-vad/main/vad.onnx')
            self.assertEqual(raw_req.get_header('Authorization'), 'Bearer gh-release-token')

            hf_url = DOWNLOADS.request_for_url(
                'https://huggingface.co/Cactus-Compute/whistle/resolve/main/whistle.cact',
            )
            self.assertIsInstance(hf_url, str)


class WhistleFetchTests(unittest.TestCase):
    def pin(self, url, body=b'whistle-bytes'):
        return {
            'url': url,
            'size': len(body),
            'sha256': hashlib.sha256(body).hexdigest(),
        }

    def test_whistle_fetch_retries_http_429_with_retry_after_and_verifies_hash(self):
        body = b'pinned-whistle-payload'
        pin = self.pin('https://huggingface.co/Cactus-Compute/whistle/resolve/abc/whistle.cact', body)
        err_429 = DOWNLOADS.urllib.error.HTTPError(
            pin['url'], 429, 'Too Many Requests', {'Retry-After': '11'}, None,
        )
        wait = Mock()
        with tempfile.TemporaryDirectory() as tmp:
            target = Path(tmp) / 'whistle.cact'
            with patch.object(WHISTLE.urllib.request, 'urlopen', side_effect=[err_429, io.BytesIO(body)]) as fetch, \
                    patch('builtins.print'):
                WHISTLE.fetch(target, pin, offline=False, wait=wait)
            self.assertEqual(target.read_bytes(), body)
            self.assertFalse(list(target.parent.glob('*.part')))
            self.assertEqual(fetch.call_count, 2)
            wait.assert_called_once_with(11)

    def test_whistle_fetch_retries_5xx_with_exponential_backoff_and_stops_at_cap(self):
        pin = self.pin('https://huggingface.co/Cactus-Compute/needle3/resolve/abc/libneedle.a')
        err_503 = DOWNLOADS.urllib.error.HTTPError(pin['url'], 503, 'Service Unavailable', {}, None)
        wait = Mock()
        with tempfile.TemporaryDirectory() as tmp:
            target = Path(tmp) / 'libneedle.a'
            with patch.object(WHISTLE.urllib.request, 'urlopen', side_effect=err_503) as fetch, \
                    patch('builtins.print'), self.assertRaises(DOWNLOADS.urllib.error.HTTPError):
                WHISTLE.fetch(target, pin, offline=False, wait=wait)
            self.assertFalse(target.exists())
            self.assertEqual(fetch.call_count, 4)
            self.assertEqual([call.args[0] for call in wait.call_args_list], [15, 30, 60])

    def test_whistle_fetch_does_not_retry_404_or_hash_mismatch(self):
        pin = self.pin('https://huggingface.co/Cactus-Compute/needle3/resolve/abc/needle.h', b'expected')
        err_404 = DOWNLOADS.urllib.error.HTTPError(pin['url'], 404, 'Not Found', {}, None)
        wait = Mock()
        with tempfile.TemporaryDirectory() as tmp:
            target = Path(tmp) / 'needle.h'
            with patch.object(WHISTLE.urllib.request, 'urlopen', side_effect=err_404) as fetch, \
                    self.assertRaises(DOWNLOADS.urllib.error.HTTPError):
                WHISTLE.fetch(target, pin, offline=False, wait=wait)
            fetch.assert_called_once()
            wait.assert_not_called()
            self.assertFalse(target.exists())

            with patch.object(WHISTLE.urllib.request, 'urlopen', return_value=io.BytesIO(b'corrupted')) as fetch, \
                    self.assertRaises(ValueError):
                WHISTLE.fetch(target, pin, offline=False, wait=wait)
            fetch.assert_called_once()
            wait.assert_not_called()
            self.assertFalse(target.exists())
            self.assertFalse(list(target.parent.glob('*.part')))

    def test_whistle_fetch_attaches_github_token_only_for_github_urls(self):
        body = b'vad-onnx'
        gh_pin = self.pin('https://raw.githubusercontent.com/snakers4/silero-vad/abc/silero_vad.onnx', body)
        hf_pin = self.pin('https://huggingface.co/Cactus-Compute/whistle/resolve/abc/whistle.cact', body)
        wait = Mock()
        with tempfile.TemporaryDirectory() as tmp, \
                patch.dict(DOWNLOADS.os.environ, {'CASSINI_GITHUB_TOKEN': 'whistle-gh-token'}):
            with patch.object(WHISTLE.urllib.request, 'urlopen', return_value=io.BytesIO(body)) as fetch:
                WHISTLE.fetch(Path(tmp) / 'silero_vad.onnx', gh_pin, offline=False, wait=wait)
            req = fetch.call_args.args[0]
            self.assertIsInstance(req, DOWNLOADS.urllib.request.Request)
            self.assertEqual(req.get_header('Authorization'), 'Bearer whistle-gh-token')
            self.assertNotIn('Authorization', req.headers)

            with patch.object(WHISTLE.urllib.request, 'urlopen', return_value=io.BytesIO(body)) as fetch:
                WHISTLE.fetch(Path(tmp) / 'whistle.cact', hf_pin, offline=False, wait=wait)
            self.assertEqual(fetch.call_args.args[0], hf_pin['url'])

    def test_whistle_fetch_falls_back_to_mirror_after_http_429(self):
        body = b'pinned-ort-aar'
        pin = self.pin('https://maven-central.storage-download.googleapis.com/maven2/ort.aar', body)
        pin['mirrors'] = ['https://repo.maven.apache.org/maven2/ort.aar']
        err_429 = DOWNLOADS.urllib.error.HTTPError(pin['url'], 429, 'Too Many Requests', {}, None)
        wait = Mock()
        with tempfile.TemporaryDirectory() as tmp:
            target = Path(tmp) / 'ort.aar'
            side_effects = [err_429, err_429, err_429, err_429, io.BytesIO(body)]
            with patch.object(WHISTLE.urllib.request, 'urlopen', side_effect=side_effects) as fetch, \
                    patch('builtins.print'):
                WHISTLE.fetch(target, pin, offline=False, wait=wait)
            self.assertEqual(target.read_bytes(), body)
            self.assertEqual(fetch.call_count, 5)
            self.assertEqual(fetch.call_args_list[-1].args[0], pin['mirrors'][0])

    def test_worker_pins_ort_uses_google_maven_mirror_with_maven_central_fallback(self):
        pins = json.loads((DOWNLOADS.ROOT / 'whistle/worker-pins.json').read_text(encoding='utf-8'))
        ort = pins['ort']
        self.assertTrue(ort['url'].startswith('https://maven-central.storage-download.googleapis.com/maven2/'))
        self.assertTrue(any(m.startswith('https://repo.maven.apache.org/maven2/') for m in ort.get('mirrors', ())))


if __name__ == '__main__':
    unittest.main()
