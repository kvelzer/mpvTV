#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 kvelzer and contributors
"""Serve generated test fixtures over loopback HTTP for host verification."""

import argparse
import gzip
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import re
from urllib.parse import urlparse

parser = argparse.ArgumentParser()
parser.add_argument("--bind", default="127.0.0.1")
parser.add_argument("--port", type=int, default=8765)
parser.add_argument("--root", type=Path, default=Path(__file__).resolve().parents[2] / "work/runtime/fixtures")
args = parser.parse_args()
root = args.root.resolve()


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def do_HEAD(self):
        self.serve(False)

    def do_GET(self):
        self.serve(True)

    def small(self, status, data, content_type, body, **headers):
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Connection", "close")
        for name, value in headers.items():
            self.send_header(name.replace("_", "-"), value)
        self.end_headers()
        if body:
            self.wfile.write(data)

    def serve(self, body):
        path = urlparse(self.path).path
        if path == "/search":
            data = json.dumps({"data": [{"id": "runtime-clock", "title": "Generated clock fixture", "language": "en", "file_name": "clock.srt", "download_url": "/subtitle.srt"}]}).encode()
            return self.small(200, data, "application/json", body)
        if path == "/subtitle.srt":
            data = gzip.compress((root / "clock.srt").read_bytes())
            return self.small(200, data, "text/plain", body, Content_Encoding="gzip")
        if path == "/redirect.mp4":
            return self.small(302, b"", "text/plain", body, Location="/clock.mp4")
        if path == "/forbidden":
            return self.small(403, b"{}", "application/json", body)
        if path == "/limited":
            return self.small(429, b"{}", "application/json", body)
        if path not in {"/clock.mp4", "/clock.srt", "/smoke.mp4", "/smoke.srt", "/smoke.ass", "/smoke-long.mp4", "/smoke-long.srt", "/smoke-long.ass"}:
            return self.small(404, b"fixture not found", "text/plain", body)
        file = root / path.lstrip("/")
        if not file.is_file():
            return self.small(404, b"fixture not found", "text/plain", body)
        size = file.stat().st_size
        start, end, status = 0, size - 1, 200
        request_range = self.headers.get("Range")
        if request_range:
            match = re.fullmatch(r"bytes=(\d*)-(\d*)", request_range.strip())
            if not match or (not match[1] and not match[2]):
                return self.small(416, b"", "text/plain", body, Content_Range=f"bytes */{size}")
            if match[1]:
                start = int(match[1]); end = int(match[2]) if match[2] else size - 1
            else:
                start = max(0, size - int(match[2])); end = size - 1
            if start >= size or start > end:
                return self.small(416, b"", "text/plain", body, Content_Range=f"bytes */{size}")
            end = min(end, size - 1); status = 206
        self.send_response(status)
        self.send_header("Content-Type", "video/mp4" if path.endswith(".mp4") else "text/plain")
        self.send_header("Content-Length", str(end - start + 1))
        self.send_header("Accept-Ranges", "bytes")
        self.send_header("Connection", "close")
        if status == 206:
            self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
        self.end_headers()
        if body:
            with file.open("rb") as stream:
                stream.seek(start)
                remaining = end - start + 1
                try:
                    while remaining:
                        data = stream.read(min(remaining, 65536))
                        if not data:
                            break
                        self.wfile.write(data)
                        remaining -= len(data)
                except (BrokenPipeError, ConnectionResetError):
                    pass


server = ThreadingHTTPServer((args.bind, args.port), Handler)
print(f"Generated fixture server http://{args.bind}:{args.port}, root={root}", flush=True)
server.serve_forever()
