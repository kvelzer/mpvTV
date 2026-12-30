#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 kvelzer and contributors
"""Integration test: python3 tests/network-subtitles/run.py /path/to/patched/mpv

Requires ffmpeg with libx264 and a host CLI build of the final derived mpv
source tree. No Android device, user media or remote server is needed.
"""
import argparse
import http.server
import json
from pathlib import Path
import socket
import subprocess
import tempfile
import threading
import time


def fixture(root):
    def stamp(n):
        return f"00:{n // 60:02}:{n % 60:02},000"

    for label in ("first", "second", "styled"):
        (root / f"{label}.srt").write_text("".join(
            f"{n + 1}\n{stamp(n)} --> {stamp(n + 1)}\n{label} {n}\n\n"
            for n in range(90)))
    (root / "long.srt").write_text("1\n00:00:21,000 --> 00:01:00,000\nlong\n\n")
    (root / "sparse.srt").write_text("1\n00:01:01,000 --> 00:01:05,000\nsparse\n\n")
    subprocess.run([
        "ffmpeg", "-v", "error", "-f", "lavfi", "-i", "testsrc2=s=320x180:r=24:d=90",
        "-f", "lavfi", "-i", "anullsrc=r=48000:cl=stereo:d=90",
        "-i", "first.srt", "-i", "second.srt", "-i", "styled.srt",
        "-i", "long.srt", "-i", "sparse.srt",
        "-map", "0:v", "-map", "1:a", "-map", "2:s", "-map", "3:s", "-map", "4:s",
        "-map", "5:s", "-map", "6:s",
        "-c:v", "libx264", "-threads", "1", "-preset", "ultrafast", "-g", "24",
        "-b:v", "1000k", "-c:a", "aac", "-c:s", "srt", "-c:s:2", "ass",
        "-cluster_time_limit", "1000", "video.mkv",
    ], cwd=root, check=True)


class Media(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        value = self.headers.get("Range")
        offset = int(value.split("=")[1].split("-")[0]) if value else 0
        self.server.offsets.append(offset)
        size = self.server.movie.stat().st_size
        self.send_response(206 if value else 200)
        self.send_header("Accept-Ranges", "bytes")
        if value:
            self.send_header("Content-Range", f"bytes {offset}-{size - 1}/{size}")
        self.send_header("Content-Length", str(size - offset))
        self.end_headers()
        try:
            with self.server.movie.open("rb") as movie:
                movie.seek(offset)
                while block := movie.read(16384):
                    self.wfile.write(block)
                    time.sleep(1 / 32)  # 512 KiB/s
        except ConnectionError:
            pass  # The player closed a range request.


def wait_for(predicate, description, timeout=10):
    deadline = time.monotonic() + timeout
    while not predicate():
        if time.monotonic() > deadline:
            raise AssertionError(f"Timed out waiting for {description}")
        time.sleep(0.04)


def exercise(pipe, server, fallback):
    def command(*args):
        pipe.write(json.dumps({"command": args}).encode() + b"\n")
        pipe.flush()
        while True:
            result = json.loads(pipe.readline())
            if "event" not in result:
                if result["error"] != "success" and args[0] != "get_property":
                    raise AssertionError((args, result))
                return result.get("data")

    def get(key):
        return command("get_property", key)

    def buffered():
        return (get("demuxer-cache-state") or {}).get("cache-duration", 0)

    def cue(label):
        text = get("sub-text") or ""
        return (text.startswith(label + " ") and
                abs(float(text.split()[-1]) + 0.5 - get("time-pos")) < 0.65)

    wait_for(lambda: buffered() > 10 and cue("first"), "initial A/V cache")
    ranges = len(server.offsets)
    pos = get("time-pos")
    command("set_property", "secondary-sid", 2)
    if fallback:
        wait_for(lambda: len(server.offsets) > ranges, "refresh after budget exhaustion")
        wait_for(lambda: not get("paused-for-cache") and get("time-pos") > pos + 0.5
                 and (get("secondary-sub-text") or "").startswith("second "),
                 "playback after fallback")
        return

    def uninterrupted():
        assert not get("paused-for-cache"), "playback stopped"
        assert buffered() > 5, "A/V queue flushed"
        assert len(server.offsets) == ranges, server.offsets

    uninterrupted()
    wait_for(lambda: (get("secondary-sub-text") or "").startswith("second "),
             "secondary cue", 2)
    # Mirror the picker clearing a conflicting secondary slot before promotion.
    command("set_property", "secondary-sid", "no")
    for sid, label in [(2, "second"), (3, "styled"), (1, "first")]:
        command("set_property", "sid", sid)
        uninterrupted()
        wait_for(lambda: cue(label), label, 2)
    wait_for(lambda: get("time-pos") > pos + 0.5, "continuous playback", 2)
    command("set_property", "pause", True)
    wait_for(lambda: buffered() > 24, "seek headroom")
    command("seek", 13, "relative+exact")
    wait_for(lambda: not get("seeking") and get("time-pos") > pos + 12, "cached seek")
    command("set_property", "sid", "no")
    command("set_property", "sid", 2)
    wait_for(lambda: cue("second"), "paused cue", 2)
    uninterrupted()
    command("set_property", "sid", 4)
    wait_for(lambda: get("sub-text") == "long", "cue older than normal preroll", 2)
    uninterrupted()
    command("set_property", "sid", 5)
    wait_for(lambda: not get("sub-text"), "silent interval", 2)
    uninterrupted()
    command("set_property", "sid", 1)
    wait_for(lambda: cue("first"), "return from sparse track", 2)
    uninterrupted()
    assert get("pause"), "switch unexpectedly resumed playback"


def run(player, root, server, mode):
    path = root / f"{mode}.sock"
    fallback = mode == "limited"
    args = [
        str(player), "--no-config", "--no-terminal", "--vo=null", "--ao=null",
        "--sub-auto=no", "--sid=1", "--secondary-sid=no", "--start=20",
        "--cache=yes", "--demuxer-seekable-cache=yes", "--cache-pause-wait=1",
        "--demuxer-max-bytes=54MiB", "--cache-secs=300", "--demuxer-readahead-secs=300",
        "--demuxer-max-back-bytes=" + ("16KiB" if fallback else "10MiB"),
        "--cache-on-disk=" + ("yes" if mode == "disk" else "no"),
        f"--demuxer-cache-dir={root}", f"--input-ipc-server={path}",
        f"http://127.0.0.1:{server.server_port}/video.mkv",
    ]
    with subprocess.Popen(args) as proc:
        try:
            wait_for(lambda: path.exists() or proc.poll() is not None, "mpv IPC")
            with socket.socket(socket.AF_UNIX) as client:
                client.settimeout(5)
                client.connect(str(path))
                with client.makefile("rwb") as pipe:
                    exercise(pipe, server, fallback)
        finally:
            proc.terminate()
            try:
                proc.wait(timeout=3)
            except subprocess.TimeoutExpired:
                proc.kill()
    print(f"PASS {mode}", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mpv", type=Path)
    args = parser.parse_args()
    with tempfile.TemporaryDirectory() as temp:
        root = Path(temp)
        fixture(root)
        with http.server.ThreadingHTTPServer(("127.0.0.1", 0), Media) as server:
            server.movie = root / "video.mkv"
            server.offsets = []
            threading.Thread(target=server.serve_forever, daemon=True).start()
            try:
                for mode in ("ram", "disk", "limited"):
                    run(args.mpv.resolve(), root, server, mode)
            finally:
                server.shutdown()


if __name__ == "__main__":
    main()
