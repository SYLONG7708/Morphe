import hashlib
import http.client
import io
import os
from pathlib import Path
import ssl
import subprocess
import tempfile
import unittest
from unittest.mock import Mock, call, patch
import urllib.error

from derive_microg_runtime import java_command


class DeriveMicrogRuntimeTest(unittest.TestCase):
    def test_dex_roundtrip_scope_and_unknown_layout_rejection(self):
        subprocess.run([*java_command(), "--self-test"], check=True, timeout=60)


class MicrogDependencyTest(unittest.TestCase):
    primary = "https://repo.maven.apache.org/maven2/"
    mirror = "https://maven-central.storage-download.googleapis.com/maven2/"
    coordinate = "org/example/lib/1/lib-1.jar"
    data = b"pinned jar"

    def setUp(self):
        root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.jar = root / "build/microg-trust/lib-1.jar"
        self.dependencies = {self.coordinate: hashlib.sha256(self.data).hexdigest()}
        self.enterContext(patch("derive_microg_runtime.ROOT", root))
        self.enterContext(patch("derive_microg_runtime.DEPENDENCIES", self.dependencies))
        self.urlopen = self.enterContext(patch("urllib.request.urlopen"))
        self.sleep = self.enterContext(patch("time.sleep"))

    def http_error(self, status):
        return urllib.error.HTTPError(self.primary + self.coordinate, status, "unavailable", {}, None)

    def test_rate_limit_switches_remaining_jars_to_mirror_and_rechecks_cache(self):
        second = "org/example/other/2/other-2.jar"
        self.dependencies[second] = hashlib.sha256(b"other jar").hexdigest()
        self.urlopen.side_effect = [self.http_error(429), io.BytesIO(self.data), io.BytesIO(b"other jar")]
        command = java_command()
        self.assertEqual([str(self.jar), str(self.jar.with_name("other-2.jar"))],
                         command[2].split(os.pathsep))
        self.assertEqual(command, java_command())
        self.jar.write_bytes(b"corrupt")
        with self.assertRaisesRegex(ValueError, "hash mismatch"):
            java_command()
        self.assertEqual([call(self.primary + self.coordinate, timeout=30),
                          call(self.mirror + self.coordinate, timeout=30),
                          call(self.mirror + second, timeout=30)], self.urlopen.call_args_list)

    def test_interrupted_mirror_read_retries_without_returning_to_rate_limited_host(self):
        interrupted = io.BytesIO()
        interrupted.read = Mock(side_effect=http.client.IncompleteRead(b"partial"))
        self.urlopen.side_effect = [self.http_error(429), interrupted, io.BytesIO(self.data)]
        java_command()
        self.assertEqual(self.data, self.jar.read_bytes())
        self.assertEqual([call(self.mirror + self.coordinate, timeout=30)] * 2,
                         self.urlopen.call_args_list[1:])

    def test_transient_failures_are_bounded_and_leave_no_jar(self):
        self.urlopen.side_effect = [self.http_error(429), TimeoutError(), self.http_error(503)]
        with self.assertRaises(urllib.error.HTTPError) as error:
            java_command()
        self.assertEqual(503, error.exception.code)
        self.assertEqual(3, self.urlopen.call_count)
        self.assertEqual([call(2), call(4)], self.sleep.call_args_list)
        self.assertFalse(self.jar.exists())

    def test_permanent_failures_do_not_retry(self):
        for error in (self.http_error(401), self.http_error(403), self.http_error(404),
                      urllib.error.URLError(ssl.SSLCertVerificationError())):
            with self.subTest(error=str(error)):
                self.urlopen.reset_mock()
                self.urlopen.side_effect = error
                with self.assertRaises(urllib.error.URLError):
                    java_command()
                self.urlopen.assert_called_once()
                self.sleep.assert_not_called()
                self.assertFalse(self.jar.exists())

    def test_bad_hash_from_either_source_is_terminal(self):
        for prior_errors in ([], [self.http_error(429)]):
            with self.subTest(prior_errors=prior_errors):
                self.urlopen.reset_mock()
                self.urlopen.side_effect = [*prior_errors, io.BytesIO(b"wrong jar")]
                with self.assertRaisesRegex(ValueError, "hash mismatch"):
                    java_command()
                self.assertEqual(len(prior_errors) + 1, self.urlopen.call_count)
                self.assertFalse(self.jar.exists())
