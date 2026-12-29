# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 kvelzer and contributors
"""Loopback tests for the existing generated-fixture HTTP server, never playback tests."""

import gzip
import json
from pathlib import Path
import select
import socket
import subprocess
import tempfile
import unittest
from urllib.error import HTTPError
from urllib.request import build_opener, ProxyHandler, Request


ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "scripts/runtime/fixture-server.py"


class FixtureServerTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(prefix="mpvtv-fixture-host-")
        self.addCleanup(self.temporary.cleanup)
        root = Path(self.temporary.name)
        self.subtitle = b"1\n00:00:01,000 --> 00:00:03,000\nControlled fixture\n"
        self.video = bytes(range(32))
        (root / "clock.srt").write_bytes(self.subtitle)
        (root / "clock.mp4").write_bytes(self.video)
        with socket.socket() as listener:
            listener.bind(("127.0.0.1", 0))
            port = listener.getsockname()[1]
        self.base = f"http://127.0.0.1:{port}"
        self.process = subprocess.Popen(
            ["python3", str(SCRIPT), "--bind", "127.0.0.1", "--port", str(port),
             "--root", str(root)],
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
        self.addCleanup(self.stop_server)
        ready, _, _ = select.select([self.process.stdout], [], [], 5)
        if not ready:
            self.fail("fixture server did not announce readiness")
        line = self.process.stdout.readline()
        if "Generated fixture server" not in line:
            self.fail(f"fixture server failed during startup: {self.process.stderr.read()}")
        self.client = build_opener(ProxyHandler({}))

    def stop_server(self):
        if self.process.poll() is None:
            self.process.terminate()
            try:
                self.process.wait(timeout=3)
            except subprocess.TimeoutExpired:
                self.process.kill()
                self.process.wait(timeout=3)
        self.process.stdout.close()
        self.process.stderr.close()

    def open(self, path, headers=None, method=None):
        request = Request(self.base + path, headers=headers or {}, method=method)
        return self.client.open(request, timeout=3)

    def assert_http_status(self, path, status):
        with self.assertRaises(HTTPError) as caught:
            self.open(path)
        self.assertEqual(status, caught.exception.code)
        caught.exception.close()

    def test_search_gzip_and_head_are_controlled_data(self):
        with self.open("/search?query=controlled") as response:
            self.assertEqual(200, response.status)
            result = json.load(response)
        self.assertEqual("runtime-clock", result["data"][0]["id"])
        self.assertEqual("/subtitle.srt", result["data"][0]["download_url"])

        with self.open("/subtitle.srt") as response:
            self.assertEqual("gzip", response.headers.get("Content-Encoding"))
            compressed = response.read()
        self.assertEqual(self.subtitle, gzip.decompress(compressed))

        with self.open("/subtitle.srt", method="HEAD") as response:
            self.assertEqual(200, response.status)
            self.assertEqual(str(len(compressed)), response.headers.get("Content-Length"))
            self.assertEqual(b"", response.read())

    def test_existing_errors_and_ranges_remain_distinct(self):
        self.assert_http_status("/forbidden", 403)
        self.assert_http_status("/limited", 429)
        self.assert_http_status("/missing", 404)

        with self.open("/clock.mp4", headers={"Range": "bytes=2-5"}) as response:
            self.assertEqual(206, response.status)
            self.assertEqual("bytes 2-5/32", response.headers.get("Content-Range"))
            self.assertEqual(self.video[2:6], response.read())
        self.assert_http_status("/missing.mp4", 404)


if __name__ == "__main__":
    unittest.main()
